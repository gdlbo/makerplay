package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rich markup layout, typewriter and choice hold-repeat. */
class WolfRichTextTest {

    // Half-em advance per character, like a fallback metric.
    private val measure: (Char, Float, Int) -> Float =
        { _, size, slot -> size * if (slot == 0) 0.5f else 0.25f }

    @Test
    fun axAndRightAlignPutTheValueOverTheLabelLine() {
        val layout = WolfRichText.layout(
            "HP\\ax[200]\n<R>\\ay[0]230", 20f, null, measure,
        )
        assertEquals(200f, layout.width, 0.5f)
        val value = layout.glyphs.filter { it.ch == '2' }
        assertEquals(1, value.size)
        assertTrue("value x ${value[0].x}", value[0].x > 150f)
        assertEquals(0f, value[0].y, 0.5f)
        // One visual line tall, not two stacked lines.
        assertTrue("height ${layout.height}", layout.height < 40f)
    }

    @Test
    fun inlineFontSizeAndColourApplyToFollowingText() {
        val big = WolfRichText.layout("abcd", 20f, null, measure)
        val small = WolfRichText.layout("\\f[10]abcd", 20f, null, measure)
        assertTrue(small.width < big.width * 0.6f)
        val coloured = WolfRichText.layout("\\c[2]ab\\c[0]c", 20f, null, measure)
        assertEquals(listOf(2, 2, 0), coloured.glyphs.map { it.colourIndex })
        // Palette entry wins, unknown index keeps the fallback.
        val palette = listOf(intArrayOf(1, 2, 3), intArrayOf(4, 5, 6))
        assertEquals(
            0xFF040506.toInt(),
            WolfRichText.colourArgb(1, palette, 0xFFFFFFFF.toInt()),
        )
        assertEquals(
            0xFFFFFFFF.toInt(),
            WolfRichText.colourArgb(9, palette, 0xFFFFFFFF.toInt()),
        )
    }

    @Test
    fun subFontSwitchChangesTheSlotUntilFontZero() {
        val layout = WolfRichText.layout(
            "a\\font[1]b\\font[9]c\\font[0]d", 20f, null, measure,
        )
        assertEquals(listOf(0, 1, 0, 0), layout.glyphs.map { it.fontSlot })
        assertEquals(4, layout.visibleChars)
        // The sub-font face measures narrower in this fixture.
        val plain = WolfRichText.layout("WWWW", 20f, null, measure)
        val sub = WolfRichText.layout("\\font[1]WWWW", 20f, null, measure)
        assertTrue(sub.width < plain.width)
    }

    @Test
    fun rubyKeepsTheBaseTextAndCountsItOnce() {
        val layout = WolfRichText.layout("\\r[ab,xy]c", 20f, null, measure)
        val chars = layout.glyphs.mapNotNull { it.ch }
        assertTrue(chars.containsAll(listOf('a', 'b', 'c', 'x', 'y')))
        assertEquals(3, layout.visibleChars)
        assertEquals(3, WolfRichText.visibleCharCount("\\r[ab,xy]c"))
        // Ruby glyphs sit above the base line and reveal with it.
        val ruby = layout.glyphs.filter { it.ch == 'x' || it.ch == 'y' }
        assertTrue(ruby.all { it.y < 0f })
    }

    @Test
    fun centerAndLeftAlignUseTheWrapWidth() {
        val centered = WolfRichText.layout("<C>ab", 20f, 100f, measure)
        assertEquals(40f, centered.glyphs.first().x, 0.5f)
        val left = WolfRichText.layout("<L>ab", 20f, 100f, measure)
        assertEquals(0f, left.glyphs.first().x, 0.5f)
        // Reported width is the drawn extent, not the wrap width.
        assertEquals(20f, centered.width, 0.5f)
    }

    @Test
    fun kinsokuKeepsClosingMarksOffLineStarts() {
        val layout = WolfRichText.layout("あいうえお。かき", 20f, 50f, measure)
        val lines = layout.glyphs.groupBy { it.y }.values
            .map { glyphs -> glyphs.sortedBy { it.x }.mapNotNull { it.ch } }
        for (line in lines) {
            assertFalse("line starts with a closing mark: $lines", line.first() == '。')
        }
    }

