// --- desktop compatibility shims --------------------------------------------------------
// Modules desktop (NW.js/Electron/Steam) builds of MV/MZ games require at boot even when
// the feature behind them is never used on Android: electron, greenworks, steamworks,
// dns, domain, vm, tty, timers, localforage and adm-zip. Each one answers with the real
// module's signatures and inert values instead of MODULE_NOT_FOUND, so feature checks in
// plugins take their "not available" branch rather than crashing the game. Where a local
// equivalent exists (timers, vm evaluation, localforage storage, zip entries, Steam
// achievements) the shim is functional; where it does not (DNS, Steam cloud/overlay,
// Electron dialogs) calls settle with the documented empty/error result.

function compatError(message, code) {
  var error = new Error(message);
  error.code = code || "ENOSYS";
  return error;
}
function compatCallback(callback, args) {
  if (typeof callback !== "function") return;
  setTimeout(function () {
    callback.apply(null, args);
  }, 0);
}
function compatLastCallback(args) {
  var last = args[args.length - 1];
  return typeof last === "function" ? last : null;
}

// --- timers -----------------------------------------------------------------------------
// Node timer handles are objects with ref()/unref()/refresh(); the WebView returns plain
// numbers, which breaks plugins that call handle.unref(). Wrap every handle.
function CompatTimeout(id, callback, delay, args, repeat) {
  this._id = id;
  this._callback = callback;
  this._delay = delay;
  this._args = args;
  this._repeat = repeat;
  this._refed = true;
}
CompatTimeout.prototype.ref = function () {
  this._refed = true;
  return this;
};
CompatTimeout.prototype.unref = function () {
  this._refed = false;
  return this;
};
CompatTimeout.prototype.hasRef = function () {
  return this._refed;
};
CompatTimeout.prototype.refresh = function () {
  compatClearTimer(this);
  var self = this;
  var fire = function () {
    self._callback.apply(null, self._args);
  };
  this._id = this._repeat ? setInterval(fire, this._delay) : setTimeout(fire, this._delay);
  return this;
};
CompatTimeout.prototype[Symbol.toPrimitive] = function () {
  return Number(this._id) || 0;
};
function compatTimer(repeat, callback, delay, args) {
  if (typeof callback !== "function") {
    throw new TypeError("The \"callback\" argument must be of type function");
  }
  var wait = Math.max(0, Number(delay) || 0);
  var handle = new CompatTimeout(0, callback, wait, args, repeat);
  var fire = function () {
    callback.apply(null, args);
  };
  handle._id = repeat ? setInterval(fire, wait) : setTimeout(fire, wait);
  return handle;
}
function compatClearTimer(handle) {
  if (handle == null) return;
  clearTimeout(handle instanceof CompatTimeout ? handle._id : handle);
  clearInterval(handle instanceof CompatTimeout ? handle._id : handle);
}
var timersModule = {
  setTimeout: function (callback, delay) {
    return compatTimer(false, callback, delay, Array.prototype.slice.call(arguments, 2));
  },
  setInterval: function (callback, delay) {
    return compatTimer(true, callback, delay, Array.prototype.slice.call(arguments, 2));
  },
  setImmediate: function (callback) {
    return compatTimer(false, callback, 0, Array.prototype.slice.call(arguments, 1));
  },
  clearTimeout: compatClearTimer,
  clearInterval: compatClearTimer,
  clearImmediate: compatClearTimer,
};
function compatAbortError(signal) {
  return (signal && signal.reason) || compatError("The operation was aborted", "ABORT_ERR");
}
var timersPromisesModule = {
  setTimeout: function (delay, value, options) {
    var signal = options && options.signal;
    return new Promise(function (resolve, reject) {
      if (signal && signal.aborted) {
        reject(compatAbortError(signal));
        return;
      }
      var handle = timersModule.setTimeout(function () {
        resolve(value);
      }, delay);
      if (signal && typeof signal.addEventListener === "function") {
        signal.addEventListener(
          "abort",
          function () {
            compatClearTimer(handle);
            reject(compatAbortError(signal));
          },
          { once: true },
        );
      }
    });
  },
  setImmediate: function (value, options) {
    return timersPromisesModule.setTimeout(0, value, options);
  },
  setInterval: function (delay, value, options) {
    var signal = options && options.signal;
    var queue = [];
    var waiter = null;
    var done = false;
    var handle = timersModule.setInterval(function () {
      if (waiter) {
        var resolve = waiter;
        waiter = null;
        resolve({ value: value, done: false });
      } else queue.push(value);
    }, delay);
    if (signal && typeof signal.addEventListener === "function") {
      signal.addEventListener(
        "abort",
        function () {
          done = true;
          compatClearTimer(handle);
          if (waiter) waiter({ value: undefined, done: true });
        },
        { once: true },
      );
    }
    var iterator = {
      next: function () {
        if (queue.length > 0) {
          return Promise.resolve({ value: queue.shift(), done: false });
        }
        if (done || (signal && signal.aborted)) {
          return Promise.resolve({ value: undefined, done: true });
        }
        return new Promise(function (resolve) {
          waiter = resolve;
        });
      },
      return: function () {
        done = true;
        compatClearTimer(handle);
        return Promise.resolve({ value: undefined, done: true });
      },
    };
    iterator[Symbol.asyncIterator] = function () {
      return iterator;
    };
    return iterator;
  },
};
timersModule.promises = timersPromisesModule;
defineBuiltin("timers", timersModule);
defineBuiltin("timers/promises", timersPromisesModule);

// --- stream extras ----------------------------------------------------------------------
// stream itself is defined in stream.js; add the subpath modules plugins import.
defineBuiltin("stream/promises", streamModule.promises);
function compatCollectStream(stream) {
  return new Promise(function (resolve, reject) {
    var chunks = [];
    stream.on("data", function (chunk) {
      chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk)));
    });
    stream.on("end", function () {
      resolve(Buffer.concat(chunks));
    });
    stream.on("error", reject);
  });
}
defineBuiltin("stream/consumers", {
  buffer: compatCollectStream,
  arrayBuffer: function (stream) {
    return compatCollectStream(stream).then(function (buffer) {
      return buffer.buffer.slice(buffer.byteOffset, buffer.byteOffset + buffer.byteLength);
    });
  },
  text: function (stream) {
    return compatCollectStream(stream).then(function (buffer) {
      return buffer.toString("utf8");
    });
  },
  json: function (stream) {
    return compatCollectStream(stream).then(function (buffer) {
      return JSON.parse(buffer.toString("utf8"));
    });
  },
  blob: function (stream) {
    return compatCollectStream(stream).then(function (buffer) {
      return new Blob([buffer]);
    });
  },
});

// --- tty --------------------------------------------------------------------------------
// No terminal exists in the WebView: isatty is always false, but the stream classes must
// still construct and accept writes (loggers subclass or pipe into them).
function CompatTtyReadStream(fd) {
  Readable.call(this);
  this.fd = fd == null ? 0 : fd;
  this.isTTY = false;
  this.isRaw = false;
}
utilModule.inherits(CompatTtyReadStream, Readable);
CompatTtyReadStream.prototype.setRawMode = function (mode) {
  this.isRaw = !!mode;
  return this;
};
function CompatTtyWriteStream(fd) {
  Writable.call(this);
  this.fd = fd == null ? 1 : fd;
  this.isTTY = false;
  this.columns = 80;
  this.rows = 24;
}
utilModule.inherits(CompatTtyWriteStream, Writable);
CompatTtyWriteStream.prototype.getWindowSize = function () {
  return [this.columns, this.rows];
};
CompatTtyWriteStream.prototype.clearLine = function (dir, callback) {
  compatCallback(callback, []);
  return true;
};
CompatTtyWriteStream.prototype.clearScreenDown = function (callback) {
  compatCallback(callback, []);
  return true;
};
CompatTtyWriteStream.prototype.cursorTo = function (x, y, callback) {
  compatCallback(typeof y === "function" ? y : callback, []);
  return true;
};
CompatTtyWriteStream.prototype.moveCursor = function (dx, dy, callback) {
  compatCallback(callback, []);
  return true;
};
defineBuiltin("tty", {
  isatty: function () {
    return false;
  },
  ReadStream: CompatTtyReadStream,
  WriteStream: CompatTtyWriteStream,
});

