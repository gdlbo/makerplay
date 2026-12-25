package io.github.gdlbo.makerplay.runtime.webview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Decode/downscale/encode for oversized bitmaps.
 *
 * Everything here runs on the WebView resource thread that asked for the
 * image, never on the UI or JS thread. Decoding subsamples in the native
 * codec (`inSampleSize`), the fractional remainder is area-averaged in Rust
 * across worker threads, and re-encoding uses the platform codecs. Skia
 * scaling is the fallback when the Rust library is unavailable.
 */
internal class AndroidBitmapDownscaleEngine : BitmapDownscaleEngine {
    override fun downscale(
        bytes: ByteArray,
        header: ParsedImageHeader,
        target: ImageDimensions,
    ): DownscaledImage? {
        val options = BitmapFactory.Options().apply {
            inSampleSize = BitmapDownscalePolicy.sampleSize(header.dimensions)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: return null
        var scaled: Bitmap? = null
        try {
            scaled = when {
                decoded.width <= target.width && decoded.height <= target.height -> decoded
                else -> resize(decoded, target) ?: return null
            }
            val (format, mimeType, quality) = when (header.format) {
                ImageFormat.JPEG -> Triple(Bitmap.CompressFormat.JPEG, "image/jpeg", 92)
                ImageFormat.WEBP -> Triple(Bitmap.CompressFormat.WEBP_LOSSY, "image/webp", 90)
                ImageFormat.PNG -> Triple(Bitmap.CompressFormat.PNG, "image/png", 100)
            }
            val output = ByteArrayOutputStream()
            if (!scaled.compress(format, quality, output)) return null
            return DownscaledImage(
                bytes = output.toByteArray(),
                mimeType = mimeType,
                original = header.dimensions,
                downscaled = ImageDimensions(scaled.width, scaled.height),
            )
        } finally {
            if (scaled !== decoded) scaled?.recycle()
            decoded.recycle()
        }
    }

    private fun resize(source: Bitmap, target: ImageDimensions): Bitmap? {
        // The sampled decode can land slightly below the target on one axis;
        // keep the aspect ratio and never upscale the other axis.
        val scale = minOf(
            target.width.toDouble() / source.width,
            target.height.toDouble() / source.height,
        )
        val width = maxOf(1, Math.round(source.width * scale).toInt())
        val height = maxOf(1, Math.round(source.height * scale).toInt())
        if (width == source.width && height == source.height) return source
        return rustResize(source, width, height)
            ?: runCatching { Bitmap.createScaledBitmap(source, width, height, true) }
                .getOrNull()
    }

    private fun rustResize(source: Bitmap, width: Int, height: Int): Bitmap? {
        if (!RpgmNative.isAvailable()) return null
        val pixels = ByteArray(source.width * source.height * 4)
        source.copyPixelsToBuffer(ByteBuffer.wrap(pixels))
        val resized = RpgmNative.downscaleRgbaOrNull(
            pixels,
            source.width,
            source.height,
            width,
            height,
        ) ?: return null
        if (resized.size != width * height * 4) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(resized))
        return bitmap
    }
}
