//! Recover private coordinate schedules from the block directory. The writer
//! separately verifies original bytes and all incoming references before a save.
use crate::{
    foreign::large::text, large_drawing::Drawing, large_note,
    large_pen::{scene_layer_editable, indexed_color_word},
    table_note::{row_color, COL}, table_packet::cell_value, Result,
};
use acadrust::{
    entities::MText,
    io::dwg::dwg_stream_readers::{
        merged_reader::DwgMergedReader,
        object_reader::{
            common::{OBJ_BLOCK, OBJ_BLOCK_CONTROL, OBJ_BLOCK_HEADER, OBJ_ENDBLK, OBJ_INSERT,
                OBJ_LINE, OBJ_MTEXT},
            entities, tables,
        },
    },
    types::{Color, LineWeight, Vector3},
};
use serde_json::{json, Value};

const LIMIT: usize = 16 << 20;
type Candidate = (Value, Vec<u8>, u64, u64);

fn members(d: &Drawing) -> Result<&[u64]> {
    d.blocks.get(&d.model)
        .filter(|block| !block.external)
        .map(|block| block.members.as_slice())
        .ok_or_else(|| "Invalid model".into())
}

fn offset(d: &Drawing, id: u64) -> Result<usize> {
    // The display packet can split handles between the dense and sparse directories.
    d.scene_offset(id)
        .and_then(|at| usize::try_from(at).ok())
        .ok_or_else(|| "Missing schedule record".into())
}

fn read(d: &Drawing, id: u64) -> Result<(i16, DwgMergedReader)> {
    d.objects.read_record_at(offset(d, id)?).map_err(|e| e.to_string())
}

fn entity(d: &Drawing, id: u64, kind: i16, owner: u64, layer: Option<u64>) -> Result<Option<(u8, DwgMergedReader, u64)>> {
    let (tag, mut r) = read(d, id)?;
    if tag != kind { return Ok(None); }
    let m = d.objects.read_common_entity_data(&mut r, tag);
    r.check_error().map_err(|e| e.to_string())?;
    let Color::Index(color) = m.color else { return Ok(None) };
    let mode = if owner == 0 { 2 } else { 0 };
    if m.common.handle != id || m.layer_handle == 0 || layer.is_some_and(|id| id != m.layer_handle)
        || m.entity_mode != mode || m.owner_handle != owner
        || m.invisible || m.has_graphic || m.has_ds_data || !m.common.eed_raw.is_empty()
        || !m.reactors.is_empty() || m.xdictionary_handle.is_some()
        || m.linetype_flags != 0 || m.linetype_scale != 1. || m.material_flags != 0
        || m.plotstyle_flags != 0 || m.shadow_flags != 0 || m.color_book_handle.is_some()
        || m.full_visual_style_handle.is_some() || m.face_visual_style_handle.is_some()
        || m.edge_visual_style_handle.is_some() || m.color_word != indexed_color_word(&d.objects, color)
        || m.line_weight != LineWeight::W0_25.to_dwg_index()
    {
        return Ok(None);
    }
    Ok(Some((color, r, m.layer_handle)))
}

