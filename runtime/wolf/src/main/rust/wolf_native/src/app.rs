//! The Rust-owned frame loop.
//!
//! This is the structural change the whole task exists for: one loop reads the
//! SDL event queue, updates the interpreter, and presents the frame. Previously
//! the Android view hierarchy owned input and a `GLSurfaceView` owned rendering,
//! and the two never met — which is why touch could not reach the game and the
//! mouse-driven title menu was inoperable.
//!
//! The loop is written as a pure state machine ([`AppState`]) plus a thin driver,
//! so the sequencing (event → input → interpreter → frame) can be tested without
//! a window or a GL context.

use crate::game_session::GameSession;
use crate::input::{wolf_key_for_scancode, InputState};
use crate::interpreter::Interpreter;
use crate::png::Image;
use crate::sdl_event::AppEvent;

/// What the loop wants the platform layer to do after a step.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StepOutcome {
    /// Keep running.
    Continue,
    /// The window asked to close.
    Quit,
}

/// Everything the loop owns.
/// 290 picture pattern switch: cycle `pattern` between start/end,
/// one step every `duration` frames; round-trip reverses at the ends.
struct PatternEffect {
    start: i32,
    end: i32,
    current: i32,
    timer: i32,
    duration: i32,
    round_trip: bool,
    direction: i32,
    /// Type 8: run once, then restore the picture's own pattern.
    once: bool,
    restore: i32,
}

/// Whether a conversion filter (290 types 21-24 and 26) applies to
/// this picture: the manual bars string pictures, shapes and video,
/// and a window frame is not a file sheet either.
fn picture_takes_filter(picture: &crate::picture::PictureSpec) -> bool {
    if picture.display_type == 4
        || picture.name.starts_with("@text:")
        || picture.name.starts_with("@shape:")
    {
        return false;
    }
    let lower = picture.name.to_ascii_lowercase();
    ![".mp4", ".ogv", ".avi", ".mpg", ".mpeg", ".webm"]
        .iter()
        .any(|ext| lower.ends_with(ext))
}

/// A running show/move/erase tween (処理時間): the spec in
/// `picture_specs` holds the current interpolated values, this holds
/// where it started and where it is going. Erase tweens fade opacity
/// to zero and remove the slot at the end.
struct PictureTween {
    from: crate::picture::PictureSpec,
    to: crate::picture::PictureSpec,
    total: i32,
    left: i32,
    delay: i32,
    erase_after: bool,
}

struct EventActorState {
    actor: crate::move_route::ActorState,
    page_index: Option<usize>,
    cooldown: i32,
    custom_route_done: bool,
    departed: bool,
}

#[derive(Default)]
struct EventSelfBank {
    numbers: std::collections::HashMap<i32, i32>,
    strings: std::collections::HashMap<i32, String>,
}


#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SaveAction {
    Save,
    Load,
}

#[derive(Debug, Clone)]
struct SaveSlotInfo {
    slot: i32,
    occupied: bool,
    official: bool,
    label: String,
}

enum SaveSelectionResult {
    Pending,
    Cancelled,
    Confirmed(SaveAction, i32),
}

/// Host save/load selection (220), mirroring the Kotlin `WolfSaveLoadUi`:
/// Save/Load first, then a paged slot list.
struct SaveSelection {
    slots: Vec<SaveSlotInfo>,
    action: Option<SaveAction>,
    action_cursor: usize,
    cursor: usize,
}

impl SaveSelection {
    const PAGE_SIZE: usize = 10;

    fn new(slots: Vec<SaveSlotInfo>) -> Self {
        Self {
            slots,
            action: None,
            action_cursor: 0,
            cursor: 0,
        }
    }

    fn lines(&self) -> Vec<String> {
        match self.action {
            None => ["Save", "Load"]
                .iter()
                .enumerate()
                .map(|(index, label)| {
                    let marker = if index == self.action_cursor { ">" } else { " " };
                    format!("{marker} {label}")
                })
                .collect(),
            Some(_) => {
                let start = self.cursor / Self::PAGE_SIZE * Self::PAGE_SIZE;
                self.slots
                    .iter()
                    .enumerate()
                    .skip(start)
                    .take(Self::PAGE_SIZE)
                    .map(|(index, info)| {
                        let marker = if index == self.cursor { ">" } else { " " };
                        if info.occupied {
                            let suffix = if info.official { " [official]" } else { "" };
                            format!("{marker} {}: {}{suffix}", info.slot, info.label)
                        } else {
                            format!("{marker} {}: empty", info.slot)
                        }
                    })
                    .collect()
            }
        }
    }

    fn on_key(&mut self, key: i32) -> SaveSelectionResult {
        // WOLF key ids: 2 down, 4 left, 6 right, 8 up, 10 confirm,
        // 11 cancel, 20 pointer.
        match self.action {
            None => match key {
                8 | 2 | 4 | 6 => {
                    self.action_cursor = 1 - self.action_cursor;
                    SaveSelectionResult::Pending
                }
                10 | 20 => {
                    let action = if self.action_cursor == 0 {
                        SaveAction::Save
                    } else {
                        SaveAction::Load
                    };
                    self.action = Some(action);
                    self.cursor = if action == SaveAction::Load {
                        self.slots
                            .iter()
                            .position(|info| info.occupied)
                            .unwrap_or(0)
                    } else {
                        0
                    };
                    SaveSelectionResult::Pending
                }
                11 => SaveSelectionResult::Cancelled,
                _ => SaveSelectionResult::Pending,
            },
            Some(action) => {
                let count = self.slots.len();
                match key {
                    8 if count > 0 => {
                        self.cursor = (self.cursor + count - 1) % count;
                        SaveSelectionResult::Pending
                    }
                    2 if count > 0 => {
                        self.cursor = (self.cursor + 1) % count;
                        SaveSelectionResult::Pending
                    }
                    4 if count > 0 => {
                        self.cursor = self.cursor.saturating_sub(Self::PAGE_SIZE);
                        SaveSelectionResult::Pending
                    }
                    6 if count > 0 => {
                        self.cursor =
                            (self.cursor + Self::PAGE_SIZE).min(count - 1);
                        SaveSelectionResult::Pending
                    }
                    10 | 20 => {
                        let info = &self.slots[self.cursor];
                        if action == SaveAction::Load && !info.occupied {
                            SaveSelectionResult::Pending
                        } else {
                            SaveSelectionResult::Confirmed(action, info.slot)
                        }
                    }
                    11 => {
                        self.action = None;
                        SaveSelectionResult::Pending
                    }
                    _ => SaveSelectionResult::Pending,
                }
            }
        }
    }
}

pub struct AppState {
    pub input: InputState,
    pub interpreter: Interpreter,
    /// Last presented frame's identity, so the presenter can skip re-uploading an
    /// unchanged frame.
    frame_version: u64,
    quit_requested: bool,
    /// Events applied since the last frame, for diagnostics.
    events_applied: u64,
    /// Frames presented since start.
    frames: u64,
    /// The renderer session. When present, the loop composes real frames instead
    /// of presenting black; absent means the map could not be loaded.
    /// Last fatal runtime failure. The driver must surface it before shutting down.
    pub runtime_error: Option<String>,
    /// Original-engine route requests whose current-event target does not exist.
    #[cfg(all(not(test), not(feature = "headless")))]
    audio_mixer: Option<crate::audio_output::AudioMixer>,
    pub map_transform: crate::map_transform::MapTransform,
    pub map_shake: crate::map_shake::MapShake,
    /// Screen tone/transition state (151/160-162); survives map changes
    /// so fade-out, teleport, fade-in keeps its tone.
    pub screen_effects: crate::screen_effect::ScreenEffects,
    /// Resolved transition masks by id, misses included: parallel events
    /// re-select the same transition every frame in some games.
    transition_masks: std::collections::HashMap<i32, Option<crate::screen_effect::MaskSource>>,
    /// Last presented frame, captured by transition prepare (161).
    last_frame: Option<Image>,
    /// ProFeature screenshot paths waiting for the first composed frame.
    pending_pro_screenshots: Vec<String>,
    event_opacities: std::collections::HashMap<i32,u8>,
    /// Live pixel position per map event id (290 shift / 130 move);
    /// absent means the event still sits on its authored tile.
    event_positions: std::collections::HashMap<i32, (i32, i32)>,
    event_directions: std::collections::HashMap<i32, i32>,
    /// 290 toggles by (target, kind): flicker/auto-flash/animation.
    character_toggles: std::collections::HashMap<(i32, i32), i32>,
    /// Shake by target: (frames left, total frames, dx, dy). The sign
    /// alternates from the start, whatever the duration's parity.
    character_shakes: std::collections::HashMap<i32, (i32, i32, i32, i32)>,
    /// Remaining flash frames by target, with total frames and RGB.
    character_flashes: std::collections::HashMap<i32, (i32, i32, [i32; 3])>,
    /// Flicker/auto-flash by (target, kind): (rgb, duration frames,
    /// start frame). Phase runs from the start, not the global clock.
    character_flickers: std::collections::HashMap<(i32, i32), ([i32; 3], i32, u64)>,
    capture_revision: u64,
    /// Cached 124 position-query grids for the current map.
    map_snapshot_cache: Option<(String, crate::frame_host::MapSnapshot)>,
    /// Picture pattern-switch effects by slot.
    picture_pattern_effects: std::collections::HashMap<i32, PatternEffect>,
    /// Running show/move/erase tweens by slot.
    picture_tweens: std::collections::HashMap<i32, PictureTween>,
    /// Last 270 leader graphic applied to the hero, if any.
    hero_graphic_name: Option<String>,
    party_hero_visible: bool,
    saved_party_graphic: Option<Option<String>>,
    saved_party_visible: bool,
    native_event_specs: Vec<(String,i32,i32,u32,u32,i32,i32,i32,bool,i32)>,
    native_follower_specs: Vec<(String, crate::game_session::FollowerSprite)>,
    hero_actor: crate::move_route::ActorState,
    follower_actors: Vec<crate::move_route::ActorState>,
    follower_detached: [bool; 5],
    hero_trail: std::collections::VecDeque<(f32, f32, f32)>,
    event_actors: std::collections::HashMap<i32, EventActorState>,
    parked_events: std::collections::HashMap<
        String,
        std::collections::HashMap<i32, (i32, i32, crate::move_route::ActorState)>,
    >,
    party_members: Vec<Option<String>>,
    party_transparent: bool,
    party_following: bool,
    party_synchro: bool,
    saved_party_members: Option<Vec<Option<String>>>,
    saved_party_transparent: bool,
    saved_party_following: bool,
    applied_hero_graphic: Option<String>,
    pending_route_sounds: Vec<crate::wolfformat::event_command::EventCommand>,
    route_random_state: i32,
    pub save_root: Option<std::path::PathBuf>,
    pub empty_auto_inputs: u64,
    pub empty_picture_effects: u64,
    pub no_target_routes: u64,
    pub hero_route_speed: u16,
    /// 126 input bans, persisted across frames (key polling / movement).
    banned_keys: Vec<i32>,
    movement_banned_keys: Vec<i32>,
    /// Queued answer for the next 122 user-input form.
    pub text_input: Option<String>,
    common_runners: crate::common_runners::CommonRunners,
    map_runners: crate::map_runners::MapRunners,
    gameplay_ready: bool,
    /// Deployment the gameplay data came from, for a title reset
    /// without a renderer session to reopen.
    gameplay_data_dir: Option<std::path::PathBuf>,
    basic_folder: Option<String>,
    event_self_banks: std::collections::HashMap<(String, i32), EventSelfBank>,
    active_map_event: Option<(String, i32)>,
    map_context: String,
    pub event_scheduler: crate::event_scheduler::EventScheduler,
    selected_choice: i32,
    /// Held direction in a choice window and for how many frames,
    /// for Sys15/16 key repeat.
    choice_hold_key: i32,
    choice_hold_frames: i32,
    /// Blocking signature the window layout was snapshot for; parallel
    /// basic-system events rewrite Sys1-4 after a window opens, so the
    /// layout must be captured when it opens, not read live.
    window_layout_key: String,
    last_refused_touch: Option<(i32, i32)>,
    /// Player-touch (trigger 3) events whose area the hero is inside;
    /// they fire on the entry edge only, once per entry.
    inside_player_touch: std::collections::HashSet<i32>,
    pending_player_touch: std::collections::VecDeque<(
        i32,
        Vec<crate::wolfformat::event_command::EventCommand>,
    )>,
    ui_press_edges: u64,
    picture_specs: Vec<crate::picture::PictureSpec>,
    pub session: Option<GameSession>,
    /// See `LoopHost::collect_unsupported`.
    pub collect_unsupported: bool,
    pub unsupported_ops: Vec<String>,
    save_selection: Option<SaveSelection>,
    reserved_common_events: std::collections::VecDeque<crate::interpreter::ReservedCommonEvent>,
    pending_map_event_calls: std::collections::VecDeque<i32>,
    stop_non_picture: bool,
    move_during_event: bool,
    /// Parsed save snapshots shared with frame hosts (save-screen
    /// field reads), and the database field layout they resolve
    /// packed database fields against.
    snapshot_cache: crate::frame_host::SnapshotCache,
    db_positions: Option<std::sync::Arc<Vec<(usize, Vec<Vec<u32>>)>>>,
    /// Play time (Sys29, seconds) carried in by a load, plus the
    /// frame it was carried in at; the live value adds the frames
    /// since, at the session frame rate.
    play_seconds_base: i32,
    play_start_frame: u64,
}


fn direction_of(dx: f32, dy: f32, fallback: crate::move_route::Direction)
    -> crate::move_route::Direction
{
    crate::move_route::Direction::from_delta(dx.signum() as i32, dy.signum() as i32)
        .unwrap_or(fallback)
}

fn step_type_of(direction: crate::move_route::Direction) -> u8 {
    use crate::move_route::Direction;
    match direction {
        Direction::Down => 0,
        Direction::Left => 1,
        Direction::Right => 2,
        Direction::Up => 3,
        Direction::DownLeft => 4,
        Direction::DownRight => 5,
        Direction::UpLeft => 6,
        Direction::UpRight => 7,
    }
}

struct AppRouteWorld {
    tile_size: i32,
    map_size: (i32, i32),
    fps: i32,
    patterns: i32,
    directions: i32,
    move_directions: i32,
    hero_tile: (i32, i32),
    /// Hero half-tile position and 1x1 hitbox, for square occupancy.
    hero_half: (i32, i32),
    hero_square: bool,
    event_tiles: std::collections::HashMap<i32, (i32, i32)>,
    walkable_grid: Vec<[bool; 4]>,
    /// Solid events: id, tile, half-tile position, 1x1 hitbox.
    solid_tiles: Vec<(i32, (i32, i32), (i32, i32), bool)>,
    variables: std::collections::HashMap<i32, i32>,
    strings: std::collections::HashMap<i32, String>,
    random_state: i32,
}

impl crate::move_route::RouteWorld for AppRouteWorld {
    fn tile_size(&self) -> i32 { self.tile_size }
    fn map_size(&self) -> (i32, i32) { self.map_size }
    fn fps(&self) -> i32 { self.fps }
    fn chara_patterns(&self) -> i32 { self.patterns }
    fn chara_directions(&self) -> i32 { self.directions }
    fn move_directions(&self) -> i32 { self.move_directions }
    fn hero_tile(&self) -> (i32, i32) { self.hero_tile }
    fn event_tile(&self, event_id: i32) -> Option<(i32, i32)> {
        self.event_tiles.get(&event_id).copied()
    }
    fn walkable(&self, tile_x: i32, tile_y: i32, dir_x: i32, dir_y: i32) -> bool {
        if tile_x < 0 || tile_y < 0 || tile_x >= self.map_size.0 || tile_y >= self.map_size.1 {
            return false;
        }
        let index = (tile_y * self.map_size.0 + tile_x) as usize;
        let direction = match (dir_x, dir_y) {
            (0, 1) => 0,
            (-1, 0) => 1,
            (1, 0) => 2,
            _ => 3,
        };
        self.walkable_grid.get(index).map_or(true, |cell| cell[direction])
    }
    fn occupied(
        &self,
        tile_x: i32,
        tile_y: i32,
        self_target: crate::move_route::RouteTarget,
    ) -> bool {
        if self_target != crate::move_route::RouteTarget::Hero
            && (tile_x, tile_y) == self.hero_tile
        {
            return true;
        }
        self.solid_tiles.iter().any(|(event_id, tile, _, _)| {
            *tile == (tile_x, tile_y)
                && self_target != crate::move_route::RouteTarget::MapEvent(*event_id)
        })
    }
    fn square_occupied(
        &self,
        half_x: i32,
        half_y: i32,
        self_target: crate::move_route::RouteTarget,
    ) -> bool {
        // A 1x1 hitbox holds the half row above its feet.
        let covers = |at: (i32, i32)| (at.0 - half_x).abs() <= 1 && at.1 == half_y + 1;
        if self_target != crate::move_route::RouteTarget::Hero
            && self.hero_square
            && covers(self.hero_half)
        {
            return true;
        }
        self.solid_tiles.iter().any(|(event_id, _, half, square)| {
            *square
                && covers(*half)
                && self_target != crate::move_route::RouteTarget::MapEvent(*event_id)
        })
    }
    fn resolve_value(&mut self, raw: i32) -> i32 {
        use crate::interpreter::refs::{decode_string_ref, decode_variable_ref};
        if (8_000_000..=8_999_999).contains(&raw) {
            self.random_state = self.random_state
                .wrapping_mul(1_103_515_245)
                .wrapping_add(12_345);
            let roll = ((self.random_state as u32) >> 1) & 0x7FFF_FFFF;
            return (roll % (raw - 8_000_000 + 1) as u32) as i32;
        }
        if (3_000_000..=3_999_999).contains(&raw) {
            let text = self.strings.get(&decode_string_ref(raw))
                .map(String::as_str).unwrap_or("");
            let prefix: String = text.trim_start().chars()
                .take_while(|c| c.is_ascii_digit() || *c == '+' || *c == '-')
                .collect();
            return prefix.parse().unwrap_or(0);
        }
        self.variables.get(&decode_variable_ref(raw)).copied().unwrap_or(0)
    }
    fn random_direction(&mut self) -> crate::move_route::Direction {
        self.random_state = self.random_state
            .wrapping_mul(1_103_515_245)
            .wrapping_add(12_345);
        match ((self.random_state as u32 >> 16) % 4) as usize {
            0 => crate::move_route::Direction::Down,
            1 => crate::move_route::Direction::Left,
            2 => crate::move_route::Direction::Right,
            _ => crate::move_route::Direction::Up,
        }
    }
}

impl AppState {
    pub fn new(game_width: i32, game_height: i32) -> Self {
        Self {
            input: InputState::new(game_width, game_height),
            interpreter: Interpreter::new(60),
            frame_version: 0,
            quit_requested: false,
            events_applied: 0,
            frames: 0,
            runtime_error: None,
            #[cfg(all(not(test), not(feature = "headless")))]
            audio_mixer: None,
            map_transform: crate::map_transform::MapTransform::default(),
            map_shake: crate::map_shake::MapShake::default(),
            screen_effects: crate::screen_effect::ScreenEffects::default(),
            transition_masks: std::collections::HashMap::new(),
            last_frame: None,
            pending_pro_screenshots: Vec::new(),
            event_opacities: std::collections::HashMap::new(),
            event_positions: std::collections::HashMap::new(),
            event_directions: std::collections::HashMap::new(),
            character_toggles: std::collections::HashMap::new(),
            character_shakes: std::collections::HashMap::new(),
            character_flashes: std::collections::HashMap::new(),
            character_flickers: std::collections::HashMap::new(),
            capture_revision: 0,
            map_snapshot_cache: None,
            picture_pattern_effects: std::collections::HashMap::new(),
            picture_tweens: std::collections::HashMap::new(),
            hero_graphic_name: None,
            party_hero_visible: true,
            saved_party_graphic: None,
            saved_party_visible: true,
            native_event_specs: Vec::new(),
            native_follower_specs: Vec::new(),
            hero_actor: crate::move_route::ActorState::new(0.0, 0.0, 1, 4),
            follower_actors: (0..5)
                .map(|_| crate::move_route::ActorState::new(0.0, 0.0, 1, 4))
                .collect(),
            follower_detached: [false; 5],
            hero_trail: std::collections::VecDeque::new(),
            event_actors: std::collections::HashMap::new(),
            parked_events: std::collections::HashMap::new(),
            party_members: vec![None],
            party_transparent: false,
            party_following: true,
            party_synchro: false,
            saved_party_members: None,
            saved_party_transparent: false,
            saved_party_following: true,
            applied_hero_graphic: None,
            pending_route_sounds: Vec::new(),
            route_random_state: 123_456_789,
            save_root: None,
            empty_auto_inputs: 0,
            empty_picture_effects: 0,
            no_target_routes: 0,
            hero_route_speed: 3,
            banned_keys: Vec::new(),
            movement_banned_keys: Vec::new(),
            text_input: None,
            common_runners: crate::common_runners::CommonRunners::default(),
            map_runners: crate::map_runners::MapRunners::default(),
            gameplay_ready: false,
            gameplay_data_dir: None,
            basic_folder: None,
            event_self_banks: std::collections::HashMap::new(),
            active_map_event: None,
            map_context: String::new(),
            event_scheduler: crate::event_scheduler::EventScheduler::default(),
            selected_choice: 0,
            choice_hold_key: 0,
            choice_hold_frames: 0,
            window_layout_key: String::new(),
            last_refused_touch: None,
            inside_player_touch: std::collections::HashSet::new(),
            pending_player_touch: std::collections::VecDeque::new(),
            ui_press_edges: 0,
            picture_specs: Vec::new(),
            session: None,
            collect_unsupported: false,
            unsupported_ops: Vec::new(),
            save_selection: None,
            reserved_common_events: std::collections::VecDeque::new(),
            pending_map_event_calls: std::collections::VecDeque::new(),
            stop_non_picture: false,
            move_during_event: true,
            snapshot_cache: Default::default(),
            db_positions: None,
            play_seconds_base: 0,
            play_start_frame: 0,
        }
    }

    #[cfg(all(not(test), not(feature = "headless")))]
    pub fn disable_audio(&mut self) {
        self.audio_mixer = None;
    }

    #[cfg(all(not(test), not(feature = "headless")))]
    pub fn enable_audio(&mut self) {
        self.audio_mixer = Some(crate::audio_output::AudioMixer::default());
    }

    fn play_sound(&mut self, command: &crate::wolfformat::event_command::EventCommand) -> Result<(), String> {
        // Filename and stop forms need no database; entry forms and
        // variable-valued words read the interpreter's banks.
        let variables = &self.interpreter.variables;
        let strings = &self.interpreter.strings;
        let request = crate::sound_command::resolve(
            command,
            self.interpreter.database(),
            &|raw| {
                variables
                    .get(&crate::interpreter::refs::decode_variable_ref(raw))
                    .copied()
                    .unwrap_or(0)
            },
            &|name| crate::interpreter::text::interpolate(name, variables, strings),
        )?;
        #[cfg(all(not(test), not(feature = "headless")))]
        {
            let root = self.session.as_ref().ok_or("sound requires deployment session")?.deployment_root();
            let mixer = self.audio_mixer.as_mut().ok_or("native audio output is not enabled")?;
            mixer.play(root, &request)
        }
        #[cfg(all(test, not(feature = "headless")))]
        {
            Err(format!("native audio output unavailable in test host: {request:?}"))
        }
        #[cfg(feature = "headless")]
        {
            // Headless runs resolve and validate the sound request, then drop
            // it: there is no audio device, and silence must not fail a run.
            let _ = &request;
            Ok(())
        }
    }

    /// Attaches a renderer session so the loop draws the game.
    pub fn with_session(mut self, session: GameSession) -> Self {
        self.screen_effects.wolf3 = session.wolf3();
        self.interpreter.wolf3 = session.wolf3();
        let map_name = session.map_name().to_string();
        let (px, py) = session.hero_pixel_pos();
        self.hero_actor = crate::move_route::ActorState::new(
            px as f32,
            py as f32,
            crate::move_route::stand_column(session.chara_patterns()),
            session.hero_speed_stage(),
        );
        self.hero_actor.facing =
            crate::move_route::Direction::from_numpad(session.hero_direction())
                .unwrap_or(crate::move_route::Direction::Down);
        self.hero_actor.opacity = i32::from(session.hero_opacity());
        self.hero_actor.square_hitbox = session.hero_square_hitbox();
        for follower in &mut self.follower_actors {
            follower.pixel_x = px as f32;
            follower.pixel_y = py as f32;
            follower.base_pattern_column =
                crate::move_route::stand_column(session.chara_patterns());
            follower.move_speed_setting = session.hero_speed_stage();
        }
        let starting = session.starting_hero_graphic().trim().to_string();
        if !starting.is_empty() {
            self.party_members = vec![Some(starting.clone())];
            self.hero_graphic_name = Some(starting.clone());
            self.applied_hero_graphic = Some(starting);
        }
        self.session = Some(session);
        self.set_map_context(&map_name);
        self.reset_follower_trail();
        self
    }

    /// Starts at most one foreground autorun, preserving a running interpreter.
    /// `read` must use the event's own variable context.
    pub fn start_next_autorun(&mut self, events: &[crate::wolfformat::map::MapEvent],
        read: impl FnMut(i32, i32) -> i32) -> Result<Option<(i32, usize)>, String>
    {
        if !self.interpreter.is_finished() { return Ok(None); }
        self.store_event_self_bank();
        let Some((event, page, selected)) = self.event_scheduler.next_autorun(events, read)? else {
            return Ok(None);
        };
        self.install_event_self_bank(event);
        self.interpreter.start(selected.commands.clone());
        self.event_scheduler.mark_started(event, page);
        Ok(Some((event, page)))
    }

    fn store_event_self_bank(&mut self) {
        use crate::interpreter::refs::{is_self_var_key, is_self_string_key};
        if let Some(context) = self.active_map_event.take() {
            self.event_self_banks.insert(context, EventSelfBank {
                numbers: self.interpreter.variables.iter().filter(|(key, _)| is_self_var_key(**key))
                    .map(|(key, value)| (*key, *value)).collect(),
                strings: self.interpreter.strings.iter().filter(|(key, _)| is_self_string_key(**key))
                    .map(|(key, value)| (*key, value.clone())).collect(),
            });
        }
    }

