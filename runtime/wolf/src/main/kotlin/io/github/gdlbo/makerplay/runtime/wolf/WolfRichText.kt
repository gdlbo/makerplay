package io.github.gdlbo.makerplay.runtime.wolf

/**
 * Inline message markup (`\f`, `\c`, `\ax`/`\ay`, `<L>`/`<C>`/`<R>`, ruby,
 * `\E` edge, `\space`, `\m`, `\mx`/`\my`, `\-`, `\i`) and the message
 * typewriter, mirroring the Rust `text::rich_layout` / `tick_message`
 * behaviour so the Kotlin overlay lays text out the way the native
 * compositor does instead of stripping the codes.
 *
 * Layout is measure-driven: the caller supplies glyph advances at a pixel
 * size, which keeps this file free of Android types and unit-testable.
 */
object WolfRichText {

    enum class Align { LEFT, CENTER, RIGHT }

    /** One placed glyph; [y] is the top of its line, relative to the origin. */
    data class PlacedGlyph(
        val x: Float,
        val y: Float,
        /** Null for an `\i[...]` icon slot, which only reserves width. */
        val ch: Char?,
        val size: Float,
        /** `\font[n]` slot: 0 is the main font, 1..3 the sub-fonts. */
        val fontSlot: Int = 0,
        /** `\c[n]` palette index, or null for the base colour. */
        val colourIndex: Int?,
        val edge: Boolean,
        /** Palette index to fall back to when [colourIndex] is unknown (ruby). */
        val colourFallbackIndex: Int? = null,
        /** Typewriter order: glyphs sharing an index appear together (ruby). */
        val revealIndex: Int,
    )

    data class RichLayout(
        /** Drawn extent, not the wrap width. */
        val width: Float,
        val height: Float,
        val lines: Int,
        val visibleChars: Int,
        val glyphs: List<PlacedGlyph>,
    )

    /** Message-flow controls embedded in the text, at a visible-char position. */
    sealed interface MessageControl {
        /** `\>` / `\<`: instant display on/off. */
        data class Instant(val on: Boolean) : MessageControl

        /** `\!`: pause until a button press. */
        data object Pause : MessageControl

        /** `\.`: wait a quarter second. */
        data object Wait : MessageControl

        /** `\^`: close without input once fully shown. */
        data object AutoClose : MessageControl

        /** `\sp[n]`: typing speed, characters per second. */
        data class Speed(val charsPerSecond: Float) : MessageControl
    }

    private const val KINSOKU_NO_START =
        "、。，．・：；？！ゝゞーぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮヵヶ)]}）〕］｝〉》」』】〙〗’”｣%‰°…‥,.:;?!"
    private const val KINSOKU_NO_END = "([{（〔［｛〈《「『【〘〖‘“｢"

    /** Fallback `\c[n]` colours when the game's System DB palette is unknown. */
    private val DEFAULT_PALETTE = listOf(
        intArrayOf(255, 255, 255),
        intArrayOf(130, 130, 210),
        intArrayOf(210, 130, 130),
        intArrayOf(130, 210, 130),
        intArrayOf(210, 210, 130),
        intArrayOf(210, 130, 210),
        intArrayOf(130, 210, 210),
        intArrayOf(170, 170, 170),
    )

    /**
     * ARGB for a `\c[n]` index against the System DB type 12 [palette]
     * (RGB triples); an out-of-range index keeps [fallbackArgb], and an
     * empty palette uses the default colours, as in Rust.
     */
    fun colourArgb(index: Int?, palette: List<IntArray>, fallbackArgb: Int): Int {
        if (index == null) return fallbackArgb
        val rgb = if (palette.isEmpty()) {
            DEFAULT_PALETTE.getOrNull(index)
        } else {
            palette.getOrNull(index)
        } ?: return fallbackArgb
        return (fallbackArgb and 0xFF000000.toInt()) or
            (rgb[0].coerceIn(0, 255) shl 16) or
            (rgb[1].coerceIn(0, 255) shl 8) or
            rgb[2].coerceIn(0, 255)
    }

