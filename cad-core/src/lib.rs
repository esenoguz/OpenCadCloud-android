use acadrust::entities::{Circle, Line, Text};
use acadrust::tables::Layer;
use acadrust::types::{DxfVersion, Vector3};
use acadrust::{CadDocument, DwgReader, DwgWriter, EntityType};
use serde_json::{json, Value};
use std::io::Cursor;

mod box_note;
mod box_packet;
mod bridge;
mod catalog;
mod cloud_note;
mod cloud_packet;
mod curve;
mod dim_note;
mod dim_packet;
mod external;
#[doc(hidden)]
pub mod large_drawing;
mod large_pen;
#[doc(hidden)]
pub mod large_note;
mod large_cloud;
mod large_dimension;
pub mod large_table;
#[doc(hidden)]
pub mod large_draft;
#[doc(hidden)]
pub mod large_packet;
mod filter;
pub mod foreign;
mod hatch;
mod import_style;
mod label;
mod line_change;
mod node;
mod note_catalog;
pub mod pen;
mod placement;
mod polyline;
mod simple_plan;
mod table_note;
mod table_packet;
type Result<T> = std::result::Result<T, String>;
const LIMIT: usize = 8 * 1024 * 1024;

fn read(bytes: &[u8]) -> Result<CadDocument> {
    Ok(read_outcome(bytes)?.document)
}

fn read_outcome(bytes: &[u8]) -> Result<acadrust::io::read::ReadOutcome> {
    bounded_read(bytes, 32 * 1024 * 1024, 48 * 1024 * 1024)
}

fn bounded_read(
    bytes: &[u8],
    section_limit: usize,
    total_limit: usize,
) -> Result<acadrust::io::read::ReadOutcome> {
    if bytes.len() > LIMIT {
        return Err("DWG imzası veya boyutu geçersiz.".into());
    }
    read_sections(bytes, section_limit, total_limit)
}

fn read_sections(
    bytes: &[u8], section_limit: usize, total_limit: usize,
) -> Result<acadrust::io::read::ReadOutcome> {
    if !bytes.starts_with(b"AC10") {
        return Err("DWG imzası veya boyutu geçersiz.".into());
    }
    let mut reader = DwgReader::from_stream(Cursor::new(bytes));
    reader.options.max_decompressed_bytes = Some(total_limit);
    reader.options.max_section_bytes = Some(section_limit);
    let output = reader.read_with_stats().map_err(|e| e.to_string())?;
    let stats = &output.stats;
    if !stats.stream_completed
        || !stats.record_stream_read
        || stats.skipped_source_records > 0
        || stats.recovered_errors > 0
    {
        return Err("Eksik veya hasarlı DWG okuması durduruldu.".into());
    }
    Ok(output)
}

fn scene(doc: &CadDocument, verifying: bool) -> Result<Value> {
    let mut lines = vec![];
    let mut circles = vec![];
    let mut texts = vec![];
    let mut identity = vec![];
    let mut unsupported = 0;
    for (index, item) in doc.model_space_entities().enumerate() {
        if index >= simple_plan::MAX_ENTITIES {
            return Err("Önizleme nesne sınırı aşıldı.".into());
        }
        let common = item.common();
        let layer = &common.layer;
        if common.invisible || doc.layers.get(layer).is_some_and(|x| !x.is_visible()) {
            continue;
        }
        identity.push(common.handle.value());
        match item {
            EntityType::Line(l) => lines.push(json!([
                l.start.x, l.start.y, l.start.z, l.end.x, l.end.y, l.end.z, layer
            ])),
            EntityType::Circle(c) if c.normal == Vector3::UNIT_Z => {
                circles.push(json!([c.center.x, c.center.y, c.center.z, c.radius, layer]));
            }
            EntityType::Text(t) if t.rotation == 0. && t.normal == Vector3::UNIT_Z => {
                let p = t.insertion_point;
                texts.push(json!([p.x, p.y, p.z, t.height, t.value, layer]));
            }
            EntityType::Dimension(_) if verifying && layer == dim_note::LAYER => {}
            EntityType::Insert(_)
                if verifying && matches!(layer.as_str(), cloud_note::LAYER | table_note::LAYER) => {
            }
            EntityType::MText(_) | EntityType::LwPolyline(_)
                if verifying && layer == box_note::LAYER => {}
            EntityType::LwPolyline(p) if verifying && pen::valid(doc, p) => {}
            // same_paths verifies each unmarked path without expanding segments into JSON.
            EntityType::LwPolyline(_) if verifying && layer == foreign::NAME => {}
            _ => unsupported += 1,
        }
    }
    Ok(
        json!({"lines":lines,"circles":circles,"texts":texts,"handles":identity,"unsupported":unsupported}),
    )
}