// --- dns --------------------------------------------------------------------------------
// The sandbox opens no sockets, so name resolution cannot succeed for remote hosts.
// localhost and IP literals resolve locally; everything else fails with ENOTFOUND in the
// callback/promise shape Node uses, which is the branch games already handle offline.
function compatDnsError(hostname) {
  var error = compatError("getaddrinfo ENOTFOUND " + hostname, "ENOTFOUND");
  error.errno = -3008;
  error.syscall = "getaddrinfo";
  error.hostname = String(hostname);
  return error;
}
function compatIpFamily(hostname) {
  var host = String(hostname);
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(host)) return 4;
  if (host.indexOf(":") >= 0 && /^[0-9a-fA-F:]+$/.test(host)) return 6;
  return 0;
}
function compatDnsLookup(hostname, options, callback) {
  if (typeof options === "function") {
    callback = options;
    options = null;
  }
  var host = String(hostname || "");
  var family = compatIpFamily(host);
  var address = null;
  if (host === "localhost" || host === "") {
    address = options && Number(options.family) === 6 ? "::1" : "127.0.0.1";
    family = address === "::1" ? 6 : 4;
  } else if (family) {
    address = host;
  }
  if (!address) {
    compatCallback(callback, [compatDnsError(host)]);
    return;
  }
  if (options && options.all) compatCallback(callback, [null, [{ address: address, family: family }]]);
  else compatCallback(callback, [null, address, family]);
}
var DNS_RESOLVE_METHODS = [
  "resolve", "resolve4", "resolve6", "resolveAny", "resolveCaa", "resolveCname",
  "resolveMx", "resolveNaptr", "resolveNs", "resolvePtr", "resolveSoa", "resolveSrv",
  "resolveTlsa", "resolveTxt", "reverse",
];
function CompatDnsResolver(options) {
  this._options = options || {};
  this._servers = [];
}
CompatDnsResolver.prototype.getServers = function () {
  return this._servers.slice();
};
CompatDnsResolver.prototype.setServers = function (servers) {
  this._servers = Array.isArray(servers) ? servers.slice() : [];
};
CompatDnsResolver.prototype.setLocalAddress = function () {};
CompatDnsResolver.prototype.cancel = function () {};
DNS_RESOLVE_METHODS.forEach(function (name) {
  CompatDnsResolver.prototype[name] = function (hostname) {
    compatCallback(compatLastCallback(arguments), [compatDnsError(hostname)]);
  };
});
var dnsPromisesModule = {
  Resolver: CompatDnsResolver,
  lookup: function (hostname, options) {
    return new Promise(function (resolve, reject) {
      compatDnsLookup(hostname, options, function (error, address, family) {
        if (error) reject(error);
        else if (options && options.all) resolve(address);
        else resolve({ address: address, family: family });
      });
    });
  },
  lookupService: function (address, port) {
    return Promise.reject(compatDnsError(address));
  },
  getServers: function () {
    return [];
  },
  setServers: function () {},
  getDefaultResultOrder: function () {
    return "verbatim";
  },
  setDefaultResultOrder: function () {},
};
DNS_RESOLVE_METHODS.forEach(function (name) {
  dnsPromisesModule[name] = function (hostname) {
    return Promise.reject(compatDnsError(hostname));
  };
});
var dnsModule = {
  lookup: compatDnsLookup,
  lookupService: function (address, port, callback) {
    compatCallback(callback, [compatDnsError(address)]);
  },
  Resolver: CompatDnsResolver,
  getServers: dnsPromisesModule.getServers,
  setServers: dnsPromisesModule.setServers,
  getDefaultResultOrder: dnsPromisesModule.getDefaultResultOrder,
  setDefaultResultOrder: dnsPromisesModule.setDefaultResultOrder,
  promises: dnsPromisesModule,
  ADDRCONFIG: 32,
  V4MAPPED: 8,
  ALL: 16,
};
[
  "NODATA", "FORMERR", "SERVFAIL", "NOTFOUND", "NOTIMP", "REFUSED", "BADQUERY", "BADNAME",
  "BADFAMILY", "BADRESP", "CONNREFUSED", "TIMEOUT", "EOF", "FILE", "NOMEM", "DESTRUCTION",
  "BADSTR", "BADFLAGS", "NONAME", "BADHINTS", "NOTINITIALIZED", "LOADIPHLPAPI",
  "ADDRGETNETWORKPARAMS", "CANCELLED",
].forEach(function (name) {
  dnsModule[name] = "E" + name;
  dnsPromisesModule[name] = "E" + name;
});
DNS_RESOLVE_METHODS.forEach(function (name) {
  dnsModule[name] = function (hostname) {
    compatCallback(compatLastCallback(arguments), [compatDnsError(hostname)]);
  };
});
defineBuiltin("dns", dnsModule);
defineBuiltin("dns/promises", dnsPromisesModule);

// --- domain -----------------------------------------------------------------------------
// Deprecated in Node, still required by older plugins. run/bind/intercept keep their
// error-routing shape; there is no async context tracking behind it.
function CompatDomain() {
  EventEmitter.call(this);
  this.members = [];
}
utilModule.inherits(CompatDomain, EventEmitter);
CompatDomain.prototype.run = function (fn) {
  var previous = domainModule.active;
  domainModule.active = this;
  try {
    return fn();
  } catch (error) {
    if (this.listenerCount("error") > 0) this.emit("error", error);
    else throw error;
    return undefined;
  } finally {
    domainModule.active = previous;
  }
};
CompatDomain.prototype.bind = function (fn) {
  var self = this;
  return function () {
    var args = arguments;
    return self.run(function () {
      return fn.apply(null, args);
    });
  };
};
CompatDomain.prototype.intercept = function (callback) {
  var self = this;
  return function (error) {
    if (error) {
      if (self.listenerCount("error") > 0) self.emit("error", error);
      else throw error;
      return undefined;
    }
    return callback.apply(null, Array.prototype.slice.call(arguments, 1));
  };
};
CompatDomain.prototype.add = function (emitter) {
  if (this.members.indexOf(emitter) < 0) this.members.push(emitter);
  if (emitter && typeof emitter === "object") emitter.domain = this;
};
CompatDomain.prototype.remove = function (emitter) {
  var index = this.members.indexOf(emitter);
  if (index >= 0) this.members.splice(index, 1);
  if (emitter && emitter.domain === this) emitter.domain = null;
};
CompatDomain.prototype.enter = function () {
  domainModule.active = this;
};
CompatDomain.prototype.exit = function () {
  if (domainModule.active === this) domainModule.active = null;
};
CompatDomain.prototype.dispose = function () {
  this.members.length = 0;
  this.removeAllListeners();
  this.exit();
};
var domainModule = {
  Domain: CompatDomain,
  create: function () {
    return new CompatDomain();
  },
  createDomain: function () {
    return new CompatDomain();
  },
  active: null,
  _stack: [],
};
if (!("domain" in processModule)) processModule.domain = null;
defineBuiltin("domain", domainModule);

// --- vm ---------------------------------------------------------------------------------
// Evaluation only, no realm isolation: runInNewContext exposes the sandbox properties to
// the code through `with`, which covers the config/template evaluation plugins use vm for.
var compatVmContexts = new WeakSet();
function compatVmRun(code, sandbox) {
  var source = String(code);
  if (!sandbox || typeof sandbox !== "object") return (0, eval)(source);
  return new Function("sandbox", "__code", "with (sandbox) { return eval(__code); }")(
    sandbox,
    source,
  );
}
function CompatVmScript(code, options) {
  this._code = String(code);
  this._filename = (options && options.filename) || "evalmachine.<anonymous>";
}
CompatVmScript.prototype.runInThisContext = function () {
  return compatVmRun(this._code, null);
};
CompatVmScript.prototype.runInContext = function (contextifiedObject) {
  return compatVmRun(this._code, contextifiedObject);
};
CompatVmScript.prototype.runInNewContext = function (sandbox) {
  return compatVmRun(this._code, sandbox || {});
};
CompatVmScript.prototype.createCachedData = function () {
  return Buffer.alloc(0);
};
var vmModule = {
  Script: CompatVmScript,
  createScript: function (code, options) {
    return new CompatVmScript(code, options);
  },
  createContext: function (sandbox) {
    var context = sandbox && typeof sandbox === "object" ? sandbox : {};
    compatVmContexts.add(context);
    return context;
  },
  isContext: function (sandbox) {
    return !!sandbox && compatVmContexts.has(sandbox);
  },
  runInThisContext: function (code) {
    return compatVmRun(code, null);
  },
  runInContext: function (code, contextifiedObject) {
    return compatVmRun(code, contextifiedObject);
  },
  runInNewContext: function (code, sandbox) {
    return compatVmRun(code, sandbox || {});
  },
  compileFunction: function (code, params) {
    return new Function(
      (params || []).join(","),
      String(code),
    );
  },
  measureMemory: function () {
    return Promise.resolve({ total: { jsMemoryEstimate: 0, jsMemoryRange: [0, 0] } });
  },
  constants: { USE_MAIN_CONTEXT_DEFAULT_LOADER: 2, DONT_CONTEXTIFY: 1 },
};
defineBuiltin("vm", vmModule);

