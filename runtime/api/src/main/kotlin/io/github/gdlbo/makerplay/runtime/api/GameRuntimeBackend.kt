package io.github.gdlbo.makerplay.runtime.api

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.gdlbo.makerplay.input.LogicalInputSnapshot

enum class RuntimeBackendCapability { AVAILABLE, NOT_INSTALLED }

data class RuntimeBackendDescriptor(
    val id: String,
    val displayName: String,
    val capability: RuntimeBackendCapability,
)

enum class RuntimeOrientation { AUTO, PORTRAIT, LANDSCAPE }

enum class RuntimeScaleMode { FIT, INTEGER, STRETCH }

enum class RuntimeEngineMode { AUTO, MV, MZ }

enum class FingerprintEngine { MV, MZ, UNKNOWN }

enum class DeploymentLayout { ROOT, WWW, UNKNOWN }

enum class RequirementStatus { REQUIRED, NOT_DETECTED, UNKNOWN }

sealed interface FingerprintValue<out T> {
    data class Known<T>(val value: T) : FingerprintValue<T>
    data object UNKNOWN : FingerprintValue<Nothing>
}

data class PackageMetadata(
    val main: FingerprintValue<String> = FingerprintValue.UNKNOWN,
    val nodeMain: FingerprintValue<String> = FingerprintValue.UNKNOWN,
    val requestedNwVersion: FingerprintValue<String> = FingerprintValue.UNKNOWN,
    val requestedChromiumVersion: FingerprintValue<String> = FingerprintValue.UNKNOWN,
)

data class EngineFingerprint(
    val engine: FingerprintEngine = FingerprintEngine.UNKNOWN,
    val deploymentLayout: DeploymentLayout = DeploymentLayout.UNKNOWN,
    val coreVersion: FingerprintValue<String> = FingerprintValue.UNKNOWN,
    val pixiMajor: FingerprintValue<Int> = FingerprintValue.UNKNOWN,
    val plugins: ImmutableList<String> = ImmutableList.empty(),
    val requiredGlobals: ImmutableSet<String> = ImmutableSet.empty(),
    val storageStyle: RequirementStatus = RequirementStatus.UNKNOWN,
    val mzNativeSaves: RequirementStatus = RequirementStatus.UNKNOWN,
    val mvNativeSaves: RequirementStatus = RequirementStatus.UNKNOWN,
    val packageMetadata: PackageMetadata? = null,
    val commonJs: RequirementStatus = RequirementStatus.UNKNOWN,
    val nwJs: RequirementStatus = RequirementStatus.UNKNOWN,
    val nativeAddons: RequirementStatus = RequirementStatus.UNKNOWN,
    val unsupportedProcessApis: RequirementStatus = RequirementStatus.UNKNOWN,
    /** Desktop-only require() targets: electron, Steam, localforage, adm-zip. */
    val desktopModules: RequirementStatus = RequirementStatus.UNKNOWN,
)

data class RuntimeProfile(
    val fingerprint: EngineFingerprint,
    val settings: RuntimeSettings,
    val selectedEngine: RuntimeEngineMode,
    val useMzNativeSaves: Boolean,
    val useMvNativeSaves: Boolean,
    val moduleDecisions: ImmutableMap<String, String> = ImmutableMap.empty(),
)

val SUPPORTED_FPS_LIMITS = listOf(30, 60, 90, 120, 144)

data class RuntimeModuleSettings(
    val steamCompatibility: Boolean = true,
    val limitWorkerCount: Boolean = false,
    val performanceOptimization: Boolean = true,
    val visualBoosts: Boolean = true,
    val cheatBridge: Boolean = false,
    val diagnosticsBridge: Boolean = true,
)

