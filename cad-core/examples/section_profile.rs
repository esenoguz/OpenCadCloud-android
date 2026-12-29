//! Bounded read-only descriptor report. Optional in-memory verification of drawing edits.
use acadrust::DwgReader;
use std::io::{Cursor, Read};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut data = Vec::new();
    std::fs::File::open(std::env::args_os().nth(2).ok_or("Missing source")?)?
        .take((128 << 20) + 1)
        .read_to_end(&mut data)?;
    if data.len() > 128 << 20 {
        return Err("File limit".into());
    }
    let mut r = DwgReader::from_stream(Cursor::new(&data));
    r.options.max_section_bytes = Some(192 << 20);
    r.options.max_decompressed_bytes = Some(224 << 20);
    let h = r.read_file_header()?;
    println!(
        "size={} security={} maintenance={}",
        data.len(),
        h.security_type,
        h.acad_maintenance_version
    );
    for p in &h.section_descriptors {
        println!(
            "{} size={} pages={} max={} code={} flag={}",
            p.name, p.compressed_size, p.page_count, p.decompressed_size, p.encoding, p.encrypted
        );
    }
    if std::env::args().nth(1).as_deref() == Some("groups") {
        drop(r);
        return verify_groups(data);
    }
    if std::env::args().nth(1).as_deref() == Some("drafts") {
        drop(r);
        let d = cad_core::large_drawing::Drawing::open(Cursor::new(&data))?;
        if std::env::args().nth(3).as_deref() == Some("inherit") {
            let packet = cad_core::large_draft::display_catalog(&d)?;
            drop(d);
            return edit_inherited(data, packet);
        }
        if std::env::args().nth(3).as_deref() == Some("dimensions") {
            let packet = cad_core::large_draft::display_catalog(&d)?;
            if packet.starts_with(b"ODC1") {
                visit_packed(&packet, |kind, _, row| {
                    if kind == 2 {
                        println!("{}", std::str::from_utf8(&row[5..])?);
                    }
                    Ok(())
                })?;
            } else {
                for row in serde_json::from_slice::<Vec<serde_json::Value>>(&packet)? {
                    if row.get("dimensionPoint").is_some() {
                        println!("{row}");
                    }
                }
            }
            return Ok(());
        }
        if std::env::args().nth(3).as_deref() == Some("display") {
            let packet = cad_core::large_draft::display_catalog(&d)?;
            if packet.starts_with(b"ODC1") {
                println!("Packed drafts={} bytes={}", u32::from_le_bytes(packet[4..8].try_into()?), packet.len());
            } else {
                println!("JSON bytes={}", packet.len());
            }
            return Ok(());
        }
        let bytes = cad_core::large_draft::catalog(&d)?;
        let rows: Vec<serde_json::Value> = serde_json::from_slice(&bytes)?;
        let current = d.current_layer.to_string();
        let other = rows.iter().filter(|v| v["layerHandle"] != current).count();
        println!(
            "Drafts={} other_layers={} bytes={}",
            rows.len(),
            other,
            bytes.len()
        );
        if let Some(mode @ ("edit" | "erase")) = std::env::args().nth(3).as_deref() {
            let erase = mode == "erase";
            drop(d);
            let mut failed = 0;
            for kind in [0, 1] {
                let Some(row) = rows
                    .iter()
                    .find(|v| v["kind"] == kind && v["layerHandle"] != current)
                else {
                    println!("No candidate for kind {kind}");
                    continue;
                };
                let handle = u64::from_str_radix(row["handle"].as_str().ok_or("handle")?, 16)?;
                let color = if erase {
                    row["color"].as_u64().ok_or("color")? as _
                } else if row["color"] == 1 {
                    3
                } else {
                    1
                };
                let points: Vec<[f64; 2]> = serde_json::from_value(row["points"].clone())?;
                let result = if kind == 0 {
                    cad_core::foreign::large::change_line(
                        &data,
                        handle,
                        [points[0][0], points[0][1], points[1][0], points[1][1]],
                        color,
                        erase,
                    )
                } else {
                    let mut cmd = vec![if erase { 2 } else { 1 }];
                    cmd.extend(handle.to_le_bytes());
                    cmd.extend([color as u8, row["closed"].as_u64().ok_or("closure")? as u8]);
                    for p in points {
                        for x in p {
                            cmd.extend(x.to_le_bytes());
                        }
                    }
                    cad_core::foreign::large::append_path(&data, &cmd)
                };
                match result {
                    Ok(_) => println!("Reopened kind {kind}"),
                    Err(e) => {
                        failed += 1;
                        println!("Rejected kind {kind}: {e}");
                    }
                }
            }
            if failed > 0 {
                return Err("Draft edit failed".into());
            }
        }
        return Ok(());
    }
    if std::env::args().nth(1).as_deref() == Some("notes") {
        drop(r);
        return verify_notes(data);
    }
    if std::env::args().nth(1).as_deref() == Some("verify") {
        let out = cad_core::foreign::large::append_line(&data, [1., 2., 3., 4.], 3)?;
        println!("LINE verified in memory, bytes={}", out.len());
        drop(data);
        let pen = b"3 0 1 0 1 3 10 20 30 40 50 60\nPEN 30";
        let edited = cad_core::foreign::large::append_pens(&out, pen)?;
        println!("PEN verified in memory, bytes={}", edited.len());
    }
    Ok(())
}