    private sealed interface RichEvent {
        data class Glyph(
            val ch: Char,
            val size: Float,
            val colour: Int?,
            val edge: Boolean,
            val spacing: Float,
            val fontSlot: Int,
        ) : RichEvent

        data class Ruby(
            val base: String,
            val ruby: String,
            val size: Float,
            val colour: Int?,
            val edge: Boolean,
            val fontSlot: Int,
        ) : RichEvent

        data class Icon(val size: Float) : RichEvent
        data object Newline : RichEvent
        data class AnchorX(val x: Float) : RichEvent
        data class AnchorY(val y: Float) : RichEvent
        data class ShiftX(val x: Float) : RichEvent
        data class ShiftY(val y: Float) : RichEvent
        data class AlignTo(val align: Align) : RichEvent
        data class LineSpace(val height: Float) : RichEvent
        data class LineMax(val size: Float) : RichEvent
    }

    private fun parseRich(
        text: String,
        baseSize: Float,
    ): Pair<List<RichEvent>, List<Pair<Int, MessageControl>>> {
        val chars = text.toCharArray()
        val events = ArrayList<RichEvent>()
        val controls = ArrayList<Pair<Int, MessageControl>>()
        var visible = 0
        var size = baseSize
        var colour: Int? = null
        var fontSlot = 0
        var edge = false
        var spacing = 0f
        var i = 0
        var atLineStart = true
        while (i < chars.size) {
            val c = chars[i]
            if (c == '\n') {
                events += RichEvent.Newline
                atLineStart = true
                i++
                continue
            }
            if (c == '@' && atLineStart) {
                // @NN face/window prefix.
                var j = i + 1
                while (j < chars.size && chars[j].isDigit()) j++
                if (j > i + 1) {
                    i = j
                    continue
                }
            }
            if (c == '<') {
                // Only <L>/<C>/<R> alignment is markup; other angle
                // brackets are literal text (the basic system's
                // volume row draws "<< 60 % >>").
                val close = (i + 1 until minOf(chars.size, i + 16))
                    .firstOrNull { chars[it] == '>' }
                if (close != null) {
                    val align = when (String(chars, i + 1, close - i - 1)) {
                        "L" -> Align.LEFT
                        "C" -> Align.CENTER
                        "R" -> Align.RIGHT
                        else -> null
                    }
                    if (align != null) {
                        events += RichEvent.AlignTo(align)
                        i = close + 1
                        continue
                    }
                }
            }
            if (c == '\\' && i + 1 < chars.size) {
                val next = chars[i + 1]
                when {
                    next == '\\' -> {
                        events += RichEvent.Glyph('\\', size, colour, edge, spacing, fontSlot)
                        visible++
                        atLineStart = false
                        i += 2
                        continue
                    }
                    next == '>' -> {
                        controls += visible to MessageControl.Instant(true)
                        i += 2
                        continue
                    }
                    next == '<' -> {
                        controls += visible to MessageControl.Instant(false)
                        i += 2
                        continue
                    }
                    next == '!' -> {
                        controls += visible to MessageControl.Pause
                        i += 2
                        continue
                    }
                    next == '.' -> {
                        controls += visible to MessageControl.Wait
                        i += 2
                        continue
                    }
                    next == '^' -> {
                        controls += visible to MessageControl.AutoClose
                        i += 2
                        continue
                    }
                    next == 'E' && chars.getOrNull(i + 2)?.isLetter() != true -> {
                        edge = true
                        i += 2
                        continue
                    }
                    next == 'N' && chars.getOrNull(i + 2)?.isLetter() != true -> {
                        edge = false
                        i += 2
                        continue
                    }
                    next == 'A' && (chars.getOrNull(i + 2) == '+' ||
                        chars.getOrNull(i + 2) == '-') -> {
                        i += 3
                        continue
                    }
                }
                // Bracketed directive: \name[arg] or \-[arg].
                var j = i + 1
                if (chars[j] == '-') {
                    j++
                } else {
                    while (j < chars.size && chars[j].isLetterOrDigit()) j++
                }
                if (j > i + 1 && j < chars.size && chars[j] == '[') {
                    val close = (j + 1 until chars.size).firstOrNull { chars[it] == ']' }
                    if (close != null) {
                        val name = String(chars, i + 1, j - i - 1)
                        val arg = String(chars, j + 1, close - j - 1)
                        val num = arg.trim().toFloatOrNull() ?: 0f
                        when (name) {
                            "f" -> size = if (num <= 0f) baseSize else num.coerceIn(6f, 96f)
                            "c" -> colour = num.toInt()
                            "m" -> events += RichEvent.LineMax(num)
                            "ax" -> events += RichEvent.AnchorX(num)
                            "ay" -> events += RichEvent.AnchorY(num)
                            "mx" -> events += RichEvent.ShiftX(num)
                            "my" -> events += RichEvent.ShiftY(num)
                            "space" -> events += RichEvent.LineSpace(num)
                            "-" -> spacing = num
                            "sp" -> controls += visible to MessageControl.Speed(num)
                            "r" -> {
                                val base = arg.substringBefore(',')
                                val ruby = arg.substringAfter(',', "")
                                visible += base.length
                                atLineStart = false
                                events += RichEvent.Ruby(base, ruby, size, colour, edge, fontSlot)
                            }
                            "i", "img" -> {
                                visible++
                                atLineStart = false
                                events += RichEvent.Icon(size)
                            }
                            // \font[n] switches to sub-font n;
                            // \font[0] returns to the main font.
                            // Out-of-range slots keep the main font.
                            "font" -> fontSlot =
                                if (num.toInt() in 1..3) num.toInt() else 0
                            // \self/\v leftovers and unknown codes
                            // carry no glyphs of their own.
                            else -> Unit
                        }
                        i = close + 1
                        continue
                    }
                }
                // A lone backslash before a letter is a bare directive.
                if (next == 'E' || next == 'N') {
                    edge = next == 'E'
                    i += 2
                    continue
                }
                i++
                continue
            }
            events += RichEvent.Glyph(c, size, colour, edge, spacing, fontSlot)
            visible++
            atLineStart = false
            i++
        }
        return events to controls
    }

