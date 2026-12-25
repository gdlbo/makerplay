//! Rust PCM decoding for WOLF BGM/SE: Ogg/Vorbis, WAV (PCM/ADPCM), MP3,
//! FLAC, AAC/M4A and MIDI, loose or from `.wolf` archives.
//!
//! Everything decodes to interleaved float PCM up front (bounded by
//! [`MAX_SAMPLES`]); the mixer then only queues slices. Loop points come
//! from `LOOPSTART`/`LOOPLENGTH` tags (Vorbis comments, ID3, MP4), a WAV
//! `smpl` chunk, or MIDI loop markers, when the file carries them.
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use symphonia::core::{audio::SampleBuffer, codecs::DecoderOptions, errors::Error,
    formats::FormatOptions, io::MediaSourceStream, meta::Value, meta::MetadataOptions,
    probe::Hint};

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
    let mut header = [0u8; 16];
    let header_len = std::fs::File::open(path)
        .and_then(|mut file| file.read(&mut header))
        .map_err(|error| format!("audio {}: {error}", path.display()))?;
    if crate::midi::is_midi(&header[..header_len]) {
        let data = std::fs::read(path).map_err(|error| format!("audio {}: {error}", path.display()))?;
        return decode_bytes(&data, extension)
            .map_err(|error| format!("audio {}: {error}", path.display()));
    }
    let file = std::fs::File::open(path).map_err(|error| format!("audio {}: {error}", path.display()))?;
    let wav_loop = wav_smpl_loop_file(path);
    let mut hint = Hint::new();
    if let Some(extension) = extension { hint.with_extension(extension); }
    let mut audio = decode_stream(MediaSourceStream::new(Box::new(file), Default::default()), &hint)
        .map_err(|error| format!("audio {}: {error}", path.display()))?;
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
    )?;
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
    let mut format = symphonia::default::get_probe().format(hint, stream,
        &FormatOptions::default(), &MetadataOptions::default()).map_err(|error| error.to_string())?.format;
    let track = format.default_track().ok_or("audio has no default track")?;
    let id = track.id;
    let mut decoder = symphonia::default::get_codecs().make(&track.codec_params, &DecoderOptions::default())
        .map_err(|error| error.to_string())?;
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
        let decoded = match decoder.decode(&packet) {
            Ok(decoded) => decoded,
            Err(Error::DecodeError(_)) => {
                skipped += 1;
                if skipped > MAX_SKIPPED_PACKETS { return Err("audio is mostly corrupt packets".into()); }
                continue;
            }
            Err(Error::ResetRequired) => {
                decoder.reset();
                continue;
            }
            Err(error) => return Err(error.to_string()),
        };
        let rate = decoded.spec().rate;
        let channels = decoded.spec().channels.count() as u32;
        if rate == 0 || channels == 0 { return Err("invalid audio sample format".into()); }
        if output.sample_rate != 0 && (output.sample_rate != rate || output.channels != channels) {
            return Err("audio changes sample format midstream".into());
        }
        output.sample_rate = rate;
        output.channels = channels;
        let mut samples = SampleBuffer::<f32>::new(decoded.capacity() as u64, *decoded.spec());
        samples.copy_interleaved_ref(decoded);
        if output.samples.len().saturating_add(samples.len()) > MAX_SAMPLES {
            return Err("decoded audio exceeds 128 MiB limit".into());
        }
        output.samples.extend(samples.samples().iter().map(|sample| {
            if sample.is_finite() { sample.clamp(-1.0, 1.0) } else { 0.0 }
        }));
    }
    collect_loop_tags(&mut *format, &mut loop_tags);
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
}

