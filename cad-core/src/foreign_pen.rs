//! Apply a whole freehand transaction to a qualified external model.
//! Only exact original marked strokes may disappear. No mutation is
//! published until the reconstructed document passes the same reader.
use super::*;
use acadrust::{types::Handle, CadDocument};

fn members(doc: &CadDocument) -> Vec<u64> {
    doc.model_space_entities()
        .map(|item| item.common().handle.value())
        .collect()
}

pub(super) fn erase_targets(doc: &CadDocument, payload: &[u8]) -> Result<Vec<u64>> {
    if payload.is_empty()
        || payload.len() > 384 * 1024
        || payload.iter().filter(|&&b| b == b'\n').count() >= 512
    {
        return Err("Invalid pen packet size".into());
    }
    let mut erased = Vec::new();
    for row in std::str::from_utf8(payload)?.split('\n').step_by(2) {
        let id: u64 = row.split(' ').nth(1).ok_or("Missing pen handle")?.parse()?;
        if id == 0 {
            continue;
        }
        let Some(EntityType::LwPolyline(p)) = doc.get_entity(Handle::new(id)) else {
            return Err("Not a pen".into());
        };
        if !p.common.reactors.is_empty() || !crate::pen::valid(doc, p) || erased.contains(&id) {
            return Err("Invalid pen erase".into());
        }
        erased.push(id);
    }
    if !erased.is_empty() {
        let sources = crate::hatch::referenced_sources(doc);
        if erased.iter().any(|&id| sources.contains(&Handle::new(id))) || !known_dependencies(doc)? {
            return Err("Protected pen dependencies".into());
        }
    }
    Ok(erased)
}

pub fn pens(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    let doc = crate::external::annotation_document(bytes)?;
    let erased = erase_targets(&doc, payload)?;
    write(bytes, payload, doc, &erased)
}

