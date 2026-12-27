//! Headless Wolf RPG runner.
//!
//! Boots a deployment with the same Rust interpreter and compositor the
//! Android app ships (`wolf_native` with its `headless` feature: no SDL,
//! no GLES, no JNI), steps it frame by frame with scripted input, and
//! writes PNG screenshots plus a one-line-per-shot frame statistic. This
//! is how a game is checked on a host machine: does it parse, does the
//! title boot, do messages advance, does the frame change, where does it
//! get stuck.
//!
//! Usage:
//!   wolf-headless <game-dir> [options]
//!
//!   --frames N          frames to run (default 600)
//!   --map NAME          start map without .mps (default: scored boot map)
//!   --script FILE       input script, see README.md
//!   --auto-ok-every N   tap confirm every N frames (0 = off, default 0)
//!   --shot-every N      screenshot every N frames (default 120, 0 = last only)
//!   --out DIR           screenshots and extracted archives go here
//!                       (default: ./wolf-headless-out)
//!   --save-root DIR     where the game may write fields/saves
//!                       (default: <out>/saves, never the game folder)
//!   --seconds N         wall-clock limit (default 120)
//!   --probe-only        parse the deployment, print the summary, exit
//!   --dump-events       print map event pages/commands, exit
//!   --strict            fail on unsupported host operations instead of
//!                       collecting and reporting them
//!   --trace             log host requests (sound/picture/teleport/
//!                       unsupported/blocked changes) to <out>/trace.log
//!   --text-input TEXT   answer for 122 user-input forms (name entry)
//!
//! Exit codes: 0 = ran clean, 2 = runtime error, 3 = deployment unhealthy.

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::time::Instant;

use wolf_native::app::AppState;
use wolf_native::game_session::GameSession;
use wolf_native::input::{KEY_CANCEL, KEY_DOWN, KEY_LEFT, KEY_MENU, KEY_OK, KEY_RIGHT, KEY_SHIFT, KEY_UP};
use wolf_native::png::Image;
use wolf_native::wolfformat::archive::DeploymentArchives;
use wolf_native::wolfformat::probe::{probe_deployment, DeploymentSummary};

struct Options {
    game_dir: PathBuf,
    frames: u64,
    map: Option<String>,
    hero: Option<(i32, i32)>,
    script: Option<PathBuf>,
    auto_ok_every: u64,
    shot_every: u64,
    out: PathBuf,
    save_root: Option<PathBuf>,
    seconds: u64,
    probe_only: bool,
    dump_events: bool,
    dump_common: bool,
    dump_tilesets: bool,
    dump_db: bool,
    strict: bool,
    trace: bool,
    text_input: Option<String>,
}

fn parse_options() -> Result<Options, String> {
    let mut args = std::env::args().skip(1);
    let mut opts = Options {
        game_dir: PathBuf::new(),
        frames: 600,
        map: None,
        hero: None,
        script: None,
        auto_ok_every: 0,
        shot_every: 120,
        out: PathBuf::from("wolf-headless-out"),
        save_root: None,
        seconds: 120,
        probe_only: false,
        dump_events: false,
        dump_common: false,
        dump_tilesets: false,
        dump_db: false,
        strict: false,
        trace: false,
        text_input: None,
    };
    while let Some(arg) = args.next() {
        let mut value = |name: &str| args.next().ok_or_else(|| format!("{name} needs a value"));
        match arg.as_str() {
            "--frames" => opts.frames = value("--frames")?.parse().map_err(|_| "bad --frames")?,
            "--map" => opts.map = Some(value("--map")?),
            "--hero" => {
                let text = value("--hero")?;
                let (x, y) = text.split_once(',').ok_or("bad --hero, want X,Y")?;
                opts.hero = Some((
                    x.trim().parse().map_err(|_| "bad --hero")?,
                    y.trim().parse().map_err(|_| "bad --hero")?,
                ));
            }
            "--script" => opts.script = Some(PathBuf::from(value("--script")?)),
            "--auto-ok-every" => {
                opts.auto_ok_every = value("--auto-ok-every")?.parse().map_err(|_| "bad --auto-ok-every")?
            }
            "--shot-every" => {
                opts.shot_every = value("--shot-every")?.parse().map_err(|_| "bad --shot-every")?
            }
            "--out" => opts.out = PathBuf::from(value("--out")?),
            "--save-root" => opts.save_root = Some(PathBuf::from(value("--save-root")?)),
            "--seconds" => opts.seconds = value("--seconds")?.parse().map_err(|_| "bad --seconds")?,
            "--probe-only" => opts.probe_only = true,
            "--dump-events" => opts.dump_events = true,
            "--dump-common" => opts.dump_common = true,
            "--dump-tilesets" => opts.dump_tilesets = true,
            "--dump-db" => opts.dump_db = true,
            "--strict" => opts.strict = true,
            "--trace" => opts.trace = true,
            "--text-input" => opts.text_input = Some(value("--text-input")?),
            "-h" | "--help" => return Err("usage".into()),
            other if !other.starts_with('-') && opts.game_dir.as_os_str().is_empty() => {
                opts.game_dir = PathBuf::from(other)
            }
            other => return Err(format!("unknown argument {other}")),
        }
    }
    if opts.game_dir.as_os_str().is_empty() {
        return Err("usage".into());
    }
    Ok(opts)
}

