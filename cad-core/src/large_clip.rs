//! Resolve only the dictionary chain belonging to this INSERT. Coordinates
//! stay in block space so the same definition can be clipped at each placement.
use super::{Drawing, offset, scalars};
use acadrust::{
    io::dwg::dwg_stream_readers::{merged_reader::DwgMergedReader,
        object_reader::{common::*, objects}},
    objects::XRecordValue,
    types::{Vector2, Vector3},
};

fn record(d: &Drawing, id: u64, parent: u64, tag: i16) -> Option<(DwgMergedReader, Option<u64>)> {
    let o = &d.objects;
    if id == 0 || id == parent { return None; }
    let (code, mut r) = o.read_record_at(offset(d,id).ok()?).ok()?;
    if code != tag { return None; }
    let m = o.read_common_non_entity_data(&mut r, code);
    r.check_error().ok()?;
    if m.common.handle != id || m.owner_handle != parent { return None; }
    Some((r,m.xdictionary_handle))
}

fn entry(d: &Drawing, id: u64, parent: u64, name: &str) -> Option<Option<u64>> {
    let (mut r,_) = record(d,id,parent,OBJ_DICTIONARY)?;
    if !(0..=256).contains(&r.clone().read_bit_long()) { return None; }
    let dict = objects::read_dictionary(&mut r,d.objects.version());
    r.check_error().ok()?;
    let mut entries = dict.entries.iter().filter(|e| e.name.eq_ignore_ascii_case(name));
    let target = entries.next().map(|e|e.handle);
    (target != Some(0) && entries.next().is_none()).then_some(target)
}

fn inverted(d: &Drawing, ext: u64, filter: u64, stored: &[Vector2]) -> Option<Vec<Vector2>> {
    let id = entry(d,ext,filter,"ACAD_XREC_ROUNDTRIP")??;
    let (mut r,other) = record(d,id,ext,OBJ_XRECORD)?;
    if other.is_some() || !(1..=16384).contains(&r.clone().read_bit_long()) { return None; }
    let data = objects::read_xrecord(&mut r);
    r.check_error().ok()?;
    if !data.entries_complete || !data.object_references.is_empty() || data.entries.len() > 258 { return None; }
    let mut items = data.entries.iter().peekable();
    let mut section = |name: &str| -> Option<Vec<Vector2>> {
        let tag = items.next()?;
        if tag.code != 102 || !matches!(&tag.value,XRecordValue::String(s) if s==name) { return None; }
        let mut points = Vec::new();
        while items.peek().is_some_and(|p| p.code == 10) {
            let XRecordValue::Point3D(x,y,0.) = items.next()?.value else { return None; };
            points.push(Vector2::new(x,y));
        }
        (2..=128).contains(&points.len()).then_some(points)
    };
    let original = section("ACAD_INVERTEDCLIP_ROUNDTRIP")?;
    let compare = section("ACAD_INVERTEDCLIP_ROUNDTRIP_COMPARE")?;
    (compare == stored && items.next().is_none()).then_some(original)
}

// None means the reference cannot safely be displayed. An empty payload means
// no active clip, including extension dictionaries unrelated to clipping.
pub(super) fn encode(d: &Drawing, owner: u64, ext: u64) -> Option<Vec<u8>> {
    let Some(filters) = entry(d,ext,owner,"ACAD_FILTER")? else { return Some(vec![]); };
    let Some(id) = entry(d,filters,ext,"SPATIAL")? else { return Some(vec![]); };
    let code = d.objects.type_code_at(offset(d,id).ok()?).ok()?;
    if code != OBJ_SPATIALFILTER && Some(code) != d.spatial_class { return None; }
    let (mut r,extra) = record(d,id,filters,code)?;
    if !(2..=128).contains(&r.clone().read_bit_short()) { return None; }
    let f = objects::read_spatial_filter(&mut r);
    r.check_error().ok()?;
    if !f.display_enabled { return Some(vec![]); }
    const ID: [f64;12] = [1.,0.,0.,0., 0.,1.,0.,0., 0.,0.,1.,0.];
    let origin = f.clip_bound_origin;
    if f.extrusion != Vector3::UNIT_Z || origin.x != 0. || origin.y != 0.
        || f.clip_bound_transform != ID
        || (f.inverse_block_transform != ID &&
            (extra.is_some() || f.front_clip.is_some() || f.back_clip.is_some()))
        || !origin.z.is_finite() || origin.z.abs() > 1e8 { return None; }
    let points = match extra {
        Some(ext) => inverted(d,ext,id,&f.points)?,
        None => f.points,
    };
    let frame = crate::placement::Placement::clip_frame(f.inverse_block_transform)?;
    let points = crate::filter::world_boundary(points, frame).ok()?;
    let high = f.front_clip.unwrap_or(0.);
    let low = -f.back_clip.unwrap_or(0.);
    if high.abs() > 1e8 || low.abs() > 1e8 ||
        (f.front_clip.is_some() && f.back_clip.is_some() && low > high) { return None; }
    let flags = u8::from(extra.is_some()) | (u8::from(f.front_clip.is_some()) << 1)
        | (u8::from(f.back_clip.is_some()) << 2);
    let mut out = vec![flags];
    scalars(&mut out,&[frame.point(origin).z,high,low]).ok()?;
    out.extend_from_slice(&(points.len() as u16).to_le_bytes());
    for p in points { scalars(&mut out,&[p.x,p.y]).ok()?; }
    Some(out)
}
