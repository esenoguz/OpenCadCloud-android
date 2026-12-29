//! Local HATCH payloads. The viewer consumes DWG definition lines in
//! their stored coordinate system, with rotation and scale already applied.
use crate::Result;
use acadrust::{CadDocument, EntityType, types::Handle};
use std::collections::HashSet;
use acadrust::{
    entities::{BoundaryEdge, BoundaryPath, Hatch, HatchGradientPattern, HatchPatternLine},
    types::{Color, Vector2, Vector3},
};
use std::{borrow::Cow, f64::consts::TAU};

const SKIP: &str = "Use compatibility reader";
const LIMIT: f64 = 1e8;

fn check(ok: bool) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(SKIP.into())
    }
}

fn number(out: &mut Vec<u8>, x: f64) -> Result<()> {
    check(x.abs() <= LIMIT)?;
    out.extend_from_slice(&x.to_le_bytes());
    Ok(())
}

fn vertices(path: &BoundaryPath, display: bool) -> Result<Cow<'_, [Vector3]>> {
    // The viewer accepts only external, polyline, derived, textbox and outermost.
    check(path.flags.bits() & !0x1f == 0)?;
    if let [BoundaryEdge::Polyline(poly)] = path.edges.as_slice() {
        check(poly.is_closed && (2..=4096).contains(&poly.vertices.len()))?;
        if let [a, b] = poly.vertices.as_slice() {
            // The return edge reverses the chord. Only equal and opposite
            // bulges retrace the same arc. Smaller bulges render as lines.
            check(a.z != -b.z && a.z.abs().max(b.z.abs()) >= 1e-10)?;
        }
        return Ok(Cow::Borrowed(&poly.vertices));
    }
    check(!path.flags.is_polyline() && (3..=4096).contains(&path.edges.len()))?;
    let mut points = Vec::with_capacity(path.edges.len());
    for (i, edge) in path.edges.iter().enumerate() {
        let next = &path.edges[(i + 1) % path.edges.len()];
        let (BoundaryEdge::Line(line), BoundaryEdge::Line(next)) = (edge, next) else {
            return Err(SKIP.into());
        };
        check((line.end - next.start).length() <= if display { 1e-6 } else { 1e-7 })?;
        points.push(Vector3::new(line.start.x, line.start.y, 0.0));
    }
    Ok(Cow::Owned(points))
}

// HATCH stores clockwise parameters reflected in the major axis. Compare
// the reversed interval, not just the endpoints of a possibly complementary arc.
fn same_interval(start: f64, end: f64, ccw: bool, from: f64, to: f64) -> bool {
    let (a, b) = if ccw { (start, end) } else { (-end, -start) };
    (end - start).abs() < TAU && end != start && (to - from).abs() < TAU && to != from
        && a.rem_euclid(TAU) == from.rem_euclid(TAU)
        && b.rem_euclid(TAU) == to.rem_euclid(TAU)
}

fn matches_boundary(source: &EntityType, edge: &BoundaryEdge, z: f64, single: bool) -> bool {
    let xyz = |p: Vector2| Vector3::new(p.x, p.y, z);
    let full = |a: f64, b: f64| a == b || (a - b).abs() == TAU;
    match (source, edge) {
        (EntityType::Line(l), BoundaryEdge::Line(e)) =>
            l.thickness == 0. && l.start == xyz(e.start) && l.end == xyz(e.end),
        (EntityType::Circle(c), BoundaryEdge::CircularArc(e)) =>
            single && full(e.start_angle, e.end_angle) && c.radius == e.radius
            && c.center == xyz(e.center) && c.normal == Vector3::UNIT_Z && c.thickness == 0.,
        (EntityType::Arc(a), BoundaryEdge::CircularArc(e)) =>
            !single && a.radius == e.radius && a.center == xyz(e.center)
            && a.normal == Vector3::UNIT_Z && a.thickness == 0.
            && same_interval(e.start_angle, e.end_angle, e.counter_clockwise, a.start_angle, a.end_angle),
        (EntityType::Ellipse(a), BoundaryEdge::EllipticArc(e)) => {
            let u = e.major_axis_endpoint;
            a.center == xyz(e.center) && a.normal == Vector3::UNIT_Z
                && a.major_axis == Vector3::new(u.x, u.y, 0.) && a.minor_axis_ratio == e.minor_axis_ratio
                && if single {
                    full(e.start_angle, e.end_angle) && a.end_parameter - a.start_parameter == TAU
                } else {
                    same_interval(e.start_angle, e.end_angle, e.counter_clockwise, a.start_parameter, a.end_parameter)
                }
        }
        _ => false,
    }
}

