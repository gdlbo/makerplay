//! Standard MIDI File rendering for WOLF BGM/SE.
//!
//! WOLF deployments ship `.mid` music (the original engine plays it through
//! a General MIDI synth). There is no soundfont in the deployment, so this
//! renders with a small built-in synth: harmonic oscillators with
//! program-family envelopes, a noise/sine drum kit on channel 10, channel
//! volume/pan/expression, sustain pedal, pitch bend, and modulation, all
//! applied continuously over each note. It will not sound
//! like the Windows GS synth, but notes, timing, and balance are faithful.
//!
//! Rendering splits the timeline into chunks rendered in parallel; each
//! voice is a pure function of time, so chunks need no shared state.

pub const SAMPLE_RATE: u32 = 44_100;
const MAX_DURATION_SECONDS: f64 = 600.0;

pub fn is_midi(data: &[u8]) -> bool {
    (data.len() >= 14 && &data[..4] == b"MThd") || unwrap_rmi(data).is_some()
}

/// RIFF MIDI (`.rmi`): a `RMID` RIFF form whose `data` chunk holds a
/// Standard MIDI File. Some WOLF-era tools shipped BGM this way.
fn unwrap_rmi(data: &[u8]) -> Option<&[u8]> {
    if data.len() < 12 || &data[0..4] != b"RIFF" || &data[8..12] != b"RMID" {
        return None;
    }
    let mut offset = 12usize;
    while offset + 8 <= data.len() {
        let size = u32::from_le_bytes(data[offset + 4..offset + 8].try_into().ok()?) as usize;
        let body = offset + 8;
        let chunk = data.get(body..body.saturating_add(size))?;
        if &data[offset..offset + 4] == b"data" && chunk.len() >= 14 && &chunk[..4] == b"MThd" {
            return Some(chunk);
        }
        offset = body.checked_add(size + (size & 1))?;
    }
    None
}

struct Note {
    start: f64,
    end: f64,
    channel: u8,
    key: u8,
    velocity: u8,
    program: u8,
    /// Channel controls over the note, sorted by absolute time; the first
    /// point is the state at note-on.
    controls: Vec<ControlPoint>,
    /// Oscillator cycles accumulated at each control point, so a sample
    /// needs only its own segment instead of re-integrating the whole note.
    control_cycles: Vec<f64>,
}

#[derive(Clone, Copy)]
struct ControlPoint {
    time: f64,
    bend_semitones: f32,
    gain: f32,
    pan: f32,
    modulation: f32,
}

struct ControlEvent {
    tick: u64,
    channel: u8,
    bend_semitones: f32,
    gain: f32,
    pan: f32,
    modulation: f32,
}

struct ChannelState {
    program: u8,
    volume: f32,
    expression: f32,
    pan: f32,
    bend: f32,
    /// Pitch-bend range in semitones (RPN 0,0); GM default is 2.
    bend_range: f32,
    rpn_msb: u8,
    rpn_lsb: u8,
    modulation: f32,
    sustain: bool,
}

impl Default for ChannelState {
    fn default() -> Self {
        Self {
            program: 0,
            volume: 100.0 / 127.0,
            expression: 1.0,
            pan: 0.0,
            bend: 0.0,
            bend_range: 2.0,
            rpn_msb: 127,
            rpn_lsb: 127,
            modulation: 0.0,
            sustain: false,
        }
    }
}

struct Reader<'a> {
    data: &'a [u8],
    offset: usize,
}

impl<'a> Reader<'a> {
    fn bytes(&mut self, count: usize) -> Result<&'a [u8], String> {
        let slice = self
            .data
            .get(self.offset..self.offset + count)
            .ok_or("MIDI file is truncated")?;
        self.offset += count;
        Ok(slice)
    }

    fn u8(&mut self) -> Result<u8, String> {
        Ok(self.bytes(1)?[0])
    }

    fn u16(&mut self) -> Result<u16, String> {
        Ok(u16::from_be_bytes(self.bytes(2)?.try_into().unwrap()))
    }

    fn u32(&mut self) -> Result<u32, String> {
        Ok(u32::from_be_bytes(self.bytes(4)?.try_into().unwrap()))
    }

    fn vlq(&mut self) -> Result<u32, String> {
        let mut value = 0u32;
        for _ in 0..5 {
            let byte = self.u8()?;
            value = (value << 7) | u32::from(byte & 0x7f);
            if byte & 0x80 == 0 {
                return Ok(value);
            }
        }
        Err("MIDI variable-length quantity is too long".into())
    }
}

enum Division {
    Ppq(u16),
    Smpte { fps: f64, ticks_per_frame: u8 },
}

