// --- host builtins ----------------------------------------------------------------------
// Leaf modules that map onto the host platform: os, tty, url, querystring, constants and the
// streaming UTF-8 decoder.

defineBuiltin("string_decoder", {
  StringDecoder: function StringDecoder(encoding) {
    var name = String(encoding || "utf8").toLowerCase();
    var label =
      name === "utf16le" || name === "ucs2" || name === "ucs-2"
        ? "utf-16le"
        : name === "latin1" || name === "binary"
          ? "windows-1252"
          : name;
    this.encoding = name;
    try {
      this._decoder = new TextDecoder(label);
    } catch (_) {
      this._decoder = new TextDecoder("utf-8");
    }
    this.write = function (value) {
      return this._decoder.decode(asBytes(value), { stream: true });
    };
    this.end = function (value) {
      return value === undefined ? this._decoder.decode() : this._decoder.decode(asBytes(value));
    };
  },
});
// Host facts games read; values the sandbox cannot know are reported as zeros.
defineBuiltin("os", {
  platform: function () {
    return "android";
  },
  arch: function () {
    return processModule.arch;
  },
  hostname: function () {
    return "makerplay";
  },
  homedir: function () {
    return "/data";
  },
  tmpdir: function () {
    return "/data/tmp";
  },
  EOL: "\n",
  endianness: function () {
    return "LE";
  },
  availableParallelism: function () {
    return navigator.hardwareConcurrency || 2;
  },
  cpus: function () {
    var count = navigator.hardwareConcurrency || 2;
    var times = { user: 0, nice: 0, sys: 0, idle: 0, irq: 0 };
    var list = [];
    for (var index = 0; index < count; index++)
      list.push({ model: "MakerPlay CPU", speed: 0, times: times });
    return list;
  },
  totalmem: function () {
    return 0;
  },
  freemem: function () {
    return 0;
  },
  loadavg: function () {
    return [0, 0, 0];
  },
  uptime: function () {
    return performance.now() / 1000;
  },
  type: function () {
    return "Android";
  },
  release: function () {
    return navigator.userAgent;
  },
  networkInterfaces: function () {
    return {};
  },
  userInfo: function () {
    return { username: "joiplay", uid: -1, gid: -1, shell: null, homedir: "/data" };
  },
  version: function () {
    return navigator.userAgent;
  },
  machine: function () {
    return processModule.arch;
  },
  devNull: "/dev/null",
  constants: {
    signals: { SIGINT: 2, SIGTERM: 15, SIGKILL: 9, SIGHUP: 1 },
    errno: { ENOENT: 2, EACCES: 13, EEXIST: 17, ENOTDIR: 20, EISDIR: 21, EINVAL: 22 },
    priority: {
      PRIORITY_LOW: 19,
      PRIORITY_BELOW_NORMAL: 10,
      PRIORITY_NORMAL: 0,
      PRIORITY_ABOVE_NORMAL: -7,
      PRIORITY_HIGH: -14,
      PRIORITY_HIGHEST: -20,
    },
  },
  getPriority: function () {
    return 0;
  },
  setPriority: function () {},
});
defineBuiltin("tty", {
  isatty: function () {
    return false;
  },
  ReadStream: function () {},
  WriteStream: function () {},
});
defineBuiltin("constants", {
  F_OK: 0,
  R_OK: 4,
  W_OK: 2,
  X_OK: 1,
  O_RDONLY: 0,
  O_WRONLY: 1,
  O_RDWR: 2,
  O_CREAT: 64,
  O_EXCL: 128,
  O_TRUNC: 512,
  O_APPEND: 1024,
  S_IFMT: 61440,
  S_IFREG: 32768,
  S_IFDIR: 16384,
  S_IFLNK: 40960,
  ENOENT: 2,
  EACCES: 13,
  EEXIST: 17,
  ENOTDIR: 20,
  EISDIR: 21,
  EINVAL: 22,
  SIGINT: 2,
  SIGTERM: 15,
  SIGKILL: 9,
});
var querystringModule = {
  escape: function (value) {
    return encodeURIComponent(String(value));
  },
  unescape: function (value) {
    try {
      return decodeURIComponent(String(value).replace(/\+/g, " "));
    } catch (_) {
      return String(value);
    }
  },
  stringify: function (value, separator, equals) {
    separator = separator || "&";
    equals = equals || "=";
    if (!value || typeof value !== "object") return "";
    var parts = [];
    Object.keys(value).forEach(function (key) {
      var item = value[key];
      var values = Array.isArray(item) ? item : [item];
      values.forEach(function (entry) {
        var text =
          entry === null || entry === undefined
            ? ""
            : typeof entry === "object"
              ? ""
              : String(entry);
        parts.push(
          querystringModule.escape(key) + equals + querystringModule.escape(text),
        );
      });
    });
    return parts.join(separator);
  },
  parse: function (value, separator, equals) {
    separator = separator || "&";
    equals = equals || "=";
    var output = Object.create(null);
    String(value || "")
      .split(separator)
      .forEach(function (pair) {
        if (!pair) return;
        var at = pair.indexOf(equals);
        var key = querystringModule.unescape(at < 0 ? pair : pair.slice(0, at));
        var item = at < 0 ? "" : querystringModule.unescape(pair.slice(at + equals.length));
        if (Object.prototype.hasOwnProperty.call(output, key)) {
          if (Array.isArray(output[key])) output[key].push(item);
          else output[key] = [output[key], item];
        } else {
          output[key] = item;
        }
      });
    return output;
  },
};
querystringModule.encode = querystringModule.stringify;
querystringModule.decode = querystringModule.parse;
defineBuiltin("querystring", querystringModule);
defineBuiltin("url", {
  URL: root.URL,
  URLSearchParams: root.URLSearchParams,
  pathToFileURL: function (path) {
    var resolved = pathModule.resolve(path);
    return new URL(
      "file://" +
        resolved
          .split("/")
          .map(function (segment) {
            return encodeURIComponent(segment);
          })
          .join("/"),
    );
  },
  fileURLToPath: function (url) {
    var parsed = url instanceof URL ? url : new URL(String(url));
    return decodeURIComponent(parsed.pathname);
  },
  domainToASCII: function (domain) {
    try {
      return new URL("http://" + domain).hostname;
    } catch (_) {
      return "";
    }
  },
  domainToUnicode: function (domain) {
    return String(domain);
  },
  // Legacy url.parse/format/resolve still appear in older NW.js plugins.
  parse: function (value, parseQuery) {
    var parsed;
    try {
      parsed = new URL(String(value), "file:///game/");
    } catch (_) {
      return { href: String(value), pathname: String(value), query: parseQuery ? {} : null };
    }
    return {
      href: parsed.href,
      protocol: parsed.protocol,
      host: parsed.host,
      hostname: parsed.hostname,
      port: parsed.port,
      pathname: decodeURIComponent(parsed.pathname),
      search: parsed.search,
      hash: parsed.hash,
      query: parseQuery
        ? querystringModule.parse(parsed.search.replace(/^\?/, ""))
        : parsed.search.replace(/^\?/, "") || null,
      path: decodeURIComponent(parsed.pathname) + parsed.search,
    };
  },
  format: function (value) {
    if (value instanceof URL) return value.href;
    if (!value || typeof value !== "object") return String(value || "");
    var protocol = value.protocol || "file:";
    var host = value.host || value.hostname || "";
    var pathname = value.pathname || value.path || "";
    var search =
      value.search ||
      (value.query
        ? "?" +
          (typeof value.query === "string"
            ? value.query
            : querystringModule.stringify(value.query))
        : "");
    return protocol + "//" + host + pathname + search + (value.hash || "");
  },
  resolve: function (from, to) {
    return new URL(String(to), new URL(String(from), "file:///game/")).href;
  },
});
defineBuiltin("punycode", {
  ucs2: {
    decode: function (value) {
      return Array.from(String(value), function (ch) {
        return ch.codePointAt(0);
      });
    },
    encode: function (points) {
      return Array.from(points, function (point) {
        return String.fromCodePoint(point);
      }).join("");
    },
  },
  decode: function (value) {
    return String(value);
  },
  encode: function (value) {
    return String(value);
  },
  toASCII: function (value) {
    return String(value);
  },
  toUnicode: function (value) {
    return String(value);
  },
});
defineBuiltin("_process", processModule);
defineBuiltin("worker_threads", {
  isMainThread: true,
  parentPort: null,
  workerData: null,
  Worker: function () {
    throw new Error("worker_threads is not supported");
  },
});
