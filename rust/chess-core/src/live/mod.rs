pub mod arrows;
pub mod autoplay;
pub mod engine;
pub mod frame_diff;
pub mod jni;
pub mod position;
pub mod scheduler;
pub mod state;
pub mod themes;
pub mod vision;

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

use arrows::ArrowPublisher;
use autoplay::AutoPlayGate;
use engine::EngineCoordinator;
use frame_diff::FrameDifferenceGate;
use scheduler::{LatestOnlyVerifier, LiveScheduler, ReconciliationWatchdog};
use state::StateOwner;
use themes::ThemeBank;
use vision::VisionObservation;

#[derive(Clone)]
pub struct PendingVerification {
    pub request_id: u64,
    pub board_generation: u64,
    pub source_frame_sequence: u64,
    pub board: [u8; 64],
}

pub struct LivePipeline {
    pub state: StateOwner,
    pub themes: Arc<Mutex<ThemeBank>>,
    pub scheduler: LiveScheduler,
    pub watchdog: ReconciliationWatchdog,
    pub verifier: LatestOnlyVerifier,
    pub frame_gate: FrameDifferenceGate,
    pub pending_verification: Option<PendingVerification>,
    pub verified_frames: u64,
    pub verification_disagreements: u64,
    pub engine: EngineCoordinator,
    pub arrows: ArrowPublisher,
    pub auto_play: AutoPlayGate,
}

impl Default for LivePipeline {
    fn default() -> Self {
        Self {
            state: StateOwner::default(),
            themes: Arc::new(Mutex::new(ThemeBank::with_builtins())),
            scheduler: LiveScheduler::default(),
            watchdog: ReconciliationWatchdog::default(),
            verifier: LatestOnlyVerifier::default(),
            frame_gate: FrameDifferenceGate::default(),
            pending_verification: None,
            verified_frames: 0,
            verification_disagreements: 0,
            engine: EngineCoordinator::default(),
            arrows: ArrowPublisher::default(),
            auto_play: AutoPlayGate::default(),
        }
    }
}

impl LivePipeline {
    pub fn reset(&mut self) {
        self.state.reset();
        self.scheduler = LiveScheduler::default();
        self.watchdog.reset();
        self.verifier.invalidate();
        self.frame_gate.reset();
        self.pending_verification = None;
        self.verified_frames = 0;
        self.verification_disagreements = 0;
        self.engine.invalidate();
        self.arrows = ArrowPublisher::default();
        self.auto_play.cancel();
    }

    /// A read-only temporal observer. It consumes the next newer frame's independently
    /// captured image result and never delays or mutates the live state owner's decision.
    pub fn observe_verification(&mut self, sequence: u64, observation: Option<&VisionObservation>) {
        let Some(pending) = self.pending_verification.clone() else { return; };
        if sequence <= pending.source_frame_sequence { return; }
        if sequence.saturating_sub(pending.source_frame_sequence) > 6 {
            self.pending_verification = None;
            self.verifier.invalidate();
            return;
        }
        let Some(obs) = observation else { return; };
        let current_generation = self.state.snapshot.board_generation;
        let accepted = self.verifier.accepts(
            pending.request_id,
            pending.board_generation,
            pending.source_frame_sequence,
            sequence,
            current_generation,
        );
        if !accepted { return; }
        if obs.overall_confidence >= 0.84 && obs.board == pending.board {
            self.verified_frames = self.verified_frames.saturating_add(1);
        } else {
            // The verifier is diagnostic/recovery-only. A fresh legal move may already
            // be present, so it never rolls the authoritative state backward.
            self.verification_disagreements = self.verification_disagreements.saturating_add(1);
        }
        self.pending_verification = None;
    }

    pub fn queue_verification(&mut self, sequence: u64) {
        let Some(position) = self.state.snapshot.position.as_ref() else {
            self.pending_verification = None;
            return;
        };
        let generation = self.state.snapshot.board_generation;
        let request_id = self.verifier.enqueue(generation, sequence);
        self.pending_verification = Some(PendingVerification {
            request_id,
            board_generation: generation,
            source_frame_sequence: sequence,
            board: position.board,
        });
    }

    pub fn invalidate_after_board_change(&mut self) {
        self.engine.invalidate();
        self.auto_play.cancel();
        self.arrows.invalidate_generation(self.state.snapshot.board_generation);
    }
}

static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Mutex<LivePipeline>>>>> = OnceLock::new();

pub fn session(id: i64) -> Option<Arc<Mutex<LivePipeline>>> {
    if id <= 0 { return None; }
    let sessions = SESSIONS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut map = sessions.lock().ok()?;
    Some(map.entry(id).or_insert_with(|| Arc::new(Mutex::new(LivePipeline::default()))).clone())
}

pub fn theme_bank(id: i64) -> Option<Arc<Mutex<ThemeBank>>> {
    let owner = session(id)?;
    let themes = owner.lock().ok()?.themes.clone();
    Some(themes)
}

pub fn remove_session(id: i64) {
    if let Some(sessions) = SESSIONS.get() {
        if let Ok(mut map) = sessions.lock() { map.remove(&id); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reset_clears_frame_gate_and_pending_verification() {
        let mut p = LivePipeline::default();
        p.pending_verification = Some(PendingVerification {
            request_id: 1, board_generation: 1, source_frame_sequence: 1, board: [b'.'; 64]
        });
        p.reset();
        assert!(p.pending_verification.is_none());
    }
}
