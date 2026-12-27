//! `Game.dat` — project settings.
//!
//! Port of `core/wolfformat/GameDat.kt`. The file opens with the core magic,
//! then `00 'F' 'M'`, and *then* the version byte — unlike the database family,
//! which puts the version immediately after the magic.

use super::bounded::{BoundedReader, FormatError, Result};
use super::container::WolfContainer;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GameDat {
    pub v3: bool,
    pub title: String,
    pub serial: String,
    pub encryption_key: String,
    /// Main font name (string slot 3); empty keeps the engine default.
    pub main_font: String,
    /// Sub-font names for `\font[1]`..`\font[3]` (string slots 4-6).
    pub sub_fonts: [String; 3],
    pub starting_hero_graphic: String,
    pub screen_width: i32,
    pub screen_height: i32,
    pub tile_size: i32,
    pub fps: i32,
    pub hero_move_speed: i32,
    /// Event move-speed adjustment byte (u8 settings index 15), same
    /// 4 = 1x .. 8 = 2x, 9 = custom scale as `hero_move_speed`.
    pub event_move_speed: i32,
    /// Seven hero/allies move-speed stage values (u16 settings indices
    /// 1, 3, .. 13); editor defaults are 1, 2, 4, 8, 16, 32, 64.
    pub hero_speed_stages: [i32; 7],
    /// Seven event move-speed stage values (u16 settings indices
    /// 2, 4, .. 14).
    pub event_speed_stages: [i32; 7],
    /// Character directions in the chip image: 4 or 8 (u8 settings index 1).
    pub chara_directions: i32,
    /// Character animation patterns: 3 or 5 (u8 settings index 7).
    pub chara_patterns: i32,
    /// Movement directions: 4 or 8 (u8 settings index 2).
    pub move_directions: i32,
    /// Hero 1x1 hitbox (u8 settings index 9 == 1).
    pub hero_square_hitbox: bool,
}

/// Editor default stage values for both hero and event tables.
pub const DEFAULT_SPEED_STAGES: [i32; 7] = [1, 2, 4, 8, 16, 32, 64];

/// One seven-stage move-speed table plus its adjustment byte.
///
/// A stage value is twice the pixels moved per frame: at tile 16 the
/// manual's values 11..=15 cross a tile in 3 frames, 16..=31 in 2 and
/// 32 in 1, which is exactly `value / 2` px/frame with the step
/// snapping to the tile grid. The editor writes stage values already
/// scaled by tile size (a tile-48 project stores 3, 6, 12, .. 192), so
/// a custom table (adjustment 9) is used as stored. For the preset
/// adjustments (4 = 1x .. 8 = 2x) the stored table is not the active
/// one; the defaults scale with tile size and the adjustment instead.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SpeedTable {
    pub stages: [i32; 7],
    pub adjustment: i32,
    pub tile_size: i32,
}

impl SpeedTable {
    /// Pixels per frame for a stage index (0 slowest .. 6 fastest,
    /// 3 standard).
    pub fn px(&self, stage: i32) -> f32 {
        let stage = stage.clamp(0, 6) as usize;
        let value = if self.adjustment == 9 {
            let stored = self.stages[stage];
            if stored > 0 { stored as f32 } else { DEFAULT_SPEED_STAGES[stage] as f32 }
        } else {
            DEFAULT_SPEED_STAGES[stage] as f32
                * self.tile_size.max(1) as f32
                / 16.0
                * self.adjustment.clamp(4, 8) as f32
                / 4.0
        };
        (value / 2.0).max(0.05)
    }
}

impl GameDat {
    pub fn hero_speed_table(&self) -> SpeedTable {
        SpeedTable {
            stages: self.hero_speed_stages,
            adjustment: self.hero_move_speed,
            tile_size: self.tile_size,
        }
    }

    pub fn event_speed_table(&self) -> SpeedTable {
        SpeedTable {
            stages: self.event_speed_stages,
            adjustment: self.event_move_speed,
            tile_size: self.tile_size,
        }
    }

