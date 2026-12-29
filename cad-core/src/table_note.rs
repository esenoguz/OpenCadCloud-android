//! CoordinateTable.payload -> private coordinate schedule block (edit.c kind 7).
use crate::{ensure_draft_layer, read, simple_plan, table_packet, verified, Result};
use acadrust::{
    entities::{Block, BlockEnd, Insert, Line, MText},
    tables::BlockRecord,
    types::{Color, Handle, LineWeight, Vector3},
    CadDocument, EntityType,
};

pub(crate) const LAYER: &str = "OpenCadCloud-Coordinate";
const INVALID: &str = "Koordinat tablosu doğrulanamadı.";
pub(crate) const COL: [f64; 5] = [0., 6., 26., 46., 66.];

struct Schedule {
    origin: Vector3,
    height: f64,
    cols: usize,
    rows: Vec<[String; 4]>,
}

fn number(token: Option<&str>) -> Result<f64> {
    token
        .and_then(|s| s.parse::<f64>().ok())
        .filter(|v| v.is_finite())
        .ok_or_else(|| INVALID.into())
}

// Cell values are labels. Their native limit is 18 formatted characters,
// independent of the drawing-coordinate bounds on the grid itself.
fn coordinate(token: Option<&str>) -> Result<String> {
    let value = format!("{:.4}", number(token)?);
    if value.len() > 18 {
        return Err(INVALID.into());
    }
    Ok(if value == "-0.0000" {
        "0.0000".into()
    } else {
        value
    })
}

fn parse(input: &[u8]) -> Result<Schedule> {
    let (header, suffix) = std::str::from_utf8(input)
        .map_err(|_| INVALID)?
        .split_once('\n')
        .ok_or(INVALID)?;
    let mut parts = header.split(' ');
    if parts.next() != Some("7") {
        return Err(INVALID.into());
    }
    let cols = match parts.next() {
        Some("0") if suffix.is_empty() => 3,
        Some("1") => 4,
        _ => return Err(INVALID.into()),
    };
    let height = number(parts.next())?;
    let n = parts
        .next()
        .and_then(|s| s.parse::<usize>().ok())
        .ok_or(INVALID)?;
    if !(2..=256).contains(&n) || height <= 0.0 {
        return Err(INVALID.into());
    }
    let origin = Vector3::new(number(parts.next())?, number(parts.next())?, 0.);
    let width = COL[cols] * height;
    let depth = n as f64 * 2.5 * height;
    if origin.x.abs() > 1e8
        || origin.y.abs() > 1e8
        || width > 1e8
        || depth > 1e8
        || origin.x + width > 1e8
        || origin.y - depth < -1e8
    {
        return Err(INVALID.into());
    }
    let mut zs = suffix.split(' ');
    let mut rows = Vec::with_capacity(n);
    rows.push(["No", "X", "Y", "Z"].map(str::to_owned));
    for i in 1..n {
        let x = coordinate(parts.next())?;
        let y = coordinate(parts.next())?;
        let z = if cols == 4 {
            match zs.next() {
                Some("-") => "-".into(),
                value => coordinate(value)?,
            }
        } else {
            String::new()
        };
        rows.push([i.to_string(), x, y, z]);
    }
    if parts.next().is_some() || (cols == 4 && zs.next().is_some()) {
        return Err(INVALID.into());
    }
    Ok(Schedule {
        origin,
        height,
        cols,
        rows,
    })
}

// The first data row is index zero. The header keeps the requested color.
pub(crate) fn row_color(i: usize) -> u8 {
    match i {
        0..=239 => (10 + ((i * 11 + 14) % 24) * 10 + i / 24) as u8,
        240..=248 => (i - 239) as u8,
        _ => (i + 1) as u8,
    }
}

fn add_entity(
    doc: &mut CadDocument,
    owner: Handle,
    layer: Handle,
    color: u8,
    mut item: EntityType,
) -> Result<Handle> {
    let common = item.common_mut();
    common.owner_handle = owner;
    common.layer = LAYER.into();
    common.layer_handle = Some(layer);
    common.color = Color::Index(color);
    common.line_weight = LineWeight::W0_25;
    doc.add_entity(item).map_err(|e| e.to_string())
}

