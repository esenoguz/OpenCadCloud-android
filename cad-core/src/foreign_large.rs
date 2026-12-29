//! Preserve large drawings without reserializing a full CadDocument.
//! Append new records or redirect an eligible draft handle to its replacement.
//! Only changes in membership require a new model-space owner.
use super::*;
use acadrust::{CadDocument, types::Handle, io::dwg::{
    dwg_stream_readers::object_reader::{DwgObjectReader, entities, tables,
        common::{OBJ_LINE, OBJ_MTEXT, OBJ_LAYER, OBJ_BLOCK_HEADER, OBJ_LWPOLYLINE, OBJ_APPID_CONTROL, OBJ_APPID}},
    dwg_stream_writers::DwgObjectWriter,
}};
use std::collections::{HashMap, HashSet};

#[path = "foreign_large_text.rs"]
pub(crate) mod text;
#[path = "large_control.rs"]
mod control;
#[path = "large_groups.rs"]
mod groups;
pub use groups::{append_clouds, append_dimension, append_table};
#[path = "large_group_change.rs"]
mod group_change;
pub use group_change::{change_cloud, change_dimension, change_table};

const LOGICAL: usize = 224 << 20;
const MEMBERS: usize = 2_000_000;
type Map = HashMap<u64, i64>;

// A large model can span more than two modular-char groups. Check the CRC
// before giving the isolated reader the merged data and handle stream length.
#[cfg(test)]
fn frame(src: &[u8], at: i64) -> Result<(&[u8], i64)> {
    version_frame(DxfVersion::AC1024, src, at)
}

// R2004/R2007 store a little-endian bit offset after the BITSHORT type.
// Read only this prefix, even for model records with millions of handles.
fn inline_offset(data: &[u8]) -> Result<(usize, usize)> {
    let start = match data.first().ok_or("Missing type")? >> 6 {
        0 => 18, 1 => 10, _ => 2,
    };
    if data.len() * 8 < start + 32 { return Err("Short inline header".into()); }
    let mut offset = 0usize;
    for i in 0..32 {
        let k = start + i;
        let bit = (data[k/8] >> (7 - k%8)) & 1;
        offset |= usize::from(bit) << (i ^ 7);
    }
    if !(start+32..=data.len()*8).contains(&offset) {
        return Err("Invalid inline handle offset".into());
    }
    Ok((start, offset))
}

fn version_frame(version: DxfVersion, src: &[u8], at: i64) -> Result<(&[u8], i64)> {
    let bytes = src.get(usize::try_from(at)?..).ok_or("Object offset")?;
    let low = u16::from_le_bytes(bytes.get(..2).ok_or("Missing size")?.try_into()?);
    let (mut pos, len) = if low < 0x8000 {
        (2usize, low as usize)
    } else {
        let high = u16::from_le_bytes(bytes.get(2..4).ok_or("Short size")?.try_into()?);
        if high == 0 || high >= 0x8000 { return Err("Invalid object size".into()); }
        (4, (high as usize) << 15 | (low as usize & 32767))
    };
    if len == 0 || len > 16 << 20 { return Err("Object size limit".into()); }
    if version < DxfVersion::AC1024 {
        let end = pos + len;
        if end + 2 > bytes.len() || crc16(0xc0c1, &bytes[..end]).to_le_bytes() != bytes[end..end+2] {
            return Err("Invalid inline record CRC".into());
        }
        let data = &bytes[pos..end];
        let (_, offset) = inline_offset(data)?;
        return Ok((data, (len * 8 - offset) as i64));
    }
    let mut size = 0usize;
    for i in 0..5 {
        let b = *bytes.get(pos).ok_or("Missing handle size")?;
        pos += 1;
        size |= usize::from(b & 127) << (7*i);
        if b < 128 {
            let end = pos + len;
            if size > len * 8 || end + 2 > bytes.len() ||
                crc16(0xc0c1, &bytes[..end]).to_le_bytes() != bytes[end..end+2] {
                return Err("Invalid record framing or CRC".into());
            }
            return Ok((&bytes[pos..end], size as i64));
        }
    }
    Err("Invalid handle size".into())
}

// BITLONG payloads and handle references grow or shrink by whole bytes.
// Keep the source packed and only copy individual bits at field boundaries.
// This avoids expanding a multi-megabyte model record to eight times its size.
struct OwnerPatch<'a> {
    source: &'a [u8],
    cursor: usize,
    output: Vec<u8>,
}

impl<'a> OwnerPatch<'a> {
    fn new(source: &'a [u8]) -> Self {
        Self { source, cursor: 0, output: Vec::with_capacity(source.len()) }
    }

    fn bit(&mut self, bit: u8) {
        let shift = self.cursor % 8;
        if shift == 0 { self.output.push(0); }
        *self.output.last_mut().unwrap() |= bit << (7-shift);
        self.cursor += 1;
    }

    fn copy_until(&mut self, end: usize) -> Result<()> {
        if end < self.cursor || end > self.source.len()*8 {
            return Err("Invalid owner field boundary".into());
        }
        while self.cursor < end {
            if self.cursor % 8 == 0 && end-self.cursor >= 8 {
                self.output.extend_from_slice(&self.source[self.cursor/8..end/8]);
                self.cursor = end/8*8;
            } else {
                self.bit((self.source[self.cursor/8] >> (7-self.cursor%8)) & 1);
            }
        }
        Ok(())
    }

    fn replace(&mut self, start: usize, end: usize, bits: &[u8]) -> Result<()> {
        if end < start || end > self.source.len()*8 || (end-start)%8 != bits.len()%8 {
            return Err("Invalid owner field width".into());
        }
        self.copy_until(start)?;
        for &bit in bits { self.bit(bit); }
        self.cursor = end;
        Ok(())
    }

    fn count(&mut self, start: usize, end: usize, value: usize) -> Result<()> {
        if !matches!(end.checked_sub(start),Some(2|10|34)) || end > self.source.len()*8 ||
            value > MEMBERS || (start..start+2).all(|i| self.source[i/8] & (0x80 >> (i%8)) != 0) {
            return Err("Invalid owner count".into());
        }
        self.replace(start,end,&count_bits(value as u32))
    }

    // Inline records start their handle stream after both the member
    // count and any draw-order keys. References themselves follow the split.
    fn member_count(&mut self, version: DxfVersion, start: usize, end: usize,
                    value: usize, removed_key_bits: usize) -> Result<()> {
        if version < DxfVersion::AC1024 {
            let (at, base) = inline_offset(self.source)?;
            if start < at + 32 || end < start || end > base || removed_key_bits > base - end {
                return Err("Invalid inline member range".into());
            }
            let width = count_bits(u32::try_from(value)?).len();
            let offset = u32::try_from(base - (end - start) - removed_key_bits + width)?;
            let bits: Vec<u8> = (0..32).map(|i| ((offset >> (i ^ 7)) & 1) as u8).collect();
            self.replace(at, at + 32, &bits)?;
        }
        self.count(start, end, value)
    }

    fn finish(mut self) -> Result<Vec<u8>> {
        self.copy_until(self.source.len()*8)?;
        Ok(self.output)
    }
}

