//! Focused live-operation policies for DuckChess+.
//!
//! This module deliberately does not own Stockfish resources, recognition scheduling,
//! or Kotlin's Android capture lifecycle. It provides small deterministic state machines
//! for board-presence gating, idle probes, overlay revision ordering, unclear-mode entry,
//! and bounded diagnostics. All clocks are supplied by the caller for testability.

use std::sync::{Mutex, OnceLock};

pub(crate) const BOARD_PRESENCE_MAX_AGE_MS: i64 = 1_200;
pub(crate) const IDLE_PROBE_INTERVAL_MS: i64 = 1_000;
pub(crate) const HUD_DRAG_SETTLE_MS: i64 = 450;
pub(crate) const UNCLEAR_WINDOW_MS: i64 = 8_000;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct BoardPresenceSnapshot {
    pub present: bool,
    pub confirmed_at_ms: i64,
    pub generation: u64,
}

impl BoardPresenceSnapshot {
    pub fn is_fresh_at(self, now_ms: i64, max_age_ms: i64) -> bool {
        self.present
            && self.confirmed_at_ms > 0
            && now_ms >= self.confirmed_at_ms
            && now_ms.saturating_sub(self.confirmed_at_ms) <= max_age_ms.max(0)
    }
}

#[derive(Debug, Default)]
struct BoardPresenceState {
    snapshot: BoardPresenceSnapshot,
}

impl BoardPresenceState {
    fn update(&mut self, present: bool, now_ms: i64) -> BoardPresenceSnapshot {
        if !present || now_ms <= 0 {
            self.snapshot.present = false;
            self.snapshot.confirmed_at_ms = 0;
            self.snapshot.generation = self.snapshot.generation.saturating_add(1);
            return self.snapshot;
        }

        if !self.snapshot.present || now_ms >= self.snapshot.confirmed_at_ms {
            self.snapshot.present = true;
            self.snapshot.confirmed_at_ms = now_ms;
            self.snapshot.generation = self.snapshot.generation.saturating_add(1);
        }
        self.snapshot
    }

    fn snapshot(&self) -> BoardPresenceSnapshot {
        self.snapshot
    }

    fn reset(&mut self) {
        self.snapshot.present = false;
        self.snapshot.confirmed_at_ms = 0;
        self.snapshot.generation = self.snapshot.generation.saturating_add(1);
    }
}

fn board_presence_state() -> &'static Mutex<BoardPresenceState> {
    static STATE: OnceLock<Mutex<BoardPresenceState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(BoardPresenceState::default()))
}

pub(crate) fn set_board_presence(present: bool, now_ms: i64) -> bool {
    let mut state = board_presence_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let was_present = state.snapshot().present;
    let next = state.update(present, now_ms);
    was_present != next.present
}

pub(crate) fn board_presence_is_fresh(now_ms: i64, max_age_ms: i64) -> bool {
    board_presence_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .snapshot()
        .is_fresh_at(now_ms, max_age_ms)
}

