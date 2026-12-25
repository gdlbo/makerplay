# Built-in translator

MakerPlay can machine-translate RPG Maker MV/MZ games through any
OpenAI-compatible endpoint (OpenAI, OpenRouter, DeepSeek, Groq, or a local
LM Studio / Ollama / llama.cpp server). Requests use the Responses API by
default (`store=false`; batches are independent, no conversation is kept)
and fall back to chat completions on endpoints that do not implement it.
Presets default to current cheap models (`gpt-6-luna`, `deepseek-flash`,
`openai/gpt-oss-20b` on Groq). Configure it in Settings → Translator:
provider preset or a custom base URL, API key (stored encrypted with an
Android Keystore key), model, context limit and output limit in tokens,
reasoning effort (off by default; provider default, minimal, low, medium,
high, xhigh and max are offered, clamped or stepped down to what the
endpoint and model accept), game language (auto-detect by default),
target language, an optional
glossary (`original = translation` per line) and extra style instructions.
Batches are sized from the limits: estimated prompt + batch input +
reserved output must fit the context window, the expected answer must fit
the output cap, and the cap is sent to the provider
(`max_output_tokens`); a batch that still hits a provider limit is split
and retried smaller.
"Test connection" checks the endpoint and lists its models.

Nothing is sent anywhere until translation is enabled for a game or a
translation mod is generated. Game text goes to the endpoint you chose —
with a local server it never leaves your network. Plain `http://` is only
accepted for localhost / private-network addresses.

## Pre-translate first

The main mode is generating a translation mod ahead of time; runtime
translation is an optional extra for leftovers. Both share a per-game,
per-language translation memory on device, so a string is only ever paid for once.

### Translation mod (pre-translate)

Game settings → Translation → "Generate translation mod" extracts the
player-visible strings from `data/*.json` — dialogues, choices, speaker
names, item/skill/state names and descriptions, battle messages, system
terms, map display names — translates them in batches, and writes an
overlay mod: translated copies of the data files, `dictionary.json`, a
manifest, and a standalone `MakerPlayTranslator.js` plugin.

Before translating, MakerPlay extracts every map and data file and saves
the full text inventory into a separate `makerplay-translation/` folder
inside the game folder: `texts.json` lists every string with its
translation and every place it is substituted back into (file, JSON path,
kind — dialogue, choice, item name, ...), and `prompt.txt` holds the exact
instructions the model works under. On read-only direct installs the
inventory falls back to the mod folder. Strings are fed to the model in
batches with that context (where the line appears), a strict JSON schema
for the reply (`{"translations":[...]}`, same count and order), and a
static instruction prefix so provider prompt caching can reuse it across
batches; servers without structured outputs get a plain retry.

The runtime serves the overlay instead of the game's own data files, so
game data files are never modified and the mod works for direct (no-copy)
installs on read-only storage. Generation is resumable: interrupt it and
re-run, cached strings are reused. "Export mod as ZIP" packages the mod
for a desktop copy of the game (copy `data/` over the game's data folder,
or add the plugin to `js/plugins.js`).

Strings that would break the game if translated are deliberately left
alone: plugin notetags (`note`), comments, scripts, plugin commands,
labels, switch/variable names, asset file names, damage formulas and the
game title. Choice-branch mirrors and actor-name comparisons are rewritten
with the same translation as their source, so branching keeps matching.
RPG Maker escape codes (`\C[1]`, `\V[2]`, `%1`, plugin forms) are masked
before translation and restored after; a reply that loses a code is
rejected and the original line is kept.

Note that existing saves keep the strings they were created with (actor
names, string variables): a fresh game shows the full translation.

### Runtime translation (optional)

Per-game settings → "Runtime translation" hooks the engine's text entry
points (`Game_Message.add`, choices, speaker name, `Window_Base.drawText`
/ `drawTextEx`, plus dictionary-only `Bitmap.drawText` for plugin
windows). Known strings are replaced synchronously from the dictionary;
unknown ones are queued, translated in the background, merged in, and the
current windows refresh. A new line may therefore flash in the original
language first. This mode covers plugin-generated text the data overlay
cannot reach, and it fills the same cache the mod generator uses — the
practical workflow is: generate the mod once and play with it; enable
runtime translation only if plugin-generated leftovers bother you.

## Limits

- MV/MZ only. WOLF games use binary data and are not translated yet.
- Text baked into images, and strings hard-coded in plugin JavaScript that
  never pass through the hooked draw calls, stay untranslated.
- Quality is the model's: small local models mangle names and tone; the
  glossary helps. Long translations can overflow fixed-size message
  windows — the engine has no word wrap by default.
- Costs are the provider's: a full game is typically thousands of strings,
  sent in batches of 40 with bounded parallelism, retries on 429/5xx, and
  structured JSON output when the endpoint supports it.
