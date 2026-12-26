//! Independent parallel common-event stacks sharing the foreground global banks.
use std::collections::{HashMap, HashSet};
use crate::interpreter::{Host, Interpreter, ReservedCommonEvent};
use crate::wolfformat::common_event::CommonEvent;

#[derive(Default)]
pub struct CommonRunners {
    definitions: Vec<CommonEvent>,
    runners: HashMap<i32, Interpreter>,
    active: HashSet<i32>,
    fired_auto: HashSet<i32>,
    reserved: Vec<ReservedCommonEvent>,
}

impl CommonRunners {
    pub fn new(main: &Interpreter) -> Self {
        Self {
            definitions: main.common_event_definitions().to_vec(),
            ..Self::default()
        }
    }

    pub fn diagnostics(&self) -> String {
        let mut rows:Vec<_>=self.runners.iter().map(|(id,runner)|
            (*id,format!("common={id} active={} pc={} blocked={:?} finished={}",self.active.contains(id),runner.current_pc(),runner.blocking(),runner.is_finished()))).collect();
        rows.sort_by_key(|row|row.0);
        rows.into_iter().map(|row|row.1).collect::<Vec<_>>().join("\n")
    }

    pub fn take_reserved(&mut self) -> Vec<ReservedCommonEvent> {
        std::mem::take(&mut self.reserved)
    }

    fn condition_value(&self, main: &Interpreter, raw: i32) -> i32 {
        if (15_000_000..16_000_000).contains(&raw) {
            let id = (raw - 15_000_000) / 100;
            let slot = (raw - 15_000_000) % 100;
            self.runners
                .get(&id)
                .and_then(|runner| {
                    runner
                        .variables
                        .get(&crate::interpreter::refs::self_var_key(slot))
                })
                .or_else(|| {
                    main.common_self_store
                        .get(&id)
                        .and_then(|(numbers, _)| {
                            numbers.get(&crate::interpreter::refs::self_var_key(slot))
                        })
                })
                .copied()
                .unwrap_or(0)
        } else {
            main.variables
                .get(&crate::interpreter::refs::decode_variable_ref(raw))
                .copied()
                .unwrap_or(0)
        }
    }

    pub fn next_auto(&mut self, main: &Interpreter) -> Result<Option<CommonEvent>, String> {
        let mut selected = None;
        for event in self.definitions.clone() {
            if event.run_condition != 1 {
                continue;
            }
            let enabled = event.automatically_active(&mut |raw| self.condition_value(main, raw))?;
            if !enabled {
                self.fired_auto.remove(&event.id);
            } else if selected.is_none() && !self.fired_auto.contains(&event.id) {
                self.fired_auto.insert(event.id);
                selected = Some(event);
            }
        }
        Ok(selected)
    }

