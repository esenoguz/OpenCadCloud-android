//! Compact read-only scene. Geometry is emitted once per definition. INSERTs
//! reference those definitions without expanding their descendants in memory.
use crate::large_drawing::Drawing;
use acadrust::{
    io::dwg::dwg_stream_readers::object_reader::{common::*, entities, tables},
    types::{Color, LineWeight, Vector3},
};
use std::collections::HashSet;

#[path = "large_attributes.rs"]
mod attributes;
#[path = "large_multileader.rs"]
mod multileader;
#[path = "large_clip.rs"]
mod clip;
#[path = "large_order.rs"]
mod order;

const LIMIT: usize = 192 << 20;
const TOO_LARGE: &str = "Large scene packet exceeds budget";

fn color(c: Color) -> u32 {
    match c {
        Color::ByLayer | Color::None => 0x01000100,
        Color::ByBlock => 0x01000000,
        Color::Index(i) => 0x01000000 | u32::from(i),
        Color::Rgb { r, g, b } => u32::from_be_bytes([0, r, g, b]),
    }
}

fn scalars(out: &mut Vec<u8>, values: &[f64]) -> Result<(), String> {
    for value in values {
        if !value.is_finite() {
            return Err(NONFINITE.into());
        }
        out.extend_from_slice(&value.to_le_bytes());
    }
    Ok(())
}

fn point(out: &mut Vec<u8>, p: Vector3) -> Result<(), String> {
    scalars(out, &[p.x, p.y, p.z])
}

fn normal(out: &mut Vec<u8>, v: Vector3) -> Result<(), String> {
    if v.x == 0. && v.y == 0. && v.z == 0. {
        return Err(ZERO_NORMAL.into());
    }
    point(out, v)
}

fn offset(drawing: &Drawing, handle: u64) -> Result<usize, String> {
    drawing.scene_offset(handle).and_then(|n| usize::try_from(n).ok())
        .ok_or_else(|| format!("Missing large scene handle {handle:x}"))
}

const HEADER_BYTES: usize = 14;
const RECORD_ROOM: usize = HEADER_BYTES + 88 + 20 + 8; // MINSERT including the label span

const NONFINITE: &str = "Nonfinite large scene geometry";
const ZERO_NORMAL: &str = "Invalid zero normal";
const INVALID_GEOMETRY: u8 = 46;

// A bulge belongs to the segment starting at this vertex. Only discard an
// undefined value when there is no segment or its endpoints coincide exactly.
fn display_bulge(points: &[entities::LwPolylineVertex], i: usize, closed: bool, repairs: &mut u32) -> f64 {
    let p = &points[i];
    if p.bulge.is_finite() { return p.bulge; }
    let next = points.get(i + 1).or_else(|| closed.then(|| &points[0]));
    if next.is_some_and(|q| p.x != q.x || p.y != q.y) { return p.bulge; }
    *repairs += 1;
    0.0
}

// The directory and common header must already be verified. Each entity has
// its own bounded cursor. Never recover a budget, index or writer failure.
#[cold]
fn invalid_geometry(out: &mut Vec<u8>, start: usize, code: i16, handle: u64, reason: u8) -> u8 {
    out.truncate(start + HEADER_BYTES);
    out.extend_from_slice(&code.to_le_bytes());
    out.extend_from_slice(&handle.to_le_bytes());
    out.push(reason);
    INVALID_GEOMETRY
}

fn finish_geometry(
    result: Result<u8, String>, record_valid: bool, display: bool,
    out: &mut Vec<u8>, start: usize, code: i16, handle: u64,
) -> Result<u8, String> {
    match result {
        Ok(kind) if record_valid => Ok(kind),
        Err(e) if !display || !matches!(e.as_str(), NONFINITE | ZERO_NORMAL) => Err(e),
        problem if display => {
            let reason = match problem.err().as_deref() {
                Some(NONFINITE) => 1,
                Some(ZERO_NORMAL) => 2,
                _ => 3,
            };
            Ok(invalid_geometry(out, start, code, handle, reason))
        }
        _ => Err(format!("Invalid geometry {handle:x} type {code}")),
    }
}

fn entity_header(
    drawing: &Drawing, layers: &HashSet<u64>, last_layer: &mut Option<u64>,
    handle: u64, code: i16,
    record: &mut acadrust::io::dwg::dwg_stream_readers::merged_reader::DwgMergedReader,
    out: &mut Vec<u8>,
) -> Result<Option<(acadrust::io::dwg::dwg_stream_readers::object_reader::EntityCommonData, usize)>, String> {
    let meta = drawing.objects.read_common_entity_data(record, code);
    record.check_error().map_err(|e| format!("Bad entity {handle:x} type {code}: {e}"))?;
    if meta.common.handle != handle || (*last_layer != Some(meta.layer_handle) && !layers.contains(&meta.layer_handle)) {
        return Err(format!("Invalid entity or layer for {handle:x} type {code}"));
    }
    *last_layer = Some(meta.layer_handle);
    if meta.invisible { return Ok(None); }
    if out.len() > LIMIT - RECORD_ROOM { return Err(TOO_LARGE.into()); }
    let start = out.len();
    out.push(0);
    out.extend_from_slice(&meta.layer_handle.to_le_bytes());
    out.extend_from_slice(&color(meta.color).to_le_bytes());
    out.push(meta.line_weight.min(31));
    Ok(Some((meta, start)))
}

fn primitive_body(
    drawing: &Drawing, code: i16,
    record: &mut acadrust::io::dwg::dwg_stream_readers::merged_reader::DwgMergedReader,
    out: &mut Vec<u8>,
) -> Result<u8, String> {
    let version = drawing.objects.version();
    Ok(match code {
        OBJ_LINE => {
            let line = entities::read_line(record, version);
            if line.start.z == 0. && line.end.z == 0. {
                scalars(out, &[line.start.x, line.start.y, line.end.x, line.end.y])?;
                35
            } else {
                point(out, line.start)?;
                point(out, line.end)?;
                1
            }
        }
        OBJ_CIRCLE => {
            let circle = entities::read_circle(record);
            point(out, circle.center)?;
            scalars(out, &[circle.radius])?;
            normal(out, circle.normal)?;
            2
        }
        OBJ_ARC => {
            let arc = entities::read_arc(record);
            point(out, arc.center)?;
            scalars(out, &[arc.radius])?;
            normal(out, arc.normal)?;
            scalars(out, &[arc.start_angle, arc.end_angle])?;
            3
        }
        OBJ_POINT => {
            point(out, entities::read_point(record).location)?;
            4
        }
        _ => unreachable!(),
    })
}

#[path = "large_primitives.rs"]
mod primitives;

pub fn encode(drawing: &Drawing) -> Result<Vec<u8>, String> {
    encode_checked(drawing, &[])
}

// Older unsupported objects may be reported as skipped. New records must
// each have a usable scene representation before publishing a local copy.
pub(crate) fn encode_checked(drawing: &Drawing, required: &[u64]) -> Result<Vec<u8>, String> {
    encode_mode(drawing, required, false)
}

pub(crate) fn encode_scene(drawing: &Drawing) -> Result<Vec<u8>, String> {
    encode_mode(drawing, &[], true)
}

fn encode_mode(drawing: &Drawing, required: &[u64], display: bool) -> Result<Vec<u8>, String> {
    let reader = &drawing.objects;
    let version = reader.version();
    // Planar LINE records use 46 bytes. Allow for a mix of curves and
    // paths without allocating the full packet limit on small drawings.
    let mut out = Vec::with_capacity((drawing.records * 56).min(LIMIT));
    out.extend_from_slice(b"OCL5");
    out.extend_from_slice(&drawing.units.to_le_bytes());
    // Preserve the original view bit and packet offsets. Zero extra bits
    // retain the old display defaults for packets without header overrides.
    let view_flags = u8::from(drawing.camera.is_some())
        | (u8::from(!drawing.lineweight_display) << 1)
        | (u8::from(!drawing.fill_mode) << 2)
        | (u8::from(drawing.view_twist != 0.) << 3);
    out.push(view_flags);
    if let Some(camera) = drawing.camera {
        scalars(&mut out, &camera)?;
    }
    if drawing.view_twist != 0. { scalars(&mut out, &[drawing.view_twist])?; }
    out.extend_from_slice(&drawing.current_layer.to_le_bytes());
    out.extend_from_slice(&drawing.point_mode.to_le_bytes());
    scalars(&mut out, &[drawing.point_size])?;
    if drawing.layer_ids.is_empty() || drawing.layer_ids.len() > 65536 {
        return Err("Invalid large scene layer count".into());
    }
    out.extend_from_slice(&(drawing.layer_ids.len() as u32).to_le_bytes());
    let mut layers = HashSet::new();
    for &id in &drawing.layer_ids {
        let (code, mut record) = reader.read_record_at(offset(drawing, id)?).map_err(|e| e.to_string())?;
        if id == 0 || code != OBJ_LAYER || !layers.insert(id) ||
            reader.read_common_non_entity_data(&mut record, code).common.handle != id {
            return Err("Invalid large scene layer reference".into());
        }
        let layer = tables::read_layer(&mut record, version, reader.dxf_version());
        record.check_error().map_err(|e| e.to_string())?;
        let n = layer.name.encode_utf16().count();
        if n == 0 || n > 512 || layer.name.contains('\0') {
            return Err("Invalid large scene layer name".into());
        }
        out.extend_from_slice(&id.to_le_bytes());
        out.extend_from_slice(&color(layer.color).to_le_bytes());
        out.push(layer.off as u8 | ((layer.frozen as u8) << 1) | ((layer.locked as u8) << 2));
        out.push(LineWeight::from_value(layer.line_weight).to_dwg_index());
        out.extend_from_slice(&(n as u16).to_le_bytes());
        for unit in layer.name.encode_utf16() {
            out.extend_from_slice(&unit.to_le_bytes());
        }
    }

    if drawing.current_layer != 0 && !layers.contains(&drawing.current_layer) {
        return Err("Unknown large scene current layer".into());
    }
    primitives::with_pool(drawing, &layers, display && drawing.records >= 65536 && drawing.scene_data.is_some(), |pool| {
        encode_blocks(drawing, required, &layers, out, pool, display)
    })
}