// Editing also has to respect one-way references in block definitions.
// This protection does not grant admission to the direct scene reader.
pub(super) fn referenced_sources(doc: &CadDocument) -> HashSet<Handle> {
    let mut sources = HashSet::new();
    for item in doc.entities() {
        if let EntityType::Hatch(h) = item {
            for path in &h.paths {
                sources.extend(path.boundary_handles.iter().copied());
            }
        }
    }
    sources
}

// Require a complete two-way association before exposing any linked geometry.
// The saved loop remains authoritative for display. Never rebuild it on save.
pub(super) fn linked_boundaries(doc: &CadDocument) -> Result<HashSet<Handle>> {
    let mut linked = HashSet::new();
    for item in doc.model_space_entities() {
        let EntityType::Hatch(h) = item else { continue };
        if !h.is_associative { continue; }
        check((1..=128).contains(&h.paths.len())
            && !crate::import_style::annotation_layer(&h.common.layer))?;
        for path in &h.paths {
            let ids = &path.boundary_handles;
            if path.edges.iter().any(|e| matches!(e, BoundaryEdge::CircularArc(_) | BoundaryEdge::EllipticArc(_))) {
                check((1..=4096).contains(&ids.len()) && ids.len() == path.edges.len())?;
                for (&id, edge) in ids.iter().zip(&path.edges) {
                    let source = doc.get_entity(id).ok_or(SKIP)?;
                    let c = source.common();
                    check(!id.is_null() && linked.insert(id) && c.handle == id
                        && c.owner_handle == h.common.owner_handle && c.reactors == [h.common.handle]
                        && !crate::import_style::annotation_layer(&c.layer))?;
                    check(matches_boundary(source, edge, h.elevation, ids.len() == 1))?;
                }
                continue;
            }
            let points = vertices(path, false)?;
            check(ids.len() == 1 || ids.len() == points.len())?;
            for (i, &id) in ids.iter().enumerate() {
                let source = doc.get_entity(id).ok_or(SKIP)?;
                let c = source.common();
                check(!id.is_null() && linked.insert(id) && c.handle == id
                    && c.owner_handle == h.common.owner_handle
                    && c.reactors == [h.common.handle]
                    && !crate::import_style::annotation_layer(&c.layer))?;
                match source {
                    EntityType::LwPolyline(p) if ids.len() == 1 => {
                        check(p.is_closed && p.elevation == h.elevation && p.normal == Vector3::UNIT_Z
                            && p.vertices.len() == points.len()
                            && p.vertices.iter().zip(points.iter()).all(|(v, a)|
                                v.location.x == a.x && v.location.y == a.y && v.bulge == a.z))?;
                    }
                    EntityType::Line(l) if ids.len() == points.len() => {
                        let a = points[i];
                        let b = points[(i + 1) % points.len()];
                        check(a.z == 0. && l.start == Vector3::new(a.x, a.y, h.elevation)
                            && l.end == Vector3::new(b.x, b.y, h.elevation))?;
                    }
                    _ => return Err(SKIP.into()),
                }
            }
        }
    }
    Ok(linked)
}

pub(super) fn include(bounds: &mut [f64; 4], x: f64, y: f64) -> Result<()> {
    check(x.abs() <= LIMIT && y.abs() <= LIMIT)?;
    bounds[0] = bounds[0].min(x);
    bounds[1] = bounds[1].min(y);
    bounds[2] = bounds[2].max(x);
    bounds[3] = bounds[3].max(y);
    Ok(())
}

