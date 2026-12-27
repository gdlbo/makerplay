//! The Rust game session: owns the map, the compositor inputs, and the frame.
//!
//! This is what makes the Rust loop *render* rather than present a black frame. It
//! holds the decoded tileset for the current map and composes a frame per tick,
//! which the presenter uploads as a texture.
//!
//! Loading is deliberately lazy and cached: a base chip sheet in this deployment
//! reaches 320x8360 (3.5 MB PNG), so decoding every tileset up front would cost
//! hundreds of megabytes and seconds of startup.

use std::collections::HashMap;
use std::path::{Path, PathBuf};

use crate::picture::{self, FreeTransform, PictureDraw, PictureSpec, Tween};
use crate::png::{self, Image};
use crate::text::{self, Font, TextStyle};
use crate::scene::{self, Camera, ComposeOptions, SceneTileset};
use crate::wolfformat::gamedat::GameDat;
use crate::wolfformat::map::MapFile;
use crate::wolfformat::tileset::TileSetData;

/// One map event sprite.
#[derive(Debug, Clone, Copy)]
pub struct EventSprite {
    pub tile_x: i32,
    pub tile_y: i32,
    /// Sub-tile pixel position; negative means "use the tile position".
    pub pixel_x: i32,
    pub pixel_y: i32,
    pub row: u32,
    pub col: u32,
    pub opacity: i32,
    pub above_hero: bool,
    pub height_px: i32,
    /// Page graphic blend: 0 normal, 1 add, 2 subtract, 3 multiply.
    pub blend: i32,
}

/// One party follower sprite, nearest the leader first in the list.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FollowerSprite {
    pub pixel_x: i32,
    pub pixel_y: i32,
    pub row: u32,
    pub col: u32,
    pub opacity: i32,
    pub above_hero: bool,
    pub height_px: i32,
}

/// Parses a scene-spec conversion filter stack
/// (`21:h:s:b,22:h,23:r,24,26:beforeMin:beforeMax:afterMin:afterMax`).
fn parse_picture_filters(encoded: &str) -> Vec<crate::picture_effect::PictureFilter> {
    use crate::picture_effect::PictureFilter;
    encoded
        .split(',')
        .filter_map(|entry| {
            let mut fields = entry.trim().split(':');
            let kind: i32 = fields.next()?.trim().parse().ok()?;
            let mut num = || {
                fields
                    .next()
                    .and_then(|v| v.trim().parse().ok())
                    .unwrap_or(0)
            };
            match kind {
                21 => Some(PictureFilter::Hsv(num(), num(), num())),
                22 => Some(PictureFilter::Monotone(num())),
                23 => Some(PictureFilter::Blur(num())),
                24 => Some(PictureFilter::Invert),
                26 => Some(PictureFilter::level(num(), num(), num(), num())),
                _ => None,
            }
        })
        .collect()
}

/// Parses one `fol=<file>|<pixelX>|<pixelY>|<row>|<col>|<opacity>[|<above>|<r>,<g>,<b>[|<heightPx>|<shadowFile>]]` value.
fn parse_follower(value: &str) -> Option<(String, FollowerSprite, Option<String>)> {
    let parts: Vec<&str> = value.split('|').collect();
    if parts.len() < 6 || parts[0].trim().is_empty() {
        return None;
    }
    let num = |index: usize, fallback: i32| {
        parts[index].trim().parse().unwrap_or(fallback)
    };
    Some((
        parts[0].to_string(),
        FollowerSprite {
            pixel_x: num(1, 0),
            pixel_y: num(2, 0),
            row: num(3, 0).max(0) as u32,
            col: num(4, 1).max(0) as u32,
            opacity: num(5, 255).clamp(0, 255),
            above_hero: parts.get(6).is_some_and(|value| value.trim() == "1"),
            height_px: parts
                .get(8)
                .and_then(|value| value.trim().parse().ok())
                .unwrap_or(0),
        },
        parts
            .get(9)
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty()),
    ))
}

/// Draw-order tie-break at equal Y: farther followers first, then the
/// leader, then map events (the order this compositor already used for
/// hero versus events).
fn entity_order(kind: EntityKind) -> i32 {
    match kind {
        EntityKind::Follower(index) => -(index as i32) - 1,
        EntityKind::Hero => 0,
        EntityKind::Event => 1,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum EntityKind {
    Follower(usize),
    Hero,
    Event,
}

/// Draws the message box: a translucent panel with a light border.
/// Removes Wolf inline text codes (`<C>`, `<R>`, ...) for plain rendering,
/// mirroring Kotlin `WolfText`.
fn strip_text_tags(text: &str) -> String {
    // Angle tags (`<C>`) and backslash directives (`\font[1]`, `\f[36]`,
    // `\self[1]`, `\c[..]`) are presentation markup, not literal text;
    // mirrors Kotlin `WolfText.stripPresentationMarkup`.
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '<' => {
                let mut closed = false;
                for next in chars.by_ref() {
                    if next == '>' {
                        closed = true;
                        break;
                    }
                }
                if !closed {
                    break;
                }
            }
            '\\' => {
                // Directive name: letters/digits, then optional [..].
                let mut name = String::new();
                while let Some(&next) = chars.peek() {
                    if next.is_ascii_alphanumeric() {
                        name.push(next);
                        chars.next();
                    } else {
                        break;
                    }
                }
                if name.eq_ignore_ascii_case("space") {
                    out.push(' ');
                }
                // Bare single-letter directives (\E edge, \N no edge) run
                // straight into the text they style: `\EVer1.00` is the
                // directive plus "Ver1.00", not a directive named EVer1.
                if chars.peek() != Some(&'[')
                    && name.len() > 1
                    && matches!(name.as_bytes()[0], b'E' | b'N')
                {
                    out.push_str(&name[1..]);
                    name.truncate(1);
                }
                if chars.peek() == Some(&'[') {
                    chars.next();
                    for next in chars.by_ref() {
                        if next == ']' {
                            break;
                        }
                    }
                } else if name.is_empty() {
                    // Lone directives like \> (instant text) vanish too.
                    if matches!(chars.peek(), Some('>') | Some('<') | Some('^')) {
                        chars.next();
                    } else {
                        out.push('\\');
                    }
                }
            }
            '@' if out.is_empty() || out.ends_with('\n') => {
                // @1 style window-position prefix at line start.
                while matches!(chars.peek(), Some(d) if d.is_ascii_digit()) {
                    chars.next();
                }
            }
            _ => out.push(c),
        }
    }
    out.trim().to_string()
}

/// Blinking ▼ shown when a message waits for a confirm press.
fn draw_continue_indicator(frame: &mut Image, x: i32, y: i32, scale: f32) {
    let w = (14.0 * scale).round().max(8.0) as i32;
    let h = (9.0 * scale).round().max(5.0) as i32;
    for row in 0..h {
        let inset = row * w / (2 * h.max(1));
        for col in inset..(w - inset) {
            let (px, py) = (x + col, y + row);
            if px < 0 || py < 0 || px >= frame.width as i32 || py >= frame.height as i32 {
                continue;
            }
            let i = ((py as usize) * (frame.width as usize) + px as usize) * 4;
            frame.rgba[i..i + 4].copy_from_slice(&[255, 240, 200, 255]);
        }
    }
}

fn draw_message_box(frame: &mut Image, x: i32, y: i32, w: i32, h: i32) {
    let fill = [16u8, 16, 32, 210];
    let border = [220u8, 220, 235, 235];
    for row in 0..h {
        for col in 0..w {
            let px = x + col;
            let py = y + row;
            if px < 0 || py < 0 || px >= frame.width as i32 || py >= frame.height as i32 {
                continue;
            }
            let edge = row < 2 || col < 2 || row >= h - 2 || col >= w - 2;
            let colour = if edge { border } else { fill };
            let i = ((py as usize) * (frame.width as usize) + (px as usize)) * 4;
            let dst = [
                frame.rgba[i],
                frame.rgba[i + 1],
                frame.rgba[i + 2],
                frame.rgba[i + 3],
            ];
            let out = picture::blend(dst, colour, picture::BLEND_NORMAL);
            frame.rgba[i..i + 4].copy_from_slice(&out);
        }
    }
}

/// Normalises a game-relative asset path to one relative to the `Data` folder.
///
/// The image cache is rooted at `Data`, so a path that already begins with `Data/`
/// must have that segment removed. Adding it instead produced
/// `root/Data/Data/...`, which silently failed for every hero sheet and picture.
/// Select one row-major cell from a divided picture sheet.
fn picture_cell(sheet: &Image, columns: i32, rows: i32, pattern: i32) -> Image {
    let columns = columns.max(1).min(sheet.width.max(1) as i32) as u32;
    let rows = rows.max(1).min(sheet.height.max(1) as i32) as u32;
    let width = sheet.width / columns;
    let height = sheet.height / rows;
    let pattern = (pattern.max(0) as u32).min(columns.saturating_mul(rows) - 1);
    let left = (pattern % columns) * width;
    let top = (pattern / columns) * height;
    let mut cell = Image::new(width, height);
    for y in 0..height {
        let src = (((top + y) * sheet.width + left) * 4) as usize;
        let dst = (y * width * 4) as usize;
        let bytes = (width * 4) as usize;
        cell.rgba[dst..dst + bytes].copy_from_slice(&sheet.rgba[src..src + bytes]);
    }
    cell
}

fn crop_image(sheet: &Image, left: i32, top: i32, right: i32, bottom: i32) -> Image {
    let left = left.clamp(0, sheet.width as i32);
    let top = top.clamp(0, sheet.height as i32);
    let right = right.clamp(left, sheet.width as i32);
    let bottom = bottom.clamp(top, sheet.height as i32);
    let width = (right - left).max(1) as u32;
    let height = (bottom - top).max(1) as u32;
    let mut out = Image::new(width, height);
    for y in 0..height {
        let sy = (top as u32 + y).min(sheet.height.saturating_sub(1));
        for x in 0..width {
            let sx = (left as u32 + x).min(sheet.width.saturating_sub(1));
            let src = ((sy * sheet.width + sx) * 4) as usize;
            let dst = ((y * width + x) * 4) as usize;
            out.rgba[dst..dst + 4].copy_from_slice(&sheet.rgba[src..src + 4]);
        }
    }
    out
}

#[cfg(test)]
mod picture_cell_tests {
    use super::*;

    #[test]
    fn map_id_resolution_is_exact_and_deterministic() {
        let names = ["SampleMapA_1.mps", "Map0001.mps", "Map001.mps", "MAP00002.MPS"]
            .map(str::to_string);
        assert_eq!(map_name_for_id(&names, 1).as_deref(), Some("Map001"));
        assert_eq!(map_name_for_id(&names, 2).as_deref(), Some("MAP00002"));
        assert!(map_name_for_id(&names, 3).is_none());
        assert!(map_name_for_id(&names, -1).is_none());
        assert!(map_name_for_id(&["SampleMapA_1.mps".into()], 1).is_none());
    }

    #[test]
    fn generated_fill_preserves_size_and_argb_channels() {
        let image = generated_picture("@fill:3:2:-2146360781", None, &[], &HashMap::new()).unwrap();
        assert_eq!((image.width, image.height), (3, 2));
        assert_eq!(image.pixel(2, 1), [0x11, 0x22, 0x33, 0x80]);
        // Empty gauges reach zero size in battle and menu scripts; that
        // is an invisible picture, not a fatal error.
        let empty = generated_picture("@fill:0:2:0", None, &[], &HashMap::new()).unwrap();
        assert_eq!((empty.width, empty.height, empty.pixel(0, 0)[3]), (1, 1, 0));
        let empty_shape = generated_picture("@shape:square:0:40", None, &[], &HashMap::new()).unwrap();
        assert_eq!((empty_shape.width, empty_shape.pixel(0, 0)[3]), (1, 0));
        let clamped = generated_picture("@fill:50000:2:0", None, &[], &HashMap::new()).unwrap();
        assert_eq!(clamped.width, 4096);
    }

    #[test]
    fn bare_edge_directive_does_not_eat_the_text_it_styles() {
        assert_eq!(strip_text_tags("\\f[20]\\EVer1.00"), "Ver1.00");
        assert_eq!(strip_text_tags("\\Nplain"), "plain");
        assert_eq!(strip_text_tags("\\c[1]red"), "red");
    }

    #[test]
    fn text_pictures_reject_invalid_encoding_and_missing_fonts() {
        for value in ["@text:f", "@text:zz", "@text:ff", "@text:61"] {
            assert!(generated_picture(value, None, &[], &HashMap::new()).is_err());
        }
    }

    #[test]
    fn selects_only_the_requested_row_major_cell() {
        let mut sheet = Image::new(4, 4);
        for y in 0..4u32 {
            for x in 0..4u32 {
                let i = ((y * 4 + x) * 4) as usize;
                sheet.rgba[i..i + 4].copy_from_slice(&[x as u8, y as u8, 0, 255]);
            }
        }
        let cell = picture_cell(&sheet, 2, 2, 3);
        assert_eq!((cell.width, cell.height), (2, 2));
        assert_eq!(cell.pixel(0, 0), [2, 2, 0, 255]);
        assert_eq!(cell.pixel(1, 1), [3, 3, 0, 255]);
        assert_eq!(picture_cell(&sheet, 2, 2, 99).rgba, cell.rgba);
        assert_eq!(picture_cell(&sheet, 0, 0, -1).rgba, sheet.rgba);
    }
}

#[cfg(test)]
mod follower_tests {
    use super::*;

    #[test]
    fn follower_spec_parses_position_cell_and_opacity() {
        let (name, sprite, _) = parse_follower("CharaChipA/a.png|80|120|2|0|128").unwrap();
        assert_eq!(name, "CharaChipA/a.png");
        assert_eq!(
            sprite,
            FollowerSprite {
                pixel_x: 80,
                pixel_y: 120,
                row: 2,
                col: 0,
                opacity: 128,
                above_hero: false,
                height_px: 0,
            }
        );
        // Above-hero flag rides before the colour offset triple.
        let (_, sprite, _) = parse_follower("a.png|80|120|2|0|128|1|10,-20,30").unwrap();
        assert!(sprite.above_hero);
        // Jump height and shadow file ride after the colour triple.
        let (_, sprite, shadow) = parse_follower(
            "a.png|80|120|2|0|128|0|0,0,0|24|CharaChip/shadow.png",
        )
        .unwrap();
        assert_eq!(sprite.height_px, 24);
        assert_eq!(shadow.as_deref(), Some("CharaChip/shadow.png"));
        assert_eq!(
            parse_picture_filters("21:120:0:0,22:65,23:2,24,26:100:155:0:255"),
            vec![
                crate::picture_effect::PictureFilter::Hsv(120, 0, 0),
                crate::picture_effect::PictureFilter::Monotone(65),
                crate::picture_effect::PictureFilter::Blur(2),
                crate::picture_effect::PictureFilter::Invert,
                crate::picture_effect::PictureFilter::Level(100, 155, 0, 255),
            ]
        );
        assert!(parse_follower("|80|120|2|0|128").is_none());
        assert!(parse_follower("a.png|80|120").is_none());
        // Out-of-range values clamp instead of rejecting the scene.
        let (_, sprite, _) = parse_follower("a.png|-40|0|-1|-2|999").unwrap();
        assert_eq!((sprite.row, sprite.col, sprite.opacity), (0, 0, 255));
    }

    #[test]
    fn equal_y_draws_farther_followers_then_leader_then_events() {
        let mut kinds = [
            EntityKind::Event,
            EntityKind::Hero,
            EntityKind::Follower(0),
            EntityKind::Follower(2),
            EntityKind::Follower(1),
        ];
        kinds.sort_by_key(|kind| entity_order(*kind));
        assert_eq!(
            kinds,
            [
                EntityKind::Follower(2),
                EntityKind::Follower(1),
                EntityKind::Follower(0),
                EntityKind::Hero,
                EntityKind::Event,
            ]
        );
    }
}

fn map_name_for_id(names: &[String], id: i32) -> Option<String> {
    if id < 0 { return None; }
    for candidate in [format!("Map{id:03}.mps"), format!("Map{id:04}.mps"), format!("Map{id}.mps")] {
        if names.contains(&candidate) { return Some(candidate[..candidate.len() - 4].into()); }
    }
    let mut names = names.iter().collect::<Vec<_>>();
    names.sort();
    names.into_iter().find_map(|name| {
        let lower = name.to_ascii_lowercase();
        let number = lower.strip_prefix("map")?.strip_suffix(".mps")?;
        if number.is_empty() || !number.bytes().all(|b| b.is_ascii_digit()) { return None; }
        (number.parse::<i32>().ok()? == id).then(|| name[..name.len() - 4].into())
    })
}

