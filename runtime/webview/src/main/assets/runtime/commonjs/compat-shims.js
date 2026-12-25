// --- generic Node compatibility shims ---------------------------------------------------
// Modules MV/MZ plugins require at boot even when the feature behind them is never used
// on Android: dns, domain, vm, tty and timers. The desktop-only modules (electron,
// greenworks, steamworks, localforage, adm-zip) live in desktop-shims.js, which is only
// concatenated when the game fingerprint shows a desktop build. Each shim answers with the real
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
