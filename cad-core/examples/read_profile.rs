//! Profile the same read-only block directory on the host or on Android.
use cad_core::{large_drawing, large_packet};
use acadrust::io::dwg::dwg_stream_readers::object_reader::common::fixed_type_name;
use std::{fs::File, time::Instant};
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let input = File::open(std::env::args_os().nth(1).ok_or("Missing input")?)?;
    let start = Instant::now();
    if std::env::args().nth(2).as_deref() == Some("scene") {
        use std::hash::Hasher;
        let packet = large_drawing::Drawing::scene_packet(input)?;
        let ms = start.elapsed().as_millis();
        let mut digest = std::collections::hash_map::DefaultHasher::new();
        digest.write(&packet);
        println!("packet bytes={} total_ms={ms} packet_fingerprint={:016x}", packet.len(), digest.finish());
        return Ok(());
    }
    let drawing = large_drawing::Drawing::open(input)?;
    if std::env::args().nth(2).as_deref() == Some("compare") {
        let reference = large_packet::encode(&drawing)?;
        drop(drawing);
        let file = File::open(std::env::args_os().nth(1).ok_or("Missing input")?)?;
        let packet = large_drawing::Drawing::scene_packet(file)?;
        if reference != packet { return Err("Scene packet mismatch".into()); }
        println!("Identical scene packets: {} bytes", packet.len());
        return Ok(());
    }
    let elapsed = start.elapsed().as_millis();
    let packet = large_packet::encode(&drawing)?;
    println!("packet bytes={} total_ms={}", packet.len(), start.elapsed().as_millis());
    if std::env::args_os().nth(2).as_deref() == Some(std::ffi::OsStr::new("timing")) {
        use std::hash::Hasher;
        let mut digest = std::collections::hash_map::DefaultHasher::new();
        digest.write(&packet);
        println!("directory_ms={elapsed} records={} capacity={} packet_fingerprint={:016x}", drawing.records, packet.capacity(), digest.finish());
        return Ok(());
    }
    let mut counts = std::collections::BTreeMap::new();
    let mut members = 0;
    let mut xrefs = 0;
    for block in drawing.blocks.values() {
        if block.external { xrefs += 1; }
        assert!(block.origin.x.is_finite());
        members += block.members.len();
        for &id in &block.members {
            let offset = drawing.objects.offset_for(id).ok_or("Missing member")?;
            let code = drawing.objects.type_code_at(offset as usize)?;
            *counts.entry(fixed_type_name(code).unwrap_or("other")).or_insert(0usize) += 1;
        }
    }
    println!("directory_ms={elapsed} records={} blocks={} members={members} model={} external={xrefs} types={counts:?}",
        drawing.records, drawing.blocks.len(), drawing.blocks[&drawing.model].members.len());
    if let Ok(status) = std::fs::read_to_string("/proc/self/status") {
        for line in status.lines().filter(|l|l.starts_with("VmHWM:")) { println!("{line}"); }
    }
    Ok(())
}
