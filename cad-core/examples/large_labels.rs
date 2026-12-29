//! Synthetic AC1024 scene for the large viewer at camera (0, 0, 5).
use acadrust::{
    entities::{
        AttachmentPoint, AttributeDefinition, AttributeEntity, Block, BlockEnd, Dimension,
        DimensionAligned, DimensionLinear, Insert, Line, LwPolyline, MText,
    },
    tables::BlockRecord,
    types::{DxfVersion, Vector2, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use cad_core::{large_drawing::Drawing, large_packet};
use std::{fs::File, io::{Cursor, Write}};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const HEIGHT: f64 = 0.18;

fn xy(x: f64, y: f64) -> Vector3 {
    Vector3::new(x, y, 0.)
}

fn add_block(doc: &mut CadDocument, name: &str, members: Vec<EntityType>) -> Result<()> {
    let owner = doc.allocate_handle();
    let mut block = BlockRecord::new(name);
    block.handle = owner;
    block.flags.anonymous = name.starts_with("*D");
    block.flags.has_attributes = members.iter().any(|e| matches!(e, EntityType::AttributeDefinition(_)));
    doc.block_records.add(block)?;
    let mut add = |mut entity: EntityType| {
        entity.common_mut().owner_handle = owner;
        doc.add_entity(entity)
    };
    let begin = add(EntityType::Block(Block::new(name, Vector3::ZERO)))?;
    for item in members {
        add(item)?;
    }
    let end = add(EntityType::BlockEnd(BlockEnd::new()))?;
    let record = doc.block_records.get_mut(name).ok_or("Missing block")?;
    record.block_entity_handle = begin;
    record.block_end_handle = end;
    Ok(())
}

fn add_dimension(doc: &mut CadDocument, name: &str, a: Vector3, b: Vector3, aligned: bool) -> Result<()> {
    let length = (b.x - a.x).hypot(b.y - a.y);
    let axis = (b - a) / length;
    let normal = xy(-axis.y, axis.x);
    let first = a + normal * 0.25;
    let second = b + normal * 0.25;
    let mid = (first + second) * 0.5 + normal * HEIGHT;
    let tick = (axis + normal) * (HEIGHT * 0.5);
    let mut label = MText::with_value(format!("{length:.2}"), mid);
    label.height = HEIGHT;
    label.attachment_point = AttachmentPoint::MiddleCenter;
    label.rectangle_width = length;
    label.extents_width = length;
    label.extents_height = HEIGHT;
    label.rotation = axis.y.atan2(axis.x);
    label.dwg_x_direction = Some(axis);
    let line = |u: Vector3, v: Vector3| EntityType::Line(Line::from_coords(u.x, u.y, 0., v.x, v.y, 0.));
    add_block(doc, name, vec![
        line(first, second),
        line(first - tick, first + tick),
        line(second - tick, second + tick),
        EntityType::MText(Box::new(label)),
    ])?;
    let mut dim = if aligned {
        let mut d = DimensionAligned::new(a, b);
        d.definition_point = second;
        Dimension::Aligned(d)
    } else {
        let mut d = DimensionLinear::rotated(a, b, 0.);
        d.definition_point = second;
        Dimension::Linear(d)
    };
    let base = dim.base_mut();
    base.style_name = doc.header.current_dimstyle_name.clone();
    base.block_name = name.into();
    base.definition_point = second;
    base.text_middle_point = mid;
    base.actual_measurement = length;
    base.dwg_flags_byte = 2;
    base.text_user_positioned = true;
    doc.add_entity(EntityType::Dimension(Box::new(dim)))?;
    Ok(())
}

fn add_attributes(doc: &mut CadDocument, array: bool) -> Result<()> {
    let name = "LABELS";
    let origin = if array { xy(2., -1.6) } else { xy(-0.65, -0.85) };
    let mut insert = Insert::new(name, origin);
    if array {
        insert.column_count = 2;
        insert.row_count = 3;
        insert.rotation = std::f64::consts::FRAC_PI_2;
        insert.column_spacing = 2.;
        insert.row_spacing = 2.2;
        insert.set_x_scale(1.5);
        insert.set_y_scale(0.75);
    }
    let mut fixed = AttributeDefinition::constant("TYPE", "FIXED");
    fixed.set_position(Vector3::ZERO);
    fixed.set_height(HEIGHT);
    let mut members = vec![EntityType::AttributeDefinition(fixed)];
    // ATTDEF positions are block-local. ATTRIB positions are already in model space.
    for (tag, value, y, hidden) in [("ID", "VISIBLE", -0.4, false), ("NOTE", "HIDDEN", -0.8, true)] {
        let mut def = AttributeDefinition::new(tag.into(), tag.into(), "DEFAULT".into());
        def.set_position(xy(0., y));
        def.set_height(HEIGHT);
        def.set_invisible(hidden);
        let mut attr = AttributeEntity::from_definition(&def, Some(value.into()));
        attr.set_position(origin + if array { xy(0.2,y) } else { def.insertion_point });
        insert.attributes.push(attr);
        members.push(EntityType::AttributeDefinition(def));
    }
    add_block(doc, name, members)?;
    insert.common.handle = doc.allocate_handle();
    for attr in &mut insert.attributes {
        attr.common.owner_handle = insert.common.handle;
        attr.common.handle = doc.allocate_handle();
    }
    insert.seqend_handle = Some(doc.allocate_handle());
    let block = doc.block_records.get_mut(name).ok_or("Missing label block")?;
    block.insert_handles.push(insert.common.handle);
    block.insert_count_bytes.push(1);
    doc.add_entity(EntityType::Insert(insert))?;
    Ok(())
}

fn main() -> Result<()> {
    let path = std::env::args_os().nth(1).ok_or("Expected a new DWG path")?;
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();
    let array = std::env::args().nth(2).as_deref() == Some("array");
    if array {
        // Two coincident rows should emit only one set of three lines.
        add_block(&mut doc, "TICKS", vec![EntityType::Line(Line::from_coords(0.,0.,0.,0.5,0.,0.))])?;
        let mut ticks = Insert::new("TICKS", xy(-2.4,0.));
        ticks.row_count = 2;
        ticks.column_count = 3;
        ticks.column_spacing = 2.2;
        ticks.row_spacing = 0.;
        ticks.common.handle = doc.allocate_handle();
        let block = doc.block_records.get_mut("TICKS").unwrap();
        block.insert_handles.push(ticks.common.handle);
        block.insert_count_bytes.push(1);
        doc.add_entity(EntityType::Insert(ticks))?;
    } else {
        add_dimension(&mut doc, "*D1", xy(-1.2, 0.95), xy(1.2, 0.95), false)?;
        add_dimension(&mut doc, "*D2", xy(-1.2, -0.65), xy(1.2, 0.05), true)?;
    }
    add_attributes(&mut doc, array)?;

    // Deterministic high-entropy coordinates keep the compressed DWG above 8 MiB.
    let mut seed = 7919u64;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        1000. + (seed >> 12) as f64 / (1u64 << 52) as f64 * 1000.
    };
    for _ in 0..160 {
        let points = (0..4096).map(|_| Vector2::new(next(), next())).collect::<Vec<_>>();
        doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(points)))?;
    }
    let source = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    assert!(source.starts_with(b"AC1024") && source.len() > 8 << 20);
    let source = if array {
        cad_core::foreign::large::append_line(&source, [-2.4,2.,2.5,2.], 3)?
    } else { source };
    let drawing = Drawing::open(Cursor::new(&source))?;
    let packet = large_packet::encode(&drawing)?;
    assert!(!packet.is_empty());
    File::create_new(path)?.write_all(&source)?;
    println!("DWG {} bytes, scene {} bytes", source.len(), packet.len());
    Ok(())
}
