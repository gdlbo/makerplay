# wolf-headless

Runs a Wolf RPG deployment on a host machine with the same Rust
interpreter and compositor the Android app ships — no SDL, no GLES, no
JNI, no emulator, no Wine. It steps the game frame by frame with
scripted input, writes PNG screenshots, and reports where the game got
stuck and which host operations it hit that the native loop does not
implement yet.

## Build and run

```sh
cd tools/wolf-headless
cargo run --release -- <game-dir> --frames 900 --auto-ok-every 45
```

`<game-dir>` is the folder with `Data/` (or `Data.wolf` / `Game.wolf`,
which are extracted under `--out`), or a parent folder with the game
one level down. The game folder is never written to; saves and fields
go to `<out>/saves` unless `--save-root` says otherwise. Numbered and
named saves snapshot the session there, the save/load selection opens
in-game, and a shipped official `SaveDataNN.sav` loads partially when
no snapshot exists for the slot.

## Options

- `--frames N` frames to run (default 600)
- `--map NAME` start map without `.mps` (default: system database
  starting position, with title-map scoring as a guard)
- `--script FILE` input script (below)
- `--auto-ok-every N` tap confirm every N frames, to walk through
  messages and simple title menus
- `--shot-every N` screenshot every N frames (default 120; the last
  frame is always shot)
- `--out DIR` screenshots, extracted archives, saves
  (default `./wolf-headless-out`)
- `--seconds N` wall-clock limit (default 120)
- `--probe-only` parse the deployment, print the summary, exit
- `--dump-events` / `--dump-common` / `--dump-tilesets` / `--dump-db`
  print the parsed map events, common events, tilesets or databases
  and exit — the decompiled script view used to debug the interpreter
- `--trace` log host requests (sound, picture, teleport, unsupported,
  map/hero/blocked changes) to `<out>/trace.log`
- `--text-input TEXT` answer for name-entry (122) forms
- `--strict` fail on the first unsupported host operation instead of
  collecting them into the final report

Exit codes: 0 ran clean, 2 runtime error, 3 deployment unhealthy or
bad arguments.

Each screenshot line carries a frame hash, the non-black share and a
coarse colour count, so black/stuck/changing is visible in the log
without opening the PNG.

## Input script

One action per line, `#` comments:

```
at 30 key ok tap
at 90 key down tap
at 120 click 160 120
at 200 move 320 240
at 300 call-common 447
every 45 key ok tap
```

Keys: `ok`, `cancel`, `up`, `down`, `left`, `right`, `menu`, `shift`.
Click/move coordinates are game pixels. A tap is down one frame, up
the next. `call-common <id>` starts a common event in place of the
foreground event, for reaching screens that normal play takes long to
walk to.

## How it links

`wolf_native` is built with its `headless` feature, which drops the
SDL/GLES/JNI modules and stubs audio output (sound requests are still
resolved and validated, then dropped). The Android build never enables
the feature, so the app is unchanged. Unsupported host operations
(party graphics, some move-route steps, …) are collected and reported
by default; `--strict` restores the app's fail-loud behaviour.
