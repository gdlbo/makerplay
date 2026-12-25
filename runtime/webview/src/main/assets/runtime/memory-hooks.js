(function () {
  "use strict";

  function trimSceneCaches() {
    try {
      if (globalThis.ImageManager && typeof ImageManager.clear === "function") {
        ImageManager.clear();
      }
    } catch (error) {
      /* corescript may not be installed yet */
    }
    try {
      var utils = globalThis.PIXI && PIXI.utils;
      if (utils && typeof utils.clearTextureCache === "function") {
        utils.clearTextureCache();
      }
    } catch (error) {
      /* Pixi is optional on some boots */
    }
    try {
      if (typeof globalThis.__makerplayResetPerfCaches === "function") {
        globalThis.__makerplayResetPerfCaches();
      }
    } catch (error) {
      /* performance script may be disabled */
    }
  }

  globalThis.__makerplayTrimSceneCaches = trimSceneCaches;

  function stabilizeFonts() {
    var manager = globalThis.FontManager;
    if (manager && !manager.__makerplayFontStable && typeof manager.load === "function") {
      var original = manager.load;
      var seen = Object.create(null);
      manager.load = function (family) {
        var key = String(family || "");
        if (key && seen[key]) return;
        if (key) seen[key] = true;
        return original.apply(this, arguments);
      };
      manager.__makerplayFontStable = true;
    }
  }

  function hook(owner, name) {
    if (!owner || typeof owner[name] !== "function" || owner[name].__makerplayMemoryHook) return;
    var original = owner[name];
    var wrapped = function () {
      var result = original.apply(this, arguments);
      trimSceneCaches();
      return result;
    };
    wrapped.__makerplayMemoryHook = true;
    owner[name] = wrapped;
  }

  var iconRefreshWaiters = typeof WeakMap === "function" ? new WeakMap() : null;

  function hookDrawIcon() {
    var base = globalThis.Window_Base;
    if (!base || !base.prototype || typeof base.prototype.drawIcon !== "function") return;
    if (base.prototype.drawIcon.__makerplayIconHook) return;
    var original = base.prototype.drawIcon;
    var wrapped = function () {
      var result = original.apply(this, arguments);
      var bitmap = null;
      try {
        if (globalThis.ImageManager && typeof ImageManager.loadSystem === "function") {
          bitmap = ImageManager.loadSystem("IconSet");
        }
      } catch (error) {
        bitmap = null;
      }
      var ready = !bitmap ||
        (typeof bitmap.isReady === "function" ? bitmap.isReady() : bitmap.width > 0);
      if (!ready && typeof bitmap.addLoadListener === "function" &&
          this && typeof this.refresh === "function") {
        var waiters = iconRefreshWaiters && iconRefreshWaiters.get(bitmap);
        if (!waiters) {
          waiters = typeof WeakSet === "function" ? new WeakSet() : null;
          if (iconRefreshWaiters && waiters) iconRefreshWaiters.set(bitmap, waiters);
        }
        var owner = this;
        var pending = waiters ? waiters.has(owner) : owner.__makerplayIconSetPending === bitmap;
        if (!pending) {
          if (waiters) waiters.add(owner);
          else owner.__makerplayIconSetPending = bitmap;
          bitmap.addLoadListener(function () {
            if (waiters) waiters.delete(owner);
            else if (owner.__makerplayIconSetPending === bitmap) {
              delete owner.__makerplayIconSetPending;
            }
            try {
              owner.refresh();
            } catch (error) {
              /* window may already be disposed */
            }
          });
        }
      }
      return result;
    };
    wrapped.__makerplayIconHook = true;
    base.prototype.drawIcon = wrapped;
  }

  function install() {
    stabilizeFonts();
    hookDrawIcon();
    if (globalThis.Scene_Base && Scene_Base.prototype) hook(Scene_Base.prototype, "terminate");
    if (globalThis.SceneManager) {
      hook(SceneManager, "goto");
      hook(SceneManager, "push");
      hook(SceneManager, "pop");
    }
  }

  install();
  var tries = 0;
  var timer = setInterval(function () {
    install();
    tries += 1;
    var iconHooked = !globalThis.Window_Base || !Window_Base.prototype ||
      (Window_Base.prototype.drawIcon && Window_Base.prototype.drawIcon.__makerplayIconHook);
    var hooked = iconHooked &&
      globalThis.SceneManager && SceneManager.goto && SceneManager.goto.__makerplayMemoryHook;
    if (hooked || tries > 40) clearInterval(timer);
  }, 250);
})();
