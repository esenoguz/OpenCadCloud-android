use std::{fs::File, io::Write};
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let bytes = cad_core::sample()?;
    let output = cad_core::append_line(&bytes, [100., 200., 0., 100., 320., 0.])?;
    let output = if std::env::args().nth(2).as_deref() == Some("--pen-limit") {
        // 4096 owned strokes, 100000 vertices, all written by the regular batch API.
        let mut bytes = cad_core::blank()?;
        for batch in 0..16 {
            let mut strokes = Vec::new();
            for i in 0..256 {
                let y = batch * 256 + i;
                let count = if y < 1696 { 25 } else { 24 };
                let mut header = format!("1 0 1 0 1 {count}");
                for x in 0..count {
                    header.push_str(&format!(" {x} {y}"));
                }
                strokes.push(format!("{header}\nPEN 30"));
            }
            bytes = cad_core::pen::batch(&bytes, strokes.join("\n").as_bytes())?;
        }
        bytes
    } else if std::env::args().nth(2).as_deref() == Some("--plan-limit") {
        use acadrust::{entities::Line, DwgReader, DwgWriter, EntityType};
        let mut doc = DwgReader::from_stream(std::io::Cursor::new(cad_core::blank()?))
            .read_with_stats()?
            .document;
        for i in 0..19_999 {
            let (x, y) = ((i % 200) as f64, (i / 200) as f64);
            doc.add_entity(EntityType::Line(Line::from_coords(x, y, 0., x + 0.5, y, 0.)))?;
        }
        let base = DwgWriter::write_to_vec(&doc)?;
        cad_core::draft_line(&base, [0., 101., 100., 101.], 1)?
    } else if std::env::args().nth(2).as_deref() == Some("--external") {
        use acadrust::{
            entities::{Circle, Line},
            tables::Layer,
            DwgReader, DwgWriter, EntityType,
        };
        let mut doc = DwgReader::from_stream(std::io::Cursor::new(cad_core::blank()?))
            .read_with_stats()?
            .document;
        doc.layers.add(Layer::new("Outline"))?;
        for (x, y, u, v) in [
            (10., 20., 610., 20.),
            (610., 20., 610., 420.),
            (610., 420., 10., 420.),
            (10., 420., 10., 20.),
        ] {
            let mut line = Line::from_coords(x, y, 0., u, v, 0.);
            line.common.layer = "Outline".into();
            doc.add_entity(EntityType::Line(line))?;
        }
        doc.add_entity(EntityType::Circle(Circle::from_coords(310., 220., 0., 95.)))?;
        DwgWriter::write_to_vec(&doc)?
    } else if std::env::args().nth(2).as_deref() == Some("--pens") {
        cad_core::pen::batch(
            &output,
            b"1 0 1 0 1 2 10 10 110 110\nPEN 30\n3 0 1 0 1 3 30 60 45 90 120 120\nPENWIDTHS 1 3 2",
        )?
    } else {
        output
    };
    let path = std::env::args_os()
        .nth(1)
        .ok_or("Provide a fresh DWG output path")?;
    let mut file = File::create_new(&path)?;
    file.write_all(&output)?;
    file.sync_all()?;
    assert_eq!(std::fs::read(path)?, output);
    Ok(())
}
