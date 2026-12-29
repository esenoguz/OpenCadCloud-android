//! Route external markup edits before the isolated writer can publish a result.
use super::*;
use acadrust::types::Handle;

#[derive(Clone, Copy)]
pub(crate) enum Markup {
    Pen,
    BoxAdd,
    BoxChange,
    Cloud,
    Dimension,
    Table,
}

impl Markup {
    pub(crate) fn attempt(self, bytes: &[u8], payload: &[u8]) -> Result<Option<Vec<u8>>> {
        if payload.is_empty() || payload.len() > 384 * 1024 {
            return Err("Invalid annotation packet size".into());
        }
        let legacy = crate::external::is_legacy(bytes);
        let Ok((doc, records)) = crate::external::annotation_input(bytes) else { return Ok(None) };
        if matches!(self, Self::Cloud) && payload[0] == 0 {
            let count = u16::from_le_bytes(payload.get(1..3).ok_or("Missing cloud count")?.try_into()?) as usize;
            if !(1..=256).contains(&count) {
                return Err("Invalid cloud count".into());
            }
            // Each private block adds six records. Decide compatibility before creating the donor.
            let layer = usize::from(doc.layers.get(crate::cloud_note::LAYER).is_none());
            if records + 6 * count + layer > MAX_RECORDS
                || doc.block_records.len() + count > 130
                || doc.layers.len() + layer > 64
            {
                return Ok(None);
            }
        }
        // One erasure binds the entire pen transaction, including split strokes.
        let erased = if matches!(self, Self::Pen) {
            strokes::erase_targets(&doc, payload)?
        } else {
            Vec::new()
        };
        let changing = match self {
            Self::Pen => !erased.is_empty(),
            Self::BoxAdd => false,
            Self::BoxChange => true,
            Self::Dimension | Self::Table | Self::Cloud => match payload[0] {
                0 => false,
                1 | 2 => true,
                _ => return Err("Invalid annotation operation".into()),
            },
        };
        if changing && matches!(self, Self::Dimension) {
            let id = Handle::new(u64::from_le_bytes(
                payload.get(1..9).ok_or("Missing dimension handle")?.try_into()?,
            ));
            // A legacy palette dimension can be exposed by the compatibility
            // catalog. It has no application-owned picture to retire in Rust.
            if let Some(EntityType::Dimension(dim)) = doc.get_entity(id) {
                if !crate::import_style::annotation_layer(&dim.base().common.layer) {
                    return Ok(None);
                }
            }
        }
        let result = match self {
            Self::Pen => strokes::write(bytes, payload, doc, &erased).map(Some),
            Self::BoxAdd | Self::BoxChange => notes::write(bytes, payload, matches!(self, Self::BoxChange), doc).map(Some),
            Self::Cloud => markup::write(bytes, payload, doc).map(Some),
            Self::Dimension => dims::write_dimension(bytes, payload, doc, records),
            Self::Table => dims::write_table(bytes, payload, doc, records),
        };
        // A target, dependency or readback failure on an admitted edit must
        // propagate as a JNI exception. Null would retry via the legacy donor.
        if legacy || changing || bytes.len() > crate::external::SURVEY_THRESHOLD {
            result
        } else {
            Ok(result.ok().flatten())
        }
    }
}
