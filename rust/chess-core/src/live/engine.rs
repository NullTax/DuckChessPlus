#[derive(Clone, Debug)]
pub struct EngineRequest {
    pub request_generation: u64,
    pub board_generation: u64,
    pub fen: String,
}

#[derive(Default)]
pub struct EngineCoordinator {
    next_request_generation: u64,
    current: Option<EngineRequest>,
}

impl EngineCoordinator {
    pub fn begin(&mut self, board_generation: u64, fen: &str) -> EngineRequest {
        self.next_request_generation = self.next_request_generation.wrapping_add(1).max(1);
        let request = EngineRequest {
            request_generation: self.next_request_generation,
            board_generation,
            fen: fen.to_owned(),
        };
        self.current = Some(request.clone());
        request
    }

    pub fn accepts(&self, request_generation: u64, board_generation: u64, fen: &str,
        current_board_generation: u64, current_fen: &str) -> bool {
        self.current.as_ref().is_some_and(|r|
            r.request_generation == request_generation &&
            r.board_generation == board_generation &&
            r.board_generation == current_board_generation &&
            r.fen == fen && r.fen == current_fen)
    }

    pub fn invalidate(&mut self) {
        self.next_request_generation = self.next_request_generation.wrapping_add(1).max(1);
        self.current = None;
    }
}

#[derive(Clone, Debug)]
pub struct EngineProfile {
    pub movetime_ms: u64,
    pub multipv: usize,
    pub target_elo: Option<u16>,
    pub continuous: bool,
    pub hash_mb: usize,
}

pub fn profile(thinking_level: &str, is_player_turn: bool, configured_movetime_ms: u64,
    configured_multipv: usize, elo: Option<u16>) -> EngineProfile {
    match thinking_level {
        "fast" => EngineProfile { movetime_ms: if is_player_turn { 200 } else { 100 },
            multipv: 1, target_elo: elo, continuous: false, hash_mb: 128 },
        "maximum" => EngineProfile { movetime_ms: 30_000, multipv: 1,
            target_elo: None, continuous: true, hash_mb: 878 },
        "ultra" => EngineProfile { movetime_ms: 120_000, multipv: 1,
            target_elo: None, continuous: true, hash_mb: 878 },
        _ => EngineProfile { movetime_ms: if is_player_turn { configured_movetime_ms } else { configured_movetime_ms.min(140) },
            multipv: if is_player_turn { configured_multipv.clamp(1, 6) } else { 1 },
            target_elo: elo, continuous: false, hash_mb: 512 },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn maximum_and_ultra_keep_the_full_native_hash_budget() {
        assert_eq!(profile("maximum", true, 400, 6, Some(1600)).hash_mb, 878);
        assert_eq!(profile("ultra", true, 400, 6, Some(1600)).hash_mb, 878);
        assert!(profile("ultra", true, 400, 6, Some(1600)).continuous);
        assert_eq!(profile("ultra", true, 400, 6, Some(1600)).target_elo, None);
    }
    #[test] fn stale_engine_generations_are_rejected() {
        let mut c = EngineCoordinator::default();
        let req = c.begin(4, "a");
        let _new = c.begin(5, "b");
        assert!(!c.accepts(req.request_generation, 4, "a", 5, "b"));
    }
}
