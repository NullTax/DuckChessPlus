#[derive(Default)]
pub struct FrameDifferenceGate {
    previous: Option<[u32; 48 * 48]>,
    pub skipped_frames: u64,
    pub analyzed_frames: u64,
}

impl FrameDifferenceGate {
    pub fn should_analyze(&mut self, pixels: &[i32], width: usize, height: usize, force: bool) -> bool {
        if width == 0 || height == 0 || width.checked_mul(height) != Some(pixels.len()) {
            return false;
        }
        let mut thumb = [0u32; 48 * 48];
        for y in 0..48 {
            let sy = (((y as f32 + 0.5) * height as f32) / 48.0) as usize;
            let row = sy.min(height - 1) * width;
            for x in 0..48 {
                let sx = (((x as f32 + 0.5) * width as f32) / 48.0) as usize;
                thumb[y * 48 + x] = pixels[row + sx.min(width - 1)] as u32;
            }
        }
        let Some(previous) = self.previous.as_ref() else {
            self.previous = Some(thumb);
            self.analyzed_frames = self.analyzed_frames.saturating_add(1);
            return true;
        };
        if force {
            self.previous = Some(thumb);
            self.analyzed_frames = self.analyzed_frames.saturating_add(1);
            return true;
        }
        let mut maximum = 0.0f32;
        for block_y in 0..8 {
            for block_x in 0..8 {
                let mut sum = 0.0f32;
                for y in 0..6 {
                    for x in 0..6 {
                        let index = (block_y * 6 + y) * 48 + block_x * 6 + x;
                        let a = previous[index];
                        let b = thumb[index];
                        let dr = ((a >> 16) & 255) as f32 - ((b >> 16) & 255) as f32;
                        let dg = ((a >> 8) & 255) as f32 - ((b >> 8) & 255) as f32;
                        let db = (a & 255) as f32 - (b & 255) as f32;
                        sum += (dr * dr + dg * dg + db * db) / 3.0;
                    }
                }
                maximum = maximum.max((sum / 36.0).sqrt());
            }
        }
        if maximum <= 2.1 {
            self.skipped_frames = self.skipped_frames.saturating_add(1);
            false
        } else {
            self.previous = Some(thumb);
            self.analyzed_frames = self.analyzed_frames.saturating_add(1);
            true
        }
    }

    pub fn reset(&mut self) {
        self.previous = None;
        self.skipped_frames = 0;
        self.analyzed_frames = 0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn identical_frames_are_skipped_until_forced() {
        let mut gate = FrameDifferenceGate::default();
        let frame = vec![0xff202020u32 as i32; 160 * 160];
        assert!(gate.should_analyze(&frame, 160, 160, false));
        assert!(!gate.should_analyze(&frame, 160, 160, false));
        assert!(gate.should_analyze(&frame, 160, 160, true));
    }
    #[test]
    fn frame_size_mismatch_is_rejected() {
        let mut gate = FrameDifferenceGate::default();
        assert!(!gate.should_analyze(&[0; 10], 160, 160, true));
    }
}
