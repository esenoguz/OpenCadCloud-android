use super::*;
use acadrust::{
    io::dwg::dwg_stream_writers::header_writer::write_header, tables::Layer, DwgWriter,
};

// Extend the generated order table as an external editor would after
// adding the annotations. Leave the original pairs as unrelated controls.
fn order_entries(data: &[u8], id: u64) -> Result<Vec<(u64, u64)>> {
    use acadrust::io::dwg::dwg_stream_readers::object_reader::objects;
    let d = Drawing::open(Cursor::new(data))?;
    let o = &d.objects;
    let (tag, mut r) = o.read_record_at(o.offset_for(id).ok_or("No order record")? as usize)?;
    assert_eq!(o.read_common_non_entity_data(&mut r, tag).common.handle, id);
    let order = objects::read_sort_entities_table(&mut r);
    r.check_error()?;
    assert_eq!(order.block_owner_handle, d.model);
    Ok(order
        .entries
        .into_iter()
        .map(|entry| (entry.entity_handle, entry.sort_handle))
        .collect())
}

fn extend_order(bytes: &[u8], ids: &[u64]) -> Result<(Vec<u8>, u64)> {
    let mut parts = open_parts(bytes)?;
    let class = sort_class(&parts).ok_or("Use a sorted layers fixture")?;
    let mut map = read_handles(&parts.data[HANDLES])?;
    let objects = parts.data.get_mut(OBJECTS).unwrap();
    let reader = DwgObjectReader::new(Vec::new(), parts.version, HashMap::new())?;
    for (&id, &off) in &map {
        let (raw, hb) = frame(objects, off)?;
        let (tag, mut r) = reader.read_raw_record(raw, hb)?;
        if tag != class {
            continue;
        }
        assert_eq!(
            reader
                .read_common_non_entity_data(&mut r, tag)
                .common
                .handle,
            id
        );
        let start = r.position_in_bits() as usize;
        let count = r.read_bit_long() as usize;
        let end = r.position_in_bits() as usize;
        r.read_handle();
        let pointers = raw.len() * 8 - r.handle_remaining_bits() as usize;
        let mut keys = Vec::new();
        let mut links = Vec::new();
        for &target in ids {
            keys.extend(wide_handle_bits(0, target)?);
            links.extend(wide_handle_bits(0x40, target)?);
        }
        let mut patch = OwnerPatch::new(raw);
        patch.count(start, end, count + ids.len())?;
        patch.replace(end, end, &keys)?;
        patch.replace(pointers, pointers, &links)?;
        let doc = CadDocument::with_version(parts.version);
        let mut writer = DwgObjectWriter::new(&doc)?;
        let at = writer.output().len();
        writer.register_raw_object(Handle::new(id), &patch.finish()?, hb + links.len() as i64);
        let offset = objects.len();
        objects.extend_from_slice(&writer.output()[at..]);
        map.insert(id, offset as i64);
        return Ok((repack(parts, map)?.0, id));
    }
    Err("Missing generated order table".into())
}

