//! Expand model-space placements in drawing order. Definitions are always read
//! from the retained first document, even when model entities arrive in batches.
use super::{accept, SKIP};
use crate::{
    placement::Placement,
    simple_plan::{pen, record, PenBudget},
    Result,
};
use acadrust::{
    entities::{DrawingDirection, LineSpacingStyle, MText, MTextColumnData},
    types::{Handle, Transparency, Vector3},
    CadDocument, EntityType,
};
use std::collections::{HashMap, HashSet};

const MAX_DEPTH: usize = 12;
pub(super) const SPLINE_POINTS: usize = 2048;

// Degree zero identifies a fit record in the packet. Control splines
// must carry their own closing span. Never add an artificial last chord.
pub(super) fn spline_layout(s: &acadrust::entities::Spline) -> Result<(usize, &[Vector3])> {
    let (degree, points) = match s.dwg_scenario {
        Some(1) if s.fit_points.is_empty() && (1..=15).contains(&s.degree) =>
            (s.degree as usize, &s.control_points),
        Some(2) if s.control_points.is_empty() && s.knots.is_empty() && s.weights.is_empty()
            && s.degree == 3 && !s.flags.periodic && !s.flags.closed => (0, &s.fit_points),
        _ => return Err(SKIP.into()),
    };
    let n = points.len();
    accept((2..=SPLINE_POINTS).contains(&n) && n > degree && !s.cv_frame_visible
        && (s.weights.is_empty() || s.weights.len() == n))?;
    if degree == 0 {
        accept(points.windows(2).all(|w|
            (w[1].x - w[0].x).hypot(w[1].y - w[0].y) >= 1e-12))?;
    } else {
        let k = &s.knots;
        accept(k.len() == n + degree + 1 && k.windows(2).all(|w| w[0] <= w[1])
            && k[degree] < k[n])?;
        if s.flags.periodic {
            let period = n - degree;
            // A wrapped control net repeats its first degree points and
            // the surrounding knot intervals, including rational weights.
            accept(period > degree && points[..degree] == points[period..]
                && (s.weights.is_empty() || s.weights[..degree] == s.weights[period..])
                && (0..2 * degree).all(|i|
                    k[i+1] - k[i] == k[period+i+1] - k[period+i])
                && k[degree] < k[degree + 1] && k[n-1] < k[n])?;
        } else if s.flags.closed {
            accept(points.first() == points.last()
                && k[..=degree].iter().all(|&v| v == k[degree])
                && k[n..].iter().all(|&v| v == k[n])
                && k[degree] < k[degree+1] && k[n-1] < k[n])?;
        }
    }
    Ok((degree, points))
}

type Style = [u8; 6];
// Scene::entity starts model space with foreground ink and weight index zero.
const ROOT_INK: Style = [1, 7, 0, 0, 0, 0];

// Mirror Scene::block's stable rank order without changing DWG ownership
// lists. Reused INSERTs share a sorted list instead of sorting per instance.
#[derive(Default)]
struct DrawOrder(HashMap<Handle, Vec<Handle>>);

impl DrawOrder {
    fn read(doc: &CadDocument) -> Result<Self> {
        let mut order = Self::default();
        for object in doc.objects.values() {
            let acadrust::objects::ObjectType::SortEntitiesTable(table) = object else {
                continue;
            };
            // Packed annotation groups have their own member order. A sort
            // table could interleave these members with unrelated geometry.
            accept(!doc.layers.iter().any(|l| matches!(l.name.as_str(),
                crate::box_note::LAYER | crate::cloud_note::LAYER |
                crate::dim_note::LAYER | crate::table_note::LAYER)))?;
            let owner = table.block_owner_handle;
            accept(!order.0.contains_key(&owner))?;
            let block = doc.block_records.iter().find(|b| b.handle == owner).ok_or(SKIP)?;
            accept(table.len() <= block.entity_handles.len())?;
            for entry in table.entries() {
                let entity = doc.get_entity(entry.entity_handle).ok_or(SKIP)?;
                accept(entity.common().owner_handle == owner && !entry.sort_handle.is_null())?;
            }
            let mut members = block.entity_handles.clone();
            members.sort_by_key(|&id| table.get_sort_handle(id).unwrap_or(id).value());
            order.0.insert(owner, members);
        }
        Ok(order)
    }

    fn members<'a>(&'a self, owner: Handle, original: &'a [Handle]) -> &'a [Handle] {
        self.0.get(&owner).map(Vec::as_slice).unwrap_or(original)
    }
}

struct Step {
    ink: Style,
    definition: Handle,
    insert: Handle,
    layer: Handle,
    row: u16,
    column: u16,
}

