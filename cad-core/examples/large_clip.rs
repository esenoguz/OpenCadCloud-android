//! AC1024 XCLIP regression scene for the 4–8 MiB reader overlap, camera (0, 0, 5).
//! Pass --small after the output path to save the unedited scene below 4 MiB.
use acadrust::{
    entities::{Block, BlockEnd, Insert, Line, LwPolyline},
    objects::{Dictionary, ObjectType, SpatialFilter},
    tables::BlockRecord,
    types::{Color, DxfVersion, Vector2, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use std::{f64::consts::FRAC_PI_2, fs::File, io::Write};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const NAME: &str = "Window";

fn add_block(doc: &mut CadDocument) -> Result<()> {
    let owner = doc.allocate_handle();
    let mut record = BlockRecord::new(NAME);
    record.handle = owner;
    doc.block_records.add(record)?;
    let mut add = |mut entity: EntityType| {
        entity.common_mut().owner_handle = owner;
        doc.add_entity(entity)
    };
    let begin = add(EntityType::Block(Block::new(NAME, Vector3::ZERO)))?;
    // Green inside, red outside, cyan crossing both sides of each window.
    for (half_width, y, color) in [(0.5, -0.5, 3), (0.5, 1.25, 1), (1.5, 0.5, 4)] {
        let mut line = Line::from_coords(-half_width, y, 0., half_width, y, 0.);
        line.common.color = Color::Index(color);
        add(EntityType::Line(line))?;
    }
    let end = add(EntityType::BlockEnd(BlockEnd::new()))?;
    let record = doc.block_records.get_mut(NAME).ok_or("Missing window block")?;
    record.block_entity_handle = begin;
    record.block_end_handle = end;
    Ok(())
}

fn add_window(doc: &mut CadDocument, x: f64, rotation: f64, points: &[(f64, f64)]) -> Result<()> {
    let mut insert = Insert::new(NAME, Vector3::new(x, 0., 0.));
    insert.rotation = rotation;
    insert.common.color = Color::Index(2);
    let id = doc.add_entity(EntityType::Insert(insert))?;
    let block = doc.block_records.get_mut(NAME).ok_or("Missing window block")?;
    block.insert_handles.push(id);
    block.insert_count_bytes.push(1);

    let ext = doc.ensure_extension_dictionary(id);
    let mut filters = Dictionary::new();
    filters.handle = doc.allocate_handle();
    filters.owner = ext;
    let mut filter = SpatialFilter::new();
    filter.handle = doc.allocate_handle();
    filter.owner = filters.handle;
    filter.boundary_points = points.iter().map(|&(x, y)| Vector2::new(x, y)).collect();
    if rotation != 0. {
        // Old placement maps (u,v) to (10 - 2v, 20 + 2u).
        // The rectangle must expand before applying the stored inverse.
        filter.boundary_points = vec![Vector2::new(12., 18.), Vector2::new(8., 22.)];
        filter.inverse_block_transform.m[0] = [0., 0.5, 0., -10.];
        filter.inverse_block_transform.m[1] = [-0.5, 0., 0., 5.];
    }
    filters.add_entry("SPATIAL", filter.handle);
    let Some(ObjectType::Dictionary(root)) = doc.objects.get_mut(&ext) else {
        return Err("Missing INSERT extension dictionary".into());
    };
    root.add_entry("ACAD_FILTER", filters.handle);
    doc.add_object_reactor(filter.handle, filters.handle);
    doc.objects
        .insert(filter.handle, ObjectType::SpatialFilter(Box::new(filter)));
    doc.objects
        .insert(filters.handle, ObjectType::Dictionary(filters));
    Ok(())
}

fn add_offscreen_paths(doc: &mut CadDocument, count: usize) -> Result<()> {
    // Deterministic high-entropy coordinates keep the default file near 5 MiB.
    let mut seed = 7919u64;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        1000. + (seed >> 12) as f64 / (1u64 << 52) as f64 * 1000.
    };
    for _ in 0..count {
        let points: Vec<_> = (0..4096).map(|_| Vector2::new(next(), next())).collect();
        doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(points)))?;
    }
    Ok(())
}

fn main() -> Result<()> {
    let mut args = std::env::args_os().skip(1);
    let path = args.next().ok_or("Expected a new DWG path")?;
    let small = match args.next() {
        None => false,
        Some(flag) if flag == "--small" && args.next().is_none() => true,
        _ => return Err("Usage: large_clip OUTPUT.dwg [--small]".into()),
    };
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.assign_table_entry_handles();
    add_block(&mut doc)?;
    // Left: cyan x = -2, y in [-1, 1]. Right: cyan y = 0.5 with a central gap.
    add_window(&mut doc, -1.5, FRAC_PI_2, &[(-1., -1.), (1., 1.)])?;
    add_window(
        &mut doc,
        1.5,
        0.,
        &[
            (-1., -1.), (1., -1.), (1., 1.), (0.25, 1.),
            (0.25, 0.), (-0.25, 0.), (-0.25, 1.), (-1., 1.),
        ],
    )?;
    add_offscreen_paths(&mut doc, if small { 1 } else { 80 })?;
    let source = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let output = cad_core::foreign::large::append_line(&source, [-2.5, 1.75, 2.5, 1.75], 6)?;
    for bytes in [&source, &output] {
        assert!(bytes.starts_with(b"AC1024"));
        if small {
            assert!(bytes.len() < (4 << 20));
        } else {
            assert!(((5 << 20)..(6 << 20)).contains(&bytes.len()));
        }
    }
    // Both placements must still carry local clip records after the save.
    let d = cad_core::large_drawing::Drawing::open(std::io::Cursor::new(&output))?;
    let scene = cad_core::large_packet::encode(&d)?;
    let mut at = 7 + 24 * usize::from(d.camera.is_some()) + 18 + 4;
    for _ in &d.layer_ids {
        let len = u16::from_le_bytes(scene[at+14..at+16].try_into()?);
        at += 16 + 2 * usize::from(len);
    }
    at += 12 + 36;
    for n in [4,8] {
        assert_eq!(scene[at],26,"Expected a clipped INSERT");
        assert_eq!(u16::from_le_bytes(scene[at+127..at+129].try_into()?),n);
        if n == 4 {
            let xy: Vec<_> = scene[at+129..at+193].chunks_exact(8)
                .map(|v| f64::from_le_bytes(v.try_into().unwrap())).collect();
            assert_eq!(xy, [-1., -1., -1., 1., 1., 1., 1., -1.]);
        }
        at += 129 + 16 * usize::from(n) + 8;
    }
    let mut file = File::create_new(path)?;
    file.write_all(if small { &source } else { &output })?;
    file.sync_all()?;
    println!("DWG {} bytes, after LINE {} bytes", source.len(), output.len());
    Ok(())
}
