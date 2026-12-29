//! Plain, independent source paths. Never treat pen strokes or note frames as drafts.
use super::*;
use acadrust::{types::{Handle, Vector2, Vector3}, CadDocument};

// These geometry exclusions also apply to the compatibility draft list.
pub(crate) fn plain_geometry(p: &acadrust::entities::LwPolyline) -> bool {
    p.elevation == 0. && p.thickness == 0. && p.constant_width == 0.
        && (2..=256).contains(&p.vertices.len())
        && p.vertices.iter().all(|v| v.vertex_id == 0 && v.bulge == 0.
            && v.start_width == 0. && v.end_width == 0.)
}

pub(crate) fn eligible(doc: &CadDocument, handle: Handle) -> crate::Result<()> {
    visible_path(doc, handle, 0)
}

pub(crate) fn visible_path(doc: &CadDocument, handle: Handle, visible_layer: u64) -> crate::Result<()> {
    let Some(EntityType::LwPolyline(p)) = doc.get_entity(handle) else {
        return Err("Missing source path".into());
    };
    crate::line_change::check_visible_style(doc, &p.common.layer, handle, visible_layer)?;
    if (p.common.layer != NAME && crate::import_style::annotation_layer(&p.common.layer))
        || (p.common.layer == NAME && (p.plinegen || !p.common.linetype.is_empty()))
        || p.normal != Vector3::UNIT_Z || !plain_geometry(p)
    {
        return Err("Unsupported source path".into());
    }
    Ok(())
}

pub(super) struct PathEdit {
    pub delete: bool,
    pub color: i32,
    closed: bool,
    points: Vec<Vector2>,
}

impl PathEdit {
    pub(super) fn entity(&self) -> EntityType {
        let mut path = acadrust::entities::LwPolyline::from_points(self.points.clone());
        path.is_closed = self.closed;
        EntityType::LwPolyline(path)
    }

    pub fn check(&self, doc: &CadDocument, handle: Handle, exact: bool) -> Result<bool> {
        self.check_visible(doc, handle, exact, 0)
    }

    pub(super) fn check_visible(
        &self, doc: &CadDocument, handle: Handle, exact: bool, visible_layer: u64,
    ) -> Result<bool> {
        visible_path(doc, handle, visible_layer)?;
        let Some(EntityType::LwPolyline(p)) = doc.get_entity(handle) else {
            return Err("Missing path".into());
        };
        if (self.color == 256 && p.common.color != Color::ByLayer)
            || p.is_closed != self.closed || (exact && p.vertices.len() != self.points.len())
            || (self.delete && p.common.color != Color::from_index(self.color as i16))
            || (exact && p.vertices.iter().map(|v| v.location).ne(self.points.iter().copied()))
        {
            return Err("Changed path topology or coordinates".into());
        }
        Ok(p.plinegen)
    }

    pub fn apply(&self, doc: &mut CadDocument, handle: Handle) -> Result<()> {
        if self.delete {
            doc.remove_entity(handle).ok_or("Missing path")?;
        } else {
            let Some(EntityType::LwPolyline(p)) = doc.get_entity_mut(handle) else {
                return Err("Missing path".into());
            };
            // Eligibility excludes widths, bulges and vertex IDs. The draft
            // editor can append a point or undo the last point of a path.
            p.vertices = self.points.iter().copied().map(acadrust::entities::LwVertex::new).collect();
            p.common.color = Color::from_index(self.color as i16);
        }
        Ok(())
    }
}

// Operation, handle, ACI, closure flag and little-endian XY pairs.
// A deletion still carries all original vertices and must match the target.
pub fn paths(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    try_paths(bytes, payload)?.ok_or_else(|| "Unsupported source drawing".into())
}

pub(super) fn parse(payload: &[u8]) -> Result<(u64, PathEdit)> {
    parse_command(payload, false)
}

