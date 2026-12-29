//! Read-only block directory for drawings too large for a full CadDocument.
//! Keep compressed file IO outside the Java heap and decode block members on demand.
use acadrust::{
    io::dwg::dwg_stream_readers::{
        handle_reader::read_handles,
        object_reader::{common::{OBJ_APPID_CONTROL, OBJ_APPID, OBJ_BLOCK_HEADER, OBJ_LAYER, OBJ_VPORT}, tables, DwgObjectReader},
    },
    types::DxfVersion, DwgReader,
};
use std::{collections::HashMap, io::{Read, Seek, SeekFrom}};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

// A VPORT center is a displacement in display coordinates. Undo the twist
// before mapping its target plane to world XY. Keep the model and snaps in
// their original frame, even when the DWG was saved from an oblique view.
fn working_view(
    center: acadrust::types::Vector2,
    target: acadrust::types::Vector3,
    direction: acadrust::types::Vector3,
    twist: f64,
    width: f64,
    height: f64,
) -> Option<[f64; 3]> {
    use acadrust::types::{Matrix3, Vector3};
    let length = direction.length();
    if !length.is_finite() || length == 0.0 || !width.is_finite() || !height.is_finite()
        || width <= 0.0 || height <= 0.0
    {
        return None;
    }
    let axes = Matrix3::arbitrary_axis(direction) * Matrix3::rotation_z(-twist);
    let origin = target + axes * Vector3::new(center.x, center.y, 0.0);
    let horizontal = axes * Vector3::new(width, 0.0, 0.0);
    let vertical = axes * Vector3::new(0.0, height, 0.0);
    let dx = horizontal.x.abs() + vertical.x.abs();
    let dy = horizontal.y.abs() + vertical.y.abs();
    let span = dx.max(dy) * 0.5;
    (origin.x.abs() <= 1e15 && origin.y.abs() <= 1e15 && span > 1e-9 && span <= 1e15)
        .then_some([origin.x, origin.y, span])
}

#[cfg(test)]
mod camera_tests {
    use super::working_view;
    use acadrust::types::{Vector2, Vector3};

    #[test]
    fn display_center_is_relative_to_the_target_in_untwisted_axes() {
        let center = Vector2::new(4.0, -2.0);
        let target = Vector3::new(10.0, 20.0, 5.0);
        let direction = Vector3::new(0.0, 0.0, 12.0);
        let view = |twist| working_view(center, target, direction, twist, 10.0, 6.0).unwrap();
        assert_eq!(view(0.0), [14.0, 18.0, 5.0]);
        let [x, y, span] = view(std::f64::consts::FRAC_PI_2);
        assert!((x - 8.0).abs() < 1e-10 && (y - 16.0).abs() < 1e-10);
        assert!((span - 5.0).abs() < 1e-10);
    }

    #[test]
    fn oblique_target_plane_and_invalid_directions() {
        let view = |direction| {
            working_view(Vector2::new(3.0, 5.0), Vector3::ZERO, direction, 0.0, 8.0, 20.0)
        };
        let [x, y, span] = view(Vector3::new(0.0, -4.0, 3.0)).unwrap();
        assert!((x - 3.0).abs() < 1e-10 && (y - 3.0).abs() < 1e-10);
        assert!((span - 6.0).abs() < 1e-10);
        assert!(view(Vector3::ZERO).is_none());
        assert!(view(Vector3::new(f64::NAN, 1.0, 0.0)).is_none());
    }
}

pub struct Block {
    pub origin: acadrust::types::Vector3,
    pub members: Vec<u64>,
    pub external: bool,
    pub schedule: bool,
    pub(crate) order_record: Option<usize>,
}

// Scene sections are capped at 576 MiB. Keep the primitive hint in the
// unused top bit of a validated position, leaving MAX for absent handles.
const PRIMITIVE: u32 = 1 << 31;

fn primitive(code: i16) -> bool {
    use acadrust::io::dwg::dwg_stream_readers::object_reader::common::*;
    matches!(code, OBJ_LINE | OBJ_ARC | OBJ_CIRCLE | OBJ_POINT)
}

