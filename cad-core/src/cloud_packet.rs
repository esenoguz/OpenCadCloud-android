//! Strict membership and geometry checks shared by rendering and writing.
use crate::{cloud_note::LAYER, simple_plan::numbers, Result};
use acadrust::{
    entities::AttachmentPoint,
    tables::BlockRecord,
    types::{BoundingBox3D, Color, Handle, LineWeight, Vector3},
    CadDocument, EntityType,
};
use std::collections::{HashMap, HashSet};

const BAD: &str = "İşaretleme bloğu doğrulanamadı.";
const BULGE: f64 = 0.414213562373095;

fn valid_cloud_name(block: &BlockRecord) -> bool {
    let name = format!("CGMARKUP_{:X}", block.handle.value());
    let Some((_, stamp)) = block.name.split_once("_T") else { return false };
    let Ok(epoch) = stamp.parse::<u64>() else { return false };
    (1..253_402_300_800).contains(&epoch) && block.name == format!("{name}_T{epoch}")
}

#[derive(PartialEq, Debug)]
pub(crate) struct Group {
    pub cloud: Handle,
    pub block: Handle,
    name: String,
    rect: [f64; 4],
    pub data: Vec<u8>,
}
impl Group {
    // The reader retains structural entities outside the block's visible
    // member list. Check those identities only on fully decoded documents.
    pub(crate) fn check_import(&self, doc: &CadDocument) -> Result<()> {
        let block = doc.block_records.get(&self.name).ok_or(BAD)?;
        if block.handle != self.block
            || self.name != block.name
            || !valid_cloud_name(block)
            || !matches!(doc.get_entity(block.block_entity_handle),
                Some(EntityType::Block(b)) if b.common.owner_handle == self.block
                    && b.common.handle == block.block_entity_handle)
            || !matches!(doc.get_entity(block.block_end_handle),
                Some(EntityType::BlockEnd(b)) if b.common.owner_handle == self.block
                    && b.common.handle == block.block_end_handle)
        {
            return Err(BAD.into());
        }
        Ok(())
    }

    pub fn bounds(&self) -> BoundingBox3D {
        // Each 90 degree arc protrudes by half the chord times the bulge.
        let [x, y, u, v] = self.rect;
        let dx = (v - y) * BULGE / 16.;
        let dy = (u - x) * BULGE / 16.;
        BoundingBox3D::new(
            Vector3::new(x - dx, y - dy, 0.),
            Vector3::new(u + dx, v + dy, 0.),
        )
    }
}

