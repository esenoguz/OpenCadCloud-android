//! Private annotation blocks. The visible reference is in model space, while
//! the consecutive cloud and MTEXT handles belong to the block definition.
use crate::{
    box_note::encode_note, cloud_packet, ensure_draft_layer, read, simple_plan, verified, Result,
};
use acadrust::{
    entities::{AttachmentPoint, Insert, LwPolyline, MText},
    tables::BlockRecord,
    types::{Color, Handle, LineWeight, Vector2, Vector3},
    CadDocument, EntityType,
};
use std::io::Read;

pub(crate) const LAYER: &str = "OpenCadCloud-Markup";
const INVALID: &str = "Bulutlu not verisi doğrulanamadı.";
const BULGE: f64 = 0.414213562373095;

fn take<const N: usize>(input: &mut &[u8]) -> Result<[u8; N]> {
    let mut data = [0; N];
    input.read_exact(&mut data).map_err(|_| INVALID)?;
    Ok(data)
}

pub(crate) fn record(input: &mut &[u8]) -> Result<(LwPolyline, MText)> {
    let mut rect = [0.; 4];
    for n in &mut rect {
        *n = f64::from_le_bytes(take(input)?);
    }
    let [x, y, w, h] = rect;
    let [color] = take(input)?;
    let len = usize::from(u16::from_le_bytes(take(input)?));
    if ![x, y, w, h, x + w, y + h].iter().all(|n| n.abs() <= 1e8)
        || w <= 0.0
        || h <= 0.0
        || !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        || !(1..=2048).contains(&len)
    {
        return Err(INVALID.into());
    }
    let (bytes, rest) = input.split_at_checked(len).ok_or(INVALID)?;
    *input = rest;
    let raw = std::str::from_utf8(bytes).map_err(|_| INVALID)?;
    let (value, columns, rows) = encode_note(raw)?;
    let (columns, rows) = (columns as f64, rows as f64);
    let mut text = MText::with_value(value, Vector3::new(x + w * 0.5, y + h * 0.5, 0.0));
    text.dwg_x_direction = Some(Vector3::UNIT_X);
    text.attachment_point = AttachmentPoint::MiddleCenter;
    text.rectangle_width = w * 0.8;
    text.rectangle_height = Some(h * 0.8);
    text.height = (w * 0.8 / (columns * 1.2)).min(h * 0.8 / (rows * 1.8));
    if text.height <= 0.0 {
        return Err(INVALID.into());
    }
    text.extents_width = columns * text.height * 1.2;
    text.extents_height = rows * text.height * 1.8;

    // Match annotate.c, including its arithmetic on the descending sides.
    let mut cloud = LwPolyline::new();
    for side in 0..4 {
        for i in 0..8 {
            let t = i as f64 / 8.0;
            let point = match side {
                0 => Vector2::new(x + t * w, y),
                1 => Vector2::new(x + w, y + t * h),
                2 => Vector2::new(x + (1.0 - t) * w, y + h),
                _ => Vector2::new(x, y + (1.0 - t) * h),
            };
            cloud.add_point_with_bulge(point, BULGE);
        }
    }
    cloud.close();
    if (0..32).any(|i| cloud.vertices[i].location == cloud.vertices[(i + 1) % 32].location) {
        return Err(INVALID.into());
    }
    for common in [&mut cloud.common, &mut text.common] {
        common.layer = LAYER.into();
        common.color = Color::Index(color);
        common.line_weight = LineWeight::W1_00;
    }
    Ok((cloud, text))
}

