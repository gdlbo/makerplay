# WOLF RPG compatibility

MakerPlay includes a WOLF RPG Editor runtime alongside the RPG Maker MV/MZ
runtime. This page describes what it actually accepts. It is a compatibility
statement, not a promise that every game in a supported family plays
correctly: event-command coverage is still growing, so individual games can
hit unimplemented behaviour even when their files parse.

## Version matrix

The parsers distinguish two data generations by the version byte in each
`.dat`/`.mps` header: `0x00` for editor v2 (Shift-JIS strings) and `0x55` for
editor v3 (UTF-8 strings). Any other version byte is rejected. Finer editor
revisions are recognised only where the format changes (footers, LZ4-packed
bodies); the importer labels games as WOLF RPG v2 or v3, or as encrypted archives
when only `.wolf` files are present.

| Editor family | Loose files (`Data/` folder) | `.wolf` archives | Notes |
| --- | --- | --- | --- |
| 1.x / alpha | Partial | Partial | Alpha-era data formats parse: short `Game.dat` settings, alpha common-event and map records, 7-slot tilesets, and root-level `Game.dat` with no map tree. Split `Data/*.wolf` layouts and a single root archive named after the game are read. Title screens of the alpha/1.x samples available here (Sylph Dragoon Zero, Cliff Meikyu, Monolith Sphere) boot headless; full playthroughs of 1.x games are not verified |
| 2.x | Supported | Legacy DX3-DX6 and classic DX8 archives | Shift-JIS strings, database footers `0xC1` (2.10) and `0xC2` |
| 3.x (before 3.5) | Supported | Classic, modern (3.31+) and ChaCha2 archives | UTF-8 strings, database footers `0xC3`/`0xC4` |
| 3.5 | Supported | Classic, modern and ChaCha2 archives | LZ4-packed bodies are unpacked: databases (revision `0xC4`), `CommonEvent.dat` (revision `0xCC`/`0x93`), and `.mps` maps (revision `0x65` and up), including the extra per-command metadata |
| Pro | Partial | Archive layer supported | Loose data goes through the same v2/v3 parsers, and `Game.dat` parsing tolerates the extra Pro fields before the string table. Pro archives (legacy, ChaCha2 and 3.x key-archive variants) are read when the key archive ships beside the data archives. BasicData files with Pro inner protection (the Pro 3.1, 3.3 and 3.5 generations) are unprotected before parsing, including the matching `.project` sidecar decoding where the generation carries a project seed. `SysDataBaseBasic.dat` is a fixed editor template the original runtime never reads, so it is decoded but deliberately unused |

Archive support covers the DxLib DXArchive families described below:
legacy DX3-DX6, classic DX8, the "modern" 3.31/3.50 encryption, ChaCha2,
and Pro archives whose key archive is present. A deployment whose archives
need a key that is neither a standard family key, the `Game.dat`
encryption key, nor derivable from a sibling Pro key archive cannot be
read; there is no way to recover such a key from the archives alone.

## Deployment layouts

### Loose files

- `Game.dat` at the game root or at `Data/BasicData/Game.dat`, together with
  the usual `Data/BasicData/*.dat` databases, `Data/MapData/*.mps` maps, and
  media folders. Detection requires `CommonEvent.dat` or `MapTree.dat` next
  to `Game.dat`; `Game.exe` is optional and is never executed.
- Files nested under an extra `Data/` level are also resolved. Archive
  entries and loose files are both matched case-insensitively, component
  by component, so a loose deployment with wrongly-cased folder or file
  names (`data/basicdata/game.dat`) still resolves; an exact-case match
  always wins
- A game packed into a single EVB-style executable is expanded at import
  time (stored and aPLib-compressed entries); the extracted loose files are
  what gets imported.

### `.wolf` archives

- Archive-only deployments (for example `Data/BasicData.wolf` with no loose
  `.dat` files) are detected and read directly. Archives are found
  recursively under the game root, and a loose file always wins over an
  archive entry with the same path.
