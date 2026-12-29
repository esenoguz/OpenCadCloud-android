//! Create successive local test candidates without modifying the original DWG.
use std::{fs, io::Write};

fn write_new(path: &str, bytes: &[u8]) -> std::io::Result<()> {
    fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(path)?
        .write_all(bytes)
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = std::env::args().collect();
    if !matches!(args.len(), 3 | 4 | 6) {
        return Err("Expected source and outputs for first [second [edit delete]]".into());
    }
    if fs::metadata(&args[1])?.len() > 512 * 1024 {
        return Err("Fixture too large".into());
    }
    let bytes = fs::read(&args[1])?;
    let d = 630.0 / 1549.0_f64.sqrt();
    let candidate = cad_core::foreign::line(&bytes, [60. - d, 50. + d, 60. + d, 50. - d], 7)?;
    write_new(&args[2], &candidate)?;
    if let Some(path) = args.get(3) {
        let second = cad_core::foreign::line(&candidate, [60. - d, 50. - d, 60. + d, 50. + d], 7)?;
        write_new(path, &second)?;
        if args.len() == 6 {
            let replacement = ([0., 0., 60. + d, 50. + d], 1);
            let edited = cad_core::foreign::change(&second, 0x4F, Some(replacement))?;
            write_new(&args[4], &edited)?;
            let deleted = cad_core::foreign::change(&edited, 0x4F, None)?;
            write_new(&args[5], &deleted)?;
        }
    }
    Ok(())
}
