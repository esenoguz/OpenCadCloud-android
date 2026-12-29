//! Generated large-model append and independent full-document readback.
use acadrust::{CadDocument, DwgReader, DwgWriter, EntityType, entities::Line, types::DxfVersion};
use std::io::Cursor;

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
#[path = "../src/foreign_dependency.rs"]
mod dependency;

// A synthetic opaque payload exercises the same descriptor and page sizes
// without storing a user drawing or opening any external reference.
fn with_dependency(source: &[u8]) -> Result<Vec<u8>> {
    use acadrust::io::dwg::DwgFileHeaderWriterAC18;
    let mut reader = DwgReader::from_stream(Cursor::new(source));
    let h = reader.read_file_header()?;
    let mut result = Cursor::new(Vec::new());
    let mut writer = DwgFileHeaderWriterAC18::new(DxfVersion::AC1024,h.acad_maintenance_version,&mut result)?;
    writer.set_code_page(h.code_page);
    let mut page = vec![0;3072];
    page[0] = 1; // One UTF-16 feature, no external files.
    page[4..8].copy_from_slice(&256u32.to_le_bytes());
    page[8..264].fill(0x53);
    writer.add_section(&mut result,dependency::NAME,&page,false,3072)?;
    for section in &h.section_descriptors {
        if section.name == dependency::NAME { continue; }
        let mut data = if section.page_count == 0 {
            Vec::new()
        } else { reader.get_section_buffer(&section.name,&h)? };
        data.resize(section.compressed_size as usize,0);
        let preview = section.name == "AcDb:Preview";
        if preview { data.resize(29871, 0); }
        let size = if preview { 30720 } else { section.decompressed_size as usize };
        writer.add_section(&mut result,&section.name,&data,!preview,size)?;
    }
    let start = result.position() as usize;
    writer.write_file(&mut result)?;
    let mut bytes = result.into_inner();
    dependency::restore(&mut bytes[start..],2962,3072)?;
    let at = bytes.windows(128).position(|w| w == [0x53;128]).ok_or("Missing payload")? - 8;
    dependency::verify_page(&bytes,at,&bytes[at..at+3072])?;
    bytes[at] ^= 1;
    assert!(dependency::verify_page(&bytes,at,&bytes[at..at+3072]).is_err());
    bytes[at] ^= 1;
    Ok(bytes)
}

fn draft_sequence(mut bytes: Vec<u8>, count: usize) -> Result<Vec<u8>> {
    use cad_core::foreign::large::{append_boxes, append_path};
    for closed in [false,true] {
        let mut command = vec![0;9];
        command.extend([3, u8::from(closed)]);
        let x = if closed { 5000. } else { 3500. };
        for v in [x,0f64,x+300.,300.,x+600.,0.] {
            command.extend(v.to_le_bytes());
        }
        bytes = append_path(&bytes,&command)?;
    }
    for (mode, x, note) in [(0x8001u16,6500., "Kat 1"),(1,8000., "Ölçü 2")] {
        let mut command = mode.to_le_bytes().to_vec();
        for v in [x,0f64,x+600.,300.] { command.extend(v.to_le_bytes()); }
        command.push(30);
        command.extend((note.len() as u16).to_le_bytes());
        command.extend(note.as_bytes());
        bytes = append_boxes(&bytes,&command)?;
    }
    let doc = DwgReader::from_stream(Cursor::new(&bytes)).read()?;
    let members = doc.model_space_entities().collect::<Vec<_>>();
    assert_eq!(members.len(), count+5);
    for (index,closed,n) in [(0,false,3),(1,true,3),(4,true,4)] {
        let EntityType::LwPolyline(p) = members[count+index] else {panic!("Missing path")};
        assert_eq!((p.is_closed,p.vertices.len()),(closed,n));
        assert!(p.common.extended_data.raw_dwg_eed.is_empty());
    }
    for (index,note) in [(2,"Kat 1"),(3,"Ölçü 2")] {
        let EntityType::MText(t) = members[count+index] else {panic!("Missing MTEXT")};
        assert_eq!(t.value.starts_with("{}"),index == 2);
        assert!(t.value.contains(note));
        assert!(t.style.eq_ignore_ascii_case("Standard"));
    }
    println!("Verified open and closed paths, standalone and framed MTEXT, {} members",members.len());
    Ok(bytes)
}

