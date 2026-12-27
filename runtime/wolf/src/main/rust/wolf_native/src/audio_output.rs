//! SDL3 playback of decoded interleaved float PCM, and the voice mixer.
//!
//! Each voice owns one SDL device stream and queues audio ahead of the
//! playhead from a cursor, wrapping at the loop points. Queueing is capped
//! at about half a second ahead, so a very short loop cannot grow the SDL
//! queue without bound and a long BGM is not re-copied whole at every wrap.
//! Device lifetime is owned here; a voice that errors is dropped, never
//! fatal to the game.
use std::ffi::{c_char, c_void, CStr};
use std::sync::Arc;
use crate::audio::DecodedAudio;
#[repr(C)]
struct AudioSpec { format: u32, channels: i32, freq: i32 }
#[cfg(all(not(test), not(feature = "headless")))]
extern "C" {
    fn SDL_InitSubSystem(flags: u32) -> bool;
    fn SDL_QuitSubSystem(flags: u32);
    fn SDL_GetError() -> *const c_char;
    fn SDL_OpenAudioDeviceStream(device: u32, spec: *const AudioSpec,
        callback: Option<unsafe extern "C" fn(*mut c_void, *mut c_void, i32, i32)>, userdata: *mut c_void) -> *mut c_void;
    fn SDL_DestroyAudioStream(stream: *mut c_void);
    fn SDL_PutAudioStreamData(stream: *mut c_void, data: *const c_void, length: i32) -> bool;
    fn SDL_ResumeAudioStreamDevice(stream: *mut c_void) -> bool;
    fn SDL_GetAudioStreamAvailable(stream: *mut c_void) -> i32;
    fn SDL_FlushAudioStream(stream: *mut c_void) -> bool;
    fn SDL_GetAudioStreamQueued(stream: *mut c_void) -> i32;
    fn SDL_SetAudioStreamGain(stream: *mut c_void, gain: f32) -> bool;
}

/// Host-test SDL stand-in: streams accept everything and drain instantly,
/// so mixer/envelope/cursor logic runs without a device. Queue-depth
/// behaviour against a real device is covered by the pure
/// `frames_to_queue` bound below.
#[cfg(any(test, feature = "headless"))]
mod sdl_stub {
    use super::{c_char, c_void, AudioSpec};
    pub unsafe fn SDL_InitSubSystem(_flags: u32) -> bool { true }
    pub unsafe fn SDL_QuitSubSystem(_flags: u32) {}
    pub unsafe fn SDL_GetError() -> *const c_char { b"stub\0".as_ptr().cast() }
    pub unsafe fn SDL_OpenAudioDeviceStream(
        _device: u32,
        _spec: *const AudioSpec,
        _callback: Option<unsafe extern "C" fn(*mut c_void, *mut c_void, i32, i32)>,
        _userdata: *mut c_void,
    ) -> *mut c_void {
        Box::into_raw(Box::new(())) as *mut c_void
    }
    pub unsafe fn SDL_DestroyAudioStream(stream: *mut c_void) {
        drop(Box::from_raw(stream as *mut ()));
    }
    pub unsafe fn SDL_PutAudioStreamData(_s: *mut c_void, _d: *const c_void, _l: i32) -> bool { true }
    pub unsafe fn SDL_ResumeAudioStreamDevice(_s: *mut c_void) -> bool { true }
    pub unsafe fn SDL_GetAudioStreamAvailable(_s: *mut c_void) -> i32 { 0 }
    pub unsafe fn SDL_FlushAudioStream(_s: *mut c_void) -> bool { true }
    pub unsafe fn SDL_GetAudioStreamQueued(_s: *mut c_void) -> i32 { 0 }
    pub unsafe fn SDL_SetAudioStreamGain(_s: *mut c_void, _g: f32) -> bool { true }
}
#[cfg(any(test, feature = "headless"))]
use sdl_stub::*;
const AUDIO: u32 = 0x10;
/// Simultaneous voices; past this the oldest one-shot is stolen.
const MAX_VOICES: usize = 32;
/// Decoded-audio cache ceiling in samples (64 MiB of float PCM), so a
/// repeated SE or a returning BGM does not decode from scratch each time.
const MAX_CACHED_SAMPLES: usize = 8 * 1024 * 1024;
fn error() -> String { unsafe {
    let pointer = SDL_GetError();
    if pointer.is_null() { "SDL audio failed".into() } else { CStr::from_ptr(pointer).to_string_lossy().into_owned() }
} }

/// Volume percent as a stream gain. Values past 100% amplify, bounded so a
/// corrupt database entry cannot blast at an arbitrary level.
pub fn gain_for_volume_percent(percent: i32) -> f32 {
    percent.clamp(0, 200) as f32 / 100.0
}

