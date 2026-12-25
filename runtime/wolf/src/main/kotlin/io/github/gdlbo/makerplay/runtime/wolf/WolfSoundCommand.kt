package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand

/**
 * One resolved sound request (opcode 140), mirroring `SoundRequest` in the
 * Rust runtime (`sound_command.rs`) so both engines agree on the layout.
 *
 * Channels 0 and 1 loop (one voice each, a new request replaces it);
 * channel 2 is one-shot and voices stack. A [resourceId] of `0xFFFF` is a
 * stop for the channel: [fadeFrames] 0 stops at once, otherwise the voice
 * fades out over that many frames. On a play request [fadeFrames] is the
 * fade-in length. [volumePercent] and [frequencyPercent] come from the
 * resource entry in the system database, where 0 means 100.
 */
data class WolfSoundRequest(
    val channel: Int,
    val resourceId: Int,
    val dataPath: String,
    val volumePercent: Int,
    val frequencyPercent: Int,
    val fadeFrames: Int,
    val looping: Boolean,
) {
    val isStop: Boolean get() = resourceId == STOP_RESOURCE_ID

    companion object {
        const val STOP_RESOURCE_ID = 0xFFFF
    }
}

/** Gain [remaining] frames before a fade from [from] to [to] ends. */
internal fun wolfSoundFadeGain(from: Float, to: Float, total: Int, remaining: Int): Float {
    if (total <= 0) return to
    val progress = (total - remaining).toFloat() / total.toFloat()
    return from + (to - from) * progress.coerceIn(0f, 1f)
}

object WolfSoundCommand {

    /** True when [command] is the resource-form stop, which needs no database. */
    fun isStop(command: EventCommand): Boolean {
        if (command.commandType != 140) return false
        val options = command.params.getOrNull(0) ?: return false
        return ((options ushr 8) and 0xFFFF) == WolfSoundRequest.STOP_RESOURCE_ID &&
            options and 0xF == 0
    }

    /**
     * Resolves the resource form of opcode 140 against the system database.
     * File/control forms (a nonzero low nibble in the options word, nonzero
     * words past the fade length) fail explicitly instead of being guessed
     * at, exactly as in the Rust resolver. [database] may be null only for
     * a stop request.
     */
    fun resolveResource(
        command: EventCommand,
        database: WolfDatabase?,
    ): Result<WolfSoundRequest> = runCatching {
        require(command.commandType == 140) { "not a sound command" }
        require(command.params.drop(2).all { it == 0 }) {
            "extended sound controls are not implemented"
        }
        val options = command.params.getOrNull(0)
            ?: throw IllegalArgumentException("sound command has no options")
        val channel = (options ushr 4) and 0xF
        val resourceId = (options ushr 8) and 0xFFFF
        val stop = resourceId == WolfSoundRequest.STOP_RESOURCE_ID
        require((stop || options and 0xFF00_0000.toInt() == 0) && options and 0xF == 0) {
            "unsupported sound source/control options ${options.toString(16)}"
        }
        require(channel <= 2) { "unsupported sound channel $channel" }
        val fadeFrames = (command.params.getOrNull(1) ?: 0).coerceAtLeast(0)
        if (stop) {
            return@runCatching WolfSoundRequest(
                channel = channel,
                resourceId = resourceId,
                dataPath = "",
                volumePercent = 100,
                frequencyPercent = 100,
                fadeFrames = fadeFrames,
                looping = false,
            )
        }
        val bank = database?.bank(WolfDatabase.Kind.SYSTEM)
            ?: throw IllegalArgumentException("sound system database is absent")
        val soundType = bank.typeAt(channel + 1)
            ?: throw IllegalArgumentException("sound resource list is absent")
        require(soundType.entries.getOrNull(resourceId) != null) {
            "sound resource $resourceId is absent from channel $channel"
        }
        require(
            soundType.isStringField(0) &&
                soundType.isNumberField(1) &&
                soundType.isNumberField(2),
        ) { "invalid sound resource field layout" }
        val name = soundType.readString(resourceId, 0).replace('\\', '/')
        require(name.isNotEmpty()) { "sound resource $resourceId has no file" }
        fun percent(field: Int): Int {
            val raw = soundType.readNumber(resourceId, field)
            return if (raw == 0) 100 else raw
        }
        WolfSoundRequest(
            channel = channel,
            resourceId = resourceId,
            dataPath = if (name.startsWith("Data/")) name else "Data/$name",
            volumePercent = percent(1),
            frequencyPercent = percent(2),
            fadeFrames = fadeFrames,
            looping = channel < 2,
        )
    }
}
