//! Preserve external source records while replacing the private block of
//! a DIMENSION or an INSERT-backed coordinate schedule.
use super::markup::{definitions, BlockDelta};
use super::*;
use crate::{dim_note, dim_packet, table_note, table_packet};
use acadrust::{types::Handle, CadDocument};
use std::collections::HashMap;

#[derive(Clone, Copy)]
enum Kind {
    Dimension,
    Table,
}

// Record count includes the definition, BLOCK and ENDBLK markers, but not
// the model-space reference. Only fully contiguous, privately owned
// definitions can be retired.
#[derive(Clone, Copy)]
struct Picture {
    block: u64,
    records: usize,
}
impl Picture {
    fn checked(doc: &CadDocument, owner: Handle, members: &[Handle]) -> Result<Self> {
        let block = owner.value();
        let b = doc
            .block_records
            .iter()
            .find(|b| b.handle == owner)
            .ok_or("Unknown picture")?;
        let records = members.len() + 3;
        if block == 0
            || block > u32::MAX as u64
            || b.block_entity_handle.value() != block + 1
            || b.block_end_handle.value() != block + records as u64 - 1
            || members
                .iter()
                .map(|h| h.value())
                .ne(block + 2..block + records as u64 - 1)
        {
            return Err("Unexpected picture membership".into());
        }
        Ok(Self { block, records })
    }
}

pub(super) struct PictureChange {
    kind: Kind,
    target: u64,
    retired: Option<Picture>,
    created: Option<Picture>,
}

impl PictureChange {
    pub fn replaced(&self) -> Option<u64> {
        (self.retired.is_some() && self.created.is_some()).then_some(self.target)
    }
    pub fn validate(
        &self,
        delta: &BlockDelta,
        first: u64,
        appended: &[u64],
        removed: &mut Vec<u64>,
    ) -> Result<usize> {
        let mut expected = delta.before.clone();
        if self.created.is_none() {
            if removed.as_slice() != [self.target] {
                return Err("Wrong removed reference".into());
            }
        } else if !removed.is_empty() {
            return Err("Unexpected removed reference".into());
        }
        if let Some(old) = self.retired {
            if !expected.contains(&old.block) || !appended.is_empty() {
                return Err("Unexpected picture retirement".into());
            }
            expected.retain(|&id| id != old.block);
            removed.extend(old.block..old.block + old.records as u64);
        }
        let mut count = 0;
        if let Some(new) = self.created {
            // New dimensions allocate their model handle first. Tables allocate
            // their INSERT last. An edit retains the old model handle.
            let mut block = first;
            if self.retired.is_none() {
                let id = match self.kind {
                    Kind::Dimension => {
                        block += 1;
                        first
                    }
                    Kind::Table => first + new.records as u64,
                };
                if appended != [id] || self.target != id {
                    return Err("Unexpected picture reference".into());
                }
                count += 1;
            }
            if new.block != block {
                return Err("Unexpected picture allocation".into());
            }
            expected.push(block);
            count += new.records;
        }
        if expected != delta.after {
            return Err("Unexpected picture list".into());
        }
        Ok(count)
    }
}

pub fn dimensions(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    let (doc, records) = crate::external::annotation_input(bytes)?;
    write_dimension(bytes, payload, doc, records)?.ok_or_else(|| "Picture exceeds drawing limits".into())
}

pub(super) fn write_dimension(
    bytes: &[u8], payload: &[u8], doc: CadDocument, records: usize,
) -> Result<Option<Vec<u8>>> {
    rebuild(
        doc,
        records,
        bytes,
        payload,
        Kind::Dimension,
        dim_note::LAYER,
        dim_note::apply_in,
        |d| dim_packet::groups(d, true),
        |d, g| Picture::checked(d, g.block, &g.members),
    )
}
pub fn tables(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    let (doc, records) = crate::external::annotation_input(bytes)?;
    write_table(bytes, payload, doc, records)?.ok_or_else(|| "Picture exceeds drawing limits".into())
}

pub(super) fn write_table(
    bytes: &[u8], payload: &[u8], doc: CadDocument, records: usize,
) -> Result<Option<Vec<u8>>> {
    rebuild(
        doc,
        records,
        bytes,
        payload,
        Kind::Table,
        table_note::LAYER,
        table_note::apply_in,
        |d| table_packet::groups(d, true),
        |d, g| Picture::checked(d, g.block, &g.members),
    )
}

