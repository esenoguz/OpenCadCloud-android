//! R2000 through R2007 objects have an inline bit offset and no separate handle-size prefix.
//! Import only proven draft, layer and owner changes from the ACadRust donor.
use super::*;

pub(super) fn raw(data: &[u8], offset: i64) -> Result<&[u8]> {
    let bytes = data
        .get(usize::try_from(offset)?..)
        .ok_or("Bad legacy offset")?;
    let (prefix, length) = record_size(bytes)?;
    let end = prefix + length;
    let full = bytes.get(..end + 2).ok_or("Short legacy object")?;
    if crc16(0xc0c1, &full[..end]).to_le_bytes() != full[end..] {
        return Err("legacy object CRC".into());
    }
    Ok(full)
}

pub(super) fn bits(record: &[u8]) -> Result<(Vec<u8>, usize)> {
    let (prefix, length) = record_size(record)?;
    let stream: Vec<u8> = record[prefix..prefix + length]
        .iter()
        .flat_map(|b| (0..8).rev().map(move |i| (b >> i) & 1))
        .collect();
    // The object type is a BITSHORT, including extended class numbers.
    let at = match stream.get(..2) {
        Some([0, 0]) => 18,
        Some([0, 1]) => 10,
        Some([1, _]) => 2,
        _ => return Err("Missing legacy type".into()),
    };
    let mut base = 0;
    for (i, chunk) in stream
        .get(at..at + 32)
        .ok_or("Missing legacy handle offset")?
        .chunks_exact(8)
        .enumerate()
    {
        base |= chunk.iter().fold(0usize, |v, &bit| v * 2 + bit as usize) << (8 * i);
    }
    if !(at + 32..=stream.len()).contains(&base) {
        return Err("Invalid legacy offset".into());
    }
    Ok((stream, base))
}

// Qualify the standard one-byte owner handles and fixed-width BITLONG counts.
// Check both lists and every other bit except unused final padding.
pub(super) fn prove(
    version: DxfVersion,
    before: &[u8],
    after: &[u8],
    ids: &[u64],
    updated: &[u64],
    model: bool,
) -> Result<()> {
    let (mut a, base) = bits(before)?;
    let (b, next) = bits(after)?;
    // R2007 stores the model name in a separate Unicode stream.
    let model_count = if version == DxfVersion::AC1021 {
        70
    } else {
        178
    };
    let (at, prefix, tail, code) = if version == DxfVersion::AC1015 {
        (62, 16, 0, 0x21)
    } else if model {
        (model_count, 40, 32, 0x31)
    } else {
        (63, 8, 0, 0x21)
    };
    let old = owner_count(ids.len(), code)?;
    let new = owner_count(updated.len(), code)?;
    if old.len() != new.len()
        || base != next
        || at + old.len() > base
        || a[at..at + old.len()] != old
    {
        return Err("legacy owner layout".into());
    }
    a[at..at + old.len()].copy_from_slice(&new);
    let start = base + prefix;
    let mut pos = start;
    for &id in ids {
        let encoded = handle_bits(code, id)?;
        if a.get(pos..pos + encoded.len()) != Some(encoded.as_slice()) {
            return Err("legacy owner handles".into());
        }
        pos += encoded.len();
    }
    let padding = a
        .len()
        .checked_sub(pos + tail)
        .ok_or("Short legacy owner")?;
    if padding > 7 {
        return Err("legacy owner trailer".into());
    }
    let mut handles = Vec::new();
    for &id in updated {
        handles.extend(handle_bits(code, id)?);
    }
    a.splice(start..pos, handles);
    if a.len() != b.len() || a[..a.len() - padding] != b[..b.len() - padding] {
        return Err("Unexpected legacy owner change".into());
    }
    Ok(())
}

