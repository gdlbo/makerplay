package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative
import java.io.File

data class ArchiveExtraction(val files: Long, val writtenBytes: Long)

data class DecryptCopyResult(
    val decryptedFiles: Long,
    val copiedFiles: Long,
    val skippedFiles: Long,
    val writtenBytes: Long,
)

/**
 * Native archive extraction and decrypt-copy for import/export flows.
 * Passwords and keys are passed in memory only and never persisted.
 */
object NativeGameTools {
    fun isAvailable(): Boolean = RpgmNative.isAvailable()

    /**
     * Extracts a ZIP or 7z archive into [destination] (created when missing).
     * Throws IllegalArgumentException with a user-readable reason on failure,
     * including a wrong or missing [password].
     */
    fun extractArchive(
        archive: File,
        destination: File,
        password: String?,
    ): ArchiveExtraction {
        checkAvailable()
        val parts = RpgmNative.nativeExtractArchive(
            archive.absolutePath,
            destination.absolutePath,
            password.orEmpty(),
        ).split(':')
        require(parts.size == 2) { "Invalid native archive report" }
        return ArchiveExtraction(parts[0].toLong(), parts[1].toLong())
    }

    /**
     * Copies [root] into [destination] with encrypted MV/MZ assets decrypted
     * to plain extensions. The source tree is never modified.
     */
    fun decryptCopyTree(
        root: File,
        destination: File,
        encryptionKeyHex: String,
    ): DecryptCopyResult {
        checkAvailable()
        val parts = RpgmNative.nativeDecryptCopyTree(
            root.absolutePath,
            destination.absolutePath,
            encryptionKeyHex,
        ).split(':')
        require(parts.size == 4) { "Invalid native decrypt report" }
        return DecryptCopyResult(
            decryptedFiles = parts[0].toLong(),
            copiedFiles = parts[1].toLong(),
            skippedFiles = parts[2].toLong(),
            writtenBytes = parts[3].toLong(),
        )
    }

    private fun checkAvailable() {
        check(RpgmNative.isAvailable()) { "Native library is unavailable" }
    }
}
