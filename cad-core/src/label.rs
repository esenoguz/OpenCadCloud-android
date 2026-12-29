//! Model-space and placed labels using the existing viewer's font and MTEXT layout engine.
use acadrust::{
    entities::{
        DrawingDirection, LineSpacingStyle, MTextColumnData, TextHorizontalAlignment,
        TextVerticalAlignment,
    },
    types::{Color, Vector3},
    CadDocument, EntityType,
};

const SKIP: &str = "Use compatibility reader";
const LIMIT: f64 = 1e8;

// Only identifiers in the viewer's bundled cad-strokes-aliases.json. Never
// reduce a path to its basename or attempt to open a drawing-supplied file.
fn known_font(font: &str, style: &str) -> bool {
    if font.is_empty() {
        return style.eq_ignore_ascii_case("Standard");
    }
    if font.len() > 32 || !font.is_ascii() {
        return false;
    }
    let lower = font.to_ascii_lowercase();
    matches!(
        lower.strip_suffix(".shx").unwrap_or(&lower),
        "romans"
            | "tromans"
            | "romans2"
            | "romans8"
            | "romanssta"
            | "romanstw"
            | "tssdeng"
            | "gbenor"
            | "standard"
            | "romand"
            | "romant"
            | "archstyl"
            | "chisel"
            | "txt"
            | "txttw"
            | "wturkce"
            | "poseidon"
            | "simplex"
            | "tsimplex"
            | "vsimplex"
            | "isocp2"
    )
}

// ATTRIB and ATTDEF carry TEXT layout fields but use a non-optional
// alignment point. Keep their original identities in the scene packet.
pub(super) fn attribute(item: &EntityType) -> crate::Result<Option<EntityType>> {
    use acadrust::entities::{MTextFlag, Text};
    macro_rules! label {
        ($a:ident, $value:expr, $visible:expr) => {{
            let value = $value;
            if $a.mtext_flag != MTextFlag::SingleLine || $a.is_multiline
                || $a.embedded_mtext.is_some() || $a.flags.annotative
                || $a.tag.is_empty() || $a.tag.len() > 255
                || $a.tag.contains(char::REPLACEMENT_CHARACTER)
                || value.contains(char::REPLACEMENT_CHARACTER)
            {
                return Err(SKIP.into());
            }
            if !$visible || $a.flags.invisible || value.is_empty() {
                return Ok(None);
            }
            let h = $a.horizontal_alignment.to_value();
            let v = $a.vertical_alignment.to_value();
            Ok(Some(EntityType::Text(Text {
                common: $a.common.clone(),
                value: value.clone(),
                insertion_point: $a.insertion_point,
                alignment_point: (h != 0 || v != 0).then_some($a.alignment_point),
                height: $a.height, rotation: $a.rotation, width_factor: $a.width_factor,
                oblique_angle: $a.oblique_angle, style: $a.text_style.clone(),
                horizontal_alignment: [TextHorizontalAlignment::Left, TextHorizontalAlignment::Center,
                    TextHorizontalAlignment::Right, TextHorizontalAlignment::Aligned,
                    TextHorizontalAlignment::Middle, TextHorizontalAlignment::Fit][h as usize],
                vertical_alignment: [TextVerticalAlignment::Baseline, TextVerticalAlignment::Bottom,
                    TextVerticalAlignment::Middle, TextVerticalAlignment::Top][v as usize],
                normal: $a.normal, thickness: $a.thickness,
                generation_flags: $a.text_generation_flags,
            })))
        }};
    }
    match item {
        EntityType::AttributeDefinition(a) => label!(a, &a.default_value, a.flags.constant),
        EntityType::AttributeEntity(a) => label!(a, &a.value, true),
        _ => Err(SKIP.into()),
    }
}

fn plain(value: &str) -> bool {
    value.len() <= 1024
        && !value.trim().is_empty()
        && !value.contains("%%")
        && !value.contains("%<")
        && !value.contains(">%")
        && value.chars().all(|c| {
            !matches!(c, '\\' | '{' | '}' | '^')
                && (c.is_ascii_graphic()
                    || matches!(c, 'À'..='Ö' | 'Ø'..='ö' | 'ø'..='ÿ')
                    || " ĞİŞğış°±⌀²³".contains(c))
        })
}

