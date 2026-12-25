(() => {
  "use strict";
  if (globalThis.__makerplayTranslatorBridge) return;
  globalThis.__makerplayTranslatorBridge = true;
  const sessionToken = __MAKERPLAY_SESSION_TOKEN__;
  const dict = JSON.parse(__MAKERPLAY_TRANSLATOR_DICT__);
  const pending = new Set();
  const requested = new Set();
  let flushTimer = null;

  const hasLetter = text => /[^\W\d_]/u.test(text);
  // Single glyphs and fragments of the typewriter effect must never reach
  // the translator: they would poison the cache with partial lines. Real
  // UI strings either contain a space or CJK/kana/hangul characters.
  const queueable = text =>
    typeof text === "string" &&
    text.length >= 2 &&
    text.length <= 500 &&
    hasLetter(text) &&
    !text.includes("⟦MP") &&
    (text.includes(" ") || /[぀-ヿ㐀-鿿가-힯]/.test(text));

  const flush = () => {
    flushTimer = null;
    if (pending.size === 0) return;
    const texts = [...pending].slice(0, 60);
    texts.forEach(text => {
      pending.delete(text);
      requested.add(text);
    });
    try {
      globalThis.makerplayTranslator.postMessage(
        JSON.stringify({ v: 1, token: sessionToken, texts }),
      );
    } catch (error) {
      // Bridge gone (page tearing down); drop the batch silently.
    }
    if (pending.size > 0) scheduleFlush();
  };
  const scheduleFlush = () => {
    if (flushTimer !== null) return;
    flushTimer = setTimeout(flush, 400);
  };

  const translate = (text, queueMiss) => {
    if (typeof text !== "string" || text.length === 0) return text;
    if (Object.prototype.hasOwnProperty.call(dict, text)) return dict[text];
    if (queueMiss && queueable(text) && !requested.has(text) && pending.size < 300) {
      pending.add(text);
      scheduleFlush();
    }
    return text;
  };

  const refreshWindows = () => {
    try {
      const scene = globalThis.SceneManager && SceneManager._scene;
      if (!scene) return;
      const seen = new Set();
      const walk = node => {
        if (!node || seen.has(node)) return;
        seen.add(node);
        const isMessage =
          typeof Window_Message !== "undefined" && node instanceof Window_Message;
        if (!isMessage && typeof node.refresh === "function" && node.contents) {
          try {
            node.refresh();
          } catch (error) {
            // A window mid-teardown must not break the rest.
          }
        }
        const children = node.children || (node._windowLayer && node._windowLayer.children);
        if (Array.isArray(children)) children.forEach(walk);
        if (node._windowLayer) walk(node._windowLayer);
      };
      walk(scene);
    } catch (error) {
      // Refresh is best-effort; translations apply on the next redraw anyway.
    }
  };

  globalThis.__makerplayApplyTranslations = (token, translations) => {
    if (token !== sessionToken || !translations || typeof translations !== "object") return;
    let added = 0;
    for (const [source, translation] of Object.entries(translations)) {
      if (typeof translation === "string" && translation !== source) {
        dict[source] = translation;
        added += 1;
      }
      requested.delete(source);
    }
    if (added > 0) refreshWindows();
  };

  const hook = (proto, name, queueMiss) => {
    if (!proto || typeof proto[name] !== "function") return false;
    if (proto[name].__makerplayTranslatorWrapper) return true;
    const original = proto[name];
    const wrapper = function (text, ...rest) {
      return original.call(this, translate(text, queueMiss), ...rest);
    };
    wrapper.__makerplayTranslatorWrapper = true;
    proto[name] = wrapper;
    return true;
  };

  const install = () => {
    let ready = true;
    if (typeof Game_Message !== "undefined") {
      ready = hook(Game_Message.prototype, "add", true) && ready;
      hook(Game_Message.prototype, "setSpeakerName", true);
      const proto = Game_Message.prototype;
      if (typeof proto.setChoices === "function" && !proto.setChoices.__makerplayTranslatorWrapper) {
        const original = proto.setChoices;
        const wrapper = function (choices, ...rest) {
          const translated = Array.isArray(choices)
            ? choices.map(choice => translate(choice, true))
            : choices;
          return original.call(this, translated, ...rest);
        };
        wrapper.__makerplayTranslatorWrapper = true;
        proto.setChoices = wrapper;
      }
    } else {
      ready = false;
    }
    if (typeof Window_Base !== "undefined") {
      ready = hook(Window_Base.prototype, "drawText", true) && ready;
      ready = hook(Window_Base.prototype, "drawTextEx", true) && ready;
    } else {
      ready = false;
    }
    // Plugin windows often draw through Bitmap directly. Dictionary hits
    // only: queuing from here would catch typewriter fragments.
    if (typeof Bitmap !== "undefined") {
      hook(Bitmap.prototype, "drawText", false);
    }
    return ready;
  };

  // Core classes appear after document start, and plugins may replace the
  // hooked methods while loading. Re-check for a while and wrap whatever
  // implementation is current, so the hook survives plugin overrides.
  let attempts = 0;
  const timer = setInterval(() => {
    attempts += 1;
    const ready = install();
    if ((ready && attempts >= 40) || attempts >= 240) clearInterval(timer);
  }, 250);
  install();
})();