#[test]
fn group_layer_after_clayer_change() -> Result<()> {
    let fixture = std::env::var_os("OCC_GROUP_LAYER_FIXTURE");
    let source = if fixture.is_some() {
        // The generated large_append layers fixture includes a second editable layer.
        let generated = std::env::var_os("OCC_GENERATED_LAYERS")
            .ok_or("Set OCC_GENERATED_LAYERS to the large_append layers output")?;
        std::fs::read(generated)?
    } else {
        let mut doc = CadDocument::with_version(DxfVersion::AC1027);
        doc.layers.add(Layer::new("Ölçü-35"))?;
        use acadrust::{
            entities::Line,
            objects::{ObjectType, SortEntitiesTable},
        };
        let line = doc.add_entity(EntityType::Line(Line::from_coords(1., 1., 0., 2., 2., 0.)))?;
        let model = doc.block_records.get("*Model_Space").unwrap().handle;
        let mut table = SortEntitiesTable::for_block(model);
        table.handle = doc.allocate_handle();
        table.owner_handle = doc.ensure_extension_dictionary(model);
        table.add_entry(line, line);
        let Some(ObjectType::Dictionary(dict)) = doc.objects.get_mut(&table.owner_handle) else {
            panic!()
        };
        dict.insert("ACAD_SORTENTS", table.handle);
        doc.objects
            .insert(table.handle, ObjectType::SortEntitiesTable(table));
        DwgWriter::write_to_vec(&doc)?
    };
    let mut cloud = vec![0, 1, 0];
    cloud.extend(1800000000u64.to_le_bytes());
    for x in [-4f64, 0.25, 3., 1.25] {
        cloud.extend(x.to_le_bytes());
    }
    cloud.extend([3, 3, 0]);
    cloud.extend(b"ABC");
    let mut dim = vec![0; 9];
    dim.push(30);
    dim.extend(b"3 0 0.15 3 -2 0 2 0 0 -1\n");
    let mut table = vec![0; 9];
    table.push(7);
    table.extend(b"7 0 0.12 2 -3.5 2.75 12.34567 -6\n");
    let source = append_pens(&source, b"3 0 1 0 1 2 -3 -1.5 3 -1.5\nPEN 70")?;
    let source = append_table(&source, &table)?;
    let bytes = append_dimension(&append_clouds(&source, &cloud)?, &dim)?;
    let d = Drawing::open(Cursor::new(&bytes))?;
    let original = d.current_layer;
    let mut parts = open_parts(&bytes)?;
    let mut vars = read_header(&parts.data[HEADER], parts.version, parts.maintenance)?;
    let other = d
        .layer_ids
        .iter()
        .copied()
        .find(|&id| {
            crate::large_pen::editable_layer(&d, id)
                .ok()
                .flatten()
                .as_deref()
                == Some("Ölçü-35")
        })
        .ok_or("Missing second layer")?;
    assert_ne!(original, other);
    vars.current_layer_handle = Handle::new(other);
    parts.data.insert(
        HEADER.into(),
        write_header(parts.version, &vars, parts.maintenance),
    );
    let bytes = parts.repack_bounded(LOGICAL)?.0;
    let inspect = |data: &[u8]| -> Result<(u64, u64, u64)> {
        let d = Drawing::open(Cursor::new(data))?;
        assert_eq!(d.current_layer, other);
        let get = |bytes: Vec<u8>, kind: Option<i32>| -> Result<u64> {
            let rows: Vec<serde_json::Value> = serde_json::from_slice(&bytes)?;
            let item = rows
                .iter()
                .find(|v| match kind {
                    Some(k) => v["kind"] == k,
                    None => v["mtext"] == false,
                })
                .ok_or("Missing annotation")?;
            assert_eq!(item["layerHandle"], original.to_string());
            Ok(u64::from_str_radix(item["handle"].as_str().unwrap(), 16)?)
        };
        Ok((
            get(crate::large_note::catalog(&d)?, None)?,
            get(crate::large_draft::catalog(&d)?, Some(3))?,
            get(crate::large_table::catalog(&d)?, Some(7))?,
        ))
    };
    let (a, b, c) = inspect(&bytes)?;
    let pens = |data: &[u8]| -> Result<Vec<serde_json::Value>> {
        let d = Drawing::open(Cursor::new(data))?;
        Ok(serde_json::from_slice(&crate::large_pen::catalog(&d)?)?)
    };
    let saved_pens = pens(&bytes)?;
    assert_eq!(saved_pens.len(), 1);
    let pen = saved_pens[0]["handle"].as_u64().unwrap();
    let ordered = [b, pen, c, a + 3];
    let (bytes, order_id) = extend_order(&bytes, &ordered)?;
    let mut expected = order_entries(&bytes, order_id)?;
    assert!(expected.len() > ordered.len());
    assert!(expected
        .iter()
        .copied()
        .take(4)
        .eq(ordered.map(|id| (id, id))));
    let remove = format!("3 {pen} 1 0 1 2 -3 -1.5 3 -1.5\nERASE_PEN");
    let piece = format!("3 0 1 0 1 2 -3 -1.5 -1 -1.5\nPEN 70 FROM_PEN {pen}");
    assert!(append_pens(&bytes, piece.as_bytes()).is_err());
    let mixed=format!("{remove}\n{piece}\n1 0 1 0 1 2 -4 1 -3 1\nPEN 30\n3 0 1 0 1 2 1 -1.5 3 -1.5\nPEN 70 FROM_PEN {pen}");
    let split = append_pens(&bytes, mixed.as_bytes())?;
    expected.retain(|&(h, _)| h != pen);
    assert_eq!(order_entries(&split, order_id)?, expected);
    let records = pens(&split)?;
    assert_eq!(records.len(), 3);
    for row in records {
        assert_ne!(row["handle"], pen);
        assert_eq!(
            row["layerHandle"],
            if row["color"] == 3 { original } else { other }.to_string()
        );
    }
    let bytes_for_table = split;
    let command = |op: u8, id: u64, body: &[u8]| {
        let mut cmd = vec![op];
        cmd.extend(id.to_le_bytes());
        cmd.extend(body);
        cmd
    };
    *cloud.last_mut().unwrap() = b'D';
    let (invalid, _) = extend_order(&bytes_for_table, &[a])?;
    assert!(change_cloud(&invalid, &command(1, a, &cloud[11..])).is_err());
    let changed = change_cloud(&bytes_for_table, &command(1, a, &cloud[11..]))?;
    dim[9] = 4;
    let changed = change_dimension(&changed, &command(1, b, &dim[9..]))?;
    let mut xyz = vec![7];
    xyz.extend(b"7 1 0.12 3 -3.5 2.75 12.34567 -6 42 81\n- -5.5");
    let changed = change_table(&changed, &command(1, c, &xyz))?;
    assert_eq!(inspect(&changed)?, (a, b, c));
    assert_eq!(order_entries(&changed, order_id)?, expected);
    let removed = change_cloud(&changed, &command(2, a, &[]))?;
    let removed = change_dimension(&removed, &command(2, b, &[4]))?;
    let removed = change_table(&removed, &command(2, c, &[7]))?;
    expected.drain(..3);
    assert_eq!(order_entries(&removed, order_id)?, expected);
    let d = Drawing::open(Cursor::new(removed))?;
    assert_eq!(d.current_layer, other);
    assert_eq!(crate::large_table::catalog(&d)?, b"[]");
    if let Some(saved) = std::env::var_os("OCC_GROUP_TABLE_DELETE") {
        let tablet = std::fs::read(saved)?;
        let mut expected = order_entries(&bytes, order_id)?;
        expected.retain(|&(handle, _)| handle != c);
        assert_eq!(order_entries(&tablet, order_id)?, expected);
        let d = Drawing::open(Cursor::new(&tablet))?;
        assert_eq!(d.current_layer, other);
        assert!(d.objects.offset_for(c).is_none());
        assert_eq!(crate::large_table::catalog(&d)?, b"[]");
        assert!(crate::large_cloud::candidate(&d, a + 3)?.is_some());
        assert!(crate::large_dimension::candidate(&d, b)?.is_some());
        assert_eq!(pens(&tablet)?, saved_pens);
        println!(
            "Deleted table {c:X}, retained {} ordered entries",
            expected.len()
        );
    } else if let Some(output) = fixture {
        use std::io::Write;
        std::fs::File::create_new(output)?.write_all(&bytes)?;
    }
    Ok(())
}


