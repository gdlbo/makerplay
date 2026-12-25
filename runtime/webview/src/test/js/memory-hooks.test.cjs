// Run with: node --test src/test/js/memory-hooks.test.cjs

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const assetPath = path.resolve(__dirname, "../../main/assets/runtime/memory-hooks.js");
const assetSource = fs.readFileSync(assetPath, "utf8");

function loadAsset(preseed = {}) {
  const timers = [];
  const sandbox = {
    console,
    setInterval: (fn) => {
      timers.push(fn);
      return timers.length;
    },
    clearInterval: () => {},
    ...preseed,
  };
  vm.createContext(sandbox);
  vm.runInContext(assetSource, sandbox, { filename: assetPath });
  return { sandbox, timers };
}

function iconBitmap(ready) {
  return {
    ready,
    width: ready ? 512 : 0,
    listeners: [],
    isReady() {
      return this.ready;
    },
    addLoadListener(fn) {
      this.listeners.push(fn);
    },
    fireLoad() {
      const pending = this.listeners.splice(0);
      for (const fn of pending) fn(this);
    },
  };
}

function windowBaseClass() {
  function Window_Base() {
    this.drawn = 0;
    this.refreshed = 0;
  }
  Window_Base.prototype.drawIcon = function () {
    this.drawn += 1;
  };
  Window_Base.prototype.refresh = function () {
    this.refreshed += 1;
  };
  return Window_Base;
}

test("drawIcon on a loading IconSet refreshes the window once it loads", () => {
  const bitmap = iconBitmap(false);
  const Window_Base = windowBaseClass();
  loadAsset({
    Window_Base,
    ImageManager: { loadSystem: () => bitmap },
  });
  const win = new Window_Base();
  win.drawIcon(1, 0, 0);
  win.drawIcon(2, 32, 0);
  win.drawIcon(3, 64, 0);
  assert.equal(win.drawn, 3);
  assert.equal(bitmap.listeners.length, 1, "repeat draws must not stack listeners");
  bitmap.ready = true;
  bitmap.fireLoad();
  assert.equal(win.refreshed, 1);
  win.drawIcon(1, 0, 0);
  assert.equal(bitmap.listeners.length, 0, "a ready IconSet needs no listener");
});

test("each window waiting on the same IconSet refreshes, subscribed once each", () => {
  const bitmap = iconBitmap(false);
  const Window_Base = windowBaseClass();
  loadAsset({
    Window_Base,
    ImageManager: { loadSystem: () => bitmap },
  });
  const first = new Window_Base();
  const second = new Window_Base();
  first.drawIcon(1, 0, 0);
  second.drawIcon(1, 0, 0);
  first.drawIcon(2, 32, 0);
  second.drawIcon(2, 32, 0);
  assert.equal(bitmap.listeners.length, 2);
  bitmap.ready = true;
  bitmap.fireLoad();
  assert.equal(first.refreshed, 1);
  assert.equal(second.refreshed, 1);
});

test("a window can wait again if the IconSet is still not ready after loading", () => {
  const bitmap = iconBitmap(false);
  const Window_Base = windowBaseClass();
  loadAsset({
    Window_Base,
    ImageManager: { loadSystem: () => bitmap },
  });
  const win = new Window_Base();
  win.drawIcon(1, 0, 0);
  bitmap.fireLoad();
  assert.equal(win.refreshed, 1);
  win.drawIcon(1, 0, 0);
  assert.equal(bitmap.listeners.length, 1, "the guard must reset after the listener fires");
});

test("drawIcon hooks a Window_Base that appears after the asset loads", () => {
  const bitmap = iconBitmap(false);
  const { sandbox, timers } = loadAsset({
    ImageManager: { loadSystem: () => bitmap },
  });
  const Window_Base = windowBaseClass();
  sandbox.Window_Base = Window_Base;
  for (const tick of timers) tick();
  const win = new Window_Base();
  win.drawIcon(1, 0, 0);
  assert.equal(bitmap.listeners.length, 1);
});

test("drawIcon without ImageManager or refresh does not throw", () => {
  const Window_Base = windowBaseClass();
  delete Window_Base.prototype.refresh;
  loadAsset({ Window_Base });
  const win = new Window_Base();
  win.drawIcon(1, 0, 0);
  assert.equal(win.drawn, 1);
});