    fn install_event_self_bank(&mut self, event: i32) {
        use crate::interpreter::refs::{is_self_var_key, is_self_string_key};
        self.interpreter.variables.retain(|key, _| !is_self_var_key(*key));
        self.interpreter.strings.retain(|key, _| !is_self_string_key(*key));
        let context = (self.map_context.clone(), event);
        if let Some(bank) = self.event_self_banks.get(&context) {
            self.interpreter.variables.extend(bank.numbers.iter().map(|(key, value)| (*key, *value)));
            self.interpreter.strings.extend(bank.strings.iter().map(|(key, value)| (*key, value.clone())));
        }
        self.active_map_event = Some(context);
    }

    /// A transfer starts fresh autorun activations but retains each map's self banks.
    pub fn set_map_context(&mut self, map: &str) {
        if self.map_context != map {
            if self.interpreter.is_finished() { self.store_event_self_bank(); }
            self.map_context = map.into();
            self.event_opacities.clear();
            self.event_positions.clear();
            self.event_directions.clear();
            self.event_actors.clear();
            self.hero_actor.route = None;
            self.hero_actor.slip_through = false;
            self.hero_actor.above_hero = false;
            self.hero_actor.fixed_direction = false;
            self.hero_actor.moving = false;
            self.character_toggles.clear();
            self.character_shakes.clear();
            self.character_flashes.clear();
            self.character_flickers.retain(|(target, _), _| *target < 0);
            self.hero_trail.clear();
            self.map_snapshot_cache = None;
            self.native_event_specs.clear();
            self.native_follower_specs.clear();
            self.pending_map_event_calls.clear();
            self.inside_player_touch.clear();
            self.pending_player_touch.clear();
            self.event_scheduler.reset();
            self.sync_hero_actor_from_session();
            self.reset_follower_trail();
            self.ensure_event_actors();
            self.apply_parked_events();
        }
    }

    /// Initializes native gameplay dependencies. Rendering-only sessions do not
    /// implicitly start events or require database assets.
    pub fn initialize_gameplay(&mut self, data_dir: &std::path::Path) -> Result<(), String> {
        self.initialize_gameplay_with_basic(data_dir, None)
    }

    /// [`AppState::initialize_gameplay`] from a `-basic` folder.
    /// System string 73 names the folder in use.
    pub fn initialize_gameplay_with_basic(
        &mut self,
        data_dir: &std::path::Path,
        folder: Option<&str>,
    ) -> Result<(), String> {
        self.interpreter.load_deployment_with_basic(data_dir, folder)?;
        self.gameplay_data_dir = Some(data_dir.to_path_buf());
        self.basic_folder = folder.map(str::to_string);
        self.common_runners = crate::common_runners::CommonRunners::new(&self.interpreter);
        self.interpreter.strings.insert(
            crate::interpreter::refs::sys_var_key(73),
            folder.unwrap_or("BasicData").to_string(),
        );
        self.gameplay_ready = true;
        Ok(())
    }

    pub fn stop_non_picture(&self) -> bool {
        self.stop_non_picture
    }

    pub fn move_during_event(&self) -> bool {
        self.move_during_event
    }

    /// Loading replaces the whole session: queued common-event and
    /// map-event calls from the previous run must not fire, and the
    /// StopNonPic / move-during-event state starts from its defaults.
    fn reset_event_queues(&mut self) {
        self.reserved_common_events.clear();
        self.pending_map_event_calls.clear();
        self.stop_non_picture = false;
        self.move_during_event = true;
        if let Some(session) = self.session.as_mut() {
            session.set_stop_non_picture(false);
        }
    }

    fn start_reserved_or_auto_common_event(&mut self) -> Result<bool, String> {
        if !self.interpreter.is_finished() {
            return Ok(false);
        }
        if let Some(reserved) = self.reserved_common_events.pop_front() {
            self.store_event_self_bank();
            self.active_map_event = None;
            return Ok(self.interpreter.start_reserved_common_event(reserved));
        }
        if let Some(event) = self.common_runners.next_auto(&self.interpreter)? {
            self.store_event_self_bank();
            self.active_map_event = None;
            return Ok(self.interpreter.start_common_event(event.id));
        }
        Ok(false)
    }

    fn start_pending_map_event_call(&mut self) -> Result<bool, String> {
        if !self.interpreter.is_finished() {
            return Ok(false);
        }
        let Some(event_id) = self.pending_map_event_calls.pop_front() else {
            return Ok(false);
        };
        let commands = {
            let Some(session) = self.session.as_ref() else {
                return Ok(false);
            };
            let Some(event) = session
                .map_events()
                .iter()
                .find(|event| event.event_id == event_id)
            else {
                return Ok(false);
            };
            let page = event.active_page(&mut |raw| self.event_variable_value(event_id, raw))?;
            let Some((_, page)) = page else {
                return Ok(false);
            };
            page.commands.clone()
        };
        self.store_event_self_bank();
        self.install_event_self_bank(event_id);
        self.interpreter.start(commands);
        Ok(true)
    }

    /// Composes the frame to present at this viewport size.
    ///
    /// Returns `None` when no session is loaded, in which case the presenter draws
    /// black — which is honest, rather than presenting a stale frame as if it were
    /// current.
    pub fn render(&mut self, width: i32, height: i32) -> Option<(Image, u64)> {
        let session = self.session.as_mut()?;
        let (mut image, version) = session.compose_scene(width, height);
        // Tone/transition post-process on the scene clone; the session
        // cache stays untoned so the next frame starts from the scene.
        // The message/choice overlay draws after, so a dark tone or a
        // transition wipe does not dim dialogue.
        self.screen_effects.apply_to_frame(&mut image);
        session.draw_message_overlay(&mut image);
        self.last_frame = Some(image.clone());
        for rel in std::mem::take(&mut self.pending_pro_screenshots) {
            self.write_pro_screenshot(&rel, &image);
        }
        Some((image, version.wrapping_add(self.screen_effects.version)))
    }

    pub fn game_size(&self) -> (i32, i32) {
        let vp = self.input.viewport();
        (vp.game_width, vp.game_height)
    }

    /// Applies one SDL event to the input state.
    ///
    /// Touch is converted here, once: SDL reports finger coordinates normalised
    /// to the window, so they are scaled to window pixels and then handed to the
    /// same letterbox mapping a mouse event uses. That keeps one conversion path
    /// instead of two that can drift apart.
    pub fn apply_event(&mut self, event: &AppEvent) {
        self.events_applied += 1;
        match event {
            AppEvent::Quit => self.quit_requested = true,
            AppEvent::Resized { width, height } => {
                self.input.resize_window(*width, *height);
            }
            AppEvent::Key {
                scancode,
                down,
                repeat,
            } => {
                if *repeat {
                    return;
                }
                let wolf_key = wolf_key_for_scancode(*scancode);
                if *down {
                    self.input.key_down(wolf_key);
                    self.input
                        .keyboard_down(crate::input::keyboard_code_for_scancode(*scancode));
                } else {
                    self.input.key_up(wolf_key);
                    self.input
                        .keyboard_up(crate::input::keyboard_code_for_scancode(*scancode));
                }
            }
            AppEvent::Motion { x, y } => self.input.pointer_motion(*x, *y),
            AppEvent::Button {
                x,
                y,
                button,
                down,
            } => self.input.pointer_button(*x, *y, *button, *down),
            AppEvent::Finger {
                x,
                y,
                down,
                canceled,
            } => {
                let vp = *self.input.viewport();
                let wx = x * vp.window_width as f32;
                let wy = y * vp.window_height as f32;
                // A finger is the left mouse button: WOLF's picture menus poll for
                // mouse code 20 and nothing else.
                if *canceled {
                    self.input.pointer_button(wx, wy, 1, false);
                } else {
                    self.input.pointer_button(wx, wy, 1, *down);
                }
            }
        }
    }

    fn map_name_for_id(&self, map_id: i32) -> Option<String> {
        if map_id < 0 {
            return None;
        }
        let named = self.interpreter.database()
            .and_then(|db| db.bank(crate::interpreter::database::Kind::System))
            .and_then(|bank| bank.type_at(0))
            .and_then(|type0| {
                if type0.is_string_field(0)
                    && (map_id as usize) < type0.entries.len()
                {
                    let file = type0.read_string(map_id as usize, 0).replace('\\', "/");
                    let stem = file.rsplit('/').next().unwrap_or(&file);
                    let stem = stem.strip_suffix(".mps").unwrap_or(stem);
                    (!stem.trim().is_empty()).then(|| stem.trim().to_string())
                } else {
                    None
                }
            });
        named.or_else(|| Some(format!("Map{map_id:03}")))
    }

    /// Map id -> file stem. Ids index system database type 0, whose first
    /// field is the real file (`MapData/SampleMapA.mps`); numbered
    /// `MapNNN.mps` names are only the fallback. `map_id < 0` stays.
    fn apply_teleport(&mut self, map_id: i32, tx: i32, ty: i32) -> Result<(), String> {
        let named = self.map_name_for_id(map_id);
        let Some(session) = self.session.as_mut() else { return Ok(()) };
        if map_id < 0 {
            session.set_hero(tx, ty);
        } else {
            match named {
                Some(name) => session.teleport_to(&name, tx, ty)?,
                None => session.teleport(map_id, tx, ty)?,
            }
        }
        self.hero_actor.route = None;
        self.hero_actor.moving = false;
        self.sync_hero_actor_from_session();
        self.reset_follower_trail();
        if let Some(map) = self.session.as_ref().map(|session| session.map_name().to_string()) {
            self.set_map_context(&map);
        }
        Ok(())
    }

    /// Applies a batch of events, then runs one frame of the interpreter.
    pub fn step(&mut self, events: &[AppEvent], host: &mut dyn crate::interpreter::Host) {
        for event in events {
            self.apply_event(event);
        }
        if self.quit_requested {
            return;
        }
        self.input.tick();
        self.interpreter.tick_default(host);
        // A teleport takes effect immediately, as in the original engine.
        if let Some((map_id, tx, ty)) = self.interpreter.take_teleport() {
            if let Err(error) = self.apply_teleport(map_id, tx, ty) {
                self.runtime_error = Some(error);
                self.quit_requested = true;
                return;
            }
        }
        if let Some(session) = self.session.as_mut() {
            session.tick();
        }
        self.frames += 1;
    }

    /// Resolves a 160 mask id through system database type 11: the entry
    /// name plus its registered image file when one loads. `None` for a
    /// fade/reuse id or an unresolvable entry, which the screen effects
    /// turn into a crossfade or a procedural pattern.
    fn resolve_transition_mask(
        &mut self,
        params: &[i32],
    ) -> Option<crate::screen_effect::MaskSource> {
        let mask_id = *params.first()?;
        if mask_id < 0 {
            return None;
        }
        if let Some(cached) = self.transition_masks.get(&mask_id) {
            return cached.clone();
        }
        let resolved = self.load_transition_mask(mask_id);
        self.transition_masks.insert(mask_id, resolved.clone());
        resolved
    }

    fn load_transition_mask(
        &self,
        mask_id: i32,
    ) -> Option<crate::screen_effect::MaskSource> {
        use crate::interpreter::database::Kind;
        let database = self.interpreter.database()?;
        let bank = database.bank(Kind::System)?;
        let entry_type = bank.type_at(crate::screen_effect::TRANSITION_TYPE_INDEX)?;
        let entry = usize::try_from(mask_id).ok()?;
        if entry_type.entries.get(entry).is_none() {
            return None;
        }
        let entry_name = entry_type.entry_names.get(entry).cloned().unwrap_or_default();
        let file = if entry_type.is_string_field(0) {
            entry_type.read_string(entry, 0).replace('\\', "/")
        } else {
            String::new()
        };
        let image = if file.trim().is_empty() {
            None
        } else {
            self.session.as_ref().and_then(|session| {
                load_mask_image(session.deployment_root(), file.trim())
            })
        };
        Some(crate::screen_effect::MaskSource { image, entry_name })
    }

    /// Free movement and event triggers while no foreground script runs:
    /// held directions step the hero tile by tile, confirm fires the
    /// action event in front, entering/refusing a cell fires touch events.
    fn control_hero(&mut self) {
        if !self.gameplay_ready || !self.interpreter.is_finished()
            || self.hero_actor.route.is_some()
        {
            return;
        }
        use crate::input::{KEY_CANCEL, KEY_DOWN, KEY_LEFT, KEY_OK, KEY_RIGHT, KEY_UP};
        let held = |key: i32| {
            !self.movement_banned_keys.contains(&key) && self.input.is_key_down(key)
        };
        let eight = self.session.as_ref().is_some_and(|session| session.move_directions() == 8);
        let (mut dx, mut dy) = (0, 0);
        if held(KEY_LEFT) { dx -= 1; }
        if held(KEY_RIGHT) { dx += 1; }
        if held(KEY_UP) { dy -= 1; }
        if held(KEY_DOWN) { dy += 1; }
        if !eight && dx != 0 && dy != 0 {
            // 4-direction movement keeps the vertical axis, as the
            // ordered cardinal input did.
            dx = 0;
        }
        let dir = (dx != 0 || dy != 0).then_some((0, dx, dy));
        let confirm = self.input.is_key_down(KEY_OK) && !self.banned_keys.contains(&KEY_OK);
        let _ = KEY_CANCEL;
        if let Some((event_id, commands)) = self.pending_player_touch.pop_front() {
            self.start_map_event(event_id, commands);
            return;
        }
        let (hero_tile, hero_direction, hero_moving) = match &self.session {
            Some(session) => (session.hero_tile(), session.hero_direction(), session.hero_is_moving()),
            None => return,
        };
        if hero_moving {
            return;
        }
        if let Some((_, dx, dy)) = dir {
            let Some(session) = self.session.as_mut() else { return };
            match session.try_move_hero(dx, dy) {
                Ok(dest) => {
                    self.last_refused_touch = None;
                    if !self.detect_player_touch(dest) {
                        self.fire_trigger(dest, &[4]);
                    }
                }
                Err(dest) => {
                    if self.last_refused_touch != Some(dest) {
                        self.last_refused_touch = Some(dest);
                        self.fire_trigger(dest, &[3]);
                    }
                    self.fire_trigger(dest, &[4]);
                }
            }
        } else if !confirm && self.detect_player_touch(hero_tile) {
            // Entry edge while standing (teleport landing, page change).
        } else if confirm {
            let (hx, hy) = hero_tile;
            let (dx, dy) = crate::move_route::Direction::from_numpad(hero_direction)
                .unwrap_or(crate::move_route::Direction::Down)
                .delta();
            // Action events fire in front, or under the hero for
            // counter/ground triggers.
            if !self.fire_trigger((hx + dx, hy + dy), &[0]) {
                self.fire_trigger((hx, hy), &[0]);
            }
            self.input.consume_key();
        }
    }

    fn start_map_event(
        &mut self,
        event_id: i32,
        commands: Vec<crate::wolfformat::event_command::EventCommand>,
    ) {
        self.store_event_self_bank();
        self.install_event_self_bank(event_id);
        self.interpreter.start(commands);
    }

    /// Player touch fires on the entry edge into each trigger-3 area,
    /// once per entry, in event order; overlapping areas queue instead
    /// of shadowing each other. Returns whether one started.
    fn detect_player_touch(&mut self, tile: (i32, i32)) -> bool {
        let inside: Vec<(i32, Vec<crate::wolfformat::event_command::EventCommand>)> =
            self.trigger_events_at(tile, &[3]);
        let now_inside: std::collections::HashSet<i32> =
            inside.iter().map(|(id, _)| *id).collect();
        for (event_id, commands) in inside {
            if !self.inside_player_touch.contains(&event_id) {
                self.pending_player_touch.push_back((event_id, commands));
            }
        }
        self.inside_player_touch = now_inside;
        if let Some((event_id, commands)) = self.pending_player_touch.pop_front() {
            self.start_map_event(event_id, commands);
            true
        } else {
            false
        }
    }

    /// Starts the first event at `tile` whose active page trigger is in
    /// `triggers` (0 action, 3 player touch, 4 event touch), honouring
    /// page range extension. Returns whether one fired.
    fn fire_trigger(&mut self, tile: (i32, i32), triggers: &[i32]) -> bool {
        if !self.interpreter.is_finished() {
            return false;
        }
        match self.trigger_events_at(tile, triggers).into_iter().next() {
            Some((event_id, commands)) => {
                self.start_map_event(event_id, commands);
                true
            }
            None => false,
        }
    }

    fn trigger_events_at(
        &self,
        tile: (i32, i32),
        triggers: &[i32],
    ) -> Vec<(i32, Vec<crate::wolfformat::event_command::EventCommand>)> {
        let Some(session) = &self.session else { return Vec::new() };
        let variables = self.interpreter.variables.clone();
        let banks = &self.event_self_banks;
        let map = self.map_context.clone();
        let actors = &self.event_actors;
        let tile_size = session.tile_size();
        session.map_events().iter().filter_map(|event| {
            if actors.get(&event.event_id).is_some_and(|state| state.departed) {
                return None;
            }
            let page = event.active_page(&mut |raw| {
                use crate::interpreter::refs::{decode_variable_ref, is_self_var_key};
                let key = decode_variable_ref(raw);
                if is_self_var_key(key) {
                    banks.get(&(map.clone(), event.event_id))
                        .and_then(|bank| bank.numbers.get(&key)).copied().unwrap_or(0)
                } else {
                    variables.get(&key).copied().unwrap_or(0)
                }
            }).ok().flatten()?;
            let (_, page) = page;
            if !triggers.contains(&page.trigger_condition) {
                return None;
            }
            let (event_x, event_y) = actors
                .get(&event.event_id)
                .map(|state| state.actor.tile(tile_size))
                .unwrap_or((event.x, event.y));
            let in_range = (tile.0 - event_x).abs() <= i32::from(page.range_extension_x)
                && (tile.1 - event_y).abs() <= i32::from(page.range_extension_y);
            in_range.then(|| (event.event_id, page.commands.clone()))
        }).collect()
    }

    // --- save / load ----------------------------------------------------

    fn capture_snapshot(&self) -> crate::save_snapshot::Snapshot {
        use crate::interpreter::refs::{is_self_string_key, is_self_var_key};
        let mut self_numbers: Vec<((String, i32), std::collections::HashMap<i32, i32>)> =
            self.event_self_banks
                .iter()
                .map(|(key, bank)| (key.clone(), bank.numbers.clone()))
                .collect();
        let mut self_strings: Vec<((String, i32), std::collections::HashMap<i32, String>)> =
            self.event_self_banks
                .iter()
                .map(|(key, bank)| (key.clone(), bank.strings.clone()))
                .collect();
        if let Some(context) = &self.active_map_event {
            self_numbers.retain(|(key, _)| key != context);
            self_strings.retain(|(key, _)| key != context);
            self_numbers.push((
                context.clone(),
                self.interpreter
                    .variables
                    .iter()
                    .filter(|(key, _)| is_self_var_key(**key))
                    .map(|(key, value)| (*key, *value))
                    .collect(),
            ));
            self_strings.push((
                context.clone(),
                self.interpreter
                    .strings
                    .iter()
                    .filter(|(key, _)| is_self_string_key(**key))
                    .map(|(key, value)| (*key, value.clone()))
                    .collect(),
            ));
        }
        let (chip_settings, chipset_override, overwritten_cells) = self
            .session
            .as_ref()
            .map(|session| session.chip_state())
            .unwrap_or_default();
        let (database_rows, xy_cells) = self
            .interpreter
            .database()
            .map(|database| (database.snapshot_rows(), database.xy_snapshot()))
            .unwrap_or_default();
        // The running common event's selves live in the interpreter
        // banks until its frame pops; a save issued from inside it must
        // carry them, not the stale stored bank.
        let mut common_self: Vec<(
            i32,
            std::collections::HashMap<i32, i32>,
            std::collections::HashMap<i32, String>,
        )> = self
            .interpreter
            .common_self_store
            .iter()
            .map(|(id, (numbers, strings))| (*id, numbers.clone(), strings.clone()))
            .collect();
        if let Some(id) = self.interpreter.current_common_event_id() {
            common_self.retain(|(stored, _, _)| *stored != id);
            common_self.push((
                id,
                self.interpreter
                    .variables
                    .iter()
                    .filter(|(key, _)| is_self_var_key(**key))
                    .map(|(key, value)| (*key, *value))
                    .collect(),
                self.interpreter
                    .strings
                    .iter()
                    .filter(|(key, _)| is_self_string_key(**key))
                    .map(|(key, value)| (*key, value.clone()))
                    .collect(),
            ));
        }
        crate::save_snapshot::Snapshot {
            map_name: self
                .session
                .as_ref()
                .map(|session| session.map_name().to_string())
                .unwrap_or_else(|| self.map_context.clone()),
            hero_tile: self
                .session
                .as_ref()
                .map(|session| session.hero_tile())
                .unwrap_or((0, 0)),
            hero_pixel: self
                .session
                .as_ref()
                .map(|session| session.hero_pixel_pos())
                .unwrap_or((0, 0)),
            hero_facing_row: self
                .session
                .as_ref()
                .map(|session| {
                    let facing = crate::move_route::Direction::from_numpad(
                        session.hero_direction(),
                    )
                    .unwrap_or(crate::move_route::Direction::Down);
                    // Diagonal facings save as row + 4; older saves hold
                    // plain cardinal rows 0..=3.
                    facing.row() as i32 + if facing.is_diagonal() { 4 } else { 0 }
                })
                .unwrap_or(0),
            random_state: self.interpreter.random_state,
            variables: self.interpreter.variables.clone(),
            strings: self.interpreter.strings.clone(),
            banned_keys: self.banned_keys.clone(),
            movement_banned_keys: self.movement_banned_keys.clone(),
            hero_graphic: self.hero_graphic_name.clone(),
            party_hero_visible: self.party_hero_visible,
            pictures: self.picture_specs.clone(),
            event_positions: self.event_positions.clone(),
            event_opacities: self.event_opacities.clone(),
            event_directions: self.event_directions.clone(),
            chip_settings,
            chipset_override,
            overwritten_cells,
            database_rows,
            xy_cells,
            tone: (
                self.screen_effects.tone.red,
                self.screen_effects.tone.green,
                self.screen_effects.tone.blue,
            ),
            event_self_numbers: self_numbers,
            event_self_strings: self_strings,
            common_self,
            party: Some(crate::save_snapshot::PartyState {
                members: self.party_members.clone(),
                transparent: self.party_transparent,
                following: self.party_following,
                synchro: self.party_synchro,
                saved_members: self.saved_party_members.clone(),
                saved_transparent: self.saved_party_transparent,
                saved_following: self.saved_party_following,
            }),
            // Conversion filters live in the session, not the specs;
            // keep the stacks of pictures still shown.
            picture_filters: {
                let mut stacks: Vec<(
                    i32,
                    Vec<crate::picture_effect::PictureFilter>,
                )> = self
                    .session
                    .as_ref()
                    .map(|session| {
                        session
                            .picture_filters()
                            .iter()
                            .filter(|(slot, stack)| {
                                !stack.is_empty()
                                    && self
                                        .picture_specs
                                        .iter()
                                        .any(|picture| picture.slot == **slot)
                            })
                            .map(|(slot, stack)| (*slot, stack.clone()))
                            .collect()
                    })
                    .unwrap_or_default();
                stacks.sort_by_key(|(slot, _)| *slot);
                stacks
            },
        }
    }

    fn apply_snapshot(
        &mut self,
        snapshot: crate::save_snapshot::Snapshot,
    ) -> Result<(), String> {
        if let Some(session) = self.session.as_mut() {
            session.teleport_to(
                &snapshot.map_name,
                snapshot.hero_tile.0,
                snapshot.hero_tile.1,
            )?;
            session.set_hero_pixel_pos(snapshot.hero_pixel.0, snapshot.hero_pixel.1);
            session.set_hero_row(snapshot.hero_facing_row.max(0) as u32);
        }
        self.set_map_context(&snapshot.map_name);
        self.interpreter.stop_run();
        self.reset_event_queues();
        self.active_map_event = None;
        self.play_seconds_base = snapshot
            .variables
            .get(&crate::interpreter::refs::sys_var_key(29))
            .copied()
            .unwrap_or(0)
            .max(0);
        self.play_start_frame = self.frames;
        self.interpreter.variables = snapshot.variables;
        self.interpreter.strings = snapshot.strings;
        self.interpreter.random_state = snapshot.random_state;
        self.interpreter.common_self_store = snapshot
            .common_self
            .into_iter()
            .map(|(id, numbers, strings)| (id, (numbers, strings)))
            .collect();
        if let Some(party) = snapshot.party {
            self.party_members = party.members;
            self.party_transparent = party.transparent;
            self.party_following = party.following;
            self.party_synchro = party.synchro;
            self.saved_party_members = party.saved_members;
            self.saved_party_transparent = party.saved_transparent;
            self.saved_party_following = party.saved_following;
            self.hero_graphic_name = self.party_members.first().cloned().flatten();
        }
        if let Some(database) = self.interpreter.database_mut() {
            database.restore_rows(&snapshot.database_rows);
            database.xy_restore(&snapshot.xy_cells);
        }
        self.banned_keys = snapshot.banned_keys;
        self.movement_banned_keys = snapshot.movement_banned_keys;
        self.picture_specs = snapshot.pictures;
        self.picture_pattern_effects.clear();
        self.picture_tweens.clear();
        // Replace the filter stacks wholesale: an older snapshot with
        // none must not inherit the current session's.
        if let Some(session) = self.session.as_mut() {
            session.set_picture_filters(snapshot.picture_filters.into_iter().collect());
        }
        self.event_positions = snapshot.event_positions;
        self.event_opacities = snapshot.event_opacities;
        self.event_directions = snapshot.event_directions;
        self.event_self_banks.clear();
        for (key, numbers) in snapshot.event_self_numbers {
            self.event_self_banks
                .entry(key)
                .or_default()
                .numbers = numbers;
        }
        for (key, strings) in snapshot.event_self_strings {
            self.event_self_banks
                .entry(key)
                .or_default()
                .strings = strings;
        }
        self.hero_graphic_name = snapshot.hero_graphic.clone();
        self.party_hero_visible = snapshot.party_hero_visible;
        if let Some(session) = self.session.as_mut() {
            if let Some(graphic) = &snapshot.hero_graphic {
                let _ = session.set_hero_graphic(graphic);
            }
            session.set_hero_visible(snapshot.party_hero_visible);
            session.restore_chip_state(
                snapshot.chip_settings,
                snapshot.chipset_override,
                snapshot.overwritten_cells,
            )?;
            session.set_message(None);
            session.set_choices(Vec::new(), 0);
        }
        self.screen_effects.restore_tone(crate::screen_effect::Tone {
            red: snapshot.tone.0,
            green: snapshot.tone.1,
            blue: snapshot.tone.2,
        });
        self.restore_actor_placement();
        self.save_selection = None;
        Ok(())
    }

