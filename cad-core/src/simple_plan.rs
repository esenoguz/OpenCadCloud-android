//! OCC1 transports only the lab's blank and sample plans, plus lines, text boxes and pen strokes.
//! The caller checks file provenance. A profile match alone cannot prove ownership.

use super::{
    box_note::LAYER as BOX_LAYER, cloud_note::LAYER as CLOUD_LAYER, dim_note::LAYER as DIM_LAYER,
    table_note::LAYER as TABLE_LAYER, Result,
};
use acadrust::entities::{LwPolyline, TextHorizontalAlignment, TextVerticalAlignment};
use acadrust::types::{Color, DxfVersion, LineWeight, Vector3};
use acadrust::{CadDocument, EntityType};
use std::collections::HashSet;

const LAYERS: [&str; 4] = ["0", "DUVAR", "AKS", "YAZI"];
const DRAFT_LAYER: &str = "OpenCadCloud";
const PEN_LAYER: &str = "OpenCadCloud-Drawing";
pub(super) const MAX_ENTITIES: usize = 20_000;
const MAX_STROKES: usize = 4_096;
const MAX_PEN_POINTS: usize = 100_000;
const UNSUPPORTED: &str = "Çizim, basit plan aktarımının kapsamı dışında.";

pub(super) const WALLS: [(f64, f64, f64, f64); 8] = [
    (0., 0., 420., 0.),
    (540., 0., 800., 0.),
    (800., 0., 800., 500.),
    (800., 500., 0., 500.),
    (0., 500., 0., 0.),
    (350., 500., 350., 200.),
    (350., 200., 220., 200.),
    (120., 200., 0., 200.),
];
pub(super) const LABELS: [(f64, f64, &str); 3] = [
    (110., 340., "ODA 01"),
    (507., 385., "ODA 02"),
    (54., 90., "HOL"),
];
const SAMPLE_COUNT: usize = WALLS.len() + 1 + LABELS.len();

fn ascii(out: &mut Vec<u8>, value: &str) -> Result<()> {
    if !value.is_ascii() || value.is_empty() || value.bytes().any(|b| b.is_ascii_control()) {
        return Err(UNSUPPORTED.into());
    }
    let len = u16::try_from(value.len()).map_err(|_| UNSUPPORTED)?;
    out.extend_from_slice(&len.to_le_bytes());
    out.extend_from_slice(value.as_bytes());
    Ok(())
}

pub(super) fn numbers(out: &mut Vec<u8>, values: &[f64]) -> Result<()> {
    for value in values {
        if !value.is_finite() || value.abs() > 1e8 {
            return Err(UNSUPPORTED.into());
        }
        out.extend_from_slice(&value.to_le_bytes());
    }
    Ok(())
}

pub(super) fn record(out: &mut Vec<u8>, kind: u8, layer: u64, values: &[f64]) -> Result<()> {
    out.push(kind);
    out.extend_from_slice(&layer.to_le_bytes());
    numbers(out, values)
}

pub(super) fn layers(
    out: &mut Vec<u8>,
    doc: &CadDocument,
    names: &[&str],
    styled: bool,
    drawing: bool,
) -> Result<()> {
    let mut handles = HashSet::new();
    out.extend_from_slice(&(names.len() as u32).to_le_bytes());
    for &name in names {
        let layer = doc.layers.get(name).ok_or(UNSUPPORTED)?;
        let authored = matches!(
            name,
            DRAFT_LAYER | PEN_LAYER | BOX_LAYER | CLOUD_LAYER | TABLE_LAYER | DIM_LAYER
        );
        let color = if authored {
            Color::Index(1)
        } else {
            Color::WHITE
        };
        if layer.name != name
            || layer.handle.is_null()
            || !handles.insert(layer.handle)
            || (!styled && (!layer.is_visible() || layer.is_locked()))
            || layer.flags.xref_dependent
            || (!styled && layer.color != color)
            || (authored && layer.line_weight != LineWeight::W1_00)
            || !layer.line_type.eq_ignore_ascii_case("Continuous")
            || (!styled && name == "0" && layer.handle != doc.header.current_layer_handle)
        {
            return Err(UNSUPPORTED.into());
        }
        out.extend_from_slice(&layer.handle.value().to_le_bytes());
        if styled {
            crate::import_style::layer_name(out, layer, drawing)?;
            out.extend_from_slice(&crate::import_style::layer(layer)?);
        } else {
            ascii(out, name)?;
        }
    }
    Ok(())
}

