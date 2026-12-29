use jni::{
    objects::{JIntArray, JByteArray, JDoubleArray, JObject},
    sys::{jboolean, jobject},
    JNIEnv,
};
use std::panic::{catch_unwind, AssertUnwindSafe};

fn run(mut env: JNIEnv, work: impl FnOnce(&mut JNIEnv) -> super::Result<jobject>) -> jobject {
    let result = catch_unwind(AssertUnwindSafe(|| work(&mut env)))
        .unwrap_or_else(|_| Err("DWG işlemi durduruldu.".into()));
    match result {
        Ok(out) => out,
        Err(error) => {
            if env.exception_check().unwrap_or(true) {
                return std::ptr::null_mut();
            }
            let class = if error == super::PLAN_CAPACITY {
                "java/lang/UnsupportedOperationException"
            } else {
                "java/lang/IllegalArgumentException"
            };
            let _ = env.throw_new(class, error);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_importPlan(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    edit_budget: JIntArray,
) -> jobject {
    run(env, |env| {
        let length = env.get_array_length(&data).map_err(|e| e.to_string())? as usize;
        if !(6..=super::external::VIEW_LIMIT).contains(&length) {
            return Ok(std::ptr::null_mut());
        }
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let Ok((packet, budget)) = super::external::display_packet(&input) else {
            return Ok(std::ptr::null_mut());
        };
        if let Some(values) = budget {
            env.set_int_array_region(&edit_budget, 0, &values).map_err(|e| e.to_string())?;
        }
        env.byte_array_from_slice(&packet)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_simplePlan(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
) -> jobject {
    run(env, |env| {
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        env.byte_array_from_slice(&super::simple_plan::encode(&input)?)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[cfg(feature = "lab-fixtures")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_bench_CadFixtures_blank(
    env: JNIEnv,
    _this: JObject,
) -> jobject {
    run(env, |env| {
        env.byte_array_from_slice(&super::blank()?)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

fn write_batch(
    env: JNIEnv,
    data: JByteArray,
    payload: JByteArray,
    apply: fn(&[u8], &[u8]) -> super::Result<Vec<u8>>,
) -> jobject {
    run(env, |env| {
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let commands = env
            .convert_byte_array(&payload)
            .map_err(|e| e.to_string())?;
        let bytes = apply(&input, &commands)?;
        env.byte_array_from_slice(&bytes)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_boxBatch(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::box_note::append)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_table(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::table_note::apply)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_dimension(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::dim_note::apply)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_cloudBatch(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::cloud_note::apply)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_boxChange(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::box_note::change)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_planPath(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::foreign::authored_path)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_penBatch(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    write_batch(env, data, payload, super::pen::batch)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_catalog(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    operation: i32,
) -> jobject {
    run(env, |env| {
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let bytes = super::catalog::list(&input, operation)?;
        env.byte_array_from_slice(&bytes)
            .map(|v| v.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalLineCatalog(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
) -> jobject {
    external_catalog(env, data, super::external::IMPORT_LIMIT, crate::catalog::display_lines)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalPenCatalog(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
) -> jobject {
    external_catalog(env, data, super::external::IMPORT_LIMIT, crate::catalog::external_pens)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalBoxCatalog(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
) -> jobject {
    external_catalog(env, data, super::external::IMPORT_LIMIT, crate::catalog::external_boxes)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalTableCatalog(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
) -> jobject {
    external_catalog(env, data, super::external::IMPORT_LIMIT, crate::catalog::external_tables)
}

fn external_catalog(
    env: JNIEnv,
    data: JByteArray,
    limit: usize,
    list: fn(&[u8]) -> super::Result<Vec<u8>>,
) -> jobject {
    run(env, |env| {
        let size = env.get_array_length(&data).map_err(|e| e.to_string())?;
        if !(6..=limit as i32).contains(&size) {
            return Ok(std::ptr::null_mut());
        }
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        // Each catalog checks its own version gate before decoding. Only
        // external_lines accepts AC1024 and AC1027, even after a drawing layer exists.
        let Ok(bytes) = list(&input) else {
            return Ok(std::ptr::null_mut());
        };
        env.byte_array_from_slice(&bytes)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalPens(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    external_markup(env, data, payload, crate::foreign::Markup::Pen)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalBoxes(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
    change: jboolean,
) -> jobject {
    use crate::foreign::Markup;
    let kind = if change != 0 { Markup::BoxChange } else { Markup::BoxAdd };
    external_markup(env, data, payload, kind)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalClouds(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    external_markup(env, data, payload, crate::foreign::Markup::Cloud)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalPaths(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
    visible_layer: i64,
) -> jobject {
    checked_external_markup(env, data, payload, |input, commands| {
        crate::foreign::try_visible_paths(input, commands, u64::try_from(visible_layer)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalDimensions(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    external_markup(env, data, payload, crate::foreign::Markup::Dimension)
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalTables(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    payload: JByteArray,
) -> jobject {
    external_markup(env, data, payload, crate::foreign::Markup::Table)
}

fn external_markup(
    env: JNIEnv,
    data: JByteArray,
    payload: JByteArray,
    kind: crate::foreign::Markup,
) -> jobject {
    checked_external_markup(env, data, payload, |input, commands| {
        kind.attempt(input, commands)
    })
}

// A null JNI return requests compatibility. A failed edit must throw instead.
fn checked_external_markup<E: ToString>(
    env: JNIEnv,
    data: JByteArray,
    payload: JByteArray,
    apply: impl FnOnce(&[u8], &[u8]) -> Result<Option<Vec<u8>>, E>,
) -> jobject {
    run(env, |env| {
        let size = env.get_array_length(&data).map_err(|e| e.to_string())?;
        let length = env.get_array_length(&payload).map_err(|e| e.to_string())?;
        if !(6..=super::external::IMPORT_LIMIT as i32).contains(&size) || !(1..=384 * 1024).contains(&length) {
            return Err("Invalid external command length".into());
        }
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        // drawing_document checks the version and model before any external edit.
        let commands = env
            .convert_byte_array(&payload)
            .map_err(|e| e.to_string())?;
        let Some(bytes) = apply(&input, &commands).map_err(|e| e.to_string())? else {
            return Ok(std::ptr::null_mut());
        };
        env.byte_array_from_slice(&bytes)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_changePlanLine(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    operation: i32,
    handle: i64,
    coords: JDoubleArray,
    color: i32,
) -> jobject {
    run(env, |env| {
        let count = env.get_array_length(&coords).map_err(|e| e.to_string())?;
        if count != 4 || !matches!(operation, 4 | 5) || handle <= 0 {
            return Err("Çizgi noktaları geçersiz.".into());
        }
        let mut xy = [0.; 4];
        env.get_double_array_region(&coords, 0, &mut xy)
            .map_err(|e| e.to_string())?;
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let bytes = super::line_change::apply(&input, handle, &xy, color, operation == 5)?;
        env.byte_array_from_slice(&bytes)
            .map(|v| v.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_externalLine(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    coords: JDoubleArray,
    color: i32,
) -> jobject {
    run(env, |env| {
        let size = env.get_array_length(&data).map_err(|e| e.to_string())?;
        let count = env.get_array_length(&coords).map_err(|e| e.to_string())?;
        if !(6..=super::external::IMPORT_LIMIT as i32).contains(&size) || count != 4 {
            return Ok(std::ptr::null_mut());
        }
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let mut xy = [0.; 4];
        env.get_double_array_region(&coords, 0, &mut xy)
            .map_err(|e| e.to_string())?;
        let Some(bytes) = super::foreign::try_line(&input, xy, color)
            .map_err(|e| e.to_string())? else {
            return Ok(std::ptr::null_mut());
        };
        env.byte_array_from_slice(&bytes)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_changeExternalLine(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    operation: i32,
    handle: i64,
    coords: JDoubleArray,
    color: i32,
    visible_layer: i64,
) -> jobject {
    run(env, |env| {
        let size = env.get_array_length(&data).map_err(|e| e.to_string())?;
        if !(6..=super::external::IMPORT_LIMIT as i32).contains(&size)
            || handle <= 0
            || !(crate::line_change::palette(color) || color == 256)
        {
            return Err("Invalid external LINE target".into());
        }
        // A deletion must carry the selected LINE's original endpoints.
        let count = env.get_array_length(&coords).map_err(|e| e.to_string())?;
        if count != 4 || !matches!(operation, 4 | 5) {
            return Err("Invalid external LINE command".into());
        }
        let mut xy = [0.; 4];
        env.get_double_array_region(&coords, 0, &mut xy).map_err(|e| e.to_string())?;
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let Some(bytes) = crate::foreign::try_visible_line_change(
            &input, handle as u64, xy, color, operation == 5,
            u64::try_from(visible_layer).map_err(|e| e.to_string())?,
        )
            .map_err(|e| e.to_string())? else {
            return Ok(std::ptr::null_mut());
        };
        env.byte_array_from_slice(&bytes)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_draftLine(
    env: JNIEnv,
    _this: JObject,
    data: JByteArray,
    coords: JDoubleArray,
    color: i32,
) -> jobject {
    run(env, |env| {
        let input = env.convert_byte_array(&data).map_err(|e| e.to_string())?;
        let mut xy = [0.; 4];
        env.get_double_array_region(&coords, 0, &mut xy)
            .map_err(|e| e.to_string())?;
        let bytes = super::draft_line(&input, xy, color)?;
        env.byte_array_from_slice(&bytes)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[cfg(feature = "lab-fixtures")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_bench_CadFixtures_sample(
    env: JNIEnv,
    _this: JObject,
) -> jobject {
    run(env, |env| {
        env.byte_array_from_slice(&super::sample()?)
            .map(|out| out.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_blockPenCatalog(
    env: JNIEnv,
    _this: JObject,
    fd: jni::sys::jint,
) -> jobject {
    block_catalog(env, fd, super::large_pen::catalog)
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_blockNoteCatalog(
    env: JNIEnv, _this: JObject, fd: jni::sys::jint,
) -> jobject {
    block_catalog(env, fd, super::large_note::catalog)
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_blockDraftCatalog(
    env: JNIEnv, _this: JObject, fd: jni::sys::jint,
) -> jobject {
    block_catalog(env, fd, super::large_draft::display_catalog)
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_blockTableCatalog(
    env: JNIEnv, _this: JObject, fd: jni::sys::jint,
) -> jobject {
    block_catalog(env, fd, super::large_table::catalog)
}

#[cfg(target_os = "android")]
fn block_catalog(env: JNIEnv, fd: i32,
    catalog: fn(&super::large_drawing::Drawing) -> super::Result<Vec<u8>>,
) -> jobject {
    use std::os::fd::BorrowedFd;
    run(env, |env| {
        if fd < 0 { return Err("Geçersiz dosya".into()); }
        // Kotlin owns the descriptor for the entire call. Only close the duplicate.
        let owned = unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned()
            .map_err(|e| e.to_string())?;
        let drawing = super::large_drawing::Drawing::open(std::fs::File::from(owned))
            .map_err(|e| e.to_string())?;
        let bytes = catalog(&drawing)?;
        env.byte_array_from_slice(&bytes).map(|out| out.into_raw()).map_err(|e| e.to_string())
    })
}

// A synchronous, private callback borrows the packet for one native traversal.
// Neither Java nor the renderer may retain its direct buffer after invoke returns.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_renderLarge(
    env: JNIEnv,
    _this: JObject,
    fd: jni::sys::jint,
    headroom: jni::sys::jlong,
    render: JObject,
) -> jobject {
    use std::os::fd::BorrowedFd;
    run(env, |env| {
        if fd < 0 { return Err("Geçersiz dosya".into()); }
        // Kotlin owns the descriptor for the entire call. Only close the duplicate.
        let owned = unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned()
            .map_err(|e| e.to_string())?;
        let mut data = super::large_drawing::Drawing::scene_with_budget(
            std::fs::File::from(owned), headroom.try_into().unwrap_or(0),
        )?;
        let view = unsafe { env.new_direct_byte_buffer(data.as_mut_ptr(), data.len()) }
            .map_err(|e| e.to_string())?;
        let result = env.call_method(&render, "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;",
            &[jni::objects::JValue::Object(view.as_ref())])
            .and_then(|v| v.l()).map_err(|e| e.to_string())?;
        Ok(result.into_raw())
    })
}

// Both descriptors belong to a private writer job. Positional IO also keeps
// offsets on the broker's shared open file descriptions unchanged.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_opencadcloud_acadrust_CadEngine_appendBlock(
    env: JNIEnv, _this: JObject, source: i32, target: i32, coords: JDoubleArray, color: i32,
    payload: JByteArray, kind: i32, handle: jni::sys::jlong, visible_layer: jni::sys::jlong,
) {
    use std::{fs::File, os::{fd::BorrowedFd, unix::fs::{FileExt, MetadataExt}}};
    run(env, |env| {
        let duplicate = |fd: i32| -> std::io::Result<File> {
            if fd < 0 { return Err(std::io::ErrorKind::InvalidInput.into()); }
            // Kotlin holds the live ParcelFileDescriptor throughout this call.
            unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned().map(File::from)
        };
        if coords.is_null() == payload.is_null() {
            return Err("Expected exactly one append command".into());
        }
        let mut xy = [0.;4];
        let command = if payload.is_null() {
            if env.get_array_length(&coords).map_err(|e|e.to_string())? != 4 {
                return Err("Invalid LINE".into());
            }
            env.get_double_array_region(&coords,0,&mut xy).map_err(|e|e.to_string())?;
            None
        } else {
            let n = env.get_array_length(&payload).map_err(|e|e.to_string())?;
            if !(1..=384*1024).contains(&n) { return Err("Invalid stroke length".into()); }
            Some(env.convert_byte_array(&payload).map_err(|e|e.to_string())?)
        };
        let save = || -> Result<(),Box<dyn std::error::Error>> {
            let src=duplicate(source)?;
            let dst=duplicate(target)?;
            let a=src.metadata()?;
            let b=dst.metadata()?;
            // Match DecoderMemory.blockFileRange on both sides of the write.
            let range = 64u64..;
            if !a.is_file() || !b.is_file() || b.len()!=0 || (a.dev(),a.ino())==(b.dev(),b.ino()) ||
                !range.contains(&a.len()) {
                return Err("Invalid staging descriptors".into());
            }
            let size = usize::try_from(a.len())?;
            let mut bytes = Vec::new();
            bytes.try_reserve_exact(size)?;
            bytes.resize(size, 0);
            src.read_exact_at(&mut bytes,0)?;
            // Only the private staging buffer is converted. Android publishes
            // this as an independent DWG, never to the legacy source URI.
            if matches!(bytes.get(..6), Some(b"AC1006" | b"AC1009" | b"AC1012" | b"AC1014")) {
                bytes = super::external::upgrade_for_copy(&bytes)?;
            }
            use super::foreign::large;
            if (matches!(kind,4 | 5) && handle <= 0) || (!matches!(kind,4 | 5) && handle != 0) {
                return Err("Invalid block handle".into());
            }
            if visible_layer < 0 || (visible_layer != 0 && !matches!(kind, 2 | 4 | 5)) {
                return Err("Invalid draft layer override".into());
            }
            let output = match (kind,command.as_deref()) {
                (0,None) => large::append_line(&bytes,xy,color)?,
                (1,Some(packet)) => large::append_pens(&bytes,packet)?,
                (2,Some(packet)) => large::append_visible_path(&bytes,packet,visible_layer as u64)?,
                (3,Some(packet)) => large::append_boxes(&bytes,packet)?,
                (6,Some(packet)) => large::change_note(&bytes,packet)?,
                (7,Some(packet)) => large::append_clouds(&bytes,packet)?,
                (8,Some(packet)) => large::append_dimension(&bytes,packet)?,
                (9,Some(packet)) => large::change_cloud(&bytes,packet)?,
                (10,Some(packet)) => large::change_dimension(&bytes,packet)?,
                (11, Some(packet)) => large::append_table(&bytes, packet)?,
                (12, Some(packet)) => large::change_table(&bytes, packet)?,
                (4 | 5,None) => large::change_visible_line(
                    &bytes, handle as u64, xy, color, kind == 5, visible_layer as u64,
                )?,
                _ => return Err("Invalid block command".into()),
            };
            if super::external::is_legacy(&bytes) &&
                (bytes.len() <= super::external::IMPORT_LIMIT || output.len() <= super::external::IMPORT_LIMIT) {
                return Err("Indexed legacy size mismatch".into());
            }
            drop(bytes);
            if !range.contains(&(output.len() as u64)) {return Err("Output requires a different reader".into());}
            dst.write_all_at(&output,0)?;
            dst.sync_all()?;
            if dst.metadata()?.len()!=output.len() as u64 {return Err("Output size".into());}
            let mut check=vec![0;65536];
            for (index,part) in output.chunks(65536).enumerate() {
                dst.read_exact_at(&mut check[..part.len()],(index*65536) as u64)?;
                if part!=&check[..part.len()] {return Err("Output readback".into());}
            }
            Ok(())
        };
        save().map_err(|e|e.to_string())?;
        Ok(std::ptr::null_mut())
    });
}
