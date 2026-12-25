package io.github.gdlbo.makerplay.runtime.wolf

/**
 * JNI access to the Rust `.wolf` archive reader (`archive_jni.rs`).
 *
 * The Rust side caches opened deployments per root/key, so repeated reads
 * do not reparse archive tables. All calls degrade to null/empty when the
 * native library is unavailable.
 */
object WolfArchiveNative {

    val isAvailable: Boolean
        get() = WolfNativeJni.tryCreate() != null

    /** Deployment-relative paths of every readable archive entry. */
    fun listPaths(root: String, key: String): List<String> {
        if (!isAvailable) return emptyList()
        return nativeListPaths(root, key)
            ?.split('\n')
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    }

    /** One line per archive (`path: DX8 mode (n entries)`), or the open error. */
    fun summaries(root: String, key: String): String =
        if (isAvailable) nativeSummaries(root, key).orEmpty() else ""

    fun read(root: String, key: String, path: String): ByteArray? =
        if (isAvailable) nativeRead(root, key, path) else null

    fun close(root: String, key: String) {
        if (isAvailable) nativeClose(root, key)
    }

    /** Renders a Standard MIDI File to WAV bytes with the built-in synth. */
    fun renderMidiWav(data: ByteArray): ByteArray? =
        if (isAvailable) nativeRenderMidiWav(data) else null

    private external fun nativeListPaths(root: String, key: String): String?

    private external fun nativeSummaries(root: String, key: String): String?

    private external fun nativeRead(root: String, key: String, path: String): ByteArray?

    private external fun nativeClose(root: String, key: String)

    private external fun nativeRenderMidiWav(data: ByteArray): ByteArray?
}
