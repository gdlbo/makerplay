//! RPG Maker native bridge (`librpgm_native`).

mod async_pool;
mod codec;
mod downscale;
mod jni_bridge;

pub use async_pool::{decode_asset_async, read_file_async};
pub use downscale::{downscale_rgba, DownscaleError};
pub use codec::{
    decode_asset, list_files_recursive, read_file_fully, DecodeError, DecodedAsset, IndexedPath,
    KEY_SIZE,
};