/// A deployment root holds `Data/BasicData/Game.dat`, or `.wolf` archives
/// that extract into that shape: one `Data.wolf`, or a split set under
/// `Data/` (`BasicData.wolf`, `Picture.wolf`, ...). Alpha-era layouts
/// keep `Game.dat` in the root beside a loose `Data/`, or pack the whole
/// game into one root archive named after it (`Sample.data`). The
/// argument may also be a parent folder with the game one level down,
/// which is how game zips usually unpack.
fn find_root(dir: &Path) -> Option<PathBuf> {
    let is_root = |p: &Path| {
        p.join("Data/BasicData/Game.dat").is_file()
            || p.join("Data.wolf").is_file()
            || p.join("Game.wolf").is_file()
            || p.join("Data/BasicData.wolf").is_file()
            || (p.join("Game.dat").is_file() && p.join("Data/BasicData").is_dir())
            || ((p.join("Data/BasicData/RPG.dat").is_file()
                || p.join("Data/RPG.dat").is_file())
                && p.join("Data/BasicData").is_dir())
            || std::fs::read_dir(p).is_ok_and(|entries| {
                entries.flatten().any(|entry| {
                    let path = entry.path();
                    path.is_file()
                        && path
                            .extension()
                            .is_some_and(|e| e.eq_ignore_ascii_case("data"))
                        && !path
                            .file_stem()
                            .is_some_and(|stem| stem.eq_ignore_ascii_case("Game"))
                })
            })
    };
    if is_root(dir) {
        return Some(dir.to_path_buf());
    }
    let mut children: Vec<PathBuf> = std::fs::read_dir(dir)
        .ok()?
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.is_dir() && is_root(p))
        .collect();
    children.sort();
    children.into_iter().next()
}

/// Returns a root whose `Data/BasicData/Game.dat` exists, extracting
/// `.wolf` archives under `out` when the deployment ships packed. The
/// game folder itself is never written to.
fn materialise(root: &Path, out: &Path) -> Result<PathBuf, String> {
    if root.join("Data/BasicData/Game.dat").is_file()
        // Alpha layout: loose Data/ with Game.dat in the root; the
        // probe and session read it from there. 1.x layout: RPG.dat
        // instead of Game.dat.
        || (root.join("Game.dat").is_file() && root.join("Data/BasicData").is_dir())
        || ((root.join("Data/BasicData/RPG.dat").is_file()
            || root.join("Data/RPG.dat").is_file())
            && root.join("Data/BasicData").is_dir())
    {
        return Ok(root.to_path_buf());
    }
    let archives = DeploymentArchives::open(root, None)?;
    let dest = out.join("deployment");
    std::fs::create_dir_all(&dest).map_err(|e| e.to_string())?;
    let written = archives.extract_to(&dest, true)?;
    // Loose files beside the archives (fonts in Data/, for one) still count.
    copy_loose(root, &dest)?;
    println!("extracted {written} archive files to {}", dest.display());
    if dest.join("Data/BasicData/Game.dat").is_file()
        || (dest.join("Game.dat").is_file() && dest.join("Data/BasicData").is_dir())
        || ((dest.join("Data/BasicData/RPG.dat").is_file()
            || dest.join("Data/RPG.dat").is_file())
            && dest.join("Data/BasicData").is_dir())
    {
        Ok(dest)
    } else {
        Err("archives extracted but Data/BasicData/Game.dat is still missing".into())
    }
}