- The Rust reader implements the DXArchive container families: legacy
  DX3-DX6 (WOLF 2.01/2.10/2.20 keys), classic DX8 (2.225-3.30 standard
  keys and custom key strings), modern DX8 (3.31-3.49 and 3.50+), ChaCha2,
  and Pro archives (legacy, ChaCha2 and 3.x) whose key material is derived
  from the sibling key archive (`Game.wolf`, `List.wolf`, `Data2.wolf`,
  `GameFile.wolf` or `BasicData2.wolf`). Unknown crypt versions are
  rejected with an explicit error.
- The custom archive key is taken from `Game.dat`'s encryption key when
  `Game.dat` is loose or readable from the archives with a standard key.
  The exact stored key bytes are used, so non-ASCII (Shift-JIS) keys work.
  If the archive holding `Game.dat` itself is protected by an unknown
  custom key, no key source exists and the deployment cannot be read.
- Entry names are decoded with the archive's declared code page: Shift-JIS
  (932, also the default when none is declared), Windows-1252 (1252) or
  UTF-8 (65001)
- Entries may be stored, LZ-pressed, Huffman coded, partially Huffman
  coded (head/tail edges only), or press+Huffman; the DX8 table block may
  itself be Huffman+LZ compressed. A single entry is capped at 512 MiB, an archive at 500,000 entries.
  Archive opening and extraction run in parallel across archives/entries.
- The importer probes archive headers (family and crypt version) instead
  of decoding tables, so a corrupt archive with a plausible header imports
  and fails at launch with the reader's error.

## What is implemented

Format layer (`core/wolfformat`, mirrored in Rust under
`runtime/wolf/src/main/rust/wolf_native/src/wolfformat`):

- `Game.dat` project settings: title, serial, encryption key string,
  resolution, tile size, frame rate, hero graphic and the hero/event
  move-speed stage tables
- `CommonEvent.dat`, including v3.5 records and run conditions
- Pro inner protection on `Game.dat`, `CommonEvent.dat`, the databases
  and `TileSetData.dat` (Pro 3.1, 3.3 and 3.5 generations), the older
  v2 body-XOR loose-file encryption, and `.wolfx` encrypted media
  (decrypted when the game registers a key, with the empty key as a
  fallback)
- `DataBase.dat` / `CDataBase.dat` / `SysDatabase.dat` databases and their
  `.project` sidecars, plus the generic record-archive layout used by
  `MapTree.dat` and `SysDatabase.dat`
- `MapTree.dat` map tree and `TileSetData.dat` tilesets
- `.mps` maps: tile layers with autotiles (three in classic data, up to
  eight in newer revisions), events, pages, triggers, move routes, and
  event-command lists
- `.wolf` archives (legacy/classic/modern/ChaCha/Pro, compressed entries)
  and EVB-packed executables, as above
- Strict bounds checking throughout: malformed lengths, counts, and footers
  fail with a format error rather than being guessed at

Runtime (`runtime/wolf`):

- Event interpreter, pictures, and screen effects; rendering goes through
  SDL3/GLES. Built-in shape pictures (`<SQUARE>`, `<TRI-UP>` and the other
  triangle directions, `<CIRCLE>`, `<LINE>`/`<LINE-nn>`,
  `<GRADX-...>`/`<GRADY-...>` gradients, `FRAME` outlines),
  `<SCREENSHOT>`/`<MAP_SCREENSHOT>` captures and `<CUT=...>` crop
  prefixes render in both compositors, as do the picture effects
  (flash, colour correction, draw shift, shake, zoom, flicker, auto
  zoom, pattern switch, relative position, reset effects, picture
  copy, move-to-slot and one-shot blink) and the character effects
  (flash/flicker colour, height, zoom, angle, opacity and pattern
  corrections, shadow and above-hero toggles). A picture named by one
  image extension still loads when the deployment ships the same stem
  under another (asked `.png`, stored `.jpg`). The Effect command's video controls
  (speed percent, seek in milliseconds, volume percent) drive the
  video overlay