    /** Controls (`\>`, `\!`, `\.`, `\^`, `\sp[n]`) with visible-char positions. */
    fun messageControls(text: String): List<Pair<Int, MessageControl>> =
        parseRich(text, 1f).second

    /** Visible character count with markup removed (ruby counts its base). */
    fun visibleCharCount(text: String): Int =
        parseRich(text, 1f).first.sumOf { event ->
            when (event) {
                is RichEvent.Glyph, is RichEvent.Icon -> 1
                is RichEvent.Ruby -> event.base.length
                else -> 0
            }
        }

    private class LineBuf(
        var align: Align,
        var maxSize: Float,
        var y: Float,
    ) {
        val glyphs = ArrayList<PlacedGlyph>()
        var lineMax: Float? = null
        var spaceH: Float? = null
        var extent = 0f
    }

    /**
     * Lays out marked-up text. [wrapWidth] wraps like the message window;
     * null keeps explicit lines only, as string pictures do. [measure]
     * returns the advance of a character at a pixel size in a
     * `\font[n]` slot (0 = main font). Line height is
     * 1.2em of the line's largest glyph, matching the Rust font metrics.
     */
    fun layout(
        text: String,
        baseSize: Float,
        wrapWidth: Float?,
        measure: (Char, Float, Int) -> Float,
    ): RichLayout {
        val base = baseSize.coerceAtLeast(1f)
        val ratio = 1.2f
        val (events, _) = parseRich(text, base)

        val lines = ArrayList<LineBuf>()
        var line = LineBuf(Align.LEFT, base, 0f)
        var penX = 0f
        var yOffset = 0f
        var reveal = 0

        fun lineHeight(buf: LineBuf): Float {
            val size = buf.lineMax?.let { minOf(buf.maxSize, it) } ?: buf.maxSize
            return size * ratio
        }

        fun breakLine(keepAlign: Boolean, resetYOffset: Boolean) {
            val advanceY = line.spaceH ?: lineHeight(line)
            val nextY = line.y + advanceY
            val align = if (keepAlign) line.align else Align.LEFT
            lines += line
            line = LineBuf(align, base, nextY)
            penX = 0f
            if (resetYOffset) yOffset = 0f
        }

        for (event in events) {
            when (event) {
                is RichEvent.AlignTo -> line.align = event.align
                is RichEvent.LineSpace -> line.spaceH = event.height
                is RichEvent.LineMax -> line.lineMax = event.size
                is RichEvent.AnchorX -> {
                    penX = event.x
                    line.extent = maxOf(line.extent, event.x)
                }
                is RichEvent.AnchorY -> {
                    val delta = event.y - line.y
                    for (index in line.glyphs.indices) {
                        val glyph = line.glyphs[index]
                        line.glyphs[index] = glyph.copy(y = glyph.y + delta)
                    }
                    line.y = event.y
                }
                is RichEvent.ShiftX -> penX += event.x
                is RichEvent.ShiftY -> yOffset += event.y
                RichEvent.Newline -> breakLine(keepAlign = false, resetYOffset = true)
                is RichEvent.Glyph -> {
                    val adv = (measure(event.ch, event.size, event.fontSlot) - event.spacing)
                        .coerceAtLeast(0f)
                    if (wrapWidth != null && penX + adv > wrapWidth &&
                        line.glyphs.isNotEmpty() && penX > 0f
                    ) {
                        // Kinsoku carry: a closing mark may not open the
                        // next line and an opening bracket may not close
                        // this one, so the last glyph moves down with it.
                        val carry = ArrayList<PlacedGlyph>()
                        val lastCh = line.glyphs.lastOrNull()?.ch
                        if ((event.ch in KINSOKU_NO_START ||
                                (lastCh != null && lastCh in KINSOKU_NO_END)) &&
                            line.glyphs.size >= 2
                        ) {
                            carry += line.glyphs.removeAt(line.glyphs.lastIndex)
                            val newLast = line.glyphs.lastOrNull()?.ch
                            if (newLast != null && newLast in KINSOKU_NO_END &&
                                line.glyphs.size >= 2
                            ) {
                                carry.add(0, line.glyphs.removeAt(line.glyphs.lastIndex))
                            }
                        }
                        breakLine(keepAlign = true, resetYOffset = false)
                        for (glyph in carry) {
                            val glyphAdv = glyph.ch?.let {
                                measure(it, glyph.size, glyph.fontSlot)
                            }
                                ?: glyph.size
                            line.glyphs += glyph.copy(x = penX, y = line.y)
                            penX += glyphAdv
                            line.maxSize = maxOf(line.maxSize, glyph.size)
                            line.extent = maxOf(line.extent, penX)
                        }
                    }
                    if (event.ch == ' ' && line.glyphs.isEmpty() && penX == 0f) {
                        reveal++
                        continue
                    }
                    line.maxSize = maxOf(line.maxSize, event.size)
                    line.glyphs += PlacedGlyph(
                        x = penX,
                        y = line.y + yOffset,
                        ch = event.ch,
                        size = event.size,
                        fontSlot = event.fontSlot,
                        colourIndex = event.colour,
                        edge = event.edge,
                        revealIndex = reveal,
                    )
                    reveal++
                    penX += adv
                    line.extent = maxOf(line.extent, penX)
                }
                is RichEvent.Icon -> {
                    line.maxSize = maxOf(line.maxSize, event.size)
                    line.glyphs += PlacedGlyph(
                        x = penX,
                        y = line.y + yOffset,
                        ch = null,
                        size = event.size,
                        colourIndex = null,
                        edge = false,
                        revealIndex = reveal,
                    )
                    reveal++
                    penX += event.size
                    line.extent = maxOf(line.extent, penX)
                }
                is RichEvent.Ruby -> {
                    val baseW = event.base.sumOf {
                        measure(it, event.size, event.fontSlot).toDouble()
                    }.toFloat()
                    val rubySize = maxOf(event.size * 0.5f, 6f)
                    val rubyW = event.ruby.sumOf {
                        measure(it, rubySize, event.fontSlot).toDouble()
                    }.toFloat()
                    val cell = maxOf(baseW, rubyW)
                    line.maxSize = maxOf(line.maxSize, event.size)
                    var x = penX + (cell - baseW) / 2f
                    for (ch in event.base) {
                        line.glyphs += PlacedGlyph(
                            x = x,
                            y = line.y + yOffset,
                            ch = ch,
                            size = event.size,
                            fontSlot = event.fontSlot,
                            colourIndex = event.colour,
                            edge = event.edge,
                            revealIndex = reveal,
                        )
                        reveal++
                        x += measure(ch, event.size, event.fontSlot)
                    }
                    // Ruby text takes palette entry 13, as in Rust.
                    var rubyX = penX + (cell - rubyW) / 2f
                    for (ch in event.ruby) {
                        line.glyphs += PlacedGlyph(
                            x = rubyX,
                            y = line.y + yOffset - rubySize * 0.95f,
                            ch = ch,
                            size = rubySize,
                            fontSlot = event.fontSlot,
                            colourIndex = 13,
                            edge = false,
                            colourFallbackIndex = event.colour,
                            revealIndex = maxOf(reveal - 1, 0),
                        )
                        rubyX += measure(ch, rubySize, event.fontSlot)
                    }
                    penX += cell
                    line.extent = maxOf(line.extent, penX)
                }
            }
        }
        lines += line

        val extent = lines.maxOfOrNull { it.extent } ?: 0f
        // Alignment targets the wrap width, but the reported width is the
        // drawn extent: reporting the wrap width made choice frames span
        // most of the screen.
        val alignWidth = wrapWidth ?: extent
        val glyphs = ArrayList<PlacedGlyph>()
        var height = 0f
        for (buf in lines) {
            val offset = when (buf.align) {
                Align.LEFT -> 0f
                Align.CENTER -> maxOf((alignWidth - buf.extent) / 2f, 0f)
                Align.RIGHT -> maxOf(alignWidth - buf.extent, 0f)
            }
            height = maxOf(height, buf.y + lineHeight(buf))
            for (glyph in buf.glyphs) {
                glyphs += if (offset == 0f) glyph else glyph.copy(x = glyph.x + offset)
            }
        }
        return RichLayout(
            width = extent,
            height = height,
            lines = lines.size,
            visibleChars = reveal,
            glyphs = glyphs,
        )
    }

