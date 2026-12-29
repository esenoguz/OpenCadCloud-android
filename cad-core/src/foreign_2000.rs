//! R2000 uses absolute file offsets, a six-entry directory and a linked model.
//! Preserve the original section order, preview and every inactive object byte.
use super::*;
use std::collections::{HashMap, HashSet};

const CLASSES: &str = "AcDb:Classes";
const AUX: &str = "AcDb:AuxHeader";
const FREE: &str = "AcDb:ObjFreeSpace";
const TEMPLATE: &str = "AcDb:Template";
const PREVIEW: &str = "AcDb:Preview";
// Section locators in this format use 32-bit absolute offsets.
const INDEXED_LIMIT: usize = u32::MAX as usize;
const DIRECTORY: [&str; 6] = [HEADER, CLASSES, HANDLES, FREE, TEMPLATE, AUX];
const END: [u8; 16] = [
    0x95, 0xa0, 0x4e, 0x28, 0x99, 0x82, 0x1a, 0xe5, 0x5e, 0x41, 0xe0, 0x5f, 0x9d, 0x3a, 0x4d, 0,
];
type Map = HashMap<u64, i64>;

fn word(bytes: &[u8], at: usize) -> usize {
    u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap()) as usize
}

fn handles(map: &Map, base: usize) -> Result<Vec<u8>> {
    let entries = map
        .iter()
        .map(|(&id, &offset)| (id, offset))
        .collect::<Vec<_>>();
    Ok(write_handles(&entries, i32::try_from(base)?))
}

struct Directory<'a> {
    data: BTreeMap<&'static str, &'a [u8]>,
    order: Vec<(String, usize)>,
    map: Map,
    object_start: usize,
}

// Borrow the section ranges during admission. Only the preserving writer needs
// owned copies and a handle stream rebased to the object section.
fn directory(bytes: &[u8]) -> Result<Directory<'_>> {
    parse_directory(bytes, false)
}

fn parse_directory(bytes: &[u8], indexed: bool) -> Result<Directory<'_>> {
    let (file_limit, handle_limit, records) = if indexed {
        (INDEXED_LIMIT, 8 << 20, 2_000_000)
    } else {
        (MAX, 64 << 10, MAX_DIRECT_RECORDS)
    };
    if !(97..=file_limit).contains(&bytes.len())
        || !bytes.starts_with(b"AC1015")
        || word(bytes, 21) != 6
        || bytes[81..97] != END
        || crc16(0xc0c1, &bytes[..79]).to_le_bytes() != bytes[79..81]
        || !crate::external::legacy_page(u16::from_le_bytes([bytes[19], bytes[20]]))
    {
        return Err("Unsupported R2000 directory".into());
    }
    let mut spans = Vec::new();
    for (i, name) in DIRECTORY.iter().enumerate() {
        let at = 25 + i * 9;
        let start = word(bytes, at + 1);
        let len = word(bytes, at + 5);
        if bytes[at] != i as u8 || len == 0 || start > bytes.len() || len > bytes.len() - start {
            return Err("Invalid R2000 section".into());
        }
        spans.push((start, start + len, *name));
    }
    // The independent generator puts the preview before HEADER. ACadRust
    // puts it last. Both profiles have objects immediately before HANDLES.
    let preview = word(bytes, 13);
    let early = spans[0].0 != 97;
    let preview_end = if early { spans[0].0 } else { bytes.len() };
    let objects = if early { spans[1].1 } else { spans[5].1 };
    let table = spans[2].0;
    spans.extend([(preview, preview_end, PREVIEW), (objects, table, OBJECTS)]);
    spans.sort_unstable();
    let mut data = BTreeMap::new();
    let mut order = Vec::new();
    let mut pos = 97;
    for (start, end, name) in spans {
        if start != pos || end <= start || end > bytes.len() {
            return Err("R2000 section gap".into());
        }
        order.push((name.to_string(), end - start));
        data.insert(name, &bytes[start..end]);
        pos = end;
    }
    let expected = if early {
        [
            AUX, PREVIEW, HEADER, CLASSES, OBJECTS, HANDLES, FREE, TEMPLATE,
        ]
    } else {
        [
            HEADER, CLASSES, FREE, TEMPLATE, AUX, OBJECTS, HANDLES, PREVIEW,
        ]
    };
    if order.iter().map(|(name, _)| name.as_str()).ne(expected) {
        return Err("Unknown R2000 section order".into());
    }
    if pos != bytes.len()
        || data[AUX].len() != 123
        || data[FREE].len() != 53
        || data[TEMPLATE].len() != 4
        || data[PREVIEW].len() != 37
        || data[PREVIEW][16..21] != [1, 0, 0, 0, 0]
    {
        return Err("Unsupported R2000 metadata".into());
    }
    let header = data[HEADER];
    if header.len() < 38
        || !(header.len() == word(header, 16) + 38
            || (header.len() == word(header, 16) + 46 && header.ends_with(&[0; 8])))
    {
        return Err("R2000 header length".into());
    }
    let end = 20 + word(header, 16);
    if crc16(0xc0c1, &header[16..end]).to_le_bytes() != header[end..end + 2] {
        return Err("R2000 header CRC".into());
    }
    if data[HANDLES].len() > handle_limit || (indexed && header.len() > 1 << 20) {
        return Err("R2000 handle section budget".into());
    }
    let mut map = read_handles(data[HANDLES])?;
    if map.len() > records || map.is_empty() || map.contains_key(&0)
        || map.len() != word(data[FREE], 4)
        || handles(&map, 0)? != data[HANDLES]
    {
        return Err("Invalid R2000 index".into());
    }
    for offset in map.values_mut() {
        if !(objects as i64..table as i64).contains(offset) {
            return Err("Invalid R2000 offset".into());
        }
        *offset -= objects as i64;
    }
    Ok(Directory { data, order, map, object_start: objects })
}

