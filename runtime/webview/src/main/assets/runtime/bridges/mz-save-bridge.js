(() => {
  "use strict";
  const nativeBridge = globalThis.__MAKERPLAY_OBJECT_NAME__;
  if (!nativeBridge || globalThis.__makerplayMzSaveBridge) return;
  // Set by the native side from the WebView WEB_MESSAGE_ARRAY_BUFFER
  // feature; without it save payloads stay Base64 inside JSON.
  const arrayBufferSupported = __MAKERPLAY_ARRAY_BUFFER__ === true;
  const pending = new Map();
  let nextId = 1;
  let keys = new Set();

  nativeBridge.onmessage = event => {
    if (event.data instanceof ArrayBuffer) {
      const bytes = new Uint8Array(event.data);
      const headerEnd = bytes.indexOf(10);
      if (headerEnd < 0) return;
      let header;
      try {
        header = JSON.parse(new TextDecoder("utf-8").decode(bytes.subarray(0, headerEnd)));
      } catch (_) {
        return;
      }
      const call = pending.get(header && header.id);
      if (!call) return;
      pending.delete(header.id);
      if (header.ok) call.resolve(header.absent ? null : bytes.subarray(headerEnd + 1));
      else call.reject(new Error("Native save operation failed: " + (header.error || "unknown")));
      return;
    }
    let reply;
    try {
      reply = JSON.parse(event.data);
    } catch (_) {
      return;
    }
    const call = pending.get(reply.id);
    if (!call) return;
    pending.delete(reply.id);
    if (reply.ok) {
      // A binary call resent over the string protocol gets Base64 back.
      call.resolve(call.binary && reply.data != null ? binaryStringToBytes(atob(reply.data)) : reply.data);
    } else call.reject(new Error("Native save operation failed: " + (reply.error || "unknown")));
  };

  const request = (op, key, data) =>
    new Promise((resolve, reject) => {
      const id = "s" + nextId++;
      pending.set(id, { resolve, reject });
      try {
        nativeBridge.postMessage(JSON.stringify({ v: 1, id, op, key, data }));
      } catch (error) {
        pending.delete(id);
        reject(error);
      }
    });

  // The engine hands saves over as binary strings (one byte per char);
  // convert at the edges so the payload itself crosses as raw bytes.
  const binaryStringToBytes = text => {
    const bytes = new Uint8Array(text.length);
    for (let index = 0; index < text.length; index++) bytes[index] = text.charCodeAt(index) & 0xff;
    return bytes;
  };
  const bytesToBinaryString = bytes => {
    const parts = [];
    for (let index = 0; index < bytes.length; index += 0x8000) {
      parts.push(String.fromCharCode.apply(null, bytes.subarray(index, index + 0x8000)));
    }
    return parts.join("");
  };

  // Binary read/write: one-line JSON header, '\n', raw payload. Resolves
  // with the response payload bytes, or null for an absent save.
  const binaryRequest = (op, key, bytes) => {
    if (!arrayBufferSupported) {
      return request(op, key, bytes ? btoa(bytesToBinaryString(bytes)) : undefined).then(data =>
        data == null ? null : binaryStringToBytes(atob(data)),
      );
    }
    return new Promise((resolve, reject) => {
      const id = "s" + nextId++;
      pending.set(id, { resolve, reject, binary: true });
      try {
        const header = new TextEncoder().encode(JSON.stringify({ v: 2, id, op, key }) + "\n");
        const payload = bytes || new Uint8Array(0);
        const frame = new Uint8Array(header.length + payload.length);
        frame.set(header, 0);
        frame.set(payload, header.length);
        nativeBridge.postMessage(frame.buffer);
      } catch (_) {
        // The feature flag said ArrayBuffer works but posting one threw:
        // resend once over the string protocol under the same id.
        try {
          nativeBridge.postMessage(
            JSON.stringify({
              v: 1,
              id,
              op,
              key,
              data: bytes ? btoa(bytesToBinaryString(bytes)) : undefined,
            }),
          );
        } catch (error) {
          pending.delete(id);
          reject(error);
        }
      }
    });
  };

  const install = () => {
    const storage = globalThis.StorageManager;
    if (!storage || typeof storage.saveZip !== "function" || storage.__makerplayNative)
      return false;
    storage.__makerplayNative = true;
    storage.saveZip = (name, zip) =>
      binaryRequest("write", name, binaryStringToBytes(zip)).then(() => {
        keys.add(name);
      });
    storage.loadZip = name =>
      binaryRequest("read", name, null).then(data =>
        data == null ? null : bytesToBinaryString(data),
      );
    storage.remove = name =>
      request("delete", name).then(() => {
        keys.delete(name);
      });
    storage.exists = name => keys.has(name);
    storage.updateForageKeys = function () {
      this._forageKeysUpdated = false;
      return request("list")
        .then(names => {
          keys = new Set(names || []);
          this._forageKeys = [];
          this._forageKeysUpdated = true;
          return 0;
        })
        .catch(error => {
          this._forageKeysUpdated = true;
          throw error;
        });
    };

    const data = globalThis.DataManager;
    if (data && typeof data.saveGame === "function" && typeof data.saveGlobalInfo === "function") {
      let globalWrite = Promise.resolve();
      const saveGame = data.saveGame;
      data.saveGlobalInfo = function () {
        globalWrite = storage.saveObject("global", this._globalInfo);
        return globalWrite;
      };
      data.saveGame = function (savefileId) {
        return saveGame.call(this, savefileId).then(result => globalWrite.then(() => result));
      };
    }
    globalThis.__makerplayMzSaveBridge = true;
    return true;
  };

  if (!install()) {
    // StorageManager appears while the core scripts load, and the bridge
    // wants to win the race against the first save call, but a 0ms timer
    // spins the main thread for the whole boot. Back off 1ms -> 16ms:
    // the first checks stay near-instant, then it settles to a cheap poll
    // that stops as soon as the hook is in.
    let delay = 1;
    const retry = () => {
      if (install()) return;
      delay = Math.min(delay * 2, 16);
      setTimeout(retry, delay);
    };
    setTimeout(retry, delay);
    if (typeof document !== "undefined" && document.addEventListener) {
      document.addEventListener("DOMContentLoaded", () => install(), { once: true });
    }
  }
})();
