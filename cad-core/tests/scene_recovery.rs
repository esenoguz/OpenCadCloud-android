// A malformed segment must not contaminate either of its valid neighbours.
use acadrust::{entities::LwPolyline, types::{DxfVersion, Vector2}, CadDocument, DwgWriter, EntityType};
use cad_core::{large_drawing::Drawing, large_packet};
use std::io::Cursor;

#[test]
fn invalid_bulge_is_local_to_its_segment_or_record() -> Result<(), Box<dyn std::error::Error>> {
    let mut doc = CadDocument::with_version(DxfVersion::AC1018);
    let path = |x: f64, closed_at_start: bool, bulge: f64| {
        let mut p = LwPolyline::from_points(vec![
            Vector2::new(x, 0.), Vector2::new(x + 5., 0.), Vector2::new(x + 5., 5.),
            Vector2::new(x, if closed_at_start { 0. } else { 5. }),
        ]);
        p.is_closed = true;
        p.vertices[0].bulge = 0.5;
        p.vertices[3].bulge = bulge;
        EntityType::LwPolyline(p)
    };
    let nan = f64::from_bits(u64::MAX);
    doc.add_entity(path(0., true, nan))?;
    let broken = doc.add_entity(path(10., false, nan))?.value();
    doc.add_entity(path(20., false, -0.25))?;
    let bytes = DwgWriter::write_to_vec(&doc)?;
    let packet = Drawing::scene_packet(Cursor::new(&bytes))?;
    let mut marker = 77i16.to_le_bytes().to_vec();
    marker.extend_from_slice(&broken.to_le_bytes());
    let at = packet.windows(marker.len()).position(|v| v == marker).expect("missing invalid LWPOLYLINE");
    assert_eq!(packet[at - 14], 46);
    assert_eq!(packet[at + marker.len()], 1);
    assert_eq!(packet[at + marker.len() + 1], 37);
    assert_eq!(&packet[at - 22..at - 14], &0f64.to_le_bytes());
    assert!(packet.ends_with(b"FIX1\x01\x00\x00\x00"));
    assert_eq!(&packet[packet.len() - 16..packet.len() - 8], &(-0.25f64).to_le_bytes());
    // The write verifier must still reject the unrepresentable segment.
    assert!(large_packet::encode(&Drawing::open(Cursor::new(&bytes))?).is_err());
    Ok(())
}