pub fn inspect(bytes: &[u8]) -> Result<String> {
    Ok(scene(&read(bytes)?, false)?.to_string())
}

// Compare complete vertices, including the final vertex and dormant width fields.
fn same_paths(before: &CadDocument, after: &CadDocument) -> bool {
    fn paths(doc: &CadDocument) -> impl Iterator<Item = (u64, bool, &[acadrust::entities::LwVertex])> {
        doc.model_space_entities().filter_map(|item| match item {
            EntityType::LwPolyline(p) if p.common.layer == foreign::NAME && !pen::valid(doc, p) =>
                Some((p.common.handle.value(), p.is_closed, p.vertices.as_slice())),
            _ => None,
        })
    }
    paths(before).eq(paths(after))
}

// Only app-authored documents pass through this writer. The library template
// otherwise opens a 10-unit window at (0,0) in readers restoring *Active.
const PLAN_CAPACITY: &str = "OCC_PLAN_ENTITY_CAPACITY";

fn verified(doc: &mut CadDocument) -> Result<Vec<u8>> {
    // Count the actual proposed document, including frame and block members.
    // Decline before emitting bytes. Preservation failures remain terminal.
    if doc.entity_count() > simple_plan::MAX_ENTITIES {
        return Err(PLAN_CAPACITY.into());
    }
    let dimensions = dim_packet::groups(doc, false)?;
    let tables = table_packet::groups(doc, false)?;
    let clouds = cloud_packet::groups(doc, false)?;
    if doc.block_records.len() != 2 + clouds.len() + tables.len() + dimensions.len() {
        return Err("Blok listesi doğrulanamadı.".into());
    }
    let standalone = box_packet::standalone_records(doc)?;
    let bounds = doc
        .model_space_entities()
        // A boxed note uses its frame. Plain MTEXT owns the layout rectangle.
        .filter(|item| {
            if let EntityType::MText(t) = item {
                return t.common.layer == box_note::LAYER && t.value.starts_with(box_note::STANDALONE);
            }
            !matches!(
                item,
                EntityType::Insert(_) | EntityType::Dimension(_)
            )
        })
        .map(|item| {
            let mut bounds = item.as_entity().bounding_box();
            if let EntityType::MText(t) = item {
                let half = Vector3::new(t.rectangle_width / 1.6, t.rectangle_height.unwrap_or_default() / 1.6, 0.);
                bounds.min = t.insertion_point - half;
                bounds.max = t.insertion_point + half;
            }
            if let EntityType::LwPolyline(path) = item {
                let padding = path
                    .vertices
                    .iter()
                    .map(|p| p.start_width.max(p.end_width))
                    .fold(0., f64::max)
                    * 0.5;
                bounds.min.x -= padding;
                bounds.min.y -= padding;
                bounds.max.x += padding;
                bounds.max.y += padding;
            }
            bounds
        })
        .chain(dimensions.values().map(|group| group.bounds()))
        .chain(tables.values().map(|group| group.bounds()))
        .chain(clouds.values().map(|group| group.bounds()))
        .reduce(|a, b| a.merge(&b));
    if let Some(bounds) = bounds {
        doc.header.model_space_extents_min = bounds.min;
        doc.header.model_space_extents_max = bounds.max;
        let center = bounds.center();
        let view = doc
            .vports
            .get_mut("*Active")
            .ok_or("Etkin görünüm bulunamadı.")?;
        view.view_center = acadrust::types::Vector2::new(center.x, center.y);
        view.view_target = Vector3::ZERO;
        view.aspect_ratio = 1.0;
        view.view_height = bounds.width().max(bounds.height()).max(1e-6) * 1.1;
    }
    let boxes = box_packet::pairs(doc)?;
    let expected = scene(doc, true)?;
    if expected["unsupported"] != 0 {
        return Err("Desteklenmeyen nesne var.".into());
    }
    // The serializer may update header fields. Compare against the pre-write units.
    let units = doc.header.insertion_units;
    let bytes = DwgWriter::write_to_vec(doc).map_err(|e| e.to_string())?;
    let reopened = read(&bytes)?;
    if reopened.header.insertion_units != units {
        return Err("DWG ölçü birimi doğrulanamadı.".into());
    }
    let view = |d: &CadDocument| {
        d.vports
            .get("*Active")
            .map(|v| (v.view_center, v.view_height, v.view_target, v.aspect_ratio))
    };
    if view(doc) != view(&reopened) {
        return Err("DWG görünümü doğrulanamadı.".into());
    }
    let styles = |d: &CadDocument| {
        d.model_space_entities()
            .map(|item| {
                let c = item.common();
                (c.color.clone(), c.line_weight)
            })
            .collect::<Vec<_>>()
    };
    if reopened.version != doc.version
        || scene(&reopened, true)? != expected
        || dimensions != dim_packet::groups(&reopened, true)?
        || tables != table_packet::groups(&reopened, true)?
        || clouds != cloud_packet::groups(&reopened, true)?
        || boxes != box_packet::pairs(&reopened)?
        || standalone != box_packet::standalone_records(&reopened)?
        || !same_paths(doc, &reopened)
        || !pen::same(doc, &reopened)
        || styles(doc) != styles(&reopened)
    {
        return Err("DWG yeniden açıldığında geometri veya kimlik değişti.".into());
    }
    Ok(bytes)
}

