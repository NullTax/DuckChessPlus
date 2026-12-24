//! Piece recognizer: the ChessTal CNN running on tract (a pure-Rust ONNX engine).
//!
//! The model (`models/modelo_cnn.onnx`) and the class list are embedded in the
//! executable, so there is no extra file to ship.

use tract_onnx::prelude::*;

use crate::imaging::{Image, resize_area, resize_lanczos4};

/// ONNX model exported by `train/export_onnx.py` in the Python ChessTal.
static MODEL_BYTES: &[u8] = include_bytes!("../models/modelo_cnn.onnx");
/// Class names, in the order of the model outputs.
static CLASSES_JSON: &str = include_str!("../models/classes_cnn.json");

/// Side (px) of the square image the CNN takes.
pub const IMG_SIZE: usize = 64;

/// Fixed size of each batch the model takes. The `Reshape` in the exported model does not
/// accept a symbolic batch size in tract, so incomplete batches are padded with zeros.
/// Small batches can run in parallel, one per core: the 64 squares of a board become
/// 8 batches of 8.
pub const BATCH: usize = 8;

type Plan = Arc<TypedRunnableModel>;

/// An error while loading or running the model.
#[derive(Debug)]
pub struct RecognizerError(pub String);

impl std::fmt::Display for RecognizerError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "recognizer: {}", self.0)
    }
}

impl std::error::Error for RecognizerError {}

impl From<TractError> for RecognizerError {
    fn from(e: TractError) -> Self {
        Self(format!("{e:#}"))
    }
}

/// The CNN, loaded and ready to classify squares. Load it once and reuse it.
pub struct PieceRecognizer {
    plan: Plan,
    classes: Vec<String>,
    threads: usize,
}

/// Converts a class name (dataset folder) to its FEN character (`None` = empty square).
pub fn class_to_fen(class: &str) -> Option<char> {
    let mut it = class.chars();
    let (color, piece) = (it.next()?, it.next()?);
    if it.next().is_some() || !matches!(color, 'w' | 'b') || !"pnbrqk".contains(piece) {
        return None; // "empty" and any unexpected name become an empty square
    }
    Some(if color == 'w' { piece.to_ascii_uppercase() } else { piece })
}

impl PieceRecognizer {
    /// Loads the embedded model, using every processor core for inference.
    pub fn new() -> Result<Self, RecognizerError> {
        let threads = std::thread::available_parallelism().map_or(1, usize::from);
        Self::with_threads(threads)
    }

    /// Loads the embedded model with `threads` cores for inference (1 = no parallelism).
    ///
    /// Threads are created per call (scoped), with no global pool, so they do not interfere
    /// with rayon or any other threads of the caller.
    pub fn with_threads(threads: usize) -> Result<Self, RecognizerError> {
        let threads = threads.max(1);
        let classes: Vec<String> =
            serde_json::from_str(CLASSES_JSON).map_err(|e| RecognizerError(format!("classes_cnn.json: {e}")))?;
        let model = tract_onnx::onnx().model_for_read(&mut std::io::Cursor::new(MODEL_BYTES))?;
        // Fixed batch of 64×64 grayscale squares.
        let plan = model
            .with_input_fact(0, f32::fact([BATCH, IMG_SIZE, IMG_SIZE, 1]).into())?
            .into_optimized()?
            .into_runnable()?;
        Ok(Self { plan, classes, threads })
    }

    /// The model classes, in output order.
    pub fn classes(&self) -> &[String] {
        &self.classes
    }

    /// Prepares a grayscale square: 64×64 (area when shrinking, Lanczos when enlarging), values from 0 to 1.
    pub fn preprocess(square: &Image, out: &mut Vec<f32>) {
        let resized = if square.width == 0 || square.height == 0 {
            Image::new(IMG_SIZE, IMG_SIZE, 1)
        } else if square.width >= IMG_SIZE && square.height >= IMG_SIZE {
            resize_area(square, IMG_SIZE, IMG_SIZE)
        } else {
            resize_lanczos4(square, IMG_SIZE, IMG_SIZE)
        };
        out.extend(resized.data.iter().map(|&v| f32::from(v) / 255.0));
    }

