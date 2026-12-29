//! Replace one canonical LINE or plain source path, or remove its model reference.
use super::*;
use acadrust::{types::Handle};

// Object references follow the data bits. Resolve absolute and relative forms
// before deciding that a handle can disappear. Refuse unknown encodings.
pub(super) fn check_removed_links(raw: &[u8], owner: u64, removed: &[u64]) -> Result<()> {
    check_record_links(split(raw)?, owner, removed)
}

pub(super) fn check_record_links((bits, start): (Vec<u8>, usize), owner: u64, removed: &[u64]) -> Result<()> {
    let bytes = bits[start..]
        .chunks_exact(8)
        .map(|b| b.iter().fold(0u8, |v, &bit| v << 1 | bit));
    check_links(bytes, owner, |id| removed.contains(&id))
}

pub(super) fn check_links(mut bytes: impl Iterator<Item=u8>, owner: u64,
                          removed: impl Fn(u64) -> bool) -> Result<()> {
    while let Some(tag) = bytes.next() {
        let width = tag & 15;
        if width > 8 {
            return Err("Long reference".into());
        }
        let mut id = 0u64;
        for _ in 0..width {
            id = id << 8 | u64::from(bytes.next().ok_or("Short reference")?);
        }
        let link = match tag >> 4 {
            0..=5 => Some(id),
            6 if width == 0 => owner.checked_add(1),
            8 if width == 0 => owner.checked_sub(1),
            10 => owner.checked_add(id),
            12 => owner.checked_sub(id),
            _ => None,
        }
        .ok_or("Unknown handle reference")?;
        if removed(link) {
            return Err("Referenced entity".into());
        }
    }
    Ok(())
}

#[test]
fn rejects_absolute_relative_and_incomplete_links() {
    // Minimal fixture for the checked record payload after CRC validation.
    for bytes in [&[0x51, 42][..], &[0x60], &[0xa1, 1], &[0x52, 42], &[0xf0]] {
        let mut raw = vec![0, 0, (bytes.len() * 8) as u8];
        raw.extend_from_slice(bytes);
        raw.extend_from_slice(&[0, 0]);
        assert!(check_removed_links(&raw, 41, &[42]).is_err());
    }
}

// record() has verified both CRCs. DWG handles are whole bytes, so the
// remainder of the handle stream is padding. ACadSharp fills it with zeros
// and ACadRust fills it with ones. Require identical sizes and payload bits.
pub(super) fn matching_payload(raw: &[u8], baseline: &[u8], decode: fn(&[u8]) -> Result<(Vec<u8>,usize)>) -> Result<bool> {
    if raw.len() != baseline.len() {
        return Ok(false);
    }
    let (bits, start) = decode(raw)?;
    let (other, other_start) = decode(baseline)?;
    let padding = (bits.len() - start) % 8;
    let end = bits.len() - padding;
    Ok(bits.len() == other.len()
        && start == other_start
        && bits[..end] == other[..end]
        && bits[end..].iter().all(|&bit| bit == 0)
        && other[end..].iter().all(|&bit| bit == 1))
}

#[test]
fn only_handle_padding_can_differ() {
    // Ten stream bits contain a complete handle and two pad bits.
    let original = [2, 0, 10, 0x81, 0x40, 0, 0];
    let mut baseline = [2, 0, 10, 0x81, 0x43, 0, 0];
    assert!(matching_payload(&original, &baseline, split).unwrap());
    for index in [2, 3, 4] {
        baseline[index] ^= 4;
        assert!(!matching_payload(&original, &baseline, split).unwrap());
        baseline[index] ^= 4;
    }
}

pub fn change(bytes: &[u8], id: u64, replacement: Option<([f64; 4], i32)>) -> Result<Vec<u8>> {
    let doc = crate::external::line_document(bytes)?;
    apply(bytes, doc, id, Edit::Line(replacement))
}

pub(super) enum Edit {
    Line(Option<([f64; 4], i32)>),
    Path(super::path::PathEdit),
}

// Only an unsupported input profile permits a retry in another writer.
// Once validated, any target, dependency or preservation failure is terminal.
#[cfg(test)]
pub(crate) fn try_line_change(
    bytes: &[u8], id: u64, xy: [f64; 4], color: i32, delete: bool,
) -> Result<Option<Vec<u8>>> {
    try_visible_line_change(bytes, id, xy, color, delete, 0)
}

