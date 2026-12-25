package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.webview.internal.web.rewriteBrowserIncompatibleJavaScript
import io.github.gdlbo.makerplay.vfs.ByteRange
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import io.github.gdlbo.makerplay.vfs.GamePath
import io.github.gdlbo.makerplay.vfs.MimeTypes
import io.github.gdlbo.makerplay.vfs.VfsOpenResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

data class OriginResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val mimeType: String,
    val headers: Map<String, String>,
    val body: InputStream,
)

class GameOriginResponder(
    private val host: String,
    private val sessionId: String,
    private val fileSystem: GameFileSystem,
    private val ignoreMissingFiles: Boolean = false,
    private val onMissingFileIgnored: (path: String, mimeType: String) -> Unit = { _, _ -> },
    private val overlayAsset: ((String) -> OverlayAsset)? = null,
    private val prefetchLookup: ((String) -> ByteArray?)? = null,
    private val overlayMetadata: ((String) -> OverlayAsset)? = null,
    private val bitmapDownscaler: BitmapDownscaler? = null,
    /** Generated translation-mod files, keyed by lowercase logical path. */
    private val translationOverlay: Map<String, ByteArray> = emptyMap(),
    scriptOverrides: Map<String, ByteArray> = emptyMap(),
) {
    private val scriptOverrides: Map<String, ByteArray> =
        scriptOverrides.mapKeys { it.key.lowercase(Locale.ROOT) }
    private val systemJsonRewriteCache = RewrittenBytesCache(MAX_CACHED_SYSTEM_JSON_BYTES)
    private val scriptRewriteCache = ScriptRewriteCache(MAX_CACHED_SCRIPT_BYTES)

    init {
        require(HOST.matches(host)) { "Invalid runtime origin host" }
        require(SESSION_ID.matches(sessionId)) { "Invalid runtime session ID" }
    }

    fun respond(
        method: String,
        url: String,
        requestHeaders: Map<String, String>,
    ): OriginResponse {
        if (method != "GET" && method != "HEAD") return error(405, "Method Not Allowed")
        val path = logicalPath(url) ?: return error(403, "Forbidden")
        val requestedRange = when (val parsed = parseRange(requestHeaders.header("Range"))) {
            ParsedRange.None -> null
            ParsedRange.Invalid -> return unsatisfied(path)
            is ParsedRange.Valid -> parsed.range
        }
        scriptOverrides[path.lowercase(Locale.ROOT)]?.let { bytes ->
            return foundOverlay(method, path, requestedRange, bytes, bytes.size.toLong(), 0L)
        }
        val overlay = if (method == "HEAD" && overlayMetadata != null) {
            overlayMetadata.invoke(path)
        } else overlayAsset?.invoke(path)
        if (overlay is OverlayAsset.Deleted) return missing(path, method, requestedRange)
        if (overlay == null || overlay is OverlayAsset.Missing) {
            translationOverlay[path.lowercase(Locale.ROOT)]?.let { bytes ->
                return foundOverlay(
                    method, path, requestedRange, bytes, bytes.size.toLong(), 0L,
                )
            }
        }
        return when (overlay) {
            is OverlayAsset.Present -> foundOverlay(method, path, requestedRange, overlay.bytes, overlay.bytes.size.toLong(), overlay.lastModifiedMillis)
            is OverlayAsset.Metadata -> foundOverlay(method, path, requestedRange, null, overlay.length, overlay.lastModifiedMillis)
            else -> prefetchedFullFile(method, path, requestedRange)
                ?: when (val opened = fileSystem.open(path, requestedRange)) {
                    VfsOpenResult.Missing -> missing(path, method, requestedRange)
                    is VfsOpenResult.RequiresCodec,
                    is VfsOpenResult.InvalidAsset,
                        -> error(500, "Invalid Asset")

                    is VfsOpenResult.RangeNotSatisfiable -> rangeError(opened.completeLength)
                    is VfsOpenResult.Found -> found(method, path, requestedRange, opened)
                }
        }
    }

    /** Fast path for bytes already staged during boot prefetch. */
    private fun prefetchedFullFile(
        method: String,
        path: String,
        requestedRange: ByteRange?,
    ): OriginResponse? {
        if (requestedRange != null) return null
        if (path.endsWith(".js", ignoreCase = true)) return null
        val asset = fileSystem.resolve(path) ?: return null
        val bytes = prefetchLookup?.invoke(path) ?: return null
        bitmapDownscaler?.downscaleIfNeeded(path, asset.entityTag, bytes)?.let { image ->
            return downscaledResponse(method, image, asset.entityTag)
        }
        android.util.Log.i(
            "MakerPlay",
            "native.io op=origin-cache-hit path=$path bytes=${bytes.size}",
        )
        val payload = if (path.equals("data/System.json", ignoreCase = true)) {
            rewriteSystemJsonClearEncryption(ByteArrayInputStream(bytes)) ?: bytes
        } else {
            bytes
        }
        val headers = linkedMapOf(
            "Accept-Ranges" to "bytes",
            "Content-Length" to payload.size.toString(),
            "ETag" to asset.entityTag,
        )
        return OriginResponse(
            200,
            "OK",
            asset.mimeType,
            headers,
            if (method == "HEAD") EMPTY_BODY else ByteArrayInputStream(payload),
        )
    }

    private fun foundOverlay(
        method: String,
        path: String,
        requestedRange: ByteRange?,
        bytes: ByteArray?,
        completeLength: Long,
        lastModifiedMillis: Long,
    ): OriginResponse {
        val start = requestedRange?.startInclusive ?: 0L
        if (requestedRange != null && start >= completeLength) return rangeError(completeLength)
        val requestedEnd = requestedRange?.endInclusive
        val end = when {
            completeLength == 0L -> -1L
            requestedEnd == null -> completeLength - 1
            else -> minOf(requestedEnd, completeLength - 1)
        }
        val contentLength = if (completeLength == 0L) 0L else end - start + 1
        val headers = linkedMapOf(
            "Accept-Ranges" to "bytes",
            "Content-Length" to contentLength.toString(),
            "ETag" to "W/\"overlay-${lastModifiedMillis.toString(16)}-${
                completeLength.toString(
                    16
                )
            }\"",
        )
        if (requestedRange != null) headers["Content-Range"] = "bytes $start-$end/$completeLength"
        return OriginResponse(
            if (requestedRange == null) 200 else 206,
            if (requestedRange == null) "OK" else "Partial Content",
            MimeTypes.forPath(GamePath.parse(path)),
            headers,
            if (method == "HEAD") {
                EMPTY_BODY
            } else {
                ByteArrayInputStream(requireNotNull(bytes), start.toInt(), contentLength.toInt())
            },
        )
    }

    private fun found(
        method: String,
        path: String,
        requestedRange: ByteRange?,
        opened: VfsOpenResult.Found,
    ): OriginResponse {
        if (requestedRange == null) {
            downscaledFound(method, path, opened)?.let { return it }
        }
        val rewrittenStream: InputStream?
        val rewrittenLength: Long?
        when {
            requestedRange == null && path.equals("data/System.json", ignoreCase = true) -> {
                val systemRewrite = rewriteSystemJsonClearEncryption(opened.stream)
                rewrittenStream = systemRewrite?.let(::ByteArrayInputStream)
                rewrittenLength = systemRewrite?.size?.toLong()
            }
            requestedRange == null -> {
                val cached = scriptRewriteCache.get(path, opened.asset.entityTag)
                if (cached != null) {
                    opened.stream.close()
                    rewrittenStream = ByteArrayInputStream(cached)
                    rewrittenLength = cached.size.toLong()
                } else {
                    val jsRewrite = rewriteBrowserIncompatibleJavaScript(path, opened.stream)
                    if (jsRewrite != null && jsRewrite.length <= MAX_CACHED_SCRIPT_BYTES) {
                        val bytes = jsRewrite.stream.use(InputStream::readBytes)
                        scriptRewriteCache.put(path, opened.asset.entityTag, bytes)
                        rewrittenStream = ByteArrayInputStream(bytes)
                        rewrittenLength = bytes.size.toLong()
                    } else {
                        rewrittenStream = jsRewrite?.stream
                        rewrittenLength = jsRewrite?.length
                    }
                }
            }
            else -> {
                rewrittenStream = null
                rewrittenLength = null
            }
        }
        val responseStream = rewrittenStream ?: opened.stream
        val responseLength = rewrittenLength ?: opened.contentLength
        val headers = linkedMapOf(
            "Accept-Ranges" to "bytes",
            "Content-Length" to responseLength.toString(),
            "ETag" to opened.asset.entityTag,
        )
        opened.contentRange?.let { headers["Content-Range"] = it }
        val body = if (method == "HEAD") {
            responseStream.close()
            EMPTY_BODY
        } else {
            responseStream
        }
        return OriginResponse(
            if (opened.contentRange == null) 200 else 206,
            if (opened.contentRange == null) "OK" else "Partial Content",
            opened.asset.mimeType,
            headers,
            body,
        )
    }


    /**
     * Oversized whole-image bitmaps are shrunk before they reach the
     * renderer, where a texture above the GPU limit would fail or evict
     * everything else. Returns null to serve the original asset; the
     * stream is only consumed when a response is returned.
     */
    private fun downscaledFound(
        method: String,
        path: String,
        opened: VfsOpenResult.Found,
    ): OriginResponse? {
        val downscaler = bitmapDownscaler ?: return null
        if (!BitmapDownscalePolicy.isEligiblePath(path)) return null
        downscaler.cached(path, opened.asset.entityTag)?.let { image ->
            opened.stream.close()
            return downscaledResponse(method, image, opened.asset.entityTag)
        }
        val prefix = readPrefix(opened.stream, IMAGE_PREFIX_BYTES)
        val header = ImageHeaderParser.parse(prefix)
        val target = header
            ?.takeIf { !it.animated }
            ?.let { BitmapDownscalePolicy.targetDimensions(it.dimensions) }
        if (target == null) {
            val chained = SequenceInputStream(ByteArrayInputStream(prefix), opened.stream)
            return originalResponse(method, opened, chained, opened.contentLength)
        }
        val rest = opened.stream.use { it.readBytes() }
        val bytes = prefix + rest
        if (bytes.size <= BitmapDownscalePolicy.MAX_SOURCE_BYTES) {
            downscaler.downscaleIfNeeded(path, opened.asset.entityTag, bytes)?.let { image ->
                return downscaledResponse(method, image, opened.asset.entityTag)
            }
        }
        return originalResponse(
            method,
            opened,
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        )
    }

    private fun originalResponse(
        method: String,
        opened: VfsOpenResult.Found,
        stream: InputStream,
        length: Long,
    ): OriginResponse {
        val body = if (method == "HEAD") {
            stream.close()
            EMPTY_BODY
        } else {
            stream
        }
        return OriginResponse(
            200,
            "OK",
            opened.asset.mimeType,
            linkedMapOf(
                "Accept-Ranges" to "bytes",
                "Content-Length" to length.toString(),
                "ETag" to opened.asset.entityTag,
            ),
            body,
        )
    }

    private fun downscaledResponse(
        method: String,
        image: DownscaledImage,
        entityTag: String,
    ): OriginResponse {
        // The JS side reads the original size from these headers (HEAD) and
        // restores the logical bitmap size, so pictures keep their scale.
        val headers = linkedMapOf(
            "Content-Length" to image.bytes.size.toString(),
            "ETag" to downscaledEntityTag(entityTag),
            "X-MakerPlay-Original-Width" to image.original.width.toString(),
            "X-MakerPlay-Original-Height" to image.original.height.toString(),
            "X-MakerPlay-Downscaled-Width" to image.downscaled.width.toString(),
            "X-MakerPlay-Downscaled-Height" to image.downscaled.height.toString(),
        )
        return OriginResponse(
            200,
            "OK",
            image.mimeType,
            headers,
            if (method == "HEAD") EMPTY_BODY else ByteArrayInputStream(image.bytes),
        )
    }

    private fun downscaledEntityTag(entityTag: String): String {
        val suffix = "-ds${BitmapDownscalePolicy.MAX_DIMENSION}"
        return if (entityTag.endsWith("\"")) {
            entityTag.dropLast(1) + suffix + "\""
        } else {
            entityTag + suffix
        }
    }

    private fun readPrefix(stream: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buffer, total, maxBytes - total)
            if (read < 0) break
            total += read
        }
        return buffer.copyOf(total)
    }

    /**
     * When native VFS codec owns decryption, clear RPG Maker JS Decrypter flags so assets
     * are requested as logical .png/.ogg and decoded natively instead of dual-decrypting.
     *
     * Returns the rewritten bytes, or null when the native codec is
     * unavailable and [source] must be served as-is (it is left unread then;
     * otherwise it is consumed). The result is cached per responder (one
     * session) keyed by the SHA-256 of the original bytes, so a changed
     * file — overlay writes are served before this path, external edits
     * change the hash — never gets stale bytes, while repeat requests skip
     * the UTF-8 decode, regexes and re-encode.
     */
    private fun rewriteSystemJsonClearEncryption(source: InputStream): ByteArray? {
        if (!io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.isAvailable()) {
            return null
        }
        val original = source.use { it.readBytes() }
        return systemJsonRewriteCache.getOrCompute(original) { bytes ->
            val text = bytes.toString(Charsets.UTF_8)
            if (!text.contains("hasEncryptedImages") && !text.contains("hasEncryptedAudio")) {
                bytes
            } else {
                val rewritten = text
                    .replace(ENCRYPTED_IMAGES_TRUE, "\"hasEncryptedImages\":false")
                    .replace(ENCRYPTED_AUDIO_TRUE, "\"hasEncryptedAudio\":false")
                if (rewritten == text) {
                    bytes
                } else {
                    android.util.Log.i("MakerPlay", "native.io op=system-json-clear-encryption")
                    rewritten.toByteArray(Charsets.UTF_8)
                }
            }
        }
    }

    private fun unsatisfied(path: String): OriginResponse = when (
        val probe = fileSystem.open(path, ByteRange(Long.MAX_VALUE))
    ) {
        VfsOpenResult.Missing -> missing(path)
        is VfsOpenResult.RequiresCodec,
        is VfsOpenResult.InvalidAsset,
            -> error(500, "Invalid Asset")

        is VfsOpenResult.RangeNotSatisfiable -> rangeError(probe.completeLength)
        is VfsOpenResult.Found -> {
            probe.stream.close()
            error(416, "Range Not Satisfiable")
        }
    }

    private fun logicalPath(url: String): String? {
        val prefix = "/session/$sessionId/asset/"
        val rawPath = rawPath(url) ?: return null
        if (!rawPath.startsWith(prefix)) return null
        val encodedPath = rawPath.removePrefix(prefix)
        val decoded = decodePath(encodedPath)?.takeIf { value ->
            value.isNotBlank() && '\\' !in value && value.none { it.code < 0x20 }
        } ?: return null
        return runCatching { GamePath.parse(decoded).value }.getOrNull()
    }

    private fun rawPath(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return fallbackRawPath(url)
        if (
            !uri.scheme.equals("https", ignoreCase = true) ||
            !uri.host.equals(host, ignoreCase = true) ||
            uri.userInfo != null ||
            (uri.port != -1 && uri.port != 443)
        ) return null
        return uri.rawPath
    }

    // File names with a literal space, brackets or "%(" are not valid URIs, so
    // URI parsing rejects the whole request. Split such URLs by hand instead,
    // keeping the same scheme, host, port and userinfo checks.
    private fun fallbackRawPath(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        if (!url.substring(0, schemeEnd).equals("https", ignoreCase = true)) return null
        val authorityStart = schemeEnd + 3
        val pathStart = url.indexOf('/', authorityStart)
        if (pathStart < 0) return null
        val authority = url.substring(authorityStart, pathStart)
        if ('@' in authority) return null
        if (
            !authority.equals(host, ignoreCase = true) &&
            !authority.equals("$host:443", ignoreCase = true)
        ) return null
        val rest = url.substring(pathStart)
        val queryOrFragment = rest.indexOfFirst { it == '?' || it == '#' }
        return if (queryOrFragment >= 0) rest.substring(0, queryOrFragment) else rest
    }

    private fun decodePath(value: String): String? {
        val bytes = ByteArrayOutputStream(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '%' && index + 1 < value.length && value[index + 1] == '(' -> {
                    bytes.write('%'.code)
                    index++
                }

                char == '%' -> {
                    if (index + 2 >= value.length) return null
                    val high = value[index + 1].digitToIntOrNull(16) ?: return null
                    val low = value[index + 2].digitToIntOrNull(16) ?: return null
                    bytes.write((high shl 4) or low)
                    index += 3
                }

                char.code in 0x20..0x7e -> {
                    bytes.write(char.code)
                    index++
                }

                else -> return null
            }
        }
        return runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
        }.getOrNull()
    }

    private fun rangeError(length: Long) = OriginResponse(
        416,
        "Range Not Satisfiable",
        "application/octet-stream",
        mapOf("Accept-Ranges" to "bytes", "Content-Range" to "bytes */$length"),
        EMPTY_BODY,
    )

    private fun missing(
        path: String,
        method: String = "GET",
        requestedRange: ByteRange? = null,
    ): OriginResponse {
        if (!ignoreMissingFiles) return error(404, "Not Found")
        // Empty 200 bodies make RPG Maker's JS Decrypter treat the response as a
        // successful encrypted asset (status < 400) and throw "Header is wrong".
        if (isEncryptedRpgMakerAsset(path)) return error(404, "Not Found")
        val mimeType = MimeTypes.forPath(GamePath.parse(path))
        onMissingFileIgnored(path, mimeType)
        if (mimeType.startsWith("font/")) {
            fallbackFontPaths().forEach { fallbackPath ->
                val opened = fileSystem.open(fallbackPath, requestedRange)
                if (opened is VfsOpenResult.Found) {
                    return found(method, fallbackPath, requestedRange, opened)
                }
            }
        }
        // DataManager JSON.parse's empty XHR bodies ("Unexpected end of JSON input").
        val jsonPlaceholder = missingJsonPlaceholder(path)?.toByteArray(Charsets.UTF_8)
        if (jsonPlaceholder != null) {
            return OriginResponse(
                statusCode = 200,
                reasonPhrase = "OK",
                mimeType = mimeType,
                headers = mapOf("Content-Length" to jsonPlaceholder.size.toString()),
                body = if (method == "HEAD") EMPTY_BODY else ByteArrayInputStream(jsonPlaceholder),
            )
        }
        // An empty body fails image decoding; a transparent pixel loads cleanly.
        if (mimeType.startsWith("image/")) {
            return OriginResponse(
                statusCode = 200,
                reasonPhrase = "OK",
                mimeType = "image/png",
                headers = mapOf("Content-Length" to TRANSPARENT_PIXEL_PNG.size.toString()),
                body = if (method == "HEAD") {
                    EMPTY_BODY
                } else {
                    ByteArrayInputStream(TRANSPARENT_PIXEL_PNG)
                },
            )
        }
        return OriginResponse(
            statusCode = 200,
            reasonPhrase = "OK",
            mimeType = mimeType,
            headers = mapOf("Content-Length" to "0"),
            body = EMPTY_BODY,
        )
    }

    private fun missingJsonPlaceholder(path: String): String? {
        if (!path.endsWith(".json", ignoreCase = true)) return null
        val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
        return when {
            name == "system.json" || MAP_OBJECT_JSON.matches(name) -> "{}"
            else -> "[]"
        }
    }

    private fun fallbackFontPaths(): Sequence<String> {
        val discovered = fileSystem.list("fonts").orEmpty()
            .asSequence()
            .filter(::isFontFile)
            .map { name -> "fonts/$name" }
        return (PREFERRED_FONT_FALLBACKS.asSequence() + discovered).distinct()
    }

    private fun isFontFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in FONT_EXTENSIONS

    private fun isEncryptedRpgMakerAsset(path: String): Boolean {
        val lower = path.lowercase(Locale.ROOT)
        return ENCRYPTED_ASSET_SUFFIXES.any(lower::endsWith)
    }

    private fun error(status: Int, reason: String) = OriginResponse(
        status,
        reason,
        "text/plain",
        emptyMap(),
        EMPTY_BODY,
    )

    private sealed interface ParsedRange {
        data object None : ParsedRange
        data object Invalid : ParsedRange
        data class Valid(val range: ByteRange) : ParsedRange
    }

    private fun parseRange(value: String?): ParsedRange {
        if (value == null) return ParsedRange.None
        val match = RANGE.matchEntire(value.trim()) ?: return ParsedRange.Invalid
        val start = match.groupValues[1].toLongOrNull() ?: return ParsedRange.Invalid
        val end = match.groupValues[2].takeIf(String::isNotEmpty)?.toLongOrNull()
            ?: if (match.groupValues[2].isEmpty()) null else return ParsedRange.Invalid
        if (end != null && end < start) return ParsedRange.Invalid
        return ParsedRange.Valid(ByteRange(start, end))
    }

    private fun Map<String, String>.header(name: String): String? =
        entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private companion object {
        val HOST = Regex("[a-z0-9](?:[a-z0-9.-]{0,61}[a-z0-9])?")
        val SESSION_ID = Regex("[a-zA-Z0-9-]{1,64}")
        val RANGE = Regex("bytes=(\\d+)-(\\d*)")
        val FONT_EXTENSIONS = setOf("woff", "woff2", "ttf", "otf")
        val PREFERRED_FONT_FALLBACKS = listOf(
            "fonts/mplus-1m-regular.woff",
            "fonts/mplus-2p-bold-sub.woff",
        )
        val ENCRYPTED_ASSET_SUFFIXES = listOf(
            ".rpgmvp",
            ".rpgmvo",
            ".rpgmvm",
            ".png_",
            ".ogg_",
            ".m4a_",
        )
        val MAP_OBJECT_JSON = Regex("map\\d+\\.json")
        val TRANSPARENT_PIXEL_PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
            0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1f, 0x15, 0xc4.toByte(), 0x89.toByte(),
            0x00, 0x00, 0x00, 0x0b, 0x49, 0x44, 0x41, 0x54,
            0x78, 0xda.toByte(), 0x63, 0x60, 0x00, 0x02, 0x00, 0x00,
            0x05, 0x00, 0x01, 0xe9.toByte(), 0xfa.toByte(), 0xdc.toByte(), 0xd8.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44,
            0xae.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        val EMPTY_BODY = ByteArrayInputStream(ByteArray(0))
        const val IMAGE_PREFIX_BYTES = 128 * 1024
        // Mount already rejects System.json above 2 MiB; the extra room
        // covers the true -> false growth. Larger bodies rewrite per request.
        const val MAX_CACHED_SYSTEM_JSON_BYTES = 4 * 1024 * 1024
        const val MAX_CACHED_SCRIPT_BYTES = 16 * 1024 * 1024
        val ENCRYPTED_IMAGES_TRUE = Regex("\"hasEncryptedImages\"\\s*:\\s*true")
        val ENCRYPTED_AUDIO_TRUE = Regex("\"hasEncryptedAudio\"\\s*:\\s*true")
    }
}