// Include only extrema on the actual signed sweep. Return twice the signed
// circular segment area, to complement the loop's chord-only shoelace sum.
pub(super) fn edge(bounds: &mut [f64; 4], a: Vector3, b: Vector3) -> Result<f64> {
    include(bounds, a.x, a.y)?;
    let (dx, dy) = (b.x - a.x, b.y - a.y);
    check(dx.hypot(dy) > 1e-8)?;
    let bulge = a.z;
    if bulge.abs() < 1e-10 {
        return Ok(0.0);
    }
    let k = (1.0 / bulge - bulge) * 0.25;
    let cx = a.x + dx * 0.5 - dy * k;
    let cy = a.y + dy * 0.5 + dx * k;
    let radius = (a.x - cx).hypot(a.y - cy);
    let start = (a.y - cy).atan2(a.x - cx);
    let sweep = 4.0 * bulge.atan();
    for (i, (x, y)) in [
        (cx + radius, cy),
        (cx, cy + radius),
        (cx - radius, cy),
        (cx, cy - radius),
    ]
    .into_iter()
    .enumerate()
    {
        let delta = i as f64 * TAU * 0.25 - start;
        if (delta * sweep.signum()).rem_euclid(TAU) <= sweep.abs() {
            include(bounds, x, y)?;
        }
    }
    // Avoid cancellation for shallow arcs that still enclose a finite area.
    let segment = if sweep.abs() < 1e-3 {
        sweep.powi(3) * (1.0 / 6.0 - sweep * sweep / 120.0)
    } else {
        sweep - sweep.sin()
    };
    Ok(radius * radius * segment)
}

// Preserve the original edge parameters. Android samples the same local
// curves as the compatibility reader, including clockwise zero crossings.
fn curved_loop(out: &mut Vec<u8>, bounds: &mut [f64; 4], path: &BoundaryPath,
               samples: &mut usize, large: bool, display: bool) -> Result<usize> {
    check(!path.flags.is_polyline() && path.flags.bits() & !0x1f == 0
        && (1..=4096).contains(&path.edges.len()))?;
    out.push(path.flags.bits() as u8);
    let count_at = out.len();
    let mut count = path.edges.len();
    out.extend_from_slice(&(count as u16).to_le_bytes());
    // ACadRust loop_area integrates a chord across a gap. Emit it explicitly
    // for the scanline tessellator, which consumes independent edge records.
    let mut join = |out: &mut Vec<u8>, a: Vector2, b: Vector2, samples: &mut usize| -> Result<()> {
        if (b - a).length() > 1e-7 {
            check(large && count < 4096 && *samples < 65536)?;
            out.push(1);
            for n in [a.x, a.y, b.x, b.y] { number(out, n)?; }
            count += 1;
            *samples += 1;
        }
        Ok(())
    };
    let mut first = None;
    let mut previous: Option<Vector2> = None;
    let mut area = 0.;
    for e in &path.edges {
        let record = out.len();
        let (a, b, segment) = if let BoundaryEdge::Line(line) = e {
            out.push(1);
            let (a, b) = (line.start, line.end);
            check((b - a).length() > if display { 0. } else { 1e-8 })?;
            for n in [a.x, a.y, b.x, b.y] { number(out, n)?; }
            *samples += 1;
            (a, b, 0.)
        } else {
            let (tag, center, u, ratio, start, end, ccw) = match e {
                BoundaryEdge::CircularArc(c) => {
                    check(c.radius > 1e-8)?;
                    (2, c.center, Vector2::new(c.radius, 0.), 1.,
                     c.start_angle, c.end_angle, c.counter_clockwise)
                }
                BoundaryEdge::EllipticArc(c) => (3, c.center, c.major_axis_endpoint,
                    c.minor_axis_ratio, c.start_angle, c.end_angle, c.counter_clockwise),
                _ => return Err(SKIP.into()),
            };
            check(ratio > 0. && ratio <= 1. && u.length() * ratio > 1e-8
                && u.length() <= LIMIT && (end - start).abs() <= TAU)?;
            out.push(tag);
            for n in [center.x, center.y, u.x, u.y, ratio, start, end] { number(out, n)?; }
            out.push(u8::from(ccw));
            // A full turn at two degrees per segment costs at most 180.
            *samples += 180;
            arc_extent(bounds, center, u, ratio, start, end, ccw)?
        };
        check(*samples <= 65536)?;
        include(bounds, a.x, a.y)?;
        include(bounds, b.x, b.y)?;
        let origin = *first.get_or_insert(a);
        if let Some(p) = previous {
            let after = out.len();
            join(out, p, a, samples)?;
            if out.len() != after {
                out[record..].rotate_left(after - record);
                area += (p - origin).cross(&(a - origin));
            }
        }
        previous = Some(b);
        area += (a - origin).cross(&(b - origin)) + segment;
    }
    join(out, previous.ok_or(SKIP)?, first.ok_or(SKIP)?, samples)?;
    check(area.is_finite() && area.abs() > 1e-12)?;
    out[count_at..count_at+2].copy_from_slice(&(count as u16).to_le_bytes());
    Ok(count)
}

