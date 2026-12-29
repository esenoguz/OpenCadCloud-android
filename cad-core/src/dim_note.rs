//! LINEAR and ALIGNED dimensions with a private four-member *D picture.
use crate::{dim_packet, ensure_draft_layer, read, simple_plan, verified, Result};
use acadrust::{
    entities::{
        AttachmentPoint, Block, BlockEnd, Dimension, DimensionAligned, DimensionLinear, Line, MText,
    },
    tables::BlockRecord,
    types::{Color, Handle, LineWeight, Vector3},
    CadDocument, EntityType,
};
use std::f64::consts::FRAC_PI_2;

pub(crate) const LAYER: &str = "OpenCadCloud-Dimension";
const INVALID: &str = "Ölçü verisi doğrulanamadı.";
const LIMIT: f64 = 1e8;

// The exact ACAD EED section from dimension_style.h. DIMSE1, DIMSE2, DIMTSZ,
// DIMTXT and DIMSCALE are local to this dimension, leaving DIMSTYLE untouched.
pub(crate) fn drawing_dstyle(doc:&CadDocument, height:f64)->Vec<u8> {
    if doc.version < acadrust::types::DxfVersion::AC1021 {
        let page = acadrust::io::dxf::code_page::dwg_code_page_index(&doc.header.code_page);
        return legacy_dstyle(page, height);
    }
    dstyle(height)
}

// The legacy EED string has a byte count and a big-endian code page.
pub(crate) fn legacy_dstyle(page:u16, height:f64)->Vec<u8> {
    let mut raw=vec![0,6];
    raw.extend(page.to_be_bytes());
    raw.extend(b"DSTYLE");
    finish_dstyle(raw,height)
}

pub(crate) fn legacy_override(raw:&[u8])->bool {
    if raw.len()!=62 {return false;}
    let height=f64::from_le_bytes(raw[40..48].try_into().unwrap());
    let page=u16::from_be_bytes([raw[2],raw[3]]);
    matches!(page,30|33) && height.is_finite() && height>0. && raw==legacy_dstyle(page,height)
}

pub(crate) fn dstyle(height: f64) -> Vec<u8> {
    let mut raw = Vec::with_capacity(67);
    raw.extend_from_slice(&[0, 6, 0]);
    for unit in "DSTYLE".encode_utf16() {
        raw.extend_from_slice(&unit.to_le_bytes());
    }
    finish_dstyle(raw,height)
}

fn finish_dstyle(mut raw:Vec<u8>,height:f64)->Vec<u8> {
    raw.extend_from_slice(&[2, 0]);
    for key in [75, 76] {
        raw.extend_from_slice(&[70, key, 0, 70, 1, 0]);
    }
    for (key, value) in [(142, height * 0.5), (140, height), (40, 1.0)] {
        raw.extend_from_slice(&[70, key, 0, 40]);
        raw.extend_from_slice(&value.to_le_bytes());
    }
    raw.extend_from_slice(&[2, 1]);
    raw
}

pub(crate) struct Geometry {
    pub lines: [(Vector3, Vector3); 3],
    pub mid: Vector3,
    pub axis: Vector3,
    pub rotation: f64,
    pub value: f64,
}

impl Geometry {
    // Keep extension points and picture placement independent of text direction.
    // Match the editor's upright label when the second point is on the left.
    pub fn label_axis(&self) -> Vector3 {
        if self.axis.x < 0. {
            // Subtraction keeps horizontal +0.0 stable across DWG serialization.
            Vector3::new(-self.axis.x, 0. - self.axis.y, 0.)
        } else {
            self.axis
        }
    }
}

fn planar(p: Vector3) -> bool {
    p.x.abs() <= LIMIT && p.y.abs() <= LIMIT && p.z == 0.
}

