// Performance package: DPR cap, texture GC, tilemap throttle, upper-layer
// hide, character culling, audio/weather throttles and downscaled-bitmap
// size compensation, exercised against the real asset with fake MV/MZ
// classes.
//
// Run with: node --test src/test/js/performance-optimization.test.cjs

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const assetPath = path.resolve(
  __dirname,
  "../../main/assets/runtime/performance-optimization.js",
);
const assetSource = fs.readFileSync(assetPath, "utf8");

function loadAsset(preseed = {}) {
  const timers = [];
  const sandbox = {
    console,
    setInterval: (fn, ms) => {
      timers.push(fn);
      return timers.length;
    },
    clearInterval: () => {},
    __makerplayRuntimeConfig: { bitmapDownscaleCap: 4096 },
    devicePixelRatio: 2.625,
    ...preseed,
  };
  sandbox.globalThis = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(assetSource, sandbox);
  return {
    sandbox,
    // One poll tick installs every hook whose class exists by then.
    tick: () => timers.forEach(fn => fn()),
  };
}

test("devicePixelRatio is capped at 1 before the game reads it", () => {
  const { sandbox } = loadAsset();
  assert.equal(sandbox.devicePixelRatio, 1);
  assert.equal(sandbox.__makerplayDevicePixelRatio, 2.625);
});

test("texture GC settings are tightened once the renderer exists", () => {
  const gc = { maxIdle: 3600, checkCountMax: 600 };
  const renderer = { textureGC: gc, resolution: 2, resizeCalls: [] };
  renderer.resize = (w, h) => renderer.resizeCalls.push([w, h]);
  const { sandbox, tick } = loadAsset({
    PIXI: { settings: { GC_MAX_IDLE: 3600, GC_MAX_CHECK_COUNT: 600, RESOLUTION: 2 } },
    Graphics: { width: 816, height: 624, _renderer: renderer },
  });
  tick();
  assert.equal(sandbox.PIXI.settings.GC_MAX_IDLE, 600);
  assert.equal(sandbox.PIXI.settings.GC_MAX_CHECK_COUNT, 120);
  assert.equal(sandbox.PIXI.settings.RESOLUTION, 1);
  assert.equal(gc.maxIdle, 600);
  assert.equal(gc.checkCountMax, 120);
  assert.equal(renderer.resolution, 1);
  assert.deepEqual(renderer.resizeCalls, [[816, 624]]);
});

test("tile animation advances every second frame, upper layer hides when empty", () => {
  class Tilemap {
    constructor() {
      this.animationCount = 0;
      this._upperLayer = { visible: true };
      this._mapWidth = 2;
      this._mapHeight = 2;
      this._flags = [];
      this._mapData = new Array(2 * 2 * 6).fill(0);
      this._mapData[0] = 100; // one lower tile, nothing above characters
    }
    update() {
      this.animationCount++;
    }
  }
  const { tick } = loadAsset({ Tilemap });
  tick();
  const tilemap = new Tilemap();
  for (let i = 0; i < 10; i++) tilemap.update();
  assert.equal(tilemap.animationCount, 5);
  assert.equal(tilemap._upperLayer.visible, false);

  // Loading another map replaces the data array: the cached verdict is
  // dropped and the layer shows again on the next update, not after a
  // periodic recheck.
  const nextMap = new Array(2 * 2 * 6).fill(0);
  nextMap[2 * 4] = 200;
  tilemap._mapData = nextMap;
  tilemap.update();
  assert.equal(tilemap._upperLayer.visible, true);

  // An in-place plugin rewrite of the same array is picked up by the
  // periodic rescan instead of a full scan every minute of frames.
  const rewritten = new Array(2 * 2 * 6).fill(0);
  tilemap._mapData = rewritten;
  tilemap.update();
  assert.equal(tilemap._upperLayer.visible, false);
  rewritten[2 * 4] = 200;
  for (let i = 0; i < 61; i++) tilemap.update();
  assert.equal(tilemap._upperLayer.visible, false);
  for (let i = 0; i < 600; i++) tilemap.update();
  assert.equal(tilemap._upperLayer.visible, true);
});