fn generated_picture(spec: &str, font: Option<&mut Font>, palette: &[[u8; 3]], images: &HashMap<String, Image>) -> Result<Image, String> {
    if let Some(value) = spec.strip_prefix("@shape:") {
        // @shape:<descriptor>:<width>:<height>; the descriptor itself may
        // contain ':' (line thickness, gradient colours).
        let mut parts = value.rsplitn(3, ':');
        let height: i32 = parts.next().and_then(|v| v.parse().ok())
            .ok_or("invalid shape picture")?;
        let width: i32 = parts.next().and_then(|v| v.parse().ok())
            .ok_or("invalid shape picture")?;
        let descriptor = parts.next().ok_or("invalid shape picture")?;
        let shape = picture::Shape::from_descriptor(descriptor)
            .ok_or("unknown shape picture")?;
        // A zero-sized shape is an empty gauge, not an error: battle and
        // menu scripts drive the width from a value that can reach zero.
        if width == 0 || height == 0 {
            return Ok(Image::new(1, 1));
        }
        let width = width.clamp(-4096, 4096);
        let height = height.clamp(-4096, 4096);
        return shape.rasterise(width, height).ok_or_else(|| "invalid shape size".to_string());
    }
    if let Some(value) = spec.strip_prefix("@fill:") {
        let values: Vec<i32> = value.split(':').map(str::parse).collect::<Result<_, _>>()
            .map_err(|_| "invalid fill picture".to_string())?;
        if values.len() != 3 {
            return Err("invalid fill picture dimensions".into());
        }
        if values[0] == 0 || values[1] == 0 {
            return Ok(Image::new(1, 1));
        }
        let values = [values[0].clamp(1, 4096), values[1].clamp(1, 4096), values[2]];
        let colour = values[2] as u32;
        let pixel = [(colour >> 16) as u8, (colour >> 8) as u8, colour as u8, (colour >> 24) as u8];
        let mut image = Image::new(values[0] as u32, values[1] as u32);
        for chunk in image.rgba.chunks_exact_mut(4) { chunk.copy_from_slice(&pixel); }
        return Ok(image);
    }
    let hex = spec.strip_prefix("@text:").ok_or("unknown generated picture")?;
    if hex.len() % 2 != 0 || hex.len() > 131072 || !hex.is_ascii() {
        return Err("invalid text picture encoding".into());
    }
    let bytes = (0..hex.len()).step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16))
        .collect::<Result<Vec<_>, _>>().map_err(|_| "invalid text picture hex")?;
    let raw_text = String::from_utf8(bytes).map_err(|_| "invalid text picture UTF-8")?;
    let font = font.ok_or("no font available for text picture")?;
    // Inline markup carries the layout: \f[n] sizes, \ax/\ay anchors,
    // <R> right-aligned values and \c[n] colours. Measuring the stripped
    // text at one size made menu/profile pictures wider than their panel.
    let resolver = |path: &str| images.get(path).cloned();
    let layout = text::rich_layout(font, &raw_text, None, [255, 255, 255, 255], palette, &resolver);
    let width = (layout.width.ceil() as u32).clamp(1, 4096);
    let height = (layout.height.ceil() as u32).clamp(1, 4096);
    let mut image = Image::new(width, height);
    text::draw_rich_text(
        &mut image,
        font,
        &raw_text,
        0,
        0,
        None,
        [255, 255, 255, 255],
        palette,
        None,
        &resolver,
    );
    Ok(image)
}

/// Editor chip number for a raw layer word: autotiles report their
/// slot (1-based), base chips report the raw word, clear reports 0.
pub fn chip_number(raw: i32) -> i32 {
    if raw >= 100_000 {
        raw / 100_000
    } else if raw > 0 {
        raw
    } else {
        0
    }
}

fn strip_data_prefix(path: &str) -> &str {
    // Trim both separators so a Windows-style or rooted path normalises too.
    let trimmed = path.trim().trim_start_matches(['/', '\\']);
    trimmed.strip_prefix("Data/").unwrap_or(trimmed)
}

/// A decoded image cache, keyed by Data-relative path.
#[derive(Default)]
pub struct ImageCache {
    images: HashMap<String, Option<Image>>,
    /// Total bytes held, so the cache can be bounded.
    bytes: usize,
    /// `.wolfx` keys and variable snapshot for decrypting media.
    wolfx_keys: crate::wolfformat::wolfx::WolfxKeys,
    wolfx_strings: HashMap<i32, String>,
    wolfx_variables: HashMap<i32, i32>,
}

/// Ceiling for the image cache. A single 320x8360 sheet is ~10.7 MB decoded, so
/// this holds roughly a dozen sheets, which covers a tileset plus its autotiles.
const MAX_CACHE_BYTES: usize = 160 * 1024 * 1024;

impl ImageCache {
    pub fn new() -> Self {
        Self::default()
    }

    /// Syncs the `.wolfx` keys and variables the interpreter holds;
    /// a key change drops cached misses so encrypted media retries.
    pub fn set_wolfx_state(
        &mut self,
        keys: crate::wolfformat::wolfx::WolfxKeys,
        strings: HashMap<i32, String>,
        variables: HashMap<i32, i32>,
    ) {
        if keys != self.wolfx_keys {
            self.images.retain(|_, image| image.is_some());
        }
        self.wolfx_keys = keys;
        self.wolfx_strings = strings;
        self.wolfx_variables = variables;
    }

    pub fn get(&mut self, root: &Path, relative: &str) -> Option<&Image> {
        if !self.images.contains_key(relative) {
            let decoded = crate::deployment_files::read_file(root, relative)
                .map(|bytes| self.decrypt_wolfx(relative, bytes))
                // Sniff the format: the deployment ships 16 JPEGs including the
                // title background, so a PNG-only loader loses it.
                .and_then(|bytes| png::decode_any(&bytes).ok());
            if let Some(image) = &decoded {
                self.bytes += image.rgba.len();
            }
            // Bounded: on overflow drop everything. Re-decoding a sheet is far
            // cheaper than an OOM kill, and a map change invalidates it anyway.
            if self.bytes > MAX_CACHE_BYTES {
                self.images.clear();
                self.bytes = 0;
            }
            self.images.insert(relative.to_string(), decoded);
        }
        self.images.get(relative).and_then(|o| o.as_ref())
    }

    fn decrypt_wolfx(&self, relative: &str, bytes: Vec<u8>) -> Vec<u8> {
        if !crate::wolfformat::wolfx::is_wolfx(&bytes) {
            return bytes;
        }
        let key = self.wolfx_keys.key_for(relative);
        let strings = &self.wolfx_strings;
        let variables = &self.wolfx_variables;
        crate::wolfformat::wolfx::decrypt(
            &bytes,
            key,
            &|index| strings.get(&index).cloned().unwrap_or_default(),
            &|index| variables.get(&index).copied().unwrap_or(0),
        )
        .or_else(|| {
            crate::wolfformat::wolfx::decrypt(
                &bytes,
                "",
                &|index| strings.get(&index).cloned().unwrap_or_default(),
                &|index| variables.get(&index).copied().unwrap_or(0),
            )
        })
        .unwrap_or(bytes)
    }

    pub fn clear(&mut self) {
        self.images.clear();
        self.bytes = 0;
    }

    pub fn cached_bytes(&self) -> usize {
        self.bytes
    }
}

/// Message/choice window geometry from the system variables scripts set:
/// Sys1/2 message X/Y, Sys3/4 choice X/Y, Sys8 font size, Sys14 choice
/// window frame on/off, Sys22 choice cursor mode (0 normal, 1 additive),
/// Sys26/27 choice margins. Zero means unset, and the generic bottom
/// box geometry applies instead. Sys14 defaults on in the engine: most
/// games never write it, so an absent value must not hide the frame.
/// Sys9 message speed and Sys10 initial message wait ride along too.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct WindowLayout {
    pub message_x: i32,
    pub message_y: i32,
    pub choice_x: i32,
    pub choice_y: i32,
    pub font_size: i32,
    pub choice_window: i32,
    pub choice_cursor_mode: i32,
    /// Sys40/41: name-entry text position; 0 means centred.
    pub input_x: i32,
    pub input_y: i32,
    pub choice_margin_x: i32,
    pub choice_margin_y: i32,
    /// Sys9 message speed, characters per second (0 = instant).
    pub message_speed: i32,
    /// Sys10 frames to wait before the first character.
    pub message_wait: i32,
}

impl Default for WindowLayout {
    fn default() -> Self {
        Self {
            message_x: 0,
            message_y: 0,
            choice_x: 0,
            choice_y: 0,
            font_size: 0,
            choice_window: 1,
            choice_cursor_mode: 0,
            input_x: 0,
            input_y: 0,
            choice_margin_x: 0,
            choice_margin_y: 0,
            message_speed: 0,
            message_wait: 0,
        }
    }
}

/// Draws a 9-slice window/cursor image into `rect` (x, y, w, h).
/// Corners keep a third of the source, as easy-window pictures do.
pub fn draw_window_image(frame: &mut Image, sheet: &Image, rect: (i32, i32, i32, i32), blend: i32) {
    let (x, y, w, h) = rect;
    if w <= 0 || h <= 0 {
        return;
    }
    let mut draw = PictureDraw::new(0, x, y);
    draw.display_type = 4;
    draw.target_size = Some((w, h));
    draw.blend = blend;
    picture::draw_picture(frame, sheet, &draw);
}

/// One animation frame of a vertically divided window graphic
/// (pause icon / choice cursor): the sheet height splits into
/// `divisions` equal frames, shown in order.
pub fn window_graphic_frame(sheet: &Image, divisions: i32, blink_frames: u32) -> Image {
    let divisions = divisions.clamp(1, 256) as u32;
    let frame_h = (sheet.height / divisions).max(1);
    let index = (blink_frames / 6) % divisions;
    let mut frame = Image::new(sheet.width, frame_h);
    sheet.blit(&mut frame, 0, index * frame_h, sheet.width, frame_h, 0, 0, false);
    frame
}

/// A loaded game, ready to compose frames.
pub struct GameSession {
    root: PathBuf,
    /// `-basic` folder the basic data came from; `BasicData` normally.
    basic_folder: String,
    project: GameDat,
    tilesets: TileSetData,
    map: MapFile,
    map_name: String,
    cache: ImageCache,
    /// Decoded tileset for the current map, resolved once per map change.
    base: Image,
    autotiles: Vec<Option<Image>>,
    tileset_index: usize,
    /// Chip Management (240/241/242) overrides for the current map.
    chip_settings: std::collections::HashMap<i32, i32>,
    chipset_override: Option<usize>,
    overwritten_cells: std::collections::HashMap<(usize, i32, i32), i32>,
    /// Hero tile, used for the follow camera.
    hero: (i32, i32),
    /// Hero sub-tile pixel position; negative means "use the tile position".
    hero_pixel: (i32, i32),
    hero_row: u32,
    hero_col: u32,
    /// Hero facing in numpad notation (diagonals included).
    hero_direction: i32,
    /// Pixel target of an in-progress tile step, if walking.
    hero_target: Option<(i32, i32)>,
    hero_walk_frames: u32,
    /// Walk-cycle advance per moving frame, as route actors use.
    hero_animation_frequency: i32,
    hero_speed_setting: i32,
    /// Whether the hero sprite is composited.
    hero_opacity: u8,
    hero_visible: bool,
    hero_above_hero: bool,
    hero_shake_offset: (i32, i32),
    hero_height_px: i32,
    hero_shadow_sheet: Option<Image>,
    event_shadow_sheets: Vec<Option<Image>>,
    follower_shadow_sheets: Vec<Option<Image>>,
    frame_index: u32,
    /// Decoded starting-hero sheet, if the project names one.
    hero_sheet: Option<Image>,
    /// Pictures to draw above the tiles, in slot order.
    colour_pulses: std::collections::HashMap<i32,crate::picture_effect::ColourPulse>,
    /// Effect 290 picture shake by slot: (frames left, total, dx, dy).
    picture_shakes: std::collections::HashMap<i32, (i32, i32, i32, i32)>,
    /// Effect 290 auto zoom by slot: (dx percent, dy percent, duration, phase).
    picture_auto_zooms: std::collections::HashMap<i32, (i32, i32, i32, i32)>,
    /// Conversion filters by slot, in application order.
    picture_filters: std::collections::HashMap<i32, Vec<crate::picture_effect::PictureFilter>>,
    /// Character colour offsets by event id (290 flash/flicker), and hero.
    /// Parallel to `events` (the order set_events_px received them).
    event_colour_offsets: Vec<[i32; 3]>,
    hero_colour_offset: [i32; 3],
    follower_colour_offsets: Vec<[i32; 3]>,
    pictures: Vec<PictureDraw>,
    /// Decoded picture sheets, parallel to `pictures`.
    picture_sheets: Vec<Option<Image>>,
    /// Map event sprites to draw, y-sorted with the hero.
    events: Vec<EventSprite>,
    /// Decoded event sheets, parallel to `events`.
    event_sheets: Vec<Option<Image>>,
    /// Party followers to draw, y-sorted with the hero and events.
    followers: Vec<FollowerSprite>,
    /// Decoded follower sheets, parallel to `followers`.
    follower_sheets: Vec<Option<Image>>,
    /// Loaded message font, if the deployment ships one.
    font: Option<Font>,
    /// Message text to draw in-frame, as the original does.
    message: String,
    /// Choice options to draw below the message.
    choices: Vec<String>,
    /// Which choice row is highlighted.
    selected_choice: i32,
    window_layout: WindowLayout,
    /// System database type 10 entry 1: the choice window image.
    choice_window_image: Option<Image>,
    /// System database type 10 entry 2: the choice cursor image.
    choice_cursor_image: Option<Image>,
    /// System database type 10 entry 0: the wait-for-input pause icon,
    /// a vertical strip of animation frames.
    pause_image: Option<Image>,
    pause_divisions: i32,
    cursor_divisions: i32,
    /// Name-entry (122) form to draw: current text and max length.
    name_entry: Option<(String, i32)>,
    /// Host save/load selection lines (`>` marks the cursor row).
    /// Drawn as its own centred window, not through the message
    /// overlay: reusing that inherited the scripted message/choice
    /// position and left the list floating with no frame.
    save_selection: Vec<String>,
    /// `\c[n]` colours from System DB type 12, when known.
    text_palette: Vec<[u8; 3]>,
    /// Typewriter progress in visible characters.
    message_reveal: f32,
    message_age: u32,
    message_wait_left: i32,
    message_paused: bool,
    message_controls_done: usize,
    message_speed_override: Option<f32>,
    blink_frames: u32,
    /// Extra camera offset from the engine (shake/scroll), in pixels.
    map_transform: [i32;3],
    shake_extra: (i32, i32),
    camera_lock: crate::camera_lock::CameraLock,
    /// Absolute locked camera axes pushed by an external engine scene
    /// snapshot (`camlock=`); `None` follows the hero on that axis.
    scene_camera: (Option<i32>, Option<i32>),
    camera_extra: (i32, i32),
    /// Last composed frame and the version that produced it.
    frame: Option<Image>,
    frame_version: u64,
    stop_non_picture: bool,
    frozen_base: Option<Image>,
    last_error: String,
    /// Picture sheets that could not be loaded, drained by the host
    /// so a missing sprite is reported instead of silently invisible.
    missing_pictures: Vec<String>,
    /// Sheets already reported missing: pictures republish every few
    /// frames, and re-reporting flooded the unsupported census.
    reported_missing: std::collections::HashSet<String>,
}


/// Font files directly inside `dir` (`.ttf`/`.ttc`/`.otf`), sorted.
fn font_files_in(dir: &Path) -> Vec<PathBuf> {
    let mut paths: Vec<_> = std::fs::read_dir(dir)
        .into_iter()
        .flatten()
        .filter_map(Result::ok)
        .map(|entry| entry.path())
        .filter(|path| {
            path.extension()
                .and_then(|s| s.to_str())
                .is_some_and(|s| {
                    s.eq_ignore_ascii_case("ttf")
                        || s.eq_ignore_ascii_case("ttc")
                        || s.eq_ignore_ascii_case("otf")
                })
        })
        .collect();
    paths.sort();
    paths
}

/// Font files under `dir`, walking a few levels (host font trees nest
/// by family). Bounded so a huge tree cannot stall session open.
fn font_files_under(dir: &Path, depth: usize) -> Vec<PathBuf> {
    let mut out = font_files_in(dir);
    if depth == 0 || out.len() > 512 {
        return out;
    }
    let mut subdirs: Vec<_> = std::fs::read_dir(dir)
        .into_iter()
        .flatten()
        .filter_map(Result::ok)
        .map(|entry| entry.path())
        .filter(|path| path.is_dir())
        .collect();
    subdirs.sort();
    for subdir in subdirs {
        out.extend(font_files_under(&subdir, depth - 1));
        if out.len() > 512 {
            break;
        }
    }
    out
}

/// The face `wanted` names among `paths`: `Game.dat` stores face names,
/// not file names, so each file's faces are checked by their name
/// table; a file whose stem spells the name also counts.
fn find_named_font(paths: &[PathBuf], size: f32, wanted: &str) -> Option<Font> {
    let wanted = wanted.trim();
    if wanted.is_empty() {
        return None;
    }
    for path in paths {
        let Ok(bytes) = std::fs::read(path) else { continue };
        for index in 0..Font::face_count(&bytes).min(64) {
            if let Ok(font) = Font::from_bytes_at(bytes.clone(), size, index) {
                if font.matches_name(wanted) {
                    return Some(font);
                }
            }
        }
        if path
            .file_stem()
            .and_then(|stem| stem.to_str())
            .is_some_and(|stem| stem.eq_ignore_ascii_case(wanted))
        {
            if let Ok(font) = Font::from_bytes(bytes, size) {
                return Some(font);
            }
        }
    }
    None
}

/// Message font plus the `\font[1..3]` sub-fonts. The editor loads
/// font files shipped in `Data/` or beside `Game.exe` and otherwise
/// uses the named system font, falling back to a default face when
/// the name is unknown; here the fallback is the first deployment or
/// system font with CJK coverage, and an unmatched sub-font slot
/// draws with the main font.
fn load_session_font(
    root: &Path,
    data: &Path,
    project: &crate::wolfformat::gamedat::GameDat,
    size: f32,
) -> Option<Font> {
    let mut deployment = font_files_in(data);
    deployment.extend(font_files_in(root));
    let mut system = font_files_in(Path::new("/system/fonts"));
    system.extend(font_files_under(Path::new("/usr/share/fonts"), 3));
    let named: Vec<PathBuf> = deployment.iter().chain(system.iter()).cloned().collect();

    let mut main = find_named_font(&named, size, &project.main_font);
    if main.is_none() {
        // Unnamed or unmatched main font: prefer a deployment font,
        // then a system CJK face. A Latin-only font parses fine but
        // renders Japanese dialogue as blanks, so keep searching for
        // CJK coverage and only fall back to the first parseable font.
        let mut candidates = deployment.clone();
        candidates.extend(system.iter().filter(|path| {
            let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("");
            name.contains("CJK") || name.contains("JP")
        }).cloned());
        candidates.extend([
            PathBuf::from("/system/fonts/NotoSansCJK-Regular.ttc"),
            PathBuf::from("/system/fonts/Roboto-Regular.ttf"),
            PathBuf::from("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"),
            PathBuf::from("/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf"),
        ]);
        let mut fallback = None;
        for path in candidates {
            if let Ok(font) = Font::load(&path, size) {
                if font.covers('あ') && font.covers('漢') {
                    main = Some(font);
                    fallback = None;
                    break;
                }
                if fallback.is_none() {
                    fallback = Some(font);
                }
            }
        }
        if main.is_none() {
            main = fallback;
        }
    }
    let mut main = main?;
    for (index, name) in project.sub_fonts.iter().enumerate() {
        if let Some(sub) = find_named_font(&named, size, name) {
            main.set_sub_font(index as i32 + 1, sub);
        }
    }
    Some(main)
}

