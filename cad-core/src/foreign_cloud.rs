//! External grouped revision clouds use a private block per note.
use super::*;
use crate::{
    cloud_note::{self, LAYER},
    cloud_packet::groups,
};
use acadrust::{types::Handle};

pub(super) struct BlockDelta {
    pub control: u64,
    pub model: u64,
    pub paper: u64,
    pub before: Vec<u64>,
    pub after: Vec<u64>,
    pub picture: Option<super::dims::PictureChange>,
    pub renumber: Vec<u64>,
}

impl BlockDelta {
    // BLOCK_CONTROL order determines *D ordinals. When a definition is
    // retired, every later anonymous BLOCK marker moves down by one. Never
    // copy a regenerated marker without proving its original representation.
    pub fn shifted_markers(&mut self, doc: &acadrust::CadDocument, retired: u64) -> Result<()> {
        let at = self
            .before
            .iter()
            .position(|&h| h == retired)
            .ok_or("Unknown definition")?;
        // A source dimension's BLOCK marker must remain byte-identical.
        for item in doc.model_space_entities() {
            let EntityType::Dimension(dim) = item else { continue };
            let base = dim.base();
            if base.common.layer != crate::dim_note::LAYER {
                let block = doc.block_records.get(&base.block_name).ok_or("Missing dimension picture")?;
                if self.before[at + 1..].contains(&block.handle.value()) {
                    return Err("Would renumber a source dimension".into());
                }
            }
        }
        for group in crate::dim_packet::groups(doc, true)?.values() {
            if self.before[at + 1..].contains(&group.block.value()) {
                self.renumber.push(group.block.value() + 1);
            }
        }
        self.renumber.sort_unstable();
        Ok(())
    }

    pub fn replaced(&self) -> Option<u64> {
        self.picture.as_ref().and_then(|change| change.replaced())
    }
    pub fn validate(&self, first: u64, inserts: &[u64], removed: &mut Vec<u64>) -> Result<usize> {
        if let Some(change) = &self.picture {
            return change.validate(self, first, inserts, removed);
        }
        let mut expected = self.before.clone();
        if let [insert] = removed.as_slice() {
            let block = insert.checked_sub(5).ok_or("Invalid group")?;
            if !expected.contains(&block) || !inserts.is_empty() {
                return Err("Unknown block".into());
            }
            expected.retain(|&id| id != block);
            removed.extend(block..block + 5);
        } else if !removed.is_empty() {
            return Err("Unexpected group removal".into());
        }
        for (index, &insert) in inserts.iter().enumerate() {
            let owner = first + 6 * index as u64;
            if insert != owner + 5 {
                return Err("Unexpected insert allocation".into());
            }
            expected.push(owner);
        }
        if expected != self.after {
            return Err("Unexpected block order".into());
        }
        Ok(6 * inserts.len())
    }

    // The supported versions encode an empty table with a two-bit zero. A nonempty count
    // uses two selector bits and an unsigned byte. Check both full streams,
    // including the hard owners for model space and paper space.
    pub fn prove(&self, version: DxfVersion, before: &[u8], after: &[u8]) -> Result<()> {
        fn bits(v: u64, n: usize) -> impl Iterator<Item = u8> {
            (0..n).rev().map(move |i| ((v >> i) & 1) as u8)
        }
        for (raw, ids) in [(before, &self.before), (after, &self.after)] {
            let inline = matches!(version, DxfVersion::AC1015 | DxfVersion::AC1018 | DxfVersion::AC1021);
            let (actual, start) = if inline { legacy::bits(raw)? } else { split(raw)? };
            if self.control != 1
                || ids.len() > 254
                || ids
                    .iter()
                    .chain([&self.model, &self.paper])
                    .any(|&h| !(1..=MAX_HANDLE).contains(&h))
            {
                return Err("Unsupported block control layout".into());
            }
            // Type BLOCK_CONTROL, handle 1, no EED, reactors or extension dictionary.
            // R2010 lacks the data-store bit immediately before the count.
            let mut expected = Vec::new();
            if inline {
                // BITSHORT type, little-endian bit offset, handle 1 and empty EED/reactors.
                expected.extend(bits(0x130, 10));
                for byte in (start as u32).to_le_bytes() {expected.extend(bits(byte as u64,8));}
                expected.extend(bits(0x0101a,20));
                if version != DxfVersion::AC1015 {expected.push(1);}
            } else {
                match version {
                    DxfVersion::AC1024 => expected.extend(bits(0x0c00406a >> 1,31)),
                    DxfVersion::AC1027 | DxfVersion::AC1032 => expected.extend(bits(0x0c00406a,32)),
                    _ => return Err("Unsupported block control version".into()),
                }
            }
            expected.extend(count_bits(ids.len() as u32));
            if version >= DxfVersion::AC1021 {expected.push(0);}
            if start != expected.len() {return Err("Unexpected block stream offset".into());}
            expected.extend(bits(0x40,8));
            if version == DxfVersion::AC1015 {expected.extend(bits(0x30,8));}
            for id in ids {
                expected.extend(handle_bits(0x21, *id)?);
            }
            for id in [self.model, self.paper] {
                expected.extend(handle_bits(0x31, id)?);
            }
            if actual.len() != expected.len().next_multiple_of(8) || !actual.starts_with(&expected) {
                return Err("Unexpected block control fields".into());
            }
        }
        Ok(())
    }
}

