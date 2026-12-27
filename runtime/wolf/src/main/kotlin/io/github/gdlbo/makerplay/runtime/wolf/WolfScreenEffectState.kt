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
 * 160 selects the transition: mask type in params[0], frame count in
 * the low 16 bits of params[1] with its 0x10000 bit as the editor's
 * wait flag, and the transfer mode in params[2] when present, where 2
 * goes through black (capture to black, then black to the live frame,
 * two phases of the same length). 161 captures the frame currently on
 * screen and 162 executes. One phase lasts `frames + 1` ticks on WOLF2
 * data and exactly `frames` (at least 1) on WOLF3 data. The executing
 * event locks for the whole transition with the wait flag, for the
 * to-black phase without it via black, and not at all otherwise; the
 * interpreter applies that lock from [TransitionConfig.eventLockTicks].
 * A non-negative mask id names an entry of system database type 11;
 * the host resolves it to a [MaskSource] and pixels reveal by the
 * mask's red level (256 levels, bright first) with a 64-level soft
 * edge. A missing entry image falls back to a procedural pattern
 * picked by the entry name, then by id. Mask -1 crossfades, selecting
 * mask -2 leaves the current selection untouched, and executing
 * without a capture blends in from black. Mirrors Rust
 * `screen_effect.rs`.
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

    data class TransitionConfig(
        val maskId: Int,
        /** Frame count from the low 16 bits of params[1]. */
        val durationFrames: Int,
        /** The 0x10000 wait flag of params[1]. */
        val flag: Boolean,
        /** Transfer mode from params[2]; 2 goes through black. */
        val mode: Int = 0,
    ) {
        val viaBlack: Boolean get() = mode == 2

        /** Ticks one phase lasts: WOLF2 one past the frame count,
         *  WOLF3 exactly the frame count, at least one tick. */
        fun phaseTicks(wolf3: Boolean): Int =
            if (wolf3) maxOf(durationFrames, 1) else durationFrames + 1

        /** Ticks the whole transition is on screen. */
        fun totalTicks(wolf3: Boolean): Int =
            phaseTicks(wolf3) * if (viaBlack) 2 else 1

        /** Ticks the executing event stays locked. */
        fun eventLockTicks(wolf3: Boolean): Int = when {
            flag -> totalTicks(wolf3)
            viaBlack -> phaseTicks(wolf3)
            else -> 0
        }
    }

    /** Host resolution of one mask id: registered image plus entry name. */
    data class MaskSource(val image: Snapshot?, val entryName: String)

    /** Procedural reveal shapes, used when no mask image is available. */
    enum class MaskPattern {
        HORIZONTAL_WIPE, VERTICAL_WIPE, VERTICAL_STRIPES, HORIZONTAL_STRIPES,
        CHECKER, RADIAL, DIAGONAL, DIAMOND;

        /** Mask red level 0..255 at a pixel: high reveals first. */
        fun threshold(x: Int, y: Int, width: Int, height: Int): Int {
            val fx = if (width > 1) x.toFloat() / (width - 1) else 0f
            val fy = if (height > 1) y.toFloat() / (height - 1) else 0f
            val value = when (this) {
                HORIZONTAL_WIPE -> fx
                VERTICAL_WIPE -> fy
                VERTICAL_STRIPES -> stripes(fx, width)
                HORIZONTAL_STRIPES -> stripes(fy, height)
                CHECKER -> {
                    val cell = maxOf(width / 16, 8)
                    val within = ((x % cell) + (y % cell)).toFloat() / (2 * cell)
                    ((x / cell + y / cell) % 2) * 0.5f + within * 0.5f
                }
                RADIAL -> {
                    val dx = fx - 0.5f
                    val dy = fy - 0.5f
                    kotlin.math.sqrt(dx * dx + dy * dy) / 0.70710678f
                }
                DIAGONAL -> (fx + fy) / 2f
                DIAMOND -> kotlin.math.abs(fx - 0.5f) + kotlin.math.abs(fy - 0.5f)
            }
            return 255 - (value.coerceIn(0f, 1f) * 255f).toInt()
        }

        companion object {
            private fun stripes(fraction: Float, extent: Int): Float {
                val count = 12f
                val scaled = fraction * count
                val stripe = kotlin.math.floor(scaled)
                val stagger = if (extent > 1) stripe / (count - 1f) else 0f
                return (scaled - stripe) * 0.85f + stagger * 0.15f
            }

            /** Pattern for an entry name, or null for fade/instant/unknown. */
            fun fromEntryName(name: String): MaskPattern? {
                val lower = name.lowercase()
                val stripes = ("じ" in lower && "ま" in lower) || "縞" in lower ||
                    "stripe" in lower || "blind" in lower
                val horizontal = "横" in lower || "horizontal" in lower
                val vertical = "縦" in lower || "vertical" in lower
                if (stripes) return if (horizontal) HORIZONTAL_STRIPES else VERTICAL_STRIPES
                if ("チェック" in lower || ("市" in lower && "松" in lower) ||
                    "checker" in lower || "check" in lower
                ) return CHECKER
                if ("円" in lower || "丸" in lower || "radial" in lower ||
                    "circle" in lower || "iris" in lower
                ) return RADIAL
                if ("斜め" in lower || "diagonal" in lower) return DIAGONAL
                if ("ひし" in lower || "菱" in lower || "diamond" in lower) return DIAMOND
                if (horizontal) return HORIZONTAL_WIPE
                if (vertical) return VERTICAL_WIPE
                return null
            }

            /** Deterministic fallback; id 0 is the standard horizontal fade. */
            fun forMaskId(maskId: Int): MaskPattern =
                entries[Math.floorMod(maskId, entries.size)]
        }
    }

    /** Resolved reveal shape for the selected transition. */
    private sealed interface TransitionMask {
        data object Fade : TransitionMask
        data class Pattern(val pattern: MaskPattern) : TransitionMask
        class Image(val red: ByteArray, val width: Int, val height: Int) : TransitionMask

        /** Threshold at a pixel, or null for a plain crossfade. */
        fun threshold(x: Int, y: Int, width: Int, height: Int): Int? = when (this) {
            Fade -> null
            is Pattern -> pattern.threshold(x, y, width, height)
            is Image -> {
                val sx = x * this.width / maxOf(width, 1)
                val sy = y * this.height / maxOf(height, 1)
                val index = sy * this.width + sx
                if (index in red.indices) red[index].toInt() and 0xFF else 0
            }
        }

        companion object {
            fun resolve(maskId: Int, source: MaskSource?): TransitionMask {
                if (maskId < 0) return Fade
                if (source != null) {
                    val image = source.image
                    if (image != null && image.width > 0 && image.height > 0 &&
                        image.rgba.size >= image.width * image.height * 4
                    ) {
                        // The mask is its red channel: 256 levels,
                        // bright reveals first.
                        val red = ByteArray(image.width * image.height)
                        for (i in red.indices) {
                            red[i] = image.rgba[i * 4]
                        }
                        return Image(red, image.width, image.height)
                    }
                    MaskPattern.fromEntryName(source.entryName)?.let { return Pattern(it) }
                    val lower = source.entryName.lowercase()
                    if ("フェード" in lower || "fade" in lower ||
                        "瞬間" in lower || "instant" in lower
                    ) return Fade
                }
                return Pattern(MaskPattern.forMaskId(maskId))
            }
        }
    }

    /** Decoded 151 request. */
    data class ToneRequest(val tone: Tone, val frames: Int, val flash: Boolean)

    /** WOLF3 data runs a phase for exactly the frame count; WOLF2
     *  data one tick longer. The host sets this from Game.dat. */
    var wolf3: Boolean = true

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
    private var mask: TransitionMask? = null
    private var prepared: Boolean = false
    private var transitionFramesLeft: Int = 0
    private var transitionFramesTotal: Int = 0
    private var transitionPhaseTicks: Int = 0
    private var transitionViaBlack: Boolean = false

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
    fun apply(
        command: EventCommand,
        maskSource: MaskSource? = null,
        capture: () -> Snapshot? = { null },
    ): Boolean {
        when (command.commandType) {
            151 -> {
                val request = decodeTone(command.params) ?: return true
                startTone(request)
            }
            160 -> {
                val decoded = decodeTransition(command.params) ?: return true
                // Type -2 does not overwrite the current selection.
                if (decoded.maskId != MASK_REUSE) {
                    mask = TransitionMask.resolve(decoded.maskId, maskSource)
                    transitionConfig = decoded
                }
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

    /** Restores a saved tone instantly, dropping any transition/flash. */
    @Synchronized
    fun restoreTone(
        saved: Tone,
        config: TransitionConfig?,
        maskSource: MaskSource? = null,
    ) {
        reset()
        tone = saved
        toneFrom = saved
        toneTo = saved
        transitionConfig = config
        mask = config?.let { TransitionMask.resolve(it.maskId, maskSource) }
        version++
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
        mask = null
        prepared = false
        transitionFramesLeft = 0
        transitionFramesTotal = 0
        transitionPhaseTicks = 0
        transitionViaBlack = false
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
        val currentMask: TransitionMask?
        val transitionAlpha: Int // 0..255 phase progress, -1 = none
        val toBlack: Boolean
        synchronized(this) {
            currentTone = tone
            currentMask = mask
            // Via black runs two phases: capture to black, then black
            // to the live frame. A direct transition is the second
            // phase alone, from the capture (or black) to live.
            val elapsed = transitionFramesTotal - transitionFramesLeft
            val phase = maxOf(transitionPhaseTicks, 1)
            toBlack = transitionViaBlack && elapsed < phase
            from = if (transitionViaBlack && !toBlack) null else snapshot
            transitionAlpha = if (transitionFramesLeft > 0 && transitionFramesTotal > 0) {
                val phaseElapsed = if (transitionViaBlack && !toBlack) {
                    elapsed - phase
                } else {
                    elapsed
                }
                phaseElapsed * 255 / phase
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
            var i = 0
            for (y in 0 until height) {
                val sy = if (from != null && from.height > 0) y * from.height / height else 0
                for (x in 0 until width) {
                    val threshold = currentMask?.threshold(x, y, width, height)
                    val live = if (threshold != null) {
                        maskWeight(transitionAlpha, threshold)
                    } else {
                        transitionAlpha
                    }
                    val held = 255 - live
                    val src = if (from != null && from.width > 0 && from.height > 0) {
                        val sx = x * from.width / width
                        val j = (sy * from.width + sx) * 4
                        if (j + 2 < from.rgba.size) j else -1
                    } else {
                        -1
                    }
                    for (channel in 0..2) {
                        val heldValue = if (src >= 0) from!!.rgba[src + channel].toInt() and 0xFF else 0
                        // The to-black phase reveals black, not the
                        // live frame underneath.
                        val liveValue = if (toBlack) 0 else rgba[i + channel].toInt() and 0xFF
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
        val config = transitionConfig
        if (config == null) {
            snapshot = null
            prepared = false
            transitionFramesLeft = 0
            transitionFramesTotal = 0
            transitionPhaseTicks = 0
            transitionViaBlack = false
            return
        }
        if (!prepared) snapshot = null // fade in from black
        prepared = false
        transitionPhaseTicks = config.phaseTicks(wolf3)
        transitionViaBlack = config.viaBlack
        transitionFramesTotal = config.totalTicks(wolf3)
        transitionFramesLeft = transitionFramesTotal
    }

    companion object {
        const val MASK_FADE: Int = -1
        const val MASK_REUSE: Int = -2
        const val MAX_FRAMES: Int = 100_000

        /** System database type holding the transition entries. */
        const val TRANSITION_TYPE_INDEX: Int = 11

        /** Width of the soft reveal edge, in mask red levels. */
        private const val MASK_SOFT_EDGE: Int = 64

        /**
         * Live-frame weight 0..255 for one pixel. [progress] is the
         * phase opacity 0..255 and [red] the mask level 0..255: the
         * reveal threshold sweeps `(255 - progress) * 5 / 4 - 63` and
         * the weight gains 4 per level past it, a 64-level soft edge.
         * Bright mask pixels cross first.
         */
        fun maskWeight(progress: Int, red: Int): Int {
            val p = progress.coerceIn(0, 255)
            val r = red.coerceIn(0, 255)
            val threshold = (255 - p) * 5 / 4 - (MASK_SOFT_EDGE - 1)
            return ((r - threshold) * 4).coerceIn(0, 255)
        }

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
         * Decodes 160 parameters: type, packed wait/frames, optional
         * transfer mode. A lone mask word selects the type with no
         * timing rather than failing the event.
         */
        fun decodeTransition(params: IntArray): TransitionConfig? {
            if (params.isEmpty()) return null
            if (params.size == 1) return TransitionConfig(params[0], 0, false)
            return TransitionConfig(
                maskId = params[0],
                durationFrames = params[1] and 0xFFFF,
                flag = params[1] and 0x10000 != 0,
                mode = params.getOrElse(2) { 0 },
            )
        }
    }
}