// One generated drawing covers identity-preserving replacements and deletions.
// Keep the edited drawing for tablet selection, exercise removal in memory.
fn edit_sequence(input: Vec<u8>, count: usize) -> Result<Vec<u8>> {
    use cad_core::{foreign::large,large_drawing::Drawing,large_draft};
    let source = large::append_line(&input,[-4.,1.,-1.,1.],3)?;
    drop(input);
    let d = Drawing::open(Cursor::new(&source))?;
    let members = &d.blocks[&d.model].members;
    let line = members[count+5];
    let path = members[count];
    let frame = members[count+4];
    let json: serde_json::Value = serde_json::from_slice(&large_draft::catalog(&d)?)?;
    let listed = |h| json.as_array().unwrap().iter().any(|v| v["handle"].as_str()
        .is_some_and(|s| u64::from_str_radix(s,16).ok()==Some(h)));
    assert!(listed(line) && listed(path) && listed(members[count+1]) && !listed(frame));
    assert!(large_draft::candidate(&d,frame)?.is_none());
    println!("Draft handles {line:X} {path:X}, camera {:?}", d.camera);
    drop(d);
    let xy = [-4.,1.5,-1.,1.5];
    let changed = large::change_line(&source,line,xy,1,false)?;
    drop(source);
    let mut cmd = vec![1];
    cmd.extend(path.to_le_bytes());
    cmd.extend([4,0]);
    for v in [-4f64,-1.,-3.,0.,-2.,-1.,-1.,0.] { cmd.extend(v.to_le_bytes()); }
    let edited = large::append_path(&changed,&cmd)?;
    drop(changed);
    let doc = DwgReader::from_stream(Cursor::new(&edited)).read()?;
    let all = doc.model_space_entities().collect::<Vec<_>>();
    assert_eq!(all.len(),count+6);
    let EntityType::Line(l) = all[count+5] else { panic!("Missing LINE") };
    assert_eq!((l.common.handle.value(),l.start.y,l.end.y),(line,1.5,1.5));
    let EntityType::LwPolyline(p) = all[count] else {panic!("Missing path")};
    assert_eq!((p.common.handle.value(),p.vertices.len()),(path,4));
    drop(doc);
    assert!(large::change_line(&edited,line,[-4.,1.,-1.,1.],3,true).is_err());
    cmd[0] = 2;
    let without_path = large::append_path(&edited,&cmd)?;
    let deleted = large::change_line(&without_path,line,xy,1,true)?;
    let doc = DwgReader::from_stream(Cursor::new(&deleted)).read()?;
    assert_eq!(doc.model_space_entities().count(),count+4);
    assert!(doc.model_space_entities().all(|e| ![path,line].contains(&e.common().handle.value())));
    assert!(doc.model_space_entities().any(|e| e.common().handle.value() == frame));
    println!("Verified LINE and path changes and deletions, stale rejection and frame retention");
    Ok(edited)
}