data class RuntimeSettings(
    val orientation: RuntimeOrientation = RuntimeOrientation.LANDSCAPE,
    val scaleMode: RuntimeScaleMode = RuntimeScaleMode.FIT,
    val pixelSmoothing: Boolean = true,
    val immersiveMode: Boolean = true,
    val pauseOnBackground: Boolean = true,
    val vibrationEnabled: Boolean = true,
    val engineMode: RuntimeEngineMode = RuntimeEngineMode.AUTO,
    val webGlEnabled: Boolean = true,
    /** Prefer a WebGL2 context when the game asks for WebGL1. */
    val forceWebGl2: Boolean = false,
    /**
     * Force willReadFrequently on every 2D canvas. Off by default: only small
     * canvases (up to 512x512) get it, since it forces a CPU canvas.
     */
    val forceWillReadFrequently: Boolean = false,
    /** Expose the NW.js surface (`nw` global, `require("nw")`). */
    val nwJsApiEnabled: Boolean = true,
    /** Resolve bare require() ids from the game's node_modules folders. */
    val externalModulesEnabled: Boolean = true,
    /** Present a desktop browser identity to the game. */
    val desktopMode: Boolean = false,
    /** Shrink oversized bitmaps; only effective with performanceOptimization. */
    val bitmapDownscaleEnabled: Boolean = true,
    /** Serve a bundled PixiJS v5 instead of the game's pixi.js when present. */
    val usePixi5: Boolean = false,
    /** Serve bundled MV core scripts instead of the game's when present. */
    val replaceCoreScript: Boolean = false,
    val legacyCompatibility: Boolean = true,
    val ignoreMissingFiles: Boolean = true,
    val fileSystemSandboxEnabled: Boolean = true,
    val fpsLimit: Int? = null,
    val showFpsCounter: Boolean = false,
    /** Fraction of the Java heap that triggers a cache trim for this game. */
    val heapTrimFraction: Float = 0.80f,
    /** Native-heap trim threshold for this game. 0 disables the native check. */
    val nativeTrimBytes: Long = 128L * 1024L * 1024L,
    /** Graphics/EGL trim threshold for this game. 0 disables the graphics check. */
    val graphicsTrimBytes: Long = 0L,
    val recordLogs: Boolean = false,
    /**
     * Translate text at draw time through the configured OpenAI-compatible
     * endpoint. Off by default: enabling it sends game text to that endpoint.
     */
    val translatorRuntimeEnabled: Boolean = false,
    /** Serve a generated translation mod (overlay data files) when one exists. */
    val translatorModEnabled: Boolean = true,
    val modules: RuntimeModuleSettings = RuntimeModuleSettings(),
) {
    init {
        require(fpsLimit == null || fpsLimit in SUPPORTED_FPS_LIMITS)
        require(heapTrimFraction in 0.05f..0.95f) { "Heap trim fraction must be between 0.05 and 0.95" }
        require(nativeTrimBytes >= 0L) { "Native trim threshold must not be negative" }
        require(graphicsTrimBytes >= 0L) { "Graphics trim threshold must not be negative" }
    }
}

data class LaunchRequest(
    val gameId: String,
    val smokeTest: Boolean = false,
    val settings: RuntimeSettings = RuntimeSettings(),
)

data class PreparedSession(
    val sessionId: String,
    val startUrl: String,
    val allowedOrigin: String,
    val settings: RuntimeSettings = RuntimeSettings(),
    val runtimeProfile: RuntimeProfile,
)

fun unavailableRuntimeProfile(settings: RuntimeSettings): RuntimeProfile = RuntimeProfile(
    settings = settings,
    fingerprint = EngineFingerprint(),
    selectedEngine = RuntimeEngineMode.AUTO,
    useMzNativeSaves = false,
    useMvNativeSaves = false,
)

sealed interface RuntimeEvent {
    data class ExitRequested(
        val sessionId: String,
    ) : RuntimeEvent

    data class RendererProcessGone(
        val sessionId: String,
        val didCrash: Boolean,
    ) : RuntimeEvent

    data class RendererUnresponsive(
        val sessionId: String,
    ) : RuntimeEvent

    data class WebGlContextChanged(
        val sessionId: String,
        val restored: Boolean,
    ) : RuntimeEvent

    data class CheatAvailabilityChanged(
        val sessionId: String,
        val available: Boolean,
    ) : RuntimeEvent

    data class JavaScriptError(
        val sessionId: String,
        val message: String,
        val source: String,
        val line: Int,
    ) : RuntimeEvent
}

interface GameRuntimeBackend {
    val descriptor: RuntimeBackendDescriptor
    suspend fun prepare(request: LaunchRequest): PreparedSession

    @Composable
    fun RuntimeContent(
        session: PreparedSession,
        modifier: Modifier,
        onEvent: (RuntimeEvent) -> Unit = {},
        inputEnabled: Boolean = true,
        virtualInput: LogicalInputSnapshot = LogicalInputSnapshot(emptySet(), emptySet()),
        cheatFlags: CheatFlags = CheatFlags(),
        cheatCommand: CheatCommand? = null,
        onCheatCommandConsumed: (Long) -> Unit = {},
        onCheatCatalogChanged: (CheatCatalog) -> Unit = {},
        onReadyChanged: (Boolean) -> Unit = {},
    )

    suspend fun destroySession(sessionId: String)
}