impl GameSession {
    /// Opens a deployment. `root` is the game root (the folder containing `Data`).
    pub fn open(root: &Path, map_name: &str) -> Result<Self, String> {
        Self::open_with_basic(root, map_name, None)
    }

    /// Opens a deployment whose basic data (`Game.dat`, tilesets,
    /// system database, `\i[n]` icons) comes from the `-basic`
    /// `folder` under `Data/` instead of `BasicData`. Maps and other
    /// assets still come from their usual folders.
    pub fn open_with_basic(
        root: &Path,
        map_name: &str,
        folder: Option<&str>,
    ) -> Result<Self, String> {
        let data = crate::deployment_files::data_dir(root);
        let remap = |path: &str| crate::deployment_files::remap_basic_path(path, folder);
        // Alpha-era deployments keep Game.dat in the game root; 1.x
        // deployments without Game.dat keep RPG.dat instead.
        let project_bytes = crate::deployment_files::read_file(root, &remap("Data/BasicData/Game.dat"))
            .or_else(|| {
                folder.is_none().then(|| {
                    crate::deployment_files::read_file(root, "Game.dat")
                        .or_else(|| crate::deployment_files::read_file(root, "Data/BasicData/RPG.dat"))
                        .or_else(|| crate::deployment_files::read_file(root, "Data/RPG.dat"))
                        .or_else(|| crate::deployment_files::read_file(root, "RPG.dat"))
                }).flatten()
            })
            .ok_or("Game.dat: missing")?;
        let project = GameDat::parse(&project_bytes)
            .map_err(|e| format!("Game.dat: {e}"))?;
        let tilesets = TileSetData::parse(
            &crate::deployment_files::read_file(root, &remap("Data/BasicData/TileSetData.dat")).ok_or("TileSetData: missing")?,
        )
        .map_err(|e| format!("TileSetData: {e}"))?;
        let map_bytes = crate::deployment_files::read_map_file(root, map_name)
            .ok_or_else(|| format!("{map_name}.mps: missing"))?;
        let map = MapFile::parse(&map_bytes).map_err(|e| format!("{map_name}.mps: {e}"))?;

        let mut session = Self {
            root: root.to_path_buf(),
            basic_folder: folder.unwrap_or("BasicData").to_string(),
            project,
            tilesets,
            map,
            map_name: map_name.to_string(),
            cache: ImageCache::new(),
            hero_sheet: None,
            colour_pulses: std::collections::HashMap::new(),
            picture_shakes: std::collections::HashMap::new(),
            picture_auto_zooms: std::collections::HashMap::new(),
            picture_filters: std::collections::HashMap::new(),
            event_colour_offsets: Vec::new(),
            hero_colour_offset: [0; 3],
            follower_colour_offsets: Vec::new(),
            pictures: Vec::new(),
            picture_sheets: Vec::new(),
            events: Vec::new(),
            event_sheets: Vec::new(),
            followers: Vec::new(),
            follower_sheets: Vec::new(),
            font: None,
            message: String::new(),
            choices: Vec::new(),
            selected_choice: 0,
            window_layout: WindowLayout::default(),
            choice_window_image: None,
            choice_cursor_image: None,
            pause_image: None,
            pause_divisions: 1,
            cursor_divisions: 1,
            name_entry: None,
            save_selection: Vec::new(),
            text_palette: Vec::new(),
            message_reveal: 0.0,
            message_age: 0,
            message_wait_left: 0,
            message_paused: false,
            message_controls_done: 0,
            message_speed_override: None,
            blink_frames: 0,
            map_transform: [0,0,100],
            shake_extra: (0, 0),
            camera_lock: crate::camera_lock::CameraLock::default(),
            scene_camera: (None, None),
            camera_extra: (0, 0),
            base: Image::new(1, 1),
            autotiles: Vec::new(),
            tileset_index: usize::MAX,
            chip_settings: std::collections::HashMap::new(),
            chipset_override: None,
            overwritten_cells: std::collections::HashMap::new(),
            hero: (0, 0),
            hero_pixel: (-1, -1),
            hero_row: 0,
            hero_col: 1,
            hero_direction: 2,
            hero_target: None,
            hero_walk_frames: 0,
            hero_animation_frequency: 3,
            hero_speed_setting: 3,
            hero_opacity: 255,
            hero_visible: true,
            hero_above_hero: false,
            hero_shake_offset: (0, 0),
            hero_height_px: 0,
            hero_shadow_sheet: None,
            event_shadow_sheets: Vec::new(),
            follower_shadow_sheets: Vec::new(),
            frame_index: 0,
            frame: None,
            frame_version: 0,
            stop_non_picture: false,
            frozen_base: None,
            last_error: String::new(),
            missing_pictures: Vec::new(),
            reported_missing: std::collections::HashSet::new(),
        };
        session.reload_tileset()?;
        let font_size = (session.project.screen_height as f32 * 28.0 / 960.0).clamp(12.0, 28.0);
        session.font = load_session_font(root, &data, &session.project, font_size);
        if session.font.is_none() {
            session.last_error = "no usable deployment or system font for dialogue".to_string();
        }
        // The starting hero graphic is `Data/`-relative (e.g. CharaChipA/a_02.png),
        // unlike the tile chips which are `MapChip/`-relative.
        let hero_name = session.project.starting_hero_graphic.trim().to_string();
        if !hero_name.is_empty() {
            // The cache root is `Data`, so strip a leading `Data/` rather than
            // adding one.
            let rel = strip_data_prefix(&hero_name);
            session.hero_sheet = session.cache.get(&data, rel).cloned();
            if session.hero_sheet.is_none() {
                session.last_error = format!("hero sheet {rel} could not be decoded");
            }
        }
        // Choice window/cursor graphics: system database type 10,
        // entries 1 and 2. An empty name (Misao) means no window frame;
        // the cursor bar still draws.
        if let Some(bytes) =
            crate::deployment_files::read_file(root, &remap("Data/BasicData/SysDatabase.dat"))
        {
            if let Ok(db) = crate::wolfformat::database::DataBaseDat::parse(&bytes) {
                let entry_image = |session: &mut Self, entry: usize| -> Option<Image> {
                    let name = db
                        .types
                        .get(10)?
                        .entries
                        .get(entry)?
                        .strings
                        .first()?
                        .trim()
                        .replace('\\', "/");
                    if name.is_empty() {
                        return None;
                    }
                    let rel = crate::deployment_files::remap_basic_path(
                        strip_data_prefix(&name),
                        folder,
                    );
                    session.cache.get(&data, &rel).cloned()
                };
                session.choice_window_image = entry_image(&mut session, 1);
                session.choice_cursor_image = entry_image(&mut session, 2);
                session.pause_image = entry_image(&mut session, 0);
                let divisions = |entry: usize| {
                    db.types
                        .get(10)
                        .and_then(|t| t.entries.get(entry))
                        .and_then(|e| e.numbers.first().copied())
                        .unwrap_or(1)
                        .clamp(1, 256)
                };
                session.pause_divisions = divisions(0);
                session.cursor_divisions = divisions(2);
            }
        }
        Ok(session)
    }

    /// Resolves the current map's tileset images.
    fn reload_tileset(&mut self) -> Result<(), String> {
        let index = self
            .chipset_override
            .unwrap_or_else(|| self.map.tileset_id.max(0) as usize);
        let tileset = self
            .tilesets
            .tilesets
            .get(index)
            .ok_or_else(|| format!("map references tileset {index} which does not exist"))?
            .clone();
        let data = crate::deployment_files::data_dir(&self.root);
        let base_rel = tileset.base_tileset_file.trim_start_matches('/').to_string();
        let base = self
            .cache
            .get(&data, &base_rel)
            .cloned()
            .ok_or_else(|| format!("cannot decode base tileset {base_rel}"))?;
        let mut autotiles = Vec::with_capacity(tileset.auto_tile_files.len());
        for name in &tileset.auto_tile_files {
            if name.trim().is_empty() {
                autotiles.push(None);
                continue;
            }
            let rel = name.trim_start_matches('/').to_string();
            autotiles.push(self.cache.get(&data, &rel).cloned());
        }
        self.base = base;
        self.autotiles = autotiles;
        self.tileset_index = index;
        Ok(())
    }

    /// Loads the destination before moving the hero. IDs refer to Map<number>.mps,
    /// not arbitrary filenames containing the same digits.
    pub fn teleport(&mut self, map_id: i32, x: i32, y: i32) -> Result<(), String> {
        let directory = self.root.join("Data/MapData");
        let names = std::fs::read_dir(&directory)
            .map_err(|e| format!("map directory: {e}"))?
            .filter_map(|entry| entry.ok())
            .filter_map(|entry| entry.file_name().into_string().ok())
            .collect::<Vec<_>>();
        let destination = map_name_for_id(&names, map_id)
            .ok_or_else(|| format!("teleport destination map {map_id} not found"))?;
        self.teleport_to(&destination, x, y)
    }

    /// Teleports to a named map (database-resolved destination file).
    pub fn teleport_to(&mut self, map_name: &str, x: i32, y: i32) -> Result<(), String> {
        if self.map_name != map_name {
            self.load_map(map_name)?;
        }
        self.set_hero(x, y);
        Ok(())
    }

    /// Switches maps, reloading the tileset only when it changes.
    pub fn load_map(&mut self, map_name: &str) -> Result<(), String> {
        let file_name = format!("{map_name}.mps");
        let bytes = crate::deployment_files::read_map_file(&self.root, map_name)
            .ok_or_else(|| format!("{file_name}: not found"))?;
        let map = MapFile::parse(&bytes).map_err(|e| format!("{map_name}.mps: {e}"))?;
        let new_index = map.tileset_id.max(0) as usize;
        self.map = map;
        self.map_name = map_name.to_string();
        // Chip overrides revert on map change.
        self.chip_settings.clear();
        self.chipset_override = None;
        self.overwritten_cells.clear();
        self.hero_target = None;
        self.camera_lock.reset();
        self.scene_camera = (None, None);
        self.events.clear();
        self.event_sheets.clear();
        self.followers.clear();
        self.follower_sheets.clear();
        self.frame = None;
        self.frame_version = self.frame_version.wrapping_add(1);
        self.stop_non_picture = false;
        self.frozen_base = None;
        if new_index != self.tileset_index {
            self.reload_tileset()?;
        }
        Ok(())
    }

    /// Replaces the picture list, decoding any sheets not already cached.
    ///
    /// Each spec carries anchor/blend (option word), opacity, zoom and
    /// angle through to the compositor; divided sheets are cut to the
    /// spec's pattern cell here.
    pub fn start_colour_pulse(&mut self, slot:i32, raw:[i32;3], duration:i32, saw:bool) {
        if self.colour_pulses.get(&slot).is_some_and(|p| p.same_as(raw, duration, saw, false)) {
            return;
        }
        self.colour_pulses.insert(slot,crate::picture_effect::ColourPulse::new(raw,duration,saw));
        self.invalidate();
    }
    pub fn clear_picture_queue(&mut self,from:i32,to:i32) {
        for picture in &mut self.pictures {
            if (from..=to).contains(&picture.slot) {picture.tween=None;}
        }
        self.invalidate();
    }
    pub fn apply_picture_filter(
        &mut self,
        slot: i32,
        filter: crate::picture_effect::PictureFilter,
    ) {
        self.picture_filters.entry(slot).or_default().push(filter);
        self.invalidate();
    }

    pub fn clear_picture_filters(&mut self, slot: i32) {
        if self.picture_filters.remove(&slot).is_some() {
            self.invalidate();
        }
    }

    /// Conversion filter stacks by slot, for the save snapshot.
    pub fn picture_filters(
        &self,
    ) -> &std::collections::HashMap<i32, Vec<crate::picture_effect::PictureFilter>> {
        &self.picture_filters
    }

    /// Replaces every conversion filter stack (save load).
    pub fn set_picture_filters(
        &mut self,
        filters: std::collections::HashMap<
            i32,
            Vec<crate::picture_effect::PictureFilter>,
        >,
    ) {
        if self.picture_filters != filters {
            self.picture_filters = filters;
            self.invalidate();
        }
    }

    pub fn clear_picture_effects(&mut self, slot: i32) {
        self.colour_pulses.remove(&slot);
        self.picture_shakes.remove(&slot);
        self.picture_auto_zooms.remove(&slot);
    }
    pub fn start_picture_flash(&mut self, slot: i32, raw: [i32; 3], duration: i32) {
        if self.colour_pulses.get(&slot).is_some_and(|p| p.same_as(raw, duration, true, true)) {
            return;
        }
        self.colour_pulses.insert(slot, crate::picture_effect::ColourPulse::flash(raw, duration));
        self.invalidate();
    }
    pub fn start_picture_blink(&mut self, slot: i32, raw: [i32; 3], duration: i32) {
        self.colour_pulses.insert(slot, crate::picture_effect::ColourPulse::blink_once(raw, duration));
        self.invalidate();
    }
    pub fn start_picture_shake(&mut self, slot: i32, duration: i32, dx: i32, dy: i32) {
        let frames = duration.max(1);
        self.picture_shakes.insert(slot, (frames, frames, dx, dy));
        self.invalidate();
    }
    pub fn start_picture_auto_zoom(&mut self, slot: i32, dx: i32, dy: i32, duration: i32) {
        if dx == 0 && dy == 0 {
            self.picture_auto_zooms.remove(&slot);
        } else {
            self.picture_auto_zooms.insert(slot, (dx, dy, duration.max(1), 0));
        }
        self.invalidate();
    }
    pub fn set_character_colour_offsets(
        &mut self,
        hero: [i32; 3],
        events: Vec<[i32; 3]>,
        followers: Vec<[i32; 3]>,
    ) {
        if self.hero_colour_offset != hero
            || self.event_colour_offsets != events
            || self.follower_colour_offsets != followers
        {
            self.hero_colour_offset = hero;
            self.event_colour_offsets = events;
            self.follower_colour_offsets = followers;
            self.invalidate();
        }
    }
    pub fn set_stop_non_picture(&mut self, stopped: bool) {
        if stopped {
            if !self.stop_non_picture {
                self.stop_non_picture = true;
                self.frozen_base = None;
                self.invalidate();
            }
        } else if self.stop_non_picture {
            self.stop_non_picture = false;
            self.frozen_base = None;
            self.invalidate();
        }
    }

    pub fn stop_non_picture(&self) -> bool {
        self.stop_non_picture
    }

    pub fn tick_picture_effects(&mut self) {
        // StopNonPic freezes negative (background) picture layers, so
        // their pulses, shakes and auto zooms hold still too; pictures
        // numbered 0 and above keep animating.
        let stop_non_picture = self.stop_non_picture;
        let frozen = |slot: &i32| stop_non_picture && *slot < 0;
        let mut active = false;
        for (slot, pulse) in self.colour_pulses.iter_mut() {
            if frozen(slot) {
                continue;
            }
            pulse.tick();
            active = true;
        }
        self.colour_pulses
            .retain(|slot, pulse| frozen(slot) || !pulse.is_done());
        self.picture_shakes.retain(|slot, shake| {
            if frozen(slot) {
                return true;
            }
            shake.0 -= 1;
            active = true;
            shake.0 > 0
        });
        for (slot, zoom) in self.picture_auto_zooms.iter_mut() {
            if frozen(slot) {
                continue;
            }
            zoom.3 = (zoom.3 + 1) % (zoom.2.max(1) * 2);
            active = true;
        }
        if active {
            self.invalidate();
        }
    }
    /// Captures the current scene as a picture sheet. Map capture excludes
    /// foreground pictures (slot >= 0); full capture is the last composed
    /// frame when one exists.
    fn capture_picture(&mut self, map_only: bool) -> Image {
        let width = self.project.screen_width.max(1);
        let height = self.project.screen_height.max(1);
        if !map_only {
            if let Some(frame) = &self.frame {
                return frame.clone();
            }
        }
        let saved_pictures = std::mem::take(&mut self.pictures);
        let saved_sheets = std::mem::take(&mut self.picture_sheets);
        if map_only {
            let (pictures, sheets): (Vec<_>, Vec<_>) = saved_pictures
                .iter()
                .zip(saved_sheets.iter())
                .filter(|(draw, _)| draw.slot < 0)
                .map(|(draw, sheet)| (draw.clone(), sheet.clone()))
                .unzip();
            self.pictures = pictures;
            self.picture_sheets = sheets;
        }
        self.frame = None;
        let (image, _) = self.compose_scene(width, height);
        self.pictures = saved_pictures;
        self.picture_sheets = saved_sheets;
        self.frame = None;
        self.invalidate();
        image
    }

    /// Decodes the inline images (`\i[n]` / `\img[path]`) the given
    /// texts reference, keyed by the path the markup carries.
    fn inline_images(&mut self, texts: &[&str]) -> HashMap<String, Image> {
        let data = crate::deployment_files::data_dir(&self.root);
        let mut images = HashMap::new();
        for text in texts {
            for path in text::inline_image_paths(text) {
                if images.contains_key(&path) {
                    continue;
                }
                let rel = crate::deployment_files::remap_basic_path(
                    strip_data_prefix(&path),
                    Some(&self.basic_folder),
                );
                if let Some(image) = self.cache.get(&data, &rel).cloned() {
                    images.insert(path, image);
                }
            }
        }
        images
    }

