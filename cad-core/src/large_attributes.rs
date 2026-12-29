//! INSERT-owned ATTRIB geometry already uses the containing block's coordinates.
//! Keep the original layer and ByBlock color for inheritance from the INSERT.
use super::{color, offset, read_label_style, Drawing, LargeLabel, LIMIT, TOO_LARGE};
use acadrust::io::dwg::dwg_stream_readers::{
    merged_reader::DwgMergedReader,
    object_reader::{common::{OBJ_ATTDEF, OBJ_ATTRIB, OBJ_SEQEND}, entities, tables},
};
use std::collections::{hash_map::Entry, HashMap, HashSet};

pub(super) type Styles = HashMap<u64, Option<tables::TextStyleData>>;
const INVISIBLE: u8 = 1;
const CONSTANT: u8 = 2;

fn write_label(
    drawing: &Drawing,
    handle: u64,
    attr: entities::AttributeCommonData,
    out: &mut Vec<u8>,
    styles: &mut Styles,
) -> Result<u8, String> {
    let label = match attr.embedded_mtext {
        Some(text) => LargeLabel::multi(text),
        None => {
            let mut text = attr.text_data;
            // Some labels store a zero shear as a rounded full revolution.
            // Retain the normal angle guard for unsupported steep text.
            if drawing.scene_data.is_some() &&
                (text.oblique_angle.abs() - std::f64::consts::TAU).abs() <= 1e-12 {
                text.oblique_angle = 0.;
            }
            LargeLabel::single(text)
        }
    };
    let Some(label) = label else { return Ok(0) };
    let style = match styles.entry(label.style) {
        Entry::Occupied(entry) => entry.into_mut(),
        Entry::Vacant(entry) => entry.insert(read_label_style(drawing, label.style)?),
    };
    label.write(out, handle, style.as_ref())
}

// Nonconstant definitions are templates. Their visible values come from ATTRIBs.
pub(super) fn definition(
    drawing: &Drawing,
    handle: u64,
    attr: entities::AttributeCommonData,
    out: &mut Vec<u8>,
    styles: &mut Styles,
) -> Result<Option<u8>, String> {
    if attr.flags & (INVISIBLE | CONSTANT) != CONSTANT || attr.text_data.value.is_empty() {
        return Ok(None);
    }
    write_label(drawing, handle, attr, out, styles).map(Some)
}

// MULTILEADER stores per-instance strings against ATTDEF handles. Keep these
// in block space and replay them under the same placement as the symbol.
pub(super) fn leader_labels(
    drawing: &Drawing,
    block: u64,
    values: Vec<acadrust::entities::multileader::BlockAttribute>,
    out: &mut Vec<u8>,
    styles: &mut Styles,
    budget: &mut u32,
) -> Option<()> {
    let reader = &drawing.objects;
    if values.len() > 100_000 || out.len() > LIMIT - 8 { return None; }
    *budget = budget.checked_sub(values.len() as u32)?;
    let header = out.len();
    out.extend_from_slice(&[0; 8]);
    let mut count = 0u32;
    let mut seen = HashSet::new();
    for value in values {
        let handle = value.attribute_definition_handle?.value();
        if handle == 0 || !seen.insert(handle) { return None; }
        let (code, mut r) = reader.read_record_at(offset(drawing, handle).ok()?).ok()?;
        if code != OBJ_ATTDEF { return None; }
        let meta = reader.read_common_entity_data(&mut r, code);
        r.check_error().ok()?;
        if meta.common.handle != handle || meta.owner_handle != block { return None; }
        let mut attr = entities::read_attribute_definition(&mut r, reader.version(), reader.dxf_version());
        r.check_error().ok()?;
        // Constant labels are already part of the shared block definition.
        if meta.invisible || attr.flags & (INVISIBLE | CONSTANT) != 0 || value.text.is_empty() {
            continue;
        }
        if drawing.layer_ids.binary_search(&meta.layer_handle).is_err() || out.len() > LIMIT - 14 {
            return None;
        }
        if let Some(text) = &mut attr.embedded_mtext {
            text.value = value.text;
        } else {
            attr.text_data.value = value.text;
        }
        out.push(14);
        out.extend_from_slice(&meta.layer_handle.to_le_bytes());
        out.extend_from_slice(&color(meta.color).to_le_bytes());
        out.push(meta.line_weight.min(31));
        if write_label(drawing, handle, attr, out, styles).ok()? != 14 { return None; }
        count += 1;
    }
    let bytes = (out.len() - header - 8) as u32;
    out[header..header + 4].copy_from_slice(&bytes.to_le_bytes());
    out[header + 4..header + 8].copy_from_slice(&count.to_le_bytes());
    Some(())
}

