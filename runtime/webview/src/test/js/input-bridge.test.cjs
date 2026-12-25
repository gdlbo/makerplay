// Run with: node --test src/test/js/input-bridge.test.cjs

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const assetPath = path.resolve(
  __dirname,
  "../../main/assets/runtime/bridges/input-bridge.js",
);
const assetSource = fs.readFileSync(assetPath, "utf8");

function loadAsset({ withClear = true } = {}) {
  const events = [];
  const docListeners = [];
  const Input = {
    _currentState: {},
    keyMapper: { 13: "ok", 38: "up" },
    _pollGamepads() {},
  };
  if (withClear) {
    Input.cleared = 0;
    Input.clear = function () {
      this.cleared += 1;
      for (const name in this._currentState) this._currentState[name] = false;
    };
  }
  const document = {
    hidden: false,
    activeElement: null,
    documentElement: { clientWidth: 800, clientHeight: 600 },
    body: {},
    getElementById: () => null,
    elementFromPoint: () => null,
    addEventListener: (type, fn) => docListeners.push({ type, fn }),
    dispatchEvent: (event) => events.push(event),
  };
  const sandbox = {
    console,
    document,
    Input,
    TouchInput: {},
    $gameVariables: { setValue() {} },
    KeyboardEvent: class {
      constructor(type, options) {
        this.type = type;
        Object.assign(this, options);
      }
    },
    MouseEvent: class {
      constructor(type, options) {
        this.type = type;
        Object.assign(this, options);
      }
    },
    addEventListener: () => {},
    setInterval: () => 1,
    clearInterval: () => {},
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(assetSource, sandbox, { filename: assetPath });
  return {
    sandbox,
    Input,
    document,
    docListeners,
    apply: sandbox.__makerplayApplyInputSnapshot,
    keydowns: () => events.filter((event) => event.type === "keydown").length,
  };
}

const heldOk = { v: 1, actions: ["ok"], keys: [], pointers: [] };
const released = { v: 1, actions: [], keys: [], pointers: [] };

test("Input.clear suppresses a held action until it is released", () => {
  const { Input, apply, keydowns } = loadAsset();
  apply(heldOk);
  assert.equal(Input._currentState.ok, true);
  assert.equal(keydowns(), 1);

  Input.clear();
  assert.equal(Input.cleared, 1);
  assert.equal(Input._currentState.ok, false);

  apply(heldOk);
  assert.equal(Input._currentState.ok, false, "held action must stay suppressed");
  assert.equal(keydowns(), 1, "suppressed action must not dispatch a new keydown");

  apply(released);
  apply(heldOk);
  assert.equal(Input._currentState.ok, true, "a fresh press after release must register");
  assert.equal(keydowns(), 2);
});

test("Input.clear suppresses a held physical key until it is released", () => {
  const { Input, apply, keydowns } = loadAsset();
  const heldEnter = {
    v: 1,
    actions: [],
    keys: [{ a: 66, d: 13, k: "Enter", c: "Enter" }],
    pointers: [],
  };
  apply(heldEnter);
  assert.equal(Input._currentState.ok, true);
  Input.clear();
  apply(heldEnter);
  assert.equal(Input._currentState.ok, false);
  assert.equal(keydowns(), 1);
  apply(released);
  apply(heldEnter);
  assert.equal(Input._currentState.ok, true);
  assert.equal(keydowns(), 2);
});

test("hiding the document resets suppression", () => {
  const { Input, document, docListeners, apply } = loadAsset();
  apply(heldOk);
  Input.clear();
  apply(heldOk);
  assert.equal(Input._currentState.ok, false);

  document.hidden = true;
  for (const listener of docListeners) {
    if (listener.type === "visibilitychange") listener.fn();
  }
  document.hidden = false;
  apply(heldOk);
  assert.equal(Input._currentState.ok, true, "held input must register again after hiding");
});

test("a new press of another action is not suppressed", () => {
  const { Input, apply } = loadAsset();
  apply(heldOk);
  Input.clear();
  apply({ v: 1, actions: ["ok", "up"], keys: [], pointers: [] });
  assert.equal(Input._currentState.ok, false);
  assert.equal(Input._currentState.up, true);
});

test("the bridge installs when Input has no clear", () => {
  const { Input, apply } = loadAsset({ withClear: false });
  assert.equal(Input.clear, undefined);
  apply(heldOk);
  assert.equal(Input._currentState.ok, true);
});
