//! Marked model-space MTEXT and its optional adjacent four-corner frame.
//! The writer additionally checks source bytes, table membership and incoming links.
use crate::{box_note, foreign::large::text, large_drawing::Drawing, large_pen::{cached_layer, Layers}};
use acadrust::{
    entities::{AttachmentPoint, LwPolyline, MText},
    io::dwg::dwg_stream_readers::object_reader::{
        common::{OBJ_INSERT, OBJ_LWPOLYLINE, OBJ_MTEXT, OBJ_STYLE},
        entities, tables, DwgObjectReader, EntityCommonData,
    },
    types::{Color, Handle, LineWeight, Vector2, Vector3},
    EntityType,
};
use serde_json::json;

const LIMIT: usize = 16 << 20;
const INVALID: &str = "Invalid large drawing note";

fn members(d: &Drawing) -> Result<&[u64], String> {
    d.blocks.get(&d.model)
        .filter(|block| !block.external)
        .map(|block| block.members.as_slice())
        .ok_or_else(|| "Invalid model".into())
}

fn offset(d: &Drawing, id: u64) -> Result<usize, String> {
    d.scene_offset(id)
        .and_then(|at| usize::try_from(at).ok())
        .ok_or_else(|| "Missing drawing record".into())
}

pub(crate) fn standard(d: &Drawing, id: u64) -> Result<bool, String> {
    if id == 0 || d.style_control == 0 {
        return Ok(false);
    }
    let o = &d.objects;
    let (code, mut r) = o.read_record_at(offset(d, id)?).map_err(|e| e.to_string())?;
    if code != OBJ_STYLE {
        return Ok(false);
    }
    let m = o.read_common_non_entity_data(&mut r, code);
    let style = tables::read_text_style(&mut r, o.version());
    r.check_error().map_err(|e| e.to_string())?;
    Ok(m.common.handle == id && m.owner_handle == d.style_control
        && style.name.eq_ignore_ascii_case("Standard")
        && !style.is_shape_file && !style.is_vertical && !style.xref_dependent)
}

fn note_color(o: &DwgObjectReader, m: &EntityCommonData, id: u64, tagged_height: bool) -> Option<u8> {
    let Color::Index(color) = m.color else { return None };
    if m.common.handle != id || m.color_book_handle.is_some() || m.entity_mode != 2
        || m.invisible || m.has_graphic || m.has_ds_data
        || (!tagged_height && !m.common.eed_raw.is_empty()) || !m.reactors.is_empty() || m.xdictionary_handle.is_some()
        || m.linetype_flags != 0 || m.linetype_scale != 1.
        || m.material_flags != 0 || m.plotstyle_flags != 0 || m.shadow_flags != 0
        || m.full_visual_style_handle.is_some() || m.face_visual_style_handle.is_some()
        || m.edge_visual_style_handle.is_some() || m.color_word != crate::large_pen::indexed_color_word(o, color)
        || !crate::line_change::palette(i32::from(color))
        || m.line_weight != LineWeight::W0_25.to_dwg_index()
    {
        return None;
    }
    Some(color)
}

