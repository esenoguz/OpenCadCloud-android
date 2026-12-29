//! Selection and record-level verification for marked model-space strokes.
//! The writer separately checks model membership and incoming references.
use crate::large_drawing::Drawing;
use acadrust::{
    entities::LwPolyline,
    io::dwg::dwg_stream_readers::object_reader::{
        common::{OBJ_LAYER, OBJ_LWPOLYLINE},
        entities, tables, DwgObjectReader,
    },
    types::{Color, Handle, LineWeight, Vector2},
};
use serde_json::json;

use crate::pen::MARKER;
const LIMIT: usize = 16 << 20;
const INVALID: &str = "Invalid large drawing stroke";

fn offset(d: &Drawing, id: u64) -> Result<usize, String> {
    d.scene_offset(id)
        .and_then(|at| usize::try_from(at).ok())
        .ok_or_else(|| "Missing drawing record".into())
}

pub(crate) struct LayerInfo {
    name: String,
    pub(crate) color: Color,
    off: bool,
}

pub(crate) type Layers = std::collections::HashMap<u64, Option<LayerInfo>>;

pub(crate) fn cached_layer<'a>(layers: &'a mut Layers, d: &Drawing, id: u64)
    -> Result<Option<&'a str>, String> {
    cached_draft_layer(layers, d, id, false)
}

pub(crate) fn cached_draft_layer<'a>(
    layers: &'a mut Layers, d: &Drawing, id: u64, include_off: bool,
) -> Result<Option<&'a str>, String> {
    use std::collections::hash_map::Entry;
    let info = match layers.entry(id) {
        Entry::Occupied(v) => v.into_mut(),
        Entry::Vacant(v) => v.insert(layer_info(d, id)?),
    };
    Ok(info.as_ref().filter(|l| include_off || !l.off).map(|l| l.name.as_str()))
}

pub(crate) fn editable_layer(d: &Drawing, id: u64) -> Result<Option<String>, String> {
    Ok(layer_info(d, id)?.filter(|l| !l.off).map(|l| l.name))
}

pub(crate) fn scene_layer_editable(d: &Drawing, id: u64) -> Result<bool, String> {
    Ok(editable_layer(d, id)?.is_some())
}

fn layer_info(d: &Drawing, id: u64) -> Result<Option<LayerInfo>, String> {
    let o = &d.objects;
    let at = offset(d, id)?;
    let (tag, mut r) = o.read_record_at(at).map_err(|e| e.to_string())?;
    if id == 0 || tag != OBJ_LAYER || o.read_common_non_entity_data(&mut r, tag).common.handle != id {
        return Err("Invalid pen layer".into());
    }
    let layer = tables::read_layer(&mut r, o.version(), o.dxf_version());
    r.check_error().map_err(|e| e.to_string())?;
    if layer.locked || layer.frozen || layer.xref_dependent || layer.xref_handle != 0
        || layer.name.is_empty() || layer.name.contains(['|', '\0'])
        || layer.name.encode_utf16().count() > 512
    {
        return Ok(None);
    }
    Ok(Some(LayerInfo { name: layer.name, color: layer.color, off: layer.off }))
}

// AC1015 stores a plain ACI. The reader supplies the decoded index in
// Color::Index and leaves the newer encoded color word at zero.
pub(crate) fn indexed_color_word(o: &DwgObjectReader, color: u8) -> u16 {
    if o.dxf_version() == acadrust::types::DxfVersion::AC1015 { 0 } else { u16::from(color) }
}

