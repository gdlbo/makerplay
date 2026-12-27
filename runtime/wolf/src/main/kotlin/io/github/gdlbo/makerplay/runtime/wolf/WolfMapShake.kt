package io.github.gdlbo.makerplay.runtime.wolf

/**
 * Map shake (280 packed form and the 290 map-effect form): two
 * independent axes, each a triangular wave whose peak offset is
 * power * 128 in units scaled to pixels by tileSize / 2048.
 * Mode 0 shakes the second axis, mode 1 the first, mode 2 stops
 * both and lets them settle back to zero.
 */
class WolfMapShake {

    private class Axis {
        var power = 0
        var speed = 0
        var remaining = 0
        var direction = 1
        var offset = 0
    }

    private val axes = arrayOf(Axis(), Axis())

    /** 280 form; false when the mode nibble names no known shake. */
    fun configure(flags: Int, duration: Int): Boolean {
        when (val mode = (flags ushr 8) and 15) {
            0, 1 -> {
                val axis = axes[if (mode == 0) 1 else 0]
                axis.power = 1 shl (flags and 15)
                axis.speed = 1 shl ((flags ushr 4) and 15)
                axis.remaining = duration + 1
                axis.direction = 1
            }
            2 -> for (axis in axes) axis.remaining = 0
            else -> return false
        }
        return true
    }

    /**
     * 290 map-effect form: per-axis pixel amplitudes instead of the
     * 280 packed nibbles. A zero amplitude leaves that axis still.
     */
    fun configureAmplitude(dx: Int, dy: Int, duration: Int, tileSize: Int) {
        val tile = tileSize.coerceAtLeast(1)
        for ((axis, amplitude) in axes.zip(listOf(dx, dy))) {
            // Peak offset is power * 128 and pixels scale it by
            // tile / 2048, so this power peaks at the amplitude.
            axis.power = if (amplitude == 0) {
                0
            } else {
                ((kotlin.math.abs(amplitude).toLong() * 16 + tile / 2) / tile)
                    .coerceAtLeast(1).toInt()
            }
            axis.speed = 64
            axis.remaining = if (axis.power > 0) duration + 1 else 0
            axis.direction = 1
            if (axis.power == 0) axis.offset = 0
        }
    }

    fun tick(fps: Int) {
        for (axis in axes) {
            if (axis.remaining <= 0 && axis.offset == 0) continue
            val delta = (axis.direction * axis.power * axis.speed shl 6) /
                fps.coerceAtLeast(1) / 10
            if (axis.remaining > 1 ||
                axis.offset.toLong() * (axis.offset + delta) > 0
            ) {
                axis.offset += delta
            } else {
                axis.offset = 0
            }
            if (axis.offset > axis.power * 128) axis.direction = -1
            if (axis.offset < -128 * axis.power) axis.direction = 1
            if (axis.remaining in 1 until 100000) axis.remaining--
        }
    }

    fun pixels(tileSize: Int): Pair<Int, Int> {
        fun pixel(axis: Axis) = (axis.offset.toLong() * tileSize / 2048).toInt()
        return pixel(axes[0]) to pixel(axes[1])
    }

    fun reset() {
        for (axis in axes) {
            axis.power = 0
            axis.speed = 0
            axis.remaining = 0
            axis.direction = 1
            axis.offset = 0
        }
    }
}
