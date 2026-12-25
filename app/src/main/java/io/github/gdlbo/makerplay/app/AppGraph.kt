package io.github.gdlbo.makerplay.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import android.webkit.WebStorage
import androidx.core.content.edit
import io.github.gdlbo.makerplay.diagnostics.AndroidRuntimeLogger
import io.github.gdlbo.makerplay.diagnostics.PersistentRuntimeLogger
import io.github.gdlbo.makerplay.feature.importer.CopiedGameExporter
import io.github.gdlbo.makerplay.feature.importer.GameCatalogRepository
import io.github.gdlbo.makerplay.feature.importer.GameInstallMode
import io.github.gdlbo.makerplay.feature.importer.GameImportWorker
import io.github.gdlbo.makerplay.feature.importer.ImportCoordinator
import io.github.gdlbo.makerplay.feature.importer.PluginManifestEditor
import io.github.gdlbo.makerplay.feature.importer.PrivateGameStore
import io.github.gdlbo.makerplay.feature.importer.StorageRoots
import io.github.gdlbo.makerplay.feature.settings.ThemeAccent
import io.github.gdlbo.makerplay.feature.settings.ThemeMode
import io.github.gdlbo.makerplay.model.GameSummary
import io.github.gdlbo.makerplay.model.PluginListError
import io.github.gdlbo.makerplay.model.PluginListResult
import io.github.gdlbo.makerplay.model.RuntimeBackendId
import io.github.gdlbo.makerplay.runtime.api.FileGameSaveStore
import io.github.gdlbo.makerplay.runtime.api.GameRuntimeBackend
import io.github.gdlbo.makerplay.runtime.api.RuntimeEngineMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeModuleSettings
import io.github.gdlbo.makerplay.runtime.api.RuntimeOrientation
import io.github.gdlbo.makerplay.runtime.api.RuntimeScaleMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.runtime.api.SUPPORTED_FPS_LIMITS
import io.github.gdlbo.makerplay.runtime.wolf.WolfRuntimeBackend
import io.github.gdlbo.makerplay.runtime.webview.NativeGameTools
import io.github.gdlbo.makerplay.runtime.webview.TranslatorHost
import io.github.gdlbo.makerplay.runtime.webview.WebViewRuntimeBackend
import io.github.gdlbo.makerplay.translator.OpenAiCompatibleClient
import io.github.gdlbo.makerplay.translator.TranslationCache
import io.github.gdlbo.makerplay.translator.TranslationEngine
import io.github.gdlbo.makerplay.translator.TranslationModGenerator
import io.github.gdlbo.makerplay.translator.TranslationModManifest
import io.github.gdlbo.makerplay.translator.TranslationProgress
import io.github.gdlbo.makerplay.translator.TranslatorConfig
import io.github.gdlbo.makerplay.translator.formatGlossary
import io.github.gdlbo.makerplay.translator.parseGlossary
import io.github.gdlbo.makerplay.translator.readTranslationManifest
import java.io.File
import java.nio.file.Files

class AppGraph(context: Context) {
    private val appContext = context.applicationContext
    private val preferences =
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    val logger = AndroidRuntimeLogger("MakerPlay")
    private val gameStore =
        PrivateGameStore(File(context.filesDir, GameImportWorker.GAMES_DIRECTORY))
    private val saveStore = FileGameSaveStore(File(context.filesDir, "saves"))
    private val commonJsDataRoot = File(context.filesDir, "node-data")

    val catalog = GameCatalogRepository(gameStore)
    val importCoordinator = ImportCoordinator(context, catalog)

    /** Routes to the backend recorded for the game; WOLF never reaches WebView. */
    fun runtimeBackend(gameId: String): GameRuntimeBackend {
        val backendId = catalog.games.value.firstOrNull { it.id == gameId }?.backend
        return when (backendId) {
            RuntimeBackendId.WOLF_NATIVE -> wolfRuntimeBackend
            else -> webViewRuntimeBackend
        }
    }
    private val translatorApiKeyStore = SecretStore(preferences, TRANSLATOR_API_KEY)

