//! A display record belongs to either one marked MTEXT or a text/frame pair.
use crate::{box_note::{self, LAYER}, simple_plan::numbers, Result};
use acadrust::{
    entities::{AttachmentPoint, DrawingDirection, LineSpacingStyle, MText, MTextColumnData},
    types::{Color, Handle, LineWeight, Transparency, Vector3},
    CadDocument, EntityType,
};
use std::collections::HashMap;

const INVALID: &str = "Metin kutusu ve çerçevesi doğrulanamadı.";

fn packet(t: &MText, bounds: [f64; 4], value: &str) -> Result<Vec<u8>> {
    let Color::Index(color) = t.common.color else { return Err(INVALID.into()) };
    let handle = t.common.handle.value();
    if !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        || handle == 0 || handle >= i64::MAX as u64
        || t.common.line_weight != LineWeight::W0_25
        || t.normal != Vector3::UNIT_Z || t.rotation != 0.
        || !t.style.eq_ignore_ascii_case("standard")
        || t.attachment_point != AttachmentPoint::MiddleCenter
        || t.height <= 0.
        || !value.starts_with(box_note::PREFIX) || !value.ends_with('}')
        || value.len() > 8191 || value.bytes().any(|c| c < 32 && c != b'\t')
    {
        return Err(INVALID.into());
    }
    let mut bytes = Vec::with_capacity(8 + 1 + 5 * 8 + 2 + value.len());
    bytes.extend_from_slice(&handle.to_le_bytes());
    bytes.push(color);
    numbers(&mut bytes, &bounds)?;
    numbers(&mut bytes, &[t.height])?;
    bytes.extend_from_slice(&(value.len() as u16).to_le_bytes());
    bytes.extend_from_slice(value.as_bytes());
    Ok(bytes)
}

pub(crate) fn standalone(doc: &CadDocument, t: &MText) -> Result<Option<Vec<u8>>> {
    let c = &t.common;
    if c.layer != LAYER {
        return Ok(None);
    }
    let Some(value) = t.value.strip_prefix(box_note::STANDALONE) else { return Ok(None) };
    let w = t.rectangle_width;
    let legacy = doc.version <= acadrust::types::DxfVersion::AC1018;
    let h = if legacy { box_note::legacy_height(doc,t) } else { t.rectangle_height }.ok_or(INVALID)?;
    let center = t.insertion_point;
    if t.value.len() > 8191 || !(w > 0. && h > 0.) || center.z != 0.
        || t.dwg_x_direction != Some(Vector3::UNIT_X)
        || t.drawing_direction != DrawingDirection::LeftToRight
        || t.line_spacing_factor != 1. || t.line_spacing_style != LineSpacingStyle::AtLeast
        || t.column_data != MTextColumnData::new() || t.is_annotative
        || t.background_fill_flags != 0 || t.frame_fill_properties
        || t.background_scale != 1.5 || t.background_color != Color::ByLayer
        || t.background_transparency != 0
        || c.invisible || !c.linetype.is_empty() || c.linetype_scale != 1.
        || c.transparency != Transparency::BY_LAYER || c.color_name.is_some()
        || c.color_book_handle.is_some() || c.material_handle.is_some()
        || !c.reactors.is_empty() || c.xdictionary_handle.is_some() || c.has_ds_data
        || c.graphic_data.is_some()
        || (!legacy && (!c.extended_data.is_empty() || !c.extended_data.raw_dwg_eed.is_empty()))
    {
        return Err(INVALID.into());
    }
    let (columns, rows) = box_note::note_layout(value)?;
    let (cols, rows) = (columns as f64, rows as f64);
    let expected = (w / (cols * 1.2)).min(h / (rows * 1.8));
    let (dx, dy) = (w / 0.8 * 0.5, h / 0.8 * 0.5);
    let bounds = [center.x - dx, center.y - dy, center.x + dx, center.y + dy];
    if t.height != expected || t.extents_width != cols * t.height * 1.2
        || t.extents_height != rows * t.height * 1.8
        || bounds[0] >= bounds[2] || bounds[1] >= bounds[3]
    {
        return Err(INVALID.into());
    }
    packet(t, bounds, value).map(Some)
}

