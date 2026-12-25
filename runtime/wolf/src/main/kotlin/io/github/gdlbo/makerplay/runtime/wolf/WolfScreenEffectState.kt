package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand

/**
 * Screen tone and transition state for opcodes 151 and 160-162.
 *
 * 151 sets the screen colour tone: per-channel percent values where 100 is
 * neutral and 0..200 is the documented range, reached over a frame count
 * (0 snaps). A flash holds the tone for its frame count and then restores
 * the previous tone instead of keeping it. The channel math is the same
 * additive `(value - 100) * 2.55` correction pictures use
 * ([PictureBlend.engineColourChannel]), so 0 is black and 200 is white.
 *
 * 160 selects the transition (mask id plus timing, the layout the Rust
 * decoder established from `GamePro.exe` sub_A1F130: duration in params[2]
 * when present, otherwise the low half of params[1], whose 0x10000 bit is
 * a flag), 161 captures the frame currently on screen, and 162 crossfades
 * from that capture to the live frame over the selected duration. Mask
 * graphics themselves are not loaded, so every mask degrades to the same
 * crossfade; mask -2 reuses the previously selected mask. Executing
 * without a capture fades in from black.
 *
 * The exact 151 parameter layout is not recorded in this codebase, so
 * [decodeTone] accepts the shapes the surrounding commands use —
 * `[r, g, b, frames, flash?]` and `[options, frames, r, g, b, flash?]` —
 * and rejects anything whose colour
 * channels fall outside 0..200 rather than tinting the screen with a
 * misread value. An unrecognised shape leaves the tone unchanged.
 *
 * Pure state plus an in-place RGBA pass, so it is unit-testable without a
 * surface. [tick] advances one logical frame; the host calls it once per
 * game-loop iteration and recomposes while [isAnimating].
 */
class WolfScreenEffectState {

    data class Tone(val red: Int, val green: Int, val blue: Int) {
        companion object {
            val NEUTRAL = Tone(100, 100, 100)
        }
    }

    /** A captured frame for the transition crossfade. */
    data class Snapshot(val rgba: ByteArray, val width: Int, val height: Int) {
        override fun equals(other: Any?): Boolean =
            other is Snapshot && width == other.width && height == other.height &&
                rgba.contentEquals(other.rgba)

        override fun hashCode(): Int = 31 * width + height
    }

    data class TransitionConfig(val maskId: Int, val durationFrames: Int, val flag: Boolean)

    /** Decoded 151 request. */
    data class ToneRequest(val tone: Tone, val frames: Int, val flash: Boolean)

    var tone: Tone = Tone.NEUTRAL
        private set

    var transitionConfig: TransitionConfig? = null
        private set

    /** Monotonic change counter; the renderer recomposes when it advances. */
    var version: Long = 0L
        private set

    private var toneFrom: Tone = Tone.NEUTRAL
    private var toneTo: Tone = Tone.NEUTRAL
    private var toneFramesLeft: Int = 0
    private var toneFramesTotal: Int = 0

    private var flashFramesLeft: Int = 0
    private var flashRevertTo: Tone = Tone.NEUTRAL

    private var snapshot: Snapshot? = null
    private var prepared: Boolean = false
    private var transitionFramesLeft: Int = 0
    private var transitionFramesTotal: Int = 0

    val isAnimating: Boolean
        @Synchronized get() =
            toneFramesLeft > 0 || flashFramesLeft > 0 || transitionFramesLeft > 0

    /** True when [applyToFrame] would change pixels (tone or transition). */
    val isActive: Boolean
        @Synchronized get() = tone != Tone.NEUTRAL || transitionFramesLeft > 0