pub(crate) fn reset_board_presence() {
    board_presence_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .reset();
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum LiveOperatingMode {
    DeepIdle,
    BoardCandidate,
    ActiveBoard,
    HudDragPause,
    NotificationShadePause,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct LiveOperatingInputs {
    pub board_present: bool,
    pub board_confident: bool,
    pub screen_interactive: bool,
    pub keyguard_locked: bool,
    pub own_activity_visible: bool,
    pub hud_dragging: bool,
    pub notification_shade_occluding_board: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct LiveOperatingDecision {
    pub mode: LiveOperatingMode,
    pub run_board_vision: bool,
    pub allow_unclear_protection: bool,
    pub decode_frame: bool,
    pub probe_after_ms: i64,
}

pub(crate) struct LiveOperatingState {
    mode: LiveOperatingMode,
    last_probe_at_ms: i64,
    last_transition_at_ms: i64,
    transition_count: u64,
}

impl Default for LiveOperatingState {
    fn default() -> Self {
        Self {
            mode: LiveOperatingMode::DeepIdle,
            last_probe_at_ms: 0,
            last_transition_at_ms: 0,
            transition_count: 0,
        }
    }
}

impl LiveOperatingState {
    pub fn mode(&self) -> LiveOperatingMode {
        self.mode
    }

    pub fn transition_count(&self) -> u64 {
        self.transition_count
    }

    pub fn observe(&mut self, now_ms: i64, input: LiveOperatingInputs) -> LiveOperatingDecision {
        let next_mode = if !input.screen_interactive || input.keyguard_locked || input.own_activity_visible {
            LiveOperatingMode::DeepIdle
        } else if input.hud_dragging {
            LiveOperatingMode::HudDragPause
        } else if input.board_present && input.notification_shade_occluding_board {
            LiveOperatingMode::NotificationShadePause
        } else if input.board_present && input.board_confident {
            LiveOperatingMode::ActiveBoard
        } else if input.board_present {
            LiveOperatingMode::BoardCandidate
        } else {
            LiveOperatingMode::DeepIdle
        };

        if next_mode != self.mode {
            self.mode = next_mode;
            self.last_transition_at_ms = now_ms.max(0);
            self.transition_count = self.transition_count.saturating_add(1);
        }

        let active = next_mode == LiveOperatingMode::ActiveBoard;
        let decode_frame = match next_mode {
            LiveOperatingMode::ActiveBoard | LiveOperatingMode::BoardCandidate => true,
            LiveOperatingMode::DeepIdle => {
                if self.last_probe_at_ms <= 0
                    || now_ms < self.last_probe_at_ms
                    || now_ms.saturating_sub(self.last_probe_at_ms) >= IDLE_PROBE_INTERVAL_MS
                {
                    self.last_probe_at_ms = now_ms.max(1);
                    true
                } else {
                    false
                }
            }
            LiveOperatingMode::HudDragPause | LiveOperatingMode::NotificationShadePause => false,
        };

        let probe_after_ms = if decode_frame {
            0
        } else {
            IDLE_PROBE_INTERVAL_MS
                .saturating_sub(now_ms.saturating_sub(self.last_probe_at_ms))
                .clamp(80, IDLE_PROBE_INTERVAL_MS)
        };

        LiveOperatingDecision {
            mode: next_mode,
            run_board_vision: active && !input.notification_shade_occluding_board,
            allow_unclear_protection: active && !input.hud_dragging
                && !input.notification_shade_occluding_board,
            decode_frame,
            probe_after_ms,
        }
    }

    pub fn reset(&mut self, now_ms: i64) {
        self.mode = LiveOperatingMode::DeepIdle;
        self.last_probe_at_ms = 0;
        self.last_transition_at_ms = now_ms.max(0);
        self.transition_count = self.transition_count.saturating_add(1);
    }
}

fn live_operating_state() -> &'static Mutex<LiveOperatingState> {
    static STATE: OnceLock<Mutex<LiveOperatingState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(LiveOperatingState::default()))
}

pub(crate) fn idle_probe_delay_ms(now_ms: i64, board_present: bool, pending_sync: bool) -> i64 {
    let inputs = LiveOperatingInputs {
        board_present: board_present || pending_sync,
        board_confident: board_present,
        screen_interactive: true,
        keyguard_locked: false,
        own_activity_visible: false,
        hud_dragging: false,
        notification_shade_occluding_board: false,
    };
    let decision = live_operating_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .observe(now_ms, inputs);
    if decision.decode_frame { 0 } else { decision.probe_after_ms }
}

pub(crate) fn reset_live_operating_state(now_ms: i64) {
    live_operating_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .reset(now_ms);
}

fn unclear_activation_gate() -> &'static Mutex<UnclearActivationGate> {
    static GATE: OnceLock<Mutex<UnclearActivationGate>> = OnceLock::new();
    GATE.get_or_init(|| Mutex::new(UnclearActivationGate::default()))
}

