//! Wolf native runtime (`libwolf_native`).

mod session;
pub mod app;
pub mod event_scheduler;
pub mod common_runners;
pub mod map_runners;
pub mod initial_map;
pub mod move_route;
pub mod screen_effect;
pub mod map_shake;
pub mod map_transform;
pub mod audio;
pub mod theora_video;
pub mod midi;
pub mod sound_command;
pub mod audio_output;
mod deployment_files;
pub mod input;
pub mod interpreter;
pub mod game_session;
pub mod picture;
pub mod camera_lock;
pub mod named_numbers;
pub mod official_save;
pub mod save_snapshot;
pub mod picture_effect;
pub mod png;
pub mod scene;
pub mod wolfformat;

#[cfg(all(not(test), not(feature = "headless")))]
mod gles;
#[cfg(all(not(test), not(feature = "headless")))]
mod renderer;
#[cfg(all(not(test), not(feature = "headless")))]
pub mod sdl;
pub mod sdl_event;
pub mod text;
// Compiled in host tests too: it has no SDL/GLES dependency, and the
// JNI signatures would otherwise only be checked by an Android build.
#[cfg(any(test, not(feature = "headless")))]
mod archive_jni;
#[cfg(all(not(test), not(feature = "headless")))]
mod jni_bridge;
mod frame_host;

pub use session::smoke_test_registry;
pub use frame_host::LoopHost;

#[no_mangle]
pub extern "C" fn wolf_rust_abi_version() -> i32 {
    3
}
