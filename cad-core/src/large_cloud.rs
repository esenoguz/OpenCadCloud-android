//! Recover a single native cloud from the six records emitted by large_groups.
//! Callers enumerate model members and check incoming references before a save.
use crate::{box_note, cloud_note, foreign::large::text, large_drawing::Drawing, large_note,
    large_pen::{scene_layer_editable, indexed_color_word}, Result};
use acadrust::{
    io::dwg::dwg_stream_readers::{
        merged_reader::DwgMergedReader,
        object_reader::{
            common::{OBJ_BLOCK, OBJ_BLOCK_CONTROL, OBJ_BLOCK_HEADER, OBJ_ENDBLK, OBJ_INSERT,
                OBJ_LWPOLYLINE, OBJ_MTEXT},
            entities, tables, EntityCommonData,
        },
    },
    types::{Color, LineWeight, Vector3},
};
use serde_json::{json, Value};

fn read(d: &Drawing, id: u64) -> Result<(i16, DwgMergedReader)> {
    let at = d.scene_offset(id).ok_or("Missing cloud record")?;
    d.objects.read_record_at(at as usize).map_err(|e| e.to_string())
}

fn entity(d: &Drawing, id: u64, kind: i16, owner: Option<u64>)
    -> Result<Option<(EntityCommonData, DwgMergedReader)>> {
    let (tag, mut r) = read(d, id)?;
    if tag != kind { return Ok(None); }
    let m = d.objects.read_common_entity_data(&mut r, tag);
    r.check_error().map_err(|e| e.to_string())?;
    if m.common.handle != id || m.layer_handle == 0
        || m.entity_mode != if owner.is_some() { 0 } else { 2 }
        || m.owner_handle != owner.unwrap_or(0)
        || m.invisible || m.has_graphic || m.has_ds_data || !m.common.eed_raw.is_empty()
        || !m.reactors.is_empty() || m.xdictionary_handle.is_some()
        || m.linetype_flags != 0 || m.linetype_scale != 1. || m.material_flags != 0
        || m.plotstyle_flags != 0 || m.shadow_flags != 0 || m.color_book_handle.is_some()
        || m.full_visual_style_handle.is_some() || m.face_visual_style_handle.is_some()
        || m.edge_visual_style_handle.is_some()
        || (!matches!(kind, OBJ_BLOCK | OBJ_ENDBLK)
            && m.line_weight != LineWeight::W1_00.to_dwg_index())
    { return Ok(None); }
    Ok(Some((m, r)))
}

fn creation_time(d: &Drawing, block: u64, layer: u64) -> Result<Option<u64>> {
    let (tag, mut r) = read(d, block)?;
    if tag != OBJ_BLOCK_HEADER { return Ok(None); }
    let meta = d.objects.read_common_non_entity_data(&mut r, tag);
    let b = tables::read_block_header(&mut r, d.objects.version());
    r.check_error().map_err(|e| e.to_string())?;
    let Some(epoch) = b.name.strip_prefix(&format!("CGMARKUP_{block:X}_T"))
        .and_then(|s| s.parse::<u64>().ok()) else { return Ok(None); };
    if !(1..253_402_300_800).contains(&epoch) || b.name != format!("CGMARKUP_{block:X}_T{epoch}")
        || meta.common.handle != block || meta.owner_handle == 0 || meta.has_ds_data
        || !meta.common.eed_raw.is_empty() || !meta.reactors.is_empty() || meta.xdictionary_handle.is_some()
        || b.anonymous || b.has_attributes || b.is_xref || b.is_xref_overlay
        || !b.xref_path.is_empty() || b.base_point != Vector3::ZERO || b.layout_handle.unwrap_or(0) != 0
        || b.block_entity_handle != block + 1 || b.endblk_handle != block + 4
        || b.insert_handles != [block+5]
    { return Ok(None); }
    let (tag, mut control) = read(d, meta.owner_handle)?;
    if tag != OBJ_BLOCK_CONTROL || d.objects.read_common_non_entity_data(&mut control, tag).common.handle != meta.owner_handle {
        return Ok(None);
    }
    let table = tables::read_block_control(&mut control);
    control.check_error().map_err(|e| e.to_string())?;
    if table.model_space_handle != d.model || table.entry_handles.iter().filter(|&&h| h == block).count() != 1 {
        return Ok(None);
    }
    let Some((start, mut marker)) = entity(d, block+1, OBJ_BLOCK, Some(block))? else { return Ok(None); };
    let name = marker.read_variable_text();
    marker.check_error().map_err(|e| e.to_string())?;
    if name != b.name || start.layer_handle != layer || !entity(d, block+4, OBJ_ENDBLK, Some(block))?.is_some_and(|(m,_)|m.layer_handle==layer) {
        return Ok(None);
    }
    Ok(Some(epoch))
}

// Corner subtraction can lose bits of the original width. Invert the MTEXT scale
// and retain only candidates that reproduce both stored measurements.
fn spans(start: f64, end: f64, inner: f64) -> Vec<f64> {
    if !(end > start && inner > 0. && inner <= 1e8) { return vec![]; }
    let span = inner / 0.8;
    let mut out = Vec::new();
    for v in [end - start, span, span.next_down(), span.next_up()] {
        if start + v == end && v * 0.8 == inner && !out.contains(&v) {
            out.push(v);
        }
    }
    out
}