    pub fn parse(data: &[u8]) -> Result<Self> {
        let candidates = super::pro_protection::unprotect_candidates(
            data,
            super::pro_protection::ProFileKind::GameDat,
        )?;
        let mut last_error = None;
        for candidate in &candidates {
            match Self::parse_plain(&candidate.data) {
                Ok(parsed) => return Ok(parsed),
                Err(error) => last_error = Some(error),
            }
        }
        // 1.x deployments without Game.dat keep the same settings head
        // in RPG.dat (see parse_rpg_dat).
        if let Ok(parsed) = Self::parse_rpg_dat(data) {
            return Ok(parsed);
        }
        Err(last_error.unwrap_or_else(|| {
            super::bounded::FormatError("no unprotected candidate".into())
        }))
    }

    /// `RPG.dat` of a 1.x deployment: a zero header instead of the WOLF
    /// magic, 13 u8 settings, the string table, then project data the
    /// runtime does not need. No u16 block, so the screen is the fixed
    /// 20x15 tiles and the default speed stages stand.
    fn parse_rpg_dat(data: &[u8]) -> Result<Self> {
        if data.len() < 14 || data[..10].iter().any(|byte| *byte != 0) {
            return Err(FormatError("not an RPG.dat file".into()));
        }
        let mut r = BoundedReader::at(data, 10)?;
        let u8_len = r.u32()? as usize;
        if !(13..=64).contains(&u8_len) {
            return Err(FormatError(format!(
                "unexpected RPG.dat u8 settings length {u8_len}"
            )));
        }
        let u8_settings = r.bytes(u8_len, "RPG.dat u8 settings")?;
        let tile_size = u8_settings[0] as i32;
        if !matches!(tile_size, 16 | 32 | 40 | 48) {
            return Err(FormatError(format!("unknown tile size {tile_size}")));
        }
        let fps = match u8_settings.get(4).copied().unwrap_or(0) {
            0 => 60,
            value => value as i32,
        };
        let string_count = r.count("RPG.dat strings")?;
        if string_count > 16 {
            return Err(FormatError(format!(
                "unreasonable RPG.dat string count {string_count}"
            )));
        }
        let mut strings = Vec::new();
        for _ in 0..string_count {
            strings.push(r.string(false)?);
        }
        let get = |index: usize| strings.get(index).cloned().unwrap_or_default();
        Ok(Self {
            v3: false,
            title: get(0),
            serial: get(1),
            encryption_key: get(2),
            main_font: get(3),
            sub_fonts: [get(4), get(5), get(6)],
            starting_hero_graphic: get(7),
            screen_width: tile_size * 20,
            screen_height: tile_size * 15,
            tile_size,
            fps,
            hero_move_speed: u8_settings.get(16).copied().unwrap_or(4).clamp(4, 9) as i32,
            event_move_speed: u8_settings.get(15).copied().unwrap_or(4).clamp(4, 9) as i32,
            hero_speed_stages: DEFAULT_SPEED_STAGES,
            event_speed_stages: DEFAULT_SPEED_STAGES,
            chara_directions: if u8_settings.get(1) == Some(&8) { 8 } else { 4 },
            chara_patterns: if u8_settings.get(7) == Some(&5) { 5 } else { 3 },
            move_directions: if u8_settings.get(2) == Some(&8) { 8 } else { 4 },
            hero_square_hitbox: u8_settings.get(9) == Some(&1),
        })
    }

