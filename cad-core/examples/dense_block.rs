//! Compact AC1024 scene with a named block near or above the ordinary writer record limit.
use acadrust::{
    entities::{Block, BlockEnd, Insert, Line},
    tables::BlockRecord,
    types::{Color, DxfVersion, Vector3},
    CadDocument, DwgReader, DwgWriter, EntityType,
};
use std::{
    fs::File,
    io::{Cursor, Write},
};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const NAME: &str = "Cross";
const MODEL_LINES: usize = 4050;
const NEAR_LINES: usize = 4044;

fn add_cross(doc: &mut CadDocument) -> Result<()> {
    let owner = doc.allocate_handle();
    let mut record = BlockRecord::new(NAME);
    record.handle = owner;
    doc.block_records.add(record)?;
    let mut add = |mut entity: EntityType| {
        entity.common_mut().owner_handle = owner;
        doc.add_entity(entity)
    };
    let begin = add(EntityType::Block(Block::new(NAME, Vector3::ZERO)))?;
    for (x, y) in [(1., 0.), (0., 1.)] {
        let mut line = Line::from_coords(-x, -y, 0., x, y, 0.);
        line.common.color = Color::Index(3);
        add(EntityType::Line(line))?;
    }
    let end = add(EntityType::BlockEnd(BlockEnd::new()))?;
    let insert = doc.add_entity(EntityType::Insert(Insert::new(NAME, Vector3::ZERO)))?;
    let record = doc.block_records.get_mut(NAME).ok_or("Missing cross block")?;
    record.block_entity_handle = begin;
    record.block_end_handle = end;
    record.insert_handles.push(insert);
    record.insert_count_bytes.push(1);
    Ok(())
}

fn verify(bytes: &[u8], lines: usize, pens: usize) -> Result<usize> {
    assert!(bytes.starts_with(b"AC1024") && bytes.len() < (4 << 20));
    let outcome = DwgReader::from_stream(Cursor::new(bytes)).read_with_stats()?;
    let stats = outcome.stats;
    assert!(stats.stream_completed && stats.record_stream_read);
    assert_eq!(stats.skipped_source_records, 0);
    assert_eq!(stats.ignored_source_records, 0);
    assert_eq!(stats.recovered_errors, 0);
    let doc = outcome.document;
    let model = doc.block_records.get("*Model_Space").ok_or("Missing model")?;
    assert_eq!(model.entity_handles.len(), lines + 1 + pens);
    assert!(model.entity_handles.len() <= 4096);
    let mut inserts = 0;
    let mut strokes = 0;
    for item in doc.model_space_entities() {
        match item {
            EntityType::Line(_) => (),
            EntityType::Insert(i) if i.block_name == NAME => inserts += 1,
            EntityType::LwPolyline(p) => {
                assert_eq!(p.vertices.len(), 2);
                let y = 2. + strokes as f64;
                for (vertex, x) in p.vertices.iter().zip([-2., 2.]) {
                    assert_eq!((vertex.location.x, vertex.location.y), (x, y));
                }
                assert!(!p.common.extended_data.raw_dwg_eed.is_empty());
                strokes += 1;
            }
            _ => return Err("Unexpected model entity".into()),
        }
    }
    assert_eq!(inserts, 1);
    assert_eq!(strokes, pens);
    let cross = doc.block_records.get(NAME).ok_or("Missing cross")?;
    assert_eq!(cross.entity_handles.len(), 2);
    Ok(stats.source_records)
}

fn main() -> Result<()> {
    let mut args = std::env::args_os().skip(1);
    let (path, lines) = match (args.next(), args.next(), args.next()) {
        (Some(path), None, None) => (path, MODEL_LINES),
        (Some(path), Some(flag), None) if flag == "--near" => (path, NEAR_LINES),
        _ => return Err("Usage: dense_block OUTPUT.dwg [--near]".into()),
    };
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();
    add_cross(&mut doc)?;
    // Keep one baseline below the cross and all remaining lines outside the initial view.
    doc.add_entity(EntityType::Line(Line::from_coords(-2., -2., 0., 2., -2., 0.)))?;
    for i in 1..lines {
        let y = 1000. + i as f64;
        let line = Line::from_coords(1000., y, 0., 1001., y, 0.);
        doc.add_entity(EntityType::Line(line))?;
    }
    let source = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let records = verify(&source, lines, 0)?;
    let edit = if lines == NEAR_LINES {
        // One stroke fits the compact writer's record budget, but three exceed it.
        assert_eq!(records, 4094);
        let strokes = b"3 0 1 0 1 2 -2 2 2 2\nPEN 30\n\
                        4 0 1 0 1 2 -2 3 2 3\nPEN 30\n\
                        5 0 1 0 1 2 -2 4 2 4\nPEN 30";
        let edited = cad_core::foreign::large::append_pens(&source, strokes)?;
        assert_eq!(verify(&edited, lines, 3)?, records + 3);
        "three pens"
    } else {
        assert!(records > 4096);
        let edited = cad_core::foreign::large::append_line(&source, [-2., 2., 2., 2.], 6)?;
        assert_eq!(verify(&edited, lines + 1, 0)?, records + 1);
        "LINE"
    };
    let mut file = File::create_new(path)?;
    file.write_all(&source)?;
    file.sync_all()?;
    println!("DWG {} bytes, {records} records, indexed {edit} verified", source.len());
    Ok(())
}
