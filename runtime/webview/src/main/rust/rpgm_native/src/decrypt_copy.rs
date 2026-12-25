//! Parallel decrypt-copy of a game tree: encrypted MV/MZ assets are written
//! decrypted next to a plain copy of everything else. The source tree is only
//! ever read; originals are never modified or deleted.

use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};

use crate::codec::{DecodeError, HEADER, HEADER_SIZE, KEY_SIZE, XOR_LENGTH};

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct DecryptCopyReport {
    pub decrypted_files: u64,
    pub copied_files: u64,
    pub skipped_files: u64,
    pub written_bytes: u64,
}

/// Plain extension for an encrypted asset name, or `None` for plain files.
/// Covers MV (`rpgmvp`/`rpgmvo`/`rpgmvm`) and MZ (`png_`/`ogg_`/`m4a_`).
fn decrypted_name(file_name: &str) -> Option<String> {
    let (stem, ext) = file_name.rsplit_once('.')?;
    if stem.is_empty() {
        return None;
    }
    let plain = match ext.to_ascii_lowercase().as_str() {
        "rpgmvp" | "png_" => "png",
        "rpgmvo" | "ogg_" => "ogg",
        "rpgmvm" | "m4a_" => "m4a",
        _ => return None,
    };
    Some(format!("{stem}.{plain}"))
}

struct Job {
    source: PathBuf,
    destination: PathBuf,
    encrypted: bool,
}

fn collect_jobs(
    root: &Path,
    destination_root: &Path,
    jobs: &mut Vec<Job>,
    skipped: &mut u64,
) -> Result<(), DecodeError> {
    let mut stack = vec![(root.to_path_buf(), destination_root.to_path_buf(), 0usize)];
    while let Some((dir, dest_dir, depth)) = stack.pop() {
        if depth > 64 {
            return Err(DecodeError {
                message: "Game folder is nested too deeply",
            });
        }
        let entries = fs::read_dir(&dir).map_err(|_| DecodeError {
            message: "Unable to read game folder",
        })?;
        for entry in entries {
            let entry = entry.map_err(|_| DecodeError {
                message: "Unable to read game folder",
            })?;
            let file_type = entry.file_type().map_err(|_| DecodeError {
                message: "Unable to read game folder",
            })?;
            // Never follow links out of the game tree.
            if file_type.is_symlink() {
                *skipped += 1;
                continue;
            }
            let name = entry.file_name();
            if file_type.is_dir() {
                let child_dest = dest_dir.join(&name);
                fs::create_dir_all(&child_dest).map_err(|_| DecodeError {
                    message: "Unable to create output folder",
                })?;
                stack.push((entry.path(), child_dest, depth + 1));
            } else if file_type.is_file() {
                let name_str = name.to_string_lossy();
                match decrypted_name(&name_str) {
                    Some(plain) => jobs.push(Job {
                        source: entry.path(),
                        destination: dest_dir.join(plain),
                        encrypted: true,
                    }),
                    None => jobs.push(Job {
                        source: entry.path(),
                        destination: dest_dir.join(&name),
                        encrypted: false,
                    }),
                }
            } else {
                *skipped += 1;
            }
        }
    }
    Ok(())
}

fn run_job(job: &Job, key: &[u8; KEY_SIZE]) -> Result<(bool, u64), DecodeError> {
    // Write to a sibling temp file, then rename, so an interrupted copy never
    // leaves a truncated asset under its final name.
    let temporary = job.destination.with_extension("makerplay-tmp");
    let written = (|| -> Result<u64, DecodeError> {
        let mut output = fs::File::create(&temporary).map_err(|_| DecodeError {
            message: "Unable to create output file",
        })?;
        let mut input = fs::File::open(&job.source).map_err(|_| DecodeError {
            message: if job.encrypted {
                "Unable to read encrypted asset"
            } else {
                "Unable to read game file"
            },
        })?;
        if job.encrypted {
            // Only the first XOR_LENGTH payload bytes are encrypted, so a large
            // asset streams instead of loading whole into memory.
            let mut head = [0u8; HEADER_SIZE + XOR_LENGTH];
            input.read_exact(&mut head).map_err(|_| DecodeError {
                message: "Encrypted asset is truncated",
            })?;
            if head[..HEADER_SIZE] != HEADER {
                return Err(DecodeError {
                    message: "Encrypted asset header is invalid",
                });
            }
            for i in 0..XOR_LENGTH {
                head[HEADER_SIZE + i] ^= key[i];
            }
            output
                .write_all(&head[HEADER_SIZE..])
                .map_err(|_| DecodeError {
                    message: "Unable to write decrypted asset",
                })?;
            let rest = std::io::copy(&mut input, &mut output).map_err(|_| DecodeError {
                message: "Unable to write decrypted asset",
            })?;
            Ok(XOR_LENGTH as u64 + rest)
        } else {
            std::io::copy(&mut input, &mut output).map_err(|_| DecodeError {
                message: "Unable to write copied file",
            })
        }
    })();
    match written {
        Ok(bytes) => {
            fs::rename(&temporary, &job.destination).map_err(|_| DecodeError {
                message: "Unable to finalize output file",
            })?;
            Ok((job.encrypted, bytes))
        }
        Err(error) => {
            let _ = fs::remove_file(&temporary);
            Err(error)
        }
    }
}