// Validate the same three legacy symbol codes as DwgText.plain. Substitute
// glyphs only for validation, before processing MTEXT scopes. Keep the source
// byte string for the viewer and for subsequent DWG edits.
fn supported_label(value: &str, multiline: bool) -> bool {
    if value.len() > 1024 {
        return false;
    }
    let validate = |s: &str| if multiline { supported_mtext(s) } else { plain(s) };
    let Some((prefix, tail)) = value.split_once("%%") else {
        return validate(value);
    };
    let mut display = String::from(prefix);
    for part in tail.split("%%") {
        let mut chars = part.chars();
        display.push(match chars.next() {
            Some('c' | 'C') => 'Ø',
            Some('d' | 'D') => '°',
            Some('p' | 'P') => '±',
            _ => return false,
        });
        display.push_str(chars.as_str());
    }
    validate(&display)
}

// Validate presentation codes without rewriting the string. MtextRuns applies
// them in the same order as the compatibility reader, including nested colors.
fn supported_mtext(value: &str) -> bool {
    if value.len() > 1024 {
        return false;
    }
    let mut visible = String::new();
    let mut chars = value.chars();
    let mut depth = 0;
    while let Some(c) = chars.next() {
        match c {
            '{' if depth < 8 => depth += 1,
            '}' if depth > 0 => depth -= 1,
            '{' | '}' => return false,
            '\\' => match chars.next() {
                Some('P' | 'X' | '~') => visible.push(' '),
                Some(mode @ ('C' | 'c')) => {
                    let mut color = 0u32;
                    let mut digits = 0;
                    loop {
                        match chars.next() {
                            Some(n @ '0'..='9') if digits < 8 => {
                                color = 10 * color + (n as u32 - '0' as u32);
                                digits += 1;
                            }
                            Some(';') if digits > 0 => break,
                            _ => return false,
                        }
                    }
                    if (mode == 'C' && !(1..=255).contains(&color)) || color > 0xffffff {
                        return false;
                    }
                }
                _ => return false,
            },
            _ => visible.push(c),
        }
    }
    depth == 0 && plain(&visible)
}

pub(super) struct TextPlacement {
    pub anchor: Vector3,
    angle: f64,
    tag: u8,
    span: Option<f64>,
}

// Resolve the two original OCS points before any block transformation.
// Fit and Aligned start at insertion. Other justified modes use point two.
pub(super) fn text_placement(t: &acadrust::entities::Text) -> crate::Result<TextPlacement> {
    let a = t.insertion_point;
    let mut layout = TextPlacement { anchor: a, angle: t.rotation, tag: 0, span: None };
    if !(t.rotation.abs() <= LIMIT) {
        return Err(SKIP.into());
    }
    let horizontal = match t.horizontal_alignment {
        TextHorizontalAlignment::Left => 0,
        TextHorizontalAlignment::Center => 1,
        TextHorizontalAlignment::Right => 2,
        TextHorizontalAlignment::Aligned => 3,
        TextHorizontalAlignment::Middle => 4,
        TextHorizontalAlignment::Fit => 5,
    };
    let vertical = match t.vertical_alignment {
        TextVerticalAlignment::Baseline => 0,
        TextVerticalAlignment::Bottom => 1,
        TextVerticalAlignment::Middle => 2,
        TextVerticalAlignment::Top => 3,
    };
    if horizontal == 0 && vertical == 0 {
        return t.alignment_point.is_none().then_some(layout).ok_or_else(|| SKIP.into());
    }
    let p = t.alignment_point.ok_or(SKIP)?;
    if p.z != a.z || ![a.x, a.y, a.z, p.x, p.y].iter().all(|n| n.abs() <= LIMIT) {
        return Err(SKIP.into());
    }
    if horizontal < 3 {
        layout.tag = 0x40 | horizontal | (vertical << 2);
        layout.anchor = p;
    } else {
        if vertical != 0 {
            return Err(SKIP.into());
        }
        layout.tag = 0x50 | horizontal;
        if horizontal == 4 {
            layout.anchor = p;
        } else {
            let (dx, dy) = (p.x - a.x, p.y - a.y);
            let span = dx.hypot(dy);
            if !(span > 1e-12 && span <= LIMIT) {
                return Err(SKIP.into());
            }
            layout.angle = dy.atan2(dx);
            layout.span = Some(span);
        }
    }
    Ok(layout)
}