// Viewing needs only the live sections. Real files may contain thumbnails,
// a second header and unused gaps. Never use this layout for rewriting.
fn display_directory(bytes: &[u8]) -> Result<Directory<'_>> {
    let count = if bytes.starts_with(b"AC1014") { 5 } else { 6 };
    let end = 25 + 9 * count;
    if bytes.len() < end + 18 || word(bytes, 21) != count
        || bytes[end + 2..end + 18] != END
        || crc16(0xc0c1, &bytes[..end]).to_le_bytes() != bytes[end..end + 2]
    { return Err("Invalid legacy directory".into()); }
    let mut data = BTreeMap::new();
    let mut ranges = Vec::new();
    for (i, &name) in DIRECTORY[..count].iter().enumerate() {
        let at = 25 + i * 9;
        let start = word(bytes, at + 1);
        let len = word(bytes, at + 5);
        if bytes[at] != i as u8 { return Err("Invalid section id".into()); }
        if i >= 3 && start == 0 && len == 0 { continue; }
        if start < end + 18 || len == 0 || start > bytes.len() || len > bytes.len() - start {
            return Err("Invalid section extent".into());
        }
        ranges.push((start, start + len));
        data.insert(name, &bytes[start..start + len]);
    }
    let header = data[HEADER];
    if !(38..=1<<20).contains(&header.len()) || word(header,16) > header.len()-38
        || data[CLASSES].len() > 1<<20 || data[HANDLES].len() > 8<<20 {
        return Err("Invalid legacy section size".into());
    }
    let stop = 20 + word(header,16);
    if crc16(0xc0c1,&header[16..stop]).to_le_bytes() != header[stop..stop+2] {
        return Err("Invalid legacy header CRC".into());
    }
    let object_start = ranges[1].1;
    let table = ranges[2].0;
    if object_start >= table { return Err("Missing legacy objects".into()); }
    ranges.push((object_start,table));
    ranges.sort_unstable();
    if ranges.windows(2).any(|w| w[0].1 > w[1].0) { return Err("Overlapping legacy sections".into()); }
    let mut stream = data[HANDLES];
    loop {
        if stream.len() < 4 { return Err("Truncated handle page".into()); }
        let len = u16::from_be_bytes([stream[0],stream[1]]) as usize;
        if !(2..=2048).contains(&len) || len+2 > stream.len()
            || crc16(0xc0c1,&stream[..len]).to_be_bytes() != stream[len..len+2] {
            return Err("Invalid handle page".into());
        }
        stream = &stream[len+2..];
        if len == 2 { break; }
    }
    if !stream.is_empty() { return Err("Trailing handle data".into()); }
    let mut map = read_handles(data[HANDLES])?;
    if map.is_empty() || map.len() > 2_000_000 || map.contains_key(&0) {
        return Err("Invalid legacy handle count".into());
    }
    for offset in map.values_mut() {
        if !(object_start as i64..table as i64).contains(offset) {
            return Err("Invalid legacy object offset".into());
        }
        *offset -= object_start as i64;
    }
    data.insert(OBJECTS,&bytes[object_start..table]);
    Ok(Directory { data, order: Vec::new(), map, object_start })
}

