//! Boot-map selection shared by the headless runner and native session.
//!
//! The editor's starting position (system database type 7, row 0:
//! `[map id, x, y]`, the map file named by type 0) is the authoritative
//! start, and in shipped games it points at the title map itself, with
//! the title script teleporting onward. It therefore wins whenever the
//! scored pick has no title evidence of its own, and supplies the hero
//! tile when the boot map is the position map. A scored map with real
//! title evidence (title name, autorun choice menu, title-CE stub) is
//! never overridden by a position pointing at a field map: that position
//! is the new-game start the title script teleports to, and booting it
//! directly would skip the title flow.
//!
//! Scoring exists because alphabetical order picks field maps (`Dungeon`
//! before `TitleMap`): candidates are scored by what a boot map looks
//! like — a title name, a choice menu, a compact autorun script, few
//! events. Placeholder 0x0 maps never win while a real map exists.
use std::path::Path;
use crate::wolfformat::database::{DataBaseDat, INT_START, STRING_START};
use crate::wolfformat::map::MapFile;

/// Editor starting position: system database type 7 ("Position List"),
/// row 0, resolved to a map file stem through type 0.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StartPosition {
    pub map_id: i32,
    /// Map file stem without `.mps`, e.g. `TitleMap`.
    pub map_name: String,
    pub x: i32,
    pub y: i32,
}

/// Boot decision: the map to open and, when it is the position map, the
/// hero's starting tile. `None` hero keeps the session default; the
/// title script teleports the hero itself in that flow.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InitialStart {
    pub map_name: String,
    pub hero: Option<(i32, i32)>,
}

/// Reads the starting position from a parsed system database. `None`
/// when the database has no position list, the row is incomplete, or
/// the coordinates are negative; callers fall back to scoring alone.
pub fn starting_position(db: &DataBaseDat) -> Option<StartPosition> {
    let positions = db.types.get(7)?;
    let row = positions.entries.first()?;
    let number = |field: usize| -> Option<i32> {
        let pos = *positions.property_positions.get(field)?;
        if !(INT_START..STRING_START).contains(&pos) {
            return None;
        }
        row.numbers.get((pos - INT_START) as usize).copied()
    };
    let (map_id, x, y) = (number(0)?, number(1)?, number(2)?);
    if map_id < 0 || x < 0 || y < 0 {
        return None;
    }
    // Type 0 names the map file in its first string field; numbered
    // `MapNNN.mps` is the fallback when the entry or name is absent.
    let named = db.types.first()
        .and_then(|maps| maps.entries.get(map_id as usize).map(|entry| (maps, entry)))
        .and_then(|(maps, entry)| {
            let pos = *maps.property_positions.first()?;
            if pos < STRING_START {
                return None;
            }
            entry.strings.get((pos - STRING_START) as usize).cloned()
        })
        .and_then(|file| map_stem(&file));
    Some(StartPosition {
        map_id,
        map_name: named.unwrap_or_else(|| format!("Map{map_id:03}")),
        x,
        y,
    })
}

fn map_stem(file: &str) -> Option<String> {
    let normalized = file.replace('\\', "/");
    let base = normalized.rsplit('/').next().unwrap_or(&normalized).trim();
    let stem = base.strip_suffix(".mps")
        .or_else(|| base.strip_suffix(".MPS"))
        .unwrap_or(base)
        .trim();
    (!stem.is_empty()).then(|| stem.to_string())
}

/// Strong evidence that a map is the title/boot map rather than a field
/// map the starting position happens to name.
fn has_title_evidence(name: &str, map: &MapFile) -> bool {
    let lower = name.to_lowercase();
    if lower == "000title" || lower.contains("title") || name.contains("タイトル") {
        return true;
    }
    let auto_pages: Vec<_> = map.events.iter().flat_map(|e| &e.pages)
        .filter(|p| p.trigger_condition == 1).collect();
    if auto_pages.iter().any(|p| p.commands.iter().any(|c| c.command_type == 102)) {
        return true;
    }
    // "Call title CE + erase" stub, as in `score`.
    !auto_pages.is_empty() && auto_pages.iter().all(|p| {
        p.commands.iter().filter(|c| c.command_type != 0 && c.command_type != 103).count() <= 3
            && p.commands.iter().any(|c| c.command_type == 300)
    })
}