test("upper layer stays visible when star tiles exist", () => {
  class Tilemap {
    constructor() {
      this.animationCount = 0;
      this._upperLayer = { visible: true };
      this._mapWidth = 1;
      this._mapHeight = 1;
      this._flags = [];
      this._flags[300] = 0x10;
      this._mapData = [300, 0, 0, 0, 0, 0];
    }
    update() {
      this.animationCount++;
    }
  }
  const { tick } = loadAsset({ Tilemap });
  tick();
  const tilemap = new Tilemap();
  tilemap.update();
  assert.equal(tilemap._upperLayer.visible, true);
});

test("off-screen characters skip their sprite update", () => {
  let updates = 0;
  class Sprite_Character {
    constructor(x, y) {
      this._character = { screenX: () => x, screenY: () => y };
      this.width = 48;
      this.height = 48;
      this.visible = true;
    }
    update() {
      updates++;
      this.visible = true;
    }
  }
  const { sandbox, tick } = loadAsset({
    Sprite_Character,
    Graphics: { width: 816, height: 624 },
  });
  tick();
  const far = new Sprite_Character(5000, 300);
  far.update();
  assert.equal(updates, 0);
  assert.equal(far.visible, false);
  const near = new Sprite_Character(400, 300);
  near.update();
  assert.equal(updates, 1);
  assert.equal(sandbox.__makerplayPerfStats.culledCharacterFrames, 1);
});

test("culled characters still get a bitmap for outer plugin wrappers", () => {
  let updates = 0;
  class Sprite_Character {
    constructor(x, y) {
      this._character = { screenX: () => x, screenY: () => y };
      this.width = 48;
      this.height = 48;
      this.visible = true;
      this.bitmap = undefined;
    }
    updateBitmap() {
      this.bitmap = { width: 144, height: 192 };
    }
    patternHeight() {
      return this.bitmap.height / 8;
    }
    update() {
      updates++;
      this.updateBitmap();
      this.visible = true;
    }
  }
  const { tick } = loadAsset({
    Sprite_Character,
    Graphics: { width: 816, height: 624 },
  });
  tick();
  // A plugin wrapping update() after the culling hook was installed reads
  // the pattern size once update() returns, even for off-screen sprites.
  const previous = Sprite_Character.prototype.update;
  Sprite_Character.prototype.update = function () {
    previous.call(this);
    this.patternHeight();
  };
  const far = new Sprite_Character(5000, 300);
  assert.doesNotThrow(() => far.update());
  assert.equal(updates, 0);
  assert.equal(far.visible, false);
  assert.ok(far.bitmap);
});

test("audio checkErrors runs once per thirty calls", () => {
  let checks = 0;
  const AudioManager = {
    checkErrors: () => {
      checks++;
    },
  };
  const { tick } = loadAsset({ AudioManager });
  tick();
  for (let i = 0; i < 90; i++) AudioManager.checkErrors();
  assert.equal(checks, 3);
});

test("weather sprite count is capped at sixty", () => {
  class Weather {
    constructor() {
      this._maxSprites = 90;
      this._sprites = Array.from({ length: 90 }, () => ({ visible: true }));
    }
    update() {}
  }
  const { tick } = loadAsset({ Weather });
  tick();
  const weather = new Weather();
  weather.update();
  assert.equal(weather._maxSprites, 60);
  assert.equal(weather._sprites.filter(sprite => sprite.visible).length, 60);
});