    /**
     * Typewriter state for one message: Sys9 speed (chars/second, 0 =
     * instant), Sys10 first wait (frames), `\>` instant spans, `\.`
     * quarter-second waits, `\!` pauses and `\sp[n]` speed changes.
     */
    class MessageTypewriter(
        val text: String,
        private val speed: Int,
        firstWaitFrames: Int,
        fps: Int,
    ) {
        private val fps = fps.coerceIn(1, 240)
        private val controls = messageControls(text)
        val total: Int = visibleCharCount(text)

        private var reveal = 0f
        private var waitLeft = maxOf(firstWaitFrames, 0)
        private var paused = false
        private var controlsDone = 0
        private var speedOverride: Float? = null
        private var blinkFrames = 0

        /** Visible characters to draw; [total] once fully shown. */
        val revealCount: Int
            get() = if (fullyShown) total else reveal.toInt()

        val fullyShown: Boolean
            get() = text.isEmpty() ||
                (speed <= 0 && speedOverride == null) ||
                reveal >= total

        /** `\^`: the message closes itself once fully shown. */
        val autoClose: Boolean
            get() = fullyShown &&
                controls.any { it.second == MessageControl.AutoClose }

        /** Blinking continue caret: shown half of each 60-frame cycle. */
        val continueBlinkOn: Boolean
            get() = (blinkFrames / 30) % 2 == 0

        /**
         * A confirm press while text is still typing (or paused at `\!`)
         * completes/resumes it instead of closing the window. Returns
         * true when the press was consumed that way.
         */
        fun complete(): Boolean {
            if (text.isEmpty() || (fullyShown && !paused)) return false
            if (paused) {
                paused = false
                return true
            }
            reveal = total.toFloat()
            waitLeft = 0
            return true
        }

        /** One logical frame of typewriter progress. */
        fun tick() {
            blinkFrames++
            if (text.isEmpty()) return
            if (waitLeft > 0) {
                waitLeft--
                return
            }
            if (paused || fullyShown) return
            // Instant spans and speed changes at the current position
            // apply before this frame's characters.
            while (true) {
                val (pos, control) = controls.getOrNull(controlsDone) ?: break
                if (pos.toFloat() > reveal) break
                controlsDone++
                when (control) {
                    is MessageControl.Instant -> if (control.on) {
                        val end = controls.drop(controlsDone)
                            .firstOrNull { it.second == MessageControl.Instant(false) }
                            ?.first ?: total
                        reveal = maxOf(reveal, end.toFloat())
                    }
                    is MessageControl.Speed -> speedOverride = control.charsPerSecond
                    MessageControl.Wait -> {
                        waitLeft = Math.round(fps / 4f)
                        return
                    }
                    MessageControl.Pause -> {
                        paused = true
                        return
                    }
                    MessageControl.AutoClose -> Unit
                }
            }
            val charsPerSecond = speedOverride ?: speed.toFloat()
            if (charsPerSecond <= 0f) {
                reveal = total.toFloat()
                return
            }
            var next = reveal + charsPerSecond / fps
            // Stop exactly at the next wait/pause so it is not skipped over.
            val upcoming = controls.getOrNull(controlsDone)
            if (upcoming != null &&
                (upcoming.second == MessageControl.Wait ||
                    upcoming.second == MessageControl.Pause) &&
                next >= upcoming.first
            ) {
                next = upcoming.first.toFloat()
            }
            reveal = minOf(next, total.toFloat())
        }
    }

