package io.github.gdlbo.makerplay.runtime.wolf

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import java.io.File

/**
 * Minimal BGM/SE playback for the WOLF runtime (milestone 7): loops BGM from
 * the deployment's media folders or `.wolf` archives via MediaPlayer. Failures degrade to no-op —
 * a missing or unsupported file must never crash playback.
 */
class WolfAudioPlayer {

    private var bgm: MediaPlayer? = null
    private var currentBgmPath: String? = null

    fun playBgm(file: File, volume: Float = 1.0f) {
        if (!file.isFile) return
        if (currentBgmPath == file.canonicalPath) return // already playing
        stopBgm()
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            player.setDataSource(file.canonicalPath)
            player.isLooping = true
            player.setVolume(volume, volume)
            player.prepareAsync()
            player.setOnPreparedListener { it.start() }
            bgm = player
            currentBgmPath = file.canonicalPath
        }
    }

    fun stopBgm() {
        runCatching {
            bgm?.stop()
            bgm?.release()
        }
        bgm = null
        currentBgmPath = null
    }

    /** Fire-and-forget sound effect; each call uses an isolated player. */
    fun playSe(file: File, volume: Float = 1.0f) {
        if (!file.isFile) return
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(file.canonicalPath)
            player.setVolume(volume, volume)
            player.setOnCompletionListener { it.release() }
            // start() must wait for prepare; calling it on a not-yet-prepared
            // player throws INVALID_OPERATION (-38).
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
        }
    }

    /**
     * Plays BGM held in memory (an archive entry, or MIDI rendered to WAV
     * by the Rust synth). [identity] deduplicates repeat requests.
     */
    fun playBgmBytes(identity: String, data: ByteArray, volume: Float = 1.0f) {
        if (data.isEmpty() || currentBgmPath == identity) return
        stopBgm()
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            player.setDataSource(ByteMediaDataSource(data))
            player.isLooping = true
            player.setVolume(volume, volume)
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
            bgm = player
            currentBgmPath = identity
        }
    }

    /** Fire-and-forget sound effect from memory; see [playBgmBytes]. */
    fun playSeBytes(data: ByteArray, volume: Float = 1.0f) {
        if (data.isEmpty()) return
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(ByteMediaDataSource(data))
            player.setVolume(volume, volume)
            player.setOnCompletionListener { it.release() }
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
        }
    }

    fun release() = stopBgm()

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
}