- Maps: all tile layers render (layer 1 star/triangle chips and layers
  above draw over sprites), autotiles animate (one frame every 20
  ticks, the official 3 fps cadence up to WOLF 3.5; 3.5 maps keep a
  16-tick cadence until their rate is measured), and passability is
  resolved
  across layers (upper layers, down-arrow deferral, counter and
  quarter-tile chips). NPCs move autonomously (custom route, random,
  toward hero), opcode 201 routes target the hero, party followers or map
  events, and solid NPCs block movement. Route steps cover movement and
  turning in eight directions, approach/away, forward/backward, jumps,
  waits, speed, move/animation frequency, graphic, opacity, sound and
  variable changes, animation/direction/slip-through/frontmost toggles,
  half/full-tile steps, pattern changes, instant position warps,
  height offsets and auto-move pathfinding to a tile (short,
  obstacle-avoiding and long forms, as a full route or a single
  step). A route addressed to an event another map parked brings it
  back instead of dropping both, and a same-map event teleport
  (map 0) stays on the current map. Hero free movement completes a
  started tile step when the key is released mid-step.
  8-direction games draw diagonal facing from the sheet's diagonal
  block and accept diagonal hero input; move frequency (0-6) pauses
  autonomous movement by 20*f^2 frames at 60 fps and does not gate
  forced routes; the 1x1 (square) hitbox reaches one half-tile above
  the feet in collision. Teleporting an event to another map parks it
  there until that map loads
- BGM/SE playback loose or inside `.wolf` archives, including the sound
  command's resource form (per-channel stop, and the volume and frequency
  stored in the system database), decoded in the runtime: Ogg/Vorbis,
  Ogg/Opus, WAV (PCM and ADPCM), MP3, FLAC, AAC/M4A, AIFF and MIDI. BGM
  loops, volume, frequency (pitch and tempo together) and fade in/out
  apply, and re-requesting the playing BGM does not restart it. Tracks
  decoded in the runtime honour `LOOPSTART`/`LOOPLENGTH` tags, WAV
  `smpl` loops and MIDI loop markers, and are capped at about six
  minutes of stereo audio; tracks handed to the platform player loop
  whole. When the named file is missing, or its format cannot decode
  at all, a same-name file in another format plays instead. A missing
  or undecodable sound is skipped, never fatal. Real WMA does not
  decode (there is no bundled WMA decoder, and Android has none
  either), so a WMA track only plays through a same-name file in
  another format
- MIDI BGM/SE rendered by a built-in synth (no soundfont, so timbre
  differs from the Windows GS synth; pitch bend with its RPN range,
  modulation, volume, expression, pan and sustain apply continuously over
  each note)
- Video pictures through the Picture command, played over the game
  surface, loose (including outside `Data/`) or from `.wolf` archives.
  WOLF's own formats are `mpg`/`avi`/`ogv`/`mp4`; `mpeg` and `webm`
  are attempted as well. `_loop.` names loop, re-showing a video
  restarts it, erasing its slot stops it, moving it repositions the
  running player, and a finished video keeps its last frame until
  erased, as in WOLF. OGV (Theora, the format the editor recommends)
  decodes in the runtime, picture and Vorbis/Opus audio track
  together, since Android has no Theora codec; frames above
  2560x1440 are refused and such a file plays its audio track alone.
  The other formats use Android's MediaPlayer, so their coverage is
  the device's: H.264 MP4 and WebM play on typical devices, while AVI
  and MPG only play where a device codec exists. A same-name MP4/WebM
  file is preferred over a named AVI/MPG and stands in for a missing
  video; when a video's picture cannot play, its audio track still
  plays alone when it decodes in the runtime. A video that cannot
  play at all is dropped (the game stays visible) rather than
  freezing the screen
- Screen tone, flash and transitions: a transition wipes through the
  mask image registered for its type in the system database (the
  mask's red level sets the reveal order, bright areas first, with a
  soft edge), with a procedural pattern or a plain fade when no image
  loads. The frame count and wait flag pack into one word; a phase
  runs the frame count on WOLF3 data and one tick longer on WOLF2,
  the through-black transfer mode runs two phases, and the executing
  event waits for the whole transition only when the wait flag is set
  (through black without it, it waits until the screen is black).
  Tone and transitions apply to the scene under the message/choice
  box, not to the box itself
