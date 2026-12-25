package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class BitmapDownscaleTest {
    @Test
    fun onlyWholeImageCategoriesAreEligible() {
        for (path in listOf(
            "img/parallaxes/Forest.png",
            "img/pictures/cg01.JPG",
            "img/titles1/Title.webp",
            "img/titles2/frame.png",
            "img/battlebacks1/Grassland.png",
            "img/battlebacks2/Clouds.jpeg",
            "IMG/PICTURES/Nested/Deep.png",
        )) {
            assertTrue(path, BitmapDownscalePolicy.isEligiblePath(path))
        }
        for (path in listOf(
            "img/characters/Actor1.png",
            "img/tilesets/World_A1.png",
            "img/faces/Actor1.png",
            "img/enemies/Slime.png",
            "img/animations/Heal1.png",
            "img/system/Window.png",
            "img/pictures/movie.webm",
            "audio/bgm/Theme.ogg",
        )) {
            assertFalse(path, BitmapDownscalePolicy.isEligiblePath(path))
        }
    }

    @Test
    fun targetDimensionsKeepAspectAndSkipFittingImages() {
        assertNull(BitmapDownscalePolicy.targetDimensions(ImageDimensions(4096, 2048)))
        assertNull(BitmapDownscalePolicy.targetDimensions(ImageDimensions(816, 624)))
        assertEquals(
            ImageDimensions(4096, 2048),
            BitmapDownscalePolicy.targetDimensions(ImageDimensions(8192, 4096)),
        )
        assertEquals(
            ImageDimensions(4096, 2458),
            BitmapDownscalePolicy.targetDimensions(ImageDimensions(5000, 3000)),
        )
        assertEquals(
            ImageDimensions(1024, 4096),
            BitmapDownscalePolicy.targetDimensions(ImageDimensions(2048, 8192)),
        )
    }

    @Test
    fun sampleSizeSubsamplesDuringDecodeWithoutLosingTheCap() {
        assertEquals(1, BitmapDownscalePolicy.sampleSize(ImageDimensions(5000, 3000)))
        assertEquals(2, BitmapDownscalePolicy.sampleSize(ImageDimensions(8192, 8192)))
        assertEquals(2, BitmapDownscalePolicy.sampleSize(ImageDimensions(6000, 6000)))
        assertEquals(4, BitmapDownscalePolicy.sampleSize(ImageDimensions(16384, 16384)))
        assertEquals(4, BitmapDownscalePolicy.sampleSize(ImageDimensions(20000, 1000)))
        assertEquals(1, BitmapDownscalePolicy.sampleSize(ImageDimensions(4097, 100)))
    }

    @Test
    fun headerParserReadsPngJpegAndWebP() {
        val png = ImageHeaderParser.parse(pngHeader(6000, 3000))
        assertEquals(ImageDimensions(6000, 3000), png?.dimensions)
        assertEquals(ImageFormat.PNG, png?.format)
        assertFalse(png!!.animated)

        val apng = ImageHeaderParser.parse(pngHeader(6000, 3000, animated = true))
        assertTrue(apng!!.animated)

        val jpeg = ImageHeaderParser.parse(jpegHeader(5000, 2500))
        assertEquals(ImageDimensions(5000, 2500), jpeg?.dimensions)
        assertEquals(ImageFormat.JPEG, jpeg?.format)

        val webp = ImageHeaderParser.parse(webpHeader(7000, 1000, animated = true))
        assertEquals(ImageDimensions(7000, 1000), webp?.dimensions)
        assertTrue(webp!!.animated)

        assertNull(ImageHeaderParser.parse(byteArrayOf(1, 2, 3)))
        assertNull(ImageHeaderParser.parse("not an image at all".toByteArray()))
    }

    @Test
    fun downscalerCachesInMemoryAndOnDisk() {
        val directory = Files.createTempDirectory("makerplay-downscale-cache").toFile()
        try {
            val calls = AtomicInteger()
            val engine = BitmapDownscaleEngine { _, header, target ->
                calls.incrementAndGet()
                DownscaledImage(
                    bytes = pngHeader(target.width, target.height),
                    mimeType = "image/png",
                    original = header.dimensions,
                    downscaled = target,
                )
            }
            val source = pngHeader(8192, 4096)
            val first = BitmapDownscaler(engine, directory)
            val result = first.downscaleIfNeeded("img/parallaxes/Big.png", "W/\"1-2\"", source)
            assertEquals(ImageDimensions(4096, 2048), result?.downscaled)
            // Memory hit: the engine must not run again.
            first.downscaleIfNeeded("img/parallaxes/Big.png", "W/\"1-2\"", source)
            assertEquals(1, calls.get())
            // A fresh instance (next launch) is served from disk.
            val second = BitmapDownscaler(engine, directory)
            val cached = second.cached("img/parallaxes/Big.png", "W/\"1-2\"")
            assertEquals(ImageDimensions(8192, 4096), cached?.original)
            assertEquals(1, calls.get())
            // A changed file (different entity tag) misses the cache.
            assertNull(second.cached("img/parallaxes/Big.png", "W/\"9-9\""))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun downscalerSkipsFittingAnimatedAndIneligibleImages() {
        val engine = BitmapDownscaleEngine { _, _, _ -> error("engine must not run") }
        val downscaler = BitmapDownscaler(engine)
        assertNull(
            downscaler.downscaleIfNeeded(
                "img/pictures/Small.png",
                "W/\"1-1\"",
                pngHeader(1920, 1080),
            ),
        )
        assertNull(
            downscaler.downscaleIfNeeded(
                "img/pictures/Anim.png",
                "W/\"1-1\"",
                pngHeader(8192, 4096, animated = true),
            ),
        )
        assertNull(
            downscaler.downscaleIfNeeded(
                "img/characters/Huge.png",
                "W/\"1-1\"",
                pngHeader(8192, 4096),
            ),
        )
    }

    @Test
    fun concurrentRequestsCoalesceOntoOneDecode() {
        val calls = AtomicInteger()
        val engine = BitmapDownscaleEngine { _, header, target ->
            calls.incrementAndGet()
            Thread.sleep(50)
            DownscaledImage(
                bytes = pngHeader(target.width, target.height),
                mimeType = "image/png",
                original = header.dimensions,
                downscaled = target,
            )
        }
        val downscaler = BitmapDownscaler(engine)
        val source = pngHeader(8192, 4096)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map {
                pool.submit(
                    Callable {
                        downscaler.downscaleIfNeeded(
                            "img/parallaxes/Big.png",
                            "W/\"1-2\"",
                            source,
                        )
                    },
                )
            }
            futures.forEach { assertEquals(4096, it.get()?.downscaled?.width) }
            assertEquals(1, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun responderServesDownscaledImageWithOriginalSizeHeaders() {
        val root = Files.createTempDirectory("makerplay-downscale-origin").toFile()
        try {
            val big = File(root, "img/parallaxes/Big.png")
            big.parentFile?.mkdirs()
            big.writeBytes(pngHeader(8192, 4096) + ByteArray(1024))
            val small = File(root, "img/pictures/Small.png")
            small.parentFile?.mkdirs()
            val smallBytes = pngHeader(800, 600) + ByteArray(64)
            small.writeBytes(smallBytes)
            val engine = BitmapDownscaleEngine { _, header, target ->
                DownscaledImage(
                    bytes = pngHeader(target.width, target.height),
                    mimeType = "image/png",
                    original = header.dimensions,
                    downscaled = target,
                )
            }
            val responder = GameOriginResponder(
                HOST,
                SESSION,
                GameFileSystem(GameFileIndex.build(root)),
                bitmapDownscaler = BitmapDownscaler(engine),
            )
            val response = responder.respond(
                "GET",
                "https://$HOST/session/$SESSION/asset/img/parallaxes/Big.png",
                emptyMap(),
            )
            assertEquals(200, response.statusCode)
            assertEquals("8192", response.headers["X-MakerPlay-Original-Width"])
            assertEquals("4096", response.headers["X-MakerPlay-Downscaled-Width"])
            assertTrue(response.headers.getValue("ETag").contains("-ds4096"))
            assertArrayEquals(pngHeader(4096, 2048), response.body.readBytes())

            val head = responder.respond(
                "HEAD",
                "https://$HOST/session/$SESSION/asset/img/parallaxes/Big.png",
                emptyMap(),
            )
            assertEquals("8192", head.headers["X-MakerPlay-Original-Width"])
            assertEquals(0, head.body.readBytes().size)

            // Fitting images stream through byte-identical.
            val untouched = responder.respond(
                "GET",
                "https://$HOST/session/$SESSION/asset/img/pictures/Small.png",
                emptyMap(),
            )
            assertNull(untouched.headers["X-MakerPlay-Original-Width"])
            assertArrayEquals(smallBytes, untouched.body.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    private companion object {
        const val HOST = "g-test.game.local"
        const val SESSION = "session-1"
    }
}

internal fun pngHeader(width: Int, height: Int, animated: Boolean = false): ByteArray {
    val bytes = mutableListOf<Byte>()
    fun add(vararg values: Int) = values.forEach { bytes += it.toByte() }
    fun addAscii(text: String) = text.forEach { bytes += it.code.toByte() }
    fun addInt32(value: Int) {
        add(value shr 24, value shr 16, value shr 8, value)
    }
    add(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    addInt32(13)
    addAscii("IHDR")
    addInt32(width)
    addInt32(height)
    add(8, 6, 0, 0, 0)
    addInt32(0) // CRC, not checked by the parser
    if (animated) {
        addInt32(8)
        addAscii("acTL")
        addInt32(2)
        addInt32(0)
        addInt32(0)
    }
    addInt32(0)
    addAscii("IDAT")
    addInt32(0)
    return bytes.toByteArray()
}

private fun jpegHeader(width: Int, height: Int): ByteArray {
    val bytes = mutableListOf<Byte>()
    fun add(vararg values: Int) = values.forEach { bytes += it.toByte() }
    add(0xFF, 0xD8) // SOI
    add(0xFF, 0xE0, 0x00, 0x10) // APP0, length 16
    repeat(14) { add(0) }
    add(0xFF, 0xC0, 0x00, 0x11, 0x08) // SOF0, length 17, precision 8
    add(height shr 8, height, width shr 8, width)
    add(3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1)
    return bytes.toByteArray()
}

private fun webpHeader(width: Int, height: Int, animated: Boolean): ByteArray {
    val bytes = ByteArray(30)
    "RIFF".forEachIndexed { index, char -> bytes[index] = char.code.toByte() }
    "WEBP".forEachIndexed { index, char -> bytes[8 + index] = char.code.toByte() }
    "VP8X".forEachIndexed { index, char -> bytes[12 + index] = char.code.toByte() }
    bytes[20] = if (animated) 0x02 else 0x00
    val w = width - 1
    val h = height - 1
    bytes[24] = w.toByte()
    bytes[25] = (w shr 8).toByte()
    bytes[26] = (w shr 16).toByte()
    bytes[27] = h.toByte()
    bytes[28] = (h shr 8).toByte()
    bytes[29] = (h shr 16).toByte()
    return bytes
}

private fun MutableList<Byte>.toByteArray(): ByteArray =
    ByteArray(size) { this[it] }
