use super::position::{Position, format_path, infer_side_to_move};

#[derive(Clone, Copy, Debug)]
pub struct FrameTicket {
    pub request_generation: u64,
    pub session_epoch: u64,
    pub frame_sequence: u64,
    pub timestamp_ms: u64,
    pub force_sync: bool,
}

#[derive(Clone, Debug, Default)]
pub struct StateSnapshot {
    pub session_epoch: u64,
    pub capture_generation: u64,
    pub board_generation: u64,
    pub latest_frame_sequence: u64,
    pub latest_timestamp_ms: u64,
    pub last_accepted_frame_sequence: u64,
    pub position: Option<Position>,
    pub orientation: String,
    pub board_left: i32,
    pub board_top: i32,
    pub board_size: i32,
    pub confidence: f32,
    pub disputed_since_ms: u64,
    pub last_nudge_ms: u64,
    pub rejected_frames: u64,
    pub recognition_frames: u64,
    pub sync_pending: bool,
    pub unchanged_trusted_streak: u8,
    pub last_trusted_confirmation_sequence: u64,
    pub disputed_squares: Vec<usize>,
    pub force_candidate_board: Option<[u8; 64]>,
    pub force_candidate_count: u8,
    pub force_candidate_last_sequence: u64,
}

#[derive(Clone, Debug)]
pub struct FrameDecision {
    pub status: &'static str,
    pub generation: u64,
    pub frame_sequence: u64,
    pub fen: String,
    pub board_fen: String,
    pub orientation: String,
    pub left: i32,
    pub top: i32,
    pub size: i32,
    pub confidence: f32,
    pub changed_squares: Vec<usize>,
    pub moves: Vec<String>,
    pub request_sync: bool,
    pub request_nudge: bool,
    pub diagnostics: String,
}

#[derive(Default)]
pub struct StateOwner {
    pub snapshot: StateSnapshot,
}

impl StateOwner {
    pub fn reset(&mut self) {
        let epoch = self.snapshot.session_epoch.wrapping_add(1).max(1);
        self.snapshot = StateSnapshot { session_epoch: epoch, ..StateSnapshot::default() };
    }

    pub fn begin_frame(&mut self, sequence: u64, timestamp_ms: u64, force_sync: bool) -> Option<FrameTicket> {
        if sequence == 0 || sequence <= self.snapshot.latest_frame_sequence { return None; }
        self.snapshot.latest_frame_sequence = sequence;
        self.snapshot.latest_timestamp_ms = timestamp_ms;
        self.snapshot.capture_generation = self.snapshot.capture_generation.wrapping_add(1).max(1);
        if force_sync { self.snapshot.sync_pending = true; }
        Some(FrameTicket {
            request_generation: self.snapshot.capture_generation,
            session_epoch: self.snapshot.session_epoch,
            frame_sequence: sequence,
            timestamp_ms,
            force_sync
        })
    }

    pub fn reject_stale(&self, ticket: FrameTicket) -> bool {
        ticket.session_epoch != self.snapshot.session_epoch ||
            ticket.request_generation != self.snapshot.capture_generation ||
            ticket.frame_sequence != self.snapshot.latest_frame_sequence
    }