fn note_sequence(mut bytes: Vec<u8>, count: usize) -> Result<Vec<u8>> {
    use cad_core::{foreign::large,large_drawing::Drawing,large_note};
    let note = |y: f64, value: &str| {
        let mut body = Vec::new();
        for v in [-4.5,y,-1.,y+1.3] { body.extend(v.to_le_bytes()); }
        body.push(30);
        body.extend((value.len() as u16).to_le_bytes());
        body.extend(value.as_bytes());
        body
    };
    for header in [0x8001u16,1] {
        let mut add = header.to_le_bytes().to_vec();
        add.extend(note(2., "Test"));
        bytes = large::append_boxes(&bytes,&add)?;
    }
    let d = Drawing::open(Cursor::new(&bytes))?;
    let ids = &d.blocks[&d.model].members[count..];
    let [single,boxed,frame] = ids else {panic!("Note count mismatch")};
    let (single,boxed,frame) = (*single,*boxed,*frame);
    assert!(large_note::candidate(&d,frame)?.is_none());
    drop(d);
    let change = |h: u64, op| {
        let mut packet = h.to_le_bytes().to_vec();
        packet.push(op);
        packet
    };
    for (h,y,value) in [(single,1.,"Kat 5"),(boxed,-1.5,"Ölçü 3")] {
        let mut packet = change(h,1);
        packet.extend(note(y,value));
        bytes = large::change_note(&bytes,&packet)?;
    }
    let d = Drawing::open(Cursor::new(&bytes))?;
    let json: serde_json::Value = serde_json::from_slice(&large_note::catalog(&d)?)?;
    let list = json.as_array().unwrap();
    assert_eq!(list.len(),2);
    for (id,plain,name) in [(single,true,"Kat 5"),(boxed,false,"Ölçü 3")] {
        assert!(list.iter().any(|v| v["handle"] == format!("{id:X}") && v["standalone"] == plain &&
            v["note"].as_str().unwrap().contains(name) && v["layerHandle"] == d.current_layer.to_string()));
    }
    drop(d);
    let doc = DwgReader::from_stream(Cursor::new(&bytes)).read()?;
    assert_eq!(doc.model_space_entities().count(),count+3);
    for (item,id) in doc.model_space_entities().skip(count).zip([single,boxed,frame]) {
        assert_eq!(item.common().handle.value(),id);
    }
    drop(doc);
    let one = large::change_note(&bytes,&change(boxed,2))?;
    let d = Drawing::open(Cursor::new(&one))?;
    assert!(d.objects.offset_for(boxed).is_none() && d.objects.offset_for(frame).is_none());
    assert!(large_note::candidate(&d,single)?.is_some());
    drop(d);
    let none = large::change_note(&one,&change(single,2))?;
    assert_eq!(DwgReader::from_stream(Cursor::new(&none)).read()?.model_space_entities().count(),count);
    println!("Verified note changes and deletes. MTEXT {single:X}, pair {boxed:X}/{frame:X}");
    Ok(bytes)
}

fn table_sequence(source: &[u8]) -> Result<Vec<u8>> {
    use cad_core::{foreign::large::{append_table,change_table},large_drawing::Drawing,large_table};
    let command = |op:u8,id:u64,body:&str| {
        let mut packet=vec![op];
        packet.extend_from_slice(&id.to_le_bytes());
        packet.push(7);
        packet.extend_from_slice(body.as_bytes());
        packet
    };
    let catalog = |bytes:&[u8]| -> Result<Vec<serde_json::Value>> {
        let drawing=Drawing::open(Cursor::new(bytes))?;
        Ok(serde_json::from_slice(&large_table::catalog(&drawing)?)?)
    };
    let xy="7 0 0.12 2 -4 -0.5 12.34567 -6\n";
    let xyz="7 1 0.12 3 -4 -0.5 12.34567 -6 42 81\n- -5.5";
    let first=append_table(source,&command(0,0,xy))?;
    let rows=catalog(&first)?;
    println!("New XY: {rows:?}");
    assert_eq!(rows.len(),1);
    let key=rows[0]["handle"].as_str().ok_or("Missing table handle")?;
    let id=u64::from_str_radix(key,16)?;
    let resized=change_table(&first,&command(1,id,xyz))?;
    let moved=change_table(&resized,&command(1,id,&xyz.replace("-4 -0.5","-3.8 -1")))?;
    let tables=catalog(&moved)?;
    println!("Updated XYZ: {tables:?}");
    assert_eq!(tables.len(),1);
    assert_eq!(tables[0]["handle"],key);
    assert_eq!(tables[0]["points"],serde_json::json!([[-3.8,-1.],[12.3457,-6.],[42.,81.,-5.5]]));
    let deleted=change_table(&moved,&command(2,id,""))?;
    assert!(catalog(&deleted)?.is_empty());
    println!("Verified table erasure");
    Ok(moved)
}

