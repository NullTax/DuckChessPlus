use image::{DynamicImage, ImageBuffer, Rgba};
use std::sync::{Mutex, OnceLock};

use crate::chesstal::{Image, PieceRecognizer, slice_board};
use super::arrows::Arrow;

static LIVE_RECOGNIZER: OnceLock<Result<Mutex<PieceRecognizer>, String>> = OnceLock::new();

#[derive(Clone, Debug)]
pub struct VisionObservation {
    pub board: [u8; 64], // canonical a1..h8
    pub square_confidences: [f32; 64],
    pub square_margins: [f32; 64],
    pub overall_confidence: f32,
    pub grid_score: f64,
    pub orientation: String,
    pub left: i32,
    pub top: i32,
    pub size: i32,
}

fn recognizer() -> Option<&'static Mutex<PieceRecognizer>> {
    LIVE_RECOGNIZER.get_or_init(|| PieceRecognizer::with_threads(1).map(Mutex::new)
        .map_err(|e| e.to_string())).as_ref().ok()
}

fn erase_overlay_mask_from_squares(
    squares: &mut [Image],
    arrows: &[Arrow],
    orientation_black: bool,
) {
    if arrows.is_empty() || squares.len() != 64 { return; }
    let from: Vec<i32> = arrows.iter().map(|a| a.from as i32).collect();
    let to: Vec<i32> = arrows.iter().map(|a| a.to as i32).collect();
    let categories: Vec<i32> = arrows.iter().map(|a| (a.category.min(3)) as i32).collect();
    let promotions: Vec<u8> = arrows.iter().map(|a| a.promotion).collect();
    // Reuse the exact same Rust painter geometry as the overlay capture-mask path.
    // The recognition images are grayscale, and marked arrow pixels are inpainted
    // from nearby unmarked pixels before the CNN sees the 64 squares.
    let Some(mask) = crate::build_overlay_arrow_mask_rust(
        384, &from, &to, &categories, &promotions, orientation_black
    ) else { return; };
    const BOARD: usize = 384;
    const CELL: usize = 48;
    for square_index in 0..64 {
        let image = &mut squares[square_index];
        if image.channels != 1 || image.width == 0 || image.height == 0 { continue; }
        let row = square_index / 8;
        let col = square_index % 8;
        let original = image.data.clone();
        for y in 0..image.height {
            for x in 0..image.width {
                let mx = col * CELL + ((x as f32 + 0.5) * CELL as f32 / image.width as f32) as usize;
                let my = row * CELL + ((y as f32 + 0.5) * CELL as f32 / image.height as f32) as usize;
                let mx = mx.min(BOARD - 1);
                let my = my.min(BOARD - 1);
                if mask[my * BOARD + mx] == 0 { continue; }
                let mut sum = 0u32;
                let mut count = 0u32;
                // Average closest unmasked samples around the overlay stroke. This removes
                // compositor-painted arrows without erasing the underlying piece silhouette.
                for radius in 1..=4isize {
                    for (dx, dy) in [
                        (-radius, 0), (radius, 0), (0, -radius), (0, radius),
                        (-radius, -radius), (radius, -radius), (-radius, radius), (radius, radius)
                    ] {
                        let nx = x as isize + dx;
                        let ny = y as isize + dy;
                        if nx < 0 || ny < 0 || nx >= image.width as isize || ny >= image.height as isize {
                            continue;
                        }
                        let nmx = col * CELL + ((nx as f32 + 0.5) * CELL as f32 / image.width as f32) as usize;
                        let nmy = row * CELL + ((ny as f32 + 0.5) * CELL as f32 / image.height as f32) as usize;
                        if mask[nmy.min(BOARD - 1) * BOARD + nmx.min(BOARD - 1)] != 0 { continue; }
                        sum += original[ny as usize * image.width + nx as usize] as u32;
                        count += 1;
                    }
                    if count >= 4 { break; }
                }
                if count > 0 {
                    image.data[y * image.width + x] = (sum / count) as u8;
                }
            }
        }
    }
}

