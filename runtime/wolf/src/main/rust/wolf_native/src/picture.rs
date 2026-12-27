//! Picture compositing: anchors, zoom, rotation, blends, colour correction,
//! 9-slice and free transform.
//!
//! Port of the Kotlin picture layer (`PictureAnchor`, `PictureTransform`,
//! `PictureBlend`, `PictureGeometry`) and its drawing path in `WolfSceneLoader`.
//! The behaviours come from the manual's documented spec, and the bit layout comes
//! from `GamePro.exe` (`sub_A1CD40`: `(w >> 12) & 0xF` for the anchor, `& 0xF0000`
//! for the zoom mode, `& 0x4000000` for free transform).
//!
//! This is what the title menu needs: that screen is drawn entirely with pictures,
//! so a renderer without picture support cannot show it at all.

use crate::png::Image;

/// The seven anchors the manual documents.
///
/// Values 5 and 6 are centre-top and centre-bottom. The nibble histogram
/// over this deployment shows exactly 0..6 in use
/// (`0:574 1:297 2:13 3:51 4:7 5:15 6:3`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Anchor {
    TopLeft,
    Center,
    BottomLeft,
    TopRight,
    BottomRight,
    CenterTop,
    CenterBottom,
}

impl Anchor {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Anchor::Center,
            2 => Anchor::BottomLeft,
            3 => Anchor::TopRight,
            4 => Anchor::BottomRight,
            5 => Anchor::CenterTop,
            6 => Anchor::CenterBottom,
            _ => Anchor::TopLeft,
        }
    }

    /// Fraction of the picture that sits left of the anchor point, 0..1.
    pub fn x_factor(self) -> f64 {
        match self {
            Anchor::TopLeft | Anchor::BottomLeft => 0.0,
            Anchor::Center | Anchor::CenterTop | Anchor::CenterBottom => 0.5,
            Anchor::TopRight | Anchor::BottomRight => 1.0,
        }
    }

    /// Fraction of the picture that sits above the anchor point, 0..1.
    pub fn y_factor(self) -> f64 {
        match self {
            Anchor::TopLeft | Anchor::TopRight | Anchor::CenterTop => 0.0,
            Anchor::Center => 0.5,
            Anchor::BottomLeft | Anchor::BottomRight | Anchor::CenterBottom => 1.0,
        }
    }

    /// Top-left corner so the anchor lands on `(x, y)` for a `w`x`h` picture.
    pub fn top_left(self, x: i32, y: i32, w: i32, h: i32) -> (i32, i32) {
        (
            x - (w as f64 * self.x_factor()) as i32,
            y - (h as f64 * self.y_factor()) as i32,
        )
    }
}

/// The editor's "same as before" sentinel in picture operands.
pub const SAME_AS_BEFORE: i32 = -1_000_000;

/// Documented blend modes.
pub const BLEND_NORMAL: i32 = 0;
pub const BLEND_ADD: i32 = 1;
pub const BLEND_SUBTRACT: i32 = 2;
pub const BLEND_MULTIPLY: i32 = 3;
/// "Keep the previous mode".
pub const BLEND_SAME: i32 = 0x0F;

/// Zoom mode nibble (option bits 20..23): separate X/Y zoom.
pub const ZOOM_DIFFERENT: i32 = 3;
/// Zoom mode nibble: keep the previous picture's zoom.
pub const ZOOM_SAME: i32 = 4;

/// Everything one picture slot carries from a show/move command or a scene
/// spec line to the compositor. This is the single carrier for
/// anchor/blend/opacity/zoom/angle so no hop can silently drop a field by
/// shrinking it back to a `(slot, name, x, y, option)` tuple.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PictureSpec {
    pub slot: i32,
    pub name: String,
    pub x: i32,
    pub y: i32,
    /// Packed option word: display/process low byte, blend bits 8..11,
    /// anchor bits 12..15, relative bit 16, zoom mode bits 20..23.
    pub option: i32,
    /// 0..255.
    pub opacity: i32,
    /// Percent, 100 = native, 0 = collapsed (draws nothing).
    pub zoom_x: i32,
    pub zoom_y: i32,
    /// Tenths of a degree; wraps.
    pub angle_tenths: i32,
    pub columns: i32,
    pub rows: i32,
    /// Zero-based cell index into the divided sheet.
    pub pattern: i32,
    /// Per-channel colour correction, percent with 100 neutral.
    pub colour: (i32, i32, i32),
    /// 4 = easy window (9-slice); other values draw normally.
    pub display_type: i32,
    /// Easy-window target box in pixels, from the division operands
    /// when they carry a size instead of a sheet division.
    pub window_size: Option<(i32, i32)>,
    /// Effect 290 draw shift, independent of the picture position.
    pub shift_x: i32,
    pub shift_y: i32,
    /// Effect 290 type 28 drawing order within the slot's band
    /// (negative slots under the map, the rest above it): pictures draw
    /// by ascending `(z_order, slot)`. A fresh show starts at 0.
    pub z_order: i32,
    /// 処理時間: frames a show/move/erase takes to reach its target
    /// values (params[2] on every process). 0 snaps.
    pub duration: i32,
    /// 発動ディレイ: frames to hold the start values first (params[13]
    /// on show/move, params[3] on erase).
    pub delay: i32,
    /// The command carried the -1000000 "same as before" sentinel for
    /// these fields; resolve against the slot's previous picture instead
    /// of the defaults. Most move commands use it for all three.
    pub keep_opacity: bool,
    pub keep_zoom: bool,
    pub keep_angle: bool,
    /// Opcode-290 correction deltas (types 1, 4, 13, 14), kept apart
    /// from the show/move values above so the type-25 reset can drop
    /// them and land back on exactly what the last show/move set. A
    /// fresh show starts neutral; a move keeps them over its new base.
    /// All additive: effective = base + delta (colour/opacity clamped).
    pub correction_colour: (i32, i32, i32),
    /// Type 4 zoom-about-a-centre position shift.
    pub correction_dx: i32,
    pub correction_dy: i32,
    pub correction_zoom_x: i32,
    pub correction_zoom_y: i32,
    pub correction_angle_tenths: i32,
    pub correction_opacity: i32,
}


/// Effect 290 types 15/16: copy (or move) the picture at `source`
/// into every slot in `first..=last`, at once — delay and duration
/// do not apply. A missing source, or copying a slot onto itself
/// alone, changes nothing. A move deletes the source when it sits
/// outside the destination range. A destination other than the
/// source starts with no draw shift or correction deltas: the
/// attachment/offset state belongs to the old slot, not the image.
/// Returns the slots whose picture was replaced or removed.
pub fn copy_picture_id(
    specs: &mut Vec<PictureSpec>,
    first: i32,
    last: i32,
    source: i32,
    move_source: bool,
) -> Vec<i32> {
    let (first, last) = (first.min(last), first.max(last));
    if last - first > 10_000 {
        return Vec::new();
    }
    let Some(original) = specs.iter().find(|picture| picture.slot == source).cloned()
    else {
        return Vec::new();
    };
    if source == first && source == last {
        return Vec::new();
    }
    let mut changed = Vec::new();
    for slot in first..=last {
        if slot == source {
            continue;
        }
        let mut copy = original.clone();
        copy.slot = slot;
        copy.shift_x = 0;
        copy.shift_y = 0;
        copy.reset_corrections();
        copy.duration = 0;
        copy.delay = 0;
        specs.retain(|picture| picture.slot != slot);
        specs.push(copy);
        changed.push(slot);
    }
    if move_source && !(first..=last).contains(&source) {
        specs.retain(|picture| picture.slot != source);
        changed.push(source);
    }
    specs.sort_by_key(|picture| picture.slot);
    changed
}

impl PictureSpec {
    pub fn new(slot: i32, name: String, x: i32, y: i32, option: i32) -> Self {
        let low = option & 0xFF;
        Self {
            slot, name, x, y, option,
            opacity: 255,
            zoom_x: 100,
            zoom_y: 100,
            angle_tenths: 0,
            columns: 1,
            rows: 1,
            pattern: 0,
            colour: (COLOUR_NEUTRAL, COLOUR_NEUTRAL, COLOUR_NEUTRAL),
            display_type: if (0..=4).contains(&low) { low } else { 0 },
            window_size: None,
            shift_x: 0,
            shift_y: 0,
            z_order: 0,
            duration: 0,
            delay: 0,
            keep_opacity: false,
            keep_zoom: false,
            keep_angle: false,
            correction_colour: (0, 0, 0),
            correction_dx: 0,
            correction_dy: 0,
            correction_zoom_x: 0,
            correction_zoom_y: 0,
            correction_angle_tenths: 0,
            correction_opacity: 0,
        }
    }

    /// Decodes an opcode-150/152 command's resolved parameters.
    ///
    /// Layout (same anchors the Kotlin `WolfPictureState` parser uses):
    /// `[option, slot, fileRef, columns, rows, pattern(1-based), opacity,
    /// x, y, zoom, angle, ..., colourR@15, colourG@16, colourB@17]`.
    /// Short/legacy forms fall back to the documented defaults instead of
    /// guessing: opacity 255, zoom 100, angle 0, no division.
    pub fn from_params(params: &[i32], name: String) -> Self {
        let get = |i: usize| params.get(i).copied();
        let option = get(0).unwrap_or(0);
        let mut spec = Self::new(
            get(1).unwrap_or(0),
            name,
            get(7).or_else(|| get(2)).unwrap_or(0),
            get(8).or_else(|| get(3)).unwrap_or(0),
            option,
        );
        // -1000000 is the editor's "same as before" sentinel, not a value:
        // taking it literally rotated every moved picture by -100000
        // degrees and reset its opacity/zoom to the defaults.
        spec.keep_opacity = get(6) == Some(SAME_AS_BEFORE);
        spec.keep_zoom = get(9) == Some(SAME_AS_BEFORE);
        spec.keep_angle = get(10) == Some(SAME_AS_BEFORE);
        if let Some(v) = get(6).filter(|v| (0..=255).contains(v)) { spec.opacity = v; }
        if let Some(v) = get(9).filter(|v| (0..=1000).contains(v)) {
            spec.zoom_x = v;
            spec.zoom_y = v;
        }
        // Separate X/Y zoom (mode 3) carries zoomY at params[18].
        if spec.zoom_mode() == ZOOM_DIFFERENT {
            if let Some(v) = get(18).filter(|v| (0..=1000).contains(v)) {
                spec.zoom_y = v;
            }
        }
        if let Some(v) = get(10).filter(|v| *v != SAME_AS_BEFORE) {
            spec.angle_tenths = v;
        }
        if let Some(v) = get(2) { spec.duration = v.clamp(0, 10_000); }
        if let Some(v) = get(13) { spec.delay = v.clamp(0, 10_000); }
        if let Some(v) = get(3) { spec.columns = v.clamp(1, 64); }
        if let Some(v) = get(4) { spec.rows = v.clamp(1, 64); }
        // Window pictures pass their pixel box in the division operands
        // (message window 1200x210 from a 60x60 tile); a real sheet
        // division never exceeds 64.
        if let (Some(w), Some(h)) = (get(3), get(4)) {
            if w > 64 || h > 64 {
                spec.window_size = Some((w.clamp(1, 8192), h.clamp(1, 8192)));
                spec.display_type = 4;
                spec.columns = 1;
                spec.rows = 1;
            }
        }
        if let Some(v) = get(5) { spec.pattern = v.max(1) - 1; }
        let colour = |i: usize| get(i).filter(|v| *v != SAME_AS_BEFORE).unwrap_or(COLOUR_NEUTRAL);
        spec.colour = (colour(15), colour(16), colour(17));
        spec
    }

