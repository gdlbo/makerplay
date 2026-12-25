// Polling installers stop on success, mz-save backs off instead of
// spinning at 0ms, the layout observer filters/coalesces and writes
// styles only on change, the dialog-skip stub works without the full
// cheat bridge, the cheat interval dies once hooks are in, and the
// CommonJS bundle loads with and without the desktop shims.
//
// Run with: node --test src/test/js/polling-layout.test.cjs

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const asset = name =>
  fs.readFileSync(path.resolve(__dirname, "../../main/assets/runtime", name), "utf8");

function fakeTimers() {
  const intervals = new Map();
  const timeouts = [];
  const cleared = [];
  let nextId = 1;
  return {
    intervals,
    timeouts,
    cleared,
    setInterval: (fn, ms) => {
      const id = nextId++;
      intervals.set(id, { fn, ms });
      return id;
    },
    clearInterval: id => {
      cleared.push(id);
      intervals.delete(id);
    },
    setTimeout: (fn, ms) => {
      timeouts.push({ fn, ms });
      return timeouts.length;
    },
    clearTimeout: () => {},
    tickIntervals: () => [...intervals.values()].forEach(({ fn }) => fn()),
  };
}

function run(source, sandbox) {
  sandbox.globalThis = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(source, sandbox);
  return sandbox;
}

// --- visual-boosts -------------------------------------------------------

function visualBoostsSandbox(timers, preseed = {}) {
  const styleElement = { id: "", textContent: "" };
  const classList = () => {
    const set = new Set();
    return {
      add: name => set.add(name),
      contains: name => set.has(name),
    };
  };
  return {
    console,
    setInterval: timers.setInterval,
    clearInterval: timers.clearInterval,
    document: {
      getElementById: id => (id === "makerplay-visual-boosts" ? styleElement : null),
      createElement: () => styleElement,
      head: { appendChild: () => {} },
      documentElement: { classList: classList() },
      body: { classList: classList() },
    },
    ...preseed,
  };
}

function readyClasses() {
  function Bitmap() {}
  Bitmap.prototype.blt = () => {};
  return {
    Bitmap,
    PIXI: { settings: {}, SCALE_MODES: { NEAREST: 0 } },
    Graphics: {
      _width: 816,
      _height: 624,
      _canvas: { style: {} },
      _updateRealScale: () => {},
    },
  };
}

test("visual-boosts does not poll when every hook installs at once", () => {
  const timers = fakeTimers();
  run(asset("visual-boosts.js"), visualBoostsSandbox(timers, readyClasses()));
  assert.equal(timers.intervals.size, 0);
});

test("visual-boosts stops polling once the classes appear", () => {
  const timers = fakeTimers();
  const sandbox = run(asset("visual-boosts.js"), visualBoostsSandbox(timers));
  assert.equal(timers.intervals.size, 1);
  Object.assign(sandbox, readyClasses());
  timers.tickIntervals();
  assert.equal(timers.intervals.size, 0);
  assert.equal(timers.cleared.length, 1);
});

// --- performance-optimization -------------------------------------------

test("performance installers do not poll when every class exists", () => {
  const timers = fakeTimers();
  function Window_Base() {}
  Window_Base.prototype.textColor = () => "#fff";
  Window_Base.prototype.loadWindowskin = () => {};
  function Lightmask() {}
  Lightmask.prototype._updateMask = () => {};
  function Game_Switches() {}
  Game_Switches.prototype.setValue = () => {};
  function Game_Variables() {}
  Game_Variables.prototype.setValue = () => {};
  function Sprite_StandPicture() {}
  Sprite_StandPicture.prototype.update = () => {};
  function Tilemap() {}
  Tilemap.prototype.update = () => {};
  function Sprite_Character() {}
  Sprite_Character.prototype.update = () => {};
  function Weather() {}
  Weather.prototype.update = () => {};
  function Bitmap() {}
  Bitmap.prototype._onLoad = () => {};
  run(asset("performance-optimization.js"), {
    console,
    setInterval: timers.setInterval,
    clearInterval: timers.clearInterval,
    __makerplayRuntimeConfig: { bitmapDownscaleCap: 4096 },
    devicePixelRatio: 1,
    PluginManagerEx: { convertEscapeCharactersEx: text => text },
    Window_Base,
    Graphics: { hasWebGL: () => true, width: 816, height: 624, _renderer: {} },
    Lightmask,
    Game_Switches,
    Game_Variables,
    Sprite_StandPicture,
    PIXI: { settings: {} },
    Tilemap,
    Sprite_Character,
    AudioManager: { checkErrors: () => {} },
    Weather,
    Bitmap,
  });
  assert.equal(timers.intervals.size, 0);
});

