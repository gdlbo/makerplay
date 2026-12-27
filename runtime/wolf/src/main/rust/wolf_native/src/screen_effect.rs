//! Screen tone (151) and transitions (160-162).
//!
//! Transition setup layout: mask type in params[0], the low 16 bits of
//! params[1] are the frame count and its 0x10000 bit is the editor's
//! wait flag; params[2], when present, is the transfer mode, where 2
//! goes through black (fade the capture out to black, then reveal the
//! live frame, two phases of the same length). 161 captures the frame
//! on screen, 162 executes. One phase lasts `frames + 1` ticks on
//! WOLF2 data and exactly `frames` (at least 1) on WOLF3 data. The
//! executing event locks for the whole transition when the wait flag
//! is set, for the first (to-black) phase when it is not but the mode
//! goes through black, and not at all otherwise; the interpreter
//! applies that lock, this state only reports it through
//! [`TransitionConfig::event_lock_ticks`]. A non-negative mask id
//! names an entry of system database type 11 (transition types); the
//! host resolves that entry to its registered image and hands it over
//! as a [`MaskSource`]. Pixels reveal by the mask's red level (256
//! levels, bright first) with a 64-level soft edge. When the entry or
//! its file is missing the entry name picks a procedural pattern
//! (horizontal fade, stripes, checker, radial and the like), and an
//! unnamed entry falls back to a pattern by id, so a game without mask
//! graphics still wipes instead of crossfading. Mask -1 is a plain
//! crossfade, selecting mask -2 leaves the current selection
//! untouched, and executing without a capture blends in from black.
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
    /// Frame count from the low 16 bits of params[1].
    pub duration: i32,
    /// The 0x10000 wait flag of params[1].
    pub flag: bool,
    /// Transfer mode from params[2]; 2 goes through black.
    pub mode: i32,
}

impl TransitionConfig {
    pub fn decode(params: &[i32]) -> Result<Self, String> {
        let Some(&mask_id) = params.first() else {
            return Err("transition setup requires a mask".into());
        };
        if params.len() == 1 {
            // A lone mask word selects the type with no timing.
            return Ok(Self { mask_id, duration: 0, flag: false, mode: 0 });
        }
        Ok(Self {
            mask_id,
            duration: (params[1] & 0xFFFF).clamp(0, MAX_FRAMES),
            flag: params[1] & 0x10000 != 0,
            mode: params.get(2).copied().unwrap_or(0),
        })
    }

    pub fn via_black(&self) -> bool {
        self.mode == 2
    }

    /// Ticks one phase lasts: WOLF2 runs one tick past the frame
    /// count, WOLF3 runs exactly the frame count, at least one tick.
    pub fn phase_ticks(&self, wolf3: bool) -> i32 {
        if wolf3 {
            self.duration.max(1)
        } else {
            self.duration + 1
        }
    }

    /// Ticks the whole transition is on screen (two phases via black).
    pub fn total_ticks(&self, wolf3: bool) -> i32 {
        self.phase_ticks(wolf3) * if self.via_black() { 2 } else { 1 }
    }

    /// Ticks the executing event stays locked: the whole transition
    /// with the wait flag, the to-black phase without it when going
    /// through black, otherwise no lock.
    pub fn event_lock_ticks(&self, wolf3: bool) -> i32 {
        if self.flag {
            self.total_ticks(wolf3)
        } else if self.via_black() {
            self.phase_ticks(wolf3)
        } else {
            0
        }
    }
}

/// System database type holding the transition entries.
pub const TRANSITION_TYPE_INDEX: usize = 11;
/// Width of the soft reveal edge, in mask red levels.
const MASK_SOFT_EDGE: i32 = 64;

/// What the host resolved for one mask id: the registered image when it
/// could be loaded, plus the entry name either way.
#[derive(Debug, Clone, Default)]
pub struct MaskSource {
    pub image: Option<Image>,
    pub entry_name: String,
}

/// Procedural reveal shapes, used when no mask image is available.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MaskPattern {
    HorizontalWipe,
    VerticalWipe,
    VerticalStripes,
    HorizontalStripes,
    Checker,
    Radial,
    Diagonal,
    Diamond,
}

