package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.api.DeploymentLayout
import io.github.gdlbo.makerplay.runtime.api.EngineFingerprint
import io.github.gdlbo.makerplay.runtime.api.FingerprintEngine
import io.github.gdlbo.makerplay.runtime.api.FingerprintValue
import io.github.gdlbo.makerplay.runtime.api.PackageMetadata
import io.github.gdlbo.makerplay.runtime.api.RequirementStatus
import io.github.gdlbo.makerplay.runtime.api.RuntimeEngineMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeProfile
import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import io.github.gdlbo.makerplay.vfs.VfsOpenResult
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class DeploymentInspector(
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun inspect(fileSystem: GameFileSystem): EngineFingerprint =
        withTimeout(INSPECTION_TIMEOUT_MILLIS) {
            withContext(INSPECTION_DISPATCHER) { inspectBlocking(fileSystem) }
        }

    private suspend fun inspectBlocking(fileSystem: GameFileSystem): EngineFingerprint {
        val root = probe(fileSystem, "index.html")
        val www = probe(fileSystem, "www/index.html")
        val prefix = when {
            root.found -> ""
            www.found -> "www/"
            else -> ""
        }
        val layout = when {
            root.found -> DeploymentLayout.ROOT
            www.found -> DeploymentLayout.WWW
            else -> DeploymentLayout.UNKNOWN
        }
        val mzCore = read(fileSystem, "${prefix}js/rmmz_core.js")
        val mvCore = read(fileSystem, "${prefix}js/rpg_core.js")
        val engine = when {
            mzCore.text != null -> FingerprintEngine.MZ
            mvCore.text != null -> FingerprintEngine.MV
            else -> FingerprintEngine.UNKNOWN
        }
        val core = mzCore.text ?: mvCore.text
        val pluginManifest = read(fileSystem, "${prefix}js/plugins.js")
        val manifest = parsePluginManifest(pluginManifest.text)
        val plugins = manifest.plugins
        val pluginManifestUnknown = pluginManifest.found && !manifest.reliable
        val pluginSources = plugins.take(MAX_PLUGIN_FILES).mapNotNull { name ->
            coroutineContext.ensureActive()
            read(fileSystem, "${prefix}js/plugins/$name.js").text
        }
        val packageResult = read(fileSystem, "${prefix}package.json")
        val mainScript = read(fileSystem, "${prefix}js/main.js")
        val inspectedSources = listOfNotNull(core, packageResult.text, mainScript.text) + pluginSources
        return EngineFingerprint(
            engine = engine,
            deploymentLayout = layout,
            coreVersion = core.versionValue(VERSION_PATTERN, "RPGMAKER_VERSION"),
            pixiMajor = core.pixiMajorValue(),
            plugins = io.github.gdlbo.makerplay.runtime.api.ImmutableList.copyOf(plugins),
            requiredGlobals = io.github.gdlbo.makerplay.runtime.api.ImmutableSet.copyOf(inspectedSources.flatMap { requiredGlobalsIn(it) }.toSet()),
            storageStyle = inspectedSources.requirement(STORAGE_PATTERN, pluginManifestUnknown) { source ->
                STORAGE_MARKERS.any { containsWord(source, it) }
            },
            mzNativeSaves = if (supportsMzNativeSaves(fileSystem)) RequirementStatus.REQUIRED else RequirementStatus.NOT_DETECTED,
            mvNativeSaves = if (supportsMvNativeSaves(fileSystem)) RequirementStatus.REQUIRED else RequirementStatus.NOT_DETECTED,
            packageMetadata = packageResult.text?.let(::parsePackageMetadata),
            commonJs = inspectedSources.requirement(COMMON_JS_PATTERN, pluginManifestUnknown) { source ->
                containsWord(source, "require") || containsWord(source, "module.exports")
            },
            nwJs = inspectedSources.requirement(NW_JS_PATTERN, pluginManifestUnknown) { source ->
                containsAtWordStart(source, "nw.")
            },
            nativeAddons = inspectedSources.requirement(NATIVE_ADDON_PATTERN, pluginManifestUnknown) { source ->
                NATIVE_ADDON_MARKERS.any { source.contains(it) }
            },
            unsupportedProcessApis = inspectedSources.requirement(UNSUPPORTED_PROCESS_PATTERN, pluginManifestUnknown) { source ->
                UNSUPPORTED_PROCESS_MARKERS.any { containsWord(source, it) } ||
                    UNSUPPORTED_PROCESS_CALLS.any { containsAtWordStart(source, it) }
            },
            desktopModules = inspectedSources.requirement(DESKTOP_MODULE_PATTERN, pluginManifestUnknown) { source ->
                DESKTOP_MODULE_MARKERS.any { source.contains(it) }
            },
        )
    }

    private fun probe(fileSystem: GameFileSystem, path: String): ReadResult {
        if (fileSystem.resolve(path) != null) return ReadResult(found = true)
        return ReadResult(found = false)
    }

    private suspend fun read(fileSystem: GameFileSystem, path: String): ReadResult {
        coroutineContext.ensureActive()
        nativeRead(fileSystem, path)?.let { bytes ->
            return if (bytes.size > MAX_METADATA_BYTES) {
                ReadResult(found = true)
            } else {
                ReadResult(found = true, text = String(bytes, StandardCharsets.UTF_8))
            }
        }
        val result = fileSystem.open(path)
        if (result !is VfsOpenResult.Found) return ReadResult(found = false)
        result.stream.use { stream ->
            coroutineContext.ensureActive()
            if (result.contentLength > MAX_METADATA_BYTES) return ReadResult(found = true)
            val bytes = stream.readNBytes(MAX_METADATA_BYTES + 1)
            return if (bytes.size > MAX_METADATA_BYTES) ReadResult(found = true) else ReadResult(
                found = true,
                text = String(bytes, StandardCharsets.UTF_8),
            )
        }
    }

    private fun nativeRead(fileSystem: GameFileSystem, path: String): ByteArray? {
        if (!io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.isAvailable()) return null
        val file = fileSystem.absoluteFile(path) ?: return null
        return runCatching {
            io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.nativeReadFile(file.absolutePath)
        }.getOrNull()
    }

    private data class PluginManifest(val plugins: List<String>, val reliable: Boolean)

    /**
     * Parses the `$plugins` array of plugins.js exactly once, deriving both
     * the enabled plugin names and whether the manifest is reliable (a JSON
     * array of objects). The two results stay independent: a manifest of
     * objects whose fields have unexpected types is reliable but yields no
     * plugin names, matching the previous two-parse behaviour.
     */
    private fun parsePluginManifest(script: String?): PluginManifest {
        val unreliable = PluginManifest(emptyList(), reliable = false)
        if (script == null || !script.contains("\$plugins")) return unreliable
        val assignment = PLUGINS_ASSIGNMENT.find(script) ?: return unreliable
        val start = script.indexOf('[', assignment.range.last + 1)
        if (start < 0) return unreliable
        val end = script.indexOf("];", start).takeIf { it >= start } ?: return unreliable
        val array = runCatching {
            json.parseToJsonElement(script.substring(start, end + 1)).jsonArray
        }.getOrNull() ?: return unreliable
        val reliable = array.all { it is JsonObject }
        val plugins = runCatching {
            array.mapNotNull { element ->
                val plugin = element.jsonObject
                val enabled = plugin["status"]?.jsonPrimitive?.booleanOrNull ?: true
                plugin["name"]?.jsonPrimitive?.contentOrNull?.takeIf { enabled && it.isNotBlank() }
            }.distinct().take(MAX_PLUGINS)
        }.getOrDefault(emptyList())
        return PluginManifest(plugins, reliable)
    }

    private fun parsePackageMetadata(text: String): PackageMetadata = runCatching {
        val root = json.parseToJsonElement(text).jsonObject
        PackageMetadata(
            main = root.value("main") ?: FingerprintValue.UNKNOWN,
            nodeMain = root.value("node-main") ?: FingerprintValue.UNKNOWN,
            requestedNwVersion = root.value("nwjs") ?: root.value("nwVersion") ?: FingerprintValue.UNKNOWN,
            requestedChromiumVersion = root.value("chromium") ?: FingerprintValue.UNKNOWN,
        )
    }.getOrDefault(PackageMetadata())

    private fun kotlinx.serialization.json.JsonObject.value(name: String): FingerprintValue<String>? =
        this[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { FingerprintValue.Known(it) }

    private fun String?.versionValue(pattern: Regex, marker: String): FingerprintValue<String> =
        this?.takeIf { it.contains(marker) }
            ?.let { pattern.find(it)?.groupValues?.getOrNull(1)?.let { version -> FingerprintValue.Known(version) } }
            ?: FingerprintValue.UNKNOWN

    private fun String?.pixiMajorValue(): FingerprintValue<Int> =
        this?.takeIf { it.contains("PIXI.VERSION") }
            ?.let { PIXI_PATTERN.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { major -> FingerprintValue.Known(major) } }
            ?: FingerprintValue.UNKNOWN

    /**
     * The regex stays the arbiter; [prefilter] is a necessary condition for
     * it to match, checked with intrinsic substring search. Scanning up to
     * 128 plugin files with six regexes is the expensive path (single-digit
     * MB/s), while a source that fails the prefilter cannot match and is
     * skipped without regex work.
     */
    private fun List<String>.requirement(
        pattern: Regex,
        pluginManifestUnknown: Boolean,
        prefilter: (String) -> Boolean,
    ): RequirementStatus = when {
        pluginManifestUnknown -> RequirementStatus.UNKNOWN
        isEmpty() -> RequirementStatus.UNKNOWN
        any { source -> prefilter(source) && pattern.containsMatchIn(source) } ->
            RequirementStatus.REQUIRED

        else -> RequirementStatus.NOT_DETECTED
    }

    /**
     * Which of [REQUIRED_GLOBALS] appear as whole words. This replaces a
     * `findAll` of `\b(window|document|...)\b` over every source: each
     * marker starts and ends with a word character, so a regex match is
     * exactly an occurrence flanked by non-word characters (or the string
     * ends), and distinct whole-word occurrences never overlap.
     */
    private fun requiredGlobalsIn(source: String): List<String> =
        REQUIRED_GLOBALS.filter { containsWord(source, it) }

    /** True when [word] occurs flanked by non-word characters, as `\bword\b`. */
    private fun containsWord(source: String, word: String): Boolean {
        var from = 0
        while (true) {
            val index = source.indexOf(word, from)
            if (index < 0) return false
            val after = index + word.length
            val beforeOk = index == 0 || !source[index - 1].isRegexWordChar()
            val afterOk = after == source.length || !source[after].isRegexWordChar()
            if (beforeOk && afterOk) return true
            from = index + 1
        }
    }

    /** True when [prefix] occurs at a word start, as `\bprefix`. */
    private fun containsAtWordStart(source: String, prefix: String): Boolean {
        var from = 0
        while (true) {
            val index = source.indexOf(prefix, from)
            if (index < 0) return false
            if (index == 0 || !source[index - 1].isRegexWordChar()) return true
            from = index + 1
        }
    }

    // Java regex \w without UNICODE_CHARACTER_CLASS, which Kotlin's Regex
    // does not enable by default.
    private fun Char.isRegexWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

    private data class ReadResult(val found: Boolean, val text: String? = null)

    internal companion object {
        private val INSPECTION_EXECUTOR = ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8),
            ThreadPoolExecutor.AbortPolicy(),
        ).apply { allowCoreThreadTimeOut(true) }
        val INSPECTION_DISPATCHER = INSPECTION_EXECUTOR.asCoroutineDispatcher()

        internal fun inspectionSchedulerBounds(): Pair<Int, Int> =
            INSPECTION_EXECUTOR.maximumPoolSize to INSPECTION_EXECUTOR.queue.remainingCapacity()
        const val INSPECTION_TIMEOUT_MILLIS = 5_000L
        const val MAX_METADATA_BYTES = 256 * 1024
        const val MAX_PLUGINS = 512
        const val MAX_PLUGIN_FILES = 128
        val VERSION_PATTERN = Regex("RPGMAKER_VERSION\\s*=\\s*[\\\"']([^\\\"']+)[\\\"']")
        val PIXI_PATTERN = Regex("PIXI\\.VERSION\\s*=\\s*[\\\"'](\\d+)")
        val PLUGINS_ASSIGNMENT = Regex("(?:var|let|const)?\\s*\\${'$'}plugins\\s*=")
        // Prefilter markers for the patterns below: each is a necessary
        // condition for its pattern, so a source without the marker cannot
        // match and never reaches the regex.
        val REQUIRED_GLOBALS = listOf("window", "document", "localStorage", "indexedDB", "nw", "process")
        val STORAGE_MARKERS = listOf("localStorage", "indexedDB", "StorageManager", "DataManager")
        val NATIVE_ADDON_MARKERS = listOf(".node", "bindings", "node-gyp-build", "prebuild-install")
        val UNSUPPORTED_PROCESS_MARKERS = listOf("child_process", "worker_threads", "cluster")
        val UNSUPPORTED_PROCESS_CALLS = listOf("process.spawn", "process.kill", "process.binding")
        val DESKTOP_MODULE_MARKERS =
            listOf("electron", "greenworks", "steamworks", "localforage", "adm-zip")
        val STORAGE_PATTERN = Regex("\\b(localStorage|indexedDB|StorageManager|DataManager)\\b")
        val COMMON_JS_PATTERN = Regex("\\brequire\\s*\\(|\\bmodule\\.exports\\b")
        val NW_JS_PATTERN = Regex("\\bnw\\.")
        val NATIVE_ADDON_PATTERN = Regex("\\.node[\\\"']|[\\\"']bindings[\\\"']|\\bbindings\\s*\\(|node-gyp-build|prebuild-install")
        val UNSUPPORTED_PROCESS_PATTERN = Regex("\\b(child_process|worker_threads|cluster)\\b|\\bprocess\\.(spawn|kill|binding)")
        // Quoted module ids only: a bare word in a comment or string does
        // not pull the desktop shims in, a require('electron') does.
        val DESKTOP_MODULE_PATTERN =
            Regex("['\"`](electron|greenworks|steamworks(\\.js)?|localforage|adm-zip)['\"`]")
    }
}

