package io.github.gdlbo.makerplay.vfs

import io.github.gdlbo.makerplay.codec.AssetCodecRegistry
import io.github.gdlbo.makerplay.codec.RpgMakerAssetCodec
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

class GameMountException(message: String) : IllegalStateException(message)

/** A mounted game plus the System.json metadata parsed once during mount. */
data class MountedGame(
    val fileSystem: GameFileSystem,
    val systemMetadata: SystemJsonMetadata,
)

object RpgMakerGameMount {
    fun open(
        root: File,
        indexRoot: File = root,
        codecFactory: (hexKey: String) -> io.github.gdlbo.makerplay.codec.AssetCodec =
            RpgMakerAssetCodec::fromHexKey,
        entryScanner: (() -> List<IndexedGameFile>?)? = null,
    ): GameFileSystem =
        openWithSystemMetadata(root, indexRoot, codecFactory, entryScanner).fileSystem

    /**
     * Like [open], but also returns the [SystemJsonMetadata] read while
     * mounting, so boot code does not re-read and re-parse System.json.
     * For a CryptoJS-protected System.json the metadata carries only the
     * recovered encryption flags/key; the remaining fields are null.
     */
    fun openWithSystemMetadata(
        root: File,
        indexRoot: File = root,
        codecFactory: (hexKey: String) -> io.github.gdlbo.makerplay.codec.AssetCodec =
            RpgMakerAssetCodec::fromHexKey,
        entryScanner: (() -> List<IndexedGameFile>?)? = null,
    ): MountedGame {
        val index = try {
            // Direct installs keep the index in private storage (indexRoot != root).
            // Reuse it when still valid; rebuild only when GameFileIndex.read rejects stale metadata.
            GameFileIndex.loadOrBuild(root, indexRoot, entryScanner)
        } catch (_: Exception) {
            throw GameMountException("The imported game index is unavailable.")
        }
        val metadata = readSystemMetadata(GameFileSystem(index), index)
        val encrypted = metadata.hasEncryptedImages == true || metadata.hasEncryptedAudio == true
        val codecs = if (encrypted) {
            val codec = try {
                codecFactory(metadata.encryptionKey.orEmpty())
            } catch (_: IllegalArgumentException) {
                throw GameMountException("The imported game has invalid encryption metadata.")
            }
            AssetCodecRegistry.of(codec)
        } else {
            AssetCodecRegistry.EMPTY
        }
        return MountedGame(GameFileSystem(index, codecs = codecs), metadata)
    }

    private fun readSystemMetadata(
        vfs: GameFileSystem,
        index: GameFileIndex,
    ): SystemJsonMetadata {
        val result = vfs.open(SYSTEM_JSON_PATH)
        if (result !is VfsOpenResult.Found || result.contentLength > MAX_SYSTEM_JSON_BYTES) {
            if (result is VfsOpenResult.Found) result.stream.close()
            throw GameMountException("The imported game has invalid system metadata.")
        }
        val bytes = result.stream.use { it.readUpTo(MAX_SYSTEM_JSON_BYTES + 1) }
        if (bytes.size > MAX_SYSTEM_JSON_BYTES) {
            throw GameMountException("The imported game has invalid system metadata.")
        }
        parseSystemMetadata(bytes)?.let { return it }
        if (!RpgMakerProtectedData.isCryptoJsOpenSslBase64(bytes)) {
            throw GameMountException("The imported game has invalid system metadata.")
        }
        return try {
            recoverProtectedMetadata(index)
        } catch (_: Exception) {
            throw GameMountException("The imported game has invalid system metadata.")
        }
    }

    private fun parseSystemMetadata(bytes: ByteArray): SystemJsonMetadata? = try {
        val text = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        SystemJsonMetadata.parse(text)
    } catch (_: Exception) {
        null
    }

    private fun recoverProtectedMetadata(index: GameFileIndex): SystemJsonMetadata {
        val encryptedImages = ENCRYPTED_IMAGE_EXTENSIONS.any { index.entriesWithExtension(it).isNotEmpty() }
        val encryptedAudio = ENCRYPTED_AUDIO_EXTENSIONS.any { index.entriesWithExtension(it).isNotEmpty() }
        if (!encryptedImages && !encryptedAudio) {
            return SystemJsonMetadata(hasEncryptedImages = false, hasEncryptedAudio = false)
        }
        val png = ENCRYPTED_PNG_EXTENSIONS.firstNotNullOfOrNull {
            index.entriesWithExtension(it).firstOrNull()
        }
            ?: throw IllegalArgumentException("Protected game has no recoverable image key")
        val file =
            index.file(png) ?: throw IllegalArgumentException("Encrypted image is unavailable")
        val header = file.inputStream().use { it.readUpTo(ENCRYPTED_PNG_HEADER_BYTES) }
        val key = RpgMakerAssetCodec.recoverHexKeyFromEncryptedPngHeader(header)
        return SystemJsonMetadata(
            hasEncryptedImages = encryptedImages,
            hasEncryptedAudio = encryptedAudio,
            encryptionKey = key,
        )
    }

    private const val SYSTEM_JSON_PATH = "data/System.json"
    private const val MAX_SYSTEM_JSON_BYTES = 2 * 1024 * 1024
    private const val ENCRYPTED_PNG_HEADER_BYTES = 32
    private val ENCRYPTED_PNG_EXTENSIONS = listOf("png_", "rpgmvp")
    private val ENCRYPTED_IMAGE_EXTENSIONS = ENCRYPTED_PNG_EXTENSIONS
    private val ENCRYPTED_AUDIO_EXTENSIONS = listOf("ogg_", "m4a_", "rpgmvo", "rpgmvm")
}

private fun java.io.InputStream.readUpTo(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var total = 0
    while (total < buffer.size) {
        val read = read(buffer, total, buffer.size - total)
        if (read < 0) break
        total += read
    }
    return buffer.copyOf(total)
}