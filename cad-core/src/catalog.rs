//! Editable model-space items in the order consumed by the Android tools.
//! This is a selection index. Each writer checks ownership again at mutation time.
use crate::{simple_plan, Result};
use acadrust::{entities::Dimension, types::Color, CadDocument, EntityType};
use serde_json::{json, Value};

const BAD: &str = "Düzenlenebilir öğeler doğrulanamadı.";
const MAX: usize = 16 * 1024 * 1024;

fn row(
    doc: &CadDocument,
    item: &EntityType,
    operation: i32,
    line_layer: &str,
    visible_layer: u64,
) -> Result<Option<Value>> {
    if operation == 3 && doc.version <= acadrust::types::DxfVersion::AC1021
        && !matches!(item, EntityType::Line(_) | EntityType::LwPolyline(_))
        && item.common().layer != crate::dim_note::LAYER { return Ok(None); }
    let common = item.common();
    if matches!(operation, 3 | 8) && !common.reactors.is_empty() { return Ok(None); }
    let color = match common.color {
        Color::Index(i) if crate::line_change::palette(i32::from(i)) => u16::from(i),
        Color::ByLayer if operation == 3 && line_layer == crate::foreign::NAME
            && common.layer != line_layer && matches!(item, EntityType::Line(_) | EntityType::LwPolyline(_)) => 256,
        _ => return Ok(None),
    };
    let handle = common.handle.value();
    let (kind, height, closed, points) = match (operation, item) {
        (3, EntityType::Line(l))
            if (common.layer == line_layer
                || (line_layer == crate::foreign::NAME
                    && crate::line_change::check_visible_member(doc, &common.layer, common.handle, visible_layer).is_ok()))
                && l.start.z == 0. && l.end.z == 0. =>
        {
            (
                0,
                0.,
                0,
                vec![vec![l.start.x, l.start.y], vec![l.end.x, l.end.y]],
            )
        }
        (3, EntityType::LwPolyline(p)) if (line_layer == crate::foreign::NAME || common.layer == crate::foreign::NAME)
            && crate::foreign::visible_path(doc, common.handle, visible_layer).is_ok() => {
            let points = p.vertices.iter().map(|v| vec![v.location.x, v.location.y]).collect();
            (1, 0., i32::from(p.is_closed), points)
        }
        (3, EntityType::Dimension(d)) if common.layer == crate::dim_note::LAYER => {
            let (kind, a, b) = match &**d {
                Dimension::Linear(v) => (3, v.first_point, v.second_point),
                Dimension::Aligned(v) => (4, v.first_point, v.second_point),
                _ => return Err(BAD.into()),
            };
            let block = doc.block_records.get(&d.base().block_name).ok_or(BAD)?;
            let Some(EntityType::MText(t)) =
                doc.get_entity(*block.entity_handles.last().ok_or(BAD)?)
            else {
                return Err(BAD.into());
            };
            (kind, t.height, 0, vec![vec![a.x, a.y], vec![b.x, b.y]])
        }
        (7, EntityType::Insert(i)) if common.layer == crate::table_note::LAYER => {
            let block = doc.block_records.get(&i.block_name).ok_or(BAD)?;
            let xyz = i.block_name.starts_with("OCC_XYZ_");
            let cols = if xyz { 4 } else { 3 };
            let cells = &block.entity_handles;
            let rows = (cells.len() - cols - 2) / (cols + 1);
            let mut points = vec![vec![i.insert_point.x, i.insert_point.y]];
            let grid = cols + rows + 2;
            let Some(EntityType::MText(first)) = doc.get_entity(cells[grid]) else {
                return Err(BAD.into());
            };
            for row in cells[grid + cols..].chunks_exact(cols) {
                let mut point = Vec::new();
                for id in &row[1..] {
                    let Some(EntityType::MText(t)) = doc.get_entity(*id) else {
                        return Err(BAD.into());
                    };
                    if t.value != "-" {
                        point.push(t.value.parse::<f64>().map_err(|_| BAD)?);
                    }
                }
                points.push(point);
            }
            (7, first.height, i32::from(xyz), points)
        }
        (8, EntityType::LwPolyline(p)) if crate::pen::valid(doc, p) => {
            let weight = common.line_weight.value();
            let points: Vec<_> = p
                .vertices
                .iter()
                .map(|v| [v.location.x, v.location.y])
                .collect();
            let mut entry = json!({"handle":handle,"layerHandle":common.layer_handle.ok_or(BAD)?.value().to_string(),"marked":1,"color":color,"width": crate::pen::catalog_width(weight),"points":points});
            if weight == 0 {
                entry["widths"] = json!(p
                    .vertices
                    .iter()
                    .map(|v| if p.constant_width > 0. {
                        p.constant_width
                    } else {
                        v.start_width
                    })
                    .collect::<Vec<_>>());
            }
            return Ok(Some(entry));
        }
        _ => return Ok(None),
    };
    let mut entry = json!({
        "handle": format!("{handle:X}"), "color": color, "kind": kind,
        "height": height, "closed": closed, "points": points
    });
    if let EntityType::Dimension(d) = item {
        let location = d.base().definition_point;
        entry["dimensionPoint"] = json!([location.x, location.y]);
    }
    if operation == 3 {
        let layer = common.layer_handle.ok_or(BAD)?;
        entry["layerHandle"] = json!(layer.value().to_string());
        if color == 256 {
            if let Some((r,g,b)) = doc.layers.get(&common.layer).ok_or(BAD)?.color.rgb() {
                entry["layerRgb"] = json!(u32::from_be_bytes([0,r,g,b]));
            }
        }
    }
    Ok(Some(entry))
}