fn check_other_layer(mut doc: CadDocument) -> Result<()> {
    use acadrust::{entities::LwPolyline,tables::Layer,types::{Vector2,LineWeight,Color}};
    use cad_core::{foreign::large,large_drawing::Drawing,large_draft};
    let layer="Ölçü-35";
    doc.layers.add(Layer::new(layer)).map_err(|e|e.to_string())?;
    let mut locked=Layer::new("Locked");
    locked.flags.locked=true;
    doc.layers.add(locked).map_err(|e|e.to_string())?;
    let mut add=|mut item:EntityType,name:&str|->Result<u64>{
        let c=item.common_mut();
        c.layer=name.into();
        c.line_weight=LineWeight::W0_35;
        c.color=Color::Index(1);
        Ok(doc.add_entity(item)?.value())
    };
    let line=add(EntityType::Line(Line::from_coords(-4.,-2.,0.,4.,-2.,0.)),layer)?;
    let path=add(EntityType::LwPolyline(LwPolyline::from_points(vec![Vector2::new(-3.,3.),Vector2::new(0.,4.),Vector2::new(3.,3.)])),layer)?;
    let locked=add(EntityType::Line(Line::from_coords(-3.,-3.,0.,3.,-3.,0.)),"Locked")?;
    fn add_order(doc:&mut CadDocument, pairs:&[(u64,u64)]) -> Result<u64> {
        use acadrust::{objects::{SortEntitiesTable,ObjectType},Handle};
        let model=doc.block_records.get("*Model_Space").unwrap().handle;
        let mut table=SortEntitiesTable::for_block(model);
        table.handle=doc.allocate_handle();
        table.owner_handle=doc.ensure_extension_dictionary(model);
        for &(id,key) in pairs {
            table.add_entry(Handle::new(id),Handle::new(key));
        }
        let Some(ObjectType::Dictionary(dict))=doc.objects.get_mut(&table.owner_handle) else {return Err("No dictionary".into())};
        dict.insert("ACAD_SORTENTS",table.handle);
        let id=table.handle.value();
        doc.objects.insert(table.handle,ObjectType::SortEntitiesTable(table));
        Ok(id)
    }
    if std::env::args().nth(3).as_deref()==Some("paint") {
        use acadrust::{entities::Solid,types::Vector3};
        let mut rectangle=|x:f64,y:f64,color:u8| -> Result<u64>{
            let mut face=Solid::new(Vector3::new(x,y,0.),Vector3::new(x+5.,y,0.),
                Vector3::new(x,y+3.,0.),Vector3::new(x+5.,y+3.,0.));
            face.common.color=Color::Index(color);
            Ok(doc.add_entity(EntityType::Solid(face))?.value())
        };
        let red=rectangle(-4.,-0.5,1)?;
        let green=rectangle(-1.,-1.5,3)?;
        add_order(&mut doc,&[(red,green),(green,red)])?;
        let bytes=DwgWriter::write_to_vec(&doc)?;
        let drawing=Drawing::open(Cursor::new(&bytes))?;
        let members=&drawing.blocks[&drawing.model].members;
        assert!(members.ends_with(&[red,green]));
        let packet=cad_core::large_packet::encode(&drawing)?;
        let tail=&packet[packet.len()-220..];
        assert_eq!([tail[0],tail[9],tail[110],tail[119]],[9,3,9,1]);
        assert!(members.ends_with(&[red,green]));
        println!("Ownership red then green, scene green then red");
        use std::io::Write;
        std::fs::File::create_new(std::env::args_os().nth(1).unwrap())?.write_all(&bytes)?;
        return Ok(());
    }
    let annotated=std::env::args().nth(3).as_deref()==Some("annotated");
    let mut order=None;
    if annotated {
        use acadrust::{entities::{MText,AttachmentPoint},types::Vector3};
        let mut text=MText::with_value(r"{\fArial|b0|i0;\W1;\Q0;\pxqc;Test}",Vector3::new(-2.,1.,0.));
        text.dwg_x_direction=Some(Vector3::UNIT_X);
        text.attachment_point=AttachmentPoint::MiddleCenter;
        text.rectangle_width=3.2;
        text.rectangle_height=Some(1.6);
        text.height=3.2/(4.*1.2);
        text.extents_width=4.*text.height*1.2;
        text.extents_height=text.height*1.8;
        let mut frame=LwPolyline::from_points(vec![Vector2::new(-4.,0.),Vector2::new(0.,0.),Vector2::new(0.,2.),Vector2::new(-4.,2.)]);
        frame.close();
        let mut add_note=|mut item:EntityType|->Result<u64>{
            let c=item.common_mut();
            c.layer=layer.into();
            c.line_weight=LineWeight::W0_25;
            c.color=Color::Index(3);
            Ok(doc.add_entity(item)?.value())
        };
        let label=add_note(EntityType::MText(Box::new(text)))?;
        let border=add_note(EntityType::LwPolyline(frame))?;
        let table_id=add_order(&mut doc,&[(border,border),(path,path),(label,label),(line,line)])?;
        let input=DwgWriter::write_to_vec(&doc)?;
        drop(doc);
        use cad_core::large_note;
        let d=Drawing::open(Cursor::new(&input))?;
        let notes:Vec<serde_json::Value>=serde_json::from_slice(&large_note::catalog(&d)?)?;
        assert_eq!(notes.len(),1);
        let layer_id=large_note::candidate(&d,label)?.unwrap()[0].common().layer_handle.unwrap().value();
        assert_ne!(layer_id,d.current_layer);
        assert_eq!(notes[0]["layerHandle"],layer_id.to_string());
        assert!(large_draft::candidate(&d,border)?.is_none());
        drop(d);
        let mut cmd=label.to_le_bytes().to_vec();
        cmd.push(1);
        for v in [-4f64,0.,0.,2.] {cmd.extend(v.to_le_bytes());}
        cmd.extend([4,4,0]);
        cmd.extend(b"Edit");
        let changed=large::change_note(&input,&cmd)?;
        let d=Drawing::open(Cursor::new(&changed))?;
        let items=large_note::candidate(&d,label)?.unwrap();
        assert_eq!(items.len(),2);
        assert!(items.iter().all(|e|e.common().layer==layer && e.common().color==Color::Index(4)));
        drop(d);
        cmd.truncate(8);
        cmd.push(2);
        let erased=if let Some(saved)=std::env::args_os().nth(4) {
            assert_eq!(std::fs::read(std::env::args_os().nth(1).unwrap())?,input);
            std::fs::read(saved)?
        }else{large::change_note(&changed,&cmd)?};
        let d=Drawing::open(Cursor::new(&erased))?;
        let o=&d.objects;
        assert!(o.offset_for(label).is_none() && o.offset_for(border).is_none());
        let (tag,mut r)=o.read_record_at(o.offset_for(table_id).ok_or("Missing order")? as usize)?;
        o.read_common_non_entity_data(&mut r,tag);
        let t=acadrust::io::dwg::dwg_stream_readers::object_reader::objects::read_sort_entities_table(&mut r);
        r.check_error()?;
        assert_eq!(t.entries.iter().map(|e|e.entity_handle).collect::<Vec<_>>(),vec![path,line]);
        println!("Verified note {label:X} frame {border:X} order {table_id:X}");
        if std::env::args_os().nth(4).is_none(){
            use std::io::Write;
            std::fs::File::create_new(std::env::args_os().nth(1).unwrap())?.write_all(&input)?;
        }
        return Ok(());
    }
    if std::env::args().nth(3).as_deref()==Some("sorted") {
        order=Some(add_order(&mut doc,&[(path,line),(line,locked),(locked,path)])?);
    }
    let input=DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    assert!(input.len()>4<<20);
    let d=Drawing::open(Cursor::new(&input))?;
    let other=large_draft::candidate(&d,line)?.ok_or("Missing other layer line")?.common().layer_handle.unwrap().value();
    assert_ne!(other,d.current_layer);
    let entries:Vec<serde_json::Value>=serde_json::from_slice(&large_draft::catalog(&d)?)?;
    assert_eq!(entries.len(),2);
    assert!(entries.iter().all(|v|v["layerHandle"]==other.to_string()));
    assert!(large_draft::candidate(&d,locked)?.is_none());
    drop(d);
    let xy=[-4.,-2.,3.,-1.];
    assert!(large::change_line(&input,locked,xy,4,false).is_err());
    let changed=large::change_line(&input,line,xy,4,false)?;
    let mut cmd=vec![1];
    cmd.extend(path.to_le_bytes());
    cmd.extend([3,0]);
    for v in [-3f64,3.,0.,4.,3.,2.] {cmd.extend(v.to_le_bytes());}
    let edited=large::append_path(&changed,&cmd)?;
    let d=Drawing::open(Cursor::new(&edited))?;
    for id in [line,path] {
        let item=large_draft::candidate(&d,id)?.ok_or("Missing edit")?;
        assert_eq!(item.common().layer,layer);
        assert_eq!(item.common().layer_handle.unwrap().value(),other);
        assert_eq!(item.common().line_weight,LineWeight::W0_35);
    }
    drop(d);
    let erased=if let Some(saved)=std::env::args_os().nth(4) {
        // Verify a tablet deletion against the same generated input.
        let source=std::env::args_os().nth(1).ok_or("Missing fixture")?;
        assert_eq!(std::fs::read(source)?,input);
        std::fs::read(saved)?
    } else {
        large::change_line(&edited,line,xy,4,true)?
    };
    let d=Drawing::open(Cursor::new(&erased))?;
    assert!(d.objects.offset_for(line).is_none());
    if let Some(h)=order {
        use acadrust::io::dwg::dwg_stream_readers::object_reader::objects;
        let o=&d.objects;
        let (tag,mut r)=o.read_record_at(o.offset_for(h).ok_or("Missing sort table")? as usize)?;
        assert_eq!(o.read_common_non_entity_data(&mut r,tag).common.handle,h);
        let t=objects::read_sort_entities_table(&mut r);
        r.check_error()?;
        assert_eq!(t.block_owner_handle,d.model);
        assert_eq!(t.entries.iter().map(|e|(e.entity_handle,e.sort_handle)).collect::<Vec<_>>(),vec![(path,line),(locked,path)]);
        println!("Verified order table {h:X}");
    }
    assert!(d.objects.offset_for(locked).is_some());
    assert!(large_draft::candidate(&d,path)?.is_some());
    if let Some(name)=std::env::args_os().nth(1).filter(|_|std::env::args_os().nth(4).is_none()) {
        use std::io::Write;
        std::fs::File::create_new(name)?.write_all(&input)?;
    }
    println!("Other layer draft line={line:X} path={path:X} bytes={}",input.len());
    Ok(())
}