// Before AC1021 MTEXT has no rectangle height. At large world coordinates the
// corner difference can lose precision. Find a span that reproduces every
// stored ordinate and the label height, all monotone in the original span.
fn legacy_span(p: &entities::LwPolylineData, t: &entities::MTextData) -> Option<f64> {
    let (_, columns, rows) = box_note::decode_note(&t.value).ok()?;
    let y = p.vertices[0].y;
    let width_limit = t.rectangle_width / (columns as f64 * 1.2);
    let below = |h: f64| {
        (1..=8).any(|i| y + (i as f64 / 8.) * h < p.vertices[8+i].y)
            || (h * 0.8 / (rows as f64 * 1.8)).min(width_limit) < t.height
    };
    let direct = p.vertices[16].y - y;
    if !direct.is_finite() || direct <= 0. { return None; }
    let (mut lo, mut hi) = (0u64, 1e8f64.to_bits());
    while lo < hi {
        let mid = lo + (hi - lo) / 2;
        if below(f64::from_bits(mid)) { lo = mid + 1; } else { hi = mid; }
    }
    Some(f64::from_bits(lo))
}

fn recover(epoch: u64, color: u8, p: &entities::LwPolylineData, t: &entities::MTextData)
    -> Option<([f64; 4], Vec<u8>)> {
    if t.value.len() >= 8192 || t.value.bytes().any(|c| c < 32 && c != b'\t') { return None; }
    let (plain, _, _) = box_note::decode_note(&t.value).ok()?;
    let a = &p.vertices[0];
    let widths = spans(a.x, p.vertices[8].x, t.rectangle_width);
    let heights = spans(a.y, p.vertices[16].y, t.rectangle_height);
    for w in widths {
        for &h in &heights {
            let mut packet = vec![0, 1, 0];
            packet.extend_from_slice(&epoch.to_le_bytes());
            let rect = [a.x, a.y, w, h];
            for v in rect { packet.extend_from_slice(&v.to_le_bytes()); }
            packet.push(color);
            packet.extend_from_slice(&(plain.len() as u16).to_le_bytes());
            packet.extend_from_slice(plain.as_bytes());
            let Ok((outline, label)) = cloud_note::record(&mut &packet[11..]) else { continue; };
            if p.vertices.iter().zip(&outline.vertices).all(|(v,e)|
                [v.x,v.y,v.bulge] == [e.location.x,e.location.y,e.bulge])
                && text::verify((*t).clone(), &label, t.style_handle).is_ok() {
                return Some((rect, packet));
            }
        }
    }
    None
}

pub(crate) fn candidate(d: &Drawing, model: u64) -> Result<Option<(Value, Vec<u8>, u64)>> {
    if !(6..i64::MAX as u64).contains(&model) { return Ok(None); }
    let Some((m, mut r)) = entity(d, model, OBJ_INSERT, None)? else { return Ok(None); };
    let o = &d.objects;
    let i = entities::read_insert(&mut r, o.version());
    r.check_error().map_err(|e| e.to_string())?;
    let block = model - 5;
    if i.block_handle != block || i.has_attribs || i.insert_point != Vector3::ZERO
        || i.normal != Vector3::UNIT_Z || [i.x_scale, i.y_scale, i.z_scale, i.rotation] != [1.,1.,1.,0.]
        || m.color != Color::ByLayer
        || !d.blocks.get(&block).is_some_and(|b| b.members == [block + 2, block + 3])
        || !scene_layer_editable(d, m.layer_handle)? {
        return Ok(None);
    }
    let Some(epoch) = creation_time(d, block, m.layer_handle)? else { return Ok(None); };
    let id = block + 2;
    let Some((outline, mut r)) = entity(d, id, OBJ_LWPOLYLINE, Some(block))? else { return Ok(None); };
    let Color::Index(color) = outline.color else { return Ok(None); };
    // Bound point and bulge counts before the reader allocates arrays.
    let mut header = r.clone();
    let color_word = indexed_color_word(o, color);
    if outline.layer_handle != m.layer_handle || outline.color_word != color_word || header.read_bit_short() != 0x210
        || header.read_bit_long() != 32 || header.read_bit_long() != 32 {
        return Ok(None);
    }
    header.check_error().map_err(|e| e.to_string())?;
    let p = entities::read_lwpolyline(&mut r, o.version());
    r.check_error().map_err(|e| e.to_string())?;
    if p.vertices.len() != 32 { return Ok(None); }
    let Some((label, mut r)) = entity(d, id+1, OBJ_MTEXT, Some(block))? else { return Ok(None); };
    if label.layer_handle != m.layer_handle || label.color != Color::Index(color) || label.color_word != color_word { return Ok(None); }
    let mut t = entities::read_mtext(&mut r, o.version(), o.dxf_version());
    if o.dxf_version() < acadrust::types::DxfVersion::AC1021 {
        let Some(height) = legacy_span(&p, &t) else { return Ok(None) };
        t.rectangle_height = height * 0.8;
    }
    r.check_error().map_err(|e| e.to_string())?;
    if !large_note::standard(d, t.style_handle)? { return Ok(None); }
    // Keep selection and the verified edit packet on exactly the same bounds.
    let Some((rect, packet)) = recover(epoch, color, &p, &t) else { return Ok(None); };
    let row = json!({"createdAt": epoch, "mtext": false, "handle": format!("{id:X}"),
        "layerHandle": m.layer_handle.to_string(), "rect": rect, "color": color, "note": t.value});
    Ok(Some((row, packet, m.layer_handle)))
}

