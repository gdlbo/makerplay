//! Sound requests (opcode 140) and their parameter layout.
//!
//! The options word packs four fields: process type in bits 0..3 (0
//! playback, 1 preload, 2 release one preloaded entry, 3 release
//! every preloaded entry), channel in bits 4..7 (0 BGM, 1
//! BGS, 2 SE), a signed system-database entry in bits 8..23 (-1 stops
//! the channel), and the source type in bits 24..31 (0 database entry,
//! 1 variable naming an entry, 2 filename in `strings[0]`, where an
//! empty name also stops the channel). Older editors sign-extend the
//! stop entry into the source byte (`0xFFFFFF00`), newer ones mask it
//! (`0x00FFFF00`); both are stops.
//!
//! The remaining words are fade frames (BGM/BGS) or delay frames (SE
//! playback), the entry variable, start position in milliseconds,
//! volume and frequency in percent (0 means 100; settable in filename
//! mode, an override when nonzero in database mode), and the loop
//! point in milliseconds for the looping channels. Any of them may be
//! a variable reference instead of a literal. Words past the eighth
//! (newer editors append more) are accepted and not applied: an extra
//! word must not silence the whole request. The eighth word itself
//! (params[7]) is likewise not applied; its meaning is
//! not established, so it stays unapplied rather than guessed.
//! `fade_frames` fades a play request in and a stop request out.
use crate::interpreter::database::{Database, Kind};
use crate::interpreter::refs::is_variable_ref;
use crate::wolfformat::event_command::EventCommand;

#[derive(Debug, Clone, PartialEq)]
pub struct SoundRequest {
    /// Process type: 0 playback, 1 preload into the decode cache,
    /// 2 release the named cached decode, 3 release every cached
    /// decode. Preload/release never start or stop a voice.
    pub process: i32,
    pub channel: i32,
    /// Database entry, `0xFFFF` for a stop, -1 for a filename request.
    pub resource_id: i32,
    pub data_path: String,
    pub volume_percent: i32,
    pub frequency_percent: i32,
    pub fade_frames: i32,
    pub looping: bool,
    /// Playback start offset; 0 starts at the beginning.
    pub start_ms: i32,
    /// Loop restart offset for looping channels; 0 loops the whole file
    /// (or the file's own loop tags, when it carries them).
    pub loop_point_ms: i32,
    /// Frames to wait before an SE starts.
    pub delay_frames: i32,
}

impl SoundRequest {
    fn stop(process: i32, channel: i32, fade_frames: i32) -> Self {
        Self {
            process,
            channel,
            resource_id: 0xFFFF,
            data_path: String::new(),
            volume_percent: 100,
            frequency_percent: 100,
            fade_frames,
            looping: false,
            start_ms: 0,
            loop_point_ms: 0,
            delay_frames: 0,
        }
    }
}

