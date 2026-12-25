// MakerPlay hold-to-skip-dialog, split out of cheat-bridge.js: it is the
// one cheat flag that is on by default, so it must work from boot without
// compiling the full 39 KiB cheat bridge. The full bridge loads lazily on
// the first cheat command / non-default flag and wraps the same methods
// again; both wrappers only set _showFast/_waitCount or OR isTriggered,
// so stacking them is harmless. The shared on/off state lives in
// __makerplayHoldToSkipDialog, which the host and the full bridge update.
(() => {
  "use strict";
  if (globalThis.__makerplayDialogSkipBridge) return;
  globalThis.__makerplayDialogSkipBridge = true;
  if (typeof globalThis.__makerplayHoldToSkipDialog !== "boolean") {
    globalThis.__makerplayHoldToSkipDialog = true;
  }
  const held = () => {
    if (!globalThis.__makerplayHoldToSkipDialog || !globalThis.Input) return false;
    const pressed = key => typeof Input.isPressed === "function" && Input.isPressed(key);
    return pressed("ok") || pressed("cancel") || pressed("shift") || pressed("escape");
  };
  const install = () => {
    const proto = globalThis.Window_Message && Window_Message.prototype;
    if (!proto) return false;
    let ready = false;
    if (typeof proto.updateShowFast === "function") {
      const original = proto.updateShowFast;
      if (proto.__makerplayDialogSkipShowFast !== original) {
        const wrapper = function () {
          if (held()) this._showFast = true;
          return original.call(this);
        };
        proto.updateShowFast = wrapper;
        Object.defineProperty(proto, "__makerplayDialogSkipShowFast", {
          value: wrapper,
          writable: true,
        });
      }
      ready = true;
    }
    if (typeof proto.updateWait === "function") {
      const original = proto.updateWait;
      if (proto.__makerplayDialogSkipWait !== original) {
        const wrapper = function () {
          if (held()) {
            this._waitCount = 0;
            return false;
          }
          return original.call(this);
        };
        proto.updateWait = wrapper;
        Object.defineProperty(proto, "__makerplayDialogSkipWait", {
          value: wrapper,
          writable: true,
        });
      }
      ready = true;
    }
    if (typeof proto.isTriggered === "function") {
      const original = proto.isTriggered;
      if (proto.__makerplayDialogSkipTriggered !== original) {
        const wrapper = function () {
          return held() || original.call(this);
        };
        proto.isTriggered = wrapper;
        Object.defineProperty(proto, "__makerplayDialogSkipTriggered", {
          value: wrapper,
          writable: true,
        });
      }
      ready = true;
    }
    return ready;
  };
  if (!install()) {
    let attempts = 0;
    const timer = setInterval(() => {
      attempts += 1;
      if (install() || attempts >= 400) clearInterval(timer);
    }, 50);
  }
})();
