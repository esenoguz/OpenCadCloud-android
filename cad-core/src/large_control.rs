//! Append ordinary BLOCK_CONTROL entries before the two space owners.
use super::*;
use acadrust::io::dwg::dwg_stream_readers::object_reader::common::OBJ_BLOCK_CONTROL;

pub(super) fn append_blocks(
    o: &DwgObjectReader,
    src: &[u8],
    map: &Map,
    control: u64,
    ids: &[u64],
) -> Result<(Vec<u8>, usize)> {
    if ids.is_empty() || ids.len() > MEMBERS {
        return Err("Invalid block additions".into());
    }
    rewrite(o,src,map,control,ids,None)
}

pub(super) fn remove_block(o:&DwgObjectReader, src:&[u8], map:&Map, control:u64,
                           id:u64, index:usize) -> Result<Vec<u8>> {
    Ok(rewrite(o,src,map,control,&[],Some((id,index)))?.0)
}

pub(super) fn replace_block(o:&DwgObjectReader, src:&[u8], map:&Map, control:u64,
                            old:u64, new:u64, index:usize) -> Result<Vec<u8>> {
    Ok(rewrite(o,src,map,control,&[new],Some((old,index)))?.0)
}

fn rewrite(o:&DwgObjectReader,src:&[u8],map:&Map,control:u64,
           ids:&[u64],retire:Option<(u64,usize)>) -> Result<(Vec<u8>,usize)> {
    let offset = *map.get(&control).ok_or("Missing block control")?;
    let (data, hb) = version_frame(o.dxf_version(), src, offset)?;
    let (tag, mut r) = o.read_raw_record(data, hb)?;
    if tag != OBJ_BLOCK_CONTROL || o.read_common_non_entity_data(&mut r, tag).common.handle != control {
        return Err("Invalid block control".into());
    }
    let start = usize::try_from(r.position_in_bits())?;
    let count = usize::try_from(r.read_bit_long())?;
    let end = usize::try_from(r.position_in_bits())?;
    r.check_error()?;
    let handle_start = data.len() * 8 - usize::try_from(hb)?;
    if count + ids.len() > 65534 + usize::from(retire.is_some()) || count > map.len() || count > MEMBERS - ids.len() || end > handle_start
        || count + 2 > usize::try_from(r.handle_remaining_bits())? / 8
    {
        return Err("Invalid block control count".into());
    }

    let mut expected = Vec::with_capacity(count + ids.len());
    let mut seen = HashSet::new();
    let mut target = None;
    let mut last_start = 0;
    for index in 0..count {
        last_start = data.len()*8 - usize::try_from(r.handle_remaining_bits())?;
        expected.push(r.read_handle());
        if retire.is_some_and(|(_, slot)| slot == index) {
            target = Some((last_start, data.len()*8 - usize::try_from(r.handle_remaining_bits())?));
        }
    }
    let insertion = data.len() * 8 - usize::try_from(r.handle_remaining_bits())?;
    let model = r.read_handle();
    let paper = r.read_handle();
    r.check_error()?;
    if insertion < handle_start || r.handle_remaining_bits() >= 8 {
        return Err("Unexpected block control handle stream".into());
    }
    // Preserve vacant ordinary slots at their original ordinals. Space owners
    // and every non-null reference must still resolve and be distinct.
    for h in expected.iter().copied().filter(|&h| h != 0).chain([model, paper]) {
        if h == 0 || h == control || !map.contains_key(&h) || !seen.insert(h) {
            return Err("Invalid block control reference".into());
        }
    }

    let mut extra = Vec::new();
    for &h in ids {
        if h == 0 || map.contains_key(&h) || !seen.insert(h) {
            return Err("Duplicate block handle".into());
        }
        if retire.is_none() {
            extra.extend(wide_handle_bits(0x20, h)?);
            expected.push(h);
        }
    }
    drop(seen);
    // Move only the last definition to the vacant ordinal. The caller
    // separately proves and re-encodes its anonymous marker when needed.
    let mut patch = OwnerPatch::new(data);
    let mut new_hb = hb;
    if let Some((id,index)) = retire {
        let (from,to) = target.ok_or("Missing definition ordinal")?;
        if id == 0 || expected.get(index)!=Some(&id) || from < handle_start || to < from || to > insertion {
            return Err("Wrong definition ordinal".into());
        }
        if let Some(&replacement) = ids.first() {
            expected[index] = replacement;
            extra = wide_handle_bits(0x20,replacement)?;
        } else {
            expected.swap_remove(index);
            if last_start != from {
                if last_start < to || last_start > insertion { return Err("Invalid final slot".into()); }
                extra.extend((last_start..insertion).map(|i| (data[i/8] >> (7-i%8)) & 1));
            }
        }
        patch.member_count(o.dxf_version(), start, end, expected.len(), 0)?;
        patch.replace(from,to,&extra)?;
        new_hb += extra.len() as i64 - (to-from) as i64;
        if ids.is_empty() && last_start != from {
            patch.replace(last_start,insertion,&[])?;
            new_hb -= (insertion-last_start) as i64;
        }
    } else {
        patch.member_count(o.dxf_version(), start, end, expected.len(), 0)?;
        patch.replace(insertion,insertion,&extra)?;
        new_hb += extra.len() as i64;
    }
    let updated = patch.finish()?;

    let doc = CadDocument::with_version(o.dxf_version());
    let mut writer = DwgObjectWriter::new(&doc)?;
    let at = writer.output().len();
    writer.register_raw_object(Handle::new(control), &updated, new_hb);
    let encoded = writer.output()[at..].to_vec();
    let (data, hb) = version_frame(o.dxf_version(), &encoded, 0)?;
    let (kind, mut r) = o.read_raw_record(data, hb)?;
    let common = o.read_common_non_entity_data(&mut r, kind);
    let check = tables::read_block_control(&mut r);
    r.check_error()?;
    if kind != tag || common.common.handle != control || check.entry_handles != expected
        || check.model_space_handle != model || check.paper_space_handle != paper
    {
        return Err("Reopened block control mismatch".into());
    }
    Ok((encoded, count))
}