pub(crate) fn geometry(
    kind: u8,
    a: Vector3,
    b: Vector3,
    loc: Vector3,
    height: f64,
) -> Result<Geometry> {
    let length = (b.x - a.x).hypot(b.y - a.y);
    if ![a, b, loc].into_iter().all(planar)
        || !(height > 0. && height * 12. <= LIMIT)
        || length <= 1e-12
    {
        return Err(INVALID.into());
    }
    let (first, second, rotation) = match kind {
        3 => {
            let mid = (a + b) * 0.5;
            if (loc.x - mid.x).abs() > (loc.y - mid.y).abs() {
                (
                    Vector3::new(loc.x, a.y, 0.),
                    Vector3::new(loc.x, b.y, 0.),
                    FRAC_PI_2,
                )
            } else {
                (
                    Vector3::new(a.x, loc.y, 0.),
                    Vector3::new(b.x, loc.y, 0.),
                    0.,
                )
            }
        }
        4 => {
            let (ux, uy) = ((b.x - a.x) / length, (b.y - a.y) / length);
            let offset = (loc.x - a.x) * -uy + (loc.y - a.y) * ux;
            let shift = Vector3::new(-uy * offset, ux * offset, 0.);
            (a + shift, b + shift, 0.)
        }
        _ => return Err(INVALID.into()),
    };
    let delta = second - first;
    let value = delta.x.hypot(delta.y);
    if !(value > 1e-12 && value <= LIMIT) {
        return Err(INVALID.into());
    }
    let axis = delta / value;
    let normal = Vector3::new(-axis.y, axis.x, 0.);
    let mid = (first + second) * 0.5 + normal * height;
    let tick = (axis + normal) * (height * 0.5);
    let lines = [
        (first, second),
        (first - tick, first + tick),
        (second - tick, second + tick),
    ];
    if !planar(mid) || !lines.iter().all(|&(u, v)| planar(u) && planar(v) && u != v) {
        return Err(INVALID.into());
    }
    Ok(Geometry {
        lines,
        mid,
        axis,
        rotation,
        value,
    })
}

struct Draft {
    kind: u8,
    height: f64,
    a: Vector3,
    b: Vector3,
    loc: Vector3,
}

fn parse(input: &[u8]) -> Result<Draft> {
    let raw = std::str::from_utf8(input).map_err(|_| INVALID)?;
    let mut fields = raw.strip_suffix('\n').ok_or(INVALID)?.split(' ');
    let kind = match fields.next() {
        Some("3") => 3,
        Some("4") => 4,
        _ => return Err(INVALID.into()),
    };
    if fields.next() != Some("0") {
        return Err(INVALID.into());
    }
    let height = fields.next().and_then(|s| s.parse().ok()).ok_or(INVALID)?;
    if fields.next() != Some("3") {
        return Err(INVALID.into());
    }
    let mut point = || -> Result<Vector3> {
        let mut number = || {
            fields
                .next()
                .and_then(|s| s.parse::<f64>().ok())
                .ok_or(INVALID)
        };
        Ok(Vector3::new(number()?, number()?, 0.))
    };
    let draft = Draft {
        kind,
        height,
        a: point()?,
        b: point()?,
        loc: point()?,
    };
    if fields.next().is_some() {
        return Err(INVALID.into());
    }
    Ok(draft)
}

