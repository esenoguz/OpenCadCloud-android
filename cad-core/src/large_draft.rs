//! Independent model-space drafts. The writer separately checks ownership,
//! original record bytes and incoming references before mutation.
use crate::large_drawing::Drawing;
use acadrust::{
    entities::{Line, LwPolyline},
    io::dwg::dwg_stream_readers::object_reader::{
        common::{
            OBJ_DIMENSION_ALIGNED, OBJ_DIMENSION_LINEAR, OBJ_LINE, OBJ_LTYPE, OBJ_LWPOLYLINE, OBJ_MTEXT,
        },
        entities, DwgObjectReader,
    },
    types::{Color, Handle, LineWeight, Vector2, Vector3},
    EntityType,
};
use serde_json::json;
use crate::large_pen::{cached_draft_layer, Layers};

const LIMIT: usize = 16 << 20;
const INVALID: &str = "Invalid large drawing draft";

fn members(d: &Drawing) -> Result<&[u64], String> {
    d.blocks
        .get(&d.model)
        .filter(|block| !block.external)
        .map(|block| block.members.as_slice())
        .ok_or_else(|| "Invalid model".into())
}

fn offset(o: &DwgObjectReader, id: u64) -> Result<usize, String> {
    o.offset_for(id)
        .and_then(|at| usize::try_from(at).ok())
        .ok_or_else(|| "Missing drawing record".into())
}

fn valid_points(points: &[Vector2], closed: bool) -> bool {
    let edge = |a: Vector2, b: Vector2| (a.x - b.x).hypot(a.y - b.y) >= 1e-8;
    (2..=256).contains(&points.len())
        && points.iter().all(|p| p.x.abs() <= 1e8 && p.y.abs() <= 1e8)
        && points.windows(2).all(|pair| edge(pair[0], pair[1]))
        && (!closed || (points.len() >= 3 && edge(points[0], points[points.len() - 1])))
}