/**
 * Whether the CommonJS bundle (211 KiB of document-start compile) is
 * injected at all. Only a fingerprint that positively scanned the core,
 * main.js, package.json and the enabled plugins and found no Node surface
 * skips it; UNKNOWN (unreadable manifest, oversized sources) keeps the
 * bundle, because a wrong skip breaks the game at boot while a wrong
 * keep only costs compile time. A package.json alone keeps it: that is
 * an NW.js desktop build whose entry may require() outside the scan.
 */
internal fun EngineFingerprint.needsCommonJsBundle(): Boolean =
    commonJs != RequirementStatus.NOT_DETECTED ||
        nwJs != RequirementStatus.NOT_DETECTED ||
        nativeAddons != RequirementStatus.NOT_DETECTED ||
        unsupportedProcessApis != RequirementStatus.NOT_DETECTED ||
        desktopModules != RequirementStatus.NOT_DETECTED ||
        packageMetadata != null ||
        "nw" in requiredGlobals ||
        "process" in requiredGlobals

/**
 * Whether the desktop shims (Steam/Electron/localforage/adm-zip, ~54 KiB)
 * are concatenated into the bundle. A game that only require()s fs/path
 * from a plugin, with no package.json and no desktop module or nw.*
 * usage in the scan, skips them; require('electron') there then fails
 * with MODULE_NOT_FOUND, which is the branch a web build already takes.
 */
