//! Restore metadata on ACadRust's newly generated directory only. The single
//! uncompressed dependency page is copied intact, including its unused tail.
use super::Result;
use acadrust::io::dwg::{
    checksum::{apply_mask, adler32_checksum, compression_padding, magic_sequence},
    compression::DwgLZ77AC18Compressor,
    decompressor_ac18::decompress_ac18,
};

pub(super) const NAME: &str = "AcDb:FileDepList";

fn word(bytes: &[u8], at: usize) -> Result<usize> {
    Ok(u32::from_le_bytes(bytes.get(at..at+4).ok_or("Short directory")?.try_into()?) as usize)
}

// The envelope is ordinary AC18 page metadata. Check the checksum of the
// unchanged opaque body separately, without decoding the dependency list.
pub(super) fn verify_page(bytes: &[u8], start: usize, body: &[u8]) -> Result<()> {
    let mut header: [u8;32] = bytes[start-32..start].try_into()?;
    apply_mask(&mut header,(start-32) as u64);
    let checksum = word(&header,24)? as u32;
    header[24..28].fill(0);
    let data_checksum = adler32_checksum(0,body);
    if word(&header,0)? != 0x4163043b || word(&header,8)? != body.len() ||
        header[16..24] != [0;8] || word(&header,28)? as u32 != data_checksum ||
        adler32_checksum(data_checksum,&header) != checksum {
        return Err("Invalid dependency envelope or checksum".into());
    }
    Ok(())
}

pub(super) fn restore(page: &mut [u8], size: usize, capacity: usize) -> Result<()> {
    let logical = word(page,4)?;
    let used = word(page,8)?;
    if word(page,0)? != 0x4163003b || logical > 8 << 20 || used > 8 << 20 {
        return Err("Invalid generated directory".into());
    }
    let end = 20 + used;
    let span = end + compression_padding(end);
    if page.len() < span || word(page,span)? != 0x41630e3b {
        return Err("Unexpected section directory span".into());
    }
    let mut map = decompress_ac18(&page[20..end],logical);
    let mut at = 20;
    let mut entry = None;
    let mut boundaries = Vec::new();
    for _ in 0..word(&map,0)? {
        let descriptor = map.get_mut(at..at+96).ok_or("Invalid directory entry")?;
        let pages = word(descriptor,8)?;
        if descriptor[32..].split(|&v| v == 0).next() == Some(NAME.as_bytes()) {
            if entry.is_some() || pages != 1 || word(descriptor,20)? != 1 || word(descriptor,28)? != 0 ||
                word(descriptor,12)? != capacity || word(descriptor,0)? != capacity {
                return Err("Unexpected dependency descriptor".into());
            }
            descriptor[..8].copy_from_slice(&(size as u64).to_le_bytes());
            descriptor[28..32].copy_from_slice(&2u32.to_le_bytes());
            entry = Some(at);
        }
        at += 96 + pages*16;
        boundaries.push(at);
    }
    let start = entry.ok_or("Missing dependency entry")?;
    if at != logical || boundaries.len() > 32 { return Err("Incomplete directory".into()); }
    // Descriptors carry explicit section IDs and page numbers. If the compressed
    // directory grows across a 32-byte boundary, move only this whole entry
    // after another descriptor. Never shift data pages or change a page ID.
    let mut encoded = DwgLZ77AC18Compressor::new().compress(&map,0,logical);
    let fits = |n: usize| 20+n+compression_padding(20+n) == span;
    if !fits(encoded.len()) {
        let end = start+96+16;
        for boundary in boundaries {
            if boundary == start || boundary == end { continue; }
            let mut alternate = map.clone();
            if boundary < start {
                alternate[boundary..end].rotate_right(end-start);
            } else {
                alternate[start..boundary].rotate_left(end-start);
            }
            encoded = DwgLZ77AC18Compressor::new().compress(&alternate,0,logical);
            if fits(encoded.len()) { break; }
        }
    }
    if !fits(encoded.len()) { return Err("Dependency directory cannot fit".into()); }
    let next = 20 + encoded.len();
    page[8..12].copy_from_slice(&(encoded.len() as u32).to_le_bytes());
    page[16..20].fill(0);
    let checksum = adler32_checksum(adler32_checksum(0,&page[..20]),&encoded);
    page[16..20].copy_from_slice(&checksum.to_le_bytes());
    page[20..next].copy_from_slice(&encoded);
    page[next..span].copy_from_slice(&magic_sequence()[..span-next]);
    Ok(())
}
