//! OCR3 carries a top-level INSERT's clip in world coordinates. Unsupported
//! filter metadata rejects the import instead of exposing unclipped geometry.

use crate::placement::Placement;
use acadrust::{
    entities::Insert,
    objects::{ObjectType, SpatialFilter, XRecordValue},
    types::{Handle, Matrix4, Vector2, Vector3},
    CadDocument,
};

const SKIP: &str = "Use compatibility reader";
const LIMIT: f64 = 1e8;
const MAX_POINTS: usize = 128;

fn bounded(value: f64) -> bool {
    value.abs() <= LIMIT
}

fn known_reactors(reactors: &[Handle], owner: Handle) -> bool {
    reactors.is_empty() || reactors == [owner]
}

fn check_object(doc: &CadDocument, handle: Handle, owner: Handle) -> super::Result<()> {
    if handle.is_null()
        || handle == owner
        || !known_reactors(doc.object_reactors(handle), owner)
        || doc
            .object_xdata(handle)
            .is_some_and(|x| !x.is_empty() || !x.raw_dwg_eed.is_empty())
    {
        return Err(SKIP.into());
    }
    Ok(())
}

fn only_entry(doc: &CadDocument, id: Handle, owner: Handle, key: &str) -> super::Result<Handle> {
    check_object(doc, id, owner)?;
    let Some(ObjectType::Dictionary(d)) = doc.objects.get(&id) else {
        return Err(SKIP.into());
    };
    let [(name, target)] = d.entries.as_slice() else {
        return Err(SKIP.into());
    };
    if d.handle != id
        || d.owner != owner
        || name != key
        || target.is_null()
        || !known_reactors(&d.reactors, owner)
        || doc.extension_dictionary_handle(id).is_some()
    {
        return Err(SKIP.into());
    }
    Ok(*target)
}

fn boundary(doc: &CadDocument, filter: &SpatialFilter) -> super::Result<(Option<Handle>, Vec<Vector2>)> {
    let stored = &filter.boundary_points;
    if !(2..=MAX_POINTS).contains(&stored.len())
        || stored.iter().any(|p| !bounded(p.x) || !bounded(p.y))
    {
        return Err(SKIP.into());
    }
    let Some(ext) = doc.extension_dictionary_handle(filter.handle) else {
        return Ok((None, stored.clone()));
    };
    let id = only_entry(doc, ext, filter.handle, "ACAD_XREC_ROUNDTRIP")?;
    check_object(doc, id, ext)?;
    let Some(ObjectType::XRecord(record)) = doc.objects.get(&id) else {
        return Err(SKIP.into());
    };
    if record.handle != id
        || record.owner != ext
        || !record.entries_complete
        || !record.object_references.is_empty()
        || !known_reactors(&record.reactors, ext)
        || doc.extension_dictionary_handle(id).is_some()
        || record.entries.len() > 2 * MAX_POINTS + 2
    {
        return Err(SKIP.into());
    }
    // The upstream helper tolerates unrelated sections, repeated names and
    // arbitrary point elevations. This packet cannot represent those cases.
    let clip = doc.inverted_clip(filter.handle).ok_or(SKIP)?;
    if clip.stored != *stored || !(2..=MAX_POINTS).contains(&clip.boundary.len()) {
        return Err(SKIP.into());
    }
    let mut entries = record.entries.iter();
    for (name, points) in [
        ("ACAD_INVERTEDCLIP_ROUNDTRIP", &clip.boundary),
        ("ACAD_INVERTEDCLIP_ROUNDTRIP_COMPARE", &clip.stored),
    ] {
        let tag = entries.next().ok_or(SKIP)?;
        if tag.code != 102 || !matches!(&tag.value, XRecordValue::String(s) if s == name) {
            return Err(SKIP.into());
        }
        for p in points {
            let entry = entries.next().ok_or(SKIP)?;
            if entry.code != 10 || entry.value != XRecordValue::Point3D(p.x, p.y, 0.) {
                return Err(SKIP.into());
            }
        }
    }
    if entries.next().is_some() {
        return Err(SKIP.into());
    }
    Ok((Some(id), clip.boundary))
}