pub(super) fn parse_command(payload: &[u8], allow_inherited: bool) -> Result<(u64, PathEdit)> {
    if !(43..=4107).contains(&payload.len()) || (payload.len() - 11) % 16 != 0
        || payload[0] > 2 || payload[10] > 1
        || !(matches!(payload[9], 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
            || (allow_inherited && payload[0] != 0 && payload[9] == 0))
    {
        return Err("Invalid path command".into());
    }
    let id = u64::from_le_bytes(payload[1..9].try_into()?);
    if (payload[0] == 0) != (id == 0) {
        return Err("Path operation and handle disagree".into());
    }
    let closed = payload[10] == 1;
    let mut points = Vec::new();
    for pair in payload[11..].chunks_exact(16) {
        let x = f64::from_le_bytes(pair[..8].try_into()?);
        let y = f64::from_le_bytes(pair[8..].try_into()?);
        if !(x.abs() <= 1e8 && y.abs() <= 1e8) {
            return Err("Invalid path coordinate".into());
        }
        points.push(Vector2::new(x, y));
    }
    let close = |a: Vector2, b: Vector2| (a.x - b.x).hypot(a.y - b.y) < 1e-8;
    if points.windows(2).any(|w| close(w[0], w[1]))
        || (closed && (points.len() < 3 || close(points[0], points[points.len() - 1])))
    {
        return Err("Collapsed source path".into());
    }
    // Only indexed replacements reserve zero for preserving ByLayer.
    let color = if payload[9] == 0 { 256 } else { i32::from(payload[9]) };
    let edit = PathEdit { delete: payload[0] == 2, color, closed, points };
    Ok((id, edit))
}

// Trusted exports retain the app's full semantic verification and viewport update.
// Only the command format is shared with the section-preserving external writer.
pub(crate) fn authored(bytes: &[u8], payload: &[u8]) -> crate::Result<Vec<u8>> {
    let (id, edit) = parse(payload).map_err(|e| e.to_string())?;
    let (mut doc, _) = crate::simple_plan::validated(bytes)?;
    if id == 0 {
        crate::ensure_draft_layer(&mut doc, NAME)?;
        let mut item = edit.entity();
        let common = item.common_mut();
        common.layer = NAME.into();
        common.color = Color::Index(edit.color as u8);
        common.line_weight = LineWeight::W0_25;
        doc.add_entity(item).map_err(|e| e.to_string())?;
    } else {
        let handle = Handle::new(id);
        let model = doc.block_records.get("*Model_Space").ok_or("Missing model")?;
        if !model.entity_handles.contains(&handle)
            || !doc.get_entity(handle).is_some_and(|item| item.common().layer == NAME)
        {
            return Err("Missing authored path".into());
        }
        edit.check(&doc, handle, edit.delete).map_err(|e| e.to_string())?;
        edit.apply(&mut doc, handle).map_err(|e| e.to_string())?;
    }
    crate::simple_plan::check_path_capacity(&doc)?;
    let out = crate::verified(&mut doc)?;
    crate::simple_plan::encode(&out)?;
    Ok(out)
}

pub(crate) fn try_paths(bytes: &[u8], payload: &[u8]) -> Result<Option<Vec<u8>>> {
    try_visible_paths(bytes, payload, 0)
}

pub(crate) fn try_visible_paths(bytes: &[u8], payload: &[u8], visible_layer: u64) -> Result<Option<Vec<u8>>> {
    let (id, edit) = parse_command(payload, true)?;
    if id == 0 && visible_layer != 0 {
        return Err("A new path cannot use an existing layer override".into());
    }
    let input = if matches!(bytes.get(..6), Some(b"AC1015" | b"AC1018" | b"AC1021")) {
        crate::external::line_input(bytes)
    } else { crate::external::drawing_input(bytes) };
    let Ok((doc, records)) = input else { return Ok(None) };
    if id == 0 {
        if !can_append_draft(&doc, records) {
            return Ok(None);
        }
        return append_draft(bytes, doc, Draft::Path(edit)).map(Some);
    }
    changes::apply_visible(bytes, doc, id, changes::Edit::Path(edit), visible_layer).map(Some)
}

#[test]
fn authored_path_lifecycle() -> crate::Result<()> {
    let mut command = vec![0; 9];
    command.extend([4, 1]);
    crate::simple_plan::numbers(&mut command, &[0., 0., 420., 0., 350., 200.])?;
    let blank = crate::blank()?;
    let added = authored(&blank, &command)?;
    let rows: Vec<serde_json::Value> =
        serde_json::from_slice(&crate::catalog::list(&added, 3)?).unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0]["closed"], 1);
    assert_eq!(rows[0]["kind"], 1);
    assert_eq!(crate::catalog::list(&added, 8)?, b"[]");
    let id = u64::from_str_radix(rows[0]["handle"].as_str().unwrap(), 16).unwrap();
    let ink = crate::pen::batch(&added, b"4 0 1 0 1 2 10 20 30 40\nPEN 30")?;
    let pens = crate::catalog::list(&ink, 8)?;
    assert_ne!(pens, b"[]");
    command[1..9].copy_from_slice(&id.to_le_bytes());
    command[0] = 1;
    command[9] = 2;
    let edited = authored(&ink, &command)?;
    command[0] = 2;
    assert!(authored(&ink, &command).is_err());
    let removed = authored(&edited, &command)?;
    assert_eq!(crate::catalog::list(&removed, 3)?, b"[]");
    assert_eq!(crate::catalog::list(&removed, 8)?, pens);
    command[..9].fill(0);
    command[10] = 0;
    let open = authored(&crate::sample()?, &command)?;
    assert_eq!(crate::read(&open)?.model_space_entities().count(), 13);
    Ok(())
}

