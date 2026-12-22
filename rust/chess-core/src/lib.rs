use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jchar, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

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
}