    /** OpenAI-compatible translator settings; the API key is Keystore-encrypted. */
    var translatorConfig: TranslatorConfig
        get() = TranslatorConfig(
            baseUrl = preferences.getString(TRANSLATOR_BASE_URL, TranslatorConfig.DEFAULT_BASE_URL)
                ?: TranslatorConfig.DEFAULT_BASE_URL,
            apiKey = translatorApiKeyStore.get(),
            model = preferences.getString(TRANSLATOR_MODEL, TranslatorConfig.DEFAULT_MODEL)
                ?: TranslatorConfig.DEFAULT_MODEL,
            sourceLanguage = preferences.getString(
                TRANSLATOR_SOURCE_LANGUAGE,
                TranslatorConfig.SOURCE_AUTO,
            ) ?: TranslatorConfig.SOURCE_AUTO,
            targetLanguage = preferences.getString(TRANSLATOR_TARGET_LANGUAGE, "ru") ?: "ru",
            contextLimitTokens = preferences.getInt(
                TRANSLATOR_CONTEXT_LIMIT,
                TranslatorConfig.DEFAULT_CONTEXT_LIMIT_TOKENS,
            ).coerceIn(2_048, 4_000_000),
            maxOutputTokens = preferences.getInt(
                TRANSLATOR_OUTPUT_LIMIT,
                TranslatorConfig.DEFAULT_MAX_OUTPUT_TOKENS,
            ).coerceIn(256, 1_000_000),
            reasoningEffort = preferences.getString(
                TRANSLATOR_REASONING,
                TranslatorConfig.DEFAULT_REASONING_EFFORT,
            )?.takeIf { it in TranslatorConfig.REASONING_EFFORTS }
                ?: TranslatorConfig.DEFAULT_REASONING_EFFORT,
            glossary = parseGlossary(preferences.getString(TRANSLATOR_GLOSSARY, "") ?: ""),
            customPrompt = preferences.getString(TRANSLATOR_CUSTOM_PROMPT, "") ?: "",
        )
        set(value) {
            preferences.edit {
                putString(TRANSLATOR_BASE_URL, value.baseUrl)
                putString(TRANSLATOR_MODEL, value.model)
                putString(TRANSLATOR_SOURCE_LANGUAGE, value.sourceLanguage)
                putString(TRANSLATOR_TARGET_LANGUAGE, value.targetLanguage)
                putInt(TRANSLATOR_CONTEXT_LIMIT, value.contextLimitTokens)
                putInt(TRANSLATOR_OUTPUT_LIMIT, value.maxOutputTokens)
                putString(TRANSLATOR_REASONING, value.reasoningEffort)
                putString(TRANSLATOR_GLOSSARY, formatGlossary(value.glossary))
                putString(TRANSLATOR_CUSTOM_PROMPT, value.customPrompt)
            }
            translatorApiKeyStore.set(value.apiKey)
        }

    private val translatorHost = object : TranslatorHost {
        override fun config(): TranslatorConfig = translatorConfig

        override fun cacheFile(gameId: String, targetLanguage: String): File =
            translationDirectory(gameId, targetLanguage).resolve("cache.json")

        override fun modDirectory(gameId: String, targetLanguage: String): File =
            translationDirectory(gameId, targetLanguage).resolve("mod")
    }

    private fun translationDirectory(gameId: String, targetLanguage: String): File =
        File(
            appContext.filesDir,
            "translations/${WebViewRuntimeBackend.gameStorageKey(gameId)}/$targetLanguage",
        )


    private val wolfRuntimeBackend: GameRuntimeBackend = WolfRuntimeBackend(
        logger = logger,
        gameDirectory = ::resolveGameDirectory,
        gameLoggerFactory = { gameId, gameRoot ->
            PersistentRuntimeLogger(
                runtimeLogDirectory(gameId) ?: gameRoot,
                AndroidRuntimeLogger("MakerPlay"),
            )
        },
    )
    private val webViewRuntimeBackend: GameRuntimeBackend = WebViewRuntimeBackend(
        logger = logger,
        gameDirectory = ::resolveGameDirectory,
        commonJsDataDirectory = ::commonJsDataDirectory,
        gameIndexDirectory = gameStore::findIndexDirectory,
        saveStore = saveStore,
        gameLoggerFactory = { gameId, gameRoot ->
            PersistentRuntimeLogger(
                runtimeLogDirectory(gameId) ?: gameRoot,
                AndroidRuntimeLogger("MakerPlay"),
            )
        },
        scriptOverrideProvider = ::scriptOverrides,
        translatorHost = translatorHost,
    )

    /** Reachability/auth check for the settings screen; returns model ids. */
    suspend fun testTranslator(config: TranslatorConfig): List<String> =
        OpenAiCompatibleClient().testConnection(config)

    fun translationModManifest(gameId: String): TranslationModManifest? =
        readTranslationManifest(
            translatorHost.modDirectory(gameId, translatorConfig.targetLanguage),
        )

    fun translationCacheSize(gameId: String): Int {
        val config = translatorConfig
        return TranslationCache(
            translatorHost.cacheFile(gameId, config.targetLanguage),
            config.targetLanguage,
        ).size
    }