pub(super) fn world_boundary(mut points: Vec<Vector2>, place: Placement) -> super::Result<Vec<Vector2>> {
    if let [a, b] = points.as_slice() {
        // Complete the rectangle in the clip plane, before any INSERT rotation.
        points = vec![*a, Vector2::new(b.x, a.y), *b, Vector2::new(a.x, b.y)];
    } else if points.first() == points.last() {
        points.pop();
    }
    if !(3..=MAX_POINTS).contains(&points.len()) {
        return Err(SKIP.into());
    }
    for p in &mut points {
        let world = place.point(Vector3::new(p.x, p.y, 0.));
        if !bounded(p.x) || !bounded(p.y) || !bounded(world.x) || !bounded(world.y) {
            return Err(SKIP.into());
        }
        *p = Vector2::new(world.x, world.y);
    }
    let origin = points[0];
    let mut twice_area = 0.;
    for (i, &a) in points.iter().enumerate() {
        let b = points[(i + 1) % points.len()];
        if a == b {
            return Err(SKIP.into());
        }
        twice_area += (a - origin).cross(&(b - origin));
    }
    if twice_area.abs() <= 1e-15 {
        return Err(SKIP.into());
    }
    Ok(points)
}

pub(super) fn encode(doc: &CadDocument, insert: &Insert, base: Vector3) -> super::Result<Vec<u8>> {
    validated(doc, insert, base).map(|(packet, _)| packet)
}

// Only exact, reference-free roundtrip records reached from model INSERTs
// may coexist with edits. Never infer ownership from an XRecord name.
pub(super) fn inverse_records(doc: &CadDocument) -> super::Result<std::collections::HashSet<Handle>> {
    let mut records = std::collections::HashSet::new();
    for entity in doc.model_space_entities() {
        let acadrust::EntityType::Insert(insert) = entity else { continue };
        if insert.common.xdictionary_handle.is_none() { continue; }
        let block = doc.block_records.get(&insert.block_name).ok_or(SKIP)?;
        if let Some(id) = validated(doc, insert, block.base_point)?.1 {
            if !records.insert(id) || records.len() > 128 { return Err(SKIP.into()); }
        }
    }
    Ok(records)
}