    /// Classifies squares and preserves the CNN's per-square top-class probability and margin.
    pub fn classify_indices_with_confidence(
        &self, squares: &[Image]
    ) -> Result<Vec<(usize, f32, f32)>, RecognizerError> {
        if squares.is_empty() { return Ok(Vec::new()); }
        let chunks: Vec<&[Image]> = squares.chunks(BATCH).collect();
        if self.threads == 1 || chunks.len() == 1 {
            let mut result = Vec::with_capacity(squares.len());
            for chunk in chunks {
                result.extend(self.run_batch_with_confidence(chunk)?);
            }
            return Ok(result);
        }
        let per_thread = chunks.len().div_ceil(self.threads);
        let parts: Vec<Result<Vec<(usize, f32, f32)>, RecognizerError>> = std::thread::scope(|scope| {
            let handles: Vec<_> = chunks.chunks(per_thread).map(|group| {
                scope.spawn(move || {
                    let mut out = Vec::new();
                    for chunk in group { out.extend(self.run_batch_with_confidence(chunk)?); }
                    Ok(out)
                })
            }).collect();
            handles.into_iter().map(|h| h.join().unwrap_or_else(|_| {
                Err(RecognizerError("inference thread panicked".into()))
            })).collect()
        });
        let mut result = Vec::with_capacity(squares.len());
        for part in parts { result.extend(part?); }
        Ok(result)
    }

    /// Compatibility API for callers that only need class indices.
    pub fn classify_indices(&self, squares: &[Image]) -> Result<Vec<usize>, RecognizerError> {
        Ok(self.classify_indices_with_confidence(squares)?.into_iter()
            .map(|(index, _, _)| index).collect())
    }

    /// Runs one fixed batch and returns (class index, top probability, top-two margin).
    fn run_batch_with_confidence(
        &self, squares: &[Image]
    ) -> Result<Vec<(usize, f32, f32)>, RecognizerError> {
        let mut data = Vec::with_capacity(BATCH * IMG_SIZE * IMG_SIZE);
        for sq in squares { Self::preprocess(sq, &mut data); }
        data.resize(BATCH * IMG_SIZE * IMG_SIZE, 0.0);
        let input = Tensor::from_shape(&[BATCH, IMG_SIZE, IMG_SIZE, 1], &data)?;
        let out = self.plan.run(tvec!(input.into_tvalue()))?;
        let probs = out[0].to_plain_array_view::<f32>()?;
        let mut result = Vec::with_capacity(squares.len());
        for row in probs.outer_iter().take(squares.len()) {
            let (mut best_index, mut best, mut second) = (0usize, f32::NEG_INFINITY, f32::NEG_INFINITY);
            for (index, score) in row.iter().copied().enumerate() {
                if !score.is_finite() { continue; }
                if score > best {
                    second = best;
                    best = score;
                    best_index = index;
                } else if score > second {
                    second = score;
                }
            }
            if !best.is_finite() || !second.is_finite() {
                return Err(RecognizerError("CNN returned fewer than two finite class scores".into()));
            }
            result.push((best_index, best.clamp(0.0, 1.0), (best - second).clamp(0.0, 1.0)));
        }
        Ok(result)
    }

    /// Classifies squares and returns the class name of each one (e.g. `"wq"`, `"empty"`).
    pub fn classify_names(&self, squares: &[Image]) -> Result<Vec<&str>, RecognizerError> {
        Ok(self.classify_indices(squares)?.into_iter().map(|i| self.classes[i].as_str()).collect())
    }

    /// Classifies the 64 squares (a8..h1), retaining CNN confidence and class margin.
    pub fn classify_board_with_confidence(
        &self, squares: &[Image]
    ) -> Result<Vec<(Option<char>, f32, f32)>, RecognizerError> {
        Ok(self.classify_indices_with_confidence(squares)?.into_iter()
            .map(|(index, confidence, margin)| {
                let class = self.classes.get(index).map(String::as_str).unwrap_or("empty");
                (class_to_fen(class), confidence, margin)
            }).collect())
    }

    /// Compatibility API for callers that only need FEN square classes.
    pub fn classify_board(&self, squares: &[Image]) -> Result<Vec<Option<char>>, RecognizerError> {
        Ok(self.classify_board_with_confidence(squares)?.into_iter()
            .map(|(piece, _, _)| piece).collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn class_names_map_to_fen() {
        assert_eq!(class_to_fen("wq"), Some('Q'));
        assert_eq!(class_to_fen("bn"), Some('n'));
        assert_eq!(class_to_fen("empty"), None);
    }

    #[test]
    fn model_loads_and_classifies_a_blank_square_as_empty() {
        let rec = PieceRecognizer::new().expect("embedded model");
        assert_eq!(rec.classes().len(), 13);
        let blank = Image { width: 64, height: 64, channels: 1, data: vec![235; 64 * 64] };
        assert_eq!(rec.classify_names(&[blank.clone()]).unwrap(), vec!["empty"]);
        let classified = rec.classify_board_with_confidence(&[blank]).unwrap();
        assert_eq!(classified[0].0, None);
        assert!(classified[0].1.is_finite() && (0.0..=1.0).contains(&classified[0].1));
        assert!(classified[0].2.is_finite() && (0.0..=1.0).contains(&classified[0].2));
    }
}