fn display(
    doc: &mut CadDocument,
    id: Handle,
    layer: Handle,
    color: u8,
    g: &Geometry,
    height: f64,
) -> Result<String> {
    let owner = doc.allocate_handle();
    // DWG stores a bare *D and readers assign an ordinal. An existing ordinal
    // may coincide with the retained dimension handle after a later edit.
    let mut name = format!("*D{}", id.value());
    if doc.block_records.contains(&name) {
        name = format!("*D{}", owner.value());
    }
    let mut block = BlockRecord::new(&name);
    block.handle = owner;
    block.flags.anonymous = true;
    doc.block_records.add(block).map_err(|e| e.to_string())?;
    let mut label = MText::with_value(format!("{:.2}", g.value), g.mid);
    label.height = height;
    label.attachment_point = AttachmentPoint::MiddleCenter;
    label.rectangle_width = g.value.max(12. * height);
    label.extents_width = label.rectangle_width;
    label.extents_height = doc.header.text_height;
    let direction = g.label_axis();
    label.rotation = direction.y.atan2(direction.x);
    label.dwg_x_direction = Some(direction);
    let mut add = |mut item: EntityType| -> Result<Handle> {
        let c = item.common_mut();
        c.owner_handle = owner;
        c.layer = LAYER.into();
        c.layer_handle = Some(layer);
        c.line_weight = LineWeight::W0_25;
        c.color = Color::Index(color);
        doc.add_entity(item).map_err(|e| e.to_string())
    };
    let begin = add(EntityType::Block(Block::new(&name, Vector3::ZERO)))?;
    for (a, b) in g.lines {
        add(EntityType::Line(Line::from_coords(
            a.x, a.y, 0., b.x, b.y, 0.,
        )))?;
    }
    add(EntityType::MText(Box::new(label)))?;
    let end = add(EntityType::BlockEnd(BlockEnd::new()))?;
    let block = doc.block_records.get_mut(&name).ok_or(INVALID)?;
    block.block_entity_handle = begin;
    block.block_end_handle = end;
    // The dimension links to its picture by a hard pointer, never an INSERT.
    if begin.value() != owner.value() + 1
        || end.value() != owner.value() + 6
        || block.entity_handles.len() != 4
    {
        return Err(INVALID.into());
    }
    Ok(name)
}

fn write(doc: &mut CadDocument, target: Handle, color: u8, draft: Draft) -> Result<()> {
    let Draft {
        kind,
        height,
        a,
        b,
        loc,
    } = draft;
    let g = geometry(kind, a, b, loc, height)?;
    if doc.next_handle().max(doc.header.handle_seed) >= i64::MAX as u64 - 9 {
        return Err(INVALID.into());
    }
    ensure_draft_layer(doc, LAYER)?;
    doc.assign_table_entry_handles();
    let layer = doc.layers.get(LAYER).ok_or(INVALID)?.handle;
    let app = doc.app_ids.get("ACAD").ok_or(INVALID)?.handle;
    let mut dim = if kind == 3 {
        let mut d = DimensionLinear::rotated(a, b, g.rotation);
        d.definition_point = loc;
        Dimension::Linear(d)
    } else {
        let mut d = DimensionAligned::new(a, b);
        d.definition_point = loc;
        Dimension::Aligned(d)
    };
    let base = dim.base_mut();
    if target.is_null() {
        base.common.handle = doc.allocate_handle();
        base.common.owner_handle = doc.header.model_space_block_handle;
        base.common.layer = LAYER.into();
        base.common.layer_handle = Some(layer);
        base.common.line_weight = LineWeight::W0_25;
        base.style_name = doc.header.current_dimstyle_name.clone();
    } else {
        let Some(EntityType::Dimension(old)) = doc.get_entity_mut(target) else {
            return Err(INVALID.into());
        };
        base.common = old.base().common.clone();
        base.style_name = old.base().style_name.clone();
    }
    let style = doc.dim_styles.get(&base.style_name).ok_or(INVALID)?;
    if style.handle.is_null()
        || app.is_null()
        || (target.is_null() && style.handle != doc.header.current_dimstyle_handle)
    {
        return Err(INVALID.into());
    }
    base.common.color = Color::Index(color);
    // On read, ACadRust keeps both raw and decoded ACAD data. Replace both,
    // otherwise the old decoded override can take precedence on save.
    base.common.extended_data = Default::default();
    base.common
        .extended_data
        .raw_dwg_eed
        .push((app.value(), drawing_dstyle(doc,height)));
    base.definition_point = loc;
    base.text_middle_point = g.mid;
    base.actual_measurement = g.value;
    base.dwg_flags_byte = 2;
    base.text_user_positioned = true;
    base.block_name = display(doc, base.common.handle, layer, color, &g, height)?;
    let item = EntityType::Dimension(Box::new(dim));
    if target.is_null() {
        doc.add_entity(item).map_err(|e| e.to_string())?;
    } else {
        *doc.get_entity_mut(target).ok_or(INVALID)? = item;
    }
    Ok(())
}

