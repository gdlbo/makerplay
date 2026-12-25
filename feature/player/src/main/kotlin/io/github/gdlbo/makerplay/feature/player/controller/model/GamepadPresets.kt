package io.github.gdlbo.makerplay.feature.player.controller.model

import io.github.gdlbo.makerplay.input.GameAction
import io.github.gdlbo.makerplay.input.VirtualControl
import io.github.gdlbo.makerplay.input.VirtualControlShape
import io.github.gdlbo.makerplay.input.VirtualControlType
import io.github.gdlbo.makerplay.input.VirtualControllerProfile
import io.github.gdlbo.makerplay.input.VirtualControllerProfileValidator

/** Built-in gamepad layout sizes, applied over the current per-game layout. */
internal enum class GamepadPreset {
    COMPACT,
    STANDARD,
    LARGE,
    LEFT_HANDED,
    MINIMAL,
    RPG_CLASSIC,
}

internal fun gamepadPresetProfile(preset: GamepadPreset): VirtualControllerProfile = when (preset) {
    GamepadPreset.COMPACT -> CompactGamepadProfile
    GamepadPreset.STANDARD -> DefaultGamepadProfile
    GamepadPreset.LARGE -> LargeGamepadProfile
    GamepadPreset.LEFT_HANDED -> LeftHandedGamepadProfile
    GamepadPreset.MINIMAL -> MinimalGamepadProfile
    GamepadPreset.RPG_CLASSIC -> RpgClassicGamepadProfile
}

/** Standard layout mirrored for left-thumb play. */
internal val LeftHandedGamepadProfile = DefaultGamepadProfile.copy(
    controls = DefaultGamepadProfile.controls.map { control ->
        control.copy(x = 1f - control.x - control.width)
    },
).also(VirtualControllerProfileValidator::validate)

internal val MinimalGamepadProfile = VirtualControllerProfile(
    id = "gamepad",
    controls = listOf(
        presetDPad(x = .03f, y = .58f, width = .18f, height = .36f).copy(opacity = .55f),
        presetButton("enter", GameAction.OK, .86f, .66f, .11f, .24f, keyCode = 66)
            .copy(opacity = .55f),
        presetButton("escape", GameAction.CANCEL, .73f, .72f, .10f, .20f, keyCode = 111)
            .copy(opacity = .55f),
    ),
).also(VirtualControllerProfileValidator::validate)

/** Z/X confirm/cancel with Q/W page keys for lists and shops. */
internal val RpgClassicGamepadProfile = VirtualControllerProfile(
    id = "gamepad",
    controls = listOf(
        presetDPad(x = .03f, y = .56f, width = .19f, height = .36f),
        presetButton("key-z", GameAction.OK, .87f, .70f, .095f, .20f, keyCode = 54)
            .copy(label = "Z"),
        presetButton("key-x", GameAction.CANCEL, .755f, .75f, .09f, .18f, keyCode = 52)
            .copy(label = "X"),
        presetButton("shift", GameAction.SHIFT, .755f, .52f, .09f, .16f, keyCode = 59),
        presetButton("menu", GameAction.MENU, .87f, .47f, .095f, .16f, keyCode = 82),
        presetButton("page-up", GameAction.PAGE_UP, .64f, .52f, .08f, .14f, keyCode = 45)
            .copy(label = "Q"),
        presetButton("page-down", GameAction.PAGE_DOWN, .64f, .70f, .08f, .14f, keyCode = 51)
            .copy(label = "W"),
    ),
).also(VirtualControllerProfileValidator::validate)

internal val CompactGamepadProfile = VirtualControllerProfile(
    id = "gamepad",
    controls = listOf(
        presetDPad(x = .025f, y = .66f, width = .14f, height = .25f),
        presetButton("enter", GameAction.OK, .885f, .72f, .075f, .16f, keyCode = 66),
        presetButton("escape", GameAction.CANCEL, .79f, .76f, .07f, .14f, keyCode = 111),
        presetButton("shift", GameAction.SHIFT, .79f, .58f, .07f, .13f, keyCode = 59),
        presetButton("menu", GameAction.MENU, .885f, .53f, .075f, .13f, keyCode = 82),
    ),
).also(VirtualControllerProfileValidator::validate)

internal val LargeGamepadProfile = VirtualControllerProfile(
    id = "gamepad",
    controls = listOf(
        presetDPad(x = .02f, y = .50f, width = .24f, height = .43f),
        presetButton("enter", GameAction.OK, .855f, .64f, .125f, .26f, keyCode = 66),
        presetButton("escape", GameAction.CANCEL, .705f, .71f, .115f, .23f, keyCode = 111),
        presetButton("shift", GameAction.SHIFT, .705f, .45f, .115f, .21f, keyCode = 59),
        presetButton("menu", GameAction.MENU, .855f, .38f, .125f, .21f, keyCode = 82),
    ),
).also(VirtualControllerProfileValidator::validate)

private fun presetDPad(x: Float, y: Float, width: Float, height: Float) = VirtualControl(
    id = "dpad",
    type = VirtualControlType.D_PAD,
    action = GameAction.UP,
    x = x,
    y = y,
    width = width,
    height = height,
    opacity = .78f,
    shape = VirtualControlShape.CIRCLE,
    color = 0xFF2A2E33.toInt(),
)

private fun presetButton(
    id: String,
    action: GameAction,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    keyCode: Int,
) = VirtualControl(
    id = id,
    type = VirtualControlType.BUTTON,
    action = action,
    x = x,
    y = y,
    width = width,
    height = height,
    opacity = .78f,
    shape = VirtualControlShape.CIRCLE,
    color = 0xFF2A2E33.toInt(),
    keyCode = keyCode,
)

/** Sets one opacity on every control, keeping per-control geometry and mapping. */
internal fun VirtualControllerProfile.withGlobalOpacity(opacity: Float): VirtualControllerProfile =
    copy(controls = controls.map { it.copy(opacity = opacity.coerceIn(.2f, 1f)) })
        .also(VirtualControllerProfileValidator::validate)

/**
 * Scales every control around its own center. Sizes and positions are clamped
 * to the normalized canvas, so repeated scaling cannot push controls off-screen.
 */
internal fun VirtualControllerProfile.scaledBy(factor: Float): VirtualControllerProfile {
    val scale = factor.coerceIn(.5f, 2f)
    return copy(
        controls = controls.map { control ->
            val width = (control.width * scale).coerceIn(.02f, 1f)
            val height = (control.height * scale).coerceIn(.02f, 1f)
            val centerX = control.x + control.width / 2f
            val centerY = control.y + control.height / 2f
            control.copy(
                x = (centerX - width / 2f).coerceIn(0f, 1f - width),
                y = (centerY - height / 2f).coerceIn(0f, 1f - height),
                width = width,
                height = height,
            )
        },
    ).also(VirtualControllerProfileValidator::validate)
}