fn copy_loose(from: &Path, to: &Path) -> Result<(), String> {
    for entry in std::fs::read_dir(from).map_err(|e| e.to_string())?.flatten() {
        let path = entry.path();
        let name = entry.file_name();
        if path.is_dir() {
            let dest = to.join(&name);
            std::fs::create_dir_all(&dest).map_err(|e| e.to_string())?;
            copy_loose(&path, &dest)?;
        } else if !path.extension().is_some_and(|e| {
            e.eq_ignore_ascii_case("wolf") || e.eq_ignore_ascii_case("data")
        }) {
            let dest = to.join(&name);
            if !dest.exists() {
                std::fs::copy(&path, &dest).map_err(|e| e.to_string())?;
            }
        }
    }
    Ok(())
}

fn print_probe(summary: &DeploymentSummary) {
    println!(
        "title={:?} screen={}x{} tile={} fps={} hero_speed={} event_speed={} hero_stages={:?} event_stages={:?} db={}/{}/{} tilesets={} maptree={} common={} ({} commands) maps={} ok, {} failed, {} events{}",
        summary.title,
        summary.screen_width,
        summary.screen_height,
        summary.tile_size,
        summary.fps,
        summary.hero_move_speed,
        summary.event_move_speed,
        summary.hero_speed_stages,
        summary.event_speed_stages,
        summary.database_types,
        summary.character_database_types,
        summary.system_database_types,
        summary.tilesets,
        summary.map_tree_nodes,
        summary.common_events,
        summary.common_event_commands,
        summary.maps_parsed,
        summary.maps_failed,
        summary.map_events,
        summary.error.as_ref().map(|e| format!(" error={e}")).unwrap_or_default(),
    );
}

/// Boot map and hero start from the shared selection (system database
/// starting position reconciled with title/choice/autorun scoring), not
/// alphabet: alphabetical order boots field maps like `Dungeon` before
/// `TitleMap`.
fn pick_map(root: &Path) -> Result<wolf_native::initial_map::InitialStart, String> {
    let start = wolf_native::initial_map::pick_initial_start(root)?;
    GameSession::open(root, &start.map_name)
        .map_err(|e| format!("initial map {}: {e}", start.map_name))?;
    Ok(start)
}

#[derive(Debug, Clone)]
enum Action {
    Key(i32, bool),
    Click(i32, i32),
    Move(i32, i32),
    /// Start a common event by id, replacing the foreground event. For
    /// reaching screens (battle, menus) that normal play takes long to
    /// walk to; the event runs with its default self variables.
    CallCommon(i32),
}

/// Script lines: `at <frame> key <name> tap|down|up`,
/// `at <frame> click <x> <y>`, `at <frame> move <x> <y>`,
/// `at <frame> call-common <id>`,
/// `every <n> key <name> tap`. `#` starts a comment.
fn parse_script(text: &str) -> Result<Vec<(u64, Option<u64>, Action)>, String> {
    let key_code = |name: &str| match name {
        "ok" | "confirm" | "enter" | "z" => Ok(KEY_OK),
        "cancel" | "x" | "esc" => Ok(KEY_CANCEL),
        "up" => Ok(KEY_UP),
        "down" => Ok(KEY_DOWN),
        "left" => Ok(KEY_LEFT),
        "right" => Ok(KEY_RIGHT),
        "menu" | "c" => Ok(KEY_MENU),
        "shift" => Ok(KEY_SHIFT),
        other => Err(format!("unknown key {other}")),
    };
    let mut out = Vec::new();
    for (index, line) in text.lines().enumerate() {
        let line = line.split('#').next().unwrap_or("").trim();
        if line.is_empty() {
            continue;
        }
        let bad = |what: &str| format!("script line {}: {what}", index + 1);
        let parts: Vec<&str> = line.split_whitespace().collect();
        let (at, every, rest) = match parts.as_slice() {
            ["at", frame, rest @ ..] => (
                frame.parse::<u64>().map_err(|_| bad("bad frame"))?,
                None,
                rest,
            ),
            ["every", n, rest @ ..] => {
                let n = n.parse::<u64>().map_err(|_| bad("bad interval"))?;
                if n == 0 {
                    return Err(bad("interval must be positive"));
                }
                (n, Some(n), rest)
            }
            _ => return Err(bad("expected `at <frame> ...` or `every <n> ...`")),
        };
        let action = match rest {
            ["key", name, "tap"] => {
                // A tap is down this frame, up the next; both halves are
                // scheduled so `every` taps do not stick.
                out.push((at, every, Action::Key(key_code(name)?, true)));
                out.push((at + 1, every, Action::Key(key_code(name)?, false)));
                continue;
            }
            ["key", name, "down"] => Action::Key(key_code(name)?, true),
            ["key", name, "up"] => Action::Key(key_code(name)?, false),
            ["click", x, y] => Action::Click(
                x.parse().map_err(|_| bad("bad x"))?,
                y.parse().map_err(|_| bad("bad y"))?,
            ),
            ["move", x, y] => Action::Move(
                x.parse().map_err(|_| bad("bad x"))?,
                y.parse().map_err(|_| bad("bad y"))?,
            ),
            ["call-common", id] => Action::CallCommon(
                id.parse().map_err(|_| bad("bad common event id"))?,
            ),
            _ => return Err(bad("expected key/click/move/call-common")),
        };
        out.push((at, every, action));
    }
    Ok(out)
}