    /// Save loading replaces hero/event placement in the session and the
    /// legacy maps; route actors must follow or the next route tick would
    /// drag sprites back to their pre-load positions and routes.
    fn restore_actor_placement(&mut self) {
        self.hero_actor.route = None;
        self.hero_actor.moving = false;
        self.sync_hero_actor_from_session();
        self.reset_follower_trail();
        self.follower_detached = [false; 5];
        for follower in &mut self.follower_actors {
            follower.route = None;
            follower.moving = false;
        }
        self.event_actors.clear();
        self.ensure_event_actors();
        let positions: Vec<(i32, (i32, i32))> =
            self.event_positions.iter().map(|(id, pos)| (*id, *pos)).collect();
        for (event_id, (pixel_x, pixel_y)) in positions {
            if let Some(state) = self.event_actors.get_mut(&event_id) {
                state.actor.pixel_x = pixel_x as f32;
                state.actor.pixel_y = pixel_y as f32;
            }
        }
        let opacities: Vec<(i32, u8)> =
            self.event_opacities.iter().map(|(id, value)| (*id, *value)).collect();
        for (event_id, opacity) in opacities {
            if let Some(state) = self.event_actors.get_mut(&event_id) {
                state.actor.opacity = i32::from(opacity);
            }
        }
        let directions: Vec<(i32, i32)> =
            self.event_directions.iter().map(|(id, value)| (*id, *value)).collect();
        for (event_id, direction) in directions {
            if let Some(state) = self.event_actors.get_mut(&event_id) {
                state.actor.facing = match direction {
                    4 => crate::move_route::Direction::Left,
                    6 => crate::move_route::Direction::Right,
                    8 => crate::move_route::Direction::Up,
                    _ => crate::move_route::Direction::Down,
                };
            }
        }
        self.native_event_specs.clear();
        self.native_follower_specs.clear();
    }

    fn save_slot(&mut self, slot: i32) -> Result<(), String> {
        let root = self
            .save_root
            .clone()
            .ok_or("native save directory is not configured")?;
        let snapshot = self.capture_snapshot();
        crate::save_snapshot::write_slot(&root, slot, &snapshot)?;
        // The slot file was rewritten; field writes made against
        // its previous contents no longer shadow it.
        let name = if slot == 0 {
            "Save/System.sav".to_string()
        } else {
            format!("Save/SaveData{slot:02}.sav")
        };
        crate::named_numbers::clear(&root, &name);
        Ok(())
    }

    /// MakerPlay snapshot first, shipped official save as the fallback.
    fn load_slot(&mut self, slot: i32) -> Result<bool, String> {
        if let Some(root) = self.save_root.clone() {
            if let Some(snapshot) = crate::save_snapshot::read_slot(&root, slot)? {
                self.apply_snapshot(snapshot)?;
                return Ok(true);
            }
        }
        self.load_official_slot(slot)
    }

    fn load_official_slot(&mut self, slot: i32) -> Result<bool, String> {
        let Some(root) = self
            .session
            .as_ref()
            .map(|session| session.deployment_root().to_path_buf())
        else {
            return Ok(false);
        };
        let mut parsed = None;
        for candidate in crate::official_save::slot_candidates(slot) {
            if let Some(bytes) = crate::deployment_files::read_file(&root, &candidate) {
                parsed = crate::official_save::parse_partial(
                    &crate::official_save::decrypt(&bytes),
                )
                .ok();
                break;
            }
        }
        let Some(parsed) = parsed else {
            return Ok(false);
        };
        let (Some(hero), Some(map_id)) = (parsed.hero.clone(), parsed.map_id) else {
            return Ok(false);
        };
        if !parsed.errors.is_empty() {
            eprintln!("wolf official save slot {slot} partial: {:?}", parsed.errors);
        }
        self.apply_teleport(map_id, hero.tile_x(), hero.tile_y())?;
        let map_name = self
            .session
            .as_ref()
            .map(|session| session.map_name().to_string())
            .unwrap_or_default();
        self.set_map_context(&map_name);
        self.interpreter.stop_run();
        self.reset_event_queues();
        self.active_map_event = None;
        self.interpreter.variables.retain(|key, _| *key < 0);
        self.interpreter
            .variables
            .extend(parsed.normal_variables.iter().map(|(k, v)| (*k, *v)));
        self.interpreter.strings.retain(|key, _| *key < 0);
        self.interpreter
            .strings
            .extend(parsed.string_variables.iter().map(|(k, v)| (*k, v.clone())));
        if let Some(database) = self.interpreter.database_mut() {
            database.apply_saved_user_rows(&parsed.user_rows);
        }
        for (number, value) in &parsed.system_variables {
            self.interpreter
                .variables
                .insert(crate::interpreter::refs::sys_var_key(*number), *value);
        }
        self.play_seconds_base = parsed
            .system_variables
            .get(&29)
            .copied()
            .unwrap_or(0)
            .max(0);
        self.play_start_frame = self.frames;
        self.interpreter.common_self_store.clear();
        for (id, values) in parsed.common_self_ints.iter().enumerate() {
            let numbers = values
                .iter()
                .enumerate()
                .map(|(slot, value)| (-1_000_000 - slot as i32, *value))
                .collect::<std::collections::HashMap<_, _>>();
            let texts = parsed
                .common_self_strings
                .get(id)
                .map(|texts| {
                    texts
                        .iter()
                        .enumerate()
                        .map(|(slot, text)| (-1_000_005 - slot as i32, text.clone()))
                        .collect::<std::collections::HashMap<_, _>>()
                })
                .unwrap_or_default();
            if !numbers.is_empty() || !texts.is_empty() {
                self.interpreter
                    .common_self_store
                    .insert(id as i32, (numbers, texts));
            }
        }
        // Map-event self variables, grouped by map id then event id.
        // The load replaces every bank: events on other maps keep the
        // values the save recorded for them.
        self.event_self_banks.clear();
        for (map_id, events) in parsed.map_selves.iter().enumerate() {
            let Some(map_name) = self.map_name_for_id(map_id as i32) else {
                continue;
            };
            for (event_id, slots) in events.iter().enumerate() {
                let numbers: std::collections::HashMap<i32, i32> = slots
                    .iter()
                    .enumerate()
                    .filter(|(_, value)| **value != 0)
                    .map(|(slot, value)| (-1_000_000 - slot as i32, *value))
                    .collect();
                if !numbers.is_empty() {
                    self.event_self_banks.insert(
                        (map_name.clone(), event_id as i32),
                        EventSelfBank {
                            numbers,
                            strings: std::collections::HashMap::new(),
                        },
                    );
                }
            }
        }
        if let Some(random_state) = parsed.random_state {
            self.interpreter.random_state = random_state;
        }
        self.banned_keys.clear();
        self.movement_banned_keys.clear();
        // Duplicate slots: the last record wins, as in the Kotlin runtime.
        let mut saved_pictures: Vec<&crate::official_save::SavedPicture> = Vec::new();
        for picture in &parsed.pictures {
            saved_pictures.retain(|kept| kept.slot != picture.slot);
            saved_pictures.push(picture);
        }
        self.picture_specs = saved_pictures
            .iter()
            .map(|picture| {
                let mut spec = crate::picture::PictureSpec::new(
                    picture.slot,
                    picture.file_name.replace('\\', "/"),
                    picture.x,
                    picture.y,
                    (picture.anchor << 12) | (picture.blend_mode << 8),
                );
                spec.opacity = picture.opacity.clamp(0, 255);
                spec.columns = picture.division_width.max(1);
                spec.rows = picture.division_height.max(1);
                spec.pattern = picture.pattern.max(0);
                spec.zoom_x = picture.zoom_x;
                spec.zoom_y = picture.zoom_y;
                spec.angle_tenths = picture.angle_tenths;
                spec.colour = picture.colour;
                spec.shift_x = picture.shift_x;
                spec.shift_y = picture.shift_y;
                // Saved names are the raw command strings: shapes, text,
                // screenshots and cuts need the same generated-picture
                // form a live show produces, and a window picture's
                // division operands are its pixel box.
                let raw = picture.file_name.replace('\\', "/");
                if let Some(shape) = crate::picture::Shape::parse(&raw) {
                    spec.name = format!(
                        "@shape:{}:{}:{}",
                        shape.descriptor(),
                        picture.division_width,
                        picture.division_height
                    );
                    spec.columns = 1;
                    spec.rows = 1;
                } else if raw.eq_ignore_ascii_case("<SCREENSHOT>") {
                    self.capture_revision += 1;
                    spec.name = format!("@screenshot:{}", self.capture_revision);
                } else if raw.eq_ignore_ascii_case("<MAP_SCREENSHOT>") {
                    self.capture_revision += 1;
                    spec.name = format!("@map-screenshot:{}", self.capture_revision);
                } else if let Some((left, top, right, bottom, path)) =
                    crate::picture::parse_cut(&raw)
                {
                    spec.name = format!("@cut:{left}:{top}:{right}:{bottom}:{path}");
                } else if picture.is_text {
                    spec.name = format!(
                        "@text:{}",
                        raw.as_bytes()
                            .iter()
                            .map(|byte| format!("{byte:02x}"))
                            .collect::<String>()
                    );
                    spec.columns = 1;
                    spec.rows = 1;
                } else if picture.division_width > 64 || picture.division_height > 64 {
                    spec.window_size = Some((
                        picture.division_width.clamp(1, 8192),
                        picture.division_height.clamp(1, 8192),
                    ));
                    spec.display_type = 4;
                    spec.columns = 1;
                    spec.rows = 1;
                }
                spec
            })
            .collect();
        self.picture_pattern_effects.clear();
        self.picture_tweens.clear();
        // The official format carries no conversion filters (and its
        // z-order only in a layout newer than the one decoded here),
        // so restored pictures start unfiltered at z-order 0.
        if let Some(session) = self.session.as_mut() {
            session.set_picture_filters(std::collections::HashMap::new());
        }
        let tile = self
            .session
            .as_ref()
            .map(|session| session.tile_size())
            .unwrap_or(16);
        self.event_positions = parsed
            .map_characters
            .iter()
            .filter(|event| event.id >= 0)
            .map(|event| {
                (
                    event.id,
                    (event.raw_x / 2 * tile, event.raw_y / 2 * tile),
                )
            })
            .collect();
        self.event_opacities = parsed
            .map_characters
            .iter()
            .filter(|event| event.id >= 0)
            .map(|event| {
                (
                    event.id,
                    if event.erased {
                        0
                    } else {
                        event.opacity.clamp(0, 255) as u8
                    },
                )
            })
            .collect();
        self.event_directions = parsed
            .map_characters
            .iter()
            .filter(|event| event.id >= 0)
            .map(|event| (event.id, event.direction))
            .collect();
        self.hero_actor.facing = match hero.direction {
            4 | 1 | 7 => crate::move_route::Direction::Left,
            6 | 3 | 9 => crate::move_route::Direction::Right,
            8 => crate::move_route::Direction::Up,
            _ => crate::move_route::Direction::Down,
        };
        self.hero_actor.opacity = hero.opacity;
        if let Some(session) = self.session.as_mut() {
            session.set_hero_pixel_pos(hero.raw_x / 2 * tile, hero.raw_y / 2 * tile);
            if let Some(grid) = &parsed.grid {
                let (width, height) = session.map_size();
                if let Some(cells) = crate::official_save::chip_overwrites(
                    grid,
                    &session.map_layers(),
                    width,
                    height,
                ) {
                    let _ = session.restore_chip_state(
                        std::collections::HashMap::new(),
                        None,
                        cells,
                    );
                }
            }
            let graphic = hero.graphic.replace('\\', "/");
            if graphic.contains('.') {
                let _ = session.set_hero_graphic(&graphic);
                self.hero_graphic_name = Some(graphic);
            }
            self.party_hero_visible = true;
            session.set_hero_visible(true);
            session.set_message(None);
            session.set_choices(Vec::new(), 0);
        }
        self.screen_effects.restore_tone(
            parsed
                .screen_tone
                .map(|(red, green, blue)| crate::screen_effect::Tone { red, green, blue })
                .unwrap_or(crate::screen_effect::Tone::NEUTRAL),
        );
        // The saved BGM replaces whatever was playing; no saved track
        // means silence, not the previous session's.
        // Party graphics drive the follower actors; without this the
        // pre-load party would keep following after an official load.
        let graphics: Vec<Option<String>> = std::iter::once(&hero)
            .chain(parsed.party_characters.iter())
            .map(|record| record.graphic.replace('\\', "/").trim().to_string())
            .filter(|graphic| graphic.contains('.') && graphic.chars().all(|c| c >= ' '))
            .take(6)
            .map(Some)
            .collect();
        if !graphics.is_empty() {
            self.hero_graphic_name = graphics.first().cloned().flatten();
            self.party_members = graphics;
            // Party transparency is the hero's opacity; followers draw
            // with it.
            self.party_transparent = hero.opacity == 0;
        }
        // Official saves do not store these switches; a load starts from
        // the engine defaults instead of the pre-load session's.
        self.party_following = true;
        self.party_synchro = false;
        self.restore_actor_placement();
        // First saved audio path that exists in the deployment wins; a
        // stale first path must not silence a later, real BGM.
        let bgm = parsed
            .audio_paths()
            .into_iter()
            .find(|path| {
                crate::deployment_files::file_exists(&root, path).unwrap_or(false)
                    || crate::deployment_files::file_exists(
                        &root,
                        &format!("Data/{path}"),
                    )
                    .unwrap_or(false)
            })
            .or_else(|| parsed.audio_paths().into_iter().next());
        self.play_saved_bgm(bgm.as_deref());
        self.save_selection = None;
        Ok(true)
    }

    fn play_saved_bgm(&mut self, path: Option<&str>) {
        let command = crate::wolfformat::event_command::EventCommand {
            param_count: 2,
            command_type: 140,
            params: vec![2 << 24, 0, 0, 0, 100, 100, 0],
            branch_depth: 0,
            strings: vec![path.unwrap_or_default().to_string()],
            route: None,
        };
        if let Err(error) = self.play_sound(&command) {
            eprintln!("wolf audio: {error}");
        }
    }

    fn slot_info(&self, slot: i32) -> SaveSlotInfo {
        if let Some(root) = &self.save_root {
            if let Ok(Some(snapshot)) = crate::save_snapshot::read_slot(root, slot) {
                return SaveSlotInfo {
                    slot,
                    occupied: true,
                    official: false,
                    label: format!(
                        "{} ({},{})",
                        snapshot.map_name, snapshot.hero_tile.0, snapshot.hero_tile.1
                    ),
                };
            }
        }
        if let Some(root) = self
            .session
            .as_ref()
            .map(|session| session.deployment_root().to_path_buf())
        {
            for candidate in crate::official_save::slot_candidates(slot) {
                if let Some(bytes) =
                    crate::deployment_files::read_file(&root, &candidate)
                {
                    let label = crate::official_save::parse_partial(
                        &crate::official_save::decrypt(&bytes),
                    )
                    .ok()
                    .and_then(|parsed| {
                        parsed.hero.map(|hero| {
                            format!(
                                "official ({},{})",
                                hero.tile_x(),
                                hero.tile_y()
                            )
                        })
                    })
                    .unwrap_or_else(|| "official save".to_string());
                    return SaveSlotInfo {
                        slot,
                        occupied: true,
                        official: true,
                        label,
                    };
                }
            }
        }
        SaveSlotInfo {
            slot,
            occupied: false,
            official: false,
            label: String::new(),
        }
    }

    fn open_save_selection(&mut self) {
        let slots = (1..=20).map(|slot| self.slot_info(slot)).collect();
        self.save_selection = Some(SaveSelection::new(slots));
    }

    /// One key for the open selection; true when it consumed the frame.
    fn step_save_selection(&mut self, key: i32, new_press: bool) -> bool {
        let Some(selection) = self.save_selection.as_mut() else {
            return false;
        };
        if new_press {
            match selection.on_key(key) {
                SaveSelectionResult::Pending => {}
                SaveSelectionResult::Cancelled => {
                    self.save_selection = None;
                    if let Some(session) = self.session.as_mut() {
                        session.set_save_selection(Vec::new());
                    }
                    return true;
                }
                SaveSelectionResult::Confirmed(action, slot) => {
                    self.save_selection = None;
                    if let Some(session) = self.session.as_mut() {
                        session.set_save_selection(Vec::new());
                    }
                    let result = match action {
                        SaveAction::Save => self.save_slot(slot).map(|()| true),
                        SaveAction::Load => self.load_slot(slot),
                    };
                    match result {
                        Ok(true) => {}
                        Ok(false) => {
                            eprintln!("wolf save selection: slot {slot} is empty");
                        }
                        Err(error) => {
                            self.runtime_error = Some(error);
                            self.quit_requested = true;
                        }
                    }
                    return true;
                }
            }
        }
        if let Some(selection) = &self.save_selection {
            let lines = selection.lines();
            if let Some(session) = self.session.as_mut() {
                session.set_save_selection(lines);
            }
        }
        true
    }

    /// Applies queued save/load requests; true when the session was
    /// replaced, so parallel runners of the old map must not tick.
    fn apply_save_requests(
        &mut self,
        host: &mut crate::frame_host::LoopHost,
    ) -> bool {
        let mut replaced = false;
        for request in std::mem::take(&mut host.save_requests) {
            let result = match request {
                crate::frame_host::SaveRequest::Save(slot) => {
                    self.save_slot(slot).map(|()| false)
                }
                crate::frame_host::SaveRequest::Load(slot) => {
                    self.load_slot(slot)
                }
                crate::frame_host::SaveRequest::Selection => {
                    self.open_save_selection();
                    Ok(false)
                }
                crate::frame_host::SaveRequest::SaveFile(name) => {
                    // Named files that name a numbered slot share its
                    // snapshot; other names keep their own.
                    if let Some(slot) = crate::frame_host::save_data_slot(&name) {
                        self.save_slot(slot).map(|()| false)
                    } else {
                        match self.save_root.clone() {
                            Some(root) => {
                                let snapshot = self.capture_snapshot();
                                crate::save_snapshot::write_named(
                                    &root, &name, &snapshot,
                                )
                                .map(|()| {
                                    crate::named_numbers::clear(&root, &name);
                                    false
                                })
                            }
                            None => Err(
                                "native save directory is not configured".into()
                            ),
                        }
                    }
                }
            };
            match result {
                Ok(true) => {
                    replaced = true;
                    host.pictures_changed = true;
                }
                Ok(false) => {}
                Err(error) => {
                    if host.collect_unsupported {
                        let note = format!("save/load: {error}");
                        if !host.unsupported_ops.contains(&note) {
                            host.unsupported_ops.push(note);
                        }
                    } else if host.error.is_none() {
                        host.error = Some(error);
                    }
                }
            }
        }
        replaced
    }


    fn sync_hero_actor_from_session(&mut self) {
        let Some(session) = self.session.as_ref() else { return };
        let (px, py) = session.hero_pixel_pos();
        if self.hero_actor.route.is_none() {
            self.hero_actor.pixel_x = px as f32;
            self.hero_actor.pixel_y = py as f32;
            self.hero_actor.facing =
                crate::move_route::Direction::from_numpad(session.hero_direction())
                    .unwrap_or(crate::move_route::Direction::Down);
            self.hero_actor.moving = session.hero_is_moving();
        }
        self.hero_actor.opacity = i32::from(session.hero_opacity());
    }

    fn reset_follower_trail(&mut self) {
        self.hero_trail.clear();
        self.hero_trail.push_back((
            self.hero_actor.pixel_x,
            self.hero_actor.pixel_y,
            0.0,
        ));
        for (index, follower) in self.follower_actors.iter_mut().enumerate() {
            follower.pixel_x = self.hero_actor.pixel_x;
            follower.pixel_y = self.hero_actor.pixel_y;
            follower.facing = self.hero_actor.facing;
            follower.route = None;
            follower.moving = false;
            self.follower_detached[index] = false;
        }
    }

    fn trail_point_at(&self, distance: f32) -> (f32, f32, crate::move_route::Direction) {
        let Some(first) = self.hero_trail.front().copied() else {
            return (
                self.hero_actor.pixel_x,
                self.hero_actor.pixel_y,
                self.hero_actor.facing,
            );
        };
        if distance <= first.2 || self.hero_trail.len() == 1 {
            let facing = self.hero_trail.get(1).map_or(self.hero_actor.facing, |next| {
                direction_of(next.0 - first.0, next.1 - first.1, self.hero_actor.facing)
            });
            return (first.0, first.1, facing);
        }
        let mut previous = first;
        for point in self.hero_trail.iter().copied() {
            if point.2 >= distance {
                let segment = point.2 - previous.2;
                let fraction = if segment > 0.001 {
                    (distance - previous.2) / segment
                } else {
                    0.0
                };
                return (
                    previous.0 + (point.0 - previous.0) * fraction,
                    previous.1 + (point.1 - previous.1) * fraction,
                    direction_of(
                        point.0 - previous.0,
                        point.1 - previous.1,
                        self.hero_actor.facing,
                    ),
                );
            }
            previous = point;
        }
        let last = self.hero_trail.back().copied().unwrap_or(first);
        (last.0, last.1, self.hero_actor.facing)
    }

    fn sample_follower_trail(&mut self) {
        self.sync_hero_actor_from_session();
        if self.hero_trail.is_empty() {
            self.reset_follower_trail();
            return;
        }
        let last = *self.hero_trail.back().unwrap();
        let dx = self.hero_actor.pixel_x - last.0;
        let dy = self.hero_actor.pixel_y - last.1;
        let step = (dx * dx + dy * dy).sqrt();
        let tile = self.session.as_ref().map_or(40, |session| session.tile_size()) as f32;
        if step > tile * 1.5 {
            self.reset_follower_trail();
            return;
        }
        if step > 0.001 {
            self.hero_trail.push_back((
                self.hero_actor.pixel_x,
                self.hero_actor.pixel_y,
                last.2 + step,
            ));
            let keep_from = self.hero_trail.back().unwrap().2 - 6.0 * tile;
            while self.hero_trail.len() > 2 && self.hero_trail[1].2 <= keep_from {
                self.hero_trail.pop_front();
            }
        }
        let hero_moved = step > 0.001;
        let total = self.hero_trail.back().unwrap().2;
        for index in 0..self.follower_actors.len() {
            let target = total - (index as f32 + 1.0) * tile;
            let (pixel_x, pixel_y, facing) = self.trail_point_at(target);
            let follower = &mut self.follower_actors[index];
            if follower.route.is_some() {
                continue;
            }
            if self.follower_detached[index] {
                if hero_moved {
                    let dx = pixel_x - follower.pixel_x;
                    let dy = pixel_y - follower.pixel_y;
                    let distance = (dx * dx + dy * dy).sqrt();
                    let speed = self.session.as_ref().map_or(4.0, |session| {
                        session.hero_speed_table().px(
                            self.hero_actor.move_speed_setting
                                .max(follower.move_speed_setting),
                        )
                    });
                    if distance <= speed {
                        follower.pixel_x = pixel_x;
                        follower.pixel_y = pixel_y;
                        follower.facing = facing;
                        follower.moving = distance > 0.001;
                        self.follower_detached[index] = false;
                    } else {
                        follower.pixel_x += dx / distance * speed;
                        follower.pixel_y += dy / distance * speed;
                        follower.facing = direction_of(dx, dy, follower.facing);
                        follower.moving = true;
                    }
                    if follower.moving {
                        follower.walk_frames = follower.walk_frames
                            .wrapping_add(follower.animation_frequency.max(0) as u64);
                    }
                } else {
                    follower.moving = false;
                }
                continue;
            }
            let moved = (pixel_x - follower.pixel_x).abs() > 0.001
                || (pixel_y - follower.pixel_y).abs() > 0.001;
            follower.pixel_x = pixel_x;
            follower.pixel_y = pixel_y;
            follower.facing = facing;
            follower.moving = moved;
            if moved {
                follower.walk_frames = follower.walk_frames
                    .wrapping_add(follower.animation_frequency.max(0) as u64);
            }
        }
    }

    fn ensure_event_actors(&mut self) {
        let Some(session) = self.session.as_ref() else { return };
        let tile = session.tile_size();
        let patterns = session.chara_patterns();
        let speed = 3; // standard event stage until a page sets one
        let events: Vec<_> = session.map_events().iter()
            .map(|event| (event.event_id, event.x, event.y)).collect();
        for (event_id, x, y) in events {
            self.event_actors.entry(event_id).or_insert_with(|| EventActorState {
                actor: crate::move_route::ActorState::new(
                    (x * tile) as f32,
                    (y * tile) as f32,
                    crate::move_route::stand_column(patterns),
                    speed,
                ),
                page_index: None,
                cooldown: 0,
                custom_route_done: false,
                departed: false,
            });
        }
    }

    fn sync_event_pages(&mut self) {
        self.ensure_event_actors();
        let Some(session) = self.session.as_ref() else { return };
        let events = session.map_events().to_vec();
        for event in events {
            let page = event
                .active_page(&mut |raw| self.event_variable_value(event.event_id, raw))
                .ok()
                .flatten()
                .map(|(index, page)| (index, page.clone()));
            let Some(state) = self.event_actors.get_mut(&event.event_id) else {
                continue;
            };
            let index = page.as_ref().map(|(index, _)| *index);
            if state.page_index == index {
                continue;
            }
            state.page_index = index;
            // The frequency timer starts at rest: the first autonomous
            // step waits the same pause as later ones.
            state.cooldown = page.as_ref().map_or(0, |(_, page)| {
                crate::move_route::pause_frames(
                    i32::from(page.route.move_frequency),
                    self.session.as_ref().map_or(60, |session| session.fps()),
                )
            });
            state.custom_route_done = false;
            if state.actor.route.as_ref().is_some_and(|route| !route.command_route) {
                state.actor.route = None;
            }
            state.actor.moving = false;
            if let Some((_, page)) = page {
                let options = page.route.behavior_options_raw;
                let actor = &mut state.actor;
                actor.idle_animation = options & 0b000_0001 != 0;
                actor.move_animation = options & 0b000_0010 != 0;
                actor.fixed_direction = options & 0b000_0100 != 0;
                actor.slip_through = options & 0b000_1000 != 0;
                actor.above_hero = options & 0b001_0000 != 0;
                actor.square_hitbox = options & 0b010_0000 != 0;
                actor.half_tile_movement = options & 0b100_0000 != 0;
                actor.graphic_entry = None;
                actor.graphic_file = None;
                actor.pattern_column = None;
                actor.base_pattern_column = i32::from(page.graphic_col);
                actor.move_speed_setting = i32::from(page.route.move_speed).clamp(0, 6);
                actor.move_frequency = i32::from(page.route.move_frequency);
                actor.animation_frequency = i32::from(page.route.animation_frequency);
                actor.opacity = i32::from(page.graphic_opacity);
                // The page byte is the initial facing in numpad notation.
                actor.facing = crate::move_route::Direction::from_numpad(
                    i32::from(page.graphic_row),
                )
                .unwrap_or(crate::move_route::Direction::Down)
                .resolve_step_facing(
                    crate::move_route::Direction::Down,
                    self.session.as_ref().is_some_and(|session| session.chara_directions() == 8),
                );
            }
            self.sync_event_legacy(event.event_id);
        }
    }

