package io.github.gdlbo.makerplay.vfs

import io.github.gdlbo.makerplay.codec.AssetCodecRegistry
import io.github.gdlbo.makerplay.codec.SeekableAssetSource
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer

enum class ResolutionKind {
    EXACT,
    CASE_FOLDED,
    MZ_ENCRYPTED,
    MV_ENCRYPTED,
    CUSTOM_ALIAS,
    MEDIA_FORMAT_FALLBACK,
    MISSING_SEPARATOR_FALLBACK,
    NAME_VARIANT_FALLBACK,
}

data class AssetAlias(
    val logicalPath: GamePath,
    val storedPath: GamePath,
    val codecId: String,
)

data class ResolvedAsset(
    val logicalPath: GamePath,
    val storedPath: GamePath,
    val kind: ResolutionKind,
    val codecId: String?,
    val storedSize: Long,
    val lastModifiedMillis: Long,
    val mimeType: String,
    val entityTag: String,
)

data class ByteRange(
    val startInclusive: Long,
    val endInclusive: Long? = null,
) {
    init {
        require(startInclusive >= 0L) { "Range start must not be negative" }
        require(endInclusive == null || endInclusive >= startInclusive) { "Range end precedes its start" }
    }
}

sealed interface VfsOpenResult {
    data object Missing : VfsOpenResult
    data class RequiresCodec(val asset: ResolvedAsset) : VfsOpenResult
    data class InvalidAsset(val asset: ResolvedAsset) : VfsOpenResult
    data class RangeNotSatisfiable(val completeLength: Long) : VfsOpenResult
    data class Found(
        val asset: ResolvedAsset,
        val stream: InputStream,
        val contentLength: Long,
        val contentRange: String?,
    ) : VfsOpenResult
}

