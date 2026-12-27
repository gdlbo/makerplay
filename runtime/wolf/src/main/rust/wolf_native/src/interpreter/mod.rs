//! WOLF event interpreter.
//!
//! Port of `runtime/wolf/src/main/kotlin/.../WolfInterpreter.kt`. Executes event
//! command lists against a small machine state (numeric and string banks plus
//! presentation hooks). Blocking states — messages, choices, waits — suspend
//! execution until the host resolves them, mirroring the original engine.
//!
//! Opcode semantics come from IDA decompilation of `GamePro.exe`; the mapping of
//! dispatcher targets to opcodes is recorded in `docs/wolf-ida-vm-reference.md`.
//!
//! Unimplemented opcodes are reported through [`Host::on_unhandled`] and skipped,
//! so a real game degrades visibly instead of stalling.

use std::collections::HashMap;

use crate::wolfformat::event_command::EventCommand;

pub mod corpus;
pub mod database;
pub mod refs;
pub mod text;

#[cfg(test)]
mod tests;

use refs::{
    decode_string_ref, decode_variable_ref, is_self_string_key, is_self_var_key, is_variable_ref,
    sys_var_key,
};
use text::{interpolate, Strings, Variables};

/// Ceiling for the foreground event per tick, at the measured WOLF2
/// rate; the wall-clock guard in `run_until_blocked` yields sooner on
/// a slow device so a runaway loop cannot stall the frame.
pub const MAX_COMMANDS_PER_TICK: usize = 500_000;
/// Wall-clock ceiling for one tick's command run.
pub const MAX_TICK_DURATION: std::time::Duration = std::time::Duration::from_millis(12);
/// Parallel pages must not stall the frame; they resume next tick.
pub const MAX_PARALLEL_COMMANDS_PER_TICK: usize = 4_000;
/// Deepest common-event call chain.
const MAX_FRAMES: usize = 64;
pub const DEFAULT_RANDOM_SEED: i32 = 123_456_789;

/// Commands that open a skippable body closed by 499.
const BRANCH_OPENERS: [i32; 8] = [111, 112, 170, 179, 401, 402, 420, 421];
/// Case headers of a condition/choice branch.
const CASE_HEADERS: [i32; 4] = [401, 402, 420, 421];
/// Loop openers.
const LOOP_OPENERS: [i32; 2] = [170, 179];

/// 176 with a condition word opens a loop; bare 176 is the basic
/// system's continue-to-loop-top marker at the end of a branch.
fn is_loop_opener(command: &crate::wolfformat::event_command::EventCommand) -> bool {
    contains(&LOOP_OPENERS, command.command_type)
        || (command.command_type == 176 && command.params.len() >= 3)
}

fn contains(list: &[i32], value: i32) -> bool {
    list.contains(&value)
}

/// String-variable reference. CSelf slots (1.6M) hold numbers and strings
/// in the same range, so they do not decide the 221/222 form.
fn is_string_ref(raw: i32) -> bool {
    (3_000_000..=3_999_999).contains(&raw)
}

/// A blocking state the host must resolve.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Blocking {
    Message(String),
    Choices(Vec<String>),
    /// Remaining frames and an optional wall-clock deadline in milliseconds.
    Wait { remaining_ticks: i32, deadline_ms: u64 },
    KeyWait(EventCommand),
    MoveWait(EventCommand),
    /// 122 name entry waiting for `submit_string_input`.
    StringInput { max_length: i32, current: String, target_key: i32 },
}

/// Presentation and environment hooks. Every method has a default so a test host
/// only implements what it observes.
pub trait Host {
    fn on_message(&mut self, _text: &str) {}
    fn on_choices(&mut self, _options: &[String]) {}
    /// Expand escape tags before presentation.
    fn expand_text(&mut self, text: &str) -> String {
        text.to_string()
    }
    fn on_sound(&mut self, _command: &EventCommand) {}
    fn on_picture(&mut self, _command: &EventCommand) {}
    fn on_screen_effect(&mut self, _command: &EventCommand) {}
    fn on_teleport(&mut self, _map_id: i32, _tile_x: i32, _tile_y: i32) {}
    /// 130 with an event target (-2 calling event, >= 0 event id;
    /// note 130 swaps the hero/calling sentinels versus 124/201/290).
    fn on_event_teleport(&mut self, _target: i32, _map_id: i32, _tile_x: i32, _tile_y: i32) {}
    fn on_save(&mut self, _slot: i32) -> bool {
        true
    }
    fn on_load(&mut self, _slot: i32) -> bool {
        false
    }
    fn on_file_exists(&mut self, _name: &str) -> bool {
        false
    }
    fn on_delete_file(&mut self, _name: &str) -> bool {
        false
    }
    /// 122 directory probe (`<<GET_DIRECTORY_EXIST>>`); game-relative name.
    fn on_directory_exists(&mut self, _name: &str) -> bool {
        false
    }
    /// 122 read-file operation: file text, or `None` when absent. Hosts
    /// keep reads inside the game/save folders.
    fn on_read_text_file(&mut self, _name: &str) -> Option<String> {
        None
    }
    /// 122 write-file operation. Hosts keep writes inside the save
    /// folder and refuse shipped database files.
    fn on_write_text_file(&mut self, _name: &str, _content: &str) -> bool {
        false
    }
    /// 122 list-directory operation: entry names, or `None` when the
    /// directory is absent.
    fn on_list_directory(&mut self, _name: &str) -> Option<Vec<String>> {
        None
    }
    fn on_write_save_number(&mut self, _name: &str, _field: i32, _value: i32) -> bool { false }
    fn on_read_save_number(&mut self, _name: &str, _field: i32) -> i32 { 0 }
    /// Field form with a string-variable destination/value.
    fn on_write_save_string(&mut self, _name: &str, _field: i32, _value: &str) -> bool { false }
    fn on_read_save_string(&mut self, _name: &str, _field: i32) -> String { String::new() }
    fn on_save_file(&mut self, _name: &str) -> bool {
        false
    }
    /// Currently-pressed WOLF key id, 0 = none.
    ///
    /// Key ids: 2 down, 4 left, 6 right, 7 shift, 8 up, 10 confirm,
    /// 11 cancel, 17 menu, 20 pointer.
    fn on_key_poll(&mut self) -> i32 {
        0
    }
    /// Clears a one-shot key latch after a waiting InputKey accepts it.
    fn on_key_consumed(&mut self) {}
    /// 122 user-input form: text for the string variable, at most
    /// `max_length` characters. `None` blocks the event until the host
    /// calls `submit_string_input`. Hosts without a keyboard answer at
    /// once with the current value, or a placeholder name when empty.
    fn on_string_input(&mut self, _max_length: i32, current: &str) -> Option<String> {
        Some(if current.trim().is_empty() {
            "Hero".to_string()
        } else {
            current.to_string()
        })
    }
    fn on_auto_input(&mut self, _command: &EventCommand) {}
    fn on_ban_input(&mut self, _banned: bool) {}
    /// 126 with the full command; default collapses to the legacy flag form.
    fn on_ban_input_command(&mut self, command: &EventCommand) {
        self.on_ban_input(command.params.first().copied().unwrap_or(0) != 0);
    }
    /// 105 force-closed the message window.
    fn on_message_closed(&mut self) {}
    /// 105 from a parallel runner: close the main event's window.
    fn on_force_close_message(&mut self) {
        self.on_message_closed();
    }
    fn on_move(&mut self, _command: &EventCommand) {}
    fn on_move_finished(&mut self) -> bool {
        true
    }
    /// 177/178: freeze or resume every layer except pictures numbered >= 0.
    fn on_stop_non_picture(&mut self, _stopped: bool) {}
    /// 230/231: allow or forbid autonomous map-event movement while an
    /// event is being processed.
    fn on_move_during_event(&mut self, _enabled: bool) {}
    /// A map event selected through the variable form of 210/211. The host
    /// owns current-map pages, so it decides whether the target can run.
    fn on_call_map_event(&mut self, _event_id: i32, _reserve: bool) -> bool {
        false
    }
    fn on_database(&mut self, _command: &EventCommand) {}
    fn on_party(&mut self, _command: &EventCommand) {}
    fn on_map_effect(&mut self, _command: &EventCommand) {}
    fn on_scroll(&mut self, _command: &EventCommand) {}
    fn on_effect(&mut self, _command: &EventCommand) {}
    fn on_chip_change(&mut self, _command: &EventCommand) {}
    /// 1000 ProFeature; params[0] selects the function: 0/4 screenshot
    /// JPG/PNG (strings[0] save path), 1 create folder (strings[0]),
    /// 2 copy file (strings[0] -> strings[1]), 3 delete file
    /// (strings[0], outside `Data/`), 6 restart (strings[0] launch
    /// arguments), 9 gamepad vibration (params[1] power 0-1000,
    /// params[2] time ms). String fields arrive expanded and the
    /// numeric fields resolved. Subcommands 5 (full-stop wait), 7/8
    /// (set/reset `.wolfx` keys) are applied by the interpreter itself
    /// and also reported here.
    fn on_pro_feature(&mut self, _command: &EventCommand) {}
    fn on_return_to_title(&mut self) {}
    fn on_end_game(&mut self) {}
    /// Cursor position in virtual pixel space, or `None` when no pointer exists.
    fn on_pointer_position(&mut self) -> Option<(i32, i32)> {
        None
    }
    /// Index (relative to `first_slot`) of the picture under the cursor, or -1.
    fn on_picture_at(&mut self, _x: i32, _y: i32, _first_slot: i32, _count: i32) -> i32 {
        -1
    }
    /// 124 character query: `target` is -2 hero, -1 the calling event,
    /// -3..-7 party members, >= 0 a map event id. `None` answers 0.
    fn on_character_query(&mut self, _target: i32, _field: i32) -> Option<i32> {
        None
    }
    /// 124 position query at tile (`x`, `y`); `field` selects the tile
    /// attribute (tag, chip, passability, event id). `None` answers 0.
    fn on_position_query(&mut self, _field: i32, _x: i32, _y: i32) -> Option<i32> {
        None
    }
    /// 124 picture query for one slot/field. `None` answers 0.
    fn on_picture_query(&mut self, _slot: i32, _field: i32) -> Option<i32> {
        None
    }
    /// 124 "other" query (map id/size, mouse, caller id). `None` answers 0.
    fn on_other_query(&mut self, _field: i32) -> Option<i32> {
        None
    }
    /// Keyboard-form 123 poll. Codes are 100 + DirectInput scancode
    /// (Z = 144, Enter = 128). With `specific`, returns that code while
    /// the key is down and 0 otherwise; without, the code of any held
    /// keyboard key, or 0.
    fn on_keyboard_poll(&mut self, _specific: Option<i32>) -> i32 {
        0
    }
    /// Called for opcodes this interpreter does not implement yet.
    fn on_unhandled(&mut self, _command: &EventCommand) {}
    /// A known opcode in a sub-form this interpreter does not implement
    /// (an operator nibble, a query field). Reported once per sub-form;
    /// execution continues with the documented fallback, so hosts log
    /// it instead of failing the frame.
    fn on_unsupported_subform(&mut self, _what: &str) {}
}

/// One command list being executed.
#[derive(Debug, Clone)]
struct Frame {
    commands: Vec<EventCommand>,
    pc: usize,
    /// Map-event pages and extracted case bodies: BreakEvent ends the whole run.
    /// Called common events break back to their caller instead.
    root: bool,
    common_event_id: Option<i32>,
    saved_self: Option<HashMap<i32, i32>>,
    saved_self_strings: Option<HashMap<i32, String>>,
    return_destination: Option<i32>,
    return_self_index: i32,
}

impl Frame {
    fn new(commands: Vec<EventCommand>, root: bool, common_event_id: Option<i32>) -> Self {
        Self {
            commands,
            pc: 0,
            root,
            common_event_id,
            saved_self: None,
            saved_self_strings: None,
            return_destination: None,
            return_self_index: -1,
        }
    }
}

/// A 211 reservation waiting for the foreground event slot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReservedCommonEvent {
    pub id: i32,
    pub self_variables: HashMap<i32, i32>,
    pub self_strings: HashMap<i32, String>,
    pub return_destination: Option<i32>,
    pub return_self_index: i32,
}

/// Active loop: where to jump back to and how many iterations remain.
#[derive(Debug, Clone)]
struct LoopMarker {
    /// Index into `frames` rather than a pointer, so frames stay comparable.
    frame_index: usize,
    start_pc: usize,
    /// `None` means unbounded (170) or condition-driven (176).
    remaining: Option<i32>,
    /// Loop2 condition params, re-evaluated at the 498 marker.
    condition_params: Option<Vec<i32>>,
}

enum CommonEventTarget {
    Common(i32),
    MapEvent(i32),
}

enum ReturnValue {
    Number(i32, i32),
    String(i32, String),
}

struct CommonEventCall {
    numeric_args: Vec<i32>,
    string_args: Vec<String>,
    return_destination: Option<i32>,
    return_self_index: i32,
}

/// The event interpreter.
pub struct Interpreter {
    pub variables: Variables,
    pub strings: Strings,
    /// Live census of executed opcodes: opcode -> count.
    recent_commands: std::collections::VecDeque<String>,
    pub opcode_census: HashMap<i32, i32>,
    common_event_definitions: Vec<crate::wolfformat::common_event::CommonEvent>,
    common_events: HashMap<i32, Vec<EventCommand>>,
    common_events_by_name: HashMap<String, Vec<EventCommand>>,
    frames: Vec<Frame>,
    loops: Vec<LoopMarker>,
    blocking: Option<Blocking>,
    finished: bool,
    fps: i32,
    command_budget: usize,
    /// Result of the most recent 102 choice, for inline 401/402/420/421 cases.
    last_choice_index: i32,
    last_choice_cancel: bool,
    last_branch_was_choice: bool,
    last_condition_satisfied: bool,
    /// Transfer requested by the running event, applied by the engine later.
    pending_teleport: Option<(i32, i32, i32)>,
    /// Deterministic RNG for the random calculation and 8_000_000+X refs;
    /// same LCG as the Kotlin interpreter so the corpus stays in lockstep.
    pub random_state: i32,
    pending_choice_positions: Vec<i32>,
    /// Message shown together with the open choice window: a 102
    /// directly after a 101 displays both at once instead of waiting
    /// for the message to be dismissed first.
    choice_message: Option<String>,
    /// A message/choice just closed: hold the next window one frame, so
    /// parallel events see Sys12=0 for a frame before the next window
    /// opens. The basic system's window common event toggles its frame
    /// on speaker changes and only resets on that closed frame;
    /// without the gap alternate dialogs lost their window entirely.
    window_close_gap: bool,
    pending_choice_cancel_mode: i32,
    pending_choice_cancel_choice: i32,
    pending_choice_extra: i32,
    /// Database banks and XY arrays. Absent until the engine loads them, in
    /// which case database commands are reported to the host instead.
    database: Option<database::Database>,
    /// `.wolfx` decryption keys set by ProFeature subcommand 7.
    pub wolfx_keys: crate::wolfformat::wolfx::WolfxKeys,
    reserved_common_events: std::collections::VecDeque<ReservedCommonEvent>,
    parallel_context: bool,
    /// Main interpreter has a common event in its stack; published into a
    /// parallel runner before it ticks so opcode 1002 knows whether there
    /// is a call to interrupt.
    main_in_common: bool,
    /// Opcode 1002 in a parallel runner asked to interrupt the main event.
    abort_main_requested: bool,
    /// Persistent common-event self variables by common-event id, as
    /// (numbers, strings) in decoded keys. A call loads its event's
    /// slots and writes them back.
    pub common_self_store: HashMap<i32, (HashMap<i32, i32>, HashMap<i32, String>)>,
    /// WOLF3 data (phase = frames) against WOLF2 (phase = frames + 1)
    /// for transition timing; set from the deployment when loaded.
    pub wolf3: bool,
    /// Last 160 transition selection, for the 162 event lock. Type -2
    /// does not overwrite it.
    transition_config: Option<crate::screen_effect::TransitionConfig>,
    /// Sub-forms already reported through `on_unsupported_subform`, so a
    /// per-frame query logs once instead of flooding the log.
    reported_subforms: std::collections::HashSet<String>,
}