/// Frequency percent as a resample rate: pitch and tempo scale together,
/// the way the original engine's frequency control behaves. The result is
/// clamped to a range SDL device streams accept.
pub fn rate_for_frequency_percent(sample_rate: u32, percent: i32) -> u32 {
    let scaled = u64::from(sample_rate) * percent.clamp(25, 400) as u64 / 100;
    scaled.clamp(4_000, 192_000) as u32
}

/// Per-voice gain envelope: fade in to the target on play, fade out to
/// silence (then removal) on stop. One step is one game frame, and a fade
/// completes in exactly its frame count, interpolating from the gain
/// reached so far via `sound_command::fade_gain` — the same arithmetic
/// the Kotlin player's `wolfSoundFadeGain` tick applies.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Envelope {
    pub target: f32,
    pub current: f32,
    /// Gain the running fade started from.
    from: f32,
    fade_total: i32,
    fade_remaining: i32,
    fading_out: bool,
}
impl Envelope {
    pub fn steady(target: f32) -> Self {
        Self { target, current: target, from: target, fade_total: 0, fade_remaining: 0, fading_out: false }
    }
    pub fn fading_in(target: f32, frames: i32) -> Self {
        if frames <= 0 { return Self::steady(target); }
        Self { target, current: 0.0, from: 0.0, fade_total: frames, fade_remaining: frames, fading_out: false }
    }
    pub fn is_fading_out(&self) -> bool { self.fading_out }
    /// Starts (or restarts) a fade out from the gain reached so far.
    pub fn fade_out(&mut self, frames: i32) {
        self.from = self.current;
        self.fading_out = true;
        self.fade_total = frames.max(1);
        self.fade_remaining = self.fade_total;
    }
    /// Retargets the gain, fading from the gain reached so far over
    /// `frames` when positive; also cancels a fade out, so re-requesting
    /// a stopping BGM revives it.
    pub fn retarget(&mut self, target: f32, frames: i32) {
        self.from = self.current;
        self.target = target;
        self.fading_out = false;
        if frames > 0 {
            self.fade_total = frames;
            self.fade_remaining = frames;
        } else {
            self.fade_total = 0;
            self.fade_remaining = 0;
            self.current = target;
            self.from = target;
        }
    }
    /// Advances one frame; returns the gain to apply, or `None` when a
    /// fade out has finished and the voice should be removed.
    pub fn step(&mut self) -> Option<f32> {
        if self.fade_remaining <= 0 {
            return if self.fading_out { None } else { Some(self.current) };
        }
        self.fade_remaining -= 1;
        if self.fading_out && self.fade_remaining <= 0 {
            self.current = 0.0;
            return None;
        }
        let to = if self.fading_out { 0.0 } else { self.target };
        self.current = crate::sound_command::fade_gain(
            self.from, to, self.fade_total, self.fade_remaining,
        );
        Some(self.current)
    }
}

/// Bytes to keep queued ahead of the playhead: half a second.
pub fn queue_target_bytes(rate: u32, frame_bytes: usize) -> usize {
    (rate as usize / 2).max(1) * frame_bytes
}

