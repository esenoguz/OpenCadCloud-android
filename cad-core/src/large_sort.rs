//! Keep the two streams of a model draw-order table in lockstep.
use super::*;

// Only model-space references can be paint-order entries. References to
// private group definitions and children always remain hard blockers.
pub(super) struct LinkCheck {
    class: Option<i16>,
    model: u64,
    targets: HashSet<u64>,
    erase: bool,
    seen: bool,
    pub(super) patch: Option<(u64, Vec<u8>)>,
}

impl LinkCheck {
    pub(super) fn new(parts: &Sections, model: u64, targets: HashSet<u64>, erase: bool) -> Self {
        Self {
            class: sort_class(parts),
            model,
            targets,
            erase,
            seen: false,
            patch: None,
        }
    }

    pub(super) fn check(
        &mut self,
        o: &DwgObjectReader,
        data: &[u8],
        hb: i64,
        h: u64,
        private: impl Fn(u64) -> bool,
    ) -> Result<()> {
        let linked = std::cell::Cell::new(false);
        check_record_links(data, hb, h, |id| {
            if private(id) {
                return true;
            }
            if self.targets.contains(&id) {
                linked.set(true);
            }
            false
        })?;
        if linked.get() {
            let class = self.class.ok_or("Referenced entity")?;
            if self.seen {
                return Err("Multiple model draw orders".into());
            }
            self.seen = true;
            self.patch = update(o, data, hb, h, self.model, &self.targets, class, self.erase)?
                .map(|raw| (h, raw));
        }
        Ok(())
    }
}

fn update(
    o: &DwgObjectReader,
    data: &[u8],
    hb: i64,
    h: u64,
    model: u64,
    targets: &HashSet<u64>,
    class: i16,
    erase: bool,
) -> Result<Option<Vec<u8>>> {
    let (tag, mut r) = o.read_raw_record(data, hb)?;
    if tag != class {
        return Err("Referenced entity".into());
    }
    let c = o.read_common_non_entity_data(&mut r, tag);
    let at = usize::try_from(r.position_in_bits())?;
    let n = usize::try_from(r.read_bit_long())?;
    let after = usize::try_from(r.position_in_bits())?;
    r.check_error()?;
    if c.common.handle != h
        || !c.common.eed_raw.is_empty()
        || targets.contains(&c.owner_handle)
        || c.reactors.iter().any(|id| targets.contains(id))
        || c.xdictionary_handle.is_some_and(|id| targets.contains(&id))
        || c.has_ds_data
        || !(1..=MEMBERS).contains(&n)
        || r.handle_remaining_bits() / 8 <= n as i64
        || r.read_handle() != model
    {
        return Err("Invalid model draw order".into());
    }
    // Keys are data, even when they happen to equal a deleted object ID.
    // Only the corresponding entity in the handle stream identifies the pair.
    let mut cuts: Vec<(u64, usize, usize, usize, usize)> = Vec::with_capacity(targets.len());
    for _ in 0..n {
        let key = usize::try_from(r.position_in_bits())?;
        let link = data.len() * 8 - usize::try_from(r.handle_remaining_bits())?;
        r.read_main_handle();
        let id = r.read_handle();
        if targets.contains(&id) {
            if cuts.iter().any(|&(entry, ..)| entry == id) {
                return Err("Duplicate sort entry".into());
            }
            cuts.push((
                id,
                key,
                usize::try_from(r.position_in_bits())?,
                link,
                data.len() * 8 - usize::try_from(r.handle_remaining_bits())?,
            ));
        }
    }
    r.check_error()?;
    if cuts.is_empty()
        || !(0..8).contains(&r.handle_remaining_bits())
        || cuts.iter().any(|&(_, a, b, x, y)| {
            b <= a || y <= x || b > data.len() * 8 - hb as usize || x < data.len() * 8 - hb as usize
        })
    {
        return Err("Invalid sort pair".into());
    }
    if !erase {
        return Ok(None);
    }
    let mut patch = OwnerPatch::new(data);
    let count = n - cuts.len();
    let removed_key_bits = cuts.iter().map(|&(_, a, b, _, _)| b - a).sum();
    patch.member_count(o.dxf_version(), at, after, count, removed_key_bits)?;
    // Keys precede all pointers, including for non-adjacent frame entries.
    for &(_, a, b, _, _) in &cuts {
        patch.replace(a, b, &[])?;
    }
    let mut remaining = hb;
    for &(_, _, _, x, y) in &cuts {
        patch.replace(x, y, &[])?;
        remaining -= (y - x) as i64;
    }
    let updated = patch.finish()?;
    let doc = CadDocument::with_version(o.dxf_version());
    let mut writer = DwgObjectWriter::new(&doc)?;
    let start = writer.output().len();
    writer.register_raw_object(Handle::new(h), &updated, remaining);
    let encoded = writer.output()[start..].to_vec();
    let (bytes, bits) = version_frame(o.dxf_version(), &encoded, 0)?;
    check_record_links(bytes, bits, h, |id| targets.contains(&id))?;
    let (code, mut dst) = o.read_raw_record(bytes, bits)?;
    let (_, mut src) = o.read_raw_record(data, hb)?;
    o.read_common_non_entity_data(&mut src, tag);
    if code != tag
        || o.read_common_non_entity_data(&mut dst, code).common.handle != h
        || src.read_bit_long() != n as i32
        || dst.read_bit_long() != count as i32
        || src.read_handle() != model
        || dst.read_handle() != model
    {
        return Err("Reopened sort header mismatch".into());
    }
    for _ in 0..n {
        let key = src.read_main_handle();
        let id = src.read_handle();
        if !targets.contains(&id) && (dst.read_main_handle() != key || dst.read_handle() != id) {
            return Err("Reordered model entries".into());
        }
    }
    src.check_error()?;
    dst.check_error()?;
    if dst.handle_remaining_bits() != src.handle_remaining_bits()
        || dst.main_remaining_bits() != src.main_remaining_bits()
    {
        return Err("Draw order length mismatch".into());
    }
    Ok(Some(encoded))
}
