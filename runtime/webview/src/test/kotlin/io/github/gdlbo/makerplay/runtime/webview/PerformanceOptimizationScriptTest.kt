package io.github.gdlbo.makerplay.runtime.webview

import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceOptimizationScriptTest {
    @Test
    fun `performance package covers downscale compensation and frame throttles`() {
        val script = runtimeAsset("performance-optimization.js")
        // Behaviour is exercised by src/test/js/performance-optimization.test.cjs;
        // this gate keeps the shipped asset wired to the same hooks.
        for (marker in listOf(
            "installDevicePixelRatioCap",
            "GC_MAX_IDLE = 600",
            "GC_MAX_CHECK_COUNT = 120",
            "installTilemapOptimization",
            "upperLayerHasTiles",
            "installCharacterCulling",
            "installAudioErrorThrottle",
            "installWeatherCap",
            "installDownscaledBitmapCompensation",
            "x-makerplay-original-width",
            "bitmapDownscaleCap",
        )) {
            assertTrue(marker, script.contains(marker))
        }
    }
}
