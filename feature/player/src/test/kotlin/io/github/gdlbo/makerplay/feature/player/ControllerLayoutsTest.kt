package io.github.gdlbo.makerplay.feature.player

import io.github.gdlbo.makerplay.feature.player.controller.model.ControllerLayouts
import io.github.gdlbo.makerplay.feature.player.controller.model.ControllerMode
import io.github.gdlbo.makerplay.feature.player.controller.model.DefaultGamepadProfile
import io.github.gdlbo.makerplay.feature.player.controller.model.DefaultKeyboardProfile
import io.github.gdlbo.makerplay.feature.player.controller.model.GamepadPreset
import io.github.gdlbo.makerplay.feature.player.controller.model.gamepadPresetProfile
import io.github.gdlbo.makerplay.feature.player.controller.model.scaledBy
import io.github.gdlbo.makerplay.feature.player.controller.model.withGlobalOpacity
import io.github.gdlbo.makerplay.input.VirtualControllerProfileValidator
import io.github.gdlbo.makerplay.input.GameAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerLayoutsTest {
    @Test
    fun `reset restores only the active layout`() {
        val changedGamepad = DefaultGamepadProfile.copy(
            controls = DefaultGamepadProfile.controls.map {
                if (it.id == "enter") it.copy(action = GameAction.MENU) else it
            },
        )
        val changedKeyboard = DefaultKeyboardProfile.copy(
            controls = DefaultKeyboardProfile.controls.dropLast(1),
        )
        val layouts = ControllerLayouts(
            mode = ControllerMode.GAMEPAD,
            gamepad = changedGamepad,
            keyboard = changedKeyboard,
        )

        val resetGamepad = layouts.resetActive()

        assertEquals(ControllerMode.GAMEPAD, resetGamepad.mode)
        assertEquals(DefaultGamepadProfile, resetGamepad.gamepad)
        assertEquals(changedKeyboard, resetGamepad.keyboard)
        assertNotEquals(DefaultKeyboardProfile, resetGamepad.keyboard)

        val resetKeyboard = layouts.copy(mode = ControllerMode.KEYBOARD).resetActive()

        assertEquals(ControllerMode.KEYBOARD, resetKeyboard.mode)
        assertEquals(changedGamepad, resetKeyboard.gamepad)
        assertEquals(DefaultKeyboardProfile, resetKeyboard.keyboard)
        assertNotEquals(DefaultGamepadProfile, resetKeyboard.gamepad)
    }

    @Test
    fun `reset restores the supplied default for the active layout`() {
        val customDefault = DefaultGamepadProfile.copy(
            controls = DefaultGamepadProfile.controls.map {
                if (it.id == "enter") it.copy(x = it.x + .05f) else it
            },
        )
        val layouts = ControllerLayouts(
            gamepad = DefaultGamepadProfile.copy(
                controls = DefaultGamepadProfile.controls.dropLast(1),
            ),
        )

        val reset = layouts.resetActive(ControllerLayouts(gamepad = customDefault))

        assertEquals(customDefault, reset.gamepad)
        assertEquals(DefaultKeyboardProfile, reset.keyboard)
    }

    @Test
    fun `gamepad presets are valid and sized compact standard large`() {
        val compact = gamepadPresetProfile(GamepadPreset.COMPACT)
        val standard = gamepadPresetProfile(GamepadPreset.STANDARD)
        val large = gamepadPresetProfile(GamepadPreset.LARGE)
        listOf(compact, standard, large).forEach(VirtualControllerProfileValidator::validate)
        fun dpadWidth(profile: io.github.gdlbo.makerplay.input.VirtualControllerProfile) =
            profile.controls.first { it.id == "dpad" }.width
        assertTrue(dpadWidth(compact) < dpadWidth(standard))
        assertTrue(dpadWidth(standard) < dpadWidth(large))
        assertEquals(
            compact.controls.map { it.id },
            large.controls.map { it.id },
        )
    }

    @Test
    fun `global opacity and size keep controls inside the canvas`() {
        val faded = DefaultGamepadProfile.withGlobalOpacity(.35f)
        assertTrue(faded.controls.all { it.opacity == .35f })

        val grown = DefaultGamepadProfile.scaledBy(1.6f)
        VirtualControllerProfileValidator.validate(grown)
        assertTrue(grown.controls.all { it.x + it.width <= 1f && it.y + it.height <= 1f })
        assertTrue(
            grown.controls.first { it.id == "enter" }.width >
                DefaultGamepadProfile.controls.first { it.id == "enter" }.width,
        )

        val shrunk = grown.scaledBy(.5f)
        VirtualControllerProfileValidator.validate(shrunk)
    }

    @Test
    fun `extended gamepad presets are valid and distinct`() {
        val profiles = GamepadPreset.entries.map(::gamepadPresetProfile)
        assertEquals(profiles.size, profiles.toSet().size)
        profiles.forEach { profile ->
            VirtualControllerProfileValidator.validate(profile)
            assertEquals("gamepad", profile.id)
            assertTrue(profile.controls.all { it.x + it.width <= 1.001f })
            assertTrue(profile.controls.all { it.y + it.height <= 1.001f })
        }
        val leftDpad = gamepadPresetProfile(GamepadPreset.LEFT_HANDED)
            .controls.first { it.id == "dpad" }
        assertTrue(leftDpad.x > 0.5f)
        val rpg = gamepadPresetProfile(GamepadPreset.RPG_CLASSIC)
        assertTrue(rpg.controls.any { it.action == GameAction.PAGE_UP })
        assertTrue(rpg.controls.any { it.action == GameAction.PAGE_DOWN })
    }
}
