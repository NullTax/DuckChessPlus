use super::position::Position;

#[derive(Clone, Debug)]
pub struct PendingAutoPlay {
    pub board_generation: u64,
    pub fen: String,
    pub move_uci: String,
    pub deadline_ms: u64,
    pub package_name: String,
}

#[derive(Default)]
pub struct AutoPlayGate {
    pub pending: Option<PendingAutoPlay>,
}

pub fn bot_target_allowed(package_name: &str, visible_text: &str) -> bool {
    let package = package_name.trim().to_ascii_lowercase();
    if !matches!(package.as_str(), "com.duckchess.plus" | "com.duckchess.plus.debug" |
        "com.chess" | "org.lichess.mobileapp") { return false; }
    let text = visible_text.to_ascii_lowercase();
    text.contains("computer opponent") || text.contains("bot opponent") ||
        text.contains("playing against computer") || text.contains("playing against a computer") ||
        text.contains("playing vs computer") || text.contains("playing versus computer") ||
        text.contains("playing against bot") || text.contains("playing vs bot") ||
        rated_computer_label(&text) || text.contains("opponent is a bot") ||
        text.contains("computer is your opponent")
}

fn rated_computer_label(text: &str) -> bool {
    let bytes = text.as_bytes();
    let needle = b"computer";
    let mut cursor = 0;
    while cursor + needle.len() <= bytes.len() {
        if bytes[cursor..].starts_with(needle) {
            let rest = &text[cursor + needle.len()..];
            let trimmed = rest.trim_start();
            if let Some(after_open) = trimmed.strip_prefix('(') {
                let digits: String = after_open.chars().take_while(|c| c.is_ascii_digit()).collect();
                if digits.len() >= 3 && digits.len() <= 4 && after_open[digits.len()..].starts_with(')') {
                    return true;
                }
            }
        }
        cursor += 1;
    }
    false
}

impl AutoPlayGate {
    pub fn schedule(&mut self, position: &Position, board_generation: u64, move_uci: &str,
        package_name: &str, visible_text: &str, now_ms: u64, countdown_ms: u64) -> bool {
        if !bot_target_allowed(package_name, visible_text) ||
            !position.legal_uci().iter().any(|candidate| candidate == move_uci) {
            self.pending = None;
            return false;
        }
        self.pending = Some(PendingAutoPlay {
            board_generation, fen: position.fen(), move_uci: move_uci.to_owned(),
            deadline_ms: now_ms.saturating_add(countdown_ms), package_name: package_name.to_owned()
        });
        true
    }

    pub fn can_dispatch(&self, position: &Position, board_generation: u64,
        package_name: &str, visible_text: &str, now_ms: u64) -> bool {
        let Some(pending) = &self.pending else { return false; };
        pending.board_generation == board_generation &&
            pending.fen == position.fen() &&
            pending.package_name == package_name &&
            now_ms >= pending.deadline_ms &&
            bot_target_allowed(package_name, visible_text) &&
            position.legal_uci().iter().any(|m| m == &pending.move_uci)
    }

    pub fn validate_each_tap(&mut self, position: &Position, board_generation: u64,
        expected_generation: u64, expected_fen: &str, move_uci: &str) -> bool {
        let ok = board_generation == expected_generation && position.fen() == expected_fen &&
            position.legal_uci().iter().any(|m| m == move_uci);
        if !ok { self.pending = None; }
        ok
    }

    pub fn cancel(&mut self) { self.pending = None; }
}

pub fn tap_points(
    move_uci: &str, left: f32, top: f32, size: f32,
    screen_width: f32, screen_height: f32, orientation_black: bool
) -> Option<[f32; 4]> {
    if move_uci.len() < 4 || !left.is_finite() || !top.is_finite() ||
        !size.is_finite() || size < 120.0 || screen_width <= 0.0 || screen_height <= 0.0 {
        return None;
    }
    let from = super::position::parse_square(&move_uci[0..2])? as usize;
    let to = super::position::parse_square(&move_uci[2..4])? as usize;
    let point = |square: usize| {
        let rank = square / 8;
        let file = square % 8;
        let (col, row) = if orientation_black { (7 - file, rank) } else { (file, 7 - rank) };
        (left + (col as f32 + 0.5) * size / 8.0,
            top + (row as f32 + 0.5) * size / 8.0)
    };
    let (x1, y1) = point(from);
    let (x2, y2) = point(to);
    if [x1,y1,x2,y2].iter().any(|v| !v.is_finite() || *v < 0.0 ||
        *v >= screen_width.max(screen_height) * 2.0) { return None; }
    Some([x1, y1, x2, y2])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn rejects_non_bot_target_and_accepts_rated_computer_context() {
        assert!(!bot_target_allowed("com.chess", "Playing against Jerald"));
        assert!(bot_target_allowed("com.chess", "Computer (1800)"));
        assert!(!bot_target_allowed("example.browser", "computer opponent"));
    }
}