#[test]
fn indexed_legacy_erase_keeps_other_order_keys() -> Result<()> {
    use acadrust::objects::{ObjectType, SortEntitiesTable};
    for version in [DxfVersion::AC1018, DxfVersion::AC1021] {
        let mut doc = CadDocument::with_version(version);
        let line = doc.add_entity(line_entity([1., 2., 3., 4.], 3)?)?;
        crate::pen::apply_batch(&mut doc, b"1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30")?;
        let pen = doc.model_space_entities().last().unwrap().common().handle;
        let model = doc.block_records.get("*Model_Space").unwrap().handle;
        let mut table = SortEntitiesTable::for_block(model);
        let order = doc.allocate_handle();
        table.handle = order;
        table.owner_handle = doc.ensure_extension_dictionary(model);
        table.add_entry(pen, line);
        table.add_entry(line, pen);
        let Some(ObjectType::Dictionary(dict)) = doc.objects.get_mut(&table.owner_handle) else {
            panic!()
        };
        dict.insert("ACAD_SORTENTS", order);
        doc.objects.insert(order, ObjectType::SortEntitiesTable(table));
        let original = DwgWriter::write_to_vec(&doc)?;
        let entries = order_entries(&original, order.value())?;
        assert_eq!(entries.len(), 2);
        let erase = format!("1 {} 1 0 1 3 10 20 30 40 50 60\nERASE_PEN", pen.value());
        let erased = append_pens(&original, erase.as_bytes())?;
        assert_eq!(order_entries(&erased, order.value())?, vec![(line.value(), pen.value())]);
    }
    Ok(())
}


