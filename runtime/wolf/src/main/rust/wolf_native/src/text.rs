//! Text rendering for messages, choices and picture text.
//!
//! The original draws messages **in-frame** (there is no separate window layer),
//! so a renderer without text cannot show dialogue at all — which is why this is a
//! prerequisite for switching the app to the Rust loop.
//!
//! Two pieces:
//!
//! * [`Font`] wraps `ttf-parser` for glyph outlines and metrics. The deployment
//!   ships `rounded-mplus-1p-regular.ttf`.
//! * [`TextStyle`] / [`draw_text`] rasterize and composite, with the line breaking,
//!   wrapping and per-line advance the message box needs.
//!
//! Glyph coverage is cached as bitmaps: rasterizing an outline per frame for every
//! character would be far too slow, and a message box redraws many times per second.

use std::collections::HashMap;

use ttf_parser::Face;

use crate::png::Image;

/// A loaded font.
pub struct Font {
    /// Raw font bytes, kept alive because `Face` borrows them.
    data: Vec<u8>,
    /// Face index inside a `.ttc` collection; 0 for a plain font file.
    face_index: u32,
    /// Sub-fonts for `\font[1]`..`\font[3]`, when the deployment or the
    /// system provided a face matching the name `Game.dat` declares.
    /// A missing slot draws with the main font.
    sub_fonts: [Option<Box<Font>>; 3],
    /// Pixel size the outlines are rasterized at.
    size: f32,
    /// Advance and ascent/descent, in pixels.
    ascent: f32,
    descent: f32,
    line_gap: f32,
    /// Cached glyph coverage bitmaps, keyed by character.
    glyphs: HashMap<char, Glyph>,
    /// Cached resized copies for inline `\f[n]` sizes, keyed by whole pixels.
    variants: HashMap<i32, Box<Font>>,
}

/// A rasterized glyph: an 8-bit coverage mask plus its placement.
#[derive(Debug, Clone)]
pub struct Glyph {
    pub width: u32,
    pub height: u32,
    /// Distance from the pen position to the glyph's left edge.
    pub bearing_x: i32,
    /// Distance from the baseline up to the glyph's top edge.
    pub bearing_y: i32,
    /// Horizontal advance in pixels.
    pub advance: f32,
    /// `width * height` coverage values, 0..255.
    pub mask: Vec<u8>,
}

impl Glyph {
    fn empty(advance: f32) -> Self {
        Self {
            width: 0,
            height: 0,
            bearing_x: 0,
            bearing_y: 0,
            advance,
            mask: Vec::new(),
        }
    }
}

impl Font {
    /// Loads a font file at a pixel size.
    pub fn load(path: &std::path::Path, size: f32) -> Result<Self, String> {
        let data = std::fs::read(path).map_err(|e| format!("font {}: {e}", path.display()))?;
        Self::from_bytes(data, size)
    }

    pub fn from_bytes(data: Vec<u8>, size: f32) -> Result<Self, String> {
        Self::from_bytes_at(data, size, 0)
    }

    /// Loads face `face_index` of a font file (`.ttc` collections hold
    /// several faces; a plain file has only face 0).
    pub fn from_bytes_at(data: Vec<u8>, size: f32, face_index: u32) -> Result<Self, String> {
        let face = Face::parse(&data, face_index).map_err(|e| format!("font parse: {e}"))?;
        let units = face.units_per_em() as f32;
        let scale = size / units;
        Ok(Self {
            ascent: face.ascender() as f32 * scale,
            descent: -face.descender() as f32 * scale,
            line_gap: face.line_gap() as f32 * scale,
            size,
            data,
            face_index,
            sub_fonts: [None, None, None],
            glyphs: HashMap::new(),
            variants: HashMap::new(),
        })
    }

    /// Number of faces in a font file: the collection size for `.ttc`,
    /// 1 for a plain font, 0 when the bytes are not a font at all.
    pub fn face_count(data: &[u8]) -> u32 {
        ttf_parser::fonts_in_collection(data).unwrap_or(1)
    }

    /// Family/full/PostScript names this face answers to, for matching
    /// the font names `Game.dat` declares (which are face names, not
    /// file names).
    pub fn names(&self) -> Vec<String> {
        let Ok(face) = Face::parse(&self.data, self.face_index) else {
            return Vec::new();
        };
        let mut names = Vec::new();
        for name in face.names() {
            if matches!(
                name.name_id,
                ttf_parser::name_id::FAMILY
                    | ttf_parser::name_id::FULL_NAME
                    | ttf_parser::name_id::TYPOGRAPHIC_FAMILY
                    | ttf_parser::name_id::POST_SCRIPT_NAME
            ) {
                if let Some(text) = name.to_string() {
                    let text = text.trim().to_string();
                    if !text.is_empty() && !names.contains(&text) {
                        names.push(text);
                    }
                }
            }
        }
        names
    }

    /// True when this face is the one `wanted` names (case-insensitive).
    pub fn matches_name(&self, wanted: &str) -> bool {
        let wanted = wanted.trim();
        !wanted.is_empty()
            && self
                .names()
                .iter()
                .any(|name| name.eq_ignore_ascii_case(wanted))
    }

    /// Installs the sub-font for `\font[slot]` (1..=3).
    pub fn set_sub_font(&mut self, slot: i32, font: Font) {
        if (1..=3).contains(&slot) {
            self.sub_fonts[(slot - 1) as usize] = Some(Box::new(font));
        }
    }

    pub fn has_sub_font(&self, slot: i32) -> bool {
        (1..=3).contains(&slot) && self.sub_fonts[(slot - 1) as usize].is_some()
    }

    pub fn size(&self) -> f32 {
        self.size
    }

    pub fn resized(&self, size: f32) -> Option<Self> {
        let mut font = Self::from_bytes_at(self.data.clone(), size, self.face_index).ok()?;
        for (slot, sub) in self.sub_fonts.iter().enumerate() {
            if let Some(sub) = sub {
                font.sub_fonts[slot] = sub.resized(size).map(Box::new);
            }
        }
        Some(font)
    }

    /// Font for `\font[slot]` at another pixel size, cached like
    /// [`Font::variant`]. Slot 0, an out-of-range slot, or a slot with
    /// no matching face draws with the main font.
    pub fn slot_variant(&mut self, slot: i32, size: f32) -> &mut Font {
        let has_sub = self.has_sub_font(slot);
        if has_sub {
            self.sub_fonts[(slot - 1) as usize]
                .as_mut()
                .expect("checked above")
                .variant(size)
        } else {
            self.variant(size)
        }
    }