struct TempoMap {
    division: Division,
    /// (tick, microseconds per quarter note), sorted by tick.
    tempos: Vec<(u64, u32)>,
}

impl TempoMap {
    fn seconds(&self, tick: u64) -> f64 {
        match self.division {
            Division::Smpte {
                fps,
                ticks_per_frame,
            } => tick as f64 / (fps * f64::from(ticks_per_frame)),
            Division::Ppq(ppq) => {
                let mut seconds = 0.0;
                let mut last_tick = 0u64;
                let mut tempo = 500_000u32;
                for &(tempo_tick, next_tempo) in &self.tempos {
                    if tempo_tick >= tick {
                        break;
                    }
                    seconds += (tempo_tick - last_tick) as f64 * f64::from(tempo)
                        / (f64::from(ppq) * 1_000_000.0);
                    last_tick = tempo_tick;
                    tempo = next_tempo;
                }
                seconds
                    + (tick - last_tick) as f64 * f64::from(tempo) / (f64::from(ppq) * 1_000_000.0)
            }
        }
    }
}

struct RawNote {
    start_tick: u64,
    end_tick: u64,
    channel: u8,
    key: u8,
    velocity: u8,
    program: u8,
    volume: f32,
    pan: f32,
    bend_semitones: f32,
    modulation: f32,
}

struct ParsedMidi {
    tempo_map: TempoMap,
    notes: Vec<RawNote>,
    controls: Vec<ControlEvent>,
    end_tick: u64,
    loop_start_tick: Option<u64>,
    loop_end_tick: Option<u64>,
}

fn parse(data: &[u8]) -> Result<ParsedMidi, String> {
    let data = unwrap_rmi(data).unwrap_or(data);
    if !is_midi(data) {
        return Err("not a Standard MIDI File".into());
    }
    let mut reader = Reader { data, offset: 4 };
    let header_length = reader.u32()? as usize;
    if header_length < 6 {
        return Err("MIDI header is too short".into());
    }
    let format = reader.u16()?;
    if format > 1 {
        return Err(format!("MIDI format {format} is not supported"));
    }
    let track_count = reader.u16()? as usize;
    let division_raw = reader.u16()?;
    if header_length > 6 {
        reader.bytes(header_length - 6)?;
    }
    let division = if division_raw & 0x8000 != 0 {
        let fps_code = (division_raw >> 8) as i8;
        let fps = match fps_code {
            -24 => 24.0,
            -25 => 25.0,
            -29 => 29.97,
            -30 => 30.0,
            other => return Err(format!("unsupported MIDI SMPTE rate {other}")),
        };
        Division::Smpte {
            fps,
            ticks_per_frame: (division_raw & 0xff) as u8,
        }
    } else {
        if division_raw == 0 {
            return Err("MIDI division is zero".into());
        }
        Division::Ppq(division_raw)
    };

    let mut tempos: Vec<(u64, u32)> = Vec::new();
    let mut notes: Vec<RawNote> = Vec::new();
    let mut controls: Vec<ControlEvent> = Vec::new();
    let mut end_tick = 0u64;
    let mut loop_start_tick: Option<u64> = None;
    let mut loop_end_tick: Option<u64> = None;

    for _ in 0..track_count {
        // Skip unknown chunks between tracks.
        loop {
            let chunk_type = reader.bytes(4)?.to_vec();
            let chunk_length = reader.u32()? as usize;
            if &chunk_type == b"MTrk" {
                let track_end = reader.offset + chunk_length;
                if track_end > data.len() {
                    return Err("MIDI track is truncated".into());
                }
                parse_track(
                    data,
                    reader.offset,
                    track_end,
                    &mut tempos,
                    &mut notes,
                    &mut controls,
                    &mut end_tick,
                    &mut loop_start_tick,
                    &mut loop_end_tick,
                )?;
                reader.offset = track_end;
                break;
            }
            reader.bytes(chunk_length)?;
        }
    }
    tempos.sort_by_key(|&(tick, _)| tick);
    controls.sort_by_key(|event| event.tick);
    Ok(ParsedMidi {
        tempo_map: TempoMap { division, tempos },
        notes,
        controls,
        end_tick,
        loop_start_tick,
        loop_end_tick,
    })
}

