//! Synthetic AC1024 callout with two arrows and a shared landing.
use acadrust::{
    entities::{multileader::TextAttachmentPointType, Line, MultiLeader, MultiLeaderPathType},
    io::dwg::dwg_stream_readers::{
        classes_reader,
        object_reader::{common::OBJ_LINE, entities},
    },
    types::{DxfVersion, Vector3},
    CadDocument, DwgReader, DwgWriter, EntityType,
};
use cad_core::large_drawing::Drawing;
use std::{fs::File, io::Cursor, io::Write};

const VERSION: DxfVersion = DxfVersion::AC1024;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args_os().nth(1).ok_or("Expected a new DWG path")?;
    let mut doc = CadDocument::with_version(VERSION);
    doc.assign_table_entry_handles();

    let tips = [Vector3::new(-1.5, 1.0, 0.0), Vector3::new(-1.5, -1.0, 0.0)];
    let joint = Vector3::ZERO;
    let mut leader = MultiLeader::new();
    let landing = leader.dogleg_length;
    let text = Vector3::new(landing + leader.context.landing_gap, 0.0, 0.0);
    leader.set_text_content("TEST", text);
    leader.context.text_attachment_point = TextAttachmentPointType::MiddleLeft;
    leader.text_attachment_point = TextAttachmentPointType::MiddleLeft;
    leader.context.content_base_point = Vector3::new(landing, 0.0, 0.0);
    let root = leader.add_leader_root();
    root.connection_point = joint;
    root.landing_distance = landing;
    for tip in tips {
        root.create_line(vec![tip, joint]);
    }
    doc.add_entity(EntityType::MultiLeader(Box::new(leader)))?;

    let start = Vector3::new(-1.5, -1.5, 0.0);
    let end = Vector3::new(1.5, -1.5, 0.0);
    doc.add_entity(EntityType::Line(Line::from_points(start, end)))?;
    let source = DwgWriter::write_to_vec(&doc)?;
    assert!(source.starts_with(b"AC1024"));

    // Class numbers are local to the file. Resolve the actual entity before decoding.
    let mut reader = DwgReader::from_stream(Cursor::new(&source));
    let header = reader.read_file_header()?;
    let bytes = reader.get_section_buffer("AcDb:Classes", &header)?;
    let classes = classes_reader::read_classes(&bytes, VERSION, header.acad_maintenance_version)?;
    let class = classes.iter().find(|c| c.is_an_entity && c.dxf_name == "MULTILEADER")
        .ok_or("Missing MULTILEADER class")?;
    let drawing = Drawing::open(Cursor::new(&source))?;
    let packet = cad_core::large_packet::encode(&drawing)?;
    // The first record ends just before the 46-byte planar LINE.
    let record_end = packet.len() - 46;
    assert!(packet[..record_end].windows(18).enumerate().any(|(i, header)|
        header[0] == 40 && i + 18 + u32::from_le_bytes(header[14..18].try_into().unwrap()) as usize == record_end));
    assert_eq!(packet.windows(4).filter(|w| *w == b"TEST").count(), 1);
    let objects = &drawing.objects;
    let members = &drawing.blocks[&drawing.model].members;
    assert_eq!(members.len(), 2);
    for (&id, expected) in members.iter().zip([class.class_number, OBJ_LINE]) {
        let offset = objects.offset_for(id).ok_or("Missing entity")?;
        let (code, mut record) = objects.read_record_at(usize::try_from(offset)?)?;
        assert_eq!(code, expected);
        objects.read_common_entity_data(&mut record, code);
        if code == OBJ_LINE {
            let line = entities::read_line(&mut record, objects.version());
            assert_eq!((line.start, line.end), (start, end));
        } else {
            let data = entities::read_multileader(&mut record, objects.version(), VERSION);
            let ctx = data.context;
            assert_eq!(data.path_type, MultiLeaderPathType::StraightLineSegments as i16);
            assert!(data.enable_landing && data.enable_dogleg && ctx.has_text_contents);
            assert_eq!(ctx.text_string, "TEST");
            assert_eq!(ctx.text_location, text);
            assert_eq!(ctx.leader_roots.len(), 1);
            let root = &ctx.leader_roots[0];
            assert_eq!(root.connection_point, joint);
            assert_eq!(root.landing_distance, landing);
            assert_eq!(root.lines.len(), 2);
            for (line, tip) in root.lines.iter().zip(tips) {
                assert_eq!(line.points, [tip, joint]);
                assert_eq!(line.path_type, MultiLeaderPathType::StraightLineSegments);
                assert!(line.arrowhead_size > 0.0);
            }
            println!("MULTILEADER class={code} lines=2 landing={} gap={} arrow={} text={} at {:?} height={} attachment={:?}",
                root.landing_distance, ctx.landing_gap, ctx.arrowhead_size, ctx.text_string,
                ctx.text_location, ctx.text_height, ctx.text_attachment_point);
        }
        record.check_error()?;
    }
    File::create_new(path)?.write_all(&source)?;
    println!("DWG {} bytes", source.len());
    Ok(())
}
