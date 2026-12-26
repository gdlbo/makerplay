//! Move-route playback shared by the hero, map events and party followers.
//!
//! Step codes follow the editor's character-action groups as observed in
//! shipped game data: 0-7 move, 8-15 turn, 16-23 special moves, 24-27
//! rotate/face, 28 variable, 29-31 speed and frequencies, 32-43 option
//! toggles, 44 graphic, 45 opacity, 46 sound, 47 wait, 48-49 step size,
//! 50-53 animation pattern, 54 approach a position and 60 warp to one.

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

    pub fn row(self) -> u32 {
        match self {
            Self::Down => 0,
            Self::Left => 1,
            Self::Right => 2,
            Self::Up => 3,
        }
    }

    pub fn numpad(self) -> i32 {
        match self {
            Self::Down => 2,
            Self::Left => 4,
            Self::Right => 6,
            Self::Up => 8,
        }
    }

    pub fn delta(self) -> (i32, i32) {
        match self {
            Self::Down => (0, 1),
            Self::Left => (-1, 0),
            Self::Right => (1, 0),
            Self::Up => (0, -1),
        }
    }

    pub fn opposite(self) -> Self {
        match self {
            Self::Down => Self::Up,
            Self::Up => Self::Down,
            Self::Left => Self::Right,
            Self::Right => Self::Left,
        }
    }

    fn rotate_right(self) -> Self {
        match self {
            Self::Up => Self::Right,
            Self::Right => Self::Down,
            Self::Down => Self::Left,
            Self::Left => Self::Up,
        }
    }

    fn rotate_left(self) -> Self {
        match self {
            Self::Up => Self::Left,
            Self::Left => Self::Down,
            Self::Down => Self::Right,
            Self::Right => Self::Up,
        }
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
            move_frequency: 8,
            animation_frequency: 3,
            moving: false,
            walk_frames: 0,
            route: None,
        }
    }

    pub fn tile(&self, tile_size: i32) -> (i32, i32) {
        let tile = tile_size.max(1) as f32;
        (
            (self.pixel_x / tile).floor() as i32,
            (self.pixel_y / tile).floor() as i32,
        )
    }

    /// Pattern column to draw, honouring idle/move animation switches.
    pub fn draw_column(&self, chara_patterns: i32) -> u32 {
        let animated = (self.moving && self.move_animation)
            || (!self.moving && self.idle_animation);
        if animated {
            walk_column(chara_patterns, self.walk_frames)
        } else {
            self.pattern_column
                .unwrap_or(self.base_pattern_column)
                .max(0) as u32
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

/// Pause after an autonomous tile step, by move-frequency setting.
pub fn pause_frames(frequency: i32, fps: i32) -> i32 {
    let at60 = match frequency {
        i32::MIN..=0 => 240,
        1 => 180,
        2 => 120,
        3 => 90,
        4 => 60,
        5 => 30,
        6 => 15,
        7 => 5,
        _ => 0,
    };
    at60 * fps.max(1) / 60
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
}

impl RoutePlayback {
    pub fn command(route: &MoveRoute, calling_event: Option<i32>, speed_setting: i32) -> Self {
        Self {
            steps: route.steps.clone(),
            skip_impossible: route.route_options_raw & 0b010 != 0
                || route.route_options_raw & 0b100 != 0,
            repeat: route.route_options_raw & 0b001 != 0,
            command_route: true,
            wait_until_done: route.route_options_raw & 0b100 != 0,
            pause_after_step_frames: 0,
            move_speed: speed_px(speed_setting),
            half_tile_movement: false,
            calling_event,
            calling_map: None,
            index: 0,
            wait_frames: 0,
            remaining_px: 0.0,
            dir_x: 0,
            dir_y: 0,
            blocked_frames: 0,
        }
    }

    pub fn page(route: &MoveRoute, pause_after_step_frames: i32) -> Self {
        Self {
            steps: route.steps.clone(),
            skip_impossible: route.route_options_raw & 0b010 != 0,
            repeat: route.route_options_raw & 0b001 != 0,
            command_route: false,
            wait_until_done: false,
            pause_after_step_frames,
            move_speed: speed_px(i32::from(route.move_speed)),
            half_tile_movement: route.behavior_options_raw & 0b100_0000 != 0,
            calling_event: None,
            calling_map: None,
            index: 0,
            wait_frames: 0,
            remaining_px: 0.0,
            dir_x: 0,
            dir_y: 0,
            blocked_frames: 0,
        }
    }

    pub fn single_step(step_type: u8, speed_setting: i32, half_tile_movement: bool) -> Self {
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
            move_speed: speed_px(speed_setting),
            half_tile_movement,
            calling_event: None,
            calling_map: None,
            index: 0,
            wait_frames: 0,
            remaining_px: 0.0,
            dir_x: 0,
            dir_y: 0,
            blocked_frames: 0,
        }
    }
}

pub fn speed_px(setting: i32) -> f32 {
    (setting.max(1) as f32 * 0.25).max(0.25)
}

/// Host-side effects a route step cannot apply to the actor alone.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RouteEffect {
    Graphic { target: RouteTarget, entry: i32 },
    Sound { entry: i32 },
    Variable {
        raw_destination: i32,
        value: i32,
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
    fn hero_tile(&self) -> (i32, i32);
    fn event_tile(&self, event_id: i32) -> Option<(i32, i32)>;
    fn walkable(&self, tile_x: i32, tile_y: i32, dir_x: i32, dir_y: i32) -> bool;
    fn occupied(&self, tile_x: i32, tile_y: i32, self_target: RouteTarget) -> bool;
    fn resolve_value(&mut self, raw: i32) -> i32;
    fn random_direction(&mut self) -> Direction;
}

fn turn(actor: &mut ActorState, direction: Direction) {
    if !actor.fixed_direction {
        actor.facing = direction;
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
) {
    if dir_x == 0 && dir_y == 0 {
        route.index += 1;
        return;
    }
    if !actor.fixed_direction {
        actor.facing = if dir_y > 0 && dir_x == 0 {
            Direction::Down
        } else if dir_y < 0 && dir_x == 0 {
            Direction::Up
        } else if dir_x < 0 {
            Direction::Left
        } else {
            Direction::Right
        };
    }
    route.dir_x = dir_x;
    route.dir_y = dir_y;
    route.blocked_frames = 0;
    route.remaining_px = tile_size.max(1) as f32
        * if route.half_tile_movement { 0.5 } else { 1.0 };
}

fn finish_step(actor: &mut ActorState, route: &mut RoutePlayback) {
    if route.index >= route.steps.len() {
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
    if route.remaining_px > 0.0 {
        let diagonal = route.dir_x != 0 && route.dir_y != 0;
        let per_axis = route.move_speed * if diagonal { 0.7071 } else { 1.0 };
        let distance = per_axis.min(route.remaining_px);
        let before = (actor.pixel_x, actor.pixel_y);
        let moved = try_move(actor, world, target, route.dir_x, route.dir_y, distance);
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
                route.index += 1;
                actor.route = Some(route);
                let mut route = actor.route.take().unwrap();
                finish_step(actor, &mut route);
                if actor.route.is_none() && route.index < route.steps.len() {
                    actor.route = Some(route);
                }
                return effects;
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
                actor.route = Some(route);
                let mut route = actor.route.take().unwrap();
                finish_step(actor, &mut route);
                if actor.route.is_none()
                    && (route.index < route.steps.len() || route.repeat)
                {
                    actor.route = Some(route);
                }
                return effects;
            }
        }
        actor.route = Some(route);
        return effects;
    }

    let tile_size = world.tile_size();
    let mut guard = 0;
    while route.index < route.steps.len() && guard < 256 {
        guard += 1;
        let step = route.steps[route.index].clone();
        let raw_arg = |index: usize| step.args_u4.get(index).copied().unwrap_or(0);
        let arg = |world: &mut dyn RouteWorld, index: usize| {
            let raw = raw_arg(index);
            if raw >= 1_000_000 { world.resolve_value(raw) } else { raw }
        };
        match step.step_type {
            0 => start_tile_step(actor, &mut route, tile_size, 0, 1),
            1 => start_tile_step(actor, &mut route, tile_size, -1, 0),
            2 => start_tile_step(actor, &mut route, tile_size, 1, 0),
            3 => start_tile_step(actor, &mut route, tile_size, 0, -1),
            4 => start_tile_step(actor, &mut route, tile_size, -1, 1),
            5 => start_tile_step(actor, &mut route, tile_size, 1, 1),
            6 => start_tile_step(actor, &mut route, tile_size, -1, -1),
            7 => start_tile_step(actor, &mut route, tile_size, 1, -1),
            8 => { turn(actor, Direction::Down); route.index += 1; }
            9 => { turn(actor, Direction::Left); route.index += 1; }
            10 => { turn(actor, Direction::Right); route.index += 1; }
            11 => { turn(actor, Direction::Up); route.index += 1; }
            12 | 13 => { turn(actor, Direction::Down); route.index += 1; }
            14 | 15 => { turn(actor, Direction::Up); route.index += 1; }
            16 => {
                let direction = world.random_direction();
                let (dx, dy) = direction.delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy);
            }
            17 => {
                if actor.tile(tile_size) == world.hero_tile() {
                    route.index += 1;
                } else {
                    let direction = toward(actor, tile_size, world.hero_tile(), false);
                    let (dx, dy) = direction.delta();
                    start_tile_step(actor, &mut route, tile_size, dx, dy);
                }
            }
            18 => {
                let direction = toward(actor, tile_size, world.hero_tile(), true);
                let (dx, dy) = direction.delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy);
            }
            19 => {
                let event_id = arg(world, 0);
                match world.event_tile(event_id) {
                    Some(tile) if tile != actor.tile(tile_size) => {
                        let direction = toward(actor, tile_size, tile, false);
                        let (dx, dy) = direction.delta();
                        start_tile_step(actor, &mut route, tile_size, dx, dy);
                    }
                    _ => route.index += 1,
                }
            }
            20 | 54 => {
                let target = (arg(world, 0), arg(world, 1));
                if actor.tile(tile_size) == target {
                    route.index += 1;
                } else {
                    let direction = toward(actor, tile_size, target, false);
                    let (dx, dy) = direction.delta();
                    start_tile_step(actor, &mut route, tile_size, dx, dy);
                }
            }
            21 => {
                let (x, y) = actor.tile(tile_size);
                let (map_w, map_h) = world.map_size();
                let dest = (x + arg(world, 0), y + arg(world, 1));
                if dest.0 >= 0 && dest.1 >= 0 && dest.0 < map_w && dest.1 < map_h {
                    actor.pixel_x = dest.0 as f32 * tile_size as f32;
                    actor.pixel_y = dest.1 as f32 * tile_size as f32;
                }
                route.index += 1;
            }
            22 => {
                let (dx, dy) = actor.facing.delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy);
            }
            23 => {
                let (dx, dy) = actor.facing.opposite().delta();
                start_tile_step(actor, &mut route, tile_size, dx, dy);
            }
            24 => { turn(actor, actor.facing.rotate_right()); route.index += 1; }
            25 => { turn(actor, actor.facing.rotate_left()); route.index += 1; }
            26 => {
                let direction = toward(actor, tile_size, world.hero_tile(), false);
                turn(actor, direction);
                route.index += 1;
            }
            27 => {
                let direction = toward(actor, tile_size, world.hero_tile(), true);
                turn(actor, direction);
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
                actor.move_speed_setting = arg(world, 0).clamp(0, 32);
                route.move_speed = speed_px(actor.move_speed_setting);
                route.index += 1;
            }
            30 => {
                actor.move_frequency = arg(world, 0).clamp(0, 16);
                route.pause_after_step_frames =
                    pause_frames(actor.move_frequency, world.fps());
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
            50 => { shift_pattern(actor, world.chara_patterns(), 1); route.index += 1; }
            51 => { actor.pattern_column = None; route.index += 1; }
            52 => { shift_pattern(actor, world.chara_patterns(), -1); route.index += 1; }
            53 => {
                let patterns = world.chara_patterns().clamp(3, 5);
                actor.pattern_column = Some(arg(world, 0).rem_euclid(patterns));
                route.index += 1;
            }
            60 => {
                let (map_w, map_h) = world.map_size();
                let tile_x = arg(world, 0).clamp(0, (map_w - 1).max(0));
                let tile_y = arg(world, 1).clamp(0, (map_h - 1).max(0));
                actor.pixel_x = tile_x as f32 * tile_size as f32;
                actor.pixel_y = tile_y as f32 * tile_size as f32;
                actor.moving = false;
                route.index += 1;
            }
            _ => route.index += 1,
        }
        if route.remaining_px > 0.0 {
            actor.route = Some(route);
            return effects;
        }
    }
    if route.index >= route.steps.len() {
        if route.repeat && !route.steps.is_empty() {
            route.index = 0;
            actor.route = Some(route);
        }
    } else {
        actor.route = Some(route);
    }
    effects
}

