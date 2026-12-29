//! Import only complete three-point preview streams. No opaque DWG
//! commands, object links or class data are forwarded to the renderer.
use super::{accept, SKIP};
use crate::Result;
use acadrust::{entities::ExtendedEntityData, EntityType};

pub(super) fn carrier(item: &EntityType) -> bool {
    match item {
        EntityType::Ray(_) | EntityType::XLine(_) => true,
        EntityType::Extended(e) => matches!(&e.data, ExtendedEntityData::Proxy(p)
            if p.proxy_id == 498 && !p.from_dxf),
        _ => false,
    }
}

fn word(input: &mut &[u8]) -> Result<u32> {
    let (n, tail) = input.split_first_chunk::<4>().ok_or(SKIP)?;
    *input = tail;
    Ok(u32::from_le_bytes(*n))
}

pub(crate) struct Curve {
    pub circle: bool,
    pub points: [f64; 9],
}

pub(super) fn read(mut bytes: &[u8], remaining: usize) -> Result<Vec<Curve>> {
    let length = bytes.len();
    accept(word(&mut bytes)? as usize == length)?;
    let count = word(&mut bytes)? as usize;
    accept((1..=remaining).contains(&count))?;
    let mut curves = Vec::with_capacity(count);
    for _ in 0..count {
        curves.push(read_record(&mut bytes)?);
    }
    accept(bytes.is_empty())?;
    Ok(curves)
}

pub(crate) fn read_record(bytes: &mut &[u8]) -> Result<Curve> {
    let size = word(bytes)?;
    let circle = match (word(bytes)?, size) {
        (3, 80) => true,
        (5, 84) => false,
        _ => return Err(SKIP.into()),
    };
    let mut points = [0.; 9];
    for n in &mut points {
        let (raw, tail) = bytes.split_first_chunk::<8>().ok_or(SKIP)?;
        *n = f64::from_le_bytes(*raw);
        accept(n.abs() <= 1e8)?;
        *bytes = tail;
    }
    // Arc type zero is the open arc. A sector requires extra geometry.
    if !circle {
        accept(word(bytes)? == 0)?;
    }
    let [x, y, z, a, b, c, u, v, w] = points;
    accept(z == c && z == w)?;
    let ab = (a - x).hypot(b - y);
    let ac = (u - x).hypot(v - y);
    let bc = (u - a).hypot(v - b);
    let area = ((a - x) * (v - y) - (b - y) * (u - x)).abs();
    // Bound both the radius and the angle at each corner. A nearly
    // closed arc must never turn into a circle and lose its endpoints.
    accept(ab.min(ac).min(bc) > 1e-8 && area > 1e-7 * (ab * ac).max(ab * bc).max(ac * bc)
        && ab * ac * bc <= 2e8 * area)?;
    Ok(Curve { circle, points })
}