fn apply(state: &mut AppState, action: &Action) {
    match action {
        Action::Key(code, true) => state.input.key_down(*code),
        Action::Key(code, false) => state.input.key_up(*code),
        Action::Click(x, y) => {
            state.input.pointer_motion_game(*x, *y);
            state.input.set_button(1, true);
        }
        Action::Move(x, y) => state.input.pointer_motion_game(*x, *y),
        Action::CallCommon(id) => {
            if !state.interpreter.start_common_event(*id) {
                eprintln!("call-common: no common event {id}");
            }
        }
    }
}

/// Frame fingerprint: FNV-1a over the pixels, non-black share, and a
/// coarse distinct-colour count. Enough to tell black/stuck/changing
/// apart in a log without opening the screenshot.
fn frame_stats(image: &Image) -> (u64, f64, usize) {
    let mut hash = 0xcbf29ce484222325u64;
    let mut non_black = 0usize;
    let mut colours = HashSet::new();
    for pixel in image.rgba.chunks_exact(4) {
        for byte in pixel {
            hash = (hash ^ u64::from(*byte)).wrapping_mul(0x100000001b3);
        }
        if pixel[0] > 8 || pixel[1] > 8 || pixel[2] > 8 {
            non_black += 1;
        }
        colours.insert((pixel[0] >> 4, pixel[1] >> 4, pixel[2] >> 4));
    }
    let total = (image.width as usize * image.height as usize).max(1);
    (hash, non_black as f64 * 100.0 / total as f64, colours.len())
}

/// Minimal PNG writer: zlib stored blocks, no compression dependency.
/// Screenshots are for looking at, not for shipping.
fn write_png(path: &Path, image: &Image) -> Result<(), String> {
    fn crc32(bytes: &[u8]) -> u32 {
        let mut crc = 0xffff_ffffu32;
        for byte in bytes {
            crc ^= u32::from(*byte);
            for _ in 0..8 {
                crc = if crc & 1 != 0 { (crc >> 1) ^ 0xedb8_8320 } else { crc >> 1 };
            }
        }
        !crc
    }
    fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], data: &[u8]) {
        out.extend_from_slice(&(data.len() as u32).to_be_bytes());
        out.extend_from_slice(kind);
        out.extend_from_slice(data);
        let mut crc_input = kind.to_vec();
        crc_input.extend_from_slice(data);
        out.extend_from_slice(&crc32(&crc_input).to_be_bytes());
    }
    let mut raw = Vec::with_capacity((image.width as usize * 4 + 1) * image.height as usize);
    for y in 0..image.height as usize {
        raw.push(0); // filter: none
        let start = y * image.width as usize * 4;
        raw.extend_from_slice(&image.rgba[start..start + image.width as usize * 4]);
    }
    let mut zlib = vec![0x78, 0x01];
    let mut adler_a = 1u32;
    let mut adler_b = 0u32;
    for byte in &raw {
        adler_a = (adler_a + u32::from(*byte)) % 65521;
        adler_b = (adler_b + adler_a) % 65521;
    }
    for (index, block) in raw.chunks(65535).enumerate() {
        let last = (index + 1) * 65535 >= raw.len();
        zlib.push(u8::from(last));
        zlib.extend_from_slice(&(block.len() as u16).to_le_bytes());
        zlib.extend_from_slice(&(!(block.len() as u16)).to_le_bytes());
        zlib.extend_from_slice(block);
    }
    zlib.extend_from_slice(&((adler_b << 16) | adler_a).to_be_bytes());

    let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut ihdr = Vec::new();
    ihdr.extend_from_slice(&image.width.to_be_bytes());
    ihdr.extend_from_slice(&image.height.to_be_bytes());
    ihdr.extend_from_slice(&[8, 6, 0, 0, 0]); // 8-bit RGBA
    chunk(&mut png, b"IHDR", &ihdr);
    chunk(&mut png, b"IDAT", &zlib);
    chunk(&mut png, b"IEND", &[]);
    std::fs::write(path, png).map_err(|e| format!("{}: {e}", path.display()))
}

