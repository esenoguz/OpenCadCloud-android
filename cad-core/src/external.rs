//! Conservative read-only import. A rejected document goes to the full viewer.
//! No import result grants write access or enters the verified export registry.
use super::{read_outcome, simple_plan::layers, Result};
use acadrust::{
    types::{DxfVersion, Transparency, Vector3},
    EntityType,
};
use std::collections::HashSet;

#[path = "external_mesh.rs"]
pub(crate) mod mesh;
#[path = "external_scene.rs"]
mod scene;
#[path = "saved_curves.rs"]
pub(crate) mod saved_curves;

const SMALL_INPUT: usize = 512 * 1024;
// Keep directory and geometry checks independent of the editor's byte limit.
pub(super) const SURVEY_THRESHOLD: usize = 2 * 1024 * 1024;
pub(super) const IMPORT_LIMIT: usize = 4 * 1024 * 1024;
pub(super) const VIEW_LIMIT: usize = crate::LIMIT;
const MAX_FEATURES: usize = 4096;
pub(super) const MAX_MEMBERS: usize = 8192;
pub(super) const MAX_DIRECT_RECORDS: usize = MAX_MEMBERS + 1024;

const SKIP: &str = "Use compatibility reader";
// Require a known, faithful mapping for both readers and writers.
// Unknown indexes otherwise silently select the 1252 fallback.
pub(crate) fn legacy_page(page: u16) -> bool {
    acadrust::io::dxf::code_page::dwg_code_page_is_known(page)
        && acadrust::io::dxf::code_page::encoding_from_dwg_code_page(page).is_faithful()
}

#[cfg_attr(test, track_caller)]
fn accept(condition: bool) -> Result<()> {
    if condition {
        Ok(())
    } else {
        #[cfg(test)]
        eprintln!("Rejected at {}", std::panic::Location::caller());
        Err(SKIP.into())
    }
}

#[cfg(test)]
pub(super) fn encode(bytes: &[u8]) -> Result<Vec<u8>> {
    display_packet(bytes).map(|(packet, _)| packet)
}

// Slots shared with CompactEditBudget. The first selects indexed catalogs
// and edits globally. The others describe new items only, never mutations.
pub(super) fn display_packet(bytes: &[u8]) -> Result<(Vec<u8>, Option<[i32; 7]>)> {
    accept(bytes.len() <= VIEW_LIMIT)?;
    let (doc, packet, records) = validate(bytes, false)?;
    let budget = if bytes.len() <= IMPORT_LIMIT
        && matches!(doc.version, DxfVersion::AC1024 | DxfVersion::AC1027 | DxfVersion::AC1032)
    {
        edit_budget(&doc, records)
    } else {
        None
    };
    Ok((packet, budget))
}

fn edit_budget(doc: &acadrust::CadDocument, records: usize) -> Option<[i32; 7]> {
    use super::foreign::{MAX_RECORDS, NAME};
    let blocks = doc.block_records.len();
    let slots = 130usize.saturating_sub(blocks);
    let members = MAX_MEMBERS.saturating_sub(doc.entity_count());
    let room = |name: &str, limit: usize| {
        let layer = usize::from(doc.layers.get(name).is_none());
        if doc.layers.len() + layer > 64 { return 0; }
        limit.saturating_sub(records + layer).min(members)
    };
    let direct = if blocks > 2 { MAX_RECORDS } else { MAX_DIRECT_RECORDS };
    let pen = room(NAME, direct);
    let text = room(crate::box_note::LAYER, direct);
    let clouds = slots.min(room(crate::cloud_note::LAYER, MAX_RECORDS) / 6);
    let dimension = slots > 0 && room(crate::dim_note::LAYER, MAX_RECORDS) >= 8;
    let table = if slots > 0 { room(crate::table_note::LAYER, MAX_RECORDS) } else { 0 };
    // Invert table_note::record_count, including the heading row.
    let rows = |cols: usize| table.saturating_sub(cols + 6) / (cols + 1);
    // A private cloud needs a definition slot. Do not disable the anonymous
    // geometry cache solely because no file can hold 256 private definitions.
    if pen >= 256 && text >= 512 && clouds >= 128 && dimension && rows(4) >= 256 {
        return None;
    }
    Some([i32::from(blocks > 2 && pen == 0), pen as i32, text as i32, clouds as i32,
          i32::from(dimension), rows(3) as i32, rows(4) as i32])
}

// Reading a restricted drawing layer never implies permission to edit it.
pub(super) fn is_legacy(bytes: &[u8]) -> bool {
    matches!(bytes.get(..6), Some(b"AC1015" | b"AC1018" | b"AC1021"))
}

pub(super) fn annotation_input(bytes: &[u8]) -> Result<(acadrust::CadDocument, usize)> {
    if is_legacy(bytes) { line_input(bytes) } else { drawing_input(bytes) }
}

pub(super) fn annotation_document(bytes: &[u8]) -> Result<acadrust::CadDocument> {
    annotation_input(bytes).map(|(doc, _)| doc)
}

#[cfg(test)]
pub(super) fn drawing_document(bytes: &[u8]) -> Result<acadrust::CadDocument> {
    drawing_input(bytes).map(|(doc, _)| doc)
}

pub(super) fn drawing_input(bytes: &[u8]) -> Result<(acadrust::CadDocument, usize)> {
    let (doc, records) = edit_input(bytes)?;
    accept(!has_preview(&doc))?;
    Ok((doc, records))
}

pub(super) fn has_preview(doc: &acadrust::CadDocument) -> bool {
    doc.model_space_entities().any(|e| e.common().graphic_data.is_some())
}

pub(super) fn line_document(bytes: &[u8]) -> Result<acadrust::CadDocument> {
    line_input(bytes).map(|(doc, _)| doc)
}

pub(super) fn line_input(bytes: &[u8]) -> Result<(acadrust::CadDocument, usize)> {
    let legacy = is_legacy(bytes);
    let (doc, records) = if legacy {
        accept(bytes.len() <= IMPORT_LIMIT)?;
        let (doc, _, records) = validate(bytes, true)?;
        super::foreign::check_model(&doc)?;
        (doc, records)
    } else { edit_input(bytes)? };
    if legacy { accept(!has_preview(&doc))?; }
    if has_preview(&doc) {
        accept(doc.model_space_entities().all(|e| match e {
            EntityType::Ray(_) => e.common().graphic_data.is_some(),
            EntityType::Line(l) => l.common.layer == crate::foreign::NAME
                || (l.common.layer == "0" && l.common.color == acadrust::Color::ByLayer),
            _ => false,
        }))?;
    }
    Ok((doc, records))
}

fn edit_input(bytes: &[u8]) -> Result<(acadrust::CadDocument, usize)> {
    accept(matches!(bytes.get(..6), Some(b"AC1032" | b"AC1027" | b"AC1024")))?;
    accept(bytes.len() <= IMPORT_LIMIT)?;
    let (doc, _, records) = validate(bytes, true)?;
    super::foreign::check_model(&doc)?;
    Ok((doc, records))
}

// Bound the handle map before constructing the document. Drop all preflight
// buffers before the full reader performs its own strict record checks.
fn check_large_directory(bytes: &[u8]) -> Result<usize> {
    use acadrust::io::dwg::dwg_stream_readers::handle_reader::read_handles;
    use acadrust::DwgReader;
    use std::io::Cursor;
    let minimum = if bytes.len() > SURVEY_THRESHOLD { SURVEY_THRESHOLD } else { SMALL_INPUT };
    if bytes.starts_with(b"AC1015") {
        return crate::foreign::preflight_r2000(bytes, minimum).map_err(|err| err.to_string());
    }
    let mut reader = DwgReader::from_stream(Cursor::new(bytes));
    reader.options.max_section_bytes = Some(1024 * 1024);
    reader.options.max_decompressed_bytes = Some(2 * 1024 * 1024);
    let header = reader.read_file_header().map_err(|_| SKIP)?;
    accept(header.security_type == 0 && header.vba_project_addr == 0)?;
    if matches!(bytes.get(..6), Some(b"AC1012" | b"AC1014")) {
        // R13/R14 use absolute record offsets, not the R2004 page map.
        let section = |name: &str| -> Result<std::ops::Range<usize>> {
            let &(start, length) = header.section_locators.get(name).ok_or(SKIP)?;
            let start = usize::try_from(start).map_err(|_| SKIP)?;
            let end = start.checked_add(usize::try_from(length).map_err(|_| SKIP)?).ok_or(SKIP)?;
            accept(start >= 25 && end <= bytes.len())?;
            Ok(start..end)
        };
        let records = section("AcDb:AcDbObjects")?;
        let index = section("AcDb:Handles")?;
        accept(records.len() > minimum && records.end <= index.start && index.len() <= 64 * 1024)?;
        let handles = read_handles(&bytes[index]).map_err(|_| SKIP)?;
        accept((1..=MAX_DIRECT_RECORDS).contains(&handles.len()) && !handles.contains_key(&0))?;
        accept(handles.values().all(|&offset| usize::try_from(offset).is_ok_and(|pos| records.contains(&pos))))?;
        return Ok(handles.len());
    }
    let mut remaining = 8 * 1024 * 1024usize;
    let mut names = HashSet::new();
    let mut objects = 0;
    for section in &header.section_descriptors {
        accept(names.insert(section.name.as_str()) && section.encrypted == 0)?;
        let size = usize::try_from(section.compressed_size).map_err(|_| SKIP)?;
        remaining = remaining.checked_sub(size).ok_or(SKIP)?;
        match section.name.as_str() {
            "AcDb:AcDbObjects" => objects = size,
            "AcDb:Handles" => accept(size <= 64 * 1024)?,
            _ => (),
        }
    }
    // A large preview or trailing padding alone does not qualify a file.
    accept(objects > minimum && names.contains("AcDb:Handles"))?;
    let data = reader.get_section_buffer("AcDb:Handles", &header).map_err(|_| SKIP)?;
    accept(data.len() <= 64 * 1024)?;
    let handles = read_handles(&data).map_err(|_| SKIP)?;
    // Allow table and dictionary records in addition to the entity budget.
    accept((1..=MAX_DIRECT_RECORDS).contains(&handles.len()))?;
    accept(handles.values().all(|&offset| offset >= 0 && (offset as usize) < objects))?;
    Ok(handles.len())
}

