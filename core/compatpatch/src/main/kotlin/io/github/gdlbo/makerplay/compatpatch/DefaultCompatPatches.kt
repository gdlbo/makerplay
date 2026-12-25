package io.github.gdlbo.makerplay.compatpatch

/**
 * Starter patch table, organized by problem class rather than by game.
 *
 * Every entry is an original transformation written for this runtime: the
 * searched fragments are the shapes shipped MV/MZ core and plugin code is
 * known to contain, and the replacements are ours. A patch must stay narrow
 * (scope + markers), keep the script syntactically valid in the context it
 * matches, and degrade to a no-op or a console warning instead of a crash or
 * a blocking dialog. Add new entries with a synthetic test fragment first;
 * see the module README for the rules.
 */
object DefaultCompatPatches {

    val all: List<CompatPatch> = listOf(
        // -- Parser hazards -------------------------------------------------
        CompatPatch(
            id = "logger-import-meta",
            category = "parser-hazard",
            comment = "The bundled logger library resolves paths through " +
                "import.meta inside a classic script, which is a parse error " +
                "in the WebView; document.baseURI is the same base for a " +
                "script served from the game origin.",
            scope = PatchScope.ANY_SCRIPT,
            kind = PatchKind.LITERAL,
            find = "return new URL(p, import.meta.url).pathname",
            replace = "return new URL(p, document.baseURI).pathname",
            exactPaths = setOf("js/libs/logger.js"),
        ),

        // -- Encrypted assets ------------------------------------------------
        CompatPatch(
            id = "decrypter-header-wrong",
            category = "encrypted-assets",
            comment = "When a plain (unencrypted) asset is requested through " +
                "the encrypted path, the core Decrypter throws \"Header is " +
                "wrong\" and the game stops. Returning the buffer untouched " +
                "lets the image/audio decoder judge the bytes instead.",
            scope = PatchScope.CORE_SCRIPT,
            kind = PatchKind.REGEX,
            find = """throw\s+new\s+Error\s*\(\s*(['"])Header is wrong\1\s*\)\s*;?""",
            replace = "return arrayBuffer;",
            requiredMarkers = listOf("Decrypter", "Header is wrong"),
        ),

        // -- Oversized canvases (wordwrap vs max texture size) ---------------
        CompatPatch(
            id = "bitmap-canvas-texture-cap",
            category = "oversized-canvas",
            comment = "Wordwrap plugins grow a Bitmap canvas to fit a whole " +
                "text; past the GPU max texture size WebGL refuses the " +
                "upload and the window renders black. Capping the canvas " +
                "dimension clips the overflow instead of losing the window.",
            scope = PatchScope.CORE_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(this\._canvas\.(?:width|height)\s*=\s*)(Math\.max\([^;]+?\))(\s*;)""",
            replace = """${'$'}1Math.min(${'$'}2, {{maxTextureSize}})${'$'}3""",
            requiredMarkers = listOf("Bitmap", "this._canvas"),
        ),
        CompatPatch(
            id = "bitmap-resize-texture-cap",
            category = "oversized-canvas",
            comment = "Bitmap.resize assigns the requested size to locals " +
                "before creating the canvas; cap there too so the stored " +
                "width/height agree with the capped canvas.",
            scope = PatchScope.CORE_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?m)^(\s*)(width|height)\s*=\s*Math\.max\(([^;\n]+?),\s*1\s*\)\s*;""",
            replace = """${'$'}1${'$'}2 = Math.min(Math.max(${'$'}3, 1), {{maxTextureSize}});""",
            requiredMarkers = listOf("Bitmap"),
            anyMarkers = listOf("Bitmap.prototype.resize", "resize(width"),
        ),

        // -- Missing optional libraries --------------------------------------
        CompatPatch(
            id = "fpsmeter-missing",
            category = "missing-library",
            comment = "Some deployments ship the core FPS meter hook without " +
                "js/libs/fpsmeter.js, so constructing FPSMeter throws during " +
                "Graphics setup. Substitute a stub with the same surface.",
            scope = PatchScope.ANY_SCRIPT,
            kind = PatchKind.REGEX,
            find = """new\s+FPSMeter\s*\(""",
            replace = """new (typeof FPSMeter !== "undefined" ? FPSMeter : """ +
                """function () { this.hide = function () {}; this.show = function () {}; """ +
                """this.tickStart = function () {}; this.tick = function () {}; })(""",
            requiredMarkers = listOf("FPSMeter"),
        ),
        CompatPatch(
            id = "fontfaceobserver-missing",
            category = "missing-library",
            comment = "Font loading goes through FontFaceObserver, which is " +
                "absent in some deployments and in font plugins that assume " +
                "the library was bundled. A stub whose load() resolves lets " +
                "the game continue with the fallback font.",
            scope = PatchScope.ANY_SCRIPT,
            kind = PatchKind.REGEX,
            find = """new\s+FontFaceObserver\s*\(""",
            replace = """new (typeof FontFaceObserver !== "undefined" ? FontFaceObserver : """ +
                """function () { this.load = function () { return Promise.resolve(); }; })(""",
            requiredMarkers = listOf("FontFaceObserver"),
        ),

        // -- Audio worker ------------------------------------------------------
        CompatPatch(
            id = "vorbis-decoder-worker-stub",
            category = "audio-worker",
            comment = "The bundled Vorbis decoder spawns a Worker to decode " +
                "Ogg audio; that worker script cannot load from the game " +
                "origin in the WebView, so audio setup fails instead of " +
                "falling back. A stub worker that answers decode requests " +
                "with an empty result keeps setup running and the track silent.",
            scope = PatchScope.ANY_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?<![\w$.])new\s+(?:(?:window|self|globalThis)\s*\.\s*)?Worker\s*\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)""",
            replace = """
                (function () {
                    var listeners = {};
                    var terminated = false;
                    function emptyResult(request) {
                        var result = {
                            type: "decode",
                            buffer: null,
                            channels: [],
                            sampleRate: 0,
                            length: 0,
                            duration: 0
                        };
                        if (request && typeof request === "object") {
                            if ("id" in request) result.id = request.id;
                            if ("requestId" in request) result.requestId = request.requestId;
                        }
                        return result;
                    }
                    function isDecodeRequest(data) {
                        if (typeof data === "string") return /decode/i.test(data);
                        if (!data || typeof data !== "object") return false;
                        if (typeof ArrayBuffer !== "undefined" &&
                                (data instanceof ArrayBuffer || ArrayBuffer.isView(data))) {
                            return true;
                        }
                        var kind = data.type || data.command || data.action || data.cmd;
                        if (typeof kind === "string") return /decode/i.test(kind);
                        return true;
                    }
                    function emit(data) {
                        var event = {
                            type: "message",
                            data: data,
                            target: stub,
                            currentTarget: stub
                        };
                        var handlers = (listeners.message || []).slice();
                        handlers.forEach(function (handler) { handler.call(stub, event); });
                        if (typeof stub.onmessage === "function") stub.onmessage(event);
                    }
                    function terminate() {
                        terminated = true;
                        listeners = {};
                        stub.onmessage = null;
                        stub.onerror = null;
                    }
                    var stub = {
                        onmessage: null,
                        onerror: null,
                        postMessage: function (data) {
                            if (terminated || !isDecodeRequest(data)) return;
                            setTimeout(function () {
                                if (!terminated) emit(emptyResult(data));
                            }, 0);
                        },
                        decode: function () {
                            return Promise.resolve(emptyResult(null));
                        },
                        addEventListener: function (type, handler) {
                            if (typeof handler !== "function") return;
                            (listeners[type] = listeners[type] || []).push(handler);
                        },
                        removeEventListener: function (type, handler) {
                            var handlers = listeners[type];
                            if (!handlers) return;
                            var index = handlers.indexOf(handler);
                            if (index >= 0) handlers.splice(index, 1);
                        },
                        terminate: terminate,
                        close: terminate
                    };
                    return stub;
                })()
            """.trimIndent(),
            exactPaths = setOf("js/libs/vorbisdecoder.js"),
            requiredMarkers = listOf("Worker"),
            maxReplacements = 1,
        ),

        // -- Blocking plugin dialogs -----------------------------------------
        CompatPatch(
            id = "fossil-first-plugin-block",
            category = "plugin-dialog",
            comment = "FOSSIL refuses to run unless it is the first plugin " +
                "and stops the game with an error. The shipped order is " +
                "what the game was tested with on desktop; warn and let it " +
                "try instead of hard-blocking on mobile.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?:throw\s+new\s+Error|alert)\s*\(\s*(['"][^'"]*needs to be the first plugin[^'"]*['"](?:\s*\+\s*['"][^'"]*['"])*)\s*\)\s*;?""",
            replace = """console.warn(${'$'}1);""",
            requiredMarkers = listOf("FOSSIL", "first plugin"),
        ),
        CompatPatch(
            id = "plugin-alert-dialog",
            category = "plugin-dialog",
            comment = "Plugins report order/version/dependency problems with " +
                "alert(), which is a blocking native dialog in the WebView " +
                "and often fires for checks that pass on desktop. The same " +
                "text goes to the console, where diagnostics already collect it.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?<![\w$.])alert\s*\(\s*(['"][^'"]*(?:plugin|Plugin|version|Version|order|Order|error|Error|required|Required|missing|Missing)[^'"]*['"])""",
            replace = """console.warn(${'$'}1""",
            requiredMarkers = listOf("alert"),
        ),
        CompatPatch(
            id = "plugin-print-error-dialog",
            category = "plugin-dialog",
            comment = "Graphics.printError paints the engine error screen; " +
                "plugins call it for non-fatal formula/plugin errors, " +
                "leaving a dead error overlay over a running game. Core " +
                "scripts keep the real error screen for actual crashes.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """Graphics\.printError\s*\(""",
            replace = "console.error(",
            requiredMarkers = listOf("Graphics.printError"),
        ),

        // -- Missing globals ---------------------------------------------------
        CompatPatch(
            id = "imported-global-guard",
            category = "missing-global",
            comment = "Plugins probe other plugins through the Imported " +
                "registry; when no loaded plugin created it yet, the probe " +
                "itself throws. Reading through an empty object keeps the " +
                "probe false, and member assignment still works.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?<![\w$.])Imported\.""",
            replace = """(typeof Imported !== "undefined" ? Imported : {}).""",
            requiredMarkers = listOf("Imported."),
        ),
        CompatPatch(
            id = "loadidset-global-guard",
            category = "missing-global",
            comment = "Save-menu plugins read a bare loadidset global that a " +
                "companion plugin was supposed to define; without it the " +
                "read throws. Default to slot 0. Skipped when the file " +
                "declares the global itself.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?<![\w$.])loadidset\b(?!\s*=(?!=))""",
            replace = """(typeof loadidset !== "undefined" ? loadidset : 0)""",
            requiredMarkers = listOf("loadidset"),
            absentMarkers = listOf(
                "var loadidset",
                "let loadidset",
                "const loadidset",
                "window.loadidset",
                "globalThis.loadidset",
            ),
        ),
        CompatPatch(
            id = "saveload-menu-flag-guard",
            category = "missing-global",
            comment = "Same class as loadidset: a bare SaveLoadMenuFlg flag " +
                "read before its defining plugin ran. Default to false.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(?<![\w$.])SaveLoadMenuFlg\b(?!\s*=(?!=))""",
            replace = """(typeof SaveLoadMenuFlg !== "undefined" ? SaveLoadMenuFlg : false)""",
            requiredMarkers = listOf("SaveLoadMenuFlg"),
            absentMarkers = listOf(
                "var SaveLoadMenuFlg",
                "let SaveLoadMenuFlg",
                "const SaveLoadMenuFlg",
                "window.SaveLoadMenuFlg",
                "globalThis.SaveLoadMenuFlg",
            ),
        ),

        // -- Null accesses -----------------------------------------------------
        CompatPatch(
            id = "game-switches-variables-null",
            category = "null-access",
            comment = "Plugins read switches/variables during setup, before " +
                "a new game created them, and crash on the null global. " +
                "Optional chaining yields undefined, which condition checks " +
                "already treat as off/empty.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """\${'$'}game(Switches|Variables)\.(value|setValue)\s*\(""",
            replace = """\${'$'}game${'$'}1?.${'$'}2(""",
            anyMarkers = listOf("${'$'}gameSwitches", "${'$'}gameVariables"),
        ),
        CompatPatch(
            id = "bitmap-field-null",
            category = "null-access",
            comment = "Window/sprite plugins call methods on this._bitmap " +
                "before the bitmap exists. Optional chaining on method " +
                "calls only, so assignments to _bitmap fields stay valid.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """this\._bitmap\.(\w+)\s*\(""",
            replace = """this._bitmap?.${'$'}1(""",
            requiredMarkers = listOf("this._bitmap."),
        ),

        // -- Broken plugin parameters ------------------------------------------
        CompatPatch(
            id = "plugin-parameters-json-parse",
            category = "plugin-parameters",
            comment = "Struct/array parameters are JSON.parse'd straight " +
                "from PluginManager.parameters; a parameter the deployment " +
                "dropped makes JSON.parse(undefined) throw at load. Parse " +
                "null instead and let the plugin's own defaults apply.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """JSON\.parse\(\s*(PluginManager\.parameters\([^)]*\)\s*\[[^\]]*\])\s*\)""",
            replace = """JSON.parse(${'$'}1 || "null")""",
            requiredMarkers = listOf("PluginManager.parameters", "JSON.parse"),
        ),
        CompatPatch(
            id = "plugin-parameters-number-parse",
            category = "plugin-parameters",
            comment = "Numeric parameters (font sizes, offsets) parse to " +
                "NaN when the parameter is missing or malformed, and NaN " +
                "then poisons canvas state. Fall back to 0.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(parseInt|parseFloat)\s*\(\s*(PluginManager\.parameters\([^)]*\)\s*\[[^\]]*\])\s*(,[^)]*)?\)""",
            replace = """(${'$'}1(${'$'}2${'$'}3) || 0)""",
            requiredMarkers = listOf("PluginManager.parameters"),
            anyMarkers = listOf("parseInt", "parseFloat"),
        ),

        // -- Desktop-environment detection -------------------------------------
        CompatPatch(
            id = "brython-isnode",
            category = "desktop-detection",
            comment = "Brython decides it runs under Node because the " +
                "CommonJS shims provide module/process, then takes Node " +
                "file paths that do not exist here. Force the browser path.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(\bisNode\s*=\s*)[^;\n]+;""",
            replace = """${'$'}1false;""",
            requiredMarkers = listOf("Brython", "isNode"),
        ),

        // -- MV plugin shape under MZ ------------------------------------------
        CompatPatch(
            id = "spriteset-map-balloon-sprites",
            category = "engine-shape",
            comment = "MV-style Spriteset_Map.initialize overrides do not " +
                "create the _balloonSprites array MZ core updates every " +
                "frame, crashing on map entry. Initialize it if absent; " +
                "harmless on MV, where the field is simply unused.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(Spriteset_Map\.prototype\.initialize\s*=\s*function\s*\([^)]*\)\s*\{)""",
            replace = """${'$'}1 this._balloonSprites = this._balloonSprites || [];""",
            requiredMarkers = listOf("Spriteset_Map.prototype.initialize"),
        ),

        // -- Script location -----------------------------------------------------
        CompatPatch(
            id = "current-script-src",
            category = "script-location",
            comment = "Plugins loaded through PluginManager compute their " +
                "own folder from document.currentScript.src, which is null " +
                "for dynamically inserted scripts. Fall back to the " +
                "document base, the game root.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """document\.currentScript\.src\b""",
            replace = "(document.currentScript ? document.currentScript.src : document.baseURI)",
            requiredMarkers = listOf("document.currentScript"),
        ),

        // -- Video playback ------------------------------------------------------
        CompatPatch(
            id = "core-video-play-promise",
            category = "video",
            comment = "HTMLVideoElement.play() returns a promise in the " +
                "WebView; an autoplay-policy rejection is unhandled and " +
                "surfaces as a game error. Swallow the rejection and guard " +
                "a missing video element.",
            scope = PatchScope.CORE_SCRIPT,
            kind = PatchKind.REGEX,
            find = """this\._video\.play\(\)\s*;""",
            replace = "this._video?.play()?.catch?.(function () {});",
            requiredMarkers = listOf("this._video.play"),
        ),
        CompatPatch(
            id = "movie-picture-video-play-promise",
            category = "video",
            comment = "MoviePicture-style plugins bind a video element to a " +
                "picture and call play() the same way; same unhandled " +
                "rejection class as the core video path.",
            scope = PatchScope.PLUGIN_SCRIPT,
            kind = PatchKind.REGEX,
            find = """(\b\w*[Vv]ideo\w*\.play\(\))\s*;""",
            replace = """${'$'}1?.catch?.(function () {});""",
            requiredMarkers = listOf("MoviePicture"),
        ),
    )
}
