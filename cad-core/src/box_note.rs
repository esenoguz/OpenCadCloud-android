//! Manage framed notes and single, explicitly marked MTEXT records.
use crate::{ensure_draft_layer, read, simple_plan, verified, Result};
use acadrust::{
    entities::{AttachmentPoint, LwPolyline, MText},
    types::{Color, Handle, LineWeight, Vector2, Vector3},
    EntityType,
};
use std::{fmt::Write, io::Read};

pub(crate) const LAYER: &str = "OpenCadCloud-Text";
pub(crate) const PREFIX: &str = r"{\fArial|b0|i0;\W1;\Q0;\pxqc;";
pub(super) const STANDALONE: &str = "{}";
const INVALID: &str = "Çerçeveli not verisi doğrulanamadı.";
const MAX_NOTE: usize = 2048;

// R2000/R2004 omit the MTEXT rectangle height. A framed note has its
// outline. Keep the exact standalone height as a tagged binary EED value.
pub(crate) const HEIGHT_TAG: &[u8] = b"\x04\x10OCC_TXH1";

pub(crate) fn legacy_height(doc: &acadrust::CadDocument, t: &MText) -> Option<f64> {
    let xd = &t.common.extended_data;
    if doc.version > acadrust::types::DxfVersion::AC1018 || t.common.layer != LAYER
        || !t.value.starts_with(STANDALONE) || !(xd.is_empty() || (xd.len()==1 && xd.get_record("ACAD").is_some())) {
        return None;
    }
    let [(id, data)] = xd.raw_dwg_eed.as_slice() else {return None};
    if *id != doc.app_ids.get("ACAD")?.handle.value() {return None;}
    let h = f64::from_le_bytes(data.strip_prefix(HEIGHT_TAG)?.try_into().ok()?);
    (h.is_finite() && h>0. && t.rectangle_height.is_none_or(|v|v==h)).then_some(h)
}

fn take<const N: usize>(input: &mut &[u8]) -> Result<[u8; N]> {
    let mut data = [0; N];
    input.read_exact(&mut data).map_err(|_| INVALID)?;
    Ok(data)
}

// Match box_note.h for AC1032: count Unicode scalars before escaping. An
// automatic wrap gets an empty group, while an explicit newline does not.
pub(crate) fn encode_note(raw: &str) -> Result<(String, usize, usize)> {
    if raw.len() > MAX_NOTE || raw.contains('\0') {
        return Err(INVALID.into());
    }
    let mut value = String::from(PREFIX);
    let (mut col, mut columns, mut rows) = (0, 0, 1);
    for ch in raw.chars() {
        if ch == '\n' || col == 24 {
            value.push_str(r"\P");
            columns = columns.max(col);
            col = 0;
            rows += 1;
            if ch == '\n' {
                continue;
            }
            value.push_str("{}");
        }
        col += 1;
        if ch.len_utf16() == 2 {
            // Keep the same surrogate escapes as the native Unicode writer.
            for unit in ch.encode_utf16(&mut [0; 2]) {
                write!(&mut value, r"\U+{unit:04X}").map_err(|_| INVALID)?;
            }
        } else {
            if matches!(ch, '\\' | '{' | '}') {
                value.push('\\');
            }
            value.push(ch);
        }
    }
    value.push('}');
    columns = columns.max(col);
    if columns == 0 || value.len() >= 8192 {
        return Err(INVALID.into());
    }
    Ok((value, columns, rows))
}

// Only the writer's escaping and automatic wrapping are valid in a marked
// record. Re-encode the decoded UTF-16 to reject arbitrary MTEXT directives.
pub(super) fn note_layout(value: &str) -> Result<(usize, usize)> {
    decode_note(value).map(|(_, columns, rows)| (columns, rows))
}

pub(super) fn decode_note(value: &str) -> Result<(String, usize, usize)> {
    let body = value.strip_prefix(PREFIX).and_then(|s| s.strip_suffix('}')).ok_or(INVALID)?;
    let mut raw = Vec::new();
    let mut units = body.encode_utf16();
    while let Some(unit) = units.next() {
        if unit != b'\\' as u16 {
            raw.push(unit);
            continue;
        }
        let code = units.next().ok_or(INVALID)?;
        match u8::try_from(code).map_err(|_| INVALID)? {
            b'\\' | b'{' | b'}' => raw.push(code),
            b'P' => {
                let mut peek = units.clone();
                if peek.next() == Some(b'{' as u16) && peek.next() == Some(b'}' as u16) {
                    units = peek;
                } else {
                    raw.push(b'\n' as u16);
                }
            }
            b'U' if units.next() == Some(b'+' as u16) => {
                let mut escaped = 0u16;
                for _ in 0..4 {
                    let ch = char::from_u32(u32::from(units.next().ok_or(INVALID)?)).ok_or(INVALID)?;
                    escaped = (escaped << 4) | ch.to_digit(16).ok_or(INVALID)? as u16;
                }
                raw.push(escaped);
            }
            _ => return Err(INVALID.into()),
        }
    }
    let text = String::from_utf16(&raw).map_err(|_| INVALID)?;
    let (canonical, columns, rows) = encode_note(&text)?;
    if value != canonical {
        return Err(INVALID.into());
    }
    Ok((text, columns, rows))
}

