# `wolf_native`

Rust half of the WOLF runtime: archive reading, scene composition, GLES
presenting, input, MIDI synthesis, and the JNI bridges
(`WolfNativeJni`, `WolfArchiveNative`). The event interpreter, databases
and game loop live in Kotlin under `runtime/wolf`; the format parsers in
`src/wolfformat` mirror the Kotlin `core/wolfformat` module — keep the
two in sync when the format handling changes.

SDL3 is a git submodule, built as a shared library by CMake. Configuring
CMake applies `cpp/patches/sdl-android-embed-surface.patch` to the
submodule checkout, so a dirty SDL tree after a build is expected. CMake
also runs `cargo ndk` for this crate (needs `cargo-ndk` and the Android
Rust targets) and links the result with SDL3 into `libwolf_native.so`.

Host tests: `cargo test` in this directory (not run in CI).