// Read inline modeler records through the AcDs segment and schema indexes.
// As in ACadRust's DWG reader, bind by owner handle, never by record order.
// Keep only ranges into one bounded section. A single referenced segment can also be borrowed.
#[derive(Default)]
pub(crate) struct RegionStore {
    bytes: Vec<u8>,
    ranges: HashMap<u64, std::ops::Range<usize>>,
}

impl RegionStore {
    fn read(bytes: Vec<u8>) -> Option<Self> {
        fn word(b: &[u8], at: usize) -> Option<usize> {
            Some(u32::from_le_bytes(b.get(at..at.checked_add(4)?)?.try_into().ok()?) as usize)
        }
        fn long(b: &[u8], at: usize) -> Option<u64> {
            Some(u64::from_le_bytes(b.get(at..at.checked_add(8)?)?.try_into().ok()?))
        }
        if bytes.len() > 8 << 20 || bytes.get(..4)? != b"jard" { return None; }
        let table = word(&bytes, 24)?;
        let count = word(&bytes, 32)?;
        if bytes.get(table..)?.get(2..8)? != b"segidx" || count > 65536 { return None; }
        let index = bytes.get(table..)?.get(48..)?.get(..12*count)?;
        let segment = |id: usize, tag: &[u8;6]| {
            if id >= count { return None; }
            let offset = usize::try_from(long(index, id*12)?).ok()?;
            let part = bytes.get(offset..)?.get(..word(index, id*12+8)?)?;
            if part.get(..2)? != [0xac,0xd5] || part.get(2..8)? != tag ||
                word(part, 8)? != id { return None; }
            Some((offset,part))
        };
        let (_, schemas) = segment(word(&bytes,36)?, b"schidx")?;
        let names = schemas.get(word(schemas,32)?.checked_mul(16)?..)?;
        let schema = names.get(4..)?.split(|b| *b == 0).take(word(names,0)?)
            .position(|s| s == b"AcDb3DSolid_ASM_Data")?;
        let (_, entries) = segment(word(&bytes,40)?, b"datidx")?;
        let n = word(entries,48)?;
        if n > 65536 { return None; }
        let mut ranges = HashMap::new();
        for row in entries.get(56..)?.get(..12*n)?.chunks_exact(12) {
            let id = word(row,0)?;
            if id == 0 || word(row,8)? != schema { continue; }
            let (offset,data) = segment(id,b"_data_")?;
            let entry = data.get(48..)?.get(word(row,4)?..)?;
            if word(entry,0)? != 20 { return None; }
            let owner = long(entry,8)?;
            let value = word(data,36)?.checked_mul(16)?.checked_add(word(entry,16)?)?;
            let field = data.get(value..)?;
            let (start, size) = if word(field,0)? == 0xbb106bb1 {
                // ACIS payload lives in a blob01 segment. Require one complete
                // chunk and cross-check the descriptor, segment and owner map.
                let size = usize::try_from(long(field,4)?).ok()?;
                if word(field,12)? != 1 || word(field,16)? != 40 ||
                    word(field,20)? != size || long(field,24)? != size as u64 ||
                    word(field,32)? != 0 || word(field,40)? != size { continue; }
                let (base, chunk) = segment(word(field,36)?, b"blob01")?;
                if long(chunk,48)? != size as u64 || long(chunk,56)? != 0 ||
                    word(chunk,64)? != 0 || word(chunk,68)? != 1 || long(chunk,72)? != size as u64 ||
                    chunk.get(80..)?.len() < size { continue; }
                (base+80, size)
            } else {
                let size = word(field,0)?;
                if field.get(4..)?.len() < size { continue; }
                (offset+value+4, size)
            };
            if !(31..=1<<20).contains(&size) { continue; }
            let blob = bytes.get(start..start+size)?;
            if !blob.starts_with(b"ACIS BinaryFile") && !blob.starts_with(b"ASM BinaryFile4") { continue; }
            if ranges.insert(owner,start..start+size).is_some() { return None; }
        }
        Some(Self { bytes, ranges })
    }

    pub(crate) fn body(&self, handle: u64) -> Option<&[u8]> {
        self.bytes.get(self.ranges.get(&handle)?.clone())
    }
}