// Read the count position from the actual preamble. Replay the handle stream
// to locate the insertion boundary even with relative references or reactors.
fn append_owner(o: &DwgObjectReader, src: &[u8], map: &Map, model: u64, ids: &[u64], removed: &HashSet<u64>)
    -> Result<(Vec<u8>, Vec<u64>)> {
    let (data, hb) = version_frame(o.dxf_version(), src, *map.get(&model).ok_or("Missing model")?)?;
    let (tag, mut r) = o.read_raw_record(data, hb)?;
    if tag != OBJ_BLOCK_HEADER || o.read_common_non_entity_data(&mut r, tag).common.handle != model {
        return Err("Unexpected model owner".into());
    }
    let b = tables::read_block_header(&mut r, o.version());
    r.check_error()?;
    if !b.name.eq_ignore_ascii_case("*Model_Space") || b.is_xref || b.is_xref_overlay ||
        b.entity_handles.len() >= MEMBERS || b.entity_handles.len() >= map.len() {
        return Err("Unsupported model".into());
    }
    let mut members = b.entity_handles;
    let (_, mut r) = o.read_raw_record(data, hb)?;
    o.read_common_non_entity_data(&mut r, tag);
    r.read_variable_text();
    if o.dxf_version() == DxfVersion::AC1018 { r.read_bit(); }
    r.read_bit_short();
    if o.dxf_version() == DxfVersion::AC1018 { r.read_bit(); }
    for _ in 0..5 { r.read_bit(); }
    let at = usize::try_from(r.position_in_bits())?;
    let n = usize::try_from(r.read_bit_long())?;
    let after = usize::try_from(r.position_in_bits())?;
    if n != members.len() {
        return Err(format!("Inconsistent ownership count {:?}: {} vs {}",o.dxf_version(),n,members.len()).into());
    }
    if r.read_handle() != b.null_handle || r.read_handle() != b.block_entity_handle {
        return Err("Block prefix mismatch".into());
    }
    let mut seen = HashSet::with_capacity(n);
    let mut cuts = Vec::new();
    for &h in &members {
        let before = r.handle_remaining_bits();
        if h == 0 || !map.contains_key(&h) || !seen.insert(h) || r.read_handle() != h {
            return Err("Invalid original ownership list".into());
        }
        if removed.contains(&h) {
            cuts.push((data.len()*8 - usize::try_from(before)?,
                       data.len()*8 - usize::try_from(r.handle_remaining_bits())?));
        }
    }
    if cuts.len() != removed.len() { return Err("Non-model erasure".into()); }
    members.retain(|h| !removed.contains(h));
    let insertion = data.len()*8 - usize::try_from(r.handle_remaining_bits())?;
    if r.read_handle() != b.endblk_handle || insertion < data.len()*8 - hb as usize ||
        after > data.len()*8 - hb as usize {
        return Err("Missing block terminator".into());
    }
    r.check_error()?;
    if ids.is_empty() && removed.is_empty() {
        return Ok((Vec::new(),members));
    }
    let mut extra = Vec::new();
    for &id in ids {
        if map.contains_key(&id) || !seen.insert(id) { return Err("Duplicate new member".into()); }
        extra.extend(wide_handle_bits(0x30, id)?);
        members.push(id);
    }
    drop(seen);
    let mut patch = OwnerPatch::new(data);
    patch.member_count(o.dxf_version(), at, after, members.len(), 0)?;
    // The handle stream length excludes the count, even at 255 <-> 256.
    let mut new_hb = hb + extra.len() as i64;
    for (lo,hi) in cuts {
        if hi <= lo || hi > insertion { return Err("Invalid member cut".into()); }
        patch.replace(lo,hi,&[])?;
        new_hb -= (hi-lo) as i64;
    }
    patch.replace(insertion,insertion,&extra)?;
    let updated = patch.finish()?;
    let doc = CadDocument::with_version(o.dxf_version());
    let mut writer = DwgObjectWriter::new(&doc)?;
    let start = writer.output().len();
    writer.register_raw_object(Handle::new(model), &updated, new_hb);
    let encoded = writer.output()[start..].to_vec();
    let (data, hb) = version_frame(o.dxf_version(), &encoded, 0)?;
    let (t, mut r) = o.read_raw_record(data, hb)?;
    let common = o.read_common_non_entity_data(&mut r,t);
    let check = tables::read_block_header(&mut r, o.version());
    r.check_error()?;
    if t != tag || common.common.handle != model || check.entity_handles != members ||
        check.endblk_handle != b.endblk_handle || check.layout_handle != b.layout_handle ||
        check.insert_handles != b.insert_handles || check.block_entity_handle != b.block_entity_handle {
        return Err("Reopened ownership list mismatch".into());
    }
    Ok((encoded, members))
}

// The donor is disposable. Only its newly allocated records enter the source.
// Reference the original ACAD application ID for the existing pen marker.
fn acad_id(o: &DwgObjectReader, src: &[u8], map: &Map, control: u64) -> Result<u64> {
    let (data, hb) = version_frame(o.dxf_version(), src, *map.get(&control).ok_or("Missing APPID control")?)?;
    let (tag, mut r) = o.read_raw_record(data, hb)?;
    if tag != OBJ_APPID_CONTROL || o.read_common_non_entity_data(&mut r, tag).common.handle != control {
        return Err("Invalid APPID control".into());
    }
    let table = tables::read_table_control(&mut r);
    r.check_error()?;
    if table.entry_handles.len() > 16384 { return Err("Excessive APPID count".into()); }
    let mut found = None;
    for h in table.entry_handles {
        let (data, hb) = version_frame(o.dxf_version(), src, *map.get(&h).ok_or("Missing APPID")?)?;
        let (tag, mut r) = o.read_raw_record(data, hb)?;
        if tag != OBJ_APPID || o.read_common_non_entity_data(&mut r, tag).common.handle != h {
            return Err("Invalid APPID".into());
        }
        let app = tables::read_appid(&mut r, o.version());
        r.check_error()?;
        if app.name.eq_ignore_ascii_case("ACAD") && found.replace(h).is_some() {
            return Err("Duplicate ACAD application".into());
        }
    }
    found.ok_or_else(|| "No ACAD application".into())
}

pub fn append_pens(input: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    if payload.is_empty() || payload.len() > 384 * 1024 {
        return Err("Invalid pen edit".into());
    }
    let text = std::str::from_utf8(payload)?;
    let mut rows = text.split('\n');
    let mut removed = HashSet::new();
    let mut strokes = Vec::new();
    let mut origins = Vec::new();
    let mut erased_styles = HashMap::new();
    let mut source = None;
    while let Some(header) = rows.next() {
        if removed.len() + strokes.len() >= 256 { return Err("Pen edit limit".into()); }
        let suffix = rows.next().ok_or("Incomplete pen edit")?;
        let (color,id,expected) = crate::pen::parse_header(header)?;
        if id == 0 {
            if header.split(' ').nth(1) != Some("0") { return Err("Invalid pen edit".into()); }
            let (style,origin) = match suffix.split_once(" FROM_PEN ") {
                Some((style,id)) => (style,Some(id.parse::<u64>()?)),
                None => (suffix,None),
            };
            origins.push(origin);
            // The indexed writer binds the marker to the verified source APPID before encoding.
            strokes.push(EntityType::LwPolyline(crate::pen::prepare_stroke(expected, color, style, 0)?));
            continue;
        }
        if suffix != "ERASE_PEN" || !removed.insert(id) {
            return Err("Invalid erasure".into());
        }
        if source.is_none() { source = Some(crate::large_drawing::Drawing::open(Cursor::new(input))?); }
        let d = source.as_ref().unwrap();
        let old = crate::large_pen::stroke(d,id,d.acad_app.ok_or("No ACAD")?)?;
        if old.common.color != Color::from_index(color) ||
            !old.vertices.iter().map(|v| v.location).eq(expected.vertices.iter().map(|v| v.location)) {
            return Err("Stale stroke".into());
        }
        erased_styles.insert(id,(old.common.layer_handle.ok_or("Missing stroke layer")?,
            old.common.color,old.common.line_weight));
    }
    drop(source);
    // Resolve placement from the verified source. The command never chooses a layer.
    for (e,origin) in strokes.iter_mut().zip(origins) {
        let c = e.common_mut();
        c.layer_handle = match origin {
            Some(id) => {
                let &(layer,color,weight) = erased_styles.get(&id).ok_or("Missing erased source")?;
                if c.color != color || c.line_weight != weight {return Err("Fragment style changed".into());}
                Some(layer)
            }
            None => None,
        };
    }
    append(input, strokes, removed)
}

pub fn append_path(input: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    append_visible_path(input, payload, 0)
}

pub fn append_visible_path(input: &[u8], payload: &[u8], visible_layer: u64) -> Result<Vec<u8>> {
    let (handle, path) = super::path::parse_command(payload, true)?;
    if handle == 0 && visible_layer != 0 {
        return Err("A new path cannot use an existing layer override".into());
    }
    let mut entity = path.entity();
    entity.common_mut().color = Color::from_index(path.color as i16);
    entity.common_mut().line_weight = LineWeight::W0_25;
    if handle == 0 { return append(input, vec![entity], HashSet::new()); }
    change_draft(input, handle, entity, path.delete, visible_layer)
}

pub fn append_boxes(input: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    append(input, text::additions(payload)?, HashSet::new())
}

fn line_entity(xy: [f64;4], color: i32) -> Result<EntityType> {
    if !xy.iter().all(|v| v.abs() <= 1e8) ||
        (xy[0]-xy[2]).hypot(xy[1]-xy[3]) < 1e-8 ||
        !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230) {
        return Err("Invalid large LINE request".into());
    }
    let mut line = EntityType::Line(Line::from_coords(xy[0],xy[1],0.,xy[2],xy[3],0.));
    line.common_mut().color = Color::from_index(color as i16);
    line.common_mut().line_weight = LineWeight::W0_25;
    Ok(line)
}

pub fn append_line(input: &[u8], xy: [f64;4], color: i32) -> Result<Vec<u8>> {
    append(input, vec![line_entity(xy,color)?], HashSet::new())
}

pub fn change_line(input: &[u8], handle: u64, xy: [f64;4], color: i32, delete: bool) -> Result<Vec<u8>> {
    change_visible_line(input, handle, xy, color, delete, 0)
}

pub fn change_visible_line(
    input: &[u8], handle: u64, xy: [f64;4], color: i32, delete: bool, visible_layer: u64,
) -> Result<Vec<u8>> {
    let mut line = line_entity(xy, if color == 256 { 7 } else { color })?;
    if color == 256 { line.common_mut().color = Color::ByLayer; }
    change_draft(input, handle, line, delete, visible_layer)
}

