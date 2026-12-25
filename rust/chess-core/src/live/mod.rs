pub mod arrows;
pub mod autoplay;
pub mod engine;
pub mod jni;
pub mod position;
pub mod scheduler;
pub mod state;
pub mod vision;

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

use arrows::ArrowPublisher;
use autoplay::AutoPlayGate;
use engine::EngineCoordinator;
use scheduler::{LatestOnlyVerifier, LiveScheduler, ReconciliationWatchdog};
use state::StateOwner;

pub struct LivePipeline {
    pub state: StateOwner,
    pub scheduler: LiveScheduler,
    pub watchdog: ReconciliationWatchdog,
    pub verifier: LatestOnlyVerifier,
    pub engine: EngineCoordinator,
    pub arrows: ArrowPublisher,
    pub auto_play: AutoPlayGate,
}

impl Default for LivePipeline {
    fn default() -> Self {
        Self {
            state: StateOwner::default(),
            scheduler: LiveScheduler::default(),
            watchdog: ReconciliationWatchdog::default(),
            verifier: LatestOnlyVerifier::default(),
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
        self.engine.invalidate();
        self.arrows = ArrowPublisher::default();
        self.auto_play.cancel();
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

pub fn remove_session(id: i64) {
    if let Some(sessions) = SESSIONS.get() {
        if let Ok(mut map) = sessions.lock() { map.remove(&id); }
    }
}