#[derive(Default)]
pub(super) struct Scene {
    pub data: Vec<u8>,
    pub styled: bool,
    pub dense: bool,
    pub display_only: bool,
    pub paths: bool,
    pub sheet_blocks: usize,
    pub count: u32,
    pub clips: Vec<Vec<u8>>,
    inside_clip: bool,
    dimension: bool,
    pub bounds: Option<(f64, f64, f64, f64)>,
    path: Vec<Step>,
    visited: usize,
    members: HashSet<Handle>,
    placements: usize,
    placed_path_cost: usize,
    clipped_path_cost: usize,
    placed_label_bytes: usize,
    placed_hatch_bytes: usize,
    placed_hatch_work: f64,
    linked_boundaries: HashSet<Handle>,
    saved_curve_count: usize,
    spline_points: usize,
    mesh_vertices: usize,
    mesh_faces: usize,
    pens: PenBudget,
    boxes: HashMap<Handle, Vec<u8>>,
    clouds: HashMap<Handle, crate::cloud_packet::Group>,
    dimensions: HashMap<Handle, crate::dim_packet::Group>,
    tables: HashMap<Handle, crate::table_packet::Group>,
}

fn note_text(t: &MText) -> Result<()> {
    accept(
        t.dwg_x_direction == Some(Vector3::UNIT_X)
            && t.drawing_direction == DrawingDirection::LeftToRight
            && t.line_spacing_factor == 1.
            && t.line_spacing_style == LineSpacingStyle::AtLeast
            && t.column_data == MTextColumnData::new()
            && !t.is_annotative
            && t.background_fill_flags == 0
            && !t.frame_fill_properties,
    )
}

// DWG can encode Continuous as a built-in flag without a table handle.
// A named reference must resolve to the local, unpatterned definition.
fn continuous_member(doc: &CadDocument, item: &EntityType) -> bool {
    let c = item.common();
    if !c.linetype.eq_ignore_ascii_case("Continuous") {
        return false;
    }
    c.linetype_handle.is_none_or(|id| {
        doc.line_types.get(&c.linetype).is_some_and(|style| {
            !id.is_null() && style.handle == id && !style.xref_dependent
                && (style.xref_block_record_handle.is_null()
                    || style.xref_block_record_handle == doc.header.linetype_control_handle)
                && style.elements.is_empty() && style.pattern_length == 0.
        })
    })
}

// A high tag bit carries the original signed pattern and effective scale.
fn stroke(
    out: &mut Vec<u8>,
    doc: &CadDocument,
    item: &EntityType,
    kind: u8,
    layer: Handle,
    geometry: &[f64],
) -> Result<()> {
    let c = item.common();
    if c.linetype.is_empty() || c.linetype.eq_ignore_ascii_case("Continuous") {
        return record(out, kind, layer.value(), geometry);
    }
    let style = doc.line_types.get(&c.linetype).ok_or(SKIP)?;
    let scale = doc.header.linetype_scale * c.linetype_scale;
    accept(
        !style.handle.is_null()
            && !style.xref_dependent
            && c.linetype_handle.is_none_or(|id| id == style.handle)
            && (style.xref_block_record_handle.is_null()
                || style.xref_block_record_handle == doc.header.linetype_control_handle)
            && style.alignment == 'A'
            && (2..=64).contains(&style.elements.len())
            && doc.header.linetype_scale > 0.
            && c.linetype_scale > 0.
            && scale > 0.
            && scale <= 1e8,
    )?;
    let mut period = 0.;
    for e in &style.elements {
        accept(e.complex.is_none() && e.length.abs() <= 1e8)?;
        period += e.length.abs();
    }
    accept(
        period > 0.
            && (period - style.pattern_length).abs() <= period * 1e-9
            && style.elements.iter().any(|e| e.length < 0.)
            && style.elements.iter().any(|e| e.length >= 0.),
    )?;
    record(out, kind | 0x80, layer.value(), &[])?;
    out.extend_from_slice(&style.handle.value().to_le_bytes());
    out.extend_from_slice(&scale.to_le_bytes());
    out.push(style.elements.len() as u8);
    for e in &style.elements {
        out.extend_from_slice(&e.length.to_le_bytes());
    }
    crate::simple_plan::numbers(out, geometry)
}

impl Scene {
    fn include(&mut self, x: f64, y: f64) {
        let (l, b, r, t) = self.bounds.get_or_insert((x, y, x, y));
        *l = l.min(x);
        *b = b.min(y);
        *r = r.max(x);
        *t = t.max(y);
    }

    fn identity(&mut self, item: &EntityType, paths: bool, style: Style) -> Result<()> {
        let handle = item.common().handle;
        let limit = if self.dense { super::MAX_MEMBERS } else { super::MAX_FEATURES };
        accept((self.count as usize) < limit)?;
        // Count every emitted cell, including circles kept as a compact
        // world-space radius by a similarity transform.
        if !self.path.is_empty()
            && matches!(item, EntityType::Circle(_) | EntityType::Arc(_) | EntityType::Ellipse(_))
        {
            self.placed_path_cost += crate::curve::segments(item)?;
            accept(self.placed_path_cost <= 65_536)?;
        }
        if paths {
            self.data.push(self.path.len() as u8);
            for step in &self.path {
                self.data
                    .extend_from_slice(&step.insert.value().to_le_bytes());
                self.data
                    .extend_from_slice(&step.layer.value().to_le_bytes());
                self.data.extend_from_slice(&step.row.to_le_bytes());
                self.data.extend_from_slice(&step.column.to_le_bytes());
            }
        } else {
            accept(self.path.is_empty())?;
        }
        self.data.extend_from_slice(&handle.value().to_le_bytes());
        if self.styled {
            self.data.extend_from_slice(&style);
        }
        self.count += 1;
        Ok(())
    }

