//! Password-capable ZIP/7z extraction for game import.
//!
//! The password is used in memory only and never stored. Entry paths are
//! validated against the destination root, symlinks are rejected, and total
//! entry count / uncompressed size are bounded so a hostile archive cannot
//! fill the device. ZIP entries are extracted by a bounded worker pool, each
//! worker with its own archive handle; 7z solid blocks decode sequentially
//! inside the decoder.

use std::fs;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use crate::codec::DecodeError;

const MAX_ENTRIES: u64 = 200_000;
const MAX_TOTAL_BYTES: u64 = 64 * 1024 * 1024 * 1024;
const MAX_ENTRY_BYTES: u64 = 16 * 1024 * 1024 * 1024;

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct ArchiveReport {
    pub files: u64,
    pub written_bytes: u64,
}

fn error(message: &'static str) -> DecodeError {
    DecodeError { message }
}

/// Joins an untrusted entry name onto `dest`, rejecting absolute paths,
/// drive prefixes and `..` escapes. Backslashes count as separators so
/// Windows-authored archives cannot smuggle traversal past the check.
fn safe_join(dest: &Path, entry_name: &str) -> Result<PathBuf, DecodeError> {
    let normalized = entry_name.replace('\\', "/");
    let mut result = dest.to_path_buf();
    let mut parts = 0usize;
    for component in Path::new(&normalized).components() {
        match component {
            Component::Normal(part) => {
                result.push(part);
                parts += 1;
            }
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(error("Archive entry path escapes the destination"));
            }
        }
    }
    if parts == 0 {
        return Err(error("Archive entry path is empty"));
    }
    Ok(result)
}

fn write_entry(
    destination: &Path,
    reader: &mut dyn Read,
    declared_size: u64,
    budget: &AtomicU64,
) -> Result<u64, DecodeError> {
    if declared_size > MAX_ENTRY_BYTES {
        return Err(error("Archive entry is too large"));
    }
    if let Some(parent) = destination.parent() {
        fs::create_dir_all(parent).map_err(|_| error("Unable to create output folder"))?;
    }
    let temporary = destination.with_extension("makerplay-tmp");
    let result = (|| -> Result<u64, DecodeError> {
        let mut output =
            fs::File::create(&temporary).map_err(|_| error("Unable to create output file"))?;
        let mut buffer = [0u8; 64 * 1024];
        let mut total = 0u64;
        loop {
            let read = reader
                .read(&mut buffer)
                .map_err(|_| error("Archive entry could not be read; wrong password?"))?;
            if read == 0 {
                break;
            }
            total += read as u64;
            if total > MAX_ENTRY_BYTES
                || budget.fetch_add(read as u64, Ordering::Relaxed) + read as u64 > MAX_TOTAL_BYTES
            {
                return Err(error("Archive expands beyond the size limit"));
            }
            output
                .write_all(&buffer[..read])
                .map_err(|_| error("Unable to write output file"))?;
        }
        Ok(total)
    })();
    match result {
        Ok(bytes) => {
            fs::rename(&temporary, destination)
                .map_err(|_| error("Unable to finalize output file"))?;
            Ok(bytes)
        }
        Err(err) => {
            let _ = fs::remove_file(&temporary);
            Err(err)
        }
    }
}