fn parse_track(
    data: &[u8],
    start: usize,
    end: usize,
    tempos: &mut Vec<(u64, u32)>,
    notes: &mut Vec<RawNote>,
    controls: &mut Vec<ControlEvent>,
    end_tick: &mut u64,
    loop_start_tick: &mut Option<u64>,
    loop_end_tick: &mut Option<u64>,
) -> Result<(), String> {
    let mut reader = Reader {
        data: &data[..end],
        offset: start,
    };
    let mut tick = 0u64;
    let mut running_status: Option<u8> = None;
    let mut channels: [ChannelState; 16] = std::array::from_fn(|_| ChannelState::default());
    // Open notes keyed by (channel, key); a stack per key for overlaps.
    let mut open: std::collections::HashMap<(u8, u8), Vec<RawNote>> =
        std::collections::HashMap::new();
    // Notes released while the sustain pedal is down, per channel.
    let mut sustained: Vec<RawNote> = Vec::new();

    let close_note = |notes: &mut Vec<RawNote>,
                      sustained: &mut Vec<RawNote>,
                      channels: &[ChannelState; 16],
                      mut note: RawNote,
                      at_tick: u64| {
        note.end_tick = at_tick.max(note.start_tick + 1);
        if channels[note.channel as usize].sustain {
            sustained.push(note);
        } else {
            notes.push(note);
        }
    };

    while reader.offset < end {
        tick += u64::from(reader.vlq()?);
        let mut status = reader.u8()?;
        if status < 0x80 {
            status = running_status.ok_or("MIDI running status without a status byte")?;
            reader.offset -= 1;
        }
        match status {
            0xff => {
                running_status = None;
                let meta_type = reader.u8()?;
                let length = reader.vlq()? as usize;
                let payload = reader.bytes(length)?;
                if meta_type == 0x51 && length == 3 {
                    let tempo = (u32::from(payload[0]) << 16)
                        | (u32::from(payload[1]) << 8)
                        | u32::from(payload[2]);
                    if tempo > 0 {
                        tempos.push((tick, tempo));
                    }
                }
                if meta_type == 0x06 {
                    // Marker: loopStart/loopEnd name the BGM loop region.
                    let text = String::from_utf8_lossy(payload).trim().to_ascii_lowercase();
                    match text.as_str() {
                        "loopstart" | "loop start" | "loop" => {
                            if loop_start_tick.is_none() { *loop_start_tick = Some(tick); }
                        }
                        "loopend" | "loop end" => *loop_end_tick = Some(tick),
                        _ => {}
                    }
                }
                if meta_type == 0x2f {
                    break;
                }
            }
            0xf0 | 0xf7 => {
                running_status = None;
                let length = reader.vlq()? as usize;
                reader.bytes(length)?;
            }
            0x80..=0xef => {
                running_status = Some(status);
                let channel = status & 0x0f;
                let kind = status & 0xf0;
                let first = reader.u8()? & 0x7f;
                let second = if kind == 0xc0 || kind == 0xd0 {
                    0
                } else {
                    reader.u8()? & 0x7f
                };
                let state = &mut channels[channel as usize];
                match kind {
                    0x90 if second > 0 => {
                        open.entry((channel, first)).or_default().push(RawNote {
                            start_tick: tick,
                            end_tick: tick,
                            channel,
                            key: first,
                            velocity: second,
                            program: state.program,
                            volume: state.volume * state.expression,
                            pan: state.pan,
                            bend_semitones: state.bend,
                            modulation: state.modulation,
                        });
                    }
                    0x80 | 0x90 => {
                        if let Some(stack) = open.get_mut(&(channel, first)) {
                            if let Some(note) = stack.pop() {
                                close_note(notes, &mut sustained, &channels, note, tick);
                            }
                        }
                    }
                    0xb0 => match first {
                        1 | 7 | 10 | 11 => {
                            match first {
                                1 => state.modulation = f32::from(second) / 127.0,
                                7 => state.volume = f32::from(second) / 127.0,
                                10 => state.pan = (f32::from(second) - 64.0) / 64.0,
                                _ => state.expression = f32::from(second) / 127.0,
                            }
                            controls.push(ControlEvent {
                                tick,
                                channel,
                                bend_semitones: state.bend,
                                gain: state.volume * state.expression,
                                pan: state.pan,
                                modulation: state.modulation,
                            });
                        }
                        // CC111 is the loop-point controller RPG-era
                        // engines use; the first one wins.
                        111 => {
                            if loop_start_tick.is_none() { *loop_start_tick = Some(tick); }
                        }
                        101 => state.rpn_msb = second,
                        100 => state.rpn_lsb = second,
                        6 if state.rpn_msb == 0 && state.rpn_lsb == 0 => {
                            state.bend_range = f32::from(second).clamp(0.0, 24.0);
                        }
                        38 if state.rpn_msb == 0 && state.rpn_lsb == 0 => {
                            state.bend_range = state.bend_range.trunc()
                                + f32::from(second) / 100.0;
                        }
                        120 => {
                            // All sound off: close now, ignoring sustain.
                            let keys: Vec<(u8, u8)> = open
                                .keys()
                                .filter(|(open_channel, _)| *open_channel == channel)
                                .copied()
                                .collect();
                            for key in keys {
                                if let Some(stack) = open.remove(&key) {
                                    for mut note in stack {
                                        note.end_tick = tick.max(note.start_tick + 1);
                                        notes.push(note);
                                    }
                                }
                            }
                            sustained.retain(|note| note.channel != channel);
                        }
                        64 => {
                            let down = second >= 64;
                            if state.sustain && !down {
                                let mut kept = Vec::new();
                                for mut note in sustained.drain(..) {
                                    if note.channel == channel {
                                        note.end_tick = tick.max(note.end_tick);
                                        notes.push(note);
                                    } else {
                                        kept.push(note);
                                    }
                                }
                                sustained = kept;
                            }
                            state.sustain = down;
                        }
                        121 => {
                            state.volume = 100.0 / 127.0;
                            state.expression = 1.0;
                            state.pan = 0.0;
                            state.bend = 0.0;
                            state.bend_range = 2.0;
                            state.modulation = 0.0;
                            state.sustain = false;
                            controls.push(ControlEvent {
                                tick,
                                channel,
                                bend_semitones: state.bend,
                                gain: state.volume * state.expression,
                                pan: state.pan,
                                modulation: state.modulation,
                            });
                        }
                        123 => {
                            let keys: Vec<(u8, u8)> = open
                                .keys()
                                .filter(|(open_channel, _)| *open_channel == channel)
                                .copied()
                                .collect();
                            for key in keys {
                                if let Some(stack) = open.remove(&key) {
                                    for note in stack {
                                        close_note(notes, &mut sustained, &channels, note, tick);
                                    }
                                }
                            }
                        }
                        _ => {}
                    },
                    0xc0 => state.program = first,
                    0xe0 => {
                        let value = (i32::from(second) << 7) | i32::from(first);
                        state.bend = (value - 8192) as f32 / 8192.0 * state.bend_range;
                        controls.push(ControlEvent {
                            tick,
                            channel,
                            bend_semitones: state.bend,
                            gain: state.volume * state.expression,
                            pan: state.pan,
                            modulation: state.modulation,
                        });
                    }
                    _ => {}
                }
            }
            other => return Err(format!("unsupported MIDI status byte 0x{other:02x}")),
        }
    }
    *end_tick = (*end_tick).max(tick);
    for (_, stack) in open {
        for mut note in stack {
            note.end_tick = tick.max(note.start_tick + 1);
            notes.push(note);
        }
    }
    for mut note in sustained {
        note.end_tick = tick.max(note.end_tick);
        notes.push(note);
    }
    Ok(())
}

