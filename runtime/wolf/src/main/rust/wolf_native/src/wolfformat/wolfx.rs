//! `.wolfx` encrypted media files (Pro 3.50+).
//!
//! A wolfx file starts with the `WOLFX` magic. The payload sits at a
//! key-dependent offset and is XORed with a 256-byte blob derived from
//! the decryption key plus, optionally, the current value of one string
//! variable and one numeric variable named by indices in the header.
//! Games set keys with the ProFeature event command (opcode 1000,
//! subcommand 7); an empty key is always tried as a fallback.

use std::collections::HashMap;

pub const MAGIC: &[u8; 5] = b"WOLFX";

pub fn is_wolfx(data: &[u8]) -> bool {
    data.len() >= 20 && &data[..5] == MAGIC
}

fn static_blob(key: &[u8]) -> [u8; 64] {
    let mut blob = [0xAAu8; 64];
    let mut dynamic = 0xBEu8;
    for (i, &k) in key.iter().enumerate() {
        let slot = i % 64;
        blob[slot] = ((blob[slot] ^ k).wrapping_add(dynamic)).rotate_left(3);
        dynamic = k ^ 0xB3u8.wrapping_mul(dynamic);
    }
    for _ in 0..5 {
        for j in 0..64 {
            blob[j] = blob[(j + 13) % 64]
                .wrapping_add(blob[j] ^ blob[(j + 7) % 64])
                .rotate_right(7);
        }
    }
    for byte in &mut blob {
        if *byte == 0 {
            *byte = 1;
        }
    }
    blob
}

fn fnv1(data: &[u8]) -> u32 {
    let mut hash = 0x811C_9DC5u32;
    for &byte in data {
        hash = 0x0100_0193u32.wrapping_mul(hash ^ byte as u32);
    }
    hash
}

/// Decrypts a wolfx payload. `string_value`/`int_value` resolve the
/// variable indices stored in the header to their current values.
/// Returns `None` when the file is not wolfx, the key is wrong (the
/// embedded checksum does not match), or the file is truncated.
pub fn decrypt(
    data: &[u8],
    key: &str,
    string_value: &dyn Fn(i32) -> String,
    int_value: &dyn Fn(i32) -> i32,
) -> Option<Vec<u8>> {
    if !is_wolfx(data) {
        return None;
    }
    let blob_static = static_blob(key.as_bytes());
    let data_offset = 512 + blob_static[0] as usize + blob_static[1] as usize;
    if data.len() <= data_offset {
        return None;
    }
    let mut seed = fnv1(&blob_static)
        ^ u32::from_be_bytes([data[5], data[6], data[7], data[8]]);
    for &byte in &blob_static {
        seed ^= byte as u32;
    }
    let mut blob = [0u8; 256];
    for byte in &mut blob {
        seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        *byte = seed as u8;
    }
    let mut header = [0u8; 5];
    for i in 0..5 {
        header[i] = data[10 + i] ^ blob[i];
    }
    let string_index = u16::from_be_bytes([header[0], header[1]]) as i32;
    let string = if string_index < 10_000 {
        string_value(string_index)
    } else {
        String::new()
    };
    let string_hash = fnv1(string.as_bytes());
    let int_part = ((header[2] as u32) << 16) | ((header[3] as u32) << 8) | header[4] as u32;
    let int_index = (((string_hash & 0xFFFF_0000) >> 8) ^ (string_hash & 0xFFFF) ^ int_part) as i32;
    let int_value = if (0..1_000_000).contains(&int_index) {
        int_value(int_index)
    } else {
        0
    };
    let mod_val = [
        (int_index >> 16) as u8,
        (int_index >> 8) as u8,
        int_index as u8,
    ];
    let v = int_value as u32;
    let int_mod = if v == 0 {
        [0u8; 4]
    } else {
        ((v << 13) ^ 73_244_475u32.wrapping_mul(v)).to_be_bytes()
    };
    let string_bytes = string.as_bytes();
    for (i, byte) in blob.iter_mut().enumerate() {
        let string_byte = if string_bytes.is_empty() {
            0
        } else {
            string_bytes[i % string_bytes.len()]
        };
        *byte ^= header[i % 2] ^ string_byte ^ int_mod[i & 3] ^ mod_val[i % 3];
    }
    let plain_at = |index: usize| data[index] ^ blob[(index - 10) % 256];
    let last = data.len() - data_offset - 1;
    for i in 0..5 {
        if plain_at(data_offset + last * i / 4) != plain_at(15 + i) {
            return None;
        }
    }
    Some((data_offset..data.len()).map(plain_at).collect())
}

/// Keys registered by ProFeature subcommand 7. A path ending in `/`
/// covers every file under that folder; a file-specific key wins over
/// a folder key, and the empty key is the fallback.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct WolfxKeys {
    files: HashMap<String, String>,
    folders: HashMap<String, String>,
}

fn normalize(path: &str) -> String {
    let mut path = path.trim().replace('\\', "/");
    while let Some(rest) = path.strip_prefix('/') {
        path = rest.to_string();
    }
    if path.len() >= 5 && path[..5].eq_ignore_ascii_case("Data/") {
        path = path[5..].to_string();
    }
    path.to_ascii_lowercase()
}

impl WolfxKeys {
    pub fn set(&mut self, path: &str, key: &str) {
        let normalized = normalize(path);
        if let Some(folder) = normalized.strip_suffix('/') {
            self.folders.insert(folder.to_string(), key.to_string());
        } else {
            self.files.insert(normalized, key.to_string());
        }
    }

