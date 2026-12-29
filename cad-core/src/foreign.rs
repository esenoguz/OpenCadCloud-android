//! Direct drawing and annotation preservation for AC1024/AC1027/AC1032 and qualified AC1015/AC1018/AC1021 draft changes.
use crate::external::{MAX_DIRECT_RECORDS, MAX_MEMBERS};
use acadrust::{
    entities::Line,
    types::{Color, LineWeight},
    DwgReader, DwgWriter, EntityType,
};
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
fn reader(bytes: &[u8]) -> DwgReader<Cursor<&[u8]>> {
    let mut r = DwgReader::from_stream(Cursor::new(bytes));
    r.options.max_section_bytes = Some(MAX);
    r.options.max_decompressed_bytes = Some(MAX);
    r
}
use acadrust::io::dwg::{
    crc::crc16,
    dwg_stream_readers::{handle_reader::read_handles, header_reader::read_header},
    dwg_stream_writers::handle_writer::write_handles,
    DwgFileHeaderWriterAC18,
};
use acadrust::types::DxfVersion;
use std::{collections::BTreeMap, io::Cursor};

#[path = "foreign_large.rs"]
pub mod large;
#[path = "foreign_dependency.rs"]
mod dependency;

const OBJECTS: &str = "AcDb:AcDbObjects";
const HANDLES: &str = "AcDb:Handles";
const HEADER: &str = "AcDb:Header";
const MAX: usize = 8 * 1024 * 1024;

struct Sections {
    directory: Option<[u8; 97]>,
    version: DxfVersion,
    maintenance: u8,
    code_page: u16,
    uncompressed: Vec<String>,
    dependency_size: Option<usize>,
    order: Vec<(String, usize)>,
    data: BTreeMap<String, Vec<u8>>,
}

impl Sections {
    fn extract(bytes: &[u8]) -> Result<Self> {
        Self::extract_bounded(bytes, MAX)
    }

    fn extract_bounded(bytes: &[u8], limit: usize) -> Result<Self> {
        if limit == MAX && bytes.starts_with(b"AC1015") { return r2000::extract(bytes); }
        let mut dwg = reader(bytes);
        dwg.options.max_section_bytes = Some(limit.min(192 << 20));
        dwg.options.max_decompressed_bytes = Some(limit);
        let header = dwg.read_file_header()?;
        let version = match header.version_string.as_str() {
            "AC1021" => DxfVersion::AC1021,
            "AC1018" => DxfVersion::AC1018,
            "AC1032" => DxfVersion::AC1032,
            // The extra header length word is required by seed_patch.
            "AC1024" if header.acad_maintenance_version > 3 => DxfVersion::AC1024,
            "AC1027" if header.acad_maintenance_version > 3 => DxfVersion::AC1027,
            _ => return Err("Unsupported version or maintenance level".into()),
        };
        if header.security_type != 0
            || header.vba_project_addr != 0
        {
            return Err("Unsupported file header".into());
        }
        let mut data = BTreeMap::new();
        let mut order = vec![];
        let mut uncompressed = Vec::new();
        let mut dependency_size = None;
        let mut budget = limit;
        for section in &header.section_descriptors {
            let name = &section.name;
            let size = usize::try_from(section.compressed_size)?;
            let page = usize::try_from(section.decompressed_size)?;
            budget = budget.checked_sub(size).ok_or("Logical DWG size limit")?;
            if limit > MAX && version != DxfVersion::AC1021 && section.encoding == 1 && page % 32 == 0 {
                uncompressed.push(name.clone());
            }
            // Retain a single uncompressed dependency page as opaque bytes.
            // No dependencies are opened and no protected data is interpreted.
            if limit > MAX && version != DxfVersion::AC1021 && name == dependency::NAME && section.encrypted == 2 {
                if section.encoding != 1 || section.page_count != 1 || section.pages.len() != 1 ||
                    !(64..=0x7400).contains(&page) || page % 32 != 0 || size == 0 || size > page ||
                    data.contains_key(name) {
                    return Err("Unsupported dependency layout".into());
                }
                let desc = &section.pages[0];
                let &(pos,len) = header.page_records.get(&i32::try_from(desc.page_number)?)
                    .ok_or("Missing dependency page")?;
                if pos < 256 || len != page as i64 + 32 || desc.offset != 0 ||
                    desc.compressed_size != page as u64 {
                    return Err(format!("Invalid dependency bounds {len} {page} {}",desc.compressed_size).into());
                }
                let start = usize::try_from(pos)? + 32;
                let body = bytes.get(start..start+page).ok_or("Short dependency page")?;
                dependency::verify_page(bytes,start,body)?;
                budget = budget.checked_sub(page-size).ok_or("Dependency budget")?;
                dependency_size = Some(size);
                order.push((name.clone(),page));
                data.insert(name.clone(),body.to_vec());
                continue;
            }
            let max_page = if version == DxfVersion::AC1021 { 0xf800 } else if limit > MAX && name == "AcDb:Preview" && section.encoding == 1 && page % 32 == 0 {
                1 << 20
            } else { 0x7400 };
            if section.encrypted != 0
                || name.contains("Signature")
                || name.contains("VBA")
                || !(64..=max_page).contains(&page)
                || data.contains_key(name)
            {
                return Err(format!("Unsupported section size={size} page={page} encoding={}",section.encoding).into());
            }
            let content = if section.page_count == 0 {
                // An empty template with zero measurement uses a sparse four-byte page.
                if !matches!((name.as_str(), size),
                    ("AcDb:FileDepList" | "AcDb:RevHistory", 0..=16) | ("AcDb:Template", 4)) {
                    return Err("Unknown empty section".into());
                }
                vec![0; size]
            } else {
                let mut buffer = dwg.get_section_buffer(name, &header)?;
                if buffer.len() < size {
                    return Err("Short section".into());
                }
                buffer.truncate(size);
                buffer
            };
            order.push((name.clone(), page));
            data.insert(name.clone(), content);
        }
        uncompressed.sort_unstable();
        Ok(Self {
            directory: None,
            version,
            maintenance: header.acad_maintenance_version,
            code_page: header.code_page,
            uncompressed,
            dependency_size,
            order,
            data,
        })
    }

    fn repack(&self) -> Result<Vec<u8>> {
        if self.version == DxfVersion::AC1015 { return r2000::repack(self); }
        self.repack_bounded(MAX).map(|(bytes, _)| bytes)
    }

    // The indexed reader consumes the actual readback, never the input parts.
    fn repack_bounded(&self, limit: usize) -> Result<(Vec<u8>, Self)> {
        let mut output = Cursor::new(Vec::new());
        let map_at = if self.version == DxfVersion::AC1021 {
            use acadrust::io::dwg::file_headers::DwgFileHeaderWriterAC21;
            let mut writer = DwgFileHeaderWriterAC21::new(self.version, &mut output)?;
            // AC21 exposes no metadata setters. Require an exact match on reopen below.
            for (name, _) in &self.order {
                writer.add_section(&mut output, name, &self.data[name])?;
            }
            writer.write_file(&mut output)?;
            0
        } else {
            let mut writer = DwgFileHeaderWriterAC18::new(self.version, self.maintenance, &mut output)?;
            writer.set_code_page(self.code_page);
            for (name, page) in &self.order {
                let compress = !self.uncompressed.contains(name);
                writer.add_section(&mut output, name, &self.data[name], compress, *page)?;
            }
            let at = output.position() as usize;
            writer.write_file(&mut output)?;
            at
        };
        let mut bytes = output.into_inner();
        if let Some(size) = self.dependency_size {
            dependency::restore(&mut bytes[map_at..],size,self.data[dependency::NAME].len())?;
        }
        let check = Self::extract_bounded(&bytes, limit)?;
        if check.uncompressed != self.uncompressed || check.version != self.version || check.data != self.data || check.dependency_size != self.dependency_size
            || check.maintenance != self.maintenance
            || check.code_page != self.code_page
        {
            return Err("Logical section verification failed".into());
        }
        Ok((bytes, check))
    }
}

// A model with 8192 three-byte handles needs 32768 bytes for references
// alone. Accept the next size range only, bounding split() to 65535 bytes
// before bit expansion. Each modular-short word contributes 15 bits.
fn record_size(bytes: &[u8]) -> Result<(usize, usize)> {
    let first = u16::from_le_bytes(bytes.get(..2).ok_or("Missing record size")?.try_into()?);
    match first {
        0 => Err("Empty record".into()),
        1..=0x7fff => Ok((2, usize::from(first))),
        _ => {
            let high = u16::from_le_bytes(bytes.get(2..4).ok_or("Short record size")?.try_into()?);
            if high != 1 {
                return Err("Noncanonical or oversized record".into());
            }
            let length = (usize::from(high) << 15) | usize::from(first & 0x7fff);
            Ok((4, length))
        }
    }
}

// Read one AC24-family record including modular size, handle bit count and CRC.
fn record(data: &[u8], offset: i64) -> Result<&[u8]> {
    let bytes = data
        .get(usize::try_from(offset)?..)
        .ok_or("Bad handle offset")?;
    let (prefix, length) = record_size(bytes)?;
    let count = bytes[prefix..]
        .iter()
        .take(5)
        .position(|v| v & 128 == 0)
        .ok_or("Bad bit count")?
        + 1;
    let end = prefix + count + length;
    let full = bytes.get(..end + 2).ok_or("Truncated object")?;
    if crc16(0xc0c1, &full[..end]).to_le_bytes() != full[end..] {
        return Err("Object CRC".into());
    }
    Ok(full)
}

// Absolute DWG handles use a four-bit reference code and a four-bit byte
// count, followed by the unsigned value in big-endian order.
// Sparse drawings can have a long allocation history despite a small record count.
const MAX_HANDLE: u64 = 0xFF_FFFF;
fn handle_bits(code: u8, id: u64) -> Result<Vec<u8>> {
    if id > MAX_HANDLE { return Err("Unsupported handle width".into()); }
    wide_handle_bits(code, id)
}
fn wide_handle_bits(code: u8, id: u64) -> Result<Vec<u8>> {
    if !(1..=u32::MAX as u64).contains(&id) {
        return Err("Unsupported handle width".into());
    }
    let width = u64::from((64 - id.leading_zeros()).div_ceil(8));
    let v = (((code & 0xf0) as u64 + width) << (8 * width)) | id;
    Ok((0..8 * (1 + width))
        .rev()
        .map(|i| ((v >> i) & 1) as u8)
        .collect())
}

// Locate HANDSEED by a same-width probe first. Grow the main stream by
// the encoded width difference across 0xff and 0xffff. Preserve all
// other bits, including the text and reference streams.
fn seed_patch(data: &[u8], version: DxfVersion, maintenance: u8, next: u64) -> Result<Vec<u8>> {
    if next > MAX_HANDLE { return Err("Unsupported handle width".into()); }
    wide_seed_patch(data, version, maintenance, next)
}