fn encode_blocks(
    drawing: &Drawing, required: &[u64], layers: &HashSet<u64>,
    mut out: Vec<u8>, pool: &primitives::Pool, display: bool,
) -> Result<Vec<u8>, String> {
    let mut remaining = required.len();
    let mut repairs = 0u32;
    let mut proxy_layers = None;
    let mut preview_curves_left = 128;
    let reader = &drawing.objects;
    let version = reader.version();
    out.extend_from_slice(&drawing.model.to_le_bytes());
    let count_offset = out.len();
    out.extend_from_slice(&0u32.to_le_bytes());
    let mut blocks = vec![drawing.model];
    let mut scheduled = HashSet::from([drawing.model]);
    let mut ole_bytes_left = 64usize << 20;
    let mut leader_styles = std::collections::HashMap::new();
    let mut text_styles = std::collections::HashMap::new();
    let mut attribute_budget = 2_000_000u32;
    let mut index = 0;
    let mut last_layer = None;
    let mut prepared = primitives::Window::new(pool);
    while index < blocks.len() {
        if (index, 0) == prepared.next {
            prepared.advance(drawing, pool, &blocks)?;
        }
        let id = blocks[index];
        index += 1;
        let block = drawing.blocks.get(&id).ok_or("Missing large scene block")?;
        if block.external || id == 0 { return Err("Invalid large scene block".into()); }
        if out.len() > LIMIT - 36 { return Err(TOO_LARGE.into()); }
        out.extend_from_slice(&id.to_le_bytes());
        point(&mut out, block.origin)?;
        let members_offset = out.len();
        out.extend_from_slice(&0u32.to_le_bytes());
        let mut count = 0u32;
        let mut pending_frame = None;
        let order = order::indices(drawing, id, block);
        let mut members = 0..block.members.len();
        while let Some(i) = members.next() {
            let position = (index - 1, i);
            if position == prepared.next {
                prepared.advance(drawing, pool, &blocks)?;
            }
            if let Some((run, bytes)) = prepared.take(position) {
                if run.visible > 0 && out.len() + run.last_start > LIMIT - RECORD_ROOM {
                    return Err(TOO_LARGE.into());
                }
                out.extend_from_slice(bytes);
                count += run.visible;
                members.start = run.end;
                continue;
            }
            let member_index = order.as_ref().map_or(i, |list|list[i] as usize);
            let handle = block.members[member_index];
            let mut frame_of = pending_frame.take();
            let (code, mut record) = reader.read_record_at(offset(drawing, handle)?)
                .map_err(|e| e.to_string())?;
            let Some((meta, start)) = entity_header(drawing, layers, &mut last_layer, handle, code,
                &mut record, &mut out)? else { continue; };
            let mut schedule = |target| -> Result<(), String> {
                if scheduled.insert(target) {
                    blocks.push(target);
                    prepared.submit(drawing, pool, &blocks, false)?;
                }
                Ok(())
            };
            // A single solid may emit multiple records. Roll back the entire
            // contribution, including its extra record count, on local failure.
            let count_before = count;
            let repairs_before = repairs;
            let body = (|| -> Result<Option<u8>, String> {
                let kind = match code {
                    OBJ_LINE | OBJ_CIRCLE | OBJ_ARC | OBJ_POINT => primitive_body(drawing, code, &mut record, &mut out)?,
                    OBJ_ATTDEF => {
                        let attr = entities::read_attribute_definition(&mut record,version,reader.dxf_version());
                        record.check_error().map_err(|e| e.to_string())?;
                        let Some(kind) = attributes::definition(drawing,handle,attr,&mut out,&mut text_styles)? else {
                            // Variable definitions are templates, not additional visible strings.
                            out.truncate(start);
                            return Ok(None);
                        };
                        kind
                    }
                    tag if matches!(tag, OBJ_DIMENSION_ORDINATE | OBJ_DIMENSION_LINEAR | OBJ_DIMENSION_ALIGNED |
                        OBJ_DIMENSION_ANG_3PT | OBJ_DIMENSION_ANG_2LN | OBJ_DIMENSION_RADIUS | OBJ_DIMENSION_DIAMETER)
                        || Some(tag) == drawing.arc_dimension_class => {
                        // The anonymous picture contains the author's actual arrows,
                        // overrides and text. Its coordinates belong to this space.
                        let dim = entities::read_common_dimension_data(&mut record,version,reader.dxf_version());
                        let picture = dim.block_handle;
                        if picture == id || picture == drawing.model || !drawing.blocks.get(&picture)
                            .is_some_and(|block| !block.external && !block.members.is_empty()) {
                            0
                        } else {
                            schedule(picture)?;
                            out.extend_from_slice(&picture.to_le_bytes());
                            20
                        }
                    }
                    OBJ_TEXT | OBJ_MTEXT => {
                        let mut mask_padding = None;
                        let mut single_span = None;
                        let label = if code == OBJ_TEXT {
                            LargeLabel::single(entities::read_text(&mut record, version))
                        } else {
                            let mut t = entities::read_mtext(&mut record, version, reader.dxf_version());
                            // A background mask uses the canvas, not the stored fallback color.
                            if t.background_flags == 3 && t.background_transparency == 0 &&
                                (1.0..=5.0).contains(&t.background_scale) && !t.value.is_empty() {
                                mask_padding = Some((t.background_scale - 1.) * 0.5);
                                t.background_flags = 0;
                            }
                            // Only the first column has content. Keep its own wrapping width.
                            if t.column_count > 1 && t.column_heights.len() == t.column_count as usize &&
                                t.column_heights[0] > 0. && t.column_heights[1..].iter().all(|&h| h == 0.) &&
                                t.column_width > 0. && !t.column_flow_reversed && !t.value.contains("\\N") &&
                                matches!(t.attachment_point, 1 | 4 | 7) {
                                t.rectangle_width = t.column_width;
                                t.column_count = 1;
                            }
                            if t.attachment_point == 1 && !t.value.contains(['\\', '{', '}', '\n', '\r', '\t']) &&
                                t.extents_height > 0. && t.extents_height <= 1.6 * t.height &&
                                t.extents_width > 0. && t.extents_width <= t.rectangle_width &&
                                t.extents_width <= 1e12 && t.column_count == 0 {
                                single_span = Some(t.extents_width);
                            }
                            LargeLabel::multi_with_plane(t, display)
                        };
                        if let Some(mut label) = label {
                            let style = match text_styles.entry(label.style) {
                                std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
                                std::collections::hash_map::Entry::Vacant(entry) => {
                                    entry.insert(read_label_style(drawing, label.style)?)
                                }
                            };
                            let editable = if code == OBJ_MTEXT && id == drawing.model &&
                                label.value.starts_with(crate::box_note::PREFIX) {
                                crate::large_note::at(drawing,member_index).ok().flatten()
                            } else { None };
                            if code == OBJ_MTEXT {
                                // Plain, single-line titles store the actual advance separately
                                // from the paragraph width. Fit only X, preserving height/anchor.
                                if let Some(span) = single_span.filter(|_| style.as_ref().is_some_and(|s|
                                    s.width_factor != 1. && s.width_factor > 0. && s.width_factor.is_finite())) {
                                    label.horizontal = 5;
                                    label.span = span;
                                    label.wrap = 0.;
                                }
                            }
                            let pos = out.len();
                            if let Some(pad) = mask_padding {
                                if pos + 12 > LIMIT { return Err(TOO_LARGE.into()); }
                                out.extend_from_slice(&0u32.to_le_bytes());
                                scalars(&mut out, &[pad])?;
                            }
                            let mut kind = label.write_record(&mut out, handle, style.as_ref())?;
                            if mask_padding.is_some() {
                                if kind == 14 {
                                    let size = (out.len() - pos - 4) as u32;
                                    out[pos..pos+4].copy_from_slice(&size.to_le_bytes());
                                    kind = 44;
                                } else { out.truncate(pos); }
                            }
                            if let Some(note) = editable.filter(|_| kind == 14) {
                                if order.is_none() && note.len() == 2 { pending_frame = Some(handle); }
                                18
                            } else { kind }
                        } else {
                            0
                        }
                    }
                    tag if matches!(tag, OBJ_RAY | OBJ_XLINE | OBJ_PROXY_ENTITY)
                        || Some(tag) == drawing.aec_class || Some(tag) == drawing.image_class => {
                        let graphics = meta.graphic_data.and_then(|bytes| {
                            saved_graphics(bytes, &mut preview_curves_left, |slot| {
                                proxy_layers.get_or_insert_with(|| saved_layers(drawing))
                                    .get(slot).copied().flatten()
                            })
                        });
                        if Some(tag) == drawing.image_class {
                            // Diagnostic data only. Never open a path supplied by the drawing.
                            let mut image = record.clone();
                            let raster = entities::read_raster_image(&mut image, version);
                            let name = image.check_error().ok()
                                .and_then(|_| image_basename(drawing, raster.definition_handle))
                                .unwrap_or_default();
                            let bytes = graphics.as_deref().unwrap_or_default();
                            let size = 1 + name.len() + bytes.len();
                            if 4 + size > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
                            out.extend_from_slice(&(size as u32).to_le_bytes());
                            out.push(name.len() as u8);
                            out.extend_from_slice(name.as_bytes());
                            out.extend_from_slice(bytes);
                            45
                        } else if let Some(bytes) = graphics {
                            if 4 + bytes.len() > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
                            out.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
                            out.extend_from_slice(&bytes);
                            33
                        } else { 0 }
                    }
                    tag if tag == OBJ_WIPEOUT || Some(tag) == drawing.wipeout_class => {
                        let mut copy = record.clone();
                        let mask = entities::read_wipeout(&mut copy, version);
                        if copy.check_error().is_ok() && write_mask(&mut out, mask)? { 32 } else { 0 }
                    }
                    OBJ_REGION | OBJ_3DSOLID | OBJ_BODY if meta.has_ds_data => {
                        if let Some(body) = drawing.regions.body(handle).filter(|b| b.len() + 4 <= LIMIT - out.len()) {
                            out.extend_from_slice(&(body.len() as u32).to_le_bytes());
                            out.extend_from_slice(body);
                            31
                        } else { 0 }
                    }
                    OBJ_REGION | OBJ_3DSOLID | OBJ_BODY if !meta.has_ds_data
                        && record.remaining_bytes() <= 1 << 20 => {
                        // Decode on a separate cursor. An unsupported modeler payload
                        // must not prevent the remaining drawing from opening.
                        let mut body = record.clone();
                        let data = entities::read_acis_entity(
                            &mut body, version, reader.dxf_version(), false,
                        );
                        if body.check_error().is_err() { 0 }
                        else if !data.wires.is_empty() {
                            if data.wires.len() > 100_000 || data.wires.iter().any(|w|
                                !(2..=1_000_000).contains(&w.points.len())) { 0 }
                            else {
                                let header = start..out.len();
                                out[start] = 15;
                                for (i, w) in data.wires.iter().enumerate() {
                                    if header.len() + 5 + 24 * w.points.len() > LIMIT - out.len() {
                                        return Err(TOO_LARGE.into());
                                    }
                                    if i > 0 {
                                        out.extend_from_within(header.clone());
                                        count = count.checked_add(1).ok_or(TOO_LARGE)?;
                                    }
                                    out.push(0);
                                    out.extend_from_slice(&(w.points.len() as u32).to_le_bytes());
                                    for &p in &w.points {
                                        let q = if w.has_transform {
                                            w.translation + w.x_axis * (p.x * w.scale.x)
                                                + w.y_axis * (p.y * w.scale.y)
                                                + w.z_axis * (p.z * w.scale.z)
                                        } else { p };
                                        point(&mut out, q)?;
                                    }
                                }
                                15
                            }
                        } else if (31..=1 << 20).contains(&data.sab_data.len()) {
                            if 4 + data.sab_data.len() > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
                            out.extend_from_slice(&(data.sab_data.len() as u32).to_le_bytes());
                            out.extend_from_slice(&data.sab_data);
                            31
                        } else { 0 }
                    }
                    OBJ_MLINE => {
                        if write_mline(drawing, &mut record, &mut out)? { 42 } else { 0 }
                    }
                    OBJ_HATCH => {
                        let mut data = entities::read_hatch(&mut record, version);
                        // Keep the source plane outside the planar hatch payload. The
                        // viewer composes it once per INSERT, including the Z offset.
                        let tilt = data.normal.x.hypot(data.normal.y);
                        let plane = if display && tilt > 1e-12 && tilt <= 1e-8 &&
                            (data.normal.z - 1.).abs() <= 1e-12 {
                            let plane = (data.normal, data.elevation);
                            data.normal = Vector3::UNIT_Z;
                            data.elevation = 0.;
                            Some(plane)
                        } else { None };
                        let background = if !data.is_solid && drawing.fill_mode {
                            hatch_background(drawing.hatch_background_app, &meta.common.eed_raw)
                        } else { None };
                        if let Some(bytes) = visible_hatch(data, drawing.scene_data.is_some()) {
                            let transparency = meta.transparency.alpha();
                            let size = bytes.len() + if background.is_some() { 4 } else { 0 }
                                + usize::from(transparency != 0) + if plane.is_some() { 32 } else { 0 };
                            if 4 + size > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
                            out.extend_from_slice(&(size as u32).to_le_bytes());
                            if let Some((axis, elevation)) = plane {
                                normal(&mut out, axis)?;
                                scalars(&mut out, &[elevation])?;
                            }
                            out.extend_from_slice(&bytes);
                            if let Some(rgb) = background { out.extend_from_slice(&rgb.to_le_bytes()); }
                            if transparency != 0 { out.push(transparency); }
                            if plane.is_some() { 47 } else { 13 }
                        } else { 0 }
                    }
                    tag if Some(tag) == drawing.multileader_class => {
                        let mut body = record.clone();
                        let data = entities::read_multileader(&mut body, version, reader.dxf_version());
                        let mark = out.len();
                        if body.check_error().is_err() { 0 }
                        else if let Some(refs) = multileader::write(
                            &mut out, drawing, handle, id, data, &mut text_styles, &mut attribute_budget,
                        ) {
                            for target in refs {
                                schedule(target)?;
                            }
                            40
                        } else {
                            out.truncate(mark);
                            0
                        }
                    }
                    tag if Some(tag) == drawing.tch_dimension_class => {
                        if let Some((payload, arrow)) = tch_dimension(drawing, handle, record.clone()) {
                            if payload.len() + 4 > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
                            if arrow != 0 { schedule(arrow)?; }
                            out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
                            out.extend_from_slice(&payload);
                            43
                        } else { 0 }
                    }
                    OBJ_OLE2FRAME => {
                        // Read the bounded presentation directly from the ACadRust main stream.
                        // Building a second structured-storage model would duplicate the payload.
                        let mut body = record.clone();
                        let _version = body.read_bit_short();
                        if version.r2000_plus() { body.read_bit_short(); }
                        let size = usize::try_from(body.read_bit_long()).unwrap_or(0);
                        let trailer = usize::from(version.r2000_plus());
                        if !(128..=16 << 20).contains(&size) || size > ole_bytes_left ||
                            size + trailer > body.remaining_bytes() || size + 4 > LIMIT - out.len() {
                            0
                        } else {
                            let bytes = body.read_bytes(size);
                            if trailer != 0 { body.read_byte(); }
                            if body.check_error().is_err() || bytes.len() != size ||
                                !matches!(bytes[..2], [0x80 | 0x81, 0x55]) {
                                0
                            } else {
                                ole_bytes_left -= size;
                                out.extend_from_slice(&(size as u32).to_le_bytes());
                                out.extend_from_slice(&bytes);
                                41
                            }
                        }
                    }
                    OBJ_LEADER => {
                        let mut body = record.clone();
                        let leader = entities::read_leader(&mut body, version, reader.dxf_version());
                        let style = leader_styles.entry(leader.dimstyle_handle)
                            .or_insert_with(|| leader_style(drawing, leader.dimstyle_handle));
                        let arrow = style.filter(|s| leader.arrowhead_on && s.arrow > 0.)
                            .map_or(0, |s| s.arrow_block);
                        let usable = arrow == 0 || (arrow != id && arrow != drawing.model &&
                            drawing.blocks.get(&arrow).is_some_and(|b| !b.external && !b.members.is_empty()));
                        if !usable || body.check_error().is_err() || !write_leader(&mut out, leader, *style)? {
                            0
                        } else if arrow == 0 {
                            38
                        } else {
                            if out.len() > LIMIT - 8 { return Err(TOO_LARGE.into()); }
                            schedule(arrow)?;
                            out.extend_from_slice(&arrow.to_le_bytes());
                            39
                        }
                    }
                    // ACAD_TABLE starts with an INSERT. Its saved display block preserves
                    // merged cells, formatting, and nested symbols without rebuilding a grid.
                    tag if matches!(tag, OBJ_INSERT | OBJ_MINSERT) || Some(tag) == drawing.table_class => {
                        let (ins, grid) = if code == OBJ_MINSERT {
                            let a = entities::read_minsert(&mut record, version);
                            // R14 can encode a zero count on an axis without a step.
                            // The single coincident cell is the original INSERT.
                            let legacy = reader.dxf_version() == acadrust::types::DxfVersion::AC1014;
                            if (a.column_count < 1 && !(legacy && a.column_count == 0 && a.column_spacing == 0.))
                                || (a.row_count < 1 && !(legacy && a.row_count == 0 && a.row_spacing == 0.)) {
                                return Err("Invalid block array dimensions".into());
                            }
                            // Match compact placement. Coincident cells draw once.
                            let cols = if a.column_spacing == 0. { 1 } else { a.column_count as u16 };
                            let rows = if a.row_spacing == 0. { 1 } else { a.row_count as u16 };
                            (a.insert, Some((cols, rows, a.column_spacing, a.row_spacing)))
                        } else {
                            (entities::read_insert(&mut record, version), None)
                        };
                        // A null pointer with only padding left has no drawable block.
                        // Report the missing INSERT in the viewer. Keep verification strict.
                        let null_reference = drawing.scene_data.is_some() && ins.block_handle == 0
                            && !ins.has_attribs && record.handle_remaining_bits() < 8;
                        let target = drawing.blocks.get(&ins.block_handle);
                        let missing_picture = Some(code) == drawing.table_class
                            && (ins.has_attribs || ins.block_handle == id || ins.block_handle == drawing.model
                                || target.is_none_or(|b| b.members.is_empty()));
                        if !missing_picture && !null_reference && target.is_none() { return Err("Invalid INSERT block".into()); }
                        let boundary = match meta.xdictionary_handle {
                            Some(ext) => clip::encode(drawing,handle,ext),
                            None => Some(Vec::new()),
                        };
                        if missing_picture || null_reference || target.is_some_and(|b| b.external) || grid.is_some_and(|(cols,rows,_,_)|
                            u32::from(cols)*u32::from(rows) > 8192) {
                            0
                        } else if boundary.is_none() || (grid.is_some() && !boundary.as_ref().unwrap().is_empty()) {
                            27 // Report unsupported filters instead of exposing hidden geometry.
                        } else {
                            let boundary = boundary.unwrap();
                            schedule(ins.block_handle)?;
                            out.extend_from_slice(&ins.block_handle.to_le_bytes());
                            point(&mut out, ins.insert_point)?;
                            scalars(&mut out, &[ins.x_scale, ins.y_scale, ins.z_scale, ins.rotation])?;
                            normal(&mut out, ins.normal)?;
                            if let Some((cols, rows, dx, dy)) = grid {
                                out.extend_from_slice(&cols.to_le_bytes());
                                out.extend_from_slice(&rows.to_le_bytes());
                                scalars(&mut out, &[dx,dy])?;
                            }
                            if !boundary.is_empty() {
                                if boundary.len()+8 > LIMIT-out.len() { return Err(TOO_LARGE.into()); }
                                out.extend_from_slice(&boundary);
                            }
                            if ins.has_attribs || grid.is_some() || !boundary.is_empty() {
                                // A bounded substream keeps each attribute with its own INSERT.
                                // The text is already placed in the parent coordinate system.
                                let header = out.len();
                                out.extend_from_slice(&[0;8]);
                                let n = if ins.has_attribs {
                                    attributes::append(drawing,handle,&ins,&mut record,&mut out,&mut text_styles)?
                                } else { 0 };
                                attribute_budget = attribute_budget.checked_sub(n).ok_or(TOO_LARGE)?;
                                let bytes = (out.len()-header-8) as u32;
                                out[header..header+4].copy_from_slice(&bytes.to_le_bytes());
                                out[header+4..header+8].copy_from_slice(&n.to_le_bytes());
                                if grid.is_some() { 25 } else if !boundary.is_empty() { 26 } else { 21 }
                            } else if id == drawing.model && target.is_some_and(|b| b.schedule)
                                && crate::large_table::read_member(drawing,handle).ok().flatten().is_some() {
                                out.extend_from_slice(&handle.to_le_bytes());
                                23
                            } else if id == drawing.model && ins.block_handle.checked_add(5) == Some(handle)
                                && crate::large_cloud::candidate(drawing, handle).ok().flatten().is_some() {
                                // Both children share the editable cloud outline's handle.
                                out.extend_from_slice(&(ins.block_handle + 2).to_le_bytes());
                                22
                            } else { 5 }
                        }
                    }
                    OBJ_POLYLINE_PFACE | OBJ_POLYLINE_MESH => {
                        let before = out.len();
                        if write_mesh(drawing, handle, code, &mut record, &mut out)? {
                            16
                        } else {
                            out.truncate(before);
                            0
                        }
                    }
                    OBJ_ELLIPSE => {
                        let ellipse = entities::read_ellipse(&mut record);
                        point(&mut out, ellipse.center)?;
                        point(&mut out, ellipse.major_axis)?;
                        scalars(&mut out, &[ellipse.minor_axis_ratio, ellipse.start_parameter, ellipse.end_parameter])?;
                        normal(&mut out, ellipse.normal)?;
                        6
                    }
                    OBJ_POLYLINE_2D | OBJ_POLYLINE_3D => {
                        // AC1024+ stores vertex order in the parent's handle stream.
                        // A vertex is not a standalone model-space entity.
                        let flat = code == OBJ_POLYLINE_2D;
                        let (count, closed, supported, plane) = if flat {
                            let p = entities::read_polyline2d(&mut record, version);
                            (p.owned_count, p.flags & 1 != 0, p.flags & !135 == 0 && matches!(p.smooth_surface, 0 | 5 | 6),
                                Some((p.elevation, p.normal, p.start_width, p.end_width)))
                        } else {
                            let p = entities::read_polyline3d(&mut record, version);
                            (p.owned_count, p.closed_flag & 1 != 0, p.smooth_type == 0, None)
                        };
                        if !supported || count < 2 {
                            0
                        } else {
                            if count > 1_000_000 || count as usize > (LIMIT - out.len() - 53) / 40 {
                                return Err(TOO_LARGE.into());
                            }
                            let payload = out.len();
                            out.push(u8::from(closed));
                            if let Some((z, axis, _, _)) = plane {
                                scalars(&mut out, &[z])?;
                                normal(&mut out, axis)?;
                                scalars(&mut out, &[0.])?;
                            }
                            out.extend_from_slice(&(count as u32).to_le_bytes());
                            let mut valid = true;
                            let mut emitted = 0u32;
                            let count_pos = out.len() - 4;
                            for _ in 0..count {
                                let id = record.read_handle();
                                let (tag, mut child) = reader.read_record_at(offset(drawing, id)?)
                                    .map_err(|e| e.to_string())?;
                                if tag != if flat { OBJ_VERTEX_2D } else { OBJ_VERTEX_3D } {
                                    valid = false;
                                    break;
                                }
                                let child_meta = reader.read_common_entity_data(&mut child, tag);
                                if child_meta.common.handle != id || child_meta.owner_handle != handle {
                                    valid = false;
                                    break;
                                }
                                if let Some((_, _, sw, ew)) = plane {
                                    let v = entities::read_vertex2d(&mut child, version);
                                    let a = if v.start_width == 0. { sw } else { v.start_width };
                                    let b = if v.end_width == 0. { ew } else { v.end_width };
                                    // The saved curve-fit samples carry the visible geometry.
                                    // Spline frame vertices belong only to the control polygon.
                                    if v.flags & 16 != 0 {
                                        child.check_error().map_err(|e| e.to_string())?;
                                        continue;
                                    }
                                    if a < 0. || b < 0. || v.flags & !11 != 0 {
                                        valid = false;
                                        break;
                                    }
                                    scalars(&mut out, &[v.x, v.y, v.bulge, a, b])?;
                                } else {
                                    point(&mut out, entities::read_vertex3d(&mut child).position)?;
                                }
                                child.check_error().map_err(|e| e.to_string())?;
                                emitted += 1;
                            }
                            out[count_pos..count_pos + 4].copy_from_slice(&emitted.to_le_bytes());
                            if !valid || emitted < 2 { out.truncate(payload); 0 } else if flat { 7 } else { 15 }
                        }
                    }
                    OBJ_LWPOLYLINE => {
                        let path = entities::read_lwpolyline(&mut record, version);
                        let n = path.vertices.len();
                        if n < 2 {
                            0
                        } else {
                            if n > 1_000_000 { return Err(TOO_LARGE.into()); }
                            let marked = id == drawing.model &&
                                !meta.common.eed_raw.is_empty() && drawing.acad_app.is_some_and(|app|
                                    crate::large_pen::stroke(drawing, handle, app).is_ok());
                            // A sort table may put a border before or far from its text.
                            // Ownership is defined by the original model list.
                            if order.is_some() && id == drawing.model && member_index > 0 && n == 4
                                && path.flag & 0x200 != 0 && block.members[member_index-1].checked_add(1)==Some(handle)
                                && crate::large_note::at(drawing,member_index-1).ok().flatten().is_some_and(|v|v.len()==2) {
                                frame_of=Some(handle-1);
                            }
                            // Omit only exact default attributes. Keep all XY ordinates
                            // and nonzero bulges in the original double precision.
                            if frame_of.is_none() && !marked && path.elevation == 0.
                                && path.normal == Vector3::UNIT_Z && path.constant_width == 0.
                                && path.vertices.iter().all(|v| v.start_width == 0. && v.end_width == 0.) {
                                let curved = path.vertices.iter().any(|v| v.bulge != 0.);
                                let stride = if curved { 24 } else { 16 };
                                if n > (LIMIT - out.len() - 5) / stride { return Err(TOO_LARGE.into()); }
                                out.push(u8::from(path.flag & 0x200 != 0));
                                out.extend_from_slice(&(n as u32).to_le_bytes());
                                for (i, v) in path.vertices.iter().enumerate() {
                                    scalars(&mut out, &[v.x, v.y])?;
                                    if curved {
                                        let bulge = display_bulge(&path.vertices, i, path.flag & 0x200 != 0, &mut repairs);
                                        scalars(&mut out, &[bulge])?;
                                    }
                                }
                                if curved { 37 } else { 36 }
                            } else {
                                if n > (LIMIT - out.len() - 53) / 40 { return Err(TOO_LARGE.into()); }
                                if let Some(owner) = frame_of {
                                    if owner.checked_add(1) != Some(handle) || marked {
                                        return Err("Invalid frame identity".into());
                                    }
                                    out.extend_from_slice(&owner.to_le_bytes());
                                } else if marked { out.extend_from_slice(&handle.to_le_bytes()); }
                                out.push(u8::from(path.flag & 0x200 != 0));
                                scalars(&mut out, &[path.elevation])?;
                                normal(&mut out, path.normal)?;
                                scalars(&mut out, &[path.constant_width])?;
                                out.extend_from_slice(&(n as u32).to_le_bytes());
                                for (i, v) in path.vertices.iter().enumerate() {
                                    let bulge = display_bulge(&path.vertices, i, path.flag & 0x200 != 0, &mut repairs);
                                    scalars(&mut out, &[v.x, v.y, bulge, v.start_width, v.end_width])?;
                                }
                                if frame_of.is_some() { 19 } else if marked { 17 } else { 7 }
                            }
                        }
                    }
                    OBJ_3DFACE => {
                        let face = entities::read_face3d(&mut record, version);
                        if !(0..=15).contains(&face.invisible_edges) {
                            0
                        } else {
                            for p in [face.first_corner, face.second_corner, face.third_corner, face.fourth_corner] {
                                point(&mut out, p)?;
                            }
                            out.push(face.invisible_edges as u8);
                            8
                        }
                    }
                    OBJ_SOLID | OBJ_TRACE => {
                        let solid = entities::read_solid(&mut record);
                        // Project the base face only. A tilted extrusion can change the outline.
                        if !solid.thickness.is_finite()
                            || (solid.thickness != 0. && solid.normal != Vector3::UNIT_Z) {
                            0
                        } else {
                            for p in [solid.first_corner, solid.second_corner, solid.third_corner, solid.fourth_corner] {
                                scalars(&mut out, &[p.x, p.y])?;
                            }
                            scalars(&mut out, &[solid.elevation])?;
                            normal(&mut out, solid.normal)?;
                            if code == OBJ_SOLID { 9 } else { 10 }
                        }
                    }
                    OBJ_SPLINE => {
                        let spline = entities::read_spline(&mut record, version, reader.dxf_version());
                        let n = spline.control_points.len();
                        let k = spline.knots.len();
                        let degree = spline.degree as usize;
                        if spline.scenario == 2 {
                            let points = &spline.fit_points;
                            let start = spline.begin_tangent;
                            let end = spline.end_tangent;
                            let closed = spline.closed;
                            if degree != 3 || spline.periodic || spline.knot_param != 0
                                || spline.flags1 & 2 != 0 || !(2..=100000).contains(&points.len())
                                || (closed && (points.len() < 4 || points.first() != points.last()))
                                || points.windows(2).any(|p| (p[1] - p[0]).length() < 1e-12)
                            {
                                0
                            } else if closed || start.z != 0. || end.z != 0.
                                || points.iter().any(|p| p.z != points[0].z)
                            {
                                if 53 + points.len() * 24 > LIMIT - out.len() {
                                    return Err(TOO_LARGE.into());
                                }
                                out.push(closed as u8);
                                out.extend_from_slice(&(points.len() as u32).to_le_bytes());
                                point(&mut out, start)?;
                                point(&mut out, end)?;
                                for &p in points { point(&mut out, p)?; }
                                24
                            } else {
                                if 44 + points.len() * 16 > LIMIT - out.len() {
                                    return Err(TOO_LARGE.into());
                                }
                                out.extend_from_slice(&(points.len() as u32).to_le_bytes());
                                scalars(&mut out, &[points[0].z, start.x, start.y, end.x, end.y])?;
                                for p in points {
                                    scalars(&mut out, &[p.x, p.y])?;
                                }
                                12
                            }
                        } else if spline.scenario != 1 || !(1..=15).contains(&degree)
                            || n <= degree || n > 262144 || k != n + degree + 1
                            || (!spline.weights.is_empty() && spline.weights.len() != n)
                            || spline.weights.iter().any(|w| !w.is_finite() || *w < 1e-14)
                            || spline.knots.windows(2).any(|p| p[0] > p[1])
                            || spline.knots[degree] >= spline.knots[n]
                        {
                            0
                        } else {
                            if 10 + k * 8 + n * 32 > LIMIT - out.len() {
                                return Err(TOO_LARGE.into());
                            }
                            out.extend_from_slice(&(degree as u16).to_le_bytes());
                            out.extend_from_slice(&(k as u32).to_le_bytes());
                            out.extend_from_slice(&(n as u32).to_le_bytes());
                            scalars(&mut out, &spline.knots)?;
                            for (i, p) in spline.control_points.into_iter().enumerate() {
                                let weight = spline.weights.get(i).copied().unwrap_or(1.);
                                scalars(&mut out, &[p.x, p.y, p.z, weight])?;
                            }
                            11
                        }
                    }
                    _ => 0,
                };
                Ok(Some(kind))
            })();
            let encoded = match body.transpose() {
                None => continue,
                Some(result) => result,
            };
            let kind = finish_geometry(encoded, record.check_error().is_ok(), display,
                &mut out, start, code, handle)?;
            if kind == INVALID_GEOMETRY {
                count = count_before;
                repairs = repairs_before;
                pending_frame = None;
            }
            if !required.is_empty() && required.binary_search(&handle).is_ok() {
                if matches!(kind,0|27) || (id == drawing.model && code == OBJ_MTEXT && kind != 18)
                    || (id == drawing.model && code == OBJ_INSERT && !matches!(kind,22|23)) {
                    return Err("Unsupported new record".into());
                }
                remaining = remaining.checked_sub(1).ok_or("Duplicate new record")?;
            }
            if kind == 0 { out.extend_from_slice(&code.to_le_bytes()); }
            out[start] = kind;
            count += 1;
        }
        out[members_offset..members_offset + 4].copy_from_slice(&count.to_le_bytes());
    }
    if remaining != 0 { return Err("Missing added geometry".into()); }
    // Optional, aggregate-only diagnostic. Valid packets remain byte-identical.
    if display && repairs != 0 {
        if out.len() > LIMIT - 8 { return Err(TOO_LARGE.into()); }
        out.extend_from_slice(b"FIX1");
        out.extend_from_slice(&repairs.to_le_bytes());
    }
    // A zero visible count alone can also mean all members were filtered.
    if drawing.blocks[&drawing.model].members.is_empty() { out.extend_from_slice(b"EMP1"); }
    out[count_offset..count_offset + 4].copy_from_slice(&(blocks.len() as u32).to_le_bytes());
    Ok(out)
}