test("performance poll gives up at the attempt cap", () => {
  const timers = fakeTimers();
  run(asset("performance-optimization.js"), {
    console,
    setInterval: timers.setInterval,
    clearInterval: timers.clearInterval,
    __makerplayRuntimeConfig: { bitmapDownscaleCap: 4096 },
    devicePixelRatio: 1,
  });
  assert.equal(timers.intervals.size, 1);
  for (let i = 0; i < 400; i++) timers.tickIntervals();
  assert.equal(timers.intervals.size, 0);
});

// --- mz-save-bridge ------------------------------------------------------

test("mz-save retries with backoff, never 0ms, and stops on install", () => {
  const timers = fakeTimers();
  const source = asset("bridges/mz-save-bridge.js")
    .replace("__MAKERPLAY_OBJECT_NAME__", "__makerplayMzNative")
    .replace("__MAKERPLAY_ARRAY_BUFFER__", "false");
  const sandbox = run(source, {
    console,
    setTimeout: timers.setTimeout,
    clearTimeout: timers.clearTimeout,
    setInterval: timers.setInterval,
    clearInterval: timers.clearInterval,
    __makerplayMzNative: { postMessage: () => {} },
    document: { addEventListener: () => {} },
  });
  assert.equal(timers.intervals.size, 0);
  const delays = [];
  for (let i = 0; i < 6; i++) {
    const next = timers.timeouts.shift();
    delays.push(next.ms);
    next.fn();
  }
  assert.deepEqual(delays, [1, 2, 4, 8, 16, 16]);
  sandbox.StorageManager = { saveZip: () => {} };
  timers.timeouts.shift().fn();
  assert.equal(sandbox.StorageManager.__makerplayNative, true);
  assert.equal(timers.timeouts.length, 0);
});

// --- runtime-layout ------------------------------------------------------

function layoutSandbox() {
  const writes = [];
  const makeStyle = () => {
    const values = new Map();
    return {
      getPropertyValue: name => values.get(name)?.value ?? "",
      getPropertyPriority: name => values.get(name)?.priority ?? "",
      setProperty: (name, value, priority) => {
        writes.push([name, value]);
        values.set(name, { value, priority });
      },
    };
  };
  const canvas = {
    nodeType: 1,
    tagName: "CANVAS",
    width: 816,
    height: 624,
    style: makeStyle(),
    getAttribute: name => (name === "width" ? "816" : "624"),
    matches: selector => selector.includes("#GameCanvas"),
    querySelector: () => null,
  };
  const meta = { content: "" };
  const rafQueue = [];
  let observerCallback = null;
  let observerOptions = null;
  const sandbox = {
    console,
    __makerplayRuntimeConfig: {},
    document: {
      documentElement: { clientWidth: 1080, clientHeight: 2400, style: {} },
      body: { style: {} },
      head: { appendChild: () => {} },
      querySelector: selector => (selector.includes("viewport") ? meta : null),
      querySelectorAll: () => [canvas],
      createElement: () => ({ name: "", content: "" }),
    },
    window: {
      innerWidth: 1080,
      innerHeight: 2400,
      addEventListener: () => {},
      dispatchEvent: () => {},
    },
    MutationObserver: class {
      constructor(callback) {
        observerCallback = callback;
      }
      observe(_target, options) {
        observerOptions = options;
      }
    },
    requestAnimationFrame: fn => rafQueue.push(fn),
    Event: class Event {},
  };
  sandbox.window.window = sandbox.window;
  return {
    sandbox,
    canvas,
    writes,
    rafQueue,
    flushRaf: () => rafQueue.splice(0).forEach(fn => fn()),
    mutate: records => observerCallback(records),
    observerOptions: () => observerOptions,
  };
}

test("layout writes styles once, then only on change", () => {
  const env = layoutSandbox();
  run(asset("runtime-layout.js"), env.sandbox);
  const firstWrites = env.writes.length;
  assert.ok(firstWrites > 0);
  // A relevant mutation coalesces into one rAF apply that writes nothing.
  env.mutate([
    { type: "childList", addedNodes: [env.canvas], removedNodes: [] },
    { type: "childList", addedNodes: [env.canvas], removedNodes: [] },
    { type: "attributes", target: env.canvas },
  ]);
  assert.equal(env.rafQueue.length, 1);
  env.flushRaf();
  assert.equal(env.writes.length, firstWrites);
});

test("layout ignores irrelevant mutations and does not observe style", () => {
  const env = layoutSandbox();
  run(asset("runtime-layout.js"), env.sandbox);
  const irrelevant = {
    nodeType: 1,
    tagName: "DIV",
    matches: () => false,
    querySelector: () => null,
    getAttribute: () => null,
  };
  env.mutate([{ type: "childList", addedNodes: [irrelevant], removedNodes: [] }]);
  assert.equal(env.rafQueue.length, 0);
  assert.equal(env.observerOptions().attributeFilter.join(","), "width,height");
});

// --- dialog-skip stub + cheat bridge interval ----------------------------