    /// Advance of `c` in the `\font[slot]` face at this font's size.
    pub fn slot_advance(&mut self, slot: i32, c: char) -> f32 {
        if self.has_sub_font(slot) {
            self.sub_fonts[(slot - 1) as usize]
                .as_mut()
                .expect("checked above")
                .advance(c)
        } else {
            self.advance(c)
        }
    }

    /// Font at another pixel size, cached: inline `\f[n]` runs redraw
    /// every frame, so rebuilding (and re-rasterizing) per frame is waste.
    pub fn variant(&mut self, size: f32) -> &mut Font {
        let key = size.round() as i32;
        if (self.size - size).abs() < 0.5 {
            return self;
        }
        if !self.variants.contains_key(&key) {
            let made = Self::from_bytes_at(self.data.clone(), key as f32, self.face_index)
                .unwrap_or_else(|_| {
                    Self::from_bytes_at(self.data.clone(), self.size, self.face_index)
                        .expect("base font parses")
                });
            self.variants.insert(key, Box::new(made));
        }
        self.variants.get_mut(&key).expect("just inserted")
    }

    pub fn covers(&self, c: char) -> bool {
        Face::parse(&self.data, self.face_index)
            .map(|face| face.glyph_index(c).is_some())
            .unwrap_or(false)
    }

    pub fn ascent(&self) -> f32 {
        self.ascent
    }

    pub fn descent(&self) -> f32 {
        self.descent
    }

    /// Line height. The original advances lines by about 1.2em, not
    /// the font's full ascent+descent+gap (1.45em for Noto CJK):
    /// profile sections and message windows are laid out for the
    /// tighter spacing and the second line slid under the next
    /// section header at the font's own metrics.
    pub fn line_height(&self) -> f32 {
        (self.size * 1.2).max(1.0)
    }

    /// Glyph for a character, rasterizing and caching on first use.
    pub fn glyph(&mut self, c: char) -> &Glyph {
        if !self.glyphs.contains_key(&c) {
            let glyph = self.rasterize(c);
            self.glyphs.insert(c, glyph);
        }
        self.glyphs.get(&c).expect("just inserted")
    }

    /// Horizontal advance for a character, without rasterizing it.
    pub fn advance(&mut self, c: char) -> f32 {
        self.glyph(c).advance
    }

    /// Width of a string in pixels.
    pub fn measure(&mut self, text: &str) -> f32 {
        text.chars().map(|c| self.advance(c)).sum()
    }

    fn rasterize(&self, c: char) -> Glyph {
        let Ok(face) = Face::parse(&self.data, self.face_index) else {
            return Glyph::empty(self.size * 0.5);
        };
        let scale = self.size / face.units_per_em() as f32;
        let Some(glyph_id) = face.glyph_index(c) else {
            // Unknown character: keep the advance so layout does not collapse.
            return Glyph::empty(self.size * 0.5);
        };
        let advance = face.glyph_hor_advance(glyph_id).unwrap_or(0) as f32 * scale;

        // Collect the outline's bounding box first, so the mask can be sized.
        let mut bbox: Option<(f32, f32, f32, f32)> = None;
        let mut outline_ok = true;
        if let Some(bbox_raw) = face.glyph_bounding_box(glyph_id) {
            let x0 = bbox_raw.x_min as f32 * scale;
            let y0 = bbox_raw.y_min as f32 * scale;
            let x1 = bbox_raw.x_max as f32 * scale;
            let y1 = bbox_raw.y_max as f32 * scale;
            bbox = Some((x0, y0, x1, y1));
        } else {
            outline_ok = false;
        }
        let Some((x0, y0, x1, y1)) = bbox else {
            return Glyph::empty(advance);
        };
        if !outline_ok {
            return Glyph::empty(advance);
        }
        let width = (x1 - x0).ceil().max(0.0) as u32;
        let height = (y1 - y0).ceil().max(0.0) as u32;
        if width == 0 || height == 0 || width > 512 || height > 512 {
            return Glyph::empty(advance);
        }

        let mut mask = vec![0u8; (width * height) as usize];
        // 4x4 supersampling: cheap, and UI text at 20-30px reads well.
        const SS: u32 = 4;
        let inv = 1.0 / (SS as f32);
        for row in 0..height {
            for col in 0..width {
                let mut hits = 0u32;
                for sy in 0..SS {
                    for sx in 0..SS {
                        let px = x0 + (col as f32 + (sx as f32 + 0.5) * inv);
                        let py = y1 - (row as f32 + (sy as f32 + 0.5) * inv);
                        if point_in_glyph(&face, glyph_id, scale, px, py) {
                            hits += 1;
                        }
                    }
                }
                let total = SS * SS;
                mask[(row * width + col) as usize] = ((hits * 255) / total) as u8;
            }
        }

        Glyph {
            width,
            height,
            bearing_x: x0.floor() as i32,
            bearing_y: y1.ceil() as i32,
            advance,
            mask,
        }
    }
}

/// True when `(px, py)` lies inside the glyph outline.
///
/// Flattens the outline to line segments and counts crossings along the ray to +X,
/// which is the standard even-odd fill rule.
fn point_in_glyph(face: &Face, glyph_id: ttf_parser::GlyphId, scale: f32, px: f32, py: f32) -> bool {
    let mut crossings = 0u32;
    let mut last: Option<(f32, f32)> = None;
    let mut start: Option<(f32, f32)> = None;
    let mut ok = true;
    let result = face.outline_glyph(
        glyph_id,
        &mut Builder {
            scale,
            px,
            py,
            last: &mut last,
            start: &mut start,
            crossings: &mut crossings,
            ok: &mut ok,
        },
    );
    if result.is_none() || !ok {
        return false;
    }
    // Close the contour back to the start if it was left open.
    if let (Some(a), Some(b)) = (last, start) {
        count_crossing(a, b, px, py, &mut crossings);
    }
    crossings % 2 == 1
}

fn count_crossing(a: (f32, f32), b: (f32, f32), px: f32, py: f32, crossings: &mut u32) {
    let (x0, y0) = a;
    let (x1, y1) = b;
    // Half-open interval on y avoids double-counting shared vertices.
    if (y0 <= py) != (y1 <= py) {
        let t = (py - y0) / (y1 - y0);
        let x = x0 + t * (x1 - x0);
        if x > px {
            *crossings += 1;
        }
    }
}