fn add(doc: &mut CadDocument, epoch: u64, mut cloud: LwPolyline, mut text: MText) -> Result<()> {
    let owner = doc.allocate_handle();
    let begin = doc.allocate_handle();
    cloud.common.handle = doc.allocate_handle();
    text.common.handle = doc.allocate_handle();
    let name = format!("CGMARKUP_{:X}_T{epoch}", owner.value());
    let mut block = BlockRecord::new(&name);
    block.handle = owner;
    block.block_entity_handle = begin;
    block.block_end_handle = doc.allocate_handle();
    let mut insert = Insert::new(&name, Vector3::ZERO);
    insert.common.handle = doc.allocate_handle();
    insert.common.layer = LAYER.into();
    insert.common.color = Color::ByLayer;
    insert.common.line_weight = LineWeight::W1_00;
    block.insert_handles.push(insert.common.handle);
    block.insert_count_bytes.push(1);
    let layer = doc.layers.get(LAYER).ok_or(INVALID)?.handle;
    insert.common.layer_handle = Some(layer);
    for common in [&mut cloud.common, &mut text.common] {
        common.owner_handle = owner;
        common.layer_handle = Some(layer);
    }
    // add_entity routes members by owner handle. Register the definition
    // first and let the document populate its entity_handles exactly once.
    doc.block_records.add(block).map_err(|e| e.to_string())?;
    for item in [
        EntityType::LwPolyline(cloud),
        EntityType::MText(Box::new(text)),
        EntityType::Insert(insert),
    ] {
        doc.add_entity(item).map_err(|e| e.to_string())?;
    }
    Ok(())
}

fn change(doc: &mut CadDocument, op: u8, input: &mut &[u8]) -> Result<()> {
    let target = Handle::new(u64::from_le_bytes(take(input)?));
    let (reference, group) = cloud_packet::groups(doc, true)?
        .into_iter()
        .find(|(_, g)| g.cloud == target)
        .ok_or(INVALID)?;
    let Some(EntityType::Insert(insert)) = doc.get_entity(reference) else {
        return Err(INVALID.into());
    };
    let block = doc.block_records.get(&insert.block_name).ok_or(INVALID)?;
    let &[cloud, text] = block.entity_handles.as_slice() else {
        return Err(INVALID.into());
    };
    if block.handle != group.block || cloud != target || block.insert_handles != [reference] {
        return Err(INVALID.into());
    }
    if op == 2 {
        if !input.is_empty() {
            return Err(INVALID.into());
        }
        let name = block.name.clone();
        let begin = block.block_entity_handle;
        let end = block.block_end_handle;
        // The reader retains both structural markers outside entity_count().
        if !matches!(doc.get_entity(begin), Some(EntityType::Block(b)) if b.common.owner_handle == group.block)
            || !matches!(doc.get_entity(end), Some(EntityType::BlockEnd(b)) if b.common.owner_handle == group.block)
        {
            return Err(INVALID.into());
        }
        let count = doc.entity_count();
        if doc
            .remove_entities([reference, cloud, text, begin, end])
            .len()
            != 5
            || doc.entity_count() + 3 != count
            || doc.block_records.remove(&name).is_none()
        {
            return Err(INVALID.into());
        }
        return Ok(());
    }
    let (new_cloud, new_text) = record(input)?;
    let Some(EntityType::LwPolyline(old)) = doc.get_entity_mut(cloud) else {
        return Err(INVALID.into());
    };
    old.common.color = new_cloud.common.color;
    for (vertex, next) in old.vertices.iter_mut().zip(new_cloud.vertices) {
        vertex.location = next.location;
        vertex.bulge = next.bulge;
    }
    let Some(EntityType::MText(old)) = doc.get_entity_mut(text) else {
        return Err(INVALID.into());
    };
    old.common.color = new_text.common.color;
    old.value = new_text.value;
    old.insertion_point = new_text.insertion_point;
    old.height = new_text.height;
    old.rectangle_width = new_text.rectangle_width;
    old.rectangle_height = new_text.rectangle_height;
    old.extents_width = new_text.extents_width;
    old.extents_height = new_text.extents_height;
    Ok(())
}

pub(crate) fn apply(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    simple_plan::encode(bytes)?;
    let mut doc = read(bytes)?;
    apply_in(&mut doc, payload)?;
    let output = verified(&mut doc)?;
    simple_plan::encode(&output)?;
    Ok(output)
}