// A sheet-only definition is not a model placement. Prove its complete usage
// before subtracting it from model traversal and empty-model accounting.
fn sheet_definitions(
    doc: &acadrust::CadDocument, editing: bool,
) -> Result<(HashSet<acadrust::types::Handle>, usize)> {
    let paper = doc.block_records.get("*Paper_Space").ok_or(SKIP)?;
    let mut references = std::collections::HashMap::<_, HashSet<_>>::new();
    for &id in &paper.entity_handles {
        let Some(EntityType::Insert(i)) = doc.get_entity(id) else { continue };
        let b = doc.block_records.get(&i.block_name).ok_or(SKIP)?;
        accept(b.name == i.block_name && !b.name.starts_with('*') && !b.name.contains('|')
            && !b.flags.anonymous && !b.flags.is_xref && !b.flags.is_xref_overlay
            && !b.flags.is_external && !b.flags.is_xref_unloaded && b.xref_path.is_empty()
            && !b.entity_handles.is_empty() && !b.block_entity_handle.is_null()
            && !b.block_end_handle.is_null() && i.seqend_handle.is_some() == i.has_attributes()
            && i.attributes.len() <= 128 && i.common.xdictionary_handle.is_none()
            && i.view_rep_handle.is_none() && i.row_count == 1 && i.column_count == 1
            && doc.extension_dictionary_handle(id).is_none()
            && references.entry(b.handle).or_default().insert(id))?;
    }
    if references.is_empty() { return Ok((HashSet::new(), 0)); }
    for item in doc.entities() {
        let EntityType::Insert(i) = item else { continue };
        let b = doc.block_records.get(&i.block_name).ok_or(SKIP)?;
        if let Some(ids) = references.get(&b.handle) {
            accept(i.common.owner_handle == paper.handle && ids.contains(&i.common.handle))?;
        }
    }
    let mut members = 0;
    for b in doc.block_records.iter() {
        let Some(ids) = references.get(&b.handle) else { continue };
        // ACadSharp omits the entire reverse list for sheet-only INSERTs.
        // Every forward reference was checked above. Reject partial or foreign backlinks.
        accept(doc.extension_dictionary_handle(b.handle).is_none())?;
        if !b.insert_handles.is_empty() {
            accept(b.insert_handles.len() == ids.len()
                && b.insert_handles.iter().copied().collect::<HashSet<_>>() == *ids)?;
        }
        let mut tags = std::collections::HashMap::new();
        for &id in &b.entity_handles {
            let item = doc.get_entity(id).ok_or(SKIP)?;
            let c = item.common();
            if let EntityType::AttributeDefinition(a) = item {
                crate::label::attribute(item)?;
                accept(tags.len() < 128 && tags.insert(a.tag.to_uppercase(), (id, a.flags.constant)).is_none())?;
            }
            accept(matches!(item, EntityType::Line(_) | EntityType::Text(_) |
                EntityType::MText(_) | EntityType::LwPolyline(_) | EntityType::AttributeDefinition(_))
                && c.owner_handle == b.handle && !crate::import_style::annotation_layer(&c.layer)
                && doc.layers.get(&c.layer).is_some_and(|l| Some(l.handle) == c.layer_handle))?;
            if editing {
                accept(c.graphic_data.is_none() && c.reactors.is_empty() && c.extended_data.is_empty()
                    && c.extended_data.raw_dwg_eed.is_empty() && doc.extension_dictionary_handle(id).is_none())?;
            }
        }
        // Each placement owns its own values. Constant definitions need no child.
        let required = tags.values().filter(|(_, constant)| !constant).count();
        for &id in ids {
            let Some(EntityType::Insert(i)) = doc.get_entity(id) else { return Err(SKIP.into()) };
            let mut supplied = HashSet::new();
            let mut present = 0;
            for a in &i.attributes {
                let c = &a.common;
                crate::label::attribute(&EntityType::AttributeEntity(a.clone()))?;
                let tag = a.tag.to_uppercase();
                let (definition, constant) = *tags.get(&tag).ok_or(SKIP)?;
                accept(a.attdef_handle.is_null() || a.attdef_handle == definition)?;
                accept(supplied.insert(tag) && c.owner_handle == id
                    && !crate::import_style::annotation_layer(&c.layer)
                    && doc.layers.get(&c.layer).is_some_and(|l| Some(l.handle) == c.layer_handle))?;
                if !constant { present += 1; }
                if editing {
                    accept(c.graphic_data.is_none() && c.reactors.is_empty() && c.extended_data.is_empty()
                        && c.extended_data.raw_dwg_eed.is_empty() && c.xdictionary_handle.is_none()
                        && doc.extension_dictionary_handle(c.handle).is_none())?;
                }
            }
            accept(present == required)?;
        }
        members += b.entity_handles.len();
    }
    Ok((references.into_keys().collect(), members))
}

fn validate(bytes: &[u8], editing: bool) -> Result<(acadrust::CadDocument, Vec<u8>, usize)> {
    validate_with_budget(bytes, editing, VIEW_LIMIT)
}

// Only a descriptor-backed, read-only legacy import supplies a larger allowance.
pub(super) fn legacy_display(bytes: &[u8], allowance: usize) -> Result<Vec<u8>> {
    accept(matches!(bytes.get(..6), Some(b"AC1006" | b"AC1009" | b"AC1012" | b"AC1014")))?;
    Ok(validate_with_budget(bytes, false, allowance)?.1)
}

