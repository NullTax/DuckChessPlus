use jni::objects::{JClass, JFloatArray, JIntArray, JString};
use jni::sys::{jboolean, jint, jchar, jfloatArray, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::sync::OnceLock;

fn clear_ray(board: &[u8], from: usize, to: usize) -> bool {
    let sf = (from % 8) as i32;
    let sr = (from / 8) as i32;
    let tf = (to % 8) as i32;
    let tr = (to / 8) as i32;
    let df = (tf - sf).signum();
    let dr = (tr - sr).signum();
    let (mut f, mut r) = (sf + df, sr + dr);
    while r != tr || f != tf {
        if board[(r * 8 + f) as usize] != b'.' { return false; }
        f += df;
        r += dr;
    }
    true
}

fn geometry(board: &[u8], piece: u8, from: usize, to: usize) -> bool {
    if board.len() != 64 || from >= 64 || to >= 64 || from == to { return false; }
    let sf = (from % 8) as i32;
    let sr = (from / 8) as i32;
    let tf = (to % 8) as i32;
    let tr = (to / 8) as i32;
    let dx = (tf - sf).abs();
    let dy = (tr - sr).abs();
    let white = piece.is_ascii_uppercase();
    match piece.to_ascii_lowercase() {
        b'p' => {
            if sr == 0 || sr == 7 { return false; }
            let dir = if white { 1 } else { -1 };
            let start = if white { 1 } else { 6 };
            (tr - sr == dir && dx <= 1) ||
                (sr == start && tr - sr == 2 * dir && dx == 0 && clear_ray(board, from, to))
        }
        b'n' => (dx == 1 && dy == 2) || (dx == 2 && dy == 1),
        b'b' => dx == dy && dx > 0 && clear_ray(board, from, to),
        b'r' => ((dx == 0) != (dy == 0)) && clear_ray(board, from, to),
        b'q' => ((dx == dy && dx > 0) || ((dx == 0) != (dy == 0))) && clear_ray(board, from, to),
        b'k' => {
            (dx <= 1 && dy <= 1 && dx + dy > 0) ||
            (white && ((from == 4 && (to == 2 || to == 6 || to == 7)) ||
                       (from == 7 && to == 4))) ||
            (!white && ((from == 60 && (to == 58 || to == 62 || to == 63)) ||
                        (from == 63 && to == 60)))
        }
        _ => false,
    }
}


fn plausible_position(board: &[u8]) -> bool {
    if board.len() != 64 { return false; }
    let (mut wk, mut bk, mut wk_sq, mut bk_sq) = (0usize, 0usize, 0usize, 0usize);
    let (mut wp, mut bp, mut white_total, mut black_total) = (0usize, 0usize, 0usize, 0usize);
    let (mut wn, mut wb, mut wr, mut wq) = (0usize, 0usize, 0usize, 0usize);
    let (mut bn, mut bb, mut br, mut bq) = (0usize, 0usize, 0usize, 0usize);

    for (sq, piece) in board.iter().copied().enumerate() {
        if piece == b'.' { continue; }
        if !b"PNBRQKpnbrqk".contains(&piece) { return false; }
        let white = piece.is_ascii_uppercase();
        if white { white_total += 1; } else { black_total += 1; }
        match piece {
            b'K' => { wk += 1; wk_sq = sq; }
            b'k' => { bk += 1; bk_sq = sq; }
            b'P' => { let rank = sq / 8; if rank == 0 || rank == 7 { return false; } wp += 1; }
            b'p' => { let rank = sq / 8; if rank == 0 || rank == 7 { return false; } bp += 1; }
            b'N' => wn += 1, b'B' => wb += 1, b'R' => wr += 1, b'Q' => wq += 1,
            b'n' => bn += 1, b'b' => bb += 1, b'r' => br += 1, b'q' => bq += 1,
            _ => {}
        }
    }
    if wk != 1 || bk != 1 || wp > 8 || bp > 8 || white_total > 16 || black_total > 16 { return false; }
    let white_promoted = wn.saturating_sub(2) + wb.saturating_sub(2) + wr.saturating_sub(2) + wq.saturating_sub(1);
    let black_promoted = bn.saturating_sub(2) + bb.saturating_sub(2) + br.saturating_sub(2) + bq.saturating_sub(1);
    if wp + white_promoted > 8 || bp + black_promoted > 8 { return false; }
    let rank_dist = (wk_sq / 8).abs_diff(bk_sq / 8);
    let file_dist = (wk_sq % 8).abs_diff(bk_sq % 8);
    rank_dist.max(file_dist) >= 2
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIsPlausiblePosition(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
) -> jboolean {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if plausible_position(board.as_bytes()) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeMatchesMoveGeometry(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
    piece: jchar,
    from: jint,
    to: jint,
) -> jboolean {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    let bytes = board.as_bytes();
    if bytes.len() != 64 || from < 0 || to < 0 { return JNI_FALSE; }
    if geometry(bytes, piece as u8, from as usize, to as usize) { JNI_TRUE } else { JNI_FALSE }
}


fn attack_map(board: &[u8], by_white: bool) -> u64 {
    if board.len() != 64 { return 0; }
    let mut attacks = 0u64;
    const KNIGHTS: [(i32, i32); 8] = [(-2,-1),(-2,1),(-1,-2),(-1,2),(1,-2),(1,2),(2,-1),(2,1)];
    const KING: [(i32, i32); 8] = [(-1,-1),(-1,0),(-1,1),(0,-1),(0,1),(1,-1),(1,0),(1,1)];
    const RAYS: [(i32, i32); 8] = [(-1,0),(1,0),(0,-1),(0,1),(-1,-1),(-1,1),(1,-1),(1,1)];
    for (sq, piece) in board.iter().copied().enumerate() {
        if piece == b'.' || piece.is_ascii_uppercase() != by_white { continue; }
        let rank = (sq / 8) as i32;
        let file = (sq % 8) as i32;
        match piece.to_ascii_lowercase() {
            b'p' => {
                let dr = if by_white { 1 } else { -1 };
                for df in [-1, 1] {
                    let r = rank + dr; let f = file + df;
                    if (0..8).contains(&r) && (0..8).contains(&f) { attacks |= 1u64 << (r * 8 + f); }
                }
            }
            b'n' | b'k' => {
                let deltas: &[(i32,i32)] = if piece.to_ascii_lowercase() == b'n' { &KNIGHTS } else { &KING };
                for (dr, df) in deltas {
                    let r = rank + dr; let f = file + df;
                    if (0..8).contains(&r) && (0..8).contains(&f) { attacks |= 1u64 << (r * 8 + f); }
                }
            }
            b'b' | b'r' | b'q' => {
                for (idx, (dr, df)) in RAYS.iter().enumerate() {
                    let diagonal = idx >= 4;
                    if piece.to_ascii_lowercase() == b'b' && !diagonal { continue; }
                    if piece.to_ascii_lowercase() == b'r' && diagonal { continue; }
                    let mut r = rank + dr; let mut f = file + df;
                    while (0..8).contains(&r) && (0..8).contains(&f) {
                        let target = (r * 8 + f) as usize;
                        attacks |= 1u64 << target;
                        if board[target] != b'.' { break; }
                        r += dr; f += df;
                    }
                }
            }
            _ => {}
        }
    }
    attacks
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAttackMap(
    mut env: JNIEnv<'_>, _class: JClass, board: JString, by_white: jboolean,
) -> jlong {
    let board: String = match env.get_string(&board) { Ok(value) => value.into(), Err(_) => return 0 };
    attack_map(board.as_bytes(), by_white == JNI_TRUE) as jlong
}


const RECOGNITION_CLASSES: &[u8; 13] = b".PNBRQKpnbrqk";
const START_MATERIAL: [(u8, usize); 5] = [(b'q', 1), (b'r', 2), (b'b', 2), (b'n', 2), (b'p', 8)];

fn class_index(piece: u8) -> Option<usize> {
    RECOGNITION_CLASSES.iter().position(|candidate| *candidate == piece)
}

fn army_counts(board: &[u8; 64], white: bool) -> [usize; 6] {
    let mut counts = [0usize; 6]; // total, pawns, knights, bishops, rooks, queens
    for piece in board.iter().copied() {
        if piece == b'.' || piece.is_ascii_uppercase() != white { continue; }
        counts[0] += 1;
        match piece.to_ascii_lowercase() {
            b'p' => counts[1] += 1,
            b'n' => counts[2] += 1,
            b'b' => counts[3] += 1,
            b'r' => counts[4] += 1,
            b'q' => counts[5] += 1,
            _ => {}
        }
    }
    counts
}

fn army_overflow(c: &[usize; 6]) -> bool {
    let promoted_excess = c[2].saturating_sub(2)
        + c[3].saturating_sub(2)
        + c[4].saturating_sub(2)
        + c[5].saturating_sub(1);
    c[0] > 16 || c[1] > 8 || c[1] + promoted_excess > 8
}

fn material_count(c: &[usize; 6], piece: u8) -> usize {
    match piece {
        b'p' => c[1],
        b'n' => c[2],
        b'b' => c[3],
        b'r' => c[4],
        b'q' => c[5],
        _ => 0,
    }
}

// Port of DuckVisionEngine's material-conservation repair. The prototype-distance matrix
// is square-major and follows RECOGNITION_CLASSES, allowing the Kotlin vision code to keep
// its existing classifier while moving the constrained candidate selection into Rust.
fn repair_material_overflow(board: &[u8], costs: &[f32]) -> Option<[u8; 64]> {
    if board.len() != 64 || costs.len() != 64 * RECOGNITION_CLASSES.len() {
        return None;
    }
    if !board.iter().all(|p| RECOGNITION_CLASSES.contains(p)) {
        return None;
    }

    let mut work = [b'.'; 64];
    work.copy_from_slice(board);

    for _ in 0..6 {
        let white_counts = army_counts(&work, true);
        let black_counts = army_counts(&work, false);
        let white_over = army_overflow(&white_counts);
        let black_over = army_overflow(&black_counts);
        if white_over == black_over {
            break; // Nothing to repair, or both armies are ambiguous.
        }

        let source_white = white_over;
        let source_counts = if source_white { white_counts } else { black_counts };
        let target_counts = if source_white { black_counts } else { white_counts };
        let can_cross = target_counts[0] < 16;

        let mut best_square: Option<usize> = None;
        let mut best_piece = b'.';
        let mut best_score = f32::MAX;

        for square in 0..64 {
            let current = work[square];
            if current == b'.'
                || current.is_ascii_uppercase() != source_white
                || current.to_ascii_lowercase() == b'k'
            {
                continue;
            }
            let current_index = class_index(current)?;
            let current_cost = costs[square * 13 + current_index];
            let back_rank = square / 8 == 0 || square / 8 == 7;

            for (lower, starting_count) in START_MATERIAL.iter().copied() {
                if lower == b'p' && back_rank {
                    continue;
                }

                if can_cross {
                    let candidate = if source_white { lower } else { lower.to_ascii_uppercase() };
                    let missing = material_count(&target_counts, lower) < starting_count;
                    let idx = class_index(candidate)?;
                    let delta = costs[square * 13 + idx] - current_cost;
                    let score = delta + if missing { 0.0 } else { 1000.0 };
                    if score.is_finite() && score < best_score {
                        best_score = score;
                        best_square = Some(square);
                        best_piece = candidate;
                    }
                }

                if source_counts[0] <= 16 && lower != current.to_ascii_lowercase() {
                    let candidate = if source_white { lower.to_ascii_uppercase() } else { lower };
                    let missing = material_count(&source_counts, lower) < starting_count;
                    if missing {
                        let idx = class_index(candidate)?;
                        let delta = costs[square * 13 + idx] - current_cost;
                        if delta.is_finite() && delta < best_score {
                            best_score = delta;
                            best_square = Some(square);
                            best_piece = candidate;
                        }
                    }
                }
            }
        }

        match best_square {
            Some(square) => work[square] = best_piece,
            None => break,
        }
    }

    Some(work)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAnalyzePosition(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
) -> jlongArray {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let bytes = board.as_bytes();
    if bytes.len() != 64 {
        return std::ptr::null_mut();
    }

    // One JNI crossing now supplies both attack maps and the structural recognition verdict.
    let values = [
        attack_map(bytes, true) as jlong,
        attack_map(bytes, false) as jlong,
        if plausible_position(bytes) { 1 } else { 0 },
    ];
    let output = match env.new_long_array(values.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_long_array_region(&output, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRepairMaterialOverflow(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
    costs: JFloatArray,
) -> jstring {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let expected_len = 64 * RECOGNITION_CLASSES.len();
    if board.as_bytes().len() != 64 || env.get_array_length(&costs).unwrap_or(-1) as usize != expected_len {
        return std::ptr::null_mut();
    }

    let mut raw_costs = vec![0.0f32; expected_len];
    if env.get_float_array_region(&costs, 0, &mut raw_costs).is_err() {
        return std::ptr::null_mut();
    }
    let repaired = match repair_material_overflow(board.as_bytes(), &raw_costs) {
        Some(value) => value,
        None => return std::ptr::null_mut(),
    };
    match std::str::from_utf8(&repaired) {
        Ok(value) => match env.new_string(value) {
            Ok(output) => output.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        Err(_) => std::ptr::null_mut(),
    }
}


const LAB_F_LUT_SIZE: usize = 4096;

static SRGB_TO_LINEAR_LUT: OnceLock<[f32; 256]> = OnceLock::new();
static LAB_F_LUT: OnceLock<[f32; LAB_F_LUT_SIZE + 1]> = OnceLock::new();

fn srgb_to_linear(channel: u8) -> f32 {
    // Initialize once, then use the same 256-entry sRGB transfer lookup as Kotlin.
    SRGB_TO_LINEAR_LUT.get_or_init(|| {
        std::array::from_fn(|index| {
            let value = index as f64 / 255.0;
            if value <= 0.04045 { (value / 12.92) as f32 }
            else { (((value + 0.055) / 1.055).powf(2.4)) as f32 }
        })
    })[channel as usize]
}

fn lab_curve(value: f32) -> f32 {
    if value <= 0.0 { return 16.0 / 116.0; }
    if value >= 1.0 { return value.cbrt(); }

    // Match CieLabConverter.F_LUT: floor(value * 4096), then use the cached LUT entry.
    let index = ((value * LAB_F_LUT_SIZE as f32) as usize).min(LAB_F_LUT_SIZE);
    LAB_F_LUT.get_or_init(|| {
        std::array::from_fn(|i| {
            let t = i as f64 / LAB_F_LUT_SIZE as f64;
            if t > 0.008856 { t.cbrt() as f32 }
            else { (7.787 * t + 16.0 / 116.0) as f32 }
        })
    })[index]
}

fn argb_to_lab(argb: i32) -> [f32; 3] {
    let pixel = argb as u32;
    let r = srgb_to_linear(((pixel >> 16) & 0xff) as u8);
    let g = srgb_to_linear(((pixel >> 8) & 0xff) as u8);
    let b = srgb_to_linear((pixel & 0xff) as u8);

    // Match CieLabConverter's D65 sRGB -> XYZ normalization and OpenCV-compatible scaling.
    let x = (0.412453 * r + 0.357580 * g + 0.180423 * b) / 0.950456;
    let y = 0.212671 * r + 0.715160 * g + 0.072169 * b;
    let z = (0.019334 * r + 0.119193 * g + 0.950227 * b) / 1.088754;
    let fx = lab_curve(x);
    let fy = lab_curve(y);
    let fz = lab_curve(z);
    let l_star = if y > 0.008856 { 116.0 * fy - 16.0 } else { 903.3 * y };
    let a_star = 500.0 * (fx - fy);
    let b_star = 200.0 * (fy - fz);
    [
        (l_star * 2.55).clamp(0.0, 255.0),
        (a_star + 128.0).clamp(0.0, 255.0),
        (b_star + 128.0).clamp(0.0, 255.0),
    ]
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRgbToLabBatch(
    mut env: JNIEnv<'_>,
    _class: JClass,
    pixels: JIntArray,
) -> jfloatArray {
    let count = match env.get_array_length(&pixels) {
        Ok(value) if value > 0 => value as usize,
        _ => return std::ptr::null_mut(),
    };
    let mut raw = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut raw).is_err() {
        return std::ptr::null_mut();
    }

    let mut labs = vec![0.0f32; count * 3];
    for (index, pixel) in raw.into_iter().enumerate() {
        let lab = argb_to_lab(pixel);
        let offset = index * 3;
        labs[offset] = lab[0];
        labs[offset + 1] = lab[1];
        labs[offset + 2] = lab[2];
    }

    let output = match env.new_float_array(labs.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &labs).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn knight_is_l_shape_only() {
        let mut board = [b'.'; 64];
        board[1] = b'N';
        assert!(geometry(&board, b'N', 1, 18));
        assert!(!geometry(&board, b'N', 1, 17));
    }
    #[test]
    fn validates_plausible_starting_position() {
        let board = b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert!(plausible_position(board));
    }
    #[test]
    fn rejects_missing_king_and_adjacent_kings() {
        let mut missing = [b'.'; 64];
        missing[4] = b'K';
        assert!(!plausible_position(&missing));
        let mut adjacent = [b'.'; 64];
        adjacent[4] = b'K';
        adjacent[12] = b'k';
        assert!(!plausible_position(&adjacent));
    }

    #[test]
    fn attack_map_covers_pawns_knights_kings_and_slider_blockers() {
        let mut board = [b'.'; 64];
        board[0] = b'K';
        board[8] = b'P';
        board[18] = b'N';
        board[24] = b'R';
        board[32] = b'p';
        let map = attack_map(&board, true);
        assert_ne!(map & (1u64 << 17), 0);
        assert_ne!(map & (1u64 << 1), 0);
        assert_ne!(map & (1u64 << 33), 0);
        assert_ne!(map & (1u64 << 32), 0);
        assert_eq!(map & (1u64 << 40), 0);
    }

    #[test]
    fn sliders_cannot_jump_pieces() {
        let mut board = [b'.'; 64];
        board[0] = b'B';
        board[9] = b'P';
        assert!(!geometry(&board, b'B', 0, 18));
    }

    #[test]
    fn fused_position_analysis_matches_individual_maps() {
        let mut board = [b'.'; 64];
        board[4] = b'K';
        board[60] = b'k';
        board[8] = b'P';
        board[48] = b'p';
        let white = attack_map(&board, true);
        let black = attack_map(&board, false);
        assert_ne!(white, black);
        assert!(plausible_position(&board));
    }

    #[test]
    fn lab_conversion_has_expected_neutral_and_primary_ranges() {
        let black = argb_to_lab(0xff000000u32 as i32);
        let white = argb_to_lab(0xffffffffu32 as i32);
        let red = argb_to_lab(0xffff0000u32 as i32);
        assert!(black[0] < 1.0 && (black[1] - 128.0).abs() < 1.0 && (black[2] - 128.0).abs() < 1.0);
        assert!(white[0] > 254.0 && (white[1] - 128.0).abs() < 1.0 && (white[2] - 128.0).abs() < 1.0);
        assert!(red[0] > 120.0 && red[1] > 170.0 && red[2] > 150.0);
    }

    #[test]
    fn repairs_misread_black_queen_as_white_bishop() {
        let board = b"RNBQKBNRPPPPPPPP................................pppppppprnbBkbnr";
        assert_eq!(board.len(), 64);
        let mut costs = vec![0.30f32; 64 * 13];
        for (sq, piece) in board.iter().copied().enumerate() {
            let idx = class_index(piece).unwrap();
            costs[sq * 13 + idx] = 0.02;
        }
        let d8 = 59usize;
        costs[d8 * 13 + class_index(b'B').unwrap()] = 0.050;
        costs[d8 * 13 + class_index(b'q').unwrap()] = 0.056;

        let repaired = repair_material_overflow(board, &costs).unwrap();
        assert_eq!(repaired[d8], b'q');
        assert_eq!(repaired.iter().filter(|p| p.is_ascii_uppercase()).count(), 16);
        assert_eq!(repaired.iter().filter(|p| p.is_ascii_lowercase()).count(), 16);
    }
}