struct Builder<'a> {
    scale: f32,
    px: f32,
    py: f32,
    last: &'a mut Option<(f32, f32)>,
    start: &'a mut Option<(f32, f32)>,
    crossings: &'a mut u32,
    ok: &'a mut bool,
}

impl ttf_parser::OutlineBuilder for Builder<'_> {
    fn move_to(&mut self, x: f32, y: f32) {
        let p = (x * self.scale, y * self.scale);
        *self.last = Some(p);
        *self.start = Some(p);
    }

    fn line_to(&mut self, x: f32, y: f32) {
        let p = (x * self.scale, y * self.scale);
        if let Some(a) = *self.last {
            count_crossing(a, p, self.px, self.py, self.crossings);
        }
        *self.last = Some(p);
    }

    fn quad_to(&mut self, x1: f32, y1: f32, x: f32, y: f32) {
        let Some(a) = *self.last else {
            self.line_to(x, y);
            return;
        };
        // Flatten into 8 segments; plenty for a glyph at UI sizes.
        let c = (x1 * self.scale, y1 * self.scale);
        let b = (x * self.scale, y * self.scale);
        let mut prev = a;
        for i in 1..=8 {
            let t = i as f32 / 8.0;
            let mt = 1.0 - t;
            let p = (
                mt * mt * a.0 + 2.0 * mt * t * c.0 + t * t * b.0,
                mt * mt * a.1 + 2.0 * mt * t * c.1 + t * t * b.1,
            );
            count_crossing(prev, p, self.px, self.py, self.crossings);
            prev = p;
        }
        *self.last = Some(b);
    }

    fn curve_to(&mut self, x1: f32, y1: f32, x2: f32, y2: f32, x: f32, y: f32) {
        let Some(a) = *self.last else {
            self.line_to(x, y);
            return;
        };
        let c1 = (x1 * self.scale, y1 * self.scale);
        let c2 = (x2 * self.scale, y2 * self.scale);
        let b = (x * self.scale, y * self.scale);
        let mut prev = a;
        for i in 1..=12 {
            let t = i as f32 / 12.0;
            let mt = 1.0 - t;
            let p = (
                mt * mt * mt * a.0 + 3.0 * mt * mt * t * c1.0 + 3.0 * mt * t * t * c2.0 + t * t * t * b.0,
                mt * mt * mt * a.1 + 3.0 * mt * mt * t * c1.1 + 3.0 * mt * t * t * c2.1 + t * t * t * b.1,
            );
            count_crossing(prev, p, self.px, self.py, self.crossings);
            prev = p;
        }
        *self.last = Some(b);
    }

    fn close(&mut self) {
        if let (Some(a), Some(b)) = (*self.last, *self.start) {
            count_crossing(a, b, self.px, self.py, self.crossings);
        }
        *self.last = *self.start;
    }
}

/// How to draw text.
#[derive(Debug, Clone)]
pub struct TextStyle {
    pub colour: [u8; 4],
    pub line_height: f32,
    /// Maximum line width before wrapping; `None` disables wrapping.
    pub wrap_width: Option<f32>,
    /// Extra spacing between lines, in pixels.
    pub line_spacing: f32,
}

impl Default for TextStyle {
    fn default() -> Self {
        Self {
            colour: [255, 255, 255, 255],
            line_height: 0.0,
            wrap_width: None,
            line_spacing: 0.0,
        }
    }
}

/// Breaks text into lines that fit `width`, honouring explicit newlines.
///
/// WOLF message boxes are fixed-width and wrap on any character (Japanese has no
/// spaces), so this wraps per character and prefers breaking at spaces when one is
/// available in the last third of the line.
/// Characters that must not start a line (kinsoku): closing punctuation,
/// small kana, the prolonged sound mark and closing brackets.
pub fn kinsoku_no_start(c: char) -> bool {
    matches!(c,
        '、' | '。' | '，' | '．' | '・' | '：' | '；' | '？' | '！'
        | 'ゝ' | 'ゞ' | 'ー' | 'ぁ' | 'ぃ' | 'ぅ' | 'ぇ' | 'ぉ' | 'っ'
        | 'ゃ' | 'ゅ' | 'ょ' | 'ゎ' | 'ァ' | 'ィ' | 'ゥ' | 'ェ' | 'ォ'
        | 'ッ' | 'ャ' | 'ュ' | 'ョ' | 'ヮ' | 'ヵ' | 'ヶ'
        | ')' | ']' | '}' | '）' | '〕' | '］' | '｝' | '〉' | '》'
        | '」' | '』' | '】' | '〙' | '〗' | '’' | '”' | '｣'
        | '%' | '‰' | '°' | '…' | '‥' | ',' | '.' | ':' | ';' | '?' | '!')
}

/// Characters that must not end a line: opening brackets.
pub fn kinsoku_no_end(c: char) -> bool {
    matches!(c,
        '(' | '[' | '{' | '（' | '〔' | '［' | '｛' | '〈' | '《'
        | '「' | '『' | '【' | '〘' | '〖' | '‘' | '“' | '｢')
}

pub fn wrap(font: &mut Font, text: &str, width: Option<f32>) -> Vec<String> {
    let Some(width) = width else {
        return text.split('\n').map(|s| s.to_string()).collect();
    };
    if width <= 0.0 {
        return text.split('\n').map(|s| s.to_string()).collect();
    }
    let mut out = Vec::new();
    for paragraph in text.split('\n') {
        let mut line: Vec<char> = Vec::new();
        let mut line_w = 0.0f32;
        for c in paragraph.chars() {
            let adv = font.advance(c);
            if line_w + adv > width && !line.is_empty() {
                // Prefer a space break if there is one reasonably far along
                // and it does not strand a kinsoku character.
                let space = line.iter().rposition(|&ch| ch == ' ');
                if let Some(pos) = space {
                    if pos * 2 >= line.len()
                        && line.get(pos + 1).is_none_or(|&ch| !kinsoku_no_start(ch))
                    {
                        let tail: Vec<char> = line.drain(pos + 1..).collect();
                        line.truncate(pos);
                        out.push(line.iter().collect());
                        line = tail;
                        line_w = line.iter().map(|&ch| font.advance(ch)).sum();
                        if line_w + adv <= width {
                            line.push(c);
                            line_w += adv;
                            continue;
                        }
                    }
                }
                // Kinsoku: a closing mark may not open the next line and an
                // opening bracket may not close this one, so the last
                // character moves down with it (oidashi) instead.
                let mut carry: Vec<char> = Vec::new();
                if (kinsoku_no_start(c)
                    || line.last().is_some_and(|&ch| kinsoku_no_end(ch)))
                    && line.len() >= 2
                {
                    carry.push(line.pop().expect("len checked"));
                    if line.last().is_some_and(|&ch| kinsoku_no_end(ch)) && line.len() >= 2 {
                        carry.insert(0, line.pop().expect("len checked"));
                    }
                }
                out.push(line.iter().collect());
                line = carry;
                line_w = line.iter().map(|&ch| font.advance(ch)).sum();
            }
            if c == ' ' && line.is_empty() {
                continue;
            }
            line.push(c);
            line_w += adv;
        }
        out.push(line.iter().collect());
    }
    out
}