pub struct AudioPlayback {
    stream: *mut c_void,
    audio: Arc<DecodedAudio>,
    /// Rate handed to SDL; differs from the decoded rate under pitch shift.
    rate: u32,
    looping: bool,
    /// Next frame to queue.
    cursor: usize,
    loop_start: usize,
    loop_end: usize,
    /// One-shot end-of-data already flushed to SDL.
    flushed: bool,
    /// Frames to wait before queueing anything (delayed SE).
    delay_remaining: i32,
    started: bool,
}
// No callbacks access this object. The owner serializes mutations; SDL streams
// permit calls from any thread, including destruction after ownership transfer.
unsafe impl Send for AudioPlayback {}
impl AudioPlayback {
    pub fn start(
        audio: Arc<DecodedAudio>,
        looping: bool,
        gain: f32,
        rate: u32,
        start_ms: i32,
        loop_point_ms: i32,
        delay_frames: i32,
    ) -> Result<Self, String> {
        if audio.sample_rate == 0 || audio.channels == 0 || audio.channels > 8
            || audio.samples.is_empty() || !gain.is_finite() || gain < 0.0 || rate == 0 {
            return Err("invalid SDL audio playback parameters".into());
        }
        unsafe {
            if !SDL_InitSubSystem(AUDIO) { return Err(error()); }
            let spec = AudioSpec { format: 0x8120, channels: audio.channels as i32, freq: rate as i32 };
            let stream = SDL_OpenAudioDeviceStream(u32::MAX, &spec, None, std::ptr::null_mut());
            if stream.is_null() { let message = error(); SDL_QuitSubSystem(AUDIO); return Err(message); }
            let (tag_loop_start, loop_end) = audio.loop_range();
            // A command loop point wins over the file's own loop tags.
            let frame_at = |ms: i32| {
                (i64::from(ms.max(0)) * i64::from(audio.sample_rate) / 1000) as usize
            };
            let loop_start = if loop_point_ms > 0 && frame_at(loop_point_ms) < loop_end {
                frame_at(loop_point_ms)
            } else {
                tag_loop_start
            };
            let cursor = frame_at(start_ms).min(audio.frames());
            let mut playback = Self {
                stream, audio, rate, looping,
                cursor, loop_start, loop_end, flushed: false,
                delay_remaining: delay_frames.max(0),
                started: delay_frames <= 0,
            };
            if !SDL_SetAudioStreamGain(stream, gain) { return Err(error()); }
            if playback.started {
                playback.enqueue_ahead(0)?;
                if !SDL_ResumeAudioStreamDevice(stream) { return Err(error()); }
            }
            Ok(playback)
        }
    }
    fn frame_bytes(&self) -> usize { self.audio.channels as usize * 4 }
    fn duration_ms(&self) -> i32 {
        if self.audio.sample_rate == 0 {
            0
        } else {
            (self.audio.frames() as u64 * 1000 / u64::from(self.audio.sample_rate)) as i32
        }
    }
    /// Playhead estimate: frames are queued about half a second
    /// ahead, so subtract what SDL still holds from the queue cursor.
    fn position_ms(&self) -> i32 {
        if self.audio.sample_rate == 0 || !self.started {
            return 0;
        }
        let queued = unsafe { SDL_GetAudioStreamQueued(self.stream) }.max(0) as usize;
        let queued_frames = queued / self.frame_bytes().max(1);
        let mut playhead = self.cursor as i64 - queued_frames as i64;
        if playhead < 0 {
            // The cursor already wrapped into the next loop pass.
            playhead += (self.loop_end - self.loop_start.min(self.loop_end)) as i64;
        }
        let playhead = playhead.clamp(0, self.audio.frames() as i64);
        (playhead * 1000 / i64::from(self.audio.sample_rate)) as i32
    }
    /// Queues up to about half a second ahead of the playhead.
    fn enqueue_ahead(&mut self, queued_bytes: i32) -> Result<(), String> {
        let frame_bytes = self.frame_bytes();
        let target_bytes = queue_target_bytes(self.rate, frame_bytes);
        let mut queued = queued_bytes.max(0) as usize;
        while queued < target_bytes {
            let segment_end = if self.looping { self.loop_end } else { self.audio.frames() };
            if self.cursor >= segment_end {
                if self.looping {
                    self.cursor = self.loop_start;
                    if self.cursor >= segment_end { break; }
                } else {
                    if !self.flushed {
                        if !unsafe { SDL_FlushAudioStream(self.stream) } { return Err(error()); }
                        self.flushed = true;
                    }
                    break;
                }
            }
            let wanted_frames = (target_bytes - queued).div_ceil(frame_bytes);
            let chunk_frames = wanted_frames.min(segment_end - self.cursor);
            let channels = self.audio.channels as usize;
            let slice = &self.audio.samples[self.cursor * channels..(self.cursor + chunk_frames) * channels];
            let bytes = i32::try_from(slice.len() * 4).map_err(|_| "SDL audio queue too large")?;
            if !unsafe { SDL_PutAudioStreamData(self.stream, slice.as_ptr().cast(), bytes) } {
                return Err(error());
            }
            queued += bytes as usize;
            self.cursor += chunk_frames;
        }
        Ok(())
    }
    fn set_gain(&self, gain: f32) -> Result<(), String> {
        if unsafe { SDL_SetAudioStreamGain(self.stream, gain) } { Ok(()) } else { Err(error()) }
    }
    /// Returns false when a one-shot has drained.
    pub fn tick(&mut self) -> Result<bool, String> {
        if !self.started {
            self.delay_remaining -= 1;
            if self.delay_remaining > 0 {
                return Ok(true);
            }
            self.started = true;
            self.enqueue_ahead(0)?;
            if !unsafe { SDL_ResumeAudioStreamDevice(self.stream) } {
                return Err(error());
            }
            return Ok(true);
        }
        let queued = unsafe { SDL_GetAudioStreamQueued(self.stream) };
        let available = unsafe { SDL_GetAudioStreamAvailable(self.stream) };
        if queued < 0 || available < 0 { return Err(error()); }
        self.enqueue_ahead(queued)?;
        Ok(self.looping || !self.flushed || queued > 0 || available > 0)
    }
}
impl Drop for AudioPlayback {
    fn drop(&mut self) { unsafe { SDL_DestroyAudioStream(self.stream); SDL_QuitSubSystem(AUDIO); } }
}

