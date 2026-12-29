//! Read-only LWPOLYLINE geometry. Each bulge and pair of full widths belongs
//! to the outgoing segment, including the closing segment when present.
use acadrust::{
    entities::{LwPolyline, LwVertex},
    types::{Vector2, Vector3},
};

const SKIP: &str = "Use compatibility reader";
const LIMIT: f64 = 1e8;

/// Preserve classic POLYLINE ownership on disk. Only adapt the display geometry.
pub(super) fn legacy(p: &acadrust::entities::Polyline2D) -> crate::Result<LwPolyline> {
    if !(2..=4096).contains(&p.vertices.len()) || p.flags.bits() & !1 != 0
        || p.smooth_surface as i16 != 0 || p.normal != Vector3::UNIT_Z
        || p.thickness != 0. || p.start_width != 0. || p.end_width != 0. {
        return Err(SKIP.into());
    }
    let mut path = LwPolyline::new();
    path.is_closed = p.flags.is_closed();
    path.elevation = p.elevation;
    for v in &p.vertices {
        if v.flags.bits() != 0 || v.start_width != 0. || v.end_width != 0.
            || v.curve_tangent != 0. || v.location.z != 0. {
            return Err(SKIP.into());
        }
        path.vertices.push(LwVertex::with_bulge(Vector2::new(v.location.x, v.location.y), v.bulge));
    }
    Ok(path)
}

fn segment(bounds: &mut [f64; 4], v: &LwVertex, end: Vector2, constant: f64) -> crate::Result<()> {
    let start = v.location;
    let dx = end.x - start.x;
    let dy = end.y - start.y;
    let chord = dx.hypot(dy);
    if chord <= 1e-8 {
        return Err(SKIP.into());
    }
    // Bevel joins and both sides of a tapered strip stay within half the
    // maximum full width of the segment's centreline.
    let pad = 0.5 * constant.max(v.start_width).max(v.end_width);
    let b = v.bulge.abs();
    let sign = v.bulge.signum();
    let cos_half = (1.0 - b * b) / (1.0 + b * b);
    for (axis, a, z, normal) in [
        (0, start.x, end.x, sign * dy / chord),
        (1, start.y, end.y, -sign * dx / chord),
    ] {
        let mut low = a.min(z);
        let mut high = a.max(z);
        if b > 0.0 {
            // A cardinal radius lies on the swept arc iff its projection on
            // the mid-arc normal is >= cos(sweep/2). Express the extremum
            // relative to the chord midpoint to avoid subtracting a distant
            // centre and radius on shallow arcs.
            let mid = (a + z) * 0.5;
            let extent = |dot: f64| chord * 0.25 * ((1.0 - dot) / b + (1.0 + dot) * b);
            let n = normal.clamp(-1.0, 1.0);
            if n >= cos_half {
                high = high.max(mid + extent(n));
            }
            if -n >= cos_half {
                low = low.min(mid - extent(-n));
            }
        }
        bounds[axis] = bounds[axis].min(low - pad);
        bounds[axis + 2] = bounds[axis + 2].max(high + pad);
    }
    Ok(())
}

// Both the centerline and width strip sample 4*atan(|bulge|) in two-degree
// steps with a 16-chord minimum for arcs. Use binary thresholds so libm
// rounding cannot change admission between Rust and ImportedPolyline.
fn span_limit(bulge: f64) -> usize {
    let b = bulge.abs();
    if b <= 1e-8 { 1 }
    else if b <= 0.125 { 16 }
    else if b <= 0.25 { 29 }
    else if b <= 0.5 { 54 }
    else if b <= 1.0 { 90 }
    else if b <= 2.0 { 127 }
    else if b <= 4.0 { 152 }
    else { 180 }
}

/// Size excluding tag and handles, and worst-case line and fill count.
/// Mirror ImportedPolyline::readPayload before allocating scene data.
pub(super) fn dense_cost(p: &LwPolyline) -> crate::Result<(usize, usize)> {
    let count = p.vertices.len();
    if !(2..=4096).contains(&count) {
        return Err(SKIP.into());
    }
    let edges = if p.is_closed { count } else { count - 1 };
    let mut cost = 0;
    for vertex in &p.vertices[..edges] {
        let spans = span_limit(vertex.bulge);
        let wide = p.constant_width != 0.0 || vertex.start_width != 0.0 || vertex.end_width != 0.0;
        // One centerline per span, two strip triangles, at most one bevel per edge.
        cost += if wide { 3 * spans + 1 } else { spans };
    }
    Ok((19 + 40 * count, cost))
}

/// Project only the display copy. The source definition remains in block space.
pub(super) fn placed(
    p: &LwPolyline,
    frame: &crate::placement::Placement,
) -> crate::Result<(Vec<u8>, [f64; 4])> {
    // A small scale must never hide invalid source coordinates or widths.
    encode(p)?;
    let needs_similarity = p.constant_width != 0.
        || p.vertices.iter().any(|v| v.bulge != 0. || v.start_width != 0. || v.end_width != 0.);
    let scale = if needs_similarity { frame.circle_scale()? } else { 1. };
    let mirrored = frame.mirrored();
    let mut world = p.clone();
    world.constant_width *= scale;
    for v in &mut world.vertices {
        let q = frame.point(Vector3::new(v.location.x, v.location.y, p.elevation));
        v.location = Vector2::new(q.x, q.y);
        world.elevation = q.z;
        v.start_width *= scale;
        v.end_width *= scale;
        if mirrored {
            v.bulge = -v.bulge;
        }
    }
    encode(&world)
}