impl Interpreter {
    pub fn new(fps: i32) -> Self {
        Self {
            variables: HashMap::new(),
            strings: HashMap::new(),
            recent_commands: std::collections::VecDeque::new(),
            opcode_census: HashMap::new(),
            common_event_definitions: Vec::new(),
            common_events: HashMap::new(),
            common_events_by_name: HashMap::new(),
            frames: Vec::new(),
            loops: Vec::new(),
            blocking: None,
            finished: true,
            fps: fps.max(1),
            command_budget: MAX_COMMANDS_PER_TICK,
            last_choice_index: -1,
            last_choice_cancel: false,
            last_branch_was_choice: false,
            last_condition_satisfied: false,
            pending_teleport: None,
            random_state: DEFAULT_RANDOM_SEED,
            pending_choice_positions: Vec::new(),
            choice_message: None,
            window_close_gap: false,
            pending_choice_cancel_mode: 0,
            pending_choice_cancel_choice: -1,
            pending_choice_extra: 0,
            database: None,
            wolfx_keys: Default::default(),
            reserved_common_events: std::collections::VecDeque::new(),
            parallel_context: false,
            main_in_common: false,
            abort_main_requested: false,
            common_self_store: HashMap::new(),
            wolf3: true,
            transition_config: None,
            reported_subforms: std::collections::HashSet::new(),
        }
    }

    /// Installs the database model so `250/251/252/255/256/257` execute here
    /// rather than being handed to the host.
    /// Loads command dependencies without starting an event. Callers choose the
    /// initial map event only after all deployment data has parsed successfully.
    pub fn load_deployment(&mut self, data_dir: &std::path::Path) -> Result<(), String> {
        self.load_deployment_with_basic(data_dir, None)
    }

    /// [`Interpreter::load_deployment`] reading databases and common
    /// events from a `-basic` folder instead of `BasicData`.
    pub fn load_deployment_with_basic(
        &mut self,
        data_dir: &std::path::Path,
        folder: Option<&str>,
    ) -> Result<(), String> {
        let database = database::Database::load_checked_with_basic(data_dir, folder)?;
        let rel = crate::deployment_files::remap_basic_path("BasicData/CommonEvent.dat", folder);
        let path = crate::deployment_files::resolve_path(data_dir, &rel)
            .unwrap_or_else(|| data_dir.join(&rel));
        let bytes = std::fs::read(&path).map_err(|e| format!("{}: {e}", path.display()))?;
        let common = crate::wolfformat::common_event::CommonEventDat::parse(&bytes)
            .map_err(|e| format!("{}: {e}", path.display()))?;
        self.wolf3 = common.v3;
        self.set_database(database);
        self.set_common_event_definitions(common.events);
        Ok(())
    }

    pub fn common_event_definitions(&self) -> &[crate::wolfformat::common_event::CommonEvent] {
        &self.common_event_definitions
    }

    pub fn set_database(&mut self, database: database::Database) {
        self.database = Some(database);
    }

    pub fn database(&self) -> Option<&database::Database> {
        self.database.as_ref()
    }

    pub fn database_mut(&mut self) -> Option<&mut database::Database> {
        self.database.as_mut()
    }

    pub fn set_common_events(&mut self, by_id: HashMap<i32, Vec<EventCommand>>) {
        self.common_events = by_id;
    }

    pub fn set_common_events_by_name(&mut self, by_name: HashMap<String, Vec<EventCommand>>) {
        self.common_events_by_name = by_name;
    }

    pub fn set_common_event_definitions(
        &mut self,
        definitions: Vec<crate::wolfformat::common_event::CommonEvent>,
    ) {
        self.common_events.clear();
        self.common_events_by_name.clear();
        for event in &definitions {
            self.common_events.insert(event.id, event.commands.clone());
            if !event.title.is_empty() {
                // Duplicate names resolve to the later definition.
                self.common_events_by_name
                    .insert(event.title.clone(), event.commands.clone());
            }
        }
        self.common_event_definitions = definitions;
    }

    pub fn set_parallel_context(&mut self, parallel: bool) {
        self.parallel_context = parallel;
    }

    pub fn is_parallel_context(&self) -> bool {
        self.parallel_context
    }

    pub fn take_reserved_common_events(&mut self) -> Vec<ReservedCommonEvent> {
        self.reserved_common_events.drain(..).collect()
    }

    pub fn has_reserved_common_events(&self) -> bool {
        !self.reserved_common_events.is_empty()
    }

    pub fn current_common_event_id(&self) -> Option<i32> {
        self.frames.iter().rev().find_map(|frame| frame.common_event_id)
    }

    /// Creates an independent common-event stack with the same callable events.
    /// Global state is lent at tick time; copying databases here would fork it.
    pub fn common_runner(&self) -> Self {
        let mut runner = Self::new(self.fps);
        runner.random_state = self.random_state;
        runner.common_events = self.common_events.clone();
        runner.common_events_by_name = self.common_events_by_name.clone();
        runner.common_event_definitions = self.common_event_definitions.clone();
        runner.parallel_context = true;
        runner
    }

    /// Runs a child stack against the live global banks, retaining each stack's
    /// own CSelf state. The database is moved into the runner, never cloned.
    pub fn tick_common_runner(&mut self, runner: &mut Self, host: &mut dyn Host, budget: usize) {
        runner.main_in_common = self.in_common_event();
        runner.abort_main_requested = false;
        let main_self = self.snapshot_self_vars();
        let main_strings = self.snapshot_self_strings();
        self.clear_self_vars();
        self.clear_self_strings();
        runner.variables.extend(std::mem::take(&mut self.variables));
        runner.strings.extend(std::mem::take(&mut self.strings));
        std::mem::swap(&mut self.database, &mut runner.database);
        std::mem::swap(&mut self.wolfx_keys, &mut runner.wolfx_keys);
        std::mem::swap(&mut self.common_self_store, &mut runner.common_self_store);
        runner.tick(host, budget);
        std::mem::swap(&mut self.database, &mut runner.database);
        std::mem::swap(&mut self.wolfx_keys, &mut runner.wolfx_keys);
        std::mem::swap(&mut self.common_self_store, &mut runner.common_self_store);
        let child_self = runner.snapshot_self_vars();
        let child_strings = runner.snapshot_self_strings();
        runner.clear_self_vars();
        runner.clear_self_strings();
        self.variables = std::mem::take(&mut runner.variables);
        self.strings = std::mem::take(&mut runner.strings);
        self.variables.extend(main_self);
        self.strings.extend(main_strings);
        runner.variables = child_self;
        runner.strings = child_strings;
        if runner.abort_main_requested {
            runner.abort_main_requested = false;
            self.abort_main_event();
        }
    }

    /// True while a common event is anywhere in this runner's call stack.
    pub fn in_common_event(&self) -> bool {
        self.frames.iter().any(|frame| frame.common_event_id.is_some())
    }

    /// Opcode 1002 from a parallel runner: unwind the main event's whole
    /// stack, but only when it is inside a common event. A blocked
    /// message/choice window goes with it, so a skip-recovery autorun
    /// can start on the next tick instead of waiting for input.
    pub fn abort_main_event(&mut self) {
        if self.in_common_event() {
            self.set_message_window(None);
            self.choice_message = None;
            self.finish_current_run();
        }
    }

    /// Starts executing an event's command list, resetting any prior run.
    pub fn start(&mut self, commands: Vec<EventCommand>) {
        self.frames.clear();
        self.loops.clear();
        self.blocking = None;
        self.finished = commands.is_empty();
        if !commands.is_empty() {
            self.frames.push(Frame::new(commands, true, None));
        }
    }

    pub fn start_common_event(&mut self, id: i32) -> bool {
        let Some(body) = self.common_events.get(&id).cloned() else {
            return false;
        };
        self.start_common_event_commands(id, body);
        true
    }

    pub fn start_common_event_commands(&mut self, id: i32, body: Vec<EventCommand>) {
        self.load_common_selves(id);
        self.frames.clear();
        self.loops.clear();
        self.blocking = None;
        self.finished = body.is_empty() && self.reserved_common_events.is_empty();
        if !body.is_empty() {
            self.frames.push(Frame::new(body, true, Some(id)));
        }
    }

    pub fn start_reserved_common_event(&mut self, reserved: ReservedCommonEvent) -> bool {
        let Some(body) = self.common_events.get(&reserved.id).cloned() else {
            return false;
        };
        self.clear_self_vars();
        self.clear_self_strings();
        self.variables.extend(reserved.self_variables);
        self.strings.extend(reserved.self_strings);
        self.frames.clear();
        self.loops.clear();
        self.blocking = None;
        self.finished = body.is_empty() && self.reserved_common_events.is_empty();
        if !body.is_empty() {
            let mut frame = Frame::new(body, true, Some(reserved.id));
            frame.return_destination = reserved.return_destination;
            frame.return_self_index = reserved.return_self_index;
            self.frames.push(frame);
        }
        true
    }

    /// Advances one logical frame: runs commands until a blocking state is
    /// reached, decrements active waits, and finishes when all frames complete.
    pub fn tick(&mut self, host: &mut dyn Host, max_commands: usize) {
        self.command_budget = max_commands.max(1);
        if self.finished {
            if self.parallel_context || !self.start_next_reserved_common_event() {
                return;
            }
        }
        if let Some(current) = self.blocking.clone() {
            match current {
                Blocking::Wait {
                    remaining_ticks,
                    deadline_ms,
                } => {
                    // Waits count presented frames like picture tweens do;
                    // expiring by wall clock would let a slow frame skip
                    // the animation the wait is pacing.
                    let _ = deadline_ms;
                    let remaining = remaining_ticks - 1;
                    if remaining <= 0 {
                        self.blocking = None;
                    } else {
                        self.blocking = Some(Blocking::Wait {
                            remaining_ticks: remaining,
                            deadline_ms,
                        });
                        return;
                    }
                }
                Blocking::KeyWait(command) => {
                    let key = poll_input_key(host, &command);
                    if key != 0 {
                        if let Some(target) = command.params.first() {
                            let decoded = decode_variable_ref(*target);
                            self.variables.insert(decoded, key);
                        }
                        host.on_key_consumed();
                        self.blocking = None;
                    } else {
                        return;
                    }
                }
                Blocking::MoveWait(_) => {
                    if host.on_move_finished() {
                        self.blocking = None;
                    } else {
                        return;
                    }
                }
                Blocking::Message(_)
                | Blocking::Choices(_)
                | Blocking::StringInput { .. } => return,
            }
        }
        if self.blocking.is_some() {
            return;
        }
        self.run_until_blocked(host);
    }

    /// Convenience wrapper using the default per-tick budget.
    pub fn tick_default(&mut self, host: &mut dyn Host) {
        self.tick(host, MAX_COMMANDS_PER_TICK);
    }

    /// Answers a blocked 122 name-entry form and resumes the event.
    pub fn submit_string_input(&mut self, value: &str) {
        let Some(Blocking::StringInput {
            max_length,
            target_key,
            ..
        }) = self.blocking.take()
        else {
            return;
        };
        let value = if max_length > 0 {
            value.chars().take(max_length as usize).collect()
        } else {
            value.to_string()
        };
        self.strings.insert(target_key, value);
    }

    /// Message displayed alongside the open choice window, if any.
    pub fn choice_message(&self) -> Option<&str> {
        self.choice_message.as_deref()
    }

    /// Dismisses the current message window.
    pub fn advance(&mut self) {
        if matches!(self.blocking, Some(Blocking::Message(_))) {
            self.blocking = None;
            self.set_message_window(None);
            self.window_close_gap = true;
        }
    }

    /// Force-closes this runner's message/choice window (105 from parallel).
    pub fn force_close_window(&mut self) -> bool {
        match self.blocking {
            Some(Blocking::Message(_)) => {
                self.blocking = None;
                self.set_message_window(None);
                self.window_close_gap = true;
                true
            }
            Some(Blocking::Choices(_)) => self.force_exit_choice(),
            _ => false,
        }
    }

    /// Stops the whole run: Return to Title / Game End / load replaced it.
    pub fn stop_run(&mut self) {
        self.frames.clear();
        self.loops.clear();
        self.blocking = None;
        self.reserved_common_events.clear();
        self.finished = true;
    }

    fn start_next_reserved_common_event(&mut self) -> bool {
        let Some(reserved) = self.reserved_common_events.pop_front() else {
            return false;
        };
        let Some(body) = self.common_events.get(&reserved.id).cloned() else {
            return self.start_next_reserved_common_event();
        };
        self.clear_self_vars();
        self.clear_self_strings();
        self.variables.extend(reserved.self_variables);
        self.strings.extend(reserved.self_strings);
        self.frames.clear();
        self.loops.clear();
        self.blocking = None;
        self.finished = body.is_empty();
        if !body.is_empty() {
            let mut frame = Frame::new(body, true, Some(reserved.id));
            frame.return_destination = reserved.return_destination;
            frame.return_self_index = reserved.return_self_index;
            self.frames.push(frame);
        }
        true
    }

    fn finish_current_run(&mut self) {
        self.frames.clear();
        self.loops.clear();
        self.blocking = None;
        if self.parallel_context || !self.start_next_reserved_common_event() {
            self.finished = true;
        }
    }

    /// Inclusive random in either order; identical LCG to Kotlin.
    pub fn random_in_range(&mut self, low: i32, high: i32) -> i32 {
        if self.random_state == 0 {
            self.random_state = DEFAULT_RANDOM_SEED;
        }
        self.random_state = self
            .random_state
            .wrapping_mul(1_103_515_245)
            .wrapping_add(12_345);
        let roll = ((self.random_state as u32 >> 1) & 0x7FFF_FFFF) as i64;
        let (lo, hi) = if low <= high { (low, high) } else { (high, low) };
        let span = hi as i64 - lo as i64 + 1;
        (lo as i64 + roll % span) as i32
    }

    /// Selects a visible choice option (0-based); out-of-range cancels.
    pub fn choose(&mut self, index: i32) {
        let count = match &self.blocking {
            Some(Blocking::Choices(options)) => options.len(),
            _ => return,
        };
        if index < 0 || index as usize >= count {
            self.cancel_choice();
            return;
        }
        let position = self
            .pending_choice_positions
            .get(index as usize)
            .copied()
            .unwrap_or(index);
        self.finish_choice(position, false);
    }

