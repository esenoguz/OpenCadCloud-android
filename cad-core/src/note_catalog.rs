//! Callers validate box pairs and any cloud blocks before listing them.
use crate::{box_note, cloud_note, Result};
use acadrust::{
    types::{Color, Handle},
    CadDocument, EntityType,
};
use serde_json::json;

const BAD: &str = "Not listesi doğrulanamadı.";
const MAX_BYTES: usize = 16 * 1024 * 1024;

pub(crate) fn append(doc: &CadDocument, out: &mut Vec<u8>) -> Result<()> {
    out.push(b'[');
    let start = out.len();
    // cg_annotation_list visits notes in forward drawing order. A cloud's
    // INSERT locates its block, but the editor targets the enclosed polyline.
    for item in doc.model_space_entities() {
        let (text, outline, created) = match item {
            EntityType::MText(t) if t.common.layer == box_note::LAYER => {
                if crate::box_packet::standalone(doc, t)?.is_some() {
                    let height = t.rectangle_height.or_else(|| box_note::legacy_height(doc, t)).ok_or(BAD)?;
                    let Color::Index(color) = t.common.color else {return Err(BAD.into())};
                    let row=json!({
                        "createdAt":0, "mtext":true, "standalone":true,
                        "handle":format!("{:X}",t.common.handle.value()),
                        "rect":box_note::standalone_rect(t, height), "color":color,
                        "note":t.value.strip_prefix(box_note::STANDALONE).ok_or(BAD)?
                    });
                    if out.len()!=start {out.push(b',');}
                    serde_json::to_writer(&mut *out,&row).map_err(|_|BAD)?;
                    if out.len()>=MAX_BYTES {return Err(BAD.into());}
                    continue;
                }
                let frame = Handle::new(t.common.handle.value().checked_add(1).ok_or(BAD)?);
                (t.common.handle, frame, 0)
            }
            EntityType::Insert(i) if i.common.layer == cloud_note::LAYER => {
                let block = doc.block_records.get(&i.block_name).ok_or(BAD)?;
                let &[cloud, text] = block.entity_handles.as_slice() else {
                    return Err(BAD.into());
                };
                let (_, stamp) = block.name.split_once("_T").ok_or(BAD)?;
                let epoch = stamp.parse::<u64>().map_err(|_| BAD)?;
                (text, cloud, epoch)
            }
            _ => continue,
        };
        let Some(EntityType::MText(t)) = doc.get_entity(text) else {
            return Err(BAD.into());
        };
        let Some(EntityType::LwPolyline(p)) = doc.get_entity(outline) else {
            return Err(BAD.into());
        };
        let Color::Index(color) = p.common.color else {
            return Err(BAD.into());
        };
        let framed = matches!(item, EntityType::MText(_));
        let id = if framed { text } else { outline }.value();
        let a = p.vertices.first().ok_or(BAD)?.location;
        let (ix, iy) = if framed { (2, 2) } else { (8, 16) };
        let x = p.vertices.get(ix).ok_or(BAD)?.location.x;
        let y = p.vertices.get(iy).ok_or(BAD)?.location.y;
        let rect = [a.x.min(x), a.y.min(y), (x - a.x).abs(), (y - a.y).abs()];
        if out.len() != start {
            out.push(b',');
        }
        // Pass raw MTEXT through JSON. Android's markupPlainText decodes it
        // once, distinguishing automatic wraps from user-entered paragraphs.
        let row = json!({
            "createdAt": created, "mtext": framed, "handle": format!("{id:X}"),
            "rect": rect, "color": color, "note": t.value
        });
        serde_json::to_writer(&mut *out, &row).map_err(|_| BAD)?;
        if out.len() >= MAX_BYTES {
            return Err(BAD.into());
        }
    }
    out.push(b']');
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn record(out: &mut Vec<u8>, xy: [f64; 4], color: u8, note: &str) {
        for v in xy {
            out.extend_from_slice(&v.to_le_bytes());
        }
        out.push(color);
        out.extend_from_slice(&(note.len() as u16).to_le_bytes());
        out.extend_from_slice(note.as_bytes());
    }

    #[test]
    fn appends_empty_array_without_replacing_existing_bytes() -> Result<()> {
        let mut out = b"notes=".to_vec();
        append(&crate::read(&crate::sample()?)?, &mut out)?;
        assert_eq!(out, b"notes=[]");
        Ok(())
    }

    #[test]
    fn cloud_then_reversed_box_preserve_edit_targets_and_raw_mtext() -> Result<()> {
        let mut cloud = vec![0, 1, 0];
        cloud.extend_from_slice(&1_800_000_000u64.to_le_bytes());
        let raw = "123456789012345678901234İ\n\"{a}\\🙂";
        record(&mut cloud, [-12.5, 10., 80., 40.], 30, raw);
        let data = cloud_note::apply(&crate::blank()?, &cloud)?;
        let mut frame = vec![1, 0];
        record(&mut frame, [30., 45., 5., -5.], 4, "Kutu");
        let data = box_note::append(&data, &frame)?;
        let doc = crate::read(&data)?;
        let groups = crate::cloud_packet::groups(&doc, true)?;
        let cloud_id = groups.values().next().unwrap().cloud.value();
        let pairs = crate::box_packet::pairs(&doc)?;
        let box_id = pairs.keys().next().unwrap().value();
        let mut out = Vec::new();
        append(&doc, &mut out)?;
        let entries: serde_json::Value = serde_json::from_slice(&out).unwrap();
        let encoded = box_note::encode_note(raw)?.0;
        assert!(encoded.contains(r"\P{}İ\P"));
        assert!(encoded.contains(r"\U+D83D\U+DE42"));
        assert_eq!(
            entries,
            json!([
                {"createdAt": 1800000000, "mtext": false, "handle": format!("{cloud_id:X}"),
                 "rect": [-12.5, 10., 80., 40.], "color": 30, "note": encoded},
                {"createdAt": 0, "mtext": true, "handle": format!("{box_id:X}"),
                 "rect": [5., -5., 25., 50.], "color": 4, "note": box_note::encode_note("Kutu")?.0}
            ])
        );
        Ok(())
    }
}
