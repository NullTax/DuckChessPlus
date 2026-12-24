use jni::objects::{JBooleanArray, JClass, JFloatArray, JString};
use jni::sys::{jboolean, jfloat, jstring, JNI_TRUE};
use jni::JNIEnv;

const VALID_PIECES: &[u8] = b".PNBRQKpnbrqk";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SquareEvidence { Unknown, Agreed(u8) }

fn valid_board(board: &[u8]) -> bool {
    board.len() == 64 && board.iter().all(|piece| VALID_PIECES.contains(piece))
}

fn valid_scores(scores: &[f32]) -> bool {
    scores.len() == 64 && scores.iter().all(|value| value.is_finite() && (0.0..=1.0).contains(value))
}

/// ChessTal emits confidence arrays in FEN rank order (a8..h1); the app board uses a1..h8.
fn fen_index_for_board_square(square: usize) -> usize {
    (7 - square / 8) * 8 + square % 8
}

fn fuse(
    trusted: &[u8],
    primary: &[u8],
    secondary: Option<(&[u8], &[f32], &[f32], &[bool])>,
    confidences: &[f32],
    overall: f32,
    secondary_score: f32,
    black_orientation: bool,
) -> Option<String> {
    if !valid_board(trusted) || !valid_board(primary) || !valid_scores(confidences) ||
        !overall.is_finite() || !(0.65..=1.0).contains(&overall) {
        return None;
    }
    if let Some((board, class_confidence, class_margin, masked_squares)) = secondary {
        if !valid_board(board) || !valid_scores(class_confidence) || !valid_scores(class_margin) ||
            masked_squares.len() != 64 || !secondary_score.is_finite() || secondary_score < 1.0 {
            return None;
        }
    }

    let mut fused = [SquareEvidence::Unknown; 64];
    for visual_index in 0..64usize {
        let row = visual_index / 8;
        let col = visual_index % 8;
        let square = if black_orientation { row * 8 + (7 - col) } else { (7 - row) * 8 + col };
        let primary_piece = primary[square];
        let changed = primary_piece != trusted[square];

        let evidence = if let Some((second, class_confidence, class_margin, masked_squares)) = secondary {
            // Overlay arrows/annotations can contaminate the CNN crop. For affected
            // squares, require very strong direct Vision evidence instead of trusting
            // a potentially occluded secondary classification.
            if masked_squares[visual_index] {
                if changed && confidences[visual_index] < 0.93 {
                    fused[square] = SquareEvidence::Unknown;
                    continue;
                }
            } else {
                if second[square] != primary_piece {
                    fused[square] = SquareEvidence::Unknown;
                    continue;
                }
                if changed {
                    let fen_index = fen_index_for_board_square(square);
                    if confidences[visual_index] < 0.62 ||
                        class_confidence[fen_index] < 0.52 ||
                        class_margin[fen_index] < 0.08 {
                        fused[square] = SquareEvidence::Unknown;
                        continue;
                    }
                }
            }
            SquareEvidence::Agreed(primary_piece)
        } else {
            if changed && confidences[visual_index] < 0.93 {
                fused[square] = SquareEvidence::Unknown;
                continue;
            }
            SquareEvidence::Agreed(primary_piece)
        };
        fused[square] = evidence;
    }

    let mut output = [b'.'; 64];
    for (index, evidence) in fused.iter().enumerate() {
        match evidence {
            SquareEvidence::Unknown => return None,
            SquareEvidence::Agreed(piece) => output[index] = *piece,
        }
    }
    String::from_utf8(output.to_vec()).ok()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeFuseBoardEvidence(
    mut env: JNIEnv<'_>, _class: JClass,
    trusted_board: JString, primary_board: JString, secondary_board: JString,
    secondary_masked_squares: JBooleanArray,
    secondary_confidences: JFloatArray, secondary_margins: JFloatArray,
    square_confidences: JFloatArray, overall_confidence: jfloat,
    secondary_score: jfloat, black_orientation: jboolean,
) -> jstring {
    let trusted: String = match env.get_string(&trusted_board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    let primary: String = match env.get_string(&primary_board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    let secondary: String = match env.get_string(&secondary_board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    if env.get_array_length(&square_confidences).unwrap_or(-1) != 64 { return std::ptr::null_mut(); }
    let mut confidences = [0.0f32; 64];
    if env.get_float_array_region(&square_confidences, 0, &mut confidences).is_err() { return std::ptr::null_mut(); }

    let result = if secondary.is_empty() {
        if env.get_array_length(&secondary_masked_squares).unwrap_or(-1) != 0 ||
            env.get_array_length(&secondary_confidences).unwrap_or(-1) != 0 ||
            env.get_array_length(&secondary_margins).unwrap_or(-1) != 0 {
            return std::ptr::null_mut();
        }
        fuse(trusted.as_bytes(), primary.as_bytes(), None, &confidences,
            overall_confidence, secondary_score, black_orientation == JNI_TRUE)
    } else {
        if env.get_array_length(&secondary_masked_squares).unwrap_or(-1) != 64 ||
            env.get_array_length(&secondary_confidences).unwrap_or(-1) != 64 ||
            env.get_array_length(&secondary_margins).unwrap_or(-1) != 64 {
            return std::ptr::null_mut();
        }
        let mut masked_raw = [0u8; 64];
        let mut class_confidence = [0.0f32; 64];
        let mut class_margin = [0.0f32; 64];
        if env.get_boolean_array_region(&secondary_masked_squares, 0, &mut masked_raw).is_err() ||
            env.get_float_array_region(&secondary_confidences, 0, &mut class_confidence).is_err() ||
            env.get_float_array_region(&secondary_margins, 0, &mut class_margin).is_err() {
            return std::ptr::null_mut();
        }
        let mut masked = [false; 64];
        for (index, value) in masked_raw.iter().enumerate() {
            masked[index] = *value != 0;
        }
        fuse(trusted.as_bytes(), primary.as_bytes(),
            Some((secondary.as_bytes(), &class_confidence, &class_margin, &masked)),
            &confidences, overall_confidence, secondary_score, black_orientation == JNI_TRUE)
    };
    env.new_string(result.unwrap_or_default()).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn board() -> Vec<u8> {
        b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr".to_vec()
    }
    fn changed_board() -> Vec<u8> {
        let mut moved = board(); moved[12] = b'.'; moved[28] = b'P'; moved
    }
    fn secondary_scores() -> (Vec<f32>, Vec<f32>, [bool; 64]) {
        (vec![0.90; 64], vec![0.35; 64], [false; 64])
    }

    #[test]
    fn accepts_agreement_with_confident_piece_and_empty_classes() {
        let trusted = board(); let moved = changed_board();
        let mut primary = [0.99f32; 64]; primary[52] = 0.90; primary[36] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[52] = 0.88; secondary[36] = 0.91;
        assert_eq!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, false).as_deref(), std::str::from_utf8(&moved).ok());
    }

    #[test]
    fn disagreement_including_empty_square_is_unknown() {
        let trusted = board(); let primary = trusted.clone();
        let mut secondary = trusted.clone(); secondary[0] = b'.';
        let confidence = [0.99f32; 64]; let (sec, margin, masked) = secondary_scores();
        assert!(fuse(&trusted, &primary, Some((&secondary, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn rejects_low_primary_confidence_on_changed_square() {
        let trusted = board(); let moved = changed_board();
        let mut confidence = [0.99f32; 64]; confidence[52] = 0.61;
        let (sec, margin, masked) = secondary_scores();
        assert!(fuse(&trusted, &moved, Some((&moved, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn rejects_low_secondary_probability_and_ambiguous_margin() {
        let trusted = board(); let moved = changed_board();
        let confidence = [0.99f32; 64]; let (mut sec, mut margin, masked) = secondary_scores();
        sec[52] = 0.40;
        assert!(fuse(&trusted, &moved, Some((&moved, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
        sec[52] = 0.90; margin[36] = 0.02;
        assert!(fuse(&trusted, &moved, Some((&moved, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn primary_only_requires_strong_changed_square_confidence() {
        let trusted = board(); let moved = changed_board();
        let mut confidence = [0.99f32; 64]; confidence[52] = 0.90;
        assert!(fuse(&trusted, &moved, None, &confidence, 0.99, 0.0, false).is_none());
        confidence[52] = 0.94;
        assert!(fuse(&trusted, &moved, None, &confidence, 0.99, 0.0, false).is_some());
    }

    #[test]
    fn black_orientation_maps_visual_and_fen_confidence_indices() {
        let trusted = board(); let moved = changed_board();
        let mut primary = [0.99f32; 64]; primary[11] = 0.90; primary[27] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[52] = 0.88; secondary[36] = 0.91;
        assert!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, true).is_some());
    }

    #[test]
    fn capture_transition_checks_the_vacated_and_captured_squares() {
        let mut trusted = board(); trusted[28] = b'p';
        let mut moved = trusted.clone(); moved[12] = b'.'; moved[28] = b'P';
        let mut primary = [0.99f32; 64]; primary[52] = 0.90; primary[36] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[52] = 0.88; secondary[36] = 0.91;
        assert!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, false).is_some());
    }

    #[test]
    fn promotion_capture_requires_confident_empty_and_promoted_piece_squares() {
        let mut trusted = board(); trusted[48] = b'P';
        let mut moved = trusted.clone(); moved[48] = b'.'; moved[56] = b'Q';
        let mut primary = [0.99f32; 64]; primary[8] = 0.90; primary[0] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[8] = 0.88; secondary[0] = 0.91;
        assert!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, false).is_some());
    }

    #[test]
    fn masked_arrow_square_uses_strict_primary_only_evidence() {
        let trusted = board(); let moved = changed_board();
        let mut secondary = moved.clone(); secondary[12] = b'Q';
        let mut primary = [0.99f32; 64]; primary[52] = 0.94;
        let (sec_conf, sec_margin, mut masked) = secondary_scores();
        masked[52] = true;
        assert!(fuse(&trusted, &moved, Some((&secondary, &sec_conf, &sec_margin, &masked)),
            &primary, 0.99, 1.2, false).is_some());
        primary[52] = 0.90;
        assert!(fuse(&trusted, &moved, Some((&secondary, &sec_conf, &sec_margin, &masked)),
            &primary, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn malformed_board_or_non_finite_confidence_is_rejected() {
        let trusted = board(); let mut primary = trusted.clone(); primary[0] = b'?';
        let confidence = [0.99f32; 64];
        assert!(fuse(&trusted, &primary, None, &confidence, 0.99, 0.0, false).is_none());
        assert!(fuse(&trusted, &trusted, None, &confidence, f32::NAN, 0.0, false).is_none());
    }
}