    pub fn tick(&mut self, main: &mut Interpreter, host: &mut dyn Host, budget_per_event: usize) -> Result<(), String> {
        // Validate all predicates before running any event this frame.
        let mut enabled = Vec::with_capacity(self.definitions.len());
        for event in &self.definitions {
            let active = if event.run_condition == 2 || event.run_condition == 3 {
                event.automatically_active(&mut |raw| self.condition_value(main, raw))?
            } else {
                false
            };
            enabled.push(active);
        }
        // Create the parallel stacks only after every predicate validated,
        // so a conditional event's CSelf bank exists before it first runs.
        for event in &self.definitions {
            if (event.run_condition == 2 || event.run_condition == 3)
                && !self.runners.contains_key(&event.id)
            {
                let mut runner = main.common_runner();
                if runner.common_event_definitions().is_empty() {
                    runner.set_common_event_definitions(self.definitions.clone());
                }
                self.runners.insert(event.id, runner);
            }
        }
        for (event, enabled) in self.definitions.iter().zip(enabled) {
            if !enabled { self.active.remove(&event.id); continue; }
            let runner = self.runners.get_mut(&event.id).unwrap();
            if !self.active.contains(&event.id) || runner.is_finished() {
                runner.start_common_event_commands(event.id, event.commands.clone());
            }
            self.active.insert(event.id);
            main.tick_common_runner(runner, host, budget_per_event);
            self.reserved.extend(runner.take_reserved_common_events());
            if let Some((map, x, y)) = runner.take_teleport() {
                return Err(format!("parallel common event {} requested unwired teleport {map} at {x},{y}", event.id));
            }
            if matches!(runner.blocking(), Some(crate::interpreter::Blocking::Message(_) | crate::interpreter::Blocking::Choices(_))) {
                return Err(format!("parallel common event {} requires unwired foreground UI ownership", event.id));
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wolfformat::event_command::EventCommand;
    struct TestHost;
    impl Host for TestHost {}
    fn definition(id: i32, mode: i32) -> CommonEvent {
        CommonEvent { id, run_condition: mode, condition_raw: 0x20 | mode,
            condition_variable: Some(2_000_010), condition_value: Some(1),
            condition_block: vec![], title: format!("event{id}"), commands: vec![EventCommand {
                command_type: 121, param_count: 5, params: vec![7, 1, 0, 0x100],
                branch_depth: 0, strings: vec![], route: None,
            }], number_arg_count: 0, string_arg_count: 0,
            numeric_arg_defaults: vec![], return_self_index: -1 }
    }
    #[test]
    fn parallel_ui_request_returns_error_after_restoring_foreground_banks() {
        let mut main = Interpreter::new(60);
        main.variables.insert(99, 123);
        main.set_database(crate::interpreter::database::Database::default());
        let mut event = definition(1, 3);
        event.commands = vec![EventCommand { command_type: 101, param_count: 1,
            params: vec![], branch_depth: 0, strings: vec!["parallel message".into()], route: None }];
        let mut runners = CommonRunners { definitions: vec![event], ..Default::default() };
        let error = runners.tick(&mut main, &mut TestHost, 100).unwrap_err();
        assert!(error.contains("common event 1"));
        assert!(error.contains("UI ownership"));
        assert_eq!(main.variables.get(&99), Some(&123));
        assert!(main.database().is_some());
        assert!(runners.runners.get(&1).unwrap().database().is_none());
    }

    #[test]
    fn always_runner_restarts_and_conditional_runner_uses_live_globals() {
        let mut main = Interpreter::new(60);
        let mut runners = CommonRunners { definitions: vec![definition(1, 3), definition(2, 2)], ..Default::default() };
        runners.tick(&mut main, &mut TestHost, 100).unwrap();
        assert_eq!(main.variables.get(&7), Some(&1));
        main.variables.insert(10, 1);
        runners.tick(&mut main, &mut TestHost, 100).unwrap();
        assert_eq!(main.variables.get(&7), Some(&3));
        main.variables.insert(10, 0);
        runners.tick(&mut main, &mut TestHost, 100).unwrap();
        assert_eq!(main.variables.get(&7), Some(&4));
        assert!(!runners.active.contains(&2));
    }
    #[test]
    fn auto_event_fires_once_until_its_condition_rearms() {
        let mut main = Interpreter::new(60);
        let mut runners = CommonRunners {
            definitions: vec![definition(1, 1)],
            ..Default::default()
        };
        assert!(runners.next_auto(&main).unwrap().is_none());
        main.variables.insert(10, 1);
        assert_eq!(runners.next_auto(&main).unwrap().map(|event| event.id), Some(1));
        assert!(runners.next_auto(&main).unwrap().is_none());
        main.variables.insert(10, 0);
        assert!(runners.next_auto(&main).unwrap().is_none());
        main.variables.insert(10, 1);
        assert_eq!(runners.next_auto(&main).unwrap().map(|event| event.id), Some(1));
    }

    #[test]
    fn parallel_condition_reads_the_owning_events_cself_bank() {
        let mut main = Interpreter::new(60);
        main.variables
            .insert(crate::interpreter::refs::self_var_key(23), 1);
        let mut event = definition(7, 2);
        event.condition_variable = Some(1_600_023);
        let mut runners = CommonRunners {
            definitions: vec![event],
            ..Default::default()
        };
        runners.tick(&mut main, &mut TestHost, 100).unwrap();
        assert_eq!(main.variables.get(&7), None);
        runners
            .runners
            .get_mut(&7)
            .unwrap()
            .variables
            .insert(crate::interpreter::refs::self_var_key(23), 1);
        runners.tick(&mut main, &mut TestHost, 100).unwrap();
        assert_eq!(main.variables.get(&7), Some(&1));
    }

    #[test]
    fn parallel_reserve_is_drained_for_the_foreground() {
        let mut main = Interpreter::new(60);
        main.set_common_event_definitions(vec![definition(9, 0)]);
        let mut event = definition(1, 3);
        event.commands = vec![EventCommand {
            command_type: 211,
            param_count: 3,
            params: vec![500_009, 0],
            branch_depth: 0,
            strings: vec![],
            route: None,
        }];
        let mut runners = CommonRunners {
            definitions: vec![event],
            ..Default::default()
        };
        runners.tick(&mut main, &mut TestHost, 100).unwrap();
        let reserved = runners.take_reserved();
        assert_eq!(reserved.len(), 1);
        assert_eq!(reserved[0].id, 9);
    }

    #[test]
    fn undecoded_predicate_stops_before_any_runner_executes() {
        let mut main = Interpreter::new(60);
        let mut conditional = definition(2, 2);
        conditional.condition_variable = None;
        let mut runners = CommonRunners { definitions: vec![definition(1, 3), conditional], ..Default::default() };
        assert!(runners.tick(&mut main, &mut TestHost, 100).is_err());
        assert!(main.variables.is_empty());
        assert!(runners.runners.is_empty());
    }
}