pub(crate) fn try_visible_line_change(
    bytes: &[u8], id: u64, xy: [f64; 4], color: i32, delete: bool, visible_layer: u64,
) -> Result<Option<Vec<u8>>> {
    let Ok(doc) = crate::external::line_document(bytes) else { return Ok(None) };
    if delete {
        let Some(EntityType::Line(line)) = doc.get_entity(Handle::new(id)) else {
            return Err("Missing selected LINE".into());
        };
        if [line.start.x, line.start.y, line.end.x, line.end.y] != xy
            || line.common.color != Color::from_index(color as i16)
        {
            return Err("Selected LINE changed".into());
        }
    }
    let edit = Edit::Line((!delete).then_some((xy, color)));
    apply_visible(bytes, doc, id, edit, visible_layer).map(Some)
}

pub(super) fn apply(
    bytes: &[u8], doc: acadrust::CadDocument, id: u64, edit: Edit,
) -> Result<Vec<u8>> {
    apply_visible(bytes, doc, id, edit, 0)
}

pub(super) fn apply_visible(
    bytes: &[u8], mut doc: acadrust::CadDocument, id: u64, edit: Edit, visible_layer: u64,
) -> Result<Vec<u8>> {
    let inline_offset = matches!(doc.version, DxfVersion::AC1015 | DxfVersion::AC1018 | DxfVersion::AC1021);
    let record = if inline_offset { legacy::raw } else { super::record };
    let decode = if inline_offset { legacy::bits } else { super::split };
    let handle = Handle::new(id);
    let space = doc.block_records.get("*Model_Space").ok_or("No model")?;
    let model = space.handle.value();
    let mut members: Vec<_> = space.entity_handles.iter().map(|h| h.value()).collect();
    let index = members
        .iter()
        .position(|&h| h == id)
        .ok_or("Missing target")?;
    let seed = doc.header.handle_seed;
    let target = doc.get_entity(handle).ok_or("Missing LINE")?.common();
    if !target.reactors.is_empty() || crate::hatch::referenced_sources(&doc).contains(&handle)
    {
        return Err("Referenced drawing boundary".into());
    }
    if target.layer != NAME && crate::external::has_preview(&doc) {
        return Err("Only drawing-layer lines can change alongside saved graphics".into());
    }
    let layer_name = target.layer.clone();
    let layer = target.layer_handle.ok_or("Missing layer")?;
    let weight = target.line_weight;
    let linetype = target.linetype.clone();
    let linetype_handle = target.linetype_handle;
    let scale = target.linetype_scale;
    let material = target.material_handle;
    let source_line = layer_name != NAME || matches!(&edit, Edit::Path(_));
    let (deleting, plinegen) = match &edit {
        Edit::Line(replacement) => {
            crate::line_change::check_visible_member(&doc, &layer_name, handle, visible_layer)?;
            (replacement.is_none(), false)
        }
        Edit::Path(path) => (path.delete, path.check_visible(&doc, handle, path.delete, visible_layer)?),
    };
    if !(1..=MAX_HANDLE).contains(&seed)
        || id >= seed
        || id == 0
        || !known_dependencies(&doc)?
    {
        return Err("Unsupported foreign dependencies".into());
    }
    // Discard passthrough bytes. The serializer must reproduce the original
    // target, except for proven source padding, before replacement.
    doc.get_entity_mut(handle).ok_or("Missing LINE")?;
    let baseline = Sections::extract(&DwgWriter::write_to_vec(&doc)?)?;
    let baseline_map = read_handles(&baseline.data[HANDLES])?;
    let old = record(
        &baseline.data[OBJECTS],
        *baseline_map.get(&id).ok_or("Missing baseline")?,
    )?
    .to_vec();
    drop(baseline);
    match &edit {
        Edit::Line(Some((xy, color))) =>
            crate::line_change::mutate_visible(&mut doc, &layer_name, id as i64, xy, *color, visible_layer)?,
        Edit::Line(None) =>
            crate::line_change::mutate_visible(&mut doc, &layer_name, id as i64, &[], 7, visible_layer)?,
        Edit::Path(path) => path.apply(&mut doc, handle)?,
    }
    if deleting {
        members.remove(index);
    }
    if !DwgWriter::write_diagnostics(&doc).is_empty() {
        return Err("Writer diagnostics".into());
    }
    let donor = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let (mut original, generated) = section_pair(bytes, &donor)?;
    let mut map = read_handles(&original.data[HANDLES])?;
    let other = read_handles(&generated.data[HANDLES])?;
    let canonical = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if map.len() > MAX_DIRECT_RECORDS || canonical != original.data[HANDLES]
        || !map.contains_key(&id)
        || !map.contains_key(&model)
        || map.keys().any(|&h| h >= seed)
        || (!inline_offset && (map.len() != other.len() + usize::from(deleting)
            || other.keys().any(|h| !map.contains_key(h))))
        // The legacy donor can synthesize an unrelated dictionary. Never copy it.
        || (inline_offset && (original.code_page != generated.code_page
            || map.keys().any(|&h| h != id && !other.contains_key(&h))
            || other.keys().any(|&h| h < seed && !map.contains_key(&h))))
        || other.contains_key(&id) == deleting
    {
        return Err("Changed handle set".into());
    }
    let r2000 = original.version == DxfVersion::AC1015;
    if r2000 {
        let mut before = members.clone();
        if deleting { before.insert(index, id); }
        r2000::check_entity(record(&original.data[OBJECTS], map[&id])?,id,&before,index)?;
        if deleting {
            r2000::chain(&mut original, &mut map, model, &before, &members)?;
            r2000::metadata(&mut original, map.len()-1, seed, seed)?;
        } else {
            r2000::check_entity(record(&generated.data[OBJECTS], other[&id])?,id,&members,index)?;
        }
    }
    let source = &original.data[OBJECTS];
    for (&h, &offset) in &map {
        let raw = record(source, offset)?;
        if h == id && raw != old && !(source_line && matching_payload(raw, &old, decode)?) {
            return Err("Noncanonical LINE".into());
        }
        if (deleting || source_line) && h != model && h != id {
            let unlinked = if r2000 && !deleting {
                r2000::without_chain(raw, h, &members, index)?
            } else { None };
            check_record_links(decode(unlinked.as_deref().unwrap_or(raw))?, h, &[id])?;
        }
    }
    let redirect = if deleting { model } else { id };
    let changed = record(&generated.data[OBJECTS], other[&redirect])?;
    if deleting && r2000 {
        map.remove(&id);
    } else if deleting && inline_offset {
        let mut previous = members.clone();
        previous.insert(index, id);
        legacy::prove(original.version, changed, record(source, map[&model])?, &members, &previous, true)?;
        map.remove(&id);
    } else if deleting {
        // In reverse, reinserting the deleted handle at the same position
        // must reproduce the old model record, including its other members.
        prove_insert(
            changed,
            record(source, map[&model])?,
            owner_count_bit(original.version, 41),
            &members,
            40,
            0x31,
            id,
            index,
        )?;
        map.remove(&id);
    }
    let objects = original.data.get_mut(OBJECTS).ok_or("Missing objects")?;
    if !(deleting && r2000) {
        map.insert(redirect, objects.len() as i64);
        objects.extend_from_slice(changed);
    }
    let handles = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if read_handles(&handles)? != map {
        return Err("Handle map mismatch".into());
    }
    original.data.insert(HANDLES.into(), handles);
    let output = original.repack()?;
    let check = crate::external::line_document(&output)?;
    if check.header.handle_seed != seed
        || check.layers.get(&layer_name).map(|l| l.handle) != Some(layer)
        || (visible_layer != 0 && !check.layers.get(&layer_name).is_some_and(|l| l.is_off()))
        || check
            .model_space_entities()
            .map(|e| e.common().handle.value())
            .ne(members)
        || check.get_entity(handle).is_some() == deleting
    {
        return Err("Unexpected edited model".into());
    }
    if !deleting {
        let item = check.get_entity(handle).ok_or("Lost edited entity")?;
        let color = match edit {
            Edit::Line(Some((xy, color))) => {
                crate::line_change::check_visible_member(&check, &layer_name, handle, visible_layer)?;
                let EntityType::Line(l) = item else { return Err("Lost LINE".into()) };
                if [l.start.x, l.start.y, l.end.x, l.end.y] != xy {
                    return Err("Changed LINE endpoints".into());
                }
                color
            }
            Edit::Path(path) if path.check_visible(&check, handle, true, visible_layer)? == plinegen => path.color,
            _ => return Err("Changed entity style".into()),
        };
        let c = item.common();
        if c.layer_handle != Some(layer) || c.layer != layer_name
            || c.owner_handle.value() != model
            || c.color != Color::from_index(color as i16)
            || c.line_weight != weight
            || c.linetype != linetype
            || c.linetype_handle != linetype_handle
            || c.linetype_scale != scale
            || c.material_handle != material
        {
            return Err("Edited entity verification failed".into());
        }
    }
    Ok(output)
}
