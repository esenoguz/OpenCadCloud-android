//! Synthetic AC1024 OLE bitmap or vector presentation with an independent snap baseline.
use acadrust::{
    compound_file::{BinaryRecord, CompoundEntry, CompoundFile, CompoundStream, CompoundStreamContent},
    entities::{Line, Ole2Frame, OleFrameEnvelope, OleObjectType},
    types::{DxfVersion, Vector3},
    CadDocument, DwgReader, DwgWriter, EntityType,
};
use std::{fs::File, io::{Cursor, Write}};

fn quadrant_bitmap() -> Vec<u8> {
    // 24-bit BMP rows are bottom-up and already aligned to four bytes.
    const WIDTH: u32 = 64;
    const HEIGHT: u32 = 48;
    const PIXELS: u32 = WIDTH * HEIGHT * 3;
    let mut bmp = vec![0; 54];
    bmp[..2].copy_from_slice(b"BM");
    bmp[2..6].copy_from_slice(&(54 + PIXELS).to_le_bytes());
    bmp[10..14].copy_from_slice(&54u32.to_le_bytes());
    bmp[14..18].copy_from_slice(&40u32.to_le_bytes());
    bmp[18..22].copy_from_slice(&WIDTH.to_le_bytes());
    bmp[22..26].copy_from_slice(&HEIGHT.to_le_bytes());
    bmp[26..28].copy_from_slice(&1u16.to_le_bytes());
    bmp[28..30].copy_from_slice(&24u16.to_le_bytes());
    bmp[34..38].copy_from_slice(&PIXELS.to_le_bytes());
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let [r, g, b] = match (x < WIDTH / 2, y >= HEIGHT / 2) {
                (true, true) => [255, 0, 0],
                (false, true) => [0, 255, 0],
                (true, false) => [0, 0, 255],
                (false, false) => [255, 255, 0],
            };
            bmp.extend_from_slice(&[b, g, r]);
        }
    }
    bmp
}

fn vector_contents() -> Vec<u8> {
    // The viewer supports EMR_POLYGON for both shapes. COLORREF is 0x00BBGGRR.
    const SELECT: u32 = 37;
    const BRUSH: u32 = 39;
    const POLYGON: u32 = 3;
    let records: &[(u32, &[u32])] = &[
        (SELECT, &[0x8000_0008]), // Stock NULL_PEN suppresses polygon outlines.
        (BRUSH, &[1, 0, 0x0000ff, 0]), // Red rectangle at upper left.
        (SELECT, &[1]),
        (POLYGON, &[4, 4, 28, 22, 4, 4, 4, 28, 4, 28, 22, 4, 22]),
        (BRUSH, &[2, 0, 0x00cc00, 0]), // Green triangle at upper right.
        (SELECT, &[2]),
        (POLYGON, &[36, 4, 60, 22, 3, 48, 4, 60, 22, 36, 22]),
        (38, &[3, 0, 2, 0, 0xff5500]), // EMR_CREATEPEN, blue, two pixels wide.
        (SELECT, &[3]),
        (27, &[4, 30]), // EMR_MOVETOEX followed by two EMR_LINETO records.
        (54, &[20, 43]),
        (54, &[60, 30]),
        (14, &[0, 0, 20]), // EMR_EOF without a palette.
    ];
    let mut body = Vec::new();
    for &(kind, fields) in records {
        let size = 8 + 4 * fields.len() as u32;
        body.extend_from_slice(&kind.to_le_bytes());
        body.extend_from_slice(&size.to_le_bytes());
        for field in fields {
            body.extend_from_slice(&field.to_le_bytes());
        }
    }
    const HEADER_SIZE: u32 = 88;
    #[rustfmt::skip]
    let header = [
        1, HEADER_SIZE,
        0, 0, 63, 47, // Inclusive pixel bounds.
        0, 0, 1600, 1200, // Physical frame in hundredths of a millimetre.
        0x464d4520, 0x00010000,
        HEADER_SIZE + body.len() as u32, 1 + records.len() as u32,
        4, 0, 0, 0, // Four handle slots, no description or palette.
        64, 48, 16, 12, // Reference device in pixels and millimetres.
    ];
    // OLE CONTENTS prefixes the complete metafile with a sized copy of its header.
    let mut contents = HEADER_SIZE.to_le_bytes().to_vec();
    let bytes: Vec<_> = header.into_iter().flat_map(u32::to_le_bytes).collect();
    assert_eq!(bytes.len(), HEADER_SIZE as usize);
    contents.extend_from_slice(&bytes);
    contents.extend_from_slice(&bytes);
    contents.extend_from_slice(&body);
    contents
}

