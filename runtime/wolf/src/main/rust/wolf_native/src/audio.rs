//! Rust PCM decoding for WOLF BGM/SE: Ogg/Vorbis, Ogg/Opus, WAV
//! (PCM/ADPCM), MP3, FLAC, AAC/M4A, AIFF and MIDI, loose or from `.wolf`
//! archives. An OGV file decodes to its Vorbis/Opus audio track here;
//! the Theora picture is decoded separately (see `theora_video`) and
//! the overlay plays the two together. WMA has no pure-Rust decoder
//! and fails with a named error; the mixer then looks for the same
//! track in another format.
//!
//! Everything decodes to interleaved float PCM up front (bounded by
//! [`MAX_SAMPLES`]); the mixer then only queues slices. Loop points come
//! from `LOOPSTART`/`LOOPLENGTH` tags (Vorbis comments, ID3, MP4), a WAV
//! `smpl` chunk, or MIDI loop markers, when the file carries them.
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use symphonia::core::{audio::SampleBuffer, codecs::DecoderOptions, codecs::CODEC_TYPE_OPUS,
    codecs::CODEC_TYPE_WMA, errors::Error, formats::FormatOptions, io::MediaSourceStream,
    meta::Value, meta::MetadataOptions, probe::Hint};

/// Audio extensions the runtime can decode, best first. When the file a
/// game names is missing or undecodable (a `.wma` track, say), the mixer
/// tries the same base name with these extensions in this order.
pub const AUDIO_EXTENSIONS: &[&str] = &[
    "ogg", "opus", "mp3", "wav", "flac", "m4a", "aac", "mid", "midi", "oga", "aiff", "aif", "ogv",
];

/// Extensions naming audio no decoder here (or on Android) can play.
pub fn is_unsupported_audio_extension(extension: &str) -> bool {
    matches!(extension.to_ascii_lowercase().as_str(), "wma" | "asf" | "wmv")
}

/// ASF header GUID, the container WMA audio ships in.
const ASF_HEADER_GUID: [u8; 16] = [
    0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C,
];

/// Named error for formats recognised by magic but not decodable, so the
/// log says what the file is instead of a bare probe failure. `head` is
/// the start of the file; Ogg codec headers sit in the first pages.
pub fn unsupported_format_error(head: &[u8], extension: Option<&str>) -> Option<String> {
    if head.starts_with(&ASF_HEADER_GUID)
        || extension.is_some_and(is_unsupported_audio_extension)
    {
        return Some(
            "WMA audio is not supported: no WMA decoder is bundled".into(),
        );
    }
    if head.starts_with(b"OggS") {
        let window = &head[..head.len().min(64 * 1024)];
        let has = |needle: &[u8]| window.windows(needle.len()).any(|part| part == needle);
        if has(b"\x80theora") && !has(b"\x01vorbis") && !has(b"OpusHead") {
            return Some(
                "OGV video has no Vorbis/Opus audio track"
                    .into(),
            );
        }
    }
    None
}

/// Decoded-size ceiling: 32M float samples (128 MiB), about six minutes of
/// stereo 44.1 kHz. Longer tracks fail to decode and the mixer skips them;
/// the game keeps running without that track.
pub const MAX_SAMPLES: usize = 32 * 1024 * 1024;
/// Corrupt packets are skipped, but a file that is mostly corruption is an
/// error rather than an unbounded scan.
const MAX_SKIPPED_PACKETS: usize = 4096;

#[derive(Debug)]
pub struct DecodedAudio {
    pub sample_rate: u32,
    pub channels: u32,
    /// Interleaved normalized float PCM, ready for an SDL audio stream.
    pub samples: Vec<f32>,
    /// Loop start frame from file metadata, if any.
    pub loop_start_frame: Option<usize>,
    /// Loop end frame (exclusive) from file metadata, if any.
    pub loop_end_frame: Option<usize>,
}

impl DecodedAudio {
    pub fn frames(&self) -> usize {
        if self.channels == 0 { 0 } else { self.samples.len() / self.channels as usize }
    }

    /// Validated loop range in frames; falls back to the whole track when
    /// the metadata range is empty or outside the decoded audio.
    pub fn loop_range(&self) -> (usize, usize) {
        let frames = self.frames();
        let start = self.loop_start_frame.unwrap_or(0);
        let end = self.loop_end_frame.unwrap_or(frames).min(frames);
        if start < end { (start, end) } else { (0, frames) }
    }
}

