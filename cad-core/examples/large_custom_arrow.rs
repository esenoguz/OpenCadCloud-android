//! Synthetic AC1024 leaders with a shared, off-origin arrow block.
use acadrust::{
    entities::{Leader, LeaderCreationType, Line},
    tables::{BlockRecord, DimStyle},
    types::{Color, DxfVersion, Vector3},
    CadDocument, DwgReader, DwgWriter, EntityType,
};
use std::{fs::File, io::Cursor, io::Write};

const BLOCK: &str = "OpenFork";
const STYLE: &str = "ForkLeader";

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args_os().nth(1).ok_or("Expected a new DWG path")?;
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();

    let origin = Vector3::new(4.0, 2.0, 0.0);
    let mut block = BlockRecord::new(BLOCK);
    block.handle = doc.allocate_handle();
    block.block_entity_handle = doc.allocate_handle();
    block.block_end_handle = doc.allocate_handle();
    block.base_point = origin;
    let arrow = block.handle;
    doc.block_records.add(block)?;

    // Unequal wings reveal mirroring. The tip lies at the block base point.
    for height in [0.5, -0.25] {
        let end = Vector3::new(origin.x - 1.0, origin.y + height, 0.0);
        let mut wing = Line::from_points(origin, end);
        wing.common.owner_handle = arrow;
        wing.common.color = Color::ByBlock;
        doc.add_entity(EntityType::Line(wing))?;
    }

    let mut style = DimStyle::new(STYLE);
    style.handle = doc.allocate_handle();
    style.dimldrblk = arrow;
    style.dimasz = 0.4;
    style.dimscale = 1.0;
    doc.dim_styles.add(style)?;

    // The first legs have equal lengths and are perpendicular.
    for (x, y, dx, dy) in [(-1.5, 0.5, 1.0, 0.75), (1.5, -1.0, -0.75, 1.0)] {
        let mut leader = Leader::from_vertices(vec![
            Vector3::new(x, y, 0.0),
            Vector3::new(x + dx, y + dy, 0.0),
            Vector3::new(-x, y + dy, 0.0),
        ]);
        leader.dimension_style = STYLE.into();
        leader.creation_type = LeaderCreationType::NoAnnotation;
        leader.arrow_enabled = true;
        doc.add_entity(EntityType::Leader(leader))?;
    }
    let baseline = Line::from_coords(-1.5, -1.5, 0.0, 1.5, -1.5, 0.0);
    doc.add_entity(EntityType::Line(baseline))?;

    let source = DwgWriter::write_to_vec(&doc)?;
    assert!(source.starts_with(b"AC1024"));
    let reopened = DwgReader::from_stream(Cursor::new(&source)).read()?;
    let block = reopened.block_records.get(BLOCK).ok_or("Missing arrow")?;
    assert_eq!(block.base_point, origin);
    assert_eq!(reopened.entities_in_block(BLOCK).count(), 2);
    let style = reopened.dim_styles.get(STYLE).ok_or("Missing style")?;
    assert_eq!(style.dimldrblk, block.handle);
    let mut leaders = 0;
    for entity in reopened.model_space_entities() {
        if let EntityType::Leader(leader) = entity {
            assert!(leader.arrow_enabled);
            assert_eq!(leader.dimension_style, STYLE);
            leaders += 1;
        }
    }
    assert_eq!(leaders, 2);
    File::create_new(path)?.write_all(&source)?;
    println!("DWG {} bytes", source.len());
    Ok(())
}
