//! Read-only deployment file queries used by script probes.
use std::path::{Component, Path};

pub fn file_exists(root: &Path, name: &str) -> Result<bool, String> {
    Ok(resolve(root, name)?.is_some())
}

/// Reads a deployment file by game-relative name, resolving each path
/// component case-insensitively. `None` when absent or not a file.
pub fn read_file(root: &Path, name: &str) -> Option<Vec<u8>> {
    let path = resolve(root, name).ok()??;
    std::fs::read(path).ok()
}

/// Reads a map by stem: `Data/MapData/<name>.mps`, falling back to
/// `Data/BasicData/<name>.mps` for script-driven deployments whose
/// only map ships beside the databases.
pub fn read_map_file(root: &Path, name: &str) -> Option<Vec<u8>> {
    read_file(root, &format!("Data/MapData/{name}.mps"))
        .or_else(|| read_file(root, &format!("Data/BasicData/{name}.mps")))
}

/// Resolves a deployment-relative name to the path on disk, matching each
/// component case-insensitively. Deployments are authored on Windows:
/// `SysDataBase.dat` and `SysDatabase.dat` are the same file there, and a
/// case-sensitive filesystem must not split them.
pub fn resolve_path(root: &Path, name: &str) -> Option<std::path::PathBuf> {
    resolve(root, name).ok()?
}

/// Directory form of [`resolve_path`], for `BasicData`/`MapData` folders
/// whose case differs from the spelling the engine asks for.
pub fn resolve_dir(root: &Path, name: &str) -> Option<std::path::PathBuf> {
    let path = resolve_any(root, name).ok()??;
    path.is_dir().then_some(path)
}

/// The deployment's `Data` folder under whatever case it ships with.
/// Falls back to the canonical spelling when absent, so error paths and
/// write targets keep a stable name.
pub fn data_dir(root: &Path) -> std::path::PathBuf {
    resolve_dir(root, "Data").unwrap_or_else(|| root.join("Data"))
}


/// The folders `-basic` and `-basic2` name in launch `arguments`, in
/// the order they are tried (`-basic` first, wherever each appears).
/// A value may be quoted; an empty or missing value names nothing.
/// The Pro restart command (1000 subcommand 6, editor 3.340+) passes
/// these as its launch-argument string.
pub fn basic_folder_arguments(arguments: &str) -> Vec<String> {
    let mut words: Vec<String> = Vec::new();
    let mut word: Option<String> = None;
    let mut quoted = false;
    for c in arguments.chars() {
        match c {
            '"' => {
                quoted = !quoted;
                word.get_or_insert_default();
            }
            c if c.is_whitespace() && !quoted => {
                if let Some(done) = word.take() {
                    words.push(done);
                }
            }
            c => word.get_or_insert_default().push(c),
        }
    }
    if let Some(done) = word.take() {
        words.push(done);
    }
    ["-basic", "-basic2"]
        .into_iter()
        .filter_map(|flag| {
            let at = words.iter().position(|w| w.eq_ignore_ascii_case(flag))?;
            words.get(at + 1).filter(|value| !value.is_empty()).cloned()
        })
        .collect()
}

/// A `-basic` folder name is one path component under `Data/`: no
/// separators, drive prefix or parent steps, and not `BasicData`
/// itself (that is the fallback, not a switch).
fn valid_basic_folder(name: &str) -> bool {
    !name.is_empty()
        && !name.eq_ignore_ascii_case("BasicData")
        && !name.contains(['/', '\\', ':', '\0'])
        && name != "."
        && name != ".."
}

/// First candidate folder that exists under `Data/` and holds
/// something, as a directory or a same-name `.wolf` archive. `None`
/// keeps `BasicData`, as the original does when neither exists.
pub fn choose_basic_folder(root: &Path, candidates: &[String]) -> Option<String> {
    candidates.iter().find(|name| {
        if !valid_basic_folder(name) {
            return false;
        }
        if let Some(dir) = resolve_dir(root, &format!("Data/{name}")) {
            if std::fs::read_dir(&dir).is_ok_and(|mut entries| entries.next().is_some()) {
                return true;
            }
        }
        resolve_path(root, &format!("Data/{name}.wolf")).is_some()
    }).cloned()
}

/// `path` with its `BasicData` component swapped for the chosen
/// `-basic` folder; other paths (maps, pictures, saves) unchanged.
/// Handles both `Data/BasicData/...` and `BasicData/...` spellings.
pub fn remap_basic_path(path: &str, folder: Option<&str>) -> String {
    let Some(folder) = folder.filter(|name| valid_basic_folder(name)) else {
        return path.to_string();
    };
    let normalized = path.replace('\\', "/");
    let mut parts: Vec<&str> = normalized.split('/').collect();
    let index = if parts.first().is_some_and(|p| p.eq_ignore_ascii_case("Data"))
        && parts.get(1).is_some_and(|p| p.eq_ignore_ascii_case("BasicData"))
    {
        Some(1)
    } else if parts.first().is_some_and(|p| p.eq_ignore_ascii_case("BasicData")) {
        Some(0)
    } else {
        None
    };
    match index {
        Some(at) => {
            parts[at] = folder;
            parts.join("/")
        }
        None => path.to_string(),
    }
}

