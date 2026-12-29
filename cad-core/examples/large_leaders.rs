//! Synthetic AC1024 scene for leader visibility and endpoint snaps.
use acadrust::{
    entities::{Leader, LeaderCreationType, Line},
    types::{DxfVersion, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use std::{fs::File, io::Write};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args_os().nth(1).ok_or("Expected a new DWG path")?;
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();

    // Each diagonal measures 1.25 units. The two tips are 1.5 units apart.
    for (y, arrow_enabled) in [(0.5, true), (-1.0, false)] {
        let mut leader = Leader::from_vertices(vec![
            Vector3::new(-1.5, y, 0.0),
            Vector3::new(-0.5, y + 0.75, 0.0),
            Vector3::new(1.5, y + 0.75, 0.0),
        ]);
        leader.dimension_style = doc.header.current_dimstyle_name.clone();
        leader.creation_type = LeaderCreationType::NoAnnotation;
        leader.arrow_enabled = arrow_enabled;
        doc.add_entity(EntityType::Leader(leader))?;
    }

    // A separate baseline provides independent reference snaps.
    let baseline = Line::from_coords(-1.5, -1.5, 0.0, 1.5, -1.5, 0.0);
    doc.add_entity(EntityType::Line(baseline))?;
    let source = DwgWriter::write_to_vec(&doc)?;
    assert!(source.starts_with(b"AC1024"));
    let drawing = cad_core::large_drawing::Drawing::open(std::io::Cursor::new(&source))?;
    let packet = cad_core::large_packet::encode(&drawing)?;
    // Two three-vertex leaders followed by the compact planar baseline.
    let records = &packet[packet.len() - (2 * 103 + 46)..];
    for (offset, arrow) in [(0, true), (103, false)] {
        assert_eq!(records[offset], 38);
        let size = f64::from_le_bytes(records[offset + 19..offset + 27].try_into()?);
        assert_eq!(size > 0., arrow);
    }
    assert_eq!(records[206], 35);
    File::create_new(path)?.write_all(&source)?;
    println!("DWG {} bytes", source.len());
    Ok(())
}