#[derive(Default)]
pub(super) struct PenBudget {
    strokes: usize,
    points: usize,
}

// Evaluate the final state after removals and additions. Unmarked drawing
// polylines share the same vertex budget as owned pen strokes.
pub(super) fn check_path_capacity(doc: &CadDocument) -> Result<()> {
    let mut budget = PenBudget::default();
    for item in doc.model_space_entities() {
        if let EntityType::LwPolyline(path) = item {
            if path.common.layer != PEN_LAYER {
                continue;
            }
            budget.strokes += usize::from(crate::pen::valid(doc, path));
            budget.points += path.vertices.len();
            if budget.strokes > MAX_STROKES || budget.points > MAX_PEN_POINTS {
                return Err(super::PLAN_CAPACITY.into());
            }
        }
    }
    Ok(())
}

pub(super) fn pen(
    out: &mut Vec<u8>,
    path: &LwPolyline,
    layer: u64,
    budget: &mut PenBudget,
) -> Result<()> {
    let count = path.vertices.len();
    if path.common.layer != PEN_LAYER
        || path.common.handle.is_null()
        || path.common.handle.value() > i64::MAX as u64
        || path.is_closed
        || path.normal != Vector3::UNIT_Z
        || path.elevation != 0.
        || path.thickness != 0.
        || !(2..=256).contains(&count)
        || budget.strokes >= MAX_STROKES
        || count > MAX_PEN_POINTS - budget.points
        || !(0.0..=1e8).contains(&path.constant_width)
        || path
            .vertices
            .windows(2)
            .any(|v| v[0].location == v[1].location)
    {
        return Err(UNSUPPORTED.into());
    }
    let color = match path.common.color {
        Color::Index(index @ (1..=9 | 30 | 40 | 110 | 150 | 200 | 230)) => index,
        _ => return Err(UNSUPPORTED.into()),
    };
    // Fixed pen weights are hundredths of a millimetre. Pressure uses geometric
    // widths in drawing units and a zero physical lineweight.
    let weight = path.common.line_weight;
    let pressure = match weight.value() {
        0 => true,
        13 | 15 | 25 | 30 | 40 | 50 | 60 | 70 | 90 | 100 | 120 | 140 | 158 | 200 | 211 => false,
        _ => return Err(UNSUPPORTED.into()),
    };
    let index = weight.to_dwg_index();
    if index > 23 || LineWeight::from_dwg_index(index) != weight {
        return Err(UNSUPPORTED.into());
    }

    record(out, 5, layer, &[])?;
    out.extend_from_slice(&path.common.handle.value().to_le_bytes());
    out.push(color);
    out.push(index);
    out.extend_from_slice(&(count as u16).to_le_bytes());
    let mut previous_end = None;
    for (i, vertex) in path.vertices.iter().enumerate() {
        if vertex.bulge != 0. {
            return Err(UNSUPPORTED.into());
        }
        let pair = (vertex.start_width, vertex.end_width);
        let (start, end) = if path.constant_width > 0. {
            // ACadRust reads omitted width pairs as zeros. Never replace a
            // conflicting explicit taper with a constant width.
            let uniform = (path.constant_width, path.constant_width);
            if pair != (0., 0.) && pair != uniform {
                return Err(UNSUPPORTED.into());
            }
            uniform
        } else {
            pair
        };
        if pressure {
            if start <= 0.
                || end <= 0.
                || previous_end.is_some_and(|width| width != start)
                || (i + 1 == count && start != end)
            {
                return Err(UNSUPPORTED.into());
            }
        } else if start != 0. || end != 0. {
            return Err(UNSUPPORTED.into());
        }
        numbers(out, &[vertex.location.x, vertex.location.y, start, end])?;
        previous_end = Some(end);
    }
    budget.strokes += 1;
    budget.points += count;
    Ok(())
}