fn change_draft(
    input: &[u8], handle: u64, mut requested: EntityType, delete: bool, visible_layer: u64,
) -> Result<Vec<u8>> {
    let drawing = crate::large_drawing::Drawing::open(Cursor::new(input))?;
    let old = crate::large_draft::visible_candidate(&drawing, handle, visible_layer)?
        .ok_or("Not an editable draft")?;
    drop(drawing);
    if requested.common().color == Color::ByLayer && old.common().color != Color::ByLayer {
        return Err("Source color is not ByLayer".into());
    }
    let same = match (&old,&mut requested) {
        (EntityType::Line(a),EntityType::Line(b)) => a.start == b.start && a.end == b.end,
        (EntityType::LwPolyline(a),EntityType::LwPolyline(b)) if a.is_closed == b.is_closed => {
            b.plinegen = a.plinegen;
            a.vertices.iter().map(|v| v.location).eq(b.vertices.iter().map(|v| v.location))
        }
        _ => return Err("Changed draft type or closure".into()),
    };
    if old.common().handle.value() != handle || handle == 0 { return Err("Invalid draft identity".into()); }
    if delete {
        if !same || old.common().color != requested.common().color {
            return Err("Stale draft deletion".into());
        }
        write_copy_with_visibility(input, Vec::new(), HashSet::from([handle]), vec![old], None, visible_layer)
    } else {
        // The editor supplies geometry and either a palette color or the original ByLayer.
        let source = old.common();
        let target = requested.common_mut();
        target.line_weight = source.line_weight;
        target.linetype.clone_from(&source.linetype);
        target.linetype_handle = source.linetype_handle;
        target.linetype_scale = source.linetype_scale;
        write_copy_with_visibility(input, vec![requested], HashSet::new(), vec![old], None, visible_layer)
    }
}

pub fn change_note(input: &[u8], packet: &[u8]) -> Result<Vec<u8>> {
    if !(9..=2092).contains(&packet.len()) { return Err("Invalid note edit".into()); }
    let handle = u64::from_le_bytes(packet[..8].try_into()?);
    if handle == 0 { return Err("Invalid note handle".into()); }
    let drawing = crate::large_drawing::Drawing::open(Cursor::new(input))?;
    let old = crate::large_note::candidate(&drawing,handle)?.ok_or("Unsupported source note")?;
    drop(drawing);
    let standalone = match old.as_slice() {
        [EntityType::MText(t)] if t.common.handle.value() == handle => Some(t),
        [EntityType::MText(t), EntityType::LwPolyline(p)]
            if t.common.handle.value() == handle && handle.checked_add(1) == Some(p.common.handle.value()) => None,
        _ => return Err("Invalid note ownership".into()),
    };
    match packet[8] {
        1 => {
            let replacement = if let Some(t) = standalone {
                let mut bytes = &packet[9..];
                let height = t.rectangle_height.ok_or("Missing note height")?;
                let (mut note, _) = crate::box_note::parse_note(&mut bytes, Some((t, height)))?;
                if !bytes.is_empty() { return Err("Trailing note bytes".into()); }
                note.value.insert_str(0, crate::box_note::STANDALONE);
                vec![EntityType::MText(Box::new(note))]
            } else {
                let mut command = 1u16.to_le_bytes().to_vec();
                command.extend_from_slice(&packet[9..]);
                text::additions(&command)?
            };
            update(input, replacement, HashSet::new(), old)
        }
        2 if packet.len() == 9 => {
            let removed = old.iter().map(|e| e.common().handle.value()).collect();
            update(input,Vec::new(),removed,old)
        }
        _ => Err("Invalid note command".into()),
    }
}

// Reject any unmodelled source property, even when the supported coordinates
// and color happen to match. Only handle-stream padding may differ.
fn check_original(mut donor: CadDocument, old: Vec<EntityType>, map: &Map, objects: &[u8], chain: Option<&[u64]>) -> Result<()> {
    let mut ids = Vec::with_capacity(old.len());
    for mut item in old {
        let common = item.common_mut();
        ids.push(common.handle.value());
        common.layer = "0".into();
        common.owner_handle = donor.header.model_space_block_handle;
        donor.add_entity(item)?;
    }
    let (data,offsets,_,_) = DwgObjectWriter::new(&donor)?.write();
    let inline = donor.version < DxfVersion::AC1024;
    let record = if inline { legacy::raw } else { record };
    let decode = if inline { legacy::bits } else { super::split };
    for &id in &ids {
        let raw = record(objects,*map.get(&id).ok_or("Missing original record")?)?;
        let mut found = offsets.iter().filter(|v| v.0 == id);
        let offset = found.next().ok_or("Original record unavailable")?.1;
        if found.next().is_some() { return Err("Ambiguous original handle".into()); }
        let baseline = record(&data,offset as i64)?;
        let (source, generated);
        let (raw, baseline) = if let Some(members) = chain {
            let i = members.iter().position(|&h| h == id).ok_or("No source member")?;
            let j = ids.iter().position(|&h| h == id).ok_or("No donor member")?;
            source = r2000::linked(raw, id, r2000::neighbors(members, i), (0,0))?;
            generated = r2000::linked(baseline, id, r2000::neighbors(&ids, j), (0,0))?;
            (&source[..], &generated[..])
        } else { (raw, baseline) };
        if raw != baseline && !changes::matching_payload(raw, baseline, decode)? {
            return Err("Draft contains additional properties".into());
        }
    }
    Ok(())
}

fn append(input: &[u8], additions: Vec<EntityType>, removed: HashSet<u64>) -> Result<Vec<u8>> {
    update(input,additions,removed,Vec::new())
}

fn update(input: &[u8], additions: Vec<EntityType>, removed: HashSet<u64>, prior: Vec<EntityType>) -> Result<Vec<u8>> {
    write_copy(input, additions, removed, prior, None)
}

fn check_record_links(data: &[u8], hb: i64, h: u64, target: impl Fn(u64)->bool) -> Result<()> {
    let start = data.len()*8 - hb as usize;
    let bytes = (0..hb as usize / 8).map(|i| {
        let p = start/8 + i;
        let bit = start%8;
        if bit == 0 { data[p] } else { data[p]<<bit | data[p+1]>>(8-bit) }
    });
    changes::check_links(bytes,h,target)
}

// A model sort table references handles for paint order. Replacing geometry
// under the same handle leaves these entries intact. Erasure must remove both halves of the matching pair.
fn sort_class(parts: &Sections) -> Option<i16> {
    use acadrust::io::dwg::dwg_stream_readers::classes_reader;
    let bytes = parts.data.get("AcDb:Classes")?;
    if bytes.len() > 1 << 20 { return None; }
    let classes = classes_reader::read_classes(bytes, parts.version, parts.maintenance).ok()?;
    let mut found = classes.iter().filter(|c| c.dxf_name == "SORTENTSTABLE");
    let code = found.next()?.class_number;
    (code >= 500 && found.next().is_none() &&
        classes.iter().filter(|c| c.class_number == code).count() == 1).then_some(code)
}

#[path = "large_sort.rs"]
mod sort_table;

fn open_parts(input: &[u8]) -> Result<Sections> {
    if input.len() < 64 { return Err("Invalid source size".into()); }
    let parts = if input.starts_with(b"AC1015") {
        r2000::extract_indexed(input)?
    } else { Sections::extract_bounded(input, LOGICAL)? };
    for name in parts.data.keys() {
        if !matches!(name.as_str(), HEADER|OBJECTS|HANDLES|"AcDb:Classes"|"AcDb:SummaryInfo"|
            "AcDb:Preview"|"AcDb:AppInfo"|"AcDb:AppInfoHistory"|"AcDb:FileDepList"|
            "AcDb:RevHistory"|"AcDb:AuxHeader"|"AcDb:ObjFreeSpace"|"AcDb:Template") {
            return Err("Unqualified large section".into());
        }
    }
    Ok(parts)
}

fn validate_layer(reader: &DwgObjectReader, objects: &[u8], map: &Map, layer: u64) -> Result<()> {
    validate_edit_layer(reader, objects, map, layer, false)
}

fn validate_edit_layer(
    reader: &DwgObjectReader, objects: &[u8], map: &Map, layer: u64, allow_off: bool,
) -> Result<()> {
    let (data, hb) = version_frame(reader.dxf_version(), objects, *map.get(&layer).ok_or("Unknown current layer")?)?;
    let (tag, mut rec) = reader.read_raw_record(data,hb)?;
    if tag != OBJ_LAYER || reader.read_common_non_entity_data(&mut rec,tag).common.handle != layer {
        return Err("Wrong current layer".into());
    }
    let l = tables::read_layer(&mut rec,reader.version(),reader.dxf_version());
    rec.check_error()?;
    if l.name.is_empty() || (l.off && !allow_off) || l.frozen || l.locked || l.xref_dependent ||
        l.name.contains('|') || (allow_off && l.xref_handle != 0) {
        return Err("Current layer cannot be edited".into());
    }
    Ok(())
}

