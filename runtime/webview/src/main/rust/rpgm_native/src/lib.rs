//! RPG Maker native bridge (`librpgm_native`).

mod archive;
mod async_pool;
mod codec;
mod decrypt_copy;
mod downscale;
mod jni_bridge;

pub use archive::{extract_archive, ArchiveReport};
pub use async_pool::{decode_asset_async, read_file_async};
pub use codec::{
    decode_asset, list_files_recursive, read_file_fully, DecodeError, DecodedAsset, IndexedPath,
    KEY_SIZE,
};
pub use decrypt_copy::{decrypt_copy_tree, DecryptCopyReport};
pub use downscale::{downscale_rgba, DownscaleError};