/// Harmonic weights and envelope family per General MIDI program group.
fn voice_profile(program: u8) -> (&'static [f32], f32, f32) {
    // (harmonics, attack seconds, release seconds); decay is applied as an
    // exponential toward a sustain level chosen by family below.
    match program {
        // Piano / chromatic percussion: bright, decaying.
        0..=15 => (&[1.0, 0.55, 0.28, 0.14, 0.07], 0.003, 0.12),
        // Organ / accordion.
        16..=23 => (&[1.0, 0.5, 0.33, 0.25], 0.01, 0.08),
        // Guitar / bass: plucked.
        24..=39 => (&[1.0, 0.45, 0.2, 0.09], 0.002, 0.1),
        // Strings / ensemble / choir: slow attack, sustained.
        40..=55 => (&[1.0, 0.6, 0.4, 0.25, 0.15], 0.06, 0.18),
        // Brass / reed / pipe.
        56..=79 => (&[1.0, 0.7, 0.45, 0.2], 0.03, 0.1),
        // Synth lead / pad / effects.
        80..=103 => (&[1.0, 0.35, 0.18], 0.02, 0.15),
        // Ethnic / percussive / sound effects.
        _ => (&[1.0, 0.4, 0.15], 0.003, 0.1),
    }
}

fn sustain_level(program: u8) -> f32 {
    match program {
        0..=15 | 24..=39 => 0.25,
        40..=55 | 80..=103 => 0.85,
        _ => 0.65,
    }
}