// --- Steam (greenworks / steamworks) ----------------------------------------------------
// No Steam client exists on Android. Achievements, stats and cloud text files persist
// locally in the same storage record steam-compatibility.js uses, so a game sees one
// consistent profile whichever surface it talks to; overlay, friends, DLC purchase and
// workshop calls answer with their documented empty/false results.
var COMPAT_STEAM_KEY = "makerplay.steam.compat.v1";
function compatSteamLoad() {
  var state = { achievements: {}, stats: {}, cloud: {}, profile: null };
  try {
    var parsed = JSON.parse(root.localStorage.getItem(COMPAT_STEAM_KEY) || "{}");
    if (parsed && typeof parsed === "object") {
      if (parsed.achievements && typeof parsed.achievements === "object") {
        state.achievements = parsed.achievements;
      }
      if (parsed.stats && typeof parsed.stats === "object") state.stats = parsed.stats;
      if (parsed.cloud && typeof parsed.cloud === "object") state.cloud = parsed.cloud;
      if (parsed.profile && typeof parsed.profile === "object") state.profile = parsed.profile;
    }
  } catch (_) {
    // Storage unavailable (private mode, harness): fall back to the in-memory record.
    if (compatSteamMemory) return compatSteamMemory;
  }
  if (!state.profile || !state.profile.steamId) {
    var accountId = (Math.floor(Math.random() * 0xffffffff) ^ Date.now()) >>> 0;
    state.profile = {
      screenName: "Player",
      accountId: accountId,
      staticAccountId: String(accountId),
      steamId: String(76561197960265728n + BigInt(accountId)),
    };
    compatSteamSave(state);
  }
  compatSteamMemory = state;
  return state;
}
var compatSteamMemory = null;
function compatSteamSave(state) {
  compatSteamMemory = state;
  try {
    root.localStorage.setItem(COMPAT_STEAM_KEY, JSON.stringify(state));
    return true;
  } catch (_) {
    return true;
  }
}
function compatSteamKey(value) {
  return typeof value === "string" && value.length > 0 && value.length <= 256 ? value : "";
}
function compatSteamLanguage() {
  var value = String((root.navigator && root.navigator.language) || "en").toLowerCase();
  if (value.indexOf("ru") === 0) return "russian";
  if (value.indexOf("ja") === 0) return "japanese";
  if (value.indexOf("zh-cn") === 0 || value.indexOf("zh-sg") === 0) return "schinese";
  if (value.indexOf("zh") === 0) return "tchinese";
  return "english";
}
function compatSteamActivate(name) {
  name = compatSteamKey(name);
  if (!name) return false;
  var state = compatSteamLoad();
  state.achievements[name] = true;
  return compatSteamSave(state);
}
function compatSteamClear(name) {
  name = compatSteamKey(name);
  if (!name) return false;
  var state = compatSteamLoad();
  delete state.achievements[name];
  return compatSteamSave(state);
}
function compatSteamIsActivated(name) {
  name = compatSteamKey(name);
  return !!name && !!compatSteamLoad().achievements[name];
}
function compatSteamSetStat(name, value) {
  name = compatSteamKey(name);
  value = Number(value);
  if (!name || !Number.isFinite(value)) return false;
  var state = compatSteamLoad();
  state.stats[name] = value;
  return compatSteamSave(state);
}
function compatSteamGetStat(name) {
  name = compatSteamKey(name);
  var value = name ? Number(compatSteamLoad().stats[name]) : NaN;
  return Number.isFinite(value) ? value : null;
}

// greenworks: callback-style (name, success, error) plus synchronous getters.
var greenworksModule = new EventEmitter();
Object.assign(greenworksModule, {
  FriendFlags: {
    None: 0, Blocked: 1, FriendshipRequested: 2, Immediate: 4, ClanMember: 8,
    OnGameServer: 16, RequestingFriendship: 128, RequestingInfo: 256, Ignored: 512,
    IgnoredFriend: 1024, ChatMember: 4096, All: 65535,
  },
  init: function () {
    return true;
  },
  initAPI: function () {
    return true;
  },
  isSteamRunning: function () {
    return true;
  },
  isSteamInBigPictureMode: function () {
    return false;
  },
  getAppId: function () {
    return 0;
  },
  getAppBuildId: function () {
    return 0;
  },
  getSteamId: function () {
    var profile = compatSteamLoad().profile;
    return {
      screenName: profile.screenName,
      accountId: profile.accountId,
      staticAccountId: profile.staticAccountId,
      steamId: profile.steamId,
    };
  },
  getCurrentGameLanguage: compatSteamLanguage,
  getCurrentUILanguage: compatSteamLanguage,
  getIPCountry: function () {
    return "";
  },
  getLaunchCommandLine: function () {
    return "";
  },
  activateAchievement: function (name, success, failure) {
    var ok = compatSteamActivate(name);
    compatCallback(ok ? success : failure, [ok]);
    return ok;
  },
  clearAchievement: function (name, success, failure) {
    var ok = compatSteamClear(name);
    compatCallback(ok ? success : failure, [ok]);
    return ok;
  },
  getAchievement: function (name, success, failure) {
    if (!compatSteamKey(name)) {
      compatCallback(failure, [false]);
      return false;
    }
    var value = compatSteamIsActivated(name);
    compatCallback(success, [value]);
    return value;
  },
  getAchievementNames: function () {
    return Object.keys(compatSteamLoad().achievements);
  },
  getNumberOfAchievements: function () {
    return Object.keys(compatSteamLoad().achievements).length;
  },
  indicateAchievementProgress: function (name, current, maximum) {
    name = compatSteamKey(name);
    current = Number(current);
    maximum = Number(maximum);
    if (!name || !Number.isFinite(current) || !Number.isFinite(maximum) || maximum <= 0) {
      return false;
    }
    var state = compatSteamLoad();
    state.stats["achievement-progress:" + name] = Math.max(0, Math.min(current, maximum));
    if (current >= maximum) state.achievements[name] = true;
    return compatSteamSave(state);
  },
  getStatInt: function (name) {
    var value = compatSteamGetStat(name);
    return value === null ? 0 : Math.trunc(value);
  },
  getStatFloat: function (name) {
    var value = compatSteamGetStat(name);
    return value === null ? 0 : value;
  },
  setStat: compatSteamSetStat,
  storeStats: function (success, failure) {
    var ok = compatSteamSave(compatSteamLoad());
    compatCallback(ok ? success : failure, [ok]);
    return ok;
  },
  resetAllStats: function (achievementsToo, success, failure) {
    if (typeof achievementsToo === "function") {
      failure = success;
      success = achievementsToo;
      achievementsToo = false;
    }
    var state = compatSteamLoad();
    state.stats = {};
    if (achievementsToo) state.achievements = {};
    var ok = compatSteamSave(state);
    compatCallback(ok ? success : failure, [ok]);
    return ok;
  },
  getNumberOfPlayers: function (success) {
    compatCallback(success, [1]);
    return true;
  },
  getFriendCount: function () {
    return 0;
  },
  getFriends: function () {
    return [];
  },
  isCloudEnabled: function () {
    return false;
  },
  isCloudEnabledForUser: function () {
    return false;
  },
  getCloudQuota: function (success) {
    compatCallback(success, [0, 0]);
    return true;
  },
  saveTextToFile: function (name, contents, success, failure) {
    name = compatSteamKey(name);
    if (!name || typeof contents !== "string") {
      compatCallback(failure, ["Invalid file"]);
      return false;
    }
    var state = compatSteamLoad();
    state.cloud[name] = contents;
    var ok = compatSteamSave(state);
    compatCallback(ok ? success : failure, [ok ? undefined : "Unable to save file"]);
    return ok;
  },
  readTextFromFile: function (name, success, failure) {
    name = compatSteamKey(name);
    var state = compatSteamLoad();
    if (!name || !Object.prototype.hasOwnProperty.call(state.cloud, name)) {
      compatCallback(failure, ["File not found"]);
      return false;
    }
    compatCallback(success, [state.cloud[name]]);
    return true;
  },
  deleteFile: function (name, success, failure) {
    name = compatSteamKey(name);
    var state = compatSteamLoad();
    if (!name || !Object.prototype.hasOwnProperty.call(state.cloud, name)) {
      compatCallback(failure, [false]);
      return false;
    }
    delete state.cloud[name];
    var ok = compatSteamSave(state);
    compatCallback(ok ? success : failure, [ok]);
    return ok;
  },
  fileExists: function (name) {
    name = compatSteamKey(name);
    return !!name && Object.prototype.hasOwnProperty.call(compatSteamLoad().cloud, name);
  },
  activateGameOverlay: function () {
    return false;
  },
  activateGameOverlayToWebPage: function () {
    return false;
  },
  activateGameOverlayToStore: function () {
    return false;
  },
  isGameOverlayEnabled: function () {
    return false;
  },
  getDLCCount: function () {
    return 0;
  },
  isDLCInstalled: function () {
    return false;
  },
  installDLC: function () {
    return false;
  },
  uninstallDLC: function () {
    return false;
  },
  // Locally imported games are entitled by definition; several plugins hard-block on these.
  isSubscribedApp: function () {
    return true;
  },
  isAppInstalled: function () {
    return true;
  },
  isSubscribed: function () {
    return true;
  },
  getImageSize: function () {
    return false;
  },
  getImageRGBA: function () {
    return Buffer.alloc(0);
  },
  getAuthSessionTicket: function (success, failure) {
    compatCallback(failure, [compatError("Steam authentication is not available")]);
    return false;
  },
  requestEncryptedAppTicket: function (data, success, failure) {
    compatCallback(
      typeof data === "function" ? success : failure,
      [compatError("Steam authentication is not available")],
    );
    return false;
  },
  findLeaderboard: function (name, success, failure) {
    compatCallback(failure, [compatError("Steam leaderboards are not available")]);
    return false;
  },
  uploadLeaderboardScore: function (handle, score, success, failure) {
    compatCallback(failure, [compatError("Steam leaderboards are not available")]);
    return false;
  },
  publishWorkshopFile: function () {
    compatCallback(compatLastCallback(arguments), [
      compatError("Steam Workshop is not available"),
    ]);
    return false;
  },
  updateWorkshopFile: function () {
    compatCallback(compatLastCallback(arguments), [
      compatError("Steam Workshop is not available"),
    ]);
    return false;
  },
  subscribeWorkshopItem: function () {
    compatCallback(compatLastCallback(arguments), [
      compatError("Steam Workshop is not available"),
    ]);
    return false;
  },
  unsubscribeWorkshopItem: function () {
    compatCallback(compatLastCallback(arguments), [
      compatError("Steam Workshop is not available"),
    ]);
    return false;
  },
  getWorkshopItems: function (success) {
    compatCallback(success, [[]]);
    return true;
  },
});
defineBuiltin("greenworks", greenworksModule);

