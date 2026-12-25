//! Screen tone (151) and transitions (160-162).
//!
//! Transition setup layout is from GamePro.exe sub_A1F130: mask in
//! params[0], duration in params[2] when present, otherwise the low half
//! of params[1], whose 0x10000 bit is a flag. 161 captures the frame on
//! screen, 162 crossfades from that capture to the live frame over the
//! selected duration. Mask graphics are not loaded, so every mask
//! degrades to the same crossfade; mask -2 reuses the previous mask and
//! executing without a capture fades in from black.
//!
//! 151 sets the screen colour tone: per-channel percent values, 100
//! neutral, 0..200 documented, reached over a frame count (0 snaps); a
//! flash holds the tone for its frames and then restores the previous
//! one. Channel math is the additive `(value - 100) * 2.55` correction
//! pictures use, so 0 is black and 200 is white. The exact 151 layout is
//! not recorded in this codebase, so decoding accepts
//! `[r, g, b, frames, flash?]` and `[options, frames, r, g, b, flash?]`
//! and rejects channels outside 0..200 rather than tinting with a misread
//! value. Mirrors Kotlin `WolfScreenEffectState`.

use crate::png::Image;

pub const MASK_FADE: i32 = -1;
pub const MASK_REUSE: i32 = -2;
const MAX_FRAMES: i32 = 100_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TransitionConfig {
    pub mask_id: i32,
    pub duration: i32,
    pub flag: bool,
}