pub struct Drawing {
    pub(crate) regions: RegionStore,
    pub objects: DwgObjectReader,
    // Only populated during read-only packet creation. Writers and catalogs
    // always receive the standard ACadRust reader with its complete index.
    scene_offsets: Vec<u32>,
    // Share the existing section only to bound worker reads before allocation.
    pub(crate) scene_data: Option<std::sync::Arc<Vec<u8>>>,
    pub(crate) spatial_class: Option<i16>,
    pub(crate) wipeout_class: Option<i16>,
    pub(crate) aec_class: Option<i16>,
    pub(crate) image_class: Option<i16>,
    pub(crate) image_definition_class: Option<i16>,
    pub(crate) multileader_class: Option<i16>,
    pub(crate) arc_dimension_class: Option<i16>,
    pub(crate) tch_dimension_class: Option<i16>,
    pub(crate) table_class: Option<i16>,
    pub(crate) layer_control: u64,
    pub blocks: HashMap<u64, Block>,
    pub model: u64,
    pub records: usize,
    pub units: u16,
    pub camera: Option<[f64; 3]>,
    pub view_twist: f64,
    pub block_control: u64,
    pub style_control: u64,
    pub(crate) current_text_style: u64,
    pub acad_app: Option<u64>,
    pub hatch_background_app: Option<u64>,
    pub(crate) code_page: u16,
    pub current_layer: u64,
    pub point_mode: u16,
    pub lineweight_display: bool,
    pub fill_mode: bool,
    pub point_size: f64,
    pub layer_ids: Vec<u64>,
}

fn read_source<R: Read + Seek>(mut source: R, allowance: usize) -> Result<Vec<u8>> {
    let size = usize::try_from(source.seek(SeekFrom::End(0))?)?;
    if size > allowance {
        return Err("Bu DWG için yeterli çalışma belleği yok.".into());
    }
    source.rewind()?;
    let mut bytes = Vec::new();
    bytes.try_reserve_exact(size)?;
    bytes.resize(size, 0);
    source.read_exact(&mut bytes)?;
    Ok(bytes)
}

// Never grow the scene index beyond two slots per record (16 MiB).
// Keep distant handles in a sparse map; abandon the optimization if more
// than a quarter of the records would need that second index.
fn scene_index(map: &HashMap<u64, i64>, length: usize) -> Result<(Vec<u32>, HashMap<u64, i64>)> {
    let mut offsets = Vec::new();
    let slots = map.len() * 2;
    if offsets.try_reserve_exact(slots).is_err() { return Ok(Default::default()); }
    offsets.resize(slots, u32::MAX);
    const OUTLIER_LIMIT: usize = 4096;
    let mut sparse = HashMap::new();
    let mut distant = 0;
    for (&id, &position) in map {
        let at = usize::try_from(position)?;
        if at >= length { return Err("Object offset outside section".into()); }
        if id < slots as u64 {
            offsets[id as usize] = at as u32;
        } else {
            distant += 1;
            if distant > map.len() / 4 { return Ok(Default::default()); }
            if distant <= OUTLIER_LIMIT { sparse.insert(id, position); }
        }
    }
    // Cap speculative storage until the density check has passed.
    if distant > OUTLIER_LIMIT {
        sparse.try_reserve(distant - sparse.len())?;
        for (&id, &position) in map {
            if id >= slots as u64 { sparse.insert(id, position); }
        }
    }
    Ok((offsets, sparse))
}

impl Drawing {
    pub fn open<R: Read + Seek>(source: R) -> Result<Self> {
        Self::open_mode(source, false, 192 << 20)
    }

    pub fn scene_packet<R: Read + Seek>(source: R) -> std::result::Result<Vec<u8>, String> {
        Self::scene_with_budget(source, 768 << 20)
    }