    /// Cancel key on a choice window. False when the window forbids cancel.
    pub fn cancel_choice(&mut self) -> bool {
        if !matches!(self.blocking, Some(Blocking::Choices(_))) {
            return false;
        }
        match self.pending_choice_cancel_mode {
            1 => false, // no cancel case
            2 => {
                let position = self.pending_choice_cancel_choice;
                self.finish_choice(position, false);
                true
            }
            _ => {
                self.finish_choice(-1, true);
                true
            }
        }
    }

    /// Left/right key case of a choice window, when one is declared.
    pub fn choose_extra_case(&mut self, left: bool) -> bool {
        if !matches!(self.blocking, Some(Blocking::Choices(_))) {
            return false;
        }
        if self.pending_choice_extra & if left { 0x01 } else { 0x02 } == 0 {
            return false;
        }
        self.choice_message = None;
        self.blocking = None;
        self.set_message_window(None);
        self.window_close_gap = true;
        self.last_choice_cancel = false;
        self.last_branch_was_choice = true;
        let bodies = self.extract_choice_bodies();
        let body = if left { bodies.left } else { bodies.right }.unwrap_or_default();
        self.push_choice_body(body, bodies.resumed_from_pc);
        true
    }

    /// Force-exit case of a choice window, when one is declared.
    pub fn force_exit_choice(&mut self) -> bool {
        if !matches!(self.blocking, Some(Blocking::Choices(_))) {
            return false;
        }
        if self.pending_choice_extra & 0x04 == 0 {
            return false;
        }
        self.choice_message = None;
        self.blocking = None;
        self.set_message_window(None);
        self.window_close_gap = true;
        self.last_choice_cancel = false;
        self.last_branch_was_choice = true;
        let bodies = self.extract_choice_bodies();
        self.push_choice_body(bodies.force_exit.unwrap_or_default(), bodies.resumed_from_pc);
        true
    }

    fn finish_choice(&mut self, position: i32, cancel: bool) {
        self.choice_message = None;
        self.blocking = None;
        self.set_message_window(None);
        self.window_close_gap = true;
        self.last_choice_cancel = cancel;
        self.last_branch_was_choice = true;
        let bodies = self.extract_choice_bodies();
        // Case headers are not always 1..N (title menus use 2/3/4), so map
        // the original option position onto the sorted case ids present.
        let mut ordered_ids: Vec<i32> = bodies.cases.keys().copied().collect();
        ordered_ids.sort_unstable();
        let wolf_index = if cancel {
            -1
        } else {
            ordered_ids
                .get(position.max(0) as usize)
                .copied()
                .unwrap_or(position + 1)
        };
        self.last_choice_index = wolf_index;
        let body = if cancel {
            bodies.cancel.clone()
        } else {
            bodies.cases.get(&wolf_index).cloned()
        }
        .unwrap_or_default();
        self.push_choice_body(body, bodies.resumed_from_pc);
    }

    fn push_choice_body(&mut self, body: Vec<EventCommand>, resumed_from_pc: i32) {
        if !body.is_empty() {
            let common_event_id = self.current_common_event_id();
            self.frames.push(Frame::new(body, false, common_event_id));
        } else if resumed_from_pc >= 0 {
            if let Some(frame) = self.frames.last_mut() {
                frame.pc = resumed_from_pc as usize;
            }
        }
    }

    /// True while a message/choice/wait is unresolved.
    pub fn is_blocked(&self) -> bool {
        self.blocking.is_some() || (!self.finished && self.frames.is_empty())
    }

    pub fn current_pc(&self) -> i32 {
        self.frames.last().map(|f| f.pc as i32).unwrap_or(-1)
    }

    pub fn blocking(&self) -> Option<&Blocking> {
        self.blocking.as_ref()
    }

    pub fn is_finished(&self) -> bool {
        self.finished
    }

    fn run_until_blocked(&mut self, host: &mut dyn Host) {
        // Safety valve: a malformed event whose loop never blocks would hang the
        // render loop; cap work per tick and yield to the next tick instead of
        // aborting the event.
        let mut executed = 0usize;
        let deadline = std::time::Instant::now() + MAX_TICK_DURATION;
        while !self.finished && self.blocking.is_none() {
            if self.frames.is_empty() {
                if self.parallel_context || !self.start_next_reserved_common_event() {
                    self.finished = true;
                    return;
                }
                continue;
            }
            let frame_index = self.frames.len() - 1;
            let next = {
                let frame = &self.frames[frame_index];
                if frame.pc >= frame.commands.len() {
                    None
                } else {
                    Some(frame.commands[frame.pc].clone())
                }
            };
            let Some(command) = next else {
                self.pop_frame();
                continue;
            };
            // Hold the next window for one frame after a close so
            // parallel events observe Sys12=0 (see window_close_gap);
            // other commands after the close run immediately.
            if self.window_close_gap && matches!(command.command_type, 101 | 102) {
                self.window_close_gap = false;
                return;
            }
            self.frames[frame_index].pc += 1;
            self.execute(host, &command);
            executed += 1;
            if executed > self.command_budget
                || (executed & 0xFFF == 0 && std::time::Instant::now() >= deadline)
            {
                return;
            }
        }
    }

    pub fn recent_commands(&self)->String {self.recent_commands.iter().cloned().collect::<Vec<_>>().join("\n")}

    fn execute(&mut self, host: &mut dyn Host, command: &EventCommand) {
        if self.recent_commands.len()>=32 {self.recent_commands.pop_front();}
        self.recent_commands.push_back(format!("opcode={} params={:?} strings={:?}",command.command_type,
            command.params.iter().take(16).collect::<Vec<_>>(),
            command.strings.iter().take(2).map(|s|s.chars().take(128).collect::<String>()).collect::<Vec<_>>()));
        *self.opcode_census.entry(command.command_type).or_insert(0) += 1;
        match command.command_type {
            0 | 99 | 103 | 104 => {} // blank line, checkpoint, comment
            105 => {
                // Force Close Message: a parallel event dismisses the window
                // the main event is blocked on, so route through the host
                // when this runner is not the one showing it.
                if matches!(self.blocking, Some(Blocking::Message(_))) {
                    self.blocking = None;
                    self.set_message_window(None);
                    host.on_message_closed();
                } else if matches!(self.blocking, Some(Blocking::Choices(_))) {
                    if !self.force_exit_choice() {
                        host.on_force_close_message();
                    }
                } else {
                    host.on_force_close_message();
                }
            }
            106 | 107 => {} // debug message, clear debug text
            101 => self.show_message(host, command),
            102 => self.show_choices(host, command),
            111 => self.evaluate_number_condition(command),
            112 => self.evaluate_string_condition(command),
            121 => self.set_variable(host, command),
            122 => self.set_string(host, command),
            123 => self.input_key(host, command),
            124 => self.set_variable_ex(host, command),
            125 => {
                let resolved=self.resolve_command_refs(command);
                host.on_auto_input(&resolved);
            }
            126 => host.on_ban_input_command(command),
            130 => self.teleport(host, command),
            140 => host.on_sound(command),
            150 | 152 => self.emit_picture(host, command),
            // Tone/transition parameters may be variable references in any
            // position (fade common events pass the duration that way).
            151 | 160 => {
                let mut resolved = command.clone();
                for param in &mut resolved.params {
                    if is_variable_ref(*param) { *param = self.var_value(*param); }
                }
                if command.command_type == 160 {
                    if let Ok(config) =
                        crate::screen_effect::TransitionConfig::decode(&resolved.params)
                    {
                        if config.mask_id != crate::screen_effect::MASK_REUSE {
                            self.transition_config = Some(config);
                        }
                    }
                }
                host.on_screen_effect(&resolved);
            }
            161 => host.on_screen_effect(command),
            162 => {
                host.on_screen_effect(command);
                // Event lock: whole transition with the wait flag,
                // the to-black phase without it via black, else none.
                let lock = self
                    .transition_config
                    .map_or(0, |config| config.event_lock_ticks(self.wolf3));
                if lock > 0 {
                    self.begin_wait_ticks(lock);
                }
            }
            170 => self.begin_loop(command, None),
            171 => self.break_loop(),
            172 | 173 => self.break_event(command.command_type),
            174 => {
                host.on_return_to_title();
                self.stop_run();
            }
            175 => {
                host.on_end_game();
                self.stop_run();
            }
            176 if command.params.len() >= 3 => self.begin_loop2(command),
            176 => self.continue_loop(),
            177 => host.on_stop_non_picture(true),
            178 => host.on_stop_non_picture(false),
            179 => {
                let count = self.loop_count(command);
                self.begin_loop(command, Some(count))
            }
            180 => self.begin_wait(command),
            201 => {
                let mut resolved = command.clone();
                if let Some(target) = resolved.params.first_mut() {
                    if is_variable_ref(*target) { *target = self.var_value(*target); }
                }
                host.on_move(&resolved);
            }
            202 => self.blocking = Some(Blocking::MoveWait(command.clone())),
            212 => {} // label marker, resolved by 213 scans
            213 => self.jump_to_label(host, command),
            210 => self.call_common_event_by_id(host, command, false),
            211 => self.call_common_event_by_id(host, command, true),
            220 => {
                // Save/load a slot directly: params[0] is 0 save /
                // 1 load, params[1] the slot (literal or variable).
                // The basic system draws its own save screen around
                // this; opening a host selection here overlapped the
                // scripted window (Alegria's gallery init saves slot
                // 45 right before the difficulty choice).
                let mode = command.params.first().copied().unwrap_or(0);
                let raw_slot = command.params.get(1).copied().unwrap_or(0);
                let slot = if is_variable_ref(raw_slot) {
                    self.var_value(raw_slot)
                } else {
                    raw_slot
                };
                if mode == 1 {
                    if host.on_load(slot) {
                        self.stop_run();
                    }
                } else {
                    host.on_save(slot);
                }
            }
            221 => self.load_or_probe(host, command),
            222 => self.save_or_marker(host, command),
            230 => host.on_move_during_event(true),
            231 => host.on_move_during_event(false),
            240 | 241 | 242 => host.on_chip_change(command),
            250 | 251 | 252 | 255 | 256 | 257 => {
                // With a database loaded these execute here; without one they go
                // to the host, which is how the Kotlin engine routes them.
                if let Some(db) = self.database.as_mut() {
                    let mut access = InterpreterVars {
                        variables: &mut self.variables,
                        strings: &mut self.strings,
                    };
                    db.execute(command, &mut access);
                } else {
                    host.on_database(command);
                }
            }
            270 => {
                // Resolve member/graphic references now, while the calling
                // common event's CSelf slots are live: the host applies
                // party commands after the event returns and its CSelf
                // bank has been restored to the caller's.
                let resolved = self.resolve_party_command(command);
                host.on_party(&resolved);
            }
            280 => {
                let resolved = self.resolve_command_refs(command);
                host.on_map_effect(&resolved)
            }
            281 => {
                let resolved = self.resolve_command_refs(command);
                host.on_scroll(&resolved)
            }
            290 => {
                let resolved = self.resolve_command_refs(command);
                host.on_effect(&resolved)
            }
            300 => self.call_common_event_by_name(host, command),
            401 | 402 => {
                let enter = if self.last_branch_was_choice {
                    command.params.first().copied().unwrap_or(-1) == self.last_choice_index
                        && !self.last_choice_cancel
                } else {
                    self.last_condition_satisfied
                };
                if !enter {
                    self.skip_case_body(command.branch_depth);
                }
            }
            420 | 421 => {
                let enter = if self.last_branch_was_choice {
                    self.last_choice_cancel
                } else {
                    !self.last_condition_satisfied
                };
                if !enter {
                    self.skip_case_body(command.branch_depth);
                }
            }
            498 => self.loop_end(),
            499 => {}   // branch end: natural flow
            1000 => self.pro_feature(host, command),
            // Pro runtime initialisation marker: no runtime effect.
            1001 => {}
            1002 => self.pro_skip_marker(),
            _ => host.on_unhandled(command),
        }
    }

    // --- messages, choices, input -------------------------------------------

    /// `\c[n]` colours from System DB type 12 (text colours).
    pub fn text_palette(&self) -> Vec<[u8; 3]> {
        let Some(database) = self.database.as_ref() else {
            return Vec::new();
        };
        let Some(bank) = database.bank(database::Kind::System) else {
            return Vec::new();
        };
        let Some(colours) = bank.type_at(12) else {
            return Vec::new();
        };
        (0..colours.entries.len())
            .map(|entry| {
                [
                    colours.read_number(entry, 0).clamp(0, 255) as u8,
                    colours.read_number(entry, 1).clamp(0, 255) as u8,
                    colours.read_number(entry, 2).clamp(0, 255) as u8,
                ]
            })
            .collect()
    }

    fn expand_text(&mut self, host: &mut dyn Host, text: &str) -> String {
        let mut local = interpolate(text, &self.variables, &self.strings);
        // Database tags (\sdb[t:e:f] etc.) resolve against the live
        // database; face scripts build picture paths from them.
        for _ in 0..16 {
            let next = self.expand_db_refs(&local);
            let next = interpolate(&next, &self.variables, &self.strings);
            if next == local {
                break;
            }
            local = next;
        }
        host.expand_text(&local)
    }

    fn expand_db_refs(&self, raw: &str) -> String {
        let Some(database) = self.database.as_ref() else {
            return raw.to_string();
        };
        let chars: Vec<char> = raw.chars().collect();
        let mut out = String::with_capacity(raw.len());
        let mut i = 0usize;
        while i < chars.len() {
            if chars[i] == '\\' {
                if let Some((text, next)) = try_expand_db_ref(&chars, i, database) {
                    out.push_str(&text);
                    i = next;
                    continue;
                }
            }
            out.push(chars[i]);
            i += 1;
        }
        out
    }

    /// Engine-maintained message system variables: Sys0 carries the
    /// `@NN` prefix of the current message (face/window scripts key off
    /// it) and Sys12 is 1 while a message window is up, which is what
    /// the basic system's window common event waits on. A choice alone
    /// does not raise it, or the title menu summons an empty frame.
    fn set_message_window(&mut self, text: Option<&str>) {
        if let Some(text) = text {
            let mut chars = text.trim_start().chars();
            if chars.next() == Some('@') {
                let digits: String = chars.take_while(|c| c.is_ascii_digit()).collect();
                if let Ok(value) = digits.parse::<i32>() {
                    self.variables.insert(sys_var_key(0), value);
                }
            }
            self.variables.insert(sys_var_key(12), 1);
        } else {
            self.variables.insert(sys_var_key(12), 0);
            self.variables.insert(sys_var_key(0), -1);
        }
    }

    fn show_message(&mut self, host: &mut dyn Host, command: &EventCommand) {
        let joined = command.strings.join("\n");
        self.set_message_window(Some(&joined));
        let expanded = self.expand_text(host, &joined);
        let text = if expanded.trim().is_empty() {
            "…".to_string()
        } else {
            expanded
        };
        // A choice command directly after the message shows both at
        // once; blocking on the message first would make the player
        // dismiss it and then face the choices with no question.
        let next_is_choice = self.frames.last().is_some_and(|frame| {
            frame
                .commands
                .get(frame.pc)
                .is_some_and(|next| {
                    next.command_type == 102
                        && next.strings.iter().any(|s| !s.trim().is_empty())
                })
        });
        if next_is_choice {
            self.choice_message = Some(text.clone());
        } else {
            self.choice_message = None;
            self.blocking = Some(Blocking::Message(text.clone()));
        }
        host.on_message(&text);
    }

