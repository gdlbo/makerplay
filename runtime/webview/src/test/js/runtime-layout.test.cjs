// Run with: node --test src/test/js/runtime-layout.test.cjs

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const assetPath = path.resolve(__dirname, "../../main/assets/runtime/runtime-layout.js");
const assetSource = fs.readFileSync(assetPath, "utf8");

function canvasClass(calls) {
  return class {
    constructor(width, height) {
      this.width = width;
      this.height = height;
    }
    getContext(type, attributes) {
      calls.push({ canvas: this, type, attributes });
      return { type, attributes };
    }
  };
}

function loadAsset(config) {
  const calls = [];
  const HTMLCanvasElement = canvasClass(calls);
  const OffscreenCanvas = canvasClass(calls);
  const sandbox = {
    console,
    HTMLCanvasElement,
    OffscreenCanvas,
    __makerplayRuntimeConfig: config,
    MutationObserver: class {
      observe() {}
    },
    document: {
      documentElement: { clientWidth: 1280, clientHeight: 720, style: {} },
      body: { style: {} },
      head: {},
      querySelector: () => ({ content: "" }),
      querySelectorAll: () => [],
      createElement: () => ({}),
    },
    window: {
      innerWidth: 1280,
      innerHeight: 720,
      addEventListener: () => {},
    },
    requestAnimationFrame: () => {},
  };
  vm.createContext(sandbox);
  vm.runInContext(assetSource, sandbox, { filename: assetPath });
  return { calls, HTMLCanvasElement, OffscreenCanvas };
}

test("by default only 2D canvases up to 512x512 get willReadFrequently", () => {
  const { calls, HTMLCanvasElement } = loadAsset({});

  new HTMLCanvasElement(256, 256).getContext("2d", { alpha: false });
  // Field-wise: attributes objects come from the vm realm, so deepStrictEqual
  // would fail on the prototype mismatch.
  assert.equal(calls.at(-1).attributes.alpha, false);
  assert.equal(calls.at(-1).attributes.willReadFrequently, true);

  new HTMLCanvasElement(512, 512).getContext("2d");
  assert.equal(calls.at(-1).attributes.willReadFrequently, true);

  new HTMLCanvasElement(513, 512).getContext("2d");
  assert.equal(calls.at(-1).attributes, undefined);

  const attributes = { alpha: false };
  new HTMLCanvasElement(1280, 720).getContext("2d", attributes);
  assert.equal(calls.at(-1).attributes, attributes);
});

test("forceWillReadFrequently applies to every 2D canvas regardless of size", () => {
  const { calls, HTMLCanvasElement, OffscreenCanvas } = loadAsset({
    forceWillReadFrequently: true,
  });

  new HTMLCanvasElement(1280, 720).getContext("2d", {
    alpha: false,
    willReadFrequently: false,
  });
  // Field-wise: attributes objects come from the vm realm, so deepStrictEqual
  // would fail on the prototype mismatch.
  assert.equal(calls.at(-1).attributes.alpha, false);
  assert.equal(calls.at(-1).attributes.willReadFrequently, true);

  new OffscreenCanvas(1920, 1080).getContext("2d");
  assert.equal(calls.at(-1).attributes.willReadFrequently, true);
});

test("forceWillReadFrequently does not touch WebGL contexts", () => {
  const { calls, HTMLCanvasElement } = loadAsset({ forceWillReadFrequently: true });

  const attributes = { antialias: true };
  new HTMLCanvasElement(1280, 720).getContext("webgl", attributes);
  assert.equal(calls.at(-1).type, "webgl");
  assert.equal(calls.at(-1).attributes, attributes);
});
