(function () {
  "use strict";

  const intervalFrames = 10;
  let stateRevision = 0;

  function installFrameTextCache() {
    // Reuse identical escape expansions within one frame; dynamic values refresh next frame
    const manager = globalThis.PluginManagerEx;
    if (
      !manager ||
      manager.__makerplayFrameTextCache ||
      typeof manager.convertEscapeCharactersEx !== "function"
    ) {
      return false;
    }
    const original = manager.convertEscapeCharactersEx;
    let cacheFrame = -1;
    let cache = new Map();
    manager.convertEscapeCharactersEx = function (text, data) {
      // A frame-local cache cannot retain an old variable, actor, or party value
      if (data != null) return original.apply(this, arguments);
      const frame = globalThis.Graphics ? Graphics.frameCount : -1;
      if (frame !== cacheFrame) {
        cacheFrame = frame;
        cache = new Map();
      }
      const key = String(text);
      if (cache.has(key)) return cache.get(key);
      const result = original.apply(this, arguments);
      cache.set(key, result);
      return result;
    };
    Object.defineProperty(manager, "__makerplayFrameTextCache", { value: true });
    return true;
  }

  function installTextColorCache() {
    // Color indexes are stable between windowskin changes, avoiding repeated canvas reads
    const windowBase = globalThis.Window_Base;
    if (
      !windowBase ||
      windowBase.prototype.__makerplayTextColorCache ||
      typeof windowBase.prototype.textColor !== "function"
    ) {
      return false;
    }
    const originalTextColor = windowBase.prototype.textColor;
    const originalLoadWindowskin = windowBase.prototype.loadWindowskin;
    const colors = new Map();
    const maxColors = 64;
    globalThis.__makerplayResetPerfCaches = function () {
      colors.clear();
    };
    windowBase.prototype.textColor = function (index) {
      if (colors.has(index)) return colors.get(index);
      const color = originalTextColor.apply(this, arguments);
      if (colors.size >= maxColors) colors.clear();
      colors.set(index, color);
      return color;
    };
    if (typeof originalLoadWindowskin === "function") {
      windowBase.prototype.loadWindowskin = function () {
        colors.clear();
        return originalLoadWindowskin.apply(this, arguments);
      };
    }
    Object.defineProperty(windowBase.prototype, "__makerplayTextColorCache", { value: true });
    return true;
  }

  function installWebGlCapabilityCache() {
    // WebGL capability cannot change during a page lifetime, so probe it only once
    const graphics = globalThis.Graphics;
    if (
      !graphics ||
      graphics.__makerplayWebGlCapabilityCache ||
      typeof graphics.hasWebGL !== "function"
    ) {
      return false;
    }
    const original = graphics.hasWebGL;
    let cached;
    graphics.hasWebGL = function () {
      if (cached === undefined) cached = Boolean(original.apply(this, arguments));
      return cached;
    };
    Object.defineProperty(graphics, "__makerplayWebGlCapabilityCache", { value: true });
    return true;
  }

  function installStaticTerraxMaskCache() {
    // Static Terrax maps do not need a full-screen mask redraw every frame
    const lightmask = globalThis.Lightmask;
    if (
      !lightmask ||
      lightmask.prototype.__makerplayTerraxMaskCache ||
      typeof lightmask.prototype._updateMask !== "function"
    ) {
      return false;
    }
    const original = lightmask.prototype._updateMask;
    lightmask.prototype._updateMask = function () {
      const variables = globalThis.$gameVariables;
      const map = globalThis.$gameMap;
      const player = globalThis.$gamePlayer;
      if (
        !variables ||
        !map ||
        !player ||
        typeof variables.GetDaynightSpeed !== "function" ||
        typeof variables.GetRadius !== "function" ||
        typeof variables.GetRadiusTarget !== "function" ||
        typeof variables.GetFire !== "function"
      ) {
        return original.apply(this, arguments);
      }
      const events = typeof map.events === "function" ? map.events() : [];
      const moving =
        (typeof player.isMoving === "function" && player.isMoving()) ||
        events.some(event => typeof event.isMoving === "function" && event.isMoving());
      const staticLighting =
        variables.GetDaynightSpeed() <= 0 &&
        variables.GetRadius() === variables.GetRadiusTarget() &&
        !variables.GetFire() &&
        !moving;
      if (!staticLighting) {
        this.__makerplayTerraxMaskKey = null;
        return original.apply(this, arguments);
      }
      const key = [
        map.mapId(),
        map.displayX(),
        map.displayY(),
        player._realX,
        player._realY,
        player._direction,
        variables.GetRadius(),
        variables.GetPlayerColor && variables.GetPlayerColor(),
        variables.GetFlashlight && variables.GetFlashlight(),
        variables.GetFlashlightLength && variables.GetFlashlightLength(),
        variables.GetFlashlightWidth && variables.GetFlashlightWidth(),
        variables.GetPlayerBrightness && variables.GetPlayerBrightness(),
      ].join("|");
      if (this.__makerplayTerraxMaskKey === key) return;
      this.__makerplayTerraxMaskKey = key;
      return original.apply(this, arguments);
    };
    Object.defineProperty(lightmask.prototype, "__makerplayTerraxMaskCache", { value: true });
    return true;
  }

  function observeStateChanges(prototype) {
    if (!prototype || prototype.__makerplayPerformanceObserved) return;
    const original = prototype.setValue;
    if (typeof original !== "function") return;
    Object.defineProperty(prototype, "__makerplayPerformanceObserved", { value: true });
    prototype.setValue = function () {
      stateRevision++;
      return original.apply(this, arguments);
    };
  }

  function stateKey(pictures) {
    const actor = pictures._actor;
    return [
      stateRevision,
      actor ? actor.hp : "",
      actor ? actor.mp : "",
      actor ? actor.tp : "",
      actor ? actor._states.join(",") : "",
      globalThis.$gameMessage && $gameMessage.isBusy(),
      globalThis.SceneManager && SceneManager._scene && SceneManager._scene.constructor.name,
    ].join("|");
  }

  function installStandPictureOptimization() {
    // CharacterPictureManager rechecks many layers every frame; throttle unchanged state
    observeStateChanges(globalThis.Game_Switches && Game_Switches.prototype);
    observeStateChanges(globalThis.Game_Variables && Game_Variables.prototype);
    const StandPicture = globalThis.Sprite_StandPicture;
    if (!StandPicture || StandPicture.prototype.__makerplayPerformanceOptimization) return false;

    const originalUpdate = StandPicture.prototype.update;
    StandPicture.prototype.update = function () {
      const pictures = this._pictures;
      if (pictures && !pictures.__makerplayPerformanceOptimization) {
        const originalNeedUpdate = pictures.isNeedUpdatePicture;
        if (typeof originalNeedUpdate === "function") {
          pictures.__makerplayPerformanceOptimization = true;
          pictures.isNeedUpdatePicture = function () {
            const key = stateKey(this);
            const frame = globalThis.Graphics ? Graphics.frameCount : 0;
            if (
              key !== this.__makerplayPerformanceState ||
              frame - (this.__makerplayPerformanceFrame || 0) >= intervalFrames
            ) {
              this.__makerplayPerformanceState = key;
              this.__makerplayPerformanceFrame = frame;
              return originalNeedUpdate.apply(this, arguments);
            }
            return false;
          };
        }
      }
      return originalUpdate.apply(this, arguments);
    };
    Object.defineProperty(StandPicture.prototype, "__makerplayPerformanceOptimization", {
      value: true,
    });
    return true;
  }


  const runtimeConfig = globalThis.__makerplayRuntimeConfig || {};
  const bitmapDownscaleCap =
    typeof runtimeConfig.bitmapDownscaleCap === "number" && runtimeConfig.bitmapDownscaleCap > 0
      ? runtimeConfig.bitmapDownscaleCap
      : 4096;
  const perfStats = { downscaledBitmaps: 0, culledCharacterFrames: 0, hiddenUpperLayers: 0 };
  globalThis.__makerplayPerfStats = perfStats;

  function installDevicePixelRatioCap() {
    // A backing store above 1x multiplies fill rate and texture memory for
    // pixel-art games that are upscaled to the screen anyway. This runs at
    // document start, before Pixi or Graphics read the ratio.
    try {
      const original = globalThis.devicePixelRatio;
      if (typeof original !== "number" || original <= 1) return;
      globalThis.__makerplayDevicePixelRatio = original;
      Object.defineProperty(globalThis, "devicePixelRatio", {
        configurable: true,
        get: () => 1,
      });
    } catch (error) {
      /* a frozen window object keeps the platform ratio */
    }
  }
  installDevicePixelRatioCap();

  function installTextureGc() {
    // Pixi defaults keep idle textures for 3600 frames and check every 600;
    // on a phone that is a minute of dead VRAM. 600/120 frees far sooner.
    const pixi = globalThis.PIXI;
    if (!pixi || pixi.__makerplayTextureGc) return false;
    try {
      if (pixi.settings) {
        pixi.settings.GC_MAX_IDLE = 600;
        pixi.settings.GC_MAX_CHECK_COUNT = 120;
        if (pixi.settings.RESOLUTION > 1) pixi.settings.RESOLUTION = 1;
        if (pixi.GC_MODES && pixi.GC_MODES.AUTO != null) {
          pixi.settings.GC_MODE = pixi.GC_MODES.AUTO;
        }
      }
      const graphics = globalThis.Graphics;
      const renderer = graphics && graphics._renderer;
      if (!renderer) return false; // retry until the renderer exists
      const gc =
        renderer.textureGC ||
        (renderer.plugins && renderer.plugins.texture && renderer.plugins.texture._gc) ||
        null;
      if (gc) {
        if ("maxIdle" in gc) gc.maxIdle = 600;
        if ("checkCountMax" in gc) gc.checkCountMax = 120;
      }
      if (typeof renderer.resolution === "number" && renderer.resolution > 1) {
        renderer.resolution = 1;
        if (typeof renderer.resize === "function" && graphics.width > 0) {
          renderer.resize(graphics.width, graphics.height);
        }
      }
    } catch (error) {
      return false;
    }
    Object.defineProperty(pixi, "__makerplayTextureGc", { value: true });
    return true;
  }

  function upperLayerHasTiles(tilemap) {
    const data = tilemap._mapData;
    const flags = tilemap._flags || tilemap.flags;
    const map = globalThis.$gameMap;
    const width =
      tilemap._mapWidth || (map && typeof map.width === "function" ? map.width() : 0);
    const height =
      tilemap._mapHeight || (map && typeof map.height === "function" ? map.height() : 0);
    if (!data || !width || !height || data.length < width * height * 4) return true;
    const layerSize = width * height;
    for (let z = 0; z < 4; z++) {
      const base = z * layerSize;
      for (let i = 0; i < layerSize; i++) {
        const tileId = data[base + i];
        // Layers 2-3 draw above characters; star-flagged tiles do too.
        if (tileId > 0 && (z >= 2 || (flags && flags[tileId] & 0x10))) return true;
      }
    }
    return false;
  }

  function updateUpperLayerVisibility(tilemap, frame) {
    const upper = tilemap._upperLayer;
    if (!upper) return;
    // Plugins can rewrite map data at runtime, so recheck periodically
    // instead of trusting the first scan for the whole map visit.
    if (
      tilemap.__makerplayUpperCheckedFrame != null &&
      frame - tilemap.__makerplayUpperCheckedFrame < 60
    ) {
      return;
    }
    tilemap.__makerplayUpperCheckedFrame = frame;
    if (!upperLayerHasTiles(tilemap)) {
      if (!tilemap.__makerplayUpperHidden) perfStats.hiddenUpperLayers++;
      upper.visible = false;
      tilemap.__makerplayUpperHidden = true;
    } else if (tilemap.__makerplayUpperHidden) {
      upper.visible = true;
      tilemap.__makerplayUpperHidden = false;
    }
  }

  function installTilemapOptimization() {
    const Tilemap = globalThis.Tilemap;
    if (
      !Tilemap ||
      Tilemap.prototype.__makerplayTilemapOptimization ||
      typeof Tilemap.prototype.update !== "function"
    ) {
      return false;
    }
    const original = Tilemap.prototype.update;
    let frame = 0;
    Tilemap.prototype.update = function () {
      frame++;
      const before = this.animationCount;
      const result = original.apply(this, arguments);
      // Animated tiles repaint when the animation frame flips; advancing
      // the counter every second frame halves that repaint rate. Scroll
      // origin handling in the original update still runs every frame.
      if (
        frame % 2 === 0 &&
        typeof before === "number" &&
        this.animationCount === before + 1
      ) {
        this.animationCount = before;
      }
      updateUpperLayerVisibility(this, frame);
      return result;
    };
    Object.defineProperty(Tilemap.prototype, "__makerplayTilemapOptimization", {
      value: true,
    });
    return true;
  }

  function installCharacterCulling() {
    const SpriteCharacter = globalThis.Sprite_Character;
    if (
      !SpriteCharacter ||
      SpriteCharacter.prototype.__makerplayCharacterCulling ||
      typeof SpriteCharacter.prototype.update !== "function"
    ) {
      return false;
    }
    const original = SpriteCharacter.prototype.update;
    SpriteCharacter.prototype.update = function () {
      const character = this._character;
      const graphics = globalThis.Graphics;
      if (
        character &&
        graphics &&
        graphics.width > 0 &&
        typeof character.screenX === "function" &&
        typeof character.screenY === "function"
      ) {
        const x = character.screenX();
        const y = character.screenY();
        const marginX = Math.max(96, this.width || 0);
        const marginY = Math.max(96, this.height || 0);
        if (
          x < -marginX ||
          x > graphics.width + marginX ||
          y < -marginY ||
          y > graphics.height + 96
        ) {
          // Plugins wrapping update() may read patternWidth/Height after
          // it returns, so a culled sprite still needs its bitmap set up
          // (and kept current when its page/image changes off-screen).
          if (typeof this.updateBitmap === "function") {
            try {
              this.updateBitmap();
            } catch (e) {
              // A broken bitmap setup must not break the frame loop.
            }
          }
          this.visible = false;
          perfStats.culledCharacterFrames++;
          return;
        }
      }
      return original.apply(this, arguments);
    };
    // Last line of defence: pattern size reads must not throw on a sprite
    // whose bitmap was never set up (culled before its first update, or a
    // plugin reading it before any update ran).
    for (const name of ["patternWidth", "patternHeight"]) {
      const pattern = SpriteCharacter.prototype[name];
      if (typeof pattern !== "function") continue;
      SpriteCharacter.prototype[name] = function () {
        if (!this.bitmap && typeof this.updateBitmap === "function") {
          try {
            this.updateBitmap();
          } catch (e) {
            // Fall through to the guarded call below.
          }
        }
        try {
          return pattern.apply(this, arguments);
        } catch (e) {
          if (!this.bitmap) return 0;
          throw e;
        }
      };
    }
    Object.defineProperty(SpriteCharacter.prototype, "__makerplayCharacterCulling", {
      value: true,
    });
    return true;
  }

  function installAudioErrorThrottle() {
    // checkErrors runs every frame but only surfaces load failures; half a
    // second of delay is invisible and saves the per-frame scan.
    const manager = globalThis.AudioManager;
    if (
      !manager ||
      manager.__makerplayAudioErrorThrottle ||
      typeof manager.checkErrors !== "function"
    ) {
      return false;
    }
    const original = manager.checkErrors;
    let calls = 0;
    manager.checkErrors = function () {
      calls++;
      if (calls % 30 !== 1) return;
      return original.apply(this, arguments);
    };
    Object.defineProperty(manager, "__makerplayAudioErrorThrottle", { value: true });
    return true;
  }

  function installWeatherCap() {
    const Weather = globalThis.Weather;
    if (
      !Weather ||
      Weather.prototype.__makerplayWeatherCap ||
      typeof Weather.prototype.update !== "function"
    ) {
      return false;
    }
    const original = Weather.prototype.update;
    Weather.prototype.update = function () {
      if (typeof this._maxSprites === "number" && this._maxSprites > 60) {
        this._maxSprites = 60;
      }
      const result = original.apply(this, arguments);
      if (Array.isArray(this._sprites) && this._sprites.length > 60) {
        for (let i = 60; i < this._sprites.length; i++) {
          this._sprites[i].visible = false;
        }
      }
      return result;
    };
    Object.defineProperty(Weather.prototype, "__makerplayWeatherCap", { value: true });
    return true;
  }

  function applyDownscaleCompensation(bitmap, originalWidth, originalHeight, width, height) {
    // The native side served a smaller texture; restoring the logical size
    // keeps picture scale and parallax wrapping in original coordinates.
    try {
      const baseTexture = bitmap._baseTexture;
      if (baseTexture) {
        const scale = width / originalWidth;
        baseTexture.resolution = scale;
        if (typeof baseTexture._updateDimensions === "function") {
          baseTexture._updateDimensions();
        } else if (typeof baseTexture.setRealSize === "function") {
          baseTexture.setRealSize(width, height, scale);
        } else if (typeof baseTexture.update === "function") {
          baseTexture.update();
        }
      }
      Object.defineProperty(bitmap, "width", {
        configurable: true,
        get: () => originalWidth,
      });
      Object.defineProperty(bitmap, "height", {
        configurable: true,
        get: () => originalHeight,
      });
      bitmap.__makerplayDownscale = { originalWidth, originalHeight, width, height };
      perfStats.downscaledBitmaps++;
    } catch (error) {
      /* the smaller texture still renders without compensation */
    }
  }

  function installDownscaledBitmapCompensation() {
    const Bitmap = globalThis.Bitmap;
    if (
      !Bitmap ||
      Bitmap.prototype.__makerplayDownscaleCompensation ||
      typeof Bitmap.prototype._onLoad !== "function"
    ) {
      return false;
    }
    const original = Bitmap.prototype._onLoad;
    Bitmap.prototype._onLoad = function () {
      const bitmap = this;
      const args = arguments;
      const image = bitmap._image;
      const url = String(bitmap._url || (image && image.src) || "");
      const width = image ? image.width : 0;
      const height = image ? image.height : 0;
      const eligible =
        /img\/(parallaxes|pictures|titles1|titles2|battlebacks1|battlebacks2)\//i.test(url);
      // Downscaled textures land near the cap; anything smaller was served
      // untouched and must not pay for a HEAD request.
      if (
        !eligible ||
        Math.max(width, height) < bitmapDownscaleCap * 0.75 ||
        typeof fetch !== "function"
      ) {
        return original.apply(bitmap, args);
      }
      fetch(url, { method: "HEAD" })
        .then(response => {
          const originalWidth = Number(
            response.headers.get("x-makerplay-original-width"),
          );
          const originalHeight = Number(
            response.headers.get("x-makerplay-original-height"),
          );
          const downscaledWidth = Number(
            response.headers.get("x-makerplay-downscaled-width"),
          );
          const downscaledHeight = Number(
            response.headers.get("x-makerplay-downscaled-height"),
          );
          const result = original.apply(bitmap, args);
          if (
            originalWidth > downscaledWidth &&
            downscaledWidth > 0 &&
            originalHeight > 0 &&
            downscaledHeight > 0
          ) {
            applyDownscaleCompensation(
              bitmap,
              originalWidth,
              originalHeight,
              downscaledWidth,
              downscaledHeight,
            );
          }
          return result;
        })
        .catch(() => original.apply(bitmap, args));
    };
    Object.defineProperty(Bitmap.prototype, "__makerplayDownscaleCompensation", {
      value: true,
    });
    return true;
  }

  let attempts = 0;
  const timer = globalThis.setInterval(function () {
    installFrameTextCache();
    installTextColorCache();
    installWebGlCapabilityCache();
    installStaticTerraxMaskCache();
    installStandPictureOptimization();
    installTextureGc();
    installTilemapOptimization();
    installCharacterCulling();
    installAudioErrorThrottle();
    installWeatherCap();
    installDownscaledBitmapCompensation();
    attempts++;
    if (attempts >= 400) globalThis.clearInterval(timer);
  }, 50);
})();
