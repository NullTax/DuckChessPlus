use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jboolean, jfloat, jstring, JNI_TRUE};
use jni::JNIEnv;

const VALID_PIECES: &[u8] = b".PNBRQKpnbrqk";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SquareEvidence {
    Unknown,
    Agreed(u8),
}

fn valid_board(board: &[u8]) -> bool {
    board.len() == 64 && board.iter().all(|piece| VALID_PIECES.contains(piece))
}

/// Fuses a primary visual board with an optional independent ChessTal-RS board.
/// Disagreement is UNKNOWN, never a vote to manufacture a piece. Changed squares
/// need strong local evidence and a secondary agreement, or a very high primary
/// confidence when the secondary recognizer is unavailable.
fn fuse(
    trusted: &[u8],
    primary: &[u8],
    secondary: Option<&[u8]>,
    confidences: &[f32],
    overall: f32,
    secondary_score: f32,
    black_orientation: bool,
) -> Option<String> {
    if !valid_board(trusted) || !valid_board(primary) || confidences.len() != 64 ||
        !overall.is_finite() || overall < 0.65 {
        return None;
    }
    if let Some(board) = secondary {
        if !valid_board(board) || !secondary_score.is_finite() || secondary_score < 1.0 {
            return None;
        }
    }

    let mut fused = [SquareEvidence::Unknown; 64];
    for visual_index in 0..64usize {
        let row = visual_index / 8;
        let col = visual_index % 8;
        let square = if black_orientation {
            row * 8 + (7 - col)
        } else {
            (7 - row) * 8 + col
        };
        let primary_piece = primary[square];
        let evidence = if let Some(second) = secondary {
            if second[square] != primary_piece {
                return None;
            }
            SquareEvidence::Agreed(primary_piece)
        } else {
            SquareEvidence::Agreed(primary_piece)
        };

        if primary_piece != trusted[square] {
            let confidence = confidences[visual_index];
            if !confidence.is_finite() {
                return None;
            }
            let threshold = if secondary.is_some() { 0.62 } else { 0.93 };
            if confidence < threshold {
                return None;
            }
        }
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
    mut env: JNIEnv<'_>,
    _class: JClass,
    trusted_board: JString,
    primary_board: JString,
    secondary_board: JString,
    square_confidences: JFloatArray,
    overall_confidence: jfloat,
    secondary_score: jfloat,
    black_orientation: jboolean,
) -> jstring {
    let trusted: String = match env.get_string(&trusted_board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let primary: String = match env.get_string(&primary_board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let secondary: String = match env.get_string(&secondary_board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    if env.get_array_length(&square_confidences).unwrap_or(-1) != 64 {
        return std::ptr::null_mut();
    }
    let mut confidences = [0.0f32; 64];
    if env.get_float_array_region(&square_confidences, 0, &mut confidences).is_err() {
        return std::ptr::null_mut();
    }
    let second = if secondary.is_empty() { None } else { Some(secondary.as_bytes()) };
    let result = fuse(
        trusted.as_bytes(),
        primary.as_bytes(),
        second,
        &confidences,
        overall_confidence,
        secondary_score,
        black_orientation == JNI_TRUE,
    ).unwrap_or_default();
    env.new_string(result).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn board() -> Vec<u8> {
        b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr".to_vec()
    }

    #[test]
    fn agrees_only_when_both_recognizers_match_each_square() {
        let trusted = board();
        let mut moved = trusted.clone();
        moved[12] = b'.';
        moved[28] = b'P';
        let confidence = [0.9f32; 64];
        assert_eq!(
            fuse(&trusted, &moved, Some(&moved), &confidence, 0.95, 1.2, false).as_deref(),
            std::str::from_utf8(&moved).ok()
        );
    }

    #[test]
    fn disagreement_is_unknown_not_a_piece_vote() {
        let trusted = board();
        let primary = trusted.clone();
        let mut secondary = trusted.clone();
        secondary[0] = b'.';
        let confidence = [0.99f32; 64];
        assert!(fuse(&trusted, &primary, Some(&secondary), &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn low_confidence_changed_square_is_rejected() {
        let trusted = board();
        let mut moved = trusted.clone();
        moved[12] = b'.';
        moved[28] = b'P';
        let mut confidence = [0.99f32; 64];
        confidence[52] = 0.4;
        assert!(fuse(&trusted, &moved, Some(&moved), &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn primary_only_requires_stronger_changed_square_confidence() {
        let trusted = board();
        let mut moved = trusted.clone();
        moved[12] = b'.';
        moved[28] = b'P';
        let mut confidence = [0.99f32; 64];
        confidence[52] = 0.90;
        assert!(fuse(&trusted, &moved, None, &confidence, 0.99, 0.0, false).is_none());
    }

    #[test]
    fn malformed_or_unknown_board_is_rejected() {
        let trusted = board();
        let mut primary = trusted.clone();
        primary[0] = b'?';
        let confidence = [0.99f32; 64];
        assert!(fuse(&trusted, &primary, None, &confidence, 0.99, 0.0, false).is_none());
    }
}
