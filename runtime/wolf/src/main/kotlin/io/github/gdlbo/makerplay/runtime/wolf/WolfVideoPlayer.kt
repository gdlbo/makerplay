package io.github.gdlbo.makerplay.runtime.wolf

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

/** A video picture currently shown by the Picture command. */
data class WolfVideoRequest(
    val slot: Int,
    /** Deployment-relative path; deduplicates repeat show commands. */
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
) {
    // ByteArray identity is enough: a new request object means a new show.
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

object WolfVideo {
    val EXTENSIONS = setOf("mp4", "ogv", "avi", "mpg", "mpeg", "webm")

    fun isVideoFile(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in EXTENSIONS

    /** WOLF loops video pictures whose file name contains `_loop.`. */
    fun isLooping(fileName: String): Boolean =
        fileName.substringAfterLast('/').contains("_loop.", ignoreCase = true)
}

/**
 * Plays a video picture over the game surface with Android's MediaPlayer,
 * so the codecs are the platform's (H.264 MP4 and Theora OGV where the
 * device provides them; AVI/MPG only when a device codec exists).
 * Position and zoom follow the picture slot in virtual game pixels.
 */
@Composable
fun WolfVideoOverlay(
    request: WolfVideoRequest,
    virtualWidth: Int,
    virtualHeight: Int,
    modifier: Modifier = Modifier,
) {
    var videoWidth by remember(request.identity) { mutableStateOf(0) }
    var videoHeight by remember(request.identity) { mutableStateOf(0) }
    var failed by remember(request.identity) { mutableStateOf(false) }
    if (failed) return

    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val scale = min(
            constraints.maxWidth.toFloat() / virtualWidth.coerceAtLeast(1),
            constraints.maxHeight.toFloat() / virtualHeight.coerceAtLeast(1),
        )
        val offsetX = (constraints.maxWidth - virtualWidth * scale) / 2f
        val offsetY = (constraints.maxHeight - virtualHeight * scale) / 2f
        val nativeWidth = if (videoWidth > 0) videoWidth else virtualWidth
        val nativeHeight = if (videoHeight > 0) videoHeight else virtualHeight
        val widthPx = nativeWidth * scale * request.zoom / 100f
        val heightPx = nativeHeight * scale * request.zoom / 100f
        val left = offsetX + request.x * scale - when (request.anchor) {
            1 -> widthPx / 2f // center
            3, 4 -> widthPx // right-anchored
            else -> 0f
        }
        val top = offsetY + request.y * scale - when (request.anchor) {
            1 -> heightPx / 2f
            2, 4 -> heightPx // bottom-anchored
            else -> 0f
        }
        val widthDp = with(density) { widthPx.toDp() }
        val heightDp = with(density) { heightPx.toDp() }

        AndroidView(
            modifier = Modifier
                .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                .size(widthDp.coerceAtLeast(1.dp), heightDp.coerceAtLeast(1.dp))
                .alpha(request.opacity.coerceIn(0, 255) / 255f),
            factory = { context ->
                SurfaceView(context).apply {
                    // Above the SDL media-overlay surface, below Compose UI.
                    setZOrderMediaOverlay(true)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        private var player: MediaPlayer? = null

                        override fun surfaceCreated(holder: SurfaceHolder) {
                            player = runCatching {
                                MediaPlayer().apply {
                                    setAudioAttributes(
                                        AudioAttributes.Builder()
                                            .setUsage(AudioAttributes.USAGE_GAME)
                                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                            .build(),
                                    )
                                    setDisplay(holder)
                                    when {
                                        request.file != null ->
                                            setDataSource(request.file.canonicalPath)
                                        request.bytes != null ->
                                            setDataSource(ByteMediaDataSource(request.bytes))
                                        else -> throw IllegalStateException("no video source")
                                    }
                                    isLooping = request.loop
                                    setOnVideoSizeChangedListener { _, width, height ->
                                        if (width > 0 && height > 0) {
                                            videoWidth = width
                                            videoHeight = height
                                        }
                                    }
                                    setOnErrorListener { _, _, _ ->
                                        failed = true
                                        true
                                    }
                                    setOnPreparedListener { it.start() }
                                    prepareAsync()
                                }
                            }.getOrElse {
                                failed = true
                                null
                            }
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) = Unit

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            runCatching {
                                player?.stop()
                                player?.release()
                            }
                            player = null
                        }
                    })
                }
            },
        )
    }
}

private class ByteMediaDataSource(private val data: ByteArray) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= data.size) return -1
        val count = minOf(size.toLong(), data.size - position).toInt()
        System.arraycopy(data, position.toInt(), buffer, offset, count)
        return count
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() = Unit
}