    fn show_choices(&mut self, host: &mut dyn Host, command: &EventCommand) {
        // Options word: low byte selected-count (low nibble) and cancel case
        // (high nibble: 0 separate, 1 none, otherwise choice cancel-2);
        // next byte extra cases (1 left, 2 right, 4 force-exit).
        let options_word = command.params.first().copied().unwrap_or(0);
        let has_options = !command.params.is_empty();
        let cancel_case = if has_options { (options_word >> 4) & 0x0F } else { 0 };
        self.pending_choice_cancel_mode = match cancel_case {
            0 => 0,
            1 => 1,
            _ => 2,
        };
        self.pending_choice_cancel_choice = if cancel_case >= 2 { cancel_case - 2 } else { -1 };
        self.pending_choice_extra = if has_options { (options_word >> 8) & 0xFF } else { 0 };
        let raw: Vec<String> = if command.strings.is_empty() {
            vec!["…".to_string()]
        } else {
            command.strings.clone()
        };
        // Blank options (including \s[?] expansions) are not shown.
        let mut options: Vec<String> = Vec::new();
        let mut positions: Vec<i32> = Vec::new();
        for (index, text) in raw.iter().enumerate() {
            let expanded = self.expand_text(host, text);
            if !expanded.trim().is_empty() {
                options.push(expanded);
                positions.push(index as i32);
            }
        }
        if options.is_empty() {
            options.push("…".to_string());
            positions.push(0);
        }
        self.pending_choice_positions = positions;
        // Sys12 tracks the message window only; a choice on its own
        // (title menu) must not summon the basic system's message
        // frame. With a retained message the frame stays up.
        if self.choice_message.is_none() {
            self.set_message_window(None);
        }
        self.blocking = Some(Blocking::Choices(options.clone()));
        host.on_choices(&options);
    }

    fn input_key(&mut self, host: &mut dyn Host, command: &EventCommand) {
        // InputKey: params[0] = destination variable; the options word carries
        // wait_for_input in bit 7. Poll-only forms must not block when no key is
        // down — title anti-repeat common events spin on non-waiting 123.
        let key = poll_input_key(host, command);
        if let Some(target) = command.params.first() {
            let decoded = decode_variable_ref(*target);
            self.variables.insert(decoded, key);
        }
        let waits = input_key_waits(command);
        if waits {
            if key == 0 {
                self.blocking = Some(Blocking::KeyWait(command.clone()));
            } else {
                host.on_key_consumed();
            }
        }
    }

    fn emit_picture(&mut self, host: &mut dyn Host, command: &EventCommand) {
        let mut resolved = self.resolve_command_refs(command);
        resolved.command_type = 150;
        let expanded: Vec<String> = command
            .strings
            .iter()
            .map(|s| self.expand_text(host, s))
            .collect();
        resolved.strings = expanded.clone();

        // File-from-string forms keep a CSelf/string id in the raw params; copy
        // that resolved filename into the command before the host applies it.
        // Geometry operands are CSelf refs too, so take the last ref that
        // actually holds a string, not the first ref in the word.
        if expanded.iter().all(|s| s.trim().is_empty()) {
            let path = command
                .params
                .iter()
                .skip(1)
                .filter(|p| {
                    (1_600_000..=1_699_999).contains(*p)
                        || (3_000_000..=3_000_999).contains(*p)
                })
                .filter_map(|r| self.strings.get(&decode_string_ref(*r)))
                .filter(|s| !s.trim().is_empty())
                .last()
                .cloned()
                .unwrap_or_default();
            if !path.trim().is_empty() {
                resolved.strings = vec![self.expand_text(host, &path)];
            }
        }
        host.on_picture(&resolved);
    }

    // --- variables ----------------------------------------------------------

    /// Resolves a 121 operand: values in variable-reference ranges are refs.
    fn operand_value(&mut self, raw: i32) -> i32 {
        if is_variable_ref(raw) {
            self.var_value(raw)
        } else {
            raw
        }
    }

    fn var_value(&mut self, raw: i32) -> i32 {
        // 8_000_000+X reads as a fresh random value 0..=X; 3_000_000+X
        // reads the string variable's leading number.
        if (8_000_000..9_000_000).contains(&raw) {
            return self.random_in_range(0, raw - 8_000_000);
        }
        if (3_000_000..4_000_000).contains(&raw) {
            let text = self
                .strings
                .get(&decode_string_ref(raw))
                .cloned()
                .unwrap_or_default();
            return string_to_number(&text);
        }
        if raw >= 1_000_000_000 {
            return self
                .database
                .as_ref()
                .and_then(|db| db.read_ref(raw))
                .unwrap_or(0);
        }
        self.variables
            .get(&decode_variable_ref(raw))
            .copied()
            .unwrap_or(0)
    }

    fn report_subform(&mut self, host: &mut dyn Host, what: String) {
        if self.reported_subforms.insert(what.clone()) {
            host.on_unsupported_subform(&what);
        }
    }

    fn set_variable(&mut self, host: &mut dyn Host, command: &EventCommand) {
        // Packed word: calculation nibble (bits 12..15) between the two
        // right operands, assignment nibble (bits 8..11) into the target.
        // Calculation: 0 +, 1 -, 2 *, 3 /, 4 %, 5 bitwise AND,
        // 6 random in the inclusive range, 7 bitwise OR, 8 bitwise XOR,
        // 9 signed shift (left by b, right when b is negative),
        // 15 nothing (the left side alone).
        // Assignment: 0 =, 1 +=, 2 -=, 3 *=, 4 /=, 5 %=, 6 lower bound
        // (keep the larger), 7 upper bound (keep the smaller), 8 absolute,
        // 9 plain set, or angle of slope x10 when the calculation is 15,
        // 10 sin x1000, 11 cos x1000, 12 square root.
        // Low bits: 0 clamps the result to +-999999, 2/3 keep the
        // left/right operand literal even in a reference range, 4/5/6
        // dereference the destination/left/right operand one more time.
        // Bit 16 with a fifth parameter applies the same operation to
        // that many further consecutive variables: menu scripts scale a
        // whole x/y/width/height block by the coordinate ratio and then
        // divide the block by ten in one command.
        let p = command.params.clone();
        let Some(first_raw) = p.first().copied() else { return };
        let packed = p.get(3).copied().unwrap_or(0);
        if packed & 0x02 != 0 {
            // Real-number mode has no integer-bank equivalent; the
            // integer result below is what scripts can observe here.
            self.report_subform(host, "121 real-number mode".to_string());
        }
        let extra = if packed & 0x1_0000 != 0 {
            p.get(4).copied().unwrap_or(0).clamp(0, 100_000)
        } else {
            0
        };
        for offset in 0..=extra {
            self.set_one_variable(host, first_raw.wrapping_add(offset), &p, packed);
        }
    }

    fn set_one_variable(&mut self, host: &mut dyn Host, target_raw: i32, p: &[i32], packed: i32) {
        let operand = |this: &mut Self, raw: i32, literal: bool, indirect: bool| {
            if literal {
                raw
            } else if indirect {
                let inner = this.operand_value(raw);
                this.operand_value(inner)
            } else {
                this.operand_value(raw)
            }
        };
        let a = operand(self, p.get(1).copied().unwrap_or(0), packed & 0x04 != 0, packed & 0x20 != 0);
        let b = operand(self, p.get(2).copied().unwrap_or(0), packed & 0x08 != 0, packed & 0x40 != 0);
        let calc = (packed >> 12) & 0x0F;
        let value = match calc {
            0 => a.wrapping_add(b),
            1 => a.wrapping_sub(b),
            2 => a.wrapping_mul(b),
            3 => {
                if b != 0 {
                    a.wrapping_div(b)
                } else {
                    0
                }
            }
            4 => {
                if b != 0 {
                    a.wrapping_rem(b)
                } else {
                    0
                }
            }
            5 => a & b,
            6 => self.random_in_range(a, b),
            7 => a | b,
            8 => a ^ b,
            9 => signed_shift(a, b),
            15 => a,
            _ => {
                self.report_subform(host, format!("121 calculation {calc}"));
                return;
            }
        };
        let target_raw = if packed & 0x10 != 0 {
            self.operand_value(target_raw)
        } else {
            target_raw
        };
        let target = decode_variable_ref(target_raw);
        let current = if target_raw >= 1_000_000_000 {
            self.var_value(target_raw)
        } else {
            self.variables.get(&target).copied().unwrap_or(0)
        };
        let assign = (packed >> 8) & 0x0F;
        let result = match assign {
            9 if calc == 15 => angle_of_slope(a, b),
            0 | 9 => value,
            1..=8 | 10..=12 => apply_assignment(current, value, assign),
            _ => {
                self.report_subform(host, format!("121 assignment {assign}"));
                return;
            }
        };
        let result = if packed & 0x01 != 0 {
            result.clamp(-999_999, 999_999)
        } else {
            result
        };
        if target_raw >= 1_000_000_000 {
            if let Some(db) = self.database.as_mut() {
                db.write_ref(target_raw, result);
            }
        } else {
            self.variables.insert(target, result);
        }
    }

    /// Operand that may also be a position-addressing reference:
    /// 9100000+10*event+field, 9180000+10*member+field (member 0 is the
    /// hero), 9190000+field for the calling event. Fields there are
    /// 0/1 tile X/Y, 2/3 precise X/Y, 4 height, 5 shadow, 6 direction.
    fn operand_value_host(&mut self, host: &mut dyn Host, raw: i32) -> i32 {
        let (target, field) = match raw {
            9_100_000..=9_179_999 => {
                let rest = raw - 9_100_000;
                (rest / 10, rest % 10)
            }
            9_180_000..=9_189_999 => {
                let rest = raw - 9_180_000;
                (-2 - rest / 10, rest % 10)
            }
            9_190_000..=9_199_999 => (-1, raw - 9_190_000),
            _ => return self.operand_value(raw),
        };
        // Position-addressing field numbers differ from the 124 character
        // fields for shadow (5 there, 8 here) and direction (6, here 5).
        let character_field = match field {
            5 => 8,
            6 => 5,
            other => other,
        };
        host.on_character_query(target, character_field).unwrap_or(0)
    }

    fn set_variable_ex(&mut self, host: &mut dyn Host, command: &EventCommand) {
        // Header word: byte 0 options, byte 1 packs the assignment
        // operator in its low nibble and the query kind in its high
        // nibble (1 character, 2 position, 3 other, 4 picture). The
        // position kind keeps its field selector in byte 2. A kind
        // outside 1..=4 and a field the host cannot answer read as 0
        // and are reported once, never as a stray operand value.
        let p = command.params.clone();
        let Some(dest_raw) = p.first().copied() else { return };
        let header = p.get(1).copied().unwrap_or(0);
        let kind = (header >> 12) & 0x0F;
        let value = match kind {
            1 => {
                let target = self.operand_value_host(host, p.get(2).copied().unwrap_or(0));
                let field = p.get(3).copied().unwrap_or(0);
                match host.on_character_query(target, field) {
                    Some(value) => value,
                    None => {
                        // A missing character legitimately reads 0; an
                        // unknown field is a gap worth one log line.
                        if !matches!(field, 0..=18 | 28 | 29) {
                            self.report_subform(host, format!("124 character field {field}"));
                        }
                        0
                    }
                }
            }
            2 => {
                let field = (header >> 16) & 0xFF;
                let x = self.operand_value_host(host, p.get(2).copied().unwrap_or(0));
                let y = self.operand_value_host(host, p.get(3).copied().unwrap_or(0));
                match host.on_position_query(field, x, y) {
                    Some(value) => value,
                    None => {
                        self.report_subform(host, format!("124 position field {field}"));
                        0
                    }
                }
            }
            3 => {
                let field = p.get(2).copied().unwrap_or(0);
                // Fields the interpreter itself owns: the running
                // common event and the program counter.
                match field {
                    17 => self.current_common_event_id().unwrap_or(-1),
                    19 => self.frames.last().map(|f| f.pc as i32).unwrap_or(0),
                    _ => match host.on_other_query(field) {
                        Some(value) => value,
                        None => {
                            self.report_subform(host, format!("124 other field {field}"));
                            0
                        }
                    },
                }
            }
            4 => {
                let slot = self.operand_value_host(host, p.get(2).copied().unwrap_or(0));
                let field = p.get(3).copied().unwrap_or(0);
                match host.on_picture_query(slot, field) {
                    Some(value) => value,
                    None => {
                        self.report_subform(host, format!("124 picture field {field}"));
                        0
                    }
                }
            }
            _ => {
                self.report_subform(host, format!("124 kind {kind}"));
                0
            }
        };
        let assign = (header >> 8) & 0x0F;
        if assign > 12 {
            self.report_subform(host, format!("124 assignment {assign}"));
            return;
        }
        let dest = decode_variable_ref(dest_raw);
        let current = self.variables.get(&dest).copied().unwrap_or(0);
        let result = apply_assignment(current, value, assign);
        self.variables.insert(dest, result);
    }

