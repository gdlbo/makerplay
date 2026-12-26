package io.github.gdlbo.makerplay.runtime.wolf

/**
 * JNI access to the Rust `.wolf` archive reader (`archive_jni.rs`).
 *
 * The Rust side caches opened deployments per root/key, so repeated reads
 * do not reparse archive tables. Keys cross JNI as raw bytes: archive key
 * derivation is byte-exact and a Shift-JIS key string would not survive a
 * decode/re-encode round trip. All calls degrade to null/empty when the
 * native library is unavailable.
 */
object WolfArchiveNative {

    val isAvailable: Boolean
        get() = WolfNativeJni.tryCreate() != null

    /** Deployment-relative paths of every readable archive entry. */
    fun listPaths(root: String, key: ByteArray): List<String> {
        if (!isAvailable) return emptyList()
        return nativeListPaths(root, key)
            ?.split('\n')
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    }

    /** One line per archive (`path: DX8 mode (n entries)`), or the open error. */
    fun summaries(root: String, key: ByteArray): String =
        if (isAvailable) nativeSummaries(root, key).orEmpty() else ""

    fun read(root: String, key: ByteArray, path: String): ByteArray? =
        if (isAvailable) nativeRead(root, key, path) else null

    fun close(root: String, key: ByteArray) {
        if (isAvailable) nativeClose(root, key)
    }

    /** Renders a Standard MIDI File to WAV bytes with the built-in synth. */
    fun renderMidiWav(data: ByteArray): ByteArray? =
        if (isAvailable) nativeRenderMidiWav(data) else null

    /**
     * Decodes audio bytes with the Rust decoders to WAV bytes: Ogg/Vorbis,
     * Ogg/Opus, MP3, FLAC, AAC, AIFF, MIDI, and an OGV's audio track
     * (Android has no Theora decoder, so MediaPlayer drops the sound with
     * the picture). Null when undecodable, WMA included.
     */
    fun decodeAudioWav(data: ByteArray, extension: String): ByteArray? =
        if (isAvailable) nativeDecodeAudioWav(data, extension) else null

    /** File form of [decodeAudioWav] for loose files. */
    fun decodeAudioFileWav(path: String): ByteArray? =
        if (isAvailable) nativeDecodeAudioFileWav(path) else null

    private external fun nativeListPaths(root: String, key: ByteArray): String?

    private external fun nativeSummaries(root: String, key: ByteArray): String?

    private external fun nativeRead(root: String, key: ByteArray, path: String): ByteArray?

    private external fun nativeClose(root: String, key: ByteArray)

    private external fun nativeRenderMidiWav(data: ByteArray): ByteArray?

    private external fun nativeDecodeAudioWav(data: ByteArray, extension: String): ByteArray?

    private external fun nativeDecodeAudioFileWav(path: String): ByteArray?
}