pub(crate) fn apply_in(doc: &mut CadDocument, mut payload: &[u8]) -> Result<()> {
    let [op] = take(&mut payload)?;
    match op {
        0 => {
            let count = usize::from(u16::from_le_bytes(take(&mut payload)?));
            let epoch = u64::from_le_bytes(take(&mut payload)?);
            if !(1..=256).contains(&count)
                || !(1..253_402_300_800).contains(&epoch)
                || !(36 * count..=2083 * count).contains(&payload.len())
                || doc.next_handle().max(doc.header.handle_seed)
                    >= i64::MAX as u64 - 6 * count as u64 - 1
            {
                return Err(INVALID.into());
            }
            ensure_draft_layer(doc, LAYER)?;
            doc.assign_table_entry_handles();
            for _ in 0..count {
                let (cloud, text) = record(&mut payload)?;
                add(doc, epoch, cloud, text)?;
            }
        }
        1 | 2 => change(doc, op, &mut payload)?,
        _ => return Err(INVALID.into()),
    }
    if !payload.is_empty() {
        return Err(INVALID.into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn append_record(out: &mut Vec<u8>, x: f64, color: u8, value: &str) {
        for n in [x, 10., 80., 40.] {
            out.extend_from_slice(&n.to_le_bytes());
        }
        out.push(color);
        out.extend_from_slice(&(value.len() as u16).to_le_bytes());
        out.extend_from_slice(value.as_bytes());
    }

    fn batch() -> Vec<u8> {
        let mut input = vec![0, 2, 0];
        input.extend_from_slice(&1_800_000_000u64.to_le_bytes());
        append_record(&mut input, 10., 30, "İlk\nÖlçü🙂");
        append_record(&mut input, 110., 7, "Son");
        input
    }

    fn request(op: u8, handle: Handle) -> Vec<u8> {
        let mut input = vec![op];
        input.extend_from_slice(&handle.value().to_le_bytes());
        input
    }

    #[test]
    fn mixed_plan_can_reopen_all_eight_layers_and_reject_damaged_clouds() -> Result<()> {
        let data = apply(&crate::sample()?, &batch())?;
        let original = cloud_packet::groups(&read(&data)?, true)?;
        let data = crate::draft_line(&data, [10., 30., 55., 60.], 3)?;
        let data = crate::pen::batch(&data, b"1 0 1 0 1 2 10 10 110 110\nPEN 30")?;
        let mut boxes = vec![1, 0];
        append_record(&mut boxes, 15., 4, "Kutu");
        let data = crate::box_note::append(&data, &boxes)?;
        let mut doc = read(&data)?;
        assert_eq!(doc.layers.len(), 8);
        assert_eq!(cloud_packet::groups(&doc, true)?, original);
        assert_eq!(crate::box_packet::pairs(&doc)?.len(), 1);
        let group = original.values().next().unwrap();
        let Some(EntityType::LwPolyline(p)) = doc.get_entity_mut(group.cloud) else {
            panic!()
        };
        p.vertices[9].bulge = 0.;
        assert!(cloud_packet::groups(&doc, true).is_err());
        let mut doc = read(&data)?;
        let name = doc
            .block_records
            .iter()
            .find(|b| b.handle == group.block)
            .unwrap()
            .name
            .clone();
        doc.block_records
            .get_mut(&name)
            .unwrap()
            .insert_handles
            .clear();
        assert!(cloud_packet::groups(&doc, true).is_err());
        Ok(())
    }

    #[test]
    fn groups_keep_native_ownership_layout_and_marker_order() {
        let bytes = apply(&crate::blank().unwrap(), &batch()).unwrap();
        let doc = read(&bytes).unwrap();
        assert_eq!(doc.entity_count(), 6);
        assert_eq!(doc.model_space_entities().count(), 2);
        let Some(EntityType::Insert(i)) = doc.model_space_entities().next() else {
            panic!("missing reference")
        };
        let b = doc.block_records.get(&i.block_name).unwrap();
        assert_eq!(
            b.name,
            format!("CGMARKUP_{:X}_T1800000000", b.handle.value())
        );
        assert_eq!(b.insert_handles, [i.common.handle]);
        assert_eq!(i.insert_point, Vector3::ZERO);
        let Some(EntityType::LwPolyline(p)) = doc.get_entity(b.entity_handles[0]) else {
            panic!("missing cloud")
        };
        assert_eq!(p.common.owner_handle, b.handle);
        assert!(
            p.is_closed && p.vertices.len() == 32 && p.vertices.iter().all(|v| v.bulge == BULGE)
        );
        assert_eq!(p.vertices[0].location, Vector2::new(10., 10.));
        assert_eq!(p.vertices[8].location, Vector2::new(90., 10.));
        assert_eq!(p.vertices[16].location, Vector2::new(90., 50.));
        assert_eq!(p.vertices[24].location, Vector2::new(10., 50.));
        let Some(EntityType::MText(t)) = doc.get_entity(b.entity_handles[1]) else {
            panic!("missing note")
        };
        assert_eq!(t.common.handle.value(), p.common.handle.value() + 1);
        assert_eq!(t.insertion_point, Vector3::new(50., 30., 0.));
        assert_eq!(t.value, encode_note("İlk\nÖlçü🙂").unwrap().0);
        assert_eq!(t.common.color, Color::Index(30));
        assert_eq!(t.common.line_weight, LineWeight::W1_00);
    }

    #[test]
    fn edit_preserves_group_and_delete_removes_only_its_definition() {
        let bytes = apply(&crate::sample().unwrap(), &batch()).unwrap();
        let doc = read(&bytes).unwrap();
        let mut groups = cloud_packet::groups(&doc, true).unwrap();
        let reference = *groups.keys().min().unwrap();
        let target = groups.remove(&reference).unwrap();
        let mut update = request(1, target.cloud);
        append_record(&mut update, 300., 110, "Değişti");
        let edited = apply(&bytes, &update).unwrap();
        let doc = read(&edited).unwrap();
        let mut updated = cloud_packet::groups(&doc, true).unwrap();
        let current = updated.remove(&reference).unwrap();
        assert_eq!(current.cloud, target.cloud);
        assert_eq!(current.block, target.block);
        assert_ne!(current.data, target.data);
        assert!(updated == groups);
        let deleted = apply(&edited, &request(2, target.cloud)).unwrap();
        let doc = read(&deleted).unwrap();
        assert!(doc.get_entity(reference).is_none() && doc.get_entity(target.cloud).is_none());
        assert!(!doc.block_records.iter().any(|b| b.handle == target.block));
        let line = crate::draft_line(&deleted, [1., 2., 3., 4.], 7).unwrap();
        assert!(cloud_packet::groups(&read(&line).unwrap(), true).unwrap() == groups);
    }

    #[test]
    fn rejects_wrong_target_and_invalid_or_incomplete_packet() {
        let bytes = apply(&crate::blank().unwrap(), &batch()).unwrap();
        let doc = read(&bytes).unwrap();
        let groups = cloud_packet::groups(&doc, true).unwrap();
        let (&reference, group) = groups.iter().next().unwrap();
        for wrong in [reference, group.block, Handle::new(group.cloud.value() + 1)] {
            assert!(apply(&bytes, &request(2, wrong)).is_err());
        }
        let mut extra = request(2, group.cloud);
        extra.push(0);
        assert!(apply(&bytes, &extra).is_err());
        let mut bad = batch();
        bad.pop();
        assert!(apply(&bytes, &bad).is_err());
        let mut bad = request(1, group.cloud);
        append_record(&mut bad, f64::NAN, 30, "A");
        assert!(apply(&bytes, &bad).is_err());
    }
}