fn repack(mut parts: Sections, map: Map) -> Result<(Vec<u8>, crate::large_drawing::Drawing)> {
    let mut ordered = map.iter().map(|(&h,&off)|(h,off)).collect::<Vec<_>>();
    ordered.sort_unstable_by_key(|p|p.0);
    let handles = write_handles(&ordered,0);
    // Release up to 32 MB of sorted pairs before allocating the verification map.
    drop(ordered);
    if handles.len() > 8 << 20 || read_handles(&handles)? != map { return Err("Handle map mismatch".into()); }
    parts.data.insert(HANDLES.into(),handles);
    drop(map);
    let (output, mut checked) = if parts.version == DxfVersion::AC1015 {
        r2000::repack_indexed(&parts)?
    } else { parts.repack_bounded(LOGICAL)? };
    drop(parts);
    if output.len() < 64 { return Err("File limit".into()); }
    // extract_bounded already rejected encrypted or duplicate core sections.
    // Move its verified buffers instead of decompressing the DWG a second time.
    let drawing = crate::large_drawing::Drawing::read_sections(
        checked.version, checked.maintenance, checked.code_page, move |name| {
            let bytes = checked.data.remove(name).ok_or("Missing verified section")?;
            let limit = match name {
                HEADER | "AcDb:Classes" => 1 << 20,
                HANDLES => 8 << 20,
                OBJECTS => 192 << 20,
                _ => return Err("Unexpected indexed section".into()),
            };
            if bytes.len() > limit { return Err("Indexed section limit".into()); }
            Ok(bytes)
        },
    )?;
    Ok((output, drawing))
}

fn write_copy(input: &[u8], additions: Vec<EntityType>, removed: HashSet<u64>, prior: Vec<EntityType>,
              group: Option<groups::Request>) -> Result<Vec<u8>> {
    write_copy_with_visibility(input, additions, removed, prior, group, 0)
}