pub fn decode_file(path: &Path) -> Result<DecodedAudio, String> {
    let extension = path.extension().and_then(|value| value.to_str());
    // Sniff MIDI by magic, not just extension: deployments rename files.
    // The head also names undecodable formats (WMA, Theora-only OGV) when
    // decoding fails, instead of a bare probe error.
    let mut header = vec![0u8; 64 * 1024];
    let header_len = std::fs::File::open(path)
        .and_then(|mut file| file.read(&mut header))
        .map_err(|error| format!("audio {}: {error}", path.display()))?;
    header.truncate(header_len);
    if crate::midi::is_midi(&header) {
        let data = std::fs::read(path).map_err(|error| format!("audio {}: {error}", path.display()))?;
        return decode_bytes(&data, extension)
            .map_err(|error| format!("audio {}: {error}", path.display()));
    }
    let file = std::fs::File::open(path).map_err(|error| format!("audio {}: {error}", path.display()))?;
    let wav_loop = wav_smpl_loop_file(path);
    let mut hint = Hint::new();
    if let Some(extension) = extension { hint.with_extension(extension); }
    let mut audio = decode_stream(MediaSourceStream::new(Box::new(file), Default::default()), &hint)
        .map_err(|error| {
            let error = unsupported_format_error(&header, extension).unwrap_or(error);
            format!("audio {}: {error}", path.display())
        })?;
    apply_loop(&mut audio, wav_loop);
    Ok(audio)
}

/// Decodes audio held in memory, for example an entry read from a `.wolf`
/// archive. MIDI is rendered by the built-in synth; other formats go
/// through Symphonia.
pub fn decode_bytes(data: &[u8], extension: Option<&str>) -> Result<DecodedAudio, String> {
    if crate::midi::is_midi(data) {
        let rendered = crate::midi::render_midi_with_loop(data)?;
        if rendered.samples.len() > MAX_SAMPLES {
            return Err("decoded audio exceeds 128 MiB limit".into());
        }
        return Ok(DecodedAudio {
            sample_rate: rendered.sample_rate,
            channels: rendered.channels,
            samples: rendered.samples,
            loop_start_frame: rendered.loop_start_frame,
            loop_end_frame: rendered.loop_end_frame,
        });
    }
    let wav_loop = wav_smpl_loop(data);
    let mut hint = Hint::new();
    if let Some(extension) = extension { hint.with_extension(extension); }
    let mut audio = decode_stream(
        MediaSourceStream::new(Box::new(std::io::Cursor::new(data.to_vec())), Default::default()),
        &hint,
    )
    .map_err(|error| unsupported_format_error(data, extension).unwrap_or(error))?;
    apply_loop(&mut audio, wav_loop);
    Ok(audio)
}

fn apply_loop(audio: &mut DecodedAudio, wav_loop: Option<(usize, usize)>) {
    if audio.loop_start_frame.is_none() {
        if let Some((start, end)) = wav_loop {
            audio.loop_start_frame = Some(start);
            audio.loop_end_frame = Some(end);
        }
    }
}

fn decode_stream(stream: MediaSourceStream, hint: &Hint) -> Result<DecodedAudio, String> {
    // Gapless timestamps make the Ogg frame count span exactly the
    // granule positions, which the Opus end trim relies on.
    let mut format = symphonia::default::get_probe().format(hint, stream,
        &FormatOptions { enable_gapless: true, ..FormatOptions::default() }, &MetadataOptions::default()).map_err(|error| error.to_string())?.format;
    // First track a decoder exists for, not blindly the first track: an
    // OGV's Theora stream is skipped by the Ogg demuxer, but containers
    // that do list a video or unsupported track must still yield their
    // audio track instead of failing on the default.
    let mut chosen: Option<(u32, PacketDecoder)> = None;
    let mut unsupported: Vec<String> = Vec::new();
    for track in format.tracks() {
        if track.codec_params.codec == CODEC_TYPE_OPUS {
            match OpusTrackDecoder::new(&track.codec_params) {
                Ok(decoder) => {
                    chosen = Some((track.id, PacketDecoder::Opus(Box::new(decoder))));
                    break;
                }
                Err(error) => unsupported.push(error),
            }
            continue;
        }
        match symphonia::default::get_codecs()
            .make(&track.codec_params, &DecoderOptions::default())
        {
            Ok(decoder) => {
                chosen = Some((track.id, PacketDecoder::Symphonia(decoder)));
                break;
            }
            Err(_) => unsupported.push(codec_name(track.codec_params.codec)),
        }
    }
    let (id, mut decoder) = chosen.ok_or_else(|| {
        if unsupported.iter().any(|name| name == "WMA") {
            "WMA audio is not supported: no WMA decoder is bundled".to_string()
        } else if unsupported.is_empty() {
            "audio has no decodable track".to_string()
        } else {
            format!("unsupported audio codec: {}", unsupported.join(", "))
        }
    })?;
    let mut loop_tags: Vec<(String, String)> = Vec::new();
    collect_loop_tags(&mut *format, &mut loop_tags);
    let mut output = DecodedAudio {
        sample_rate: 0,
        channels: 0,
        samples: Vec::new(),
        loop_start_frame: None,
        loop_end_frame: None,
    };
    let mut skipped = 0usize;
    loop {
        let packet = match format.next_packet() {
            Ok(packet) => packet,
            Err(Error::IoError(error)) if error.kind() == std::io::ErrorKind::UnexpectedEof => break,
            // One corrupt packet must not silence the whole track.
            Err(Error::DecodeError(_)) | Err(Error::ResetRequired) => {
                skipped += 1;
                if skipped > MAX_SKIPPED_PACKETS { return Err("audio is mostly corrupt packets".into()); }
                continue;
            }
            Err(error) => return Err(error.to_string()),
        };
        if packet.track_id() != id { continue; }
        let (rate, channels, samples) = match decoder.decode(&packet) {
            Ok(decoded) => decoded,
            // One corrupt packet must not silence the whole track.
            Err(PacketError::Skip) => {
                skipped += 1;
                if skipped > MAX_SKIPPED_PACKETS { return Err("audio is mostly corrupt packets".into()); }
                continue;
            }
            Err(PacketError::Fatal(error)) => return Err(error),
        };
        if samples.is_empty() { continue; }
        if rate == 0 || channels == 0 { return Err("invalid audio sample format".into()); }
        if output.sample_rate != 0 && (output.sample_rate != rate || output.channels != channels) {
            return Err("audio changes sample format midstream".into());
        }
        output.sample_rate = rate;
        output.channels = channels;
        if output.samples.len().saturating_add(samples.len()) > MAX_SAMPLES {
            return Err("decoded audio exceeds 128 MiB limit".into());
        }
        output.samples.extend(samples.iter().map(|sample| {
            if sample.is_finite() { sample.clamp(-1.0, 1.0) } else { 0.0 }
        }));
    }
    collect_loop_tags(&mut *format, &mut loop_tags);
    decoder.finish(&mut output);
    if output.samples.is_empty() { return Err("audio contains no decoded samples".into()); }
    if output.channels > 8 {
        // SDL streams take at most 8 channels; fold wider layouts to stereo.
        output.samples = fold_to_stereo(&output.samples, output.channels as usize);
        output.channels = 2;
    }
    let (loop_start, loop_end) = loop_points_from_tags(loop_tags.iter().map(|(k, v)| (k.as_str(), v.as_str())));
    output.loop_start_frame = loop_start;
    output.loop_end_frame = loop_end;
    Ok(output)
}