internal fun EngineFingerprint.needsDesktopShims(): Boolean =
    packageMetadata != null ||
        nwJs != RequirementStatus.NOT_DETECTED ||
        desktopModules != RequirementStatus.NOT_DETECTED

internal object RuntimeProfileResolver {
    fun resolve(
        fingerprint: EngineFingerprint,
        settings: RuntimeSettings,
    ): RuntimeProfile {
        val immutableFingerprint = fingerprint.copy(
            plugins = io.github.gdlbo.makerplay.runtime.api.ImmutableList.copyOf(fingerprint.plugins),
            requiredGlobals = io.github.gdlbo.makerplay.runtime.api.ImmutableSet.copyOf(fingerprint.requiredGlobals),
        )
        val selected = when (settings.engineMode) {
            RuntimeEngineMode.AUTO -> when (fingerprint.engine) {
                FingerprintEngine.MZ -> RuntimeEngineMode.MZ
                FingerprintEngine.MV -> RuntimeEngineMode.MV
                FingerprintEngine.UNKNOWN -> RuntimeEngineMode.AUTO
            }
            else -> settings.engineMode
        }
        return RuntimeProfile(
            fingerprint = immutableFingerprint,
            settings = settings,
            selectedEngine = selected,
            useMzNativeSaves = (settings.engineMode == RuntimeEngineMode.MZ ||
                settings.engineMode == RuntimeEngineMode.AUTO && fingerprint.mzNativeSaves == RequirementStatus.REQUIRED) &&
                fingerprint.mzNativeSaves == RequirementStatus.REQUIRED,
            useMvNativeSaves = (settings.engineMode == RuntimeEngineMode.MV ||
                settings.engineMode == RuntimeEngineMode.AUTO && fingerprint.mvNativeSaves == RequirementStatus.REQUIRED) &&
                fingerprint.mvNativeSaves == RequirementStatus.REQUIRED,
            moduleDecisions = io.github.gdlbo.makerplay.runtime.api.ImmutableMap.copyOf(buildMap {
                put("layout", "enabled:deployment=${fingerprint.deploymentLayout}")
                put("frame-resilience", "enabled:engine=${fingerprint.engine}")
                put("frame-rate", if (settings.fpsLimit != null || settings.showFpsCounter) "enabled:user-frame-setting" else "disabled:no-frame-setting")
                put("steam", if (settings.modules.steamCompatibility) "enabled:setting+engine=${fingerprint.engine}" else "disabled:user-setting")
                put("legacy", if (settings.legacyCompatibility) "enabled:setting+pixi=${fingerprint.pixiMajor}" else "disabled:user-setting")
                put("performance", if (settings.modules.performanceOptimization) "enabled:setting+plugins=${fingerprint.plugins.size}" else "disabled:user-setting")
                put("visual-boosts", if (settings.modules.visualBoosts) "enabled:user-setting" else "disabled:user-setting")
                put(
                    "common-js",
                    if (fingerprint.needsCommonJsBundle()) {
                        "enabled:commonjs=${fingerprint.commonJs.name.lowercase()}" +
                            ",nw=${fingerprint.nwJs.name.lowercase()}" +
                            ",desktop=${fingerprint.desktopModules.name.lowercase()}" +
                            ",package=${fingerprint.packageMetadata != null}"
                    } else {
                        "disabled:not-detected"
                    },
                )
                put(
                    "desktop-shims",
                    if (fingerprint.needsDesktopShims()) "enabled:desktop-build" else "disabled:not-detected",
                )
                put("nw-js", "${fingerprint.nwJs.name.lowercase()}:detected-nwjs")
                put("native-addons", "${fingerprint.nativeAddons.name.lowercase()}:detected-native-addon")
                put("unsupported-process", "${fingerprint.unsupportedProcessApis.name.lowercase()}:detected-process-api")
                put("worker-budget", if (settings.modules.limitWorkerCount) "enabled:user-setting" else "disabled:user-setting")
                put("diagnostics", if (settings.modules.diagnosticsBridge) "enabled:user-setting" else "disabled:user-setting")
                put("cheats", if (settings.modules.cheatBridge) "enabled:lazy-on-first-command" else "disabled:user-setting")
                put("save-mz", "${fingerprint.mzNativeSaves.name.lowercase()}:detected-mz-save-manager")
                put("save-mv", "${fingerprint.mvNativeSaves.name.lowercase()}:detected-mv-save-manager")
            }),
        )
    }
}