    pub fn batch(&mut self, definitions: &CadDocument, model_source: &CadDocument) -> Result<()> {
        let model = model_source.block_records.get("*Model_Space").ok_or(SKIP)?;
        let layer = definitions.layers.get("0").ok_or(SKIP)?;
        let model_blocks = definitions.block_records.len().checked_sub(self.sheet_blocks).ok_or(SKIP)?;
        self.paths = model_blocks > 2;
        if definitions.layers.get(crate::cloud_note::LAYER).is_some()
            || definitions.layers.get(crate::dim_note::LAYER).is_some()
            || definitions.layers.get(crate::table_note::LAYER).is_some()
        {
            // Only dedicated annotation blocks collapse into one preview slot.
            // Other definitions retain the complete INSERT path.
            accept(self.styled && std::ptr::eq(definitions, model_source))?;
            self.clouds = crate::cloud_packet::groups(model_source, true)?;
            self.dimensions = crate::dim_packet::groups(model_source, true)?;
            self.tables = crate::table_packet::groups(model_source, true)?;
            let pictures = self.clouds.len() + self.dimensions.len() + self.tables.len();
            accept(model_blocks >= pictures + 2)?;
            self.paths = model_blocks > pictures + 2;
        }
        if definitions.layers.get(crate::box_note::LAYER).is_some() {
            accept(self.styled && std::ptr::eq(definitions, model_source))?;
            self.boxes = crate::box_packet::pairs(model_source)?;
        }
        self.linked_boundaries = crate::hatch::linked_boundaries(model_source)?;
        accept(self.linked_boundaries.is_empty() || std::ptr::eq(definitions, model_source))?;
        let order = DrawOrder::read(definitions)?;
        // A partial batch cannot establish global ranks across missing members.
        accept(order.0.is_empty() || std::ptr::eq(definitions, model_source))?;
        for &id in order.members(model.handle, &model.entity_handles) {
            self.visit(
                &order,
                definitions,
                model_source.get_entity(id).ok_or(SKIP)?,
                model.handle,
                layer,
                Placement::identity(),
            )?;
        }
        accept(
            self.linked_boundaries.is_empty() && self.boxes.is_empty()
                && self.clouds.is_empty()
                && self.dimensions.is_empty()
                && self.tables.is_empty(),
        )
    }

    pub fn source_count(&self) -> usize {
        self.members.len()
    }

    fn annotation_member(&mut self, item: &EntityType, block: Handle, layer: Handle) -> Result<()> {
        let child = item.common();
        accept(
            child.owner_handle == block
                && child.layer_handle == Some(layer)
                && child.transparency == Transparency::BY_LAYER
                && child.extended_data.is_empty()
                && child.extended_data.raw_dwg_eed.is_empty()
                && child.graphic_data.is_none()
                && !child.has_ds_data
                && child.material_handle.is_none()
                && self.members.insert(child.handle),
        )
    }

