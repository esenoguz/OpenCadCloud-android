//! Compact display styles for the read-only DWG profile.
use crate::Result;
use acadrust::{
    tables::Layer,
    types::{Color, LineWeight},
    EntityType,
};

const SKIP: &str = "Use compatibility reader";

fn encode(color: Color, weight: LineWeight, inherit: bool) -> Result<[u8; 6]> {
    // Keep ACI distinct from true color, including ACI 7 and RGB black.
    let (kind, value) = match color {
        Color::ByLayer if inherit => (0, 0),
        Color::Index(i @ 1..=255) => (1, u32::from(i)),
        Color::Rgb { r, g, b } => (2, u32::from_be_bytes([0, r, g, b])),
        Color::ByBlock if inherit => (3, 0),
        _ => return Err(SKIP.into()),
    };
    let code = weight.to_dwg_index();
    // ACadRust also maps nonstandard Value weights to code 31. Only an
    // actual Default may travel as 31, so require an exact inverse.
    if !(matches!(code, 0..=23 | 31) || inherit && matches!(code, 29 | 30))
        || LineWeight::from_dwg_index(code) != weight
    {
        return Err(SKIP.into());
    }
    let [a, b, c, d] = value.to_le_bytes();
    Ok([kind, a, b, c, d, code])
}

pub(crate) fn layer(layer: &Layer) -> Result<[u8; 6]> {
    if layer.color_name.is_some() || layer.book_name.is_some() {
        return Err(SKIP.into());
    }
    encode(layer.color, layer.line_weight, false)
}

pub(super) fn annotation_layer(name: &str) -> bool {
    matches!(
        name,
        crate::foreign::NAME
            | crate::box_note::LAYER
            | crate::cloud_note::LAYER
            | crate::dim_note::LAYER
            | crate::table_note::LAYER
    )
}

// Styled imports retain the source Standard font. A missing font uses
// Android's normal fallback, while txt resolves to bundled SHX strokes.
pub(super) fn annotation_font(
    doc: &acadrust::CadDocument,
    t: &acadrust::entities::MText,
) -> Result<u8> {
    let style = doc.text_styles.get(&t.style).ok_or(SKIP)?;
    if t.rectangle_height.unwrap_or_default() != 0.
        || t.frame_fill_properties
        || t.drawing_direction != acadrust::entities::DrawingDirection::LeftToRight
        || t.line_spacing_factor != 1.
        || t.line_spacing_style != acadrust::entities::LineSpacingStyle::AtLeast
        || t.column_data != acadrust::entities::MTextColumnData::new()
        || !style.name.eq_ignore_ascii_case("standard")
        || !style.true_type_font.is_empty()
        || (!style.xref_block_record_handle.is_null()
            && style.xref_block_record_handle != doc.header.style_control_handle)
    {
        return Err(SKIP.into());
    }
    match style.font_file.to_ascii_lowercase().as_str() {
        "" => Ok(0),
        "txt" | "txt.shx" => Ok(1),
        _ => Err(SKIP.into()),
    }
}

pub(crate) fn layer_name(out: &mut Vec<u8>, layer: &Layer, drawing: bool) -> Result<()> {
    const RESERVED: &str = "OpenCadCloud";
    let name = layer.name.as_str();
    let len = name.encode_utf16().take(129).count();
    if !(1..=128).contains(&len)
        || name.chars().any(char::is_control)
        || !(drawing && annotation_layer(name))
            && name
                .get(..RESERVED.len())
                .is_some_and(|prefix| prefix.eq_ignore_ascii_case(RESERVED))
    {
        return Err(SKIP.into());
    }
    out.extend_from_slice(&(len as u16).to_le_bytes());
    for unit in name.encode_utf16() {
        out.extend_from_slice(&unit.to_le_bytes());
    }
    // The packet's off and frozen bits are reversed relative to DWG LAYER.
    let flags = layer.flags;
    out.push(u8::from(flags.off) | (u8::from(flags.frozen) << 1) | (u8::from(flags.locked) << 2));
    Ok(())
}

pub(crate) fn entity(item: &EntityType) -> Result<[u8; 6]> {
    let c = item.common();
    if c.color_name.is_some()
        || c.color_book_handle.is_some()
        || c.full_visual_style_handle.is_some()
        || c.face_visual_style_handle.is_some()
        || c.edge_visual_style_handle.is_some()
    {
        return Err(SKIP.into());
    }
    encode(c.color, c.line_weight, true)
}