pub(super) fn rewrite(
    mut src: Sections,
    donor: Sections,
    model: u64,
    control: u64,
    members: &[u64],
    new: &[u64],
    layers: &[u64],
    existing: Option<u64>,
    blocks: Option<&markup::BlockDelta>,
) -> Result<Vec<u8>> {
    let mut map = read_handles(&src.data[HANDLES])?;
    let other = read_handles(&donor.data[HANDLES])?;
    let first = read_header(&src.data[HEADER], src.version, src.maintenance)?.handle_seed;
    let Allocation {
        next,
        layer_id: layer,
        retained,
        removed,
    } = allocate_members(first, members, new, existing, blocks)?;
    let limit = if blocks.is_some() {
        MAX_RECORDS
    } else {
        MAX_DIRECT_RECORDS
    };
    if members
        .iter()
        .collect::<std::collections::HashSet<_>>()
        .len()
        != members.len()
        || new.len() > MAX_MEMBERS
        || map.len() > limit
        || other.len() > limit
        || !(first..next).all(|id| other.contains_key(&id))
        || removed
            .iter()
            .any(|id| other.contains_key(id) || !map.contains_key(id))
        || removed
            .iter()
            .collect::<std::collections::HashSet<_>>()
            .len()
            != removed.len()
        || new.iter().any(|id| !other.contains_key(id))
        || map
            .keys()
            .any(|&id| id >= first || (!other.contains_key(&id) && !removed.contains(&id)))
        || !members.iter().chain(layers).all(|id| map.contains_key(id))
        || !map.contains_key(&model)
        || !map.contains_key(&control)
        || model == control
        || existing.is_some_and(|id| !layers.contains(&id))
        || src.code_page != donor.code_page
        || write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0)
            != src.data[HANDLES]
    {
        return Err("Invalid legacy draft allocation".into());
    }
    for &offset in map.values() {
        raw(&src.data[OBJECTS], offset)?;
    }
    let generated = |id| {
        raw(
            &donor.data[OBJECTS],
            *other.get(&id).ok_or("Missing donor record")?,
        )
    };
    let mut ids: Vec<_> = (first..next).collect();
    let replaced = blocks.and_then(|d| d.replaced());
    if let Some(delta) = blocks {
        let offset = *map
            .get(&delta.control)
            .ok_or("Missing legacy block control")?;
        delta.prove(
            src.version,
            raw(&src.data[OBJECTS], offset)?,
            generated(delta.control)?,
        )?;
        ids.push(delta.control);
        if let Some(id) = replaced {
            if !members.contains(&id) || !new.contains(&id) {
                return Err("Lost picture owner".into());
            }
            ids.push(id);
        }
        for &marker in &delta.renumber {
            if !map.contains_key(&marker) || removed.contains(&marker) {
                return Err("Missing block marker".into());
            }
            ids.push(marker);
        }
    }
    if src.version == DxfVersion::AC1015 {
        for (i, &id) in new
            .iter()
            .enumerate()
            .filter(|&(i, &id)| i >= retained || Some(id) == replaced)
        {
            r2000::check_entity(generated(id)?, id, new, i)?;
        }
        r2000::chain(&mut src, &mut map, model, members, new)?;
        r2000::metadata(
            &mut src,
            map.len() - removed.len() + (next - first) as usize,
            first,
            next,
        )?;
    } else {
        prove(
            src.version,
            raw(&src.data[OBJECTS], map[&model])?,
            generated(model)?,
            members,
            new,
            true,
        )?;
        ids.push(model);
    }
    if existing.is_none() {
        let mut updated = layers.to_vec();
        updated.push(layer);
        prove(
            src.version,
            raw(&src.data[OBJECTS], map[&control])?,
            generated(control)?,
            layers,
            &updated,
            false,
        )?;
        ids.push(control);
    }
    for id in &removed {
        map.remove(id);
    }
    if !removed.is_empty() {
        for (&id, &offset) in &map {
            if id != model && !blocks.is_some_and(|d| d.control == id) {
                let record = if replaced == Some(id) {
                    generated(id)?
                } else {
                    raw(&src.data[OBJECTS], offset)?
                };
                changes::check_record_links(bits(record)?, id, &removed)?;
            }
        }
    }
    let objects = src.data.get_mut(OBJECTS).ok_or("Missing objects")?;
    for id in ids {
        let bytes = generated(id)?;
        map.insert(id, objects.len() as i64);
        objects.extend_from_slice(bytes);
    }
    let handles = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if read_handles(&handles)? != map {
        return Err("Invalid legacy handle map".into());
    }
    src.data.insert(HANDLES.into(), handles);
    if first != next {
        let header = seed_patch(&src.data[HEADER], src.version, src.maintenance, next)?;
        src.data.insert(HEADER.into(), header);
    }
    src.repack()
}