enum PacketError {
    /// Corrupt packet; skip it and keep decoding.
    Skip,
    Fatal(String),
}

/// One track's packet decoder: Symphonia's, or Opus (demuxed by Symphonia,
/// decoded by ropus, a pure-Rust libopus port).
enum PacketDecoder {
    Symphonia(Box<dyn symphonia::core::codecs::Decoder>),
    Opus(Box<OpusTrackDecoder>),
}

impl PacketDecoder {
    /// Decodes one packet to (sample rate, channels, interleaved float PCM).
    fn decode(
        &mut self,
        packet: &symphonia::core::formats::Packet,
    ) -> Result<(u32, u32, Vec<f32>), PacketError> {
        match self {
            PacketDecoder::Opus(decoder) => decoder.decode(packet.buf()),
            PacketDecoder::Symphonia(decoder) => {
                let decoded = match decoder.decode(packet) {
                    Ok(decoded) => decoded,
                    Err(Error::DecodeError(_)) => return Err(PacketError::Skip),
                    Err(Error::ResetRequired) => {
                        decoder.reset();
                        return Ok((0, 0, Vec::new()));
                    }
                    Err(error) => return Err(PacketError::Fatal(error.to_string())),
                };
                let rate = decoded.spec().rate;
                let channels = decoded.spec().channels.count() as u32;
                let mut samples =
                    SampleBuffer::<f32>::new(decoded.capacity() as u64, *decoded.spec());
                samples.copy_interleaved_ref(decoded);
                Ok((rate, channels, samples.samples().to_vec()))
            }
        }
    }

    fn finish(&mut self, output: &mut DecodedAudio) {
        if let PacketDecoder::Opus(decoder) = self {
            decoder.finish(output);
        }
    }
}

fn codec_name(codec: symphonia::core::codecs::CodecType) -> String {
    if codec == CODEC_TYPE_WMA {
        "WMA".into()
    } else if codec == CODEC_TYPE_OPUS {
        "Opus".into()
    } else {
        format!("codec {codec:?}")
    }
}

/// Parsed `OpusHead` identification header (RFC 7845 section 5.1).
#[derive(Debug, PartialEq)]
struct OpusHead {
    channels: u32,
    pre_skip: u32,
    /// Output gain in Q8 dB.
    gain: i32,
    mapping_family: u8,
    streams: u8,
    coupled_streams: u8,
    mapping: Vec<u8>,
}

