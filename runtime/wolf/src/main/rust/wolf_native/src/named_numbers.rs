//! MakerPlay native named save fields: one variable or string variable of
//! a named save file (the field form of Save/Load Control 221/222), kept
//! apart from the game's own save files. Record layout matches the Kotlin
//! `WolfNamedSaveFields` store.

use std::path::{Path, PathBuf};

const MAX_STRING_BYTES: usize = 64 * 1024;

/// Canonical save-file name both stores key on: `System.sav`,
/// `Data/Save/System.sav` and `Save/System.sav` are the same file.
pub fn normalize_name(name: &str) -> Result<String, String> {
    let mut cleaned = name
        .replace('\\', "/")
        .trim()
        .trim_start_matches('/')
        .to_string();
    if cleaned.len() >= 5 && cleaned[..5].eq_ignore_ascii_case("Data/") {
        cleaned = cleaned[5..].to_string();
    }
    cleaned = if cleaned.len() >= 5 && cleaned[..5].eq_ignore_ascii_case("Save/") {
        format!("Save/{}", &cleaned[5..])
    } else {
        format!("Save/{cleaned}")
    };
    if cleaned.len() > 100
        || cleaned.split('/').count() < 2
        || cleaned
            .split('/')
            .any(|s| s.is_empty() || s == "." || s == ".." || s.contains(':'))
    {
        return Err(format!("invalid named save path {name:?}"));
    }
    Ok(cleaned)
}

fn field_path(root: &Path, name: &str, field: i32, extension: &str) -> Result<PathBuf, String> {
    if field < 0 {
        return Err(format!("unsupported named save field {field}"));
    }
    let cleaned = normalize_name(name)?;
    let encoded = cleaned
        .bytes()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    Ok(root.join(encoded).join(format!("{field}.{extension}")))
}

