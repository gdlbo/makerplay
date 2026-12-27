//! Move-route playback shared by the hero, map events and party followers.
//!
//! Step codes follow the editor's character-action groups: 0-7 move,
//! 8-15 face (same order), 16 random, 17-18 toward/away from the hero,
//! 19-20 forward/backward, 21 jump, 22-23 rotate, 24 random turn,
//! 25 random face, 26-27 face toward/away, 28 variable, 29-31 speed
//! and frequencies, 32-43 option toggles, 44 graphic, 45 opacity,
//! 46 sound, 47 wait, 48-49 step size, 50-52/56-57 pattern columns,
//! 53 approach an event, 54 approach a position, 55 variable add,
//! 58 height offset, 59-61 auto-move pathfinding to a tile (short /
//! short avoiding characters / deep avoiding characters; the sample
//! game's "Auto Move [Smart]" goblin route is step 60), 62 jump to a
//! tile and 159-161 the same pathfinding as a single step. Steps
//! outside that set have no model yet: playback skips them but
//! reports each one to the host, like an unhandled opcode, instead
//! of dropping it silently.

pub use crate::wolfformat::gamedat::SpeedTable;
use crate::wolfformat::event_command::{MoveRoute, RouteStep};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RouteTarget {
    /// Current-event target used by a runner with no map-event context.
    NoTarget,
    Hero,
    MapEvent(i32),
    Follower(u8),
}

