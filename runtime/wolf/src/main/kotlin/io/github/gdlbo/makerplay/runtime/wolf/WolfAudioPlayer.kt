package io.github.gdlbo.makerplay.runtime.wolf

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Pure gain/pitch/fade arithmetic, kept separate so it is host-testable. */
object WolfAudioMath {
    fun clampVolume(volume: Float): Float =
        if (volume.isNaN()) 0f else volume.coerceIn(0f, 1f)

    /** Resample-style pitch: 1.0 is native, 2.0 an octave up and twice as fast. */
    fun clampPitch(pitch: Float): Float =
        if (pitch.isNaN() || pitch <= 0f) 1f else pitch.coerceIn(0.25f, 4f)

    fun fadeVolume(from: Float, to: Float, elapsedMs: Long, durationMs: Long): Float {
        if (durationMs <= 0L) return clampVolume(to)
        val fraction = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        return clampVolume(from + (to - from) * fraction)
    }
}

/**
 * Which same-base-name file plays when a game names one format but the
 * deployment ships another. MediaPlayer decodes Ogg/Vorbis and Ogg/Opus
 * (Android 5+; the app requires Android 12+), MP3, WAV, AAC/M4A and FLAC;
 * AIFF and an OGV's audio track go through the Rust decoders to WAV;
 * the OGV picture itself decodes in Rust too (see WolfTheoraController).
 * WMA has no decoder on Android or in the runtime, so a `.wma` name
 * ranks below every decodable sibling and only plays when its content
 * was renamed from a decodable format.
 */
object WolfAudioFiles {
    /** Decodable extensions, best first; mirrors the Rust mixer's list. */
    val EXTENSIONS = listOf(
        "ogg", "opus", "mp3", "wav", "flac", "m4a", "aac",
        "mid", "midi", "oga", "aiff", "aif", "ogv",
    )

    private val UNDECODABLE = setOf("wma", "asf", "wmv")

    fun extensionOf(fileName: String): String =
        fileName.replace('\\', '/').substringAfterLast('/')
            .substringAfterLast('.', "")
            .lowercase()

    /**
     * Orders [entries] (file names in one folder) for a request naming
     * [requestedName]: the exact name first when it can decode, then
     * same-base-name siblings by [EXTENSIONS] rank, then the exact name
     * when it cannot decode, then anything else sharing the base name.
     * Entries with a different base name are dropped.
     */
    fun rank(entries: List<String>, requestedName: String): List<String> {
        val requested = requestedName.replace('\\', '/').substringAfterLast('/')
        val base = requested.substringBeforeLast('.').lowercase()
        val siblings = entries.filter {
            it.substringBeforeLast('.').lowercase() == base
        }
        fun rankOf(entry: String): Int {
            val exact = entry.equals(requested, ignoreCase = true)
            val extension = extensionOf(entry)
            return when {
                exact && extension !in UNDECODABLE -> 0
                extension in EXTENSIONS -> 1 + EXTENSIONS.indexOf(extension)
                exact -> 100
                else -> 101
            }
        }
        return siblings.sortedWith(compareBy({ rankOf(it) }, { it.lowercase() }))
    }
}

/**
 * Channel-aware BGM/SE playback for the WOLF runtime, mirroring the Rust
 * `AudioMixer`: channels 0 and 1 hold one looping voice each (a new request
 * replaces it, crossfading when it carries a fade; a repeat of the same file
 * is deduplicated and only retargets gain/frequency), channel 2 stacks
 * one-shot voices up to a cap, past which the oldest one-shot is stolen.
 * Stop and play requests fade over a frame count driven by [tick], which
 * the game loop calls once per frame; a fade completes in exactly that many
 * ticks, interpolating from the gain reached so far. Volume and frequency
 * are percents from the sound resource, clamped to the ranges MediaPlayer
 * accepts (gain 0..1, pitch 0.25..4 with invalid values native); frequency
 * scales speed and pitch together, like the Rust side scaling the sample
 * rate. Failures degrade to no-op — a missing or unsupported file must
 * never crash playback, and a failed voice is dropped so a later request
 * retries instead of being deduplicated away.
 */