fn wide_seed_patch(data: &[u8], version: DxfVersion, maintenance: u8, next: u64) -> Result<Vec<u8>> {
    if !(48..=4096).contains(&data.len()) {
        return Err("Unsupported header size".into());
    }
    let old = read_header(data, version, maintenance)?.handle_seed;
    if next <= old {
        return Err("Invalid next seed".into());
    }
    let pattern = wide_handle_bits(0, old)?;
    let new = wide_handle_bits(0, next)?;
    let bytes = u32::from_le_bytes(data[16..20].try_into()?) as usize;
    // ACadRust appends eight zero bytes after the end sentinel. Preserve
    // that exact suffix outside the counted data and CRC.
    let legacy = matches!(version, DxfVersion::AC1015 | DxfVersion::AC1018);
    let base = if legacy || version == DxfVersion::AC1021 { 20 } else { 24 };
    let end = if bytes + base + 26 == data.len() && data.ends_with(&[0; 8]) {
        data.len() - 26
    } else {
        data.len() - 18
    };
    let count = if legacy { bytes * 8 } else { u32::from_le_bytes(data[base..base+4].try_into()?) as usize };
    if bytes + base != end
        || (base == 24 && data[20..24] != [0; 4])
        || !(32..=bytes * 8).contains(&count)
        || crc16(0xc0c1, &data[16..end]).to_le_bytes() != data[end..end + 2]
    {
        return Err("Unsupported header layout or CRC".into());
    }
    let mut bits: Vec<u8> = data[base..end]
        .iter()
        .flat_map(|b| (0..8).rev().map(move |i| (b >> i) & 1))
        .collect();
    let mut found = None;
    for (pos, window) in bits[..count].windows(pattern.len()).enumerate().skip(32) {
        if window != pattern {
            continue;
        }
        let bit = pos + pattern.len() - 1;
        let mut trial = data.to_vec();
        trial[base + bit / 8] ^= 0x80 >> (bit % 8);
        let crc = crc16(0xc0c1, &trial[16..end]);
        trial[end..end + 2].copy_from_slice(&crc.to_le_bytes());
        if read_header(&trial, version, maintenance).is_ok_and(|h| h.handle_seed == (old ^ 1)) {
            if found.replace(pos).is_some() {
                return Err("Ambiguous seed position".into());
            }
        }
    }
    let pos = found.ok_or("No verified seed position")?;
    let growth = new.len() - pattern.len();
    bits.splice(pos..pos + pattern.len(), new);
    let mut output = data[..base].to_vec();
    output.extend(
        bits.chunks_exact(8)
            .map(|b| b.iter().fold(0u8, |v, &bit| v << 1 | bit)),
    );
    output[16..20].copy_from_slice(&((bytes + growth / 8) as u32).to_le_bytes());
    if !legacy { output[base..base+4].copy_from_slice(&((count + growth) as u32).to_le_bytes()); }
    let crc = crc16(0xc0c1, &output[16..]);
    output.extend(crc.to_le_bytes());
    output.extend(&data[end + 2..]);
    if read_header(&output, version, maintenance)?.handle_seed != next {
        return Err("Invalid updated seed".into());
    }
    Ok(output)
}

fn split(r: &[u8]) -> Result<(Vec<u8>, usize)> {
    // Large models need three seven-bit groups for the handle stream bit count.
    let (prefix, length) = record_size(r)?;
    let encoded = r.get(prefix..r.len().saturating_sub(2)).ok_or("Short record")?;
    let n = encoded.iter().take(3).position(|v| v & 128 == 0)
        .ok_or("Handle size width")? + 1;
    if n > 1 && encoded[n - 1] == 0 {
        return Err("Noncanonical handle size".into());
    }
    let size = encoded[..n].iter().rev().fold(0usize, |v, b| v << 7 | usize::from(b & 127));
    if encoded.len() != n + length {
        return Err("Record length mismatch".into());
    }
    let bits: Vec<_> = encoded[n..]
        .iter()
        .flat_map(|b| (0..8).rev().map(move |i| (b >> i) & 1))
        .collect();
    let start = bits
        .len()
        .checked_sub(size)
        .ok_or("Invalid stream length")?;
    Ok((bits, start))
}
// Compare the two serialized controls, not just their decoded fields.
// AC1024 omits the common binary-data flag before the ownership fields.
fn owner_count_bit(version: DxfVersion, modern_bit: usize) -> usize {
    modern_bit - usize::from(version == DxfVersion::AC1024)
}

fn prove_insert(
    before: &[u8],
    after: &[u8],
    count_at: usize,
    old: &[u64],
    prefix: usize,
    code: u8,
    id: u64,
    position: usize,
) -> Result<()> {
    if position > old.len() {
        return Err("Invalid member index".into());
    }
    let mut new = old.to_vec();
    new.insert(position, id);
    prove_members(before, after, count_at, old, &new, prefix, code)
}

pub(super) const MAX_RECORDS: usize = 4096;

// DWG BITLONG encodes nonzero counts with one byte or a little-endian
// long after the selector. Only model space may use the wider layout.
fn owner_count(count: usize, code: u8) -> Result<Vec<u8>> {
    let limit = if code == 0x31 { MAX_MEMBERS } else { 254 };
    // BITLONG zero uses selector 10 with no payload. Never empty a table control.
    if count == 0 && code == 0x31 {
        return Ok(vec![1, 0]);
    }
    if count == 0 || count > limit {
        return Err("Unsupported owner count".into());
    }
    Ok(count_bits(count as u32))
}

// BITLONG selectors are followed by either a byte or a little-endian long.
// Growing the count shifts the handle stream by whole bytes only.
fn count_bits(count: u32) -> Vec<u8> {
    if count == 0 { return vec![1,0]; }
    let mut bits = vec![0, u8::from(count < 256)];
    let width = if count < 256 { 1 } else { 4 };
    for byte in &count.to_le_bytes()[..width] {
        bits.extend((0..8).rev().map(|i| (byte >> i) & 1));
    }
    bits
}

// Verify both arrays, including their exact order, while keeping every
// non-membership field in the original owner bit stream unchanged.
fn prove_members(
    before: &[u8],
    after: &[u8],
    count_at: usize,
    old: &[u64],
    new: &[u64],
    prefix: usize,
    code: u8,
) -> Result<()> {
    let (mut a, base) = split(before)?;
    let (b, new_base) = split(after)?;
    let start = count_at.checked_sub(2).ok_or("Invalid count offset")?;
    let old_count = owner_count(old.len(), code)?;
    let new_count = owner_count(new.len(), code)?;
    if start + old_count.len() > base
        || start + new_count.len() > new_base
        || base + new_count.len() != new_base + old_count.len()
        || a[start..start + old_count.len()] != old_count
        || b[start..start + new_count.len()] != new_count
    {
        return Err("Unqualified ownership count".into());
    }
    let mut at = base + prefix;
    for &h in old {
        let encoded = handle_bits(code, h)?;
        if a.get(at..at + encoded.len()) != Some(encoded.as_slice()) {
            return Err("Unexpected owner list".into());
        }
        at += encoded.len();
    }
    let mut list = Vec::new();
    for &h in new {
        list.extend(handle_bits(code, h)?);
    }
    let size = list.len();
    a.splice(base + prefix..at, list);
    // Replace the count last so the old list offsets remain valid.
    a.splice(start..start + old_count.len(), new_count);
    // The source and donor may pad the final partial byte with different bits.
    let tail = if code == 0x31 { 32 } else { 0 };
    let padding = match (code, count_at) {
        (0x31, 40) | (0x21, 33) => 6,
        (0x31, 41) | (0x21, 34) => 5,
        _ => return Err("Unknown control layout".into()),
    };
    if new_base + prefix + size + tail + padding != a.len() {
        return Err("Unexpected control trailer".into());
    }
    if a.len() != b.len() || a[..a.len() - padding] != b[..b.len() - padding] {
        return Err("Non-list control fields changed".into());
    }
    Ok(())
}

fn section_pair(input: &[u8], donor: &[u8]) -> Result<(Sections, Sections)> {
    let original = Sections::extract(input)?;
    if original.data.keys().any(|name| {
        !matches!(
            name.as_str(),
            HEADER
                | OBJECTS
                | HANDLES
                | "AcDb:Classes"
                | "AcDb:SummaryInfo"
                | "AcDb:Preview"
                | "AcDb:AppInfo"
                | "AcDb:FileDepList"
                | "AcDb:RevHistory"
                | "AcDb:AuxHeader"
                | "AcDb:ObjFreeSpace"
                | "AcDb:Template"
        )
    }) {
        return Err("Unqualified section".into());
    }
    let generated = Sections::extract(donor)?;
    if original.version != generated.version {
        return Err("Version mismatch between source and donor".into());
    }
    for key in [HEADER, OBJECTS, HANDLES] {
        if !original.data.contains_key(key) || !generated.data.contains_key(key) {
            return Err("Missing core section".into());
        }
    }
    Ok((original, generated))
}

// Only accept this ordering if the raw layer control independently proves it.
fn layer_handles(doc: &acadrust::CadDocument) -> Vec<u64> {
    let mut ids: Vec<_> = doc.layers.iter().map(|l| l.handle.value()).collect();
    ids.sort_unstable();
    ids
}

struct Allocation {
    next: u64,
    layer_id: u64,
    retained: usize,
    removed: Vec<u64>,
}

fn allocate_members(first:u64, members:&[u64], new:&[u64], existing:Option<u64>,
                    blocks:Option<&markup::BlockDelta>) -> Result<Allocation> {
    let wanted: std::collections::HashSet<_> = new.iter().copied().collect();
    let (retained, mut removed): (Vec<_>, Vec<_>) =
        members.iter().copied().partition(|id| wanted.contains(id));
    if wanted.len() != new.len() || !new.starts_with(&retained) || first > MAX_HANDLE {
        return Err("Unexpected member order".into());
    }
    let count = new.len() - retained.len();
    let new_layer = usize::from(existing.is_none());
    let (added, layer_id) = if let Some(delta) = blocks {
        // Grouped commands allocate the new layer before their records.
        let records = delta.validate(
            first + new_layer as u64,
            &new[retained.len()..],
            &mut removed,
        )?;
        (records + new_layer, first)
    } else {
        let end = first + count as u64;
        if new[retained.len()..].iter().copied().ne(first..end) {
            return Err("Unexpected new member IDs".into());
        }
        (count + new_layer, end)
    };
    let next = first + added as u64;
    if first == 0 || next > MAX_HANDLE || (existing.is_none() && count == 0) {
        return Err("Invalid member allocation".into());
    }
    Ok(Allocation {next, layer_id, retained:retained.len(), removed})
}

