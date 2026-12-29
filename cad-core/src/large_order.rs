//! Optional draw order for a single indexed definition. Never change the
//! ownership sequence used for edits or allocate expanded INSERT geometry.
use crate::large_drawing::{Block, Drawing};
use std::collections::HashMap;

pub(super) fn indices(d: &Drawing, owner: u64, block: &Block) -> Option<Vec<u32>> {
    let offset = block.order_record?;
    if offset == usize::MAX || block.members.len() < 2 {
        return None;
    }
    let o = &d.objects;
    let (tag, mut r) = o.read_record_at(offset).ok()?;
    o.read_common_non_entity_data(&mut r, tag);
    let n = usize::try_from(r.read_bit_long()).ok()?;
    if n == 0
        || n > block.members.len()
        || r.read_handle() != owner
        || r.handle_remaining_bits() / 8 < n as i64
        || r.main_remaining_bits() / 8 < n as i64
    {
        return None;
    }
    // Most entries in a full model table use the entity handle itself.
    let mut overrides = HashMap::new();
    for _ in 0..n {
        let key = r.read_main_handle();
        let entity = r.read_handle();
        if key == 0 || entity == 0 {
            return None;
        }
        if key != entity && overrides.insert(entity, key).is_some() {
            return None;
        }
    }
    r.check_error().ok()?;
    if !(0..8).contains(&r.handle_remaining_bits()) {
        return None;
    }
    let keys: std::borrow::Cow<'_, [u64]> = if overrides.is_empty() {
        std::borrow::Cow::Borrowed(&block.members)
    } else {
        block
            .members
            .iter()
            .map(|id| overrides.get(id).copied().unwrap_or(*id))
            .collect()
    };
    drop(overrides);
    if keys.is_sorted() {
        return None;
    }
    let mut indices: Vec<u32> = (0..keys.len() as u32).collect();
    // Match stable ordering on equal keys without a second sorting buffer.
    indices.sort_unstable_by_key(|&i| (keys[i as usize], i));
    Some(indices)
}

#[cfg(test)]
#[test]
#[ignore = "Reads a local model with an explicit paint order when requested"]
fn indexed_model_order() -> Result<(), Box<dyn std::error::Error>> {
    let file = std::fs::File::open(std::env::var_os("OCC_ORDER_MODEL").ok_or("No source")?)?;
    let d = Drawing::open(file)?;
    let model = &d.blocks[&d.model];
    let offset = model.order_record.ok_or("No model order")?;
    let (tag, mut r) = d.objects.read_record_at(offset)?;
    d.objects.read_common_non_entity_data(&mut r, tag);
    let n = r.read_bit_long();
    println!("Members {} entries {n}", model.members.len());
    let start = std::time::Instant::now();
    let sorted = indices(&d, d.model, model).ok_or("No changed order")?;
    let changed = sorted
        .iter()
        .enumerate()
        .filter(|(i, p)| *i != **p as usize)
        .count();
    println!("Changed positions {changed} in {:?}", start.elapsed());
    assert_eq!(sorted.len(), model.members.len());
    assert!(changed > 0);
    let packet = super::encode(&d)?;
    println!("Encoded {} bytes", packet.len());
    Ok(())
}
