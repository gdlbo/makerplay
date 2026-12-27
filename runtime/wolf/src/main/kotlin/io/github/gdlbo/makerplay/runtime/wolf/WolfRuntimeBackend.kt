package io.github.gdlbo.makerplay.runtime.wolf

import android.opengl.GLSurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import io.github.gdlbo.makerplay.diagnostics.RuntimeLogger
import io.github.gdlbo.makerplay.input.LogicalInputSnapshot
import io.github.gdlbo.makerplay.input.PhysicalInputNormalizer
import io.github.gdlbo.makerplay.runtime.api.CheatCatalog
import io.github.gdlbo.makerplay.runtime.api.CheatCatalogEntry
import io.github.gdlbo.makerplay.runtime.api.CheatCommand
import io.github.gdlbo.makerplay.runtime.api.CheatOperation
import io.github.gdlbo.makerplay.runtime.api.CheatFlags
import io.github.gdlbo.makerplay.runtime.api.GameRuntimeBackend
import io.github.gdlbo.makerplay.runtime.api.GameSaveStore
import io.github.gdlbo.makerplay.runtime.api.LaunchRequest
import io.github.gdlbo.makerplay.runtime.api.PreparedSession
import io.github.gdlbo.makerplay.runtime.api.RuntimeBackendCapability
import io.github.gdlbo.makerplay.runtime.api.RuntimeBackendDescriptor
import io.github.gdlbo.makerplay.runtime.api.RuntimeEvent
import io.github.gdlbo.makerplay.runtime.api.RuntimeMemoryCleaner
import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.runtime.api.WolfNativeBridge
import io.github.gdlbo.makerplay.wolfformat.EventCommand
import io.github.gdlbo.makerplay.wolfformat.GameDataSource
import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.InitialMap
import io.github.gdlbo.makerplay.wolfformat.LooseGamePaths
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException
import io.github.gdlbo.makerplay.input.GameAction
import io.github.gdlbo.makerplay.wolfformat.CommonEventDat
import io.github.gdlbo.makerplay.wolfformat.MapFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * Native runtime backend for WOLF RPG (Woditor) deployments.
 *
 * WOLF games ship a closed Windows `Game.exe` plus binary project data; they
 * cannot execute inside the Chromium WebView backend. This backend hosts a
 * clean-room C++ interpreter through [WolfNativeBridge]. Until the native
 * library is wired in (milestone 2 of docs/wolf-rpg-runtime.md), sessions are
 * prepared and validated but playback reports the native runtime as not yet
 * installed instead of attempting WebView execution.
 */
