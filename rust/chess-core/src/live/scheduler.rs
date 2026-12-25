#[derive(Default)]
pub struct LiveScheduler {
    pub last_processed_sequence: u64,
    pub last_recognition_ms: u64,
    pub last_idle_probe_ms: u64,
    pub last_occlusion_probe_ms: u64,
    pub hud_quiet_until_ms: u64,
    pub board_occluded_since_ms: u64,
    pub force_sync: bool,
}

impl LiveScheduler {
    pub fn should_process(
        &self, sequence: u64, now_ms: u64, service_active: bool, screen_interactive: bool,
        deep_idle: bool, hud_dragging: bool, occlusion_probe_due: bool
    ) -> bool {
        if !service_active || sequence == 0 || sequence <= self.last_processed_sequence { return false; }
        if self.force_sync { return true; }
        if !screen_interactive || deep_idle || hud_dragging || now_ms < self.hud_quiet_until_ms {
            return false;
        }
        if self.board_occluded_since_ms > 0 && !occlusion_probe_due { return false; }
        true
    }

    pub fn mark_processed(&mut self, sequence: u64, now_ms: u64) {
        self.last_processed_sequence = sequence;
        self.last_recognition_ms = now_ms;
        self.force_sync = false;
    }

    pub fn request_force_sync(&mut self) { self.force_sync = true; }

    pub fn set_hud_drag(&mut self, dragging: bool, now_ms: u64) {
        if dragging { self.hud_quiet_until_ms = u64::MAX; }
        else { self.hud_quiet_until_ms = now_ms.saturating_add(450); }
    }

    pub fn capture_interval_ms(
        &self,
        force_sync: bool,
        has_board: bool,
        disputed: bool,
        modal_occluded: bool,
        scroll_relocating: bool,
    ) -> u64 {
        if force_sync { return 70; }
        if modal_occluded { return 750; }
        if disputed || scroll_relocating { return 90; }
        if has_board { return 165; }
        380
    }

    pub fn next_delay_ms(&self, now_ms: u64, has_board: bool) -> u64 {
        if self.force_sync { return 0; }
        if !has_board {
            if self.last_idle_probe_ms == 0 { return 0; }
            return 1_000u64.saturating_sub(now_ms.saturating_sub(self.last_idle_probe_ms)).clamp(80, 1_000);
        }
        20u64.saturating_sub(now_ms.saturating_sub(self.last_recognition_ms)).min(20)
    }
}

#[derive(Default)]
pub struct ReconciliationWatchdog {
    unresolved_since_ms: u64,
    last_nudge_ms: u64,
}

impl ReconciliationWatchdog {
    pub fn note_unresolved(&mut self, now_ms: u64) -> (bool, bool) {
        if self.unresolved_since_ms == 0 { self.unresolved_since_ms = now_ms.max(1); }
        let nudge = self.last_nudge_ms == 0 || now_ms.saturating_sub(self.last_nudge_ms) >= 120;
        if nudge { self.last_nudge_ms = now_ms.max(1); }
        let escalate = now_ms.saturating_sub(self.unresolved_since_ms) >= 900;
        (nudge, escalate)
    }
    pub fn reset(&mut self) {
        self.unresolved_since_ms = 0;
        self.last_nudge_ms = 0;
    }
    pub fn unresolved_age_ms(&self, now_ms: u64) -> u64 {
        if self.unresolved_since_ms == 0 { 0 } else { now_ms.saturating_sub(self.unresolved_since_ms) }
    }
}

#[derive(Default)]
pub struct LatestOnlyVerifier {
    pub next_request_id: u64,
    pub latest_request_id: u64,
    pub latest_source_generation: u64,
    pub latest_source_sequence: u64,
    pub latest_verified_sequence: u64,
}

impl LatestOnlyVerifier {
    pub fn enqueue(&mut self, generation: u64, frame_sequence: u64) -> u64 {
        self.next_request_id = self.next_request_id.wrapping_add(1).max(1);
        self.latest_request_id = self.next_request_id;
        self.latest_source_generation = generation;
        self.latest_source_sequence = frame_sequence;
        self.next_request_id
    }

    pub fn accepts(&mut self, request_id: u64, generation: u64, source_sequence: u64,
        verification_sequence: u64, current_generation: u64) -> bool {
        if request_id == 0 || request_id != self.latest_request_id ||
            generation != self.latest_source_generation || generation != current_generation ||
            source_sequence != self.latest_source_sequence ||
            verification_sequence <= source_sequence ||
            verification_sequence <= self.latest_verified_sequence {
            return false;
        }
        self.latest_verified_sequence = verification_sequence;
        true
    }

    pub fn invalidate(&mut self) { self.latest_request_id = 0; }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn force_sync_bypasses_hud_drag_and_idle_gates() {
        let mut s = LiveScheduler::default();
        s.request_force_sync();
        assert!(s.should_process(1, 100, true, true, true, true, false));
    }
    #[test] fn obsolete_verification_cannot_be_applied() {
        let mut v = LatestOnlyVerifier::default();
        let old = v.enqueue(1, 10);
        let _new = v.enqueue(2, 11);
        assert!(!v.accepts(old, 1, 10, 12, 2));
    }
}
