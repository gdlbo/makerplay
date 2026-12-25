# Built-in translator

MakerPlay can machine-translate RPG Maker MV/MZ games through any
OpenAI-compatible endpoint: OpenAI, OpenRouter, DeepSeek, Groq, or a local
LM Studio / Ollama / llama.cpp server. Configure it in Settings →
Translator: provider preset or a custom base URL, API key (stored
encrypted with an Android Keystore key), model, context and output limits
in tokens, reasoning effort (off by default), source language
(auto-detect by default), target language, an optional glossary
(`original = translation` per line), and extra style instructions.
Presets default to cheap models; local presets leave the model empty for
you to fill in. "Test connection" checks the endpoint and lists its
models; it sends no game text.

Requests use the Responses API by default and fall back to chat
completions on endpoints that do not implement it. Batches are
independent — no conversation is kept — and are sized from your context
and output limits, so a batch should not run into the provider's caps; a
batch that still hits a limit is split and retried smaller.

Nothing is sent anywhere until you generate a translation mod or enable
runtime translation for a game. Game text goes only to the endpoint you
chose — with a local server it never leaves your network. Plain `http://`
is only accepted for localhost and private-network addresses.

## Pre-translate first

The main mode is generating a translation mod ahead of time, so playing
has no translation delays. Runtime translation is an optional extra for
leftovers. Both share a per-game, per-language translation memory on the
device, so a string is only ever paid for once.

### Translation mod

Game settings → Translation → "Generate translation mod" extracts the
player-visible strings from the game's data files — dialogues, choices,
speaker names, item/skill/state names and descriptions, battle messages,
system terms, map display names — translates them in batches, and writes
an overlay mod: translated copies of the data files that contained text,
`dictionary.json`, a manifest, and a standalone `MakerPlayTranslator.js`
plugin.

Before translating, MakerPlay saves the full text inventory into a
`makerplay-translation/` folder inside the game folder: `texts.json`
lists every string with its translation and every place it is substituted
back into (file, JSON path, kind), and `prompt.txt` holds the exact
instructions the model works under. If the game folder is read-only, the
inventory goes into the mod folder instead. The game's own data files are
never modified; the runtime serves the overlay in their place.

Two things to know:

- The overlay is only served while the translation mod toggle is on and
  the translator settings are still valid (endpoint and model set).
  Clearing the API key or model stops an existing mod from applying
- Interrupting generation does not guarantee the progress of that run is
  kept. Strings from finished runs are reused, so re-running after an
  interruption is still cheaper than starting over, but not free

"Export mod as ZIP" packages the mod for a desktop copy of the game,
with a `README.txt` inside. "Clear translation" deletes the translations
for all target languages of that game, not just the current one.

Strings that would break the game if translated are left alone: plugin
notetags, comments, scripts, plugin commands, labels, switch/variable
names, asset file names, damage formulas, and the game title. Choice
branches and actor-name comparisons are rewritten with the same
translation as their source, so branching keeps matching. RPG Maker
escape codes (`\C[1]`, `\V[2]`, `%1`, plugin forms) are protected during
translation; a reply that loses one is rejected and the original line is
kept.

Existing saves keep the strings they were created with (actor names,
string variables), so a fresh game shows the full translation.

### Runtime translation (optional)

The runtime translation toggle (in game settings, or in the app-wide
default game settings) hooks the engine's text entry points. Known
strings are replaced instantly from the dictionary; unknown ones are
translated in the background and appear once ready, so a new line may
flash in the original language first, and the message currently on screen
may stay untranslated until the next line.

Runtime mode only queues strings that look like text: short fragments,
single words without spaces, and very long strings are skipped, so some
plugin-generated UI text stays untranslated unless it is already in the
dictionary. It fills the same translation memory the mod generator uses.

The practical workflow: generate the mod once and play with it; enable
runtime translation only if plugin-generated leftovers bother you.

## Limits

- MV/MZ only. WOLF games are not translated
- Text baked into images, and strings hard-coded in plugin JavaScript
  that never pass through the hooked draw calls, stay untranslated
- Quality is the model's: small local models mangle names and tone; the
  glossary helps. Long translations can overflow fixed-size message
  windows — the engine has no word wrap by default
- Costs are the provider's: a full game is typically thousands of
  strings, sent in batches with bounded parallelism and retries on
  rate limits