    /**
     * Applies one 151/160/161/162 command. [capture] supplies the frame
     * currently on screen for 161 and is only called for that opcode.
     * Returns true when the command was recognised, even if it degraded
     * (unknown 151 shape, instant transition).
     */
    @Synchronized
    fun apply(command: EventCommand, capture: () -> Snapshot? = { null }): Boolean {
        when (command.commandType) {
            151 -> {
                val request = decodeTone(command.params) ?: return true
                startTone(request)
            }
            160 -> {
                val decoded = decodeTransition(command.params) ?: return true
                val maskId = if (decoded.maskId == MASK_REUSE) {
                    transitionConfig?.maskId ?: MASK_FADE
                } else {
                    decoded.maskId
                }
                transitionConfig = decoded.copy(maskId = maskId)
            }
            161 -> {
                snapshot = capture()
                prepared = true
            }
            162 -> startTransition()
            else -> return false
        }
        version++
        return true
    }

    /** Advances tone, flash and transition by one frame. True when changed. */
    @Synchronized
    fun tick(): Boolean {
        var changed = false
        if (toneFramesLeft > 0) {
            toneFramesLeft--
            val done = toneFramesTotal - toneFramesLeft
            tone = if (toneFramesLeft == 0) {
                toneTo
            } else {
                Tone(
                    lerp(toneFrom.red, toneTo.red, done, toneFramesTotal),
                    lerp(toneFrom.green, toneTo.green, done, toneFramesTotal),
                    lerp(toneFrom.blue, toneTo.blue, done, toneFramesTotal),
                )
            }
            changed = true
        }
        if (flashFramesLeft > 0) {
            flashFramesLeft--
            if (flashFramesLeft == 0) tone = flashRevertTo
            changed = true
        }
        if (transitionFramesLeft > 0) {
            transitionFramesLeft--
            if (transitionFramesLeft == 0) {
                snapshot = null
                prepared = false
            }
            changed = true
        }
        if (changed) version++
        return changed
    }

    /** Back to neutral tone and no transition (new session, not map change). */
    @Synchronized
    fun reset() {
        tone = Tone.NEUTRAL
        toneFrom = Tone.NEUTRAL
        toneTo = Tone.NEUTRAL
        toneFramesLeft = 0
        toneFramesTotal = 0
        flashFramesLeft = 0
        snapshot = null
        prepared = false
        transitionFramesLeft = 0
        transitionFramesTotal = 0
        transitionConfig = null
        version++
    }

