pub mod board_finder;
pub mod fen;
pub mod imaging;
pub mod recognizer;
pub mod slicer;

pub use board_finder::Grid;
pub use fen::FenFields;
pub use imaging::Image;
pub use recognizer::{PieceRecognizer, RecognizerError};
pub use slicer::{Level, SlicedBoard, slice_board};

use std::path::Path;

#[derive(Debug)]
pub enum ScanError {
    Image(image::ImageError),
    Recognizer(RecognizerError),
}

impl std::fmt::Display for ScanError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Image(e) => write!(f, "image: {e}"),
            Self::Recognizer(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for ScanError {}

impl From<image::ImageError> for ScanError {
    fn from(e: image::ImageError) -> Self { Self::Image(e) }
}

impl From<RecognizerError> for ScanError {
    fn from(e: RecognizerError) -> Self { Self::Recognizer(e) }
}

#[derive(Clone, Debug)]
pub struct Scan {
    pub squares: Vec<Option<char>>,
    pub grid: Grid,
    pub level: Level,
    pub score: f64,
}

impl Scan {
    pub fn position(&self) -> String { fen::position(&self.squares) }
    pub fn fen(&self, fields: &FenFields) -> String { fen::full(&self.squares, fields) }
}

pub fn scan_image(img: &image::DynamicImage, recognizer: &PieceRecognizer) -> Result<Scan, ScanError> {
    let board = slice_board(&Image::from_dynamic(img));
    let squares = recognizer.classify_board(&board.squares)?;
    Ok(Scan { squares, grid: board.grid, level: board.level, score: board.score })
}

pub fn scan_path(path: impl AsRef<Path>, recognizer: &PieceRecognizer) -> Result<Scan, ScanError> {
    scan_image(&image::open(path)?, recognizer)
}