#[test]
#[ignore = "check.ps1 supplies the solid drawing"]
fn add_plain_path() {
    use std::io::Write;
    let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
    let source = std::fs::read(root.join("solids.dwg")).unwrap();
    let mut packet = vec![0; 9];
    packet.extend([7, 1]);
    crate::simple_plan::numbers(&mut packet, &[15., 10., 30., 50., 60., 10.]).unwrap();
    let drawing = paths(&source, &packet).unwrap();
    let rows: Vec<serde_json::Value> =
        serde_json::from_slice(&crate::catalog::external_lines(&drawing).unwrap()).unwrap();
    let row = rows.last().unwrap();
    assert_eq!(row["kind"], 1);
    assert_eq!(row["closed"], 1);
    assert_eq!(crate::catalog::external_pens(&drawing).unwrap(), b"[]");
    let id = u64::from_str_radix(row["handle"].as_str().unwrap(), 16).unwrap();
    packet[1..9].copy_from_slice(&id.to_le_bytes());
    assert!(try_paths(&drawing, &packet).is_err());
    packet[0] = 1;
    packet[9] = 4;
    let edited = paths(&drawing, &packet).unwrap();
    packet[0] = 2;
    let deleted = paths(&edited, &packet).unwrap();
    packet[..9].fill(0);
    packet[10] = 0;
    paths(&deleted, &packet).unwrap();
    std::fs::File::create_new(root.join("path-added.dwg")).unwrap().write_all(&drawing).unwrap();
}

#[test]
#[ignore = "check.ps1 supplies an independent open and closed path"]
fn source_path_edits() {
    check_source_paths("draft-path", "path");
}

#[test]
#[ignore = "check.ps1 supplies continuous PLINEGEN paths and a mirrored INSERT"]
fn plinegen_source_edits() {
    check_source_paths("plinegen", "plinegen");
}