pub fn scan_frame(
    argb: &[i32],
    width: usize,
    height: usize,
    overlay_arrows: &[Arrow],
    overlay_orientation_black: bool,
) -> Option<VisionObservation> {
    if width < 160 || height < 160 || width > 4096 || height > 4096 ||
        width.checked_mul(height)? != argb.len() || argb.len() > 16_000_000 { return None; }
    let mut rgba = Vec::with_capacity(argb.len().checked_mul(4)?);
    for px in argb {
        let v = *px as u32;
        rgba.push(((v >> 16) & 0xff) as u8);
        rgba.push(((v >> 8) & 0xff) as u8);
        rgba.push((v & 0xff) as u8);
        rgba.push(((v >> 24) & 0xff) as u8);
    }
    let image = ImageBuffer::<Rgba<u8>, Vec<u8>>::from_raw(width as u32, height as u32, rgba)?;
    let dynamic = DynamicImage::ImageRgba8(image);
    let mut sliced = slice_board(&Image::from_dynamic(&dynamic));
    if sliced.squares.len() != 64 { return None; }
    erase_overlay_mask_from_squares(&mut sliced.squares, overlay_arrows, overlay_orientation_black);

    let engine = recognizer()?;
    let model = engine.lock().ok()?;
    let classified = model.classify_board_with_confidence(&sliced.squares).ok()?;
    if classified.len() != 64 { return None; }

    // The CNN labels are in screen row-major order. Infer which army occupies the
    // lower ranks before converting to canonical a1..h8 square indexing.
    let mut white_bottom = 0.0f32;
    let mut black_bottom = 0.0f32;
    for visual in 0..64 {
        let row = visual / 8;
        let piece = classified[visual].0.unwrap_or('.');
        let edge_weight = 2.0f32;
        if row >= 6 {
            if piece.is_ascii_uppercase() && piece != '.' { white_bottom += edge_weight; }
            if piece.is_ascii_lowercase() && piece != '.' { black_bottom += edge_weight; }
        } else if row <= 1 {
            if piece.is_ascii_uppercase() && piece != '.' { white_bottom -= edge_weight; }
            if piece.is_ascii_lowercase() && piece != '.' { black_bottom -= edge_weight; }
        }
    }
    let orientation = if white_bottom >= black_bottom { "white" } else { "black" };

    let mut board = [b'.'; 64];
    let mut confidences = [0.0f32; 64];
    let mut margins = [0.0f32; 64];
    let mut confidence_sum = 0.0f32;
    for screen_index in 0..64 {
        let row = screen_index / 8;
        let col = screen_index % 8;
        let (rank, file) = if orientation == "white" {
            (7 - row, col)
        } else {
            (row, 7 - col)
        };
        let internal = rank * 8 + file;
        let (piece, confidence, margin) = classified[screen_index];
        let piece = piece.unwrap_or('.');
        if !b".PNBRQKpnbrqk".contains(&(piece as u8)) { return None; }
        board[internal] = piece as u8;
        if !confidence.is_finite() || !(0.0..=1.0).contains(&confidence) ||
            !margin.is_finite() || !(0.0..=1.0).contains(&margin) { return None; }
        confidences[internal] = confidence;
        margins[internal] = margin;
        confidence_sum += confidence;
    }
    if !crate::plausible_position(&board) { return None; }

    let top = *sliced.grid.0.first()? as i32;
    let bottom = *sliced.grid.0.last()? as i32;
    let left = *sliced.grid.1.first()? as i32;
    let right = *sliced.grid.1.last()? as i32;
    let size = (right - left).min(bottom - top);
    if left < 0 || top < 0 || size < 120 || left + size > width as i32 ||
        top + size > height as i32 { return None; }

    Some(VisionObservation {
        board,
        square_confidences: confidences,
        square_margins: margins,
        overall_confidence: confidence_sum / 64.0,
        grid_score: sliced.score,
        orientation: orientation.to_owned(),
        left,
        top,
        size,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dimensions_are_checked_before_allocating() {
        assert!(scan_frame(&[], 100, 100, &[], false).is_none());
        assert!(scan_frame(&[0; 10], 160, 160, &[], false).is_none());
    }

    #[test]
    fn overlay_mask_inpainting_preserves_square_buffer_dimensions() {
        let mut squares = vec![Image::new(32, 32, 1); 64];
        let arrow = Arrow { from: 12, to: 28, category: 1, promotion: 0 };
        erase_overlay_mask_from_squares(&mut squares, &[arrow], false);
        assert!(squares.iter().all(|s| s.width == 32 && s.height == 32 && s.data.len() == 1024));
    }
}