pub(crate) fn list(bytes: &[u8], operation: i32) -> Result<Vec<u8>> {
    if !matches!(operation, 0 | 3 | 7 | 8) {
        return Err(BAD.into());
    }
    let (doc, _) = simple_plan::validated(bytes)?;
    render(&doc, operation, "OpenCadCloud", false)
}

// A validated drawing may have no editable geometry. Check ambiguous targets
// before rendering so an incomplete catalog cannot look like an empty one.
#[cfg(test)]
pub(crate) fn external_lines(bytes: &[u8]) -> Result<Vec<u8>> {
    external_drafts(bytes, false)
}

// Android filters this catalog against the live layer selection. A cached
// entry alone never authorizes a write to a switched-off layer.
pub(crate) fn display_lines(bytes: &[u8]) -> Result<Vec<u8>> {
    external_drafts(bytes, true)
}

fn external_drafts(bytes: &[u8], include_off: bool) -> Result<Vec<u8>> {
    let doc = crate::external::line_document(bytes)?;
    let name = crate::foreign::NAME;
    for item in doc.model_space_entities() {
        if matches!(item, EntityType::Line(_) | EntityType::Dimension(_) | EntityType::LwPolyline(_)) {
            let c = item.common();
            // The external reader accepts only verified hatch reactors on boundaries.
            if !c.reactors.is_empty() && matches!(item, EntityType::Line(_) | EntityType::LwPolyline(_)) {
                continue;
            }
            // drawing_document already validated each text frame against its
            // MTEXT owner. Return an empty draft list for a box-only model
            // so the generic path picker cannot expose the frame separately.
            if c.layer == crate::box_note::LAYER && matches!(item, EntityType::LwPolyline(_)) {
                continue;
            }
            if c.layer == crate::dim_note::LAYER {
                continue;
            }
            let layer = doc.layers.get(&c.layer).ok_or(BAD)?;
            if c.handle.value() > i64::MAX as u64 {
                return Err(BAD.into());
            }
            if c.layer != name && layer.is_visible() && !layer.is_locked()
                && !matches!(c.color, Color::ByLayer | Color::ByBlock)
            {
                // Both catalogs omit indexed colors outside the editing palette.
                // Keep unknown dimensions and non-indexed styles on the strict path.
                if matches!(item, EntityType::Line(_) | EntityType::LwPolyline(_))
                    && matches!(c.color, Color::Index(i) if !crate::line_change::palette(i32::from(i)))
                {
                    continue;
                }
                // A read-only primitive must not force an otherwise complete
                // catalog through the compatibility reader. Keep style failures
                // and unrecognized dimensions on the original fallback path.
                let read_only = match item {
                    EntityType::Line(l) => l.start.z != 0. || l.end.z != 0. || l.thickness != 0.,
                    EntityType::LwPolyline(p) => !crate::foreign::plain_geometry(p),
                    _ => false,
                };
                if read_only {
                    crate::line_change::check_style(&doc, &c.layer, c.handle)?;
                    continue;
                }
                if matches!(item, EntityType::LwPolyline(_)) {
                    crate::foreign::editable_path(&doc, c.handle)?;
                } else {
                    crate::line_change::check_member(&doc, &c.layer, c.handle)?;
                }
            }
        }
    }
    render(&doc, 3, name, include_off)
}