    pub(crate) fn scene_with_budget<R: Read + Seek>(mut source: R, headroom: usize) -> std::result::Result<Vec<u8>, String> {
        let mut signature = [0; 6];
        source.rewind().and_then(|_| source.read_exact(&mut signature)).map_err(|e| e.to_string())?;
        if matches!(&signature, b"AC1006" | b"AC1009" | b"AC1012" | b"AC1014") {
            // Pre-2000 models are fully materialized, including an internal
            // R12 stream copy. Reserve space for the document and scene.
            let allowance = headroom / 6;
            let bytes = read_source(source, allowance).map_err(|e| e.to_string())?;
            return match crate::external::legacy_display(&bytes, allowance) {
                Err(_) if &signature == b"AC1014" => {
                    let drawing = crate::foreign::indexed_r2000(bytes, true)
                        .map_err(|_| "ACadRust R14 dizinini okuyamadı.".to_string())?;
                    crate::large_packet::encode_scene(&drawing)
                }
                result => result,
            };
        }
        // The object section is shared by the reader and primitive workers.
        // Reserve at least three quarters for page decoding, records and output.
        let object_limit = (headroom / 4).min(576 << 20);
        let drawing = Self::open_mode(source, true, object_limit)
            .map_err(|_| "ACadRust büyük DWG dizinini okuyamadı.".to_string())?;
        crate::large_packet::encode_scene(&drawing)
            .map_err(|_| "ACadRust büyük DWG geometrisini hazırlayamadı.".to_string())
    }

    pub(crate) fn scene_offset(&self, id: u64) -> Option<i64> {
        match self.scene_offsets.get(usize::try_from(id).ok()?) {
            Some(&pos) => (pos != u32::MAX).then_some(i64::from(pos & !PRIMITIVE)),
            None => self.objects.offset_for(id),
        }
    }

    pub(crate) fn primitive_offset(&self, id: u64) -> Option<usize> {
        if let Some(&entry) = self.scene_offsets.get(usize::try_from(id).ok()?) {
            return (entry != u32::MAX && entry & PRIMITIVE != 0)
                .then_some((entry & !PRIMITIVE) as usize);
        }
        // Sparse handles retain the standard index. A failed probe leaves
        // the record to the coordinator, which performs the full read.
        let at = usize::try_from(self.objects.offset_for(id)?).ok()?;
        primitive(self.objects.type_code_at(at).ok()?).then_some(at)
    }

    fn open_mode<R: Read + Seek>(mut source: R, scene: bool, object_limit: usize) -> Result<Self> {
        let length = source.seek(SeekFrom::End(0))?;
        if length < 64 {
            return Err("Unsupported drawing length".into());
        }
        source.rewind()?;
        // R2000 uses an absolute section directory, before paged containers.
        let mut signature = [0; 6];
        source.read_exact(&mut signature)?;
        source.rewind()?;
        if &signature == b"AC1015" {
            let bytes = read_source(source, object_limit)?;
            return crate::foreign::indexed_r2000(bytes, scene);
        }
        let mut reader = DwgReader::from_stream(source);
        reader.options.max_section_bytes = Some(object_limit);
        reader.options.max_decompressed_bytes = Some(object_limit + (32 << 20));
        let header = reader.read_file_header()?;
        let version = match header.version_string.as_str() {
            "AC1018" => DxfVersion::AC1018,
            "AC1021" => DxfVersion::AC1021,
            "AC1024" => DxfVersion::AC1024,
            "AC1027" => DxfVersion::AC1027,
            "AC1032" => DxfVersion::AC1032,
            _ => return Err("Unsupported drawing version".into()),
        };
        if header.security_type != 0 || header.vba_project_addr != 0 {
            return Err("Unsupported container".into());
        }
        // Only request the directory and the object pages. No dependency files are opened.
        for (name, limit) in [("AcDb:Header", 1 << 20), ("AcDb:Handles", 8 << 20), ("AcDb:AcDbObjects", object_limit as u64)] {
            let mut parts = header.section_descriptors.iter().filter(|s| s.name == name);
            let part = parts.next().ok_or("Missing section")?;
            if parts.next().is_some() || part.encrypted != 0 || part.compressed_size > limit {
                return Err("Unsupported object section".into());
            }
        }
        Self::read_mode(version, header.acad_maintenance_version, header.code_page, scene, move |name| {
            if name == "AcDb:AcDsPrototype_1b" {
                let mut matching = header.section_descriptors.iter().filter(|s| s.name == name);
                let desc = matching.next().ok_or("Missing AcDs section")?;
                if matching.next().is_some() || desc.encrypted != 0 || desc.compressed_size > 8 << 20 {
                    return Err("Unsupported AcDs section".into());
                }
                reader.options.max_section_bytes = Some(object_limit.min(8 << 20));
            }
            if name == "AcDb:Classes" {
                let mut sections = header.section_descriptors.iter().filter(|s| s.name == name);
                let section = sections.next().ok_or("Missing classes")?;
                if sections.next().is_some() || section.encrypted != 0 || section.compressed_size > 1 << 20 {
                    return Err("Unsupported classes section".into());
                }
            }
            Ok(reader.get_section_buffer(name, &header)?)
        })
    }

