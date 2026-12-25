package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.GameDataSource
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException
import java.io.File

/**
 * Data source for deployments that store data inside `.wolf` archives.
 * Plain files still win when present; archive entries are read through the
 * Rust reader, which handles legacy DX3-DX6, classic/modern/ChaCha DX8 and
 * Pro archives, including LZ/Huffman-compressed entries.
 *
 * The custom archive key comes from [archiveKey] when given, otherwise from
 * `Game.dat`'s encryption key: a loose `Game.dat` first, then one readable
 * from the archives with the standard keys. If the archive holding
 * `Game.dat` itself needs an unknown custom key there is no key source, and
 * reads fail with the archive summaries in the message.
 */
class WolfArchiveGameDataSource(
    private val gameRoot: File,
    private val archiveKey: String = "",
) : GameDataSource {

    init {
        if (!gameRoot.isDirectory) {
            throw WolfFormatException("Game root is not a directory: ${gameRoot.path}")
        }
    }

    private val rootPath: String = gameRoot.canonicalPath
    private val keysUsed = mutableListOf<ByteArray>()

    private fun trackKey(key: ByteArray) {
        if (keysUsed.none { it.contentEquals(key) }) keysUsed.add(key)
    }

    private val resolvedKey: ByteArray by lazy {
        val key = archiveKey.toByteArray(Charsets.UTF_8).takeIf { it.isNotEmpty() }
            ?: looseGameDatKey() ?: archiveGameDatKey() ?: ByteArray(0)
        trackKey(key)
        key
    }

    private val archivePaths: List<String> by lazy {
        WolfArchiveNative.listPaths(rootPath, resolvedKey)
    }

    private fun looseGameDatKey(): ByteArray? {
        for (candidate in listOf("Game.dat", "Data/BasicData/Game.dat", "BasicData/Game.dat")) {
            val file = plainFile(candidate) ?: continue
            val key = runCatching { GameDat.parse(file.readBytes()).encryptionKeyBytes }
                .getOrNull()
            if (key != null && key.isNotEmpty()) return key
        }
        return null
    }

    private fun archiveGameDatKey(): ByteArray? {
        trackKey(ByteArray(0))
        for (candidate in listOf("Data/BasicData/Game.dat", "Game.dat", "BasicData/Game.dat")) {
            val bytes = WolfArchiveNative.read(rootPath, ByteArray(0), candidate) ?: continue
            val key = runCatching { GameDat.parse(bytes).encryptionKeyBytes }.getOrNull()
            if (key != null && key.isNotEmpty()) return key
        }
        return null
    }

    private fun plainFile(relativePath: String): File? {
        val candidates = listOf(
            gameRoot.resolve(relativePath),
            gameRoot.resolve("Data").resolve(relativePath),
        )
        for (candidate in candidates) {
            val canonical = candidate.canonicalFile
            if (!canonical.toPath().startsWith(gameRoot.canonicalFile.toPath())) {
                throw WolfFormatException("Resolved path escapes game root: $relativePath")
            }
            if (canonical.isFile) return canonical
        }
        return null
    }

    override fun read(relativePath: String): ByteArray {
        plainFile(relativePath)?.let { return it.readBytes() }
        val candidates = listOf(relativePath, "Data/$relativePath").distinct()
        for (candidate in candidates) {
            WolfArchiveNative.read(rootPath, resolvedKey, candidate)?.let { return it }
        }
        if (resolvedKey.isNotEmpty()) {
            trackKey(ByteArray(0))
            for (candidate in candidates) {
                WolfArchiveNative.read(rootPath, ByteArray(0), candidate)?.let { return it }
            }
        }
        val summaries = WolfArchiveNative.summaries(rootPath, resolvedKey)
        throw WolfFormatException(
            "Missing game data file: $relativePath" +
                if (summaries.isEmpty()) "" else " (archives: $summaries)",
        )
    }

    override fun list(relativeDir: String): List<String> {
        val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        for (dir in listOf(relativeDir, "Data/$relativeDir")) {
            val plain = gameRoot.resolve(dir)
            if (plain.isDirectory) {
                plain.listFiles()?.forEach { names.add(it.name) }
            }
        }
        val wanted = relativeDir.trim('/')
        val prefixes = listOf(wanted, "Data/$wanted", wanted.removePrefix("Data/"))
            .map { it.trim('/') }
            .distinct()
        for (path in archivePaths) {
            for (prefix in prefixes) {
                val remainder = when {
                    prefix.isEmpty() -> path
                    path.startsWith("$prefix/", ignoreCase = true) ->
                        path.substring(prefix.length + 1)
                    else -> continue
                }
                remainder.substringBefore('/').takeIf { it.isNotEmpty() }?.let(names::add)
            }
        }
        return names.toList()
    }

    override fun has(relativePath: String): Boolean {
        if (plainFile(relativePath) != null) return true
        val wanted = relativePath.trim('/')
        return archivePaths.any { path ->
            path.equals(wanted, ignoreCase = true) ||
                path.equals("Data/$wanted", ignoreCase = true) ||
                path.endsWith("/$wanted", ignoreCase = true)
        }
    }

    override fun close() {
        for (key in keysUsed) {
            WolfArchiveNative.close(rootPath, key)
        }
        keysUsed.clear()
    }
}
