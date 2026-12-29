//! The input is the existing draft payload prefixed by the color and erase handle.
//! The authored and external writers share command parsing but use separate preservation checks.
use super::{read, simple_plan, verified, Result};
use acadrust::entities::LwPolyline;
use acadrust::types::{Color, Handle, LineWeight, Vector2};
use acadrust::{CadDocument, EntityType};

const LAYER: &str = "OpenCadCloud-Drawing";
pub(crate) const MARKER: &[u8] = b"\x04\x0aOCC_PEN_01";
const INVALID: &str = "Kalem verisi doğrulanamadı.";

// Pressure strokes have DWG lineweight zero. Android uses a valid picker
// value for the nominal width and the vertex widths for actual geometry.
pub(crate) fn catalog_width(weight: i16) -> i16 {
    if weight == 0 { 30 } else { weight }
}

fn number(value: Option<&str>) -> Result<f64> {
    value
        .and_then(|v| v.parse::<f64>().ok())
        .filter(|n| n.is_finite() && n.abs() <= 1e8)
        .ok_or_else(|| INVALID.into())
}

fn integer<T: std::str::FromStr>(value: Option<&str>) -> Result<T> {
    value
        .and_then(|v| v.parse().ok())
        .ok_or_else(|| INVALID.into())
}

fn marked(doc: &CadDocument, pen: &LwPolyline) -> bool {
    let Some(app) = doc.app_ids.get("ACAD") else {
        return false;
    };
    matches!(pen.common.extended_data.raw_dwg_eed.as_slice(), [(id,payload)] if *id==app.handle.value() && payload.as_slice()==MARKER)
}

pub(super) fn valid(doc: &CadDocument, pen: &LwPolyline) -> bool {
    pen.common.layer == LAYER && marked(doc, pen)
}

// Verify all vertices, including the last width, separately from the simple preview.
pub(super) fn same(before: &CadDocument, after: &CadDocument) -> bool {
    let pens = |doc: &CadDocument| {
        doc.model_space_entities()
            .filter_map(|e| match e {
                EntityType::LwPolyline(p) if valid(doc, p) => {
                    Some((p.common.handle, p.vertices.clone()))
                }
                _ => None,
            })
            .collect::<Vec<_>>()
    };
    pens(before) == pens(after)
}

pub(crate) fn parse_header(header: &str) -> Result<(i16,u64,LwPolyline)> {
    let mut tokens = header.split(' ');
    let color: i16 = integer(tokens.next())?;
    let erase: u64 = integer(tokens.next())?;
    if !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        || tokens.next() != Some("1")
        || tokens.next() != Some("0")
    {
        return Err(INVALID.into());
    }
    let _height = number(tokens.next())?;
    let count: usize = integer(tokens.next())?;
    if !(2..=256).contains(&count) {
        return Err(INVALID.into());
    }
    let mut pen = LwPolyline::new();
    for _ in 0..count {
        pen.add_point(Vector2::new(number(tokens.next())?, number(tokens.next())?));
    }
    if tokens.next().is_some() {
        return Err(INVALID.into());
    }
    Ok((color,erase,pen))
}

fn apply(doc: &mut CadDocument, header: &str, suffix: &str) -> Result<()> {
    let (color,erase,pen) = parse_header(header)?;
    if erase != 0 {
        let handle = Handle::new(erase);
        let Some(EntityType::LwPolyline(old)) = doc.get_entity(handle) else {
            return Err(INVALID.into());
        };
        if suffix != "ERASE_PEN"
            || !valid(doc, old)
            || old.common.color != Color::from_index(color)
            || !old
                .vertices
                .iter()
                .map(|v| v.location)
                .eq(pen.vertices.iter().map(|v| v.location))
        {
            return Err(INVALID.into());
        }
        doc.remove_entity(handle).ok_or(INVALID)?;
        return Ok(());
    }
    let app = doc.app_ids.get("ACAD").ok_or(INVALID)?.handle.value();
    let pen = prepare_stroke(pen, color, suffix, app)?;
    super::ensure_draft_layer(doc, LAYER)?;
    doc.add_entity(EntityType::LwPolyline(pen))
        .map_err(|e| e.to_string())?;
    Ok(())
}