fn write_copy_with_visibility(
    input: &[u8], mut additions: Vec<EntityType>, removed: HashSet<u64>, mut prior: Vec<EntityType>,
    group: Option<groups::Request>, visible_layer: u64,
) -> Result<Vec<u8>> {
    let extra = group.as_ref().map_or(0, |g| g.records());
    if input.len() < 64 || !(1..=if group.is_some() {1536} else {512}).contains(&(additions.len()+removed.len()+extra)) {
        return Err("Invalid large edit bounds".into());
    }
    let inline = crate::external::is_legacy(input);
    if inline && prior.iter().chain(&additions).any(|e|
        !matches!(e, EntityType::Line(_) | EntityType::LwPolyline(_) | EntityType::MText(_))) {
        return Err("Unsupported indexed legacy entity".into());
    }
    let chain = if input.starts_with(b"AC1015") {
        let mut drawing = crate::large_drawing::Drawing::open(Cursor::new(input))?;
        Some(drawing.blocks.remove(&drawing.model).ok_or("No R2000 model")?.members)
    } else { None };
    let mut parts = open_parts(input)?;
    let header = parts.data.get(HEADER).ok_or("Missing header")?.clone();
    let mut vars = read_header(&header, parts.version, parts.maintenance)?;
    let model = vars.model_space_block_handle.value();
    let current_layer = vars.current_layer_handle.value();
    let layer = match prior.first() {
        Some(item) => item.common().layer_handle.ok_or("Missing original layer")?.value(),
        None => current_layer,
    };
    if prior.iter().any(|item| item.common().layer_handle != Some(Handle::new(layer))) {
        return Err("Mixed edit layers".into());
    }
    // The viewer may reveal an off layer for a single existing draft.
    // Never retarget the edit or grant this exception to CLAYER additions.
    if visible_layer != 0 && (visible_layer != layer || group.is_some() ||
        !matches!(prior.as_slice(), [EntityType::Line(_)] | [EntityType::LwPolyline(_)])) {
        return Err("Visible layer does not match the source draft".into());
    }
    let source_seed = vars.handle_seed;
    let handles = parts.data.get(HANDLES).ok_or("Missing handles")?;
    if handles.len() > 8 << 20 { return Err("Handle section limit".into()); }
    let mut map = read_handles(handles)?;
    let objects = parts.data.get(OBJECTS).ok_or("Missing objects")?;
    let replacing = !prior.is_empty() && removed.is_empty();
    // The temporary donor owns low-numbered table records. Leave those
    // identities free for new objects, without changing any existing handle.
    if !replacing && (!additions.is_empty() || extra != 0) {
        vars.handle_seed = source_seed.max(256);
    }
    let id = vars.handle_seed;
    let first = if replacing {
        if prior.len() != additions.len() { return Err("Incomplete replacement".into()); }
        prior[0].common().handle.value()
    } else { id };
    let end = first.checked_add((additions.len()+extra) as u64).ok_or("Invalid handle range")?;
    let next = if replacing { id } else { end };
    if map.len() + additions.len() + extra > MEMBERS || next > u32::MAX as u64 || source_seed == 0 ||
        map.iter().any(|(&key,&off)| key == 0 || key >= source_seed || off < 0 || off as usize >= objects.len()) {
        return Err("Invalid source map or HANDSEED".into());
    }
    let encoding = acadrust::io::dxf::code_page::encoding_from_dwg_code_page(parts.code_page);
    let reader = DwgObjectReader::with_encoding(Vec::new(), parts.version, HashMap::new(), encoding)?;
    let pen_batch = !removed.is_empty() && prior.is_empty() && group.is_none();
    if !pen_batch || additions.iter().any(|e|e.common().layer_handle.is_none()) {
        validate_edit_layer(&reader, objects, &map, layer, visible_layer != 0)?;
    }
    let mut doc = CadDocument::with_version(parts.version);
    let legacy_text = parts.version < DxfVersion::AC1021 &&
        prior.iter().chain(&additions).any(|e| matches!(e, EntityType::MText(_)));
    if legacy_text || (group.is_some() && parts.version < DxfVersion::AC1021) {
        if !crate::external::legacy_page(parts.code_page) { return Err("Unsupported text code page".into()); }
        doc.header.code_page = acadrust::io::dxf::code_page::dwg_code_page_name(parts.code_page).into();
    }
    doc.layers.get_mut("0").ok_or("Missing donor layer")?.handle = Handle::new(layer);
    let mut model_ids: Vec<_> = (id..next).collect();
    let block_update = if let Some(request) = &group {
        model_ids = request.model_ids(id);
        Some(request.prepare(&mut doc, &vars, &reader, objects, &map)?)
    } else { None };
    let (owner, members) = if let Some(before) = &chain {
        let after = if replacing { before.clone() } else {
            r2000::indexed_chain(&mut parts, &mut map, model, before, &model_ids, &removed)?
        };
        (Vec::new(), after)
    } else { append_owner(&reader, objects, &map, model, &model_ids, &removed)? };
    let objects = &parts.data[OBJECTS];
    if replacing && !members.windows(prior.len()).any(|window| window.iter().copied().eq(first..end)) {
        return Err("Not in model space".into());
    }
    let mut order_patch = None;
    if !prior.is_empty() {
        let mut donor = CadDocument::with_version(parts.version);
        if legacy_text {
            donor.header.code_page.clone_from(&doc.header.code_page);
            if prior.iter().any(|e| !e.common().extended_data.raw_dwg_eed.is_empty()) {
                let app = acad_id(&reader, objects, &map, vars.appid_control_handle.value())?;
                donor.app_ids.get_mut("ACAD").ok_or("No ACAD")?.handle = Handle::new(app);
            }
        }
        donor.layers.get_mut("0").ok_or("Missing donor layer")?.handle = Handle::new(layer);
        if matches!(prior.first(), Some(EntityType::MText(_))) {
            text::prepare(&mut donor,&mut prior,&reader,objects,&map,vars.style_control_handle.value())?;
        }
        check_original(donor,prior,&map,objects,chain.as_deref())?;
    }
    if replacing || !removed.is_empty() {
        let targets = if replacing { (first..end).collect() } else { removed.clone() };
        // An R2000 replacement preserves ownership links. Ignore only the
        // two validated chain pointers of immediate neighbors when checking
        // for unrelated references to the edited object.
        let mut adjacent = HashMap::new();
        if replacing && chain.is_some() {
            for (i, &h) in members.iter().enumerate() {
                let pair = r2000::neighbors(&members, i);
                if targets.contains(&pair.0) || targets.contains(&pair.1) {
                    adjacent.insert(h, pair);
                }
            }
        }
        let mut links = sort_table::LinkCheck::new(&parts,model,targets,!replacing);
        for (&h,&at) in &map {
            // For a replacement the original model owner is retained unchanged.
            if replacing && h == model { continue; }
            let normalized;
            let (data, hb) = if let Some(&pair) = adjacent.get(&h) {
                normalized = r2000::linked(legacy::raw(objects, at)?, h, pair, (0,0))?;
                version_frame(parts.version, &normalized, 0)?
            } else if h == model && chain.is_none() {
                version_frame(parts.version, &owner, 0)?
            } else {
                version_frame(parts.version, objects, at)?
            };
            if removed.contains(&h) { continue; }
            links.check(&reader,data,hb,h,|_|false)?;
        }
        order_patch = links.patch;
        for h in &removed { map.remove(h).ok_or("Missing removed entity")?; }
    }
    if additions.iter().any(|e| matches!(e, EntityType::MText(_))) {
        text::prepare(&mut doc, &mut additions, &reader, objects, &map, vars.style_control_handle.value())?;
    }
    if legacy_text {
        for e in &mut additions {
            let EntityType::MText(t) = e else { continue };
            if !t.value.starts_with(crate::box_note::STANDALONE) { continue; }
            let app = acad_id(&reader, objects, &map, vars.appid_control_handle.value())?;
            doc.app_ids.get_mut("ACAD").ok_or("No ACAD")?.handle = Handle::new(app);
            let mut tag = crate::box_note::HEIGHT_TAG.to_vec();
            tag.extend(t.rectangle_height.ok_or("Missing standalone height")?.to_le_bytes());
            t.common.extended_data.raw_dwg_eed.push((app, tag));
        }
    } else if additions.iter().any(|e| !e.common().extended_data.raw_dwg_eed.is_empty()) {
        let app = acad_id(&reader, objects, &map, vars.appid_control_handle.value())?;
        doc.app_ids.get_mut("ACAD").ok_or("No donor ACAD")?.handle = Handle::new(app);
        for e in &mut additions {
            let eed = &mut e.common_mut().extended_data.raw_dwg_eed;
            if !matches!(eed.as_slice(), [(_, marker)] if marker.as_slice() == crate::pen::MARKER) {
                return Err("Unexpected entity metadata".into());
            }
            eed[0].0 = app;
        }
    }
    for (h, e) in (first..end).zip(&mut additions) {
        let common = e.common_mut();
        common.handle = Handle::new(h);
        let placement = if pen_batch {
            common.layer_handle.map(|v|v.value()).unwrap_or(layer)
        } else { layer };
        common.layer_handle = Some(Handle::new(placement));
        common.layer = if placement == layer {
            "0".into()
        } else {
            let name = format!("PEN_{placement:X}");
            if doc.layers.get(&name).is_none() {
                validate_layer(&reader,objects,&map,placement)?;
                let mut entry = acadrust::tables::Layer::new(&name);
                entry.handle = Handle::new(placement);
                doc.layers.add(entry)?;
            }
            name
        };
        common.owner_handle = doc.header.model_space_block_handle;
        doc.add_entity(e.clone())?;
    }
    let (bytes, handles, _, _) = DwgObjectWriter::new(&doc)?.write();
    let head = if source_seed == next { header } else { wide_seed_patch(&header,parts.version,parts.maintenance,next)? };
    let objects = parts.data.get_mut(OBJECTS).unwrap();
    if !replacing && chain.is_none() {
        map.insert(model,objects.len() as i64);
        objects.extend(owner);
    }
    if let Some((id,raw)) = order_patch {
        if objects.len() + raw.len() > 192 << 20 { return Err("Large object cap".into()); }
        map.insert(id,objects.len() as i64);
        objects.extend(raw);
    }
    if let Some(control) = block_update {
        map.insert(vars.block_control_handle.value(), objects.len() as i64);
        objects.extend(control);
    }
    // Only model-space records join the linked list. Private definition
    // members already carry their own per-block links from the donor.
    let donor_ids = if chain.is_some() && replacing { (first..end).collect() } else { model_ids };
    for h in first..end {
        let off = handles.iter().find(|v| v.0 == h).ok_or("Missing donor record")?.1;
        let raw = if inline { legacy::raw(&bytes, off as i64)? } else { record(&bytes, off as i64)? };
        let linked;
        let raw = if chain.is_some() && donor_ids.binary_search(&h).is_ok() {
            linked = r2000::indexed_donor(raw, h, &donor_ids, &members)?;
            &linked[..]
        } else { raw };
        if objects.len() + raw.len() > 192 << 20 { return Err("Large object cap".into()); }
        map.insert(h, objects.len() as i64);
        objects.extend_from_slice(raw);
    }
    drop(chain);
    if parts.version == DxfVersion::AC1015 {
        r2000::metadata(&mut parts, map.len(), source_seed, next)?;
    }
    parts.data.insert(HEADER.into(),head);
    let (output, reopened) = repack(parts,map)?;
    if removed.iter().any(|&h| reopened.objects.offset_for(h).is_some()) || reopened.model != model || reopened.current_layer != current_layer ||
        reopened.blocks.get(&model).ok_or("Model missing on reopen")?.members != members {
        return Err("Model changed on reopen".into());
    }
    if let Some(request) = &group {
        request.verify(&reopened, &doc, &vars)?;
    }
    let o=&reopened.objects;
    let first_note_index = if legacy_text && !additions.is_empty() {
        Some(members.iter().position(|id| *id == first).ok_or("Missing note")?)
    } else { None };
    for (index, e) in additions.into_iter().enumerate() {
        let expected = e.common();
        let h = expected.handle.value();
        let (tag, mut r) = o.read_record_at(o.offset_for(h).ok_or("Missing new record")? as usize)?;
        let meta = o.read_common_entity_data(&mut r, tag);
        let line_type = match (expected.linetype_handle, expected.linetype.as_str()) {
            (Some(id), _) => (3, id.value()),
            (None, "ByBlock") => (1, 0),
            (None, "Continuous") => (2, 0),
            (None, "" | "ByLayer") => (0, 0),
            _ => return Err("Unexpected replacement line type".into()),
        };
        if (meta.linetype_flags, meta.linetype_handle) != line_type ||
            meta.linetype_scale != expected.linetype_scale ||
            meta.common.handle != h || Some(Handle::new(meta.layer_handle)) != expected.layer_handle || meta.entity_mode != 2 ||
            meta.color != expected.color || meta.invisible ||
            meta.line_weight != expected.line_weight.to_dwg_index() ||
            meta.common.eed_raw != expected.extended_data.raw_dwg_eed {
            return Err("Edited properties changed on reopen".into());
        }
        match e {
            EntityType::Line(v) if tag == OBJ_LINE => {
                let line = entities::read_line(&mut r, o.version());
                if line.start != v.start || line.end != v.end {
                    return Err("LINE changed on reopen".into());
                }
            }
            EntityType::MText(t) if tag == OBJ_MTEXT => {
                let mut value = entities::read_mtext(&mut r, o.version(), o.dxf_version());
                if legacy_text {
                    let index = first_note_index.ok_or("Missing note index")? + index;
                    let note = crate::large_note::at(&reopened, index)?.ok_or("Missing legacy note")?;
                    let Some(EntityType::MText(actual)) = note.first() else { return Err("Missing MTEXT".into()) };
                    value.rectangle_height = actual.rectangle_height.ok_or("Missing legacy height")?;
                }
                text::verify(value, &t, doc.header.current_text_style_handle.value())?;
            }
            EntityType::LwPolyline(p) if tag == OBJ_LWPOLYLINE => {
                let path = entities::read_lwpolyline(&mut r, o.version());
                if (path.flag & 0x200 != 0) != p.is_closed ||
                    (path.flag & 0x100 != 0) != p.plinegen || path.elevation != 0. || path.thickness != 0. ||
                    path.normal != acadrust::types::Vector3::UNIT_Z || path.constant_width != 0. ||
                    path.vertices.len() != p.vertices.len() ||
                    path.vertices.iter().zip(&p.vertices).any(|(v,w)|
                        [v.x,v.y,v.start_width,v.end_width,v.bulge] !=
                        [w.location.x,w.location.y,w.start_width,w.end_width,0.]) {
                    return Err("Polyline geometry changed on reopen".into());
                }
            }
            _ => return Err("Unexpected appended record".into()),
        }
        r.check_error()?;
    }
    // Confirm that the same large-model scene encoder can consume the result.
    let required = if let Some(request) = group { request.visible_ids(id) } else { (first..end).collect() };
    crate::large_packet::encode_checked(&reopened, &required).map_err(|_| "Updated scene is not readable")?;
    Ok(output)
}

