//! Detection of the 8×8 grid and cropping of the 64 squares (port of `slicer.py`).
//!
//! Two-level strategy:
//! - **Level 1** (fast): fits a "comb" of 9 equidistant lines to the color-gradient
//!   profile, assuming that the board fills almost the whole frame.
//! - **Level 2** (fallback): if the color alternation ([`checker_score`]) shows that
//!   Level 1 got it wrong, as is typical of screenshots with banners and text, [`locate`]
//!   searches the scene for the board. Its result is used only if the score improves.

use crate::board_finder::{Grid, checker_score, locate};
use crate::imaging::{Image, resize_lanczos4, round_even, to_gray};

/// Above this alternation score, Level 1 is trusted and Level 2 is not tried.
const TRUST_SCORE: f64 = 1.0;

/// Boards smaller than this (on the longest side) are enlarged with Lanczos before cropping.
const MIN_BOARD_PX: usize = 640;

/// Largest border fraction that Level 1 accepts on each side.
const BORDER_FRAC: f64 = 0.08;

/// Which level found the grid.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level {
    /// Gradient fit (cropped board).
    Gradient,
    /// Scene search (screenshot with a banner, text etc.).
    SceneSearch,
}

/// The sliced board: the working image, the grid and the 64 grayscale squares.
#[derive(Clone, Debug)]
pub struct SlicedBoard {
    /// The image (already enlarged, if it was small) on which the grid was measured.
    pub image: Image,
    /// The 9 horizontal and 9 vertical lines.
    pub grid: Grid,
    /// The level that found the grid.
    pub level: Level,
    /// Alternation score of the chosen grid.
    pub score: f64,
    /// The 64 grayscale squares, a8 to h1 (row by row, top to bottom).
    pub squares: Vec<Image>,
}

/// 1D profile of color changes: `horizontal = true` measures horizontal lines (size h-1).
fn color_gradient(gray: &Image, horizontal: bool) -> Vec<f64> {
    let (w, h) = (gray.width, gray.height);
    let mut profile = if horizontal { vec![0.0; h.saturating_sub(1)] } else { vec![0.0; w.saturating_sub(1)] };
    for y in 0..h {
        for x in 0..w {
            let v = f64::from(gray.at(x, y, 0));
            if horizontal && y + 1 < h {
                profile[y] += (f64::from(gray.at(x, y + 1, 0)) - v).abs();
            } else if !horizontal && x + 1 < w {
                profile[x] += (f64::from(gray.at(x + 1, y, 0)) - v).abs();
            }
        }
    }
    let max = profile.iter().copied().fold(0.0, f64::max);
    if max > 0.0 {
        profile.iter_mut().for_each(|p| *p /= max);
    }
    profile
}

/// Fits 9 equidistant lines to the profile peaks, searching for the edges (a, b).
fn fit_grid_lines(profile: &[f64], dim: usize) -> Option<[usize; 9]> {
    let len = profile.len();
    if len < 16 {
        return None;
    }
    let margin = (round_even(BORDER_FRAC * dim as f64) as usize).max(1);
    let mut best: Option<(f64, [usize; 9])> = None;
    for a in 0..=margin {
        for b in dim.saturating_sub(margin)..=dim {
            let s = (b as f64 - a as f64) / 8.0;
            if s < 2.0 {
                continue;
            }
            let pos: [isize; 9] = std::array::from_fn(|i| round_even(a as f64 + i as f64 * s) as isize);
            let score: f64 = pos.iter().filter(|&&p| p >= 0 && (p as usize) < len).map(|&p| profile[p as usize]).sum();
            if best.is_none_or(|b| score > b.0) {
                best = Some((score, pos.map(|p| p.clamp(0, dim as isize) as usize)));
            }
        }
    }
    best.map(|b| b.1)
}

/// Uniform division into 8 parts (fallback when the fit fails).
fn uniform(dim: usize) -> [usize; 9] {
    std::array::from_fn(|i| round_even(i as f64 * dim as f64 / 8.0) as usize)
}

/// The Level 1 grid.
fn grid_by_gradient(gray: &Image) -> Grid {
    let h = fit_grid_lines(&color_gradient(gray, true), gray.height).unwrap_or_else(|| uniform(gray.height));
    let v = fit_grid_lines(&color_gradient(gray, false), gray.width).unwrap_or_else(|| uniform(gray.width));
    (h, v)
}

/// Chooses the grid with the two-level strategy.
pub fn detect_grid(img: &Image, gray: &Image) -> (Grid, Level, f64) {
    let grid = grid_by_gradient(gray);
    let score = checker_score(gray, &grid);
    if score >= TRUST_SCORE {
        return (grid, Level::Gradient, score);
    }
    if let Some(refined) = locate(img) {
        let score2 = checker_score(gray, &refined);
        if score2 > score {
            return (refined, Level::SceneSearch, score2);
        }
    }
    (grid, Level::Gradient, score)
}

/// Enlarges (Lanczos) images whose longest side is below [`MIN_BOARD_PX`].
fn upscale_if_small(img: &Image) -> Image {
    let longest = img.width.max(img.height);
    if longest >= MIN_BOARD_PX {
        return img.clone();
    }
    let scale = MIN_BOARD_PX as f64 / longest as f64;
    let w = round_even(img.width as f64 * scale) as usize;
    let h = round_even(img.height as f64 * scale) as usize;
    resize_lanczos4(img, w, h)
}

/// Finds the grid and crops the 64 squares of an RGB image.
pub fn slice_board(img: &Image) -> SlicedBoard {
    let image = upscale_if_small(img);
    let gray = to_gray(&image);
    let (grid, level, score) = detect_grid(&image, &gray);
    let (h, v) = &grid;
    let mut squares = Vec::with_capacity(64);
    for r in 0..8 {
        for f in 0..8 {
            squares.push(gray.crop(v[f], h[r], v[f + 1], h[r + 1]));
        }
    }
    SlicedBoard { image, grid, level, score, squares }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gradient_fit_finds_a_full_frame_board() {
        // An 8×8 board with 80 px squares filling the whole frame (640 px).
        let mut img = Image::new(640, 640, 3);
        for y in 0..640 {
            for x in 0..640 {
                let v = if (y / 80 + x / 80) % 2 == 0 { 220 } else { 70 };
                for c in 0..3 {
                    img.data[(y * 640 + x) * 3 + c] = v;
                }
            }
        }
        let board = slice_board(&img);
        assert_eq!(board.level, Level::Gradient);
        assert_eq!(board.squares.len(), 64);
        // The equidistant comb (same algorithm as in Python) finds the dividers within ±2 px.
        for i in 1..8 {
            assert!((board.grid.0[i] as isize - (80 * i) as isize).abs() <= 2, "{:?}", board.grid);
        }
    }
}