fn note_sample(note: &Note, time: f64, control_index: usize) -> f32 {
    let local = time - note.start;
    let duration = note.end - note.start;
    if local < 0.0 || local > duration + 0.25 {
        return 0.0;
    }
    let velocity = f32::from(note.velocity) / 127.0;
    if note.channel == 9 {
        return drum_sample(note.key, local) * velocity;
    }
    let (harmonics, attack, release) = voice_profile(note.program);
    // Phase is the integral of the bent frequency over the note, so a bend
    // or modulation change mid-note shifts pitch without a phase click.
    // Cycles up to the current control point are precomputed per note.
    let base_frequency = 440.0 * 2f64.powf((f64::from(note.key) - 69.0) / 12.0);
    let current = note.controls[control_index];
    let segment_start = current.time - note.start;
    let mut cycles = note.control_cycles[control_index]
        + base_frequency
            * 2f64.powf(f64::from(current.bend_semitones) / 12.0)
            * (local - segment_start).max(0.0);
    if current.modulation > 0.0 {
        // 5 Hz vibrato, up to half a semitone at full modulation.
        let depth = f64::from(current.modulation) * 0.5;
        cycles += base_frequency * (std::f64::consts::LN_2 / 12.0) * depth
            * (1.0 - (2.0 * std::f64::consts::PI * 5.0 * local).cos())
            / (2.0 * std::f64::consts::PI * 5.0);
    }
    let frequency = base_frequency * 2f64.powf(f64::from(current.bend_semitones) / 12.0);
    let mut sample = 0.0f64;
    let mut weight_sum = 0.0f64;
    for (index, &weight) in harmonics.iter().enumerate() {
        let harmonic = (index + 1) as f64;
        if frequency * harmonic > 18_000.0 {
            break;
        }
        sample += f64::from(weight)
            * (2.0 * std::f64::consts::PI * cycles * harmonic).sin();
        weight_sum += f64::from(weight);
    }
    if weight_sum > 0.0 {
        sample /= weight_sum;
    }
    let attack_gain = (local / f64::from(attack)).min(1.0);
    let decay = f64::from(sustain_level(note.program))
        + (1.0 - f64::from(sustain_level(note.program))) * (-local * 2.5).exp();
    let release_gain = if local > duration {
        (1.0 - (local - duration) / f64::from(release)).max(0.0)
    } else {
        1.0
    };
    (sample * attack_gain * decay * release_gain) as f32 * velocity
}

fn drum_sample(key: u8, local: f64) -> f32 {
    // Deterministic noise from a hash of the sample index.
    let noise = |seed: u64| -> f32 {
        let mut state = seed.wrapping_mul(0x9e37_79b9_7f4a_7c15);
        state ^= state >> 29;
        state = state.wrapping_mul(0xbf58_476d_1ce4_e5b9);
        state ^= state >> 32;
        (state % 2000) as f32 / 1000.0 - 1.0
    };
    let index = (local * f64::from(SAMPLE_RATE)) as u64;
    match key {
        // Kick / floor tom: pitch-dropping sine.
        35 | 36 | 41 | 43 | 45 | 47 | 48 | 50 => {
            let base = if key <= 36 {
                120.0
            } else {
                90.0 + f64::from(key)
            };
            let frequency = base * (-local * 18.0).exp() + 45.0;
            let phase = 2.0 * std::f64::consts::PI * frequency * local;
            (phase.sin() * (-local * 9.0).exp()) as f32
        }
        // Snare / clap: noise plus body.
        38 | 39 | 40 => {
            noise(index ^ 0x5eed) * (-local * 22.0).exp() as f32
                + (2.0 * std::f64::consts::PI * 190.0 * local).sin() as f32
                    * (-local * 30.0).exp() as f32
                    * 0.5
        }
        // Hats / cymbals: short high noise.
        42 | 44 | 46 | 49 | 51 | 52 | 53 | 55 | 57 | 59 => {
            let decay = if matches!(key, 42 | 44) { 70.0 } else { 12.0 };
            noise(index ^ 0xaa55) * (-local * decay).exp() as f32 * 0.6
        }
        _ => noise(index ^ u64::from(key)) * (-local * 25.0).exp() as f32 * 0.5,
    }
}

/// A rendered MIDI track plus its loop region, when marked.
pub struct RenderedMidi {
    pub sample_rate: u32,
    pub channels: u32,
    pub samples: Vec<f32>,
    pub loop_start_frame: Option<usize>,
    pub loop_end_frame: Option<usize>,
}

/// Renders a Standard MIDI File to interleaved stereo float PCM.
pub fn render_midi(data: &[u8]) -> Result<(u32, u32, Vec<f32>), String> {
    let rendered = render_midi_with_loop(data)?;
    Ok((rendered.sample_rate, rendered.channels, rendered.samples))
}