/// Copies `root` into `destination_root`, decrypting MV/MZ assets on the way.
/// `destination_root` must not be inside `root`. Files are processed by a
/// bounded worker pool; the first error aborts the remaining work.
pub fn decrypt_copy_tree(
    root: &Path,
    destination_root: &Path,
    key: &[u8; KEY_SIZE],
) -> Result<DecryptCopyReport, DecodeError> {
    if !root.is_dir() {
        return Err(DecodeError {
            message: "Game root is not a directory",
        });
    }
    let canonical_root = root.canonicalize().map_err(|_| DecodeError {
        message: "Game root is not a directory",
    })?;
    // The destination may not exist yet, so compare lexically-normalized
    // absolute paths instead of relying on canonicalize alone.
    let absolute_dest = if destination_root.is_absolute() {
        destination_root.to_path_buf()
    } else {
        std::env::current_dir()
            .map(|cwd| cwd.join(destination_root))
            .unwrap_or_else(|_| destination_root.to_path_buf())
    };
    let mut normalized_dest = PathBuf::new();
    for component in absolute_dest.components() {
        match component {
            std::path::Component::ParentDir => {
                normalized_dest.pop();
            }
            std::path::Component::CurDir => {}
            other => normalized_dest.push(other.as_os_str()),
        }
    }
    if normalized_dest.starts_with(&canonical_root)
        || destination_root
            .canonicalize()
            .map(|dest| dest.starts_with(&canonical_root))
            .unwrap_or(false)
    {
        return Err(DecodeError {
            message: "Output folder must be outside the game folder",
        });
    }
    fs::create_dir_all(destination_root).map_err(|_| DecodeError {
        message: "Unable to create output folder",
    })?;

    let mut jobs = Vec::new();
    let mut skipped = 0u64;
    collect_jobs(root, destination_root, &mut jobs, &mut skipped)?;

    let workers = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(1)
        .clamp(1, 8);
    let (tx, rx) = mpsc::channel::<Job>();
    let rx = Arc::new(Mutex::new(rx));
    let decrypted = Arc::new(AtomicU64::new(0));
    let copied = Arc::new(AtomicU64::new(0));
    let written = Arc::new(AtomicU64::new(0));
    let failure = Arc::new(Mutex::new(None::<DecodeError>));

    std::thread::scope(|scope| {
        for _ in 0..workers {
            let (rx, decrypted, copied, written, failure) = (
                rx.clone(),
                decrypted.clone(),
                copied.clone(),
                written.clone(),
                failure.clone(),
            );
            scope.spawn(move || loop {
                let job = {
                    let Ok(guard) = rx.lock() else { break };
                    match guard.recv() {
                        Ok(job) => job,
                        Err(_) => break,
                    }
                };
                if failure.lock().map(|f| f.is_some()).unwrap_or(true) {
                    continue;
                }
                match run_job(&job, key) {
                    Ok((true, bytes)) => {
                        decrypted.fetch_add(1, Ordering::Relaxed);
                        written.fetch_add(bytes, Ordering::Relaxed);
                    }
                    Ok((false, bytes)) => {
                        copied.fetch_add(1, Ordering::Relaxed);
                        written.fetch_add(bytes, Ordering::Relaxed);
                    }
                    Err(error) => {
                        if let Ok(mut slot) = failure.lock() {
                            if slot.is_none() {
                                *slot = Some(error);
                            }
                        }
                    }
                }
            });
        }
        for job in jobs {
            if tx.send(job).is_err() {
                break;
            }
        }
        drop(tx);
    });

    if let Ok(slot) = failure.lock() {
        if let Some(error) = *slot {
            return Err(error);
        }
    }
    Ok(DecryptCopyReport {
        decrypted_files: decrypted.load(Ordering::Relaxed),
        copied_files: copied.load(Ordering::Relaxed),
        skipped_files: skipped,
        written_bytes: written.load(Ordering::Relaxed),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::codec::HEADER;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "makerplay-decrypt-copy-{name}-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn encrypted_asset(key: &[u8; KEY_SIZE], plain: &[u8]) -> Vec<u8> {
        let mut stored = HEADER.to_vec();
        for i in 0..16 {
            stored.push(plain[i] ^ key[i]);
        }
        stored.extend_from_slice(&plain[16..]);
        stored
    }

    #[test]
    fn decrypted_names_cover_mv_and_mz() {
        assert_eq!(decrypted_name("Hero.rpgmvp").as_deref(), Some("Hero.png"));
        assert_eq!(decrypted_name("Hero.PNG_").as_deref(), Some("Hero.png"));
        assert_eq!(decrypted_name("theme.rpgmvo").as_deref(), Some("theme.ogg"));
        assert_eq!(decrypted_name("theme.ogg_").as_deref(), Some("theme.ogg"));
        assert_eq!(decrypted_name("theme.rpgmvm").as_deref(), Some("theme.m4a"));
        assert_eq!(decrypted_name("theme.m4a_").as_deref(), Some("theme.m4a"));
        assert_eq!(decrypted_name("System.json"), None);
        assert_eq!(decrypted_name(".rpgmvp"), None);
    }

    #[test]
    fn copy_decrypts_assets_and_keeps_originals() {
        let root = temp_dir("src");
        let dest = temp_dir("dst");
        let key = [7u8; KEY_SIZE];
        let png: Vec<u8> = (0..64u8).collect();
        fs::create_dir_all(root.join("img")).unwrap();
        fs::write(root.join("img/Hero.rpgmvp"), encrypted_asset(&key, &png)).unwrap();
        fs::write(root.join("img/plain.txt"), b"hello").unwrap();

        let report = decrypt_copy_tree(&root, &dest, &key).unwrap();

        assert_eq!(report.decrypted_files, 1);
        assert_eq!(report.copied_files, 1);
        assert_eq!(fs::read(dest.join("img/Hero.png")).unwrap(), png);
        assert_eq!(fs::read(dest.join("img/plain.txt")).unwrap(), b"hello");
        // Original encrypted asset is untouched and no temp files remain.
        assert!(root.join("img/Hero.rpgmvp").is_file());
        assert!(!dest.join("img/Hero.rpgmvp").exists());
        let leftovers: Vec<_> = fs::read_dir(dest.join("img"))
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().ends_with("makerplay-tmp"))
            .collect();
        assert!(leftovers.is_empty());
        let _ = fs::remove_dir_all(&root);
        let _ = fs::remove_dir_all(&dest);
    }

    #[test]
    fn copy_streams_large_encrypted_asset() {
        let root = temp_dir("large-src");
        let dest = temp_dir("large-dst");
        let key = [3u8; KEY_SIZE];
        let plain: Vec<u8> = (0..(1024 * 1024 + 17)).map(|i| (i % 251) as u8).collect();
        fs::write(root.join("theme.ogg_"), encrypted_asset(&key, &plain)).unwrap();
        let report = decrypt_copy_tree(&root, &dest, &key).unwrap();
        assert_eq!(report.written_bytes, plain.len() as u64);
        assert_eq!(fs::read(dest.join("theme.ogg")).unwrap(), plain);
        let _ = fs::remove_dir_all(&root);
        let _ = fs::remove_dir_all(&dest);
    }

    #[test]
    fn copy_rejects_output_inside_source() {
        let root = temp_dir("inside");
        let key = [0u8; KEY_SIZE];
        assert!(decrypt_copy_tree(&root, &root.join("out"), &key).is_err());
        let _ = fs::remove_dir_all(&root);
    }
}