fn definition(d: &Drawing, model: u64, block: u64, color: u8, layer: u64) -> Result<Option<usize>> {
    let Some(entry) = d.blocks.get(&block) else { return Ok(None) };
    let count = entry.members.len();
    if !entry.schedule || entry.external || !(13..=1286).contains(&count)
        || block == 0 || block > i64::MAX as u64 - count as u64 - 2
    {
        return Ok(None);
    }
    // Only the private definition is contiguous. A resized table keeps its INSERT.
    let end = block + count as u64 + 2;
    if (block..=end).contains(&model) || !entry.members.iter().copied().eq(block + 2..end) {
        return Ok(None);
    }
    let (tag, mut r) = read(d, block)?;
    if tag != OBJ_BLOCK_HEADER { return Ok(None); }
    let meta = d.objects.read_common_non_entity_data(&mut r, tag);
    let b = tables::read_block_header(&mut r, d.objects.version());
    r.check_error().map_err(|e| e.to_string())?;
    let cols = if b.name == format!("OCC_XYZ_{block}") {
        4
    } else if b.name == format!("OCC_XY_{block}") {
        3
    } else {
        return Ok(None);
    };
    if meta.common.handle != block || d.block_control == 0 || meta.owner_handle != d.block_control
        || meta.has_ds_data || !meta.common.eed_raw.is_empty()
        || !meta.reactors.is_empty() || meta.xdictionary_handle.is_some()
        || b.anonymous || b.has_attributes || b.is_xref || b.is_xref_overlay
        || !b.xref_path.is_empty() || b.base_point != Vector3::ZERO || b.layout_handle.unwrap_or(0) != 0
        || b.block_entity_handle != block + 1 || b.endblk_handle != end
        || (d.objects.dxf_version() != acadrust::types::DxfVersion::AC1015 && b.entity_handles != entry.members)
        || b.insert_handles != [model]
    {
        return Ok(None);
    }
    let (tag, mut control) = read(d, d.block_control)?;
    if tag != OBJ_BLOCK_CONTROL
        || d.objects.read_common_non_entity_data(&mut control, tag).common.handle != d.block_control
    {
        return Ok(None);
    }
    let table = tables::read_block_control(&mut control);
    control.check_error().map_err(|e| e.to_string())?;
    if table.model_space_handle != d.model
        || table.entry_handles.iter().filter(|&&h| h == block).count() != 1
    {
        return Ok(None);
    }
    let Some((ink, mut marker, _)) = entity(d, block + 1, OBJ_BLOCK, block, Some(layer))? else { return Ok(None) };
    let name = marker.read_variable_text();
    marker.check_error().map_err(|e| e.to_string())?;
    if name != b.name || ink != color
        || !matches!(entity(d, end, OBJ_ENDBLK, block, Some(layer))?, Some((c, _, _)) if c == color)
    {
        return Ok(None);
    }
    Ok(Some(cols))
}

struct Schedule {
    layer: u64,
    block: u64,
    color: u8,
    rows: usize,
    cols: usize,
    height: f64,
    style: u64,
    extents_height: f64,
}

