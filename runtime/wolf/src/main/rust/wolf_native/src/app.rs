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
}

#[derive(Default)]
struct EventSelfBank {
    numbers: std::collections::HashMap<i32, i32>,
    strings: std::collections::HashMap<i32, String>,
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
    event_opacities: std::collections::HashMap<i32,u8>,
    /// Live pixel position per map event id (290 shift / 130 move);
    /// absent means the event still sits on its authored tile.
    event_positions: std::collections::HashMap<i32, (i32, i32)>,
    event_directions: std::collections::HashMap<i32, i32>,
    /// 290 toggles by (target, kind): flicker/auto-flash/animation.
    character_toggles: std::collections::HashMap<(i32, i32), i32>,
    /// Remaining shake frames by target, with the shake offset.
    character_shakes: std::collections::HashMap<i32, (i32, i32, i32)>,
    /// Remaining flash frames by target.
    character_flashes: std::collections::HashMap<i32, i32>,
    /// Cached 124 position-query grids for the current map.
    map_snapshot_cache: Option<(String, crate::frame_host::MapSnapshot)>,
    /// Picture pattern-switch effects by slot.
    picture_pattern_effects: std::collections::HashMap<i32, PatternEffect>,
    /// Last 270 leader graphic applied to the hero, if any.
    hero_graphic_name: Option<String>,
    party_hero_visible: bool,
    saved_party_graphic: Option<Option<String>>,
    saved_party_visible: bool,
    native_event_specs: Vec<(String,i32,i32,u32,u32,i32,i32,i32)>,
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
    event_self_banks: std::collections::HashMap<(String, i32), EventSelfBank>,
    active_map_event: Option<(String, i32)>,
    map_context: String,
    pub event_scheduler: crate::event_scheduler::EventScheduler,
    selected_choice: i32,
    last_refused_touch: Option<(i32, i32)>,
    ui_press_edges: u64,
    picture_specs: Vec<crate::picture::PictureSpec>,
    pub session: Option<GameSession>,
    /// See `LoopHost::collect_unsupported`.
    pub collect_unsupported: bool,
    pub unsupported_ops: Vec<String>,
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
            event_opacities: std::collections::HashMap::new(),
            event_positions: std::collections::HashMap::new(),
            event_directions: std::collections::HashMap::new(),
            character_toggles: std::collections::HashMap::new(),
            character_shakes: std::collections::HashMap::new(),
            character_flashes: std::collections::HashMap::new(),
            map_snapshot_cache: None,
            picture_pattern_effects: std::collections::HashMap::new(),
            hero_graphic_name: None,
            party_hero_visible: true,
            saved_party_graphic: None,
            saved_party_visible: true,
            native_event_specs: Vec::new(),
            save_root: None,
            empty_auto_inputs: 0,
            empty_picture_effects: 0,
            no_target_routes: 0,
            hero_route_speed: 4,
            banned_keys: Vec::new(),
            movement_banned_keys: Vec::new(),
            text_input: None,
            common_runners: crate::common_runners::CommonRunners::default(),
            map_runners: crate::map_runners::MapRunners::default(),
            gameplay_ready: false,
            event_self_banks: std::collections::HashMap::new(),
            active_map_event: None,
            map_context: String::new(),
            event_scheduler: crate::event_scheduler::EventScheduler::default(),
            selected_choice: 0,
            last_refused_touch: None,
            ui_press_edges: 0,
            picture_specs: Vec::new(),
            session: None,
            collect_unsupported: false,
            unsupported_ops: Vec::new(),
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
        self.set_map_context(session.map_name());
        self.session = Some(session);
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
            self.character_toggles.clear();
            self.character_shakes.clear();
            self.character_flashes.clear();
            self.map_snapshot_cache = None;
            self.native_event_specs.clear();
            self.event_scheduler.reset();
        }
    }

    /// Initializes native gameplay dependencies. Rendering-only sessions do not
    /// implicitly start events or require database assets.
    pub fn initialize_gameplay(&mut self, data_dir: &std::path::Path) -> Result<(), String> {
        self.interpreter.load_deployment(data_dir)?;
        self.common_runners = crate::common_runners::CommonRunners::new(&self.interpreter);
        self.gameplay_ready = true;
        Ok(())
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

    /// Map id -> file stem. Ids index system database type 0, whose first
    /// field is the real file (`MapData/SampleMapA.mps`); numbered
    /// `MapNNN.mps` names are only the fallback. `map_id < 0` stays.
    fn apply_teleport(&mut self, map_id: i32, tx: i32, ty: i32) -> Result<(), String> {
        let Some(session) = self.session.as_mut() else { return Ok(()) };
        if map_id < 0 {
            session.set_hero(tx, ty);
            return Ok(());
        }
        let named = self.interpreter.database()
            .and_then(|db| db.bank(crate::interpreter::database::Kind::System))
            .and_then(|bank| bank.type_at(0))
            .and_then(|type0| {
                if type0.is_string_field(0) {
                    let file = type0.read_string(map_id as usize, 0).replace('\\', "/");
                    let stem = file.rsplit('/').next().unwrap_or(&file);
                    let stem = stem.strip_suffix(".mps").unwrap_or(stem);
                    (!stem.trim().is_empty()).then(|| stem.trim().to_string())
                } else {
                    None
                }
            });
        match named {
            Some(name) => session.teleport_to(&name, tx, ty),
            None => session.teleport(map_id, tx, ty),
        }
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
        if !self.gameplay_ready || !self.interpreter.is_finished() {
            return;
        }
        use crate::input::{KEY_CANCEL, KEY_DOWN, KEY_LEFT, KEY_OK, KEY_RIGHT, KEY_UP};
        let dir = [(KEY_DOWN, 0, 1), (KEY_LEFT, -1, 0), (KEY_RIGHT, 1, 0), (KEY_UP, 0, -1)]
            .into_iter()
            .filter(|(key, _, _)| !self.movement_banned_keys.contains(key))
            .find(|(key, _, _)| self.input.is_key_down(*key));
        let confirm = self.input.is_key_down(KEY_OK) && !self.banned_keys.contains(&KEY_OK);
        let _ = KEY_CANCEL;
        let Some(session) = self.session.as_mut() else { return };
        if session.hero_is_moving() {
            return;
        }
        if let Some((_, dx, dy)) = dir {
            match session.try_move_hero(dx, dy) {
                Ok(dest) => {
                    self.last_refused_touch = None;
                    self.fire_trigger(dest, &[3, 4]);
                }
                Err(dest) => {
                    if self.last_refused_touch != Some(dest) {
                        self.last_refused_touch = Some(dest);
                        self.fire_trigger(dest, &[3]);
                    }
                    self.fire_trigger(dest, &[4]);
                }
            }
        } else if confirm {
            let (hx, hy) = session.hero_tile();
            let (dx, dy) = match session.hero_facing_row() {
                1 => (-1, 0),
                2 => (1, 0),
                3 => (0, -1),
                _ => (0, 1),
            };
            // Action events fire in front, or under the hero for
            // counter/ground triggers.
            if !self.fire_trigger((hx + dx, hy + dy), &[0]) {
                self.fire_trigger((hx, hy), &[0]);
            }
            self.input.consume_key();
        }
    }

    /// Starts the first event at `tile` whose active page trigger is in
    /// `triggers` (0 action, 3 player touch, 4 event touch), honouring
    /// page range extension. Returns whether one fired.
    fn fire_trigger(&mut self, tile: (i32, i32), triggers: &[i32]) -> bool {
        if !self.interpreter.is_finished() {
            return false;
        }
        let Some(session) = &self.session else { return false };
        let variables = self.interpreter.variables.clone();
        let banks = &self.event_self_banks;
        let map = self.map_context.clone();
        let positions = &self.event_positions;
        let tile_size = session.tile_size();
        let found = session.map_events().iter().find_map(|event| {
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
            let (event_x, event_y) = positions
                .get(&event.event_id)
                .map(|(px, py)| (px.div_euclid(tile_size), py.div_euclid(tile_size)))
                .unwrap_or((event.x, event.y));
            let in_range = (tile.0 - event_x).abs() <= i32::from(page.range_extension_x)
                && (tile.1 - event_y).abs() <= i32::from(page.range_extension_y);
            in_range.then(|| (event.event_id, page.commands.clone()))
        });
        match found {
            Some((event_id, commands)) => {
                self.store_event_self_bank();
                self.install_event_self_bank(event_id);
                self.interpreter.start(commands);
                true
            }
            None => false,
        }
    }

    pub fn step_native(&mut self, events: &[AppEvent]) -> crate::frame_host::LoopHost {
        if let Some(session)=self.session.as_mut() {session.tick_picture_effects();}
        if self.quit_requested { return crate::frame_host::LoopHost::default(); }
        for event in events { self.apply_event(event); }
        if self.gameplay_ready && self.interpreter.is_finished() {
            self.store_event_self_bank();
            if let Some(session) = &self.session {
                let map_events = session.map_events();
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
        self.control_hero();
        let active = !self.interpreter.is_finished();
        let new_press = self.input.press_edges() != self.ui_press_edges;
        self.ui_press_edges = self.input.press_edges();
        if new_press {
            let key = self.input.poll_key();
            match self.interpreter.blocking() {
                Some(crate::interpreter::Blocking::Message(_)) if key == 10 || key == 11 || key == 20 => {
                    self.interpreter.advance();
                    self.input.consume_key();
                }
                Some(crate::interpreter::Blocking::Choices(options)) => {
                    let count = options.len() as i32;
                    match key {
                        8 if count > 0 => {
                            self.selected_choice = (self.selected_choice - 1 + count) % count
                        }
                        2 if count > 0 => self.selected_choice = (self.selected_choice + 1) % count,
                        4 if !self.interpreter.choose_extra_case(true) && count > 0 => {
                            self.selected_choice = (self.selected_choice - 1 + count) % count
                        }
                        6 if !self.interpreter.choose_extra_case(false) && count > 0 => {
                            self.selected_choice = (self.selected_choice + 1) % count
                        }
                        10 | 20 => self.interpreter.choose(self.selected_choice),
                        11 => {
                            self.interpreter.cancel_choice();
                        }
                        _ => {}
                    }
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
        host.save_root=self.save_root.clone();
        host.current_map_event = self.active_map_event.as_ref().map(|context| context.1);
        if let Some(session) = &self.session {
            host.bounds = session.picture_bounds();
            host.deployment_root = Some(session.deployment_root().to_path_buf());
        }
        host.picture_query_specs = self.picture_specs.clone();
        self.fill_character_snapshot(&mut host);
        self.step(&[], &mut host);
        host.current_map_event = None;
        self.apply_chip_commands(&mut host);
        if self.gameplay_ready && !self.quit_requested && host.error.is_none() {
            if let Err(error) = self.common_runners.tick(&mut self.interpreter, &mut host, 256) {
                self.runtime_error = Some(error);
                self.quit_requested = true;
            }
        }
        self.apply_chip_commands(&mut host);
        if self.gameplay_ready && !self.quit_requested && host.error.is_none() {
            // Parallel map events drive presentation (map zoom, parallax
            // pictures); without them maps render unframed.
            let map = self.map_context.clone();
            let events: Vec<crate::wolfformat::map::MapEvent> = self.session.as_ref()
                .map(|session| session.map_events().to_vec()).unwrap_or_default();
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
        self.apply_chip_commands(&mut host);
        self.apply_character_ops(&mut host);
        self.apply_party_commands(&mut host);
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
        for (flags, duration) in &host.shake_commands {
            if let Err(error) = self.map_shake.configure(*flags, *duration) {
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
        if let Some(opacity) = host.hero_route_opacity {
            if let Some(session) = self.session.as_mut() { session.set_hero_opacity(opacity); }
        }
        if let Some(speed) = host.hero_route_speed { self.hero_route_speed = speed; }
        if self.interpreter.is_finished() { self.store_event_self_bank(); }
        if let Some(map) = self.session.as_ref().map(|session| session.map_name().to_string()) {
            self.set_map_context(&map);
        }
        if active {
            if let Some(session) = self.session.as_mut() {
                match self.interpreter.blocking() {
                    Some(crate::interpreter::Blocking::Message(text)) => session.set_message(Some(text.clone())),
                    Some(crate::interpreter::Blocking::Choices(options)) => session.set_choices(options.clone(), self.selected_choice),
                    _ => {
                        session.set_message(None);
                        session.set_choices(Vec::new(), 0);
                    }
                }
            }
        }
        if !matches!(self.interpreter.blocking(), Some(crate::interpreter::Blocking::Choices(_))) {
            self.selected_choice = 0;
        }
        self.banned_keys = host.banned_keys.clone();
        self.movement_banned_keys = host.movement_banned_keys.clone();
        self.text_input = host.text_input.clone();
        if host.key_consumed { self.input.consume_key(); }
        host.pictures_changed = host.pictures_changed || !host.pictures.is_empty();
        for operation in host.picture_ops.drain(..) {
            match operation {
                crate::frame_host::PictureOp::Erase(from,to) => {
                    if let Some(session)=self.session.as_mut() {
                        for picture in &self.picture_specs {
                            if (from..=to).contains(&picture.slot) {session.clear_picture_effects(picture.slot);}
                        }
                    }
                    self.picture_specs.retain(|picture| !(from..=to).contains(&picture.slot));
                    self.picture_pattern_effects.retain(|slot, _| !(from..=to).contains(slot));
                    host.pictures_changed=true;
                }
                crate::frame_host::PictureOp::ResetEffects(from,to) => {
                    if let Some(session)=self.session.as_mut() {session.clear_picture_queue(from,to);}
                }
                crate::frame_host::PictureOp::Update(mut update) => {
                    if let Some(session)=self.session.as_mut() {session.clear_picture_effects(update.slot);}
                    let previous=self.picture_specs.iter().find(|p|p.slot==update.slot).cloned();
                    update.resolve_same(previous.as_ref());
                    self.picture_specs.retain(|picture| picture.slot != update.slot);
                    if !update.name.is_empty() { self.picture_specs.push(update); }
                    host.pictures_changed=true;
                }
                crate::frame_host::PictureOp::Move(incoming) => {
                    if let Some(existing)=self.picture_specs.iter_mut().find(|p|p.slot==incoming.slot) {
                        existing.apply_move(&incoming);
                        host.pictures_changed=true;
                    }
                }
                crate::frame_host::PictureOp::Effect(command) => {
                    if let (Some(a), Some(b)) = (command.params.get(2), command.params.get(3)) {
                        let from = (*a).min(*b);
                        let to = (*a).max(*b);
                        if self.picture_specs.iter().any(|picture| (from..=to).contains(&picture.slot)) {
                            let kind=command.params.first().copied().unwrap_or(-1);
                            if matches!(kind,144|160) && command.params.len()>=7 {
                                // Pattern switch loop (144) / round-trip
                                // (160): values are the start/end pattern
                                // numbers (1-based), duration frames each.
                                // Re-issuing the same range keeps the
                                // running cycle instead of restarting it.
                                for picture in &self.picture_specs {
                                    if (from..=to).contains(&picture.slot) {
                                        let start = (command.params[4] - 1).max(0);
                                        let end = (command.params[5] - 1).max(start);
                                        let duration = command.params[1].max(1);
                                        let same = self.picture_pattern_effects.get(&picture.slot)
                                            .is_some_and(|e| e.start == start && e.end == end
                                                && e.duration == duration && e.round_trip == (kind == 160));
                                        if !same {
                                            self.picture_pattern_effects.insert(picture.slot, PatternEffect {
                                                start, end, current: start, timer: 0,
                                                duration, round_trip: kind == 160, direction: 1,
                                            });
                                        }
                                    }
                                }
                            } else if matches!(kind,80|96) && command.params.len()==7 {
                                if let Some(session)=self.session.as_mut() {
                                    for picture in &self.picture_specs {
                                        if (from..=to).contains(&picture.slot) {
                                            session.start_colour_pulse(picture.slot,[command.params[4],command.params[5],command.params[6]],command.params[1],kind==96);
                                        }
                                    }
                                } else if host.error.is_none() {host.error=Some("picture effect requires render session".into());}
                            } else if host.error.is_none() { host.error = Some(format!("unimplemented picture effect params={:?}", command.params)); }
                        } else { self.empty_picture_effects += 1; }
                    } else if host.error.is_none() { host.error = Some("picture effect is missing slot range".into()); }
                }
            }
        }
        if host.pictures_changed {
            self.picture_specs.sort_by_key(|picture| picture.slot);
            host.pictures = self.picture_specs.clone();
        }
        if self.gameplay_ready {
            for (id,opacity) in &host.event_route_opacities {
                if self.session.as_ref().is_some_and(|session|session.map_events().iter().any(|event|event.event_id==*id)) {
                    self.event_opacities.insert(*id,*opacity);
                } else if host.error.is_none() {host.error=Some(format!("map event route target {id} not found"));}
            }
            if let Err(error)=self.refresh_native_events() {if host.error.is_none() {host.error=Some(error);}}
        }
        for operation in &host.scroll_locks {
            let result=self.session.as_mut().ok_or("camera lock requires render session".to_string())
                .and_then(|session|session.set_camera_lock(*operation));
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
        let Some(session) = self.session.as_ref() else { return };
        let map_name = session.map_name().to_string();
        let tile = session.tile_size();
        let (width, height) = session.map_size();
        let screen = session.screen_size();
        let origin = session.screen_pos(0, 0);
        host.map_id = self.current_map_id(&map_name);

        let cache_hit = self
            .map_snapshot_cache
            .as_ref()
            .is_some_and(|(name, _)| name == &map_name);
        if !cache_hit {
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
                },
            ));
        }

        let direction = |row: u32| match row {
            1 => 4,
            2 => 6,
            3 => 8,
            _ => 2,
        };
        let (hero_px, hero_py) = session.hero_pixel_pos();
        let (hero_row, hero_col) = session.hero_row_col();
        host.characters.insert(
            -2,
            CharacterSnapshot {
                pixel_x: hero_px,
                pixel_y: hero_py,
                direction: direction(hero_row),
                opacity: i32::from(session.hero_opacity()),
                moving: session.hero_is_moving(),
                active_page: 0,
                run_condition: 0,
                range_x: 0,
                range_y: 0,
                pattern: hero_col as i32,
            },
        );

        let mut events: Vec<_> = session.map_events().iter().collect();
        events.sort_by_key(|event| event.event_id);
        let mut event_at = std::collections::HashMap::new();
        for event in events {
            let (pixel_x, pixel_y) = self
                .event_positions
                .get(&event.event_id)
                .copied()
                .unwrap_or((event.x * tile, event.y * tile));
            event_at
                .entry((pixel_x.div_euclid(tile), pixel_y.div_euclid(tile)))
                .or_insert(event.event_id);
            let page = event
                .active_page(&mut |raw| self.event_variable_value(event.event_id, raw))
                .ok()
                .flatten();
            let (active_page, run_condition, range_x, range_y, pattern, page_row, page_opacity) =
                match page {
                    Some((index, page)) => (
                        index as i32 + 1,
                        page.trigger_condition,
                        i32::from(page.range_extension_x),
                        i32::from(page.range_extension_y),
                        i32::from(page.graphic_col),
                        u32::from(page.graphic_row),
                        i32::from(page.graphic_opacity),
                    ),
                    None => (0, 0, 0, 0, 0, 0, 255),
                };
            host.characters.insert(
                event.event_id,
                CharacterSnapshot {
                    pixel_x,
                    pixel_y,
                    direction: self
                        .event_directions
                        .get(&event.event_id)
                        .copied()
                        .unwrap_or_else(|| direction(page_row)),
                    opacity: self
                        .event_opacities
                        .get(&event.event_id)
                        .map(|opacity| i32::from(*opacity))
                        .unwrap_or(page_opacity),
                    moving: false,
                    active_page,
                    run_condition,
                    range_x,
                    range_y,
                    pattern,
                },
            );
        }

        if let Some((_, snapshot)) = &self.map_snapshot_cache {
            let mut snapshot = snapshot.clone();
            snapshot.tile_size = tile;
            snapshot.camera = (-origin.0, -origin.1);
            snapshot.screen = screen;
            snapshot.event_at = event_at;
            host.map_snapshot = Some(snapshot);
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

    fn event_pixel_base(&self, event_id: i32) -> Option<(i32, i32)> {
        if let Some(position) = self.event_positions.get(&event_id) {
            return Some(*position);
        }
        let session = self.session.as_ref()?;
        let tile = session.tile_size();
        session
            .map_events()
            .iter()
            .find(|event| event.event_id == event_id)
            .map(|event| (event.x * tile, event.y * tile))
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
        for operation in std::mem::take(&mut host.character_ops) {
            match operation {
                CharacterOp::Shift { target: -2, dx, dy } => {
                    if let Some(session) = self.session.as_mut() {
                        // Hero shifts respect tile passability, so a
                        // scripted gravity velocity rests on the ground
                        // instead of sinking through it. Event shifts
                        // below stay unclamped: scripts move them freely.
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
                        session.set_hero_pixel_pos(px, py);
                        if dx < 0 {
                            session.set_hero_row(1);
                        } else if dx > 0 {
                            session.set_hero_row(2);
                        }
                    }
                }
                CharacterOp::Shift { target, dx, dy } => {
                    match self.event_pixel_base(target) {
                        Some((px, py)) => {
                            self.event_positions.insert(target, (px + dx, py + dy));
                            if dx < 0 {
                                self.event_directions.insert(target, 4);
                            } else if dx > 0 {
                                self.event_directions.insert(target, 6);
                            }
                        }
                        None => self.record_unsupported(
                            host,
                            format!("character shift target {target} not on map"),
                        ),
                    }
                }
                CharacterOp::Opacity { target: -2, value } => {
                    if let Some(session) = self.session.as_mut() {
                        session.set_hero_opacity(value.clamp(0, 255) as u8);
                    }
                }
                CharacterOp::Opacity { target, value } => {
                    if self.event_pixel_base(target).is_some() {
                        self.event_opacities
                            .insert(target, value.clamp(0, 255) as u8);
                    } else {
                        self.record_unsupported(
                            host,
                            format!("character opacity target {target} not on map"),
                        );
                    }
                }
                CharacterOp::Shake { target, duration, dx, dy } => {
                    let frames = if duration > 0 { duration } else { 10 };
                    self.character_shakes.insert(target, (frames, dx, dy));
                }
                CharacterOp::Toggle { target, kind, value } => {
                    self.character_toggles.insert((target, kind), value);
                }
                CharacterOp::Flash { target, duration, .. } => {
                    let frames = if duration > 0 { duration } else { 6 };
                    self.character_flashes.insert(target, frames);
                }
                CharacterOp::Teleport { target: -2, pixel_x, pixel_y } => {
                    if let Some(session) = self.session.as_mut() {
                        session.set_hero_pixel_pos(pixel_x, pixel_y);
                    }
                }
                CharacterOp::Teleport { target, pixel_x, pixel_y } => {
                    if self.event_pixel_base(target).is_some() {
                        self.event_positions.insert(target, (pixel_x, pixel_y));
                    } else {
                        self.record_unsupported(
                            host,
                            format!("event teleport target {target} not on map"),
                        );
                    }
                }
            }
        }
    }

    fn set_party_hero_graphic(
        &mut self,
        host: &mut crate::frame_host::LoopHost,
        graphic: Option<String>,
    ) {
        match graphic.filter(|name| !name.trim().is_empty()) {
            Some(name) => {
                let result = self
                    .session
                    .as_mut()
                    .map(|session| session.set_hero_graphic(&name));
                match result {
                    Some(Ok(())) => {
                        self.hero_graphic_name = Some(name);
                        self.party_hero_visible = true;
                        if let Some(session) = self.session.as_mut() {
                            session.set_hero_visible(true);
                        }
                    }
                    Some(Err(error)) => self.record_unsupported(host, error),
                    None => {}
                }
            }
            None => {
                self.hero_graphic_name = None;
                self.party_hero_visible = false;
                if let Some(session) = self.session.as_mut() {
                    session.set_hero_visible(false);
                }
            }
        }
    }

    /// Applies 270 party commands. The leader (member 1) drives the
    /// hero sheet/visibility; follower graphics have no native sprite
    /// list in this host and are reported instead of dropped silently.
    /// The member index and the graphic may both be variable references:
    /// party-init common events loop over members with the index in a
    /// CSelf slot and the walk graphic in a CSelf string slot.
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
            match operation {
                // Remove member.
                0 if member <= 1 => self.set_party_hero_graphic(host, None),
                // Insert at the front / replace the leader graphic.
                1 | 2 if member <= 1 => self.set_party_hero_graphic(host, graphic),
                // Remove by graphic name.
                3 => {
                    if graphic.is_some() && graphic == self.hero_graphic_name {
                        self.set_party_hero_graphic(host, None);
                    }
                }
                4 => match special {
                    // Push to front, warp to hero, synchro and following
                    // switches need no leader change in this host.
                    0 | 2 | 3 | 4 | 9 | 10 => {}
                    // Erase all members.
                    1 => self.set_party_hero_graphic(host, None),
                    // Transparency on/off.
                    5 => {
                        self.party_hero_visible = false;
                        if let Some(session) = self.session.as_mut() {
                            session.set_hero_visible(false);
                        }
                    }
                    6 => {
                        self.party_hero_visible = true;
                        if let Some(session) = self.session.as_mut() {
                            session.set_hero_visible(true);
                        }
                    }
                    // Save / load members.
                    7 => {
                        self.saved_party_graphic = Some(self.hero_graphic_name.clone());
                        self.saved_party_visible = self.party_hero_visible;
                    }
                    8 => {
                        if let Some(saved) = self.saved_party_graphic.clone() {
                            let visible = self.saved_party_visible;
                            self.set_party_hero_graphic(host, saved);
                            self.party_hero_visible = visible;
                            if let Some(session) = self.session.as_mut() {
                                session.set_hero_visible(visible);
                            }
                        }
                    }
                    _ => self.record_unsupported(
                        host,
                        format!("party special {special} params={:?}", command.params),
                    ),
                },
                _ => self.record_unsupported(
                    host,
                    format!("party follower command params={:?}", command.params),
                ),
            }
        }
    }

    /// Advances 290 picture pattern-switch effects one frame.
    fn tick_pattern_effects(&mut self, host: &mut crate::frame_host::LoopHost) {
        let slots: Vec<i32> = self.picture_pattern_effects.keys().copied().collect();
        for slot in slots {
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
            if effect.current > effect.end {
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
    }

    fn refresh_native_events(&mut self)->Result<(),String> {
        let tile = self.session.as_ref().map(|session| session.tile_size()).unwrap_or(16);
        let mut specs=Vec::new();
        {
            let Some(session)=self.session.as_ref() else {return Err("native events require render session".into());};
            for event in session.map_events() {
                let page=event.active_page(&mut |raw| self.event_variable_value(event.event_id, raw))?;
                if let Some((_,page))=page {
                    if !page.graphic_file.is_empty() {
                        let (mut pixel_x, mut pixel_y) = self.event_positions
                            .get(&event.event_id)
                            .copied()
                            .unwrap_or((event.x * tile, event.y * tile));
                        if let Some((frames, dx, dy)) = self.character_shakes.get(&event.event_id) {
                            let sign = if frames % 2 == 0 { 1 } else { -1 };
                            pixel_x += dx * sign;
                            pixel_y += dy * sign;
                        }
                        let mut opacity = i32::from(self.event_opacities
                            .get(&event.event_id)
                            .copied()
                            .unwrap_or(page.graphic_opacity));
                        // Flicker / auto-flash toggles blink the sprite;
                        // a flash holds it fully opaque.
                        let flickering = [2, 3].iter().any(|kind| {
                            self.character_toggles
                                .get(&(event.event_id, *kind))
                                .is_some_and(|value| *value != 0)
                        });
                        if flickering && self.frames % 2 == 0 {
                            opacity = 0;
                        }
                        if self.character_flashes.contains_key(&event.event_id) {
                            opacity = 255;
                        }
                        specs.push((page.graphic_file.clone(),
                            pixel_x.div_euclid(tile), pixel_y.div_euclid(tile),
                            u32::from(page.graphic_row), u32::from(page.graphic_col),
                            opacity, pixel_x, pixel_y));
                    }
                }
            }
        }
        self.character_shakes.retain(|_, shake| {
            shake.0 -= 1;
            shake.0 > 0
        });
        self.character_flashes.retain(|_, frames| {
            *frames -= 1;
            *frames > 0
        });
        if self.native_event_specs!=specs {
            let Some(session)=self.session.as_mut() else {return Err("native events require render session".into());};
            session.set_events_px(&specs)?;
            self.native_event_specs=specs;
        }
        Ok(())
    }

    /// Live event pixel positions by event id, sorted, for tools.
    pub fn event_pixel_positions(&self) -> Vec<(i32, (i32, i32))> {
        let mut positions: Vec<_> = self
            .event_positions
            .iter()
            .map(|(id, position)| (*id, *position))
            .collect();
        positions.sort_by_key(|(id, _)| *id);
        positions
    }

    pub fn gameplay_diagnostics(&self) -> String {
        format!("frames={} map={:?} pc={} blocked={:?} finished={} pictures={:?}\n{}\n{}\nrecent foreground commands:\n{}",
            self.frames,self.session.as_ref().map(|s|s.map_name()),self.interpreter.current_pc(),
            self.interpreter.blocking(),self.interpreter.is_finished(),self.picture_specs,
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
}
