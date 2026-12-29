//! Edits address one independent model-space draft LINE by its DWG handle.
#[cfg(test)]
use crate::read;
use crate::{simple_plan, verified, Result};
use acadrust::{
    types::{Color, Handle, LineWeight, Transparency, Vector3},
    EntityType,
};

const LAYER: &str = "OpenCadCloud";
const INVALID: &str = "Çizgi veya düzenleme verisi doğrulanamadı.";

pub(crate) fn palette(color: i32) -> bool {
    matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
}

pub(crate) fn apply(bytes: &[u8], id: i64, xy: &[f64], color: i32, delete: bool) -> Result<Vec<u8>> {
    // The authored plan check also verifies unique model membership, layer
    // visibility, lock state, ownership and the immutable sample prefix.
    let (mut doc, _) = simple_plan::validated(bytes)?;
    if xy.len() != 4 || id <= 0 || !palette(color) {
        return Err(INVALID.into());
    }
    if delete {
        let Some(EntityType::Line(line)) = doc.get_entity(Handle::new(id as u64)) else {
            return Err(INVALID.into());
        };
        if xy != [line.start.x, line.start.y, line.end.x, line.end.y]
            || line.common.color != Color::from_index(color as i16)
        {
            return Err(INVALID.into());
        }
    }
    mutate(&mut doc, LAYER, id, if delete { &[] } else { xy }, color)?;
    let output = verified(&mut doc)?;
    simple_plan::encode(&output)?;
    Ok(output)
}

// The caller enumerates the actual model membership before this check.
pub(super) fn check_member(
    doc: &acadrust::CadDocument,
    layer_name: &str,
    handle: Handle,
) -> Result<()> {
    check_visible_member(doc, layer_name, handle, 0)
}

pub(crate) fn check_visible_member(
    doc: &acadrust::CadDocument, layer_name: &str, handle: Handle, visible_layer: u64,
) -> Result<()> {
    let Some(EntityType::Line(line)) = doc.get_entity(handle) else {
        return Err(INVALID.into());
    };
    if line.start.z != 0. || line.end.z != 0. || line.thickness != 0. || line.normal != Vector3::UNIT_Z {
        return Err(INVALID.into());
    }
    check_visible_style(doc, layer_name, handle, visible_layer)
}

pub(super) fn check_style(doc: &acadrust::CadDocument, layer_name: &str, handle: Handle) -> Result<()> {
    check_visible_style(doc, layer_name, handle, 0)
}

pub(super) fn check_visible_style(
    doc: &acadrust::CadDocument, layer_name: &str, handle: Handle, visible_layer: u64,
) -> Result<()> {
    let model = doc.block_records.get("*Model_Space").ok_or(INVALID)?;
    let layer = doc.layers.get(layer_name).ok_or(INVALID)?;
    let c = doc.get_entity(handle).ok_or(INVALID)?.common();
    let authored = matches!(layer_name, LAYER | crate::foreign::NAME);
    // A session override applies only to its original off source layer.
    // Keep the DWG flags unchanged for baseline serialization and readback.
    if visible_layer != 0 && (authored || layer.handle.value() != visible_layer
        || !layer.is_off() || !layer.xref_block_record_handle.is_null())
    {
        return Err(INVALID.into());
    }
    if (visible_layer == 0 && layer.is_off())
        || layer.is_frozen()
        || layer.is_locked()
        || layer.flags.xref_dependent
        || layer_name.contains('|')
        || layer.name != layer_name
        || (!authored && crate::import_style::annotation_layer(layer_name))
        || c.handle != handle
        || c.owner_handle != model.handle
        || c.layer != layer_name
        || c.layer_handle != Some(layer.handle)
        || (authored && c.line_weight != LineWeight::W0_25)
        || !(matches!(c.color, Color::Index(aci) if palette(i32::from(aci)))
            || (!authored && c.color == Color::ByLayer))
        || c.color_name.is_some()
        || c.color_book_handle.is_some()
        || c.transparency != Transparency::BY_LAYER
        || c.invisible
        || !c.reactors.is_empty()
        || c.xdictionary_handle.is_some()
        || c.has_ds_data
        || c.full_visual_style_handle.is_some()
        || c.face_visual_style_handle.is_some()
        || c.edge_visual_style_handle.is_some()
        || c.shadow_flags != 0
        || c.graphic_data.is_some()
        || !c.extended_data.is_empty()
        || !c.extended_data.raw_dwg_eed.is_empty()
    {
        return Err(INVALID.into());
    }
    Ok(())
}

pub(super) fn mutate(
    doc: &mut acadrust::CadDocument,
    layer_name: &str,
    id: i64,
    xy: &[f64],
    color: i32,
) -> Result<()> {
    mutate_visible(doc, layer_name, id, xy, color, 0)
}