// steamworks.js: init(appId) returns a namespaced client with return-value/promise APIs.
function compatSteamworksClient(appId) {
  var profile = compatSteamLoad().profile;
  var client = {
    localplayer: {
      getName: function () {
        return compatSteamLoad().profile.screenName;
      },
      getSteamId: function () {
        var current = compatSteamLoad().profile;
        return {
          steamId64: BigInt(current.steamId),
          steamId32: "STEAM_0:" + (current.accountId % 2) + ":" + Math.floor(current.accountId / 2),
          accountId: current.accountId,
        };
      },
      getLevel: function () {
        return 0;
      },
      getIpCountry: function () {
        return "";
      },
    },
    achievement: {
      activate: compatSteamActivate,
      clear: compatSteamClear,
      isActivated: compatSteamIsActivated,
      names: function () {
        return Object.keys(compatSteamLoad().achievements);
      },
      getAll: function () {
        return Object.keys(compatSteamLoad().achievements).map(function (name) {
          return { name: name, achieved: true };
        });
      },
      indicateProgress: greenworksModule.indicateAchievementProgress,
      requestGlobalPercentages: function () {
        return Promise.resolve(true);
      },
      loadIcon: function () {
        return Promise.resolve(null);
      },
    },
    stats: {
      getInt: function (name) {
        var value = compatSteamGetStat(name);
        return value === null ? null : Math.trunc(value);
      },
      setInt: compatSteamSetStat,
      getFloat: compatSteamGetStat,
      setFloat: compatSteamSetStat,
      store: function () {
        return compatSteamSave(compatSteamLoad());
      },
      resetAll: function (achievementsToo) {
        var state = compatSteamLoad();
        state.stats = {};
        if (achievementsToo) state.achievements = {};
        return compatSteamSave(state);
      },
      getNumAchievements: function () {
        return Object.keys(compatSteamLoad().achievements).length;
      },
      getNumberOfPlayers: function () {
        return Promise.resolve(1);
      },
    },
    cloud: {
      isEnabledForAccount: function () {
        return false;
      },
      isEnabledForApp: function () {
        return false;
      },
      readFile: function (name) {
        name = compatSteamKey(name);
        var state = compatSteamLoad();
        return name && Object.prototype.hasOwnProperty.call(state.cloud, name)
          ? state.cloud[name]
          : null;
      },
      writeFile: function (name, contents) {
        name = compatSteamKey(name);
        if (!name || typeof contents !== "string") return false;
        var state = compatSteamLoad();
        state.cloud[name] = contents;
        return compatSteamSave(state);
      },
      deleteFile: function (name) {
        name = compatSteamKey(name);
        var state = compatSteamLoad();
        if (!name || !Object.prototype.hasOwnProperty.call(state.cloud, name)) return false;
        delete state.cloud[name];
        return compatSteamSave(state);
      },
      fileExists: greenworksModule.fileExists,
      getQuota: function () {
        return { total: 0, available: 0 };
      },
    },
    overlay: {
      Dialog: { Friends: 0, Community: 1, Players: 2, Settings: 3, OfficialGameGroup: 4, Stats: 5, Achievements: 6 },
      activateDialog: function () {},
      activateToWebPage: function () {},
      activateToStore: function () {},
      isEnabled: function () {
        return false;
      },
    },
    apps: {
      isSubscribedApp: function () {
        return true;
      },
      isAppInstalled: function () {
        return true;
      },
      isSubscribed: function () {
        return true;
      },
      getAppId: function () {
        return Number(appId) || 0;
      },
      getCurrentGameLanguage: compatSteamLanguage,
      getAvailableGameLanguages: function () {
        return [compatSteamLanguage()];
      },
      getDLCCount: function () {
        return 0;
      },
      isDlcInstalled: function () {
        return false;
      },
      installDLC: function () {},
      uninstallDLC: function () {},
      getAppInstallDir: function () {
        return "/game";
      },
      getLaunchCommandLine: function () {
        return "";
      },
    },
    friends: {
      getFriendCount: function () {
        return 0;
      },
      getFriends: function () {
        return [];
      },
      getFriendState: function () {
        return 0;
      },
      getPersonaName: function () {
        return "";
      },
      requestUserInformation: function () {
        return false;
      },
      inviteUserToGame: function () {
        return false;
      },
      activateGameOverlayToUser: function () {},
      setRichPresence: function () {
        return false;
      },
      clearRichPresence: function () {},
    },
    utils: {
      getAppId: function () {
        return Number(appId) || 0;
      },
      isSteamRunning: function () {
        return true;
      },
      getServerRealTime: function () {
        return Math.floor(Date.now() / 1000);
      },
      getCountry: function () {
        return "";
      },
      getUILanguage: compatSteamLanguage,
      isOverlayEnabled: function () {
        return false;
      },
      isSteamInBigPictureMode: function () {
        return false;
      },
    },
    leaderboard: {
      find: function () {
        return Promise.reject(compatError("Steam leaderboards are not available"));
      },
      findOrCreate: function () {
        return Promise.reject(compatError("Steam leaderboards are not available"));
      },
      uploadScore: function () {
        return Promise.reject(compatError("Steam leaderboards are not available"));
      },
      downloadEntries: function () {
        return Promise.resolve([]);
      },
    },
    workshop: {
      getItem: function () {
        return Promise.resolve(null);
      },
      getItems: function () {
        return Promise.resolve([]);
      },
      subscribe: function () {
        return Promise.reject(compatError("Steam Workshop is not available"));
      },
      unsubscribe: function () {
        return Promise.reject(compatError("Steam Workshop is not available"));
      },
      createItem: function () {
        return Promise.reject(compatError("Steam Workshop is not available"));
      },
      updateItem: function () {
        return Promise.reject(compatError("Steam Workshop is not available"));
      },
    },
    auth: {
      getSessionTicket: function () {
        return Promise.reject(compatError("Steam authentication is not available"));
      },
      getAuthTicketForWebApi: function () {
        return Promise.reject(compatError("Steam authentication is not available"));
      },
    },
    callback: {
      SteamCallback: {
        PersonaStateChange: 0, SteamServersConnected: 1, SteamServersDisconnected: 2,
        SteamServerConnectFailure: 3, LobbyDataUpdate: 4, LobbyChatUpdate: 5,
        P2PSessionRequest: 6, P2PSessionConnectFail: 7, GameLobbyJoinRequested: 8,
        MicroTxnAuthorizationResponse: 9,
      },
      register: function () {
        return { disconnect: function () {} };
      },
    },
    runCallbacks: function () {},
  };
  void profile;
  return client;
}
var steamworksModule = {
  init: function (appId) {
    var client = compatSteamworksClient(appId);
    // Some builds read the namespaces off the module itself after init().
    Object.assign(steamworksModule, client);
    return client;
  },
  electronEnableSteamOverlay: function () {},
  runCallbacks: function () {},
};
defineBuiltin("steamworks", steamworksModule);
defineBuiltin("steamworks.js", steamworksModule);

