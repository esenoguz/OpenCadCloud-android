//! Only mutate complete native groups produced by our own block writer.
//! The drawing index is dropped before section extraction to bound peak memory.
use super::*;
use super::groups::Request;
use crate::large_drawing::Drawing;
use acadrust::io::dxf::code_page::{dwg_code_page_name, encoding_from_dwg_code_page};
use acadrust::{document::HeaderVariables,
    io::dwg::dwg_stream_readers::object_reader::common::OBJ_BLOCK_CONTROL};

pub fn change_cloud(input:&[u8], packet:&[u8]) -> Result<Vec<u8>> {
    change(input,packet,Kind::Cloud)
}
pub fn change_dimension(input:&[u8], packet:&[u8]) -> Result<Vec<u8>> {
    change(input,packet,Kind::Dimension)
}
pub fn change_table(input:&[u8], packet:&[u8]) -> Result<Vec<u8>> {
    change(input,packet,Kind::Table)
}

#[derive(Clone,Copy,PartialEq)]
enum Kind { Cloud, Dimension, Table }

struct Group {
    layer:u64,
    block:u64,
    model:u64,
    ordinal:usize,
    packet:Vec<u8>,
    kind:Kind,
    count:usize,
}

impl Group {
    fn request(&self) -> Request<'_> {
        match self.kind {
            Kind::Dimension => Request::Dimension(&self.packet),
            Kind::Cloud => Request::Clouds(&self.packet,1),
            Kind::Table => Request::Table(&self.packet,self.count,Some(self.model)),
        }
    }

    fn first(&self)->u64 { self.block - u64::from(self.kind == Kind::Dimension) }

    // A table INSERT keeps its identity even after a new block is allocated.
    fn definition(&self)->std::ops::Range<u64> { self.block..self.block+self.count as u64-1 }
    fn ids(&self)->impl Iterator<Item=u64> { self.definition().chain([self.model]) }
    fn contains(&self,h:u64)->bool { h==self.model || self.definition().contains(&h) }

    fn identify(d:&Drawing, model:u64, kind:Kind, entries:&[u64])->Result<Self> {
        let members=&d.blocks.get(&d.model).ok_or("Missing model")?.members;
        if !(256..=u32::MAX as u64).contains(&model) || !members.contains(&model) {
            return Err("Not in model space".into());
        }
        let (block,packet,count,layer)=match kind {
            Kind::Dimension => {
                let (_,packet,layer)=crate::large_dimension::candidate(d,model)?.ok_or("Unsupported dimension")?;
                (model+1,packet,8,layer)
            }
            Kind::Cloud => {
                let (_,packet,layer)=crate::large_cloud::candidate(d,model)?.ok_or("Unsupported cloud")?;
                (model-5,packet,6,layer)
            }
            Kind::Table => {
                let (_,packet,block,layer)=crate::large_table::candidate(d,model)?.ok_or("Unsupported schedule")?;
                let count=crate::table_note::record_count(&packet)?;
                (block,packet,count,layer)
            }
        };
        let ordinal=entries.iter().position(|&h|h==block).ok_or("Missing definition")?;
        if block<256 || block>u32::MAX as u64-count as u64 || (block..block+count as u64-1).contains(&model) {
            return Err("Invalid annotation range".into());
        }
        Ok(Self{block,model,ordinal,packet,kind,count,layer})
    }

    fn replacement(&self, command:&[u8], seed:u64)->Result<Self> {
        let mut packet=if self.kind==Kind::Cloud {self.packet[..11].to_vec()} else {vec![0;9]};
        packet.extend_from_slice(&command[9..]);
        let count=if self.kind==Kind::Table {crate::table_note::record_count(&packet)?} else {self.count};
        let block=if count==self.count {self.block} else {seed};
        Ok(Self{block,layer:self.layer,model:self.model,ordinal:self.ordinal,packet,kind:self.kind,count})
    }
}