/// Draws text with its top-left at `(x, y)`.
pub fn draw_text(
    frame: &mut Image,
    font: &mut Font,
    text: &str,
    x: i32,
    y: i32,
    style: &TextStyle,
) {
    let lines = wrap(font, text, style.wrap_width);
    let line_h = if style.line_height > 0.0 {
        style.line_height
    } else {
        font.line_height()
    } + style.line_spacing;
    // The glyph cache is keyed by char, so rasterize each distinct char once.
    let mut pen_y = y as f32 + font.ascent();
    for line in lines {
        let mut pen_x = x as f32;
        for c in line.chars() {
            let glyph = font.glyph(c).clone();
            if glyph.width > 0 {
                let gx = pen_x.round() as i32 + glyph.bearing_x;
                let gy = (pen_y.round() as i32) - glyph.bearing_y;
                blit_mask(frame, &glyph, gx, gy, style.colour);
            }
            pen_x += glyph.advance;
        }
        pen_y += line_h;
    }
}

/// Draws text centred horizontally within `[x, x+width)`.
pub fn draw_text_centered(
    frame: &mut Image,
    font: &mut Font,
    text: &str,
    x: i32,
    width: i32,
    y: i32,
    style: &TextStyle,
) {
    let w = font.measure(text);
    let left = x + ((width as f32 - w) / 2.0).max(0.0) as i32;
    draw_text(frame, font, text, left, y, style);
}

fn blit_mask(frame: &mut Image, glyph: &Glyph, x: i32, y: i32, colour: [u8; 4]) {
    for row in 0..glyph.height {
        let ty = y + row as i32;
        if ty < 0 || ty >= frame.height as i32 {
            continue;
        }
        for col in 0..glyph.width {
            let tx = x + col as i32;
            if tx < 0 || tx >= frame.width as i32 {
                continue;
            }
            let coverage = glyph.mask[(row * glyph.width + col) as usize];
            if coverage == 0 {
                continue;
            }
            let alpha = (coverage as u32 * colour[3] as u32 / 255) as u8;
            let i = ((ty as usize) * (frame.width as usize) + (tx as usize)) * 4;
            let dst = [
                frame.rgba[i],
                frame.rgba[i + 1],
                frame.rgba[i + 2],
                frame.rgba[i + 3],
            ];
            let src = [colour[0], colour[1], colour[2], alpha];
            let out = crate::picture::blend(dst, src, crate::picture::BLEND_NORMAL);
            frame.rgba[i..i + 4].copy_from_slice(&out);
        }
    }
}

// --- Inline markup (\f, \c, \ax, <R>, ruby, ...) ---------------------------
//
// Menu and profile text pictures are built from these codes: a label, then
// `\ax[width]`, a newline, `<R>\ay[0]` and the value right-aligned over the
// label's line. Stripping the codes (the old behaviour) stacked the value
// under the label at the base font size, which is how profile text ended
// up wider than its panel.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Align {
    Left,
    Center,
    Right,
}

#[derive(Debug, Clone)]
pub struct PlacedGlyph {
    pub x: f32,
    /// Top of the glyph's line, relative to the text origin.
    pub y: f32,
    pub ch: Option<char>,
    pub size: f32,
    /// `\font[n]` slot: 0 is the main font, 1..=3 the sub-fonts.
    pub font_slot: i32,
    pub colour: [u8; 4],
    pub edge: bool,
    /// Typewriter order: glyphs sharing an index appear together (ruby).
    pub reveal_index: usize,
    /// Inline image (`\i[n]` / `\img[path]`), Data-relative, drawn at
    /// native size with its bottom on the line baseline.
    pub image: Option<String>,
    pub image_width: f32,
    pub image_height: f32,
}

#[derive(Debug, Clone, Default)]
pub struct RichLayout {
    pub width: f32,
    pub height: f32,
    pub lines: usize,
    pub visible_chars: usize,
    pub glyphs: Vec<PlacedGlyph>,
}

/// Fallback `\c[n]` colours when the game's System DB palette is unknown.
const DEFAULT_PALETTE: [[u8; 3]; 8] = [
    [255, 255, 255],
    [130, 130, 210],
    [210, 130, 130],
    [130, 210, 130],
    [210, 210, 130],
    [210, 130, 210],
    [130, 210, 210],
    [170, 170, 170],
];

fn palette_colour(palette: &[[u8; 3]], index: i32, fallback: [u8; 4]) -> [u8; 4] {
    let rgb = if palette.is_empty() {
        DEFAULT_PALETTE.get(index as usize)
    } else {
        palette.get(index as usize)
    };
    match rgb {
        Some([r, g, b]) => [*r, *g, *b, fallback[3]],
        None => fallback,
    }
}

enum RichEvent {
    Glyph { ch: char, size: f32, colour: Option<i32>, edge: bool, spacing: f32, font_slot: i32 },
    Ruby { base: String, ruby: String, size: f32, colour: Option<i32>, edge: bool, font_slot: i32 },
    Icon { size: f32, path: String },
    Newline,
    AnchorX(f32),
    AnchorY(f32),
    ShiftX(f32),
    ShiftY(f32),
    Align(Align),
    LineSpace(f32),
    LineMax(f32),
}