// --- electron ---------------------------------------------------------------------------
// Renderer-side surface games probe: ipcRenderer, shell, clipboard, remote and
// BrowserWindow. There is no main process to talk to, so IPC settles empty, dialogs
// report "canceled" and window chrome maps onto the NW window shim where one exists.
var compatElectronWindows = [];
function CompatWebContents() {
  EventEmitter.call(this);
  this.id = 1;
}
utilModule.inherits(CompatWebContents, EventEmitter);
CompatWebContents.prototype.send = function () {};
CompatWebContents.prototype.executeJavaScript = function (code) {
  return Promise.resolve().then(function () {
    return (0, eval)(String(code));
  });
};
CompatWebContents.prototype.openDevTools = function () {};
CompatWebContents.prototype.closeDevTools = function () {};
CompatWebContents.prototype.isDevToolsOpened = function () {
  return false;
};
CompatWebContents.prototype.setZoomFactor = function () {};
CompatWebContents.prototype.getZoomFactor = function () {
  return 1;
};
CompatWebContents.prototype.setZoomLevel = function () {};
CompatWebContents.prototype.getZoomLevel = function () {
  return 0;
};
CompatWebContents.prototype.getURL = function () {
  return String((root.location && root.location.href) || "");
};
CompatWebContents.prototype.getTitle = function () {
  return String((root.document && root.document.title) || "");
};
CompatWebContents.prototype.reload = function () {
  if (root.location) root.location.reload();
};
CompatWebContents.prototype.setWindowOpenHandler = function () {};
CompatWebContents.prototype.session = null;

function CompatBrowserWindow(options) {
  EventEmitter.call(this);
  options = options || {};
  this.id = compatElectronWindows.length + 1;
  this.webContents = new CompatWebContents();
  this._title = String(options.title || (root.document && root.document.title) || "");
  this._size = [Number(options.width) || root.innerWidth || 1280, Number(options.height) || root.innerHeight || 720];
  this._fullScreen = !!options.fullscreen;
  this._destroyed = false;
  compatElectronWindows.push(this);
}
utilModule.inherits(CompatBrowserWindow, EventEmitter);
CompatBrowserWindow.prototype.loadURL = function () {
  return Promise.resolve();
};
CompatBrowserWindow.prototype.loadFile = function () {
  return Promise.resolve();
};
CompatBrowserWindow.prototype.show = function () {};
CompatBrowserWindow.prototype.hide = function () {};
CompatBrowserWindow.prototype.focus = function () {
  if (root.focus) root.focus();
};
CompatBrowserWindow.prototype.blur = function () {};
CompatBrowserWindow.prototype.close = function () {
  this.emit("close");
  this.destroy();
};
CompatBrowserWindow.prototype.destroy = function () {
  this._destroyed = true;
  var index = compatElectronWindows.indexOf(this);
  if (index >= 0) compatElectronWindows.splice(index, 1);
  this.emit("closed");
};
CompatBrowserWindow.prototype.isDestroyed = function () {
  return this._destroyed;
};
CompatBrowserWindow.prototype.minimize = function () {};
CompatBrowserWindow.prototype.maximize = function () {};
CompatBrowserWindow.prototype.unmaximize = function () {};
CompatBrowserWindow.prototype.restore = function () {};
CompatBrowserWindow.prototype.isMinimized = function () {
  return false;
};
CompatBrowserWindow.prototype.isMaximized = function () {
  return false;
};
CompatBrowserWindow.prototype.isVisible = function () {
  return true;
};
CompatBrowserWindow.prototype.isFocused = function () {
  return true;
};
CompatBrowserWindow.prototype.setFullScreen = function (flag) {
  this._fullScreen = !!flag;
  if (flag && root.document && root.document.documentElement.requestFullscreen) {
    root.document.documentElement.requestFullscreen();
  } else if (!flag && root.document && root.document.exitFullscreen) {
    root.document.exitFullscreen();
  }
};
CompatBrowserWindow.prototype.isFullScreen = function () {
  return this._fullScreen;
};
CompatBrowserWindow.prototype.setTitle = function (title) {
  this._title = String(title);
  if (root.document) root.document.title = this._title;
};
CompatBrowserWindow.prototype.getTitle = function () {
  return this._title;
};
CompatBrowserWindow.prototype.setSize = function (width, height) {
  this._size = [Number(width) || this._size[0], Number(height) || this._size[1]];
};
CompatBrowserWindow.prototype.getSize = function () {
  return this._size.slice();
};
CompatBrowserWindow.prototype.setPosition = function () {};
CompatBrowserWindow.prototype.getPosition = function () {
  return [0, 0];
};
CompatBrowserWindow.prototype.setBounds = function (bounds) {
  if (bounds) this.setSize(bounds.width, bounds.height);
};
CompatBrowserWindow.prototype.getBounds = function () {
  return { x: 0, y: 0, width: this._size[0], height: this._size[1] };
};
CompatBrowserWindow.prototype.setMenu = function () {};
CompatBrowserWindow.prototype.setMenuBarVisibility = function () {};
CompatBrowserWindow.prototype.setAlwaysOnTop = function () {};
CompatBrowserWindow.prototype.setResizable = function () {};
CompatBrowserWindow.prototype.setProgressBar = function () {};
CompatBrowserWindow.prototype.center = function () {};
CompatBrowserWindow.getAllWindows = function () {
  return compatElectronWindows.slice();
};
CompatBrowserWindow.getFocusedWindow = function () {
  return compatElectronWindows[0] || null;
};
CompatBrowserWindow.fromWebContents = function () {
  return compatElectronWindows[0] || null;
};
CompatBrowserWindow.fromId = function (id) {
  return compatElectronWindows.filter(function (win) { return win.id === id; })[0] || null;
};
var compatCurrentWindow = null;
function compatGetCurrentWindow() {
  if (!compatCurrentWindow || compatCurrentWindow.isDestroyed()) {
    compatCurrentWindow = new CompatBrowserWindow({});
  }
  return compatCurrentWindow;
}

var compatElectronApp = new EventEmitter();
Object.assign(compatElectronApp, {
  getName: function () {
    return String((root.document && root.document.title) || "MakerPlay");
  },
  setName: function () {},
  getVersion: function () {
    return "0.0.0";
  },
  getPath: function (name) {
    var paths = {
      home: "/data", appData: "/data", userData: "/data", sessionData: "/data",
      temp: "/data/tmp", exe: "/game", desktop: "/data", documents: "/data",
      downloads: "/data", music: "/data", pictures: "/data", videos: "/data",
      logs: "/data/logs", crashDumps: "/data/crashDumps",
    };
    if (!Object.prototype.hasOwnProperty.call(paths, name)) {
      throw new Error("Failed to get '" + name + "' path");
    }
    return paths[name];
  },
  getAppPath: function () {
    return "/game";
  },
  isReady: function () {
    return true;
  },
  whenReady: function () {
    return Promise.resolve();
  },
  quit: function () {
    compatElectronApp.emit("before-quit");
    compatElectronApp.emit("will-quit");
    compatElectronApp.emit("quit");
  },
  exit: function () {},
  relaunch: function () {},
  requestSingleInstanceLock: function () {
    return true;
  },
  hasSingleInstanceLock: function () {
    return true;
  },
  releaseSingleInstanceLock: function () {},
  getLocale: function () {
    return String((root.navigator && root.navigator.language) || "en");
  },
  getSystemLocale: function () {
    return compatElectronApp.getLocale();
  },
  isPackaged: true,
  commandLine: {
    appendSwitch: function () {},
    appendArgument: function () {},
    hasSwitch: function () {
      return false;
    },
    getSwitchValue: function () {
      return "";
    },
  },
  setAppUserModelId: function () {},
  disableHardwareAcceleration: function () {},
  allowRendererProcessReuse: true,
});

var compatIpcRenderer = new EventEmitter();
Object.assign(compatIpcRenderer, {
  send: function () {},
  sendSync: function () {
    return undefined;
  },
  sendTo: function () {},
  postMessage: function () {},
  invoke: function () {
    return Promise.resolve(undefined);
  },
});
var compatIpcMain = new EventEmitter();
Object.assign(compatIpcMain, {
  handle: function () {},
  handleOnce: function () {},
  removeHandler: function () {},
});