fn main() -> Result<()> {
    let layered = std::env::args().nth(2).as_deref() == Some("layers");
    let mid = layered || std::env::args().nth(2).as_deref() == Some("mid");
    let mut doc = CadDocument::with_version(if mid { DxfVersion::AC1027 } else { DxfVersion::AC1024 });
    let mut original = Vec::new();
    for i in 0..12000 {
        let x = i as f64;
        original.push(doc.add_entity(EntityType::Line(Line::from_coords(x, 1., 0., x + 1., 2., 0.)))?);
    }
    // Incompressible vertex pairs exercise the block-view file path.
    let mut seed = 7919u64;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        (seed >> 12) as f64 / (1u64 << 52) as f64 * 1000. + if mid { 1000. } else { 0. }
    };
    let mut paths = Vec::new();
    for _ in 0..if mid { 80 } else { 160 } {
        let points = (0..4096).map(|_| acadrust::types::Vector2::new(next(),next())).collect::<Vec<_>>();
        let path = acadrust::entities::LwPolyline::from_points(points.clone());
        paths.push((doc.add_entity(EntityType::LwPolyline(path))?,points));
    }
    if layered {return check_other_layer(doc);}
    let source = DwgWriter::write_to_vec(&doc)?;
    drop(doc);
    let source = if std::env::args().nth(2).as_deref() == Some("dependency") {
        with_dependency(&source)?
    } else { source };
    let source = if mid {
        assert!((4 << 20..=8 << 20).contains(&source.len()));
        note_sequence(source,original.len()+paths.len())?
    } else { source };
    let tables = mid || std::env::args().nth(2).as_deref() == Some("tables");
    let source = if tables { table_sequence(&source)? } else { source };
    let changes = mid || std::env::args().nth(2).as_deref() == Some("group_changes");
    let groups = changes || std::env::args().nth(2).as_deref() == Some("groups");
    let source = if groups {
        use cad_core::foreign::large::{append_clouds,append_dimension};
        let mut clouds = vec![0,2,0];
        clouds.extend_from_slice(&1_800_000_000u64.to_le_bytes());
        for (x,label) in [(-3.0_f64,"A"),(0.5,"B")] {
            for v in [x,-2.0,2.5,1.0] { clouds.extend_from_slice(&v.to_le_bytes()); }
            clouds.extend_from_slice(&[1,1,0]);
            clouds.extend_from_slice(label.as_bytes());
        }
        let mut result = append_clouds(&source,&clouds)?;
        println!("Two cloud references reopened");
        for draft in ["3 0 0.15 3 -2 0 2 0 0 2\n","4 0 0.15 3 -2 0 2 1 0 0.7\n"] {
            let mut cmd = vec![0;9];
            cmd.push(30);
            cmd.extend_from_slice(draft.as_bytes());
            result = append_dimension(&result,&cmd)?;
            println!("Dimension reopened");
        }
        if changes {
            use cad_core::{foreign::large::{change_cloud,change_dimension},large_drawing::Drawing,large_draft,large_note};
            let catalog = |bytes:&[u8]| -> Result<(Vec<u64>,Vec<u64>)> {
                let d=Drawing::open(Cursor::new(bytes))?;
                let mut sets=Vec::new();
                for rows in [large_note::catalog(&d)?,large_draft::catalog(&d)?] {
                    let items: Vec<serde_json::Value>=serde_json::from_slice(&rows)?;
                    let mut handles=Vec::new();
                    for item in items {
                        if item.get("dimensionPoint").is_some() || item["mtext"]==false {
                            println!("Eligible {item}");
                            handles.push(u64::from_str_radix(item["handle"].as_str().unwrap(),16)?);
                        }
                    }
                    handles.sort_unstable();
                    sets.push(handles);
                }
                Ok((sets.remove(0),sets.remove(0)))
            };
            let (notes,dims)=catalog(&result)?;
            assert_eq!((notes.len(),dims.len()),(2,2));
            let command=|op:u8,h:u64| {let mut v=vec![op]; v.extend_from_slice(&h.to_le_bytes());v};
            let mut cloud=command(1,notes[1]);
            cloud.extend_from_slice(&clouds[47..]);
            *cloud.last_mut().unwrap()=b'C';
            result=change_cloud(&result,&cloud)?;
            println!("Cloud edit verified");
            let mut dim=command(1,dims[1]);
            dim.push(3);
            dim.extend_from_slice(b"4 0 0.18 3 -2 0 2 1 0 1.2\n");
            result=change_dimension(&result,&dim)?;
            println!("Dimension edit verified");
            // Remove the first definition, moving the last *D marker to slot zero.
            result=change_cloud(&result,&command(2,notes[0]))?;
            println!("Cloud deletion verified");
            let mut delete=command(2,dims[0]);
            delete.push(30);
            result=change_dimension(&result,&delete)?;
            assert_eq!(catalog(&result)?,(vec![notes[1]],vec![dims[1]]));
        }
        result
    } else {source};
    let notes = std::env::args().nth(2).as_deref() == Some("notes");
    let source = if notes { note_sequence(source,original.len()+paths.len())? } else { source };
    let count = original.len()+paths.len()+if mid { 6 } else { 0 };
    let edits = mid || std::env::args().nth(2).as_deref() == Some("edits");
    let drafts = edits || std::env::args().nth(2).as_deref() == Some("drafts");
    let source = if drafts { draft_sequence(source, count)? } else { source };
    let source = if edits { edit_sequence(source,count)? } else { source };
    let source = if mid { mixed_pens(source, count + 6)? } else { source };
    println!("source bytes {}", source.len());
    assert!(source.len() > 4 << 20 && (source.len() <= 8 << 20) == mid);
    if let Some(name) = std::env::args_os().nth(1) {
        use std::io::Write;
        std::fs::File::create_new(name)?.write_all(&source)?;
    }
    if drafts || notes || groups || tables { return Ok(()); }
    let mut output = source.clone();
    let xy = [1.25, 2.5, 3.75, 4.125];
    for step in 1..=2 {
        output = cad_core::foreign::large::append_line(&output,xy,3)?;
        let mut reader = DwgReader::from_stream(Cursor::new(&output));
        let check = reader.read()?;
        let members = check.model_space_entities().collect::<Vec<_>>();
        assert_eq!(members.len(),original.len()+paths.len()+step);
        for (i, id) in original.iter().enumerate() {
            let EntityType::Line(line)=members[i] else { panic!("Missing LINE") };
            assert_eq!(line.common.handle,*id);
            assert_eq!([line.start.x,line.start.y,line.end.x,line.end.y],[i as f64,1.,i as f64+1.,2.]);
        }
        for ((id,points), item) in paths.iter().zip(&members[original.len()..]) {
            let EntityType::LwPolyline(path) = item else {panic!("Expected existing path")};
            assert_eq!(path.common.handle,*id);
            assert_eq!(path.vertices.len(),points.len());
            for (v,p) in path.vertices.iter().zip(points) {assert_eq!(v.location,*p);}
        }
        for item in &members[original.len()+paths.len()..] {
            let EntityType::Line(line)=item else { panic!("Expected appended LINE") };
            assert_eq!([line.start.x,line.start.y,line.end.x,line.end.y],xy);
        }
        println!("reopened {} members after append {step}",members.len());
    }
    let strokes = b"3 0 1 0 1 3 10 20 30 40 50 60\nPEN 30\n4 0 1 0 1 3 5 6 7 8 9 10\nPENWIDTHS 1 2 3";
    let saved = cad_core::foreign::large::append_pens(&output,strokes)?;
    let check = DwgReader::from_stream(Cursor::new(&saved)).read()?;
    let members = check.model_space_entities().collect::<Vec<_>>();
    assert_eq!(members.len(),original.len()+paths.len()+4);
    for (i, e) in members[members.len()-2..].iter().enumerate() {
        let EntityType::LwPolyline(p) = e else {panic!("Expected pen")};
        assert_eq!(p.vertices.len(),3);
        assert_eq!(p.vertices[1].location.x, if i == 0 {30.} else {7.});
        assert_eq!(p.vertices[1].end_width, if i == 0 {0.} else {3.});
        assert_eq!(p.common.extended_data.raw_dwg_eed[0].0,check.app_ids.get("ACAD").unwrap().handle.value());
    }
    println!("reopened {} members after two strokes",members.len());
    let erase = |h| format!("3 {h} 1 0 1 3 10 20 30 40 50 60\nERASE_PEN");
    assert!(cad_core::foreign::large::append_pens(&saved,erase(paths[0].0.value()).as_bytes()).is_err());
    let id = members[members.len()-2].common().handle.value();
    let edited = cad_core::foreign::large::append_pens(&saved,erase(id).as_bytes())?;
    let reopened = DwgReader::from_stream(Cursor::new(&edited)).read()?;
    assert_eq!(reopened.model_space_entities().count(),members.len()-1);
    assert!(reopened.model_space_entities().all(|e| e.common().handle.value()!=id));
    println!("erasure verified, unmarked geometry rejected");
    Ok(())
}