// Keep the entire chain in memory. Never publish the edited drawing or
// print user geometry, text, or layer names.
fn verify_groups(mut data: Vec<u8>) -> Result<(), Box<dyn std::error::Error>> {
    use cad_core::foreign::large::{append_clouds, append_dimension, append_table};
    let edit = std::env::args().nth(3).as_deref() == Some("edit");
    let before = if edit {
        group_keys(&data)?
    } else {
        Default::default()
    };
    let mut cloud = vec![0, 1, 0];
    cloud.extend(1_800_000_000u64.to_le_bytes());
    for value in [10.0_f64, 10., 90., 40.] {
        cloud.extend(value.to_le_bytes());
    }
    cloud.extend([1, 1, 0, b'A']);
    let command = |body: &str| {
        let mut packet = vec![0; 9];
        packet.push(1);
        packet.extend(body.as_bytes());
        packet
    };
    let dim = command("3 0 5 3 0 0 30 40 50 20\n");
    let table = command("7 0 2 2 10 70 12.34567 -6\n");
    type Writer = fn(&[u8], &[u8]) -> Result<Vec<u8>, Box<dyn std::error::Error>>;
    let mut rejected = false;
    for (name, write, packet) in [
        ("cloud", append_clouds as Writer, cloud.clone()),
        ("dimension", append_dimension, dim),
        ("table", append_table, table),
    ] {
        let start = std::time::Instant::now();
        match write(&data, &packet) {
            Ok(out) => {
                println!(
                    "{name} reopened in memory, bytes={} elapsed={:?}",
                    out.len(),
                    start.elapsed()
                );
                data = out;
            }
            Err(problem) => {
                eprintln!("{name} rejected: {problem}");
                rejected = true;
            }
        }
    }
    if rejected {
        return Err("Incomplete group verification".into());
    }
    if edit {
        use cad_core::foreign::large::{change_cloud, change_dimension, change_table};
        let after = group_keys(&data)?;
        let mut keys = [0; 3];
        for i in 0..3 {
            let added: Vec<_> = after[i].difference(&before[i]).copied().collect();
            if added.len() != 1 {
                return Err(
                    format!("Unexpected new item count for group {i}: {}", added.len()).into(),
                );
            }
            keys[i] = added[0];
        }
        *cloud.last_mut().unwrap() = b'B';
        for op in [1, 2] {
            for (i, writer, body) in [
                (0, change_cloud as Writer, &cloud[11..]),
                (1, change_dimension, &b"3 0 6 3 0 0 30 40 50 25\n"[..]),
                (
                    2,
                    change_table,
                    &b"7 1 2 3 10 70 12.34567 -6 42 81\n- -5.5"[..],
                ),
            ] {
                let mut packet = vec![op];
                packet.extend(keys[i].to_le_bytes());
                if i != 0 {
                    packet.push(1);
                }
                if op == 1 {
                    packet.extend(body);
                }
                data = writer(&data, &packet)?;
                println!("Verified group {i} operation {op}");
            }
            let expected = if op == 1 { &after } else { &before };
            if &group_keys(&data)? != expected {
                return Err("Unexpected group catalog after change".into());
            }
        }
    }
    Ok(())
}