function CompatElectronMenu() {
  this.items = [];
}
CompatElectronMenu.prototype.append = function (item) {
  this.items.push(item);
};
CompatElectronMenu.prototype.insert = function (position, item) {
  this.items.splice(position, 0, item);
};
CompatElectronMenu.prototype.popup = function () {};
CompatElectronMenu.prototype.closePopup = function () {};
CompatElectronMenu.buildFromTemplate = function (template) {
  var menu = new CompatElectronMenu();
  (template || []).forEach(function (item) {
    menu.append(new CompatElectronMenuItem(item));
  });
  return menu;
};
CompatElectronMenu.setApplicationMenu = function () {};
CompatElectronMenu.getApplicationMenu = function () {
  return null;
};
function CompatElectronMenuItem(options) {
  Object.assign(this, options || {});
}
function CompatElectronNotification(options) {
  EventEmitter.call(this);
  Object.assign(this, options || {});
}
utilModule.inherits(CompatElectronNotification, EventEmitter);
CompatElectronNotification.prototype.show = function () {};
CompatElectronNotification.prototype.close = function () {};
CompatElectronNotification.isSupported = function () {
  return false;
};
function compatNativeImage() {
  return {
    isEmpty: function () {
      return true;
    },
    getSize: function () {
      return { width: 0, height: 0 };
    },
    toDataURL: function () {
      return "";
    },
    toPNG: function () {
      return Buffer.alloc(0);
    },
    toJPEG: function () {
      return Buffer.alloc(0);
    },
    resize: function () {
      return compatNativeImage();
    },
  };
}
var compatElectronDialog = {
  showOpenDialog: function () {
    return Promise.resolve({ canceled: true, filePaths: [] });
  },
  showOpenDialogSync: function () {
    return undefined;
  },
  showSaveDialog: function () {
    return Promise.resolve({ canceled: true, filePath: undefined });
  },
  showSaveDialogSync: function () {
    return undefined;
  },
  showMessageBox: function () {
    return Promise.resolve({ response: 0, checkboxChecked: false });
  },
  showMessageBoxSync: function () {
    return 0;
  },
  showErrorBox: function () {},
  showCertificateTrustDialog: function () {
    return Promise.resolve();
  },
};
var compatElectronScreen = new EventEmitter();
function compatDisplay() {
  var width = root.innerWidth || 1280;
  var height = root.innerHeight || 720;
  return {
    id: 1,
    bounds: { x: 0, y: 0, width: width, height: height },
    workArea: { x: 0, y: 0, width: width, height: height },
    size: { width: width, height: height },
    workAreaSize: { width: width, height: height },
    scaleFactor: root.devicePixelRatio || 1,
    rotation: 0,
    internal: true,
  };
}
Object.assign(compatElectronScreen, {
  getPrimaryDisplay: compatDisplay,
  getAllDisplays: function () {
    return [compatDisplay()];
  },
  getDisplayNearestPoint: compatDisplay,
  getDisplayMatching: compatDisplay,
  getCursorScreenPoint: function () {
    return { x: 0, y: 0 };
  },
});
var electronModule = {
  app: compatElectronApp,
  BrowserWindow: CompatBrowserWindow,
  webContents: {
    getAllWebContents: function () {
      return compatElectronWindows.map(function (win) { return win.webContents; });
    },
    getFocusedWebContents: function () {
      return compatGetCurrentWindow().webContents;
    },
    fromId: function () {
      return compatGetCurrentWindow().webContents;
    },
  },
  ipcRenderer: compatIpcRenderer,
  ipcMain: compatIpcMain,
  shell: {
    openExternal: function () {
      return Promise.resolve();
    },
    openPath: function () {
      return Promise.resolve("");
    },
    showItemInFolder: function () {},
    trashItem: function () {
      return Promise.resolve();
    },
    beep: function () {},
    writeShortcutLink: function () {
      return false;
    },
    readShortcutLink: function () {
      return {};
    },
  },
  clipboard: {
    readText: function () {
      return nwClipboard.get();
    },
    writeText: function (text) {
      nwClipboard.set(String(text == null ? "" : text));
    },
    readHTML: function () {
      return "";
    },
    writeHTML: function () {},
    readImage: compatNativeImage,
    writeImage: function () {},
    clear: function () {
      nwClipboard.clear();
    },
    availableFormats: function () {
      return ["text/plain"];
    },
    has: function (format) {
      return format === "text/plain" && nwClipboard.get().length > 0;
    },
  },
  dialog: compatElectronDialog,
  Menu: CompatElectronMenu,
  MenuItem: CompatElectronMenuItem,
  Tray: function () {
    throw compatError("electron Tray is not available");
  },
  nativeImage: {
    createEmpty: compatNativeImage,
    createFromPath: compatNativeImage,
    createFromDataURL: compatNativeImage,
    createFromBuffer: compatNativeImage,
    createFromBitmap: compatNativeImage,
  },
  screen: compatElectronScreen,
  Notification: CompatElectronNotification,
  contextBridge: {
    exposeInMainWorld: function (key, api) {
      root[key] = api;
    },
  },
  webFrame: {
    setZoomFactor: function () {},
    getZoomFactor: function () {
      return 1;
    },
    setZoomLevel: function () {},
    getZoomLevel: function () {
      return 0;
    },
    insertCSS: function () {
      return Promise.resolve("");
    },
    removeInsertedCSS: function () {
      return Promise.resolve();
    },
  },
  desktopCapturer: {
    getSources: function () {
      return Promise.resolve([]);
    },
  },
  globalShortcut: {
    register: function () {
      return false;
    },
    registerAll: function () {
      return false;
    },
    isRegistered: function () {
      return false;
    },
    unregister: function () {},
    unregisterAll: function () {},
  },
  session: {
    defaultSession: {
      cookies: {
        get: function () {
          return Promise.resolve([]);
        },
        set: function () {
          return Promise.resolve();
        },
        remove: function () {
          return Promise.resolve();
        },
      },
      clearCache: function () {
        return Promise.resolve();
      },
      clearStorageData: function () {
        return Promise.resolve();
      },
      setUserAgent: function () {},
      getUserAgent: function () {
        return String((root.navigator && root.navigator.userAgent) || "");
      },
    },
    fromPartition: function () {
      return electronModule.session.defaultSession;
    },
  },
  protocol: {
    registerSchemesAsPrivileged: function () {},
    handle: function () {},
    registerFileProtocol: function () {},
    registerStringProtocol: function () {},
    registerBufferProtocol: function () {},
    unregisterProtocol: function () {},
    isProtocolRegistered: function () {
      return false;
    },
  },
  crashReporter: {
    start: function () {},
    getLastCrashReport: function () {
      return null;
    },
    getUploadedReports: function () {
      return [];
    },
  },
  powerMonitor: new EventEmitter(),
  powerSaveBlocker: {
    start: function () {
      return 0;
    },
    stop: function () {},
    isStarted: function () {
      return false;
    },
  },
  autoUpdater: Object.assign(new EventEmitter(), {
    setFeedURL: function () {},
    checkForUpdates: function () {},
    quitAndInstall: function () {},
  }),
  systemPreferences: {
    isDarkMode: function () {
      return false;
    },
    getUserDefault: function () {
      return undefined;
    },
  },
  remote: {
    app: compatElectronApp,
    BrowserWindow: CompatBrowserWindow,
    dialog: compatElectronDialog,
    Menu: CompatElectronMenu,
    MenuItem: CompatElectronMenuItem,
    screen: compatElectronScreen,
    shell: null,
    clipboard: null,
    process: processModule,
    getCurrentWindow: compatGetCurrentWindow,
    getCurrentWebContents: function () {
      return compatGetCurrentWindow().webContents;
    },
    getGlobal: function (name) {
      return root[name];
    },
    require: function (id) {
      if (typeof root.require !== "function") throw compatError("require is not available");
      return root.require(id);
    },
  },
};
electronModule.remote.shell = electronModule.shell;
electronModule.remote.clipboard = electronModule.clipboard;
defineBuiltin("electron", electronModule);