fn run(opts: &Options) -> i32 {
    let Some(found) = find_root(&opts.game_dir) else {
        eprintln!("no Wolf deployment under {}", opts.game_dir.display());
        return 3;
    };
    if let Err(error) = std::fs::create_dir_all(&opts.out) {
        eprintln!("{}: {error}", opts.out.display());
        return 3;
    }
    let root = match materialise(&found, &opts.out) {
        Ok(root) => root,
        Err(error) => {
            eprintln!("{error}");
            return 3;
        }
    };
    let summary = probe_deployment(&root.join("Data"));
    print_probe(&summary);
    if opts.probe_only {
        return if summary.is_healthy() { 0 } else { 3 };
    }
    let (map, hero_start) = match &opts.map {
        Some(map) => (map.clone(), opts.hero),
        None => match pick_map(&root) {
            Ok(start) => (start.map_name, opts.hero.or(start.hero)),
            Err(error) => {
                eprintln!("{error}");
                return 3;
            }
        },
    };
    let (width, height) = (
        if summary.screen_width > 0 { summary.screen_width } else { 640 },
        if summary.screen_height > 0 { summary.screen_height } else { 480 },
    );
    println!("map={map} hero_start={hero_start:?} viewport={width}x{height} frames={}", opts.frames);

    if opts.dump_tilesets {
        let path = root.join("Data/BasicData/TileSetData.dat");
        let bytes = match std::fs::read(&path) {
            Ok(bytes) => bytes,
            Err(error) => { eprintln!("{error}"); return 3; }
        };
        match wolf_native::wolfformat::tileset::TileSetData::parse(&bytes) {
            Ok(parsed) => {
                println!("tilesets v3={} revision={} count={}", parsed.v3, parsed.revision, parsed.tilesets.len());
                for (index, tileset) in parsed.tilesets.iter().enumerate() {
                    let blocked = tileset.tile_passability.iter().filter(|e| e.fully_blocked()).count();
                    let counter = tileset.tile_passability.iter().filter(|e| e.counter_enabled).count();
                    println!("tileset {index} {:?} base={:?} autos={} passability={} fully_blocked={blocked} counter={counter} first_raw={:?}",
                        tileset.title, tileset.base_tileset_file, tileset.auto_tile_files.len(),
                        tileset.tile_passability.len(),
                        tileset.tile_passability.iter().take(96).map(|e| e.raw).collect::<Vec<_>>());
                    println!("  autotile passability raw={:?} files={:?}",
                        tileset.tile_passability.iter().skip(tileset.tile_passability.len().saturating_sub(tileset.auto_tile_files.len() + 1)).map(|e| e.raw).collect::<Vec<_>>(),
                        tileset.auto_tile_files);
                    println!("  tag_numbers={:?}", tileset.tag_numbers);
                }
                return 0;
            }
            Err(error) => { eprintln!("{error}"); return 3; }
        }
    }
    if opts.dump_db {
        let db = wolf_native::interpreter::database::Database::load(&root.join("Data"));
        for (name, kind) in [
            ("changeable", wolf_native::interpreter::database::Kind::Changeable),
            ("system", wolf_native::interpreter::database::Kind::System),
            ("user", wolf_native::interpreter::database::Kind::User),
        ] {
            let Some(bank) = db.bank(kind) else { continue };
            for (index, type_state) in bank.types.iter().enumerate() {
                println!("db {name} type {index} {:?} fields={:?} entries={}",
                    type_state.name, type_state.field_names, type_state.entries.len());
                for (entry_index, entry) in type_state.entries.iter().enumerate() {
                    println!("  entry {entry_index} {:?} numbers={:?} strings={:?}",
                        type_state.entry_names.get(entry_index), entry.numbers, entry.strings);
                }
            }
        }
        return 0;
    }
    if opts.dump_common {
        let path = root.join("Data/BasicData/CommonEvent.dat");
        let bytes = match std::fs::read(&path) {
            Ok(bytes) => bytes,
            Err(error) => { eprintln!("{error}"); return 3; }
        };
        match wolf_native::wolfformat::common_event::CommonEventDat::parse(&bytes) {
            Ok(parsed) => {
                for event in &parsed.events {
                    println!("common {} {:?} run={} cond_var={:?} cond_value={:?} commands={}",
                        event.id, event.title, event.run_condition,
                        event.condition_variable, event.condition_value, event.commands.len());
                    for (pc, command) in event.commands.iter().enumerate() {
                        println!("  {pc}: opcode={} params={:?} strings={:?} depth={}",
                            command.command_type, command.params, command.strings, command.branch_depth);
                    }
                }
                return 0;
            }
            Err(error) => { eprintln!("{error}"); return 3; }
        }
    }
    if opts.dump_events {
        let bytes = match std::fs::read(root.join(format!("Data/MapData/{map}.mps"))) {
            Ok(bytes) => bytes,
            Err(error) => { eprintln!("{error}"); return 3; }
        };
        match wolf_native::wolfformat::map::MapFile::parse(&bytes) {
            Ok(parsed) => {
                println!("map {map} {}x{} tileset={} events={}", parsed.width, parsed.height, parsed.tileset_id, parsed.events.len());
                for (layer_index, layer) in parsed.layers.iter().enumerate() {
                    let mut counts = std::collections::HashMap::new();
                    for raw in layer { *counts.entry(*raw).or_insert(0usize) += 1; }
                    let mut top: Vec<_> = counts.into_iter().collect();
                    top.sort_by_key(|(_, count)| std::cmp::Reverse(*count));
                    println!("layer {layer_index} top chips {:?}", &top[..top.len().min(12)]);
                            for y in 0..parsed.height {
                                let row: Vec<i32> = (0..parsed.width).map(|x| layer[(y * parsed.width + x) as usize]).collect();
                                println!("  L{layer_index} y{y}: {row:?}");
                            }
                }
                for event in &parsed.events {
                    for (index, page) in event.pages.iter().enumerate() {
                        println!("event {} {:?} at {},{} page {index} trigger={} graphic={:?} cond vars={:?} values={:?} switches={:?}",
                            event.event_id, event.title, event.x, event.y, page.trigger_condition,
                            page.graphic_file, page.trigger_variables, page.trigger_values, page.trigger_switches);
                        for (pc, command) in page.commands.iter().enumerate() {
                            println!("  {pc}: opcode={} params={:?} strings={:?} depth={}",
                                command.command_type, command.params, command.strings, command.branch_depth);
                        }
                    }
                }
                return 0;
            }
            Err(error) => { eprintln!("{error}"); return 3; }
        }
    }
    let mut session = match GameSession::open(&root, &map) {
        Ok(session) => session,
        Err(error) => {
            eprintln!("session: {error}");
            return 3;
        }
    };
    if let Some((x, y)) = hero_start {
        session.set_hero(x, y);
    }
    let mut state = AppState::new(width, height).with_session(session);
    state.input.resize_window(width, height);
    if let Err(error) = state.initialize_gameplay(&root.join("Data")) {
        eprintln!("gameplay: {error}");
        return 3;
    }
    let save_root = opts.save_root.clone().unwrap_or_else(|| opts.out.join("saves"));
    if let Err(error) = std::fs::create_dir_all(&save_root) {
        eprintln!("{}: {error}", save_root.display());
        return 3;
    }
    state.save_root = Some(save_root);
    state.collect_unsupported = !opts.strict;
    state.text_input = opts.text_input.clone();

    let script = match &opts.script {
        Some(path) => match std::fs::read_to_string(path).map_err(|e| e.to_string()).and_then(|t| parse_script(&t)) {
            Ok(script) => script,
            Err(error) => {
                eprintln!("{error}");
                return 3;
            }
        },
        None => Vec::new(),
    };

    let mut trace_log = if opts.trace {
        std::fs::File::create(opts.out.join("trace.log")).ok()
    } else {
        None
    };
    let mut last_trace_state = String::new();
    let started = Instant::now();
    let mut last_hash = 0u64;
    let mut unchanged_shots = 0u32;
    for frame in 0..opts.frames {
        if started.elapsed().as_secs() > opts.seconds {
            println!("wall-clock limit {}s hit at frame {frame}", opts.seconds);
            break;
        }
        for (at, every, action) in &script {
            let due = match every {
                Some(n) => frame > 0 && frame % n == at % n,
                None => frame == *at,
            };
            if due {
                apply(&mut state, action);
            }
        }
        if opts.auto_ok_every > 0 && frame > 0 && frame % opts.auto_ok_every == 0 {
            state.input.key_down(KEY_OK);
        }
        if opts.auto_ok_every > 0 && frame > 0 && frame % opts.auto_ok_every == 1 {
            state.input.key_up(KEY_OK);
        }
        // A click is a press; release it next frame so menus see an edge.
        let mut host = state.step_native(&[]);
        let picture_trace: Vec<String> = host
            .pictures
            .iter()
            .map(|spec| {
                format!(
                    "picture slot={} name={:?} at {},{} option={} window={:?} \
                     opacity={} zoom={}x{} angle={} pattern={}/{}x{}",
                    spec.slot, spec.name, spec.x, spec.y, spec.option, spec.window_size,
                    spec.opacity, spec.zoom_x, spec.zoom_y, spec.angle_tenths,
                    spec.pattern, spec.columns, spec.rows
                )
            })
            .collect();
        if let Some(session) = state.session.as_mut() {
            if let Some(message) = host.message.take() {
                session.set_message(Some(message));
            }
            if host.pictures_changed {
                let mut existing = Vec::new();
                for spec in host.pictures.drain(..) {
                    existing.retain(|s: &wolf_native::picture::PictureSpec| s.slot != spec.slot);
                    if !spec.name.is_empty() {
                        existing.push(spec);
                    }
                }
                if let Err(error) = session.set_pictures(&existing) {
                    eprintln!("pictures: {error}");
                    return 2;
                }
            }
        }
        if let Some(log) = trace_log.as_mut() {
            use std::io::Write as _;
            let state_line = format!(
                "map={:?} hero={:?} party={:?} events={:?} walkable={:?} cells={:?} banned={:?} move_banned={:?} blocked={} finished={}",
                state.session.as_ref().map(|s| s.map_name()),
                state.session.as_ref().map(|s| s.hero_tile()),
                state.party_members(),
                state.event_pixel_positions(),
                state.session.as_ref().map(|s| {
                    let (hx, hy) = s.hero_tile();
                    [
                        s.walkable(hx, hy - 1, 0, -1),
                        s.walkable(hx, hy + 1, 0, 1),
                        s.walkable(hx - 1, hy, -1, 0),
                        s.walkable(hx + 1, hy, 1, 0),
                    ]
                }),
                state.session.as_ref().map(|s| {
                    let (hx, hy) = s.hero_tile();
                    [s.cell_debug(hx, hy - 1), s.cell_debug(hx, hy + 1),
                     s.cell_debug(hx - 1, hy), s.cell_debug(hx + 1, hy)]
                }),
                host.banned_keys,
                host.movement_banned_keys,
                match state.interpreter.blocking() {
                    Some(wolf_native::interpreter::Blocking::Wait { .. }) => "Wait".to_string(),
                    other => format!("{other:?}"),
                },
                state.interpreter.is_finished(),
            );
            let mut parts: Vec<String> = Vec::new();
            if state_line != last_trace_state {
                parts.push(state_line.clone());
                last_trace_state = state_line;
            }
            for command in &host.sound_commands {
                parts.push(format!("sound params={:?} strings={:?}", command.params, command.strings));
            }
            if host.pictures_changed {
                parts.extend(picture_trace.iter().cloned());
            }
            if host.teleports > 0 {
                parts.push(format!("teleports={}", host.teleports));
            }
            for operation in &host.unsupported_ops {
                parts.push(format!("unsupported {operation}"));
            }
            if let Some(message) = &host.message {
                parts.push(format!("message {message:?}"));
            }
            if !parts.is_empty() {
                let _ = writeln!(log, "frame {frame}: {}", parts.join(" | "));
            }
        }
        state.input.set_button(1, false);
        if let Some(error) = &state.runtime_error {
            eprintln!("runtime error at frame {frame}: {error}");
            println!("{}", state.gameplay_diagnostics());
            return 2;
        }
        let shot = frame + 1 == opts.frames
            || (opts.shot_every > 0 && frame > 0 && frame % opts.shot_every == 0);
        if shot {
            match state.render(width, height) {
                Some((image, _)) => {
                    let path = opts.out.join(format!("frame-{frame:06}.png"));
                    if let Err(error) = write_png(&path, &image) {
                        eprintln!("{error}");
                        return 3;
                    }
                    let (hash, non_black, colours) = frame_stats(&image);
                    if hash == last_hash {
                        unchanged_shots += 1;
                    } else {
                        unchanged_shots = 0;
                    }
                    last_hash = hash;
                    println!(
                        "frame {frame}: {} hash={hash:016x} non-black={non_black:.1}% colours~{colours} map={:?} blocked={:?} finished={}",
                        path.display(),
                        state.session.as_ref().map(|s| s.map_name()),
                        state.interpreter.blocking(),
                        state.interpreter.is_finished(),
                    );
                }
                None => println!("frame {frame}: no session frame"),
            }
        }
        if state.quit_requested() {
            println!("game asked to quit at frame {frame}");
            break;
        }
    }
    println!(
        "done: {} frames in {:.1}s, unchanged shots in a row: {unchanged_shots}",
        state.frames(),
        started.elapsed().as_secs_f64()
    );
    if !state.unsupported_ops.is_empty() {
        println!("unsupported operations hit ({}):", state.unsupported_ops.len());
        for operation in &state.unsupported_ops {
            println!("  - {operation}");
        }
    }
    println!("{}", state.gameplay_diagnostics());
    0
}