#[test]
#[ignore = "requires an AC1015 fixture"]
fn r2000_draft_preserves_source_records() -> Result<()> {
    let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
    let src = std::fs::read(root.join("AC1015-ellipses.dwg"))?;
    let mut bad = src.clone();
    bad[44] ^= 1;
    assert!(Sections::extract(&bad).is_err());
    let mut sections = Sections::extract(&src)?;
    let map = read_handles(&sections.data[HANDLES])?;
    let tail = map[&0x4c];
    let raw = raw(&sections.data[OBJECTS], tail)?;
    assert!(r2000::check_entity(raw, 0x4c, &[0x4a, 0x4c], 1).is_err());
    sections.data.get_mut(OBJECTS).unwrap()[tail as usize + 3] ^= 1;
    assert!(line(&sections.repack()?, [0., 0., 3., 4.], 1).is_err());
    draft_cycle(src, "R2000_RESULT")
}

#[test]
#[ignore = "requires an AC1018 fixture"]
fn r2004_draft_preserves_source_records() -> Result<()> {
    let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
    draft_cycle(
        std::fs::read(root.join("AC1018-ellipses.dwg"))?,
        "R2004_RESULT",
    )
}

#[cfg(test)]
fn unicode_sample() -> Result<Vec<u8>> {
    let mut doc = acadrust::CadDocument::with_version(DxfVersion::AC1021);
    doc.layers
        .add(acadrust::tables::Layer::new("Ölçü"))
        .map_err(|e| e.to_string())?;
    let mut line = Line::from_coords(10., 20., 0., 100., 20., 0.);
    line.common.layer = "Ölçü".into();
    doc.add_entity(EntityType::Line(line))?;
    Ok(DwgWriter::write_to_vec(&doc)?)
}

#[test]
fn r2007_draft_preserves_source_records() -> Result<()> {
    let bytes = unicode_sample()?;
    let mut reopened = crate::external::line_document(&bytes)?;
    assert!(known_dependencies(&reopened)?);
    let data = reopened.object_xdata.values_mut().next().unwrap();
    data.raw_dwg_eed.push((1, vec![0]));
    assert!(!known_dependencies(&reopened)?);
    draft_cycle(bytes, "R2007_RESULT")
}