// Verify that later edits keep the earlier selection catalogs intact.
fn mixed_pens(bytes: Vec<u8>, count: usize) -> Result<Vec<u8>> {
    use cad_core::{foreign::large::append_pens, large_drawing::Drawing, large_note, large_draft, large_table};
    let saved = append_pens(&bytes, b"3 0 1 0 1 3 1 1 2 1.5 3 1\nPEN 30\n4 0 1 0 1 3 2 0 2.5 0.5 3 0\nPENWIDTHS 0.02 0.04 0.06")?;
    let d = Drawing::open(Cursor::new(&saved))?;
    let ids = &d.blocks[&d.model].members;
    assert_eq!(ids.len(),count+2);
    let erased = ids[count];
    let retained = ids[count+1];
    drop(d);
    let erase = format!("3 {erased} 1 0 1 3 1 1 2 1.5 3 1\nERASE_PEN");
    let result = append_pens(&saved,erase.as_bytes())?;
    let d = Drawing::open(Cursor::new(&result))?;
    let ids = &d.blocks[&d.model].members;
    assert_eq!(ids.len(),count+1);
    assert_eq!(ids.last(),Some(&retained));
    assert!(!ids.contains(&erased));
    for (rows,n) in [(large_note::catalog(&d)?,5),(large_draft::catalog(&d)?,4),(large_table::catalog(&d)?,1)] {
        let items: Vec<serde_json::Value> = serde_json::from_slice(&rows)?;
        assert_eq!(items.len(),n);
        for row in items {
            let id = u64::from_str_radix(row["handle"].as_str().unwrap(),16)?;
            // Clouds expose their outline handle inside the private definition.
            let model = if row["mtext"] == false {
                assert!(d.blocks[&(id-2)].members.contains(&id));
                id+3
            } else { id };
            assert!(ids.contains(&model) && model != retained);
        }
    }
    drop(d);
    let doc = DwgReader::from_stream(Cursor::new(&result)).read()?;
    let EntityType::LwPolyline(p) = doc.model_space_entities().last().unwrap() else {panic!("Missing pen")};
    assert_eq!(p.common.handle.value(),retained);
    assert_eq!(p.vertices[1].end_width,0.06);
    println!("Mixed edits reopened with ten selectable objects and one pressure stroke");
    Ok(result)
}