fn shift_pattern(actor: &mut ActorState, chara_patterns: i32, delta: i32) {
    let patterns = chara_patterns.clamp(3, 5);
    let current = actor.pattern_column.unwrap_or(actor.base_pattern_column);
    actor.pattern_column = Some((current + delta).rem_euclid(patterns));
}

#[cfg(test)]
mod tests {
    use super::*;

    struct World {
        variables: std::collections::HashMap<i32, i32>,
    }

    impl RouteWorld for World {
        fn tile_size(&self) -> i32 { 40 }
        fn map_size(&self) -> (i32, i32) { (10, 10) }
        fn fps(&self) -> i32 { 60 }
        fn chara_patterns(&self) -> i32 { 3 }
        fn hero_tile(&self) -> (i32, i32) { (5, 5) }
        fn event_tile(&self, _event_id: i32) -> Option<(i32, i32)> { Some((3, 1)) }
        fn walkable(&self, x: i32, y: i32, _dx: i32, _dy: i32) -> bool {
            (0..10).contains(&x) && (0..10).contains(&y)
        }
        fn occupied(&self, _x: i32, _y: i32, _self: RouteTarget) -> bool { false }
        fn resolve_value(&mut self, raw: i32) -> i32 {
            self.variables.get(&raw).copied().unwrap_or(0)
        }
        fn random_direction(&mut self) -> Direction { Direction::Right }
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
        let mut actor = ActorState::new(40.0, 40.0, 1, 4);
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
            4,
        ));
        let mut world = World { variables: Default::default() };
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
        assert_eq!(actor.pattern_column, Some(0));
        assert!(!actor.move_animation);
        assert!(actor.fixed_direction && actor.slip_through && actor.above_hero);
        assert!(actor.route.is_none());
    }

    #[test]
    fn wait_and_frequency_pause_gate_tile_steps() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 8);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(47, vec![2]), (30, vec![6]), (2, vec![]), (2, vec![])]),
            None,
            8,
        ));
        let mut world = World { variables: Default::default() };
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.pixel_x, 40.0);
        for _ in 0..30 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.pixel_x, 80.0);
        assert!(actor.route.is_some(), "frequency pause gates the second step");
        for _ in 0..30 {
            tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        }
        assert_eq!(actor.pixel_x, 120.0);
        assert!(actor.route.is_none());
    }

    #[test]
    fn approach_and_warp_steps_use_positions() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 8);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(54, vec![3, 1]), (60, vec![4, 4])]),
            None,
            8,
        ));
        let mut world = World { variables: Default::default() };
        for _ in 0..40 {
            tick_actor(&mut actor, RouteTarget::MapEvent(1), &mut world);
        }
        assert_eq!((actor.pixel_x, actor.pixel_y), (160.0, 160.0));
        assert!(actor.route.is_none());
    }

    #[test]
    fn variable_operands_resolve_at_step_execution() {
        let mut actor = ActorState::new(40.0, 40.0, 1, 4);
        actor.route = Some(RoutePlayback::command(
            &route(vec![(45, vec![2_000_001])]),
            None,
            4,
        ));
        let mut world = World {
            variables: [(2_000_001, 77)].into_iter().collect(),
        };
        tick_actor(&mut actor, RouteTarget::Hero, &mut world);
        assert_eq!(actor.opacity, 77);
    }
}
