package io.github.gdlbo.makerplay.runtime.wolf

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A video picture currently shown by the Picture command.
 *
 * [generation] identifies one *show*: re-showing a video (even the same file
 * on the same slot) restarts it from the beginning in WOLF, while a move or
 * effect only repositions the running player. The overlay keys its view and
 * player on [generation], so a copy with the same generation keeps playing
 * and a new generation starts over.
 */
data class WolfVideoRequest(
    val slot: Int,
    /** Deployment-relative path of the video file. */
    val identity: String,
    val file: File?,
    /** Archive entry bytes when the video is not a loose file. */
    val bytes: ByteArray?,
    val loop: Boolean,
    val x: Int,
    val y: Int,
    val zoom: Int = 100,
    val opacity: Int = 255,
    val anchor: Int = 0,
    val generation: Long = 0L,
    /** Playback speed in percent; 100 is normal, 0 pauses in place. */
    val speedPercent: Int = 100,
    /** Audio volume in percent, clamped to 0..100 for the player. */
    val volumePercent: Int = 100,
    /** Absolute seek target in milliseconds, applied once per [controlRevision]. */
    val seekMs: Long? = null,
    /** Bumped by the host whenever speed/volume/seek changes. */
    val controlRevision: Long = 0L,
) {
    // ByteArray identity is enough: a new request object means a new show.
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

object WolfVideo {
    /**
     * Extensions WOLF itself accepts for video pictures (since editor 2.26):
     * mpg, avi, ogv and mp4. `mpeg` and `webm` are attempted as well because
     * Android decodes WebM natively and some ports ship it. OGV decodes in
     * the runtime; the rest is decided by the device codecs (see
     * docs/wolf-compatibility.md).
     */
    val EXTENSIONS = setOf("mp4", "ogv", "avi", "mpg", "mpeg", "webm")

    fun isVideoFile(fileName: String): Boolean {
        val name = fileName.replace('\\', '/').substringAfterLast('/')
        if (!name.contains('.')) return false
        return name.substringAfterLast('.').lowercase() in EXTENSIONS
    }

    /**
     * Same-base-name video names to try when the named file is missing or
     * in a format nothing here can decode, best first: MP4 (H.264) and
     * WebM (VP8/VP9) play on typical devices, OGV (Theora) decodes in
     * the runtime; MPEG/MPG/AVI only where a device codec exists.
     */
    val FALLBACK_EXTENSIONS = listOf("mp4", "webm", "ogv", "mpeg", "mpg", "avi")

    /**
     * True when a same-name MP4/WebM should win over the named file.
     * OGV is not in this set any more: the runtime decodes Theora
     * itself, so a named OGV plays as named.
     */
    fun prefersFallback(fileName: String): Boolean =
        fileName.replace('\\', '/').substringAfterLast('/')
            .substringAfterLast('.', "")
            .lowercase() in setOf("avi", "mpg", "mpeg")

    /** True for an `.ogv` name, the Theora container WOLF recommends. */
    fun isOgv(fileName: String): Boolean =
        fileName.replace('\\', '/').substringAfterLast('/')
            .substringAfterLast('.', "")
            .lowercase() == "ogv"

    /** True when [head] starts with the Ogg capture pattern `OggS`. */
    fun isOggContainer(head: ByteArray): Boolean =
        head.size >= 4 &&
            head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
            head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte()

    /**
     * True when the file should go to the runtime's Theora decoder
     * instead of MediaPlayer: an `.ogv` name whose content really is an
     * Ogg container. A renamed MP4 keeps the MediaPlayer path, which
     * sniffs content; an Ogg file without a Theora stream fails to open
     * in the decoder and falls back to its audio track alone.
     */
    fun routesToTheora(fileName: String, head: ByteArray): Boolean =
        isOgv(fileName) && isOggContainer(head)

    /**
     * Media position for a clock anchored at ([anchorMediaMs],
     * [anchorWallMs]) running at [speedFactor]; a null factor (speed
     * percent 0) holds the anchor position. The Theora player paces
     * frames and its audio track from this one clock.
     */
    fun mediaPositionMs(
        anchorMediaMs: Long,
        anchorWallMs: Long,
        nowWallMs: Long,
        speedFactor: Float?,
    ): Long = if (speedFactor == null) {
        anchorMediaMs
    } else {
        anchorMediaMs + ((nowWallMs - anchorWallMs).coerceAtLeast(0L) * speedFactor).toLong()
    }

    /** [fileName] with its extension swapped for each fallback, in order. */
    fun fallbackNames(fileName: String): List<String> {
        val normalized = fileName.replace('\\', '/')
        val dir = normalized.substringBeforeLast('/', "")
        val name = normalized.substringAfterLast('/')
        val stem = name.substringBeforeLast('.')
        val own = name.substringAfterLast('.', "").lowercase()
        return FALLBACK_EXTENSIONS
            .filter { it != own }
            .map { extension ->
                val swapped = "$stem.$extension"
                if (dir.isEmpty()) swapped else "$dir/$swapped"
            }
    }

    /** WOLF loops video pictures whose file name contains `_loop.`. */
    fun isLooping(fileName: String): Boolean =
        fileName.replace('\\', '/').substringAfterLast('/')
            .contains("_loop.", ignoreCase = true)

    /** MediaPlayer speed for a WOLF percent; null means "pause in place". */
    fun speedFactor(speedPercent: Int): Float? = when {
        speedPercent <= 0 -> null
        // PlaybackParams accepts a wide range, but extreme rates make some
        // device codecs error out; clamp to what stays playable.
        else -> (speedPercent / 100f).coerceIn(0.1f, 4f)
    }

    fun volumeFactor(volumePercent: Int): Float =
        volumePercent.coerceIn(0, 100) / 100f

    /**
     * Fraction of the picture sitting left of / above the anchor point.
     * Geometric reading of the seven documented anchors (0 top-left,
     * 1 centre, 2 bottom-left, 3 top-right, 4 bottom-right, 5 centre-top,
     * 6 centre-bottom); unknown codes fall back to top-left.
     */
    fun anchorFactors(anchor: Int): Pair<Float, Float> = when (anchor) {
        1 -> 0.5f to 0.5f
        2 -> 0f to 1f
        3 -> 1f to 0f
        4 -> 1f to 1f
        5 -> 0.5f to 0f
        6 -> 0.5f to 1f
        else -> 0f to 0f
    }
}

/** Placement of the video surface inside its container, in container pixels. */
data class WolfVideoPlacement(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

object WolfVideoGeometry {
    /**
     * The game surface letterboxes the virtual screen into the container;
     * the video picture sits at ([x], [y]) in virtual pixels with its native
     * size scaled by [zoom] percent, pinned by [anchor]. Until the player
     * reports a native size ([nativeWidth]/[nativeHeight] <= 0) the virtual
     * screen size is used, so a fullscreen video covers the screen from the
     * first frame instead of jumping once the size arrives.
     */
    fun place(
        containerWidth: Int,
        containerHeight: Int,
        virtualWidth: Int,
        virtualHeight: Int,
        nativeWidth: Int,
        nativeHeight: Int,
        x: Int,
        y: Int,
        zoom: Int,
        anchor: Int,
    ): WolfVideoPlacement {
        val vw = virtualWidth.coerceAtLeast(1)
        val vh = virtualHeight.coerceAtLeast(1)
        val scale = min(
            containerWidth.toFloat() / vw,
            containerHeight.toFloat() / vh,
        )
        val offsetX = (containerWidth - vw * scale) / 2f
        val offsetY = (containerHeight - vh * scale) / 2f
        val widthPx = (if (nativeWidth > 0) nativeWidth else vw) *
            scale * zoom.coerceAtLeast(0) / 100f
        val heightPx = (if (nativeHeight > 0) nativeHeight else vh) *
            scale * zoom.coerceAtLeast(0) / 100f
        val (xFactor, yFactor) = WolfVideo.anchorFactors(anchor)
        return WolfVideoPlacement(
            left = offsetX + x * scale - widthPx * xFactor,
            top = offsetY + y * scale - heightPx * yFactor,
            width = widthPx,
            height = heightPx,
        )
    }
}

/**
 * Plays a video picture over the game surface. OGV goes to the
 * runtime's Theora decoder ([WolfTheoraController]) because Android has
 * no Theora codec and OGV is the format WOLF recommends; everything
 * else uses Android's MediaPlayer, so those codecs are the platform's
 * (H.264 MP4 and VP8/VP9 WebM where the device provides them, AVI and
 * MPG only when a device codec exists). Position and zoom follow the
 * picture slot in virtual game pixels.
 *
 * Lifecycle: the player is retained across surface destruction (activity
 * pause, rotation) and resumes where it left off instead of restarting;
 * it is released when the request leaves composition or is replaced by a
 * new generation. A finished non-looping video keeps its last frame on
 * screen, matching WOLF: the game erases the picture when it is done.
 * [onCompleted] and [onError] report the generation they belong to so the
 * host can ignore callbacks from a player that has already been replaced.
 */
@Composable
fun WolfVideoOverlay(
    request: WolfVideoRequest,
    virtualWidth: Int,
    virtualHeight: Int,
    modifier: Modifier = Modifier,
    onCompleted: (WolfVideoRequest) -> Unit = {},
    onError: (WolfVideoRequest, Int, Int) -> Unit = { _, _, _ -> },
) {
    var videoWidth by remember(request.generation) { mutableStateOf(0) }
    var videoHeight by remember(request.generation) { mutableStateOf(0) }
    var failed by remember(request.generation) { mutableStateOf(false) }

    val controller: WolfVideoPlayerController = remember(request.generation) {
        val onSize = { width: Int, height: Int ->
            videoWidth = width
            videoHeight = height
        }
        val onDone = { onCompleted(request) }
        val onFail = { what: Int, extra: Int ->
            failed = true
            onError(request, what, extra)
        }
        if (WolfVideo.routesToTheora(request.identity, requestHead(request))) {
            WolfTheoraController(request, onSize, onDone, onFail)
        } else {
            WolfVideoController(request, onSize, onDone, onFail)
        }
    }
    DisposableEffect(controller) {
        onDispose { controller.release() }
    }
    // Speed/volume/seek changes arrive as a new request copy; applying them
    // must not recreate the player.
    LaunchedEffect(request.controlRevision, request.speedPercent, request.volumePercent) {
        controller.applyControls(request)
    }

    if (failed) return

    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val placement = WolfVideoGeometry.place(
            containerWidth = constraints.maxWidth,
            containerHeight = constraints.maxHeight,
            virtualWidth = virtualWidth,
            virtualHeight = virtualHeight,
            nativeWidth = videoWidth,
            nativeHeight = videoHeight,
            x = request.x,
            y = request.y,
            zoom = request.zoom,
            anchor = request.anchor,
        )
        val widthDp = with(density) { placement.width.toDp() }
        val heightDp = with(density) { placement.height.toDp() }

        // A new generation is a new show: recreate the view so the old
        // surface/player cannot keep showing the previous file.
        key(request.generation) {
            AndroidView(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            placement.left.roundToInt(),
                            placement.top.roundToInt(),
                        )
                    }
                    .size(widthDp.coerceAtLeast(1.dp), heightDp.coerceAtLeast(1.dp))
                    .alpha(request.opacity.coerceIn(0, 255) / 255f),
                factory = { context ->
                    SurfaceView(context).apply {
                        // Above the SDL media-overlay surface, below Compose UI.
                        setZOrderMediaOverlay(true)
                        holder.addCallback(controller)
                    }
                },
            )
        }
    }
}

