//! External boxed text retains the source Standard style and existing layer records.
use super::*;
use crate::box_note::{self, LAYER};
use acadrust::{
    types::{Handle, Vector3},
    CadDocument,
};

pub(super) fn standard_style(doc: &CadDocument) -> crate::Result<Handle> {
    let mut styles = doc
        .text_styles
        .iter()
        .filter(|s| s.name.eq_ignore_ascii_case("standard"));
    let s = styles.next().ok_or("Missing Standard text style")?;
    if styles.next().is_some()
        || s.handle.is_null()
        || s.is_shape_file
        || s.is_vertical
        || s.flags.backward
        || s.flags.upside_down
        || s.annotative
        || s.xref_dependent
        || s.height != 0.
        || s.width_factor != 1.
        || s.oblique_angle != 0.
        || !s.big_font_file.is_empty()
    {
        return Err("Unsupported Standard text style".into());
    }
    for item in doc
        .model_space_entities()
        .filter(|e| e.common().layer == LAYER)
    {
        let c = item.common();
        if !c.reactors.is_empty()
            || c.xdictionary_handle.is_some()
            || c.has_ds_data
            || c.graphic_data.is_some()
            || ((!c.extended_data.is_empty() || !c.extended_data.raw_dwg_eed.is_empty())
                && !matches!(item, EntityType::MText(t) if box_note::legacy_height(doc,t).is_some()))
            || c.invisible
            || c.material_handle.is_some()
        {
            return Err("Unsupported text box metadata".into());
        }
        if let EntityType::MText(t) = item {
            if t.dwg_x_direction.is_some_and(|v| v != Vector3::UNIT_X)
                || !t.style.eq_ignore_ascii_case(&s.name)
            {
                return Err("Invalid text box direction or style".into());
            }
        }
    }
    Ok(s.handle)
}

pub(super) fn members(doc: &CadDocument) -> Vec<u64> {
    doc.model_space_entities()
        .map(|e| e.common().handle.value())
        .collect()
}

// Invalidate cached entities and require an exact round-trip for each
// affected record so unsupported fields cannot vanish during replacement.
pub(super) fn canonical_records(
    input: &[u8],
    doc: &mut CadDocument,
    entities: &[u64],
    records: &[u64],
) -> Result<()> {
    for &id in entities {
        doc.get_entity_mut(Handle::new(id))
            .ok_or("Missing text member")?;
    }
    let (source, baseline) = section_pair(input, &DwgWriter::write_to_vec(doc)?)?;
    let map = read_handles(&source.data[HANDLES])?;
    let other = read_handles(&baseline.data[HANDLES])?;
    let record = if crate::external::is_legacy(input) { legacy::raw } else { record };
    for &id in records {
        if record(
            &source.data[OBJECTS],
            *map.get(&id).ok_or("Missing text offset")?,
        )? != record(
            &baseline.data[OBJECTS],
            *other.get(&id).ok_or("Missing baseline offset")?,
        )? {
            return Err(format!("Noncanonical record {id:X}").into());
        }
    }
    Ok(())
}

pub(super) fn replace_pair(input: &[u8], donor: &[u8], ids: [u64; 2]) -> Result<Vec<u8>> {
    replace_members(input, donor, &ids, &[])
}