    // HEADER, HANDLES and OBJECTS are mandatory. CLASSES is optional. Drawing
    // files and verified saves share the same object and model validation.
    pub(crate) fn read_sections(
        version: DxfVersion, maintenance: u8, code_page: u16,
        section: impl FnMut(&str) -> Result<Vec<u8>>,
    ) -> Result<Self> {
        Self::read_mode(version, maintenance, code_page, false, section)
    }

    pub(crate) fn read_mode(
        version: DxfVersion, maintenance: u8, code_page: u16, scene: bool,
        mut section: impl FnMut(&str) -> Result<Vec<u8>>,
    ) -> Result<Self> {
        if version < DxfVersion::AC1021 && !(scene && version == DxfVersion::AC1015 && code_page == 34) && !crate::external::legacy_page(code_page) {
            return Err("Unsupported text code page".into());
        }
        let vars = acadrust::io::dwg::dwg_stream_readers::header_reader::read_header(
            &section("AcDb:Header")?, version, maintenance,
        )?;
        let units = u16::try_from(vars.insertion_units)?;
        if units > 24 { return Err("Invalid drawing units".into()); }
        let handles = section("AcDb:Handles")?;
        // Every handle entry consumes at least two bytes. Only overlap maps
        // bounded by the record limit before decoding. Keep the section reader
        // and decompression budget on this thread.
        let mut early_classes = None;
        let (map, objects) = if scene && (512 * 1024..=4_000_000).contains(&handles.len())
            && std::thread::available_parallelism().is_ok_and(|n| n.get() >= 3)
        {
            std::thread::scope(|scope| -> Result<_> {
                let worker = std::thread::Builder::new().name("dwg-handles".into())
                    .spawn_scoped(scope, || read_handles(&handles).map_err(|e| e.to_string()));
                let Ok(worker) = worker else { return Ok((read_handles(&handles)?, None)); };
                // Charge even a failed optional section in the same order
                // as the serial path. None inside Some means it was tried.
                early_classes = Some(section("AcDb:Classes").ok());
                let objects = section("AcDb:AcDbObjects");
                let map = worker.join().map_err(|_| "Handle worker failed")??;
                Ok((map, Some(objects?)))
            })?
        } else {
            (read_handles(&handles)?, None)
        };
        drop(handles);
        let records = map.len();
        if !(1..=2_000_000).contains(&records) {
            return Err("Record budget exceeded".into());
        }
        // Resolve each supported class by name, rejecting duplicate names and numbers.
        let mut entity_classes = std::collections::HashSet::new();
        let (spatial_class, wipeout_class, aec_class, image_class, image_definition_class, multileader_class, arc_dimension_class, tch_dimension_class, table_class, sort_class) = (|| {
            use acadrust::io::dwg::dwg_stream_readers::{classes_reader, object_reader::common::*};
            let bytes = early_classes.unwrap_or_else(|| section("AcDb:Classes").ok())?;
            if bytes.len() > 1 << 20 { return None; }
            let classes = classes_reader::read_classes(&bytes, version, maintenance).ok()?;
            entity_classes.extend(classes.iter().filter(|c| c.is_an_entity).map(|c| c.class_number));
            let unique = |kind| {
                let mut found = classes.iter().filter(|c| dxf_name_to_type_code(&c.dxf_name) == Some(kind));
                let code = found.next()?.class_number;
                (code >= 500 && found.next().is_none()
                    && classes.iter().filter(|c| c.class_number == code).count() == 1).then_some(code)
            };
            let by_name = |name: &str| {
                let mut found = classes.iter().filter(|c| c.dxf_name == name);
                let code = found.next()?.class_number;
                (code >= 500 && found.next().is_none()
                    && classes.iter().filter(|c| c.class_number == code).count() == 1).then_some(code)
            };
            Some((unique(OBJ_SPATIALFILTER), unique(OBJ_WIPEOUT),
                by_name("AEC_MVBLOCK_REF"), by_name("IMAGE"), by_name("IMAGEDEF"), unique(OBJ_MULTILEADER),
                unique(OBJ_ARC_DIMENSION).filter(|id| entity_classes.contains(id)),
                by_name("TCH_DIMENSION2").filter(|id| entity_classes.contains(id)),
                unique(OBJ_TABLE).filter(|id| entity_classes.contains(id)), by_name("SORTENTSTABLE")))
        })().unwrap_or_default();
        let data = std::sync::Arc::new(match objects {
            Some(bytes) => bytes,
            None => section("AcDb:AcDbObjects")?,
        });
        // Optional, read last so the tighter section cap never affects objects.
        let regions = if scene && matches!(version, DxfVersion::AC1027 | DxfVersion::AC1032) {
            section("AcDb:AcDsPrototype_1b").ok().and_then(RegionStore::read).unwrap_or_default()
        } else { RegionStore::default() };
        drop(section);
        // Directory reads use offsets directly. Share the object bytes while
        // scanning the source map, then transfer the map to the indexed reader.
        let encoding = acadrust::io::dxf::code_page::encoding_from_dwg_code_page(code_page);
        let scan = DwgObjectReader::with_encoding(data.clone(), version, HashMap::new(), encoding)?;
        let mut blocks = HashMap::new();
        let mut orders = Vec::new();
        let mut model = None;
        let mut layer_ids = Vec::new();
        let mut camera = None;
        let mut active_views = 0;
        let mut view_twist = 0.0;
        let mut remaining = records;
        // Scan the flat index in handle order: adjacent handles generally
        // share object pages. Keep the original map for linked R2000 members.
        let (mut scene_offsets, sparse) = if scene && records >= 65536 && data.len() < PRIMITIVE as usize {
            scene_index(&map, data.len())?
        } else {
            Default::default()
        };
        let scattered = if scene_offsets.is_empty() { &map } else { &sparse };
        let indexed = scene_offsets.iter_mut().enumerate().filter_map(|(id, slot)| {
            (*slot != u32::MAX).then_some((id as u64, i64::from(*slot), Some(slot)))
        });
        let other = scattered.iter().map(|(&id, &offset)| (id, offset, None));
        for (id, position, slot) in indexed.chain(other) {
            let offset = usize::try_from(position)?;
            // Validate each record extent before using its primitive hint.
            let code = scan.type_code_at(offset)?;
            if let Some(slot) = slot {
                if primitive(code) { *slot |= PRIMITIVE; }
            }
            match code {
                OBJ_VPORT => {
                    let (code, mut record) = scan.read_record_at(offset)?;
                    scan.read_common_non_entity_data(&mut record, code);
                    let view = tables::read_vport(&mut record, scan.version());
                    record.check_error()?;
                    if view.name.starts_with('*') {
                        active_views += 1;
                        // Only an orthographic top view is a rigid XY transform.
                        // Never flatten an oblique model into the snap plane.
                        let d = view.view_direction;
                        view_twist = if active_views == 1 && !view.perspective &&
                            d.x == 0.0 && d.y == 0.0 && d.z > 0.0 &&
                            view.view_twist.is_finite() && view.view_twist.abs() > 1e-12 {
                            view.view_twist % std::f64::consts::TAU
                        } else { 0.0 };
                        camera = if active_views == 1 && !view.perspective {
                            working_view(
                                view.view_center, view.view_target, view.view_direction,
                                view.view_twist, view.aspect_ratio_times_height, view.view_height,
                            )
                        } else {
                            None
                        };
                    }
                    continue;
                }
                OBJ_LAYER => {
                    if layer_ids.len() >= 16384 { return Err("Layer budget exceeded".into()); }
                    layer_ids.push(id);
                    continue;
                }
                OBJ_BLOCK_HEADER => (),
                tag if Some(tag) == sort_class => {
                    if orders.len() < 65536 { orders.push((id,offset)); }
                    continue;
                }
                _ => continue,
            }
            let (code, mut record) = scan.read_record_at(offset)?;
            let meta = scan.read_common_non_entity_data(&mut record, code);
            let mut block = tables::read_block_header(&mut record, scan.version());
            if version <= DxfVersion::AC1015 {
                record.check_error()?;
                if meta.common.handle != id || id == 0 {
                    return Err("Invalid R2000 block handle".into());
                }
                let spaces = [vars.paper_space_block_handle.value(), vars.model_space_block_handle.value()];
                block.entity_handles = linked_members(&scan, &map, &entity_classes, id, spaces, &block, remaining)?;
            }
            if block.name.eq_ignore_ascii_case("*Model_Space") {
                if model.replace(id).is_some() { return Err("Duplicate model".into()); }
                if block.entity_handles.is_empty() {
                    use acadrust::io::dwg::dwg_stream_readers::object_reader::common::{is_entity_type, OBJ_BLOCK, OBJ_ENDBLK};
                    record.check_error()?;
                    if id == 0 || meta.common.handle != id || id != vars.model_space_block_handle.value() {
                        return Err("Invalid empty model identity".into());
                    }
                    // A missing ownership list must not hide live model entities.
                    for (&h, &at) in &map {
                        let at = usize::try_from(at)?;
                        let tag = scan.type_code_at(at)?;
                        if matches!(tag, OBJ_BLOCK | OBJ_ENDBLK) ||
                            (!is_entity_type(tag) && !entity_classes.contains(&tag)) { continue; }
                        let (_, mut r) = scan.read_record_at(at)?;
                        let m = scan.read_common_entity_data(&mut r, tag);
                        r.check_error()?;
                        if m.common.handle != h || m.entity_mode == 2 || (m.entity_mode == 0 && m.owner_handle == id) {
                            return Err("Inconsistent empty model".into());
                        }
                    }
                }
            }
            remaining = remaining.checked_sub(block.entity_handles.len()).ok_or("Too many block members")?;
            if blocks.len() >= 65536 { return Err("Block budget exceeded".into()); }
            blocks.insert(id, Block {
                order_record: None,
                origin: block.base_point,
                members: block.entity_handles,
                schedule: block.name.starts_with("OCC_XY_") || block.name.starts_with("OCC_XYZ_"),
                external: block.is_xref || block.is_xref_overlay,
            });
        }
        // The owner block is the first pointer after the common fields.
        // Keep just the offset. Only reachable definitions need the sort keys.
        for (handle,offset) in orders {
            let Ok((tag,mut r)) = scan.read_record_at(offset) else {continue};
            let meta = scan.read_common_non_entity_data(&mut r,tag);
            let owner = r.read_handle();
            if meta.common.handle!=handle || r.check_error().is_err() {continue;}
            if let Some(block) = blocks.get_mut(&owner) {
                block.order_record = Some(if block.order_record.is_some() {usize::MAX} else {offset});
            }
        }
        layer_ids.sort_unstable();
        let current_layer = vars.current_layer_handle.value();
        if layer_ids.binary_search(&current_layer).is_err() || !vars.point_display_size.is_finite() {
            return Err("Invalid model settings".into());
        }
        let scene_data = scene.then(|| data.clone());
        let objects = if scene_offsets.is_empty() {
            DwgObjectReader::with_encoding(data, version, map, encoding)?
        } else {
            drop(map);
            if sparse.is_empty() { scan } else {
                DwgObjectReader::with_encoding(data, version, sparse, encoding)?
            }
        };
        let mut drawing = Self { regions, scene_offsets, scene_data, code_page, block_control: vars.block_control_handle.value(), style_control: vars.style_control_handle.value(), current_text_style: vars.current_text_style_handle.value(), acad_app: None, objects, spatial_class, wipeout_class, aec_class, image_class, image_definition_class, multileader_class, arc_dimension_class, tch_dimension_class, table_class, layer_control: vars.layer_control_handle.value(), blocks, model: model.ok_or("Missing model")?, records, units, layer_ids,
            camera, view_twist, current_layer, point_mode: u16::try_from(vars.point_display_mode)?,
            lineweight_display: vars.lineweight_display,
            hatch_background_app: None,
            fill_mode: vars.fill_mode,
            point_size: vars.point_display_size };
        if let Ok((acad, background)) = applications(&drawing, vars.appid_control_handle.value()) {
            drawing.acad_app = acad;
            drawing.hatch_background_app = background;
        }
        Ok(drawing)

    }
}

