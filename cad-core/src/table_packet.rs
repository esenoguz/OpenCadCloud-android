//! Coordinate schedules keep model-space INSERT identity and ordered block members.
use crate::{simple_plan::numbers, table_note::LAYER, Result};
use acadrust::{
    entities::AttachmentPoint,
    types::{BoundingBox3D, Color, Handle, LineWeight, Vector3},
    CadDocument, EntityType,
};
use std::collections::{HashMap, HashSet};

const BAD: &str = "Koordinat tablosu doğrulanamadı.";
use crate::table_note::COL as COLUMNS;

#[derive(Debug, PartialEq)]
pub(crate) struct Group {
    pub block: Handle,
    pub members: Vec<Handle>,
    pub data: Vec<u8>,
    name: String,
    rect: [f64; 4],
}

impl Group {
    pub(crate) fn import_font(&self, doc: &CadDocument) -> Result<u8> {
        let block = doc.block_records.get(&self.name).ok_or(BAD)?;
        let start = self.block.value();
        check(
            start > 0
                && start <= i64::MAX as u64 - self.members.len() as u64 - 2
                && block.block_entity_handle.value() == start + 1
                && block.block_end_handle.value() == start + self.members.len() as u64 + 2,
        )?;
        let mut font = None;
        for (index, &id) in self.members.iter().enumerate() {
            check(id.value() == start + 2 + index as u64)?;
            if let EntityType::MText(t) = doc.get_entity(id).ok_or(BAD)? {
                check(t.dwg_x_direction == Some(Vector3::UNIT_X) && t.value != "-0.0000")?;
                let code = crate::import_style::annotation_font(doc, t)?;
                check(font.is_none_or(|old| old == code))?;
                font = Some(code);
            }
        }
        font.ok_or_else(|| BAD.into())
    }

    pub fn bounds(&self) -> BoundingBox3D {
        let [x, y, w, h] = self.rect;
        BoundingBox3D::new(Vector3::new(x, y - h, 0.), Vector3::new(x + w, y, 0.))
    }
}

fn check(value: bool) -> Result<()> {
    if value {
        Ok(())
    } else {
        Err(BAD.into())
    }
}

pub(crate) fn cell_value(row: usize, col: usize, value: &str) -> bool {
    if row == 0 {
        return value == ["No", "X", "Y", "Z"][col];
    }
    if col == 0 {
        return value == row.to_string();
    }
    if col == 3 && value == "-" {
        return true;
    }
    value.len() <= 18
        && value
            .parse::<f64>()
            .is_ok_and(|v| v.is_finite() && format!("{v:.4}") == value)
}