fn validated(doc: &CadDocument, insert: &Insert, base: Vector3) -> super::Result<(Vec<u8>, Option<Handle>)> {
    let handle = insert.common.handle;
    if handle.is_null() || insert.is_minsert() || insert.row_count != 1 || insert.column_count != 1
    {
        return Err(SKIP.into());
    }
    let place = Placement::identity().child(insert, base, 0, 0)?;
    let ext = insert.common.xdictionary_handle.ok_or(SKIP)?;
    let filters = only_entry(doc, ext, handle, "ACAD_FILTER")?;
    let id = only_entry(doc, filters, ext, "SPATIAL")?;
    check_object(doc, id, filters)?;
    let Some(ObjectType::SpatialFilter(filter)) = doc.objects.get(&id) else {
        return Err(SKIP.into());
    };
    // The clip plane must already be parallel to block XY. We apply the
    // current reference but never guess an earlier clipping transform.
    if filter.handle != id
        || filter.owner != filters
        || !filter.display_enabled
        || filter.normal != Vector3::UNIT_Z
        || filter.origin.x != 0.
        || filter.origin.y != 0.
        || !bounded(filter.origin.z)
        || filter.inverse_block_transform != Matrix4::identity()
        || filter.clip_bound_transform != Matrix4::identity()
    {
        return Err(SKIP.into());
    }
    let (inverted, points) = boundary(doc, filter)?;
    let points = world_boundary(points, place)?;
    let world_z = |offset: f64| -> super::Result<f64> {
        let z = filter.origin.z + offset;
        let world = place.point(Vector3::new(0., 0., z)).z;
        if !bounded(offset) || !bounded(z) || !bounded(world) {
            return Err(SKIP.into());
        }
        Ok(world)
    };
    // Back is a distance along -Z. A mirrored Z axis also exchanges which
    // half-space is bounded, even when only one of the planes was supplied.
    let mut high = filter.front_clip.map(world_z).transpose()?;
    let mut low = filter.back_clip.map(|value| world_z(-value)).transpose()?;
    if insert.z_scale() < 0. {
        std::mem::swap(&mut high, &mut low);
    }
    if matches!((low, high), (Some(a), Some(b)) if a > b) {
        return Err(SKIP.into());
    }
    let flags =
        u8::from(inverted.is_some()) | (u8::from(high.is_some()) << 1) | (u8::from(low.is_some()) << 2);
    let mut out = Vec::with_capacity(27 + 16 * points.len());
    out.extend_from_slice(&handle.value().to_le_bytes());
    out.push(flags);
    out.extend_from_slice(&high.unwrap_or(0.).to_le_bytes());
    out.extend_from_slice(&low.unwrap_or(0.).to_le_bytes());
    out.extend_from_slice(&(points.len() as u16).to_le_bytes());
    for p in points {
        out.extend_from_slice(&p.x.to_le_bytes());
        out.extend_from_slice(&p.y.to_le_bytes());
    }
    Ok((out, inverted))
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::{objects::Dictionary, types::DxfVersion};

    fn fixture(mut filter: SpatialFilter) -> (CadDocument, Insert, Handle) {
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut insert = Insert::new("Window", Vector3::ZERO);
        insert.common.handle = doc.allocate_handle();
        let ext = doc.ensure_extension_dictionary(insert.common.handle);
        insert.common.xdictionary_handle = Some(ext);
        let mut filters = Dictionary::new();
        filters.handle = doc.allocate_handle();
        filters.owner = ext;
        let id = doc.allocate_handle();
        filter.handle = id;
        filter.owner = filters.handle;
        filter.boundary_points = vec![Vector2::new(2., 2.), Vector2::new(4., 4.)];
        filters.add_entry("SPATIAL", id);
        let Some(ObjectType::Dictionary(root)) = doc.objects.get_mut(&ext) else {
            panic!("Missing extension")
        };
        root.add_entry("ACAD_FILTER", filters.handle);
        doc.add_object_reactor(id, filters.handle);
        doc.objects
            .insert(filters.handle, ObjectType::Dictionary(filters));
        doc.objects
            .insert(id, ObjectType::SpatialFilter(Box::new(filter)));
        (doc, insert, id)
    }

    #[test]
    fn one_mirrored_front_plane_becomes_a_world_lower_bound() {
        let mut filter = SpatialFilter::new();
        filter.origin.z = 4.;
        filter.front_clip = Some(3.);
        let (doc, mut insert, _) = fixture(filter);
        insert.insert_point = Vector3::new(100., 20., 100.);
        insert.set_scale_unchecked(-2., 3., -2.);
        let packet = encode(&doc, &insert, Vector3::new(2., 2., 1.)).unwrap();
        assert_eq!(packet[8], 4);
        assert_eq!(f64::from_le_bytes(packet[9..17].try_into().unwrap()), 0.);
        assert_eq!(f64::from_le_bytes(packet[17..25].try_into().unwrap()), 88.);
        assert_eq!(u16::from_le_bytes(packet[25..27].try_into().unwrap()), 4);
        let values: Vec<_> = packet[27..]
            .chunks_exact(8)
            .map(|b| f64::from_le_bytes(b.try_into().unwrap()))
            .collect();
        assert_eq!(values, [100., 20., 96., 20., 96., 26., 100., 26.]);
    }

    #[test]
    fn stale_inversion_and_unrecognized_extensions_do_not_become_normal_clips() {
        let (mut doc, insert, id) = fixture(SpatialFilter::new());
        let hole = [Vector2::new(2.5, 2.5), Vector2::new(3.5, 3.5)];
        doc.set_inverted_clip(id, &hole).unwrap();
        let packet = encode(&doc, &insert, Vector3::ZERO).unwrap();
        assert_eq!(packet[8], 1);
        assert_eq!(f64::from_le_bytes(packet[27..35].try_into().unwrap()), 2.5);
        let Some(ObjectType::SpatialFilter(filter)) = doc.objects.get_mut(&id) else {
            panic!("Missing filter")
        };
        filter.boundary_points[0].x = 1.;
        assert!(encode(&doc, &insert, Vector3::ZERO).is_err());
        doc.set_inverted_clip(id, &hole).unwrap();
        doc.ensure_xrecord(id, "UNKNOWN");
        assert!(encode(&doc, &insert, Vector3::ZERO).is_err());
    }

    #[test]
    fn rejects_nonidentity_filter_transforms_and_invalid_depth() {
        let mut filter = SpatialFilter::new();
        filter.clip_bound_transform = Matrix4::translation(1., 0., 0.);
        let (doc, insert, _) = fixture(filter);
        assert!(encode(&doc, &insert, Vector3::ZERO).is_err());
        let mut filter = SpatialFilter::new();
        filter.front_clip = Some(-2.);
        filter.back_clip = Some(1.);
        let (doc, insert, _) = fixture(filter);
        assert!(encode(&doc, &insert, Vector3::ZERO).is_err());
    }
}