pub(crate) fn prepare_stroke(mut pen: LwPolyline, color: i16, suffix: &str, app: u64) -> Result<LwPolyline> {
    if pen
        .vertices
        .windows(2)
        .all(|pair| pair[0].location == pair[1].location)
    {
        return Err(INVALID.into());
    }
    let count = pen.vertices.len();
    let mut style = suffix.split(' ');
    let weight: i16 = match style.next() {
        Some("PEN") => {
            let w = integer(style.next())?;
            if !matches!(
                w,
                15 | 30 | 50 | 60 | 70 | 90 | 100 | 120 | 140 | 158 | 200 | 211
            ) {
                return Err(INVALID.into());
            }
            w
        }
        Some("PENWIDTHS") => {
            let mut widths = Vec::with_capacity(count);
            for _ in 0..count {
                let w = number(style.next())?;
                if w <= 0. {
                    return Err(INVALID.into());
                }
                widths.push(w);
            }
            for (i, v) in pen.vertices.iter_mut().enumerate() {
                v.start_width = widths[i];
                v.end_width = widths[(i + 1).min(count - 1)];
            }
            0
        }
        _ => return Err(INVALID.into()),
    };
    if style.next().is_some() {
        return Err(INVALID.into());
    }
    pen.common.layer = LAYER.into();
    pen.common.color = Color::from_index(color);
    pen.common.line_weight = LineWeight::from_value(weight);
    pen.common
        .extended_data
        .raw_dwg_eed
        .push((app, MARKER.to_vec()));
    Ok(pen)
}

pub(super) fn apply_batch(doc: &mut CadDocument, payload: &[u8]) -> Result<()> {
    if payload.is_empty() || payload.len() > 384 * 1024 {
        return Err(INVALID.into());
    }
    let mut lines = std::str::from_utf8(payload)
        .map_err(|_| INVALID)?
        .split('\n');
    let mut count = 0;
    while let Some(header) = lines.next() {
        count += 1;
        if count > 256 {
            return Err(INVALID.into());
        }
        apply(doc, header, lines.next().ok_or(INVALID)?)?;
    }
    Ok(())
}

pub fn batch(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    if payload.is_empty() || payload.len() > 384 * 1024 {
        return Err(INVALID.into());
    }
    simple_plan::encode(bytes)?;
    let mut doc = read(bytes)?;
    apply_batch(&mut doc, payload)?;
    simple_plan::check_path_capacity(&doc)?;
    let out = verified(&mut doc)?;
    simple_plan::encode(&out)?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    const PATH: &str = "1 0 1 0 1 3 10 20 30 40 50 60";
    #[test]
    fn pressure_and_fixed_marks_can_be_edited() {
        let base = crate::sample().unwrap();
        let data = batch(
            &base,
            format!("{PATH}\nPEN 30\n{PATH}\nPENWIDTHS 1.5 3 2").as_bytes(),
        )
        .unwrap();
        let doc = read(&data).unwrap();
        let first = doc
            .model_space_entities()
            .nth(12)
            .unwrap()
            .common()
            .handle
            .value();
        let erase = format!("1 {first} 1 0 1 3 10 20 30 40 50 60\nERASE_PEN");
        assert!(batch(&data, erase.replace("50 60", "50 61").as_bytes()).is_err());
        let one = batch(&data, erase.as_bytes()).unwrap();
        assert_eq!(read(&one).unwrap().entity_count(), 13);
        assert!(batch(&one, erase.as_bytes()).is_err());
        crate::draft_line(&one, [1., 1., 2., 2.], 7).unwrap();
    }
    #[test]
    fn malformed_batch_never_emits_partial_output() {
        let base = crate::blank().unwrap();
        for suffix in [
            "PEN 31",
            "PENWIDTHS 2 0 3",
            "PENWIDTHS 1 2",
            "ERASE_PEN",
            "PEN 15\n",
        ] {
            assert!(batch(
                &base,
                format!("{PATH}\nPEN 30\n{PATH}\n{suffix}").as_bytes()
            )
            .is_err());
        }
    }
}
