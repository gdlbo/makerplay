(function(root) {
  "use strict";
  // --- runtime bootstrap ------------------------------------------------------------------
  // The runtime is shipped as the files in this directory concatenated into ONE function body, in
  // the order declared by RuntimeScriptAssets.COMMON_JS_PARTS (this file opens it, loader.js
  // closes it), so every file shares a single scope. This one owns the native bridge plumbing
  // and the module registry that require() reads from.

  if (typeof root.require === "function" && root.require.__makerplayCommonJs) return;
  var bridge = root.makerplayNodeNative;
  if (!bridge || typeof bridge.transact !== "function") return;
  var asyncBridge = root.makerplayNodeAsyncNative;
  var token = __MAKERPLAY_NODE_TOKEN__;
  // Set by the native side from the WebView WEB_MESSAGE_ARRAY_BUFFER
  // feature; without it async payloads stay on the JSON+base64 protocol.
  var arrayBufferSupported = __MAKERPLAY_ARRAY_BUFFER__ === true;
  var compatConfig = root.__makerplayRuntimeConfig || {};
  var nwJsApiEnabled = compatConfig.nwJsApiEnabled !== false;
  var externalModulesEnabled = compatConfig.externalModulesEnabled !== false;
  var nextRequestId = 1;
  var pendingAsync = new Map();
  var queuedAsync = [];
  var pendingAsyncChars = 0;
  var MAX_PENDING_ASYNC = 64;
  var MAX_QUEUED_ASYNC = 1024;
  // Bounds the payload bytes a game can keep in flight, mirroring the native queue budget.
  var MAX_ASYNC_CHARS = 32 * 1024 * 1024;

  // Map a native failure reason onto an errno-style Error (missing -> ENOENT, zdata -> Z_DATA_ERROR, ...).
  function nodeError(op, path, reason) {
    var error = new Error("Node compatibility operation failed: " + op + " " + path + " (" + reason + ")");
    error.code = reason === "unsupported" ? "ENOSYS" : reason === "forbidden" ? "EACCES" : reason === "busy" ? "EBUSY" : reason === "invalid" ? "EINVAL" : reason === "exists" ? "EEXIST" : reason === "closed" ? "EBADF" : reason === "notdir" ? "ENOTDIR" : reason === "isdir" ? "EISDIR" : reason === "notempty" ? "ENOTEMPTY" : reason === "zdata" ? "Z_DATA_ERROR" : reason === "zlimit" ? "ERR_BUFFER_TOO_LARGE" : "ENOENT";
    error.path = path;
    error.syscall = op;
    return error;
  }

  // Synchronous bridge call: one JSON request/response through the Java interface.
  function transact(op, path, data, target, extra) {
    var request = Object.assign({ v: 1, id: "node-" + nextRequestId++, op: op, path: path }, extra || {});
    if (data !== undefined) request.data = data;
    if (target !== undefined) request.target = target;
    var response = JSON.parse(bridge.transact(token, JSON.stringify(request)));
    if (!response || response.ok !== true) {
      var reason = response && response.error ? response.error : "invalid-response";
      throw nodeError(op, path, reason);
    }
    return response.data;
  }

  // Raw-text synchronous calls: file text crosses as a plain string framed
  // by a sentinel prefix (see RawBridgeSentinel on the native side), so a
  // payload that itself starts with the prefix stays unambiguous and an
  // error is prefix + reason code. Bridges without the raw methods (older
  // native side) fall back to the JSON+base64 transaction.
  var RAW_OK = "\uffffmp1:ok:";
  var RAW_ERROR = "\uffffmp1:err:";
  function rawTextResult(op, path, value) {
    if (typeof value === "string") {
      if (value.indexOf(RAW_ERROR) === 0)
        throw nodeError(op, path, value.slice(RAW_ERROR.length) || "invalid");
      if (value.indexOf(RAW_OK) === 0) return value.slice(RAW_OK.length);
    }
    throw nodeError(op, path, "invalid-response");
  }
  function readTextSync(path) {
    if (typeof bridge.readText === "function")
      return rawTextResult("read", path, bridge.readText(token, path));
    return Buffer.from(transact("read", path), "base64").toString("utf8");
  }
  function writeTextSync(path, text, append) {
    if (typeof bridge.writeText === "function") {
      rawTextResult(append ? "append" : "write", path, bridge.writeText(token, path, text, !!append));
      return;
    }
    transact(append ? "append" : "write", path, Buffer.from(text, "utf8").toString("base64"));
  }
  function existsSyncRaw(path) {
    if (typeof bridge.exists === "function") return bridge.exists(token, path) === 1;
    return !!transact("exists", path);
  }

  // Asynchronous bridge call, queued and paced below so a game cannot flood the native side.
  function asyncTransact(op, path, data, target, extra) {
    if (!asyncBridge || typeof asyncBridge.postMessage !== "function") {
      return Promise.reject(nodeError(op, path, "unsupported"));
    }
    var size = (data === undefined ? 0 : String(data).length) + String(path).length;
    if (queuedAsync.length >= MAX_QUEUED_ASYNC || pendingAsyncChars + size > MAX_ASYNC_CHARS) {
      return Promise.reject(nodeError(op, path, "busy"));
    }
    var id = "node-async-" + nextRequestId++;
    var request = Object.assign({ v: 1, id: id, op: op, path: path }, extra || {});
    if (data !== undefined) request.data = data;
    if (target !== undefined) request.target = target;
    return new Promise(function(resolve, reject) {
      pendingAsyncChars += size;
      queuedAsync.push({ id: id, request: request, resolve: resolve, reject: reject, op: op, path: path, size: size });
      pumpAsync();
    });
  }

  // Binary asynchronous call: the frame is a one-line JSON header, a '\n'
  // byte and the raw payload, posted as an ArrayBuffer so byte payloads
  // skip base64 and JSON escaping entirely. Resolves with the response
  // payload bytes (empty for writes). Without ArrayBuffer support the same
  // call runs over the string protocol with a base64 payload.
  var BINARY_RESPONSE_OPS = { read: 1, readRange: 1, hash: 1, zlib: 1 };
  function asyncBinaryTransact(op, path, bytes, extra) {
    if (!arrayBufferSupported) {
      var data = bytes == null ? undefined : base64FromBytes(bytes);
      return asyncTransact(op, path, data, undefined, extra).then(function(value) {
        return BINARY_RESPONSE_OPS[op] ? bytesFromBase64(value) : new Uint8Array(0);
      });
    }
    if (!asyncBridge || typeof asyncBridge.postMessage !== "function") {
      return Promise.reject(nodeError(op, path, "unsupported"));
    }
    var payload = bytes == null ? null : bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    var size = (payload ? payload.length : 0) + String(path).length;
    if (queuedAsync.length >= MAX_QUEUED_ASYNC || pendingAsyncChars + size > MAX_ASYNC_CHARS) {
      return Promise.reject(nodeError(op, path, "busy"));
    }
    var id = "node-async-" + nextRequestId++;
    var request = Object.assign({ v: 2, id: id, op: op, path: path }, extra || {});
    return new Promise(function(resolve, reject) {
      pendingAsyncChars += size;
      queuedAsync.push({
        id: id, request: request, binary: payload, binaryMode: true,
        resolve: resolve, reject: reject, op: op, path: path, size: size,
      });
      pumpAsync();
    });
  }
  var FRAME_ENCODER = typeof TextEncoder === "function" ? new TextEncoder() : null;
  var FRAME_DECODER = typeof TextDecoder === "function" ? new TextDecoder("utf-8") : null;
  function binaryFrame(call) {
    var header = FRAME_ENCODER.encode(JSON.stringify(call.request) + "\n");
    var payload = call.binary || new Uint8Array(0);
    var frame = new Uint8Array(header.length + payload.length);
    frame.set(header, 0);
    frame.set(payload, header.length);
    return frame.buffer;
  }
  // The feature flag said ArrayBuffer works but posting one threw: resend
  // this call once over the string protocol under the same id.
  function postBinaryFallback(call) {
    var request = Object.assign({}, call.request, { v: 1 });
    if (call.binary) request.data = base64FromBytes(call.binary);
    asyncBridge.postMessage(JSON.stringify(request));
  }

  // Resolve or reject one async call and release its queued byte budget.
  function settleAsync(call, error, value) {
    pendingAsyncChars = Math.max(0, pendingAsyncChars - (call.size || 0));
    if (error) call.reject(error);
    else call.resolve(value);
  }

  // Post queued calls while staying inside the pending and in-flight byte limits.
  function pumpAsync() {
    while (pendingAsync.size < MAX_PENDING_ASYNC && queuedAsync.length > 0) {
      var call = queuedAsync.shift();
      pendingAsync.set(call.id, call);
      try {
        if (call.binaryMode) {
          try { asyncBridge.postMessage(binaryFrame(call)); }
          catch (_) { postBinaryFallback(call); }
        } else {
          asyncBridge.postMessage(JSON.stringify(call.request));
        }
      } catch (error) {
        pendingAsync.delete(call.id);
        settleAsync(call, error);
      }
    }
  }

  if (asyncBridge) asyncBridge.onmessage = function(event) {
    if (event.data instanceof ArrayBuffer) {
      var bytes = new Uint8Array(event.data);
      var headerEnd = bytes.indexOf(10);
      if (headerEnd < 0 || !FRAME_DECODER) return;
      var header;
      try { header = JSON.parse(FRAME_DECODER.decode(bytes.subarray(0, headerEnd))); }
      catch (_) { return; }
      var binaryCall = pendingAsync.get(header && header.id);
      if (!binaryCall) return;
      pendingAsync.delete(header.id);
      if (header.ok === true) settleAsync(binaryCall, null, bytes.subarray(headerEnd + 1));
      else settleAsync(binaryCall, nodeError(binaryCall.op, binaryCall.path, header.error || "invalid-response"));
      pumpAsync();
      return;
    }
    var response;
    try { response = JSON.parse(event.data); } catch (_) { return; }
    var call = pendingAsync.get(response && response.id);
    if (!call) return;
    pendingAsync.delete(response.id);
    if (response.ok === true) {
      // A binary call resent over the string protocol gets base64 back.
      var value = call.binaryMode
        ? BINARY_RESPONSE_OPS[call.op] ? bytesFromBase64(response.data) : new Uint8Array(0)
        : response.data;
      settleAsync(call, null, value);
    } else settleAsync(call, nodeError(call.op, call.path, response.error || "invalid-response"));
    pumpAsync();
  };

  // Module registry used by require() (no prototype, so ids such as "constructor" stay safe).
  var builtins = Object.create(null);
  // Register a module under its require() id.
  function defineBuiltin(name, value) { builtins[name] = value; }