    fn sync_event_legacy(&mut self, event_id: i32) {
        if let Some(state) = self.event_actors.get(&event_id) {
            self.event_positions.insert(
                event_id,
                (state.actor.pixel_x.round() as i32, state.actor.pixel_y.round() as i32),
            );
            self.event_directions.insert(event_id, state.actor.facing.numpad());
            self.event_opacities
                .insert(event_id, state.actor.opacity.clamp(0, 255) as u8);
        }
    }

    fn apply_parked_events(&mut self) {
        self.ensure_event_actors();
        let mut keys = vec![self.map_context.clone()];
        let map_id = self.current_map_id(&self.map_context.clone());
        if map_id >= 0 {
            keys.push(format!("map:{map_id}"));
        }
        let tile = self.session.as_ref().map_or(40, |session| session.tile_size());
        for key in keys {
            let Some(parked) = self.parked_events.get(&key).cloned() else {
                continue;
            };
            for (event_id, (tile_x, tile_y, saved)) in parked {
                if let Some(state) = self.event_actors.get_mut(&event_id) {
                    let route = state.actor.route.take();
                    state.actor = saved;
                    state.actor.pixel_x = (tile_x * tile) as f32;
                    state.actor.pixel_y = (tile_y * tile) as f32;
                    state.actor.route = route;
                    state.actor.moving = false;
                    state.departed = false;
                    self.sync_event_legacy(event_id);
                }
            }
        }
    }

    fn routes_idle(&self) -> bool {
        self.hero_actor.route.as_ref().is_none_or(|route| !route.command_route)
            && self.follower_actors.iter()
                .all(|actor| actor.route.as_ref().is_none_or(|route| !route.command_route))
            && self.event_actors.values()
                .all(|state| state.actor.route.as_ref().is_none_or(|route| !route.command_route))
    }

    fn queue_route_requests(&mut self, host: &mut crate::frame_host::LoopHost) {
        self.ensure_event_actors();
        for (target, route, calling_event) in std::mem::take(&mut host.route_requests) {
            let actor = match target {
                crate::move_route::RouteTarget::Hero => Some(&mut self.hero_actor),
                crate::move_route::RouteTarget::Follower(index) => {
                    self.follower_detached[index as usize] = true;
                    self.follower_actors.get_mut(index as usize)
                }
                crate::move_route::RouteTarget::MapEvent(event_id) => {
                    match self.event_actors.get_mut(&event_id) {
                        // A route addressed to a parked event means the
                        // script expects it on this map; bring it back
                        // instead of dropping the route and the NPC.
                        Some(state) => {
                            state.departed = false;
                            Some(&mut state.actor)
                        }
                        _ => None,
                    }
                }
                crate::move_route::RouteTarget::NoTarget => None,
            };
            let speed_table = self.session.as_ref().map(|session| {
                if matches!(target, crate::move_route::RouteTarget::MapEvent(_)) {
                    session.event_speed_table()
                } else {
                    session.hero_speed_table()
                }
            });
            match actor {
                Some(actor) => {
                    let mut playback = crate::move_route::RoutePlayback::command(
                        &route,
                        calling_event,
                        actor.move_speed_setting,
                        speed_table.unwrap_or(crate::move_route::SpeedTable {
                            stages: crate::wolfformat::gamedat::DEFAULT_SPEED_STAGES,
                            adjustment: 4,
                            tile_size: 16,
                        }),
                    );
                    playback.half_tile_movement = actor.half_tile_movement;
                    playback.calling_map = Some(self.map_context.clone());
                    actor.route = Some(playback);
                }
                None => self.record_unsupported(
                    host,
                    format!("move route target {target:?} not on map"),
                ),
            }
        }
    }

    fn event_speed_table(&self) -> crate::move_route::SpeedTable {
        self.session.as_ref().map_or(
            crate::move_route::SpeedTable {
                stages: crate::wolfformat::gamedat::DEFAULT_SPEED_STAGES,
                adjustment: 4,
                tile_size: 16,
            },
            |session| session.event_speed_table(),
        )
    }

    fn tick_routes(&mut self) {
        if self.session.is_none() || !self.gameplay_ready {
            return;
        }
        self.sync_hero_actor_from_session();
        self.sync_event_pages();
        // 231 forbids autonomous map-event movement while an event is
        // being processed; command routes (201) still run.
        if self.move_during_event {
            self.start_autonomous_routes();
        }

        let (tile_size, map_size, fps, patterns, directions, move_directions, walkable_grid, solid_tiles, event_tiles) = {
            let session = self.session.as_ref().unwrap();
            let tile_size = session.tile_size();
            let map_size = session.map_size();
            let mut walkable_grid = Vec::with_capacity(
                (map_size.0.max(0) * map_size.1.max(0)) as usize,
            );
            for y in 0..map_size.1 {
                for x in 0..map_size.0 {
                    walkable_grid.push([
                        session.walkable(x, y, 0, 1),
                        session.walkable(x, y, -1, 0),
                        session.walkable(x, y, 1, 0),
                        session.walkable(x, y, 0, -1),
                    ]);
                }
            }
            let mut solid_tiles = Vec::new();
            let mut event_tiles = std::collections::HashMap::new();
            for event in session.map_events() {
                let Some(state) = self.event_actors.get(&event.event_id) else {
                    continue;
                };
                if state.departed {
                    continue;
                }
                let tile = state.actor.tile(tile_size);
                event_tiles.insert(event.event_id, tile);
                let page = state.page_index
                    .and_then(|index| event.pages.get(index));
                let solid = page.is_some_and(|page| {
                    !state.actor.slip_through
                        && !state.actor.above_hero
                        && state.actor.opacity > 0
                        && match &state.actor.graphic_file {
                            Some(file) => !file.trim().is_empty(),
                            None => !page.graphic_file.trim().is_empty()
                                || page.graphic_chip_id > 0,
                        }
                });
                if solid {
                    let half = (tile_size.max(1) as f32) / 2.0;
                    solid_tiles.push((
                        event.event_id,
                        tile,
                        (
                            (state.actor.pixel_x / half).round() as i32,
                            (state.actor.pixel_y / half).round() as i32,
                        ),
                        state.actor.square_hitbox,
                    ));
                }
            }
            (
                tile_size,
                map_size,
                session.fps(),
                session.chara_patterns(),
                session.chara_directions(),
                session.move_directions(),
                walkable_grid,
                solid_tiles,
                event_tiles,
            )
        };
        let mut world = AppRouteWorld {
            tile_size,
            map_size,
            fps,
            patterns,
            directions,
            move_directions,
            hero_tile: self.hero_actor.tile(tile_size),
            hero_half: {
                let half = (tile_size.max(1) as f32) / 2.0;
                (
                    (self.hero_actor.pixel_x / half).round() as i32,
                    (self.hero_actor.pixel_y / half).round() as i32,
                )
            },
            hero_square: self.hero_actor.square_hitbox,
            event_tiles,
            walkable_grid,
            solid_tiles,
            variables: self.interpreter.variables.clone(),
            strings: self.interpreter.strings.clone(),
            random_state: self.route_random_state,
        };
        let hero_before = (self.hero_actor.pixel_x, self.hero_actor.pixel_y);
        let hero_had_route = self.hero_actor.route.is_some();
        let mut effects = crate::move_route::tick_actor(
            &mut self.hero_actor,
            crate::move_route::RouteTarget::Hero,
            &mut world,
        );
        let hero_jump = ((self.hero_actor.pixel_x - hero_before.0).powi(2)
            + (self.hero_actor.pixel_y - hero_before.1).powi(2))
        .sqrt()
            > tile_size as f32 * 1.5;
        for index in 0..self.follower_actors.len() {
            effects.extend(crate::move_route::tick_actor(
                &mut self.follower_actors[index],
                crate::move_route::RouteTarget::Follower(index as u8),
                &mut world,
            ));
        }
        let event_ids: Vec<i32> = self.event_actors.keys().copied().collect();
        for event_id in event_ids {
            let Some(state) = self.event_actors.get_mut(&event_id) else {
                continue;
            };
            if state.departed {
                continue;
            }
            let before = state.actor.route.as_ref().map(|route| {
                (route.command_route, route.repeat)
            });
            if !self.move_during_event
                && before.is_some_and(|(command_route, _)| !command_route)
            {
                state.actor.moving = false;
                self.sync_event_legacy(event_id);
                continue;
            }
            effects.extend(crate::move_route::tick_actor(
                &mut state.actor,
                crate::move_route::RouteTarget::MapEvent(event_id),
                &mut world,
            ));
            if let Some((command_route, repeat)) = before {
                if !command_route && state.actor.route.is_none() {
                    if let Some(page) = self.session.as_ref()
                        .and_then(|session| session.map_events().iter()
                            .find(|event| event.event_id == event_id))
                        .and_then(|event| state.page_index
                            .and_then(|index| event.pages.get(index)))
                    {
                        state.cooldown = crate::move_route::pause_frames(
                            i32::from(page.route.move_frequency),
                            fps,
                        );
                        if !repeat && page.route.move_route_mode == 1 {
                            state.custom_route_done = true;
                        }
                    }
                }
            }
            self.sync_event_legacy(event_id);
        }
        self.route_random_state = world.random_state;
        for actor in std::iter::once(&mut self.hero_actor)
            .chain(self.follower_actors.iter_mut())
            .chain(self.event_actors.values_mut().map(|state| &mut state.actor))
        {
            if (actor.idle_animation || actor.force_walk_animation) && !actor.moving {
                actor.walk_frames = actor.walk_frames
                    .wrapping_add(actor.animation_frequency.max(0) as u64);
            }
        }
        self.apply_route_effects(effects);
        self.sync_hero_actor_to_session(hero_had_route);
        if hero_jump {
            self.reset_follower_trail();
        }
        let _ = self.refresh_native_events_inner(false);
    }

    fn start_autonomous_routes(&mut self) {
        let Some(session) = self.session.as_ref() else { return };
        let fps = session.fps();
        let event_speed_table = session.event_speed_table();
        let events = session.map_events().to_vec();
        for event in events {
            let page = {
                let Some(state) = self.event_actors.get(&event.event_id) else {
                    continue;
                };
                if state.departed || state.actor.route.is_some() {
                    continue;
                }
                let Some(page) = state.page_index
                    .and_then(|index| event.pages.get(index).cloned())
                else {
                    continue;
                };
                if page.route.move_route_mode == 0 {
                    continue;
                }
                page
            };
            if self.event_actors.get(&event.event_id)
                .is_some_and(|state| state.cooldown > 0)
            {
                if let Some(state) = self.event_actors.get_mut(&event.event_id) {
                    state.cooldown -= 1;
                }
                continue;
            }
            let random_direction = self.next_route_random_direction();
            let hero_tile = self.hero_actor.tile(
                self.session.as_ref().map_or(40, |session| session.tile_size()),
            );
            let Some(state) = self.event_actors.get_mut(&event.event_id) else {
                continue;
            };
            match page.route.move_route_mode {
                1 => {
                    if !state.custom_route_done && !page.route.steps.is_empty() {
                        let pause = crate::move_route::pause_frames(
                            i32::from(page.route.move_frequency),
                            fps,
                        );
                        let mut playback =
                            crate::move_route::RoutePlayback::page(&page.route, pause, event_speed_table);
                        playback.half_tile_movement = state.actor.half_tile_movement;
                        state.actor.route = Some(playback);
                    }
                }
                2 => {
                    let direction = random_direction;
                    state.actor.route = Some(crate::move_route::RoutePlayback::single_step(
                        step_type_of(direction),
                        i32::from(page.route.move_speed),
                        state.actor.half_tile_movement,
                        event_speed_table,
                    ));
                }
                3 => {
                    let tile = self.session.as_ref().map_or(40, |s| s.tile_size());
                    let hero = hero_tile;
                    let actor_tile = state.actor.tile(tile);
                    let dx = hero.0 - actor_tile.0;
                    let dy = hero.1 - actor_tile.1;
                    let eight = self.session.as_ref()
                        .is_some_and(|session| session.move_directions() == 8);
                    let direction = if dx.abs().max(dy.abs()) > 8 || (dx == 0 && dy == 0) {
                        random_direction
                    } else if eight && dx != 0 && dy != 0 {
                        crate::move_route::Direction::from_delta(dx, dy)
                            .unwrap_or(random_direction)
                    } else if dx.abs() >= dy.abs() && dx != 0 {
                        if dx > 0 {
                            crate::move_route::Direction::Right
                        } else {
                            crate::move_route::Direction::Left
                        }
                    } else if dy > 0 {
                        crate::move_route::Direction::Down
                    } else {
                        crate::move_route::Direction::Up
                    };
                    state.actor.route = Some(crate::move_route::RoutePlayback::single_step(
                        step_type_of(direction),
                        i32::from(page.route.move_speed),
                        state.actor.half_tile_movement,
                        event_speed_table,
                    ));
                }
                _ => {}
            }
        }
    }

    fn next_route_random_direction(&mut self) -> crate::move_route::Direction {
        self.route_random_state = self.route_random_state
            .wrapping_mul(1_103_515_245)
            .wrapping_add(12_345);
        match ((self.route_random_state as u32 >> 16) % 4) as usize {
            0 => crate::move_route::Direction::Down,
            1 => crate::move_route::Direction::Left,
            2 => crate::move_route::Direction::Right,
            _ => crate::move_route::Direction::Up,
        }
    }

    fn apply_route_effects(&mut self, effects: Vec<crate::move_route::RouteEffect>) {
        use crate::move_route::RouteEffect;
        for effect in effects {
            match effect {
                RouteEffect::UnknownStep { step_type, args } => {
                    // Like onUnhandled for opcodes, but once per step
                    // type: a repeating route must not spam the log.
                    let note = format!("move-route step {step_type} args={args:?}");
                    if !self.unsupported_ops.contains(&note) {
                        eprintln!("wolf unsupported: {note}");
                        self.unsupported_ops.push(note);
                    }
                }
                RouteEffect::Graphic { target, entry } => {
                    let file = self.interpreter.database()
                        .and_then(|db| db.bank(crate::interpreter::database::Kind::System))
                        .and_then(|bank| bank.type_at(8))
                        .and_then(|entry_type| {
                            if entry_type.is_string_field(0)
                                && entry >= 0
                                && (entry as usize) < entry_type.entries.len()
                            {
                                Some(entry_type.read_string(entry as usize, 0)
                                    .replace('\\', "/"))
                            } else {
                                None
                            }
                        });
                    let actor = match target {
                        crate::move_route::RouteTarget::Hero => Some(&mut self.hero_actor),
                        crate::move_route::RouteTarget::Follower(index) => {
                            self.follower_actors.get_mut(index as usize)
                        }
                        crate::move_route::RouteTarget::MapEvent(event_id) => {
                            self.event_actors.get_mut(&event_id).map(|state| &mut state.actor)
                        }
                        crate::move_route::RouteTarget::NoTarget => None,
                    };
                    if let Some(actor) = actor {
                        actor.graphic_file = file;
                    }
                }
                RouteEffect::Sound { entry } => {
                    self.pending_route_sounds.push(
                        crate::wolfformat::event_command::EventCommand {
                            param_count: 2,
                            command_type: 140,
                            params: vec![(2 << 4) | (entry << 8)],
                            branch_depth: 0,
                            strings: Vec::new(),
                            route: None,
                        },
                    );
                }
                RouteEffect::Variable {
                    raw_destination,
                    value,
                    calling_event,
                    calling_map,
                } => {
                    use crate::interpreter::refs::{decode_variable_ref, is_self_var_key};
                    let key = decode_variable_ref(raw_destination);
                    if is_self_var_key(key) {
                        if let Some(event_id) = calling_event {
                            let map = calling_map.unwrap_or_else(|| self.map_context.clone());
                            if self.active_map_event.as_ref().is_some_and(|context| {
                                context.0 == map && context.1 == event_id
                            }) {
                                self.interpreter.variables.insert(key, value);
                            } else {
                                self.event_self_banks
                                    .entry((map, event_id))
                                    .or_default()
                                    .numbers
                                    .insert(key, value);
                            }
                        }
                    } else {
                        self.interpreter.variables.insert(key, value);
                    }
                }
                RouteEffect::VariableAdd {
                    raw_destination,
                    value,
                    target,
                    calling_event,
                    calling_map,
                } => {
                    use crate::interpreter::refs::{decode_variable_ref, is_self_var_key};
                    // Actor-property destinations (9100000+10*event+field,
                    // 9180000+10*member+field, 9190000+field): field 4
                    // is the character height, so the add lands on that
                    // actor's height offset.
                    let prop = match raw_destination {
                        9_100_000..=9_179_999 => {
                            let rest = raw_destination - 9_100_000;
                            Some((rest / 10, rest % 10))
                        }
                        9_180_000..=9_189_999 => {
                            let rest = raw_destination - 9_180_000;
                            Some((-2 - rest / 10, rest % 10))
                        }
                        9_190_000..=9_199_999 => {
                            Some((calling_event.unwrap_or(-1), raw_destination - 9_190_000))
                        }
                        _ => None,
                    };
                    if let Some((prop_target, field)) = prop {
                        if field == 4 {
                            let actor = if prop_target == -2 {
                                Some(&mut self.hero_actor)
                            } else if (-7..=-3).contains(&prop_target) {
                                self.follower_actors.get_mut((-prop_target - 3) as usize)
                            } else {
                                self.event_actors
                                    .get_mut(&prop_target)
                                    .map(|state| &mut state.actor)
                            };
                            if let Some(actor) = actor {
                                actor.height_offset_px += value as f32;
                            }
                        } else {
                            let note = format!(
                                "move-route variable-add actor property field {field}"
                            );
                            if !self.unsupported_ops.contains(&note) {
                                eprintln!("wolf unsupported: {note}");
                                self.unsupported_ops.push(note);
                            }
                        }
                        continue;
                    }
                    // Sys34 is the moving character's Y offset: the add
                    // moves the sprite, not just the variable bank.
                    if raw_destination == 9_000_034 {
                        let actor = match target {
                            crate::move_route::RouteTarget::Hero => {
                                Some(&mut self.hero_actor)
                            }
                            crate::move_route::RouteTarget::Follower(index) => {
                                self.follower_actors.get_mut(index as usize)
                            }
                            crate::move_route::RouteTarget::MapEvent(event_id) => self
                                .event_actors
                                .get_mut(&event_id)
                                .map(|state| &mut state.actor),
                            crate::move_route::RouteTarget::NoTarget => None,
                        };
                        if let Some(actor) = actor {
                            actor.height_offset_px += value as f32;
                        }
                    }
                    let key = decode_variable_ref(raw_destination);
                    if is_self_var_key(key) {
                        if let Some(event_id) = calling_event {
                            let map = calling_map
                                .unwrap_or_else(|| self.map_context.clone());
                            if self.active_map_event.as_ref().is_some_and(|context| {
                                context.0 == map && context.1 == event_id
                            }) {
                                let current = self
                                    .interpreter
                                    .variables
                                    .get(&key)
                                    .copied()
                                    .unwrap_or(0);
                                self.interpreter
                                    .variables
                                    .insert(key, current.wrapping_add(value));
                            } else {
                                let bank = self
                                    .event_self_banks
                                    .entry((map, event_id))
                                    .or_default();
                                let current =
                                    bank.numbers.get(&key).copied().unwrap_or(0);
                                bank.numbers.insert(key, current.wrapping_add(value));
                            }
                        }
                    } else {
                        let current = self
                            .interpreter
                            .variables
                            .get(&key)
                            .copied()
                            .unwrap_or(0);
                        self.interpreter
                            .variables
                            .insert(key, current.wrapping_add(value));
                    }
                }
            }
        }
    }

    /// `route_owned` gates position/pattern: free movement is owned by
    /// the session step, and writing the actor pixel back would cancel
    /// that step after one frame.
    fn sync_hero_actor_to_session(&mut self, route_owned: bool) {
        let patterns = self.session.as_ref().map_or(3, |session| session.chara_patterns());
        let directions = self.session.as_ref().map_or(4, |session| session.chara_directions());
        let column = self.hero_actor.draw_column(patterns, directions);
        let graphic = match &self.hero_actor.graphic_file {
            Some(file) => Some(file.clone()),
            None => self.hero_graphic_name.clone(),
        };
        if let Some(session) = self.session.as_mut() {
            if route_owned {
                session.set_hero_pixel_pos(
                    self.hero_actor.pixel_x.round() as i32,
                    self.hero_actor.pixel_y.round() as i32,
                );
                session.set_hero_direction(self.hero_actor.facing.numpad());
                session.set_hero_col(column);
            }
            session.set_hero_opacity(self.hero_actor.opacity.clamp(0, 255) as u8);
            session.set_hero_speed_setting(self.hero_actor.move_speed_setting);
            session.set_hero_animation_frequency(self.hero_actor.animation_frequency);
            session.set_hero_above_hero(self.hero_actor.above_hero);
            if graphic != self.applied_hero_graphic {
                if let Some(file) = graphic.as_ref().filter(|file| !file.trim().is_empty()) {
                    if session.set_hero_graphic(file).is_ok() {
                        self.applied_hero_graphic = graphic.clone();
                    }
                } else {
                    session.clear_hero_graphic();
                    self.applied_hero_graphic = graphic.clone();
                }
            }
        }
        self.hero_route_speed = self.hero_actor.move_speed_setting.max(0) as u16;
    }

    /// Queues a choice SE: Sys17 decide, Sys18 move, Sys19 cancel,
    /// each a system-database SE entry (defaults 0/1/2 as the basic
    /// system initialises them).
    fn queue_choice_se(&mut self, sys: i32, default_entry: i32) {
        use crate::interpreter::refs::sys_var_key;
        let entry = self
            .interpreter
            .variables
            .get(&sys_var_key(sys))
            .copied()
            .unwrap_or(default_entry);
        if entry < 0 {
            return;
        }
        self.pending_route_sounds.push(
            crate::wolfformat::event_command::EventCommand {
                param_count: 2,
                command_type: 140,
                params: vec![(2 << 4) | (entry << 8)],
                branch_depth: 0,
                strings: Vec::new(),
                route: None,
            },
        );
    }

    /// Snapshots Sys1-4/8/14/26/27 window geometry when a message or
    /// choice window opens. Parallel basic-system events rewrite those
    /// variables in the same frame the window appears, so reading them
    /// live at draw time moves the window to the reset position.
    fn capture_window_layout(&mut self) {
        use crate::interpreter::refs::sys_var_key;
        let key = match self.interpreter.blocking() {
            Some(crate::interpreter::Blocking::Message(text)) => format!("m:{text}"),
            Some(crate::interpreter::Blocking::Choices(options)) => {
                format!("c:{}", options.join("\u{1}"))
            }
            _ => String::new(),
        };
        if key == self.window_layout_key {
            return;
        }
        self.window_layout_key = key;
        // A newly opened choice window starts on Sys7's row (the
        // title menu sets it to Continue when a save exists).
        if let Some(crate::interpreter::Blocking::Choices(options)) =
            self.interpreter.blocking()
        {
            use crate::interpreter::refs::sys_var_key;
            let initial = self
                .interpreter
                .variables
                .get(&sys_var_key(7))
                .copied()
                .unwrap_or(0);
            self.selected_choice =
                initial.clamp(0, (options.len() as i32 - 1).max(0));
        }
        if self.window_layout_key.is_empty() {
            return;
        }
        let vars = &self.interpreter.variables;
        let get = |n: i32| vars.get(&sys_var_key(n)).copied().unwrap_or(0);
        let layout = crate::game_session::WindowLayout {
            message_x: get(1),
            message_y: get(2),
            choice_x: get(3),
            choice_y: get(4),
            font_size: get(8),
            // Sys14 defaults on; only an explicit 0 hides the frame.
            choice_window: vars.get(&sys_var_key(14)).copied().unwrap_or(1),
            choice_cursor_mode: get(22),
            input_x: get(40),
            input_y: get(41),
            choice_margin_x: get(26),
            choice_margin_y: get(27),
            message_speed: get(9),
            message_wait: get(10),
        };
        let palette = self.interpreter.text_palette();
        if let Some(session) = self.session.as_mut() {
            session.set_window_layout(layout);
            session.set_text_palette(palette);
        }
    }