    fn visit(
        &mut self,
        order: &DrawOrder,
        doc: &CadDocument,
        item: &EntityType,
        owner: Handle,
        inherited: &acadrust::tables::Layer,
        frame: Placement,
    ) -> Result<()> {
        self.visited += 1;
        accept(self.visited <= 16384)?;
        let c = item.common();
        let layer = doc.layers.get(&c.layer).ok_or(SKIP)?;
        let raw = crate::import_style::entity(item)?;
        let saved = c.graphic_data.is_some() && super::saved_curves::carrier(item);
        // ACadRust retains raw EED and may also decode the same ACAD
        // block. Only exact pen markers and validated DSTYLE may pass.
        let marked_pen = matches!(item, EntityType::LwPolyline(p)
            if c.layer == crate::foreign::NAME && crate::pen::valid(doc, p));
        let measured = matches!(item, EntityType::Dimension(_))
            && c.layer == crate::dim_note::LAYER
            && self.dimensions.contains_key(&c.handle);
        let xd = &c.extended_data;
        let marked_text = matches!(item, EntityType::MText(t) if crate::box_note::legacy_height(doc,t).is_some());
        let allowed_data = if marked_pen || measured || marked_text {
            xd.is_empty() || (xd.len() == 1 && xd.get_record("ACAD").is_some())
        } else {
            xd.is_empty() && xd.raw_dwg_eed.is_empty()
        };
        accept(
            !c.handle.is_null()
                && c.owner_handle == owner
                // The pre-R13 reader resolves the table index to a layer name.
                // A supplied handle must still agree with that name.
                && (c.layer_handle == Some(layer.handle)
                    || (self.display_only && doc.version == acadrust::types::DxfVersion::AC1009
                        && c.layer_handle.is_none()))
                && !c.invisible
                && (self.styled || raw == [0, 0, 0, 0, 0, 29])
                && (c.linetype.is_empty()
                    || ((self.path.is_empty()
                        || (!self.dimension
                            && !crate::import_style::annotation_layer(&c.layer)
                            && continuous_member(doc, item)
                            // Named references remain display-only. The built-in
                            // flag survives edits in the protected definition record.
                            && (self.display_only || c.linetype_handle.is_none())))
                        && matches!(
                            item,
                            EntityType::Line(_)
                                | EntityType::Circle(_)
                                | EntityType::Arc(_)
                                | EntityType::Ellipse(_)
                                | EntityType::LwPolyline(_)
                        )))
                && c.transparency == Transparency::BY_LAYER
                && c.color_name.is_none()
                && allowed_data
                && (c.reactors.is_empty() || (self.path.is_empty()
                    && self.linked_boundaries.remove(&c.handle)))
                && (c.xdictionary_handle.is_none()
                    || (self.path.is_empty() && matches!(item, EntityType::Insert(_))))
                && (c.graphic_data.is_none() || saved)
                && !c.has_ds_data
                && c.material_handle.is_none()
                && c.color_book_handle.is_none(),
        )?;
        let hidden = c.layer.eq_ignore_ascii_case("Defpoints");
        accept(!hidden || (self.path.is_empty() && matches!(item, EntityType::Point(_))))?;
        self.members.insert(c.handle);
        let active = if c.layer == "0" { inherited } else { layer };
        if matches!(item, EntityType::LwPolyline(p) if p.plinegen) {
            accept(!self.dimension && active.line_type.eq_ignore_ascii_case("Continuous"))?;
        }
        let effective = active.handle;
        // ByBlock follows the nearest resolved placement, independently of
        // the layer that controls the member's visibility and ByLayer style.
        let parent = self.path.last().map_or(ROOT_INK, |step| step.ink);
        let ink = crate::import_style::resolved(raw, crate::import_style::layer(active)?, parent);
        let style = if raw[0] == 3 || raw[5] == 30 {
            ink
        } else {
            raw
        };
        let paths = self.paths;
        if layer.name == crate::dim_note::LAYER || layer.name == crate::table_note::LAYER {
            accept(
                self.styled
                    && self.path.is_empty()
                    && !self.dimension
                    && !self.inside_clip
                    && c.layer == layer.name
                    && layer.is_visible()
                    && !layer.is_locked(),
            )?;
            let (kind, bounds, font, block, members, data) = if measured {
                let g = self.dimensions.remove(&c.handle).ok_or(SKIP)?;
                (
                    15,
                    g.bounds(),
                    g.import_font(doc)?,
                    g.block,
                    g.members,
                    g.data,
                )
            } else {
                accept(
                    matches!(item, EntityType::Insert(_))
                        && matches!(
                            c.color,
                            acadrust::types::Color::Index(1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
                        ),
                )?;
                let g = self.tables.remove(&c.handle).ok_or(SKIP)?;
                (
                    14,
                    g.bounds(),
                    g.import_font(doc)?,
                    g.block,
                    g.members,
                    g.data,
                )
            };
            for id in members {
                self.annotation_member(doc.get_entity(id).ok_or(SKIP)?, block, effective)?;
            }
            for pt in [bounds.min, bounds.max] {
                accept(pt.x.abs() <= 1e8 && pt.y.abs() <= 1e8)?;
                self.include(pt.x, pt.y);
            }
            self.identity(item, paths, style)?;
            record(&mut self.data, kind, effective.value(), &[])?;
            self.data.push(font);
            self.data.extend_from_slice(&data);
            return Ok(());
        }
        if layer.name == crate::cloud_note::LAYER {
            accept(
                self.styled
                    && self.path.is_empty()
                    && !self.dimension
                    && !self.inside_clip
                    && layer.is_visible()
                    && !layer.is_locked()
                    && c.layer == layer.name
                    && matches!(item, EntityType::Insert(_)),
            )?;
            let group = self.clouds.remove(&c.handle).ok_or(SKIP)?;
            group.check_import(doc)?;
            let cloud = doc.get_entity(group.cloud).ok_or(SKIP)?;
            let text = doc
                .get_entity(Handle::new(group.cloud.value() + 1))
                .ok_or(SKIP)?;
            for member in [cloud, text] {
                self.annotation_member(member, group.block, effective)?;
            }
            let (EntityType::LwPolyline(p), EntityType::MText(t)) = (cloud, text) else {
                return Err(SKIP.into());
            };
            note_text(t)?;
            accept(
                !p.plinegen
                    && p.vertices.iter().all(|v| v.vertex_id == 0)
                    && (0..32).all(|j| p.vertices[j].location != p.vertices[(j + 1) % 32].location),
            )?;
            let bounds = group.bounds();
            for pt in [bounds.min, bounds.max] {
                accept(pt.x.abs() <= 1e8 && pt.y.abs() <= 1e8)?;
                self.include(pt.x, pt.y);
            }
            // The native catalog and preview both address the outline, not
            // the INSERT. Its adjacent MTEXT retains its own sidecar handle.
            self.identity(cloud, paths, crate::import_style::entity(cloud)?)?;
            record(&mut self.data, 13, effective.value(), &[])?;
            self.data.extend_from_slice(&group.data);
            return Ok(());
        }
        // Validate both source objects through the common checks above. The
        // editor and the preview use a single slot keyed by the MTEXT handle.
        if layer.name == crate::box_note::LAYER {
            accept(
                self.styled
                    && self.path.is_empty()
                    && !self.dimension
                    && !self.inside_clip
                    && layer.is_visible()
                    && !layer.is_locked()
                    && c.layer == layer.name
                    && c.linetype.is_empty(),
            )?;
            return match item {
                EntityType::MText(t) => {
                    note_text(t)?;
                    self.identity(item, paths, style)?;
                    if let Some(text) = crate::box_packet::standalone(doc,t)? {
                        record(&mut self.data, 23, effective.value(), &[])?;
                        self.data.extend_from_slice(&text);
                        let p = t.insertion_point;
                        let dx = t.rectangle_width / 1.6;
                        let dy = t.rectangle_height.or_else(||crate::box_note::legacy_height(doc,t)).ok_or(SKIP)? / 1.6;
                        self.include(p.x - dx, p.y - dy);
                        self.include(p.x + dx, p.y + dy);
                        return Ok(());
                    }
                    record(&mut self.data, 12, effective.value(), &[])?;
                    self.data
                        .extend_from_slice(self.boxes.get(&c.handle).ok_or(SKIP)?);
                    Ok(())
                }
                EntityType::LwPolyline(p) => {
                    let text = Handle::new(c.handle.value() - 1);
                    accept(
                        self.boxes.remove(&text).is_some()
                            && !p.plinegen
                            && p.vertices.iter().all(|v| v.vertex_id == 0),
                    )?;
                    for v in &p.vertices {
                        self.include(v.location.x, v.location.y);
                    }
                    Ok(())
                }
                _ => Err(SKIP.into()),
            };
        }
        if saved {
            accept(!self.dense && !paths && !self.inside_clip && !self.dimension
                && !crate::import_style::annotation_layer(&c.layer))?;
            let curves = super::saved_curves::read(c.graphic_data.as_deref().ok_or(SKIP)?,
                128 - self.saved_curve_count)?;
            self.saved_curve_count += curves.len();
            self.identity(item, paths, style)?;
            record(&mut self.data, 18, effective.value(), &[])?;
            self.data.push(curves.len() as u8);
            for curve in curves {
                self.data.push(u8::from(curve.circle));
                crate::simple_plan::numbers(&mut self.data, &curve.points)?;
                for point in curve.points.chunks_exact(3) {
                    self.include(point[0], point[1]);
                }
            }
            return Ok(());
        }
        match item {
            EntityType::Point(point) if !self.dimension && !self.inside_clip => {
                let mut coords = crate::node::encode(doc, item)?;
                let mut extent = [1., 1.];
                if !self.path.is_empty() {
                    let p = frame.point(point.location);
                    let [u, v] = frame.basis();
                    let longest = u.length().max(v.length());
                    accept(longest <= 1e8 && u.cross(&v).abs() > 1e-8 * longest)?;
                    coords[..3].copy_from_slice(&[p.x, p.y, p.z]);
                    coords.extend([u.x, u.y, v.x, v.y]);
                    extent = [u.x.abs() + v.x.abs(), u.y.abs() + v.y.abs()];
                    let radius = coords[4].max(0.) / 2.;
                    accept(p.x.abs() + radius * extent[0] <= 1e8
                        && p.y.abs() + radius * extent[1] <= 1e8)?;
                }
                self.identity(item, paths, style)?;
                if !hidden {
                    let r = coords[4].max(0.) / 2.;
                    self.include(coords[0] - r * extent[0], coords[1] - r * extent[1]);
                    self.include(coords[0] + r * extent[0], coords[1] + r * extent[1]);
                }
                record(&mut self.data, 11, effective.value(), &coords)
            }
            EntityType::Line(line) if line.thickness == 0. && line.normal == Vector3::UNIT_Z => {
                let a = frame.point(line.start);
                let b = frame.point(line.end);
                accept((a.x - b.x).hypot(a.y - b.y) > 1e-8)?;
                self.identity(item, paths, style)?;
                self.include(a.x, a.y);
                self.include(b.x, b.y);
                stroke(
                    &mut self.data,
                    doc,
                    item,
                    if self.dimension { 0x41 } else { 1 },
                    effective,
                    &[a.x, a.y, a.z, b.x, b.y, b.z],
                )
            }
            EntityType::Circle(circle)
                if circle.thickness == 0. && circle.normal == Vector3::UNIT_Z
                    && !self.inside_clip && frame.circle_scale().is_ok() =>
            {
                let p = frame.point(circle.center);
                let r = circle.radius * frame.circle_scale()?;
                accept(r > 1e-8)?;
                self.identity(item, paths, style)?;
                self.include(p.x - r, p.y - r);
                self.include(p.x + r, p.y + r);
                stroke(&mut self.data, doc, item, 2, effective, &[p.x, p.y, p.z, r])
            }
            EntityType::Arc(_) | EntityType::Ellipse(_) | EntityType::Circle(_) => {
                let placed = !self.path.is_empty();
                if placed {
                    accept(!self.dimension)?;
                }
                let (kind, values, [left, bottom, right, top]) =
                    crate::curve::encode_in_frame(item, placed.then_some(frame))?;
                self.identity(item, paths, style)?;
                self.include(left, bottom);
                self.include(right, top);
                stroke(&mut self.data, doc, item, kind, effective, &values)
            }
            EntityType::LwPolyline(p) if marked_pen => {
                // A model-space stroke carries a zero-depth identity in a
                // drawing with INSERTs. Nested strokes are never editable.
                accept(
                    self.styled
                        && self.path.is_empty()
                        && !self.dimension
                        && !self.inside_clip
                        && layer.is_visible()
                        && !layer.is_locked()
                        && c.linetype.is_empty()
                        && !p.plinegen
                        && p.constant_width == 0.
                        && p.vertices.iter().all(|v| v.vertex_id == 0),
                )?;
                self.identity(item, paths, style)?;
                pen(&mut self.data, p, effective.value(), &mut self.pens)?;
                for v in &p.vertices {
                    let r = v.start_width.max(v.end_width) * 0.5;
                    let at = v.location;
                    accept(at.x.abs() + r <= 1e8 && at.y.abs() + r <= 1e8)?;
                    self.include(at.x - r, at.y - r);
                    self.include(at.x + r, at.y + r);
                }
                Ok(())
            }
            EntityType::Polyline3D(path) => {
                let n = path.vertices.len();
                accept(!self.dimension && !crate::import_style::annotation_layer(&c.layer)
                    && (2..=4096).contains(&n) && (!path.flags.closed || n >= 3)
                    && matches!(path.flags.to_bits(), 8 | 9)
                    && path.default_start_width == 0. && path.default_end_width == 0.)?;
                self.placed_path_cost += n;
                accept(self.placed_path_cost <= 65_536 && self.data.len() + 3 + 24*n <= crate::LIMIT)?;
                self.identity(item, paths, style)?;
                record(&mut self.data, 21, effective.value(), &[])?;
                self.data.push(u8::from(path.flags.closed));
                self.data.extend_from_slice(&(n as u16).to_le_bytes());
                for v in &path.vertices {
                    accept(matches!(v.flags, 0 | 32))?;
                    let q = frame.point(v.position);
                    self.include(q.x, q.y);
                    crate::simple_plan::numbers(&mut self.data, &[q.x, q.y, q.z])?;
                }
                Ok(())
            }
            EntityType::LwPolyline(_) | EntityType::Polyline2D(_) => {
                let legacy;
                let polyline = match item {
                    EntityType::LwPolyline(p) => p,
                    EntityType::Polyline2D(p) => {
                        accept(!crate::import_style::annotation_layer(&c.layer))?;
                        legacy = crate::polyline::legacy(p)?;
                        &legacy
                    }
                    _ => unreachable!(),
                };
                let (payload, [left, bottom, right, top]) = if self.path.is_empty() {
                    if c.layer == crate::foreign::NAME {
                        crate::foreign::editable_path(doc, c.handle)?;
                    }
                    crate::polyline::encode(polyline)?
                } else {
                    accept(!self.dimension && !crate::import_style::annotation_layer(&c.layer))?;
                    let (bytes, cost) = crate::polyline::dense_cost(polyline)?;
                    if self.inside_clip {
                        // A strip triangle may split across up to 128 boundary vertices.
                        self.clipped_path_cost += cost;
                        accept(self.clipped_path_cost <= 8192)?;
                    }
                    self.placed_path_cost += cost;
                    accept(self.placed_path_cost <= 65_536 && self.data.len() + bytes <= crate::LIMIT)?;
                    crate::polyline::placed(polyline, &frame)?
                };
                self.identity(item, paths, style)?;
                self.include(left, bottom);
                self.include(right, top);
                stroke(&mut self.data, doc, item, 10, effective, &[])?;
                self.data.extend_from_slice(&payload);
                Ok(())
            }
            EntityType::Spline(s) => {
                accept(!self.inside_clip && !self.dimension
                    && !crate::import_style::annotation_layer(&c.layer))?;
                let (degree, points) = spline_layout(s)?;
                // Nonuniform scaling changes the fit solver's chord lengths.
                accept(degree > 0 || self.path.is_empty())?;
                let count = points.len();
                accept(count <= SPLINE_POINTS - self.spline_points)?;
                self.spline_points += count;
                self.identity(item, paths, style)?;
                record(&mut self.data, 20, effective.value(), &[])?;
                self.data.push(degree as u8);
                self.data.extend_from_slice(&(count as u16).to_le_bytes());
                for (i, p) in points.iter().enumerate() {
                    accept(p.z == 0.)?;
                    let q = frame.point(*p);
                    let weight = s.weights.get(i).copied().unwrap_or(1.);
                    accept(q.z == 0. && weight >= 1e-12)?;
                    crate::simple_plan::numbers(&mut self.data, &[q.x, q.y, weight])?;
                    self.include(q.x, q.y);
                }
                if degree > 0 {
                    crate::simple_plan::numbers(&mut self.data, &s.knots)
                } else {
                    let (a, b) = (s.begin_tangent, s.end_tangent);
                    accept(a.z == 0. && b.z == 0.)?;
                    crate::simple_plan::numbers(&mut self.data, &[a.x, a.y, b.x, b.y])
                }
            }
            EntityType::PolyfaceMesh(_) | EntityType::PolygonMesh(_) => {
                accept(!self.inside_clip && !self.dimension && !crate::import_style::annotation_layer(&c.layer))?;
                let (vertices, faces) = super::mesh::dimensions(item)?;
                self.mesh_vertices += vertices;
                self.mesh_faces += faces;
                accept(self.mesh_vertices <= super::mesh::LIMIT && self.mesh_faces <= super::mesh::LIMIT)?;
                self.identity(item, paths, style)?;
                record(&mut self.data, 22, effective.value(), &[])?;
                let [left, bottom, right, top] = super::mesh::encode(item, &frame, &mut self.data)?;
                self.include(left, bottom);
                self.include(right, top);
                Ok(())
            }
            EntityType::Face3D(face) => {
                accept(!self.inside_clip && !self.dimension && face.invisible_edges.bits() <= 15)?;
                let points = [face.first_corner, face.second_corner, face.third_corner, face.fourth_corner]
                    .map(|point| frame.point(point));
                self.identity(item, paths, style)?;
                record(&mut self.data, 19, effective.value(), &[])?;
                // Keep the repeated fourth corner of triangles and each vertex's elevation.
                for p in points {
                    self.include(p.x, p.y);
                    crate::simple_plan::numbers(&mut self.data, &[p.x, p.y, p.z])?;
                }
                Ok(())
            }
            EntityType::Solid(s) => {
                accept(!self.inside_clip && !self.dimension && s.thickness.is_finite()
                    && (s.thickness == 0. || self.display_only)
                    && s.normal == Vector3::UNIT_Z)?;
                let corners = [s.first_corner, s.second_corner, s.third_corner, s.fourth_corner];
                accept(corners.iter().all(|p| p.z == s.first_corner.z))?;
                let [a, b, c, d] = corners.map(|point| frame.point(point));
                self.identity(item, paths, style)?;
                for point in [a, b, c, d] {
                    self.include(point.x, point.y);
                }
                // DWG stores a triangle strip, not perimeter order. A triangle
                // repeats its third corner and TRACE omits the two strokes.
                let tag = if s.is_trace { 17 } else { 16 };
                record(&mut self.data, tag, effective.value(),
                    &[a.z, a.x, a.y, b.x, b.y, c.x, c.y, d.x, d.y])
            }
            EntityType::Hatch(hatch) => {
                accept(!self.dimension && !self.inside_clip && hatch.elevation.abs() <= 1e8
                    && (!hatch.is_associative || self.path.is_empty()))?;
                let origin = frame.point(Vector3::new(0., 0., hatch.elevation));
                let mut work = 0.;
                let (payload, [left, bottom, right, top]) =
                    crate::hatch::packet(hatch, origin.z, &mut work)?;
                self.identity(item, paths, style)?;
                record(&mut self.data, 7, effective.value(), &[])?;
                if !self.path.is_empty() {
                    // Keep bulges, islands and pattern rows in block coordinates.
                    let [u, v] = frame.basis();
                    let longest = u.length().max(v.length());
                    self.placed_hatch_bytes += payload.len();
                    self.placed_hatch_work += work;
                    accept(self.placed_hatch_bytes <= 1024 * 1024
                        && self.placed_hatch_work <= 250_000.
                        && longest <= 1e8 && u.cross(&v).abs() > 1e-8 * longest)?;
                    crate::simple_plan::numbers(&mut self.data,
                        &[origin.x, origin.y, u.x, u.y, v.x, v.y])?;
                }
                for x in [left, right] {
                    for y in [bottom, top] {
                        let p = frame.point(Vector3::new(x, y, hatch.elevation));
                        accept(p.x.abs() <= 1e8 && p.y.abs() <= 1e8)?;
                        self.include(p.x, p.y);
                    }
                }
                self.data.extend_from_slice(&payload);
                Ok(())
            }
            EntityType::Dimension(dimension) => {
                use acadrust::entities::Dimension;
                let base = dimension.base();
                accept(
                    paths
                        && self.path.is_empty()
                        && matches!(&**dimension, Dimension::Linear(_) | Dimension::Aligned(_))
                        && base.normal == Vector3::UNIT_Z
                        && base.insertion_point == Vector3::ZERO
                        && base.insertion_scale == Vector3::new(1., 1., 1.)
                        && base.insertion_rotation == 0.
                        && base.actual_measurement.is_finite()
                        && base.block_name.starts_with("*D"),
                )?;
                // The reader can renumber anonymous blocks. Resolve the local
                // name and retain the original dimension and member handles.
                let block = doc.block_records.get(&base.block_name).ok_or(SKIP)?;
                let flags = &block.flags;
                accept(
                    flags.anonymous
                        && !flags.has_attributes
                        && !flags.is_external
                        && !flags.is_xref
                        && !flags.is_xref_overlay
                        && !flags.is_xref_unloaded
                        && block.xref_path.is_empty()
                        && block.base_point == Vector3::ZERO
                        && !block.entity_handles.is_empty(),
                )?;
                self.path.push(Step {
                    definition: block.handle,
                    insert: c.handle,
                    layer: layer.handle,
                    ink,
                    row: 0,
                    column: 0,
                });
                self.dimension = true;
                for &id in &block.entity_handles {
                    let member = doc.get_entity(id).ok_or(SKIP)?;
                    accept(matches!(
                        member,
                        EntityType::Line(_) | EntityType::Text(_) | EntityType::MText(_)
                    ))?;
                    self.visit(order, doc, member, block.handle, active, frame)?;
                }
                self.dimension = false;
                self.path.pop();
                Ok(())
            }
            EntityType::AttributeDefinition(_) | EntityType::AttributeEntity(_) => {
                accept(!self.path.is_empty() && !self.inside_clip && !self.dimension
                    && !crate::import_style::annotation_layer(&c.layer))?;
                if let Some(text) = crate::label::attribute(item)? {
                    self.visit(order, doc, &text, owner, inherited, frame)?;
                }
                Ok(())
            }
            EntityType::Text(_) | EntityType::MText(_) => {
                if self.dimension {
                    accept(!matches!(item, EntityType::MText(t) if t.rectangle_width != 0.))?;
                }
                let mut payload = crate::label::encode(doc, item)?;
                let p = if !self.path.is_empty() && !self.dimension {
                    accept(!self.inside_clip && !crate::import_style::annotation_layer(&c.layer))?;
                    let (anchor, axes) = crate::label::placed(item, frame)?;
                    crate::simple_plan::numbers(&mut payload, &axes)?;
                    self.placed_label_bytes += payload.len();
                    accept(self.placed_label_bytes <= 256 * 1024)?;
                    anchor
                } else {
                    match item {
                        EntityType::Text(text) => crate::label::text_placement(text)?.anchor,
                        EntityType::MText(text) => text.insertion_point,
                        _ => unreachable!(),
                    }
                };
                self.identity(item, paths, style)?;
                self.include(p.x, p.y);
                record(
                    &mut self.data,
                    if self.dimension { 0x46 } else { 6 },
                    effective.value(),
                    &[p.x, p.y, p.z],
                )?;
                self.data.extend_from_slice(&payload);
                Ok(())
            }
            EntityType::Insert(insert) => {
                let block = doc.block_records.get(&insert.block_name).ok_or(SKIP)?;
                let flags = &block.flags;
                accept(
                    paths
                        && self.path.len() < MAX_DEPTH
                        && !block.name.starts_with('*')
                        && !block.name.contains('|')
                        && !block.entity_handles.is_empty()
                        && !flags.anonymous
                        && !flags.is_xref
                        && !flags.is_xref_overlay
                        && !flags.is_external
                        && !flags.is_xref_unloaded
                        && block.xref_path.is_empty()
                        && insert.view_rep_handle.is_none()
                        && insert.seqend_handle.is_some() == insert.has_attributes()
                        && !self.path.iter().any(|s| s.definition == block.handle),
                )?;
                accept(insert.row_count > 0 && insert.column_count > 0)?;
                // Coincident copies occupy a single cell in the reference viewer.
                let rows = if insert.row_spacing == 0. { 1 } else { insert.row_count };
                let columns = if insert.column_spacing == 0. { 1 } else { insert.column_count };
                let cells = usize::from(rows) * usize::from(columns);
                accept(cells > 0 && cells <= 8192 - self.placements)?;
                accept(!self.inside_clip || cells == 1)?;
                if insert.has_attributes() {
                    accept(!self.inside_clip && c.xdictionary_handle.is_none()
                        && insert.attributes.len() <= 128)?;
                    let mut tags = HashSet::new();
                    for &id in &block.entity_handles {
                        if let Some(EntityType::AttributeDefinition(a)) = doc.get_entity(id) {
                            accept(tags.insert(a.tag.to_uppercase()))?;
                        }
                    }
                    for attr in &insert.attributes {
                        accept(tags.remove(&attr.tag.to_uppercase()))?;
                    }
                }
                self.placements += cells;
                let clipped = c.xdictionary_handle.is_some();
                if clipped {
                    accept(cells == 1 && self.path.is_empty() && self.clips.len() < 128)?;
                    let mut clip = crate::filter::encode(doc, insert, block.base_point)?;
                    if self.styled {
                        clip.extend_from_slice(&ink);
                    }
                    self.clips.push(clip);
                    self.inside_clip = true;
                }
                for row in 0..rows {
                    for column in 0..columns {
                        let (next, attributes) = frame.cell_frames(insert, block.base_point, row, column)?;
                        self.path.push(Step {
                            definition: block.handle,
                            insert: c.handle,
                            layer: layer.handle,
                            ink,
                            row,
                            column,
                        });
                        for &id in order.members(block.handle, &block.entity_handles) {
                            self.visit(
                                order,
                                doc,
                                doc.get_entity(id).ok_or(SKIP)?,
                                block.handle,
                                active,
                                next,
                            )?;
                        }
                        // ATTRIB is already in the parent coordinate system.
                        // Keep INSERT layer inheritance but resolve ByBlock against its parent.
                        if insert.has_attributes() {
                            self.path.last_mut().ok_or(SKIP)?.ink = parent;
                            for a in &insert.attributes {
                                let child = EntityType::AttributeEntity(a.clone());
                                self.visit(order, doc, &child, c.handle, active, attributes)?;
                                // Folded children are not block table members.
                                accept(self.members.remove(&a.common.handle))?;
                            }
                        }
                        self.path.pop();
                    }
                }
                if clipped {
                    self.inside_clip = false;
                }
                Ok(())
            }
            _ => Err(SKIP.into()),
        }
    }
}
