//! Only accept our own editable dimensions and their complete display blocks.
use crate::{
    dim_note::{drawing_dstyle, geometry, LAYER},
    simple_plan::numbers,
    Result,
};
use acadrust::{
    entities::{AttachmentPoint, Dimension},
    types::{BoundingBox3D, Color, Handle, LineWeight, Vector3},
    CadDocument, EntityType,
};
use std::collections::{HashMap, HashSet};

const BAD: &str = "Ölçü bloğu doğrulanamadı.";
#[derive(Debug, PartialEq)]
pub(crate) struct Group {
    pub block: Handle,
    pub members: Vec<Handle>,
    pub data: Vec<u8>,
    definition: [f64; 8],
    rect: [f64; 4],
}
impl Group {
    pub(crate) fn import_font(&self, doc: &CadDocument) -> Result<u8> {
        let Some(EntityType::MText(t)) = doc.get_entity(*self.members.last().ok_or(BAD)?) else {
            return Err(BAD.into());
        };
        crate::import_style::annotation_font(doc, t)
    }

    pub fn bounds(&self) -> BoundingBox3D {
        let [l, b, r, t] = self.rect;
        BoundingBox3D::new(Vector3::new(l, b, 0.), Vector3::new(r, t, 0.))
    }
}
macro_rules! check {
    ($ok:expr) => {
        if !$ok {
            #[cfg(test)]
            eprintln!("Invalid dimension at {}", line!());
            return Err(BAD.into());
        }
    };
}
pub(crate) fn groups(doc: &CadDocument, strict: bool) -> Result<HashMap<Handle, Group>> {
    let mut result = HashMap::new();
    let mut used = HashSet::new();
    for item in doc
        .model_space_entities()
        .filter(|e| e.common().layer == LAYER)
    {
        let EntityType::Dimension(d) = item else {
            return Err(BAD.into());
        };
        let base = d.base();
        let c = &base.common;
        let id = c.handle;
        let Color::Index(color) = c.color else {
            return Err(BAD.into());
        };
        let layer = doc.layers.get(LAYER).ok_or(BAD)?;
        let valid = |e: &EntityType| {
            let x = e.common();
            x.layer == LAYER
                && (!strict || x.layer_handle == Some(layer.handle))
                && x.color == c.color
                && x.line_weight == LineWeight::W0_25
                && !x.invisible
                && x.linetype.is_empty()
                && x.reactors.is_empty()
                && x.xdictionary_handle.is_none()
        };
        check!(
            valid(item)
                && matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
                && !id.is_null()
                && used.insert(id)
                && id.value() <= i64::MAX as u64
        );
        let (kind, a, b, loc, rotation, ext) = match &**d {
            Dimension::Linear(v) => (
                3,
                v.first_point,
                v.second_point,
                v.definition_point,
                v.rotation,
                v.ext_line_rotation,
            ),
            Dimension::Aligned(v) => (
                4,
                v.first_point,
                v.second_point,
                v.definition_point,
                0.,
                v.ext_line_rotation,
            ),
            _ => return Err(BAD.into()),
        };
        check!(a.z == 0. && b.z == 0. && loc.z == 0. && ext == 0. && base.definition_point == loc);
        check!(
            base.normal == Vector3::UNIT_Z
                && base.insertion_point == Vector3::ZERO
                && base.insertion_scale == Vector3::new(1., 1., 1.)
                && base.insertion_rotation == 0.
                && base.block_name.starts_with("*D")
        );
        check!(
            base.style_name.eq_ignore_ascii_case("standard")
                && doc
                    .dim_styles
                    .get(&base.style_name)
                    .is_some_and(|s| s.handle == doc.header.current_dimstyle_handle)
                && base.text_rotation == 0.
                && base.horizontal_direction == 0.
                && base.dwg_flags_byte == 2
                && base.text_user_positioned
                && base.text.is_empty()
                && base.user_text.as_deref().unwrap_or("").is_empty()
        );
        let block = doc.block_records.get(&base.block_name).ok_or(BAD)?;
        let f = &block.flags;
        check!(
            f.anonymous
                && !f.is_xref
                && !f.is_external
                && !f.is_xref_overlay
                && !f.is_xref_unloaded
                && !f.has_attributes
                && block.xref_path.is_empty()
                && block.base_point == Vector3::ZERO
                && block.insert_handles.is_empty()
        );
        let start = block.handle.value();
        let members = &block.entity_handles;
        check!(
            start > 0
                && start < i64::MAX as u64
                && members.len() == 4
                && (start..=start + 6).all(|n| used.insert(Handle::new(n)))
        );
        check!(
            block.block_entity_handle.value() == start + 1
                && block.block_end_handle.value() == start + 6
                && matches!(doc.get_entity(block.block_entity_handle),Some(EntityType::Block(v)) if v.common.owner_handle==block.handle)
                && matches!(doc.get_entity(block.block_end_handle),Some(EntityType::BlockEnd(v)) if v.common.owner_handle==block.handle)
        );
        let Some(EntityType::MText(t)) = doc.get_entity(members[3]) else {
            return Err(BAD.into());
        };
        let h = t.height;
        let g = geometry(kind, a, b, loc, h)?;
        let app = doc.app_ids.get("ACAD").ok_or(BAD)?;
        check!(
            matches!(c.extended_data.raw_dwg_eed.as_slice(),[(k,v)] if *k==app.handle.value()&&*v==drawing_dstyle(doc,h))
        );
        check!(
            rotation == g.rotation
                && base.actual_measurement == g.value
                && base.text_middle_point == g.mid
        );
        let mut data = id.value().to_le_bytes().to_vec();
        data.push(color);
        let mut rect = [g.mid.x - h, g.mid.y - h, g.mid.x + h, g.mid.y + h];
        let mut include = |p: Vector3| {
            rect[0] = rect[0].min(p.x);
            rect[1] = rect[1].min(p.y);
            rect[2] = rect[2].max(p.x);
            rect[3] = rect[3].max(p.y);
        };
        for (i, &handle) in members.iter().enumerate() {
            let child = doc.get_entity(handle).ok_or(BAD)?;
            let x = child.common();
            check!(
                handle.value() == start + 2 + i as u64
                    && x.owner_handle == block.handle
                    && valid(child)
                    && x.extended_data.is_empty()
                    && x.extended_data.raw_dwg_eed.is_empty()
            );
            data.extend_from_slice(&handle.value().to_le_bytes());
            if i < 3 {
                let EntityType::Line(l) = child else {
                    return Err(BAD.into());
                };
                let (p, q) = g.lines[i];
                check!(
                    l.start == p && l.end == q && l.normal == Vector3::UNIT_Z && l.thickness == 0.
                );
                include(p);
                include(q);
                numbers(&mut data, &[p.x, p.y, q.x, q.y])?;
            }
        }
        // Older files used the directed measurement vector. Preserve their
        // exact stored orientation when reading, even for right-to-left picks.
        let u = t.dwg_x_direction.ok_or(BAD)?;
        let p = g.mid;
        check!(
            t.insertion_point == p
                && t.value == format!("{:.2}", g.value)
                && t.rectangle_width == g.value.max(12. * h)
        );
        check!(
            (u == g.axis || u == g.label_axis())
                && t.normal == Vector3::UNIT_Z
                && t.attachment_point == AttachmentPoint::MiddleCenter
                && t.style.eq_ignore_ascii_case("standard")
                && !t.is_annotative
                && t.background_fill_flags == 0
        );
        numbers(&mut data, &[p.x, p.y, u.x, u.y, h, t.rectangle_width])?;
        data.extend_from_slice(&(t.value.len() as u16).to_le_bytes());
        data.extend_from_slice(t.value.as_bytes());
        result.insert(
            id,
            Group {
                block: block.handle,
                members: members.clone(),
                data,
                definition: [kind as f64, a.x, a.y, b.x, b.y, loc.x, loc.y, rotation],
                rect,
            },
        );
    }
    Ok(result)
}
#[test]
fn imported_dimension_text_keeps_empty_standard_distinct_from_txt() -> Result<()> {
    let mut packet = vec![0; 9];
    packet.push(3);
    packet.extend_from_slice(b"4 0 5 3 0 0 30 40 50 20\n");
    let bytes = crate::dim_note::apply(&crate::blank()?, &packet)?;
    let mut doc = crate::read(&bytes)?;
    let group = groups(&doc, true)?.into_values().next().ok_or(BAD)?;
    for (name, code) in [("", 0), ("txt", 1), ("TXT.SHX", 1)] {
        doc.text_styles.get_mut("Standard").unwrap().font_file = name.into();
        assert_eq!(group.import_font(&doc)?, code);
    }
    doc.text_styles.get_mut("Standard").unwrap().font_file = "../txt.shx".into();
    assert!(group.import_font(&doc).is_err());
    Ok(())
}

