  // --- CommonJS loader + globals (closes the shared IIFE) ----------------------------------
  // require()/module resolution for game plugins, the global Node-ish surface, uncaught error
  // forwarding and teardown of the native bridge queues.
  // Module cache keyed by resolved /game path.
  var cache = Object.create(null);
  var resolutionCache = Object.create(null);
  function readText(path) { return fsModule.readFileSync(path, "utf8"); }
  // existsSync is true for directories too; a module candidate must be a file,
  // otherwise package.json/index resolution below is unreachable.
  function isFile(path) {
    try {
      return fsModule.statSync(path).isFile();
    } catch (_) {
      return false;
    }
  }
  // Resolve a request: exact name, .js/.json, package main, then index.
  function fileCandidate(path) {
    var candidates = [path, path + ".js", path + ".json"];
    for (var i = 0; i < candidates.length; i++) if (isFile(candidates[i])) return candidates[i];
    var packagePath = pathModule.join(path, "package.json");
    if (isFile(packagePath)) {
      var manifest = JSON.parse(readText(packagePath));
      if (manifest.main) {
        var main = fileCandidate(pathModule.join(path, manifest.main));
        if (main) return main;
      }
    }
    var indexes = [pathModule.join(path, "index.js"), pathModule.join(path, "index.json")];
    for (var j = 0; j < indexes.length; j++) if (isFile(indexes[j])) return indexes[j];
    return null;
  }

  // Builtin -> node: id; absolute -> /game; relative -> parent; else walk node_modules.
  function resolveRequest(id, parentFilename) {
    id = String(id);
    if (id.indexOf("node:") === 0) id = id.slice(5);
    if (Object.prototype.hasOwnProperty.call(builtins, id)) return "node:" + id;
    var parentDirectory = parentFilename ? pathModule.dirname(parentFilename) : "/game";
    var cacheKey = parentDirectory + "\n" + id;
    if (resolutionCache[cacheKey]) return resolutionCache[cacheKey];
    var resolved;
    if (id.charAt(0) === "/") resolved = fileCandidate(normalize(id));
    else if (id.indexOf("./") === 0 || id.indexOf("../") === 0) resolved = fileCandidate(pathModule.resolve(parentDirectory, id));
    else if (!externalModulesEnabled) {
      var externalError = new Error("Cannot find module '" + id + "'");
      externalError.code = "MODULE_NOT_FOUND";
      throw externalError;
    } else {
      var current = parentDirectory;
      while (current.indexOf("/game") === 0) {
        resolved = fileCandidate(pathModule.join(current, "node_modules", id));
        if (resolved) break;
        if (current === "/game") break;
        current = pathModule.dirname(current);
      }
    }
    if (!resolved || (resolved !== "/game" && resolved.indexOf("/game/") !== 0)) {
      var error = new Error("Cannot find module '" + id + "'"); error.code = "MODULE_NOT_FOUND"; throw error;
    }
    resolutionCache[cacheKey] = resolved;
    return resolved;
  }

  // Compile and run a module in the shared scope, caching it before execution.
  function load(id, parent) {
    var filename = resolveRequest(id, parent && parent.filename);
    if (filename.indexOf("node:") === 0) return builtins[filename.slice(5)];
    if (cache[filename]) return cache[filename].exports;
    var module = { id: filename, filename: filename, exports: {}, loaded: false, parent: parent || null, children: [] };
    cache[filename] = module;
    if (parent) parent.children.push(module);
    try {
      if (pathModule.extname(filename) === ".json") module.exports = JSON.parse(readText(filename));
      else {
        var localRequire = makeRequire(module);
        module.require = localRequire;
        module.paths = localRequire.resolve.paths(filename);
        var wrapper = new Function("exports", "require", "module", "__filename", "__dirname", readText(filename) + "\n//# sourceURL=" + filename);
        wrapper.call(module.exports, module.exports, localRequire, module, filename, pathModule.dirname(filename));
      }
      module.loaded = true;
      return module.exports;
    } catch (error) {
      delete cache[filename];
      throw error;
    }
  }

  // Build a require() bound to a module, with resolve/cache/main like Node.
  function makeRequire(parent) {
    function require(id) { return load(id, parent); }
    require.resolve = function(id) { return resolveRequest(id, parent && parent.filename); };
    require.resolve.paths = function(id) {
      if (!externalModulesEnabled) return [];
      if (Object.prototype.hasOwnProperty.call(builtins, String(id).replace(/^node:/, ""))) return null;
      var paths = [], current = parent && parent.filename ? pathModule.dirname(parent.filename) : "/game";
      while (current.indexOf("/game") === 0) {
        paths.push(pathModule.join(current, "node_modules"));
        if (current === "/game") break;
        current = pathModule.dirname(current);
      }
      return paths;
    };
    require.cache = cache;
    require.main = mainModule;
    require.__makerplayCommonJs = true;
    return require;
  }
  // The document itself plays the entry-module role (index.html).
  var mainModule = { id: ".", filename: "/game/index.html", exports: {}, loaded: true, parent: null, children: [], paths: ["/game/node_modules"] };
  processModule.mainModule = mainModule;
  var globalRequire = makeRequire(mainModule);
  mainModule.require = globalRequire;
  // Browser scripts are not the CommonJS entry module. This keeps CLI-only
  // plugin branches such as `require.main === module` from running in WebView.
  globalRequire.main = undefined;
  defineBuiltin("module", { createRequire: function(filename) { return makeRequire({ id: filename, filename: filename, exports: {}, loaded: true, parent: null, children: [] }); }, builtinModules: Object.keys(builtins) });

  root.require = globalRequire;
  root.process = root.process || processModule;
  root.Buffer = root.Buffer || Buffer;
  if (nwJsApiEnabled) root.nw = root.nw || nwGui;
  root.global = root;
  root.__dirname = root.__dirname || "/game";
  root.__filename = root.__filename || "/game/index.html";
  root.setImmediate = root.setImmediate || function(callback) { var args = Array.prototype.slice.call(arguments, 1); return setTimeout(function() { callback.apply(null, args); }, 0); };
  root.clearImmediate = root.clearImmediate || clearTimeout;
  // NW.js surfaces page failures as Node process events so game-side crash handlers run.
  root.addEventListener("error", function(event) {
    // The compatibility shim owns failures of plugins still being loaded.
    // This listener is registered first, so defer before invoking game crash hooks.
    var loadingPlugins = root.__makerplayLoadingPlugins;
    if (event && event.error && loadingPlugins && loadingPlugins.has(event.filename)) return;
    var reason = event && event.error
      ? event.error
      : new Error(String((event && event.message) || "Uncaught error"));
    processModule.emit("uncaughtException", reason);
  }, true);
  root.addEventListener("unhandledrejection", function(event) {
    processModule.emit("unhandledRejection", event && event.reason, event && event.promise);
  });
  // Reject in-flight bridge calls and drop cached modules when the document goes away.
  root.addEventListener("pagehide", function(event) {
    if (event.persisted) return;
    pendingAsync.forEach(function(call) { call.reject(nodeError(call.op, call.path, "closed")); });
    pendingAsync.clear();
    pendingAsyncChars = 0;
    queuedAsync.length = 0;
    fileDescriptors = Object.create(null);
    Object.keys(cache).forEach(function(key) { delete cache[key]; });
    resolutionCache = Object.create(null);
    mainModule.children.length = 0;
    nwWindow.removeAllListeners();
    nwApp.removeAllListeners();
    clipboardText = "";
    if (asyncBridge) asyncBridge.onmessage = null;
  }, { once: true });
})(globalThis);