#[cfg(test)]
fn draft_cycle(src: Vec<u8>, result_dir: &str) -> Result<()> {
    let (doc, _) = crate::external::line_input(&src)?;
    let model = doc
        .block_records
        .get("*Model_Space")
        .unwrap()
        .handle
        .value();
    let ctrl = doc.header.layer_control_handle.value();
    let a = line(&src, [0., 0., 3., 4.], 1)?;
    let b = line(&a, [1., 2., 3., 4.], 2)?;
    assert_eq!(&b[..6], &src[..6]);
    for (input, output, added) in [(&src, &a, 2), (&a, &b, 1)] {
        let old = Sections::extract(input)?;
        let new = Sections::extract(output)?;
        let before = read_handles(&old.data[HANDLES])?;
        let after = read_handles(&new.data[HANDLES])?;
        assert_eq!(before.len() + added, after.len());
        assert!(new.data[OBJECTS].starts_with(&old.data[OBJECTS]));
        let tail = crate::external::line_document(input)?
            .model_space_entities()
            .last()
            .unwrap()
            .common()
            .handle
            .value();
        for (id, pos) in before {
            if id != model
                && (old.version != DxfVersion::AC1015 || id != tail)
                && (added == 1 || id != ctrl)
            {
                assert_eq!(after[&id], pos);
            }
        }
        for (name, bytes) in old.data {
            if old.version == DxfVersion::AC1015
                && matches!(name.as_str(), "AcDb:AuxHeader" | "AcDb:ObjFreeSpace")
            {
                let at = if name == "AcDb:AuxHeader" { 79 } else { 4 };
                assert_eq!(&new.data[&name][..at], &bytes[..at]);
                assert_eq!(&new.data[&name][at + 4..], &bytes[at + 4..]);
                continue;
            }
            if !matches!(name.as_str(), HEADER | HANDLES | OBJECTS) {
                assert_eq!(new.data[&name], bytes);
            }
        }
        assert!(crate::external::encode(output).is_ok());
    }
    let id = doc.header.handle_seed;
    let edited = change(&b, id, Some(([8., 9., 11., 13.], 3)))?;
    assert!(try_line_change(&edited, id, [0., 0., 3., 4.], 1, true).is_err());
    let erased =
        try_line_change(&edited, id, [8., 9., 11., 13.], 3, true)?.ok_or("Missing deletion")?;
    let check = crate::external::line_document(&erased)?;
    assert!(check.get_entity(acadrust::types::Handle::new(id)).is_none());
    assert_eq!(check.header.handle_seed, id + 3);
    assert!(crate::external::encode(&erased).is_ok());
    let mut command = vec![0; 9];
    command.extend([4, 1]);
    crate::simple_plan::numbers(&mut command, &[0., 0., 42., 0., 35., 20.])?;
    let path_added = paths(&erased, &command)?;
    command[1..9].copy_from_slice(&(id + 3).to_le_bytes());
    command[0] = 1;
    command[9] = 2;
    command[11..19].copy_from_slice(&5f64.to_le_bytes());
    let path_edited = paths(&path_added, &command)?;
    command[0] = 2;
    let path_erased = paths(&path_edited, &command)?;
    assert_eq!(
        crate::catalog::external_lines(&path_erased)?,
        crate::catalog::external_lines(&erased)?
    );
    if src.starts_with(b"AC1021") {
        assert!(crate::external::line_document(&path_erased)?
            .layers
            .get("Ölçü")
            .is_some());
    }
    let mut damaged = src.clone();
    damaged[19..21].fill(255);
    assert!(line(&damaged, [0., 0., 3., 4.], 1).is_err());
    if let Some(dir) = std::env::var_os(result_dir) {
        let path = std::path::PathBuf::from(dir);
        std::fs::write(path.join("source.dwg"), &src)?;
        std::fs::write(path.join("second.dwg"), b)?;
        std::fs::write(path.join("edited.dwg"), edited)?;
        std::fs::write(path.join("erased.dwg"), erased)?;
        std::fs::write(path.join("path-edited.dwg"), path_edited)?;
        std::fs::write(path.join("path-erased.dwg"), path_erased)?;
    }
    Ok(())
}

#[test]
#[ignore = "requires an AC1018 fixture"]
fn r2004_source_line_keeps_turkish_layers() -> Result<()> {
    let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
    source_layers(root, "AC1018", "R2004_RESULT")
}

#[test]
#[ignore = "requires an AC1015 fixture"]
fn r2000_source_line_keeps_turkish_layers() -> Result<()> {
    let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
    source_layers(root, "AC1015", "R2000_RESULT")
}

#[cfg(test)]
fn source_layers(root: std::path::PathBuf, version: &str, result_dir: &str) -> Result<()> {
    let src = std::fs::read(root.join(format!("{version}-layers.dwg")))?;
    let xy = [10., 15., 160., 90.];
    assert!(change(&src, 0x4f, Some((xy, 4))).is_err()); // hidden layer
    let id = crate::external::line_document(&src)?.header.handle_seed;
    let added = line(&src, [1., 2., 3., 4.], 1)?;
    let edited = change(&added, id, Some((xy, 4)))?;
    let removed = try_line_change(&edited, id, xy, 4, true)?.ok_or("Missing legacy deletion")?;
    let colors = std::fs::read(root.join(format!("{version}-colors.dwg")))?;
    let changed = change(&colors, 0x4f, Some((xy, 4)))?;
    assert!(try_line_change(&changed, 0x4f, xy, 4, true)?.is_some());
    for bytes in [&edited, &removed] {
        let doc = crate::external::line_document(bytes)?;
        for name in ["Kırmızı", "Yeşil", "MAVİ ÖLÇÜ"] {
            assert!(doc.layers.get(name).is_some(), "{name}");
        }
    }
    if let Some(dir) = std::env::var_os(result_dir) {
        std::fs::write(std::path::PathBuf::from(dir).join("turkish.dwg"), removed)?;
    }
    Ok(())
}