/** First bytes of the video source, for container sniffing. */
private fun requestHead(request: WolfVideoRequest): ByteArray {
    request.bytes?.let { return it.copyOf(minOf(4, it.size)) }
    val file = request.file ?: return ByteArray(0)
    return runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(4)
            val read = input.read(head)
            if (read <= 0) ByteArray(0) else head.copyOf(read)
        }
    }.getOrDefault(ByteArray(0))
}

/** One video show's player, whichever decoder backs it. */
private interface WolfVideoPlayerController : SurfaceHolder.Callback {
    fun applyControls(updated: WolfVideoRequest)
    fun release()
}

/**
 * Owns one MediaPlayer for one video show. All calls arrive on the main
 * thread (surface callbacks and Compose effects), so no locking is needed.
 */
private class WolfVideoController(
    private val request: WolfVideoRequest,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onCompleted: () -> Unit,
    private val onError: (Int, Int) -> Unit,
) : WolfVideoPlayerController {

    private var player: MediaPlayer? = null
    private var prepared = false
    private var completed = false
    private var failed = false
    private var released = false
    /** True while playback should be running once a surface is attached. */
    private var wantPlaying = true
    private var surfaceAttached = false
    private var speedPercent = request.speedPercent
    private var volumePercent = request.volumePercent
    private var pendingSeekMs: Long? = request.seekMs
    private var appliedControlRevision = request.controlRevision

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (released || failed) return
        surfaceAttached = true
        val existing = player
        if (existing == null) {
            player = createPlayer(holder)
        } else {
            // Surface recreated after a pause/rotation: reattach and resume
            // from the retained position instead of restarting the video.
            runCatching { existing.setDisplay(holder) }
                .onFailure { fail(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0, it) }
            resumeIfWanted()
        }
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceAttached = false
        // Keep the player (and its position); only detach and pause. The
        // game loop is paused with the activity, so the video must not
        // keep playing — or restart — behind its back.
        runCatching {
            player?.let {
                if (prepared && !completed && it.isPlaying) it.pause()
                it.setDisplay(null)
            }
        }
    }

    override fun applyControls(updated: WolfVideoRequest) {
        speedPercent = updated.speedPercent
        volumePercent = updated.volumePercent
        if (updated.controlRevision != appliedControlRevision) {
            appliedControlRevision = updated.controlRevision
            if (updated.seekMs != null) pendingSeekMs = updated.seekMs
        }
        val current = player ?: return
        if (!prepared || failed || released) return
        applyVolume(current)
        applySeek(current)
        applySpeed(current)
    }

    override fun release() {
        released = true
        runCatching { player?.release() }
        player = null
    }

    private fun createPlayer(holder: SurfaceHolder): MediaPlayer? =
        runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                setDisplay(holder)
                val bytes = request.bytes
                when {
                    request.file != null && request.file.isFile ->
                        setDataSource(request.file.canonicalPath)
                    bytes?.isNotEmpty() == true ->
                        setDataSource(ByteMediaDataSource(bytes))
                    else -> throw IllegalStateException(
                        "no video source for ${request.identity}",
                    )
                }
                isLooping = request.loop
                setOnVideoSizeChangedListener { _, width, height ->
                    if (width > 0 && height > 0) onVideoSize(width, height)
                }
                setOnPreparedListener { preparedPlayer ->
                    prepared = true
                    if (preparedPlayer.videoWidth > 0 && preparedPlayer.videoHeight > 0) {
                        onVideoSize(preparedPlayer.videoWidth, preparedPlayer.videoHeight)
                    }
                    applyVolume(preparedPlayer)
                    applySeek(preparedPlayer)
                    applySpeed(preparedPlayer)
                }
                setOnCompletionListener {
                    // WOLF keeps the last frame until the picture is erased;
                    // do not hide or release here.
                    completed = true
                    wantPlaying = false
                    Log.i(TAG, "video completed slot=${request.slot} ${request.identity}")
                    onCompleted()
                }
                setOnErrorListener { _, what, extra ->
                    fail(what, extra, null)
                    true
                }
                prepareAsync()
            }
        }.getOrElse { error ->
            fail(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0, error)
            null
        }

    private fun applyVolume(current: MediaPlayer) {
        val volume = WolfVideo.volumeFactor(volumePercent)
        runCatching { current.setVolume(volume, volume) }
    }

    private fun applySeek(current: MediaPlayer) {
        val seek = pendingSeekMs ?: return
        pendingSeekMs = null
        runCatching {
            current.seekTo(seek.coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            if (completed && seek < current.duration) {
                completed = false
                wantPlaying = speedPercent > 0
            }
        }.onFailure {
            Log.w(TAG, "video seek failed slot=${request.slot} seekMs=$seek", it)
        }
    }

    private fun applySpeed(current: MediaPlayer) {
        val factor = WolfVideo.speedFactor(speedPercent)
        if (factor == null) {
            wantPlaying = false
            runCatching { if (current.isPlaying) current.pause() }
            return
        }
        wantPlaying = !completed
        if (factor != 1f) {
            // Some codecs reject non-1x rates; falling back to normal speed
            // keeps the video playing instead of erroring out.
            runCatching {
                current.playbackParams = PlaybackParams().setSpeed(factor)
            }.onFailure {
                Log.w(TAG, "video speed ${factor}x rejected slot=${request.slot}", it)
            }
        } else {
            runCatching { current.playbackParams = PlaybackParams().setSpeed(1f) }
        }
        resumeIfWanted()
    }

    private fun resumeIfWanted() {
        val current = player ?: return
        if (!prepared || completed || failed || released || !surfaceAttached) return
        if (!wantPlaying) return
        runCatching { if (!current.isPlaying) current.start() }
            .onFailure { fail(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0, it) }
    }

    private fun fail(what: Int, extra: Int, cause: Throwable?) {
        if (failed || released) return
        failed = true
        wantPlaying = false
        Log.w(
            TAG,
            "video failed slot=${request.slot} ${request.identity} what=$what extra=$extra",
            cause,
        )
        runCatching { player?.release() }
        player = null
        onError(what, extra)
    }

    private companion object {
        const val TAG = "WolfVideo"
    }
}