#[cfg(test)]
#[test]
fn scaled_draft_edit() -> Result<()> {
    use acadrust::{entities::LwPolyline, tables::LineType, types::Vector2, DwgWriter};
    use crate::{large_drawing::Drawing, large_draft};
    let mut doc = CadDocument::with_version(DxfVersion::AC1027);
    let mut dashed = LineType::dashed();
    dashed.handle = doc.allocate_handle();
    let pattern = dashed.handle;
    doc.line_types.add(dashed)?;
    let path = |y| EntityType::LwPolyline(LwPolyline::from_points(vec![
        Vector2::new(0., y), Vector2::new(100., y), Vector2::new(100., y+5.),
    ]));
    let mut ids = Vec::new();
    for (i, name) in ["", "ByBlock", "Continuous", "DASHED"].iter().enumerate() {
        let y = i as f64 * 20.;
        let mut entity = if i % 2 == 0 { line_entity([0., y, 100., y], 3)? } else { path(y) };
        if let EntityType::LwPolyline(p) = &mut entity {
            p.plinegen = true;
            p.is_closed = i == 1;
        }
        let c = entity.common_mut();
        c.color = Color::Index(3);
        c.linetype = name.to_string();
        c.linetype_scale = 2.;
        if i == 3 { c.linetype_handle = Some(pattern); }
        ids.push(doc.add_entity(entity)?.value());
    }
    let mut bytes = DwgWriter::write_to_vec(&doc)?;
    let d = Drawing::open(Cursor::new(&bytes))?;
    let rows: serde_json::Value = serde_json::from_slice(&large_draft::catalog(&d)?)?;
    assert_eq!(rows.as_array().unwrap().len(), 4);
    drop(d);
    if let Some(file) = std::env::var_os("OCC_SCALE_FIXTURE") {
        use std::io::Write;
        std::fs::File::create_new(file)?.write_all(&bytes)?;
    }
    for (i, id) in ids.into_iter().enumerate() {
        let y = i as f64 * 20. + 1.;
        let mut replacement = if i % 2 == 0 { line_entity([0., y, 100., y], 4)? } else { path(y) };
        if let EntityType::LwPolyline(p) = &mut replacement { p.is_closed = i == 1; }
        replacement.common_mut().color = Color::Index(4);
        bytes = change_draft(&bytes, id, replacement, false, 0)?;
        let drawing = Drawing::open(Cursor::new(&bytes))?;
        let item = large_draft::candidate(&drawing, id)?.unwrap();
        if let EntityType::LwPolyline(p) = &item {
            assert!(p.plinegen);
            assert_eq!(p.is_closed, i == 1);
        }
        assert_eq!(item.common().linetype_scale, 2.);
        assert_eq!(item.common().color, Color::Index(4));
        assert_eq!(item.common().linetype, ["", "ByBlock", "Continuous", ""][i]);
        assert_eq!(item.common().linetype_handle, (i == 3).then_some(pattern));
    }
    Ok(())
}

#[cfg(test)]
#[test]
fn indexed_legacy_ink() -> Result<()> {
    use crate::{large_drawing::Drawing, large_pen};
    for version in [DxfVersion::AC1015, DxfVersion::AC1021, DxfVersion::AC1018] {
        let mut doc = CadDocument::with_version(version);
        for i in 0..255 {
            doc.add_entity(line_entity([1., i as f64, 100., i as f64], 3)?)?;
        }
        let bytes = acadrust::DwgWriter::write_to_vec(&doc)?;
        let before = Drawing::open(Cursor::new(&bytes))?;
        assert!(!crate::large_packet::encode(&before)?.is_empty());
        let out = append_pens(&bytes, b"1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30")?;
        assert_eq!(&bytes[..6], &out[..6]);
        verify_inline_append(&bytes, &out, before.model)?;
        let after = Drawing::open(Cursor::new(&out))?;
        let rows: serde_json::Value = serde_json::from_slice(&large_pen::catalog(&after)?)?;
        assert!(after.acad_app.is_some());
        assert_eq!(rows.as_array().unwrap().len(), 1);
        let id = *after.blocks[&after.model].members.last().unwrap();
        let erase = format!("1 {id} 1 0 1 3 10 20 30 40 50 60\nERASE_PEN");
        assert!(append_pens(&out, erase.replace("50 60", "51 60").as_bytes()).is_err());
        let erased = append_pens(&out, erase.as_bytes())?;
        let clean = Drawing::open(Cursor::new(&erased))?;
        assert_eq!(before.blocks[&before.model].members, clean.blocks[&clean.model].members);
        assert_eq!(large_pen::catalog(&clean)?, b"[]");
        let cut = format!("{erase}\n1 0 1 0 1 2 10 20 20 30\nPEN 30 FROM_PEN {id}\n1 0 1 0 1 2 40 50 50 60\nPEN 30 FROM_PEN {id}");
        let split = append_pens(&out, cut.as_bytes())?;
        let split = Drawing::open(Cursor::new(&split))?;
        let members = &split.blocks[&split.model].members;
        assert!(members.starts_with(&before.blocks[&before.model].members));
        assert!(split.objects.offset_for(id).is_none());
        let a = large_pen::stroke(&split, members[255], split.acad_app.unwrap())?;
        let b = large_pen::stroke(&split, members[256], split.acad_app.unwrap())?;
        assert_eq!(a.vertices[1].location.x, 20.);
        assert_eq!(b.vertices[0].location.x, 40.);
        assert_eq!(a.common.layer_handle, b.common.layer_handle);
    }
    Ok(())
}

#[cfg(test)]
fn verify_inline_append(src: &[u8], saved: &[u8], model: u64) -> Result<()> {
    let source = open_parts(src)?;
    let target = open_parts(saved)?;
    let before = read_handles(&source.data[HANDLES])?;
    let after = read_handles(&target.data[HANDLES])?;
    assert_eq!(after.len(), before.len() + 1);
    assert!(target.data[OBJECTS].starts_with(&source.data[OBJECTS]));
    let tail = if src.starts_with(b"AC1015") {
        let d = crate::large_drawing::Drawing::open(Cursor::new(src))?;
        d.blocks[&model].members.last().copied()
    } else { None };
    for (id, offset) in before {
        if id != model && Some(id) != tail { assert_eq!(after.get(&id), Some(&offset)); }
    }
    Ok(())
}

#[test]
#[ignore = "Check an independently saved tablet copy against its generated input"]
fn indexed_legacy_tablet_copy() -> Result<()> {
    let src = std::fs::read(std::env::var("OCC_INK_SOURCE")?)?;
    let out = std::fs::read(std::env::var("OCC_INK_RESULT")?)?;
    let before = crate::large_drawing::Drawing::open(Cursor::new(&src))?;
    let after = crate::large_drawing::Drawing::open(Cursor::new(&out))?;
    verify_inline_append(&src, &out, before.model)?;
    let old = &before.blocks[&before.model].members;
    let new = &after.blocks[&after.model].members;
    assert!(new.starts_with(old) && new.len() == old.len()+1);
    let pen = crate::large_pen::stroke(&after, new[old.len()], after.acad_app.unwrap())?;
    assert!(pen.vertices.len() >= 2);
    Ok(())
}

#[test]
#[ignore = "Generate multi-page DWGs for physical tablet checks"]
fn indexed_legacy_pages() -> Result<()> {
    use acadrust::{entities::LwPolyline, types::Vector2, DwgWriter};
    use std::io::Write;
    let root = std::path::PathBuf::from(std::env::var("OCC_LEGACY_PAGES")?);
    let versions = if std::env::var_os("OCC_R2000_VIEW").is_some() {
        &[DxfVersion::AC1015][..]
    } else {
        &[DxfVersion::AC1021, DxfVersion::AC1018][..]
    };
    for &version in versions {
        let mut doc = CadDocument::with_version(version);
        let mut seed = 17u64;
        let mut next = || {
            seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
            (seed >> 11) as f64 / (1u64 << 53) as f64
        };
        for i in 0..2800 {
            let path = LwPolyline::from_points((0..256).map(|j|
                Vector2::new(20. + (j as f64 + next()) / 64., 5. + (i as f64 + next()) / 320.)
            ).collect());
            doc.add_entity(EntityType::LwPolyline(path))?;
        }
        doc.add_entity(line_entity([-5., -1., 5., -1.], 3)?)?;
        let src = DwgWriter::write_to_vec(&doc)?;
        drop(doc);
        assert!(src.len() > crate::external::IMPORT_LIMIT, "{version:?} {}",src.len());
        if version == DxfVersion::AC1015 {
            let d = crate::large_drawing::Drawing::open(Cursor::new(&src))?;
            assert_eq!(d.blocks[&d.model].members.len(), 2801);
            assert!(!crate::large_packet::encode(&d)?.is_empty());
            std::fs::File::create_new(root.join("AC1015-source.dwg"))?.write_all(&src)?;
            continue;
        }
        let output = append_pens(&src, b"1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30")?;
        for (label, data) in [("source", src), ("saved", output)] {
            let drawing = crate::large_drawing::Drawing::open(Cursor::new(&data))?;
            let rows: serde_json::Value = serde_json::from_slice(&crate::large_pen::catalog(&drawing)?)?;
            assert_eq!(rows.as_array().unwrap().len(), usize::from(label == "saved"));
            std::fs::File::create_new(root.join(format!("{version:?}-{label}.dwg")))?.write_all(&data)?;
        }
    }
    Ok(())
}


