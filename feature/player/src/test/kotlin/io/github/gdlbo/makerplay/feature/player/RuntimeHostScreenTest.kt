package io.github.gdlbo.makerplay.feature.player

import androidx.compose.ui.unit.IntSize
import io.github.gdlbo.makerplay.feature.player.runtime.RendererFailure
import io.github.gdlbo.makerplay.feature.player.runtime.rendererFailure
import io.github.gdlbo.makerplay.feature.player.runtime.isFatalJavaScriptBootError
import io.github.gdlbo.makerplay.feature.player.runtime.shouldFailRendererEvent
import io.github.gdlbo.makerplay.feature.player.runtime.shouldHostRuntimeOverlayPopup
import io.github.gdlbo.makerplay.feature.player.runtime.components.RuntimeFailureUi
import io.github.gdlbo.makerplay.feature.player.runtime.components.buildRuntimeFailureReport
import io.github.gdlbo.makerplay.feature.player.runtime.components.recordJavaScriptError
import io.github.gdlbo.makerplay.feature.player.runtime.components.shouldShowRuntimeErrorChip
import io.github.gdlbo.makerplay.feature.player.runtime.components.totalJavaScriptErrors
import io.github.gdlbo.makerplay.runtime.api.RuntimeEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHostScreenTest {
    @Test
    fun rendererFailureIsAcceptedOnlyForTheActiveSession() {
        assertNull(
            rendererFailure(
                "active",
                RuntimeEvent.RendererProcessGone("stale", didCrash = true),
            ),
        )
        assertEquals(
            RendererFailure.CRASHED,
            rendererFailure(
                "active",
                RuntimeEvent.RendererProcessGone("active", didCrash = true),
            ),
        )
        assertEquals(
            RendererFailure.STOPPED,
            rendererFailure(
                "active",
                RuntimeEvent.RendererProcessGone("active", didCrash = false),
            ),
        )
        assertEquals(
            RendererFailure.UNRESPONSIVE,
            rendererFailure(
                "active",
                RuntimeEvent.RendererUnresponsive("active"),
            ),
        )
        assertNull(
            rendererFailure(
                "active",
                RuntimeEvent.RendererUnresponsive("stale"),
            ),
        )
    }

    @Test
    fun unresponsiveRendererDoesNotFailTheSession() {
        val event = RuntimeEvent.RendererUnresponsive("active")
        assertNull(shouldFailRendererEvent("active", gameReady = false, event = event))
        assertNull(shouldFailRendererEvent("stale", gameReady = false, event = event))
        assertNull(shouldFailRendererEvent("active", gameReady = true, event = event))
        assertEquals(
            RendererFailure.CRASHED,
            shouldFailRendererEvent(
                "active",
                gameReady = true,
                event = RuntimeEvent.RendererProcessGone("active", didCrash = true),
            ),
        )
    }

    @Test
    fun uncaughtJavascriptErrorsFailBootButPluginLogsDoNot() {
        assertTrue(
            isFatalJavaScriptBootError(
                "Uncaught SyntaxError: Unexpected end of JSON input",
            ),
        )
        assertTrue(isFatalJavaScriptBootError("Uncaught TypeError: undefined"))
        assertFalse(isFatalJavaScriptBootError("Failed to load image"))
        assertFalse(isFatalJavaScriptBootError(""))
    }

    @Test
    fun overlayPopupUsedOnlyForNonWebViewBackends() {
        val viewport = IntSize(1920, 1080)
        assertTrue(
            shouldHostRuntimeOverlayPopup(
                backendId = "wolf-native",
                gameReady = true,
                runtimeViewport = viewport,
                imeVisible = false,
            ),
        )
        assertFalse(
            shouldHostRuntimeOverlayPopup(
                backendId = "webview",
                gameReady = true,
                runtimeViewport = viewport,
                imeVisible = false,
            ),
        )
        assertFalse(
            shouldHostRuntimeOverlayPopup(
                backendId = "wolf-native",
                gameReady = true,
                runtimeViewport = viewport,
                imeVisible = true,
            ),
        )
        assertFalse(
            shouldHostRuntimeOverlayPopup(
                backendId = "wolf-native",
                gameReady = false,
                runtimeViewport = viewport,
                imeVisible = false,
            ),
        )
        assertFalse(
            shouldHostRuntimeOverlayPopup(
                backendId = "wolf-native",
                gameReady = true,
                runtimeViewport = IntSize.Zero,
                imeVisible = false,
            ),
        )
    }

    @Test
    fun copiedFailureReportContainsReasonDetailsAndRuntimeLog() {
        val report = buildRuntimeFailureReport(
            failure = RuntimeFailureUi(
                title = "Game stopped",
                reason = "Renderer crashed",
                technicalDetails = "WebView process exited",
            ),
            logs = "runtime.renderer_gone",
            technicalDetailsLabel = "Technical details",
            logsLabel = "Runtime logs",
            logsUnavailable = "No logs",
        )

        assertEquals(
            """
                Game stopped
                Renderer crashed

                Technical details
                WebView process exited

                Runtime logs
                runtime.renderer_gone
            """.trimIndent(),
            report,
        )
    }

    @Test
    fun repeatedAntiCrashErrorsFoldIntoOneCountedEntry() {
        val message = "[PI_AntiCrash] SceneManager.updateScene: Cannot read properties " +
            "of undefined (reading 'height')\nTypeError: Cannot read properties of undefined"
        var errors = recordJavaScriptError(emptyList(), message, "PI_AntiCrash_Speed.js", 115)
        errors = recordJavaScriptError(
            errors,
            message.replace("height')", "height') (x1056)"),
            "PI_AntiCrash_Speed.js",
            115,
        )
        assertEquals(1, errors.size)
        assertEquals(1056, errors.single().count)
        assertEquals(1056, totalJavaScriptErrors(errors))
        // Stuck on loading or already ready: the repeated TypeError shows.
        assertTrue(shouldShowRuntimeErrorChip(errors, gameReady = false, dismissedSignature = null))
        assertTrue(shouldShowRuntimeErrorChip(errors, gameReady = true, dismissedSignature = null))
        assertFalse(
            shouldShowRuntimeErrorChip(errors, gameReady = true, errors.single().signature),
        )
    }

    @Test
    fun singleBenignErrorOnlyGetsBadgeOnceGameIsReady() {
        val errors = recordJavaScriptError(
            emptyList(),
            "The AudioContext encountered an error from the audio device",
            "index.html",
            0,
        )
        assertFalse(shouldShowRuntimeErrorChip(errors, gameReady = true, dismissedSignature = null))
        assertTrue(shouldShowRuntimeErrorChip(errors, gameReady = false, dismissedSignature = null))
        assertEquals(errors, recordJavaScriptError(errors, "  ", "index.html", 0))
    }
}