fn parse_opus_head(data: &[u8]) -> Result<OpusHead, String> {
    if data.len() < 19 || &data[0..8] != b"OpusHead" {
        return Err("Opus track has no OpusHead header".into());
    }
    let channels = u32::from(data[9]);
    if channels == 0 || channels > 8 {
        return Err(format!("Opus channel count {channels} is not supported"));
    }
    let pre_skip = u32::from(u16::from_le_bytes([data[10], data[11]]));
    let gain = i32::from(i16::from_le_bytes([data[16], data[17]]));
    let mapping_family = data[18];
    let (streams, coupled_streams, mapping) = match mapping_family {
        0 => {
            if channels > 2 {
                return Err("Opus mapping family 0 with more than 2 channels".into());
            }
            (1, u8::from(channels == 2), (0..channels as u8).collect())
        }
        1 | 255 => {
            if data.len() < 21 + channels as usize {
                return Err("OpusHead channel mapping is truncated".into());
            }
            (
                data[19],
                data[20],
                data[21..21 + channels as usize].to_vec(),
            )
        }
        other => return Err(format!("Opus channel mapping family {other} is not supported")),
    };
    Ok(OpusHead {
        channels,
        pre_skip,
        gain,
        mapping_family,
        streams,
        coupled_streams,
        mapping,
    })
}

enum OpusInner {
    Single(ropus::Decoder),
    Multi(ropus::OpusMSDecoder),
}

struct OpusTrackDecoder {
    inner: OpusInner,
    channels: u32,
    /// Encoder delay frames still to drop from the head (RFC 7845 pre-skip).
    pre_skip_remaining: usize,
    /// Gain factor for the multistream path, whose decoder has no gain
    /// control; the single-stream decoder applies the header gain itself.
    gain_factor: f32,
    /// Total frames the container promises, when it says; the final packet
    /// is padded past the end and the excess is trimmed in `finish`.
    expected_frames: Option<usize>,
    scratch_f32: Vec<f32>,
    scratch_i16: Vec<i16>,
}

impl OpusTrackDecoder {
    fn new(params: &symphonia::core::codecs::CodecParameters) -> Result<Self, String> {
        let extra = params
            .extra_data
            .as_deref()
            .ok_or("Opus track has no OpusHead header")?;
        let head = parse_opus_head(extra)?;
        let channels = params
            .channels
            .map(|channels| channels.count() as u32)
            .unwrap_or(head.channels);
        if channels != head.channels {
            return Err("Opus header and container channel counts differ".into());
        }
        let (inner, gain_factor) = if head.mapping_family == 0 {
            let layout = if channels == 1 {
                ropus::Channels::Mono
            } else {
                ropus::Channels::Stereo
            };
            let mut decoder = ropus::Decoder::new(48_000, layout)
                .map_err(|error| format!("Opus decoder: {error:?}"))?;
            decoder
                .set_gain(head.gain)
                .map_err(|error| format!("Opus decoder gain: {error:?}"))?;
            (OpusInner::Single(decoder), 1.0)
        } else {
            let decoder = ropus::OpusMSDecoder::new(
                48_000,
                channels as i32,
                i32::from(head.streams),
                i32::from(head.coupled_streams),
                &head.mapping,
            )
            .map_err(|code| format!("Opus multistream decoder: error {code}"))?;
            // Header gain is Q8 dB: 10^(gain / 256 / 20).
            (OpusInner::Multi(decoder), 10f32.powf(head.gain as f32 / 5120.0))
        };
        let pre_skip = head.pre_skip;
        Ok(Self {
            inner,
            channels,
            pre_skip_remaining: pre_skip as usize,
            gain_factor,
            // The container frame count spans the pre-skip and the final
            // packet's padding; neither is playable audio.
            expected_frames: params.n_frames.map(|frames| {
                frames
                    .saturating_sub(u64::from(pre_skip))
                    .saturating_sub(u64::from(params.padding.unwrap_or(0))) as usize
            }),
            // 120 ms at 48 kHz is the longest Opus packet.
            scratch_f32: vec![0.0; 5760 * channels as usize],
            scratch_i16: vec![0; 5760 * channels as usize],
        })
    }

    fn decode(&mut self, packet: &[u8]) -> Result<(u32, u32, Vec<f32>), PacketError> {
        if packet.is_empty() {
            return Ok((48_000, self.channels, Vec::new()));
        }
        let frames = match &mut self.inner {
            OpusInner::Single(decoder) => decoder
                .decode_float(packet, &mut self.scratch_f32, ropus::DecodeMode::Normal)
                .map_err(|_| PacketError::Skip)?,
            OpusInner::Multi(decoder) => {
                let frames = decoder
                    .decode(
                        Some(packet),
                        packet.len() as i32,
                        &mut self.scratch_i16,
                        5760,
                        false,
                    )
                    .map_err(|_| PacketError::Skip)?;
                if frames < 0 {
                    return Err(PacketError::Skip);
                }
                let frames = frames as usize;
                for (out, sample) in self
                    .scratch_f32
                    .iter_mut()
                    .zip(self.scratch_i16.iter())
                    .take(frames * self.channels as usize)
                {
                    *out = *sample as f32 / 32768.0 * self.gain_factor;
                }
                frames
            }
        };
        let mut samples = self.scratch_f32[..frames * self.channels as usize].to_vec();
        if self.pre_skip_remaining > 0 {
            let drop_frames = self.pre_skip_remaining.min(frames);
            samples.drain(..drop_frames * self.channels as usize);
            self.pre_skip_remaining -= drop_frames;
        }
        Ok((48_000, self.channels, samples))
    }