    /// Parses `slot|file|x|y|option[|columns|rows|pattern[|opacity|zoomX|
    /// zoomY|angle[|colourR|colourG|colourB|displayType[|windowW|windowH|
    /// filters|zOrder]]]]`. The filter stack at index 18 is the caller's
    /// to read; the z-order after it is read here.
    /// The 5- and 8-field forms are the legacy scene spec and keep working.
    /// The window box must ride along: without it an easy-window frame
    /// (the basic system's 19500 message frame) reaches the compositor
    /// with no target size and draws at the tile's native size.
    pub fn parse_pipe(parts: &[&str]) -> Option<Self> {
        if parts.len() < 5 { return None; }
        let num = |i: usize, fallback: i32| parts.get(i)
            .and_then(|v| v.trim().parse().ok()).unwrap_or(fallback);
        let mut spec = Self::new(num(0, 0), parts[1].to_string(), num(2, 0), num(3, 0), num(4, 0));
        spec.columns = num(5, 1).clamp(1, 64);
        spec.rows = num(6, 1).clamp(1, 64);
        spec.pattern = num(7, 0).max(0);
        spec.opacity = num(8, 255).clamp(0, 255);
        spec.zoom_x = num(9, 100).clamp(0, 1000);
        spec.zoom_y = num(10, spec.zoom_x).clamp(0, 1000);
        spec.angle_tenths = num(11, 0);
        spec.colour = (num(12, COLOUR_NEUTRAL), num(13, COLOUR_NEUTRAL), num(14, COLOUR_NEUTRAL));
        if parts.len() > 15 { spec.display_type = num(15, 0); }
        if parts.len() > 17 {
            let (w, h) = (num(16, 0), num(17, 0));
            // Text/shape pictures also carry a fill size in these
            // fields; only an easy window turns it into a 9-slice box.
            if w > 0 && h > 0 && spec.display_type == 4 {
                spec.window_size = Some((w.clamp(1, 8192), h.clamp(1, 8192)));
                spec.display_type = 4;
                spec.columns = 1;
                spec.rows = 1;
            }
        }
        if parts.len() > 19 { spec.z_order = num(19, 0); }
        Some(spec)
    }

    pub fn anchor(&self) -> Anchor { Anchor::from_code((self.option >> 12) & 0xF) }
    pub fn blend(&self) -> i32 { (self.option >> 8) & 0xF }
    pub fn zoom_mode(&self) -> i32 { (self.option >> 20) & 0xF }
    pub fn relative(&self) -> bool { self.option & 0x1_0000 != 0 }

    /// Resolves "same as before" blend/zoom against the slot's previous
    /// picture, in place. Without a previous picture they fall back to
    /// normal blend / the spec's own zoom.
    pub fn resolve_same(&mut self, previous: Option<&PictureSpec>) {
        if self.blend() == BLEND_SAME {
            let blend = previous.map(|p| p.blend()).filter(|b| *b != BLEND_SAME)
                .unwrap_or(BLEND_NORMAL);
            self.option = (self.option & !0xF00) | (blend << 8);
        }
        if self.zoom_mode() == ZOOM_SAME {
            if let Some(previous) = previous {
                self.zoom_x = previous.effective_zoom_x();
                self.zoom_y = previous.effective_zoom_y();
            }
        }
        if let Some(previous) = previous {
            if self.keep_opacity { self.opacity = previous.effective_opacity(); }
            if self.keep_zoom {
                self.zoom_x = previous.effective_zoom_x();
                // Mode 3 still overrides zoomY from its own operand.
                if self.zoom_mode() != ZOOM_DIFFERENT {
                    self.zoom_y = previous.effective_zoom_y();
                }
            }
            if self.keep_angle { self.angle_tenths = previous.effective_angle_tenths(); }
        }
        self.keep_opacity = false;
        self.keep_zoom = false;
        self.keep_angle = false;
    }

    /// Resolves a relative show (option bit 16) against the slot's
    /// previous picture: the coordinates are an offset from where the
    /// slot already sits, so an attack sheet shown at (0, 0) stays on
    /// the character instead of jumping to the screen corner.
    pub fn resolve_relative(&mut self, previous: Option<&PictureSpec>) {
        if self.relative() {
            if let Some(previous) = previous {
                self.x += previous.effective_x();
                self.y += previous.effective_y();
            }
            self.option &= !0x1_0000;
        }
    }

    /// Applies a move (process 1) onto the shown picture: position (relative
    /// when the option word says so), anchor, blend, opacity, zoom and angle
    /// come from the move; the sheet, division, pattern and colour stay.
    pub fn apply_move(&mut self, incoming: &PictureSpec) {
        let mut incoming = incoming.clone();
        // "Same as before" on a move keeps the base value: the
        // correction delta rides on top either way, so resolving to
        // the effective value and then adding the delta again would
        // double-count it.
        let keep_opacity = incoming.keep_opacity;
        let keep_zoom = incoming.keep_zoom || incoming.zoom_mode() == ZOOM_SAME;
        let keep_zoom_y = keep_zoom && incoming.zoom_mode() != ZOOM_DIFFERENT;
        let keep_angle = incoming.keep_angle;
        incoming.resolve_same(Some(self));
        if incoming.relative() {
            self.x += incoming.x;
            self.y += incoming.y;
        } else {
            self.x = incoming.x;
            self.y = incoming.y;
        }
        // Keep the shown picture's display/process bits; take anchor, blend
        // and zoom mode from the move. Anchor code 0 in a move means
        // "same as before", like blend 15.
        let anchor_bits = if (incoming.option >> 12) & 0xF == 0 {
            self.option & 0xF000
        } else {
            incoming.option & 0xF000
        };
        self.option = (self.option & 0xFF) | (incoming.option & !0xFFFF) | anchor_bits
            | (incoming.option & 0xF00);
        // A move that carries a new easy-window box resizes the frame;
        // one without keeps the shown box (and its display type).
        if incoming.window_size.is_some() {
            self.window_size = incoming.window_size;
            self.display_type = 4;
        }
        if !keep_opacity { self.opacity = incoming.opacity; }
        if !keep_zoom { self.zoom_x = incoming.zoom_x; }
        if !keep_zoom_y { self.zoom_y = incoming.zoom_y; }
        if !keep_angle { self.angle_tenths = incoming.angle_tenths; }
        self.duration = incoming.duration;
        self.delay = incoming.delay;
        // A move in window form resizes the easy window; a plain move of
        // a window picture keeps its box.
        if incoming.display_type == 4 {
            self.display_type = 4;
            if incoming.window_size.is_some() {
                self.window_size = incoming.window_size;
            }
        }
    }

    /// Position with the type-4 correction, before the draw shift.
    pub fn effective_x(&self) -> i32 { self.x + self.correction_dx }
    pub fn effective_y(&self) -> i32 { self.y + self.correction_dy }
    pub fn effective_opacity(&self) -> i32 {
        (self.opacity + self.correction_opacity).clamp(0, 255)
    }
    pub fn effective_zoom_x(&self) -> i32 { self.zoom_x + self.correction_zoom_x }
    pub fn effective_zoom_y(&self) -> i32 { self.zoom_y + self.correction_zoom_y }
    pub fn effective_angle_tenths(&self) -> i32 {
        self.angle_tenths + self.correction_angle_tenths
    }
    pub fn effective_colour(&self) -> (i32, i32, i32) {
        (
            (self.colour.0 + self.correction_colour.0).clamp(0, 200),
            (self.colour.1 + self.correction_colour.1).clamp(0, 200),
            (self.colour.2 + self.correction_colour.2).clamp(0, 200),
        )
    }
    /// Whether any 290 correction delta is live.
    pub fn has_corrections(&self) -> bool {
        self.correction_colour != (0, 0, 0)
            || self.correction_dx != 0
            || self.correction_dy != 0
            || self.correction_zoom_x != 0
            || self.correction_zoom_y != 0
            || self.correction_angle_tenths != 0
            || self.correction_opacity != 0
    }
    /// Type-25 reset: corrections back to neutral. Conversion filters
    /// live in the session and the z-order on the spec; neither is a
    /// correction, so both survive.
    pub fn reset_corrections(&mut self) {
        self.correction_colour = (0, 0, 0);
        self.correction_dx = 0;
        self.correction_dy = 0;
        self.correction_zoom_x = 0;
        self.correction_zoom_y = 0;
        self.correction_angle_tenths = 0;
        self.correction_opacity = 0;
    }

    pub fn to_draw(&self) -> PictureDraw {
        let mut draw = PictureDraw::new(
            self.slot,
            self.effective_x() + self.shift_x,
            self.effective_y() + self.shift_y,
        );
        draw.anchor = self.anchor();
        draw.blend = if self.blend() == BLEND_SAME { BLEND_NORMAL } else { self.blend() };
        draw.opacity = self.effective_opacity();
        draw.zoom_x = self.effective_zoom_x();
        draw.zoom_y = self.effective_zoom_y();
        draw.angle_tenths = self.effective_angle_tenths();
        draw.colour = self.effective_colour();
        draw.display_type = self.display_type;
        draw.target_size = self.window_size;
        draw.z_order = self.z_order;
        draw
    }
}

/// Range of the per-channel colour correction parameters, as the deployment passes
/// them (percent, 100 neutral).
pub const COLOUR_CORRECTION_MIN: i32 = -200;
pub const COLOUR_CORRECTION_MAX: i32 = 200;
/// Neutral value in the engine's percent scale.
pub const COLOUR_NEUTRAL: i32 = 100;
/// Largest delta the engine's own endpoints produce: `(200-100)*2.55` is
/// 254.999... in IEEE754 and the engine truncates with `(int)`, giving 254.
pub const COLOUR_DELTA_MAX: i32 = 254;

/// One engine colour channel: `(value - 100) * 2.55`, truncated toward zero.
///
/// Decompiled from `sub_990570`:
/// ```c
/// v14[144] = (int)((double)(a12 / 0x10000       - 100) * 2.55);
/// v14[145] = (int)((double)(v135 % 0x10000 / 256 - 100) * 2.55);
/// v14[146] = (int)((double)(v135 % 256          - 100) * 2.55);
/// ```
/// The result is a signed delta added to the source channel, not a replacement.
pub fn engine_colour_channel(value: i32) -> i32 {
    // Truncation toward zero, matching C's `(int)` cast. `as i32` on an f64 does
    // exactly that, so the endpoints land on 254/-254 rather than 255/-255.
    let delta = (((value - COLOUR_NEUTRAL) as f64) * 2.55) as i32;
    delta.clamp(-COLOUR_DELTA_MAX, COLOUR_DELTA_MAX)
}

