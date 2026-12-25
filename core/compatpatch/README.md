# core:compatpatch

String patches for shipped RPG Maker MV/MZ JavaScript, applied in memory
when a script is served to the WebView. Game files on disk are never
modified. The point is fixing classes of breakage in code we do not control
(desktop-only assumptions, missing optional libraries, null globals, broken
plugin parameters) without editing each game by hand.

## How it runs

`GameOriginResponder` passes `.js`/`.mjs` responses through
`PatchTable.default` (see `RuntimeJavaScriptCompatibility`), except
script overrides, translation overlay files, and range requests, which
are served as-is. Non-scripts stream untouched. Scripts that are not
valid UTF-8 (some shipped plugins are Shift_JIS) or larger than 32 MiB
are served byte-for-byte. Rewritten scripts are kept in a 16 MiB LRU
cache keyed by path and ETag, so patching and its log line happen on the
first request, not every request.

Gating is evaluated on the original script text: scope (`ANY_SCRIPT`,
`CORE_SCRIPT` for `js/rpg_*.js`/`js/rmmz_*.js`, `PLUGIN_SCRIPT` for
`js/plugins/`), exact paths, required/any/absent literal markers. A patch
cannot be triggered by text an earlier patch inserted. Transformations run
in table order, each on the previous output. Applied patch ids are logged
as `compat.patch path=... patches=idxN,...`.

Marker presence is probed with memoized `String.contains` checks, so a
script that matches nothing costs a few substring scans and no regex
work. The table is immutable and `apply` is stateless, so responder
threads share it without locking. Patching stays in Kotlin on the decoded
text: the Rust native library owns codec/prefetch work where bytes are
already native, but here a JNI hop would copy every script across the
boundary and duplicate the table to save a scan that is small next to the
WebView parsing the same script. Revisit only with profiling data showing
the scan matters.

Replacements may use `{{maxTextureSize}}` (see `PatchContext`); the default
is 4096 because the responder does not probe the GPU limit.

## Adding a patch

1. Name the problem class, not the game. If only one game needs it, it does
   not belong in the default table yet.
2. Write the transformation yourself. Searched fragments are shapes shipped
   code is known to contain; do not copy another runtime's patch table or
   plugin code.
3. Keep it narrow: the tightest scope, plus markers that identify the
   problem (regex patches must declare markers). Use `absentMarkers` when a
   declaration in the same file makes the patch unnecessary or unsafe.
4. The replacement must be syntactically valid in every context the pattern
   can match (expression vs statement, assignment target vs read) and must
   degrade to a no-op, a default, or a console warning — never to a new
   crash. Optional chaining is available (modern WebView), but remember it
   cannot be an assignment target.
5. Add a synthetic fragment to `DefaultCompatPatchesTest` (the test fails
   if a patch has no case) and check the transformed fragment still parses.
   Fragments are written for the test, not copied from a game. The parse
   check needs `node` in PATH and is skipped without it, so run it where
   node exists before pushing
6. The `comment` field is the review record: what breaks, why the
   replacement is safe.

## Starter table

Categories: parser hazards (`import.meta` in a classic script), encrypted
assets (Decrypter header), oversized canvases (wordwrap bitmaps past max
texture size), audio workers (Vorbis decoder worker stub), missing
optional libraries (FPSMeter, FontFaceObserver),
blocking plugin dialogs (FOSSIL first-plugin block, keyword `alert()`,
`Graphics.printError` from plugins), missing globals (`Imported`,
`loadidset`, `SaveLoadMenuFlg`), null accesses (`$gameSwitches`/
`$gameVariables`, `this._bitmap`), broken plugin parameters (JSON/number
parsing), desktop detection (Brython `isNode`), MV plugin shape under MZ
(`Spriteset_Map._balloonSprites`), script location
(`document.currentScript.src`), and video `play()` promise rejections
(core and MoviePicture-style plugins).

Deliberately not here: NW.js/Electron/Steam API surface (that is the
CommonJS shim layer, not string patching), per-game toggles, and anything
translator-facing. Font problems beyond the missing-library class are
handled by the responder's missing-font fallback.
