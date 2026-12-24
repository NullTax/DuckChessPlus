//! Image primitives: grayscale, cropping and resizing.
//!
//! Reproduces, in pure Rust, the OpenCV operations that the Python ChessTal uses:
//! - `cvtColor(BGR2GRAY)` → [`to_gray`]
//! - `resize(INTER_AREA)` → [`resize_area`] (area average, for SHRINKING)
//! - `resize(INTER_LANCZOS4)` → [`resize_lanczos4`] (8-sample window, for ENLARGING)
//!
//! The formulas follow OpenCV (same coordinate mapping, same weights and final
//! rounding to the nearest integer), so that squares reach the CNN as they did in
//! training.

/// An image with `channels` 8-bit channels, stored row by row (row-major).
#[derive(Clone, Debug)]
pub struct Image {
    /// Width in pixels.
    pub width: usize,
    /// Height in pixels.
    pub height: usize,
    /// Channels per pixel (1 = gray, 3 = color).
    pub channels: usize,
    /// The pixels, `height * width * channels` bytes.
    pub data: Vec<u8>,
}

impl Image {
    /// Creates an image filled with zeros.
    pub fn new(width: usize, height: usize, channels: usize) -> Self {
        Self { width, height, channels, data: vec![0; width * height * channels] }
    }

    /// Converts an image from the `image` crate to 3-channel RGB (alpha is dropped,
    /// as `cv2.imread` does).
    pub fn from_dynamic(img: &image::DynamicImage) -> Self {
        let rgb = img.to_rgb8();
        let (w, h) = rgb.dimensions();
        Self { width: w as usize, height: h as usize, channels: 3, data: rgb.into_raw() }
    }

    /// The value of channel `c` at pixel (x, y).
    #[inline]
    pub fn at(&self, x: usize, y: usize, c: usize) -> u8 {
        self.data[(y * self.width + x) * self.channels + c]
    }

    /// Crops the rectangle [x1, x2) × [y1, y2). The far bounds are clamped to the image.
    pub fn crop(&self, x1: usize, y1: usize, x2: usize, y2: usize) -> Self {
        let x2 = x2.min(self.width);
        let y2 = y2.min(self.height);
        let (w, h) = (x2.saturating_sub(x1), y2.saturating_sub(y1));
        let mut out = Self::new(w, h, self.channels);
        let row = w * self.channels;
        for y in 0..h {
            let src = ((y1 + y) * self.width + x1) * self.channels;
            out.data[y * row..(y + 1) * row].copy_from_slice(&self.data[src..src + row]);
        }
        out
    }
}

/// Converts RGB to gray with the OpenCV weights (0.299 R + 0.587 G + 0.114 B).
pub fn to_gray(img: &Image) -> Image {
    if img.channels == 1 {
        return img.clone();
    }
    let mut out = Image::new(img.width, img.height, 1);
    for (dst, px) in out.data.iter_mut().zip(img.data.chunks_exact(img.channels)) {
        // Same fixed-point arithmetic as OpenCV (14 bits): R*4899 + G*9617 + B*1868.
        let v = u32::from(px[0]) * 4899 + u32::from(px[1]) * 9617 + u32::from(px[2]) * 1868;
        *dst = ((v + (1 << 13)) >> 14) as u8;
    }
    out
}

/// Rounds like Python 3 and `cvRound`: half to the nearest even number.
#[inline]
pub fn round_even(x: f64) -> f64 {
    x.round_ties_even()
}

/// Converts to u8 like OpenCV's `saturate_cast<uchar>`.
#[inline]
fn saturate_u8(x: f64) -> u8 {
    round_even(x).clamp(0.0, 255.0) as u8
}

/// Weights for one dimension: for each output pixel, the list of (source index, weight).
type Taps = Vec<Vec<(usize, f64)>>;

/// Applies separable weights: first horizontally, then vertically (like OpenCV).
fn resample(img: &Image, new_w: usize, new_h: usize, xtaps: &Taps, ytaps: &Taps) -> Image {
    let c = img.channels;
    // Horizontal pass: original height × new width, in floating point.
    let mut tmp = vec![0.0f64; img.height * new_w * c];
    for y in 0..img.height {
        let src_row = &img.data[y * img.width * c..(y + 1) * img.width * c];
        for (x, taps) in xtaps.iter().enumerate() {
            for ch in 0..c {
                let mut acc = 0.0;
                for &(sx, w) in taps {
                    acc += f64::from(src_row[sx * c + ch]) * w;
                }
                tmp[(y * new_w + x) * c + ch] = acc;
            }
        }
    }
    // Vertical pass, rounding only at the end.
    let mut out = Image::new(new_w, new_h, c);
    for (y, taps) in ytaps.iter().enumerate() {
        for x in 0..new_w {
            for ch in 0..c {
                let mut acc = 0.0;
                for &(sy, w) in taps {
                    acc += tmp[(sy * new_w + x) * c + ch] * w;
                }
                out.data[(y * new_w + x) * c + ch] = saturate_u8(acc);
            }
        }
    }
    out
}