fn rewrite_members(
    input: &[u8],
    donor: &[u8],
    model: u64,
    control: u64,
    members: &[u64],
    new: &[u64],
    layers: &[u64],
    existing: Option<u64>,
    blocks: Option<&markup::BlockDelta>,
) -> Result<Vec<u8>> {
    let (mut original, generated) = section_pair(input, donor)?;
    if matches!(original.version, DxfVersion::AC1015 | DxfVersion::AC1018 | DxfVersion::AC1021) {
        return legacy::rewrite(original, generated, model, control, members, new, layers, existing, blocks);
    }
    let mut map = read_handles(&original.data[HANDLES])?;
    let other = read_handles(&generated.data[HANDLES])?;
    let canonical = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if canonical != original.data[HANDLES] {
        return Err("Source handle map is not canonical".into());
    }
    let first = read_header(&original.data[HEADER], original.version, original.maintenance)?.handle_seed;
    // Only direct geometry can exceed the ordinary budget. Source and
    // candidate both pass the dense validator before publication.
    let record_limit = if blocks.is_some() { MAX_RECORDS } else { MAX_DIRECT_RECORDS };
    if map.len() > record_limit || other.len() > record_limit || new.len() > MAX_MEMBERS {
        return Err("Record budget exceeded".into());
    }
    let Allocation { next, layer_id, removed, .. } =
        allocate_members(first, members, new, existing, blocks)?;
    let added = (next - first) as usize;
    if next > MAX_HANDLE
        || map
            .keys()
            .any(|&h| h >= first || other.contains_key(&h) == removed.contains(&h))
        || !map.contains_key(&model)
        || !map.contains_key(&control)
        || other.len() + removed.len() != map.len() + added
        || !(first..next).all(|h| other.contains_key(&h))
    {
        return Err("Unexpected handle allocation".into());
    }
    let source = &original.data[OBJECTS];
    if first == 0 || !members.iter().all(|id| map.contains_key(id)) {
        return Err("Unknown references".into());
    }
    let block_control = if let Some(delta) = blocks {
        let id = delta.control;
        delta.prove(
            original.version,
            record(source, *map.get(&id).ok_or("Missing block control")?)?,
            record(
                &generated.data[OBJECTS],
                *other.get(&id).ok_or("Missing new block control")?,
            )?,
        )?;
        Some(id)
    } else {
        None
    };
    let replaced = blocks.and_then(|delta| delta.replaced());
    if replaced.is_some_and(|id| !members.contains(&id) || !new.contains(&id)) {
        return Err("Replacement is not a retained model member".into());
    }
    for (&h, &offset) in &map {
        let raw = record(source, offset)?;
        if h != model && Some(h) != block_control && !removed.contains(&h) && !removed.is_empty() {
            // A retained dimension or INSERT points to its new block after an edit.
            let retained = if Some(h) == replaced {
                record(&generated.data[OBJECTS], other[&h])?
            } else {
                raw
            };
            changes::check_removed_links(retained, h, &removed)?;
        }
    }
    for h in removed {
        map.remove(&h);
    }
    // Only the proven control layout is accepted. The model and layer counts
    // start at bits 41 and 34 from R2013, one bit earlier on R2010. Their handle streams have 40 and 8 prefix bits
    // respectively. Reject any other layout instead of guessing the offsets.
    prove_members(
        record(source, map[&model])?,
        record(&generated.data[OBJECTS], other[&model])?,
        owner_count_bit(original.version, 41),
        members,
        new,
        40,
        0x31,
    )?;
    let mut replacements = vec![model];
    replacements.extend(block_control);
    replacements.extend(replaced);
    if let Some(delta) = blocks {
        for &marker in &delta.renumber {
            if !map.contains_key(&marker) || !other.contains_key(&marker) {
                return Err("Missing anonymous marker".into());
            }
            replacements.push(marker);
        }
    }
    replacements.extend(first..next);
    if let Some(layer) = existing {
        // A repeat append never redirects the layer, layer control or previous lines.
        if !layers.contains(&layer)
            || !map.contains_key(&layer)
            || record(source, map[&control])? != record(&generated.data[OBJECTS], other[&control])?
        {
            return Err("Unexpected existing layer control".into());
        }
    } else {
        replacements.push(control);
        prove_insert(
            record(source, map[&control])?,
            record(&generated.data[OBJECTS], other[&control])?,
            owner_count_bit(original.version, 34),
            layers,
            8,
            0x21,
            layer_id,
            layers.len(),
        )?;
    }
    let objects = original.data.get_mut(OBJECTS).ok_or("Missing objects")?;
    for id in replacements {
        let bytes = record(&generated.data[OBJECTS], other[&id])?;
        map.insert(id, objects.len() as i64);
        objects.extend_from_slice(bytes);
    }
    let handles = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if read_handles(&handles)? != map {
        return Err("Bad handle map".into());
    }
    original.data.insert(HANDLES.into(), handles);
    if added > 0 {
        let header = seed_patch(&original.data[HEADER], original.version, original.maintenance, next)?;
        original.data.insert(HEADER.into(), header);
    }
    original.repack()
}

#[path = "foreign_route.rs"]
mod route;
pub(crate) use route::Markup;
#[path = "foreign_cloud.rs"]
mod markup;
pub use markup::clouds;
#[path = "foreign_dim.rs"]
mod dims;
pub use dims::{dimensions, tables};
#[path = "foreign_change.rs"]
mod changes;
#[path = "foreign_box.rs"]
mod notes;
#[path = "foreign_pen.rs"]
mod strokes;
#[path = "foreign_path.rs"]
mod path;
pub use path::paths;
pub(crate) use path::{authored as authored_path, try_visible_paths, visible_path};
#[cfg(test)]
pub(crate) use changes::try_line_change;
pub(crate) use changes::try_visible_line_change;
pub(crate) use path::{eligible as editable_path, plain_geometry};
pub use changes::change;
pub use notes::boxes;
pub use strokes::pens;

pub(super) const NAME: &str = "OpenCadCloud-Drawing";

// Replacing or deleting a draft must not orphan an opaque object reference.
// The only recognized XRecords contain validated inverse clip coordinates.
fn known_dependencies(doc: &acadrust::CadDocument) -> Result<bool> {
    use acadrust::objects::ObjectType;
    // ACadRust stores a single scalar version on R2007 multileader styles.
    // It contains no references. Reject any other payload, including raw EED.
    for (id, data) in &doc.object_xdata {
        if doc.version != DxfVersion::AC1021
            || !matches!(doc.objects.get(id), Some(ObjectType::MultiLeaderStyle(_)))
            || !data.raw_dwg_eed.is_empty()
            || !matches!(data.records(), [r] if r.application_name == "ACAD_MLEADERVER"
                && matches!(r.values.as_slice(), [acadrust::xdata::XDataValue::Integer16(2)]))
        {
            return Ok(false);
        }
    }
    let mut inverse = None;
    for (id, object) in &doc.objects {
        match object {
            ObjectType::Unknown { .. } => return Ok(false),
            ObjectType::XRecord(_) => {
                let ids = match &inverse {
                    Some(ids) => ids,
                    None => inverse.insert(crate::filter::inverse_records(doc)?),
                };
                if !ids.contains(id) {
                    return Ok(false);
                }
            }
            _ => {}
        }
    }
    Ok(true)
}

// The scene reader checks reachability, recursion, placement and ownership.
// ACadSharp lists model references but may omit nested ones. Require every
// model reference and validate all listed backlinks, including nested ones.
fn check_source_blocks(
    doc: &acadrust::CadDocument,
    pictures: &std::collections::HashSet<acadrust::types::Handle>,
) -> crate::Result<()> {
    let model = doc.block_records.get("*Model_Space").ok_or("Missing model")?;
    // The scene validator already checked the planar linear/aligned picture.
    // Keep its single model owner distinct from every editable annotation.
    let mut source_dimensions = std::collections::HashSet::new();
    for item in doc.model_space_entities() {
        let EntityType::Dimension(dim) = item else { continue };
        let base = dim.base();
        if base.common.layer == crate::dim_note::LAYER {
            continue;
        }
        let block = doc.block_records.get(&base.block_name).ok_or("Missing dimension picture")?;
        if base.common.owner_handle != model.handle
            || block.name != base.block_name
            || !block.flags.anonymous
            || !block.insert_handles.is_empty()
            || pictures.contains(&block.handle)
            || !source_dimensions.insert(block.handle)
        {
            return Err("Ambiguous source dimension picture".into());
        }
    }
    let mut inserts = BTreeMap::new();
    for e in doc.entities() {
        if let EntityType::Insert(i) = e {
            let block = doc.block_records.get(&i.block_name).ok_or("Missing source definition")?;
            if pictures.contains(&block.handle) {
                // Dedicated validators require the exact single model reference.
                if i.common.owner_handle != model.handle ||
                    !matches!(i.common.layer.as_str(), crate::cloud_note::LAYER | crate::table_note::LAYER)
                {
                    return Err("Unexpected reference to annotation definition".into());
                }
                continue;
            }
            if block.name != i.block_name || block.name.starts_with('*') {
                return Err("Invalid source INSERT target".into());
            }
            inserts.insert(i.common.handle.value(), (block.handle, i.common.owner_handle));
        }
    }
    let paper = doc.block_records.get("*Paper_Space").ok_or("Missing layout")?;
    for b in doc.block_records.iter() {
        if b.handle == model.handle || b.handle == paper.handle || pictures.contains(&b.handle) {
            continue;
        }
        if b.block_entity_handle.is_null()
            || b.block_end_handle.is_null() || b.name.starts_with("CGMARKUP_")
            || b.name.starts_with("OCC_XY_") || b.name.starts_with("OCC_XYZ_")
        {
            return Err("Unqualified source definition".into());
        }
        for id in &b.insert_handles {
            if inserts.remove(&id.value()).map(|(target, _)| target) != Some(b.handle) {
                return Err("Invalid INSERT reverse reference".into());
            }
        }
        for &id in &b.entity_handles {
            let member = doc.get_entity(id).ok_or("Missing block member")?;
            if crate::import_style::annotation_layer(&member.common().layer) {
                return Err("Editable layer inside source block".into());
            }
        }
    }
    if inserts.values().any(|&(_, owner)| owner == model.handle) {
        return Err("Unresolved source INSERT".into());
    }
    Ok(())
}

