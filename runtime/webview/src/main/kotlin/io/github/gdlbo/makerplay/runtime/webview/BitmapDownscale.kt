package io.github.gdlbo.makerplay.runtime.webview

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class ImageDimensions(val width: Int, val height: Int) {
    val maxDimension: Int get() = maxOf(width, height)
    val pixels: Long get() = width.toLong() * height.toLong()
}

enum class ImageFormat { PNG, JPEG, WEBP }

data class ParsedImageHeader(
    val dimensions: ImageDimensions,
    val format: ImageFormat,
    val animated: Boolean,
)

/**
 * Which images may be downscaled, and to what.
 *
 * Only whole-image categories are eligible: parallaxes, pictures, titles and
 * battlebacks are drawn as a single sprite, so a smaller texture still shows
 * the same picture. Spritesheets (characters, tilesets, faces, enemies,
 * animations, windowskin) are sliced by pixel coordinates in game code and
 * must keep their exact size, so they are never touched.
 */
internal object BitmapDownscalePolicy {
    const val MAX_DIMENSION = 4096
    const val MAX_SOURCE_BYTES = 64 * 1024 * 1024

    private val ELIGIBLE = Regex(
        """img/(parallaxes|pictures|titles1|titles2|battlebacks1|battlebacks2)/.+\.(png|jpe?g|webp)""",
        RegexOption.IGNORE_CASE,
    )

    fun isEligiblePath(path: String): Boolean = ELIGIBLE.matches(path)

    /** Target size when [source] exceeds [cap], or null when it already fits. */
    fun targetDimensions(
        source: ImageDimensions,
        cap: Int = MAX_DIMENSION,
    ): ImageDimensions? {
        if (source.maxDimension <= cap) return null
        val scale = cap.toDouble() / source.maxDimension
        return ImageDimensions(
            width = maxOf(1, Math.round(source.width * scale).toInt()),
            height = maxOf(1, Math.round(source.height * scale).toInt()),
        )
    }

    /**
     * Power-of-two subsample for the decoder. Subsampling during decode
     * avoids ever allocating the full-size bitmap; the remaining fractional
     * ratio is covered by the quality downscale afterwards. A sampled size
     * slightly below the cap is accepted when the alternative is decoding
     * tens of megapixels just to shrink them again.
     */
    fun sampleSize(source: ImageDimensions, cap: Int = MAX_DIMENSION): Int {
        var sample = 1
        while (sample < 64) {
            val sampledMaxNext = source.maxDimension / (sample * 2)
            val decodedPixels = source.pixels / (sample.toLong() * sample)
            if (sampledMaxNext >= cap * 3 / 4 || decodedPixels > MAX_DECODE_PIXELS) {
                sample *= 2
            } else {
                break
            }
        }
        return sample
    }

    private const val MAX_DECODE_PIXELS = 32_000_000L
}

/**
 * Reads dimensions from the first bytes of an image without decoding it, so
 * the origin responder can decide before reading a multi-megabyte body.
 * Returns null for anything unrecognized; the caller then serves the
 * original bytes untouched.
 */
internal object ImageHeaderParser {
    fun parse(prefix: ByteArray): ParsedImageHeader? =
        parsePng(prefix) ?: parseJpeg(prefix) ?: parseWebP(prefix)

    private fun parsePng(bytes: ByteArray): ParsedImageHeader? {
        val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        if (bytes.size < 24 || !bytes.copyOf(8).contentEquals(signature)) return null
        if (bytes.ascii(12, 4) != "IHDR") return null
        val width = bytes.int32BE(16)
        val height = bytes.int32BE(20)
        if (width <= 0 || height <= 0) return null
        // APNG carries an acTL chunk before the first IDAT; flattening an
        // animated image to one frame would change what the game shows.
        var animated = false
        var offset = 8
        while (offset + 8 <= bytes.size) {
            val length = bytes.int32BE(offset)
            if (length < 0) break
            when (bytes.ascii(offset + 4, 4)) {
                "acTL" -> animated = true
                "IDAT" -> break
            }
            val next = offset.toLong() + 12L + length
            if (next > bytes.size) break
            offset = next.toInt()
        }
        return ParsedImageHeader(ImageDimensions(width, height), ImageFormat.PNG, animated)
    }