    pub fn apply_observation(
        &mut self,
        ticket: FrameTicket,
        observation: Option<super::vision::VisionObservation>
    ) -> FrameDecision {
        if self.reject_stale(ticket) {
            self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
            return self.decision("STALE", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
        }
        self.snapshot.recognition_frames = self.snapshot.recognition_frames.saturating_add(1);
        let Some(obs) = observation else {
            self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
            let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
            return self.decision("NO_BOARD", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
        };

        self.snapshot.board_left = obs.left;
        self.snapshot.board_top = obs.top;
        self.snapshot.board_size = obs.size;
        self.snapshot.orientation = obs.orientation.clone();
        self.snapshot.confidence = obs.overall_confidence;

        if !obs.overall_confidence.is_finite() || obs.overall_confidence < 0.78 {
            self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
            let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
            return self.decision("LOW_CONFIDENCE", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
        }

        if self.snapshot.position.is_none() {
            if obs.overall_confidence < 0.88 || !position_is_plausible(&obs.board) {
                self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
                let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                return self.decision("DISPUTED", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
            }
            let side = infer_side_to_move(&obs.board);
            let Some(position) = Position::from_board(obs.board, side) else {
                let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                return self.decision("DISPUTED", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
            };
            self.accept(ticket.frame_sequence, position);
            return self.decision("ACCEPTED_SYNC", ticket.frame_sequence, (0..64).collect(), Vec::new(), false, false);
        }

        let trusted = self.snapshot.position.as_ref().unwrap().clone();
        if trusted.board == obs.board {
            self.snapshot.last_accepted_frame_sequence = ticket.frame_sequence;
            self.snapshot.force_candidate_board = None;
            self.snapshot.force_candidate_count = 0;
            if self.snapshot.disputed_since_ms == 0 {
                self.snapshot.sync_pending = false;
                self.snapshot.unchanged_trusted_streak = 0;
                if ticket.force_sync {
                    return self.decision("RECOVERED_UNCHANGED", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
                }
                return self.decision("UNCHANGED", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
            }
            let disputed_confidence_ok = if self.snapshot.disputed_squares.is_empty() {
                obs.overall_confidence >= 0.86
            } else {
                self.snapshot.disputed_squares.iter()
                    .all(|sq| *sq < 64 && obs.square_confidences[*sq] >= 0.80)
            };
            if disputed_confidence_ok &&
                ticket.frame_sequence > self.snapshot.last_trusted_confirmation_sequence {
                self.snapshot.unchanged_trusted_streak =
                    self.snapshot.unchanged_trusted_streak.saturating_add(1);
                self.snapshot.last_trusted_confirmation_sequence = ticket.frame_sequence;
            } else {
                self.snapshot.unchanged_trusted_streak = 0;
            }
            if self.snapshot.unchanged_trusted_streak >= 2 && obs.overall_confidence >= 0.86 {
                self.snapshot.disputed_since_ms = 0;
                self.snapshot.sync_pending = false;
                self.snapshot.last_nudge_ms = 0;
                self.snapshot.unchanged_trusted_streak = 0;
                self.snapshot.disputed_squares.clear();
                self.snapshot.last_accepted_frame_sequence = ticket.frame_sequence;
                return self.decision("RECOVERED_UNCHANGED", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
            }
            let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
            return self.decision("UNCHANGED_DISPUTED", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
        }

        let changed: Vec<usize> = (0..64).filter(|sq| trusted.board[*sq] != obs.board[*sq]).collect();
        if changed.is_empty() {
            let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
            return self.decision("DISPUTED", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
        }
        let min_conf = changed.iter().map(|sq| obs.square_confidences[*sq]).fold(1.0f32, f32::min);
        if !min_conf.is_finite() || min_conf < 0.93 {
            self.snapshot.disputed_squares = changed.clone();
            let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
            return self.decision("LOW_CHANGED_SQUARE_CONFIDENCE", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
        }

        let paths = crate::find_exact_paths(
            &trusted.board, trusted.white_to_move, trusted.castling, trusted.ep_square,
            &obs.board, 2
        );
        if paths.len() == 1 {
            self.snapshot.force_candidate_board = None;
            self.snapshot.force_candidate_count = 0;
            let path = &paths[0];
            let mut position = trusted;
            let mut moves = Vec::with_capacity(path.len());
            for (from, to, promotion) in path {
                let uci = super::position::move_uci(*from, *to, *promotion);
                let Some(next) = position.apply_uci(&uci) else {
                    let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                    return self.decision("DISPUTED", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
                };
                moves.push(uci);
                position = next;
            }
            if position.board != obs.board {
                let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                return self.decision("DISPUTED", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
            }
            self.accept(ticket.frame_sequence, position);
            return self.decision("ACCEPTED_MOVE", ticket.frame_sequence, changed, moves, false, false);
        }

        if ticket.force_sync && obs.overall_confidence >= 0.90 &&
            changed.iter().all(|sq| obs.square_confidences[*sq] >= 0.95) &&
            position_is_plausible(&obs.board) {
            if self.snapshot.force_candidate_board.as_ref() == Some(&obs.board) &&
                ticket.frame_sequence > self.snapshot.force_candidate_last_sequence {
                self.snapshot.force_candidate_count = self.snapshot.force_candidate_count.saturating_add(1);
            } else {
                self.snapshot.force_candidate_board = Some(obs.board);
                self.snapshot.force_candidate_count = 1;
            }
            self.snapshot.force_candidate_last_sequence = ticket.frame_sequence;
            if self.snapshot.force_candidate_count >= 3 {
                let side = infer_side_to_move(&obs.board);
                if let Some(recovered) = Position::from_recovered_board(obs.board, side) {
                    self.snapshot.force_candidate_board = None;
                    self.snapshot.force_candidate_count = 0;
                    self.accept(ticket.frame_sequence, recovered);
                    return self.decision("ACCEPTED_FORCE_RECOVERY", ticket.frame_sequence,
                        changed, Vec::new(), false, false);
                }
            }
        } else if ticket.force_sync {
            self.snapshot.force_candidate_board = None;
            self.snapshot.force_candidate_count = 0;
        }

        self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
        self.snapshot.disputed_squares = changed.clone();
        self.snapshot.unchanged_trusted_streak = 0;
        let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
        self.decision(if paths.len() > 1 { "AMBIGUOUS" } else { "DISPUTED" },
            ticket.frame_sequence, changed, Vec::new(), sync, nudge)
    }

    fn accept(&mut self, sequence: u64, position: Position) {
        self.snapshot.position = Some(position);
        self.snapshot.board_generation = self.snapshot.board_generation.wrapping_add(1).max(1);
        self.snapshot.last_accepted_frame_sequence = sequence;
        self.snapshot.disputed_since_ms = 0;
        self.snapshot.last_nudge_ms = 0;
        self.snapshot.sync_pending = false;
        self.snapshot.force_candidate_board = None;
        self.snapshot.force_candidate_count = 0;
        self.snapshot.unchanged_trusted_streak = 0;
        self.snapshot.disputed_squares.clear();
    }

    fn note_dispute(&mut self, now_ms: u64) -> (bool, bool) {
        if self.snapshot.disputed_since_ms == 0 { self.snapshot.disputed_since_ms = now_ms.max(1); }
        let age = now_ms.saturating_sub(self.snapshot.disputed_since_ms);
        let nudge = self.snapshot.last_nudge_ms == 0 ||
            now_ms.saturating_sub(self.snapshot.last_nudge_ms) >= 120;
        if nudge { self.snapshot.last_nudge_ms = now_ms.max(1); }
        // A disagreement never blocks live recognition: after 900 ms escalate to a
        // full re-detection request while preserving the last trusted board and arrows.
        let sync = age >= 900;
        if sync { self.snapshot.sync_pending = true; }
        (sync, nudge)
    }

    fn decision(
        &self, status: &'static str, sequence: u64,
        changed: Vec<usize>, moves: Vec<String>, request_sync: bool, request_nudge: bool
    ) -> FrameDecision {
        let position = self.snapshot.position.as_ref();
        let fen = position.map(Position::fen).unwrap_or_default();
        let board_fen = position.map(Position::placement).unwrap_or_default();
        let diagnostics = format!(
            "frame={} gen={} boardGen={} scans={} rejected={} confidence={:.0}%{}",
            sequence, self.snapshot.capture_generation, self.snapshot.board_generation,
            self.snapshot.recognition_frames, self.snapshot.rejected_frames,
            self.snapshot.confidence * 100.0,
            if self.snapshot.disputed_since_ms > 0 { " disputed" } else { "" }
        );
        FrameDecision {
            status, generation: self.snapshot.board_generation, frame_sequence: sequence,
            fen, board_fen, orientation: self.snapshot.orientation.clone(),
            left: self.snapshot.board_left, top: self.snapshot.board_top, size: self.snapshot.board_size,
            confidence: self.snapshot.confidence, changed_squares: changed, moves,
            request_sync, request_nudge, diagnostics
        }
    }
}

fn position_is_plausible(board: &[u8; 64]) -> bool {
    if !crate::plausible_position(board) { return false; }
    let kings = board.iter().filter(|p| **p == b'K' || **p == b'k').count();
    kings == 2
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn stale_frame_ticket_cannot_replace_a_newer_capture() {
        let mut owner = StateOwner::default();
        let old = owner.begin_frame(1, 100, false).unwrap();
        let _new = owner.begin_frame(2, 110, false).unwrap();
        assert!(owner.reject_stale(old));
    }
    #[test]
    fn repeated_disagreement_escalates_without_mutating_trusted_position() {
        let mut owner = StateOwner::default();
        owner.snapshot.disputed_since_ms = 100;
        let (sync, _) = owner.note_dispute(1_050);
        assert!(sync);
        assert!(owner.snapshot.position.is_none());
    }
}