private class ByteMediaDataSource(private val data: ByteArray) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= data.size || size <= 0) return -1
        if (offset < 0 || offset >= buffer.size) return -1
        val count = minOf(
            size.toLong(),
            data.size - position,
            (buffer.size - offset).toLong(),
        ).toInt()
        if (count <= 0) return -1
        System.arraycopy(data, position.toInt(), buffer, offset, count)
        return count
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() = Unit
}

/**
 * JNI access to the Rust Theora decoder (`theora_video.rs` in
 * `archive_jni.rs`). A session handle decodes one OGV stream frame by
 * frame into a caller-owned RGBA buffer; 0/null/-2 results degrade to
 * the audio-only fallback when the native library is unavailable or
 * the stream has no decodable Theora picture.
 */
object WolfTheoraNative {

    val isAvailable: Boolean
        get() = WolfNativeJni.tryCreate() != null

    /** Opens OGV bytes from an archive entry; 0 when undecodable. */
    fun openBytes(data: ByteArray): Long =
        if (isAvailable) nativeOpenBytes(data) else 0L

    /** Opens a loose OGV file, streamed from disk; 0 when undecodable. */
    fun openFile(path: String): Long =
        if (isAvailable) nativeOpenFile(path) else 0L

    /**
     * [width, height, fps numerator, fps denominator, duration ms
     * (-1 unknown), frame duration ms], or null for a dead handle.
     */
    fun info(handle: Long): LongArray? {
        if (!isAvailable || handle == 0L) return null
        val out = LongArray(6)
        return if (nativeInfo(handle, out)) out else null
    }