pub(super) fn pattern(out: &mut Vec<u8>, lines: &[HatchPatternLine], bounds: [f64; 4], work: &mut f64) -> Result<()> {
    check((1..=128).contains(&lines.len()))?;
    out.extend_from_slice(&(lines.len() as u16).to_le_bytes());
    let [left, bottom, right, top] = bounds;
    for line in lines {
        let base = line.base_point;
        let offset = line.offset;
        for n in [line.angle, base.x, base.y, offset.x, offset.y] {
            number(out, n)?;
        }
        // Mirror the renderer's row spacing and precision limits. An offset
        // parallel to the dash direction cannot generate distinct rows.
        let (sin, cos) = line.angle.sin_cos();
        let spacing = (cos * offset.y - sin * offset.x).abs();
        let span = sin.abs() * (right - left) + cos.abs() * (top - bottom);
        let dx = (left - base.x).abs().max((right - base.x).abs());
        let dy = (bottom - base.y).abs().max((top - base.y).abs());
        check(
            spacing >= 1e-12
                && span / spacing <= 100_000.0
                && (sin.abs() * dx + cos.abs() * dy) / spacing < (1u64 << 53) as f64,
        )?;
        let rows = (span / spacing).ceil() + 2.;
        *work += rows;
        let dashes = &line.dash_lengths;
        check(dashes.len() <= 128)?;
        out.extend_from_slice(&(dashes.len() as u16).to_le_bytes());
        if !dashes.is_empty() {
            let mut period = 0.0;
            for &dash in dashes {
                number(out, dash)?;
                period += dash.abs();
            }
            let along = cos.abs() * (right - left) + sin.abs() * (top - bottom);
            check(
                dashes.iter().any(|&n| n >= 0.0)
                    && period >= 1e-12
                    && period >= (cos.abs() * dx + sin.abs() * dy) * 1e-14
                    && along / period <= 100_000.0,
            )?;
            *work += rows * ((along / period).ceil() + 2.) * dashes.len() as f64;
        }
    }
    Ok(())
}

fn gradient(out: &mut Vec<u8>, g: &HatchGradientPattern) -> Result<()> {
    check(
        g.name.eq_ignore_ascii_case("LINEAR")
            && g.reserved == 0
            && !g.is_single_color
            && g.shift == 0.0
            && g.color_tint == 0.0
            && g.colors.len() == 2,
    )?;
    number(out, g.angle)?;
    for (i, stop) in g.colors.iter().enumerate() {
        check(stop.value == i as f64 && stop.color_name.is_none() && stop.book_name.is_none())?;
        let Color::Rgb { r, g, b } = stop.color else {
            return Err(SKIP.into());
        };
        out.extend_from_slice(&[b, g, r, 0]); // little-endian 0x00RRGGBB
    }
    Ok(())
}

#[cfg(test)]
pub(super) fn encode(h: &Hatch) -> Result<(Vec<u8>, [f64; 4])> {
    check(!h.is_associative)?;
    packet(h, h.elevation, &mut 0.)
}

pub(super) fn packet(h: &Hatch, elevation: f64, work: &mut f64) -> Result<(Vec<u8>, [f64; 4])> {
    scene_packet(h, elevation, work, PacketMode::Compact)
}

pub(super) fn arc_extent(
    bounds: &mut [f64; 4], center: Vector2, u: Vector2, ratio: f64,
    start: f64, end: f64, ccw: bool,
) -> Result<(Vector2, Vector2, f64)> {
    let v = Vector2::new(-u.y, u.x) * ratio;
    let mut sweep = end - start;
    if sweep <= 0. && sweep > -TAU { sweep += TAU; }
    let start = if ccw { start } else { sweep = -sweep; -start };
    let point = |t: f64| center + u * t.cos() + v * t.sin();
    for peak in [v.x.atan2(u.x), v.y.atan2(u.y)] {
        for t in [peak, peak + TAU / 2.] {
            if ((t - start) * sweep.signum()).rem_euclid(TAU) <= sweep.abs() {
                let p = point(t);
                include(bounds, p.x, p.y)?;
            }
        }
    }
    let (a, b) = (point(start), point(start + sweep));
    include(bounds, a.x, a.y)?;
    include(bounds, b.x, b.y)?;
    Ok((a, b, u.cross(&v) * (sweep - sweep.sin())))
}