/// The effective layer and the parent INSERT's already resolved style are
/// explicit. A nested INSERT passes this result to its own children.
pub(crate) fn resolved(style: [u8; 6], layer: [u8; 6], parent: [u8; 6]) -> [u8; 6] {
    let mut result = match style[0] {
        0 => layer,
        3 => parent,
        _ => style,
    };
    result[5] = match style[5] {
        29 => layer[5],
        30 => parent[5],
        code => code,
    };
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use acadrust::{entities::Line, types::Handle};

    fn line(color: Color, weight: LineWeight) -> EntityType {
        let mut l = Line::from_coords(1., 2., 0., 3., 4., 0.);
        l.common.color = color;
        l.common.line_weight = weight;
        EntityType::Line(l)
    }

    #[test]
    fn layer_name_preserves_utf16_units_and_independent_flags() -> Result<()> {
        let mut l = Layer::new("İğ🙂");
        for flags in 0..8 {
            l.flags.off = flags & 1 != 0;
            l.flags.frozen = flags & 2 != 0;
            l.flags.locked = flags & 4 != 0;
            l.flags.frozen_in_new_viewport = true;
            let mut out = vec![42];
            layer_name(&mut out, &l, false)?;
            assert_eq!(
                out,
                [42, 4, 0, 0x30, 1, 0x1f, 1, 0x3d, 0xd8, 0x42, 0xde, flags]
            );
        }
        Ok(())
    }

    #[test]
    fn reserved_imports_only_accept_exact_qualified_annotation_layers() -> Result<()> {
        let mut out = Vec::new();
        for name in [
            crate::foreign::NAME,
            crate::box_note::LAYER,
            crate::cloud_note::LAYER,
            crate::dim_note::LAYER,
            crate::table_note::LAYER,
        ] {
            assert!(layer_name(&mut out, &Layer::new(name), false).is_err());
            assert!(layer_name(&mut out, &Layer::new(name.to_lowercase()), true).is_err());
            layer_name(&mut out, &Layer::new(name), true)?;
        }
        assert!(layer_name(&mut out, &Layer::new("OpenCadCloud-Markup2"), true).is_err());
        Ok(())
    }

    #[test]
    fn rejects_reserved_and_invalid_names_before_appending() -> Result<()> {
        let mut out = vec![42];
        for name in [
            "",
            "A\0B",
            "C\nD",
            "Ç\u{85}",
            "OpenCadCloud",
            "oPeNCaDclOud-Yazı",
        ] {
            assert!(layer_name(&mut out, &Layer::new(name), false).is_err());
        }
        let limit = "🙂".repeat(64);
        assert!(layer_name(&mut out, &Layer::new(format!("{limit}i")), false).is_err());
        assert_eq!(out, [42]);
        layer_name(&mut out, &Layer::new(limit), false)?;
        assert_eq!(&out[..3], &[42, 128, 0]);
        assert_eq!(out.len(), 1 + 2 + 256 + 1);
        Ok(())
    }

    #[test]
    fn dwg_reopens_layer_flags_and_resolves_current_name_by_handle() -> Result<()> {
        let mut doc = crate::read(&crate::blank()?)?;
        let mut hidden = Layer::new("Ölçü");
        hidden.flags.off = true;
        hidden.flags.frozen = true;
        hidden.flags.locked = true;
        doc.layers.add(hidden).map_err(|e| e.to_string())?;
        doc.layers
            .add(Layer::new("Çizim"))
            .map_err(|e| e.to_string())?;
        doc.assign_table_entry_handles();
        let id = doc.layers.get("Çizim").unwrap().handle;
        doc.header.current_layer_handle = id;
        doc.header.current_layer_name = "Çizim".into();
        let bytes = acadrust::DwgWriter::write_to_vec(&doc).map_err(|e| e.to_string())?;
        let read = crate::read(&bytes)?;
        assert_eq!(read.header.current_layer_name, "Çizim");
        assert_eq!(read.header.current_layer_handle, id);
        assert_eq!(read.layers.get("Çizim").unwrap().handle, id);
        let mut out = Vec::new();
        layer_name(&mut out, read.layers.get("Ölçü").unwrap(), false)?;
        assert_eq!(out.last(), Some(&7));
        Ok(())
    }

    #[test]
    fn preserves_color_method_and_little_endian_channels() -> Result<()> {
        let mut l = Layer::layer_0();
        assert_eq!(layer(&l)?, [1, 7, 0, 0, 0, 31]);
        l.color = Color::from_rgb(0x12, 0x34, 0xab);
        l.line_weight = LineWeight::W1_00;
        assert_eq!(layer(&l)?, [2, 0xab, 0x34, 0x12, 0, 17]);
        let inherited = line(Color::ByLayer, LineWeight::ByLayer);
        assert_eq!(entity(&inherited)?, [0, 0, 0, 0, 0, 29]);
        let black = line(Color::from_rgb(0, 0, 0), LineWeight::W0_00);
        assert_eq!(entity(&black)?, [2, 0, 0, 0, 0, 0]);
        for i in 1..=255 {
            let indexed = line(Color::Index(i), LineWeight::Default);
            assert_eq!(entity(&indexed)?, [1, i, 0, 0, 0, 31]);
        }
        Ok(())
    }

    #[test]
    fn preserves_every_standard_weight_and_rejects_lossy_values() -> Result<()> {
        let mut l = Layer::layer_0();
        for code in 0..=23 {
            let weight = LineWeight::from_dwg_index(code);
            l.line_weight = weight;
            assert_eq!(layer(&l)?[5], code);
            assert_eq!(entity(&line(Color::ByLayer, weight))?[5], code);
        }
        for weight in [
            LineWeight::Value(-3),
            LineWeight::Value(24),
            LineWeight::Value(212),
        ] {
            l.line_weight = weight;
            assert!(layer(&l).is_err());
            assert!(entity(&line(Color::WHITE, weight)).is_err());
        }
        for weight in [LineWeight::ByLayer, LineWeight::ByBlock] {
            l.line_weight = weight;
            assert!(layer(&l).is_err());
        }
        Ok(())
    }

    #[test]
    fn nested_blocks_inherit_true_color_and_weight_independently() -> Result<()> {
        let base = layer(&Layer::layer_0())?;
        let mut child_layer = Layer::with_color("Plan", Color::Index(42));
        child_layer.line_weight = LineWeight::W0_25;
        let child = layer(&child_layer)?;
        let outer = entity(&line(Color::from_rgb(0x12, 0x34, 0xab), LineWeight::W1_00))?;
        let inherited = entity(&line(Color::ByBlock, LineWeight::ByBlock))?;
        assert_eq!(inherited, [3, 0, 0, 0, 0, 30]);
        assert_eq!(resolved(inherited, child, outer), outer);
        let inner = resolved(
            entity(&line(Color::ByBlock, LineWeight::ByLayer))?,
            child,
            outer,
        );
        assert_eq!(inner, [2, 0xab, 0x34, 0x12, 0, 7]);
        assert_eq!(resolved(inherited, base, inner), inner);
        let leaf = entity(&line(Color::ByLayer, LineWeight::ByBlock))?;
        assert_eq!(resolved(leaf, base, inner), [1, 7, 0, 0, 0, 7]);
        let explicit = entity(&line(Color::Index(3), LineWeight::Default))?;
        assert_eq!(resolved(explicit, child, inner), explicit);
        Ok(())
    }

    #[test]
    fn rejects_ambiguous_colors_and_unrepresented_overrides() {
        let mut l = Layer::layer_0();
        for color in [Color::None, Color::Index(0)] {
            l.color = color;
            assert!(layer(&l).is_err());
            assert!(entity(&line(color, LineWeight::Default)).is_err());
        }
        for color in [Color::ByLayer, Color::ByBlock] {
            l.color = color;
            assert!(layer(&l).is_err());
        }
        l.color = Color::WHITE;
        l.book_name = Some("Book".into());
        assert!(layer(&l).is_err());
        let mut item = line(Color::WHITE, LineWeight::Default);
        item.common_mut().color_book_handle = Some(Handle::new(7));
        assert!(entity(&item).is_err());
        item.common_mut().color_book_handle = None;
        item.common_mut().edge_visual_style_handle = Some(Handle::new(9));
        assert!(entity(&item).is_err());
    }
}