// Keep indexed viewing independent of the compact preserving writer. Reuse
// the source allocation for the object stream after rebasing absolute offsets.
pub(crate) fn indexed(mut bytes: Vec<u8>, scene: bool) -> Result<crate::large_drawing::Drawing> {
    let Directory { data, map, object_start: start, .. } = if scene {
        display_directory(&bytes).or_else(|_| parse_directory(&bytes, true))?
    } else { parse_directory(&bytes, true)? };
    let version = if bytes.starts_with(b"AC1014") { DxfVersion::AC1014 } else { DxfVersion::AC1015 };
    let mut sections = BTreeMap::new();
    sections.insert(HEADER, data[HEADER].to_vec());
    if data[CLASSES].len() <= 1 << 20 {
        sections.insert(CLASSES, data[CLASSES].to_vec());
    }
    sections.insert(HANDLES, handles(&map, 0)?);
    drop(map);
    let objects = data[OBJECTS];
    let len = objects.len();
    let maintenance = bytes[11];
    let page = u16::from_le_bytes([bytes[19], bytes[20]]);
    bytes.copy_within(start..start + len, 0);
    bytes.truncate(len);
    sections.insert(OBJECTS, bytes);
    crate::large_drawing::Drawing::read_mode(version, maintenance, page, scene, |name| {
        sections.remove(name).ok_or_else(|| "Missing R2000 section".into())
    })
}

pub(crate) fn preflight(bytes: &[u8], minimum: usize) -> Result<usize> {
    let Directory { data, map, .. } = directory(bytes)?;
    let objects = data[OBJECTS];
    if objects.len() <= minimum || map.is_empty() || map.contains_key(&0) {
        return Err("Invalid R2000 object directory".into());
    }
    // Bound each CRC read by the next live record. Unreferenced bytes between
    // objects are valid in an incrementally saved file.
    let mut offsets = map.values().map(|&v| v as usize).collect::<Vec<_>>();
    offsets.sort_unstable();
    offsets.push(objects.len());
    for pair in offsets.windows(2) {
        legacy::raw(&objects[pair[0]..pair[1]], 0)?;
    }
    Ok(map.len())
}

pub(super) fn extract(bytes: &[u8]) -> Result<Sections> {
    owned_sections(bytes, directory(bytes)?)
}

pub(super) fn extract_indexed(bytes: &[u8]) -> Result<Sections> {
    owned_sections(bytes, parse_directory(bytes, true)?)
}

fn owned_sections(bytes: &[u8], directory: Directory<'_>) -> Result<Sections> {
    let Directory { data, order, map, .. } = directory;
    let relative = handles(&map, 0)?;
    drop(map);
    let mut data = data
        .into_iter()
        .filter(|(name, _)| *name != HANDLES)
        .map(|(name, section)| (name.to_string(), section.to_vec()))
        .collect::<BTreeMap<_, _>>();
    data.insert(HANDLES.into(), relative);
    Ok(Sections {
        version: DxfVersion::AC1015,
        maintenance: bytes[11],
        code_page: u16::from_le_bytes([bytes[19], bytes[20]]),
        uncompressed: vec![],
        dependency_size: None,
        order,
        data,
        directory: Some(bytes[..97].try_into()?),
    })
}