    /**
     * Decodes the next frame as packed RGBA into [buffer]; returns its
     * presentation time in ms, -1 at the end of the stream, -2 on error.
     */
    fun nextFrame(handle: Long, buffer: ByteArray): Long =
        if (isAvailable && handle != 0L) nativeNextFrame(handle, buffer) else -2L

    /** Seeks so the next frame is the one due at [ms]. */
    fun seek(handle: Long, ms: Long): Boolean =
        isAvailable && handle != 0L && nativeSeek(handle, ms)

    fun close(handle: Long) {
        if (isAvailable && handle != 0L) nativeClose(handle)
    }

    private external fun nativeOpenBytes(data: ByteArray): Long

    private external fun nativeOpenFile(path: String): Long

    private external fun nativeInfo(handle: Long, out: LongArray): Boolean

    private external fun nativeNextFrame(handle: Long, buffer: ByteArray): Long

    private external fun nativeSeek(handle: Long, ms: Long): Boolean

    private external fun nativeClose(handle: Long)
}

/**
 * Plays one OGV show with the runtime's Theora decoder: frames decode
 * on a worker thread into a reused Bitmap drawn to the surface, paced
 * by the stream's frame rate on one clock. The file's Vorbis/Opus
 * track decodes in Rust to WAV (the existing audio path) and plays on
 * a MediaPlayer started, seeked, sped up and looped from the same
 * clock, so picture and sound stay in step; a file without an audio
 * track, or one whose track does not decode, plays silent.
 *
 * Lifecycle mirrors the MediaPlayer controller: surface destruction
 * pauses in place and recreation resumes from the same position, a
 * finished non-looping video keeps its last frame, and release stops
 * the thread, the audio and the decoder session. Opening failure
 * reports [onError] before anything plays, so the host can fall back
 * to the audio track alone; a decode error mid-stream instead ends
 * the show like completion, keeping the last frame rather than
 * restarting the sound from zero.
 */