fn frame(d: &Drawing, id: u64, layer: u64, color: u8, t: &mut MText) -> Result<Option<LwPolyline>, String> {
    let o = &d.objects;
    let (code, mut r) = o.read_record_at(offset(d, id)?).map_err(|e| e.to_string())?;
    if code != OBJ_LWPOLYLINE {
        return Ok(None);
    }
    let m = o.read_common_entity_data(&mut r, code);
    r.check_error().map_err(|e| e.to_string())?;
    // Only the closed flag is permitted. Check the count before allocation.
    let mut header = r.clone();
    if m.layer_handle != layer || note_color(o, &m, id, false) != Some(color)
        || header.read_bit_short() != 0x200 || header.read_bit_long() != 4
    {
        return Ok(None);
    }
    header.check_error().map_err(|e| e.to_string())?;
    let p = entities::read_lwpolyline(&mut r, o.version());
    r.check_error().map_err(|e| e.to_string())?;
    let [a, b, c, e] = p.vertices.as_slice() else { return Ok(None) };
    if o.dxf_version() < acadrust::types::DxfVersion::AC1021 {
        t.rectangle_height = Some((a.y - c.y).abs() * 0.8);
    }
    if a.x == c.x || a.y == c.y || b.x != c.x || b.y != a.y || e.x != a.x || e.y != c.y
        || t.insertion_point != Vector3::new((a.x + c.x) * 0.5, (a.y + c.y) * 0.5, 0.)
        || t.rectangle_width != (a.x - c.x).abs() * 0.8
        || t.rectangle_height != Some((a.y - c.y).abs() * 0.8)
    {
        return Ok(None);
    }
    let mut border = LwPolyline::from_points(
        p.vertices.iter().map(|v| Vector2::new(v.x, v.y)).collect()
    );
    border.close();
    Ok(Some(border))
}

struct Note {
    items: Vec<EntityType>,
    rect: [f64; 4],
}

fn read_member(d: &Drawing, layers: &mut Layers, ids: &[u64], index: usize) -> Result<Option<Note>, String> {
    let Some(&id) = ids.get(index) else { return Ok(None) };
    let o = &d.objects;
    let at = offset(d, id)?;
    if id == 0 || id >= i64::MAX as u64
        || o.type_code_at(at).map_err(|e| e.to_string())? != OBJ_MTEXT
    {
        return Ok(None);
    }
    let (code, mut r) = o.read_record_at(at).map_err(|e| e.to_string())?;
    let m = o.read_common_entity_data(&mut r, code);
    r.check_error().map_err(|e| e.to_string())?;
    let legacy = o.dxf_version() < acadrust::types::DxfVersion::AC1021;
    let tagged = legacy && !m.common.eed_raw.is_empty();
    let Some(color) = note_color(o, &m, id, tagged) else { return Ok(None) };
    let Some(layer) = cached_layer(layers, d, m.layer_handle)? else { return Ok(None) };
    let mut raw = entities::read_mtext(&mut r, o.version(), o.dxf_version());
    r.check_error().map_err(|e| e.to_string())?;
    let standalone = raw.value.strip_prefix(box_note::STANDALONE);
    let value = standalone.unwrap_or(&raw.value);
    if value.len() >= 8192 || value.bytes().any(|c| c < 32 && c != b'\t') {
        return Ok(None);
    }
    let Ok((columns, rows)) = box_note::note_layout(value) else { return Ok(None) };
    let (cols, rows) = (columns as f64, rows as f64);
    let w = raw.rectangle_width;
    let center = raw.insertion_point;
    let single = standalone.is_some();
    if !(w > 0.) || center.z != 0. || !standard(d, raw.style_handle)? || tagged != (legacy && single) {
        return Ok(None);
    }
    // Preserve the stored center and dimensions. Recovering them from the
    // visible corners can change the last bit of an unframed record.
    let mut t = MText::with_value(raw.value.clone(), center);
    t.dwg_x_direction = Some(Vector3::UNIT_X);
    t.attachment_point = AttachmentPoint::MiddleCenter;
    t.rectangle_width = w;
    t.rectangle_height = Some(raw.rectangle_height);
    let border = if single {
        if legacy {
            let [(app, bytes)] = m.common.eed_raw.as_slice() else { return Ok(None) };
            if Some(*app) != d.acad_app { return Ok(None); }
            let Some(height) = bytes.strip_prefix(box_note::HEIGHT_TAG)
                .and_then(|v| v.try_into().ok()).map(f64::from_le_bytes) else { return Ok(None) };
            t.rectangle_height = Some(height);
            t.common.extended_data.raw_dwg_eed = m.common.eed_raw.clone();
        }
        None
    } else {
        if ids.get(index + 1) != Some(&(id + 1)) { return Ok(None); }
        let Some(p) = frame(d, id + 1, m.layer_handle, color, &mut t)? else { return Ok(None) };
        Some(p)
    };
    let h = t.rectangle_height.ok_or(INVALID)?;
    if !h.is_finite() || h <= 0. { return Ok(None); }
    // R2000 and R2004 omit the MTEXT rectangle height. The validated frame or tag supplies it.
    if legacy { raw.rectangle_height = h; }
    t.height = (w / (cols * 1.2)).min(h / (rows * 1.8));
    t.extents_width = cols * t.height * 1.2;
    t.extents_height = rows * t.height * 1.8;
    let style = raw.style_handle;
    if t.height <= 0. || text::verify(raw, &t, style).is_err() {
        return Ok(None);
    }
    let mut items = Vec::with_capacity(if single { 1 } else { 2 });
    let bounds = if let Some(p) = &border {
        let a = p.vertices[0].location;
        let c = p.vertices[2].location;
        [a.x.min(c.x), a.y.min(c.y), a.x.max(c.x), a.y.max(c.y)]
    } else {
        let (dx, dy) = (w / 0.8 * 0.5, h / 0.8 * 0.5);
        [center.x - dx, center.y - dy, center.x + dx, center.y + dy]
    };
    let [x, y, u, v] = bounds;
    if !bounds.iter().all(|n| (-1e8..=1e8).contains(n)) || x >= u || y >= v {
        return Ok(None);
    }
    let rect = if single { box_note::standalone_rect(&t, h) } else { [x, y, u - x, v - y] };
    items.push(EntityType::MText(Box::new(t)));
    if let Some(p) = border {
        items.push(EntityType::LwPolyline(p));
    }
    for (handle, item) in (id..).zip(&mut items) {
        let common = item.common_mut();
        common.handle = Handle::new(handle);
        common.layer = layer.to_owned();
        common.layer_handle = Some(Handle::new(m.layer_handle));
        common.color = Color::Index(color);
        common.line_weight = LineWeight::W0_25;
    }
    Ok(Some(Note { items, rect }))
}

