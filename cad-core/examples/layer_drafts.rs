//! Indexed model with two ByLayer edit targets and a dense reference band.
use acadrust::{
    entities::{Leader, LeaderCreationType, Line, LwPolyline},
    types::{Color, DxfVersion, Vector2, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use cad_core::{large_drawing::Drawing, large_draft};
use std::{fs::File, io::{Cursor, Write}};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args_os().nth(1).ok_or("Missing file")?;
    let verify = std::env::args().nth(2).as_deref() == Some("verify");
    let compact = std::env::args().any(|arg| arg == "compact");
    let bytes = if verify {
        std::fs::read(&path)?
    } else {
        let mut doc = CadDocument::with_version(DxfVersion::AC1024);
        doc.assign_table_entry_handles();
        doc.layers.get_mut("0").unwrap().color = Color::Index(3);
        if !compact {
            for i in 0..8192 {
                let y = 30. + i as f64 / 1000.;
                doc.add_entity(EntityType::Line(Line::from_coords(-40.,y,0.,40.,y,0.)))?;
            }
            let mut arrow = Leader::from_vertices(vec![Vector3::new(-40.,-35.,0.), Vector3::new(-35.,-30.,0.)]);
            arrow.creation_type = LeaderCreationType::NoAnnotation;
            doc.add_entity(EntityType::Leader(arrow))?;
        }
        doc.add_entity(EntityType::Line(Line::from_coords(-30.,10.,0.,30.,10.,0.)))?;
        doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(vec![
            Vector2::new(-30.,-20.), Vector2::new(0.,-10.), Vector2::new(30.,-20.)
        ])))?;
        DwgWriter::write_to_vec(&doc)?
    };
    let model = Drawing::open(Cursor::new(&bytes))?;
    let packet = large_draft::display_catalog(&model)?;
    if compact {
        let rows: Vec<serde_json::Value> = serde_json::from_slice(&packet)?;
        assert_eq!(rows.len(), 2);
    } else {
        assert_eq!(&packet[..4], b"ODC1");
        assert_eq!(u32::from_le_bytes(packet[4..8].try_into()?), 8194);
    }
    let members = &model.blocks[&model.model].members;
    for &id in members.iter().rev().take(2) {
        let entity = large_draft::candidate(&model, id)?.ok_or("Missing editable target")?;
        assert_eq!(entity.common().color, Color::ByLayer);
        match entity {
            EntityType::Line(line) => println!("LINE {:?} -> {:?}", line.start, line.end),
            EntityType::LwPolyline(poly) => println!("LWPOLYLINE {:?}", poly.vertices[1].location),
            _ => return Err("Unexpected target".into()),
        }
    }
    if !verify { File::create_new(path)?.write_all(&bytes)?; }
    println!("DWG {} bytes, catalog {} bytes", bytes.len(), packet.len());
    Ok(())
}