    fn set_string(&mut self, host: &mut dyn Host, command: &EventCommand) {
        let Some(target_raw) = command.params.first().copied() else {
            return;
        };
        let options = command.params.get(1).copied().unwrap_or(0);
        // Bit 4: the destination word names a numeric variable holding
        // the string-variable reference to write.
        let target = if options & 0x10 != 0 {
            decode_string_ref(self.var_value(target_raw))
        } else {
            decode_string_ref(target_raw)
        };
        // User-input form: options byte 0 low nibble 3, params[2] is the
        // maximum length (Misao name entry: [3000001, 8195, 10]).
        if options & 0x0F == 3 && command.strings.iter().all(|s| s.is_empty()) {
            let max_length = command.params.get(2).copied().unwrap_or(0);
            let current = self.strings.get(&target).cloned().unwrap_or_default();
            match host.on_string_input(max_length, &current) {
                Some(mut value) => {
                    if max_length > 0 {
                        value = value.chars().take(max_length as usize).collect();
                    }
                    self.strings.insert(target, value);
                }
                None => {
                    self.blocking = Some(Blocking::StringInput {
                        max_length,
                        current,
                        target_key: target,
                    });
                }
            }
            return;
        }
        // Options low nibble is the source kind (0 literal, 1 string
        // variable, 2 packed database reference held in a variable,
        // 3 keyboard input above); bits 8..11 are the operation:
        // 0 assign, 1 append, 2 first line of the source, 3 cut the
        // first line off the source, 4 cut its first character,
        // 5 read the named file, 6 write the named file, 7 list the
        // named directory, 8 delete a substring of the target,
        // 9 replace a substring, 10/11 the part of the target before /
        // after the delimiter (the source value).
        let source_kind = options & 0x0F;
        let operation = (options >> 8) & 0x0F;
        if source_kind > 3 {
            self.report_subform(host, format!("122 source kind {source_kind}"));
        }
        let source_key = command.params.get(2).map(|raw| decode_string_ref(*raw));
        let value = match source_kind {
            1 => command
                .params
                .get(2)
                .and_then(|raw| refs::system_key_name(*raw))
                .map(str::to_string)
                .or_else(|| {
                    source_key.and_then(|key| self.strings.get(&key).cloned())
                })
                .unwrap_or_default(),
            2 => {
                let packed = command
                    .params
                    .get(2)
                    .map(|raw| self.var_value(*raw))
                    .unwrap_or(0);
                self.database
                    .as_ref()
                    .and_then(|db| db.read_string_ref(packed))
                    .unwrap_or_else(|| "<<ERROR>>".to_string())
            }
            _ => {
                let raw = command.strings.first().cloned().unwrap_or_default();
                self.expand_text(host, &raw)
            }
        };
        // Hidden pseudo-commands ride in a literal assign (and in the
        // read-file operation, whose source is the query itself).
        if (operation == 0 || operation == 5) && source_kind == 0 {
            if let Some(rest) = value.strip_prefix("<<GET_FILE_EXIST>>") {
                let exists = if host.on_file_exists(rest.trim()) { "1" } else { "0" };
                self.strings.insert(target, exists.to_string());
                return;
            }
            if let Some(rest) = value.strip_prefix("<<GET_DIRECTORY_EXIST>>") {
                let exists = if host.on_directory_exists(rest.trim()) { "1" } else { "0" };
                self.strings.insert(target, exists.to_string());
                return;
            }
            if let Some(rest) = value.strip_prefix("<<DEL_FILE>>") {
                let file = rest.trim();
                let deleted = if !file.is_empty() && host.on_delete_file(file) {
                    "1"
                } else {
                    "0"
                };
                self.strings.insert(target, deleted.to_string());
                return;
            }
        }
        let current = self.strings.get(&target).cloned().unwrap_or_default();
        let result = match operation {
            0 => value,
            1 => format!("{current}{value}"),
            2 => value
                .split_once('\n')
                .map(|(line, _)| line.trim_end_matches('\r').to_string())
                .unwrap_or(value),
            3 | 4 => {
                let (head, rest) = if operation == 3 {
                    match value.split_once('\n') {
                        Some((line, rest)) => (line.trim_end_matches('\r').to_string(), rest.to_string()),
                        None => (value.clone(), String::new()),
                    }
                } else {
                    let mut chars = value.chars();
                    match chars.next() {
                        Some(first) => (first.to_string(), chars.collect()),
                        None => (String::new(), String::new()),
                    }
                };
                if let Some(key) = source_key {
                    if key != target {
                        self.strings.insert(key, rest);
                    }
                }
                head
            }
            5 => host
                .on_read_text_file(value.trim())
                .unwrap_or_else(|| "<NoFile>".to_string()),
            6 => {
                // The file name is the source value; the content rides
                // in the second string, or is the target's own text
                // when the command carries no second string.
                let content = match command.strings.get(1) {
                    Some(raw) => self.expand_text(host, raw),
                    None => current.clone(),
                };
                if host.on_write_text_file(value.trim(), &content) {
                    "1".to_string()
                } else {
                    "0".to_string()
                }
            }
            7 => match host.on_list_directory(value.trim()) {
                Some(names) => names.join("\n"),
                None => "<NoFile>".to_string(),
            },
            8 => if value.is_empty() { current } else { current.replace(&value, "") },
            9 => {
                let replacement_raw = command.strings.get(1).cloned().unwrap_or_default();
                let replacement = self.expand_text(host, &replacement_raw);
                if value.is_empty() { current } else { current.replace(&value, &replacement) }
            }
            10 | 11 => {
                if value.is_empty() {
                    "<<NotFound>>".to_string()
                } else {
                    match current.find(&value) {
                        Some(index) if operation == 10 => current[..index].to_string(),
                        Some(index) => current[index + value.len()..].to_string(),
                        None => "<<NotFound>>".to_string(),
                    }
                }
            }
            _ => {
                self.report_subform(host, format!("122 operation {operation}"));
                return;
            }
        };
        self.strings.insert(target, result);
    }

    // --- conditions ---------------------------------------------------------

    fn evaluate_number_condition(&mut self, command: &EventCommand) {
        // Real-data layout: params are packed from the leading mode value ([0])
        // plus condition triplets {variableRef, value, operator}; the loop is
        // bounded by the real param count. The first satisfied condition enters
        // its case; otherwise the whole branch is skipped.
        let p = &command.params;
        // Low nibble is the condition count; upper bits are mode flags.
        let want_count = (p.first().copied().unwrap_or(0) & 0x0F).max(0);
        let mut satisfied = false;
        let mut matched_cases = 0i32;
        let mut i = 1usize;
        while matched_cases < want_count && i + 2 < p.len() {
            let expected = self.operand_value(p[i + 1]);
            let operator_code = p[i + 2];
            // The left side is a full operand too: packed database
            // references and string variables must resolve, not read 0.
            let actual = self.var_value(p[i]);
            if compare(actual, operator_code, expected) {
                satisfied = true;
                break;
            }
            i += 3;
            matched_cases += 1;
        }
        self.last_condition_satisfied = satisfied;
        self.last_branch_was_choice = false;

        if !satisfied {
            let next_type = self
                .frames
                .last()
                .and_then(|f| f.commands.get(f.pc))
                .map(|c| c.command_type);
            if !next_type.map(|t| contains(&CASE_HEADERS, t)).unwrap_or(false) {
                self.skip_current_branch();
            }
            return;
        }

        // Run ONLY the matched case body as a sub-frame and continue the parent
        // after the branch: sibling case bodies are demarcated by the 401-family
        // headers, so linear flow would fall through into the next case.
        if p.len() <= 4 {
            return;
        }
        let Some(frame) = self.frames.last() else { return };
        let header_pc = frame.pc;
        let mut case_index = 0i32;
        let mut cursor = header_pc;
        let commands = frame.commands.clone();
        while cursor < commands.len() {
            let head = &commands[cursor];
            if !contains(&CASE_HEADERS, head.command_type) {
                break;
            }
            let end_pc = case_body_end(&commands, cursor);
            if case_index == matched_cases {
                let body: Vec<EventCommand> = commands[cursor..end_pc.min(commands.len())].to_vec();
                let resume = branch_end_after(&commands, end_pc);
                if let Some(frame) = self.frames.last_mut() {
                    frame.pc = resume;
                }
                // Case bodies are nested frames; root=true would make 172
                // BreakEvent wipe the whole interpreter.
                if !body.is_empty() {
                    let common_event_id = self.current_common_event_id();
                    self.frames.push(Frame::new(body, false, common_event_id));
                }
                return;
            }
            case_index += 1;
            cursor = end_pc;
        }
    }

    fn evaluate_string_condition(&mut self, command: &EventCommand) {
        // params[0] low nibble is the case count, params[1..] the string
        // refs, strings[i] the literal case i compares against (Misao name
        // check: [3, s1, s1, s1] vs "", "Misao", "Onigawara").
        let count = (command.params.first().copied().unwrap_or(0) & 0x0F).max(0) as usize;
        let mut matched: Option<usize> = None;
        for index in 0..count {
            let Some(raw_ref) = command.params.get(1 + index).copied() else { break };
            let expected = command.strings.get(index).cloned().unwrap_or_default();
            let actual = self
                .strings
                .get(&decode_string_ref(raw_ref))
                .cloned()
                .unwrap_or_default();
            if actual == expected {
                matched = Some(index);
                break;
            }
        }
        self.last_condition_satisfied = matched.is_some();
        self.last_branch_was_choice = false;
        let Some(matched) = matched else {
            // Linear flow skips each 401 case and enters a 420 else.
            let next_is_case = self
                .frames
                .last()
                .and_then(|f| f.commands.get(f.pc))
                .is_some_and(|c| contains(&CASE_HEADERS, c.command_type));
            if !next_is_case {
                self.skip_current_branch();
            }
            return;
        };
        if count <= 1 {
            return; // single case: linear flow through its 401 header
        }
        // Run only the matched case body, like the numeric condition.
        let Some(frame) = self.frames.last() else { return };
        let header_pc = frame.pc;
        let commands = frame.commands.clone();
        let mut case_index = 0usize;
        let mut cursor = header_pc;
        while cursor < commands.len() {
            if !contains(&CASE_HEADERS, commands[cursor].command_type) {
                break;
            }
            let end_pc = case_body_end(&commands, cursor);
            if case_index == matched {
                let body: Vec<EventCommand> =
                    commands[cursor..end_pc.min(commands.len())].to_vec();
                let resume = branch_end_after(&commands, end_pc);
                if let Some(frame) = self.frames.last_mut() {
                    frame.pc = resume;
                }
                if !body.is_empty() {
                    let common_event_id = self.current_common_event_id();
                    self.frames.push(Frame::new(body, false, common_event_id));
                }
                return;
            }
            case_index += 1;
            cursor = end_pc;
        }
    }

    // --- flow ---------------------------------------------------------------

    fn loop_count(&mut self, command: &EventCommand) -> i32 {
        // LoopTimes operators may reference a variable (>=1M); resolve it.
        // 0 runs the body zero times. No count cap: the per-tick command
        // budget yields long loops across frames.
        let raw = command.params.first().copied().unwrap_or(0);
        self.operand_value(raw).max(0)
    }