pub(super) fn definitions(doc: &acadrust::CadDocument) -> Result<Vec<u64>> {
    let groups = groups(doc, true)?;
    let dims = crate::dim_packet::groups(doc, true)?;
    let tables = crate::table_packet::groups(doc, true)?;
    let mut ids = Vec::new();
    let mut ordinary = 0;
    for b in doc.block_records.iter() {
        if b.name.eq_ignore_ascii_case("*Model_Space")
            || b.name.eq_ignore_ascii_case("*Paper_Space")
        {
            continue;
        }
        let id = b.handle.value();
        if dims.values().any(|group| group.block == b.handle)
            || tables.values().any(|group| group.block == b.handle)
        {
            ids.push(id);
            continue;
        }
        // Ordinary blocks have already passed the source ownership checks.
        // Keep their actual slots in the control proof, never renumber them.
        if !groups.values().any(|g| g.block == b.handle) {
            ordinary += 1;
            ids.push(id);
            continue;
        }
        if !(1..=MAX_HANDLE - 5).contains(&id)
            || b.block_entity_handle.value() != id + 1
            || b.block_end_handle.value() != id + 4
            || b.entity_handles
                .iter()
                .map(|h| h.value())
                .ne([id + 2, id + 3])
            || !groups
                .get(&Handle::new(id + 5))
                .is_some_and(|g| g.block == b.handle && g.cloud.value() == id + 2)
        {
            return Err("Unexpected markup identities".into());
        }
        ids.push(id);
    }
    if ids.len() != ordinary + groups.len() + dims.len() + tables.len() {
        return Err("Unaccounted markup".into());
    }
    Ok(ids)
}

pub fn clouds(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    write(bytes, payload, crate::external::annotation_document(bytes)?)
}

