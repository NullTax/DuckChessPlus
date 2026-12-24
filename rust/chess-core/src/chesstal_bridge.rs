use image::{DynamicImage, RgbaImage};
use jni::objects::{JClass, JIntArray};
use jni::sys::{jboolean, jint, jstring};
use jni::JNIEnv;
use std::sync::{Mutex, OnceLock};

static RECOGNIZER: OnceLock<Result<Mutex<chesstal::PieceRecognizer>, String>> = OnceLock::new();

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeChessTalScan(
    mut env: JNIEnv<'_>,
    _class: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
    rotate_for_white_bottom: jboolean,
) -> jstring {
    if width < 160 || height < 160 || width > 2048 || height > 2048 {
        return std::ptr::null_mut();
    }
    let count = (width as usize).checked_mul(height as usize);
    let Some(count) = count else { return std::ptr::null_mut(); };
    if env.get_array_length(&pixels).unwrap_or(-1) as usize != count {
        return std::ptr::null_mut();
    }

    let recognizer = RECOGNIZER.get_or_init(|| {
        chesstal::PieceRecognizer::with_threads(1)
            .map(Mutex::new)
            .map_err(|error| error.to_string())
    });
    let Ok(recognizer) = recognizer else { return std::ptr::null_mut(); };

    let mut argb = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut argb).is_err() {
        return std::ptr::null_mut();
    }
    let mut rgba = Vec::with_capacity(count * 4);
    for (index, _) in argb.iter().enumerate() {
        let source = if rotate_for_white_bottom != 0 {
            let x = index % width as usize;
            let y = index / width as usize;
            (height as usize - 1 - y) * width as usize + (width as usize - 1 - x)
        } else {
            index
        };
        let value = argb[source] as u32;
        rgba.push(((value >> 16) & 0xff) as u8);
        rgba.push(((value >> 8) & 0xff) as u8);
        rgba.push((value & 0xff) as u8);
        rgba.push(((value >> 24) & 0xff) as u8);
    }
    let Some(image) = RgbaImage::from_raw(width as u32, height as u32, rgba) else {
        return std::ptr::null_mut();
    };

    let Ok(recognizer) = recognizer.lock() else { return std::ptr::null_mut(); };
    let Ok(scan) = chesstal::scan_image(&DynamicImage::ImageRgba8(image), &recognizer) else {
        return std::ptr::null_mut();
    };
    let output = format!("{}|{:.4}", scan.position(), scan.score);
    env.new_string(output).map_or(std::ptr::null_mut(), |value| value.into_raw())
}
