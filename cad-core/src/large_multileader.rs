//! One shared annotation and a sequence of independently styled branches.
use super::{color, entities, point, read_label_style, scalars, Drawing, LargeLabel, Vector3, LIMIT};

// AutoCAD stores the "None" arrowhead as an empty local block. Bound xrefs
// retain the original symbol after a $number$ namespace prefix.
fn no_arrow(drawing: &Drawing, id: u64, owner: u64) -> Option<bool> {
    let block = drawing.blocks.get(&id)?;
    if id == owner || id == drawing.model || block.external { return None; }
    if !block.members.is_empty() { return Some(false); }
    let reader = &drawing.objects;
    let (code, mut record) = reader.read_record_at(super::offset(drawing, id).ok()?).ok()?;
    if code != super::OBJ_BLOCK_HEADER ||
        reader.read_common_non_entity_data(&mut record, code).common.handle != id {
        return None;
    }
    let header = super::tables::read_block_header(&mut record, reader.version());
    record.check_error().ok()?;
    header.name.rsplit('$').next()?.eq_ignore_ascii_case("_None").then_some(true)
}

pub(super) fn write(out: &mut Vec<u8>, drawing: &Drawing, handle: u64, owner: u64,
                    data: entities::MultiLeaderData, styles: &mut super::attributes::Styles,
                    attribute_budget: &mut u32) -> Option<Vec<u64>> {
    let ctx = data.context;
    let start = out.len();
    let mut refs = Vec::new();
    let mut reference = |id: u64| -> Option<()> {
        let block = drawing.blocks.get(&id)?;
        if id == owner || id == drawing.model || block.external || block.members.is_empty() { return None; }
        refs.push(id);
        Some(())
    };
    let text = ctx.has_text_contents && !ctx.text_string.is_empty();
    if out.len() + 256 > LIMIT || ctx.leader_roots.len() > 100_000 { return None; }
    out.extend_from_slice(&0u32.to_le_bytes());
    let labels = ctx.has_block_contents && !data.block_attributes.is_empty();
    out.push(u8::from(text) | (u8::from(ctx.has_block_contents) << 1) | (u8::from(labels) << 2));
    if text {
        let axis = ctx.text_direction;
        if ctx.text_normal != Vector3::UNIT_Z || axis.z != 0. || ctx.text_width < 0.
            || ctx.column_sizes.len() > 1 { return None; }
        let at = (ctx.text_attachment_point as u8).checked_sub(1)?;
        let scale = if ctx.scale_factor > 0. { ctx.scale_factor } else { 1. };
        let style_id = ctx.text_style_handle.map_or(data.text_style_handle, |h| h.value());
        let style_id = if style_id == 0 { drawing.current_text_style } else { style_id };
        let style = match styles.entry(style_id) {
            std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
            std::collections::hash_map::Entry::Vacant(entry) =>
                entry.insert(read_label_style(drawing, style_id).ok()?),
        };
        let label = LargeLabel {
            anchor: ctx.text_location, normal: ctx.text_normal, height: ctx.text_height, width: 1.,
            angle: axis.y.atan2(axis.x), wrap: ctx.text_width * scale / ctx.text_height,
            span: 0., oblique: 0., generation: 0, horizontal: at % 3, vertical: 3 - at / 3,
            style: style_id, value: ctx.text_string,
        };
        out.extend_from_slice(&color(ctx.text_color).to_le_bytes());
        out.push(u8::from(data.text_frame));
        out.push(if ctx.background_mask_fill_on { 1 } else if ctx.background_fill_enabled { 2 } else { 0 });
        out.extend_from_slice(&color(ctx.background_fill_color).to_le_bytes());
        scalars(out, &[((ctx.background_scale_factor - 1.) / 2.).max(0.)]).ok()?;
        if label.write(out, handle, style.as_ref()).ok()? != 14 { return None; }
    }
    if ctx.has_block_contents {
        if out.len() + 100 > LIMIT { return None; }
        let id = ctx.block_content_handle?.value();
        reference(id)?;
        out.extend_from_slice(&id.to_le_bytes());
        out.extend_from_slice(&color(ctx.block_content_color).to_le_bytes());
        point(out, ctx.block_content_location).ok()?;
        super::normal(out, ctx.block_content_normal).ok()?;
        point(out, ctx.block_content_scale).ok()?;
        scalars(out, &[ctx.block_rotation]).ok()?;
        if labels {
            super::attributes::leader_labels(drawing, id, data.block_attributes, out, styles, attribute_budget)?;
        }
    }
    let count_pos = out.len();
    let mut count = 0u32;
    out.extend_from_slice(&count.to_le_bytes());
    let mut work = 0usize;
    for root in ctx.leader_roots {
        for line in root.lines {
            let flags = line.override_flags.bits();
            let kind = if flags & 1 != 0 { line.path_type as i16 } else { data.path_type };
            if kind == 0 { continue; }
            let mut pts = line.points;
            if !(1..=2).contains(&kind) || pts.is_empty() || pts.len() > 100_000 { return None; }
            if root.content_valid {
                let end = root.connection_point;
                if root.text_attachment_direction as i16 == 0 {
                    if data.enable_dogleg && kind == 1 { pts.push(end); }
                    let d = root.direction;
                    let len = d.x.hypot(d.y).hypot(d.z);
                    let unit = if len < 1e-15 { Vector3::UNIT_X } else { d * (1. / len) };
                    pts.push(end + unit * root.landing_distance);
                } else { pts.push(end); }
            }
            if pts.len() < 2 { continue; }
            let ink = if flags & 2 != 0 { line.line_color } else { data.line_color };
            let size = if flags & 16 != 0 { line.arrowhead_size } else { ctx.arrowhead_size };
            let first = pts[1] - pts[0];
            let size = if size > 0. && first.x.hypot(first.y) > 2. * size { size } else { 0. };
            let arrow = if size == 0. { 0 } else if flags & 32 != 0 {
                line.arrowhead_handle.map_or(0, |h| h.value())
            } else { data.arrowhead_handle };
            // A zero handle alone requests a filled default arrow. Suppress
            // its size as well, retaining the branch and its annotation.
            let (arrow, size) = if arrow != 0 && no_arrow(drawing, arrow, owner)? {
                (0, 0.)
            } else {
                if arrow != 0 { reference(arrow)?; }
                (arrow, size)
            };
            let gaps = root.break_points.iter().chain(line.break_infos.iter().flat_map(|b| &b.break_points));
            let gap_count = gaps.clone().count();
            work = work.checked_add(pts.len().checked_mul(1 + gap_count)?)?;
            if count >= 100_000 || gap_count > 100_000 || work > 2_000_000 ||
                out.len() + 29 + pts.len() * 24 + gap_count * 32 > LIMIT { return None; }
            out.extend_from_slice(&arrow.to_le_bytes());
            out.extend_from_slice(&(gap_count as u32).to_le_bytes());
            for gap in gaps {
                scalars(out, &[gap.start_point.x, gap.start_point.y, gap.end_point.x, gap.end_point.y]).ok()?;
            }
            out.push((kind - 1) as u8);
            out.extend_from_slice(&color(ink).to_le_bytes());
            scalars(out, &[size]).ok()?;
            out.extend_from_slice(&(pts.len() as u32).to_le_bytes());
            for p in pts { point(out, p).ok()?; }
            count += 1;
        }
    }
    if out.len() > LIMIT || (count == 0 && !text && !ctx.has_block_contents) { return None; }
    out[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
    let size = (out.len() - start - 4) as u32;
    out[start..start + 4].copy_from_slice(&size.to_le_bytes());
    Some(refs)
}
