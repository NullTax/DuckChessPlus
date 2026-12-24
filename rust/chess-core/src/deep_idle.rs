use jni::objects::{JClass, JIntArray};
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

const MIN_WINDOW: usize = 10;
const COLOR_SEPARATION: i32 = 28;
const MAX_CLASS_ERROR_RATIO: f32 = 0.82;
const SAMPLE_OFFSETS: [usize; 2] = [25, 75];

fn sample_square_color(
    pixels: &[i32], stride: usize, left: usize, top: usize,
    size: usize, rank: usize, file: usize,
) -> (i32, i32, i32) {
    let mut red = 0;
    let mut green = 0;
    let mut blue = 0;
    for fy in SAMPLE_OFFSETS {
        let y = ((rank as f32 + fy as f32 / 100.0) * size as f32 / 8.0) as usize;
        let y = top + y.min(size.saturating_sub(1));
        for fx in SAMPLE_OFFSETS {
            let x = ((file as f32 + fx as f32 / 100.0) * size as f32 / 8.0) as usize;
            let x = left + x.min(size.saturating_sub(1));
            let color = pixels[y * stride + x] as u32;
            red += ((color >> 16) & 0xff) as i32;
            green += ((color >> 8) & 0xff) as i32;
            blue += (color & 0xff) as i32;
        }
    }
    (red / 4, green / 4, blue / 4)
}

fn score_window(pixels: &[i32], stride: usize, left: usize, top: usize, size: usize) -> bool {
    let mut even = [0i64; 3];
    let mut odd = [0i64; 3];
    for rank in 0..8 {
        for file in 0..8 {
            let rgb = sample_square_color(pixels, stride, left, top, size, rank, file);
            let target = if (rank + file) & 1 == 0 { &mut even } else { &mut odd };
            target[0] += i64::from(rgb.0);
            target[1] += i64::from(rgb.1);
            target[2] += i64::from(rgb.2);
        }
    }
    let even = [(even[0] / 32) as i32, (even[1] / 32) as i32, (even[2] / 32) as i32];
    let odd = [(odd[0] / 32) as i32, (odd[1] / 32) as i32, (odd[2] / 32) as i32];
    let separation = (even[0] - odd[0]).abs() + (even[1] - odd[1]).abs() + (even[2] - odd[2]).abs();
    if separation < COLOR_SEPARATION { return false; }

    let mut error = 0i64;
    for rank in 0..8 {
        for file in 0..8 {
            let rgb = sample_square_color(pixels, stride, left, top, size, rank, file);
            let expected = if (rank + file) & 1 == 0 { even } else { odd };
            error += i64::from((rgb.0 - expected[0]).abs() + (rgb.1 - expected[1]).abs() + (rgb.2 - expected[2]).abs());
        }
    }
    ((error / 64) as f32) < separation as f32 * MAX_CLASS_ERROR_RATIO
}

fn contains_pattern(pixels: &[i32], width: usize, height: usize) -> bool {
    if width < MIN_WINDOW || height < MIN_WINDOW || pixels.len() < width.saturating_mul(height) {
        return false;
    }
    let max_window = width.min(height);
    let mut window = MIN_WINDOW;
    while window <= max_window {
        let step = (window / 4).max(2);
        let mut top = 0;
        while top + window <= height {
            let mut left = 0;
            while left + window <= width {
                if score_window(pixels, width, left, top, window) { return true; }
                left += step;
            }
            top += step;
        }
        window += 4;
    }
    if (max_window - MIN_WINDOW) % 4 != 0 {
        let window = max_window;
        let step = (window / 4).max(2);
        let mut top = 0;
        while top + window <= height {
            let mut left = 0;
            while left + window <= width {
                if score_window(pixels, width, left, top, window) { return true; }
                left += step;
            }
            top += step;
        }
    }
    false
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeMightContainBoardPattern(
    mut env: JNIEnv<'_>, _class: JClass, pixels: JIntArray, width: jint, height: jint,
) -> jboolean {
    if width < MIN_WINDOW as jint || height < MIN_WINDOW as jint ||
        width > 512 || height > 512 {
        return JNI_FALSE;
    }
    let count = (width as usize).saturating_mul(height as usize);
    if env.get_array_length(&pixels).unwrap_or(-1) as usize != count {
        return JNI_FALSE;
    }
    let mut data = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut data).is_err() {
        return JNI_FALSE;
    }
    if contains_pattern(&data, width as usize, height as usize) { JNI_TRUE } else { JNI_FALSE }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_an_alternating_board() {
        let mut pixels = vec![0xffeeeeeeu32 as i32; 64 * 64];
        for y in 0..64 {
            for x in 0..64 {
                if ((x / 8) + (y / 8)) & 1 == 1 {
                    pixels[y * 64 + x] = 0xff333333u32 as i32;
                }
            }
        }
        assert!(contains_pattern(&pixels, 64, 64));
    }

    #[test]
    fn rejects_a_uniform_screen() {
        let pixels = vec![0xff777777u32 as i32; 64 * 64];
        assert!(!contains_pattern(&pixels, 64, 64));
    }
}