    fn begin_loop(&mut self, _command: &EventCommand, remaining: Option<i32>) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        if let Some(r) = remaining {
            if r <= 0 {
                // Zero iterations: skip the body up to the matching loop end.
                let mut pending = 1;
                while self.frames[frame_index].pc < self.frames[frame_index].commands.len() {
                    let pc = self.frames[frame_index].pc;
                    let command_type = self.frames[frame_index].commands[pc].command_type;
                    self.frames[frame_index].pc += 1;
                    if contains(&LOOP_OPENERS, command_type) {
                        pending += 1;
                    } else if command_type == 498 {
                        pending -= 1;
                        if pending == 0 {
                            break;
                        }
                    }
                }
                return;
            }
        }
        let start_pc = self.frames[frame_index].pc;
        self.loops.push(LoopMarker {
            frame_index,
            start_pc,
            remaining,
            condition_params: None,
        });
    }

    /// Bare 176: jump back to the innermost loop top, popping any
    /// case/common-event sub-frames between here and that loop.
    fn continue_loop(&mut self) {
        let Some(marker) = self.loops.last().cloned() else {
            return;
        };
        let target = marker.frame_index;
        while self.frames.len() > target + 1 {
            self.pop_frame();
        }
        if self.frames.len() != target + 1 {
            return;
        }
        if let Some(remaining) = marker.remaining {
            if remaining <= 1 {
                self.break_loop();
                return;
            }
            if let Some(last) = self.loops.last_mut() {
                last.remaining = Some(remaining - 1);
            }
        }
        self.frames[target].pc = marker.start_pc;
    }

    fn begin_loop2(&mut self, command: &EventCommand) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        let start_pc = self.frames[frame_index].pc;
        self.loops.push(LoopMarker {
            frame_index,
            start_pc,
            remaining: None,
            condition_params: Some(command.params.clone()),
        });
    }

    fn loop_end(&mut self) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        // Discard markers from already-popped frames.
        self.loops.retain(|m| m.frame_index <= frame_index);
        let Some(marker) = self.loops.last().cloned() else {
            return;
        };
        if let Some(params) = marker.condition_params {
            // Loop2: continue while the first condition pair still holds.
            // Param order is {variable, value, operator}: the operator is the
            // *third* word. Reading them the other way turns `v2 < 3` into
            // `v2 <= 4`, which runs a loop two extra times.
            let continue_loop = if params.len() >= 3 {
                let actual = self.var_value(params[0]);
                let expected = self.operand_value(params[1]);
                compare(actual, params[2], expected)
            } else {
                false
            };
            if continue_loop {
                self.frames[frame_index].pc = marker.start_pc;
            } else {
                self.loops.pop();
            }
        } else if let Some(remaining) = marker.remaining {
            let remaining = remaining - 1;
            if remaining > 0 {
                if let Some(last) = self.loops.last_mut() {
                    last.remaining = Some(remaining);
                }
                self.frames[frame_index].pc = marker.start_pc;
            } else {
                self.loops.pop();
            }
        } else {
            self.frames[frame_index].pc = marker.start_pc;
        }
    }

    fn break_loop(&mut self) {
        // Choice/common-event subframes often issue BreakLoop for a loop that
        // lives on a parent frame. Target that frame rather than wiping parent
        // markers with a subframe-local filter.
        let Some(marker) = self.loops.last().cloned() else {
            return;
        };
        let target = marker.frame_index;
        while self.frames.len() > target + 1 {
            self.pop_frame();
        }
        if self.frames.len() != target + 1 {
            return;
        }
        self.loops.pop();
        // Skip forward past the matching 498, accounting for nested loops so an
        // inner 498 cannot end an outer loop early.
        let mut pending = 1;
        let mut pc = self.frames[target].pc;
        while pc < self.frames[target].commands.len() {
            let command_type = self.frames[target].commands[pc].command_type;
            pc += 1;
            if contains(&LOOP_OPENERS, command_type) {
                pending += 1;
            } else if command_type == 498 {
                pending -= 1;
                if pending == 0 {
                    break;
                }
            }
        }
        self.frames[target].pc = pc;
    }

    fn break_event(&mut self, command_type: i32) {
        let Some(frame) = self.frames.last() else { return };
        if frame.root || command_type == 173 {
            // A called common event below a case sub-frame still owes its
            // caller a return value when 173 ends the whole expansion.
            while self.frames.len() > 1 {
                self.pop_frame();
            }
            if let Some(frame) = self.frames.last() {
                if frame.return_destination.is_some() {
                    self.pop_frame();
                }
            }
            self.finish_current_run();
        } else {
            self.pop_frame();
            if self.frames.is_empty() {
                self.finish_current_run();
            }
        }
    }

    fn jump_to_label(&mut self, host: &mut dyn Host, command: &EventCommand) {
        let target_param = command.params.first().copied();
        // Label names interpolate like message text ("戻り先\cself[40]").
        let target_string = command
            .strings
            .first()
            .filter(|s| !s.trim().is_empty())
            .map(|s| self.expand_text(host, s));
        if target_param.is_none() && target_string.is_none() {
            return;
        }
        let matches = |candidate: &EventCommand| -> bool {
            if candidate.command_type != 212 {
                return false;
            }
            match (&target_string, target_param) {
                (Some(want), _) => candidate.strings.first() == Some(want),
                (None, Some(want)) => candidate.params.first() == Some(&want),
                _ => false,
            }
        };
        // Search from the innermost frame outward: case bodies are temporary
        // sub-frames, while labels live on the enclosing event.
        for frame_index in (0..self.frames.len()).rev() {
            let commands = self.frames[frame_index].commands.clone();
            let pc = self.frames[frame_index].pc;
            for i in pc..commands.len() {
                if matches(&commands[i]) {
                    while self.frames.len() > frame_index + 1 {
                        self.pop_frame();
                    }
                    self.frames[frame_index].pc = i + 1;
                    return;
                }
            }
            for i in 0..pc.min(commands.len()) {
                if matches(&commands[i]) {
                    while self.frames.len() > frame_index + 1 {
                        self.pop_frame();
                    }
                    self.frames[frame_index].pc = i + 1;
                    return;
                }
            }
        }
    }

    fn begin_wait(&mut self, command: &EventCommand) {
        // Duration may be a CSelf/variable ref (fade common events use 1600000).
        let raw = command.params.first().copied().unwrap_or(0);
        // Cap covers a movie-length Wait (60 s at 60 fps is 3600 frames)
        // while still bounding a malformed duration.
        let frames = self.operand_value(raw).clamp(0, 36_000);
        self.begin_wait_ticks(frames);
    }

    fn begin_wait_ticks(&mut self, frames: i32) {
        if frames > 0 {
            let ms = (frames as u64) * 1000 / self.fps.max(1) as u64;
            let deadline = now_ms() + ms;
            self.blocking = Some(Blocking::Wait {
                remaining_ticks: frames,
                deadline_ms: deadline,
            });
        }
    }

    /// 1002, the Pro force-interrupt (skip) marker. In the main event it
    /// ends the whole call stack when a common event is in it, and does
    /// nothing otherwise. In a parallel runner it only raises the abort
    /// flag for the main event (applied by `tick_common_runner`) and the
    /// parallel event itself runs on.
    fn pro_skip_marker(&mut self) {
        if self.parallel_context {
            self.abort_main_requested |= self.main_in_common;
        } else if self.in_common_event() {
            self.set_message_window(None);
            self.choice_message = None;
            self.finish_current_run();
        }
    }

    /// 1000 ProFeature. The editor dialog has two string fields and two
    /// numeric fields; subcommand ids and field meanings are the ones
    /// the editor labels (screenshot, folder, copy, delete, full-stop
    /// wait, restart, `.wolfx` key set/reset, gamepad vibration).
    fn pro_feature(&mut self, host: &mut dyn Host, command: &EventCommand) {
        let sub = command.params.first().copied().unwrap_or(-1);
        match sub {
            7 => {
                // The key is a literal; only the path may carry escapes.
                let path = self.expand_text(
                    host,
                    command.strings.first().map(String::as_str).unwrap_or(""),
                );
                let key = command.strings.get(1).cloned().unwrap_or_default();
                self.wolfx_keys.set(&path, &key);
                host.on_pro_feature(command);
            }
            8 => {
                // Reset-all, not per-folder: the editor label says so.
                self.wolfx_keys.clear();
                host.on_pro_feature(command);
            }
            5 => {
                // Full-stop wait: params[1] is milliseconds. The frame
                // loop keeps presenting the frozen frame, which is what
                // a stopped screen looks like to the player.
                let raw = command.params.get(1).copied().unwrap_or(0);
                let ms = self.operand_value(raw).clamp(0, 600_000) as u64;
                let fps = self.fps.max(1) as u64;
                let frames = ((ms * fps).div_ceil(1000)).min(36_000) as i32;
                if frames > 0 {
                    self.blocking = Some(Blocking::Wait {
                        remaining_ticks: frames,
                        deadline_ms: now_ms() + ms,
                    });
                }
                host.on_pro_feature(command);
            }
            _ => {
                // Host-applied subcommands get expanded string fields
                // and resolved numeric fields, like picture shows do.
                let mut normalized = command.clone();
                normalized.strings = command
                    .strings
                    .iter()
                    .map(|text| self.expand_text(host, text))
                    .collect();
                if sub == 9 {
                    for index in 1..normalized.params.len().min(3) {
                        let raw = normalized.params[index];
                        normalized.params[index] = self.operand_value(raw);
                    }
                }
                host.on_pro_feature(&normalized);
                if sub == 6 {
                    // Restart ends the issuing event, like 174/175.
                    self.stop_run();
                }
            }
        }
    }

    fn teleport(&mut self, host: &mut dyn Host, command: &EventCommand) {
        // WOLF location-move command: {target, x, y, mapId, flags}. Target
        // -1 is the protagonist (the sample title transfers with
        // [-1, 15, 21, 1, 32]), -2 the calling event; mapId -1 stays on
        // the current map. Operands may be variable references. Event
        // teleports are not applied yet and must not move the hero.
        let p = &command.params;
        let (map_index, x_index, y_index) = if p.len() >= 4 {
            (3usize, 1usize, 2usize)
        } else {
            (0usize, 1usize, 2usize)
        };
        let Some(map_raw) = p.get(map_index).copied() else {
            return;
        };
        let Some(x_raw) = p.get(x_index).copied() else {
            return;
        };
        let Some(y_raw) = p.get(y_index).copied() else {
            return;
        };
        let map_id = self.operand_value(map_raw);
        let tile_x = self.operand_value(x_raw);
        let tile_y = self.operand_value(y_raw);
        let target = if p.len() >= 4 { self.operand_value(p[0]) } else { -1 };
        if target == -1 && map_id >= -1 {
            // Notify the host immediately, as the original does, and also record
            // it so the engine can apply the transfer once the event ends.
            host.on_teleport(map_id, tile_x, tile_y);
            self.pending_teleport = Some((map_id, tile_x, tile_y));
        } else if target == -2 || target >= 0 {
            host.on_event_teleport(target, map_id, tile_x, tile_y);
        }
    }

    /// Transfer requested by the running event, consumed by the engine.
    pub fn take_teleport(&mut self) -> Option<(i32, i32, i32)> {
        self.pending_teleport.take()
    }

    // --- common events ------------------------------------------------------

    fn call_common_event_by_id(&mut self, host: &mut dyn Host, command: &EventCommand, reserve: bool) {
        let Some(raw_id) = command.params.first().copied() else {
            return;
        };
        let Some(target) = self.resolve_common_event_target(raw_id) else {
            return;
        };
        match target {
            CommonEventTarget::Common(id) => {
                if reserve {
                    self.reserve_common_event(id, command);
                    // The key that triggered a reserved event (menu open
                    // on cancel) must not still be latched when that
                    // event starts polling, or it closes itself.
                    host.on_key_consumed();
                } else {
                    self.call_common_event(id, command);
                }
            }
            CommonEventTarget::MapEvent(id) => {
                host.on_call_map_event(id, reserve);
            }
        }
    }

    fn resolve_common_event_target(&mut self, raw: i32) -> Option<CommonEventTarget> {
        if raw >= 1_000_000 {
            let value = self.var_value(raw);
            return Some(if value >= 500_000 {
                CommonEventTarget::Common(value - 500_000)
            } else {
                CommonEventTarget::MapEvent(value)
            });
        }
        if (500_000..600_000).contains(&raw) {
            return Some(CommonEventTarget::Common(raw - 500_000));
        }
        if (600_050..=600_150).contains(&raw) {
            if let Some(current) = self.current_common_event_id() {
                return Some(CommonEventTarget::Common(current + raw - 600_100));
            }
            // Fixtures without a current common event historically used
            // 600015 as an absolute reference to event 15.
            return Some(CommonEventTarget::Common(raw - 600_000));
        }
        if (600_000..700_000).contains(&raw) {
            return Some(CommonEventTarget::Common(raw - 600_000));
        }
        Some(CommonEventTarget::Common(raw))
    }

    fn reserve_common_event(&mut self, id: i32, command: &EventCommand) {
        if !self.common_events.contains_key(&id) {
            return;
        }
        let definition = self
            .common_event_definitions
            .iter()
            .rev()
            .find(|event| event.id == id)
            .cloned();
        let call = self.decode_common_event_call(command, definition.as_ref());
        let stored = self.common_self_store.get(&id);
        let mut self_variables = stored.map(|(numbers, _)| numbers.clone()).unwrap_or_default();
        let mut self_strings = stored.map(|(_, texts)| texts.clone()).unwrap_or_default();
        for (i, value) in call.numeric_args.iter().enumerate() {
            self_variables.insert(decode_variable_ref(1_600_000 + i as i32), *value);
        }
        for (i, value) in call.string_args.iter().enumerate() {
            self_strings.insert(decode_string_ref(1_600_005 + i as i32), value.clone());
        }
        self.reserved_common_events.push_back(ReservedCommonEvent {
            id,
            self_variables,
            self_strings,
            return_destination: call.return_destination,
            return_self_index: call.return_self_index,
        });
    }

    fn call_common_event_by_name(&mut self, _host: &mut dyn Host, command: &EventCommand) {
        let Some(raw_name) = command.strings.first().cloned() else {
            return;
        };
        let name = interpolate(&raw_name, &self.variables, &self.strings);
        let definition_id = self
            .common_event_definitions
            .iter()
            .rev()
            .find(|event| event.title == name)
            .map(|event| event.id);
        if let Some(id) = definition_id {
            self.call_common_event(id, command);
            return;
        }
        let Some(body) = self.common_events_by_name.get(&name).cloned() else {
            return;
        };
        let call = self.decode_common_event_call(command, None);
        self.push_common_event_frame(None, body, call);
    }

    fn call_common_event(&mut self, id: i32, command: &EventCommand) {
        let Some(body) = self.common_events.get(&id).cloned() else {
            return;
        };
        let definition = self
            .common_event_definitions
            .iter()
            .rev()
            .find(|event| event.id == id)
            .cloned();
        let call = self.decode_common_event_call(command, definition.as_ref());
        self.push_common_event_frame(Some(id), body, call);
    }

    fn decode_common_event_call(
        &mut self,
        command: &EventCommand,
        definition: Option<&crate::wolfformat::common_event::CommonEvent>,
    ) -> CommonEventCall {
        let word = command.params.get(1).copied().unwrap_or(0);
        let numeric_count = (word & 0x0F).clamp(0, 5) as usize;
        let string_count = ((word >> 4) & 0x0F).clamp(0, 5) as usize;
        let mut cursor = 2usize;
        let mut numeric_args = Vec::new();
        for _ in 0..numeric_count {
            let Some(raw) = command.params.get(cursor).copied() else { break };
            cursor += 1;
            numeric_args.push(self.operand_value(raw));
        }
        if let Some(definition) = definition {
            let wanted = definition.number_arg_count.clamp(0, 5) as usize;
            while numeric_args.len() < wanted {
                let index = numeric_args.len();
                numeric_args.push(
                    definition
                        .numeric_arg_defaults
                        .get(index)
                        .copied()
                        .unwrap_or(0),
                );
            }
        }
        let mut string_args = Vec::new();
        for index in 0..string_count {
            let Some(raw) = command.params.get(cursor).copied() else { break };
            cursor += 1;
            string_args.push(self.string_call_arg(command, raw, index));
        }
        let return_self_index = definition.map_or(-1, |event| event.return_self_index);
        let has_return_destination = word & 0x0100_0000 != 0
            || (return_self_index >= 0 && cursor < command.params.len())
            || (definition.is_none() && cursor < command.params.len());
        let return_destination = if has_return_destination {
            command.params.get(cursor).copied()
        } else {
            None
        };
        CommonEventCall {
            numeric_args,
            string_args,
            return_destination,
            return_self_index,
        }
    }

    fn string_call_arg(&mut self, command: &EventCommand, raw: i32, index: usize) -> String {
        if raw >= 1_000_000 {
            if let Some(value) = self.strings.get(&decode_string_ref(raw)) {
                return value.clone();
            }
            if let Some(value) = self.strings.get(&decode_variable_ref(raw)) {
                return value.clone();
            }
            if let Some(value) = self.strings.get(&raw) {
                return value.clone();
            }
            return String::new();
        }
        // A literal string argument, when present, follows the event name
        // in a 300 command. Reference arguments are the form real games use.
        command
            .strings
            .get(index + 1)
            .cloned()
            .unwrap_or_default()
    }

    fn push_common_event_frame(
        &mut self,
        id: Option<i32>,
        body: Vec<EventCommand>,
        call: CommonEventCall,
    ) {
        if self.frames.len() >= MAX_FRAMES {
            return;
        }
        let saved = self.snapshot_self_vars();
        let saved_strings = self.snapshot_self_strings();
        self.clear_self_vars();
        self.clear_self_strings();
        if let Some(id) = id {
            self.load_common_selves(id);
        }
        for (i, value) in call.numeric_args.iter().enumerate() {
            self.variables
                .insert(decode_variable_ref(1_600_000 + i as i32), *value);
        }
        for (i, value) in call.string_args.iter().enumerate() {
            self.strings
                .insert(decode_string_ref(1_600_005 + i as i32), value.clone());
        }
        let mut frame = Frame::new(body, false, id);
        frame.saved_self = Some(saved);
        frame.saved_self_strings = Some(saved_strings);
        frame.return_destination = call.return_destination;
        frame.return_self_index = call.return_self_index;
        self.frames.push(frame);
    }

    fn pop_frame(&mut self) {
        let Some(frame) = self.frames.pop() else {
            return;
        };
        let popped_index = self.frames.len();
        self.loops.retain(|m| m.frame_index < popped_index);
        let return_value = frame.return_destination.map(|destination| {
            if (5..=9).contains(&frame.return_self_index) {
                let key = decode_string_ref(1_600_000 + frame.return_self_index);
                ReturnValue::String(
                    destination,
                    self.strings.get(&key).cloned().unwrap_or_default(),
                )
            } else if frame.return_self_index >= 0 {
                let key = decode_variable_ref(1_600_000 + frame.return_self_index);
                ReturnValue::Number(
                    destination,
                    self.variables.get(&key).copied().unwrap_or(0),
                )
            } else {
                ReturnValue::Number(destination, 0)
            }
        });
        if let Some(id) = frame.common_event_id {
            self.common_self_store.insert(
                id,
                (self.snapshot_self_vars(), self.snapshot_self_strings()),
            );
        }
        if let Some(saved) = frame.saved_self {
            self.clear_self_vars();
            self.variables.extend(saved);
        }
        if let Some(saved) = frame.saved_self_strings {
            self.clear_self_strings();
            self.strings.extend(saved);
        }
        match return_value {
            Some(ReturnValue::Number(destination, value)) => {
                if destination >= 1_000_000_000 {
                    if let Some(database) = self.database.as_mut() {
                        database.write_ref(destination, value);
                    }
                } else {
                    self.variables
                        .insert(decode_variable_ref(destination), value);
                }
            }
            Some(ReturnValue::String(destination, value)) => {
                self.strings
                    .insert(decode_string_ref(destination), value);
            }
            None => {}
        }
    }

    fn load_common_selves(&mut self, id: i32) {
        let Some((numbers, texts)) = self.common_self_store.get(&id).cloned() else {
            return;
        };
        self.clear_self_vars();
        self.clear_self_strings();
        self.variables.extend(numbers);
        self.strings.extend(texts);
    }

    fn snapshot_self_vars(&self) -> HashMap<i32, i32> {
        self.variables
            .iter()
            .filter(|(k, _)| is_self_var_key(**k))
            .map(|(k, v)| (*k, *v))
            .collect()
    }

    fn clear_self_vars(&mut self) {
        self.variables.retain(|k, _| !is_self_var_key(*k));
    }

    fn snapshot_self_strings(&self) -> HashMap<i32, String> {
        self.strings
            .iter()
            .filter(|(k, _)| is_self_string_key(**k))
            .map(|(k, v)| (*k, v.clone()))
            .collect()
    }

    fn clear_self_strings(&mut self) {
        self.strings.retain(|k, _| !is_self_string_key(*k));
    }

    // --- save / load --------------------------------------------------------

    /// Save file a field-form 221/222 addresses. params[1] is a
    /// filename string variable, a slot-number variable (the basic
    /// system's load screen probes Sys24 through its CSelf slot
    /// number), or a literal slot number (gallery flags read slot
    /// 45). Slot 0 is the system file.
    fn save_target_name(&mut self, command: &EventCommand) -> String {
        let Some(target_ref) = command.params.get(1).copied() else {
            return String::new();
        };
        if !is_variable_ref(target_ref) {
            return slot_save_name(target_ref);
        }
        let name = self
            .strings
            .get(&decode_string_ref(target_ref))
            .or_else(|| self.strings.get(&decode_variable_ref(target_ref)))
            .cloned()
            .unwrap_or_default();
        if !name.trim().is_empty() {
            return name;
        }
        // Only the field form (params[2] present) addresses a slot
        // by number; the two-parameter existence/named-save form
        // holds a filename, and an empty one addresses nothing.
        if command.params.len() < 3 {
            return String::new();
        }
        slot_save_name(self.var_value(target_ref))
    }

    /// True when a save field holds text: a string-variable field, or
    /// a packed database reference to a string field (the save screen
    /// reads member names and face graphics that way into CSelf).
    fn save_field_is_string(&self, field: i32) -> bool {
        is_string_ref(field)
            || self
                .database
                .as_ref()
                .is_some_and(|db| db.is_string_ref(field))
    }

    fn load_or_probe(&mut self, host: &mut dyn Host, command: &EventCommand) {
        // Title/New Game scripts issue field/file 221 probes; only a full-slot
        // load may replace the live map.
        if is_full_slot_load(command) {
            // A successful load replaces the session; the issuing event
            // does not resume. A missing slot just continues.
            let slot = self.save_load_slot(command);
            if host.on_load(slot) {
                self.stop_run();
            }
            return;
        }
        // Field probe: params[0] = result var, params[1] = save target.
        let Some(dest) = command.params.first().copied() else {
            return;
        };
        let name = self.save_target_name(command);
        if let Some(raw_field) = command.params.get(2).copied() {
            let field = if command.params.get(3).is_some_and(|flags| flags & 1 != 0) {
                self.var_value(raw_field)
            } else {
                raw_field
            };
            if is_string_ref(dest) || self.save_field_is_string(field) {
                let value = if name.trim().is_empty() {
                    String::new()
                } else {
                    host.on_read_save_string(&name, field)
                };
                self.strings.insert(decode_string_ref(dest), value);
            } else {
                let value = if name.trim().is_empty() {
                    0
                } else {
                    host.on_read_save_number(&name, field)
                };
                self.variables.insert(decode_variable_ref(dest), value);
            }
        } else {
            let exists = !name.trim().is_empty() && host.on_file_exists(&name);
            self.variables
                .insert(decode_variable_ref(dest), if exists { 1 } else { 0 });
        }
    }

    fn save_or_marker(&mut self, host: &mut dyn Host, command: &EventCommand) {
        if is_full_slot_load(command) {
            host.on_save(self.save_load_slot(command));
            return;
        }
        let name = self.save_target_name(command);
        if name.trim().is_empty() {
            return;
        }
        if let Some(raw_field) = command.params.get(2).copied() {
            let field = if command.params.get(3).is_some_and(|flags| flags & 1 != 0) {
                self.var_value(raw_field)
            } else {
                raw_field
            };
            let value_ref = command.params[0];
            if is_string_ref(value_ref)
                || self.save_field_is_string(field)
                || self.save_field_is_string(value_ref)
            {
                let value = if self.save_field_is_string(value_ref) && !is_string_ref(value_ref) {
                    self.database
                        .as_ref()
                        .and_then(|db| db.read_string_ref(value_ref))
                        .unwrap_or_default()
                } else {
                    self.strings
                        .get(&decode_string_ref(value_ref))
                        .cloned()
                        .unwrap_or_default()
                };
                host.on_write_save_string(&name, field, &value);
            } else {
                // The value operand is a literal for plain numbers
                // (gallery flags write 1), a reference otherwise.
                let value = if is_variable_ref(value_ref) {
                    self.var_value(value_ref)
                } else {
                    value_ref
                };
                host.on_write_save_number(&name, field, value);
            }
        } else {
            host.on_save_file(&name);
        }
    }

    fn save_slot(&mut self, command: &EventCommand) -> i32 {
        let raw = command.params.first().copied().unwrap_or(0);
        if is_variable_ref(raw) {
            self.var_value(raw)
        } else {
            raw
        }
    }

    /// Resolves a SaveGame/LoadGame slot. Named files (`Save/AUTO{n}.sav`,
    /// `Save/Manual{n}.sav`) store the trailing number in a string var at
    /// params[1]; `System.sav` maps to slot 0. Numeric slots keep their value.
    fn save_load_slot(&mut self, command: &EventCommand) -> i32 {
        if let Some(filename_ref) = command.params.get(1).copied() {
            if is_variable_ref(filename_ref) {
                let name = self
                    .strings
                    .get(&decode_string_ref(filename_ref))
                    .or_else(|| self.strings.get(&decode_variable_ref(filename_ref)))
                    .cloned()
                    .unwrap_or_default();
                if !name.trim().is_empty() {
                    if let Some(digits) = trailing_save_number(&name) {
                        return digits.clamp(0, 99);
                    }
                    if name.contains("System") {
                        return 0;
                    }
                }
            }
        }
        self.save_slot(command)
    }

    // --- branch walking -----------------------------------------------------

    /// Skips the remainder of the current conditional body.
    fn skip_current_branch(&mut self) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        // v3.5 structure: a condition (111/112) is followed by its case headers.
        // Each case body extends until the next SIBLING case header, its own
        // balancing 499, or the list end. A false condition therefore advances to
        // the first non-case command. Bodies without case headers use a balanced
        // 499 walk.
        let next_type = self.frames[frame_index]
            .commands
            .get(self.frames[frame_index].pc)
            .map(|c| c.command_type);
        let has_cases = next_type.map(|t| contains(&CASE_HEADERS, t)).unwrap_or(false);
        if !has_cases {
            let mut pending = 1;
            while self.frames[frame_index].pc < self.frames[frame_index].commands.len() {
                let pc = self.frames[frame_index].pc;
                let command_type = self.frames[frame_index].commands[pc].command_type;
                self.frames[frame_index].pc += 1;
                if contains(&BRANCH_OPENERS, command_type) {
                    pending += 1;
                } else if command_type == 499 {
                    pending -= 1;
                    if pending == 0 {
                        break;
                    }
                }
            }
            return;
        }
        loop {
            let head_type = self.frames[frame_index]
                .commands
                .get(self.frames[frame_index].pc)
                .map(|c| c.command_type);
            match head_type {
                Some(t) if contains(&CASE_HEADERS, t) => self.skip_one_case(),
                _ => return,
            }
        }
    }

    /// `pc` is at a case header; consumes the header and its body.
    fn skip_one_case(&mut self) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        let header_depth = self.frames[frame_index]
            .commands
            .get(self.frames[frame_index].pc)
            .map(|c| c.branch_depth)
            .unwrap_or(0);
        self.frames[frame_index].pc += 1; // consume the case header
        self.skip_case_body(header_depth);
    }

    /// `pc` is just past a case header; consumes its body.
    fn skip_case_body(&mut self, header_depth: u8) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        loop {
            let Some(command_type) = self.frames[frame_index]
                .commands
                .get(self.frames[frame_index].pc)
                .map(|c| c.command_type)
            else {
                return;
            };
            match command_type {
                499 => {
                    self.frames[frame_index].pc += 1;
                    return;
                }
                t if contains(&CASE_HEADERS, t) => return, // sibling header ends it
                111 | 112 => {
                    self.skip_condition_cluster();
                    // A nested cluster whose last consumed command is the case's
                    // own shared terminator ends the enclosing case too when no
                    // further case header follows.
                    let prev = self.frames[frame_index]
                        .pc
                        .checked_sub(1)
                        .and_then(|i| self.frames[frame_index].commands.get(i));
                    let next_type = self.frames[frame_index]
                        .commands
                        .get(self.frames[frame_index].pc)
                        .map(|c| c.command_type);
                    // Only a terminator at this case's own depth is the
                    // shared one; a deeper 499 closed the nested cluster
                    // and this case body continues after it.
                    if prev.is_some_and(|c| {
                        c.command_type == 499 && c.branch_depth <= header_depth
                    }) && next_type
                        .map(|t| !contains(&CASE_HEADERS, t))
                        .unwrap_or(false)
                    {
                        return;
                    }
                }
                t if contains(&LOOP_OPENERS, t) => self.skip_loop_body(),
                _ => self.frames[frame_index].pc += 1,
            }
        }
    }

    /// `pc` is at a 111/112; consumes it plus its whole case cluster.
    fn skip_condition_cluster(&mut self) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        self.frames[frame_index].pc += 1; // consume the condition
        loop {
            let next_type = self.frames[frame_index]
                .commands
                .get(self.frames[frame_index].pc)
                .map(|c| c.command_type);
            match next_type {
                Some(t) if contains(&CASE_HEADERS, t) => self.skip_one_case(),
                _ => return,
            }
        }
    }

    /// `pc` is at a loop opener; consumes the body to its balancing 498.
    fn skip_loop_body(&mut self) {
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return;
        };
        self.frames[frame_index].pc += 1; // consume the loop opener
        let mut depth = 1;
        while depth > 0 && self.frames[frame_index].pc < self.frames[frame_index].commands.len() {
            let command_type = self.frames[frame_index].commands[self.frames[frame_index].pc]
                .command_type;
            match command_type {
                t if contains(&LOOP_OPENERS, t) => {
                    self.frames[frame_index].pc += 1;
                    depth += 1;
                }
                498 => {
                    self.frames[frame_index].pc += 1;
                    depth -= 1;
                }
                111 | 112 => self.skip_condition_cluster(),
                t if contains(&CASE_HEADERS, t) => self.skip_one_case(),
                _ => self.frames[frame_index].pc += 1,
            }
        }
    }

    // --- choice bodies ------------------------------------------------------

    fn extract_choice_bodies(&mut self) -> ChoiceBodies {
        let mut result = ChoiceBodies::default();
        let Some(frame_index) = self.frames.len().checked_sub(1) else {
            return result;
        };
        let commands = self.frames[frame_index].commands.clone();
        let mut pc = self.frames[frame_index].pc;

        let mut specials: Vec<Vec<EventCommand>> = Vec::new();

        // Cases are demarcated by sibling headers and one 499 closes the
        // whole cluster. Inside a case, 102/111/112 open a nested cluster
        // closed by its own 499 and loops are closed by 498; case headers
        // open nothing. A header or 499 therefore ends the case only at
        // zero depth on both counts.
        while pc < commands.len() && contains(&CASE_HEADERS, commands[pc].command_type) {
            let header = &commands[pc];
            let active_index = if header.command_type == 401 {
                header.params.first().copied()
            } else {
                None
            };
            let is_cancel = header.command_type != 401;
            pc += 1;
            let body_start = pc;
            let mut body_end = commands.len();
            let mut cluster_depth = 0usize;
            let mut loop_depth = 0usize;
            while pc < commands.len() {
                let command_type = commands[pc].command_type;
                if cluster_depth == 0 && loop_depth == 0 {
                    if contains(&CASE_HEADERS, command_type) {
                        body_end = pc;
                        break;
                    }
                    if command_type == 499 {
                        body_end = pc;
                        pc += 1; // consume the cluster terminator
                        break;
                    }
                }
                match command_type {
                    102 | 111 | 112 => cluster_depth += 1,
                    499 => cluster_depth = cluster_depth.saturating_sub(1),
                    t if contains(&LOOP_OPENERS, t) => loop_depth += 1,
                    498 => loop_depth = loop_depth.saturating_sub(1),
                    _ => {}
                }
                pc += 1;
            }
            let segment = commands[body_start..body_end].to_vec();
            if is_cancel {
                specials.push(segment);
            } else if let Some(index) = active_index {
                result.cases.insert(index, segment);
            }
        }
        // Special bodies follow the regular cases in editor order:
        // separate cancel, left key, right key, force-exit.
        let mut special_iter = specials.into_iter();
        if self.pending_choice_cancel_mode == 0 {
            result.cancel = special_iter.next();
        }
        if self.pending_choice_extra & 0x01 != 0 {
            result.left = special_iter.next();
        }
        if self.pending_choice_extra & 0x02 != 0 {
            result.right = special_iter.next();
        }
        if self.pending_choice_extra & 0x04 != 0 {
            result.force_exit = special_iter.next();
        }
        if result.cancel.is_none() {
            result.cancel = special_iter.next();
        }
        result.resumed_from_pc = pc as i32;
        self.frames[frame_index].pc = pc;
        result
    }

    /// Party Graphics (270): params[1] is the member index and, when the
    /// graphics-is-variable flag (bit 8) is set, params[2] references the
    /// walk graphic. Party-init common events loop over members with both
    /// in CSelf slots, so resolve them against the live banks and hand the
    /// host a literal member plus the graphic in strings[0].
    fn resolve_party_command(&mut self, command: &EventCommand) -> EventCommand {
        let mut resolved = command.clone();
        if let Some(member) = resolved.params.get_mut(1) {
            if is_variable_ref(*member) {
                *member = self.var_value(*member);
            }
        }
        let options = resolved.params.first().copied().unwrap_or(0);
        if options & 0x100 != 0 {
            if let Some(raw) = resolved.params.get(2).copied() {
                // A normal variable holds the string-variable index that
                // names the graphic; CSelf and string variables name it
                // directly.
                let key = if (2_000_000..=2_999_999).contains(&raw) {
                    self.var_value(raw)
                } else {
                    decode_string_ref(raw)
                };
                let graphic = self.strings.get(&key).cloned().unwrap_or_default();
                resolved.strings = vec![graphic];
                if let Some(options) = resolved.params.first_mut() {
                    *options &= !0x100;
                }
            }
        }
        resolved
    }

    /// Picture/sound parameters carry variable references (e.g. a picture slot
    /// stored in a system variable); resolve them before presentation.
    fn resolve_command_refs(&mut self, command: &EventCommand) -> EventCommand {
        let params: Vec<i32> = command
            .params
            .iter()
            .enumerate()
            .map(|(i, raw)| {
                // Always resolve variable refs for slots/geometry. File-from-
                // string picture paths are recovered from the original params.
                if is_variable_ref(*raw) && i > 0 {
                    self.var_value(*raw)
                } else {
                    *raw
                }
            })
            .collect();
        EventCommand {
            param_count: command.param_count,
            command_type: command.command_type,
            params,
            branch_depth: command.branch_depth,
            strings: command.strings.clone(),
            route: command.route.clone(),
        }
    }
}