impl MaskPattern {
    /// Pattern for a system database entry name, or `None` when the name
    /// says fade/instant or nothing recognisable.
    pub fn from_entry_name(name: &str) -> Option<Self> {
        let lower = name.to_lowercase();
        let stripes = lower.contains('じ') && lower.contains('ま')
            || lower.contains('縞')
            || lower.contains("stripe")
            || lower.contains("blind");
        let horizontal = lower.contains('横') || lower.contains("horizontal");
        let vertical = lower.contains('縦') || lower.contains("vertical");
        if stripes {
            return Some(if horizontal {
                Self::HorizontalStripes
            } else {
                Self::VerticalStripes
            });
        }
        if lower.contains("チェック") || lower.contains('市') && lower.contains('松')
            || lower.contains("checker") || lower.contains("check")
        {
            return Some(Self::Checker);
        }
        if lower.contains('円') || lower.contains('丸') || lower.contains("radial")
            || lower.contains("circle") || lower.contains("iris")
        {
            return Some(Self::Radial);
        }
        if lower.contains("斜め") || lower.contains("diagonal") {
            return Some(Self::Diagonal);
        }
        if lower.contains("ひし") || lower.contains('菱') || lower.contains("diamond") {
            return Some(Self::Diamond);
        }
        if horizontal {
            return Some(Self::HorizontalWipe);
        }
        if vertical {
            return Some(Self::VerticalWipe);
        }
        None
    }

    /// Deterministic fallback for an entry with no usable name or image.
    /// Id 0 is the standard horizontal fade, so the cycle starts there.
    pub fn for_mask_id(mask_id: i32) -> Self {
        const CYCLE: [MaskPattern; 8] = [
            MaskPattern::HorizontalWipe,
            MaskPattern::VerticalStripes,
            MaskPattern::Checker,
            MaskPattern::Radial,
            MaskPattern::Diagonal,
            MaskPattern::VerticalWipe,
            MaskPattern::HorizontalStripes,
            MaskPattern::Diamond,
        ];
        CYCLE[mask_id.rem_euclid(CYCLE.len() as i32) as usize]
    }

    /// Mask red level 0..255 at a pixel: high reveals first, like a
    /// mask image, so the wipe starts where the value is largest.
    pub fn threshold(self, x: usize, y: usize, width: usize, height: usize) -> i32 {
        let fx = if width > 1 { x as f32 / (width - 1) as f32 } else { 0.0 };
        let fy = if height > 1 { y as f32 / (height - 1) as f32 } else { 0.0 };
        let value = match self {
            Self::HorizontalWipe => fx,
            Self::VerticalWipe => fy,
            Self::VerticalStripes => stripes(fx, width),
            Self::HorizontalStripes => stripes(fy, height),
            Self::Checker => {
                let cell = (width / 16).max(8);
                let cx = x / cell;
                let cy = y / cell;
                let within = ((x % cell) + (y % cell)) as f32 / (2 * cell) as f32;
                ((cx + cy) % 2) as f32 * 0.5 + within * 0.5
            }
            Self::Radial => {
                let dx = fx - 0.5;
                let dy = fy - 0.5;
                (dx * dx + dy * dy).sqrt() / std::f32::consts::FRAC_1_SQRT_2
            }
            Self::Diagonal => (fx + fy) / 2.0,
            Self::Diamond => (fx - 0.5).abs() + (fy - 0.5).abs(),
        };
        255 - (value.clamp(0.0, 1.0) * 255.0) as i32
    }
}

fn stripes(fraction: f32, extent: usize) -> f32 {
    let count = 12.0;
    let scaled = fraction * count;
    let stripe = scaled.floor();
    let within = scaled - stripe;
    let stagger = if extent > 1 { stripe / (count - 1.0) } else { 0.0 };
    within * 0.85 + stagger * 0.15
}

/// The resolved reveal shape for the selected transition.
#[derive(Debug, Clone, PartialEq, Eq)]
enum TransitionMask {
    Fade,
    Pattern(MaskPattern),
    /// Per-pixel red-level plane, sampled nearest-neighbour to the frame.
    Image { red: Vec<u8>, width: usize, height: usize },
}

impl TransitionMask {
    fn resolve(mask_id: i32, source: Option<MaskSource>) -> Self {
        if mask_id < 0 {
            return Self::Fade;
        }
        if let Some(source) = source {
            if let Some(image) = source.image.filter(|i| i.width > 0 && i.height > 0) {
                // The mask is its red channel: 256 levels, bright
                // reveals first. Other channels carry no timing.
                let red = image.rgba.chunks_exact(4).map(|pixel| pixel[0]).collect();
                return Self::Image {
                    red,
                    width: image.width as usize,
                    height: image.height as usize,
                };
            }
            if let Some(pattern) = MaskPattern::from_entry_name(&source.entry_name) {
                return Self::Pattern(pattern);
            }
            if is_fade_name(&source.entry_name) {
                return Self::Fade;
            }
        }
        Self::Pattern(MaskPattern::for_mask_id(mask_id))
    }

