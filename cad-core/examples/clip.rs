//! Synthetic filter inputs for read-only tablet and host regression checks.
use acadrust::{
    entities::{Arc, Circle, Ellipse, Insert, Line, LwPolyline, Polyline2D, Polyline3D, Vertex2D},
    objects::{Dictionary, ObjectType, SpatialFilter},
    tables::BlockRecord,
    types::{Color, LineWeight, Vector2, Vector3},
    DwgReader, DwgWriter, EntityType,
};
use std::{
    fs::File,
    io::{Cursor, Write},
};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = std::env::args().collect();
    let [_, mode, path] = args.as_slice() else {
        return Err("clip depth|normal|inverse|styled|curves|paths output.dwg".into());
    };
    let mut doc = DwgReader::from_stream(Cursor::new(cad_core::blank()?))
        .read_with_stats()?
        .document;
    let mut block = BlockRecord::new("Window");
    let owner = doc.allocate_handle();
    block.handle = owner;
    // Keep the serialized BLOCK and ENDBLK identities stable across a reread.
    block.block_entity_handle = doc.allocate_handle();
    block.block_end_handle = doc.allocate_handle();
    doc.block_records.add(block)?;
    let mut members = vec![];
    let mut filter = SpatialFilter::new();
    let window = [Vector2::new(2., 2.), Vector2::new(4., 4.)];
    match mode.as_str() {
        "paths" => {
            filter.boundary_points = window.to_vec();
            filter.front_clip = Some(1.);
            filter.back_clip = Some(1.);
            let mut wide = LwPolyline::from_points(vec![
                Vector2::new(1.5, 3.2), Vector2::new(4.5, 3.2),
            ]);
            wide.common.owner_handle = owner;
            wide.vertices[0].bulge = 0.5;
            wide.vertices[0].start_width = 0.1;
            wide.vertices[0].end_width = 0.2;
            doc.add_entity(EntityType::LwPolyline(wide))?;
            let mut classic = Polyline2D::new();
            classic.common.owner_handle = owner;
            for x in [1., 3., 5.] {
                classic.add_vertex(Vertex2D::from_point(Vector2::new(x, 3.1)));
            }
            doc.add_entity(EntityType::Polyline2D(classic))?;
            let mut spatial = Polyline3D::from_points(vec![
                Vector3::new(1., 3.6, -2.),
                Vector3::new(3., 3.6, 0.),
                Vector3::new(3.75, 3.6, 3.),
            ]);
            spatial.common.owner_handle = owner;
            doc.add_entity(EntityType::Polyline3D(spatial))?;
        }
        "curves" => {
            use std::f64::consts::PI;
            filter.boundary_points = window.to_vec();
            filter.front_clip = Some(1.);
            filter.back_clip = Some(1.);
            let mut arc = Arc::from_coords(3., 2.5, 0., 1.25, 0., PI);
            arc.common.owner_handle = owner;
            doc.add_entity(EntityType::Arc(arc))?;
            let mut ellipse = Ellipse::from_center_axes(
                Vector3::new(3.75, 3., 0.),
                Vector3::new(0.75, 0., 0.),
                0.5,
            );
            ellipse.end_parameter = PI;
            ellipse.common.owner_handle = owner;
            doc.add_entity(EntityType::Ellipse(ellipse))?;
            for mut circle in [
                Circle::from_coords(2.25, 3., 0., 0.5),
                Circle::from_coords(3., 2.2, 5., 0.125),
            ] {
                circle.common.owner_handle = owner;
                doc.add_entity(EntityType::Circle(circle))?;
            }
        }
        "depth" => {
            members.push(Line::from_coords(0., 3., -3., 6., 3., 3.));
            members.push(Line::from_coords(0., 2.5, 5., 6., 2.5, 5.));
            members.push(Line::from_coords(0., 3.5, -5., 6., 3.5, -5.));
            filter.front_clip = Some(1.);
            filter.back_clip = Some(1.);
            filter.boundary_points = vec![Vector2::new(0., 2.), Vector2::new(6., 4.)];
        }
        "normal" | "inverse" | "styled" => {
            members.push(Line::from_coords(0., 3., 0., 6., 3., 0.));
            filter.boundary_points = if mode != "inverse" {
                window.to_vec()
            } else {
                [
                    (2., 2.),
                    (4., 2.),
                    (4., 4.),
                    (2., 4.),
                    (0., 4.),
                    (0., 6.),
                    (6., 6.),
                    (6., 0.),
                    (0., 0.),
                    (0., 3.99996),
                    (2., 3.99996),
                ]
                .into_iter()
                .map(|(x, y)| Vector2::new(x, y))
                .collect()
            };
        }
        _ => return Err("unknown fixture".into()),
    }
    for mut line in members {
        line.common.owner_handle = owner;
        if mode == "styled" {
            line.common.color = Color::Index(3);
            line.common.line_weight = LineWeight::ByBlock;
        }
        doc.add_entity(EntityType::Line(line))?;
    }
    let mut window_insert = Insert::new("Window", Vector3::ZERO);
    if mode == "styled" {
        window_insert.common.color = Color::Index(2);
        window_insert.common.line_weight = LineWeight::W1_00;
    }
    let insert = doc.add_entity(EntityType::Insert(window_insert))?;
    let ext = doc.ensure_extension_dictionary(insert);
    let mut filters = Dictionary::new();
    filters.handle = doc.allocate_handle();
    filters.owner = ext;
    let handle = doc.allocate_handle();
    filter.owner = filters.handle;
    filter.handle = handle;
    filters.add_entry("SPATIAL", handle);
    let Some(ObjectType::Dictionary(root)) = doc.objects.get_mut(&ext) else {
        return Err("missing extension".into());
    };
    root.add_entry("ACAD_FILTER", filters.handle);
    doc.add_object_reactor(handle, filters.handle);
    doc.objects
        .insert(handle, ObjectType::SpatialFilter(Box::new(filter)));
    doc.objects
        .insert(filters.handle, ObjectType::Dictionary(filters));
    if mode == "inverse" {
        doc.set_inverted_clip(handle, &window)
            .ok_or("missing inverse clip")?;
    }
    // Reference lines fix the extents without introducing endpoints on the cut.
    for y in [1., 5.] {
        doc.add_entity(EntityType::Line(Line::from_coords(0., y, 0., 6., y, 0.)))?;
    }
    let bytes = DwgWriter::write_to_vec(&doc)?;
    let mut file = File::create_new(path)?;
    file.write_all(&bytes)?;
    file.sync_all()?;
    Ok(())
}