fn replace_members(input: &[u8], donor: &[u8], ids: &[u64], order: &[u64]) -> Result<Vec<u8>> {
    let (mut original, generated) = section_pair(input, donor)?;
    let inline = crate::external::is_legacy(input);
    let record = if inline { legacy::raw } else { record };
    let mut map = read_handles(&original.data[HANDLES])?;
    let other = read_handles(&generated.data[HANDLES])?;
    let canonical = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if canonical != original.data[HANDLES]
        || (!inline && map.len() != other.len())
        || (inline && original.code_page != generated.code_page)
        || map.keys().any(|h| !other.contains_key(h))
    {
        return Err("Unexpected text edit handle map".into());
    }
    if original.version == DxfVersion::AC1015 && !order.is_empty() {
        for &id in ids {
            let index=order.iter().position(|&h|h==id).ok_or("Missing text member")?;
            let offset=*other.get(&id).ok_or("Missing R2000 replacement")?;
            r2000::check_entity(record(&generated.data[OBJECTS],offset)?, id, order, index)?;
        }
    }
    let objects = original.data.get_mut(OBJECTS).ok_or("Missing objects")?;
    for &offset in map.values() {
        record(objects, offset)?;
    }
    for &id in ids {
        let raw = record(
            &generated.data[OBJECTS],
            *other.get(&id).ok_or("Missing text replacement")?,
        )?;
        if inline {
            // Text and cloud edits can only change the data stream. Keep the
            // owner, chain, style and other handles, excluding final pad bits.
            let offset = *map.get(&id).ok_or("Missing source pair member")?;
            let (a, start) = legacy::bits(record(objects, offset)?)?;
            let (b, next) = legacy::bits(raw)?;
            if !a[start..].chunks_exact(8).eq(b[next..].chunks_exact(8)) {
                return Err("Changed annotation links".into());
            }
        }
        map.insert(id, objects.len() as i64);
        objects.extend_from_slice(raw);
    }
    let handles = write_handles(&map.iter().map(|(&h, &o)| (h, o)).collect::<Vec<_>>(), 0);
    if read_handles(&handles)? != map {
        return Err("Bad text handle map".into());
    }
    original.data.insert(HANDLES.into(), handles);
    original.repack()
}

pub fn boxes(bytes: &[u8], payload: &[u8], change: bool) -> Result<Vec<u8>> {
    write(bytes, payload, change, crate::external::annotation_document(bytes)?)
}

