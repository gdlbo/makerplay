package io.github.gdlbo.makerplay.runtime.wolf

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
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
     * Android decodes WebM natively and some ports ship it; whether any of
     * these actually plays is decided by the device codecs (see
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
     * in a format Android usually cannot decode, best first: MP4 (H.264)
     * and WebM (VP8/VP9) play on typical devices; OGV (Theora), AVI and
     * MPG only where a device codec exists, so they rank last.
     */
    val FALLBACK_EXTENSIONS = listOf("mp4", "webm", "mpeg", "mpg", "avi", "ogv")

    /** True when a same-name MP4/WebM should win over the named file. */
    fun prefersFallback(fileName: String): Boolean =
        fileName.replace('\\', '/').substringAfterLast('/')
            .substringAfterLast('.', "")
            .lowercase() in setOf("ogv", "avi", "mpg", "mpeg")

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
 * Plays a video picture over the game surface with Android's MediaPlayer,
 * so the codecs are the platform's (H.264 MP4 and VP8/VP9 WebM where the
 * device provides them; OGV/Theora, AVI and MPG only when a device codec
 * exists). Position and zoom follow the picture slot in virtual game pixels.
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

    val controller = remember(request.generation) {
        WolfVideoController(
            request = request,
            onVideoSize = { width, height ->
                videoWidth = width
                videoHeight = height
            },
            onCompleted = { onCompleted(request) },
            onError = { what, extra ->
                failed = true
                onError(request, what, extra)
            },
        )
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

/**
 * Owns one MediaPlayer for one video show. All calls arrive on the main
 * thread (surface callbacks and Compose effects), so no locking is needed.
 */
private class WolfVideoController(
    private val request: WolfVideoRequest,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onCompleted: () -> Unit,
    private val onError: (Int, Int) -> Unit,
) : SurfaceHolder.Callback {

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

    fun applyControls(updated: WolfVideoRequest) {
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

    fun release() {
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