class WolfAudioPlayer {

    private class Voice(
        val channel: Int,
        val player: MediaPlayer,
        val identity: String,
        val looping: Boolean,
        var frequencyPercent: Int,
        var gain: Float,
        var fadeFrom: Float = gain,
        var fadeTo: Float = gain,
        var fadeTotal: Int = 0,
        var fadeRemaining: Int = 0,
        var removeAtFadeEnd: Boolean = false,
        val seekMs: Int = 0,
        var delayRemaining: Int = 0,
        val loopPointMs: Int = 0,
        var prepared: Boolean = false,
        /** System-database entry, -1 for a filename request. */
        val resourceId: Int = -1,
    )

    private val voices = ArrayList<Voice>()

    /** A looping channel's live voice, for saves. [identity] is the file
     *  path or archive identity the request resolved to. */
    data class LoopingVoice(
        val channel: Int, val identity: String, val volumePercent: Int,
        val frequencyPercent: Int, val positionMs: Int,
    )

    /** Current (not fading-out) looping voices on channels 0 and 1. */
    @Synchronized
    fun loopingVoices(): List<LoopingVoice> = voices
        .filter { it.looping && !it.removeAtFadeEnd && it.channel in 0..1 }
        .map { voice ->
            LoopingVoice(
                channel = voice.channel,
                identity = voice.identity,
                volumePercent = (voice.fadeTo * 100).toInt().coerceIn(0, 100),
                frequencyPercent = voice.frequencyPercent,
                positionMs = runCatching { voice.player.currentPosition }.getOrDefault(0)
                    .coerceAtLeast(0),
            )
        }

    /**
     * 124 BGM/BGS query state for a looping channel: database row
     * (-1 for a filename request or silence), playhead and track
     * length in milliseconds.
     */
    @Synchronized
    fun channelState(channel: Int): Triple<Int, Int, Int> {
        val voice = voices.lastOrNull {
            it.channel == channel && it.looping && !it.removeAtFadeEnd
        } ?: return Triple(-1, 0, 0)
        val position = runCatching { voice.player.currentPosition }.getOrDefault(0)
            .coerceAtLeast(0)
        val duration = runCatching { voice.player.duration }.getOrDefault(0)
            .coerceAtLeast(0)
        return Triple(voice.resourceId, position, duration)
    }

    /** Plays [request] from a loose file; a stop request stops its channel. */
    @Synchronized
    fun play(request: WolfSoundRequest, file: File, seekMs: Int = 0) {
        if (request.isStop) {
            stopChannel(request.channel, request.fadeFrames)
            return
        }
        if (!file.isFile) return
        start(request, file.canonicalPath, seekMs) { it.setDataSource(file.canonicalPath) }
    }

    /**
     * Plays [request] from memory (an archive entry, or MIDI rendered to WAV
     * by the Rust synth). [identity] deduplicates repeat looping requests.
     */
    @Synchronized
    fun playBytes(request: WolfSoundRequest, identity: String, data: ByteArray, seekMs: Int = 0) {
        if (request.isStop) {
            stopChannel(request.channel, request.fadeFrames)
            return
        }
        if (data.isEmpty()) return
        start(request, identity, seekMs) { it.setDataSource(ByteMediaDataSource(data)) }
    }

    /**
     * Stops every voice on [channel]: at once when [fadeFrames] is 0, else
     * fading the current gain to silence over that many [tick] frames.
     */
    @Synchronized
    fun stopChannel(channel: Int, fadeFrames: Int) {
        if (fadeFrames <= 0) {
            voices.filter { it.channel == channel }.forEach { releaseVoice(it) }
            voices.removeAll { it.channel == channel }
            return
        }
        for (voice in voices) {
            if (voice.channel == channel) fadeOut(voice, fadeFrames)
        }
    }

