//! Parallel map-event stacks (trigger condition 2), one per event.
//!
//! Games drive presentation from parallel map events — map zoom, parallax
//! pictures, HUD refresh — so without these runners a map renders at its
//! raw tile size with none of the author's framing. Semantics mirror the
//! Kotlin backend: a runner starts when its page becomes the active
//! parallel page, restarts after finishing while the page stays active,
//! and is dropped when the active page changes or stops being parallel.
use std::collections::HashMap;
use crate::frame_host::LoopHost;
use crate::interpreter::{Interpreter, ReservedCommonEvent};
use crate::wolfformat::map::MapEvent;

#[derive(Default)]
pub struct MapRunners {
    map: String,
    runners: HashMap<i32, Interpreter>,
    active_pages: HashMap<i32, usize>,
    reserved: Vec<ReservedCommonEvent>,
}

impl MapRunners {
    pub fn diagnostics(&self) -> String {
        let mut rows: Vec<_> = self.runners.iter().map(|(id, runner)|
            (*id, format!("parallel-map={id} page={:?} pc={} blocked={:?} finished={}",
                self.active_pages.get(id), runner.current_pc(), runner.blocking(),
                runner.is_finished()))).collect();
        rows.sort_by_key(|row| row.0);
        rows.into_iter().map(|row| row.1).collect::<Vec<_>>().join("\n")
    }

    pub fn take_reserved(&mut self) -> Vec<ReservedCommonEvent> {
        std::mem::take(&mut self.reserved)
    }

    /// Ticks every active parallel page once. Returns a teleport request
    /// from a runner, if one fired, for the caller to apply to the session.
    pub fn tick(&mut self, main: &mut Interpreter, host: &mut LoopHost, map: &str,
        events: &[MapEvent], budget_per_event: usize)
        -> Result<Option<(i32, i32, i32)>, String>
    {
        if self.map != map {
            self.map = map.to_string();
            self.runners.clear();
            self.active_pages.clear();
        }
        // Resolve active pages first so a bad condition never partially
        // starts or drops runners this frame.
        let mut active: Vec<(i32, Option<(usize, Vec<crate::wolfformat::event_command::EventCommand>)>)> =
            Vec::with_capacity(events.len());
        for event in events {
            let page = {
                let runner = self.runners.get(&event.event_id);
                event.active_page(&mut |raw| {
                    use crate::interpreter::refs::{decode_variable_ref, is_self_var_key};
                    let key = decode_variable_ref(raw);
                    if is_self_var_key(key) {
                        runner.and_then(|r| r.variables.get(&key)).copied().unwrap_or(0)
                    } else {
                        main.variables.get(&key).copied().unwrap_or(0)
                    }
                }).map_err(|error| format!("event {}: {error}", event.event_id))?
            };
            let parallel = page.and_then(|(index, page)| {
                (page.trigger_condition == 2).then(|| (index, page.commands.clone()))
            });
            active.push((event.event_id, parallel));
        }
        let mut teleport = None;
        for (event_id, parallel) in active {
            let Some((index, commands)) = parallel else {
                self.runners.remove(&event_id);
                self.active_pages.remove(&event_id);
                continue;
            };
            let runner = self.runners.entry(event_id).or_insert_with(|| main.common_runner());
            if self.active_pages.get(&event_id) != Some(&index) || runner.is_finished() {
                runner.start(commands);
                self.active_pages.insert(event_id, index);
            }
            host.current_map_event = Some(event_id);
            main.tick_common_runner(runner, host, budget_per_event);
            self.reserved.extend(runner.take_reserved_common_events());
            if let Some(request) = runner.take_teleport() {
                teleport = Some(request);
            }
            // A parallel page blocked on a message/choice stays blocked:
            // foreground UI ownership is not wired for parallel stacks,
            // and killing the game over it would be worse than a stalled
            // background script. Diagnostics surface the state.
        }
        host.current_map_event = None;
        Ok(teleport)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wolfformat::event_command::{EventCommand, MoveRoute};
    use crate::wolfformat::map::MapPage;

    fn event(id: i32, trigger: i32, commands: Vec<EventCommand>) -> MapEvent {
        MapEvent { event_id: id, title: String::new(), x: 0, y: 0, pages: vec![MapPage {
            graphic_chip_id: -1, graphic_file: String::new(), graphic_row: 0, graphic_col: 0,
            graphic_opacity: 255, graphic_render_mode: 0, trigger_condition: trigger,
            trigger_switches: [0, 0, 0, 0], trigger_variables: [0, 0, 0, 0],
            trigger_values: [0, 0, 0, 0], commands,
            route: MoveRoute { animation_frequency: 0, move_speed: 0, move_frequency: 0,
                move_route_mode: 0, behavior_options_raw: 0, route_options_raw: 0, steps: vec![] },
            shadow_graphic_id: 0, range_extension_x: 0, range_extension_y: 0,
        }] }
    }

    fn set_var(key: i32, value: i32) -> EventCommand {
        // 121 set variable: params [target, op, operand-kind, value...] as in
        // common_runners tests (0x100 = literal marker used there).
        EventCommand { command_type: 121, param_count: 5, params: vec![key, 1, 0, 0x100 | value],
            branch_depth: 0, strings: vec![], route: None }
    }

    #[test]
    fn parallel_page_runs_and_restarts_while_active() {
        let mut main = Interpreter::new(60);
        let events = vec![event(1, 2, vec![set_var(7, 1)])];
        let mut runners = MapRunners::default();
        for _ in 0..3 {
            runners.tick(&mut main, &mut LoopHost::default(), "Map000", &events, 256).unwrap();
        }
        assert_eq!(main.variables.get(&7), Some(&3), "finished parallel page restarts each frame");
    }

    #[test]
    fn non_parallel_pages_never_run_and_map_change_drops_runners() {
        let mut main = Interpreter::new(60);
        let mut runners = MapRunners::default();
        let autorun = vec![event(1, 1, vec![set_var(7, 1)])];
        runners.tick(&mut main, &mut LoopHost::default(), "Map000", &autorun, 256).unwrap();
        assert!(main.variables.is_empty());
        let parallel = vec![event(1, 2, vec![set_var(7, 1)])];
        runners.tick(&mut main, &mut LoopHost::default(), "Map000", &parallel, 256).unwrap();
        assert_eq!(main.variables.get(&7), Some(&1));
        runners.tick(&mut main, &mut LoopHost::default(), "Map001", &[], 256).unwrap();
        assert!(runners.runners.is_empty());
    }
}