fn rebuild<G: PartialEq>(
    mut doc: CadDocument,
    records: usize,
    bytes: &[u8],
    payload: &[u8],
    kind: Kind,
    layer: &str,
    apply: fn(&mut CadDocument, &[u8]) -> crate::Result<()>,
    groups: fn(&CadDocument) -> crate::Result<HashMap<Handle, G>>,
    picture: fn(&CadDocument, &G) -> Result<Picture>,
) -> Result<Option<Vec<u8>>> {
    if !(10..=32778).contains(&payload.len()) {
        return Err("Invalid annotation packet".into());
    }
    let seed = doc.header.handle_seed;
    let style = doc.header.current_dimstyle_handle;
    let text = notes::standard_style(&doc)?;
    let existing = doc.layers.get(layer).map(|l| l.handle.value());
    let layers = layer_handles(&doc);
    let control = doc.header.layer_control_handle.value();
    let before = notes::members(&doc);
    let mut delta = BlockDelta {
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
        control: doc.header.block_control_handle.value(),
        before: definitions(&doc)?,
        after: vec![],
        picture: None,
        renumber: vec![],
    };
    let op = payload[0];
    let mut target = u64::from_le_bytes(payload[1..9].try_into()?);
    if op > 2 || (op == 0) != (target == 0) || !(1..=MAX_HANDLE).contains(&seed) || style.is_null()
    {
        return Err("Unqualified annotation source".into());
    }
    if records > MAX_RECORDS || (op == 0 && (doc.block_records.len() >= 130
        || (existing.is_none() && doc.layers.len() >= 64))) {
        return Ok(None);
    }
    let retired = if op == 0 {
        None
    } else {
        let group = groups(&doc)?
            .remove(&Handle::new(target))
            .ok_or("Unknown annotation")?;
        let old = picture(&doc, &group)?;
        let end = old.block + old.records as u64;
        if target >= seed
            || end > seed
            || !known_dependencies(&doc)?
        {
            return Err("Unqualified annotation target".into());
        }
        let mut ids = vec![target];
        ids.extend(old.block + 1..end);
        delta.shifted_markers(&doc, old.block)?;
        ids.extend(&delta.renumber);
        let mut all = ids.clone();
        all.push(old.block);
        notes::canonical_records(bytes, &mut doc, &ids, &all)?;
        Some(old)
    };
    apply(&mut doc, payload)?;
    delta.after = definitions(&doc)?;
    let after = notes::members(&doc);
    if op == 0 {
        target = *after.last().ok_or("Missing new annotation")?;
    }
    let expected = groups(&doc)?;
    let created = if op == 2 {
        None
    } else {
        Some(picture(
            &doc,
            expected
                .get(&Handle::new(target))
                .ok_or("Missing picture")?,
        )?)
    };
    let added = u64::from(existing.is_none())
        + u64::from(op == 0)
        + created.map_or(0, |g| g.records as u64);
    // Edits keep the model reference. Retire the actual old picture before
    // counting the new one, since coordinate rows and Z columns may change.
    let removed = retired.map_or(0, |p| p.records) + usize::from(op == 2);
    let retained = records.checked_sub(removed).ok_or("Invalid picture count")?;
    if retained + added as usize > MAX_RECORDS {
        return Ok(None);
    }
    delta.picture = Some(PictureChange {
        kind,
        target,
        retired,
        created,
    });
    if seed + added > MAX_HANDLE || !DwgWriter::write_diagnostics(&doc).is_empty() {
        return Err("Unsupported annotation output".into());
    }
    let donor = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let candidate = rewrite_members(
        bytes,
        &donor,
        delta.model,
        control,
        &before,
        &after,
        &layers,
        existing,
        Some(&delta),
    )?;
    let check = crate::external::annotation_document(&candidate)?;
    if notes::members(&check) != after
        || definitions(&check)? != delta.after
        || groups(&check)? != expected
        || check.header.handle_seed != seed + added
        || check.header.current_dimstyle_handle != style
        || notes::standard_style(&check)? != text
        || check.layers.get(layer).map(|l| l.handle.value()) != Some(existing.unwrap_or(seed))
    {
        return Err("Invalid annotation readback".into());
    }
    Ok(Some(candidate))
}
#[cfg(test)]
mod tests {
    use super::*;
    fn command(op: u8, target: u64, color: u8, body: &str) -> Vec<u8> {
        [
            vec![op],
            target.to_le_bytes().to_vec(),
            vec![color],
            body.as_bytes().to_vec(),
        ]
        .concat()
    }
    #[test]
    #[ignore = "check.ps1 supplies the inverted filter"]
    fn inverse_clip_pictures() {
        check_mixed_pictures(&["clip-inverse"]);
    }