/// Resolves opcode 140. `read_number` reads a raw variable reference
/// (the caller decodes the namespace); literals never reach it.
/// `expand_filename` expands string escapes (`\s[5]`, `\cself[2]`) in a
/// filename-form name. The database is only needed for entry forms.
pub fn resolve(
    command: &EventCommand,
    database: Option<&Database>,
    read_number: &dyn Fn(i32) -> i32,
    expand_filename: &dyn Fn(&str) -> String,
) -> Result<SoundRequest, String> {
    if command.command_type != 140 {
        return Err("not a sound command".into());
    }
    let options = *command.params.first().ok_or("sound command has no options")?;
    let process = options & 0xF;
    if !matches!(process, 0 | 1 | 2 | 3) {
        return Err(format!("sound process type {process} is not implemented"));
    }
    let channel = (options >> 4) & 0xF;
    if channel > 2 {
        return Err(format!("unsupported sound channel {channel}"));
    }
    let entry = ((options >> 8) & 0xFFFF) as i16 as i32;
    let source = (options >> 24) & 0xFF;
    // A word past the options: a variable reference reads through, a
    // literal stands. Missing words (older editors write fewer) are 0.
    let word = |index: usize| {
        let raw = command.params.get(index).copied().unwrap_or(0);
        if is_variable_ref(raw) { read_number(raw) } else { raw }
    };
    let fade_or_delay = word(1).max(0);
    let start_ms = word(3).max(0);
    let loop_point_ms = if channel < 2 { word(6).max(0) } else { 0 };
    let percent = |index: usize| match word(index) {
        0 => None,
        value => Some(value),
    };
    let play = |resource_id: i32,
                data_path: String,
                volume_percent: i32,
                frequency_percent: i32|
     -> SoundRequest {
        SoundRequest {
            process,
            channel,
            resource_id,
            data_path,
            volume_percent,
            frequency_percent,
            fade_frames: if channel == 2 { 0 } else { fade_or_delay },
            looping: channel < 2,
            start_ms,
            loop_point_ms,
            delay_frames: if channel == 2 { fade_or_delay } else { 0 },
        }
    };

    match source {
        2 => {
            let raw = command.strings.first().map(String::as_str).unwrap_or("");
            let expanded = expand_filename(raw);
            // Hidden filename form: name, then volume, frequency and
            // loop point on following lines, overriding the words.
            let mut lines = expanded.lines();
            let first_line = lines.next().unwrap_or("").trim();
            // A leftover `\tag[...]` is an escape the caller could not
            // expand (a database reference, say), not a path separator.
            let unexpanded = first_line.match_indices('\\').any(|(index, _)| {
                let rest = &first_line[index + 1..];
                let tag_len = rest.chars().take_while(|c| c.is_ascii_alphabetic()).count();
                tag_len > 0 && rest[tag_len..].starts_with('[')
            });
            if unexpanded {
                return Err(format!("unexpanded sound filename {first_line}"));
            }
            let name = first_line.replace('\\', "/");
            let line_number = |line: Option<&str>| {
                line.and_then(|text| text.trim().parse::<i32>().ok())
                    .filter(|value| *value != 0)
            };
            let volume = line_number(lines.next()).or_else(|| percent(4)).unwrap_or(100);
            let frequency = line_number(lines.next()).or_else(|| percent(5)).unwrap_or(100);
            let loop_point = line_number(lines.next())
                .map(|value| value.max(0))
                .unwrap_or(loop_point_ms);
            if name.is_empty() {
                return Ok(SoundRequest::stop(process, channel, fade_or_delay));
            }
            let name = name.trim_start_matches('/');
            let data_path = if name.get(..5).is_some_and(|prefix| prefix.eq_ignore_ascii_case("Data/")) {
                name.to_string()
            } else {
                format!("Data/{name}")
            };
            let mut request = play(-1, data_path, volume, frequency);
            request.loop_point_ms = if channel < 2 { loop_point } else { 0 };
            Ok(request)
        }
        0 | 1 | 0xFF => {
            let entry = if source == 1 {
                // The variable names the entry; its raw word is always a
                // reference, even when it decodes to a small slot.
                let raw = command.params.get(2).copied().unwrap_or(0);
                if is_variable_ref(raw) { read_number(raw) } else { raw }
            } else {
                entry
            };
            if entry == -1 {
                return Ok(SoundRequest::stop(process, channel, fade_or_delay));
            }
            if source == 0xFF {
                return Err(format!("unsupported sound source type {source}"));
            }
            if entry < 0 {
                return Err(format!("unsupported sound entry {entry}"));
            }
            let database = database.ok_or("sound system database is absent")?;
            let bank = database.bank(Kind::System).ok_or("sound system database is absent")?;
            let sound_type = bank
                .types
                .get((channel + 1) as usize)
                .ok_or("sound resource list is absent")?;
            if sound_type.entries.get(entry as usize).is_none() {
                return Err(format!(
                    "sound resource {entry} is absent from channel {channel}"
                ));
            }
            if !sound_type.is_string_field(0)
                || !sound_type.is_number_field(1)
                || !sound_type.is_number_field(2)
            {
                return Err("invalid sound resource field layout".into());
            }
            let name = sound_type.read_string(entry as usize, 0).replace('\\', "/");
            if name.is_empty() {
                return Err(format!("sound resource {entry} has no file"));
            }
            let entry_percent = |field| match sound_type.read_number(entry as usize, field) {
                0 => 100,
                value => value,
            };
            let volume = percent(4).unwrap_or_else(|| entry_percent(1));
            let frequency = percent(5).unwrap_or_else(|| entry_percent(2));
            let data_path = if name.get(..5).is_some_and(|prefix| prefix.eq_ignore_ascii_case("Data/")) {
                name
            } else {
                format!("Data/{name}")
            };
            Ok(play(entry, data_path, volume, frequency))
        }
        _ => Err(format!("unsupported sound source type {source}")),
    }
}

/// Entry-form resolution without variable access: variable sources and
/// variable-valued words read as 0, filename escapes stay unexpanded.
pub fn resolve_resource(command: &EventCommand, database: &Database) -> Result<SoundRequest, String> {
    resolve(
        command,
        Some(database),
        &|_| 0,
        &|name| name.to_string(),
    )
}