    fn threshold(&self, x: usize, y: usize, width: usize, height: usize) -> Option<i32> {
        match self {
            Self::Fade => None,
            Self::Pattern(pattern) => Some(pattern.threshold(x, y, width, height)),
            Self::Image { red, width: mw, height: mh } => {
                let sx = x * mw / width.max(1);
                let sy = y * mh / height.max(1);
                Some(i32::from(red.get(sy * mw + sx).copied().unwrap_or(0)))
            }
        }
    }
}

fn is_fade_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.contains("フェード") || lower.contains("fade")
        || lower.contains("瞬間") || lower.contains("instant")
}

/// Live-frame weight 0..255 for one pixel. `progress` is the phase
/// opacity 0..255 and `red` the mask level 0..255: the reveal
/// threshold sweeps `(255 - progress) * 5 / 4 - 63` and the weight
/// gains 4 per level past it, a 64-level soft edge. Bright mask
/// pixels cross first; at progress 0 nothing is revealed and at 255
/// everything but pure black mask pixels is fully revealed.
pub fn mask_weight(progress: i32, red: i32) -> i32 {
    let progress = progress.clamp(0, 255);
    let red = red.clamp(0, 255);
    let threshold = (255 - progress) * 5 / 4 - (MASK_SOFT_EDGE - 1);
    ((red - threshold) * 4).clamp(0, 255)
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
#[derive(Debug, Clone)]
pub struct ScreenEffects {
    /// WOLF3 data runs a phase for exactly the frame count; WOLF2
    /// data runs one tick longer. The host sets this from Game.dat.
    pub wolf3: bool,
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
    mask: Option<TransitionMask>,
    prepared: bool,
    transition_frames_left: i32,
    transition_frames_total: i32,
    /// Ticks per phase of the running transition.
    transition_phase_ticks: i32,
    /// The running transition goes through black (two phases).
    transition_via_black: bool,
}

impl Default for ScreenEffects {
    fn default() -> Self {
        Self {
            wolf3: true,
            tone: Tone::NEUTRAL,
            transition_config: None,
            version: 0,
            tone_from: Tone::NEUTRAL,
            tone_to: Tone::NEUTRAL,
            tone_frames_left: 0,
            tone_frames_total: 0,
            flash_frames_left: 0,
            flash_revert_to: Tone::NEUTRAL,
            snapshot: None,
            mask: None,
            prepared: false,
            transition_frames_left: 0,
            transition_frames_total: 0,
            transition_phase_ticks: 0,
            transition_via_black: false,
        }
    }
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

    /// Restores a saved tone and drops any in-flight transition.
    pub fn restore_tone(&mut self, tone: Tone) {
        self.tone = tone;
        self.tone_from = tone;
        self.tone_to = tone;
        self.tone_frames_left = 0;
        self.tone_frames_total = 0;
        self.flash_frames_left = 0;
        self.snapshot = None;
        self.mask = None;
        self.prepared = false;
        self.transition_frames_left = 0;
        self.transition_frames_total = 0;
        self.transition_phase_ticks = 0;
        self.transition_via_black = false;
        self.version += 1;
    }

    /// Applies one 151/160/161/162 command. `capture` is the frame
    /// currently on screen, used only by 161; `mask` is the host's
    /// resolution of the 160 mask id, used only by 160. False for other
    /// opcodes.
    pub fn apply(
        &mut self,
        command_type: i32,
        params: &[i32],
        capture: Option<&Image>,
        mask: Option<MaskSource>,
    ) -> bool {
        match command_type {
            151 => {
                if let Some(request) = decode_tone(params) {
                    self.start_tone(request);
                }
            }
            160 => {
                if let Ok(config) = TransitionConfig::decode(params) {
                    // Type -2 does not overwrite the current selection.
                    if config.mask_id != MASK_REUSE {
                        self.mask = Some(TransitionMask::resolve(config.mask_id, mask));
                        self.transition_config = Some(config);
                    }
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
        let Some(config) = self.transition_config else {
            self.snapshot = None;
            self.prepared = false;
            self.transition_frames_left = 0;
            self.transition_frames_total = 0;
            self.transition_phase_ticks = 0;
            self.transition_via_black = false;
            return;
        };
        if !self.prepared {
            self.snapshot = None; // fade in from black
        }
        self.prepared = false;
        self.transition_phase_ticks = config.phase_ticks(self.wolf3);
        self.transition_via_black = config.via_black();
        self.transition_frames_total = config.total_ticks(self.wolf3);
        self.transition_frames_left = self.transition_frames_total;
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

    /// Applies the current tone, then the transition blend, in place.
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
            // Via black runs two phases: capture to black, then black
            // to the live frame. A direct transition is the second
            // phase alone, from the capture (or black) to live.
            let elapsed = self.transition_frames_total - self.transition_frames_left;
            let phase = self.transition_phase_ticks.max(1);
            let (progress, to_black) = if self.transition_via_black && elapsed < phase {
                (elapsed * 255 / phase, true)
            } else if self.transition_via_black {
                ((elapsed - phase) * 255 / phase, false)
            } else {
                (elapsed * 255 / phase, false)
            };
            if progress < 255 {
                let from = if self.transition_via_black && !to_black {
                    None // second phase reveals from black
                } else {
                    self.snapshot.as_ref().filter(|s| s.width > 0 && s.height > 0)
                };
                for y in 0..height {
                    for x in 0..width {
                        let live = match self
                            .mask
                            .as_ref()
                            .and_then(|mask| mask.threshold(x, y, width, height))
                        {
                            Some(threshold) => mask_weight(progress, threshold),
                            None => progress,
                        };
                        if live >= 255 {
                            continue;
                        }
                        let held = 255 - live;
                        let i = (y * width + x) * 4;
                        for channel in 0..3 {
                            let held_value = from.map_or(0, |snapshot| {
                                let sx = x * snapshot.width as usize / width;
                                let sy = y * snapshot.height as usize / height;
                                let j = (sy * snapshot.width as usize + sx) * 4;
                                snapshot.rgba.get(j + channel).copied().unwrap_or(0)
                            });
                            // The to-black phase reveals black, not
                            // the live frame underneath.
                            let live_value = if to_black { 0 } else { image.rgba[i + channel] };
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
    fn packed_transition_timing_and_mode_decode() {
        assert_eq!(
            TransitionConfig::decode(&[-1, 65546]).unwrap(),
            TransitionConfig { mask_id: -1, duration: 10, flag: true, mode: 0 }
        );
        // Low 16 bits are the frames even when a mode word follows;
        // mode 2 goes through black.
        assert_eq!(
            TransitionConfig::decode(&[3, 0x10000 | 30, 2]).unwrap(),
            TransitionConfig { mask_id: 3, duration: 30, flag: true, mode: 2 }
        );
        assert_eq!(TransitionConfig::decode(&[-2, 0]).unwrap().mask_id, -2);
        assert_eq!(TransitionConfig::decode(&[-1]).unwrap().duration, 0);
        assert!(TransitionConfig::decode(&[]).is_err());
    }

    #[test]
    fn phase_and_event_lock_ticks_follow_version_wait_and_mode() {
        let direct = TransitionConfig::decode(&[-1, 10]).unwrap();
        assert_eq!(direct.phase_ticks(true), 10);
        assert_eq!(direct.phase_ticks(false), 11);
        assert_eq!(direct.event_lock_ticks(true), 0);
        let waiting = TransitionConfig::decode(&[-1, 0x10000 | 10]).unwrap();
        assert_eq!(waiting.event_lock_ticks(true), 10);
        assert_eq!(waiting.event_lock_ticks(false), 11);
        let black = TransitionConfig::decode(&[-1, 10, 2]).unwrap();
        assert_eq!(black.total_ticks(true), 20);
        // No wait flag: locked only until the screen is black.
        assert_eq!(black.event_lock_ticks(true), 10);
        let black_waiting = TransitionConfig::decode(&[-1, 0x10000 | 10, 2]).unwrap();
        assert_eq!(black_waiting.event_lock_ticks(true), 20);
        assert_eq!(black_waiting.event_lock_ticks(false), 22);
        // Zero frames still runs one tick on either version.
        let zero = TransitionConfig::decode(&[-1, 0]).unwrap();
        assert_eq!(zero.phase_ticks(true), 1);
        assert_eq!(zero.phase_ticks(false), 1);
    }

    #[test]
    fn tone_snaps_tweens_and_flash_restores() {
        let mut effects = ScreenEffects::default();
        assert!(effects.apply(151, &[0, 0, 0, 0], None, None));
        let mut dark = frame(200, 100, 50);
        effects.apply_to_frame(&mut dark);
        assert_eq!(rgb(&dark), [0, 0, 0]);

        effects.apply(151, &[100, 100, 100, 10], None, None);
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

        effects.apply(151, &[200, 200, 200, 3, 1], None, None);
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
    fn transition_crossfades_from_capture_and_type_minus_two_keeps_selection() {
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[3, 4], None, None);
        // Type -2 does not overwrite the current selection, timing
        // included.
        effects.apply(160, &[-2, 0x10000 | 9, 2], None, None);
        assert_eq!(
            effects.transition_config.unwrap(),
            TransitionConfig { mask_id: 3, duration: 4, flag: false, mode: 0 }
        );
        effects.apply(160, &[-1, 4], None, None);

        let captured = frame(0, 0, 0);
        effects.apply(161, &[], Some(&captured), None);
        effects.apply(162, &[], None, None);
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
    fn execute_without_capture_fades_from_black_and_zero_frames_runs_one_tick() {
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[-1, 2], None, None);
        effects.apply(162, &[], None, None);
        effects.tick();
        let mut mid = frame(255, 255, 255);
        effects.apply_to_frame(&mut mid);
        assert_eq!(rgb(&mid), [127, 127, 127]);

        let mut instant = ScreenEffects::default();
        instant.apply(160, &[-1, 0], None, None);
        instant.apply(161, &[], Some(&frame(0, 0, 0)), None);
        instant.apply(162, &[], None, None);
        // Zero frames is one tick, showing the capture first.
        assert!(instant.is_animating());
        let mut first = frame(9, 8, 7);
        instant.apply_to_frame(&mut first);
        assert_eq!(rgb(&first), [0, 0, 0]);
        instant.tick();
        assert!(!instant.is_animating());
        let mut live = frame(9, 8, 7);
        instant.apply_to_frame(&mut live);
        assert_eq!(rgb(&live), [9, 8, 7]);
        assert!(!instant.apply(150, &[1], None, None));
    }
    #[test]
    fn mask_weight_endpoints_and_soft_edge() {
        // Threshold (255 - progress) * 5 / 4 - 63, gain 4: a 64-level
        // soft edge, bright mask levels reveal first.
        assert_eq!(mask_weight(0, 0), 0);
        assert_eq!(mask_weight(0, 255), 0);
        assert_eq!(mask_weight(255, 255), 255);
        assert_eq!(mask_weight(255, 64), 255);
        assert_eq!(mask_weight(255, 0), 252);
        assert_eq!(mask_weight(128, 128), (128 - ((255 - 128) * 5 / 4 - 63)) * 4);
        assert!(mask_weight(64, 255) > mask_weight(64, 128));
        assert_eq!(mask_weight(64, 0), 0);
        // Monotonic in progress for a fixed red level.
        let mut previous = -1;
        for progress in (0..=255).step_by(17) {
            let weight = mask_weight(progress, 96);
            assert!(weight >= previous);
            previous = weight;
        }
    }

    #[test]
    fn via_black_runs_two_phases_through_black() {
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[-1, 2, 2], None, None);
        let captured = frame(200, 200, 200);
        effects.apply(161, &[], Some(&captured), None);
        effects.apply(162, &[], None, None);
        // Phase one: capture to black over 2 ticks.
        let mut first = frame(255, 255, 255);
        effects.apply_to_frame(&mut first);
        assert_eq!(rgb(&first), [200, 200, 200]);
        effects.tick();
        let mut mid = frame(255, 255, 255);
        effects.apply_to_frame(&mut mid);
        assert_eq!(rgb(&mid), [(200 * 128 / 255) as u8; 3]);
        effects.tick();
        // Phase two starts at black, live frame not yet shown.
        let mut black = frame(255, 255, 255);
        effects.apply_to_frame(&mut black);
        assert_eq!(rgb(&black), [0, 0, 0]);
        effects.tick();
        let mut reveal = frame(255, 255, 255);
        effects.apply_to_frame(&mut reveal);
        assert_eq!(rgb(&reveal), [127, 127, 127]);
        effects.tick();
        assert!(!effects.is_animating());
    }

    #[test]
    fn wolf2_phase_runs_one_tick_longer() {
        let mut effects = ScreenEffects::default();
        effects.wolf3 = false;
        effects.apply(160, &[-1, 2], None, None);
        effects.apply(162, &[], None, None);
        effects.tick();
        effects.tick();
        assert!(effects.is_animating(), "WOLF2: frames + 1 ticks");
        effects.tick();
        assert!(!effects.is_animating());
    }

    #[test]
    fn mask_image_reveals_bright_red_first() {
        // 4x1 mask: black, dark grey, light grey, white.
        let mut mask = Image::new(4, 1);
        for (i, value) in [0u8, 85, 170, 255].iter().enumerate() {
            mask.rgba[i * 4..i * 4 + 4].copy_from_slice(&[*value, *value, *value, 255]);
        }
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[5, 4], None, Some(MaskSource {
            image: Some(mask),
            entry_name: String::new(),
        }));
        let mut captured = Image::new(4, 1);
        for pixel in captured.rgba.chunks_exact_mut(4) {
            pixel.copy_from_slice(&[0, 0, 0, 255]);
        }
        effects.apply(161, &[], Some(&captured), None);
        effects.apply(162, &[], None, None);
        effects.tick();
        effects.tick(); // halfway
        let mut live = Image::new(4, 1);
        for pixel in live.rgba.chunks_exact_mut(4) {
            pixel.copy_from_slice(&[255, 255, 255, 255]);
        }
        effects.apply_to_frame(&mut live);
        let reds: Vec<u8> = (0..4).map(|i| live.rgba[i * 4]).collect();
        assert_eq!(reds[3], 255, "white mask pixel fully revealed");
        assert!(reds[2] > reds[1], "brighter reveals ahead of darker: {reds:?}");
        assert_eq!(reds[0], 0, "black mask pixel still held");
    }

    #[test]
    fn procedural_patterns_cover_the_frame() {
        for pattern in [
            MaskPattern::HorizontalWipe,
            MaskPattern::VerticalWipe,
            MaskPattern::VerticalStripes,
            MaskPattern::HorizontalStripes,
            MaskPattern::Checker,
            MaskPattern::Radial,
            MaskPattern::Diagonal,
            MaskPattern::Diamond,
        ] {
            let mut min = 255;
            let mut max = 0;
            for y in 0..48 {
                for x in 0..64 {
                    let t = pattern.threshold(x, y, 64, 48);
                    assert!((0..=255).contains(&t));
                    min = min.min(t);
                    max = max.max(t);
                }
            }
            assert!(min < 32, "{pattern:?} starts near zero, min {min}");
            assert!(max > 200, "{pattern:?} ends near full, max {max}");
        }
        // Wipe direction: left reveals before right, top before
        // bottom; higher red level reveals first.
        assert!(MaskPattern::HorizontalWipe.threshold(0, 0, 64, 48)
            > MaskPattern::HorizontalWipe.threshold(63, 0, 64, 48));
        assert!(MaskPattern::VerticalWipe.threshold(0, 0, 64, 48)
            > MaskPattern::VerticalWipe.threshold(0, 47, 64, 48));
        // Radial reveals the centre before the corners.
        assert!(MaskPattern::Radial.threshold(32, 24, 64, 48)
            > MaskPattern::Radial.threshold(0, 0, 64, 48));
    }

    #[test]
    fn entry_names_and_ids_pick_patterns_without_an_image() {
        assert_eq!(MaskPattern::from_entry_name("横フェード"), Some(MaskPattern::HorizontalWipe));
        assert_eq!(MaskPattern::from_entry_name("縦じま"), Some(MaskPattern::VerticalStripes));
        assert_eq!(MaskPattern::from_entry_name("横じま"), Some(MaskPattern::HorizontalStripes));
        assert_eq!(MaskPattern::from_entry_name("チェック"), Some(MaskPattern::Checker));
        assert_eq!(MaskPattern::from_entry_name("円形"), Some(MaskPattern::Radial));
        assert_eq!(MaskPattern::from_entry_name("瞬間表示"), None);
        assert_eq!(MaskPattern::for_mask_id(0), MaskPattern::HorizontalWipe);
        assert_ne!(MaskPattern::for_mask_id(1), MaskPattern::for_mask_id(2));

        // A named entry with no image wipes; it does not crossfade.
        let mut effects = ScreenEffects::default();
        effects.apply(160, &[0, 4], None, Some(MaskSource {
            image: None,
            entry_name: "横フェード".into(),
        }));
        effects.apply(162, &[], None, None);
        effects.tick();
        effects.tick();
        let mut live = Image::new(4, 1);
        for pixel in live.rgba.chunks_exact_mut(4) {
            pixel.copy_from_slice(&[255, 255, 255, 255]);
        }
        effects.apply_to_frame(&mut live);
        assert_eq!(live.rgba[0], 255);
        assert_eq!(live.rgba[12], 0);
    }
}
