//! Cross the 255/256 model count boundary in a large AC1024 drawing.
use acadrust::{
    entities::{Line, LwPolyline},
    types::{Color, DxfVersion, LineWeight, Vector2},
    CadDocument, DwgReader, DwgWriter, EntityType,
};
use cad_core::foreign::large::{append_line, change_line};
use std::io::{Cursor, Write};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

fn fixture(vertices: usize) -> Result<CadDocument> {
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    // Keep the high-entropy paths outside the tablet's initial view.
    let mut seed = 7919u64;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        1000. + (seed >> 12) as f64 / (1u64 << 52) as f64 * 1000.
    };
    for _ in 0..80 {
        let points: Vec<_> = (0..vertices).map(|_| Vector2::new(next(), next())).collect();
        doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(points)))?;
    }
    // Exercise a one-byte source HANDSEED in the same drawing before
    // adding the remaining LINEs for the 255/256 ownership transition.
    let input = DwgWriter::write_to_vec(&doc)?;
    let seed = DwgReader::from_stream(Cursor::new(&input)).read()?.header.handle_seed;
    assert!(seed < 256, "Expected a compact HANDSEED, got {seed}");
    let saved = append_line(&input, [-1., 1., 1., 1.], 3)?;
    let (added, _) = last_line(&verify(&saved, &doc, 81)?);
    assert_eq!(added, 256);
    println!("Source HANDSEED {seed}, added LINE {added}");
    for i in 0..175 {
        let x = (i % 19) as f64 * 0.4 - 3.8;
        let y = (i / 19) as f64 * 0.4 - 2.;
        let mut line = Line::from_coords(x, y, 0., x + 0.2, y + 0.2, 0.);
        if i == 174 {
            line.common.color = Color::from_index(3);
            line.common.line_weight = LineWeight::W0_25;
        }
        doc.add_entity(EntityType::Line(line))?;
    }
    Ok(doc)
}

fn verify(bytes: &[u8], original: &CadDocument, count: usize) -> Result<CadDocument> {
    assert!(bytes.len() > 4 << 20);
    let doc = DwgReader::from_stream(Cursor::new(bytes)).read()?;
    assert_eq!(doc.model_space_entities().count(), count);
    for (old, new) in original.model_space_entities().zip(doc.model_space_entities()) {
        assert_eq!(old.common().handle, new.common().handle);
        match (old, new) {
            (EntityType::Line(a), EntityType::Line(b)) => {
                assert_eq!((a.start, a.end), (b.start, b.end));
            }
            (EntityType::LwPolyline(a), EntityType::LwPolyline(b)) => {
                assert_eq!(a.is_closed, b.is_closed);
                assert_eq!(a.vertices.len(), b.vertices.len());
                for (v, w) in a.vertices.iter().zip(&b.vertices) {
                    assert_eq!(v.location, w.location);
                }
            }
            _ => panic!("Changed model entity type"),
        }
    }
    println!("Verified {count} members in {} bytes", bytes.len());
    Ok(doc)
}

fn last_line(doc: &CadDocument) -> (u64, [f64; 4]) {
    let Some(EntityType::Line(line)) = doc.model_space_entities().last() else {
        panic!("Missing final LINE");
    };
    let xy = [line.start.x, line.start.y, line.end.x, line.end.y];
    (line.common.handle.value(), xy)
}

fn main() -> Result<()> {
    let output = std::env::args_os().nth(1).ok_or("Expected output DWG path")?;
    let mid = std::env::args_os().nth(2).as_deref() == Some(std::ffi::OsStr::new("mid"));
    let original = fixture(if mid { 4096 } else { 8192 })?;
    let mut bytes = DwgWriter::write_to_vec(&original)?;
    let (old_id, old_xy) = last_line(&verify(&bytes, &original, 255)?);

    let xy = [-4., 1., -1., 1.];
    bytes = append_line(&bytes, xy, 3)?;
    let (id, added) = last_line(&verify(&bytes, &original, 256)?);
    assert_eq!(added, xy);
    let moved = [-4., 1.5, -1., 1.5];
    bytes = change_line(&bytes, id, moved, 1, false)?;
    assert_eq!(last_line(&verify(&bytes, &original, 256)?), (id, moved));

    bytes = change_line(&bytes, id, moved, 1, true)?;
    verify(&bytes, &original, 255)?;
    bytes = change_line(&bytes, old_id, old_xy, 3, true)?;
    verify(&bytes, &original, 254)?;
    assert_eq!(bytes.len() <= 8 << 20, mid);
    std::fs::File::create_new(output)?.write_all(&bytes)?;
    Ok(())
}