pub fn sample() -> Result<Vec<u8>> {
    let mut doc = CadDocument::with_version(DxfVersion::AC1032);
    for name in ["DUVAR", "AKS", "YAZI"] {
        doc.layers
            .add(Layer::new(name))
            .map_err(|e| e.to_string())?;
    }
    for (x, y, u, v) in [
        (0., 0., 420., 0.),
        (540., 0., 800., 0.),
        (800., 0., 800., 500.),
        (800., 500., 0., 500.),
        (0., 500., 0., 0.),
        (350., 500., 350., 200.),
        (350., 200., 220., 200.),
        (120., 200., 0., 200.),
    ] {
        let mut line = Line::from_coords(x, y, 0., u, v, 0.);
        line.common.layer = "DUVAR".into();
        doc.add_entity(EntityType::Line(line))
            .map_err(|e| e.to_string())?;
    }
    let mut ring = Circle::from_coords(570., 245., 0., 68.);
    ring.common.layer = "AKS".into();
    doc.add_entity(EntityType::Circle(ring))
        .map_err(|e| e.to_string())?;
    for (x, y, value) in [
        (110., 340., "ODA 01"),
        (507., 385., "ODA 02"),
        (54., 90., "HOL"),
    ] {
        let mut label = Text::new();
        label.value = value.to_string();
        label.insertion_point = Vector3::new(x, y, 0.);
        label.height = 28.;
        label.common.layer = "YAZI".into();
        doc.add_entity(EntityType::Text(label))
            .map_err(|e| e.to_string())?;
    }
    initialize(doc)
}

pub fn blank() -> Result<Vec<u8>> {
    initialize(CadDocument::with_version(DxfVersion::AC1032))
}

fn initialize(mut doc: CadDocument) -> Result<Vec<u8>> {
    // Resolve the generated base table cell's optional text style explicitly.
    // ACadSharp otherwise warns on every new document, even without a table.
    let mut initialized = read(&verified(&mut doc)?)?;
    let standard = initialized.header.current_text_style_handle;
    for object in initialized.objects.values_mut() {
        if let acadrust::objects::ObjectType::TableStyle(table) = object {
            if let Some(base) = &mut table.modern_style {
                base.cell_style.content_format.text_style = standard;
            }
        }
    }
    verified(&mut initialized)
}