impl Interpreter {
    /// Transfer requested by the running event.
    ///
    /// Stored separately from `execute` so the engine can apply it after the
    /// event ends, matching the Kotlin host's deferred transfer.
    pub fn pending_teleport(&self) -> Option<(i32, i32, i32)> {
        self.pending_teleport
    }
}

/// Leading signed number of a string variable, as a numeric operand.
fn string_to_number(text: &str) -> i32 {
    let trimmed = text.trim_start();
    let mut end = 0;
    for (i, c) in trimmed.char_indices() {
        if c.is_ascii_digit() || (i == 0 && (c == '-' || c == '+')) {
            end = i + c.len_utf8();
        } else {
            break;
        }
    }
    trimmed[..end].parse::<i64>().unwrap_or(0).clamp(i32::MIN as i64, i32::MAX as i64) as i32
}

/// Angle (x10) of the slope from the origin to (x, y); 0 = right, growing
/// clockwise because screen y points down. Normalized to 0..3599.
fn angle_of_slope(x: i32, y: i32) -> i32 {
    let degrees = (y as f64).atan2(x as f64).to_degrees();
    let scaled = (degrees * 10.0).round() as i32;
    ((scaled % 3600) + 3600) % 3600
}

fn sin_x1000(angle_x10: i32) -> i32 {
    ((angle_x10 as f64 * std::f64::consts::PI / 1800.0).sin() * 1000.0).round() as i32
}