fn retire(doc: &mut CadDocument, target: Handle, replacement: Option<&Draft>) -> Result<()> {
    let group = dim_packet::groups(doc, true)?
        .remove(&target)
        .ok_or(INVALID)?;
    let Some(EntityType::Dimension(d)) = doc.get_entity(target) else {
        return Err(INVALID.into());
    };
    let kind = match d.as_ref() {
        Dimension::Linear(_) => 3,
        Dimension::Aligned(_) => 4,
        _ => return Err(INVALID.into()),
    };
    if replacement.is_some_and(|r| r.kind != kind) {
        return Err(INVALID.into());
    }
    let name = d.base().block_name.clone();
    let block = doc.block_records.get(&name).ok_or(INVALID)?;
    let begin = block.block_entity_handle;
    let end = block.block_end_handle;
    if block.handle != group.block
        || !block.insert_handles.is_empty()
        || block.entity_handles != group.members
        || group.members.len() != 4
        || !matches!(doc.get_entity(begin), Some(EntityType::Block(b)) if b.common.owner_handle == group.block)
        || !matches!(doc.get_entity(end), Some(EntityType::BlockEnd(b)) if b.common.owner_handle == group.block)
    {
        return Err(INVALID.into());
    }
    let mut handles = group.members;
    if replacement.is_none() {
        handles.push(target);
    }
    let visible = handles.len();
    let count = doc.entity_count();
    handles.extend([begin, end]);
    if doc.remove_entities(handles).len() != visible + 2
        || doc.entity_count() + visible != count
        || doc.block_records.remove(&name).is_none()
    {
        return Err(INVALID.into());
    }
    Ok(())
}

pub(crate) fn apply(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    simple_plan::encode(bytes)?;
    let mut doc = read(bytes)?;
    apply_in(&mut doc, payload)?;
    let output = verified(&mut doc)?;
    simple_plan::encode(&output)?;
    Ok(output)
}