pub(super) fn encode(p: &LwPolyline) -> crate::Result<(Vec<u8>, [f64; 4])> {
    let count = p.vertices.len();
    if !(2..=4096).contains(&count)
        || p.normal != Vector3::UNIT_Z
        || p.thickness != 0.0
        || !(0.0..=LIMIT).contains(&p.constant_width)
        || !(-LIMIT..=LIMIT).contains(&p.elevation)
    {
        return Err(SKIP.into());
    }
    // Preserve a finite final bulge on open paths. Neither bounds nor drawing
    // consume it. Closed two-point paths must not retrace the same arc.
    if p.is_closed && count == 2 && p.vertices[0].bulge == -p.vertices[1].bulge {
        return Err(SKIP.into());
    }
    let mut out = Vec::with_capacity(19 + 40 * count);
    out.extend_from_slice(&p.elevation.to_le_bytes());
    out.push(u8::from(p.is_closed));
    out.extend_from_slice(&p.constant_width.to_le_bytes());
    out.extend_from_slice(&(count as u16).to_le_bytes());
    for v in &p.vertices {
        // ACadRust pads an absent width array with zero pairs. Never send
        // competing constant and per-vertex widths to the native reader.
        if v.vertex_id != 0
            || v.start_width < 0.0
            || v.end_width < 0.0
            || (p.constant_width > 0.0 && (v.start_width != 0.0 || v.end_width != 0.0))
        {
            return Err(SKIP.into());
        }
        for n in [
            v.location.x,
            v.location.y,
            v.bulge,
            v.start_width,
            v.end_width,
        ] {
            if !(-LIMIT..=LIMIT).contains(&n) {
                return Err(SKIP.into());
            }
            out.extend_from_slice(&n.to_le_bytes());
        }
    }
    let mut bounds = [LIMIT, LIMIT, -LIMIT, -LIMIT];
    let edges = if p.is_closed { count } else { count - 1 };
    for (i, v) in p.vertices[..edges].iter().enumerate() {
        let end = p.vertices[(i + 1) % count].location;
        segment(&mut bounds, v, end, p.constant_width)?;
    }
    if !bounds.iter().all(|v| v.abs() <= LIMIT) {
        return Err(SKIP.into());
    }
    Ok((out, bounds))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn line() -> LwPolyline {
        LwPolyline::from_points(vec![Vector2::ZERO, Vector2::new(4.0, 0.0)])
    }

    #[test]
    fn closure_uses_last_bulge_and_constant_width() {
        let mut p = line();
        p.add_point(Vector2::new(4.0, 2.0));
        p.add_point_with_bulge(Vector2::new(0.0, 2.0), 1.0);
        p.close();
        p.elevation = -7.0;
        p.constant_width = 2.0;
        let (data, bounds) = encode(&p).unwrap();
        assert_eq!(bounds, [-2.0, -1.0, 5.0, 3.0]);
        assert_eq!(&data[..8], &(-7f64).to_le_bytes());
        assert_eq!(data[8], 1);
        assert_eq!(&data[9..17], &2f64.to_le_bytes());
        assert_eq!(&data[17..19], &[4, 0]);
        assert_eq!(data.len(), 179);
        assert_eq!(&data[155..163], &1f64.to_le_bytes());
        assert_eq!(&data[163..], &[0; 16]);
    }

    #[test]
    fn taper_and_signed_bulges_keep_the_swept_side() {
        let mut p = line();
        p.vertices[0].bulge = -2.0;
        p.vertices[0].start_width = 0.25;
        p.vertices[0].end_width = 1.0;
        let (data, bounds) = encode(&p).unwrap();
        assert_eq!(bounds, [-1.0, -0.5, 5.0, 4.5]);
        assert_eq!(data[8], 0);
        assert_eq!(&data[35..43], &(-2f64).to_le_bytes());
        assert_eq!(&data[43..51], &0.25f64.to_le_bytes());
        assert_eq!(&data[51..59], &1f64.to_le_bytes());
        p.vertices[0].bulge = 1.0;
        p.vertices[1].location.y = 3.0;
        assert_eq!(encode(&p).unwrap().1, [-0.5, -1.5, 5.0, 3.5]);
    }

    #[test]
    fn two_semicircles_and_shallow_arcs_have_finite_bounds() {
        let mut p = line();
        p.vertices[0].bulge = 1e-12;
        assert_eq!(encode(&p).unwrap().1, [0.0, -2e-12, 4.0, 0.0]);
        p.close();
        p.vertices[0].bulge = 1.0;
        p.vertices[1].bulge = 1.0;
        assert_eq!(encode(&p).unwrap().1, [0.0, -2.0, 4.0, 2.0]);
        p.vertices[1].bulge = -1.0;
        assert!(encode(&p).is_err());
    }

    #[test]
    fn rejects_conflicting_widths_invalid_geometry_and_excess_vertices() {
        let mut p = line();
        p.constant_width = 1.0;
        p.vertices[0].start_width = 0.25;
        assert!(encode(&p).is_err());
        p.constant_width = 0.0;
        for width in [-0.1, f64::NAN, f64::INFINITY] {
            p.vertices[0].start_width = width;
            assert!(encode(&p).is_err());
        }
        p = line();
        p.vertices[1].location = Vector2::ZERO;
        assert!(encode(&p).is_err());
        p = line();
        p.normal = Vector3::UNIT_X;
        assert!(encode(&p).is_err());
        p = line();
        for x in 2..4096 {
            p.add_point(Vector2::new(x as f64, 1.0));
        }
        assert!(encode(&p).is_ok());
        p.add_point(Vector2::new(4096.0, 1.0));
        assert!(encode(&p).is_err());
    }
}