pub(super) fn append(
    drawing: &Drawing,
    parent: u64,
    ins: &entities::InsertData,
    record: &mut DwgMergedReader,
    out: &mut Vec<u8>,
    styles: &mut Styles,
) -> Result<u32, String> {
    if !ins.has_attribs {
        return Ok(0);
    }
    let reader = &drawing.objects;
    let mut seen = HashSet::new();
    let mut count = 0;
    // read_insert consumes the owned count without exposing it. All supported
    // versions end the handle stream with SEQEND and at most seven padding bits.
    // R13–R2000 store first and last ATTRIB handles, not a flat list.
    // A single child legitimately occupies both slots.
    let mut chain = if reader.dxf_version() <= acadrust::types::DxfVersion::AC1015 {
        let first = record.read_handle();
        let last = record.read_handle();
        record.check_error().map_err(|e| e.to_string())?;
        Some((first, last))
    } else { None };
    while chain.is_some() || record.handle_remaining_bits() >= 8 {
        let handle = chain.map_or_else(|| record.read_handle(), |(id,_)| id);
        record.check_error().map_err(|e| e.to_string())?;
        if handle == 0 || !seen.insert(handle) || seen.len() > drawing.records.min(1_000_001) {
            return Err(format!("Invalid attribute sequence for INSERT {parent:x}"));
        }
        let (code, mut child) = reader.read_record_at(offset(drawing, handle)?)
            .map_err(|e| e.to_string())?;
        if !matches!(code, OBJ_ATTRIB | OBJ_SEQEND) {
            return Err(format!("Unexpected INSERT child {handle:x} type {code}"));
        }
        let meta = reader.read_common_entity_data(&mut child, code);
        child.check_error().map_err(|e| e.to_string())?;
        if meta.common.handle != handle || meta.owner_handle != parent {
            return Err(format!("Invalid INSERT ownership for {handle:x}"));
        }
        if let Some((_, last)) = chain {
            if code != OBJ_ATTRIB { return Err("Missing linked attribute".into()); }
            chain = if handle == last { None } else {
                let next = meta.next_entity_handle.unwrap_or_else(|| handle.saturating_add(1));
                Some((next, last))
            };
        } else if reader.dxf_version() <= acadrust::types::DxfVersion::AC1015 && code != OBJ_SEQEND {
            return Err("Expected end of linked attributes".into());
        }
        if code == OBJ_SEQEND {
            if record.handle_remaining_bits() >= 8 {
                return Err(format!("Trailing INSERT handles for {parent:x}"));
            }
            return Ok(count);
        }
        if meta.invisible {
            continue;
        }
        let attr = entities::read_attribute_entity(&mut child, reader.version(), reader.dxf_version());
        child.check_error().map_err(|e| e.to_string())?;
        if attr.flags & INVISIBLE != 0 || attr.text_data.value.is_empty() {
            continue;
        }
        if drawing.layer_ids.binary_search(&meta.layer_handle).is_err() {
            return Err(format!("Unknown ATTRIB layer for {handle:x}"));
        }
        // Reserve the common header plus the type code for an unsupported label.
        if out.len() > LIMIT - 16 {
            return Err(TOO_LARGE.into());
        }
        let start = out.len();
        out.push(0);
        out.extend_from_slice(&meta.layer_handle.to_le_bytes());
        out.extend_from_slice(&color(meta.color).to_le_bytes());
        out.push(meta.line_weight.min(31));
        let kind = write_label(drawing, handle, attr, out, styles)?;
        if kind == 0 {
            out.extend_from_slice(&code.to_le_bytes());
        }
        out[start] = kind;
        count += 1;
    }
    Err(format!("Missing SEQEND for INSERT {parent:x}"))
}