    pub fn set_pictures(&mut self, specs: &[PictureSpec]) -> Result<(), String> {
        let data = crate::deployment_files::data_dir(&self.root);
        let previous: Vec<PictureDraw> = self.pictures.clone();
        let mut pictures = Vec::with_capacity(specs.len());
        let mut sheets = Vec::with_capacity(specs.len());
        for spec in specs {
            if spec.name.trim().is_empty() {
                continue;
            }
            let name = spec.name.clone();
            let generated = name.starts_with("@text:") || name.starts_with("@fill:")
                || name.starts_with("@shape:");
            if generated && !self.cache.images.contains_key(&name) {
                let inline = match name.strip_prefix("@text:") {
                    Some(hex) if hex.len() % 2 == 0 => {
                        let bytes: Vec<u8> = (0..hex.len())
                            .step_by(2)
                            .filter_map(|i| u8::from_str_radix(&hex[i..i + 2], 16).ok())
                            .collect();
                        let raw = String::from_utf8_lossy(&bytes).into_owned();
                        self.inline_images(&[&raw])
                    }
                    _ => HashMap::new(),
                };
                match generated_picture(&name, self.font.as_mut(), &self.text_palette.clone(), &inline) {
                    Ok(image) => {
                        if self.cache.bytes + image.rgba.len() > MAX_CACHE_BYTES {
                            self.cache.clear();
                        }
                        self.cache.bytes += image.rgba.len();
                        self.cache.images.insert(name.clone(), Some(image));
                    }
                    Err(error) => {
                        // A generated picture that cannot rasterise is
                        // skipped like a missing sheet, not fatal.
                        self.last_error = error;
                        self.cache.images.insert(name.clone(), None);
                    }
                }
            }
            let capture = if name.starts_with("@screenshot:") {
                Some(false)
            } else if name.starts_with("@map-screenshot:") {
                Some(true)
            } else {
                None
            };
            if let Some(map_only) = capture {
                if !self.cache.images.contains_key(&name) {
                    let image = self.capture_picture(map_only);
                    if self.cache.bytes + image.rgba.len() > MAX_CACHE_BYTES {
                        self.cache.clear();
                    }
                    self.cache.bytes += image.rgba.len();
                    self.cache.images.insert(name.clone(), Some(image));
                }
            }
            let (rel, cut) = if let Some(rest) = name.strip_prefix("@cut:") {
                let mut parts = rest.splitn(5, ':');
                let nums: Vec<i32> = parts.by_ref().take(4)
                    .map(|v| v.parse().unwrap_or(0)).collect();
                let path = parts.next().unwrap_or_default().to_string();
                (strip_data_prefix(&path).to_string(),
                 Some((nums[0], nums[1], nums[2], nums[3])))
            } else {
                (
                    crate::deployment_files::remap_basic_path(
                        strip_data_prefix(&name),
                        Some(&self.basic_folder),
                    ),
                    None,
                )
            };
            // A leading '$' on the file name is a sheet marker some
            // databases carry; the file on disk may not have it.
            // Scripts also name a sheet by one extension while the
            // deployment ships another (asked .png, stored .jpg).
            let sheet = self.cache.get(&data, &rel).cloned().or_else(|| {
                let (dir, base) = rel.rsplit_once('/').unwrap_or(("", &rel));
                let join = |name: &str| {
                    if dir.is_empty() { name.to_string() } else { format!("{dir}/{name}") }
                };
                let mut candidates: Vec<String> = Vec::new();
                if let Some(stripped) = base.strip_prefix('$') {
                    candidates.push(join(stripped));
                }
                let stem = base.rsplit_once('.').map_or(base, |(stem, _)| stem);
                for ext in ["png", "jpg", "jpeg", "bmp", "webp", "gif"] {
                    let alt = join(&format!("{stem}.{ext}"));
                    if alt != rel {
                        candidates.push(alt);
                    }
                }
                candidates.iter().find_map(|alt| self.cache.get(&data, alt).cloned())
            });
            let Some(sheet) = sheet else {
                // A missing optional picture must not end the game.
                // An empty file name ("ero/") is a script leaving a
                // layer blank, not a missing sheet: skip it quietly.
                let base = rel.rsplit('/').next().unwrap_or_default();
                if !base.is_empty() {
                    self.last_error = format!("picture sheet {rel} could not be decoded");
                    if !rel.starts_with('@') && self.reported_missing.insert(rel.clone()) {
                        self.missing_pictures.push(rel.clone());
                    }
                }
                continue;
            };
            let mut sheet = match cut {
                Some((left, top, right, bottom)) => crop_image(&sheet, left, top, right, bottom),
                None => sheet,
            };
            if let Some(filters) = self.picture_filters.get(&spec.slot) {
                for filter in filters {
                    crate::picture_effect::apply_picture_filter(&mut sheet, *filter);
                }
            }
            let sheet = picture_cell(&sheet, spec.columns, spec.rows, spec.pattern);
            let mut spec = spec.clone();
            // "Same as before" blend/zoom resolve against the slot's
            // previous draw when the caller did not already resolve them.
            if spec.blend() == picture::BLEND_SAME || spec.zoom_mode() == picture::ZOOM_SAME {
                if let Some(prev) = previous.iter().find(|d| d.slot == spec.slot) {
                    let mut prev_spec = PictureSpec::new(prev.slot, String::new(), prev.x, prev.y,
                        prev.blend << 8);
                    prev_spec.zoom_x = prev.zoom_x;
                    prev_spec.zoom_y = prev.zoom_y;
                    spec.resolve_same(Some(&prev_spec));
                } else {
                    spec.resolve_same(None);
                }
            }
            pictures.push(spec.to_draw());
            sheets.push(Some(sheet));
        }
        self.pictures = pictures;
        self.picture_sheets = sheets;
        self.invalidate();
        Ok(())
    }

    /// Sets the map event sprites to draw.
    ///
    /// `specs` are `(graphicFile, tileX, tileY, row, col, opacity)`. The file name is
    /// resolved the same way the Kotlin loader does: as-is when it already resolves
    /// under `Data/`, otherwise under `Data/CharaChip/`.
    pub fn set_events(&mut self, specs: &[(String, i32, i32, u32, u32, i32)]) -> Result<(),String> {
        let with_px: Vec<(String, i32, i32, u32, u32, i32, i32, i32, bool, i32)> = specs
            .iter()
            .map(|(n, x, y, r, c, o)| (n.clone(), *x, *y, *r, *c, *o, -1, -1, false, 0))
            .collect();
        self.set_events_px(&with_px)
    }

    /// Same as [set_events], with sub-tile pixel positions appended.
    pub fn set_events_px(
        &mut self,
        specs: &[(String, i32, i32, u32, u32, i32, i32, i32, bool, i32)],
    ) -> Result<(), String> {
        let data = crate::deployment_files::data_dir(&self.root);
        let mut events = Vec::with_capacity(specs.len());
        let mut sheets = Vec::with_capacity(specs.len());
        for (name, tx, ty, row, col, opacity, px, py, above_hero, blend) in specs {
            if name.trim().is_empty() {
                continue;
            }
            let rel = strip_data_prefix(name);
            let direct = rel.to_string();
            let fallback = format!("CharaChip/{rel}");
            let sheet = match self.cache.get(&data, &direct).cloned() {
                Some(image) => Some(image),
                None => self.cache.get(&data, &fallback).cloned(),
            };
            let Some(sheet) = sheet else {
                let error=format!("event sheet {direct} could not be decoded");
                self.last_error=error.clone();
                return Err(error);
            };
            events.push(EventSprite {
                tile_x: *tx,
                tile_y: *ty,
                pixel_x: *px,
                pixel_y: *py,
                row: *row,
                col: *col,
                opacity: (*opacity).clamp(0, 255),
                above_hero: *above_hero,
                height_px: 0,
                blend: *blend,
            });
            sheets.push(Some(sheet));
        }
        self.events = events;
        self.event_sheets = sheets;
        self.invalidate();
        Ok(())
    }

    pub fn event_count(&self) -> usize {
        self.events.len()
    }

    /// Sets the party followers to draw, nearest the leader first. Graphic
    /// names resolve like event graphics: under `Data/` as written, else
    /// under `Data/CharaChip/`.
    pub fn set_followers(
        &mut self,
        specs: &[(String, FollowerSprite)],
    ) -> Result<(), String> {
        let data = crate::deployment_files::data_dir(&self.root);
        let mut followers = Vec::with_capacity(specs.len());
        let mut sheets = Vec::with_capacity(specs.len());
        for (name, sprite) in specs {
            if name.trim().is_empty() {
                continue;
            }
            let rel = strip_data_prefix(name);
            let direct = rel.to_string();
            let fallback = format!("CharaChip/{rel}");
            let sheet = match self.cache.get(&data, &direct).cloned() {
                Some(image) => Some(image),
                None => self.cache.get(&data, &fallback).cloned(),
            };
            let Some(sheet) = sheet else {
                let error = format!("follower sheet {direct} could not be decoded");
                self.last_error = error.clone();
                return Err(error);
            };
            followers.push(*sprite);
            sheets.push(Some(sheet));
        }
        self.followers = followers;
        self.follower_sheets = sheets;
        self.invalidate();
        Ok(())
    }

    pub fn follower_count(&self) -> usize {
        self.followers.len()
    }

    /// Sets a free-transform quad on a picture slot (自由変形).
    pub fn set_free_transform(&mut self, slot: i32, quad: FreeTransform) {
        if let Some(draw) = self.pictures.iter_mut().find(|p| p.slot == slot) {
            draw.free_transform = Some(quad);
            self.invalidate();
        }
    }

    /// Starts a tween on a picture slot (処理時間 tween and 発動ディレイ).
    pub fn set_tween(&mut self, slot: i32, tween: Tween) {
        if let Some(draw) = self.pictures.iter_mut().find(|p| p.slot == slot) {
            draw.tween = Some(tween);
            self.invalidate();
        }
    }

    /// True while any picture has an active tween.
    pub fn has_active_tween(&self) -> bool {
        self.pictures
            .iter()
            .any(|p| p.tween.map(|t| t.is_active()).unwrap_or(false))
    }

    /// Sets the message to draw in-frame, or `None` to clear it.
    pub fn set_message(&mut self, message: Option<String>) {
        let value = message.unwrap_or_default();
        if self.message != value {
            self.message = value;
            // Choices are cleared explicitly by the caller: a choice
            // right after a message shows both at once, so setting
            // the message must not drop the choice window.
            self.message_reveal = 0.0;
            self.message_age = 0;
            self.blink_frames = 0;
            self.message_wait_left = self.window_layout.message_wait.max(0);
            self.message_paused = false;
            self.message_controls_done = 0;
            self.message_speed_override = None;
            // The cached scene has no message box in it; only the
            // presented version moves.
            self.frame_version = self.frame_version.wrapping_add(1);
        }
    }

    /// Sets the choice window: options plus the highlighted row.
    pub fn set_choices(&mut self, choices: Vec<String>, selected: i32) {
        if self.choices != choices || self.selected_choice != selected {
            self.choices = choices;
            self.selected_choice = selected;
            self.frame_version = self.frame_version.wrapping_add(1);
        }
    }

    pub fn choices(&self) -> &[String] {
        &self.choices
    }

    /// Sets the name-entry form drawn over the scene, or clears it.
    pub fn set_name_entry(&mut self, entry: Option<(String, i32)>) {
        if self.name_entry != entry {
            self.name_entry = entry;
            self.invalidate();
        }
    }

    /// Sets the host save/load selection lines; empty clears it.
    pub fn set_save_selection(&mut self, lines: Vec<String>) {
        if self.save_selection != lines {
            self.save_selection = lines;
            self.frame_version = self.frame_version.wrapping_add(1);
        }
    }

    pub fn choice_window_image(&self) -> Option<&Image> {
        self.choice_window_image.as_ref()
    }

    pub fn choice_cursor_image(&self) -> Option<&Image> {
        self.choice_cursor_image.as_ref()
    }

    pub fn set_text_palette(&mut self, palette: Vec<[u8; 3]>) {
        if self.text_palette != palette {
            self.text_palette = palette;
            self.frame_version = self.frame_version.wrapping_add(1);
        }
    }

    fn message_total(&self) -> usize {
        text::visible_char_count(&self.message)
    }

    /// True once every character is on screen (or speed is instant).
    pub fn message_fully_shown(&self) -> bool {
        self.message.is_empty()
            || (self.window_layout.message_speed <= 0 && self.message_speed_override.is_none())
            || self.message_reveal >= self.message_total() as f32
    }

    /// `\^`: the message closes itself once fully shown.
    pub fn message_auto_close(&self) -> bool {
        self.message_fully_shown()
            && text::message_controls(&self.message)
                .iter()
                .any(|(_, c)| *c == text::MessageControl::AutoClose)
    }

    /// A confirm press while text is still typing (or paused at `\!`)
    /// completes/resumes it instead of closing the window. Returns true
    /// when the press was consumed that way.
    pub fn complete_message(&mut self) -> bool {
        if self.message.is_empty() || self.message_fully_shown() && !self.message_paused {
            return false;
        }
        if self.message_paused {
            self.message_paused = false;
            return true;
        }
        self.message_reveal = self.message_total() as f32;
        self.message_wait_left = 0;
        self.blink_frames = 0;
        true
    }

    /// One frame of typewriter progress (Sys9 speed, Sys10 first wait,
    /// `\>` instant spans, `\.` quarter-second waits, `\!` pauses,
    /// `\sp[n]` speed changes).
    pub fn tick_message(&mut self) {
        self.blink_frames = self.blink_frames.wrapping_add(1);
        if self.message.is_empty() {
            // An animated choice cursor still needs fresh frames.
            if !self.choices.is_empty() && self.cursor_divisions > 1 {
                self.frame_version = self.frame_version.wrapping_add(1);
            }
            return;
        }
        self.message_age += 1;
        self.frame_version = self.frame_version.wrapping_add(1);
        let was_fully_shown = self.message_fully_shown();
        if self.message_wait_left > 0 {
            self.message_wait_left -= 1;
            return;
        }
        if self.message_paused || self.message_fully_shown() {
            return;
        }
        let fps = self.project.fps.clamp(1, 240) as f32;
        let controls = text::message_controls(&self.message);
        // Instant spans and speed changes at the current position apply
        // before this frame's characters.
        loop {
            let Some(&(pos, control)) = controls.get(self.message_controls_done) else {
                break;
            };
            if (pos as f32) > self.message_reveal {
                break;
            }
            self.message_controls_done += 1;
            match control {
                text::MessageControl::Instant(true) => {
                    let end = controls[self.message_controls_done..]
                        .iter()
                        .find(|(_, c)| *c == text::MessageControl::Instant(false))
                        .map_or(self.message_total(), |(p, _)| *p);
                    self.message_reveal = self.message_reveal.max(end as f32);
                }
                text::MessageControl::Speed(speed) => {
                    self.message_speed_override = Some(speed);
                }
                text::MessageControl::Wait => {
                    self.message_wait_left = (fps / 4.0).round() as i32;
                    return;
                }
                text::MessageControl::Pause => {
                    self.message_paused = true;
                    return;
                }
                _ => {}
            }
        }
        let speed = self
            .message_speed_override
            .unwrap_or(self.window_layout.message_speed as f32);
        if speed <= 0.0 {
            self.message_reveal = self.message_total() as f32;
            if !was_fully_shown {
                self.blink_frames = 0;
            }
            return;
        }
        let mut next = self.message_reveal + speed / fps;
        // Stop exactly at the next wait/pause so it is not skipped over.
        if let Some(&(pos, control)) = controls.get(self.message_controls_done) {
            if matches!(control, text::MessageControl::Wait | text::MessageControl::Pause)
                && next >= pos as f32
            {
                next = pos as f32;
            }
        }
        self.message_reveal = next.min(self.message_total() as f32);
        if !was_fully_shown && self.message_fully_shown() {
            // The continue caret starts its blink visible, whenever
            // the typewriter happened to finish.
            self.blink_frames = 0;
        }
    }

    pub fn set_window_layout(&mut self, layout: WindowLayout) {
        if self.window_layout != layout {
            self.window_layout = layout;
            self.frame_version = self.frame_version.wrapping_add(1);
        }
    }