    /**
     * Translates the game's data files into an overlay mod. The game folder
     * is never modified; already-translated strings come from the cache, so
     * re-running after an interruption only pays for what is missing.
     */
    suspend fun generateTranslationMod(
        gameId: String,
        onProgress: (TranslationProgress) -> Unit = {},
    ): TranslationModManifest {
        val config = translatorConfig
        config.validationProblems().firstOrNull()?.let { problem ->
            throw IllegalArgumentException(problem)
        }
        val gameRoot = resolveGameDirectory(gameId)
            ?: throw IllegalArgumentException("The imported game is unavailable.")
        val cache = TranslationCache(
            translatorHost.cacheFile(gameId, config.targetLanguage),
            config.targetLanguage,
        )
        val engine = TranslationEngine(OpenAiCompatibleClient(), cache)
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            TranslationModGenerator(engine).generate(
                gameRoot = gameRoot,
                modRoot = translatorHost.modDirectory(gameId, config.targetLanguage),
                config = config,
                onProgress = onProgress,
            )
        }
    }

    fun clearTranslation(gameId: String) {
        File(
            appContext.filesDir,
            "translations/${WebViewRuntimeBackend.gameStorageKey(gameId)}",
        ).deleteRecursively()
    }

    /**
     * Zips the generated mod (overlay data, dictionary, standalone plugin)
     * into cache/exports for sharing or use in a desktop copy of the game.
     */
    fun exportTranslationMod(game: GameSummary): File? {
        val config = translatorConfig
        val modRoot = translatorHost.modDirectory(game.id, config.targetLanguage)
        if (readTranslationManifest(modRoot) == null) return null
        val exportRoot = File(appContext.cacheDir, EXPORT_CACHE_DIRECTORY).apply { mkdirs() }
        val output = File(
            exportRoot,
            CopiedGameExporter.sanitizeFileName(game.title, game.id)
                .removeSuffix(".zip") + "-translation-${config.targetLanguage}.zip",
        )
        return runCatching {
            java.util.zip.ZipOutputStream(output.outputStream().buffered()).use { zip ->
                modRoot.walkTopDown().filter { it.isFile }.forEach { file ->
                    val entryName = file.relativeTo(modRoot).path.replace(File.separatorChar, '/')
                    zip.putNextEntry(java.util.zip.ZipEntry(entryName))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(java.util.zip.ZipEntry("README.txt"))
                zip.write(TRANSLATION_MOD_README.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            output
        }.getOrNull()
    }

    /**
     * Replacement scripts shipped with the app, keyed by game-relative path.
     * No PixiJS v5 or MV core script is bundled yet, so the toggles stay
     * inert until those files (with their licenses) land in assets.
     */
    private fun scriptOverrides(settings: RuntimeSettings): Map<String, ByteArray> {
        val overrides = mutableMapOf<String, ByteArray>()
        fun add(assetPath: String, vararg gamePaths: String) {
            val bytes = runCatching {
                appContext.assets.open(assetPath).use { it.readBytes() }
            }.getOrNull() ?: return
            gamePaths.forEach { overrides[it] = bytes }
        }
        if (settings.usePixi5) {
            add("runtime/pixi5/pixi.js", "js/libs/pixi.js", "www/js/libs/pixi.js")
        }
        if (settings.replaceCoreScript) {
            for (name in MV_CORE_SCRIPTS) {
                add("runtime/corescript-mv/js/$name", "js/$name", "www/js/$name")
            }
        }
        return overrides
    }

    var defaultGameFolder: String
        get() = preferences.getString(DEFAULT_GAME_FOLDER, defaultDownloadsFolder()).orEmpty()
        set(value) {
            preferences.edit { putString(DEFAULT_GAME_FOLDER, value) }
        }

    var runtimeSettings: RuntimeSettings
        get() = readRuntimeSettings()
        set(value) {
            writeRuntimeSettings(value)
        }

    var themeMode: ThemeMode
        get() = preferences.enum(THEME_MODE, ThemeMode.SYSTEM)
        set(value) {
            preferences.edit { putString(THEME_MODE, value.name) }
        }

    var themeAccent: ThemeAccent
        get() = preferences.enum(THEME_ACCENT, ThemeAccent.SYSTEM)
        set(value) {
            preferences.edit { putString(THEME_ACCENT, value.name) }
        }

    fun gameRuntimeSettings(gameId: String): RuntimeSettings? {
        val prefix = gameSettingsPrefix(gameId)
        return if (preferences.getBoolean(prefix + USE_COMMON_SETTINGS, true)) {
            null
        } else {
            readRuntimeSettings(prefix)
        }
    }

    var defaultInstallMode: GameInstallMode
        get() = preferences.enum(DEFAULT_INSTALL_MODE, GameInstallMode.COPY)
        set(value) {
            preferences.edit { putString(DEFAULT_INSTALL_MODE, value.name) }
        }

    fun savedGameRuntimeSettings(gameId: String): RuntimeSettings? {
        val prefix = gameSettingsPrefix(gameId)
        return if (preferences.contains(prefix + ORIENTATION)) readRuntimeSettings(prefix) else null
    }

    fun setGameRuntimeSettings(gameId: String, value: RuntimeSettings?) {
        val prefix = gameSettingsPrefix(gameId)
        if (value == null) {
            preferences.edit { putBoolean(prefix + USE_COMMON_SETTINGS, true) }
        } else {
            writeRuntimeSettings(value, prefix, useCommonSettings = false)
        }
    }

    fun artworkFile(game: GameSummary): File? {
        val relativePath = game.artworkRelativePath ?: return null
        val gameDirectory = resolveGameDirectory(game.id) ?: return null
        val artwork = File(gameDirectory, relativePath).canonicalFile
        return artwork.takeIf { it.isFile && it.toPath().startsWith(gameDirectory.toPath()) }
    }

    fun controllerLayoutFile(gameId: String): File? {
        return gameStore.controllerLayoutFile(gameId)
    }

    fun defaultControllerLayoutFile(): File =
        File(appContext.filesDir, DEFAULT_CONTROLLER_LAYOUT_DIRECTORY)
            .resolve(DEFAULT_CONTROLLER_LAYOUT_FILE)

    fun hasCustomDefaultControllerLayout(): Boolean = defaultControllerLayoutFile().isFile

    fun clearDefaultControllerLayout() {
        defaultControllerLayoutFile().delete()
    }

    fun runtimeLogFile(gameId: String): File? {
        return runtimeLogDirectory(gameId)?.let { File(it, PersistentRuntimeLogger.CURRENT_FILE) }
    }

    /**
     * Folder `logs.txt` is written to and read back from. Direct games log
     * into the folder the user picked, not the `www/` content root the
     * runtime mounts; the same external-storage gate as launching applies.
     */
    private fun runtimeLogDirectory(gameId: String): File? {
        val directory = gameStore.findLogDirectory(gameId) ?: return null
        if (!gameStore.isDirectGame(gameId)) return directory
        if (!Environment.isExternalStorageManager()) return null
        return directory.takeIf { source ->
            StorageRoots.available(appContext).any { root ->
                runCatching {
                    source.toPath().startsWith(root.canonicalFile.toPath())
                }.getOrDefault(false)
            }
        }
    }

    fun clearGameWebData(gameId: String) {
        WebStorage.getInstance().deleteOrigin(WebViewRuntimeBackend.gameOrigin(gameId))
        runCatching { saveStore.deleteGame(gameId) }
        runCatching {
            resolveGameDirectory(gameId)?.let { root ->
                val saveDirectory = File(root, "save").canonicalFile
                if (saveDirectory.parentFile == root.canonicalFile) {
                    saveDirectory.deleteRecursively()
                }
            }
        }
        runCatching { commonJsDataDirectory(gameId).deleteRecursively() }
    }

    fun deleteGame(gameId: String): Boolean {
        val deleted = catalog.deleteGame(gameId)
        if (deleted) {
            runCatching { saveStore.deleteGame(gameId) }
            runCatching { commonJsDataDirectory(gameId).deleteRecursively() }
            runCatching { clearTranslation(gameId) }
            clearGameRuntimeSettings(gameId)
        }
        return deleted
    }

    fun canExportGame(gameId: String): Boolean =
        !gameStore.isDirectGame(gameId) && gameStore.findIndexDirectory(gameId) != null

    fun addedFromLocation(gameId: String): String? = catalog.addedFromLocation(gameId)

    fun loadGamePlugins(gameId: String): PluginListResult {
        val root = resolveGameDirectory(gameId)
            ?: return PluginListResult.Failed(PluginListError.NOT_FOUND)
        return PluginManifestEditor.load(root, gameStore.isDirectGame(gameId))
    }

    fun setGamePluginEnabled(gameId: String, index: Int, enabled: Boolean): PluginListResult {
        val root = resolveGameDirectory(gameId)
            ?: return PluginListResult.Failed(PluginListError.NOT_FOUND)
        return PluginManifestEditor.setEnabled(
            root,
            gameStore.isDirectGame(gameId),
            index,
            enabled,
        ).also { result -> syncCatalogPlugins(gameId, result) }
    }

    fun restoreGamePlugins(gameId: String): PluginListResult {
        val root = resolveGameDirectory(gameId)
            ?: return PluginListResult.Failed(PluginListError.NOT_FOUND)
        return PluginManifestEditor.restoreBackup(root, gameStore.isDirectGame(gameId))
            .also { result -> syncCatalogPlugins(gameId, result) }
    }

    private fun syncCatalogPlugins(gameId: String, result: PluginListResult) {
        if (result !is PluginListResult.Loaded) return
        val enabled = result.state.plugins.filter { it.enabled }.map { it.name }
        if (runCatching { gameStore.updateEnabledPlugins(gameId, enabled) }
                .getOrDefault(false)
        ) {
            catalog.refresh()
        }
    }

    fun browseableGameFolder(gameId: String): File? {
        val added = addedFromLocation(gameId)?.let(::File)?.takeIf { folder ->
            !Files.isSymbolicLink(folder.toPath()) && folder.isDirectory && folder.canRead()
        }
        return added ?: resolveGameDirectory(gameId)
    }

    /**
     * Zips the private COPY install plus that game's save store into cache/exports.
     * Returns null for DIRECT/link games or when packaging fails.
     */
    fun exportCopiedGame(game: GameSummary): File? {
        if (!canExportGame(game.id)) return null
        val gameDirectory = gameStore.findIndexDirectory(game.id) ?: return null
        val savesDirectory = File(appContext.filesDir, "saves/${game.id}")
            .takeIf { it.isDirectory }
        val exportRoot = File(appContext.cacheDir, EXPORT_CACHE_DIRECTORY).apply { mkdirs() }
        val output = File(exportRoot, CopiedGameExporter.sanitizeFileName(game.title, game.id))
        return runCatching {
            CopiedGameExporter.packageZip(gameDirectory, savesDirectory, output)
        }.getOrNull()
    }

    /**
     * Extracts a ZIP/7z game archive into cache and returns the extracted
     * folder for the regular folder-import pipeline. The password is used in
     * memory only. Throws IllegalArgumentException with the native reason
     * (unsupported format, wrong password, unsafe entry paths).
     */
    fun extractArchiveForImport(archive: File, password: String?): File {
        val destination = File(
            appContext.cacheDir,
            "import-archive/${java.util.UUID.randomUUID()}",
        )
        try {
            NativeGameTools.extractArchive(archive, destination, password)
        } catch (failure: Throwable) {
            destination.deleteRecursively()
            throw failure
        }
        return destination
    }

    /**
     * Exports a copy of the game with encrypted MV/MZ assets decrypted to
     * plain .png/.ogg/.m4a names. The installed game is never modified.
     */
    fun exportDecryptedGame(game: GameSummary): File? {
        if (!canExportGame(game.id)) return null
        val gameDirectory = gameStore.findIndexDirectory(game.id) ?: return null
        val key = readEncryptionKey(gameDirectory) ?: EMPTY_ENCRYPTION_KEY
        val decryptedRoot = File(appContext.cacheDir, "decrypted/${game.id}")
        val decryptedGame = File(decryptedRoot, "game")
        val savesDirectory = File(appContext.filesDir, "saves/${game.id}")
            .takeIf { it.isDirectory }
        val exportRoot = File(appContext.cacheDir, EXPORT_CACHE_DIRECTORY).apply { mkdirs() }
        val fileName = CopiedGameExporter.sanitizeFileName(game.title, game.id)
            .removeSuffix(".zip") + "-decrypted.zip"
        val output = File(exportRoot, fileName)
        return runCatching {
            decryptedRoot.deleteRecursively()
            NativeGameTools.decryptCopyTree(gameDirectory, decryptedGame, key)
            CopiedGameExporter.packageZip(decryptedGame, savesDirectory, output)
        }.getOrNull()
    }

    private fun readEncryptionKey(gameDirectory: File): String? {
        val candidates = listOf(
            "www/data/System.json",
            "data/System.json",
            "www/System.json",
            "System.json",
        )
        for (relative in candidates) {
            val file = File(gameDirectory, relative)
            if (!file.isFile || file.length() > MAX_SYSTEM_JSON_BYTES) continue
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            ENCRYPTION_KEY_PATTERN.find(text)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    private fun readRuntimeSettings(prefix: String = ""): RuntimeSettings = RuntimeSettings(
        orientation = preferences.enum(prefix + ORIENTATION, RuntimeOrientation.LANDSCAPE),
        scaleMode = preferences.enum(prefix + SCALE_MODE, RuntimeScaleMode.FIT),
        pixelSmoothing = preferences.getBoolean(prefix + PIXEL_SMOOTHING, true),
        immersiveMode = preferences.getBoolean(prefix + IMMERSIVE_MODE, true),
        pauseOnBackground = preferences.getBoolean(prefix + PAUSE_ON_BACKGROUND, true),
        vibrationEnabled = preferences.getBoolean(prefix + VIBRATION_ENABLED, true),
        engineMode = preferences.enum(prefix + ENGINE_MODE, RuntimeEngineMode.AUTO),
        webGlEnabled = preferences.getBoolean(prefix + WEBGL_ENABLED, true),
        forceWebGl2 = preferences.getBoolean(prefix + FORCE_WEBGL2, false),
        forceWillReadFrequently =
            preferences.getBoolean(prefix + FORCE_WILL_READ_FREQUENTLY, false),
        nwJsApiEnabled = preferences.getBoolean(prefix + NWJS_API_ENABLED, true),
        externalModulesEnabled = preferences.getBoolean(prefix + EXTERNAL_MODULES_ENABLED, true),
        desktopMode = preferences.getBoolean(prefix + DESKTOP_MODE, false),
        bitmapDownscaleEnabled = preferences.getBoolean(prefix + BITMAP_DOWNSCALE_ENABLED, true),
        usePixi5 = preferences.getBoolean(prefix + USE_PIXI5, false),
        replaceCoreScript = preferences.getBoolean(prefix + REPLACE_CORE_SCRIPT, false),
        legacyCompatibility = preferences.getBoolean(prefix + LEGACY_COMPATIBILITY, true),
        ignoreMissingFiles = preferences.getBoolean(prefix + IGNORE_MISSING_FILES, true),
        fileSystemSandboxEnabled = preferences.getBoolean(prefix + FILE_SYSTEM_SANDBOX_ENABLED, true),
        fpsLimit = preferences.getInt(prefix + FPS_LIMIT, FPS_AUTO)
            .takeIf { it in SUPPORTED_FPS_LIMITS },
        showFpsCounter = preferences.getBoolean(prefix + SHOW_FPS_COUNTER, false),
        recordLogs = preferences.getBoolean(prefix + RECORD_LOGS, false),
        translatorRuntimeEnabled =
            preferences.getBoolean(prefix + TRANSLATOR_RUNTIME_ENABLED, false),
        translatorModEnabled = preferences.getBoolean(prefix + TRANSLATOR_MOD_ENABLED, true),
        modules = RuntimeModuleSettings(
            steamCompatibility = preferences.getBoolean(prefix + MODULE_STEAM, true),
            limitWorkerCount = preferences.getBoolean(prefix + LIMIT_BACKGROUND_LOAD, false),
            performanceOptimization = preferences.getBoolean(prefix + MODULE_PERFORMANCE, true),
            visualBoosts = preferences.getBoolean(prefix + MODULE_VISUAL_BOOSTS, true),
            cheatBridge = preferences.getBoolean(prefix + MODULE_CHEATS, false),
            diagnosticsBridge = preferences.getBoolean(prefix + MODULE_DIAGNOSTICS, true),
        ),
    )

    private fun writeRuntimeSettings(
        value: RuntimeSettings,
        prefix: String = "",
        useCommonSettings: Boolean? = null,
    ) {
        preferences.edit {
            putString(prefix + ORIENTATION, value.orientation.name)
            putString(prefix + SCALE_MODE, value.scaleMode.name)
            putBoolean(prefix + PIXEL_SMOOTHING, value.pixelSmoothing)
            putBoolean(prefix + IMMERSIVE_MODE, value.immersiveMode)
            putBoolean(prefix + PAUSE_ON_BACKGROUND, value.pauseOnBackground)
            putBoolean(prefix + VIBRATION_ENABLED, value.vibrationEnabled)
            putString(prefix + ENGINE_MODE, value.engineMode.name)
            putBoolean(prefix + WEBGL_ENABLED, value.webGlEnabled)
            putBoolean(prefix + FORCE_WEBGL2, value.forceWebGl2)
            putBoolean(prefix + FORCE_WILL_READ_FREQUENTLY, value.forceWillReadFrequently)
            putBoolean(prefix + NWJS_API_ENABLED, value.nwJsApiEnabled)
            putBoolean(prefix + EXTERNAL_MODULES_ENABLED, value.externalModulesEnabled)
            putBoolean(prefix + DESKTOP_MODE, value.desktopMode)
            putBoolean(prefix + BITMAP_DOWNSCALE_ENABLED, value.bitmapDownscaleEnabled)
            putBoolean(prefix + USE_PIXI5, value.usePixi5)
            putBoolean(prefix + REPLACE_CORE_SCRIPT, value.replaceCoreScript)
            putBoolean(prefix + LEGACY_COMPATIBILITY, value.legacyCompatibility)
            putBoolean(prefix + IGNORE_MISSING_FILES, value.ignoreMissingFiles)
            putBoolean(prefix + FILE_SYSTEM_SANDBOX_ENABLED, value.fileSystemSandboxEnabled)
            putInt(prefix + FPS_LIMIT, value.fpsLimit ?: FPS_AUTO)
            putBoolean(prefix + SHOW_FPS_COUNTER, value.showFpsCounter)
            putBoolean(prefix + RECORD_LOGS, value.recordLogs)
            putBoolean(prefix + TRANSLATOR_RUNTIME_ENABLED, value.translatorRuntimeEnabled)
            putBoolean(prefix + TRANSLATOR_MOD_ENABLED, value.translatorModEnabled)
            putBoolean(prefix + MODULE_STEAM, value.modules.steamCompatibility)
            putBoolean(prefix + LIMIT_BACKGROUND_LOAD, value.modules.limitWorkerCount)
            putBoolean(prefix + MODULE_PERFORMANCE, value.modules.performanceOptimization)
            putBoolean(prefix + MODULE_VISUAL_BOOSTS, value.modules.visualBoosts)
            putBoolean(prefix + MODULE_CHEATS, value.modules.cheatBridge)
            putBoolean(prefix + MODULE_DIAGNOSTICS, value.modules.diagnosticsBridge)
            useCommonSettings?.let { putBoolean(prefix + USE_COMMON_SETTINGS, it) }
        }
    }

    private fun clearGameRuntimeSettings(gameId: String) {
        val prefix = gameSettingsPrefix(gameId)
        preferences.edit {
            remove(prefix + USE_COMMON_SETTINGS)
            RUNTIME_SETTING_KEYS.forEach { remove(prefix + it) }
        }
    }

    private fun gameSettingsPrefix(gameId: String): String = "game_runtime_${gameId}_"

    private fun commonJsDataDirectory(gameId: String): File =
        File(commonJsDataRoot, WebViewRuntimeBackend.gameStorageKey(gameId))

    private fun resolveGameDirectory(gameId: String): File? {
        val directory = gameStore.findInstalledGame(gameId)
        if (directory == null) return null
        if (!gameStore.isDirectGame(gameId)) return directory
        if (!Environment.isExternalStorageManager()) return null
        return directory.takeIf { source ->
            StorageRoots.available(appContext).any { root ->
                runCatching {
                    source.toPath().startsWith(root.canonicalFile.toPath())
                }.getOrDefault(false)
            }
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "makerplay_settings"
        const val EXPORT_CACHE_DIRECTORY = "exports"
        const val DEFAULT_CONTROLLER_LAYOUT_DIRECTORY = "controller-defaults"
        const val DEFAULT_CONTROLLER_LAYOUT_FILE = "gamepad.json"
        const val DEFAULT_GAME_FOLDER = "default_game_folder"
        const val DEFAULT_INSTALL_MODE = "default_install_mode"
        const val THEME_MODE = "theme_mode"
        const val THEME_ACCENT = "theme_accent"
        const val ORIENTATION = "runtime_orientation"
        const val SCALE_MODE = "runtime_scale_mode"
        const val PIXEL_SMOOTHING = "runtime_pixel_smoothing"
        const val IMMERSIVE_MODE = "runtime_immersive_mode"
        const val PAUSE_ON_BACKGROUND = "runtime_pause_on_background"
        const val VIBRATION_ENABLED = "runtime_vibration_enabled"
        const val ENGINE_MODE = "runtime_engine_mode"
        const val WEBGL_ENABLED = "runtime_webgl_enabled"
        const val FORCE_WEBGL2 = "runtime_force_webgl2"
        const val FORCE_WILL_READ_FREQUENTLY = "runtime_force_will_read_frequently"
        const val NWJS_API_ENABLED = "runtime_nwjs_api_enabled"
        const val EXTERNAL_MODULES_ENABLED = "runtime_external_modules_enabled"
        const val DESKTOP_MODE = "runtime_desktop_mode"
        const val BITMAP_DOWNSCALE_ENABLED = "runtime_bitmap_downscale_enabled"
        const val USE_PIXI5 = "runtime_use_pixi5"
        const val REPLACE_CORE_SCRIPT = "runtime_replace_core_script"
        const val LEGACY_COMPATIBILITY = "runtime_legacy_compatibility"
        const val IGNORE_MISSING_FILES = "runtime_ignore_missing_files"
        const val FILE_SYSTEM_SANDBOX_ENABLED = "runtime_file_system_sandbox_enabled"
        const val FPS_LIMIT = "runtime_fps_limit"
        const val SHOW_FPS_COUNTER = "runtime_show_fps_counter"
        const val RECORD_LOGS = "runtime_record_logs"
        const val TRANSLATOR_RUNTIME_ENABLED = "runtime_translator_runtime_enabled"
        const val TRANSLATOR_MOD_ENABLED = "runtime_translator_mod_enabled"
        const val TRANSLATOR_BASE_URL = "translator_base_url"
        const val TRANSLATOR_API_KEY = "translator_api_key_encrypted"
        const val TRANSLATOR_MODEL = "translator_model"
        const val TRANSLATOR_SOURCE_LANGUAGE = "translator_source_language"
        const val TRANSLATOR_TARGET_LANGUAGE = "translator_target_language"
        const val TRANSLATOR_CONTEXT_LIMIT = "translator_context_limit_tokens"
        const val TRANSLATOR_OUTPUT_LIMIT = "translator_output_limit_tokens"
        const val TRANSLATOR_REASONING = "translator_reasoning_effort"
        const val TRANSLATOR_GLOSSARY = "translator_glossary"
        const val TRANSLATOR_CUSTOM_PROMPT = "translator_custom_prompt"
        const val MODULE_STEAM = "runtime_module_steam"
        const val LIMIT_BACKGROUND_LOAD = "runtime_limit_background_load"
        const val MODULE_PERFORMANCE = "runtime_module_performance"
        const val MODULE_VISUAL_BOOSTS = "runtime_module_visual_boosts"
        const val MODULE_CHEATS = "runtime_module_cheats"
        const val MODULE_DIAGNOSTICS = "runtime_module_diagnostics"
        const val USE_COMMON_SETTINGS = "use_common_settings"
        const val FPS_AUTO = -1
        const val MAX_SYSTEM_JSON_BYTES = 4L * 1024 * 1024

        // MD5 of the empty string: the key RPG Maker uses when the project
        // encryption key was left blank.
        const val EMPTY_ENCRYPTION_KEY = "d41d8cd98f00b204e9800998ecf8427e"
        val ENCRYPTION_KEY_PATTERN =
            Regex("\"encryptionKey\"\\s*:\\s*\"([0-9a-fA-F]{32})\"")
        val RUNTIME_SETTING_KEYS = listOf(
            ORIENTATION,
            SCALE_MODE,
            PIXEL_SMOOTHING,
            IMMERSIVE_MODE,
            PAUSE_ON_BACKGROUND,
            VIBRATION_ENABLED,
            ENGINE_MODE,
            WEBGL_ENABLED,
            FORCE_WEBGL2,
            FORCE_WILL_READ_FREQUENTLY,
            NWJS_API_ENABLED,
            EXTERNAL_MODULES_ENABLED,
            DESKTOP_MODE,
            BITMAP_DOWNSCALE_ENABLED,
            USE_PIXI5,
            REPLACE_CORE_SCRIPT,
            LEGACY_COMPATIBILITY,
            IGNORE_MISSING_FILES,
            FILE_SYSTEM_SANDBOX_ENABLED,
            FPS_LIMIT,
            SHOW_FPS_COUNTER,
            RECORD_LOGS,
            TRANSLATOR_RUNTIME_ENABLED,
            TRANSLATOR_MOD_ENABLED,
            MODULE_STEAM,
            LIMIT_BACKGROUND_LOAD,
            MODULE_PERFORMANCE,
            MODULE_VISUAL_BOOSTS,
            MODULE_CHEATS,
            MODULE_DIAGNOSTICS,
        )

        val MV_CORE_SCRIPTS = listOf(
            "rpg_core.js",
            "rpg_managers.js",
            "rpg_objects.js",
            "rpg_scenes.js",
            "rpg_sprites.js",
            "rpg_windows.js",
        )

        fun defaultDownloadsFolder(): String =
            File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_DOWNLOADS).path
    }
}

private inline fun <reified T : Enum<T>> SharedPreferences.enum(
    key: String,
    fallback: T,
): T = getString(key, null)?.let { value ->
    enumValues<T>().firstOrNull { it.name == value }
} ?: fallback

private const val TRANSLATION_MOD_README = """
MakerPlay translation mod
=========================

data/                       Translated copies of the game's data files.
                            Copy them over the game's data folder (www/data
                            for MV) to use the translation outside MakerPlay.
                            Keep a backup of the originals first.
MakerPlayTranslator.js      Standalone MV/MZ plugin with the same dictionary;
                            add it to js/plugins.js after other plugins if
                            you prefer not to replace data files.
dictionary.json             Source -> translation map used to build the mod.
manifest.json               Target language, model and string counts.

Generated by MakerPlay with a machine-translation model. Expect mistakes;
names and terms can be fixed through the glossary and regenerated.
"""