/// Scores one candidate; higher boots first. `None` excludes the map.
pub fn score(name: &str, map: &MapFile) -> Option<i64> {
    if map.width <= 0 || map.height <= 0 {
        return None;
    }
    if name.eq_ignore_ascii_case("000title") {
        return Some(i64::MAX / 2);
    }
    let lower = name.to_lowercase();
    let mut score: i64 = 0;
    if lower.contains("title") || name.contains("タイトル") {
        score += 2000;
    }
    let auto_pages: Vec<_> = map.events.iter().flat_map(|e| &e.pages)
        .filter(|p| p.trigger_condition == 1).collect();
    let auto_commands = auto_pages.iter().map(|p| p.commands.len()).max().unwrap_or(0) as i64;
    let has_choice = map.events.iter().flat_map(|e| &e.pages)
        .any(|p| p.commands.iter().any(|c| c.command_type == 102));
    if has_choice {
        score += 1000;
    }
    let calls_ce = auto_pages.iter().any(|p| p.commands.iter()
        .any(|c| c.command_type == 300 || c.command_type == 210));
    let stub = !auto_pages.is_empty() && auto_pages.iter().all(|p| {
        p.commands.iter().filter(|c| c.command_type != 0 && c.command_type != 103).count() <= 3
            && p.commands.iter().any(|c| c.command_type == 300)
    });
    let map_num = map_number(name);
    if stub {
        // "Call title CE + erase" stubs boot real games, but a real title
        // map in the same deployment beats the redirect.
        score += if map_num == Some(1) { 500 } else { 100 };
        return Some(score);
    }
    if auto_commands >= 10 {
        score += 400 + auto_commands.min(200);
    }
    if calls_ce && map.events.len() <= 3 {
        score += 300;
    }
    if let Some(num) = map_num {
        if (1..=15).contains(&num) && auto_commands >= 10 {
            score += 300 - num;
        } else if num == 0 {
            score += 250;
        }
    }
    score -= (map.events.len() as i64).min(100);
    Some(score)
}