fn read_member(
    d: &Drawing,
    layers: &mut Layers,
    ids: &[u64],
    index: usize,
    include_off: bool,
) -> Result<Option<EntityType>, String> {
    let id = ids[index];
    let o = &d.objects;
    let at = offset(o, id)?;
    let tag = o.type_code_at(at).map_err(|e| e.to_string())?;
    if !matches!(tag, OBJ_LINE | OBJ_LWPOLYLINE) {
        return Ok(None);
    }
    let (code, mut r) = o.read_record_at(at).map_err(|e| e.to_string())?;
    let m = o.read_common_entity_data(&mut r, code);
    r.check_error().map_err(|e| e.to_string())?;
    if id == 0 || id > i64::MAX as u64 || code != tag || m.common.handle != id {
        return Err(INVALID.into());
    }
    let expected_word = match m.color {
        Color::Index(i) if crate::line_change::palette(i32::from(i)) =>
            crate::large_pen::indexed_color_word(o, i),
        Color::ByLayer if o.dxf_version() == acadrust::types::DxfVersion::AC1015 => 0,
        Color::ByLayer => 256,
        _ => return Ok(None),
    };
    let weight = LineWeight::from_dwg_index(m.line_weight);
    if m.entity_mode != 2
        || m.invisible
        || m.has_graphic
        || m.has_ds_data
        || !m.common.eed_raw.is_empty()
        || !m.reactors.is_empty()
        || m.xdictionary_handle.is_some()
        || !m.linetype_scale.is_finite()
        || m.linetype_scale <= 0.
        || m.material_flags != 0
        || m.plotstyle_flags != 0
        || m.shadow_flags != 0
        || m.full_visual_style_handle.is_some()
        || m.face_visual_style_handle.is_some()
        || m.edge_visual_style_handle.is_some()
        || m.color_word != expected_word
        || m.color_book_handle.is_some()
        || weight.to_dwg_index() != m.line_weight
    {
        return Ok(None);
    }

    let mut entity = if tag == OBJ_LINE {
        let line = entities::read_line(&mut r, o.version());
        r.check_error().map_err(|e| e.to_string())?;
        let (a, b) = (line.start, line.end);
        if line.thickness != 0.
            || line.normal != Vector3::UNIT_Z
            || a.z != 0.
            || b.z != 0.
            || !valid_points(&[Vector2::new(a.x, a.y), Vector2::new(b.x, b.y)], false)
        {
            return Ok(None);
        }
        EntityType::Line(Line::from_coords(a.x, a.y, a.z, b.x, b.y, b.z))
    } else {
        // Closure and continuous pattern generation carry no extra payload.
        // Reject width, elevation, bulge and vertex metadata before allocation.
        let mut header = r.clone();
        let flags = header.read_bit_short();
        if flags & !0x300 != 0 {
            return Ok(None);
        }
        let closed = flags & 0x200 != 0;
        let count = header.read_bit_long();
        header.check_error().map_err(|e| e.to_string())?;
        if !(2..=256).contains(&count) {
            return Ok(None);
        }
        let path = entities::read_lwpolyline(&mut r, o.version());
        r.check_error().map_err(|e| e.to_string())?;
        if path.vertices.len() != count as usize {
            return Err(INVALID.into());
        }
        let points: Vec<_> = path
            .vertices
            .iter()
            .map(|v| Vector2::new(v.x, v.y))
            .collect();
        if !valid_points(&points, closed) {
            return Ok(None);
        }
        // A framed note is written immediately before its four-corner
        // border. A separate path after standalone MTEXT stays selectable.
        if closed && count == 4 && index > 0 {
            let previous = offset(o, ids[index - 1])?;
            if o.type_code_at(previous).map_err(|e| e.to_string())? == OBJ_MTEXT {
                let (code, mut r) = o.read_record_at(previous).map_err(|e| e.to_string())?;
                let meta = o.read_common_entity_data(&mut r, code);
                let text = entities::read_mtext(&mut r, o.version(), o.dxf_version());
                r.check_error().map_err(|e| e.to_string())?;
                if meta.common.handle != ids[index - 1] {
                    return Err(INVALID.into());
                }
                if meta.layer_handle == m.layer_handle
                    && !text.value.starts_with(crate::box_note::STANDALONE)
                {
                    let center = text.insertion_point;
                    let outside = points.iter().all(|v| v.x < center.x)
                        || points.iter().all(|v| v.x > center.x)
                        || points.iter().all(|v| v.y < center.y)
                        || points.iter().all(|v| v.y > center.y);
                    if !outside {
                        return Ok(None);
                    }
                }
            }
        }
        let mut p = LwPolyline::from_points(points);
        p.is_closed = closed;
        p.plinegen = flags & 0x100 != 0;
        EntityType::LwPolyline(p)
    };
    let common = entity.common_mut();
    common.handle = Handle::new(id);
    // The display catalog is filtered against live visibility by the viewer.
    // A write must additionally match the layer of this specific source entity.
    let Some(layer) = cached_draft_layer(layers, d, m.layer_handle, include_off)? else { return Ok(None) };
    common.layer = layer.to_owned();
    common.layer_handle = Some(Handle::new(m.layer_handle));
    common.color = m.color;
    common.line_weight = weight;
    common.linetype_scale = m.linetype_scale;
    match m.linetype_flags {
        0 => {}
        1 => common.linetype = "ByBlock".into(),
        2 => common.linetype = "Continuous".into(),
        3 => {
            // Keep the source reference. Resolving the name against the donor
            // table could silently bind the edit to a different pattern.
            let Some(at) = o.offset_for(m.linetype_handle).and_then(|v| usize::try_from(v).ok())
            else { return Ok(None) };
            if m.linetype_handle == 0 || o.type_code_at(at).ok() != Some(OBJ_LTYPE) {
                return Ok(None);
            }
            common.linetype.clear();
            common.linetype_handle = Some(Handle::new(m.linetype_handle));
        }
        _ => return Ok(None),
    }
    Ok(Some(entity))
}

pub fn candidate(d: &Drawing, id: u64) -> Result<Option<EntityType>, String> {
    visible_candidate(d, id, 0)
}

pub(crate) fn visible_candidate(d: &Drawing, id: u64, visible_layer: u64) -> Result<Option<EntityType>, String> {
    let ids = members(d)?;
    let Some(index) = ids.iter().position(|&h| h == id) else {
        return Ok(None);
    };
    let item = read_member(d, &mut Layers::new(), ids, index, visible_layer != 0)?;
    Ok(item.filter(|e| visible_layer == 0 || e.common().layer_handle == Some(Handle::new(visible_layer))))
}