#[test]
fn indexed_legacy_groups() -> Result<()> {
    let versions = if std::env::var_os("OCC_R2000_ONLY").is_some() {
        &[DxfVersion::AC1015][..]
    } else { &[DxfVersion::AC1015, DxfVersion::AC1018, DxfVersion::AC1021][..] };
    for &version in versions {
        let mut doc = CadDocument::with_version(version);
        doc.add_entity(line_entity([-5., -1., 5., -1.], 3)?)?;
        let root = std::env::var_os("OCC_LEGACY_GROUPS").map(std::path::PathBuf::from);
        let src = if let Some(dir) = &root {
            let path = dir.join(format!("{version:?}-source.dwg"));
            std::fs::read(path)?
        } else { DwgWriter::write_to_vec(&doc)? };
        let mut cloud = vec![0, 1, 0];
        cloud.extend(1800000000u64.to_le_bytes());
        for x in [-4f64, 6.125, 9., 3.123456789] { cloud.extend(x.to_le_bytes()); }
        cloud.extend([3, 4, 0]);
        cloud.extend(b"Test");
        let mut dim = vec![0; 9];
        dim.push(30);
        dim.extend(b"3 0 0.35 3 -2 0 2 0 0 -1\n");
        let mut table = vec![0; 9];
        table.push(7);
        table.extend(b"7 0 0.25 2 -3.5 4.75 12.34567 -6\n");
        let one = append_clouds(&src, &cloud).map_err(|e| format!("{version:?} cloud add {e}"))?;
        let two = append_dimension(&one, &dim).map_err(|e| format!("{version:?} dimension add {e}"))?;
        let all = append_table(&two, &table).map_err(|e| format!("{version:?} table add {e}"))?;
        let d = Drawing::open(Cursor::new(&all))?;
        let get = |bytes: Vec<u8>, kind: Option<i32>| -> Result<u64> {
            let rows: Vec<serde_json::Value> = serde_json::from_slice(&bytes)?;
            let item = rows.iter().find(|v| match kind {
                Some(k) => v["kind"] == k,
                None => v["mtext"] == false,
            }).ok_or_else(|| format!("{version:?} missing {kind:?}"))?;
            Ok(u64::from_str_radix(item["handle"].as_str().unwrap(), 16)?)
        };
        let a = get(crate::large_note::catalog(&d)?, None)?;
        let b = get(crate::large_draft::catalog(&d)?, Some(3))?;
        let c = get(crate::large_table::catalog(&d)?, Some(7))?;
        let command = |op: u8, id: u64, body: &[u8]| {
            let mut cmd = vec![op];
            cmd.extend(id.to_le_bytes());
            cmd.extend(body);
            cmd
        };
        drop(d);
        cloud.truncate(44);
        let value = "Ölçü ŞĞİ";
        cloud.extend((value.len() as u16).to_le_bytes());
        cloud.extend(value.as_bytes());
        let changed = change_cloud(&all, &command(1, a, &cloud[11..])).map_err(|e| format!("{version:?} cloud edit {e}"))?;
        dim[9] = 4;
        let changed = change_dimension(&changed, &command(1, b, &dim[9..])).map_err(|e| format!("{version:?} dimension edit {e}"))?;
        let mut xyz = vec![7];
        xyz.extend(b"7 1 0.25 3 -3.5 4.75 12.34567 -6 42 81\n- -5.5");
        let changed = change_table(&changed, &command(1, c, &xyz)).map_err(|e| format!("{version:?} table edit {e}"))?;
        let d = Drawing::open(Cursor::new(&changed))?;
        assert_eq!(get(crate::large_table::catalog(&d)?, Some(7))?, c);
        let row = crate::large_cloud::candidate(&d, a+3)?.unwrap().0;
        assert_eq!(row["note"], crate::box_note::encode_note(value)?.0);
        assert_eq!(crate::large_dimension::candidate(&d,b)?.unwrap().0["color"], 4);
        drop(d);
        let removed = change_cloud(&changed, &command(2,a,&[]))?;
        let removed = change_dimension(&removed, &command(2,b,&[4]))?;
        let removed = change_table(&removed, &command(2,c,&[7]))?;
        let d = Drawing::open(Cursor::new(&removed))?;
        let original = Drawing::open(Cursor::new(&src))?;
        assert_eq!(d.blocks[&d.model].members, original.blocks[&original.model].members);
        if let Some(dir) = &root {
            use std::io::Write;
            std::fs::File::create_new(dir.join(format!("{version:?}-groups.dwg")))?.write_all(&all)?;
        }
    }
    Ok(())
}