pub(crate) fn standalone_rect(t: &MText, height: f64) -> [f64; 4] {
    let (w, h) = (t.rectangle_width / 0.8, height / 0.8);
    let p = t.insertion_point;
    [p.x - w * 0.5, p.y - h * 0.5, w, h]
}

pub(crate) fn parse_note(input: &mut &[u8], original: Option<(&MText, f64)>) -> Result<(MText, [Vector2; 4])> {
    let mut xy = [0.0; 4];
    for v in &mut xy {
        *v = f64::from_le_bytes(take(input)?);
        if !(-1e8..=1e8).contains(v) {
            return Err(INVALID.into());
        }
    }
    let [x, y, u, v] = xy;
    let (w, h) = ((u - x).abs(), (v - y).abs());
    let [color] = take(input)?;
    let len = usize::from(u16::from_le_bytes(take(input)?));
    if w <= 0.0
        || h <= 0.0
        || !matches!(color, 1..=9 | 30 | 40 | 110 | 150 | 200 | 230)
        || !(1..=MAX_NOTE).contains(&len)
    {
        return Err(INVALID.into());
    }
    let (bytes, rest) = input.split_at_checked(len).ok_or(INVALID)?;
    *input = rest;
    let raw = std::str::from_utf8(bytes).map_err(|_| INVALID)?;
    let (value, columns, rows) = encode_note(raw)?;
    let (columns, rows) = (columns as f64, rows as f64);
    // Android sends the catalog rectangle back as two corners, even for
    // a text-only edit. Inverting those rounded corners can move the center.
    let unchanged = original.filter(|(t, height)| {
        let [a, b, width, height] = standalone_rect(t, *height);
        xy == [a, b, a + width, b + height]
    });
    let (center, width, height) = match unchanged {
        Some((t, height)) => (t.insertion_point, t.rectangle_width, height),
        None => (Vector3::new((x + u) * 0.5, (y + v) * 0.5, 0.0), w * 0.8, h * 0.8),
    };
    let mut text = MText::with_value(value, center);
    text.dwg_x_direction = Some(Vector3::UNIT_X);
    text.attachment_point = AttachmentPoint::MiddleCenter;
    text.rectangle_width = width;
    text.rectangle_height = Some(height);
    text.height = (width / (columns * 1.2)).min(height / (rows * 1.8));
    if text.height <= 0.0 {
        return Err(INVALID.into());
    }
    text.extents_width = columns * text.height * 1.2;
    text.extents_height = rows * text.height * 1.8;
    text.common.color = Color::Index(color);
    text.common.layer = LAYER.into();
    text.common.line_weight = LineWeight::W0_25;
    Ok((text, [
        Vector2::new(x, y),
        Vector2::new(u, y),
        Vector2::new(u, v),
        Vector2::new(x, v),
    ]))
}

pub(crate) fn append(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    simple_plan::encode(bytes)?;
    let mut doc = read(bytes)?;
    append_to(&mut doc, payload)?;
    let output = verified(&mut doc)?;
    simple_plan::encode(&output)?;
    Ok(output)
}