// Pre-R2004 block records store endpoints only. Checking the reverse link
// against each predecessor also rejects cycles without a second handle index.
fn linked_members(
    reader: &DwgObjectReader,
    offsets: &HashMap<u64, i64>,
    entity_classes: &std::collections::HashSet<i16>,
    owner: u64,
    [paper, model]: [u64; 2],
    block: &tables::BlockHeaderData,
    remaining: usize,
) -> Result<Vec<u64>> {
    use acadrust::io::dwg::dwg_stream_readers::object_reader::common::is_entity_type;

    let (mut id, last) = match (block.first_entity_handle, block.last_entity_handle) {
        (None, None) if block.is_xref || block.is_xref_overlay => return Ok(Vec::new()),
        (Some(0), Some(0)) => return Ok(Vec::new()),
        (Some(first), Some(last)) if first != 0 && last != 0 => (first, last),
        _ => return Err("Invalid R2000 block endpoints".into()),
    };
    let mut members = Vec::new();
    let mut previous = 0;
    while members.len() < remaining {
        let offset = *offsets.get(&id).ok_or("Missing R2000 block member")?;
        let (code, mut record) = reader.read_record_at(usize::try_from(offset)?)?;
        if !is_entity_type(code) && !entity_classes.contains(&code) {
            return Err("Non-entity in R2000 block".into());
        }
        let entity = reader.read_common_entity_data(&mut record, code);
        record.check_error()?;
        let actual_owner = match entity.entity_mode {
            0 => entity.owner_handle,
            1 => paper,
            2 => model,
            _ => return Err("Invalid R2000 entity mode".into()),
        };
        if entity.common.handle != id || actual_owner != owner {
            return Err("Invalid R2000 block membership".into());
        }
        // NOLINKS omits both handles for consecutive interior members.
        if entity.prev_entity_handle.unwrap_or(id - 1) != previous {
            return Err("Broken R2000 predecessor".into());
        }
        members.push(id);
        if id == last {
            if entity.next_entity_handle != Some(0) {
                return Err("Invalid R2000 terminal member".into());
            }
            return Ok(members);
        }
        previous = id;
        id = match entity.next_entity_handle {
            Some(0) => return Err("Truncated R2000 block".into()),
            Some(next) => next,
            None => id.checked_add(1).ok_or("R2000 handle overflow")?,
        };
    }
    Err("Too many R2000 block members".into())
}