    pub fn step_native(&mut self, events: &[AppEvent]) -> crate::frame_host::LoopHost {
        if let Some(session)=self.session.as_mut() {session.tick_picture_effects(); session.tick_message();}
        if self.quit_requested { return crate::frame_host::LoopHost::default(); }
        for event in events { self.apply_event(event); }
        if self.gameplay_ready && self.interpreter.is_finished() {
            match self.start_reserved_or_auto_common_event() {
                Ok(true) => {}
                Ok(false) => match self.start_pending_map_event_call() {
                    Ok(_) => {}
                    Err(error) => {
                        self.runtime_error = Some(error);
                        self.quit_requested = true;
                    }
                },
                Err(error) => {
                    self.runtime_error = Some(error);
                    self.quit_requested = true;
                }
            }
        }
        if self.gameplay_ready && self.interpreter.is_finished() {
            self.store_event_self_bank();
            if let Some(session) = &self.session {
                let map_events: Vec<_> = session.map_events().iter()
                    .filter(|event| {
                        !self.event_actors.get(&event.event_id)
                            .is_some_and(|state| state.departed)
                    })
                    .cloned()
                    .collect();
                let map_events = &map_events;
                let variables = self.interpreter.variables.clone();
                let banks = &self.event_self_banks;
                let map = &self.map_context;
                let selection = self.event_scheduler.next_autorun(map_events, |event, raw| {
                    use crate::interpreter::refs::{decode_variable_ref, is_self_var_key};
                    let key = decode_variable_ref(raw);
                    if is_self_var_key(key) {
                        banks.get(&(map.clone(), event)).and_then(|bank| bank.numbers.get(&key)).copied().unwrap_or(0)
                    } else { variables.get(&key).copied().unwrap_or(0) }
                }).map(|selected| selected.map(|(id, index, page)| (id, index, page.commands.clone())));
                match selection {
                    Ok(Some((id, index, commands))) => {
                        self.install_event_self_bank(id);
                        self.interpreter.start(commands);
                        self.event_scheduler.mark_started(id, index);
                    }
                    Ok(None) => {}
                    Err(error) => { self.runtime_error = Some(error); self.quit_requested = true; }
                }
            }
        }
        if self.save_selection.is_some() {
            let new_press = self.input.press_edges() != self.ui_press_edges;
            self.ui_press_edges = self.input.press_edges();
            let key = if new_press { self.input.poll_key() } else { 0 };
            self.step_save_selection(key, new_press);
            if new_press {
                self.input.consume_key();
            }
            self.frames += 1;
            return crate::frame_host::LoopHost::default();
        }
        self.tick_routes();
        self.control_hero();
        let active = !self.interpreter.is_finished();
        let new_press = self.input.press_edges() != self.ui_press_edges;
        self.ui_press_edges = self.input.press_edges();
        // \^ messages close themselves once the text is fully shown.
        if matches!(self.interpreter.blocking(), Some(crate::interpreter::Blocking::Message(_)))
            && self.session.as_ref().is_some_and(|s| s.message_auto_close())
        {
            self.interpreter.advance();
        }
        // Holding a direction in a choice window repeats after the
        // Sys15 delay, then every Sys16 frames (basic-system defaults
        // 14/8 at 60fps when the scripts never set them).
        if !new_press {
            if let Some(crate::interpreter::Blocking::Choices(options)) =
                self.interpreter.blocking()
            {
                let count = options.len() as i32;
                let held = [8, 2, 4, 6]
                    .into_iter()
                    .find(|key| self.input.is_key_down(*key))
                    .unwrap_or(0);
                if held == 0 || count == 0 {
                    self.choice_hold_key = 0;
                    self.choice_hold_frames = 0;
                } else {
                    if held != self.choice_hold_key {
                        self.choice_hold_key = held;
                        self.choice_hold_frames = 0;
                    }
                    self.choice_hold_frames += 1;
                    use crate::interpreter::refs::sys_var_key;
                    let get = |n: i32, fallback: i32| {
                        let value = self
                            .interpreter
                            .variables
                            .get(&sys_var_key(n))
                            .copied()
                            .unwrap_or(0);
                        if value > 0 { value } else { fallback }
                    };
                    let delay = get(15, 14);
                    let interval = get(16, 8);
                    let frames = self.choice_hold_frames;
                    if frames > delay && (frames - delay - 1) % interval == 0 {
                        match held {
                            8 | 4 => {
                                self.selected_choice =
                                    (self.selected_choice - 1 + count) % count
                            }
                            _ => self.selected_choice = (self.selected_choice + 1) % count,
                        }
                        if let Some(session) = self.session.as_mut() {
                            let options = options.clone();
                            session.set_choices(options, self.selected_choice);
                        }
                    }
                }
            } else {
                self.choice_hold_key = 0;
                self.choice_hold_frames = 0;
            }
        }
        if new_press {
            let key = self.input.poll_key();
            match self.interpreter.blocking() {
                Some(crate::interpreter::Blocking::Message(_)) if key == 10 || key == 11 || key == 20 => {
                    // While the typewriter is still running (or paused
                    // at \!), a press completes/resumes the text
                    // instead of closing the window unread.
                    let consumed = self
                        .session
                        .as_mut()
                        .is_some_and(|session| session.complete_message());
                    if !consumed {
                        self.interpreter.advance();
                    }
                    self.input.consume_key();
                }
                Some(crate::interpreter::Blocking::Choices(options)) => {
                    let count = options.len() as i32;
                    match key {
                        8 if count > 0 => {
                            self.selected_choice = (self.selected_choice - 1 + count) % count;
                            self.queue_choice_se(18, 1);
                        }
                        2 if count > 0 => {
                            self.selected_choice = (self.selected_choice + 1) % count;
                            self.queue_choice_se(18, 1);
                        }
                        4 if count > 0 => {
                            if self.interpreter.choose_extra_case(true) {
                                self.queue_choice_se(17, 0);
                            } else {
                                self.selected_choice =
                                    (self.selected_choice - 1 + count) % count;
                                self.queue_choice_se(18, 1);
                            }
                        }
                        6 if count > 0 => {
                            if self.interpreter.choose_extra_case(false) {
                                self.queue_choice_se(17, 0);
                            } else {
                                self.selected_choice = (self.selected_choice + 1) % count;
                                self.queue_choice_se(18, 1);
                            }
                        }
                        10 | 20 => {
                            self.queue_choice_se(17, 0);
                            self.interpreter.choose(self.selected_choice);
                        }
                        11 => {
                            if self.interpreter.cancel_choice() {
                                self.queue_choice_se(19, 2);
                            }
                        }
                        _ => {}
                    }
                    self.input.consume_key();
                }
                Some(crate::interpreter::Blocking::StringInput { current, .. })
                    if key == 10 || key == 20 =>
                {
                    // Confirm submits the queued text, or keeps the
                    // current name when nothing was typed.
                    let value = self
                        .text_input
                        .take()
                        .unwrap_or_else(|| current.clone());
                    self.interpreter.submit_string_input(&value);
                    self.input.consume_key();
                }
                _ => {}
            }
        }
        let mut host = crate::frame_host::LoopHost::from_input(&self.input);
        host.banned_keys = self.banned_keys.clone();
        host.movement_banned_keys = self.movement_banned_keys.clone();
        host.text_input = self.text_input.clone();
        host.collect_unsupported = self.collect_unsupported;
        host.capture_revision = self.capture_revision;
        host.save_root=self.save_root.clone();
        host.snapshot_cache = self.snapshot_cache.clone();
        if self.db_positions.is_none() {
            self.db_positions = self
                .interpreter
                .database()
                .map(|database| database.field_positions());
        }
        host.db_positions = self.db_positions.clone();
        host.current_map_event = self.active_map_event.as_ref().map(|context| context.1);
        if let Some(session) = &self.session {
            host.bounds = session.picture_bounds();
            host.deployment_root = Some(session.deployment_root().to_path_buf());
        }
        host.picture_query_specs = self.picture_specs.clone();
        #[cfg(all(not(test), not(feature = "headless")))]
        if let Some(mixer) = &self.audio_mixer {
            host.bgm_state = Some(mixer.channel_state(0));
            host.bgs_state = Some(mixer.channel_state(1));
        }
        host.map_zoom = self.map_transform.values();
        host.move_finished = self.routes_idle();
        self.fill_character_snapshot(&mut host);
        // Engine-maintained system variables scripts gate on: Sys13 is
        // 1 while a foreground event runs, Sys35 while the hero moves
        // between tiles, Sys115 is the engine version (300 = Pro; the
        // basic system's auto-initialisation takes its dead old-engine
        // branch below 220 and never sets the coordinate scale, so
        // every battle/menu picture lands at 0,0) and Sys116/117 are
        // the screen size that scale is derived from. Sys0/Sys12 are
        // set by the message path.
        {
            use crate::interpreter::refs::sys_var_key;
            let foreground = i32::from(!self.interpreter.is_finished());
            let moving = self
                .session
                .as_ref()
                .is_some_and(|session| session.hero_is_moving());
            let screen = self.session.as_ref().map(|session| session.screen_size());
            // Sys20 is the choice cursor's current row, -1 while no
            // choice window is up; picture menus read it live.
            let cursor_row =
                if matches!(self.interpreter.blocking(), Some(crate::interpreter::Blocking::Choices(_))) {
                    self.selected_choice
                } else {
                    -1
                };
            let vars = &mut self.interpreter.variables;
            vars.insert(sys_var_key(13), foreground);
            vars.insert(sys_var_key(35), i32::from(moving));
            vars.insert(sys_var_key(20), cursor_row);
            // Sys29 is the play time in seconds; the save screen
            // reads it back out of the save file.
            let fps = self.session.as_ref().map_or(60, |session| session.fps()).max(1) as u64;
            vars.insert(
                sys_var_key(29),
                self.play_seconds_base
                    + (self.frames.saturating_sub(self.play_start_frame) / fps) as i32,
            );
            vars.insert(sys_var_key(115), 300);
            if let Some((width, height)) = screen {
                if width > 0 {
                    vars.insert(sys_var_key(116), width);
                }
                if height > 0 {
                    vars.insert(sys_var_key(117), height);
                }
            }
        }
        self.step(&[], &mut host);
        if self.apply_title_or_end(&mut host) {
            return host;
        }
        // Before parallel events tick: they reset Sys1-4 in the frame a
        // window opens, after the foreground script placed it.
        self.capture_window_layout();
        host.current_map_event = None;
        let session_replaced = self.apply_save_requests(&mut host);
        self.apply_chip_commands(&mut host);
        if !session_replaced && self.save_selection.is_none()
            && self.gameplay_ready && !self.quit_requested && host.error.is_none() {
            if let Err(error) = self.common_runners.tick(&mut self.interpreter, &mut host, 256) {
                self.runtime_error = Some(error);
                self.quit_requested = true;
            }
        }
        if self.apply_title_or_end(&mut host) {
            return host;
        }
        self.apply_chip_commands(&mut host);
        if !session_replaced && self.save_selection.is_none()
            && self.gameplay_ready && !self.quit_requested && host.error.is_none() {
            // Parallel map events drive presentation (map zoom, parallax
            // pictures); without them maps render unframed.
            let map = self.map_context.clone();
            let events: Vec<crate::wolfformat::map::MapEvent> = self.session.as_ref()
                .map(|session| {
                    session.map_events().iter()
                        .filter(|event| {
                            !self.event_actors.get(&event.event_id)
                                .is_some_and(|state| state.departed)
                        })
                        .cloned()
                        .collect()
                })
                .unwrap_or_default();
            match self.map_runners.tick(&mut self.interpreter, &mut host, &map, &events, 256) {
                Ok(Some((map_id, tx, ty))) => {
                    if let Err(error) = self.apply_teleport(map_id, tx, ty) {
                        self.runtime_error = Some(error);
                        self.quit_requested = true;
                    }
                }
                Ok(None) => {}
                Err(error) => {
                    self.runtime_error = Some(error);
                    self.quit_requested = true;
                }
            }
            host.current_map_event = None;
        }
        if self.apply_title_or_end(&mut host) {
            return host;
        }
        self.reserved_common_events
            .extend(self.common_runners.take_reserved());
        self.reserved_common_events
            .extend(self.map_runners.take_reserved());
        if let Some(stopped) = host.stop_non_picture.take() {
            self.stop_non_picture = stopped;
            if let Some(session) = self.session.as_mut() {
                session.set_stop_non_picture(stopped);
            }
        }
        if let Some(enabled) = host.move_during_event.take() {
            self.move_during_event = enabled;
        }
        self.pending_map_event_calls
            .extend(host.map_event_calls.drain(..).map(|(id, _)| id));
        self.apply_chip_commands(&mut host);
        self.apply_save_requests(&mut host);
        if let Some(session) = &mut self.session {
            session.set_wolfx_state(
                self.interpreter.wolfx_keys.clone(),
                self.interpreter.strings.clone(),
                self.interpreter.variables.clone(),
            );
        }
        self.capture_revision = host.capture_revision;
        self.queue_route_requests(&mut host);
        self.apply_character_ops(&mut host);
        self.apply_party_commands(&mut host);
        self.apply_pro_requests(&mut host);
        host.sound_commands.append(&mut self.pending_route_sounds);
        self.tick_pattern_effects(&mut host);
        // Audio failures (missing file, unsupported codec, no device) are
        // logged and skipped: a silent track must never end the game.
        for command in &host.sound_commands {
            if let Err(error) = self.play_sound(command) {
                eprintln!("wolf audio: {error}");
            }
        }
        #[cfg(all(not(test), not(feature = "headless")))]
        if let Some(mixer) = self.audio_mixer.as_mut() {
            mixer.tick();
        }
        if let Some([x,y,zoom,frames]) = host.map_transform {
            self.map_transform.configure(x,y,zoom,frames);
        }
        self.map_transform.tick();
        for command in &host.shake_commands {
            let result = match *command {
                crate::frame_host::ShakeCommand::Packed { flags, duration } =>
                    self.map_shake.configure(flags, duration),
                crate::frame_host::ShakeCommand::Amplitude { dx, dy, duration } => {
                    let tile = self.session.as_ref().map_or(16, |session| session.tile_size());
                    self.map_shake.configure_amplitude(dx, dy, duration, tile);
                    Ok(())
                }
            };
            if let Err(error) = result {
                if host.error.is_none() { host.error = Some(error); }
            }
        }
        let fps = self.session.as_ref().map_or(60, |session| session.fps());
        self.map_shake.tick(fps);
        if let Some(session) = self.session.as_mut() {
            session.set_map_transform(self.map_transform.values());
            session.set_shake(&self.map_shake);
        }
        for command in &host.screen_effect_commands {
            let mask = if command.command_type == 160 {
                self.resolve_transition_mask(&command.params)
            } else {
                None
            };
            self.screen_effects.apply(
                command.command_type,
                &command.params,
                self.last_frame.as_ref(),
                mask,
            );
        }
        if self.screen_effects.is_animating() {
            self.screen_effects.tick();
        }
        self.no_target_routes = self.no_target_routes.saturating_add(host.no_target_routes);
        self.hero_route_speed = self.hero_actor.move_speed_setting.max(0) as u16;
        if self.interpreter.is_finished() { self.store_event_self_bank(); }
        if let Some(map) = self.session.as_ref().map(|session| session.map_name().to_string()) {
            self.set_map_context(&map);
        }
        if let Some(session) = self.session.as_ref() {
            self.stop_non_picture = session.stop_non_picture();
        }
        if active {
            self.capture_window_layout();
            if let Some(session) = self.session.as_mut() {
                match self.interpreter.blocking() {
                    Some(crate::interpreter::Blocking::Message(text)) => {
                        session.set_message(Some(text.clone()));
                        session.set_choices(Vec::new(), 0);
                        session.set_name_entry(None);
                    }
                    Some(crate::interpreter::Blocking::Choices(options)) => {
                        // A message directly before the choice stays
                        // on screen with it.
                        session.set_message(
                            self.interpreter.choice_message().map(str::to_string),
                        );
                        session.set_choices(options.clone(), self.selected_choice);
                        session.set_name_entry(None);
                    }
                    Some(crate::interpreter::Blocking::StringInput {
                        max_length,
                        current,
                        ..
                    }) => {
                        session.set_name_entry(Some((current.clone(), *max_length)));
                    }
                    _ => {
                        session.set_message(None);
                        session.set_choices(Vec::new(), 0);
                        session.set_name_entry(None);
                    }
                }
            }
        }
        if let Some(crate::interpreter::Blocking::Choices(options)) =
            self.interpreter.blocking()
        {
            if !options.is_empty() {
                self.selected_choice =
                    self.selected_choice.clamp(0, options.len() as i32 - 1);
            }
        }
        self.banned_keys = host.banned_keys.clone();
        self.movement_banned_keys = host.movement_banned_keys.clone();
        self.text_input = host.text_input.clone();
        if host.key_consumed { self.input.consume_key(); }
        host.pictures_changed = host.pictures_changed || !host.pictures.is_empty();
        self.tick_picture_tweens(&mut host);
        for operation in host.picture_ops.drain(..) {
            match operation {
                crate::frame_host::PictureOp::Erase(from,to,duration,delay) => {
                    if duration > 0 || delay > 0 {
                        // Fade out over the erase duration, then remove;
                        // the picture stays drawn (and queryable) until
                        // the fade ends, like the official save's
                        // erasing records.
                        let fading: Vec<crate::picture::PictureSpec> = self.picture_specs
                            .iter()
                            .filter(|picture| (from..=to).contains(&picture.slot))
                            .cloned()
                            .collect();
                        for current in fading {
                            let mut target = current.clone();
                            target.opacity = 0;
                            target.correction_opacity = 0;
                            target.duration = duration;
                            target.delay = delay;
                            self.start_picture_tween(current, target, true);
                        }
                    } else {
                        if let Some(session)=self.session.as_mut() {
                            for picture in &self.picture_specs {
                                if (from..=to).contains(&picture.slot) {session.clear_picture_effects(picture.slot);}
                            }
                        }
                        self.picture_specs.retain(|picture| !(from..=to).contains(&picture.slot));
                        self.picture_pattern_effects.retain(|slot, _| !(from..=to).contains(slot));
                        self.picture_tweens.retain(|slot, _| !(from..=to).contains(slot));
                    }
                    host.pictures_changed=true;
                }
                crate::frame_host::PictureOp::ResetEffects(from,to) => {
                    // Process 3 clears the pending processing queue: the
                    // picture stays where it is, the tween stops.
                    self.picture_tweens.retain(|slot, _| !(from..=to).contains(slot));
                    if let Some(session)=self.session.as_mut() {session.clear_picture_queue(from,to);}
                }
                crate::frame_host::PictureOp::Update(mut update) => {
                    let previous=self.picture_specs.iter().find(|p|p.slot==update.slot).cloned();
                    // Menu scripts re-show the cursor and re-send its
                    // flicker on every redraw; clearing the pulse on a
                    // same-sheet re-show pins it at its peak.
                    let same_sheet = previous.as_ref().is_some_and(|p| p.name == update.name);
                    if let Some(session)=self.session.as_mut() {
                        if !same_sheet {session.clear_picture_effects(update.slot);}
                        session.clear_picture_filters(update.slot);
                    }
                    // "Same as before" means the value the slot was
                    // heading to, not a mid-tween sample: a window shown
                    // fading in and immediately moved with keep-opacity
                    // otherwise sticks at the fade's first frame (0).
                    let settle = self.picture_tweens.get(&update.slot)
                        .map(|tween| tween.to.clone())
                        .or_else(|| previous.clone());
                    update.resolve_same(settle.as_ref());
                    update.resolve_relative(previous.as_ref());
                    self.picture_specs.retain(|picture| picture.slot != update.slot);
                    if !update.name.is_empty() {
                        // A timed show fades/moves from the slot's current
                        // values, or from transparent when the slot is new.
                        let from = previous.unwrap_or_else(|| {
                            let mut start = update.clone();
                            start.opacity = 0;
                            start
                        });
                        let current = self.start_picture_tween(from, update, false);
                        self.picture_specs.push(current);
                    } else {
                        self.picture_tweens.remove(&update.slot);
                    }
                    host.pictures_changed=true;
                }
                crate::frame_host::PictureOp::Move(incoming) => {
                    if let Some(existing)=self.picture_specs.iter().find(|p|p.slot==incoming.slot).cloned() {
                        let mut target = self.picture_tweens.get(&incoming.slot)
                            .map(|tween| tween.to.clone())
                            .unwrap_or_else(|| existing.clone());
                        target.apply_move(&incoming);
                        let current = self.start_picture_tween(existing, target, false);
                        if let Some(slot) = self.picture_specs.iter_mut()
                            .find(|p| p.slot == incoming.slot)
                        {
                            *slot = current;
                        }
                        host.pictures_changed=true;
                    }
                }
                crate::frame_host::PictureOp::Effect(command) => {
                    if let (Some(a), Some(b)) = (command.params.get(2), command.params.get(3)) {
                        let from = (*a).min(*b);
                        let to = (*a).max(*b);
                        let effect_kind =
                            (command.params.first().copied().unwrap_or(0) >> 4) & 0xFF;
                        if effect_kind == 15 || effect_kind == 16 {
                            // Copy/move picture ID: intercepted before
                            // the shown-slot guard and any delay queue;
                            // the destination range may be empty and
                            // delay/duration do not apply.
                            let source =
                                command.params.get(4).copied().unwrap_or(0);
                            let changed = crate::picture::copy_picture_id(
                                &mut self.picture_specs,
                                from,
                                to,
                                source,
                                effect_kind == 16,
                            );
                            if !changed.is_empty() {
                                for slot in &changed {
                                    self.picture_tweens.remove(slot);
                                    self.picture_pattern_effects.remove(slot);
                                    if let Some(session) = self.session.as_mut() {
                                        session.clear_picture_effects(*slot);
                                        session.clear_picture_filters(*slot);
                                    }
                                }
                                host.pictures_changed = true;
                            }
                        } else if self.picture_specs.iter().any(|picture| (from..=to).contains(&picture.slot)) {
                            // The effect type is a full byte above the
                            // target nibble: 0 flash, 1 colour correction
                            // add, 2 draw shift, 3 shake, 4 zoom about a
                            // centre, 5/6 flicker, 7 auto zoom, 8/9/10
                            // pattern switch once/loop/round-trip,
                            // 11 relative position, 15/16 copy/move
                            // picture ID (above), 17 one-shot blink,
                            // 18/19/20 video
                            // speed/seek/volume, 21-24 and 26 conversion
                            // filters, 25 reset effects, 27 conversion
                            // reset, 28 z-order.
                            let kind = (command.params.first().copied().unwrap_or(0) >> 4) & 0xFF;
                            let duration = command.params.get(1).copied().unwrap_or(0);
                            let value = |index: usize| command.params.get(index).copied().unwrap_or(0);
                            let slots: Vec<i32> = self.picture_specs.iter()
                                .map(|picture| picture.slot)
                                .filter(|slot| (from..=to).contains(slot))
                                .collect();
                            match kind {
                                0 => {
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.start_picture_flash(*slot, [value(4), value(5), value(6)], duration);
                                        }
                                    }
                                }
                                1 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            let eff = picture.effective_colour();
                                            picture.correction_colour = (
                                                (eff.0 + value(4)).clamp(0, 200) - picture.colour.0,
                                                (eff.1 + value(5)).clamp(0, 200) - picture.colour.1,
                                                (eff.2 + value(6)).clamp(0, 200) - picture.colour.2,
                                            );
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                2 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.shift_x = value(4);
                                            picture.shift_y = value(5);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                3 => {
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.start_picture_shake(*slot, duration, value(4), value(5));
                                        }
                                    }
                                }
                                4 => {
                                    let (cx, cy, rate) = if command.params.len() >= 7 {
                                        (value(4), value(5), value(6))
                                    } else {
                                        (0, 0, value(4))
                                    };
                                    if rate > 0 {
                                        for picture in &mut self.picture_specs {
                                            if (from..=to).contains(&picture.slot) {
                                                let old = picture.effective_zoom_x().max(1);
                                                picture.correction_dx =
                                                    cx + (picture.effective_x() - cx) * rate / old
                                                        - picture.x;
                                                picture.correction_dy =
                                                    cy + (picture.effective_y() - cy) * rate / old
                                                        - picture.y;
                                                picture.correction_zoom_x = rate - picture.zoom_x;
                                                picture.correction_zoom_y = rate - picture.zoom_y;
                                            }
                                        }
                                        host.pictures_changed = true;
                                    }
                                }
                                5 | 6 if command.params.len() == 7 => {
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.start_colour_pulse(*slot, [value(4), value(5), value(6)], duration, kind == 6);
                                        }
                                    } else if host.error.is_none() {
                                        host.error = Some("picture effect requires render session".into());
                                    }
                                }
                                7 => {
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.start_picture_auto_zoom(*slot, value(4), value(5), duration);
                                        }
                                    }
                                }
                                8 | 9 | 10 if command.params.len() >= 7 => {
                                    let frames = duration.max(1);
                                    let mut started: Vec<(i32, i32)> = Vec::new();
                                    for picture in &self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            // A 1x1 division means the show
                                            // command carried none; trust
                                            // the effect range then.
                                            let cells = (picture.columns * picture.rows).max(1);
                                            let start = if cells > 1 {
                                                (value(4) - 1).clamp(0, cells - 1)
                                            } else {
                                                (value(4) - 1).max(0)
                                            };
                                            let end = if value(5) > 0 {
                                                if cells > 1 {
                                                    (value(5) - 1).clamp(start, cells - 1)
                                                } else {
                                                    (value(5) - 1).max(start)
                                                }
                                            } else {
                                                (cells - 1).max(start)
                                            };
                                            let same = self.picture_pattern_effects.get(&picture.slot)
                                                .is_some_and(|e| e.start == start && e.end == end
                                                    && e.duration == frames
                                                    && e.round_trip == (kind == 10)
                                                    && e.once == (kind == 8));
                                            if !same {
                                                // Cycling continues from the
                                                // shown pattern when it is in
                                                // range, else from the start.
                                                let current = if (start..=end).contains(&picture.pattern) {
                                                    picture.pattern
                                                } else {
                                                    start
                                                };
                                                self.picture_pattern_effects.insert(picture.slot, PatternEffect {
                                                    start, end, current, timer: 0,
                                                    duration: frames, round_trip: kind == 10,
                                                    direction: 1, once: kind == 8,
                                                    restore: picture.pattern,
                                                });
                                                started.push((picture.slot, current));
                                            }
                                        }
                                    }
                                    // The first pattern shows in the frame
                                    // the effect starts, not one frame late.
                                    for picture in &mut self.picture_specs {
                                        if let Some((_, current)) =
                                            started.iter().find(|(slot, _)| *slot == picture.slot)
                                        {
                                            picture.pattern = *current;
                                        }
                                    }
                                    if !started.is_empty() {
                                        host.pictures_changed = true;
                                    }
                                }
                                11 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.shift_x += value(4);
                                            picture.shift_y += value(5);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                // Shift before angle/zoom, zoom/angle/
                                // opacity corrections (additive).
                                12 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.shift_x = value(4);
                                            picture.shift_y = value(5);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                13 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.correction_zoom_x =
                                                picture.effective_zoom_x() * value(4) / 100
                                                    - picture.zoom_x;
                                            picture.correction_zoom_y =
                                                picture.effective_zoom_y() * value(4) / 100
                                                    - picture.zoom_y;
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                14 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.correction_angle_tenths += value(4) * 10;
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                17 => {
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.start_picture_blink(*slot, [value(4), value(5), value(6)], duration);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                // Conversion filters: irreversible,
                                // stack until erase or conversion reset
                                // (27). Text, shape, window and video
                                // pictures take none. Type 26 (level)
                                // carries its fourth value in the
                                // duration slot.
                                21 | 22 | 23 | 24 | 26 => {
                                    use crate::picture_effect::PictureFilter;
                                    let filter = match kind {
                                        21 => PictureFilter::Hsv(value(4), value(5), value(6)),
                                        22 => PictureFilter::Monotone(value(4)),
                                        23 => PictureFilter::Blur(value(4)),
                                        26 => PictureFilter::level(
                                            value(4), value(5), value(6), duration,
                                        ),
                                        _ => PictureFilter::Invert,
                                    };
                                    let targets: Vec<i32> = self.picture_specs.iter()
                                        .filter(|picture| (from..=to).contains(&picture.slot))
                                        .filter(|picture| picture_takes_filter(picture))
                                        .map(|picture| picture.slot)
                                        .collect();
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &targets {
                                            session.apply_picture_filter(*slot, filter);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                // Conversion reset: empties the filter
                                // stack, nothing else.
                                27 => {
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.clear_picture_filters(*slot);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                // Drawing order within the slot band.
                                28 => {
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.z_order = value(4);
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                // Video speed/seek/volume: playback lives
                                // in the Kotlin overlay, nothing to draw.
                                18 | 19 | 20 => {}
                                // Reset effects: tweens, flash/flicker,
                                // shake, auto zoom, pattern switch, draw
                                // shift and the colour/zoom/angle/opacity
                                // corrections go back to neutral, landing
                                // on the last show/move values. The
                                // conversion filters (below this type in
                                // the editor's list) and the z-order stay;
                                // filters clear only on type 27.
                                25 => {
                                    self.picture_tweens.retain(|slot, _| !(from..=to).contains(slot));
                                    if let Some(session) = self.session.as_mut() {
                                        for slot in &slots {
                                            session.clear_picture_effects(*slot);
                                        }
                                    }
                                    // A running pattern switch gives the
                                    // picture its own pattern back.
                                    let restores: Vec<(i32, i32)> = self
                                        .picture_pattern_effects
                                        .iter()
                                        .filter(|(slot, _)| (from..=to).contains(slot))
                                        .map(|(slot, effect)| (*slot, effect.restore))
                                        .collect();
                                    self.picture_pattern_effects.retain(|slot, _| !(from..=to).contains(slot));
                                    for picture in &mut self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            picture.shift_x = 0;
                                            picture.shift_y = 0;
                                            picture.reset_corrections();
                                            if let Some((_, restore)) = restores
                                                .iter()
                                                .find(|(slot, _)| *slot == picture.slot)
                                            {
                                                picture.pattern = *restore;
                                            }
                                        }
                                    }
                                    host.pictures_changed = true;
                                }
                                // Types without a compositor model yet
                                // (anything above 28): leave
                                // the picture as drawn and log it once
                                // instead of quitting.
                                _ => {
                                    let note = format!("picture effect type {kind}");
                                    if !self.unsupported_ops.contains(&note) {
                                        eprintln!("wolf unsupported: {note}");
                                        self.unsupported_ops.push(note);
                                    }
                                }
                            }
                        } else { self.empty_picture_effects += 1; }
                    } else if host.error.is_none() { host.error = Some("picture effect is missing slot range".into()); }
                }
            }
        }
        if host.pictures_changed {
            self.picture_specs.sort_by_key(|picture| picture.slot);
            host.pictures = self.picture_specs.clone();
        }
        if host.collect_unsupported {
            let missing = self.session.as_mut()
                .map(|session| session.take_missing_pictures())
                .unwrap_or_default();
            for missing in missing {
                self.record_unsupported(&mut host, format!("missing picture sheet {missing}"));
            }
        }
        if self.gameplay_ready {
            if let Some(map) = self.session.as_ref()
                .map(|session| session.map_name().to_string())
            {
                self.set_map_context(&map);
            }
            self.sample_follower_trail();
            if let Err(error)=self.refresh_native_events() {if host.error.is_none() {host.error=Some(error);}}
        }
        for scroll in &host.scroll_commands {
            let result=self.session.as_mut().ok_or("scroll requires render session".to_string())
                .and_then(|session|session.apply_scroll(scroll.op, scroll.x, scroll.y, scroll.pixel_units));
            if let Err(error)=result {if host.error.is_none() {host.error=Some(error);}}
        }
        self.empty_auto_inputs+=host.empty_auto_inputs;
        for operation in &host.unsupported_ops {
            if !self.unsupported_ops.contains(operation) {
                self.unsupported_ops.push(operation.clone());
            }
        }
        if let Some(error) = &host.error {
            self.runtime_error = Some(error.clone());
            self.quit_requested = true;
        }
        host
    }

    fn event_variable_value(&self, event_id: i32, raw: i32) -> i32 {
        use crate::interpreter::refs::{decode_variable_ref, is_self_var_key};
        let key = decode_variable_ref(raw);
        if is_self_var_key(key) {
            if self.active_map_event.as_ref().is_some_and(|context| {
                context.0 == self.map_context && context.1 == event_id
            }) {
                self.interpreter.variables.get(&key).copied().unwrap_or(0)
            } else {
                self.event_self_banks
                    .get(&(self.map_context.clone(), event_id))
                    .and_then(|bank| bank.numbers.get(&key))
                    .copied()
                    .unwrap_or(0)
            }
        } else {
            self.interpreter.variables.get(&key).copied().unwrap_or(0)
        }
    }

    fn current_map_id(&self, map_name: &str) -> i32 {
        // System database type 0 maps ids to map files; numbered file
        // names are the fallback when no database entry matches.
        if let Some(type0) = self
            .interpreter
            .database()
            .and_then(|db| db.bank(crate::interpreter::database::Kind::System))
            .and_then(|bank| bank.type_at(0))
        {
            if type0.is_string_field(0) {
                for id in 0..type0.entries.len() {
                    let file = type0.read_string(id, 0).replace('\\', "/");
                    let stem = file.rsplit('/').next().unwrap_or(&file);
                    let stem = stem.strip_suffix(".mps").unwrap_or(stem).trim();
                    if stem.eq_ignore_ascii_case(map_name) {
                        return id as i32;
                    }
                }
            }
        }
        let digits: String = map_name
            .chars()
            .rev()
            .take_while(|c| c.is_ascii_digit())
            .collect::<String>()
            .chars()
            .rev()
            .collect();
        if digits.is_empty() {
            -1
        } else {
            digits.parse().unwrap_or(-1)
        }
    }

    /// Fills the host snapshots 124 queries and 290 effects read:
    /// hero/event pixel positions, active pages and the tile grids.
    fn fill_character_snapshot(&mut self, host: &mut crate::frame_host::LoopHost) {
        use crate::frame_host::{CharacterSnapshot, MapSnapshot};
        if self.session.is_none() { return; }
        let (map_name, tile, width, height, screen, origin, patterns, directions, hero_moving, map_events) = {
            let session = self.session.as_ref().unwrap();
            (
                session.map_name().to_string(),
                session.tile_size(),
                session.map_size().0,
                session.map_size().1,
                session.screen_size(),
                session.screen_pos(0, 0),
                session.chara_patterns(),
                session.chara_directions(),
                session.hero_is_moving(),
                session.map_events().to_vec(),
            )
        };
        host.map_id = self.current_map_id(&map_name);

        let cache_hit = self
            .map_snapshot_cache
            .as_ref()
            .is_some_and(|(name, _)| name == &map_name);
        if !cache_hit {
            let session = self.session.as_ref().unwrap();
            let cells = (width.max(0) * height.max(0)) as usize;
            let mut layer_tags = vec![Vec::with_capacity(cells); 3];
            let mut layer_chips = vec![Vec::with_capacity(cells); 3];
            let mut upper_tags = Vec::with_capacity(cells);
            let mut upper_chips = Vec::with_capacity(cells);
            let mut passable = Vec::with_capacity(cells);
            for y in 0..height {
                for x in 0..width {
                    for layer in 0..3 {
                        layer_tags[layer].push(session.tile_tag_at(layer, x, y));
                        let raw = session.chip_at(layer, x, y);
                        let clear = raw <= 0
                            || (100_000..200_000).contains(&raw);
                        layer_chips[layer].push(if clear {
                            0
                        } else {
                            crate::game_session::chip_number(raw)
                        });
                    }
                    upper_tags.push(session.uppermost_tile_tag(x, y));
                    upper_chips.push(session.uppermost_chip(x, y));
                    passable.push(session.tile_passable(x, y));
                }
            }
            self.map_snapshot_cache = Some((
                map_name.clone(),
                MapSnapshot {
                    tile_size: tile,
                    width,
                    height,
                    camera: (-origin.0, -origin.1),
                    screen,
                    layer_tags: std::sync::Arc::new(layer_tags),
                    upper_tags: std::sync::Arc::new(upper_tags),
                    layer_chips: std::sync::Arc::new(layer_chips),
                    upper_chips: std::sync::Arc::new(upper_chips),
                    passable: std::sync::Arc::new(passable),
                    event_at: std::collections::HashMap::new(),
                    tileset_id: session.tileset_id(),
                    event_count: map_events.len() as i32,
                },
            ));
        }

        self.sync_hero_actor_from_session();
        self.sync_event_pages();
        host.characters.insert(
            -2,
            CharacterSnapshot {
                pixel_x: self.hero_actor.pixel_x.round() as i32,
                pixel_y: self.hero_actor.pixel_y.round() as i32,
                direction: self.hero_actor.facing.numpad(),
                opacity: self.hero_actor.opacity.clamp(0, 255),
                moving: self.hero_actor.moving || hero_moving,
                active_page: 0,
                run_condition: 0,
                range_x: 0,
                range_y: 0,
                pattern: self.hero_actor.draw_column(patterns, directions) as i32,
                shadow: 0,
                fixed_direction: self.hero_actor.fixed_direction,
                height_px: self.hero_actor.height_px.round() as i32,
            },
        );
        for (index, follower) in self.follower_actors.iter().enumerate() {
            host.characters.insert(
                -3 - index as i32,
                CharacterSnapshot {
                    pixel_x: follower.pixel_x.round() as i32,
                    pixel_y: follower.pixel_y.round() as i32,
                    direction: follower.facing.numpad(),
                    opacity: follower.opacity.clamp(0, 255),
                    moving: follower.moving,
                    active_page: 0,
                    run_condition: 0,
                    range_x: 0,
                    range_y: 0,
                    pattern: follower.draw_column(patterns, directions) as i32,
                    shadow: 0,
                    fixed_direction: follower.fixed_direction,
                    height_px: follower.height_px.round() as i32,
                },
            );
        }

        let mut events: Vec<_> = map_events.iter().collect();
        events.sort_by_key(|event| event.event_id);
        let mut event_at = std::collections::HashMap::new();
        for event in events {
            let state = self.event_actors.get(&event.event_id);
            if state.is_some_and(|state| state.departed) {
                continue;
            }
            let (pixel_x, pixel_y) = state
                .map(|state| {
                    (
                        state.actor.pixel_x.round() as i32,
                        state.actor.pixel_y.round() as i32,
                    )
                })
                .unwrap_or((event.x * tile, event.y * tile));
            event_at
                .entry((pixel_x.div_euclid(tile), pixel_y.div_euclid(tile)))
                .or_insert(event.event_id);
            let page = event
                .active_page(&mut |raw| self.event_variable_value(event.event_id, raw))
                .ok()
                .flatten();
            let (active_page, run_condition, range_x, range_y, shadow) = match page {
                Some((index, page)) => (
                    index as i32 + 1,
                    page.trigger_condition,
                    i32::from(page.range_extension_x),
                    i32::from(page.range_extension_y),
                    i32::from(page.shadow_graphic_id),
                ),
                None => (0, 0, 0, 0, 0),
            };
            host.characters.insert(
                event.event_id,
                CharacterSnapshot {
                    pixel_x,
                    pixel_y,
                    direction: state.map_or(2, |state| state.actor.facing.numpad()),
                    opacity: state.map_or(255, |state| state.actor.opacity.clamp(0, 255)),
                    moving: state.is_some_and(|state| state.actor.moving),
                    active_page,
                    run_condition,
                    range_x,
                    range_y,
                    pattern: state.map_or(0, |state| {
                        state.actor.draw_column(patterns, directions) as i32
                    }),
                    shadow,
                    fixed_direction: state.is_some_and(|state| state.actor.fixed_direction),
                    height_px: state.map_or(0, |state| state.actor.height_px.round() as i32),
                },
            );
        }

        if let Some((_, snapshot)) = &self.map_snapshot_cache {
            let mut snapshot = snapshot.clone();
            snapshot.tile_size = tile;
            snapshot.camera = (-origin.0, -origin.1);
            snapshot.screen = screen;
            snapshot.event_at = event_at;
            snapshot.event_count = map_events.len() as i32;
            if let Some(session) = &self.session {
                snapshot.tileset_id = session.tileset_id();
            }
            host.map_snapshot = Some(snapshot);
        }
    }

    /// Opcode 174/175 issued this frame. Return-to-title reboots the
    /// game to its initial map (the title), like the Kotlin host:
    /// with a session the whole deployment is reopened, so variables,
    /// pictures, party, database and runners all start over and the
    /// next frames run the title events again. End-game stops the
    /// loop: `quit_requested` ends headless runs and the presenter.
    /// Returns true when the frame is done and the caller must not
    /// apply the rest of the frame's queued work to the new state.
    fn apply_title_or_end(&mut self, host: &mut crate::frame_host::LoopHost) -> bool {
        if !host.return_to_title && !host.end_game {
            return false;
        }
        // Queued work from the old run must not land on the new one.
        host.picture_ops.clear();
        host.character_ops.clear();
        host.route_requests.clear();
        host.save_requests.clear();
        host.chip_commands.clear();
        host.party_commands.clear();
        host.map_event_calls.clear();
        host.pictures.clear();
        host.pictures_changed = true;
        if host.end_game {
            host.end_game = false;
            self.save_selection = None;
            self.text_input = None;
            self.banned_keys.clear();
            self.movement_banned_keys.clear();
            self.reserved_common_events.clear();
            self.pending_map_event_calls.clear();
            #[cfg(not(any(test, feature = "headless")))]
            if let Some(mixer) = self.audio_mixer.as_mut() {
                mixer.stop_all();
            }
            self.quit_requested = true;
            return true;
        }
        host.return_to_title = false;
        if self.session.is_some() {
            // Keep the basic folder in use (system string 73), like
            // the Kotlin host keeps its source folder.
            let folder = self
                .interpreter
                .strings
                .get(&crate::interpreter::refs::sys_var_key(73))
                .cloned()
                .unwrap_or_default();
            let arguments = if folder.is_empty()
                || folder.eq_ignore_ascii_case("BasicData")
                || folder.contains('"')
            {
                String::new()
            } else {
                format!("-basic \"{folder}\"")
            };
            if let Err(error) = self.restart_with_arguments(&arguments) {
                // The running game is untouched; say so instead of
                // pretending the title came back.
                let note = format!("return to title: {error}");
                eprintln!("wolf unsupported: {note}");
                if !self.unsupported_ops.contains(&note) {
                    self.unsupported_ops.push(note);
                }
            }
            return true;
        }
        self.reset_to_title_in_place();
        true
    }

    /// Return-to-title without a session to reopen: the same reset
    /// the Kotlin host does in place. The database and common events
    /// reload from the deployment when their folder is known.
    fn reset_to_title_in_place(&mut self) {
        use crate::interpreter::refs::sys_var_key;
        let folder = self
            .interpreter
            .strings
            .get(&sys_var_key(73))
            .cloned()
            .unwrap_or_else(|| "BasicData".to_string());
        if let Some(data_dir) = self.gameplay_data_dir.clone() {
            let basic = self.basic_folder.clone();
            if self
                .interpreter
                .load_deployment_with_basic(&data_dir, basic.as_deref())
                .is_ok()
            {
                self.common_runners =
                    crate::common_runners::CommonRunners::new(&self.interpreter);
            }
        }
        self.map_runners = crate::map_runners::MapRunners::default();
        self.interpreter.variables.clear();
        self.interpreter
            .variables
            .insert(sys_var_key(115), 300);
        let viewport = self.input.viewport();
        self.interpreter
            .variables
            .insert(sys_var_key(116), viewport.game_width);
        self.interpreter
            .variables
            .insert(sys_var_key(117), viewport.game_height);
        self.interpreter.strings.clear();
        self.interpreter.strings.insert(sys_var_key(73), folder);
        self.interpreter.common_self_store.clear();
        self.event_self_banks.clear();
        self.active_map_event = None;
        self.reset_event_queues();
        self.picture_specs.clear();
        self.picture_tweens.clear();
        self.picture_pattern_effects.clear();
        self.character_toggles.clear();
        self.character_shakes.clear();
        self.character_flashes.clear();
        self.character_flickers.clear();
        self.event_opacities.clear();
        self.event_positions.clear();
        self.event_directions.clear();
        self.event_actors.clear();
        self.parked_events.clear();
        self.party_members = vec![self.hero_graphic_name.clone()];
        self.party_transparent = false;
        self.party_following = true;
        self.party_synchro = false;
        self.party_hero_visible = true;
        self.saved_party_members = None;
        self.saved_party_graphic = None;
        self.banned_keys.clear();
        self.movement_banned_keys.clear();
        self.text_input = None;
        self.save_selection = None;
        self.stop_non_picture = false;
        self.move_during_event = true;
        self.map_transform = crate::map_transform::MapTransform::default();
        self.map_shake = crate::map_shake::MapShake::default();
        self.screen_effects = crate::screen_effect::ScreenEffects::default();
        self.hero_actor.route = None;
        self.hero_actor.moving = false;
        self.event_scheduler.reset();
        self.inside_player_touch.clear();
        self.pending_player_touch.clear();
    }

    /// Applies ProFeature requests the frame host queued. Screenshots
    /// write the last presented frame; restart and gamepad vibration
    /// have no native-loop backend (the Kotlin host owns both), so
    /// they report by name instead of pretending.
    fn apply_pro_requests(&mut self, host: &mut crate::frame_host::LoopHost) {
        for rel in std::mem::take(&mut host.pro_screenshots) {
            match &self.last_frame {
                Some(frame) => self.write_pro_screenshot(&rel, frame),
                None => self.pending_pro_screenshots.push(rel),
            }
        }
        if let Some(arguments) = host.pro_restart.take() {
            if let Err(error) = self.restart_with_arguments(&arguments) {
                self.record_unsupported(
                    host,
                    format!("ProFeature subcommand 6 (restart game): {error}"),
                );
            }
        }
        for (power, time_ms) in std::mem::take(&mut host.pro_vibration) {
            self.record_unsupported(
                host,
                format!(
                    "ProFeature subcommand 9 (gamepad vibration) power {power} time {time_ms} ms"
                ),
            );
        }
    }

    /// Pro restart: a full boot from the first `-basic`/`-basic2`
    /// folder that exists under `Data/`, else `BasicData`. Saves and
    /// front-end settings stay; everything the game holds is read
    /// again. A folder whose basic data does not load leaves the
    /// running game untouched.
    fn restart_with_arguments(&mut self, arguments: &str) -> Result<(), String> {
        let Some(session) = self.session.as_ref() else {
            return Err("no deployment is open".to_string());
        };
        let root = session.deployment_root().to_path_buf();
        let candidates = crate::deployment_files::basic_folder_arguments(arguments);
        let folder = crate::deployment_files::choose_basic_folder(&root, &candidates);
        let start = crate::initial_map::pick_initial_start_with_basic(&root, folder.as_deref())?;
        let mut session = crate::game_session::GameSession::open_with_basic(
            &root,
            &start.map_name,
            folder.as_deref(),
        )?;
        if let Some((tile_x, tile_y)) = start.hero {
            session.set_hero(tile_x, tile_y);
        }
        let viewport = self.input.viewport();
        let mut fresh = AppState::new(viewport.game_width, viewport.game_height);
        fresh.input.resize_window(viewport.window_width, viewport.window_height);
        fresh.save_root = self.save_root.clone();
        fresh.collect_unsupported = self.collect_unsupported;
        fresh.unsupported_ops = std::mem::take(&mut self.unsupported_ops);
        #[cfg(not(any(test, feature = "headless")))]
        {
            fresh.audio_mixer = self.audio_mixer.take();
            if let Some(mixer) = fresh.audio_mixer.as_mut() {
                mixer.stop_all();
            }
        }
        fresh = fresh.with_session(session);
        let data_dir = crate::deployment_files::data_dir(&root);
        fresh.initialize_gameplay_with_basic(&data_dir, folder.as_deref())?;
        *self = fresh;
        Ok(())
    }

    fn write_pro_screenshot(&self, rel: &str, frame: &Image) {
        let deployment = self
            .session
            .as_ref()
            .map(|session| session.deployment_root().to_path_buf());
        let png = crate::png::encode_png(frame);
        for target in crate::frame_host::pro_write_targets(
            deployment.as_deref(),
            self.save_root.as_deref(),
            rel,
        ) {
            if let Some(parent) = target.parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            let _ = std::fs::write(&target, &png);
        }
    }

    fn record_unsupported(&self, host: &mut crate::frame_host::LoopHost, operation: String) {
        if host.collect_unsupported {
            if !host.unsupported_ops.contains(&operation) {
                host.unsupported_ops.push(operation);
            }
        } else if host.error.is_none() {
            host.error = Some(format!("native host does not implement {operation}"));
        }
    }

    /// Applies queued 240/241/242 chip commands to the session. A
    /// tileset switch (241) changes tile tags/passability, so the
    /// cached 124 grids are dropped and rebuilt next frame.
    fn apply_chip_commands(&mut self, host: &mut crate::frame_host::LoopHost) {
        for command in std::mem::take(&mut host.chip_commands) {
            let params: Vec<i32> = command
                .params
                .iter()
                .map(|raw| {
                    if *raw >= 1_000_000 {
                        let key = crate::interpreter::refs::decode_variable_ref(*raw);
                        self.interpreter.variables.get(&key).copied().unwrap_or(0)
                    } else {
                        *raw
                    }
                })
                .collect();
            if let Some(session) = self.session.as_mut() {
                if let Err(error) = session.apply_chip_change(command.command_type, &params) {
                    self.record_unsupported(host, error);
                }
            }
            self.map_snapshot_cache = None;
        }
    }

    /// Applies the frame's 290 character effects and 130 event moves.
    fn apply_character_ops(&mut self, host: &mut crate::frame_host::LoopHost) {
        use crate::frame_host::CharacterOp;
        self.ensure_event_actors();
        // Pixel shifts clamp to the map's last tile origin; scripts
        // move characters freely inside it.
        let shift_bounds = self.session.as_ref().map(|session| {
            let (width, height) = session.map_size();
            let tile = session.tile_size().max(1);
            ((width - 1).max(0) * tile, (height - 1).max(0) * tile)
        });
        for operation in std::mem::take(&mut host.character_ops) {
            match operation {
                CharacterOp::Shift { target: -2, dx, dy } => {
                    if let Some(session) = self.session.as_mut() {
                        // Hero shifts respect tile passability, so a
                        // scripted gravity velocity rests on the ground
                        // instead of sinking through it.
                        let tile = session.tile_size().max(1);
                        let (mut px, mut py) = session.hero_pixel_pos();
                        if dx != 0 {
                            let dest_tile = (px + dx).div_euclid(tile);
                            if dest_tile == px.div_euclid(tile)
                                || session.walkable(dest_tile, py.div_euclid(tile), dx.signum(), 0)
                            {
                                px += dx;
                            }
                        }
                        if dy != 0 {
                            let dest_tile = (py + dy).div_euclid(tile);
                            if dest_tile == py.div_euclid(tile)
                                || session.walkable(px.div_euclid(tile), dest_tile, 0, dy.signum())
                            {
                                py += dy;
                            }
                        }
                        if let Some((max_x, max_y)) = shift_bounds {
                            px = px.clamp(0, max_x);
                            py = py.clamp(0, max_y);
                        }
                        session.set_hero_pixel_pos(px, py);
                        if !self.hero_actor.fixed_direction {
                            if dx < 0 {
                                session.set_hero_row(1);
                            } else if dx > 0 {
                                session.set_hero_row(2);
                            }
                        }
                    }
                    self.sync_hero_actor_from_session();
                }
                CharacterOp::Shift { target, dx, dy } if (-7..=-3).contains(&target) => {
                    let index = (-target - 3) as usize;
                    if let Some(follower) = self.follower_actors.get_mut(index) {
                        follower.pixel_x += dx as f32;
                        follower.pixel_y += dy as f32;
                        if let Some((max_x, max_y)) = shift_bounds {
                            follower.pixel_x = follower.pixel_x.clamp(0.0, max_x as f32);
                            follower.pixel_y = follower.pixel_y.clamp(0.0, max_y as f32);
                        }
                        follower.moving = dx != 0 || dy != 0;
                        // A shift only turns the character sideways;
                        // vertical velocity keeps the current facing.
                        if !follower.fixed_direction {
                            if dx < 0 {
                                follower.facing = crate::move_route::Direction::Left;
                            } else if dx > 0 {
                                follower.facing = crate::move_route::Direction::Right;
                            }
                        }
                        self.follower_detached[index] = true;
                    }
                }
                CharacterOp::Shift { target, .. } if target < 0 => {
                    // Followers sit on the hero trail; a pixel shift has
                    // no independent position to move.
                }
                CharacterOp::Shift { target, dx, dy } => {
                    match self.event_actors.get_mut(&target) {
                        Some(state) if !state.departed => {
                            state.actor.pixel_x += dx as f32;
                            state.actor.pixel_y += dy as f32;
                            if let Some((max_x, max_y)) = shift_bounds {
                                state.actor.pixel_x =
                                    state.actor.pixel_x.clamp(0.0, max_x as f32);
                                state.actor.pixel_y =
                                    state.actor.pixel_y.clamp(0.0, max_y as f32);
                            }
                            state.actor.moving = dx != 0 || dy != 0;
                            if !state.actor.fixed_direction {
                                if dx < 0 {
                                    state.actor.facing = crate::move_route::Direction::Left;
                                } else if dx > 0 {
                                    state.actor.facing = crate::move_route::Direction::Right;
                                }
                            }
                            self.sync_event_legacy(target);
                        }
                        _ => self.record_unsupported(
                            host,
                            format!("character shift target {target} not on map"),
                        ),
                    }
                }
                CharacterOp::Opacity { target: -2, value } => {
                    self.hero_actor.opacity = value.clamp(0, 255);
                    if let Some(session) = self.session.as_mut() {
                        session.set_hero_opacity(value.clamp(0, 255) as u8);
                    }
                }
                CharacterOp::Opacity { target, value } if (-7..=-3).contains(&target) => {
                    if let Some(follower) =
                        self.follower_actors.get_mut((-target - 3) as usize)
                    {
                        follower.opacity = value.clamp(0, 255);
                    }
                }
                CharacterOp::Opacity { target, value } => {
                    match self.event_actors.get_mut(&target) {
                        Some(state) if !state.departed => {
                            state.actor.opacity = value.clamp(0, 255);
                            self.sync_event_legacy(target);
                        }
                        _ => self.record_unsupported(
                            host,
                            format!("character opacity target {target} not on map"),
                        ),
                    }
                }
                CharacterOp::Shake { target, duration, dx, dy } => {
                    let frames = if duration > 0 { duration } else { 10 };
                    self.character_shakes.insert(target, (frames, frames, dx, dy));
                }
                CharacterOp::Toggle { target, kind, value, rgb, duration } => {
                    self.character_toggles.insert((target, kind), value);
                    if kind >= 5 {
                        let diagonal_sprites = self.session.as_ref()
                            .is_some_and(|session| session.chara_directions() == 8);
                        let actor = if target == -2 {
                            Some(&mut self.hero_actor)
                        } else if (-7..=-3).contains(&target) {
                            self.follower_actors.get_mut((-target - 3) as usize)
                        } else {
                            self.event_actors.get_mut(&target).map(|state| &mut state.actor)
                        };
                        if let Some(actor) = actor {
                            match kind {
                                // Forced sprite cell, 1-based; zero or
                                // below hands the pattern back.
                                5 => actor.forced_cell =
                                    (value > 0).then_some(value - 1),
                                // Height offset in pixels, at once;
                                // the duration does not tween it.
                                6 => actor.height_offset_px = value as f32,
                                8 => actor.force_walk_animation =
                                    value.clamp(0, 1) != 0,
                                9 => {
                                    if let Some(direction) =
                                        crate::move_route::Direction::from_numpad(value)
                                    {
                                        actor.facing = direction.resolve_step_facing(
                                            actor.facing,
                                            diagonal_sprites,
                                        );
                                    }
                                }
                                10 => actor.step_animation = value != 0,
                                11 => actor.idle_animation = value != 0,
                                12 => actor.move_animation = value != 0,
                                13 => actor.slip_through = value != 0,
                                14 => actor.above_hero = value != 0,
                                15 => {
                                    actor.move_speed_setting = value.clamp(0, 6);
                                    if let Some(route) = actor.route.as_mut() {
                                        route.move_speed = route.speed_table
                                            .px(actor.move_speed_setting);
                                    }
                                }
                                16 => actor.move_frequency = value.clamp(0, 6),
                                17 => actor.animation_frequency = value.clamp(0, 16),
                                // Step width: 0 (or 50%) is a half
                                // tile, anything else a full tile.
                                18 => {
                                    actor.half_tile_movement =
                                        value == 0 || value == 50;
                                    if let Some(route) = actor.route.as_mut() {
                                        route.half_tile_movement =
                                            actor.half_tile_movement;
                                    }
                                }
                                // Standing pattern, 1-based.
                                19 => {
                                    actor.base_pattern_column = (value - 1).max(0);
                                    actor.pattern_column = None;
                                }
                                _ => {}
                            }
                        }
                        if target >= 0 {
                            self.sync_event_legacy(target);
                        }
                    }
                    if kind == 2 || kind == 3 {
                        if rgb == [0; 3] || duration <= 0 {
                            self.character_flickers.remove(&(target, kind));
                        } else if self.character_flickers.get(&(target, kind))
                            .is_none_or(|(old_rgb, old_duration, _)| {
                                *old_rgb != rgb || *old_duration != duration
                            })
                        {
                            // A parallel event re-issuing the same toggle
                            // keeps the running phase.
                            self.character_flickers
                                .insert((target, kind), (rgb, duration, self.frames));
                        }
                    }
                }
                CharacterOp::Flash { target, duration, rgb } => {
                    let frames = if duration > 0 { duration } else { 6 };
                    self.character_flashes.insert(target, (frames, frames, rgb));
                }
                CharacterOp::Teleport { target: -2, pixel_x, pixel_y } => {
                    if let Some(session) = self.session.as_mut() {
                        session.set_hero_pixel_pos(pixel_x, pixel_y);
                    }
                    self.hero_actor.pixel_x = pixel_x as f32;
                    self.hero_actor.pixel_y = pixel_y as f32;
                    self.hero_actor.route = None;
                    self.hero_actor.moving = false;
                    self.reset_follower_trail();
                }
                CharacterOp::Teleport { target, pixel_x, pixel_y }
                    if (-7..=-3).contains(&target) =>
                {
                    let index = (-target - 3) as usize;
                    if let Some(follower) = self.follower_actors.get_mut(index) {
                        follower.pixel_x = pixel_x as f32;
                        follower.pixel_y = pixel_y as f32;
                        follower.route = None;
                        follower.moving = false;
                        self.follower_detached[index] = true;
                    }
                }
                CharacterOp::Teleport { target, pixel_x, pixel_y } => {
                    let tile = self.session.as_ref().map_or(40, |session| session.tile_size());
                    match self.event_actors.get_mut(&target) {
                        Some(state) => {
                            state.actor.pixel_x = pixel_x as f32;
                            state.actor.pixel_y = pixel_y as f32;
                            state.actor.route = None;
                            state.actor.moving = false;
                            state.departed = false;
                            let saved = state.actor.clone();
                            self.parked_events
                                .entry(self.map_context.clone())
                                .or_default()
                                .insert(
                                    target,
                                    (
                                        pixel_x.div_euclid(tile),
                                        pixel_y.div_euclid(tile),
                                        saved,
                                    ),
                                );
                            self.sync_event_legacy(target);
                        }
                        None => self.record_unsupported(
                            host,
                            format!("event teleport target {target} not on map"),
                        ),
                    }
                }
                CharacterOp::CrossMapTeleport {
                    target,
                    map_id,
                    tile_x,
                    tile_y,
                } => {
                    let key = self
                        .map_name_for_id(map_id)
                        .unwrap_or_else(|| format!("map:{map_id}"));
                    if key == self.map_context
                        || map_id == self.current_map_id(&self.map_context.clone())
                    {
                        let tile = self.session.as_ref()
                            .map_or(40, |session| session.tile_size());
                        if let Some(state) = self.event_actors.get_mut(&target) {
                            state.actor.pixel_x = (tile_x * tile) as f32;
                            state.actor.pixel_y = (tile_y * tile) as f32;
                            state.actor.route = None;
                            state.actor.moving = false;
                            state.departed = false;
                            self.sync_event_legacy(target);
                        }
                        continue;
                    }
                    match self.event_actors.get_mut(&target) {
                        Some(state) => {
                            let mut saved = state.actor.clone();
                            saved.route = None;
                            saved.moving = false;
                            self.parked_events
                                .entry(key)
                                .or_default()
                                .insert(target, (tile_x, tile_y, saved));
                            state.actor.route = None;
                            state.actor.moving = false;
                            state.departed = true;
                            self.event_positions.remove(&target);
                            self.event_directions.remove(&target);
                            self.event_opacities.remove(&target);
                        }
                        None => self.record_unsupported(
                            host,
                            format!("event teleport target {target} not on map"),
                        ),
                    }
                }
            }
        }
    }

    fn sync_party_visibility(&mut self) {
        let visible = !self.party_transparent
            && self.party_members.first().is_some_and(|member| {
                member.as_ref().is_some_and(|name| !name.trim().is_empty())
            });
        self.party_hero_visible = visible;
        if let Some(session) = self.session.as_mut() {
            session.set_hero_visible(visible);
        }
    }

    fn set_party_hero_graphic(
        &mut self,
        host: &mut crate::frame_host::LoopHost,
        graphic: Option<String>,
    ) {
        if self.party_members.is_empty() {
            self.party_members.push(None);
        }
        self.party_members[0] = graphic.clone().filter(|name| !name.trim().is_empty());
        self.hero_graphic_name = self.party_members[0].clone();
        match self.hero_graphic_name.clone() {
            Some(name) => {
                // A route graphic override stays on top until it is cleared;
                // the party graphic is what it falls back to.
                if self.hero_actor.graphic_file.is_none() {
                    let result = self.session.as_mut()
                        .map(|session| session.set_hero_graphic(&name));
                    match result {
                        Some(Ok(())) => self.applied_hero_graphic = Some(name),
                        Some(Err(error)) => self.record_unsupported(host, error),
                        None => {}
                    }
                }
            }
            None => {
                self.applied_hero_graphic = None;
            }
        }
        self.sync_party_visibility();
    }

    /// Applies 270 party commands. Members are 1-based: member 1 is
    /// the leader, members 2..6 are the route targets -3..-7 and draw
    /// as followers while following is on; a member below 1 names the
    /// leader. Insert puts the graphic at the member's position, so
    /// the party-init loop inserting members 1, 2, 3 in order builds
    /// the party in order. The member index and the graphic may both
    /// be variable references: party-init common events loop over
    /// members with the index in a CSelf slot and the walk graphic in
    /// a CSelf string slot. Mirrors Kotlin `WolfPartyState`.
    fn apply_party_commands(&mut self, host: &mut crate::frame_host::LoopHost) {
        for command in std::mem::take(&mut host.party_commands) {
            let options = command.params.first().copied().unwrap_or(0);
            let operation = options & 0x0F;
            let special = (options >> 4) & 0x0F;
            let member_raw = command.params.get(1).copied().unwrap_or(0);
            let member = if member_raw >= 1_000_000 {
                let key = crate::interpreter::refs::decode_variable_ref(member_raw);
                self.interpreter.variables.get(&key).copied().unwrap_or(0)
            } else {
                member_raw
            };
            let graphic = if options & 0x100 != 0 {
                command.params.get(2).map(|raw| {
                    // A normal variable holds the string-variable index
                    // that names the graphic; CSelf and string variables
                    // name it directly.
                    let key = if (2_000_000..=2_999_999).contains(raw) {
                        let index_key =
                            crate::interpreter::refs::decode_variable_ref(*raw);
                        self.interpreter
                            .variables
                            .get(&index_key)
                            .copied()
                            .unwrap_or(0)
                    } else {
                        crate::interpreter::refs::decode_string_ref(*raw)
                    };
                    self.interpreter.strings.get(&key).cloned().unwrap_or_default()
                })
            } else {
                command.strings.first().cloned()
            };
            let graphic = graphic.filter(|name| !name.trim().is_empty());
            // 1-based member to 0-based slot; below 1 is the leader.
            let index = (member.max(1) - 1) as usize;
            match operation {
                // Remove member; the rest shift up.
                0 => {
                    if index < self.party_members.len() {
                        self.party_members.remove(index);
                        if self.party_members.is_empty() {
                            self.party_members.push(None);
                        }
                        let leader = self.party_members.first().cloned().flatten();
                        self.set_party_hero_graphic(host, leader);
                    }
                }
                // Insert at the member's position.
                1 => {
                    let at = index.min(self.party_members.len());
                    self.party_members.insert(at, graphic);
                    self.party_members.truncate(6);
                    let leader = self.party_members.first().cloned().flatten();
                    self.set_party_hero_graphic(host, leader);
                }
                // Replace / add member.
                2 => {
                    if index < 6 {
                        while self.party_members.len() <= index {
                            self.party_members.push(None);
                        }
                        self.party_members[index] = graphic.clone();
                        if index == 0 {
                            self.set_party_hero_graphic(host, graphic);
                        }
                    } else {
                        self.record_unsupported(
                            host,
                            format!("party member {member} params={:?}", command.params),
                        );
                    }
                }
                // Remove by graphic name.
                3 => {
                    if let Some(name) = graphic {
                        if self.hero_graphic_name.as_deref() == Some(name.as_str()) {
                            self.set_party_hero_graphic(host, None);
                        }
                        self.party_members.retain(|member| {
                            member.as_deref() != Some(name.as_str())
                        });
                        if self.party_members.is_empty() {
                            self.party_members.push(None);
                        }
                        let leader = self.party_members.first().cloned().flatten();
                        self.hero_graphic_name = leader;
                        self.sync_party_visibility();
                    }
                }
                4 => match special {
                    // Push member to front; with no member named,
                    // compact the blanks out instead.
                    0 => {
                        if member >= 2 && index < self.party_members.len() {
                            let moved = self.party_members.remove(index);
                            self.party_members.insert(0, moved);
                        } else if member < 2 {
                            self.party_members.retain(|m| m.is_some());
                            if self.party_members.is_empty() {
                                self.party_members.push(None);
                            }
                        }
                        let leader = self.party_members.first().cloned().flatten();
                        self.set_party_hero_graphic(host, leader);
                    }
                    // Erase all members.
                    1 => {
                        self.party_members = vec![None];
                        self.set_party_hero_graphic(host, None);
                    }
                    // Warp party to hero.
                    2 => self.reset_follower_trail(),
                    // Synchro on/off.
                    3 => self.party_synchro = true,
                    4 => self.party_synchro = false,
                    // Transparency on/off.
                    5 => {
                        self.party_transparent = true;
                        self.sync_party_visibility();
                    }
                    6 => {
                        self.party_transparent = false;
                        self.sync_party_visibility();
                    }
                    // Save / load members.
                    7 => {
                        self.saved_party_members = Some(self.party_members.clone());
                        self.saved_party_transparent = self.party_transparent;
                        self.saved_party_following = self.party_following;
                        self.saved_party_graphic = Some(self.hero_graphic_name.clone());
                        self.saved_party_visible = self.party_hero_visible;
                    }
                    8 => {
                        if let Some(saved) = self.saved_party_members.clone() {
                            self.party_members = saved;
                            self.party_transparent = self.saved_party_transparent;
                            self.party_following = self.saved_party_following;
                            let leader = self.party_members.first().cloned().flatten();
                            self.set_party_hero_graphic(host, leader);
                        } else if let Some(saved) = self.saved_party_graphic.clone() {
                            self.set_party_hero_graphic(host, saved);
                        }
                        }
                    // Following on/off.
                    9 => {
                        self.party_following = true;
                        self.reset_follower_trail();
                    }
                    10 => self.party_following = false,
                    _ => self.record_unsupported(
                        host,
                        format!("party special {special} params={:?}", command.params),
                    ),
                },
                _ => self.record_unsupported(
                    host,
                    format!("party command params={:?}", command.params),
                ),
            }
        }
    }

    /// Starts a tween toward `to` when the command carried a duration;
    /// the slot's current spec becomes the start values. Returns the
    /// spec to publish now (start values while tweening).
    fn start_picture_tween(
        &mut self,
        from: crate::picture::PictureSpec,
        to: crate::picture::PictureSpec,
        erase_after: bool,
    ) -> crate::picture::PictureSpec {
        let duration = to.duration;
        if duration <= 0 && to.delay <= 0 {
            self.picture_tweens.remove(&to.slot);
            return to;
        }
        let mut current = to.clone();
        // Start from what is on screen (base + corrections), expressed
        // against the target's own correction deltas.
        current.x = from.effective_x() - to.correction_dx;
        current.y = from.effective_y() - to.correction_dy;
        current.opacity = from.effective_opacity() - to.correction_opacity;
        current.zoom_x = from.effective_zoom_x() - to.correction_zoom_x;
        current.zoom_y = from.effective_zoom_y() - to.correction_zoom_y;
        current.angle_tenths =
            from.effective_angle_tenths() - to.correction_angle_tenths;
        self.picture_tweens.insert(to.slot, PictureTween {
            from,
            total: duration.max(1),
            left: duration.max(1),
            delay: to.delay,
            to,
            erase_after,
        });
        current
    }

    /// Advances show/move/erase tweens one frame, publishing through
    /// the host like pattern effects do.
    fn tick_picture_tweens(&mut self, host: &mut crate::frame_host::LoopHost) {
        if self.picture_tweens.is_empty() {
            return;
        }
        let slots: Vec<i32> = self.picture_tweens.keys().copied().collect();
        for slot in slots {
            if self.stop_non_picture && slot < 0 {
                continue;
            }
            let Some(tween) = self.picture_tweens.get_mut(&slot) else { continue };
            if tween.delay > 0 {
                tween.delay -= 1;
                continue;
            }
            tween.left -= 1;
            let done = tween.total - tween.left;
            let lerp = |from: i32, to: i32| {
                if tween.left <= 0 {
                    to
                } else {
                    from + ((to - from) as i64 * done as i64 / tween.total as i64) as i32
                }
            };
            // Lerp what is on screen; the published spec carries the
            // target's correction deltas, so base = effective - delta.
            let values = (
                lerp(tween.from.effective_x(), tween.to.effective_x()),
                lerp(tween.from.effective_y(), tween.to.effective_y()),
                lerp(tween.from.effective_opacity(), tween.to.effective_opacity()),
                lerp(tween.from.effective_zoom_x(), tween.to.effective_zoom_x()),
                lerp(tween.from.effective_zoom_y(), tween.to.effective_zoom_y()),
                lerp(
                    tween.from.effective_angle_tenths(),
                    tween.to.effective_angle_tenths(),
                ),
            );
            let finished = tween.left <= 0;
            let erase_after = tween.erase_after;
            if finished {
                self.picture_tweens.remove(&slot);
            }
            if finished && erase_after {
                self.picture_specs.retain(|picture| picture.slot != slot);
                self.picture_pattern_effects.remove(&slot);
                if let Some(session) = self.session.as_mut() {
                    session.clear_picture_effects(slot);
                }
            } else if let Some(picture) =
                self.picture_specs.iter_mut().find(|p| p.slot == slot)
            {
                picture.x = values.0 - picture.correction_dx;
                picture.y = values.1 - picture.correction_dy;
                picture.opacity = values.2 - picture.correction_opacity;
                picture.zoom_x = values.3 - picture.correction_zoom_x;
                picture.zoom_y = values.4 - picture.correction_zoom_y;
                picture.angle_tenths = values.5 - picture.correction_angle_tenths;
            }
            host.pictures_changed = true;
        }
    }

    /// Advances 290 picture pattern-switch effects one frame.
    fn tick_pattern_effects(&mut self, host: &mut crate::frame_host::LoopHost) {
        let slots: Vec<i32> = self.picture_pattern_effects.keys().copied().collect();
        let mut finished: Vec<i32> = Vec::new();
        for slot in slots {
            // StopNonPic freezes background (negative) picture layers;
            // only pictures numbered 0 and above keep animating.
            if self.stop_non_picture && slot < 0 {
                continue;
            }
            let Some(picture) = self.picture_specs.iter_mut().find(|p| p.slot == slot) else {
                self.picture_pattern_effects.remove(&slot);
                continue;
            };
            let effect = self.picture_pattern_effects.get_mut(&slot).unwrap();
            if picture.pattern != effect.current {
                picture.pattern = effect.current;
                host.pictures_changed = true;
            }
            effect.timer += 1;
            if effect.timer < effect.duration.max(1) {
                continue;
            }
            effect.timer = 0;
            if effect.end <= effect.start {
                effect.current = effect.start;
                continue;
            }
            effect.current += effect.direction;
            if effect.once && effect.current > effect.end {
                // Restore now: the effect is removed below, so no later
                // tick would publish the restored pattern.
                effect.current = effect.restore;
                if let Some(picture) =
                    self.picture_specs.iter_mut().find(|p| p.slot == slot)
                {
                    picture.pattern = effect.restore;
                    host.pictures_changed = true;
                }
                finished.push(slot);
            } else if effect.current > effect.end {
                if effect.round_trip {
                    effect.direction = -1;
                    effect.current = effect.end - 1;
                } else {
                    effect.current = effect.start;
                }
            } else if effect.current < effect.start {
                effect.direction = 1;
                effect.current = effect.start + 1;
            }
        }
        for slot in finished {
            self.picture_pattern_effects.remove(&slot);
        }
    }

    /// Colour offset for a character target from flash/flicker effects.
    fn character_colour_offset(&self, target: i32) -> [i32; 3] {
        let mut offset = [0i32; 3];
        if let Some((left, total, rgb)) = self.character_flashes.get(&target) {
            let total = (*total).max(1);
            for c in 0..3 {
                offset[c] += (rgb[c] as f64 * 2.55 * *left as f64 / total as f64) as i32;
            }
        }
        for kind in [2, 3] {
            if let Some((rgb, duration, start)) = self.character_flickers.get(&(target, kind)) {
                let duration = (*duration).max(1) as u64;
                let elapsed = self.frames.saturating_sub(*start);
                let phase = elapsed % (duration * 2);
                let strength = if kind == 2 {
                    if phase < duration { 1.0 } else { 0.0 }
                } else {
                    let p = elapsed % duration;
                    1.0 - p as f64 / duration as f64
                };
                for c in 0..3 {
                    offset[c] += (rgb[c] as f64 * 2.55 * strength) as i32;
                }
            }
        }
        offset
    }

    /// Shadow sheet file for a SysDB type 9 entry; empty file means
    /// the entry is "no shadow".
    fn shadow_file(&self, id: i32) -> Option<String> {
        if id < 0 { return None; }
        let bank = self.interpreter.database()?
            .bank(crate::interpreter::database::Kind::System)?;
        let entry_type = bank.type_at(9)?;
        let entry = usize::try_from(id).ok()?;
        if entry_type.entries.get(entry).is_none() || !entry_type.is_string_field(0) {
            return None;
        }
        let file = entry_type.read_string(entry, 0).replace('\\', "/");
        (!file.trim().is_empty()).then(|| file.trim().to_string())
    }

    fn refresh_native_events(&mut self) -> Result<(), String> {
        self.refresh_native_events_inner(true)
    }

    fn refresh_native_events_inner(&mut self, tick_effects: bool) -> Result<(), String> {
        self.sync_event_pages();
        let tile = self.session.as_ref().map(|session| session.tile_size()).unwrap_or(16);
        let patterns = self.session.as_ref().map_or(3, |session| session.chara_patterns());
        let directions = self.session.as_ref().map_or(4, |session| session.chara_directions());
        let mut specs = Vec::new();
        let mut colour_offsets: Vec<[i32; 3]> = Vec::new();
        let mut follower_colours: Vec<[i32; 3]> = Vec::new();
        let mut event_shadows: Vec<Option<String>> = Vec::new();
        let mut event_heights: Vec<i32> = Vec::new();
        let mut follower_shadows: Vec<Option<String>> = Vec::new();
        let mut follower_heights: Vec<i32> = Vec::new();
        {
            let Some(session) = self.session.as_ref() else {
                return Err("native events require render session".into());
            };
            for event in session.map_events() {
                let Some(state) = self.event_actors.get(&event.event_id) else {
                    continue;
                };
                if state.departed {
                    continue;
                }
                let page = state.page_index.and_then(|index| event.pages.get(index));
                let Some(page) = page else { continue };
                let graphic = match &state.actor.graphic_file {
                    Some(file) => file.clone(),
                    None => page.graphic_file.clone(),
                };
                if graphic.trim().is_empty() {
                    continue;
                }
                let mut pixel_x = state.actor.pixel_x.round() as i32;
                let mut pixel_y = state.actor.pixel_y.round() as i32;
                if let Some((frames, total, dx, dy)) = self.character_shakes.get(&event.event_id) {
                    let sign = if (total - frames) % 2 == 0 { 1 } else { -1 };
                    pixel_x += dx * sign;
                    pixel_y += dy * sign;
                }
                // Flicker (点滅) is a colour blink, handled by the
                // colour offset; it never hides the sprite, and a
                // flash does not override the page opacity.
                let opacity = state.actor.opacity.clamp(0, 255);
                colour_offsets.push(self.character_colour_offset(event.event_id));
                event_shadows.push(self.shadow_file(i32::from(page.shadow_graphic_id)));
                event_heights.push(state.actor.draw_height_px());
                specs.push((
                    graphic,
                    pixel_x.div_euclid(tile),
                    pixel_y.div_euclid(tile),
                    state.actor.facing.row(),
                    state.actor.draw_column(patterns, directions),
                    opacity,
                    pixel_x,
                    pixel_y,
                    state.actor.above_hero,
                    i32::from(page.graphic_render_mode),
                ));
            }
        }

        let mut follower_specs = Vec::new();
        if self.party_following && !self.party_transparent {
            for index in 0..self.follower_actors.len() {
                let Some(member) = self.party_members.get(index + 1) else {
                    continue;
                };
                let actor = &self.follower_actors[index];
                let graphic = match &actor.graphic_file {
                    Some(file) if !file.trim().is_empty() => Some(file.clone()),
                    Some(_) => None,
                    None => member.clone(),
                };
                let Some(graphic) = graphic.filter(|name| !name.trim().is_empty()) else {
                    continue;
                };
                let target = -3 - index as i32;
                let mut pixel_x = actor.pixel_x.round() as i32;
                let mut pixel_y = actor.pixel_y.round() as i32;
                if let Some((frames, total, dx, dy)) = self.character_shakes.get(&target) {
                    let sign = if (total - frames) % 2 == 0 { 1 } else { -1 };
                    pixel_x += dx * sign;
                    pixel_y += dy * sign;
                }
                let opacity = actor.opacity.clamp(0, 255);
                follower_colours.push(self.character_colour_offset(target));
                {
                    use crate::interpreter::refs::sys_var_key;
                    let vars = &self.interpreter.variables;
                    let leader = vars.get(&sys_var_key(36)).copied().unwrap_or(0);
                    let own = vars.get(&sys_var_key(87 + index as i32)).copied().unwrap_or(-1);
                    follower_shadows.push(self.shadow_file(if own < 0 { leader } else { own }));
                }
                follower_heights.push(actor.draw_height_px());
                follower_specs.push((
                    graphic,
                    crate::game_session::FollowerSprite {
                        pixel_x,
                        pixel_y,
                        row: actor.facing.row(),
                        col: if self.party_synchro {
                            self.hero_actor.draw_column(patterns, directions)
                        } else {
                            actor.draw_column(patterns, directions)
                        },
                        opacity,
                        above_hero: actor.above_hero,
                        height_px: actor.draw_height_px(),
                    },
                ));
            }
        }

        // Colour offsets are index-parallel to the drawn event/follower
        // specs above, so flash/flicker tints survive the route actors.
        // The hero reads the same pre-decrement state as events and
        // followers, so a one-frame flash or shake still shows.
        let hero_colour = self.character_colour_offset(-2);
        let hero_shake = self.character_shakes.get(&-2).map_or((0, 0), |(frames, total, dx, dy)| {
            let sign = if (total - frames) % 2 == 0 { 1 } else { -1 };
            (dx * sign, dy * sign)
        });
        if tick_effects {
            self.character_shakes.retain(|_, shake| {
                shake.0 -= 1;
                shake.0 > 0
            });
            self.character_flashes.retain(|_, flash| {
                flash.0 -= 1;
                flash.0 > 0
            });
        }
        if let Some(session) = self.session.as_mut() {
            session.set_character_colour_offsets(hero_colour, colour_offsets, follower_colours);
            session.set_hero_shake_offset(hero_shake.0, hero_shake.1);
        }
        if self.native_event_specs != specs {
            let Some(session) = self.session.as_mut() else {
                return Err("native events require render session".into());
            };
            session.set_events_px(&specs)?;
            self.native_event_specs = specs;
        }
        if self.native_follower_specs != follower_specs {
            let Some(session) = self.session.as_mut() else {
                return Err("native events require render session".into());
            };
            session.set_followers(&follower_specs)?;
            self.native_follower_specs = follower_specs;
        }
        let hero_shadow = {
            use crate::interpreter::refs::sys_var_key;
            let leader = self.interpreter.variables
                .get(&sys_var_key(36)).copied().unwrap_or(0);
            self.shadow_file(leader)
        };
        if let Some(session) = self.session.as_mut() {
            session.set_shadow_sheets(
                hero_shadow.as_deref(),
                &event_shadows,
                &follower_shadows,
            );
            session.set_entity_heights(&event_heights, &follower_heights);
            session.set_hero_height_px(self.hero_actor.draw_height_px());
        }
        Ok(())
    }

    /// Live event pixel positions by event id, sorted, for tools.
    pub fn party_members(&self) -> &[Option<String>] {
        &self.party_members
    }

    pub fn event_pixel_positions(&self) -> Vec<(i32, (i32, i32))> {
        let mut positions: Vec<_> = self
            .event_actors
            .iter()
            .filter(|(_, state)| !state.departed)
            .map(|(id, state)| {
                (
                    *id,
                    (
                        state.actor.pixel_x.round() as i32,
                        state.actor.pixel_y.round() as i32,
                    ),
                )
            })
            .collect();
        if positions.is_empty() {
            positions = self
                .event_positions
                .iter()
                .map(|(id, position)| (*id, *position))
                .collect();
        }
        positions.sort_by_key(|(id, _)| *id);
        positions
    }

    pub fn gameplay_diagnostics(&self) -> String {
        let mut variables: Vec<_> = self.interpreter.variables.iter()
            .filter(|(_, value)| **value != 0).collect();
        variables.sort_by_key(|(key, _)| **key);
        let mut common_self: Vec<_> = self.interpreter.common_self_store.iter()
            .map(|(id, (numbers, _))| {
                let mut slots: Vec<_> = numbers.iter()
                    .filter(|(_, value)| **value != 0)
                    .map(|(key, value)| (-1_000_000 - key, *value)).collect();
                slots.sort();
                (*id, slots)
            }).filter(|(_, slots)| !slots.is_empty()).collect();
        common_self.sort();
        let departed: Vec<i32> = self.event_actors.iter()
            .filter(|(_, state)| state.departed).map(|(id, _)| *id).collect();
        let mut event_detail: Vec<_> = self.event_actors.iter()
            .map(|(id, state)| (*id, state.page_index, state.actor.opacity,
                state.actor.graphic_file.clone(), state.departed))
            .collect();
        event_detail.sort_by_key(|detail| detail.0);
        format!("frames={} map={:?} pc={} blocked={:?} finished={} pictures={:?}\nhero={:?} hero_pixel={:?} hero_sprite={:?} hero_actor_opacity={} hero_graphic={:?} applied_graphic={:?} party={:?} following={} transparent={} departed={departed:?} events={:?} event_detail={event_detail:?}\nvariables={variables:?} common_self={common_self:?}\n{}\n{}\nrecent foreground commands:\n{}",
            self.frames,self.session.as_ref().map(|s|s.map_name()),self.interpreter.current_pc(),
            self.interpreter.blocking(),self.interpreter.is_finished(),self.picture_specs,
            self.session.as_ref().map(|s| s.hero_tile()),
            self.session.as_ref().map(|s| s.hero_pixel_pos()),
            self.session.as_ref().map(|s| s.hero_sprite_state()),
            self.hero_actor.opacity, self.hero_actor.graphic_file, self.applied_hero_graphic,
            self.party_members, self.party_following, self.party_transparent,
            self.event_pixel_positions(),
            self.common_runners.diagnostics(),self.map_runners.diagnostics(),self.interpreter.recent_commands())
    }

    /// Advances the frame identity when the content changed.
    pub fn mark_frame(&mut self) {
        self.frame_version = self.frame_version.wrapping_add(1);
    }

    pub fn frame_version(&self) -> u64 {
        self.frame_version
    }

    pub fn quit_requested(&self) -> bool {
        self.quit_requested
    }

    pub fn frames(&self) -> u64 {
        self.frames
    }

    pub fn events_applied(&self) -> u64 {
        self.events_applied
    }

    /// The outcome the driver should act on.
    pub fn outcome(&self) -> StepOutcome {
        if self.quit_requested {
            StepOutcome::Quit
        } else {
            StepOutcome::Continue
        }
    }
}