    pub fn clear(&mut self) {
        self.files.clear();
        self.folders.clear();
    }

    pub fn is_empty(&self) -> bool {
        self.files.is_empty() && self.folders.is_empty()
    }

    /// The key registered for `path`, or the empty fallback key.
    pub fn key_for(&self, path: &str) -> &str {
        let normalized = normalize(path);
        if let Some(key) = self.files.get(&normalized) {
            return key;
        }
        // The editor lets authors omit the `.wolfx` extension.
        if let Some(key) = self.files.get(normalized.trim_end_matches(".wolfx")) {
            return key;
        }
        let mut best: Option<(&String, &String)> = None;
        for (folder, key) in &self.folders {
            if normalized.starts_with(folder.as_str())
                && normalized.as_bytes().get(folder.len()) == Some(&b'/')
                && best.is_none_or(|(current, _)| folder.len() > current.len())
            {
                best = Some((folder, key));
            }
        }
        best.map(|(_, key)| key.as_str()).unwrap_or("")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encrypt(
        plain: &[u8],
        key: &str,
        string_index: u16,
        string: &str,
        int_index: i32,
        int_value: i32,
    ) -> Vec<u8> {
        let blob_static = static_blob(key.as_bytes());
        let data_offset = 512 + blob_static[0] as usize + blob_static[1] as usize;
        let mut data = vec![0u8; data_offset + plain.len()];
        data[..5].copy_from_slice(MAGIC);
        data[5..9].copy_from_slice(&[1, 2, 3, 4]);
        let mut seed = fnv1(&blob_static) ^ u32::from_be_bytes([1, 2, 3, 4]);
        for &byte in &blob_static {
            seed ^= byte as u32;
        }
        let mut blob = [0u8; 256];
        for byte in &mut blob {
            seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            *byte = seed as u8;
        }
        let string_hash = fnv1(string.as_bytes());
        let int_part =
            (int_index as u32) ^ ((string_hash & 0xFFFF_0000) >> 8) ^ (string_hash & 0xFFFF);
        let header = [
            (string_index >> 8) as u8,
            string_index as u8,
            (int_part >> 16) as u8,
            (int_part >> 8) as u8,
            int_part as u8,
        ];
        for i in 0..5 {
            data[10 + i] = header[i] ^ blob[i];
        }
        let mod_val = [
            (int_index >> 16) as u8,
            (int_index >> 8) as u8,
            int_index as u8,
        ];
        let v = int_value as u32;
        let int_mod = if v == 0 {
            [0u8; 4]
        } else {
            ((v << 13) ^ 73_244_475u32.wrapping_mul(v)).to_be_bytes()
        };
        for (i, byte) in blob.iter_mut().enumerate() {
            let string_byte = if string.is_empty() {
                0
            } else {
                string.as_bytes()[i % string.len()]
            };
            *byte ^= header[i % 2] ^ string_byte ^ int_mod[i & 3] ^ mod_val[i % 3];
        }
        let last = plain.len() - 1;
        for i in 0..5 {
            let sampled = plain[last * i / 4];
            data[15 + i] = sampled ^ blob[(5 + i) % 256];
        }
        for (i, &byte) in plain.iter().enumerate() {
            let index = data_offset + i;
            data[index] = byte ^ blob[(index - 10) % 256];
        }
        data
    }

    #[test]
    fn decrypts_a_wolfx_payload_with_key_and_variables() {
        let plain: Vec<u8> = (0..5000u32).map(|i| (i * 31 % 251) as u8).collect();
        let data = encrypt(&plain, "sample-key", 12, "sample-string", 345, 6789);
        let decrypted = decrypt(
            &data,
            "sample-key",
            &|index| if index == 12 { "sample-string".into() } else { String::new() },
            &|index| if index == 345 { 6789 } else { 0 },
        );
        assert_eq!(decrypted.as_deref(), Some(plain.as_slice()));
        // Wrong key and wrong variable value both fail the checksum.
        assert!(decrypt(&data, "other", &|_| "sample-string".into(), &|_| 6789).is_none());
        assert!(decrypt(&data, "sample-key", &|_| String::new(), &|_| 6789).is_none());
    }

    #[test]
    fn decrypts_with_the_empty_key() {
        let plain = b"sample payload bytes for the empty key".repeat(40);
        let data = encrypt(&plain, "", 10_000, "", 1_000_000, 0);
        let decrypted = decrypt(&data, "", &|_| String::new(), &|_| 0);
        assert_eq!(decrypted.as_deref(), Some(plain.as_slice()));
        assert!(!is_wolfx(b"PNG...."));
        assert!(decrypt(b"short", "", &|_| String::new(), &|_| 0).is_none());
    }

    #[test]
    fn file_keys_win_over_folder_keys() {
        let mut keys = WolfxKeys::default();
        assert_eq!(keys.key_for("Picture/sample.png.wolfx"), "");
        keys.set("Data/Picture/", "folder");
        keys.set("Data/Picture/sample.png", "file");
        assert_eq!(keys.key_for("Picture/sample.png.wolfx"), "file");
        assert_eq!(keys.key_for("picture/other.png.wolfx"), "folder");
        assert_eq!(keys.key_for("Sound/sample.ogg.wolfx"), "");
        keys.clear();
        assert!(keys.is_empty());
    }
}
