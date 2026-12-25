use std::hash::{Hash, Hasher};

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Arrow {
    pub from: u8,
    pub to: u8,
    pub category: u8,
    pub promotion: u8,
}

#[derive(Clone, Debug, PartialEq)]
pub struct ArrowSnapshot {
    pub revision: u64,
    pub generation: u64,
    pub fen: String,
    pub orientation_black: bool,
    pub coordinates: Vec<f32>,
    pub arrows: Vec<Arrow>,
    pub signature: u64,
}

#[derive(Default)]
pub struct ArrowPublisher {
    revision: u64,
    current: Option<ArrowSnapshot>,
}

impl ArrowPublisher {
    pub fn publish(
        &mut self, generation: u64, fen: &str, orientation_black: bool, arrows: &[Arrow]
    ) -> Option<ArrowSnapshot> {
        if generation == 0 { return self.current.clone(); }
        if let Some(old) = &self.current {
            if generation < old.generation { return self.current.clone(); }
            // Transient empty engine/recognition publications do not erase trusted arrows.
            if arrows.is_empty() && !old.coordinates.is_empty() && fen == old.fen {
                return self.current.clone();
            }
        }
        let coordinates = arrow_coordinates(arrows, orientation_black);
        let mut hasher = std::collections::hash_map::DefaultHasher::new();
        generation.hash(&mut hasher);
        fen.hash(&mut hasher);
        orientation_black.hash(&mut hasher);
        for value in &coordinates { value.to_bits().hash(&mut hasher); }
        let signature = hasher.finish();
        if let Some(old) = &self.current {
            if old.signature == signature { return Some(old.clone()); }
        }
        self.revision = self.revision.wrapping_add(1).max(1);
        let snapshot = ArrowSnapshot {
            revision: self.revision, generation, fen: fen.to_owned(),
            orientation_black, coordinates, arrows: arrows.to_vec(), signature
        };
        self.current = Some(snapshot.clone());
        Some(snapshot)
    }

    pub fn invalidate_generation(&mut self, generation: u64) {
        if self.current.as_ref().is_some_and(|old| old.generation < generation) {
            self.current = None;
        }
    }

    pub fn current(&self) -> Option<ArrowSnapshot> { self.current.clone() }

    pub fn current_arrow_context(&self) -> (Vec<Arrow>, bool) {
        self.current.as_ref()
            .map(|snapshot| (snapshot.arrows.clone(), snapshot.orientation_black))
            .unwrap_or_default()
    }
}

pub fn arrow_coordinates(arrows: &[Arrow], orientation_black: bool) -> Vec<f32> {
    let mut out = Vec::with_capacity(arrows.len() * 4);
    for arrow in arrows.iter().take(24) {
        if arrow.from >= 64 || arrow.to >= 64 || arrow.from == arrow.to { continue; }
        let point = |square: u8| -> (f32, f32) {
            let rank = (square / 8) as usize;
            let file = (square % 8) as usize;
            let (col, row) = if orientation_black { (7 - file, rank) } else { (file, 7 - rank) };
            ((col as f32 + 0.5) / 8.0, (row as f32 + 0.5) / 8.0)
        };
        let (x1, y1) = point(arrow.from);
        let (x2, y2) = point(arrow.to);
        out.extend_from_slice(&[x1, y1, x2, y2]);
    }
    out
}

pub fn build_capture_mask(board_size: usize, arrows: &[Arrow], orientation_black: bool) -> Vec<bool> {
    if board_size < 64 || board_size > 768 || board_size % 8 != 0 { return Vec::new(); }
    let mut mask = vec![false; board_size * board_size];
    let coords = arrow_coordinates(arrows, orientation_black);
    let cell = board_size as f32 / 8.0;
    for points in coords.chunks_exact(4) {
        let (x1, y1, x2, y2) = (points[0] * board_size as f32, points[1] * board_size as f32,
            points[2] * board_size as f32, points[3] * board_size as f32);
        let dx = x2 - x1;
        let dy = y2 - y1;
        let len2 = dx * dx + dy * dy;
        let radius = (cell * 0.11).max(2.0);
        let min_x = (x1.min(x2) - radius * 2.2).floor().max(0.0) as usize;
        let max_x = (x1.max(x2) + radius * 2.2).ceil().min(board_size as f32 - 1.0) as usize;
        let min_y = (y1.min(y2) - radius * 2.2).floor().max(0.0) as usize;
        let max_y = (y1.max(y2) + radius * 2.2).ceil().min(board_size as f32 - 1.0) as usize;
        for y in min_y..=max_y {
            for x in min_x..=max_x {
                let t = if len2 <= f32::EPSILON { 0.0 } else {
                    (((x as f32 - x1) * dx + (y as f32 - y1) * dy) / len2).clamp(0.0, 1.0)
                };
                let px = x1 + t * dx;
                let py = y1 + t * dy;
                if (x as f32 - px).powi(2) + (y as f32 - py).powi(2) <= radius * radius {
                    mask[y * board_size + x] = true;
                }
            }
        }
    }
    mask
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn arrow_geometry_rotates_for_black_orientation() {
        let arrow = Arrow { from: 0, to: 63, category: 0, promotion: 0 };
        assert_eq!(arrow_coordinates(&[arrow.clone()], false), vec![0.0625,0.9375,0.9375,0.0625]);
        assert_eq!(arrow_coordinates(&[arrow], true), vec![0.9375,0.0625,0.0625,0.9375]);
    }
    #[test]
    fn identical_geometry_does_not_advance_revision() {
        let mut p = ArrowPublisher::default();
        let a = Arrow { from: 12, to: 28, category: 1, promotion: 0 };
        let first = p.publish(2, "fen", false, &[a.clone()]).unwrap();
        let second = p.publish(2, "fen", false, &[a]).unwrap();
        assert_eq!(first.revision, second.revision);
    }
}