- Basic event commands: messages and choices (including blank-option
  hiding, cancel cases and left/right key cases), variable calculation
  (divide/remainder/bitwise AND/random/angle/sin/cos and the bound
  assignments), party graphics (members are 1-based, member 1 is the
  leader; insert/replace/remove by member, followers trailing the
  hero, transparency, following on/off, warp to hero and
  walk-animation sync),
  map chip settings/switching/overwriting for the current map, input ban
  and automatic input, return to title and game end. Auto-start and
  parallel common events honour their run-condition operator, including
  conditions on the owning event's own CSelf slots; an auto-start event
  fires once per activation and re-arms when its condition goes false
- Common-event calls by ID (210), reserved for after the current event
  (211), and by name (300, including names built from escape tags and
  later duplicates winning): numeric and string arguments land in the
  callee's CSelf slots, numeric defaults fill arguments the caller did
  not supply, and the declared return slot is written back to the
  caller's destination. A variable target can select a common event or
  a current-map event, and relative calls resolve against the running
  common event. Message, choice and string-assignment text expands
  `\v[]`, `\cself[]` (including nested tags) and `\s[]` against the
  running event's own banks
- Variable and string assignment sub-forms (121/122, including
  character queries and database reads), the sound command's
  resource and system forms (140), map shake, and CSV import into a
  user database (251). The per-tick command budget is 500,000, so
  menu redraw loops that re-issue their whole picture set finish in
  the frame they start. Message windows stay up across speaker
  changes: one closed frame separates consecutive windows so the
  basic system's window script observes the close
- StopNonPic/ResumeNonPic (177/178) freeze every layer except pictures
  numbered 0 and above, which keep moving and animating; the
  move-during-event commands (230/231) allow or forbid autonomous
  map-event movement while an event is being processed
- MakerPlay's own saves in a `MakerPlaySaves/` folder inside the game root
  (so direct installs write into the original folder), including facing,
  party and the saved-members stash, chip overrides, banned inputs,
  shown pictures (a video picture is not restarted on load), screen
  tone, hero/scroll/event placement, database mutations and XY arrays,
  and the looping BGM/BGS tracks with their playback positions; the
  in-game save/load command opens a paged slot selection that also lists
  shipped official saves. The save/load commands (221/222) also take
  their field and file forms, and MakerPlay saves appear on the
  game's own save and load screens with their slot fields, so a
  Continue screen sees them before any official save exists. Official `SaveDataNN.sav` files (including the
  `Data/Save/` and extensionless spellings some games ship) are loaded
  partially when no MakerPlay save exists: every section that parses is
  applied — map and hero/party/event placement (including facing,
  opacity and party transparency), chip overwrites, normal, reserve,
  system and common-event self variables, string variables,
  variable-database rows, shown pictures (including zoom, angle,
  colour, blend, anchor and shift), screen tone and the saved BGM
  track — and a section that fails does not block the rest.
  Named save fields (`Save/System.sav` settings and unlock flags) read
  and write single numeric and string variables without touching the
  game's own files, and a shipped official file answers field reads
  before MakerPlay has written its own record. Name-entry forms open a
  text dialog on Android
- A subset of the cheat module: teleport by map ID, set variables,
  no-clip, save/recall position

## Tested

Headless runs (`tools/wolf-headless`, the same Rust interpreter and
compositor the app ships) of v2, v3 and Pro deployments reach gameplay:
title screens, name entry, map movement, dialogue, menus and save
selection render and respond to scripted input over 10-minute runs, and a
3.24 GiB Pro `Data.wolf` passes the importer size limit and probes
cleanly headless (103 maps, hero visible on the first gameplay map).
The official sample game, Nasu and Misao probe and run clean; the
alpha/1.x samples Sylph Dragoon Zero, Cliff Meikyu and Monolith
Sphere probe clean and boot to their title screens. A scripted
legitimate-input run of the Pro sample above walks kitchen to town to
guild through its opening story, opens the menu and system settings,
saves to slot 1 (the save screen then lists it), and a fresh run
loads it back through Continue. That is interpreter-coverage
evidence, not device verification: Android rendering, audio output and
touch input still need on-device checks, and a game can hit a known gap
below even when its files parse.