// --- localforage ------------------------------------------------------------------------
// Promise/callback key-value store. Backed by localStorage when the WebView offers it
// (values JSON-encoded under a per-instance prefix), otherwise an in-memory map, so saves
// written through localforage survive restarts in the normal case.
var compatLocalForageMemory = Object.create(null);
function compatLocalForageStorage() {
  try {
    var storage = root.localStorage;
    if (storage && typeof storage.getItem === "function") return storage;
  } catch (_) {
    // Access itself can throw in locked-down contexts.
  }
  return null;
}
function CompatLocalForage(options) {
  this._config = Object.assign(
    { name: "localforage", storeName: "keyvaluepairs", driver: null, version: 1.0, size: 4980736, description: "" },
    options || {},
  );
  this._prefix = "makerplay.localforage." + this._config.name + "." + this._config.storeName + ".";
}
CompatLocalForage.prototype._readAll = function () {
  var storage = compatLocalForageStorage();
  var values = Object.create(null);
  if (!storage) {
    var memory = compatLocalForageMemory[this._prefix] || {};
    Object.keys(memory).forEach(function (key) {
      values[key] = memory[key];
    });
    return values;
  }
  for (var i = 0; i < storage.length; i++) {
    var key = storage.key(i);
    if (key && key.indexOf(this._prefix) === 0) {
      try {
        values[key.slice(this._prefix.length)] = JSON.parse(storage.getItem(key));
      } catch (_) {
        values[key.slice(this._prefix.length)] = null;
      }
    }
  }
  return values;
};
CompatLocalForage.prototype._write = function (key, value) {
  var storage = compatLocalForageStorage();
  if (!storage) {
    if (!compatLocalForageMemory[this._prefix]) compatLocalForageMemory[this._prefix] = {};
    if (value === undefined) delete compatLocalForageMemory[this._prefix][key];
    else compatLocalForageMemory[this._prefix][key] = value;
    return;
  }
  if (value === undefined) storage.removeItem(this._prefix + key);
  else storage.setItem(this._prefix + key, JSON.stringify(value === undefined ? null : value));
};
function compatLocalForageResult(callback, produce) {
  var promise = Promise.resolve().then(produce);
  if (typeof callback === "function") {
    promise.then(
      function (value) {
        callback(null, value);
      },
      function (error) {
        callback(error);
      },
    );
  }
  return promise;
}
CompatLocalForage.prototype.getItem = function (key, callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    var values = self._readAll();
    key = String(key);
    return Object.prototype.hasOwnProperty.call(values, key) ? values[key] : null;
  });
};
CompatLocalForage.prototype.setItem = function (key, value, callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    if (value === undefined) value = null;
    self._write(String(key), value);
    return value;
  });
};
CompatLocalForage.prototype.removeItem = function (key, callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    self._write(String(key), undefined);
    return undefined;
  });
};
CompatLocalForage.prototype.clear = function (callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    Object.keys(self._readAll()).forEach(function (key) {
      self._write(key, undefined);
    });
    return undefined;
  });
};
CompatLocalForage.prototype.length = function (callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    return Object.keys(self._readAll()).length;
  });
};
CompatLocalForage.prototype.key = function (index, callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    var keys = Object.keys(self._readAll());
    return index >= 0 && index < keys.length ? keys[index] : null;
  });
};
CompatLocalForage.prototype.keys = function (callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    return Object.keys(self._readAll());
  });
};
CompatLocalForage.prototype.iterate = function (iterator, callback) {
  var self = this;
  return compatLocalForageResult(callback, function () {
    var values = self._readAll();
    var keys = Object.keys(values);
    for (var i = 0; i < keys.length; i++) {
      var result = iterator(values[keys[i]], keys[i], i + 1);
      if (result !== undefined) return result;
    }
    return undefined;
  });
};
CompatLocalForage.prototype.config = function (options) {
  if (!options) return Object.assign({}, this._config);
  Object.assign(this._config, options);
  this._prefix = "makerplay.localforage." + this._config.name + "." + this._config.storeName + ".";
  return true;
};
CompatLocalForage.prototype.driver = function () {
  return compatLocalForageStorage() ? "localStorageWrapper" : "memory";
};
CompatLocalForage.prototype.setDriver = function (driver, callback, errorCallback) {
  this._config.driver = driver;
  var promise = Promise.resolve();
  if (typeof callback === "function") promise.then(callback);
  void errorCallback;
  return promise;
};
CompatLocalForage.prototype.ready = function (callback) {
  var promise = Promise.resolve(this);
  if (typeof callback === "function") promise.then(function () { callback(); });
  return promise;
};
CompatLocalForage.prototype.supports = function (driver) {
  return driver === "localStorageWrapper" || driver === localforageModule.LOCALSTORAGE;
};
CompatLocalForage.prototype.defineDriver = function (driver, callback, errorCallback) {
  if (!driver || !driver._driver) {
    var error = new Error("Custom driver must have a _driver property");
    if (typeof errorCallback === "function") errorCallback(error);
    return Promise.reject(error);
  }
  var promise = Promise.resolve();
  if (typeof callback === "function") promise.then(callback);
  return promise;
};
CompatLocalForage.prototype.createInstance = function (options) {
  return new CompatLocalForage(Object.assign({}, this._config, options || {}));
};
CompatLocalForage.prototype.dropInstance = function (options, callback) {
  var target = options && (options.name || options.storeName)
    ? this.createInstance(options)
    : this;
  return target.clear(typeof options === "function" ? options : callback);
};
var localforageModule = new CompatLocalForage({});
localforageModule.INDEXEDDB = "asyncStorage";
localforageModule.WEBSQL = "webSQLStorage";
localforageModule.LOCALSTORAGE = "localStorageWrapper";
localforageModule.default = localforageModule;
defineBuiltin("localforage", localforageModule);

