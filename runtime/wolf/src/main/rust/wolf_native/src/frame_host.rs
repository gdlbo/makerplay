//! Frame-local interpreter host. Never locks the native loop while it is stepping.
use crate::input::InputState;
use crate::interpreter::Host;
use crate::picture::PictureSpec;
use crate::wolfformat::event_command::EventCommand;

/// Save/load work for the app, which owns the session being saved.
/// The host only records the request during the frame step.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SaveRequest {
    Save(i32),
    Load(i32),
    Selection,
    SaveFile(String),
}

/// One opcode 281 scroll request, in command order. `x`/`y` are the raw
/// MoveScreen operands; the session converts tile units to pixels.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ScrollCommand {
    pub op: i32,
    pub x: i32,
    pub y: i32,
    pub pixel_units: bool,
}

pub enum PictureOp {
    /// Slot range, fade-out frames (params[2]), delay frames (params[3]).
    Erase(i32,i32,i32,i32),
    ResetEffects(i32,i32),
    Update(PictureSpec),
    Move(PictureSpec),
    Effect(EventCommand),
}

/// One character as 124 queries and 290 effects see it this frame.
/// Keyed in the host by target: -2 hero, >= 0 map event id.
#[derive(Debug, Clone, Default)]
pub struct CharacterSnapshot {
    pub pixel_x: i32,
    pub pixel_y: i32,
    /// Numpad direction (2/4/6/8).
    pub direction: i32,
    pub opacity: i32,
    pub moving: bool,
    pub active_page: i32,
    pub run_condition: i32,
    pub range_x: i32,
    pub range_y: i32,
    pub pattern: i32,
    /// Active page shadow graphic id (124 field 8); 0 for hero/party.
    pub shadow: i32,
    /// Direction lock: a pixel shift must not turn the character.
    pub fixed_direction: bool,
    /// Jump height above the ground in pixels (124 character field 4).
    pub height_px: i32,
}

/// One map-shake request: the 280 packed-flags form or the 290
/// map-effect per-axis pixel amplitudes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShakeCommand {
    Packed { flags: i32, duration: i32 },
    Amplitude { dx: i32, dy: i32, duration: i32 },
}

/// Tile grids a 124 position query reads, shared across frames until
/// the map changes.
#[derive(Debug, Clone, Default)]
pub struct MapSnapshot {
    pub tile_size: i32,
    pub width: i32,
    pub height: i32,
    /// Camera top-left in map pixels, for screen coordinates.
    pub camera: (i32, i32),
    pub screen: (i32, i32),
    /// Per-layer tag grids, row-major.
    pub layer_tags: std::sync::Arc<Vec<Vec<i32>>>,
    pub upper_tags: std::sync::Arc<Vec<i32>>,
    /// Per-layer editor chip numbers, row-major.
    pub layer_chips: std::sync::Arc<Vec<Vec<i32>>>,
    pub upper_chips: std::sync::Arc<Vec<i32>>,
    pub passable: std::sync::Arc<Vec<bool>>,
    /// Tile -> event id standing there (smallest id wins).
    pub event_at: std::collections::HashMap<(i32, i32), i32>,
    /// Tileset id in effect (map's own or the 241 override).
    pub tileset_id: i32,
    /// Map events on the current map.
    pub event_count: i32,
}

impl MapSnapshot {
    fn cell<T: Copy>(&self, grid: &[T], x: i32, y: i32) -> Option<T> {
        if x < 0 || y < 0 || x >= self.width || y >= self.height {
            return None;
        }
        grid.get((y * self.width + x) as usize).copied()
    }
}

/// A 290 character effect for the app to apply after the frame step.
/// The host snapshot is updated immediately, so a 124 later in the
/// same frame already sees the shift/opacity.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CharacterOp {
    Shift { target: i32, dx: i32, dy: i32 },
    Opacity { target: i32, value: i32 },
    Shake { target: i32, duration: i32, dx: i32, dy: i32 },
    /// Flicker/auto-flash (types 2/3: rgb diff over duration frames;
    /// all-zero rgb or zero duration stops it) and the newer animation
    /// toggles (11/12: value is the on/off the script set).
    Toggle { target: i32, kind: i32, value: i32, rgb: [i32; 3], duration: i32 },
    Flash { target: i32, duration: i32, rgb: [i32; 3] },
    /// 130 event move within the current map, in pixels.
    Teleport { target: i32, pixel_x: i32, pixel_y: i32 },
    /// 130 event move to another map; parked until that map loads.
    CrossMapTeleport { target: i32, map_id: i32, tile_x: i32, tile_y: i32 },
}

#[derive(Default)]
pub struct LoopHost {
    pub message: Option<String>,
    pub pictures: Vec<PictureSpec>,
    pub pictures_changed: bool,
    pub error: Option<String>,
    pub teleports: usize,
    key: i32,
    cursor: Option<(i32, i32)>,
    pub map_transform: Option<[i32;4]>,
    pub scroll_commands: Vec<ScrollCommand>,
    pub save_root: Option<std::path::PathBuf>,
    pub empty_auto_inputs: u64,
    pub sound_commands: Vec<EventCommand>,
    pub picture_ops: Vec<PictureOp>,
    pub shake_commands: Vec<ShakeCommand>,
    pub screen_effect_commands: Vec<EventCommand>,
    pub deployment_root: Option<std::path::PathBuf>,
    pub no_target_routes: u64,
    /// Opcode-201 routes queued this frame: target, route, calling event.
    pub route_requests: Vec<(
        crate::move_route::RouteTarget,
        crate::wolfformat::event_command::MoveRoute,
        Option<i32>,
    )>,
    /// Whether every command route had finished at frame start (202).
    pub move_finished: bool,
    pub current_map_event: Option<i32>,
    pub bounds: Vec<(i32, i32, i32, i32, i32)>,
    pub key_consumed: bool,
    /// Basic inputs banned by 126 for key polling, by key id.
    pub banned_keys: Vec<i32>,
    /// Basic inputs banned by 126 for hero movement only (mode 1:
    /// movement NO, key input OK), by key id.
    pub movement_banned_keys: Vec<i32>,
    /// Host-checking mode: record unsupported operations and keep running
    /// instead of failing the frame. The app leaves this off, so a gap in
    /// the native host stays loud there; tools/wolf-headless turns it on
    /// to see how far a game gets and what it hit on the way.
    pub collect_unsupported: bool,
    pub unsupported_ops: Vec<String>,
    /// Virtual key synthesised by 125 during this frame step.
    pub auto_key: i32,
    /// Queued answer for the next 122 user-input form.
    pub text_input: Option<String>,
    /// Characters by 124/290 target (-2 hero, >= 0 event id).
    pub characters: std::collections::HashMap<i32, CharacterSnapshot>,
    pub map_snapshot: Option<MapSnapshot>,
    pub character_ops: Vec<CharacterOp>,
    /// Held keyboard codes (100 + DirectInput scancode).
    pub held_keyboard: Vec<i32>,
    /// Picture specs at frame start, for 124 picture queries.
    pub picture_query_specs: Vec<PictureSpec>,
    /// Current map id for 124 "other" queries, -1 when unknown.
    pub map_id: i32,
    /// 270 party commands for the app to apply after the step.
    pub party_commands: Vec<EventCommand>,
    pub save_requests: Vec<SaveRequest>,
    /// 240/241/242 chip commands for the app to apply after the step.
    pub chip_commands: Vec<EventCommand>,
    /// 1000 ProFeature commands seen this frame, for diagnostics.
    /// File subcommands are applied here; the rest queue below.
    pub pro_commands: Vec<EventCommand>,
    /// ProFeature 4 screenshot save paths for the app, which owns the
    /// presented frame.
    pub pro_screenshots: Vec<String>,
    /// ProFeature 6 restart launch arguments, when issued.
    pub pro_restart: Option<String>,
    /// ProFeature 9 vibration requests: (power 0-1000, time ms).
    pub pro_vibration: Vec<(i32, i32)>,
    /// Capture revision for <SCREENSHOT>/<MAP_SCREENSHOT> shows; the app
    /// seeds and reads it back so a re-show recaptures but a per-frame
    /// picture sync does not.
    pub capture_revision: u64,
    pub stop_non_picture: Option<bool>,
    pub move_during_event: Option<bool>,
    /// Opcode 174 issued this frame: the app resets to the title.
    pub return_to_title: bool,
    /// Opcode 175 issued this frame: the app stops the game.
    pub end_game: bool,
    pub map_event_calls: Vec<(i32, bool)>,
    /// 124 BGM/BGS state seeded from the mixer: (row, position ms,
    /// duration ms); `None` is silence (row -1).
    pub bgm_state: Option<(i32, i32, i32)>,
    pub bgs_state: Option<(i32, i32, i32)>,
    /// 124 map zoom seeded from the transform: (centre x, centre y,
    /// percent); a zero percent reads as the neutral 100.
    pub map_zoom: [i32; 3],
    /// Cursor movement since the previous frame, in game pixels.
    pub mouse_delta: (i32, i32),
    /// Database field layout for packed database fields read out of
    /// a save (member names/faces on the save screen); seeded by the
    /// app from the live database.
    pub db_positions: Option<std::sync::Arc<Vec<(usize, Vec<Vec<u32>>)>>>,
    /// Parsed MakerPlay snapshots by path, shared across frames: the
    /// save screen reads many fields per slot and a snapshot can be
    /// close to a megabyte of pictures and database rows.
    pub snapshot_cache: SnapshotCache,
}

/// Snapshot cache shared between the app and its frame hosts:
/// path -> (length, modified, parsed snapshot).
pub type SnapshotCache = std::sync::Arc<
    std::sync::Mutex<
        std::collections::HashMap<
            std::path::PathBuf,
            (
                u64,
                Option<std::time::SystemTime>,
                std::sync::Arc<crate::save_snapshot::Snapshot>,
            ),
        >,
    >,
>;

/// Basic-input mask bits (125/126 byte 0): confirm, cancel, sub, then
/// down/left/right/up in the high nibble. Same table as the Kotlin host.
const BASIC_INPUT_BITS: [(i32, i32); 7] = [
    (0x01, 10), // confirm
    (0x02, 11), // cancel
    (0x04, 7),  // sub/shift
    (0x10, 2),  // down
    (0x20, 4),  // left
    (0x40, 6),  // right
    (0x80, 8),  // up
];

/// A script-supplied file name as a safe save-relative path: the
/// `Save/`/`Data/` prefixes scripts write are stripped, and anything
/// escaping the folder (absolute, drive, `..`, empty parts) is
/// refused. Shared by the 122 file operations.
fn save_rel_path(name: &str) -> Option<String> {
    let rel = name.trim().trim_start_matches('/').replace('\\', "/");
    // The save folder itself, for a directory listing.
    if matches!(rel.trim_end_matches('/'), "Save" | "Data/Save") {
        return Some(String::new());
    }
    let rel = rel.strip_prefix("Save/").unwrap_or(&rel);
    let rel = rel.strip_prefix("Data/").unwrap_or(rel);
    let rel = rel.strip_prefix("Save/").unwrap_or(rel);
    if rel.is_empty()
        || rel.split('/').any(|part| part.is_empty() || part == "." || part == ".." || part.contains(':'))
    {
        return None;
    }
    Some(rel.to_string())
}

/// Shipped `BasicData/*.dat` databases are never script file targets.
fn is_protected_basic_data(rel: &str) -> bool {
    let lower = rel.to_ascii_lowercase();
    lower.starts_with("basicdata/") && lower.ends_with(".dat")
}