    /**
     * Applies the current tone, then the transition crossfade, to an RGBA
     * frame in place. Alpha is left alone. A snapshot of a different size
     * is sampled nearest-neighbour; no snapshot means fade from black.
     */
    fun applyToFrame(rgba: ByteArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || rgba.size < width * height * 4) return
        // Capture the render parameters under the lock, blend outside it:
        // the composer runs off the game loop and must not stall tick().
        val currentTone: Tone
        val from: Snapshot?
        val transitionAlpha: Int // 0..255 live-frame weight, -1 = no transition
        synchronized(this) {
            currentTone = tone
            from = snapshot
            transitionAlpha = if (transitionFramesLeft > 0 && transitionFramesTotal > 0) {
                (transitionFramesTotal - transitionFramesLeft) * 255 / transitionFramesTotal
            } else {
                -1
            }
        }
        if (currentTone != Tone.NEUTRAL) {
            val dr = PictureBlend.engineColourChannel(currentTone.red)
            val dg = PictureBlend.engineColourChannel(currentTone.green)
            val db = PictureBlend.engineColourChannel(currentTone.blue)
            var i = 0
            val end = width * height * 4
            while (i < end) {
                rgba[i] = clampByte((rgba[i].toInt() and 0xFF) + dr)
                rgba[i + 1] = clampByte((rgba[i + 1].toInt() and 0xFF) + dg)
                rgba[i + 2] = clampByte((rgba[i + 2].toInt() and 0xFF) + db)
                i += 4
            }
        }
        if (transitionAlpha in 0..254) {
            val live = transitionAlpha
            val held = 255 - live
            var i = 0
            for (y in 0 until height) {
                val sy = if (from != null && from.height > 0) y * from.height / height else 0
                for (x in 0 until width) {
                    val src = if (from != null && from.width > 0 && from.height > 0) {
                        val sx = x * from.width / width
                        val j = (sy * from.width + sx) * 4
                        if (j + 2 < from.rgba.size) j else -1
                    } else {
                        -1
                    }
                    for (channel in 0..2) {
                        val heldValue = if (src >= 0) from!!.rgba[src + channel].toInt() and 0xFF else 0
                        val liveValue = rgba[i + channel].toInt() and 0xFF
                        rgba[i + channel] = ((heldValue * held + liveValue * live) / 255).toByte()
                    }
                    i += 4
                }
            }
        }
    }

    private fun startTone(request: ToneRequest) {
        flashFramesLeft = 0
        if (request.flash) {
            if (request.frames <= 0) return // a zero-frame flash is never seen
            flashRevertTo = tone
            tone = request.tone
            toneFrom = request.tone
            toneTo = request.tone
            toneFramesLeft = 0
            toneFramesTotal = 0
            flashFramesLeft = request.frames
            return
        }
        toneFrom = tone
        toneTo = request.tone
        toneFramesTotal = request.frames
        toneFramesLeft = request.frames
        if (request.frames <= 0) tone = request.tone
    }

    private fun startTransition() {
        val duration = transitionConfig?.durationFrames ?: 0
        if (duration <= 0) {
            // Instant: the live frame replaces the capture immediately.
            snapshot = null
            prepared = false
            transitionFramesLeft = 0
            transitionFramesTotal = 0
            return
        }
        if (!prepared) snapshot = null // fade in from black
        prepared = false
        transitionFramesTotal = duration
        transitionFramesLeft = duration
    }

    companion object {
        const val MASK_FADE: Int = -1
        const val MASK_REUSE: Int = -2
        const val MAX_FRAMES: Int = 100_000

        private fun lerp(from: Int, to: Int, done: Int, total: Int): Int =
            from + (to - from) * done / total

        private fun clampByte(value: Int): Byte = value.coerceIn(0, 255).toByte()

        private fun frames(raw: Int): Int = raw.coerceIn(0, MAX_FRAMES)

        private fun colour(raw: Int): Boolean = raw in 0..200

        /**
         * Decodes 151 parameters, or null for a shape that cannot be a
         * tone (channels outside 0..200). See the class doc for shapes.
         */
        fun decodeTone(params: IntArray): ToneRequest? {
            // Five words are ambiguous: [r, g, b, frames, flash] against
            // [options, frames, r, g, b]. A flash flag is 0/1, so a last
            // word above 1 can only be the blue channel of the second
            // shape; six words are always the second shape.
            val optionsShape = params.size >= 6 ||
                (params.size == 5 && params[4] > 1)
            if (!optionsShape && params.size >= 3 &&
                colour(params[0]) && colour(params[1]) && colour(params[2])
            ) {
                return ToneRequest(
                    tone = Tone(params[0], params[1], params[2]),
                    frames = frames(params.getOrElse(3) { 0 }),
                    flash = (params.getOrElse(4) { 0 }) != 0,
                )
            }
            // [options, frames, r, g, b, flash?]
            if (params.size >= 5 && colour(params[2]) && colour(params[3]) && colour(params[4])) {
                return ToneRequest(
                    tone = Tone(params[2], params[3], params[4]),
                    frames = frames(params[1]),
                    flash = (params.getOrElse(5) { 0 }) != 0,
                )
            }
            return null
        }

        /**
         * Decodes 160 parameters with the Rust decoder's layout. A lone
         * mask word is accepted as an instant transition rather than
         * failing the event.
         */
        fun decodeTransition(params: IntArray): TransitionConfig? {
            if (params.isEmpty()) return null
            if (params.size == 1) return TransitionConfig(params[0], 0, false)
            return TransitionConfig(
                maskId = params[0],
                durationFrames = frames(params.getOrElse(2) { params[1] and 0xFFFF }),
                flag = params[1] and 0x10000 != 0,
            )
        }
    }
}
