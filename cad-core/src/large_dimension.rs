//! Selection of dimensions written with a private, contiguous display block.
//! The caller checks model membership. Saving also requires an exact record
//! comparison against the reconstructed add packet and an incoming link check.
use crate::{
    dim_note, foreign::large::text, large_drawing::Drawing,
    large_pen::{editable_layer, indexed_color_word},
};
use acadrust::{
    entities::{AttachmentPoint, MText},
    io::dwg::dwg_stream_readers::{
        merged_reader::DwgMergedReader,
        object_reader::{
            common::{
                OBJ_BLOCK, OBJ_BLOCK_CONTROL, OBJ_BLOCK_HEADER, OBJ_DIMENSION_ALIGNED,
                OBJ_DIMENSION_LINEAR, OBJ_DIMSTYLE, OBJ_ENDBLK, OBJ_LINE, OBJ_MTEXT, OBJ_STYLE,
            },
            entities, tables, EntityCommonData,
        },
    },
    types::{Color, LineWeight, Vector3},
};
use serde_json::{json, Value};

fn record(d: &Drawing, id: u64, expected: i16) -> Option<DwgMergedReader> {
    let offset = usize::try_from(d.objects.offset_for(id)?).ok()?;
    let (tag, reader) = d.objects.read_record_at(offset).ok()?;
    (tag == expected).then_some(reader)
}

fn appearance(d: &Drawing, m: &EntityCommonData, id: u64, layer: u64, color: u8) -> bool {
    m.common.handle == id && m.layer_handle == layer && !m.invisible
        && m.color == Color::Index(color) && m.color_word == indexed_color_word(&d.objects, color)
        && m.line_weight == LineWeight::W0_25.to_dwg_index()
        && !m.has_graphic && !m.has_ds_data && m.reactors.is_empty()
        && m.xdictionary_handle.is_none() && m.linetype_flags == 0 && m.linetype_scale == 1.
        && m.material_flags == 0 && m.plotstyle_flags == 0 && m.shadow_flags == 0
        && m.full_visual_style_handle.is_none() && m.face_visual_style_handle.is_none()
        && m.edge_visual_style_handle.is_none()
}

struct Picture<'a> {
    drawing: &'a Drawing,
    layer: u64,
    block: u64,
    color: u8,
}

impl Picture<'_> {
    fn member(&self, index: u64, tag: i16) -> Option<DwgMergedReader> {
        let id = self.block + index;
        let mut r = record(self.drawing, id, tag)?;
        let m = self.drawing.objects.read_common_entity_data(&mut r, tag);
        r.check_error().ok()?;
        (m.entity_mode == 0 && m.owner_handle == self.block && m.common.eed_raw.is_empty()
            && appearance(self.drawing, &m, id, self.layer, self.color)).then_some(r)
    }

    fn ownership(&self) -> Option<()> {
        let d = self.drawing;
        let o = &d.objects;
        let block = self.block;
        // R2000 stores only endpoints in the header. Drawing validated the full chain.
        let members = &d.blocks.get(&block)?.members;
        let mut r = record(d, block, OBJ_BLOCK_HEADER)?;
        let m = o.read_common_non_entity_data(&mut r, OBJ_BLOCK_HEADER);
        let header = tables::read_block_header(&mut r, o.version());
        r.check_error().ok()?;
        if m.common.handle != block || m.owner_handle == 0 || !m.common.eed_raw.is_empty()
            || !m.reactors.is_empty() || m.xdictionary_handle.is_some() || m.has_ds_data
            || header.name != "*D" || !header.anonymous || header.has_attributes
            || header.is_xref || header.is_xref_overlay || !header.xref_path.is_empty()
            || header.base_point != Vector3::ZERO || !header.insert_handles.is_empty()
            || header.block_entity_handle != block + 1 || header.endblk_handle != block + 6
            || !members.iter().copied().eq(block + 2..block + 6)
        {
            return None;
        }

        // Only the marker stores the ordinal. The block header stores bare *D.
        let mut r = record(d, m.owner_handle, OBJ_BLOCK_CONTROL)?;
        let control = o.read_common_non_entity_data(&mut r, OBJ_BLOCK_CONTROL);
        let table = tables::read_block_control(&mut r);
        r.check_error().ok()?;
        if control.common.handle != m.owner_handle || table.model_space_handle != d.model {
            return None;
        }
        let ordinal = table.entry_handles.iter().position(|&h| h == block)?;
        let mut begin = self.member(1, OBJ_BLOCK)?;
        let name = begin.read_variable_text();
        begin.check_error().ok()?;
        self.member(6, OBJ_ENDBLK)?;
        (name == format!("*D{ordinal}")).then_some(())
    }

    fn label(&self) -> Option<entities::MTextData> {
        let d = self.drawing;
        let o = &d.objects;
        let mut r = self.member(5, OBJ_MTEXT)?;
        let label = entities::read_mtext(&mut r, o.version(), o.dxf_version());
        r.check_error().ok()?;
        let mut r = record(d, label.style_handle, OBJ_STYLE)?;
        let m = o.read_common_non_entity_data(&mut r, OBJ_STYLE);
        let style = tables::read_text_style(&mut r, o.version());
        r.check_error().ok()?;
        (label.style_handle != 0 && m.common.handle == label.style_handle
            && d.style_control != 0 && m.owner_handle == d.style_control
            && style.name.eq_ignore_ascii_case("Standard") && !style.is_shape_file
            && !style.is_vertical && !style.xref_dependent).then_some(label)
    }

    fn verify(&self, g: &dim_note::Geometry, label: entities::MTextData) -> Option<()> {
        for (i, (start, end)) in g.lines.iter().enumerate() {
            let mut r = self.member(2 + i as u64, OBJ_LINE)?;
            let line = entities::read_line(&mut r, self.drawing.objects.version());
            r.check_error().ok()?;
            if line.start != *start || line.end != *end || line.thickness != 0.
                || line.normal != Vector3::UNIT_Z {
                return None;
            }
        }
        let mut expected = MText::with_value(format!("{:.2}", g.value), g.mid);
        expected.height = label.height;
        expected.attachment_point = AttachmentPoint::MiddleCenter;
        expected.rectangle_width = g.value.max(12. * label.height);
        expected.rectangle_height = Some(0.);
        expected.extents_width = expected.rectangle_width;
        // The writer checks the source header's TEXTSIZE on reconstruction.
        expected.extents_height = label.extents_height;
        expected.dwg_x_direction = Some(g.label_axis());
        let style = label.style_handle;
        text::verify(label, &expected, style).ok()
    }
}

