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
 * fade-in length (looping channels), [delayFrames] the wait before an SE
 * starts, [startMs] the playback offset and [loopPointMs] the loop
 * restart offset. A filename request carries [resourceId] -1.
 * [process] is 0 for playback, 1 for preload into the sound cache,
 * 2 for releasing the named cached entry and 3 for releasing every
 * cached entry; preload/release never start or stop a voice, and a
 * stop-form operand under them names no resource.
 */
data class WolfSoundRequest(
    val channel: Int,
    val resourceId: Int,
    val dataPath: String,
    val volumePercent: Int,
    val frequencyPercent: Int,
    val fadeFrames: Int,
    val looping: Boolean,
    val startMs: Int = 0,
    val loopPointMs: Int = 0,
    val delayFrames: Int = 0,
    val process: Int = PROCESS_PLAY,
) {
    val isStop: Boolean get() = resourceId == STOP_RESOURCE_ID
    val isPreload: Boolean get() = process == PROCESS_PRELOAD
    val isRelease: Boolean get() = process == PROCESS_RELEASE
    val isFreeMemory: Boolean get() = process == PROCESS_FREE_MEMORY

    companion object {
        const val STOP_RESOURCE_ID = 0xFFFF
        const val PROCESS_PLAY = 0
        const val PROCESS_PRELOAD = 1
        const val PROCESS_RELEASE = 2
        const val PROCESS_FREE_MEMORY = 3
    }
}

/** Gain [remaining] frames before a fade from [from] to [to] ends. */
internal fun wolfSoundFadeGain(from: Float, to: Float, total: Int, remaining: Int): Float {
    if (total <= 0) return to
    val progress = (total - remaining).toFloat() / total.toFloat()
    return from + (to - from) * progress.coerceIn(0f, 1f)
}

object WolfSoundCommand {

    /**
     * True when [command] stops its channel without needing the database:
     * the entry form with entry -1 (masked or sign-extended into the
     * source byte), or the filename form with an empty name.
     */
    fun isStop(command: EventCommand): Boolean {
        if (command.commandType != 140) return false
        val options = command.params.getOrNull(0) ?: return false
        if (options and 0xF != 0) return false
        val entry = ((options ushr 8) and 0xFFFF).toShort().toInt()
        val source = (options ushr 24) and 0xFF
        return when (source) {
            2 -> command.strings.firstOrNull().isNullOrBlank()
            0, 0xFF -> entry == -1
            else -> false
        }
    }