    /// Pushes a complete scene from an external engine in one call.
    ///
    /// The Kotlin engine still owns map loading, triggers, the interpreter and the
    /// database; what it hands over here is purely what to draw. `spec` lines are:
    ///
    /// ```text
    /// map=<MapNNN>          switch map
    /// tick=<n>              engine tick (autotile animation clock)
    /// hero=<x>,<y>[,<pixelX>,<pixelY>,<row>,<col>,<opacity>,<above>][/<visible>][|<r>,<g>,<b>][;<heightPx>;<shadowFile>]
    /// cam=<dx>,<dy>         extra camera offset
    /// camlock=<x>,<y>       absolute locked camera axes (empty = follow)
    /// mapzoom=<cx>,<cy>,<zoomPercent>  map zoom (effect 290)
    /// msg=<text>            message text (empty clears)
    /// choice=<sel>|<opt>...  choice window
    /// pic=<slot>|<file>|<x>|<y>|<option>[|<columns>|<rows>|<pattern>
    ///     [|<opacity>|<zoomX>|<zoomY>|<angle>
    ///     [|<colourR>|<colourG>|<colourB>|<displayType>|<fillW>|<fillH>|<filters>|<zOrder>]]]
    /// ev=<file>|<x>|<y>|<row>|<col>|<opacity>[|<pixelX>|<pixelY>|<above>|<r>,<g>,<b>|<blend>[|<heightPx>|<shadowFile>]]
    /// fol=<file>|<pixelX>|<pixelY>|<row>|<col>|<opacity>[|<above>|<r>,<g>,<b>[|<heightPx>|<shadowFile>]]
    ///
    /// `<filters>` is the conversion stack (effect 290 types 21-24 and
    /// 26) as comma-separated `21:<hue>:<sat>:<bright>`, `22:<hue>`,
    /// `23:<radius>`, `24` and
    /// `26:<beforeMin>:<beforeMax>:<afterMin>:<afterMax>` entries,
    /// followed by the type 28 z-order; an omitted stack clears the
    /// slot's filters.
    /// ```
    ///
    /// Unknown lines are ignored rather than rejecting the whole update, so a newer
    /// caller cannot break an older library.
    pub fn apply_scene(&mut self, spec: &str) -> Result<(), String> {
        let mut pictures: Vec<PictureSpec> = Vec::new();
        let mut events: Vec<(String, i32, i32, u32, u32, i32, i32, i32, bool, i32)> = Vec::new();
        let mut followers: Vec<(String, FollowerSprite)> = Vec::new();
        let mut follower_colours: Vec<[i32; 3]> = Vec::new();
        let mut event_colours: Vec<[i32; 3]> = Vec::new();
        let mut event_heights: Vec<i32> = Vec::new();
        let mut event_shadows: Vec<Option<String>> = Vec::new();
        let mut follower_shadows: Vec<Option<String>> = Vec::new();
        let mut hero_height_px: i32 = 0;
        let mut hero_shadow: Option<String> = None;
        let mut picture_filters: std::collections::HashMap<
            i32,
            Vec<crate::picture_effect::PictureFilter>,
        > = std::collections::HashMap::new();
        let mut hero_colour = [0i32; 3];
        let parse_colour = |value: Option<&str>| -> [i32; 3] {
            let mut colour = [0i32; 3];
            if let Some(value) = value {
                for (index, part) in value.split(',').take(3).enumerate() {
                    colour[index] = part.trim().parse().unwrap_or(0);
                }
            }
            colour
        };
        let mut message: Option<String> = None;
        let mut choices_spec: Option<String> = None;
        let mut new_map: Option<String> = None;
        let mut hero: Option<(i32, i32, bool, i32, i32, u32, u32, i32, bool)> = None;
        let mut cam: Option<(i32, i32)> = None;
        let mut camlock: (Option<i32>, Option<i32>) = (None, None);

        for line in spec.lines() {
            let line = line.trim();
            if line.is_empty() {
                continue;
            }
            let Some((kind, value)) = line.split_once('=') else {
                continue;
            };
            match kind {
                "map" => new_map = Some(value.trim().to_string()),
                "tick" => {
                    if let Ok(tick) = value.trim().parse::<u32>() {
                        if self.frame_index != tick {
                            self.frame_index = tick;
                            self.invalidate();
                        }
                    }
                }
                "hero" => {
                    let mut extra = value.split(';');
                    let value = extra.next().unwrap_or_default();
                    hero_height_px = extra
                        .next()
                        .and_then(|v| v.trim().parse().ok())
                        .unwrap_or(0);
                    hero_shadow = extra
                        .next()
                        .map(|v| v.trim().to_string())
                        .filter(|v| !v.is_empty());
                    let (value, colour) = match value.split_once('|') {
                        Some((coords, colour)) => (coords, Some(colour)),
                        None => (value, None),
                    };
                    hero_colour = parse_colour(colour);
                    let (coords, visible) = match value.split_once('/') {
                        Some((c, v)) => (c, v.trim() != "0"),
                        None => (value, true),
                    };
                    let parts: Vec<i32> = coords
                        .split(',')
                        .map(|v| v.trim().parse().unwrap_or(0))
                        .collect();
                    if parts.len() >= 2 {
                        hero = Some((
                            parts[0],
                            parts[1],
                            visible,
                            parts.get(2).copied().unwrap_or(-1),
                            parts.get(3).copied().unwrap_or(-1),
                            parts.get(4).copied().unwrap_or(0).max(0) as u32,
                            parts.get(5).copied().unwrap_or(1).max(0) as u32,
                            parts.get(6).copied().unwrap_or(255),
                            parts.get(7).copied().unwrap_or(0) != 0,
                        ));
                    }
                }
                "cam" => {
                    let mut parts = value.split(',');
                    if let (Some(dx), Some(dy)) = (parts.next(), parts.next()) {
                        if let (Ok(dx), Ok(dy)) = (dx.trim().parse(), dy.trim().parse()) {
                            cam = Some((dx, dy));
                        }
                    }
                }
                "camlock" => {
                    let mut parts = value.split(',');
                    let axis = |part: Option<&str>| {
                        part.and_then(|v| v.trim().parse::<i32>().ok())
                    };
                    camlock = (axis(parts.next()), axis(parts.next()));
                }
                "mapzoom" => {
                    let parts: Vec<i32> = value.split(',')
                        .map(|v| v.trim().parse().unwrap_or(0)).collect();
                    if parts.len() >= 3 {
                        self.set_map_transform([parts[0], parts[1], parts[2].max(1)]);
                    }
                }
                "msg" => message = Some(value.to_string()),
                "choice" => choices_spec = Some(value.to_string()),
                "pic" => {
                    let parts: Vec<&str> = value.split('|').collect();
                    if let Some(spec) = PictureSpec::parse_pipe(&parts) {
                        if let Some(encoded) = parts.get(18) {
                            let filters = parse_picture_filters(encoded);
                            if !filters.is_empty() {
                                picture_filters.insert(spec.slot, filters);
                            }
                        }
                        pictures.push(spec);
                    }
                }
                "ev" => {
                    let parts: Vec<&str> = value.split('|').collect();
                    if parts.len() >= 6 {
                        events.push((
                            parts[0].to_string(),
                            parts[1].trim().parse().unwrap_or(0),
                            parts[2].trim().parse().unwrap_or(0),
                            parts[3].trim().parse().unwrap_or(0),
                            parts[4].trim().parse().unwrap_or(0),
                            parts[5].trim().parse().unwrap_or(255),
                            parts.get(6).map(|v| v.trim().parse().unwrap_or(-1)).unwrap_or(-1),
                            parts.get(7).map(|v| v.trim().parse().unwrap_or(-1)).unwrap_or(-1),
                            parts.get(8).is_some_and(|v| v.trim() == "1"),
                            parts.get(10).map(|v| v.trim().parse().unwrap_or(0)).unwrap_or(0),
                        ));
                        event_colours.push(parse_colour(parts.get(9).copied()));
                        event_heights.push(
                            parts
                                .get(11)
                                .and_then(|v| v.trim().parse().ok())
                                .unwrap_or(0),
                        );
                        event_shadows.push(
                            parts
                                .get(12)
                                .map(|v| v.trim().to_string())
                                .filter(|v| !v.is_empty()),
                        );
                    }
                }
                "fol" => {
                    if let Some((name, sprite, shadow)) = parse_follower(value) {
                        let colour = value.split('|').nth(7);
                        follower_colours.push(parse_colour(colour));
                        follower_shadows.push(shadow);
                        followers.push((name, sprite));
                    }
                }
                _ => {}
            }
        }

        if let Some(name) = new_map {
            if name != self.map_name {
                self.load_map(&name)?;
            }
        }
        if let Some((x, y, visible, px, py, row, col, opacity, above)) = hero {
            self.set_hero(x, y);
            self.set_hero_pixel(px, py, row, col);
            self.set_hero_opacity(opacity.clamp(0, 255) as u8);
            self.set_hero_visible(visible);
            self.set_hero_above_hero(above);
        }
        if let Some((dx, dy)) = cam {
            self.set_camera_extra(dx, dy);
        }
        // Complete snapshot: an omitted camlock line releases both axes.
        if self.scene_camera != camlock {
            self.scene_camera = camlock;
            self.invalidate();
        }
        // Scene updates are complete snapshots. An omitted message means the
        // dialogue closed, just as an omitted choice list means choices closed.
        self.set_message(message.filter(|text| !text.is_empty()));
        // Choices are always pushed so a closed window clears; the picture and event
        // lists are always pushed for the same reason.
        if let Some(spec) = choices_spec {
            let mut parts = spec.split('|');
            let selected: i32 = parts.next().and_then(|s| s.trim().parse().ok()).unwrap_or(0);
            let options: Vec<String> = parts.map(|s| s.to_string()).filter(|s| !s.is_empty()).collect();
            self.set_choices(options, selected);
        } else if !self.choices.is_empty() {
            self.set_choices(Vec::new(), 0);
        }
        // Snapshot semantics: the spec's filter stacks replace the
        // session's, so an erased or reset picture loses its filters.
        if self.picture_filters != picture_filters {
            self.picture_filters = picture_filters;
            self.invalidate();
        }
        self.set_pictures(&pictures)?;
        self.set_events_px(&events)?;
        self.set_followers(&followers)?;
        self.set_character_colour_offsets(hero_colour, event_colours, follower_colours);
        self.set_hero_height_px(hero_height_px);
        let follower_heights: Vec<i32> =
            followers.iter().map(|(_, sprite)| sprite.height_px).collect();
        self.set_entity_heights(&event_heights, &follower_heights);
        self.set_shadow_sheets(
            hero_shadow.as_deref(),
            &event_shadows,
            &follower_shadows,
        );
        Ok(())
    }

    /// Sets an extra camera offset (engine shake / scroll), in pixels.
    pub fn set_map_transform(&mut self, transform: [i32;3]) {
        if self.map_transform != transform { self.map_transform=transform; self.invalidate(); }
    }

    pub fn set_shake(&mut self, shake: &crate::map_shake::MapShake) {
        let offset = shake.pixels(self.project.tile_size);
        if self.shake_extra != offset { self.shake_extra = offset; self.invalidate(); }
    }
    pub fn fps(&self) -> i32 { self.project.fps }

    /// WOLF3 data against WOLF2, from Game.dat's version byte.
    pub fn wolf3(&self) -> bool { self.project.v3 }

    /// Ticks per autotile animation frame. Up to WOLF 3.5 the
    /// official cadence is 3 fps, one frame every 20 ticks at 60 fps;
    /// 3.5 maps (revision 0x65+, the LZ4-packed framing) keep the
    /// previous 16-tick cadence until their rate is measured.
    fn autotile_period(&self) -> u32 {
        if self.map.revision >= 0x65 { 16 } else { 20 }
    }
    pub fn chara_patterns(&self) -> i32 { self.project.chara_patterns }
    pub fn chara_directions(&self) -> i32 { self.project.chara_directions }
    pub fn move_directions(&self) -> i32 { self.project.move_directions }
    pub fn hero_square_hitbox(&self) -> bool { self.project.hero_square_hitbox }
    /// Hero move-speed stage (0..6, 3 standard) and the tables stages
    /// resolve through.
    pub fn hero_speed_stage(&self) -> i32 { self.hero_speed_setting }
    pub fn hero_speed_table(&self) -> crate::wolfformat::gamedat::SpeedTable {
        self.project.hero_speed_table()
    }
    pub fn event_speed_table(&self) -> crate::wolfformat::gamedat::SpeedTable {
        self.project.event_speed_table()
    }
    pub fn starting_hero_graphic(&self) -> &str { &self.project.starting_hero_graphic }
    pub fn set_hero_speed_setting(&mut self, setting: i32) {
        self.hero_speed_setting = setting.clamp(0, 6);
    }

    pub fn set_hero_animation_frequency(&mut self, frequency: i32) {
        self.hero_animation_frequency = frequency;
    }

    /// Follow camera at the project screen size, before locks and shake.
    fn follow_camera(&self) -> (i32, i32) {
        let tile = self.tile_size();
        let (screen_w, screen_h) = self.screen_size();
        let width = if screen_w > 0 { screen_w } else { self.map.width * tile };
        let height = if screen_h > 0 { screen_h } else { self.map.height * tile };
        let (hero_px, hero_py) = self.hero_pixel_pos();
        let camera = crate::scene::Camera::follow_px(
            &self.map, hero_px, hero_py, tile, width, height,
        );
        (camera.x, camera.y)
    }

    /// Applies one opcode 281 scroll request. MoveScreen (0) shifts the
    /// locked camera by `x`/`y` tiles, or pixels when `pixel_units` is
    /// set, clamped to the map; 1/3 release both axes; 2 locks both and
    /// 4/5 lock the X/Y axis at the current camera.
    pub fn apply_scroll(
        &mut self,
        op: i32,
        x: i32,
        y: i32,
        pixel_units: bool,
    ) -> Result<(), String> {
        let current = self.follow_camera();
        match op {
            0 => {
                let tile = i64::from(self.tile_size());
                let scale = if pixel_units { 1 } else { tile };
                let dx = (i64::from(x) * scale).clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32;
                let dy = (i64::from(y) * scale).clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32;
                let (screen_w, screen_h) = self.screen_size();
                let max = (
                    (self.map.width * self.tile_size() - screen_w).max(0),
                    (self.map.height * self.tile_size() - screen_h).max(0),
                );
                self.camera_lock.move_screen(dx, dy, current, max);
            }
            1..=5 => self.camera_lock.command(op, current)?,
            _ => return Err(format!("unsupported scroll operation {op}")),
        }
        self.invalidate();
        Ok(())
    }

    pub fn set_camera_extra(&mut self, dx: i32, dy: i32) {
        if self.camera_extra != (dx, dy) {
            self.camera_extra = (dx, dy);
            self.invalidate();
        }
    }

    /// Screen bounds of each visible picture, as `(slot, left, top, right, bottom)`.
    ///
    /// This is what the engine's "picture under the cursor" query needs, which is
    /// how WOLF's mouse-driven menus decide what was clicked.
    pub fn picture_bounds(&self) -> Vec<(i32, i32, i32, i32, i32)> {
        let mut out = Vec::with_capacity(self.pictures.len());
        for (draw, sheet) in self.pictures.iter().zip(self.picture_sheets.iter()) {
            let Some(sheet) = sheet else { continue };
            if let Some(quad) = draw.free_transform {
                let (l, t, r, b) = quad.bounds();
                out.push((draw.slot, l, t, r, b));
                continue;
            }
            let (zx, zy) = draw.effective_zoom();
            // A window picture's bounds are its box, not the tile sheet
            // it was sliced from.
            let (base_w, base_h) = if draw.display_type == 4 {
                draw.target_size
                    .unwrap_or((sheet.width as i32, sheet.height as i32))
            } else {
                (sheet.width as i32, sheet.height as i32)
            };
            let w = (base_w as f32 * zx).round().max(1.0) as i32;
            let h = (base_h as f32 * zy).round().max(1.0) as i32;
            if draw.is_rotated() {
                // Axis-aligned bounds of the corners rotated about the anchor.
                let angle = (draw.angle_tenths as f32) * std::f32::consts::PI / 1800.0;
                let (cos, sin) = (angle.cos(), angle.sin());
                let ax = w as f32 * draw.anchor.x_factor() as f32;
                let ay = h as f32 * draw.anchor.y_factor() as f32;
                let mut xs = Vec::new();
                let mut ys = Vec::new();
                for (cx, cy) in [(0.0, 0.0), (w as f32, 0.0), (0.0, h as f32), (w as f32, h as f32)] {
                    let (dx, dy) = (cx - ax, cy - ay);
                    xs.push(draw.x as f32 + dx * cos - dy * sin);
                    ys.push(draw.y as f32 + dx * sin + dy * cos);
                }
                let left = xs.iter().fold(f32::MAX, |a, b| a.min(*b)).floor() as i32;
                let right = xs.iter().fold(f32::MIN, |a, b| a.max(*b)).ceil() as i32;
                let top = ys.iter().fold(f32::MAX, |a, b| a.min(*b)).floor() as i32;
                let bottom = ys.iter().fold(f32::MIN, |a, b| a.max(*b)).ceil() as i32;
                out.push((draw.slot, left, top, right, bottom));
                continue;
            }
            let (left, top) = draw.anchor.top_left(draw.x, draw.y, w, h);
            out.push((draw.slot, left, top, left + w, top + h));
        }
        out
    }

    pub fn has_font(&self) -> bool {
        self.font.is_some()
    }

    pub fn picture_count(&self) -> usize {
        self.pictures.len()
    }

    /// Shows or hides the hero sprite. The camera still follows the hero tile.
    pub fn set_hero_visible(&mut self, visible: bool) {
        if self.hero_visible != visible {
            self.hero_visible = visible;
            self.invalidate();
        }
    }

    pub fn set_hero_above_hero(&mut self, above: bool) {
        if self.hero_above_hero != above {
            self.hero_above_hero = above;
            self.invalidate();
        }
    }

    pub fn set_hero_shake_offset(&mut self, dx: i32, dy: i32) {
        if self.hero_shake_offset != (dx, dy) {
            self.hero_shake_offset = (dx, dy);
            self.invalidate();
        }
    }

    pub fn set_hero_height_px(&mut self, height_px: i32) {
        if self.hero_height_px != height_px {
            self.hero_height_px = height_px;
            self.invalidate();
        }
    }

    /// Shadow sheets parallel to events/followers plus the hero's.
    /// Names resolve like chara graphics; empty means no shadow.
    pub fn set_shadow_sheets(
        &mut self,
        hero: Option<&str>,
        events: &[Option<String>],
        followers: &[Option<String>],
    ) {
        let data = crate::deployment_files::data_dir(&self.root);
        let load = |cache: &mut ImageCache, name: Option<&str>| -> Option<Image> {
            let name = name?.trim();
            if name.is_empty() { return None; }
            let rel = strip_data_prefix(name);
            cache.get(&data, rel).cloned()
                .or_else(|| cache.get(&data, &format!("CharaChip/{rel}")).cloned())
        };
        let hero_sheet = load(&mut self.cache, hero);
        let event_sheets: Vec<_> = events.iter().map(|n| load(&mut self.cache, n.as_deref())).collect();
        let follower_sheets: Vec<_> = followers.iter().map(|n| load(&mut self.cache, n.as_deref())).collect();
        let same = |a: &Option<Image>, b: &Option<Image>| match (a, b) {
            (None, None) => true,
            (Some(x), Some(y)) => x.width == y.width && x.height == y.height && x.rgba == y.rgba,
            _ => false,
        };
        let changed = !same(&self.hero_shadow_sheet, &hero_sheet)
            || self.event_shadow_sheets.len() != event_sheets.len()
            || self.event_shadow_sheets.iter().zip(&event_sheets).any(|(a, b)| !same(a, b))
            || self.follower_shadow_sheets.len() != follower_sheets.len()
            || self.follower_shadow_sheets.iter().zip(&follower_sheets).any(|(a, b)| !same(a, b));
        if changed {
            self.hero_shadow_sheet = hero_sheet;
            self.event_shadow_sheets = event_sheets;
            self.follower_shadow_sheets = follower_sheets;
            self.invalidate();
        }
    }