fn read_record(path: &Path, limit: u64) -> Result<Option<Vec<u8>>, String> {
    use std::io::Read;
    let mut bytes = Vec::new();
    match std::fs::File::open(path).and_then(|file| file.take(limit).read_to_end(&mut bytes)) {
        Ok(_) => Ok(Some(bytes)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(format!("{}: {error}", path.display())),
    }
}

fn write_record(path: &Path, bytes: &[u8]) -> Result<(), String> {
    use std::io::Write;
    let parent = path.parent().ok_or("missing save parent")?;
    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    let temporary = path.with_extension("pending");
    let mut file = std::fs::File::create(&temporary).map_err(|e| e.to_string())?;
    file.write_all(bytes)
        .and_then(|_| file.sync_all())
        .map_err(|e| e.to_string())?;
    drop(file);
    std::fs::rename(&temporary, path).map_err(|e| e.to_string())
}

/// Stored value, or `None` when no record exists for this field.
pub fn read_or_none(root: &Path, name: &str, field: i32) -> Result<Option<i32>, String> {
    let path = field_path(root, name, field, "num")?;
    match read_record(&path, 9)? {
        None => Ok(None),
        Some(bytes) if bytes.len() == 8 && &bytes[..4] == b"WNF1" => {
            Ok(Some(i32::from_le_bytes(bytes[4..8].try_into().unwrap())))
        }
        Some(_) => Err(format!("invalid numeric save record {}", path.display())),
    }
}

pub fn read(root: &Path, name: &str, field: i32) -> Result<i32, String> {
    Ok(read_or_none(root, name, field)?.unwrap_or(0))
}

pub fn write(root: &Path, name: &str, field: i32, value: i32) -> Result<(), String> {
    let path = field_path(root, name, field, "num")?;
    let mut bytes = b"WNF1".to_vec();
    bytes.extend_from_slice(&value.to_le_bytes());
    write_record(&path, &bytes)
}

/// Stored string, or `None` when no record exists for this field.
pub fn read_string_or_none(root: &Path, name: &str, field: i32) -> Result<Option<String>, String> {
    let path = field_path(root, name, field, "str")?;
    match read_record(&path, (MAX_STRING_BYTES + 9) as u64)? {
        None => Ok(None),
        Some(bytes)
            if bytes.len() >= 8
                && bytes.len() <= MAX_STRING_BYTES + 8
                && &bytes[..4] == b"WNS1"
                && u32::from_le_bytes(bytes[4..8].try_into().unwrap()) as usize
                    == bytes.len() - 8 =>
        {
            Ok(Some(String::from_utf8_lossy(&bytes[8..]).into_owned()))
        }
        Some(_) => Err(format!("invalid string save record {}", path.display())),
    }
}

pub fn read_string(root: &Path, name: &str, field: i32) -> Result<String, String> {
    Ok(read_string_or_none(root, name, field)?.unwrap_or_default())
}

pub fn write_string(root: &Path, name: &str, field: i32, value: &str) -> Result<(), String> {
    if value.len() > MAX_STRING_BYTES {
        return Err("named save string is too long".into());
    }
    let path = field_path(root, name, field, "str")?;
    let mut bytes = b"WNS1".to_vec();
    bytes.extend_from_slice(&(value.len() as u32).to_le_bytes());
    bytes.extend_from_slice(value.as_bytes());
    write_record(&path, &bytes)
}

/// True when any field record exists for this save file.
pub fn exists(root: &Path, name: &str) -> bool {
    let Ok(cleaned) = normalize_name(name) else {
        return false;
    };
    let encoded = cleaned
        .bytes()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    std::fs::read_dir(root.join(encoded))
        .map(|mut entries| entries.next().is_some())
        .unwrap_or(false)
}

/// Drops every field record for this save file. A whole-slot save
/// rewrites the file, so field writes made against the previous
/// contents must not shadow the new snapshot.
pub fn clear(root: &Path, name: &str) {
    let Ok(cleaned) = normalize_name(name) else {
        return;
    };
    let encoded = cleaned
        .bytes()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    let _ = std::fs::remove_dir_all(root.join(encoded));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn records_survive_reopening_replace_independently_and_reject_corruption() {
        let root = std::env::temp_dir().join(format!("wolf-numeric-save-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        assert_eq!(read(&root, "Save/System.sav", 2_000_000).unwrap(), 0);
        write(&root, "Save/System.sav", 2_000_000, 42).unwrap();
        write(&root, "Save/System.sav", 2_000_001, -7).unwrap();
        write(&root, "Save/System.sav", 2_000_000, 99).unwrap();
        assert_eq!(read(&root, "Save/System.sav", 2_000_000).unwrap(), 99);
        assert_eq!(read(&root, "Save/System.sav", 2_000_001).unwrap(), -7);
        // CSelf and database field references round-trip as raw keys, and
        // the three spellings of the save folder are one file.
        write(&root, "Save/System.sav", 1_600_000, 1).unwrap();
        assert_eq!(read(&root, "System.sav", 1_600_000).unwrap(), 1);
        assert_eq!(read(&root, "Data/Save/System.sav", 2_000_000).unwrap(), 99);
        assert_eq!(read_or_none(&root, "Save/System.sav", 7).unwrap(), None);
        std::fs::write(
            field_path(&root, "Save/System.sav", 2_000_000, "num").unwrap(),
            b"bad",
        )
        .unwrap();
        assert!(read(&root, "Save/System.sav", 2_000_000).is_err());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn string_records_persist_and_normalize_names() {
        let root = std::env::temp_dir().join(format!("wolf-string-save-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        assert_eq!(
            read_string_or_none(&root, "Save/System.sav", 3_000_001).unwrap(),
            None
        );
        write_string(&root, "System.sav", 3_000_001, "主人公").unwrap();
        assert_eq!(
            read_string(&root, "Data/Save/System.sav", 3_000_001).unwrap(),
            "主人公"
        );
        assert_eq!(
            normalize_name("save\\System.sav").unwrap(),
            "Save/System.sav"
        );
        assert!(normalize_name("Save/../escape.sav").is_err());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn unsafe_paths_fail_before_writing() {
        for name in ["Save/../x", "/Save/../x", "Save//x", "Save/C:/x", ""] {
            assert!(
                field_path(Path::new("unused"), name, 0, "num").is_err(),
                "{name}"
            );
        }
    }
}