#[test]
fn indexed_r2000_empty_model() -> Result<()> {
    use crate::large_drawing::Drawing;
    let blank = acadrust::DwgWriter::write_to_vec(&CadDocument::with_version(DxfVersion::AC1015))?;
    let fixture = std::env::var_os("OCC_EMPTY_R2000").map(std::path::PathBuf::from);
    let src = if let Some(dir) = &fixture {
        // An incremental file can have a large retired object stream even
        // when only one live model member remains.
        let retired = open_parts(&std::fs::read(dir.join("AC1015-source.dwg"))?)?;
        let mut parts = open_parts(&blank)?;
        parts.data.get_mut(OBJECTS).unwrap().extend_from_slice(&retired.data[OBJECTS]);
        r2000::repack_indexed(&parts)?.0
    } else { blank };
    let xy = [-5., -1., 5., -1.];
    let added = append_line(&src, xy, 3)?;
    let d = Drawing::open(Cursor::new(&added))?;
    let [id] = d.blocks[&d.model].members[..] else { return Err("Expected one LINE".into()) };
    // A faulty ownership list is not evidence that the drawing is empty.
    let mut orphan = open_parts(&added)?;
    let mut map = read_handles(&orphan.data[HANDLES])?;
    r2000::chain(&mut orphan, &mut map, d.model, &[id], &[])?;
    let entries: Vec<_> = map.into_iter().collect();
    orphan.data.insert(HANDLES.into(), write_handles(&entries, 0));
    let broken = r2000::repack_indexed(&orphan)?.0;
    assert!(matches!(Drawing::open(Cursor::new(&broken)), Err(e) if e.to_string() == "Inconsistent empty model"));
    let empty = change_line(&added, id, xy, 3, true)?;
    let cleared = Drawing::open(Cursor::new(&empty))?;
    assert!(cleared.blocks[&cleared.model].members.is_empty());
    assert!(cleared.objects.offset_for(id).is_none());
    assert!(crate::large_packet::encode(&cleared)?.ends_with(b"EMP1"));
    assert!(!crate::large_packet::encode(&d)?.ends_with(b"EMP1"));
    assert_eq!(crate::large_draft::catalog(&cleared)?, b"[]");
    let restored = append_line(&empty, [0.,1.,2.,3.], 4)?;
    let d = Drawing::open(Cursor::new(&restored))?;
    assert_eq!(d.blocks[&d.model].members.len(), 1);
    assert!(d.blocks[&d.model].members[0] > id);
    if let Some(dir) = fixture {
        use std::io::Write;
        for (label, bytes) in [("last", added), ("empty", empty), ("redrawn", restored)] {
            std::fs::File::create_new(dir.join(format!("AC1015-{label}.dwg")))?.write_all(&bytes)?;
        }
    }
    Ok(())
}

#[test]
fn visible_layer_edits_only_matching_off_drafts() -> Result<()> {
    use crate::{large_draft, large_drawing::Drawing};
    use acadrust::{entities::LwPolyline, tables::Layer, types::Vector2, DwgWriter};

    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    let mut layer = Layer::new("Hidden");
    layer.flags.off = true;
    doc.layers.add(layer)?;
    doc.assign_table_entry_handles();
    let hidden = doc.layers.get("Hidden").unwrap().handle;
    let id = hidden.value();
    let mut line = line_entity([0., 0., 2., 0.], 3)?;
    let mut path = EntityType::LwPolyline(LwPolyline::from_points(vec![
        Vector2::new(0., 2.), Vector2::new(2., 2.),
    ]));
    for entity in [&mut line, &mut path] {
        entity.common_mut().layer = "Hidden".into();
        entity.common_mut().layer_handle = Some(hidden);
    }
    let line_id = doc.add_entity(line)?.value();
    let path_id = doc.add_entity(path)?.value();
    let src = DwgWriter::write_to_vec(&doc)?;
    let drawing = Drawing::open(Cursor::new(&src))?;
    let other = drawing.current_layer;
    assert_ne!(id, other);
    assert_ne!(id, 0);
    assert_eq!(large_draft::catalog(&drawing)?, b"[]");
    assert!(large_draft::candidate(&drawing, line_id)?.is_none());
    let rows: serde_json::Value = serde_json::from_slice(&large_draft::display_catalog(&drawing)?)?;
    assert_eq!(rows.as_array().unwrap().len(), 2);
    assert!(rows.as_array().unwrap().iter().all(|row| row["layerHandle"] == id.to_string()));

    let xy = [0., 0., 4., 0.];
    let mut cmd = vec![1];
    cmd.extend(path_id.to_le_bytes());
    cmd.extend([4, 0]);
    for x in [0f64, 2., 4., 2.] { cmd.extend(x.to_le_bytes()); }
    assert!(change_line(&src, line_id, xy, 3, false).is_err());
    assert!(append_path(&src, &cmd).is_err());
    assert!(change_visible_line(&src, line_id, xy, 3, false, other).is_err());
    assert!(append_visible_path(&src, &cmd, other).is_err());
    let moved = change_visible_line(&src, line_id, xy, 3, false, id)?;
    let edited = append_visible_path(&moved, &cmd, id)?;
    let reopened = Drawing::open(Cursor::new(&edited))?;
    assert_eq!(large_draft::catalog(&reopened)?, b"[]");
    assert_eq!(reopened.current_layer, other);
    cmd[0] = 2;
    assert!(append_path(&edited, &cmd).is_err());
    let left = append_visible_path(&edited, &cmd, id)?;
    assert!(change_visible_line(&left, line_id, xy, 3, true, other).is_err());
    let clean = change_visible_line(&left, line_id, xy, 3, true, id)?;
    let empty = Drawing::open(Cursor::new(&clean))?;
    assert!(empty.blocks[&empty.model].members.is_empty());

    for locked in [false, true] {
        let flags = &mut doc.layers.get_mut("Hidden").unwrap().flags;
        flags.locked = locked;
        flags.frozen = !locked;
        let blocked = DwgWriter::write_to_vec(&doc)?;
        let drawing = Drawing::open(Cursor::new(&blocked))?;
        assert_eq!(large_draft::display_catalog(&drawing)?, b"[]");
        assert!(change_visible_line(&blocked, line_id, xy, 3, false, id).is_err());
    }
    cmd[..9].fill(0);
    assert!(append_visible_path(&src, &cmd, other).is_err());
    Ok(())
}

#[test]
fn indexed_layer_colors() -> Result<()> {
    use crate::large_drawing::Drawing;
    use acadrust::entities::LwPolyline;
    use acadrust::types::Vector2;
    for version in [DxfVersion::AC1015, DxfVersion::AC1024, DxfVersion::AC1032] {
        let mut doc = CadDocument::with_version(version);
        doc.add_entity(EntityType::Line(Line::from_coords(0.,0.,0.,1.,1.,0.)))?;
        doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(vec![
            Vector2::new(0.,2.), Vector2::new(1.,3.)
        ])))?;
        let src = acadrust::DwgWriter::write_to_vec(&doc)?;
        let d = Drawing::open(Cursor::new(&src))?;
        let rows: serde_json::Value = serde_json::from_slice(&crate::large_draft::catalog(&d)?)?;
        assert_eq!(rows[0]["color"], 256);
        assert_eq!(rows[1]["color"], 256);
        let ids = &d.blocks[&d.model].members;
        let (line, path) = (ids[0], ids[1]);
        let moved = change_line(&src, line, [0.,1.,1.,1.], 256, false)?;
        let mut cmd = vec![1];
        cmd.extend(path.to_le_bytes());
        cmd.extend([0,0]);
        for v in [0.0f64,2.,2.,3.] { cmd.extend(v.to_le_bytes()); }
        assert!(super::path::parse(&cmd).is_err());
        let edited = append_path(&moved, &cmd)?;
        let reopened = Drawing::open(Cursor::new(&edited))?;
        for id in [line,path] {
            let entity = crate::large_draft::candidate(&reopened, id)?.unwrap();
            assert_eq!(entity.common().color, Color::ByLayer);
        }
        let painted = change_line(&edited, line, [0.,1.,1.,1.], 3, false)?;
        assert!(change_line(&painted, line, [0.,1.,1.,1.], 256, false).is_err());
        cmd[0] = 2;
        let removed = append_path(&edited, &cmd)?;
        change_line(&removed, line, [0.,1.,1.,1.], 256, true)?;
    }
    Ok(())
}

#[test]
fn indexed_legacy_drafts() -> Result<()> {
    use crate::large_drawing::Drawing;
    let members = |bytes: &[u8]| -> Result<Vec<u64>> {
        let drawing = Drawing::open(Cursor::new(bytes))?;
        Ok(drawing.blocks[&drawing.model].members.clone())
    };
    let path = |op, id: u64, x: f64| {
        let mut data = vec![op];
        data.extend(id.to_le_bytes());
        data.extend([4, 1]);
        for value in [x, 3., 12., 25., 1., 25.] { data.extend(value.to_le_bytes()); }
        data
    };
    for version in [DxfVersion::AC1015, DxfVersion::AC1018, DxfVersion::AC1021] {
        let mut doc = CadDocument::with_version(version);
        doc.add_entity(line_entity([0.,0.,1.,1.], 3)?)?;
        let src = acadrust::DwgWriter::write_to_vec(&doc)?;
        let original = members(&src)?;
        let added = append_line(&src, [1.,2.,3.,4.], 1)?;
        let both = append_path(&added, &path(0, 0, 0.))?;
        let ids = members(&both)?;
        assert_eq!(ids.len(), original.len()+2);
        let (line, poly) = (ids[original.len()], ids[original.len()+1]);
        let moved = change_line(&both, line, [1.,2.,5.,6.], 4, false)?;
        let edited = append_path(&moved, &path(1, poly, 4.))?;
        assert_eq!(members(&edited)?, ids);
        assert!(append_path(&edited, &path(2, poly, 0.)).is_err());
        let left = append_path(&edited, &path(2, poly, 4.))?;
        let clean = change_line(&left, line, [1.,2.,5.,6.], 4, true)?;
        assert_eq!(members(&clean)?, original);
        let drawn = Drawing::open(Cursor::new(&edited))?;
        let rows: serde_json::Value = serde_json::from_slice(&crate::large_draft::catalog(&drawn)?)?;
        assert_eq!(rows[0]["points"][0][0], 4.);
        assert_eq!(rows[1]["points"][1][0], 5.);
        assert_eq!(rows[1]["color"], 4);
    }
    Ok(())
}