/// Keep text metrics local. The native layout engine applies alignment before
/// the block transform, which can include reflection and nonuniform scale.
pub(super) fn placed(
    item: &EntityType,
    frame: crate::placement::Placement,
) -> crate::Result<(Vector3, [f64; 4])> {
    let (p, height, width, angle, span) = match item {
        EntityType::Text(t) => {
            let layout = text_placement(t)?;
            (layout.anchor, t.height, t.width_factor, layout.angle, layout.span)
        }
        EntityType::MText(t) => (t.insertion_point, t.height, 1., t.rotation, None),
        _ => return Err(SKIP.into()),
    };
    let [x, y] = frame.basis();
    let (sin, cos) = angle.sin_cos();
    let direction = x * cos + y * sin;
    if let Some(length) = span {
        if !(direction.length() * length <= LIMIT) {
            return Err(SKIP.into());
        }
    }
    let u = direction * (height * width);
    let mut v = (y * cos - x * sin) * height;
    if let EntityType::Text(t) = item {
        // Shear the local vertical axis before the block transform.
        // Axis reflections leave the lengths and absolute determinant unchanged.
        v = v + u * t.oblique_angle.tan();
    }
    let longest = u.length().max(v.length());
    if !(longest <= LIMIT && u.cross(&v).abs() > 1e-8 * longest
        && [p.x, p.y, p.z].iter().all(|n| n.abs() <= LIMIT))
    {
        return Err(SKIP.into());
    }
    Ok((frame.point(p), [x.x, x.y, y.x, y.y]))
}