pub(crate) fn apply_in(doc: &mut CadDocument, payload: &[u8]) -> Result<()> {
    let (header, raw) = payload.split_at_checked(10).ok_or(INVALID)?;
    let op = header[0];
    let id = u64::from_le_bytes(header[1..9].try_into().map_err(|_| INVALID)?);
    let target = Handle::new(id);
    let color = header[9];
    if op > 2
        || (op == 0) != (id == 0)
        || target.value() != id
        || !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        || raw.len() > 1024
        || (op == 2) != raw.is_empty()
    {
        return Err(INVALID.into());
    }
    let draft = if op == 2 { None } else { Some(parse(raw)?) };
    if op != 0 {
        retire(doc, target, draft.as_ref())?;
    }
    if let Some(draft) = draft {
        write(doc, target, color, draft)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const LINEAR: &str = "3 0 2 3 0 0 20 3 10 15\n";
    const VERTICAL: &str = "3 0 3 3 5 10 8 30 50 20\n";
    const ALIGNED: &str = "4 0 1 3 0 0 3 4 -2.5 5\n";

    fn packet(op: u8, target: Handle, draft: &str) -> Vec<u8> {
        let mut out = vec![op];
        out.extend_from_slice(&target.value().to_le_bytes());
        out.push(30);
        out.extend_from_slice(draft.as_bytes());
        out
    }

    #[test]
    fn native_style_and_diagonal_projection() {
        let raw = dstyle(2.5);
        assert_eq!(raw.len(), 67);
        assert_eq!(&raw[45..53], &2.5f64.to_le_bytes());
        let d = parse(ALIGNED.as_bytes()).unwrap();
        let g = geometry(d.kind, d.a, d.b, d.loc, d.height).unwrap();
        assert_eq!(
            g.lines[0],
            (Vector3::new(-4., 3., 0.), Vector3::new(-1., 7., 0.))
        );
        assert_eq!(g.value, 5.);
        assert_eq!(g.axis, Vector3::new(0.6, 0.8, 0.));
    }

    #[test]
    fn reversed_labels_are_upright_and_legacy_axes_still_read() {
        for body in ["3 0 2 3 20 3 0 0 10 15\n", "4 0 1 3 3 4 0 0 -2.5 5\n"] {
            let bytes = apply(&crate::blank().unwrap(), &packet(0, Handle::NULL, body)).unwrap();
            let mut doc = read(&bytes).unwrap();
            let group = dim_packet::groups(&doc, true)
                .unwrap()
                .into_values()
                .next()
                .unwrap();
            let label = group.members[3];
            let Some(EntityType::MText(t)) = doc.get_entity_mut(label) else {
                panic!("missing text")
            };
            let axis = t.dwg_x_direction.unwrap();
            assert!(axis.x > 0.);
            let old = Vector3::new(-axis.x, -axis.y, 0.);
            t.dwg_x_direction = Some(old);
            t.rotation = old.y.atan2(old.x);
            assert!(dim_packet::groups(&doc, true).is_ok());
            if let Some(EntityType::MText(t)) = doc.get_entity_mut(label) {
                t.dwg_x_direction = Some(Vector3::UNIT_Y);
            }
            assert!(dim_packet::groups(&doc, true).is_err());
        }
    }

    #[test]
    fn true_dimension_and_explicit_picture_survive_roundtrip() {
        let bytes = apply(&crate::blank().unwrap(), &packet(0, Handle::NULL, LINEAR)).unwrap();
        let doc = read(&bytes).unwrap();
        let Some(EntityType::Dimension(d)) = doc.model_space_entities().next() else {
            panic!("missing DIMENSION")
        };
        let Dimension::Linear(linear) = d.as_ref() else {
            panic!("wrong type")
        };
        let base = &linear.base;
        assert_eq!(base.actual_measurement, 20.);
        assert_eq!(base.text_middle_point, Vector3::new(10., 17., 0.));
        assert_eq!(base.definition_point, Vector3::new(10., 15., 0.));
        assert_eq!(base.dwg_flags_byte, 2);
        assert_eq!(base.common.extended_data.raw_dwg_eed[0].1, dstyle(2.));
        let block = doc.block_records.get(&base.block_name).unwrap();
        assert!(block.flags.anonymous && block.insert_handles.is_empty());
        assert_eq!(block.entity_handles.len(), 4);
        let Some(EntityType::MText(t)) = doc.get_entity(block.entity_handles[3]) else {
            panic!("missing label")
        };
        assert_eq!(t.value, "20.00");
        assert_eq!(t.rectangle_width, 24.);
    }

    #[test]
    fn edits_replace_only_the_selected_picture_and_preserve_other_dimensions() {
        let bytes = apply(&crate::sample().unwrap(), &packet(0, Handle::NULL, LINEAR)).unwrap();
        let bytes = apply(&bytes, &packet(0, Handle::NULL, ALIGNED)).unwrap();
        let doc = read(&bytes).unwrap();
        let mut groups = dim_packet::groups(&doc, true).unwrap();
        let handle = *groups.keys().min().unwrap();
        let old = groups.remove(&handle).unwrap();
        assert!(apply(&bytes, &packet(1, handle, ALIGNED)).is_err());
        assert!(apply(&bytes, &packet(2, old.members[0], "")).is_err());
        let bytes = apply(&bytes, &packet(1, handle, VERTICAL)).unwrap();
        let doc = read(&bytes).unwrap();
        assert!(old.members.iter().all(|&h| doc.get_entity(h).is_none()));
        let Some(EntityType::Dimension(d)) = doc.get_entity(handle) else {
            panic!("lost identity")
        };
        assert!(matches!(d.as_ref(), Dimension::Linear(line) if line.rotation == FRAC_PI_2));
        assert_eq!(d.base().common.extended_data.raw_dwg_eed[0].1, dstyle(3.));
        let bytes = apply(&bytes, &packet(2, handle, "")).unwrap();
        let bytes = crate::draft_line(&bytes, [1., 2., 3., 4.], 7).unwrap();
        assert!(dim_packet::groups(&read(&bytes).unwrap(), true).unwrap() == groups);
    }
}