/// Loads a transition mask image by its database file name. The name is
/// Data-relative and usually carries its folder; bare names also probe
/// the standard graphic folders.
fn load_mask_image(root: &std::path::Path, file: &str) -> Option<Image> {
    let cleaned = file.trim_start_matches('/');
    let rel = cleaned.strip_prefix("Data/").unwrap_or(cleaned);
    let base = rel.rsplit('/').next().unwrap_or(rel);
    let candidates = [
        format!("Data/{rel}"),
        rel.to_string(),
        format!("Data/SystemGraphic/{base}"),
        format!("Data/Picture/{base}"),
        format!("Data/SystemFile/{base}"),
    ];
    for candidate in candidates {
        if let Some(bytes) = crate::deployment_files::read_file(root, &candidate) {
            if let Ok(image) = crate::png::decode_any(&bytes) {
                return Some(image);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::input::{KEY_OK, MOUSE_LEFT};
    use crate::interpreter::Host;

    /// Records what the interpreter asked the host to present.
    #[derive(Default)]
    struct TestHost {
        messages: Vec<String>,
    }

    impl Host for TestHost {
        fn on_message(&mut self, text: &str) {
            self.messages.push(text.to_string());
        }
    }

    fn state() -> AppState {
        let mut s = AppState::new(1280, 960);
        s.input.resize_window(1280, 960);
        s
    }

    #[test]
    fn a_quit_event_ends_the_loop() {
        let mut s = state();
        s.apply_event(&AppEvent::Quit);
        assert_eq!(s.outcome(), StepOutcome::Quit);
        assert!(s.quit_requested());
    }

    #[test]
    fn a_resize_event_updates_the_viewport() {
        let mut s = state();
        s.apply_event(&AppEvent::Resized {
            width: 1920,
            height: 1080,
        });
        assert_eq!(s.input.viewport().window_width, 1920);
        assert_eq!(s.input.viewport().window_height, 1080);
    }

    #[test]
    fn a_touch_at_a_known_window_point_yields_wolf_mouse_code_20() {
        // This is the task's acceptance criterion, at the level the loop controls.
        let mut s = state();
        // Tap the centre of the title menu's second entry: game (254, 405) in a
        // 1280x960 window with no letterboxing.
        let vp = *s.input.viewport();
        let (wx, wy) = vp.to_window(254, 405);
        s.apply_event(&AppEvent::Finger {
            x: wx / vp.window_width as f32,
            y: wy / vp.window_height as f32,
            down: true,
            canceled: false,
        });

        assert_eq!(s.input.poll_key(), MOUSE_LEFT, "touch must look like a click");
        let (gx, gy) = s.input.cursor().expect("a cursor position");
        assert!((150..360).contains(&gx), "cursor x {gx} not on the entry");
        assert!((370..440).contains(&gy), "cursor y {gy} not on the entry");
    }

    #[test]
    fn a_touch_release_clears_the_button_but_keeps_the_latch() {
        let mut s = state();
        s.apply_event(&AppEvent::Finger {
            x: 0.5,
            y: 0.5,
            down: true,
            canceled: false,
        });
        s.apply_event(&AppEvent::Finger {
            x: 0.5,
            y: 0.5,
            down: false,
            canceled: false,
        });
        assert!(!s.input.is_down(1));
        // The latch survives so a menu polling on the next frame still sees it.
        assert_eq!(s.input.poll_key(), MOUSE_LEFT);
    }

    #[test]
    fn a_canceled_touch_releases_the_button() {
        let mut s = state();
        s.apply_event(&AppEvent::Finger {
            x: 0.5,
            y: 0.5,
            down: true,
            canceled: false,
        });
        s.apply_event(&AppEvent::Finger {
            x: 0.5,
            y: 0.5,
            down: true,
            canceled: true,
        });
        assert!(!s.input.is_down(1));
    }

    #[test]
    fn touch_and_mouse_reach_the_same_input_state() {
        // The point of one loop: two event sources, one path.
        let mut by_touch = state();
        by_touch.apply_event(&AppEvent::Finger {
            x: 0.5,
            y: 0.5,
            down: true,
            canceled: false,
        });

        let mut by_mouse = state();
        by_mouse.apply_event(&AppEvent::Button {
            x: 640.0,
            y: 480.0,
            button: 1,
            down: true,
        });

        assert_eq!(by_touch.input.poll_key(), by_mouse.input.poll_key());
        assert_eq!(by_touch.input.cursor(), by_mouse.input.cursor());
    }

    #[test]
    fn event_self_banks_are_isolated_by_event_and_map_while_globals_stay_shared() {
        use crate::interpreter::refs::self_var_key;
        let key = self_var_key(3);
        let mut state = AppState::new(320, 240);
        state.set_map_context("Map001");
        state.install_event_self_bank(10);
        state.interpreter.variables.insert(key, 42);
        state.interpreter.strings.insert(key, "first event".into());
        state.interpreter.variables.insert(7, 99);
        state.store_event_self_bank();
        state.install_event_self_bank(11);
        assert!(!state.interpreter.variables.contains_key(&key));
        assert!(!state.interpreter.strings.contains_key(&key));
        state.interpreter.variables.insert(key, 84);
        state.store_event_self_bank();
        state.install_event_self_bank(10);
        assert_eq!(state.interpreter.variables.get(&key), Some(&42));
        assert_eq!(state.interpreter.strings.get(&key).map(String::as_str), Some("first event"));
        assert_eq!(state.interpreter.variables.get(&7), Some(&99));
        state.set_map_context("Map002");
        state.install_event_self_bank(10);
        assert!(!state.interpreter.variables.contains_key(&key));
        state.set_map_context("Map001");
        state.install_event_self_bank(11);
        assert_eq!(state.interpreter.variables.get(&key), Some(&84));
    }

    #[test]
    fn transfer_preserves_running_events_original_self_context() {
        use crate::interpreter::refs::self_var_key;
        use crate::wolfformat::event_command::EventCommand;
        let key = self_var_key(0);
        let mut state = AppState::new(320, 240);
        state.set_map_context("Map001");
        state.install_event_self_bank(10);
        state.interpreter.start(vec![EventCommand { command_type: 101, param_count: 1,
            params: vec![], branch_depth: 0, strings: vec!["running".into()], route: None }]);
        state.step_native(&[]);
        state.set_map_context("Map002");
        state.interpreter.variables.insert(key, 123);
        state.interpreter.advance();
        state.step_native(&[]);
        assert!(state.active_map_event.is_none());
        state.install_event_self_bank(10);
        assert!(!state.interpreter.variables.contains_key(&key));
        state.set_map_context("Map001");
        state.install_event_self_bank(10);
        assert_eq!(state.interpreter.variables.get(&key), Some(&123));
    }

    #[test]
    fn failed_gameplay_initialization_preserves_existing_interpreter_state() {
        let root = std::env::temp_dir().join(format!("wolf-bad-deployment-{}", std::process::id()));
        let basic = root.join("BasicData");
        std::fs::create_dir_all(&basic).unwrap();
        std::fs::write(basic.join("CDataBase.dat"), b"corrupt database").unwrap();
        let mut state = AppState::new(320, 240);
        state.interpreter.set_database(crate::interpreter::database::Database::default());
        state.interpreter.variables.insert(123, 456);
        let error = state.initialize_gameplay(&root).unwrap_err();
        assert!(error.contains("CDataBase.dat"), "{error}");
        assert!(state.interpreter.database().is_some());
        assert_eq!(state.interpreter.variables.get(&123), Some(&456));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn native_choices_move_once_per_press_and_confirm() {
        use crate::wolfformat::event_command::EventCommand;
        let mut state = AppState::new(320, 240);
        state.interpreter.start(vec![EventCommand {
            command_type: 102, param_count: 1, params: vec![], branch_depth: 0,
            strings: vec!["first".into(), "second".into()], route: None,
        }]);
        state.step_native(&[]);
        let down = AppEvent::Key { scancode: 81, down: true, repeat: false };
        state.step_native(&[down]);
        assert_eq!(state.selected_choice, 1);
        state.step_native(&[]);
        assert_eq!(state.selected_choice, 1);
        state.step_native(&[
            AppEvent::Key { scancode: 81, down: false, repeat: false },
            AppEvent::Key { scancode: 40, down: true, repeat: false },
        ]);
        assert!(state.interpreter.is_finished());
        assert!(state.runtime_error.is_none());
    }

    #[test]
    fn choice_initial_row_and_cursor_variable_follow_sys7_and_sys20() {
        use crate::interpreter::refs::sys_var_key;
        use crate::wolfformat::event_command::EventCommand;
        let mut state = AppState::new(320, 240);
        state
            .interpreter
            .variables
            .insert(sys_var_key(7), 1);
        state.interpreter.start(vec![EventCommand {
            command_type: 102, param_count: 1, params: vec![], branch_depth: 0,
            strings: vec!["first".into(), "second".into()], route: None,
        }]);
        state.step_native(&[]);
        state.step_native(&[]);
        assert_eq!(state.selected_choice, 1, "Sys7 picks the initial row");
        assert_eq!(
            state.interpreter.variables.get(&sys_var_key(20)),
            Some(&1),
            "Sys20 tracks the cursor row"
        );
        // Moving queues the Sys18 select SE (entry 1 by default).
        let host = state
            .step_native(&[AppEvent::Key { scancode: 82, down: true, repeat: false }]);
        assert_eq!(state.selected_choice, 0);
        assert!(
            host.sound_commands
                .iter()
                .any(|c| c.command_type == 140 && c.params == vec![(2 << 4) | (1 << 8)]),
            "select SE queued: {:?}",
            host.sound_commands
        );
    }

    #[test]
    fn holding_a_direction_repeats_in_choices() {
        use crate::wolfformat::event_command::EventCommand;
        let mut state = AppState::new(320, 240);
        state.interpreter.start(vec![EventCommand {
            command_type: 102, param_count: 1, params: vec![], branch_depth: 0,
            strings: vec!["a".into(), "b".into(), "c".into()], route: None,
        }]);
        state.step_native(&[]);
        state.step_native(&[AppEvent::Key { scancode: 81, down: true, repeat: false }]);
        assert_eq!(state.selected_choice, 1);
        // Held: no repeat during the Sys15 delay, then Sys16 repeats.
        for _ in 0..13 {
            state.step_native(&[]);
        }
        assert_eq!(state.selected_choice, 1);
        for _ in 0..27 {
            state.step_native(&[]);
        }
        assert_ne!(state.selected_choice, 1, "hold must repeat");
    }

    #[test]
    fn a_key_event_maps_to_a_wolf_key() {
        let mut s = state();
        // SDL_SCANCODE_RETURN = 40.
        s.apply_event(&AppEvent::Key {
            scancode: 40,
            down: true,
            repeat: false,
        });
        assert_eq!(s.input.poll_key(), KEY_OK);
    }

    #[test]
    fn a_repeat_key_event_is_ignored() {
        let mut s = state();
        s.apply_event(&AppEvent::Key {
            scancode: 40,
            down: true,
            repeat: true,
        });
        assert_eq!(s.input.poll_key(), 0, "auto-repeat must not re-trigger");
    }

    #[test]
    fn a_key_up_releases_the_key() {
        let mut s = state();
        s.apply_event(&AppEvent::Key {
            scancode: 40,
            down: true,
            repeat: false,
        });
        s.input.consume_key();
        s.apply_event(&AppEvent::Key {
            scancode: 40,
            down: false,
            repeat: false,
        });
        assert_eq!(s.input.poll_key(), 0);
    }

    #[test]
    fn an_unused_scancode_is_not_latched() {
        let mut s = state();
        s.apply_event(&AppEvent::Key {
            scancode: 4,
            down: true,
            repeat: false,
        });
        assert_eq!(s.input.poll_key(), 0);
    }

    #[test]
    fn save_selection_pages_slots_and_marks_official() {
        let slots = (1..=20)
            .map(|slot| SaveSlotInfo {
                slot,
                occupied: slot == 15,
                official: slot == 15,
                label: "official (1,2)".into(),
            })
            .collect();
        let mut selection = SaveSelection::new(slots);
        selection.on_key(2);
        selection.on_key(10);
        assert_eq!(selection.lines().len(), 10);
        assert!(selection.lines()[0].contains("11:"));
        assert!(selection
            .lines()
            .iter()
            .any(|line| line.contains("> 15: official (1,2) [official]")));
        selection.on_key(4);
        assert!(selection.lines()[0].contains("1:"));
        selection.on_key(6);
        assert!(selection.lines()[0].contains("11:"));
        assert!(matches!(
            selection.on_key(10),
            SaveSelectionResult::Confirmed(SaveAction::Load, 15)
        ));
    }

    #[test]
    fn stepping_runs_the_interpreter_and_counts_frames() {
        let mut s = state();
        let mut host = TestHost::default();
        s.interpreter.start(vec![crate::wolfformat::event_command::EventCommand {
            param_count: 1,
            command_type: 101,
            params: Vec::new(),
            branch_depth: 0,
            strings: vec!["hello".to_string()],
            route: None,
        }]);
        s.step(&[], &mut host);
        assert_eq!(host.messages, vec!["hello"]);
        assert_eq!(s.frames(), 1);
    }

    #[test]
    fn stepping_after_quit_does_nothing() {
        let mut s = state();
        let mut host = TestHost::default();
        s.apply_event(&AppEvent::Quit);
        s.step(&[], &mut host);
        assert_eq!(s.frames(), 0, "no frame after quit");
    }

    #[test]
    fn events_are_applied_before_the_frame_runs() {
        // A tap and the frame it drives must be in the same step, or the menu
        // would react one frame late and a short tap could be missed entirely.
        let mut s = state();
        let mut host = TestHost::default();
        s.apply_event(&AppEvent::Finger {
            x: 0.5,
            y: 0.5,
            down: true,
            canceled: false,
        });
        assert_eq!(s.input.poll_key(), MOUSE_LEFT);
        s.step(&[], &mut host);
        assert!(s.events_applied() >= 1);
    }

    #[test]
    fn the_frame_version_advances_only_when_marked() {
        let mut s = state();
        assert_eq!(s.frame_version(), 0);
        s.mark_frame();
        assert_eq!(s.frame_version(), 1);
        s.step(&[], &mut TestHost::default());
        assert_eq!(s.frame_version(), 1, "stepping alone does not mark a frame");
    }

    #[test]
    fn the_game_size_is_the_virtual_resolution() {
        let s = state();
        assert_eq!(s.game_size(), (1280, 960));
    }

    #[test]
    fn follower_route_request_detaches_and_gates_move_wait() {
        let mut s = state();
        let mut host = crate::frame_host::LoopHost::default();
        host.route_requests.push((
            crate::move_route::RouteTarget::Follower(0),
            crate::wolfformat::event_command::MoveRoute {
                animation_frequency: 3,
                move_speed: 3,
                move_frequency: 3,
                move_route_mode: 0,
                behavior_options_raw: 3,
                route_options_raw: 2,
                steps: vec![crate::wolfformat::event_command::RouteStep {
                    step_type: 2,
                    args_u4: Vec::new(),
                    args_u1: vec![0],
                }],
            },
            None,
        ));
        s.queue_route_requests(&mut host);
        assert!(s.follower_detached[0]);
        assert!(s.follower_actors[0].route.is_some());
        assert!(!s.routes_idle());
    }

    #[test]
    fn cross_map_event_teleport_parks_and_departs() {
        let mut s = state();
        s.event_actors.insert(
            3,
            EventActorState {
                actor: crate::move_route::ActorState::new(80.0, 40.0, 1, 4),
                page_index: Some(0),
                cooldown: 0,
                custom_route_done: false,
                departed: false,
            },
        );
        let mut host = crate::frame_host::LoopHost::default();
        host.character_ops.push(crate::frame_host::CharacterOp::CrossMapTeleport {
            target: 3,
            map_id: 7,
            tile_x: 4,
            tile_y: 5,
        });
        s.apply_character_ops(&mut host);
        assert!(s.event_actors[&3].departed);
        let parked = &s.parked_events["Map007"][&3];
        assert_eq!((parked.0, parked.1), (4, 5));
        assert!(s.event_pixel_positions().is_empty());
    }

    #[test]
    fn route_to_parked_event_brings_it_back() {
        let mut s = state();
        s.event_actors.insert(
            7,
            EventActorState {
                actor: crate::move_route::ActorState::new(80.0, 40.0, 1, 4),
                page_index: Some(0),
                cooldown: 0,
                custom_route_done: false,
                departed: true,
            },
        );
        let mut host = crate::frame_host::LoopHost::default();
        host.route_requests.push((
            crate::move_route::RouteTarget::MapEvent(7),
            crate::wolfformat::event_command::MoveRoute {
                animation_frequency: 3,
                move_speed: 3,
                move_frequency: 3,
                move_route_mode: 0,
                behavior_options_raw: 3,
                route_options_raw: 2,
                steps: vec![crate::wolfformat::event_command::RouteStep {
                    step_type: 2,
                    args_u4: Vec::new(),
                    args_u1: vec![0],
                }],
            },
            None,
        ));
        s.queue_route_requests(&mut host);
        assert!(!s.event_actors[&7].departed);
        assert!(s.event_actors[&7].actor.route.is_some());
        assert!(host.unsupported_ops.is_empty());
    }

    #[test]
    fn reset_event_queues_clears_reserved_calls_and_freeze_state() {
        let mut s = state();
        s.reserved_common_events
            .push_back(crate::interpreter::ReservedCommonEvent {
                id: 1,
                self_variables: std::collections::HashMap::new(),
                self_strings: std::collections::HashMap::new(),
                return_destination: None,
                return_self_index: -1,
            });
        s.pending_map_event_calls.push_back(2);
        s.stop_non_picture = true;
        s.move_during_event = false;
        s.reset_event_queues();
        assert!(s.reserved_common_events.is_empty());
        assert!(s.pending_map_event_calls.is_empty());
        assert!(!s.stop_non_picture());
        assert!(s.move_during_event());
    }

    #[test]
    fn flicker_phase_runs_from_the_effect_start() {
        let mut s = state();
        s.frames = 1_000;
        s.character_flickers.insert((-2, 2), ([100, 0, 0], 10, s.frames));
        assert!(s.character_colour_offset(-2)[0] > 0);
        s.frames += 10;
        assert_eq!(s.character_colour_offset(-2)[0], 0);
        s.frames += 10;
        assert!(s.character_colour_offset(-2)[0] > 0);
    }

    #[test]
    fn pattern_effects_freeze_on_negative_slots_under_stop_non_picture() {
        let mut s = state();
        for slot in [-1, 1] {
            let mut spec = crate::picture::PictureSpec::new(
                slot,
                "sheet.png".to_string(),
                0,
                0,
                0,
            );
            spec.pattern = 0;
            s.picture_specs.push(spec);
            s.picture_pattern_effects.insert(
                slot,
                PatternEffect {
                    start: 0,
                    end: 2,
                    current: 0,
                    direction: 1,
                    duration: 1,
                    timer: 0,
                    round_trip: false,
                    once: false,
                    restore: 0,
                },
            );
        }
        s.stop_non_picture = true;
        let mut host = crate::frame_host::LoopHost::default();
        s.tick_pattern_effects(&mut host);
        assert_eq!(s.picture_pattern_effects[&-1].current, 0);
        assert_eq!(s.picture_pattern_effects[&1].current, 1);
    }

    #[test]
    fn party_commands_keep_follower_members() {
        let mut s = state();
        s.party_members = vec![Some("leader.png".to_string())];
        let command = |params: Vec<i32>, strings: Vec<String>| {
            crate::wolfformat::event_command::EventCommand {
                param_count: params.len() as u8 + 1,
                command_type: 270,
                params,
                branch_depth: 0,
                strings,
                route: None,
            }
        };
        let mut host = crate::frame_host::LoopHost::default();
        host.party_commands.push(command(
            vec![2, 2],
            vec!["follower.png".to_string()],
        ));
        host.party_commands.push(command(vec![4 | (7 << 4), 0], Vec::new()));
        host.party_commands.push(command(vec![0, 2], Vec::new()));
        s.apply_party_commands(&mut host);
        assert_eq!(s.party_members, vec![Some("leader.png".to_string())]);

        host.party_commands.push(command(vec![4 | (8 << 4), 0], Vec::new()));
        s.apply_party_commands(&mut host);
        assert_eq!(
            s.party_members,
            vec![
                Some("leader.png".to_string()),
                Some("follower.png".to_string()),
            ]
        );

        // Members are 1-based: replace member 1 is the leader, and
        // inserting members 1, 2, 3 in order (the party-init loop)
        // builds the party in order after an erase-all.
        host.party_commands.push(command(
            vec![2, 1],
            vec!["new-leader.png".to_string()],
        ));
        s.apply_party_commands(&mut host);
        assert_eq!(s.party_members[0].as_deref(), Some("new-leader.png"));
        host.party_commands.push(command(vec![4 | (1 << 4), 0], Vec::new()));
        for (member, name) in [(1, "a.png"), (2, "b.png"), (3, "c.png")] {
            host.party_commands
                .push(command(vec![1, member], vec![name.to_string()]));
        }
        s.apply_party_commands(&mut host);
        assert_eq!(
            s.party_members,
            vec![
                Some("a.png".to_string()),
                Some("b.png".to_string()),
                Some("c.png".to_string()),
                None,
            ]
        );
        // Removing member 1 promotes member 2.
        host.party_commands.push(command(vec![0, 1], Vec::new()));
        s.apply_party_commands(&mut host);
        assert_eq!(s.party_members[0].as_deref(), Some("b.png"));
        assert_eq!(s.hero_graphic_name.as_deref(), Some("b.png"));
    }
}