    #[test]
    #[ignore = "check.ps1 supplies nested INSERT drawings"]
    fn mixed_source_pictures() {
        check_mixed_pictures(&["AC1032-blocks", "AC1027-blocks", "AC1024-blocks", "AC1032-byblock"]);
    }

    #[test]
    #[ignore = "check.ps1 supplies ordinary source dimensions"]
    fn mixed_dimension_pictures() {
        check_mixed_pictures(&["AC1032-aligned", "AC1024-dimension"]);
    }

    fn check_mixed_pictures(names: &[&str]) {
        use std::io::Write;
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for name in names {
            let source = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            let original = crate::external::drawing_document(&source).unwrap();
            let mut cloud = vec![0, 1, 0];
            cloud.extend(1800000000u64.to_le_bytes());
            crate::simple_plan::numbers(&mut cloud, &[10., 10., 90., 40.]).unwrap();
            cloud.extend([1, 1, 0, b'A']);
            let marked = clouds(&source, &cloud).unwrap();
            let measured = dimensions(&marked, &command(0, 0, 3, "4 0 5 3 0 0 30 40 50 20\n")).unwrap();
            let combined = tables(&measured, &command(0, 0, 7, "7 0 2 2 10 70 12.34567 -6\n")).unwrap();
            let doc = crate::external::drawing_document(&combined).unwrap();
            let outline = crate::cloud_packet::groups(&doc, true).unwrap().into_values().next().unwrap().cloud.value();
            let dim = crate::dim_packet::groups(&doc, true).unwrap().into_keys().next().unwrap().value();
            let table = crate::table_packet::groups(&doc, true).unwrap().into_keys().next().unwrap().value();
            let without_cloud = clouds(&combined, &[vec![2], outline.to_le_bytes().to_vec()].concat()).unwrap();
            let without_dim = dimensions(&without_cloud, &command(2, dim, 3, "")).unwrap();
            let removed = tables(&without_dim, &command(2, table, 7, "")).unwrap();
            let before = Sections::extract(&source).unwrap();
            let offsets = read_handles(&before.data[HANDLES]).unwrap();
            for (stage, bytes) in [("combined", combined), ("removed", removed)] {
                let after = Sections::extract(&bytes).unwrap();
                let actual = read_handles(&after.data[HANDLES]).unwrap();
                for (id, offset) in &offsets {
                    if [original.header.block_control_handle.value(), original.header.layer_control_handle.value(),
                        original.block_records.get("*Model_Space").unwrap().handle.value()].contains(id) {
                        continue;
                    }
                    assert_eq!(record(&before.data[OBJECTS], *offset).unwrap(),
                               record(&after.data[OBJECTS], actual[id]).unwrap(), "{name}: {id:X}");
                }
                std::fs::File::create_new(root.join(format!("{name}-{stage}.dwg")))
                    .unwrap().write_all(&bytes).unwrap();
            }
        }
    }

