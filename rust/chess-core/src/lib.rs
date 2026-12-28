            use super::*;
            #[test] fn rejects_non_bot_target_and_accepts_rated_computer_context() {
                assert!(!bot_target_allowed("com.chess", "Playing against Jerald"));
                assert!(bot_target_allowed("com.chess", "Computer (1800)"));
                assert!(!bot_target_allowed("example.browser", "computer opponent"));
            }
        }
        
    }

    pub mod engine {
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

            /// Returns None when this exact position already owns the active search.
            /// The Android Stockfish adapter can therefore be called on every accepted
            /// board frame without restarting an unchanged search.
            pub fn begin_if_changed(&mut self, board_generation: u64, fen: &str) -> Option<EngineRequest> {
                if self.current.as_ref().is_some_and(|current|
                    current.board_generation == board_generation && current.fen == fen) {
                    return None;
                }
                Some(self.begin(board_generation, fen))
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
        
        static STOCKFISH_ENGINE_COORDINATORS: OnceLock<Mutex<HashMap<i64, EngineCoordinator>>> = OnceLock::new();

        fn stockfish_engine_coordinators() -> &'static Mutex<HashMap<i64, EngineCoordinator>> {
            STOCKFISH_ENGINE_COORDINATORS.get_or_init(|| Mutex::new(HashMap::new()))
        }

        pub fn begin_stockfish_request(session_id:i64,fen:&str)->Option<u64> {
            if session_id<=0 || fen.is_empty() || fen.len()>160 {return None;}
            let mut states=stockfish_engine_coordinators().lock().ok()?;
            let request=states.entry(session_id).or_default().begin(1,fen);
            if states.len()>256 {
                if let Some(oldest)=states.keys().copied().filter(|id|*id!=session_id).min() {
                    states.remove(&oldest);
                }
            }
            Some(request.request_generation)
        }

        pub fn is_current_stockfish_request(session_id:i64,request_generation:u64)->Option<bool> {
            if session_id<=0 || request_generation==0 {return Some(false);}
            let states=stockfish_engine_coordinators().lock().ok()?;
            Some(states.get(&session_id).and_then(|state|state.current.as_ref())
                .is_some_and(|request|request.request_generation==request_generation))
        }

        pub fn invalidate_stockfish_request(session_id:i64)->Option<u64> {
            if session_id<=0 {return None;}
            let mut states=stockfish_engine_coordinators().lock().ok()?;
            let state=states.entry(session_id).or_default();
            state.invalidate();
            Some(state.next_request_generation)
        }

        /// Select only legal and unique UCI moves; retain previous legal suggestions
        /// only while the current engine request has not produced a usable PV.
        pub fn select_suggestions(
            position: &super::position::Position,
            is_player_turn: bool,
            fresh: &[String],
            previous: &[String],
            limit: usize,
        ) -> Vec<String> {
            if !is_player_turn { return Vec::new(); }
            let legal = position.legal_uci();
            let cap = limit.clamp(1, 6);
            let select = |source: &[String]| {
                let mut selected: Vec<String> = Vec::with_capacity(cap);
                for candidate in source {
                    if legal.iter().any(|move_uci| move_uci == candidate) &&
                        !selected.iter().any(|existing| existing == candidate) {
                        selected.push(candidate.clone());
                        if selected.len() >= cap { break; }
                    }
                }
                selected
            };
            let mut selected = select(fresh);
            if selected.len() < cap {
                for candidate in select(previous) {
                    if !selected.iter().any(|existing| existing == &candidate) {
                        selected.push(candidate);
                        if selected.len() >= cap { break; }