pub(super) fn append_to(doc: &mut acadrust::CadDocument, mut payload: &[u8]) -> Result<()> {
    let header = u16::from_le_bytes(take(&mut payload)?);
    let standalone = header == 0x8001;
    let count = if standalone { 1 } else { usize::from(header) };
    if !(1..=256).contains(&count)
        || !(36 * count..=(35 + MAX_NOTE) * count).contains(&payload.len())
    {
        return Err(INVALID.into());
    }
    ensure_draft_layer(doc, LAYER)?;
    for _ in 0..count {
        let (mut text, corners) = parse_note(&mut payload, None)?;
        let color = text.common.color.clone();
        if standalone {
            text.value.insert_str(0, STANDALONE);
            if doc.version <= acadrust::types::DxfVersion::AC1018 {
                let app = doc.app_ids.get("ACAD").ok_or(INVALID)?;
                let mut data = HEIGHT_TAG.to_vec();
                data.extend(text.rectangle_height.ok_or(INVALID)?.to_le_bytes());
                text.common.extended_data.raw_dwg_eed.push((app.handle.value(), data));
            }
        }
        doc.add_entity(EntityType::MText(Box::new(text)))
            .map_err(|e| e.to_string())?;
        if standalone {
            continue;
        }
        let mut frame = LwPolyline::from_points(corners.to_vec());
        frame.close();
        frame.common.color = color;
        frame.common.layer = LAYER.into();
        frame.common.line_weight = LineWeight::W0_25;
        doc.add_entity(EntityType::LwPolyline(frame))
            .map_err(|e| e.to_string())?;
    }
    if !payload.is_empty() {
        return Err(INVALID.into());
    }
    Ok(())
}

pub(crate) fn change(bytes: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    simple_plan::encode(bytes)?;
    let mut doc = read(bytes)?;
    change_in(&mut doc, payload)?;
    let output = verified(&mut doc)?;
    simple_plan::encode(&output)?;
    Ok(output)
}