struct Voice {
    channel: i32,
    playback: AudioPlayback,
    envelope: Envelope,
    /// Deployment path, for BGM deduplication.
    identity: String,
    /// System-database entry, -1 for a filename request; the 124
    /// BGM/BGS row query reads it back.
    resource_id: i32,
    frequency_percent: i32,
    looping: bool,
}

/// Playback collection owned by the native frame loop.
#[derive(Default)]
pub struct AudioMixer {
    voices: Vec<Voice>,
    /// Lazily opened deployment archives for BGM/SE stored in `.wolf` files.
    archives: Option<(std::path::PathBuf, crate::wolfformat::archive::DeploymentArchives)>,
    /// Root whose archives failed to open, so candidate probing for a
    /// missing track does not rescan the deployment for every extension.
    archives_failed_root: Option<std::path::PathBuf>,
    /// Recently decoded tracks, oldest first.
    cache: Vec<(String, Arc<DecodedAudio>)>,
}
impl AudioMixer {
    pub fn stop_all(&mut self) {
        self.voices.clear();
    }

    /// 124 BGM/BGS query state for a looping channel: database row
    /// (-1 for a filename request or silence), playhead and track
    /// length in milliseconds.
    pub fn channel_state(&self, channel: i32) -> (i32, i32, i32) {
        match self.voices.iter().rev().find(|voice| {
            voice.channel == channel && voice.looping && !voice.envelope.is_fading_out()
        }) {
            Some(voice) => (
                voice.resource_id,
                voice.playback.position_ms(),
                voice.playback.duration_ms(),
            ),
            None => (-1, 0, 0),
        }
    }

    pub fn play(&mut self, root: &std::path::Path, request: &crate::sound_command::SoundRequest) -> Result<(), String> {
        // Preload decodes into the cache without a voice; release
        // drops one cached decode, release-all drops the whole cache.
        // None of them touches playing voices, and a stop-form operand
        // names no resource to preload or release.
        match request.process {
            1 => {
                if request.resource_id != 0xFFFF {
                    self.decode(root, &request.data_path)?;
                }
                return Ok(());
            }
            2 => {
                self.cache.retain(|(path, _)| path != &request.data_path);
                return Ok(());
            }
            3 => {
                self.cache.clear();
                return Ok(());
            }
            _ => {}
        }
        if request.resource_id == 0xFFFF {
            if request.fade_frames <= 0 {
                self.voices.retain(|voice| voice.channel != request.channel);
            } else {
                for voice in &mut self.voices {
                    if voice.channel == request.channel {
                        voice.envelope.fade_out(request.fade_frames);
                    }
                }
            }
            return Ok(());
        }
        let gain = gain_for_volume_percent(request.volume_percent);
        // Re-requesting the BGM already playing on a channel (map transfers
        // do this constantly) retargets volume instead of restarting the
        // track and re-decoding it. A pitch change still restarts, because
        // the rate is baked into the SDL stream. A voice fading out from a
        // stop is revived only when no different track has taken the
        // channel over; otherwise it is left to die and this request
        // replaces the current track below.
        if request.looping && request.start_ms <= 0 {
            let matches = |voice: &Voice| {
                voice.looping && voice.channel == request.channel
                    && voice.identity == request.data_path
                    && voice.frequency_percent == request.frequency_percent
            };
            let index = self.voices.iter().position(|voice| {
                matches(voice) && !voice.envelope.is_fading_out()
            }).or_else(|| {
                let has_current = self.voices.iter().any(|voice| {
                    voice.looping && voice.channel == request.channel
                        && !voice.envelope.is_fading_out()
                });
                if has_current {
                    None
                } else {
                    self.voices.iter().position(matches)
                }
            });
            if let Some(index) = index {
                let voice = &mut self.voices[index];
                voice.envelope.retarget(gain, request.fade_frames);
                voice.playback.set_gain(voice.envelope.current)?;
                return Ok(());
            }
        }
        let decoded = self.decode(root, &request.data_path)?;
        let rate = rate_for_frequency_percent(decoded.sample_rate, request.frequency_percent);
        let envelope = Envelope::fading_in(gain, request.fade_frames);
        let playback = AudioPlayback::start(
            decoded,
            request.looping,
            envelope.current,
            rate,
            request.start_ms,
            request.loop_point_ms,
            request.delay_frames,
        )?;
        if request.looping {
            // Replace the channel's previous BGM; with a fade it crossfades
            // out instead of cutting.
            if request.fade_frames > 0 {
                for voice in &mut self.voices {
                    if voice.looping && voice.channel == request.channel && !voice.envelope.is_fading_out() {
                        voice.envelope.fade_out(request.fade_frames);
                    }
                }
            } else {
                self.voices.retain(|voice| !(voice.looping && voice.channel == request.channel));
            }
        }
        while self.voices.len() >= MAX_VOICES {
            // Steal the oldest one-shot first, then a fading voice;
            // a current looping voice goes last.
            let index = self.voices.iter().position(|voice| !voice.looping)
                .or_else(|| self.voices.iter().position(|voice| voice.envelope.is_fading_out()))
                .unwrap_or(0);
            self.voices.remove(index);
        }
        self.voices.push(Voice {
            channel: request.channel,
            playback,
            envelope,
            identity: request.data_path.clone(),
            resource_id: request.resource_id,
            frequency_percent: request.frequency_percent,
            looping: request.looping,
        });
        eprintln!("wolf audio: started channel={} resource={} file={} voices={}",
            request.channel, request.resource_id, request.data_path, self.voices.len());
        Ok(())
    }