impl Schedule {
    fn grid(&self, d: &Drawing, ids: &[u64]) -> Result<bool> {
        let h = self.height;
        for (k, &id) in ids.iter().enumerate() {
            let Some((ink, mut r, _)) = entity(d, id, OBJ_LINE, self.block, Some(self.layer))? else { return Ok(false) };
            let line = entities::read_line(&mut r, d.objects.version());
            r.check_error().map_err(|e| e.to_string())?;
            let (start, end) = if k <= self.cols {
                let x = COL[k] * h;
                (Vector3::new(x, 0., 0.), Vector3::new(x, -(self.rows as f64) * 2.5 * h, 0.))
            } else {
                let y = -((k - self.cols - 1) as f64) * 2.5 * h;
                (Vector3::new(0., y, 0.), Vector3::new(COL[self.cols] * h, y, 0.))
            };
            if ink != self.color || line.start != start || line.end != end
                || line.thickness != 0. || line.normal != Vector3::UNIT_Z
            {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn cell(&self, d: &Drawing, id: u64, row: usize, col: usize) -> Result<Option<String>> {
        let Some((ink, mut r, _)) = entity(d, id, OBJ_MTEXT, self.block, Some(self.layer))? else { return Ok(None) };
        let t = entities::read_mtext(&mut r, d.objects.version(), d.objects.dxf_version());
        r.check_error().map_err(|e| e.to_string())?;
        let color = if col == 0 && row > 0 { row_color(row - 1) } else { self.color };
        if ink != color || t.value == "-0.0000" || !cell_value(row, col, &t.value) {
            return Ok(None);
        }
        let h = self.height;
        let point = Vector3::new((COL[col] + 0.6) * h, -(row as f64 * 2.5 + 0.6) * h, 0.);
        let mut expected = MText::with_value(t.value.clone(), point);
        expected.dwg_x_direction = Some(Vector3::UNIT_X);
        expected.height = h;
        expected.rectangle_width = (COL[col + 1] - COL[col] - 1.) * h;
        expected.rectangle_height = Some(0.);
        expected.extents_width = expected.rectangle_width;
        expected.extents_height = self.extents_height;
        if text::verify(t, &expected, self.style).is_err() {
            return Ok(None);
        }
        Ok(Some(expected.value))
    }

    fn recover(&self, d: &Drawing, model: u64, origin: Vector3, cells: &[u64]) -> Result<Option<Candidate>> {
        let (x, y, h) = (origin.x, origin.y, self.height);
        let xyz = u8::from(self.cols == 4);
        let mut points = vec![vec![x, y]];
        // Geometry uses round-trip f64 text. Coordinates exist only as stored
        // four-decimal labels. Keep missing Z distinct from a numeric zero.
        let mut body = format!("7 {xyz} {h} {} {x} {y}", self.rows);
        let mut zs = Vec::new();
        for (row, ids) in cells.chunks_exact(self.cols).enumerate() {
            let mut point = Vec::new();
            for (col, &id) in ids.iter().enumerate() {
                let Some(value) = self.cell(d, id, row, col)? else { return Ok(None) };
                if row == 0 || col == 0 { continue; }
                if value != "-" {
                    point.push(value.parse::<f64>().map_err(|e| e.to_string())?);
                }
                if col == 3 {
                    zs.push(value);
                } else {
                    body.push(' ');
                    body.push_str(&value);
                }
            }
            if row > 0 { points.push(point); }
        }
        body.push('\n');
        body.push_str(&zs.join(" "));
        let mut packet = vec![0; 9];
        packet.push(self.color);
        packet.extend_from_slice(body.as_bytes());
        let row = json!({
            "handle": format!("{model:X}"), "layerHandle": self.layer.to_string(), "color": self.color, "kind": 7,
            "height": h, "closed": xyz, "points": points
        });
        Ok(Some((row, packet, self.block, self.layer)))
    }
}

pub(crate) fn read_member(d: &Drawing, model: u64) -> Result<Option<Candidate>> {
    if model == 0 || model > i64::MAX as u64 { return Ok(None); }
    let Some((color, mut r, layer)) = entity(d, model, OBJ_INSERT, 0, None)? else { return Ok(None) };
    let o = &d.objects;
    let i = entities::read_insert(&mut r, o.version());
    r.check_error().map_err(|e| e.to_string())?;
    let block = i.block_handle;
    if i.has_attribs || i.insert_point.z != 0. || i.normal != Vector3::UNIT_Z
        || [i.x_scale, i.y_scale, i.z_scale, i.rotation] != [1., 1., 1., 0.]
        || !crate::line_change::palette(i32::from(color))
    {
        return Ok(None);
    }
    let Some(cols) = definition(d, model, block, color, layer)? else { return Ok(None) };
    if !scene_layer_editable(d, layer)? { return Ok(None); }
    let ids = &d.blocks[&block].members;
    let rows = (ids.len() - cols - 2) / (cols + 1);
    let grid = cols + rows + 2;
    if !(2..=256).contains(&rows) || grid + cols * rows != ids.len() {
        return Ok(None);
    }
    let Some((_, mut r, _)) = entity(d, ids[grid], OBJ_MTEXT, block, Some(layer))? else { return Ok(None) };
    let first = entities::read_mtext(&mut r, o.version(), o.dxf_version());
    r.check_error().map_err(|e| e.to_string())?;
    let height = first.height;
    let width = COL[cols] * height;
    let depth = rows as f64 * 2.5 * height;
    let p = i.insert_point;
    if !(height > 0. && width <= 1e8 && depth <= 1e8 && p.x.abs() <= 1e8 && p.y.abs() <= 1e8
        && p.x + width <= 1e8 && p.y - depth >= -1e8 && first.extents_height.is_finite())
        || !large_note::standard(d, first.style_handle)?
    {
        return Ok(None);
    }
    let schedule = Schedule {
        block, layer, color, rows, cols, height,
        style: first.style_handle, extents_height: first.extents_height,
    };
    if !schedule.grid(d, &ids[..grid])? {
        return Ok(None);
    }
    schedule.recover(d, model, p, &ids[grid..])
}

pub(crate) fn candidate(d: &Drawing, model: u64) -> Result<Option<Candidate>> {
    if members(d)?.iter().filter(|&&id| id == model).count() != 1
    {
        return Ok(None);
    }
    read_member(d, model)
}

pub fn catalog(d: &Drawing) -> Result<Vec<u8>> {
    let mut out = vec![b'['];
    for &id in members(d)?.iter().rev() {
        let tag = d.objects.type_code_at(offset(d, id)?).map_err(|e| e.to_string())?;
        if tag != OBJ_INSERT { continue; }
        let Some((row, _, _, _)) = read_member(d, id)? else { continue };
        if out.len() > 1 { out.push(b','); }
        serde_json::to_writer(&mut out, &row).map_err(|e| e.to_string())?;
        if out.len() >= LIMIT {
            return Err("Schedule catalog limit exceeded".into());
        }
    }
    out.push(b']');
    Ok(out)
}