// Read the same bounded ODC1 selection packet that Android receives.
fn visit_packed(
    bytes: &[u8],
    mut visit: impl FnMut(usize, usize, &[u8]) -> Result<(), Box<dyn std::error::Error>>,
) -> Result<u32, Box<dyn std::error::Error>> {
    let mut rest = bytes.strip_prefix(b"ODC1").ok_or("Expected packed drafts")?;
    let count = u32::from_le_bytes(rest.get(..4).ok_or("Missing count")?.try_into()?);
    rest = &rest[4..];
    for _ in 0..count {
        let kind = *rest.first().ok_or("Missing row")? as usize;
        let size = match kind {
            0 | 1 => {
                let n = u16::from_le_bytes(rest.get(24..26).ok_or("Missing points")?.try_into()?);
                26 + 16 * usize::from(n)
            }
            2 => {
                let n = u32::from_le_bytes(rest.get(1..5).ok_or("Missing length")?.try_into()?);
                5usize.checked_add(n as usize).ok_or("Invalid length")?
            }
            _ => return Err("Unknown draft kind".into()),
        };
        visit(kind, bytes.len() - rest.len(), rest.get(..size).ok_or("Short row")?)?;
        rest = &rest[size..];
    }
    if !rest.is_empty() { return Err("Unexpected selection packet length".into()); }
    Ok(count)
}

type Keys = [std::collections::BTreeSet<u64>; 3];
fn group_keys(data: &[u8]) -> Result<Keys, Box<dyn std::error::Error>> {
    use cad_core::{large_draft, large_drawing::Drawing, large_note, large_table};
    let drawing = Drawing::open(Cursor::new(data))?;
    let mut keys = Keys::default();
    for (i, bytes) in [
        large_note::catalog(&drawing)?,
        large_draft::display_catalog(&drawing)?,
        large_table::catalog(&drawing)?,
    ]
    .into_iter()
    .enumerate()
    {
        if i == 1 && bytes.starts_with(b"ODC1") {
            visit_packed(&bytes, |kind, _, row| {
                if kind == 2 {
                    let item: serde_json::Value = serde_json::from_slice(&row[5..])?;
                    if item.get("dimensionPoint").is_none() {
                        return Err("Expected dimension".into());
                    }
                    keys[i].insert(u64::from_str_radix(
                        item["handle"].as_str().ok_or("Missing handle")?, 16,
                    )?);
                }
                Ok(())
            })?;
            continue;
        }
        for item in serde_json::from_slice::<Vec<serde_json::Value>>(&bytes)? {
            if (i == 0 && item["mtext"] != false)
                || (i == 1 && item.get("dimensionPoint").is_none())
            {
                continue;
            }
            keys[i].insert(u64::from_str_radix(
                item["handle"].as_str().ok_or("Missing handle")?,
                16,
            )?);
        }
    }
    Ok(keys)
}