pub(super) fn change_in(doc: &mut acadrust::CadDocument, mut payload: &[u8]) -> Result<()> {
    let handle = Handle::new(u64::from_le_bytes(take(&mut payload)?));
    let [op] = take(&mut payload)?;
    let framed = crate::box_packet::pairs(doc)?.contains_key(&handle);
    if !framed {
        let Some(EntityType::MText(text)) = doc.get_entity(handle) else {return Err(INVALID.into())};
        if !doc.model_space_entities().any(|item|item.common().handle==handle)
            || crate::box_packet::standalone(doc,text)?.is_none() {
            return Err(INVALID.into());
        }
    }
    let frame_handle = Handle::new(handle.value() + 1);
    let legacy = doc.version <= acadrust::types::DxfVersion::AC1018;
    match op {
        1 => {
            let original = match doc.get_entity(handle) {
                Some(EntityType::MText(t)) if !framed => {
                    let h = t.rectangle_height.or_else(|| legacy_height(doc, t)).ok_or(INVALID)?;
                    Some((t.as_ref(), h))
                }
                _ => None,
            };
            let (text, corners) = parse_note(&mut payload, original)?;
            if !payload.is_empty() {
                return Err(INVALID.into());
            }
            let Some(EntityType::MText(old)) = doc.get_entity_mut(handle) else {
                return Err(INVALID.into());
            };
            old.value = text.value;
            old.common.color = text.common.color.clone();
            old.insertion_point = text.insertion_point;
            old.height = text.height;
            old.rectangle_width = text.rectangle_width;
            old.rectangle_height = text.rectangle_height;
            old.extents_width = text.extents_width;
            old.extents_height = text.extents_height;
            if !framed {
                old.value.insert_str(0, STANDALONE);
                if legacy {
                    // A stale decoded ACAD record would override the resized binary tag.
                    // standalone() has verified that this is the only EED block.
                    let xd = &mut old.common.extended_data;
                    let [(app, bytes)] = xd.raw_dwg_eed.as_mut_slice() else { return Err(INVALID.into()) };
                    bytes.truncate(HEIGHT_TAG.len());
                    bytes.extend_from_slice(&old.rectangle_height.ok_or(INVALID)?.to_le_bytes());
                    let block = (*app, std::mem::take(bytes));
                    *xd = Default::default();
                    xd.raw_dwg_eed.push(block);
                }
                return Ok(());
            }
            let Some(EntityType::LwPolyline(old)) = doc.get_entity_mut(frame_handle) else {
                return Err(INVALID.into());
            };
            old.common.color = text.common.color;
            for (corner, replacement) in old.vertices.iter_mut().zip(corners) {
                corner.location = replacement;
            }
        }
        2 if payload.is_empty() => {
            let count = doc.entity_count();
            let n = if framed {2} else {1};
            if doc.remove_entities([handle, frame_handle].into_iter().take(n)).len() != n
                || doc.entity_count() + n != count
            {
                return Err(INVALID.into());
            }
        }
        _ => return Err(INVALID.into()),
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(notes: &[&str]) -> Vec<u8> {
        let mut data = (notes.len() as u16).to_le_bytes().to_vec();
        for note in notes {
            for n in [90f64, 40., 10., 10.] {
                data.extend_from_slice(&n.to_le_bytes());
            }
            data.push(30);
            data.extend_from_slice(&(note.len() as u16).to_le_bytes());
            data.extend_from_slice(note.as_bytes());
        }
        data
    }

    #[test]
    fn unicode_wrapping_matches_the_native_box_note() {
        let first = "A".repeat(22) + "İ🙂";
        let (value, columns, rows) = encode_note(&format!("{first}B\n{first}\n\\P{{}}")).unwrap();
        let escaped = "A".repeat(22) + r"İ\U+D83D\U+DE42";
        assert_eq!((columns, rows), (24, 4));
        assert_eq!(
            value,
            [PREFIX, &escaped, r"\P{}B\P", &escaped, r"\P\\P\{\}}"].concat()
        );
        let (value, columns, rows) = encode_note(&"{".repeat(2048)).unwrap();
        assert_eq!((columns, rows), (24, 86));
        assert_eq!(value.len(), PREFIX.len() + 4096 + 85 * 4 + 1);
        assert!(encode_note(&"x".repeat(2049)).is_err());
        assert!(encode_note("\n\n").is_err());
        assert!(encode_note("a\0b").is_err());
    }

    #[test]
    fn reopened_batch_preserves_centered_text_frame_and_order() {
        let bytes = append(&crate::blank().unwrap(), &packet(&["Ölçü\nŞĞ🙂", "İkinci"])).unwrap();
        let doc = read(&bytes).unwrap();
        let mut entities = doc.model_space_entities();
        for raw in ["Ölçü\nŞĞ🙂", "İkinci"] {
            let Some(EntityType::MText(t)) = entities.next() else {
                panic!("missing MTEXT")
            };
            let Some(EntityType::LwPolyline(p)) = entities.next() else {
                panic!("missing frame")
            };
            assert_eq!(t.value, encode_note(raw).unwrap().0);
            assert_eq!(t.attachment_point, AttachmentPoint::MiddleCenter);
            assert_eq!(t.insertion_point, Vector3::new(50., 25., 0.));
            assert_eq!(t.dwg_x_direction, Some(Vector3::UNIT_X));
            assert_eq!(t.rectangle_width, 64.);
            assert_eq!(t.rectangle_height, Some(24.));
            assert!(p.is_closed);
            let corners: Vec<_> = p
                .vertices
                .iter()
                .map(|v| (v.location.x, v.location.y))
                .collect();
            assert_eq!(corners, [(90., 40.), (10., 40.), (10., 10.), (90., 10.)]);
            for common in [&t.common, &p.common] {
                assert_eq!(common.layer, LAYER);
                assert_eq!(common.color, Color::Index(30));
                assert_eq!(common.line_weight, LineWeight::W0_25);
            }
        }
        assert!(entities.next().is_none());
    }

    #[test]
    fn invalid_second_record_and_trailing_data_reject_the_batch() {
        let source = crate::sample().unwrap();
        let mut bad = packet(&["Bir", "İki"]);
        *bad.last_mut().unwrap() = 0xff;
        assert!(append(&source, &bad).is_err());
        let mut extra = packet(&["Bir"]);
        extra.push(0);
        assert!(append(&source, &extra).is_err());
        let mut bad_color = packet(&["Bir"]);
        bad_color[34] = 99;
        assert!(append(&source, &bad_color).is_err());
        let mut bad_coordinate = packet(&["Bir"]);
        bad_coordinate[2..10].copy_from_slice(&f64::NAN.to_le_bytes());
        assert!(append(&source, &bad_coordinate).is_err());
    }

    #[test]
    fn standalone_edit_keeps_the_following_pair() -> Result<()> {
        let mut plain=packet(&["Test"]);
        plain[1]=128;
        let bytes=append(&crate::blank()?,&plain)?;
        let bytes=append(&bytes,&packet(&["Kutu"]))?;
        let doc=read(&bytes)?;
        let handle=doc.model_space_entities().next().unwrap().common().handle;
        let pair=crate::box_packet::pairs(&doc)?;
        let mut edit=request(handle,1);
        edit.extend_from_slice(&packet(&["Kat 2"])[2..]);
        let edited=change(&bytes,&edit)?;
        let doc=read(&edited)?;
        let mut out=Vec::new();
        crate::note_catalog::append(&doc,&mut out)?;
        let rows: serde_json::Value = serde_json::from_slice(&out).map_err(|e| e.to_string())?;
        assert_eq!(rows[0]["standalone"],true);
        assert_eq!(rows[0]["note"],encode_note("Kat 2")?.0);
        assert_eq!(rows[0]["rect"],serde_json::json!([10.,10.,80.,30.]));
        let deleted=change(&edited,&request(handle,2))?;
        let doc=read(&deleted)?;
        assert_eq!(crate::box_packet::pairs(&doc)?,pair);
        assert_eq!(doc.entity_count(),2);
        Ok(())
    }

    fn request(handle: Handle, op: u8) -> Vec<u8> {
        let mut bytes = handle.value().to_le_bytes().to_vec();
        bytes.push(op);
        bytes
    }

    #[test]
    fn edit_preserves_pair_handles_and_delete_keeps_neighbors_for_later_drafts() {
        let source = append(&crate::blank().unwrap(), &packet(&["İlk", "Orta", "Son"])).unwrap();
        let before = read(&source).unwrap();
        let handles: Vec<_> = before
            .model_space_entities()
            .map(|e| e.common().handle)
            .collect();
        let target = handles[2];
        let mut neighbors = crate::box_packet::pairs(&before).unwrap();
        neighbors.remove(&target).unwrap();
        let mut update = request(target, 1);
        let mut note = packet(&["Yeni\nÖlçü"]);
        note[2..10].copy_from_slice(&130f64.to_le_bytes());
        note[10..18].copy_from_slice(&100f64.to_le_bytes());
        note[34] = 110;
        update.extend_from_slice(&note[2..]);
        let edited = change(&source, &update).unwrap();
        let doc = read(&edited).unwrap();
        assert!(doc
            .model_space_entities()
            .map(|e| e.common().handle)
            .eq(handles.iter().copied()));
        let Some(EntityType::MText(t)) = doc.get_entity(target) else {
            panic!("missing edited MTEXT")
        };
        assert_eq!(t.value, encode_note("Yeni\nÖlçü").unwrap().0);
        assert_eq!(t.common.color, Color::Index(110));
        assert_eq!(t.insertion_point, Vector3::new(70., 55., 0.));
        assert_eq!(t.rectangle_width, 96.);
        assert_eq!(t.rectangle_height, Some(72.));
        assert_eq!(t.height, 20.);
        assert_eq!(t.extents_width, 96.);
        assert_eq!(t.extents_height, 72.);
        let Some(EntityType::LwPolyline(f)) = doc.get_entity(handles[3]) else {
            panic!("missing edited frame")
        };
        assert_eq!(f.common.color, Color::Index(110));
        assert_eq!(f.vertices[0].location, Vector2::new(130., 100.));
        let mut after = crate::box_packet::pairs(&doc).unwrap();
        after.remove(&target).unwrap();
        assert_eq!(after, neighbors);

        let deleted = change(&edited, &request(target, 2)).unwrap();
        let doc = read(&deleted).unwrap();
        assert_eq!(doc.entity_count(), 4);
        assert!(doc.get_entity(target).is_none() && doc.get_entity(handles[3]).is_none());
        assert_eq!(crate::box_packet::pairs(&doc).unwrap(), neighbors);
        assert!(change(&deleted, &request(target, 2)).is_err());
        let line = crate::draft_line(&deleted, [1., 2., 3., 4.], 7).unwrap();
        let doc = read(&line).unwrap();
        assert_eq!(crate::box_packet::pairs(&doc).unwrap(), neighbors);
        assert!(matches!(
            doc.model_space_entities().last(),
            Some(EntityType::Line(_))
        ));
    }

    #[test]
    fn changes_reject_non_box_handles_and_malformed_records() {
        let source = append(&crate::sample().unwrap(), &packet(&["A", "B"])).unwrap();
        let doc = read(&source).unwrap();
        let line = doc.model_space_entities().next().unwrap().common().handle;
        let note = *crate::box_packet::pairs(&doc)
            .unwrap()
            .keys()
            .next()
            .unwrap();
        let record = packet(&["Düzenle"]);
        for wrong in [
            Handle::NULL,
            line,
            Handle::new(note.value() + 1),
            Handle::new(u64::MAX),
        ] {
            assert!(change(&source, &request(wrong, 2)).is_err());
            let mut edit = request(wrong, 1);
            edit.extend_from_slice(&record[2..]);
            assert!(change(&source, &edit).is_err());
        }
        for op in [0, 1, 3] {
            assert!(change(&source, &request(note, op)).is_err());
        }
        for op in [1, 2] {
            let mut malformed = request(note, op);
            if op == 1 {
                malformed.extend_from_slice(&record[2..]);
            }
            malformed.push(0);
            assert!(change(&source, &malformed).is_err());
        }
    }
}