fn ensure_draft_layer(doc: &mut CadDocument, name: &str) -> Result<()> {
    use acadrust::types::{Color, LineWeight};
    if doc.layers.get(name).is_none() {
        let mut layer = Layer::new(name);
        layer.color = Color::from_index(1);
        layer.line_weight = LineWeight::W1_00;
        doc.layers.add(layer).map_err(|e| e.to_string())?;
    }
    Ok(())
}

pub fn draft_line(bytes: &[u8], xy: [f64; 4], color: i32) -> Result<Vec<u8>> {
    use acadrust::types::{Color, LineWeight};
    let [x, y, u, v] = xy;
    if !(1..=255).contains(&color)
        || !xy.iter().all(|a| a.is_finite() && a.abs() <= 1e8)
        || (x - u).hypot(y - v) < 1e-8
    {
        return Err("Çizgi veya renk geçersiz.".into());
    }
    simple_plan::encode(bytes)?;
    let mut doc = read(bytes)?;
    ensure_draft_layer(&mut doc, "OpenCadCloud")?;
    let mut line = Line::from_coords(x, y, 0., u, v, 0.);
    line.common.color = Color::from_index(color as i16);
    line.common.layer = "OpenCadCloud".into();
    line.common.line_weight = LineWeight::W0_25;
    doc.add_entity(EntityType::Line(line))
        .map_err(|e| e.to_string())?;
    let out = verified(&mut doc)?;
    simple_plan::encode(&out)?;
    Ok(out)
}

#[test]
fn plan_units_survive_line_save_and_scene_export() {
    let blank = blank().unwrap();
    for units in [0i16, 1, 4, 5, 6, 21] {
        let mut doc = read(&blank).unwrap();
        doc.header.insertion_units = units;
        let base = verified(&mut doc).unwrap();
        let edited = draft_line(&base, [0., 0., 25., 0.], 1).unwrap();
        assert_eq!(read(&edited).unwrap().header.insertion_units, units);
        let packet = simple_plan::encode(&edited).unwrap();
        assert_eq!(&packet[4..8], &u32::from(units as u16).to_le_bytes());
    }
}

#[test]
fn active_view_follows_authored_geometry() {
    let data = draft_line(&sample().unwrap(), [800., 500., 1600., 600.], 7).unwrap();
    let doc = read(&data).unwrap();
    let view = doc.vports.get("*Active").unwrap();
    assert_eq!(view.view_center, acadrust::types::Vector2::new(800., 300.));
    assert!(view.view_height > 1600.);
    assert_eq!(doc.header.model_space_extents_max.x, 1600.);
}

#[test]
fn consecutive_drafts() {
    for base in [blank().unwrap(), sample().unwrap()] {
        let a = draft_line(&base, [10., 15., 20., 25.], 30).unwrap();
        let b = draft_line(&a, [20., 25., 35., 35.], 7).unwrap();
        assert_eq!(simple_plan::encode(&b).unwrap().last(), Some(&7));
        assert!(draft_line(&a, [10.; 4], 1).is_err());
    }
}

/// Accepted only for app-generated documents by the Android session.
pub fn append_line(bytes: &[u8], xyz: [f64; 6]) -> Result<Vec<u8>> {
    if !bytes.starts_with(b"AC1032") {
        return Err("Desteklenmeyen DWG sürümü.".into());
    }
    let [x, y, z, u, v, w] = xyz;
    if !xyz.iter().all(|a| a.is_finite() && a.abs() <= 1e8) || (x - u).hypot(y - v) < 1e-8 {
        return Err("İki farklı ve geçerli nokta seçin.".into());
    }
    let mut doc = read(bytes)?;
    doc.add_entity(EntityType::Line(Line::from_coords(x, y, z, u, v, w)))
        .map_err(|e| e.to_string())?;
    verified(&mut doc)
}