pub(super) fn encode(doc: &CadDocument, item: &EntityType) -> crate::Result<Vec<u8>> {
    let (value, name, height, width, rotation, attachment, fit_span) = match item {
        EntityType::Text(t)
            if t.normal == Vector3::UNIT_Z
                && t.generation_flags & !6 == 0
                && t.oblique_angle.abs() < 1.5
                && t.thickness == 0.0 =>
        {
            let layout = text_placement(t)?;
            (&t.value, &t.style, t.height, t.width_factor, layout.angle, layout.tag, layout.span)
        }
        EntityType::MText(t)
            if t.normal == Vector3::UNIT_Z
                && t.drawing_direction == DrawingDirection::LeftToRight
                && (0.0..=LIMIT).contains(&t.rectangle_width)
                && t.rectangle_height.unwrap_or_default() == 0.0
                && t.line_spacing_factor == 1.0
                && t.line_spacing_style == LineSpacingStyle::AtLeast
                && t.column_data == MTextColumnData::new()
                && !t.is_annotative
                && t.background_fill_flags == 0
                && !t.frame_fill_properties
                && t.background_scale == 1.5
                && t.background_color == Color::ByLayer
                && t.background_transparency == 0 =>
        {
            // The builder also retains the original DWG axis. A planar angle
            // alone cannot represent a tilted, scaled or degenerate vector.
            if let Some(axis) = t.dwg_x_direction {
                let (sin, cos) = t.rotation.sin_cos();
                if !(axis.z == 0.0 && (axis.x - cos).abs() < 1e-9 && (axis.y - sin).abs() < 1e-9) {
                    return Err(SKIP.into());
                }
            }
            (
                &t.value,
                &t.style,
                t.height,
                1.0,
                t.rotation,
                t.attachment_point as u8,
                None,
            )
        }
        _ => return Err(SKIP.into()),
    };
    if !(height > 0.0
        && height <= LIMIT
        && (0.01..=100.0).contains(&width)
        && rotation.abs() <= LIMIT
        && supported_label(value, matches!(item, EntityType::MText(_)))
        && (1..=64).contains(&name.len())
        && name.trim() == name
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b" _-".contains(&b)))
    {
        return Err(SKIP.into());
    }
    let style = doc.text_styles.get(name).ok_or(SKIP)?;
    if !style.name.eq_ignore_ascii_case(name)
        || style.flags.backward
        || style.flags.upside_down
        || style.is_vertical
        || style.is_shape_file
        || style.annotative
        || style.xref_dependent
        // Some writers retain the local STYLE control owner in this slot.
        || (!style.xref_block_record_handle.is_null()
            && style.xref_block_record_handle != doc.header.style_control_handle)
        || style.height != 0.0
        || style.width_factor != 1.0
        || style.oblique_angle != 0.0
        || !style.big_font_file.is_empty()
        || !style.true_type_font.is_empty()
        || !known_font(&style.font_file, &style.name)
    {
        return Err(SKIP.into());
    }
    let mut out = Vec::with_capacity(31 + value.len() + style.font_file.len() + style.name.len());
    for number in [height, width, rotation] {
        out.extend_from_slice(&number.to_le_bytes());
    }
    // NativeText wraps in local text-height units, before INSERT scaling.
    let wrap = match item {
        EntityType::MText(t) if t.rectangle_width > 0. => {
            let span = t.rectangle_width / height;
            if !(span > 0. && span <= LIMIT) {
                return Err(SKIP.into());
            }
            Some(span)
        }
        _ => None,
    };
    // Bit 5 marks optional single-line TEXT transforms. Keep the standard
    // layout byte-for-byte identical when the entity has no local transform.
    let transform = match item {
        EntityType::Text(t) if t.generation_flags != 0 || t.oblique_angle != 0.0 => {
            Some((t.generation_flags as u8, t.oblique_angle))
        }
        _ => None,
    };
    let flags = if wrap.is_some() { 0x80 } else if transform.is_some() { 0x20 } else { 0 };
    out.push(attachment | flags);
    for field in [value, &style.font_file, &style.name] {
        out.extend_from_slice(&(field.len() as u16).to_le_bytes());
        out.extend_from_slice(field.as_bytes());
    }
    if let Some(span) = wrap.or(fit_span) {
        out.extend_from_slice(&span.to_le_bytes());
    }
    if let Some((generation, oblique)) = transform {
        out.push(generation);
        out.extend_from_slice(&oblique.to_le_bytes());
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::{
        entities::{AttachmentPoint, MText, Text},
        tables::TextStyle,
        types::DxfVersion,
    };

    #[test]
    fn text_keeps_radians_and_utf8_byte_lengths_with_unregistered_standard() {
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        doc.text_styles
            .get_mut("Standard")
            .unwrap()
            .font_file
            .clear();
        let mut text = Text::with_value("ÖLÇÜ İÇİN ŞĞÜ 42", Vector3::ZERO);
        text.height = 4.0;
        text.width_factor = 0.75;
        text.rotation = 10f64.to_radians();
        let mut expected = Vec::new();
        for n in [text.height, text.width_factor, text.rotation] {
            expected.extend_from_slice(&n.to_le_bytes());
        }
        expected.push(0);
        expected.extend_from_slice(&(text.value.len() as u16).to_le_bytes());
        expected.extend_from_slice(text.value.as_bytes());
        expected.extend_from_slice(b"\x00\x00\x08\x00Standard");
        assert_eq!(encode(&doc, &EntityType::Text(text)).unwrap(), expected);
    }

    #[test]
    fn mtext_keeps_attachment_font_style_and_wrap_but_rejects_invalid_width_or_tilt() {
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut style = TextStyle::new("Simplex");
        style.font_file = "simplex.shx".into();
        doc.text_styles.add(style).unwrap();
        let mut text = MText::with_value("Bölüm 1", Vector3::ZERO);
        text.style = "Simplex".into();
        text.attachment_point = AttachmentPoint::BottomRight;
        text.rectangle_width = 0.0;
        text.rotation = std::f64::consts::FRAC_PI_2;
        text.dwg_x_direction = Some(Vector3::new(0.0, 1.0, 0.0));
        let encode_text = |t: &MText| encode(&doc, &EntityType::MText(Box::new(t.clone())));
        let bytes = encode_text(&text).unwrap();
        assert_eq!(bytes[24], 9);
        assert!(bytes.ends_with(b"\x0b\x00simplex.shx\x07\x00Simplex"));
        text.height = 2.5;
        text.rectangle_width = 10.0;
        let wrapped = encode_text(&text).unwrap();
        assert_eq!(wrapped[24], 0x89);
        assert!(wrapped.ends_with(&4f64.to_le_bytes()));
        for invalid in [-1., f64::NAN, f64::INFINITY] {
            text.rectangle_width = invalid;
            assert!(encode_text(&text).is_err());
        }
        text.rectangle_width = 0.0;
        text.dwg_x_direction = Some(Vector3::UNIT_Z);
        assert!(encode_text(&text).is_err());
    }

    #[test]
    fn scoped_colors_and_paragraphs_keep_only_known_commands() {
        assert!(supported_label("%%C20%%p0.2 90%%d", false));
        assert!(supported_label(r"{\C1;%%c20}\~mm\X45%%D", true));
        for invalid in [r"\X\~", r"%%{c}", "%%", "%%uA", "%%%d", "%<A>%", "%%d%%x"] {
            assert!(!supported_label(invalid, true), "{invalid}");
        }
        assert!(supported_mtext(r"İlk\P{\C1;Bölüm {\c255;1}}"));
        for value in [
            r"\C0;A",
            r"\C256;A",
            r"\c16777216;B",
            r"{\C1;A",
            r"A}",
            r"\C1B",
            r"\Fabc;A",
            r"\P",
            r"{{{{{{{{{A}}}}}}}}}",
        ] {
            assert!(!supported_mtext(value), "{value}");
        }
    }

    #[test]
    fn justified_text_requires_a_planar_anchor_and_plain_content() {
        let doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut text = Text::with_value("KAPI", Vector3::ZERO);
        text.height = 1.;
        text.horizontal_alignment = TextHorizontalAlignment::Right;
        text.vertical_alignment = TextVerticalAlignment::Top;
        assert!(text_placement(&text).is_err());
        text.alignment_point = Some(Vector3::UNIT_Z);
        assert!(text_placement(&text).is_err());
        let anchor = Vector3::new(24., 15., 0.);
        text.alignment_point = Some(anchor);
        assert_eq!(text_placement(&text).unwrap().anchor, anchor);
        assert_eq!(encode(&doc, &EntityType::Text(text.clone())).unwrap()[24], 0x4e);
        text.value = r"A\PB".into();
        assert!(encode(&doc, &EntityType::Text(text.clone())).is_err());
        text.horizontal_alignment = TextHorizontalAlignment::Fit;
        assert!(text_placement(&text).is_err());
    }

    #[test]
    fn fitted_text_uses_the_local_baseline() {
        let doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut text = Text::with_value("KAPI", Vector3::new(1., 2., 0.));
        text.height = 1.;
        text.rotation = 0.7;
        text.alignment_point = Some(Vector3::new(4., 6., 0.));
        for (mode, tag) in [(TextHorizontalAlignment::Fit, 0x55), (TextHorizontalAlignment::Aligned, 0x53)] {
            text.horizontal_alignment = mode;
            let payload = encode(&doc, &EntityType::Text(text.clone())).unwrap();
            assert_eq!(payload[24], tag);
            assert_eq!(&payload[16..24], &4f64.atan2(3.).to_le_bytes());
            assert_eq!(&payload[payload.len()-8..], &5f64.to_le_bytes());
            assert_eq!(text_placement(&text).unwrap().anchor, text.insertion_point);
        }
        text.alignment_point = Some(text.insertion_point);
        assert!(text_placement(&text).is_err());
    }

    #[test]
    fn mirrored_text_keeps_only_supported_transforms() {
        let doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut text = Text::with_value("KAPI", Vector3::ZERO);
        text.height = 1.;
        for flags in [0, 2, 4, 6] {
            text.generation_flags = flags;
            text.oblique_angle = -0.25;
            let bytes = encode(&doc, &EntityType::Text(text.clone())).unwrap();
            assert_eq!(bytes[24], 0x20);
            assert_eq!(bytes[bytes.len() - 9], flags as u8);
            assert_eq!(&bytes[bytes.len() - 8..], &(-0.25f64).to_le_bytes());
        }
        for angle in [1.5, -1.5, f64::NAN, f64::INFINITY] {
            text.oblique_angle = angle;
            assert!(encode(&doc, &EntityType::Text(text.clone())).is_err());
        }
    }

    #[test]
    fn rejects_markup_unknown_generation_and_untrusted_fonts() {
        for value in [r"{\C1;Bölüm 1}", r"A\PB", "A\nB", "%%d", "%<x>%", "\0"] {
            assert!(!plain(value));
        }
        assert!(!plain(&"Ü".repeat(513)));
        for font in ["", "../txt.shx", r"C:\txt.shx", "txt.shx.shx", "other.shx"] {
            assert!(!known_font(font, "Custom"));
        }
        let mut doc = CadDocument::with_version(DxfVersion::AC1032);
        let mut text = Text::with_value("İş", Vector3::ZERO);
        text.generation_flags = 8;
        assert!(encode(&doc, &EntityType::Text(text.clone())).is_err());
        text.generation_flags = 0;
        let item = EntityType::Text(text);
        doc.text_styles.get_mut("Standard").unwrap().is_shape_file = true;
        assert!(encode(&doc, &item).is_err());
    }
}
