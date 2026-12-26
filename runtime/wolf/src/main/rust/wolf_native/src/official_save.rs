//! Official WOLF `SaveDataNN.sav` reading, mirroring `WolfOfficialSave.kt`.
//!
//! The header stays clear and holds a game name plus a file version; the
//! body is XOR-obfuscated by three MSVC `rand` passes seeded from header
//! bytes. Sections are walked in file order and a section that fails keeps
//! whatever it already collected: later sections cannot be located after a
//! failure (the format has no section markers), so they stay empty and
//! `errors` names where the walk stopped.

use std::collections::HashMap;

pub const START_OFFSET: usize = 0x14;
pub const HIGHEST_SUPPORTED_VERSION: i32 = 0x8E;
const NAME_OFFSET: usize = 0x15;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Header {
    pub game_name: String,
    pub version: i32,
    pub body_offset: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CharacterRecord {
    pub id: i32,
    pub raw_x: i32,
    pub raw_y: i32,
    pub graphic: String,
    pub values: Vec<i32>,
    pub texts: Vec<String>,
    /// Facing as a numpad direction (2 down, 4 left, 6 right, 8 up).
    pub direction: i32,
    pub opacity: i32,
    pub erased: bool,
}

impl CharacterRecord {
    pub fn tile_x(&self) -> i32 {
        self.raw_x / 2
    }
    pub fn tile_y(&self) -> i32 {
        self.raw_y / 2
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Grid {
    pub columns: i32,
    pub rows: i32,
    pub cells: Vec<i32>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SavedPicture {
    pub slot: i32,
    pub file_name: String,
    pub x: i32,
    pub y: i32,
    pub division_width: i32,
    pub division_height: i32,
    pub pattern: i32,
    pub opacity: i32,
    pub is_text: bool,
    pub extra_words: Vec<i32>,
    pub zoom_x: i32,
    pub zoom_y: i32,
    /// Rotation in tenths of a degree.
    pub angle_tenths: i32,
    /// Colour correction in percent, 100 neutral.
    pub colour: (i32, i32, i32),
    /// 0 normal, 1 add, 2 subtract, 3 multiply.
    pub blend_mode: i32,
    /// Anchor code 0..6, as in the picture command.
    pub anchor: i32,
    pub shift_x: i32,
    pub shift_y: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SavedDatabaseRow {
    pub numbers: Vec<i32>,
    pub strings: Vec<String>,
}

#[derive(Debug, Clone, Default)]
pub struct PartialSave {
    pub game_name: String,
    pub version: i32,
    pub map_id: Option<i32>,
    pub grid: Option<Grid>,
    pub map_characters: Vec<CharacterRecord>,
    pub scene_strings: Vec<String>,
    pub normal_variables: HashMap<i32, i32>,
    pub string_variables: HashMap<i32, String>,
    pub extra_int_rows: Vec<Vec<i32>>,
    /// System variables by number, from the part-2 system block.
    pub system_variables: HashMap<i32, i32>,
    /// Screen tone in percent (100 neutral), when the block holds one.
    pub screen_tone: Option<(i32, i32, i32)>,
    /// Random generator state at the head of part 3.
    pub random_state: Option<i32>,
    /// Self variables of other maps' events: map, then event, then slot.
    pub map_selves: Vec<Vec<Vec<i32>>>,
    /// Common-event self numbers by common-event index, slots 0 up.
    pub common_self_ints: Vec<Vec<i32>>,
    /// Common-event self strings by common-event index, slots 5 up.
    pub common_self_strings: Vec<Vec<String>>,
    pub hero: Option<CharacterRecord>,
    pub party_characters: Vec<CharacterRecord>,
    pub part4_values: Vec<i32>,
    pub pictures: Vec<SavedPicture>,
    pub user_rows: Vec<Vec<SavedDatabaseRow>>,
    pub errors: Vec<String>,
    pub complete: bool,
}

impl PartialSave {
    pub fn audio_paths(&self) -> Vec<String> {
        audio_paths(&self.scene_strings)
    }
}

pub fn slot_candidates(slot: i32) -> Vec<String> {
    if slot < 1 {
        return Vec::new();
    }
    let padded = format!("{slot:02}");
    let mut out = vec![
        format!("Save/SaveData{padded}.sav"),
        format!("Data/Save/SaveData{padded}.sav"),
        format!("SaveData{padded}.sav"),
        format!("Save/SaveData{slot}.sav"),
        format!("Save/Save{padded}.sav"),
        format!("Save/SaveData{padded}"),
        format!("Save/Save{padded}"),
    ];
    out.dedup();
    out
}

const AUDIO_EXTENSIONS: [&str; 13] = [
    "ogg", "mp3", "wav", "mid", "midi", "flac", "m4a", "aac", "wma", "opus", "aiff", "aif", "oga",
];

pub fn audio_paths(scene_strings: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for raw in scene_strings {
        let path = raw.replace('\\', "/").trim().to_string();
        let extension = path
            .rsplit('.')
            .next()
            .unwrap_or_default()
            .to_ascii_lowercase();
        if AUDIO_EXTENSIONS.contains(&extension.as_str())
            && !path.chars().any(|c| (c as u32) < 32)
            && !out.contains(&path)
        {
            out.push(path);
        }
    }
    out
}

/// Chip cells where the saved grid differs from the map's own layers, or
/// `None` when the grid does not line up with the map encoding at all.
pub fn chip_overwrites(
    grid: &Grid,
    map_layers: &[Vec<i32>],
    map_width: i32,
    map_height: i32,
) -> Option<HashMap<(i32, i32, i32), i32>> {
    if grid.columns != map_width || grid.rows != map_height {
        return None;
    }
    let cells_per_layer = (map_width * map_height) as usize;
    if map_layers.len() < 3 || grid.cells.len() != 3 * cells_per_layer {
        return None;
    }
    let mut equal = 0usize;
    let mut cells = HashMap::new();
    for layer in 0..3usize {
        let original = &map_layers[layer];
        if original.len() < cells_per_layer {
            return None;
        }
        for index in 0..cells_per_layer {
            let saved = grid.cells[layer * cells_per_layer + index];
            if saved == original[index] {
                equal += 1;
            } else {
                cells.insert(
                    (
                        layer as i32,
                        (index as i32) % map_width,
                        (index as i32) / map_width,
                    ),
                    saved,
                );
            }
        }
    }
    if equal * 2 < grid.cells.len() {
        return None;
    }
    Some(cells)
}

/// UTF-8 in v3 data, Shift-JIS in v2 data; strict UTF-8 first.
pub fn decode_text(bytes: &[u8]) -> String {
    match std::str::from_utf8(bytes) {
        Ok(text) => text.to_string(),
        Err(_) => encoding_rs::SHIFT_JIS.decode(bytes).0.into_owned(),
    }
}

pub fn decrypt(cipher: &[u8]) -> Vec<u8> {
    crypt(cipher, true)
}

pub fn encrypt(plain: &[u8]) -> Vec<u8> {
    crypt(plain, false)
}

fn crypt(input: &[u8], decrypt: bool) -> Vec<u8> {
    let mut out = input.to_vec();
    if out.len() <= START_OFFSET {
        return out;
    }
    let b0 = u32::from(out[0]);
    let b3 = u32::from(out[3]);
    let b9 = u32::from(out.get(9).copied().unwrap_or(0));
    let passes: [(u32, usize); 3] = if decrypt {
        [(b0, 1), (b3, 2), (b9, 5)]
    } else {
        [(b9, 5), (b3, 2), (b0, 1)]
    };
    for (seed, step) in passes {
        let mut hold = seed;
        let mut index = START_OFFSET;
        while index < out.len() {
            hold = hold.wrapping_mul(214013).wrapping_add(2531011);
            let value = ((hold >> 16) & 0x7FFF) >> 12;
            out[index] ^= value as u8;
            index += step;
        }
    }
    out
}

fn u16_at(bytes: &[u8], offset: usize) -> i32 {
    i32::from(bytes[offset]) | (i32::from(bytes[offset + 1]) << 8)
}

pub fn header(plain: &[u8]) -> Result<Header, String> {
    let offset = find_name_offset(plain)?;
    let length = u16_at(plain, offset) as usize;
    let name_start = offset + 2;
    if name_start + length + 2 > plain.len() {
        return Err("official save name overruns the file".into());
    }
    let name_bytes = &plain[name_start..name_start + length];
    let end = name_bytes.iter().position(|b| *b == 0).unwrap_or(length);
    let version = u16_at(plain, name_start + length);
    Ok(Header {
        game_name: decode_text(&name_bytes[..end]),
        version,
        body_offset: name_start + length + 2,
    })
}

fn is_name_field(plain: &[u8], offset: usize) -> bool {
    if offset + 4 > plain.len() {
        return false;
    }
    let length = u16_at(plain, offset);
    if !(2..=120).contains(&length) || offset + 2 + length as usize + 2 > plain.len() {
        return false;
    }
    let blob = &plain[offset + 2..offset + 2 + length as usize];
    if blob.last() != Some(&0) {
        return false;
    }
    if blob[..blob.len() - 1].iter().any(|b| *b < 32 || *b == 127) {
        return false;
    }
    let version = u16_at(plain, offset + 2 + length as usize);
    (1..=HIGHEST_SUPPORTED_VERSION).contains(&version)
}

fn find_name_offset(plain: &[u8]) -> Result<usize, String> {
    if is_name_field(plain, NAME_OFFSET) {
        return Ok(NAME_OFFSET);
    }
    for offset in 0..plain.len().saturating_sub(4).min(64) {
        if is_name_field(plain, offset) {
            return Ok(offset);
        }
    }
    Err("official save has no game-name header".into())
}

pub fn parse_partial(plain: &[u8]) -> Result<PartialSave, String> {
    let header = header(plain)?;
    let mut parsed = PartialSave {
        game_name: header.game_name.clone(),
        version: header.version,
        ..PartialSave::default()
    };
    if header.version > HIGHEST_SUPPORTED_VERSION {
        parsed.errors.push(format!(
            "version 0x{:x} is newer than 0x{:x}; layout may differ",
            header.version, HIGHEST_SUPPORTED_VERSION
        ));
    }
    let mut cursor = Cursor::new(plain, header.body_offset);
    let version = header.version;
    let mut complete = section(&mut parsed, "part1", |c| c.walk_part1(version), &mut cursor);
    let scene_start = cursor.all_strings.len();
    if complete {
        complete = section(&mut parsed, "part2", |c| c.part2(version), &mut cursor);
    }
    parsed.scene_strings = cursor.all_strings[scene_start..].to_vec();
    if complete {
        complete = section(&mut parsed, "part3", |c| c.part3(), &mut cursor);
    }
    if complete {
        complete = section(&mut parsed, "part4", |c| c.part4(version), &mut cursor);
    }
    if complete {
        complete = section(&mut parsed, "part5", |c| c.part5(version), &mut cursor);
    }
    if complete {
        complete = section(
            &mut parsed,
            "database",
            |c| {
                c.variable_database()?;
                c.part7()
            },
            &mut cursor,
        );
    }
    parsed.map_id = cursor.map_id;
    parsed.grid = cursor.grid.take();
    parsed.map_characters = std::mem::take(&mut cursor.characters);
    // Part-3 integer rows are variable banks: bank b holds variables
    // 100000*b up, so reserve banks land past the normal bank.
    for (bank, row) in cursor.part3_int_rows.iter().enumerate() {
        for (index, value) in row.iter().enumerate() {
            if *value != 0 && index < 100_000 {
                parsed
                    .normal_variables
                    .insert(bank as i32 * 100_000 + index as i32, *value);
            }
        }
    }
    parsed.extra_int_rows = cursor.part3_int_rows.iter().skip(1).cloned().collect();
    parsed.system_variables = std::mem::take(&mut cursor.system_variables);
    parsed.screen_tone = cursor.screen_tone;
    parsed.random_state = cursor.random_state;
    parsed.map_selves = std::mem::take(&mut cursor.map_selves);
    parsed.common_self_ints = std::mem::take(&mut cursor.common_self_ints);
    parsed.common_self_strings = std::mem::take(&mut cursor.common_self_strings);
    parsed.string_variables = cursor
        .part3_texts
        .iter()
        .enumerate()
        .filter(|(_, text)| !text.is_empty())
        .map(|(index, text)| (index as i32, text.clone()))
        .collect();
    parsed.hero = cursor.hero_record.take();
    parsed.party_characters = std::mem::take(&mut cursor.party_records);
    parsed.part4_values = std::mem::take(&mut cursor.part4_values);
    parsed.pictures = std::mem::take(&mut cursor.part5_pictures);
    parsed.user_rows = std::mem::take(&mut cursor.user_rows);
    parsed.complete = complete;
    Ok(parsed)
}

fn section(
    parsed: &mut PartialSave,
    name: &str,
    walk: impl FnOnce(&mut Cursor) -> Result<(), String>,
    cursor: &mut Cursor,
) -> bool {
    match walk(cursor) {
        Ok(()) => true,
        Err(error) => {
            parsed.errors.push(format!("{name}: {error}"));
            false
        }
    }
}

struct Cursor<'a> {
    plain: &'a [u8],
    offset: usize,
    map_id: Option<i32>,
    grid: Option<Grid>,
    characters: Vec<CharacterRecord>,
    all_strings: Vec<String>,
    part3_int_rows: Vec<Vec<i32>>,
    part3_texts: Vec<String>,
    hero_record: Option<CharacterRecord>,
    party_records: Vec<CharacterRecord>,
    part4_values: Vec<i32>,
    part5_pictures: Vec<SavedPicture>,
    user_rows: Vec<Vec<SavedDatabaseRow>>,
    system_variables: HashMap<i32, i32>,
    screen_tone: Option<(i32, i32, i32)>,
    random_state: Option<i32>,
    map_selves: Vec<Vec<Vec<i32>>>,
    common_self_ints: Vec<Vec<i32>>,
    common_self_strings: Vec<Vec<String>>,
}

impl<'a> Cursor<'a> {
    fn new(plain: &'a [u8], offset: usize) -> Self {
        Self {
            plain,
            offset,
            map_id: None,
            grid: None,
            characters: Vec::new(),
            all_strings: Vec::new(),
            part3_int_rows: Vec::new(),
            part3_texts: Vec::new(),
            hero_record: None,
            party_records: Vec::new(),
            part4_values: Vec::new(),
            part5_pictures: Vec::new(),
            user_rows: Vec::new(),
            system_variables: HashMap::new(),
            screen_tone: None,
            random_state: None,
            map_selves: Vec::new(),
            common_self_ints: Vec::new(),
            common_self_strings: Vec::new(),
        }
    }

    fn u8(&mut self) -> Result<i32, String> {
        let value = self
            .plain
            .get(self.offset)
            .copied()
            .ok_or_else(|| format!("official save ended at {}", self.offset))?;
        self.offset += 1;
        Ok(i32::from(value))
    }

    fn u16(&mut self) -> Result<i32, String> {
        if self.offset + 2 > self.plain.len() {
            return Err(format!("official save ended at {}", self.offset));
        }
        let value = u16_at(self.plain, self.offset);
        self.offset += 2;
        Ok(value)
    }

    fn u32(&mut self) -> Result<u32, String> {
        if self.offset + 4 > self.plain.len() {
            return Err(format!("official save ended at {}", self.offset));
        }
        let value =
            u32::from_le_bytes(self.plain[self.offset..self.offset + 4].try_into().unwrap());
        self.offset += 4;
        Ok(value)
    }

    fn s32(&mut self) -> Result<i32, String> {
        Ok(self.u32()? as i32)
    }

    fn s16_at(&self, at: usize) -> i32 {
        // Callers advance with a checked read right after peeking, so a
        // truncated tail reports through that read instead of panicking.
        if at + 2 > self.plain.len() {
            return 0;
        }
        i32::from(i16::from_le_bytes([
            self.plain[at],
            self.plain[at + 1],
        ]))
    }

    fn s32_at(&self, at: usize) -> i32 {
        if at + 4 > self.plain.len() {
            return 0;
        }
        i32::from_le_bytes(self.plain[at..at + 4].try_into().unwrap())
    }

    fn mem(&mut self, width: usize) -> Result<String, String> {
        let size = if width == 2 {
            self.u16()? as usize
        } else {
            self.u32()? as usize
        };
        if size > self.plain.len() || self.offset + size > self.plain.len() {
            return Err(format!("official save blob is {size}"));
        }
        let blob = &self.plain[self.offset..self.offset + size];
        let end = blob.iter().position(|b| *b == 0).unwrap_or(size);
        let text = decode_text(&blob[..end]);
        self.all_strings.push(text.clone());
        self.offset += size;
        Ok(text)
    }

    fn skip_words(&mut self, count: usize) -> Result<(), String> {
        for _ in 0..count {
            self.u32()?;
        }
        Ok(())
    }

    fn walk_part1(&mut self, version: i32) -> Result<(), String> {
        self.map_id = Some(self.s32()?);
        self.u32()?;
        self.u32()?;
        if version >= 0x69 {
            let columns = self.u32()?;
            let rows = self.u32()?;
            let marker = self.u32()?;
            if marker != 0xFFFF_FFFF {
                self.offset -= 4;
                let cells = 3u64 * u64::from(columns) * u64::from(rows);
                if cells > 5_000_000 {
                    return Err(format!("official save grid is {cells}"));
                }
                let mut values = Vec::with_capacity(cells as usize);
                for _ in 0..cells {
                    values.push(self.s32()?);
                }
                self.grid = Some(Grid {
                    columns: columns as i32,
                    rows: rows as i32,
                    cells: values,
                });
            }
        }
        self.mem(4)?;
        let string_count = if version >= 0x8A {
            31
        } else if version >= 0x73 {
            15
        } else {
            7
        };
        for _ in 0..string_count {
            self.mem(4)?;
        }
        let count_a = self.u32()?;
        if count_a > 1_000_000 {
            return Err(format!("official save count A is {count_a}"));
        }
        self.skip_words(count_a as usize)?;
        let records = self.u32()?;
        if records > 100_000 {
            return Err(format!("official save record count is {records}"));
        }
        for _ in 0..records {
            let record = self.part1_record(version)?;
            self.characters.push(record);
        }
        if version >= 0x72 {
            self.skip_words(11)?;
        }
        let count_b = self.u32()?;
        if count_b > 1_000_000 {
            return Err(format!("official save count B is {count_b}"));
        }
        self.skip_words(count_b as usize)
    }

    fn part111(&mut self) -> Result<(), String> {
        self.u8()?;
        let dwords = self.u8()?;
        self.skip_words(dwords as usize)?;
        let bytes = self.u8()?;
        for _ in 0..bytes {
            self.u8()?;
        }
        Ok(())
    }

    fn part11(&mut self) -> Result<(), String> {
        for _ in 0..6 {
            self.u8()?;
        }
        let count = self.u32()?;
        if count > 0x10000 {
            return Err(format!("official save list is {count}"));
        }
        for _ in 0..count {
            self.part111()?;
        }
        Ok(())
    }

    fn part1_record(&mut self, version: i32) -> Result<CharacterRecord, String> {
        let id = self.s32()?;
        let raw_x = self.s32()?;
        let raw_y = self.s32()?;
        self.u32()?;
        let erased = self.u8()? != 0;
        self.u32()?;
        let graphic = self.mem(2)?;
        let opacity = self.s16_at(self.offset).clamp(0, 255);
        self.u16()?;
        self.u16()?;
        let direction = self.s16_at(self.offset);
        self.u16()?;
        self.u16()?;
        self.u8()?;
        self.u8()?;
        self.part11()?;
        self.part11()?;
        for _ in 0..6 {
            self.u16()?;
        }
        self.u8()?;
        self.u8()?;
        self.u8()?;
        let value_count = self.u32()?;
        if value_count > 1_000_000 {
            return Err(format!("official save value list is {value_count}"));
        }
        let mut values = Vec::with_capacity((value_count as usize).min(1024));
        for _ in 0..value_count {
            values.push(self.s32()?);
        }
        if version >= 0x70 {
            self.u8()?;
            self.u8()?;
        }
        if version >= 0x73 {
            self.skip_words(4)?;
        }
        if version >= 0x78 {
            self.u32()?;
        }
        if version >= 0x85 {
            self.skip_words(3)?;
        }
        let mut texts = Vec::new();
        if version >= 0x8A {
            let text_count = self.u16()?;
            if text_count > 100_000 {
                return Err(format!("official save text list is {text_count}"));
            }
            for _ in 0..text_count {
                texts.push(self.mem(2)?);
            }
            self.u32()?;
            self.u8()?;
            self.u32()?;
            self.u32()?;
        }
        if version >= 0x8B {
            self.u32()?;
        }
        if version >= 0x8C {
            self.u32()?;
        }
        Ok(CharacterRecord {
            id,
            raw_x,
            raw_y,
            graphic,
            values,
            texts,
            direction,
            opacity,
            erased,
        })
    }

    /// System variables and screen tone sit at fixed offsets in the
    /// part-2 head: window/font/message words, then the tone's current
    /// offsets as three i16 at byte 62 (percent = 100 + offset*100/255).
    fn capture_system_block(&mut self, version: i32) {
        if version < 0x69 || self.offset + 162 > self.plain.len() {
            return;
        }
        let base = self.offset;
        for (number, at) in [
            (29, 2),
            (0, 26),
            (1, 30),
            (2, 34),
            (3, 38),
            (4, 42),
            (17, 46),
            (18, 50),
            (19, 54),
            (7, 58),
            (8, 94),
            (15, 133),
            (16, 137),
            (9, 149),
            (11, 153),
            (10, 157),
        ] {
            self.system_variables.insert(number, self.s32_at(base + at));
        }
        self.system_variables.insert(36, self.s16_at(base + 131));
        self.system_variables.insert(5, self.s16_at(base + 141));
        self.system_variables.insert(6, self.s16_at(base + 143));
        self.system_variables
            .insert(14, i32::from(self.plain[base + 161] as i8));
        let offsets = [
            self.s16_at(base + 62),
            self.s16_at(base + 64),
            self.s16_at(base + 66),
        ];
        if offsets.iter().all(|offset| (-255..=255).contains(offset)) {
            let percent = |offset: i32| 100 + (f64::from(offset) * 100.0 / 255.0).round() as i32;
            self.screen_tone = Some((percent(offsets[0]), percent(offsets[1]), percent(offsets[2])));
        }
    }

    fn part2(&mut self, version: i32) -> Result<(), String> {
        self.capture_system_block(version);
        self.u8()?;
        self.u8()?;
        self.skip_words(19)?;
        for _ in 0..3 {
            self.u16()?;
        }
        self.u32()?;
        for _ in 0..3 {
            self.u16()?;
        }
        self.skip_words(9)?;
        self.u8()?;
        self.u16()?;
        self.u32()?;
        self.u32()?;
        for _ in 0..4 {
            self.u16()?;
        }
        self.skip_words(3)?;
        self.u8()?;
        if version <= 96 {
            self.u32()?;
        }
        self.u32()?;
        if version >= 98 {
            self.skip_words(2)?;
        }
        if version >= 100 {
            self.skip_words(2)?;
            self.u8()?;
            let texts = self.u32()?;
            if texts > 100_000 {
                return Err(format!("official save part2 texts are {texts}"));
            }
            for _ in 0..texts {
                self.mem(4)?;
            }
            let values = self.u32()?;
            if values > 1_000_000 {
                return Err(format!("official save part2 values are {values}"));
            }
            self.skip_words(values as usize)?;
            self.skip_words(5)?;
        }
        if version >= 101 {
            self.skip_words(6)?;
        }
        if version >= 102 {
            let spacing = self.s16_at(self.offset);
            self.system_variables.insert(37, spacing);
            self.u16()?;
        }
        if version >= 103 {
            self.mem(2)?;
            self.mem(2)?;
        }
        if version >= 104 {
            self.u32()?;
        }
        if version >= 106 {
            // Master volumes follow the play-frame counter.
            for number in 100..=102 {
                let value = self.s32()?;
                self.system_variables.insert(number, value);
            }
        }
        if version >= 108 {
            self.mem(2)?;
            self.skip_words(3)?;
            self.mem(2)?;
            self.skip_words(3)?;
        }
        if version >= 109 {
            self.mem(2)?;
            self.mem(2)?;
            self.u8()?;
        }
        if version >= 110 {
            self.u8()?;
        }
        if version >= 119 {
            self.mem(2)?;
            self.mem(2)?;
            self.mem(2)?;
        }
        for gate in [121, 122, 124, 126, 128] {
            if version >= gate {
                self.u32()?;
            }
        }
        if version >= 129 {
            self.skip_words(2)?;
        }
        if version >= 130 {
            self.u32()?;
        }
        if version >= 131 {
            self.u32()?;
        }
        if version >= 132 {
            self.skip_words(4)?;
        }
        if version >= 134 {
            self.u8()?;
        }
        if version >= 136 {
            self.u8()?;
        }
        if version >= 137 {
            self.skip_words(28)?;
        }
        if version >= 0x8A {
            self.skip_words(4)?;
            self.mem(4)?;
            let more = self.u32()?;
            if more > 100_000 {
                return Err(format!("official save part2 tail is {more}"));
            }
            for _ in 0..more {
                self.mem(4)?;
            }
        }
        Ok(())
    }

    fn part3(&mut self) -> Result<(), String> {
        self.random_state = Some(self.s32()?);
        let groups = self.s32()?;
        if groups < 0 {
            return Ok(());
        }
        if groups > 100_000 {
            return Err(format!("official save part3 groups are {groups}"));
        }
        for _ in 0..groups {
            let inner = self.s32()?;
            if inner < 0 {
                return Err(format!("official save part3 inner is {inner}"));
            }
            let mut events = Vec::new();
            for _ in 0..inner {
                let width = self.u8()?;
                let mut values = Vec::new();
                for _ in 0..width {
                    values.push(self.s32()?);
                }
                events.push(values);
            }
            self.map_selves.push(events);
        }
        let count = self.u32()?;
        if count > 0x270F {
            return Ok(());
        }
        for _ in 0..count {
            let inner = self.s32()?;
            if !(0..=1_000_000).contains(&inner) {
                return Err(format!("official save part3 row is {inner}"));
            }
            let mut row = Vec::with_capacity((inner as usize).min(1024));
            for _ in 0..inner {
                row.push(self.s32()?);
            }
            self.part3_int_rows.push(row);
        }
        let texts = self.s32()?;
        if texts < 0 {
            return Ok(());
        }
        if texts > 100_000 {
            return Err(format!("official save part3 texts are {texts}"));
        }
        for _ in 0..texts {
            let text = self.mem(4)?;
            self.part3_texts.push(text);
        }
        let rows = self.u32()?;
        if rows > 10_000 {
            return Err(format!("official save part3 rows are {rows}"));
        }
        for _ in 0..rows {
            let width = self.u8()?;
            let mut values = Vec::new();
            for _ in 0..width {
                values.push(self.s32()?);
            }
            self.common_self_ints.push(values);
        }
        let named = self.u32()?;
        if named > 10_000 {
            return Ok(());
        }
        if named == 0 {
            return Err("official save part3 names are empty".into());
        }
        for _ in 0..named {
            let width = self.u8()?;
            let mut texts = Vec::new();
            for _ in 0..width {
                texts.push(self.mem(4)?);
            }
            self.common_self_strings.push(texts);
        }
        Ok(())
    }

    fn part4(&mut self, version: i32) -> Result<(), String> {
        let hero = self.part1_record(version)?;
        self.hero_record = Some(hero);
        let records = self.u32()?;
        if records > 100_000 {
            return Err(format!("official save part4 records are {records}"));
        }
        for _ in 0..records {
            let record = self.part1_record(version)?;
            self.party_records.push(record);
        }
        self.u8()?;
        self.u8()?;
        let values = self.u32()?;
        if values > 1_000_000 {
            return Err(format!("official save part4 values are {values}"));
        }
        let mut list = Vec::with_capacity((values as usize).min(1024));
        for _ in 0..values {
            list.push(self.s32()?);
        }
        self.part4_values = list;
        if version >= 0x8A {
            let wide = self.u32()?;
            if wide > 1_000_000 {
                return Err(format!("official save part4 wide values are {wide}"));
            }
            for _ in 0..wide {
                if self.offset + 8 > self.plain.len() {
                    return Err(format!("official save ended at {}", self.offset));
                }
                self.offset += 8;
            }
        }
        Ok(())
    }

    fn part5(&mut self, version: i32) -> Result<(), String> {
        let count = self.u16()?;
        if count & 0x8000 != 0 {
            return Ok(());
        }
        if count > 10_000 {
            return Err(format!("official save part5 count is {count}"));
        }
        for _ in 0..count {
            self.part5_record(version)?;
        }
        Ok(())
    }

    fn part5_record(&mut self, version: i32) -> Result<(), String> {
        let slot = self.s32()?;
        let erasing = self.u8()? != 0;
        let erased = self.u8()? != 0;
        let anchor = self.u16()?;
        let is_text = self.u8()? != 0;
        self.u8()?;
        let picture = self.mem(2)?;
        let x = self.s32()?;
        let y = self.s32()?;
        let division_width = self.s32()?;
        let division_height = self.s32()?;
        let pattern = self.s32()?;
        let opacity = self.s32()?;
        let mut extra = Vec::new();
        let mut words = |cursor: &mut Self, count: usize| -> Result<(), String> {
            for _ in 0..count {
                extra.push(cursor.s32()?);
            }
            Ok(())
        };
        words(self, 12)?;
        if version >= 0x69 {
            words(self, 18)?;
        }
        if version >= 0x6B {
            self.u8()?;
        }
        if version >= 0x72 {
            self.u8()?;
            self.u8()?;
            words(self, 8)?;
        }
        if version >= 0x73 {
            words(self, 4)?;
            if version >= 0x74 {
                words(self, 5)?;
            }
            if version >= 0x75 {
                words(self, 6)?;
            }
            words(self, 6)?;
        }
        if version >= 0x76 {
            words(self, 3)?;
        }
        if version >= 0x81 {
            words(self, 21)?;
            if version >= 0x87 {
                words(self, 5)?;
            }
            if version >= 0x89 {
                let groups = self.u32()?;
                if groups > 100_000 {
                    return Err(format!("official save part5 groups are {groups}"));
                }
                for _ in 0..groups {
                    let inner = self.u32()?;
                    if inner > 100_000 {
                        return Err(format!("official save part5 inner is {inner}"));
                    }
                    words(self, inner as usize)?;
                }
                words(self, 7)?;
            }
        }
        // Erased records stay in the file for delayed commands; a load
        // does not bring them back.
        if !picture.is_empty() && !erased && !erasing {
            let word = |index: usize, fallback: i32| extra.get(index).copied().unwrap_or(fallback);
            // Colour words are start then target, stored on the
            // (percent - 100) * 2.55 scale; the target is what shows.
            let colour = |index: usize| {
                ((f64::from(word(index, 0)) / 2.55) + 100.5) as i32
            };
            self.part5_pictures.push(SavedPicture {
                slot,
                file_name: picture,
                x,
                y,
                division_width,
                division_height,
                pattern,
                opacity,
                is_text,
                zoom_x: word(3, 100).max(0),
                zoom_y: word(4, 100).max(0),
                angle_tenths: word(5, 0),
                colour: (
                    colour(9).clamp(0, 200),
                    colour(10).clamp(0, 200),
                    colour(11).clamp(0, 200),
                ),
                blend_mode: if (0..=3).contains(&word(0, 0)) {
                    word(0, 0)
                } else {
                    0
                },
                anchor: if (0..=6).contains(&anchor) { anchor } else { 0 },
                // Shift target sits in the effect run the 0x69 gate adds.
                shift_x: if version >= 0x69 { word(16, 0) } else { 0 },
                shift_y: if version >= 0x69 { word(17, 0) } else { 0 },
                extra_words: extra,
            });
        }
        Ok(())
    }

    fn variable_database(&mut self) -> Result<(), String> {
        self.u8()?;
        let types = self.u32()?;
        if types > 100_000 {
            return Err(format!("official save type count is {types}"));
        }
        for _ in 0..types {
            self.variable_type()?;
        }
        Ok(())
    }

    fn variable_type(&mut self) -> Result<(), String> {
        let mut fields = self.s32()?;
        if fields <= -1 {
            if fields <= -2 {
                self.s32()?;
            }
            fields = self.s32()?;
        }
        let mut config = Vec::new();
        if fields > 0 {
            if fields > 10_000 {
                return Err(format!("official save field count is {fields}"));
            }
            for _ in 0..fields {
                config.push(self.u32()?);
            }
        }
        let rows = self.u32()?;
        if rows > 1_000_000 {
            return Err(format!("official save rows are {rows}"));
        }
        let numbers = config.iter().filter(|value| **value < 2000).count();
        let strings = config.iter().filter(|value| **value >= 2000).count();
        self.user_rows.push(Vec::new());
        let type_index = self.user_rows.len() - 1;
        for _ in 0..rows {
            let mut nums = Vec::with_capacity(numbers);
            for _ in 0..numbers {
                nums.push(self.s32()?);
            }
            let mut texts = Vec::with_capacity(strings);
            for _ in 0..strings {
                texts.push(self.mem(4)?);
            }
            self.user_rows[type_index].push(SavedDatabaseRow {
                numbers: nums,
                strings: texts,
            });
        }
        Ok(())
    }

    fn part7(&mut self) -> Result<(), String> {
        let flag = self.u8()?;
        if flag != 1 {
            return Ok(());
        }
        let count = self.u32()?;
        if count > 1_000_000 {
            return Err(format!("official save part7 count is {count}"));
        }
        for _ in 0..count {
            let kind = self.u8()?;
            if kind < 0xFA {
                self.u8()?;
            } else {
                self.u32()?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Builder {
        out: Vec<u8>,
        normal_width: i32,
    }

    impl Builder {
        fn u8(&mut self, value: i32) {
            self.out.push(value as u8);
        }
        fn u16(&mut self, value: i32) {
            self.u8(value);
            self.u8(value >> 8);
        }
        fn u32(&mut self, value: i32) {
            self.u16(value);
            self.u16(value >> 16);
        }
        fn mem2(&mut self, text: &str) {
            let bytes = text.as_bytes();
            self.u16(bytes.len() as i32 + 1);
            self.out.extend_from_slice(bytes);
            self.u8(0);
        }
        fn mem4(&mut self, text: &str) {
            let bytes = text.as_bytes();
            self.u32(bytes.len() as i32 + 1);
            self.out.extend_from_slice(bytes);
            self.u8(0);
        }
        fn record(&mut self, id: i32, raw_x: i32, raw_y: i32, graphic: &str) {
            self.u32(id);
            self.u32(raw_x);
            self.u32(raw_y);
            self.u32(0);
            self.u8(0);
            self.u32(0);
            self.mem2(graphic);
            self.u16(200);
            self.u16(0);
            self.u16(6);
            self.u16(0);
            self.u8(0);
            self.u8(0);
            for _ in 0..2 {
                for _ in 0..6 {
                    self.u8(0);
                }
                self.u32(0);
            }
            for _ in 0..6 {
                self.u16(0);
            }
            for _ in 0..3 {
                self.u8(0);
            }
            self.u32(2);
            self.u32(7);
            self.u32(-3);
            self.u8(0);
            self.u8(0);
            for _ in 0..4 {
                self.u32(0);
            }
            self.u32(0);
            for _ in 0..3 {
                self.u32(0);
            }
            self.u16(1);
            self.mem2("self text");
            self.u32(0);
            self.u8(0);
            self.u32(0);
            self.u32(0);
            self.u32(0);
            self.u32(0);
        }
        fn part2(&mut self) {
            self.u8(0);
            self.u8(0);
            // Play time, system variable 0, tone offsets (-255, 0, 128).
            for index in 0..19 {
                self.u32(match index {
                    0 => 3661,
                    6 => 11,
                    15 => -255,
                    16 => 128,
                    _ => 0,
                });
            }
            for _ in 0..3 {
                self.u16(0);
            }
            self.u32(0);
            for _ in 0..3 {
                self.u16(0);
            }
            self.u32(18);
            for _ in 0..8 {
                self.u32(0);
            }
            self.u8(0);
            self.u16(0);
            self.u32(0);
            self.u32(0);
            for _ in 0..4 {
                self.u16(0);
            }
            for _ in 0..3 {
                self.u32(0);
            }
            self.u8(0);
            self.u32(0);
            self.u32(0);
            self.u32(0);
            self.u32(0);
            self.u32(0);
            self.u8(0);
            self.u32(2);
            self.mem4("Data/BGM/theme.ogg");
            self.mem4("Data/Picture/back.png");
            self.u32(0);
            for _ in 0..5 {
                self.u32(0);
            }
            for _ in 0..6 {
                self.u32(0);
            }
            self.u16(3);
            self.mem2("");
            self.mem2("");
            self.u32(0);
            self.u32(80);
            self.u32(70);
            self.u32(60);
            self.mem2("Data/BGS/rain.ogg");
            for _ in 0..3 {
                self.u32(0);
            }
            self.mem2("");
            for _ in 0..3 {
                self.u32(0);
            }
            self.mem2("");
            self.mem2("");
            self.u8(0);
            self.u8(0);
            self.mem2("");
            self.mem2("");
            self.mem2("");
            for _ in 0..5 {
                self.u32(0);
            }
            for _ in 0..4 {
                self.u32(0);
            }
            for _ in 0..4 {
                self.u32(0);
            }
            self.u8(0);
            self.u8(0);
            for _ in 0..28 {
                self.u32(0);
            }
            for _ in 0..4 {
                self.u32(0);
            }
            self.mem4("");
            self.u32(0);
        }
        fn build(mut self) -> Vec<u8> {
            for i in 0..0x15 {
                self.u8(i + 1);
            }
            self.mem2("Sample Game");
            self.u16(0x8C);
            self.u32(3);
            self.u32(0);
            self.u32(0);
            self.u32(2);
            self.u32(2);
            for i in 0..12 {
                self.u32(i);
            }
            self.mem4("");
            for _ in 0..31 {
                self.mem4("");
            }
            self.u32(0);
            self.u32(1);
            self.record(5, 6, 8, "Data/CharaChip/npc.png");
            for _ in 0..11 {
                self.u32(0);
            }
            self.u32(0);
            self.part2();
            self.u32(424242);
            self.u32(1);
            self.u32(1);
            self.u8(2);
            self.u32(5);
            self.u32(6);
            self.u32(2);
            self.u32(self.normal_width);
            for i in 0..self.normal_width {
                self.u32(if i == 4 { 42 } else { 0 });
            }
            self.u32(3);
            self.u32(1);
            self.u32(2);
            self.u32(3);
            self.u32(3);
            self.mem4("Heroine");
            self.mem4("");
            self.mem4("town");
            self.u32(2);
            self.u8(2);
            self.u32(7);
            self.u32(8);
            self.u8(0);
            self.u32(2);
            self.u8(1);
            self.mem4("self string");
            self.u8(0);
            self.record(-2, 10, 12, "Data/CharaChip/hero.png");
            self.u32(1);
            self.record(-3, 10, 14, "Data/CharaChip/ally.png");
            self.u8(0);
            self.u8(0);
            self.u32(3);
            self.u32(9);
            self.u32(8);
            self.u32(7);
            self.u32(0);
            self.u16(1);
            self.u32(90);
            self.u8(0);
            self.u8(0);
            self.u16(1);
            self.u8(0);
            self.u8(0);
            self.mem2("Data/Picture/stand.png");
            self.u32(100);
            self.u32(50);
            self.u32(2);
            self.u32(1);
            self.u32(1);
            self.u32(200);
            // Blend, frames, duration, zoom, angle, colour start/target.
            for value in [1, -1, 0, 150, 80, 450, 0, 0, 0, 255, -255, 128] {
                self.u32(value);
            }
            for index in 0..18 {
                self.u32(match index {
                    4 => 12,
                    5 => -4,
                    _ => 0,
                });
            }
            self.u8(0);
            self.u8(0);
            self.u8(0);
            for _ in 0..8 {
                self.u32(0);
            }
            for _ in 0..4 {
                self.u32(0);
            }
            for _ in 0..5 {
                self.u32(0);
            }
            for _ in 0..6 {
                self.u32(0);
            }
            for _ in 0..6 {
                self.u32(0);
            }
            for _ in 0..3 {
                self.u32(0);
            }
            for _ in 0..21 {
                self.u32(0);
            }
            for _ in 0..5 {
                self.u32(0);
            }
            self.u32(0);
            for _ in 0..7 {
                self.u32(0);
            }
            self.u8(0);
            self.u32(1);
            self.u32(2);
            self.u32(1000);
            self.u32(2000);
            self.u32(1);
            self.u32(99);
            self.mem4("cell");
            self.u8(0);
            self.u8(0);
            self.out
        }
    }

    fn sample() -> Vec<u8> {
        Builder { out: Vec::new(), normal_width: 800 }.build()
    }

    #[test]
    fn parses_every_section_of_a_complete_save() {
        let parsed = parse_partial(&sample()).unwrap();
        assert!(parsed.complete, "{:?}", parsed.errors);
        assert_eq!(parsed.map_id, Some(3));
        assert_eq!(parsed.normal_variables.get(&4), Some(&42));
        assert_eq!(parsed.normal_variables.get(&100_000), Some(&1));
        assert_eq!(parsed.normal_variables.get(&100_001), Some(&2));
        assert_eq!(parsed.normal_variables.get(&100_002), Some(&3));
        assert_eq!(parsed.system_variables.get(&0), Some(&11));
        assert_eq!(parsed.system_variables.get(&8), Some(&18));
        assert_eq!(parsed.system_variables.get(&29), Some(&3661));
        assert_eq!(parsed.system_variables.get(&37), Some(&3));
        assert_eq!(parsed.system_variables.get(&100), Some(&80));
        assert_eq!(parsed.system_variables.get(&102), Some(&60));
        assert_eq!(parsed.screen_tone, Some((0, 100, 150)));
        assert_eq!(parsed.random_state, Some(424242));
        assert_eq!(parsed.map_selves, vec![vec![vec![5, 6]]]);
        assert_eq!(parsed.common_self_ints, vec![vec![7, 8], vec![]]);
        assert_eq!(
            parsed.common_self_strings,
            vec![vec!["self string".to_string()], vec![]]
        );
        assert_eq!(parsed.map_characters[0].direction, 6);
        assert_eq!(parsed.map_characters[0].opacity, 200);
        assert_eq!(
            parsed.string_variables.get(&0).map(String::as_str),
            Some("Heroine")
        );
        assert_eq!(parsed.hero.as_ref().unwrap().tile_x(), 5);
        assert_eq!(parsed.party_characters.len(), 1);
        assert_eq!(parsed.pictures[0].slot, 90);
        assert_eq!(parsed.pictures[0].zoom_x, 150);
        assert_eq!(parsed.pictures[0].zoom_y, 80);
        assert_eq!(parsed.pictures[0].angle_tenths, 450);
        assert_eq!(parsed.pictures[0].colour, (200, 0, 150));
        assert_eq!(parsed.pictures[0].blend_mode, 1);
        assert_eq!(parsed.pictures[0].anchor, 1);
        assert_eq!(parsed.pictures[0].shift_x, 12);
        assert_eq!(parsed.pictures[0].shift_y, -4);
        assert_eq!(parsed.user_rows[0][0].numbers, vec![99]);
        assert_eq!(
            parsed.audio_paths(),
            vec!["Data/BGM/theme.ogg", "Data/BGS/rain.ogg"]
        );
    }

    #[test]
    fn normal_variables_accept_any_bank_width() {
        let plain = Builder { out: Vec::new(), normal_width: 1200 }.build();
        let parsed = parse_partial(&plain).unwrap();
        assert!(parsed.complete, "{:?}", parsed.errors);
        assert_eq!(parsed.normal_variables.get(&4), Some(&42));
    }

    #[test]
    fn truncated_tail_keeps_earlier_sections() {
        let plain = sample();
        let parsed = parse_partial(&plain[..plain.len() - 120]).unwrap();
        assert!(!parsed.complete);
        assert_eq!(parsed.map_id, Some(3));
        assert_eq!(parsed.normal_variables.get(&4), Some(&42));
        assert!(parsed.hero.is_some());
        assert!(parsed.pictures.is_empty());
    }

    #[test]
    fn encrypt_decrypt_round_trips() {
        let plain = sample();
        let cipher = encrypt(&plain);
        assert_ne!(cipher, plain);
        assert_eq!(decrypt(&cipher), plain);
    }
}