    fn finish(&mut self, output: &mut DecodedAudio) {
        if let Some(expected) = self.expected_frames {
            let channels = output.channels as usize;
            if channels > 0 && output.frames() > expected {
                output.samples.truncate(expected * channels);
            }
        }
    }
}

/// 16-bit PCM WAV bytes for decoded audio, for handing Rust-decoded tracks
/// (an OGV's audio track, AIFF) to the Kotlin `MediaPlayer` path.
pub fn encode_wav16(audio: &DecodedAudio) -> Option<Vec<u8>> {
    if audio.sample_rate == 0 || audio.channels == 0 || audio.channels > 8 {
        return None;
    }
    let data_bytes = u32::try_from(audio.samples.len().checked_mul(2)?).ok()?;
    let channels = audio.channels;
    let mut wav = Vec::with_capacity(44 + audio.samples.len() * 2);
    wav.extend_from_slice(b"RIFF");
    wav.extend_from_slice(&(36 + data_bytes).to_le_bytes());
    wav.extend_from_slice(b"WAVEfmt ");
    wav.extend_from_slice(&16u32.to_le_bytes());
    wav.extend_from_slice(&1u16.to_le_bytes());
    wav.extend_from_slice(&(channels as u16).to_le_bytes());
    wav.extend_from_slice(&audio.sample_rate.to_le_bytes());
    wav.extend_from_slice(&(audio.sample_rate * channels * 2).to_le_bytes());
    wav.extend_from_slice(&((channels * 2) as u16).to_le_bytes());
    wav.extend_from_slice(&16u16.to_le_bytes());
    wav.extend_from_slice(b"data");
    wav.extend_from_slice(&data_bytes.to_le_bytes());
    for sample in &audio.samples {
        let pcm = (sample.clamp(-1.0, 1.0) * i16::MAX as f32) as i16;
        wav.extend_from_slice(&pcm.to_le_bytes());
    }
    Some(wav)
}

fn collect_loop_tags(
    format: &mut dyn symphonia::core::formats::FormatReader,
    into: &mut Vec<(String, String)>,
) {
    let mut metadata = format.metadata();
    while let Some(revision) = metadata.pop() {
        for tag in revision.tags() {
            into.push((tag.key.clone(), tag_value_string(&tag.value)));
        }
    }
    if let Some(revision) = metadata.current() {
        for tag in revision.tags() {
            into.push((tag.key.clone(), tag_value_string(&tag.value)));
        }
    }
}

fn tag_value_string(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        Value::UnsignedInt(number) => number.to_string(),
        Value::SignedInt(number) => number.to_string(),
        Value::Float(number) => number.to_string(),
        _ => String::new(),
    }
}

/// `LOOPSTART`/`LOOPLENGTH` in sample frames, the convention RPG Maker and
/// many WOLF-era Ogg files use. Keys match case-insensitively and ignore
/// separators, so ID3 `TXXX` descriptions and Vorbis comments both land.
pub fn loop_points_from_tags<'a>(
    tags: impl Iterator<Item = (&'a str, &'a str)>,
) -> (Option<usize>, Option<usize>) {
    let mut start: Option<usize> = None;
    let mut length: Option<usize> = None;
    for (key, value) in tags {
        let normalized: String = key.chars()
            .filter(|character| character.is_ascii_alphanumeric())
            .map(|character| character.to_ascii_lowercase())
            .collect();
        let parsed = value.trim().parse::<f64>().ok()
            .filter(|number| number.is_finite() && *number >= 0.0)
            .map(|number| number as usize);
        match normalized.as_str() {
            "loopstart" => start = parsed.or(start),
            "looplength" => length = parsed.or(length),
            _ => {}
        }
    }
    let end = match (start, length) {
        (Some(start), Some(length)) if length > 0 => Some(start.saturating_add(length)),
        _ => None,
    };
    (start, end)
}

/// Folds an interleaved stream wider than stereo down to stereo by
/// averaging even channels left and odd channels right. Layouts that wide
/// do not occur in WOLF deployments; this only keeps such a file audible.
pub fn fold_to_stereo(samples: &[f32], channels: usize) -> Vec<f32> {
    if channels <= 2 { return samples.to_vec(); }
    let frames = samples.len() / channels;
    let mut folded = Vec::with_capacity(frames * 2);
    for frame in 0..frames {
        let (mut left, mut right, mut left_count, mut right_count) = (0f32, 0f32, 0f32, 0f32);
        for channel in 0..channels {
            let sample = samples[frame * channels + channel];
            if channel % 2 == 0 { left += sample; left_count += 1.0; }
            else { right += sample; right_count += 1.0; }
        }
        folded.push(if left_count > 0.0 { left / left_count } else { 0.0 });
        folded.push(if right_count > 0.0 { right / right_count } else { 0.0 });
    }
    folded
}

