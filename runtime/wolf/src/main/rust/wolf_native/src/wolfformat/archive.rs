//! Reader for WOLF `.wolf` archives (DxLib DXArchive containers).
//!
//! Supported families: legacy DX3-DX6 (WOLF 1.x-2.20), classic DX8
//! (2.225-3.30, default and custom key strings), modern DX8 (3.31/3.50),
//! ChaCha2, and Pro archives whose key material comes from a sibling key
//! archive. Entries may be stored, LZ-pressed, Huffman coded, or partially
//! Huffman coded (only the head/tail edges), and the DX8 table block itself
//! may be Huffman+LZ compressed. Archive opening and entry extraction run
//! in parallel across archives/entries; a single entry decodes on one
//! thread because press/Huffman streams are sequential.
//!
//! Format behaviour follows the public descriptions in UberWolf and
//! wolftools (both MIT); the code here is an independent implementation.

use std::collections::HashSet;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::Arc;

use super::archive_crypt::{
    dx8_key, is_modern_crypt_version, is_pro_key_archive_name, legacy_key,
    pro_mode_from_key_archive, Cipher, ModernOuter, ProMode,
};
use super::dxpress::{decode_huffman, decode_lz, inspect_huffman};

const DIRECTORY_ATTRIBUTE: u64 = 0x10;
const NO_KEY: u32 = 0x1;
const NO_HEAD_PRESS: u32 = 0x2;
const MAX_KEY_STRING: usize = 63;
const MAX_FILE_KEY_STRING: usize = 2040;

const KEY_WOLF_225: &[u8] = b"WLFRPrO!p(;s5((8P@((UFWlu$#5(=";
const KEY_WOLF_300: &[u8] = &[
    0x0f, 0x53, 0xe1, 0x3e, 0x8e, 0xb5, 0x41, 0x91, 0x52, 0x16, 0x55, 0xae, 0x34, 0xc9, 0x8f, 0x79,
    0x59, 0x2f, 0x59, 0x6b, 0x95, 0x19, 0x9b, 0x1b, 0x35, 0x9a, 0x2f, 0xde, 0xc9, 0x7c, 0x12, 0x96,
    0xc3, 0x14, 0xb5, 0x0f, 0x53, 0xe1, 0x3e, 0x8e,
];
const KEY_WOLF_314: &[u8] = &[
    0x31, 0xf9, 0x01, 0x36, 0xa3, 0xe3, 0x8d, 0x3c, 0x7b, 0xc3, 0x7d, 0x25, 0xad, 0x63, 0x28, 0x19,
    0x1b, 0xf7, 0x8e, 0x6c, 0xc4, 0xe5, 0xe2, 0x76, 0x82, 0xea, 0x4f, 0xed, 0x61, 0xda, 0xe0, 0x44,
    0x5b, 0xb6, 0x46, 0x3b, 0x06, 0xd5, 0xce, 0xb6, 0x78, 0x58, 0xd0, 0x7c, 0x82,
];
const KEY_WOLF_331: &[u8] = &[
    0xca, 0x08, 0x4c, 0x5d, 0x17, 0x0d, 0xda, 0xa1, 0xd7, 0x27, 0xc8, 0x41, 0x54, 0x38, 0x82, 0x32,
    0x54, 0xb7, 0xf9, 0x46, 0x8e, 0x13, 0x6b, 0xca, 0xd0, 0x5c, 0x95, 0x95, 0xe2, 0xdc, 0x03, 0x53,
    0x60, 0x9b, 0x4a, 0x38, 0x17, 0xf3, 0x69, 0x59, 0xa4, 0xc7, 0x9a, 0x43, 0x63, 0xe6, 0x54, 0xaf,
    0xdb, 0xbb, 0x43, 0x58,
];
const KEY_WOLF_350: &[u8] = &[
    0xd2, 0x84, 0xce, 0x28, 0xce, 0x88, 0x82, 0xe4, 0x2a, 0x18, 0x2e, 0x4c, 0x06, 0xb4, 0xea, 0x84,
    0x06, 0xb8, 0xc6, 0x88, 0x5a, 0xa0, 0x9e, 0x7c, 0x56, 0x40, 0xba, 0x34, 0x52, 0xcc, 0xc6, 0x7c,
    0x2e, 0x14, 0x12, 0x68, 0xfe, 0x5c, 0x76, 0x94, 0x86, 0x78, 0x8e, 0x4c, 0xbe, 0x88, 0x66, 0x9c,
    0x1e, 0xe0, 0x8e, 0x6c,
];
const CHACHA_KEY: [u8; 32] = [
    0xc9, 0x82, 0xf8, 0xb4, 0x2c, 0x93, 0x9e, 0x83, 0x0e, 0xbc, 0xbc, 0x92, 0x68, 0x8d, 0x59, 0xa1,
    0x4a, 0x9e, 0x7f, 0xb0, 0xac, 0xaf, 0x1d, 0x8f, 0x8e, 0xb8, 0x3b, 0x9e, 0xe8, 0x89, 0xd9, 0xad,
];
const CHACHA_NONCE: [u8; 12] = [
    0xff, 0xbc, 0x2d, 0xab, 0x9d, 0x8b, 0x0f, 0xb4, 0xbb, 0x9a, 0x69, 0x85,
];
const LEGACY_KEYS: [(&str, [u8; 12]); 4] = [
    (
        // The 1.x default key string, repeated to 12 bytes like the
        // later keys repeat their Game.dat encryption key.
        "WOLF RPG 1.x",
        [
            0x3d, 0x47, 0x52, 0x55, 0x36, 0x2b, 0x34, 0x66, 0x3d, 0x47, 0x52, 0x55,
        ],
    ),
    (
        "WOLF RPG 2.01",
        [
            0x0f, 0x53, 0xe1, 0x3e, 0x04, 0x37, 0x12, 0x17, 0x60, 0x0f, 0x53, 0xe1,
        ],
    ),
    (
        "WOLF RPG 2.10",
        [
            0x4c, 0xd9, 0x2a, 0xb7, 0x28, 0x9b, 0xac, 0x07, 0x3e, 0x77, 0xec, 0x4c,
        ],
    ),
    (
        "WOLF RPG 2.20",
        [
            0x38, 0x50, 0x40, 0x28, 0x72, 0x4f, 0x21, 0x70, 0x3b, 0x73, 0x35, 0x38,
        ],
    ),
];

#[derive(Debug, Clone, Copy)]
pub struct ArchiveLimits {
    pub max_entry_bytes: u64,
    pub max_entries: usize,
    pub max_table_bytes: usize,
}