pub(crate) fn groups(doc: &CadDocument, strict: bool) -> Result<HashMap<Handle, Group>> {
    let mut groups = HashMap::new();
    let mut used = HashSet::new();
    for item in doc.model_space_entities() {
        let EntityType::Insert(i) = item else {
            continue;
        };
        if i.common.layer != LAYER {
            continue;
        }
        let b = doc.block_records.get(&i.block_name).ok_or(BAD)?;
        let [cloud, text] = b.entity_handles.as_slice() else {
            return Err(BAD.into());
        };
        let id = i.common.handle;
        if !valid_cloud_name(b)
            || b.name != i.block_name
            || b.flags.is_xref
            || b.flags.is_xref_overlay
            || !b.xref_path.is_empty()
            || b.flags.has_attributes
            || b.flags.is_external
            || b.flags.is_xref_unloaded
            || b.flags.anonymous
            || b.base_point != Vector3::ZERO
            || b.insert_handles.as_slice() != [id]
            || i.insert_point != Vector3::ZERO
            || i.normal != Vector3::UNIT_Z
            || i.rotation != 0.
            || i.x_scale() != 1.
            || i.y_scale() != 1.
            || i.z_scale() != 1.
            || i.has_attributes()
            || i.seqend_handle.is_some()
            || i.view_rep_handle.is_some()
            || i.row_count != 1
            || i.column_count != 1
            || i.common.color != Color::ByLayer
            || cloud.value() >= i64::MAX as u64
            || text.value() != cloud.value() + 1
            || [id, b.handle, *cloud, *text]
                .into_iter()
                .any(|h| h.is_null() || !used.insert(h))
            || strict && (b.block_entity_handle.is_null() || b.block_end_handle.is_null())
        {
            return Err(BAD.into());
        }
        let Some(EntityType::LwPolyline(p)) = doc.get_entity(*cloud) else {
            return Err(BAD.into());
        };
        let Some(EntityType::MText(t)) = doc.get_entity(*text) else {
            return Err(BAD.into());
        };
        let layer = doc.layers.get(LAYER).ok_or(BAD)?;
        for c in [&i.common, &p.common, &t.common] {
            if c.layer != LAYER
                || c.line_weight != LineWeight::W1_00
                || c.invisible
                || !c.linetype.is_empty()
                || strict && c.layer_handle != Some(layer.handle)
                || !c.reactors.is_empty()
                || c.xdictionary_handle.is_some()
                || !c.extended_data.is_empty()
            {
                return Err(BAD.into());
            }
        }
        let Color::Index(color) = p.common.color else {
            return Err(BAD.into());
        };
        if !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
            || p.common.color != t.common.color
            || p.common.owner_handle != b.handle
            || t.common.owner_handle != b.handle
            || !p.is_closed
            || p.vertices.len() != 32
            || p.normal != Vector3::UNIT_Z
            || p.constant_width != 0.
            || p.elevation != 0.
            || p.thickness != 0.
            || t.normal != Vector3::UNIT_Z
            || t.rotation != 0.
            || t.dwg_x_direction
                .is_some_and(|axis| axis != Vector3::UNIT_X)
            || t.background_fill_flags != 0
            || t.is_annotative
            || !t.style.eq_ignore_ascii_case("standard")
            || t.attachment_point != AttachmentPoint::MiddleCenter
            || t.height <= 0.
            || !t.value.starts_with(crate::box_note::PREFIX)
            || !t.value.ends_with('}')
            || t.value.len() > 8191
            || t.value.bytes().any(|c| c < 32 && c != 9)
        {
            return Err(BAD.into());
        }
        let a = p.vertices[0].location;
        let z = p.vertices[16].location;
        let (w, h) = (z.x - a.x, z.y - a.y);
        let near = |v: f64, r: f64| {
            (v - r).abs() <= 32. * f64::EPSILON * (1. + v.abs() + r.abs() + a.x.abs() + a.y.abs())
        };
        // Before R2007 the rectangle height is implicit in the cloud outline.
        let height = if doc.version <= acadrust::types::DxfVersion::AC1018 {
            h * 0.8
        } else { t.rectangle_height.ok_or(BAD)? };
        if w <= 0.
            || h <= 0.
            || !near(t.rectangle_width, w * 0.8)
            || !near(height, h * 0.8)
            || t.insertion_point.z != 0.
            || !near(t.insertion_point.x, a.x + w / 2.)
            || !near(t.insertion_point.y, a.y + h / 2.)
        {
            return Err(BAD.into());
        }
        let mut data = cloud.value().to_le_bytes().to_vec();
        data.push(color);
        numbers(
            &mut data,
            &[
                t.insertion_point.x,
                t.insertion_point.y,
                t.rectangle_width,
                height,
                t.height,
            ],
        )?;
        data.extend_from_slice(&(t.value.len() as u16).to_le_bytes());
        data.extend_from_slice(t.value.as_bytes());
        for (j, v) in p.vertices.iter().enumerate() {
            let s = (j % 8) as f64 / 8.;
            let (x, y) = match j / 8 {
                0 => (s, 0.),
                1 => (1., s),
                2 => (1. - s, 1.),
                _ => (0., 1. - s),
            };
            if v.bulge != BULGE
                || v.start_width != 0.
                || v.end_width != 0.
                || !near(v.location.x, a.x + x * w)
                || !near(v.location.y, a.y + y * h)
            {
                return Err(BAD.into());
            }
            numbers(&mut data, &[v.location.x, v.location.y])?;
        }
        groups.insert(
            id,
            Group {
                cloud: *cloud,
                block: b.handle,
                name: b.name.clone(),
                rect: [a.x, a.y, z.x, z.y],
                data,
            },
        );
    }
    Ok(groups)
}

#[test]
#[ignore = "check.ps1 verifies all three DWGs with ACadSharp"]
fn independent_cloud_cycle() -> Result<()> {
    use crate::{cloud_note::apply, read, sample};
    use std::io::Write;
    let prefix = std::env::var("CLOUD_FIXTURE").unwrap();
    let record = |color: u8, note: &str| {
        let mut p = vec![];
        numbers(&mut p, &[200., 25., 240., 80.]).unwrap();
        p.push(color);
        p.extend_from_slice(&(note.len() as u16).to_le_bytes());
        p.extend_from_slice(note.as_bytes());
        p
    };
    let base = sample()?;
    let mut command = vec![0, 1, 0];
    command.extend_from_slice(&1798302364_u64.to_le_bytes());
    command.extend(record(1, "SALON 01\nÖlçü {A}"));
    let added = apply(&base, &command)?;
    let doc = read(&added)?;
    let g = groups(&doc, true)?;
    let h = g.values().next().unwrap().cloud.value().to_le_bytes();
    let edited = apply(
        &added,
        &[vec![1], h.to_vec(), record(3, "Bölüm 2\nÖlçü {B}")].concat(),
    )?;
    let removed = apply(&edited, &[vec![2], h.to_vec()].concat())?;
    for (name, data) in [("added", added), ("edited", edited), ("removed", removed)] {
        let mut file = std::fs::File::create_new(format!("{prefix}-{name}.dwg")).unwrap();
        file.write_all(&data).unwrap();
    }
    Ok(())
}