/// First forward loop of a WAV `smpl` chunk, as (start, end-exclusive)
/// frames. The chunk stores an inclusive end frame.
pub fn wav_smpl_loop(data: &[u8]) -> Option<(usize, usize)> {
    if data.len() < 12 || &data[0..4] != b"RIFF" || &data[8..12] != b"WAVE" { return None; }
    let mut offset = 12usize;
    while offset + 8 <= data.len() {
        let chunk = &data[offset..offset + 4];
        let size = u32::from_le_bytes(data[offset + 4..offset + 8].try_into().ok()?) as usize;
        let body = offset + 8;
        if chunk == b"smpl" {
            return parse_smpl(data.get(body..body.saturating_add(size))?);
        }
        offset = body.checked_add(size + (size & 1))?;
    }
    None
}

fn wav_smpl_loop_file(path: &Path) -> Option<(usize, usize)> {
    let mut file = std::fs::File::open(path).ok()?;
    let mut header = [0u8; 12];
    file.read_exact(&mut header).ok()?;
    if &header[0..4] != b"RIFF" || &header[8..12] != b"WAVE" { return None; }
    // Walk chunk headers by seeking, so an `smpl` after the data chunk is
    // still found without reading the whole file.
    for _ in 0..1024 {
        let mut chunk_header = [0u8; 8];
        file.read_exact(&mut chunk_header).ok()?;
        let size = u32::from_le_bytes(chunk_header[4..8].try_into().ok()?) as u64;
        if &chunk_header[0..4] == b"smpl" {
            let mut body = vec![0u8; size.min(1 << 20) as usize];
            file.read_exact(&mut body).ok()?;
            return parse_smpl(&body);
        }
        file.seek(SeekFrom::Current(size as i64 + (size & 1) as i64)).ok()?;
    }
    None
}

