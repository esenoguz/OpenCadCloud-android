//! AC1024 spline label, broken leader with an attributed block, and a snap control.
use acadrust::{
    entities::{
        multileader::{BlockAttribute, LeaderLineBreakInfo, StartEndPointPair, TextAttachmentPointType},
        AttributeDefinition, Block, BlockEnd, Line, MultiLeader, MultiLeaderPathType,
    },
    io::dwg::dwg_stream_readers::object_reader::{
        common::{OBJ_ATTDEF, OBJ_LINE},
        entities,
    },
    tables::BlockRecord,
    types::{DxfVersion, Handle, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use cad_core::large_drawing::Drawing;
use std::{fs::File, io::{Cursor, Write}};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const VERSION: DxfVersion = DxfVersion::AC1024;

fn xy(x: f64, y: f64) -> Vector3 {
    Vector3::new(x, y, 0.)
}

fn tag_block(doc: &mut CadDocument) -> Result<(Handle, Handle)> {
    let name = "TAG";
    let owner = doc.allocate_handle();
    let mut block = BlockRecord::new(name);
    block.handle = owner;
    block.flags.has_attributes = true;
    doc.block_records.add(block)?;
    let mut add = |mut entity: EntityType| {
        entity.common_mut().owner_handle = owner;
        doc.add_entity(entity)
    };
    let begin = add(EntityType::Block(Block::new(name, Vector3::ZERO)))?;
    // The block origin is at the middle of its left edge.
    let corners = [xy(0., -0.25), xy(0.7, -0.25), xy(0.7, 0.25), xy(0., 0.25), xy(0., -0.25)];
    for pair in corners.windows(2) {
        add(EntityType::Line(Line::from_points(pair[0], pair[1])))?;
    }
    let mut def = AttributeDefinition::new("ID".into(), "Identifier".into(), "B0".into());
    def.set_position(xy(0.16, -0.1));
    def.set_height(0.2);
    let id = add(EntityType::AttributeDefinition(def))?;
    let end = add(EntityType::BlockEnd(BlockEnd::new()))?;
    let record = doc.block_records.get_mut(name).ok_or("Missing TAG block")?;
    record.block_entity_handle = begin;
    record.block_end_handle = end;
    Ok((owner, id))
}

fn spline() -> MultiLeader {
    let mut leader = MultiLeader::new();
    leader.path_type = MultiLeaderPathType::Spline;
    leader.enable_dogleg = false;
    let end = xy(0.35, 0.8);
    leader.set_text_content("CURVE", end + xy(leader.context.landing_gap, 0.));
    leader.text_attachment_point = TextAttachmentPointType::MiddleLeft;
    leader.context.text_attachment_point = leader.text_attachment_point;
    leader.context.content_base_point = end;
    let root = leader.add_leader_root();
    root.connection_point = end;
    root.landing_distance = 0.;
    let line = root.create_line(vec![xy(-1.5, 0.35), xy(-0.95, 1.15), xy(-0.25, 0.8)]);
    line.path_type = MultiLeaderPathType::Spline;
    leader
}

fn broken(block: Handle, definition: Handle) -> MultiLeader {
    let mut leader = MultiLeader::new();
    let joint = xy(0.25, -0.5);
    let landing = leader.dogleg_length;
    leader.set_block_content(block, joint + xy(landing, 0.));
    let mut attr = BlockAttribute::new("A7");
    attr.attribute_definition_handle = Some(definition);
    attr.width = 0.4;
    leader.block_attributes.push(attr);
    let root = leader.add_leader_root();
    root.connection_point = joint;
    root.landing_distance = landing;
    let line = root.create_line(vec![xy(-1.5, -0.5), joint]);
    line.break_infos.push(LeaderLineBreakInfo {
        segment_index: 0,
        break_points: vec![StartEndPointPair::new(xy(-0.85, -0.5), xy(-0.45, -0.5))],
    });
    leader
}

fn verify(source: &[u8], block: Handle, definition: Handle) -> Result<()> {
    assert!(source.starts_with(b"AC1024"));
    let drawing = Drawing::open(Cursor::new(source))?;
    let objects = &drawing.objects;
    let members = &drawing.blocks[&drawing.model].members;
    assert_eq!(members.len(), 3);
    let tag = &drawing.blocks[&block.value()].members;
    assert_eq!(tag.len(), 5);
    for &id in members.iter().chain(tag) {
        let offset = objects.offset_for(id).ok_or("Missing entity")?;
        let (code, mut record) = objects.read_record_at(usize::try_from(offset)?)?;
        objects.read_common_entity_data(&mut record, code);
        if id == definition.value() {
            assert_eq!(code, OBJ_ATTDEF);
            let def = entities::read_attribute_definition(&mut record, objects.version(), VERSION);
            assert_eq!(def.tag, "ID");
            assert_eq!(def.flags & 3, 0); // Visible and nonconstant.
        } else if id == members[0] || id == members[1] {
            let data = entities::read_multileader(&mut record, objects.version(), VERSION);
            let ctx = data.context;
            let line = &ctx.leader_roots[0].lines[0];
            if id == members[0] {
                assert_eq!(data.path_type, MultiLeaderPathType::Spline as i16);
                assert!(ctx.has_text_contents);
                assert_eq!(ctx.text_string, "CURVE");
                assert_eq!(line.points.len(), 3);
            } else {
                assert_eq!(data.path_type, MultiLeaderPathType::StraightLineSegments as i16);
                assert!(ctx.has_block_contents);
                assert_eq!(ctx.block_content_handle, Some(block));
                let gap = &line.break_infos[0].break_points[0];
                assert_eq!(gap.start_point, xy(-0.85, -0.5));
                assert_eq!(gap.end_point, xy(-0.45, -0.5));
                let attr = &data.block_attributes[0];
                assert_eq!(attr.attribute_definition_handle, Some(definition));
                assert_eq!(attr.text, "A7");
                println!("TAG origin {:?}", ctx.block_content_location);
            }
        } else {
            assert_eq!(code, OBJ_LINE);
            let line = entities::read_line(&mut record, objects.version());
            if id == members[2] {
                assert_eq!((line.start, line.end), (xy(-1.5, -1.25), xy(1.5, -1.25)));
            }
        }
        record.check_error()?;
    }
    Ok(())
}

fn main() -> Result<()> {
    let path = std::env::args_os().nth(1).ok_or("Expected a new DWG path")?;
    let mut doc = CadDocument::with_version(VERSION);
    let (block, definition) = tag_block(&mut doc)?;
    doc.assign_table_entry_handles();
    for leader in [spline(), broken(block, definition)] {
        doc.add_entity(EntityType::MultiLeader(Box::new(leader)))?;
    }
    let baseline = Line::from_points(xy(-1.5, -1.25), xy(1.5, -1.25));
    doc.add_entity(EntityType::Line(baseline))?;
    let source = DwgWriter::write_to_vec(&doc)?;
    verify(&source, block, definition)?;
    File::create_new(path)?.write_all(&source)?;
    println!("Verified AC1024 mixed leaders, {} bytes", source.len());
    Ok(())
}