/// Slot number behind a `SaveDataNN.sav` name, when it has one.
pub fn save_data_slot(name: &str) -> Option<i32> {
    let base = name.replace('\\', "/");
    let base = base.rsplit('/').next().unwrap_or(&base);
    let digits = base
        .strip_prefix("SaveData")
        .or_else(|| base.strip_prefix("savedata"))?
        .trim_end_matches(".sav")
        .trim_end_matches(".SAV");
    if digits.is_empty() || !digits.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// A ProFeature path as a safe deployment-relative path, or `None`
/// when it escapes the game folder (absolute, drive, `..`, empty).
pub fn pro_safe_rel(name: &str) -> Option<String> {
    let rel = name.trim().replace('\\', "/");
    let rel = rel.trim_start_matches('/');
    if rel.is_empty() || rel.contains(':') || rel.contains('\0') {
        return None;
    }
    if rel
        .split('/')
        .any(|part| part.is_empty() || part == "." || part == "..")
    {
        return None;
    }
    Some(rel.to_string())
}

/// Writable mirrors of a safe ProFeature path; see `pro_create_folder`.
pub fn pro_write_targets(
    deployment_root: Option<&std::path::Path>,
    save_root: Option<&std::path::Path>,
    rel: &str,
) -> Vec<std::path::PathBuf> {
    let mut targets = Vec::new();
    if let Some(root) = deployment_root {
        targets.push(root.join(rel));
    }
    if let Some(root) = save_root {
        // The save root stands in for `Data/Save`, so both prefixes go.
        let stripped = if rel.len() >= 5 && rel[..5].eq_ignore_ascii_case("Data/") {
            &rel[5..]
        } else {
            rel
        };
        let stripped = if stripped.len() >= 5 && stripped[..5].eq_ignore_ascii_case("Save/") {
            &stripped[5..]
        } else {
            stripped
        };
        if !stripped.is_empty() {
            targets.push(root.join(stripped));
        }
    }
    targets
}

impl LoopHost {
    /// A MakerPlay snapshot or a shipped official save for this slot.
    pub fn slot_exists(&self, slot: i32) -> bool {
        if let Some(root) = &self.save_root {
            if crate::save_snapshot::slot_path(root, slot).is_file() {
                return true;
            }
        }
        if let Some(root) = &self.deployment_root {
            return crate::official_save::slot_candidates(slot)
                .iter()
                .any(|candidate| {
                    crate::deployment_files::file_exists(root, candidate).unwrap_or(false)
                });
        }
        false
    }

    /// Shipped official save behind a named field, if the game has one.
    fn official_named_save(
        &self,
        name: &str,
    ) -> Option<crate::official_save::PartialSave> {
        let root = self.deployment_root.as_ref()?;
        let normalized = crate::named_numbers::normalize_name(name).ok()?;
        for candidate in [
            normalized.clone(),
            format!("Data/{normalized}"),
            normalized.strip_prefix("Save/").unwrap_or(&normalized).to_string(),
        ] {
            if let Some(bytes) = crate::deployment_files::read_file(root, &candidate) {
                return crate::official_save::parse_partial(
                    &crate::official_save::decrypt(&bytes),
                )
                .ok();
            }
        }
        None
    }

    /// MakerPlay snapshot behind a save-file name: a numbered slot,
    /// the system file (slot 0), or a named save file.
    fn snapshot_for(
        &self,
        name: &str,
    ) -> Option<std::sync::Arc<crate::save_snapshot::Snapshot>> {
        let root = self.save_root.as_ref()?;
        let (path, slot) = if let Some(slot) = save_data_slot(name) {
            (crate::save_snapshot::slot_path(root, slot), Some(slot))
        } else if crate::named_numbers::normalize_name(name)
            .is_ok_and(|normalized| normalized.eq_ignore_ascii_case("Save/System.sav"))
        {
            (crate::save_snapshot::slot_path(root, 0), Some(0))
        } else {
            (crate::save_snapshot::named_path(root, name)?, None)
        };
        let metadata = std::fs::metadata(&path).ok()?;
        let stamp = (metadata.len(), metadata.modified().ok());
        if let Ok(cache) = self.snapshot_cache.lock() {
            if let Some((len, modified, snapshot)) = cache.get(&path) {
                if (*len, *modified) == stamp {
                    return Some(snapshot.clone());
                }
            }
        }
        let snapshot = match slot {
            Some(slot) => crate::save_snapshot::read_slot(root, slot).ok()?,
            None => crate::save_snapshot::read_named(root, name).ok()?,
        }?;
        let snapshot = std::sync::Arc::new(snapshot);
        if let Ok(mut cache) = self.snapshot_cache.lock() {
            cache.insert(path, (stamp.0, stamp.1, snapshot.clone()));
        }
        Some(snapshot)
    }

    /// Packed database field out of snapshot rows: bank, type, entry
    /// and field are packed decimally above 1,000,000,000 (user),
    /// 1,100,000,000 (changeable) and 1,300,000,000 (system).
    fn db_field<T>(
        &self,
        field: i32,
        rows: impl Fn(usize, usize, usize) -> Option<T>,
        string: bool,
    ) -> Option<T> {
        let (bank, rest) = match field {
            1_000_000_000..1_100_000_000 => (2usize, field - 1_000_000_000),
            1_100_000_000..1_200_000_000 => (0usize, field - 1_100_000_000),
            1_300_000_000..1_400_000_000 => (1usize, field - 1_300_000_000),
            _ => return None,
        };
        let type_index = (rest / 1_000_000) as usize;
        let entry = ((rest / 100) % 10_000) as usize;
        let field_index = (rest % 100) as usize;
        let positions = self.db_positions.as_ref()?;
        let position = *positions
            .iter()
            .find(|(index, _)| *index == bank)?
            .1
            .get(type_index)?
            .get(field_index)?;
        let slot = if string {
            position.checked_sub(crate::wolfformat::STRING_START)? as usize
        } else {
            if !(crate::wolfformat::INT_START..crate::wolfformat::STRING_START)
                .contains(&position)
            {
                return None;
            }
            (position - crate::wolfformat::INT_START) as usize
        };
        let _ = entry;
        rows(bank, type_index, slot)
    }

    fn snapshot_number(
        &self,
        snapshot: &crate::save_snapshot::Snapshot,
        field: i32,
    ) -> Option<i32> {
        use crate::interpreter::refs::{decode_variable_ref, sys_var_key};
        match field {
            // Sys24 in a save file is the occupied flag the basic
            // system's save/load screen gates on; the engine writes
            // it as 1 into every save it makes.
            9_000_024 => Some(1),
            9_000_000..=9_000_999 => {
                snapshot.variables.get(&sys_var_key(field - 9_000_000)).copied()
            }
            2_000_000..=2_999_999 => snapshot.variables.get(&(field - 2_000_000)).copied(),
            1_600_000..=1_699_999 => {
                snapshot.variables.get(&decode_variable_ref(field)).copied()
            }
            1_000_000_000.. => self.db_field(
                field,
                |bank, type_index, slot| {
                    let entry = ((field % 1_000_000) / 100) as usize;
                    snapshot
                        .database_rows
                        .iter()
                        .find(|(index, _)| *index == bank)?
                        .1
                        .get(type_index)?
                        .get(entry)?
                        .numbers
                        .get(slot)
                        .copied()
                },
                false,
            ),
            _ => None,
        }
    }

    fn snapshot_string(
        &self,
        snapshot: &crate::save_snapshot::Snapshot,
        field: i32,
    ) -> Option<String> {
        use crate::interpreter::refs::decode_string_ref;
        match field {
            3_000_000..=3_999_999 => snapshot.strings.get(&(field - 3_000_000)).cloned(),
            1_600_000..=1_699_999 => {
                snapshot.strings.get(&decode_string_ref(field)).cloned()
            }
            1_000_000_000.. => self.db_field(
                field,
                |bank, type_index, slot| {
                    let entry = ((field % 1_000_000) / 100) as usize;
                    snapshot
                        .database_rows
                        .iter()
                        .find(|(index, _)| *index == bank)?
                        .1
                        .get(type_index)?
                        .get(entry)?
                        .strings
                        .get(slot)
                        .cloned()
                },
                true,
            ),
            _ => None,
        }
    }

    fn official_number(
        &self,
        parsed: &crate::official_save::PartialSave,
        field: i32,
    ) -> Option<i32> {
        match field {
            9_000_024 => Some(1),
            9_000_000..=9_000_999 => {
                parsed.system_variables.get(&(field - 9_000_000)).copied()
            }
            2_000_000..=2_999_999 => {
                parsed.normal_variables.get(&(field - 2_000_000)).copied()
            }
            // An official save carries only the changeable database.
            1_100_000_000..1_200_000_000 => self.db_field(
                field,
                |_, type_index, slot| {
                    let entry = ((field % 1_000_000) / 100) as usize;
                    parsed
                        .user_rows
                        .get(type_index)?
                        .get(entry)?
                        .numbers
                        .get(slot)
                        .copied()
                },
                false,
            ),
            _ => None,
        }
    }

    fn official_string(
        &self,
        parsed: &crate::official_save::PartialSave,
        field: i32,
    ) -> Option<String> {
        match field {
            3_000_000..=3_999_999 => {
                parsed.string_variables.get(&(field - 3_000_000)).cloned()
            }
            1_100_000_000..1_200_000_000 => self.db_field(
                field,
                |_, type_index, slot| {
                    let entry = ((field % 1_000_000) / 100) as usize;
                    parsed
                        .user_rows
                        .get(type_index)?
                        .get(entry)?
                        .strings
                        .get(slot)
                        .cloned()
                },
                true,
            ),
            _ => None,
        }
    }

    /// Writable mirrors of a ProFeature path: the deployment folder
    /// (where the game reads `Data/...` back) and the save root (where
    /// writes survive a read-only deployment), like `<<DEL_FILE>>`.
    fn pro_write_targets(&self, rel: &str) -> Vec<std::path::PathBuf> {
        pro_write_targets(self.deployment_root.as_deref(), self.save_root.as_deref(), rel)
    }

    fn pro_create_folder(&mut self, name: &str) {
        let Some(rel) = pro_safe_rel(name) else {
            self.unsupported(&format!(
                "ProFeature subcommand 1 (create folder) path {name:?}"
            ));
            return;
        };
        let mut done = false;
        for target in self.pro_write_targets(&rel) {
            done |= std::fs::create_dir_all(&target).is_ok();
        }
        if !done {
            self.unsupported(&format!(
                "ProFeature subcommand 1 (create folder) path {name:?}"
            ));
        }
    }

    fn pro_copy_file(&mut self, from: &str, to: &str) {
        let (Some(source_rel), Some(dest_rel)) = (pro_safe_rel(from), pro_safe_rel(to))
        else {
            self.unsupported(&format!(
                "ProFeature subcommand 2 (copy file) {from:?} -> {to:?}"
            ));
            return;
        };
        let bytes = self
            .deployment_root
            .as_ref()
            .and_then(|root| crate::deployment_files::read_file(root, &source_rel))
            .or_else(|| {
                self.pro_write_targets(&source_rel)
                    .iter()
                    .find_map(|path| std::fs::read(path).ok())
            });
        let Some(bytes) = bytes else {
            self.unsupported(&format!(
                "ProFeature subcommand 2 (copy file) missing source {from:?}"
            ));
            return;
        };
        let mut done = false;
        for target in self.pro_write_targets(&dest_rel) {
            if let Some(parent) = target.parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            done |= std::fs::write(&target, &bytes).is_ok();
        }
        if !done {
            self.unsupported(&format!(
                "ProFeature subcommand 2 (copy file) {from:?} -> {to:?}"
            ));
        }
    }

    fn pro_delete_file(&mut self, name: &str) {
        let Some(rel) = pro_safe_rel(name) else {
            self.unsupported(&format!(
                "ProFeature subcommand 3 (delete file) path {name:?}"
            ));
            return;
        };
        // The editor forbids deleting inside `Data/`; saves live outside.
        if rel.len() >= 5 && rel[..5].eq_ignore_ascii_case("Data/") {
            self.unsupported(&format!(
                "ProFeature subcommand 3 (delete file) path {name:?}"
            ));
            return;
        }
        for target in self.pro_write_targets(&rel) {
            let _ = std::fs::remove_file(target);
        }
        if let Some(slot) = save_data_slot(name) {
            if let Some(root) = &self.save_root {
                let _ = std::fs::remove_file(crate::save_snapshot::slot_path(root, slot));
            }
        }
        if let Some(root) = &self.save_root {
            crate::named_numbers::clear(root, name);
        }
    }

    fn unsupported(&mut self, operation: &str) {
        if self.collect_unsupported {
            let operation = operation.to_string();
            if !self.unsupported_ops.contains(&operation) {
                self.unsupported_ops.push(operation);
            }
        } else if self.error.is_none() {
            self.error = Some(format!("native host does not implement {operation}"));
        }
    }
    pub fn from_input(input: &InputState) -> Self {
        Self {
            key: input.poll_key(),
            cursor: input.cursor(),
            held_keyboard: input.held_keyboard().to_vec(),
            map_id: -1,
            move_finished: true,
            mouse_delta: input.cursor_delta(),
            ..Self::default()
        }
    }

    /// Resolves a 124/290 target to a snapshot key: -1 is the calling
    /// event, -2 the hero, >= 0 an event id. Party targets (-3..-7)
    /// have no snapshot in this host.
    fn character_key(&self, target: i32) -> Option<i32> {
        match target {
            -2 => Some(-2),
            -1 => self.current_map_event,
            // Party members: -3 is the first follower, down to -7.
            -7..=-3 => Some(target),
            id if id >= 0 => Some(id),
            _ => None,
        }
    }

    /// 290 character form: [options, duration, target, range, v1, v2, v3].
    /// Types: 0 flash, 1 shake, 2 flicker switch, 3 auto-flash switch,
    /// 4 opacity, 5 forced sprite cell, 6 height offset, 7 position
    /// shift in pixels (applied at once; scripts re-issue it every
    /// frame with velocity values), 8 force walk animation, 9
    /// direction, 10 step animation, 11/12 animation toggles and
    /// 13-19 through/above/speed/frequency/animation speed/step
    /// width/standing pattern. Shift/opacity update the snapshot
    /// immediately.
    fn character_effect(&mut self, command: &EventCommand) {
        let p = &command.params;
        let kind = (p.first().copied().unwrap_or(0) >> 4) & 0xFF;
        let duration = p.get(1).copied().unwrap_or(0);
        let target = p.get(2).copied().unwrap_or(0);
        let value = |index: usize| p.get(index).copied().unwrap_or(0);
        let Some(key) = self.character_key(target) else {
            // A calling-event effect outside a map event has no sprite
            // to move; party targets have no snapshot in this host.
            if target == -1 {
                self.no_target_routes += 1;
            } else {
                self.unsupported(&format!("character effect target {target} params={p:?}"));
            }
            return;
        };
        match kind {
            0 => self.character_ops.push(CharacterOp::Flash {
                target: key,
                duration,
                rgb: [value(4), value(5), value(6)],
            }),
            1 => self.character_ops.push(CharacterOp::Shake {
                target: key,
                duration,
                dx: value(4),
                dy: value(5),
            }),
            2 | 3 | 5 | 6 | 8 | 9 | 10 | 11 | 12 | 13 | 14 | 15 | 16 | 17 | 18 | 19 => self.character_ops.push(CharacterOp::Toggle {
                target: key,
                kind,
                value: value(4),
                rgb: [value(4), value(5), value(6)],
                duration,
            }),
            4 => {
                let opacity = value(4).clamp(0, 255);
                if let Some(character) = self.characters.get_mut(&key) {
                    character.opacity = opacity;
                }
                self.character_ops.push(CharacterOp::Opacity { target: key, value: opacity });
            }
            7 => {
                let (dx, dy) = (value(4), value(5));
                let bounds = self.map_snapshot.as_ref().map(|map| {
                    (
                        (map.width - 1).max(0) * map.tile_size.max(1),
                        (map.height - 1).max(0) * map.tile_size.max(1),
                    )
                });
                if let Some(character) = self.characters.get_mut(&key) {
                    character.pixel_x += dx;
                    character.pixel_y += dy;
                    if let Some((max_x, max_y)) = bounds {
                        character.pixel_x = character.pixel_x.clamp(0, max_x);
                        character.pixel_y = character.pixel_y.clamp(0, max_y);
                    }
                    character.moving = dx != 0 || dy != 0;
                    if !character.fixed_direction {
                        if dx < 0 {
                            character.direction = 4;
                        } else if dx > 0 {
                            character.direction = 6;
                        }
                    }
                }
                self.character_ops.push(CharacterOp::Shift { target: key, dx, dy });
            }
            _ => self.unsupported(&format!("character effect type {kind} params={p:?}")),
        }
    }
}

impl Host for LoopHost {
    fn on_message(&mut self, text: &str) { self.message = Some(text.into()); }
    fn on_stop_non_picture(&mut self, stopped: bool) {
        self.stop_non_picture = Some(stopped);
    }
    fn on_move_during_event(&mut self, enabled: bool) {
        self.move_during_event = Some(enabled);
    }
    fn on_call_map_event(&mut self, event_id: i32, reserve: bool) -> bool {
        self.map_event_calls.push((event_id, reserve));
        true
    }
    fn on_picture(&mut self, command: &EventCommand) {
        let slot = command.params.get(1).copied().unwrap_or(0);
        let option = command.params.first().copied().unwrap_or(0);
        let process = option & 0xF;
        if process==2 || process==3 {
            let endpoint=if option&0x01000000!=0 {
                command.params.get(if process==2 {5}else{2}).copied().unwrap_or(slot)
            } else {slot};
            let (from,to)=(slot.min(endpoint),slot.max(endpoint));
            if process==2 {
                let duration = command.params.get(2).copied().unwrap_or(0).clamp(0, 10_000);
                let delay = command.params.get(3).copied().unwrap_or(0).clamp(0, 10_000);
                self.picture_ops.push(PictureOp::Erase(from,to,duration,delay));
                self.pictures.push(PictureSpec::new(slot,String::new(),0,0,option));
            } else {self.picture_ops.push(PictureOp::ResetEffects(from,to));}
            return;
        }
        // Picture type (bits 4..6): 0 file, 1 file-from-string, 2 text,
        // 3 window file, 4 window-from-string. Window types carry their
        // pixel box in the division operands whatever its size; the
        // >64 heuristic in from_params alone missed small windows and
        // divided them into 1px cells.
        let picture_type = (option >> 4) & 0x7;
        let apply_window_type = |spec: &mut PictureSpec| {
            if picture_type == 3 || picture_type == 4 {
                let width = command.params.get(3).copied().unwrap_or(0);
                let height = command.params.get(4).copied().unwrap_or(0);
                if width > 0 && height > 0 {
                    spec.window_size = Some((width.clamp(1, 8192), height.clamp(1, 8192)));
                }
                spec.display_type = 4;
                spec.columns = 1;
                spec.rows = 1;
            }
        };
        if process==1 {
            // Move carries the same opacity/zoom/angle/anchor/blend fields
            // as show; the app merges it into the shown picture.
            let mut spec = PictureSpec::from_params(&command.params, String::new());
            apply_window_type(&mut spec);
            self.picture_ops.push(PictureOp::Move(spec));
            return;
        }
        let mut name = command.strings.first().filter(|s| !s.trim().is_empty()).cloned().unwrap_or_default();
        if let Some(shape) = crate::picture::Shape::parse(&name) {
            // Built-in shape: params[3]/[4] are its size; the colour
            // correction params tint the white raster.
            let p = &command.params;
            let width = p.get(3).copied().unwrap_or(1).clamp(-4096, 4096);
            let height = p.get(4).copied().unwrap_or(1).clamp(-4096, 4096);
            name = format!("@shape:{}:{}:{}", shape.descriptor(), width, height);
        } else if name.eq_ignore_ascii_case("<SCREENSHOT>") {
            self.capture_revision += 1;
            name = format!("@screenshot:{}", self.capture_revision);
        } else if name.eq_ignore_ascii_case("<MAP_SCREENSHOT>") {
            self.capture_revision += 1;
            name = format!("@map-screenshot:{}", self.capture_revision);
        } else if let Some((left, top, right, bottom, path)) = crate::picture::parse_cut(&name) {
            name = format!("@cut:{left}:{top}:{right}:{bottom}:{path}");
        } else if (option >> 4) & 15 == 2 && !name.is_empty() {
            name=format!("@text:{}",name.as_bytes().iter().map(|byte|format!("{byte:02x}")).collect::<String>());
        }
        let mut spec = PictureSpec::from_params(&command.params, name);
        if spec.name.starts_with("@shape:") || spec.name.starts_with("@text:") {
            // Shape size / text raster is the picture itself; the size
            // operands are not a sheet division. Dividing a 40x10 gauge
            // by 40x10 left a single pixel.
            spec.columns = 1;
            spec.rows = 1;
            spec.display_type = 0;
            spec.window_size = None;
        } else {
            apply_window_type(&mut spec);
        }
        self.picture_ops.push(PictureOp::Update(spec.clone()));
        self.pictures.push(spec);
    }
    fn on_teleport(&mut self, _: i32, _: i32, _: i32) { self.teleports += 1; }
    fn on_event_teleport(&mut self, target: i32, map_id: i32, tile_x: i32, tile_y: i32) {
        let key = if target == -2 {
            self.current_map_event
        } else {
            Some(target)
        };
        let Some(key) = key else {
            self.no_target_routes += 1;
            return;
        };
        // Map 0 (like -1) names the current map in a 130 event move;
        // treating it as another map parks the NPC off-map for good.
        if map_id > 0 && map_id != self.map_id {
            self.character_ops.push(CharacterOp::CrossMapTeleport {
                target: key,
                map_id,
                tile_x,
                tile_y,
            });
            return;
        }
        let tile = self.map_snapshot.as_ref().map(|m| m.tile_size).unwrap_or(16).max(1);
        let (pixel_x, pixel_y) = (tile_x * tile, tile_y * tile);
        if let Some(character) = self.characters.get_mut(&key) {
            character.pixel_x = pixel_x;
            character.pixel_y = pixel_y;
        }
        self.character_ops.push(CharacterOp::Teleport { target: key, pixel_x, pixel_y });
    }
    fn on_string_input(&mut self, _max_length: i32, _current: &str) -> Option<String> {
        // Only a queued answer (headless --text-input, host dialog)
        // resolves the form; otherwise it blocks and the name-entry
        // window draws instead of silently naming the hero.
        self.text_input.take()
    }
    fn on_key_poll(&mut self) -> i32 {
        if self.auto_key != 0 {
            self.auto_key
        } else if self.banned_keys.contains(&self.key) {
            0
        } else {
            self.key
        }
    }
    fn on_pointer_position(&mut self) -> Option<(i32, i32)> { self.cursor }
    fn on_unhandled(&mut self, command: &EventCommand) {
        self.unsupported(&format!("command {}", command.command_type));
    }
    fn on_unsupported_subform(&mut self, what: &str) {
        // A known opcode in an unimplemented sub-form degrades to its
        // fallback value; it must not fail the frame like a wholly
        // unhandled opcode does.
        if self.collect_unsupported {
            let what = what.to_string();
            if !self.unsupported_ops.contains(&what) {
                self.unsupported_ops.push(what);
            }
        } else {
            eprintln!("wolf: unsupported {what}");
        }
    }
    fn on_pro_feature(&mut self, command: &EventCommand) {
        self.pro_commands.push(command.clone());
        let sub = command.params.first().copied().unwrap_or(-1);
        let first = command.strings.first().map(String::as_str).unwrap_or("");
        match sub {
            // Applied by the interpreter: wait, `.wolfx` key set/reset.
            5 | 7 | 8 => {}
            0 => self.unsupported("ProFeature subcommand 0 (screenshot JPG)"),
            4 => match pro_safe_rel(first) {
                Some(rel) => self.pro_screenshots.push(rel),
                None => self.unsupported(&format!(
                    "ProFeature subcommand 4 (screenshot PNG) path {first:?}"
                )),
            },
            1 => self.pro_create_folder(first),
            2 => {
                let second = command.strings.get(1).map(String::as_str).unwrap_or("");
                self.pro_copy_file(first, second);
            }
            3 => self.pro_delete_file(first),
            6 => self.pro_restart = Some(first.to_string()),
            9 => {
                let power = command.params.get(1).copied().unwrap_or(0).clamp(0, 1000);
                let time_ms = command.params.get(2).copied().unwrap_or(0).clamp(0, 60_000);
                if power > 0 && time_ms > 0 {
                    self.pro_vibration.push((power, time_ms));
                }
            }
            _ => self.unsupported(&format!("ProFeature subcommand {sub}")),
        }
    }
    fn on_sound(&mut self, command: &EventCommand) {
        self.sound_commands.push(command.clone());
    }
    fn on_screen_effect(&mut self, command: &EventCommand) {
        // 151 tone and 160-162 transitions are applied by AppState, which
        // owns the presented frame a 161 capture needs.
        self.screen_effect_commands.push(command.clone());
    }
    fn on_save(&mut self, slot: i32) -> bool {
        if self.save_root.is_none() {
            self.unsupported("save without a save directory");
            return false;
        }
        self.save_requests.push(SaveRequest::Save(slot));
        true
    }
    fn on_load(&mut self, slot: i32) -> bool {
        // The interpreter stops the issuing event on a true answer, so
        // only claim the load when a snapshot or official save exists.
        if !self.slot_exists(slot) {
            return false;
        }
        self.save_requests.push(SaveRequest::Load(slot));
        true
    }
    fn on_file_exists(&mut self, name: &str) -> bool {
        if let Some(slot) = save_data_slot(name) {
            if self.slot_exists(slot) {
                return true;
            }
        }
        if let Some(root) = &self.save_root {
            if crate::named_numbers::exists(root, name) {
                return true;
            }
            if let Ok(normalized) = crate::named_numbers::normalize_name(name) {
                let rel = normalized.strip_prefix("Save/").unwrap_or(&normalized);
                if root.join(rel).is_file() || root.join(&normalized).is_file() {
                    return true;
                }
            }
        }
        let Some(root) = self.deployment_root.as_ref() else {
            return false;
        };
        match crate::deployment_files::file_exists(root, name) {
            Ok(exists) => exists,
            Err(error) => { if self.error.is_none() { self.error = Some(error); } false }
        }
    }
    fn on_write_save_number(&mut self, name: &str, field:i32, value:i32) -> bool {
        let result=self.save_root.as_ref().ok_or("native save directory is not configured".to_string())
            .and_then(|root|crate::named_numbers::write(root,name,field,value));
        match result {Ok(())=>true,Err(error)=>{self.unsupported(&error);false}}
    }
    fn on_read_save_number(&mut self, name: &str, field: i32) -> i32 {
        if name.trim().is_empty() {
            return 0;
        }
        // Field writes against this file shadow its saved contents.
        if let Some(root) = &self.save_root {
            match crate::named_numbers::read_or_none(root, name, field) {
                Ok(Some(value)) => return value,
                Ok(None) => {}
                Err(error) => {
                    self.unsupported(&error);
                    return 0;
                }
            }
        }
        // The MakerPlay snapshot is the save the player made; a
        // shipped official file only answers when there is none.
        if let Some(snapshot) = self.snapshot_for(name) {
            return self.snapshot_number(&snapshot, field).unwrap_or(0);
        }
        self.official_named_save(name)
            .and_then(|parsed| self.official_number(&parsed, field))
            .unwrap_or(0)
    }
    fn on_write_save_string(&mut self, name: &str, field:i32, value:&str) -> bool {
        let result=self.save_root.as_ref().ok_or("native save directory is not configured".to_string())
            .and_then(|root|crate::named_numbers::write_string(root,name,field,value));
        match result {Ok(())=>true,Err(error)=>{self.unsupported(&error);false}}
    }
    fn on_read_save_string(&mut self, name: &str, field: i32) -> String {
        if name.trim().is_empty() {
            return String::new();
        }
        if let Some(root) = &self.save_root {
            match crate::named_numbers::read_string_or_none(root, name, field) {
                Ok(Some(value)) => return value,
                Ok(None) => {}
                Err(error) => {
                    self.unsupported(&error);
                    return String::new();
                }
            }
        }
        if let Some(snapshot) = self.snapshot_for(name) {
            return self.snapshot_string(&snapshot, field).unwrap_or_default();
        }
        self.official_named_save(name)
            .and_then(|parsed| self.official_string(&parsed, field))
            .unwrap_or_default()
    }
    fn on_save_file(&mut self, name: &str) -> bool {
        if self.save_root.is_none() {
            self.unsupported("save file without a save directory");
            return false;
        }
        self.save_requests.push(SaveRequest::SaveFile(name.to_string()));
        true
    }
    fn on_delete_file(&mut self, name: &str) -> bool {
        let rel = name.trim_start_matches('/').replace('\\', "/");
        let rel = rel.strip_prefix("Save/").unwrap_or(&rel);
        let rel = rel.strip_prefix("Data/").unwrap_or(rel);
        if rel.is_empty() || rel.split('/').any(|part| part.is_empty() || part == "." || part == ".." || part.contains(':')) {
            return false;
        }
        let mut deleted = false;
        if let Some(root) = &self.deployment_root {
            for dir in ["Data/Save", "Save"] {
                if let Some(path) =
                    crate::deployment_files::resolve_path(root, &format!("{dir}/{rel}"))
                {
                    if std::fs::remove_file(path).is_ok() { deleted = true; }
                }
            }
        }
        if let Some(root) = &self.save_root {
            if let Some(path) = crate::deployment_files::resolve_path(root, rel) {
                if std::fs::remove_file(path).is_ok() { deleted = true; }
            }
            if let Some(slot) = save_data_slot(name) {
                if std::fs::remove_file(crate::save_snapshot::slot_path(root, slot)).is_ok() {
                    deleted = true;
                }
            }
            if crate::named_numbers::exists(root, name) {
                crate::named_numbers::clear(root, name);
                deleted = true;
            }
        }
        deleted
    }
    fn on_directory_exists(&mut self, name: &str) -> bool {
        let Some(rel) = save_rel_path(name) else { return false };
        if let Some(root) = &self.save_root {
            if root.join(&rel).is_dir() {
                return true;
            }
        }
        let Some(root) = self.deployment_root.as_ref() else {
            return false;
        };
        ["Data/Save", "Save", "Data", ""].iter().any(|dir| {
            let candidate = if dir.is_empty() { rel.clone() } else { format!("{dir}/{rel}") };
            crate::deployment_files::resolve_dir(root, &candidate).is_some()
        })
    }
    fn on_read_text_file(&mut self, name: &str) -> Option<String> {
        let rel = save_rel_path(name)?;
        // The save folder shadows the shipped file of the same name,
        // like the save probes; shipped text outside Save/ stays
        // readable, shipped databases are not text a script may read.
        if is_protected_basic_data(&rel) {
            return None;
        }
        if let Some(root) = &self.save_root {
            if let Ok(text) = std::fs::read_to_string(root.join(&rel)) {
                return Some(text);
            }
        }
        let root = self.deployment_root.as_ref()?;
        for dir in ["Data/Save", "Save", "Data", ""] {
            let candidate = if dir.is_empty() { rel.clone() } else { format!("{dir}/{rel}") };
            if let Some(bytes) = crate::deployment_files::read_file(root, &candidate) {
                return Some(String::from_utf8_lossy(&bytes).into_owned());
            }
        }
        None
    }
    fn on_write_text_file(&mut self, name: &str, content: &str) -> bool {
        let Some(rel) = save_rel_path(name) else { return false };
        if is_protected_basic_data(&rel) {
            return false;
        }
        // Writes land in the save folder only, never over shipped
        // game data.
        let mut written = false;
        if let Some(root) = &self.save_root {
            let path = root.join(&rel);
            if let Some(parent) = path.parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            written = std::fs::write(&path, content).is_ok();
        }
        if !written {
            if let Some(root) = &self.deployment_root {
                for dir in ["Data/Save", "Save"] {
                    let path = root.join(dir).join(&rel);
                    if let Some(parent) = path.parent() {
                        let _ = std::fs::create_dir_all(parent);
                    }
                    if std::fs::write(&path, content).is_ok() {
                        written = true;
                        break;
                    }
                }
            }
        }
        written
    }
    fn on_list_directory(&mut self, name: &str) -> Option<Vec<String>> {
        let rel = save_rel_path(name)?;
        let mut names: Vec<String> = Vec::new();
        let mut found = false;
        let mut collect = |dir: &std::path::Path| {
            if let Ok(entries) = std::fs::read_dir(dir) {
                found = true;
                for entry in entries.flatten() {
                    let name = entry.file_name().to_string_lossy().into_owned();
                    if !names.contains(&name) {
                        names.push(name);
                    }
                }
            }
        };
        if let Some(root) = &self.save_root {
            collect(&root.join(&rel));
        }
        if let Some(root) = &self.deployment_root {
            for dir in ["Data/Save", "Save", "Data", ""] {
                let candidate = if dir.is_empty() { rel.clone() } else { format!("{dir}/{rel}") };
                if let Some(path) = crate::deployment_files::resolve_dir(root, &candidate) {
                    collect(&path);
                }
            }
        }
        if found {
            names.sort();
            Some(names)
        } else {
            None
        }
    }
    fn on_auto_input(&mut self, command: &EventCommand) {
        let options=command.params.first().copied().unwrap_or(-1) as u32;
        if options==0x10000000 && command.params.len()==2 && command.params[1]<=100 {
            // sub_A1C0E0 clamps to virtual-key 0. The runtime has no physical
            // binding for VK 0, so this expires on the next input update.
            self.empty_auto_inputs+=1;
            return;
        }
        // Input type is the top byte: 0 basic mask, 16 keyboard, 32 mouse.
        let input_type = (options >> 24) & 0xFF;
        self.auto_key = match input_type {
            16 => {
                let code = command.params.get(1).copied().unwrap_or(0);
                if BASIC_INPUT_BITS.iter().any(|(_, key)| *key == code) || code == 20 {
                    code
                } else {
                    0
                }
            }
            32 => 20,
            _ => {
                let mask = (options & 0xFF) as i32;
                BASIC_INPUT_BITS
                    .iter()
                    .find(|(bit, _)| mask & bit != 0)
                    .map(|(_, key)| *key)
                    .unwrap_or(0)
            }
        };
    }
    fn on_ban_input(&mut self, banned: bool) {
        let all: Vec<i32> = BASIC_INPUT_BITS.iter().map(|(_, key)| *key).collect();
        self.banned_keys = if banned { all.clone() } else { Vec::new() };
        self.movement_banned_keys = if banned { all } else { Vec::new() };
    }
    fn on_ban_input_command(&mut self, command: &EventCommand) {
        let Some(word) = command.params.first().copied() else {
            self.on_ban_input(true);
            return;
        };
        if command.params.len() == 1 && (0..=1).contains(&word) {
            self.on_ban_input(word != 0);
            return;
        }
        // Byte 0 selects inputs, byte 1 is the mode (0 movement+key OK,
        // 1 movement NO / key OK, 2 movement+key NO), byte 3 the type.
        let addressed = word & 0xFF;
        let mode = (word >> 8) & 0xFF;
        let input_type = (word >> 24) & 0xFF;
        if input_type != 0 {
            // Device form: mode byte 0 means enable.
            let enable = mode == 0;
            let key_code = command.params.get(1).copied();
            if addressed == 0
                && key_code.is_some_and(|code| BASIC_INPUT_BITS.iter().any(|(_, key)| *key == code))
            {
                let code = key_code.unwrap();
                if enable {
                    self.banned_keys.retain(|key| *key != code);
                    self.movement_banned_keys.retain(|key| *key != code);
                } else {
                    if !self.banned_keys.contains(&code) { self.banned_keys.push(code); }
                    if !self.movement_banned_keys.contains(&code) {
                        self.movement_banned_keys.push(code);
                    }
                }
            } else {
                self.on_ban_input(!enable);
            }
            return;
        }
        for (bit, key) in BASIC_INPUT_BITS {
            if addressed & bit == 0 {
                continue;
            }
            match mode {
                0 => {
                    self.banned_keys.retain(|k| *k != key);
                    self.movement_banned_keys.retain(|k| *k != key);
                }
                1 => {
                    self.banned_keys.retain(|k| *k != key);
                    if !self.movement_banned_keys.contains(&key) {
                        self.movement_banned_keys.push(key);
                    }
                }
                _ => {
                    if !self.banned_keys.contains(&key) { self.banned_keys.push(key); }
                    if !self.movement_banned_keys.contains(&key) {
                        self.movement_banned_keys.push(key);
                    }
                }
            }
        }
    }
    fn on_move(&mut self, command: &EventCommand) {
        let target = command.params.first().copied()
            .ok_or_else(|| "move route has no target".to_string())
            .and_then(|raw| crate::move_route::resolve_target(raw, self.current_map_event));
        match target {
            Ok(crate::move_route::RouteTarget::NoTarget) => self.no_target_routes += 1,
            Ok(target) => match &command.route {
                Some(route) => self.route_requests.push((
                    target,
                    route.clone(),
                    self.current_map_event,
                )),
                None => self.unsupported("move route without route data"),
            },
            Err(error) => if self.error.is_none() { self.error = Some(error); },
        }
    }
    fn on_move_finished(&mut self) -> bool {
        self.move_finished
    }
    fn on_database(&mut self, _: &EventCommand) { self.unsupported("database without loaded database"); }
    fn on_party(&mut self, command: &EventCommand) {
        self.party_commands.push(command.clone());
    }
    fn on_keyboard_poll(&mut self, specific: Option<i32>) -> i32 {
        // Automatic input presses a basic key; its keyboard equivalent
        // (confirm = Z) counts for a keyboard-form poll.
        let auto = crate::input::keyboard_code_for_basic(self.auto_key);
        match specific {
            Some(code) => {
                if self.held_keyboard.contains(&code) || auto == Some(code) {
                    code
                } else {
                    0
                }
            }
            None => auto
                .filter(|code| *code > 0)
                .or_else(|| self.held_keyboard.first().copied())
                .unwrap_or(0),
        }
    }
    fn on_character_query(&mut self, target: i32, field: i32) -> Option<i32> {
        let key = self.character_key(target)?;
        let character = self.characters.get(&key)?;
        let map = self.map_snapshot.as_ref();
        let tile = map.map(|m| m.tile_size).unwrap_or(16).max(1);
        let tile_x = character.pixel_x.div_euclid(tile);
        let tile_y = character.pixel_y.div_euclid(tile);
        let screen = map
            .map(|m| (character.pixel_x - m.camera.0, character.pixel_y - m.camera.1))
            .unwrap_or((character.pixel_x, character.pixel_y));
        // Field list: 0/1 tile X/Y, 2/3 precise (half-tile) X/Y with
        // precise Y counted from the tile's lower half, 4 height,
        // 5 direction, 6/7 screen X/Y, 8 shadow, 9 tile tag,
        // 10 event id, 11 on screen, 12 active page, 13 run
        // condition, 14/15 range extension, 16 pattern, 17 moving,
        // 28/29 screen X/Y with map zoom reflected (same value here:
        // the compositor camera already carries the zoom centre).
        Some(match field {
            0 => tile_x,
            1 => tile_y,
            2 => character.pixel_x.div_euclid(tile / 2),
            3 => (character.pixel_y * 2).div_euclid(tile) - 1,
            4 => character.height_px,
            5 => character.direction,
            6 | 28 => screen.0,
            7 | 29 => screen.1,
            8 => character.shadow,
            9 => map
                .and_then(|m| m.cell(&m.upper_tags, tile_x, tile_y))
                .unwrap_or(0),
            10 => key,
            11 => {
                let (w, h) = map.map(|m| m.screen).unwrap_or((0, 0));
                i32::from(screen.0 >= -tile && screen.1 >= -tile && screen.0 < w && screen.1 < h)
            }
            12 => character.active_page,
            13 => character.run_condition,
            14 => character.range_x,
            15 => character.range_y,
            16 => character.pattern,
            17 => i32::from(character.moving),
            18 => character.opacity,
            _ => return None,
        })
    }
    fn on_position_query(&mut self, field: i32, x: i32, y: i32) -> Option<i32> {
        let map = self.map_snapshot.as_ref()?;
        // 0 uppermost tag, 1 event id, 2 passable (tile), 3 passable
        // (tile + event), 4 uppermost chip, 5/6/7 layer chip,
        // 8/9/10 layer tag. Passable answers YES=0, NO=1.
        Some(match field {
            0 => map.cell(&map.upper_tags, x, y).unwrap_or(0),
            1 => map.event_at.get(&(x, y)).copied().unwrap_or(-1),
            2 => i32::from(!map.cell(&map.passable, x, y).unwrap_or(false)),
            3 => i32::from(
                !map.cell(&map.passable, x, y).unwrap_or(false)
                    || map.event_at.contains_key(&(x, y)),
            ),
            4 => map.cell(&map.upper_chips, x, y).unwrap_or(0),
            5..=7 => map
                .layer_chips
                .get((field - 5) as usize)
                .and_then(|grid| map.cell(grid, x, y))
                .unwrap_or(0),
            8..=10 => map
                .layer_tags
                .get((field - 8) as usize)
                .and_then(|grid| map.cell(grid, x, y))
                .unwrap_or(0),
            _ => return None,
        })
    }
    fn on_picture_query(&mut self, slot: i32, field: i32) -> Option<i32> {
        let spec = self.picture_query_specs.iter().find(|p| p.slot == slot);
        let bounds = self.bounds.iter().find(|(s, ..)| *s == slot);
        // 0/1 position, 2/3 size, 4 pattern, 5 opacity, 6 angle,
        // 7 zoom, 8 cursor hover, 9 in use, 10 text finished,
        // 11/12 separate X/Y zoom. Scripts gate slot loops on 9 and
        // store 11 as the picture's zoom, so those two must not drift.
        Some(match field {
            0 => spec.map(|p| p.effective_x()).unwrap_or(0),
            1 => spec.map(|p| p.effective_y()).unwrap_or(0),
            2 => bounds.map(|(_, l, _, r, _)| r - l).unwrap_or(0),
            3 => bounds.map(|(_, _, t, _, b)| b - t).unwrap_or(0),
            4 => spec.map(|p| p.pattern + 1).unwrap_or(0),
            5 => spec.map(|p| p.effective_opacity()).unwrap_or(0),
            6 => spec.map(|p| p.effective_angle_tenths()).unwrap_or(0),
            7 => spec.map(|p| p.effective_zoom_x()).unwrap_or(0),
            8 => {
                let hover = match (self.cursor, bounds) {
                    (Some((x, y)), Some((_, l, t, r, b))) => {
                        x >= *l && x < *r && y >= *t && y < *b
                    }
                    _ => false,
                };
                // A hidden picture reports -1, not "not hovered".
                if spec.is_none() { -1 } else { i32::from(hover) }
            }
            9 => i32::from(spec.is_some()),
            10 => match spec {
                Some(p) if p.name.starts_with("@text:") => 1,
                _ => -1,
            },
            11 => spec.map(|p| p.effective_zoom_x()).unwrap_or(0),
            12 => spec.map(|p| p.effective_zoom_y()).unwrap_or(0),
            _ => return None,
        })
    }
    fn on_other_query(&mut self, field: i32) -> Option<i32> {
        let map = self.map_snapshot.as_ref();
        let bgm = self.bgm_state.unwrap_or((-1, 0, 0));
        let bgs = self.bgs_state.unwrap_or((-1, 0, 0));
        // Event standing under the cursor: screen pixel to map tile
        // through the camera, then the snapshot's event grid.
        let event_at_mouse = match (self.cursor, map) {
            (Some((x, y)), Some(m)) => {
                let tile = m.tile_size.max(1);
                let tile_x = (x + m.camera.0).div_euclid(tile);
                let tile_y = (y + m.camera.1).div_euclid(tile);
                m.event_at.get(&(tile_x, tile_y)).copied().unwrap_or(-1)
            }
            _ => -1,
        };
        // 0 map id, 1/2 BGM/BGS row, 3/4 BGM/BGS position ms,
        // 5/6 BGM/BGS duration ms, 7/8/9 mouse buttons, 10 wheel,
        // 11/12 mouse delta, 13/30 event at the mouse, 14 caller
        // event id, 15/16 map size, 20/21 mouse position, 25 tileset,
        // 26 event count, 29 mouse inside the screen, 31 map zoom
        // percent, 32/33 zoom centre. The rest (memory, language,
        // XInput, frame times, ...) answer None: the interpreter
        // reports the field once and reads 0.
        Some(match field {
            0 => self.map_id,
            1 => bgm.0,
            2 => bgs.0,
            3 => bgm.1,
            4 => bgs.1,
            5 => bgm.2,
            6 => bgs.2,
            7 => i32::from(self.key == 20),
            8 => i32::from(self.key == 21),
            9 => i32::from(self.key == 22),
            10 => 0,
            11 => self.mouse_delta.0,
            12 => self.mouse_delta.1,
            13 | 30 => event_at_mouse,
            14 => self.current_map_event.unwrap_or(-1),
            15 => map.map(|m| m.width).unwrap_or(0),
            16 => map.map(|m| m.height).unwrap_or(0),
            20 => self.cursor.map(|(x, _)| x).unwrap_or(0),
            21 => self.cursor.map(|(_, y)| y).unwrap_or(0),
            25 => map.map(|m| m.tileset_id).unwrap_or(0),
            26 => map.map(|m| m.event_count).unwrap_or(0),
            29 => {
                let (w, h) = map.map(|m| m.screen).unwrap_or((0, 0));
                i32::from(self.cursor.is_some_and(|(x, y)| x >= 0 && y >= 0 && x < w && y < h))
            }
            31 => if self.map_zoom[2] == 0 { 100 } else { self.map_zoom[2] },
            32 => self.map_zoom[0],
            33 => self.map_zoom[1],
            _ => return None,
        })
    }
    fn on_map_effect(&mut self, command: &EventCommand) {
        if command.command_type == 280 && command.params.len() >= 2 {
            self.shake_commands.push(ShakeCommand::Packed {
                flags: command.params[0],
                duration: command.params[1],
            });
        } else {
            self.unsupported(&format!("map effect opcode={} params={:?}", command.command_type, command.params));
        }
    }
    fn on_scroll(&mut self, command: &EventCommand) {
        // 281: [options, x, y]; the operation is the low nibble and the
        // pixel-unit flag sits above it, as the Kotlin host decodes it.
        let Some(options) = command.params.first().copied() else {
            self.unsupported("scroll without options");
            return;
        };
        let op = options & 0xF;
        if !(0..=5).contains(&op) {
            self.unsupported(&format!("scroll params={:?}", command.params));
            return;
        }
        self.scroll_commands.push(ScrollCommand {
            op,
            x: command.params.get(1).copied().unwrap_or(0),
            y: command.params.get(2).copied().unwrap_or(0),
            pixel_units: ((options >> 8) & 0b10) != 0,
        });
    }
    fn on_effect(&mut self, command: &EventCommand) {
        if command.params.first() == Some(&2) && command.params.len() >= 7 {
            self.map_transform = Some([command.params[4], command.params[5], command.params[6], command.params[1]]);
        } else if command.params.first().is_some_and(|options| options & 15 == 0) {
            self.picture_ops.push(PictureOp::Effect(command.clone()));
        } else if command.params.first().is_some_and(|options| options & 15 == 1) {
            self.character_effect(command);
        } else if command.params.first().is_some_and(|options| options & 15 == 2) {
            // Map shake (type 1): values are per-axis pixel amplitudes,
            // like the character and picture shake forms.
            let kind = (command.params[0] >> 4) & 0xFF;
            if kind == 1 {
                self.shake_commands.push(ShakeCommand::Amplitude {
                    dx: command.params.get(4).copied().unwrap_or(0),
                    dy: command.params.get(5).copied().unwrap_or(0),
                    duration: command.params.get(1).copied().unwrap_or(0),
                });
            } else {
                self.unsupported(&format!("map effect params={:?}", command.params));
            }
        } else {
            self.unsupported(&format!("effect opcode={} params={:?}", command.command_type, command.params));
        }
    }
    fn on_chip_change(&mut self, command: &EventCommand) {
        self.chip_commands.push(command.clone());
    }
    fn on_return_to_title(&mut self) { self.return_to_title = true; }
    fn on_end_game(&mut self) { self.end_game = true; }
    fn on_choices(&mut self, _: &[String]) {} // AppState publishes interpreter blocking state.
    fn on_picture_at(&mut self, x: i32, y: i32, first: i32, count: i32) -> i32 {
        if count <= 0 { return -1; }
        self.bounds.iter().filter(|(slot, left, top, right, bottom)| {
            *slot >= first && i64::from(*slot) < i64::from(first) + i64::from(count)
                && x >= *left && x < *right && y >= *top && y < *bottom
        }).map(|bound| bound.0 - first).max().unwrap_or(-1)
    }
    fn on_key_consumed(&mut self) { self.key_consumed = true; self.key = 0; self.auto_key = 0; }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn picture(slot: i32, name: &str, process: i32) -> EventCommand {
        EventCommand { command_type: 150, param_count: 3, params: vec![process, slot],
            branch_depth: 0, strings: vec![name.into()], route: None }
    }

    #[test]
    fn erase_range_removes_only_matching_slots_and_queue_clear_keeps_pictures() {
        let mut state=crate::app::AppState::new(320,240);
        state.interpreter.start(vec![picture(10,"a.png",0),picture(11,"b.png",0),picture(12,"c.png",0)]);
        let shown=state.step_native(&[]);
        assert_eq!(shown.pictures.len(),3);
        let mut erase=picture(11,"",0x01000002);
        erase.params=vec![0x01000002,11,0,0,0,12];
        state.interpreter.start(vec![erase]);
        let host=state.step_native(&[]);
        assert_eq!(host.pictures.iter().map(|p|p.slot).collect::<Vec<_>>(),vec![10]);
        assert!(host.pictures_changed);
        let mut clear=picture(10,"",0x01000003);
        clear.params=vec![0x01000003,10,100];
        state.interpreter.start(vec![clear]);
        let host=state.step_native(&[]);
        assert!(!host.pictures_changed);
        assert!(host.error.is_none());
        state.interpreter.start(vec![picture(13,"d.png",0)]);
        let host=state.step_native(&[]);
        assert_eq!(host.pictures.iter().map(|p|p.slot).collect::<Vec<_>>(),vec![10,13]);
    }

    #[test]
    fn small_shape_and_small_window_are_not_divided_into_cells() {
        let mut host = LoopHost::default();
        // A 40x10 gauge: params[3]/[4] are its size, not a sheet division.
        let mut gauge = picture(7, "<SQUARE>", 0);
        gauge.params = vec![0, 7, 0, 40, 10, 1, 255, 0, 0, 100, 0];
        host.on_picture(&gauge);
        let spec = &host.pictures[0];
        assert_eq!(spec.name, "@shape:square:40:10");
        assert_eq!((spec.columns, spec.rows, spec.display_type), (1, 1, 0));
        assert_eq!(spec.window_size, None);
        // A 48x48 window (type 3): the box is small, still a window.
        let mut window = picture(8, "window.png", 0x30);
        window.params = vec![0x30, 8, 0, 48, 48, 1, 255, 0, 0, 100, 0];
        host.on_picture(&window);
        let spec = &host.pictures[1];
        assert_eq!(spec.window_size, Some((48, 48)));
        assert_eq!((spec.columns, spec.rows, spec.display_type), (1, 1, 4));
    }

    #[test]
    fn timed_move_and_erase_tween_instead_of_snapping() {
        let mut state = crate::app::AppState::new(320, 240);
        let mut show = picture(9, "a.png", 0);
        show.params = vec![0, 9, 0, 1, 1, 1, 255, 0, 0, 100, 0];
        state.interpreter.start(vec![show]);
        state.step_native(&[]);
        // Move to (100, 50) over 10 frames, sentinels elsewhere.
        let mut mv = picture(9, "", 1);
        mv.params = vec![1, 9, 10, 0, 0, -1_000_000, -1_000_000, 100, 50,
            -1_000_000, -1_000_000, 0, 16_777_216, 0];
        state.interpreter.start(vec![mv]);
        let host = state.step_native(&[]);
        assert_eq!((host.pictures[0].x, host.pictures[0].y), (0, 0),
            "the move starts from the current position");
        let mut host = state.step_native(&[]);
        for _ in 0..4 { host = state.step_native(&[]); }
        assert_eq!((host.pictures[0].x, host.pictures[0].y), (50, 25));
        for _ in 0..5 { host = state.step_native(&[]); }
        assert_eq!((host.pictures[0].x, host.pictures[0].y), (100, 50));
        // Erase over 4 frames fades opacity, then removes the slot.
        let mut erase = picture(9, "", 2);
        erase.params = vec![2, 9, 4];
        state.interpreter.start(vec![erase]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures.len(), 1);
        let mut host = state.step_native(&[]);
        assert!(host.pictures[0].opacity < 255 && host.pictures[0].opacity > 0);
        for _ in 0..3 { host = state.step_native(&[]); }
        assert!(host.pictures.is_empty(), "slot removed after the fade");
    }

    #[test]
    fn pattern_cycle_once_restores_the_original_pattern() {
        let mut state = crate::app::AppState::new(320, 240);
        let mut show = picture(9, "sheet.png", 0);
        show.params = vec![0, 9, 0, 4, 1, 2, 255, 0, 0, 100, 0];
        state.interpreter.start(vec![show]);
        state.step_native(&[]);
        // Effect type 8 (once), patterns 1..2, one frame each.
        let effect = EventCommand { command_type: 290, param_count: 8,
            params: vec![128, 1, 9, 9, 1, 2, 0, 0],
            branch_depth: 0, strings: vec![], route: None };
        state.interpreter.start(vec![effect]);
        // Unchanged frames publish an empty picture list; keep the last
        // published state.
        let mut pattern = None;
        for _ in 0..8 {
            let host = state.step_native(&[]);
            if let Some(picture) = host.pictures.first() {
                pattern = Some(picture.pattern);
            }
        }
        assert_eq!(pattern, Some(1),
            "back to the pattern the picture was shown with");
    }

    #[test]
    fn virtual_key_zero_is_counted_but_nonempty_automatic_input_is_explicit() {
        let mut host=LoopHost::default();
        let mut command=picture(0,"",0);
        command.command_type=125;
        for value in [-1,0,100] {
            command.params=vec![0x10000000,value];
            host.on_auto_input(&command);
        }
        assert_eq!(host.empty_auto_inputs,3);
        assert!(host.error.is_none());
        command.params[1]=113;
        host.on_auto_input(&command);
        // A keyboard code that names no basic key presses nothing.
        assert_eq!(host.auto_key,0);
        assert!(host.error.is_none());
        // Basic mask form presses the first set basic input (confirm).
        command.params=vec![0x01];
        host.on_auto_input(&command);
        assert_eq!(host.on_key_poll(),10);
        // Ban confirm: the physical key is gated, auto input still passes.
        host.auto_key=0;
        host.key=10;
        command.command_type=126;
        command.params=vec![0x01 | (2 << 8)];
        host.on_ban_input_command(&command);
        assert_eq!(host.on_key_poll(),0);
        // Nasu title form: directions selected, mode 1 (movement NO, key
        // input OK) must leave confirm polling alive.
        host.banned_keys.clear();
        host.on_ban_input_command(&{
            let mut c = command.clone();
            c.params = vec![496];
            c
        });
        assert_eq!(host.on_key_poll(),10);
        assert!(host.movement_banned_keys.contains(&2));
        assert!(host.movement_banned_keys.contains(&8));
    }

    #[test]
    fn scroll_decodes_operation_and_pixel_units() {
        let mut host = LoopHost::default();
        let mut command = picture(0, "", 0);
        command.command_type = 281;
        // MoveScreen in tiles, MoveScreen in pixels (bit above the
        // operation nibble), then each lock form with flag bits set.
        for params in [
            vec![0, 2, -1],
            vec![0x200, 30, 40],
            vec![0x101],
            vec![0x102, 0, 0],
            vec![3],
            vec![4],
            vec![5],
        ] {
            command.params = params;
            host.on_scroll(&command);
        }
        assert!(host.error.is_none());
        assert_eq!(host.scroll_commands.len(), 7);
        assert_eq!(host.scroll_commands[0], ScrollCommand { op: 0, x: 2, y: -1, pixel_units: false });
        assert_eq!(host.scroll_commands[1], ScrollCommand { op: 0, x: 30, y: 40, pixel_units: true });
        assert_eq!(host.scroll_commands[2].op, 1);
        assert_eq!(host.scroll_commands[3].op, 2);
        command.params = vec![6];
        host.on_scroll(&command);
        assert!(host.error.is_some());
        assert_eq!(host.scroll_commands.len(), 7);
    }

    #[test]
    fn map_zoom_below_100_is_accepted() {
        let mut host = LoopHost::default();
        let mut command = picture(0, "", 0);
        command.command_type = 290;
        command.params = vec![2, 30, 0, 0, 400, 300, 50];
        host.on_effect(&command);
        assert!(host.error.is_none());
        assert_eq!(host.map_transform, Some([400, 300, 50, 30]));
    }

    #[test]
    fn text_picture_uses_generated_texture_encoding_and_preserves_position() {
        let mut host=LoopHost::default();
        let mut command=picture(100,"PUSH　ANY KEY",0x1020);
        command.params=vec![0x1020,100,0,0,0,0,0,640,500];
        host.on_picture(&command);
        let spec=&host.pictures[0];
        let (name,x,y,option)=(&spec.name,spec.x,spec.y,spec.option);
        assert!(name.starts_with("@text:"));
        let hex=name.strip_prefix("@text:").unwrap();
        let bytes=(0..hex.len()).step_by(2).map(|i|u8::from_str_radix(&hex[i..i+2],16).unwrap()).collect::<Vec<_>>();
        assert_eq!(String::from_utf8(bytes).unwrap(),"PUSH　ANY KEY");
        assert_eq!((x,y,option),(640,500,0x1020));
    }

    #[test]
    fn square_picture_becomes_a_filled_rectangle() {
        let mut host=LoopHost::default();
        let mut command=picture(-100000,"<SQUARE>",4400);
        command.params=vec![4400,-100000,0,640,440,1,255,640,312,100,0,0,33554432,0,0,200,0,0];
        host.on_picture(&command);
        assert!(host.error.is_none(), "{:?}", host.error);
        assert_eq!(host.pictures[0].name, "@shape:square:640:440");
    }

    #[test]
    fn show_and_move_carry_opacity_zoom_angle_anchor_and_blend() {
        let mut state=crate::app::AppState::new(320,240);
        // Show: anchor centre + add blend, opacity 128, zoom 200, angle 450.
        let mut show=picture(9,"a.png",0);
        show.params=vec![0x1100,9,0,1,1,1,128,30,40,200,450];
        state.interpreter.start(vec![show]);
        let host=state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        let spec=&host.pictures[0];
        assert_eq!((spec.opacity,spec.zoom_x,spec.angle_tenths),(128,200,450));
        assert_eq!(spec.anchor(),crate::picture::Anchor::Center);
        assert_eq!(spec.blend(),crate::picture::BLEND_ADD);
        // Move (process 1, relative): offset, new opacity/zoom/angle.
        let mut mv=picture(9,"",0);
        mv.params=vec![0x1_0001,9,0,1,1,1,64,5,-5,50,900];
        state.interpreter.start(vec![mv]);
        let host=state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        let spec=&host.pictures[0];
        assert_eq!((spec.x,spec.y),(35,35));
        assert_eq!((spec.opacity,spec.zoom_x,spec.angle_tenths),(64,50,900));
        assert_eq!(spec.name,"a.png", "move keeps the shown sheet");
    }

    #[test]
    fn no_current_event_route_is_counted_without_queueing() {
        let command = EventCommand { command_type: 201, param_count: 2,
            params: vec![-1], branch_depth: 0, strings: vec![], route: None };
        let mut host = LoopHost::default();
        host.on_move(&command);
        assert_eq!(host.no_target_routes, 1);
        assert!(host.error.is_none());
        assert!(host.route_requests.is_empty());
    }

    #[test]
    fn hero_event_and_follower_routes_queue_for_the_app() {
        use crate::move_route::RouteTarget;
        use crate::wolfformat::event_command::{MoveRoute, RouteStep};
        let route = MoveRoute { animation_frequency: 3, move_speed: 3, move_frequency: 3,
            move_route_mode: 0, behavior_options_raw: 3, route_options_raw: 2,
            steps: vec![RouteStep { step_type: 44, args_u4: vec![7], args_u1: vec![0] }] };
        let mut host = LoopHost::default();
        host.current_map_event = Some(7);
        for target in [-2, -1, 12, -3, -7] {
            host.on_move(&EventCommand { command_type: 201, param_count: 2,
                params: vec![target], branch_depth: 0, strings: vec![],
                route: Some(route.clone()) });
        }
        assert!(host.error.is_none(), "{:?}", host.error);
        let targets: Vec<_> = host.route_requests.iter().map(|(target, _, _)| *target).collect();
        assert_eq!(targets, vec![
            RouteTarget::Hero,
            RouteTarget::MapEvent(7),
            RouteTarget::MapEvent(12),
            RouteTarget::Follower(0),
            RouteTarget::Follower(4),
        ]);
        assert!(host.route_requests.iter().all(|(_, _, calling)| *calling == Some(7)));
        host.move_finished = false;
        assert!(!host.on_move_finished());
    }

    #[test]
    fn cross_map_event_teleport_queues_a_parked_move() {
        let mut host = LoopHost::default();
        host.map_id = 1;
        host.current_map_event = Some(4);
        host.on_event_teleport(-2, 2, 3, 5);
        assert_eq!(host.character_ops, vec![CharacterOp::CrossMapTeleport {
            target: 4, map_id: 2, tile_x: 3, tile_y: 5,
        }]);
        assert!(host.error.is_none());
    }

    #[test]
    fn event_teleport_map_zero_stays_on_current_map() {
        let mut host = LoopHost::default();
        host.map_id = 85;
        host.on_event_teleport(7, 0, 23, 59);
        assert_eq!(host.character_ops.len(), 1);
        assert!(matches!(
            host.character_ops[0],
            CharacterOp::Teleport { target: 7, .. }
        ));
    }

    #[test]
    fn hit_test_uses_topmost_slot_and_exclusive_right_bottom_edges() {
        let mut host = LoopHost::default();
        host.bounds = vec![(12, 0, 0, 20, 20), (10, 0, 0, 10, 10), (99, 0, 0, 30, 30)];
        assert_eq!(host.on_picture_at(5, 5, 10, 3), 2);
        assert_eq!(host.on_picture_at(20, 5, 10, 3), -1);
        assert_eq!(host.on_picture_at(5, 20, 10, 3), -1);
        assert_eq!(host.on_picture_at(5, 5, 10, 0), -1);
        assert!(host.error.is_none());
    }

    #[test]
    fn native_message_requires_a_new_press_and_does_not_repeat_held_confirm() {
        let mut state = crate::app::AppState::new(320, 240);
        let message = |text: &str| EventCommand { command_type: 101, param_count: 1,
            params: vec![], branch_depth: 0, strings: vec![text.into()], route: None };
        state.interpreter.start(vec![message("first"), message("second")]);
        let down = crate::sdl_event::AppEvent::Key { scancode: 40, down: true, repeat: false };
        let up = crate::sdl_event::AppEvent::Key { scancode: 40, down: false, repeat: false };
        state.step_native(std::slice::from_ref(&down));
        assert!(matches!(state.interpreter.blocking(), Some(crate::interpreter::Blocking::Message(t)) if t == "first"));
        state.step_native(&[]);
        assert!(matches!(state.interpreter.blocking(), Some(crate::interpreter::Blocking::Message(t)) if t == "first"));
        state.step_native(&[up, down]);
        // One closed frame separates the two windows.
        state.step_native(&[]);
        assert!(matches!(state.interpreter.blocking(), Some(crate::interpreter::Blocking::Message(t)) if t == "second"));
        state.step_native(&[]);
        assert!(matches!(state.interpreter.blocking(), Some(crate::interpreter::Blocking::Message(t)) if t == "second"));
    }

    #[test]
    fn empty_effect_range_is_counted_but_existing_picture_effect_is_not_ignored() {
        let effect = || EventCommand { command_type: 290, param_count: 8,
            params: vec![464, 1, 1599, 1599, 1, 0, 0], branch_depth: 0, strings: vec![], route: None };
        let mut app = crate::app::AppState::new(320, 240);
        app.interpreter.start(vec![effect(), picture(1599, "sheet.png", 0)]);
        app.step_native(&[]);
        assert_eq!(app.empty_picture_effects, 1);
        assert!(app.runtime_error.is_none());
        // An effect type without a compositor model (29 here) leaves
        // the picture drawn instead of quitting.
        app.interpreter.start(vec![effect()]);
        app.step_native(&[]);
        assert!(app.runtime_error.is_none());
        assert_eq!(app.empty_picture_effects, 1);
    }

    #[test]
    fn picture_copy_move_and_blink_effects_apply() {
        let mut state = crate::app::AppState::new(320, 240);
        state.interpreter.start(vec![picture(9, "a.png", 0)]);
        state.step_native(&[]);
        let effect = |params: Vec<i32>| EventCommand {
            command_type: 290, param_count: params.len() as u8 + 1,
            params, branch_depth: 0, strings: vec![], route: None,
        };
        // Copy (15) slot 9 into the empty slot 10, then move (16)
        // slot 9 to 11: the source outside the range disappears.
        state.interpreter.start(vec![effect(vec![240, 0, 10, 10, 9, 0, 0])]);
        let host = state.step_native(&[]);
        assert_eq!(
            host.pictures.iter().map(|p| p.slot).collect::<Vec<_>>(),
            vec![9, 10]
        );
        state.interpreter.start(vec![effect(vec![256, 0, 11, 11, 9, 0, 0])]);
        let host = state.step_native(&[]);
        assert_eq!(
            host.pictures.iter().map(|p| p.slot).collect::<Vec<_>>(),
            vec![10, 11]
        );
        // One-shot blink (17) runs without error and leaves the
        // picture drawn.
        state.interpreter.start(vec![effect(vec![272, 10, 10, 11, 100, 0, -100])]);
        let host = state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        assert_eq!(host.pictures.len(), 2);
    }

    #[test]
    fn erasing_picture_before_effect_makes_the_range_empty() {
        let mut app = crate::app::AppState::new(320, 240);
        app.interpreter.start(vec![picture(1, "sheet.png", 0)]);
        app.step_native(&[]);
        let effect = EventCommand { command_type: 290, param_count: 8,
            params: vec![128, 1, 1, 1, 1, 0, 0], branch_depth: 0, strings: vec![], route: None };
        app.interpreter.start(vec![picture(1, "", 2), effect]);
        app.step_native(&[]);
        assert_eq!(app.empty_picture_effects, 1);
        assert!(app.runtime_error.is_none());
    }

    #[test]
    fn picture_slots_survive_other_slot_updates_and_final_erase_is_published() {
        let mut state = crate::app::AppState::new(320, 240);
        state.interpreter.start(vec![picture(2, "second.png", 0)]);
        assert_eq!(state.step_native(&[]).pictures.len(), 1);
        state.interpreter.start(vec![picture(1, "first.png", 0)]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures.iter().map(|p| p.slot).collect::<Vec<_>>(), vec![1, 2]);
        state.interpreter.start(vec![picture(1, "", 2)]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures.iter().map(|p| p.slot).collect::<Vec<_>>(), vec![2]);
        state.interpreter.start(vec![picture(2, "", 2)]);
        let host = state.step_native(&[]);
        assert!(host.pictures_changed);
        assert!(host.pictures.is_empty());
        assert!(!state.step_native(&[]).pictures_changed);
    }

    #[test]
    fn native_sound_failure_is_logged_not_fatal() {
        // A sound that cannot play (no database here; a missing or
        // undecodable file in a real deployment) is logged and skipped:
        // silence must never end the game.
        let mut state = crate::app::AppState::new(320, 240);
        let mut command = picture(0, "music.ogg", 0);
        command.command_type = 140;
        state.interpreter.start(vec![command]);
        state.step_native(&[]);
        assert!(!state.quit_requested());
        assert_eq!(state.runtime_error, None);
    }

    #[test]
    fn native_step_delivers_input_to_interpreter_without_relocking_loop() {
        use crate::picture::PictureSpec;
use crate::wolfformat::event_command::EventCommand;
        let mut state = crate::app::AppState::new(320, 240);
        state.interpreter.start(vec![EventCommand {
            command_type: 123, param_count: 3, params: vec![0, 128],
            branch_depth: 0, strings: vec![], route: None,
        }]);
        let events = [
            crate::sdl_event::AppEvent::Key { scancode: 40, down: true, repeat: false },
            crate::sdl_event::AppEvent::Key { scancode: 40, down: false, repeat: false },
        ];
        let host = state.step_native(&events);
        assert_eq!(state.interpreter.variables.get(&0), Some(&10));
        assert!(host.key_consumed);
        assert_eq!(state.input.poll_key(), 0);
        assert!(state.interpreter.is_finished());
    }

    #[test]
    fn character_queries_and_effects_share_pixel_positions() {
        let mut host = LoopHost::default();
        host.collect_unsupported = true;
        host.characters.insert(-2, CharacterSnapshot {
            pixel_x: 37, pixel_y: 50, direction: 6, opacity: 200,
            moving: true, ..Default::default()
        });
        host.characters.insert(1, CharacterSnapshot {
            pixel_x: 112, pixel_y: 0, direction: 2, opacity: 0,
            shadow: 5, fixed_direction: true, ..Default::default()
        });
        let mut upper_tags = vec![0; 15 * 12];
        upper_tags[3 * 15 + 2] = 7;
        let mut layer_tags = vec![vec![0; 15 * 12]; 3];
        layer_tags[1][3 * 15 + 2] = 2;
        host.map_snapshot = Some(MapSnapshot {
            tile_size: 16, width: 15, height: 12,
            camera: (10, 5), screen: (1280, 720),
            layer_tags: std::sync::Arc::new(layer_tags),
            upper_tags: std::sync::Arc::new(upper_tags),
            layer_chips: std::sync::Arc::new(vec![vec![0; 15 * 12]; 3]),
            upper_chips: std::sync::Arc::new(vec![0; 15 * 12]),
            passable: std::sync::Arc::new(vec![true; 15 * 12]),
            event_at: [((7, 0), 1)].into_iter().collect(),
            tileset_id: 3,
            event_count: 9,
        });
        assert_eq!(host.on_character_query(-2, 0), Some(2));
        assert_eq!(host.on_character_query(-2, 1), Some(3));
        assert_eq!(host.on_character_query(-2, 2), Some(4));
        assert_eq!(host.on_character_query(-2, 3), Some(5));
        assert_eq!(host.on_character_query(-2, 6), Some(27));
        assert_eq!(host.on_character_query(-2, 7), Some(45));
        assert_eq!(host.on_character_query(-2, 9), Some(7));
        assert_eq!(host.on_character_query(-2, 17), Some(1));
        assert_eq!(host.on_character_query(-2, 28), Some(27));
        assert_eq!(host.on_character_query(-2, 29), Some(45));
        assert_eq!(host.on_position_query(9, 2, 3), Some(2));
        assert_eq!(host.on_position_query(1, 7, 0), Some(1));
        assert_eq!(host.on_position_query(2, 2, 3), Some(0));

        let effect = |params: Vec<i32>| EventCommand {
            command_type: 290, param_count: params.len() as u8 + 1,
            params, branch_depth: 0, strings: vec![], route: None,
        };
        // Velocity shift issued every frame accumulates in pixels.
        host.on_effect(&effect(vec![113, 0, -2, 0, -1, 5, 0]));
        host.on_effect(&effect(vec![113, 0, -2, 0, -1, 5, 0]));
        assert_eq!(host.on_character_query(-2, 0), Some(2));
        assert_eq!(host.on_character_query(-2, 1), Some(3));
        assert_eq!(host.characters[&-2].pixel_x, 35);
        assert_eq!(host.characters[&-2].pixel_y, 60);
        host.on_effect(&effect(vec![65, 0, 1, 0, 255, 0, 0]));
        host.on_effect(&effect(vec![17, 2, 1, 0, 10, 3, 10]));
        host.on_effect(&effect(vec![177, 0, -2, 0, 1, 0, 0]));
        host.on_effect(&effect(vec![193, 0, -2, 0, 0, 0, 0]));
        assert_eq!(host.characters[&1].opacity, 255);
        assert_eq!(host.on_character_query(1, 8), Some(5));
        assert_eq!(host.on_character_query(1, 10), Some(1));
        // A shift past the map edge clamps, and a direction-locked
        // character keeps facing down despite the horizontal shift.
        host.on_effect(&effect(vec![113, 0, 1, 0, 1000, -1000, 0]));
        assert_eq!(host.characters[&1].pixel_x, 14 * 16);
        assert_eq!(host.characters[&1].pixel_y, 0);
        assert_eq!(host.characters[&1].direction, 2);
        // Both shake forms queue their own model, not packed flags.
        host.on_map_effect(&EventCommand {
            command_type: 280, param_count: 3, params: vec![0x144, 30],
            branch_depth: 0, strings: vec![], route: None,
        });
        host.on_effect(&effect(vec![18, 40, 0, 0, 6, -3, 0]));
        assert_eq!(host.shake_commands, vec![
            ShakeCommand::Packed { flags: 0x144, duration: 30 },
            ShakeCommand::Amplitude { dx: 6, dy: -3, duration: 40 },
        ]);
        assert!(host.error.is_none());
        assert!(host.unsupported_ops.is_empty(), "{:?}", host.unsupported_ops);
        assert_eq!(host.character_ops.len(), 7);
    }

    #[test]
    fn picture_pattern_effect_cycles_between_start_and_end() {
        let mut state = crate::app::AppState::new(320, 240);
        state.interpreter.start(vec![picture(-100000, "sheet.png", 0)]);
        state.step_native(&[]);
        let effect = EventCommand { command_type: 290, param_count: 8,
            params: vec![144, 1, -100000, -100000, 17, 32, 0, 0],
            branch_depth: 0, strings: vec![], route: None };
        state.interpreter.start(vec![effect]);
        state.step_native(&[]);
        state.step_native(&[]);
        let host = state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        assert_eq!(host.pictures[0].pattern, 17);
    }

    #[test]
    fn picture_effects_shift_colour_zoom_and_clear() {
        let mut state = crate::app::AppState::new(320, 240);
        let mut show = picture(9, "a.png", 0);
        show.params = vec![0, 9, 0, 1, 1, 1, 255, 100, 50, 100, 0, 0, 0, 0, 0, 100, 100, 100];
        state.interpreter.start(vec![show]);
        state.step_native(&[]);
        let effect = |params: Vec<i32>| EventCommand {
            command_type: 290, param_count: params.len() as u8 + 1,
            params, branch_depth: 0, strings: vec![], route: None,
        };
        // Shift (type 2) is independent of the picture position.
        state.interpreter.start(vec![effect(vec![32, 0, 9, 9, 5, -3, 0])]);
        let host = state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        assert_eq!((host.pictures[0].x, host.pictures[0].shift_x), (100, 5));
        assert_eq!(host.pictures[0].to_draw().x, 105);
        // Colour correction add (type 1) clamps to the 0..200 range.
        // Corrections are deltas over the show values, not baked in.
        state.interpreter.start(vec![effect(vec![16, 0, 9, 9, 150, -150, 0])]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures[0].colour, (100, 100, 100));
        assert_eq!(host.pictures[0].effective_colour(), (200, 0, 100));
        // Zoom (type 4) about a centre scales position and zoom.
        state.interpreter.start(vec![effect(vec![64, 0, 9, 9, 0, 0, 200])]);
        let host = state.step_native(&[]);
        assert_eq!((host.pictures[0].x, host.pictures[0].zoom_x), (100, 100));
        assert_eq!(
            (host.pictures[0].effective_x(), host.pictures[0].effective_zoom_x()),
            (200, 200)
        );
        // Zoom/angle corrections (13/14) stack as deltas.
        state.interpreter.start(vec![
            effect(vec![208, 0, 9, 9, 150, 0, 0]),
            effect(vec![224, 0, 9, 9, 45, 0, 0]),
            // A conversion filter and a z-order, which reset keeps.
            effect(vec![384, 0, 9, 9, 0, 0, 0]),
            effect(vec![448, 0, 9, 9, 3, 0, 0]),
        ]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures[0].effective_zoom_x(), 300);
        assert_eq!(host.pictures[0].effective_angle_tenths(), 450);
        assert_eq!(host.pictures[0].effective_opacity(), 255);
        // Relative position (type 11) adds to the shift.
        state.interpreter.start(vec![effect(vec![176, 0, 9, 9, 2, 1, 0])]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures[0].shift_x, 7);
        // Video speed (type 18) is not a draw shift; playback is Kotlin's.
        state.interpreter.start(vec![effect(vec![288, 0, 9, 9, 150, 40, 0])]);
        let host = state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        // Reset effects (type 25) drops the shift and every correction,
        // landing back on the show values; the z-order stays.
        state.interpreter.start(vec![effect(vec![400, 0, 9, 9, 0, 0, 0])]);
        let host = state.step_native(&[]);
        let spec = &host.pictures[0];
        assert_eq!(spec.shift_x, 0);
        assert!(!spec.has_corrections());
        assert_eq!(
            (
                spec.effective_x(),
                spec.effective_y(),
                spec.effective_zoom_x(),
                spec.effective_angle_tenths(),
                spec.effective_opacity(),
            ),
            (100, 50, 100, 0, 255)
        );
        assert_eq!(spec.effective_colour(), (100, 100, 100));
        assert_eq!(spec.z_order, 3);
        // Screenshot shows get fresh capture revisions.
        state.interpreter.start(vec![picture(10, "<SCREENSHOT>", 0),
            picture(11, "<MAP_SCREENSHOT>", 0)]);
        let host = state.step_native(&[]);
        assert!(host.pictures.iter().any(|p| p.name.starts_with("@screenshot:")));
        assert!(host.pictures.iter().any(|p| p.name.starts_with("@map-screenshot:")));
    }

    #[test]
    fn return_to_title_resets_state_and_end_game_quits() {
        let mut state = crate::app::AppState::new(320, 240);
        state.interpreter.start(vec![picture(9, "a.png", 0)]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures.len(), 1);
        state.interpreter.variables.insert(123, 9);
        let command = |command_type: i32| EventCommand {
            command_type, param_count: 1, params: vec![],
            branch_depth: 0, strings: vec![], route: None,
        };
        // 174: pictures and variables reset, the loop keeps running
        // so the title events can start again.
        state.interpreter.start(vec![command(174)]);
        let host = state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        assert!(host.pictures.is_empty());
        assert!(host.pictures_changed);
        assert!(!state.quit_requested());
        assert!(!state.interpreter.variables.contains_key(&123));
        assert_eq!(
            state.interpreter.variables.get(&crate::interpreter::refs::sys_var_key(115)),
            Some(&300)
        );
        state.interpreter.start(vec![picture(10, "title.png", 0)]);
        let host = state.step_native(&[]);
        assert_eq!(host.pictures.iter().map(|p| p.slot).collect::<Vec<_>>(), vec![10]);
        // 175: the game ends; later frames do nothing.
        state.interpreter.start(vec![command(175)]);
        let host = state.step_native(&[]);
        assert!(host.error.is_none(), "{:?}", host.error);
        assert!(state.quit_requested());
        state.interpreter.start(vec![picture(11, "late.png", 0)]);
        let host = state.step_native(&[]);
        assert!(host.pictures.is_empty());
    }

    #[test]
    fn pro_feature_file_operations_stay_inside_the_game_folder() {
        fn pro(sub: i32, strings: Vec<&str>) -> EventCommand {
            EventCommand {
                command_type: 1000,
                param_count: 1,
                params: vec![sub],
                branch_depth: 0,
                strings: strings.into_iter().map(str::to_string).collect(),
                route: None,
            }
        }
        let base = std::env::temp_dir().join(format!("wolf-pro-{}", std::process::id()));
        let deployment = base.join("game");
        let save = base.join("saves");
        std::fs::create_dir_all(deployment.join("Data")).unwrap();
        std::fs::write(deployment.join("Data/sample.txt"), b"sample").unwrap();
        let mut host = LoopHost {
            collect_unsupported: true,
            deployment_root: Some(deployment.clone()),
            save_root: Some(save.clone()),
            ..LoopHost::default()
        };
        host.on_pro_feature(&pro(1, vec!["Data/NewFolder"]));
        assert!(deployment.join("Data/NewFolder").is_dir());
        host.on_pro_feature(&pro(2, vec!["Data/sample.txt", "Save/copy.txt"]));
        assert_eq!(
            std::fs::read(deployment.join("Save/copy.txt")).unwrap(),
            b"sample"
        );
        assert_eq!(std::fs::read(save.join("copy.txt")).unwrap(), b"sample");
        // Delete outside Data/ works; inside Data/ and escaping paths refuse.
        host.on_pro_feature(&pro(3, vec!["Save/copy.txt"]));
        assert!(!deployment.join("Save/copy.txt").exists());
        host.on_pro_feature(&pro(3, vec!["Data/sample.txt"]));
        assert!(deployment.join("Data/sample.txt").exists());
        host.on_pro_feature(&pro(2, vec!["Data/sample.txt", "../escape.txt"]));
        assert!(!base.join("escape.txt").exists());
        host.on_pro_feature(&pro(4, vec!["Data/ScreenShot.png"]));
        assert_eq!(host.pro_screenshots, vec!["Data/ScreenShot.png".to_string()]);
        host.on_pro_feature(&pro(0, vec!["Data/ScreenShot.jpg"]));
        host.on_pro_feature(&pro(42, vec![]));
        assert!(host
            .unsupported_ops
            .iter()
            .any(|op| op.contains("subcommand 0 (screenshot JPG)")));
        assert!(host
            .unsupported_ops
            .iter()
            .any(|op| op.contains("subcommand 42")));
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn save_screen_fields_read_the_makerplay_snapshot() {
        use crate::interpreter::database::EntryState;
        use crate::interpreter::refs::sys_var_key;
        let base = std::env::temp_dir()
            .join(format!("wolf-save-fields-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        let mut snapshot = crate::save_snapshot::Snapshot {
            map_name: "Map001".into(),
            ..Default::default()
        };
        snapshot.variables.insert(sys_var_key(29), 3661);
        snapshot.variables.insert(7, 42);
        snapshot.strings.insert(3, "hero".into());
        snapshot.database_rows = vec![(
            0,
            vec![vec![EntryState {
                numbers: vec![5],
                strings: vec!["Member One".into()],
            }]],
        )];
        crate::save_snapshot::write_slot(&base, 1, &snapshot).unwrap();
        let mut host = LoopHost {
            save_root: Some(base.clone()),
            db_positions: Some(std::sync::Arc::new(vec![(
                0,
                vec![vec![1000, 2000]],
            )])),
            ..LoopHost::default()
        };
        // Occupied flag, play time, normal/string variables and the
        // packed database fields the save screen draws.
        assert_eq!(host.on_read_save_number("Save/SaveData01.sav", 9_000_024), 1);
        assert_eq!(host.on_read_save_number("Save/SaveData01.sav", 9_000_029), 3661);
        assert_eq!(host.on_read_save_number("Save/SaveData01.sav", 2_000_007), 42);
        assert_eq!(
            host.on_read_save_string("Save/SaveData01.sav", 3_000_003),
            "hero"
        );
        assert_eq!(
            host.on_read_save_number("Save/SaveData01.sav", 1_100_000_000),
            5
        );
        assert_eq!(
            host.on_read_save_string("Save/SaveData01.sav", 1_100_000_001),
            "Member One"
        );
        // An empty slot reads as empty, and a field write shadows
        // the snapshot until the slot is rewritten.
        assert_eq!(host.on_read_save_number("Save/SaveData02.sav", 9_000_024), 0);
        assert!(host.on_write_save_number("Save/SaveData01.sav", 2_000_007, 9));
        assert_eq!(host.on_read_save_number("Save/SaveData01.sav", 2_000_007), 9);
        crate::named_numbers::clear(&base, "Save/SaveData01.sav");
        assert_eq!(host.on_read_save_number("Save/SaveData01.sav", 2_000_007), 42);
        assert!(host.on_file_exists("Save/SaveData01.sav"));
        assert!(!host.on_file_exists("Save/SaveData02.sav"));
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn consumed_key_is_cleared_locally_before_next_poll() {
        let mut input = InputState::new(320, 240);
        input.key_down(10);
        input.key_up(10);
        let mut host = LoopHost::from_input(&input);
        assert_eq!(host.on_key_poll(), 10);
        host.on_key_consumed();
        assert_eq!(host.on_key_poll(), 0);
        assert!(host.key_consumed);
        assert_eq!(input.poll_key(), 10);
        input.consume_key();
        assert_eq!(input.poll_key(), 0);
    }
}