/// Message-flow controls embedded in the text, at a visible-char position.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum MessageControl {
    /// `\>` / `\<`: instant display on/off.
    Instant(bool),
    /// `\!`: pause until a button press.
    Pause,
    /// `\.`: wait a quarter second.
    Wait,
    /// `\^`: close without input once fully shown.
    AutoClose,
    /// `\sp[n]`: typing speed, characters per second.
    Speed(f32),
}

fn parse_rich(text: &str, base_size: f32) -> (Vec<RichEvent>, Vec<(usize, MessageControl)>) {
    let chars: Vec<char> = text.chars().collect();
    let mut events = Vec::new();
    let mut controls = Vec::new();
    let mut visible = 0usize;
    let mut size = base_size;
    let mut colour: Option<i32> = None;
    let mut font_slot = 0i32;
    let mut edge = false;
    let mut spacing = 0.0f32;
    let mut i = 0usize;
    let mut at_line_start = true;
    while i < chars.len() {
        let c = chars[i];
        if c == '\n' {
            events.push(RichEvent::Newline);
            at_line_start = true;
            i += 1;
            continue;
        }
        if c == '@' && at_line_start {
            // @NN face/window prefix.
            let mut j = i + 1;
            while j < chars.len() && chars[j].is_ascii_digit() {
                j += 1;
            }
            if j > i + 1 {
                i = j;
                continue;
            }
        }
        if c == '<' {
            // Only <L>/<C>/<R> alignment is markup; other angle
            // brackets are literal text (the basic system's volume
            // row draws "<< 60 % >>").
            if let Some(close) = (i + 1..chars.len().min(i + 16)).find(|&k| chars[k] == '>') {
                let tag: String = chars[i + 1..close].iter().collect();
                let align = match tag.as_str() {
                    "L" => Some(Align::Left),
                    "C" => Some(Align::Center),
                    "R" => Some(Align::Right),
                    _ => None,
                };
                if let Some(align) = align {
                    events.push(RichEvent::Align(align));
                    i = close + 1;
                    continue;
                }
            }
        }
        if c == '\\' && i + 1 < chars.len() {
            let next = chars[i + 1];
            match next {
                '\\' => {
                    events.push(RichEvent::Glyph { ch: '\\', size, colour, edge, spacing, font_slot });
                    visible += 1;
                    at_line_start = false;
                    i += 2;
                    continue;
                }
                '>' => { controls.push((visible, MessageControl::Instant(true))); i += 2; continue; }
                '<' => { controls.push((visible, MessageControl::Instant(false))); i += 2; continue; }
                '!' => { controls.push((visible, MessageControl::Pause)); i += 2; continue; }
                '.' => { controls.push((visible, MessageControl::Wait)); i += 2; continue; }
                '^' => { controls.push((visible, MessageControl::AutoClose)); i += 2; continue; }
                'E' if !matches!(chars.get(i + 2), Some(ch) if ch.is_ascii_alphabetic()) => {
                    edge = true; i += 2; continue;
                }
                'N' if !matches!(chars.get(i + 2), Some(ch) if ch.is_ascii_alphabetic()) => {
                    edge = false; i += 2; continue;
                }
                'A' if matches!(chars.get(i + 2), Some('+') | Some('-')) => { i += 3; continue; }
                _ => {}
            }
            // Bracketed directive: \name[arg] or \-[arg].
            let mut j = i + 1;
            if chars[j] == '-' {
                j += 1;
            } else {
                while j < chars.len() && chars[j].is_ascii_alphanumeric() {
                    j += 1;
                }
            }
            if j > i + 1 && j < chars.len() && chars[j] == '[' {
                if let Some(close) = (j + 1..chars.len()).find(|&k| chars[k] == ']') {
                    let name: String = chars[i + 1..j].iter().collect();
                    let arg: String = chars[j + 1..close].iter().collect();
                    let num: f32 = arg.trim().parse().unwrap_or(0.0);
                    match name.as_str() {
                        "f" => size = if num <= 0.0 { base_size } else { num.clamp(6.0, 96.0) },
                        "c" => colour = Some(num as i32),
                        "m" => events.push(RichEvent::LineMax(num)),
                        "ax" => events.push(RichEvent::AnchorX(num)),
                        "ay" => events.push(RichEvent::AnchorY(num)),
                        "mx" => events.push(RichEvent::ShiftX(num)),
                        "my" => events.push(RichEvent::ShiftY(num)),
                        "space" => events.push(RichEvent::LineSpace(num)),
                        "-" => spacing = num,
                        "sp" => controls.push((visible, MessageControl::Speed(num))),
                        "r" => {
                            let mut parts = arg.splitn(2, ',');
                            let base = parts.next().unwrap_or_default().to_string();
                            let ruby = parts.next().unwrap_or_default().to_string();
                            visible += base.chars().count();
                            at_line_start = false;
                            events.push(RichEvent::Ruby { base, ruby, size, colour, edge, font_slot });
                        }
                        "i" => {
                            // \i[XXX] is BasicData/iconXXX.png; numbers
                            // outside 0..=999 display nothing.
                            let n = num as i32;
                            if (0..=999).contains(&n) {
                                visible += 1;
                                at_line_start = false;
                                events.push(RichEvent::Icon {
                                    size,
                                    path: format!("BasicData/icon{n:03}.png"),
                                });
                            }
                        }
                        "img" => {
                            let path = arg
                                .trim()
                                .trim_matches(['\u{300c}', '\u{300d}', '"', '\''])
                                .replace('\\', "/");
                            if !path.is_empty() {
                                visible += 1;
                                at_line_start = false;
                                events.push(RichEvent::Icon { size, path });
                            }
                        }
                        // \font[n] switches to sub-font n; \font[0]
                        // returns to the main font. Out-of-range slots
                        // keep the main font, as an unnamed slot does.
                        "font" => {
                            let slot = num as i32;
                            font_slot = if (1..=3).contains(&slot) { slot } else { 0 };
                        }
                        // \self/\v leftovers and unknown codes carry
                        // no glyphs of their own.
                        _ => {}
                    }
                    i = close + 1;
                    continue;
                }
            }
            // A lone backslash before a letter is a bare directive (\EVer
            // is handled above only when E is not followed by a letter;
            // \E at a word start still styles the word).
            if next == 'E' || next == 'N' {
                edge = next == 'E';
                i += 2;
                continue;
            }
            i += 1;
            continue;
        }
        events.push(RichEvent::Glyph { ch: c, size, colour, edge, spacing, font_slot });
        visible += 1;
        at_line_start = false;
        i += 1;
    }
    (events, controls)
}

