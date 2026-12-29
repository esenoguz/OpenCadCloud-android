//! Preserve each mesh as one source entity. Resolve topology before sending
//! a bounded vertex array and one-based triangle/quad references to the viewer.
use super::{accept, SKIP};
use crate::{placement::Placement, Result};
use acadrust::{types::Vector3, EntityType};

pub(super) const LIMIT: usize = 16_384;

pub(super) fn dimensions(item: &EntityType) -> Result<(usize, usize)> {
    let (vertices, faces) = match item {
        EntityType::PolyfaceMesh(p) => (p.vertices.len(), p.faces.len()),
        EntityType::PolygonMesh(p) => {
            let m = usize::try_from(p.m_vertex_count).map_err(|_| SKIP)?;
            let n = usize::try_from(p.n_vertex_count).map_err(|_| SKIP)?;
            let flags = p.flags.bits();
            accept(flags & !33 == 16 && p.smooth_type as i16 == 0
                && m >= 2 && n >= 2 && m * n == p.vertices.len())?;
            let rows = m - usize::from(flags & 1 == 0);
            let cols = n - usize::from(flags & 32 == 0);
            (m * n, rows * cols)
        }
        _ => return Err(SKIP.into()),
    };
    accept((3..=LIMIT).contains(&vertices) && (1..=LIMIT).contains(&faces))?;
    Ok((vertices, faces))
}

pub(crate) fn indices(raw: [i16; 4], n: usize) -> Result<[u16; 4]> {
    // A negative reference hides the edge. Fills still use that vertex.
    let mut refs = raw.map(i16::unsigned_abs);
    // Some exporters repeat the first or last corner to close a triangle.
    if refs[3] == refs[0] || refs[3] == refs[2] { refs[3] = 0; }
    let count = if refs[3] == 0 { 3 } else { 4 };
    for i in 0..count {
        accept(refs[i] != 0 && usize::from(refs[i]) <= n && !refs[..i].contains(&refs[i]))?;
    }
    Ok(refs)
}

pub(super) fn encode(item: &EntityType, frame: &Placement, out: &mut Vec<u8>) -> Result<[f64; 4]> {
    let (vertices, faces) = dimensions(item)?;
    accept(out.len() + 4 + vertices * 24 + faces * 8 <= crate::LIMIT)?;
    out.extend_from_slice(&(vertices as u16).to_le_bytes());
    out.extend_from_slice(&(faces as u16).to_le_bytes());
    let mut bounds = [f64::INFINITY, f64::INFINITY, f64::NEG_INFINITY, f64::NEG_INFINITY];
    let mut vertex = |point: Vector3| -> Result<()> {
        let q = frame.point(point);
        crate::simple_plan::numbers(out, &[q.x, q.y, q.z])?;
        bounds[0] = bounds[0].min(q.x);
        bounds[1] = bounds[1].min(q.y);
        bounds[2] = bounds[2].max(q.x);
        bounds[3] = bounds[3].max(q.y);
        Ok(())
    };
    match item {
        EntityType::PolyfaceMesh(p) => {
            for v in &p.vertices { vertex(v.location)?; }
            for f in &p.faces {
                for index in indices([f.index1, f.index2, f.index3, f.index4], vertices)? {
                    out.extend_from_slice(&index.to_le_bytes());
                }
            }
        }
        EntityType::PolygonMesh(p) => {
            for v in &p.vertices { vertex(v.location)?; }
            let m = p.m_vertex_count as usize;
            let n = p.n_vertex_count as usize;
            let id = |r: usize, c: usize| ((r % m) * n + c % n + 1) as u16;
            for r in 0..m - usize::from(p.flags.bits() & 1 == 0) {
                for c in 0..n - usize::from(p.flags.bits() & 32 == 0) {
                    for i in [id(r,c), id(r+1,c), id(r+1,c+1), id(r,c+1)] {
                        out.extend_from_slice(&i.to_le_bytes());
                    }
                }
            }
        }
        _ => return Err(SKIP.into()),
    }
    Ok(bounds)
}

#[test]
fn mesh_indices_reject_invalid_faces() {
    assert_eq!(indices([-2, 1, 3, 0], 3).unwrap(), [2, 1, 3, 0]);
    for last in [1, -1, 3, -3] {
        assert_eq!(indices([1, 2, 3, last], 3).unwrap(), [1, 2, 3, 0]);
    }
    for invalid in [[1, 2, 3, 2], [1, 0, 2, 3], [1, -1, 2, 0], [1, 2, 3, 4], [1, 2, i16::MIN, 0]] {
        assert!(indices(invalid, 3).is_err());
    }
}
