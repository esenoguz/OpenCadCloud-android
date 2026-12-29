//! Saved graphics on unsupported carriers exercise the normal fallback.
use acadrust::{
    classes::DxfClass,
    entities::{ExtendedEntity, ExtendedEntityData, Line, ProxyEntityData, Ray},
    objects::ProxyPayload,
    types::Vector3,
    DwgReader, DwgWriter, EntityType,
};
use std::{fs::File, io::{Cursor, Write}};

fn preview(kind: u32, points: &[[f64; 3]], extra: Option<u32>) -> Vec<u8> {
    let size = 16 + points.len() as u32 * 24 + if extra.is_some() { 4 } else { 0 };
    let mut data = Vec::new();
    for word in [size, 1, size - 8, kind] {
        data.extend_from_slice(&word.to_le_bytes());
    }
    for value in points.iter().flatten() {
        data.extend_from_slice(&value.to_le_bytes());
    }
    if let Some(word) = extra {
        data.extend_from_slice(&word.to_le_bytes());
    }
    data
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let path = std::env::args_os().nth(1).ok_or("Expected output.dwg")?;
    let mut doc = DwgReader::from_stream(Cursor::new(cad_core::blank()?))
        .read_with_stats()?.document;
    doc.add_entity(EntityType::Line(Line::from_coords(0., 0., 0., 40., 0., 0.)))?;
    let circle = [[14., 10., 0.], [10., 14., 0.], [6., 10., 0.]];
    let major = [[35., 10., 0.], [25., 10., 0.], [30., 15., 0.]];
    let collinear = [[0., 1., 0.], [1., 1., 0.], [2., 1., 0.]];
    let mut previews = vec![
        preview(3, &circle, None),
        preview(5, &major, Some(0)),
        preview(3, &collinear, None),
        preview(14, &[], Some(2)), // A color change alone draws nothing.
    ];
    let mode = std::env::args().nth(2);
    if mode.is_some() {
        previews.truncate(2);
    }
    if mode.as_deref() == Some("proxy") {
        doc.classes.add_or_update(DxfClass::new_entity("OCC_PREVIEW", "OccPreview"));
    }
    for graphics in previews {
        if mode.as_deref() == Some("proxy") {
            let class_id = doc.classes.get_by_name("OCC_PREVIEW").unwrap().class_number.into();
            let proxy = ProxyEntityData {
                proxy_id: 498,
                class_id,
                dxf_subclass: String::new(),
                version: 0,
                dwg_version: 0,
                maintenance_version: 0,
                from_dxf: false,
                graphics: ProxyPayload::from_bytes(&graphics),
                payload: ProxyPayload::default(),
                text_payload: ProxyPayload::default(),
                object_ids: Vec::new(),
                dxf_data: Vec::new(),
            };
            doc.add_entity(EntityType::Extended(Box::new(ExtendedEntity {
                common: Default::default(),
                data: ExtendedEntityData::Proxy(proxy),
            })))?;
            continue;
        }
        let mut ray = Ray::along_x(Vector3::ZERO);
        ray.common.graphic_data = Some(graphics);
        doc.add_entity(EntityType::Ray(ray))?;
    }
    let bytes = DwgWriter::write_to_vec(&doc)?;
    let reopened = DwgReader::from_stream(Cursor::new(&bytes)).read_with_stats()?;
    let count = reopened.document.model_space_entities().filter(|e| e.common().graphic_data.is_some()).count();
    assert_eq!(count, if mode.is_some() { 2 } else { 4 });
    File::create_new(path)?.write_all(&bytes)?;
    Ok(())
}