fn extract_zip(
    archive_path: &Path,
    dest: &Path,
    password: Option<&str>,
) -> Result<ArchiveReport, DecodeError> {
    let file = fs::File::open(archive_path).map_err(|_| error("Unable to open archive"))?;
    let archive = zip::ZipArchive::new(file).map_err(|_| error("Archive is not a valid ZIP"))?;
    let entry_count = archive.len() as u64;
    if entry_count > MAX_ENTRIES {
        return Err(error("Archive has too many entries"));
    }
    drop(archive);

    let workers = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(1)
        .clamp(1, 4);
    let next_index = Arc::new(AtomicU64::new(0));
    let files = Arc::new(AtomicU64::new(0));
    let budget = Arc::new(AtomicU64::new(0));
    let failure = Arc::new(Mutex::new(None::<DecodeError>));
    let password = password.map(|value| value.as_bytes().to_vec());

    std::thread::scope(|scope| {
        for _ in 0..workers {
            let (next_index, files, budget, failure, password) = (
                next_index.clone(),
                files.clone(),
                budget.clone(),
                failure.clone(),
                password.clone(),
            );
            scope.spawn(move || {
                let Ok(file) = fs::File::open(archive_path) else {
                    return;
                };
                let Ok(mut archive) = zip::ZipArchive::new(file) else {
                    return;
                };
                loop {
                    if failure.lock().map(|f| f.is_some()).unwrap_or(true) {
                        return;
                    }
                    let index = next_index.fetch_add(1, Ordering::Relaxed);
                    if index >= entry_count {
                        return;
                    }
                    let result = (|| -> Result<Option<u64>, DecodeError> {
                        let mut entry = match &password {
                            Some(password) => archive
                                .by_index_decrypt(index as usize, password)
                                .map_err(|_| error("Archive password is incorrect"))?,
                            None => archive
                                .by_index(index as usize)
                                .map_err(|_| error("Archive entry could not be read"))?,
                        };
                        let name = entry
                            .name()
                            .map_err(|_| error("Archive entry name could not be decoded"))?
                            .into_owned();
                        if entry.is_dir() {
                            let dir = safe_join(dest, &name)?;
                            fs::create_dir_all(&dir)
                                .map_err(|_| error("Unable to create output folder"))?;
                            return Ok(None);
                        }
                        if entry
                            .unix_mode()
                            .map(|mode| mode & 0o170000 == 0o120000)
                            .unwrap_or(false)
                        {
                            return Err(error("Archive contains a symbolic link"));
                        }
                        let destination = safe_join(dest, &name)?;
                        let size = entry.size();
                        write_entry(&destination, &mut entry, size, &budget).map(Some)
                    })();
                    match result {
                        Ok(Some(_)) => {
                            files.fetch_add(1, Ordering::Relaxed);
                        }
                        Ok(None) => {}
                        Err(err) => {
                            if let Ok(mut slot) = failure.lock() {
                                if slot.is_none() {
                                    *slot = Some(err);
                                }
                            }
                            return;
                        }
                    }
                }
            });
        }
    });

    if let Ok(slot) = failure.lock() {
        if let Some(err) = *slot {
            return Err(err);
        }
    }
    Ok(ArchiveReport {
        files: files.load(Ordering::Relaxed),
        written_bytes: budget.load(Ordering::Relaxed),
    })
}

fn extract_sevenz(
    archive_path: &Path,
    dest: &Path,
    password: Option<&str>,
) -> Result<ArchiveReport, DecodeError> {
    let file = fs::File::open(archive_path).map_err(|_| error("Unable to open archive"))?;
    let budget = AtomicU64::new(0);
    let mut files = 0u64;
    let mut entries = 0u64;
    let mut failure: Option<DecodeError> = None;
    let password = sevenz_rust2::Password::new(password.unwrap_or(""));
    let result = sevenz_rust2::decompress_with_extract_fn_and_password(
        file,
        dest,
        password,
        |entry, reader, destination| {
            entries += 1;
            if entries > MAX_ENTRIES {
                failure = Some(error("Archive has too many entries"));
                return Err(sevenz_rust2::Error::Other("too many entries".into()));
            }
            // The decoder already safe-joins the name; re-validate so this
            // module's guarantee does not depend on decoder internals.
            let checked = match safe_join(dest, &entry.name) {
                Ok(path) => path,
                Err(err) => {
                    failure = Some(err);
                    return Err(sevenz_rust2::Error::Other("unsafe entry path".into()));
                }
            };
            if checked != *destination {
                failure = Some(error("Archive entry path escapes the destination"));
                return Err(sevenz_rust2::Error::Other("unsafe entry path".into()));
            }
            if entry.is_directory {
                return fs::create_dir_all(destination)
                    .map(|_| true)
                    .map_err(|_| sevenz_rust2::Error::Other("unable to create folder".into()));
            }
            match write_entry(destination, reader, entry.size, &budget) {
                Ok(_) => {
                    files += 1;
                    Ok(true)
                }
                Err(err) => {
                    failure = Some(err);
                    Err(sevenz_rust2::Error::Other("entry extraction failed".into()))
                }
            }
        },
    );
    if let Some(err) = failure {
        return Err(err);
    }
    result.map_err(|_| error("Archive could not be extracted; wrong password?"))?;
    Ok(ArchiveReport {
        files,
        written_bytes: budget.load(Ordering::Relaxed),
    })
}

