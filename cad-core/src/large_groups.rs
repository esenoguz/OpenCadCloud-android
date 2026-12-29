//! Native model references and their private block definitions share one save.
use super::*;
use acadrust::{document::HeaderVariables, entities::Dimension,
    io::dwg::dwg_stream_readers::object_reader::common::{
        OBJ_DIMSTYLE, OBJ_DIMENSION_LINEAR, OBJ_DIMENSION_ALIGNED, OBJ_INSERT, OBJ_BLOCK, OBJ_ENDBLK
    }, tables::BlockRecord};

pub(super) enum Request<'a> {
    Clouds(&'a [u8], usize),
    Dimension(&'a [u8]),
    Table(&'a [u8], usize, Option<u64>),
}

pub fn append_clouds(input: &[u8], packet: &[u8]) -> Result<Vec<u8>> {
    let count = usize::from(u16::from_le_bytes(packet.get(1..3).ok_or("Missing cloud count")?.try_into()?));
    if packet[0] != 0 || !(1..=256).contains(&count) || packet.len() > 384*1024 {
        return Err("Expected new clouds".into());
    }
    write_copy(input, vec![], HashSet::new(), vec![], Some(Request::Clouds(packet,count)))
}

pub fn append_dimension(input: &[u8], packet: &[u8]) -> Result<Vec<u8>> {
    if packet.first() != Some(&0) { return Err("Expected new dimension".into()); }
    write_copy(input, vec![], HashSet::new(), vec![], Some(Request::Dimension(packet)))
}

pub fn append_table(input: &[u8], packet: &[u8]) -> Result<Vec<u8>> {
    if packet.first() != Some(&0) || packet.len() > 32778 { return Err("Expected new table".into()); }
    let count = crate::table_note::record_count(packet)?;
    write_copy(input, vec![], HashSet::new(), vec![], Some(Request::Table(packet,count,None)))
}

impl Request<'_> {
    pub(super) fn records(&self) -> usize {
        match self {
            Self::Clouds(_, n) => 6 * n,
            Self::Dimension(_) => 8,
            Self::Table(_, n, _) => *n,
        }
    }

    pub(super) fn model_ids(&self, first: u64) -> Vec<u64> {
        match self {
            Self::Clouds(_,n) => (0..*n as u64).map(|i| first+6*i+5).collect(),
            Self::Dimension(_) => vec![first],
            Self::Table(_,n,id) => vec![id.unwrap_or(first + *n as u64 - 1)],
        }
    }

    fn definitions(&self, first:u64) -> Vec<u64> {
        match self {
            Self::Clouds(_,n) => (0..*n as u64).map(|i| first+6*i).collect(),
            Self::Dimension(_) => vec![first+1],
            Self::Table(..) => vec![first],
        }
    }

    fn members(&self, block: u64) -> std::ops::Range<u64> {
        let count = match self {
            Self::Dimension(_) => 4,
            Self::Clouds(..) => 2,
            Self::Table(_,n,_) => *n as u64 - 4,
        };
        block + 2..block + 2 + count
    }

    pub(super) fn visible_ids(&self, first:u64) -> Vec<u64> {
        let mut ids = self.model_ids(first);
        for block in self.definitions(first) { ids.extend(self.members(block)); }
        ids.sort_unstable();
        ids
    }

    pub(super) fn prepare(&self, doc:&mut CadDocument, vars:&HeaderVariables,
        o:&DwgObjectReader, src:&[u8], map:&Map) -> Result<Vec<u8>> {
        let seed = vars.handle_seed;
        let control = vars.block_control_handle;
        let (updated, ordinal) = control::append_blocks(o,src,map,control.value(),&self.definitions(seed))?;
        self.populate(doc, vars, o, src, map, seed, ordinal)?;
        Ok(updated)
    }

    pub(super) fn populate(&self, doc:&mut CadDocument, vars:&HeaderVariables,
        o:&DwgObjectReader, src:&[u8], map:&Map, seed:u64, ordinal:usize) -> Result<()> {
        let control=vars.block_control_handle;
        let layer = match self {
            Self::Clouds(..) => crate::cloud_note::LAYER,
            Self::Dimension(_) => crate::dim_note::LAYER,
            Self::Table(..) => crate::table_note::LAYER,
        };
        crate::ensure_draft_layer(doc,layer)?;
        doc.assign_table_entry_handles();
        // The donor maps layer 0 to the source placement, including block markers.
        let placement = doc.layers.get("0").ok_or("Missing donor layer")?.handle;
        doc.layers.get_mut(layer).ok_or("Missing annotation layer")?.handle = placement;
        doc.block_records.set_handle(control);
        text::prepare(doc,&mut [],o,src,map,vars.style_control_handle.value())?;
        if matches!(self,Self::Dimension(_)) {
            let style = vars.current_dimstyle_handle;
            let (raw,hb) = version_frame(o.dxf_version(), src,*map.get(&style.value()).ok_or("Missing dimension style")?)?;
            let (tag,mut r) = o.read_raw_record(raw,hb)?;
            if tag != OBJ_DIMSTYLE || o.read_common_non_entity_data(&mut r,tag).common.handle != style.value() {
                return Err("Invalid dimension style".into());
            }
            r.check_error()?;
            doc.dim_styles.get_mut("Standard").ok_or("Missing donor dimstyle")?.handle = style;
            doc.header.current_dimstyle_handle = style;
            doc.header.text_height = vars.text_height;
            let app = acad_id(o,src,map,vars.appid_control_handle.value())?;
            doc.app_ids.get_mut("ACAD").ok_or("Missing donor ACAD")?.handle = Handle::new(app);
            // ACadRust numbers anonymous BLOCK markers by position in BLOCK_CONTROL.
            // Only the eight new records are copied out of this temporary document.
            if ordinal > 16384 {return Err("Dimension definition limit".into());}
            for i in 0..ordinal {
                let mut slot = BlockRecord::new(format!("OCC_SLOT_{i}"));
                slot.handle = Handle::new(seed + 16 + 3*i as u64);
                slot.block_entity_handle = Handle::new(slot.handle.value()+1);
                slot.block_end_handle = Handle::new(slot.handle.value()+2);
                doc.block_records.add(slot)?;
            }
        }
        if matches!(self, Self::Table(..)) { doc.header.text_height = vars.text_height; }
        doc.header.handle_seed = seed;
        match self {
            Self::Clouds(payload,_) => crate::cloud_note::apply_in(doc,payload)?,
            Self::Dimension(payload) => crate::dim_note::apply_in(doc,payload)?,
            Self::Table(payload,_,None) => crate::table_note::apply_in(doc,payload)?,
            Self::Table(payload,_,Some(id)) => crate::table_note::rebuild(doc,*id,payload)?,
        }
        let allocated = self.records() - usize::from(matches!(self,Self::Table(_,_,Some(_))));
        let model_ids = self.model_ids(seed);
        let expected_seed = (seed + allocated as u64).max(model_ids.last().copied().unwrap_or(0)+1);
        if doc.header.handle_seed != expected_seed ||
            !doc.model_space_entities().map(|e| e.common().handle.value()).eq(model_ids) {
            return Err("Unexpected group allocation".into());
        }
        Ok(())
    }

    pub(super) fn verify(&self,drawing:&crate::large_drawing::Drawing, doc:&CadDocument, vars:&HeaderVariables) -> Result<()> {
        self.verify_at(drawing,doc,vars,vars.handle_seed,None)
    }

    pub(super) fn verify_at(&self,drawing:&crate::large_drawing::Drawing, doc:&CadDocument, vars:&HeaderVariables, seed:u64, position:Option<usize>) -> Result<()> {
        let reader = &drawing.objects;
        let placement = doc.layers.get("0").ok_or("Missing verification layer")?.handle.value();
        let dimension = matches!(self,Self::Dimension(_));
        let control=vars.block_control_handle.value();
        let offset=reader.offset_for(control).ok_or("Missing saved block control")?;
        let (kind,mut record)=reader.read_record_at(offset as usize)?;
        if kind!=acadrust::io::dwg::dwg_stream_readers::object_reader::common::OBJ_BLOCK_CONTROL ||
            reader.read_common_non_entity_data(&mut record,kind).common.handle!=control {
            return Err("Wrong saved block control".into());
        }
        let table=tables::read_block_control(&mut record);
        record.check_error()?;
        let definitions=self.definitions(seed);
        let ordinal = position.unwrap_or_else(|| table.entry_handles.len().saturating_sub(definitions.len()));
        if table.entry_handles.get(ordinal..ordinal+definitions.len()) != Some(definitions.as_slice()) || table.model_space_handle!=drawing.model {
            return Err("Missing annotation definitions".into());
        }
        for (block,model) in definitions.into_iter().zip(self.model_ids(seed)) {
            let members = self.members(block);
            let end = members.end;
            let read = |h| -> Result<_> {
                let offset=reader.offset_for(h).ok_or("Missing group record")?;
                Ok(reader.read_record_at(offset as usize)?)
            };
            let (tag,mut r)=read(block)?;
            let meta=reader.read_common_non_entity_data(&mut r,tag);
            let header=tables::read_block_header(&mut r,reader.version());
            r.check_error()?;
            let links=if dimension {vec![]} else {vec![model]};
            if tag!=OBJ_BLOCK_HEADER || meta.common.handle!=block || meta.owner_handle!=vars.block_control_handle.value()
                || header.block_entity_handle!=block+1 || header.endblk_handle!=end || header.insert_handles!=links
                || !drawing.blocks.get(&block).ok_or("Missing saved block")?.members.iter().copied().eq(members) {
                return Err("Private block ownership changed".into());
            }
            for h in (block + 1..=end).chain([model]) {
                let (kind,mut r)=read(h)?;
                let common=reader.read_common_entity_data(&mut r,kind);
                if common.common.handle!=h || common.layer_handle!=placement || common.invisible ||
                    (if h==model {common.entity_mode!=2} else {common.owner_handle!=block}) {
                    return Err(format!("Invalid group placement {h:x}").into());
                }
                if h==block+1 || h==end {
                    if kind!=if h==end {OBJ_ENDBLK} else {OBJ_BLOCK} {return Err("Wrong marker".into());}
                    if h==block+1 {
                        let name=r.read_variable_text();
                        if dimension {
                            if header.name!="*D" || name!=format!("*D{ordinal}") {
                                return Err("Anonymous dimension index changed".into());
                            }
                        } else if matches!(self,Self::Table(..)) {
                            if name!=header.name || ![format!("OCC_XY_{block}"),format!("OCC_XYZ_{block}")].contains(&name) {
                                return Err("Table marker name changed".into());
                            }
                        } else if name!=header.name || !name.starts_with(&format!("CGMARKUP_{block:X}_T")) {
                            return Err("Cloud marker name changed".into());
                        }
                    }
                    r.check_error()?;
                    continue;
                }
                let entity=doc.get_entity(Handle::new(h)).ok_or("Missing group member")?;
                let expected=entity.common();
                if common.color!=expected.color || common.line_weight!=expected.line_weight.to_dwg_index() ||
                    common.common.eed_raw!=expected.extended_data.raw_dwg_eed {return Err("Group appearance changed".into());}
                let version=reader.version();
                let dxf=reader.dxf_version();
                let valid=match entity {
                    EntityType::Insert(insert) if kind==OBJ_INSERT => {
                        let v=entities::read_insert(&mut r,version);
                        v.block_handle==block && !v.has_attribs && v.insert_point==insert.insert_point && v.normal==acadrust::types::Vector3::UNIT_Z &&
                            [v.x_scale,v.y_scale,v.z_scale,v.rotation]==[1.,1.,1.,0.]
                    }
                    EntityType::Dimension(d) => {
                        let actual = match &**d {
                            Dimension::Linear(e) if kind==OBJ_DIMENSION_LINEAR => {
                                let v=entities::read_dimension_linear(&mut r,version,dxf);
                                if (v.first_point,v.second_point,v.definition_point,v.rotation)!=(e.first_point,e.second_point,e.definition_point,e.rotation) {return Err("Linear geometry changed".into());}
                                v.common
                            }
                            Dimension::Aligned(e) if kind==OBJ_DIMENSION_ALIGNED => {
                                let v=entities::read_dimension_aligned(&mut r,version,dxf);
                                if (v.first_point,v.second_point,v.definition_point)!=(e.first_point,e.second_point,e.definition_point) {return Err("Aligned geometry changed".into());}
                                v.common
                            }
                            _=>return Err("Invalid dimension type".into())
                        };
                        actual.block_handle==block && actual.dimstyle_handle==vars.current_dimstyle_handle.value() &&
                            actual.actual_measurement==d.base().actual_measurement
                    }
                    EntityType::Line(e) if kind==OBJ_LINE => {
                        let line=entities::read_line(&mut r,version);
                        line.start==e.start && line.end==e.end
                    }
                    EntityType::MText(e) if kind==OBJ_MTEXT => {
                        let mut expected=e.clone();
                        if dxf < DxfVersion::AC1021 {
                            // R2000 and R2004 omit this field. The outline is verified separately.
                            expected.rectangle_height = Some(0.);
                        } else {
                            expected.rectangle_height.get_or_insert(0.);
                        }
                        expected.dwg_x_direction.get_or_insert(acadrust::types::Vector3::UNIT_X);
                        text::verify(entities::read_mtext(&mut r,version,dxf),&expected,doc.header.current_text_style_handle.value())?;
                        true
                    }
                    EntityType::LwPolyline(e) if kind==OBJ_LWPOLYLINE => {
                        let v=entities::read_lwpolyline(&mut r,version);
                        v.flag & 0x200 != 0 && v.vertices.len()==32 && v.vertices.iter().zip(&e.vertices)
                            .all(|(a,b)| [a.x,a.y,a.bulge]==[b.location.x,b.location.y,b.bulge])
                    }
                    _=>false,
                };
                r.check_error()?;
                if !valid {return Err(format!("Changed annotation record {h:x}").into());}
            }
            if reader.dxf_version() < DxfVersion::AC1021 && matches!(self, Self::Clouds(..))
                && crate::large_cloud::candidate(drawing, model)?.is_none() {
                return Err("Cannot recover saved legacy cloud bounds".into());
            }
        }
        Ok(())
    }
}