## Known gaps

- Archives protected by a key that is not a standard family key, the
  `Game.dat` encryption key, or derivable from a sibling Pro key archive
  cannot be read. Pro inner protection is unprotected for the known
  generations; a future generation would need its own decoding
- Video pictures other than OGV use platform codecs only: there is
  no bundled H.264/MPEG decoder. Picture blend modes/rotation do not
  apply to the video overlay, and only one video picture plays at a time
- WOLF 1.x/alpha support is partial (see the version matrix): the
  samples available here boot to their title screens headless, but no
  1.x game has been played through, and alpha features beyond the
  parsed data formats may be missing
- Pro event command 1000 subcommands: PNG screenshot, folder creation,
  file copy, file delete (outside `Data/`, as the editor requires),
  full-stop wait, `.wolfx` key set/reset-all work; file paths are
  confined to the game folder and the save folder. Restart boots the
  game again from the first `-basic`/`-basic2` folder that exists
  under `Data/` (a directory or a same-name `.wolf` archive), else
  `BasicData`; maps still come from `MapData` and saves stay. JPG
  screenshot and gamepad vibration work in the Android (Kotlin) host
  — vibration uses the device vibrator — while the native loop
  reports those two by subcommand name as unsupported. Unknown
  subcommands are reported with their exact id. The force-interrupt
  marker (opcode 1002) ends the main event's call stack when it runs
  inside a common event, from a parallel event too. No shipped game
  available here
  uses opcode 1000, so this rests on the editor's own labels and
  open-source players, not on real-game data. Parsing Pro data does
  not mean every Pro feature works
- Some move-route step codes are inferred from shipped game data and the
  editor's action groups rather than verified against the original
  engine, so individual steps (notably the square-hitbox toggle pair
  and the auto-move pathfinding forms) may differ in edge cases;
  unknown steps are skipped. Opcodes 253/254 are reserved in the
  editor and have no implementation. Picture effect
  conversion filters (HSV, monotone, blur, invert and level
  correction) render and stack until the conversion reset or an erase;
  text, shape, window and video pictures take none. The z-order effect
  reorders pictures inside their slot band (negative slots stay under
  the map). Resetting effects does not clear conversion filters or the
  z-order, but colour, zoom, angle and opacity corrections are part of
  the shown picture values, so a reset cannot undo those. Filters and
  z-orders are stored in MakerPlay saves; official saves carry no
  filters, and their z-order is not applied on load, so loading one
  starts pictures unfiltered at the default z-order. Picture
  effect types without a model yet (anything above 28) leave the
  picture as drawn and are logged.
  A map event
  selected through the variable form of 210/211 runs after the current
  event finishes rather than nested inside it, and a reserved (211)
  map-event call is queued the same way. The frozen StopNonPic base is
  captured on the first composed frame after the command, so one frame
  of movement can be included
- Official save loading is partial, as described above: map-event
  self variables are applied, the BGM track is the first recorded
  audio path that exists in the deployment, and newer save layouts
  beyond the decoded version range are attempted section by section
  rather than guaranteed. Official saves do not store the party
  following/synchronisation switches, so loading one resets them to
  the engine defaults (following on, synchronisation off); MakerPlay
  snapshots do restore them. Encrypted v3 and Pro save files are
  read, including the fully encrypted Pro container
- Inline text images (`\\i[...]` icons and `\\img[...]` paths) render.
  The main font and `\\font[1..3]` sub-fonts the game names are used
  when a matching font file ships with the game or is installed on
  the device; a name with no match keeps the default/main font, as
  in the original
- Transition procedural patterns used when a transition entry has no
  loadable image are invented shapes and may differ from the
  original; the 3.5 autotile cadence, the choice-cursor alpha pulse
  and any pause-icon rate beyond the current 6-tick (100 ms at 60 fps)
  frame cycle are unmeasured
