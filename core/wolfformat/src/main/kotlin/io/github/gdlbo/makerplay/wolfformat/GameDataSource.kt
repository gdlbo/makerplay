package io.github.gdlbo.makerplay.wolfformat

import java.io.File

/**
 * Unified read access to a WOLF deployment's data files, whether they ship as
 * plain directories under `Data/` or inside `.wolf` archives.
 */
interface GameDataSource : AutoCloseable {
    /** Returns the raw bytes of [relativePath] (slash-separated, root-relative). */
    fun read(relativePath: String): ByteArray

    /** Lists file names directly inside [relativeDir]; empty when absent. */
    fun list(relativeDir: String): List<String>

    fun has(relativePath: String): Boolean = runCatching { read(relativePath) }.isSuccess

    companion object {
        const val GAME_DAT: String = "Game.dat"
        const val DATA_GAME_DAT: String = "Data/BasicData/Game.dat"
        /** 1.x deployments without Game.dat keep settings in RPG.dat. */
        const val DATA_RPG_DAT: String = "Data/BasicData/RPG.dat"
        const val RPG_DAT: String = "Data/RPG.dat"

        fun open(gameRoot: File): GameDataSource = DirectoryGameDataSource(gameRoot)
    }
}

/**
 * Case-insensitive resolution of loose deployment paths.
 *
 * Deployments are authored on Windows, where `Data/BasicData/Game.dat` and
 * `data/basicdata/game.dat` are the same file; a case-sensitive filesystem
 * must not split them. Each component matches exactly first, then by
 * case-insensitive name, with ties broken by sorted name so the result is
 * deterministic. Absolute paths, drive prefixes and `..` components never
 * resolve.
 */
object LooseGamePaths {
    fun resolve(root: File, relativePath: String): File? {
        val normalized = relativePath.replace('\\', '/')
        if (normalized.isEmpty() || normalized.contains(':') || normalized.contains('\u0000')) {
            return null
        }
        var current = root
        for (part in normalized.split('/')) {
            if (part.isEmpty() || part == ".") continue
            if (part == "..") return null
            val direct = current.resolve(part)
            if (direct.exists()) {
                current = direct
                continue
            }
            val entries = current.listFiles() ?: return null
            val found = entries
                .filter { it.name.equals(part, ignoreCase = true) }
                .sortedBy { it.name }
                .firstOrNull() ?: return null
            current = found
        }
        return current.takeIf { it != root }
    }

    /** Resolves [relativePath], then the same path nested under `Data/`. */
    fun resolveWithDataFallback(root: File, relativePath: String): File? =
        resolve(root, relativePath) ?: resolve(root, "Data/$relativePath")
}

/** Plain-directory source; the layout used by unencrypted deployments. */
class DirectoryGameDataSource(private val gameRoot: File) : GameDataSource {
    init {
        if (!gameRoot.isDirectory) {
            throw WolfFormatException("Game root is not a directory: ${gameRoot.path}")
        }
    }

    private fun resolveWithinRoot(relativePath: String): File {
        val resolved = LooseGamePaths.resolveWithDataFallback(gameRoot, relativePath)
            ?: throw WolfFormatException("Missing game data file: $relativePath")
        val canonical = resolved.canonicalFile
        if (!canonical.toPath().startsWith(gameRoot.canonicalFile.toPath())) {
            throw WolfFormatException("Resolved path escapes game root: $relativePath")
        }
        return canonical
    }

    override fun read(relativePath: String): ByteArray {
        val canonical = resolveWithinRoot(relativePath)
        if (canonical.isFile) return canonical.readBytes()
        throw WolfFormatException("Missing game data file: $relativePath")
    }

    override fun list(relativeDir: String): List<String> {
        val dir = runCatching { resolveWithinRoot(relativeDir) }.getOrNull() ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        // Include directories so callers can resolve case-insensitive folder names.
        return dir.listFiles()?.map { it.name }.orEmpty()
    }

    override fun has(relativePath: String): Boolean =
        runCatching { resolveWithinRoot(relativePath).isFile }.getOrDefault(false)

    override fun close() = Unit
}