#[cfg(test)]
fn markup_cycle(src: Vec<u8>) -> Result<()> {
    let version = std::str::from_utf8(&src[..6])?;
    let write = |step: &str, data: &[u8]| -> Result<()> {
        assert_eq!(&data[..6], &src[..6]);
        crate::external::encode(data)?;
        if let Some(dir) = std::env::var_os("LEGACY_MARKUP_RESULT") {
            std::fs::write(
                std::path::PathBuf::from(dir).join(format!("{version}-{step}.dwg")),
                data,
            )?;
        }
        Ok(())
    };
    let route = |kind: Markup, data: &[u8], command: &[u8]| -> Result<Vec<u8>> {
        kind.attempt(data, command)?
            .ok_or("Missing markup result".into())
    };
    write("source", &src)?;
    let first = crate::external::line_document(&src)?.header.handle_seed;
    let batch =
        b"1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30\n3 0 1 0 1 3 10 30 30 50 50 70\nPENWIDTHS 1.5 3 2";
    let drawn = route(Markup::Pen, &src, batch)?;
    write("ink", &drawn)?;
    let erase = format!("1 {first} 1 0 1 3 10 20 30 40 50 60\nERASE_PEN");
    let split =
        format!("{erase}\n1 0 1 0 1 2 10 20 20 30\nPEN 30\n1 0 1 0 1 2 40 50 50 60\nPEN 30");
    assert!(route(
        Markup::Pen,
        &drawn,
        split.replace("50 60", "50 61").as_bytes()
    )
    .is_err());
    let cut = route(Markup::Pen, &drawn, split.as_bytes())?;
    write("split", &cut)?;
    let deleted = route(Markup::Pen, &drawn, erase.as_bytes())?;
    write("erased", &deleted)?;
    let note = |s: &str| {
        let mut out = Vec::new();
        crate::simple_plan::numbers(&mut out, &[10., 10., 90., 40.]).unwrap();
        out.push(2);
        out.extend((s.len() as u16).to_le_bytes());
        out.extend(s.as_bytes());
        out
    };
    let plain = route(Markup::BoxAdd, &cut, &[vec![1, 128], note("Ölçü")].concat())?;
    write("plain", &plain)?;
    if version != "AC1021" {
        let mut doc = crate::external::line_document(&plain)?;
        let h = doc.model_space_entities().last().unwrap().common().handle;
        let data = &mut doc
            .get_entity_mut(h)
            .unwrap()
            .common_mut()
            .extended_data
            .raw_dwg_eed[0]
            .1;
        data.truncate(crate::box_note::HEIGHT_TAG.len());
        assert!(crate::box_packet::standalone_records(&doc).is_err());
    }
    let id = crate::external::line_document(&plain)?
        .header
        .handle_seed
        .to_le_bytes()
        .to_vec();
    let boxed = route(Markup::BoxAdd, &plain, &[vec![1, 0], note("Kat")].concat())?;
    write("box", &boxed)?;
    let edited = route(
        Markup::BoxChange,
        &boxed,
        &[id.clone(), vec![1], note("Ölçü 2")].concat(),
    )?;
    write("edited", &edited)?;
    let removed = route(Markup::BoxChange, &edited, &[id, vec![2]].concat())?;
    write("removed", &removed)?;
    assert_eq!(
        crate::catalog::external_pens(&removed)?,
        crate::catalog::external_pens(&cut)?
    );
    let rows:serde_json::Value=serde_json::from_slice(&crate::catalog::external_boxes(&removed)?)?;
    assert_eq!(rows[0]["standalone"],true);
    let handle=u64::from_str_radix(rows[0]["handle"].as_str().unwrap(),16)?.to_le_bytes().to_vec();
    let mut resized=note("Ölçü 3");
    resized[24..32].copy_from_slice(&50f64.to_le_bytes());
    let changed=route(Markup::BoxChange,&removed,&[handle.clone(),vec![1],resized].concat())?;
    let rows:serde_json::Value=serde_json::from_slice(&crate::catalog::external_boxes(&changed)?)?;
    assert_eq!(rows[0]["rect"][3],40.);
    let erased=route(Markup::BoxChange,&changed,&[handle,vec![2]].concat())?;
    assert_eq!(crate::catalog::external_boxes(&erased)?, b"[]");
    Ok(())
}

