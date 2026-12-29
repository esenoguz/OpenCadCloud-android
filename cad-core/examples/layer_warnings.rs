//! Generate an AC1024 drawing with a hidden Review layer.
//! Default and path include an unsupported ray to exercise layer warnings.
//! Path, compact and overlap add a closed PLINEGEN outline. The overlap case
//! replaces the ray with paper geometry for a compact view above 4 MiB.
use acadrust::{
    entities::{Line, LwPolyline, Ray},
    tables::Layer,
    types::{DxfVersion, Vector2, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use std::{fs::File, io::Write};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args_os().nth(1).ok_or("Expected a new DWG path")?;
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    let mut hidden = Layer::new("Review");
    hidden.turn_off();
    doc.layers.add(hidden)?;
    doc.assign_table_entry_handles();
    doc.add_entity(EntityType::Line(Line::from_coords(-5., -1., 0., 5., -1., 0.)))?;
    let mut line = Line::from_coords(-5., 1., 0., 5., 1., 0.);
    line.common.layer = "Review".into();
    doc.add_entity(EntityType::Line(line))?;
    // Optional closed path verifies vertex edits after revealing the same layer.
    let mode = std::env::args().nth(2);
    if matches!(mode.as_deref(), Some("path" | "overlap" | "compact")) {
        let mut outline = LwPolyline::from_points(vec![
            Vector2::new(-3., 2.),
            Vector2::new(3., 2.),
            Vector2::new(3., 4.),
            Vector2::new(-3., 4.),
        ]);
        outline.is_closed = true;
        outline.plinegen = true;
        outline.common.layer = "Review".into();
        doc.add_entity(EntityType::LwPolyline(outline))?;
    }
    if mode.as_deref() == Some("overlap") {
        // Paper geometry exercises the compact reader and indexed writer together
        // without changing the model bounds or adding editable vertices.
        let owner = doc.header.paper_space_block_handle;
        let mut seed = 7919u64;
        let mut next = || {
            seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
            (seed >> 12) as f64 / (1u64 << 52) as f64
        };
        for _ in 0..72 {
            let points = (0..4096).map(|_| Vector2::new(next(), next())).collect();
            let mut survey = LwPolyline::from_points(points);
            survey.common.owner_handle = owner;
            doc.add_entity(EntityType::LwPolyline(survey))?;
        }
    } else if mode.as_deref() != Some("compact") {
        let mut ray = Ray::along_x(Vector3::new(0., 2., 0.));
        ray.common.layer = "Review".into();
        doc.add_entity(EntityType::Ray(ray))?;
    }
    let bytes = DwgWriter::write_to_vec(&doc)?;
    File::create_new(path)?.write_all(&bytes)?;
    Ok(())
}