// The sample prefix is fixed. Subsequent lines can also use the drafting layer.
fn entity(out: &mut Vec<u8>, item: &EntityType, layer: u64, slot: Option<usize>) -> Result<()> {
    let name = item.common().layer.as_str();
    match item {
        EntityType::Line(line) if line.normal == Vector3::UNIT_Z && line.thickness == 0. => {
            let (a, b) = (line.start, line.end);
            let valid = match slot {
                Some(i) => {
                    name == "DUVAR"
                        && a.z == 0.
                        && b.z == 0.
                        && WALLS.get(i) == Some(&(a.x, a.y, b.x, b.y))
                }
                None => matches!(name, "0" | DRAFT_LAYER) && (a.x - b.x).hypot(a.y - b.y) >= 1e-8,
            };
            if !valid {
                return Err(UNSUPPORTED.into());
            }
            let draft = name == DRAFT_LAYER;
            record(
                out,
                if draft { 4 } else { 1 },
                layer,
                &[a.x, a.y, a.z, b.x, b.y, b.z],
            )?;
            if draft {
                let color = line.common.color.index().ok_or(UNSUPPORTED)?;
                if !(1..=255).contains(&color) || line.common.line_weight != LineWeight::W0_25 {
                    return Err(UNSUPPORTED.into());
                }
                out.push(color as u8);
            }
            Ok(())
        }
        EntityType::Circle(circle) => {
            let p = circle.center;
            if slot != Some(WALLS.len())
                || name != "AKS"
                || circle.normal != Vector3::UNIT_Z
                || circle.thickness != 0.
                || (p.x, p.y, p.z, circle.radius) != (570., 245., 0., 68.)
            {
                return Err(UNSUPPORTED.into());
            }
            record(out, 2, layer, &[p.x, p.y, p.z, circle.radius])
        }
        EntityType::Text(text) => {
            let i = slot
                .and_then(|n| n.checked_sub(WALLS.len() + 1))
                .ok_or(UNSUPPORTED)?;
            let p = text.insertion_point;
            if name != "YAZI"
                || LABELS.get(i) != Some(&(p.x, p.y, text.value.as_str()))
                || p.z != 0.
                || text.height != 28.
                || text.normal != Vector3::UNIT_Z
                || text.rotation != 0.
                || text.thickness != 0.
                || text.oblique_angle != 0.
                || text.width_factor != 1.
                || text.generation_flags != 0
                || text.horizontal_alignment != TextHorizontalAlignment::Left
                || text.vertical_alignment != TextVerticalAlignment::Baseline
                || !text.style.eq_ignore_ascii_case("Standard")
            {
                return Err(UNSUPPORTED.into());
            }
            record(out, 3, layer, &[p.x, p.y, p.z, text.height])?;
            ascii(out, &text.value)
        }
        _ => Err(UNSUPPORTED.into()),
    }
}

pub(crate) fn encode(bytes: &[u8]) -> super::Result<Vec<u8>> {
    validated(bytes).map(|(_, packet)| packet)
}