/// Extracts a ZIP or 7z archive (detected by magic, not extension) into
/// `dest`, which is created when missing. RAR is rejected explicitly.
pub fn extract_archive(
    archive_path: &Path,
    dest: &Path,
    password: Option<&str>,
) -> Result<ArchiveReport, DecodeError> {
    let mut head = [0u8; 8];
    let mut file = fs::File::open(archive_path).map_err(|_| error("Unable to open archive"))?;
    let read = file
        .read(&mut head)
        .map_err(|_| error("Unable to open archive"))?;
    drop(file);
    fs::create_dir_all(dest).map_err(|_| error("Unable to create output folder"))?;
    let password = password.filter(|value| !value.is_empty());
    if read >= 4 && &head[..2] == b"PK" {
        extract_zip(archive_path, dest, password)
    } else if read >= 6 && head[..6] == [0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c] {
        extract_sevenz(archive_path, dest, password)
    } else if read >= 7 && &head[..7] == b"Rar!\x1a\x07\x00" || read >= 8 && &head[..8] == b"Rar!\x1a\x07\x01\x00" {
        Err(error("RAR archives are not supported; use ZIP or 7z"))
    } else {
        Err(error("Unsupported archive format; use ZIP or 7z"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "makerplay-archive-{name}-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn write_zip(path: &Path, password: Option<&str>) {
        let mut writer = zip::ZipWriter::new(Cursor::new(Vec::new()));
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated);
        let options = match password {
            Some(password) => options.with_aes_encryption(zip::AesMode::Aes256, password),
            None => options,
        };
        writer.start_file("game/data/System.json", options).unwrap();
        writer.write_all(b"{\"gameTitle\":\"T\"}").unwrap();
        writer.start_file("game/img/Hero.png", options).unwrap();
        writer.write_all(&vec![9u8; 4096]).unwrap();
        let bytes = writer.finish().unwrap().into_inner();
        fs::write(path, bytes).unwrap();
    }

    #[test]
    fn safe_join_rejects_traversal() {
        let dest = Path::new("/tmp/out");
        assert!(safe_join(dest, "../evil").is_err());
        assert!(safe_join(dest, "a/../../evil").is_err());
        assert!(safe_join(dest, "..\\evil").is_err());
        assert!(safe_join(dest, "/etc/passwd").is_err());
        assert_eq!(
            safe_join(dest, "game/data/System.json").unwrap(),
            PathBuf::from("/tmp/out/game/data/System.json")
        );
    }

    #[test]
    fn extracts_plain_and_aes_zip() {
        let dir = temp_dir("zip");
        let plain = dir.join("plain.zip");
        write_zip(&plain, None);
        let out = dir.join("plain-out");
        let report = extract_archive(&plain, &out, None).unwrap();
        assert_eq!(report.files, 2);
        assert_eq!(
            fs::read(out.join("game/data/System.json")).unwrap(),
            b"{\"gameTitle\":\"T\"}"
        );

        let encrypted = dir.join("encrypted.zip");
        write_zip(&encrypted, Some("secret"));
        let out = dir.join("encrypted-out");
        assert!(extract_archive(&encrypted, &out, Some("wrong")).is_err());
        let report = extract_archive(&encrypted, &out, Some("secret")).unwrap();
        assert_eq!(report.files, 2);
        assert_eq!(fs::read(out.join("game/img/Hero.png")).unwrap().len(), 4096);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn extracts_encrypted_sevenz() {
        let dir = temp_dir("sevenz");
        let source = dir.join("source");
        fs::create_dir_all(source.join("data")).unwrap();
        fs::write(source.join("data/System.json"), b"{\"gameTitle\":\"S\"}").unwrap();
        let archive = dir.join("game.7z");
        sevenz_rust2::compress_to_path_encrypted(&source, &archive, "secret".into()).unwrap();
        let out = dir.join("out");
        assert!(extract_archive(&archive, &out, Some("wrong")).is_err());
        let report = extract_archive(&archive, &out, Some("secret")).unwrap();
        assert_eq!(report.files, 1);
        let found = fs::read(out.join("source/data/System.json"))
            .or_else(|_| fs::read(out.join("data/System.json")))
            .unwrap();
        assert_eq!(found, b"{\"gameTitle\":\"S\"}");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_rar_and_unknown_formats() {
        let dir = temp_dir("rar");
        let archive = dir.join("game.rar");
        fs::write(&archive, b"Rar!\x1a\x07\x01\x00rest").unwrap();
        let err = extract_archive(&archive, &dir.join("out"), None).unwrap_err();
        assert!(err.message.contains("RAR"));
        let _ = fs::remove_dir_all(&dir);
    }
}