    /**
     * Held-direction repeat in a choice window: after the Sys15 delay,
     * repeat every Sys16 frames (basic-system defaults 14/8 at 60fps
     * when the scripts never set them). [tick] returns the row delta
     * for this frame, 0 when no repeat fires.
     */
    class ChoiceHoldRepeat {
        private var holdKey = 0
        private var holdFrames = 0

        fun reset() {
            holdKey = 0
            holdFrames = 0
        }

        /**
         * @param heldKey direction key currently held (8/2/4/6), 0 for none
         * @param pressedThisTick the held key's initial press was already
         *   applied as a single step this frame
         */
        fun tick(
            heldKey: Int,
            pressedThisTick: Boolean,
            delayFrames: Int,
            intervalFrames: Int,
        ): Int {
            if (heldKey == 0) {
                reset()
                return 0
            }
            if (pressedThisTick || heldKey != holdKey) {
                holdKey = heldKey
                holdFrames = 0
                return 0
            }
            holdFrames++
            val delay = if (delayFrames > 0) delayFrames else 14
            val interval = if (intervalFrames > 0) intervalFrames else 8
            if (holdFrames <= delay || (holdFrames - delay - 1) % interval != 0) {
                return 0
            }
            return if (heldKey == 8 || heldKey == 4) -1 else 1
        }
    }
}