/**
 * Single-entry cache for a deterministic byte rewrite, keyed by the SHA-256
 * of the input: identical input reuses the stored output, any other input
 * recomputes. The stored output is a private copy, so callers mutating the
 * array they were handed cannot corrupt later hits. Oversized outputs are
 * returned uncached. Concurrent requests may both compute; last write wins.
 */
internal class RewrittenBytesCache(private val maxCachedBytes: Int) {
    private class Entry(val inputHash: ByteArray, val output: ByteArray)

    @Volatile
    private var entry: Entry? = null

    fun getOrCompute(original: ByteArray, compute: (ByteArray) -> ByteArray): ByteArray {
        val inputHash = MessageDigest.getInstance("SHA-256").digest(original)
        entry?.takeIf { it.inputHash.contentEquals(inputHash) }?.let { return it.output.copyOf() }
        val rewritten = compute(original)
        if (rewritten.size > maxCachedBytes) return rewritten
        val stored = rewritten.copyOf()
        entry = Entry(inputHash, stored)
        return stored.copyOf()
    }
}

/**
 * Bounded LRU of compat-rewritten scripts keyed by path and entity tag, so a
 * reload reuses the decode + patch-table result instead of recomputing it for
 * every script. Stored bytes are private copies.
 */
internal class ScriptRewriteCache(private val maxTotalBytes: Int) {
    private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var totalBytes = 0

    @Synchronized
    fun get(path: String, entityTag: String): ByteArray? =
        entries[key(path, entityTag)]?.copyOf()

    @Synchronized
    fun put(path: String, entityTag: String, bytes: ByteArray) {
        if (bytes.size > maxTotalBytes) return
        val key = key(path, entityTag)
        entries.remove(key)?.let { totalBytes -= it.size }
        while (totalBytes + bytes.size > maxTotalBytes && entries.isNotEmpty()) {
            val eldest = entries.entries.first()
            totalBytes -= eldest.value.size
            entries.remove(eldest.key)
        }
        entries[key] = bytes.copyOf()
        totalBytes += bytes.size
    }

    private fun key(path: String, entityTag: String): String =
        path.lowercase(Locale.ROOT) + "\n" + entityTag
}
