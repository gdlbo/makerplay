# MakerPlay — notes for coding agents

- User-facing text lives in `README.md` and `docs/`. Keep it about what a
  player can do; implementation detail belongs here or in module READMEs.
  Verify every claim against the code before writing it
- Do not document the PixiJS v5 or MV core-script replacement toggles as
  features: no bundled copies ship, both are inert
- AGP stays at 9.3.0; newer AGP does not build in the maintainer's
  Android Studio. Compose BOM stays at 2026.08 for the same ceiling
  (compileSdk 37)
- CI (`.github/workflows/android.yml`, job "Build and verify") runs
  `initCheck :app:assembleRelease` and passes on GitHub runners. Its env
  still names SDK platform 36 while build-logic requires
  compileSdk/targetSdk 37; align the env to 37 when touching the workflow
- `.gitignore` contains `/docs`, so new files under `docs/` need a force
  add or they silently stay out of git
- WOLF format parsers exist twice: Kotlin `core/wolfformat` and Rust
  `runtime/wolf/src/main/rust/wolf_native/src/wolfformat`. Change both
- Rust host tests (`cargo test` in both native crates) are not run in CI;
  run them locally when touching native code
- Commit titles: plain imperative, no prefix, no fork author names