private class WolfTheoraController(
    private val request: WolfVideoRequest,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onCompleted: () -> Unit,
    private val onError: (Int, Int) -> Unit,
) : WolfVideoPlayerController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = java.lang.Object()

    @Volatile
    private var released = false

    @Volatile
    private var holder: SurfaceHolder? = null

    @Volatile
    private var surfaceReady = false

    @Volatile
    private var speedPercent = request.speedPercent

    @Volatile
    private var volumePercent = request.volumePercent

    @Volatile
    private var pendingSeekMs: Long? = request.seekMs

    @Volatile
    private var appliedControlRevision = request.controlRevision

    private var thread: Thread? = null

    override fun surfaceCreated(holder: SurfaceHolder) {
        this.holder = holder
        surfaceReady = true
        synchronized(lock) {
            if (thread == null && !released) {
                thread = Thread({ run() }, "WolfTheora-${request.slot}").apply {
                    isDaemon = true
                    start()
                }
            }
            lock.notifyAll()
        }
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        if (this.holder === holder) this.holder = null
        synchronized(lock) { lock.notifyAll() }
    }

    override fun applyControls(updated: WolfVideoRequest) {
        speedPercent = updated.speedPercent
        volumePercent = updated.volumePercent
        if (updated.controlRevision != appliedControlRevision) {
            appliedControlRevision = updated.controlRevision
            if (updated.seekMs != null) pendingSeekMs = updated.seekMs
        }
        synchronized(lock) { lock.notifyAll() }
    }

    override fun release() {
        released = true
        synchronized(lock) { lock.notifyAll() }
    }

    private fun run() {
        var handle = 0L
        var audio: MediaPlayer? = null
        var bitmap: Bitmap? = null
        var shownAnyFrame = false
        try {
            handle = when {
                request.file != null && request.file.isFile ->
                    WolfTheoraNative.openFile(request.file.canonicalPath)
                request.bytes?.isNotEmpty() == true ->
                    WolfTheoraNative.openBytes(request.bytes)
                else -> 0L
            }
            val info = if (handle != 0L) WolfTheoraNative.info(handle) else null
            if (handle == 0L || info == null) {
                failOpen()
                return
            }
            val width = info[0].toInt()
            val height = info[1].toInt()
            val frameDurationMs = info[5].coerceAtLeast(1L)
            if (width <= 0 || height <= 0) {
                failOpen()
                return
            }
            mainHandler.post { if (!released) onVideoSize(width, height) }
            val frameBuffer = ByteArray(width * height * 4)
            val frameBytes = ByteBuffer.wrap(frameBuffer)
            val frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = frameBitmap
            val paint = Paint().apply { isFilterBitmap = true }
            val destRect = Rect()
            var sizedHolder: SurfaceHolder? = null

            // The audio track decodes whole to WAV, as in the audio-only
            // fallback; starting the clock only once it is prepared
            // keeps the first frame and the first sound together.
            audio = prepareAudio()
            if (released) return

            var completed = false
            var completedNotified = false
            var pendingPtsMs: Long? = null
            var anchorMediaMs = 0L
            var anchorWallMs = SystemClock.elapsedRealtime()
            var appliedSpeedPercent = speedPercent
            var appliedVolumePercent = volumePercent
            var surfaceWasReady = surfaceReady

            fun positionMs(): Long = WolfVideo.mediaPositionMs(
                anchorMediaMs,
                anchorWallMs,
                SystemClock.elapsedRealtime(),
                WolfVideo.speedFactor(appliedSpeedPercent),
            )

            fun drawFrame() {
                val currentHolder = holder ?: return
                if (!surfaceReady) return
                frameBytes.position(0)
                frameBitmap.copyPixelsFromBuffer(frameBytes)
                runCatching {
                    if (sizedHolder !== currentHolder) {
                        sizedHolder = currentHolder
                        currentHolder.setFixedSize(width, height)
                    }
                    val canvas = currentHolder.lockCanvas() ?: return
                    try {
                        // Full-canvas dest: correct both at the fixed
                        // native size and while a resize is still pending.
                        destRect.set(0, 0, canvas.width, canvas.height)
                        canvas.drawBitmap(frameBitmap, null, destRect, paint)
                    } finally {
                        currentHolder.unlockCanvasAndPost(canvas)
                    }
                }
            }

            fun startAudioAt(mediaMs: Long) {
                val player = audio ?: return
                val factor = WolfVideo.speedFactor(appliedSpeedPercent) ?: return
                runCatching {
                    val duration = player.duration.toLong()
                    if (duration > 0 && mediaMs >= duration) {
                        if (player.isPlaying) player.pause()
                        return
                    }
                    player.seekTo(mediaMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
                    player.playbackParams = PlaybackParams().setSpeed(factor)
                    val volume = WolfVideo.volumeFactor(appliedVolumePercent)
                    player.setVolume(volume, volume)
                    if (!player.isPlaying) player.start()
                }.onFailure {
                    Log.w(TAG, "video audio start failed slot=${request.slot}", it)
                }
            }

            fun pauseAudio() {
                val player = audio ?: return
                runCatching { if (player.isPlaying) player.pause() }
            }

            // Initial seek (usually none) before the first frame, so a
            // show that starts mid-video does not flash frame zero.
            pendingSeekMs?.let { seek ->
                pendingSeekMs = null
                if (WolfTheoraNative.seek(handle, seek)) anchorMediaMs = seek
            }
            anchorWallMs = SystemClock.elapsedRealtime()
            if (surfaceReady && WolfVideo.speedFactor(appliedSpeedPercent) != null) {
                startAudioAt(anchorMediaMs)
            }

            while (!released) {
                // Surface pause/resume: freeze the clock where it was,
                // then re-anchor so the gap is not played as a jump.
                if (surfaceReady != surfaceWasReady) {
                    surfaceWasReady = surfaceReady
                    if (!surfaceReady) {
                        anchorMediaMs = positionMs()
                        anchorWallMs = SystemClock.elapsedRealtime()
                        pauseAudio()
                    } else {
                        anchorWallMs = SystemClock.elapsedRealtime()
                        if (shownAnyFrame) drawFrame()
                        if (!completed &&
                            WolfVideo.speedFactor(appliedSpeedPercent) != null
                        ) {
                            startAudioAt(anchorMediaMs)
                        }
                    }
                }

                pendingSeekMs?.let { seek ->
                    pendingSeekMs = null
                    if (WolfTheoraNative.seek(handle, seek)) {
                        completed = false
                        completedNotified = false
                        pendingPtsMs = null
                        anchorMediaMs = seek
                        anchorWallMs = SystemClock.elapsedRealtime()
                        // Show the seek target at once, even while paused.
                        val pts = WolfTheoraNative.nextFrame(handle, frameBuffer)
                        if (pts >= 0) {
                            shownAnyFrame = true
                            anchorMediaMs = pts
                            anchorWallMs = SystemClock.elapsedRealtime()
                            drawFrame()
                        } else if (pts == -1L) {
                            completed = true
                        }
                        if (surfaceReady && !completed &&
                            WolfVideo.speedFactor(appliedSpeedPercent) != null
                        ) {
                            startAudioAt(anchorMediaMs)
                        } else {
                            pauseAudio()
                        }
                    }
                }

                if (speedPercent != appliedSpeedPercent) {
                    anchorMediaMs = positionMs()
                    anchorWallMs = SystemClock.elapsedRealtime()
                    appliedSpeedPercent = speedPercent
                    if (surfaceReady && !completed &&
                        WolfVideo.speedFactor(appliedSpeedPercent) != null
                    ) {
                        startAudioAt(anchorMediaMs)
                    } else {
                        pauseAudio()
                    }
                }
                if (volumePercent != appliedVolumePercent) {
                    appliedVolumePercent = volumePercent
                    val volume = WolfVideo.volumeFactor(appliedVolumePercent)
                    runCatching { audio?.setVolume(volume, volume) }
                }

                if (completed || !surfaceReady ||
                    WolfVideo.speedFactor(appliedSpeedPercent) == null
                ) {
                    // Paused, finished (last frame stays up) or without a
                    // surface: wait for a control/surface change. The
                    // first frame still shows while paused at speed 0.
                    if (!shownAnyFrame && surfaceReady && !completed) {
                        val pts = WolfTheoraNative.nextFrame(handle, frameBuffer)
                        if (pts >= 0) {
                            shownAnyFrame = true
                            anchorMediaMs = pts
                            drawFrame()
                            continue
                        }
                        if (pts == -1L && !shownAnyFrame) {
                            failOpen()
                            return
                        }
                    }
                    waitForChange(50L)
                    continue
                }

                if (pendingPtsMs == null) {
                    when (val pts = WolfTheoraNative.nextFrame(handle, frameBuffer)) {
                        -1L -> {
                            if (!shownAnyFrame) {
                                failOpen()
                                return
                            }
                            if (request.loop && WolfTheoraNative.seek(handle, 0L)) {
                                anchorMediaMs = 0L
                                anchorWallMs = SystemClock.elapsedRealtime()
                                startAudioAt(0L)
                                continue
                            }
                            completed = true
                            pauseAudio()
                            Log.i(
                                TAG,
                                "video completed slot=${request.slot} ${request.identity}",
                            )
                            if (!completedNotified) {
                                completedNotified = true
                                mainHandler.post { if (!released) onCompleted() }
                            }
                            continue
                        }
                        -2L -> {
                            if (!shownAnyFrame) {
                                failOpen()
                                return
                            }
                            Log.w(
                                TAG,
                                "video decode error slot=${request.slot} " +
                                    "${request.identity}; keeping last frame",
                            )
                            completed = true
                            pauseAudio()
                            if (!completedNotified) {
                                completedNotified = true
                                mainHandler.post { if (!released) onCompleted() }
                            }
                            continue
                        }
                        else -> pendingPtsMs = pts
                    }
                }

                val pts = pendingPtsMs ?: continue
                val position = positionMs()
                when {
                    // More than a frame late (slow decode, long stall):
                    // drop to catch up instead of drifting behind audio.
                    position - pts > frameDurationMs && shownAnyFrame -> {
                        pendingPtsMs = null
                    }
                    pts <= position -> {
                        pendingPtsMs = null
                        shownAnyFrame = true
                        drawFrame()
                    }
                    else -> {
                        val factor = WolfVideo.speedFactor(appliedSpeedPercent) ?: 1f
                        val waitMs = ((pts - position) / factor).toLong()
                            .coerceIn(1L, 16L)
                        waitForChange(waitMs)
                    }
                }
                // Audio that ended early (shorter than the picture)
                // stays silent; nothing to resync until a seek or loop.
            }
        } catch (error: Throwable) {
            Log.w(TAG, "video failed slot=${request.slot} ${request.identity}", error)
            if (!released) {
                // Before the first frame the host can still fall back
                // to audio alone; after it, ending the show keeps the
                // last frame instead of restarting the sound.
                if (shownAnyFrame) {
                    mainHandler.post { if (!released) onCompleted() }
                } else {
                    mainHandler.post { if (!released) onError(0, 0) }
                }
            }
        } finally {
            runCatching { audio?.release() }
            if (handle != 0L) WolfTheoraNative.close(handle)
            runCatching { bitmap?.recycle() }
        }
    }

    /** Decodes and prepares the audio track; null when there is none. */
    private fun prepareAudio(): MediaPlayer? {
        val wav = when {
            request.file != null && request.file.isFile ->
                WolfArchiveNative.decodeAudioFileWav(request.file.canonicalPath)
            request.bytes?.isNotEmpty() == true ->
                WolfArchiveNative.decodeAudioWav(
                    request.bytes!!,
                    WolfAudioFiles.extensionOf(request.identity),
                )
            else -> null
        } ?: return null
        return runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                setDataSource(ByteMediaDataSource(wav))
                prepare()
            }
        }.getOrElse { error ->
            Log.w(TAG, "video audio prepare failed slot=${request.slot}", error)
            null
        }
    }

    private fun failOpen() {
        if (released) return
        Log.w(TAG, "video cannot decode slot=${request.slot} ${request.identity}")
        mainHandler.post { if (!released) onError(0, 0) }
    }

    private fun waitForChange(timeoutMs: Long) {
        synchronized(lock) {
            if (!released) runCatching { lock.wait(timeoutMs) }
        }
    }

    private companion object {
        const val TAG = "WolfVideo"
    }
}
