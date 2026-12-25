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
| 1.x | Not supported | Not supported | No 1.x header handling exists; only the v2 (`0x00`) and v3 (`0x55`) version bytes are accepted |
| 2.x | Supported | Legacy DX3-DX6 and classic DX8 archives | Shift-JIS strings, database footer `0xC2` |
| 3.x (before 3.5) | Supported | Classic, modern (3.31+) and ChaCha2 archives | UTF-8 strings, database footers `0xC3`/`0xC4` |
| 3.5 | Supported | Classic, modern and ChaCha2 archives | LZ4-packed bodies are unpacked: databases (revision `0xC4`), `CommonEvent.dat` (revision `0xCC`/`0x93`), and `.mps` maps (revision `0x65` and up), including the extra per-command metadata |
| Pro | Partial | Archive layer supported | Loose data goes through the same v2/v3 parsers, and `Game.dat` parsing tolerates the extra Pro fields before the string table. Pro archives (legacy, ChaCha2 and 3.x key-archive variants) are read when the key archive ships beside the data archives; files additionally protected inside a Pro archive are not unprotected, and `SysDataBaseBasic.dat` bodies are validated for framing only, not decoded |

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
  entries are matched case-insensitively; loose files are probed by exact
  candidate paths, so a loose deployment with wrongly-cased names can miss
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
  resolution, tile size, frame rate, hero graphic and move speed
- `CommonEvent.dat`, including v3.5 records and run conditions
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
  SDL3/GLES
- BGM/SE playback loose or inside `.wolf` archives; which audio codecs
  actually play depends on the device
- MIDI BGM/SE rendered by a built-in synth (no soundfont, so timbre
  differs from the Windows GS synth; pitch bend, modulation, volume,
  expression, pan and sustain apply continuously over each note)
- Video pictures (`mp4`/`ogv`/`avi`/`mpg`/`mpeg`/`webm` through the
  Picture command, `_loop.` names loop) played over the game surface with
  Android's MediaPlayer, loose or from `.wolf` archives; actual codec
  coverage is the device's, so AVI/MPG only play where a device codec
  exists
- MakerPlay's own saves in a `MakerPlaySaves/` folder inside the game root
  (so direct installs write into the original folder). Shipped official
  `Save/SaveDataNN.sav` files are loaded partially when no MakerPlay save
  exists — map, position, variables and pictures come back, but not every
  piece of state, so treat it as a starting point, not full compatibility
- A subset of the cheat module: teleport by map ID, set variables,
  no-clip, save/recall position

## Known gaps

- Archives protected by a key that is not a standard family key, the
  `Game.dat` encryption key, or derivable from a sibling Pro key archive
  cannot be read; neither can files with separate Pro inner protection
  stored inside an otherwise readable Pro archive
- Video uses platform codecs only: there is no bundled Theora/H.264/MPEG
  decoder, picture blend modes/rotation do not apply to the video overlay,
  and only one video picture plays at a time
- WOLF 1.x games are not recognised
- `SysDataBaseBasic.dat` record bodies are not decoded (no runtime consumer
  needs them)
- Pro-specific event commands are not implemented; parsing Pro data does
  not mean Pro features work
- Official save loading is partial, as described above