// A crossing splits a straight bow tie into two even-odd lobes. Insert the
// crossing on both diagonals so the scanline renderer changes sides there.
fn split_crossing(points: &[Vector3]) -> Option<Vec<Vector3>> {
    if points.len() != 4 || points.iter().any(|p| p.z != 0.) { return None; }
    for i in 0..2 {
        let [a, b, c, d] = [points[i], points[i+1], points[i+2], points[(i+3)%4]];
        let cross = |p: Vector3, q: Vector3| p.x*q.y - p.y*q.x;
        let (u, v) = (b-a, d-c);
        let det = cross(u, v);
        if det == 0. { continue; }
        let (t, s) = (cross(c-a, v)/det, cross(c-a, u)/det);
        if t > 0. && t < 1. && s > 0. && s < 1. {
            let hit = a + u*t;
            return Some(vec![a, hit, b, c, hit, d]);
        }
    }
    None
}

#[derive(Clone, Copy, PartialEq)]
pub(super) enum PacketMode { Compact, IndexedCheck, IndexedDisplay }

pub(super) fn scene_packet(h: &Hatch, elevation: f64, work: &mut f64, mode: PacketMode) -> Result<(Vec<u8>, [f64; 4])> {
    let large = mode != PacketMode::Compact;
    let display = mode == PacketMode::IndexedDisplay;
    let max_paths = if large { 256 } else { 128 };
    check(
        h.normal == Vector3::UNIT_Z
            && !h.is_mpolygon
            && h.mpolygon_invalid_loops.is_empty()
            && h.paths.iter().all(|p| h.is_associative != p.boundary_handles.is_empty())
            && h.pattern_angle.abs() <= LIMIT
            && h.pattern_scale > 0.0
            && h.pattern_scale <= LIMIT
            && (0.0..=LIMIT).contains(&h.pixel_size)
            && h.seed_points
                .iter()
                .all(|p| p.x.abs() <= LIMIT && p.y.abs() <= LIMIT)
            && (1..=max_paths).contains(&h.paths.len()),
    )?;
    let mode = if h.gradient_color.enabled {
        2
    } else {
        u8::from(!h.is_solid)
    };
    let mut out = Vec::new();
    number(&mut out, elevation)?;
    out.extend_from_slice(&[h.style as u8, mode]);
    out.extend_from_slice(&(h.paths.len() as u16).to_le_bytes());
    let mut bounds = [LIMIT, LIMIT, -LIMIT, -LIMIT];
    // Pay for additional per-path arrays from the existing edge budget.
    let mut count = h.paths.len().saturating_sub(128) * 8;
    let mut samples = 0;
    for path in &h.paths {
        if path.edges.iter().any(|e| matches!(e, BoundaryEdge::CircularArc(_) | BoundaryEdge::EllipticArc(_))) {
            count += curved_loop(&mut out, &mut bounds, path, &mut samples, large, display)?;
            check(count <= 8192)?;
            continue;
        }
        let points = vertices(path, display)?;
        let split = if large { split_crossing(&points) } else { None };
        let points = split.as_deref().unwrap_or(&points);
        count += points.len();
        check(count <= 8192)?;
        out.push(path.flags.bits() as u8 | 2);
        out.extend_from_slice(&(points.len() as u16).to_le_bytes());
        let origin = points[0];
        let mut area2 = 0.0;
        for (i, &a) in points.iter().enumerate() {
            let b = points[(i + 1) % points.len()];
            for n in [a.x, a.y, a.z] {
                number(&mut out, n)?;
            }
            area2 += (a.x - origin.x) * (b.y - origin.y) - (a.y - origin.y) * (b.x - origin.x);
            // Shared with ImportedHatch. atan(b) <= b for b >= 0 and
            // 360/pi < 115. Avoid rounding differences at sample boundaries.
            let bulge = a.z.abs();
            let paired_arc = points.len() == 2 && bulge >= 1e-10;
            if paired_arc && bulge < 0.02 {
                // Keep the viewer's midpoint in bounds even if center ± radius
                // loses the sagitta to rounding.
                let (dx, dy) = (b.x - a.x, b.y - a.y);
                include(&mut bounds, a.x + (dx + dy * a.z) * 0.5, a.y + (dy - dx * a.z) * 0.5)?;
            }
            let minimum = if paired_arc { 2.0 } else { 1.0 };
            samples += if bulge == 1.0 { 90 } else { (115.0 * bulge).clamp(minimum, 180.0) as usize };
            check(samples <= 65536)?;
            // A short straight edge requires no center/radius calculation.
            // Keep both vertices. Two-point paths and arcs keep their guards.
            // A computed crossing can round exactly to a stored vertex.
            // Its zero-length chord adds neither area nor an arc.
            if display && points.len() > 2 && a.z == 0. {
                include(&mut bounds, a.x, a.y)?;
            } else {
                area2 += edge(&mut bounds, a, b)?;
            }
        }
        // A closed chain can retrace a single axis in several pieces.
        // Preserve it for the viewer's zero-area notice. Signed area alone
        // cannot distinguish a retrace from a self-intersecting outline.
        let flat_pattern = area2 == 0. && display && mode == 1 && h.paths.len() == 1
            && (bounds[0] == bounds[2] || bounds[1] == bounds[3])
            && path.edges.iter().zip(points.iter().cycle().skip(1)).all(|(edge, next)| {
                matches!(edge, BoundaryEdge::Line(line)
                    if line.end.x == next.x && line.end.y == next.y)
            });
        check(area2.is_finite() && (area2 != 0.0 || split.is_some() || flat_pattern))?;
    }
    *work += samples as f64;
    if mode == 1 {
        pattern(&mut out, &h.pattern.lines, bounds, work)?;
    } else {
        check(h.pattern.lines.is_empty())?;
        if mode == 2 {
            gradient(&mut out, &h.gradient_color)?;
        }
    }
    Ok((out, bounds))
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::{
        entities::{HatchStyleType, LineEdge, PolylineEdge},
        types::Vector2,
    };

    fn panel(bulge: f64) -> Hatch {
        let mut h = Hatch::solid();
        let mut path = BoundaryPath::external();
        path.add_edge(BoundaryEdge::Polyline(PolylineEdge {
            is_closed: true,
            vertices: vec![
                Vector3::new(0.0, 0.0, bulge),
                Vector3::new(4.0, 0.0, 0.0),
                Vector3::new(4.0, 1.0, 0.0),
                Vector3::new(0.0, 1.0, 0.0),
            ],
        }));
        h.paths.push(path);
        h
    }

    #[test]
    fn short_straight_edges_are_retained_only_for_display() {
        let mut h = panel(0.);
        let BoundaryEdge::Polyline(poly) = &mut h.paths[0].edges[0] else { panic!() };
        poly.vertices.insert(1, Vector3::new(1e-9, 0., 0.));
        assert!(encode(&h).is_err());
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).is_err());
        let (out, bounds) = scene_packet(&h, 0., &mut 0., PacketMode::IndexedDisplay).unwrap();
        assert_eq!(bounds, [0., 0., 4., 1.]);
        assert_eq!(&out[13..15], &[5, 0]);
        assert_eq!(&out[39..47], &1e-9f64.to_le_bytes());
    }

    #[test]
    fn crossing_is_split_only_for_indexed_display() {
        let mut h = panel(0.);
        let BoundaryEdge::Polyline(p) = &mut h.paths[0].edges[0] else { unreachable!() };
        p.vertices.swap(1,2);
        let points = split_crossing(&p.vertices).unwrap();
        assert_eq!(points[1], Vector3::new(2., 0.5, 0.));
        assert_eq!(points[1], points[4]);
        assert!(packet(&h, 0., &mut 0.).is_err());
        let mut work = 0.;
        scene_packet(&h, 0., &mut work, PacketMode::IndexedCheck).unwrap();
        assert_eq!(work, 6.);
    }

    #[test]
    fn signed_bulges_expand_only_the_swept_side() {
        let mut h = panel(1.0);
        h.style = HatchStyleType::Outer;
        h.elevation = 5.0;
        let (out, bounds) = encode(&h).unwrap();
        assert_eq!(bounds, [0.0, -2.0, 4.0, 1.0]);
        assert_eq!(&out[..8], &5f64.to_le_bytes());
        assert_eq!(&out[8..15], &[1, 0, 1, 0, 3, 4, 0]);
        assert_eq!(&out[31..39], &1f64.to_le_bytes());
        assert_eq!(encode(&panel(-1.0)).unwrap().1, [0.0, 0.0, 4.0, 2.0]);
        assert_eq!(encode(&panel(2.0)).unwrap().1, [-0.5, -4.0, 4.5, 1.0]);
    }

    #[test]
    fn two_vertex_loops_require_a_resolvable_arc_and_charge_both_edges() {
        let pair = |a, b| {
            let mut h = panel(a);
            let BoundaryEdge::Polyline(p) = &mut h.paths[0].edges[0] else { unreachable!() };
            p.vertices.truncate(2);
            p.vertices[1].z = b;
            h
        };
        for (a, b) in [(0., 0.), (1., -1.), (0.01, -0.01), (1e-11, 0.)] {
            assert!(encode(&pair(a, b)).is_err());
        }
        for (a, b, cost) in [(0.01, 0., 3.), (1e-9, 0., 3.), (-0.01, 0.005, 4.)] {
            let mut work = 0.;
            packet(&pair(a, b), 0., &mut work).unwrap();
            assert_eq!(work, cost);
        }
        assert_eq!(encode(&pair(1., -0.5)).unwrap().1, [0., -2., 4., 0.]);
        assert!(encode(&pair(1e-9, 0.)).unwrap().1[1] <= -2e-9);
        let mut work = 0.;
        assert_eq!(packet(&pair(-1., -1.), 0., &mut work).unwrap().1, [0., -2., 4., 2.]);
        assert_eq!(work, 180.);
        assert_eq!(encode(&pair(1., 0.)).unwrap().1, [0., -2., 4., 0.]);
        let mut large = panel(1.);
        let BoundaryEdge::Polyline(p) = &mut large.paths[0].edges[0] else { unreachable!() };
        for v in &mut p.vertices { v.z = 2.; }
        large.paths.resize(128, large.paths[0].clone());
        assert!(encode(&large).is_err());
    }

    #[test]
    fn large_arc_loop_emits_chords_and_respects_total_work() {
        use acadrust::entities::hatch::CircularArcEdge;
        let mut h = Hatch::solid();
        let mut path = BoundaryPath::external();
        let arc = |x| BoundaryEdge::CircularArc(CircularArcEdge {
            center: Vector2::new(x, 0.0), radius: 1., start_angle: 0.,
            end_angle: TAU / 2., counter_clockwise: true,
        });
        path.add_edge(arc(0.));
        h.paths.push(path);
        assert!(encode(&h).is_err());
        let bytes = scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).unwrap().0;
        assert_eq!(&bytes[13..16], &[2,0,2]);
        assert_eq!(bytes[73], 1);
        assert_eq!(&bytes[74..82], &(-1f64).to_le_bytes());
        assert_eq!(&bytes[90..98], &1f64.to_le_bytes());
        h.paths[0].add_edge(arc(4.));
        let bytes = scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).unwrap().0;
        assert_eq!([bytes[13], bytes[15], bytes[73], bytes[106], bytes[164]], [4,2,1,2,1]);
        h.paths.resize(129, h.paths[0].clone());
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).is_ok());
        h.paths.resize(184, h.paths[0].clone());
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).is_err());
    }

    #[test]
    fn line_loops_tolerate_roundoff_but_reject_gaps() {
        let mut h = Hatch::new();
        let mut path = BoundaryPath::external();
        let a = Vector2::ZERO;
        let b = Vector2::new(4.0, 0.0);
        let c = Vector2::new(0.0, 1.0);
        for (start, end) in [(a, b), (b, c), (c, a)] {
            path.add_edge(BoundaryEdge::Line(LineEdge { start, end }));
        }
        h.paths.push(path);
        let (out, bounds) = encode(&h).unwrap();
        assert_eq!(bounds, [0.0, 0.0, 4.0, 1.0]);
        assert_eq!(&out[12..15], &[3, 3, 0]);
        let close = |gap| BoundaryEdge::Line(LineEdge { start: c, end: Vector2::new(gap, 0.) });
        h.paths[0].edges[2] = close(1e-9);
        assert_eq!(encode(&h).unwrap().0, out);
        h.paths[0].edges[2] = close(5e-7);
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).is_err());
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedDisplay).is_ok());
        h.paths[0].edges[2] = close(1e-5);
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedDisplay).is_err());
        assert!(encode(&h).is_err());
        h.paths[0].edges[2] = close(0.);
        h.paths[0].edges.swap(0, 1);
        assert!(encode(&h).is_err());
    }

    #[test]
    fn flat_pattern_requires_exact_closure_and_display_mode() {
        let mut h = Hatch::new();
        h.is_solid = false;
        h.pattern.lines.push(HatchPatternLine {
            angle: 0., base_point: Vector2::ZERO, offset: Vector2::new(0., 1.),
            dash_lengths: vec![2., -1.],
        });
        let mut path = BoundaryPath::external();
        for (a, b) in [(4., 1.), (1., 0.), (0., 3.), (3., 4.)] {
            path.add_edge(BoundaryEdge::Line(LineEdge {
                start: Vector2::new(a, 2.), end: Vector2::new(b, 2.),
            }));
        }
        h.paths.push(path);
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedCheck).is_err());
        let (out, bounds) = scene_packet(&h, 0., &mut 0., PacketMode::IndexedDisplay).unwrap();
        assert_eq!(bounds, [0., 2., 4., 2.]);
        assert_eq!(&out[12..15], &[3, 4, 0]);
        if let BoundaryEdge::Line(last) = &mut h.paths[0].edges[3] {
            last.end.y += 1e-9;
        }
        assert!(scene_packet(&h, 0., &mut 0., PacketMode::IndexedDisplay).is_err());
    }

    #[test]
    fn pattern_preserves_stored_angle_and_signed_dashes() {
        let mut h = panel(0.0);
        h.is_solid = false;
        h.pattern_angle = 0.5;
        h.pattern_scale = 2.0;
        let angle = std::f64::consts::FRAC_PI_4;
        h.pattern.lines.push(HatchPatternLine {
            angle,
            base_point: Vector2::ZERO,
            offset: Vector2::new(-2.0, 2.0),
            dash_lengths: vec![1.0, -0.5],
        });
        let out = encode(&h).unwrap().0;
        h.is_double = true;
        assert_eq!(encode(&h).unwrap().0, out);
        assert_eq!(out[9], 1);
        assert_eq!(&out[111..113], &[1, 0]);
        assert_eq!(&out[113..121], &angle.to_le_bytes());
        assert_eq!(&out[153..155], &[2, 0]);
        assert!(out.ends_with(&(-0.5f64).to_le_bytes()));
        h.pattern.lines[0].dash_lengths[0] = 0.;
        assert!(encode(&h).is_ok());
        h.pattern.lines[0].dash_lengths[0] = -1.;
        assert!(encode(&h).is_err());
        h.pattern.lines[0].dash_lengths[0] = f64::NAN;
        assert!(encode(&h).is_err());
        h.pattern.lines[0].dash_lengths.clear();
        h.pattern.lines[0].offset = Vector2::ZERO;
        assert!(encode(&h).is_err());
    }

    #[test]
    fn linear_gradient_takes_precedence_over_solid_flag() {
        let mut h = panel(0.0);
        let g = &mut h.gradient_color;
        g.enabled = true;
        g.name = "LINEAR".into();
        g.angle = 0.25;
        g.add_color(0.0, Color::Rgb { r: 1, g: 2, b: 3 });
        g.add_color(1.0, Color::Rgb { r: 4, g: 5, b: 6 });
        let out = encode(&h).unwrap().0;
        assert_eq!(out[9], 2);
        assert_eq!(&out[111..119], &0.25f64.to_le_bytes());
        assert_eq!(&out[119..], &[3, 2, 1, 0, 6, 5, 4, 0]);
        h.gradient_color.colors[1].value = 0.5;
        assert!(encode(&h).is_err());
    }

    #[test]
    fn rejects_invalid_or_unsupported_boundaries() {
        let mut h = panel(f64::INFINITY);
        assert!(encode(&h).is_err());
        h = panel(0.0);
        h.is_associative = true;
        assert!(encode(&h).is_err());
        h.is_associative = false;
        h.normal = Vector3::ZERO;
        assert!(encode(&h).is_err());
        h.normal = Vector3::UNIT_Z;
        h.paths.resize(129, h.paths[0].clone());
        assert!(encode(&h).is_err());
    }
}