    /** Advances every running fade by one frame. */
    @Synchronized
    fun tick() {
        val iterator = voices.iterator()
        while (iterator.hasNext()) {
            val voice = iterator.next()
            if (voice.delayRemaining > 0) {
                voice.delayRemaining--
                if (voice.delayRemaining == 0 && voice.prepared) {
                    if (voice.seekMs > 0) {
                        runCatching { voice.player.seekTo(voice.seekMs) }
                    }
                    runCatching { voice.player.start() }.onFailure {
                        releaseVoice(voice)
                        iterator.remove()
                    }
                }
                continue
            }
            if (voice.looping && voice.loopPointMs > 0) {
                // MediaPlayer looping wraps to 0, so a loop point is
                // honoured by seeking back near the end instead.
                val duration = runCatching { voice.player.duration }.getOrDefault(0)
                val position = runCatching { voice.player.currentPosition }.getOrDefault(0)
                if (duration > 0 && position >= duration - 100 &&
                    position > voice.loopPointMs
                ) {
                    runCatching { voice.player.seekTo(voice.loopPointMs) }
                }
            }
            if (voice.fadeRemaining <= 0) {
                if (voice.removeAtFadeEnd) {
                    releaseVoice(voice)
                    iterator.remove()
                }
                continue
            }
            voice.fadeRemaining--
            voice.gain = WolfAudioMath.clampVolume(
                wolfSoundFadeGain(
                    voice.fadeFrom,
                    voice.fadeTo,
                    voice.fadeTotal,
                    voice.fadeRemaining,
                ),
            )
            if (voice.fadeRemaining == 0 && voice.removeAtFadeEnd) {
                releaseVoice(voice)
                iterator.remove()
            } else {
                runCatching { voice.player.setVolume(voice.gain, voice.gain) }
            }
        }
    }

    fun playBgm(file: File, volume: Float = 1f, pitch: Float = 1f, fadeMs: Long = 0L) {
        if (!file.isFile) return
        play(fileRequest(channel = 0, path = file.path, volume, pitch, fadeMs), file)
    }

    /** Stops both looping channels, optionally fading out over [fadeMs]. */
    fun stopBgm(fadeMs: Long = 0L) {
        val fadeFrames = fadeMsToFrames(fadeMs)
        stopChannel(0, fadeFrames)
        stopChannel(1, fadeFrames)
    }

    /** Fire-and-forget sound effect; each call uses an isolated player. */
    fun playSe(file: File, volume: Float = 1f, pitch: Float = 1f) {
        if (!file.isFile) return
        play(fileRequest(channel = 2, path = file.path, volume, pitch, fadeMs = 0L), file)
    }

    /**
     * Plays BGM held in memory (an archive entry, or MIDI rendered to WAV
     * by the Rust synth). [identity] deduplicates repeat requests.
     */
    fun playBgmBytes(
        identity: String,
        data: ByteArray,
        volume: Float = 1f,
        pitch: Float = 1f,
        fadeMs: Long = 0L,
    ) {
        playBytes(fileRequest(channel = 0, path = identity, volume, pitch, fadeMs), identity, data)
    }

    /** Fire-and-forget sound effect from memory; see [playBgmBytes]. */
    fun playSeBytes(data: ByteArray, volume: Float = 1f, pitch: Float = 1f) {
        playBytes(fileRequest(channel = 2, path = "", volume, pitch, fadeMs = 0L), "", data)
    }

    @Synchronized
    fun release() {
        voices.forEach { releaseVoice(it) }
        voices.clear()
    }

    private fun fileRequest(
        channel: Int,
        path: String,
        volume: Float,
        pitch: Float,
        fadeMs: Long,
    ) = WolfSoundRequest(
        channel = channel,
        resourceId = -1,
        dataPath = path,
        volumePercent = (WolfAudioMath.clampVolume(volume) * 100).roundToInt(),
        frequencyPercent = (WolfAudioMath.clampPitch(pitch) * 100).roundToInt(),
        fadeFrames = fadeMsToFrames(fadeMs),
        looping = channel < 2,
    )

    /**
     * Millisecond fades from the plain BGM/SE entry points run on the same
     * frame clock as resource fades, at the nominal 60 fps the loop ticks.
     */
    private fun fadeMsToFrames(fadeMs: Long): Int =
        if (fadeMs <= 0L) 0 else ceil(fadeMs * 60.0 / 1000.0).toInt().coerceAtLeast(1)