    /// Heights parallel to the drawn events/followers (jump arc and
    /// character height effect), in pixels above the ground.
    pub fn set_entity_heights(&mut self, events: &[i32], followers: &[i32]) {
        let mut changed = false;
        for (event, height) in self.events.iter_mut().zip(events.iter()) {
            if event.height_px != *height { event.height_px = *height; changed = true; }
        }
        for (follower, height) in self.followers.iter_mut().zip(followers.iter()) {
            if follower.height_px != *height { follower.height_px = *height; changed = true; }
        }
        if changed { self.invalidate(); }
    }

    pub fn set_hero_opacity(&mut self, opacity: u8) {
        if self.hero_opacity != opacity {
            self.hero_opacity = opacity;
            self.invalidate();
        }
    }

    pub fn set_hero(&mut self, tile_x: i32, tile_y: i32) {
        // Even a same-tile teleport lands on the tile origin and
        // drops any step in progress.
        if self.hero != (tile_x, tile_y) || self.hero_target.is_some()
            || self.hero_pixel != (-1, -1)
        {
            self.hero = (tile_x, tile_y);
            self.hero_target = None;
            self.hero_pixel = (-1, -1);
            self.invalidate();
        }
    }

    pub fn hero_tile(&self) -> (i32, i32) { self.hero }
    pub fn tile_size(&self) -> i32 { self.project.tile_size.max(1) }
    pub fn map_size(&self) -> (i32, i32) { (self.map.width, self.map.height) }
    /// Tileset id in effect: the 241 override, else the map's own.
    pub fn tileset_id(&self) -> i32 {
        self.chipset_override.map(|index| index as i32).unwrap_or(self.map.tileset_id)
    }
    pub fn screen_size(&self) -> (i32, i32) {
        (self.project.screen_width, self.project.screen_height)
    }
    /// Hero pixel position, resolving the tile fallback.
    pub fn hero_pixel_pos(&self) -> (i32, i32) {
        let tile = self.tile_size();
        (
            if self.hero_pixel.0 >= 0 { self.hero_pixel.0 } else { self.hero.0 * tile },
            if self.hero_pixel.1 >= 0 { self.hero_pixel.1 } else { self.hero.1 * tile },
        )
    }
    pub fn hero_opacity(&self) -> u8 { self.hero_opacity }
    pub fn hero_row_col(&self) -> (u32, u32) { (self.hero_row, self.hero_col) }
    pub fn set_hero_row(&mut self, row: u32) {
        // Rows 4..=7 in a save name the diagonal block's rows.
        let facing = crate::move_route::Direction::from_sheet(row % 4, row >= 4);
        self.hero_direction = facing.numpad();
        if self.hero_row != facing.row() {
            self.hero_row = facing.row();
            self.invalidate();
        }
    }
    pub fn set_hero_col(&mut self, col: u32) {
        if self.hero_col != col {
            self.hero_col = col;
            self.invalidate();
        }
    }
    /// Moves the hero to a pixel position (effect shift): the tile
    /// follows the pixel, and any tile step in progress is dropped.
    pub fn set_hero_pixel_pos(&mut self, pixel_x: i32, pixel_y: i32) {
        let tile = self.tile_size();
        self.hero_pixel = (pixel_x, pixel_y);
        self.hero = (pixel_x.div_euclid(tile), pixel_y.div_euclid(tile));
        self.hero_target = None;
        self.invalidate();
    }
    /// Raw chip word on one layer, or -1 outside the map/layer.
    pub fn chip_at(&self, layer: usize, tile_x: i32, tile_y: i32) -> i32 {
        if tile_x < 0 || tile_y < 0 || tile_x >= self.map.width || tile_y >= self.map.height {
            return -1;
        }
        if let Some(raw) = self.overwritten_cells.get(&(layer, tile_x, tile_y)) {
            return *raw;
        }
        self.map
            .layers
            .get(layer)
            .map(|plane| plane[(tile_y * self.map.width + tile_x) as usize])
            .unwrap_or(-1)
    }

    /// Applies one Chip Management command (240 settings, 241 tileset
    /// switch, 242 cell overwrite) with operands already resolved.
    pub fn apply_chip_change(&mut self, command_type: i32, params: &[i32]) -> Result<(), String> {
        match command_type {
            240 => {
                let chip = params.first().copied().unwrap_or(-1);
                if chip < 0 {
                    self.chip_settings.clear();
                } else {
                    self.chip_settings
                        .insert(chip, params.get(1).copied().unwrap_or(0));
                }
            }
            241 => {
                let index = params.first().copied().unwrap_or(0);
                self.chipset_override = if index >= 0 {
                    Some(index as usize)
                } else {
                    None
                };
                self.reload_tileset()?;
            }
            242 => {
                if params.len() < 6 {
                    return Ok(());
                }
                let (layer, x, y) = (params[0], params[1], params[2]);
                let width = params[3].clamp(0, 512);
                let height = params[4].clamp(0, 512);
                // Chip numbers 0..15 name autotile slots, stored as
                // (slot + 1) * 100000; 16+ are base chips as-is.
                let chip = if (0..=15).contains(&params[5]) {
                    (params[5] + 1) * 100_000
                } else {
                    params[5]
                };
                if layer >= 0 {
                    for dy in 0..height {
                        for dx in 0..width {
                            self.overwritten_cells
                                .insert((layer as usize, x + dx, y + dy), chip);
                        }
                    }
                }
            }
            _ => {}
        }
        self.invalidate();
        Ok(())
    }
    /// Chip settings, tileset override and overwritten cells, for saves.
    pub fn chip_state(
        &self,
    ) -> (
        std::collections::HashMap<i32, i32>,
        Option<i32>,
        std::collections::HashMap<(i32, i32, i32), i32>,
    ) {
        (
            self.chip_settings.clone(),
            self.chipset_override.map(|index| index as i32),
            self.overwritten_cells
                .iter()
                .map(|((layer, x, y), chip)| ((*layer as i32, *x, *y), *chip))
                .collect(),
        )
    }

    pub fn restore_chip_state(
        &mut self,
        settings: std::collections::HashMap<i32, i32>,
        chipset_override: Option<i32>,
        cells: std::collections::HashMap<(i32, i32, i32), i32>,
    ) -> Result<(), String> {
        self.chip_settings = settings;
        self.overwritten_cells = cells
            .into_iter()
            .filter(|((layer, _, _), _)| *layer >= 0)
            .map(|((layer, x, y), chip)| ((layer as usize, x, y), chip))
            .collect();
        let index = chipset_override.filter(|index| *index >= 0).map(|i| i as usize);
        if index != self.chipset_override {
            self.chipset_override = index;
            self.reload_tileset()?;
        }
        self.invalidate();
        Ok(())
    }

    /// The map's own tile layers, for diffing a saved chip grid.
    pub fn map_layers(&self) -> Vec<Vec<i32>> {
        self.map.layers.clone()
    }

    /// Tag number of a raw chip word; autotiles tag by slot.
    fn tag_of_chip(&self, raw: i32) -> i32 {
        if raw < 0 {
            return 0;
        }
        let tileset = &self.tilesets.tilesets[self.tileset_index];
        let index = if raw >= 100_000 {
            (raw / 100_000 - 1) as usize
        } else {
            crate::wolfformat::tileset::autotile_cell_count(tileset) + raw as usize
        };
        tileset.tag_numbers.get(index).copied().unwrap_or(0) as i32
    }
    /// Tag on one layer (0-based), 0 for an empty/outside cell.
    pub fn tile_tag_at(&self, layer: usize, tile_x: i32, tile_y: i32) -> i32 {
        let raw = self.chip_at(layer, tile_x, tile_y);
        if (layer > 0 && raw == 0) || (100_000..200_000).contains(&raw) {
            return 0;
        }
        self.tag_of_chip(raw)
    }
    /// Uppermost tile tag: a tag-0 chip is transparent, so the first
    /// non-zero tag from the top layer down decides.
    pub fn uppermost_tile_tag(&self, tile_x: i32, tile_y: i32) -> i32 {
        for layer in (0..self.map.layers.len()).rev() {
            let tag = self.tile_tag_at(layer, tile_x, tile_y);
            if tag != 0 {
                return tag;
            }
        }
        0
    }
    /// Uppermost chip number as the editor reports it: 0 clear,
    /// 1-15 autotile slot, 16+ base chip.
    pub fn uppermost_chip(&self, tile_x: i32, tile_y: i32) -> i32 {
        for layer in (0..self.map.layers.len()).rev() {
            let raw = self.chip_at(layer, tile_x, tile_y);
            if (layer > 0 && raw == 0) || (100_000..200_000).contains(&raw) {
                continue;
            }
            if raw < 0 {
                continue;
            }
            return chip_number(raw);
        }
        0
    }
    /// True when the cell can be entered from at least one side
    /// (124 position field 2); a counter tile never can.
    pub fn tile_passable(&self, tile_x: i32, tile_y: i32) -> bool {
        if tile_x < 0 || tile_y < 0 || tile_x >= self.map.width || tile_y >= self.map.height {
            return false;
        }
        match self.entry_at(tile_x, tile_y) {
            None => true,
            Some((entry, raw)) => {
                if entry.counter_enabled {
                    return false;
                }
                // 240 settings replace the direction bits wholesale.
                let chip = if raw >= 100_000 { raw / 100_000 - 1 } else { raw };
                if let Some(bits) = self.chip_settings.get(&chip) {
                    return bits & 0x0F != 0x0F;
                }
                if entry.quarter_tile {
                    // Entry needs both quarters of one side passable.
                    return (entry.top_left_passable && entry.bottom_left_passable)
                        || (entry.top_right_passable && entry.bottom_right_passable)
                        || (entry.top_left_passable && entry.top_right_passable)
                        || (entry.bottom_left_passable && entry.bottom_right_passable);
                }
                !(entry.upwards_not_passable
                    && entry.downwards_not_passable
                    && entry.leftwards_not_passable
                    && entry.rightwards_not_passable)
            }
        }
    }
    /// Screen position of a map pixel under the follow camera, at the
    /// project screen size. Map zoom is not folded in; the zoom-reflected
    /// character fields use the same value as an approximation.
    pub fn screen_pos(&self, pixel_x: i32, pixel_y: i32) -> (i32, i32) {
        let (width, height) = self.screen_size();
        let (hero_px, hero_py) = self.hero_pixel_pos();
        let mut camera = crate::scene::Camera::follow_px(
            &self.map,
            hero_px,
            hero_py,
            self.tile_size(),
            width,
            height,
        );
        let (locked_x, locked_y) = self.camera_lock.peek(camera.x, camera.y);
        camera.x = self.scene_camera.0.unwrap_or(locked_x)
            + self.camera_extra.0 + self.shake_extra.0;
        camera.y = self.scene_camera.1.unwrap_or(locked_y)
            + self.camera_extra.1 + self.shake_extra.1;
        (pixel_x - camera.x, pixel_y - camera.y)
    }
    /// Sets the hero sheet by Data-relative name (270 party graphic).
    pub fn set_hero_graphic(&mut self, name: &str) -> Result<(), String> {
        let data = crate::deployment_files::data_dir(&self.root);
        let rel = strip_data_prefix(name).to_string();
        let sheet = self
            .cache
            .get(&data, &rel)
            .cloned()
            .ok_or_else(|| format!("hero sheet {rel} could not be decoded"))?;
        self.hero_sheet = Some(sheet);
        self.invalidate();
        Ok(())
    }
    pub fn clear_hero_graphic(&mut self) {
        if self.hero_sheet.take().is_some() {
            self.invalidate();
        }
    }

    /// Raw layer words and deciding passability raw at a cell, for tools.
    pub fn cell_debug(&self, tile_x: i32, tile_y: i32) -> (Vec<i32>, Option<u16>) {
        let chips = (0..self.map.layers.len())
            .map(|layer| self.chip_at(layer, tile_x, tile_y))
            .collect();
        (chips, self.entry_at(tile_x, tile_y).map(|(e, _)| e.raw))
    }
    pub fn hero_facing_row(&self) -> u32 { self.hero_row }
    pub fn hero_sprite_state(&self) -> (u32, u32, u8, bool, bool, usize) {
        (self.hero_row, self.hero_col, self.hero_opacity, self.hero_visible,
            self.hero_sheet.is_some(), self.followers.len())
    }
    pub fn hero_direction(&self) -> i32 { self.hero_direction }
    pub fn set_hero_direction(&mut self, direction: i32) {
        if let Some(facing) = crate::move_route::Direction::from_numpad(direction) {
            self.hero_direction = direction;
            self.hero_row = facing.row();
            self.invalidate();
        }
    }
    pub fn hero_is_moving(&self) -> bool { self.hero_target.is_some() }

    /// Passability entry deciding a cell, top layer first (Kotlin
    /// `WolfGameEngine.entryAt`): empty upper cells and down-arrow chips
    /// defer to the layer below.
    fn entry_at(&self, tile_x: i32, tile_y: i32)
        -> Option<(&crate::wolfformat::tileset::Passability, i32)>
    {
        if tile_x < 0 || tile_y < 0 || tile_x >= self.map.width || tile_y >= self.map.height {
            return None;
        }
        let tileset = &self.tilesets.tilesets[self.tileset_index];
        let autotile_cells = crate::wolfformat::tileset::autotile_cell_count(tileset);
        for layer_index in (0..self.map.layers.len()).rev() {
            let raw = self.chip_at(layer_index, tile_x, tile_y);
            // Empty cells: chip 0 on upper layers, or the reserved
            // blank autotile ID 1 (raw 100000..199999).
            if (layer_index > 0 && raw == 0) || (100_000..200_000).contains(&raw) {
                continue;
            }
            if raw < 0 {
                continue;
            }
            let entry = if raw >= 100_000 {
                tileset.tile_passability.get((raw / 100_000 - 1) as usize)
            } else {
                tileset.tile_passability.get(autotile_cells + raw as usize)
            };
            let Some(entry) = entry else { continue };
            if entry.down_arrow && layer_index > 0 {
                continue;
            }
            return Some((entry, raw));
        }
        None
    }

    /// Whether the hero may enter a cell travelling in `(dx, dy)`.
    pub fn walkable(&self, tile_x: i32, tile_y: i32, dx: i32, dy: i32) -> bool {
        if tile_x < 0 || tile_y < 0 || tile_x >= self.map.width || tile_y >= self.map.height {
            return false;
        }
        let Some((entry, raw)) = self.entry_at(tile_x, tile_y) else { return true };
        if entry.counter_enabled {
            return false;
        }
        // 240 settings replace the direction bits wholesale. Chip
        // numbers 0..15 name autotile slots; 16+ name base chips.
        let chip = if raw >= 100_000 { raw / 100_000 - 1 } else { raw };
        if let Some(bits) = self.chip_settings.get(&chip) {
            return !match (dx, dy) {
                (0, 1) => bits & 0x01 != 0,
                (-1, 0) => bits & 0x02 != 0,
                (1, 0) => bits & 0x04 != 0,
                _ => bits & 0x08 != 0,
            };
        }
        if entry.quarter_tile {
            return match (dx, dy) {
                (1, _) => entry.top_left_passable && entry.bottom_left_passable,
                (-1, _) => entry.top_right_passable && entry.bottom_right_passable,
                (_, 1) => entry.top_left_passable && entry.top_right_passable,
                _ => entry.bottom_left_passable && entry.bottom_right_passable,
            };
        }
        !match (dx, dy) {
            (0, -1) => entry.upwards_not_passable,
            (0, 1) => entry.downwards_not_passable,
            (-1, 0) => entry.leftwards_not_passable,
            _ => entry.rightwards_not_passable,
        }
    }

    /// Starts a one-tile hero step. Returns the destination tile when the
    /// step started, or the refused destination when blocked (solid event,
    /// impassable chip, map edge) so callers can fire touch triggers.
    pub fn try_move_hero(&mut self, dx: i32, dy: i32) -> Result<(i32, i32), (i32, i32)> {
        if let Some(step) = crate::move_route::Direction::from_delta(dx, dy) {
            let current = crate::move_route::Direction::from_numpad(self.hero_direction)
                .unwrap_or(crate::move_route::Direction::Down);
            let facing = step.resolve_step_facing(current, self.project.chara_directions == 8);
            self.hero_direction = facing.numpad();
            self.hero_row = facing.row();
        }
        if self.hero_target.is_some() {
            return Ok(self.hero);
        }
        let dest = (self.hero.0 + dx, self.hero.1 + dy);
        let solid_event = self.events.iter().any(|e| {
            e.opacity > 0 && (e.tile_x, e.tile_y) == dest
        });
        // A diagonal step needs both cardinal detours open, as route
        // movement does; it does not cut corners.
        let terrain_ok = if dx != 0 && dy != 0 {
            self.walkable(dest.0, dest.1, dx, 0)
                && self.walkable(dest.0, dest.1, 0, dy)
                && self.walkable(dest.0, self.hero.1, dx, 0)
                && self.walkable(self.hero.0, dest.1, 0, dy)
        } else {
            self.walkable(dest.0, dest.1, dx, dy)
        };
        let mut dest = dest;
        if solid_event || !terrain_ok {
            // A blocked diagonal slides along the wall: try the
            // horizontal component, then the vertical one.
            let mut slid = None;
            if dx != 0 && dy != 0 {
                for (sx, sy) in [(dx, 0), (0, dy)] {
                    let candidate = (self.hero.0 + sx, self.hero.1 + sy);
                    let occupied = self.events.iter().any(|e| {
                        e.opacity > 0 && (e.tile_x, e.tile_y) == candidate
                    });
                    if !occupied && self.walkable(candidate.0, candidate.1, sx, sy) {
                        slid = Some((candidate, sx, sy));
                        break;
                    }
                }
            }
            match slid {
                Some((candidate, sx, sy)) => {
                    dest = candidate;
                    if let Some(step) = crate::move_route::Direction::from_delta(sx, sy) {
                        self.hero_direction = step.numpad();
                        self.hero_row = step.row();
                    }
                }
                None => {
                    self.invalidate();
                    return Err(dest);
                }
            }
        }
        let tile = self.project.tile_size.max(1);
        if self.hero_pixel.0 < 0 {
            self.hero_pixel = (self.hero.0 * tile, self.hero.1 * tile);
        }
        self.hero = dest;
        self.hero_target = Some((dest.0 * tile, dest.1 * tile));
        self.invalidate();
        Ok(dest)
    }

