# WOLF RPG compatibility

MakerPlay includes a native WOLF RPG Editor runtime alongside the RPG Maker
MV/MZ runtime. This page describes what the current code in `core/wolfformat`
and `runtime/wolf` actually accepts. It is a compatibility statement, not a
promise that every game in a supported family plays correctly: event-command
coverage is still growing, so individual games can hit unimplemented behaviour
even when their files parse.

## Version matrix

The parsers distinguish two data generations by the version byte in each
`.dat`/`.mps` header: `0x00` for editor v2 (Shift-JIS strings) and `0x55` for
editor v3 (UTF-8 strings). Any other version byte is rejected. Finer editor
revisions are recognised only where the format changes (footers, LZ4-packed
bodies); the importer labels games simply as WOLF RPG v2 or v3.

| Editor family | Loose files (`Data/` folder) | `.wolf` archives | Notes |
| --- | --- | --- | --- |
| 1.x | Not supported | Not supported | No 1.x header handling exists; only the v2 (`0x00`) and v3 (`0x55`) version bytes are accepted |
| 2.x | Supported | Classic archives only | Shift-JIS strings, database footer `0xC2` |
| 3.x (before 3.5) | Supported | Classic archives only | UTF-8 strings, database footers `0xC3`/`0xC4` |
| 3.5 | Supported | Classic archives only | LZ4-packed bodies are unpacked: databases (revision `0xC4`), `CommonEvent.dat` (revision `0xCC`/`0x93`), and `.mps` maps (revision `0x65` and up), including the extra per-command metadata |
| Pro | Partial | Not supported | Loose data goes through the same v2/v3 parsers, and `Game.dat` parsing tolerates the extra Pro fields before the string table. Pro archives (key-archive and ChaCha variants) are not read, and `SysDataBaseBasic.dat` bodies are validated for framing only, not decoded |

"Classic archives" means the original DxLib DXArchive layout described below.
Deployments packed with the newer "modern" archive encryption, the ChaCha
variants, or Pro archive protection will not import, regardless of editor
version; the same game with loose files, or repacked as a classic archive,
is the supported form.

## Deployment layouts

### Loose files

- `Game.dat` at the game root or at `Data/BasicData/Game.dat`, together with
  the usual `Data/BasicData/*.dat` databases, `Data/MapData/*.mps` maps, and
  media folders. Detection requires `CommonEvent.dat` or `MapTree.dat` next
  to `Game.dat`; `Game.exe` is optional and is never executed.
- Files nested under an extra `Data/` level are also resolved, and path
  lookup is case-insensitive where the runtime probes deployment files.
- A game packed into a single EVB-style executable is expanded at import
  time (stored and aPLib-compressed entries); the extracted loose files are
  what gets imported.

### `.wolf` archives

- Archive-only deployments (for example `Data/BasicData.wolf` with no loose
  `.dat` files) are detected and read directly. Archives are found
  recursively under the game root, and a loose file always wins over an
  archive entry with the same path.
- The reader implements the classic DXArchive container: 64-byte `DX`
  header, XOR-encoded name/file/directory tables, and per-file XOR encoding
  seeded by file size. Archive format versions below 5 are rejected, as are
  encrypted archives with nonzero header flags.
- Only the format's default key is used at runtime. `Game.dat`'s encryption
  key string is parsed but not yet passed to the archive reader, so archives
  protected with a custom key fail validation at import instead of being
  mis-decoded.
- Entry names are decoded as UTF-8 when the archive declares code page
  65001, and as windows-31j otherwise.
- Compressed entries are not supported: an entry with LZ (`press`) or
  Huffman data is rejected with an explicit error when read. Only stored
  (uncompressed) entries extract. A single entry is also capped at 512 MiB.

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
- `.mps` maps: three tile layers with autotiles, events, pages, triggers,
  move routes, and event-command lists
- Classic `.wolf` archives and EVB-packed executables, as above
- Strict bounds checking throughout: malformed lengths, counts, and footers
  fail with a format error rather than being guessed at

Runtime (`runtime/wolf`):

- Native Rust engine with SDL3/GLES rendering, map scene composition,
  pictures, screen effects, and an event interpreter
- BGM/SE playback for Ogg/Vorbis, WAV, and MP3 audio
- MakerPlay's own save format in the per-game sandbox; official WOLF save
  files are not a compatibility target yet

## Known gaps

- Compressed DXArchive entries (LZ/Huffman) are rejected; only stored
  entries in classic archives extract
- Modern, ChaCha, and Pro archive encryption is not implemented, and custom
  archive keys are not used yet, so those deployments cannot be imported
  until the game is available with loose files or a classic archive
- Video playback is not implemented: there is no movie player in the Wolf
  runtime, so games that play video files will skip or fail those scenes
- MIDI playback is not implemented: there is no MIDI decoder or synth, so
  `.mid` BGM/SE stays silent; Ogg/Vorbis, WAV, and MP3 are the supported
  audio formats
- WOLF 1.x games are not recognised
- `SysDataBaseBasic.dat` record bodies are not decoded (no runtime consumer
  needs them)