/// Controls (`\>`, `\!`, `\.`, `\^`, `\sp[n]`) with visible-char positions.
pub fn message_controls(text: &str) -> Vec<(usize, MessageControl)> {
    parse_rich(text, 1.0).1
}

/// Inline image paths (`\i[n]` / `\img[path]`) a text references, so
/// the host can decode them before layout borrows the font.
pub fn inline_image_paths(text: &str) -> Vec<String> {
    let mut paths: Vec<String> = Vec::new();
    for event in parse_rich(text, 1.0).0 {
        if let RichEvent::Icon { path, .. } = event {
            if !paths.contains(&path) {
                paths.push(path);
            }
        }
    }
    paths
}

/// Visible character count with markup removed (ruby counts its base).
pub fn visible_char_count(text: &str) -> usize {
    parse_rich(text, 1.0)
        .0
        .iter()
        .map(|e| match e {
            RichEvent::Glyph { .. } | RichEvent::Icon { .. } => 1,
            RichEvent::Ruby { base, .. } => base.chars().count(),
            _ => 0,
        })
        .sum()
}

struct LineBuf {
    glyphs: Vec<PlacedGlyph>,
    align: Align,
    max_size: f32,
    line_max: Option<f32>,
    space_h: Option<f32>,
    y: f32,
    extent: f32,
}

/// Resolves an inline image path to its decoded pixels.
pub type ImageResolver<'a> = &'a dyn Fn(&str) -> Option<Image>;

/// Lays out marked-up text. `wrap_width` wraps like the message window;
/// `None` keeps explicit lines only, as string pictures do. Inline
/// images lay out at native size; an unresolvable one takes no space.
pub fn rich_layout(
    font: &mut Font,
    text: &str,
    wrap_width: Option<f32>,
    colour: [u8; 4],
    palette: &[[u8; 3]],
    images: ImageResolver,
) -> RichLayout {
    let base = font.size();
    let ratio = font.line_height() / base.max(1.0);
    let (events, _) = parse_rich(text, base);
    let advance = |font: &mut Font, ch: char, size: f32, slot: i32| {
        font.slot_advance(slot, ch) * size / base
    };

    let mut lines: Vec<LineBuf> = Vec::new();
    let mut line = LineBuf {
        glyphs: Vec::new(),
        align: Align::Left,
        max_size: base,
        line_max: None,
        space_h: None,
        y: 0.0,
        extent: 0.0,
    };
    let mut pen_x = 0.0f32;
    let mut y_offset = 0.0f32;
    let mut reveal = 0usize;

    let line_height = |line: &LineBuf| -> f32 {
        let size = line.line_max.map_or(line.max_size, |m| line.max_size.min(m));
        size * ratio
    };

    for event in events {
        match event {
            RichEvent::Align(a) => line.align = a,
            RichEvent::LineSpace(h) => line.space_h = Some(h),
            RichEvent::LineMax(m) => line.line_max = Some(m),
            RichEvent::AnchorX(x) => {
                pen_x = x;
                line.extent = line.extent.max(x);
            }
            RichEvent::AnchorY(y) => {
                let delta = y - line.y;
                for g in &mut line.glyphs {
                    g.y += delta;
                }
                line.y = y;
            }
            RichEvent::ShiftX(x) => pen_x += x,
            RichEvent::ShiftY(y) => y_offset += y,
            RichEvent::Newline => {
                let advance_y = line.space_h.unwrap_or_else(|| line_height(&line));
                let next_y = line.y + advance_y;
                lines.push(std::mem::replace(
                    &mut line,
                    LineBuf {
                        glyphs: Vec::new(),
                        align: Align::Left,
                        max_size: base,
                        line_max: None,
                        space_h: None,
                        y: next_y,
                        extent: 0.0,
                    },
                ));
                pen_x = 0.0;
                y_offset = 0.0;
            }
            RichEvent::Glyph { ch, size, colour: idx, edge, spacing, font_slot } => {
                let adv = (advance(font, ch, size, font_slot) - spacing).max(0.0);
                if let Some(wrap) = wrap_width {
                    if pen_x + adv > wrap && !line.glyphs.is_empty() && pen_x > 0.0 {
                        // Kinsoku carry, as in `wrap`.
                        let mut carry: Vec<PlacedGlyph> = Vec::new();
                        let last_ch = line.glyphs.last().and_then(|g| g.ch);
                        if (kinsoku_no_start(ch)
                            || last_ch.is_some_and(kinsoku_no_end))
                            && line.glyphs.len() >= 2
                        {
                            carry.push(line.glyphs.pop().expect("len checked"));
                            if line.glyphs.last().and_then(|g| g.ch).is_some_and(kinsoku_no_end)
                                && line.glyphs.len() >= 2
                            {
                                carry.insert(0, line.glyphs.pop().expect("len checked"));
                            }
                        }
                        let advance_y = line.space_h.unwrap_or_else(|| line_height(&line));
                        let next_y = line.y + advance_y;
                        let align = line.align;
                        lines.push(std::mem::replace(
                            &mut line,
                            LineBuf {
                                glyphs: Vec::new(),
                                align,
                                max_size: base,
                                line_max: None,
                                space_h: None,
                                y: next_y,
                                extent: 0.0,
                            },
                        ));
                        pen_x = 0.0;
                        for mut g in carry {
                            let g_adv = g.ch.map_or(g.size, |c| advance(font, c, g.size, g.font_slot));
                            g.x = pen_x;
                            g.y = line.y;
                            pen_x += g_adv;
                            line.max_size = line.max_size.max(g.size);
                            line.glyphs.push(g);
                        }
                    }
                }
                if ch == ' ' && line.glyphs.is_empty() && pen_x == 0.0 {
                    reveal += 1;
                    continue;
                }
                line.max_size = line.max_size.max(size);
                line.glyphs.push(PlacedGlyph {
                    x: pen_x,
                    y: line.y + y_offset,
                    ch: Some(ch),
                    size,
                    font_slot,
                    colour: idx.map_or(colour, |n| palette_colour(palette, n, colour)),
                    edge,
                    reveal_index: reveal,
                    image: None,
                    image_width: 0.0,
                    image_height: 0.0,
                });
                reveal += 1;
                pen_x += adv;
                line.extent = line.extent.max(pen_x);
            }
            RichEvent::Icon { size, path } => {
                reveal += 1;
                if let Some(image) = images(&path) {
                    let (w, h) = (image.width as f32, image.height as f32);
                    line.max_size = line.max_size.max(size);
                    line.glyphs.push(PlacedGlyph {
                        x: pen_x,
                        y: line.y + y_offset,
                        ch: None,
                        size,
                        font_slot: 0,
                        colour,
                        edge: false,
                        reveal_index: reveal - 1,
                        image: Some(path),
                        image_width: w,
                        image_height: h,
                    });
                    pen_x += w;
                    line.extent = line.extent.max(pen_x);
                }
            }
            RichEvent::Ruby { base: base_text, ruby, size, colour: idx, edge, font_slot } => {
                let base_w: f32 = base_text.chars().map(|c| advance(font, c, size, font_slot)).sum();
                let ruby_size = (size * 0.5).max(6.0);
                let ruby_w: f32 = ruby.chars().map(|c| advance(font, c, ruby_size, font_slot)).sum();
                let cell = base_w.max(ruby_w);
                line.max_size = line.max_size.max(size);
                let col = idx.map_or(colour, |n| palette_colour(palette, n, colour));
                let mut x = pen_x + (cell - base_w) / 2.0;
                for ch in base_text.chars() {
                    line.glyphs.push(PlacedGlyph {
                        x,
                        y: line.y + y_offset,
                        ch: Some(ch),
                        size,
                        font_slot,
                        colour: col,
                        edge,
                        reveal_index: reveal,
                        image: None,
                        image_width: 0.0,
                        image_height: 0.0,
                    });
                    reveal += 1;
                    x += advance(font, ch, size, font_slot);
                }
                let ruby_colour = palette_colour(palette, 13, col);
                let mut rx = pen_x + (cell - ruby_w) / 2.0;
                for ch in ruby.chars() {
                    line.glyphs.push(PlacedGlyph {
                        x: rx,
                        y: line.y + y_offset - ruby_size * 0.95,
                        ch: Some(ch),
                        size: ruby_size,
                        font_slot,
                        colour: ruby_colour,
                        edge: false,
                        reveal_index: reveal.saturating_sub(1),
                        image: None,
                        image_width: 0.0,
                        image_height: 0.0,
                    });
                    rx += advance(font, ch, ruby_size, font_slot);
                }
                pen_x += cell;
                line.extent = line.extent.max(pen_x);
            }
        }
    }
    lines.push(line);

    let extent = lines.iter().map(|l| l.extent).fold(0.0f32, f32::max);
    // Alignment targets the wrap width, but the reported width is the
    // drawn extent: reporting the wrap width made choice frames span
    // most of the screen.
    let width = wrap_width.unwrap_or(extent);
    let mut out = RichLayout {
        width: extent,
        lines: lines.len(),
        visible_chars: reveal,
        ..Default::default()
    };
    for line in lines {
        let offset = match line.align {
            Align::Left => 0.0,
            Align::Center => ((width - line.extent) / 2.0).max(0.0),
            Align::Right => (width - line.extent).max(0.0),
        };
        out.height = out.height.max(line.y + line_height(&line));
        for mut g in line.glyphs {
            g.x += offset;
            out.glyphs.push(g);
        }
    }
    out
}

