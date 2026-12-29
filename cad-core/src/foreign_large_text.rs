//! Build note records with the same layout and escaping as the document writer.
use super::*;
use acadrust::io::dwg::dwg_stream_readers::object_reader::common::{OBJ_STYLE, OBJ_STYLE_CONTROL};

pub(super) fn additions(payload: &[u8]) -> Result<Vec<EntityType>> {
    let mut scratch = CadDocument::with_version(DxfVersion::AC1032);
    crate::box_note::append_to(&mut scratch, payload)?;
    Ok(scratch.model_space_entities().cloned().collect())
}

fn standard_style(o: &DwgObjectReader, src: &[u8], map: &Map, control: u64) -> Result<Handle> {
    let (data, hb) = version_frame(o.dxf_version(), src, *map.get(&control).ok_or("Missing STYLE control")?)?;
    let (tag, mut r) = o.read_raw_record(data, hb)?;
    if tag != OBJ_STYLE_CONTROL || o.read_common_non_entity_data(&mut r, tag).common.handle != control {
        return Err("Invalid STYLE control".into());
    }
    let table = tables::read_table_control(&mut r);
    r.check_error()?;
    if table.entry_handles.len() > 16384 {
        return Err("Excessive STYLE count".into());
    }
    let mut found = None;
    for h in table.entry_handles {
        let (data, hb) = version_frame(o.dxf_version(), src, *map.get(&h).ok_or("Missing STYLE entry")?)?;
        let (tag, mut r) = o.read_raw_record(data, hb)?;
        if tag != OBJ_STYLE {
            return Err("Wrong STYLE record type".into());
        }
        let meta = o.read_common_non_entity_data(&mut r, tag);
        if meta.common.handle != h || meta.owner_handle != control {
            return Err("Invalid STYLE identity or owner".into());
        }
        let style = tables::read_text_style(&mut r, o.version());
        r.check_error()?;
        if !style.name.eq_ignore_ascii_case("Standard") {
            continue;
        }
        if style.is_shape_file || style.is_vertical || style.xref_dependent {
            return Err("Unsupported Standard text style".into());
        }
        if found.replace(Handle::new(h)).is_some() {
            return Err("Ambiguous Standard text style".into());
        }
    }
    found.ok_or_else(|| "Missing Standard text style".into())
}

pub(super) fn prepare(
    doc: &mut CadDocument,
    additions: &mut [EntityType],
    o: &DwgObjectReader,
    src: &[u8],
    map: &Map,
    control: u64,
) -> Result<()> {
    // The writer resolves MTEXT by name in the donor. Only the resulting
    // hard pointer is copied into the source, never the donor's font table.
    let handle = standard_style(o, src, map, control)?;
    let style = doc.text_styles.get_mut("Standard").ok_or("Missing donor Standard style")?;
    style.handle = handle;
    doc.header.current_text_style_handle = handle;
    for item in additions {
        if let EntityType::MText(text) = item {
            text.style.clone_from(&style.name);
        }
    }
    Ok(())
}

pub(crate) fn verify(
    text: entities::MTextData,
    expected: &acadrust::entities::MText,
    style: u64,
) -> Result<()> {
    if text.value != expected.value
        || text.style_handle != style
        || text.insertion_point != expected.insertion_point
        || text.normal != expected.normal
        || Some(text.x_direction) != expected.dwg_x_direction
        || text.height != expected.height
        || text.rectangle_width != expected.rectangle_width
        || Some(text.rectangle_height) != expected.rectangle_height
        || text.extents_width != expected.extents_width
        || text.extents_height != expected.extents_height
        || text.attachment_point != expected.attachment_point as i16
        || text.drawing_direction != expected.drawing_direction as i16
        || text.linespacing_style != expected.line_spacing_style as i16
        || text.linespacing_factor != expected.line_spacing_factor
        || text.background_flags != expected.background_fill_flags
        || text.frame_fill_properties != expected.frame_fill_properties
        || text.is_annotative != expected.is_annotative
        || text.column_type != 0
        || text.unknown_bit
    {
        return Err("MTEXT content or layout changed on reopen".into());
    }
    Ok(())
}