// Exercise a new note, its border and an independent line on the same source.
// Only the generated handles are eligible for changes. No output file is opened.
fn verify_notes(mut data: Vec<u8>) -> Result<(), Box<dyn std::error::Error>> {
    use cad_core::{foreign::large, large_draft, large_drawing::Drawing, large_note};
    let note = |text: &str| {
        let mut body = Vec::new();
        for v in [10.0f64, 20., 100., 50.] {
            body.extend(v.to_le_bytes());
        }
        body.push(30);
        body.extend((text.len() as u16).to_le_bytes());
        body.extend(text.as_bytes());
        body
    };
    let source = Drawing::open(Cursor::new(&data))?;
    let original = source.blocks[&source.model].members.clone();
    drop(source);
    let mut add = 1u16.to_le_bytes().to_vec();
    add.extend(note("Ölçü 1"));
    data = large::append_boxes(&data, &add)?;
    println!("Framed note reopened");
    data = large::append_line(&data, [1., 2., 3., 4.], 3)?;
    let d = Drawing::open(Cursor::new(&data))?;
    let [id, border, line] = d.blocks[&d.model].members[original.len()..] else {
        return Err("Unexpected members".into());
    };
    assert!(large_note::candidate(&d, id)?.is_some());
    assert!(large_draft::candidate(&d, border)?.is_none());
    assert!(large_draft::candidate(&d, line)?.is_some());
    drop(d);
    let mut edit = id.to_le_bytes().to_vec();
    edit.push(1);
    edit.extend(note("Ölçü 2"));
    data = large::change_note(&data, &edit)?;
    println!("Note edit reopened");
    let xy = [1., 2., 3., 7.];
    data = large::change_line(&data, line, xy, 4, false)?;
    println!("Line edit reopened");
    edit.truncate(8);
    edit.push(2);
    data = large::change_note(&data, &edit)?;
    data = large::change_line(&data, line, xy, 4, true)?;
    let d = Drawing::open(Cursor::new(&data))?;
    if d.blocks[&d.model].members != original
        || [id, border, line]
            .iter()
            .any(|&h| d.objects.offset_for(h).is_some())
    {
        return Err("Deletion mismatch".into());
    }
    println!("Original member order restored");
    Ok(())
}

// Apply two successive edits from the actual Android selection packet. Do
// not write a drawing to disk or print coordinates, handles or layer names.
fn edit_inherited(mut data: Vec<u8>, mut expected: Vec<u8>) -> Result<(), Box<dyn std::error::Error>> {
    use cad_core::{foreign::large, large_draft, large_drawing::Drawing};
    let mut targets = [None; 2];
    let count = visit_packed(&expected, |kind, at, row| {
        if kind < 2 && row[2..4] == 256u16.to_le_bytes() && targets[kind].is_none() {
            targets[kind] = Some((at, at + row.len()));
        }
        Ok(())
    })?;
    for (kind, target) in targets.into_iter().enumerate() {
        let (at, end) = target.ok_or("Missing ByLayer target")?;
        let row = &mut expected[at..end];
        let handle = u64::from_le_bytes(row[4..12].try_into()?);
        let x = f64::from_le_bytes(row[26..34].try_into()?);
        row[26..34].copy_from_slice(&(x + 0.125).to_le_bytes());
        let start = std::time::Instant::now();
        data = if kind == 0 {
            let mut xy = [0.; 4];
            for (v, chunk) in xy.iter_mut().zip(row[26..].chunks_exact(8)) {
                *v = f64::from_le_bytes(chunk.try_into()?);
            }
            large::change_line(&data, handle, xy, 256, false)?
        } else {
            let mut cmd = vec![1];
            cmd.extend(handle.to_le_bytes());
            cmd.extend([0, row[1]]);
            cmd.extend_from_slice(&row[26..]);
            large::append_path(&data, &cmd)?
        };
        let elapsed = start.elapsed();
        let reopened = Drawing::open(Cursor::new(&data))?;
        if large_draft::display_catalog(&reopened)? != expected {
            return Err("Unexpected selection changes after reopen".into());
        }
        println!("Verified kind={kind} catalog={count} elapsed={elapsed:?}");
    }
    Ok(())
}