    fn decode(&mut self, root: &std::path::Path, data_path: &str) -> Result<Arc<DecodedAudio>, String> {
        if let Some(index) = self.cache.iter().position(|(path, _)| path == data_path) {
            let entry = self.cache.remove(index);
            let audio = Arc::clone(&entry.1);
            self.cache.push(entry);
            return Ok(audio);
        }
        // The named file first, then the same base name in every decodable
        // format: a game naming `theme.wma` (no decoder) or a missing
        // `theme.ogg` still plays when `theme.mp3` sits beside it, loose
        // or in an archive. An undecodable extension goes last, in case
        // the content was renamed and actually decodes.
        let candidates = audio_candidates(data_path);
        let mut first_error: Option<String> = None;
        let mut decoded: Option<DecodedAudio> = None;
        for candidate in &candidates {
            match self.decode_candidate(root, candidate) {
                Ok(audio) => {
                    if candidate != data_path {
                        eprintln!(
                            "wolf audio: {data_path} unavailable, playing {candidate} instead"
                        );
                    }
                    decoded = Some(audio);
                    break;
                }
                Err(error) => {
                    if first_error.is_none() {
                        first_error = Some(error);
                    }
                }
            }
        }
        let decoded = decoded.ok_or_else(|| {
            first_error.unwrap_or_else(|| format!("sound file missing: {data_path}"))
        })?;
        let decoded = Arc::new(decoded);
        if decoded.samples.len() <= MAX_CACHED_SAMPLES {
            self.cache.push((data_path.to_string(), Arc::clone(&decoded)));
            let mut total: usize = self.cache.iter().map(|(_, audio)| audio.samples.len()).sum();
            while total > MAX_CACHED_SAMPLES && self.cache.len() > 1 {
                total -= self.cache.remove(0).1.samples.len();
            }
        }
        Ok(decoded)
    }

    fn decode_candidate(
        &mut self,
        root: &std::path::Path,
        data_path: &str,
    ) -> Result<DecodedAudio, String> {
        if crate::deployment_files::file_exists(root, data_path)? {
            // file_exists matched case-insensitively; resolve the real path
            // the same way instead of assuming the database casing is exact.
            let path = resolve_case_insensitive(root, data_path)
                .unwrap_or_else(|| root.join(data_path));
            return crate::audio::decode_file(&path);
        }
        // Archive-only deployments keep BGM/SE inside `.wolf` files.
        if self.archives.as_ref().is_none_or(|(cached_root, _)| cached_root != root) {
            if self.archives_failed_root.as_deref() == Some(root) {
                return Err(format!("sound file missing: {data_path}"));
            }
            match crate::wolfformat::archive::DeploymentArchives::open(root, None) {
                Ok(opened) => {
                    self.archives = Some((root.to_path_buf(), opened));
                    self.archives_failed_root = None;
                }
                Err(_) => {
                    self.archives_failed_root = Some(root.to_path_buf());
                    return Err(format!("sound file missing: {data_path}"));
                }
            }
        }
        let (_, archives) = self.archives.as_ref().unwrap();
        let bytes = archives
            .read(data_path)
            .map_err(|_| format!("sound file missing: {data_path}"))?;
        let extension = std::path::Path::new(data_path)
            .extension()
            .and_then(|value| value.to_str());
        crate::audio::decode_bytes(&bytes, extension)
    }

    /// Advances envelopes and refill once per game frame. A failing voice
    /// is dropped and logged; audio must never stop the game.
    pub fn tick(&mut self) {
        let mut index = 0;
        while index < self.voices.len() {
            let voice = &mut self.voices[index];
            let alive = match voice.envelope.step() {
                None => false,
                Some(gain) => match voice.playback.set_gain(gain).and_then(|()| voice.playback.tick()) {
                    Ok(alive) => alive,
                    Err(message) => {
                        eprintln!("wolf audio: dropping voice {}: {message}", voice.identity);
                        false
                    }
                },
            };
            if alive { index += 1; } else { self.voices.remove(index); }
        }
    }
}