impl Default for ArchiveLimits {
    fn default() -> Self {
        Self {
            max_entry_bytes: 512 * 1024 * 1024,
            max_entries: 500_000,
            max_table_bytes: 256 * 1024 * 1024,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct ArchiveOptions {
    /// Custom key string (for example `Game.dat`'s encryption key). Tried
    /// for classic DX8 archives and 12-byte legacy keys.
    pub custom_key: Option<Vec<u8>>,
    /// Explicit Pro key archive; deployment scans discover it automatically.
    pub pro_key_archive: Option<PathBuf>,
    pub limits: ArchiveLimits,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArchiveEntryInfo {
    pub path: String,
    pub size: u64,
    pub compressed: bool,
}

#[derive(Clone)]
struct Entry {
    path: String,
    size: u64,
    data_address: u64,
    press_size: Option<u64>,
    huff_size: Option<u64>,
    cipher: Cipher,
}

struct Opened {
    path: PathBuf,
    version: u16,
    crypt_version: u16,
    mode_label: String,
    entries: Vec<Entry>,
    modern: Option<ModernOuter>,
    data_start: u64,
    tables_start: u64,
    huffman_encode_kb: u8,
    legacy_stream_position: bool,
    limits: ArchiveLimits,
}

/// An opened `.wolf` archive. Cheap to clone for parallel extraction.
#[derive(Clone)]
pub struct WolfArchive {
    inner: Arc<Opened>,
}

fn read_range(path: &Path, position: u64, size: usize) -> Result<Vec<u8>, String> {
    let mut file = File::open(path).map_err(|error| format!("{}: {error}", path.display()))?;
    file.seek(SeekFrom::Start(position))
        .map_err(|error| format!("{}: {error}", path.display()))?;
    let mut data = vec![0u8; size];
    file.read_exact(&mut data)
        .map_err(|error| format!("{}: {error}", path.display()))?;
    Ok(data)
}

fn u16_at(data: &[u8], offset: usize) -> u16 {
    u16::from_le_bytes(data[offset..offset + 2].try_into().unwrap())
}

fn u32_at(data: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes(data[offset..offset + 4].try_into().unwrap())
}

fn u64_at(data: &[u8], offset: usize) -> u64 {
    u64::from_le_bytes(data[offset..offset + 8].try_into().unwrap())
}

fn optional_u64(data: &[u8], offset: usize) -> Option<u64> {
    match u64_at(data, offset) {
        u64::MAX => None,
        value => Some(value),
    }
}

fn optional_u32(data: &[u8], offset: usize) -> Option<u64> {
    match u32_at(data, offset) {
        u32::MAX => None,
        value => Some(u64::from(value)),
    }
}

fn decode_name_bytes(bytes: &[u8], code_page: u32) -> Result<String, String> {
    match code_page {
        0 | 932 => {
            let (text, _, had_errors) = encoding_rs::SHIFT_JIS.decode(bytes);
            if had_errors {
                return Err("archive file name is not valid Shift-JIS".into());
            }
            Ok(text.into_owned())
        }
        1252 => Ok(encoding_rs::WINDOWS_1252.decode(bytes).0.into_owned()),
        65001 => String::from_utf8(bytes.to_vec())
            .map_err(|_| "archive file name is not valid UTF-8".to_string()),
        other => Err(format!("unsupported archive filename code page {other}")),
    }
}

fn name_record(name_table: &[u8], address: u64) -> Result<(Vec<u8>, Vec<u8>), String> {
    let address = usize::try_from(address).map_err(|_| "invalid name address")?;
    let packs = usize::from(
        name_table
            .get(address..address + 2)
            .map(|bytes| u16::from_le_bytes(bytes.try_into().unwrap()))
            .ok_or("invalid name address")?,
    );
    let upper_start = address + 4;
    let upper_limit = (upper_start + packs * 4).min(name_table.len());
    let upper_end = name_table[upper_start..upper_limit]
        .iter()
        .position(|&byte| byte == 0)
        .map(|index| upper_start + index)
        .ok_or("archive key name is not terminated")?;
    let original_start = upper_start + packs * 4;
    let original_limit = (original_start + packs * 4).min(name_table.len());
    if original_start > name_table.len() {
        return Err("invalid name address".into());
    }
    let original_end = name_table[original_start..original_limit]
        .iter()
        .position(|&byte| byte == 0)
        .map(|index| original_start + index)
        .ok_or("archive file name is not terminated")?;
    Ok((
        name_table[upper_start..upper_end].to_vec(),
        name_table[original_start..original_end].to_vec(),
    ))
}

fn safe_name(name: &str) -> Result<(), String> {
    if name.is_empty()
        || name == "."
        || name == ".."
        || name.contains('/')
        || name.contains('\\')
        || name.contains('\0')
    {
        return Err(format!("unsafe file name in archive: {name:?}"));
    }
    Ok(())
}

struct Tables {
    name: Vec<u8>,
    file: Vec<u8>,
    directory: Vec<u8>,
}

struct FileHead {
    name_address: u64,
    attributes: u64,
    data_address: u64,
    data_size: u64,
    press_size: Option<u64>,
    huff_size: Option<u64>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum TableLayout {
    /// DX8: 72-byte file heads, 32-byte directories, Huffman allowed.
    Dx8,
    /// DX6: 64-byte file heads, 32-byte directories, press only.
    Dx6,
    /// DX3-DX5: 44-byte file heads, 16-byte directories, press only.
    Dx5,
}

impl TableLayout {
    fn file_head_size(self) -> usize {
        match self {
            TableLayout::Dx8 => 72,
            TableLayout::Dx6 => 64,
            TableLayout::Dx5 => 44,
        }
    }

    fn directory_size(self) -> usize {
        match self {
            TableLayout::Dx5 => 16,
            _ => 32,
        }
    }

    fn file_head(self, table: &[u8], offset: u64) -> Result<FileHead, String> {
        let offset = usize::try_from(offset).map_err(|_| "invalid file header address")?;
        let bytes = table
            .get(offset..offset + self.file_head_size())
            .ok_or("file header is outside the archive tables")?;
        Ok(match self {
            TableLayout::Dx8 => FileHead {
                name_address: u64_at(bytes, 0),
                attributes: u64_at(bytes, 8),
                data_address: u64_at(bytes, 40),
                data_size: u64_at(bytes, 48),
                press_size: optional_u64(bytes, 56),
                huff_size: optional_u64(bytes, 64),
            },
            TableLayout::Dx6 => FileHead {
                name_address: u64_at(bytes, 0),
                attributes: u64_at(bytes, 8),
                data_address: u64_at(bytes, 40),
                data_size: u64_at(bytes, 48),
                press_size: optional_u64(bytes, 56),
                huff_size: None,
            },
            TableLayout::Dx5 => FileHead {
                name_address: u64::from(u32_at(bytes, 0)),
                attributes: u64::from(u32_at(bytes, 4)),
                data_address: u64::from(u32_at(bytes, 32)),
                data_size: u64::from(u32_at(bytes, 36)),
                press_size: optional_u32(bytes, 40),
                huff_size: None,
            },
        })
    }

    /// Returns (parent directory address, file count, file head address).
    fn directory(self, table: &[u8], offset: u64) -> Result<(Option<u64>, u64, u64), String> {
        let offset = usize::try_from(offset).map_err(|_| "invalid directory address")?;
        let bytes = table
            .get(offset..offset + self.directory_size())
            .ok_or("directory header is outside the archive tables")?;
        Ok(match self {
            TableLayout::Dx5 => (
                optional_u32(bytes, 4),
                u64::from(u32_at(bytes, 8)),
                u64::from(u32_at(bytes, 12)),
            ),
            _ => (optional_u64(bytes, 8), u64_at(bytes, 16), u64_at(bytes, 24)),
        })
    }
}

/// How entry ciphers are derived once the tables decode.
enum EntryCipher {
    /// One cipher for every entry (modern, ChaCha, legacy, clear).
    Shared(Cipher),
    /// Classic DX8: per-file key from the key string and normalized names.
    ClassicKeyString(Vec<u8>),
}

fn collect_entries(
    tables: &Tables,
    layout: TableLayout,
    code_page: u32,
    entry_cipher: &EntryCipher,
    limits: &ArchiveLimits,
) -> Result<Vec<Entry>, String> {
    fn visit(
        tables: &Tables,
        layout: TableLayout,
        code_page: u32,
        entry_cipher: &EntryCipher,
        limits: &ArchiveLimits,
        directory_offset: u64,
        prefix: &str,
        ancestors: &[Vec<u8>],
        depth: usize,
        visited: &mut HashSet<u64>,
        entries: &mut Vec<Entry>,
    ) -> Result<(), String> {
        if depth > 64 {
            return Err("archive directory tree is too deep".into());
        }
        if !visited.insert(directory_offset) {
            return Err("archive directory tree contains a cycle".into());
        }
        let (parent, file_count, file_head_address) =
            layout.directory(&tables.directory, directory_offset)?;
        if directory_offset == 0 && parent.is_some() {
            return Err("archive root directory is invalid".into());
        }
        if file_count > (tables.file.len() / layout.file_head_size()) as u64 {
            return Err("archive directory has an invalid file count".into());
        }
        for index in 0..file_count {
            let head_offset = file_head_address
                .checked_add(index * layout.file_head_size() as u64)
                .ok_or("file header address overflow")?;
            let head = layout.file_head(&tables.file, head_offset)?;
            let (normalized, original) = name_record(&tables.name, head.name_address)?;
            let name = decode_name_bytes(&original, code_page)?;
            safe_name(&name)?;
            if head.attributes & DIRECTORY_ATTRIBUTE != 0 {
                let mut next_ancestors = ancestors.to_vec();
                next_ancestors.push(normalized);
                visit(
                    tables,
                    layout,
                    code_page,
                    entry_cipher,
                    limits,
                    head.data_address,
                    &format!("{prefix}{name}/"),
                    &next_ancestors,
                    depth + 1,
                    visited,
                    entries,
                )?;
            } else {
                if entries.len() >= limits.max_entries {
                    return Err("archive has too many entries".into());
                }
                if head.data_size > limits.max_entry_bytes {
                    return Err(format!("archive entry {name:?} exceeds the size limit"));
                }
                let cipher = match entry_cipher {
                    EntryCipher::Shared(cipher) => cipher.clone(),
                    EntryCipher::ClassicKeyString(key_string) => {
                        let mut parts: Vec<u8> = Vec::new();
                        parts.extend_from_slice(key_string);
                        parts.extend_from_slice(&normalized);
                        for ancestor in ancestors.iter().rev() {
                            parts.extend_from_slice(ancestor);
                        }
                        parts.truncate(MAX_FILE_KEY_STRING);
                        Cipher::Xor7(dx8_key(&parts))
                    }
                };
                entries.push(Entry {
                    path: format!("{prefix}{name}"),
                    size: head.data_size,
                    data_address: head.data_address,
                    press_size: head.press_size,
                    huff_size: head.huff_size,
                    cipher,
                });
            }
        }
        Ok(())
    }

    let mut entries = Vec::new();
    let mut visited = HashSet::new();
    visit(
        tables,
        layout,
        code_page,
        entry_cipher,
        limits,
        0,
        "",
        &[],
        0,
        &mut visited,
        &mut entries,
    )?;
    Ok(entries)
}

enum Candidate {
    Clear,
    Classic {
        label: String,
        key_string: Vec<u8>,
    },
    Modern {
        label: String,
        mode_key: Vec<u8>,
        pro_key: Option<[u8; 4]>,
    },
    ChaCha {
        label: String,
        key: [u8; 32],
        nonce: [u8; 12],
    },
}

impl WolfArchive {
    pub fn open(path: &Path, options: &ArchiveOptions) -> Result<Self, String> {
        let file_len = std::fs::metadata(path)
            .map_err(|error| format!("{}: {error}", path.display()))?
            .len();
        if file_len < 28 {
            return Err(format!("{}: archive is too small", path.display()));
        }
        let prefix = read_range(path, 0, (file_len.min(64)) as usize)?;
        if prefix.len() >= 4 && &prefix[..2] == b"DX" && u16_at(&prefix, 2) == 8 {
            return Self::open_dx8(path, file_len, &prefix, options);
        }
        if let Some(archive) = Self::open_legacy(path, file_len, &prefix, options)? {
            return Ok(archive);
        }
        let name = path
            .file_name()
            .map(|value| value.to_string_lossy().into_owned())
            .unwrap_or_default();
        if is_pro_key_archive_name(&name) {
            return Err(format!(
                "{}: this is a WOLF Pro key archive, not a game-data archive",
                path.display()
            ));
        }
        Err(format!(
            "{}: unsupported archive format or encryption key",
            path.display()
        ))
    }

    fn pro_mode(options: &ArchiveOptions) -> Result<Option<ProMode>, String> {
        match &options.pro_key_archive {
            Some(key_path) => {
                let bytes = std::fs::read(key_path)
                    .map_err(|error| format!("{}: {error}", key_path.display()))?;
                Ok(Some(pro_mode_from_key_archive(&bytes)?))
            }
            None => Ok(None),
        }
    }

    fn open_dx8(
        path: &Path,
        file_len: u64,
        prefix: &[u8],
        options: &ArchiveOptions,
    ) -> Result<Self, String> {
        if prefix.len() < 64 {
            return Err(format!("{}: DX8 header is truncated", path.display()));
        }
        let mut header: [u8; 64] = prefix[..64].try_into().unwrap();
        let flags = u32_at(&header, 44);
        let crypt_version = (flags >> 16) as u16;
        let no_key = flags & NO_KEY != 0;
        let no_head_press = flags & NO_HEAD_PRESS != 0;
        if is_modern_crypt_version(crypt_version) {
            super::archive_crypt::crypt_modern_header(&mut header, crypt_version);
        }
        let head_size = u32_at(&header, 4) as usize;
        let data_start = u64_at(&header, 8);
        let name_table_start = u64_at(&header, 16);
        let file_table_start = u64_at(&header, 24);
        let directory_table_start = u64_at(&header, 32);
        let code_page = u32_at(&header, 40);
        let huffman_encode_kb = header[48];
        let password: Vec<u8> = header[49..64].to_vec();
        if data_start != 64
            || name_table_start < 64
            || name_table_start > file_len
            || file_table_start < 4
            || file_table_start > directory_table_start
            || directory_table_start > head_size as u64
            || head_size > options.limits.max_table_bytes
            || (no_head_press && name_table_start + head_size as u64 > file_len)
        {
            return Err(format!(
                "{}: DX8 header addresses are invalid",
                path.display()
            ));
        }
        // Validate the code page before trying candidate keys.
        decode_name_bytes(b"", code_page)?;

        let pro_mode = Self::pro_mode(options)?;
        let mut candidates: Vec<Candidate> = Vec::new();
        if no_key {
            candidates.push(Candidate::Clear);
        } else {
            match crypt_version {
                0 => {
                    if let Some(custom) = &options.custom_key {
                        if !custom.is_empty() {
                            candidates.push(Candidate::Classic {
                                label: "custom key".into(),
                                key_string: custom.clone(),
                            });
                        }
                    }
                    candidates.push(Candidate::Classic {
                        label: "WOLF RPG 2.225-2.296".into(),
                        key_string: KEY_WOLF_225.to_vec(),
                    });
                    candidates.push(Candidate::Classic {
                        label: "DXArchive default".into(),
                        key_string: b"DXLIBARC".to_vec(),
                    });
                }
                0x012c => candidates.push(Candidate::Classic {
                    label: "WOLF RPG 3.00-3.139".into(),
                    key_string: KEY_WOLF_300.to_vec(),
                }),
                0x013a => candidates.push(Candidate::Classic {
                    label: "WOLF RPG 3.14-3.30".into(),
                    key_string: KEY_WOLF_314.to_vec(),
                }),
                0x014b => candidates.push(Candidate::Modern {
                    label: "WOLF RPG 3.31-3.49".into(),
                    mode_key: KEY_WOLF_331.to_vec(),
                    pro_key: None,
                }),
                0x015e => candidates.push(Candidate::Modern {
                    label: "WOLF RPG 3.50+".into(),
                    mode_key: KEY_WOLF_350.to_vec(),
                    pro_key: None,
                }),
                0x0064 => candidates.push(Candidate::ChaCha {
                    label: "WOLF RPG ChaCha2".into(),
                    key: CHACHA_KEY,
                    nonce: CHACHA_NONCE,
                }),
                0x00c8 => match &pro_mode {
                    Some(ProMode::ChaCha { key, nonce }) => candidates.push(Candidate::ChaCha {
                        label: "WOLF RPG Pro ChaCha2".into(),
                        key: *key,
                        nonce: *nonce,
                    }),
                    _ => {
                        return Err(format!(
                            "{}: Pro ChaCha2 archive needs its key archive beside it",
                            path.display()
                        ))
                    }
                },
                1000 => {
                    if let Some(ProMode::Dx8Key(key)) = &pro_mode {
                        candidates.push(Candidate::Classic {
                            label: "WOLF RPG Pro".into(),
                            key_string: key.clone(),
                        });
                    }
                    if let Some(custom) = &options.custom_key {
                        if !custom.is_empty() {
                            candidates.push(Candidate::Classic {
                                label: "custom key".into(),
                                key_string: custom.clone(),
                            });
                        }
                    }
                    if candidates.is_empty() {
                        return Err(format!(
                            "{}: Pro archive needs its key archive beside it",
                            path.display()
                        ));
                    }
                }
                1010 | 1020 => match &pro_mode {
                    Some(ProMode::Modern { key, pro_key }) => candidates.push(Candidate::Modern {
                        label: "WOLF RPG Pro 3.x".into(),
                        mode_key: key.clone(),
                        pro_key: Some(*pro_key),
                    }),
                    _ => {
                        return Err(format!(
                            "{}: Pro archive needs its key archive beside it",
                            path.display()
                        ))
                    }
                },
                other => {
                    return Err(format!(
                        "{}: unsupported WOLF crypt version {other}; \
                         a game-specific key may be required",
                        path.display()
                    ))
                }
            }
            // A custom key can also protect archives whose crypt version
            // names a standard family.
            if matches!(crypt_version, 0x012c | 0x013a) {
                if let Some(custom) = &options.custom_key {
                    if !custom.is_empty() {
                        candidates.push(Candidate::Classic {
                            label: "custom key".into(),
                            key_string: custom.clone(),
                        });
                    }
                }
            }
        }

        let stored_size = if no_head_press {
            head_size as u64
        } else {
            file_len - name_table_start
        };
        if stored_size == 0 || stored_size > options.limits.max_table_bytes as u64 * 2 {
            return Err(format!(
                "{}: DX8 table storage size is invalid",
                path.display()
            ));
        }
        let stored = read_range(path, name_table_start, stored_size as usize)?;

        let mut last_error = String::new();
        for candidate in candidates {
            match Self::try_dx8_candidate(
                path,
                file_len,
                crypt_version,
                no_head_press,
                head_size,
                name_table_start,
                file_table_start as usize,
                directory_table_start as usize,
                code_page,
                huffman_encode_kb,
                &password,
                &stored,
                candidate,
                options,
            ) {
                Ok(archive) => return Ok(archive),
                Err(error) => last_error = error,
            }
        }
        Err(format!(
            "{}: archive key or table format is not supported ({last_error})",
            path.display()
        ))
    }

    #[allow(clippy::too_many_arguments)]
    fn try_dx8_candidate(
        path: &Path,
        file_len: u64,
        crypt_version: u16,
        no_head_press: bool,
        head_size: usize,
        name_table_start: u64,
        file_table_start: usize,
        directory_table_start: usize,
        code_page: u32,
        huffman_encode_kb: u8,
        password: &[u8],
        stored: &[u8],
        candidate: Candidate,
        options: &ArchiveOptions,
    ) -> Result<Self, String> {
        let (label, table_cipher, entry_cipher, modern) = match &candidate {
            Candidate::Clear => (
                "clear DX8".to_string(),
                Cipher::Clear,
                EntryCipher::Shared(Cipher::Clear),
                None,
            ),
            Candidate::Classic { label, key_string } => {
                let truncated = &key_string[..key_string.len().min(MAX_KEY_STRING)];
                (
                    label.clone(),
                    Cipher::Xor7(dx8_key(truncated)),
                    EntryCipher::ClassicKeyString(key_string.clone()),
                    None,
                )
            }
            Candidate::Modern {
                label,
                mode_key,
                pro_key,
            } => {
                let (outer, inner) = ModernOuter::new(
                    crypt_version,
                    password,
                    mode_key,
                    *pro_key,
                    file_len,
                    name_table_start,
                )?;
                let cipher = Cipher::wolf(inner, crypt_version);
                (
                    label.clone(),
                    cipher.clone(),
                    EntryCipher::Shared(cipher),
                    Some(outer),
                )
            }
            Candidate::ChaCha { label, key, nonce } => {
                let cipher = Cipher::ChaCha20 {
                    key: *key,
                    nonce: *nonce,
                };
                (
                    label.clone(),
                    cipher.clone(),
                    EntryCipher::Shared(cipher),
                    None,
                )
            }
        };
        let mut decrypted = stored.to_vec();
        if let Some(outer) = &modern {
            outer.apply(&mut decrypted, name_table_start);
        }
        table_cipher.apply(&mut decrypted, 0);
        let tables_bytes = if no_head_press {
            decrypted
        } else {
            let huffman = inspect_huffman(&decrypted, head_size * 2 + 1024)?;
            if huffman.original_size < 9 {
                return Err("compressed DX table size is invalid".into());
            }
            let pressed = decode_huffman(&decrypted, huffman.original_size)?;
            decode_lz(&pressed, head_size)?
        };
        if tables_bytes.len() != head_size {
            return Err("DX table size is invalid".into());
        }
        let tables = Tables {
            name: tables_bytes[..file_table_start].to_vec(),
            file: tables_bytes[file_table_start..directory_table_start].to_vec(),
            directory: tables_bytes[directory_table_start..].to_vec(),
        };
        let entries = collect_entries(
            &tables,
            TableLayout::Dx8,
            code_page,
            &entry_cipher,
            &options.limits,
        )?;
        Ok(Self {
            inner: Arc::new(Opened {
                path: path.to_path_buf(),
                version: 8,
                crypt_version,
                mode_label: label,
                entries,
                modern,
                data_start: 64,
                tables_start: name_table_start,
                huffman_encode_kb,
                legacy_stream_position: false,
                limits: options.limits,
            }),
        })
    }

    fn open_legacy(
        path: &Path,
        file_len: u64,
        prefix: &[u8],
        options: &ArchiveOptions,
    ) -> Result<Option<Self>, String> {
        let mut key_sources: Vec<(String, [u8; 12])> = LEGACY_KEYS
            .iter()
            .map(|(label, key)| (label.to_string(), *key))
            .collect();
        if let Some(custom) = &options.custom_key {
            if custom.len() == 12 {
                key_sources.push(("custom key".into(), custom[..12].try_into().unwrap()));
            }
        }
        for (label, source) in key_sources {
            let key = legacy_key(&source);
            let cipher = Cipher::Legacy12(key);
            // DX6 header is 48 bytes, DX5 28, DX3 24; try the widest first.
            if prefix.len() >= 48 {
                let mut header = prefix[..48].to_vec();
                cipher.apply(&mut header, 0);
                if &header[..2] == b"DX" && u16_at(&header, 2) == 6 {
                    if let Ok(archive) = Self::open_legacy_layout(
                        path,
                        file_len,
                        &header,
                        6,
                        label.clone(),
                        cipher.clone(),
                        options,
                    ) {
                        return Ok(Some(archive));
                    }
                }
            }
            if prefix.len() >= 28 {
                let mut header = prefix[..28].to_vec();
                cipher.apply(&mut header, 0);
                let version = u16_at(&header, 2);
                if &header[..2] == b"DX" && (3..=5).contains(&version) {
                    if let Ok(archive) = Self::open_legacy_layout(
                        path, file_len, &header, version, label, cipher, options,
                    ) {
                        return Ok(Some(archive));
                    }
                }
            }
        }
        Ok(None)
    }

    fn open_legacy_layout(
        path: &Path,
        file_len: u64,
        header: &[u8],
        version: u16,
        label: String,
        cipher: Cipher,
        options: &ArchiveOptions,
    ) -> Result<Self, String> {
        let (
            head_size,
            data_start,
            name_table_start,
            file_table_start,
            directory_table_start,
            code_page,
            layout,
        ) = if version == 6 {
            (
                u32_at(header, 4) as usize,
                u64_at(header, 8),
                u64_at(header, 16),
                u64_at(header, 24) as usize,
                u64_at(header, 32) as usize,
                u64_at(header, 40) as u32,
                TableLayout::Dx6,
            )
        } else {
            (
                u32_at(header, 4) as usize,
                u64::from(u32_at(header, 8)),
                u64::from(u32_at(header, 12)),
                u32_at(header, 16) as usize,
                u32_at(header, 20) as usize,
                if version >= 4 {
                    u32_at(header, 24)
                } else {
                    932
                },
                TableLayout::Dx5,
            )
        };
        let header_size: u64 = match version {
            3 => 24,
            6 => 48,
            _ => 28,
        };
        if data_start != header_size
            || name_table_start < header_size
            || name_table_start + head_size as u64 > file_len
            || file_table_start < 4
            || file_table_start > directory_table_start
            || directory_table_start > head_size
            || head_size > options.limits.max_table_bytes
        {
            return Err("legacy DX header addresses are invalid".into());
        }
        decode_name_bytes(b"", code_page)?;
        let mut tables_bytes = read_range(path, name_table_start, head_size)?;
        cipher.apply(
            &mut tables_bytes,
            if version < 5 { name_table_start } else { 0 },
        );
        let tables = Tables {
            name: tables_bytes[..file_table_start].to_vec(),
            file: tables_bytes[file_table_start..directory_table_start].to_vec(),
            directory: tables_bytes[directory_table_start..].to_vec(),
        };
        let entries = collect_entries(
            &tables,
            layout,
            code_page,
            &EntryCipher::Shared(cipher),
            &options.limits,
        )?;
        Ok(Self {
            inner: Arc::new(Opened {
                path: path.to_path_buf(),
                version,
                crypt_version: 0,
                mode_label: label,
                entries,
                modern: None,
                data_start,
                tables_start: name_table_start,
                huffman_encode_kb: 0,
                legacy_stream_position: version < 5,
                limits: options.limits,
            }),
        })
    }

    pub fn version(&self) -> u16 {
        self.inner.version
    }

    pub fn crypt_version(&self) -> u16 {
        self.inner.crypt_version
    }

    pub fn mode_label(&self) -> &str {
        &self.inner.mode_label
    }

    pub fn entries(&self) -> Vec<ArchiveEntryInfo> {
        self.inner
            .entries
            .iter()
            .map(|entry| ArchiveEntryInfo {
                path: entry.path.clone(),
                size: entry.size,
                compressed: entry.press_size.is_some() || entry.huff_size.is_some(),
            })
            .collect()
    }

    fn stored_size(&self, entry: &Entry) -> u64 {
        let base_size = entry.press_size.unwrap_or(entry.size);
        match entry.huff_size {
            None => base_size,
            Some(huff_size) => {
                let edge = u64::from(self.inner.huffman_encode_kb) * 1024;
                if self.inner.huffman_encode_kb != 0
                    && self.inner.huffman_encode_kb != 0xff
                    && base_size > edge * 2
                {
                    huff_size + base_size - edge * 2
                } else {
                    huff_size
                }
            }
        }
    }

    fn read_stored(&self, position: u64, size: u64, entry: &Entry) -> Result<Vec<u8>, String> {
        let size = usize::try_from(size).map_err(|_| "archive entry is too large")?;
        if size as u64 > self.inner.limits.max_entry_bytes {
            return Err(format!(
                "archive entry {:?} exceeds the size limit",
                entry.path
            ));
        }
        let mut data = read_range(&self.inner.path, position, size)?;
        if let Some(outer) = &self.inner.modern {
            outer.apply(&mut data, position);
        }
        Ok(data)
    }

    pub fn read_entry(&self, index: usize) -> Result<Vec<u8>, String> {
        let entry = self
            .inner
            .entries
            .get(index)
            .ok_or("archive entry index is out of range")?;
        let data_position = self
            .inner
            .data_start
            .checked_add(entry.data_address)
            .ok_or("archive entry address overflow")?;
        let stored = self.stored_size(entry);
        if data_position < self.inner.data_start || data_position + stored > self.inner.tables_start
        {
            return Err(format!(
                "archive entry {:?} data is outside the archive",
                entry.path
            ));
        }
        if entry.size == 0 {
            return Ok(Vec::new());
        }
        let base_size = entry.press_size.unwrap_or(entry.size);
        let cipher_position = if self.inner.legacy_stream_position {
            data_position
        } else {
            entry.size
        };
        let base = if let Some(huff_size) = entry.huff_size {
            let mut huffman = self.read_stored(data_position, huff_size, entry)?;
            entry.cipher.apply(&mut huffman, cipher_position);
            let edge = u64::from(self.inner.huffman_encode_kb) * 1024;
            let partial = self.inner.huffman_encode_kb != 0
                && self.inner.huffman_encode_kb != 0xff
                && base_size > edge * 2;
            if partial {
                let edges = decode_huffman(&huffman, (edge * 2) as usize)?;
                let middle_size = base_size - edge * 2;
                let mut middle = self.read_stored(data_position + huff_size, middle_size, entry)?;
                entry.cipher.apply(&mut middle, cipher_position + huff_size);
                let mut assembled = Vec::with_capacity(base_size as usize);
                assembled.extend_from_slice(&edges[..edge as usize]);
                assembled.extend_from_slice(&middle);
                assembled.extend_from_slice(&edges[edge as usize..]);
                assembled
            } else {
                decode_huffman(&huffman, base_size as usize)?
            }
        } else {
            let mut data = self.read_stored(data_position, base_size, entry)?;
            entry.cipher.apply(&mut data, cipher_position);
            data
        };
        match entry.press_size {
            Some(_) => decode_lz(&base, entry.size as usize),
            None => {
                if base.len() as u64 != entry.size {
                    return Err(format!("archive entry {:?} size mismatch", entry.path));
                }
                Ok(base)
            }
        }
    }

    pub fn read_path(&self, wanted: &str) -> Result<Vec<u8>, String> {
        let index = self
            .inner
            .entries
            .iter()
            .position(|entry| entry.path.eq_ignore_ascii_case(wanted))
            .ok_or_else(|| format!("archive entry {wanted:?} is absent"))?;
        self.read_entry(index)
    }

    /// Extracts every entry under `destination`, decoding entries in
    /// parallel. Existing files are kept when `overwrite` is false (loose
    /// deployment files win over archive entries).
    pub fn extract_to(&self, destination: &Path, overwrite: bool) -> Result<usize, String> {
        let jobs: Vec<(usize, PathBuf)> = self
            .inner
            .entries
            .iter()
            .enumerate()
            .map(|(index, entry)| (index, destination.join(&entry.path)))
            .collect();
        extract_jobs(self, &jobs, overwrite)
    }
}

fn worker_count(jobs: usize) -> usize {
    if jobs == 0 {
        return 0;
    }
    std::thread::available_parallelism()
        .map(|count| count.get())
        .unwrap_or(1)
        .min(8)
        .min(jobs)
}

fn extract_jobs(
    archive: &WolfArchive,
    jobs: &[(usize, PathBuf)],
    overwrite: bool,
) -> Result<usize, String> {
    let workers = worker_count(jobs.len());
    if workers <= 1 {
        let mut written = 0;
        for (index, destination) in jobs {
            if write_entry(archive, *index, destination, overwrite)? {
                written += 1;
            }
        }
        return Ok(written);
    }
    // Balance by entry size so one large BGM file does not strand a worker.
    let mut order: Vec<usize> = (0..jobs.len()).collect();
    order.sort_by_key(|&job| std::cmp::Reverse(archive.inner.entries[jobs[job].0].size));
    let mut buckets: Vec<Vec<usize>> = vec![Vec::new(); workers];
    for (position, job) in order.into_iter().enumerate() {
        buckets[position % workers].push(job);
    }
    let results: Vec<Result<usize, String>> = std::thread::scope(|scope| {
        let handles: Vec<_> = buckets
            .into_iter()
            .map(|bucket| {
                scope.spawn(move || {
                    let mut written = 0;
                    for job in bucket {
                        let (index, destination) = &jobs[job];
                        if write_entry(archive, *index, destination, overwrite)? {
                            written += 1;
                        }
                    }
                    Ok(written)
                })
            })
            .collect();
        handles
            .into_iter()
            .map(|handle| {
                handle
                    .join()
                    .unwrap_or_else(|_| Err("extraction worker panicked".into()))
            })
            .collect()
    });
    let mut written = 0;
    for result in results {
        written += result?;
    }
    Ok(written)
}

fn write_entry(
    archive: &WolfArchive,
    index: usize,
    destination: &Path,
    overwrite: bool,
) -> Result<bool, String> {
    if !overwrite && destination.is_file() {
        return Ok(false);
    }
    let data = archive.read_entry(index)?;
    if let Some(parent) = destination.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|error| format!("{}: {error}", parent.display()))?;
    }
    // Write beside the target, then rename, so a failed extraction never
    // leaves a truncated file that later looks like a loose deployment file.
    // The entry index keeps same-stem entries (DataBase.dat beside
    // DataBase.project) from sharing one temporary path across workers.
    let temporary = destination.with_extension(format!(
        "makerplay-partial-{}-{index}",
        std::process::id()
    ));
    std::fs::write(&temporary, &data)
        .map_err(|error| format!("{}: {error}", temporary.display()))?;
    std::fs::rename(&temporary, destination)
        .map_err(|error| format!("{}: {error}", destination.display()))?;
    Ok(true)
}

/// True when `deployment` ends with `/` + `wanted`, ASCII-case-insensitively.
/// Compares bytes, not a `str` slice: with a Japanese entry name the byte
/// offset `len - wanted.len() - 1` can land inside a multi-byte character,
/// and slicing there panics.
fn deployment_suffix_matches(deployment: &str, wanted: &str) -> bool {
    deployment.len() > wanted.len()
        && deployment.as_bytes()[deployment.len() - wanted.len() - 1..]
            .eq_ignore_ascii_case(format!("/{wanted}").as_bytes())
}

/// All `.wolf` archives of one deployment, opened in parallel.
pub struct DeploymentArchives {
    /// (deployment-relative archive path, archive) sorted by path.
    archives: Vec<(PathBuf, WolfArchive)>,
}

fn find_archives(root: &Path) -> Vec<PathBuf> {
    fn visit(directory: &Path, root: &Path, out: &mut Vec<PathBuf>) {
        let Ok(entries) = std::fs::read_dir(directory) else {
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                let name = entry.file_name().to_string_lossy().into_owned();
                if name != "MakerPlaySaves" && !name.starts_with('.') {
                    visit(&path, root, out);
                }
            } else if path.extension().is_some_and(|extension| {
                extension.eq_ignore_ascii_case("wolf")
                    // 1.x deployments ship one archive named after the
                    // game (`Sample.data`) in the root instead.
                    || (extension.eq_ignore_ascii_case("data")
                        && directory == root
                        && !path
                            .file_stem()
                            .is_some_and(|stem| stem.eq_ignore_ascii_case("Game")))
            }) {
                if let Ok(relative) = path.strip_prefix(root) {
                    out.push(relative.to_path_buf());
                }
            }
        }
    }
    let mut out = Vec::new();
    visit(root, root, &mut out);
    out.sort();
    out
}

impl DeploymentArchives {
    pub fn open(root: &Path, custom_key: Option<&[u8]>) -> Result<Self, String> {
        let relative_archives = find_archives(root);
        if relative_archives.is_empty() {
            return Err("no .wolf archives in deployment".into());
        }
        // Pro key material is derived once from the sibling key archive.
        let key_archive = relative_archives.iter().find(|relative| {
            relative
                .file_name()
                .is_some_and(|name| is_pro_key_archive_name(&name.to_string_lossy()))
        });
        let mut options = ArchiveOptions {
            custom_key: custom_key.map(|key| key.to_vec()),
            pro_key_archive: key_archive.map(|relative| root.join(relative)),
            limits: ArchiveLimits::default(),
        };
        // A key archive is only a key archive when a data archive actually
        // needs it; a lone Game.wolf is treated as data.
        let data_archives: Vec<PathBuf> = relative_archives
            .iter()
            .filter(|relative| Some(*relative) != key_archive)
            .cloned()
            .collect();
        let (to_open, pro_key_archive) = if data_archives.is_empty() {
            options.pro_key_archive = None;
            (relative_archives.clone(), None)
        } else {
            let pro = options.pro_key_archive.clone();
            (data_archives, pro)
        };
        let _ = pro_key_archive;

        let workers = worker_count(to_open.len());
        let open_one = |relative: &PathBuf| -> Result<(PathBuf, WolfArchive), String> {
            let archive = WolfArchive::open(&root.join(relative), &options)?;
            Ok((relative.clone(), archive))
        };
        let results: Vec<Result<(PathBuf, WolfArchive), String>> = if workers <= 1 {
            to_open.iter().map(&open_one).collect()
        } else {
            std::thread::scope(|scope| {
                let handles: Vec<_> = to_open
                    .iter()
                    .map(|relative| scope.spawn(|| open_one(relative)))
                    .collect();
                handles
                    .into_iter()
                    .map(|handle| {
                        handle
                            .join()
                            .unwrap_or_else(|_| Err("archive open worker panicked".into()))
                    })
                    .collect()
            })
        };
        let mut archives = Vec::new();
        let mut errors = Vec::new();
        for result in results {
            match result {
                Ok(opened) => archives.push(opened),
                Err(error) => errors.push(error),
            }
        }
        if archives.is_empty() {
            return Err(errors.join("; "));
        }
        archives.sort_by(|left, right| left.0.cmp(&right.0));
        Ok(Self { archives })
    }

    /// Deployment-relative path of an entry: the archive replaces the
    /// folder of the same stem (`Data/BasicData.wolf` holds the contents
    /// of `Data/BasicData/`). A root `.data` archive holds the whole
    /// deployment with the contents of `Data/` flattened to its top
    /// level, so folder entries move back under `Data/`; root files
    /// (executables, ini, manuals) keep their stored paths.
    fn deployment_path(archive_relative: &Path, entry_path: &str) -> String {
        if archive_relative
            .extension()
            .is_some_and(|extension| extension.eq_ignore_ascii_case("data"))
        {
            let normalized = entry_path.replace('\\', "/");
            let first = normalized.split('/').next().unwrap_or("");
            let in_data = if normalized.contains('/') {
                !first.eq_ignore_ascii_case("Data")
                    && !first.eq_ignore_ascii_case("Manual")
            } else {
                normalized.eq_ignore_ascii_case("RPG.dat")
            };
            return if in_data {
                format!("Data/{normalized}")
            } else {
                normalized
            };
        }
        let parent = archive_relative.parent().unwrap_or(Path::new(""));
        let stem = archive_relative
            .file_stem()
            .map(|value| value.to_string_lossy().into_owned())
            .unwrap_or_default();
        let mut parts: Vec<String> = parent
            .components()
            .map(|component| component.as_os_str().to_string_lossy().into_owned())
            .collect();
        parts.push(stem);
        parts.push(entry_path.to_string());
        parts.join("/")
    }

    pub fn list_paths(&self) -> Vec<String> {
        let mut paths = Vec::new();
        for (relative, archive) in &self.archives {
            for entry in &archive.inner.entries {
                paths.push(Self::deployment_path(relative, &entry.path));
            }
        }
        paths.sort();
        paths
    }

    pub fn summaries(&self) -> Vec<String> {
        self.archives
            .iter()
            .map(|(relative, archive)| {
                format!(
                    "{}: DX{} {} ({} entries)",
                    relative.display(),
                    archive.version(),
                    archive.mode_label(),
                    archive.inner.entries.len()
                )
            })
            .collect()
    }

    pub fn read(&self, wanted: &str) -> Result<Vec<u8>, String> {
        let wanted = wanted.replace('\\', "/");
        let wanted = wanted.trim_start_matches('/');
        // Exact deployment path first, then a unique suffix match so both
        // `Data/BasicData/Game.dat` and `BasicData/Game.dat` resolve.
        let mut suffix_match: Option<(&WolfArchive, usize)> = None;
        for (relative, archive) in &self.archives {
            for (index, entry) in archive.inner.entries.iter().enumerate() {
                let deployment = Self::deployment_path(relative, &entry.path);
                if deployment.eq_ignore_ascii_case(wanted) {
                    return archive.read_entry(index);
                }
                if deployment_suffix_matches(&deployment, wanted) && suffix_match.is_none() {
                    suffix_match = Some((archive, index));
                }
            }
        }
        match suffix_match {
            Some((archive, index)) => archive.read_entry(index),
            None => Err(format!("archive entry {wanted:?} is absent")),
        }
    }

    /// Materializes every archive entry under `destination` (deployment
    /// layout), decoding in parallel across all archives. Existing files
    /// are kept when `overwrite` is false.
    pub fn extract_to(&self, destination: &Path, overwrite: bool) -> Result<usize, String> {
        let mut written = 0;
        for (relative, archive) in &self.archives {
            if relative
                .extension()
                .is_some_and(|extension| extension.eq_ignore_ascii_case("data"))
            {
                for (index, entry) in archive.inner.entries.iter().enumerate() {
                    let deployment = Self::deployment_path(relative, &entry.path);
                    if deployment
                        .split('/')
                        .any(|part| part == ".." || part.is_empty())
                    {
                        return Err(format!("unsafe archive entry path {deployment:?}"));
                    }
                    let target = destination.join(&deployment);
                    if !overwrite && target.is_file() {
                        continue;
                    }
                    if let Some(parent) = target.parent() {
                        std::fs::create_dir_all(parent)
                            .map_err(|e| format!("extract {deployment}: {e}"))?;
                    }
                    let bytes = archive.read_entry(index)?;
                    std::fs::write(&target, bytes)
                        .map_err(|e| format!("extract {deployment}: {e}"))?;
                    written += 1;
                }
                continue;
            }
            let target = {
                let parent = relative.parent().unwrap_or(Path::new(""));
                let stem = relative
                    .file_stem()
                    .map(|value| value.to_string_lossy().into_owned())
                    .unwrap_or_default();
                destination.join(parent).join(stem)
            };
            written += archive.extract_to(&target, overwrite)?;
        }
        Ok(written)
    }
}

#[cfg(test)]
mod tests {
    use super::super::archive_crypt::dx8_key;
    use super::super::dxpress::test_encode::{encode_huffman, encode_lz};
    use super::*;

    /// Builds a synthetic DX8 archive. `press`/`huff` select entry coding;
    /// `head_press` compresses the table block.
    struct FixtureEntry {
        path: Vec<String>,
        data: Vec<u8>,
        coding: Coding,
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Coding {
        Stored,
        Press,
        Huffman,
        PressHuffman,
        PartialHuffman,
    }

    fn encode_name(name: &str) -> Vec<u8> {
        let original = name.as_bytes();
        let packs = (original.len() + 1).div_ceil(4);
        let mut output = vec![0u8; 4 + packs * 8];
        output[0..2].copy_from_slice(&(packs as u16).to_le_bytes());
        let mut parity = 0u16;
        for (index, &byte) in original.iter().enumerate() {
            let upper = byte.to_ascii_uppercase();
            output[4 + index] = upper;
            parity = parity.wrapping_add(u16::from(upper));
        }
        output[2..4].copy_from_slice(&parity.to_le_bytes());
        output[4 + packs * 4..4 + packs * 4 + original.len()].copy_from_slice(original);
        output
    }

    fn build_dx8(
        entries: &[FixtureEntry],
        key_string: Option<&[u8]>,
        head_press: bool,
        huffman_encode_kb: u8,
    ) -> Vec<u8> {
        // Directory tree: root plus one level of named directories.
        let mut directories: Vec<Vec<String>> = vec![Vec::new()];
        for entry in entries {
            for depth in 1..entry.path.len() {
                let directory = entry.path[..depth].to_vec();
                if !directories.contains(&directory) {
                    directories.push(directory);
                }
            }
        }
        // Name table.
        let mut name_table = encode_name("");
        let mut name_addresses: Vec<(Vec<String>, u64)> = Vec::new();
        let mut record_name = |name_table: &mut Vec<u8>, path: &[String]| -> u64 {
            if let Some((_, address)) = name_addresses.iter().find(|(known, _)| known == path) {
                return *address;
            }
            let address = name_table.len() as u64;
            name_table.extend_from_slice(&encode_name(path.last().unwrap()));
            name_addresses.push((path.to_vec(), address));
            address
        };
        // File data area.
        let mut data_area: Vec<u8> = Vec::new();
        struct Placed {
            data_address: u64,
            press_size: Option<u64>,
            huff_size: Option<u64>,
            stored: Vec<u8>,
        }
        let mut placed: Vec<Placed> = Vec::new();
        for entry in entries {
            let base = match entry.coding {
                Coding::Press | Coding::PressHuffman => encode_lz(&entry.data),
                _ => entry.data.clone(),
            };
            let press_size = match entry.coding {
                Coding::Press | Coding::PressHuffman => Some(base.len() as u64),
                _ => None,
            };
            let (stored, huff_size) = match entry.coding {
                Coding::Huffman | Coding::PressHuffman => {
                    let coded = encode_huffman(&base);
                    let size = coded.len() as u64;
                    (coded, Some(size))
                }
                Coding::PartialHuffman => {
                    let edge = usize::from(huffman_encode_kb) * 1024;
                    let mut edges = base[..edge].to_vec();
                    edges.extend_from_slice(&base[base.len() - edge..]);
                    let coded = encode_huffman(&edges);
                    let size = coded.len() as u64;
                    let mut stored = coded;
                    stored.extend_from_slice(&base[edge..base.len() - edge]);
                    (stored, Some(size))
                }
                _ => (base, None),
            };
            let data_address = data_area.len() as u64;
            let mut encrypted = stored.clone();
            if let Some(key_string) = key_string {
                let mut parts: Vec<u8> = key_string.to_vec();
                parts.extend_from_slice(
                    &entry.path.last().unwrap().to_ascii_uppercase().into_bytes(),
                );
                for ancestor in entry.path[..entry.path.len() - 1].iter().rev() {
                    parts.extend_from_slice(&ancestor.to_ascii_uppercase().into_bytes());
                }
                parts.truncate(MAX_FILE_KEY_STRING);
                let cipher = Cipher::Xor7(dx8_key(&parts));
                if entry.coding == Coding::PartialHuffman {
                    let huff = huff_size.unwrap() as usize;
                    cipher.apply(&mut encrypted[..huff], entry.data.len() as u64);
                    cipher.apply(
                        &mut encrypted[huff..],
                        entry.data.len() as u64 + huff as u64,
                    );
                } else {
                    cipher.apply(&mut encrypted, entry.data.len() as u64);
                }
            }
            data_area.extend_from_slice(&encrypted);
            while data_area.len() % 4 != 0 {
                data_area.push(0);
            }
            placed.push(Placed {
                data_address,
                press_size,
                huff_size,
                stored,
            });
        }
        let _ = placed.iter().map(|item| item.stored.len()).sum::<usize>();
        // File table: root head first, then each directory's children.
        let directory_children: Vec<Vec<(bool, Vec<String>, Option<usize>)>> = directories
            .iter()
            .map(|directory| {
                let mut children = Vec::new();
                for (index, entry) in entries.iter().enumerate() {
                    if entry.path.len() == directory.len() + 1
                        && entry.path[..directory.len()] == directory[..]
                    {
                        children.push((false, entry.path.clone(), Some(index)));
                    }
                }
                for other in &directories {
                    if other.len() == directory.len() + 1
                        && other[..directory.len()] == directory[..]
                    {
                        children.push((true, other.clone(), None));
                    }
                }
                children
            })
            .collect();
        let mut file_table = vec![0u8; 72];
        let mut directory_table = vec![0u8; directories.len() * 32];
        let mut file_head_addresses: Vec<Vec<u64>> = Vec::new();
        for children in &directory_children {
            let mut addresses = Vec::new();
            for _ in children {
                addresses.push(file_table.len() as u64);
                file_table.extend_from_slice(&[0u8; 72]);
            }
            file_head_addresses.push(addresses);
        }
        let write_head = |file_table: &mut Vec<u8>,
                          offset: usize,
                          name_address: u64,
                          attributes: u64,
                          data_address: u64,
                          data_size: u64,
                          press_size: Option<u64>,
                          huff_size: Option<u64>| {
            file_table[offset..offset + 8].copy_from_slice(&name_address.to_le_bytes());
            file_table[offset + 8..offset + 16].copy_from_slice(&attributes.to_le_bytes());
            file_table[offset + 40..offset + 48].copy_from_slice(&data_address.to_le_bytes());
            file_table[offset + 48..offset + 56].copy_from_slice(&data_size.to_le_bytes());
            file_table[offset + 56..offset + 64]
                .copy_from_slice(&press_size.unwrap_or(u64::MAX).to_le_bytes());
            file_table[offset + 64..offset + 72]
                .copy_from_slice(&huff_size.unwrap_or(u64::MAX).to_le_bytes());
        };
        write_head(&mut file_table, 0, 0, DIRECTORY_ATTRIBUTE, 0, 0, None, None);
        for (directory_index, directory) in directories.iter().enumerate() {
            let children = &directory_children[directory_index];
            for (child_index, (is_directory, path, entry_index)) in children.iter().enumerate() {
                let offset = file_head_addresses[directory_index][child_index] as usize;
                let name_address = record_name(&mut name_table, path);
                if *is_directory {
                    let target = directories.iter().position(|known| known == path).unwrap();
                    write_head(
                        &mut file_table,
                        offset,
                        name_address,
                        DIRECTORY_ATTRIBUTE,
                        (target * 32) as u64,
                        0,
                        None,
                        None,
                    );
                } else {
                    let index = entry_index.unwrap();
                    write_head(
                        &mut file_table,
                        offset,
                        name_address,
                        0x20,
                        placed[index].data_address,
                        entries[index].data.len() as u64,
                        placed[index].press_size,
                        placed[index].huff_size,
                    );
                }
            }
            let offset = directory_index * 32;
            let directory_address = if directory.is_empty() {
                0
            } else {
                let parent = &directory[..directory.len() - 1];
                let parent_index = directories
                    .iter()
                    .position(|known| known == parent)
                    .unwrap();
                let child_index = directory_children[parent_index]
                    .iter()
                    .position(|(_, path, _)| path == directory)
                    .unwrap();
                file_head_addresses[parent_index][child_index]
            };
            let parent_address = if directory.is_empty() {
                u64::MAX
            } else {
                let parent = &directory[..directory.len() - 1];
                (directories
                    .iter()
                    .position(|known| known == parent)
                    .unwrap()
                    * 32) as u64
            };
            directory_table[offset..offset + 8].copy_from_slice(&directory_address.to_le_bytes());
            directory_table[offset + 8..offset + 16].copy_from_slice(&parent_address.to_le_bytes());
            directory_table[offset + 16..offset + 24]
                .copy_from_slice(&(children.len() as u64).to_le_bytes());
            let head_address = file_head_addresses[directory_index]
                .first()
                .copied()
                .unwrap_or(file_table.len() as u64);
            directory_table[offset + 24..offset + 32].copy_from_slice(&head_address.to_le_bytes());
        }
        let mut tables = name_table.clone();
        let file_table_start = tables.len();
        tables.extend_from_slice(&file_table);
        let directory_table_start = tables.len();
        tables.extend_from_slice(&directory_table);
        let head_size = tables.len();
        let stored_tables = if head_press {
            encode_huffman(&encode_lz(&tables))
        } else {
            tables
        };
        let mut encrypted_tables = stored_tables;
        if let Some(key_string) = key_string {
            let truncated = &key_string[..key_string.len().min(MAX_KEY_STRING)];
            Cipher::Xor7(dx8_key(truncated)).apply(&mut encrypted_tables, 0);
        }
        let mut header = [0u8; 64];
        header[..2].copy_from_slice(b"DX");
        header[2..4].copy_from_slice(&8u16.to_le_bytes());
        header[4..8].copy_from_slice(&(head_size as u32).to_le_bytes());
        header[8..16].copy_from_slice(&64u64.to_le_bytes());
        header[16..24].copy_from_slice(&((64 + data_area.len()) as u64).to_le_bytes());
        header[24..32].copy_from_slice(&(file_table_start as u64).to_le_bytes());
        header[32..40].copy_from_slice(&(directory_table_start as u64).to_le_bytes());
        header[40..44].copy_from_slice(&65001u32.to_le_bytes());
        let flags = if key_string.is_none() { NO_KEY } else { 0 }
            | if head_press { 0 } else { NO_HEAD_PRESS };
        header[44..48].copy_from_slice(&flags.to_le_bytes());
        header[48] = huffman_encode_kb;
        let mut archive = header.to_vec();
        archive.extend_from_slice(&data_area);
        archive.extend_from_slice(&encrypted_tables);
        archive
    }

    fn write_temp(name: &str, bytes: &[u8]) -> PathBuf {
        let path =
            std::env::temp_dir().join(format!("wolf-archive-test-{}-{name}", std::process::id()));
        std::fs::write(&path, bytes).unwrap();
        path
    }

    fn sample_entries() -> Vec<FixtureEntry> {
        vec![
            FixtureEntry {
                path: vec!["Game.dat".into()],
                data: b"game settings payload".to_vec(),
                coding: Coding::Stored,
            },
            FixtureEntry {
                path: vec!["Sub".into(), "map.mps".into()],
                data: b"mapmapmapmap repeated repeated repeated".repeat(40),
                coding: Coding::Press,
            },
            FixtureEntry {
                path: vec!["Sub".into(), "text.txt".into()],
                data: b"aaaaabbbcc hello hello hello".repeat(30),
                coding: Coding::Huffman,
            },
            FixtureEntry {
                path: vec!["both.bin".into()],
                data: b"xyzxyzxyz abcabcabc ".repeat(50),
                coding: Coding::PressHuffman,
            },
        ]
    }

    #[test]
    fn classic_dx8_all_codings_and_compressed_head() {
        let entries = sample_entries();
        let bytes = build_dx8(&entries, Some(KEY_WOLF_225), true, 0x0c);
        let path = write_temp("classic.wolf", &bytes);
        let archive = WolfArchive::open(&path, &ArchiveOptions::default()).unwrap();
        assert_eq!(archive.mode_label(), "WOLF RPG 2.225-2.296");
        assert_eq!(archive.entries().len(), 4);
        for entry in &entries {
            let wanted = entry.path.join("/");
            assert_eq!(archive.read_path(&wanted).unwrap(), entry.data, "{wanted}");
        }
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn custom_key_and_no_key_archives() {
        let entries = sample_entries();
        let bytes = build_dx8(&entries, Some(b"my-custom-key"), false, 0x0c);
        let path = write_temp("custom.wolf", &bytes);
        assert!(WolfArchive::open(&path, &ArchiveOptions::default()).is_err());
        let options = ArchiveOptions {
            custom_key: Some(b"my-custom-key".to_vec()),
            ..ArchiveOptions::default()
        };
        let archive = WolfArchive::open(&path, &options).unwrap();
        assert_eq!(archive.read_path("Game.dat").unwrap(), entries[0].data);
        std::fs::remove_file(&path).unwrap();

        let bytes = build_dx8(&entries, None, true, 0x0c);
        let path = write_temp("nokey.wolf", &bytes);
        let archive = WolfArchive::open(&path, &ArchiveOptions::default()).unwrap();
        assert_eq!(archive.read_path("both.bin").unwrap(), entries[3].data);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn partial_huffman_edges() {
        let mut data = b"edge-data-".repeat(500);
        data.extend_from_slice(&b"middle".repeat(1000));
        data.extend_from_slice(&b"tail-data-".repeat(500));
        let entries = vec![FixtureEntry {
            path: vec!["big.bin".into()],
            data: data.clone(),
            coding: Coding::PartialHuffman,
        }];
        // 1 KiB edges, base larger than 2 KiB.
        let bytes = build_dx8(&entries, Some(KEY_WOLF_225), false, 1);
        let path = write_temp("partial.wolf", &bytes);
        let archive = WolfArchive::open(&path, &ArchiveOptions::default()).unwrap();
        assert_eq!(archive.read_path("big.bin").unwrap(), data);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn deployment_mapping_and_parallel_extract() {
        let root = std::env::temp_dir().join(format!("wolf-deployment-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("Data")).unwrap();
        let entries = sample_entries();
        std::fs::write(
            root.join("Data/BasicData.wolf"),
            build_dx8(&entries, Some(KEY_WOLF_225), true, 0x0c),
        )
        .unwrap();
        let deployment = DeploymentArchives::open(&root, None).unwrap();
        assert!(deployment
            .list_paths()
            .contains(&"Data/BasicData/Game.dat".to_string()));
        assert_eq!(
            deployment.read("Data/BasicData/Game.dat").unwrap(),
            entries[0].data
        );
        assert_eq!(
            deployment.read("BasicData/Sub/map.mps").unwrap(),
            entries[1].data
        );
        let destination = root.join("out");
        assert_eq!(deployment.extract_to(&destination, false).unwrap(), 4);
        assert_eq!(
            std::fs::read(destination.join("Data/BasicData/Game.dat")).unwrap(),
            entries[0].data
        );
        // Second extraction keeps existing files.
        assert_eq!(deployment.extract_to(&destination, false).unwrap(), 0);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn suffix_match_is_char_boundary_safe_for_japanese_names() {
        let deployment = "Data/MapData/(ビジョン)トイレ.mps";
        assert!(deployment_suffix_matches(
            deployment,
            "MapData/(ビジョン)トイレ.mps"
        ));
        assert!(deployment_suffix_matches(deployment, "(ビジョン)トイレ.mps"));
        // The byte before this candidate suffix falls inside ト; the old
        // str-slicing check panicked here instead of answering false.
        assert!(!deployment_suffix_matches(deployment, "イレ.mps"));
        assert!(!deployment_suffix_matches(deployment, "トイレ.mps"));
        assert!(deployment_suffix_matches(
            "Data/BasicData/Game.dat",
            "basicdata/game.dat"
        ));
        assert!(!deployment_suffix_matches(
            "Data/BasicData/Game.dat",
            "Data/BasicData/Game.dat"
        ));
    }

    #[test]
    fn rejects_garbage_and_key_archives() {
        let path = write_temp("garbage.wolf", &[0u8; 128]);
        assert!(WolfArchive::open(&path, &ArchiveOptions::default()).is_err());
        std::fs::remove_file(path).unwrap();
        let directory =
            std::env::temp_dir().join(format!("wolf-key-archive-{}", std::process::id()));
        std::fs::create_dir_all(&directory).unwrap();
        let path = directory.join("Game.wolf");
        std::fs::write(&path, [0xa0u8; 128]).unwrap();
        let error = match WolfArchive::open(&path, &ArchiveOptions::default()) {
            Ok(_) => panic!("key archive opened"),
            Err(error) => error,
        };
        assert!(error.contains("key archive"), "{error}");
        std::fs::remove_dir_all(directory).unwrap();
    }
}