// The private block has a header and two markers in addition to its grid
// and cells. The model INSERT may keep an existing identity across a resize.
pub(crate) fn record_count(packet: &[u8]) -> Result<usize> {
    let schedule = parse(packet.get(10..).ok_or(INVALID)?)?;
    Ok(schedule.cols + 6 + (schedule.cols + 1) * schedule.rows.len())
}

pub(crate) fn rebuild(doc: &mut CadDocument, id: u64, packet: &[u8]) -> Result<()> {
    if id == 0 || packet.get(..9) != Some(&[0;9]) || packet.len() > 32*1024+10 {
        return Err(INVALID.into());
    }
    let color = *packet.get(9).ok_or(INVALID)?;
    if !crate::line_change::palette(i32::from(color)) { return Err(INVALID.into()); }
    write(doc, Handle::NULL, color, parse(&packet[10..])?, Handle::new(id))
}

fn write(doc: &mut CadDocument, target: Handle, color: u8, table: Schedule, reference_id: Handle) -> Result<()> {
    let Schedule {
        origin,
        height,
        cols,
        rows,
    } = table;
    let n = rows.len();
    let owned = cols + 2 + (cols + 1) * n;
    if doc.next_handle().max(doc.header.handle_seed) >= i64::MAX as u64 - owned as u64 - 5 {
        return Err(INVALID.into());
    }
    ensure_draft_layer(doc, LAYER)?;
    doc.assign_table_entry_handles();
    let layer = doc.layers.get(LAYER).ok_or(INVALID)?.handle;
    let owner = doc.allocate_handle();
    // A count can repeat after deletion. Use the allocated definition handle
    // as the unique decimal suffix within the native XY / XYZ namespaces.
    let prefix = if cols == 4 { "OCC_XYZ_" } else { "OCC_XY_" };
    let name = format!("{prefix}{}", owner.value());
    let mut block = BlockRecord::new(&name);
    block.handle = owner;
    doc.block_records.add(block).map_err(|e| e.to_string())?;
    let begin = add_entity(
        doc,
        owner,
        layer,
        color,
        EntityType::Block(Block::new(&name, Vector3::ZERO)),
    )?;
    // The order is part of the native catalog format: vertical grid lines,
    // horizontal grid lines, then row-major MTEXT cells including the header.
    for &units in &COL[..=cols] {
        let x = units * height;
        let line = Line::from_coords(x, 0., 0., x, -(n as f64) * 2.5 * height, 0.);
        add_entity(doc, owner, layer, color, EntityType::Line(line))?;
    }
    for i in 0..=n {
        let y = -(i as f64) * 2.5 * height;
        let line = Line::from_coords(0., y, 0., COL[cols] * height, y, 0.);
        add_entity(doc, owner, layer, color, EntityType::Line(line))?;
    }
    for (i, row) in rows.into_iter().enumerate() {
        for (j, value) in row.into_iter().take(cols).enumerate() {
            let point = Vector3::new(
                (COL[j] + 0.6) * height,
                -(i as f64 * 2.5 + 0.6) * height,
                0.,
            );
            let mut cell = MText::with_value(value, point);
            cell.dwg_x_direction = Some(Vector3::UNIT_X);
            cell.height = height;
            cell.rectangle_width = (COL[j + 1] - COL[j] - 1.) * height;
            cell.extents_width = cell.rectangle_width;
            cell.extents_height = doc.header.text_height;
            let ink = if i > 0 && j == 0 {
                row_color(i - 1)
            } else {
                color
            };
            add_entity(doc, owner, layer, ink, EntityType::MText(Box::new(cell)))?;
        }
    }
    let end = add_entity(
        doc,
        owner,
        layer,
        color,
        EntityType::BlockEnd(BlockEnd::new()),
    )?;
    let reference = if target.is_null() {
        let model = doc.header.model_space_block_handle;
        let mut insert = Insert::new(&name, origin);
        insert.common.handle = reference_id;
        add_entity(
            doc,
            model,
            layer,
            color,
            EntityType::Insert(insert),
        )?
    } else {
        let Some(EntityType::Insert(insert)) = doc.get_entity_mut(target) else {
            return Err(INVALID.into());
        };
        insert.block_name = name.clone();
        insert.insert_point = origin;
        insert.common.color = Color::Index(color);
        target
    };
    let block = doc.block_records.get_mut(&name).ok_or(INVALID)?;
    if block.entity_handles.len() != owned {
        return Err(INVALID.into());
    }
    block.block_entity_handle = begin;
    block.block_end_handle = end;
    block.insert_handles.push(reference);
    block.insert_count_bytes.push(1);
    Ok(())
}