/// Paths to try for one sound request: the named file, then the same base
/// name with each decodable extension. A named file whose extension has
/// no decoder (`.wma`) is tried last instead of first, so a decodable
/// sibling wins without a doomed decode attempt, while renamed content
/// still gets its chance.
pub fn audio_candidates(data_path: &str) -> Vec<String> {
    let normalized = data_path.replace('\\', "/");
    let (dir, file) = match normalized.rsplit_once('/') {
        Some((dir, file)) => (format!("{dir}/"), file),
        None => (String::new(), normalized.as_str()),
    };
    let (stem, extension) = match file.rsplit_once('.') {
        Some((stem, extension)) if !stem.is_empty() => (stem, Some(extension)),
        _ => (file, None),
    };
    let alternatives: Vec<String> = crate::audio::AUDIO_EXTENSIONS
        .iter()
        .filter(|candidate| {
            !extension.is_some_and(|extension| extension.eq_ignore_ascii_case(candidate))
        })
        .map(|candidate| format!("{dir}{stem}.{candidate}"))
        .collect();
    let named_first = !extension.is_some_and(crate::audio::is_unsupported_audio_extension);
    let mut candidates = Vec::with_capacity(alternatives.len() + 1);
    if named_first {
        candidates.push(normalized);
        candidates.extend(alternatives);
    } else {
        candidates.extend(alternatives);
        candidates.push(normalized);
    }
    candidates
}