fn clamp8(v: i32) -> u8 {
    v.clamp(0, 255) as u8
}

/// Applies the picture's colour correction.
///
/// Each argument is a **percent value with 100 neutral**, as the deployment passes
/// it in `params[15..17]` (where 100 dominates). The engine converts with
/// [`engine_colour_channel`] and *adds* the result to the channel — confirmed by
/// `v14[147] = v14[144] + v157 * (v14[147] - v14[144]) / v59`, i.e. the tint is a
/// delta on the base channel, not a replacement.
pub fn apply_colour_correction(rgba: [u8; 4], red: i32, green: i32, blue: i32) -> [u8; 4] {
    [
        clamp8(rgba[0] as i32 + engine_colour_channel(red)),
        clamp8(rgba[1] as i32 + engine_colour_channel(green)),
        clamp8(rgba[2] as i32 + engine_colour_channel(blue)),
        rgba[3],
    ]
}

/// Blends `src` over `dst` in straight (non-premultiplied) colour.
pub fn blend(dst: [u8; 4], src: [u8; 4], mode: i32) -> [u8; 4] {
    let sa = src[3] as u32;
    if sa == 0 {
        return dst;
    }
    let da = dst[3] as u32;
    let (sr, sg, sb) = (src[0] as i32, src[1] as i32, src[2] as i32);
    let (dr, dg, db) = (dst[0] as i32, dst[1] as i32, dst[2] as i32);
    let (br, bg, bb) = match mode {
        BLEND_ADD => (clamp8(dr + sr), clamp8(dg + sg), clamp8(db + sb)),
        BLEND_SUBTRACT => (clamp8(dr - sr), clamp8(dg - sg), clamp8(db - sb)),
        BLEND_MULTIPLY => (
            ((dr * sr) / 255) as u8,
            ((dg * sg) / 255) as u8,
            ((db * sb) / 255) as u8,
        ),
        _ => (src[0], src[1], src[2]),
    };
    if sa == 255 {
        return [br, bg, bb, 255];
    }
    let inv = 255 - sa;
    let r = (br as u32 * sa + dr as u32 * inv) / 255;
    let g = (bg as u32 * sa + dg as u32 * inv) / 255;
    let b = (bb as u32 * sa + db as u32 * inv) / 255;
    let a = (sa + da * inv / 255).min(255);
    [clamp8(r as i32), clamp8(g as i32), clamp8(b as i32), a as u8]
}

/// One 9-slice destination rectangle paired with its source rectangle.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Slice {
    pub src_left: i32,
    pub src_top: i32,
    pub src_right: i32,
    pub src_bottom: i32,
    pub dst_left: i32,
    pub dst_top: i32,
    pub dst_right: i32,
    pub dst_bottom: i32,
}

/// お手軽ウィンドウ: corners keep the source corner size, edges and centre stretch.
pub fn nine_slice(
    src_w: i32,
    src_h: i32,
    dst_x: i32,
    dst_y: i32,
    dst_w: i32,
    dst_h: i32,
    corner_w: i32,
    corner_h: i32,
) -> Vec<Slice> {
    if src_w <= 0 || src_h <= 0 {
        return Vec::new();
    }
    // Corners may not exceed half the source or the slices would overlap.
    let cw = corner_w.clamp(0, src_w / 2);
    let ch = corner_h.clamp(0, src_h / 2);
    let dcw = cw.min(dst_w / 2);
    let dch = ch.min(dst_h / 2);

    let src_xs = [0, cw, src_w - cw, src_w];
    let src_ys = [0, ch, src_h - ch, src_h];
    let dst_xs = [dst_x, dst_x + dcw, dst_x + dst_w - dcw, dst_x + dst_w];
    let dst_ys = [dst_y, dst_y + dch, dst_y + dst_h - dch, dst_y + dst_h];

    let mut out = Vec::with_capacity(9);
    for row in 0..3 {
        for col in 0..3 {
            out.push(Slice {
                src_left: src_xs[col],
                src_top: src_ys[row],
                src_right: src_xs[col + 1],
                src_bottom: src_ys[row + 1],
                dst_left: dst_xs[col],
                dst_top: dst_ys[row],
                dst_right: dst_xs[col + 1],
                dst_bottom: dst_ys[row + 1],
            });
        }
    }
    out
}

/// 自由変形: four independently positioned destination corners.
///
/// The manual exposes all four corners, which is a general quadrilateral map rather
/// than an affine one. Rasterising is a bilinear map from the source rectangle onto
/// the quad, matching what the original's free transform does.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FreeTransform {
    pub top_left: (i32, i32),
    pub top_right: (i32, i32),
    pub bottom_right: (i32, i32),
    pub bottom_left: (i32, i32),
}

impl FreeTransform {
    /// Axis-aligned case: the quad is a plain rectangle.
    pub fn from_rect(x: i32, y: i32, w: i32, h: i32) -> Self {
        Self {
            top_left: (x, y),
            top_right: (x + w, y),
            bottom_right: (x + w, y + h),
            bottom_left: (x, y + h),
        }
    }

    pub fn corners(&self) -> [(i32, i32); 4] {
        [
            self.top_left,
            self.top_right,
            self.bottom_right,
            self.bottom_left,
        ]
    }

    /// True when `(x, y)` is inside the quad (same-side winding test).
    pub fn contains(&self, x: i32, y: i32) -> bool {
        let corners = self.corners();
        let mut positive = false;
        let mut negative = false;
        for i in 0..4 {
            let a = corners[i];
            let b = corners[(i + 1) % 4];
            let cross =
                (b.0 - a.0) as i64 * (y - a.1) as i64 - (b.1 - a.1) as i64 * (x - a.0) as i64;
            if cross > 0 {
                positive = true;
            } else if cross < 0 {
                negative = true;
            }
            if positive && negative {
                return false;
            }
        }
        true
    }

    pub fn bounds(&self) -> (i32, i32, i32, i32) {
        let c = self.corners();
        (
            c.iter().map(|p| p.0).min().unwrap_or(0),
            c.iter().map(|p| p.1).min().unwrap_or(0),
            c.iter().map(|p| p.0).max().unwrap_or(0),
            c.iter().map(|p| p.1).max().unwrap_or(0),
        )
    }
}

/// A running tween on one picture.
///
/// Mirrors `WolfPictureState`'s per-picture timing: 発動ディレイ holds the start
/// values for `delay_frames` before anything moves, then opacity and zoom
/// interpolate over `frames_total`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Tween {
    pub opacity_from: i32,
    pub opacity_to: i32,
    pub zoom_from: i32,
    pub zoom_to: i32,
    pub pattern_step: i32,
    pub frames_left: i32,
    pub frames_total: i32,
    /// 発動ディレイ: frames to hold the start values before the tween begins.
    pub delay_frames: i32,
}

impl Tween {
    pub fn is_active(&self) -> bool {
        self.delay_frames > 0 || (self.frames_left > 0 && self.frames_total > 0)
    }

    /// Advances one frame, returning the new opacity and zoom.
    ///
    /// A delay counts down before anything moves, so the picture holds its starting
    /// values — that is precisely what 発動ディレイ means.
    pub fn advance(&mut self, current_opacity: i32, current_zoom: i32) -> (i32, i32) {
        if self.delay_frames > 0 {
            self.delay_frames -= 1;
            return (current_opacity, current_zoom);
        }
        if self.frames_left <= 0 || self.frames_total <= 0 {
            return (self.opacity_to, self.zoom_to);
        }
        let left = self.frames_left - 1;
        self.frames_left = left;
        let done = self.frames_total - left;
        if left == 0 {
            (self.opacity_to, self.zoom_to)
        } else {
            let opacity = self.opacity_from
                + (self.opacity_to - self.opacity_from) * done / self.frames_total;
            let zoom =
                self.zoom_from + (self.zoom_to - self.zoom_from) * done / self.frames_total;
            (opacity, zoom)
        }
    }
}

/// A picture to draw.
#[derive(Debug, Clone)]
pub struct PictureDraw {
    /// Slot id; within a z-order, lower draws first.
    pub slot: i32,
    /// Effect 290 type 28 drawing order; see `PictureSpec::z_order`.
    pub z_order: i32,
    pub x: i32,
    pub y: i32,
    pub anchor: Anchor,
    /// Percent zoom, 100 = native.
    pub zoom_x: i32,
    pub zoom_y: i32,
    /// Rotation in tenths of a degree (450 = 45°); negatives and >3600 wrap.
    pub angle_tenths: i32,
    pub opacity: i32,
    pub blend: i32,
    /// Per-channel colour correction in the engine's percent scale (100 neutral).
    pub effect_colour_offset: [i32;3],
    pub colour: (i32, i32, i32),
    /// 4 means お手軽ウィンドウ (9-slice).
    pub display_type: i32,
    /// `None` means "draw at native size"; `Some` is the 9-slice target box.
    pub target_size: Option<(i32, i32)>,
    /// 自由変形 corners; when set the picture is mapped onto this quad.
    pub free_transform: Option<FreeTransform>,
    /// Running tween, if the picture is fading or zooming.
    pub tween: Option<Tween>,
}

impl PictureDraw {
    pub fn new(slot: i32, x: i32, y: i32) -> Self {
        Self {
            slot,
            z_order: 0,
            x,
            y,
            anchor: Anchor::TopLeft,
            zoom_x: 100,
            zoom_y: 100,
            angle_tenths: 0,
            opacity: 255,
            blend: BLEND_NORMAL,
            // Neutral in the engine's percent scale is 100, not 0: the channel
            // conversion is (v - 100) * 2.55, so 0 would subtract 254.
            effect_colour_offset: [0;3],
            colour: (COLOUR_NEUTRAL, COLOUR_NEUTRAL, COLOUR_NEUTRAL),
            display_type: 0,
            target_size: None,
            free_transform: None,
            tween: None,
        }
    }

    fn correct_colour(&self, src: [u8;4]) -> [u8;4] {
        let values=[self.colour.0,self.colour.1,self.colour.2];
        let mut out=src;
        for i in 0..3 {
            out[i]=(i64::from(src[i])+i64::from(engine_colour_channel(values[i]))+i64::from(self.effect_colour_offset[i])).clamp(0,255) as u8;
        }
        out
    }

    pub fn is_rotated(&self) -> bool {
        self.angle_tenths % 3600 != 0
    }

    /// Effective zoom. Per-axis zoom is ignored while rotated, matching the
    /// documented rule (rotation and separate X/Y zoom cannot both apply).
    pub fn effective_zoom(&self) -> (f32, f32) {
        if self.is_rotated() {
            let z = self.zoom_x as f32 / 100.0;
            (z, z)
        } else {
            (self.zoom_x as f32 / 100.0, self.zoom_y as f32 / 100.0)
        }
    }
}