// A rounded corner can mask a change to the original center or rectangle.
// Keep those source doubles in the verification snapshot only.
pub(crate) fn standalone_records(doc: &CadDocument) -> Result<Vec<Vec<u8>>> {
    let mut records = Vec::new();
    let mut remaining = crate::LIMIT;
    for item in doc.model_space_entities() {
        let EntityType::MText(t) = item else { continue };
        let Some(mut data) = standalone(doc,t)? else { continue };
        for v in [t.insertion_point.x, t.insertion_point.y, t.rectangle_width,
                  t.rectangle_height.or_else(||box_note::legacy_height(doc,t)).ok_or(INVALID)?] {
            data.extend_from_slice(&v.to_le_bytes());
        }
        remaining = remaining.checked_sub(data.len()).ok_or(INVALID)?;
        records.push(data);
    }
    Ok(records)
}

pub(super) fn pairs(doc: &CadDocument) -> Result<HashMap<Handle, Vec<u8>>> {
    let mut result = HashMap::new();
    // Compressed DWGs can expand past the native packet budget. Bound
    // retained pair payloads before collecting all of them in the map.
    let mut remaining = crate::LIMIT;
    let mut items = doc.model_space_entities();
    while let Some(item) = items.next() {
        if item.common().layer != LAYER {
            continue;
        }
        let EntityType::MText(t) = item else {
            return Err(INVALID.into());
        };
        if let Some(data) = standalone(doc,t)? {
            remaining = remaining.checked_sub(data.len()).ok_or(INVALID)?;
            continue;
        }
        let Some(EntityType::LwPolyline(f)) = items.next() else {
            return Err(INVALID.into());
        };
        let handle = t.common.handle.value();
        if handle >= i64::MAX as u64 || f.common.handle.value() != handle + 1
            || f.common.layer != LAYER
            || f.common.color != t.common.color
            || f.common.line_weight != LineWeight::W0_25
            || !f.is_closed
            || f.vertices.len() != 4
            || f.elevation != 0.
            || f.constant_width != 0.
            || f.normal != Vector3::UNIT_Z
            || f.thickness != 0.
            || f.vertices
                .iter()
                .any(|v| v.start_width != 0. || v.end_width != 0. || v.bulge != 0.)
        {
            return Err(INVALID.into());
        }
        let a = f.vertices[0].location;
        let b = f.vertices[1].location;
        let c = f.vertices[2].location;
        let d = f.vertices[3].location;
        if a.x == c.x
            || a.y == c.y
            || b.x != c.x
            || b.y != a.y
            || d.x != a.x
            || d.y != c.y
            || t.insertion_point != Vector3::new((a.x + c.x) * 0.5, (a.y + c.y) * 0.5, 0.)
            || t.rectangle_width != (a.x - c.x).abs() * 0.8
            || (t.rectangle_height != Some((a.y - c.y).abs() * 0.8)
                && !(doc.version <= acadrust::types::DxfVersion::AC1018 && t.rectangle_height.is_none()))
        {
            return Err(INVALID.into());
        }
        let bytes = packet(t, [a.x, a.y, c.x, c.y], &t.value)?;
        remaining = remaining.checked_sub(bytes.len()).ok_or(INVALID)?;
        if result.insert(t.common.handle, bytes).is_some() {
            return Err(INVALID.into());
        }
    }
    Ok(result)
}

#[test]
#[ignore = "check.ps1 reads the complete edit cycle with ACadSharp"]
fn independent_box_cycle() -> Result<()> {
    use crate::{box_note, read, sample};
    let prefix = std::env::var("BOX_FIXTURE").unwrap();
    let save = |name: &str, data: &[u8]| {
        use std::io::Write;
        let mut file = std::fs::File::create_new(format!("{prefix}-{name}.dwg")).unwrap();
        file.write_all(data).unwrap();
    };
    let record = |color: u8, note: &str| {
        let mut out = Vec::new();
        numbers(&mut out, &[200., 10., 400., 110.]).unwrap();
        out.push(color);
        out.extend_from_slice(&(note.len() as u16).to_le_bytes());
        out.extend_from_slice(note.as_bytes());
        out
    };
    let base = sample()?;
    let added = box_note::append(
        &base,
        &[vec![1, 0], record(1, "SALON 01\nÖlçü {A}")].concat(),
    )?;
    let h = pairs(&read(&added)?)?
        .into_keys()
        .next()
        .unwrap()
        .value()
        .to_le_bytes();
    let edited = box_note::change(
        &added,
        &[h.to_vec(), vec![1], record(3, "Bölüm 2")].concat(),
    )?;
    let removed = box_note::change(&edited, &[h.to_vec(), vec![2]].concat())?;
    save("base", &base);
    save("added", &added);
    save("edited", &edited);
    save("removed", &removed);
    Ok(())
}