/// Alpha-blits an inline image at native size, scaled by `opacity`.
fn blit_image(frame: &mut Image, image: &Image, x: i32, y: i32, opacity: u8) {
    for row in 0..image.height as i32 {
        let ty = y + row;
        if ty < 0 || ty >= frame.height as i32 {
            continue;
        }
        for col in 0..image.width as i32 {
            let tx = x + col;
            if tx < 0 || tx >= frame.width as i32 {
                continue;
            }
            let src = image.pixel(col as u32, row as u32);
            let a = u32::from(src[3]) * u32::from(opacity) / 255;
            if a == 0 {
                continue;
            }
            let di = ((ty as usize) * (frame.width as usize) + (tx as usize)) * 4;
            let dst = [
                frame.rgba[di],
                frame.rgba[di + 1],
                frame.rgba[di + 2],
                frame.rgba[di + 3],
            ];
            let blended = crate::picture::blend(dst, [src[0], src[1], src[2], a as u8], 0);
            frame.rgba[di..di + 4].copy_from_slice(&blended);
        }
    }
}

/// Draws marked-up text; `reveal` caps typewriter progress in visible
/// characters (`None` draws everything).
pub fn draw_rich_text(
    frame: &mut Image,
    font: &mut Font,
    text: &str,
    x: i32,
    y: i32,
    wrap_width: Option<f32>,
    colour: [u8; 4],
    palette: &[[u8; 3]],
    reveal: Option<usize>,
    images: ImageResolver,
) -> RichLayout {
    let layout = rich_layout(font, text, wrap_width, colour, palette, images);
    let ascent_ratio = font.ascent() / font.size().max(1.0);
    for g in &layout.glyphs {
        if reveal.is_some_and(|r| g.reveal_index >= r) {
            continue;
        }
        if let Some(path) = &g.image {
            if let Some(image) = images(path) {
                let baseline = y as f32 + g.y + g.size * ascent_ratio;
                let top = baseline.round() as i32 - image.height as i32;
                blit_image(frame, &image, x + g.x.round() as i32, top, g.colour[3]);
            }
            continue;
        }
        let Some(ch) = g.ch else { continue };
        let variant = font.slot_variant(g.font_slot, g.size);
        let glyph = variant.glyph(ch).clone();
        if glyph.width == 0 {
            continue;
        }
        let gx = x + g.x.round() as i32 + glyph.bearing_x;
        let baseline = y as f32 + g.y + g.size * ascent_ratio;
        let gy = baseline.round() as i32 - glyph.bearing_y;
        if g.edge {
            let edge_colour = [0, 0, 0, g.colour[3]];
            for (dx, dy) in [(-1, 0), (1, 0), (0, -1), (0, 1)] {
                blit_mask(frame, &glyph, gx + dx, gy + dy, edge_colour);
            }
        }
        blit_mask(frame, &glyph, gx, gy, g.colour);
    }
    layout
}

#[cfg(test)]
mod rich_tests {
    use super::*;

    fn font() -> Option<Font> {
        Font::load(
            std::path::Path::new("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"),
            20.0,
        )
        .ok()
    }

