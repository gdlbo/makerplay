package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Screen tone (151) and transitions (160-162), asserted on exact pixels.
 */
class WolfScreenEffectStateTest {

    private fun cmd(type: Int, vararg params: Int) = EventCommand(
        paramCount = params.size + 1,
        commandType = type,
        params = params,
        branchDepth = 0,
        strings = emptyList(),
        route = null,
    )

    private fun frame(r: Int, g: Int, b: Int, w: Int = 2, h: Int = 1): ByteArray {
        val rgba = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            rgba[i * 4] = r.toByte()
            rgba[i * 4 + 1] = g.toByte()
            rgba[i * 4 + 2] = b.toByte()
            rgba[i * 4 + 3] = 255.toByte()
        }
        return rgba
    }

    private fun rgb(rgba: ByteArray): List<Int> =
        listOf(rgba[0].toInt() and 0xFF, rgba[1].toInt() and 0xFF, rgba[2].toInt() and 0xFF)

    // --- 151 tone -----------------------------------------------------------

    @Test
    fun `tone snaps to black and back to neutral`() {
        val state = WolfScreenEffectState()
        assertTrue(state.apply(cmd(151, 0, 0, 0, 0)))
        val dark = frame(200, 100, 50)
        state.applyToFrame(dark, 2, 1)
        // (0 - 100) * 2.55 truncates to -254, so 200 clamps to 0.
        assertEquals(listOf(0, 0, 0), rgb(dark))

        assertTrue(state.apply(cmd(151, 100, 100, 100, 0)))
        val normal = frame(200, 100, 50)
        state.applyToFrame(normal, 2, 1)
        assertEquals(listOf(200, 100, 50), rgb(normal))
        assertFalse(state.isActive)
    }

    @Test
    fun `tone tweens over its frame count and stops`() {
        val state = WolfScreenEffectState()
        state.apply(cmd(151, 0, 0, 0, 10))
        assertTrue(state.isAnimating)
        repeat(5) { state.tick() }
        assertEquals(WolfScreenEffectState.Tone(50, 50, 50), state.tone)
        val mid = frame(255, 255, 255)
        state.applyToFrame(mid, 2, 1)
        // (50 - 100) * 2.55 = -127 (truncated), 255 - 127 = 128.
        assertEquals(listOf(128, 128, 128), rgb(mid))
        repeat(5) { state.tick() }
        assertEquals(WolfScreenEffectState.Tone(0, 0, 0), state.tone)
        assertFalse(state.isAnimating)
        assertFalse(state.tick())
    }

    @Test
    fun `flash holds then restores the previous tone`() {
        val state = WolfScreenEffectState()
        state.apply(cmd(151, 50, 50, 50, 0))
        state.apply(cmd(151, 200, 200, 200, 3, 1))
        assertEquals(WolfScreenEffectState.Tone(200, 200, 200), state.tone)
        val white = frame(10, 10, 10)
        state.applyToFrame(white, 2, 1)
        assertEquals(listOf(255, 255, 255), rgb(white))
        repeat(3) { state.tick() }
        assertEquals(WolfScreenEffectState.Tone(50, 50, 50), state.tone)
        assertFalse(state.isAnimating)
    }

    @Test
    fun `tone layouts decode and junk is rejected`() {
        assertEquals(
            WolfScreenEffectState.ToneRequest(WolfScreenEffectState.Tone(0, 50, 100), 30, false),
            WolfScreenEffectState.decodeTone(intArrayOf(0, 50, 100, 30)),
        )
        assertEquals(
            WolfScreenEffectState.ToneRequest(WolfScreenEffectState.Tone(0, 50, 100), 30, true),
            WolfScreenEffectState.decodeTone(intArrayOf(7, 30, 0, 50, 100, 1)),
        )
        // Five words with a blue channel above 1: options shape, no flash.
        assertEquals(
            WolfScreenEffectState.ToneRequest(WolfScreenEffectState.Tone(0, 50, 100), 30, false),
            WolfScreenEffectState.decodeTone(intArrayOf(7, 30, 0, 50, 100)),
        )
        assertNull(WolfScreenEffectState.decodeTone(intArrayOf(9)))
        assertNull(WolfScreenEffectState.decodeTone(intArrayOf(1_600_000, 2_000_000, 3)))
        // A rejected shape leaves the tone alone instead of tinting.
        val state = WolfScreenEffectState()
        state.apply(cmd(151, 9))
        assertEquals(WolfScreenEffectState.Tone.NEUTRAL, state.tone)
    }

    // --- 160-162 transitions --------------------------------------------------

    @Test
    fun `transition crossfades from the captured frame`() {
        val state = WolfScreenEffectState()
        state.apply(cmd(160, -1, 0x10000 or 4))
        assertEquals(
            WolfScreenEffectState.TransitionConfig(-1, 4, true),
            state.transitionConfig,
        )
        val captured = frame(0, 0, 0)
        state.apply(cmd(161)) {
            WolfScreenEffectState.Snapshot(captured.copyOf(), 2, 1)
        }
        state.apply(cmd(162))
        assertTrue(state.isAnimating)

        val first = frame(200, 100, 0)
        state.applyToFrame(first, 2, 1)
        assertEquals("execute starts on the captured frame", listOf(0, 0, 0), rgb(first))

        repeat(2) { state.tick() }
        val mid = frame(200, 100, 0)
        state.applyToFrame(mid, 2, 1)
        // Halfway: live weight 127/255.
        assertEquals(listOf(200 * 127 / 255, 100 * 127 / 255, 0), rgb(mid))

        repeat(2) { state.tick() }
        assertFalse(state.isAnimating)
        val done = frame(200, 100, 0)
        state.applyToFrame(done, 2, 1)
        assertEquals(listOf(200, 100, 0), rgb(done))
    }

    @Test
    fun `extended duration, mask reuse and instant transition`() {
        val state = WolfScreenEffectState()
        state.apply(cmd(160, 3, 0, 70_000))
        assertEquals(70_000, state.transitionConfig?.durationFrames)
        state.apply(cmd(160, -2, 10))
        assertEquals("mask -2 reuses the previous mask", 3, state.transitionConfig?.maskId)
        assertEquals(10, state.transitionConfig?.durationFrames)

        state.apply(cmd(160, -1, 0))
        state.apply(cmd(161)) { WolfScreenEffectState.Snapshot(frame(0, 0, 0), 2, 1) }
        state.apply(cmd(162))
        assertFalse("zero duration is instant", state.isAnimating)
        val live = frame(9, 8, 7)
        state.applyToFrame(live, 2, 1)
        assertArrayEquals(frame(9, 8, 7), live)
    }

    @Test
    fun `execute without capture fades in from black and tone composes`() {
        val state = WolfScreenEffectState()
        state.apply(cmd(151, 50, 100, 100, 0))
        state.apply(cmd(160, -1, 2))
        state.apply(cmd(162))
        state.tick()
        val mid = frame(255, 255, 255)
        state.applyToFrame(mid, 2, 1)
        // Tone first (128, 255, 255), then half-weight over black.
        assertEquals(listOf(128 * 127 / 255, 255 * 127 / 255, 255 * 127 / 255), rgb(mid))
    }

    @Test
    fun `unknown opcode is not handled and reset clears everything`() {
        val state = WolfScreenEffectState()
        assertFalse(state.apply(cmd(150, 1, 2)))
        state.apply(cmd(151, 0, 0, 0, 0))
        state.apply(cmd(160, -1, 10))
        state.apply(cmd(162))
        state.reset()
        assertEquals(WolfScreenEffectState.Tone.NEUTRAL, state.tone)
        assertNull(state.transitionConfig)
        assertFalse(state.isAnimating)
        assertFalse(state.isActive)
    }
    @Test
    fun `mask weight endpoints and soft edge`() {
        assertEquals(0, WolfScreenEffectState.maskWeight(0, 0))
        assertEquals(0, WolfScreenEffectState.maskWeight(0, 255))
        assertEquals(255, WolfScreenEffectState.maskWeight(255, 0))
        assertEquals(255, WolfScreenEffectState.maskWeight(255, 255))
        assertEquals(128, WolfScreenEffectState.maskWeight(128, 128))
        assertTrue(
            WolfScreenEffectState.maskWeight(64, 0) >
                WolfScreenEffectState.maskWeight(64, 128),
        )
        assertEquals(0, WolfScreenEffectState.maskWeight(64, 255))
    }

    @Test
    fun `mask image reveals dark pixels first`() {
        val maskRgba = ByteArray(4 * 4)
        listOf(0, 85, 170, 255).forEachIndexed { i, value ->
            maskRgba[i * 4] = value.toByte()
            maskRgba[i * 4 + 1] = value.toByte()
            maskRgba[i * 4 + 2] = value.toByte()
            maskRgba[i * 4 + 3] = 255.toByte()
        }
        val state = WolfScreenEffectState()
        state.apply(cmd(160, 5, 4), WolfScreenEffectState.MaskSource(
            WolfScreenEffectState.Snapshot(maskRgba, 4, 1), "",
        ))
        state.apply(cmd(161)) { WolfScreenEffectState.Snapshot(frame(0, 0, 0, 4, 1), 4, 1) }
        state.apply(cmd(162))
        repeat(2) { state.tick() }
        val live = frame(255, 255, 255, 4, 1)
        state.applyToFrame(live, 4, 1)
        val reds = (0 until 4).map { live[it * 4].toInt() and 0xFF }
        assertEquals("black mask pixel fully revealed", 255, reds[0])
        assertTrue("darker reveals ahead of lighter: $reds", reds[1] > reds[2])
        assertEquals("white mask pixel still held", 0, reds[3])
    }

    @Test
    fun `entry names and ids pick procedural patterns`() {
        assertEquals(
            WolfScreenEffectState.MaskPattern.HORIZONTAL_WIPE,
            WolfScreenEffectState.MaskPattern.fromEntryName("横フェード"),
        )
        assertEquals(
            WolfScreenEffectState.MaskPattern.VERTICAL_STRIPES,
            WolfScreenEffectState.MaskPattern.fromEntryName("縦じま"),
        )
        assertEquals(
            WolfScreenEffectState.MaskPattern.CHECKER,
            WolfScreenEffectState.MaskPattern.fromEntryName("チェック"),
        )
        assertNull(WolfScreenEffectState.MaskPattern.fromEntryName("瞬間表示"))
        assertEquals(
            WolfScreenEffectState.MaskPattern.HORIZONTAL_WIPE,
            WolfScreenEffectState.MaskPattern.forMaskId(0),
        )

        // A named entry with no image wipes instead of crossfading.
        val state = WolfScreenEffectState()
        state.apply(
            cmd(160, 0, 4),
            WolfScreenEffectState.MaskSource(null, "横フェード"),
        )
        state.apply(cmd(162))
        repeat(2) { state.tick() }
        val live = frame(255, 255, 255, 4, 1)
        state.applyToFrame(live, 4, 1)
        assertEquals(255, live[0].toInt() and 0xFF)
        assertEquals(0, live[12].toInt() and 0xFF)
    }
}