impl TransitionConfig {
    pub fn decode(params: &[i32]) -> Result<Self, String> {
        let Some(&mask_id) = params.first() else {
            return Err("transition setup requires a mask".into());
        };
        if params.len() == 1 {
            // A lone mask word is an instant transition, not a failure.
            return Ok(Self { mask_id, duration: 0, flag: false });
        }
        Ok(Self {
            mask_id,
            duration: params
                .get(2)
                .copied()
                .unwrap_or(params[1] & 0xFFFF)
                .clamp(0, MAX_FRAMES),
            flag: params[1] & 0x10000 != 0,
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Tone {
    pub red: i32,
    pub green: i32,
    pub blue: i32,
}

impl Tone {
    pub const NEUTRAL: Self = Self { red: 100, green: 100, blue: 100 };
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ToneRequest {
    pub tone: Tone,
    pub frames: i32,
    pub flash: bool,
}

fn colour(raw: i32) -> bool {
    (0..=200).contains(&raw)
}

fn frames(raw: i32) -> i32 {
    raw.clamp(0, MAX_FRAMES)
}

/// Decodes 151 parameters, or `None` for a shape that cannot be a tone.
pub fn decode_tone(params: &[i32]) -> Option<ToneRequest> {
    // Five words are ambiguous: [r, g, b, frames, flash] against
    // [options, frames, r, g, b]. A flash flag is 0/1, so a last word
    // above 1 can only be the blue channel of the second shape; six
    // words are always the second shape.
    let options_shape = params.len() >= 6 || (params.len() == 5 && params[4] > 1);
    if !options_shape && params.len() >= 3 && colour(params[0]) && colour(params[1]) && colour(params[2]) {
        return Some(ToneRequest {
            tone: Tone { red: params[0], green: params[1], blue: params[2] },
            frames: frames(params.get(3).copied().unwrap_or(0)),
            flash: params.get(4).copied().unwrap_or(0) != 0,
        });
    }
    // [options, frames, r, g, b, flash?]
    if params.len() >= 5 && colour(params[2]) && colour(params[3]) && colour(params[4]) {
        return Some(ToneRequest {
            tone: Tone { red: params[2], green: params[3], blue: params[4] },
            frames: frames(params[1]),
            flash: params.get(5).copied().unwrap_or(0) != 0,
        });
    }
    None
}

fn engine_channel(value: i32) -> i32 {
    // Truncation toward zero, matching the engine's `(int)` cast.
    ((f64::from(value - 100) * 2.55) as i32).clamp(-254, 254)
}

fn lerp(from: i32, to: i32, done: i32, total: i32) -> i32 {
    from + (to - from) * done / total
}

/// Tone plus transition state, advanced one logical frame per `tick`.
#[derive(Debug, Clone, Default)]
pub struct ScreenEffects {
    pub tone: Tone,
    pub transition_config: Option<TransitionConfig>,
    /// Monotonic change counter; the presenter re-uploads when it moves.
    pub version: u64,
    tone_from: Tone,
    tone_to: Tone,
    tone_frames_left: i32,
    tone_frames_total: i32,
    flash_frames_left: i32,
    flash_revert_to: Tone,
    snapshot: Option<Image>,
    prepared: bool,
    transition_frames_left: i32,
    transition_frames_total: i32,
}

impl Default for Tone {
    fn default() -> Self {
        Self::NEUTRAL
    }
}

impl ScreenEffects {
    pub fn is_animating(&self) -> bool {
        self.tone_frames_left > 0 || self.flash_frames_left > 0 || self.transition_frames_left > 0
    }

    pub fn is_active(&self) -> bool {
        self.tone != Tone::NEUTRAL || self.transition_frames_left > 0
    }

    /// Applies one 151/160/161/162 command. `capture` is the frame
    /// currently on screen, used only by 161. False for other opcodes.
    pub fn apply(&mut self, command_type: i32, params: &[i32], capture: Option<&Image>) -> bool {
        match command_type {
            151 => {
                if let Some(request) = decode_tone(params) {
                    self.start_tone(request);
                }
            }
            160 => {
                if let Ok(mut config) = TransitionConfig::decode(params) {
                    if config.mask_id == MASK_REUSE {
                        config.mask_id =
                            self.transition_config.map_or(MASK_FADE, |previous| previous.mask_id);
                    }
                    self.transition_config = Some(config);
                }
            }
            161 => {
                self.snapshot = capture.cloned();
                self.prepared = true;
            }
            162 => self.start_transition(),
            _ => return false,
        }
        self.version = self.version.wrapping_add(1);
        true
    }

    fn start_tone(&mut self, request: ToneRequest) {
        self.flash_frames_left = 0;
        if request.flash {
            if request.frames <= 0 {
                return; // a zero-frame flash is never seen
            }
            self.flash_revert_to = self.tone;
            self.tone = request.tone;
            self.tone_from = request.tone;
            self.tone_to = request.tone;
            self.tone_frames_left = 0;
            self.tone_frames_total = 0;
            self.flash_frames_left = request.frames;
            return;
        }
        self.tone_from = self.tone;
        self.tone_to = request.tone;
        self.tone_frames_total = request.frames;
        self.tone_frames_left = request.frames;
        if request.frames <= 0 {
            self.tone = request.tone;
        }
    }

    fn start_transition(&mut self) {
        let duration = self.transition_config.map_or(0, |config| config.duration);
        if duration <= 0 {
            self.snapshot = None;
            self.prepared = false;
            self.transition_frames_left = 0;
            self.transition_frames_total = 0;
            return;
        }
        if !self.prepared {
            self.snapshot = None; // fade in from black
        }
        self.prepared = false;
        self.transition_frames_total = duration;
        self.transition_frames_left = duration;
    }

    /// Advances tone, flash and transition by one frame. True when changed.
    pub fn tick(&mut self) -> bool {
        let mut changed = false;
        if self.tone_frames_left > 0 {
            self.tone_frames_left -= 1;
            let done = self.tone_frames_total - self.tone_frames_left;
            self.tone = if self.tone_frames_left == 0 {
                self.tone_to
            } else {
                Tone {
                    red: lerp(self.tone_from.red, self.tone_to.red, done, self.tone_frames_total),
                    green: lerp(
                        self.tone_from.green,
                        self.tone_to.green,
                        done,
                        self.tone_frames_total,
                    ),
                    blue: lerp(self.tone_from.blue, self.tone_to.blue, done, self.tone_frames_total),
                }
            };
            changed = true;
        }
        if self.flash_frames_left > 0 {
            self.flash_frames_left -= 1;
            if self.flash_frames_left == 0 {
                self.tone = self.flash_revert_to;
            }
            changed = true;
        }
        if self.transition_frames_left > 0 {
            self.transition_frames_left -= 1;
            if self.transition_frames_left == 0 {
                self.snapshot = None;
                self.prepared = false;
            }
            changed = true;
        }
        if changed {
            self.version = self.version.wrapping_add(1);
        }
        changed
    }

    /// Applies the current tone, then the transition crossfade, in place.
    /// Alpha is left alone; a differently sized snapshot is sampled
    /// nearest-neighbour and no snapshot means fade from black.
    pub fn apply_to_frame(&self, image: &mut Image) {
        let (width, height) = (image.width as usize, image.height as usize);
        if width == 0 || height == 0 || image.rgba.len() < width * height * 4 {
            return;
        }
        if self.tone != Tone::NEUTRAL {
            let deltas = [
                engine_channel(self.tone.red),
                engine_channel(self.tone.green),
                engine_channel(self.tone.blue),
            ];
            for pixel in image.rgba[..width * height * 4].chunks_exact_mut(4) {
                for channel in 0..3 {
                    pixel[channel] =
                        (i32::from(pixel[channel]) + deltas[channel]).clamp(0, 255) as u8;
                }
            }
        }
        if self.transition_frames_left > 0 && self.transition_frames_total > 0 {
            let live = (self.transition_frames_total - self.transition_frames_left) * 255
                / self.transition_frames_total;
            if live < 255 {
                let held = 255 - live;
                let from = self.snapshot.as_ref().filter(|s| s.width > 0 && s.height > 0);
                for y in 0..height {
                    for x in 0..width {
                        let i = (y * width + x) * 4;
                        for channel in 0..3 {
                            let held_value = from.map_or(0, |snapshot| {
                                let sx = x * snapshot.width as usize / width;
                                let sy = y * snapshot.height as usize / height;
                                let j = (sy * snapshot.width as usize + sx) * 4;
                                snapshot.rgba.get(j + channel).copied().unwrap_or(0)
                            });
                            let live_value = image.rgba[i + channel];
                            image.rgba[i + channel] = ((i32::from(held_value) * held
                                + i32::from(live_value) * live)
                                / 255) as u8;
                        }
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(r: u8, g: u8, b: u8) -> Image {
        let mut image = Image::new(2, 1);
        for pixel in image.rgba.chunks_exact_mut(4) {
            pixel.copy_from_slice(&[r, g, b, 255]);
        }
        image
    }

    fn rgb(image: &Image) -> [u8; 3] {
        [image.rgba[0], image.rgba[1], image.rgba[2]]
    }

    #[test]
    fn packed_and_extended_transition_timing_match_dispatcher_layout() {
        assert_eq!(
            TransitionConfig::decode(&[-1, 65546]).unwrap(),
            TransitionConfig { mask_id: -1, duration: 10, flag: true }
        );
        assert_eq!(
            TransitionConfig::decode(&[3, 0, 70000]).unwrap(),
            TransitionConfig { mask_id: 3, duration: 70000, flag: false }
        );
        // Mask reuse and a lone mask word degrade instead of failing.
        assert_eq!(TransitionConfig::decode(&[-2, 0]).unwrap().mask_id, -2);
        assert_eq!(TransitionConfig::decode(&[-1]).unwrap().duration, 0);
        assert!(TransitionConfig::decode(&[]).is_err());
    }

    #[test]
    fn tone_snaps_tweens_and_flash_restores() {
        let mut effects = ScreenEffects::default();
        assert!(effects.apply(151, &[0, 0, 0, 0], None));
        let mut dark = frame(200, 100, 50);
        effects.apply_to_frame(&mut dark);
        assert_eq!(rgb(&dark), [0, 0, 0]);

        effects.apply(151, &[100, 100, 100, 10], None);
        for _ in 0..5 {
            effects.tick();
        }
        assert_eq!(effects.tone, Tone { red: 50, green: 50, blue: 50 });
        let mut mid = frame(255, 255, 255);
        effects.apply_to_frame(&mut mid);
        assert_eq!(rgb(&mid), [128, 128, 128]);
        for _ in 0..5 {
            effects.tick();
        }
        assert!(!effects.is_animating());
        assert!(!effects.is_active());

        effects.apply(151, &[200, 200, 200, 3, 1], None);
        let mut white = frame(10, 10, 10);
        effects.apply_to_frame(&mut white);
        assert_eq!(rgb(&white), [255, 255, 255]);
        for _ in 0..3 {
            effects.tick();
        }
        assert_eq!(effects.tone, Tone::NEUTRAL);
    }

    #[test]
    fn tone_layouts_decode_and_junk_is_rejected() {
        assert_eq!(
            decode_tone(&[0, 50, 100, 30]),
            Some(ToneRequest { tone: Tone { red: 0, green: 50, blue: 100 }, frames: 30, flash: false })
        );
        assert_eq!(
            decode_tone(&[7, 30, 0, 50, 100, 1]),
            Some(ToneRequest { tone: Tone { red: 0, green: 50, blue: 100 }, frames: 30, flash: true })
        );
        assert_eq!(
            decode_tone(&[7, 30, 0, 50, 100]),
            Some(ToneRequest { tone: Tone { red: 0, green: 50, blue: 100 }, frames: 30, flash: false })
        );
        assert_eq!(decode_tone(&[9]), None);
        assert_eq!(decode_tone(&[1_600_000, 2_000_000, 3]), None);
    }

    #[test]
    fn transition_crossfades_from_capture_and_mask_reuse_keeps_mask() {
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[3, 0, 4], None);
        effects.apply(160, &[-2, 4], None);
        assert_eq!(effects.transition_config.unwrap().mask_id, 3);

        let captured = frame(0, 0, 0);
        effects.apply(161, &[], Some(&captured));
        effects.apply(162, &[], None);
        let mut first = frame(200, 100, 0);
        effects.apply_to_frame(&mut first);
        assert_eq!(rgb(&first), [0, 0, 0]);

        effects.tick();
        effects.tick();
        let mut mid = frame(200, 100, 0);
        effects.apply_to_frame(&mut mid);
        assert_eq!(rgb(&mid), [(200 * 127 / 255) as u8, (100 * 127 / 255) as u8, 0]);

        effects.tick();
        effects.tick();
        assert!(!effects.is_animating());
        let mut done = frame(200, 100, 0);
        effects.apply_to_frame(&mut done);
        assert_eq!(rgb(&done), [200, 100, 0]);
    }

    #[test]
    fn execute_without_capture_fades_from_black_and_instant_is_instant() {
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[-1, 2], None);
        effects.apply(162, &[], None);
        effects.tick();
        let mut mid = frame(255, 255, 255);
        effects.apply_to_frame(&mut mid);
        assert_eq!(rgb(&mid), [127, 127, 127]);

        let mut instant = ScreenEffects::default();
        instant.apply(160, &[-1, 0], None);
        instant.apply(161, &[], Some(&frame(0, 0, 0)));
        instant.apply(162, &[], None);
        assert!(!instant.is_animating());
        let mut live = frame(9, 8, 7);
        instant.apply_to_frame(&mut live);
        assert_eq!(rgb(&live), [9, 8, 7]);
        assert!(!instant.apply(150, &[1], None));
    }
}