#[cfg(test)]
fn check_source_paths(sample: &str, prefix: &str) {
    use std::io::Write;
    let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
    let source = std::fs::read(root.join(format!("{sample}.dwg"))).unwrap();
    let catalog = crate::catalog::external_lines(&source).unwrap();
    let rows: Vec<serde_json::Value> = serde_json::from_slice(&catalog).unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0]["closed"], 0);
    assert_eq!(rows[1]["closed"], 1);
    let mut data = source;
    for (id, closed, points) in [
        (0x4au64, 1, vec![15.,10.,45.,10.,50.,55.,15.,50.]),
        (0x4bu64, 0, vec![60.,10.,85.,45.,105.,10.]),
    ] {
        let mut command = vec![1];
        command.extend(id.to_le_bytes());
        command.extend([4, closed]);
        crate::simple_plan::numbers(&mut command, &points).unwrap();
        let mut bad = command.clone();
        bad[10] ^= 1;
        assert!(paths(&data, &bad).is_err());
        bad = command.clone();
        bad[0] = 2;
        let mut stale = bad.clone();
        stale[9] = if closed == 1 { 2 } else { 3 };
        assert!(try_paths(&data, &stale).is_err());
        assert!(try_paths(b"AC1018", &bad).unwrap().is_none());
        let mut longer = command.clone();
        crate::simple_plan::numbers(&mut longer, &[55., 5.]).unwrap();
        let extended = try_paths(&data, &longer).unwrap().unwrap();
        assert!(try_paths(&extended, &bad).is_err());
        data = paths(&extended, &command).unwrap();
        if closed == 0 {
            assert!(try_paths(&data, &stale).is_err());
            let deleted = try_paths(&data, &bad).unwrap().unwrap();
            std::fs::File::create_new(root.join(format!("{prefix}-deleted.dwg"))).unwrap().write_all(&deleted).unwrap();
        }
    }
    std::fs::File::create_new(root.join(format!("{prefix}-edited.dwg"))).unwrap().write_all(&data).unwrap();
}


#[test]
fn compact_inherited_drafts() -> crate::Result<()> {
    use acadrust::entities::{Line, LwPolyline};
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();
    doc.layers.get_mut("0").unwrap().color = Color::Index(3);
    doc.add_entity(EntityType::Line(Line::from_coords(-30.,10.,0.,30.,10.,0.))).unwrap();
    doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(vec![
        Vector2::new(-30.,-20.), Vector2::new(0.,-10.), Vector2::new(30.,-20.)
    ]))).unwrap();
    let input = DwgWriter::write_to_vec(&doc).unwrap();
    let rows = |data: &[u8]| -> crate::Result<serde_json::Value> {
        Ok(serde_json::from_slice(&crate::catalog::external_lines(data)?).unwrap())
    };
    let before = rows(&input)?;
    assert_eq!(before.as_array().unwrap().len(), 2);
    for row in before.as_array().unwrap() {
        assert_eq!(row["color"], 256);
        assert_eq!(row["layerRgb"], 0x00ff00);
    }
    let id = |i: usize| u64::from_str_radix(before[i]["handle"].as_str().unwrap(), 16).unwrap();
    let xy = [-28., 10., 30., 10.];
    let line = try_line_change(&input, id(1), xy, 256, false).unwrap().unwrap();
    let mut cmd = vec![1];
    cmd.extend(id(0).to_le_bytes());
    cmd.extend([0,0]);
    crate::simple_plan::numbers(&mut cmd, &[-30.,-20.,0.,-8.,30.,-20.])?;
    let edited = paths(&line, &cmd).unwrap();
    let mut expected = before.clone();
    expected[0]["points"][1][1] = serde_json::json!(-8.);
    expected[1]["points"][0][0] = serde_json::json!(-28.);
    assert_eq!(rows(&edited)?, expected);
    let explicit = try_line_change(&edited, id(1), xy, 2, false).unwrap().unwrap();
    assert!(try_line_change(&explicit, id(1), xy, 256, false).is_err());
    cmd[0] = 2;
    let deleted = paths(&edited, &cmd).unwrap();
    let empty = try_line_change(&deleted, id(1), xy, 256, true).unwrap().unwrap();
    assert_eq!(rows(&empty)?, serde_json::json!([]));
    Ok(())
}