/// Gain `remaining` frames before a fade from `from` to `to` ends. Mirrors
/// `wolfSoundFadeGain` in the Kotlin runtime.
pub fn fade_gain(from: f32, to: f32, total: i32, remaining: i32) -> f32 {
    if total <= 0 {
        return to;
    }
    let progress = ((total - remaining) as f32 / total as f32).clamp(0.0, 1.0);
    from + (to - from) * progress
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::interpreter::database::{Bank, EntryState, TypeState};

    fn database() -> Database {
        let blank = || TypeState::new(String::new(), vec![], vec![], vec![], vec![]);
        let sound = TypeState::new(
            "SE".into(),
            vec![],
            vec![],
            vec![2000, 1000, 1001],
            vec![
                EntryState {
                    numbers: vec![0, 0],
                    strings: vec!["SystemFile/test.mp3".into()],
                },
                EntryState {
                    numbers: vec![50, 200],
                    strings: vec!["Data\\SE\\hit.ogg".into()],
                },
            ],
        );
        Database::new(None, Some(Bank::new(vec![blank(), blank(), blank(), sound])), None)
    }

    fn command(params: Vec<i32>, strings: Vec<&str>) -> EventCommand {
        EventCommand {
            command_type: 140,
            param_count: (params.len() + 1) as u8,
            params,
            branch_depth: 0,
            strings: strings.into_iter().map(str::to_string).collect(),
            route: None,
        }
    }

    #[test]
    fn sound_list_resolves_path_defaults_and_channel() {
        let db = database();
        let mut cmd = command(vec![0x20, 0], vec![]);
        let sound = resolve_resource(&cmd, &db).unwrap();
        assert_eq!(sound.data_path, "Data/SystemFile/test.mp3");
        assert_eq!((sound.volume_percent, sound.frequency_percent), (100, 100));
        assert!(!sound.looping);
        cmd.params[0] = 0x120;
        cmd.params[1] = 45; // SE delay, not a fade.
        let delayed = resolve_resource(&cmd, &db).unwrap();
        assert_eq!(delayed.data_path, "Data/SE/hit.ogg");
        assert_eq!(
            (delayed.volume_percent, delayed.frequency_percent, delayed.delay_frames, delayed.fade_frames),
            (50, 200, 45, 0)
        );
        cmd.params[0] = 0x220;
        assert!(resolve_resource(&cmd, &db).is_err());
        cmd.params[0] = -224; // 0xFFFFFF20, stop all SE voices.
        cmd.params[1] = 0;
        assert_eq!(resolve_resource(&cmd, &db).unwrap().resource_id, 65535);
        cmd.params[0] = -256;
        cmd.params[1] = 30;
        assert_eq!(resolve_resource(&cmd, &db).unwrap().fade_frames, 30);
        // Masked stop entry, as newer editors write it.
        cmd.params = vec![0x00FF_FF00, 200, 0, 0];
        let stop = resolve(&cmd, None, &|_| 0, &|name| name.into()).unwrap();
        assert_eq!((stop.channel, stop.resource_id, stop.fade_frames), (0, 65535, 200));
    }

    #[test]
    fn filename_form_resolves_channel_volume_and_stop() {
        // Nasu title BGM and SE pickup, Misao footstep and voice lines.
        let bgm = resolve(
            &command(vec![33554432, 0, 0, 0, 30, 100, 0, 0], vec!["BGM/Nasu_Title_screen.WAV"]),
            None,
            &|_| 0,
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!(
            (bgm.channel, bgm.resource_id, bgm.data_path.as_str(), bgm.volume_percent, bgm.looping),
            (0, -1, "Data/BGM/Nasu_Title_screen.WAV", 30, true)
        );
        let se = resolve(
            &command(vec![33554464, 10, 0, 0, 30, 70, 2, 0], vec!["SE/PlayerStep.wav"]),
            None,
            &|_| 0,
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!(
            (se.channel, se.volume_percent, se.frequency_percent, se.delay_frames, se.loop_point_ms),
            (2, 30, 70, 10, 0)
        );
        // Volume 0 is the manual's "standard volume", not silence.
        let step = resolve(
            &command(vec![33554464, 0, 0, 0, 0, 0], vec!["SE/☆足音(草).ogg"]),
            None,
            &|_| 0,
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!((step.volume_percent, step.frequency_percent), (100, 100));
        // Empty filename stops the channel; BGS carries a loop word.
        let stop = resolve(
            &command(vec![33554448, 0, 0, 0, 100, 100, 0], vec![""]),
            None,
            &|_| 0,
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!((stop.channel, stop.resource_id), (1, 65535));
        // Volume may be a variable reference.
        let voiced = resolve(
            &command(vec![33554464, 0, 0, 0, 2000017, 100], vec!["SE/☆bechyo.ogg"]),
            None,
            &|raw| if raw == 2000017 { 65 } else { 0 },
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!(voiced.volume_percent, 65);
        // Multiline filename overrides volume/frequency/loop.
        let lined = resolve(
            &command(vec![33554432, 0, 0, 0, 30, 100, 0, 0], vec!["BGM/theme.ogg\n80\n120\n1500"]),
            None,
            &|_| 0,
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!(
            (lined.volume_percent, lined.frequency_percent, lined.loop_point_ms),
            (80, 120, 1500)
        );
    }

    #[test]
    fn variable_form_names_the_entry() {
        let db = database();
        // Misao common-event SE: the CSelf variable holds the entry.
        let request = resolve(
            &command(vec![16777248, 0, 1600033, 0, 0, 0, 1, 0], vec![]),
            Some(&db),
            &|raw| if raw == 1600033 { 1 } else { 0 },
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!((request.channel, request.resource_id, request.data_path.as_str()), (2, 1, "Data/SE/hit.ogg"));
        // A variable holding -1 stops the channel.
        let stop = resolve(
            &command(vec![16777248, 0, 9000018, 0], vec![]),
            Some(&db),
            &|_| -1,
            &|name| name.into(),
        )
        .unwrap();
        assert_eq!(stop.resource_id, 65535);
    }

    #[test]
    fn unsupported_forms_fail_explicitly() {
        let db = database();
        // Unknown process type, unknown source, channel past SE.
        assert!(resolve_resource(&command(vec![0x24, 0], vec![]), &db).is_err());
        assert!(resolve_resource(&command(vec![0x0300_0020, 0], vec![]), &db).is_err());
        assert!(resolve_resource(&command(vec![0x30, 0], vec![]), &db).is_err());
        assert!(resolve_resource(&command(vec![], vec![]), &db).is_err());
        // Words past the eighth are ignored, not a rejection.
        let extra = resolve_resource(
            &command(vec![0x20, 0, 0, 0, 0, 0, 0, 7, 8, 9], vec![]), &db,
        ).unwrap();
        assert_eq!(extra.data_path, "Data/SystemFile/test.mp3");
    }

    #[test]
    fn preload_and_free_resolve_like_playback() {
        let db = database();
        // SE entry 1 with process 1 (preload), 2 (release one) and
        // 3 (release all preloaded; the named entry still resolves).
        let preload = resolve_resource(&command(vec![0x121, 0], vec![]), &db).unwrap();
        assert_eq!((preload.process, preload.channel, preload.data_path.as_str()),
            (1, 2, "Data/SE/hit.ogg"));
        let release = resolve_resource(&command(vec![0x122, 0], vec![]), &db).unwrap();
        assert_eq!((release.process, release.data_path.as_str()), (2, "Data/SE/hit.ogg"));
        let free = resolve_resource(&command(vec![0x123, 0], vec![]), &db).unwrap();
        assert_eq!((free.process, free.data_path.as_str()), (3, "Data/SE/hit.ogg"));
        // Filename form keeps its process; an empty name is a no-resource
        // request, not a channel stop, under preload/free.
        let named = resolve(
            &command(vec![33554432 + 3, 0, 0, 0, 30, 100, 0, 0], vec!["BGM/theme.ogg"]),
            None, &|_| 0, &|name| name.into(),
        ).unwrap();
        assert_eq!((named.process, named.data_path.as_str()), (3, "Data/BGM/theme.ogg"));
        let empty = resolve(
            &command(vec![33554432 + 1, 0], vec![""]),
            None, &|_| 0, &|name| name.into(),
        ).unwrap();
        assert_eq!((empty.process, empty.resource_id), (1, 0xFFFF));
    }

    #[test]
    fn fade_gain_interpolates_both_directions() {
        assert_eq!(fade_gain(0.0, 1.0, 31, 31), 0.0);
        assert_eq!(fade_gain(0.0, 1.0, 31, 0), 1.0);
        assert_eq!(fade_gain(1.0, 0.0, 31, 0), 0.0);
        assert!((fade_gain(0.0, 0.5, 11, 6) - 0.5 * 5.0 / 11.0).abs() < 1e-6);
        assert_eq!(fade_gain(0.25, 1.0, 0, 0), 1.0);
    }
}
