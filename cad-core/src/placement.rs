//! Allocation-free placement of one INSERT or MINSERT cell in a planar drawing.

use acadrust::entities::Insert;
use acadrust::types::{Vector2, Vector3};

const SKIP: &str = "Use compatibility reader";
// Stay within the packet's numeric range and ACadRust's scale guard.
const LIMIT: f64 = 1e8;
const MIN_SCALE: f64 = 1e-12;
const ROUNDING: f64 = 64. * f64::EPSILON;

fn bounded(p: Vector3) -> bool {
    p.x.abs() <= LIMIT && p.y.abs() <= LIMIT && p.z.abs() <= LIMIT
}

fn valid_scale(value: f64) -> bool {
    (MIN_SCALE..=LIMIT).contains(&value.abs())
}

/// The source block base maps to the cell's world-space anchor. Keeping them
/// separate avoids subtracting two large scaled coordinates for nearby points.
#[derive(Clone, Copy, Debug)]
pub(super) struct Placement {
    base: Vector3,
    anchor: Vector3,
    x_axis: Vector2,
    y_axis: Vector2,
    z_scale: f64,
}

impl Placement {
    pub(super) fn identity() -> Self {
        Self {
            base: Vector3::ZERO,
            anchor: Vector3::ZERO,
            x_axis: Vector2::UNIT_X,
            y_axis: Vector2::UNIT_Y,
            z_scale: 1.,
        }
    }

    // DWG spatial filters store three affine rows, including translation.
    // The inverse maps the original clip coordinates into the definition.
    pub(super) fn clip_frame(m: [f64; 12]) -> Option<Self> {
        let x_axis = Vector2::new(m[0], m[4]);
        let y_axis = Vector2::new(m[1], m[5]);
        let anchor = Vector3::new(m[3], m[7], m[11]);
        if !bounded(anchor) || !valid_scale(m[10]) || !valid_scale(x_axis.length())
            || !valid_scale(y_axis.length()) || [m[2], m[6], m[8], m[9]] != [0.; 4]
            || x_axis.cross(&y_axis).abs() <= ROUNDING * x_axis.length() * y_axis.length()
        {
            return None;
        }
        Some(Self { base: Vector3::ZERO, anchor, x_axis, y_axis, z_scale: m[10] })
    }

    pub(super) fn child(
        &self,
        insert: &Insert,
        base: Vector3,
        row: u16,
        column: u16,
    ) -> super::Result<Self> {
        self.cell_frames(insert, base, row, column).map(|(block, _)| block)
    }

    // ATTDEF belongs to the definition. ATTRIB is already positioned in
    // parent space and needs only the rotated row and column displacement.
    pub(super) fn cell_frames(
        &self,
        insert: &Insert,
        base: Vector3,
        row: u16,
        column: u16,
    ) -> super::Result<(Self, Self)> {
        let sx = insert.x_scale();
        let sy = insert.y_scale();
        let sz = insert.z_scale();
        if insert.normal != Vector3::UNIT_Z
            || row >= insert.row_count
            || column >= insert.column_count
            || !bounded(base)
            || !bounded(insert.insert_point)
            || !insert.rotation.is_finite()
            || !valid_scale(sx)
            || !valid_scale(sy)
            || !valid_scale(sz)
        {
            return Err(SKIP.into());
        }

        // ACadRust angles are radians. Cell spacing rotates with the reference
        // but is independent of its signed scales. The parent still acts on it.
        let dx = f64::from(column) * insert.column_spacing;
        let dy = f64::from(row) * insert.row_spacing;
        let (sin, cos) = insert.rotation.sin_cos();
        let offset = Vector3::new(cos * dx - sin * dy, sin * dx + cos * dy, 0.);
        let cell = insert.insert_point + offset;
        if !bounded(cell) {
            return Err(SKIP.into());
        }

        // Keep both basis columns. Rotating under a nonuniform parent can
        // introduce shear that cannot be represented by a single INSERT.
        let child = Self {
            base,
            anchor: self.point(cell),
            x_axis: (self.x_axis * cos + self.y_axis * sin) * sx,
            y_axis: (self.y_axis * cos - self.x_axis * sin) * sy,
            z_scale: self.z_scale * sz,
        };
        let x = child.x_axis.length();
        let y = child.y_axis.length();
        if !bounded(child.anchor)
            || !valid_scale(child.z_scale)
            || !valid_scale(x)
            || !valid_scale(y)
            || child.x_axis.cross(&child.y_axis).abs() <= ROUNDING * x * y
        {
            return Err(SKIP.into());
        }
        let shift = self.x_axis * offset.x + self.y_axis * offset.y;
        let attributes = Self {
            anchor: self.anchor + Vector3::new(shift.x, shift.y, 0.),
            ..*self
        };
        Ok((child, attributes))
    }

    pub(super) fn point(&self, p: Vector3) -> Vector3 {
        let delta = p - self.base;
        let xy = self.x_axis * delta.x + self.y_axis * delta.y;
        self.anchor + Vector3::new(xy.x, xy.y, self.z_scale * delta.z)
    }

    pub(super) fn basis(&self) -> [Vector2; 2] {
        [self.x_axis, self.y_axis]
    }