fn resolve(root: &Path, name: &str) -> Result<Option<std::path::PathBuf>, String> {
    let Some(path) = resolve_any(root, name)? else {
        return Ok(None);
    };
    match std::fs::metadata(&path) {
        Ok(metadata) => Ok(metadata.is_file().then_some(path)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(format!("file query {}: {error}", path.display())),
    }
}

fn resolve_any(root: &Path, name: &str) -> Result<Option<std::path::PathBuf>, String> {
    let normalized = name.replace('\\', "/");
    if normalized.is_empty() { return Ok(None); }
    if normalized.contains(':') || normalized.contains('\0') {
        return Err(format!("unsupported deployment file query {name:?}"));
    }
    let relative = Path::new(&normalized);
    if relative.components().any(|part| !matches!(part, Component::Normal(_) | Component::CurDir)) {
        return Err(format!("file query is not deployment-relative: {name:?}"));
    }
    let mut path = root.to_path_buf();
    for part in relative.components() {
        let Component::Normal(part) = part else { continue; };
        let direct = path.join(part);
        if direct.exists() { path = direct; continue; }
        let entries = match std::fs::read_dir(&path) {
            Ok(entries) => entries,
            Err(error) if matches!(error.kind(), std::io::ErrorKind::NotFound | std::io::ErrorKind::NotADirectory) => return Ok(None),
            Err(error) => return Err(format!("file query {}: {error}", path.display())),
        };
        let mut candidates = Vec::new();
        for entry in entries {
            let entry = entry.map_err(|error| format!("file query: {error}"))?;
            if entry.file_name().to_string_lossy().eq_ignore_ascii_case(&part.to_string_lossy()) {
                candidates.push(entry.path());
            }
        }
        candidates.sort();
        let Some(found) = candidates.into_iter().next() else { return Ok(None); };
        path = found;
    }
    Ok(Some(path))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn probes_existing_missing_and_case_variant_files_without_creating_them() {
        let root = std::env::temp_dir().join(format!("wolf-file-query-{}", std::process::id()));
        std::fs::create_dir_all(root.join("Data")).unwrap();
        std::fs::write(root.join("Data/Test.txt"), b"fixture").unwrap();
        assert!(file_exists(&root, "data\\test.TXT").unwrap());
        assert!(!file_exists(&root, "Data/missing.txt").unwrap());
        assert!(!file_exists(&root, "Data").unwrap());
        assert!(!file_exists(&root, "Data/Test.txt/child").unwrap());
        assert!(!root.join("Data/missing.txt").exists());
        assert_eq!(read_file(&root, "data\\test.TXT").unwrap(), b"fixture");
        assert!(read_file(&root, "Data/missing.txt").is_none());
        assert!(read_file(&root, "../outside").is_none());
        for name in ["../outside", "/absolute", "C:/absolute"] { assert!(file_exists(&root, name).is_err()); }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn basic_arguments_name_the_folders_in_try_order() {
        assert_eq!(
            basic_folder_arguments(r#"-basic2 "B Data" -x -basic A"#),
            ["A", "B Data"]
        );
        assert!(basic_folder_arguments(r#"-basic "" -basic2"#).is_empty());
        assert_eq!(basic_folder_arguments("-BASIC Alt"), ["Alt"]);
    }

    #[test]
    fn basic_folder_choice_falls_back_and_remaps_only_basic_data() {
        let root = std::env::temp_dir().join(format!("wolf-basic-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("Data/Alt")).unwrap();
        std::fs::write(root.join("Data/Alt/Game.dat"), b"fixture").unwrap();
        std::fs::create_dir_all(root.join("Data/Empty")).unwrap();
        let candidates = vec!["Missing".into(), "Empty".into(), "Alt".into()];
        assert_eq!(choose_basic_folder(&root, &candidates).as_deref(), Some("Alt"));
        assert_eq!(choose_basic_folder(&root, &["../Alt".into()]), None);
        assert_eq!(choose_basic_folder(&root, &["BasicData".into()]), None);
        assert_eq!(
            remap_basic_path("Data/BasicData/Game.dat", Some("Alt")),
            "Data/Alt/Game.dat"
        );
        assert_eq!(
            remap_basic_path("basicdata/icon001.png", Some("Alt")),
            "Alt/icon001.png"
        );
        assert_eq!(
            remap_basic_path("Data/MapData/Map001.mps", Some("Alt")),
            "Data/MapData/Map001.mps"
        );
        assert_eq!(
            remap_basic_path("Data/BasicData/Game.dat", None),
            "Data/BasicData/Game.dat"
        );
        std::fs::remove_dir_all(root).unwrap();
    }
}