/// Composites one picture into `frame`.
pub fn draw_picture(frame: &mut Image, sheet: &Image, picture: &PictureDraw) {
    let (zx, zy) = picture.effective_zoom();
    if zx <= 0.0 || zy <= 0.0 || picture.opacity <= 0 {
        return;
    }
    let base_w = (sheet.width as f32 * zx).round().max(1.0) as i32;
    let base_h = (sheet.height as f32 * zy).round().max(1.0) as i32;

    if picture.display_type == 4 {
        // 9-slice: corners keep their size, edges and centre stretch.
        // The box scales with zoom like any other picture; ignoring zoom
        // here froze window/shape gauges at their native box.
        let (tw, th) = picture.target_size.unwrap_or((sheet.width as i32, sheet.height as i32));
        let dw = ((tw as f32 * zx).round() as i32).max(1);
        let dh = ((th as f32 * zy).round() as i32).max(1);
        let (left, top) = picture.anchor.top_left(picture.x, picture.y, dw, dh);
        let cw = (sheet.width as i32) / 3;
        let ch = (sheet.height as i32) / 3;
        for slice in nine_slice(sheet.width as i32, sheet.height as i32, left, top, dw, dh, cw, ch) {
            blit_scaled(frame, sheet, &slice, picture);
        }
        return;
    }

    if let Some(quad) = picture.free_transform {
        draw_free_transform(frame, sheet, &quad, picture);
        return;
    }

    let (left, top) = picture.anchor.top_left(picture.x, picture.y, base_w, base_h);
    if !picture.is_rotated() {
        // Fast path: axis-aligned scale, nearest neighbour.
        for dy in 0..base_h {
            let sy = (dy as f32 / zy) as u32;
            if sy >= sheet.height {
                continue;
            }
            for dx in 0..base_w {
                let sx = (dx as f32 / zx) as u32;
                if sx >= sheet.width {
                    continue;
                }
                let src = sheet.pixel(sx, sy);
                let mut colour = picture.correct_colour(src);
                colour[3] = ((colour[3] as i32 * picture.opacity.clamp(0, 255)) / 255) as u8;
                put(frame, left + dx, top + dy, colour, picture.blend);
            }
        }
        return;
    }

    // Rotated: inverse-map each destination pixel about the anchor point.
    let angle = (picture.angle_tenths as f32) * std::f32::consts::PI / 1800.0;
    let (cos, sin) = (angle.cos(), angle.sin());
    let (ax, ay) = (picture.x as f32, picture.y as f32);
    // Rotation is about the anchor point, wherever the anchor sits inside
    // the picture — not always about the centre.
    let anchor_x = base_w as f32 * picture.anchor.x_factor() as f32;
    let anchor_y = base_h as f32 * picture.anchor.y_factor() as f32;
    let reach = [(0.0, 0.0), (base_w as f32, 0.0), (0.0, base_h as f32),
        (base_w as f32, base_h as f32)]
        .iter()
        .map(|(cx, cy)| ((cx - anchor_x).powi(2) + (cy - anchor_y).powi(2)).sqrt())
        .fold(0.0f32, f32::max)
        .ceil() as i32 + 1;
    for dy in -reach..=reach {
        for dx in -reach..=reach {
            let px = ax + dx as f32;
            let py = ay + dy as f32;
            // Undo the rotation about the anchor.
            let rx = px - ax;
            let ry = py - ay;
            let ux = rx * cos + ry * sin + anchor_x;
            let uy = -rx * sin + ry * cos + anchor_y;
            if ux < 0.0 || uy < 0.0 || ux >= base_w as f32 || uy >= base_h as f32 {
                continue;
            }
            let sx = (ux / zx) as u32;
            let sy = (uy / zy) as u32;
            if sx >= sheet.width || sy >= sheet.height {
                continue;
            }
            let src = sheet.pixel(sx, sy);
            let mut colour = picture.correct_colour(src);
            colour[3] = ((colour[3] as i32 * picture.opacity.clamp(0, 255)) / 255) as u8;
            put(frame, px as i32, py as i32, colour, picture.blend);
        }
    }
}

/// Maps the whole source rectangle onto a quadrilateral by bilinear interpolation.
fn draw_free_transform(
    frame: &mut Image,
    sheet: &Image,
    quad: &FreeTransform,
    picture: &PictureDraw,
) {
    let (min_x, min_y, max_x, max_y) = quad.bounds();
    let (tl, tr, br, bl) = (
        quad.top_left,
        quad.top_right,
        quad.bottom_right,
        quad.bottom_left,
    );
    let sw = sheet.width as f32;
    let sh = sheet.height as f32;
    if sw <= 0.0 || sh <= 0.0 {
        return;
    }
    for y in min_y..=max_y {
        for x in min_x..=max_x {
            if !quad.contains(x, y) {
                continue;
            }
            let (px, py) = (x as f32, y as f32);
            let Some((u, v)) = bilinear_inverse(tl, tr, br, bl, px, py) else {
                continue;
            };
            if !(0.0..=1.0).contains(&u) || !(0.0..=1.0).contains(&v) {
                continue;
            }
            let sx = (u * (sw - 1.0)).round().clamp(0.0, sw - 1.0) as u32;
            let sy = (v * (sh - 1.0)).round().clamp(0.0, sh - 1.0) as u32;
            let src = sheet.pixel(sx, sy);
            let mut colour = picture.correct_colour(src);
            colour[3] = ((colour[3] as i32 * picture.opacity.clamp(0, 255)) / 255) as u8;
            put(frame, x, y, colour, picture.blend);
        }
    }
}

/// Finds the `(u, v)` in the unit square that bilinearly maps to `(px, py)`.
///
/// Newton's method on the bilinear map; a failure is reported as `None` rather than
/// guessing a sample position.
fn bilinear_inverse(
    tl: (i32, i32),
    tr: (i32, i32),
    br: (i32, i32),
    bl: (i32, i32),
    px: f32,
    py: f32,
) -> Option<(f32, f32)> {
    let (ax, ay) = (tl.0 as f32, tl.1 as f32);
    let (bx, by) = (tr.0 as f32, tr.1 as f32);
    let (cx, cy) = (br.0 as f32, br.1 as f32);
    let (dx, dy) = (bl.0 as f32, bl.1 as f32);
    let p = |u: f32, v: f32| -> (f32, f32) {
        (
            (1.0 - u) * (1.0 - v) * ax + u * (1.0 - v) * bx + u * v * cx + (1.0 - u) * v * dx,
            (1.0 - u) * (1.0 - v) * ay + u * (1.0 - v) * by + u * v * cy + (1.0 - u) * v * dy,
        )
    };
    let mut u = 0.5f32;
    let mut v = 0.5f32;
    for _ in 0..8 {
        let (fx, fy) = p(u, v);
        let (rx, ry) = (fx - px, fy - py);
        if rx.abs() < 0.5 && ry.abs() < 0.5 {
            return Some((u, v));
        }
        const E: f32 = 1e-3;
        let (fux, fuy) = p(u + E, v);
        let (fvx, fvy) = p(u, v + E);
        let j00 = (fux - fx) / E;
        let j10 = (fuy - fy) / E;
        let j01 = (fvx - fx) / E;
        let j11 = (fvy - fy) / E;
        let det = j00 * j11 - j01 * j10;
        if det.abs() < 1e-6 {
            return None;
        }
        let du = (rx * j11 - ry * j01) / det;
        let dv = (j00 * ry - j10 * rx) / det;
        u -= du;
        v -= dv;
        if !(-0.5..=1.5).contains(&u) || !(-0.5..=1.5).contains(&v) {
            return None;
        }
    }
    let (fx, fy) = p(u, v);
    if (fx - px).abs() < 1.0 && (fy - py).abs() < 1.0 {
        Some((u, v))
    } else {
        None
    }
}

fn blit_scaled(frame: &mut Image, sheet: &Image, slice: &Slice, picture: &PictureDraw) {
    let dw = slice.dst_right - slice.dst_left;
    let dh = slice.dst_bottom - slice.dst_top;
    let sw = slice.src_right - slice.src_left;
    let sh = slice.src_bottom - slice.src_top;
    if dw <= 0 || dh <= 0 || sw <= 0 || sh <= 0 {
        return;
    }
    for dy in 0..dh {
        let sy = slice.src_top + (dy * sh) / dh;
        if sy < 0 || sy >= sheet.height as i32 {
            continue;
        }
        for dx in 0..dw {
            let sx = slice.src_left + (dx * sw) / dw;
            if sx < 0 || sx >= sheet.width as i32 {
                continue;
            }
            let src = sheet.pixel(sx as u32, sy as u32);
            let mut colour = picture.correct_colour(src);
            colour[3] = ((colour[3] as i32 * picture.opacity.clamp(0, 255)) / 255) as u8;
            put(frame, slice.dst_left + dx, slice.dst_top + dy, colour, picture.blend);
        }
    }
}

fn put(frame: &mut Image, x: i32, y: i32, colour: [u8; 4], mode: i32) {
    if x < 0 || y < 0 || x >= frame.width as i32 || y >= frame.height as i32 {
        return;
    }
    let i = ((y as usize) * (frame.width as usize) + (x as usize)) * 4;
    let dst = [
        frame.rgba[i],
        frame.rgba[i + 1],
        frame.rgba[i + 2],
        frame.rgba[i + 3],
    ];
    let out = blend(dst, colour, mode);
    frame.rgba[i..i + 4].copy_from_slice(&out);
}

/// Draws a list of pictures in slot order (higher slot on top).
pub fn draw_pictures(frame: &mut Image, sheets: &[(PictureDraw, Image)]) {
    let mut ordered: Vec<&(PictureDraw, Image)> = sheets.iter().collect();
    ordered.sort_by_key(|(picture, _)| picture.slot);
    for (picture, sheet) in ordered {
        draw_picture(frame, sheet, picture);
    }
}


/// Built-in shape pictures named in the picture string instead of a file:
/// `<SQUARE>`, `<TRI-UP>` (also DOWN/LEFT/RIGHT), `<CIRCLE>`, `<LINE>` /
/// `<LINE-nn>` (nn = thickness), `<GRADX-999-000>` / `<GRADY-...>`
/// gradients, each of the first three optionally followed by `FRAME` or
/// `<FRAME>` for an outline. Solid shapes rasterise white; the picture
/// colour correction tints them (100,100,100 stays white, 0,0,0 is black).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Shape {
    Square { frame: bool },
    Triangle { direction: u8, frame: bool },
    Circle { frame: bool },
    Line { thickness: i32 },
    Gradient { vertical: bool, from: [u8; 3], to: [u8; 3] },
}