fn map_number(name: &str) -> Option<i64> {
    let lower = name.to_lowercase();
    let digits = lower.strip_prefix("map")?;
    if digits.is_empty() || !digits.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// Picks the boot map name (without `.mps`) under `root/Data/MapData`.
pub fn pick_initial_map(root: &Path) -> Result<String, String> {
    pick_initial_start(root).map(|start| start.map_name)
}

/// Picks the boot map and hero start under `root`: the system database
/// starting position reconciled with the scored candidates, per the
/// module-level rule.
pub fn pick_initial_start(root: &Path) -> Result<InitialStart, String> {
    pick_initial_start_with_basic(root, None)
}

/// [`pick_initial_start`] with the starting position read from a
/// `-basic` folder's system database; maps still come from `MapData`.
pub fn pick_initial_start_with_basic(
    root: &Path,
    folder: Option<&str>,
) -> Result<InitialStart, String> {
    let dir = crate::deployment_files::resolve_dir(root, "Data/MapData")
        .unwrap_or_else(|| root.join("Data/MapData"));
    // Script-driven deployments ship their only map in BasicData.
    let dir = if std::fs::read_dir(&dir).is_ok_and(|mut entries| {
        entries.any(|e| {
            e.is_ok_and(|e| {
                e.path()
                    .extension()
                    .is_some_and(|x| x.eq_ignore_ascii_case("mps"))
            })
        })
    }) {
        dir
    } else {
        crate::deployment_files::resolve_dir(root, "Data/BasicData")
            .unwrap_or_else(|| root.join("Data/BasicData"))
    };
    let mut names: Vec<String> = std::fs::read_dir(&dir)
        .map_err(|e| format!("{}: {e}", dir.display()))?
        .flatten()
        .filter_map(|e| {
            let path = e.path();
            (path.extension().is_some_and(|x| x.eq_ignore_ascii_case("mps")))
                .then(|| path.file_stem().map(|s| s.to_string_lossy().into_owned()))
                .flatten()
        })
        .collect();
    names.sort();
    let mut candidates: Vec<(String, MapFile)> = Vec::new();
    let mut first_error: Option<String> = None;
    for name in &names {
        let bytes = match crate::deployment_files::read_map_file(root, name) {
            Some(bytes) => bytes,
            None => continue,
        };
        match MapFile::parse(&bytes) {
            Ok(map) => candidates.push((name.clone(), map)),
            Err(error) => {
                first_error.get_or_insert_with(|| format!("{name}.mps: {error}"));
            }
        }
    }
    let sys_rel = crate::deployment_files::remap_basic_path("Data/BasicData/SysDatabase.dat", folder);
    let position = crate::deployment_files::read_file(root, &sys_rel)
        .and_then(|bytes| DataBaseDat::parse(&bytes).ok())
        .and_then(|db| starting_position(&db));
    choose(&candidates, position.as_ref()).ok_or_else(|| format!(
        "no parseable map in {} ({} candidates){}",
        dir.display(), names.len(),
        first_error.map(|e| format!("; first error: {e}")).unwrap_or_default()))
}

/// The reconciliation itself, split from file loading for tests.
/// `candidates` are `(stem, map)` pairs in alphabetical order.
fn choose(candidates: &[(String, MapFile)], position: Option<&StartPosition>) -> Option<InitialStart> {
    let mut best: Option<(i64, &str, &MapFile)> = None;
    for (name, map) in candidates {
        if let Some(score) = score(name, map) {
            if best.as_ref().is_none_or(|(s, _, _)| score > *s) {
                best = Some((score, name, map));
            }
        }
    }
    let (_, best_name, best_map) = best?;
    // The position counts only when its map is a real candidate and the
    // hero tile lies inside it; stale editor data must not boot a
    // missing or placeholder map.
    let position_candidate = position.and_then(|pos| {
        candidates.iter()
            .find(|(name, map)| name.eq_ignore_ascii_case(&pos.map_name)
                && score(name, map).is_some()
                && pos.x < map.width && pos.y < map.height)
            .map(|(name, _)| (name.as_str(), pos))
    });
    if let Some((position_name, pos)) = position_candidate {
        if position_name == best_name || !has_title_evidence(best_name, best_map) {
            return Some(InitialStart {
                map_name: position_name.to_string(),
                hero: Some((pos.x, pos.y)),
            });
        }
    }
    Some(InitialStart { map_name: best_name.to_string(), hero: None })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wolfformat::event_command::{EventCommand, MoveRoute};
    use crate::wolfformat::map::{MapEvent, MapPage};

    fn map(events: Vec<MapEvent>) -> MapFile {
        MapFile { v3: true, revision: 211, title: String::new(), tileset_id: 0,
            width: 20, height: 15, layers: vec![vec![0; 300]], events }
    }
    fn event(trigger: i32, types: &[i32]) -> MapEvent {
        MapEvent { event_id: 0, title: String::new(), x: 0, y: 0, pages: vec![MapPage {
            graphic_chip_id: -1, graphic_file: String::new(), graphic_row: 0, graphic_col: 0,
            graphic_opacity: 255, graphic_render_mode: 0, trigger_condition: trigger,
            trigger_switches: [0; 4], trigger_variables: [0; 4], trigger_values: [0; 4],
            commands: types.iter().map(|t| EventCommand { command_type: *t, param_count: 0,
                params: vec![], branch_depth: 0, strings: vec![], route: None }).collect(),
            route: MoveRoute { animation_frequency: 0, move_speed: 0, move_frequency: 0,
                move_route_mode: 0, behavior_options_raw: 0, route_options_raw: 0, steps: vec![] },
            shadow_graphic_id: 0, range_extension_x: 0, range_extension_y: 0,
        }] }
    }

    #[test]
    fn title_choice_map_beats_field_map() {
        let title = map(vec![event(1, &[101, 102, 300])]);
        let field = map(vec![event(0, &[101]); 8]);
        assert!(score("TitleMap", &title) > score("Dungeon", &field));
        assert!(score("タイトル", &title) > score("Map002", &field));
    }

    #[test]
    fn placeholder_never_boots() {
        let mut empty = map(vec![]);
        empty.width = 0;
        empty.height = 0;
        assert_eq!(score("Map000", &empty), None);
    }

    fn position(map_name: &str, x: i32, y: i32) -> StartPosition {
        StartPosition { map_id: 0, map_name: map_name.to_string(), x, y }
    }

    #[test]
    fn position_agreeing_with_title_supplies_hero_tile() {
        let candidates = vec![
            ("Dungeon".to_string(), map(vec![event(0, &[101]); 8])),
            ("TitleMap".to_string(), map(vec![event(1, &[101, 102, 300])])),
        ];
        let start = choose(&candidates, Some(&position("TitleMap", 6, 6))).unwrap();
        assert_eq!(start.map_name, "TitleMap");
        assert_eq!(start.hero, Some((6, 6)));
    }

    #[test]
    fn title_evidence_beats_field_position() {
        // Position names the new-game field map; the title script must
        // still boot and teleport there itself.
        let candidates = vec![
            ("Field".to_string(), map(vec![event(0, &[101]); 8])),
            ("TitleMap".to_string(), map(vec![event(1, &[101, 102, 300])])),
        ];
        let start = choose(&candidates, Some(&position("Field", 3, 4))).unwrap();
        assert_eq!(start.map_name, "TitleMap");
        assert_eq!(start.hero, None);
    }

    #[test]
    fn position_wins_over_weak_scoring() {
        // No title evidence anywhere: the editor start is authoritative
        // even when another field map scores higher on autorun size.
        let busy = map(vec![event(1, &[101; 40])]);
        let start_map = map(vec![event(0, &[101]); 8]);
        let candidates = vec![
            ("Map001".to_string(), busy),
            ("Map002".to_string(), start_map),
        ];
        let start = choose(&candidates, Some(&position("Map002", 7, 8))).unwrap();
        assert_eq!(start.map_name, "Map002");
        assert_eq!(start.hero, Some((7, 8)));
    }

    #[test]
    fn stale_position_falls_back_to_scoring() {
        let candidates = vec![
            ("Map001".to_string(), map(vec![event(0, &[101])])),
        ];
        // Missing map, and a hero tile outside the named map.
        for pos in [position("Gone", 1, 1), position("Map001", 99, 1)] {
            let start = choose(&candidates, Some(&pos)).unwrap();
            assert_eq!(start.map_name, "Map001");
            assert_eq!(start.hero, None);
        }
        assert_eq!(choose(&candidates, None).unwrap().hero, None);
    }

    #[test]
    fn starting_position_reads_type7_row0_and_type0_name() {
        use crate::wolfformat::database::{DbEntry, DbType};
        let db_type = |positions: Vec<u32>, entries: Vec<DbEntry>| DbType {
            data_id_method: 0, data_id_string: None,
            property_positions: positions, entries,
        };
        let mut types = vec![db_type(
            vec![STRING_START, INT_START],
            vec![
                DbEntry { numbers: vec![0], strings: vec!["MapData/TitleMap.mps".into()] },
                DbEntry { numbers: vec![0], strings: vec!["MapData/Field.mps".into()] },
            ],
        )];
        types.resize_with(7, || db_type(vec![], vec![]));
        types.push(db_type(
            vec![INT_START, INT_START + 1, INT_START + 2],
            vec![DbEntry { numbers: vec![1, 3, 4], strings: vec![] }],
        ));
        let db = DataBaseDat { v3: true, types, project_seed: None };
        assert_eq!(starting_position(&db), Some(StartPosition {
            map_id: 1, map_name: "Field".to_string(), x: 3, y: 4,
        }));
        // No position list at all.
        let empty = DataBaseDat { v3: true, types: vec![], project_seed: None };
        assert_eq!(starting_position(&empty), None);
    }

    #[test]
    fn stub_loses_to_real_title_but_beats_plain_field() {
        let stub = map(vec![event(1, &[300, 103])]);
        let title = map(vec![event(1, &[102])]);
        let field = map(vec![event(0, &[101])]);
        assert!(score("TitleMap", &title) > score("Map001", &stub));
        assert!(score("Map001", &stub) > score("Map005", &field));
    }
}
