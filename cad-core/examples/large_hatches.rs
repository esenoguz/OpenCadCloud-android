//! AC1024 tablet visual check at camera (0,0,5). Upper row: 96 dots,
//! crossed grid, solid ring. Lower row: upper half disk, lens, two crescents.
use acadrust::{
    entities::{hatch::*, LwPolyline, Point},
    types::{Color, DxfVersion, Vector2, Vector3},
    CadDocument, DwgWriter, EntityType,
};
use std::io::Write;

fn rect(x: f64, y: f64, r: f64, outer: bool) -> BoundaryPath {
    let mut p = if outer { BoundaryPath::external() } else { BoundaryPath::new() };
    let points = [(-r,-r),(r,-r),(r,r),(-r,r)].map(|(u,v)| Vector2::new(x+u,y+v));
    p.add_edge(BoundaryEdge::Polyline(PolylineEdge::new(points.to_vec(),true)));
    p
}

fn pair(x: f64, y: f64, r: f64, a: f64, b: f64, outer: bool) -> BoundaryPath {
    let mut p = if outer { BoundaryPath::external() } else { BoundaryPath::new() };
    p.add_edge(BoundaryEdge::Polyline(PolylineEdge {
        is_closed: true,
        vertices: vec![Vector3::new(x-r,y,a),Vector3::new(x+r,y,b)],
    }));
    p
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut doc = CadDocument::with_version(DxfVersion::AC1024);
    doc.header.point_display_mode = 1;
    // Ordinary points before and after the dot grid must remain hidden.
    for y in [0.85, 0.95] {
        doc.add_entity(EntityType::Point(Point::from_coords(-2., y, 0.)))?;
    }
    let mut add = |mut h: Hatch, color| {
        h.common.color = Color::from_index(color);
        doc.add_entity(EntityType::Hatch(Box::new(h)))
    };
    for (x, dots) in [(-2.,true),(0.,false)] {
        let mut h = Hatch::new();
        h.is_solid = false;
        h.is_double = !dots;
        h.pattern = HatchPattern::new(if dots { "DOTS" } else { "GRID" });
        h.paths = vec![rect(x,0.9,0.69,true),rect(x,0.9,0.29,false)];
        for i in 0..if dots { 1 } else { 2 } {
            h.pattern.lines.push(HatchPatternLine {
                angle: i as f64 * std::f64::consts::FRAC_PI_2,
                base_point: Vector2::new(x,0.9),
                offset: if i==0 {Vector2::new(0.,0.125)} else {Vector2::new(-0.125,0.)},
                dash_lengths: if dots {vec![0.,-0.125]} else {vec![]},
            });
        }
        add(h,if dots {2} else {4})?;
    }
    let mut ring = Hatch::solid();
    ring.paths = vec![pair(2.,0.9,0.69,1.,1.,true),pair(2.,0.9,0.29,1.,1.,false)];
    add(ring,3)?;
    let mut cap = Hatch::solid();
    let mut arc = BoundaryPath::external();
    arc.add_edge(BoundaryEdge::CircularArc(CircularArcEdge {
        center: Vector2::new(-2.,-1.2), radius: 0.69,
        start_angle: 0., end_angle: std::f64::consts::PI, counter_clockwise:true,
    }));
    cap.paths.push(arc);
    add(cap,1)?;
    let mut lens = Hatch::solid();
    lens.paths.push(pair(0.,-0.9,0.69,0.5,0.5,true));
    add(lens,6)?;
    let mut crescents = Hatch::solid();
    crescents.paths = vec![pair(2.,-0.8,0.69,-0.9,0.3,true),pair(2.,-1.,0.69,0.9,-0.3,true)];
    add(crescents,4)?;
    doc.add_entity(EntityType::Point(Point::from_coords(-2., 0.9, 0.)))?;
    // Keep the high-entropy paths outside the tablet's initial view.
    let mut seed = 7919u64;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        1000. + (seed >> 12) as f64 / (1u64 << 52) as f64 * 1000.
    };
    for _ in 0..80 {
        let points: Vec<_> = (0..8192).map(|_| Vector2::new(next(), next())).collect();
        doc.add_entity(EntityType::LwPolyline(LwPolyline::from_points(points)))?;
    }
    let bytes = DwgWriter::write_to_vec(&doc)?;
    assert!(bytes.len() > 8 << 20);
    std::fs::File::create_new(std::env::args().nth(1).unwrap())?.write_all(&bytes)?;
    println!("{} bytes",bytes.len());
    Ok(())
}