#[test]
#[ignore = "requires version fixtures"]
fn r2000_markup() -> Result<()> {
    markup_cycle(std::fs::read(
        std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?).join("AC1015-ellipses.dwg"),
    )?)
}
#[test]
#[ignore = "requires version fixtures"]
fn r2004_markup() -> Result<()> {
    markup_cycle(std::fs::read(
        std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?).join("AC1018-ellipses.dwg"),
    )?)
}
#[test]
fn r2007_markup() -> Result<()> {
    markup_cycle(unicode_sample()?)
}

#[cfg(test)]
fn grouped_command(kind: Markup, op: u8, target: u64) -> Result<Vec<u8>> {
    let mut payload = vec![op];
    if matches!(kind, Markup::Cloud) && op == 0 {
        payload.extend(1u16.to_le_bytes());
        payload.extend(1800000000u64.to_le_bytes());
    } else {
        payload.extend(target.to_le_bytes());
    }
    let color = if op == 0 { 1 } else { 3 };
    if matches!(kind, Markup::Cloud) {
        if op != 2 {
            crate::simple_plan::numbers(&mut payload, &[10., 10., 90., 40.])?;
            payload.push(color);
            let note = if op == 0 { "SALON" } else { "Ölçü" };
            payload.extend((note.len() as u16).to_le_bytes());
            payload.extend(note.as_bytes());
        }
    } else {
        payload.push(color);
        let body = match (kind, op) {
            (Markup::Dimension, 0) => "3 0 5 3 0 0 30 40 50 20\n",
            (Markup::Dimension, 1) => "3 0 5 3 0 0 30 40 15 70\n",
            (Markup::Table, 0) => "7 0 2 2 10 70 12.34567 -6\n",
            (Markup::Table, 1) => {
                "7 1 3 4 100 200 100.1256 345.7891 400.5 213.875 617.25 406.5\n0 - -12.375"
            }
            _ => "",
        };
        payload.extend(body.as_bytes());
    }

    Ok(payload)
}

#[cfg(test)]
fn grouped_cycle(src: Vec<u8>, kind: Markup, name: &str) -> Result<()> {
    let version = std::str::from_utf8(&src[..6])?;
    let before = crate::external::annotation_document(&src)?;
    let old = notes::members(&before);
    let mut target = 0u64;
    let mut data = src.clone();
    for op in 0..=2u8 {
        let payload = grouped_command(kind, op, target)?;
        data = kind.attempt(&data, &payload)?.ok_or("No grouped writer")?;
        assert_eq!(&data[..6], &src[..6]);
        crate::external::encode(&data)?;
        let catalog = match kind {
            Markup::Cloud => crate::catalog::external_boxes(&data)?,
            Markup::Dimension => crate::catalog::external_lines(&data)?,
            Markup::Table => crate::catalog::external_tables(&data)?,
            _ => unreachable!(),
        };
        let doc = crate::external::annotation_document(&data)?;
        let ids = notes::members(&doc);
        assert!(ids.starts_with(&old));
        assert_eq!(ids.len(), old.len() + usize::from(op != 2));
        if op == 0 {
            target = *ids.last().unwrap();
            if matches!(kind, Markup::Cloud) {
                target -= 3;
            }
        }
        if op != 2 {
            let rows: serde_json::Value = serde_json::from_slice(&catalog)?;
            assert!(rows
                .as_array()
                .unwrap()
                .iter()
                .any(|row| row["handle"] == format!("{target:X}")));
        }
        if let Some(out) = std::env::var_os("GROUP_RESULT") {
            let dir = std::path::PathBuf::from(out);
            std::fs::write(dir.join(format!("{version}-{name}-{op}.dwg")), &data)?;
            std::fs::write(dir.join(format!("{version}-{name}-{op}.bin")), &payload)?;
        }
    }
    Ok(())
}