impl Shape {
    pub fn parse(name: &str) -> Option<Shape> {
        let mut text = name.trim().to_ascii_uppercase();
        let mut frame = false;
        for suffix in ["<FRAME>", "FRAME"] {
            if let Some(rest) = text.strip_suffix(suffix) {
                frame = true;
                text = rest.trim().to_string();
                break;
            }
        }
        let inner = text.strip_prefix('<')?.strip_suffix('>')?;
        let digit_colour = |digits: &str| -> Option<[u8; 3]> {
            let bytes = digits.as_bytes();
            if bytes.len() != 3 || !bytes.iter().all(|b| b.is_ascii_digit()) {
                return None;
            }
            Some([bytes[0], bytes[1], bytes[2]].map(|b| ((b - b'0') as u32 * 255 / 9) as u8))
        };
        match inner {
            "SQUARE" => Some(Shape::Square { frame }),
            "CIRCLE" => Some(Shape::Circle { frame }),
            "TRI-UP" => Some(Shape::Triangle { direction: 8, frame }),
            "TRI-DOWN" => Some(Shape::Triangle { direction: 2, frame }),
            "TRI-LEFT" => Some(Shape::Triangle { direction: 4, frame }),
            "TRI-RIGHT" => Some(Shape::Triangle { direction: 6, frame }),
            "LINE" if !frame => Some(Shape::Line { thickness: 1 }),
            _ if !frame && inner.starts_with("LINE-") => {
                let thickness: i32 = inner[5..].parse().ok()?;
                (1..=256).contains(&thickness).then_some(Shape::Line { thickness })
            }
            _ if !frame && (inner.starts_with("GRADX-") || inner.starts_with("GRADY-")) => {
                let mut parts = inner[6..].split('-');
                let from = digit_colour(parts.next()?)?;
                let to = digit_colour(parts.next()?)?;
                if parts.next().is_some() {
                    return None;
                }
                Some(Shape::Gradient { vertical: inner.starts_with("GRADY"), from, to })
            }
            _ => None,
        }
    }

    /// Canonical `@shape:` descriptor shared with the Kotlin compositor.
    pub fn descriptor(&self) -> String {
        match self {
            Shape::Square { frame } => format!("square{}", if *frame { "-frame" } else { "" }),
            Shape::Circle { frame } => format!("circle{}", if *frame { "-frame" } else { "" }),
            Shape::Triangle { direction, frame } => {
                let dir = match direction { 2 => "down", 4 => "left", 6 => "right", _ => "up" };
                format!("tri-{dir}{}", if *frame { "-frame" } else { "" })
            }
            Shape::Line { thickness } => format!("line:{thickness}"),
            Shape::Gradient { vertical, from, to } => format!(
                "grad{}:{}:{}:{}:{}:{}:{}",
                if *vertical { "y" } else { "x" },
                from[0], from[1], from[2], to[0], to[1], to[2]
            ),
        }
    }

    pub fn from_descriptor(text: &str) -> Option<Shape> {
        let (kind, rest) = match text.split_once(':') {
            Some((kind, rest)) => (kind, Some(rest)),
            None => (text, None),
        };
        match kind {
            "square" => Some(Shape::Square { frame: false }),
            "square-frame" => Some(Shape::Square { frame: true }),
            "circle" => Some(Shape::Circle { frame: false }),
            "circle-frame" => Some(Shape::Circle { frame: true }),
            "tri-up" | "tri-down" | "tri-left" | "tri-right" => Some(Shape::Triangle {
                direction: match kind { "tri-down" => 2, "tri-left" => 4, "tri-right" => 6, _ => 8 },
                frame: false,
            }),
            "tri-up-frame" | "tri-down-frame" | "tri-left-frame" | "tri-right-frame" => {
                Some(Shape::Triangle {
                    direction: match kind {
                        "tri-down-frame" => 2,
                        "tri-left-frame" => 4,
                        "tri-right-frame" => 6,
                        _ => 8,
                    },
                    frame: true,
                })
            }
            "line" => {
                let thickness: i32 = rest?.parse().ok()?;
                (1..=256).contains(&thickness).then_some(Shape::Line { thickness })
            }
            "gradx" | "grady" => {
                let values: Vec<u8> = rest?.split(':').map(|v| v.parse().ok()).collect::<Option<_>>()?;
                if values.len() != 6 {
                    return None;
                }
                Some(Shape::Gradient {
                    vertical: kind == "grady",
                    from: [values[0], values[1], values[2]],
                    to: [values[3], values[4], values[5]],
                })
            }
            _ => None,
        }
    }

    /// Rasterises at `width`x`height`. A negative width or height flips the
    /// line diagonal; other shapes use the absolute size.
    pub fn rasterise(&self, width: i32, height: i32) -> Option<Image> {
        let w = width.unsigned_abs();
        let h = height.unsigned_abs();
        if !(1..=4096).contains(&w) || !(1..=4096).contains(&h) {
            return None;
        }
        let mut image = Image::new(w, h);
        let white = [255u8, 255, 255, 255];
        let put = |image: &mut Image, x: i32, y: i32, colour: [u8; 4]| {
            if x >= 0 && y >= 0 && (x as u32) < image.width && (y as u32) < image.height {
                let i = ((y as u32 * image.width + x as u32) * 4) as usize;
                image.rgba[i..i + 4].copy_from_slice(&colour);
            }
        };
        match self {
            Shape::Square { frame } => {
                for y in 0..h as i32 {
                    for x in 0..w as i32 {
                        if !frame || x == 0 || y == 0 || x == w as i32 - 1 || y == h as i32 - 1 {
                            put(&mut image, x, y, white);
                        }
                    }
                }
            }
            Shape::Circle { frame } => {
                let (cx, cy) = ((w as f64 - 1.0) / 2.0, (h as f64 - 1.0) / 2.0);
                let (rx, ry) = ((w as f64) / 2.0, (h as f64) / 2.0);
                for y in 0..h as i32 {
                    for x in 0..w as i32 {
                        let d = ((x as f64 - cx) / rx).powi(2) + ((y as f64 - cy) / ry).powi(2);
                        let inside = d <= 1.0;
                        let edge = {
                            let inner = ((x as f64 - cx) / (rx - 1.0).max(0.5)).powi(2)
                                + ((y as f64 - cy) / (ry - 1.0).max(0.5)).powi(2);
                            inside && inner > 1.0
                        };
                        if inside && (!frame || edge) {
                            put(&mut image, x, y, white);
                        }
                    }
                }
            }
            Shape::Triangle { direction, frame } => {
                let (wf, hf) = (w as f64 - 1.0, h as f64 - 1.0);
                let points = match direction {
                    2 => [(0.0, 0.0), (wf, 0.0), (wf / 2.0, hf)],
                    4 => [(wf, 0.0), (wf, hf), (0.0, hf / 2.0)],
                    6 => [(0.0, 0.0), (0.0, hf), (wf, hf / 2.0)],
                    _ => [(wf / 2.0, 0.0), (0.0, hf), (wf, hf)],
                };
                let sign = |a: (f64, f64), b: (f64, f64), p: (f64, f64)| {
                    (p.0 - b.0) * (a.1 - b.1) - (a.0 - b.0) * (p.1 - b.1)
                };
                let inside = |x: i32, y: i32| {
                    let p = (x as f64, y as f64);
                    let d1 = sign(points[0], points[1], p);
                    let d2 = sign(points[1], points[2], p);
                    let d3 = sign(points[2], points[0], p);
                    !((d1 < 0.0 || d2 < 0.0 || d3 < 0.0) && (d1 > 0.0 || d2 > 0.0 || d3 > 0.0))
                };
                for y in 0..h as i32 {
                    for x in 0..w as i32 {
                        if !inside(x, y) {
                            continue;
                        }
                        let edge = !inside(x - 1, y) || !inside(x + 1, y)
                            || !inside(x, y - 1) || !inside(x, y + 1);
                        if !frame || edge {
                            put(&mut image, x, y, white);
                        }
                    }
                }
            }
            Shape::Line { thickness } => {
                // From the picture position to position + size: the diagonal
                // of the box, flipped when exactly one size is negative.
                let flip = (width < 0) != (height < 0);
                let (x0, y0, x1, y1) = if flip {
                    (0, h as i32 - 1, w as i32 - 1, 0)
                } else {
                    (0, 0, w as i32 - 1, h as i32 - 1)
                };
                let steps = (w.max(h) as i32 * 2).max(1);
                let radius = thickness / 2;
                for step in 0..=steps {
                    let x = x0 + (x1 - x0) * step / steps;
                    let y = y0 + (y1 - y0) * step / steps;
                    for dy in -radius..=(thickness - 1 - radius) {
                        for dx in -radius..=(thickness - 1 - radius) {
                            put(&mut image, x + dx, y + dy, white);
                        }
                    }
                }
            }
            Shape::Gradient { vertical, from, to } => {
                for y in 0..h as i32 {
                    for x in 0..w as i32 {
                        let (pos, span) = if *vertical { (y, h as i32 - 1) } else { (x, w as i32 - 1) };
                        let colour = [0, 1, 2].map(|c| {
                            if span <= 0 {
                                from[c]
                            } else {
                                (from[c] as i32 + (to[c] as i32 - from[c] as i32) * pos / span) as u8
                            }
                        });
                        put(&mut image, x, y, [colour[0], colour[1], colour[2], 255]);
                    }
                }
            }
        }
        Some(image)
    }
}