pub(crate) fn validated(bytes: &[u8]) -> super::Result<(CadDocument, Vec<u8>)> {
    if !bytes.starts_with(b"AC1032") {
        return Err(UNSUPPORTED.into());
    }
    let doc = super::read(bytes)?;
    if doc.version != DxfVersion::AC1032 || doc.header.current_layer_name != "0" {
        return Err(UNSUPPORTED.into());
    }
    let model = doc.block_records.get("*Model_Space").ok_or(UNSUPPORTED)?;
    let count = model.entity_handles.len();
    let clouds = super::cloud_packet::groups(&doc, true)?;
    let tables = super::table_packet::groups(&doc, true)?;
    let dimensions = super::dim_packet::groups(&doc, true)?;
    let children = 4 * dimensions.len() + tables.values().map(|g| g.members.len()).sum::<usize>();
    if doc.block_records.len() != 2 + clouds.len() + tables.len() + dimensions.len()
        || doc.entity_count() > MAX_ENTITIES
        || doc.entity_count() != count + 2 * clouds.len() + children
    {
        return Err(UNSUPPORTED.into());
    }
    let sample = doc.layers.get("DUVAR").is_some();
    let mut names = if sample { LAYERS.to_vec() } else { vec!["0"] };
    for name in [
        DRAFT_LAYER,
        PEN_LAYER,
        BOX_LAYER,
        CLOUD_LAYER,
        TABLE_LAYER,
        DIM_LAYER,
    ] {
        if doc.layers.get(name).is_some() {
            names.push(name);
        }
    }
    if doc.layers.len() != names.len() || (sample && count < SAMPLE_COUNT) {
        return Err(UNSUPPORTED.into());
    }
    let units = u32::try_from(doc.header.insertion_units).map_err(|_| UNSUPPORTED)?;
    let mut out = Vec::with_capacity(96 + count * 57);
    out.extend_from_slice(b"OCC1");
    out.extend_from_slice(&units.to_le_bytes());
    out.extend_from_slice(&doc.header.current_layer_handle.value().to_le_bytes());
    layers(&mut out, &doc, &names, false, false)?;
    let boxes = super::box_packet::pairs(&doc)?;
    out.extend_from_slice(&((count - boxes.len()) as u32).to_le_bytes());
    let mut seen = HashSet::with_capacity(count + names.len());
    seen.extend(doc.layers.iter().map(|layer| layer.handle));
    let mut budget = PenBudget::default();
    // Resolve every handle explicitly. A filtered iterator can hide broken references.
    for (index, &handle) in model.entity_handles.iter().enumerate() {
        let item = doc.get_entity(handle).ok_or(UNSUPPORTED)?;
        let common = item.common();
        let layer = doc.layers.get(&common.layer).ok_or(UNSUPPORTED)?;
        if handle.is_null()
            || !seen.insert(handle)
            || common.owner_handle != model.handle
            || common.layer_handle != Some(layer.handle)
            || common.invisible
            || (!matches!(
                common.layer.as_str(),
                DRAFT_LAYER | PEN_LAYER | BOX_LAYER | TABLE_LAYER | DIM_LAYER
            ) && common.color != Color::ByLayer)
            || !common.linetype.is_empty()
        {
            return Err(UNSUPPORTED.into());
        }
        let slot = (sample && index < SAMPLE_COUNT).then_some(index);
        if common.layer == DIM_LAYER {
            if slot.is_some() {
                return Err(UNSUPPORTED.into());
            }
            let group = dimensions.get(&handle).ok_or(UNSUPPORTED)?;
            record(&mut out, 15, layer.handle.value(), &[])?;
            out.extend_from_slice(&group.data);
            continue;
        }
        if common.layer == TABLE_LAYER {
            if slot.is_some() {
                return Err(UNSUPPORTED.into());
            }
            let group = tables.get(&handle).ok_or(UNSUPPORTED)?;
            record(&mut out, 14, layer.handle.value(), &[])?;
            out.extend_from_slice(&group.data);
            continue;
        }
        if common.layer == CLOUD_LAYER {
            if slot.is_some() {
                return Err(UNSUPPORTED.into());
            }
            let group = clouds.get(&handle).ok_or(UNSUPPORTED)?;
            record(&mut out, 13, layer.handle.value(), &[])?;
            out.extend_from_slice(&group.data);
            continue;
        }
        if common.layer == BOX_LAYER {
            if slot.is_some() {
                return Err(UNSUPPORTED.into());
            }
            if let Some(pair) = boxes.get(&handle) {
                record(&mut out, 12, layer.handle.value(), &[])?;
                out.extend_from_slice(pair);
            } else if let EntityType::MText(t) = item {
                let text = super::box_packet::standalone(&doc,t)?.ok_or(UNSUPPORTED)?;
                record(&mut out, 23, layer.handle.value(), &[])?;
                out.extend_from_slice(&text);
            }
            continue;
        }
        if let EntityType::LwPolyline(path) = item {
            if slot.is_some() {
                return Err(UNSUPPORTED.into());
            }
            if crate::pen::valid(&doc, path) {
                pen(&mut out, path, layer.handle.value(), &mut budget)?;
            } else {
                if common.layer != PEN_LAYER || handle.value() > i64::MAX as u64
                    || path.vertices.len() > MAX_PEN_POINTS - budget.points
                    || (path.is_closed && path.vertices.len() < 3)
                {
                    return Err(UNSUPPORTED.into());
                }
                crate::foreign::editable_path(&doc, handle)?;
                let Color::Index(color) = common.color else { return Err(UNSUPPORTED.into()) };
                record(&mut out, 10, layer.handle.value(), &[])?;
                out.extend_from_slice(&handle.value().to_le_bytes());
                out.extend([color, u8::from(path.is_closed)]);
                out.extend_from_slice(&(path.vertices.len() as u16).to_le_bytes());
                for vertex in &path.vertices {
                    numbers(&mut out, &[vertex.location.x, vertex.location.y])?;
                }
                budget.points += path.vertices.len();
            }
            continue;
        }
        entity(&mut out, item, layer.handle.value(), slot)?;
    }
    Ok((doc, out))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{append_line, blank, sample, DwgWriter, Layer};
    use acadrust::entities::LwVertex;
    use acadrust::types::Handle;

    fn take<const N: usize>(data: &mut &[u8]) -> [u8; N] {
        let (head, tail) = data.split_at(N);
        *data = tail;
        head.try_into().unwrap()
    }

    fn string<'a>(data: &mut &'a [u8]) -> &'a str {
        let len = u16::from_le_bytes(take(data)) as usize;
        let (head, tail) = data.split_at(len);
        *data = tail;
        std::str::from_utf8(head).unwrap()
    }

    fn stroke() -> LwPolyline {
        let mut pen = LwPolyline::new();
        pen.common.handle = Handle::new(101);
        pen.common.layer = PEN_LAYER.into();
        pen.common.color = Color::Index(30);
        pen.common.line_weight = LineWeight::W0_25;
        pen.add_vertex(LwVertex::from_coords(2., -7.));
        pen.add_vertex(LwVertex::from_coords(3., -8.));
        pen
    }

    #[test]
    fn pen_packet_retains_identity_weight_and_full_drawing_widths() -> Result<()> {
        let fixed = stroke();
        let mut uniform = stroke();
        uniform.common.line_weight = LineWeight::W0_00;
        uniform.constant_width = 0.625;
        let mut pressure = stroke();
        pressure.common.line_weight = LineWeight::W0_00;
        pressure.vertices[0].start_width = 0.25;
        pressure.vertices[0].end_width = 0.75;
        pressure.vertices[1].start_width = 0.75;
        pressure.vertices[1].end_width = 0.75;
        for (path, index, first, last) in [
            (fixed, 7, 0., 0.),
            (uniform, 0, 0.625, 0.625),
            (pressure, 0, 0.25, 0.75),
        ] {
            let mut bytes = Vec::new();
            pen(&mut bytes, &path, 42, &mut PenBudget::default())?;
            let mut data = bytes.as_slice();
            assert_eq!(take::<1>(&mut data), [5]);
            assert_eq!(u64::from_le_bytes(take(&mut data)), 42);
            assert_eq!(u64::from_le_bytes(take(&mut data)), 101);
            assert_eq!(take::<2>(&mut data), [30, index]);
            assert_eq!(u16::from_le_bytes(take(&mut data)), 2);
            for expected in [2., -7., first, last, 3., -8., last, last] {
                assert_eq!(f64::from_le_bytes(take(&mut data)), expected);
            }
            assert!(data.is_empty());
        }
        Ok(())
    }

    #[test]
    fn pen_rejects_incompatible_strokes_and_enforces_scene_limits() {
        let bad =
            |path: &LwPolyline| pen(&mut vec![], path, 42, &mut PenBudget::default()).is_err();
        let mut path = stroke();
        path.common.layer = DRAFT_LAYER.into();
        assert!(bad(&path));
        path.common.layer = PEN_LAYER.into();
        path.is_closed = true;
        assert!(bad(&path));
        path.is_closed = false;
        path.vertices[0].bulge = 0.5;
        assert!(bad(&path));
        path.vertices[0].bulge = 0.;
        path.common.line_weight = LineWeight::W0_00;
        path.vertices[0].start_width = 1.;
        path.vertices[0].end_width = 2.;
        path.vertices[1].start_width = 3.;
        path.vertices[1].end_width = 3.;
        assert!(bad(&path));
        path.vertices[1].start_width = 2.;
        assert!(bad(&path));
        path.vertices[1].end_width = 2.;
        path.constant_width = 1.;
        assert!(bad(&path));

        let mut budget = PenBudget {
            strokes: MAX_STROKES - 1,
            points: MAX_PEN_POINTS - 2,
        };
        assert!(pen(&mut vec![], &stroke(), 42, &mut budget).is_ok());
        budget.strokes = 0;
        assert!(pen(&mut vec![], &stroke(), 42, &mut budget).is_err());
        budget.points = 0;
        budget.strokes = MAX_STROKES;
        assert!(pen(&mut vec![], &stroke(), 42, &mut budget).is_err());
    }

    #[test]
    fn sample_and_blank_with_an_appended_line() -> Result<()> {
        let extra = [100., 200., 0., 100., 320., 0.];
        for (base, names, count) in [(blank()?, &LAYERS[..1], 0u32), (sample()?, &LAYERS[..], 12)] {
            encode(&base)?;
            let packet = encode(&append_line(&base, extra)?)?;
            let mut data = packet.as_slice();
            assert_eq!(&take::<4>(&mut data), b"OCC1");
            assert_eq!(u32::from_le_bytes(take(&mut data)), 0);
            let current = u64::from_le_bytes(take(&mut data));
            assert_eq!(u32::from_le_bytes(take(&mut data)) as usize, names.len());
            let mut handles = Vec::new();
            for name in names {
                handles.push(u64::from_le_bytes(take(&mut data)));
                assert_eq!(string(&mut data), *name);
            }
            assert_eq!(current, handles[0]);
            assert_ne!(current, 0);
            assert_eq!(u32::from_le_bytes(take(&mut data)), count + 1);
            for i in 0..=count {
                let (kind, layer) = match i {
                    n if n == count => (1, 0),
                    0..=7 => (1, 1),
                    8 => (2, 2),
                    _ => (3, 3),
                };
                assert_eq!(take::<1>(&mut data)[0], kind);
                assert_eq!(u64::from_le_bytes(take(&mut data)), handles[layer]);
                let values: Vec<_> = (0..if kind == 1 { 6 } else { 4 })
                    .map(|_| f64::from_le_bytes(take(&mut data)))
                    .collect();
                if i == count {
                    assert_eq!(values, extra);
                } else if kind == 2 {
                    assert_eq!(values, [570., 245., 0., 68.]);
                } else if kind == 3 {
                    assert_eq!(string(&mut data), LABELS[i as usize - 9].2);
                }
            }
            assert!(data.is_empty());
        }
        Ok(())
    }

    #[test]
    fn rejects_extra_layers_and_unexpected_geometry() -> Result<()> {
        let mut doc = crate::read(&blank()?)?;
        doc.layers
            .add(Layer::new("OTHER"))
            .map_err(|e| e.to_string())?;
        assert!(encode(&DwgWriter::write_to_vec(&doc).unwrap()).is_err());
        let mut doc = crate::read(&blank()?)?;
        doc.add_entity(EntityType::Circle(crate::Circle::new()))
            .map_err(|e| e.to_string())?;
        assert!(encode(&DwgWriter::write_to_vec(&doc).unwrap()).is_err());
        Ok(())
    }
}