#[cfg(test)]
fn group_cases(source: Vec<u8>) -> Result<()> {
    let version = std::str::from_utf8(&source[..6])?;
    let mut mixed = source.clone();
    for (kind, name) in [
        (Markup::Cloud, "cloud"),
        (Markup::Dimension, "dimension"),
        (Markup::Table, "table"),
    ] {
        grouped_cycle(source.clone(), kind, name)?;
        mixed = kind
            .attempt(&mixed, &grouped_command(kind, 0, 0)?)?
            .ok_or("Missing group")?;
    }
    let current = crate::external::annotation_document(&mixed)?;
    let cloud = crate::cloud_packet::groups(&current, true)?
        .into_values()
        .next()
        .unwrap()
        .cloud;
    let erased = Markup::Cloud
        .attempt(&mixed, &grouped_command(Markup::Cloud, 2, cloud.value())?)?
        .ok_or("Missing removal")?;
    assert_eq!(crate::catalog::external_boxes(&erased)?, b"[]");
    assert_eq!(
        crate::catalog::external_lines(&mixed)?,
        crate::catalog::external_lines(&erased)?
    );
    assert_eq!(
        crate::catalog::external_tables(&mixed)?,
        crate::catalog::external_tables(&erased)?
    );
    if let Some(out) = std::env::var_os("GROUP_RESULT") {
        let dir = std::path::PathBuf::from(out);
        std::fs::write(dir.join(format!("{version}-source.dwg")), &source)?;
        std::fs::write(dir.join(format!("{version}-mixed.dwg")), erased)?;
    }
    Ok(())
}

#[test]
#[ignore = "requires version fixtures"]
fn r2000_group_cases() -> Result<()> {
    group_cases(std::fs::read(
        std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?).join("AC1015-ellipses.dwg"),
    )?)
}

#[test]
#[ignore = "requires version fixtures"]
fn r2004_group_cases() -> Result<()> {
    group_cases(std::fs::read(
        std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?).join("AC1018-ellipses.dwg"),
    )?)
}

#[test]
fn r2007_group_cases() -> Result<()> {
    group_cases(unicode_sample()?)
}

#[test]
fn large_legacy_survey() -> Result<()> {
    use acadrust::{entities::LwPolyline, types::Vector2};
    for version in [DxfVersion::AC1015, DxfVersion::AC1021, DxfVersion::AC1018] {
        let mut doc = acadrust::CadDocument::with_version(version);
        let mut seed = 113u64;
        let mut next = || {
            seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
            (seed >> 12) as f64 / (1u64 << 52) as f64
        };
        for i in 0..576 {
            let points = (0..80)
                .map(|j| {
                    Vector2::new(
                        (i % 24) as f64 * 4. + (j as f64 + next()) / 30.,
                        (i / 24) as f64 * 4. + next() * 2.,
                    )
                })
                .collect();
            doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(points)))?;
        }
        let src = DwgWriter::write_to_vec(&doc)?;
        eprintln!("{version:?} survey bytes {}", src.len());
        assert!(src.len() > 512 * 1024);
        if version == DxfVersion::AC1015 {
            let table = u32::from_le_bytes(src[44..48].try_into()?) as usize;
            let sections = Sections::extract(&src)?;
            let handles = read_handles(&sections.data[HANDLES])?;
            let mut damaged = src.clone();
            damaged[table + 2] ^= 1;
            assert!(r2000::preflight(&damaged, 512 * 1024).is_err());
            let start = table - sections.data[OBJECTS].len();
            let first = start + *handles.values().min().unwrap() as usize;
            damaged[table + 2] ^= 1;
            damaged[first + 3] ^= 1;
            assert!(r2000::preflight(&damaged, 512 * 1024).is_err());
            assert!(r2000::preflight(&src, table - start).is_err());
        }
        assert_eq!(crate::external::line_document(&src)?.version, version);
        let out = line(&src, [1., 2., 3., 4.], 1)?;
        assert_eq!(&src[..6], &out[..6]);
        assert_eq!(
            crate::external::line_document(&out)?
                .model_space_entities()
                .count(),
            577
        );
        if let Some(dir) = std::env::var_os("PAGED_SURVEY") {
            std::fs::write(
                std::path::PathBuf::from(dir).join(format!("{version:?}.dwg")),
                src,
            )?;
        }
    }
    Ok(())
}