pub(super) fn repack(src: &Sections) -> Result<Vec<u8>> {
    Ok(pack_sections(src, MAX, extract)?.0)
}

pub(super) fn repack_indexed(src: &Sections) -> Result<(Vec<u8>, Sections)> {
    pack_sections(src, INDEXED_LIMIT, extract_indexed)
}

fn pack_sections(
    src: &Sections,
    limit: usize,
    verify: fn(&[u8]) -> Result<Sections>,
) -> Result<(Vec<u8>, Sections)> {
    // Resolve the absolute offsets before allocating the final file. A change
    // in the first offset can change the size of the encoded handle table.
    let directory = src.directory.ok_or("Missing R2000 directory")?;
    let prefix_size = src.order.iter()
        .take_while(|(name, _)| name.as_str() != OBJECTS)
        .map(|(name, _)| src.data[name].len())
        .sum::<usize>();
    let base = directory.len() + prefix_size;
    let absolute = handles(&read_handles(&src.data[HANDLES])?, base)?;
    let section_size = src.data.iter()
        .filter(|(name, _)| name.as_str() != HANDLES)
        .map(|(_, bytes)| bytes.len())
        .sum::<usize>();
    let size = directory.len() + absolute.len() + section_size;
    if size > limit {
        return Err("R2000 output size limit".into());
    }
    let mut out = Vec::with_capacity(size);
    out.extend_from_slice(&directory);
    for (name, old_size) in &src.order {
        let start = out.len();
        match name.as_str() {
            OBJECTS => out.extend_from_slice(&src.data[name]),
            HEADER if limit == INDEXED_LIMIT => out.extend_from_slice(&src.data[name]),
            HANDLES => out.extend_from_slice(&absolute),
            PREVIEW => {
                out[13..17].copy_from_slice(&u32::try_from(start)?.to_le_bytes());
                out.extend_from_slice(&src.data[name]);
            }
            _ => {
                if src.data[name].len() != *old_size {
                    return Err("R2000 metadata length change".into());
                }
                out.extend_from_slice(&src.data[name]);
            }
        }
        if let Some(i) = DIRECTORY.iter().position(|n| *n == name) {
            let at = 26 + i * 9;
            let size = out.len() - start;
            out[at..at + 4].copy_from_slice(&u32::try_from(start)?.to_le_bytes());
            out[at + 4..at + 8].copy_from_slice(&u32::try_from(size)?.to_le_bytes());
        }
    }
    let crc = crc16(0xc0c1, &out[..79]);
    out[79..81].copy_from_slice(&crc.to_le_bytes());
    drop(absolute);
    let reopened = verify(&out)?;
    if reopened.data != src.data {
        return Err("R2000 section verification".into());
    }
    Ok((out, reopened))
}

pub(super) fn metadata(src: &mut Sections, count: usize, old: u64, next: u64) -> Result<()> {
    let aux = src.data.get_mut(AUX).ok_or("No auxiliary header")?;
    if word(aux, 79) as u64 != old {
        return Err("R2000 auxiliary seed mismatch".into());
    }
    aux[79..83].copy_from_slice(&u32::try_from(next)?.to_le_bytes());
    let free = src.data.get_mut(FREE).ok_or("No object count")?;
    free[4..8].copy_from_slice(&u32::try_from(count)?.to_le_bytes());
    Ok(())
}

// Replace only explicitly decoded previous/next pointers. Keep the layer,
// linetype, coordinates and any unused padding exactly as received.
fn pointer(id: u64) -> Result<Vec<u8>> {
    if id == 0 {
        Ok(vec![0, 1, 0, 0, 0, 0, 0, 0])
    } else {
        wide_handle_bits(0x41, id)
    }
}

fn pack(bits: Vec<u8>) -> Result<Vec<u8>> {
    if bits.len() % 8 != 0 || bits.len() / 8 > 0x7fff {
        return Err("R2000 record length".into());
    }
    let mut raw = ((bits.len() / 8) as u16).to_le_bytes().to_vec();
    raw.extend(
        bits.chunks_exact(8)
            .map(|w| w.iter().fold(0u8, |v, &b| v << 1 | b)),
    );
    raw.extend(crc16(0xc0c1, &raw).to_le_bytes());
    Ok(raw)
}