fn presentation_frame(contents: &[u8]) -> Ole2Frame {
    let mut storage = CompoundFile::default();
    storage.root.entries.push(CompoundEntry::Stream(CompoundStream {
        name: "CONTENTS".into(),
        class_id: [0; 16],
        state_bits: 0,
        creation_time: 0,
        modified_time: 0,
        content: CompoundStreamContent::decode("CONTENTS", contents),
    }));
    let mut frame = Ole2Frame::new();
    frame.storage.compound_file = Some(storage);
    frame.upper_left_corner = Vector3::new(0., 70., 0.);
    frame.lower_right_corner = Vector3::new(80., 10., 0.);
    frame.envelope = OleFrameEnvelope::Geometry {
        marker: 0x5580,
        upper_right: Vector3::new(80., 70., 0.),
        lower_left: Vector3::new(0., 10., 0.),
        // Complete the 128-byte geometry header before the compound file.
        extension_records: BinaryRecord::split(&[0; 26], 26),
    };
    frame
}

// Check the generated 80-unit baseline and the tablet's added horizontal LINE.
// Compare the whole OLE payload, including the envelope and storage streams.
fn verify_append(original: &std::ffi::OsStr, edited: &std::ffi::OsStr) -> Result<(), Box<dyn std::error::Error>> {
    let before = DwgReader::from_stream(std::io::BufReader::new(File::open(original)?)).read()?;
    let after = DwgReader::from_stream(std::io::BufReader::new(File::open(edited)?)).read()?;
    let mut saved_payload = None;
    for (doc, appended) in [(&before, false), (&after, true)] {
        let items = doc.model_space_entities().collect::<Vec<_>>();
        let [EntityType::Ole2Frame(frame), EntityType::Line(line), tail @ ..] = items.as_slice() else {
            return Err("Expected presentation and baseline".into());
        };
        let payload = frame.encoded_payload();
        assert_eq!(line.start, Vector3::ZERO);
        assert_eq!(line.end, Vector3::new(80., 0., 0.));
        if appended {
            assert_eq!(saved_payload.as_ref(), Some(&payload));
            let [EntityType::Line(extra)] = tail else { return Err("Expected one appended LINE".into()); };
            println!("Preserved {} OLE bytes. LINE {:?} to {:?}", payload.len(), extra.start, extra.end);
            // HONOR fit view is 2800 by 1760 below the 80 px title bar.
            // The EMF primitives and baseline span (0,0)..(80,65).
            let pixels_per_unit = 1760. * f64::from(0.85_f32) / 80.;
            for (x, point) in [(748., extra.start), (2050., extra.end)] {
                let expected_x = 40. + (x - 1400.) / pixels_per_unit;
                let expected_y = 32.5 - (1420. - 960.) / pixels_per_unit;
                assert!((point.x - expected_x).abs() < 1e-6);
                assert!((point.y - expected_y).abs() < 1e-6);
                assert_eq!(point.z, 0.);
            }
        } else {
            assert!(tail.is_empty());
            saved_payload = Some(payload);
        }
    }
    Ok(())
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args = std::env::args_os().collect::<Vec<_>>();
    if args.len() == 4 && args[1] == "--check-append" {
        return verify_append(&args[2], &args[3]);
    }
    let mut args = std::env::args_os().skip(1);
    let path = args.next().ok_or("Expected a new DWG path")?;
    let (format, contents) = match args.next() {
        None => ("BMP", quadrant_bitmap()),
        Some(mode) if mode == "emf" => ("EMF", vector_contents()),
        _ => return Err("Expected optional format 'emf'".into()),
    };
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();
    let frame = presentation_frame(&contents);
    let payload = frame.encoded_payload();
    doc.add_entity(EntityType::Ole2Frame(Box::new(frame)))?;
    let baseline = Line::from_coords(0., 0., 0., 80., 0., 0.);
    doc.add_entity(EntityType::Line(baseline))?;
    let source = DwgWriter::write_to_vec(&doc)?;
    assert!(source.starts_with(b"AC1024"));
    let reopened = DwgReader::from_stream(Cursor::new(&source)).read()?;
    let members = reopened.model_space_entities().collect::<Vec<_>>();
    let [EntityType::Ole2Frame(saved), EntityType::Line(line)] = members.as_slice() else {
        return Err("Expected OLE2FRAME and baseline".into());
    };
    assert_eq!(line.start, Vector3::ZERO);
    assert_eq!(line.end, Vector3::new(80., 0., 0.));
    assert_eq!(saved.ole_object_type, OleObjectType::Embedded);
    assert_eq!(saved.encoded_payload(), payload);
    let storage = saved.storage.compound_file.as_ref().ok_or("Missing compound file")?;
    let [CompoundEntry::Stream(stream)] = storage.root.entries.as_slice() else {
        return Err("Expected one presentation stream".into());
    };
    assert_eq!(stream.name, "CONTENTS");
    assert_eq!(stream.content.encode(), contents);
    File::create_new(path)?.write_all(&source)?;
    println!("DWG {} bytes, OLE {} bytes, {format} {} bytes", source.len(), payload.len(), contents.len());
    Ok(())
}