    fn tick_hero(&mut self) {
        let Some(target) = self.hero_target else { return };
        let tile = self.project.tile_size.max(1) as f32;
        let speed = self.project.hero_speed_table().px(self.hero_speed_setting);
        let (mut px, mut py) = (self.hero_pixel.0 as f32, self.hero_pixel.1 as f32);
        if self.hero_pixel.0 < 0 {
            px = self.hero.0 as f32 * tile;
            py = self.hero.1 as f32 * tile;
        }
        // Diagonal steps cover the same distance per frame as cardinal
        // ones, matching route movement.
        let diagonal = (target.0 as f32 - px).abs() > 0.01
            && (target.1 as f32 - py).abs() > 0.01;
        let speed = if diagonal { speed * 0.7071 } else { speed };
        let step = |from: f32, to: i32| {
            let to = to as f32;
            if (to - from).abs() <= speed { to } else { from + speed * (to - from).signum() }
        };
        px = step(px, target.0);
        py = step(py, target.1);
        self.hero_pixel = (px.round() as i32, py.round() as i32);
        self.hero_walk_frames = self
            .hero_walk_frames
            .wrapping_add(self.hero_animation_frequency.max(0) as u32);
        // Walk cycle: pattern columns cycle while moving, stand at rest.
        // A diagonal facing draws from the sheet's diagonal block.
        let block = if self.project.chara_directions == 8
            && crate::move_route::Direction::from_numpad(self.hero_direction)
                .is_some_and(|facing| facing.is_diagonal())
        {
            if self.project.chara_patterns == 5 { 5 } else { 3 }
        } else {
            0
        };
        if self.project.chara_patterns == 5 {
            let cycle = [2u32, 1, 0, 1, 2, 3, 4, 3];
            self.hero_col = block + cycle[((self.hero_walk_frames / 6) % 8) as usize];
        } else {
            let cycle = [1u32, 0, 1, 2];
            self.hero_col = block + cycle[((self.hero_walk_frames / 6) % 4) as usize];
        }
        if (px.round() as i32, py.round() as i32) == target {
            self.hero_target = None;
            self.hero_col = block + if self.project.chara_patterns == 5 { 2 } else { 1 };
        }
        self.invalidate();
    }

    /// Sub-tile hero position and sprite cell; negative pixels use the tile.
    pub fn set_hero_pixel(&mut self, pixel_x: i32, pixel_y: i32, row: u32, col: u32) {
        if self.hero_pixel != (pixel_x, pixel_y) || self.hero_row != row || self.hero_col != col {
            self.hero_pixel = (pixel_x, pixel_y);
            self.hero_row = row;
            self.hero_col = col;
            self.invalidate();
        }
    }

    /// Advances the autotile animation clock.
    pub fn tick(&mut self) {
        if !self.stop_non_picture {
            self.tick_hero();
            self.frame_index = self.frame_index.wrapping_add(1);
        }
        // Autotile animation advances every autotile_period ticks;
        // without this the cached frame freezes it at whatever phase
        // it was composed in.
        if self.frame_index % self.autotile_period() == 0 {
            self.invalidate();
        }
        // Advance per-picture tweens, including 発動ディレイ. A picture that is
        // mid-tween must invalidate the cached frame so the fade is visible.
        let mut changed = false;
        for draw in self.pictures.iter_mut() {
            if self.stop_non_picture && draw.slot < 0 {
                continue;
            }
            let Some(tween) = draw.tween.as_mut() else {
                continue;
            };
            if !tween.is_active() {
                continue;
            }
            let (opacity, zoom) = tween.advance(draw.opacity, draw.zoom_x);
            draw.opacity = opacity.clamp(0, 255);
            draw.zoom_x = zoom;
            draw.zoom_y = zoom;
            if !tween.is_active() {
                draw.tween = None;
            }
            changed = true;
        }
        if changed {
            self.invalidate();
        }
    }

    pub fn deployment_root(&self) -> &Path { &self.root }

    /// Folder the basic data came from (`BasicData` unless `-basic`
    /// switched it); system string 73 reports this name.
    pub fn basic_folder(&self) -> &str { &self.basic_folder }

    pub fn map_events(&self) -> &[crate::wolfformat::map::MapEvent] {
        &self.map.events
    }

    pub fn map_name(&self) -> &str {
        &self.map_name
    }

    pub fn last_error(&self) -> &str {
        &self.last_error
    }

    pub fn take_missing_pictures(&mut self) -> Vec<String> {
        std::mem::take(&mut self.missing_pictures)
    }

    pub fn set_wolfx_state(
        &mut self,
        keys: crate::wolfformat::wolfx::WolfxKeys,
        strings: HashMap<i32, String>,
        variables: HashMap<i32, i32>,
    ) {
        self.cache.set_wolfx_state(keys, strings, variables);
    }

    pub fn cached_bytes(&self) -> usize {
        self.cache.cached_bytes()
    }

    /// Composes the full frame: scene plus message/choice overlay.
    pub fn compose(&mut self, width: i32, height: i32) -> (Image, u64) {
        let (mut image, version) = self.compose_scene(width, height);
        self.draw_message_overlay(&mut image);
        (image, version)
    }

    /// Composes the scene without the message/choice overlay, reusing the
    /// previous one when nothing changed. Screen tone and transitions
    /// apply to this layer; the overlay draws after them so dialogue
    /// stays readable under a dark tone. Returns the frame and version.
    pub fn compose_scene(&mut self, width: i32, height: i32) -> (Image, u64) {
        if self.stop_non_picture {
            let reuse = self
                .frame
                .as_ref()
                .map(|f| f.width as i32 == width && f.height as i32 == height)
                .unwrap_or(false);
            if reuse {
                return (
                    self.frame.as_ref().expect("checked above").clone(),
                    self.frame_version,
                );
            }
            let base_matches = self
                .frozen_base
                .as_ref()
                .map(|f| f.width as i32 == width && f.height as i32 == height)
                .unwrap_or(false);
            if !base_matches {
                let (base, _) = self.compose_scene_inner(width, height, Some(false));
                self.frozen_base = Some(base);
            }
            let mut image = self.frozen_base.as_ref().expect("frozen base").clone();
            self.draw_pictures(&mut image, Some(true));
            self.frame = Some(image);
            self.frame_version = self.frame_version.wrapping_add(1);
            return (
                self.frame.as_ref().expect("just set").clone(),
                self.frame_version,
            );
        }
        self.compose_scene_inner(width, height, None)
    }

    fn draw_pictures(&self, image: &mut Image, nonnegative: Option<bool>) {
        // Ascending (z_order, slot) within the band, whatever order the
        // specs arrived in (a re-shown low slot must not jump over
        // higher ones, and type 28 reorders inside the band only).
        let mut ordered: Vec<(&PictureDraw, &Option<Image>)> = self
            .pictures
            .iter()
            .zip(self.picture_sheets.iter())
            .collect();
        ordered.sort_by_key(|(draw, _)| (draw.z_order, draw.slot));
        for (draw, sheet) in ordered {
            if let Some(nonnegative) = nonnegative {
                if (draw.slot >= 0) != nonnegative {
                    continue;
                }
            }
            if let Some(sheet) = sheet {
                let mut effected = draw.clone();
                if let Some(pulse) = self.colour_pulses.get(&draw.slot) {
                    effected.effect_colour_offset = pulse.offsets();
                }
                if let Some((frames, total, dx, dy)) = self.picture_shakes.get(&draw.slot) {
                    let sign = if (total - frames) % 2 == 0 { 1 } else { -1 };
                    effected.x += dx * sign;
                    effected.y += dy * sign;
                }
                if let Some((dx, dy, duration, phase)) =
                    self.picture_auto_zooms.get(&draw.slot)
                {
                    let duration = (*duration).max(1);
                    let triangle = if *phase < duration {
                        *phase
                    } else {
                        duration * 2 - *phase
                    };
                    effected.zoom_x += dx * triangle / duration;
                    effected.zoom_y += dy * triangle / duration;
                }
                picture::draw_picture(image, sheet, &effected);
            }
        }
    }

