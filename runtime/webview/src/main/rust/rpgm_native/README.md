# `librpgm_native` (Rust)

Native helpers for the MV/MZ runtime: asset IO and decryption, game index
listing, ZIP/7z archive extraction, decrypt-copy export, RGBA bitmap
downscaling, and a bounded async pool for reads and decoding. Kotlin
surface: `io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative`
(internal; every entry point has a Kotlin fallback when the library is
unavailable, and `files/disable-rpgm-native` in the app's files dir turns
it off entirely).

Built by the Gradle task `cargoNdkRpgmNative` (`cargo ndk --release`,
arm64-v8a / armeabi-v7a / x86_64, NDK pinned in
`runtime/webview/build.gradle.kts`) into `src/main/jniLibs/*/`, which is
generated and gitignored. Requires `cargo-ndk` and the Android Rust
targets. Host tests: `cargo test` in this directory (not run in CI).