class GameFileSystem(
    private val index: GameFileIndex,
    aliases: List<AssetAlias> = emptyList(),
    private val codecs: AssetCodecRegistry = AssetCodecRegistry.EMPTY,
) {
    private val exactAliases = aliases.uniqueBy { it.logicalPath.value }
    private val foldedAliases = aliases.uniqueBy { it.logicalPath.folded }
    private val resolutionCache = ResolutionCache(MAX_CACHE_ENTRIES)

    fun resolve(rawPath: String): ResolvedAsset? {
        val path = try {
            GamePath.parse(rawPath)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return when (val cached = resolutionCache.getOrPut(path.value) { resolveUncached(path) }) {
            CachedResolution.Missing -> null
            is CachedResolution.Found -> cached.asset
        }
    }

    /** Absolute on-disk file for a non-codec asset, or null when missing/encrypted/unavailable. */
    fun absoluteFile(rawPath: String): java.io.File? {
        val asset = resolve(rawPath) ?: return null
        if (asset.codecId != null) return null
        val entry = index.exact(asset.storedPath) ?: index.folded(asset.storedPath) ?: return null
        return index.file(entry)
    }

    fun list(rawPath: String): List<String>? {
        val directory = if (rawPath.isBlank() || rawPath == "/") {
            ""
        } else {
            try {
                GamePath.parse(rawPath).value
            } catch (_: IllegalArgumentException) {
                return null
            }
        }
        return index.list(directory)
    }

    fun open(rawPath: String, range: ByteRange? = null): VfsOpenResult {
        val asset = resolve(rawPath) ?: return VfsOpenResult.Missing
        val codec = asset.codecId?.let(codecs::get)
        if (asset.codecId != null && codec == null) return VfsOpenResult.RequiresCodec(asset)
        val entry = index.exact(asset.storedPath) ?: index.folded(asset.storedPath)
        ?: return VfsOpenResult.Missing
        val file = index.fileForOpen(entry) ?: return VfsOpenResult.Missing
        // One stat validates the final file: regular, not a link, and still
        // the size/mtime the index recorded. FileAssetSource rechecks the
        // size on the opened channel.
        val attributes = try {
            Files.readAttributes(
                file.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (_: Exception) {
            return VfsOpenResult.Missing
        }
        if (
            !attributes.isRegularFile ||
            attributes.isSymbolicLink ||
            attributes.size() != entry.size ||
            attributes.lastModifiedTime().toMillis() != entry.lastModifiedMillis
        ) {
            return VfsOpenResult.Missing
        }
        val completeLength = try {
            codec?.logicalLength(entry.size) ?: entry.size
        } catch (_: Exception) {
            return VfsOpenResult.InvalidAsset(asset)
        }
        if (completeLength !in 0L..entry.size) return VfsOpenResult.InvalidAsset(asset)
        val source = try {
            FileAssetSource.open(file, entry.size)
        } catch (_: Exception) {
            return VfsOpenResult.Missing
        }
        val start = range?.startInclusive ?: 0L
        if (range != null && start >= completeLength) {
            if (codec != null) {
                try {
                    codec.open(source, 0, 0).close()
                } catch (_: Exception) {
                    runCatching(source::close)
                    return VfsOpenResult.InvalidAsset(asset)
                }
            } else {
                source.close()
            }
            return VfsOpenResult.RangeNotSatisfiable(completeLength)
        }
        val end = when {
            completeLength == 0L -> -1L
            range?.endInclusive == null -> completeLength - 1
            else -> minOf(range.endInclusive, completeLength - 1)
        }
        val contentLength = if (completeLength == 0L) 0L else end - start + 1
        val stream = try {
            codec?.open(source, start, contentLength) ?: SourceRangeInputStream(
                source,
                start,
                contentLength
            )
        } catch (_: Exception) {
            runCatching(source::close)
            return VfsOpenResult.InvalidAsset(asset)
        }
        val responseAsset = if (codec == null) {
            asset
        } else {
            asset.copy(
                entityTag = "W/\"${completeLength.toString(16)}-${
                    entry.lastModifiedMillis.toString(
                        16
                    )
                }-" +
                        "${codec.cacheTag}\"",
            )
        }
        return VfsOpenResult.Found(
            asset = responseAsset,
            stream = stream,
            contentLength = contentLength,
            contentRange = range?.let { "bytes $start-$end/$completeLength" },
        )
    }

    private fun resolveUncached(path: GamePath): CachedResolution {
        resolveStandard(path)?.let { return it }

        val recovered = (1 until path.value.lastIndex).asSequence()
            .filter { index -> path.value[index - 1] != '/' && path.value[index] != '/' }
            .mapNotNull { index ->
                runCatching {
                    GamePath.parse(
                        path.value.substring(
                            0,
                            index
                        ) + "/" + path.value.substring(index)
                    )
                }.getOrNull()
            }
            .mapNotNull(::resolveStandard)
            .distinctBy { it.asset.storedPath.folded }
            .take(2)
            .toList()
        return recovered.singleOrNull()?.let { found ->
            CachedResolution.Found(
                found.asset.copy(
                    logicalPath = path,
                    kind = ResolutionKind.MISSING_SEPARATOR_FALLBACK,
                ),
            )
        } ?: CachedResolution.Missing
    }

    private fun resolveStandard(path: GamePath): CachedResolution.Found? {
        index.exact(path)?.let { return it.resolved(path, ResolutionKind.EXACT) }
        index.folded(path)?.let { return it.resolved(path, ResolutionKind.CASE_FOLDED) }

        findCandidate(GamePath.parse("${path.value}_"))
            ?.resolved(path, ResolutionKind.MZ_ENCRYPTED, STANDARD_CODEC_ID)
            ?.let { return it }
        encryptedCandidates(path, MV_SUFFIXES).firstNotNullOfOrNull { candidate ->
            findCandidate(candidate)?.resolved(path, ResolutionKind.MV_ENCRYPTED, STANDARD_CODEC_ID)
        }?.let { return it }
        underscoreBeforeExtension(path)?.let { candidate ->
            findCandidate(candidate)
                ?.resolved(path, ResolutionKind.MZ_ENCRYPTED, STANDARD_CODEC_ID)
                ?.let { return it }
        }
        resolveNameVariant(path)?.let { return it }

        (exactAliases[path.value] ?: foldedAliases[path.folded])?.let { alias ->
            findCandidate(alias.storedPath)?.let { entry ->
                return entry.resolved(path, ResolutionKind.CUSTOM_ALIAS, alias.codecId)
            }
        }
        mediaFormatFallbacks(path).firstNotNullOfOrNull { fallback ->
            resolveMediaFallback(path, fallback)
        }?.let { return it }
        return null
    }

    private fun findCandidate(path: GamePath): IndexedGameFile? =
        index.exact(path) ?: index.folded(path)

    /**
     * Games reference assets by a name that differs from the stored file only in
     * spacing or character width: full-width space (U+3000) vs space, spaces
     * before the extension, collapsed space runs, full-width alphanumerics,
     * digit spacing inside brackets and a space before a bracket.
     * Try those spellings, including their encrypted and media-format forms.
     */
    private fun resolveNameVariant(path: GamePath): CachedResolution.Found? {
        for (variant in nameVariants(path)) {
            findCandidate(variant)?.let { entry ->
                return entry.resolved(path, ResolutionKind.NAME_VARIANT_FALLBACK)
            }
            findCandidate(GamePath.parse("${variant.value}_"))?.let { entry ->
                return entry.resolved(
                    path,
                    ResolutionKind.NAME_VARIANT_FALLBACK,
                    STANDARD_CODEC_ID,
                )
            }
            encryptedCandidates(variant, MV_SUFFIXES).firstNotNullOfOrNull { candidate ->
                findCandidate(candidate)?.resolved(
                    path,
                    ResolutionKind.NAME_VARIANT_FALLBACK,
                    STANDARD_CODEC_ID,
                )
            }?.let { return it }
            underscoreBeforeExtension(variant)?.let { candidate ->
                findCandidate(candidate)?.resolved(
                    path,
                    ResolutionKind.NAME_VARIANT_FALLBACK,
                    STANDARD_CODEC_ID,
                )?.let { return it }
            }
            mediaFormatFallbacks(variant).firstNotNullOfOrNull { fallback ->
                resolveMediaFallback(path, fallback)?.let { found ->
                    CachedResolution.Found(
                        found.asset.copy(kind = ResolutionKind.NAME_VARIANT_FALLBACK),
                    )
                }
            }?.let { return it }
        }
        return null
    }

    private fun underscoreBeforeExtension(path: GamePath): GamePath? {
        val fileName = path.value.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        if (fileName.endsWith("_")) return null
        val directory = path.value.dropLast(fileName.length)
        return runCatching {
            GamePath.parse(
                directory + fileName.substring(0, dot) + "_" + fileName.substring(dot),
            )
        }.getOrNull()
    }

    private fun nameVariants(path: GamePath): List<GamePath> {
        val seen = linkedSetOf(path.value)
        var frontier = listOf(path.value)
        repeat(2) {
            val next = ArrayList<String>()
            for (value in frontier) {
                for (variant in spellingVariants(value)) {
                    if (seen.add(variant)) next += variant
                }
            }
            frontier = next
            if (seen.size >= MAX_NAME_VARIANTS) return@repeat
        }
        return seen.drop(1).take(MAX_NAME_VARIANTS)
            .mapNotNull { runCatching { GamePath.parse(it) }.getOrNull() }
            .filter { it.value != path.value }
            .distinctBy { it.folded }
    }

    private fun spellingVariants(value: String): List<String> {
        val variants = ArrayList<String>()
        fun add(variant: String) {
            if (variant != value && variant.isNotBlank()) variants += variant
        }
        val bracketVariants = bracketDigitVariants(value)
        val spaceBeforeBracket = spaceBeforeBracketVariants(value)
        bracketVariants.forEach(::add)
        spaceBeforeBracket.forEach(::add)
        bracketVariants.flatMap(::spaceBeforeBracketVariants).forEach(::add)
        spaceBeforeBracket.flatMap(::bracketDigitVariants).forEach(::add)
        add(value.replace(FULL_WIDTH_SPACE, ' '))
        add(value.replace(' ', FULL_WIDTH_SPACE))
        add(PERCENT_FULL_WIDTH_SPACE.replace(value) { " " })
        add(PERCENT_FULL_WIDTH_SPACE.replace(value) { FULL_WIDTH_SPACE.toString() })
        add(value.replace("%20", " "))
        add(value.replace("%20", FULL_WIDTH_SPACE.toString()))
        // Spaces stored before the extension, or referenced but not stored.
        add(TRAILING_SPACES_BEFORE_EXTENSION.replace(value, ""))
        add(TRAILING_SPACES_AT_END.replace(value, ""))
        add(SPACE_BEFORE_EXTENSION.replace(value) { match ->
            match.value.substring(0, match.value.length - match.groupValues[1].length) +
                " " + match.groupValues[1]
        })
        add(SPACE_BEFORE_EXTENSION.replace(value) { match ->
            match.value.substring(0, match.value.length - match.groupValues[1].length) +
                FULL_WIDTH_SPACE + match.groupValues[1]
        })
        add(SPACE_RUN.replace(value, " "))
        add(SPACE_RUN.replace(value, FULL_WIDTH_SPACE.toString()))
        add(SPACE_RUN.replace(value, ""))
        add(value.replace(" ", "  "))
        add(value.replace(FULL_WIDTH_SPACE.toString(), "$FULL_WIDTH_SPACE$FULL_WIDTH_SPACE"))
        add(Normalizer.normalize(value, Normalizer.Form.NFKC))
        return variants
    }

    // "[8888]" and "[8 8 8 8]" name the same file in some games; spaces go
    // only between the digits inside the brackets.
    private fun bracketDigitVariants(value: String): List<String> {
        val matches = BRACKET_DIGITS.findAll(value).toList()
        if (matches.isEmpty()) return emptyList()
        fun respaced(digits: String): String =
            if (' ' in digits) digits.replace(" ", "") else digits.toCharArray().joinToString(" ")
        val variants = ArrayList<String>()
        for (match in matches) {
            val digits = match.groupValues[1]
            val changed = respaced(digits)
            if (changed != digits) {
                variants += value.replaceRange(match.groups[1]!!.range, changed)
            }
        }
        if (matches.size > 1) {
            variants += BRACKET_DIGITS.replace(value) { match ->
                "[${respaced(match.groupValues[1])}]"
            }
        }
        return variants.distinct()
    }

    private fun spaceBeforeBracketVariants(value: String): List<String> {
        val variants = ArrayList<String>()
        for (index in value.indices) {
            if (value[index] != '[') continue
            if (index == 0 || (value[index - 1] != ' ' && value[index - 1] != FULL_WIDTH_SPACE)) {
                variants += value.substring(0, index) + " " + value.substring(index)
            }
        }
        val spaced = SPACE_BEFORE_BRACKET.findAll(value).toList()
        for (match in spaced) {
            variants += value.removeRange(match.range)
        }
        if (spaced.size > 1) {
            variants += SPACE_BEFORE_BRACKET.replace(value, "")
        }
        return variants.distinct()
    }

    private fun mediaFormatFallbacks(path: GamePath): List<GamePath> {
        val suffixes = when {
            path.value.startsWith("audio/", ignoreCase = true) -> AUDIO_FORMAT_VARIANTS
            path.value.startsWith("movies/", ignoreCase = true) -> VIDEO_FORMAT_VARIANTS
            else -> return emptyList()
        }
        val matched = suffixes.entries.firstOrNull { (suffix, _) ->
            path.value.endsWith(suffix, ignoreCase = true)
        } ?: return emptyList()
        val base = path.value.dropLast(matched.key.length)
        return matched.value.map { GamePath.parse(base + it) }
    }

    private fun resolveMediaFallback(
        logicalPath: GamePath,
        fallbackPath: GamePath,
    ): CachedResolution.Found? {
        findCandidate(fallbackPath)?.let { entry ->
            return entry.resolved(
                logicalPath = logicalPath,
                kind = ResolutionKind.MEDIA_FORMAT_FALLBACK,
                mimePath = fallbackPath,
            )
        }
        findCandidate(GamePath.parse("${fallbackPath.value}_"))?.let { entry ->
            return entry.resolved(
                logicalPath = logicalPath,
                kind = ResolutionKind.MEDIA_FORMAT_FALLBACK,
                codecId = STANDARD_CODEC_ID,
                mimePath = fallbackPath,
            )
        }
        return encryptedCandidates(fallbackPath, MV_SUFFIXES).firstNotNullOfOrNull { candidate ->
            findCandidate(candidate)?.resolved(
                logicalPath = logicalPath,
                kind = ResolutionKind.MEDIA_FORMAT_FALLBACK,
                codecId = STANDARD_CODEC_ID,
                mimePath = fallbackPath,
            )
        }
    }

    private fun <K> List<AssetAlias>.uniqueBy(key: (AssetAlias) -> K): Map<K, AssetAlias> =
        buildMap {
            this@uniqueBy.forEach { alias ->
                require(
                    put(
                        key(alias),
                        alias
                    ) == null
                ) { "Asset aliases must have unique logical paths" }
            }
        }

    private fun encryptedCandidates(
        logicalPath: GamePath,
        suffixes: Map<String, String>,
    ): List<GamePath> {
        val extension = logicalPath.value.substringAfterLast('.', missingDelimiterValue = "")
        val storedSuffix =
            suffixes[extension.lowercase(java.util.Locale.ROOT)] ?: return emptyList()
        val base = logicalPath.value.dropLast(extension.length + 1)
        return listOf(GamePath.parse("$base$storedSuffix"))
    }

    private fun IndexedGameFile.resolved(
        logicalPath: GamePath,
        kind: ResolutionKind,
        codecId: String? = null,
        mimePath: GamePath = logicalPath,
    ): CachedResolution.Found = CachedResolution.Found(
        ResolvedAsset(
            logicalPath = logicalPath,
            storedPath = path,
            kind = kind,
            codecId = codecId,
            storedSize = size,
            lastModifiedMillis = lastModifiedMillis,
            mimeType = MimeTypes.forPath(mimePath),
            entityTag = "W/\"${size.toString(16)}-${lastModifiedMillis.toString(16)}\"",
        ),
    )

    internal sealed interface CachedResolution {
        data object Missing : CachedResolution
        data class Found(val asset: ResolvedAsset) : CachedResolution
    }

    private companion object {
        const val MAX_CACHE_ENTRIES = 1024
        const val MAX_NAME_VARIANTS = 64
        const val FULL_WIDTH_SPACE = '\u3000'
        const val STANDARD_CODEC_ID = "rpg-maker-standard"
        val PERCENT_FULL_WIDTH_SPACE = Regex("%E3%80%80", RegexOption.IGNORE_CASE)
        val TRAILING_SPACES_BEFORE_EXTENSION = Regex("[ \u3000]+(?=\\.[^/.]+_?$)")
        val TRAILING_SPACES_AT_END = Regex("[ \u3000]+$")
        val SPACE_BEFORE_EXTENSION = Regex("[^/ \u3000](\\.[^/.]+_?)$")
        val SPACE_RUN = Regex("[ \u3000]{2,}")
        val BRACKET_DIGITS = Regex("\\[(\\d+(?: \\d+)*)\\]")
        val SPACE_BEFORE_BRACKET = Regex("[ \u3000]+(?=\\[)")
        val MV_SUFFIXES = mapOf(
            "png" to ".rpgmvp",
            "ogg" to ".rpgmvo",
            "m4a" to ".rpgmvm",
        )
        val AUDIO_FORMAT_VARIANTS = linkedMapOf(
            ".rpgmvm" to listOf(".rpgmvo"),
            ".rpgmvo" to listOf(".rpgmvm"),
            ".m4a_" to listOf(".ogg_"),
            ".ogg_" to listOf(".m4a_"),
            ".m4a" to listOf(".ogg"),
            ".ogg" to listOf(".m4a"),
        )
        val VIDEO_FORMAT_VARIANTS = linkedMapOf(
            ".webm" to listOf(".mp4"),
            ".mp4" to listOf(".webm"),
        )
    }
}

private class FileAssetSource private constructor(
    private val channel: FileChannel,
    override val length: Long,
) : SeekableAssetSource {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        channel.read(ByteBuffer.wrap(buffer, offset, length), position)

    override fun close() = channel.close()

    companion object {
        fun open(file: java.io.File, expectedLength: Long): FileAssetSource {
            val channel = FileChannel.open(
                file.toPath(),
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS,
            )
            try {
                require(channel.size() == expectedLength) { "Indexed file length changed" }
                return FileAssetSource(channel, expectedLength)
            } catch (error: Exception) {
                channel.close()
                throw error
            }
        }
    }
}

private class SourceRangeInputStream(
    private val source: SeekableAssetSource,
    start: Long,
    length: Long,
) : InputStream() {
    private var position = start
    private var remaining = length

    override fun available(): Int = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    override fun skip(n: Long): Long {
        if (n <= 0L) return 0L
        val skipped = minOf(n, remaining)
        position += skipped
        remaining -= skipped
        return skipped
    }

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) == -1) -1 else single[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || length > buffer.size - offset) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (remaining == 0L) return -1
        try {
            val read =
                source.readAt(position, buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (read <= 0) throw java.io.EOFException("Indexed file ended before its recorded length")
            position += read
            remaining -= read
            return read
        } catch (error: Exception) {
            try {
                close()
            } catch (closeError: Exception) {
                error.addSuppressed(closeError)
            }
            throw error
        }
    }

    override fun close() = source.close()
}

private class ResolutionCache(
    private val maxEntries: Int,
) {
    private val entries =
        object : LinkedHashMap<String, GameFileSystem.CachedResolution>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, GameFileSystem.CachedResolution>,
            ): Boolean = size > maxEntries
        }

    @Synchronized
    fun getOrPut(
        key: String,
        value: () -> GameFileSystem.CachedResolution,
    ): GameFileSystem.CachedResolution = entries[key] ?: value().also { entries[key] = it }
}