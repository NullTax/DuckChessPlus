//! FEN generation (port of `fen_generator.py`).

/// The FEN fields other than piece placement: side to move, castling, en passant and counters.
#[derive(Clone, Debug)]
pub struct FenFields {
    /// Side to move: `"w"` (White) or `"b"` (Black).
    pub active_color: String,
    /// Castling rights (`"KQkq"`, `"Kq"`, `"-"`...).
    pub castling: String,
    /// En passant square (`"e3"`) or `"-"`.
    pub en_passant: String,
    /// Halfmoves since the last capture or pawn move.
    pub halfmove: u32,
    /// Fullmove number.
    pub fullmove: u32,
}

impl Default for FenFields {
    fn default() -> Self {
        Self { active_color: "w".into(), castling: "-".into(), en_passant: "-".into(), halfmove: 0, fullmove: 1 }
    }
}

/// Builds the piece-placement field of the FEN from the 64 squares, a8 to h1.
///
/// `None` is an empty square. Example output: `rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR`.
///
/// # Panics
///
/// If `squares` does not have exactly 64 entries.
pub fn position(squares: &[Option<char>]) -> String {
    assert_eq!(squares.len(), 64, "64 squares are required");
    let mut rows = Vec::with_capacity(8);
    for rank in squares.chunks(8) {
        let mut row = String::new();
        let mut empty = 0;
        for sq in rank {
            match sq {
                None => empty += 1,
                Some(p) => {
                    if empty > 0 {
                        row.push_str(&empty.to_string());
                        empty = 0;
                    }
                    row.push(*p);
                }
            }
        }
        if empty > 0 {
            row.push_str(&empty.to_string());
        }
        rows.push(row);
    }
    rows.join("/")
}

/// The complete FEN: placement, side to move, castling, en passant and counters.
pub fn full(squares: &[Option<char>], fields: &FenFields) -> String {
    format!(
        "{} {} {} {} {} {}",
        position(squares),
        fields.active_color,
        fields.castling,
        fields.en_passant,
        fields.halfmove,
        fields.fullmove
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn start_position() {
        let mut sq = vec![None; 64];
        for (i, p) in "rnbqkbnr".chars().enumerate() {
            sq[i] = Some(p);
            sq[56 + i] = Some(p.to_ascii_uppercase());
            sq[8 + i] = Some('p');
            sq[48 + i] = Some('P');
        }
        assert_eq!(full(&sq, &FenFields::default()), "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1");
    }
}