test("downscaled bitmap restores its logical size from HEAD headers", async () => {
  class Bitmap {
    constructor() {
      this._url = "https://g.game.local/session/s/asset/img/pictures/CG.png";
      this._image = { width: 4096, height: 2048, src: this._url };
      this._baseTexture = {
        resolution: 1,
        setRealSize(w, h, resolution) {
          this.width = w / resolution;
          this.height = h / resolution;
          this.resolution = resolution;
        },
      };
      this.loaded = false;
    }
    get width() {
      return this._image.width;
    }
    get height() {
      return this._image.height;
    }
    _onLoad() {
      this.loaded = true;
    }
  }
  const fetchCalls = [];
  const { sandbox, tick } = loadAsset({
    Bitmap,
    fetch: async (url, options) => {
      fetchCalls.push([url, options]);
      return {
        headers: {
          get: name =>
            ({
              "x-makerplay-original-width": "8192",
              "x-makerplay-original-height": "4096",
              "x-makerplay-downscaled-width": "4096",
              "x-makerplay-downscaled-height": "2048",
            })[name] || null,
        },
      };
    },
  });
  tick();
  const bitmap = new Bitmap();
  bitmap._onLoad();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0][1].method, "HEAD");
  assert.equal(bitmap.loaded, true);
  assert.equal(bitmap.width, 8192);
  assert.equal(bitmap.height, 4096);
  assert.equal(bitmap._baseTexture.resolution, 0.5);
  assert.equal(bitmap._baseTexture.width, 8192);
  assert.equal(sandbox.__makerplayPerfStats.downscaledBitmaps, 1);
});

test("small and spritesheet bitmaps load without a HEAD request", async () => {
  class Bitmap {
    constructor(url, width) {
      this._url = url;
      this._image = { width, height: width, src: url };
      this.loaded = false;
    }
    _onLoad() {
      this.loaded = true;
    }
  }
  let fetchCalls = 0;
  const { tick } = loadAsset({
    Bitmap,
    fetch: async () => {
      fetchCalls++;
      return { headers: { get: () => null } };
    },
  });
  tick();
  const small = new Bitmap("https://g/img/pictures/small.png", 800);
  small._onLoad();
  const sheet = new Bitmap("https://g/img/characters/Actor1.png", 4096);
  sheet._onLoad();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fetchCalls, 0);
  assert.equal(small.loaded, true);
  assert.equal(sheet.loaded, true);
});

test("static Terrax mask redraws only when a lighting field changes", () => {
  let redraws = 0;
  class Lightmask {
    _updateMask() {
      redraws++;
    }
  }
  const variables = {
    radius: 100,
    GetDaynightSpeed: () => 0,
    GetRadius() {
      return this.radius;
    },
    GetRadiusTarget() {
      return this.radius;
    },
    GetFire: () => false,
    GetPlayerColor: () => "#ffffff",
  };
  const player = { _realX: 3, _realY: 4, _direction: 2, isMoving: () => false };
  const { tick } = loadAsset({
    Lightmask,
    $gameVariables: variables,
    $gameMap: {
      mapId: () => 1,
      displayX: () => 0,
      displayY: () => 0,
      events: () => [],
    },
    $gamePlayer: player,
  });
  tick();
  const mask = new Lightmask();
  mask._updateMask();
  mask._updateMask();
  mask._updateMask();
  assert.equal(redraws, 1);
  variables.radius = 120;
  mask._updateMask();
  assert.equal(redraws, 2);
  player._direction = 4;
  mask._updateMask();
  assert.equal(redraws, 3);
  mask._updateMask();
  assert.equal(redraws, 3);
});

test("stand picture check throttles until actor state changes in place", () => {
  let checks = 0;
  class Sprite_StandPicture {
    constructor() {
      this._pictures = {
        _actor: { hp: 10, mp: 5, tp: 0, _states: [1] },
        isNeedUpdatePicture() {
          checks++;
          return true;
        },
      };
    }
    update() {
      return this._pictures.isNeedUpdatePicture();
    }
  }
  const graphics = { frameCount: 0 };
  const { tick } = loadAsset({ Sprite_StandPicture, Graphics: graphics });
  tick();
  const sprite = new Sprite_StandPicture();
  assert.equal(sprite.update(), true);
  graphics.frameCount = 1;
  assert.equal(sprite.update(), false);
  // In-place state list mutation is a change, not a cache hit.
  sprite._pictures._actor._states.push(2);
  assert.equal(sprite.update(), true);
  graphics.frameCount = 2;
  assert.equal(sprite.update(), false);
  sprite._pictures._actor.hp = 9;
  assert.equal(sprite.update(), true);
  // Unchanged state still rechecks after the throttle interval.
  graphics.frameCount = 12;
  assert.equal(sprite.update(), true);
  assert.equal(checks, 4);
});