pub(super) fn check_model(doc: &acadrust::CadDocument) -> crate::Result<()> {
    let existing = doc.layers.get(NAME).map(|l| l.handle.value());
    let boxes = doc.layers.get(crate::box_note::LAYER);
    let markup = doc.layers.get(crate::cloud_note::LAYER);
    let groups = if markup.is_some() {
        crate::cloud_packet::groups(doc, true)?
    } else {
        Default::default()
    };
    let dimensions = crate::dim_packet::groups(doc, true)?;
    let dim_layer = doc.layers.get(crate::dim_note::LAYER);
    let table_layer = doc.layers.get(crate::table_note::LAYER);
    let schedules = crate::table_packet::groups(doc, true)?;
    let pictures: std::collections::HashSet<_> = groups.values().map(|g| g.block)
        .chain(dimensions.values().map(|g| g.block))
        .chain(schedules.values().map(|g| g.block))
        .collect();
    if pictures.len() != groups.len() + dimensions.len() + schedules.len() {
        return Err("Shared annotation definition".into());
    }
    let source_blocks = doc.block_records.len() > 2 + pictures.len();
    if source_blocks {
        check_source_blocks(doc, &pictures)?;
    }
    // The external scene validator checks every ordinary layer and entity.
    // Source LINE edits independently check layer visibility, lock and ownership.
    if crate::import_style::annotation_layer(&doc.header.current_layer_name)
        || table_layer.is_some_and(|l| l.name != crate::table_note::LAYER)
        || dim_layer.is_some_and(|l| l.name != crate::dim_note::LAYER)
        || markup.is_some_and(|l| l.name != crate::cloud_note::LAYER)
        || boxes.is_some_and(|l| l.name != crate::box_note::LAYER)
        || doc.layers.get(NAME).is_some_and(|l| l.name != NAME)
        || (!source_blocks && doc.block_records.len() != 2 + groups.len() + dimensions.len() + schedules.len())
        || doc.model_space_entities().any(|e| {
            if e.common().layer == crate::table_note::LAYER {
                return table_layer.is_none() || !schedules.contains_key(&e.common().handle);
            }
            if e.common().layer == crate::dim_note::LAYER {
                return dim_layer.is_none() || !dimensions.contains_key(&e.common().handle);
            }
            if e.common().layer == crate::cloud_note::LAYER {
                return markup.is_none() || !groups.contains_key(&e.common().handle);
            }
            if e.common().layer == crate::box_note::LAYER {
                return boxes.is_none()
                    || !matches!(e, EntityType::MText(_) | EntityType::LwPolyline(_));
            }
            if matches!(e, EntityType::Dimension(_)) {
                return !source_blocks || crate::import_style::annotation_layer(&e.common().layer);
            }
            if matches!(e, EntityType::Insert(_)) {
                return !source_blocks || crate::import_style::annotation_layer(&e.common().layer);
            }
            if matches!(e, EntityType::Text(_) | EntityType::MText(_) | EntityType::Hatch(_) | EntityType::Solid(_) | EntityType::Face3D(_) | EntityType::Spline(_)
                | EntityType::Polyline2D(_) | EntityType::Polyline3D(_)
                | EntityType::PolyfaceMesh(_) | EntityType::PolygonMesh(_)) {
                // The scene reader validates label styles and independent hatch
                // boundaries. Keep those records intact and outside note groups.
                return crate::import_style::annotation_layer(&e.common().layer);
            }
            if matches!(e, EntityType::Ray(_)) {
                return e.common().graphic_data.is_none() || crate::import_style::annotation_layer(&e.common().layer);
            }
            if let EntityType::LwPolyline(path) = e {
                // Drawing-layer paths are either explicitly marked ink or plain drafts.
                return path.common.layer == NAME && !crate::pen::valid(doc, path)
                    && path::eligible(doc, path.common.handle).is_err();
            }
            !matches!(
                e,
                EntityType::Line(_)
                    | EntityType::Circle(_)
                    | EntityType::Ellipse(_)
                    | EntityType::Arc(_)
                    | EntityType::Point(_)
            )
        })
    {
        return Err("Unqualified foreign model".into());
    }
    if boxes.is_some() || markup.is_some() || dim_layer.is_some() || table_layer.is_some() {
        crate::box_packet::pairs(doc)?;
        notes::standard_style(doc)?;
    }
    if existing.is_some() {
        for entity in doc
            .model_space_entities()
            .filter(|e| e.common().layer == NAME)
        {
            match entity {
                EntityType::Line(_) => {
                    crate::line_change::check_member(doc, NAME, entity.common().handle)?
                }
                EntityType::LwPolyline(_) => (), // Validated above.
                _ => return Err("Unexpected geometry on the drawing layer".into()),
            }
        }
    }
    Ok(())
}

pub fn line(bytes: &[u8], xy: [f64; 4], color: i32) -> Result<Vec<u8>> {
    try_line(bytes, xy, color)?.ok_or_else(|| "Unsupported drawing".into())
}

pub(crate) fn try_line(bytes: &[u8], xy: [f64; 4], color: i32) -> Result<Option<Vec<u8>>> {
    let [x, y, u, v] = xy;
    if !(matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        && xy.iter().all(|n| n.abs() <= 1e8)
        && (x - u).hypot(y - v) >= 1e-8)
    {
        return Ok(None);
    }
    let Ok((doc, records)) = super::external::line_input(bytes) else { return Ok(None) };
    if !can_append_draft(&doc, records) {
        return Ok(None);
    }
    let guarded = bytes.len() > super::external::SURVEY_THRESHOLD || super::external::has_preview(&doc);
    match append_draft(bytes, doc, Draft::Line(xy, color)) {
        Ok(output) => Ok(Some(output)),
        Err(e) if guarded => Err(e),
        Err(_) => Ok(None),
    }
}

enum Draft {
    Line([f64; 4], i32),
    Path(path::PathEdit),
}

// Both tools add exactly one model member and, if needed, one drawing layer.
fn can_append_draft(doc: &acadrust::CadDocument, records: usize) -> bool {
    let layer = usize::from(doc.layers.get(NAME).is_none());
    let limit = if doc.block_records.len() == 2 { MAX_DIRECT_RECORDS } else { MAX_RECORDS };
    doc.entity_count() < MAX_MEMBERS && doc.layers.len() + layer <= 64 && records + 1 + layer <= limit
}