// --- adm-zip ----------------------------------------------------------------------------
// In-memory zip entries with real stored/deflate reading and stored writing, enough for
// plugins that unpack bundled archives or pack save exports. Encrypted and zip64 archives
// are rejected with an error instead of silently returning partial data.
var compatCrcTable = null;
function compatCrc32(buffer) {
  if (!compatCrcTable) {
    compatCrcTable = [];
    for (var n = 0; n < 256; n++) {
      var c = n;
      for (var k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
      compatCrcTable[n] = c >>> 0;
    }
  }
  var crc = 0xffffffff;
  for (var i = 0; i < buffer.length; i++) {
    crc = compatCrcTable[(crc ^ buffer[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}
function CompatZipEntry(entryName, data, method, compressed) {
  this.entryName = entryName;
  this.name = entryName.split("/").filter(Boolean).pop() || entryName;
  this.isDirectory = entryName.endsWith("/");
  this.comment = "";
  this._data = data || null;
  this._compressed = compressed || null;
  this.header = {
    method: method || 0,
    size: data ? data.length : 0,
    compressedSize: compressed ? compressed.length : data ? data.length : 0,
    crc: data ? compatCrc32(data) : 0,
    time: new Date(),
  };
}
CompatZipEntry.prototype.getData = function () {
  if (this._data) return this._data;
  if (!this._compressed) return Buffer.alloc(0);
  if (this.header.method === 0) {
    this._data = Buffer.from(this._compressed);
  } else if (this.header.method === 8) {
    this._data = builtins.zlib.inflateRawSync(this._compressed);
  } else {
    throw compatError("Unsupported zip compression method " + this.header.method);
  }
  this.header.size = this._data.length;
  return this._data;
};
CompatZipEntry.prototype.getDataAsync = function (callback) {
  var self = this;
  setTimeout(function () {
    try {
      callback(self.getData(), null);
    } catch (error) {
      callback(null, String(error && error.message ? error.message : error));
    }
  }, 0);
};
CompatZipEntry.prototype.setData = function (data) {
  this._data = Buffer.isBuffer(data) ? data : Buffer.from(data == null ? "" : data);
  this._compressed = null;
  this.header.method = 0;
  this.header.size = this._data.length;
  this.header.compressedSize = this._data.length;
  this.header.crc = compatCrc32(this._data);
};
function compatParseZip(buffer) {
  var entries = [];
  var eocd = -1;
  for (var i = buffer.length - 22; i >= Math.max(0, buffer.length - 22 - 65536); i--) {
    if (buffer.readUInt32LE(i) === 0x06054b50) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) throw new Error("Invalid or unsupported zip format. No END header found");
  var count = buffer.readUInt16LE(eocd + 10);
  var offset = buffer.readUInt32LE(eocd + 16);
  if (count === 0xffff || offset === 0xffffffff) {
    throw compatError("zip64 archives are not supported");
  }
  for (var index = 0; index < count; index++) {
    if (buffer.readUInt32LE(offset) !== 0x02014b50) {
      throw new Error("Invalid or unsupported zip format. No CENTRAL header found");
    }
    var flags = buffer.readUInt16LE(offset + 8);
    if (flags & 0x1) throw compatError("Encrypted zip entries are not supported");
    var method = buffer.readUInt16LE(offset + 10);
    var compressedSize = buffer.readUInt32LE(offset + 20);
    var size = buffer.readUInt32LE(offset + 24);
    var nameLength = buffer.readUInt16LE(offset + 28);
    var extraLength = buffer.readUInt16LE(offset + 30);
    var commentLength = buffer.readUInt16LE(offset + 32);
    var localOffset = buffer.readUInt32LE(offset + 42);
    var entryName = buffer.toString("utf8", offset + 46, offset + 46 + nameLength);
    if (buffer.readUInt32LE(localOffset) !== 0x04034b50) {
      throw new Error("Invalid or unsupported zip format. No LOCAL header found");
    }
    var localNameLength = buffer.readUInt16LE(localOffset + 26);
    var localExtraLength = buffer.readUInt16LE(localOffset + 28);
    var dataStart = localOffset + 30 + localNameLength + localExtraLength;
    var compressed = buffer.slice(dataStart, dataStart + compressedSize);
    var entry = new CompatZipEntry(entryName, null, method, compressed);
    entry.header.size = size;
    entry.header.compressedSize = compressedSize;
    entries.push(entry);
    offset += 46 + nameLength + extraLength + commentLength;
  }
  return entries;
}
function CompatAdmZip(input) {
  this._entries = [];
  if (input == null) return;
  var buffer;
  if (typeof input === "string") buffer = fsModule.readFileSync(input);
  else if (Buffer.isBuffer(input)) buffer = input;
  else if (input instanceof Uint8Array) buffer = Buffer.from(input);
  else if (typeof input === "object") return;
  else throw new TypeError("adm-zip input must be a path or Buffer");
  this._entries = compatParseZip(buffer);
}
CompatAdmZip.prototype.getEntries = function () {
  return this._entries.slice();
};
CompatAdmZip.prototype.getEntry = function (name) {
  var entryName = name && typeof name === "object" ? name.entryName : String(name);
  return this._entries.filter(function (entry) { return entry.entryName === entryName; })[0] || null;
};
CompatAdmZip.prototype.getEntryCount = function () {
  return this._entries.length;
};
CompatAdmZip.prototype.forEach = function (callback) {
  this._entries.forEach(callback);
};
CompatAdmZip.prototype.readFile = function (entry) {
  var found = this.getEntry(entry);
  return found ? found.getData() : null;
};
CompatAdmZip.prototype.readFileAsync = function (entry, callback) {
  var found = this.getEntry(entry);
  if (!found) {
    compatCallback(callback, [null, "Entry not found"]);
    return;
  }
  found.getDataAsync(callback);
};
CompatAdmZip.prototype.readAsText = function (entry, encoding) {
  var data = this.readFile(entry);
  return data ? data.toString(encoding || "utf8") : "";
};
CompatAdmZip.prototype.readAsTextAsync = function (entry, callback, encoding) {
  var self = this;
  setTimeout(function () {
    try {
      callback(self.readAsText(entry, encoding), null);
    } catch (error) {
      callback("", String(error && error.message ? error.message : error));
    }
  }, 0);
};
CompatAdmZip.prototype.addFile = function (entryName, content, comment) {
  var entry = new CompatZipEntry(
    String(entryName),
    Buffer.isBuffer(content) ? content : Buffer.from(content == null ? "" : content),
    0,
    null,
  );
  entry.comment = comment || "";
  var existing = this.getEntry(entry.entryName);
  if (existing) this._entries[this._entries.indexOf(existing)] = entry;
  else this._entries.push(entry);
};
CompatAdmZip.prototype.updateFile = function (entry, content) {
  var found = this.getEntry(entry);
  if (found) found.setData(content);
  else this.addFile(String(entry && entry.entryName ? entry.entryName : entry), content);
};
CompatAdmZip.prototype.deleteFile = function (entry) {
  var found = this.getEntry(entry);
  if (found) this._entries.splice(this._entries.indexOf(found), 1);
};
CompatAdmZip.prototype.deleteEntry = CompatAdmZip.prototype.deleteFile;
CompatAdmZip.prototype.addLocalFile = function (localPath, zipPath, zipName) {
  var name = zipName || String(localPath).split("/").pop();
  this.addFile(zipPath ? String(zipPath).replace(/\/?$/, "/") + name : name, fsModule.readFileSync(localPath));
};
CompatAdmZip.prototype.addLocalFolder = function (localPath, zipPath, filter) {
  var self = this;
  var walk = function (directory, prefix) {
    fsModule.readdirSync(directory).forEach(function (name) {
      var full = pathModule.join(directory, name);
      var entryName = prefix ? prefix + "/" + name : name;
      if (typeof filter === "function" && !filter(full)) return;
      if (fsModule.statSync(full).isDirectory()) walk(full, entryName);
      else self.addFile(entryName, fsModule.readFileSync(full));
    });
  };
  walk(String(localPath), zipPath ? String(zipPath).replace(/\/$/, "") : "");
};
CompatAdmZip.prototype.extractEntryTo = function (entry, targetPath, maintainEntryPath, overwrite, keepOriginalPermission, outFileName) {
  var found = this.getEntry(entry);
  if (!found) return false;
  var relative = outFileName || (maintainEntryPath === false ? found.name : found.entryName);
  var destination = pathModule.join(String(targetPath), relative);
  if (!overwrite && fsModule.existsSync(destination)) return false;
  if (found.isDirectory) {
    fsModule.mkdirSync(destination, { recursive: true });
    return true;
  }
  fsModule.mkdirSync(pathModule.dirname(destination), { recursive: true });
  fsModule.writeFileSync(destination, found.getData());
  return true;
};
CompatAdmZip.prototype.extractAllTo = function (targetPath, overwrite) {
  var self = this;
  this._entries.forEach(function (entry) {
    self.extractEntryTo(entry, targetPath, true, overwrite !== false);
  });
};
CompatAdmZip.prototype.extractAllToAsync = function (targetPath, overwrite, keepOriginalPermission, callback) {
  if (typeof keepOriginalPermission === "function") callback = keepOriginalPermission;
  var self = this;
  var promise = Promise.resolve().then(function () {
    self.extractAllTo(targetPath, overwrite);
  });
  if (typeof callback === "function") {
    promise.then(
      function () { callback(); },
      function (error) { callback(error); },
    );
    return undefined;
  }
  return promise;
};
CompatAdmZip.prototype.toBuffer = function (onSuccess, onFail) {
  try {
    var chunks = [];
    var central = [];
    var offset = 0;
    this._entries.forEach(function (entry) {
      var data = entry.getData();
      var name = Buffer.from(entry.entryName, "utf8");
      var crc = compatCrc32(data);
      var local = Buffer.alloc(30);
      local.writeUInt32LE(0x04034b50, 0);
      local.writeUInt16LE(20, 4);
      local.writeUInt16LE(0x800, 6);
      local.writeUInt16LE(0, 8);
      local.writeUInt32LE(crc, 14);
      local.writeUInt32LE(data.length, 18);
      local.writeUInt32LE(data.length, 22);
      local.writeUInt16LE(name.length, 26);
      chunks.push(local, name, data);
      var header = Buffer.alloc(46);
      header.writeUInt32LE(0x02014b50, 0);
      header.writeUInt16LE(20, 4);
      header.writeUInt16LE(20, 6);
      header.writeUInt16LE(0x800, 8);
      header.writeUInt32LE(crc, 16);
      header.writeUInt32LE(data.length, 20);
      header.writeUInt32LE(data.length, 24);
      header.writeUInt16LE(name.length, 28);
      header.writeUInt32LE(entry.isDirectory ? 0x10 : 0, 38);
      header.writeUInt32LE(offset, 42);
      central.push(header, name);
      offset += local.length + name.length + data.length;
    });
    var centralSize = central.reduce(function (sum, chunk) { return sum + chunk.length; }, 0);
    var end = Buffer.alloc(22);
    end.writeUInt32LE(0x06054b50, 0);
    end.writeUInt16LE(this._entries.length, 8);
    end.writeUInt16LE(this._entries.length, 10);
    end.writeUInt32LE(centralSize, 12);
    end.writeUInt32LE(offset, 16);
    var buffer = Buffer.concat(chunks.concat(central, [end]));
    if (typeof onSuccess === "function") {
      onSuccess(buffer);
      return null;
    }
    return buffer;
  } catch (error) {
    if (typeof onFail === "function") {
      onFail(error);
      return null;
    }
    throw error;
  }
};
CompatAdmZip.prototype.toBufferPromise = function () {
  var self = this;
  return Promise.resolve().then(function () {
    return self.toBuffer();
  });
};
CompatAdmZip.prototype.writeZip = function (targetPath, callback) {
  var buffer = this.toBuffer();
  if (typeof callback === "function") {
    try {
      fsModule.writeFileSync(targetPath, buffer);
      compatCallback(callback, [null]);
    } catch (error) {
      compatCallback(callback, [error]);
    }
    return;
  }
  fsModule.writeFileSync(targetPath, buffer);
};
CompatAdmZip.prototype.writeZipPromise = function (targetPath) {
  var self = this;
  return Promise.resolve().then(function () {
    self.writeZip(targetPath);
  });
};
CompatAdmZip.prototype.addZipComment = function (comment) {
  this._comment = String(comment || "");
};
CompatAdmZip.prototype.getZipComment = function () {
  return this._comment || "";
};
CompatAdmZip.prototype.addZipEntryComment = function (entry, comment) {
  var found = this.getEntry(entry);
  if (found) found.comment = String(comment || "");
};
CompatAdmZip.prototype.getZipEntryComment = function (entry) {
  var found = this.getEntry(entry);
  return found ? found.comment : "";
};
defineBuiltin("adm-zip", CompatAdmZip);