    private fun fadeOut(voice: Voice, fadeFrames: Int) {
        voice.fadeFrom = voice.gain
        voice.fadeTo = 0f
        voice.fadeTotal = fadeFrames
        voice.fadeRemaining = fadeFrames
        voice.removeAtFadeEnd = true
    }

    private fun start(
        request: WolfSoundRequest,
        identity: String,
        seekMs: Int = 0,
        setDataSource: (MediaPlayer) -> Unit,
    ) {
        // MediaPlayer gain is 0..1; a corrupt percent clamps instead of
        // rejecting the request and leaving the previous track playing.
        val targetGain = WolfAudioMath.clampVolume(request.volumePercent / 100f)
        val effectiveSeekMs = if (seekMs > 0) seekMs else request.startMs
        if (request.looping && request.startMs <= 0) {
            val existing = dedupeTarget(request.channel, identity)
            if (existing != null) {
                if (seekMs > 0) runCatching { existing.player.seekTo(seekMs) }
                // Already playing this file: retarget gain/frequency and
                // honour a fade-in instead of restarting the track. This
                // also revives a voice fading out from a stop request.
                existing.frequencyPercent = request.frequencyPercent
                applyFrequency(existing.player, request.frequencyPercent)
                existing.removeAtFadeEnd = false
                if (request.fadeFrames > 0) {
                    existing.fadeFrom = existing.gain
                    existing.fadeTo = targetGain
                    existing.fadeTotal = request.fadeFrames
                    existing.fadeRemaining = request.fadeFrames
                } else {
                    existing.fadeRemaining = 0
                    existing.gain = targetGain
                    runCatching { existing.player.setVolume(targetGain, targetGain) }
                }
                return
            }
            // Replace the channel's previous looping voice; with a fade it
            // crossfades out instead of cutting, and voices already fading
            // out keep their own fade. Without a fade the channel's
            // looping voices, fading tails included, are cut at once.
            if (request.fadeFrames > 0) {
                voices.filter {
                    it.channel == request.channel && it.looping && !it.removeAtFadeEnd
                }.forEach { fadeOut(it, request.fadeFrames) }
            } else {
                val previous = voices.filter {
                    it.channel == request.channel && it.looping
                }
                previous.forEach { releaseVoice(it) }
                voices.removeAll(previous)
            }
        }
        enforceCaps(request.looping)
        var created: Voice? = null
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(
                        if (request.looping) {
                            AudioAttributes.CONTENT_TYPE_MUSIC
                        } else {
                            AudioAttributes.CONTENT_TYPE_SONIFICATION
                        },
                    )
                    .build(),
            )
            setDataSource(player)
            player.isLooping = request.looping && request.loopPointMs <= 0
            val initialGain = if (request.fadeFrames > 0) 0f else targetGain
            player.setVolume(initialGain, initialGain)
            val voice = Voice(
                channel = request.channel,
                player = player,
                identity = identity,
                looping = request.looping,
                frequencyPercent = request.frequencyPercent,
                gain = initialGain,
                fadeFrom = initialGain,
                fadeTo = targetGain,
                fadeTotal = if (request.fadeFrames > 0) request.fadeFrames else 0,
                fadeRemaining = if (request.fadeFrames > 0) request.fadeFrames else 0,
                seekMs = effectiveSeekMs,
                delayRemaining = request.delayFrames.coerceAtLeast(0),
                loopPointMs = request.loopPointMs.coerceAtLeast(0),
                resourceId = request.resourceId,
            )
            created = voice
            // Listeners before prepareAsync: registering after it races the
            // prepared callback and can leave the player silent forever.
            player.setOnCompletionListener {
                synchronized(this) {
                    if (voice.looping && voice.loopPointMs > 0 && voice in voices) {
                        val completed = it
                        runCatching {
                            completed.seekTo(voice.loopPointMs)
                            completed.start()
                        }.onFailure {
                            voices.remove(voice)
                            runCatching { completed.release() }
                        }
                    } else {
                        voices.remove(voice)
                        runCatching { it.release() }
                    }
                }
            }
            player.setOnErrorListener { failed, _, _ ->
                synchronized(this) {
                    voices.remove(voice)
                    runCatching { failed.release() }
                }
                true
            }
            player.setOnPreparedListener {
                synchronized(this) {
                    // Stopped, replaced or stolen while preparing: the
                    // player is already released and must not start.
                    if (voice !in voices) return@setOnPreparedListener
                    // start() must wait for prepare; calling it on a
                    // not-yet-prepared player throws INVALID_OPERATION
                    // (-38). Playback params are only accepted from the
                    // prepared state on, so frequency applies here (and on
                    // retarget, where the player is usually prepared).
                    applyFrequency(it, voice.frequencyPercent)
                    voice.prepared = true
                    if (voice.delayRemaining > 0) return@setOnPreparedListener
                    if (voice.seekMs > 0) runCatching { it.seekTo(voice.seekMs) }
                    runCatching { it.start() }.onFailure {
                        voices.remove(voice)
                        runCatching { voice.player.release() }
                    }
                }
            }
            voices.add(voice)
            player.prepareAsync()
        }.onFailure {
            created?.let { voice ->
                voices.remove(voice)
                runCatching { voice.player.release() }
            }
        }
    }

    /**
     * The looping voice a repeat request retargets: the channel's current
     * voice with this identity, or a fading-out one when no current voice
     * has taken its place yet (reviving it after a stop fade). When a
     * different track is already current, the fading voice is left to die
     * and the request starts fresh.
     */
    private fun dedupeTarget(channel: Int, identity: String): Voice? {
        val matches = voices.filter {
            it.channel == channel && it.looping && it.identity == identity
        }
        matches.firstOrNull { !it.removeAtFadeEnd }?.let { return it }
        val hasCurrent = voices.any {
            it.channel == channel && it.looping && !it.removeAtFadeEnd
        }
        return if (hasCurrent) null else matches.firstOrNull()
    }

    /**
     * Bounds live MediaPlayers: one-shots past [MAX_SE_VOICES] steal the
     * oldest one-shot, and total voices past [MAX_VOICES] (stacked
     * crossfades) steal one-shots first, then fading voices, then oldest.
     */
    private fun enforceCaps(looping: Boolean) {
        if (!looping) {
            while (voices.count { !it.looping } >= MAX_SE_VOICES) {
                stealOldest { !it.looping }
            }
        }
        while (voices.size >= MAX_VOICES) {
            if (!stealOldest { !it.looping } && !stealOldest { it.removeAtFadeEnd }) {
                stealOldest { true }
            }
        }
    }

    private fun stealOldest(predicate: (Voice) -> Boolean): Boolean {
        val victim = voices.firstOrNull(predicate) ?: return false
        voices.remove(victim)
        releaseVoice(victim)
        return true
    }

    private fun applyFrequency(player: MediaPlayer, frequencyPercent: Int) {
        // Always applied, including back to 100: skipping native would
        // leave a previous pitch in place. Speed and pitch together
        // reproduce the Rust sample-rate scaling; devices that reject the
        // pair may still accept speed alone.
        val factor = WolfAudioMath.clampPitch(frequencyPercent / 100f)
        runCatching {
            player.playbackParams = PlaybackParams().setSpeed(factor).setPitch(factor)
        }.recoverCatching {
            player.playbackParams = PlaybackParams().setSpeed(factor)
        }
    }

    private fun releaseVoice(voice: Voice) {
        runCatching { voice.player.stop() }
        runCatching { voice.player.release() }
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

    companion object {
        /**
         * Channel for a video picture's audio-only fallback, apart from
         * the BGM channels (0, 1) and one-shot SE (2) so it neither
         * replaces BGM nor is stolen by sound effects.
         */
        const val VIDEO_AUDIO_CHANNEL = 3

        /** Simultaneous one-shot voices; the oldest is stolen past this. */
        private const val MAX_SE_VOICES = 16

        /** Simultaneous voices overall, mirroring the Rust mixer cap. */
        private const val MAX_VOICES = 32
    }
}