    fn parse_plain(data: &[u8]) -> Result<Self> {
        let data = WolfContainer::strip_notice_prefix(data);
        if !WolfContainer::is_wolf_dat(data) {
            return Err(FormatError("not a WOLF data file".into()));
        }
        let mut r = BoundedReader::at(data, 6)?;
        let tag = r.bytes(4, "Game.dat tag")?;
        if tag[0] != 0x00 || tag[1] != b'F' || tag[2] != b'M' {
            return Err(FormatError("not a Game.dat file".into()));
        }
        let v3 = match tag[3] {
            WolfContainer::VERSION_V2 => false,
            WolfContainer::VERSION_V3 => true,
            other => {
                return Err(FormatError(format!(
                    "unknown WOLF version header 0x{other:02x}"
                )))
            }
        };

        let u8_len = r.u32()? as usize;
        // 1.x editors write 15 settings (no move-speed adjustment bytes
        // at indices 15/16); 2.10 writes 20-21, v3 more.
        if !(15..=64).contains(&u8_len) {
            return Err(FormatError(format!(
                "unexpected Game.dat u8 settings length {u8_len}"
            )));
        }
        let u8_settings = r.bytes(u8_len, "Game.dat u8 settings")?;
        let tile_size = u8_settings[0] as i32;
        if !matches!(tile_size, 16 | 32 | 40 | 48) {
            return Err(FormatError(format!("unknown tile size {tile_size}")));
        }
        let fps = u8_settings.get(4).copied().unwrap_or(60) as i32;
        let hero_move_speed = u8_settings.get(16).copied().unwrap_or(4).clamp(4, 9) as i32;
        let event_move_speed = u8_settings.get(15).copied().unwrap_or(4).clamp(4, 9) as i32;
        // game_dat.ksy: index 1 = character directions image (4 or 8),
        // index 7 = character animation patterns (3 or 5).
        let chara_directions = if u8_settings.get(1) == Some(&8) { 8 } else { 4 };
        let chara_patterns = if u8_settings.get(7) == Some(&5) { 5 } else { 3 };
        let move_directions = if u8_settings.get(2) == Some(&8) { 8 } else { 4 };
        let hero_square_hitbox = u8_settings.get(9) == Some(&1);

        // Editor revisions differ by a few bytes before the string table, so scan
        // a small window for an offset whose length field validates.
        let (strings_offset, string_count) = locate_string_table(data, r.position(), v3)?;
        let mut sr = BoundedReader::at(data, strings_offset + 4)?;

        let mut title = String::new();
        let mut serial = String::new();
        let mut encryption_key = String::new();
        let mut main_font = String::new();
        let mut sub_fonts: [String; 3] = Default::default();
        let mut starting_hero_graphic = String::new();
        for index in 0..string_count {
            let value = sr.string(v3)?;
            match index {
                0 => title = value,
                1 => serial = value,
                2 => encryption_key = value,
                3 => main_font = value,
                4..=6 => sub_fonts[index - 4] = value,
                7 => starting_hero_graphic = value,
                _ => {}
            }
        }

        // The u16 settings block is `[filesize marker][unknown][count][count u2]`.
        // Screen width/height sit at indices 16 and 17; index 18 is the editor
        // version word. Editor 2.10 writes only 16 entries and stores no screen
        // size at all; the v2 editor fixes the view at 20x15 tiles, so the
        // screen follows the tile size (16 -> 320x240, 32 -> 640x480).
        // 1.x editors write fewer still: 15 entries (the speed stages with
        // no trailing word) down to a single entry, in which case the
        // default speed stages above stand.
        let mut width = 0;
        let mut height = 0;
        let mut hero_speed_stages = DEFAULT_SPEED_STAGES;
        let mut event_speed_stages = DEFAULT_SPEED_STAGES;
        sr.u32()?; // static randoms section size marker
        sr.u32()?; // unknown
        let u16_count = sr.count("Game.dat u16 settings")?;
        let min_u16_count = if v3 { 19 } else { 1 };
        if u16_count < min_u16_count {
            return Err(FormatError(format!(
                "Game.dat u16 settings too short: {u16_count}"
            )));
        }
        for index in 0..u16_count {
            let value = sr.u16()? as i32;
            match index {
                1 | 3 | 5 | 7 | 9 | 11 | 13 => hero_speed_stages[(index - 1) / 2] = value,
                2 | 4 | 6 | 8 | 10 | 12 | 14 => event_speed_stages[(index - 2) / 2] = value,
                16 => width = value,
                17 => height = value,
                _ => {}
            }
        }
        if u16_count < 19 {
            width = tile_size * 20;
            height = tile_size * 15;
        } else if width <= 0 || height <= 0 || width > 16384 || height > 16384 {
            return Err(FormatError(format!(
                "unreasonable Game.dat resolution {width}x{height}"
            )));
        }

        Ok(Self {
            v3,
            title,
            serial,
            encryption_key,
            main_font,
            sub_fonts,
            starting_hero_graphic,
            screen_width: width,
            screen_height: height,
            tile_size,
            fps,
            hero_move_speed,
            event_move_speed,
            hero_speed_stages,
            event_speed_stages,
            chara_directions,
            chara_patterns,
            move_directions,
            hero_square_hitbox,
        })
    }
}