pub(super) fn linked(raw: &[u8], id: u64, old: (u64, u64), new: (u64, u64)) -> Result<Vec<u8>> {
    use acadrust::io::dwg::{dwg_stream_readers::bit_reader::DwgBitReader, DwgVersion};
    let (mut bits, base) = legacy::bits(raw)?;
    let (start, len) = record_size(raw)?;
    let mut r = DwgBitReader::new(
        raw[start..start + len].to_vec(),
        DwgVersion::AC15,
        DxfVersion::AC1015,
    );
    r.read_object_type();
    if r.read_raw_long() != base as i64 || r.read_handle() != id {
        return Err("Invalid R2000 entity header".into());
    }
    let n = usize::try_from(r.read_bit_short())?;
    if n != 0 {
        let tag = crate::box_note::HEIGHT_TAG;
        if !(n == crate::pen::MARKER.len() || n == tag.len() + 8 || n == 62) || r.read_handle() == 0
        {
            return Err("Unsupported R2000 metadata".into());
        }
        let bytes: Vec<_> = (0..n).map(|_| r.read_byte()).collect();
        if (bytes != crate::pen::MARKER
            && !(bytes.len() == tag.len() + 8 && bytes.starts_with(tag))
            && !crate::dim_note::legacy_override(&bytes))
            || r.read_bit_short() != 0
        {
            return Err("Unsupported R2000 entity tag".into());
        }
    }
    if r.read_bit() || r.read_2bits() != 2 || r.read_bit_long() != 0 {
        return Err("Unsupported R2000 neighbor".into());
    }
    let flag = usize::try_from(r.position_in_bits())?;
    let implicit = r.read_bit();
    if flag >= base {
        return Err("Invalid R2000 neighbor flag".into());
    }
    r.set_position_in_bits(base as i64);
    if r.read_handle_relative(id) != 0 {
        return Err("R2000 extension dictionary".into());
    }
    let at = usize::try_from(r.position_in_bits())?;
    let pair = if implicit {
        (id - 1, id + 1)
    } else {
        (r.read_handle_relative(id), r.read_handle_relative(id))
    };
    let end = usize::try_from(r.position_in_bits())?;
    r.check_error()?;
    if pair != old || end > bits.len() {
        return Err("Unexpected R2000 neighbors".into());
    }
    if old == new {
        return Ok(raw.to_vec());
    }
    bits[flag] = 0;
    bits.splice(at..end, pointer(new.0)?.into_iter().chain(pointer(new.1)?));
    pack(bits)
}

fn ends(ids: &[u64]) -> Result<Vec<u8>> {
    // The R2000 block header always carries both soft pointers, including
    // the two null handles of an empty model.
    let first = ids.first().copied().unwrap_or(0);
    let last = ids.last().copied().unwrap_or(0);
    Ok([pointer(first)?, pointer(last)?].concat())
}

fn replace(src: &mut Sections, map: &mut Map, id: u64, raw: &[u8]) -> Result<()> {
    let objects = src.data.get_mut(OBJECTS).ok_or("Missing R2000 objects")?;
    if objects.len() + raw.len() > INDEXED_LIMIT {
        return Err("R2000 object size limit".into());
    }
    map.insert(id, objects.len() as i64);
    objects.extend_from_slice(raw);
    Ok(())
}

pub(super) fn neighbors(ids: &[u64], i: usize) -> (u64, u64) {
    (
        i.checked_sub(1).map_or(0, |p| ids[p]),
        ids.get(i + 1).copied().unwrap_or(0),
    )
}

pub(super) fn chain(
    src: &mut Sections,
    map: &mut Map,
    model: u64,
    before: &[u64],
    after: &[u64],
) -> Result<()> {
    let positions: HashMap<_, _> = before.iter().enumerate().map(|(i, &id)| (id, i)).collect();
    let survivors = after.iter().enumerate()
        .filter_map(|(j, id)| positions.get(id).map(|&i| (i, j)));
    update_chain(src, map, model, before, after, survivors)
}