/// As [`render_midi`], keeping loop markers (CC111, `loopStart`/`loopEnd`)
/// as frame positions for the mixer.
pub fn render_midi_with_loop(data: &[u8]) -> Result<RenderedMidi, String> {
    let parsed = parse(data)?;
    let tempo_map = &parsed.tempo_map;
    if parsed.notes.is_empty() {
        return Err("MIDI file contains no notes".into());
    }
    // Group controls by channel once; scanning every control event for
    // every note is quadratic on dense arrangements.
    let mut controls_by_channel: [Vec<&ControlEvent>; 16] =
        std::array::from_fn(|_| Vec::new());
    for event in &parsed.controls {
        controls_by_channel[event.channel as usize].push(event);
    }
    let mut notes: Vec<Note> = parsed
        .notes
        .iter()
        .map(|note| {
            let start = tempo_map.seconds(note.start_tick);
            let mut controls = vec![ControlPoint {
                time: start,
                bend_semitones: note.bend_semitones,
                gain: note.volume,
                pan: note.pan,
                modulation: note.modulation,
            }];
            let channel_controls = &controls_by_channel[note.channel as usize];
            let first = channel_controls.partition_point(|event| event.tick <= note.start_tick);
            for event in &channel_controls[first..] {
                if event.tick > note.end_tick {
                    break;
                }
                controls.push(ControlPoint {
                    time: tempo_map.seconds(event.tick),
                    bend_semitones: event.bend_semitones,
                    gain: event.gain,
                    pan: event.pan,
                    modulation: event.modulation,
                });
            }
            let base_frequency = 440.0 * 2f64.powf((f64::from(note.key) - 69.0) / 12.0);
            let mut control_cycles = Vec::with_capacity(controls.len());
            let mut cycles = 0.0f64;
            for (index, point) in controls.iter().enumerate() {
                if index > 0 {
                    let previous = controls[index - 1];
                    cycles += base_frequency
                        * 2f64.powf(f64::from(previous.bend_semitones) / 12.0)
                        * (point.time - previous.time).max(0.0);
                }
                control_cycles.push(cycles);
            }
            Note {
                start,
                end: tempo_map.seconds(note.end_tick),
                channel: note.channel,
                key: note.key,
                velocity: note.velocity,
                program: note.program,
                controls,
                control_cycles,
            }
        })
        .collect();
    notes.sort_by(|left, right| left.start.total_cmp(&right.start));
    let duration = tempo_map
        .seconds(parsed.end_tick)
        .max(notes.iter().map(|note| note.end).fold(0.0, f64::max))
        + 0.3;
    if duration > MAX_DURATION_SECONDS {
        return Err("MIDI file is longer than the supported duration".into());
    }
    let frames = (duration * f64::from(SAMPLE_RATE)).ceil() as usize;
    let mut samples = vec![0f32; frames * 2];

    let workers = std::thread::available_parallelism()
        .map(|count| count.get())
        .unwrap_or(1)
        .min(8);
    let chunk_frames = frames.div_ceil(workers.max(1)).max(1);
    let notes_ref = &notes;
    std::thread::scope(|scope| {
        for (chunk_index, chunk) in samples.chunks_mut(chunk_frames * 2).enumerate() {
            let chunk_start_frame = chunk_index * chunk_frames;
            scope.spawn(move || {
                let chunk_start = chunk_start_frame as f64 / f64::from(SAMPLE_RATE);
                let chunk_end =
                    (chunk_start_frame + chunk.len() / 2) as f64 / f64::from(SAMPLE_RATE);
                for note in notes_ref.iter() {
                    if note.end + 0.25 < chunk_start || note.start > chunk_end {
                        continue;
                    }
                    let first_frame = ((note.start * f64::from(SAMPLE_RATE)).floor() as usize)
                        .max(chunk_start_frame);
                    let last_frame = (((note.end + 0.25) * f64::from(SAMPLE_RATE)).ceil() as usize)
                        .min(chunk_start_frame + chunk.len() / 2);
                    let mut control_index = 0usize;
                    for frame in first_frame..last_frame {
                        let time = frame as f64 / f64::from(SAMPLE_RATE);
                        while control_index + 1 < note.controls.len()
                            && note.controls[control_index + 1].time <= time
                        {
                            control_index += 1;
                        }
                        let control = note.controls[control_index];
                        let gain = control.gain * 0.5;
                        let left_gain = gain * (1.0 - control.pan.max(0.0));
                        let right_gain = gain * (1.0 + control.pan.min(0.0));
                        let sample = note_sample(note, time, control_index);
                        let offset = (frame - chunk_start_frame) * 2;
                        chunk[offset] += sample * left_gain;
                        chunk[offset + 1] += sample * right_gain;
                    }
                }
            });
        }
    });
    // Gentle limiting so dense arrangements do not clip harshly.
    for sample in samples.iter_mut() {
        *sample = sample.tanh();
    }
    let to_frame = |tick: Option<u64>| {
        tick.map(|tick| (tempo_map.seconds(tick) * f64::from(SAMPLE_RATE)).round() as usize)
    };
    Ok(RenderedMidi {
        sample_rate: SAMPLE_RATE,
        channels: 2,
        samples,
        loop_start_frame: to_frame(parsed.loop_start_tick),
        loop_end_frame: to_frame(parsed.loop_end_tick),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn vlq(mut value: u32) -> Vec<u8> {
        let mut bytes = vec![(value & 0x7f) as u8];
        value >>= 7;
        while value > 0 {
            bytes.push(((value & 0x7f) as u8) | 0x80);
            value >>= 7;
        }
        bytes.reverse();
        bytes
    }

    fn track(events: &[(u32, Vec<u8>)]) -> Vec<u8> {
        let mut body = Vec::new();
        for (delta, event) in events {
            body.extend_from_slice(&vlq(*delta));
            body.extend_from_slice(event);
        }
        body.extend_from_slice(&vlq(0));
        body.extend_from_slice(&[0xff, 0x2f, 0x00]);
        let mut chunk = b"MTrk".to_vec();
        chunk.extend_from_slice(&(body.len() as u32).to_be_bytes());
        chunk.extend_from_slice(&body);
        chunk
    }

    fn midi(tracks: Vec<Vec<u8>>, division: u16) -> Vec<u8> {
        let mut data = b"MThd".to_vec();
        data.extend_from_slice(&6u32.to_be_bytes());
        data.extend_from_slice(&1u16.to_be_bytes());
        data.extend_from_slice(&(tracks.len() as u16).to_be_bytes());
        data.extend_from_slice(&division.to_be_bytes());
        for track in tracks {
            data.extend_from_slice(&track);
        }
        data
    }

    #[test]
    fn renders_notes_with_tempo_and_running_status() {
        // 480 ppq, 500000 us/quarter: one quarter = 0.5 s.
        let conductor = track(&[(0, vec![0xff, 0x51, 0x03, 0x07, 0xa1, 0x20])]);
        let melody = track(&[
            (0, vec![0xc0, 0x00]),
            (0, vec![0x90, 69, 100]),
            (480, vec![69, 0]), // running status note-off
            (0, vec![0x90, 72, 100]),
            (480, vec![0x80, 72, 64]),
        ]);
        let data = midi(vec![conductor, melody], 480);
        let (rate, channels, samples) = render_midi(&data).unwrap();
        assert_eq!((rate, channels), (44_100, 2));
        let duration = samples.len() as f64 / 2.0 / f64::from(rate);
        assert!((0.95..1.45).contains(&duration), "duration {duration}");
        let peak = samples.iter().fold(0f32, |peak, s| peak.max(s.abs()));
        assert!(peak > 0.1, "peak {peak}");
        // First note is A4 440 Hz: count zero crossings in 0.1-0.4 s.
        let start = (0.1 * f64::from(rate)) as usize * 2;
        let end = (0.4 * f64::from(rate)) as usize * 2;
        let crossings = samples[start..end]
            .iter()
            .step_by(2)
            .collect::<Vec<_>>()
            .windows(2)
            .filter(|pair| pair[0].signum() != pair[1].signum())
            .count();
        let frequency = crossings as f64 / 2.0 / 0.3;
        assert!((400.0..480.0).contains(&frequency), "frequency {frequency}");
    }

    #[test]
    fn sustain_pedal_extends_notes() {
        let held = track(&[
            (0, vec![0xb0, 64, 127]),
            (0, vec![0x90, 60, 100]),
            (240, vec![0x80, 60, 64]),
            (720, vec![0xb0, 64, 0]),
        ]);
        let data = midi(vec![held], 480);
        let (_, _, samples) = render_midi(&data).unwrap();
        // Note released at 0.25 s but pedal lifts at 1.0 s: still audible
        // at 0.8 s.
        let at = (0.8 * 44_100.0) as usize * 2;
        let window_peak = samples[at..at + 4410]
            .iter()
            .fold(0f32, |peak, s| peak.max(s.abs()));
        assert!(window_peak > 0.01, "window peak {window_peak}");
    }

    #[test]
    fn pitch_bend_and_volume_apply_mid_note() {
        // A4 held for 2 quarters (1 s); at 0.5 s bend fully up (+2
        // semitones, ~494 Hz) and drop channel volume to near silence
        // after another quarter, so the last stretch is quiet.
        let melody = track(&[
            (0, vec![0x90, 69, 110]),
            (480, vec![0xe0, 0x7f, 0x7f]),
            (240, vec![0xb0, 7, 4]),
            (240, vec![0x80, 69, 64]),
        ]);
        let data = midi(vec![melody], 480);
        let (rate, _, samples) = render_midi(&data).unwrap();
        let crossings = |from: f64, to: f64| {
            let start = (from * f64::from(rate)) as usize * 2;
            let end = (to * f64::from(rate)) as usize * 2;
            samples[start..end]
                .iter()
                .step_by(2)
                .collect::<Vec<_>>()
                .windows(2)
                .filter(|pair| pair[0].signum() != pair[1].signum())
                .count() as f64
                / 2.0
                / (to - from)
        };
        let before = crossings(0.1, 0.4);
        let after = crossings(0.55, 0.7);
        assert!((400.0..480.0).contains(&before), "before {before}");
        assert!(after > before * 1.08, "after {after} vs before {before}");
        let quiet_start = (0.85 * f64::from(rate)) as usize * 2;
        let quiet_peak = samples[quiet_start..quiet_start + 4410]
            .iter()
            .fold(0f32, |peak, s| peak.max(s.abs()));
        assert!(quiet_peak < 0.02, "quiet peak {quiet_peak}");
    }

    #[test]
    fn drums_and_pan_render() {
        let drums = track(&[
            (0, vec![0xb0, 10, 127]),
            (0, vec![0x99, 36, 127]),
            (240, vec![0x89, 36, 64]),
            (0, vec![0x99, 42, 100]),
            (240, vec![0x89, 42, 64]),
        ]);
        let data = midi(vec![drums], 480);
        let (_, _, samples) = render_midi(&data).unwrap();
        assert!(samples.iter().any(|sample| sample.abs() > 0.05));
    }


    #[test]
    fn cc111_and_markers_supply_loop_points() {
        // One quarter of intro, CC111 at tick 480 (0.5 s), note to 960.
        let melody = track(&[
            (0, vec![0x90, 69, 100]),
            (480, vec![0xb0, 111, 0]),
            (480, vec![0x80, 69, 64]),
        ]);
        let rendered = render_midi_with_loop(&midi(vec![melody], 480)).unwrap();
        assert_eq!(rendered.loop_start_frame, Some(22_050));
        assert_eq!(rendered.loop_end_frame, None);

        let marked = track(&[
            (0, vec![0xff, 0x06, 0x09, b'l', b'o', b'o', b'p', b'S', b't', b'a', b'r', b't']),
            (0, vec![0x90, 69, 100]),
            (480, vec![0xff, 0x06, 0x07, b'l', b'o', b'o', b'p', b'E', b'n', b'd']),
            (0, vec![0x80, 69, 64]),
        ]);
        let rendered = render_midi_with_loop(&midi(vec![marked], 480)).unwrap();
        assert_eq!(rendered.loop_start_frame, Some(0));
        assert_eq!(rendered.loop_end_frame, Some(22_050));
    }

    #[test]
    fn riff_midi_container_renders() {
        let inner = midi(vec![track(&[
            (0, vec![0x90, 69, 100]),
            (480, vec![0x80, 69, 64]),
        ])], 480);
        let mut rmi = b"RIFF".to_vec();
        rmi.extend_from_slice(&((4 + 8 + inner.len()) as u32).to_le_bytes());
        rmi.extend_from_slice(b"RMIDdata");
        rmi.extend_from_slice(&(inner.len() as u32).to_le_bytes());
        rmi.extend_from_slice(&inner);
        assert!(is_midi(&rmi));
        let (_, _, samples) = render_midi(&rmi).unwrap();
        assert!(samples.iter().any(|sample| sample.abs() > 0.01));
    }

    #[test]
    fn bend_range_rpn_widens_pitch_bend() {
        // RPN 0,0 = 12 semitones, then full bend: A4 -> A5 (880 Hz).
        let melody = track(&[
            (0, vec![0xb0, 101, 0]),
            (0, vec![0xb0, 100, 0]),
            (0, vec![0xb0, 6, 12]),
            (0, vec![0xe0, 0x7f, 0x7f]),
            (0, vec![0x90, 69, 110]),
            (960, vec![0x80, 69, 64]),
        ]);
        let (rate, _, samples) = render_midi(&midi(vec![melody], 480)).unwrap();
        let start = (0.1 * f64::from(rate)) as usize * 2;
        let end = (0.4 * f64::from(rate)) as usize * 2;
        let crossings = samples[start..end]
            .iter()
            .step_by(2)
            .collect::<Vec<_>>()
            .windows(2)
            .filter(|pair| pair[0].signum() != pair[1].signum())
            .count();
        let frequency = crossings as f64 / 2.0 / 0.3;
        assert!((800.0..960.0).contains(&frequency), "frequency {frequency}");
    }

    #[test]
    fn rejects_garbage_and_empty() {
        assert!(render_midi(b"not midi at all......").is_err());
        let empty = midi(vec![track(&[])], 480);
        assert!(render_midi(&empty).is_err());
    }
}