fn parse_smpl(body: &[u8]) -> Option<(usize, usize)> {
    // 9 u32 header fields, then per-loop: cue id, type, start, end,
    // fraction, play count. Type 0 is a forward loop.
    let word = |index: usize| -> Option<u32> {
        body.get(index * 4..index * 4 + 4)
            .map(|bytes| u32::from_le_bytes(bytes.try_into().unwrap()))
    };
    let loops = word(7)?;
    for index in 0..loops as usize {
        let base = 9 + index * 6;
        if word(base + 1)? != 0 { continue; }
        let start = word(base + 2)? as usize;
        let end_inclusive = word(base + 3)? as usize;
        if end_inclusive >= start {
            return Some((start, end_inclusive + 1));
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    fn wav_bytes(extra_chunks: &[u8], samples: &[i16]) -> Vec<u8> {
        let mut bytes = b"RIFF".to_vec();
        bytes.extend_from_slice(&0u32.to_le_bytes());
        bytes.extend_from_slice(b"WAVEfmt ");
        bytes.extend_from_slice(&16u32.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes());
        bytes.extend_from_slice(&2u16.to_le_bytes());
        bytes.extend_from_slice(&8000u32.to_le_bytes());
        bytes.extend_from_slice(&32000u32.to_le_bytes());
        bytes.extend_from_slice(&4u16.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(extra_chunks);
        bytes.extend_from_slice(b"data");
        bytes.extend_from_slice(&((samples.len() * 2) as u32).to_le_bytes());
        for sample in samples { bytes.extend_from_slice(&sample.to_le_bytes()); }
        let riff_size = (bytes.len() - 8) as u32;
        bytes[4..8].copy_from_slice(&riff_size.to_le_bytes());
        bytes
    }
    #[test]
    fn decodes_synthetic_pcm_wave_with_exact_channels_rate_and_samples() {
        let bytes = wav_bytes(&[], &[i16::MIN, 0, 16384, i16::MAX]);
        let audio = decode_bytes(&bytes, Some("wav")).unwrap();
        assert_eq!((audio.sample_rate, audio.channels), (8000, 2));
        assert_eq!(audio.samples, vec![-1.0, 0.0, 0.5, 32767.0 / 32768.0]);
        assert_eq!(audio.loop_range(), (0, 2));
    }
    #[test]
    fn wav_smpl_chunk_supplies_loop_points() {
        let mut smpl = b"smpl".to_vec();
        let mut body = Vec::new();
        for word in [0u32, 0, 0, 60, 0, 0, 0, 1, 0] { body.extend_from_slice(&word.to_le_bytes()); }
        // cue id, forward loop, frames 1..=3 inclusive.
        for word in [0u32, 0, 1, 3, 0, 0] { body.extend_from_slice(&word.to_le_bytes()); }
        smpl.extend_from_slice(&(body.len() as u32).to_le_bytes());
        smpl.extend_from_slice(&body);
        let bytes = wav_bytes(&smpl, &[0; 16]);
        assert_eq!(wav_smpl_loop(&bytes), Some((1, 4)));
        let audio = decode_bytes(&bytes, Some("wav")).unwrap();
        assert_eq!(audio.loop_range(), (1, 4));
    }
    #[test]
    fn loop_tags_parse_in_samples() {
        let tags = [("LOOPSTART", "44100"), ("LoopLength", "88200"), ("TITLE", "x")];
        assert_eq!(loop_points_from_tags(tags.into_iter()), (Some(44100), Some(132300)));
        let start_only = [("loop_start", "100")];
        assert_eq!(loop_points_from_tags(start_only.into_iter()), (Some(100), None));
        let junk = [("LOOPSTART", "soon"), ("LOOPLENGTH", "-5")];
        assert_eq!(loop_points_from_tags(junk.into_iter()), (None, None));
    }
    #[test]
    fn loop_range_rejects_metadata_outside_the_track() {
        let audio = DecodedAudio {
            sample_rate: 8000, channels: 1, samples: vec![0.0; 10],
            loop_start_frame: Some(20), loop_end_frame: Some(30),
        };
        assert_eq!(audio.loop_range(), (0, 10));
    }
    #[test]
    fn folds_wide_layouts_to_stereo() {
        let folded = fold_to_stereo(&[1.0, 0.0, 0.5, -0.5, 0.0, 1.0], 3);
        assert_eq!(folded, vec![0.75, 0.0, 0.25, 0.0]);
    }
    #[test]
    fn decodes_synthetic_midi_bytes() {
        // Format 0, one track, 480 ticks per quarter: A4 on, then off.
        let mut bytes = b"MThd".to_vec();
        bytes.extend_from_slice(&6u32.to_be_bytes());
        bytes.extend_from_slice(&0u16.to_be_bytes());
        bytes.extend_from_slice(&1u16.to_be_bytes());
        bytes.extend_from_slice(&480u16.to_be_bytes());
        let track: [u8; 12] = [
            0x00, 0x90, 69, 100, // note on
            0x83, 0x60, 0x80, 69, 0, // delta 480, note off
            0x00, 0xff, 0x2f, // end of track (length byte follows in stream)
        ];
        // The end-of-track meta event needs its zero length byte.
        let mut track = track.to_vec();
        track.push(0);
        bytes.extend_from_slice(b"MTrk");
        bytes.extend_from_slice(&(track.len() as u32).to_be_bytes());
        bytes.extend_from_slice(&track);
        let audio = decode_bytes(&bytes, Some("mid")).unwrap();
        assert_eq!((audio.sample_rate, audio.channels), (44_100, 2));
        assert!(audio.samples.iter().any(|sample| sample.abs() > 0.01));
    }
    #[test]
    fn invalid_audio_is_an_error() {
        assert!(decode_bytes(&[0; 64], None).is_err());
        assert!(decode_bytes(&[], Some("ogg")).is_err());
    }

    fn ogg_page(serial: u32, sequence: u32, header_type: u8, granule: i64, packets: &[&[u8]]) -> Vec<u8> {
        let mut segments: Vec<u8> = Vec::new();
        for packet in packets {
            let mut remaining = packet.len();
            while remaining >= 255 {
                segments.push(255);
                remaining -= 255;
            }
            segments.push(remaining as u8);
        }
        let mut page = b"OggS".to_vec();
        page.push(0);
        page.push(header_type);
        page.extend_from_slice(&granule.to_le_bytes());
        page.extend_from_slice(&serial.to_le_bytes());
        page.extend_from_slice(&sequence.to_le_bytes());
        page.extend_from_slice(&0u32.to_le_bytes());
        page.push(segments.len() as u8);
        page.extend_from_slice(&segments);
        for packet in packets {
            page.extend_from_slice(packet);
        }
        // Ogg CRC-32: polynomial 0x04c11db7, no reflection or final xor.
        let mut crc = 0u32;
        for byte in &page {
            crc ^= u32::from(*byte) << 24;
            for _ in 0..8 {
                crc = if crc & 0x8000_0000 != 0 {
                    (crc << 1) ^ 0x04c1_1db7
                } else {
                    crc << 1
                };
            }
        }
        page[22..26].copy_from_slice(&crc.to_le_bytes());
        page
    }

    /// Ogg Opus file built with the same codec that decodes it: 25 packets
    /// of 20 ms stereo sine, pre-skip 312, loop tags in OpusTags.
    fn opus_bytes() -> Vec<u8> {
        let mut encoder = ropus::Encoder::builder(
            48_000,
            ropus::Channels::Stereo,
            ropus::Application::Audio,
        )
        .build()
        .unwrap();
        let mut head = b"OpusHead".to_vec();
        head.push(1);
        head.push(2);
        head.extend_from_slice(&312u16.to_le_bytes());
        head.extend_from_slice(&48_000u32.to_le_bytes());
        head.extend_from_slice(&0i16.to_le_bytes());
        head.push(0);
        let mut tags = b"OpusTags".to_vec();
        tags.extend_from_slice(&0u32.to_le_bytes());
        tags.extend_from_slice(&2u32.to_le_bytes());
        for tag in ["LOOPSTART=4800", "LOOPLENGTH=9600"] {
            tags.extend_from_slice(&(tag.len() as u32).to_le_bytes());
            tags.extend_from_slice(tag.as_bytes());
        }
        let mut bytes = ogg_page(7, 0, 0x02, 0, &[&head]);
        bytes.extend(ogg_page(7, 1, 0, 0, &[&tags]));
        let mut granule = 312i64;
        for packet_index in 0..25 {
            let mut pcm = vec![0i16; 960 * 2];
            for frame in 0..960 {
                let t = (packet_index * 960 + frame) as f32 / 48_000.0;
                let sample = (t * 440.0 * std::f32::consts::TAU).sin() * 16_000.0;
                pcm[frame * 2] = sample as i16;
                pcm[frame * 2 + 1] = sample as i16;
            }
            let mut packet = vec![0u8; 4000];
            let len = encoder.encode(&pcm, &mut packet).unwrap();
            packet.truncate(len);
            granule += 960;
            let header_type = if packet_index == 24 { 0x04 } else { 0 };
            bytes.extend(ogg_page(7, 2 + packet_index as u32, header_type, granule, &[&packet]));
        }
        bytes
    }

    #[test]
    fn decodes_ogg_opus_with_preskip_and_loop_tags() {
        let bytes = opus_bytes();
        let audio = decode_bytes(&bytes, Some("opus")).unwrap();
        assert_eq!((audio.sample_rate, audio.channels), (48_000, 2));
        // 25 * 960 frames minus the 312 pre-skip frames.
        assert_eq!(audio.frames(), 25 * 960 - 312);
        assert!(audio.samples.iter().any(|sample| sample.abs() > 0.1));
        assert_eq!(audio.loop_range(), (4800, 4800 + 9600));
        // Renamed to .ogg, as deployments do, it still decodes by content.
        let renamed = decode_bytes(&bytes, Some("ogg")).unwrap();
        assert_eq!(renamed.frames(), audio.frames());
    }

    #[test]
    fn opus_head_parses_mapping_families() {
        let mut head = b"OpusHead".to_vec();
        head.extend_from_slice(&[1, 6]);
        head.extend_from_slice(&312u16.to_le_bytes());
        head.extend_from_slice(&48_000u32.to_le_bytes());
        head.extend_from_slice(&(-256i16).to_le_bytes());
        head.extend_from_slice(&[1, 4, 2, 0, 4, 1, 2, 3, 5]);
        let parsed = parse_opus_head(&head).unwrap();
        assert_eq!(parsed.channels, 6);
        assert_eq!(parsed.pre_skip, 312);
        assert_eq!(parsed.gain, -256);
        assert_eq!((parsed.streams, parsed.coupled_streams), (4, 2));
        assert_eq!(parsed.mapping, vec![0, 4, 1, 2, 3, 5]);
        assert!(parse_opus_head(b"OpusHead").is_err());
        assert!(parse_opus_head(&[0; 32]).is_err());
    }

    #[test]
    fn wma_and_theora_only_files_fail_with_named_errors() {
        let mut wma = ASF_HEADER_GUID.to_vec();
        wma.extend_from_slice(&[0; 64]);
        let error = decode_bytes(&wma, Some("wma")).unwrap_err();
        assert!(error.contains("WMA"), "{error}");
        // Theora identification packet alone in an Ogg page.
        let mut theora = vec![0x80];
        theora.extend_from_slice(b"theora");
        theora.extend_from_slice(&[0; 42]);
        let ogv = ogg_page(9, 0, 0x02, 0, &[&theora]);
        let error = decode_bytes(&ogv, Some("ogv")).unwrap_err();
        assert!(error.contains("no Vorbis/Opus audio track"), "{error}");
        // A renamed decodable file is not rejected by its extension alone:
        // the named error only replaces a real decode failure.
        let wav = wav_bytes(&[], &[0, 0, 1000, -1000]);
        assert!(decode_bytes(&wav, Some("wma")).is_ok());
    }

    #[test]
    fn encoded_wav16_decodes_back() {
        let audio = DecodedAudio {
            sample_rate: 44_100,
            channels: 2,
            samples: vec![0.0, 0.5, -0.5, 1.0],
            loop_start_frame: None,
            loop_end_frame: None,
        };
        let wav = encode_wav16(&audio).unwrap();
        let back = decode_bytes(&wav, Some("wav")).unwrap();
        assert_eq!((back.sample_rate, back.channels), (44_100, 2));
        assert_eq!(back.frames(), 2);
        assert!((back.samples[1] - 0.5).abs() < 0.001);
    }
}