fn decode(d: &Drawing, model: u64, tag: i16, mut r: DwgMergedReader) -> Option<(Value, Vec<u8>, u64)> {
    let o = &d.objects;
    let m = o.read_common_entity_data(&mut r, tag);
    let Color::Index(color) = m.color else { return None };
    let [(app, overrides)] = m.common.eed_raw.as_slice() else { return None };
    if m.entity_mode != 2 || m.layer_handle == 0 || !appearance(d, &m, model, m.layer_handle, color)
        || !crate::line_change::palette(i32::from(color)) || Some(*app) != d.acad_app {
        return None;
    }
    let (kind, a, b, loc, rotation, extension, base) = match tag {
        OBJ_DIMENSION_LINEAR => {
            let v = entities::read_dimension_linear(&mut r, o.version(), o.dxf_version());
            (3, v.first_point, v.second_point, v.definition_point, v.rotation, v.ext_line_rotation, v.common)
        }
        OBJ_DIMENSION_ALIGNED => {
            let v = entities::read_dimension_aligned(&mut r, o.version(), o.dxf_version());
            (4, v.first_point, v.second_point, v.definition_point, 0., v.ext_line_rotation, v.common)
        }
        _ => return None,
    };
    r.check_error().ok()?;
    if base.block_handle != model + 1 || base.dimstyle_handle == 0 || extension != 0.
        || base.normal != Vector3::UNIT_Z || base.ins_scale != Vector3::new(1., 1., 1.)
        || base.ins_rotation != 0. || base.insertion_point.x != 0. || base.insertion_point.y != 0.
        || base.text_rotation != 0. || base.horizontal_direction != 0. || !base.text.is_empty()
        || base.flags_byte != 2 || base.flip_arrow1 || base.flip_arrow2 || base.unknown_bit {
        return None;
    }
    let mut style = record(d, base.dimstyle_handle, OBJ_DIMSTYLE)?;
    if o.read_common_non_entity_data(&mut style, OBJ_DIMSTYLE).common.handle != base.dimstyle_handle {
        return None;
    }
    style.check_error().ok()?;
    let picture = Picture { drawing: d, layer: m.layer_handle, block: base.block_handle, color };
    let label = picture.label()?;
    let height = label.height;
    let g = dim_note::geometry(kind, a, b, loc, height).ok()?;
    let expected = if o.dxf_version() < acadrust::types::DxfVersion::AC1021 {
        dim_note::legacy_dstyle(d.code_page, height)
    } else {
        dim_note::dstyle(height)
    };
    if *overrides != expected || rotation != g.rotation
        || base.actual_measurement != g.value || base.text_middle_point != g.mid {
        return None;
    }
    picture.ownership()?;
    picture.verify(&g, label)?;

    let row = json!({
        "handle": format!("{model:X}"), "layerHandle": m.layer_handle.to_string(),
        "color": color, "kind": kind, "height": height, "closed": 0,
        "points": [[a.x, a.y], [b.x, b.y]], "dimensionPoint": [loc.x, loc.y]
    });
    // Debug formatting round-trips f64 values and keeps extreme exponents compact.
    let body = format!("{kind} 0 {height:?} 3 {:?} {:?} {:?} {:?} {:?} {:?}\n",
        a.x, a.y, b.x, b.y, loc.x, loc.y);
    let mut packet = vec![0; 9];
    packet.push(color);
    packet.extend_from_slice(body.as_bytes());
    Some((row, packet, m.layer_handle))
}

pub(crate) fn candidate(d: &Drawing, model: u64) -> Result<Option<(Value, Vec<u8>, u64)>, String> {
    if model == 0 || model >= i64::MAX as u64 - 9 {
        return Ok(None);
    }
    let o = &d.objects;
    let offset = o.offset_for(model).ok_or("Missing dimension")? as usize;
    let tag = o.type_code_at(offset).map_err(|e| e.to_string())?;
    if !matches!(tag, OBJ_DIMENSION_LINEAR | OBJ_DIMENSION_ALIGNED) {
        return Ok(None);
    }
    let (_, r) = o.read_record_at(offset).map_err(|e| e.to_string())?;
    let item = decode(d, model, tag, r);
    if let Some((_,_,layer)) = &item {
        if editable_layer(d, *layer)?.is_none() {return Ok(None);}
    }
    Ok(item)
}
