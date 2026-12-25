use std::fmt::Write as _;

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::refs::Reference as _;
use jni::strings::JNIString;
use jni::sys::{jbyteArray, jobjectArray};
use jni::{jni_sig, jni_str, Env, EnvUnowned, JValue};

use crate::async_pool::{decode_asset_async, read_file_async};
use crate::codec::{decode_asset, list_files_recursive, read_file_fully, KEY_SIZE};

const KEY_ERROR: &str = "RPG Maker encryption key must contain exactly 32 hexadecimal characters";

fn throw_illegal_argument(env: &mut Env, message: &str) {
    let _ = env.throw_new(
        jni_str!("java/lang/IllegalArgumentException"),
        JNIString::new(message),
    );
}

fn hex_nibble(byte: u8) -> Result<u8, &'static str> {
    match byte {
        b'0'..=b'9' => Ok(byte - b'0'),
        b'a'..=b'f' => Ok(byte - b'a' + 10),
        b'A'..=b'F' => Ok(byte - b'A' + 10),
        _ => Err(KEY_ERROR),
    }
}

/// Decodes the RPG Maker key from its hex form.
///
/// Operates on bytes rather than `&str` slices: indexing a `str` by byte offset would
/// panic on a multi-byte character, and a panic on this path aborts the process.
fn parse_hex_key(hex: &str) -> Result<[u8; KEY_SIZE], &'static str> {
    let bytes = hex.as_bytes();
    if bytes.len() != KEY_SIZE * 2 {
        return Err(KEY_ERROR);
    }
    let mut key = [0u8; KEY_SIZE];
    for (slot, pair) in key.iter_mut().zip(bytes.chunks_exact(2)) {
        *slot = (hex_nibble(pair[0])? << 4) | hex_nibble(pair[1])?;
    }
    Ok(key)
}

fn invoke_callback_success(env: &mut Env, callback: &JObject, bytes: &[u8]) {
    if let Ok(array) = env.byte_array_from_slice(bytes) {
        let _ = env.call_method(
            callback,
            jni_str!("onSuccess"),
            jni_sig!("([B)V"),
            &[JValue::Object(&array)],
        );
    }
}