pub(crate) fn external_pens(bytes: &[u8]) -> Result<Vec<u8>> {
    let doc = crate::external::annotation_document(bytes)?;
    render(&doc, 8, crate::foreign::NAME, false)
}

pub(crate) fn external_boxes(bytes: &[u8]) -> Result<Vec<u8>> {
    let doc = crate::external::annotation_document(bytes)?;
    render(&doc, 0, crate::foreign::NAME, false)
}

pub(crate) fn external_tables(bytes: &[u8]) -> Result<Vec<u8>> {
    let doc = crate::external::annotation_document(bytes)?;
    render(&doc, 7, crate::foreign::NAME, false)
}

fn render(doc: &CadDocument, operation: i32, line_layer: &str, include_off: bool) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    if operation == 0 {
        crate::note_catalog::append(doc, &mut out)?;
    } else {
        out.push(b'[');
        let model = doc.block_records.get("*Model_Space").ok_or(BAD)?;
        let protected = crate::hatch::referenced_sources(doc);
        for &id in model.entity_handles.iter().rev() {
            if protected.contains(&id) { continue; }
            let item = doc.get_entity(id).ok_or(BAD)?;
            let visible_layer = if include_off && matches!(item, EntityType::Line(_) | EntityType::LwPolyline(_)) {
                doc.layers.get(&item.common().layer).filter(|layer| layer.is_off())
                    .map_or(0, |layer| layer.handle.value())
            } else { 0 };
            if let Some(value) = row(doc, item, operation, line_layer, visible_layer)? {
                if out.len() > 1 {
                    out.push(b',')
                }
                serde_json::to_writer(&mut out, &value).map_err(|_| BAD)?;
                if out.len() >= MAX {
                    return Err(BAD.into());
                }
            }
        }
        out.push(b']');
    }
    if out.len() > MAX {
        return Err(BAD.into());
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn compact_visible_layer_is_bound_to_the_existing_entity() -> std::result::Result<(), Box<dyn std::error::Error>> {
        use crate::foreign::{try_visible_line_change, try_visible_paths};
        use acadrust::{entities::{Line, LwPolyline}, tables::Layer, types::{DxfVersion, Vector2}, DwgWriter};
        let mut doc = CadDocument::with_version(DxfVersion::AC1024);
        let mut review = Layer::new("Review");
        review.turn_off();
        doc.layers.add(review)?;
        doc.assign_table_entry_handles();
        let layer = doc.layers.get("Review").unwrap().handle.value();
        let mut line = Line::from_coords(0., 0., 0., 2., 0., 0.);
        line.common.layer = "Review".into();
        let line_id = doc.add_entity(EntityType::Line(line))?.value();
        let mut path = LwPolyline::from_points(vec![Vector2::new(0., 2.), Vector2::new(2., 2.)]);
        path.common.layer = "Review".into();
        let path_id = doc.add_entity(EntityType::LwPolyline(path))?.value();
        let source = DwgWriter::write_to_vec(&doc)?;
        assert_eq!(external_lines(&source)?, b"[]");
        let rows: Vec<Value> = serde_json::from_slice(&display_lines(&source)?)?;
        assert_eq!(rows.len(), 2);
        assert!(rows.iter().all(|r| r["layerHandle"] == layer.to_string()));
        let xy = [0., 0., 4., 0.];
        let mut cmd = vec![1];
        cmd.extend(path_id.to_le_bytes());
        cmd.extend([0, 0]);
        for v in [0f64, 2., 4., 2.] { cmd.extend(v.to_le_bytes()); }
        for bad in [0, layer + 1] {
            assert!(try_visible_line_change(&source, line_id, xy, 256, false, bad).is_err());
            assert!(try_visible_paths(&source, &cmd, bad).is_err());
        }
        let moved = try_visible_line_change(&source, line_id, xy, 256, false, layer)?.unwrap();
        let saved = try_visible_paths(&moved, &cmd, layer)?.unwrap();
        assert_eq!(external_lines(&saved)?, b"[]");
        let reopened = crate::external::line_document(&saved)?;
        assert!(reopened.layers.get("Review").unwrap().is_off());
        cmd[0] = 2;
        let removed = try_visible_paths(&saved, &cmd, layer)?.unwrap();
        let empty = try_visible_line_change(&removed, line_id, xy, 256, true, layer)?.unwrap();
        assert_eq!(display_lines(&empty)?, b"[]");
        for locked in [false, true] {
            let flags = &mut doc.layers.get_mut("Review").unwrap().flags;
            flags.locked = locked;
            flags.frozen = !locked;
            let protected = DwgWriter::write_to_vec(&doc)?;
            assert_eq!(display_lines(&protected)?, b"[]");
            assert!(try_visible_line_change(&protected, line_id, xy, 256, false, layer).is_err());
        }
        Ok(())
    }

    fn entries(data: &[u8], op: i32) -> Value {
        serde_json::from_slice(&list(data, op).unwrap()).unwrap()
    }
    fn packet(body: &str) -> Vec<u8> {
        let mut data = vec![0; 9];
        data.push(3);
        data.extend_from_slice(body.as_bytes());
        data
    }
    #[test]
    #[ignore = "check.ps1 supplies the independent ACadSharp DWG"]
    fn mixed_editable_and_read_only_primitives() {
        check_mixed("mixed-edit");
    }

    #[test]
    #[ignore = "check.ps1 supplies the independent ACadSharp DWG"]
    fn mixed_palette_preserves_read_only_colors() {
        let (before, after) = check_mixed("mixed-palette");
        for bytes in [&before, &after] {
            let doc = crate::external::line_document(bytes).unwrap();
            let mut protected = 0;
            for item in doc.model_space_entities() {
                let c = item.common();
                match (item, &c.color) {
                    (EntityType::Line(l), Color::Index(42)) => {
                        assert_eq!([l.start.x, l.start.y, l.end.x, l.end.y], [10., 110., 110., 110.]);
                        assert!(crate::foreign::change(bytes, c.handle.value(), None).is_err());
                        protected |= 1;
                    }
                    (EntityType::LwPolyline(p), Color::Index(120)) => {
                        assert_eq!(p.vertices.len(), 2);
                        assert!(crate::foreign::editable_path(&doc, c.handle).is_err());
                        protected |= 2;
                    }
                    _ => {}
                }
            }
            assert_eq!(protected, 3);
        }
    }

    fn check_mixed(sample: &str) -> (Vec<u8>, Vec<u8>) {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let bytes = std::fs::read(root.join(format!("{sample}.dwg"))).unwrap();
        let rows: Vec<Value> = serde_json::from_slice(&external_lines(&bytes).unwrap()).unwrap();
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0]["points"], json!([[10., 60.], [110., 60.]]));
        assert_eq!(rows[1]["closed"], 0);
        assert_eq!(rows[2]["closed"], 1);
        let id = u64::from_str_radix(rows[0]["handle"].as_str().unwrap(), 16).unwrap();
        let changed = crate::foreign::change(&bytes, id, Some(([10., 60., 110., 62.], 3))).unwrap();
        let updated: Vec<Value> = serde_json::from_slice(&external_lines(&changed).unwrap()).unwrap();
        assert_eq!(updated[0]["points"], json!([[10., 60.], [110., 62.]]));
        assert_eq!(updated[1..], rows[1..]);
        (bytes, changed)
    }

    #[test]
    #[ignore = "check.ps1 supplies the independent ACadSharp DWG"]
    fn external_lines_use_decimal_layer_handles_and_hex_entity_handles() {
        let src = std::fs::read(std::env::var("ELLIPSE_SOURCE").unwrap()).unwrap();
        let first = crate::foreign::line(&src, [1., 2., 3., 4.], 30).unwrap();
        let next = crate::foreign::line(&first, [5., 6., 7., 8.], 7).unwrap();
        let rows: Vec<Value> = serde_json::from_slice(&external_lines(&next).unwrap()).unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["handle"], "4F");
        assert_eq!(rows[1]["handle"], "4D");
        for row in rows {
            assert_eq!(row["layerHandle"], "78"); // 0x4E
        }
    }

    #[test]
    fn external_tables_keep_grid_members_and_insert_catalog_identity() -> Result<()> {
        for (body, xyz, points) in [
            (
                "7 0 3 2 10 70 12.34567 -6\n",
                0,
                json!([[10., 70.], [12.3457, -6.]]),
            ),
            (
                "7 1 3 3 100 200 1 2 3 4\n- -5.5",
                1,
                json!([[100., 200.], [1., 2.], [3., 4., -5.5]]),
            ),
        ] {
            let bytes = crate::table_note::apply(&crate::blank()?, &packet(body))?;
            let mut doc = crate::read(&bytes)?;
            let groups = crate::table_packet::groups(&doc, true)?;
            let (&id, group) = groups.iter().next().unwrap();
            let layer = doc.layers.get(crate::table_note::LAYER).unwrap().handle;
            let preview = crate::external::encode(&bytes)?;
            assert!(preview.starts_with(b"OCS1"));
            let mut expected = 1u32.to_le_bytes().to_vec();
            expected.extend_from_slice(&id.value().to_le_bytes());
            expected.extend_from_slice(&[1, 3, 0, 0, 0, 7, 14]);
            expected.extend_from_slice(&layer.value().to_le_bytes());
            expected.push(1);
            expected.extend_from_slice(&group.data);
            assert!(preview.ends_with(&expected));
            let entries: Value = serde_json::from_slice(&external_tables(&bytes)?).unwrap();
            assert_eq!(
                entries,
                json!([{
                    "kind": 7, "color": 3, "height": 3., "closed": xyz,
                    "handle": format!("{:X}", id.value()), "points": points
                }])
            );
            assert_eq!(external_lines(&bytes)?, b"[]");
            assert_eq!(external_boxes(&bytes)?, b"[]");
            let last = *group.members.last().unwrap();
            let EntityType::MText(cell) = doc.get_entity_mut(last).unwrap() else {
                panic!("Missing table cell");
            };
            cell.value = "N/A".into();
            let invalid = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
            assert!(external_tables(&invalid).is_err());
            assert!(crate::external::encode(&invalid).is_err());
        }
        Ok(())
    }

    #[test]
    fn external_dimensions_keep_picture_and_catalog_identity_without_lines() -> Result<()> {
        for kind in [3, 4] {
            let body = format!("{kind} 0 5 3 0 0 30 40 50 20\n");
            let bytes = crate::dim_note::apply(&crate::blank()?, &packet(&body))?;
            let mut doc = crate::read(&bytes)?;
            let groups = crate::dim_packet::groups(&doc, true)?;
            let (&id, group) = groups.iter().next().unwrap();
            let layer = doc
                .layers
                .get(crate::dim_note::LAYER)
                .unwrap()
                .handle
                .value();
            let preview = crate::external::encode(&bytes)?;
            assert!(preview.starts_with(b"OCS1"));
            let mut expected = 1u32.to_le_bytes().to_vec();
            expected.extend_from_slice(&id.value().to_le_bytes());
            expected.extend_from_slice(&[1, 3, 0, 0, 0, 7, 15]);
            expected.extend_from_slice(&layer.to_le_bytes());
            expected.push(1);
            expected.extend_from_slice(&group.data);
            assert!(preview.ends_with(&expected));
            let entries: Value = serde_json::from_slice(&external_lines(&bytes)?).unwrap();
            assert_eq!(
                entries,
                json!([{
                    "kind": kind, "color": 3, "height": 5., "closed": 0,
                    "handle": format!("{:X}", id.value()), "layerHandle": layer.to_string(),
                    "points": [[0., 0.], [30., 40.]], "dimensionPoint": [50., 20.]
                }])
            );
            assert_eq!(external_boxes(&bytes)?, b"[]");
            assert_eq!(external_pens(&bytes)?, b"[]");
            assert_eq!(external_tables(&bytes)?, b"[]");
            doc.get_entity_mut(id).unwrap().common_mut().extended_data = Default::default();
            let unmarked = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
            assert!(external_lines(&unmarked).is_err());
            assert!(crate::external::encode(&unmarked).is_err());
        }
        Ok(())
    }

    #[test]
    fn external_cloud_shares_its_outline_handle_with_mixed_note_catalog() -> Result<()> {
        let raw = "İlk\nÖlçü";
        let mut batch = vec![0, 1, 0];
        batch.extend_from_slice(&1_800_000_000u64.to_le_bytes());
        simple_plan::numbers(&mut batch, &[10., 10., 80., 40.])?;
        batch.push(30);
        batch.extend_from_slice(&(raw.len() as u16).to_le_bytes());
        batch.extend_from_slice(raw.as_bytes());
        let bytes = crate::cloud_note::apply(&crate::blank()?, &batch)?;
        let doc = crate::read(&bytes)?;
        let groups = crate::cloud_packet::groups(&doc, true)?;
        let (&insert, group) = groups.iter().next().unwrap();
        let layer = doc.layers.get(crate::cloud_note::LAYER).unwrap().handle;
        let packet = crate::external::encode(&bytes)?;
        assert_eq!(&packet[..4], b"OCS1");
        let mut expected = 1u32.to_le_bytes().to_vec();
        expected.extend_from_slice(&group.cloud.value().to_le_bytes());
        expected.extend_from_slice(&[1, 30, 0, 0, 0, 17, 13]);
        expected.extend_from_slice(&layer.value().to_le_bytes());
        expected.extend_from_slice(&group.data);
        assert!(packet.ends_with(&expected));
        let cloud = json!({
            "createdAt": 1_800_000_000, "mtext": false,
            "handle": format!("{:X}", group.cloud.value()),
            "rect": [10., 10., 80., 40.], "color": 30,
            "note": crate::box_note::encode_note(raw)?.0
        });
        let notes: Value = serde_json::from_slice(&external_boxes(&bytes)?).unwrap();
        assert_eq!(notes, json!([cloud]));

        let mut frame = vec![1, 0];
        simple_plan::numbers(&mut frame, &[20., 30., 40., 50.])?;
        frame.extend_from_slice(b"\x04\x04\x00Kutu");
        let bytes = crate::box_note::append(&bytes, &frame)?;
        let bytes = crate::pen::batch(&bytes, b"1 0 1 0 1 2 10 20 30 40\nPEN 30")?;
        let bytes = crate::dim_note::apply(&bytes, &self::packet("4 0 5 3 0 0 30 40 50 20\n"))?;
        let bytes =
            crate::table_note::apply(&bytes, &self::packet("7 1 3 3 100 200 1 2 3 4\n- -5.5"))?;
        let mut doc = crate::read(&bytes)?;
        let mut line = acadrust::entities::Line::from_coords(3., 4., 0., 5., 6., 0.);
        line.common.layer = crate::foreign::NAME.into();
        line.common.color = Color::Index(3);
        line.common.line_weight = acadrust::types::LineWeight::W0_25;
        doc.add_entity(EntityType::Line(line)).unwrap();
        let mixed = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
        assert!(crate::external::encode(&mixed)?.starts_with(b"OCS1"));
        let notes: Vec<Value> = serde_json::from_slice(&external_boxes(&mixed)?).unwrap();
        assert_eq!(notes.len(), 2);
        assert_eq!(notes[0], cloud);
        assert_eq!(notes[1]["mtext"], true);
        assert_eq!(notes[1]["rect"], json!([20., 30., 20., 20.]));
        let drafts: Vec<Value> = serde_json::from_slice(&external_lines(&mixed)?).unwrap();
        assert_eq!(drafts.len(), 2);
        assert_eq!(drafts[0]["kind"], 0);
        assert_eq!(drafts[1]["kind"], 4);
        assert_ne!(drafts[0]["layerHandle"], drafts[1]["layerHandle"]);
        let pens: Vec<Value> = serde_json::from_slice(&external_pens(&mixed)?).unwrap();
        assert_eq!(pens.len(), 1);
        let tables: Vec<Value> = serde_json::from_slice(&external_tables(&mixed)?).unwrap();
        assert_eq!(tables.len(), 1);
        assert_eq!(tables[0]["points"][1], json!([1., 2.]));
        assert_eq!(tables[0]["points"][2], json!([3., 4., -5.5]));
        let EntityType::Insert(reference) = doc.get_entity_mut(insert).unwrap() else {
            panic!("Missing annotation");
        };
        reference.insert_point.x = 2.;
        let moved = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
        assert!(external_boxes(&moved).is_err());
        assert!(crate::external::encode(&moved).is_err());
        Ok(())
    }

    #[test]
    fn external_box_uses_one_preview_slot_and_original_mtext_handle() -> Result<()> {
        let raw = "Ölçü\n{Oda 1}";
        let mut batch = vec![1, 0];
        simple_plan::numbers(&mut batch, &[30., 45., 5., -5.])?;
        batch.push(30);
        batch.extend_from_slice(&(raw.len() as u16).to_le_bytes());
        batch.extend_from_slice(raw.as_bytes());
        let bytes = crate::box_note::append(&crate::blank()?, &batch)?;
        let mut doc = crate::read(&bytes)?;
        let layer = doc.layers.get(crate::box_note::LAYER).unwrap().handle;
        let pairs = crate::box_packet::pairs(&doc)?;
        let (&id, data) = pairs.iter().next().unwrap();
        let packet = crate::external::encode(&bytes)?;
        assert_eq!(&packet[..4], b"OCS1");
        let mut expected = 1u32.to_le_bytes().to_vec();
        expected.extend_from_slice(&id.value().to_le_bytes());
        expected.extend_from_slice(&[1, 30, 0, 0, 0, 7, 12]);
        expected.extend_from_slice(&layer.value().to_le_bytes());
        expected.extend_from_slice(data);
        assert!(packet.ends_with(&expected));
        let entries: Value = serde_json::from_slice(&external_boxes(&bytes)?).unwrap();
        assert_eq!(
            entries,
            json!([{
                "createdAt": 0, "mtext": true, "handle": format!("{:X}", id.value()),
                "rect": [5., -5., 25., 50.], "color": 30,
                "note": crate::box_note::encode_note(raw)?.0
            }])
        );
        assert_eq!(external_pens(&bytes)?, b"[]");
        assert_eq!(external_lines(&bytes)?, b"[]");
        let frame_id = acadrust::types::Handle::new(id.value() + 1);
        let EntityType::LwPolyline(frame) = doc.get_entity_mut(frame_id).unwrap() else {
            panic!("Missing frame");
        };
        frame.vertices[1].location.y += 1.;
        let malformed = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
        assert!(external_boxes(&malformed).is_err());
        assert!(external_lines(&malformed).is_err());
        assert!(crate::external::encode(&malformed).is_err());
        Ok(())
    }

    #[test]
    fn external_strokes_share_renderer_and_eraser_identity() -> Result<()> {
        let bytes = crate::pen::batch(
            &crate::blank()?,
            b"1 0 1 0 1 2 10 20 30 40\nPEN 30\n3 0 1 0 1 2 10 30 30 50\nPENWIDTHS 1.5 3",
        )?;
        // Exercise the external reader without consulting the export registry.
        let mut doc = crate::read(&bytes)?;
        let ids = doc
            .block_records
            .get("*Model_Space")
            .unwrap()
            .entity_handles
            .clone();
        let layer = doc.layers.get(crate::foreign::NAME).unwrap().handle.value();
        let packet = crate::external::encode(&bytes)?;
        assert_eq!(&packet[..4], b"OCS1");
        let mut expected = 2u32.to_le_bytes().to_vec();
        for (id, color, weight, coords) in [
            (ids[0], 1, 8, [10., 20., 0., 0., 30., 40., 0., 0.]),
            (ids[1], 3, 0, [10., 30., 1.5, 3., 30., 50., 3., 3.]),
        ] {
            expected.extend_from_slice(&id.value().to_le_bytes());
            expected.extend_from_slice(&[1, color, 0, 0, 0, weight, 5]);
            expected.extend_from_slice(&layer.to_le_bytes());
            expected.extend_from_slice(&id.value().to_le_bytes());
            expected.extend_from_slice(&[color, weight, 2, 0]);
            simple_plan::numbers(&mut expected, &coords)?;
        }
        assert!(packet.ends_with(&expected));
        let pens: Vec<Value> = serde_json::from_slice(&external_pens(&bytes)?).unwrap();
        assert_eq!(pens.len(), 2);
        assert_eq!(pens[0]["handle"], ids[1].value());
        assert_eq!(pens[0]["layerHandle"], layer.to_string());
        assert_eq!(pens[0]["marked"], 1);
        assert_eq!(pens[0]["widths"], json!([1.5, 3.]));
        assert_eq!(pens[0]["width"], 30);
        let indexed = crate::large_drawing::Drawing::open(std::io::Cursor::new(bytes.as_slice()))
            .map_err(|e| e.to_string())?;
        let rows: Vec<Value> = serde_json::from_slice(&crate::large_pen::catalog(&indexed)?).unwrap();
        assert_eq!(rows, pens);
        assert_eq!(pens[0]["points"], json!([[10., 30.], [30., 50.]]));
        assert_eq!(pens[1]["handle"], ids[0].value());
        assert_eq!(pens[1]["width"], 30);
        assert!(pens[1].get("widths").is_none());
        assert_eq!(external_lines(&bytes)?, b"[]");
        assert_eq!(external_boxes(&bytes)?, b"[]");

        let item = doc.get_entity_mut(ids[0]).unwrap();
        item.common_mut().extended_data = Default::default();
        let unmarked = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
        assert!(external_pens(&unmarked).is_err());
        assert!(crate::external::encode(&unmarked).is_err());
        Ok(())
    }

    #[test]
    fn ordinary_imported_polyline_has_empty_pen_catalog() -> Result<()> {
        use acadrust::{entities::LwPolyline, types::Vector2};
        let mut doc = crate::read(&crate::blank()?)?;
        let mut path = LwPolyline::from_points(vec![Vector2::new(1., 2.), Vector2::new(3., 4.)]);
        path.common.color = Color::RED;
        doc.add_entity(EntityType::LwPolyline(path)).unwrap();
        let bytes = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
        let packet = crate::external::encode(&bytes)?;
        assert_eq!(&packet[..4], b"OCS1");
        assert_eq!(external_pens(&bytes)?, b"[]");
        Ok(())
    }

    #[test]
    fn catalogs_separate_editable_groups_and_retain_world_precision() -> Result<()> {
        let base = crate::sample()?;
        assert_eq!(entries(&base, 3), json!([]));
        let data = crate::draft_line(&base, [10.25, -5.75, 300., 200.], 1)?;
        let line = entries(&data, 3)[0].clone();
        let data = crate::dim_note::apply(&data, &packet("4 0 5 3 0 0 30 40 50 20\n"))?;
        let data =
            crate::table_note::apply(&data, &packet("7 1 3 4 100 200 1 2 3 4 5 6\n- -5.5 0"))?;
        let data = crate::pen::batch(&data, b"1 0 1 0 1 3 10 20 30 40 50 60\nPENWIDTHS 1.5 3 2")?;
        let drafts = entries(&data, 3);
        assert_eq!(drafts.as_array().unwrap().len(), 2);
        assert_eq!(drafts[0]["kind"], 4);
        assert_eq!(drafts[0]["height"], 5.);
        assert_eq!(drafts[1], line);
        let doc = crate::read(&data)?;
        for (index, name) in [(0, crate::dim_note::LAYER), (1, "OpenCadCloud")] {
            let layer = doc.layers.get(name).unwrap();
            assert_eq!(
                drafts[index]["layerHandle"],
                json!(layer.handle.value().to_string())
            );
        }
        assert_eq!(line["points"][0], json!([10.25, -5.75]));
        let pens = entries(&data, 8);
        assert_eq!(
            pens[0]["layerHandle"],
            crate::read(&data)?
                .layers
                .get(crate::foreign::NAME)
                .unwrap()
                .handle
                .value()
                .to_string()
        );
        assert_eq!(pens[0]["widths"], json!([1.5, 3., 2.]));
        assert_eq!(pens[0]["marked"], 1);
        assert_eq!(pens[0]["width"], 30);
        assert!(pens[0]["handle"].is_u64());
        let tables = entries(&data, 7);
        assert!(tables[0].get("layerHandle").is_none());
        assert_eq!(
            tables[0]["points"],
            json!([[100., 200.], [1., 2.], [3., 4., -5.5], [5., 6., 0.]])
        );
        assert_eq!(entries(&data, 0), json!([]));
        let id = i64::from_str_radix(line["handle"].as_str().unwrap(), 16).unwrap();
        let edit = crate::line_change::apply(&data, id, &[1., 2., 3., 4.], 3, false)?;
        assert_eq!(entries(&edit, 3)[1]["handle"], line["handle"]);
        let deleted = crate::line_change::apply(&edit, id, &[1., 2., 3., 4.], 3, true)?;
        assert_eq!(entries(&deleted, 3), json!([drafts[0]]));
        assert_eq!(entries(&deleted, 7), tables);
        assert_eq!(entries(&deleted, 8), pens);
        assert!(list(&data, 1).is_err());
        assert!(list(b"AC1032", 3).is_err());
        Ok(())
    }
}
