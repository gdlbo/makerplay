package io.github.gdlbo.makerplay.runtime.webview.internal.assets

import android.content.res.AssetManager

internal data class RuntimeScripts(
    val layout: String,
    val steamCompatibility: String,
    val legacyCompatibility: String,
    val frameResilience: String,
    val performanceOptimization: String,
    val memoryHooks: String,
    val visualBoosts: String,
    val networkFallbacks: List<RuntimeNetworkFallback>,
    val frameRate: String,
    val commonJs: String,
    val workerBudget: String,
    val disableVibration: String,
    val diagnosticsBridge: String,
    val cheatBridge: String,
    val translatorBridge: String,
    val inputBridge: String,
    val mvSaveBridge: String,
    val mzSaveBridge: String,
)

internal data class RuntimeNetworkFallback(
    val scheme: String,
    val host: String,
    val path: String,
    val mimeType: String,
    val body: ByteArray,
)

internal object RuntimeScriptAssets {
    @Volatile
    private var cached: RuntimeScripts? = null

    fun load(assets: AssetManager): RuntimeScripts = cached ?: synchronized(this) {
        cached ?: RuntimeScripts(
            layout = assets.readUtf8("runtime/runtime-layout.js"),
            steamCompatibility = assets.readUtf8("runtime/steam-compatibility.js"),
            legacyCompatibility = assets.readUtf8("runtime/legacy-compatibility.js"),
            frameResilience = assets.readUtf8("runtime/frame-resilience.js"),
            performanceOptimization = assets.readUtf8("runtime/performance-optimization.js"),
            memoryHooks = assets.readUtf8("runtime/memory-hooks.js"),
            visualBoosts = assets.readUtf8("runtime/visual-boosts.js"),
            networkFallbacks = NETWORK_FALLBACK_ASSETS.map { asset ->
                RuntimeNetworkFallback(
                    scheme = asset.scheme,
                    host = asset.host,
                    path = asset.path,
                    mimeType = asset.mimeType,
                    body = assets.readUtf8(asset.assetPath).toByteArray(Charsets.UTF_8),
                )
            },
            frameRate = assets.readUtf8("runtime/frame-rate.js"),
            commonJs = COMMON_JS_PARTS.joinToString(separator = "") { assets.readUtf8(it) },
            workerBudget = assets.readUtf8("runtime/worker-budget.js"),
            disableVibration = assets.readUtf8("runtime/disable-vibration.js"),
            diagnosticsBridge = assets.readUtf8("runtime/bridges/diagnostics-bridge.js"),
            cheatBridge = assets.readUtf8("runtime/bridges/cheat-bridge.js"),
            translatorBridge = assets.readUtf8("runtime/bridges/translator-bridge.js"),
            inputBridge = assets.readUtf8("runtime/bridges/input-bridge.js"),
            mvSaveBridge = assets.readUtf8("runtime/bridges/mv-save-bridge.js"),
            mzSaveBridge = assets.readUtf8("runtime/bridges/mz-save-bridge.js"),
        ).also { cached = it }
    }

    private fun AssetManager.readUtf8(path: String): String =
        open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    // Concatenated into a single IIFE in this exact order: bootstrap.js opens the scope and
    // loader.js closes it, and every entry before a user of a `var`-initialised module
    // (bootstrap -> registry, process -> loader, ...) must come first.
    private val COMMON_JS_PARTS = listOf(
        "runtime/commonjs/bootstrap.js",
        "runtime/commonjs/buffer.js",
        "runtime/commonjs/path.js",
        "runtime/commonjs/events.js",
        "runtime/commonjs/process.js",
        "runtime/commonjs/util.js",
        "runtime/commonjs/stream.js",
        "runtime/commonjs/fs.js",
        "runtime/commonjs/crypto.js",
        "runtime/commonjs/zlib.js",
        "runtime/commonjs/assert.js",
        "runtime/commonjs/host.js",
        "runtime/commonjs/unsupported.js",
        "runtime/commonjs/nw.js",
        "runtime/commonjs/compat-shims.js",
        "runtime/commonjs/loader.js",
    )

    private val NETWORK_FALLBACK_ASSETS = listOf(
        NetworkFallbackAsset(
            scheme = "https",
            host = "cdn.rangetouch.com",
            path = "/2.0.1/rangetouch.js",
            mimeType = "application/javascript",
            assetPath = "runtime/rangetouch-2.0.1.js",
        ),
    )

    private data class NetworkFallbackAsset(
        val scheme: String,
        val host: String,
        val path: String,
        val mimeType: String,
        val assetPath: String,
    )
}

internal fun renderRuntimeScript(
    template: String,
    vararg replacements: Pair<String, String>,
): String {
    var rendered = template
    replacements.forEach { (marker, value) ->
        require(rendered.contains(marker)) { "Missing runtime script marker: $marker" }
        rendered = rendered.replace(marker, value)
    }
    require(!RUNTIME_SCRIPT_MARKER.containsMatchIn(rendered)) {
        "Unresolved runtime script marker"
    }
    return rendered.trimEnd()
}

private val RUNTIME_SCRIPT_MARKER = Regex("__MAKERPLAY_[A-Z_]+__")