fn invoke_callback_error(env: &mut Env, callback: &JObject, message: &str) {
    if let Ok(jmsg) = env.new_string(message) {
        let _ = env.call_method(
            callback,
            jni_str!("onError"),
            jni_sig!("(Ljava/lang/String;)V"),
            &[JValue::Object(&jmsg)],
        );
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeDecodeAsset<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    hex_key: JString<'local>,
    stored_bytes: JByteArray<'local>,
) -> jbyteArray {
    env.with_env(|env| -> jni::errors::Result<jbyteArray> {
        let hex: String = match hex_key.try_to_string(env) {
            Ok(s) => s,
            Err(_) => {
                throw_illegal_argument(env, "Encrypted asset key is null");
                return Ok(std::ptr::null_mut());
            }
        };
        let key = match parse_hex_key(&hex) {
            Ok(k) => k,
            Err(msg) => {
                throw_illegal_argument(env, msg);
                return Ok(std::ptr::null_mut());
            }
        };
        // Single copy in, single copy out: the stored buffer is decoded in place and only
        // the plaintext (header-offset) view is written into the new Java array.
        let stored = match env.convert_byte_array(&stored_bytes) {
            Ok(v) => v,
            Err(_) => {
                throw_illegal_argument(env, "Encrypted asset is null");
                return Ok(std::ptr::null_mut());
            }
        };
        Ok(match decode_asset(&key, stored) {
            Ok(plain) => match env.byte_array_from_slice(plain.as_slice()) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            Err(err) => {
                throw_illegal_argument(env, err.message);
                std::ptr::null_mut()
            }
        })
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeReadFile<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jbyteArray {
    env.with_env(|env| -> jni::errors::Result<jbyteArray> {
        let path: String = match path.try_to_string(env) {
            Ok(s) => s,
            Err(_) => {
                throw_illegal_argument(env, "Path is empty");
                return Ok(std::ptr::null_mut());
            }
        };
        Ok(match read_file_fully(&path) {
            Ok(bytes) => match env.byte_array_from_slice(&bytes) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            Err(err) => {
                throw_illegal_argument(env, err.message);
                std::ptr::null_mut()
            }
        })
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeListFiles<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
) -> jobjectArray {
    env.with_env(|env| -> jni::errors::Result<jobjectArray> {
        let root: String = match root_path.try_to_string(env) {
            Ok(s) => s,
            Err(_) => {
                throw_illegal_argument(env, "Path is empty");
                return Ok(std::ptr::null_mut());
            }
        };
        let entries = match list_files_recursive(&root) {
            Ok(v) => v,
            Err(err) => {
                throw_illegal_argument(env, err.message);
                return Ok(std::ptr::null_mut());
            }
        };
        let string_class = match env.find_class(jni_str!("java/lang/String")) {
            Ok(c) => c,
            Err(_) => return Ok(std::ptr::null_mut()),
        };
        let array =
            match env.new_object_array(entries.len() as i32, &string_class, JObject::null()) {
                Ok(a) => a,
                Err(_) => return Ok(std::ptr::null_mut()),
            };
        // One reusable row buffer: `format!` would allocate a fresh String per entry.
        let mut row = String::with_capacity(96);
        for (i, entry) in entries.iter().enumerate() {
            row.clear();
            row.push_str(&entry.relative_path);
            let _ = write!(row, "\u{0001}{}\u{0001}{}", entry.size, entry.last_modified_millis);
            let Ok(jstr) = env.new_string(&row) else {
                return Ok(std::ptr::null_mut());
            };
            if array.set_element(env, i, &jstr).is_err() {
                return Ok(std::ptr::null_mut());
            }
        }
        Ok(array.into_raw())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeReadFileAsync<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    callback: JObject<'local>,
) {
    env.with_env(|env| -> jni::errors::Result<()> {
        if callback.is_null() {
            throw_illegal_argument(env, "callback is null");
            return Ok(());
        }
        let path: String = match path.try_to_string(env) {
            Ok(s) => s,
            Err(_) => {
                throw_illegal_argument(env, "Path is empty");
                return Ok(());
            }
        };
        let Ok(jvm) = env.get_java_vm() else {
            throw_illegal_argument(env, "Unable to get JavaVM");
            return Ok(());
        };
        let Ok(global) = env.new_global_ref(&callback) else {
            throw_illegal_argument(env, "Unable to retain callback");
            return Ok(());
        };
        read_file_async(path, move |result| {
            // Pool workers are long-lived: a permanent attachment stays in place across
            // jobs and is detached when the worker thread exits.
            let _ = jvm.attach_current_thread(|env| -> jni::errors::Result<()> {
                match result {
                    Ok(bytes) => invoke_callback_success(env, &global, &bytes),
                    Err(err) => invoke_callback_error(env, &global, err.message),
                }
                Ok(())
            });
        });
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeDecodeAssetAsync<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    hex_key: JString<'local>,
    stored_bytes: JByteArray<'local>,
    callback: JObject<'local>,
) {
    env.with_env(|env| -> jni::errors::Result<()> {
        if callback.is_null() {
            throw_illegal_argument(env, "callback is null");
            return Ok(());
        }
        let hex: String = match hex_key.try_to_string(env) {
            Ok(s) => s,
            Err(_) => {
                throw_illegal_argument(env, "Encrypted asset key is null");
                return Ok(());
            }
        };
        let key = match parse_hex_key(&hex) {
            Ok(k) => k,
            Err(msg) => {
                throw_illegal_argument(env, msg);
                return Ok(());
            }
        };
        let stored = match env.convert_byte_array(&stored_bytes) {
            Ok(v) => v,
            Err(_) => {
                throw_illegal_argument(env, "Encrypted asset is null");
                return Ok(());
            }
        };
        let Ok(jvm) = env.get_java_vm() else {
            throw_illegal_argument(env, "Unable to get JavaVM");
            return Ok(());
        };
        let Ok(global) = env.new_global_ref(&callback) else {
            throw_illegal_argument(env, "Unable to retain callback");
            return Ok(());
        };
        decode_asset_async(key, stored, move |result| {
            // Pool workers are long-lived: a permanent attachment stays in place across
            // jobs and is detached when the worker thread exits.
            let _ = jvm.attach_current_thread(|env| -> jni::errors::Result<()> {
                match result {
                    Ok(plain) => invoke_callback_success(env, &global, plain.as_slice()),
                    Err(err) => invoke_callback_error(env, &global, err.message),
                }
                Ok(())
            });
        });
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hex_key_parses_case_insensitively() {
        assert_eq!(
            parse_hex_key("00112233445566778899aabbccddeeff").unwrap(),
            [0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff]
        );
        assert_eq!(parse_hex_key("FFEEDDCCBBAA99887766554433221100").unwrap()[0], 0xff);
    }

    #[test]
    fn hex_key_rejects_bad_input_without_panicking() {
        for bad in [
            "",
            "00",
            "00112233445566778899aabbccddee",
            "00112233445566778899aabbccddeeg",
            "+0112233445566778899aabbccddeeff",
        ] {
            assert_eq!(parse_hex_key(bad).unwrap_err(), KEY_ERROR);
        }
        // 32 bytes of multi-byte characters: byte-slicing this panicked on a char boundary
        // (and `panic = "abort"` would turn that into a process abort instead of an error).
        let multibyte = format!("{}ab", "\u{20ac}".repeat(10));
        assert_eq!(multibyte.len(), KEY_SIZE * 2);
        assert_eq!(parse_hex_key(&multibyte).unwrap_err(), KEY_ERROR);
        let two_byte = "é".repeat(KEY_SIZE);
        assert_eq!(two_byte.len(), KEY_SIZE * 2);
        assert_eq!(parse_hex_key(&two_byte).unwrap_err(), KEY_ERROR);
    }
}


#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeDownscaleRgba<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pixels: JByteArray<'local>,
    src_w: jni::sys::jint,
    src_h: jni::sys::jint,
    dst_w: jni::sys::jint,
    dst_h: jni::sys::jint,
) -> jbyteArray {
    env.with_env(|env| -> jni::errors::Result<jbyteArray> {
        let dims = [src_w, src_h, dst_w, dst_h];
        if dims.iter().any(|&dim| dim <= 0) {
            throw_illegal_argument(env, "dimensions must be positive");
            return Ok(std::ptr::null_mut());
        }
        let src = match env.convert_byte_array(&pixels) {
            Ok(v) => v,
            Err(_) => {
                throw_illegal_argument(env, "pixels are null");
                return Ok(std::ptr::null_mut());
            }
        };
        Ok(match crate::downscale::downscale_rgba(
            &src,
            src_w as u32,
            src_h as u32,
            dst_w as u32,
            dst_h as u32,
        ) {
            Ok(dst) => match env.byte_array_from_slice(&dst) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            Err(err) => {
                throw_illegal_argument(env, err.0);
                std::ptr::null_mut()
            }
        })
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

fn string_result(
    env: &mut Env,
    result: Result<String, &'static str>,
) -> jni::sys::jstring {
    match result {
        Ok(value) => match env.new_string(&value) {
            Ok(text) => text.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        Err(message) => {
            throw_illegal_argument(env, message);
            std::ptr::null_mut()
        }
    }
}

/// Extracts a ZIP/7z archive (password may be empty) into a destination
/// folder. Returns `files:writtenBytes`.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeExtractArchive<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    destination_path: JString<'local>,
    password: JString<'local>,
) -> jni::sys::jstring {
    env.with_env(|env| -> jni::errors::Result<jni::sys::jstring> {
        let archive = archive_path.try_to_string(env).unwrap_or_default();
        let destination = destination_path.try_to_string(env).unwrap_or_default();
        let password = password.try_to_string(env).unwrap_or_default();
        let result = crate::archive::extract_archive(
            std::path::Path::new(&archive),
            std::path::Path::new(&destination),
            Some(password.as_str()),
        )
        .map(|report| format!("{}:{}", report.files, report.written_bytes))
        .map_err(|err| err.message);
        Ok(string_result(env, result))
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Copies a game tree with MV/MZ assets decrypted; originals are untouched.
/// Returns `decrypted:copied:skipped:writtenBytes`.
#[no_mangle]
pub extern "system" fn Java_io_github_gdlbo_makerplay_runtime_webview_nativebridge_RpgmNative_nativeDecryptCopyTree<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    destination_path: JString<'local>,
    hex_key: JString<'local>,
) -> jni::sys::jstring {
    env.with_env(|env| -> jni::errors::Result<jni::sys::jstring> {
        let root = root_path.try_to_string(env).unwrap_or_default();
        let destination = destination_path.try_to_string(env).unwrap_or_default();
        let hex = hex_key.try_to_string(env).unwrap_or_default();
        let result = parse_hex_key(&hex).and_then(|key| {
            crate::decrypt_copy::decrypt_copy_tree(
                std::path::Path::new(&root),
                std::path::Path::new(&destination),
                &key,
            )
            .map(|report| {
                format!(
                    "{}:{}:{}:{}",
                    report.decrypted_files,
                    report.copied_files,
                    report.skipped_files,
                    report.written_bytes
                )
            })
            .map_err(|err| err.message)
        });
        Ok(string_result(env, result))
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