pub(crate) fn start_unclear_activation_gate(now_ms: i64, board_present: bool) -> UnclearEntryDecision {
    unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .start(now_ms, board_present)
}

pub(crate) fn observe_unclear_activation_gate(
    sequence: u64,
    now_ms: i64,
    board_present: bool,
    trusted_key: &str,
    observed_key: &str,
    orientation: u8,
    confidence: f32,
    waiting_for_clear: bool,
) -> bool {
    let mut gate = unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if waiting_for_clear {
        gate.observe_clear_trusted_frame(
            sequence, board_present, observed_key, trusted_key, confidence
        )
    } else {
        gate.observe(
            sequence, now_ms, board_present, observed_key, orientation, confidence
        )
    }
}

pub(crate) fn unclear_activation_force_timeout() {
    unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .force_timeout();
}

pub(crate) fn reset_unclear_activation_gate() {
    unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .reset();
}

fn live_diagnostics() -> &'static Mutex<LiveDiagnostics> {
    static DIAGNOSTICS: OnceLock<Mutex<LiveDiagnostics>> = OnceLock::new();
    DIAGNOSTICS.get_or_init(|| Mutex::new(LiveDiagnostics::default()))
}

pub(crate) fn record_idle_probe(dropped: bool) {
    let mut diagnostics = live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    diagnostics.frame_seen();
    if dropped { diagnostics.frame_dropped_idle(); }
}

pub(crate) fn record_board_presence(present: bool) {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .board_presence_changed(present);
}

pub(crate) fn record_overlay_update(accepted: bool) {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .overlay_update(accepted);
}

pub(crate) fn record_unclear_start() {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .unclear_started();
}

pub(crate) fn record_unclear_timeout() {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .unclear_timed_out();
}

pub(crate) fn live_diagnostics_snapshot() -> LiveDiagnosticsSnapshot {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .snapshot()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct OverlayRevision {
    pub generation: u64,
    pub frame_sequence: u64,
    pub position_key: String,
    pub orientation: u8,
}

#[derive(Default)]
pub(crate) struct OverlayRevisionLedger {
    current: Option<OverlayRevision>,
    rejected_stale: u64,
    accepted: u64,
}

impl OverlayRevisionLedger {
    pub fn current(&self) -> Option<&OverlayRevision> {
        self.current.as_ref()
    }

    pub fn accepted_count(&self) -> u64 {
        self.accepted
    }

    pub fn rejected_stale_count(&self) -> u64 {
        self.rejected_stale
    }

    pub fn publish(&mut self, next: OverlayRevision) -> bool {
        if next.generation == 0 || next.frame_sequence == 0
            || next.position_key.is_empty() || next.orientation > 1
        {
            self.rejected_stale = self.rejected_stale.saturating_add(1);
            return false;
        }

        if let Some(current) = self.current.as_ref() {
            let older_generation = next.generation < current.generation;
            let older_frame = next.generation == current.generation
                && next.frame_sequence <= current.frame_sequence;
            if older_generation || older_frame {
                self.rejected_stale = self.rejected_stale.saturating_add(1);
                return false;
            }
        }

        self.current = Some(next);
        self.accepted = self.accepted.saturating_add(1);
        true
    }

    pub fn invalidate(&mut self, generation: u64) {
        if self.current.as_ref().is_some_and(|value| value.generation <= generation) {
            self.current = None;
        }
    }

    pub fn matches_position(&self, generation: u64, position_key: &str, orientation: u8) -> bool {
        self.current.as_ref().is_some_and(|current| {
            current.generation == generation
                && current.position_key == position_key
                && current.orientation == orientation
        })
    }
}

fn overlay_revision_ledger() -> &'static Mutex<OverlayRevisionLedger> {
    static LEDGER: OnceLock<Mutex<OverlayRevisionLedger>> = OnceLock::new();
    LEDGER.get_or_init(|| Mutex::new(OverlayRevisionLedger::default()))
}