pub fn resolve_target(raw: i32, current_event: Option<i32>) -> Result<RouteTarget, String> {
    match raw {
        -2 => Ok(RouteTarget::Hero),
        -1 => Ok(current_event.map(RouteTarget::MapEvent).unwrap_or(RouteTarget::NoTarget)),
        -7..=-3 => Ok(RouteTarget::Follower((-raw - 3) as u8)),
        0..=i32::MAX => Ok(RouteTarget::MapEvent(raw)),
        _ => Err(format!("unsupported move-route target {raw}")),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Direction {
    Down,
    Left,
    Right,
    Up,
    DownLeft,
    DownRight,
    UpLeft,
    UpRight,
}

impl Direction {
    pub fn from_row(row: u32) -> Self {
        match row {
            1 => Self::Left,
            2 => Self::Right,
            3 => Self::Up,
            _ => Self::Down,
        }
    }

    /// Facing from a sheet cell: rows 0..=3 are the cardinal block, the
    /// diagonal block repeats the row order down-left, down-right,
    /// up-left, up-right (the sample's 6-column sheets).
    pub fn from_sheet(row: u32, diagonal: bool) -> Self {
        match (diagonal, row) {
            (true, 0) => Self::DownLeft,
            (true, 1) => Self::DownRight,
            (true, 2) => Self::UpLeft,
            (true, _) => Self::UpRight,
            (false, row) => Self::from_row(row),
        }
    }

    pub fn from_numpad(key: i32) -> Option<Self> {
        Some(match key {
            1 => Self::DownLeft,
            2 => Self::Down,
            3 => Self::DownRight,
            4 => Self::Left,
            6 => Self::Right,
            7 => Self::UpLeft,
            8 => Self::Up,
            9 => Self::UpRight,
            _ => return None,
        })
    }

    pub fn from_delta(dx: i32, dy: i32) -> Option<Self> {
        Some(match (dx.signum(), dy.signum()) {
            (-1, 1) => Self::DownLeft,
            (0, 1) => Self::Down,
            (1, 1) => Self::DownRight,
            (-1, 0) => Self::Left,
            (1, 0) => Self::Right,
            (-1, -1) => Self::UpLeft,
            (0, -1) => Self::Up,
            (1, -1) => Self::UpRight,
            _ => return None,
        })
    }

    /// Row within its sheet block: cardinal down/left/right/up, diagonal
    /// down-left/down-right/up-left/up-right.
    pub fn row(self) -> u32 {
        match self {
            Self::Down | Self::DownLeft => 0,
            Self::Left | Self::DownRight => 1,
            Self::Right | Self::UpLeft => 2,
            Self::Up | Self::UpRight => 3,
        }
    }

    pub fn is_diagonal(self) -> bool {
        matches!(
            self,
            Self::DownLeft | Self::DownRight | Self::UpLeft | Self::UpRight
        )
    }

    pub fn numpad(self) -> i32 {
        match self {
            Self::DownLeft => 1,
            Self::Down => 2,
            Self::DownRight => 3,
            Self::Left => 4,
            Self::Right => 6,
            Self::UpLeft => 7,
            Self::Up => 8,
            Self::UpRight => 9,
        }
    }

    pub fn delta(self) -> (i32, i32) {
        match self {
            Self::Down => (0, 1),
            Self::Left => (-1, 0),
            Self::Right => (1, 0),
            Self::Up => (0, -1),
            Self::DownLeft => (-1, 1),
            Self::DownRight => (1, 1),
            Self::UpLeft => (-1, -1),
            Self::UpRight => (1, -1),
        }
    }

    pub fn opposite(self) -> Self {
        match self {
            Self::Down => Self::Up,
            Self::Up => Self::Down,
            Self::Left => Self::Right,
            Self::Right => Self::Left,
            Self::DownLeft => Self::UpRight,
            Self::UpRight => Self::DownLeft,
            Self::DownRight => Self::UpLeft,
            Self::UpLeft => Self::DownRight,
        }
    }

    /// Horizontal and vertical parts of a diagonal, in that order.
    fn components(self) -> Option<(Self, Self)> {
        match self {
            Self::DownLeft => Some((Self::Left, Self::Down)),
            Self::DownRight => Some((Self::Right, Self::Down)),
            Self::UpLeft => Some((Self::Left, Self::Up)),
            Self::UpRight => Some((Self::Right, Self::Up)),
            _ => None,
        }
    }

    /// Facing a step toward `self` leaves a character facing `current`.
    /// 8-direction sheets keep the diagonal; 4-direction sheets resolve
    /// it to the vertical part, or the horizontal part when `current`
    /// faces against it.
    pub fn resolve_step_facing(self, current: Self, diagonal_sprites: bool) -> Self {
        if diagonal_sprites {
            return self;
        }
        match self.components() {
            Some((horizontal, vertical)) => {
                if current == horizontal.opposite() {
                    horizontal
                } else {
                    vertical
                }
            }
            None => self,
        }
    }

    fn rotate_right(self) -> Self {
        match self {
            Self::Up => Self::Right,
            Self::Right => Self::Down,
            Self::Down => Self::Left,
            Self::Left => Self::Up,
            Self::UpRight => Self::DownRight,
            Self::DownRight => Self::DownLeft,
            Self::DownLeft => Self::UpLeft,
            Self::UpLeft => Self::UpRight,
        }
    }

    fn rotate_left(self) -> Self {
        self.rotate_right().opposite()
    }
}

/// One character's route-visible state. Positions are map pixels.
#[derive(Debug, Clone)]
pub struct ActorState {
    pub pixel_x: f32,
    pub pixel_y: f32,
    pub facing: Direction,
    pub opacity: i32,
    pub graphic_entry: Option<i32>,
    pub graphic_file: Option<String>,
    pub pattern_column: Option<i32>,
    pub base_pattern_column: i32,
    pub idle_animation: bool,
    pub move_animation: bool,
    pub fixed_direction: bool,
    pub slip_through: bool,
    pub above_hero: bool,
    pub square_hitbox: bool,
    pub half_tile_movement: bool,
    pub move_speed_setting: i32,
    pub move_frequency: i32,
    pub animation_frequency: i32,
    pub moving: bool,
    /// Pixels above the ground (jump arc).
    pub height_px: f32,
    /// Standing height offset in pixels (character effect 6, route
    /// step 58); adds to the jump arc instead of replacing it.
    pub height_offset_px: f32,
    /// Forced sprite pattern column (character effect 5), 0-based.
    pub forced_cell: Option<i32>,
    /// Character effect 8: walk cycle runs even while standing.
    pub force_walk_animation: bool,
    /// Character effect 10: stepping animates the walk cycle.
    pub step_animation: bool,
    pub walk_frames: u64,
    pub route: Option<RoutePlayback>,
}

impl ActorState {
    pub fn new(pixel_x: f32, pixel_y: f32, base_pattern_column: i32, speed: i32) -> Self {
        Self {
            pixel_x,
            pixel_y,
            facing: Direction::Down,
            opacity: 255,
            graphic_entry: None,
            graphic_file: None,
            pattern_column: None,
            base_pattern_column,
            idle_animation: false,
            move_animation: true,
            fixed_direction: false,
            slip_through: false,
            above_hero: false,
            square_hitbox: false,
            half_tile_movement: false,
            move_speed_setting: speed,
            move_frequency: 0,
            animation_frequency: 3,
            moving: false,
            height_px: 0.0,
            height_offset_px: 0.0,
            forced_cell: None,
            force_walk_animation: false,
            step_animation: true,
            walk_frames: 0,
            route: None,
        }
    }

    /// Height the sprite draws at: jump arc plus standing offset.
    pub fn draw_height_px(&self) -> i32 {
        (self.height_px + self.height_offset_px).round() as i32
    }

    pub fn tile(&self, tile_size: i32) -> (i32, i32) {
        let tile = tile_size.max(1) as f32;
        (
            (self.pixel_x / tile).floor() as i32,
            (self.pixel_y / tile).floor() as i32,
        )
    }

    /// Pattern column to draw, honouring idle/move animation switches.
    /// A diagonal facing on an 8-direction sheet draws from the block
    /// right of the cardinal one, one pattern set over.
    pub fn draw_column(&self, chara_patterns: i32, chara_directions: i32) -> u32 {
        if let Some(cell) = self.forced_cell {
            let column = cell.max(0) as u32;
            return if self.facing.is_diagonal() && chara_directions == 8 {
                column + if chara_patterns == 5 { 5 } else { 3 }
            } else {
                column
            };
        }
        let animated = (self.moving && self.move_animation && self.step_animation)
            || (!self.moving && (self.idle_animation || self.force_walk_animation));
        let column = if animated {
            walk_column(chara_patterns, self.walk_frames)
        } else {
            self.pattern_column
                .unwrap_or(self.base_pattern_column)
                .max(0) as u32
        };
        if self.facing.is_diagonal() && chara_directions == 8 {
            column + if chara_patterns == 5 { 5 } else { 3 }
        } else {
            column
        }
    }
}

pub fn stand_column(chara_patterns: i32) -> i32 {
    if chara_patterns == 5 { 2 } else { 1 }
}

pub fn walk_column(chara_patterns: i32, walk_frames: u64) -> u32 {
    if chara_patterns == 5 {
        [2, 1, 0, 1, 2, 3, 4, 3][((walk_frames / 6) % 8) as usize]
    } else {
        [1, 0, 1, 2][((walk_frames / 6) % 4) as usize]
    }
}

/// Pause at rest before an autonomous step, by move-frequency setting
/// (0..=6, 3 standard): the page moves once its idle count passes
/// `20 * frequency^2` frames at 60 fps, so 0 moves every frame.
pub fn pause_frames(frequency: i32, fps: i32) -> i32 {
    let frequency = frequency.clamp(0, 6);
    20 * frequency * frequency * fps.max(1) / 60
}

#[derive(Debug, Clone)]
pub struct RoutePlayback {
    pub steps: Vec<RouteStep>,
    pub skip_impossible: bool,
    pub repeat: bool,
    pub command_route: bool,
    pub wait_until_done: bool,
    pub pause_after_step_frames: i32,
    pub move_speed: f32,
    /// Table the speed stage resolves through (hero or event).
    pub speed_table: SpeedTable,
    pub half_tile_movement: bool,
    /// Map event that issued the route, for self-variable steps.
    pub calling_event: Option<i32>,
    pub calling_map: Option<String>,
    index: usize,
    wait_frames: i32,
    remaining_px: f32,
    dir_x: i32,
    dir_y: i32,
    blocked_frames: i32,
    jump: Option<JumpState>,
    /// Remaining auto-move directions (steps 59-61, 159-161), consumed
    /// one tile step at a time without advancing the step index past
    /// the pathfinding step until the queue drains.
    path: std::collections::VecDeque<(i32, i32)>,
    path_goal: Option<(i32, i32)>,
}

#[derive(Debug, Clone, Copy)]
struct JumpState {
    from_x: f32,
    from_y: f32,
    to_x: f32,
    to_y: f32,
    frame: u32,
    frames: u32,
    peak_px: f32,
}

impl RoutePlayback {
    pub fn command(route: &MoveRoute, calling_event: Option<i32>, speed_setting: i32, speed_table: SpeedTable) -> Self {
        Self {
            steps: route.steps.clone(),
            skip_impossible: route.route_options_raw & 0b010 != 0
                || route.route_options_raw & 0b100 != 0,
            repeat: route.route_options_raw & 0b001 != 0,
            command_route: true,
            wait_until_done: route.route_options_raw & 0b100 != 0,
            pause_after_step_frames: 0,
            move_speed: speed_table.px(speed_setting),
            speed_table,
            half_tile_movement: false,
            calling_event,
            calling_map: None,
            index: 0,
            wait_frames: 0,
            remaining_px: 0.0,
            dir_x: 0,
            dir_y: 0,
            blocked_frames: 0,
            jump: None,
            path: std::collections::VecDeque::new(),
            path_goal: None,
        }
    }

    pub fn page(route: &MoveRoute, pause_after_step_frames: i32, speed_table: SpeedTable) -> Self {
        Self {
            steps: route.steps.clone(),
            skip_impossible: route.route_options_raw & 0b010 != 0,
            repeat: route.route_options_raw & 0b001 != 0,
            command_route: false,
            wait_until_done: false,
            pause_after_step_frames,
            move_speed: speed_table.px(i32::from(route.move_speed)),
            speed_table,
            half_tile_movement: route.behavior_options_raw & 0b100_0000 != 0,
            calling_event: None,
            calling_map: None,
            index: 0,
            wait_frames: 0,
            remaining_px: 0.0,
            dir_x: 0,
            dir_y: 0,
            blocked_frames: 0,
            jump: None,
            path: std::collections::VecDeque::new(),
            path_goal: None,
        }
    }

    pub fn single_step(step_type: u8, speed_setting: i32, half_tile_movement: bool, speed_table: SpeedTable) -> Self {
        Self {
            steps: vec![RouteStep {
                step_type,
                args_u4: Vec::new(),
                args_u1: Vec::new(),
            }],
            skip_impossible: true,
            repeat: false,
            command_route: false,
            wait_until_done: false,
            pause_after_step_frames: 0,
            move_speed: speed_table.px(speed_setting),
            speed_table,
            half_tile_movement,
            calling_event: None,
            calling_map: None,
            index: 0,
            wait_frames: 0,
            remaining_px: 0.0,
            dir_x: 0,
            dir_y: 0,
            blocked_frames: 0,
            jump: None,
            path: std::collections::VecDeque::new(),
            path_goal: None,
        }
    }
}


/// Host-side effects a route step cannot apply to the actor alone.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RouteEffect {
    /// A step type with no playback model; skipped, host logs it once.
    UnknownStep { step_type: u8, args: Vec<i32> },
    Graphic { target: RouteTarget, entry: i32 },
    Sound { entry: i32 },
    Variable {
        raw_destination: i32,
        value: i32,
        calling_event: Option<i32>,
        calling_map: Option<String>,
    },
    /// Step 55: destination += value (wrapping). The destination may
    /// name a variable, Sys34 (the actor's Y/height offset) or an
    /// actor-property reference; the host resolves which.
    VariableAdd {
        raw_destination: i32,
        value: i32,
        target: RouteTarget,
        calling_event: Option<i32>,
        calling_map: Option<String>,
    },
}

/// World queries route playback needs for one frame.
pub trait RouteWorld {
    fn tile_size(&self) -> i32;
    fn map_size(&self) -> (i32, i32);
    fn fps(&self) -> i32;
    fn chara_patterns(&self) -> i32;
    /// Character directions in the chip image: 4 or 8.
    fn chara_directions(&self) -> i32 { 4 }
    /// Movement directions the game allows: 4 or 8. Auto-move only
    /// plans diagonal steps in an 8-direction game.
    fn move_directions(&self) -> i32 { 4 }
    fn hero_tile(&self) -> (i32, i32);
    fn event_tile(&self, event_id: i32) -> Option<(i32, i32)>;
    fn walkable(&self, tile_x: i32, tile_y: i32, dir_x: i32, dir_y: i32) -> bool;
    fn occupied(&self, tile_x: i32, tile_y: i32, self_target: RouteTarget) -> bool;
    /// Whether a solid 1x1-hitbox character holds the half row above its
    /// feet at the destination half-tile position `(half_x, half_y)`:
    /// its feet sit one half unit below the destination, within one
    /// half unit sideways.
    fn square_occupied(&self, _half_x: i32, _half_y: i32, _self_target: RouteTarget) -> bool {
        false
    }
    fn resolve_value(&mut self, raw: i32) -> i32;
    fn random_direction(&mut self) -> Direction;
}

fn turn(actor: &mut ActorState, direction: Direction, diagonal_sprites: bool) {
    if !actor.fixed_direction {
        actor.facing = direction.resolve_step_facing(actor.facing, diagonal_sprites);
    }
}

fn toward(actor: &ActorState, tile_size: i32, target: (i32, i32), flee: bool) -> Direction {
    let (x, y) = actor.tile(tile_size);
    let dx = target.0 - x;
    let dy = target.1 - y;
    let direction = if dx == 0 && dy == 0 {
        actor.facing
    } else if dx.abs() >= dy.abs() && dx != 0 {
        if dx > 0 { Direction::Right } else { Direction::Left }
    } else if dy > 0 {
        Direction::Down
    } else {
        Direction::Up
    };
    if flee { direction.opposite() } else { direction }
}

fn start_tile_step(
    actor: &mut ActorState,
    route: &mut RoutePlayback,
    tile_size: i32,
    dir_x: i32,
    dir_y: i32,
    diagonal_sprites: bool,
) {
    if dir_x == 0 && dir_y == 0 {
        route.index += 1;
        return;
    }
    if !actor.fixed_direction {
        if let Some(direction) = Direction::from_delta(dir_x, dir_y) {
            actor.facing = direction.resolve_step_facing(actor.facing, diagonal_sprites);
        }
    }
    route.dir_x = dir_x;
    route.dir_y = dir_y;
    route.blocked_frames = 0;
    route.remaining_px = tile_size.max(1) as f32
        * if route.half_tile_movement { 0.5 } else { 1.0 };
}

fn finish_step(actor: &mut ActorState, route: &mut RoutePlayback) {
    if route.index >= route.steps.len() && route.path.is_empty() {
        if route.repeat && !route.steps.is_empty() {
            route.index = 0;
        } else {
            actor.route = None;
            return;
        }
    }
    if route.pause_after_step_frames > 0 {
        route.wait_frames = route.pause_after_step_frames;
    }
}

fn try_move(
    actor: &mut ActorState,
    world: &dyn RouteWorld,
    self_target: RouteTarget,
    dir_x: i32,
    dir_y: i32,
    distance: f32,
) -> f32 {
    if distance <= 0.0 || (dir_x == 0 && dir_y == 0) {
        return 0.0;
    }
    let tile = world.tile_size().max(1) as f32;
    let target_x = actor.pixel_x + dir_x as f32 * distance;
    let target_y = actor.pixel_y + dir_y as f32 * distance;
    let dest_x = if dir_x > 0 {
        ((target_x + tile - 0.01) / tile).floor() as i32
    } else if dir_x < 0 {
        (target_x / tile).floor() as i32
    } else {
        (actor.pixel_x / tile).floor() as i32
    };
    let dest_y = if dir_y > 0 {
        ((target_y + tile - 0.01) / tile).floor() as i32
    } else if dir_y < 0 {
        (target_y / tile).floor() as i32
    } else {
        (actor.pixel_y / tile).floor() as i32
    };
    let (current_x, current_y) = actor.tile(world.tile_size());
    if !actor.slip_through && (dest_x != current_x || dest_y != current_y) {
        let terrain_ok = if dir_x != 0 && dir_y != 0 {
            world.walkable(dest_x, dest_y, dir_x, 0)
                && world.walkable(dest_x, dest_y, 0, dir_y)
                && world.walkable(dest_x, current_y, dir_x, 0)
                && world.walkable(current_x, dest_y, 0, dir_y)
        } else {
            world.walkable(dest_x, dest_y, dir_x, dir_y)
        };
        if !terrain_ok || world.occupied(dest_x, dest_y, self_target) {
            return 0.0;
        }
        // A 1x1 hitbox also holds the half row above its feet, which a
        // half-tile step can land on even though its tile is free.
        let half = tile / 2.0;
        if world.square_occupied(
            (target_x / half).round() as i32,
            (target_y / half).round() as i32,
            self_target,
        ) {
            return 0.0;
        }
    }
    let (map_w, map_h) = world.map_size();
    actor.pixel_x = target_x.clamp(0.0, ((map_w - 1).max(0) as f32 * tile).max(0.0));
    actor.pixel_y = target_y.clamp(0.0, ((map_h - 1).max(0) as f32 * tile).max(0.0));
    actor.moving = true;
    actor.walk_frames = actor
        .walk_frames
        .wrapping_add(actor.animation_frequency.max(0) as u64);
    distance
}

/// Advances an in-progress tile step by one frame. A step that starts
/// this frame also moves this frame, so consecutive steps have no
/// idle frame between them at the tile boundary.
fn advance_movement(
    actor: &mut ActorState,
    mut route: RoutePlayback,
    target: RouteTarget,
    world: &mut dyn RouteWorld,
) {
    let diagonal = route.dir_x != 0 && route.dir_y != 0;
    let per_axis = route.move_speed * if diagonal { 0.7071 } else { 1.0 };
    let distance = per_axis.min(route.remaining_px);
    let before = (actor.pixel_x, actor.pixel_y);
    let mut moved = try_move(actor, world, target, route.dir_x, route.dir_y, distance);
    if moved <= 0.001 && route.dir_x != 0 && route.dir_y != 0 {
        // Blocked diagonal slides along the wall.
        for (sx, sy) in [(route.dir_x, 0), (0, route.dir_y)] {
            moved = try_move(actor, world, target, sx, sy, distance);
            if moved > 0.001 {
                if !actor.fixed_direction {
                    if let Some(direction) = Direction::from_delta(sx, sy) {
                        actor.facing = direction;
                    }
                }
                break;
            }
        }
    }
    if moved <= 0.001 {
        route.blocked_frames += 1;
        let give_up_after = if route.skip_impossible {
            2
        } else if route.command_route {
            world.fps().max(1) * 3
        } else {
            world.fps().max(1) * 10
        };
        if route.blocked_frames > give_up_after {
            route.blocked_frames = 0;
            route.remaining_px = 0.0;
            route.path.clear();
            route.path_goal = None;
            route.index += 1;
            finish_step(actor, &mut route);
            if route.index < route.steps.len() || route.repeat || !route.path.is_empty() {
                actor.route = Some(route);
            }
            return;
        }
    } else {
        route.blocked_frames = 0;
        actor.moving = true;
        route.remaining_px -= (actor.pixel_x - before.0)
            .abs()
            .max((actor.pixel_y - before.1).abs());
        if route.remaining_px <= 0.001 {
            route.remaining_px = 0.0;
            route.index += 1;
            finish_step(actor, &mut route);
            if route.index < route.steps.len() || route.repeat || !route.path.is_empty() {
                actor.route = Some(route);
            }
            return;
        }
    }
    actor.route = Some(route);
}

/// Whether the actor already stands on the goal tile, in half-tile
/// coordinates so a half-step landing beside the goal still counts.
/// Consuming a plan passes `exact`, so it does not stop half a tile
/// short of the goal tile.
fn at_path_goal(actor: &ActorState, tile_size: i32, goal: (i32, i32), exact: bool) -> bool {
    let half = (tile_size.max(1) as f32) / 2.0;
    let half_x = (actor.pixel_x / half).round() as i32;
    let half_y = (actor.pixel_y / half).round() as i32;
    let tolerance = if exact { 0 } else { 1 };
    (half_x - goal.0 * 2).abs() <= tolerance && (half_y - goal.1 * 2).abs() <= tolerance
}

/// Breadth-first auto-move plan from the actor's tile to `goal`.
/// `avoid_characters` treats occupied tiles as walls (the goal tile
/// itself stays enterable, so approaching a character still works);
/// a slip-through actor ignores terrain and characters alike.
/// `deep` searches the whole map, the short form gives up after a
/// bounded number of expansions so a sealed goal costs one frame of
/// local search, not a full-map scan every route repeat.
fn find_path(
    actor: &ActorState,
    world: &dyn RouteWorld,
    target: RouteTarget,
    goal: (i32, i32),
    avoid_characters: bool,
    deep: bool,
) -> Vec<(i32, i32)> {
    let tile_size = world.tile_size();
    if at_path_goal(actor, tile_size, goal, false) {
        return Vec::new();
    }
    let (map_w, map_h) = world.map_size();
    if goal.0 < 0 || goal.1 < 0 || goal.0 >= map_w || goal.1 >= map_h {
        return Vec::new();
    }
    let start = actor.tile(tile_size);
    let diagonal = world.move_directions() == 8;
    let mut dirs: Vec<(i32, i32)> = vec![(0, 1), (-1, 0), (1, 0), (0, -1)];
    if diagonal {
        dirs.extend([(-1, 1), (1, 1), (-1, -1), (1, -1)]);
    }
    // Prefer continuing toward the goal so equal-length plans read
    // as a walk, not a staircase around the start tile.
    dirs.sort_by_key(|(dx, dy)| {
        -((goal.0 - start.0).signum() * dx + (goal.1 - start.1).signum() * dy)
    });
    let budget = if deep {
        (map_w.max(1) * map_h.max(1)) as usize
    } else {
        512
    };
    let mut came_from: std::collections::HashMap<(i32, i32), ((i32, i32), (i32, i32))> =
        std::collections::HashMap::new();
    let mut queue = std::collections::VecDeque::from([start]);
    let mut visited = std::collections::HashSet::from([start]);
    let mut expansions = 0usize;
    while let Some(current) = queue.pop_front() {
        if current == goal {
            break;
        }
        expansions += 1;
        if expansions > budget {
            return Vec::new();
        }
        for (dx, dy) in &dirs {
            let next = (current.0 + dx, current.1 + dy);
            if next.0 < 0 || next.1 < 0 || next.0 >= map_w || next.1 >= map_h {
                continue;
            }
            if visited.contains(&next) {
                continue;
            }
            if !actor.slip_through {
                let terrain_ok = if *dx != 0 && *dy != 0 {
                    world.walkable(next.0, next.1, *dx, 0)
                        && world.walkable(next.0, next.1, 0, *dy)
                        && world.walkable(next.0, current.1, *dx, 0)
                        && world.walkable(current.0, next.1, 0, *dy)
                } else {
                    world.walkable(next.0, next.1, *dx, *dy)
                };
                if !terrain_ok {
                    continue;
                }
                if avoid_characters
                    && next != goal
                    && world.occupied(next.0, next.1, target)
                {
                    continue;
                }
            }
            visited.insert(next);
            came_from.insert(next, (current, (*dx, *dy)));
            queue.push_back(next);
        }
    }
    if !came_from.contains_key(&goal) {
        return Vec::new();
    }
    let mut plan = Vec::new();
    let mut current = goal;
    while current != start {
        let (previous, dir) = came_from[&current];
        plan.push(dir);
        current = previous;
    }
    plan.reverse();
    plan
}

/// Advances one actor's route by one frame, returning host effects.
pub fn tick_actor(
    actor: &mut ActorState,
    target: RouteTarget,
    world: &mut dyn RouteWorld,
) -> Vec<RouteEffect> {
    let mut effects = Vec::new();
    actor.moving = false;
    let Some(mut route) = actor.route.take() else {
        return effects;
    };
    if route.wait_frames > 0 {
        route.wait_frames -= 1;
        actor.route = Some(route);
        return effects;
    }
    if let Some(mut jump) = route.jump {
        jump.frame += 1;
        let t = (jump.frame as f32 / jump.frames.max(1) as f32).min(1.0);
        actor.pixel_x = jump.from_x + (jump.to_x - jump.from_x) * t;
        actor.pixel_y = jump.from_y + (jump.to_y - jump.from_y) * t;
        actor.height_px = 4.0 * jump.peak_px * t * (1.0 - t);
        actor.moving = true;
        if jump.frame >= jump.frames {
            actor.pixel_x = jump.to_x;
            actor.pixel_y = jump.to_y;
            actor.height_px = 0.0;
            route.jump = None;
            route.index += 1;
            actor.route = Some(route);
            let mut route = actor.route.take().unwrap();
            finish_step(actor, &mut route);
            if actor.route.is_none() && (route.index < route.steps.len() || route.repeat) {
                actor.route = Some(route);
            }
            return effects;
        }
        route.jump = Some(jump);
        actor.route = Some(route);
        return effects;
    }
    if route.remaining_px > 0.0 {
        advance_movement(actor, route, target, world);
        return effects;
    }

    let tile_size = world.tile_size();
    let diagonal_sprites = world.chara_directions() == 8;
    let mut guard = 0;
    while (route.index < route.steps.len() || !route.path.is_empty()) && guard < 256 {
        guard += 1;
        if !route.path.is_empty() {
            if route.path_goal.is_some_and(|goal| at_path_goal(actor, tile_size, goal, true)) {
                route.path.clear();
                route.path_goal = None;
                continue;
            }
            let (dx, dy) = route.path.pop_front().unwrap();
            if route.path.is_empty() {
                route.path_goal = None;
            }
            start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
            if route.remaining_px > 0.0 {
                advance_movement(actor, route, target, world);
                return effects;
            }
            continue;
        }
        let step = route.steps[route.index].clone();
        let raw_arg = |index: usize| step.args_u4.get(index).copied().unwrap_or(0);
        let arg = |world: &mut dyn RouteWorld, index: usize| {
            let raw = raw_arg(index);
            if raw >= 1_000_000 { world.resolve_value(raw) } else { raw }
        };
        match step.step_type {
            0 => start_tile_step(actor, &mut route, tile_size, 0, 1, diagonal_sprites),
            1 => start_tile_step(actor, &mut route, tile_size, -1, 0, diagonal_sprites),
            2 => start_tile_step(actor, &mut route, tile_size, 1, 0, diagonal_sprites),
            3 => start_tile_step(actor, &mut route, tile_size, 0, -1, diagonal_sprites),
            4 => start_tile_step(actor, &mut route, tile_size, -1, 1, diagonal_sprites),
            5 => start_tile_step(actor, &mut route, tile_size, 1, 1, diagonal_sprites),
            6 => start_tile_step(actor, &mut route, tile_size, -1, -1, diagonal_sprites),
            7 => start_tile_step(actor, &mut route, tile_size, 1, -1, diagonal_sprites),
            8 => { turn(actor, Direction::Down, diagonal_sprites); route.index += 1; }
            9 => { turn(actor, Direction::Left, diagonal_sprites); route.index += 1; }
            10 => { turn(actor, Direction::Right, diagonal_sprites); route.index += 1; }
            11 => { turn(actor, Direction::Up, diagonal_sprites); route.index += 1; }
            12 => { turn(actor, Direction::DownLeft, diagonal_sprites); route.index += 1; }
            13 => { turn(actor, Direction::DownRight, diagonal_sprites); route.index += 1; }
            14 => { turn(actor, Direction::UpLeft, diagonal_sprites); route.index += 1; }
            15 => { turn(actor, Direction::UpRight, diagonal_sprites); route.index += 1; }
            16 => {
                let direction = world.random_direction();
                let (dx, dy) = direction.delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
            }
            17 => {
                if actor.tile(tile_size) == world.hero_tile() {
                    route.index += 1;
                } else {
                    let direction = toward(actor, tile_size, world.hero_tile(), false);
                    let (dx, dy) = direction.delta();
                    start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
                }
            }
            18 => {
                let direction = toward(actor, tile_size, world.hero_tile(), true);
                let (dx, dy) = direction.delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
            }
            19 => {
                let (dx, dy) = actor.facing.delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
            }
            20 => {
                // Backward keeps the current facing.
                let facing = actor.facing;
                let (dx, dy) = facing.opposite().delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
                actor.facing = facing;
            }
            54 => {
                let target = (arg(world, 0), arg(world, 1));
                if actor.tile(tile_size) == target {
                    route.index += 1;
                } else {
                    let direction = toward(actor, tile_size, target, false);
                    let (dx, dy) = direction.delta();
                    start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
                }
            }
            21 => {
                let (x, y) = actor.tile(tile_size);
                let (map_w, map_h) = world.map_size();
                let dest = (x + arg(world, 0), y + arg(world, 1));
                if dest.0 >= 0 && dest.1 >= 0 && dest.0 < map_w && dest.1 < map_h
                    && dest != (x, y)
                {
                    let tile = tile_size.max(1) as f32;
                    let dist_tiles = ((dest.0 - x) as f32).hypot((dest.1 - y) as f32);
                    let frames = ((dist_tiles * 18.0 * world.fps().max(1) as f32 / 60.0)
                        .round() as u32)
                        .clamp(12, 90);
                    route.jump = Some(JumpState {
                        from_x: actor.pixel_x,
                        from_y: actor.pixel_y,
                        to_x: dest.0 as f32 * tile,
                        to_y: dest.1 as f32 * tile,
                        frame: 0,
                        frames,
                        peak_px: (tile * (0.5 + 0.25 * dist_tiles)).min(tile * 1.5),
                    });
                    actor.moving = true;
                    actor.route = Some(route);
                    return effects;
                }
                route.index += 1;
            }
            22 => { turn(actor, actor.facing.rotate_right(), diagonal_sprites); route.index += 1; }
            23 => { turn(actor, actor.facing.rotate_left(), diagonal_sprites); route.index += 1; }
            24 => {
                // Random turn: 90 degrees either way.
                let direction = if world.random_direction() == Direction::Right {
                    actor.facing.rotate_right()
                } else {
                    actor.facing.rotate_left()
                };
                turn(actor, direction, diagonal_sprites);
                route.index += 1;
            }
            25 => {
                let direction = world.random_direction();
                turn(actor, direction, diagonal_sprites);
                route.index += 1;
            }
            26 => {
                let direction = toward(actor, tile_size, world.hero_tile(), false);
                turn(actor, direction, diagonal_sprites);
                route.index += 1;
            }
            27 => {
                let direction = toward(actor, tile_size, world.hero_tile(), true);
                turn(actor, direction, diagonal_sprites);
                route.index += 1;
            }
            28 => {
                if step.args_u4.len() >= 2 {
                    effects.push(RouteEffect::Variable {
                        raw_destination: raw_arg(0),
                        value: arg(world, 1),
                        calling_event: route.calling_event,
                        calling_map: route.calling_map.clone(),
                    });
                }
                route.index += 1;
            }
            29 => {
                actor.move_speed_setting = arg(world, 0).clamp(0, 6);
                route.move_speed = route.speed_table.px(actor.move_speed_setting);
                route.index += 1;
            }
            30 => {
                actor.move_frequency = arg(world, 0).clamp(0, 6);
                // Frequency gates the page's autonomous movement; a
                // forced route runs whatever it is set to.
                if !route.command_route {
                    route.pause_after_step_frames =
                        pause_frames(actor.move_frequency, world.fps());
                }
                route.index += 1;
            }
            31 => {
                actor.animation_frequency = arg(world, 0).clamp(0, 16);
                route.index += 1;
            }
            32 => { actor.idle_animation = true; route.index += 1; }
            33 => { actor.idle_animation = false; route.index += 1; }
            34 => { actor.move_animation = true; route.index += 1; }
            35 => { actor.move_animation = false; route.index += 1; }
            36 => { actor.fixed_direction = true; route.index += 1; }
            37 => { actor.fixed_direction = false; route.index += 1; }
            38 => { actor.slip_through = true; route.index += 1; }
            39 => { actor.slip_through = false; route.index += 1; }
            40 => { actor.above_hero = true; route.index += 1; }
            41 => { actor.above_hero = false; route.index += 1; }
            42 => { actor.square_hitbox = true; route.index += 1; }
            43 => { actor.square_hitbox = false; route.index += 1; }
            44 => {
                let entry = arg(world, 0);
                actor.graphic_entry = Some(entry);
                if entry < 0 {
                    actor.graphic_file = None;
                } else {
                    effects.push(RouteEffect::Graphic { target, entry });
                }
                route.index += 1;
            }
            45 => {
                actor.opacity = arg(world, 0).clamp(0, 255);
                route.index += 1;
            }
            46 => {
                let entry = arg(world, 0);
                if entry >= 0 {
                    effects.push(RouteEffect::Sound { entry });
                }
                route.index += 1;
            }
            47 => {
                route.wait_frames = arg(world, 0).clamp(0, 3600);
                route.index += 1;
                actor.route = Some(route);
                return effects;
            }
            48 => {
                actor.half_tile_movement = true;
                route.half_tile_movement = true;
                route.index += 1;
            }
            49 => {
                actor.half_tile_movement = false;
                route.half_tile_movement = false;
                route.index += 1;
            }
            // Patterns 1..=5 select sheet columns 0..=4 directly.
            50 | 51 | 52 | 56 | 57 => {
                let column = match step.step_type {
                    50 => 0,
                    51 => 1,
                    52 => 2,
                    56 => 3,
                    _ => 4,
                };
                let patterns = world.chara_patterns().clamp(3, 5);
                actor.pattern_column = Some(column.min(patterns - 1));
                route.index += 1;
            }
            53 => {
                let event_id = arg(world, 0);
                match world.event_tile(event_id) {
                    Some(tile) if tile != actor.tile(tile_size) => {
                        let direction = toward(actor, tile_size, tile, false);
                        let (dx, dy) = direction.delta();
                        start_tile_step(actor, &mut route, tile_size, dx, dy, diagonal_sprites);
                    }
                    _ => route.index += 1,
                }
            }
            55 => {
                if step.args_u4.len() >= 2 {
                    effects.push(RouteEffect::VariableAdd {
                        raw_destination: raw_arg(0),
                        value: arg(world, 1),
                        target,
                        calling_event: route.calling_event,
                        calling_map: route.calling_map.clone(),
                    });
                }
                route.index += 1;
            }
            58 => {
                actor.height_offset_px = arg(world, 0) as f32;
                route.index += 1;
            }
            // Auto-move pathfinding to a tile: 59 short, 60 short
            // avoiding characters, 61 deep avoiding characters;
            // 159-161 plan the same way but walk one step only.
            59 | 60 | 61 | 159 | 160 | 161 => {
                let goal = (arg(world, 0), arg(world, 1));
                let avoid = matches!(step.step_type, 60 | 61 | 160 | 161);
                let deep = matches!(step.step_type, 61 | 161);
                let mut plan = find_path(actor, world, target, goal, avoid, deep);
                if step.step_type >= 159 {
                    plan.truncate(1);
                }
                if plan.is_empty() {
                    route.index += 1;
                } else {
                    route.path = plan.into_iter().collect();
                    route.path_goal = Some(goal);
                }
            }
            // Jump to a tile: the arc height and length grow with the
            // half-tile distance, less the speed stage.
            62 => {
                let (map_w, map_h) = world.map_size();
                let dest = (arg(world, 0), arg(world, 1));
                let (x, y) = actor.tile(tile_size);
                if dest.0 >= 0 && dest.1 >= 0 && dest.0 < map_w && dest.1 < map_h
                    && dest != (x, y)
                {
                    let tile = tile_size.max(1) as f32;
                    let dx = (dest.0 - x) as f32 * 2.0;
                    let dy = (dest.1 - y) as f32 * 2.0;
                    let peak = (((dx * dx + dy * dy).sqrt().floor() as i32
                        - actor.move_speed_setting + 15)
                        / 2)
                        .max(1);
                    route.jump = Some(JumpState {
                        from_x: actor.pixel_x,
                        from_y: actor.pixel_y,
                        to_x: dest.0 as f32 * tile,
                        to_y: dest.1 as f32 * tile,
                        frame: 0,
                        frames: (peak * 2) as u32,
                        peak_px: peak as f32,
                    });
                    actor.moving = true;
                    actor.route = Some(route);
                    return effects;
                }
                route.index += 1;
            }
            _ => {
                effects.push(RouteEffect::UnknownStep {
                    step_type: step.step_type,
                    args: step.args_u4.clone(),
                });
                route.index += 1;
            }
        }
        if route.remaining_px > 0.0 {
            advance_movement(actor, route, target, world);
            return effects;
        }
    }
    if route.index >= route.steps.len() && route.path.is_empty() {
        if route.repeat && !route.steps.is_empty() {
            route.index = 0;
            actor.route = Some(route);
        }
    } else {
        actor.route = Some(route);
    }
    effects
}

#[cfg(test)]
mod tests {
    use super::*;

    struct World {
        variables: std::collections::HashMap<i32, i32>,
        square_feet: Option<(i32, i32)>,
        blocked: Option<(i32, i32)>,
        occupied_tile: Option<(i32, i32)>,
    }

    impl World {
        fn new() -> Self {
            Self { variables: Default::default(), square_feet: None, blocked: None, occupied_tile: None }
        }
    }

    impl RouteWorld for World {
        fn tile_size(&self) -> i32 { 40 }
        fn map_size(&self) -> (i32, i32) { (10, 10) }
        fn fps(&self) -> i32 { 60 }
        fn chara_patterns(&self) -> i32 { 3 }
        fn chara_directions(&self) -> i32 { 8 }
        fn hero_tile(&self) -> (i32, i32) { (5, 5) }
        fn event_tile(&self, _event_id: i32) -> Option<(i32, i32)> { Some((3, 1)) }
        fn walkable(&self, x: i32, y: i32, _dx: i32, _dy: i32) -> bool {
            (0..10).contains(&x) && (0..10).contains(&y) && self.blocked != Some((x, y))
        }
        fn occupied(&self, x: i32, y: i32, _self: RouteTarget) -> bool {
            self.occupied_tile == Some((x, y))
        }
        fn square_occupied(&self, half_x: i32, half_y: i32, _self: RouteTarget) -> bool {
            // A 1x1 hitbox blocks the half-row just above its feet.
            self.square_feet.is_some_and(|(feet_x, feet_y)| {
                (feet_x - half_x).abs() <= 1 && feet_y == half_y + 1
            })
        }
        fn resolve_value(&mut self, raw: i32) -> i32 {
            self.variables.get(&raw).copied().unwrap_or(0)
        }
        fn random_direction(&mut self) -> Direction { Direction::Right }
    }

    /// Custom table: stage 1 = 2 px/frame, stage 3 = 8, stage 6 = 64.
    fn table() -> SpeedTable {
        SpeedTable { stages: [2, 4, 8, 16, 32, 64, 128], adjustment: 9, tile_size: 40 }
    }

    fn route(steps: Vec<(u8, Vec<i32>)>) -> MoveRoute {
        MoveRoute {
            animation_frequency: 3,
            move_speed: 3,
            move_frequency: 3,
            move_route_mode: 0,
            behavior_options_raw: 3,
            route_options_raw: 2,
            steps: steps
                .into_iter()
                .map(|(step_type, args_u4)| RouteStep {
                    step_type,
                    args_u4,
                    args_u1: vec![0],
                })
                .collect(),
        }
    }

    #[test]
    fn current_event_and_hero_are_distinct_targets() {
        assert_eq!(resolve_target(-2, Some(8)).unwrap(), RouteTarget::Hero);
        assert_eq!(resolve_target(-1, Some(8)).unwrap(), RouteTarget::MapEvent(8));
        assert_eq!(resolve_target(-1, None).unwrap(), RouteTarget::NoTarget);
        assert_eq!(resolve_target(0, None).unwrap(), RouteTarget::MapEvent(0));
        assert_eq!(resolve_target(8, Some(9)).unwrap(), RouteTarget::MapEvent(8));
    }

    #[test]
    fn follower_range_is_bounded() {
        assert_eq!(resolve_target(-3, None).unwrap(), RouteTarget::Follower(0));
        assert_eq!(resolve_target(-7, None).unwrap(), RouteTarget::Follower(4));
        assert!(resolve_target(-8, None).is_err());
        assert!(resolve_target(i32::MIN, None).is_err());
    }

    #[test]
    fn instant_steps_apply_and_emit_host_effects() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![
                (44, vec![7]),
                (46, vec![3]),
                (28, vec![2_000_005, 1]),
                (45, vec![128]),
                (52, vec![]),
                (35, vec![]),
                (36, vec![]),
                (38, vec![]),
                (40, vec![]),
            ]),
            Some(9),
            3,
            table(),
        ));
        let mut world = World::new();
        let effects = tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(
            effects,
            vec![
                RouteEffect::Graphic { target: RouteTarget::Hero, entry: 7 },
                RouteEffect::Sound { entry: 3 },
                RouteEffect::Variable {
                    raw_destination: 2_000_005,
                    value: 1,
                    calling_event: Some(9),
                    calling_map: None,
                },
            ]
        );
        assert_eq!(actor.opacity, 128);
        assert_eq!(actor.pattern_column, Some(2), "step 52 selects pattern column 2");
        assert!(!actor.move_animation);
        assert!(actor.fixed_direction && actor.slip_through && actor.above_hero);
        assert!(actor.route.is_none());
    }

    #[test]
    fn unknown_steps_are_skipped_and_reported() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(63, vec![1]), (99, vec![]), (200, vec![2, 3]), (45, vec![90])]),
            None,
            3,
            table(),
        ));
        let mut world = World::new();
        let effects = tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(
            effects,
            vec![
                RouteEffect::UnknownStep { step_type: 63, args: vec![1] },
                RouteEffect::UnknownStep { step_type: 99, args: vec![] },
                RouteEffect::UnknownStep { step_type: 200, args: vec![2, 3] },
            ]
        );
        // The known step after them still applies.
        assert_eq!(actor.opacity, 90);
        assert!(actor.route.is_none());
    }

    #[test]
    fn wait_gates_tile_steps_but_frequency_does_not_gate_a_forced_route() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(47, vec![2]), (30, vec![6]), (2, vec![]), (2, vec![])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.pixel_x, 40.0);
        for _ in 0..60 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.pixel_x, 120.0);
        assert!(actor.route.is_none());
        assert_eq!(actor.move_frequency, 6);
    }

    #[test]
    fn consecutive_tile_steps_have_no_idle_frame_between_them() {
        // Stage 1 is 2 px/frame on a 40 px tile: two steps take
        // exactly 40 frames, moving from the first frame.
        let mut actor = ActorState::new(40.0, 40.0, 1, 1);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(2, vec![]), (2, vec![])]),
            None,
            1,
            table(),
        ));
        let mut world = World::new();
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.pixel_x, 42.0);
        assert!(actor.moving);
        for _ in 0..39 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.pixel_x, 120.0);
        assert!(actor.route.is_none());
    }

    #[test]
    fn pause_frames_follow_the_squared_frequency_table() {
        assert_eq!(pause_frames(0, 60), 0);
        assert_eq!(pause_frames(1, 60), 20);
        assert_eq!(pause_frames(3, 60), 180);
        assert_eq!(pause_frames(6, 60), 720);
        assert_eq!(pause_frames(3, 30), 90);
        assert_eq!(pause_frames(99, 60), 720);
    }

    #[test]
    fn diagonal_steps_and_turns_face_the_diagonal_block() {
        let mut actor = ActorState::new(80.0, 80.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(13, vec![])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.facing, Direction::DownRight);
        assert_eq!(actor.facing.row(), 1);
        assert_eq!(actor.draw_column(3, 8), 4, "diagonal block, stand pattern");
        assert_eq!(actor.draw_column(3, 4), 1, "no diagonal block on a 4-direction sheet");

        let mut actor = ActorState::new(80.0, 80.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(6, vec![])]),
            None,
            6,
            table(),
        ));
        for _ in 0..60 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.facing, Direction::UpLeft);
        assert_eq!((actor.pixel_x, actor.pixel_y), (40.0, 40.0));
    }

    #[test]
    fn diagonal_facing_resolves_to_a_cardinal_on_four_direction_sheets() {
        assert_eq!(
            Direction::DownRight.resolve_step_facing(Direction::Down, false),
            Direction::Down
        );
        assert_eq!(
            Direction::DownRight.resolve_step_facing(Direction::Left, false),
            Direction::Right
        );
        assert_eq!(
            Direction::DownRight.resolve_step_facing(Direction::Left, true),
            Direction::DownRight
        );
    }

    #[test]
    fn approach_and_auto_move_steps_use_positions() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(54, vec![3, 1]), (60, vec![4, 4])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        for _ in 0..40 {
            tick_actor(&mut actor, RouteTarget::MapEvent(1), &mut world);
        }
        assert_eq!((actor.pixel_x, actor.pixel_y), (160.0, 160.0));
        assert!(actor.route.is_none());
    }

    #[test]
    fn auto_move_paths_around_a_wall_and_avoids_characters() {
        // Wall at (2,1): the direct row is sealed, the plan detours.
        let mut actor = ActorState::new(40.0, 40.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(60, vec![3, 1])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        world.blocked = Some((2, 1));
        for _ in 0..40 {
            tick_actor(&mut actor, RouteTarget::MapEvent(1), &mut world);
        }
        assert_eq!((actor.pixel_x, actor.pixel_y), (120.0, 40.0));
        assert!(actor.route.is_none());

        // A character on the direct row: step 60 routes around it,
        // step 59 (no avoidance) walks into the blocked tile step
        // and gives up without reaching the goal.
        let mut actor = ActorState::new(40.0, 40.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(60, vec![3, 1])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        world.occupied_tile = Some((2, 1));
        for _ in 0..40 {
            tick_actor(&mut actor, RouteTarget::MapEvent(1), &mut world);
        }
        assert_eq!((actor.pixel_x, actor.pixel_y), (120.0, 40.0));

        // Single-step form walks exactly one tile toward the goal.
        let mut actor = ActorState::new(40.0, 40.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(160, vec![4, 1])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        for _ in 0..40 {
            tick_actor(&mut actor, RouteTarget::MapEvent(1), &mut world);
        }
        assert_eq!((actor.pixel_x, actor.pixel_y), (80.0, 40.0));
        assert!(actor.route.is_none());
    }

    #[test]
    fn variable_add_height_offset_and_absolute_jump_steps() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![
                (55, vec![2_000_005, 7]),
                (55, vec![9_000_034, -3]),
                (58, vec![12]),
            ]),
            Some(9),
            3,
            table(),
        ));
        let mut world = World::new();
        let effects = tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(effects.len(), 2);
        assert!(matches!(
            &effects[0],
            RouteEffect::VariableAdd { raw_destination: 2_000_005, value: 7, .. }
        ));
        assert!(matches!(
            &effects[1],
            RouteEffect::VariableAdd { raw_destination: 9_000_034, value: -3, .. }
        ));
        assert_eq!(actor.height_offset_px, 12.0);

        // Jump to a tile arcs and lands on it.
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(62, vec![3, 1])]),
            None,
            3,
            table(),
        ));
        let mut peak = 0.0f32;
        for _ in 0..60 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
            peak = peak.max(actor.height_px);
        }
        assert!(peak > 0.0, "jump arc peak {peak}");
        assert_eq!((actor.pixel_x, actor.pixel_y), (120.0, 40.0));
        assert_eq!(actor.height_px, 0.0);
        assert!(actor.route.is_none());
    }

    #[test]
    fn forced_cell_and_force_walk_drive_the_draw_column() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        assert_eq!(actor.draw_column(3, 4), 1);
        actor.forced_cell = Some(2);
        assert_eq!(actor.draw_column(3, 4), 2);
        actor.forced_cell = None;
        actor.force_walk_animation = true;
        actor.walk_frames = 6;
        assert_eq!(actor.draw_column(3, 4), walk_column(3, 6));
        actor.step_animation = false;
        actor.moving = true;
        actor.force_walk_animation = false;
        assert_eq!(actor.draw_column(3, 4), 1, "step animation off holds the stand column");
    }

    #[test]
    fn variable_operands_resolve_at_step_execution() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(45, vec![2_000_001])]),
            None,
            3,
            table(),
        ));
        let mut world = World::new();
        world.variables = [(2_000_001, 77)].into_iter().collect();
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.opacity, 77);
    }

    #[test]
    fn forward_backward_and_rotate_steps() {
        let mut actor = ActorState::new(80.0, 80.0, 1, 6);
        actor.facing = Direction::Right;
        actor.route = Some(RoutePlayback::command(
            &route(vec![(19, vec![]), (20, vec![]), (22, vec![]), (23, vec![])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        for _ in 0..80 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!((actor.pixel_x, actor.pixel_y), (80.0, 80.0));
        assert_eq!(actor.facing, Direction::Right);
        assert!(actor.route.is_none());
    }

    #[test]
    fn square_hitbox_blocks_a_half_tile_step() {
        // Square occupant with feet at half (6, 7); the hero half-steps
        // right along half-row 6 and must stop before its column.
        let mut actor = ActorState::new(40.0, 120.0, 1, 6);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(48, vec![]), (2, vec![]), (2, vec![]), (2, vec![])]),
            None,
            6,
            table(),
        ));
        let mut world = World::new();
        world.square_feet = Some((6, 7));
        for _ in 0..200 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert!(actor.pixel_x < 100.0, "blocked at {}", actor.pixel_x);
    }

    #[test]
    fn jump_arcs_instead_of_teleporting() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(21, vec![2, 0])]),
            None,
            3,
            table(),
        ));
        let mut world = World::new();
        let mut peak = 0.0f32;
        let mut frames = 0;
        while actor.route.is_some() && frames < 200 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
            peak = peak.max(actor.height_px);
            frames += 1;
        }
        assert!(frames > 10, "jump took {frames} frames");
        assert!(peak > 10.0, "peak height {peak}");
        assert_eq!((actor.pixel_x, actor.pixel_y), (120.0, 40.0));
        assert_eq!(actor.height_px, 0.0);
    }

    #[test]
    fn blocked_diagonal_slides_along_the_wall() {
        // Down-right from (1,1) with (2,2) and (2,1) blocked: the
        // vertical component is open, so the actor slides down.
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(5, vec![])]),
            None,
            3,
            table(),
        ));
        let mut world = World::new();
        world.blocked = Some((2, 1));
        // (2,2) itself is open but the diagonal detour through (2,1)
        // is not; sliding right is blocked, sliding down works.
        for _ in 0..200 {
            if actor.route.is_none() { break; }
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.pixel_x, 40.0);
        assert!(actor.pixel_y > 40.0, "slid down to {}", actor.pixel_y);
    }
    #[test]
    fn speed_step_selects_a_stage_from_the_route_table() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 3);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(29, vec![1]), (2, vec![])]),
            None,
            3,
            table(),
        ));
        let mut world = World::new();
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.move_speed_setting, 1);
        assert_eq!(actor.pixel_x, 42.0, "stage 1 moves 2 px in the first frame");
        for _ in 0..19 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.pixel_x, 80.0);
        assert!(actor.route.is_none());
    }
}
