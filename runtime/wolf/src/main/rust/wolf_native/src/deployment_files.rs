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
}