    /**
     * Resolves opcode 140 exactly as the Rust resolver does. The options
     * word packs process type (bits 0..3; 0 playback, 1 preload,
     * 2 release one preloaded entry, 3 release every preloaded entry),
     * channel (bits 4..7: 0 BGM, 1 BGS, 2 SE), a signed
     * system-database entry (bits 8..23; -1 stops) and the source type
     * (bits 24..31: 0 database entry, 1 variable naming an entry, 2
     * filename in the first string, empty meaning stop). The remaining
     * words are fade/delay frames, the entry variable, start position
     * in milliseconds, volume and frequency in percent (0 means 100)
     * and the loop point in milliseconds; any may be a variable
     * reference, read through [readNumber]. [expandFilename] expands
     * string escapes in a filename. [database] is only needed for entry
     * forms. Words past the eighth are accepted and not applied: an
     * extra word must not silence the whole request. The eighth word
     * itself (params[7]) is likewise not applied; its meaning is
     * not established, so it stays unapplied rather than guessed.
     */
    fun resolve(
        command: EventCommand,
        database: WolfDatabase?,
        readNumber: (Int) -> Int,
        expandFilename: (String) -> String,
    ): Result<WolfSoundRequest> = runCatching {
        require(command.commandType == 140) { "not a sound command" }
        val options = command.params.getOrNull(0)
            ?: throw IllegalArgumentException("sound command has no options")
        val process = options and 0xF
        require(process in 0..3) {
            "sound process type $process is not implemented"
        }
        val channel = (options ushr 4) and 0xF
        require(channel <= 2) { "unsupported sound channel $channel" }
        val headerEntry = ((options ushr 8) and 0xFFFF).toShort().toInt()
        val source = (options ushr 24) and 0xFF
        fun word(index: Int): Int {
            val raw = command.params.getOrNull(index) ?: 0
            return if (raw >= 1_000_000) readNumber(raw) else raw
        }
        val fadeOrDelay = word(1).coerceAtLeast(0)
        val startMs = word(3).coerceAtLeast(0)
        val loopPointMs = if (channel < 2) word(6).coerceAtLeast(0) else 0
        fun percent(index: Int): Int? = word(index).takeIf { it != 0 }
        fun stop() = WolfSoundRequest(
            channel = channel,
            resourceId = WolfSoundRequest.STOP_RESOURCE_ID,
            dataPath = "",
            volumePercent = 100,
            frequencyPercent = 100,
            fadeFrames = fadeOrDelay,
            looping = false,
            process = process,
        )
        fun play(
            resourceId: Int,
            dataPath: String,
            volumePercent: Int,
            frequencyPercent: Int,
            loopPoint: Int = loopPointMs,
        ) = WolfSoundRequest(
            channel = channel,
            resourceId = resourceId,
            dataPath = dataPath,
            volumePercent = volumePercent,
            frequencyPercent = frequencyPercent,
            fadeFrames = if (channel == 2) 0 else fadeOrDelay,
            looping = channel < 2,
            startMs = startMs,
            loopPointMs = if (channel < 2) loopPoint else 0,
            delayFrames = if (channel == 2) fadeOrDelay else 0,
            process = process,
        )
        fun dataPath(name: String): String =
            if (name.startsWith("Data/", ignoreCase = true)) name else "Data/$name"

        when (source) {
            2 -> {
                val expanded = expandFilename(command.strings.firstOrNull() ?: "")
                // Hidden filename form: name, then volume, frequency
                // and loop point on following lines.
                val lines = expanded.lines()
                val firstLine = lines.firstOrNull()?.trim() ?: ""
                val unexpanded = Regex("""\\[A-Za-z]+\[""").containsMatchIn(firstLine)
                require(!unexpanded) { "unexpanded sound filename $firstLine" }
                val name = firstLine.replace('\\', '/').trimStart('/')
                if (name.isEmpty()) return@runCatching stop()
                fun lineNumber(index: Int): Int? =
                    lines.getOrNull(index)?.trim()?.toIntOrNull()?.takeIf { it != 0 }
                play(
                    resourceId = -1,
                    dataPath = dataPath(name),
                    volumePercent = lineNumber(1) ?: percent(4) ?: 100,
                    frequencyPercent = lineNumber(2) ?: percent(5) ?: 100,
                    loopPoint = lineNumber(3)?.coerceAtLeast(0) ?: loopPointMs,
                )
            }
            0, 1, 0xFF -> {
                val entry = if (source == 1) word(2) else headerEntry
                if (entry == -1) return@runCatching stop()
                require(source != 0xFF) { "unsupported sound source type $source" }
                require(entry >= 0) { "unsupported sound entry $entry" }
                val bank = database?.bank(WolfDatabase.Kind.SYSTEM)
                    ?: throw IllegalArgumentException("sound system database is absent")
                val soundType = bank.typeAt(channel + 1)
                    ?: throw IllegalArgumentException("sound resource list is absent")
                require(soundType.entries.getOrNull(entry) != null) {
                    "sound resource $entry is absent from channel $channel"
                }
                require(
                    soundType.isStringField(0) &&
                        soundType.isNumberField(1) &&
                        soundType.isNumberField(2),
                ) { "invalid sound resource field layout" }
                val name = soundType.readString(entry, 0).replace('\\', '/')
                require(name.isNotEmpty()) { "sound resource $entry has no file" }
                fun entryPercent(field: Int): Int {
                    val raw = soundType.readNumber(entry, field)
                    return if (raw == 0) 100 else raw
                }
                play(
                    resourceId = entry,
                    dataPath = dataPath(name),
                    volumePercent = percent(4) ?: entryPercent(1),
                    frequencyPercent = percent(5) ?: entryPercent(2),
                )
            }
            else -> throw IllegalArgumentException(
                "unsupported sound source type $source",
            )
        }
    }

    /**
     * Entry-form resolution without variable access: variable sources
     * and variable-valued words read as 0, filename escapes stay
     * unexpanded. [database] may be null only for a stop or filename.
     */
    fun resolveResource(
        command: EventCommand,
        database: WolfDatabase?,
    ): Result<WolfSoundRequest> = resolve(command, database, { 0 }, { it })
}

/**
 * Bytes held for opcode 140 preload requests, keyed by the resolved
 * data path. Bounded by total bytes; the least recently used entry
 * goes first. A free-memory request removes its entry.
 */
class WolfSoundPreloadCache(
    private val maxBytes: Long = 64L * 1024 * 1024,
) {
    private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var totalBytes = 0L

    @Synchronized
    fun put(path: String, bytes: ByteArray) {
        entries.remove(path)?.let { totalBytes -= it.size }
        if (bytes.size > maxBytes) return
        entries[path] = bytes
        totalBytes += bytes.size
        val iterator = entries.entries.iterator()
        while (totalBytes > maxBytes && iterator.hasNext()) {
            totalBytes -= iterator.next().value.size
            iterator.remove()
        }
    }

    @Synchronized
    fun get(path: String): ByteArray? = entries[path]

    @Synchronized
    fun remove(path: String) {
        entries.remove(path)?.let { totalBytes -= it.size }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totalBytes = 0L
    }
}