fn directory(d:&Drawing)->Result<Vec<u64>> {
    let o=&d.objects;
    let offset=o.offset_for(d.block_control).ok_or("Missing block table")?;
    let (tag,mut r)=o.read_record_at(offset as usize)?;
    if tag!=OBJ_BLOCK_CONTROL || o.read_common_non_entity_data(&mut r,tag).common.handle!=d.block_control {
        return Err("Invalid block table".into());
    }
    let table=tables::read_block_control(&mut r);
    r.check_error()?;
    if table.model_space_handle!=d.model || table.entry_handles.len()>65534 {
        return Err("Unexpected block directory".into());
    }
    Ok(table.entry_handles)
}

struct Source<'a> {
    vars:&'a HeaderVariables,
    reader:&'a DwgObjectReader,
    code_page:u16,
    objects:&'a [u8],
    map:&'a Map,
    chain:Option<&'a [u64]>,
}

impl Source<'_> {
    fn raw_record<'a>(&self, data:&'a [u8], offset:i64)->Result<&'a [u8]> {
        if self.reader.dxf_version() < DxfVersion::AC1024 {
            legacy::raw(data,offset)
        } else {
            record(data,offset)
        }
    }

    fn generate(&self, group:&Group, ordinal:usize, prove:bool)
        ->Result<(CadDocument,Vec<(u64,Vec<u8>)>)> {
        let mut doc=CadDocument::with_version(self.reader.dxf_version());
        doc.header.code_page=dwg_code_page_name(self.code_page).into();
        doc.layers.get_mut("0").ok_or("Missing default layer")?.handle=Handle::new(group.layer);
        group.request().populate(&mut doc,self.vars,self.reader,self.objects,self.map,group.first(),ordinal)?;
        let (data,offsets,_,_)=DwgObjectWriter::new(&doc)?.write();
        let mut records=Vec::new();
        for h in group.ids() {
            let offset=offsets.iter().find(|v|v.0==h).ok_or("Missing annotation member")?.1;
            let raw=self.raw_record(&data,offset as i64)?;
            if prove {
                let at=*self.map.get(&h).ok_or("Missing original member")?;
                version_frame(self.reader.dxf_version(),self.objects,at)?;
                let original=self.raw_record(self.objects,at)?;
                // The donor has one model entity. Only that entity can have
                // different model neighbors in the source drawing.
                let normalized;
                let original=if let Some(members)=self.chain.filter(|_| h==group.model) {
                    let i=members.iter().position(|&id|id==h).ok_or("Missing group in model chain")?;
                    normalized=r2000::linked(original,h,r2000::neighbors(members,i),(0,0))?;
                    normalized.as_slice()
                } else {original};
                if original!=raw {return Err(format!("Noncanonical annotation {h:x}").into());}
            } else if let Some(members)=self.chain.filter(|_| h==group.model) {
                records.push((h,r2000::indexed_donor(raw,h,&[h],members)?));
            } else {records.push((h,raw.to_vec()));}
        }
        Ok((doc,records))
    }
}