pub fn at(d: &Drawing, index: usize) -> Result<Option<Vec<EntityType>>, String> {
    Ok(read_member(d, &mut Layers::new(), members(d)?, index)?.map(|note| note.items))
}

pub fn candidate(d: &Drawing, id: u64) -> Result<Option<Vec<EntityType>>, String> {
    let Some(index) = members(d)?.iter().position(|&h| h == id) else { return Ok(None) };
    at(d, index)
}

pub fn catalog(d: &Drawing) -> Result<Vec<u8>, String> {
    let mut layers = Layers::new();
    let ids = members(d)?;
    let mut out = vec![b'['];
    for (index, &id) in ids.iter().enumerate() {
        let at = offset(d, id)?;
        let tag = d.objects.type_code_at(at).map_err(|e| e.to_string())?;
        let row = if matches!(tag, OBJ_INSERT) {
            let Some((row,_,_)) = crate::large_cloud::candidate(d,id)? else { continue };
            row
        } else if !matches!(tag, OBJ_MTEXT) {
            continue;
        } else {
            let Some(note) = read_member(d, &mut layers, ids, index)? else { continue };
            let EntityType::MText(t) = &note.items[0] else { return Err(INVALID.into()) };
            let Color::Index(color) = t.common.color else { return Err(INVALID.into()) };
            let value = t.value.strip_prefix(box_note::STANDALONE).unwrap_or(&t.value);
            json!({
                "createdAt": 0, "mtext": true, "standalone": note.items.len() == 1,
                "handle": format!("{id:X}"), "layerHandle": t.common.layer_handle.ok_or("Missing note layer")?.value().to_string(), "rect": note.rect,
                "color": color, "note": value
            })
        };
        if out.len() > 1 {
            out.push(b',');
        }
        serde_json::to_writer(&mut out, &row).map_err(|e| e.to_string())?;
        if out.len() >= LIMIT {
            return Err("Note catalog limit exceeded".into());
        }
    }
    out.push(b']');
    Ok(out)
}