/// INTER_AREA weights to shrink `src` pixels to `dst` (each output = average of the covered area).
fn area_taps(src: usize, dst: usize) -> Taps {
    let scale = src as f64 / dst as f64;
    (0..dst)
        .map(|dx| {
            let fsx1 = dx as f64 * scale;
            let fsx2 = fsx1 + scale;
            let cell = scale.min(src as f64 - fsx1);
            let sx1 = fsx1.ceil() as usize;
            let sx2 = (fsx2.floor() as usize).min(src);
            let mut taps = Vec::new();
            if sx1 as f64 - fsx1 > 1e-3 {
                taps.push((sx1 - 1, (sx1 as f64 - fsx1) / cell));
            }
            for sx in sx1..sx2 {
                taps.push((sx, 1.0 / cell));
            }
            if fsx2 - sx2 as f64 > 1e-3 && sx2 < src {
                taps.push((sx2, ((fsx2 - sx2 as f64).min(1.0)).min(cell) / cell));
            }
            taps
        })
        .collect()
}

/// Resizes by area average (INTER_AREA). Use it only to SHRINK an image.
pub fn resize_area(img: &Image, new_w: usize, new_h: usize) -> Image {
    let xt = area_taps(img.width, new_w);
    let yt = area_taps(img.height, new_h);
    resample(img, new_w, new_h, &xt, &yt)
}

/// `sinc(t) * sinc(t / 4)`: the Lanczos kernel with a = 4.
fn lanczos4(t: f64) -> f64 {
    if t.abs() < 1e-12 {
        return 1.0;
    }
    let pt = std::f64::consts::PI * t;
    (pt.sin() / pt) * ((pt / 4.0).sin() / (pt / 4.0))
}

/// INTER_LANCZOS4 weights: 8 samples around the point, without widening the window.
fn lanczos4_taps(src: usize, dst: usize) -> Taps {
    let scale = src as f64 / dst as f64;
    (0..dst)
        .map(|dx| {
            let fx = (dx as f64 + 0.5) * scale - 0.5;
            let sx = fx.floor();
            let frac = fx - sx;
            if frac < f64::from(f32::EPSILON) {
                // Lands exactly on a source pixel: copy it.
                let i = (sx as isize).clamp(0, src as isize - 1) as usize;
                return vec![(i, 1.0)];
            }
            let mut taps: Vec<(usize, f64)> = (0..8)
                .map(|i| {
                    let idx = (sx as isize - 3 + i).clamp(0, src as isize - 1) as usize;
                    (idx, lanczos4(frac + 3.0 - i as f64))
                })
                .collect();
            let sum: f64 = taps.iter().map(|t| t.1).sum();
            for t in &mut taps {
                t.1 /= sum;
            }
            taps
        })
        .collect()
}

/// Resizes with 8-sample Lanczos (INTER_LANCZOS4). Best for ENLARGING.
pub fn resize_lanczos4(img: &Image, new_w: usize, new_h: usize) -> Image {
    let xt = lanczos4_taps(img.width, new_w);
    let yt = lanczos4_taps(img.height, new_h);
    resample(img, new_w, new_h, &xt, &yt)
}

/// Median like `numpy.median` (average of the middle two when the count is even).
pub fn median(values: &mut [f64]) -> f64 {
    if values.is_empty() {
        return f64::NAN;
    }
    values.sort_by(f64::total_cmp);
    let n = values.len();
    if n % 2 == 1 { values[n / 2] } else { (values[n / 2 - 1] + values[n / 2]) / 2.0 }
}

/// Mean and population standard deviation (like `numpy.mean` / `numpy.std`).
pub fn mean_std(values: &[f64]) -> (f64, f64) {
    let n = values.len() as f64;
    let mean = values.iter().sum::<f64>() / n;
    let var = values.iter().map(|v| (v - mean).powi(2)).sum::<f64>() / n;
    (mean, var.sqrt())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn area_halving_is_the_mean_of_each_block() {
        let mut img = Image::new(4, 2, 1);
        img.data = vec![0, 10, 20, 30, 40, 50, 60, 70];
        let out = resize_area(&img, 2, 1);
        assert_eq!(out.data, vec![25, 45]);
    }

    #[test]
    fn gray_matches_opencv_weights() {
        let img = Image { width: 1, height: 1, channels: 3, data: vec![255, 0, 0] };
        assert_eq!(to_gray(&img).data, vec![76]);
    }

    #[test]
    fn lanczos_keeps_a_flat_image_flat() {
        let img = Image { width: 3, height: 3, channels: 1, data: vec![100; 9] };
        let out = resize_lanczos4(&img, 7, 7);
        assert!(out.data.iter().all(|&v| v == 100));
    }

    #[test]
    fn median_even_averages_the_middle() {
        assert_eq!(median(&mut [4.0, 1.0, 3.0, 2.0]), 2.5);
    }
}