pub(super) fn write(
    bytes: &[u8], payload: &[u8], change: bool, mut doc: acadrust::CadDocument,
) -> Result<Vec<u8>> {
    if payload.len() > 384 * 1024 {
        return Err("Text packet too large".into());
    }
    let style = standard_style(&doc)?;
    let seed = doc.header.handle_seed;
    let existing = doc.layers.get(LAYER).map(|l| l.handle.value());
    let layers = layer_handles(&doc);
    let model = doc
        .block_records
        .get("*Model_Space")
        .ok_or("Missing model")?
        .handle
        .value();
    let control = doc.header.layer_control_handle.value();
    let before = members(&doc);
    if !(1..=MAX_HANDLE).contains(&seed) || before.len() > MAX_MEMBERS {
        return Err("Unqualified text handles".into());
    }
    let mut edit = None;
    let mut retired = 0;
    if change {
        let id = u64::from_le_bytes(payload.get(..8).ok_or("Missing text handle")?.try_into()?);
        if id == 0 || id >= seed || !before.contains(&id) || !known_dependencies(&doc)? {
            return Err("Unqualified text target".into());
        }
        let ids = match doc.get_entity(Handle::new(id)) {
            Some(EntityType::MText(t)) if crate::box_packet::standalone(&doc,t)?.is_some() => vec![id],
            Some(EntityType::MText(_)) if id+1 < seed && crate::box_packet::pairs(&doc)?.contains_key(&Handle::new(id)) => vec![id,id+1],
            _ => return Err("Unqualified text target".into()),
        };
        canonical_records(bytes, &mut doc, &ids, &ids)?;
        box_note::change_in(&mut doc, payload)?;
        if payload[8] == 1 {
            edit = Some(ids);
        } else { retired = ids.len(); }
    } else {
        box_note::append_to(&mut doc, payload)?;
    }
    let after = members(&doc);
    if after.len() > MAX_MEMBERS || (change && edit.is_none() && before.len() != after.len() + retired) {
        return Err("Unexpected text membership".into());
    }
    let expected = crate::box_packet::pairs(&doc)?;
    let standalone = crate::box_packet::standalone_records(&doc)?;
    if !DwgWriter::write_diagnostics(&doc).is_empty() {
        return Err("Text writer diagnostics".into());
    }
    let donor = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let output = if let Some(ids) = edit {
        if after != before {
            return Err("Text membership changed".into());
        }
        replace_members(bytes, &donor, &ids, &before)?
    } else {
        rewrite_members(
            bytes, &donor, model, control, &before, &after, &layers, existing, None,
        )?
    };
    let check = crate::external::annotation_document(&output)?;
    let added = after.len().saturating_sub(before.len()) as u64;
    if members(&check) != after
        || check.header.handle_seed != seed + added + u64::from(existing.is_none())
        || check.layers.get(LAYER).map(|l| l.handle.value())
            != Some(existing.unwrap_or(seed + added))
        || standard_style(&check)? != style
        || crate::box_packet::pairs(&check)? != expected
        || crate::box_packet::standalone_records(&check)? != standalone
    {
        return Err("Unexpected text box readback".into());
    }
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn note(color: u8, value: &str) -> Vec<u8> {
        let mut out = Vec::new();
        crate::simple_plan::numbers(&mut out, &[10., 10., 90., 40.]).unwrap();
        out.push(color);
        out.extend_from_slice(&(value.len() as u16).to_le_bytes());
        out.extend_from_slice(value.as_bytes());
        out
    }
    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn standalone_decimal_edit() -> Result<()> {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
        let src = std::fs::read(root.join("AC1032-ellipses.dwg"))?;
        let mut raw = note(3, "Test");
        raw[..8].copy_from_slice(&0.5f64.to_le_bytes());
        raw[16..24].copy_from_slice(&94.7f64.to_le_bytes());
        let original = boxes(&src, &[vec![1,128], raw].concat(), false)?;
        let doc = crate::external::annotation_document(&original)?;
        let Some(EntityType::MText(t)) = doc.model_space_entities().last() else { panic!() };
        let [x,y,w,h] = box_note::standalone_rect(t, t.rectangle_height.unwrap());
        assert_ne!((x + (x + w)) * 0.5, t.insertion_point.x);
        let mut change = t.common.handle.value().to_le_bytes().to_vec();
        change.push(1);
        crate::simple_plan::numbers(&mut change, &[x,y,x+w,y+h])?;
        change.extend_from_slice(&note(4, "Kat 2")[32..]);
        for edited in [boxes(&original, &change, true)?, crate::foreign::large::change_note(&original, &change)?] {
            let check = crate::external::annotation_document(&edited)?;
            let Some(EntityType::MText(n)) = check.get_entity(t.common.handle) else { panic!() };
            assert_eq!(n.insertion_point, t.insertion_point);
            assert_eq!(n.rectangle_width, t.rectangle_width);
            assert_eq!(n.rectangle_height, t.rectangle_height);
            assert!(n.value.contains("Kat 2"));
        }
        if let Some(file) = std::env::var_os("OCC_DECIMAL_FIXTURE") {
            use std::io::Write;
            std::fs::File::create_new(file)?.write_all(&original)?;
        }
        Ok(())
    }

    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn standalone_external_cycle() -> Result<()> {
        let root=std::path::PathBuf::from(std::env::var("VERSION_FIXTURES")?);
        for version in ["AC1024","AC1027","AC1032"] {
            let src=std::fs::read(root.join(format!("{version}-ellipses.dwg")))?;
            let original=boxes(&src,&[vec![1,128],note(3,"Test")].concat(),false)?;
            let rows:serde_json::Value=serde_json::from_slice(&crate::catalog::external_boxes(&original)?)?;
            assert_eq!(rows[0]["standalone"],true);
            let handle=u64::from_str_radix(rows[0]["handle"].as_str().unwrap(),16)?.to_le_bytes().to_vec();
            let edited=boxes(&original,&[handle.clone(),vec![1],note(4,"Kat 2")].concat(),true)?;
            let rows:serde_json::Value=serde_json::from_slice(&crate::catalog::external_boxes(&edited)?)?;
            assert_eq!(rows[0]["note"],box_note::encode_note("Kat 2")?.0);
            let erased=boxes(&edited,&[handle,vec![2]].concat(),true)?;
            assert_eq!(crate::catalog::external_boxes(&erased)?,b"[]");
            if version=="AC1032" {
                if let Some(file)=std::env::var_os("OCC_PLAIN_FIXTURE") {
                    use std::io::Write;
                    std::fs::File::create_new(file)?.write_all(&original)?;
                }
            }
        }
        Ok(())
    }

    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn middle_text_edit_preserves_neighbors() {
        let source = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        let batch = [vec![3, 0], note(1, "A"), note(2, "B"), note(3, "C")].concat();
        let original = Markup::BoxAdd.attempt(&source, &batch).unwrap().unwrap();
        let target = 0x4fu64.to_le_bytes().to_vec();
        let edit = [target.clone(), vec![1], note(5, "Orta\\B\n{Kat}")].concat();
        let updated = Markup::BoxChange.attempt(&original, &edit).unwrap().unwrap();
        let delete = [target, vec![2]].concat();
        let removed = boxes(&updated, &delete, true).unwrap();
        assert!(Markup::BoxChange.attempt(&removed, &delete).is_err());
        let before = Sections::extract(&original).unwrap();
        let offsets = read_handles(&before.data[HANDLES]).unwrap();
        for data in [&updated, &removed] {
            let after = Sections::extract(data).unwrap();
            let actual = read_handles(&after.data[HANDLES]).unwrap();
            for key in [0x4d, 0x4e, 0x51, 0x52, 0x53] {
                assert_eq!(actual[&key], offsets[&key]);
                assert_eq!(
                    record(&before.data[OBJECTS], offsets[&key]).unwrap(),
                    record(&after.data[OBJECTS], actual[&key]).unwrap()
                );
            }
        }
        let doc = crate::external::annotation_document(&removed).unwrap();
        let ids = members(&doc);
        assert_eq!(&ids[5..], &[0x4d, 0x4e, 0x51, 0x52]);
        assert_eq!(doc.header.handle_seed, 0x54);
    }

    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn external_text_cycle() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        verify_box_cycle(&src, std::env::var("FOREIGN_BOX_PREFIX").ok());
    }

    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn legacy_text_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for version in ["AC1024", "AC1027"] {
            let src = std::fs::read(root.join(format!("{version}-ellipses.dwg"))).unwrap();
            verify_box_cycle(&src, Some(root.join(format!("{version}-box")).to_str().unwrap().to_owned()));
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies independent block drawings"]
    fn block_text_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for name in ["AC1032-blocks", "AC1027-blocks", "AC1024-blocks", "AC1032-byblock"] {
            let src = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            let prefix = root.join(format!("{name}-box"));
            verify_box_cycle(&src, Some(prefix.to_str().unwrap().to_owned()));
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies the inverted filter"]
    fn inverse_clip_box() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        verify_box_cycle(&std::fs::read(root.join("clip-inverse.dwg")).unwrap(), None);
    }

    fn verify_box_cycle(src: &[u8], prefix: Option<String>) {
        let original = crate::external::annotation_document(src).unwrap();
        let seed = original.header.handle_seed;
        let ids = members(&original);
        let add = [vec![1, 0], note(1, "SALON 01\nÖlçü {A}")].concat();
        let drawn = boxes(&src, &add, false).unwrap();
        let id = seed.to_le_bytes().to_vec();
        let edit = [id.clone(), vec![1], note(3, "Bölüm 2")].concat();
        let changed = boxes(&drawn, &edit, true).unwrap();
        let erased = boxes(&changed, &[id, vec![2]].concat(), true).unwrap();
        assert_eq!(members(&crate::external::annotation_document(&erased).unwrap()), ids);
        assert!(boxes(&erased, &edit, true).is_err());
        assert!(boxes(
            &drawn,
            &[(seed + 1).to_le_bytes().to_vec(), vec![2]].concat(),
            true
        )
        .is_err());
        assert!(boxes(&drawn, &edit[..8], true).is_err());
        let repeated = boxes(&drawn, &add, false).unwrap();
        assert_eq!(members(&crate::external::annotation_document(&repeated).unwrap()).len(), ids.len() + 4);
        let line_first = line(&src, [1., 2., 3., 4.], 7).unwrap();
        boxes(&line_first, &add, false).unwrap();
        line(&drawn, [1., 2., 3., 4.], 7).unwrap();
        for (data, count) in [(&drawn, 1), (&changed, 1), (&erased, 0), (&repeated, 2)] {
            assert_eq!(&src[..6], &data[..6]);
            let catalog = crate::catalog::external_boxes(data).unwrap();
            let rows: serde_json::Value = serde_json::from_slice(&catalog).unwrap();
            assert_eq!(rows.as_array().unwrap().len(), count);
            assert!(crate::external::encode(data).is_ok());
            if !src.starts_with(b"AC1032") {
                assert!(crate::external::annotation_document(data).is_ok());
                assert!(crate::simple_plan::validated(data).is_err());
            }
        }
        if let Some(prefix) = prefix {
            use std::io::Write;
            for (name, data) in [("drawn", drawn), ("changed", changed), ("erased", erased)] {
                std::fs::File::create_new(format!("{prefix}-{name}.dwg"))
                    .unwrap()
                    .write_all(&data)
                    .unwrap();
            }
        }
    }
}