fn cos_x1000(angle_x10: i32) -> i32 {
    ((angle_x10 as f64 * std::f64::consts::PI / 1800.0).cos() * 1000.0).round() as i32
}

/// 121 calculation 9: shift left by `by`, or arithmetic right when
/// `by` is negative. Shifts past the word width empty it (sign-filled
/// on the right), matching a 32-bit register.
fn signed_shift(value: i32, by: i32) -> i32 {
    if by >= 32 {
        0
    } else if by <= -32 {
        if value < 0 { -1 } else { 0 }
    } else if by >= 0 {
        value.wrapping_shl(by as u32)
    } else {
        value.wrapping_shr((-by) as u32)
    }
}

/// Floor of the square root; negative inputs read as 0, like the
/// division-by-zero forms.
fn integer_sqrt(value: i32) -> i32 {
    if value <= 0 {
        0
    } else {
        (value as f64).sqrt() as i32
    }
}

#[derive(Debug, Default)]
struct ChoiceBodies {
    cases: HashMap<i32, Vec<EventCommand>>,
    cancel: Option<Vec<EventCommand>>,
    left: Option<Vec<EventCommand>>,
    right: Option<Vec<EventCommand>>,
    force_exit: Option<Vec<EventCommand>>,
    /// Position after the full choices region; -1 while unknown.
    resumed_from_pc: i32,
}

/// Lets the database model read and write the interpreter's variable banks.
struct InterpreterVars<'a> {
    variables: &'a mut Variables,
    strings: &'a mut Strings,
}

impl<'a> database::VariableAccess for InterpreterVars<'a> {
    fn read_number(&self, raw: i32) -> i32 {
        self.variables
            .get(&decode_variable_ref(raw))
            .copied()
            .unwrap_or(0)
    }
    fn write_number(&mut self, raw: i32, value: i32) {
        self.variables.insert(decode_variable_ref(raw), value);
    }
    fn read_string(&self, raw: i32) -> String {
        self.strings
            .get(&decode_string_ref(raw))
            .cloned()
            .unwrap_or_default()
    }
    fn write_string(&mut self, raw: i32, value: String) {
        self.strings.insert(decode_string_ref(raw), value);
    }
}

/// WOLF comparison operator table.
fn try_expand_db_ref(
    chars: &[char],
    start: usize,
    database: &database::Database,
) -> Option<(String, usize)> {
    let mut j = start + 1;
    while j < chars.len() && chars[j].is_ascii_alphabetic() {
        j += 1;
    }
    let name: String = chars[start + 1..j]
        .iter()
        .collect::<String>()
        .to_ascii_lowercase();
    let kind = match name.as_str() {
        "cdb" => database::Kind::Changeable,
        "udb" => database::Kind::User,
        "sdb" => database::Kind::System,
        _ => return None,
    };
    if j >= chars.len() || chars[j] != '[' {
        return None;
    }
    let mut k = j + 1;
    while k < chars.len() && chars[k] != ']' {
        k += 1;
    }
    if k >= chars.len() {
        return None;
    }
    let arg: String = chars[j + 1..k].iter().collect();
    let parts: Vec<&str> = arg.split(':').collect();
    if parts.len() < 2 || parts.len() > 3 {
        return None;
    }
    let bank = database.bank(kind)?;
    let type_idx = parts[0]
        .trim()
        .parse::<usize>()
        .ok()
        .or_else(|| bank.type_index(parts[0].trim()))?;
    let type_state = bank.type_at(type_idx)?;
    let entry_idx = parts[1]
        .trim()
        .parse::<usize>()
        .ok()
        .or_else(|| type_state.entry_index(parts[1].trim()))?;
    let field_key = parts.get(2).map(|s| s.trim()).unwrap_or("0");
    let field_idx = field_key
        .parse::<usize>()
        .ok()
        .or_else(|| type_state.field_index(field_key))?;
    let text = if type_state.is_string_field(field_idx) {
        type_state.read_string(entry_idx, field_idx)
    } else {
        type_state.read_number(entry_idx, field_idx).to_string()
    };
    Some((text, k + 1))
}

pub fn compare(actual: i32, operator_code: i32, expected: i32) -> bool {
    match operator_code {
        0 => actual > expected,
        1 => actual >= expected,
        2 => actual == expected,
        3 => actual <= expected,
        4 => actual < expected,
        5 => actual != expected,
        6 => (actual & expected) != 0,
        _ => false,
    }
}

/// True when InputKey options request blocking until a key is pressed.
fn input_key_waits(command: &EventCommand) -> bool {
    // Byte 0 of the options word is BasicOptions/KeyOptions; bit 7 waits.
    let Some(options) = command.params.get(1).copied() else {
        return true;
    };
    (options & 0x80) != 0
}

/// Assignment operators shared by 121 and 124: 0 =, 1 +=, 2 -=, 3 *=,
/// 4 /=, 5 %=, 6 lower bound, 7 upper bound, 8 absolute, 9 set (the
/// 121 angle form is handled by its caller), 10 sin x1000, 11 cos
/// x1000, 12 square root. Unknown operators keep the plain value;
/// callers that can report them do so before reaching here.
fn apply_assignment(current: i32, value: i32, operator: i32) -> i32 {
    match operator {
        1 => current.wrapping_add(value),
        2 => current.wrapping_sub(value),
        3 => current.wrapping_mul(value),
        4 => {
            if value != 0 {
                current.wrapping_div(value)
            } else {
                0
            }
        }
        5 => {
            if value != 0 {
                current.wrapping_rem(value)
            } else {
                0
            }
        }
        6 => current.max(value),
        7 => current.min(value),
        8 => value.wrapping_abs(),
        10 => sin_x1000(value),
        11 => cos_x1000(value),
        12 => integer_sqrt(value),
        _ => value,
    }
}

/// Polls one 123 command. Byte 1 low nibble is the input kind
/// (0 basic, 1 keyboard, 2 pad, 3 mouse); bit 4 of byte 1 restricts a
/// keyboard/pad poll to the key code in params[2]. Pad codes share the
/// keyboard space here: a pad button has no separate host source.
fn poll_input_key(host: &mut dyn Host, command: &EventCommand) -> i32 {
    let options = command.params.get(1).copied().unwrap_or(0);
    let input_type = (options >> 8) & 0x0F;
    if input_type == 1 || input_type == 2 {
        let specific = if options & 0x1000 != 0 {
            command.params.get(2).copied()
        } else {
            None
        };
        return host.on_keyboard_poll(specific);
    }
    filter_input_key(host.on_key_poll(), command)
}

/// Applies the 123 basic-form key selection: byte 0 low nibble picks the
/// direction set, bits 4/5/6 add confirm/cancel/sub. A zero selection
/// accepts any key (legacy fixtures); keyboard/pad/mouse forms pass the
/// polled key through.
fn filter_input_key(key: i32, command: &EventCommand) -> i32 {
    if key == 0 {
        return 0;
    }
    let options = command.params.get(1).copied().unwrap_or(0);
    let input_type = (options >> 8) & 0x0F;
    if input_type != 0 {
        return key;
    }
    let selection = options & 0x7F;
    if selection == 0 {
        return key;
    }
    let directions: &[i32] = match options & 0x0F {
        1 | 2 => &[2, 4, 6, 8],
        3 => &[8],
        4 => &[2],
        5 => &[4],
        6 => &[6],
        7 => &[8, 2],
        8 => &[4, 6],
        _ => &[],
    };
    if directions.contains(&key)
        || (options & 0x10 != 0 && key == 10)
        || (options & 0x20 != 0 && key == 11)
        || (options & 0x40 != 0 && key == 7)
    {
        key
    } else {
        0
    }
}

/// Extracts the trailing `N` from `NAME{N}.sav`.
fn trailing_save_number(name: &str) -> Option<i32> {
    let stem = name.strip_suffix(".sav")?;
    let digits: String = stem
        .chars()
        .rev()
        .take_while(|c| c.is_ascii_digit())
        .collect::<String>()
        .chars()
        .rev()
        .collect();
    if digits.is_empty() {
        None
    } else {
        digits.parse::<i32>().ok()
    }
}

/// Canonical save-file name for a slot number; slot 0 is the system
/// file, negative slots address nothing.
fn slot_save_name(slot: i32) -> String {
    match slot {
        0 => "Save/System.sav".to_string(),
        1..=999 => format!("Save/SaveData{slot:02}.sav"),
        _ => String::new(),
    }
}

/// True when a 221/222 command loads or saves a whole slot rather than one field.
fn is_full_slot_load(command: &EventCommand) -> bool {
    let p = &command.params;
    let Some(dest) = p.first().copied() else {
        return true;
    };
    let Some(second) = p.get(1).copied() else {
        return true;
    };
    // The field form always carries params[2] (the field) and
    // params[3] (flags); a whole-slot save/load is one or two
    // parameters. Reading a literal slot's field (slot 45 gallery
    // flags) must not turn into a whole-slot load of the dest var.
    if p.len() >= 3 {
        return false;
    }
    // Name-based / field loads used by title scripts: dest+filename string var,
    // or a system-var filename in the 1.6M range.
    if (2_000_000..=2_999_999).contains(&dest) && (3_000_000..=3_999_999).contains(&second) {
        return false;
    }
    if (2_000_000..=2_999_999).contains(&dest) && p.len() >= 3 && p.get(2) == Some(&dest) {
        return false;
    }
    if (1_600_000..=1_699_999).contains(&second) || (1_600_000..=1_699_999).contains(&dest) {
        return false;
    }
    if p.len() >= 3 && second >= 1_000_000 {
        return false;
    }
    true
}

/// Pure walk: pc of the first command after the case body at `header_pc`.
fn case_body_end(commands: &[EventCommand], header_pc: usize) -> usize {
    let mut pc = header_pc + 1;
    while pc < commands.len() {
        let command_type = commands[pc].command_type;
        if command_type == 499 {
            return pc + 1;
        }
        if contains(&CASE_HEADERS, command_type) {
            return pc;
        }
        if command_type == 111 || command_type == 112 {
            pc = condition_cluster_end(commands, pc);
        } else if is_loop_opener(&commands[pc]) {
            pc = loop_body_end(commands, pc);
        } else {
            pc += 1;
        }
    }
    pc
}

/// Pure walk: pc after a 111/112 and its whole case cluster.
fn condition_cluster_end(commands: &[EventCommand], cond_pc: usize) -> usize {
    let mut pc = cond_pc + 1;
    while pc < commands.len() {
        if !contains(&CASE_HEADERS, commands[pc].command_type) {
            return pc;
        }
        pc = case_body_end(commands, pc);
    }
    pc
}

/// Pure walk: pc after an open loop body (to its balancing 498).
fn loop_body_end(commands: &[EventCommand], loop_pc: usize) -> usize {
    let mut pc = loop_pc + 1;
    let mut depth = 1;
    while pc < commands.len() && depth > 0 {
        let command_type = commands[pc].command_type;
        if is_loop_opener(&commands[pc]) {
            depth += 1;
            pc += 1;
        } else if command_type == 498 {
            depth -= 1;
            pc += 1;
        } else if command_type == 111 || command_type == 112 {
            pc = condition_cluster_end(commands, pc);
        } else if contains(&CASE_HEADERS, command_type) {
            pc = case_body_end(commands, pc);
        } else {
            pc += 1;
        }
    }
    pc
}

/// Pure walk: skip remaining sibling cases after `after_body_pc`.
fn branch_end_after(commands: &[EventCommand], after_body_pc: usize) -> usize {
    let mut pc = after_body_pc;
    while pc < commands.len() {
        if !contains(&CASE_HEADERS, commands[pc].command_type) {
            return pc;
        }
        pc = case_body_end(commands, pc);
    }
    pc
}

/// Milliseconds since the process started, matching the Kotlin clock source.
fn now_ms() -> u64 {
    use std::sync::OnceLock;
    use std::time::Instant;
    static START: OnceLock<Instant> = OnceLock::new();
    let start = START.get_or_init(Instant::now);
    start.elapsed().as_millis() as u64
}

#[cfg(test)]
mod choice_extraction_tests {
    use super::*;

    struct NullHost;
    impl Host for NullHost {}

    fn cmd(command_type: i32, params: &[i32], strings: &[&str]) -> EventCommand {
        EventCommand {
            param_count: params.len() as u8 + 1,
            command_type,
            params: params.to_vec(),
            branch_depth: 0,
            strings: strings.iter().map(|s| s.to_string()).collect(),
            route: None,
        }
    }

    /// Real editor shape (sample TitleMap/Chest): cases are demarcated by
    /// sibling 401 headers and the whole choice cluster is closed by one
    /// 499. The first case contains a nested condition cluster (111 with
    /// its own 401 cases and 499) and a loop (179 .. 498), with more case
    /// commands after both.
    fn commands() -> Vec<EventCommand> {
        vec![
            cmd(121, &[3, 10, 0], &[]), // v3 = 10
            cmd(102, &[], &["A", "B"]),
            cmd(401, &[2], &[]), // case A
            cmd(111, &[2, 3, 10, 2, 3, 0, 2], &[]), // if v3 == 10 / else-if v3 == 0
            cmd(401, &[1], &[]),
            cmd(121, &[10, 1, 0], &[]), // v10 = 1
            cmd(401, &[2], &[]),
            cmd(121, &[10, 2, 0], &[]), // v10 = 2
            cmd(499, &[], &[]),         // nested cluster end
            cmd(179, &[2], &[]),        // loop twice
            cmd(121, &[11, 1, 0, 0x100], &[]), // v11 += 1
            cmd(498, &[], &[]),         // loop end
            cmd(121, &[12, 7, 0], &[]), // v12 = 7, still in case A
            cmd(401, &[3], &[]),        // case B
            cmd(121, &[12, 99, 0], &[]), // v12 = 99
            cmd(499, &[], &[]),         // choice cluster end
            cmd(121, &[13, 5, 0], &[]), // v13 = 5, after the choice
        ]
    }

    #[test]
    fn choice_case_with_nested_condition_and_loop_executes_and_resumes() {
        let mut host = NullHost;

        let mut i = Interpreter::new(60);
        i.start(commands());
        i.tick_default(&mut host);
        assert!(matches!(i.blocking(), Some(Blocking::Choices(_))));
        i.choose(0);
        i.tick_default(&mut host);
        assert_eq!(i.variables.get(&10), Some(&1), "nested condition body");
        assert_eq!(i.variables.get(&11), Some(&2), "loop body ran twice");
        assert_eq!(i.variables.get(&12), Some(&7), "case A tail, not case B");
        assert_eq!(i.variables.get(&13), Some(&5), "resumed after choice");
        assert!(i.is_finished());

        // The sibling case after the nested bodies must be segmented too.
        let mut i = Interpreter::new(60);
        i.start(commands());
        i.tick_default(&mut host);
        i.choose(1);
        i.tick_default(&mut host);
        assert_eq!(i.variables.get(&10), None, "case A did not run");
        assert_eq!(i.variables.get(&12), Some(&99), "case B body");
        assert_eq!(i.variables.get(&13), Some(&5), "resumed after choice");
        assert!(i.is_finished());
    }
}
