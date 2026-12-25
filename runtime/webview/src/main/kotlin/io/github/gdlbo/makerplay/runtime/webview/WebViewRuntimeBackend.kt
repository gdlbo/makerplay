package io.github.gdlbo.makerplay.runtime.webview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.gdlbo.makerplay.diagnostics.RuntimeLogger
import io.github.gdlbo.makerplay.input.LogicalInputSnapshot
import io.github.gdlbo.makerplay.runtime.api.CheatCatalog
import io.github.gdlbo.makerplay.runtime.api.CheatCommand
import io.github.gdlbo.makerplay.runtime.api.CheatFlags
import io.github.gdlbo.makerplay.runtime.api.GameRuntimeBackend
import io.github.gdlbo.makerplay.runtime.api.GameSaveStore
import io.github.gdlbo.makerplay.runtime.api.LaunchRequest
import io.github.gdlbo.makerplay.runtime.api.PreparedSession
import io.github.gdlbo.makerplay.runtime.api.RuntimeBackendCapability
import io.github.gdlbo.makerplay.runtime.api.RuntimeBackendDescriptor
import io.github.gdlbo.makerplay.runtime.api.RuntimeEngineMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeEvent
import io.github.gdlbo.makerplay.runtime.api.RuntimeMemoryCleaner
import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.runtime.webview.nativebridge.NativeAssetPrefetch
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import io.github.gdlbo.makerplay.vfs.RpgMakerGameMount
import io.github.gdlbo.makerplay.vfs.VfsOpenResult
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class WebViewRuntimeBackend(
    private val logger: RuntimeLogger,
    private val saveStore: GameSaveStore? = null,
    private val gameIndexDirectory: ((String) -> File?)? = null,
    private val gameLoggerFactory: ((String, File) -> RuntimeLogger)? = null,
    private val commonJsDataDirectory: (String) -> File? = { null },
    private val gameDirectory: (String) -> File? = { null },
    private val scriptOverrideProvider:
        (RuntimeSettings) -> Map<String, ByteArray> =
        { emptyMap() },
    private val translatorHost: TranslatorHost? = null,
) : GameRuntimeBackend {
    private val deploymentInspector = DeploymentInspector()
    private val sessions = ConcurrentHashMap<String, RuntimeSession>()
    private val mvSaveStores = ConcurrentHashMap<String, WriteBehindGameSaveStore>()
    override val descriptor = RuntimeBackendDescriptor(
        id = "webview",
        displayName = "Chromium WebView",
        capability = RuntimeBackendCapability.AVAILABLE,
    )

    override suspend fun prepare(request: LaunchRequest): PreparedSession {
        if (request.smokeTest) {
            logger.info(
                "runtime.prepare",
                mapOf("backend" to descriptor.id, "gameId" to request.gameId),
            )
            return PreparedSession(
                sessionId = request.gameId,
                startUrl = SMOKE_URL,
                allowedOrigin = ASSET_ORIGIN,
                settings = request.settings,
                runtimeProfile = io.github.gdlbo.makerplay.runtime.api.unavailableRuntimeProfile(request.settings),
            )
        }
        val importedRoot = gameDirectory(request.gameId)
            ?: throw IllegalArgumentException("The imported game is unavailable.")
        if (looksLikeWolfDeployment(importedRoot)) {
            throw IllegalArgumentException(
                "WOLF RPG games require the native WOLF runtime; Chromium WebView cannot execute Game.exe.",
            )
        }
        val root = File(importedRoot, "www").takeIf { File(it, "index.html").isFile } ?: importedRoot
        // Diagnostics must never block a launch: a read-only direct folder
        // falls back to the base logger instead of failing prepare.
        val gameLogger = if (request.settings.recordLogs) {
            runCatching { gameLoggerFactory?.invoke(request.gameId, importedRoot) }
                .onFailure { failure ->
                    logger.error(
                        "diagnostics.file_unavailable",
                        mapOf(
                            "gameId" to request.gameId,
                            "failureClass" to failure.javaClass.name,
                        ),
                    )
                }
                .getOrNull() ?: logger
        } else {
            logger
        }
        var sessionRegistered = false
        var writeBehindStore: WriteBehindGameSaveStore? = null
        var prefetch: NativeAssetPrefetch? = null
        var prefetchTrim: AutoCloseable? = null
        var downscaleTrim: AutoCloseable? = null
        var pendingTranslatorSession: TranslatorSession? = null
        try {
            gameLogger.info(
                "runtime.prepare",
                mapOf("backend" to descriptor.id, "gameId" to request.gameId),
            )
            val sessionId = UUID.randomUUID().toString()
            val gameOrigin = gameOrigin(request.gameId)
            val rpgmNative = io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative
            // ADB A/B: `adb shell run-as … touch files/disable-rpgm-native` forces JVM IO.
            val gameCatalogDir = gameIndexDirectory?.invoke(request.gameId)
            val filesRoot = gameCatalogDir?.parentFile?.parentFile // files/games/<id> -> files/
            val disableNative = filesRoot?.resolve("disable-rpgm-native")?.isFile == true
            rpgmNative.setForceDisabled(disableNative)
            val mountStartedAt = System.nanoTime()
            val mounted =
                RpgMakerGameMount.openWithSystemMetadata(
                    root = root,
                    indexRoot = gameIndexDirectory?.invoke(request.gameId) ?: root,
                    codecFactory = rpgmNative.codecFactoryOrDefault(),
                    entryScanner = rpgmNative.entryScannerOrNull(root),
                )
            val fileSystem = mounted.fileSystem
            val mountMs = (System.nanoTime() - mountStartedAt) / 1_000_000L
            val inspectStartedAt = System.nanoTime()
            val fingerprint = deploymentInspector.inspect(fileSystem).copy(
                deploymentLayout = if (root != importedRoot) io.github.gdlbo.makerplay.runtime.api.DeploymentLayout.WWW
                else io.github.gdlbo.makerplay.runtime.api.DeploymentLayout.ROOT,
            )
            val inspectMs = (System.nanoTime() - inspectStartedAt) / 1_000_000L
            val runtimeProfile = RuntimeProfileResolver.resolve(
                fingerprint = fingerprint,
                settings = request.settings,
            )
            gameLogger.info("runtime.profile", mapOf(
                "engine" to runtimeProfile.fingerprint.engine.name,
                "layout" to runtimeProfile.fingerprint.deploymentLayout.name,
                "selectedEngine" to runtimeProfile.selectedEngine.name,
                "modules" to runtimeProfile.moduleDecisions.entries.joinToString(",") { "${it.key}:${it.value}" },
                "mountMs" to mountMs.toString(),
                "inspectMs" to inspectMs.toString(),
                "native" to rpgmNative.isAvailable().toString(),
            ))
            val forcedEngineAvailable = when (request.settings.engineMode) {
                RuntimeEngineMode.AUTO -> true
                RuntimeEngineMode.MV -> runtimeProfile.useMvNativeSaves
                RuntimeEngineMode.MZ -> runtimeProfile.useMzNativeSaves
            }
            if (!forcedEngineAvailable) {
                throw IllegalArgumentException(
                    "The selected RPG Maker engine does not match this game's files.",
                )
            }
            val commonJsDataRoot = commonJsDataDirectory(request.gameId)
            val reportSaveFailure: (String, String?) -> Unit = { code, failureClass ->
                gameLogger.error(
                    "runtime.javascript.bridge_call_failed",
                    mapOf(
                        "gameId" to request.gameId,
                        "code" to code,
                        "failureClass" to failureClass.orEmpty(),
                    ),
                )
            }
            val saveBridge = if (saveStore != null) {
                when {
                    runtimeProfile.useMzNativeSaves -> {
                        val folderStore = GameFolderSaveStore(root, ".rmmzsave")
                        RuntimeSaveBridgeSession(
                            gameOrigin,
                            SaveBridgeProtocol(request.gameId, folderStore, reportSaveFailure),
                        )
                    }

                    runtimeProfile.useMvNativeSaves -> {
                        val folderStore = GameFolderSaveStore(root, ".rpgsave")
                        val bufferedStore = mvSaveStores.computeIfAbsent(request.gameId) {
                            WriteBehindGameSaveStore(
                                gameId = request.gameId,
                                delegate = folderStore,
                                onPersistenceFailure = { error ->
                                    reportSaveFailure("storage", error.javaClass.name)
                                },
                            ).also { it.preload() }
                        }
                        writeBehindStore = bufferedStore
                        MvRuntimeSaveBridgeSession(
                            allowedOrigin = gameOrigin,
                            protocol = SaveBridgeProtocol(
                                request.gameId,
                                bufferedStore,
                                reportSaveFailure
                            ),
                            token = newBridgeToken(),
                        )
                    }

                    else -> null
                }
            } else null
            val nodeProtocol = commonJsDataRoot?.let { dataRoot ->
                NodeFileProtocol(
                    gameFileSystem = fileSystem,
                    dataRoot = dataRoot,
                    gameId = request.gameId.takeIf { writeBehindStore != null },
                    saveStore = writeBehindStore,
                    fileSystemSandboxEnabled = request.settings.fileSystemSandboxEnabled,
                )
            }
            val stagedPrefetch = NativeAssetPrefetch()
            prefetch = stagedPrefetch
            prefetchTrim = RuntimeMemoryCleaner.register(stagedPrefetch::clear)
            val plans = io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmBootPrefetchPlans
            val prefetchPaths = plans.plaintextHotPaths(fileSystem, mounted.systemMetadata) +
                plans.mediaLogicalPaths(fileSystem, mounted.systemMetadata)
            stagedPrefetch.prefetch(fileSystem, prefetchPaths)
            gameLogger.info(
                "runtime.native.prefetch",
                mapOf("gameId" to request.gameId, "candidates" to prefetchPaths.size.toString()),
            )
            val bitmapDownscaler = if (
                runtimeProfile.settings.modules.performanceOptimization &&
                runtimeProfile.settings.bitmapDownscaleEnabled
            ) {
                BitmapDownscaler(
                    engine = AndroidBitmapDownscaleEngine(),
                    cacheDirectory = filesRoot?.resolve(
                        "downscale-cache/${gameStorageKey(request.gameId)}",
                    ),
                    onDownscaled = { path, image, fromCache ->
                        gameLogger.info(
                            "runtime.bitmap.downscale",
                            mapOf(
                                "gameId" to request.gameId,
                                "resource" to path,
                                "original" to "${image.original.width}x${image.original.height}",
                                "downscaled" to
                                    "${image.downscaled.width}x${image.downscaled.height}",
                                "bytes" to image.bytes.size.toString(),
                                "cache" to fromCache.toString(),
                            ),
                        )
                    },
                )
            } else {
                null
            }
            downscaleTrim = bitmapDownscaler?.let {
                RuntimeMemoryCleaner.register(it::trimMemory)
            }
            val translatorConfig = translatorHost?.config()?.takeIf { it.isUsable() }
            val translationOverlay = if (
                request.settings.translatorModEnabled && translatorConfig != null
            ) {
                io.github.gdlbo.makerplay.translator.loadTranslationOverlay(
                    translatorHost.modDirectory(
                        request.gameId,
                        translatorConfig.targetLanguage,
                    ),
                    io.github.gdlbo.makerplay.translator.RpgmDataTranslator
                        .dataPrefix(importedRoot),
                )
            } else {
                emptyMap()
            }
            val translatorSession = if (
                request.settings.translatorRuntimeEnabled && translatorConfig != null
            ) {
                TranslatorSession(
                    config = translatorConfig,
                    cache = io.github.gdlbo.makerplay.translator.TranslationCache(
                        translatorHost.cacheFile(
                            request.gameId,
                            translatorConfig.targetLanguage,
                        ),
                        translatorConfig.targetLanguage,
                    ),
                    onError = { message ->
                        gameLogger.error(
                            "runtime.translator.failed",
                            mapOf("gameId" to request.gameId, "error" to message),
                        )
                    },
                )
            } else {
                null
            }
            pendingTranslatorSession = translatorSession
            if (translationOverlay.isNotEmpty() || translatorSession != null) {
                gameLogger.info(
                    "runtime.translator",
                    mapOf(
                        "gameId" to request.gameId,
                        "target" to translatorConfig?.targetLanguage.orEmpty(),
                        "overlayFiles" to translationOverlay.size.toString(),
                        "runtime" to (translatorSession != null).toString(),
                    ),
                )
            }
            val responder = GameOriginResponder(
                host = gameOrigin.removePrefix("https://"),
                sessionId = sessionId,
                fileSystem = fileSystem,
                ignoreMissingFiles = request.settings.ignoreMissingFiles,
                onMissingFileIgnored = { path, mimeType ->
                    gameLogger.info(
                        "runtime.resource.missing_fallback",
                        mapOf(
                            "gameId" to request.gameId,
                            "resource" to path,
                            "mimeType" to mimeType,
                        ),
                    )
                },
                overlayAsset = nodeProtocol?.let { protocol -> protocol::overlayAsset },
                overlayMetadata = nodeProtocol?.let { protocol -> protocol::overlayMetadata },
                prefetchLookup = stagedPrefetch::get,
                bitmapDownscaler = bitmapDownscaler,
                translationOverlay = translationOverlay,
                scriptOverrides = scriptOverrideProvider(request.settings).also { overrides ->
                    if (
                        (request.settings.usePixi5 || request.settings.replaceCoreScript) &&
                        overrides.isEmpty()
                    ) {
                        gameLogger.info(
                            "runtime.compat.script_override_missing",
                            mapOf(
                                "gameId" to request.gameId,
                                "pixi5" to request.settings.usePixi5.toString(),
                                "coreScript" to request.settings.replaceCoreScript.toString(),
                            ),
                        )
                    }
                },
            )
            val commonJs = nodeProtocol?.let {
                CommonJsRuntimeConfiguration(
                    allowedOrigin = gameOrigin,
                    token = newBridgeToken(),
                    protocol = it,
                )
            }
            val runtimeSession = RuntimeSession(
                gameId = request.gameId,
                responder = responder,
                commonJs = commonJs,
                saveBridge = saveBridge,
                writeBehindStore = writeBehindStore,
                logger = gameLogger,
                prefetch = stagedPrefetch,
                prefetchTrim = prefetchTrim,
                downscaleTrim = downscaleTrim,
                translatorSession = translatorSession,
            )
            synchronized(sessions) {
                check(sessions.size < MAX_ACTIVE_SESSIONS) { "Too many active runtime sessions" }
                check(
                    sessions.putIfAbsent(
                        sessionId,
                        runtimeSession
                    ) == null
                ) { "Runtime session collision" }
            }
            sessionRegistered = true
            return PreparedSession(
                sessionId = sessionId,
                startUrl = "$gameOrigin/session/$sessionId/asset/index.html",
                allowedOrigin = gameOrigin,
                settings = request.settings,
                runtimeProfile = runtimeProfile,
            )
        } finally {
            if (!sessionRegistered) {
                pendingTranslatorSession?.close()
                downscaleTrim?.close()
                prefetchTrim?.close()
                prefetch?.close()
                // A write-behind store created for a session that never registered must not stay
                // cached; leave a store that an already-registered session still owns untouched.
                writeBehindStore?.let { store ->
                    val referenced = sessions.values.any { session ->
                        session.writeBehindStore === store
                    }
                    if (!referenced) {
                        mvSaveStores.remove(request.gameId, store)
                        store.close()
                    }
                }
                if (gameLogger !== logger) {
                    (gameLogger as? AutoCloseable)?.close()
                }
            }
        }
    }

    @Composable
    override fun RuntimeContent(
        session: PreparedSession,
        modifier: Modifier,
        onEvent: (RuntimeEvent) -> Unit,
        inputEnabled: Boolean,
        virtualInput: LogicalInputSnapshot,
        cheatFlags: CheatFlags,
        cheatCommand: CheatCommand?,
        onCheatCommandConsumed: (Long) -> Unit,
        onCheatCatalogChanged: (CheatCatalog) -> Unit,
        onReadyChanged: (Boolean) -> Unit,
    ) {
        val runtimeSession = sessions[session.sessionId]
        check(session.startUrl == SMOKE_URL || runtimeSession != null) { "Runtime session is no longer active" }
        RuntimeWebView(
            startUrl = session.startUrl,
            responder = runtimeSession?.responder,
            commonJs = runtimeSession?.commonJs,
            saveBridge = runtimeSession?.saveBridge,
            onRuntimeError = { event, fields ->
                val sessionFields = fields + ("sessionId" to session.sessionId)
                val sessionLogger = runtimeSession?.logger ?: logger
                if (event == "runtime.javascript.console" || event == "runtime.renderer_responsive") {
                    sessionLogger.info(event, sessionFields)
                } else {
                    sessionLogger.error(event, sessionFields)
                }
                if (event == "runtime.renderer_unresponsive") {
                    onEvent(RuntimeEvent.RendererUnresponsive(session.sessionId))
                }
                if (event == "runtime.javascript.error") {
                    onEvent(
                        RuntimeEvent.JavaScriptError(
                            sessionId = session.sessionId,
                            message = fields["message"].orEmpty(),
                            source = fields["source"].orEmpty(),
                            line = fields["line"]?.toIntOrNull() ?: 0,
                        ),
                    )
                }
            },
            inputEnabled = inputEnabled,
            virtualInput = virtualInput,
            onRendererGone = { didCrash ->
                (runtimeSession?.logger ?: logger).info(
                    "runtime.renderer_gone",
                    mapOf("sessionId" to session.sessionId, "didCrash" to didCrash.toString()),
                )
                onEvent(RuntimeEvent.RendererProcessGone(session.sessionId, didCrash))
            },
            onCloseRequested = {
                onEvent(RuntimeEvent.ExitRequested(session.sessionId))
            },
            onWebGlContextChanged = { restored ->
                (runtimeSession?.logger ?: logger).info(
                    if (restored) "runtime.webgl_context_restored" else "runtime.webgl_context_lost",
                    mapOf("sessionId" to session.sessionId),
                )
                onEvent(RuntimeEvent.WebGlContextChanged(session.sessionId, restored))
            },
            onCheatAvailabilityChanged = { available ->
                onEvent(RuntimeEvent.CheatAvailabilityChanged(session.sessionId, available))
            },
            translatorSession = runtimeSession?.translatorSession,
            cheatFlags = cheatFlags,
            cheatCommand = cheatCommand,
            onCheatCommandConsumed = onCheatCommandConsumed,
            onCheatCatalogChanged = onCheatCatalogChanged,
            onReadyChanged = onReadyChanged,
            runtimeSettings = session.settings,
            runtimeProfile = session.runtimeProfile,
            modifier = modifier,
        )
    }

    override suspend fun destroySession(sessionId: String) {
        val (session, storeToClose) = synchronized(sessions) {
            val removed = sessions.remove(sessionId)
            val store = removed?.writeBehindStore
            val orphanedStore = store?.takeIf { candidate ->
                sessions.values.none { it.writeBehindStore === candidate }
            }
            if (orphanedStore != null) {
                mvSaveStores.remove(removed.gameId, orphanedStore)
            }
            removed to orphanedStore
        }
        storeToClose?.close()
        session?.translatorSession?.close()
        session?.downscaleTrim?.close()
        session?.prefetchTrim?.close()
        session?.prefetch?.close()
        // Per-session file-protocol scratch output must not survive the close; the persistent
        // game overlay/deletion index and the save stores are untouched.
        runCatching { session?.commonJs?.protocol?.clearTransientCaches() }
        val sessionLogger = session?.logger ?: logger
        sessionLogger.info(
            "runtime.destroy",
            buildMap {
                put("backend", descriptor.id)
                put("sessionId", sessionId)
                session?.let { put("gameId", it.gameId) }
            },
        )
        if (sessionLogger !== logger) {
            (sessionLogger as? AutoCloseable)?.close()
        }
        RuntimeMemoryCleaner.cleanUpMemory()
    }

    /** Number of cached MV write-behind save stores; used by teardown tests. */
    internal fun activeSaveStoreCount(): Int = mvSaveStores.size

    /** Number of active runtime sessions; used by lifecycle tests. */
    internal fun activeSessionCount(): Int = sessions.size

    companion object {
        const val ASSET_ORIGIN = "https://appassets.androidplatform.net"
        const val GAME_ORIGIN_SUFFIX = ".game.local"
        const val SMOKE_URL = "$ASSET_ORIGIN/assets/smoke/index.html"
        private const val MAX_ACTIVE_SESSIONS = 8

        fun gameOrigin(gameId: String): String {
            return "https://g-${gameStorageKey(gameId)}$GAME_ORIGIN_SUFFIX"
        }

        fun gameStorageKey(gameId: String): String = MessageDigest.getInstance("SHA-256")
            .digest(gameId.toByteArray(StandardCharsets.UTF_8))
            .take(16)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private data class RuntimeSession(
        val gameId: String,
        val responder: GameOriginResponder,
        val commonJs: CommonJsRuntimeConfiguration?,
        val saveBridge: RuntimeSaveBridgeConfiguration?,
        val writeBehindStore: WriteBehindGameSaveStore?,
        val logger: RuntimeLogger,
        val prefetch: NativeAssetPrefetch? = null,
        val prefetchTrim: AutoCloseable? = null,
        val downscaleTrim: AutoCloseable? = null,
        val translatorSession: TranslatorSession? = null,
    )
}

private fun newBridgeToken(): String = ByteArray(32)
    .also(SecureRandom()::nextBytes)
    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

internal fun supportsMzNativeSaves(fileSystem: GameFileSystem): Boolean =
    when (
        val result = fileSystem.open("js/rmmz_managers.js")
    ) {
        is VfsOpenResult.Found -> {
            result.stream.close()
            true
        }

        else -> bundledEngineName(fileSystem) == "MZ"
    }

internal fun supportsMvNativeSaves(fileSystem: GameFileSystem): Boolean =
    when (
        val result = fileSystem.open("js/rpg_managers.js")
    ) {
        is VfsOpenResult.Found -> {
            result.stream.close()
            true
        }

        else -> bundledEngineName(fileSystem) == "MV"
    }

private fun bundledEngineName(fileSystem: GameFileSystem): String? {
    val result = fileSystem.open("js/game.js")
    if (result !is VfsOpenResult.Found) return null
    val head = result.stream.use { stream ->
        String(stream.readUpTo(BUNDLED_ENGINE_PROBE_BYTES), StandardCharsets.UTF_8)
    }
    return BUNDLED_ENGINE_NAME_PATTERN.find(head)?.groupValues?.get(1)
}

private const val BUNDLED_ENGINE_PROBE_BYTES = 256 * 1024
private val BUNDLED_ENGINE_NAME_PATTERN =
    Regex("""RPGMAKER_NAME\s*=\s*["']([^"']+)["']""")

private fun InputStream.readUpTo(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var total = 0
    while (total < buffer.size) {
        val read = read(buffer, total, buffer.size - total)
        if (read < 0) break
        total += read
    }
    return buffer.copyOf(total)
}

private fun looksLikeWolfDeployment(root: File): Boolean =
    File(root, "Game.exe").isFile && File(root, "Game.dat").isFile &&
        (File(root, "CommonEvent.dat").isFile || File(root, "Data/BasicData/Game.dat").isFile)
