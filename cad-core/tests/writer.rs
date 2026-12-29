use cad_core::{append_line, inspect, sample};
use serde_json::{json, Value};

#[test]
fn edit_preserves_existing_entities() {
    let bytes = sample().unwrap();
    assert!(bytes.starts_with(b"AC1032"));
    let before: Value = serde_json::from_str(&inspect(&bytes).unwrap()).unwrap();
    assert_eq!(before["lines"].as_array().unwrap().len(), 8);
    assert_eq!(before["circles"][0], json!([570., 245., 0., 68., "AKS"]));
    assert_eq!(before["texts"].as_array().unwrap().len(), 3);
    let edit = append_line(&bytes, [1., 2., 0., 30., 40., 0.]).unwrap();
    let mut after: Value = serde_json::from_str(&inspect(&edit).unwrap()).unwrap();
    assert_eq!(
        after["lines"].as_array_mut().unwrap().pop().unwrap(),
        json!([1., 2., 0., 30., 40., 0., "0"])
    );
    after["handles"].as_array_mut().unwrap().pop();
    assert_eq!(before, after);
}

#[test]
fn new_drawing_accepts_consecutive_edits() {
    let initial = cad_core::blank().unwrap();
    let first = append_line(&initial, [0., 0., 0., 25., 12., 0.]).unwrap();
    let second = append_line(&first, [25., 12., 0., 25., 24., 0.]).unwrap();
    let result: Value = serde_json::from_str(&inspect(&second).unwrap()).unwrap();
    assert_eq!(
        result["lines"],
        json!([
            [0., 0., 0., 25., 12., 0., "0"],
            [25., 12., 0., 25., 24., 0., "0"]
        ])
    );
    assert!(append_line(&first[..first.len() / 2], [0., 0., 0., 25., 12., 0.]).is_err());
}

#[test]
fn bad_input_is_rejected() {
    assert!(inspect(b"AC1032").is_err());
    assert!(append_line(&[], [0.; 6]).is_err());
    assert!(append_line(&[], [f64::NAN; 6]).is_err());
}
