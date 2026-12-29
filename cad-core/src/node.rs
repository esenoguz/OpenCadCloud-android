//! Direct POINT records retain the drawing's marker settings and snap position.
use acadrust::{types::Vector3, CadDocument, EntityType};

const SKIP: &str = "Use compatibility reader";
const LIMIT: f64 = 1e8;

pub(super) fn encode(doc: &CadDocument, item: &EntityType) -> crate::Result<Vec<f64>> {
    let EntityType::Point(point) = item else {
        return Err(SKIP.into());
    };
    let p = point.location;
    let mode = doc.header.point_display_mode;
    let size = doc.header.point_display_size;
    // Match geometry/point_marker.h: base 0..4 with circle (32) and square
    // (64) independently selectable. Mode 1 still supplies a node snap.
    if point.normal != Vector3::UNIT_Z
        || point.thickness != 0.0
        || point.x_axis_angle != 0.0
        || !(0..=127).contains(&mode)
        || (mode & 31) > 4
        || ![p.x, p.y, p.z, size].iter().all(|v| v.abs() <= LIMIT)
    {
        return Err(SKIP.into());
    }
    // Zero and negative sizes are viewport-relative. Only positive values
    // express a diameter in drawing units.
    Ok(vec![p.x, p.y, p.z, f64::from(mode), size])
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::{entities::Point, types::DxfVersion};

    #[test]
    fn retains_all_marker_combinations_and_size_conventions() {
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        let item = EntityType::Point(Point::from_coords(12.0, -3.5, 8.0));
        for frame in [0, 32, 64, 96] {
            for shape in 0..=4 {
                let mode = frame | shape;
                doc.header.point_display_mode = mode;
                for size in [0.0, -2.5, 4.0] {
                    doc.header.point_display_size = size;
                    assert_eq!(
                        encode(&doc, &item).unwrap(),
                        [12.0, -3.5, 8.0, f64::from(mode), size]
                    );
                }
            }
        }
    }

    #[test]
    fn rejects_unsupported_marker_bits_and_invalid_sizes() {
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        let item = EntityType::Point(Point::new());
        for mode in [-1, 5, 63, 70, 101, 129] {
            doc.header.point_display_mode = mode;
            assert!(encode(&doc, &item).is_err());
        }
        doc.header.point_display_mode = 0;
        for size in [f64::NAN, f64::INFINITY, -LIMIT - 1.0, LIMIT + 1.0] {
            doc.header.point_display_size = size;
            assert!(encode(&doc, &item).is_err());
        }
    }

    #[test]
    fn rejects_nonplanar_rotated_or_unbounded_nodes() {
        let doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut p = Point::new();
        p.normal = Vector3::UNIT_X;
        assert!(encode(&doc, &EntityType::Point(p.clone())).is_err());
        p.normal = Vector3::UNIT_Z;
        p.thickness = 0.25;
        assert!(encode(&doc, &EntityType::Point(p.clone())).is_err());
        p.thickness = 0.0;
        p.x_axis_angle = 0.5;
        assert!(encode(&doc, &EntityType::Point(p.clone())).is_err());
        p.x_axis_angle = 0.0;
        p.location.z = f64::NAN;
        assert!(encode(&doc, &EntityType::Point(p.clone())).is_err());
        p.location = Vector3::new(LIMIT + 1.0, 0.0, 0.0);
        assert!(encode(&doc, &EntityType::Point(p)).is_err());
    }
}