fn retire(doc: &mut CadDocument, target: Handle, delete: bool) -> Result<()> {
    let group = table_packet::groups(doc, true)?
        .remove(&target)
        .ok_or(INVALID)?;
    let Some(EntityType::Insert(insert)) = doc.get_entity(target) else {
        return Err(INVALID.into());
    };
    let name = insert.block_name.clone();
    let block = doc.block_records.get(&name).ok_or(INVALID)?;
    let begin = block.block_entity_handle;
    let end = block.block_end_handle;
    if block.handle != group.block
        || block.insert_handles != [target]
        || block.entity_handles != group.members
        || !matches!(doc.get_entity(begin), Some(EntityType::Block(b)) if b.common.owner_handle == group.block)
        || !matches!(doc.get_entity(end), Some(EntityType::BlockEnd(b)) if b.common.owner_handle == group.block)
    {
        return Err(INVALID.into());
    }
    let count = doc.entity_count();
    let mut handles = group.members;
    if delete {
        handles.push(target);
    }
    let visible = handles.len();
    handles.extend([begin, end]);
    if doc.remove_entities(handles).len() != visible + 2
        || doc.entity_count() + visible != count
        || doc.block_records.remove(&name).is_none()
    {
        return Err(INVALID.into());
    }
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

pub(crate) fn apply_in(doc: &mut CadDocument, payload: &[u8]) -> Result<()> {
    let (header, raw) = payload.split_at_checked(10).ok_or(INVALID)?;
    let op = header[0];
    let id = u64::from_le_bytes(header[1..9].try_into().map_err(|_| INVALID)?);
    let target = Handle::new(id);
    let color = header[9];
    if op > 2
        || (op == 0) != (id == 0)
        || target.value() != id
        || !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        || raw.len() > 32 * 1024
        || (op == 2) != raw.is_empty()
    {
        return Err(INVALID.into());
    }
    if op != 0 {
        retire(doc, target, op == 2)?;
    }
    if op != 2 {
        write(doc, target, color, parse(raw)?, Handle::NULL)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const XY: &str = "7 0 2 2 10 70 12.34567 -6\n";
    const XYZ: &str = "7 1 3 3 100 200 1 2 3 4\n- -5.5";

    fn packet(op: u8, handle: Handle, body: &str) -> Vec<u8> {
        let mut data = vec![op];
        data.extend_from_slice(&handle.value().to_le_bytes());
        data.push(7);
        data.extend_from_slice(body.as_bytes());
        data
    }

    #[test]
    fn rounded_zero_and_largest_schedule_survive_reopening() {
        assert_eq!(coordinate(Some("-1e-13")).unwrap(), "0.0000");
        assert_eq!(coordinate(Some("-0.00006")).unwrap(), "-0.0001");
        let mut body = String::from("7 1 1 256 0 1000");
        for i in 1..=255 {
            body.push_str(&format!(" {i} {i}"))
        }
        body.push('\n');
        body.push_str(&vec!["-"; 255].join(" "));
        let out = apply(&crate::blank().unwrap(), &packet(0, Handle::NULL, &body)).unwrap();
        let doc = read(&out).unwrap();
        assert_eq!(doc.entity_count(), 1287);
        assert_eq!(
            table_packet::groups(&doc, true)
                .unwrap()
                .values()
                .next()
                .unwrap()
                .members
                .len(),
            1286
        );
    }

    #[test]
    #[ignore = "check.ps1 verifies the independent schedule lifecycle"]
    fn independent_schedule() -> Result<()> {
        use std::io::Write;
        let base = crate::sample()?;
        let add = apply(&base, &packet(0, Handle::NULL, XY))?;
        let h = table_packet::groups(&read(&add)?, true)?
            .into_keys()
            .next()
            .unwrap();
        let edit = apply(
            &add,
            &packet(
                1,
                h,
                "7 1 3 4 100 200 100.1256 345.7891 400.5 213.875 617.25 406.5\n0 - 12.375",
            ),
        )?;
        let remove = apply(&edit, &packet(2, h, ""))?;
        let prefix = std::env::var("SCHEDULE_FIXTURE").unwrap();
        for (stage, bytes) in [("xy", add), ("xyz", edit), ("removed", remove)] {
            std::fs::File::create_new(format!("{prefix}-{stage}.dwg"))
                .unwrap()
                .write_all(&bytes)
                .unwrap();
        }
        Ok(())
    }

    #[test]
    fn native_layout_and_precision_survive_reopening() {
        let bytes = apply(&crate::blank().unwrap(), &packet(0, Handle::NULL, XY)).unwrap();
        let doc = read(&bytes).unwrap();
        let Some(EntityType::Insert(i)) = doc.model_space_entities().next() else {
            panic!("missing table")
        };
        assert_eq!(i.insert_point, Vector3::new(10., 70., 0.));
        assert!(i.block_name.starts_with("OCC_XY_"));
        let members: Vec<_> = doc.entities_in_block(&i.block_name).collect();
        assert_eq!(members.len(), 13);
        let EntityType::Line(line) = members[3] else {
            panic!("missing grid line")
        };
        assert_eq!(line.end, Vector3::new(92., -10., 0.));
        for (j, expected) in ["No", "X", "Y", "1", "12.3457", "-6.0000"]
            .iter()
            .enumerate()
        {
            let EntityType::MText(cell) = members[7 + j] else {
                panic!("missing cell")
            };
            assert_eq!(cell.value, *expected);
            assert_eq!(
                cell.common.color,
                Color::Index(if j == 3 { 150 } else { 7 })
            );
            assert_eq!(cell.common.line_weight, LineWeight::W0_25);
        }
    }

    #[test]
    fn edit_reuses_reference_and_removes_previous_definition_and_members() {
        let data = apply(&crate::sample().unwrap(), &packet(0, Handle::NULL, XY)).unwrap();
        let data = apply(&data, &packet(0, Handle::NULL, XY)).unwrap();
        let doc = read(&data).unwrap();
        let mut groups = table_packet::groups(&doc, true).unwrap();
        let handle = *groups.keys().min().unwrap();
        let old = groups.remove(&handle).unwrap();
        let data = apply(&data, &packet(1, handle, XYZ)).unwrap();
        let doc = read(&data).unwrap();
        assert!(old.members.iter().all(|&h| doc.get_entity(h).is_none()));
        assert!(!doc.block_records.iter().any(|b| b.handle == old.block));
        let Some(EntityType::Insert(i)) = doc.get_entity(handle) else {
            panic!("lost table")
        };
        assert!(i.block_name.starts_with("OCC_XYZ_"));
        assert_eq!(i.insert_point, Vector3::new(100., 200., 0.));
        let cells: Vec<_> = doc
            .entities_in_block(&i.block_name)
            .filter_map(|e| match e {
                EntityType::MText(t) => Some(t.value.as_str()),
                _ => None,
            })
            .collect();
        assert_eq!(cells[7], "-");
        assert_eq!(cells[11], "-5.5000");
        let data = apply(&data, &packet(2, handle, "")).unwrap();
        let doc = read(&data).unwrap();
        assert!(doc.get_entity(handle).is_none());
        assert!(table_packet::groups(&doc, true).unwrap() == groups);
        assert!(apply(&data, &packet(2, handle, "")).is_err());
        assert!(crate::draft_line(&data, [10., 11., 12., 13.], 7).is_ok());
    }

    #[test]
    fn rejects_unrelated_handles_bad_z_lists_and_invalid_dimensions() {
        assert_eq!(
            coordinate(Some("1234567890123")).unwrap(),
            "1234567890123.0000"
        );
        assert!(coordinate(Some("-1234567890123")).is_err());
        let source = crate::sample().unwrap();
        let doc = read(&source).unwrap();
        let wrong = doc.model_space_entities().next().unwrap().common().handle;
        assert!(apply(&source, &packet(1, wrong, XY)).is_err());
        assert!(apply(&source, &packet(2, wrong, "")).is_err());
        for bad in [
            "7 1 1 2 0 0 1 2\n",
            "7 0 1 2 0 0 1 2\n-",
            "7 1 1 2 0 0 1 2\nNaN",
            "7 0 0 2 0 0 1 2\n",
            "7 0 1 257 0 0\n",
            "7 1 1 2 0 0 1 2\n- 0",
        ] {
            assert!(parse(bad.as_bytes()).is_err());
        }
        let colors: std::collections::HashSet<_> = (0..255).map(row_color).collect();
        assert_eq!(colors.len(), 255);
    }
}