fn validate_with_budget(bytes: &[u8], editing: bool, allowance: usize)
    -> Result<(acadrust::CadDocument, Vec<u8>, usize)> {
    accept(bytes.len() <= allowance)?;
    let version = match bytes.get(..6) {
        Some(b"AC1032") => DxfVersion::AC1032,
        Some(b"AC1027") => DxfVersion::AC1027,
        Some(b"AC1024") => DxfVersion::AC1024,
        Some(b"AC1021") => DxfVersion::AC1021,
        Some(b"AC1006" | b"AC1009") if !editing => DxfVersion::AC1009,
        Some(b"AC1012" | b"AC1014") if !editing => {
            accept(bytes.len() >= 21 && legacy_page(u16::from_le_bytes([bytes[19], bytes[20]])))?;
            if bytes.starts_with(b"AC1012") { DxfVersion::AC1012 } else { DxfVersion::AC1014 }
        }
        // Pre-Unicode TEXT and layer names depend on the file's declared
        // code page. Reject an unknown encoding before reading labels.
        Some(b"AC1018" | b"AC1015") => {
            accept(bytes.len() >= 21 && legacy_page(u16::from_le_bytes([bytes[19], bytes[20]])))?;
            if bytes.starts_with(b"AC1018") {
                DxfVersion::AC1018
            } else {
                DxfVersion::AC1015
            }
        }
        _ => return Err(SKIP.into()),
    };
    let read = if version <= DxfVersion::AC1014 && bytes.len() > SMALL_INPUT {
        // R10-R12 store byte-aligned records without the R13 handle directory.
        let expected = if version == DxfVersion::AC1009 { None }
            else { Some(check_large_directory(bytes)?) };
        let outcome = super::read_sections(bytes, allowance, allowance.saturating_mul(2))?;
        if let Some(count) = expected { accept(outcome.stats.source_records == count)?; }
        outcome
    } else if bytes.len() > SMALL_INPUT {
        accept(bytes.len() <= VIEW_LIMIT)?;
        let records = check_large_directory(bytes)?;
        let outcome = super::bounded_read(bytes, 8 * 1024 * 1024, 12 * 1024 * 1024)?;
        accept(outcome.stats.source_records == records)?;
        outcome
    } else {
        read_outcome(bytes)?
    };
    let s = read.stats;
    accept(
        s.ignored_source_records == 0
            && s.diagnostics.is_empty()
            && s.decoded_source_records
                .checked_add(s.consumed_source_records)
                == Some(s.source_records),
    )?;
    let doc = read.document;
    accept(
        doc.version == version
            && doc
                .layers
                .get(&doc.header.current_layer_name)
                .is_some_and(|l| l.handle == doc.header.current_layer_handle)
            && (2..=130).contains(&doc.block_records.len())
            && doc.layers.len() <= 64,
    )?;
    if version <= DxfVersion::AC1018 {
        // A decoder replacement would change a label or a layer's identity.
        accept(doc.layers.iter().all(|layer| !layer.name.contains(char::REPLACEMENT_CHARACTER)))?;
        accept(doc.entities().all(|entity| match entity {
            EntityType::Text(t) => !t.value.contains(char::REPLACEMENT_CHARACTER),
            EntityType::MText(t) => !t.value.contains(char::REPLACEMENT_CHARACTER),
            _ => true,
        }))?;
    }
    let model = doc.block_records.get("*Model_Space").ok_or(SKIP)?;
    let count = model.entity_handles.len();
    // The viewer renders model space. Account for the paper layout viewport
    // explicitly rather than accepting an unexplained extra record.
    let paper = doc.block_records.get("*Paper_Space").ok_or(SKIP)?;
    // Sheet frames and labels must never affect model extents or snapping.
    // Keep sheet entities outside every model edit catalog, including after the last erase.
    let (sheet_blocks, sheet_members) = sheet_definitions(&doc, editing)?;
    let mut viewports = 0;
    for &id in &paper.entity_handles {
        let item = doc.get_entity(id).ok_or(SKIP)?;
        accept(item.common().owner_handle == paper.handle)?;
        match item {
            EntityType::Viewport(v) => {
                // A viewport clip can depend on geometry outside this layout.
                if editing {
                    accept(v.clip_boundary_handle.is_null() && !v.status.non_rectangular_clipping)?;
                }
                viewports += 1;
                if viewports == 1 { continue; }
            }
            EntityType::Line(_) | EntityType::Text(_) | EntityType::MText(_) |
            EntityType::LwPolyline(_) | EntityType::Insert(_) => (),
            _ => return Err(SKIP.into()),
        }
        if editing {
            let c = item.common();
            let layer = doc.layers.get(&c.layer).ok_or(SKIP)?;
            // The preservation writer retains the paper records in their
            // original object section for every qualified edit version.
            accept(!crate::import_style::annotation_layer(&c.layer)
                && c.layer_handle == Some(layer.handle)
                && c.graphic_data.is_none()
                && c.reactors.is_empty()
                && c.extended_data.is_empty()
                && c.extended_data.raw_dwg_eed.is_empty()
                && doc.extension_dictionary_handle(id).is_none())?;
        }
    }
    let total: usize = doc
        .block_records
        .iter()
        .map(|b| b.entity_handles.len())
        .sum();
    accept(
        (count > 0 || (doc.block_records.len() == 2 + sheet_blocks.len()
            && total == paper.entity_handles.len() + sheet_members
            && matches!(version, DxfVersion::AC1024 | DxfVersion::AC1027 | DxfVersion::AC1032)))
            && total <= MAX_MEMBERS
            && total == s.output_entities
            && total == doc.entity_count(),
    )?;
    let units = u32::try_from(doc.header.insertion_units).map_err(|_| SKIP)?;
    accept(units <= 24)?;
    let mut styled = count == 0 || doc.header.current_layer_name != "0";
    let mut names = Vec::new();
    let mut seen = HashSet::new();
    let mut folded = HashSet::new();
    let drawing = doc
        .layers
        .iter()
        .any(|l| crate::import_style::annotation_layer(&l.name));
    // A verified text and frame pair shares one record. All other dense
    // primitives are direct, continuous and one-to-one.
    // Keep the expansion budget separate from the number of DWG handles.
    let mut dense_boxes = 0;
    let mut dense_text_bytes = 0;
    let mut dense_bytes = 0;
    let mut dense_segments = 0;
    let mut view_path_budget = 196_608usize;
    let mut spline_budget = scene::SPLINE_POINTS;
    // Even a model just below the scene threshold can exceed the ordinary
    // writer record budget once tables and dictionaries are counted.
    let dense = count > MAX_FEATURES || (editing && s.source_records > super::foreign::MAX_RECORDS);
    if dense {
        accept(s.source_records <= MAX_DIRECT_RECORDS && doc.block_records.len() == 2)?;
        accept(doc.layers.iter().all(|l| {
            !crate::import_style::annotation_layer(&l.name)
                || l.name == crate::foreign::NAME
                || l.name == crate::box_note::LAYER
        }))?;
    }
    if drawing {
        accept(matches!(version, DxfVersion::AC1015 | DxfVersion::AC1018 | DxfVersion::AC1021 | DxfVersion::AC1024 | DxfVersion::AC1027 | DxfVersion::AC1032))?;
        // check_model validates the complete layer set and every private block.
        super::foreign::check_model(&doc)?;
        styled = true;
    }
    for layer in doc.layers.iter() {
        let name = layer.name.as_str();
        let reuse = drawing && crate::import_style::annotation_layer(name);
        accept(
            folded.insert(name.to_lowercase())
                && name.encode_utf16().count() <= 128
                && (reuse || !name.to_ascii_lowercase().starts_with("opencadcloud"))
                && layer.transparency == Transparency::OPAQUE
                && layer.color_name.is_none()
                && seen.insert(layer.handle),
        )?;
        styled |= !name.is_ascii() || !layer.is_visible() || layer.is_locked();
        styled |= crate::import_style::layer(layer)? != [1, 7, 0, 0, 0, 31];
        if reuse {
            accept(
                layer.is_visible()
                    && !layer.is_locked()
                    && !layer.flags.xref_dependent
                    && !layer.handle.is_null()
                    && layer.line_type.eq_ignore_ascii_case("Continuous")
                    && layer.color == acadrust::types::Color::from_index(1)
                    && layer.line_weight == acadrust::types::LineWeight::W1_00,
            )?;
        }
        names.push(name);
    }
    accept(names.contains(&"0"))?;
    for block in doc.block_records.iter() {
        accept(!block.handle.is_null() && seen.insert(block.handle))?;
        if (drawing || sheet_blocks.contains(&block.handle)) && block.handle != model.handle && block.handle != paper.handle {
            accept(seen.insert(block.block_entity_handle) && seen.insert(block.block_end_handle))?;
        }
        for &id in &block.entity_handles {
            let item = doc.get_entity(id).ok_or(SKIP)?;
            let c = item.common();
            // A descriptor-written table lives on the current layer. Flattening
            // its INSERT loses the edit slot and can show both old and new
            // positions during a move. The indexed reader verifies every cell
            // before granting an editable slot. A name alone grants nothing.
            if !editing && block.handle == model.handle && c.layer == doc.header.current_layer_name
                && c.layer != crate::table_note::LAYER
                && matches!(version, DxfVersion::AC1024 | DxfVersion::AC1027 | DxfVersion::AC1032)
            {
                if let EntityType::Insert(insert) = item {
                    if let Some(suffix) = insert.block_name.strip_prefix("OCC_XY_")
                        .or_else(|| insert.block_name.strip_prefix("OCC_XYZ_"))
                    {
                        let definition = doc.block_records.get(&insert.block_name).ok_or(SKIP)?;
                        if suffix == definition.handle.value().to_string()
                            && (13..=1286).contains(&definition.entity_handles.len())
                            && definition.entity_handles.iter().enumerate().all(|(i, h)|
                                definition.handle.value().checked_add(i as u64 + 2) == Some(h.value()))
                        {
                            return Err(SKIP.into());
                        }
                    }
                }
            }
            // PLINEGEN only changes how a dash pattern crosses vertices.
            // Ordinary blocks may inherit layer 0. Scene::visit also checks
            // the resolved layer at each placement before emitting geometry.
            if block.handle != paper.handle && !sheet_blocks.contains(&block.handle)
                && matches!(item, EntityType::LwPolyline(p) if p.plinegen) {
                accept((block.handle == model.handle || !block.name.starts_with('*'))
                    && !crate::import_style::annotation_layer(&c.layer)
                    && (c.linetype.is_empty() || c.linetype.eq_ignore_ascii_case("Continuous"))
                    && (!editing || c.linetype_handle.is_none())
                    && doc.layers.get(&c.layer).ok_or(SKIP)?.line_type.eq_ignore_ascii_case("Continuous"))?;
            }
            // The reader folds ATTRIB, VERTEX and SEQEND children into the parent.
            // Count their persistent handles separately from model members.
            let mut child = |h: acadrust::types::Handle| {
                accept(!h.is_null() && h.value() < doc.header.handle_seed && seen.insert(h))
            };
            match item {
                EntityType::Insert(i) if i.has_attributes() => {
                    accept(i.attributes.len() <= 128)?;
                    child(i.seqend_handle.ok_or(SKIP)?)?;
                    for a in &i.attributes {
                        child(a.common.handle)?;
                        accept(a.common.owner_handle == id)?;
                        if block.handle != paper.handle {
                            styled |= crate::import_style::entity(&EntityType::AttributeEntity(a.clone()))?
                                != [0, 0, 0, 0, 0, 29];
                        }
                    }
                }
                EntityType::Polyline2D(p) => {
                    accept((2..=4096).contains(&p.vertices.len()))?;
                    child(p.seqend_handle.ok_or(SKIP)?)?;
                    for v in &p.vertices { child(v.handle)?; }
                }
                EntityType::PolyfaceMesh(p) => {
                    mesh::dimensions(item)?;
                    child(p.seqend_handle.ok_or(SKIP)?)?;
                    for sub in p.vertices.iter().map(|v| &v.common).chain(p.faces.iter().map(|f| &f.common)) {
                        accept(sub.owner_handle == id)?;
                        child(sub.handle)?;
                    }
                }
                EntityType::PolygonMesh(p) => {
                    mesh::dimensions(item)?;
                    child(p.seqend_handle.ok_or(SKIP)?)?;
                    for v in &p.vertices {
                        accept(v.common.owner_handle == id)?;
                        child(v.common.handle)?;
                    }
                }
                EntityType::Polyline3D(p) => {
                    accept((2..=4096).contains(&p.vertices.len()))?;
                    child(p.seqend_handle.ok_or(SKIP)?)?;
                    for v in &p.vertices { child(v.handle)?; }
                }
                _ => (),
            }
            // Only direct planar RAY records have a qualified preservation
            // cycle. Scene::batch still checks every preview command.
            if editing && c.graphic_data.is_some() {
                let EntityType::Ray(ray) = item else { return Err(SKIP.into()) };
                let p = ray.base_point;
                let d = ray.direction;
                accept(block.handle == model.handle && !crate::import_style::annotation_layer(&c.layer)
                    && p.x.abs() <= 1e15 && p.y.abs() <= 1e15 && p.z == 0. && d.z == 0.
                    && (d.x * d.x + d.y * d.y - 1.).abs() < 1e-10)?;
            }
            if bytes.len() > SURVEY_THRESHOLD && !dense && block.handle == model.handle {
                if let EntityType::LwPolyline(path) = item {
                    let (_, cost) = crate::polyline::dense_cost(path)?;
                    view_path_budget = view_path_budget.checked_sub(cost).ok_or(SKIP)?;
                }
            }
            if dense && block.handle == model.handle {
                accept(c.linetype.is_empty() || c.linetype.eq_ignore_ascii_case("Continuous"))?;
                // Mirror SimplePlan::checkDense before allocating the scene packet.
                let (payload, segments) = match item {
                    EntityType::MText(text) if c.layer == crate::box_note::LAYER => {
                        dense_boxes += 1;
                        dense_text_bytes += text.value.len();
                        accept(dense_boxes <= 256 && dense_text_bytes <= 8192)?;
                        // Tag 12 owns the four frame edges. Scene::batch checks
                        // the adjacent frame and consumes its separate handle.
                        (8 + 1 + 5 * 8 + 2 + text.value.len(), 4)
                    }
                    EntityType::LwPolyline(_) if c.layer == crate::box_note::LAYER => (0, 0),
                    EntityType::Line(_) => (6 * 8, 1),
                    EntityType::Circle(_) => (4 * 8, crate::curve::segments(item)?),
                    EntityType::Arc(_) => (6 * 8, crate::curve::segments(item)?),
                    EntityType::Ellipse(_) => (8 * 8, crate::curve::segments(item)?),
                    EntityType::Point(_) => (5 * 8, 32),
                    EntityType::Spline(s) => {
                        let (degree, points) = scene::spline_layout(s)?;
                        let n = points.len();
                        spline_budget = spline_budget.checked_sub(n).ok_or(SKIP)?;
                        let extra = if degree == 0 { 4 } else { n + degree + 1 };
                        (3 + 24 * n + 8 * extra, 32 * (n - degree.max(1)))
                    }
                    EntityType::Polyline2D(p) => crate::polyline::dense_cost(&crate::polyline::legacy(p)?)?,
                    EntityType::Polyline3D(p) => (3 + 24 * p.vertices.len(), p.vertices.len()),
                    EntityType::PolyfaceMesh(_) | EntityType::PolygonMesh(_) => {
                        let (vertices, faces) = mesh::dimensions(item)?;
                        (4 + 24 * vertices + 8 * faces, 4 * faces)
                    }
                    EntityType::Face3D(_) => (12 * 8, 4),
                    EntityType::Solid(_) => (9 * 8, 4),
                    EntityType::LwPolyline(path) if crate::pen::valid(&doc, path) => {
                        let n = path.vertices.len();
                        accept((2..=256).contains(&n))?;
                        // Handle, color, weight, count, then XY and two full widths.
                        // Allow a centerline, two strip triangles and a bevel per edge.
                        (12 + 32 * n, 4 * (n - 1))
                    }
                    EntityType::LwPolyline(path) => crate::polyline::dense_cost(path)?,
                    _ => return Err(SKIP.into()),
                };
                dense_segments += segments;
                accept(dense_segments <= 65_536)?;
                if payload != 0 {
                    dense_bytes += 17 + payload; // source handle, tag, layer, geometry
                }
                accept(dense_bytes <= crate::LIMIT)?;
            }
            if block.handle != paper.handle {
                let style = crate::import_style::entity(item)?;
                styled |= style != [0, 0, 0, 0, 0, 29];
            }
            accept(
                !id.is_null()
                    && seen.insert(id)
                    && id == c.handle
                    && c.owner_handle == block.handle,
            )?;
        }
    }
    let mut out = b"OCR1".to_vec();
    out.extend_from_slice(&units.to_le_bytes());
    out.extend_from_slice(&doc.header.current_layer_handle.value().to_le_bytes());
    if styled {
        // The native empty-view fallback consults the source extents when
        // every populated layer starts hidden. Preserve usable values only.
        let low = doc.header.model_space_extents_min;
        let high = doc.header.model_space_extents_max;
        let extents = [low.x, low.y, high.x, high.y];
        let usable = low.x <= high.x && low.y <= high.y && extents.iter().all(|x| x.abs() <= 1e15);
        for value in if usable { extents } else { [0.; 4] } {
            out.extend_from_slice(&value.to_le_bytes());
        }
    }
    layers(&mut out, &doc, &names, styled, drawing)?;
    let mut scene = scene::Scene::default();
    scene.styled = styled;
    scene.dense = dense;
    scene.display_only = !editing;
    scene.sheet_blocks = sheet_blocks.len();
    scene.batch(&doc, &doc)?;
    accept(scene.source_count() + paper.entity_handles.len() + sheet_members == total)?;
    if dense {
        let records = count - dense_boxes;
        if styled {
            dense_bytes += records * 6;
        }
        accept(scene.count as usize == records && scene.data.len() == dense_bytes)?;
    }
    if count == 0 {
        accept(scene.bounds.is_none() && scene.count == 0 && scene.data.is_empty()
            && !scene.paths && scene.clips.is_empty())?;
    } else {
        accept(scene.bounds.is_some())?;
    }
    if scene.paths {
        out[3] = b'2';
    }
    if !scene.clips.is_empty() {
        out[..4].copy_from_slice(b"OCR3");
        out.extend_from_slice(&(scene.clips.len() as u32).to_le_bytes());
        for clip in scene.clips {
            out.extend_from_slice(&clip);
        }
    }
    // OCS retains the OCR placement version and adds a six-byte style after
    // each layer name and leaf identity. It is always a read-only packet.
    if styled {
        out[2] = b'S';
    }
    // VPT1 precedes the entity count. Defer camera selection until the native
    // viewer has applied layer overrides and measured the rendered geometry.
    let mut active = false;
    for v in doc.vports.iter() {
        accept(v.view_direction == Vector3::UNIT_Z && v.view_twist == 0.)?;
        if !v.name.starts_with('*') {
            continue;
        }
        // Table iteration cannot disambiguate multiple active viewports.
        accept(!active && v.view_height > 1e-10 && v.aspect_ratio.is_finite() && v.aspect_ratio > 0.)?;
        active = true;
        let half_span = v.view_height * v.aspect_ratio.max(1.) / 2.;
        let x = v.view_center.x + v.view_target.x;
        let y = v.view_center.y + v.view_target.y;
        accept(x.abs() <= 1e15 && y.abs() <= 1e15 && half_span <= 1e15)?;
        out.extend_from_slice(b"VPT1");
        for value in [x, y, half_span] {
            out.extend_from_slice(&value.to_le_bytes());
        }
    }
    // Only a completely accounted, explicitly empty model can request a blank canvas.
    if count == 0 { out.extend_from_slice(b"EMP1"); }
    out.extend_from_slice(&scene.count.to_le_bytes());
    accept(out.len().saturating_add(scene.data.len()) <= crate::LIMIT)?;
    out.extend_from_slice(&scene.data);
    Ok((doc, out, s.source_records))
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::{
        entities::{Circle, Line},
        tables::Layer,
        types::Color,
        DwgWriter,
    };

    #[test]
    #[ignore = "check.ps1 supplies two sheet inserts"]
    fn paper_title_links() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let mut doc = line_document(&std::fs::read(root.join("paper-title.dwg")).unwrap()).unwrap();
        let links: Vec<_> = doc.entities().filter_map(|item| match item {
            EntityType::Insert(i) => Some(i.common.handle),
            _ => None,
        }).collect();
        assert_eq!(links.len(), 2);
        doc.block_records.get_mut("SheetTitle").unwrap().insert_handles = links.clone();
        assert_eq!(sheet_definitions(&doc, true).unwrap().1, 4);
        doc.block_records.get_mut("SheetTitle").unwrap().insert_handles.pop();
        assert!(sheet_definitions(&doc, true).is_err());
        doc.block_records.get_mut("SheetTitle").unwrap().insert_handles.clear();
        doc.add_entity(EntityType::Insert(acadrust::entities::Insert::new(
            "SheetTitle", Vector3::default(),
        ))).unwrap();
        doc.block_records.get_mut("SheetTitle").unwrap().insert_handles.clear();
        assert!(sheet_definitions(&doc, false).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies closed and periodic splines"]
    fn spline_seam_rejects_broken_wraps() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let bytes = std::fs::read(root.join("loop-splines.dwg")).unwrap();
        let doc = read_outcome(&bytes).unwrap().document;
        let mut kinds = [false; 2];
        for e in doc.model_space_entities() {
            let EntityType::Spline(s) = e else { continue };
            assert!(s.flags.closed && scene::spline_layout(s).is_ok());
            kinds[usize::from(s.flags.periodic)] = true;
            let mut broken = s.clone();
            broken.control_points.last_mut().unwrap().x += 1.;
            assert!(scene::spline_layout(&broken).is_err());
            if s.flags.periodic {
                let mut broken = s.clone();
                broken.knots[0] -= 0.5;
                assert!(scene::spline_layout(&broken).is_err());
                let mut broken = s.clone();
                broken.weights = vec![1.; s.control_points.len()];
                broken.weights[0] = 2.;
                assert!(scene::spline_layout(&broken).is_err());
            }
        }
        assert_eq!(kinds, [true, true]);
    }

    #[test]
    #[ignore = "check.ps1 supplies saved graphics"]
    fn saved_preview_opaque_is_read_only() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for name in ["proxy-valid"] {
            let bytes = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
            let packet = encode(&bytes).unwrap_or_else(|e| panic!("{name}: {e}"));
            assert!(packet.starts_with(b"OCR1") || packet.starts_with(b"OCS1"));
            assert!(line_document(&bytes).is_err());
            assert!(crate::foreign::line(&bytes, [1., 2., 3., 4.], 7).is_err());
            let doc = crate::read(&bytes).unwrap();
            let id = doc.model_space_entities().find(|e| matches!(e, EntityType::Line(_)))
                .unwrap().common().handle.value();
            assert!(crate::foreign::change(&bytes, id, Some(([1., 2., 3., 4.], 3))).is_err());
            assert!(crate::foreign::change(&bytes, id, None).is_err());
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies planar SOLID faces"]
    fn trace_retains_elevation_without_solid_strokes() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let input = std::fs::read(root.join("solids.dwg")).unwrap();
        let mut doc = read_outcome(&input).unwrap().document;
        let model = doc.block_records.get("*Model_Space").unwrap();
        let id = *model.entity_handles.last().unwrap();
        let Some(EntityType::Solid(face)) = doc.get_entity_mut(id) else {
            panic!("expected a planar quadrilateral");
        };
        face.is_trace = true;
        let packet = encode(&DwgWriter::write_to_vec(&doc).unwrap()).unwrap();
        let mut expected = Vec::new();
        crate::simple_plan::record(
            &mut expected,
            17,
            doc.layers.get("Frame").unwrap().handle.value(),
            &[3., 60., 10., 105., 15., 65., 40., 95., 50.],
        )
        .unwrap();
        assert!(packet.ends_with(&expected));
        for thickness in [2., -2.] {
            let Some(EntityType::Solid(face)) = doc.get_entity_mut(id) else {
                unreachable!();
            };
            face.thickness = thickness;
            let bytes = DwgWriter::write_to_vec(&doc).unwrap();
            assert!(encode(&bytes).unwrap().ends_with(&expected));
            assert!(validate(&bytes, true).is_err());
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies a survey above the original edit limit"]
    fn survey_geometry() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let bytes = std::fs::read(root.join("survey-view.dwg")).unwrap();
        assert!((SURVEY_THRESHOLD + 1..=IMPORT_LIMIT).contains(&bytes.len()));
        let mut oversized = bytes.clone();
        oversized.resize(IMPORT_LIMIT + 1, 0);
        assert!(line_document(&oversized).is_err());
        let packet = encode(&bytes).unwrap();
        let start = packet.len() - 1600 * (36 + 108 * 40);
        assert_eq!(&packet[start - 4..start], &1600u32.to_le_bytes());
        for (i, path) in packet[start..].chunks_exact(36 + 108 * 40).enumerate() {
            assert_eq!(&path[34..36], &108u16.to_le_bytes());
            assert_eq!(&path[36..44], &((i % 40 * 4) as f64).to_le_bytes());
            assert_eq!(&path[44..52], &((i / 40 * 4) as f64).to_le_bytes());
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies large external drawings"]
    fn large_direct_import() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let paths = std::fs::read(root.join("large-paths.dwg")).unwrap();
        let excess = std::fs::read(root.join("large-records.dwg")).unwrap();
        for data in [&paths, &excess] {
            assert!(data.len() > SMALL_INPUT && data.len() <= IMPORT_LIMIT);
        }
        assert!(drawing_document(&paths).is_ok());
        assert!(drawing_document(&excess).is_err());
        assert!(check_large_directory(&excess).is_err());
        let packet = encode(&paths).unwrap();
        assert_eq!(&packet[..4], b"OCR1");
        let start = packet.len() - 4225 * 516;
        assert_eq!(&packet[start - 4..start], &4225u32.to_le_bytes());
        for (index, path) in packet[start..].chunks_exact(516).enumerate() {
            assert_eq!(path[8], 10);
            assert_eq!(&path[34..36], &12u16.to_le_bytes());
            let x = (index % 65 * 4) as f64;
            let y = (index / 65 * 4) as f64;
            assert_eq!(&path[36..44], &x.to_le_bytes());
            assert_eq!(&path[44..52], &y.to_le_bytes());
        }
        let mut oversized = paths;
        oversized.resize(SURVEY_THRESHOLD + 1, 0);
        assert!(encode(&oversized).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies dense polyline drawings"]
    fn dense_polyline_import() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let source = std::fs::read(root.join("dense-poly.dwg")).unwrap();
        let packet = encode(&source).unwrap();
        assert_eq!(&packet[..4], b"OCS1");
        // Two guide lines, four reference polylines and a 65 x 65 grid.
        let grid = packet.len() - 4225 * (42 + 4 * 40);
        let start = grid - 2 * 71 - 4 * 42 - (4 + 3 + 3 + 2) * 40;
        assert_eq!(&packet[start - 4..start], &4231u32.to_le_bytes());
        for (index, path) in packet[grid..].chunks_exact(202).enumerate() {
            assert_eq!(path[14], 10);
            assert_eq!(path[31], 1);
            assert_eq!(&path[40..42], &4u16.to_le_bytes());
            let last = &path[42 + 3 * 40..];
            let (bulge, width): (f64, f64) = if index < 179 {
                (if index % 2 == 0 { 1. } else { -1. }, 0.3)
            } else {
                (0., 0.)
            };
            assert_eq!(&last[16..24], &bulge.to_le_bytes());
            assert_eq!(&last[24..32], &width.to_le_bytes());
            assert_eq!(&last[32..40], &width.to_le_bytes());
        }
        assert!(drawing_document(&source).is_ok());
        let excess = std::fs::read(root.join("dense-poly-excess.dwg")).unwrap();
        assert!(encode(&excess).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies independent line grids"]
    fn dense_line_import() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let read = |name: &str| std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
        let source = read("dense");
        let packet = encode(&source).unwrap();
        assert_eq!(&packet[..4], b"OCR1");
        let start = packet.len() - 8100 * 65;
        assert_eq!(&packet[start - 4..start], &8100u32.to_le_bytes());
        let mut handles = HashSet::new();
        for (i, line) in packet[start..].chunks_exact(65).enumerate() {
            assert!(handles.insert(&line[..8]));
            assert_eq!(line[8], 1);
            let x = (3 * (i % 90)) as f64;
            let y = (3 * (i / 90)) as f64;
            for (bytes, value) in line[17..].chunks_exact(8).zip([x, y, 0., x + 2., y + 1., 0.]) {
                assert_eq!(bytes, value.to_le_bytes());
            }
        }
        assert!(drawing_document(&source).is_ok());
        let styled = encode(&read("dense-layers")).unwrap();
        assert_eq!(&styled[..4], b"OCS1");
        let rows = &styled[styled.len() - 8100 * 71..];
        let base = &rows[15..23];
        let detail = &rows[90 * 71 + 15..90 * 71 + 23];
        assert_ne!(base, detail);
        for (i, line) in rows.chunks_exact(71).enumerate() {
            assert_eq!(line[14], 1);
            assert_eq!(&line[15..23], if (i / 90) % 2 == 0 { base } else { detail });
        }
        let mixed = encode(&read("dense-mixed")).unwrap();
        assert_eq!(mixed.len(), packet.len() + 49);
        assert_eq!(mixed[mixed.len() - 49 + 8], 2);

        let curves = read("dense-curves");
        let geometry = encode(&curves).unwrap();
        assert_eq!(&geometry[..4], b"OCS1");
        let mut tail = &geometry[styled.len()..];
        for (kind, size) in [(2, 55), (8, 71), (9, 87), (11, 63)] {
            assert_eq!(tail[14], kind);
            tail = &tail[size..];
        }
        assert!(tail.is_empty());
        assert!(drawing_document(&curves).is_ok());
        assert!(encode(&read("dense-budget")).is_ok());
        assert!(encode(&read("dense-excess")).is_err());
        assert!(encode(&read("dense-overflow")).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies independent DWG versions"]
    fn independent_versions() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        for mode in [
            "fixture",
            "snaps",
            "ellipses",
            "labels",
            "layers",
            "blocks",
            "hatches",
            "poly",
            "curves",
            "unsupported",
            "nodes",
            "dimension",
            "aligned",
            "dashed",
            "colors",
            "weights",
            "rgb",
            "byblock",
            "crossings",
            "rich",
            "dense",
            "western",
            "mixedname",
        ] {
            let bytes =
                |version: &str| std::fs::read(root.join(format!("{version}-{mode}.dwg"))).unwrap();
            let baseline = encode(&bytes("AC1032"));
            assert_eq!(baseline.is_ok(), !matches!(mode, "unsupported" | "mixedname"), "{mode}");
            for version in ["AC1027", "AC1024", "AC1018", "AC1015"] {
                let data = bytes(version);
                assert_eq!(&data[..6], version.as_bytes());
                if matches!(version, "AC1015" | "AC1018") {
                    assert!(drawing_document(&data).is_err());
                }
                assert!(crate::append_line(&data, [0., 0., 0., 1., 1., 0.]).is_err());
                if version == "AC1015" || mode == "unsupported" {
                    assert!(crate::foreign::line(&data, [0., 0., 1., 1.], 1).is_err());
                }
                assert!(crate::simple_plan::encode(&data).is_err());
                if matches!(version, "AC1018" | "AC1015") {
                    assert_eq!(&data[19..21], &[if mode == "western" {30} else {33}, 0]);
                    let mut unknown = data.clone();
                    unknown[19..21].fill(255);
                    assert!(encode(&unknown).is_err());
                }
                let expected = if version == "AC1015" && matches!(mode, "rgb" | "byblock" | "hatches") {
                    let indexed = encode(&bytes("AC1032-indexed"));
                    assert!(indexed.is_ok() && indexed != baseline);
                    indexed
                } else {
                    baseline.clone()
                };
                // Equality includes handles, world coordinates, clipping and exact pick data.
                assert!(
                    encode(&data) == expected,
                    "Unexpected import for {version}-{mode}"
                );
                if mode == "fixture" {
                    assert!(encode(&data[..100]).is_err());
                    let mut oversized = data;
                    oversized.resize(512 * 1024 + 1, 0);
                    assert!(encode(&oversized).is_err());
                }
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies a formatted label drawing"]
    fn engineering_symbols_survive_line_write() {
        let bytes = std::fs::read(std::env::var("RICH_FIXTURE").unwrap()).unwrap();
        let mut doc = read_outcome(&bytes).unwrap().document;
        let ids = doc.block_records.get("*Model_Space").unwrap().entity_handles.clone();
        let single = "%%C20 %%p0.2";
        let multi = r"{\C1;ÖLÇÜ}\~90%%d\X%%c20";
        for id in ids {
            match doc.get_entity_mut(id).unwrap() {
                EntityType::Text(t) if t.value == "KAPI 90" => t.value = single.into(),
                EntityType::MText(t) => t.value = multi.into(),
                _ => (),
            }
        }
        let input = DwgWriter::write_to_vec(&doc).unwrap();
        let edited = crate::foreign::line(&input, [10., 10., 50., 15.], 2).unwrap();
        for drawing in [&input, &edited] {
            let packet = encode(drawing).unwrap();
            for raw in [single, multi] {
                assert!(packet.windows(raw.len()).any(|s| s == raw.as_bytes()));
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies independent plain and formatted label drawings"]
    fn independent_labels() {
        let read = |name| std::fs::read(std::env::var(name).unwrap()).unwrap();
        let bytes = read("LABELS_FIXTURE");
        let packet = encode(&bytes).unwrap();
        assert!(packet.starts_with(b"OCR1"));
        for value in [
            "ÖLÇÜ İÇİN ŞĞÜ 42",
            "KAPI 90",
            "Bölüm 1",
            "SHX 123",
            "simplex.shx",
        ] {
            assert!(
                packet.windows(value.len()).any(|s| s == value.as_bytes()),
                "Missing {value}"
            );
        }
        assert!(crate::simple_plan::encode(&bytes).is_err());
        let rich = read("RICH_FIXTURE");
        let doc = read_outcome(&rich).unwrap().document;
        assert!(doc
            .model_space_entities()
            .any(|e| matches!(e, EntityType::MText(_))));
        let colored = encode(&rich).unwrap();
        let raw = r"{\C1;Bölüm 1}".as_bytes();
        assert!(colored.windows(raw.len()).any(|s| s == raw));
        // An unknown command must reject the entire drawing, including the valid lines.
        let mut unsupported = doc;
        let mut extra = acadrust::entities::MText::with_value(r"\Funknown;A", Vector3::ZERO);
        extra.rectangle_width = 0.;
        unsupported
            .add_entity(EntityType::MText(Box::new(extra)))
            .unwrap();
        assert!(encode(&DwgWriter::write_to_vec(&unsupported).unwrap()).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies the independent ACadSharp DWG"]
    fn independent_fixture() {
        let bytes = std::fs::read(std::env::var("SHARP_FIXTURE").unwrap()).unwrap();
        let packet = encode(&bytes).unwrap();
        assert!(packet.starts_with(b"OCR1"));
        let doc = read_outcome(&bytes).unwrap().document;
        assert_eq!(doc.model_space_entities().count(), 4);
        assert_eq!(doc.entity_count(), 5);
        let Some(EntityType::Line(line)) = doc.model_space_entities().next() else {
            panic!("Missing line")
        };
        assert_eq!(line.start, Vector3::new(50., 50., 3.));
        assert_eq!(line.end, Vector3::new(500., 50., 3.));
        assert_eq!(line.common.layer, "Frame");
        // External geometry never passes the authoring gate.
        assert!(crate::simple_plan::encode(&bytes).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies independent points"]
    fn independent_nodes() {
        let bytes = std::fs::read(std::env::var("NODES_FIXTURE").unwrap()).unwrap();
        let doc = read_outcome(&bytes).unwrap().document;
        let mut display = scene::Scene::default();
        display.batch(&doc, &doc).unwrap();
        assert_eq!(display.count, 5);
        assert!(encode(&bytes).unwrap().ends_with(&display.data));
        for (i, (x, y, z)) in [(30., 15., 3.), (70., 45., 9.), (70., 15., 7.)]
            .into_iter()
            .enumerate()
        {
            let offset = 2 * (8 + 1 + 8 + 48) + i * (8 + 1 + 8 + 40) + 8;
            assert_eq!(display.data[offset], 11);
            for (j, v) in [x, y, z, 34_f64, 4.].into_iter().enumerate() {
                let start = offset + 9 + j * 8;
                assert_eq!(&display.data[start..start + 8], &v.to_le_bytes());
            }
        }
        assert!(crate::simple_plan::encode(&bytes).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies independent dimension drawings"]
    fn independent_dimension() {
        for (key, value, label) in [
            ("SHARP_DIMENSION_FIXTURE", 70., b"\x02\x0070"),
            ("ALIGNED_FIXTURE", 50., b"\x02\x0050"),
        ] {
            let bytes = std::fs::read(std::env::var(key).unwrap()).unwrap();
            let doc = read_outcome(&bytes).unwrap().document;
            let Some(EntityType::Dimension(d)) = doc.model_space_entities().last() else {
                panic!("Expected dimension")
            };
            assert_eq!(d.base().actual_measurement, value);
            let block = doc.block_records.get(&d.base().block_name).unwrap();
            assert_eq!(block.entity_handles.len(), 6);
            let packet = encode(&bytes).unwrap();
            assert!(packet.starts_with(b"OCR2"));
            let mut display = scene::Scene::default();
            display.batch(&doc, &doc).unwrap();
            assert_eq!(display.count, 8);
            assert!(packet.ends_with(&display.data));
            // Two direct lines precede six one-level display members.
            let mut data = &display.data[2 * (1 + 8 + 1 + 8 + 48)..];
            for (i, member) in block.entity_handles.iter().enumerate() {
                assert_eq!(data[0], 1);
                assert_eq!(&data[1..9], &d.base().common.handle.value().to_le_bytes());
                assert_eq!(&data[21..29], &member.value().to_le_bytes());
                if i < 5 {
                    assert_eq!(data[29], 0x41);
                    data = &data[38 + 48..];
                } else {
                    assert_eq!(data[29], 0x46);
                    assert!(data.windows(4).any(|w| w == label));
                }
            }
            assert!(crate::simple_plan::encode(&bytes).is_err());
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies independent polylines"]
    fn continuous_plinegen_display() {
        let input = std::fs::read(std::env::var("POLY_FIXTURE").unwrap()).unwrap();
        let mut doc = read_outcome(&input).unwrap().document;
        let original = DwgWriter::write_to_vec(&doc).unwrap();
        let expected = validate(&original, true).unwrap().1;
        let ids = doc.block_records.get("*Model_Space").unwrap().entity_handles.clone();
        let mut changed = 0;
        for id in ids {
            if let Some(EntityType::LwPolyline(p)) = doc.get_entity_mut(id) {
                assert!(!p.plinegen);
                p.plinegen = true;
                changed += 1;
            }
        }
        assert_eq!(changed, 4);
        let flagged = DwgWriter::write_to_vec(&doc).unwrap();
        assert_eq!(encode(&flagged).unwrap(), expected);
        assert_eq!(validate(&flagged, true).unwrap().1, expected);
    }

    #[test]
    #[ignore = "check.ps1 supplies independent polylines and a mixed drawing"]
    fn independent_polylines() {
        let fixture = |key| std::fs::read(std::env::var(key).unwrap()).unwrap();
        let bytes = fixture("POLY_FIXTURE");
        let doc = read_outcome(&bytes).unwrap().document;
        let mut count = 0;
        for entity in doc.model_space_entities() {
            let EntityType::LwPolyline(p) = entity else {
                continue;
            };
            let (packet, _) =
                crate::polyline::encode(p).unwrap_or_else(|_| panic!("Rejected {p:?}"));
            let number = |i: usize| f64::from_le_bytes(packet[i..i + 8].try_into().unwrap());
            assert_eq!(packet[8], u8::from(count == 0));
            assert_eq!(number(0), if count == 0 { 3. } else { 0. });
            assert_eq!(number(9), if count == 3 { 2. } else { 0. });
            assert_eq!(packet.len(), 19 + 40 * [4, 3, 3, 2][count]);
            if count == 1 {
                assert_eq!([number(35), number(75)], [1., -1.]);
            }
            if count == 2 {
                assert_eq!(
                    [number(43), number(51), number(83), number(91)],
                    [1., 2., 2., 4.]
                );
            }
            count += 1;
        }
        assert_eq!(count, 4);
        assert!(encode(&bytes).unwrap().starts_with(b"OCR1"));
        assert!(crate::simple_plan::encode(&bytes).is_err());
        let mixed = fixture("UNSUPPORTED_FIXTURE");
        let doc = read_outcome(&mixed).unwrap().document;
        assert_eq!(doc.model_space_entities().count(), 7);
        assert!(doc
            .model_space_entities()
            .any(|e| matches!(e, EntityType::Point(_))));
        assert!(encode(&mixed).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies continuous and explicitly patterned curves"]
    fn independent_curves() {
        let mut plain = Vec::new();
        for name in ["CURVES_FIXTURE", "DASHED_FIXTURE"] {
            let bytes = std::fs::read(std::env::var(name).unwrap()).unwrap();
            let doc = read_outcome(&bytes).unwrap().document;
            let dashed = name == "DASHED_FIXTURE";
            let packet = encode(&bytes).unwrap();
            assert!(packet.starts_with(b"OCR1"));
            let mut scene = scene::Scene::default();
            scene.batch(&doc, &doc).unwrap();
            assert_eq!(scene.count, 6);
            assert!(packet.ends_with(&scene.data));
            let mut data = scene.data.as_slice();
            for (i, (kind, count)) in [(1, 6), (1, 6), (8, 6), (9, 8), (9, 8), (1, 6)]
                .into_iter()
                .enumerate()
            {
                let patterned = dashed && matches!(i, 2 | 4 | 5);
                assert_eq!(data[8], if patterned { kind | 0x80 } else { kind });
                data = &data[17..];
                if patterned {
                    let style = doc.line_types.get("DASHED").unwrap();
                    assert_eq!(&data[..8], &style.handle.value().to_le_bytes());
                    assert_eq!(&data[8..16], &1f64.to_le_bytes());
                    assert_eq!(data[16], 2);
                    assert_eq!(&data[17..25], &4f64.to_le_bytes());
                    assert_eq!(&data[25..33], &(-2f64).to_le_bytes());
                    data = &data[33..];
                }
                let (values, rest) = data.split_at(count * 8);
                if dashed {
                    assert_eq!(values, plain[i]);
                } else {
                    plain.push(values.to_vec());
                }
                data = rest;
            }
            assert!(data.is_empty());
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies a serialized custom order"]
    fn serialized_hatch_order() {
        let bytes = std::fs::read(std::env::var("ORDERED_HATCH").unwrap()).unwrap();
        let doc = drawing_document(&bytes).unwrap();
        let mut scene = scene::Scene::default();
        scene.styled = true;
        scene.batch(&doc, &doc).unwrap();
        let mut rest = scene.data.as_slice();
        for id in [0x49u64, 0x4a, 0x4c, 0x4d, 0x4e, 0x4b] {
            assert_eq!(u64::from_le_bytes(rest[..8].try_into().unwrap()), id);
            let size = match doc.get_entity(acadrust::types::Handle::new(id)).unwrap() {
                EntityType::Hatch(h) => crate::hatch::encode(h).unwrap().0.len(),
                EntityType::Line(_) => 48,
                _ => unreachable!(),
            };
            rest = &rest[8 + 6 + 1 + 8 + size..];
        }
        assert!(rest.is_empty());
    }

    #[test]
    #[ignore = "check.ps1 supplies two guides and three independent hatches"]
    fn hatch_draw_order() {
        use acadrust::{objects::{ObjectType, SortEntitiesTable}, types::Handle};
        let bytes = std::fs::read(std::env::var("HATCH_FIXTURE").unwrap()).unwrap();
        let mut doc = read_outcome(&bytes).unwrap().document;
        let model = doc.block_records.get("*Model_Space").unwrap();
        let ids = model.entity_handles.clone();
        let mut table = SortEntitiesTable::for_block(model.handle);
        table.handle = Handle::new(doc.header.handle_seed);
        // Move the solid hatch behind both guides. Equal ranks preserve their
        // original order, and unlisted members use their own handles.
        table.add_entry(ids[2], Handle::new(1));
        table.add_entry(ids[0], ids[1]);
        doc.objects.insert(table.handle, ObjectType::SortEntitiesTable(table));
        let mut scene = scene::Scene::default();
        scene.styled = true;
        scene.batch(&doc, &doc).unwrap();
        assert_eq!(scene.count, 5);
        let mut rest = scene.data.as_slice();
        for index in [2, 0, 1, 3, 4] {
            assert_eq!(&rest[..8], &ids[index].value().to_le_bytes());
            let size = match doc.get_entity(ids[index]).unwrap() {
                EntityType::Hatch(h) => crate::hatch::encode(h).unwrap().0.len(),
                EntityType::Line(_) => 48,
                _ => unreachable!(),
            };
            rest = &rest[8 + 6 + 1 + 8 + size..];
        }
        assert!(rest.is_empty());
        assert_eq!(doc.block_records.get("*Model_Space").unwrap().entity_handles, ids);
    }

    #[test]
    #[ignore = "check.ps1 supplies the independent ACadSharp HATCH drawing"]
    fn independent_hatches() {
        let bytes = std::fs::read(std::env::var("HATCH_FIXTURE").unwrap()).unwrap();
        let doc = read_outcome(&bytes).unwrap().document;
        let mut panels = 0;
        for item in doc.model_space_entities() {
            let EntityType::Hatch(h) = item else { continue };
            let (data, bounds) =
                crate::hatch::encode(h).unwrap_or_else(|_| panic!("Panel {panels}: {h:?}"));
            let x = 26. + 34. * panels as f64;
            assert_eq!(bounds, [x - 14., 6., x + 14., 54.]);
            assert_eq!(&data[8..10], &[0, panels]);
            let loops = if panels == 0 { 3 } else { 2 };
            assert_eq!(u16::from_le_bytes(data[10..12].try_into().unwrap()), loops);
            let mut offset = 12;
            for _ in 0..loops {
                assert_eq!(data[offset] & 2, 2);
                assert_eq!(&data[offset + 1..offset + 3], &[4, 0]);
                offset += 3 + 4 * 24;
            }
            let mut expected = Vec::new();
            if panels == 1 {
                expected.extend_from_slice(&1u16.to_le_bytes());
                for n in [std::f64::consts::FRAC_PI_4, 60., 30., -2., 2.] {
                    expected.extend_from_slice(&n.to_le_bytes());
                }
                expected.extend_from_slice(&0u16.to_le_bytes());
            } else if panels == 2 {
                expected.extend_from_slice(&0f64.to_le_bytes());
                expected.extend_from_slice(&0xff0000u32.to_le_bytes());
                expected.extend_from_slice(&0x0000ffu32.to_le_bytes());
            }
            assert_eq!(&data[offset..], expected);
            panels += 1;
        }
        assert_eq!(panels, 3);
        assert!(encode(&bytes).unwrap().starts_with(b"OCR1"));
        assert!(crate::simple_plan::encode(&bytes).is_err());
    }

    #[test]
    #[ignore = "check.ps1 supplies repeated TEXT and MTEXT in a mirrored assembly"]
    fn block_label_placements() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let bytes = std::fs::read(root.join("block-labels.dwg")).unwrap();
        let doc = read_outcome(&bytes).unwrap().document;
        let mut scene = scene::Scene::default();
        scene.batch(&doc, &doc).unwrap();
        assert_eq!(scene.count, 24);
        let packet = encode(&bytes).unwrap();
        assert!(packet.starts_with(b"OCR2") && packet.ends_with(&scene.data));

        let mut input = scene.data.as_slice();
        let labels = &doc.block_records.get("Bar").unwrap().entity_handles;
        for i in 0..22 {
            let multi = i % 2 == 1;
            let nested = i >= 20;
            let depth = if nested { 2 } else { 1 };
            assert_eq!(input[0] as usize, depth);
            input = &input[1 + depth * 20..];
            assert_eq!(input[..8], labels[i % 2].value().to_le_bytes());
            assert_eq!(input[8], 6);
            input = &input[17..];
            let number = |b: &[u8]| f64::from_le_bytes(b[..8].try_into().unwrap());
            let (x, y) = match i / 2 {
                n @ 0..=5 => (10.5 + n as f64 * 4., if multi { 11.5 } else { 12.5 }),
                n @ 6..=9 => (10.5 + ((n - 6) % 2) as f64 * 5.,
                    (if multi { 17.5 } else { 18.5 }) + ((n - 6) / 2) as f64 * 4.),
                _ => (if multi { 17.5 } else { 14.5 }, 21.),
            };
            let rotation = if multi { 0. } else { std::f64::consts::PI / 6. };
            for expected in [x, y, 0., 0.4, 1., rotation] {
                assert!((number(input) - expected).abs() < 1e-10, "label {i}: {} vs {expected}", number(input));
                input = &input[8..];
            }
            assert_eq!(input[0], if multi { 0x81 } else { 0 });
            input = &input[1..];
            for field in 0..3 {
                let len = u16::from_le_bytes(input[..2].try_into().unwrap()) as usize;
                if field == 0 {
                    assert_eq!(&input[2..2 + len], if multi { "İÇ KAPI" } else { "A1" }.as_bytes());
                }
                input = &input[2 + len..];
            }
            if multi {
                assert!((number(input) - 3.).abs() < 1e-10);
                input = &input[8..];
            }
            let axes = if nested { [0., -2., -3., 0.] } else { [1., 0., 0., 1.] };
            for expected in axes {
                assert!((number(input) - expected).abs() < 1e-10);
                input = &input[8..];
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies the nonuniform curve assembly"]
    fn block_curve_placements() {
        use std::f64::consts::{FRAC_PI_2, PI, TAU};
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        let bytes = std::fs::read(root.join("block-curves.dwg")).unwrap();
        let packet = encode(&bytes).unwrap();
        assert!(packet.starts_with(b"OCR2"));
        let doc = read_outcome(&bytes).unwrap().document;
        let mut scene = scene::Scene::default();
        scene.batch(&doc, &doc).unwrap();
        assert_eq!(scene.count, 24);
        assert!(packet.ends_with(&scene.data));
        let mut input = scene.data.as_slice();
        for i in 0..24 {
            let depth = input[0] as usize;
            let tag = 1 + depth * 20 + 8;
            let kind = input[tag];
            let n = match kind { 8 => 10, 9 => 12, 2 => 4, _ => panic!("Bad curve tag") };
            let payload = &input[tag + 9..][..8 * n];
            input = &input[tag + 9 + 8 * n..];
            if i < 18 { continue; }
            // Upper right array cell, reflected child, outer circle and direct circle.
            let expected = match i {
                18 => vec![15., 21.5, 0., 0.5, 3.*FRAC_PI_2, FRAC_PI_2, 1., 0., 0., 1.],
                19 => vec![17., 21.5, 0., 1., 0., 0.5, 0., PI, 1., 0., 0., 1.],
                20 => vec![17.5, 22., 0., 0.5, 3.*FRAC_PI_2, FRAC_PI_2, 0., -2., -3., 0.],
                21 => vec![17.5, 18., 0., 1., 0., 0.5, 0., PI, 0., -2., -3., 0.],
                22 => vec![22., 20., 0., 1., 0., TAU, 0., -2., -3., 0.],
                _ => vec![30., 20., 0., 2.],
            };
            assert_eq!(n, expected.len());
            for (chunk, target) in payload.chunks_exact(8).zip(expected) {
                let actual = f64::from_le_bytes(chunk.try_into().unwrap());
                assert!((actual - target).abs() < 1e-10, "curve {i}: {actual} vs {target}");
            }
        }
        assert!(input.is_empty());
    }

    #[test]
    #[ignore = "check.ps1 supplies an independent block with explicit line types"]
    fn continuous_block_members_match_inherited_geometry() {
        let root = std::path::PathBuf::from(std::env::var("VERSION_FIXTURES").unwrap());
        check_continuous_members(&root, "block-continuous", 3, 35);
        check_continuous_members(&root, "continuous-curves", 2, 24);
    }

    fn check_continuous_members(root: &std::path::Path, name: &str, members: usize, records: u32) {
        let bytes = std::fs::read(root.join(format!("{name}.dwg"))).unwrap();
        let mut doc = read_outcome(&bytes).unwrap().document;
        let ids = doc.block_records.get("Bar").unwrap().entity_handles.clone();
        assert_eq!(ids.len(), members);
        for &id in &ids {
            let c = doc.get_entity(id).unwrap().common();
            assert!(c.linetype.eq_ignore_ascii_case("Continuous"), "{:?}", c.linetype);
            assert!(c.linetype_handle.is_none());
        }
        let packet = encode(&bytes).unwrap();
        assert!(line_document(&bytes).is_ok());
        for (name, handle) in [("Continuous", Some(ids[1])), ("ByBlock", None), ("DASHED", None)] {
            let c = doc.get_entity_mut(ids[0]).unwrap().common_mut();
            c.linetype = name.into();
            c.linetype_handle = handle;
            let mut unsupported = scene::Scene::default();
            unsupported.display_only = true;
            assert!(unsupported.batch(&doc, &doc).is_err());
        }
        for id in ids {
            let c = doc.get_entity_mut(id).unwrap().common_mut();
            c.linetype.clear();
            c.linetype_handle = None;
        }
        let mut inherited = scene::Scene::default();
        inherited.batch(&doc, &doc).unwrap();
        assert_eq!(inherited.count, records);
        assert!(packet.ends_with(&inherited.data));
    }

    #[test]
    #[ignore = "check.ps1 supplies the independent ACadSharp block drawing"]
    fn block_batches_preserve_member_and_placement_identity() {
        use acadrust::DwgReader;
        use std::io::{Cursor, Read};
        let bytes = std::fs::read(std::env::var("BLOCK_FIXTURE").unwrap()).unwrap();
        let packet = encode(&bytes).unwrap();
        assert!(packet.starts_with(b"OCR2"));
        let full = read_outcome(&bytes).unwrap().document;
        let mut reference = scene::Scene::default();
        reference.batch(&full, &full).unwrap();
        assert_eq!(reference.count, 13);
        assert!(packet.ends_with(&reference.data));
        let mut retained = None;
        let mut shards = scene::Scene::default();
        let mut reader = DwgReader::from_stream(Cursor::new(&bytes));
        let n = reader
            .read_sharded(2, |read| {
                let current = read.document;
                if let Some(first) = &retained {
                    assert!(current
                        .block_records
                        .get("Bar")
                        .unwrap()
                        .entity_handles
                        .is_empty());
                    shards.batch(first, &current).unwrap();
                } else {
                    shards.batch(&current, &current).unwrap();
                    retained = Some(current);
                }
                Ok(())
            })
            .unwrap();
        assert_eq!(n, 5);
        assert_eq!(shards.data, reference.data);
        let model = &full
            .block_records
            .get("*Model_Space")
            .unwrap()
            .entity_handles;
        let bar = full.block_records.get("Bar").unwrap().entity_handles[0];
        let group = &full.block_records.get("Assembly").unwrap().entity_handles;
        let frame = full.layers.get("Frame").unwrap().handle;
        let detail = full.layers.get("Detail").unwrap().handle;
        let zero = full.layers.get("0").unwrap().handle;
        let mut input = shards.data.as_slice();
        fn take<const N: usize>(s: &mut &[u8]) -> [u8; N] {
            let mut buf = [0; N];
            s.read_exact(&mut buf).unwrap();
            buf
        }
        for i in 0..13 {
            let depth = take::<1>(&mut input)[0];
            assert_eq!(
                depth,
                match i {
                    10 => 2,
                    12 => 0,
                    _ => 1,
                }
            );
            for level in 0..depth {
                let insert = if level == 1 {
                    group[0]
                } else {
                    model[match i {
                        0..=5 => i,
                        6..=9 => 6,
                        _ => 7,
                    }]
                };
                assert_eq!(u64::from_le_bytes(take(&mut input)), insert.value());
                assert_eq!(
                    u64::from_le_bytes(take(&mut input)),
                    if level == 0 { frame } else { zero }.value()
                );
                let cell = if (6..10).contains(&i) {
                    (i - 6) as u16
                } else {
                    0
                };
                assert_eq!(u16::from_le_bytes(take(&mut input)), cell / 2);
                assert_eq!(u16::from_le_bytes(take(&mut input)), cell % 2);
            }
            let member = match i {
                11 => group[1],
                12 => model[8],
                _ => bar,
            };
            assert_eq!(u64::from_le_bytes(take(&mut input)), member.value());
            assert_eq!(take::<1>(&mut input)[0], if i < 11 { 1 } else { 2 });
            let layer = match i {
                11 => detail,
                12 => zero,
                _ => frame,
            };
            assert_eq!(u64::from_le_bytes(take(&mut input)), layer.value());
            let expected = match i {
                0..=5 => {
                    let x = 10. + 4. * i as f64;
                    vec![x, 10., 0., x + 2., 10., 0.]
                }
                6..=9 => {
                    let x = 10. + 5. * ((i - 6) % 2) as f64;
                    let y = 16. + 4. * ((i - 6) / 2) as f64;
                    vec![x, y, 0., x + 2., y, 0.]
                }
                10 => vec![23., 22., 0., 23., 18., 0.],
                11 => vec![23., 20., 0., 2.],
                _ => vec![30., 20., 0., 2.],
            };
            for value in expected {
                let actual = f64::from_le_bytes(take(&mut input));
                assert!(
                    (actual - value).abs() < 1e-10,
                    "item {i}: {actual} vs {value}"
                );
            }
        }
        assert!(input.is_empty());
        // Broken ownership, cycles and unknown extension dictionaries
        // must be rejected before committing a partial scene.
        let first = model[0];
        let nested = group[0];
        let mut broken = full;
        broken.block_records.get_mut("Bar").unwrap().entity_handles[0] = first;
        assert!(scene::Scene::default().batch(&broken, &broken).is_err());
        broken.block_records.get_mut("Bar").unwrap().entity_handles[0] = bar;
        let EntityType::Insert(i) = broken.get_entity_mut(nested).unwrap() else {
            panic!()
        };
        i.block_name = "Assembly".into();
        assert!(scene::Scene::default().batch(&broken, &broken).is_err());
        let EntityType::Insert(i) = broken.get_entity_mut(nested).unwrap() else {
            panic!()
        };
        i.block_name = "Bar".into();
        i.common.xdictionary_handle = Some(first);
        assert!(scene::Scene::default().batch(&broken, &broken).is_err());
    }

    #[test]
    #[ignore = "check.ps1 generates all three filter drawings"]
    fn filter_packets_match_world_planes() {
        let prefix = std::env::var("FILTER_FIXTURE").unwrap();
        for (mode, flags) in [("depth", 6u8), ("normal", 0), ("inverse", 1)] {
            let bytes = std::fs::read(format!("{prefix}-{mode}.dwg")).unwrap();
            let packet = encode(&bytes).unwrap_or_else(|e| panic!("{mode} {e}"));
            assert_eq!(&packet[..4], b"OCR3");
            // 20-byte header, then one layer record for "0" (handle, length, byte).
            let section = &packet[31..];
            assert_eq!(u32::from_le_bytes(section[..4].try_into().unwrap()), 1);
            assert_eq!(section[12], flags);
            let high = f64::from_le_bytes(section[13..21].try_into().unwrap());
            let low = f64::from_le_bytes(section[21..29].try_into().unwrap());
            if mode == "depth" {
                assert_eq!((low, high), (-1., 1.));
            }
            let n = u16::from_le_bytes(section[29..31].try_into().unwrap());
            assert_eq!(n, 4);
            let values: Vec<_> = section[31..95]
                .chunks_exact(8)
                .map(|b| f64::from_le_bytes(b.try_into().unwrap()))
                .collect();
            for p in values.chunks_exact(2) {
                let (a, b) = if mode == "depth" { (0., 6.) } else { (2., 4.) };
                assert!(p[0] == a || p[0] == b);
                assert!(p[1] == 2. || p[1] == 4.);
            }
        }
    }

    #[test]
    #[ignore = "check.ps1 supplies repeated nested INSERTs and a styled clip"]
    fn placed_styles() {
        let read = |name: &str| encode(&std::fs::read(name).unwrap()).unwrap();
        let bytes = read(&std::env::var("BYBLOCK_FIXTURE").unwrap());
        assert_eq!(&bytes[..4], b"OCS2");
        let mut p = &bytes[52..];
        for _ in 0..4 {
            let len = u16::from_le_bytes(p[8..10].try_into().unwrap()) as usize;
            p = &p[17 + 2 * len..];
        }
        assert_eq!(&p[..4], b"VPT1");
        p = &p[28..];
        assert_eq!(&p[..4], &9u32.to_le_bytes());
        p = &p[4..];
        let mut copies = [0; 2];
        for _ in 0..9 {
            let depth = p[0] as usize;
            let offset = 1 + depth * 20 + 8;
            let style = &p[offset..offset + 6];
            assert_eq!(p[offset + 6], 1);
            let coords = &p[offset + 15..offset + 63];
            let coord = |i: usize| f64::from_le_bytes(coords[i * 8..i * 8 + 8].try_into().unwrap());
            if depth > 0 {
                assert_eq!(depth, 2);
                let copy = usize::from(coord(0) > 100.);
                let row = copies[copy];
                assert_eq!(coord(0), 15. + 100. * copy as f64);
                assert_eq!(coord(1), 20. + 20. * row as f64);
                let expected = match (copy, row) {
                    (0, 0 | 2) => [1, 2, 0, 0, 0, 17],
                    (1, 0 | 2) => [2, 89, 177, 33, 0, 11],
                    (_, 1) => [0, 0, 0, 0, 0, 29],
                    (_, 3) => [1, 6, 0, 0, 0, 7],
                    _ => panic!("Unexpected placement"),
                };
                assert_eq!(style, expected);
                copies[copy] += 1;
            }
            p = &p[offset + 63..];
        }
        assert_eq!(copies, [4, 4]);
        assert!(p.is_empty());
        let clip = read(&format!(
            "{}-styled.dwg",
            std::env::var("FILTER_FIXTURE").unwrap()
        ));
        assert_eq!(&clip[..4], b"OCS3");
        // Header, layer 0, and one four-corner clip record.
        let frame = 52 + 19 + 95;
        assert_eq!(&clip[frame..frame + 6], &[1, 2, 0, 0, 0, 17]);
        assert_eq!(&clip[frame + 6..frame + 10], b"VPT1");
        let first = frame + 6 + 28 + 4;
        assert_eq!(clip[first], 1);
        assert_eq!(&clip[first + 29..first + 35], &[1, 3, 0, 0, 0, 17]);
    }

    #[test]
    #[ignore = "check.ps1 supplies ACI, true color and weighted geometry"]
    fn independent_styles() {
        use acadrust::types::LineWeight;
        for mode in ["colors", "rgb", "weights", "layers"] {
            let path = format!("{}-{mode}.dwg", std::env::var("STYLE_FIXTURE").unwrap());
            let bytes = std::fs::read(path).unwrap();
            let packet = encode(&bytes).unwrap_or_else(|e| panic!("{mode}: {e}"));
            assert_eq!(&packet[..4], b"OCS1");
            let mut p = &packet[48..];
            assert_eq!(p[..4], 4u32.to_le_bytes());
            p = &p[4..];
            for _ in 0..4 {
                let padded_handle: [u8; 8] = p[..8].try_into().unwrap();
                let len = u16::from_le_bytes(p[8..10].try_into().unwrap()) as usize;
                let name = String::from_utf16(
                    &p[10..10 + 2 * len]
                        .chunks_exact(2)
                        .map(|pair| u16::from_le_bytes([pair[0], pair[1]]))
                        .collect::<Vec<_>>(),
                )
                .unwrap();
                let flags = p[10 + 2 * len];
                p = &p[11 + 2 * len..];
                if mode == "layers" {
                    let (expected, aci) = match name.as_str() {
                        "0" => (0, 7),
                        "Kırmızı" => (1, 1),
                        "Yeşil" => {
                            assert_eq!(&packet[8..16], &padded_handle);
                            (4, 3)
                        }
                        "MAVİ ÖLÇÜ" => (2, 5),
                        _ => panic!("Unexpected name {name}"),
                    };
                    assert_eq!(flags, expected, "{name}");
                    assert_eq!(p[..6], [1, aci, 0, 0, 0, 31]);
                    p = &p[6..];
                    continue;
                }
                assert_eq!(flags, 0);
                let mut style = match name.as_str() {
                    "0" => [1, 7, 0, 0, 0, 31],
                    "Red" if mode == "rgb" => [2, 39, 69, 213, 0, 31],
                    "Red" => [1, 1, 0, 0, 0, 31],
                    "Green" => [1, 3, 0, 0, 0, 31],
                    "Blue" => [1, 5, 0, 0, 0, 31],
                    _ => panic!("Unexpected layer {name}"),
                };
                if mode == "weights" {
                    if name == "Red" {
                        style[5] = LineWeight::W0_50.to_dwg_index();
                    }
                    if name == "Green" {
                        style[5] = LineWeight::W0_70.to_dwg_index();
                    }
                }
                assert_eq!(p[..6], style, "{mode} {name}");
                p = &p[6..];
            }
            assert_eq!(&p[..4], b"VPT1");
            p = &p[28..];
            assert_eq!(p[..4], 7u32.to_le_bytes());
            p = &p[4..];
            for i in 0..7 {
                let style = match (i, mode) {
                    (4, "rgb") => [2, 224, 193, 21, 0, 29],
                    (4, "weights") => [1, 2, 0, 0, 0, 17],
                    (4, _) => [1, 2, 0, 0, 0, 29],
                    (6, _) => [1, 6, 0, 0, 0, 29],
                    _ => [0, 0, 0, 0, 0, 29],
                };
                assert_eq!(p[8..14], style, "{mode} item {i}");
                assert_eq!(p[14], if i == 6 { 2 } else { 1 });
                p = &p[23 + if i == 6 { 32 } else { 48 }..];
            }
            assert!(p.is_empty());
        }
    }

    #[test]
    fn direct_line_keeps_both_snap_elevations_in_plain_and_styled_packets() {
        let drawing = |color, z| {
            let mut doc = crate::read(&crate::blank().unwrap()).unwrap();
            doc.layers.add(Layer::new("Outline")).unwrap();
            let mut line = Line::from_coords(12.25, 23.5, z, 67.75, 89.125, z);
            line.common.layer = "Outline".into();
            line.common.color = color;
            doc.add_entity(EntityType::Line(line)).unwrap();
            DwgWriter::write_to_vec(&doc).unwrap()
        };
        for (color, magic, style_bytes) in [(Color::ByLayer, b"OCR1", 0), (Color::RED, b"OCS1", 6)]
        {
            let bytes = drawing(color, 5.);
            let packet = encode(&bytes).unwrap();
            assert_eq!(&packet[..4], magic);
            assert!(crate::simple_plan::encode(&bytes).is_err());

            // A single direct LINE ends the packet with the count, source
            // identity, optional style, tag, layer handle and two XYZ points.
            let record = &packet[packet.len() - (4 + 8 + style_bytes + 1 + 8 + 48)..];
            assert_eq!(record[..4], 1u32.to_le_bytes());
            assert_eq!(record[12 + style_bytes], 1);
            let xyz = &record[21 + style_bytes..];
            let coords: Vec<_> = xyz
                .chunks_exact(8)
                .map(|v| f64::from_le_bytes(v.try_into().unwrap()))
                .collect();
            assert_eq!(coords, [12.25, 23.5, 5., 67.75, 89.125, 5.]);
        }
        assert!(encode(&drawing(Color::ByLayer, 100_000_001.)).is_err());
    }

    #[test]
    fn small_unicode_2007_view() -> std::result::Result<(), Box<dyn std::error::Error>> {
        let mut doc = acadrust::CadDocument::with_version(DxfVersion::AC1021);
        doc.layers.add(Layer::new("Ölçü")).map_err(|e| e.to_string())?;
        let mut line = Line::from_coords(10., 20., 0., 100., 20., 0.);
        line.common.layer = "Ölçü".into();
        doc.add_entity(EntityType::Line(line)).map_err(|e| e.to_string())?;
        let data = DwgWriter::write_to_vec(&doc)?;
        assert_eq!(&data[..6], b"AC1021");
        let (read, packet, _) = validate(&data, false)?;
        assert!(read.layers.get("Ölçü").is_some());
        assert_eq!(&packet[..4], b"OCS1");
        assert!(edit_input(&data).is_err());
        if let Some(root) = std::env::var_os("VERSION_FIXTURES") {
            std::fs::write(std::path::PathBuf::from(root).join("AC1021-view.dwg"), data)?;
        }
        Ok(())
    }

    #[test]
    fn external_shapes_are_all_or_nothing() {
        let mut doc = super::super::read(&crate::blank().unwrap()).unwrap();
        doc.layers.add(Layer::new("Outline")).unwrap();
        let mut line = Line::from_coords(12., 23., 4., 67., 89., 5.);
        line.common.layer = "Outline".into();
        doc.add_entity(EntityType::Line(line)).unwrap();
        doc.add_entity(EntityType::Circle(Circle::from_coords(42., 55., 0., 9.)))
            .unwrap();
        let bytes = DwgWriter::write_to_vec(&doc).unwrap();
        assert!(encode(&bytes).unwrap().starts_with(b"OCR1"));
        let mut red = Line::from_coords(3., 3., 0., 4., 5., 0.);
        red.common.color = Color::from_index(1);
        doc.add_entity(EntityType::Line(red)).unwrap();
        assert!(encode(&DwgWriter::write_to_vec(&doc).unwrap())
            .unwrap()
            .starts_with(b"OCS1"));
        let mut unsupported = Line::from_coords(0., 0., 0., 1., 1., 0.);
        unsupported.thickness = 1.;
        doc.add_entity(EntityType::Line(unsupported)).unwrap();
        assert!(encode(&DwgWriter::write_to_vec(&doc).unwrap()).is_err());
        // The same plan arriving without provenance remains a read-only packet.
        let sample = crate::sample().unwrap();
        assert!(encode(&sample).unwrap().starts_with(b"OCR1"));
        assert!(crate::simple_plan::encode(&sample)
            .unwrap()
            .starts_with(b"OCC1"));
        assert!(encode(&bytes[..100]).is_err());
    }
}


/// Upgrade only in the isolated writer. Publication must keep the source intact.
pub(crate) fn upgrade_for_copy(bytes: &[u8]) -> Result<Vec<u8>> {
    accept(matches!(bytes.get(..6), Some(b"AC1006" | b"AC1009" | b"AC1012" | b"AC1014")))?;
    let (mut doc, before, _) = validate_with_budget(bytes, false, bytes.len().max(VIEW_LIMIT))?;
    doc.version = DxfVersion::AC1032;
    accept(acadrust::DwgWriter::write_diagnostics(&doc).is_empty())?;
    let upgraded = acadrust::DwgWriter::write_to_vec(&doc).map_err(|e| e.to_string())?;
    let (check, after, _) = validate_with_budget(&upgraded, false, upgraded.len().max(VIEW_LIMIT))?;
    // Packet equality covers coordinates, units, text, entity IDs and layer styling.
    // Also protect entities outside the displayed model space.
    accept(check.version == DxfVersion::AC1032 && before == after
        && check.entity_count() == doc.entity_count()
        && doc.block_records.iter().all(|b| check.block_records.get(&b.name)
            .is_some_and(|other| other.entity_handles == b.entity_handles)))?;
    Ok(upgraded)
}

#[test]
fn upgrade_legacy_scene() -> Result<()> {
    for version in [DxfVersion::AC1009, DxfVersion::AC1012, DxfVersion::AC1014] {
        let mut doc = acadrust::CadDocument::with_version(version);
        doc.add_entity(EntityType::Line(acadrust::entities::Line::from_coords(0.,0.,0.,20.,0.,0.))).unwrap();
        let mut text = acadrust::entities::Text::new();
        text.value = "PLAN".into();
        text.height = 2.;
        doc.add_entity(EntityType::Text(text)).unwrap();
        let src = acadrust::DwgWriter::write_to_vec(&doc).unwrap();
        let modern = upgrade_for_copy(&src).unwrap_or_else(|e| panic!("{version:?} {e}"));
        let edited = super::foreign::large::append_line(&modern, [0.,1.,20.,1.], 3).map_err(|e|e.to_string())?;
        let (verified, _, _) = validate(&edited, false)?;
        assert_eq!(verified.model_space_entities().count(), 3);
        assert!(verified.model_space_entities().any(|e| matches!(e, EntityType::Text(t) if t.value == "PLAN")));
        assert!(upgrade_for_copy(&modern).is_err());
    }
    Ok(())
}