    private fun parseJpeg(bytes: ByteArray): ParsedImageHeader? {
        if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) {
            return null
        }
        var offset = 2
        while (offset + 4 <= bytes.size) {
            if (bytes[offset] != 0xFF.toByte()) return null
            val marker = bytes[offset + 1].toInt() and 0xFF
            // Standalone markers carry no length field.
            if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) {
                offset += 2
                continue
            }
            if (marker == 0xDA) return null // scan data before any frame header
            val length = bytes.uint16BE(offset + 2)
            if (length < 2) return null
            if (marker in SOF_MARKERS) {
                if (offset + 9 > bytes.size) return null
                val height = bytes.uint16BE(offset + 5)
                val width = bytes.uint16BE(offset + 7)
                if (width <= 0 || height <= 0) return null
                return ParsedImageHeader(
                    ImageDimensions(width, height),
                    ImageFormat.JPEG,
                    animated = false,
                )
            }
            offset += 2 + length
        }
        return null
    }

    private fun parseWebP(bytes: ByteArray): ParsedImageHeader? {
        if (bytes.size < 21 || bytes.ascii(0, 4) != "RIFF" || bytes.ascii(8, 4) != "WEBP") {
            return null
        }
        return when (bytes.ascii(12, 4)) {
            "VP8X" -> {
                if (bytes.size < 30) return null
                val flags = bytes[20].toInt() and 0xFF
                val width = bytes.uint24LE(24) + 1
                val height = bytes.uint24LE(27) + 1
                ParsedImageHeader(
                    ImageDimensions(width, height),
                    ImageFormat.WEBP,
                    animated = flags and 0x02 != 0,
                )
            }

            "VP8 " -> {
                if (bytes.size < 30) return null
                val width = bytes.uint16LE(26) and 0x3FFF
                val height = bytes.uint16LE(28) and 0x3FFF
                if (width <= 0 || height <= 0) return null
                ParsedImageHeader(ImageDimensions(width, height), ImageFormat.WEBP, false)
            }

            "VP8L" -> {
                if (bytes.size < 25) return null
                val bits = bytes.int32LE(21)
                val width = (bits and 0x3FFF) + 1
                val height = ((bits shr 14) and 0x3FFF) + 1
                ParsedImageHeader(ImageDimensions(width, height), ImageFormat.WEBP, false)
            }

            else -> null
        }
    }

    private val SOF_MARKERS = setOf(0xC0, 0xC1, 0xC2)

    private fun ByteArray.ascii(offset: Int, length: Int): String? {
        if (offset + length > size) return null
        return String(this, offset, length, Charsets.US_ASCII)
    }

    private fun ByteArray.int32BE(offset: Int): Int =
        ((this[offset].toInt() and 0xFF) shl 24) or
            ((this[offset + 1].toInt() and 0xFF) shl 16) or
            ((this[offset + 2].toInt() and 0xFF) shl 8) or
            (this[offset + 3].toInt() and 0xFF)

    private fun ByteArray.int32LE(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)

    private fun ByteArray.uint16BE(offset: Int): Int =
        ((this[offset].toInt() and 0xFF) shl 8) or (this[offset + 1].toInt() and 0xFF)

    private fun ByteArray.uint16LE(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.uint24LE(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16)
}

data class DownscaledImage(
    val bytes: ByteArray,
    val mimeType: String,
    val original: ImageDimensions,
    val downscaled: ImageDimensions,
) {
    override fun equals(other: Any?): Boolean =
        other is DownscaledImage &&
            mimeType == other.mimeType &&
            original == other.original &&
            downscaled == other.downscaled &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int =
        31 * (31 * mimeType.hashCode() + original.hashCode()) + downscaled.hashCode()
}

/** Decode + resize + re-encode. Runs on the WebView resource thread. */
fun interface BitmapDownscaleEngine {
    fun downscale(
        bytes: ByteArray,
        header: ParsedImageHeader,
        target: ImageDimensions,
    ): DownscaledImage?
}

/**
 * Downscale front-end with a memory LRU and an on-disk cache, so a huge
 * parallax is decoded and shrunk once per game install, not once per map
 * visit. Concurrent requests for the same image coalesce onto one decode.
 */
