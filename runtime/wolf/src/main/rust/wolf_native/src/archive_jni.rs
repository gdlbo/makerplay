//! JNI exports for `WolfArchiveNative` (deployment `.wolf` archives,
//! audio decoding) and `WolfTheoraNative` (OGV video sessions).

use std::collections::HashMap;
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JByteArray, JObject, JString};
use jni::sys::{jbyteArray, jstring};
use jni::JNIEnv;

use crate::wolfformat::archive::DeploymentArchives;

type Cache = Mutex<HashMap<(String, Vec<u8>), Arc<DeploymentArchives>>>;

fn cache() -> &'static Cache {
    static CACHE: OnceLock<Cache> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Opened archives are cached per deployment so picture/file reads do not
/// reparse every archive table; `nativeClose` evicts the entry.
fn deployment(root: &str, key: &[u8]) -> Result<Arc<DeploymentArchives>, String> {
    let cache_key = (root.to_string(), key.to_vec());
    if let Some(opened) = cache().lock().unwrap().get(&cache_key) {
        return Ok(Arc::clone(opened));
    }
    let custom_key = if key.is_empty() { None } else { Some(key) };
    let opened = Arc::new(DeploymentArchives::open(Path::new(root), custom_key)?);
    let mut guard = cache().lock().unwrap();
    if guard.len() >= 4 && !guard.contains_key(&cache_key) {
        if let Some(oldest) = guard.keys().next().cloned() {
            guard.remove(&oldest);
        }
    }
    guard.insert(cache_key, Arc::clone(&opened));
    Ok(opened)
}

fn jstring_to_string(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value).map(|s| s.into()).unwrap_or_default()
}

fn jbyte_array_to_vec(env: &JNIEnv, value: &JByteArray) -> Vec<u8> {
    env.convert_byte_array(value).unwrap_or_default()
}

fn to_jstring(env: &JNIEnv, value: Option<String>) -> jstring {
    match value {
        Some(text) => env
            .new_string(text)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

fn to_jbyte_array(env: &JNIEnv, value: Option<Vec<u8>>) -> jbyteArray {
    match value {
        Some(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|array| array.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeListPaths<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    root: JString<'local>,
    key: JByteArray<'local>,
) -> jstring {
    let root = jstring_to_string(&mut env, &root);
    let key = jbyte_array_to_vec(&env, &key);
    let paths = deployment(&root, &key).ok().map(|opened| {
        opened
            .list_paths()
            .into_iter()
            .filter(|path| !path.contains('\n'))
            .collect::<Vec<_>>()
            .join("\n")
    });
    to_jstring(&env, paths)
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeSummaries<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    root: JString<'local>,
    key: JByteArray<'local>,
) -> jstring {
    let root = jstring_to_string(&mut env, &root);
    let key = jbyte_array_to_vec(&env, &key);
    let summaries = match deployment(&root, &key) {
        Ok(opened) => opened.summaries().join("\n"),
        Err(error) => error,
    };
    to_jstring(&env, Some(summaries))
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeRead<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    root: JString<'local>,
    key: JByteArray<'local>,
    path: JString<'local>,
) -> jbyteArray {
    let root = jstring_to_string(&mut env, &root);
    let key = jbyte_array_to_vec(&env, &key);
    let path = jstring_to_string(&mut env, &path);
    let bytes = deployment(&root, &key)
        .and_then(|opened| opened.read(&path))
        .ok();
    to_jbyte_array(&env, bytes)
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeClose<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    root: JString<'local>,
    key: JByteArray<'local>,
) {
    let root = jstring_to_string(&mut env, &root);
    let key = jbyte_array_to_vec(&env, &key);
    cache().lock().unwrap().remove(&(root, key));
}

/// Renders a Standard MIDI File with the built-in synth to 16-bit WAV bytes
/// for the Kotlin `MediaPlayer` path, which cannot play raw MIDI from memory.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeRenderMidiWav<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    data: JByteArray<'local>,
) -> jbyteArray {
    let bytes = env.convert_byte_array(&data).unwrap_or_default();
    let wav = crate::midi::render_midi(&bytes)
        .ok()
        .filter(|(_, _, samples)| samples.len() <= crate::audio::MAX_SAMPLES)
        .and_then(|(rate, channels, samples)| {
            crate::audio::encode_wav16(&crate::audio::DecodedAudio {
                sample_rate: rate,
                channels,
                samples,
                loop_start_frame: None,
                loop_end_frame: None,
            })
        });
    to_jbyte_array(&env, wav)
}

/// Decodes audio bytes with the Rust decoders (Ogg/Vorbis, Ogg/Opus, MP3,
/// FLAC, AAC, AIFF, MIDI, and an OGV's audio track) to 16-bit WAV bytes
/// for the Kotlin `MediaPlayer` path, which has no AIFF decoder and
/// cannot play an OGV's sound track on its own. Null when undecodable
/// (WMA included); the caller logs and degrades.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeDecodeAudioWav<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    data: JByteArray<'local>,
    extension: JString<'local>,
) -> jbyteArray {
    let bytes = env.convert_byte_array(&data).unwrap_or_default();
    let extension = jstring_to_string(&mut env, &extension);
    let extension = if extension.is_empty() {
        None
    } else {
        Some(extension.as_str())
    };
    let wav = crate::audio::decode_bytes(&bytes, extension)
        .ok()
        .and_then(|audio| crate::audio::encode_wav16(&audio));
    to_jbyte_array(&env, wav)
}

/// File form of `nativeDecodeAudioWav`, so a loose OGV is decoded without
/// first reading the whole video into a Java byte array.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfArchiveNative_nativeDecodeAudioFileWav<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> jbyteArray {
    let path = jstring_to_string(&mut env, &path);
    let wav = crate::audio::decode_file(Path::new(&path))
        .ok()
        .and_then(|audio| crate::audio::encode_wav16(&audio));
    to_jbyte_array(&env, wav)
}

/// Open Theora video sessions for `WolfTheoraNative`, by handle. Only
/// one video picture plays at a time, but a replaced show may close
/// after its successor opened, so sessions are keyed, not a singleton.
fn theora_sessions() -> &'static Mutex<HashMap<i64, crate::theora_video::TheoraVideo>> {
    static SESSIONS: OnceLock<Mutex<HashMap<i64, crate::theora_video::TheoraVideo>>> =
        OnceLock::new();
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn theora_insert(video: crate::theora_video::TheoraVideo) -> i64 {
    use std::sync::atomic::{AtomicI64, Ordering};
    static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    theora_sessions().lock().unwrap().insert(handle, video);
    handle
}

/// Opens OGV bytes from an archive entry; 0 when there is no decodable
/// Theora stream (the caller then falls back to the audio track alone).
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfTheoraNative_nativeOpenBytes<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    data: JByteArray<'local>,
) -> i64 {
    let bytes = env.convert_byte_array(&data).unwrap_or_default();
    crate::theora_video::TheoraVideo::open_bytes(bytes)
        .map(theora_insert)
        .unwrap_or(0)
}