class WolfRuntimeBackend(
    private val logger: RuntimeLogger,
    private val gameDirectory: (String) -> File? = { null },
    private val bridge: WolfNativeBridgeProvider = WolfNativeBridgeProvider { WolfNativeJni.tryCreate() },
    /** Creates a per-game file logger when [LaunchRequest.settings.recordLogs] is set. */
    private val gameLoggerFactory: ((String, File) -> RuntimeLogger)? = null,
    @Suppress("unused") private val saveStore: GameSaveStore? = null,
) : GameRuntimeBackend {

    override val descriptor: RuntimeBackendDescriptor by lazy {
        RuntimeBackendDescriptor(
            id = BACKEND_ID,
            displayName = "WOLF RPG Native",
            capability = if (bridge.get() != null) {
                RuntimeBackendCapability.AVAILABLE
            } else {
                RuntimeBackendCapability.NOT_INSTALLED
            },
        )
    }

    private val sessions = ConcurrentHashMap<String, WolfNativeSession>()
    private val frameJni = WolfNativeJni()

    /** Application context for ProFeature gamepad vibration. */
    private val appContext = AtomicReference<android.content.Context?>(null)

    /** Per-session opcode census of commands that fell through to onUnhandled. */
    private val unhandled = ConcurrentHashMap<Int, Int>()

    /** Per-session census of move-route step types with no playback model. */
    private val unhandledRouteSteps = ConcurrentHashMap<Int, Int>()
    private val gameLoopScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val currentDirections =
        AtomicReference<Set<WolfGameEngine.Direction>>(emptySet())
    /** Directions held via GL-surface key events (adb / hardware). */
    private val keyDirections =
        AtomicReference<Set<WolfGameEngine.Direction>>(emptySet())
    init {
        RuntimeMemoryCleaner.register(WolfSceneLoader::clearCache)
    }

    /** Frames to keep a released direction pressed so short keyevents register. */
    private val keyDirectionHoldTtl =
        AtomicReference<Map<WolfGameEngine.Direction, Int>>(emptyMap())
    private val currentConfirm = AtomicBoolean(false)
    /** Latched confirm presses so short taps cannot be missed between loop samples. */
    private val pendingConfirmEdges = AtomicInteger(0)

    /** Latest pressed WOLF key id (0 none; 1-4 dirs, 5 decide, 6 cancel, 7 shift),
     *  published by the input LaunchedEffect for the interpreter's InputKey poll. */
    private val currentWolfKey = AtomicInteger(0)
    /** Latched key id held across short taps / paired 123 polls. */
    private val latchedWolfKey = AtomicInteger(0)
    /** Frames remaining before [latchedWolfKey] expires. */
    private val latchedWolfKeyTtl = AtomicInteger(0)

    /**
     * Pointer (mouse) state, in the game's virtual pixel coordinates.
     *
     * WOLF's picture menus are operated with the mouse: the input command (123)
     * yields codes 20/21/22 for the mouse buttons (bits 0x10/0x20/0x40 of the
     * engine's key-state byte, per sub_A0B700 in GamePro.exe), and picture hit
     * tests read the cursor through SetVariableEx. The surface used to expose
     * keyboard events only, so a mouse-driven menu could never be satisfied.
     */
    private val pointerX = AtomicInteger(-1)
    private val pointerY = AtomicInteger(-1)
    /** Cursor at the previous frame and movement since, for 124. */
    private val prevPointerX = AtomicInteger(-1)
    private val prevPointerY = AtomicInteger(-1)
    private val mouseDeltaX = AtomicInteger(0)
    private val mouseDeltaY = AtomicInteger(0)
    private val pointerDown = AtomicBoolean(false)
    private val pointerDownEdges = AtomicInteger(0)

    override suspend fun prepare(request: LaunchRequest): PreparedSession {
        logger.info(
            "runtime.prepare",
            mapOf("backend" to descriptor.id, "gameId" to request.gameId),
        )
        if (request.smokeTest) {
            return PreparedSession(
                sessionId = request.gameId,
                startUrl = NATIVE_SMOKE_URL,
                allowedOrigin = NATIVE_ORIGIN,
                settings = request.settings,
                runtimeProfile = io.github.gdlbo.makerplay.runtime.api.unavailableRuntimeProfile(request.settings),
            )
        }
        val root = gameDirectory(request.gameId)
            ?: throw IllegalArgumentException("The imported game is unavailable.")
        val archiveOnly = hasWolfArchives(root)
        if (!archiveOnly) validateWolfDeployment(root)
        val project = loadProjectSettings(root, archiveOnly)
        // Diagnostics must never block a launch: a read-only direct folder
        // falls back to the base logger instead of failing prepare.
        val sessionLogger =
            if (request.settings.recordLogs) {
                runCatching { gameLoggerFactory?.invoke(request.gameId, root) }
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
        sessionLogger.info(
            "runtime.session",
            mapOf("backend" to descriptor.id, "gameId" to request.gameId),
        )
        val sessionId = UUID.randomUUID().toString()
        sessions[sessionId] = WolfNativeSession(
            id = sessionId,
            gameId = request.gameId,
            gameRoot = root,
            settings = request.settings,
            project = project,
            logger = sessionLogger,
        )
        return PreparedSession(
            sessionId = sessionId,
            startUrl = NATIVE_SESSION_URL,
            allowedOrigin = NATIVE_ORIGIN,
            settings = request.settings,
            runtimeProfile = io.github.gdlbo.makerplay.runtime.api.unavailableRuntimeProfile(request.settings),
        )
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
        // Stable across recompositions so effects keyed on it do not churn.
        val nativeBridge = remember { bridge.get() }
        appContext.set(LocalContext.current.applicationContext)

        // Static boot pipeline (milestone 4): compose the initial map frame,
        // hand it to the native renderer, then present via GLSurfaceView.
        var ready by remember(session.sessionId) { mutableStateOf(false) }
        var loadError by remember(session.sessionId) { mutableStateOf<String?>(null) }
        val uiState = remember(session.sessionId) { WolfUiState() }

        // Game resolution, needed to scale overlay pointer contacts (normalised 0..1)
        // into the game pixels `onPointerPosition` reports. Captured per session.
        val virtualWidth = sessions[session.sessionId]?.project?.screenWidth ?: 1280
        val virtualHeight = sessions[session.sessionId]?.project?.screenHeight ?: 960

        // Map logical/virtual controller actions onto engine directions.
        LaunchedEffect(virtualInput) {
            // Virtual controller buttons dispatch key codes (e.g. Enter = 66);
            // map them through the same table as physical keyboard input.
            val pressed = virtualInput.pressedActions +
                virtualInput.pressedKeyCodes.mapNotNull { PhysicalInputNormalizer.keyMap[it] }
            val dirs = buildSet {
                if (GameAction.UP in pressed) add(WolfGameEngine.Direction.UP)
                if (GameAction.DOWN in pressed) add(WolfGameEngine.Direction.DOWN)
                if (GameAction.LEFT in pressed) add(WolfGameEngine.Direction.LEFT)
                if (GameAction.RIGHT in pressed) add(WolfGameEngine.Direction.RIGHT)
            }
            currentDirections.set(dirs)
            val confirmDown = GameAction.OK in pressed
            if (confirmDown && !currentConfirm.getAndSet(true)) {
                pendingConfirmEdges.incrementAndGet()
            } else if (!confirmDown) {
                currentConfirm.set(false)
            }
            val wolfKey = when {
                GameAction.OK in pressed -> 10 // 決定
                GameAction.CANCEL in pressed || GameAction.ESCAPE in pressed -> 11 // キャンセル
                GameAction.UP in pressed -> 8
                GameAction.DOWN in pressed -> 2
                GameAction.LEFT in pressed -> 4
                GameAction.RIGHT in pressed -> 6
                GameAction.SHIFT in pressed -> 7
                GameAction.MENU in pressed -> 17
                else -> 0
            }
            currentWolfKey.set(wolfKey)
            if (wolfKey != 0) {
                latchedWolfKey.set(wolfKey)
                latchedWolfKeyTtl.set(120)
            }

            // Pointer contacts from the on-screen overlay. This is the path that
            // makes mouse-driven WOLF menus work: the title menu (CE 79) polls mouse
            // codes 20/21 and hit-tests pictures against the cursor, so a tap that
            // only set `pressedActions` could never operate it. The overlay reports
            // normalised 0..1 coordinates, which are scaled to the virtual screen
            // here because `onPointerPosition` answers in game pixels.
            val contact = virtualInput.pointers.minByOrNull { it.pointerId }
            if (contact != null) {
                val gx = (contact.x * virtualWidth).toInt()
                val gy = (contact.y * virtualHeight).toInt()
                pointerX.set(gx)
                pointerY.set(gy)
                pointerDown.set(true)
                pointerDownEdges.incrementAndGet()
                currentWolfKey.set(POINTER_KEY_LEFT)
                latchedWolfKey.set(POINTER_KEY_LEFT)
                latchedWolfKeyTtl.set(120)
            } else if (pointerDown.getAndSet(false)) {
                if (currentWolfKey.get() == POINTER_KEY_LEFT) currentWolfKey.set(0)
            }
        }
        LaunchedEffect(session.sessionId, nativeBridge) {
            onReadyChanged(false)
            loadError = null
            if (nativeBridge == null) {
                loadError = "The WOLF native runtime is unavailable."
                logger.error(
                    "runtime.native_unavailable",
                    mapOf("backend" to descriptor.id, "sessionId" to session.sessionId),
                )
                return@LaunchedEffect
            }
            val stored = sessions[session.sessionId]
            if (stored == null) {
                loadError = "The WOLF session is no longer available."
                return@LaunchedEffect
            }
            if (stored.project == null) {
                loadError = "The WOLF project settings could not be loaded."
                return@LaunchedEffect
            }
            val frame = runCatching {
                withContext(Dispatchers.IO) {
                    val project = stored.project
                    openDataSource(stored).use { source ->
                        WolfSceneLoader.loadStaticFrame(source, project)
                    }
                }
            }.onFailure {
                loadError = it.message?.takeIf(String::isNotBlank)
                    ?: it::class.simpleName
                    ?: "Unknown WOLF loading error"
                logger.error("runtime.static_frame_failed", mapOf("error" to (it.message ?: "unknown")))
            }.getOrNull()
            if (frame != null) {
                val handle = ensureNativeSession(session, nativeBridge)
                nativeBridge.setStaticFrame(handle, frame.rgba, frame.width, frame.height)
                ready = true
                onReadyChanged(true)
                runGameLoop(nativeBridge, handle, stored, uiState, {
                    pendingConfirmEdges.getAndUpdate { count -> if (count > 0) count - 1 else 0 } > 0
                }, cheatCommand, onCheatCommandConsumed, onCheatCatalogChanged, onEvent)
            }
        }

        // Message/choice presentation over the game surface. Declared after
        // the GL surface so the opaque SurfaceView cannot cover it.
        if (ready && nativeBridge != null) {
            val handle = remember(session.sessionId) { ensureNativeSession(session, nativeBridge) }
            // The GL surface keeps a media-overlay Z order so it stays on the
            // input dispatch path. This Compose pointerInput layer also feeds the
            // mouse state, so taps work whichever side receives them.
            // One SDL3 loop owns render *and* input.
            //
            // The view only supplies a surface and forwards raw touches; the loop
            // decodes them and publishes the result through `onLoopInput`, so the
            // engine below consumes the same decode the renderer used. The old
            // arrangement had Compose decode input and a GLSurfaceView present
            // frames, and the two never met.
            //
            // No game root or map is handed to the loop: the app's engine composes
            // the frames and pushes them, so the loop's own session stays empty.
            // Pointing it at a map would make it draw that instead of the game.
            // Compose receives the touches, because the SurfaceView's media-overlay
            // surface sits behind the window. Hand the raw MotionEvent to SDL
            // verbatim: no coordinates are translated and no key is mapped here, so
            // the loop remains the only place input is decoded. Using
            // pointerInteropFilter rather than pointerInput is deliberate -- it
            // delivers move/up and each pointer id unchanged.
            // `.fillMaxSize()` is load-bearing: a `pointerInput` block only starts
            // once its layout node has a non-zero size, and the SurfaceView paints
            // full-screen from its own window layer regardless of the Compose
            // node's measured size. Without this the factory ran but the input
            // block never started (measured: 0 "composed", 1 "factory"), so no
            // touch reached the game at all.
            val rawTouch = modifier.fillMaxSize().pointerInput(session.sessionId) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull() ?: continue
                        val down = change.pressed
                        WolfRenderSurface.forwardPointerToSdl(
                            change.position.x,
                            change.position.y,
                            down,
                            size.width,
                            size.height,
                        )
                        if (down) change.consume()
                    }
                }
            }
            AndroidView(
                modifier = rawTouch,
                factory = { ctx ->
                    WolfRenderSurface(ctx).apply {
                        loopGameWidth = virtualWidth
                        loopGameHeight = virtualHeight
                        onLoopInput = input@{ key, cursorX, cursorY, down ->
                            // The loop already converted window coordinates into
                            // game pixels, so no letterbox maths is repeated here.
                            if (cursorX >= 0) {
                                pointerX.set(cursorX)
                                pointerY.set(cursorY)
                            }
                            val wasDown = pointerDown.getAndSet(down)
                            if (down && !wasDown) {
                                pointerDownEdges.incrementAndGet()
                                pendingConfirmEdges.incrementAndGet()
                                currentWolfKey.set(POINTER_KEY_LEFT)
                                latchedWolfKey.set(POINTER_KEY_LEFT)
                                latchedWolfKeyTtl.set(120)
                            } else if (!down && currentWolfKey.get() == POINTER_KEY_LEFT) {
                                currentWolfKey.set(0)
                            }
                            val direction = when (key) {
                                8 -> WolfGameEngine.Direction.UP
                                2 -> WolfGameEngine.Direction.DOWN
                                4 -> WolfGameEngine.Direction.LEFT
                                6 -> WolfGameEngine.Direction.RIGHT
                                else -> null
                            }
                            if (direction != null) {
                                keyDirections.updateAndGet { it + direction }
                                keyDirectionHoldTtl.updateAndGet { it + (direction to 12) }
                            }
                            if (key != POINTER_KEY_LEFT) {
                                val previousKey = currentWolfKey.getAndSet(key)
                                if (key == 10 && previousKey != 10) {
                                    pendingConfirmEdges.incrementAndGet()
                                }
                                if (key != 0 && key != previousKey) {
                                    latchedWolfKey.set(key)
                                    latchedWolfKeyTtl.set(120)
                                }
                            }
                        }
                        post { requestFocus() }
                    }
                },
                update = { surface ->
                    surface.loopGameWidth = virtualWidth
                    surface.loopGameHeight = virtualHeight
                },
            )
            uiState.video?.let { video ->
                WolfVideoOverlay(
                    request = video,
                    virtualWidth = virtualWidth,
                    virtualHeight = virtualHeight,
                    modifier = Modifier.fillMaxSize(),
                    onCompleted = { finished ->
                        // The last frame stays up until the game erases the
                        // picture; completion only gets logged here.
                        android.util.Log.i(
                            "WolfRuntime",
                            "video completed slot=${finished.slot} ${finished.identity}",
                        )
                    },
                    onError = { failed, what, extra ->
                        // Unsupported codec / corrupt file: drop the overlay
                        // so the game underneath stays visible and playable
                        // instead of a frozen black rectangle. The game's own
                        // Wait still runs its course; nothing here can shorten
                        // it without desyncing the event.
                        android.util.Log.w(
                            "WolfRuntime",
                            "video error slot=${failed.slot} ${failed.identity} " +
                                "what=$what extra=$extra",
                        )
                        // The audio track may still decode in Rust even
                        // when the picture cannot play (a corrupt OGV,
                        // an AVI/MPG without a device codec).
                        uiState.videoErrorHandler?.invoke(failed)
                        if (uiState.video?.generation == failed.generation) {
                            uiState.video = null
                        }
                    },
                )
            }
            uiState.textInput?.let { request ->
                var text by remember(request) { mutableStateOf(request.current) }
                AlertDialog(
                    onDismissRequest = { request.submit(request.current) },
                    title = { Text("Name") },
                    text = {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { value ->
                                text = if (request.maxLength > 0) {
                                    value.take(request.maxLength)
                                } else {
                                    value
                                }
                            },
                            singleLine = true,
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { request.submit(text) }) {
                            Text("OK")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { request.submit(request.current) }) {
                            Text("Cancel")
                        }
                    },
                )
            }
        } else {
            Box(
                modifier = modifier.background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                if (loadError != null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "WOLF RPG game could not be displayed",
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = loadError.orEmpty(),
                            color = Color.White,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }
        // Message/choices render in-frame (composeFrame): the GL surface is
        // ZOrderOnTop, so Compose overlays would be hidden beneath it.
    }

    /**
     * Milestone-5 game loop: advances the deterministic engine at the project's
     * logical fps and pushes recomposed frames to the native presenter.
     */
    /**
     * Composes one frame with the **Rust renderer**, or returns null to fall back.
     *
     * The Kotlin engine still owns map loading, triggers, the interpreter and the
     * database; this hands the Rust compositor only what to draw. Returning null
     * (library missing, older build, or an error) is deliberate: the caller then
     * uses the Kotlin compositor, so the app degrades instead of breaking.
     */
    private fun rustCompose(
        nativeBridge: WolfNativeBridge,
        gameRoot: String,
        mapPath: String,
        hero: WolfGameEngine.Position,
        heroPixelX: Int,
        heroPixelY: Int,
        heroRow: Int,
        heroCol: Int,
        heroOpacity: Int,
        heroColourOffset: Triple<Int, Int, Int> = Triple(0, 0, 0),
        heroAboveHero: Boolean = false,
        heroHeightPx: Int = 0,
        heroShadowFile: String? = null,
        eventShadowFiles: List<String?> = emptyList(),
        tickCount: Long,
        cameraExtra: Pair<Int, Int>,
        cameraLock: Pair<Int?, Int?> = null to null,
        eventStates: List<WolfGameEngine.EventState>,
        followers: List<WolfSceneLoader.FollowerSprite> = emptyList(),
        pictures: List<WolfPictureState.Picture>,
        message: String?,
        choices: List<String>,
        selectedChoice: Int,
        width: Int,
        height: Int,
        mapZoom: WolfSceneLoader.MapZoom = WolfSceneLoader.MapZoom.IDENTITY,
        charaPatterns: Int = 3,
        charaDirections: Int = 4,
    ): WolfSceneLoader.StaticFrame? {
        val jni = nativeBridge as? WolfNativeJni ?: return null
        if (!jni.isAvailable) return null
        val mapName = mapPath.substringAfterLast('/').substringBeforeLast('.')
        // Not restricted to "Map*": this deployment's title map is 000title, and
        // filtering on the prefix silently disabled the Rust renderer entirely
        // (measured: 0 rustCompose calls). The Rust session reports an error for a
        // map it cannot open, which falls back to the Kotlin compositor.
        if (mapName.isBlank()) return null

        val spec = buildString {
            append("map=").append(mapName).append('\n')
            append("tick=").append(tickCount).append('\n')
            // hero=<tileX>,<tileY>,<pixelX>,<pixelY>,<row>,<col>,<opacity>,<above>|<r,g,b>
            append("hero=").append(hero.tileX).append(',').append(hero.tileY)
                .append(',').append(heroPixelX).append(',').append(heroPixelY)
                .append(',').append(heroRow).append(',').append(heroCol)
                .append(',').append(heroOpacity)
                .append(',').append(if (heroAboveHero) 1 else 0).append('|')
                .append(heroColourOffset.first).append(',')
                .append(heroColourOffset.second).append(',')
                .append(heroColourOffset.third)
                // ;<heightPx>;<shadowFile> for the jump arc and shadow.
                .append(';').append(heroHeightPx)
                .append(';').append(heroShadowFile.orEmpty())
                .append('\n')
            append("cam=").append(cameraExtra.first).append(',').append(cameraExtra.second).append('\n')
            // camlock=<x>,<y>: absolute locked camera axes, empty follows.
            append("camlock=")
                .append(cameraLock.first?.toString() ?: "").append(',')
                .append(cameraLock.second?.toString() ?: "").append('\n')
            // mapzoom=<centerX>,<centerY>,<zoomPercent> (effect 290).
            // The caller keeps zoomed frames on the Kotlin compositor.
            append("mapzoom=").append(mapZoom.centerX).append(',')
                .append(mapZoom.centerY).append(',')
                .append(mapZoom.zoomPercent).append('\n')
            if (!message.isNullOrBlank()) {
                append("msg=").append(message.replace('\n', ' ')).append('\n')
            }
            if (choices.isNotEmpty()) {
                append("choice=").append(selectedChoice)
                choices.forEach { append('|').append(it.replace('|', '/')) }
                append('\n')
            }
            pictures.forEach { picture ->
                // Full picture spec for the Rust compositor:
                // pic=slot|file|x|y|option|columns|rows|pattern|opacity|
                //     zoomX|zoomY|angleTenths|colourR|colourG|colourB|displayType
                //     [|windowWidth|windowHeight]
                // option packs anchor (bits 12..15) and blend (bits 8..11).
                val option = (picture.anchor shl 12) or (picture.blendMode shl 8)
                val tail = buildString {
                    append('|').append(picture.effectiveOpacity)
                    append('|').append(picture.drawZoomX)
                    append('|').append(picture.drawZoomY)
                    append('|').append(picture.effectiveAngleTenths)
                    append('|').append(picture.effectiveColourR + picture.effectColourR)
                    append('|').append(picture.effectiveColourG + picture.effectColourG)
                    append('|').append(picture.effectiveColourB + picture.effectColourB)
                    append('|').append(picture.displayType)
                    append('|').append(if (picture.displayType == 4) picture.fillWidth ?: 0 else 0)
                    append('|').append(if (picture.displayType == 4) picture.fillHeight ?: 0 else 0)
                    // Conversion filter stack (290 types 21-24 and 26),
                    // then the type 28 z-order.
                    append('|').append(PictureFilter.encodeAll(picture.filters))
                    append('|').append(picture.zOrder)
                }
                val shape = WolfPictureState.parseShape(picture.fileName)
                if (picture.isText) {
                    val generated = when {
                        shape != null ->
                            "@shape:$shape:${picture.fillWidth ?: 1}:${picture.fillHeight ?: 1}"
                        WolfPictureState.isMapScreenshot(picture.fileName) ->
                            "@map-screenshot:${picture.captureRevision}"
                        WolfPictureState.isScreenshot(picture.fileName) ->
                            "@screenshot:${picture.captureRevision}"
                        else -> {
                            // Markup stays intact: the Rust rich layout
                            // reads \f/\c/\ax/<R> itself.
                            "@text:" + picture.fileName.toByteArray(Charsets.UTF_8)
                                .joinToString("") {
                                    "%02x".format(it.toInt() and 0xFF)
                                }
                        }
                    }
                    append("pic=").append(picture.slot).append('|').append(generated).append('|')
                        .append(picture.drawX).append('|').append(picture.drawY).append('|')
                        .append(option).append('|')
                        .append(picture.divisionWidth).append('|')
                        .append(picture.divisionHeight).append('|')
                        .append(picture.pattern).append(tail).append('\n')
                } else if (picture.fileName.isNotBlank()) {
                    val name = if (picture.cutLeft >= 0) {
                        "@cut:${picture.cutLeft}:${picture.cutTop}:" +
                            "${picture.cutRight}:${picture.cutBottom}:${picture.fileName}"
                    } else {
                        picture.fileName
                    }
                    append("pic=").append(picture.slot).append('|')
                        .append(name).append('|')
                        .append(picture.drawX).append('|')
                        .append(picture.drawY).append('|')
                        .append(option).append('|')
                        .append(picture.divisionWidth).append('|').append(picture.divisionHeight).append('|')
                        .append(picture.pattern).append(tail)
                    append('\n')
                }
            }
            eventStates.forEachIndexed { stateIndex, state ->
                val page = state.page
                val graphicFile = state.graphicFile ?: page.graphicFile
                if (graphicFile.isNotBlank()) {
                    val row = state.facing.sheetRow
                    val col = WolfSceneLoader.charaColumn(
                        state.facing,
                        when {
                            state.moving && state.moveAnimation ->
                                WolfSceneLoader.charaWalkColumn(charaPatterns, state.walkFrames)
                            !state.moving && state.idleAnimation ->
                                WolfSceneLoader.charaWalkColumn(charaPatterns, state.walkFrames)
                            else -> state.patternColumn ?: page.graphicCol
                        },
                        charaDirections, charaPatterns, graphicFile,
                    )
                    // ev=<file>|<tileX>|<tileY>|<row>|<col>|<opacity>|<pixelX>|<pixelY>|<above>|<r,g,b>|<blend>|<heightPx>|<shadowFile>
                    append("ev=").append(graphicFile).append('|')
                        .append(state.event.x).append('|')
                        .append(state.event.y).append('|')
                        .append(row).append('|')
                        .append(col).append('|')
                        .append(state.opacity).append('|')
                        .append(state.pixelX.toInt()).append('|')
                        .append(state.pixelY.toInt()).append('|')
                        .append(if (state.aboveHero) 1 else 0).append('|')
                        .append(state.colourOffset.first).append(',')
                        .append(state.colourOffset.second).append(',')
                        .append(state.colourOffset.third).append('|')
                        .append(page.graphicRenderMode).append('|')
                        .append(state.heightPx).append('|')
                        .append(eventShadowFiles.getOrNull(stateIndex).orEmpty())
                        .append('\n')
                }
            }
            followers.forEach { follower ->
                val row = follower.facing.sheetRow
                val col = WolfSceneLoader.charaColumn(
                    follower.facing,
                    when {
                        follower.moving && follower.moveAnimation ->
                            WolfSceneLoader.charaWalkColumn(charaPatterns, follower.walkFrames)
                        !follower.moving && follower.idleAnimation ->
                            WolfSceneLoader.charaWalkColumn(charaPatterns, follower.walkFrames)
                        else -> follower.patternColumn ?:
                            WolfSceneLoader.charaStandColumn(charaPatterns)
                    },
                    charaDirections, charaPatterns, follower.graphic,
                )
                // fol=<file>|<pixelX>|<pixelY>|<row>|<col>|<opacity>|<above>|<r,g,b>
                append("fol=").append(follower.graphic).append('|')
                    .append(follower.pixelX.toInt()).append('|')
                    .append(follower.pixelY.toInt()).append('|')
                    .append(row).append('|')
                    .append(col).append('|')
                    .append(follower.opacity).append('|')
                    .append(if (follower.aboveHero) 1 else 0).append('|')
                    .append(follower.colourOffset.first).append(',')
                    .append(follower.colourOffset.second).append(',')
                    .append(follower.colourOffset.third).append('|')
                    .append(follower.heightPx).append('|')
                    .append(follower.shadowFile.orEmpty()).append('\n')
            }
        }

        val payload = runCatching {
            jni.composeScene(gameRoot, mapName, spec, width, height)
        }.onFailure { error ->
            android.util.Log.e("WolfRuntime", "Rust scene composition failed", error)
        }.getOrNull()
        if (RUST_RENDER_DEBUG) {
            // Report non-black coverage so a blank frame is visible in the log
            // rather than only on screen.
            var lit = 0
            if (payload != null && payload.size > 8) {
                var i = 8
                while (i + 3 < payload.size) {
                    if (payload[i].toInt() != 0 || payload[i + 1].toInt() != 0 ||
                        payload[i + 2].toInt() != 0
                    ) {
                        lit++
                    }
                    i += 4
                }
            }
            android.util.Log.i(
                "WolfRuntime",
                "rustCompose map=$mapName specLines=${spec.lines().size} " +
                    "bytes=${payload?.size ?: -1} litPixels=$lit",
            )
        }
        if (payload == null) return null
        if (payload.size < 8) return null
        fun le(o: Int): Int =
            (payload[o].toInt() and 0xFF) or
                ((payload[o + 1].toInt() and 0xFF) shl 8) or
                ((payload[o + 2].toInt() and 0xFF) shl 16) or
                ((payload[o + 3].toInt() and 0xFF) shl 24)
        val w = le(0)
        val h = le(4)
        if (w <= 0 || h <= 0 || payload.size < 8 + w * h * 4) return null
        return WolfSceneLoader.StaticFrame(
            rgba = payload.copyOfRange(8, 8 + w * h * 4),
            width = w,
            height = h,
        )
    }

    private fun runGameLoop(
        bridge: WolfNativeBridge,
        handle: Long,
        stored: WolfNativeSession,
        ui: WolfUiState,
        confirmEdges: () -> Boolean,
        cheatCommand: CheatCommand? = null,
        onCheatCommandConsumed: (Long) -> Unit = {},
        onCheatCatalogChanged: (CheatCatalog) -> Unit = {},
        onEvent: (RuntimeEvent) -> Unit = {},
    ): kotlinx.coroutines.Job? {
        var project = stored.project ?: return null
        val job = gameLoopScope.launch {
            var activeAudio: WolfAudioPlayer? = null
            try {
            // Clear host input latches left over from a prior session.
            currentDirections.set(emptySet())
            keyDirections.set(emptySet())
            keyDirectionHoldTtl.set(emptyMap())
            currentConfirm.set(false)
            pendingConfirmEdges.set(0)
            latchedWolfKey.set(0)
            latchedWolfKeyTtl.set(0)
            currentWolfKey.set(0)
            openDataSource(stored).use { rawSource ->
                // `-basic` restart swaps which folder answers for
                // BasicData; everything reads through this wrapper.
                val source = BasicFolderGameDataSource(rawSource)
                val initialStart = InitialMap.loadStart(source)
                var initialPath = initialStart.candidate.path
                var initialMap = initialStart.candidate.map
                var mapPath = initialPath
                val commonEvents = HashMap<Int, List<EventCommand>>()
                val commonEventsByName = HashMap<String, List<EventCommand>>()
                val commonEventsList = ArrayList<CommonEventDat.CommonEvent>()
                fun loadCommonEvents() {
                    commonEvents.clear()
                    commonEventsByName.clear()
                    commonEventsList.clear()
                    runCatching {
                        val dat = CommonEventDat.parse(
                            source.read("Data/BasicData/CommonEvent.dat"),
                        )
                        commonEventsList.addAll(dat.events)
                        dat.events.forEach {
                            commonEvents[it.id] = it.commands
                            if (it.title.isNotEmpty()) {
                                commonEventsByName[it.title] = it.commands
                            }
                        }
                    }.onFailure {
                        logger.error("runtime.commont_events_failed", mapOf("error" to (it.message ?: "unknown")))
                    }
                }
                loadCommonEvents()
                var map = initialMap
                var tilesets = io.github.gdlbo.makerplay.wolfformat.TileSetData.parse(
                    source.read("Data/BasicData/TileSetData.dat"),
                )
                var interpreter: WolfInterpreter? = null
                val parallelCommonInterpreters = HashMap<Int, WolfInterpreter>()
                /** Auto-start common events already fired for this activation. */
                val firedAutoCommonEvents = HashSet<Int>()
                val reservedCommonEvents =
                    ArrayDeque<WolfInterpreter.ReservedCommonEvent>()
                val pendingMapEventCalls = ArrayDeque<Int>()
                var stopNonPicture = false
                var frozenBaseFrame: WolfSceneLoader.StaticFrame? = null

                // Persisted machine state: saves snapshot the live interpreter,
                // loads seed every subsequently created interpreter.
                val machineVariables = HashMap<Int, Int>()
                // Common 9M system vars used by fade squares for screen size.
                machineVariables[WolfInterpreter.sysVarKey(115)] = 300
                machineVariables[WolfInterpreter.sysVarKey(116)] = project.screenWidth
                machineVariables[WolfInterpreter.sysVarKey(117)] = project.screenHeight
                val machineStrings = HashMap<Int, String>()
                machineStrings[WolfInterpreter.sysVarKey(73)] = "BasicData"
                val machineCommonSelves =
                    HashMap<Int, Pair<MutableMap<Int, Int>, MutableMap<Int, String>>>()
                // Map-event self banks by (map path, event id). The live
                // values sit in the shared machine banks while an event
                // runs; install/store move them in and out per event.
                val machineMapSelves =
                    HashMap<Pair<String, Int>, Pair<MutableMap<Int, Int>, MutableMap<Int, String>>>()
                fun clearLiveSelves() {
                    machineVariables.keys
                        .filter { it in -1_000_099..-1_000_000 }
                        .forEach { machineVariables.remove(it) }
                    machineStrings.keys
                        .filter { it in -1_000_099..-1_000_000 || it in 1_600_000..1_699_999 }
                        .forEach { machineStrings.remove(it) }
                }
                fun installMapSelves(eventId: Int) {
                    clearLiveSelves()
                    machineMapSelves[mapPath to eventId]?.let { bank ->
                        machineVariables.putAll(bank.first)
                        machineStrings.putAll(bank.second)
                    }
                }
                fun storeMapSelves(eventId: Int) {
                    machineMapSelves[mapPath to eventId] =
                        HashMap(machineVariables.filterKeys { it in -1_000_099..-1_000_000 }) to
                            HashMap(
                                machineStrings.filterKeys {
                                    it in -1_000_099..-1_000_000 || it in 1_600_000..1_699_999
                                },
                            )
                }
                /** Run-condition test for auto/parallel common events. */
                fun commonEventConditionMet(
                    ce: io.github.gdlbo.makerplay.wolfformat.CommonEventDat.CommonEvent,
                ): Boolean {
                    val raw = ce.conditionVariableRaw
                    val key = when (raw) {
                        in 2_000_000..2_999_999 -> raw - 2_000_000
                        in 9_000_000..9_000_999 -> -2_000_000 - (raw - 9_000_000)
                        in 1_600_000..1_699_999 -> -1_000_000 - (raw - 1_600_000)
                        else -> raw
                    }
                    val actual = if (raw in 1_600_000..1_699_999) {
                        parallelCommonInterpreters[ce.id]?.variables?.get(key)
                            ?: interpreter?.takeIf { it.currentCommonEventId() == ce.id }
                                ?.variables?.get(key)
                            ?: machineCommonSelves[ce.id]?.first?.get(key)
                            ?: 0
                    } else {
                        interpreter?.variables?.get(key)
                            ?: machineVariables[key] ?: 0
                    }
                    val expected = ce.conditionValue
                    return when (ce.conditionOperator) {
                        0 -> actual > expected
                        1 -> actual >= expected
                        2 -> actual == expected
                        3 -> actual <= expected
                        4 -> actual < expected
                        5 -> actual != expected
                        6 -> (actual and expected) == expected
                        else -> false
                    }
                }
                val parallelMapInterpreters = HashMap<Int, WolfInterpreter>()
                // Which trigger owns [interpreter]; parallel pages must not hide the hero.
                var activeTrigger: WolfGameEngine.Trigger? = null
                var activeEventId: Int? = null
                var choiceIndex = 0
                var choiceArmed = false
                var choicesOpenedAtMs = 0L
                // Message typewriter (Sys9/10) and held-direction
                // choice repeat (Sys15/16), mirroring the Rust loop.
                var typewriter: WolfRichText.MessageTypewriter? = null
                val choiceHoldRepeat = WolfRichText.ChoiceHoldRepeat()
                // The editor starting position outranks the title-menu
                // guess when the boot map is the position map.
                var startTile = initialStart.hero ?: titleMenuStartTile(initialMap)
                fun newEngine(): WolfGameEngine {
                    val created = WolfGameEngine(
                        project, map, tilesets,
                        initialX = startTile?.first ?: 0,
                        initialY = startTile?.second ?: 0,
                        readVariable = { key ->
                            interpreter?.variables?.get(key) ?: machineVariables[key] ?: 0
                        },
                    )
                    created.eventSelfReader = { eventId, key ->
                        if (activeEventId == eventId) {
                            machineVariables[key] ?: 0
                        } else {
                            machineMapSelves[mapPath to eventId]?.first?.get(key) ?: 0
                        }
                    }
                    return created
                }
                var engine = newEngine()
                val pictures = WolfPictureState()
                // Screen tone/transition (151/160-162). Deliberately not
                // cleared on map replace: fade-to-black, teleport, fade-in
                // is the standard sequence and the tone must survive it.
                val screenEffects = WolfScreenEffectState().apply { wolf3 = project.v3 }
                // Map zoom (effect 290, options word 2). Like the Rust
                // MapTransform it survives teleports -- scripts that zoom
                // a map re-apply or reset it themselves -- and resets when
                // the session restarts (return to title, load).
                val mapZoom = WolfSceneLoader.MapZoomState()
                // Resolved transition masks by id, misses included: parallel
                // events re-select the same transition every frame.
                val transitionMasks = HashMap<Int, WolfScreenEffectState.MaskSource?>()
                /** Last presented frame, captured by transition prepare (161). */
                var lastPresentedFrame: WolfSceneLoader.StaticFrame? = null
                /** Monotonic id per video show; a re-show restarts playback. */
                var videoGeneration = 0L
                // Basic-command host state (270 party, 125/126 input, 220 UI).
                val party = WolfPartyState(project.startingHeroGraphic)
                val inputState = WolfInputState()
                // Unsupported command forms already logged once, so a
                // parallel event re-issuing one cannot flood the log.
                val loggedUnsupported = HashSet<String>()
                fun logUnsupportedOnce(message: String) {
                    if (loggedUnsupported.add(message)) {
                        android.util.Log.i("WolfRuntime", "unsupported: $message")
                    }
                }
                var saveLoadUi: WolfSaveLoadUi? = null
                var gameEnded = false
                var machineRandomState = 0
                /** Screen-space bounds of the pictures drawn in the last frame. */
                val pictureBounds = java.util.concurrent.ConcurrentHashMap<Int, android.graphics.Rect>()
                engine.currentMapKey = mapPath
                engine.onMapReplaced = {
                    pictures.clear()
                    ui.video = null
                    WolfSceneLoader.clearCache()
                }
                stored.pictureCleanup?.close()
                stored.pictureCleanup = RuntimeMemoryCleaner.register {
                    pictures.clear()
                    ui.video = null
                }
                val savesRoot = File(stored.gameRoot, "MakerPlaySaves")
                val saveManager = WolfGameSaveManager(savesRoot)
                // Parsed slot snapshots for save-screen field reads,
                // keyed by slot name with the file stamp they came from:
                // the screen reads many fields per slot.
                val slotStateCache =
                    HashMap<String, Pair<Pair<Long, Long>, WolfSaveFormat.GameState>>()
                // Play time (Sys29, seconds) carried in by a load,
                // plus the engine tick it was carried in at.
                var playSecondsBase = 0
                var playStartTick = 0L
                val audio = WolfAudioPlayer().also { activeAudio = it }
                val soundPreloadCache = WolfSoundPreloadCache()
                // A video whose picture cannot play (corrupt OGV, or
                // AVI/MPG without a device codec) may still have a
                // Vorbis/Opus audio track the Rust decoders can play
                // alone; the picture is dropped, the sound is not.
                // Decoding runs off the main thread and a stale
                // generation (erased or replaced meanwhile) is
                // dropped instead of starting late.
                ui.videoErrorHandler = { failed ->
                    gameLoopScope.launch(Dispatchers.IO) {
                        val wav = when {
                            failed.file != null ->
                                WolfArchiveNative.decodeAudioFileWav(failed.file.path)
                            failed.bytes?.isNotEmpty() == true ->
                                WolfArchiveNative.decodeAudioWav(
                                    failed.bytes!!,
                                    WolfAudioFiles.extensionOf(failed.identity),
                                )
                            else -> null
                        }
                        if (wav == null) {
                            android.util.Log.w(
                                "WolfRuntime",
                                "video audio track undecodable slot=${failed.slot} " +
                                    failed.identity,
                            )
                        } else if (ui.videoAudioGeneration == failed.generation) {
                            android.util.Log.i(
                                "WolfRuntime",
                                "video playing audio only slot=${failed.slot} " +
                                    failed.identity,
                            )
                            audio.playBytes(
                                WolfSoundRequest(
                                    channel = WolfAudioPlayer.VIDEO_AUDIO_CHANNEL,
                                    resourceId = -1,
                                    dataPath = failed.identity,
                                    volumePercent = failed.volumePercent,
                                    frequencyPercent = 100,
                                    fadeFrames = 0,
                                    looping = failed.loop,
                                ),
                                failed.identity,
                                wav,
                            )
                        }
                    }
                }
                // Load databases lazily: full user DB files are multi-megabyte
                // and must not block the first rendered frames.
                var database: WolfDatabase? = null
                fun ensureDatabase(): WolfDatabase {
                    val existing = database
                    if (existing != null) return existing
                    val loaded = runCatching { WolfDatabase.load(source) }
                        .onFailure {
                            logger.error(
                                "runtime.database_load_failed",
                                mapOf("error" to (it.message ?: "unknown")),
                            )
                        }
                        .getOrElse { WolfDatabase.empty() }
                    database = loaded
                    return loaded
                }
                fun decodeNumberRef(raw: Int): Int = when (raw) {
                    in 2_000_000..2_999_999 -> raw - 2_000_000
                    in 8_000_000..8_999_999 -> -(raw - 8_000_000) - 1
                    in 9_000_000..9_000_999 -> -2_000_000 - (raw - 9_000_000)
                    in 1_600_000..1_699_999 -> -1_000_000 - (raw - 1_600_000)
                    else -> raw
                }
                fun decodeStringRef(raw: Int): Int = when (raw) {
                    in 3_000_000..3_999_999 -> raw - 3_000_000
                    in 1_600_000..1_699_999 -> -1_000_000 - (raw - 1_600_000)
                    else -> raw
                }
                fun readStringRef(raw: Int): String {
                    val key = decodeStringRef(raw)
                    return interpreter?.strings?.get(key) ?: machineStrings[key] ?: ""
                }
                fun writeStringRef(raw: Int, value: String) {
                    val key = decodeStringRef(raw)
                    interpreter?.strings?.set(key, value)
                    machineStrings[key] = value
                }
                fun readNumberRef(raw: Int): Int {
                    // Same read-side refs as the interpreter: 8M+X rolls
                    // random, 3M+X reads a string variable as a number.
                    if (raw in 8_000_000..8_999_999) {
                        val active = interpreter
                        return if (active != null) {
                            active.randomInRange(0, raw - 8_000_000)
                        } else {
                            machineRandomState =
                                machineRandomState * 1103515245 + 12345
                            val roll = (machineRandomState ushr 1).toLong() and 0x7FFF_FFFFL
                            (roll % (raw - 8_000_000 + 1)).toInt()
                        }
                    }
                    if (raw in 3_000_000..3_999_999) {
                        val text = readStringRef(raw)
                        val prefix = Regex("""^\s*[+-]?\d+""").find(text)?.value?.trim()
                        return prefix?.toIntOrNull() ?: 0
                    }
                    val active = interpreter
                    val key = decodeNumberRef(raw)
                    return active?.variables?.get(key) ?: machineVariables[key] ?: 0
                }
                fun writeNumberRef(raw: Int, value: Int) {
                    val key = decodeNumberRef(raw)
                    interpreter?.variables?.set(key, value)
                    machineVariables[key] = value
                }
                var forceCompose = true
                fun needsRustDecode(path: String): Boolean =
                    WolfAudioFiles.extensionOf(path) in
                        setOf("mid", "midi", "aiff", "aif", "ogv", "wma", "asf")

                /**
                 * Resolves a transition mask id through system database
                 * type 11 (transition types): entry name plus its
                 * registered image when one loads. Null for fade/reuse
                 * ids and unresolvable entries; the effect state then
                 * uses a crossfade or a procedural pattern.
                 */
                fun resolveTransitionMaskById(
                    maskId: Int,
                ): WolfScreenEffectState.MaskSource? {
                    if (maskId < 0) return null
                    if (transitionMasks.containsKey(maskId)) {
                        return transitionMasks[maskId]
                    }
                    val resolved = runCatching {
                        val type = ensureDatabase()
                            .bank(WolfDatabase.Kind.SYSTEM)
                            ?.typeAt(WolfScreenEffectState.TRANSITION_TYPE_INDEX)
                            ?: return@runCatching null
                        if (maskId !in type.entries.indices) return@runCatching null
                        val entryName = type.entryNames.getOrElse(maskId) { "" }
                        val file = if (type.isStringField(0)) {
                            type.readString(maskId, 0).trim()
                        } else {
                            ""
                        }
                        val image = if (file.isEmpty()) {
                            null
                        } else {
                            pictures.resolvePath(source, file)?.let { path ->
                                WolfSceneLoader.decodeImageRgba(source, path)?.let {
                                    WolfScreenEffectState.Snapshot(it.rgba, it.width, it.height)
                                }
                            }
                        }
                        WolfScreenEffectState.MaskSource(image, entryName)
                    }.getOrNull()
                    transitionMasks[maskId] = resolved
                    return resolved
                }

                /** Restarts saved BGM/BGS at their positions; stops channels
                 *  the save had silent so a load never keeps the old track. */
                fun restoreLoopingAudio(saved: List<WolfSaveFormat.LoopingAudio>) {
                    for (channel in 0..1) {
                        if (saved.none { it.channel == channel }) {
                            audio.stopChannel(channel, 0)
                        }
                    }
                    for (track in saved) {
                        if (track.channel !in 0..1 || track.path.isBlank()) continue
                        val request = WolfSoundRequest(
                            channel = track.channel,
                            resourceId = -1,
                            dataPath = track.path,
                            volumePercent = track.volumePercent,
                            frequencyPercent = track.frequencyPercent,
                            fadeFrames = 0,
                            looping = true,
                        )
                        val file = File(stored.gameRoot, track.path)
                        if (file.isFile && !needsRustDecode(track.path)) {
                            audio.play(request, file, track.positionMs)
                        } else {
                            val bytes = runCatching { source.read(track.path) }.getOrNull()
                                ?.let { raw ->
                                    if (needsRustDecode(track.path)) {
                                        WolfArchiveNative.decodeAudioWav(
                                            raw,
                                            WolfAudioFiles.extensionOf(track.path),
                                        )
                                    } else {
                                        raw
                                    }
                                }
                            if (bytes != null) {
                                audio.playBytes(request, track.path, bytes, track.positionMs)
                            }
                        }
                    }
                }
                /** Full save snapshot including party/chip/input/random state. */
                fun snapshotGameState(): WolfSaveFormat.GameState {
                    interpreter?.let {
                        // Runners share the machine banks; copying a map onto
                        // itself after clear() would wipe it.
                        if (machineVariables !== it.variables) {
                            machineVariables.clear(); machineVariables.putAll(it.variables)
                        }
                        if (machineStrings !== it.strings) {
                            machineStrings.clear(); machineStrings.putAll(it.strings)
                        }
                        machineRandomState = it.randomState
                    }
                    // Live selves of the running event sit in the machine
                    // banks; fold them into their stored bank first.
                    activeEventId?.let { storeMapSelves(it) }
                    interpreter?.currentCommonEventId()?.let { id ->
                        machineCommonSelves[id] =
                            HashMap(
                                machineVariables.filterKeys { it in -1_000_099..-1_000_000 },
                            ) to HashMap(
                                machineStrings.filterKeys {
                                    it in -1_000_099..-1_000_000 || it in 1_600_000..1_699_999
                                },
                            )
                    }
                    return WolfSaveFormat.GameState(
                        title = project.title,
                        mapPath = mapPath,
                        tileX = engine.position().tileX,
                        tileY = engine.position().tileY,
                        variables = HashMap(machineVariables),
                        strings = HashMap(machineStrings),
                        facing = engine.facing.name,
                        partyMembers = party.members.map { it.orEmpty() },
                        partyTransparent = party.transparent,
                        partyFollowing = party.following,
                        partySynchro = party.synchro,
                        chipSettings = HashMap(engine.chipState.chipSettings),
                        chipsetOverride = engine.chipState.chipsetOverride ?: -1,
                        overwrittenChips = engine.chipState.overwritten.entries
                            .sortedWith(compareBy({ it.key.first }, { it.key.second }, { it.key.third }))
                            .flatMap { (cell, chip) -> listOf(cell.first, cell.second, cell.third, chip) },
                        bannedInputs = inputState.bannedSnapshot(),
                        randomState = machineRandomState,
                        pictures = pictures.all(),
                        toneRed = screenEffects.tone.red,
                        toneGreen = screenEffects.tone.green,
                        toneBlue = screenEffects.tone.blue,
                        transitionMaskId = screenEffects.transitionConfig?.maskId ?: -1,
                        transitionFrames = screenEffects.transitionConfig?.durationFrames ?: 0,
                        transitionFlag = screenEffects.transitionConfig?.flag ?: false,
                        transitionMode = screenEffects.transitionConfig?.mode ?: 0,
                        partySavedMembers = party.savedSnapshot()?.map { it.orEmpty() },
                        partySavedTransparent = party.savedTransparent(),
                        partySavedFollowing = party.savedFollowing(),
                        placement = engine.placementSnapshot(),
                        database = ensureDatabase().snapshot(),
                        loopingAudio = audio.loopingVoices().mapNotNull { voice ->
                            val root = stored.gameRoot.canonicalPath
                            val path = when {
                                voice.identity.startsWith(root) ->
                                    voice.identity.removePrefix(root).trimStart('/', '\\')
                                voice.identity.contains("://") -> return@mapNotNull null
                                else -> voice.identity
                            }
                            WolfSaveFormat.LoopingAudio(
                                voice.channel, path, voice.volumePercent,
                                voice.frequencyPercent, voice.positionMs,
                            )
                        },
                        commonSelves = machineCommonSelves.mapValues { (_, bank) ->
                            HashMap(bank.first) to HashMap(bank.second)
                        },
                        mapEventSelves = machineMapSelves.mapValues { (_, bank) ->
                            HashMap(bank.first) to HashMap(bank.second)
                        },
                    )
                }
                /** Restores the core section of a save; call after replaceMap. */
                fun restoreCoreState(state: WolfSaveFormat.GameState) {
                    machineCommonSelves.clear()
                    state.commonSelves.forEach { (id, bank) ->
                        machineCommonSelves[id] = HashMap(bank.first) to HashMap(bank.second)
                    }
                    machineMapSelves.clear()
                    state.mapEventSelves.forEach { (key, bank) ->
                        machineMapSelves[key] = HashMap(bank.first) to HashMap(bank.second)
                    }
                    if (state.partyMembers.isEmpty()) {
                        party.reset(project.startingHeroGraphic)
                    } else {
                        party.restore(
                            state.partyMembers.map { it.ifBlank { null } },
                            state.partyTransparent,
                            state.partyFollowing,
                            state.partySynchro,
                        )
                    }
                    inputState.clear()
                    inputState.restore(state.bannedInputs)
                    val cells = HashMap<Triple<Int, Int, Int>, Int>()
                    var i = 0
                    while (i + 3 < state.overwrittenChips.size) {
                        cells[Triple(
                            state.overwrittenChips[i],
                            state.overwrittenChips[i + 1],
                            state.overwrittenChips[i + 2],
                        )] = state.overwrittenChips[i + 3]
                        i += 4
                    }
                    engine.restoreChipState(
                        state.chipSettings,
                        state.chipsetOverride.takeIf { it >= 0 },
                        cells,
                    )
                    runCatching {
                        engine.setFacing(WolfGameEngine.Direction.valueOf(state.facing))
                    }
                    if (state.randomState != 0) {
                        machineRandomState = state.randomState
                        interpreter?.randomState = state.randomState
                    }
                    pictures.restoreAll(state.pictures)
                    screenEffects.restoreTone(
                        WolfScreenEffectState.Tone(
                            state.toneRed, state.toneGreen, state.toneBlue,
                        ),
                        state.transitionMaskId.takeIf { it >= 0 }?.let {
                            WolfScreenEffectState.TransitionConfig(
                                it, state.transitionFrames, state.transitionFlag,
                                state.transitionMode,
                            )
                        },
                        state.transitionMaskId.takeIf { it >= 0 }
                            ?.let { resolveTransitionMaskById(it) },
                    )
                    party.restoreSavedSnapshot(
                        state.partySavedMembers?.map { it.ifBlank { null } },
                        state.partySavedTransparent,
                        state.partySavedFollowing,
                    )
                    engine.restorePlacement(state.placement)
                    ensureDatabase().restoreSnapshot(state.database)
                    restoreLoopingAudio(state.loopingAudio)
                }

                /** Stops the live event and parallel runners (load/title/end). */
                fun stopAllRunners() {
                    interpreter?.stopRun()
                    interpreter = null
                    activeTrigger = null
                    parallelCommonInterpreters.clear()
                    parallelMapInterpreters.clear()
                    firedAutoCommonEvents.clear()
                    reservedCommonEvents.clear()
                    pendingMapEventCalls.clear()
                    stopNonPicture = false
                    frozenBaseFrame = null
                    engine.moveDuringEvent = true
                    ui.message = null
                    ui.choices = emptyList()
                    ui.textInput = null
                }
                fun resolveMapPathForId(mapId: Int): String? {
                    if (mapId < 0) return null
                    val type = ensureDatabase()
                        .bank(WolfDatabase.Kind.SYSTEM)?.typeAt(0)
                    if (type != null && type.isStringField(0) &&
                        mapId in type.entries.indices
                    ) {
                        val file = type.readString(mapId, 0).replace('\\', '/').trim()
                        if (file.isNotEmpty()) {
                            val stem = file.substringAfterLast('/')
                            val candidates = listOf(
                                if (file.startsWith("Data/", ignoreCase = true)) file
                                else "Data/$file",
                                "Data/MapData/$stem",
                            ).distinct()
                            candidates.firstOrNull {
                                runCatching { source.has(it) }.getOrDefault(false)
                            }?.let { return it }
                        }
                    }
                    return resolveMapPath(source, mapId)
                }
                engine.routeVariableReader = { raw -> readNumberRef(raw) }
                engine.routeVariableWriter = { raw, value -> writeNumberRef(raw, value) }
                engine.routeGraphicResolver = { entry ->
                    val type = ensureDatabase()
                        .bank(WolfDatabase.Kind.SYSTEM)?.typeAt(8)
                    if (type == null || entry !in type.entries.indices ||
                        !type.isStringField(0)
                    ) {
                        null
                    } else {
                        type.readString(entry, 0).replace('\\', '/')
                    }
                }
                var routeSoundHandler: (Int) -> Unit = {}
                engine.routeSoundPlayer = { entry -> routeSoundHandler(entry) }
                engine.routeUnknownStepHandler = { stepType, args ->
                    unhandledRouteSteps.merge(stepType, 1, Int::plus)
                    android.util.Log.w(
                        "WolfRuntime",
                        "unhandled move-route step=$stepType args=$args",
                    )
                }
                var composeJob: kotlinx.coroutines.Job? = null
                var composeGeneration = 0
                var lastAutosavePath: String? = null
                val hostCallbacks = object : WolfInterpreter.Host {
                    override fun onMessage(text: String) {
                        // Drop confirms that opened this window so it is not
                        // dismissed on the same press.
                        pendingConfirmEdges.set(0)
                        latchedWolfKey.set(0)
                        latchedWolfKeyTtl.set(0)
                        ui.message = text
                    }
                    override fun onStringInput(
                        maxLength: Int,
                        current: String,
                    ): String? = null

                    override fun onMessageClosed() {
                        ui.message = null
                        forceCompose = true
                    }

                    override fun onForceCloseMessage() {
                        if (interpreter?.forceCloseWindow() == true) {
                            ui.message = null
                            ui.choices = emptyList()
                        }
                        forceCompose = true
                    }
                    override fun onForceInterruptMain() {
                        // 1002 from a parallel runner unwinds the main
                        // event only inside a common event; its window
                        // closes with it.
                        val main = interpreter
                        if (main != null && main.inCommonEvent()) {
                            main.abortMainEvent()
                            ui.message = null
                            ui.choices = emptyList()
                            forceCompose = true
                        }
                    }
                    override fun onChoices(options: List<String>) {
                        // Sys7 is the next choice window's initial row
                        // (the title menu sets it to Continue when a
                        // save exists).
                        choiceIndex = readNumberRef(9_000_007)
                            .coerceIn(0, (options.size - 1).coerceAtLeast(0))
                        choiceArmed = true // latch already cleared; first confirm selects
                        choicesOpenedAtMs = android.os.SystemClock.elapsedRealtime()
                        pendingConfirmEdges.set(0)
                        latchedWolfKey.set(0)
                        latchedWolfKeyTtl.set(0)
                        ui.choices = options
                        // Options matter for diagnosis: a picture-driven menu and
                        // a real 102 menu look identical on screen, and knowing
                        // the text is what tells them apart.
                        android.util.Log.i(
                            "WolfRuntime",
                            "choices opened opts=${options.map { it.take(24) }}",
                        )
                    }
                    override fun expandText(text: String): String {
                        val active = interpreter
                        return WolfText.interpolate(
                            text,
                            variables = active?.variables ?: machineVariables,
                            strings = active?.strings ?: machineStrings,
                            database = database,
                        )
                    }
                    override fun onStopNonPicture(stopped: Boolean) {
                        if (stopped && !stopNonPicture) {
                            stopNonPicture = true
                            frozenBaseFrame = null
                        } else if (!stopped && stopNonPicture) {
                            stopNonPicture = false
                            frozenBaseFrame = null
                        }
                        forceCompose = true
                    }
                    override fun onMoveDuringEvent(enabled: Boolean) {
                        engine.moveDuringEvent = enabled
                    }
                    override fun onCallMapEvent(eventId: Int, reserve: Boolean): Boolean {
                        pendingMapEventCalls.addLast(eventId)
                        return true
                    }
                    override fun onKeyPoll(): Int {
                        // Mouse buttons take precedence when pressed: WOLF's
                        // picture menus poll for codes 20/21/22 (see
                        // sub_A0B700) and compare with 111, so a keyboard code
                        // can never satisfy them. The latch is left alone so a
                        // keyboard press is still delivered once the pointer is
                        // released.
                        // Automatic input (125) is what scripts poll for in
                        // cutscenes, and it works while player input is banned.
                        if (inputState.autoKey != 0) return inputState.autoKey
                        if (pointerDown.get()) {
                            return if (inputState.isBanned(POINTER_KEY_LEFT)) 0 else POINTER_KEY_LEFT
                        }
                        // Keep the latch across non-waiting polls; waiting
                        // InputKey clears it via onKeyConsumed once accepted.
                        val latched = latchedWolfKey.get()
                        val key = if (latched != 0) latched else currentWolfKey.get()
                        // Ban input (126): banned keys read as no input.
                        return if (inputState.isBanned(key)) 0 else key
                    }

                    override fun onPointerPosition(): Pair<Int, Int>? {
                        val x = pointerX.get()
                        val y = pointerY.get()
                        return if (x < 0 || y < 0) null else x to y
                    }

                    override fun onPictureAt(x: Int, y: Int, firstSlot: Int, count: Int): Int {
                        if (count <= 0) return -1
                        var found = -1
                        for (offset in 0 until count) {
                            val rect = pictureBounds[firstSlot + offset] ?: continue
                            if (rect.contains(x, y)) found = offset
                        }
                        return found
                    }
                    override fun onCharacterQuery(target: Int, field: Int): Int? =
                        engine.characterField(target, field)

                    override fun onPositionQuery(field: Int, x: Int, y: Int): Int? =
                        engine.positionField(field, x, y)

                    override fun onPictureQuery(slot: Int, field: Int): Int? {
                        val picture = pictures.all().firstOrNull { it.slot == slot }
                        val bounds = pictureBounds[slot]
                        return when (field) {
                            0 -> picture?.effectiveX ?: 0
                            1 -> picture?.effectiveY ?: 0
                            2 -> bounds?.width() ?: 0
                            3 -> bounds?.height() ?: 0
                            4 -> (picture?.pattern ?: -1) + 1
                            5 -> picture?.effectiveOpacity ?: 0
                            6 -> picture?.effectiveAngleTenths ?: 0
                            7 -> picture?.effectiveZoomX ?: 0
                            8 -> {
                                val cursor = onPointerPosition()
                                when {
                                    picture == null -> -1
                                    bounds?.contains(
                                        cursor?.first ?: -1, cursor?.second ?: -1,
                                    ) == true -> 1
                                    else -> 0
                                }
                            }
                            // Scripts gate slot loops on 9 (in use) and
                            // store 11 as the zoom; keep both exact.
                            9 -> if (picture != null) 1 else 0
                            10 -> if (picture?.isText == true) 1 else -1
                            11 -> picture?.effectiveZoomX ?: 0
                            12 -> picture?.effectiveZoomY ?: 0
                            else -> null
                        }
                    }

                    override fun onOtherQuery(field: Int): Int? {
                        // 0 map id, 1/2 BGM/BGS row, 3/4 position ms,
                        // 5/6 duration ms, 7/8/9 mouse buttons, 10 wheel,
                        // 11/12 mouse delta, 13/30 event at the mouse,
                        // 14 caller event, 15/16 map size, 20/21 mouse
                        // position, 25 tileset, 26 event count, 29 mouse
                        // inside, 31 zoom percent, 32/33 zoom centre.
                        // The rest answer null: the interpreter reports
                        // the field once and reads 0.
                        val bgm = audio.channelState(0)
                        val bgs = audio.channelState(1)
                        val cursor = onPointerPosition()
                        return when (field) {
                            0 -> {
                                val name = mapPath.substringAfterLast('/')
                                    .removeSuffix(".mps")
                                Regex("""^Map0*(\d+)$""", RegexOption.IGNORE_CASE)
                                    .find(name)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
                            }
                            1 -> bgm.first
                            2 -> bgs.first
                            3 -> bgm.second
                            4 -> bgs.second
                            5 -> bgm.third
                            6 -> bgs.third
                            7 -> if (onKeyPoll() == POINTER_KEY_LEFT) 1 else 0
                            8 -> if (onKeyPoll() == 21) 1 else 0
                            9 -> if (onKeyPoll() == 22) 1 else 0
                            10 -> 0
                            11 -> mouseDeltaX.get()
                            12 -> mouseDeltaY.get()
                            13, 30 -> cursor?.let { (x, y) -> engine.eventIdAtScreen(x, y) } ?: -1
                            14 -> engine.currentEventId ?: -1
                            15 -> engine.mapSize().first
                            16 -> engine.mapSize().second
                            20 -> cursor?.first ?: 0
                            21 -> cursor?.second ?: 0
                            25 -> engine.tilesetIdInEffect()
                            26 -> engine.eventCount()
                            29 -> {
                                val (w, h) = engine.screenSize()
                                if (cursor != null && cursor.first in 0 until w &&
                                    cursor.second in 0 until h
                                ) 1 else 0
                            }
                            31 -> mapZoom.currentZoom.zoomPercent
                            32 -> mapZoom.currentZoom.centerX
                            33 -> mapZoom.currentZoom.centerY
                            else -> null
                        }
                    }

                    override fun onKeyboardPoll(specific: Int?): Int {
                        // Basic confirm/cancel/sub/directions map to the
                        // keyboard codes scripts poll (Z/X/Shift/arrows);
                        // automatic input counts the same way.
                        val basic = when {
                            inputState.autoKey != 0 -> inputState.autoKey
                            latchedWolfKey.get() != 0 -> latchedWolfKey.get()
                            else -> currentWolfKey.get()
                        }
                        val code = when (basic) {
                            WolfInputState.KEY_CONFIRM -> 144
                            WolfInputState.KEY_CANCEL -> 145
                            WolfInputState.KEY_SHIFT -> 142
                            WolfInputState.KEY_MENU -> 115
                            WolfInputState.KEY_UP -> 300
                            WolfInputState.KEY_DOWN -> 308
                            WolfInputState.KEY_LEFT -> 303
                            WolfInputState.KEY_RIGHT -> 305
                            else -> 0
                        }
                        if (code == 0 || inputState.isBanned(basic)) return 0
                        return if (specific == null || specific == code) code else 0
                    }

                    override fun onKeyConsumed() {
                        android.util.Log.i("WolfRuntime", "key consumed")
                        latchedWolfKey.set(0)
                        latchedWolfKeyTtl.set(0)
                    }
                    override fun onDatabase(command: EventCommand) {
                        runCatching {
                            ensureDatabase().execute(
                                command,
                                readNumber = ::readNumberRef,
                                writeNumber = ::writeNumberRef,
                                readString = ::readStringRef,
                                writeString = ::writeStringRef,
                            )
                        }.onFailure {
                            android.util.Log.e("WolfRuntime", "database op failed code=${command.commandType}", it)
                        }
                    }
                    override fun onTeleportTarget(mapId: Int, tileX: Int, tileY: Int, target: Int) {
                        if (target != -1) {
                            // Event target (-2 calling event, >= 0 event id).
                            // A destination on another map parks the event
                            // there; it must never move the hero instead.
                            val eventId = if (target == -2) engine.currentEventId else target
                            if (eventId == null || eventId < 0) return
                            val destPath = resolveMapPathForId(mapId)
                            when {
                                mapId <= 0 || destPath == mapPath ->
                                    engine.teleportEvent(eventId, tileX, tileY)
                                destPath != null ->
                                    engine.teleportEventToMap(
                                        eventId, destPath, tileX, tileY,
                                    )
                                else -> engine.teleportEventToMap(
                                    eventId, "map:$mapId", tileX, tileY,
                                )
                            }
                            forceCompose = true
                            return
                        }
                        if (mapId < 0) {
                            engine.teleportHero(tileX, tileY)
                            forceCompose = true
                            return
                        }
                        // WOLF applies a move-place immediately: the map and
                        // hero change at the teleport point, and the calling
                        // event continues on the new map (fade/inits run after).
                        val target = resolveMapPathForId(mapId)
                        val bytes = target?.let { runCatching { source.read(it) }.getOrNull() }
                        android.util.Log.i(
                            "WolfRuntime",
                            "teleport mapId=$mapId pos=$tileX,$tileY path=$target ok=${bytes != null}",
                        )
                        if (target != null && bytes != null) {
                            val nextMap = MapFile.parse(bytes)
                            map = nextMap
                            mapPath = target
                            pictures.clear()
                            WolfSceneLoader.clearCache()
                            composeGeneration++
                            composeJob?.cancel()
                            composeJob = null
                            forceCompose = true
                            engine.replaceMap(nextMap, tileX, tileY, target)
                        } else {
                            // Missing destination (common in partial deployments):
                            // drop overlays so the current map stays playable.
                            pictures.clear()
                            ui.video = null
                            forceCompose = true
                            engine.queueTransfer(mapId, tileX, tileY)
                        }
                    }
                    override fun onFileExists(name: String): Boolean {
                        val cleaned = name.removePrefix("/").replace("\\", "/")
                        if (cleaned.isEmpty()) return false
                        // Save scripts probe Data/Save/<name> for slots; also
                        // check the host saves root for the same-relative file.
                        val saveRel = cleaned.removePrefix("Save/").removePrefix("Data/")
                        val dataPath = "Data/Save/$saveRel"
                        if (runCatching { source.has(dataPath) }.getOrDefault(false)) return true
                        val root = stored.gameRoot
                        val dirs = listOf(
                            LooseGamePaths.resolve(root, "Data/Save") ?: File(root, "Data/Save"),
                            LooseGamePaths.resolve(root, "Save") ?: File(root, "Save"),
                            File(root, "MakerPlaySaves"),
                        )
                        if (dirs.any { File(it, saveRel).isFile }) return true
                        if (WolfNamedSaveFields.exists(stored.gameRoot, name)) return true
                        // A numbered slot probe answers for that slot:
                        // its MakerPlay snapshot or a shipped official
                        // file, not for any other slot.
                        saveDataSlot(name)?.let { slot ->
                            return saveManager.has(slotSaveName(slot)) ||
                                officialSaveName(slot) != null
                        }
                        // The title's Continue branch probes for its own save
                        // slots (SaveData01.sav / file1.sav / ...) before it
                        // opens the load UI. A MakerPlay snapshot lives under a
                        // different name, so without this the probe reports
                        // "no save" and Continue falls through to a brand new
                        // game - which is exactly what happened on device: a
                        // cold start after saving in Map119 resumed into
                        // Map114 (25,15) instead of the saved (16,20).
                        return hasAnyMakerPlaySnapshot() ||
                            (1..WolfSaveSelection.MAX_PROBE_SLOTS)
                                .any { officialSaveName(it) != null }
                    }

                    /** True when at least one MakerPlay snapshot can be resumed. */
                    private fun hasAnyMakerPlaySnapshot(): Boolean =
                        WolfSaveSelection.hasResumableSave { name -> saveManager.load(name) }

                    override fun onSaveFile(name: String): Boolean {
                        val cleaned = name.removePrefix("/").replace("\\", "/")
                        if (cleaned.isEmpty()) return false
                        val saveRel = cleaned.removePrefix("Save/").removePrefix("Data/")
                        return runCatching {
                            if (!isSafeSaveRel(saveRel)) return@runCatching false
                            val saveDir = LooseGamePaths.resolve(stored.gameRoot, "Data/Save")
                                ?: File(stored.gameRoot, "Data/Save")
                            saveDir.mkdirs()
                            val marker = LooseGamePaths.resolve(saveDir, saveRel)
                                ?: File(saveDir, saveRel)
                            marker.parentFile?.mkdirs()
                            // Never overwrite a shipped official save.
                            if (!marker.exists()) marker.writeBytes(byteArrayOf(1))
                            // Mirror AUTO snapshots into MakerPlay slots so Continue
                            // can restore a real map instead of a title probe.
                            val auto = Regex("""AUTO(\d+)\.sav""", RegexOption.IGNORE_CASE)
                                .find(saveRel)
                            if (auto != null) {
                                val slot = auto.groupValues[1].toIntOrNull() ?: 1
                                onSave(slot)
                            }
                            WolfNamedSaveFields.clear(stored.gameRoot, name)
                            android.util.Log.i("WolfRuntime", "save-file $saveRel path=$mapPath")
                            true
                        }.getOrDefault(false)
                    }

                    override fun onDeleteFile(name: String): Boolean {
                        val cleaned = name.removePrefix("/").replace("\\", "/")
                        val saveRel = cleaned.removePrefix("Save/").removePrefix("Data/")
                            .removePrefix("Save/")
                        if (!isSafeSaveRel(saveRel)) return false
                        var deleted = false
                        for (dir in listOf(
                            LooseGamePaths.resolve(stored.gameRoot, "Data/Save")
                                ?: File(stored.gameRoot, "Data/Save"),
                            LooseGamePaths.resolve(stored.gameRoot, "Save")
                                ?: File(stored.gameRoot, "Save"),
                            File(stored.gameRoot, "MakerPlaySaves"),
                        )) {
                            val file = LooseGamePaths.resolve(dir, saveRel) ?: File(dir, saveRel)
                            if (file.isFile && file.delete()) deleted = true
                        }
                        if (WolfNamedSaveFields.exists(stored.gameRoot, name)) {
                            WolfNamedSaveFields.clear(stored.gameRoot, name)
                            deleted = true
                        }
                        saveDataSlot(name)?.let { slot ->
                            val slotName = slotSaveName(slot)
                            val file = File(savesRoot, "$slotName.mkpsave")
                            if (file.isFile && file.delete()) deleted = true
                            slotStateCache.remove(slotName)
                        }
                        return deleted
                    }

                    /**
                     * A script-supplied file name as a safe save-relative
                     * path, mirroring the Rust host: `Save/`/`Data/`
                     * prefixes stripped, escapes refused. The save
                     * folder itself (for a listing) is the empty path.
                     */
                    private fun saveRelPath(name: String): String? {
                        val rel = name.trim().trimStart('/').replace("\\", "/")
                        if (rel.trimEnd('/') == "Save" || rel.trimEnd('/') == "Data/Save") {
                            return ""
                        }
                        val stripped = rel.removePrefix("Save/")
                            .removePrefix("Data/").removePrefix("Save/")
                        return stripped.takeIf { isSafeSaveRel(it) }
                    }

                    /** Shipped BasicData .dat files are never script file targets. */
                    private fun isProtectedBasicData(rel: String): Boolean =
                        rel.startsWith("BasicData/", ignoreCase = true) &&
                            rel.endsWith(".dat", ignoreCase = true)

                    private fun saveDirs(): List<File> = listOf(
                        LooseGamePaths.resolve(stored.gameRoot, "Data/Save")
                            ?: File(stored.gameRoot, "Data/Save"),
                        LooseGamePaths.resolve(stored.gameRoot, "Save")
                            ?: File(stored.gameRoot, "Save"),
                        File(stored.gameRoot, "MakerPlaySaves"),
                    )

                    override fun onDirectoryExists(name: String): Boolean {
                        val rel = saveRelPath(name) ?: return false
                        if (saveDirs().any { File(it, rel).isDirectory }) return true
                        return listOf("Data/Save/$rel", "Save/$rel", "Data/$rel", rel)
                            .any { dir ->
                                runCatching { source.list(dir).isNotEmpty() }
                                    .getOrDefault(false)
                            }
                    }

                    override fun onReadTextFile(name: String): String? {
                        val rel = saveRelPath(name) ?: return null
                        if (rel.isEmpty() || isProtectedBasicData(rel)) return null
                        // The save folder shadows the shipped file.
                        for (dir in saveDirs()) {
                            val file = File(dir, rel)
                            if (file.isFile) {
                                return runCatching { file.readText() }.getOrNull()
                            }
                        }
                        for (candidate in listOf(
                            "Data/Save/$rel", "Save/$rel", "Data/$rel", rel,
                        )) {
                            val bytes = runCatching { source.read(candidate) }.getOrNull()
                            if (bytes != null) return String(bytes, Charsets.UTF_8)
                        }
                        return null
                    }

                    override fun onWriteTextFile(name: String, content: String): Boolean {
                        val rel = saveRelPath(name) ?: return false
                        if (rel.isEmpty() || isProtectedBasicData(rel)) return false
                        // Writes land in the save folder only, never
                        // over shipped game data.
                        return saveDirs().any { dir ->
                            runCatching {
                                val file = File(dir, rel)
                                file.parentFile?.mkdirs()
                                file.writeText(content)
                                true
                            }.getOrDefault(false)
                        }
                    }

                    override fun onListDirectory(name: String): List<String>? {
                        val rel = saveRelPath(name) ?: return null
                        val names = sortedSetOf<String>()
                        var found = false
                        for (dir in saveDirs()) {
                            val listing = File(dir, rel).list()
                            if (listing != null) {
                                found = true
                                names.addAll(listing)
                            }
                        }
                        for (candidate in listOf(
                            "Data/Save/$rel", "Save/$rel", "Data/$rel", rel,
                        )) {
                            val listing = runCatching { source.list(candidate) }
                                .getOrDefault(emptyList())
                            if (listing.isNotEmpty()) {
                                found = true
                                names.addAll(listing)
                            }
                        }
                        return if (found) names.toList() else null
                    }

                    /**
                     * 1000 ProFeature host side. File paths stay inside
                     * the game folder / MakerPlaySaves, like DEL_FILE;
                     * 5/7/8 are applied by the interpreter itself.
                     */
                    override fun onProFeature(command: EventCommand) {
                        val sub = command.params.firstOrNull() ?: -1
                        val first = command.strings.getOrNull(0) ?: ""
                        when (sub) {
                            5, 7, 8 -> Unit
                            0, 4 -> proScreenshot(first, jpeg = sub == 0)
                            1 -> {
                                val rel = proSafeRel(first)
                                if (rel == null ||
                                    proWriteTargets(rel).none { it.mkdirs() || it.isDirectory }
                                ) {
                                    proUnsupported(sub, "create folder", first)
                                }
                            }
                            2 -> {
                                val second = command.strings.getOrNull(1) ?: ""
                                val from = proSafeRel(first)
                                val to = proSafeRel(second)
                                val bytes = from?.let { rel ->
                                    runCatching { source.read(rel) }.getOrNull()
                                        ?: proWriteTargets(rel)
                                            .firstNotNullOfOrNull { file ->
                                                runCatching {
                                                    file.takeIf { it.isFile }?.readBytes()
                                                }.getOrNull()
                                            }
                                }
                                val done = bytes != null && to != null &&
                                    proWriteTargets(to).any { file ->
                                        runCatching {
                                            file.parentFile?.mkdirs()
                                            file.writeBytes(bytes)
                                            true
                                        }.getOrDefault(false)
                                    }
                                if (!done) proUnsupported(sub, "copy file", "$first -> $second")
                            }
                            3 -> {
                                val rel = proSafeRel(first)
                                // The editor forbids deleting inside Data/.
                                if (rel == null || rel.startsWith("Data/", ignoreCase = true)) {
                                    proUnsupported(sub, "delete file", first)
                                } else {
                                    proWriteTargets(rel).forEach { it.delete() }
                                }
                            }
                            6 -> {
                                android.util.Log.i(
                                    "WolfRuntime",
                                    "pro-restart arguments=$first",
                                )
                                restartWithBasic(first)
                            }
                            9 -> proVibrate(
                                power = (command.params.getOrNull(1) ?: 0)
                                    .coerceIn(0, 1000),
                                timeMs = (command.params.getOrNull(2) ?: 0)
                                    .coerceIn(0, 60_000),
                            )
                            else -> proUnsupported(sub, "unknown", first)
                        }
                    }

                    private fun proUnsupported(sub: Int, name: String, detail: String) {
                        android.util.Log.w(
                            "WolfRuntime",
                            "ProFeature subcommand $sub ($name) unsupported: $detail",
                        )
                    }

                    /** Safe deployment-relative path, or null when it escapes. */
                    private fun proSafeRel(name: String): String? {
                        val rel = name.trim().replace("\\", "/").trimStart('/')
                        if (rel.isEmpty() || ':' in rel || '\u0000' in rel) return null
                        if (rel.split('/').any {
                                it.isEmpty() || it == "." || it == ".."
                            }
                        ) {
                            return null
                        }
                        return rel
                    }

                    /**
                     * Writable mirrors of a ProFeature path: the game
                     * folder (where the game reads `Data/...` back) and
                     * MakerPlaySaves (where writes survive a read-only
                     * game folder), like DEL_FILE.
                     */
                    private fun proWriteTargets(rel: String): List<File> {
                        val stripped = rel
                            .removePrefix("Data/").removePrefix("data/")
                            .removePrefix("Save/").removePrefix("save/")
                        return listOf(
                            LooseGamePaths.resolve(stored.gameRoot, rel)
                                ?: File(stored.gameRoot, rel),
                            File(File(stored.gameRoot, "MakerPlaySaves"), stripped),
                        )
                    }

                    private fun proScreenshot(name: String, jpeg: Boolean) {
                        val rel = proSafeRel(name)
                        val frame = lastPresentedFrame
                        if (rel == null || frame == null) {
                            proUnsupported(
                                if (jpeg) 0 else 4,
                                if (jpeg) "screenshot JPG" else "screenshot PNG",
                                name,
                            )
                            return
                        }
                        runCatching {
                            val bitmap = android.graphics.Bitmap.createBitmap(
                                frame.width,
                                frame.height,
                                android.graphics.Bitmap.Config.ARGB_8888,
                            )
                            bitmap.setPixels(
                                WolfSceneLoader.argbFromRgba(frame.rgba),
                                0,
                                frame.width,
                                0,
                                0,
                                frame.width,
                                frame.height,
                            )
                            val bytes = java.io.ByteArrayOutputStream().use { out ->
                                bitmap.compress(
                                    if (jpeg) {
                                        android.graphics.Bitmap.CompressFormat.JPEG
                                    } else {
                                        android.graphics.Bitmap.CompressFormat.PNG
                                    },
                                    90,
                                    out,
                                )
                                out.toByteArray()
                            }
                            bitmap.recycle()
                            proWriteTargets(rel).forEach { file ->
                                runCatching {
                                    file.parentFile?.mkdirs()
                                    file.writeBytes(bytes)
                                }
                            }
                        }.onFailure {
                            proUnsupported(
                                if (jpeg) 0 else 4,
                                if (jpeg) "screenshot JPG" else "screenshot PNG",
                                "$name: $it",
                            )
                        }
                    }

                    private fun proVibrate(power: Int, timeMs: Int) {
                        if (power <= 0 || timeMs <= 0) return
                        val context = appContext.get() ?: return
                        runCatching {
                            val vibrator = if (
                                android.os.Build.VERSION.SDK_INT >=
                                android.os.Build.VERSION_CODES.S
                            ) {
                                val manager = context.getSystemService(
                                    android.os.VibratorManager::class.java,
                                )
                                manager?.defaultVibrator
                            } else {
                                @Suppress("DEPRECATION")
                                context.getSystemService(
                                    android.content.Context.VIBRATOR_SERVICE,
                                ) as? android.os.Vibrator
                            }
                            // No gamepad rumble backend; the device
                            // vibrator is the closest equivalent.
                            val amplitude = (power * 255 / 1000).coerceIn(1, 255)
                            vibrator?.vibrate(
                                android.os.VibrationEffect.createOneShot(
                                    timeMs.toLong(),
                                    amplitude,
                                ),
                            )
                        }
                    }

                    override fun onReadSaveNumber(name: String, field: Int): Int {
                        // Field writes against this file shadow its
                        // saved contents.
                        WolfNamedSaveFields.readOrNull(stored.gameRoot, name, field)
                            ?.let { return it }
                        // The MakerPlay snapshot is the save the player
                        // made; a shipped official file only answers
                        // when there is none.
                        slotStateFor(name)?.let { state ->
                            return snapshotNumber(state, field) ?: 0
                        }
                        val parsed = officialSaveField(name) ?: return 0
                        return officialNumber(parsed, field) ?: 0
                    }

                    override fun onWriteSaveNumber(name: String, field: Int, value: Int): Boolean =
                        WolfNamedSaveFields.write(stored.gameRoot, name, field, value)

                    override fun onReadSaveString(name: String, field: Int): String {
                        WolfNamedSaveFields.readStringOrNull(stored.gameRoot, name, field)
                            ?.let { return it }
                        slotStateFor(name)?.let { state ->
                            return snapshotString(state, field).orEmpty()
                        }
                        val parsed = officialSaveField(name) ?: return ""
                        return officialString(parsed, field).orEmpty()
                    }

                    override fun onWriteSaveString(
                        name: String,
                        field: Int,
                        value: String,
                    ): Boolean =
                        WolfNamedSaveFields.writeString(stored.gameRoot, name, field, value)

                    /** Slot number behind a `SaveDataNN.sav` name, when it has one. */
                    private fun saveDataSlot(name: String): Int? {
                        val base = name.replace("\\", "/").substringAfterLast('/')
                        val digits = base.removePrefix("SaveData")
                            .removePrefix("savedata")
                            .removeSuffix(".sav").removeSuffix(".SAV")
                        if (digits.isEmpty() || !digits.all { it.isDigit() }) return null
                        return digits.toIntOrNull()
                    }

                    /**
                     * MakerPlay snapshot behind a save-file name: a
                     * numbered slot, or the system file (slot 0).
                     * Named AUTO/Manual files share their slot snapshot
                     * through the onSaveFile mirror.
                     */
                    private fun slotStateFor(name: String): WolfSaveFormat.GameState? {
                        val slot = saveDataSlot(name) ?: run {
                            val normalized = WolfNamedSaveFields.normalizeName(name)
                            if (normalized.equals("Save/System.sav", ignoreCase = true)) {
                                0
                            } else {
                                val auto = Regex(
                                    """(?:AUTO|Manual)(\d+)\.sav""",
                                    RegexOption.IGNORE_CASE,
                                ).find(name.substringAfterLast('/'))
                                auto?.groupValues?.getOrNull(1)?.toIntOrNull()
                                    ?: return null
                            }
                        }
                        val slotName = slotSaveName(slot)
                        val stamp = saveManager.stamp(slotName) ?: return null
                        slotStateCache[slotName]?.let { (cachedStamp, state) ->
                            if (cachedStamp == stamp) return state
                        }
                        val state = runCatching { saveManager.load(slotName) }
                            .getOrNull() ?: return null
                        slotStateCache[slotName] = stamp to state
                        return state
                    }

                    private fun snapshotNumber(
                        state: WolfSaveFormat.GameState,
                        field: Int,
                    ): Int? = when (field) {
                        // Sys24 in a save file is the occupied flag
                        // the basic system's save/load screen gates
                        // on; the engine writes it as 1 into every
                        // save it makes.
                        9_000_024 -> 1
                        in 9_000_000..9_000_999 ->
                            state.variables[WolfInterpreter.sysVarKey(field - 9_000_000)]
                        in 2_000_000..2_999_999 -> state.variables[field - 2_000_000]
                        in 1_600_000..1_699_999 ->
                            state.variables[-1_000_000 - (field - 1_600_000)]
                        in 1_000_000_000..Int.MAX_VALUE ->
                            ensureDatabase().readSavedNumber(state.database, field)
                        else -> null
                    }

                    private fun snapshotString(
                        state: WolfSaveFormat.GameState,
                        field: Int,
                    ): String? = when (field) {
                        in 3_000_000..3_999_999 -> state.strings[field - 3_000_000]
                        in 1_600_000..1_699_999 ->
                            state.strings[-1_000_000 - (field - 1_600_000)]
                        in 1_000_000_000..Int.MAX_VALUE ->
                            ensureDatabase().readSavedString(state.database, field)
                        else -> null
                    }

                    private fun officialNumber(
                        parsed: WolfOfficialSave.PartialSave,
                        field: Int,
                    ): Int? = when (field) {
                        9_000_024 -> 1
                        in 9_000_000..9_000_999 ->
                            parsed.systemVariables[field - 9_000_000]
                        in 2_000_000..2_999_999 ->
                            parsed.normalVariables[field - 2_000_000]
                        in 1_100_000_000 until 1_200_000_000 ->
                            ensureDatabase().readOfficialNumber(parsed.userRows, field)
                        else -> null
                    }

                    private fun officialString(
                        parsed: WolfOfficialSave.PartialSave,
                        field: Int,
                    ): String? = when (field) {
                        in 3_000_000..3_999_999 ->
                            parsed.stringVariables[field - 3_000_000]
                        in 1_100_000_000 until 1_200_000_000 ->
                            ensureDatabase().readOfficialString(parsed.userRows, field)
                        else -> null
                    }

                    /**
                     * Shipped official save behind a named field, so unlock
                     * flags a game ships in `Save/System.sav` read back
                     * before MakerPlay has written its own record.
                     */
                    private fun officialSaveField(
                        name: String,
                    ): WolfOfficialSave.PartialSave? {
                        val normalized = WolfNamedSaveFields.normalizeName(name)
                            ?: return null
                        val candidates = listOf(
                            normalized,
                            "Data/$normalized",
                            normalized.removePrefix("Save/"),
                        )
                        val found = candidates.firstOrNull {
                            runCatching { source.has(it) }.getOrDefault(false)
                        } ?: return null
                        return runCatching {
                            WolfOfficialSave.parsePartial(
                                WolfOfficialSave.decrypt(source.read(found)),
                            )
                        }.getOrNull()
                    }

                    private fun isSafeSaveRel(rel: String): Boolean =
                        rel.isNotBlank() && rel.split('/').none {
                            it.isEmpty() || it == "." || it == ".." || ':' in it
                        }

                    override fun onSave(slot: Int): Boolean {
                        return runCatching {
                            android.util.Log.i(
                                "WolfRuntime",
                                "save slot=$slot path=$mapPath pos=${engine.position().tileX},${engine.position().tileY}",
                            )
                            val ok = saveManager.save(
                                slotSaveName(slot),
                                snapshotGameState(),
                            )
                            // The slot file was rewritten; field
                            // writes made against its previous
                            // contents no longer shadow it.
                            WolfNamedSaveFields.clear(
                                stored.gameRoot,
                                if (slot == 0) {
                                    "Save/System.sav"
                                } else {
                                    "Save/SaveData%02d.sav".format(slot)
                                },
                            )
                            // Mirror an existence marker into the game's Data/Save
                            // so its own load screen probes pass (AUTO{n}/Manual{n}).
                            runCatching {
                                val saveDir = LooseGamePaths.resolve(stored.gameRoot, "Data/Save")
                                    ?: File(stored.gameRoot, "Data/Save")
                                saveDir.mkdirs()
                                val name = when (slot) {
                                    0 -> "System.sav"
                                    else -> "AUTO$slot.sav"
                                }
                                val marker = File(saveDir, name)
                                if (!marker.exists()) marker.writeBytes(byteArrayOf(0))
                            }
                            ok
                        }.isSuccess
                    }

                    override fun onLoad(slot: Int): Boolean {
                        val name = slotSaveName(slot)
                        if (!saveManager.has(name)) return loadOfficialSlot(slot)
                        return runCatching {
                            val state = saveManager.load(name)
                            playSecondsBase = (
                                state.variables[WolfInterpreter.sysVarKey(29)] ?: 0
                                ).coerceAtLeast(0)
                            playStartTick = engine.tickCount
                            android.util.Log.i("WolfRuntime", "load slot=$slot path=${state.mapPath}")
                            machineVariables.clear(); machineVariables.putAll(state.variables)
                            machineStrings.clear(); machineStrings.putAll(state.strings)
                            // Self banks restore with the core state below;
                            // clear now so nothing leaks if that is skipped.
                            machineCommonSelves.clear()
                            machineMapSelves.clear()
                            // Loading replaces the whole session: the event
                            // that issued the load does not resume.
                            stopAllRunners()
                            saveLoadUi = null
                            mapZoom.reset()
                            if (source.has(state.mapPath)) {
                                map = MapFile.parse(source.read(state.mapPath))
                                mapPath = state.mapPath
                                pictures.clear()
                                ui.video = null
                                WolfSceneLoader.clearCache()
                                composeGeneration++
                                composeJob?.cancel()
                                composeJob = null
                                engine.replaceMap(map, state.tileX, state.tileY, mapPath)
                            }
                            restoreCoreState(state)
                            forceCompose = true
                            true
                        }.onFailure {
                            android.util.Log.w("WolfRuntime", "load slot=$slot failed: ${it.message}")
                        }.getOrDefault(false)
                    }

                    private fun slotSaveName(slot: Int): String =
                        if (slot == 0) "slot-0" else "slot-$slot"

                    /** First shipped official save file for [slot], if any. */
                    private fun officialSaveName(slot: Int): String? =
                        WolfOfficialSave.slotCandidates(slot).firstOrNull { name ->
                            runCatching { source.has(name) }.getOrDefault(false)
                        }

                    /** Selection row for an official slot, from its header and map id. */
                    private fun officialSlotInfo(
                        slot: Int,
                        sysDat: io.github.gdlbo.makerplay.wolfformat.DataBaseDat?,
                    ): WolfSaveSlotInfo? {
                        val name = officialSaveName(slot) ?: return null
                        val parsed = runCatching {
                            WolfOfficialSave.parsePartial(
                                WolfOfficialSave.decrypt(source.read(name)),
                            )
                        }.getOrNull() ?: return WolfSaveSlotInfo(
                            slot = slot, occupied = true, official = true,
                        )
                        val mapPath = parsed.mapId?.let { mapId ->
                            sysDat?.let { WolfOfficialSave.databaseMapPath(it, mapId) }
                                ?: resolveMapPath(source, mapId)
                        }.orEmpty()
                        return WolfSaveSlotInfo(
                            slot = slot,
                            occupied = true,
                            mapPath = mapPath,
                            tileX = parsed.hero?.tileX ?: 0,
                            tileY = parsed.hero?.tileY ?: 0,
                            official = true,
                        )
                    }

                    /**
                     * Shipped official save when no MakerPlay slot exists.
                     * Partial by design: every section the parser recovered
                     * is applied, and a section that failed to parse does
                     * not block the rest. Only a missing map or hero record
                     * makes the load fail outright.
                     */
                    private fun loadOfficialSlot(slot: Int): Boolean {
                        val saveName = officialSaveName(slot) ?: return false
                        return runCatching {
                            val parsed = WolfOfficialSave.parsePartial(
                                WolfOfficialSave.decrypt(source.read(saveName)),
                            )
                            val hero = parsed.hero ?: return@runCatching false
                            val mapId = parsed.mapId ?: return@runCatching false
                            val sysDat = runCatching {
                                io.github.gdlbo.makerplay.wolfformat.DataBaseDat.parse(
                                    source.read("Data/BasicData/SysDatabase.dat"),
                                )
                            }.getOrNull()
                            val path = sysDat
                                ?.let { WolfOfficialSave.databaseMapPath(it, mapId) }
                                ?.takeIf { runCatching { source.has(it) }.getOrDefault(false) }
                                ?: resolveMapPath(source, mapId)
                                ?: return@runCatching false
                            val parsedMap = MapFile.parse(source.read(path))
                            if (parsed.errors.isNotEmpty()) {
                                android.util.Log.w(
                                    "WolfRuntime",
                                    "official save slot=$slot partial: ${parsed.errors}",
                                )
                            }
                            runCatching {
                                ensureDatabase().applySavedUserRows(parsed.userRows)
                            }.onFailure {
                                android.util.Log.w(
                                    "WolfRuntime",
                                    "official save database rows failed: ${it.message}",
                                )
                            }
                            WolfOfficialSave.mergeNormalVariables(
                                machineVariables, parsed.normalVariables,
                            )
                            WolfOfficialSave.mergeStringVariables(
                                machineStrings, parsed.stringVariables,
                            )
                            interpreter?.let { active ->
                                if (active.variables !== machineVariables) {
                                    WolfOfficialSave.mergeNormalVariables(
                                        active.variables, parsed.normalVariables,
                                    )
                                }
                                if (active.strings !== machineStrings) {
                                    WolfOfficialSave.mergeStringVariables(
                                        active.strings, parsed.stringVariables,
                                    )
                                }
                            }
                            for ((number, value) in parsed.systemVariables) {
                                machineVariables[WolfInterpreter.sysVarKey(number)] = value
                                interpreter?.variables?.put(
                                    WolfInterpreter.sysVarKey(number), value,
                                )
                            }
                            playSecondsBase =
                                (parsed.systemVariables[29] ?: 0).coerceAtLeast(0)
                            playStartTick = engine.tickCount
                            machineCommonSelves.clear()
                            parsed.commonSelfInts.forEachIndexed { id, values ->
                                val numbers = HashMap<Int, Int>()
                                values.forEachIndexed { slot, value ->
                                    numbers[-1_000_000 - slot] = value
                                }
                                val texts = HashMap<Int, String>()
                                parsed.commonSelfStrings.getOrNull(id)
                                    ?.forEachIndexed { slot, text ->
                                        texts[-1_000_005 - slot] = text
                                    }
                                if (numbers.isNotEmpty() || texts.isNotEmpty()) {
                                    machineCommonSelves[id] = numbers to texts
                                }
                            }
                            // Map-event self variables, grouped by map id
                            // then event id; the load replaces every bank.
                            machineMapSelves.clear()
                            parsed.mapSelves.forEachIndexed { mapId, events ->
                                val eventMapPath = sysDat
                                    ?.let { WolfOfficialSave.databaseMapPath(it, mapId) }
                                    ?: resolveMapPath(source, mapId)
                                    ?: return@forEachIndexed
                                events.forEachIndexed { eventId, slots ->
                                    val numbers = HashMap<Int, Int>()
                                    slots.forEachIndexed { slot, value ->
                                        if (value != 0) numbers[-1_000_000 - slot] = value
                                    }
                                    if (numbers.isNotEmpty()) {
                                        machineMapSelves[eventMapPath to eventId] =
                                            numbers to HashMap()
                                    }
                                }
                            }
                            parsed.randomState?.let { machineRandomState = it }
                            stopAllRunners()
                            saveLoadUi = null
                            map = parsedMap
                            mapPath = path
                            ui.video = null
                            inputState.clear()
                            mapZoom.reset()
                            screenEffects.restoreTone(
                                parsed.screenTone?.let { tone ->
                                    WolfScreenEffectState.Tone(
                                        tone.first, tone.second, tone.third,
                                    )
                                } ?: WolfScreenEffectState.Tone.NEUTRAL,
                                null,
                            )
                            WolfSceneLoader.clearCache()
                            composeGeneration++
                            composeJob?.cancel()
                            composeJob = null
                            engine.replaceMap(map, hero.tileX, hero.tileY, mapPath)
                            // replaceMap cleared pictures and chip state;
                            // the saved ones go back on top.
                            pictures.clear()
                            for (picture in parsed.pictures) {
                                pictures.restoreSaved(picture)
                            }
                            parsed.grid?.let { grid ->
                                WolfOfficialSave.chipOverwrites(
                                    grid, parsedMap.layers,
                                    parsedMap.width, parsedMap.height,
                                )?.let { cells ->
                                    engine.restoreChipState(emptyMap(), null, cells)
                                }
                            }
                            val tile = project.tileSize.toDouble()
                            fun facingName(direction: Int): String = when (direction) {
                                4, 1, 7 -> "LEFT"
                                6, 3, 9 -> "RIGHT"
                                8 -> "UP"
                                else -> "DOWN"
                            }
                            engine.setFacing(
                                WolfGameEngine.Direction.valueOf(
                                    facingName(hero.direction),
                                ),
                            )
                            engine.restorePlacement(
                                WolfGameEngine.PlacementSnapshot(
                                    heroPixelX = hero.rawX / 2.0 * tile,
                                    heroPixelY = hero.rawY / 2.0 * tile,
                                    heroOpacity = hero.opacity,
                                    events = parsed.mapCharacters
                                        .filter { it.id >= 0 }
                                        .map { event ->
                                            WolfGameEngine.EventPlacement(
                                                eventId = event.id,
                                                pixelX = event.rawX / 2.0 * tile,
                                                pixelY = event.rawY / 2.0 * tile,
                                                facing = facingName(event.direction),
                                                opacity = event.opacity,
                                                slipThrough = false,
                                                aboveHero = false,
                                                fixedDirection = false,
                                                cooldown = 0,
                                                customRouteDone = false,
                                                departed = event.erased,
                                            )
                                        },
                                ),
                            )
                            val graphics = (listOf(hero) + parsed.partyCharacters)
                                .map { it.graphic.replace('\\', '/').trim() }
                                .filter { graphic ->
                                    graphic.contains('.') &&
                                        graphic.none { it.code < 32 }
                                }
                                .take(6)
                            if (graphics.isEmpty()) {
                                party.reset(project.startingHeroGraphic)
                            } else {
                                party.restore(
                                    graphics.map { it as String? },
                                    // Party transparency is the hero's
                                    // opacity; followers draw with it.
                                    transparent = hero.opacity == 0,
                                    following = true,
                                    synchro = false,
                                )
                            }
                            // The saved BGM replaces whatever was playing;
                            // no saved track means silence, not the old one.
                            val bgm = parsed.audioPaths.firstNotNullOfOrNull { audioPath ->
                                listOf(audioPath, "Data/$audioPath")
                                    .firstOrNull {
                                        runCatching { source.has(it) }
                                            .getOrDefault(false)
                                    }
                            }
                            restoreLoopingAudio(
                                if (bgm == null) {
                                    emptyList()
                                } else {
                                    listOf(
                                        WolfSaveFormat.LoopingAudio(
                                            channel = 0, path = bgm,
                                            volumePercent = 100,
                                            frequencyPercent = 100,
                                            positionMs = 0,
                                        ),
                                    )
                                },
                            )
                            android.util.Log.i(
                                "WolfRuntime",
                                "official load slot=$slot -> $path " +
                                    "pos=${hero.tileX},${hero.tileY} " +
                                    "vars=${parsed.normalVariables.size} " +
                                    "strings=${parsed.stringVariables.size} " +
                                    "pictures=${parsed.pictures.size} " +
                                    "events=${parsed.mapCharacters.size} " +
                                    "complete=${parsed.complete}",
                            )
                            forceCompose = true
                            true
                        }.onFailure {
                            android.util.Log.w(
                                "WolfRuntime",
                                "official load slot=$slot failed: ${it.message}",
                            )
                        }.getOrDefault(false)
                    }

                    override fun onPicture(command: EventCommand) {
                        // File-from-string-var forms ship an empty strings[] and
                        // point at a CSelf/string ref in params (title_back etc).
                        var resolved = command
                        if (command.strings.all { it.isBlank() }) {
                            // CSelf string slots (1.6M) or low string-vars (3.0M);
                            // skip params[0] so packed options like 3149840 are
                            // not treated as string ids.
                            // Geometry operands are CSelf refs too, so
                            // take the last ref that actually holds a
                            // string, not the first ref in the word.
                            val path = command.params.drop(1)
                                .filter {
                                    it in 1_600_000..1_699_999 ||
                                        it in 3_000_000..3_000_999
                                }
                                .map { strRef ->
                                    readStringRef(strRef).ifBlank {
                                        interpreter?.strings?.get(strRef)
                                            ?: machineStrings[strRef]
                                            ?: ""
                                    }
                                }
                                .lastOrNull { it.isNotBlank() }
                            if (path != null) {
                                resolved = command.copy(strings = listOf(path))
                            }
                        }
                        val expanded = if (resolved.strings.any { it.contains('\\') }) {
                            resolved.copy(strings = resolved.strings.map { expandText(it) })
                        } else {
                            resolved
                        }
                        pictures.apply(expanded)
                        syncVideoPicture(expanded)
                    }

                    /**
                     * WOLF plays video through the Picture command: a show
                     * with a video file name starts the overlay player, an
                     * erase of that slot stops it, a move repositions it.
                     * Re-showing (same slot, same file) restarts from the
                     * beginning, so every show gets a fresh generation.
                     * Only one video plays at a time: a show on another slot
                     * replaces the current player.
                     */
                    fun syncVideoPicture(command: EventCommand) {
                        val packed = command.params.getOrNull(0) ?: return
                        val process = packed and 0xF
                        val slot = command.params.getOrNull(1) ?: return
                        val fileName = command.strings.firstOrNull()
                            ?.takeIf { it.isNotBlank() }
                        when {
                            process == 2 || process == 3 -> {
                                if (ui.video?.slot == slot) ui.video = null
                                ui.videoAudioGeneration = -1L
                                audio.stopChannel(
                                    WolfAudioPlayer.VIDEO_AUDIO_CHANNEL,
                                    0,
                                )
                            }
                            process == 1 -> {
                                val current = ui.video
                                if (current != null && current.slot == slot) {
                                    val picture = pictures.all()
                                        .firstOrNull { it.slot == slot }
                                    if (picture != null) {
                                        ui.video = current.copy(
                                            x = picture.effectiveX,
                                            y = picture.effectiveY,
                                            zoom = picture.effectiveZoomX,
                                            opacity = picture.effectiveOpacity,
                                            anchor = picture.anchor,
                                        )
                                    }
                                }
                            }
                            fileName != null && WolfVideo.isVideoFile(fileName) -> {
                                val picture = pictures.all()
                                    .firstOrNull { it.slot == slot }
                                // Same base name in a format Android can
                                // decode wins over a named AVI/MPG, and
                                // stands in when the named file is
                                // missing; the named file (an OGV plays
                                // through the runtime's Theora decoder)
                                // is tried before the remaining fallbacks.
                                val fallbacks = WolfVideo.fallbackNames(fileName)
                                val candidates = if (WolfVideo.prefersFallback(fileName)) {
                                    fallbacks.filter {
                                        WolfAudioFiles.extensionOf(it) in
                                            setOf("mp4", "webm")
                                    } + fileName + fallbacks
                                } else {
                                    listOf(fileName) + fallbacks
                                }.distinct()
                                var identity: String? = null
                                var loose: File? = null
                                var bytes: ByteArray? = null
                                for (candidate in candidates) {
                                    val resolved =
                                        pictures.resolvePath(source, candidate)
                                    // Videos may also sit outside Data/
                                    // (the editor allows
                                    // ../Folder/movie.mp4); probe loose
                                    // candidates inside the game root.
                                    val candidateLoose = resolved
                                        ?.let { File(stored.gameRoot, it) }
                                        ?.takeIf { it.isFile }
                                        ?: looseVideoFile(candidate)
                                    val candidateBytes =
                                        if (candidateLoose != null || resolved == null) {
                                            null
                                        } else {
                                            runCatching { source.read(resolved) }
                                                .getOrNull()
                                                ?.takeIf { it.isNotEmpty() }
                                        }
                                    if (candidateLoose != null || candidateBytes != null) {
                                        identity = resolved ?: candidate
                                        loose = candidateLoose
                                        bytes = candidateBytes
                                        if (candidate != fileName) {
                                            android.util.Log.i(
                                                "WolfRuntime",
                                                "video slot=$slot file=$fileName " +
                                                    "playing $candidate instead",
                                            )
                                        }
                                        break
                                    }
                                }
                                if (loose == null && bytes == null) {
                                    // Missing/unreadable video: stop whatever
                                    // this slot was playing instead of leaving
                                    // a stale player over the new picture.
                                    android.util.Log.w(
                                        "WolfRuntime",
                                        "video not found slot=$slot file=$fileName",
                                    )
                                    if (ui.video?.slot == slot) ui.video = null
                                    ui.videoAudioGeneration = -1L
                                    audio.stopChannel(
                                        WolfAudioPlayer.VIDEO_AUDIO_CHANNEL,
                                        0,
                                    )
                                    return
                                }
                                val generation = ++videoGeneration
                                ui.videoAudioGeneration = generation
                                audio.stopChannel(
                                    WolfAudioPlayer.VIDEO_AUDIO_CHANNEL,
                                    0,
                                )
                                ui.video = WolfVideoRequest(
                                    slot = slot,
                                    identity = identity ?: fileName,
                                    file = loose,
                                    bytes = bytes,
                                    loop = WolfVideo.isLooping(fileName),
                                    x = picture?.x ?: 0,
                                    y = picture?.y ?: 0,
                                    zoom = picture?.zoom ?: 100,
                                    opacity = picture?.opacity ?: 255,
                                    anchor = picture?.anchor ?: 0,
                                    generation = generation,
                                )
                            }
                            ui.video?.slot == slot -> {
                                ui.video = null
                                ui.videoAudioGeneration = -1L
                                audio.stopChannel(
                                    WolfAudioPlayer.VIDEO_AUDIO_CHANNEL,
                                    0,
                                )
                            }
                        }
                    }

                    /**
                     * Loose video file for names [WolfPictureState.resolvePath]
                     * cannot reach: root-relative paths and `../` escapes from
                     * Data/. The result must stay inside the game root.
                     */
                    fun looseVideoFile(fileName: String): File? {
                        val cleaned = fileName.replace('\\', '/').trim()
                        val relative = cleaned
                            .removePrefix("/")
                            .removePrefix("Data/")
                        val candidates = listOf(
                            relative,
                            relative.removePrefix("../"),
                            cleaned.removePrefix("../"),
                        ).distinct()
                        val root = runCatching { stored.gameRoot.canonicalFile }
                            .getOrNull() ?: return null
                        for (candidate in candidates) {
                            if (candidate.isBlank() || candidate.contains("..")) continue
                            val file = runCatching {
                                File(root, candidate).canonicalFile
                            }.getOrNull() ?: continue
                            if (file.isFile && file.path.startsWith(root.path + File.separator)) {
                                return file
                            }
                        }
                        return null
                    }

                    /** Keeps the video overlay in step with picture effects. */
                    fun syncVideoAfterEffect(command: EventCommand) {
                        val current = ui.video ?: return
                        val from = command.params.getOrNull(2) ?: return
                        val to = command.params.getOrNull(3) ?: from
                        if (current.slot !in minOf(from, to)..maxOf(from, to)) return
                        val options = command.params.getOrNull(0) ?: 0
                        val effectType = (options ushr 4) and 0xFF
                        val value = command.params.getOrNull(4) ?: 0
                        // Video controls: 18 speed percent (<=0 pauses),
                        // 19 seek to milliseconds, 20 volume percent.
                        when (effectType) {
                            18 -> ui.video = current.copy(
                                speedPercent = value,
                                controlRevision = current.controlRevision + 1,
                            )
                            19 -> ui.video = current.copy(
                                seekMs = value.toLong().coerceAtLeast(0L),
                                controlRevision = current.controlRevision + 1,
                            )
                            20 -> ui.video = current.copy(
                                volumePercent = value,
                                controlRevision = current.controlRevision + 1,
                            )
                            else -> {
                                val picture = pictures.all()
                                    .firstOrNull { it.slot == current.slot } ?: return
                                ui.video = current.copy(
                                    x = picture.effectiveX,
                                    y = picture.effectiveY,
                                    zoom = picture.effectiveZoomX,
                                    opacity = picture.effectiveOpacity,
                                    anchor = picture.anchor,
                                )
                            }
                        }
                    }

                    override fun onScreenEffect(command: EventCommand) {
                        // 151 tone, 160 transition select, 161 capture,
                        // 162 execute. Picture slots are untouched (title
                        // menus keep art through tone changes and fades).
                        val mask = if (command.commandType == 160) {
                            command.params.firstOrNull()?.let { resolveTransitionMaskById(it) }
                        } else {
                            null
                        }
                        screenEffects.apply(command, mask) {
                            lastPresentedFrame?.let { presented ->
                                WolfScreenEffectState.Snapshot(
                                    presented.rgba.copyOf(),
                                    presented.width,
                                    presented.height,
                                )
                            }
                        }
                        forceCompose = true
                    }

                    override fun onMove(command: EventCommand) {
                        val rawTarget = command.params.firstOrNull() ?: return
                        val route = command.route ?: return
                        val target = if (rawTarget >= 1_000_000) readNumberRef(rawTarget) else rawTarget
                        val wait = (route.routeOptionsRaw and WolfGameEngine.ROUTE_WAIT) != 0
                        val skip = (route.routeOptionsRaw and WolfGameEngine.ROUTE_SKIP_IMPOSSIBLE) != 0
                        val repeat = (route.routeOptionsRaw and WolfGameEngine.ROUTE_REPEAT) != 0
                        // The 201 header carries editor defaults (speed and
                        // frequency 3 in the sampled games), not per-route
                        // settings; speed/frequency steps change the actor.
                        when {
                            target == -2 -> engine.queueHeroRoute(
                                route.steps,
                                waitUntilDone = wait,
                                skipImpossible = skip || wait,
                                repeat = repeat,
                            )
                            target in -7..-3 -> engine.queueFollowerRoute(
                                -target - 3,
                                route.steps,
                                skipImpossible = skip || wait,
                                repeat = repeat,
                            )
                            target == -1 || target >= 0 -> {
                                val eventId = if (target == -1) engine.currentEventId else target
                                if (eventId != null) {
                                    engine.queueEventRoute(
                                        eventId,
                                        route.steps,
                                        skipImpossible = skip || wait,
                                        repeat = repeat,
                                    )
                                }
                            }
                            else -> android.util.Log.i(
                                "WolfRuntime",
                                "move route target=$target not implemented",
                            )
                        }
                        forceCompose = true
                    }

                    override fun onMoveFinished(): Boolean = engine.routesIdle()

                    /** 270 Party Graphics: member walk graphics and party flags. */
                    override fun onParty(command: EventCommand) {
                        val changed = party.apply(
                            command,
                            resolveMember = { ref -> readNumberRef(ref) },
                        ) { ref ->
                            when (ref) {
                                in 3_000_000..3_999_999 -> readStringRef(ref)
                                in 1_600_000..1_699_999 -> readStringRef(ref)
                                // A normal variable holds the string-variable
                                // index that names the graphic.
                                in 2_000_000..2_999_999 ->
                                    readStringRef(3_000_000 + readNumberRef(ref))
                                else -> readStringRef(ref)
                            }.takeIf { it.isNotBlank() }
                        }
                        val partyOptions = command.params.getOrNull(0) ?: 0
                        val partyOp = partyOptions and 0x0F
                        if (partyOp >= 5 ||
                            (partyOp == 4 && ((partyOptions ushr 4) and 0x0F) > 10)
                        ) {
                            logUnsupportedOnce(
                                "party params=${command.params.take(3)}",
                            )
                        }
                        if (party.isWarpToHero(command)) engine.warpFollowersToHero()
                        android.util.Log.i(
                            "WolfRuntime",
                            "party args=${command.params.take(3)} members=${party.members} changed=$changed",
                        )
                        if (changed) forceCompose = true
                    }

                    /** 240/241/242 Chip Management against the current map. */
                    override fun onChipChange(command: EventCommand) {
                        val changed = engine.applyChipChange(command) { raw ->
                            if (raw >= 1_000_000) readNumberRef(raw) else raw
                        }
                        android.util.Log.i(
                            "WolfRuntime",
                            "chip op=${command.commandType} args=${command.params.take(6)} changed=$changed",
                        )
                        if (changed) forceCompose = true
                    }

                    override fun onAutoInput(command: EventCommand) {
                        inputState.applyAutoInput(command)
                        android.util.Log.i(
                            "WolfRuntime",
                            "autoinput args=${command.params.take(4)} key=${inputState.autoKey}",
                        )
                    }

                    override fun onBanInput(banned: Boolean) {
                        // Legacy flag entry point; 126 normally arrives via
                        // onBanInputCommand with the full command.
                        if (banned) {
                            inputState.applyBan(
                                EventCommand(2, 126, intArrayOf(1), 0, emptyList(), null),
                            )
                        } else {
                            inputState.clear()
                        }
                        android.util.Log.i("WolfRuntime", "baninput banned=$banned")
                    }

                    override fun onBanInputCommand(command: EventCommand) {
                        inputState.applyBan(command)
                        android.util.Log.i(
                            "WolfRuntime",
                            "baninput args=${command.params.take(3)} banned=${inputState.bannedSnapshot()}",
                        )
                    }

                    override fun onReturnToTitle() {
                        android.util.Log.i("WolfRuntime", "return-to-title")
                        stopAllRunners()
                        saveLoadUi = null
                        machineVariables.clear()
                        machineVariables[WolfInterpreter.sysVarKey(115)] = 300
                        machineVariables[WolfInterpreter.sysVarKey(116)] = project.screenWidth
                        machineVariables[WolfInterpreter.sysVarKey(117)] = project.screenHeight
                        machineStrings.clear()
                        machineStrings[WolfInterpreter.sysVarKey(73)] =
                            source.folder ?: "BasicData"
                        machineCommonSelves.clear()
                        machineMapSelves.clear()
                        party.reset(project.startingHeroGraphic)
                        inputState.clear()
                        pictures.clear()
                        mapZoom.reset()
                        ui.video = null
                        database = null
                        map = initialMap
                        mapPath = initialPath
                        WolfSceneLoader.clearCache()
                        composeGeneration++
                        composeJob?.cancel()
                        composeJob = null
                        engine.replaceMap(
                            initialMap,
                            startTile?.first ?: 0,
                            startTile?.second ?: 0,
                            initialPath,
                        )
                        engine.setFacing(WolfGameEngine.Direction.DOWN)
                        lastAutosavePath = null
                        forceCompose = true
                    }

                    /**
                     * Pro restart: full boot from the first
                     * `-basic`/`-basic2` folder that exists, else
                     * `BasicData`. Saves stay. A folder whose basic
                     * data does not load leaves the game untouched.
                     */
                    private fun restartWithBasic(arguments: String) {
                        val folder = WolfBasicFolder.choose(
                            rawSource,
                            WolfBasicFolder.arguments(arguments),
                        )
                        val previous = source.folder
                        source.folder = folder
                        try {
                            val newProject = GameDat.parse(
                                source.read("Data/BasicData/Game.dat"),
                            )
                            val newStart = InitialMap.loadStart(source)
                            val newTilesets =
                                io.github.gdlbo.makerplay.wolfformat.TileSetData.parse(
                                    source.read("Data/BasicData/TileSetData.dat"),
                                )
                            project = newProject
                            initialPath = newStart.candidate.path
                            initialMap = newStart.candidate.map
                            tilesets = newTilesets
                            startTile = newStart.hero
                                ?: titleMenuStartTile(initialMap)
                            loadCommonEvents()
                            map = initialMap
                            mapPath = initialPath
                            engine = newEngine()
                        } catch (e: Exception) {
                            source.folder = previous
                            android.util.Log.w(
                                "WolfRuntime",
                                "pro-restart basic=${folder ?: "BasicData"} failed: ${e.message}",
                            )
                            return
                        }
                        audio.stopBgm()
                        screenEffects.reset()
                        onReturnToTitle()
                    }

                    override fun onEndGame() {
                        android.util.Log.i("WolfRuntime", "end-game")
                        stopAllRunners()
                        saveLoadUi = null
                        inputState.clear()
                        gameEnded = true
                        audio.stopBgm()
                        onEvent(RuntimeEvent.ExitRequested(stored.id))
                        forceCompose = true
                    }

                    override fun onMapEffect(command: EventCommand) {
                        // 280 MapShake: power/speed nibbles, mode above
                        // them selects the axis (2 stops both).
                        val options = command.params.getOrNull(0)
                        val duration = command.params.getOrNull(1)
                        if (options == null || duration == null ||
                            !engine.configureMapShake(options, duration)
                        ) {
                            logUnsupportedOnce(
                                "map effect params=${command.params.take(4)}",
                            )
                            return
                        }
                        forceCompose = true
                    }

                    override fun onScroll(command: EventCommand) {
                        // 281: [options, x, y]
                        val options = command.params.getOrNull(0) ?: return
                        val x = command.params.getOrNull(1) ?: 0
                        val y = command.params.getOrNull(2) ?: 0
                        val op = options and 0x0F
                        val pixelUnits = ((options ushr 8) and 0b10) != 0
                        val ts = project.tileSize
                        when (op) {
                            0 -> { // MoveScreen; speed controls animation rate, not distance.
                                val dx = if (pixelUnits) x else x * ts
                                val dy = if (pixelUnits) y else y * ts
                                engine.scrollBy(dx, dy)
                            }
                            1 -> engine.unlockScroll() // BackToHero
                            2 -> engine.setScrollLock(true) // LockScroll
                            3 -> engine.unlockScroll() // UnlockScroll
                            4 -> engine.lockScrollX()
                            5 -> engine.lockScrollY()
                            else -> logUnsupportedOnce(
                                "scroll params=${command.params.take(4)}",
                            )
                        }
                        forceCompose = true
                    }

                    override fun onEffect(command: EventCommand) {
                        val options = command.params.getOrNull(0) ?: return
                        val targetKind = options and 0x0F
                        // Effect type is a full byte above the target nibble.
                        val effectType = (options ushr 4) and 0xFF
                        when {
                            // Map zoom: [2, frames, 0, 0, centerX, centerY,
                            // zoomPercent]. Scales the map/entity layers
                            // around the centre over `frames` logical frames
                            // (0 = immediate); pictures and the message box
                            // stay unzoomed. Zoom below 100% expands the
                            // culling viewport in both compositors.
                            options == 2 && command.params.size >= 7 -> {
                                mapZoom.configure(
                                    centerX = command.params[4],
                                    centerY = command.params[5],
                                    zoomPercent = command.params[6],
                                    frames = command.params[1],
                                )
                                android.util.Log.i(
                                    "WolfRuntime",
                                    "map zoom center=${command.params[4]},${command.params[5]} " +
                                        "zoom=${command.params[6]}% frames=${command.params[1]}",
                                )
                            }
                            targetKind == 0 -> {
                                // Types without a compositor model yet
                                // (anything above 28) leave the picture
                                // as drawn; say so in the log.
                                if (effectType !in 0..28) {
                                    logUnsupportedOnce(
                                        "picture effect type=$effectType " +
                                            "params=${command.params.take(7)}",
                                    )
                                }
                                pictures.applyEffect(command)
                                syncVideoAfterEffect(command)
                            }
                            targetKind == 2 && effectType == 1 ->
                                engine.startMapShakeAmplitude(
                                    dx = command.params.getOrNull(4) ?: 0,
                                    dy = command.params.getOrNull(5) ?: 0,
                                    durationFrames = command.params.getOrNull(1) ?: 0,
                                )
                            // Character form: [options, duration, target,
                            // range, v1, v2, v3]. Type 7 shifts by pixels
                            // (velocity scripts re-issue it every frame),
                            // 4 sets opacity, 1 shakes, 0 flashes, and
                            // 2/3 plus 5/6 and 8-19 are value settings
                            // the engine applies to the actor.
                            targetKind == 1 -> {
                                val target = command.params.getOrNull(2) ?: 0
                                val duration = command.params.getOrNull(1) ?: 0
                                val v1 = command.params.getOrNull(4) ?: 0
                                val v2 = command.params.getOrNull(5) ?: 0
                                when (effectType) {
                                    0 -> engine.flashCharacter(
                                        target, duration,
                                        Triple(v1, command.params.getOrNull(5) ?: 0,
                                            command.params.getOrNull(6) ?: 0),
                                    )
                                    1 -> engine.shakeCharacter(target, duration, v1, v2)
                                    2, 3, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19 ->
                                        engine.setCharacterToggle(
                                            target, effectType, v1,
                                            Triple(v1, v2, command.params.getOrNull(6) ?: 0),
                                            duration,
                                        )
                                    4 -> engine.setCharacterOpacity(target, v1)
                                    7 -> engine.shiftCharacter(target, v1, v2)
                                    else -> logUnsupportedOnce(
                                        "character effect type=$effectType " +
                                            "params=${command.params.take(7)}",
                                    )
                                }
                            }
                            else -> logUnsupportedOnce(
                                "effect target=$targetKind type=$effectType " +
                                    "params=${command.params.take(7)}",
                            )
                        }
                        forceCompose = true
                    }

                    override fun onSound(command: EventCommand) {
                        // Loose files play directly through MediaPlayer
                        // (Ogg/Vorbis, Ogg/Opus, MP3, WAV, AAC, FLAC);
                        // archive entries are read through the data
                        // source. Formats MediaPlayer cannot decode —
                        // MIDI, AIFF, an OGV's audio track, and WMA
                        // (renamed content only; real WMA has no decoder)
                        // — are decoded to WAV by the Rust decoders first.
                        fun mediaBytes(path: String): ByteArray? {
                            val bytes = runCatching { source.read(path) }.getOrNull()
                                ?: return null
                            return if (needsRustDecode(path)) {
                                WolfArchiveNative.decodeAudioWav(
                                    bytes,
                                    WolfAudioFiles.extensionOf(path),
                                )
                            } else {
                                bytes
                            }
                        }
                        fun playRequest(request: WolfSoundRequest, path: String) {
                            val preloaded = soundPreloadCache.get(request.dataPath)
                            if (preloaded != null) {
                                audio.playBytes(request, path, preloaded)
                                return
                            }
                            val file = File(stored.gameRoot, path)
                            if (file.isFile && !needsRustDecode(path)) {
                                audio.play(request, file)
                            } else {
                                val bytes = mediaBytes(path)
                                if (bytes != null) {
                                    audio.playBytes(request, path, bytes)
                                } else {
                                    android.util.Log.w(
                                        "WolfRuntime",
                                        if (WolfAudioFiles.extensionOf(path) in
                                            setOf("wma", "asf")
                                        ) {
                                            "WMA sound is not supported " +
                                                "(no decoder) and no same-name " +
                                                "file in another format: $path"
                                        } else {
                                            "sound file missing or undecodable: $path"
                                        },
                                    )
                                }
                            }
                        }
                        // All opcode-140 forms resolve through
                        // WolfSoundCommand, as in the Rust runtime:
                        // database entry, variable-named entry, and
                        // filename (empty stops the channel). Filename
                        // and stop forms need no database.
                        val options = command.params.getOrNull(0) ?: 0
                        val sourceType = (options ushr 24) and 0xFF
                        val resolved = WolfSoundCommand.resolve(
                            command,
                            if (sourceType == 2 || WolfSoundCommand.isStop(command)) {
                                null
                            } else {
                                ensureDatabase()
                            },
                            readNumber = { raw -> readNumberRef(raw) },
                            expandFilename = { name -> expandText(name) },
                        )
                        val request = resolved.getOrNull()
                        if (request == null) {
                            android.util.Log.w(
                                "WolfRuntime",
                                "sound unsupported: ${resolved.exceptionOrNull()?.message} " +
                                    "params=${command.params.toList()} " +
                                    "strings=${command.strings}",
                            )
                            return
                        }
                        if (request.isFreeMemory) {
                            // Releasing every preloaded entry never
                            // stops a voice.
                            soundPreloadCache.clear()
                        } else if (request.isRelease) {
                            soundPreloadCache.remove(request.dataPath)
                        } else if (request.isStop && !request.isPreload) {
                            audio.stopChannel(request.channel, request.fadeFrames)
                        } else if (request.isStop) {
                            // Preload of a stop-form operand names no resource.
                        } else {
                            val dir = request.dataPath.substringBeforeLast('/', "")
                            val name = request.dataPath.substringAfterLast('/')
                            val path = resolveMedia(source, dir, name)
                                ?: request.dataPath
                            if (request.isPreload) {
                                val bytes = mediaBytes(path)
                                if (bytes != null) {
                                    soundPreloadCache.put(request.dataPath, bytes)
                                } else {
                                    android.util.Log.w(
                                        "WolfRuntime",
                                        "sound preload missing or undecodable: $path",
                                    )
                                }
                                return
                            }
                            android.util.Log.d(
                                "WolfRuntime",
                                "sound channel=${request.channel} " +
                                    "resource=${request.resourceId} file=$path " +
                                    "volume=${request.volumePercent} " +
                                    "frequency=${request.frequencyPercent} " +
                                    "fade=${request.fadeFrames} " +
                                    "delay=${request.delayFrames} " +
                                    "start=${request.startMs}",
                            )
                            playRequest(request, path)
                        }
                    }

                    override fun onUnsupportedSubform(what: String) {
                        android.util.Log.w("WolfRuntime", "unsupported $what")
                    }

                    /**
                     * Opcodes with no owning branch fall here. Reporting them is
                     * mandatory: an unlogged skip is indistinguishable from
                     * correct behavior, so silently dropping one would hide real
                     * incompatibility behind a working-looking screen.
                     */
                    override fun onUnhandled(command: EventCommand) {
                        unhandled.merge(command.commandType, 1, Int::plus)
                        android.util.Log.w(
                            "WolfRuntime",
                            "unhandled opcode=${command.commandType} params=${command.params.size} " +
                                "strings=${command.strings.size}",
                        )
                    }
                }

                val tickMillis = 1000L / project.fps.coerceAtLeast(1)

                /**
                 * Applies a cheat operation against live WOLF state.
                 *
                 * Only the operations that map onto real WOLF concepts are
                 * implemented; the rest are no-ops here rather than silently
                 * pretending to work. Gold/actor stats are RPG-Maker concepts
                 * that this engine expresses through its own database and
                 * variables, so they are left to SetVariable.
                 */
                fun applyCheat(operation: CheatOperation, session: WolfNativeSession) {
                    when (operation) {
                        is CheatOperation.Teleport -> {
                            val target = resolveMapPathForId(operation.mapId)
                            val bytes = target?.let { runCatching { source.read(it) }.getOrNull() }
                            if (target == null || bytes == null) {
                                android.util.Log.w(
                                    "WolfRuntime",
                                    "cheat teleport: no map for id=${operation.mapId}",
                                )
                                return
                            }
                            val nextMap = MapFile.parse(bytes)
                            map = nextMap
                            mapPath = target
                            pictures.clear()
                            WolfSceneLoader.clearCache()
                            composeGeneration++
                            composeJob?.cancel()
                            composeJob = null
                            engine.replaceMap(nextMap, operation.x, operation.y, target)
                            forceCompose = true
                            android.util.Log.i(
                                "WolfRuntime",
                                "cheat teleport -> $target pos=${operation.x},${operation.y}",
                            )
                        }
                        is CheatOperation.SetVariable -> {
                            val id = operation.id
                            val numeric = operation.value.toIntOrNull()
                            if (numeric != null) {
                                machineVariables[id] = numeric
                                interpreter?.variables?.put(id, numeric)
                            } else {
                                machineStrings[id] = operation.value
                                interpreter?.strings?.put(id, operation.value)
                            }
                        }
                        is CheatOperation.SetFlags -> {
                            // noClip is the flag with a direct WOLF meaning: it
                            // lets the hero cross blocked cells, which is what
                            // makes an unreachable map explorable.
                            engine.noClip = operation.noClip
                        }
                        is CheatOperation.SavePosition -> {
                            saveManager.save(
                                "cheat-slot-${operation.slot}",
                                snapshotGameState(),
                            )
                        }
                        is CheatOperation.RecallPosition -> {
                            val state = runCatching {
                                saveManager.load("cheat-slot-${operation.slot}")
                            }.getOrNull()
                            val bytes = state?.let { runCatching { source.read(it.mapPath) }.getOrNull() }
                            if (state != null && bytes != null) {
                                val restored = MapFile.parse(bytes)
                                map = restored
                                mapPath = state.mapPath
                                pictures.clear()
                                WolfSceneLoader.clearCache()
                                composeGeneration++
                                composeJob?.cancel()
                                composeJob = null
                                engine.replaceMap(restored, state.tileX, state.tileY, mapPath)
                                restoreCoreState(state)
                                forceCompose = true
                            }
                        }
                        CheatOperation.RefreshCatalog -> Unit
                        else -> Unit
                    }
                }
                var lastFrameKey: Any? = null
                var autotileMapPath: String? = null
                var mapHasAutotile: Boolean = false
                var lastUiKey: Any? = null
                // Window geometry snapshot, taken when a message/choice
                // window opens: parallel basic-system events rewrite
                // Sys1-4 in that same frame, so reading them at draw
                // time moves the window to the reset position.
                var windowLayoutKey: Any? = null
                var windowLayout = WolfSceneLoader.WindowLayout()
                var lastMapKey: Any? = null
                var lastPictureVersion = -1L
                var lastFrame: WolfSceneLoader.StaticFrame? = null
                var lastComposeAtMs = 0L
                var loopSerial = 0
                // Publish a catalog so the cheat surface shows real state instead
                // of an empty panel. WOLF has no gold/actors, so this reports the
                // map the hero is actually on plus the live variables.
                onCheatCatalogChanged(
                    CheatCatalog(
                        mapId = currentMapId(mapPath),
                        mapX = engine.position().tileX,
                        mapY = engine.position().tileY,
                        variables = (interpreter?.variables ?: machineVariables).entries
                            .sortedBy { it.key }
                            .take(MAX_CATALOG_ENTRIES)
                            .map { (key, value) ->
                                CheatCatalogEntry(id = key, name = "v$key", value = value.toString())
                            },
                    ),
                )
                routeSoundHandler = { entry ->
                    hostCallbacks.onSound(
                        EventCommand(
                            paramCount = 2,
                            commandType = 140,
                            params = intArrayOf((2 shl 4) or (entry shl 8)),
                            branchDepth = 0,
                            strings = emptyList(),
                            route = null,
                        ),
                    )
                }
                fun newInterpreter(parallel: Boolean = false): WolfInterpreter =
                    WolfInterpreter(
                        hostCallbacks, commonEvents, commonEventsByName,
                        sharedVariables = machineVariables,
                        sharedStrings = machineStrings,
                        fps = project.fps,
                        randomSeed = machineRandomState,
                        commonEventDefinitions = commonEventsList,
                        parallelContext = parallel,
                        commonSelfStore = machineCommonSelves,
                    ).apply { wolf3 = project.v3 }

                while (isActive) {
                    val loopStarted = android.os.SystemClock.elapsedRealtime()
                    loopSerial++
                    // Apply a pending cheat operation. The WOLF backend accepted
                    // these parameters and ignored them entirely, so the cheat
                    // menu did nothing for WOLF games. Teleport is the one that
                    // matters most here: it is the only way to reach a specific
                    // map without walking there.
                    cheatCommand?.let { pending ->
                        runCatching { applyCheat(pending.operation, stored) }
                            .onFailure {
                                android.util.Log.w(
                                    "WolfRuntime",
                                    "cheat ${pending.operation::class.simpleName} failed: ${it.message}",
                                )
                            }
                        onCheatCommandConsumed(pending.sequence)
                    }
                    if (gameEnded) {
                        // 175 End Game: session is over, host was notified.
                        delay(tickMillis.milliseconds)
                        continue
                    }
                    // 220 selection pauses the event until a slot is chosen.
                    val saveUi = saveLoadUi
                    if (saveUi != null) {
                        val key = when {
                            confirmEdges() -> WolfInputState.KEY_CONFIRM
                            inputState.autoKey != 0 -> inputState.autoKey
                            else -> latchedWolfKey.get()
                        }
                        if (key != 0) {
                            latchedWolfKey.set(0)
                            latchedWolfKeyTtl.set(0)
                            when (val result = saveUi.onKey(key)) {
                                is WolfSaveLoadUi.Result.Confirmed -> {
                                    saveLoadUi = null
                                    ui.message = null
                                    if (result.action == WolfSaveLoadUi.Action.SAVE) {
                                        hostCallbacks.onSave(result.slot)
                                    } else {
                                        hostCallbacks.onLoad(result.slot)
                                    }
                                }
                                WolfSaveLoadUi.Result.Cancelled -> {
                                    saveLoadUi = null
                                    ui.message = null
                                }
                                WolfSaveLoadUi.Result.None -> {
                                    ui.message = saveUi.lines().joinToString("\n")
                                }
                            }
                            forceCompose = true
                        }
                    }
                    val uiOpen = saveLoadUi != null
                    val active = interpreter
                    // Engine-maintained system variables scripts gate
                    // on: Sys13 is 1 while a foreground event runs,
                    // Sys35 while the hero moves between tiles.
                    // Sys0/Sys12 are set by the message path.
                    machineVariables[WolfInterpreter.sysVarKey(13)] =
                        if (active != null && !active.finished) 1 else 0
                    machineVariables[WolfInterpreter.sysVarKey(35)] =
                        if (engine.heroMoving) 1 else 0
                    // Sys20 is the choice cursor's current row, -1
                    // while no choice window is up.
                    machineVariables[WolfInterpreter.sysVarKey(20)] =
                        if (active?.currentBlocking() is WolfInterpreter.Blocking.Choices) {
                            choiceIndex
                        } else {
                            -1
                        }
                    // Sys29 is the play time in seconds; the save
                    // screen reads it back out of the save file.
                    machineVariables[WolfInterpreter.sysVarKey(29)] =
                        playSecondsBase + ((engine.tickCount - playStartTick) /
                            project.fps.coerceAtLeast(1)).toInt()
                    if (!uiOpen && active != null && !active.finished) {
                        // Advance routes before interpreter MoveWait polls idle state.
                        engine.advanceRouteAndEffects()
                        // Typewriter: a new message (or choice message)
                        // restarts reveal at the Sys9/10 snapshot taken
                        // when its window opened.
                        val typewriterText =
                            (active.currentBlocking() as? WolfInterpreter.Blocking.Message)
                                ?.text ?: active.choiceMessage
                        if (typewriterText != typewriter?.text) {
                            typewriter = typewriterText?.let { text ->
                                WolfRichText.MessageTypewriter(
                                    text,
                                    speed = windowLayout.messageSpeed,
                                    firstWaitFrames = windowLayout.messageWait,
                                    fps = project.fps,
                                )
                            }
                        }
                        typewriter?.tick()
                        // \^ messages close themselves once fully shown.
                        if (active.currentBlocking() is WolfInterpreter.Blocking.Message &&
                            typewriter?.autoClose == true
                        ) {
                            ui.message = null
                            active.advance()
                        }
                        when (val blocking = active.currentBlocking()) {
                            is WolfInterpreter.Blocking.Message -> {
                                // Only confirm/cancel/pointer dismiss a
                                // message; directions and menu keys do not.
                                val key = latchedWolfKey.get()
                                val dismissKey = key == WolfInputState.KEY_CONFIRM ||
                                    key == WolfInputState.KEY_CANCEL ||
                                    key == WolfInputState.POINTER_KEY
                                val autoDismiss = inputState.autoKey == WolfInputState.KEY_CONFIRM ||
                                    inputState.autoKey == WolfInputState.KEY_CANCEL ||
                                    inputState.autoKey == WolfInputState.POINTER_KEY
                                if ((confirmEdges() && !inputState.isBanned(WolfInputState.KEY_CONFIRM)) ||
                                    (dismissKey && !inputState.isBanned(key)) || autoDismiss
                                ) {
                                    latchedWolfKey.set(0)
                                    latchedWolfKeyTtl.set(0)
                                    // While the typewriter is still
                                    // running (or paused at \!), a press
                                    // completes/resumes the text instead
                                    // of closing the window unread.
                                    if (typewriter?.complete() != true) {
                                        ui.message = null
                                        active.advance()
                                    }
                                    forceCompose = true
                                } else if (key != 0 && key != WolfInputState.KEY_SHIFT) {
                                    latchedWolfKey.set(0)
                                    latchedWolfKeyTtl.set(0)
                                }
                            }
                            is WolfInterpreter.Blocking.Choices -> {
                                // Drop only confirms that arrived in the same
                                // instant the menu opened (stale New Game key).
                                val openedAgo = android.os.SystemClock.elapsedRealtime() - choicesOpenedAtMs
                                val stale = openedAgo < 50L
                                var confirmedThisTick = false
                                // Choice SE: Sys17 decide, Sys18 move,
                                // Sys19 cancel (SE entries, defaults
                                // 0/1/2 as the basic system sets).
                                fun choiceSe(sys: Int, defaultEntry: Int) {
                                    val entry = machineVariables[
                                        WolfInterpreter.sysVarKey(sys)
                                    ] ?: defaultEntry
                                    if (entry < 0) return
                                    hostCallbacks.onSound(
                                        EventCommand(
                                            paramCount = 2,
                                            commandType = 140,
                                            params = intArrayOf((2 shl 4) or (entry shl 8)),
                                            branchDepth = 0,
                                            strings = emptyList(),
                                            route = null,
                                        ),
                                    )
                                }
                                fun confirmChoice() {
                                    if (stale || confirmedThisTick) return
                                    if (active.currentBlocking() !is WolfInterpreter.Blocking.Choices) return
                                    confirmedThisTick = true
                                    android.util.Log.i(
                                        "WolfRuntime",
                                        "choices confirm idx=$choiceIndex opts=${blocking.options.size}",
                                    )
                                    choiceSe(17, 0)
                                    active.choose(choiceIndex)
                                    choiceIndex = 0
                                    choiceArmed = false
                                }
                                if (confirmEdges() &&
                                    !inputState.isBanned(WolfInputState.KEY_CONFIRM)
                                ) {
                                    confirmChoice()
                                }
                                val rawKey = latchedWolfKey.get()
                                val key = when {
                                    inputState.autoKey != 0 -> inputState.autoKey
                                    inputState.isBanned(rawKey) -> 0
                                    else -> rawKey
                                }
                                fun clearLatch() {
                                    latchedWolfKey.set(0)
                                    latchedWolfKeyTtl.set(0)
                                }
                                when (key) {
                                    WolfInputState.KEY_UP -> {
                                        clearLatch()
                                        if (blocking.options.isNotEmpty()) {
                                            choiceIndex = (choiceIndex - 1 +
                                                blocking.options.size) % blocking.options.size
                                            choiceSe(18, 1)
                                        }
                                        forceCompose = true
                                    }
                                    WolfInputState.KEY_DOWN -> {
                                        clearLatch()
                                        if (blocking.options.isNotEmpty()) {
                                            choiceIndex = (choiceIndex + 1) % blocking.options.size
                                            choiceSe(18, 1)
                                        }
                                        forceCompose = true
                                    }
                                    WolfInputState.KEY_LEFT -> {
                                        clearLatch()
                                        if (active.chooseExtraCase(left = true)) {
                                            choiceIndex = 0
                                            choiceArmed = false
                                            ui.choices = emptyList()
                                        } else if (blocking.options.isNotEmpty()) {
                                            choiceIndex = (choiceIndex - 1 +
                                                blocking.options.size) % blocking.options.size
                                            choiceSe(18, 1)
                                        }
                                        forceCompose = true
                                    }
                                    WolfInputState.KEY_RIGHT -> {
                                        clearLatch()
                                        if (active.chooseExtraCase(left = false)) {
                                            choiceIndex = 0
                                            choiceArmed = false
                                            ui.choices = emptyList()
                                        } else if (blocking.options.isNotEmpty()) {
                                            choiceIndex = (choiceIndex + 1) % blocking.options.size
                                            choiceSe(18, 1)
                                        }
                                        forceCompose = true
                                    }
                                    WolfInputState.KEY_CONFIRM, WolfInputState.POINTER_KEY -> {
                                        clearLatch()
                                        confirmChoice()
                                    }
                                    WolfInputState.KEY_CANCEL -> {
                                        clearLatch()
                                        if (active.cancelChoice()) {
                                            choiceSe(19, 2)
                                            choiceIndex = 0
                                            choiceArmed = false
                                            ui.choices = emptyList()
                                            forceCompose = true
                                        }
                                    }
                                    else -> {
                                        if (rawKey != 0) clearLatch()
                                    }
                                }
                                // Holding a direction repeats after the
                                // Sys15 delay, then every Sys16 frames.
                                if (active.currentBlocking()
                                    is WolfInterpreter.Blocking.Choices &&
                                    blocking.options.isNotEmpty()
                                ) {
                                    val held = currentWolfKey.get().takeIf {
                                        it in intArrayOf(
                                            WolfInputState.KEY_UP,
                                            WolfInputState.KEY_DOWN,
                                            WolfInputState.KEY_LEFT,
                                            WolfInputState.KEY_RIGHT,
                                        ) && !inputState.isBanned(it)
                                    } ?: 0
                                    val delta = choiceHoldRepeat.tick(
                                        heldKey = held,
                                        pressedThisTick = key == held && held != 0,
                                        delayFrames = readNumberRef(9_000_015),
                                        intervalFrames = readNumberRef(9_000_016),
                                    )
                                    if (delta != 0) {
                                        choiceIndex = (choiceIndex + delta +
                                            blocking.options.size) %
                                            blocking.options.size
                                        forceCompose = true
                                    }
                                } else {
                                    choiceHoldRepeat.reset()
                                }
                            }
                            else -> choiceHoldRepeat.reset()
                        }
                        engine.currentEventId = activeEventId
                        active.tick()
                        // Before parallel events tick and reset Sys1-4.
                        run {
                            val blocking = active.currentBlocking()
                            val key = when (blocking) {
                                is WolfInterpreter.Blocking.Message -> "m:" + blocking.text
                                is WolfInterpreter.Blocking.Choices ->
                                    "c:" + blocking.options.joinToString("\u0001")
                                else -> null
                            }
                            if (key != windowLayoutKey) {
                                windowLayoutKey = key
                                if (key != null) {
                                    windowLayout = WolfSceneLoader.WindowLayout(
                                        messageX = readNumberRef(9_000_001),
                                        messageY = readNumberRef(9_000_002),
                                        choiceX = readNumberRef(9_000_003),
                                        choiceY = readNumberRef(9_000_004),
                                        fontSize = readNumberRef(9_000_008),
                                        // Sys14 defaults on; only an
                                        // explicit 0 hides the frame.
                                        choiceWindow = if (machineVariables.containsKey(WolfInterpreter.sysVarKey(14))) {
                                            readNumberRef(9_000_014)
                                        } else {
                                            1
                                        },
                                        choiceCursorMode = readNumberRef(9_000_022),
                                        choiceMarginX = readNumberRef(9_000_026),
                                        choiceMarginY = readNumberRef(9_000_027),
                                        messageSpeed = readNumberRef(9_000_009),
                                        messageWait = readNumberRef(9_000_010),
                                    )
                                    val snapshotText =
                                        (blocking as? WolfInterpreter.Blocking.Message)
                                            ?.text ?: active.choiceMessage
                                    if (snapshotText != typewriter?.text) {
                                        typewriter = snapshotText?.let { text ->
                                            WolfRichText.MessageTypewriter(
                                                text,
                                                speed = windowLayout.messageSpeed,
                                                firstWaitFrames = windowLayout.messageWait,
                                                fps = project.fps,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        machineRandomState = active.randomState
                        if (active.finished && active.currentBlocking() == null) {
                            if (machineVariables !== active.variables) {
                                machineVariables.clear(); machineVariables.putAll(active.variables)
                            }
                            if (machineStrings !== active.strings) {
                                machineStrings.clear(); machineStrings.putAll(active.strings)
                            }
                            activeEventId?.let { storeMapSelves(it) }
                            interpreter = null
                            activeTrigger = null
                            activeEventId = null
                        }
                    } else if (!uiOpen) {
                        if (latchedWolfKeyTtl.decrementAndGet() <= 0) {
                            latchedWolfKeyTtl.set(0)
                            latchedWolfKey.set(0)
                        }
                        engine.pendingTransfer?.let { (mapId, pos) ->
                            val target = resolveMapPathForId(mapId)
                            if (target == null) {
                                engine.clearPendingTransfer()
                                pictures.clear()
                                ui.video = null
                                forceCompose = true
                                return@let
                            }
                            val bytes = runCatching { source.read(target) }.getOrNull()
                            if (bytes != null) {
                                val nextMap = MapFile.parse(bytes)
                                map = nextMap
                                mapPath = target
                                pictures.clear()
                                stopNonPicture = false
                                frozenBaseFrame = null
                                pendingMapEventCalls.clear()
                                WolfSceneLoader.clearCache()
                                composeGeneration++
                                composeJob?.cancel()
                                composeJob = null
                                forceCompose = true
                                engine.replaceMap(nextMap, pos.first, pos.second, target)
                            } else {
                                engine.clearPendingTransfer()
                            }
                        }
                        val heldDirs = keyDirections.get().toMutableSet()
                        val hold = keyDirectionHoldTtl.get().toMutableMap()
                        if (hold.isNotEmpty()) {
                            val iter = hold.entries.iterator()
                            while (iter.hasNext()) {
                                val (dir, ttl) = iter.next()
                                if (ttl <= 1) {
                                    iter.remove()
                                    heldDirs.remove(dir)
                                } else {
                                    hold[dir] = ttl - 1
                                    heldDirs.add(dir)
                                }
                            }
                            keyDirections.set(heldDirs)
                            keyDirectionHoldTtl.set(hold)
                        }
                        val autoDir = when (inputState.autoKey) {
                            WolfInputState.KEY_UP -> WolfGameEngine.Direction.UP
                            WolfInputState.KEY_DOWN -> WolfGameEngine.Direction.DOWN
                            WolfInputState.KEY_LEFT -> WolfGameEngine.Direction.LEFT
                            WolfInputState.KEY_RIGHT -> WolfGameEngine.Direction.RIGHT
                            else -> null
                        }
                        val bannedDirs = buildSet {
                            if (inputState.isBanned(WolfInputState.KEY_UP)) add(WolfGameEngine.Direction.UP)
                            if (inputState.isBanned(WolfInputState.KEY_DOWN)) add(WolfGameEngine.Direction.DOWN)
                            if (inputState.isBanned(WolfInputState.KEY_LEFT)) add(WolfGameEngine.Direction.LEFT)
                            if (inputState.isBanned(WolfInputState.KEY_RIGHT)) add(WolfGameEngine.Direction.RIGHT)
                        }
                        val confirmForMap = ((currentConfirm.get() ||
                            pendingConfirmEdges.get() > 0) &&
                            !inputState.isBanned(WolfInputState.KEY_CONFIRM)) ||
                            inputState.autoKey == WolfInputState.KEY_CONFIRM
                        engine.setInput(
                            (currentDirections.get() + heldDirs - bannedDirs) +
                                listOfNotNull(autoDir),
                            confirmForMap,
                        )
                        engine.tick()
                        if (confirmForMap && pendingConfirmEdges.get() > 0) {
                            // Consume one latched edge used for map confirm.
                            pendingConfirmEdges.updateAndGet { n -> if (n > 0) n - 1 else 0 }
                        }
                        if (interpreter?.finished != false &&
                            reservedCommonEvents.isNotEmpty()
                        ) {
                            val reserved = reservedCommonEvents.removeFirst()
                            val runner = newInterpreter()
                            if (runner.startReservedCommonEvent(reserved)) {
                                interpreter = runner
                                activeTrigger = WolfGameEngine.Trigger.AUTORUN
                                activeEventId = null
                            }
                        }
                        if (interpreter?.finished != false &&
                            pendingMapEventCalls.isNotEmpty()
                        ) {
                            val eventId = pendingMapEventCalls.removeFirst()
                            val event = map.events.firstOrNull { it.eventId == eventId }
                            val page = event?.let { engine.activePage(it) }
                            if (event != null && page != null) {
                                installMapSelves(eventId)
                                val runner = newInterpreter()
                                runner.start(page.commands)
                                interpreter = runner
                                activeTrigger = WolfGameEngine.Trigger.AUTORUN
                                activeEventId = eventId
                                engine.currentEventId = eventId
                            }
                        }
                        // Auto-start common events (run condition 1) fire
                        // once per activation, re-arming when the condition
                        // goes false again.
                        if (interpreter?.finished != false) {
                            for (ce in commonEventsList) {
                                if (ce.runCondition != 1) continue
                                if (!commonEventConditionMet(ce)) {
                                    firedAutoCommonEvents.remove(ce.id)
                                    continue
                                }
                                if (ce.id in firedAutoCommonEvents) continue
                                firedAutoCommonEvents.add(ce.id)
                                val runner = newInterpreter()
                                runner.startCommonEvent(ce.id)
                                interpreter = runner
                                activeTrigger = WolfGameEngine.Trigger.AUTORUN
                                activeEventId = null
                                break
                            }
                        }
                        val fired = engine.drainFiredTriggers()
                        for (trigger in fired) {
                            if (trigger.trigger == WolfGameEngine.Trigger.PARALLEL) continue
                            if (interpreter?.finished == false) break
                            if (trigger.trigger == WolfGameEngine.Trigger.AUTORUN) {
                                engine.markAutorunStarted(trigger.eventId)
                            }
                            installMapSelves(trigger.eventId)
                            val runner = newInterpreter()
                            runner.start(trigger.page.commands)
                            interpreter = runner
                            activeTrigger = trigger.trigger
                            activeEventId = trigger.eventId
                        }
                    }

                    // Parallel events keep running during messages/choices:
                    // Force Close Message (105) and force-exit choice cases
                    // are issued from them. Wait must expire in wall time and
                    // KeyWait/MoveWait must not lose latches, so those pause.
                    val mainBlocking = interpreter?.currentBlocking()
                    val pauseParallel = saveLoadUi != null || gameEnded ||
                        mainBlocking is WolfInterpreter.Blocking.StringInput ||
                        mainBlocking is WolfInterpreter.Blocking.Wait ||
                        mainBlocking is WolfInterpreter.Blocking.KeyWait ||
                        mainBlocking is WolfInterpreter.Blocking.MoveWait
                    if (!pauseParallel) {
                        // Parallel common event execution
                        for (ce in commonEventsList) {
                            if (ce.runCondition == 2 || ce.runCondition == 3) {
                                val activeCe = ce.runCondition == 3 ||
                                    commonEventConditionMet(ce)
                                if (activeCe) {
                                    var runner = parallelCommonInterpreters[ce.id]
                                    if (runner == null || (runner.finished && runner.currentBlocking() == null)) {
                                        runner = newInterpreter(parallel = true)
                                        runner.startCommonEvent(ce.id)
                                        parallelCommonInterpreters[ce.id] = runner
                                    }
                                    engine.currentEventId = null
                                    runner.tick(WolfInterpreter.MAX_PARALLEL_COMMANDS_PER_TICK)
                                    machineRandomState = runner.randomState
                                    reservedCommonEvents.addAll(
                                        runner.takeReservedCommonEvents(),
                                    )
                                } else {
                                    parallelCommonInterpreters.remove(ce.id)
                                }
                            }
                        }

                        // Parallel map event execution
                        for (event in map.events) {
                            val page = engine.activePage(event) ?: continue
                            if (page.triggerCondition == 2) {
                                var runner = parallelMapInterpreters[event.eventId]
                                if (runner == null || (runner.finished && runner.currentBlocking() == null)) {
                                    runner = newInterpreter(parallel = true)
                                    runner.start(page.commands)
                                    parallelMapInterpreters[event.eventId] = runner
                                }
                                engine.currentEventId = event.eventId
                                // The foreground event's live selves share
                                // the machine banks; park them around the
                                // parallel tick.
                                val parkedNumbers = HashMap(
                                    machineVariables.filterKeys {
                                        it in -1_000_099..-1_000_000
                                    },
                                )
                                val parkedStrings = HashMap(
                                    machineStrings.filterKeys {
                                        it in -1_000_099..-1_000_000 ||
                                            it in 1_600_000..1_699_999
                                    },
                                )
                                installMapSelves(event.eventId)
                                runner.tick(WolfInterpreter.MAX_PARALLEL_COMMANDS_PER_TICK)
                                storeMapSelves(event.eventId)
                                clearLiveSelves()
                                machineVariables.putAll(parkedNumbers)
                                machineStrings.putAll(parkedStrings)
                                machineRandomState = runner.randomState
                                reservedCommonEvents.addAll(
                                    runner.takeReservedCommonEvents(),
                                )
                            } else {
                                parallelMapInterpreters.remove(event.eventId)
                            }
                        }
                    }
                    // Name entry (122): whichever runner blocked on it
                    // gets the dialog; submitting resumes that runner.
                    val inputRunner = sequenceOf(interpreter)
                        .plus(parallelCommonInterpreters.values)
                        .plus(parallelMapInterpreters.values)
                        .firstOrNull {
                            it?.currentBlocking() is
                                WolfInterpreter.Blocking.StringInput
                        }
                    val inputBlocking = inputRunner?.currentBlocking()
                        as? WolfInterpreter.Blocking.StringInput
                    if (inputRunner != null && inputBlocking != null) {
                        if (ui.textInput?.runner !== inputRunner) {
                            ui.textInput = WolfUiState.TextInputRequest(
                                maxLength = inputBlocking.maxLength,
                                current = inputBlocking.current,
                                runner = inputRunner,
                            ) { value ->
                                inputRunner.submitStringInput(value)
                                ui.textInput = null
                                pendingConfirmEdges.set(0)
                                latchedWolfKey.set(0)
                                latchedWolfKeyTtl.set(0)
                                forceCompose = true
                            }
                        }
                    } else if (ui.textInput != null) {
                        ui.textInput = null
                    }
                    // Advance picture tweens and screen tone/transition one
                    // logical frame. Both animate during Wait (tone 100
                    // frames, then wait 100), so they must force a recompose
                    // instead of waiting for the next visible-state change.
                    val pictureVersionBefore = pictures.version()
                    pictures.advanceEffects(nonnegativeOnly = stopNonPicture)
                    if (pictures.version() != pictureVersionBefore) forceCompose = true
                    if (screenEffects.isAnimating) {
                        screenEffects.tick()
                        forceCompose = true
                    }
                    // Map zoom interpolates one step per logical frame,
                    // including the frame that configured it (the Rust
                    // host configures, then ticks, in the same step).
                    if (!stopNonPicture && mapZoom.tick()) forceCompose = true
                    // Recompose only when something visible changed: hero moved
                    // or an event switched the presented state.
                    // Hide the hero during autorun/action scripts, not parallel pages.
                    val heroPos = if (
                        !party.heroVisible() ||
                        (interpreter?.finished == false &&
                            activeTrigger != WolfGameEngine.Trigger.PARALLEL)
                    ) {
                        null
                    } else {
                        engine.position()
                    }
                    // The save/load selection is its own centred
                    // choice window, not message text at the scripted
                    // message position.
                    val saveLines = saveLoadUi?.lines()
                    val msgText = if (saveLines != null) {
                        null
                    } else {
                        (interpreter?.currentBlocking() as? WolfInterpreter.Blocking.Message)?.text
                            ?: interpreter?.choiceMessage
                    }
                    val choiceOpts = if (saveLines != null) {
                        saveLines.map { it.trimStart('>', ' ') }
                    } else {
                        (interpreter?.currentBlocking() as? WolfInterpreter.Blocking.Choices)?.options
                            ?: emptyList()
                    }
                    val saveChoiceIndex = saveLines
                        ?.indexOfFirst { it.startsWith('>') }
                        ?.coerceAtLeast(0)
                    // Typewriter reveal + continue caret for the overlay.
                    // Both ride in uiKey below so typing and blinking
                    // recompose even while the window blocks input.
                    val messageReveal = when {
                        saveLines != null || msgText == null -> null
                        else -> typewriter?.takeIf { it.text == msgText }
                            ?.revealCount ?: 0
                    }
                    val showContinue = saveLines == null &&
                        choiceOpts.isEmpty() &&
                        typewriter?.takeIf { it.text == msgText }?.let {
                            it.fullyShown && !it.autoClose && it.continueBlinkOn
                        } == true
                    // Recompose while routes/shakes animate even if hero tile is unchanged.
                    if (!engine.routesIdle()) forceCompose = true
                    val camKey = engine.cameraOffset()
                    // Followers hide with the hero (transparent party, title
                    // and cutscene scripts); synchro copies the hero's walk
                    // cycle instead of each follower's own.
                    val followerSprites = if (heroPos == null) {
                        emptyList()
                    } else {
                        val graphics = party.followerGraphics()
                        engine.followerStates(graphics.size).mapIndexed { index, state ->
                            val shadowId = readNumberRef(9_000_087 + index)
                                .takeIf {
                                    machineVariables.containsKey(
                                        WolfInterpreter.sysVarKey(87 + index),
                                    ) && it >= 0
                                } ?: readNumberRef(9_000_036)
                            WolfSceneLoader.FollowerSprite(
                                graphic = state.graphicFile ?: graphics[index],
                                pixelX = state.pixelX,
                                pixelY = state.pixelY,
                                facing = state.facing,
                                moving = if (party.synchro) engine.heroMoving else state.moving,
                                walkFrames = if (party.synchro) {
                                    engine.heroWalkFrames
                                } else {
                                    state.walkFrames
                                },
                                opacity = state.opacity,
                                colourOffset = state.colourOffset,
                                patternColumn = state.patternColumn,
                                idleAnimation = state.idleAnimation,
                                moveAnimation = state.moveAnimation,
                                aboveHero = state.aboveHero,
                                heightPx = state.heightPx,
                                shadowId = shadowId,
                                shadowFile = WolfSceneLoader.shadowFile(
                                    source, shadowId,
                                ),
                            )
                        }
                    }
                    var followerKey = 0
                    for (follower in followerSprites) {
                        followerKey = followerKey * 31 + follower.graphic.hashCode()
                        followerKey = followerKey * 31 + follower.pixelX.toInt()
                        followerKey = followerKey * 31 + follower.pixelY.toInt()
                        followerKey = followerKey * 31 + follower.facing.ordinal
                        followerKey = followerKey * 31 + if (follower.moving) 1 else 0
                        followerKey = followerKey * 31 + follower.opacity
                        followerKey = followerKey * 31 + (follower.patternColumn ?: -1)
                        followerKey = followerKey * 31 + follower.walkFrames.toInt()
                        followerKey = followerKey * 31 + follower.heightPx
                        followerKey = followerKey * 31 + follower.shadowId
                    }
                    val npcStates = engine.eventStates()
                    var npcKey = 0
                    for (state in npcStates) {
                        npcKey = npcKey * 31 + state.pixelX.toInt()
                        npcKey = npcKey * 31 + state.pixelY.toInt()
                        npcKey = npcKey * 31 + state.facing.ordinal
                        npcKey = npcKey * 31 + state.opacity
                        npcKey = npcKey * 31 + (state.graphicFile?.hashCode() ?: 0)
                        npcKey = npcKey * 31 + (state.patternColumn ?: -1)
                        npcKey = npcKey * 31 + state.walkFrames.toInt()
                        npcKey = npcKey * 31 + state.heightPx
                    }
                    if (autotileMapPath != mapPath) {
                        autotileMapPath = mapPath
                        mapHasAutotile = map.layers.any { layer -> layer.any { it >= 100000 } }
                    }
                    // Same cadence as the compositor: 20 ticks pre-3.5
                    // (official 3 fps), 16 on 3.5 maps (revision 0x65+).
                    val autotilePeriod = if (map.revision >= 0x65) 16L else 20L
                    val autotileKey = if (mapHasAutotile) {
                        engine.tickCount / autotilePeriod
                    } else {
                        0L
                    }
                    // Do not key on raw tickCount: that forced a full bitmap
                    // recompose every period and stalled title/input on device.
                    val mapKey = Triple(mapPath, heroPos?.tileX to heroPos?.tileY, (heroPos?.offsetX to heroPos?.offsetY) to engine.facing) to
                        (msgText to (choiceOpts to choiceIndex)) to camKey to (npcKey to autotileKey) to followerKey
                    val key = mapKey to pictures.version() to (mapZoom.currentZoom to stopNonPicture)
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val wantsCompose = key != lastFrameKey || forceCompose
                    val blockingNow = active?.currentBlocking()
                    val waiting = blockingNow is WolfInterpreter.Blocking.Wait
                    val uiBlocked = blockingNow is WolfInterpreter.Blocking.Choices ||
                        blockingNow is WolfInterpreter.Blocking.Message ||
                        blockingNow is WolfInterpreter.Blocking.KeyWait
                    val uiKey = msgText to (choiceOpts to choiceIndex) to mapPath to
                        (messageReveal to showContinue)
                    val pictureOnlyChange =
                        mapKey == lastMapKey && pictures.version() != lastPictureVersion
                    // Picture-heavy title CEs set forceCompose every tick. While
                    // Wait is pending, keep the last frame so the interpreter
                    // can advance; during Choices/KeyWait ignore picture churn
                    // so confirm edges are sampled in real time.
                    val composeDue = when {
                        lastFrame == null -> true
                        // Teleport/load must paint even while Wait/UI is pending.
                        forceCompose -> true
                        waiting -> false
                        uiBlocked -> uiKey != lastUiKey
                        pictureOnlyChange -> nowMs - lastComposeAtMs >= 200L
                        wantsCompose && nowMs - lastComposeAtMs >= 50L -> true
                        else -> false
                    }
                    // Compose off the gameplay loop so movement/input keep
                    // ticking while a heavy frame is built. Teleports cancel
                    // in-flight jobs so a stale frame cannot cover the new map.
                    if (composeDue && composeJob?.isActive != true) {
                        lastFrameKey = key
                        lastMapKey = mapKey
                        lastUiKey = uiKey
                        lastPictureVersion = pictures.version()
                        lastComposeAtMs = nowMs
                        forceCompose = false
                        val composeMap = map
                        val composeMapPath = mapPath
                        val composeHero = heroPos
                        val composeFacing = engine.facing
                        val composeTick = engine.tickCount
                        // Video pictures are drawn by the overlay player, not
                        // the image compositor; feeding them to it only wastes
                        // a decode attempt per frame.
                        val composePics = pictures.all()
                            .filterNot { !it.isText && WolfVideo.isVideoFile(it.fileName) }
                            .map { picture ->
                                if (picture.isText && picture.fillWidth == null) {
                                    picture.copy(
                                        fileName = hostCallbacks.expandText(picture.fileName),
                                    )
                                } else {
                                    picture
                                }
                            }
                        val composePartyGraphic = if (party.heroVisible()) {
                            engine.heroGraphicFile ?: party.leaderGraphic()
                        } else {
                            party.leaderGraphic()
                        }
                        val composeHeroPattern = engine.heroPatternColumn
                        val composeHeroIdleAnimation = engine.heroIdleAnimation
                        val composeHeroMoveAnimation = engine.heroMoveAnimation
                        val composeHeroAboveHero = engine.heroAboveHero
                        val composeChipState = WolfChipState().also { copy ->
                            copy.restore(
                                HashMap(engine.chipState.chipSettings),
                                engine.chipState.chipsetOverride,
                                HashMap(engine.chipState.overwritten),
                            )
                        }
                        val composeMsg = msgText
                        val composeReveal = messageReveal
                        val composeContinue = showContinue
                        val composeHeroHeight = engine.heroHeightPx
                        val composeHeroShadow = readNumberRef(9_000_036)
                        val composeHeroShadowFile =
                            WolfSceneLoader.shadowFile(source, composeHeroShadow)
                        val composeEventShadows = npcStates.map { state ->
                            WolfSceneLoader.shadowFile(
                                source, state.page.shadowGraphicId,
                            )
                        }
                        val composeChoices = choiceOpts
                        val composeChoiceIndex = saveChoiceIndex ?: choiceIndex
                        val composeLayout = if (saveLines != null) {
                            WolfSceneLoader.WindowLayout(
                                choiceX = -1,
                                choiceY = -1,
                                fontSize = windowLayout.fontSize,
                                choiceWindow = 1,
                            )
                        } else {
                            windowLayout
                        }
                        val composeCam = engine.cameraOffset()
                        val composeStates = npcStates
                        val composeFollowers = followerSprites
                        val composeHeroPx = engine.playerPixelX.toInt()
                        val composeHeroPy = engine.playerPixelY.toInt()
                        val composeHeroMoving = engine.heroMoving
                        val composeHeroWalk = engine.heroWalkFrames
                        val composeHeroOpacity = if (composeHero == null) 0 else engine.heroOpacity
                        val composeScrollLockedX = engine.isScrollLockedX()
                        val composeScrollLockedY = engine.isScrollLockedY()
                        val composeMapZoom = mapZoom.currentZoom
                        val composeStopNonPicture = stopNonPicture
                        val composeFrozenBase = frozenBaseFrame
                        val composeStarted = nowMs
                        val loopNo = loopSerial
                        val generation = composeGeneration
                        composeJob = launch(Dispatchers.Default) {
                            val frame = runCatching {
                                val activePages = composeStates.map { it.event to it.page }
                                // Try the Rust renderer first. It owns tile layers,
                                // autotile sampling, chara chips, pictures and the
                                // in-frame message/choice box, so the compositing is
                                // Rust while the engine above stays Kotlin. A null
                                // result falls through to the Kotlin compositor, which
                                // keeps the app working if the library is older.
                                // The Rust compositor draws followers but
                                // not a party leader override or chip
                                // overrides, and always draws a hero; fall
                                // back to Kotlin then. Map zoom also stays
                                // on Kotlin: the Rust scene spec carries a
                                // mapzoom line, but apply_scene does not
                                // parse it yet, so a Rust frame would drop
                                // the zoom entirely.
                                val rustFrame = if (
                                    composeStopNonPicture ||
                                    composeHero == null ||
                                    !composeMapZoom.isIdentity ||
                                    (composePartyGraphic != null &&
                                        composePartyGraphic != project.startingHeroGraphic) ||
                                    composeChipState.chipSettings.isNotEmpty() ||
                                    composeChipState.chipsetOverride != null ||
                                    composeChipState.overwritten.isNotEmpty()
                                ) {
                                    null
                                } else rustCompose(
                                    nativeBridge = bridge,
                                    gameRoot = stored.gameRoot.absolutePath,
                                    mapPath = composeMapPath,
                                    hero = composeHero ?: engine.position(),
                                    heroPixelX = composeHeroPx,
                                    heroPixelY = composeHeroPy,
                                    heroRow = composeFacing.sheetRow,
                                    heroCol = WolfSceneLoader.charaColumn(
                                        composeFacing,
                                        when {
                                            composeHeroMoving && composeHeroMoveAnimation ->
                                                WolfSceneLoader.charaWalkColumn(
                                                    project.charaPatterns, composeHeroWalk,
                                                )
                                            !composeHeroMoving && composeHeroIdleAnimation ->
                                                WolfSceneLoader.charaWalkColumn(
                                                    project.charaPatterns, composeHeroWalk,
                                                )
                                            else -> composeHeroPattern ?:
                                                WolfSceneLoader.charaStandColumn(
                                                    project.charaPatterns,
                                                )
                                        },
                                        project.charaDirections, project.charaPatterns,
                                        composePartyGraphic ?: project.startingHeroGraphic ?: "",
                                    ),
                                    heroOpacity = composeHeroOpacity,
                                    heroColourOffset = engine.heroColourOffset(),
                                    heroAboveHero = composeHeroAboveHero,
                                    heroHeightPx = composeHeroHeight,
                                    heroShadowFile = composeHeroShadowFile,
                                    eventShadowFiles = composeEventShadows,
                                    tickCount = composeTick,
                                    cameraExtra = (if (composeScrollLockedX) 0 else composeCam.first) to
                                        (if (composeScrollLockedY) 0 else composeCam.second),
                                    cameraLock = (if (composeScrollLockedX) composeCam.first else null) to
                                        (if (composeScrollLockedY) composeCam.second else null),
                                    eventStates = composeStates,
                                    followers = composeFollowers,
                                    pictures = composePics,
                                    // Scene only: the message/choice
                                    // overlay draws after tone/transition.
                                    message = null,
                                    choices = emptyList(),
                                    selectedChoice = 0,
                                    width = project.screenWidth,
                                    height = project.screenHeight,
                                    mapZoom = composeMapZoom,
                                    charaPatterns = project.charaPatterns,
                                    charaDirections = project.charaDirections,
                                )
                                if (rustFrame != null) {
                                    // Publish where Rust actually drew each picture, so
                                    // the picture-menu hit test can select rows. The
                                    // Kotlin compositor reports its own bounds below;
                                    // when Rust composes those never run, so without
                                    // this a tap could never pick a menu row.
                                    (bridge as? WolfNativeJni)
                                        ?.scenePictureBounds()
                                        ?.let { flat ->
                                            pictureBounds.clear()
                                            var i = 0
                                            while (i + 4 < flat.size) {
                                                pictureBounds[flat[i]] = android.graphics.Rect(
                                                    flat[i + 1],
                                                    flat[i + 2],
                                                    flat[i + 3],
                                                    flat[i + 4],
                                                )
                                                i += 5
                                            }
                                        }
                                    rustFrame
                                } else if (composeStopNonPicture) {
                                    val base = composeFrozenBase ?: WolfSceneLoader.composeFrame(
                                        source = source,
                                        project = project,
                                        map = composeMap,
                                        tilesets = tilesets,
                                        cameraTile = engine.position(),
                                        heroTile = composeHero,
                                        heroFacing = composeFacing,
                                        activeEvents = activePages,
                                        eventStates = composeStates,
                                        heroMoving = composeHeroMoving,
                                        heroWalkFrames = composeHeroWalk,
                                        heroOpacity = engine.heroOpacity,
                                        tickCount = composeTick,
                                        pictures = composePics.filter { it.slot < 0 },
                                        messageText = null,
                                        choiceOptions = emptyList(),
                                        selectedChoice = 0,
                                        cameraExtraX = if (composeScrollLockedX) 0 else composeCam.first,
                                        cameraExtraY = if (composeScrollLockedY) 0 else composeCam.second,
                                        lockedCamX = if (composeScrollLockedX) composeCam.first else null,
                                        lockedCamY = if (composeScrollLockedY) composeCam.second else null,
                                        heroGraphic = composePartyGraphic,
                                        followers = composeFollowers,
                                        heroHeightPx = composeHeroHeight,
                                        heroShadowId = composeHeroShadow,
                                        chipState = composeChipState,
                                        mapZoom = composeMapZoom,
                                    ).also { frozenBaseFrame = it }
                                    WolfSceneLoader.composeFrame(
                                        source = source,
                                        project = project,
                                        map = composeMap,
                                        tilesets = tilesets,
                                        pictures = composePics,
                                        messageText = null,
                                        choiceOptions = emptyList(),
                                        selectedChoice = 0,
                                        frozenBase = base,
                                        onPictureBounds = { slot, left, top, right, bottom ->
                                            pictureBounds[slot] = android.graphics.Rect(left, top, right, bottom)
                                        },
                                    )
                                } else {
                                WolfSceneLoader.composeFrame(
                                    source = source,
                                    project = project,
                                    map = composeMap,
                                    tilesets = tilesets,
                                    cameraTile = engine.position(),
                                    heroTile = composeHero,
                                    heroFacing = composeFacing,
                                    activeEvents = activePages,
                                    eventStates = composeStates,
                                    heroMoving = composeHeroMoving,
                                    heroWalkFrames = composeHeroWalk,
                                    heroOpacity = engine.heroOpacity,
                                    heroColourOffset = engine.heroColourOffset(),
                                    tickCount = composeTick,
                                    pictures = composePics,
                                    messageText = null,
                                    choiceOptions = emptyList(),
                                    selectedChoice = 0,
                                    cameraExtraX = if (composeScrollLockedX) 0 else composeCam.first,
                                    cameraExtraY = if (composeScrollLockedY) 0 else composeCam.second,
                                    lockedCamX = if (composeScrollLockedX) composeCam.first else null,
                                    lockedCamY = if (composeScrollLockedY) composeCam.second else null,
                                    heroGraphic = composePartyGraphic,
                                    heroPatternColumn = composeHeroPattern,
                                    heroIdleAnimation = composeHeroIdleAnimation,
                                    heroMoveAnimation = composeHeroMoveAnimation,
                                    heroAboveHero = composeHeroAboveHero,
                                    followers = composeFollowers,
                                    heroHeightPx = composeHeroHeight,
                                    heroShadowId = composeHeroShadow,
                                    chipState = composeChipState,
                                    mapZoom = composeMapZoom,
                                    onPictureBounds = { slot, left, top, right, bottom ->
                                        pictureBounds[slot] = android.graphics.Rect(left, top, right, bottom)
                                        if (POINTER_DEBUG && slot in 0..40) {
                                            android.util.Log.i(
                                                "WolfRuntime",
                                                "picBounds slot=$slot rect=$left,$top,$right,$bottom",
                                            )
                                        }
                                    },
                                )
                                }
                            }.onFailure {
                                android.util.Log.e("WolfRuntime", "compose failed: ${it.message}", it)
                                (stored.logger ?: logger).error(
                                    "runtime.loop_frame_failed",
                                    mapOf("error" to (it.message ?: "unknown")),
                                )
                            }.getOrNull()
                            if (frame != null && generation == composeGeneration) {
                                val composeMs = android.os.SystemClock.elapsedRealtime() - composeStarted
                                if (composeMs > 100 || loopNo <= 3) {
                                    android.util.Log.i(
                                        "WolfRuntime",
                                        "compose ${composeMs}ms ${frame.width}x${frame.height} path=$composeMapPath",
                                    )
                                }
                                // Tone/transition post-process on the scene,
                                // whichever compositor built it, then the
                                // message/choice overlay on top so dialogue
                                // is not dimmed or wiped with the scene.
                                screenEffects.applyToFrame(frame.rgba, frame.width, frame.height)
                                // A face graphic drawn by the game's own
                                // common event sits over the left of the
                                // window; inset the text past it instead
                                // of drawing over the portrait.
                                val faceInset = pictureBounds.entries
                                    .filter { (slot, rect) ->
                                        slot >= 10_000 &&
                                            rect.left < frame.width / 2 &&
                                            rect.height() > frame.height / 3
                                    }
                                    .maxOfOrNull { (_, rect) ->
                                        minOf(rect.width(), frame.width / 3)
                                    } ?: 0
                                WolfSceneLoader.drawMessageOverlay(
                                    frame, composeMsg, composeChoices,
                                    composeChoiceIndex, faceInset,
                                    composePics, composeLayout,
                                    source = source,
                                    revealCount = composeReveal,
                                    showContinue = composeContinue,
                                    project = project,
                                )
                                lastPresentedFrame = frame
                                lastFrame = frame
                                // Present through the SDL loop that owns the
                                // surface. `setStaticFrame` fed the old
                                // GLSurfaceView renderer, which no longer exists.
                                runCatching {
                                    frameJni.loopSetExternalFrame(
                                        frame.rgba,
                                        frame.width,
                                        frame.height,
                                    )
                                }.onFailure { failure ->
                                    android.util.Log.e(
                                        "WolfRuntime",
                                        "present failed: ${failure.message}",
                                        failure,
                                    )
                                }
                                if (!composeMapPath.contains("title", ignoreCase = true) &&
                                    composeMapPath != lastAutosavePath
                                ) {
                                    lastAutosavePath = composeMapPath
                                    hostCallbacks.onSave(1)
                                }
                            }
                        }
                    }
                    val loopMs = android.os.SystemClock.elapsedRealtime() - loopStarted
                    if (loopSerial <= 5 || loopMs > 250 || loopSerial % 60 == 0) {
                        android.util.Log.i(
                            "WolfRuntime",
                            "loop #$loopSerial ${loopMs}ms blocking=${active?.currentBlocking()?.javaClass?.simpleName} key=${latchedWolfKey.get()} pics=${pictures.version()} hero=${engine.position().tileX},${engine.position().tileY} active=${interpreter != null} trigger=$activeTrigger dirs=${keyDirections.get()} hold=${keyDirectionHoldTtl.get()}",
                        )
                    }
                    // Every 5s, dump the live opcode census so a real play
                    // session yields the reached-command list for the audit.
                    if (loopSerial % 300 == 0) {
                        val census = active?.opcodeCensus.orEmpty()
                        android.util.Log.i(
                            "WolfRuntime",
                            "opcode-census " + census.entries.sortedBy { it.key }
                                .joinToString(" ") { "${it.key}:${it.value}" },
                        )
                        android.util.Log.i(
                            "WolfRuntime",
                            "unhandled-census " + unhandled.entries.sortedBy { it.key }
                                .joinToString(" ") { "${it.key}:${it.value}" },
                        )
                        android.util.Log.i(
                            "WolfRuntime",
                            "unhandled-route-step-census " +
                                unhandledRouteSteps.entries.sortedBy { it.key }
                                    .joinToString(" ") { "${it.key}:${it.value}" },
                        )
                    }
                    // Sound fades advance one frame per loop iteration,
                    // matching the Rust mixer's per-frame tick.
                    audio.tick()
                    inputState.tickAuto()
                    // 124 mouse delta: movement over the last frame.
                    val px = pointerX.get()
                    val py = pointerY.get()
                    mouseDeltaX.set(
                        if (px >= 0 && prevPointerX.get() >= 0) px - prevPointerX.get() else 0,
                    )
                    mouseDeltaY.set(
                        if (py >= 0 && prevPointerY.get() >= 0) py - prevPointerY.get() else 0,
                    )
                    prevPointerX.set(px)
                    prevPointerY.set(py)
                    delay(tickMillis.milliseconds)
                }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                (stored.logger ?: logger)
                    .error("runtime.loop_crashed", mapOf("error" to (e.message ?: "unknown")))
            } finally {
                ui.videoErrorHandler = null
                ui.videoAudioGeneration = -1L
                activeAudio?.release()
                stored.loopJob = null
            }
        }
        stored.loopJob = job
        return job
    }

    /**
     * Title maps often park the cursor on a dense row of confirm-key options.
     * Start there so New Game is reachable without a long walk from (0,0).
     */
    private fun titleMenuStartTile(map: MapFile): Pair<Int, Int>? {
        val options = map.events.filter { event ->
            event.pages.any { it.triggerCondition == 0 && it.commands.isNotEmpty() }
        }
        if (options.size < 3) return null
        val densestRow = options.groupBy { it.y }.maxByOrNull { it.value.size } ?: return null
        if (densestRow.value.size < 3) return null
        val leftmost = densestRow.value.minByOrNull { it.x } ?: return null
        return leftmost.x to leftmost.y
    }

    /** Resolves a map id to a Data/MapData path across common filename shapes. */
    private fun resolveMapPath(source: GameDataSource, mapId: Int): String? {
        val candidates = listOf(
            "Data/MapData/Map%03d.mps".format(mapId),
            "Data/MapData/Map%04d.mps".format(mapId),
            "Data/MapData/Map%d.mps".format(mapId),
        )
        candidates.firstOrNull { runCatching { source.has(it) }.getOrDefault(false) }?.let { return it }
        // Only accept Map<number>.mps — loose digit matching wrongly binds
        // map id 1 to names like SampleMapA_1.mps.
        val mapName = Regex("""^Map0*(\d+)\.mps$""", RegexOption.IGNORE_CASE)
        return source.list("Data/MapData")
            .filter { it.endsWith(".mps", true) }
            .firstOrNull { name ->
                val n = mapName.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                n == mapId
            }?.let { "Data/MapData/$it" }
    }

    /**
     * Finds a media file by base name (case-insensitive), preferring a
     * format that actually decodes: a named `.wma` loses to a same-name
     * `.ogg`, and a missing `.ogg` falls back to a same-name `.mp3`.
     * See [WolfAudioFiles.rank].
     */
    private fun resolveMedia(
        source: GameDataSource,
        dir: String,
        name: String,
    ): String? =
        WolfAudioFiles.rank(source.list(dir), name)
            .firstOrNull()
            ?.let { "$dir/$it" }


    private fun ensureNativeSession(
        session: PreparedSession,
        bridge: WolfNativeBridge,
    ): Long {
        val stored = sessions[session.sessionId] ?: return 0L
        if (stored.nativeHandle == 0L) {
            stored.nativeHandle = bridge.loadGame(stored.gameId, stored.gameRoot.absolutePath)
            stored.nativeCleanup?.close()
            val sessionBridge = bridge
            stored.nativeCleanup = RuntimeMemoryCleaner.register {
                WolfSceneLoader.clearCache()
                if (stored.releaseNativeOnCleanup && stored.nativeHandle != 0L) {
                    sessionBridge.destroySession(stored.nativeHandle)
                    stored.nativeHandle = 0L
                }
            }
        }
        return stored.nativeHandle
    }

    override suspend fun destroySession(sessionId: String) {
        val session = sessions.remove(sessionId) ?: return
        session.loopJob?.cancel()
        session.loopJob = null
        session.releaseNativeOnCleanup = true
        RuntimeMemoryCleaner.evictRegisteredCaches()
        session.nativeCleanup?.close()
        session.nativeCleanup = null
        session.pictureCleanup?.close()
        session.pictureCleanup = null
        val sessionLogger = session.logger ?: logger
        sessionLogger.info(
            "runtime.destroy",
            mapOf("backend" to descriptor.id, "gameId" to session.gameId),
        )
        if (sessionLogger !== logger) {
            (sessionLogger as? AutoCloseable)?.close()
        }
        RuntimeMemoryCleaner.cleanUpMemory()
    }

    /** Picks the right data source: plain files, or encrypted .wolf archives. */
    internal fun openDataSource(stored: WolfNativeSession): GameDataSource {
        val hasArchives = hasWolfArchives(stored.gameRoot)
        return if (hasArchives) {
            WolfArchiveGameDataSource(stored.gameRoot)
        } else {
            GameDataSource.open(stored.gameRoot)
        }
    }

    internal fun loadProjectSettings(
        root: File,
        archiveOnly: Boolean = false,
    ): GameDat = try {
        val source = if (archiveOnly) {
            WolfArchiveGameDataSource(root)
        } else {
            GameDataSource.open(root)
        }
        source.use { ds ->
            val bytes = listOf(
                GameDataSource.DATA_GAME_DAT,
                GameDataSource.GAME_DAT,
                GameDataSource.DATA_RPG_DAT,
                GameDataSource.RPG_DAT,
            ).firstNotNullOfOrNull { path ->
                runCatching { ds.read(path) }.getOrNull()
            } ?: throw WolfFormatException("Game.dat is missing")
            GameDat.parse(bytes)
        }
    } catch (e: WolfFormatException) {
        throw IllegalArgumentException("The imported WOLF game data is invalid.", e)
    }

    private fun hasWolfArchives(root: File): Boolean =
        root.walkTopDown().any { it.isFile && it.extension.equals("wolf", true) } ||
            // 1.x deployments: one root archive named after the game.
            root.listFiles()?.any {
                it.isFile && it.extension.equals("data", true) &&
                    !it.nameWithoutExtension.equals("Game", true)
            } == true

    /** Rejects non-WOLF roots early so misrouted MV/MZ games fail loudly here. */
    internal fun validateWolfDeployment(root: File) {
        if (!root.isDirectory) {
            throw IllegalArgumentException("The imported game directory is missing.")
        }
        // Game.exe is optional (some distributions omit it); the data files
        // are the authoritative WOLF signature, matching the detector.
        val hasGameData = LooseGamePaths.resolve(root, GAME_DATA)?.isFile == true ||
            LooseGamePaths.resolve(root, DATA_BASIC_GAME_DATA)?.isFile == true ||
            LooseGamePaths.resolve(root, "Data/BasicData/RPG.dat")?.isFile == true ||
            LooseGamePaths.resolve(root, "Data/RPG.dat")?.isFile == true ||
            hasWolfArchives(root)
        if (!hasGameData) {
            throw IllegalArgumentException(
                "The imported game is not a WOLF RPG deployment.",
            )
        }
    }

    internal data class WolfNativeSession(
        val id: String,
        val gameId: String,
        val gameRoot: File,
        val settings: RuntimeSettings,
        val project: GameDat? = null,
        val logger: RuntimeLogger? = null,
        var nativeHandle: Long = 0L,
        /** Set while the per-session game loop is running; cancelled on destroy. */
        @Volatile var loopJob: kotlinx.coroutines.Job? = null,
        /** When set, the cleaner callback also destroys the native session. */
        @Volatile var releaseNativeOnCleanup: Boolean = false,
        var nativeCleanup: AutoCloseable? = null,
        var pictureCleanup: AutoCloseable? = null,
    )

    fun interface WolfNativeBridgeProvider {
        fun get(): WolfNativeBridge?
    }

    /** Extracts the numeric map id from `Data/MapData/MapNNN.mps`, or 0. */
    private fun currentMapId(path: String): Int {
        val name = path.substringAfterLast('/')
        if (!name.startsWith("Map", ignoreCase = true)) return 0
        return name.removePrefix("Map").removeSuffix(".mps").toIntOrNull() ?: 0
    }

    companion object {
        const val BACKEND_ID = "wolf-native"

        /** Upper bound on variables listed in the cheat catalog. */
        const val MAX_CATALOG_ENTRIES = 200

        /**
         * Highest MakerPlay save slot probed when deciding whether the title's
         * Continue branch has anything to resume. WOLF deployments use a
         * handful of slots; this only bounds the probe loop.
         */
        const val MAX_PROBE_SLOTS = 20

        /**
         * Frames a released direction stays active so a tap still completes a
         * tile step. Must exceed tileSize / pixelsPerFrame (40 / 1 for the usual
         * speed 4 and 40 px tiles).
         */
        const val DIRECTION_HOLD_FRAMES = 48

        /**
         * WOLF key id for a mouse-button press. In `GamePro.exe`'s InputKey
         * (`sub_A0B700`) the engine reports 20/21/22 from bits 0x10/0x20/0x40 of
         * its key-state byte, and the shipped picture menus (`MMpic選択&決定`)
         * compare against exactly 20 and 21. Left button is 20.
         */
        const val POINTER_KEY_LEFT = 20

        /** Set true to log picture hit-test bounds while diagnosing menus. */
        const val POINTER_DEBUG = false

        /** Logs one line per Rust compose so the device log shows which renderer ran. */
        const val RUST_RENDER_DEBUG = false
        const val GAME_EXECUTABLE = "Game.exe"
        const val GAME_DATA = "Game.dat"
        const val DATA_BASIC_GAME_DATA = "Data/BasicData/Game.dat"
        const val NATIVE_ORIGIN = "wolf-native://makerplay"
        const val NATIVE_SMOKE_URL = "$NATIVE_ORIGIN/smoke"
        const val NATIVE_SESSION_URL = "$NATIVE_ORIGIN/session"
    }
}


/** Presentation state emitted by the running event interpreter. */
class WolfUiState {
    var message: String? by mutableStateOf(null)
    var choices: List<String> by mutableStateOf(emptyList())

    /** Name-entry dialog request from a blocked 122 form, if any. */
    var textInput: TextInputRequest? by mutableStateOf(null)

    class TextInputRequest(
        val maxLength: Int,
        val current: String,
        val runner: WolfInterpreter,
        val submit: (String) -> Unit,
    )
    /** Video picture overlay, when a Picture command shows a video file. */
    var video: WolfVideoRequest? by mutableStateOf(null)

    /**
     * Registered by the game loop while it runs: plays a failed video's
     * audio track alone (decoded in Rust) when its picture cannot play.
     */
    @Volatile
    var videoErrorHandler: ((WolfVideoRequest) -> Unit)? = null

    /** Generation whose audio-only fallback may still start; -1 when erased. */
    @Volatile
    var videoAudioGeneration: Long = -1L
}