class BitmapDownscaler(
    private val engine: BitmapDownscaleEngine,
    private val cacheDirectory: File? = null,
    private val cap: Int = BitmapDownscalePolicy.MAX_DIMENSION,
    private val maxMemoryBytes: Long = 32L * 1024 * 1024,
    private val maxDiskBytes: Long = 128L * 1024 * 1024,
    private val onDownscaled: (path: String, image: DownscaledImage, fromCache: Boolean) -> Unit =
        { _, _, _ -> },
) {
    private val memory = LinkedHashMap<String, DownscaledImage>(16, 0.75f, true)
    private var memoryBytes = 0L
    private val inFlightLocks = ConcurrentHashMap<String, Any>()

    /** Cache-only lookup, used before reading the asset body. */
    fun cached(path: String, entityTag: String): DownscaledImage? {
        if (!BitmapDownscalePolicy.isEligiblePath(path)) return null
        val key = cacheKey(path, entityTag)
        synchronized(memory) { memory[key]?.let { return it } }
        val fromDisk = readDisk(key) ?: return null
        putMemory(key, fromDisk)
        onDownscaled(path, fromDisk, true)
        return fromDisk
    }

    /**
     * Returns the downscaled image for [bytes], or null when the image fits
     * the cap, is animated, cannot be parsed, or the engine declines. A
     * null result always means "serve the original bytes".
     */
    fun downscaleIfNeeded(
        path: String,
        entityTag: String,
        bytes: ByteArray,
    ): DownscaledImage? {
        if (!BitmapDownscalePolicy.isEligiblePath(path)) return null
        if (bytes.size > BitmapDownscalePolicy.MAX_SOURCE_BYTES) return null
        val header = ImageHeaderParser.parse(bytes) ?: return null
        if (header.animated) return null
        val target = BitmapDownscalePolicy.targetDimensions(header.dimensions, cap)
            ?: return null
        val key = cacheKey(path, entityTag)
        synchronized(memory) { memory[key]?.let { return it } }
        val lock = inFlightLocks.computeIfAbsent(key) { Any() }
        try {
            synchronized(lock) {
                synchronized(memory) { memory[key]?.let { return it } }
                readDisk(key)?.let { fromDisk ->
                    putMemory(key, fromDisk)
                    onDownscaled(path, fromDisk, true)
                    return fromDisk
                }
                val result = runCatching { engine.downscale(bytes, header, target) }
                    .getOrNull() ?: return null
                if (result.downscaled.maxDimension > cap) return null
                putMemory(key, result)
                writeDisk(key, result)
                onDownscaled(path, result, false)
                return result
            }
        } finally {
            inFlightLocks.remove(key, lock)
        }
    }

    /** Drops the memory cache under pressure; the disk cache survives. */
    fun trimMemory() {
        synchronized(memory) {
            memory.clear()
            memoryBytes = 0
        }
    }

    private fun cacheKey(path: String, entityTag: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$cap\u0000$path\u0000$entityTag".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun putMemory(key: String, image: DownscaledImage) {
        synchronized(memory) {
            memory.remove(key)?.let { memoryBytes -= it.bytes.size }
            if (image.bytes.size > maxMemoryBytes) return
            memory[key] = image
            memoryBytes += image.bytes.size
            val iterator = memory.entries.iterator()
            while (memoryBytes > maxMemoryBytes && iterator.hasNext()) {
                val eldest = iterator.next()
                memoryBytes -= eldest.value.bytes.size
                iterator.remove()
            }
        }
    }

    private fun diskFileName(key: String, image: DownscaledImage): String {
        val extension = when (image.mimeType) {
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> "png"
        }
        return "${key}_${image.original.width}x${image.original.height}" +
            "_${image.downscaled.width}x${image.downscaled.height}.$extension"
    }

    private fun readDisk(key: String): DownscaledImage? {
        val directory = cacheDirectory ?: return null
        val file = runCatching {
            directory.listFiles()?.firstOrNull { it.name.startsWith("${key}_") }
        }.getOrNull() ?: return null
        val match = DISK_NAME.matchEntire(file.name) ?: return null
        val original = ImageDimensions(match.groupValues[1].toInt(), match.groupValues[2].toInt())
        val downscaled =
            ImageDimensions(match.groupValues[3].toInt(), match.groupValues[4].toInt())
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        // A torn or stale cache entry must never reach the game.
        val header = ImageHeaderParser.parse(bytes)
        if (header == null || header.dimensions != downscaled || header.animated) {
            runCatching { file.delete() }
            return null
        }
        val mimeType = when (match.groupValues[5]) {
            "jpg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }
        runCatching { file.setLastModified(System.currentTimeMillis()) }
        return DownscaledImage(bytes, mimeType, original, downscaled)
    }

    private fun writeDisk(key: String, image: DownscaledImage) {
        val directory = cacheDirectory ?: return
        runCatching {
            directory.mkdirs()
            val target = File(directory, diskFileName(key, image))
            val temporary = File(directory, "${target.name}.tmp-${System.nanoTime()}")
            temporary.writeBytes(image.bytes)
            if (!temporary.renameTo(target)) {
                temporary.delete()
                return
            }
            pruneDisk(directory)
        }
    }

    private fun pruneDisk(directory: File) {
        val files = directory.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxDiskBytes) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxDiskBytes) break
            total -= file.length()
            runCatching { file.delete() }
        }
    }

    private companion object {
        val DISK_NAME = Regex("""[0-9a-f]{64}_(\d+)x(\d+)_(\d+)x(\d+)\.(png|jpg|webp)""")
    }
}