/// Finds the string table by scanning for an offset whose `u4` count and first
/// string length both look sane.
fn locate_string_table(data: &[u8], from: usize, v3: bool) -> Result<(usize, usize)> {
    for offset in from..from.saturating_add(64).min(data.len().saturating_sub(8)) {
        let mut r = match BoundedReader::at(data, offset) {
            Ok(r) => r,
            Err(_) => continue,
        };
        let count = match r.u32() {
            Ok(c) => c,
            Err(_) => continue,
        };
        let expected = if v3 { 9..=32 } else { 5..=20 };
        if !expected.contains(&count) {
            continue;
        }
        // Every entry must decode, and a plausible filesize marker must follow
        // the table. Requiring the marker is what distinguishes the real table
        // from an offset that merely happens to start with a small number.
        let mut valid = true;
        for _ in 0..count {
            if r.string(v3).is_err() {
                valid = false;
                break;
            }
        }
        if !valid {
            continue;
        }
        // `r.position()` is already absolute, so the marker starts there.
        match BoundedReader::at(data, r.position()).and_then(|mut m| m.u32()) {
            Ok(marker) if (marker as usize) <= data.len() => {
                return Ok((offset, count as usize))
            }
            _ => continue,
        }
    }
    Err(FormatError(
        "could not locate the Game.dat string table".into(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Builds a minimal but structurally valid Game.dat.
    fn build(tile: u8, fps: u8, speed: u8, strings: &[&str], w: u16, h: u16) -> Vec<u8> {
        build_full(tile, fps, speed, strings, w, h, true, 19, 4, 3)
    }

    #[allow(clippy::too_many_arguments)]
    fn build_full(
        tile: u8,
        fps: u8,
        speed: u8,
        strings: &[&str],
        w: u16,
        h: u16,
        v3: bool,
        u16_count: usize,
        directions: u8,
        patterns: u8,
    ) -> Vec<u8> {
        build_full_u8(tile, fps, speed, strings, w, h, v3, u16_count, directions, patterns, 32)
    }

    #[allow(clippy::too_many_arguments)]
    fn build_full_u8(
        tile: u8,
        fps: u8,
        speed: u8,
        strings: &[&str],
        w: u16,
        h: u16,
        v3: bool,
        u16_count: usize,
        directions: u8,
        patterns: u8,
        u8_len: usize,
    ) -> Vec<u8> {
        let mut v = Vec::new();
        v.extend_from_slice(&WolfContainer::CORE_MAGIC);
        let version = if v3 {
            WolfContainer::VERSION_V3
        } else {
            WolfContainer::VERSION_V2
        };
        v.extend_from_slice(&[0x00, b'F', b'M', version]);
        let mut u8s = vec![0u8; u8_len];
        u8s[0] = tile;
        u8s[1] = directions;
        u8s[4] = fps;
        u8s[7] = patterns;
        if u8_len > 15 {
            u8s[15] = 6;
        }
        if u8_len > 16 {
            u8s[16] = speed;
        }
        v.extend_from_slice(&(u8s.len() as u32).to_le_bytes());
        v.extend_from_slice(&u8s);
        v.extend_from_slice(&(strings.len() as u32).to_le_bytes());
        for s in strings {
            let mut bytes = s.as_bytes().to_vec();
            bytes.push(0);
            v.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
            v.extend_from_slice(&bytes);
        }
        // [filesize marker][unknown][count][count u2 values], with the screen
        // dimensions at indices 16 and 17.
        v.extend_from_slice(&((v.len() as u32) + 8 + 4 + (u16_count * 2) as u32).to_le_bytes());
        v.extend_from_slice(&0u32.to_le_bytes());
        v.extend_from_slice(&(u16_count as u32).to_le_bytes());
        for index in 0..u16_count {
            let value: u16 = match index {
                1 | 3 | 5 | 7 | 9 | 11 | 13 => 10 + ((index - 1) / 2) as u16,
                2 | 4 | 6 | 8 | 10 | 12 | 14 => 20 + ((index - 2) / 2) as u16,
                16 => w,
                17 => h,
                _ => 0,
            };
            v.extend_from_slice(&value.to_le_bytes());
        }
        v
    }

    fn names() -> Vec<&'static str> {
        // Nine slots, matching what the locator accepts for v3 files.
        let mut v = vec![""; 9];
        v[0] = "Synthetic WOLF Game";
        v[1] = "RJ01724124";
        v[2] = "KEY";
        v[3] = "Sample Gothic";
        v[4] = "Sample Mincho";
        v[6] = "Sample Round";
        v[7] = "CharaChipA/a_02.png";
        v
    }

    #[test]
    fn parses_project_settings() {
        let data = build(40, 60, 4, &names(), 1280, 960);
        let g = GameDat::parse(&data).unwrap();
        assert!(g.v3);
        assert_eq!(g.title, "Synthetic WOLF Game");
        assert_eq!(g.serial, "RJ01724124");
        assert_eq!(g.encryption_key, "KEY");
        assert_eq!(g.main_font, "Sample Gothic");
        assert_eq!(g.sub_fonts, ["Sample Mincho", "", "Sample Round"]);
        assert_eq!(g.starting_hero_graphic, "CharaChipA/a_02.png");
        assert_eq!(g.tile_size, 40);
        assert_eq!(g.fps, 60);
        assert_eq!(g.screen_width, 1280);
        assert_eq!(g.screen_height, 960);
        assert_eq!(g.chara_directions, 4);
        assert_eq!(g.chara_patterns, 3);
    }

    #[test]
    fn parses_a_v2_game_dat_without_a_stored_screen_size() {
        // Editor 2.10: 16 u16 settings, no width/height entries.
        let data = build_full(16, 60, 4, &names(), 0, 0, false, 16, 8, 5);
        let g = GameDat::parse(&data).unwrap();
        assert!(!g.v3);
        assert_eq!(g.screen_width, 320, "tile 16 views 20x15 tiles");
        assert_eq!(g.screen_height, 240);
        assert_eq!(g.chara_directions, 8);
        assert_eq!(g.chara_patterns, 5);
    }

    #[test]
    fn rejects_a_short_u16_settings_block() {
        // v3 stores the screen size in the block, so it needs 19 entries;
        // a v2 block with no entries at all is not a settings block.
        let v3_short = build_full(40, 60, 4, &names(), 640, 480, true, 16, 4, 3);
        assert!(GameDat::parse(&v3_short).is_err());
        let v2_empty = build_full(16, 60, 4, &names(), 0, 0, false, 0, 4, 3);
        assert!(GameDat::parse(&v2_empty).is_err());
    }

    #[test]
    fn parses_a_1x_game_dat_with_15_u16_settings() {
        // 1.x: the speed stages are all there, the trailing word is not.
        let data = build_full(32, 60, 4, &names(), 0, 0, false, 15, 8, 3);
        let g = GameDat::parse(&data).unwrap();
        assert_eq!(g.screen_width, 640);
        assert_eq!(g.screen_height, 480);
        assert_eq!(g.hero_speed_stages, [10, 11, 12, 13, 14, 15, 16]);
        assert_eq!(g.event_speed_stages, [20, 21, 22, 23, 24, 25, 26]);
    }

    #[test]
    fn parses_an_alpha_game_dat_with_15_u8_and_one_u16_setting() {
        // Alpha-era: 15 u8 settings (no speed adjustment bytes) and a
        // single u16 entry, so speeds and stages take the defaults.
        let data = build_full_u8(32, 60, 9, &names(), 0, 0, false, 1, 8, 3, 15);
        let g = GameDat::parse(&data).unwrap();
        assert_eq!(g.tile_size, 32);
        assert_eq!(g.screen_width, 640);
        assert_eq!(g.screen_height, 480);
        assert_eq!(g.hero_move_speed, 4);
        assert_eq!(g.event_move_speed, 4);
        assert_eq!(g.hero_speed_stages, DEFAULT_SPEED_STAGES);
        assert_eq!(g.event_speed_stages, DEFAULT_SPEED_STAGES);
    }

    #[test]
    fn parses_a_1x_rpg_dat_settings_head() {
        // RPG.dat: zero header, 13 u8 settings, string table, then
        // project data. Tile 16 fixes the screen at 320x240.
        let mut v = vec![0u8; 10];
        v.extend_from_slice(&13u32.to_le_bytes());
        v.extend_from_slice(&[16, 8, 8, 0, 60, 1, 0, 3, 0, 0, 0, 17, 6]);
        v.extend_from_slice(&4u32.to_le_bytes());
        for text in ["sample", "0000-0000", "", ""] {
            let mut b = text.as_bytes().to_vec();
            b.push(0);
            v.extend_from_slice(&(b.len() as u32).to_le_bytes());
            v.extend_from_slice(&b);
        }
        v.extend_from_slice(&[0xAB; 64]); // project data tail
        let g = GameDat::parse(&v).unwrap();
        assert_eq!(g.title, "sample");
        assert_eq!(g.tile_size, 16);
        assert_eq!(g.screen_width, 320);
        assert_eq!(g.screen_height, 240);
        assert_eq!(g.fps, 60);
        assert_eq!(g.hero_move_speed, 4);
        assert_eq!(g.hero_speed_stages, DEFAULT_SPEED_STAGES);
    }

    #[test]
    fn clamps_chara_layout_settings_to_the_documented_values() {
        let data = build_full(40, 60, 4, &names(), 640, 480, true, 19, 7, 4);
        let g = GameDat::parse(&data).unwrap();
        assert_eq!(g.chara_directions, 4, "only 8 means eight directions");
        assert_eq!(g.chara_patterns, 3, "only 5 means five patterns");
    }

    #[test]
    fn rejects_a_non_wolf_file() {
        assert!(GameDat::parse(b"not a wolf file at all").is_err());
    }

    #[test]
    fn rejects_an_unknown_tile_size() {
        let data = build(37, 60, 4, &names(), 640, 480);
        assert!(GameDat::parse(&data).is_err());
    }

    #[test]
    fn parses_speed_stage_tables_and_the_event_adjustment() {
        let data = build(48, 60, 9, &names(), 1280, 720);
        let g = GameDat::parse(&data).unwrap();
        assert_eq!(g.hero_speed_stages, [10, 11, 12, 13, 14, 15, 16]);
        assert_eq!(g.event_speed_stages, [20, 21, 22, 23, 24, 25, 26]);
        assert_eq!(g.event_move_speed, 6);
        // Custom adjustment: stored values are used as written.
        assert_eq!(g.hero_speed_table().px(3), 6.5);
        assert_eq!(g.event_speed_table().px(0), 2.25, "preset 6 = 1.5x, tile 48 = 3x");
    }

    #[test]
    fn speed_stage_pixels_scale_with_tile_size() {
        let table = |tile, adjustment, stages| SpeedTable { stages, adjustment, tile_size: tile };
        // Preset 1x: standard stage crosses any tile in 4 frames.
        assert_eq!(table(16, 4, DEFAULT_SPEED_STAGES).px(3), 4.0);
        assert_eq!(table(32, 4, DEFAULT_SPEED_STAGES).px(3), 8.0);
        assert_eq!(table(48, 4, DEFAULT_SPEED_STAGES).px(3), 12.0);
        // Preset 2x doubles it; stage indices clamp.
        assert_eq!(table(16, 8, DEFAULT_SPEED_STAGES).px(3), 8.0);
        assert_eq!(table(16, 4, DEFAULT_SPEED_STAGES).px(99), 32.0);
        assert_eq!(table(16, 4, DEFAULT_SPEED_STAGES).px(-1), 0.5);
        // Custom table at tile 48 as the editor writes it: same frames.
        assert_eq!(table(48, 9, [3, 6, 12, 24, 48, 96, 192]).px(3), 12.0);
        // A zero custom entry falls back to the default stage value.
        assert_eq!(table(16, 9, [0; 7]).px(3), 4.0);
    }

    #[test]
    fn clamps_the_hero_speed_to_the_documented_range() {
        let data = build(40, 60, 99, &names(), 640, 480);
        let g = GameDat::parse(&data).unwrap();
        assert_eq!(g.hero_move_speed, 9, "speeds above 9 clamp to 9");
    }
}