fn main() {
    let code = match parse_options() {
        Ok(opts) => run(&opts),
        Err(error) => {
            if error != "usage" {
                eprintln!("{error}");
            }
            eprintln!("usage: wolf-headless <game-dir> [--frames N] [--map NAME] [--script FILE] [--auto-ok-every N] [--shot-every N] [--out DIR] [--save-root DIR] [--seconds N] [--probe-only] [--strict]");
            3
        }
    };
    std::process::exit(code);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn find_root_recognises_split_and_alpha_layouts() {
        let base = std::env::temp_dir().join(format!("wolf-headless-root-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        // Split archives: Data/{BasicData,Picture,Script,Sound}.wolf.
        let split = base.join("split");
        std::fs::create_dir_all(split.join("Data")).unwrap();
        for name in ["BasicData", "Picture", "Script", "Sound"] {
            std::fs::write(split.join(format!("Data/{name}.wolf")), b"x").unwrap();
        }
        assert_eq!(find_root(&split), Some(split.clone()));
        // Alpha loose layout: Game.dat in the root, loose Data/.
        let alpha = base.join("alpha");
        std::fs::create_dir_all(alpha.join("Data/BasicData")).unwrap();
        std::fs::write(alpha.join("Game.dat"), b"x").unwrap();
        assert_eq!(find_root(&alpha), Some(alpha.clone()));
        // One root archive named after the game.
        let packed = base.join("packed");
        std::fs::create_dir_all(&packed).unwrap();
        std::fs::write(packed.join("Sample.data"), b"x").unwrap();
        std::fs::write(packed.join("Game.exe"), b"x").unwrap();
        assert_eq!(find_root(&packed), Some(packed.clone()));
        // A parent folder with the game one level down.
        assert_eq!(find_root(&base), Some(alpha));
        std::fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn script_parses_taps_clicks_and_intervals() {
        let script = parse_script("# title\nat 10 key ok tap\nevery 30 key down tap\nat 5 click 100 200\n").unwrap();
        assert_eq!(script.len(), 5);
        assert!(matches!(script[0].2, Action::Key(KEY_OK, true)));
        assert!(matches!(script[1].2, Action::Key(KEY_OK, false)));
        assert_eq!(script[2].1, Some(30));
        assert!(parse_script("at x key ok tap").is_err());
        assert!(parse_script("at 1 key nope tap").is_err());
    }

    #[test]
    fn png_writer_emits_a_valid_header() {
        let dir = std::env::temp_dir().join(format!("wolf-headless-png-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("shot.png");
        let mut image = Image::new(2, 2);
        image.rgba = vec![255, 0, 0, 255, 0, 255, 0, 255, 0, 0, 255, 255, 9, 9, 9, 255];
        write_png(&path, &image).unwrap();
        let bytes = std::fs::read(&path).unwrap();
        assert_eq!(&bytes[..8], b"\x89PNG\r\n\x1a\n");
        // Round-trip through the engine's own decoder.
        let decoded = wolf_native::png::decode(&bytes).unwrap();
        assert_eq!(decoded.rgba, image.rgba);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