fn image_basename(drawing: &Drawing, handle: u64) -> Option<String> {
    use acadrust::io::dwg::dwg_stream_readers::object_reader::objects;
    let reader = &drawing.objects;
    let (code, mut record) = reader.read_record_at(offset(drawing, handle).ok()?).ok()?;
    if code != drawing.image_definition_class?
        || reader.read_common_non_entity_data(&mut record, code).common.handle != handle {
        return None;
    }
    let def = objects::read_image_definition(&mut record);
    record.check_error().ok()?;
    let name = def.file_name.rsplit(['/', '\\', ':']).next()?.trim();
    if name.is_empty() || name.len() > 255 || name == "." || name == ".."
        || name.chars().any(|c| c.is_control() || matches!(c, '"' | '?' | '#' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')) {
        return None;
    }
    Some(name.to_owned())
}

fn read_label_style(drawing: &Drawing, id: u64) -> Result<Option<tables::TextStyleData>, String> {
    let reader = &drawing.objects;
    if id == 0 || drawing.scene_offset(id).is_none() {
        return Ok(None);
    }
    let (code, mut record) = reader.read_record_at(offset(drawing, id)?).map_err(|e| e.to_string())?;
    if code != OBJ_STYLE || reader.read_common_non_entity_data(&mut record, code).common.handle != id {
        return Err("Invalid large scene text style".into());
    }
    let mut style = tables::read_text_style(&mut record, reader.version());
    record.check_error().map_err(|e| e.to_string())?;
    if style.is_vertical || style.is_shape_file || style.name.is_empty() || style.name.len() > 512
        || style.name.contains('\0') || style.font_file.len() > 512
        || style.font_file.contains(['\0', '/', '\\', ':']) || style.font_file.contains("..")
    {
        return Ok(None);
    }
    // Only a recognized bigfont token crosses the native font boundary.
    if (style.big_font_file.eq_ignore_ascii_case("gbcbig") ||
        style.big_font_file.eq_ignore_ascii_case("gbcbig.shx")) && style.font_file.len() <= 505 {
        style.font_file.push_str(",gbcbig");
    }
    Ok(Some(style))
}

struct LargeLabel {
    anchor: Vector3,
    normal: Vector3,
    height: f64,
    width: f64,
    angle: f64,
    wrap: f64,
    span: f64,
    oblique: f64,
    generation: u8,
    horizontal: u8,
    vertical: u8,
    style: u64,
    value: String,
}

impl LargeLabel {
    fn single(t: entities::TextEntityData) -> Option<Self> {
        let (h, v) = (t.horizontal_alignment, t.vertical_alignment);
        if !(0..=5).contains(&h) || !(0..=3).contains(&v) || (h >= 3 && v != 0)
            || t.thickness != 0. || t.generation & !6 != 0 || t.oblique_angle.abs() >= 1.5
        {
            return None;
        }
        let mut anchor = t.insertion_point;
        let mut angle = t.rotation;
        let mut span = 0.;
        if h == 3 || h == 5 {
            let dx = t.alignment_point.x - anchor.x;
            let dy = t.alignment_point.y - anchor.y;
            span = dx.hypot(dy);
            if span <= 1e-12 { return None; }
            angle = dy.atan2(dx);
        } else if h != 0 || v != 0 {
            anchor = t.alignment_point;
        }
        Some(Self {
            anchor, normal: t.normal, height: t.height, width: t.width_factor, angle,
            wrap: 0., span, oblique: t.oblique_angle, generation: t.generation as u8,
            horizontal: h as u8, vertical: v as u8, style: t.style_handle, value: t.value,
        })
    }

    fn multi(t: entities::MTextData) -> Option<Self> {
        Self::multi_with_plane(t, false)
    }

    fn multi_with_plane(mut t: entities::MTextData, display: bool) -> Option<Self> {
        // The empty formatting group is an on-disk standalone marker. The
        // Android font selector expects the explicit Arial group at byte zero.
        if let Some(value) = t.value.strip_prefix(crate::box_note::STANDALONE) {
            if value.starts_with(crate::box_note::PREFIX) && crate::box_note::note_layout(value).is_ok() {
                t.value.drain(..crate::box_note::STANDALONE.len());
            }
        }
        // MTEXT stores world coordinates. Preserve near-planar roundoff in the
        // normal and express both vectors in the OCS used by projectedOcs.
        let (anchor, axis) = if t.normal == Vector3::UNIT_Z {
            (t.insertion_point, t.x_direction)
        } else {
            let deviation = (t.normal - Vector3::UNIT_Z).length();
            let tolerance = if display { 1e-8 } else { 1e-12 };
            if !deviation.is_finite() || deviation > tolerance { return None; }
            let to_ocs = acadrust::types::Matrix3::arbitrary_axis(t.normal).transpose();
            (to_ocs * t.insertion_point, to_ocs * t.x_direction)
        };
        if !(-1e-12..=1e-12).contains(&axis.z) || axis.x.hypot(axis.y) <= 1e-12
            || !(1..=9).contains(&t.attachment_point) || !matches!(t.drawing_direction, 1 | 5)
            || t.rectangle_width < 0. || t.column_count > 1 || t.background_flags != 0
        {
            return None;
        }
        let at = t.attachment_point as u8 - 1;
        Some(Self {
            anchor, normal: t.normal, height: t.height, width: 1.,
            angle: axis.y.atan2(axis.x), wrap: t.rectangle_width / t.height, span: 0.,
            oblique: 0., generation: 0, horizontal: at % 3, vertical: 3 - at / 3,
            style: t.style_handle, value: t.value,
        })
    }

    fn write(self, out: &mut Vec<u8>, handle: u64, style: Option<&tables::TextStyleData>) -> Result<u8, String> {
        if self.value.is_empty() { return Ok(0); }
        self.write_record(out, handle, style)
    }

    // A standalone TEXT may have an empty string. Keep the source handle,
    // placement and style in the packet even when it has no glyphs.
    fn write_record(self, out: &mut Vec<u8>, handle: u64, style: Option<&tables::TextStyleData>) -> Result<u8, String> {
        let Some(style) = style else { return Ok(0) };
        if self.value.len() > 8191 || self.value.contains('\0')
            || self.height <= 0. || !(0.01..=100.).contains(&self.width) || self.wrap > 1e8
        {
            return Ok(0);
        }
        let fields = [&style.name, &style.font_file, &self.value];
        let bytes = 8 + 12 * 8 + 3 + fields.iter().map(|s| 2 + s.len()).sum::<usize>();
        if bytes + 4 > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
        out.extend_from_slice(&(bytes as u32).to_le_bytes());
        out.extend_from_slice(&handle.to_le_bytes());
        point(out, self.anchor)?;
        normal(out, self.normal)?;
        scalars(out, &[self.height, self.width, self.angle, self.wrap, self.span, self.oblique])?;
        out.extend_from_slice(&[self.generation, self.horizontal, self.vertical]);
        for field in fields {
            out.extend_from_slice(&(field.len() as u16).to_le_bytes());
            out.extend_from_slice(field.as_bytes());
        }
        Ok(14)
    }
}

// Boundary geometry is embedded in the DWG. Do not resolve associative
// handles or construct an editable document for read-only presentation.
// A NOT_CLOSED boundary can contain both a spline and a partial copy
// trimmed within its first knot span. Verify the right-hand control polygon
// by de Boor subdivision before treating them as a single boundary edge.
fn contains_trim(a: &entities::HatchBoundaryEdgeSpline, b: &entities::HatchBoundaryEdgeSpline) -> bool {
    let d = a.degree as usize;
    let n = a.control_points.len();
    if !(1..=15).contains(&d) || n <= d || n > 4096 || b.degree != a.degree
        || a.rational || b.rational || a.periodic || b.periodic
        || b.control_points.len() != n || a.knots.len() != n + d + 1
        || b.knots.len() != a.knots.len() || a.knots[d+1..] != b.knots[d+1..]
        || a.control_points[d..] != b.control_points[d..] { return false; }
    let t = b.knots[d];
    if !(a.knots[d] < t && t < a.knots[d+1])
        || a.knots[..d].iter().any(|&x| x != a.knots[d])
        || b.knots[..d].iter().any(|&x| x != t)
        || a.knots.windows(2).any(|w| !w[0].is_finite() || w[0] > w[1])
        || !a.knots[n+d].is_finite() { return false; }
    let mut work = a.control_points[..=d].to_vec();
    let span = (work[0] - work[d]).length();
    if !span.is_finite() || span <= 1e-8 { return false; }
    let tolerance = (span * 1e-9).min(1e-8);
    for r in 1..=d {
        for j in (r..=d).rev() {
            let u = (t - a.knots[j]) / (a.knots[j+d+1-r] - a.knots[j]);
            work[j] = work[j-1] * (1. - u) + work[j] * u;
        }
        let error = (work[d] - b.control_points[d-r]).length();
        if !error.is_finite() || error > tolerance { return false; }
    }
    true
}

// HATCHBACKGROUNDCOLOR stores group 1071 as an AcCmColor word.
// Only accept unambiguous true color, with optional zero padding.
fn hatch_background(app: Option<u64>, eed: &[(u64, Vec<u8>)]) -> Option<u32> {
    let id = app?;
    let mut records = eed.iter().filter(|(handle, _)| *handle == id);
    let bytes = records.next()?.1.as_slice();
    let &[71, b, g, r, 0xc2, ref padding @ ..] = bytes else { return None; };
    if records.next().is_some() || padding.iter().any(|&v| v != 0) { return None; }
    Some(u32::from_be_bytes([0, r, g, b]))
}

#[test]
fn hatch_background_requires_matching_registered_true_color() {
    let data = vec![(12, vec![71, 3, 2, 1, 0xc2, 0, 0])];
    assert_eq!(hatch_background(Some(12), &data), Some(0x010203));
    assert_eq!(hatch_background(Some(13), &data), None);
    assert_eq!(hatch_background(None, &data), None);
    assert_eq!(hatch_background(Some(12), &[(12, vec![71, 1, 0, 0, 0xc3])]), None);
    assert_eq!(hatch_background(Some(12), &[data[0].clone(), data[0].clone()]), None);
}

fn visible_hatch(mut data: entities::HatchData, display: bool) -> Option<Vec<u8>> {
    use acadrust::entities::hatch::*;
    use entities::HatchEdge;
    if data.paths.is_empty() || data.paths.len() > (if display { 8192 } else { 256 }) || data.is_mpolygon { return None; }
    // A positive axial extrusion normalizes to +Z. Keep tilted planes unsupported.
    let axial = data.normal.x == 0. && data.normal.y == 0.;
    let tilt = data.normal.x.hypot(data.normal.y);
    let roundoff = display && tilt <= 1e-12 && tilt * data.elevation.abs() <= 1e-8;
    if (axial || roundoff) && (data.normal.z - 1.).abs() <= 1e-12 {
        data.normal = Vector3::UNIT_Z;
    }
    if data.paths.len() > 512 {
        // A fragmented pattern may store each side as a separate open path.
        // Only a single row family permits this projection test. Keep every
        // possible crossing together, including those of disconnected sides.
        let [line] = data.pattern_lines.as_slice() else { return None; };
        if data.is_solid || data.style != 1 || !data.paths.iter().any(|p| p.flags & 17 != 0)
            || !data.paths.iter().any(|p| p.flags & 32 != 0) { return None; }
        let (s, c) = line.angle.sin_cos();
        let pitch = (c * line.offset.y - s * line.offset.x).abs();
        if !pitch.is_finite() || pitch < 1e-12 { return None; }
        let mut remaining = 65536usize;
        let mut selected = Vec::new();
        for mut path in data.paths {
            // Match the outer island style before pruning empty row ranges.
            if path.flags & 17 == 0 { continue; }
            if path.flags & !49 != 0 || !path.polyline_vertices.is_empty()
                || !(1..=256).contains(&path.edges.len()) { return None; }
            let mut low = f64::INFINITY;
            let mut high = f64::NEG_INFINITY;
            let mut project = |x: f64, y: f64, radius: f64| {
                remaining = remaining.checked_sub(1)?;
                let t = c * (y - line.base_point.y) - s * (x - line.base_point.x);
                if !t.is_finite() || !radius.is_finite() || radius < 0. || radius > 1e8
                    || x.abs() > 1e8 || y.abs() > 1e8 { return None; }
                low = low.min(t - radius);
                high = high.max(t + radius);
                Some(())
            };
            for edge in &path.edges {
                match edge {
                    HatchEdge::Line(v) => {
                        project(v.start.x, v.start.y, 0.)?;
                        project(v.end.x, v.end.y, 0.)?;
                    }
                    HatchEdge::Arc(v) => project(v.center.x, v.center.y, v.radius)?,
                    HatchEdge::Ellipse(v) => {
                        if !(0.0..=1.0).contains(&v.minor_ratio) { return None; }
                        project(v.center.x, v.center.y, v.major_endpoint.length())?;
                    }
                    HatchEdge::Spline(v) => {
                        // A non-rational B-spline stays inside its control hull.
                        let n = v.control_points.len();
                        let d = v.degree as usize;
                        if v.rational || !(1..=15).contains(&d) || n <= d || n > 4096
                            || v.knots.len() != n + d + 1 || v.knots[d] >= v.knots[n]
                            || v.knots.iter().any(|k| !k.is_finite())
                            || v.knots.windows(2).any(|pair| pair[0] > pair[1]) { return None; }
                        for p in &v.control_points { project(p.x, p.y, 0.)?; }
                    }
                }
            }
            // Expand both ends in drawing units for roundoff at the packet
            // coordinate limit. Never change the stored points or dash phase.
            if ((low - 1e-4) / pitch).ceil() <= ((high + 1e-4) / pitch).floor() {
                if selected.len() == 512 { return None; }
                // Scan the original edges as one set as in Android 1.1.0.
                // Closing each side separately would erase its crossings.
                path.flags &= !32;
                selected.push(path);
            }
        }
        if selected.is_empty() { return None; }
        data.paths = selected;
        return sampled_hatch(&data, display);
    }
    // TEXT_ISLAND labels the supplied loop. Preserve its geometry and nesting
    // flags for the same even-odd fill, without resolving external text handles.
    for path in &mut data.paths {
        path.flags &= !128;
        // Equal consecutive endpoints and a finite bulge describe a
        // zero-radius arc. Keep the second vertex and its outgoing bulge.
        if display && path.polyline_vertices.len() > 2 {
            let vertices = &mut path.polyline_vertices;
            for i in 0..vertices.len() {
                let next = (i + 1) % vertices.len();
                if vertices[i].0 == vertices[next].0 && vertices[i].1.is_finite() {
                    vertices[i].1 = 0.;
                }
            }
        }
        // A HATCH boundary is an area, even when its source polyline was
        // open. Preserve both ends and every stored bulge. The renderer
        // closes the fill only, without creating a selectable CAD segment.
        if display && !path.polyline_closed && path.flags & 2 != 0
            && path.edges.is_empty() && path.polyline_vertices.len() >= 3
            && path.polyline_vertices.last().is_some_and(|(_, b)| *b == 0.)
        {
            path.polyline_closed = true;
        }
        // A list of LINE edges need not be in polygon order. Keep their
        // explicit endpoints for the bounded native chain resolver.
        if display && path.polyline_vertices.is_empty() && (1..=256).contains(&path.edges.len())
            && path.edges.iter().all(|edge| matches!(edge, HatchEdge::Line(_)))
        {
            let disconnected = path.edges.iter().zip(path.edges.iter().cycle().skip(1))
                .any(|(a,b)| matches!((a,b), (HatchEdge::Line(a), HatchEdge::Line(b))
                    if (a.end - b.start).length() > 1e-6));
            if path.edges.len() < 3 || disconnected { path.flags |= 32; }
        }
        // Project only the observed closed, derived polyline variants onto
        // the viewer flags. Keep the outermost bit and all island loops.
        if display && matches!(path.flags, 0x2207 | 0x2217) && path.polyline_closed
            && path.edges.is_empty() && path.polyline_vertices.len() >= 3 {
            path.flags &= !0x2200;
        }
        if path.flags & 32 != 0 && path.polyline_vertices.is_empty()
            && path.edges.len() <= 256
            && path.edges.iter().all(|e| matches!(e, HatchEdge::Line(_) | HatchEdge::Spline(_))) {
            let mut curves = path.edges.iter().enumerate().filter_map(|(i, e)| match e {
                HatchEdge::Spline(s) => Some((i, s)),
                _ => None,
            });
            if let (Some((i, a)), Some((j, b)), None) = (curves.next(), curves.next(), curves.next()) {
                if contains_trim(a, b) { path.edges.remove(j); }
                else if contains_trim(b, a) { path.edges.remove(i); }
            }
        }
        // A lone open circular segment has one unambiguous closing chord.
        // Other open chains need their sampled endpoints in the viewer.
        if matches!(path.edges.as_slice(), [HatchEdge::Arc(_)]) && path.polyline_vertices.is_empty() {
            path.flags &= !32;
        }
    }
    // Android uses entity ink for solid and gradient fills. The source data
    // remains untouched. Split NOT_CLOSED paths after native curve sampling.
    if data.paths.len() > 256 || data.paths.iter().any(|p|
        p.flags & 32 != 0 || p.edges.iter().any(|edge| matches!(edge, HatchEdge::Spline(_)))) {
        return sampled_hatch(&data, display);
    }
    if data.gradient_enabled && !data.is_solid { return None; }
    let mut h = Hatch::new();
    h.normal = data.normal;
    h.is_solid = data.is_solid;
    h.is_double = data.is_double;
    h.is_associative = false;
    h.style = match data.style {
        0 => HatchStyleType::Normal,
        1 => HatchStyleType::Outer,
        2 => HatchStyleType::Ignore,
        _ => return None,
    };
    h.pattern.lines = data.pattern_lines.into_iter().map(|l| HatchPatternLine {
        angle: l.angle, base_point: l.base_point, offset: l.offset, dash_lengths: l.dashes,
    }).collect();
    for p in data.paths {
        if p.flags & !31 != 0 || p.polyline_vertices.len() + p.edges.len() > 4096 { return None; }
        let mut path = BoundaryPath::with_flags(BoundaryPathFlags::from_bits(p.flags as u32));
        if !p.polyline_vertices.is_empty() {
            path.add_edge(BoundaryEdge::Polyline(PolylineEdge {
                is_closed: p.polyline_closed,
                vertices: p.polyline_vertices.into_iter().map(|(v,b)| Vector3::new(v.x,v.y,b)).collect(),
            }));
        }
        for edge in p.edges {
            path.add_edge(match edge {
                HatchEdge::Line(l) => BoundaryEdge::Line(LineEdge { start: l.start, end: l.end }),
                HatchEdge::Arc(a) => BoundaryEdge::CircularArc(CircularArcEdge {
                    center: a.center, radius: a.radius, counter_clockwise: a.ccw,
                    start_angle: a.start_angle, end_angle: a.end_angle,
                }),
                HatchEdge::Ellipse(e) => BoundaryEdge::EllipticArc(EllipticArcEdge {
                    center: e.center, major_axis_endpoint: e.major_endpoint,
                    minor_axis_ratio: e.minor_ratio, counter_clockwise: e.ccw,
                    start_angle: e.start_angle, end_angle: e.end_angle,
                }),
                HatchEdge::Spline(_) => return None,
            });
        }
        h.paths.push(path);
    }
    let mut work = 0.;
    use crate::hatch::PacketMode;
    let mode = if display { PacketMode::IndexedDisplay } else { PacketMode::IndexedCheck };
    let (mut bytes, _) = crate::hatch::scene_packet(&h, data.elevation, &mut work, mode).ok()?;
    if work > 1_000_000. {
        // The bounding box charges empty corners and holes. Only the indexed
        // viewer can preflight the exact clipped spans before emitting ink.
        if !display || h.is_solid || !work.is_finite() || work > 5_000_000. { return None; }
        bytes[9] = 3; // Indexed pattern requiring a bounded scan before drawing.
    }
    Some(bytes)
}

// A saved graphics layer command refers to an entry in LAYER_CONTROL,
// not to the sorted layer vector used by the indexed scene.
fn saved_layers(d: &Drawing) -> Vec<Option<u32>> {
    let reader = &d.objects;
    let Ok(pos) = offset(d, d.layer_control) else { return vec![]; };
    let Ok((tag, mut rec)) = reader.read_record_at(pos) else { return vec![]; };
    if tag != OBJ_LAYER_CONTROL || reader.read_common_non_entity_data(&mut rec, tag).common.handle
        != d.layer_control { return vec![]; }
    let table = tables::read_table_control(&mut rec);
    if rec.check_error().is_err() || table.entry_handles.len() > 16384 { return vec![]; }
    table.entry_handles.iter().map(|id| d.layer_ids.binary_search(id).ok().map(|i| i as u32)).collect()
}

fn saved_graphics(
    mut bytes: Vec<u8>, curves_left: &mut usize, mut layer: impl FnMut(usize) -> Option<u32>,
) -> Option<Vec<u8>> {
    let mut remaining = *curves_left;
    fn word(buf: &[u8], at: usize) -> Option<usize> {
        Some(u32::from_le_bytes(buf.get(at..at+4)?.try_into().ok()?) as usize)
    }
    if !(16..=8 << 20).contains(&bytes.len()) || word(&bytes, 0)? != bytes.len() { return None; }
    let count = word(&bytes, 4)?;
    if !(1..=131072).contains(&count) { return None; }
    let mut pos = 8;
    let mut geometry = false;
    for _ in 0..count {
        let len = word(&bytes, pos)?;
        let cmd = word(&bytes, pos+4)?;
        if len < 8 || len > bytes.len() - pos { return None; }
        let data = &mut bytes[pos+8..pos+len];
        match cmd {
            16 if len == 12 => {
                let index = layer(word(data, 0)?)?;
                data.copy_from_slice(&index.to_le_bytes());
            }
            14 if len == 12 && word(data, 0)? <= 256 => (),
            22 if len == 12 => {
                let ink = word(data, 0)?;
                if !matches!(ink >> 24, 0xc0..=0xc2) && ink & 0xffff > 256 { return None; }
            }
            3 | 5 => {
                remaining = remaining.checked_sub(1)?;
                let mut record = &bytes[pos..pos+len];
                crate::external::saved_curves::read_record(&mut record).ok()?;
                if !record.is_empty() { return None; }
                geometry = true;
            }
            18 | 20 if len == 12 => (),
            34 if len == 16 => (),
            2 if len == 64 => geometry = true,
            4 if len == 100 => geometry = true,
            6 | 7 | 9 | 32 => {
                let n = word(data, 0)?;
                if !(2..=262144).contains(&n) || 4+24*n > data.len() { return None; }
                if cmd == 9 {
                    let mut at = 4+24*n;
                    let mut left = word(data, at)?;
                    at += 4;
                    if left == 0 || left > (data.len()-at)/4 { return None; }
                    while left != 0 {
                        let face = (word(data, at)? as i32).unsigned_abs() as usize;
                        if !(3..=1024).contains(&face) || face >= left { return None; }
                        at += 4;
                        for _ in 0..face {
                            if word(data, at)? >= n { return None; }
                            at += 4;
                        }
                        left -= face + 1;
                    }
                } else if 4+24*n != data.len() || (cmd == 7 && n > 1024) { return None; }
                geometry = true;
            }
            _ => return None,
        }
        pos += len;
    }
    if !geometry || pos != bytes.len() { return None; }
    *curves_left = remaining;
    Some(bytes)
}

#[derive(Clone, Copy)]
struct LeaderStyle {
    ink: u32,
    arrow: f64,
    arrow_block: u64,
    hook_gap: Option<f64>,
}

// ACadRust has already consumed the entity header and layer handle.
// Pass only the legacy TCH body and the resolved DIMSTYLE to the renderer.
fn tch_dimension(
    drawing: &Drawing, handle: u64,
    mut body: acadrust::io::dwg::dwg_stream_readers::merged_reader::DwgMergedReader,
) -> Option<(Vec<u8>, u64)> {
    let bits = usize::try_from(body.main_remaining_bits()).ok()?;
    if !(8..=524288).contains(&bits) || !(16..=79).contains(&body.handle_remaining_bits()) {
        return None;
    }
    let style = body.read_handle();
    if style == 0 || !(0..=7).contains(&body.handle_remaining_bits()) { return None; }
    let mut bytes = body.read_bytes(bits / 8);
    if bits % 8 != 0 {
        let mut tail = 0u8;
        for i in 0..bits % 8 { tail |= u8::from(body.read_bit()) << (7 - i); }
        bytes.push(tail);
    }
    body.check_error().ok()?;
    if bytes.first() != Some(&8) { return None; }
    let reader = &drawing.objects;
    let (tag, mut r) = reader.read_record_at(offset(drawing, style).ok()?).ok()?;
    if tag != OBJ_DIMSTYLE || reader.read_common_non_entity_data(&mut r, tag).common.handle != style {
        return None;
    }
    let d = tables::read_dimstyle(&mut r, reader.version(), reader.dxf_version());
    r.check_error().ok()?;
    if d.dimalt || d.dimtol || d.dimlim || d.dimsah || d.dimlunit != 2 || d.dimpost.len() > 512
        || d.dimpost.contains(char::from(0)) { return None; }
    let font = read_label_style(drawing, d.dimtxsty_handle).ok()??;
    let arrow = d.dimblk_handle.unwrap_or(0);
    if arrow != 0 && (arrow == drawing.model || drawing.blocks.get(&arrow)?.external) { return None; }
    let mut out = Vec::with_capacity(160 + bytes.len());
    for id in [handle, arrow] { out.extend_from_slice(&id.to_le_bytes()); }
    for ink in [d.dimclrd, d.dimclre, d.dimclrt] { out.extend_from_slice(&color(ink).to_le_bytes()); }
    scalars(&mut out, &[d.dimtxt, d.dimasz, d.dimgap, d.dimexo, d.dimexe, d.dimlfac,
        d.dimrnd, d.dimtsz, d.dimscale]).ok()?;
    for v in [d.dimdec, d.dimzin, d.dimtad, i16::from(d.dimse1), i16::from(d.dimse2)] {
        out.extend_from_slice(&v.to_le_bytes());
    }
    for field in [&font.name, &font.font_file, &d.dimpost] {
        out.extend_from_slice(&(field.len() as u16).to_le_bytes());
        out.extend_from_slice(field.as_bytes());
    }
    out.extend_from_slice(&(bits as u32).to_le_bytes());
    out.extend_from_slice(&bytes);
    Some((out, arrow))
}

fn leader_style(drawing: &Drawing, handle: u64) -> Option<LeaderStyle> {
    let reader = &drawing.objects;
    let (kind, mut r) = reader.read_record_at(offset(drawing, handle).ok()?).ok()?;
    if kind != OBJ_DIMSTYLE || reader.read_common_non_entity_data(&mut r, kind).common.handle != handle {
        return None;
    }
    let style = tables::read_dimstyle(&mut r, reader.version(), reader.dxf_version());
    r.check_error().ok()?;
    let scale = if style.dimscale == 0. { 1. } else { style.dimscale };
    Some(LeaderStyle {
        ink: color(style.dimclrd),
        arrow: style.dimasz * scale,
        arrow_block: style.dimldrblk_handle.unwrap_or(0),
        hook_gap: (style.dimtad != 0).then_some(style.dimgap * scale),
    })
}

fn write_leader(out: &mut Vec<u8>, mut data: entities::LeaderData,
                style: Option<LeaderStyle>) -> Result<bool, String> {
    if !(2..=100_000).contains(&data.vertices.len()) || !matches!(data.path_type, 0 | 1)
        || (style.is_none() && data.dimstyle_handle != 0) {
        return Ok(false);
    }
    let style = style.unwrap_or(LeaderStyle {
        ink: 0x01000100, arrow: data.dimasz, arrow_block: 0, hook_gap: Some(data.dimgap),
    });
    let size = if data.arrowhead_on { style.arrow } else { 0. };
    if !(0.0..=1e15).contains(&size) { return Ok(false); }
    if data.annotation_type == 0 && data.text_width > 0. {
        if let Some(gap) = style.hook_gap {
            let sign = if data.hookline_on_x_dir { -1. } else { 1. };
            let end = *data.vertices.last().unwrap();
            data.vertices.push(end + data.horizontal_direction * ((data.text_width + gap) * sign));
        }
    }
    if data.vertices.iter().any(|v| !(v.x.abs() <= 1e15 && v.y.abs() <= 1e15 && v.z.abs() <= 1e15)) {
        return Ok(false);
    }
    if out.len() + 17 + 24 * data.vertices.len() > LIMIT { return Err(TOO_LARGE.into()); }
    out.push(data.path_type as u8);
    out.extend_from_slice(&style.ink.to_le_bytes());
    out.extend_from_slice(&size.to_le_bytes());
    out.extend_from_slice(&(data.vertices.len() as u32).to_le_bytes());
    for vertex in data.vertices { point(out, vertex)?; }
    Ok(true)
}

// Pixel centers are half a pixel inside the image, with Y downwards.
// Preserve all three block-local coordinates until the INSERT is applied.
fn write_mask(out: &mut Vec<u8>, mask: entities::RasterImageData) -> Result<bool, String> {
    use acadrust::types::Vector2;
    let mut uv = mask.clip_boundary_vertices;
    if mask.clip_inverted || !mask.size.y.is_finite() || mask.size.y <= 0. { return Ok(false); }
    match (mask.clip_type, uv.as_slice()) {
        (1, &[a, b]) => uv = vec![a, Vector2::new(b.x, a.y), b, Vector2::new(a.x, b.y)],
        (2, points) if (3..=1024).contains(&points.len()) => (),
        _ => return Ok(false),
    }
    if 2 + uv.len() * 24 > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
    let start = out.len();
    out.extend_from_slice(&(uv.len() as u16).to_le_bytes());
    for v in uv {
        let p = mask.insertion_point + mask.u_vector * (v.x + 0.5)
            + mask.v_vector * (mask.size.y - v.y - 0.5);
        if ![p.x, p.y, p.z].iter().all(|x| x.abs() <= 1e15) {
            out.truncate(start);
            return Ok(false);
        }
        point(out, p)?;
    }
    Ok(true)
}

// Store the style once, followed by block-local stroke positions in vertex order.
fn write_mline(
    drawing: &Drawing,
    record: &mut acadrust::io::dwg::dwg_stream_readers::merged_reader::DwgMergedReader,
    out: &mut Vec<u8>,
) -> Result<bool, String> {
    // Bound nested counts before ACadRust allocates per-vertex parameter lists.
    let mut scan = record.clone();
    scan.read_bit_double();
    scan.read_byte();
    scan.read_3bit_double();
    scan.read_3bit_double();
    let flags = scan.read_bit_short();
    let strokes = scan.read_byte();
    let n = scan.read_bit_short();
    if !(1..=16).contains(&strokes) || flags & !15 != 0 || !(2..=4096).contains(&n) { return Ok(false); }
    for _ in 0..n {
        for _ in 0..3 { scan.read_3bit_double(); }
        for _ in 0..strokes {
            if scan.read_bit_short() != 2 { return Ok(false); }
            scan.read_bit_double();
            if scan.read_bit_double() != 0. || scan.read_bit_short() != 0 { return Ok(false); }
        }
    }
    scan.check_error().map_err(|e| e.to_string())?;
    let data = entities::read_mline(record);
    record.check_error().map_err(|e| e.to_string())?;
    let axis = data.normal;
    let length = axis.x.hypot(axis.y).hypot(axis.z);
    if !length.is_finite() || length <= 1e-12 || data.vertices.len() != n as usize {
        return Ok(false);
    }
    let reader = &drawing.objects;
    let Some(pos) = drawing.scene_offset(data.style_handle) else { return Ok(false); };
    let (tag, mut style) = reader.read_record_at(usize::try_from(pos).map_err(|_| TOO_LARGE)?)
        .map_err(|e| e.to_string())?;
    if tag != OBJ_MLINESTYLE || reader.read_common_non_entity_data(&mut style, tag).common.handle
        != data.style_handle { return Ok(false); }
    let spec = acadrust::io::dwg::dwg_stream_readers::object_reader::objects::read_mlinestyle(
        &mut style, reader.version(), reader.dxf_version(),
    );
    style.check_error().map_err(|e| e.to_string())?;
    // Raw DWG style bits differ from the DXF enum. Bit 1 draws joints, bit 2 fills.
    // Round outer caps use 0x20/0x200. Do not reinterpret inner arcs as outer caps.
    let width = usize::from(strokes);
    if spec.flags & !0x773 != 0 || spec.elements.len() != width
        || spec.elements.iter().any(|e| !e.offset.is_finite())
        || (spec.flags & 2 != 0 && n > 1024) { return Ok(false); }
    let (mut low, mut high) = (0, 0);
    for (j, e) in spec.elements.iter().enumerate() {
        if e.offset < spec.elements[low].offset { low = j; }
        if e.offset > spec.elements[high].offset { high = j; }
    }
    if width > 1 && low == high { return Ok(false); }
    let size = 36 + width * (4 + n as usize * 24);
    if size + 4 > LIMIT - out.len() { return Err(TOO_LARGE.into()); }
    let start = out.len();
    out.extend_from_slice(&(size as u32).to_le_bytes());
    out.extend_from_slice(&n.to_le_bytes());
    out.extend_from_slice(&[strokes, low as u8, high as u8, flags as u8]);
    out.extend_from_slice(&spec.flags.to_le_bytes());
    // MLINE vertices and miters are already in world coordinates. Only the
    // circular caps need the entity plane when projected by the viewer.
    point(out, Vector3::new(axis.x / length, axis.y / length, axis.z / length))?;
    out.extend_from_slice(&color(spec.fill_color).to_le_bytes());
    for element in &spec.elements {
        out.extend_from_slice(&color(element.color).to_le_bytes());
    }
    for vertex in data.vertices {
        if vertex.segments.len() != width { out.truncate(start); return Ok(false); }
        for segment in vertex.segments {
            let [distance, 0.] = segment.parameters.as_slice() else {
                out.truncate(start);
                return Ok(false);
            };
            point(out, vertex.position + vertex.miter * *distance)?;
        }
    }
    Ok(true)
}

// Use the indexed mesh layout from external_mesh, keeping points in block space.
fn write_mesh(
    drawing: &Drawing,
    handle: u64,
    code: i16,
    record: &mut acadrust::io::dwg::dwg_stream_readers::merged_reader::DwgMergedReader,
    out: &mut Vec<u8>,
) -> Result<bool, String> {
    let reader = &drawing.objects;
    let (vertices, faces, grid) = if code == OBJ_POLYLINE_PFACE {
        let (v, f, owned) = entities::read_polyface_mesh(record, reader.version());
        if v < 3 || f < 1 || owned != i32::from(v) + i32::from(f) {
            return Ok(false);
        }
        (v as usize, f as usize, None)
    } else {
        let (flags, smooth, m, n, _, _, owned) = entities::read_polygon_mesh(record, reader.version());
        if flags & !33 != 16 || smooth != 0 || m < 2 || n < 2 || owned != i32::from(m) * i32::from(n) {
            return Ok(false);
        }
        let (m, n) = (m as usize, n as usize);
        let rows = m - usize::from(flags & 1 == 0);
        let cols = n - usize::from(flags & 32 == 0);
        (m * n, rows * cols, Some((m, n, rows, cols)))
    };
    if vertices > 16_384 || faces > 16_384 {
        return Ok(false);
    }
    let bytes = 4 + vertices * 24 + faces * 8;
    if bytes + 4 > LIMIT - out.len() {
        return Err(TOO_LARGE.into());
    }
    out.extend_from_slice(&(bytes as u32).to_le_bytes());
    out.extend_from_slice(&(vertices as u16).to_le_bytes());
    out.extend_from_slice(&(faces as u16).to_le_bytes());
    let vertex_tag = if grid.is_some() { OBJ_VERTEX_MESH } else { OBJ_VERTEX_PFACE };
    let owned = if grid.is_some() { vertices } else { vertices + faces };
    for i in 0..owned {
        let id = record.read_handle();
        let (tag, mut child) = reader.read_record_at(offset(drawing, id)?).map_err(|e| e.to_string())?;
        if tag != if i < vertices { vertex_tag } else { OBJ_VERTEX_PFACE_FACE } {
            return Ok(false);
        }
        let meta = reader.read_common_entity_data(&mut child, tag);
        if meta.common.handle != id || meta.owner_handle != handle {
            return Ok(false);
        }
        if i < vertices {
            point(out, entities::read_vertex3d(&mut child).position)?;
        } else {
            let face = entities::read_pface_face(&mut child);
            let Ok(ids) = crate::external::mesh::indices(
                [face.index1, face.index2, face.index3, face.index4], vertices,
            ) else { return Ok(false); };
            for id in ids {
                out.extend_from_slice(&id.to_le_bytes());
            }
        }
        child.check_error().map_err(|e| e.to_string())?;
    }
    if let Some((m, n, rows, cols)) = grid {
        let id = |r: usize, c: usize| ((r % m) * n + c % n + 1) as u16;
        for r in 0..rows {
            for c in 0..cols {
                for index in [id(r, c), id(r + 1, c), id(r + 1, c + 1), id(r, c + 1)] {
                    out.extend_from_slice(&index.to_le_bytes());
                }
            }
        }
    }
    Ok(true)
}


// Same path and edge layout as ImportedHatch, with type 4 for rational curves.
// Preserve DWG knot order so the renderer can normalize clamped end knots.
fn sampled_hatch(h: &entities::HatchData, display: bool) -> Option<Vec<u8>> {
    use crate::hatch::{edge, include, pattern};
    use acadrust::{entities::HatchPatternLine, types::Vector3};
    let patterned = !h.is_solid;
    if patterned && (h.gradient_enabled || h.pattern_lines.len() > 128) { return None; }
    let mut bounds = [1e8, 1e8, -1e8, -1e8];
    use entities::HatchEdge;
    if h.normal != Vector3::UNIT_Z || !(0..=2).contains(&h.style) { return None; }
    let mut out = Vec::new();
    let put = |out: &mut Vec<u8>, values: &[f64]| {
        if values.iter().any(|v| v.abs() > 1e15) { return None; }
        scalars(out, values).ok()
    };
    put(&mut out, &[h.elevation])?;
    out.extend_from_slice(&[h.style as u8, patterned as u8]);
    out.extend_from_slice(&(h.paths.len() as u16).to_le_bytes());
    let mut samples = 0usize;
    let mut total = h.paths.len().saturating_sub(128) * 8;
    for p in &h.paths {
        let poly = p.flags & 2 != 0;
        let n = if poly { p.polyline_vertices.len() } else { p.edges.len() };
        total += n;
        if p.flags & !63 != 0 || !(1..=4096).contains(&n) || total > 8192 { return None; }
        if p.flags & 32 != 0 {
            // Bound endpoint matching and reserve one join per primitive.
            if poly || !p.polyline_vertices.is_empty() || n > 256 { return None; }
            samples += n;
        }
        out.push(p.flags as u8);
        out.extend_from_slice(&(n as u16).to_le_bytes());
        if poly {
            if !p.polyline_closed || n < 2 || !p.edges.is_empty() { return None; }
            if let [(a, u), (b, v)] = p.polyline_vertices.as_slice() {
                if *u == -*v || u.abs().max(v.abs()) < 1e-10 || (*b - *a).length() <= 1e-8 { return None; }
            }
            for (i, (v, b)) in p.polyline_vertices.iter().enumerate() {
                if patterned {
                    let next = p.polyline_vertices[(i + 1) % n].0;
                    if display && n > 2 && *b == 0. {
                        include(&mut bounds, v.x, v.y).ok()?;
                    } else {
                        edge(&mut bounds, Vector3::new(v.x,v.y,*b), Vector3::new(next.x,next.y,0.)).ok()?;
                    }
                }
                let min = if n == 2 && b.abs() >= 1e-10 { 2. } else { 1. };
                samples += if b.abs() == 1. { 90 } else { (115. * b.abs()).clamp(min,180.) as usize };
                put(&mut out, &[v.x, v.y, *b])?;
            }
        }
        for e in &p.edges {
            match e {
                HatchEdge::Line(l) => {
                    if patterned {
                        include(&mut bounds, l.start.x, l.start.y).ok()?;
                        include(&mut bounds, l.end.x, l.end.y).ok()?;
                    }
                    out.push(1);
                    put(&mut out, &[l.start.x, l.start.y, l.end.x, l.end.y])?;
                    samples += 1;
                }
                HatchEdge::Arc(_) | HatchEdge::Ellipse(_) => {
                    let (tag,c,x,y,r,a,b,ccw) = match e {
                        HatchEdge::Arc(v) if v.radius > 0. =>
                            (2,v.center,v.radius,0.,1.,v.start_angle,v.end_angle,v.ccw),
                        HatchEdge::Ellipse(v) =>
                            (3,v.center,v.major_endpoint.x,v.major_endpoint.y,v.minor_ratio,
                             v.start_angle,v.end_angle,v.ccw),
                        _ => return None,
                    };
                    if r <= 0. || r > 1. || x.hypot(y) > 1e8 || x.hypot(y)*r <= 1e-8
                        || (b-a).abs() > std::f64::consts::TAU { return None; }
                    if patterned {
                        crate::hatch::arc_extent(
                            &mut bounds, c, acadrust::types::Vector2::new(x, y), r, a, b, ccw,
                        ).ok()?;
                    }
                    out.push(tag);
                    put(&mut out,&[c.x,c.y,x,y,r,a,b])?;
                    out.push(ccw as u8);
                    samples += 180;
                }
                HatchEdge::Spline(v) => {
                    let d = v.degree as usize;
                    let n = v.control_points.len();
                    if !(1..=15).contains(&d) || n <= d || n > 4096 || v.knots.len() != n+d+1 {
                        return None;
                    }
                    samples += (n-d)*32;
                    out.extend_from_slice(&[4,d as u8,v.periodic as u8]);
                    out.extend_from_slice(&(n as u16).to_le_bytes());
                    put(&mut out,&v.knots)?;
                    for c in &v.control_points {
                        let w = if v.rational { c.z } else { 1. };
                        if w <= 0. { return None; }
                        // Positive weights keep the spline inside the control hull.
                        if patterned { include(&mut bounds, c.x, c.y).ok()?; }
                        put(&mut out,&[c.x,c.y,w])?;
                    }
                }
            }
            if samples > 65536 { return None; }
        }
    }
    if samples > 65536 { return None; }
    if patterned {
        let lines: Vec<_> = h.pattern_lines.iter().map(|l| HatchPatternLine {
            angle: l.angle, base_point: l.base_point, offset: l.offset, dash_lengths: l.dashes.clone(),
        }).collect();
        let mut work = samples as f64;
        pattern(&mut out, &lines, bounds, &mut work).ok()?;
        if work > 1_000_000. {
            if !display || !work.is_finite() || work > 5_000_000. { return None; }
            out[9] = 3; // Same clipped-span preflight as straight indexed loops.
        }
    }
    Some(out)
}

#[test]
fn trimmed_boundary_requires_the_same_curve() {
    let p = |x, y| Vector3::new(x, y, 1.);
    let a = entities::HatchBoundaryEdgeSpline {
        degree: 2, rational: false, periodic: false,
        knots: vec![0.,0.,0.,1.,1.,1.],
        control_points: vec![p(0.,0.), p(2.,4.), p(4.,0.)],
        fit_points: vec![], start_tangent: Default::default(), end_tangent: Default::default(),
    };
    let mut b = a.clone();
    b.knots[..3].fill(0.5);
    b.control_points = vec![p(2.,2.), p(3.,2.), p(4.,0.)];
    assert!(contains_trim(&a, &b));
    assert!(!contains_trim(&b, &a));
    b.control_points[1].y += 0.00001;
    assert!(!contains_trim(&a, &b));
}

#[test]
fn saved_layer_commands_use_table_slots() {
    let mut data = [80u32, 2, 12, 16, 1, 60, 6, 2].into_iter()
        .flat_map(u32::to_le_bytes).collect::<Vec<_>>();
    for v in [0f64, 0., 0., 1., 2., 3.] { data.extend_from_slice(&v.to_le_bytes()); }
    let slots = [Some(1), Some(0)];
    let validate = |data, layers: &[Option<u32>]| {
        saved_graphics(data, &mut 128, |slot| layers.get(slot).copied().flatten())
    };
    let mapped = validate(data.clone(), &slots).unwrap();
    assert_eq!(&mapped[16..20], &0u32.to_le_bytes());
    assert_eq!(&mapped[20..], &data[20..]);
    assert!(validate(data.clone(), &[Some(1), None]).is_none());
    assert!(validate(data.clone(), &[]).is_none());
    data[20] = 59;
    assert!(validate(data, &slots).is_none());
}

#[test]
fn table_display_block_uses_insert_placement() {
    use acadrust::{
        entities::{Insert, Line, Table},
        tables::BlockRecord,
        types::DxfVersion,
        CadDocument, DwgWriter, EntityType,
    };
    use std::io::Cursor;

    let scene = |as_table: bool| {
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut picture = BlockRecord::new("*T1");
        picture.handle = doc.allocate_handle();
        picture.block_entity_handle = doc.allocate_handle();
        picture.block_end_handle = doc.allocate_handle();
        let owner = picture.handle;
        doc.block_records.add(picture).unwrap();
        let mut line = Line::from_coords(0., 0., 0., 15., 0., 0.);
        line.common.owner_handle = owner;
        doc.add_entity(EntityType::Line(line)).unwrap();
        let anchor = Vector3::new(42., -18., 0.);
        let entity = if as_table {
            let mut table = Table::new(anchor, 1, 1);
            table.block_record_handle = Some(owner);
            EntityType::Table(Box::new(table))
        } else {
            EntityType::Insert(Insert::new("*T1", anchor))
        };
        doc.add_entity(entity).unwrap();
        let bytes = DwgWriter::write_to_vec(&doc).unwrap();
        Drawing::scene_packet(Cursor::new(bytes)).unwrap()
    };
    assert_eq!(scene(true), scene(false));
}