pub(super) fn write(
    bytes: &[u8], payload: &[u8], mut doc: CadDocument, erased: &[u64],
) -> Result<Vec<u8>> {
    let first = doc.header.handle_seed;
    let existing = doc.layers.get(NAME).map(|l| l.handle.value());
    let layers = layer_handles(&doc);
    let control = doc.header.layer_control_handle.value();
    let model = doc
        .block_records
        .get("*Model_Space")
        .ok_or("Missing model")?
        .handle
        .value();
    let old = members(&doc);
    let retained: Vec<_> = old
        .iter()
        .copied()
        .filter(|h| !erased.contains(h))
        .collect();
    if !(1..=MAX_HANDLE).contains(&first) || retained.len() + erased.len() != old.len() {
        return Err("Unsupported membership".into());
    }
    crate::pen::apply_batch(&mut doc, payload)?;
    let new = members(&doc);
    if !new.starts_with(&retained)
        || new.len() > MAX_MEMBERS
        // A complete erase must consume every original member. The owner
        // stream proof and the explicit empty-model readback still apply.
        || (new.is_empty() && (old.is_empty() || erased.len() != old.len()))
        || !DwgWriter::write_diagnostics(&doc).is_empty()
    {
        return Err("Unexpected pen membership".into());
    }
    let added = new.len() - retained.len();
    if added + erased.len() != std::str::from_utf8(payload)?.lines().count() / 2 {
        return Err("Unexpected command count".into());
    }
    let donor = DwgWriter::write_to_vec(&doc)?;
    let output = rewrite_members(
        bytes, &donor, model, control, &old, &new, &layers, existing, None,
    )?;
    let check = crate::external::annotation_document(&output)?;
    let expected_layer = existing.unwrap_or(first + added as u64);
    if members(&check) != new
        || check.header.handle_seed != first + added as u64 + u64::from(existing.is_none())
        || check.layers.get(NAME).map(|l| l.handle.value()) != Some(expected_layer)
        || !crate::pen::same(&doc, &check)
        || erased
            .iter()
            .any(|&h| check.get_entity(Handle::new(h)).is_some())
    {
        return Err("Pen readback mismatch".into());
    }
    for &id in &new[retained.len()..] {
        let h = Handle::new(id);
        let (Some(EntityType::LwPolyline(p)), Some(EntityType::LwPolyline(actual))) =
            (doc.get_entity(h), check.get_entity(h))
        else {
            return Err("Missing new stroke".into());
        };
        if !crate::pen::valid(&check, actual)
            || p.common.color != actual.common.color
            || p.common.line_weight != actual.common.line_weight
            || actual.common.owner_handle.value() != model
            || actual.common.layer_handle.map(|l| l.value()) != Some(expected_layer)
        {
            return Err("Unexpected pen style or owner".into());
        }
    }
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    #[ignore = "check.ps1 creates independent DWGs"]
    fn external_pen_transaction() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        verify_pen_cycle(&src, std::env::var("PEN_CHECK_PREFIX").ok());
    }

    #[test]
    #[ignore = "check.ps1 creates independent DWGs"]
    fn legacy_pen_transactions() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for version in ["AC1024", "AC1027"] {
            let src = std::fs::read(root.join(format!("{version}-ellipses.dwg"))).unwrap();
            verify_pen_cycle(&src, Some(root.join(format!("{version}-pen")).to_str().unwrap().to_owned()));
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies the inverted filter"]
    fn inverse_clip_pen() {
        use std::io::Write;
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let src = std::fs::read(root.join("clip-inverse.dwg")).unwrap();
        let drawn = pens(&src, b"1 0 1 0 1 2 1 4.5 5 4.5\nPEN 30").unwrap();
        let rows: serde_json::Value =
            serde_json::from_slice(&crate::catalog::external_pens(&drawn).unwrap()).unwrap();
        let id = rows[0]["handle"].as_u64().unwrap();
        let erase = format!("1 {id} 1 0 1 2 1 4.5 5 4.5\nERASE_PEN");
        let erased = pens(&drawn, erase.as_bytes()).unwrap();
        assert_eq!(crate::catalog::external_pens(&erased).unwrap(), b"[]");
        let original = crate::external::annotation_document(&src).unwrap();
        for (stage, bytes) in [("drawn", drawn), ("erased", erased)] {
            let doc = crate::external::annotation_document(&bytes).unwrap();
            assert_eq!(crate::filter::inverse_records(&doc).unwrap(),
                       crate::filter::inverse_records(&original).unwrap());
            std::fs::File::create_new(root.join(format!("clip-inverse-pen-{stage}.dwg")))
                .unwrap().write_all(&bytes).unwrap();
        }
    }

    fn verify_pen_cycle(src: &[u8], prefix: Option<String>) {
        let batch=b"1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30\n3 0 1 0 1 3 10 30 30 50 50 70\nPENWIDTHS 1.5 3 2";
        let drawn = pens(&src, batch).unwrap();
        let doc = crate::external::annotation_document(&drawn).unwrap();
        let id = members(&doc)[5];
        let erase = format!("1 {id} 1 0 1 3 10 20 30 40 50 60\nERASE_PEN");
        let mut linked = doc.clone();
        let mut hatch = acadrust::entities::Hatch::solid();
        let mut path = acadrust::entities::BoundaryPath::external();
        path.boundary_handles.push(Handle::new(id));
        hatch.paths.push(path);
        linked.add_entity(EntityType::Hatch(Box::new(hatch))).unwrap();
        assert!(erase_targets(&linked, erase.as_bytes()).is_err());
        assert!(linked.get_entity(Handle::new(id)).is_some());
        assert_eq!(erase_targets(&doc, erase.as_bytes()).unwrap(), vec![id]);
        assert!(pens(&drawn, erase.replace("50 60", "50 61").as_bytes()).is_err());
        assert!(pens(&drawn, format!("{erase}\n{erase}").as_bytes()).is_err());
        assert!(pens(&drawn, b"1 72 1 0 1 2 0 0 200 0\nERASE_PEN").is_err());
        let split =
            format!("{erase}\n1 0 1 0 1 2 10 20 20 30\nPEN 30\n1 0 1 0 1 2 40 50 50 60\nPEN 30");
        let stale = split.replace("50 60", "50 61");
        assert!(Markup::Pen.attempt(&drawn, stale.as_bytes()).is_err());
        let cut = Markup::Pen.attempt(&drawn, split.as_bytes()).unwrap().unwrap();
        let after = crate::external::annotation_document(&cut).unwrap();
        assert_eq!(members(&after).len(), 8);
        assert!(after.get_entity(Handle::new(id)).is_none());
        let deleted = pens(&drawn, erase.as_bytes()).unwrap();
        assert_eq!(members(&crate::external::annotation_document(&deleted).unwrap()).len(), 6);
        for (candidate, expected) in [(&drawn, 2), (&cut, 3), (&deleted, 1)] {
            assert_eq!(&candidate[..6], &src[..6]);
            let catalog = crate::catalog::external_pens(candidate).unwrap();
            let entries: serde_json::Value = serde_json::from_slice(&catalog).unwrap();
            assert_eq!(entries.as_array().unwrap().len(), expected);
            assert!(crate::external::encode(candidate).is_ok());
            assert!(crate::simple_plan::validated(candidate).is_err());
            if !src.starts_with(b"AC1032") {
                assert!(crate::external::annotation_document(candidate).is_ok());
                assert_eq!(crate::catalog::external_boxes(candidate).unwrap(), b"[]");
            }
        }
        if let Some(prefix) = prefix {
            use std::io::Write;
            for (stage, data) in [("drawn", &drawn), ("cut", &cut), ("deleted", &deleted)] {
                std::fs::File::create_new(format!("{prefix}-{stage}.dwg"))
                    .unwrap()
                    .write_all(data)
                    .unwrap();
            }
        }
        let base = line(&src, [1., 2., 3., 4.], 7).unwrap();
        assert!(pens(&base, batch).is_ok());
        assert!(line(&drawn, [1., 2., 3., 4.], 7).is_ok());
    }
}
