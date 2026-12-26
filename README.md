# MakerPlay

Android player for RPG Maker MV/MZ and WOLF RPG Editor games you already
have on your device. Games run locally; nothing is uploaded unless you turn
on the translator and point it at a remote endpoint.

Requires Android 12 (API 31) or newer.

## What it plays

- RPG Maker MV and MZ games, including encrypted assets
  (`.rpgmvp`, `.rpgmvo`, `.rpgmvm`, `.png_`, `.ogg_`, `.m4a_`), broken or
  invalid `plugins.js`, and games that expect desktop APIs: a built-in
  Node/NW.js layer, a local Greenworks/Steam shim (achievements and stats
  stay on the device; there is no real Steam account or cloud), and
  automatic fixes for common plugin breakage
- WOLF RPG Editor 2.x, 3.x and 3.5 games, loose or in `.wolf` archives
  (legacy, classic, modern and ChaCha2; Pro deployments when their key
  archive is present) — see [WOLF compatibility](docs/wolf-compatibility.md)
  for the matrix and known gaps
- Games packed into a single EVB-style `.exe` are expanded on import

Compatibility is best-effort: some games will still break, especially ones
with heavy custom plugins. When a game errors, the player shows the error
and lets you copy the session log instead of sitting on a loading screen.

## Adding games

- Pick a folder, or a ZIP/7z archive (password supported; RAR is not).
  Large games import as well, up to 16 GiB in total, including a
  multi-gigabyte `Data.wolf`
- Copy mode imports the game into private storage; direct mode runs it from
  its original folder and needs full storage access. Archives and
  system-picker folders always copy
- Import shows progress, can be cancelled, and reports success or the
  failure reason with a copyable log
- In the library you can reorder games, export a copy as ZIP, export a
  decrypted copy, clear a game's data, or delete it. Exported ZIPs are for
  backup and desktop use; they do not re-import as-is

Direct mode and a few features write into the game folder: the plugin
editor edits `js/plugins.js` in place (with a backup), the translator can
drop a `makerplay-translation/` inventory folder, WOLF saves go to
`MakerPlaySaves/` inside the game root, and game logs land next to the game
when log recording is on. Copy mode keeps all of that in private storage.

## Playing

- On-screen gamepad and keyboard layouts you can edit per game, plus
  physical keyboard and gamepad support
- Per-game settings with app-wide defaults: orientation, scaling
  (fit / pixel-perfect / stretch), FPS limit, WebGL and WebGL2 forcing,
  `willReadFrequently` forcing for canvas-heavy games, bitmap downscaling,
  missing-file tolerance, filesystem sandbox, and more
- Plugin editor: enable or disable MV/MZ plugins, with search and restore
  of the original list
- Optional cheat module (off by default): speed, party, items, variables,
  teleport and similar for MV/MZ, a smaller subset for WOLF
- Saves are isolated per game; MV/MZ save codecs (LZ-String, Pako/zlib)
  are handled natively
- Interface in English and Russian

## Translator

Built-in machine translation for MV/MZ through any OpenAI-compatible API,
including a local LLM server. The main mode pre-translates a game into an
overlay mod before you play; runtime translation can cover leftovers.
Details and limits: [Translator](docs/translator.md).

## Building

You need JDK 17, the Android SDK (platform 37, NDK 28.2.13676358,
CMake 3.22.1), a Rust toolchain with the Android targets
(`aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`)
and `cargo-ndk`.

```bash
git submodule update --init --recursive
./gradlew :app:assembleDebug
```

On Windows use `gradlew.bat` instead of `./gradlew`.

## Docs

- [Translator](docs/translator.md)
- [WOLF compatibility](docs/wolf-compatibility.md)
