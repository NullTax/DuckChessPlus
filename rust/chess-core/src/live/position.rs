use std::fmt::Write;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Position {
    pub board: [u8; 64], // a1..h8
    pub white_to_move: bool,
    pub castling: i32,
    pub ep_square: i32,
    pub halfmove: i32,
    pub fullmove: i32,
}

impl Position {
    pub fn parse(fen: &str) -> Option<Self> {
        let mut parts = fen.split_whitespace();
        let placement = parts.next()?;
        let active = parts.next().unwrap_or("w");
        let castling = parts.next().unwrap_or("-");
        let ep = parts.next().unwrap_or("-");
        let halfmove = parts.next().unwrap_or("0").parse::<i32>().ok()?;
        let fullmove = parts.next().unwrap_or("1").parse::<i32>().ok()?;
        let mut board = [b'.'; 64];
        let rows: Vec<&str> = placement.split('/').collect();
        if rows.len() != 8 { return None; }
        for (fen_row, row) in rows.iter().enumerate() {
            let mut file = 0usize;
            for token in row.bytes() {
                if token.is_ascii_digit() {
                    file = file.checked_add((token - b'0') as usize)?;
                } else if b"PNBRQKpnbrqk".contains(&token) {
                    if file >= 8 { return None; }
                    let rank = 7 - fen_row;
                    board[rank * 8 + file] = token;
                    file += 1;
                } else { return None; }
            }
            if file != 8 { return None; }
        }
        let mut rights = 0;
        if castling.contains('K') { rights |= 1; }
        if castling.contains('Q') { rights |= 2; }
        if castling.contains('k') { rights |= 4; }
        if castling.contains('q') { rights |= 8; }
        let ep_square = parse_square(ep).unwrap_or(-1);
        let position = Self {
            board, white_to_move: active == "w", castling: rights, ep_square,
            halfmove: halfmove.clamp(0, 1000), fullmove: fullmove.clamp(1, 10000)
        };
        if !position.is_sane() { return None; }
        Some(position)
    }

    pub fn from_board(board: [u8; 64], white_to_move: bool) -> Option<Self> {
        let mut castling = 0;
        if board[4] == b'K' && board[7] == b'R' { castling |= 1; }
        if board[4] == b'K' && board[0] == b'R' { castling |= 2; }
        if board[60] == b'k' && board[63] == b'r' { castling |= 4; }
        if board[60] == b'k' && board[56] == b'r' { castling |= 8; }
        let p = Self { board, white_to_move, castling, ep_square: -1, halfmove: 0, fullmove: 1 };
        p.is_sane().then_some(p)
    }

    /// Recovery constructor used only after repeated high-confidence Force Sync frames.
    /// Unknown castling/en-passant history is cleared conservatively rather than inferred
    /// from piece placement, which could incorrectly restore castling rights.
    pub fn from_recovered_board(board: [u8; 64], white_to_move: bool) -> Option<Self> {
        let p = Self {
            board,
            white_to_move,
            castling: 0,
            ep_square: -1,
            halfmove: 0,
            fullmove: 1,
        };
        p.is_sane().then_some(p)
    }

    pub fn is_sane(&self) -> bool {
        if !self.board.iter().all(|p| b".PNBRQKpnbrqk".contains(p)) { return false; }
        if self.board.iter().filter(|p| **p == b'K').count() != 1 ||
            self.board.iter().filter(|p| **p == b'k').count() != 1 { return false; }
        let pawns_w = self.board.iter().filter(|p| **p == b'P').count();
        let pawns_b = self.board.iter().filter(|p| **p == b'p').count();
        if pawns_w > 8 || pawns_b > 8 { return false; }
        if self.board[..8].iter().chain(self.board[56..].iter()).any(|p| *p == b'P' || *p == b'p') {
            return false;
        }
        true
    }

    pub fn placement(&self) -> String {
        let mut out = String::with_capacity(72);
        for fen_row in (0..8).rev() {
            if fen_row != 7 { out.push('/'); }
            let mut empty = 0;
            for file in 0..8 {
                let piece = self.board[fen_row * 8 + file];
                if piece == b'.' { empty += 1; }
                else {
                    if empty > 0 { out.push(char::from(b'0' + empty as u8)); empty = 0; }
                    out.push(piece as char);
                }
            }
            if empty > 0 { out.push(char::from(b'0' + empty as u8)); }
        }
        out
    }