pub(crate) fn groups(doc: &CadDocument, strict: bool) -> Result<HashMap<Handle, Group>> {
    let mut result = HashMap::new();
    let mut used = HashSet::new();
    for item in doc.model_space_entities() {
        if item.common().layer != LAYER {
            continue;
        }
        let EntityType::Insert(i) = item else {
            return Err(BAD.into());
        };
        let b = doc.block_records.get(&i.block_name).ok_or(BAD)?;
        let id = i.common.handle;
        let cols = if b.name.starts_with("OCC_XYZ_") { 4 } else { 3 };
        let prefix = if cols == 4 { "OCC_XYZ_" } else { "OCC_XY_" };
        let members = &b.entity_handles;
        check((13..=1286).contains(&members.len()))?;
        let rows = (members.len() - cols - 2) / (cols + 1);
        let grid = cols + rows + 2;
        let Color::Index(color) = i.common.color else {
            return Err(BAD.into());
        };
        check(
            (2..=256).contains(&rows)
                && grid + cols * rows == members.len()
                && color > 0
                && b.name == format!("{prefix}{}", b.handle.value())
                && b.name == i.block_name
                && !b.flags.is_xref
                && !b.flags.is_external
                && !b.flags.is_xref_overlay
                && !b.flags.is_xref_unloaded
                && !b.flags.has_attributes
                && !b.flags.anonymous
                && b.xref_path.is_empty()
                && b.base_point == Vector3::ZERO
                && b.insert_handles.as_slice() == [id]
                && i.insert_point.z == 0.
                && i.normal == Vector3::UNIT_Z
                && i.rotation == 0.
                && i.x_scale() == 1.
                && i.y_scale() == 1.
                && i.z_scale() == 1.
                && !i.has_attributes()
                && i.row_count == 1
                && i.column_count == 1
                && i.view_rep_handle.is_none()
                && i.seqend_handle.is_none()
                && !id.is_null()
                && id.value() <= i64::MAX as u64
                && used.insert(id)
                && used.insert(b.handle)
                && !b.block_entity_handle.is_null()
                && !b.block_end_handle.is_null()
                && used.insert(b.block_entity_handle)
                && used.insert(b.block_end_handle)
                && matches!(doc.get_entity(b.block_entity_handle),Some(EntityType::Block(begin)) if begin.common.owner_handle==b.handle)
                && matches!(doc.get_entity(b.block_end_handle),Some(EntityType::BlockEnd(end)) if end.common.owner_handle==b.handle),
        )?;
        let layer = doc.layers.get(LAYER).ok_or(BAD)?;
        let valid = |e: &EntityType| {
            let c = e.common();
            c.layer == LAYER
                && c.line_weight == LineWeight::W0_25
                && !c.invisible
                && c.linetype.is_empty()
                && (!strict || c.layer_handle == Some(layer.handle))
                && c.reactors.is_empty()
                && c.xdictionary_handle.is_none()
                && c.extended_data.is_empty()
                && c.extended_data.raw_dwg_eed.is_empty()
        };
        check(valid(item))?;
        let Some(EntityType::MText(first)) = doc.get_entity(members[grid]) else {
            return Err(BAD.into());
        };
        let h = first.height;
        let (x, y) = (i.insert_point.x, i.insert_point.y);
        let w = COLUMNS[cols] * h;
        let depth = rows as f64 * 2.5 * h;
        check(h > 0. && (x + w).abs() <= 1e8 && (y - depth).abs() <= 1e8)?;
        let mut data = id.value().to_le_bytes().to_vec();
        numbers(&mut data, &[x, y, h])?;
        data.extend_from_slice(&(rows as u16).to_le_bytes());
        data.push(cols as u8);
        for (k, &handle) in members.iter().enumerate() {
            let child = doc.get_entity(handle).ok_or(BAD)?;
            check(
                !handle.is_null()
                    && used.insert(handle)
                    && child.common().owner_handle == b.handle
                    && valid(child),
            )?;
            let Color::Index(aci) = child.common().color else {
                return Err(BAD.into());
            };
            data.extend_from_slice(&handle.value().to_le_bytes());
            data.push(aci);
            if k < grid {
                let EntityType::Line(line) = child else {
                    return Err(BAD.into());
                };
                let (a, z) = if k <= cols {
                    let u = COLUMNS[k] * h;
                    (Vector3::new(u, 0., 0.), Vector3::new(u, -depth, 0.))
                } else {
                    let v = -((k - cols - 1) as f64) * 2.5 * h;
                    (Vector3::new(0., v, 0.), Vector3::new(w, v, 0.))
                };
                check(
                    aci == color
                        && line.start == a
                        && line.end == z
                        && line.normal == Vector3::UNIT_Z
                        && line.thickness == 0.,
                )?;
                numbers(&mut data, &[a.x, a.y, z.x, z.y])?;
            } else {
                let EntityType::MText(t) = child else {
                    return Err(BAD.into());
                };
                let row = (k - grid) / cols;
                let col = (k - grid) % cols;
                let expected = if col == 0 && row > 0 {
                    crate::table_note::row_color(row - 1)
                } else {
                    color
                };
                let p = Vector3::new((COLUMNS[col] + 0.6) * h, -(row as f64 * 2.5 + 0.6) * h, 0.);
                check(
                    aci == expected
                        && t.insertion_point == p
                        && t.height == h
                        && t.normal == Vector3::UNIT_Z
                        && t.rotation == 0.
                        && t.dwg_x_direction.is_none_or(|axis| axis == Vector3::UNIT_X)
                        && t.attachment_point == AttachmentPoint::TopLeft
                        && t.style.eq_ignore_ascii_case("standard")
                        && !t.is_annotative
                        && t.background_fill_flags == 0
                        && t.rectangle_width == (COLUMNS[col + 1] - COLUMNS[col] - 1.) * h
                        && cell_value(row, col, &t.value),
                )?;
                numbers(&mut data, &[p.x, p.y, t.rectangle_width])?;
                data.extend_from_slice(&(t.value.len() as u16).to_le_bytes());
                data.extend_from_slice(t.value.as_bytes());
            }
        }
        result.insert(
            id,
            Group {
                block: b.handle,
                members: members.clone(),
                name: b.name.clone(),
                data,
                rect: [x, y, w, depth],
            },
        );
    }
    Ok(result)
}