    #[test]
    fn ax_and_right_align_put_the_value_over_the_label_line() {
        let Some(mut font) = font() else { return };
        // The menu pattern: label, fixed width, value right-aligned on
        // the same visual line via \ay[0].
        let layout = rich_layout(
            &mut font,
            "HP\\ax[200]\n<R>\\ay[0]230",
            None,
            [255, 255, 255, 255],
            &[],
            &|_| None,
        );
        assert!((layout.width - 200.0).abs() < 0.5, "width {}", layout.width);
        let value: Vec<_> = layout.glyphs.iter().filter(|g| g.ch == Some('2')).collect();
        assert_eq!(value.len(), 1);
        assert!(value[0].x > 150.0, "value x {}", value[0].x);
        assert!(value[0].y.abs() < 0.5, "value y {}", value[0].y);
        // One visual line tall, not two stacked lines.
        assert!(layout.height < 40.0, "height {}", layout.height);
    }

    #[test]
    fn angle_brackets_other_than_alignment_are_literal() {
        let Some(mut font) = font() else { return };
        // The basic system's volume row: "<< 60 % >>" must survive.
        let layout = rich_layout(
            &mut font,
            "<< 60 % >>",
            None,
            [255, 255, 255, 255],
            &[],
            &|_| None,
        );
        let text: String = layout.glyphs.iter().filter_map(|g| g.ch).collect();
        assert_eq!(text, "<< 60 % >>");
    }

    #[test]
    fn inline_font_size_shrinks_following_text() {
        let Some(mut font) = font() else { return };
        let big = rich_layout(&mut font, "abcd", None, [255; 4], &[], &|_| None);
        let small = rich_layout(&mut font, "\\f[10]abcd", None, [255; 4], &[], &|_| None);
        assert!(small.width < big.width * 0.6, "{} vs {}", small.width, big.width);
    }

    #[test]
    fn sub_font_switch_changes_the_face_until_font_zero() {
        let Some(mut font) = font() else { return };
        let Ok(serif) = Font::load(
            std::path::Path::new("/usr/share/fonts/truetype/dejavu/DejaVuSerif.ttf"),
            20.0,
        ) else {
            return;
        };
        assert!(serif.matches_name("DejaVu Serif"));
        font.set_sub_font(1, serif);
        let layout = rich_layout(
            &mut font,
            "a\\font[1]b\\font[9]c\\font[0]d",
            None,
            [255; 4],
            &[],
            &|_| None,
        );
        let slots: Vec<i32> = layout.glyphs.iter().map(|g| g.font_slot).collect();
        assert_eq!(slots, vec![0, 1, 0, 0]);
        assert_eq!(layout.visible_chars, 4);
        // The serif face measures differently from the sans main font.
        let plain = rich_layout(&mut font, "WWWW", None, [255; 4], &[], &|_| None);
        let sub = rich_layout(&mut font, "\\font[1]WWWW", None, [255; 4], &[], &|_| None);
        assert!((plain.width - sub.width).abs() > 0.5, "{} vs {}", plain.width, sub.width);
        // Resizing for Sys8 keeps the sub-font installed.
        let resized = font.resized(24.0).expect("resizes");
        assert!(resized.has_sub_font(1));
        assert!(!resized.has_sub_font(2));
    }

    #[test]
    fn ruby_keeps_the_base_text() {
        let Some(mut font) = font() else { return };
        let layout = rich_layout(&mut font, "\\r[ab,xy]c", None, [255; 4], &[], &|_| None);
        let chars: Vec<char> = layout.glyphs.iter().filter_map(|g| g.ch).collect();
        assert!(chars.contains(&'a') && chars.contains(&'b') && chars.contains(&'c'));
        assert_eq!(layout.visible_chars, 3);
        assert_eq!(visible_char_count("\\r[ab,xy]c"), 3);
    }

    #[test]
    fn inline_icons_lay_out_at_native_size_and_draw() {
        let Some(mut font) = font() else { return };
        let resolver = |path: &str| {
            (path == "BasicData/icon001.png" || path == "Picture/mark.png")
                .then(|| Image::new(12, 12))
        };
        let layout = rich_layout(
            &mut font,
            "\\i[1]a\\img[Picture/mark.png]b\\i[1000]c",
            None,
            [255; 4],
            &[],
            &resolver,
        );
        let images: Vec<_> = layout.glyphs.iter().filter(|g| g.image.is_some()).collect();
        assert_eq!(images.len(), 2);
        assert_eq!(images[0].image_width, 12.0);
        let a = layout.glyphs.iter().find(|g| g.ch == Some('a')).unwrap();
        assert!((a.x - 12.0).abs() < 0.5, "a x {}", a.x);
        let mut frame = Image::new(200, 60);
        let red = |_: &str| {
            let mut image = Image::new(12, 12);
            for px in image.rgba.chunks_exact_mut(4) {
                px.copy_from_slice(&[255, 0, 0, 255]);
            }
            Some(image)
        };
        draw_rich_text(
            &mut frame,
            &mut font,
            "\\i[1]",
            0,
            0,
            None,
            [255; 4],
            &[],
            None,
            &red,
        );
        assert!(frame.rgba.chunks_exact(4).any(|p| p == [255, 0, 0, 255]));
    }

    #[test]
    fn controls_carry_visible_positions() {
        let controls = message_controls("ab\\>cd\\<e\\.f\\!g\\^");
        assert_eq!(
            controls,
            vec![
                (2, MessageControl::Instant(true)),
                (4, MessageControl::Instant(false)),
                (5, MessageControl::Wait),
                (6, MessageControl::Pause),
                (7, MessageControl::AutoClose),
            ]
        );
        assert_eq!(visible_char_count("ab\\>cd"), 4);
    }

    #[test]
    fn kinsoku_keeps_closing_marks_off_line_starts() {
        let Some(mut font) = font() else { return };
        // Each kana advances 10px at size 20 in the fallback metric.
        let lines = wrap(&mut font, "あいうえお。かき", Some(50.0));
        for line in &lines {
            assert!(
                !line.chars().next().is_some_and(kinsoku_no_start),
                "line starts with a closing mark: {lines:?}"
            );
        }
        let lines = wrap(&mut font, "あいうえ「かきく", Some(50.0));
        for line in &lines {
            assert!(
                !line.chars().last().is_some_and(kinsoku_no_end),
                "line ends with an opening bracket: {lines:?}"
            );
        }
    }
}