fn applications(d: &Drawing, control: u64) -> Result<(Option<u64>, Option<u64>)> {
    let o = &d.objects;
    let (tag, mut r) = o.read_record_at(d.scene_offset(control).ok_or("Missing application record")? as usize)?;
    if tag != OBJ_APPID_CONTROL || o.read_common_non_entity_data(&mut r, tag).common.handle != control {
        return Err("Invalid APPID control".into());
    }
    let table = tables::read_table_control(&mut r);
    r.check_error()?;
    if table.entry_handles.len() > 16384 { return Err("Excessive APPID count".into()); }
    let mut found = None;
    let mut background = None;
    let mut ambiguous_background = false;
    for h in table.entry_handles {
        let (tag, mut r) = o.read_record_at(d.scene_offset(h).ok_or("Missing application record")? as usize)?;
        if tag != OBJ_APPID || o.read_common_non_entity_data(&mut r, tag).common.handle != h {
            return Err("Invalid APPID".into());
        }
        let app = tables::read_appid(&mut r, o.version());
        r.check_error()?;
        if app.name.eq_ignore_ascii_case("ACAD") && found.replace(h).is_some() {
            return Err("Duplicate ACAD application".into());
        }
        if app.name.eq_ignore_ascii_case("HATCHBACKGROUNDCOLOR") {
            ambiguous_background |= background.replace(h).is_some();
        }
    }
    Ok((found, background.filter(|_| !ambiguous_background)))
}