#[test]
fn indexed_legacy_notes() -> Result<()> {
    use crate::{large_note, large_drawing::Drawing};
    let field = |note: &str, top: f64| {
        let mut out = Vec::new();
        for x in [-4., 2., 5., top] { out.extend(x.to_le_bytes()); }
        out.push(3);
        out.extend((note.len() as u16).to_le_bytes());
        out.extend(note.as_bytes());
        out
    };
    if let Some(path) = std::env::var_os("OCC_NOTE_INPUT") {
        use std::io::Write;
        let src = std::fs::read(path)?;
        let mut single = field("Test", 8.);
        if src.starts_with(b"AC1015") {
            for (word, x) in single.chunks_exact_mut(8).zip([7f64, 9., 16., 15.]) {
                word.copy_from_slice(&x.to_le_bytes());
            }
        }
        let mut out = append_boxes(&src, &[vec![1,128],single].concat())?;
        if src.starts_with(b"AC1015") {
            let mut other = field("Kat 1", 8.);
            other[..8].copy_from_slice(&7f64.to_le_bytes());
            other[16..24].copy_from_slice(&16f64.to_le_bytes());
            out = append_boxes(&out, &[vec![1,0],other].concat())?;
            let d = Drawing::open(Cursor::new(&out))?;
            let notes: serde_json::Value = serde_json::from_slice(&large_note::catalog(&d)?)?;
            assert_eq!(notes.as_array().unwrap().len(), 2);
            assert_eq!(notes[0]["standalone"], true);
            assert_eq!(notes[1]["standalone"], false);
        }
        std::fs::File::create_new(std::env::var_os("OCC_NOTE_OUTPUT").unwrap())?.write_all(&out)?;
    }
    let catalog = |input: &[u8]| -> Result<serde_json::Value> {
        let drawing = Drawing::open(Cursor::new(input))?;
        Ok(serde_json::from_slice(&large_note::catalog(&drawing)?)?)
    };
    for (version, page) in [(DxfVersion::AC1015, 30), (DxfVersion::AC1015, 33), (DxfVersion::AC1018, 30), (DxfVersion::AC1018, 33), (DxfVersion::AC1021, 30)] {
        let mut doc = CadDocument::with_version(version);
        doc.header.code_page = acadrust::io::dxf::code_page::dwg_code_page_name(page).into();
        doc.add_entity(line_entity([0.,0.,1.,1.], 3)?)?;
        let src = acadrust::DwgWriter::write_to_vec(&doc)?;
        assert_eq!(open_parts(&src)?.code_page, page);
        let mut input = src;
        for single in [true, false] {
            let value = if single { "Test" } else { "Kat 1" };
            let data = [vec![1, if single {128} else {0}],field(value, 8.)].concat();
            let added = append_boxes(&input, &data)?;
            let rows = catalog(&added)?;
            assert_eq!(rows[0]["standalone"], single);
            let id = u64::from_str_radix(rows[0]["handle"].as_str().unwrap(), 16)?;
            let key = id.to_le_bytes().to_vec();
            let edited = change_note(&added, &[key.clone(),vec![1],field("Ölçü ŞĞİ 2", 12.)].concat())?;
            let rows = catalog(&edited)?;
            assert_eq!(rows[0]["note"], crate::box_note::encode_note("Ölçü ŞĞİ 2")?.0);
            assert_eq!(rows[0]["rect"][3], 10.);
            input = change_note(&edited, &[key,vec![2]].concat())?;
            assert_eq!(catalog(&input)?, serde_json::json!([]));
        }
    }
    Ok(())
}

#[test]
fn legacy_windows_labels() -> Result<()> {
    use crate::large_drawing::Drawing;
    for page in [0, 1, 2, 10, 22, 24, 34, 43, 255, 286] { assert!(!crate::external::legacy_page(page)); }
    for (page, label) in [(3,"Łódź"), (4,"Ħajt"), (5,"Rīga"), (6,"План"),
                          (7,"باب"), (8,"Όψη"), (9,"קיר"), (11,"Höhe"), (12,"Étage"),
                          (13,"Łódź"), (14,"План"), (15,"Ölçü"), (16,"Piso ã"), (17,"Þak"),
                          (18,"Étage"), (19,"١٢"), (20,"Øst"), (21,"Όψη"), (25,"평면"),
                          (26,"도면"), (27,"План"), (31,"平面"), (39,"图纸"), (28, "Łódź"), (29, "План"), (32, "Όψη"), (35, "باب"),
                          (36, "Rīga"), (37, "แปลน"), (44, "Đo")] {
        for version in [DxfVersion::AC1015, DxfVersion::AC1018] {
            let mut doc = CadDocument::with_version(version);
            doc.header.code_page = acadrust::io::dxf::code_page::dwg_code_page_name(page).into();
            doc.add_entity(line_entity([0.,0.,20.,0.], 3)?)?;
            let mut text = acadrust::entities::Text::new();
            text.value = label.into();
            text.height = 2.;
            doc.add_entity(EntityType::Text(text))?;
            let src = acadrust::DwgWriter::write_to_vec(&doc)?;
            assert_eq!(open_parts(&src)?.code_page, page);
            let mut note = vec![1, 128];
            for x in [0f64, 5., 15., 10.] { note.extend(x.to_le_bytes()); }
            let value = "Kat Ölçü";
            note.push(3);
            note.extend((value.len() as u16).to_le_bytes());
            note.extend(value.as_bytes());
            let edited = append_boxes(&src, &note)?;
            let reopened = Drawing::open(Cursor::new(&edited))?;
            let notes: serde_json::Value = serde_json::from_slice(&crate::large_note::catalog(&reopened)?)?;
            assert_eq!(notes[0]["note"], crate::box_note::encode_note(value)?.0);
            for bytes in [&src, &edited] {
                assert_eq!(u16::from_le_bytes([bytes[19], bytes[20]]), page);
                let scene = Drawing::scene_packet(Cursor::new(bytes))?;
                assert!(scene.windows(label.len()).any(|s| s == label.as_bytes()), "{version:?} {page}");
            }
            if let Some(dir) = std::env::var_os("OCC_WINDOWS_LABEL_DIR") {
                std::fs::write(std::path::Path::new(&dir).join(format!("{version:?}-{page}.dwg")), edited)?;
            }
        }
    }
    Ok(())
}

#[test]
fn legacy_view_only() -> Result<()> {
    for version in [DxfVersion::AC1014, DxfVersion::AC1012, DxfVersion::AC1009] {
        let mut doc = CadDocument::with_version(version);
        doc.add_entity(line_entity([0.,0.,20.,0.], 3)?)?;
        let mut text = acadrust::entities::Text::new();
        text.value = "PLAN".into();
        text.height = 2.;
        doc.add_entity(EntityType::Text(text))?;
        let src = acadrust::DwgWriter::write_to_vec(&doc)?;
        assert_eq!(&src[..6], format!("{version:?}").as_bytes());
        if let Some(dir) = std::env::var_os("OCC_WINDOWS_LABEL_DIR") {
            std::fs::write(std::path::Path::new(&dir).join(format!("{version:?}.dwg")), &src)?;
        }
        let (packet, budget) = crate::external::display_packet(&src)?;
        assert!(budget.is_none());
        assert!(packet.windows(4).any(|w| w == b"PLAN"));
        assert!(crate::external::annotation_input(&src).is_err());
    }
    Ok(())
}

#[test]
fn source_size_is_not_a_format_limit() -> Result<()> {
    use crate::large_drawing::Drawing;
    let mut doc = CadDocument::with_version(DxfVersion::AC1018);
    doc.add_entity(line_entity([0.,0.,20.,0.], 3)?)?;
    let mut bytes = acadrust::DwgWriter::write_to_vec(&doc)?;
    // Padding exercises the former file cutoff without claiming a dense model.
    bytes.resize((128 << 20) + 1, 0);
    let scene = Drawing::scene_with_budget(Cursor::new(&bytes), 768 << 20)?;
    assert!(scene.starts_with(b"OCL"));
    for version in [DxfVersion::AC1009, DxfVersion::AC1012, DxfVersion::AC1014] {
        let mut doc = CadDocument::with_version(version);
        doc.add_entity(line_entity([0.,0.,20.,0.], 3)?)?;
        let bytes = acadrust::DwgWriter::write_to_vec(&doc)?;
        let scene = Drawing::scene_with_budget(Cursor::new(&bytes), 768 << 20)?;
        assert!(scene.starts_with(b"OCR") || scene.starts_with(b"OCS"));
        assert!(Drawing::scene_with_budget(Cursor::new(&bytes), bytes.len()).is_err());
    }
    Ok(())
}