/// Resolves a deployment-relative path case-insensitively, mirroring
/// `deployment_files::file_exists`. Returns `None` when any component is
/// absent or not deployment-relative.
fn resolve_case_insensitive(root: &std::path::Path, name: &str) -> Option<std::path::PathBuf> {
    use std::path::Component;
    let normalized = name.replace('\\', "/");
    if normalized.contains(':') || normalized.contains('\0') { return None; }
    let mut path = root.to_path_buf();
    for part in std::path::Path::new(&normalized).components() {
        let Component::Normal(part) = part else {
            if matches!(part, Component::CurDir) { continue; }
            return None;
        };
        let direct = path.join(part);
        if direct.exists() { path = direct; continue; }
        let mut candidates: Vec<_> = std::fs::read_dir(&path).ok()?
            .filter_map(|entry| entry.ok())
            .filter(|entry| entry.file_name().to_string_lossy()
                .eq_ignore_ascii_case(&part.to_string_lossy()))
            .map(|entry| entry.path())
            .collect();
        candidates.sort();
        path = candidates.into_iter().next()?;
    }
    Some(path)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn volume_and_frequency_are_clamped() {
        assert_eq!(gain_for_volume_percent(-50), 0.0);
        assert_eq!(gain_for_volume_percent(100), 1.0);
        assert_eq!(gain_for_volume_percent(10_000), 2.0);
        assert_eq!(rate_for_frequency_percent(44_100, 100), 44_100);
        assert_eq!(rate_for_frequency_percent(44_100, 200), 88_200);
        assert_eq!(rate_for_frequency_percent(44_100, 0), 11_025);
        assert_eq!(rate_for_frequency_percent(48_000, 10_000), 192_000);
    }
    #[test]
    fn envelope_fades_in_then_holds() {
        let mut envelope = Envelope::fading_in(0.8, 4);
        assert_eq!(envelope.current, 0.0);
        let gains: Vec<f32> = (0..5).map(|_| envelope.step().unwrap()).collect();
        assert_eq!(gains, vec![0.2, 0.4, 0.6, 0.8, 0.8]);
    }
    #[test]
    fn envelope_fades_out_from_current_gain_and_ends() {
        let mut envelope = Envelope::fading_in(1.0, 2);
        envelope.step();
        assert_eq!(envelope.current, 0.5);
        envelope.fade_out(2);
        assert_eq!(envelope.step(), Some(0.25));
        assert_eq!(envelope.step(), None);
    }
    #[test]
    fn envelope_retarget_revives_a_fading_out_voice() {
        let mut envelope = Envelope::steady(1.0);
        envelope.fade_out(10);
        envelope.step();
        envelope.retarget(0.5, 0);
        assert!(!envelope.is_fading_out());
        assert_eq!(envelope.step(), Some(0.5));
    }
    #[test]
    fn envelope_retarget_fades_from_current_gain() {
        // Interpolates from the gain reached so far, like the Kotlin
        // player's wolfSoundFadeGain tick, not from silence.
        let mut envelope = Envelope::steady(1.0);
        envelope.retarget(0.5, 2);
        assert_eq!(envelope.step(), Some(0.75));
        assert_eq!(envelope.step(), Some(0.5));
        assert_eq!(envelope.step(), Some(0.5));
    }

    fn decoded(frames: usize, loop_start: Option<usize>) -> Arc<DecodedAudio> {
        Arc::new(DecodedAudio {
            sample_rate: 8000,
            channels: 1,
            samples: vec![0.25; frames],
            loop_start_frame: loop_start,
            loop_end_frame: None,
        })
    }
    #[test]
    fn short_loop_wraps_at_loop_point_without_growing_cursor() {
        let mut playback = AudioPlayback::start(decoded(100, Some(40)), true, 1.0, 8000, 0, 0, 0).unwrap();
        for _ in 0..20 {
            assert!(playback.tick().unwrap());
            assert!((40..=100).contains(&playback.cursor), "cursor {}", playback.cursor);
        }
    }
    #[test]
    fn one_shot_finishes_after_draining() {
        let mut playback = AudioPlayback::start(decoded(100, None), false, 1.0, 8000, 0, 0, 0).unwrap();
        // The stub drains instantly, so the first tick sees an empty queue
        // with everything flushed.
        assert!(!playback.tick().unwrap());
    }
    #[test]
    fn start_offset_loop_point_and_delay_apply() {
        // 8000 Hz: start at 5 ms (frame 40), loop from 2 ms (frame 16)
        // instead of the tagged frame 40.
        let mut playback =
            AudioPlayback::start(decoded(100, Some(40)), true, 1.0, 8000, 5, 2, 0).unwrap();
        assert_eq!(playback.loop_start, 16);
        assert!(playback.cursor >= 40);
        // A delayed one-shot queues nothing until the delay elapses.
        let mut delayed =
            AudioPlayback::start(decoded(100, None), false, 1.0, 8000, 0, 0, 2).unwrap();
        assert!(delayed.tick().unwrap());
        assert!(!delayed.started);
        assert!(delayed.tick().unwrap());
        assert!(delayed.started);
    }
    #[test]
    fn queue_target_is_half_a_second() {
        assert_eq!(queue_target_bytes(44_100, 8), 22_050 * 8);
        assert_eq!(queue_target_bytes(0, 8), 8);
    }
    #[test]
    fn mixer_dedupes_bgm_and_fades_out_on_stop() {
        let root = std::env::temp_dir().join(format!("wolf-audio-mixer-{}", std::process::id()));
        std::fs::create_dir_all(root.join("Data/BGM")).unwrap();
        // Minimal WAV the decoder accepts.
        let mut wav = b"RIFF".to_vec();
        wav.extend_from_slice(&44u32.to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&8000u32.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());
        wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&8u32.to_le_bytes());
        wav.extend_from_slice(&[0; 8]);
        std::fs::write(root.join("Data/BGM/theme.wav"), &wav).unwrap();
        let request = crate::sound_command::SoundRequest {
            process: 0, channel: 0, resource_id: 1, data_path: "Data/BGM/theme.wav".into(),
            volume_percent: 100, frequency_percent: 100, fade_frames: 0, looping: true,
            start_ms: 0, loop_point_ms: 0, delay_frames: 0,
        };
        let mut mixer = AudioMixer::default();
        mixer.play(&root, &request).unwrap();
        mixer.play(&root, &request).unwrap();
        assert_eq!(mixer.voices.len(), 1, "same BGM must not stack or restart");
        let mut quieter = request.clone();
        quieter.volume_percent = 50;
        mixer.play(&root, &quieter).unwrap();
        assert_eq!(mixer.voices.len(), 1);
        assert_eq!(mixer.voices[0].envelope.current, 0.5);
        // Missing file is an error the caller logs, not a panic.
        let mut missing = request.clone();
        missing.data_path = "Data/BGM/nope.wav".into();
        assert!(mixer.play(&root, &missing).is_err());
        assert_eq!(mixer.voices.len(), 1, "failed replacement keeps the old BGM");
        // Fade-out stop removes the voice after the fade.
        let stop = crate::sound_command::SoundRequest {
            process: 0, channel: 0, resource_id: 0xFFFF, data_path: String::new(),
            volume_percent: 100, frequency_percent: 100, fade_frames: 2, looping: false,
            start_ms: 0, loop_point_ms: 0, delay_frames: 0,
        };
        mixer.play(&root, &stop).unwrap();
        mixer.tick();
        assert_eq!(mixer.voices.len(), 1);
        mixer.tick();
        assert_eq!(mixer.voices.len(), 0);
        std::fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn preload_caches_without_a_voice_and_free_evicts() {
        let root = std::env::temp_dir().join(format!("wolf-audio-preload-{}", std::process::id()));
        std::fs::create_dir_all(root.join("Data/BGM")).unwrap();
        let mut wav = b"RIFF".to_vec();
        wav.extend_from_slice(&44u32.to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&8000u32.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());
        wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&8u32.to_le_bytes());
        wav.extend_from_slice(&[0; 8]);
        std::fs::write(root.join("Data/BGM/theme.wav"), &wav).unwrap();
        let request = |process: i32| crate::sound_command::SoundRequest {
            process, channel: 0, resource_id: 1, data_path: "Data/BGM/theme.wav".into(),
            volume_percent: 100, frequency_percent: 100, fade_frames: 0, looping: true,
            start_ms: 0, loop_point_ms: 0, delay_frames: 0,
        };
        let mut mixer = AudioMixer::default();
        mixer.play(&root, &request(1)).unwrap();
        assert_eq!(mixer.voices.len(), 0, "preload must not start a voice");
        assert_eq!(mixer.cache.len(), 1);
        // Playback reuses the preloaded decode; free then evicts the cache
        // entry without stopping the playing voice.
        mixer.play(&root, &request(0)).unwrap();
        assert_eq!(mixer.voices.len(), 1);
        mixer.play(&root, &request(3)).unwrap();
        assert_eq!(mixer.cache.len(), 0);
        assert_eq!(mixer.voices.len(), 1, "free must not stop playback");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn audio_candidates_try_named_file_then_siblings() {
        let candidates = audio_candidates("Data/BGM/theme.ogg");
        assert_eq!(candidates[0], "Data/BGM/theme.ogg");
        assert_eq!(candidates[1], "Data/BGM/theme.opus");
        assert!(candidates.contains(&"Data/BGM/theme.mp3".to_string()));
        assert_eq!(
            candidates.iter().filter(|path| path.ends_with(".ogg")).count(),
            1,
        );
        // WMA has no decoder: decodable siblings go first, the named file
        // last in case its content was renamed.
        let wma = audio_candidates("Data\\BGM\\theme.wma");
        assert_eq!(wma[0], "Data/BGM/theme.ogg");
        assert_eq!(wma.last().unwrap(), "Data/BGM/theme.wma");
        // Dots in the stem and no extension at all both keep working.
        assert_eq!(audio_candidates("Data/SE/hit.v2.wav")[1], "Data/SE/hit.v2.ogg");
        assert_eq!(audio_candidates("Data/SE/hit")[0], "Data/SE/hit");
        assert_eq!(audio_candidates("Data/SE/hit")[1], "Data/SE/hit.ogg");
    }
    #[test]
    fn mixer_falls_back_to_sibling_format() {
        let root = std::env::temp_dir().join(format!("wolf-audio-fallback-{}", std::process::id()));
        std::fs::create_dir_all(root.join("Data/BGM")).unwrap();
        let mut wav = b"RIFF".to_vec();
        wav.extend_from_slice(&44u32.to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&8000u32.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());
        wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&8u32.to_le_bytes());
        wav.extend_from_slice(&[0; 8]);
        std::fs::write(root.join("Data/BGM/theme.wav"), &wav).unwrap();
        // A real WMA header: undecodable, but the .wav sibling plays.
        let mut wma = vec![
            0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62,
            0xCE, 0x6C,
        ];
        wma.extend_from_slice(&[0; 64]);
        std::fs::write(root.join("Data/BGM/theme.wma"), &wma).unwrap();
        let request = |path: &str| crate::sound_command::SoundRequest {
            process: 0, channel: 0, resource_id: 1, data_path: path.into(),
            volume_percent: 100, frequency_percent: 100, fade_frames: 0, looping: true,
            start_ms: 0, loop_point_ms: 0, delay_frames: 0,
        };
        let mut mixer = AudioMixer::default();
        mixer.play(&root, &request("Data/BGM/theme.wma")).unwrap();
        assert_eq!(mixer.voices.len(), 1);
        // Missing named file with a decodable sibling also plays.
        mixer.play(&root, &request("Data/BGM/theme.ogg")).unwrap();
        assert_eq!(mixer.voices.len(), 1);
        // Nothing decodable anywhere is still an error.
        assert!(mixer.play(&root, &request("Data/BGM/absent.wma")).is_err());
        std::fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn resolves_loose_files_case_insensitively() {
        let root = std::env::temp_dir().join(format!("wolf-audio-case-{}", std::process::id()));
        std::fs::create_dir_all(root.join("Data/BGM")).unwrap();
        std::fs::write(root.join("Data/BGM/Theme.OGG"), b"x").unwrap();
        assert_eq!(
            resolve_case_insensitive(&root, "data/bgm/theme.ogg"),
            Some(root.join("Data/BGM/Theme.OGG")),
        );
        assert_eq!(resolve_case_insensitive(&root, "../outside.ogg"), None);
        assert_eq!(resolve_case_insensitive(&root, "Data/BGM/missing.ogg"), None);
        std::fs::remove_dir_all(root).unwrap();
    }
}