    pub fn fen(&self) -> String {
        let mut castle = String::new();
        if self.castling & 1 != 0 { castle.push('K'); }
        if self.castling & 2 != 0 { castle.push('Q'); }
        if self.castling & 4 != 0 { castle.push('k'); }
        if self.castling & 8 != 0 { castle.push('q'); }
        if castle.is_empty() { castle.push('-'); }
        let ep = square_name(self.ep_square).unwrap_or_else(|| "-".to_owned());
        format!("{} {} {} {} {} {}", self.placement(),
            if self.white_to_move { "w" } else { "b" },
            castle, ep, self.halfmove, self.fullmove)
    }

    pub fn legal_uci(&self) -> Vec<String> {
        crate::legal_moves(&self.board, self.white_to_move, self.castling, self.ep_square)
            .into_iter().map(|m| move_uci(m.0, m.1, m.2)).collect()
    }

    pub fn apply_uci(&self, uci: &str) -> Option<Self> {
        if uci.len() != 4 && uci.len() != 5 { return None; }
        let from = parse_square(&uci[0..2])?;
        let to = parse_square(&uci[2..4])?;
        let promotion = if uci.len() == 5 {
            let p = uci.as_bytes()[4].to_ascii_lowercase();
            if !b"qrbn".contains(&p) { return None; }
            p
        } else { 0 };
        if !crate::legal_moves(&self.board, self.white_to_move, self.castling, self.ep_square)
            .iter().any(|m| m.0 == from as usize && m.1 == to as usize && m.2 == promotion) {
            return None;
        }
        let (board, white_to_move, castling, ep_square, halfmove, fullmove) =
            crate::apply_position_move(&self.board, self.white_to_move, self.castling,
                self.ep_square, self.halfmove, self.fullmove,
                from as usize, to as usize, promotion)?;
        Some(Self { board, white_to_move, castling, ep_square, halfmove, fullmove })
    }

    pub fn is_terminal(&self) -> bool {
        crate::legal_moves(&self.board, self.white_to_move, self.castling, self.ep_square).is_empty()
    }
}

pub fn parse_square(s: &str) -> Option<i32> {
    let b = s.as_bytes();
    if b.len() != 2 || !(b'a'..=b'h').contains(&b[0]) || !(b'1'..=b'8').contains(&b[1]) {
        return None;
    }
    Some(((b[1] - b'1') as i32) * 8 + (b[0] - b'a') as i32)
}

pub fn square_name(square: i32) -> Option<String> {
    if !(0..64).contains(&square) { return None; }
    let file = (b'a' + (square as usize % 8) as u8) as char;
    let rank = (b'1' + (square as usize / 8) as u8) as char;
    Some(format!("{file}{rank}"))
}

pub fn move_uci(from: usize, to: usize, promotion: u8) -> String {
    let mut out = format!("{}{}", square_name(from as i32).unwrap_or_default(),
        square_name(to as i32).unwrap_or_default());
    if promotion != 0 { out.push(promotion as char); }
    out
}

pub fn infer_side_to_move(board: &[u8; 64]) -> bool {
    let white_attacks = crate::attack_map(board, true);
    let black_attacks = crate::attack_map(board, false);
    let white_king = board.iter().position(|p| *p == b'K');
    let black_king = board.iter().position(|p| *p == b'k');
    let white_in_check = white_king.map(|sq| black_attacks & (1u64 << sq) != 0).unwrap_or(false);
    let black_in_check = black_king.map(|sq| white_attacks & (1u64 << sq) != 0).unwrap_or(false);
    if white_in_check && !black_in_check { true }
    else if black_in_check && !white_in_check { false }
    else { true }
}

pub fn format_path(path: &[(usize, usize, u8)]) -> Vec<String> {
    path.iter().map(|(from, to, promo)| move_uci(*from, *to, *promo)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn fen_roundtrip_start_position() {
        let fen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        assert_eq!(Position::parse(fen).unwrap().fen(), fen);
    }
    #[test] fn coordinates_follow_a1_zero_convention() {
        assert_eq!(parse_square("a1"), Some(0));
        assert_eq!(parse_square("h8"), Some(63));
        assert_eq!(square_name(60).as_deref(), Some("e8"));
    }
}