test("dialog-skip stub hooks Window_Message and honours the shared flag", () => {
  const timers = fakeTimers();
  function Window_Message() {}
  Window_Message.prototype.updateShowFast = function () {};
  Window_Message.prototype.updateWait = function () {
    return true;
  };
  Window_Message.prototype.isTriggered = function () {
    return false;
  };
  const sandbox = run(asset("bridges/dialog-skip-bridge.js"), {
    console,
    setInterval: timers.setInterval,
    clearInterval: timers.clearInterval,
    Window_Message,
    Input: { isPressed: key => key === "ok" },
  });
  assert.equal(timers.intervals.size, 0);
  const message = new Window_Message();
  assert.equal(message.updateWait(), false);
  assert.equal(message.isTriggered(), true);
  sandbox.__makerplayHoldToSkipDialog = false;
  assert.equal(message.updateWait(), true);
  assert.equal(message.isTriggered(), false);
});

test("cheat interval stops with default flags once hooks are in", () => {
  const timers = fakeTimers();
  function Game_BattlerBase() {}
  Game_BattlerBase.prototype.gainHp = () => {};
  function Game_Player() {}
  Game_Player.prototype.distancePerFrame = () => 1;
  function Game_Party() {}
  Game_Party.prototype.consumeItem = () => {};
  function Window_Message() {}
  Window_Message.prototype.updateShowFast = function () {};
  const source = asset("bridges/cheat-bridge.js").replace(
    "__MAKERPLAY_SESSION_TOKEN__",
    '"tok"',
  );
  const sandbox = run(source, {
    console,
    setInterval: timers.setInterval,
    clearInterval: timers.clearInterval,
    Game_BattlerBase,
    Game_Player,
    Game_Party,
    Window_Message,
    SceneManager: { determineRepeatNumber: () => 1 },
    Input: { isPressed: () => false },
  });
  const flags = {
    v: 1,
    op: "flags",
    godMode: false,
    infiniteHp: false,
    infiniteMp: false,
    playerSpeedMultiplier: 1,
    gameSpeedMultiplier: 1,
    noClip: false,
    holdToSkipDialog: true,
    noEncounters: false,
    oneHitKill: false,
    infiniteItems: false,
  };
  sandbox.__makerplayApplyCheat("tok", flags);
  assert.equal(timers.intervals.size, 1);
  timers.tickIntervals();
  // holdToSkipDialog alone must not keep the 50ms interval alive.
  assert.equal(timers.intervals.size, 0);

  // Upkeep flags do keep it, until they turn off again.
  sandbox.__makerplayApplyCheat("tok", { ...flags, godMode: true });
  timers.tickIntervals();
  assert.equal(timers.intervals.size, 1);
  sandbox.__makerplayApplyCheat("tok", flags);
  timers.tickIntervals();
  assert.equal(timers.intervals.size, 0);
});

// --- CommonJS bundle split ------------------------------------------------

const COMMONJS_CORE = [
  "bootstrap",
  "buffer",
  "path",
  "events",
  "process",
  "util",
  "stream",
  "fs",
  "crypto",
  "zlib",
  "assert",
  "host",
  "unsupported",
  "nw",
  "compat-shims",
];

function loadCommonJs(desktopShims) {
  const parts = [
    ...COMMONJS_CORE,
    ...(desktopShims ? ["desktop-shims"] : []),
    "loader",
  ];
  const source = parts
    .map(name => asset(`commonjs/${name}.js`))
    .join("")
    .replace("__MAKERPLAY_NODE_TOKEN__", '"tok"')
    .replace("__MAKERPLAY_ARRAY_BUFFER__", "false");
  const sandbox = {
    console,
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    URL,
    TextEncoder,
    TextDecoder,
    atob,
    btoa,
    makerplayNodeNative: {
      transact: () => JSON.stringify({ v: 1, ok: true, data: null }),
    },
    navigator: { language: "en", userAgent: "node" },
    location: { href: "https://game.local/" },
    document: { title: "t", documentElement: {}, addEventListener: () => {} },
    localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {} },
    addEventListener: () => {},
    removeEventListener: () => {},
  };
  sandbox.window = sandbox;
  return run(source, sandbox);
}

test("commonjs core loads without desktop shims", () => {
  const sandbox = loadCommonJs(false);
  assert.equal(typeof sandbox.require, "function");
  assert.ok(sandbox.require("fs"));
  assert.ok(sandbox.require("timers"));
  assert.throws(() => sandbox.require("electron"), /Cannot find module/);
  assert.throws(() => sandbox.require("localforage"), /Cannot find module/);
});

test("commonjs bundle with desktop shims exposes electron/localforage", () => {
  const sandbox = loadCommonJs(true);
  assert.ok(sandbox.require("electron"));
  assert.ok(sandbox.require("localforage"));
  assert.ok(sandbox.require("steamworks"));
});