fn change(input:&[u8],packet:&[u8],kind:Kind)->Result<Vec<u8>> {
    let base=if kind==Kind::Cloud {9} else {10};
    let limit=if kind==Kind::Table {32778} else {4096};
    if packet.len()<base || packet.len()>limit || !matches!(packet[0],1|2)
        || (packet[0]==2)!=(packet.len()==base) {
        return Err("Invalid group command".into());
    }
    let deleting=packet[0]==2;
    let target=u64::from_le_bytes(packet[1..9].try_into()?);
    let reference=target.checked_add(if kind==Kind::Cloud {3} else {0}).ok_or("Invalid group handle")?;
    let mut drawing=Drawing::open(Cursor::new(input))?;
    let mut entries=directory(&drawing)?;
    let old=Group::identify(&drawing,reference,kind,&entries)?;
    let ordinal=old.ordinal;
    // A removal can move only one later definition. Never renumber an
    // unrelated source drawing's anonymous block or alter its picture.
    let mut moved=None;
    if deleting {
        entries.swap_remove(ordinal);
        if let Some(&last)=entries.get(ordinal) {
            let o=&drawing.objects;
            let (tag,mut r)=o.read_record_at(o.offset_for(last).ok_or("Missing final block")? as usize)?;
            if tag!=OBJ_BLOCK_HEADER || o.read_common_non_entity_data(&mut r,tag).common.handle!=last {
                return Err("Unexpected final definition".into());
            }
            let b=tables::read_block_header(&mut r,o.version());
            r.check_error()?;
            if b.name.starts_with('*') {
                if b.name!="*D" || last==0 {return Err("Cannot renumber source block".into());}
                let mut shifted=Group::identify(&drawing,last-1,Kind::Dimension,&entries)?;
                shifted.ordinal=entries.len();
                moved=Some(shifted);
            }
        }
    }
    let chain=if drawing.objects.dxf_version()==DxfVersion::AC1015 {
        Some(drawing.blocks.remove(&drawing.model).ok_or("Missing R2000 model")?.members)
    } else {None};
    drop(drawing);
    let mut parts=open_parts(input)?;
    let vars=read_header(parts.data.get(HEADER).ok_or("Missing header")?,parts.version,parts.maintenance)?;
    let model=vars.model_space_block_handle.value();
    let control=vars.block_control_handle.value();
    let layer=vars.current_layer_handle.value();
    let objects=parts.data.get(OBJECTS).ok_or("Missing objects")?;
    let handles=parts.data.get(HANDLES).ok_or("Missing handles")?;
    if handles.len()>8<<20 {return Err("Handle section limit".into());}
    let mut map=read_handles(handles)?;
    if map.len()>MEMBERS || vars.handle_seed>u32::MAX as u64 ||
        map.iter().any(|(&h,&off)| h==0 || h>=vars.handle_seed || off<0 || off as usize>=objects.len()) {
        return Err("Invalid source directory".into());
    }
    let encoding=encoding_from_dwg_code_page(parts.code_page);
    let reader=DwgObjectReader::with_encoding(Vec::new(),parts.version,HashMap::new(),encoding)?;
    validate_layer(&reader,objects,&map,old.layer)?;
    let source=Source{vars:&vars,reader:&reader,code_page:parts.code_page,objects,map:&map,chain:chain.as_deref()};
    source.generate(&old,old.ordinal,true)?;
    let cuts=if deleting {HashSet::from([old.model])} else {HashSet::new()};
    let mut writes=Vec::new();
    let mut verified=None;
    let mut next=None;
    let mut new_header=None;
    let mut next_seed=vars.handle_seed;
    if deleting {
        writes.push((control,control::remove_block(&reader,objects,&map,control,old.block,ordinal)?));
        if let Some(last)=&moved {
            if last.ids().any(|h|old.contains(h)) {return Err("Overlapping definitions".into());}
            source.generate(last,last.ordinal,true)?;
            let (doc,records)=source.generate(last,ordinal,false)?;
            let marker=last.block+1;
            writes.push(records.into_iter().find(|v|v.0==marker).ok_or("Missing shifted marker")?);
            verified=Some(doc);
        }
    } else {
        let updated=old.replacement(packet,vars.handle_seed)?;
        if updated.block!=old.block {
            next_seed=updated.definition().end;
            if next_seed>u32::MAX as u64 || map.len()-old.count+updated.count>MEMBERS {
                return Err("Table identity budget exceeded".into());
            }
            new_header=Some(wide_seed_patch(parts.data.get(HEADER).ok_or("Missing header")?,
                parts.version,parts.maintenance,next_seed)?);
            entries[ordinal]=updated.block;
            writes.push((control,control::replace_block(&reader,objects,&map,control,old.block,updated.block,ordinal)?));
        }
        let (doc,records)=source.generate(&updated,ordinal,false)?;
        for (h,bytes) in records {
            if let Some(&offset)=map.get(&h) {
                if source.raw_record(objects,offset)?==bytes {continue;}
            }
            writes.push((h,bytes));
        }
        next=Some(updated);
        verified=Some(doc);
    }
    // Patch the linked owner and surviving neighbors only after proving
    // every original record, including any shifted dimension marker.
    let mut edited_index=None;
    let members=if let Some(before)=chain {
        if deleting {
            r2000::indexed_chain(&mut parts,&mut map,model,&before,&[],&cuts)?
        } else {
            edited_index=Some(before.iter().position(|&h|h==old.model).ok_or("Missing group in model chain")?);
            before
        }
    } else {
        let (owner,members)=append_owner(&reader,objects,&map,model,&[],&cuts)?;
        if deleting {writes.push((model,owner));}
        members
    };
    let objects=&parts.data[OBJECTS];
    let (previous,following)=edited_index.map_or((0,0),|i|r2000::neighbors(&members,i));
    let resized=new_header.is_some();
    let mut links=sort_table::LinkCheck::new(&parts,model,HashSet::from([old.model]),deleting);
    for (&h,&at) in &map {
        if old.contains(h) {continue;}
        if !deleting && (h==model || (!resized && h==control)) {continue;}
        let normalized=if let Some(index)=edited_index.filter(|_| h==previous || h==following) {
            r2000::without_chain(legacy::raw(objects,at)?,h,&members,index)?
        } else {None};
        let (data,hb)=if let Some(raw)=normalized.as_deref() {
            version_frame(parts.version,raw,0)?
        } else if (h==model && deleting && parts.version!=DxfVersion::AC1015) || (h==control && (deleting||resized)) {
            let raw=&writes.iter().find(|item|item.0==h).ok_or("Missing updated owner")?.1;
            version_frame(parts.version,raw,0)?
        } else {version_frame(parts.version,objects,at)?};
        links.check(&reader,data,hb,h,|id|old.definition().contains(&id))?;
    }
    if let Some(patch)=links.patch {writes.push(patch);}
    if deleting || resized {
        for id in old.definition() {map.remove(&id).ok_or("Missing retired record")?;}
        if deleting {map.remove(&old.model).ok_or("Missing retired model entity")?;}
    }
    if let Some(header)=new_header { parts.data.insert(HEADER.into(),header); }
    let objects=parts.data.get_mut(OBJECTS).ok_or("Missing objects")?;
    for (h,data) in writes {
        if objects.len()+data.len()>192<<20 {return Err("Object cap".into());}
        map.insert(h,objects.len() as i64);
        objects.extend(data);
    }
    if parts.version==DxfVersion::AC1015 {
        r2000::metadata(&mut parts,map.len(),vars.handle_seed,next_seed)?;
    }
    let (result,reopened)=repack(parts,map)?;
    if reopened.model!=model || reopened.current_layer!=layer || directory(&reopened)?!=entries
        || reopened.blocks.get(&model).ok_or("Missing model")?.members!=members
        || ((deleting || resized) && old.definition().any(|h|reopened.objects.offset_for(h).is_some()))
        || (deleting && reopened.objects.offset_for(old.model).is_some()) {
        return Err("Group membership changed unexpectedly".into());
    }
    let mut required=Vec::new();
    if let Some(doc)=verified {
        let group=moved.as_ref().or(next.as_ref()).ok_or("Missing group verification")?;
        let request=group.request();
        request.verify_at(&reopened,&doc,&vars,group.first(),Some(ordinal))?;
        required=request.visible_ids(group.first());
        Group::identify(&reopened,group.model,group.kind,&entries)?;
    }
    crate::large_packet::encode_checked(&reopened,&required)?;
    Ok(result)
}


#[cfg(test)]
#[path = "large_group_layer_test.rs"]
mod layer_test;