/// `<CUT=X10-150-Y40-300>path` and `<CUT/X10-150/Y40-300>path` crop
/// prefixes. Returns (left, top, right, bottom, path); right/bottom are
/// exclusive pixel bounds as written.
pub fn parse_cut(name: &str) -> Option<(i32, i32, i32, i32, String)> {
    let rest = name.strip_prefix("<CUT")?;
    let (spec, path) = rest.split_once('>')?;
    if path.trim().is_empty() {
        return None;
    }
    let spec = spec.trim_start_matches(['=', '/']);
    let parse_range = |marker: char| -> Option<(i32, i32)> {
        let at = spec.to_ascii_uppercase().find(marker)?;
        let tail = &spec[at + 1..];
        let (first, tail) = tail.split_once('-')?;
        let second: String = tail.chars().take_while(|c| c.is_ascii_digit()).collect();
        Some((first.trim().parse().ok()?, second.parse().ok()?))
    };
    let x_range = parse_range('X');
    let y_range = parse_range('Y');
    let (left, right) = x_range?;
    let (top, bottom) = y_range?;
    if right <= left || bottom <= top || left < 0 || top < 0 {
        return None;
    }
    Some((left, top, right, bottom, path.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shape_names_parse_and_rasterise() {
        assert_eq!(Shape::parse("<SQUARE>FRAME"), Some(Shape::Square { frame: true }));
        assert_eq!(Shape::parse("<TRI-UP><FRAME>"),
            Some(Shape::Triangle { direction: 8, frame: true }));
        assert_eq!(Shape::parse("<LINE-3>"), Some(Shape::Line { thickness: 3 }));
        assert_eq!(Shape::parse("<CIRCLE>"), Some(Shape::Circle { frame: false }));
        let grad = Shape::parse("<GRADX-900-009>").unwrap();
        let image = grad.rasterise(3, 1).unwrap();
        assert_eq!(image.pixel(0, 0), [255, 0, 0, 255]);
        assert_eq!(image.pixel(2, 0), [0, 0, 255, 255]);
        assert_eq!(Shape::from_descriptor(&grad.descriptor()), Some(grad));
        let frame = Shape::Square { frame: true }.rasterise(4, 4).unwrap();
        assert_eq!(frame.pixel(0, 0)[3], 255);
        assert_eq!(frame.pixel(1, 1)[3], 0);
        let tri = Shape::Triangle { direction: 8, frame: false }.rasterise(5, 5).unwrap();
        assert_eq!(tri.pixel(2, 0)[3], 255);
        assert_eq!(tri.pixel(0, 0)[3], 0);
        let line = Shape::Line { thickness: 1 }.rasterise(4, -4).unwrap();
        assert_eq!(line.pixel(0, 3)[3], 255);
        assert_eq!(line.pixel(3, 0)[3], 255);
        assert!(Shape::parse("<LINE-0>").is_none());
        assert!(Shape::parse("window.png").is_none());
    }

    #[test]
    fn cut_prefix_parses_both_forms() {
        assert_eq!(
            parse_cut("<CUT=X10-150-Y40-300>Picture/a.jpg"),
            Some((10, 40, 150, 300, "Picture/a.jpg".to_string())),
        );
        assert_eq!(
            parse_cut("<CUT/X40-140/Y50-150>Picture/Face1.png"),
            Some((40, 50, 140, 150, "Picture/Face1.png".to_string())),
        );
        assert!(parse_cut("<CUT=X10-5-Y40-300>a.png").is_none());
    }

    #[test]
    fn effect_colour_combines_with_base_before_clamping_and_preserves_alpha() {
        let mut picture=PictureDraw::new(1,0,0);
        picture.colour=(200,100,100);
        picture.effect_colour_offset=[-200,-50,100];
        assert_eq!(picture.correct_colour([100,100,200,128]),[154,50,255,128]);
    }

    fn solid(w: u32, h: u32, rgba: [u8; 4]) -> Image {
        let mut image = Image::new(w, h);
        for chunk in image.rgba.chunks_exact_mut(4) {
            chunk.copy_from_slice(&rgba);
        }
        image
    }

    // --- anchors ---------------------------------------------------------

    #[test]
    fn all_seven_anchor_codes_map_to_distinct_anchors() {
        let codes: Vec<Anchor> = (0..=6).map(Anchor::from_code).collect();
        assert_eq!(
            codes,
            vec![
                Anchor::TopLeft,
                Anchor::Center,
                Anchor::BottomLeft,
                Anchor::TopRight,
                Anchor::BottomRight,
                Anchor::CenterTop,
                Anchor::CenterBottom,
            ]
        );
    }

    #[test]
    fn each_anchor_places_a_100x40_picture_at_the_documented_corner() {
        // (x, y) is the anchor point; the picture's top-left is derived from it.
        let cases = [
            (Anchor::TopLeft, (100, 200)),
            (Anchor::Center, (50, 180)),
            (Anchor::BottomLeft, (100, 160)),
            (Anchor::TopRight, (0, 200)),
            (Anchor::BottomRight, (0, 160)),
            (Anchor::CenterTop, (50, 200)),
            (Anchor::CenterBottom, (50, 160)),
        ];
        for (anchor, expected) in cases {
            assert_eq!(
                anchor.top_left(100, 200, 100, 40),
                expected,
                "anchor {anchor:?}"
            );
        }
    }

    #[test]
    fn an_unknown_anchor_code_falls_back_to_top_left() {
        assert_eq!(Anchor::from_code(99), Anchor::TopLeft);
        assert_eq!(Anchor::from_code(-1), Anchor::TopLeft);
    }

    #[test]
    fn copy_and_move_picture_id_follow_the_slot_rules() {
        let mut source = PictureSpec::new(5, "a.png".into(), 10, 20, 0);
        source.shift_x = 7;
        source.correction_opacity = -30;
        let mut specs = vec![source, PictureSpec::new(6, "b.png".into(), 0, 0, 0)];
        // Copy 5 into 6..=7: source stays, destinations lose the
        // draw shift and corrections.
        let changed = copy_picture_id(&mut specs, 7, 6, 5, false);
        assert_eq!(changed, vec![6, 7]);
        assert_eq!(specs.iter().map(|p| p.slot).collect::<Vec<_>>(), vec![5, 6, 7]);
        let copied = specs.iter().find(|p| p.slot == 6).unwrap();
        assert_eq!(copied.name, "a.png");
        assert_eq!((copied.shift_x, copied.correction_opacity), (0, 0));
        // Move 5 into 8: the source outside the range is deleted.
        let changed = copy_picture_id(&mut specs, 8, 8, 5, true);
        assert_eq!(changed, vec![8, 5]);
        assert!(specs.iter().all(|p| p.slot != 5));
        // Missing source and self-copy are no-ops.
        assert!(copy_picture_id(&mut specs, 1, 2, 99, false).is_empty());
        assert!(copy_picture_id(&mut specs, 8, 8, 8, true).is_empty());
        assert!(specs.iter().any(|p| p.slot == 8));
    }

    // --- zoom ------------------------------------------------------------

    #[test]
    fn per_axis_zoom_applies_when_unrotated() {
        let mut p = PictureDraw::new(1, 0, 0);
        p.zoom_x = 200;
        p.zoom_y = 50;
        assert_eq!(p.effective_zoom(), (2.0, 0.5));
    }

    #[test]
    fn per_axis_zoom_is_ignored_when_rotated() {
        // Documented rule: rotation and separate X/Y zoom cannot both apply.
        let mut p = PictureDraw::new(1, 0, 0);
        p.zoom_x = 200;
        p.zoom_y = 50;
        p.angle_tenths = 450;
        assert_eq!(p.effective_zoom(), (2.0, 2.0));
    }

    #[test]
    fn a_rotation_that_wraps_to_zero_is_not_treated_as_rotated() {
        let mut p = PictureDraw::new(1, 0, 0);
        p.angle_tenths = 3600;
        assert!(!p.is_rotated());
        p.angle_tenths = -3600;
        assert!(!p.is_rotated());
        p.angle_tenths = 450;
        assert!(p.is_rotated());
    }

    // --- blends ----------------------------------------------------------

    #[test]
    fn normal_blend_replaces_the_destination() {
        let out = blend([10, 20, 30, 255], [200, 100, 50, 255], BLEND_NORMAL);
        assert_eq!(out, [200, 100, 50, 255]);
    }

    #[test]
    fn add_blend_sums_and_clamps() {
        assert_eq!(blend([10, 20, 30, 255], [5, 6, 7, 255], BLEND_ADD), [15, 26, 37, 255]);
        assert_eq!(
            blend([250, 250, 250, 255], [50, 50, 50, 255], BLEND_ADD),
            [255, 255, 255, 255]
        );
    }

    #[test]
    fn subtract_blend_differences_and_clamps_at_zero() {
        assert_eq!(blend([100, 100, 100, 255], [40, 60, 80, 255], BLEND_SUBTRACT), [60, 40, 20, 255]);
        assert_eq!(
            blend([10, 10, 10, 255], [50, 50, 50, 255], BLEND_SUBTRACT),
            [0, 0, 0, 255]
        );
    }

    #[test]
    fn multiply_blend_scales_by_255() {
        assert_eq!(blend([255, 128, 0, 255], [128, 128, 255, 255], BLEND_MULTIPLY), [128, 64, 0, 255]);
    }

    #[test]
    fn a_transparent_source_leaves_the_destination_untouched() {
        assert_eq!(blend([1, 2, 3, 255], [9, 9, 9, 0], BLEND_ADD), [1, 2, 3, 255]);
    }

    #[test]
    fn a_half_transparent_add_only_half_adds() {
        // (200*128 + 0*127)/255 = 100
        let out = blend([0, 0, 0, 255], [200, 200, 200, 128], BLEND_ADD);
        assert_eq!(out[0], 100);
    }

    // --- colour correction ----------------------------------------------

    #[test]
    fn the_engine_channel_conversion_matches_the_decompiled_arithmetic() {
        // (v - 100) * 2.55, truncated toward zero.
        assert_eq!(engine_colour_channel(100), 0);
        assert_eq!(engine_colour_channel(120), 51);
        assert_eq!(engine_colour_channel(80), -51);
        assert_eq!(engine_colour_channel(150), 127);
        // Endpoints are 254/-254, not 255/-255: 2.55 is not representable and the
        // engine truncates with `(int)`.
        assert_eq!(engine_colour_channel(0), -254);
        assert_eq!(engine_colour_channel(200), 254);
        // Out of range cannot exceed what a legal endpoint produces.
        assert_eq!(engine_colour_channel(1000), 254);
        assert_eq!(engine_colour_channel(-1000), -254);
    }

    #[test]
    fn colour_correction_uses_the_engines_percent_scale() {
        // 100 is neutral: a no-op.
        assert_eq!(
            apply_colour_correction([100, 100, 100, 255], 100, 100, 100),
            [100, 100, 100, 255]
        );
        // 120 -> +51 on every channel.
        assert_eq!(
            apply_colour_correction([100, 100, 100, 255], 120, 120, 120),
            [151, 151, 151, 255]
        );
        // 80 -> -51.
        assert_eq!(
            apply_colour_correction([100, 100, 100, 255], 80, 80, 80),
            [49, 49, 49, 255]
        );
    }

    #[test]
    fn colour_correction_is_per_channel_and_clamps_at_the_ends() {
        // Only red corrected upward: it clamps, the others are untouched.
        assert_eq!(
            apply_colour_correction([250, 5, 128, 255], 200, 100, 100),
            [255, 5, 128, 255]
        );
        // Only green corrected downward: it clamps at 0.
        assert_eq!(
            apply_colour_correction([250, 5, 128, 255], 100, 0, 100),
            [250, 0, 128, 255]
        );
    }

    // --- 9-slice ---------------------------------------------------------

    #[test]
    fn nine_slice_produces_nine_rectangles() {
        let slices = nine_slice(90, 60, 10, 20, 200, 120, 30, 20);
        assert_eq!(slices.len(), 9);
    }

    #[test]
    fn nine_slice_corners_keep_their_source_size() {
        let slices = nine_slice(90, 60, 0, 0, 300, 200, 30, 20);
        // Top-left corner: source 30x20, destination also 30x20.
        let tl = slices[0];
        assert_eq!(tl.src_right - tl.src_left, 30);
        assert_eq!(tl.src_bottom - tl.src_top, 20);
        assert_eq!(tl.dst_right - tl.dst_left, 30);
        assert_eq!(tl.dst_bottom - tl.dst_top, 20);
        // Centre stretches: source 30x20, destination fills the gap.
        let centre = slices[4];
        assert_eq!(centre.dst_right - centre.dst_left, 300 - 60);
        assert_eq!(centre.dst_bottom - centre.dst_top, 200 - 40);
    }

    #[test]
    fn nine_slice_clamps_corners_that_would_overlap() {
        // corner 100 on a 90-wide source clamps to 45 (half).
        let slices = nine_slice(90, 60, 0, 0, 300, 200, 100, 100);
        let tl = slices[0];
        assert_eq!(tl.src_right - tl.src_left, 45);
        assert_eq!(tl.src_bottom - tl.src_top, 30);
    }

    // --- drawing ---------------------------------------------------------

    #[test]
    fn a_picture_draws_at_its_anchor() {
        let mut frame = solid(40, 40, [0, 0, 0, 255]);
        let sheet = solid(10, 10, [255, 0, 0, 255]);
        let mut p = PictureDraw::new(1, 20, 20);
        p.anchor = Anchor::TopLeft;
        draw_picture(&mut frame, &sheet, &p);
        assert_eq!(frame.pixel(20, 20), [255, 0, 0, 255]);
        assert_eq!(frame.pixel(29, 29), [255, 0, 0, 255]);
        assert_eq!(frame.pixel(30, 30), [0, 0, 0, 255], "outside the picture");
        assert_eq!(frame.pixel(19, 19), [0, 0, 0, 255]);
    }

    #[test]
    fn a_centred_picture_straddles_the_anchor() {
        let mut frame = solid(40, 40, [0, 0, 0, 255]);
        let sheet = solid(10, 10, [0, 255, 0, 255]);
        let mut p = PictureDraw::new(1, 20, 20);
        p.anchor = Anchor::Center;
        draw_picture(&mut frame, &sheet, &p);
        // 10x10 centred on (20,20) covers 15..24.
        assert_eq!(frame.pixel(15, 15), [0, 255, 0, 255]);
        assert_eq!(frame.pixel(24, 24), [0, 255, 0, 255]);
        assert_eq!(frame.pixel(14, 20), [0, 0, 0, 255]);
    }

    #[test]
    fn zoom_scales_the_drawn_extent() {
        let mut frame = solid(40, 40, [0, 0, 0, 255]);
        let sheet = solid(4, 4, [0, 0, 255, 255]);
        let mut p = PictureDraw::new(1, 0, 0);
        p.zoom_x = 200;
        p.zoom_y = 200;
        draw_picture(&mut frame, &sheet, &p);
        // 4x4 at 200% covers 0..7.
        assert_eq!(frame.pixel(7, 7), [0, 0, 255, 255]);
        assert_eq!(frame.pixel(8, 8), [0, 0, 0, 255]);
    }

    #[test]
    fn opacity_scales_alpha() {
        let mut frame = solid(20, 20, [0, 0, 0, 255]);
        let sheet = solid(10, 10, [255, 255, 255, 255]);
        let mut p = PictureDraw::new(1, 0, 0);
        p.opacity = 128;
        p.blend = BLEND_NORMAL;
        draw_picture(&mut frame, &sheet, &p);
        // 255 * 128/255 = 128 alpha, blended over black gives ~128.
        let px = frame.pixel(0, 0);
        assert!(px[0] >= 126 && px[0] <= 130, "got {px:?}");
    }

    #[test]
    fn a_rotated_picture_covers_the_expected_diagonal_extent() {
        let mut frame = solid(60, 60, [0, 0, 0, 255]);
        // 20x4 bar rotated 90 degrees should become tall and thin.
        let sheet = solid(20, 4, [255, 0, 0, 255]);
        let mut p = PictureDraw::new(1, 30, 30);
        p.anchor = Anchor::Center;
        p.angle_tenths = 900; // 90 degrees
        draw_picture(&mut frame, &sheet, &p);
        // Report the actual extent instead of guessing a pixel.
        let mut min_y = i32::MAX;
        let mut max_y = i32::MIN;
        let mut min_x = i32::MAX;
        let mut max_x = i32::MIN;
        for y in 0..60u32 {
            for x in 0..60u32 {
                if frame.pixel(x, y) == [255, 0, 0, 255] {
                    min_y = min_y.min(y as i32);
                    max_y = max_y.max(y as i32);
                    min_x = min_x.min(x as i32);
                    max_x = max_x.max(x as i32);
                }
            }
        }
        eprintln!("ROT extent x={min_x}..{max_x} y={min_y}..{max_y}");
        // A 20x4 bar rotated 90 degrees about its centre becomes 4 wide and 20 tall.
        assert!(
            max_y - min_y >= 16,
            "rotated bar must be tall: y={min_y}..{max_y}"
        );
        assert!(
            max_x - min_x <= 8,
            "rotated bar must be narrow: x={min_x}..{max_x}"
        );
    }

    #[test]
    fn pictures_draw_in_slot_order_with_higher_on_top() {
        let mut frame = solid(20, 20, [0, 0, 0, 255]);
        let red = solid(20, 20, [255, 0, 0, 255]);
        let blue = solid(20, 20, [0, 0, 255, 255]);
        let mut low = PictureDraw::new(1, 0, 0);
        low.slot = 1;
        let mut high = PictureDraw::new(2, 0, 0);
        high.slot = 9;
        // Deliberately pass them out of order.
        draw_pictures(&mut frame, &[(high, blue), (low, red)]);
        assert_eq!(frame.pixel(5, 5), [0, 0, 255, 255], "the higher slot wins");
    }

    // --- free transform --------------------------------------------------

    #[test]
    fn a_rect_free_transform_matches_a_plain_rectangle() {
        let quad = FreeTransform::from_rect(10, 20, 30, 40);
        assert_eq!(quad.bounds(), (10, 20, 40, 60));
        assert!(quad.contains(20, 30));
        assert!(!quad.contains(9, 30));
        assert!(!quad.contains(41, 30));
    }

    #[test]
    fn a_skewed_quad_excludes_points_outside_it() {
        // Trapezoid: top edge narrower than the bottom.
        let quad = FreeTransform {
            top_left: (30, 0),
            top_right: (70, 0),
            bottom_right: (100, 100),
            bottom_left: (0, 100),
        };
        assert!(quad.contains(50, 50), "centre must be inside");
        assert!(!quad.contains(5, 0), "outside the narrow top edge");
        assert!(quad.contains(5, 95), "inside near the wide bottom edge");
        assert!(!quad.contains(50, 101), "below the quad");
    }

    #[test]
    fn a_free_transform_draws_inside_its_quad_only() {
        let mut frame = solid(200, 200, [0, 0, 0, 255]);
        let sheet = solid(20, 20, [0, 255, 0, 255]);
        let mut p = PictureDraw::new(1, 0, 0);
        p.free_transform = Some(FreeTransform {
            top_left: (50, 50),
            top_right: (120, 50),
            bottom_right: (150, 150),
            bottom_left: (20, 150),
        });
        draw_picture(&mut frame, &sheet, &p);
        assert_eq!(frame.pixel(85, 100), [0, 255, 0, 255], "centre painted");
        assert_eq!(frame.pixel(5, 5), [0, 0, 0, 255], "outside untouched");
    }

    #[test]
    fn a_free_transformed_picture_honours_opacity() {
        let mut frame = solid(100, 100, [0, 0, 0, 255]);
        let sheet = solid(10, 10, [255, 255, 255, 255]);
        let mut p = PictureDraw::new(1, 0, 0);
        p.opacity = 128;
        p.free_transform = Some(FreeTransform::from_rect(10, 10, 60, 60));
        draw_picture(&mut frame, &sheet, &p);
        let px = frame.pixel(40, 40);
        assert!(px[0] >= 120 && px[0] <= 136, "got {px:?}");
    }

    // --- tween timing ----------------------------------------------------

    #[test]
    fn a_tween_interpolates_opacity_and_zoom_over_its_frames() {
        let mut t = Tween {
            opacity_from: 0,
            opacity_to: 200,
            zoom_from: 100,
            zoom_to: 200,
            pattern_step: 0,
            frames_left: 4,
            frames_total: 4,
            delay_frames: 0,
        };
        // Frame 1 of 4: done = 1.
        let (o1, z1) = t.advance(0, 100);
        assert_eq!(o1, 50, "100 * 1 / 4 of the way");
        assert_eq!(z1, 125, "100 + 100 * 1 / 4");
        let (o2, _) = t.advance(o1, z1);
        assert_eq!(o2, 100);
        let (o3, _) = t.advance(o2, z1);
        assert_eq!(o3, 150);
        // Final frame snaps to the target exactly.
        let (o4, z4) = t.advance(o3, z1);
        assert_eq!((o4, z4), (200, 200));
        assert_eq!(t.frames_left, 0);
        assert!(!t.is_active());
    }

    #[test]
    fn the_delay_holds_the_start_values_before_the_tween_begins() {
        // 発動ディレイ: the picture must not move for delay_frames frames.
        let mut t = Tween {
            opacity_from: 0,
            opacity_to: 100,
            zoom_from: 100,
            zoom_to: 100,
            pattern_step: 0,
            frames_left: 2,
            frames_total: 2,
            delay_frames: 3,
        };
        for frame in 0..3 {
            let (o, z) = t.advance(7, 7);
            assert_eq!((o, z), (7, 7), "frame {frame} must hold the start values");
        }
        assert_eq!(t.frames_left, 2, "the tween itself has not started yet");
        let (o, _) = t.advance(7, 7);
        assert_eq!(o, 50, "the tween starts after the delay");
    }

    #[test]
    fn an_inactive_tween_reports_itself_done() {
        let t = Tween {
            opacity_from: 0,
            opacity_to: 0,
            zoom_from: 100,
            zoom_to: 100,
            pattern_step: 0,
            frames_left: 0,
            frames_total: 0,
            delay_frames: 0,
        };
        assert!(!t.is_active());
    }

    #[test]
    fn a_zero_frame_tween_snaps_to_its_target() {
        let mut t = Tween {
            opacity_from: 10,
            opacity_to: 250,
            zoom_from: 100,
            zoom_to: 100,
            pattern_step: 0,
            frames_left: 0,
            frames_total: 0,
            delay_frames: 0,
        };
        assert_eq!(t.advance(10, 100), (250, 100));
    }

    #[test]
    fn a_picture_outside_the_frame_is_clipped_without_panicking() {
        let mut frame = solid(10, 10, [0, 0, 0, 255]);
        let sheet = solid(20, 20, [255, 255, 0, 255]);
        let p = PictureDraw::new(1, -50, -50);
        draw_picture(&mut frame, &sheet, &p);
        let q = PictureDraw::new(2, 100, 100);
        draw_picture(&mut frame, &sheet, &q);
        // Nothing changed.
        assert_eq!(frame.pixel(0, 0), [0, 0, 0, 255]);
    }

    // --- picture spec ----------------------------------------------------

    #[test]
    fn spec_decodes_opacity_zoom_angle_anchor_and_blend_from_params() {
        // option: anchor 1 (centre) <<12 | blend 1 (add) <<8
        let params = [0x1100, 7, 0, 2, 3, 4, 128, 30, 40, 200, 450,
            0, 0, 0, 0, 120, 100, 80];
        let spec = PictureSpec::from_params(&params, "a.png".into());
        assert_eq!((spec.slot, spec.x, spec.y), (7, 30, 40));
        assert_eq!(spec.anchor(), Anchor::Center);
        assert_eq!(spec.blend(), BLEND_ADD);
        assert_eq!(spec.opacity, 128);
        assert_eq!((spec.zoom_x, spec.zoom_y), (200, 200));
        assert_eq!(spec.angle_tenths, 450);
        assert_eq!((spec.columns, spec.rows, spec.pattern), (2, 3, 3));
        assert_eq!(spec.colour, (120, 100, 80));
        let draw = spec.to_draw();
        assert_eq!((draw.opacity, draw.zoom_x, draw.angle_tenths, draw.blend),
            (128, 200, 450, BLEND_ADD));
    }

    #[test]
    fn spec_short_form_uses_documented_defaults() {
        let spec = PictureSpec::from_params(&[0, 1], "a.png".into());
        assert_eq!((spec.opacity, spec.zoom_x, spec.angle_tenths), (255, 100, 0));
        // Out-of-range sentinels fall back rather than clamping to extremes.
        let spec = PictureSpec::from_params(
            &[0, 1, 0, 1, 1, 1, -1_000_000, 0, 0, 99_999, 0], "a.png".into());
        assert_eq!((spec.opacity, spec.zoom_x), (255, 100));
    }

    #[test]
    fn spec_pipe_legacy_and_extended_forms_parse() {
        let legacy = PictureSpec::parse_pipe(&["3", "a.png", "10", "20", "4096"]).unwrap();
        assert_eq!((legacy.opacity, legacy.zoom_x, legacy.angle_tenths), (255, 100, 0));
        let full = PictureSpec::parse_pipe(&["3", "a.png", "10", "20", "4352",
            "2", "2", "1", "64", "150", "50", "900", "100", "100", "100", "0"]).unwrap();
        assert_eq!(full.anchor(), Anchor::Center);
        assert_eq!(full.blend(), BLEND_ADD);
        assert_eq!((full.opacity, full.zoom_x, full.zoom_y, full.angle_tenths),
            (64, 150, 50, 900));
        assert_eq!(full.z_order, 0);
        // The filter stack sits at index 18 (the caller's to read);
        // the z-order after it lands on the spec and its draw.
        let styled = PictureSpec::parse_pipe(&["3", "a.png", "10", "20", "0",
            "1", "1", "0", "255", "100", "100", "0", "100", "100", "100", "0",
            "0", "0", "26:100:155:0:255", "-2"]).unwrap();
        assert_eq!(styled.z_order, -2);
        assert_eq!(styled.to_draw().z_order, -2);
        assert!(PictureSpec::parse_pipe(&["3", "a.png"]).is_none());
    }

    #[test]
    fn pipe_spec_carries_the_easy_window_box() {
        // The Kotlin scene spec for the 19500 message frame: without
        // the trailing box the Rust compositor drew the 60x60 tile at
        // native size and never detected the native window.
        let frame = PictureSpec::parse_pipe(&[
            "19500", "window.png", "640", "600", "4096", "1", "1", "0",
            "255", "100", "100", "0", "100", "100", "100", "4", "1010", "210",
        ])
        .unwrap();
        assert_eq!(frame.window_size, Some((1010, 210)));
        assert_eq!(frame.display_type, 4);
        assert_eq!(frame.to_draw().target_size, Some((1010, 210)));
        // A text picture's fill size is not a window box.
        let text = PictureSpec::parse_pipe(&[
            "2", "@text:61", "0", "0", "0", "1", "1", "0",
            "255", "100", "100", "0", "100", "100", "100", "0", "300", "40",
        ])
        .unwrap();
        assert_eq!(text.window_size, None);
    }

    #[test]
    fn spec_same_blend_and_zoom_resolve_against_previous() {
        let mut previous = PictureSpec::new(1, "a.png".into(), 0, 0, BLEND_ADD << 8);
        previous.zoom_x = 200;
        previous.zoom_y = 50;
        // blend 0xF (same) and zoom mode 4 (same)
        let mut next = PictureSpec::new(1, "b.png".into(), 0, 0,
            (BLEND_SAME << 8) | (ZOOM_SAME << 20));
        next.resolve_same(Some(&previous));
        assert_eq!(next.blend(), BLEND_ADD);
        assert_eq!((next.zoom_x, next.zoom_y), (200, 50));
        let mut orphan = PictureSpec::new(1, "b.png".into(), 0, 0, BLEND_SAME << 8);
        orphan.resolve_same(None);
        assert_eq!(orphan.blend(), BLEND_NORMAL);
    }

    #[test]
    fn spec_move_keeps_sheet_and_applies_relative_offset() {
        let mut shown = PictureSpec::from_params(
            &[0x1000, 5, 0, 2, 1, 2, 255, 100, 100, 100, 0], "sheet.png".into());
        // Move: relative bit 16, anchor centre, opacity 90, zoom 200, angle 900.
        let incoming = PictureSpec::from_params(
            &[0x1_1000, 5, 0, 1, 1, 1, 90, 10, -5, 200, 900], String::new());
        shown.apply_move(&incoming);
        assert_eq!((shown.x, shown.y), (110, 95));
        assert_eq!(shown.name, "sheet.png");
        assert_eq!((shown.columns, shown.pattern), (2, 1));
        assert_eq!((shown.opacity, shown.zoom_x, shown.angle_tenths), (90, 200, 900));
        assert_eq!(shown.anchor(), Anchor::Center);
    }

    #[test]
    fn window_picture_carries_its_pixel_box_and_move_keeps_anchor() {
        let mut shown = PictureSpec::from_params(
            &[4160, 19500, 5, 1010, 210, 1, 255, 760, 840, 100, 0],
            "window.png".into());
        assert_eq!(shown.window_size, Some((1010, 210)));
        assert_eq!(shown.display_type, 4);
        assert_eq!(shown.anchor(), Anchor::Center);
        // Move with anchor code 0 keeps the shown anchor.
        let incoming = PictureSpec::from_params(
            &[4198145, 19500, 5, 0, 0, -1_000_000, -1_000_000, 760, 600, -1_000_000, 0],
            String::new());
        shown.apply_move(&incoming);
        assert_eq!((shown.x, shown.y), (760, 600));
        assert_eq!(shown.anchor(), Anchor::Center);
        assert_eq!(shown.to_draw().target_size, Some((1010, 210)));
    }

    #[test]
    fn move_sentinels_keep_opacity_zoom_and_angle() {
        let mut shown = PictureSpec::from_params(
            &[0, 5, 0, 1, 1, 1, 128, 100, 100, 50, 900], "a.png".into());
        // The common move form: pattern/opacity/zoom/angle all carry the
        // -1000000 "same as before" sentinel.
        let incoming = PictureSpec::from_params(
            &[1, 5, 0, 0, 0, SAME_AS_BEFORE, SAME_AS_BEFORE, 200, 150,
              SAME_AS_BEFORE, SAME_AS_BEFORE, 0, 16_777_216, 10],
            String::new());
        assert_eq!((incoming.duration, incoming.delay), (0, 10));
        shown.apply_move(&incoming);
        assert_eq!((shown.x, shown.y), (200, 150));
        assert_eq!((shown.opacity, shown.zoom_x, shown.angle_tenths), (128, 50, 900));
    }

    #[test]
    fn show_move_timing_and_relative_show_use_their_own_operands() {
        // Duration is params[2] and delay params[13]; the short move
        // form carries no extended operands at all.
        let dash = PictureSpec::from_params(
            &[1, 7, 10, 0, 0, 7, 255, 120, 40, 200, 0], String::new());
        assert_eq!((dash.duration, dash.delay), (10, 0));
        let staggered = PictureSpec::from_params(
            &[1, 7, 5, 0, 0, 1, 255, 120, 40, 100, 0, 0, 16_777_216, 3],
            String::new());
        assert_eq!((staggered.duration, staggered.delay), (5, 3));
        // A relative show at (0, 0) keeps the slot's current position.
        let shown = PictureSpec::from_params(
            &[4112, 7, 0, 6, 4, 7, 255, 840, 260, 200, 0], "a.png".into());
        let mut attack = PictureSpec::from_params(
            &[69648, 7, 0, 6, 4, 9, 255, 0, 0, 200, 0], "b.png".into());
        attack.resolve_relative(Some(&shown));
        assert_eq!((attack.x, attack.y), (840, 260));
        assert!(!attack.relative());
    }

    #[test]
    fn separate_zoom_reads_zoom_y_and_pipe_carries_window_box() {
        // Zoom mode 3 (different) at bits 20..23, zoomY at params[18].
        let mut params = vec![3 << 20, 5, 0, 1, 1, 1, 255, 0, 0, 200, 0,
            0, 0, 0, 0, 100, 100, 100, 50];
        let spec = PictureSpec::from_params(&params, "a.png".into());
        assert_eq!((spec.zoom_x, spec.zoom_y), (200, 50));
        params[9] = SAME_AS_BEFORE;
        let mut shown = PictureSpec::new(5, "a.png".into(), 0, 0, 0);
        shown.zoom_x = 80;
        shown.zoom_y = 90;
        let mut incoming = PictureSpec::from_params(&params, String::new());
        incoming.resolve_same(Some(&shown));
        assert_eq!((incoming.zoom_x, incoming.zoom_y), (80, 50));

        let pipe = PictureSpec::parse_pipe(&["3", "window.png", "10", "20", "4096",
            "1", "1", "0", "255", "100", "100", "0", "100", "100", "100", "4",
            "640", "200"]).unwrap();
        assert_eq!(pipe.window_size, Some((640, 200)));
        assert_eq!(pipe.display_type, 4);
    }

    #[test]
    fn window_box_scales_with_zoom() {
        let mut frame = solid(40, 40, [0, 0, 0, 255]);
        let sheet = solid(6, 6, [255, 0, 0, 255]);
        let mut p = PictureDraw::new(1, 0, 0);
        p.display_type = 4;
        p.target_size = Some((10, 10));
        p.zoom_x = 200;
        p.zoom_y = 100;
        draw_picture(&mut frame, &sheet, &p);
        assert_eq!(frame.pixel(19, 9), [255, 0, 0, 255]);
        assert_eq!(frame.pixel(20, 9), [0, 0, 0, 255]);
        assert_eq!(frame.pixel(19, 10), [0, 0, 0, 255]);
    }

    #[test]
    fn zero_zoom_and_zero_opacity_draw_nothing() {
        let sheet = solid(4, 4, [255, 0, 0, 255]);
        for (zoom, opacity) in [(0, 255), (100, 0), (-50, 255)] {
            let mut frame = solid(10, 10, [0, 0, 0, 255]);
            let mut p = PictureDraw::new(1, 0, 0);
            p.zoom_x = zoom;
            p.zoom_y = zoom;
            p.opacity = opacity;
            draw_picture(&mut frame, &sheet, &p);
            assert_eq!(frame.pixel(0, 0), [0, 0, 0, 255], "zoom={zoom} opacity={opacity}");
        }
    }

    #[test]
    fn rotated_picture_turns_about_its_anchor_not_its_centre() {
        // 20x4 bar anchored top-left at (30,30), rotated 90 degrees: it must
        // extend downward from the anchor, not straddle it.
        let mut frame = solid(80, 80, [0, 0, 0, 255]);
        let sheet = solid(20, 4, [255, 0, 0, 255]);
        let mut p = PictureDraw::new(1, 30, 30);
        p.anchor = Anchor::TopLeft;
        p.angle_tenths = 900;
        draw_picture(&mut frame, &sheet, &p);
        let ys: Vec<i32> = (0..80).filter(|y| (0..80).any(|x| frame.pixel(x, *y as u32) == [255, 0, 0, 255])).collect();
        assert!(!ys.is_empty());
        assert!(*ys.iter().min().unwrap() >= 28, "nothing above the anchor: {ys:?}");
        assert!(*ys.iter().max().unwrap() >= 44, "bar extends below: {ys:?}");
    }
}