pub fn catalog(d: &Drawing) -> Result<Vec<u8>, String> {
    encode_catalog(d, false, false)
}

// Avoid a JSON tree for each selectable object in dense drawings. Dimensions
// retain their original schema inline so hit ordering stays identical.
pub fn display_catalog(d: &Drawing) -> Result<Vec<u8>, String> {
    encode_catalog(d, members(d)?.len() > 8192, true)
}

fn encode_catalog(d: &Drawing, packed: bool, include_off: bool) -> Result<Vec<u8>, String> {
    let mut layers = Layers::new();
    let ids = members(d)?;
    let mut count = 0u32;
    let mut out = if packed { b"ODC1\0\0\0\0".to_vec() } else { vec![b'['] };
    for (index, &id) in ids.iter().enumerate().rev() {
        let at = offset(&d.objects, id)?;
        let tag = d.objects.type_code_at(at).map_err(|e| e.to_string())?;
        let row = if matches!(tag, OBJ_DIMENSION_LINEAR | OBJ_DIMENSION_ALIGNED) {
            let Some((row, _, _)) = crate::large_dimension::candidate(d, id)? else {
                continue;
            };
            row
        } else if !matches!(tag, OBJ_LINE | OBJ_LWPOLYLINE) {
            continue;
        } else {
            let Some(item) = read_member(d, &mut layers, ids, index, include_off)? else {
                continue;
            };
            let color = item.common().color.index().ok_or(INVALID)?;
            let layer_id = item
                .common()
                .layer_handle
                .ok_or(INVALID)?
                .value();
            let (kind, closed, points) = match item {
                EntityType::Line(l) => (0, false, vec![[l.start.x, l.start.y], [l.end.x, l.end.y]]),
                EntityType::LwPolyline(p) => {
                    let points = p
                        .vertices
                        .iter()
                        .map(|v| [v.location.x, v.location.y])
                        .collect();
                    (1, p.is_closed, points)
                }
                _ => return Err(INVALID.into()),
            };
            let rgb = if color == 256 {
                layers.get(&layer_id).and_then(Option::as_ref).and_then(|layer| layer.color.rgb())
                    .map(|(r,g,b)| u32::from_be_bytes([0,r,g,b]))
            } else { None };
            if packed {
                if out.len() + 26 + points.len() * 16 > LIMIT {
                    return Err("Draft catalog limit exceeded".into());
                }
                out.push(kind as u8);
                out.push(u8::from(closed));
                out.extend_from_slice(&color.to_le_bytes());
                out.extend_from_slice(&id.to_le_bytes());
                out.extend_from_slice(&layer_id.to_le_bytes());
                out.extend_from_slice(&rgb.unwrap_or(u32::MAX).to_le_bytes());
                out.extend_from_slice(&(points.len() as u16).to_le_bytes());
                for [x,y] in points {
                    out.extend_from_slice(&x.to_le_bytes());
                    out.extend_from_slice(&y.to_le_bytes());
                }
                count += 1;
                continue;
            }
            let mut row = json!({
                "handle": format!("{id:X}"), "layerHandle": layer_id.to_string(), "kind": kind,
                "closed": i32::from(closed), "height": 0., "color": color, "points": points
            });
            if let Some(rgb) = rgb { row["layerRgb"] = json!(rgb); }
            row
        };
        if packed {
            out.push(2);
            let len = out.len();
            out.extend_from_slice(&[0;4]);
            serde_json::to_writer(&mut out, &row).map_err(|e| e.to_string())?;
            let bytes = (out.len() - len - 4) as u32;
            out[len..len+4].copy_from_slice(&bytes.to_le_bytes());
            count += 1;
        } else {
            if out.len() > 1 { out.push(b','); }
            serde_json::to_writer(&mut out, &row).map_err(|e| e.to_string())?;
        }
        if out.len() >= LIMIT {
            return Err("Draft catalog limit exceeded".into());
        }
    }
    if packed { out[4..8].copy_from_slice(&count.to_le_bytes()); }
    else { out.push(b']'); }
    Ok(out)
}