    #[test]
    #[ignore = "Independent sources created by check.ps1"]
    fn legacy_picture_cycles() {
        let root = std::env::var("VERSION_FIXTURES").unwrap();
        for version in ["AC1024", "AC1027"] {
            let src = std::fs::read(format!("{root}/{version}-ellipses.dwg")).unwrap();
            assert_eq!(&src[..6], version.as_bytes());
            let table = format!("{root}/{version}-schedule");
            verify_external_schedule_cycle(&src, Some(table.clone()));
            verify_external_full_schedule(&src, Some(table));
            verify_external_dimension_cycle(&src, Some(format!("{root}/{version}-dim")));
        }
    }

    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn external_full_schedule() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        verify_external_full_schedule(&src, std::env::var("FOREIGN_TABLE_PREFIX").ok());
    }

    fn verify_external_full_schedule(src: &[u8], prefix: Option<String>) {
        let mut body = String::from("7 1 0.125 256 0 85");
        for i in 1..=255 {
            body.push_str(&format!(" {i} -{i}"));
        }
        body.push('\n');
        body.push_str(&vec!["-"; 255].join(" "));
        let large = tables(src, &command(0, 0, 7, &body)).unwrap();
        let doc = crate::external::drawing_document(&large).unwrap();
        let id = notes::members(&doc)[5];
        assert_eq!(id, 0x4e + 1289);
        let small = tables(&large, &command(1, id, 7, "7 0 2 2 10 70 12.34567 -6\n")).unwrap();
        let clean = tables(&small, &command(2, id, 7, "")).unwrap();
        assert_eq!(notes::members(&crate::external::drawing_document(&clean).unwrap()).len(), 5);
        let first = crate::external::drawing_document(&clean).unwrap().header.handle_seed;
        assert!(first > 255);
        let drawn = line(&clean, [1., 2., 3., 4.], 7).unwrap();
        let changed = change(&drawn, first, Some(([2., 3., 5., 6.], 3))).unwrap();
        let erased = change(&changed, first, None).unwrap();
        let ink = pens(&erased, b"1 0 1 0 1 2 10 10 110 110\nPEN 30").unwrap();
        let key = crate::external::drawing_document(&ink).unwrap().header.handle_seed;
        let mut add = vec![1, 0];
        crate::simple_plan::numbers(&mut add, &[10., 10., 90., 40.]).unwrap();
        add.extend_from_slice(&[1, 1, 0, b'A']);
        let boxed = boxes(&ink, &add, false).unwrap();
        let removed = boxes(
            &boxed,
            &[key.to_le_bytes().to_vec(), vec![2]].concat(),
            true,
        )
        .unwrap();
        assert_eq!(notes::members(&crate::external::drawing_document(&removed).unwrap()).len(), 6);
        if let Some(prefix) = &prefix {
            use std::io::Write;
            for (stage, bytes) in [("large", large), ("small", small), ("clean", clean)] {
                std::fs::File::create_new(format!("{prefix}-{stage}.dwg"))
                    .unwrap()
                    .write_all(&bytes)
                    .unwrap();
            }
        }
    }
    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn external_schedule_cycle() {
        let source = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        verify_external_schedule_cycle(&source, std::env::var("FOREIGN_TABLE_PREFIX").ok());
    }

    fn verify_external_schedule_cycle(source: &[u8], prefix: Option<String>) {
        let xy = command(0, 0, 7, "7 0 2 2 10 70 12.34567 -6\n");
        let xyz = command(
            1,
            0x5e,
            7,
            "7 1 3 4 100 200 100.1256 345.7891 400.5 213.875 617.25 406.5\n0 - -12.375",
        );
        let delete = command(2, 0x5e, 7, "");
        let added = tables(source, &xy).unwrap();
        let edited = tables(&added, &xyz).unwrap();
        let removed = Markup::Table.attempt(&edited, &delete).unwrap().unwrap();
        assert!(Markup::Table.attempt(&removed, &delete).is_err());
        assert!(tables(&added, &command(2, 0x4e, 7, "")).is_err());
        assert!(tables(&added, &xyz[..xyz.len() - 8]).is_err());
        for (data, count) in [(&added, 1), (&edited, 1), (&removed, 0)] {
            assert!(crate::external::encode(data).is_ok());
            assert!(crate::simple_plan::validated(data).is_err());
            let catalog = crate::catalog::external_tables(data).unwrap();
            let rows: serde_json::Value = serde_json::from_slice(&catalog).unwrap();
            assert_eq!(rows.as_array().unwrap().len(), count);
        }
        let repeated = tables(&added, &xy).unwrap();
        let one = tables(&repeated, &delete).unwrap();
        let doc = crate::external::drawing_document(&one).unwrap();
        assert_eq!(crate::table_packet::groups(&doc, true).unwrap().len(), 1);
        let mixed = dimensions(&added, &command(0, 0, 3, "4 0 5 3 0 0 30 40 50 20\n")).unwrap();
        let edited_mixed = tables(&mixed, &xyz).unwrap();
        tables(&edited_mixed, &delete).unwrap();
        if let Some(prefix) = &prefix {
            use std::io::Write;
            for (stage, bytes) in [("xy", added), ("xyz", edited), ("removed", removed)] {
                std::fs::File::create_new(format!("{prefix}-{stage}.dwg"))
                    .unwrap()
                    .write_all(&bytes)
                    .unwrap();
            }
        }
    }

    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn mixed_dimensions_keep_source_records() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        let mut cloud = vec![0, 1, 0];
        cloud.extend(1800000000u64.to_le_bytes());
        crate::simple_plan::numbers(&mut cloud, &[10., 10., 90., 40.]).unwrap();
        cloud.extend([1, 1, 0, b'A']);
        let base = clouds(&src, &cloud).unwrap();
        let add = command(0, 0, 3, "4 0 5 3 0 0 30 40 50 20\n");
        let drawn = dimensions(&base, &add).unwrap();
        assert!(dimensions(&drawn, &command(1, 0x55, 3, "3 0 5 3 0 0 30 40 50 20\n")).is_err());
        assert!(Markup::Dimension.attempt(&drawn, &command(2, 0x50, 1, "")).is_err());
        assert!(Markup::Cloud.attempt(&drawn, &command(2, 0x55, 1, "")[..9]).is_err());
        assert!(dimensions(&drawn, &add[..9]).is_err());
        let delete = [vec![2], 0x50u64.to_le_bytes().to_vec()].concat();
        let no_cloud = Markup::Cloud.attempt(&drawn, &delete).unwrap().unwrap();
        assert!(Markup::Cloud.attempt(&no_cloud, &delete).is_err());
        let with_line = line(&no_cloud, [1., 2., 3., 4.], 1).unwrap();
        let remove = command(2, 0x55, 3, "");
        let result = Markup::Dimension.attempt(&with_line, &remove).unwrap().unwrap();
        assert!(Markup::Dimension.attempt(b"AC1018", &remove).unwrap().is_none());
        let original = Sections::extract(&src).unwrap();
        let saved = Sections::extract(&result).unwrap();
        let offsets = read_handles(&original.data[HANDLES]).unwrap();
        let actual = read_handles(&saved.data[HANDLES]).unwrap();
        for (&id, &offset) in &offsets {
            if matches!(id, 1 | 2 | 0x40) {
                continue;
            }
            assert_eq!(actual[&id], offset);
            assert_eq!(
                record(&original.data[OBJECTS], offset).unwrap(),
                record(&saved.data[OBJECTS], offset).unwrap()
            );
        }
    }
    #[test]
    #[ignore = "Independent source created by check.ps1"]
    fn external_dimension_cycle() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        verify_external_dimension_cycle(&src, std::env::var("FOREIGN_DIM_PREFIX").ok());
    }

    fn verify_external_dimension_cycle(src: &[u8], prefix: Option<String>) {
        let mut data = src.to_vec();
        for (stage, op, color, body) in [
            ("added", 0, 1, "3 0 5 3 0 0 30 40 50 20\n"),
            ("aligned", 0, 3, "4 0 5 3 0 0 30 40 50 20\n"),
            ("edited", 1, 5, "3 0 5 3 0 0 30 40 15 70\n"),
            ("removed", 2, 5, ""),
            ("clean", 2, 3, ""),
        ] {
            let id = if op == 0 {
                0
            } else if stage == "clean" {
                0x56
            } else {
                0x4e
            };
            data = dimensions(&data, &command(op, id, color, body))
                .unwrap_or_else(|e| panic!("{stage}: {e}"));
            assert!(crate::external::encode(&data).is_ok());
            assert!(crate::simple_plan::validated(&data).is_err());
            let catalog = crate::catalog::external_lines(&data).unwrap();
            let rows: serde_json::Value = serde_json::from_slice(&catalog).unwrap();
            let count = match stage { "clean" => 0, "aligned" | "edited" => 2, _ => 1 };
            assert_eq!(rows.as_array().unwrap().len(), count);
            if let Some(p) = &prefix {
                use std::io::Write;
                std::fs::File::create_new(format!("{p}-{stage}.dwg"))
                    .unwrap()
                    .write_all(&data)
                    .unwrap();
            }
        }
    }
}