fn candidate(d: &Drawing, id: u64, app: u64) -> Result<Option<LwPolyline>, String> {
    let o = &d.objects;
    let at = offset(d, id)?;
    if o.type_code_at(at).map_err(|e| e.to_string())? != OBJ_LWPOLYLINE {
        return Ok(None);
    }
    let (tag, mut r) = o.read_record_at(at).map_err(|e| e.to_string())?;
    let m = o.read_common_entity_data(&mut r, tag);
    r.check_error().map_err(|e| e.to_string())?;
    if id == 0 || tag != OBJ_LWPOLYLINE || m.common.handle != id {
        return Err(INVALID.into());
    }
    if m.layer_handle == 0 || m.color_book_handle.is_some() || app == 0 || !matches!(m.common.eed_raw.as_slice(),
        [(h, data)] if *h == app && data.as_slice() == MARKER)
    {
        return Ok(None);
    }
    let Color::Index(color) = m.color else { return Ok(None) };
    if m.entity_mode != 2 || m.invisible || m.has_graphic || m.has_ds_data
        || !m.reactors.is_empty() || m.xdictionary_handle.is_some()
        || m.linetype_flags != 0 || m.linetype_scale != 1.
        || m.material_flags != 0 || m.plotstyle_flags != 0 || m.shadow_flags != 0
        || m.full_visual_style_handle.is_some() || m.face_visual_style_handle.is_some()
        || m.edge_visual_style_handle.is_some() || m.color_word != indexed_color_word(o, color)
        || !crate::line_change::palette(i32::from(color))
    {
        return Ok(None);
    }
    let weight = LineWeight::from_dwg_index(m.line_weight);
    let pressure = match weight.value() {
        0 => true,
        13 | 15 | 25 | 30 | 40 | 50 | 60 | 70 | 90 | 100 | 120 | 140 | 158 | 200 | 211 => false,
        _ => return Ok(None),
    };
    // Check the exact writer layout before allowing the decoder to allocate vertices.
    // Only the optional per-vertex width array is present on pressure strokes.
    let mut header = r.clone();
    let flag = header.read_bit_short();
    let count = header.read_bit_long();
    if flag != (if pressure { 0x20 } else { 0 }) || !(2..=256).contains(&count)
        || (pressure && header.read_bit_long() != count)
    {
        return Ok(None);
    }
    header.check_error().map_err(|e| e.to_string())?;
    let path = entities::read_lwpolyline(&mut r, o.version());
    r.check_error().map_err(|e| e.to_string())?;
    if path.vertices.len() != count as usize {
        return Err(INVALID.into());
    }

    let mut p = LwPolyline::new();
    p.common.handle = Handle::new(id);
    p.common.layer_handle = Some(Handle::new(m.layer_handle));
    p.common.color = m.color;
    p.common.line_weight = weight;
    p.common.extended_data.raw_dwg_eed = m.common.eed_raw;
    for (i, v) in path.vertices.iter().enumerate() {
        if !(v.x.abs() <= 1e8 && v.y.abs() <= 1e8) {
            return Ok(None);
        }
        p.add_point(Vector2::new(v.x, v.y));
        if pressure {
            let next = path.vertices.get(i + 1).unwrap_or(v);
            if !(v.start_width > 0. && v.start_width <= 1e8 && v.end_width == next.start_width) {
                return Ok(None);
            }
            p.vertices[i].start_width = v.start_width;
            p.vertices[i].end_width = v.end_width;
        }
    }
    Ok(p.vertices.iter().any(|v| v.location != p.vertices[0].location).then_some(p))
}

pub fn stroke(d: &Drawing, id: u64, app: u64) -> Result<LwPolyline, String> {
    let mut p = candidate(d, id, app)?.ok_or(INVALID)?;
    let layer = p.common.layer_handle.ok_or(INVALID)?.value();
    p.common.layer = editable_layer(d, layer)?.ok_or(INVALID)?;
    Ok(p)
}

pub fn catalog(d: &Drawing) -> Result<Vec<u8>, String> {
    let Some(app) = d.acad_app else { return Ok(b"[]".to_vec()) };
    let mut layers = Layers::new();
    let model = d.blocks.get(&d.model).filter(|b| !b.external).ok_or("Invalid model")?;
    let mut out = vec![b'['];
    for &id in model.members.iter().rev() {
        let Some(p) = candidate(d, id, app)? else { continue };
        let layer = p.common.layer_handle.ok_or(INVALID)?.value();
        if cached_layer(&mut layers, d, layer)?.is_none() { continue; }
        let Color::Index(color) = p.common.color else { return Err(INVALID.into()) };
        let weight = p.common.line_weight.value();
        let points: Vec<_> = p.vertices.iter().map(|v| [v.location.x, v.location.y]).collect();
        let mut row = json!({
            "handle": id, "layerHandle": layer.to_string(), "marked": 1,
            "color": color, "width": crate::pen::catalog_width(weight), "points": points
        });
        if weight == 0 {
            row["widths"] = json!(p.vertices.iter().map(|v| v.start_width).collect::<Vec<_>>());
        }
        if out.len() > 1 {
            out.push(b',');
        }
        serde_json::to_writer(&mut out, &row).map_err(|e| e.to_string())?;
        if out.len() >= LIMIT {
            return Err("Pen catalog limit exceeded".into());
        }
    }
    out.push(b']');
    Ok(out)
}