    @Test
    fun controlsCarryVisiblePositions() {
        val controls = WolfRichText.messageControls("ab\\>cd\\<e\\.f\\!g\\^")
        assertEquals(
            listOf(
                2 to WolfRichText.MessageControl.Instant(true),
                4 to WolfRichText.MessageControl.Instant(false),
                5 to WolfRichText.MessageControl.Wait,
                6 to WolfRichText.MessageControl.Pause,
                7 to WolfRichText.MessageControl.AutoClose,
            ),
            controls,
        )
        assertEquals(4, WolfRichText.visibleCharCount("ab\\>cd"))
    }

    @Test
    fun typewriterRevealsAtSpeedAndCompletesOnPress() {
        val typewriter = WolfRichText.MessageTypewriter(
            "abcdefghij", speed = 60, firstWaitFrames = 0, fps = 60,
        )
        assertFalse(typewriter.fullyShown)
        repeat(5) { typewriter.tick() }
        assertEquals(5, typewriter.revealCount)
        // A press completes instead of closing.
        assertTrue(typewriter.complete())
        assertTrue(typewriter.fullyShown)
        assertEquals(10, typewriter.revealCount)
        assertFalse(typewriter.complete())
    }

    @Test
    fun typewriterHonoursFirstWaitInstantSpanAndPause() {
        val waited = WolfRichText.MessageTypewriter(
            "abcd", speed = 60, firstWaitFrames = 3, fps = 60,
        )
        repeat(3) { waited.tick() }
        assertEquals(0, waited.revealCount)
        waited.tick()
        assertEquals(1, waited.revealCount)

        val instant = WolfRichText.MessageTypewriter(
            "a\\>bc\\<d", speed = 60, firstWaitFrames = 0, fps = 60,
        )
        instant.tick()
        assertEquals(1, instant.revealCount)
        instant.tick()
        // Instant b/c are free; the tick budget then reveals d.
        assertEquals(4, instant.revealCount)

        val paused = WolfRichText.MessageTypewriter(
            "ab\\!cd", speed = 600, firstWaitFrames = 0, fps = 60,
        )
        repeat(4) { paused.tick() }
        assertEquals(2, paused.revealCount)
        assertFalse(paused.fullyShown)
        // A press resumes from the pause.
        assertTrue(paused.complete())
        repeat(4) { paused.tick() }
        assertTrue(paused.fullyShown)
    }

    @Test
    fun typewriterAutoCloseAndInstantSpeed() {
        val auto = WolfRichText.MessageTypewriter(
            "ab\\^", speed = 0, firstWaitFrames = 0, fps = 60,
        )
        assertTrue(auto.fullyShown)
        assertTrue(auto.autoClose)
        val plain = WolfRichText.MessageTypewriter(
            "ab", speed = 0, firstWaitFrames = 0, fps = 60,
        )
        assertTrue(plain.fullyShown)
        assertFalse(plain.autoClose)
    }

    @Test
    fun choiceHoldRepeatWaitsForDelayThenRepeats() {
        val repeat = WolfRichText.ChoiceHoldRepeat()
        // Initial press is the single step; no repeat yet.
        assertEquals(0, repeat.tick(2, pressedThisTick = true, 14, 8))
        repeat(14) {
            assertEquals(0, repeat.tick(2, pressedThisTick = false, 14, 8))
        }
        assertEquals(1, repeat.tick(2, pressedThisTick = false, 14, 8))
        repeat(7) {
            assertEquals(0, repeat.tick(2, pressedThisTick = false, 14, 8))
        }
        assertEquals(1, repeat.tick(2, pressedThisTick = false, 14, 8))
        // Release resets; the other direction repeats upward.
        assertEquals(0, repeat.tick(0, pressedThisTick = false, 14, 8))
        assertEquals(0, repeat.tick(8, pressedThisTick = true, 14, 8))
        repeat(14) { repeat.tick(8, pressedThisTick = false, 14, 8) }
        assertEquals(-1, repeat.tick(8, pressedThisTick = false, 14, 8))
    }
}
