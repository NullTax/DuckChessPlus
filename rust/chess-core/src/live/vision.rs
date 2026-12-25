use image::{DynamicImage, ImageBuffer, Rgba};
use std::sync::{Mutex, OnceLock};

use crate::chesstal::{PieceRecognizer, scan_image};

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

pub fn scan_frame(argb: &[i32], width: usize, height: usize) -> Option<VisionObservation> {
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
    let engine = recognizer()?;
    let model = engine.lock().ok()?;
    let scan = scan_image(&dynamic, &model).ok()?;
    if scan.squares.len() != 64 || scan.square_confidences.len() != 64 ||
        scan.square_margins.len() != 64 { return None; }

    // The CNN labels are returned in screen row-major order. Infer which army occupies
    // the lower two ranks before mapping the screen to canonical a1..h8 coordinates.
    let mut white_bottom = 0.0f32;
    let mut black_bottom = 0.0f32;
    for visual in 0..64 {
        let row = visual / 8;
        let piece = scan.squares[visual].unwrap_or('.');
        let edge_weight = if row <= 1 || row >= 6 { 2.0 } else { 0.35 };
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
        let piece = scan.squares[screen_index].unwrap_or('.');
        if !b".PNBRQKpnbrqk".contains(&(piece as u8)) { return None; }
        board[internal] = piece as u8;
        let confidence = scan.square_confidences[screen_index];
        let margin = scan.square_margins[screen_index];
        if !confidence.is_finite() || !(0.0..=1.0).contains(&confidence) ||
            !margin.is_finite() || !(0.0..=1.0).contains(&margin) { return None; }
        confidences[internal] = confidence;
        margins[internal] = margin;
        confidence_sum += confidence;
    }
    if !crate::plausible_position(&board) { return None; }

    let top = *scan.grid.0.first()? as i32;
    let bottom = *scan.grid.0.last()? as i32;
    let left = *scan.grid.1.first()? as i32;
    let right = *scan.grid.1.last()? as i32;
    let size = (right - left).min(bottom - top);
    if left < 0 || top < 0 || size < 120 || left + size > width as i32 ||
        top + size > height as i32 { return None; }

    Some(VisionObservation {
        board, square_confidences: confidences, square_margins: margins,
        overall_confidence: confidence_sum / 64.0,
        grid_score: scan.score, orientation: orientation.to_owned(),
        left, top, size
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn dimensions_are_checked_before_allocating() {
        assert!(scan_frame(&[], 100, 100).is_none());
        assert!(scan_frame(&[0; 10], 160, 160).is_none());
    }
}