    fn compose_scene_inner(
        &mut self,
        width: i32,
        height: i32,
        nonnegative_pictures: Option<bool>,
    ) -> (Image, u64) {
        let reuse = nonnegative_pictures.is_none() && self
            .frame
            .as_ref()
            .map(|f| f.width as i32 == width && f.height as i32 == height)
            .unwrap_or(false);
        if reuse {
            return (
                self.frame.as_ref().expect("checked above").clone(),
                self.frame_version,
            );
        }
        let tile = self.project.tile_size.max(1) as u32;
        let hero_px = if self.hero_pixel.0 >= 0 {
            self.hero_pixel.0
        } else {
            self.hero.0 * tile as i32
        };
        let hero_py = if self.hero_pixel.1 >= 0 {
            self.hero_pixel.1
        } else {
            self.hero.1 * tile as i32
        };
        let mut camera =
            Camera::follow_px(&self.map, hero_px, hero_py, tile as i32, width, height);
        let (locked_x,locked_y)=self.camera_lock.apply(camera.x,camera.y);
        camera.x=self.scene_camera.0.unwrap_or(locked_x);
        camera.y=self.scene_camera.1.unwrap_or(locked_y);
        // Scroll/lock anchors stay inside the map, and a map smaller
        // than the viewport stays centred whatever they asked for.
        camera.x = scene::clamp_axis(camera.x, self.map.width * tile as i32, width);
        camera.y = scene::clamp_axis(camera.y, self.map.height * tile as i32, height);
        // Engine shake/scroll shifts the viewport without moving the hero.
        camera.x += self.camera_extra.0 + self.shake_extra.0;
        camera.y += self.camera_extra.1 + self.shake_extra.1;
        // Zooming out reveals map past the plain viewport: render the
        // expanded source rectangle, then sample it down to the frame.
        let [cx, cy, zoom] = self.map_transform;
        let expanded = crate::map_transform::expanded_source_rect(
            (cx, cy),
            zoom,
            (width, height),
            (
                -camera.x,
                -camera.y,
                self.map.width * tile as i32 - camera.x,
                self.map.height * tile as i32 - camera.y,
            ),
        );
        let (origin_x, origin_y) = expanded.map_or((0, 0), |(x, y, _, _)| (x, y));
        if let Some((_, _, expanded_w, expanded_h)) = expanded {
            camera.x += origin_x;
            camera.y += origin_y;
            camera.width = expanded_w;
            camera.height = expanded_h;
        }
        let tiles = SceneTileset {
            tileset: &self.tilesets.tilesets[self.tileset_index],
            base: self.base.clone(),
            autotiles: self.autotiles.clone(),
        };
        let options = ComposeOptions {
            map: &self.map,
            tiles: &tiles,
            tile_size: tile,
            camera,
            // Autotile sheets advance one frame per period (see
            // autotile_period: 20 ticks pre-3.5, 16 on 3.5 maps).
            frame_index: self.frame_index / self.autotile_period(),
        };
        // Negative slots are background pictures under the map chips;
        // drawing them with the foreground pass covered the map and
        // every character standing on it.
        let mut image = scene::backdrop(
            options.camera.width.max(1) as u32,
            options.camera.height.max(1) as u32,
        );
        if nonnegative_pictures != Some(true) {
            self.draw_pictures(&mut image, Some(false));
        }
        let overhead = scene::compose_ground_onto(&options, &mut image);
        // Entities draw between the ground and the overhead pass, so a tree canopy
        // covers a sprite standing behind it. Y-sorted: a sprite lower on the map
        // draws in front, which is what makes the original's depth read correctly.
        struct Entity<'a> {
            y_sort: i32,
            order: i32,
            sheet: &'a Image,
            pixel_x: i32,
            pixel_y: i32,
            row: u32,
            col: u32,
            opacity: i32,
            colour_offset: [i32; 3],
            blend: i32,
            above: bool,
            height_px: i32,
            shadow: Option<&'a Image>,
        }
        let mut entities: Vec<Entity> = Vec::new();
        if let Some(sheet) = self.hero_sheet.as_ref().filter(|_| self.hero_visible) {
            entities.push(Entity {
                y_sort: hero_py + tile as i32,
                order: entity_order(EntityKind::Hero),
                sheet,
                pixel_x: hero_px + self.hero_shake_offset.0,
                pixel_y: hero_py + self.hero_shake_offset.1,
                row: self.hero_row,
                col: self.hero_col,
                opacity: i32::from(self.hero_opacity),
                colour_offset: self.hero_colour_offset,
                blend: 0,
                above: self.hero_above_hero,
                height_px: self.hero_height_px,
                shadow: self.hero_shadow_sheet.as_ref(),
            });
        }
        if self.hero_visible {
            for (index, (follower, sheet)) in self
                .followers
                .iter()
                .zip(self.follower_sheets.iter())
                .enumerate()
            {
                if let Some(sheet) = sheet {
                    entities.push(Entity {
                        y_sort: follower.pixel_y + tile as i32,
                        order: entity_order(EntityKind::Follower(index)),
                        sheet,
                        pixel_x: follower.pixel_x,
                        pixel_y: follower.pixel_y,
                        row: follower.row,
                        col: follower.col,
                        opacity: follower.opacity,
                        colour_offset: self.follower_colour_offsets
                            .get(index).copied().unwrap_or([0; 3]),
                        blend: 0,
                        above: follower.above_hero,
                        height_px: follower.height_px,
                        shadow: self.follower_shadow_sheets.get(index).and_then(|s| s.as_ref()),
                    });
                }
            }
        }
        for (index, (event, sheet)) in self.events.iter().zip(self.event_sheets.iter()).enumerate() {
            if let Some(sheet) = sheet {
                let px = if event.pixel_x >= 0 {
                    event.pixel_x
                } else {
                    event.tile_x * tile as i32
                };
                let py = if event.pixel_y >= 0 {
                    event.pixel_y
                } else {
                    event.tile_y * tile as i32
                };
                entities.push(Entity {
                    y_sort: py + tile as i32,
                    order: entity_order(EntityKind::Event),
                    sheet,
                    pixel_x: px,
                    pixel_y: py,
                    row: event.row,
                    col: event.col,
                    opacity: event.opacity,
                    colour_offset: self.event_colour_offsets
                        .get(index).copied().unwrap_or([0; 3]),
                    blend: event.blend,
                    above: event.above_hero,
                    height_px: event.height_px,
                    shadow: self.event_shadow_sheets.get(index).and_then(|s| s.as_ref()),
                });
            }
        }
        entities.sort_by_key(|e| (e.y_sort, e.order));
        let cols = scene::chara_columns(self.project.chara_directions, self.project.chara_patterns);
        // Shadows stay on the ground under every character, even one
        // raised by a jump or the height effect.
        for entity in &entities {
            if let Some(shadow) = entity.shadow {
                scene::draw_shadow_chip(
                    &mut image,
                    shadow,
                    entity.sheet,
                    entity.pixel_x - camera.x,
                    entity.pixel_y - camera.y + tile as i32,
                    tile,
                    entity.row,
                    entity.col,
                    entity.opacity,
                    cols,
                );
            }
        }
        let draw_entity = |image: &mut Image, entity: &Entity| {
            scene::draw_chara_chip_tinted(
                image,
                entity.sheet,
                entity.pixel_x - camera.x,
                entity.pixel_y - camera.y + tile as i32 - entity.height_px,
                tile,
                entity.row,
                entity.col,
                entity.opacity,
                cols,
                entity.colour_offset,
                entity.blend,
            );
        };
        for entity in entities.iter().filter(|e| !e.above) {
            draw_entity(&mut image, entity);
        }
        scene::compose_overhead(&mut image, &tiles, &overhead, tile, self.frame_index / self.autotile_period());
        // Above-hero characters draw over the overhead chips too; a
        // canopy must not cover a sprite the game put in front.
        for entity in entities.iter().filter(|e| e.above) {
            draw_entity(&mut image, entity);
        }
        if zoom != 100 {
            let original = image;
            image = Image::new(width.max(1) as u32, height.max(1) as u32);
            for y in 0..image.height { for x in 0..image.width {
                let sx=i64::from(cx)+(i64::from(x)-i64::from(cx))*100/i64::from(zoom.max(1))
                    - i64::from(origin_x);
                let sy=i64::from(cy)+(i64::from(y)-i64::from(cy))*100/i64::from(zoom.max(1))
                    - i64::from(origin_y);
                let pixel=if sx>=0 && sy>=0 && sx<i64::from(original.width) && sy<i64::from(original.height) {
                    original.pixel(sx as u32,sy as u32)
                } else { [0,0,0,255] };
                let index=((y*image.width+x)*4) as usize;
                image.rgba[index..index+4].copy_from_slice(&pixel);
            }}
        }
        if nonnegative_pictures != Some(false) {
            self.draw_pictures(&mut image, Some(true));
        }
        self.frame = Some(image);
        self.frame_version = self.frame_version.wrapping_add(1);
        (
            self.frame.as_ref().expect("just set").clone(),
            self.frame_version,
        )
    }

    /// Draws the message/choice box over a composed scene frame.
    pub fn draw_message_overlay(&mut self, image: &mut Image) {
        // The message box draws last, in-frame, as the original does.
        let frame_w = image.width as i32;
        let frame_h = image.height as i32;
        if self.message.is_empty() && self.choices.is_empty() && self.name_entry.is_none() && self.save_selection.is_empty() {
            return;
        }
        let layout = self.window_layout;
        let inline_texts: Vec<String> = std::iter::once(self.message.clone())
            .chain(self.choices.iter().cloned())
            .collect();
        let inline_refs: Vec<&str> = inline_texts.iter().map(String::as_str).collect();
        let inline = self.inline_images(&inline_refs);
        let resolver = |path: &str| inline.get(path).cloned();
        // Sys8 is the basic font size scripts set before showing a
        // window; honour it instead of the frame-derived default, and
        // restore the default when a later window leaves it unset
        // instead of keeping the previous game's size forever.
        let target_size = if (6..=96).contains(&layout.font_size) {
            layout.font_size as f32
        } else {
            (frame_h as f32 * 28.0 / 960.0).clamp(12.0, 28.0)
        };
        if let Some(font) = self.font.as_ref() {
            if (font.size() - target_size).abs() > 0.5 {
                if let Some(resized) = font.resized(target_size) {
                    self.font = Some(resized);
                }
            }
        }
        // Geometry scales with the frame: the 1280x960 layout constants
        // would cover half of a 320x240 screen.
        let scale = (frame_h as f32 / 960.0).clamp(0.25, 1.0);
        let margin = (24.0 * scale).round().max(6.0) as i32;
        let pad = (16.0 * scale).round().max(6.0) as i32;
        // The game's own message-window picture replaces the generic
        // box; drawing both buries the native frame. A face graphic
        // drawn by the game's common event sits over one side of the
        // window; inset the text past its drawn bounds instead of
        // drawing over the portrait.
        let mut native_window: Option<(i32, i32, i32, i32)> = None;
        let mut face_right_edge: Option<i32> = None;
        let mut face_left_edge: Option<i32> = None;
        let mut window_pictures: Vec<(i32, i32, i32, i32)> = Vec::new();
        for (draw, sheet) in self.pictures.iter().zip(self.picture_sheets.iter()) {
            let Some(sheet) = sheet else { continue };
            if draw.slot < 10_000 || draw.opacity <= 0 {
                continue;
            }
            let (dw, dh) = match draw.target_size {
                Some((w, h)) => (w, h),
                None => (
                    sheet.width as i32 * draw.zoom_x.max(0) / 100,
                    sheet.height as i32 * draw.zoom_y.max(0) / 100,
                ),
            };
            if dw <= 0 || dh <= 0 {
                continue;
            }
            let (left, top) = draw.anchor.top_left(draw.x, draw.y, dw, dh);
            window_pictures.push((left, top, dw, dh));
            if draw.target_size.is_some() && dw > frame_w / 2 && draw.y > frame_h / 2 {
                native_window = Some((left, top, dw, dh));
                continue;
            }
            // Portraits are tall but narrower than half the frame; the
            // old height>frame/3 test missed the common ~200px face at
            // 720p and the text ran over it.
            if dh <= frame_h / 6 || dw >= frame_w / 2 || top + dh < frame_h / 2 {
                continue;
            }
            if left < frame_w / 3 {
                face_right_edge = Some(face_right_edge.map_or(left + dw, |e: i32| e.max(left + dw)));
            } else if left > frame_w / 2 {
                face_left_edge = Some(face_left_edge.map_or(left, |e: i32| e.min(left)));
            }
        }
        let (box_x, box_w) = match native_window {
            Some((left, _, w, _)) => (left, w),
            None => (margin, frame_w - margin * 2),
        };
        // Sys1/2 and Sys3/4 are where scripts place the message and
        // choice windows; ignoring them put every window in the same
        // generic bottom box, over whatever the game drew there.
        let message_pos = if layout.message_x > 0 || layout.message_y > 0 {
            Some((layout.message_x, layout.message_y))
        } else {
            None
        };
        let choice_pos = if layout.choice_x != 0 || layout.choice_y != 0 {
            Some((layout.choice_x, layout.choice_y))
        } else {
            None
        };
        let text_origin_x = message_pos.map_or(box_x + pad, |(x, _)| x);
        let face_inset = face_right_edge
            .map_or(0, |edge| (edge + pad / 2 - text_origin_x).clamp(0, frame_w / 3));
        let right_inset = face_left_edge.map_or(0, |edge| {
            let right = native_window.map_or(frame_w - margin, |(left, _, w, _)| left + w);
            (right - pad / 2 - edge).clamp(0, frame_w / 3)
        });
        let text_width = match message_pos {
            Some((x, _)) => {
                let right = native_window.map_or(frame_w - margin, |(left, _, w, _)| left + w);
                (right - x - pad - face_inset - right_inset).max(40)
            }
            None => (box_w - pad * 2 - face_inset - right_inset).max(40),
        };
        let choice_width = match choice_pos {
            // Sys3 is the window centre, so the text may use both
            // halves; wrapping at centre-to-edge broke long options
            // placed near the right side into two lines.
            Some((x, _)) if x > 0 => ((frame_w - x - margin) * 2).max(40),
            Some(_) => (frame_w - margin * 2).max(40),
            None => (text_width - pad * 2).max(40),
        };
        let palette = self.text_palette.clone();
        // Rich layout: inline \f/\c/<R> markup counts at its real size,
        // so wrapped line counts match what is drawn.
        let (message_h, choice_heights, choice_widest, line_h) = match self.font.as_mut() {
            Some(font) => {
                let message_h = if self.message.is_empty() {
                    0.0
                } else {
                    text::rich_layout(
                        font,
                        &self.message,
                        Some(text_width as f32),
                        [255, 255, 255, 255],
                        &palette,
                        &resolver,
                    )
                    .height
                };
                let mut heights = Vec::new();
                let mut widest = 0.0f32;
                for choice in &self.choices {
                    let laid = text::rich_layout(
                        font,
                        choice,
                        Some(choice_width as f32),
                        [255, 255, 255, 255],
                        &palette,
                        &resolver,
                    );
                    heights.push(laid.height.max(font.line_height()));
                    widest = widest.max(laid.width.min(choice_width as f32));
                }
                (message_h, heights, widest.ceil() as i32, font.line_height())
            }
            None => (0.0, Vec::new(), 0, 0.0),
        };
        let gap = if layout.choice_margin_y > 0 {
            layout.choice_margin_y
        } else {
            (6.0 * scale).round().max(2.0) as i32
        };
        let choices_h: i32 = choice_heights.iter().map(|h| *h as i32).sum::<i32>()
            + gap * (choice_heights.len().saturating_sub(1) as i32);
        let content_h = message_h as i32 + choices_h + pad * 2;
        let box_h = (frame_h / 4).max(content_h).min(frame_h - margin * 2);
        let box_y = match native_window {
            Some((_, top, _, _)) => top,
            None => frame_h - box_h - margin,
        };
        // The generic full-width box only stands in when the game
        // gave no window position of its own; with Sys positions set
        // it would cover the game's own frame and pictures.
        let scripted = message_pos.is_some() || choice_pos.is_some();
        if native_window.is_none() && !scripted {
            draw_message_box(image, margin, box_y, frame_w - margin * 2, box_h);
        }
        let message_text = self.message.clone();
        let choice_texts = self.choices.clone();
        let fully_shown = self.message_fully_shown();
        let auto_close = self.message_auto_close();
        let reveal_count = self.message_reveal as usize;
        let blink = self.blink_frames;
        let pause_image = self.pause_image.clone();
        let pause_divisions = self.pause_divisions;
        let cursor_divisions = self.cursor_divisions;
        let selected_choice = self.selected_choice;
        let Some(font) = self.font.as_mut() else { return };
        let (message_x, mut text_y) = match message_pos {
            Some((x, y)) => (x + face_inset, y),
            None => (
                box_x + pad + face_inset,
                box_y + (14.0 * scale).round().max(4.0) as i32,
            ),
        };
        let mut message_bottom;
        if !self.message.is_empty() {
            let reveal = if fully_shown { None } else { Some(reveal_count) };
            let laid = text::draw_rich_text(
                image,
                font,
                &message_text,
                message_x,
                text_y,
                Some(text_width as f32),
                [255, 255, 255, 255],
                &palette,
                reveal,
                &resolver,
            );
            message_bottom = text_y + laid.height as i32;
            text_y = message_bottom;
            // Continue indicator at the window's bottom-right once the
            // text is fully shown (not while a choice list is up, and
            // not for auto-close messages): the game's pause icon
            // cycling its frames, or a blinking caret without one.
            if choice_texts.is_empty() && fully_shown && !auto_close {
                let (ix, iy) = match native_window {
                    Some((left, top, w, h)) => (left + w - pad - 12, top + h - pad - 8),
                    None => (
                        message_x + text_width - 12,
                        message_bottom + 2,
                    ),
                };
                match &pause_image {
                    Some(sheet) => {
                        let frame = window_graphic_frame(sheet, pause_divisions, blink);
                        frame.blit(
                            image,
                            0,
                            0,
                            frame.width,
                            frame.height,
                            ix - frame.width as i32 + 12,
                            iy - frame.height as i32 + 8,
                            true,
                        );
                    }
                    None if (blink / 30) % 2 == 0 => {
                        draw_continue_indicator(image, ix, iy, scale);
                    }
                    None => {}
                }
            }
        }
        if !self.choices.is_empty() {
            let inset_x = if layout.choice_margin_x > 0 {
                layout.choice_margin_x
            } else {
                pad * 2
            };
            // Sys3 is the choice window's top-centre, not its left
            // edge; -1 is the engine default (centred, 4px left of
            // true centre, vertically centred).
            let choice_x = match choice_pos {
                Some((x, _)) if x > 0 => x - (choice_widest + inset_x) / 2,
                Some(_) => frame_w / 2 - 4 - (choice_widest + inset_x) / 2,
                None if self.message.is_empty() => box_x + pad + face_inset,
                None => message_x,
            }
            .clamp(margin / 2, (frame_w - choice_widest - inset_x - margin / 2).max(margin / 2));
            let row_y = match choice_pos {
                Some((_, y)) if y > 0 => y,
                Some(_) => ((frame_h - choices_h) / 2).max(margin),
                None if self.message.is_empty() => {
                    box_y + (14.0 * scale).round().max(4.0) as i32
                }
                None => text_y,
            }
            // A scripted Y near the bottom pushed the last rows off
            // the frame; shift the block up so every row is visible.
            .clamp(margin / 2, (frame_h - choices_h - margin / 2).max(margin / 2));
            // Sys14: the choice window frame. When the game drew no
            // window picture of its own there, the generic frame
            // stands in instead of floating text.
            let block = (
                choice_x - pad,
                row_y - pad / 2,
                choice_widest + inset_x + pad * 2,
                choices_h + pad,
            );
            let own_frame = window_pictures.iter().any(|&(x, y, w, h)| {
                x < block.0 + block.2 && x + w > block.0 && y < block.1 + block.3 && y + h > block.1
            });
            // A native message window elsewhere on screen (the empty
            // frame below the difficulty choices) is not the choice
            // frame; only an overlapping picture suppresses this.
            let window_image = if layout.choice_window != 0 && !own_frame {
                self.choice_window_image.clone()
            } else {
                None
            };
            let cursor_image = self
                .choice_cursor_image
                .as_ref()
                .map(|sheet| window_graphic_frame(sheet, cursor_divisions, blink));
            if layout.choice_window != 0 && !own_frame {
                match &window_image {
                    Some(sheet) => draw_window_image(
                        image,
                        sheet,
                        block,
                        picture::BLEND_NORMAL,
                    ),
                    None => draw_message_box(image, block.0, block.1, block.2, block.3),
                }
            }
            let selected = selected_choice.clamp(0, choice_texts.len() as i32 - 1);
            let mut y = row_y;
            for (index, choice) in choice_texts.iter().enumerate() {
                let is_selected = index as i32 == selected;
                let colour = if is_selected && cursor_image.is_none() {
                    [255, 240, 160, 255]
                } else {
                    [255, 255, 255, 255]
                };
                if is_selected {
                    if let Some(sheet) = &cursor_image {
                        let blend = if layout.choice_cursor_mode == 1 {
                            picture::BLEND_ADD
                        } else {
                            picture::BLEND_NORMAL
                        };
                        draw_window_image(
                            image,
                            sheet,
                            (
                                block.0 + inset_x / 2,
                                y - gap / 2,
                                block.2 - inset_x,
                                choice_heights.get(index).copied().unwrap_or(line_h) as i32 + gap,
                            ),
                            blend,
                        );
                    }
                }
                // A caret is only a fallback for games with no
                // cursor image.
                if is_selected && cursor_image.is_none() {
                    text::draw_text(
                        image,
                        font,
                        ">",
                        choice_x,
                        y,
                        &TextStyle { colour, ..Default::default() },
                    );
                }
                text::draw_rich_text(
                    image,
                    font,
                    choice,
                    choice_x + inset_x,
                    y,
                    Some(choice_width as f32),
                    colour,
                    &palette,
                    None,
                    &resolver,
                );
                y += choice_heights.get(index).copied().unwrap_or(line_h) as i32 + gap;
            // Host save/load selection: its own centred window
            // with the game's frame/cursor graphics.
            if !self.save_selection.is_empty() {
                let lines: Vec<String> = self
                    .save_selection
                    .iter()
                    .map(|line| line.trim_start_matches(['>', ' ']).to_string())
                    .collect();
                let widest = lines
                    .iter()
                    .map(|line| font.measure(line).ceil() as i32)
                    .max()
                    .unwrap_or(0);
                let inset_x = pad * 2;
                let window_w = (widest + inset_x * 2).min(frame_w - margin * 2);
                let window_h =
                    (font.line_height() * lines.len() as f32) as i32 + pad * 2;
                let window_x = (frame_w - window_w) / 2;
                let window_y = ((frame_h - window_h) / 2).max(margin);
                if let Some(sheet) = self.choice_window_image.clone() {
                    draw_window_image(
                        image,
                        &sheet,
                        (window_x, window_y, window_w, window_h),
                        picture::BLEND_NORMAL,
                    );
                } else {
                    draw_message_box(image, window_x, window_y, window_w, window_h);
                }
                let cursor_image = self
                .choice_cursor_image
                .as_ref()
                .map(|sheet| window_graphic_frame(sheet, cursor_divisions, blink));
                let mut row_y = window_y + pad;
                for (index, line) in lines.iter().enumerate() {
                    let selected = self
                        .save_selection
                        .get(index)
                        .is_some_and(|raw| raw.starts_with('>'));
                    if selected {
                        if let Some(sheet) = &cursor_image {
                            draw_window_image(
                                image,
                                sheet,
                                (
                                    window_x + inset_x / 2,
                                    row_y - gap / 2,
                                    window_w - inset_x,
                                    font.line_height() as i32 + gap,
                                ),
                                picture::BLEND_NORMAL,
                            );
                        }
                    }
                    let style = TextStyle {
                        colour: [255, 255, 255, 255],
                        ..Default::default()
                    };
                    if selected && cursor_image.is_none() {
                        text::draw_text(
                            image,
                            font,
                            ">",
                            window_x + inset_x / 2,
                            row_y,
                            &style,
                        );
                    }
                    text::draw_text(image, font, line, window_x + inset_x, row_y, &style);
                    row_y += font.line_height() as i32;
                }
            }
            // Name entry (122): the typed text in a window at
            // Sys40/41, or centred when the game set no position.
            if let Some((current, max_length)) = self.name_entry.clone() {
                let shown = format!("{current}_");
                let text_w = font.measure(&shown).ceil() as i32;
                let capacity = if max_length > 0 {
                    font.measure(&"あ".repeat(max_length.clamp(1, 32) as usize))
                        .ceil() as i32
                } else {
                    0
                };
                let window_w = (text_w.max(capacity) + pad * 4)
                    .clamp(160, (frame_w - margin * 2).max(160));
                let window_h = font.line_height() as i32 + pad * 2;
                let window_x = if layout.input_x > 0 {
                    layout.input_x - pad * 2
                } else {
                    (frame_w - window_w) / 2
                }
                .clamp(0, (frame_w - window_w).max(0));
                let window_y = if layout.input_y > 0 {
                    layout.input_y - pad
                } else {
                    ((frame_h - window_h) / 2).max(margin)
                }
                .clamp(0, (frame_h - window_h).max(0));
                if let Some(sheet) = self.choice_window_image.clone() {
                    draw_window_image(
                        image,
                        &sheet,
                        (window_x, window_y, window_w, window_h),
                        picture::BLEND_NORMAL,
                    );
                } else {
                    draw_message_box(image, window_x, window_y, window_w, window_h);
                }
                let style = TextStyle {
                    colour: [255, 255, 255, 255],
                    ..Default::default()
                };
                text::draw_text(
                    image,
                    font,
                    &shown,
                    window_x + pad * 2,
                    window_y + pad,
                    &style,
                );
            }

            }
        }
    }

    /// Renders the whole map at its true size. Used by diagnostics and tests.
    pub fn compose_whole_map(&mut self) -> (Image, u64) {
        let tile = self.project.tile_size.max(1) as i32;
        let width = self.map.width * tile;
        let height = self.map.height * tile;
        self.frame = None;
        self.compose(width, height)
    }

    pub fn frame_version(&self) -> u64 {
        self.frame_version
    }

    /// Forces the next `compose` to rebuild even at the same size.
    pub fn invalidate(&mut self) {
        self.frame = None;
        self.frame_version = self.frame_version.wrapping_add(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn window_graphic_frames_cycle_vertically() {
        // Three stacked 2x2 frames in red, green and blue.
        let mut sheet = Image::new(2, 6);
        for (index, colour) in [[255, 0, 0, 255], [0, 255, 0, 255], [0, 0, 255, 255]]
            .iter()
            .enumerate()
        {
            for row in 0..2 {
                for col in 0..2 {
                    let i = ((index * 2 + row) * 2 + col) * 4;
                    sheet.rgba[i..i + 4].copy_from_slice(colour);
                }
            }
        }
        assert_eq!(window_graphic_frame(&sheet, 3, 0).rgba[0], 255);
        assert_eq!(window_graphic_frame(&sheet, 3, 6).rgba[1], 255);
        assert_eq!(window_graphic_frame(&sheet, 3, 12).rgba[2], 255);
        assert_eq!(window_graphic_frame(&sheet, 3, 18).rgba[0], 255);
        assert_eq!(window_graphic_frame(&sheet, 1, 600).height, 6);
    }
}
