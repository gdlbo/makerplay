# MakerPlay

> [!NOTE]
> Early-access Android runtime for locally running RPG Maker MV and MZ games,
> with a native WOLF RPG Editor runtime

## Features

- Play RPG Maker MV and MZ games locally on Android
- Play WOLF RPG Editor games (2.x, 3.x, and 3.5 data, loose or in classic
  `.wolf` archives) with the native runtime; see
  [WOLF compatibility](docs/wolf-compatibility.md) for the version matrix
  and known gaps
- Automatic decryption of game images and audio: MV (`.rpgmvp`, `.rpgmvo`, `.rpgmvm`) and MZ (`.png_`, `.ogg_`, `.m4a_`)
- Built-in support for LZ-String Base64 and Pako/zlib encoded game data
- Multithreaded file loading for smoother gameplay and faster access to game assets
- Automatic compatibility fixes for older games, plugins, missing optional files, fonts, and desktop-only features
- Steam and Greenworks compatibility for games that expect desktop services
- Per-game sandbox with isolated saves, writable files, settings, and web data
- Safe folder import with the option to copy a game into private storage or run it directly from its original folder
- On-screen controls with customizable layouts, plus keyboard and physical gamepad support
- Per-game display, performance, compatibility, and runtime settings
- Built-in machine translation through any OpenAI-compatible API (including
  local LLM servers): pre-translate a game into an overlay mod ahead of
  time, with optional runtime translation for leftovers; see [Translator](docs/translator.md)

## Build

First, fetch the SDL3 submodule (pinned to `release-3.4.14`) used by the
native WOLF RPG runtime:

```bash
git submodule update --init --recursive
```

Windows:

```powershell
.\gradlew.bat :app:assembleDebug
```

Linux:

```bash
./gradlew :app:assembleDebug
```