// The indexed reader has already walked the chain in order. Deletions keep
// that order, so no second handle index is needed for the surviving members.
pub(super) fn indexed_chain(
    src: &mut Sections,
    map: &mut Map,
    model: u64,
    before: &[u64],
    appended: &[u64],
    removed: &HashSet<u64>,
) -> Result<Vec<u64>> {
    let mut after = Vec::with_capacity(before.len() + appended.len());
    for (i, &id) in before.iter().enumerate() {
        if removed.contains(&id) {
            let offset = *map.get(&id).ok_or("Missing removed R2000 entity")?;
            check_entity(legacy::raw(&src.data[OBJECTS], offset)?, id, before, i)?;
        } else {
            after.push(id);
        }
    }
    if after.len() + removed.len() != before.len()
        || appended.iter().any(|id| *id == 0 || map.contains_key(id))
        || appended.windows(2).any(|pair| pair[0] >= pair[1])
    {
        return Err("Invalid R2000 membership change".into());
    }
    after.extend_from_slice(appended);
    let survivors = (0..before.len()).filter(|&i| !removed.contains(&before[i])).zip(0..);
    update_chain(src, map, model, before, &after, survivors)?;
    Ok(after)
}

pub(super) fn indexed_donor(
    raw: &[u8],
    id: u64,
    donor_ids: &[u64],
    members: &[u64],
) -> Result<Vec<u8>> {
    let old = donor_ids.iter().position(|&h| h == id).ok_or("Missing R2000 donor")?;
    // Appended batches are at the tail. Replacements retain their old slot.
    let new = members.iter().rposition(|&h| h == id).ok_or("Missing R2000 member")?;
    linked(raw, id, neighbors(donor_ids, old), neighbors(members, new))
}

fn update_chain(
    src: &mut Sections,
    map: &mut Map,
    model: u64,
    before: &[u64],
    after: &[u64],
    survivors: impl Iterator<Item = (usize, usize)>,
) -> Result<()> {
    let model_raw = legacy::raw(
        &src.data[OBJECTS],
        *map.get(&model).ok_or("Missing R2000 model")?,
    )?;
    let (mut bits, base) = legacy::bits(model_raw)?;
    // Standard single-byte control, no reactors, null extension dictionary,
    // single-byte BLOCK handle, then first and last soft pointers.
    let start = base + 48;
    let old = ends(before)?;
    let end = start + old.len();
    if bits.get(start..end) != Some(old.as_slice())
        || !(32..40).contains(&bits.len().saturating_sub(end))
    {
        return Err("Unsupported R2000 model chain".into());
    }
    let new = ends(after)?;
    if old != new {
        bits.splice(start..end, new);
        replace(src, map, model, &pack(bits)?)?;
    }
    // Only the survivors next to a removed range or an appended batch
    // acquire different pointers. Never serialize unrelated neighbors.
    for (i, j) in survivors {
        let id = before[i];
        if neighbors(before, i) == neighbors(after, j) {
            continue;
        }
        let offset = *map.get(&id).ok_or("Missing R2000 neighbor")?;
        let raw = legacy::raw(&src.data[OBJECTS], offset)?;
        let changed = linked(raw, id, neighbors(before, i), neighbors(after, j))?;
        replace(src, map, id, &changed)?;
    }
    Ok(())
}

pub(super) fn check_entity(raw: &[u8], id: u64, ids: &[u64], i: usize) -> Result<()> {
    let pair = neighbors(ids, i);
    linked(raw, id, pair, pair)?;
    Ok(())
}

// When checking a source edit for unexpected references, exclude only the
// verified chain pointers of its immediate neighbors.
pub(super) fn without_chain(
    raw: &[u8],
    id: u64,
    members: &[u64],
    index: usize,
) -> Result<Option<Vec<u8>>> {
    for i in [index.checked_sub(1), index.checked_add(1)]
        .into_iter()
        .flatten()
    {
        if members.get(i) == Some(&id) {
            return Ok(Some(linked(raw, id, neighbors(members, i), (0, 0))?));
        }
    }
    Ok(None)
}