pub(crate) fn accept_overlay_revision(
    generation: u64,
    frame_sequence: u64,
    position_key: &str,
    black_orientation: bool,
) -> bool {
    overlay_revision_ledger()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .publish(OverlayRevision {
            generation,
            frame_sequence,
            position_key: position_key.to_owned(),
            orientation: u8::from(black_orientation),
        })
}

pub(crate) fn overlay_revision_matches(
    generation: u64,
    frame_sequence: u64,
    position_key: &str,
    black_orientation: bool,
) -> bool {
    let ledger = overlay_revision_ledger()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    ledger.matches_position(generation, position_key, u8::from(black_orientation))
        && ledger.current().is_some_and(|current| current.frame_sequence == frame_sequence)
}

pub(crate) fn invalidate_overlay_revision(generation: u64) {
    overlay_revision_ledger()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .invalidate(generation);
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum UnclearEntryDecision {
    RejectedNoBoard,
    Started,
    AlreadyActive,
    Cooldown,
    InvalidClock,
}

#[derive(Default)]
pub(crate) struct UnclearActivationGate {
    active: bool,
    started_at_ms: i64,
    last_frame_sequence: u64,
    candidate_key: String,
    candidate_orientation: u8,
    candidate_count: u8,
    waiting_for_clear: bool,
    timed_out_count: u64,
    started_count: u64,
}

impl UnclearActivationGate {
    pub fn is_active(&self) -> bool {
        self.active
    }

    pub fn is_waiting_for_clear(&self) -> bool {
        self.waiting_for_clear
    }

    pub fn start(&mut self, now_ms: i64, board_present: bool) -> UnclearEntryDecision {
        if now_ms <= 0 {
            return UnclearEntryDecision::InvalidClock;
        }
        if !board_present {
            return UnclearEntryDecision::RejectedNoBoard;
        }
        if self.waiting_for_clear {
            return UnclearEntryDecision::Cooldown;
        }
        if self.active {
            return UnclearEntryDecision::AlreadyActive;
        }
        self.active = true;
        self.started_at_ms = now_ms;
        self.last_frame_sequence = 0;
        self.candidate_key.clear();
        self.candidate_count = 0;
        self.started_count = self.started_count.saturating_add(1);
        UnclearEntryDecision::Started
    }

    pub fn observe(
        &mut self,
        sequence: u64,
        now_ms: i64,
        board_present: bool,
        board_key: &str,
        orientation: u8,
        confidence: f32,
    ) -> bool {
        if !self.active || sequence == 0 || now_ms <= 0
            || sequence <= self.last_frame_sequence
        {
            return false;
        }
        self.last_frame_sequence = sequence;
        if !board_present || board_key.is_empty() || orientation > 1
            || !confidence.is_finite() || confidence < 0.90
        {
            self.candidate_key.clear();
            self.candidate_count = 0;
            return false;
        }
        if now_ms.saturating_sub(self.started_at_ms) >= UNCLEAR_WINDOW_MS {
            self.active = false;
            self.waiting_for_clear = true;
            self.started_at_ms = 0;
            self.candidate_key.clear();
            self.candidate_count = 0;
            self.timed_out_count = self.timed_out_count.saturating_add(1);
            return false;
        }
        if self.candidate_key == board_key && self.candidate_orientation == orientation {
            self.candidate_count = self.candidate_count.saturating_add(1);
        } else {
            self.candidate_key.clear();
            self.candidate_key.push_str(board_key);
            self.candidate_orientation = orientation;
            self.candidate_count = 1;
        }
        if self.candidate_count >= 3 {
            self.active = false;
            self.waiting_for_clear = true;
            self.started_at_ms = 0;
            self.candidate_key.clear();
            self.candidate_count = 0;
            return true;
        }
        false
    }

    pub fn observe_clear_trusted_frame(
        &mut self,
        sequence: u64,
        board_present: bool,
        board_key: &str,
        trusted_key: &str,
        confidence: f32,
    ) -> bool {
        if !self.waiting_for_clear || sequence == 0 || sequence <= self.last_frame_sequence {
            return false;
        }
        self.last_frame_sequence = sequence;
        if !board_present || board_key != trusted_key
            || !confidence.is_finite() || confidence < 0.90
        {
            self.candidate_key.clear();
            self.candidate_count = 0;
            return false;
        }
        if self.candidate_key == board_key {
            self.candidate_count = self.candidate_count.saturating_add(1);
        } else {
            self.candidate_key.clear();
            self.candidate_key.push_str(board_key);
            self.candidate_count = 1;
        }
        if self.candidate_count >= 3 {
            self.waiting_for_clear = false;
            self.candidate_key.clear();
            self.candidate_count = 0;
            true
        } else {
            false
        }
    }

    pub fn force_timeout(&mut self) {
        if !self.waiting_for_clear {
            self.timed_out_count = self.timed_out_count.saturating_add(1);
        }
        self.active = false;
        self.waiting_for_clear = true;
        self.started_at_ms = 0;
        self.candidate_key.clear();
        self.candidate_count = 0;
    }

    pub fn timed_out_count(&self) -> u64 {
        self.timed_out_count
    }

    pub fn started_count(&self) -> u64 {
        self.started_count
    }

    pub fn reset(&mut self) {
        self.active = false;
        self.waiting_for_clear = false;
        self.started_at_ms = 0;
        self.last_frame_sequence = 0;
        self.candidate_key.clear();
        self.candidate_count = 0;
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct LiveDiagnosticsSnapshot {
    pub frames_seen: u64,
    pub frames_dropped_idle: u64,
    pub board_presence_acquired: u64,
    pub board_presence_lost: u64,
    pub overlay_updates_accepted: u64,
    pub overlay_updates_rejected: u64,
    pub unclear_entries: u64,
    pub unclear_timeouts: u64,
}

#[derive(Default)]
pub(crate) struct LiveDiagnostics {
    counters: LiveDiagnosticsSnapshot,
}

impl LiveDiagnostics {
    pub fn frame_seen(&mut self) {
        self.counters.frames_seen = self.counters.frames_seen.saturating_add(1);
    }

    pub fn frame_dropped_idle(&mut self) {
        self.counters.frames_dropped_idle = self.counters.frames_dropped_idle.saturating_add(1);
    }

    pub fn board_presence_changed(&mut self, present: bool) {
        if present {
            self.counters.board_presence_acquired = self.counters.board_presence_acquired.saturating_add(1);
        } else {
            self.counters.board_presence_lost = self.counters.board_presence_lost.saturating_add(1);
        }
    }

    pub fn overlay_update(&mut self, accepted: bool) {
        if accepted {
            self.counters.overlay_updates_accepted = self.counters.overlay_updates_accepted.saturating_add(1);
        } else {
            self.counters.overlay_updates_rejected = self.counters.overlay_updates_rejected.saturating_add(1);
        }
    }

    pub fn unclear_started(&mut self) {
        self.counters.unclear_entries = self.counters.unclear_entries.saturating_add(1);
    }

    pub fn unclear_timed_out(&mut self) {
        self.counters.unclear_timeouts = self.counters.unclear_timeouts.saturating_add(1);
    }

    pub fn snapshot(&self) -> LiveDiagnosticsSnapshot {
        self.counters
    }

    pub fn reset(&mut self) {
        self.counters = LiveDiagnosticsSnapshot::default();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn active_inputs() -> LiveOperatingInputs {
        LiveOperatingInputs {
            board_present: true,
            board_confident: true,
            screen_interactive: true,
            keyguard_locked: false,
            own_activity_visible: false,
            hud_dragging: false,
            notification_shade_occluding_board: false,
        }
    }

    #[test]
    fn board_presence_requires_recent_positive_confirmation() {
        let snapshot = BoardPresenceSnapshot { present: true, confirmed_at_ms: 500, generation: 2 };
        assert!(snapshot.is_fresh_at(1_000, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!snapshot.is_fresh_at(1_701, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!snapshot.is_fresh_at(400, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!BoardPresenceSnapshot::default().is_fresh_at(500, BOARD_PRESENCE_MAX_AGE_MS));
    }

    #[test]
    fn false_presence_invalidates_old_confirmation() {
        let mut state = BoardPresenceState::default();
        assert!(state.update(true, 100).present);
        let generation = state.snapshot().generation;
        let absent = state.update(false, 200);
        assert!(!absent.present);
        assert_eq!(absent.confirmed_at_ms, 0);
        assert!(absent.generation > generation);
        assert!(!state.snapshot().is_fresh_at(201, BOARD_PRESENCE_MAX_AGE_MS));
    }

    #[test]
    fn older_presence_timestamp_cannot_replace_newer_confirmation() {
        let mut state = BoardPresenceState::default();
        state.update(true, 500);
        let before = state.snapshot();
        state.update(true, 400);
        assert_eq!(state.snapshot().confirmed_at_ms, before.confirmed_at_ms);
        assert_eq!(state.snapshot().generation, before.generation);
    }

    #[test]
    fn idle_state_decodes_only_at_probe_deadline() {
        let mut state = LiveOperatingState::default();
        let absent = LiveOperatingInputs { board_present: false, ..active_inputs() };
        let first = state.observe(1_000, absent);
        assert_eq!(first.mode, LiveOperatingMode::DeepIdle);
        assert!(first.decode_frame);
        let second = state.observe(1_500, absent);
        assert!(!second.decode_frame);
        assert_eq!(second.probe_after_ms, 500);
        let third = state.observe(2_000, absent);
        assert!(third.decode_frame);
    }

    #[test]
    fn live_board_restores_full_vision_without_reducing_engine_resources() {
        let mut state = LiveOperatingState::default();
        let decision = state.observe(1_000, active_inputs());
        assert_eq!(decision.mode, LiveOperatingMode::ActiveBoard);
        assert!(decision.run_board_vision);
        assert!(decision.allow_unclear_protection);
        assert!(decision.decode_frame);
    }

    #[test]
    fn uncertain_board_candidate_does_not_start_expensive_protection() {
        let mut state = LiveOperatingState::default();
        let candidate = LiveOperatingInputs { board_confident: false, ..active_inputs() };
        let decision = state.observe(1_000, candidate);
        assert_eq!(decision.mode, LiveOperatingMode::BoardCandidate);
        assert!(decision.decode_frame);
        assert!(!decision.run_board_vision);
        assert!(!decision.allow_unclear_protection);
    }

    #[test]
    fn locked_screen_and_own_activity_enter_deep_idle() {
        let mut state = LiveOperatingState::default();
        let locked = LiveOperatingInputs { keyguard_locked: true, ..active_inputs() };
        assert_eq!(state.observe(1_000, locked).mode, LiveOperatingMode::DeepIdle);
        let own_app = LiveOperatingInputs { own_activity_visible: true, ..active_inputs() };
        assert_eq!(state.observe(1_100, own_app).mode, LiveOperatingMode::DeepIdle);
    }

    #[test]
    fn hud_drag_pauses_recognition_and_unclear_protection() {
        let mut state = LiveOperatingState::default();
        let dragging = LiveOperatingInputs { hud_dragging: true, ..active_inputs() };
        let decision = state.observe(1_000, dragging);
        assert_eq!(decision.mode, LiveOperatingMode::HudDragPause);
        assert!(!decision.run_board_vision);
        assert!(!decision.allow_unclear_protection);
        assert!(!decision.decode_frame);
    }

    #[test]
    fn notification_shade_only_pauses_when_it_occludes_a_detected_board() {
        let mut state = LiveOperatingState::default();
        let shade = LiveOperatingInputs {
            notification_shade_occluding_board: true,
            ..active_inputs()
        };
        let decision = state.observe(1_000, shade);
        assert_eq!(decision.mode, LiveOperatingMode::NotificationShadePause);
        assert!(!decision.run_board_vision);
        assert!(!decision.allow_unclear_protection);

        let no_board = LiveOperatingInputs {
            board_present: false,
            notification_shade_occluding_board: true,
            ..active_inputs()
        };
        assert_eq!(state.observe(2_000, no_board).mode, LiveOperatingMode::DeepIdle);
    }

    #[test]
    fn operating_state_counts_only_real_transitions() {
        let mut state = LiveOperatingState::default();
        let input = active_inputs();
        state.observe(100, input);
        state.observe(120, input);
        assert_eq!(state.transition_count(), 1);
        state.observe(140, LiveOperatingInputs { hud_dragging: true, ..input });
        assert_eq!(state.transition_count(), 2);
    }

    #[test]
    fn overlay_ledger_accepts_new_generation_and_frame() {
        let mut ledger = OverlayRevisionLedger::default();
        assert!(ledger.publish(OverlayRevision {
            generation: 1, frame_sequence: 10, position_key: "fen-a".into(), orientation: 0
        }));
        assert!(ledger.publish(OverlayRevision {
            generation: 1, frame_sequence: 11, position_key: "fen-b".into(), orientation: 0
        }));
        assert!(ledger.publish(OverlayRevision {
            generation: 2, frame_sequence: 1, position_key: "fen-c".into(), orientation: 1
        }));
        assert!(ledger.matches_position(2, "fen-c", 1));
        assert_eq!(ledger.accepted_count(), 3);
    }

    #[test]
    fn overlay_ledger_rejects_stale_and_invalid_updates() {
        let mut ledger = OverlayRevisionLedger::default();
        assert!(ledger.publish(OverlayRevision {
            generation: 3, frame_sequence: 9, position_key: "fen".into(), orientation: 0
        }));
        assert!(!ledger.publish(OverlayRevision {
            generation: 2, frame_sequence: 99, position_key: "old".into(), orientation: 0
        }));
        assert!(!ledger.publish(OverlayRevision {
            generation: 3, frame_sequence: 9, position_key: "duplicate".into(), orientation: 0
        }));
        assert!(!ledger.publish(OverlayRevision {
            generation: 4, frame_sequence: 1, position_key: String::new(), orientation: 0
        }));
        assert_eq!(ledger.rejected_stale_count(), 3);
    }

    #[test]
    fn overlay_invalidation_is_generation_scoped() {
        let mut ledger = OverlayRevisionLedger::default();
        ledger.publish(OverlayRevision {
            generation: 4, frame_sequence: 8, position_key: "fen".into(), orientation: 0
        });
        ledger.invalidate(3);
        assert!(ledger.current().is_some());
        ledger.invalidate(4);
        assert!(ledger.current().is_none());
    }

    #[test]
    fn unclear_gate_rejects_missing_board_and_bad_clock() {
        let mut gate = UnclearActivationGate::default();
        assert_eq!(gate.start(100, false), UnclearEntryDecision::RejectedNoBoard);
        assert_eq!(gate.start(0, true), UnclearEntryDecision::InvalidClock);
        assert!(!gate.is_active());
    }

    #[test]
    fn unclear_gate_starts_only_once_for_a_present_board() {
        let mut gate = UnclearActivationGate::default();
        assert_eq!(gate.start(100, true), UnclearEntryDecision::Started);
        assert_eq!(gate.start(110, true), UnclearEntryDecision::AlreadyActive);
        assert_eq!(gate.started_count(), 1);
    }

    #[test]
    fn unclear_gate_requires_three_fresh_consistent_frames() {
        let mut gate = UnclearActivationGate::default();
        assert_eq!(gate.start(100, true), UnclearEntryDecision::Started);
        assert!(!gate.observe(1, 120, true, "board-a", 0, 0.99));
        assert!(!gate.observe(1, 130, true, "board-a", 0, 0.99));
        assert!(!gate.observe(2, 140, true, "board-a", 0, 0.99));
        assert!(gate.observe(3, 150, true, "board-a", 0, 0.99));
        assert!(!gate.is_active());
        assert!(gate.is_waiting_for_clear());
    }

    #[test]
    fn unclear_gate_rejects_absence_low_confidence_and_orientation_conflict() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 120, false, "board-a", 0, 0.99));
        assert!(!gate.observe(2, 130, true, "board-a", 0, 0.70));
        assert!(!gate.observe(3, 140, true, "board-a", 0, 0.99));
        assert!(!gate.observe(4, 150, true, "board-a", 1, 0.99));
        assert!(!gate.observe(5, 160, true, "board-b", 1, 0.99));
        assert_eq!(gate.candidate_count, 1);
    }

    #[test]
    fn unclear_gate_timeout_enters_cooldown_without_accepting_candidate() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 8_100, true, "board-a", 0, 0.99));
        assert!(!gate.is_active());
        assert!(gate.is_waiting_for_clear());
        assert_eq!(gate.timed_out_count(), 1);
        assert_eq!(gate.start(8_200, true), UnclearEntryDecision::Cooldown);
    }

    #[test]
    fn unclear_cooldown_rearms_only_after_three_trusted_frames() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        gate.observe(1, 8_100, true, "candidate", 0, 0.99);
        assert!(!gate.observe_clear_trusted_frame(2, true, "other", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(3, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(4, true, "trusted", "trusted", 0.99));
        assert!(gate.observe_clear_trusted_frame(5, true, "trusted", "trusted", 0.99));
        assert!(!gate.is_waiting_for_clear());
        assert_eq!(gate.start(8_300, true), UnclearEntryDecision::Started);
    }

    #[test]
    fn unclear_active_gate_consumes_invalid_sequence_without_counting_it() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 120, false, "board-a", 0, 0.99));
        assert!(!gate.observe(1, 130, true, "board-a", 0, 0.99));
        assert!(!gate.observe(2, 140, true, "board-a", 0, 0.99));
        assert!(!gate.observe(3, 150, true, "board-a", 0, 0.99));
        assert_eq!(gate.candidate_count, 2);
    }

    #[test]
    fn unclear_cooldown_rejects_duplicate_and_out_of_order_sequences() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 8_100, true, "candidate", 0, 0.99));
        assert!(gate.is_waiting_for_clear());
        assert!(!gate.observe_clear_trusted_frame(2, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(2, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(1, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(3, true, "trusted", "trusted", 0.99));
        assert!(gate.observe_clear_trusted_frame(4, true, "trusted", "trusted", 0.99));
    }

    #[test]
    fn diagnostics_counters_saturate_and_reset() {
        let mut diagnostics = LiveDiagnostics::default();
        diagnostics.frame_seen();
        diagnostics.frame_dropped_idle();
        diagnostics.board_presence_changed(true);
        diagnostics.board_presence_changed(false);
        diagnostics.overlay_update(true);
        diagnostics.overlay_update(false);
        diagnostics.unclear_started();
        diagnostics.unclear_timed_out();
        let snapshot = diagnostics.snapshot();
        assert_eq!(snapshot.frames_seen, 1);
        assert_eq!(snapshot.frames_dropped_idle, 1);
        assert_eq!(snapshot.board_presence_acquired, 1);
        assert_eq!(snapshot.board_presence_lost, 1);
        assert_eq!(snapshot.overlay_updates_accepted, 1);
        assert_eq!(snapshot.overlay_updates_rejected, 1);
        assert_eq!(snapshot.unclear_entries, 1);
        assert_eq!(snapshot.unclear_timeouts, 1);
        diagnostics.reset();
        assert_eq!(diagnostics.snapshot(), LiveDiagnosticsSnapshot::default());
    }

    #[test]
    fn board_presence_global_gate_updates_and_expires() {
        reset_board_presence();
        set_board_presence(true, 20_000);
        assert!(board_presence_is_fresh(20_500, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!board_presence_is_fresh(21_201, BOARD_PRESENCE_MAX_AGE_MS));
        set_board_presence(false, 21_202);
        assert!(!board_presence_is_fresh(21_203, BOARD_PRESENCE_MAX_AGE_MS));
        reset_board_presence();
    }
}
