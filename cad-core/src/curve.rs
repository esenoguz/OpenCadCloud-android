//! Planar curves in model and block space. ACadRust keeps DWG angles and ellipse parameters
//! in radians, including the original end parameter on a wrapped interval.
use crate::placement::Placement;
use acadrust::{types::Vector3, EntityType};
use std::f64::consts::{PI, TAU};

const LIMIT: f64 = 1e8;
const SKIP: &str = "Use compatibility reader";

// Mirror ArcSamples before or after an affine block placement. DrawArc and drawEllipse wrap
// once and truncate the number of two-degree steps, with at least one chord.
pub(super) fn segments(item: &EntityType) -> crate::Result<usize> {
    let (start, end) = match item {
        EntityType::Circle(_) => (0., TAU),
        EntityType::Arc(a) => (a.start_angle, a.end_angle),
        EntityType::Ellipse(e) => (e.start_parameter, e.end_parameter),
        _ => return Err(SKIP.into()),
    };
    let span = end - start;
    if !span.is_finite() || span == 0.0 || span <= -TAU || span > TAU {
        return Err(SKIP.into());
    }
    let sweep = if span < 0.0 { span + TAU } else { span };
    Ok((sweep / (PI / 90.0)).clamp(1.0, 512.0) as usize)
}

pub(super) fn encode_in_frame(
    item: &EntityType,
    placement: Option<Placement>,
) -> crate::Result<(u8, Vec<f64>, [f64; 4])> {
    let (kind, center, major, ratio, start, end) = match item {
        // Under nonuniform scale the circle becomes an ellipse. A full local
        // turn retains the original quadrant snaps and has no artificial seam.
        EntityType::Circle(c)
            if placement.is_some() && c.normal == Vector3::UNIT_Z
                && c.thickness == 0. && c.radius > 0. =>
        {
            (8, c.center, Vector3::new(c.radius, 0., 0.), 1., 0., TAU)
        }
        EntityType::Arc(a)
            if a.normal == Vector3::UNIT_Z && a.thickness == 0.0 && a.radius > 0.0 =>
        {
            (
                8,
                a.center,
                Vector3::new(a.radius, 0.0, 0.0),
                1.0,
                a.start_angle,
                a.end_angle,
            )
        }
        EntityType::Ellipse(e) if e.normal == Vector3::UNIT_Z && e.major_axis.z == 0.0 => (
            9,
            e.center,
            e.major_axis,
            e.minor_axis_ratio,
            e.start_parameter,
            e.end_parameter,
        ),
        _ => return Err(SKIP.into()),
    };
    let length = major.x.hypot(major.y);
    let delta = end - start;
    // ACadRust and the viewer disagree on coincident angles. Only an
    // explicit positive turn denotes a full curve on this import path.
    let sweep = if delta < 0.0 { delta + TAU } else { delta };
    if !(length <= LIMIT
        && ratio > 0.0
        && ratio <= 1.0
        && length * ratio > 1e-8
        && sweep > 0.0
        && sweep <= TAU
        && [center.x, center.y, center.z, start, end]
            .iter()
            .all(|n| n.abs() <= LIMIT))
    {
        return Err(SKIP.into());
    }

    // Transform the two displacement vectors independently. They can cease
    // to be orthogonal under shear, but the source parameters stay exact.
    let frame = placement.unwrap_or_else(Placement::identity);
    let center = frame.point(center);
    let [x, y] = frame.basis();
    let u = x * major.x + y * major.y;
    let v = (y * major.x - x * major.y) * ratio;
    if placement.is_some() {
        let longest = u.length().max(v.length());
        let altitude = u.cross(&v).abs() / longest;
        if !(longest <= LIMIT && altitude > 1e-8 && center.z.abs() <= LIMIT) {
            return Err(SKIP.into());
        }
    }

    // Each coordinate has two stationary parameters, shifted by PI.
    // Endpoints always participate, even when neither extremum is swept.
    let (s0, c0) = start.sin_cos();
    let (s1, c1) = end.sin_cos();
    let range = |offset: f64, u: f64, v: f64| {
        let a = offset + u * c0 + v * s0;
        let b = offset + u * c1 + v * s1;
        let peak = v.atan2(u);
        let amplitude = u.hypot(v);
        let swept = |t: f64| (t - start).rem_euclid(TAU) <= sweep;
        let min = if swept(peak + PI) {
            offset - amplitude
        } else {
            a.min(b)
        };
        let max = if swept(peak) {
            offset + amplitude
        } else {
            a.max(b)
        };
        (min, max)
    };
    let (left, right) = range(center.x, u.x, v.x);
    let (bottom, top) = range(center.y, u.y, v.y);
    let bounds = [left, bottom, right, top];
    if !bounds.iter().all(|n| n.abs() <= LIMIT) {
        return Err(SKIP.into());
    }
    let mut data = Vec::with_capacity(if kind == 8 { 6 } else { 8 });
    data.extend_from_slice(&[center.x, center.y, center.z, major.x]);
    if kind == 9 {
        data.extend_from_slice(&[major.y, ratio]);
    }
    data.extend_from_slice(&[start, end]);
    if placement.is_some() {
        data.extend_from_slice(&[x.x, x.y, y.x, y.y]);
    }
    Ok((kind, data, bounds))
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::entities::{Arc, Ellipse};
    use std::f64::consts::FRAC_PI_2;

    fn encode(item: &EntityType) -> crate::Result<(u8, Vec<f64>, [f64; 4])> {
        encode_in_frame(item, None)
    }

    fn close(actual: [f64; 4], expected: [f64; 4]) {
        for (a, b) in actual.into_iter().zip(expected) {
            assert!((a - b).abs() < 1e-12, "{actual:?} != {expected:?}");
        }
    }

    #[test]
    fn reflected_block_keeps_local_sweep_and_world_bounds() {
        use acadrust::entities::Insert;
        let insert = Insert::new("outer", Vector3::new(23., 22., 5.))
            .with_scale(-2., 3., -2.)
            .with_rotation(FRAC_PI_2);
        let frame = Placement::identity()
            .child(&insert, Vector3::new(1., 2., 1.), 0, 0)
            .unwrap();
        let arc = Arc::from_coords(1., 3.5, 2., 0.5, 3. * FRAC_PI_2, FRAC_PI_2);
        let (_, data, bounds) = encode_in_frame(&EntityType::Arc(arc), Some(frame)).unwrap();
        close(bounds, [17., 21., 20., 22.]);
        close(data[..4].try_into().unwrap(), [18.5, 22., 3., 0.5]);
        close(data[6..].try_into().unwrap(), [0., -2., -3., 0.]);
        assert_eq!(&data[4..6], &[3. * FRAC_PI_2, FRAC_PI_2]);

        let mut ellipse = Ellipse::from_center_axes(
            Vector3::new(3., 3.5, 2.), Vector3::UNIT_X, 0.5,
        );
        ellipse.end_parameter = PI;
        let (_, data, bounds) = encode_in_frame(&EntityType::Ellipse(ellipse), Some(frame)).unwrap();
        close(bounds, [17., 16., 18.5, 20.]);
        close(data[8..].try_into().unwrap(), [0., -2., -3., 0.]);
    }

    #[test]
    fn wrapped_arc_keeps_original_angles_and_excludes_center() {
        let start = 300f64.to_radians();
        let end = 60f64.to_radians();
        let a = Arc::from_coords(5.0, -2.0, 3.0, 4.0, start, end);
        let (kind, data, bounds) = encode(&EntityType::Arc(a)).unwrap();
        assert_eq!(kind, 8);
        assert_eq!(data, [5.0, -2.0, 3.0, 4.0, start, end]);
        let dy = 12f64.sqrt();
        close(bounds, [7.0, -2.0 - dy, 9.0, -2.0 + dy]);
    }

    #[test]
    fn eccentric_partial_ellipse_uses_parameter_not_polar_angle() {
        let center = Vector3::new(10.0, -3.0, 7.0);
        let mut e = Ellipse::from_center_axes(center, Vector3::new(4.0, 3.0, 0.0), 0.2);
        e.end_parameter = FRAC_PI_2;
        let (kind, data, bounds) = encode(&EntityType::Ellipse(e)).unwrap();
        assert_eq!(kind, 9);
        assert_eq!(data, [10., -3., 7., 4., 3., 0.2, 0., FRAC_PI_2]);
        close(bounds, [9.4, -2.2, 14., -3. + 3f64.hypot(0.8)]);
    }

    #[test]
    fn rotated_ellipse_has_distinct_extrema_on_full_and_wrapped_sweeps() {
        let mut e = Ellipse::from_center_axes(Vector3::ZERO, Vector3::new(3., 4., 0.), 0.5);
        let x = 3f64.hypot(2.);
        let y = 4f64.hypot(1.5);
        close(
            encode(&EntityType::Ellipse(e.clone())).unwrap().2,
            [-x, -y, x, y],
        );
        e.start_parameter = 3. * FRAC_PI_2;
        e.end_parameter = FRAC_PI_2;
        close(
            encode(&EntityType::Ellipse(e)).unwrap().2,
            [-2., -1.5, x, y],
        );
    }

    #[test]
    fn rejects_ambiguous_intervals_nonplanar_or_out_of_range_geometry() {
        for end in [0., -TAU, TAU * 2., f64::NAN] {
            let a = Arc::from_center_radius_angles(Vector3::ZERO, 1., 0., end);
            assert!(encode(&EntityType::Arc(a)).is_err());
        }
        let mut a = Arc::new();
        a.center.x = LIMIT;
        assert!(encode(&EntityType::Arc(a)).is_err());
        let mut e = Ellipse::new();
        e.major_axis.z = 1.;
        assert!(encode(&EntityType::Ellipse(e.clone())).is_err());
        e.major_axis = Vector3::UNIT_X;
        for ratio in [0., -1., 1.1, f64::INFINITY] {
            e.minor_axis_ratio = ratio;
            assert!(encode(&EntityType::Ellipse(e.clone())).is_err());
        }
    }
}