pub(super) fn mutate_visible(
    doc: &mut acadrust::CadDocument, layer_name: &str, id: i64, xy: &[f64], color: i32,
    visible_layer: u64,
) -> Result<()> {
    let handle = Handle::new(u64::try_from(id).map_err(|_| INVALID)?);
    if handle.is_null() || !(palette(color) || (color == 256 &&
        doc.get_entity(handle).is_some_and(|e| e.common().color == Color::ByLayer))) {
        return Err(INVALID.into());
    }
    let replacement = match xy {
        [] => None,
        &[x, y, u, v] if xy.iter().all(|n| n.abs() <= 1e8) && (x - u).hypot(y - v) >= 1e-8 => {
            Some((Vector3::new(x, y, 0.), Vector3::new(u, v, 0.)))
        }
        _ => return Err(INVALID.into()),
    };
    let model = doc.block_records.get("*Model_Space").ok_or(INVALID)?;
    if !model.entity_handles.contains(&handle) {
        return Err(INVALID.into());
    }
    check_visible_member(doc, layer_name, handle, visible_layer)?;
    if let Some((start, end)) = replacement {
        let Some(EntityType::Line(line)) = doc.get_entity_mut(handle) else {
            return Err(INVALID.into());
        };
        line.start = start;
        line.end = end;
        line.common.color = Color::from_index(color as i16);
    } else {
        let count = doc.entity_count();
        doc.remove_entity(handle).ok_or(INVALID)?;
        if doc.entity_count() + 1 != count {
            return Err(INVALID.into());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{append_line, blank, draft_line, sample};

    fn last_id(data: &[u8]) -> i64 {
        let doc = read(data).unwrap();
        let item = doc.model_space_entities().last().unwrap();
        item.common().handle.value() as i64
    }

    #[test]
    fn edit_in_place_and_delete_preserve_the_other_entities() {
        let source = sample().unwrap();
        let first = draft_line(&source, [5., 10., 15., 20.], 7).unwrap();
        let target = last_id(&first);
        let second = draft_line(&first, [6., 3., 4., 7.], 30).unwrap();
        let original = read(&second).unwrap();
        let edited = apply(&second, target, &[20., 40., -8., 81.], 110, false).unwrap();
        let doc = read(&edited).unwrap();
        let ids = |d: &acadrust::CadDocument| {
            d.model_space_entities()
                .map(|e| e.common().handle)
                .collect::<Vec<_>>()
        };
        let handle = Handle::new(target as u64);
        assert_eq!(ids(&doc), ids(&original));
        let Some(EntityType::Line(line)) = doc.get_entity(handle) else {
            panic!("missing edited line")
        };
        assert_eq!(line.start, Vector3::new(20., 40., 0.));
        assert_eq!(line.end, Vector3::new(-8., 81., 0.));
        assert_eq!(line.common.color, Color::Index(110));
        assert_eq!(line.common.line_weight, LineWeight::W0_25);
        let selected = [20., 40., -8., 81.];
        assert!(apply(&edited, target, &[], 110, true).is_err());
        assert!(apply(&edited, target, &[5., 10., 15., 20.], 110, true).is_err());
        assert!(apply(&edited, target, &selected, 7, true).is_err());
        let deleted = apply(&edited, target, &selected, 110, true).unwrap();
        let doc = read(&deleted).unwrap();
        assert!(doc.get_entity(handle).is_none());
        assert_eq!(last_id(&deleted), last_id(&second));
        let mut remaining = ids(&original);
        remaining.retain(|&id| id != handle);
        assert_eq!(ids(&doc), remaining);
        let expected = draft_line(&source, [6., 3., 4., 7.], 30).unwrap();
        assert_eq!(
            crate::scene(&doc, true).unwrap()["lines"],
            crate::scene(&read(&expected).unwrap(), true).unwrap()["lines"]
        );
        assert!(apply(&deleted, target, &selected, 110, true).is_err());
    }

    #[test]
    fn sample_walls_layer_zero_and_other_aci_values_are_not_targets() {
        let sample = sample().unwrap();
        let wall = read(&sample)
            .unwrap()
            .model_space_entities()
            .next()
            .unwrap()
            .common()
            .handle;
        let zero = append_line(&sample, [0., 0., 0., 1., 2., 0.]).unwrap();
        let draft = draft_line(&zero, [1., 2., 3., 4.], 99).unwrap();
        for id in [
            wall.value() as i64,
            last_id(&zero),
            last_id(&draft),
            0,
            -1,
            i64::MAX,
        ] {
            assert!(apply(&draft, id, &[0., 1., 2., 3.], 1, false).is_err());
            assert!(apply(&draft, id, &[1., 2., 3., 4.], 1, true).is_err());
        }
    }

    #[test]
    fn rejects_partial_or_invalid_changes_and_allows_deleting_the_last_line() {
        let data = draft_line(&blank().unwrap(), [1., 2., 3., 4.], 1).unwrap();
        let id = last_id(&data);
        for xy in [
            &[0., 1.][..],
            &[0.; 4],
            &[0., 0., f64::NAN, 1.],
            &[0., 0., 1., 1e9],
        ] {
            assert!(apply(&data, id, xy, 7, false).is_err());
        }
        for color in [0, 99, 256, -1] {
            assert!(apply(&data, id, &[1., 2., 3., 4.], color, true).is_err());
        }
        let empty = apply(&data, id, &[1., 2., 3., 4.], 1, true).unwrap();
        assert_eq!(read(&empty).unwrap().entity_count(), 0);
    }
}