/// File form of `nativeOpenBytes`, streaming a loose OGV from disk.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfTheoraNative_nativeOpenFile<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
) -> i64 {
    let path = jstring_to_string(&mut env, &path);
    crate::theora_video::TheoraVideo::open_file(Path::new(&path))
        .map(theora_insert)
        .unwrap_or(0)
}

/// Fills `out` with width, height, fps numerator, fps denominator,
/// duration ms (-1 when unknown) and frame duration ms.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfTheoraNative_nativeInfo<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: i64,
    out: jni::objects::JLongArray<'local>,
) -> bool {
    let sessions = theora_sessions().lock().unwrap();
    let Some(video) = sessions.get(&handle) else {
        return false;
    };
    let info = [
        i64::from(video.width()),
        i64::from(video.height()),
        i64::from(video.fps_numerator()),
        i64::from(video.fps_denominator()),
        video.duration_ms().unwrap_or(-1),
        video.frame_duration_ms(),
    ];
    env.set_long_array_region(&out, 0, &info).is_ok()
}

/// Decodes the next frame as packed RGBA into `buffer` (sized
/// width*height*4 by the caller) and returns its presentation time in
/// milliseconds, -1 at the end of the stream (buffer keeps the last
/// frame), or -2 on a decode error.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfTheoraNative_nativeNextFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: i64,
    buffer: JByteArray<'local>,
) -> i64 {
    let mut sessions = theora_sessions().lock().unwrap();
    let Some(video) = sessions.get_mut(&handle) else {
        return -2;
    };
    match video.next_frame() {
        Ok(Some(frame)) => {
            let rgba = video.rgba();
            // jbyte is i8; the byte layout is the same.
            let bytes =
                unsafe { std::slice::from_raw_parts(rgba.as_ptr().cast::<i8>(), rgba.len()) };
            if env.set_byte_array_region(&buffer, 0, bytes).is_err() {
                return -2;
            }
            frame.pts_ms
        }
        Ok(None) => -1,
        Err(_) => -2,
    }
}

/// Seeks so the next frame is the one due at `ms`; false on error.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfTheoraNative_nativeSeek<
    'local,
>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: i64,
    ms: i64,
) -> bool {
    let mut sessions = theora_sessions().lock().unwrap();
    sessions
        .get_mut(&handle)
        .is_some_and(|video| video.seek_ms(ms).is_ok())
}

/// Closes a session opened by `nativeOpenBytes`/`nativeOpenFile`.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_wolf_WolfTheoraNative_nativeClose<
    'local,
>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: i64,
) {
    theora_sessions().lock().unwrap().remove(&handle);
}