    pub(super) fn mirrored(&self) -> bool {
        self.x_axis.cross(&self.y_axis) < 0.
    }

    /// A circle survives a reflection but becomes an ellipse under shear or
    /// unequal XY magnification. Test the composed plane, independently of Z.
    pub(super) fn circle_scale(&self) -> super::Result<f64> {
        let x = self.x_axis.length();
        let y = self.y_axis.length();
        if (x - y).abs() > ROUNDING * x.max(y)
            || self.x_axis.dot(&self.y_axis).abs() > ROUNDING * x * y
        {
            return Err(SKIP.into());
        }
        Ok(x)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::{FRAC_PI_2, FRAC_PI_4};

    fn close(actual: Vector3, expected: Vector3) {
        assert!(
            (actual - expected).length() < 1e-10,
            "{actual:?} != {expected:?}"
        );
    }

    #[test]
    fn cell_spacing_rotates_without_scaling_and_base_precedes_scale() {
        let base = Vector3::new(4., 6., 8.);
        let insert = Insert::new("array", Vector3::new(10., 20., 30.))
            .with_scale(2., 3., -4.)
            .with_rotation(FRAC_PI_2)
            .with_array(4, 3, 8., -5.);
        let (placement, attributes) = Placement::identity().cell_frames(&insert, base, 2, 3).unwrap();
        close(attributes.point(Vector3::new(8., 24., 7.)), Vector3::new(18., 48., 7.));
        // Cell offset (24, -10) becomes (10, 24). The local delta (1, 2, 3)
        // contributes (-6, 2, -12) after scale and a quarter turn.
        close(placement.point(base), Vector3::new(20., 44., 30.));
        close(
            placement.point(Vector3::new(5., 8., 11.)),
            Vector3::new(14., 46., 18.),
        );
        assert!(placement.circle_scale().is_err());
    }

    #[test]
    fn nested_rotated_mirrors_preserve_bases_and_elevation() {
        let outer = Insert::new("outer", Vector3::new(100., -30., 50.))
            .with_scale(2., 3., -2.)
            .with_rotation(FRAC_PI_2);
        let inner = Insert::new("inner", Vector3::new(10., 20., 30.))
            .with_scale(-2., 1., 3.)
            .with_rotation(FRAC_PI_2);
        let parent = Placement::identity()
            .child(&outer, Vector3::new(1., 2., 3.), 0, 0)
            .unwrap();
        let child = parent
            .child(&inner, Vector3::new(1., 2., 4.), 0, 0)
            .unwrap();
        // Inner result (7, 18, 36), then outer placement.
        close(
            child.point(Vector3::new(2., 5., 6.)),
            Vector3::new(52., -18., -16.),
        );
    }

    #[test]
    fn circle_checks_both_column_lengths_and_orthogonality() {
        let root = Placement::identity();
        let block = Insert::new("block", Vector3::ZERO);
        let mirror = block
            .clone()
            .with_scale(-2., 2., 5.)
            .with_rotation(FRAC_PI_4);
        let mirrored = root.child(&mirror, Vector3::ZERO, 0, 0).unwrap();
        assert!((mirrored.circle_scale().unwrap() - 2.).abs() < 1e-12);
        let stretch = block.clone().with_scale(2., 1., 1.);
        let parent = root.child(&stretch, Vector3::ZERO, 0, 0).unwrap();
        let shear = block.clone().with_rotation(FRAC_PI_4);
        let skewed = parent.child(&shear, Vector3::ZERO, 0, 0).unwrap();
        assert!((skewed.x_axis.length() - skewed.y_axis.length()).abs() < 1e-12);
        assert!(skewed.circle_scale().is_err());
        let undo = block.with_scale(0.5, 1., 1.);
        let restored = parent.child(&undo, Vector3::ZERO, 0, 0).unwrap();
        assert_eq!(restored.circle_scale().unwrap(), 1.);
    }

    #[test]
    fn rejects_unsupported_frames_bad_indices_and_singular_scales() {
        let root = Placement::identity();
        let mut insert = Insert::new("block", Vector3::ZERO);
        let rejected = |value: &Insert| root.child(value, Vector3::ZERO, 0, 0).is_err();
        assert!(root.child(&insert, Vector3::ZERO, 1, 0).is_err());
        assert!(root.child(&insert, Vector3::ZERO, 0, 1).is_err());
        assert!(rejected(&insert.clone().with_normal(-Vector3::UNIT_Z)));
        assert!(rejected(&insert.clone().with_normal(Vector3::UNIT_Y)));
        assert!(rejected(&insert.clone().with_rotation(f64::NAN)));
        assert!(rejected(&insert.clone().with_array(
            2,
            1,
            f64::INFINITY,
            0.
        )));
        insert.set_scale_unchecked(1., 0., 1.);
        assert!(rejected(&insert));
        insert.set_scale_unchecked(1., 1., f64::NAN);
        assert!(rejected(&insert));
        insert.set_scale_unchecked(1e6, 1., 1.);
        let large = root.child(&insert, Vector3::ZERO, 0, 0).unwrap();
        assert!(large.child(&insert, Vector3::ZERO, 0, 0).is_err());
    }
}