#[test]
fn inconsistent_dimension_pictures_are_rejected() -> Result<()> {
    let mut packet = vec![0; 9];
    packet.push(3);
    packet.extend_from_slice(b"4 0 5 3 0 0 30 40 50 20\n");
    let bytes = crate::dim_note::apply(&crate::blank()?, &packet)?;
    for case in 0..4 {
        let mut doc = crate::read(&bytes)?;
        let (id, g) = groups(&doc, true)?.into_iter().next().ok_or(BAD)?;
        match case {
            0 => doc
                .get_entity_mut(id)
                .unwrap()
                .common_mut()
                .extended_data
                .raw_dwg_eed
                .clear(),
            1 => {
                doc.get_entity_mut(g.members[0])
                    .unwrap()
                    .common_mut()
                    .owner_handle = Handle::NULL
            }
            2 => {
                if let Some(EntityType::MText(t)) = doc.get_entity_mut(g.members[3]) {
                    t.value = "49.99".into()
                }
            }
            _ => {
                if let Some(EntityType::Line(l)) = doc.get_entity_mut(g.members[1]) {
                    l.start.x += 1.
                }
            }
        }
        assert!(groups(&doc, true).is_err());
    }
    Ok(())
}
#[test]
#[ignore = "check.ps1 verifies these exports independently"]
fn dimension_exports() -> Result<()> {
    use std::io::Write;
    let prefix = std::env::var("DIMENSION_FIXTURE").unwrap();
    let mut data = crate::sample()?;
    let mut id = 0u64;
    for (stage, op, color, body) in [
        ("added", 0, 1, "3 0 5 3 0 0 30 40 50 20\n"),
        ("aligned", 0, 3, "4 0 5 3 0 0 30 40 50 20\n"),
        ("edited", 1, 5, "3 0 5 3 0 0 30 40 15 70\n"),
        ("removed", 2, 5, ""),
    ] {
        let mut packet = vec![op];
        packet.extend_from_slice(&(if op == 0 { 0 } else { id }).to_le_bytes());
        packet.push(color);
        packet.extend_from_slice(body.as_bytes());
        data = crate::dim_note::apply(&data, &packet)?;
        if id == 0 {
            id = groups(&crate::read(&data)?, true)?
                .keys()
                .next()
                .ok_or(BAD)?
                .value();
        }
        std::fs::File::create_new(format!("{prefix}-{stage}.dwg"))
            .unwrap()
            .write_all(&data)
            .unwrap();
    }
    Ok(())
}
