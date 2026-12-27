package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.GameDataSource

/**
 * The Pro restart command's `-basic` / `-basic2` launch arguments
 * (editor 3.340+): the game boots again with the named folder under
 * `Data/` standing in for `BasicData` — the first of the two that
 * exists and holds something, else `BasicData` itself. The folder
 * may be a directory or a same-name `.wolf` archive. Maps still
 * come from `MapData`, saves stay, and system string 73 names the
 * folder in use.
 */
object WolfBasicFolder {

    /** Folder names in try order (`-basic` first, wherever each appears). */
    fun arguments(arguments: String): List<String> {
        val words = mutableListOf<String>()
        var word: StringBuilder? = null
        var quoted = false
        for (c in arguments) {
            when {
                c == '"' -> {
                    quoted = !quoted
                    if (word == null) word = StringBuilder()
                }
                c.isWhitespace() && !quoted -> {
                    word?.let { words += it.toString() }
                    word = null
                }
                else -> {
                    if (word == null) word = StringBuilder()
                    word.append(c)
                }
            }
        }
        word?.let { words += it.toString() }
        return listOf("-basic", "-basic2").mapNotNull { flag ->
            val at = words.indexOfFirst { it.equals(flag, ignoreCase = true) }
            words.getOrNull(at + 1)?.takeIf { at >= 0 && it.isNotEmpty() }
        }
    }

    /** One path component under `Data/`; `BasicData` is the fallback. */
    fun isValidName(name: String): Boolean =
        name.isNotEmpty() &&
            !name.equals("BasicData", ignoreCase = true) &&
            name.none { it == '/' || it == '\\' || it == ':' || it == '\u0000' } &&
            name != "." && name != ".."

    /** First candidate that exists under `Data/` and holds something. */
    fun choose(source: GameDataSource, candidates: List<String>): String? =
        candidates.firstOrNull { name ->
            isValidName(name) &&
                (source.list("Data/$name").isNotEmpty() ||
                    source.has("Data/$name.wolf"))
        }

    /** [path] with its `BasicData` component swapped for [folder]. */
    fun remap(path: String, folder: String?): String {
        if (folder == null || !isValidName(folder)) return path
        val parts = path.replace('\\', '/').split('/').toMutableList()
        return when {
            parts.firstOrNull().equals("Data", ignoreCase = true) &&
                parts.getOrNull(1).equals("BasicData", ignoreCase = true) -> {
                parts[1] = folder
                parts.joinToString("/")
            }
            // The chosen folder lives under Data/, wherever the
            // BasicData spelling was rooted.
            parts.firstOrNull().equals("BasicData", ignoreCase = true) -> {
                parts[0] = folder
                "Data/" + parts.joinToString("/")
            }
            else -> path
        }
    }
}

/**
 * Reads `BasicData/...` from [folder] instead while it is set; the
 * folder replaces `BasicData` outright, with no per-file fallback.
 * Other paths, including the chosen folder spelled directly, read
 * as usual.
 */
class BasicFolderGameDataSource(
    private val delegate: GameDataSource,
) : GameDataSource {
    @Volatile
    var folder: String? = null

    override fun read(relativePath: String): ByteArray =
        delegate.read(WolfBasicFolder.remap(relativePath, folder))

    override fun list(relativeDir: String): List<String> {
        val names = delegate.list(WolfBasicFolder.remap(relativeDir, folder))
        // Listing Data/ names the folder in use as BasicData, the
        // name scripts ask for.
        val active = folder
        return if (active != null && relativeDir.equals("Data", ignoreCase = true)) {
            names.map { if (it.equals(active, ignoreCase = true)) "BasicData" else it }
        } else {
            names
        }
    }

    override fun has(relativePath: String): Boolean =
        delegate.has(WolfBasicFolder.remap(relativePath, folder))

    override fun close() = delegate.close()
}