fn append_draft(bytes: &[u8], mut doc: acadrust::CadDocument, draft: Draft) -> Result<Vec<u8>> {
    let existing = doc.layers.get(NAME).map(|l| l.handle.value());
    let current = doc.header.current_layer_handle;
    let layers = layer_handles(&doc);
    let control = doc.header.layer_control_handle.value();
    let space = doc
        .block_records
        .get("*Model_Space")
        .ok_or("Missing model space")?;
    let model = space.handle.value();
    let members: Vec<_> = space.entity_handles.iter().map(|h| h.value()).collect();
    let first = doc.header.handle_seed;
    if existing.is_none() {
        super::ensure_draft_layer(&mut doc, NAME)?;
    }
    let (mut entity, color) = match &draft {
        Draft::Line([x, y, u, v], color) =>
            (EntityType::Line(Line::from_coords(*x, *y, 0., *u, *v, 0.)), *color),
        Draft::Path(edit) => (edit.entity(), edit.color),
    };
    let common = entity.common_mut();
    common.color = Color::from_index(color as i16);
    common.layer = NAME.into();
    common.line_weight = LineWeight::W0_25;
    doc.add_entity(entity)?;
    if !DwgWriter::write_diagnostics(&doc).is_empty() {
        return Err("Unsafe writer diagnostics".into());
    }
    let donor = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let mut new = members.clone();
    new.push(first);
    let candidate = rewrite_members(
        bytes, &donor, model, control, &members, &new, &layers, existing, None,
    )?;
    let (doc, _) = super::external::line_input(&candidate)?;
    let ids: Vec<_> = doc
        .model_space_entities()
        .map(|e| e.common().handle.value())
        .collect();
    let layer = doc.layers.get(NAME).ok_or("Missing drawing layer")?;
    let entity = doc.model_space_entities().last().ok_or("Missing inserted draft")?;
    let item = entity.common();
    match (&draft, entity) {
        (Draft::Line(xy, _), EntityType::Line(l))
            if [l.start.x, l.start.y, l.end.x, l.end.y] == *xy
                && l.start.z == 0. && l.end.z == 0. => (),
        (Draft::Path(edit), EntityType::LwPolyline(_))
            if !edit.check(&doc, item.handle, true)? => (),
        _ => return Err("Unexpected draft geometry".into()),
    }
    if doc.header.current_layer_handle != current
        || ids.len() != members.len() + 1
        || !ids.starts_with(&members)
        || ids.last() != Some(&first)
        || doc.header.handle_seed != first + 1 + u64::from(existing.is_none())
        || layer.handle.value() != existing.unwrap_or(first + 1)
        || doc.layers.len() != layers.len() + usize::from(existing.is_none())
        || item.owner_handle.value() != model
        || item.layer != NAME
        || item.layer_handle != Some(layer.handle)
        || item.line_weight != LineWeight::W0_25
        || item.color != Color::from_index(color as i16)
    {
        return Err("Unexpected draft readback".into());
    }
    Ok(candidate)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    #[ignore = "check.ps1 supplies independent layered drawings"]
    fn source_line_edits() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for name in ["AC1032-layers", "AC1032-rgb"] {
            let input = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            assert!(change(&input, 0x4f, None).is_err());
            if name == "AC1032-layers" {
                assert_eq!(crate::catalog::external_lines(&input).unwrap(), b"[]");
            } else {
                assert!(crate::catalog::external_lines(&input).is_err());
            }
        }
        for name in ["AC1032-colors", "AC1032-weights", "AC1027-colors", "AC1024-weights"] {
            let input = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            let catalog = crate::catalog::external_lines(&input).unwrap();
            let rows: Vec<serde_json::Value> = serde_json::from_slice(&catalog).unwrap();
            assert_eq!(rows.len(), 1);
            assert_eq!(rows[0]["handle"], "4F");
            assert_eq!(rows[0]["color"], 2);
            let edited = change(&input, 0x4f, Some(([0., 0., 200., 0.], 4)))
                .unwrap_or_else(|e| panic!("{name}: {e}"));
            let xy = [0., 0., 200., 0.];
            assert!(try_line_change(&input, 0x4f, xy, 2, true).is_err());
            assert!(try_line_change(&edited, 0x4f, xy, 2, true).is_err());
            assert!(try_line_change(b"AC1018", 0x4f, xy, 4, true).unwrap().is_none());
            let deleted = try_line_change(&edited, 0x4f, xy, 4, true).unwrap().unwrap();
            for (stage, bytes) in [("edited", edited), ("deleted", deleted)] {
                use std::io::Write;
                std::fs::File::create_new(root.join(format!("{name}-source-{stage}.dwg")))
                    .unwrap().write_all(&bytes).unwrap();
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies independent layered drawings"]
    fn source_layer_cycle() {
        check_line_cycles(&["AC1032-layers", "AC1027-layers", "AC1024-layers",
                            "AC1032-colors", "AC1032-rgb", "AC1032-weights"], (4, 7), [0., 200., 120.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies an ACadSharp drawing with a saved working view"]
    fn expanded_working_view() {
        use std::io::Write;
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let input = std::fs::read(root.join("AC1032-poly.dwg")).unwrap();
        let added = line(&input, [0., 0., 200., 120.], 7).unwrap();
        let packet = crate::external::encode(&added).unwrap();
        let offset = packet.windows(4).position(|s| s == b"VPT1").unwrap() + 4;
        let view = &packet[offset..offset + 24];
        assert_eq!(view[..16], [0; 16]);
        assert_eq!(view[16..], 5f64.to_le_bytes());
        assert_eq!(packet[offset + 24..offset + 28], 7u32.to_le_bytes());
        std::fs::File::create_new(root.join("expanded.dwg")).unwrap()
            .write_all(&added).unwrap();
    }

    #[test]
    #[ignore = "check.ps1 supplies independent polyline drawings"]
    fn source_polyline_cycle() {
        check_line_cycles(&["AC1032-poly", "AC1027-poly", "AC1024-poly"], (2, 6), [10., 110., 60.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies independent text drawings"]
    fn source_label_cycle() {
        check_line_cycles(
            &["AC1032-rich", "AC1027-rich", "AC1024-rich", "AC1032-labels",
              "AC1032-western", "AC1032-dense"],
            (2, 6),
            [10., 110., 60.],
        );
    }

    #[test]
    #[ignore = "check.ps1 supplies a small model with sparse allocation history"]
    fn sparse_handle_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let source = std::fs::read(root.join("block-path.dwg")).unwrap();
        let mut sections = Sections::extract(&source).unwrap();
        let header = seed_patch(&sections.data[HEADER], sections.version, sections.maintenance, 0xffff).unwrap();
        sections.data.insert(HEADER.into(), header);
        let bytes = sections.repack().unwrap();
        let mut file = std::fs::File::create_new(root.join("sparse.dwg")).unwrap();
        std::io::Write::write_all(&mut file, &bytes).unwrap();
        drop(file);
        check_line_cycles(&["sparse"], (3, 9), [10., 30., 20.]);
        let removed = std::fs::read(root.join("sparse-line-removed.dwg")).unwrap();
        let id = crate::external::drawing_document(&removed).unwrap().header.handle_seed;
        assert!(id > 0xffff);
        let added = line(&removed, [10., 20., 30., 20.], 7).unwrap();
        let edited = change(&added, id, Some(([10., 0., 30., 20.], 3))).unwrap();
        change(&edited, id, None).unwrap();
    }

    #[test]
    fn modular_record_boundaries() {
        for length in [32767usize, 32768, 65535] {
            let mut bytes = (length as u16).to_le_bytes().to_vec();
            if length >= 32768 {
                bytes.extend_from_slice(&1u16.to_le_bytes());
            }
            bytes.push(8); // One byte of handles.
            bytes.resize(bytes.len() + length, 0);
            let crc = crc16(0xc0c1, &bytes);
            bytes.extend_from_slice(&crc.to_le_bytes());
            let raw = record(&bytes, 0).unwrap();
            let (bits, start) = split(raw).unwrap();
            assert_eq!((bits.len(), start), (length * 8, length * 8 - 8));
            assert!(record(&bytes[..bytes.len() - 1], 0).is_err());
            bytes[8] ^= 1;
            assert!(record(&bytes, 0).is_err());
        }
        for bad in [&[0, 0][..], &[0, 128, 1], &[0, 128, 0, 0], &[0, 128, 2, 0], &[0, 128, 1, 128]] {
            assert!(record_size(bad).is_err());
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies a model with a two-word record length"]
    fn long_owner_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let bytes = std::fs::read(root.join("long-owner.dwg")).unwrap();
        let doc = crate::external::drawing_document(&bytes).unwrap();
        let model = doc.block_records.get("*Model_Space").unwrap();
        assert_eq!(model.entity_handles.len(), 8190);
        assert!(model.entity_handles.iter().all(|id| id.value() >= 0x10000));
        let source = Sections::extract(&bytes).unwrap();
        let offsets = read_handles(&source.data[HANDLES]).unwrap();
        let pos = offsets[&model.handle.value()] as usize;
        let data = &source.data[OBJECTS];
        assert_ne!(data[pos + 1] & 0x80, 0);
        assert!(record(data, pos as i64).unwrap().len() > 32768);
        check_line_cycles(&["long-owner"], (1, 8190), [0., 272., 268.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies a large survey with bounded record count"]
    fn survey_geometry_cycle() {
        check_line_cycles(&["survey-view"], (1, 1600), [0., 160., 160.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies a large survey with bounded record count"]
    fn dense_direct_cycle() {
        check_line_cycles(&["large-paths"], (1, 4225), [0., 260., 260.]);
        check_line_cycles(&["dense"], (1, 8100), [0., 269., 268.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies the dense geometry budget fixture"]
    fn dense_stroke_budget() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let source = std::fs::read(root.join("dense-budget.dwg")).unwrap();
        // The source consumes 65,280 of 65,536 segments. Every pen edge
        // reserves four more, even when the incoming weight is fixed.
        let draw = |count| {
            let points = (0..count).map(|x| format!(" {x} 0")).collect::<String>();
            pens(&source, format!("1 0 1 0 1 {count}{points}\nPEN 30").as_bytes())
        };
        let fits = draw(65).unwrap();
        assert!(crate::external::encode(&fits).is_ok());
        assert!(draw(66).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies a dense survey"]
    fn dense_direct_ink() {
        survey_ink("large-paths");
    }

    #[test]
    #[ignore = "check.ps1 supplies a large survey with bounded record count"]
    fn large_survey_ink() {
        survey_ink("large-edit");
    }

    #[test]
    #[ignore = "check.ps1 supplies a survey above the original edit limit"]
    fn larger_survey_ink() {
        survey_ink("survey-view");
    }

    fn survey_ink(name: &str) {
        use std::io::Write;
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let source = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
        let marked = pens(&source, b"1 0 1 0 1 2 10 20 30 40\nPEN 30").unwrap();
        let catalog = crate::catalog::external_pens(&marked).unwrap();
        let strokes: Vec<serde_json::Value> = serde_json::from_slice(&catalog).unwrap();
        assert_eq!(strokes.len(), 1);
        if name == "survey-view" {
            let id = strokes[0]["handle"].as_u64().unwrap();
            let erase = format!("1 {id} 1 0 1 2 10 20 30 40\nERASE_PEN");
            let erased = pens(&marked, erase.as_bytes()).unwrap();
            assert_eq!(crate::catalog::external_pens(&erased).unwrap(), b"[]");
            std::fs::File::create_new(root.join(format!("{name}-pen-erased.dwg")))
                .unwrap().write_all(&erased).unwrap();
        }
        std::fs::File::create_new(root.join(format!("{name}-pen.dwg")))
            .unwrap().write_all(&marked).unwrap();
    }

    #[test]
    #[ignore = "check.ps1 supplies a large survey with bounded record count"]
    fn large_survey_edit() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let source = std::fs::read(root.join("large-edit.dwg")).unwrap();
        assert!(source.len() > 512 * 1024);
        check_line_cycles(&["large-edit"], (1, 576), [0., 96., 96.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies mirrored and slanted text"]
    fn source_mirrored_label_cycle() {
        check_line_cycles(&["block-mirrored"], (3, 10), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies two-point fitted text"]
    fn source_fitted_label_cycle() {
        check_line_cycles(&["block-fitted"], (3, 10), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies justified model and block text"]
    fn source_justified_label_cycle() {
        check_line_cycles(&["block-aligned"], (3, 10), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies nested text and mtext"]
    fn source_block_label_cycle() {
        check_line_cycles(&["block-labels"], (3, 9), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies attributed door arrays"]
    fn source_door_array_cycle() {
        check_line_cycles(&["door-array"], (2, 2), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies rotated door labels"]
    fn source_door_tag_cycle() {
        check_line_cycles(&["door-tags"], (2, 2), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies a linked circle and mixed curved boundaries"]
    fn source_curved_hatch_cycle() {
        check_line_cycles(&["curved-hatch"], (2, 7), [10., 110., 70.]);
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let input = std::fs::read(root.join("curved-hatch.dwg")).unwrap();
        let mut doc = crate::external::line_document(&input).unwrap();
        let ids = crate::hatch::linked_boundaries(&doc).unwrap();
        assert_eq!(ids.len(), 2);
        let id = ids.into_iter().find(|&h| matches!(doc.get_entity(h), Some(EntityType::Ellipse(_)))).unwrap();
        let Some(EntityType::Ellipse(edge)) = doc.get_entity_mut(id) else { unreachable!() };
        edge.minor_axis_ratio *= 0.75;
        assert!(crate::hatch::linked_boundaries(&doc).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies an independent sheet frame"]
    fn paper_frame_cycle() -> Result<()> {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        check_paper_edits(&root, "paper-frame")
    }

    #[test]
    #[ignore = "check.ps1 supplies an independent multi-viewport layout"]
    fn paper_layout_cycle() -> Result<()> {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        check_paper_edits(&root, "paper-layout")
    }

    #[test]
    #[ignore = "check.ps1 supplies a repeated paper title block"]
    fn paper_title_cycle() -> Result<()> {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        check_paper_edits(&root, "paper-title")
    }

    #[test]
    #[ignore = "check.ps1 supplies a paper block with per-placement fields"]
    fn paper_fields_cycle() -> Result<()> {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        check_paper_edits(&root, "paper-fields")
    }

    #[test]
    #[ignore = "check.ps1 supplies independent 2010 and 2013 layouts"]
    fn older_paper_layout_cycle() -> Result<()> {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
        for version in ["AC1024", "AC1027"] {
            check_paper_edits(&root, &format!("{version}-paper-layout"))?;
        }
        Ok(())
    }

    fn check_paper_edits(root: &std::path::Path, stem: &str) -> Result<()> {
        let input = std::fs::read(root.join(format!("{stem}.dwg")))?;
        let doc = crate::external::line_document(&input)?;
        let paper = doc.block_records.get("*Paper_Space").unwrap();
        let ids = &paper.entity_handles;
        let mut protected = ids.clone();
        protected.extend([paper.handle, paper.block_entity_handle, paper.block_end_handle]);
        if matches!(stem, "paper-title" | "paper-fields") {
            let title = doc.block_records.get("SheetTitle").unwrap();
            assert_eq!(ids.iter().filter(|&&id| matches!(doc.get_entity(id),
                Some(EntityType::Insert(i)) if i.block_name == title.name)).count(), 2);
            assert_eq!(title.entity_handles.len(), if stem == "paper-fields" { 6 } else { 4 });
            if stem == "paper-fields" {
                for &id in ids {
                    let Some(EntityType::Insert(i)) = doc.get_entity(id) else { continue };
                    assert_eq!(i.attributes.len(), 2);
                    protected.push(i.seqend_handle.unwrap());
                    protected.extend(i.attributes.iter().map(|a| a.common.handle));
                }
            }
            protected.extend([title.handle, title.block_entity_handle, title.block_end_handle]);
            protected.extend(title.entity_handles.iter().copied());
            assert!(change(&input, title.entity_handles[1].value(), None).is_err());
        }
        let line_id = ids.iter().find(|&&h| matches!(doc.get_entity(h), Some(EntityType::Line(_)))).unwrap();
        assert!(ids.iter().any(|&h| matches!(doc.get_entity(h), Some(EntityType::Text(_)))));
        let xy = [20., 30., 150., 80.];
        assert!(change(&input, line_id.value(), Some((xy, 4))).is_err());
        assert!(change(&input, line_id.value(), None).is_err());
        if stem.ends_with("paper-layout") {
            let paper_items = || ids.iter().map(|&id| doc.get_entity(id).unwrap());
            assert_eq!(paper_items().filter(|e| matches!(e, EntityType::Viewport(_))).count(), 2);
            assert!(paper_items().any(|e| matches!(e, EntityType::MText(_))));
            let path = ids.iter().find(|&&id| matches!(doc.get_entity(id), Some(EntityType::LwPolyline(_)))).unwrap();
            assert!(editable_path(&doc, *path).is_err());
            assert_eq!(crate::catalog::external_boxes(&input)?, b"[]");
        }
        let model = notes::members(&doc);
        assert_eq!(model.len(), 1);
        let edited = change(&input, model[0], Some((xy, 4)))?;
        let empty = change(&edited, model[0], None)?;
        let drawn = line(&empty, xy, 7)?;
        let original = Sections::extract(&input)?;
        let old = read_handles(&original.data[HANDLES])?;
        for (stage, bytes, count) in [("edited", edited, 1), ("empty", empty, 0), ("redrawn", drawn, 1)] {
            let next = crate::external::line_document(&bytes)?;
            let sheet = next.block_records.get("*Paper_Space").unwrap();
            assert_eq!(sheet.handle, paper.handle);
            assert_eq!(sheet.entity_handles, *ids);
            let catalog = crate::catalog::external_lines(&bytes)?;
            assert_eq!(serde_json::from_slice::<Vec<serde_json::Value>>(&catalog)?.len(), count);
            let saved = Sections::extract(&bytes)?;
            let offsets = read_handles(&saved.data[HANDLES])?;
            for h in &protected {
                let id = h.value();
                assert_eq!(old[&id], offsets[&id]);
                assert_eq!(record(&original.data[OBJECTS], old[&id])?, record(&saved.data[OBJECTS], offsets[&id])?);
            }
            std::fs::write(root.join(format!("{stem}-{stage}.dwg")), bytes)?;
        }
        Ok(())
    }

    #[test]
    #[ignore = "check.ps1 supplies a single independent line"]
    fn empty_external_model_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        check_last_line(&root, "last-line");
    }

    #[test]
    #[ignore = "check.ps1 supplies earlier single-line DWGs"]
    fn legacy_empty_model_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for version in ["AC1024", "AC1027"] {
            check_last_line(&root, &format!("{version}-last-line"));
        }
    }

    fn check_last_line(root: &std::path::Path, stem: &str) {
        let input = std::fs::read(root.join(format!("{stem}.dwg"))).unwrap();
        let doc = crate::external::line_document(&input).unwrap();
        let id = notes::members(&doc)[0];
        let xy = [10., 20., 100., 20.];
        let empty = try_line_change(&input, id, xy, 3, true).unwrap().unwrap();
        let packet = crate::external::encode(&empty).unwrap();
        assert!(packet.starts_with(b"OCS1") && packet.ends_with(b"EMP1\0\0\0\0"));
        let blank = crate::external::line_document(&empty).unwrap();
        assert!(notes::members(&blank).is_empty());
        assert_eq!(layer_handles(&blank), layer_handles(&doc));
        assert_eq!(blank.header.handle_seed, doc.header.handle_seed);
        let drawn = line(&empty, xy, 7).unwrap();
        let next = crate::external::line_document(&drawn).unwrap();
        assert_eq!(notes::members(&next), vec![doc.header.handle_seed]);
        let ink = pens(&empty, b"1 0 1 0 1 2 10 20 100 20\nPEN 30").unwrap();
        let stroke = notes::members(&crate::external::drawing_document(&ink).unwrap())[0];
        let erase = format!("1 {stroke} 1 0 1 2 10 20 100 20\nERASE_PEN");
        let erased = Markup::Pen.attempt(&ink, erase.as_bytes()).unwrap().unwrap();
        assert_eq!(crate::catalog::external_pens(&erased).unwrap(), b"[]");
        assert!(crate::external::encode(&erased).unwrap().ends_with(b"EMP1\0\0\0\0"));
        assert!(Markup::Pen.attempt(&erased, erase.as_bytes()).is_err());
        for (name, bytes) in [("empty", empty), ("redrawn", drawn), ("ink", ink), ("erased", erased)] {
            assert_eq!(bytes[..6], input[..6]);
            std::fs::write(root.join(format!("{stem}-{name}.dwg")), bytes).unwrap();
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies associative hatch boundaries"]
    fn source_linked_hatch_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let input = std::fs::read(root.join("linked-hatch.dwg")).unwrap();
        let mut doc = crate::external::line_document(&input).unwrap();
        let ids = crate::hatch::linked_boundaries(&doc).unwrap();
        assert_eq!(ids.len(), 9);
        let mut wrong = doc.clone();
        let arc = *ids.iter().find(|id| matches!(doc.get_entity(**id), Some(EntityType::Arc(_)))).unwrap();
        let Some(EntityType::Arc(a)) = wrong.get_entity_mut(arc) else { unreachable!() };
        std::mem::swap(&mut a.start_angle, &mut a.end_angle);
        assert!(crate::hatch::linked_boundaries(&wrong).is_err());
        assert_eq!(crate::catalog::external_lines(&input).unwrap(), b"[]");
        let id = *ids.iter().find(|id| matches!(doc.get_entity(**id), Some(EntityType::Line(l)) if l.start.y == 30.)).unwrap();
        assert!(change(&input, id.value(), None).is_err());
        assert!(change(&input, id.value(), Some(([0., 0., 1., 1.], 3))).is_err());
        let EntityType::Line(edge) = doc.get_entity_mut(id).unwrap() else { unreachable!() };
        edge.common.reactors.clear();
        assert!(crate::hatch::linked_boundaries(&doc).is_err());
        check_line_cycles(&["linked-hatch"], (2, 12), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies nested hatches"]
    fn source_block_hatch_cycle() {
        check_line_cycles(&["block-hatches"], (3, 9), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies nested points"]
    fn source_block_point_cycle() {
        check_line_cycles(&["block-points"], (3, 9), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies nested arcs and ellipses"]
    fn source_block_curve_cycle() {
        check_line_cycles(&["block-curves"], (3, 9), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies placed strokes with an explicit Continuous flag"]
    fn source_continuous_curve_cycle() {
        check_line_cycles(&["continuous-curves"], (3, 9), [10., 30., 7.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies placed strokes with an explicit Continuous flag"]
    fn source_block_continuous_cycle() {
        check_line_cycles(&["block-continuous"], (3, 9), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies nested block polylines"]
    fn source_block_path_cycle() {
        check_line_cycles(&["block-path"], (3, 9), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies independent solid faces"]
    fn source_solid_cycle() {
        check_line_cycles(&["solids"], (2, 4), [10., 110., 60.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies independent hatch drawings"]
    fn source_hatch_cycle() {
        check_line_cycles(
            &["AC1032-hatches", "AC1027-hatches", "AC1024-hatches"],
            (2, 5),
            [10., 110., 60.],
        );
    }

    #[test]
    #[ignore = "check.ps1 supplies independent nested block drawings"]
    fn source_insert_cycle() {
        check_line_cycles(
            &["AC1032-blocks", "AC1027-blocks", "AC1024-blocks"],
            (3, 9),
            [10., 30., 20.],
        );
        check_line_cycles(&["AC1032-byblock"], (4, 3), [0., 200., 80.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies independent dimension drawings"]
    fn source_dimension_cycle() {
        check_line_cycles(
            &["AC1032-aligned", "AC1027-aligned", "AC1024-aligned",
              "AC1032-dimension", "AC1027-dimension", "AC1024-dimension"],
            (2, 3),
            [10., 110., 60.],
        );
    }

    #[test]
    #[ignore = "check.ps1 supplies saved graphics"]
    fn preserved_preview_ray_cycle() {
        check_line_cycles(&["ray-valid"], (1, 3), [0., 40., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies 3DFACE drawings"]
    fn source_face3d_cycle() {
        check_line_cycles(&["faces"], (2, 4), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies ACadSharp control, rational and fit splines"]
    fn source_spline_cycle() {
        check_line_cycles(&["splines"], (2, 5), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies dense closed and periodic splines"]
    fn source_loop_cycle() {
        check_line_cycles(&["loop-splines"], (2, 4098), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies legacy POLYLINE drawings"]
    fn source_legacy_path_cycle() {
        check_line_cycles(&["legacy-paths"], (2, 4), [10., 110., 70.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies polyface and polygon grids"]
    fn source_mesh_cycle() {
        check_line_cycles(&["polyface"], (2, 4), [10., 110., 70.]);
    }

    fn check_line_cycles(names: &[&str], counts: (usize, usize), [start, end, height]: [f64; 3]) {
        use std::io::Write;
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for &name in names {
            let input = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            let doc = crate::external::line_document(&input)
                .unwrap_or_else(|e| panic!("{name}: {e}"));
            let id = doc.header.handle_seed;
            let original = Sections::extract(&input).unwrap();
            let old = read_handles(&original.data[HANDLES]).unwrap();
            let source_ids = notes::members(&doc);
            let layers = layer_handles(&doc);
            assert_eq!((layers.len(), source_ids.len()), counts);
            let styles: Vec<_> = doc.text_styles.iter().map(|s| s.handle.value()).collect();
            let added = line(&input, [start, height, end, height], 7)
                .unwrap_or_else(|e| panic!("{name}: {e}"));
            let edited = change(&added, id, Some(([start, 0., end, height], 3))).unwrap();
            let removed = change(&edited, id, None).unwrap();
            assert!(change(&added, source_ids[1], None).is_err());
            let source_editable = matches!(name, "AC1032-colors" | "AC1032-weights");
            if !source_editable {
                assert!(change(&added, source_ids[4.min(source_ids.len() - 1)], None).is_err());
            }
            let mut definitions = Vec::new();
            if matches!(name, "clip-paths" | "clip-inverse") {
                // Compare the entire source directory, including both dictionaries,
                // the spatial filter and folded children. Only two owners may grow.
                let model = doc.block_records.get("*Model_Space").unwrap().handle.value();
                let control = doc.header.layer_control_handle.value();
                definitions.extend(old.keys().copied().filter(|&h| h != model && h != control));
                assert!(doc.objects.values().any(|v|
                    matches!(v, acadrust::objects::ObjectType::SpatialFilter(_))));
                assert!(change(&added, source_ids[0], None).is_err());
            }
            for entity in doc.entities() {
                match entity {
                    EntityType::Insert(i) if i.has_attributes() => {
                        definitions.push(i.seqend_handle.unwrap().value());
                        definitions.extend(i.attributes.iter().map(|a| a.common.handle.value()));
                    }
                    EntityType::PolyfaceMesh(p) => {
                        definitions.push(p.seqend_handle.unwrap().value());
                        definitions.extend(p.vertices.iter().map(|v| v.common.handle.value()));
                        definitions.extend(p.faces.iter().map(|f| f.common.handle.value()));
                    }
                    EntityType::PolygonMesh(p) => {
                        definitions.push(p.seqend_handle.unwrap().value());
                        definitions.extend(p.vertices.iter().map(|v| v.common.handle.value()));
                    }
                    EntityType::Polyline2D(p) => {
                        definitions.push(p.seqend_handle.unwrap().value());
                        definitions.extend(p.vertices.iter().map(|v| v.handle.value()));
                    }
                    EntityType::Polyline3D(p) => {
                        definitions.push(p.seqend_handle.unwrap().value());
                        definitions.extend(p.vertices.iter().map(|v| v.handle.value()));
                    }
                    _ => (),
                }
            }
            if matches!(name, "door-tags" | "door-array") { assert_eq!(definitions.len(), 8); }
            if name == "polyface" { assert_eq!(definitions.len(), 15); }
            if name == "legacy-paths" {
                assert_eq!(definitions.len(), 8);
            }
            if doc.block_records.len() > 2 {
                definitions.push(doc.header.block_control_handle.value());
                for b in doc.block_records.iter().filter(|b| !b.name.starts_with('*') || b.name.starts_with("*D")) {
                    definitions.extend([b.handle.value(), b.block_entity_handle.value(), b.block_end_handle.value()]);
                    definitions.extend(b.entity_handles.iter().map(|h| h.value()));
                    assert!(change(&added, b.entity_handles[0].value(), None).is_err());
                }
            }
            let rows = crate::catalog::external_lines(&added);
            if name == "ray-valid" {
                assert!(crate::external::drawing_document(&added).is_err());
                assert!(change(&added, source_ids[0], None).is_err());
                assert!(crate::catalog::external_boxes(&added).is_err());
            } else {
                assert_eq!(crate::catalog::external_pens(&added).unwrap(), b"[]");
                assert_eq!(crate::catalog::external_boxes(&added).unwrap(), b"[]");
            }
            if name != "AC1032-rgb" {
                let rows: serde_json::Value = serde_json::from_slice(&rows.unwrap()).unwrap();
                assert_eq!(rows.as_array().unwrap().len(), 1 + usize::from(source_editable));
                assert_eq!(rows[0]["handle"], format!("{id:X}"));
                if source_editable {
                    assert_eq!(rows[1]["handle"], "4F");
                }
            } else {
                assert!(rows.is_err()); // Visible source color needs the compatibility catalog.
            }
            for (stage, data) in [("added", added), ("edited", edited), ("removed", removed)] {
                let saved = Sections::extract(&data).unwrap();
                let offsets = read_handles(&saved.data[HANDLES]).unwrap();
                for h in layers.iter().chain(&source_ids).chain(&styles).chain(&definitions) {
                    assert_eq!(record(&original.data[OBJECTS], old[h]).unwrap(),
                        record(&saved.data[OBJECTS], offsets[h]).unwrap(), "{name}: {h:X}");
                }
                let check = crate::external::line_document(&data).unwrap();
                assert_eq!(check.header.current_layer_handle, doc.header.current_layer_handle);
                assert_eq!(check.header.current_layer_name, doc.header.current_layer_name);
                std::fs::File::create_new(root.join(format!("{name}-line-{stage}.dwg")))
                    .unwrap().write_all(&data).unwrap();
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 generates the inverse clip"]
    fn unrelated_roundtrip_record_blocks_changes() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let input = std::fs::read(root.join("clip-inverse.dwg")).unwrap();
        let id = crate::external::line_document(&input).unwrap().header.handle_seed;
        let added = line(&input, [1., 4.5, 5., 4.5], 7).unwrap();
        let mut doc = crate::external::line_document(&added).unwrap();
        assert_eq!(crate::filter::inverse_records(&doc).unwrap().len(), 1);
        let owner = doc.block_records.get("*Model_Space").unwrap().handle;
        doc.ensure_xrecord(owner, "ACAD_XREC_ROUNDTRIP");
        let err = changes::apply(&added, doc, id, changes::Edit::Line(None)).unwrap_err();
        assert_eq!(err.to_string(), "Unsupported foreign dependencies");
    }

    #[test]
    #[ignore = "check.ps1 generates the clipped block drawing"]
    fn source_inverse_clip_cycle() {
        check_line_cycles(&["clip-inverse"], (1, 3), [1., 5., 4.5]);
    }

    #[test]
    #[ignore = "check.ps1 generates the clipped block drawing"]
    fn source_clip_path_cycle() {
        check_line_cycles(&["clip-paths"], (1, 3), [1., 5., 4.5]);
    }

    #[test]
    #[ignore = "check.ps1 supplies shallow signed paths"]
    fn source_shallow_path_cycle() {
        check_line_cycles(&["shallow-paths"], (2, 5), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies repeated curve assemblies"]
    fn source_curve_array_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let excess = std::fs::read(root.join("curve-array-excess.dwg")).unwrap();
        assert!(crate::external::encode(&excess).is_err());
        check_line_cycles(&["curve-array"], (2, 5), [10., 30., 20.]);
    }

    #[test]
    #[ignore = "check.ps1 supplies ACadSharp model space fixtures"]
    fn wide_model_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for (name, count) in [("owner-boundary", 255), ("grid", 3600)] {
            let source = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            let doc = crate::external::drawing_document(&source).unwrap();
            let id = doc.header.handle_seed;
            let model = doc.block_records.get("*Model_Space").unwrap().handle.value();
            let members = notes::members(&doc);
            assert_eq!(members.len(), count);
            let old = Sections::extract(&source).unwrap();
            let offsets = read_handles(&old.data[HANDLES]).unwrap();
            let ink = pens(&source, b"1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30").unwrap();
            let mut note = vec![1, 0];
            crate::simple_plan::numbers(&mut note, &[10., 10., 90., 40.]).unwrap();
            note.extend_from_slice(&[1, 1, 0, b'A']);
            let boxed = boxes(&ink, &note, false).unwrap();
            let checked = crate::external::drawing_document(&boxed).unwrap();
            assert_eq!(notes::members(&checked).len(), count + 3);

            let added = line(&source, [1., 3., 7., 9.], 1).unwrap();
            let next = Sections::extract(&added).unwrap();
            let index = read_handles(&next.data[HANDLES]).unwrap();
            let original = record(&old.data[OBJECTS], offsets[&model]).unwrap();
            let mut control = record(&next.data[OBJECTS], index[&model]).unwrap().to_vec();
            let prove = |raw: &[u8]| prove_insert(original, raw, 41, &members, 40, 0x31, id, count);
            prove(&control).unwrap();
            // A wider count never authorizes a change in the owner prefix or trailer.
            for at in [5, control.len() - 3] {
                control[at] ^= 0x80;
                assert!(prove(&control).is_err());
                control[at] ^= 0x80;
            }
            let edited = change(&added, id, Some(([1., 3., 8., 12.], 3))).unwrap();
            let removed = change(&edited, id, None).unwrap();
            for (stage, data) in [("added", added), ("edited", edited), ("removed", removed)] {
                let actual = Sections::extract(&data).unwrap();
                let map = read_handles(&actual.data[HANDLES]).unwrap();
                for &h in &members {
                    assert_eq!(record(&old.data[OBJECTS], offsets[&h]).unwrap(),
                        record(&actual.data[OBJECTS], map[&h]).unwrap(), "Changed {h:X}");
                }
                if stage == "removed" {
                    let original = record(&old.data[OBJECTS], offsets[&model]).unwrap();
                    let restored = record(&actual.data[OBJECTS], map[&model]).unwrap();
                    let (a, base) = split(original).unwrap();
                    let (b, end) = split(restored).unwrap();
                    assert_eq!((a.len(), base), (b.len(), end));
                    // AC1032 permits five padding bits outside the reference list.
                    assert_eq!(&a[..a.len() - 5], &b[..b.len() - 5]);
                }
                use std::io::Write;
                std::fs::File::create_new(root.join(format!("{name}-{stage}.dwg")))
                    .unwrap().write_all(&data).unwrap();
            }
        }
    }

    // The first writer emitted the control records before the new LINE.
    // Compare by handle so a physical reorder cannot mask a content change.
    fn compare_repacked_records(dir: &std::path::Path) {
        for stage in ["after", "next"] {
            let read =
                |name: String| Sections::extract(&std::fs::read(dir.join(name)).unwrap()).unwrap();
            let a = read(format!("ellipsewrite-{stage}-2130.dwg"));
            let b = read(format!("fresh-{stage}.dwg"));
            assert_eq!(a.maintenance, b.maintenance);
            assert_eq!(a.code_page, b.code_page);
            assert_eq!(a.order, b.order);
            for (key, data) in &a.data {
                if !matches!(key.as_str(), HANDLES | OBJECTS) {
                    assert!(b.data[key] == *data, "Changed {stage} section {key}");
                }
            }
            let old = read_handles(&a.data[HANDLES]).unwrap();
            let new = read_handles(&b.data[HANDLES]).unwrap();
            assert_eq!(old.len(), new.len());
            for (id, offset) in old {
                let before = record(&a.data[OBJECTS], offset).unwrap();
                let after = record(&b.data[OBJECTS], new[&id]).unwrap();
                assert!(before == after, "Changed {stage} record {id:X}");
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies genuine DWGs"]
    fn r2010_line_preservation() {
        verify_line_preservation("AC1024", DxfVersion::AC1024, "AC1027");
    }

    #[test]
    #[ignore = "check.ps1 supplies genuine DWGs"]
    fn r2013_line_preservation() {
        verify_line_preservation("AC1027", DxfVersion::AC1027, "AC1024");
    }

    fn verify_line_preservation(signature: &str, version: DxfVersion, other: &str) {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let read = |name: &str| std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
        let input = read(&format!("{signature}-ellipses"));
        let source = Sections::extract(&input).unwrap();
        assert_eq!(source.version, version);
        assert!(section_pair(&input, &read(&format!("{other}-ellipses"))).is_err());
        assert!(section_pair(&input, &read("AC1032-ellipses")).is_err());
        let xy = [0.,0.,60.,50.];
        let added = line(&input, xy, 7).unwrap();
        let edited = change(&added, 0x4d, Some(([1.,2.,145.,50.], 1))).unwrap();
        let deleted = change(&edited, 0x4d, None).unwrap();
        let again = line(&deleted, xy, 7).unwrap();
        let pair = line(&added, [1., 1., 3., 5.], 7).unwrap();
        let moved = change(&pair, 0x4d, Some(([2., 2., 8., 4.], 1))).unwrap();
        let remaining = change(&moved, 0x4d, None).unwrap();
        let pair_sections = Sections::extract(&pair).unwrap();
        let pair_map = read_handles(&pair_sections.data[HANDLES]).unwrap();
        for bytes in [&moved, &remaining] {
            let out = Sections::extract(bytes).unwrap();
            let map = read_handles(&out.data[HANDLES]).unwrap();
            for id in [0x4e, 0x4f] {
                assert_eq!(map[&id], pair_map[&id]);
                assert_eq!(record(&out.data[OBJECTS], map[&id]).unwrap(),
                    record(&pair_sections.data[OBJECTS], pair_map[&id]).unwrap());
            }
        }

        // Only the final padding bits may vary between independent writers.
        let after = Sections::extract(&added).unwrap();
        let before_map = read_handles(&source.data[HANDLES]).unwrap();
        let after_map = read_handles(&after.data[HANDLES]).unwrap();
        for (id, bit, members, prefix, code, inserted) in [
            (2, 34, &[0x3c][..], 8, 0x21, 0x4e),
            (0x40, 41, &[0x48, 0x49, 0x4a, 0x4b, 0x4c][..], 40, 0x31, 0x4d),
        ] {
            let before = record(&source.data[OBJECTS], before_map[&id]).unwrap();
            let mut candidate = record(&after.data[OBJECTS], after_map[&id]).unwrap().to_vec();
            let prove = |data: &[u8]| prove_insert(before, data, owner_count_bit(version, bit),
                members, prefix, code, inserted, members.len());
            let last = candidate.len() - 3;
            candidate[last] ^= 1;
            prove(&candidate).unwrap();
            candidate[last] ^= if version == DxfVersion::AC1024 { 0x40 } else { 0x20 };
            assert!(prove(&candidate).is_err());
        }
        assert!(change(&added, 0x48, None).is_err());
        assert!(change(&deleted, 0x4d, None).is_err());
        let old = read_handles(&source.data[HANDLES]).unwrap();
        for (bytes, count) in [(&added,1),(&edited,1),(&deleted,0),(&again,1)] {
            let out = Sections::extract(bytes).unwrap();
            assert_eq!(out.version, source.version);
            assert_eq!(out.maintenance, source.maintenance);
            assert_eq!(out.code_page, source.code_page);
            assert_eq!(out.order, source.order);
            for (key, value) in &source.data {
                if !matches!(key.as_str(), HEADER | OBJECTS | HANDLES) {
                    assert!(out.data[key] == *value, "Changed section {key}");
                }
            }
            let map = read_handles(&out.data[HANDLES]).unwrap();
            for (&id, &pos) in &old {
                if !matches!(id, 0x40 | 2) {
                    assert_eq!(record(&source.data[OBJECTS], pos).unwrap(),
                        record(&out.data[OBJECTS], map[&id]).unwrap(), "Record {id:x}");
                }
            }
            let entries: serde_json::Value = serde_json::from_slice(&crate::catalog::external_lines(bytes).unwrap()).unwrap();
            assert_eq!(entries.as_array().unwrap().len(),count);
            assert!(crate::external::encode(bytes).is_ok());
            assert!(crate::external::drawing_document(bytes).is_ok());
            assert!(crate::simple_plan::validated(bytes).is_err());
            assert_eq!(crate::catalog::external_pens(bytes).unwrap(), b"[]");
            assert_eq!(crate::catalog::external_boxes(bytes).unwrap(), b"[]");
            assert_eq!(crate::catalog::external_tables(bytes).unwrap(), b"[]");
        }
    }

    #[test]
    #[ignore = "check.ps1 creates independent DWGs"]
    fn reopened_catalog() {
        if let Some(dir) = std::env::var_os("REOPEN_SAMPLES") {
            compare_repacked_records(std::path::Path::new(&dir));
        }
        use acadrust::types::Handle;
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        let first = line(&src, [1., 2., 3., 4.], 30).unwrap();
        let second = line(&first, [5., 6., 7., 8.], 7).unwrap();
        let edited = change(&second, 0x4f, Some(([0., 0., 7., 8.], 1))).unwrap();
        let deleted = change(&edited, 0x4f, None).unwrap();
        for (file, count) in [(&first, 1), (&second, 2), (&edited, 2), (&deleted, 1)] {
            let packet = crate::external::encode(file).unwrap();
            assert_eq!(&packet[..4], b"OCS1");
            assert_eq!(u32::from_le_bytes(packet[48..52].try_into().unwrap()), 2);
            assert!(crate::simple_plan::validated(file).is_err());
            let rows: Vec<serde_json::Value> =
                serde_json::from_slice(&crate::catalog::external_lines(file).unwrap()).unwrap();
            assert_eq!(rows.len(), count);
            assert_eq!(rows[count - 1]["handle"], "4D");
            assert_eq!(rows[count - 1]["color"], 30);
            if count == 2 {
                assert_eq!(rows[0]["handle"], "4F");
            }
            if file == &edited {
                assert_eq!(rows[0]["color"], 1);
                assert_eq!(rows[0]["points"], serde_json::json!([[0., 0.], [7., 8.]]));
            }
        }
        let mut doc = crate::read(&first).unwrap();
        doc.get_entity_mut(Handle::new(0x48))
            .unwrap()
            .common_mut()
            .color = Color::Index(1);
        let mixed = DwgWriter::write_to_vec(&doc).unwrap();
        assert!(crate::external::encode(&mixed).is_ok());
        let catalog = crate::catalog::external_lines(&mixed).unwrap();
        let rows: Vec<serde_json::Value> = serde_json::from_slice(&catalog).unwrap();
        assert_eq!(rows[1]["handle"], "48");
        doc.get_entity_mut(Handle::new(0x4d))
            .unwrap()
            .common_mut()
            .line_weight = LineWeight::W1_00;
        assert!(crate::external::encode(&DwgWriter::write_to_vec(&doc).unwrap()).is_err());
    }

    #[test]
    #[ignore = "check.ps1 creates independent DWGs"]
    fn restricted_line_appends() {
        let source = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        let xy = [10., 20., 30., 40.];
        let out = line(&source, xy, 30).unwrap();
        let before = Sections::extract(&source).unwrap();
        let after = Sections::extract(&out).unwrap();
        assert!(after.data[OBJECTS].starts_with(&before.data[OBJECTS]));
        for (key, data) in &before.data {
            if !matches!(key.as_str(), OBJECTS | HANDLES | HEADER) {
                assert_eq!(data, &after.data[key]);
            }
        }
        assert_eq!(&crate::external::encode(&out).unwrap()[..4], b"OCS1");
        let next = line(&out, [20., 30., 40., 50.], 7).unwrap();
        let again = Sections::extract(&next).unwrap();
        let old_map = read_handles(&after.data[HANDLES]).unwrap();
        let new_map = read_handles(&again.data[HANDLES]).unwrap();
        assert_eq!(new_map.len(), old_map.len() + 1);
        assert!(again.data[OBJECTS].starts_with(&after.data[OBJECTS]));
        for (id, offset) in old_map {
            if id != 0x40 {
                assert_eq!(new_map[&id], offset);
            }
        }
        assert!(line(&next, [20., 20., 10., 10.], 7).is_ok());
        // An edit may only redirect its target. Removing a non-tail LINE
        // must preserve the later member, even when its handle is higher.
        let edited = change(&next, 0x4d, Some(([1., 2., 3., 4.], 1))).unwrap();
        let edited_sections = Sections::extract(&edited).unwrap();
        let edited_map = read_handles(&edited_sections.data[HANDLES]).unwrap();
        for (&id, &offset) in &new_map {
            if id != 0x4d {
                assert_eq!(edited_map[&id], offset);
            }
        }
        let deleted = change(&edited, 0x4d, None).unwrap();
        let deleted_sections = Sections::extract(&deleted).unwrap();
        let deleted_map = read_handles(&deleted_sections.data[HANDLES]).unwrap();
        assert!(!deleted_map.contains_key(&0x4d));
        for (&id, &offset) in &edited_map {
            if id != 0x4d && id != 0x40 {
                assert_eq!(deleted_map[&id], offset);
            }
        }
        for bad in [0, 0x48, 0x49, 0x4e, 0xff] {
            assert!(change(&next, bad, None).is_err());
        }
        assert!(change(&next, 0x4f, Some(([0.; 4], 1))).is_err());
        assert!(change(&next, 0x4f, Some((xy, 99))).is_err());
        assert!(change(&deleted, 0x4d, None).is_err());
        let mut locked = super::super::read(&out).unwrap();
        assert_eq!(crate::catalog::external_lines(&source).unwrap(), b"[]");
        locked.layers.get_mut(NAME).unwrap().flags.locked = true;
        let bytes = DwgWriter::write_to_vec(&locked).unwrap();
        assert!(super::super::read(&bytes)
            .unwrap()
            .layers
            .get(NAME)
            .unwrap()
            .is_locked());
        assert!(super::super::external::drawing_document(&bytes).is_err());
        assert!(crate::catalog::external_lines(&bytes).is_err());
        assert!(crate::external::encode(&bytes).is_err());
        assert!(line(&source, [0.; 4], 7).is_err());
        assert!(line(&source, xy, 99).is_err());
        assert!(line(&source[..source.len() / 2], xy, 7).is_err());
        let mut header = before.data[HEADER].clone();
        header[32] ^= 1;
        assert!(seed_patch(&header, before.version, before.maintenance, 79).is_err());
        let expanded = seed_patch(&before.data[HEADER], before.version, before.maintenance, 256).unwrap();
        seed_patch(&expanded, before.version, before.maintenance, 257).unwrap();
        assert!(seed_patch(&before.data[HEADER], before.version, before.maintenance, MAX_HANDLE + 1).is_err());
        let map = read_handles(&before.data[HANDLES]).unwrap();
        let control = record(&before.data[OBJECTS], map[&2]).unwrap();
        let map = read_handles(&after.data[HANDLES]).unwrap();
        let mut changed = record(&after.data[OBJECTS], map[&2]).unwrap().to_vec();
        changed[4] ^= 1;
        assert!(prove_insert(control, &changed, 34, &[0x3c], 8, 0x21, 0x4e, 1).is_err());
    }
}

#[path = "foreign_2004.rs"]
mod legacy;

#[path = "foreign_2000.rs"]
mod r2000;
pub(crate) use r2000::indexed as indexed_r2000;
pub(crate) use r2000::preflight as preflight_r2000;