pub(super) fn write(
    bytes: &[u8], payload: &[u8], mut doc: acadrust::CadDocument,
) -> Result<Vec<u8>> {
    if payload.is_empty() || payload.len() > 384 * 1024 {
        return Err("Invalid markup command".into());
    }
    let style = notes::standard_style(&doc)?;
    let seed = doc.header.handle_seed;
    if !(1..=MAX_HANDLE).contains(&seed) {
        return Err("Unsupported markup seed".into());
    }
    let mut delta = BlockDelta {
        control: doc.header.block_control_handle.value(),
        model: doc
            .block_records
            .get("*Model_Space")
            .ok_or("Missing model")?
            .handle
            .value(),
        paper: doc
            .block_records
            .get("*Paper_Space")
            .ok_or("Missing paper")?
            .handle
            .value(),
        before: definitions(&doc)?,
        after: vec![],
        picture: None,
        renumber: vec![],
    };
    let existing = doc.layers.get(LAYER).map(|l| l.handle.value());
    let layers = layer_handles(&doc);
    let control = doc.header.layer_control_handle.value();
    let before = notes::members(&doc);
    let mut edit = None;
    if payload[0] != 0 {
        let target = u64::from_le_bytes(payload.get(1..9).ok_or("Missing target")?.try_into()?);
        if !groups(&doc, true)?.values().any(|g| g.cloud.value() == target)
            || !known_dependencies(&doc)?
        {
            return Err("Unqualified markup target".into());
        }
        let ids = [target, target + 1];
        if payload[0] == 1 {
            notes::canonical_records(bytes, &mut doc, &ids, &ids)?;
            edit = Some(ids);
        } else {
            let block = target - 2;
            delta.shifted_markers(&doc, block)?;
            let mut records = vec![block, block + 1, target, target + 1, block + 4, block + 5];
            records.extend(&delta.renumber);
            notes::canonical_records(bytes, &mut doc, &records[1..], &records)?;
        }
    }
    cloud_note::apply_in(&mut doc, payload)?;
    delta.after = definitions(&doc)?;
    let after = notes::members(&doc);
    let expected = groups(&doc, true)?;
    if !DwgWriter::write_diagnostics(&doc).is_empty() {
        return Err("Markup writer diagnostics".into());
    }
    let donor = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let output = if let Some(ids) = edit {
        if before != after || delta.before != delta.after {
            return Err("Changed markup membership".into());
        }
        notes::replace_pair(bytes, &donor, ids)?
    } else {
        rewrite_members(
            bytes,
            &donor,
            delta.model,
            control,
            &before,
            &after,
            &layers,
            existing,
            Some(&delta),
        )?
    };
    let check = crate::external::annotation_document(&output)?;
    let added = delta.after.len().saturating_sub(delta.before.len()) as u64;
    if notes::members(&check) != after
        || definitions(&check)? != delta.after
        || check.header.handle_seed != seed + 6 * added + u64::from(existing.is_none())
        || check.layers.get(LAYER).map(|l| l.handle.value()) != Some(existing.unwrap_or(seed))
        || notes::standard_style(&check)? != style
        || groups(&check, true)? != expected
    {
        return Err("Unexpected markup readback".into());
    }
    Ok(output)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn note(color: u8, value: &str) -> Vec<u8> {
        let mut out = vec![];
        crate::simple_plan::numbers(&mut out, &[10., 10., 90., 40.]).unwrap();
        out.push(color);
        out.extend_from_slice(&(value.len() as u16).to_le_bytes());
        out.extend_from_slice(value.as_bytes());
        out
    }
    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn external_cloud_cycle() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        verify_cloud_cycle(&src, std::env::var("FOREIGN_CLOUD_PREFIX").ok());
    }

    #[test]
    #[ignore = "Independent sources created by check.ps1"]
    fn legacy_cloud_cycle() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for version in ["AC1024", "AC1027"] {
            let src = std::fs::read(root.join(format!("{version}-ellipses.dwg"))).unwrap();
            let prefix = root.join(format!("{version}-cloud"));
            verify_cloud_cycle(&src, Some(prefix.to_str().unwrap().to_owned()));
        }
    }

    fn verify_cloud_cycle(src: &[u8], prefix: Option<String>) {
        let add = [
            vec![0, 1, 0],
            1800000000u64.to_le_bytes().to_vec(),
            note(1, "SALON 01\nÖlçü {A}"),
        ]
        .concat();
        let drawn = clouds(&src, &add).unwrap();
        let id = 0x50u64.to_le_bytes().to_vec();
        let edit = [vec![1], id.clone(), note(3, "Bölüm 2\nÖlçü {B}")].concat();
        let delete = [vec![2], id].concat();
        let changed = clouds(&drawn, &edit).unwrap();
        let erased = clouds(&changed, &delete).unwrap();
        assert!(clouds(&erased, &delete).is_err());
        assert!(clouds(&drawn, &edit[..8]).is_err());
        assert!(clouds(&drawn, &[vec![2], 0x53u64.to_le_bytes().to_vec()].concat()).is_err());
        let repeated = clouds(&drawn, &add).unwrap();
        let one = clouds(&repeated, &delete).unwrap();
        assert_eq!(definitions(&crate::external::drawing_document(&one).unwrap()).unwrap(), vec![0x54]);
        // Delete only the middle definition and prove that neither neighboring
        // group, its original raw offsets nor the remaining INSERT order changed.
        let mut batch = add.clone();
        batch[1] = 3;
        for (color, value) in [(2, "Orta"), (3, "Son")] {
            batch.extend(note(color, value));
        }
        let three = clouds(&src, &batch).unwrap();
        let two = clouds(&three, &[vec![2], 0x56u64.to_le_bytes().to_vec()].concat()).unwrap();
        let doc = crate::external::drawing_document(&two).unwrap();
        assert_eq!(definitions(&doc).unwrap(), vec![0x4e, 0x5a]);
        assert_eq!(&notes::members(&doc)[5..], &[0x53, 0x5f]);
        let source = Sections::extract(&three).unwrap();
        let result = Sections::extract(&two).unwrap();
        let offsets = read_handles(&source.data[HANDLES]).unwrap();
        let actual = read_handles(&result.data[HANDLES]).unwrap();
        for id in (0x4d..0x54).chain(0x5a..0x60) {
            assert_eq!(offsets[&id], actual[&id]);
            assert_eq!(
                record(&source.data[OBJECTS], offsets[&id]).unwrap(),
                record(&result.data[OBJECTS], actual[&id]).unwrap()
            );
        }
        let line_first = line(&src, [1., 2., 3., 4.], 7).unwrap();
        clouds(&line_first, &add).unwrap();
        line(&drawn, [1., 2., 3., 4.], 7).unwrap();
        let mixed = notes::boxes(&drawn, &[vec![1, 0], note(1, "Kutu")].concat(), false).unwrap();
        clouds(&mixed, &delete).unwrap();
        for (bytes, count) in [(&drawn, 1), (&changed, 1), (&erased, 0), (&repeated, 2)] {
            assert_eq!(&src[..6], &bytes[..6]);
            let catalog = crate::catalog::external_boxes(bytes).unwrap();
            let rows: serde_json::Value = serde_json::from_slice(&catalog).unwrap();
            assert_eq!(rows.as_array().unwrap().len(), count);
            assert!(crate::external::encode(bytes).is_ok());
            if !src.starts_with(b"AC1032") {
                assert!(crate::external::drawing_document(bytes).is_ok());
                assert!(crate::simple_plan::validated(bytes).is_err());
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
