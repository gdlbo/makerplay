package io.github.gdlbo.makerplay.runtime.webview.internal.web

import io.github.gdlbo.makerplay.compatpatch.PatchTable
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

internal data class RewrittenJavaScript(
    val stream: InputStream,
    val length: Long,
)

/**
 * Applies the compat patch table to a game script on its way to the WebView.
 * Game files are never modified; this runs in memory per request, on the
 * responder's parallel resource threads (the table is thread-safe).
 *
 * Returns null for non-scripts so the caller streams them untouched. Scripts
 * that are not valid UTF-8 (some shipped plugins are Shift_JIS) or are
 * implausibly large are served byte-for-byte instead of risking corruption
 * through a decode/re-encode round trip.
 */
internal fun rewriteBrowserIncompatibleJavaScript(
    path: String,
    source: InputStream,
    patchTable: PatchTable = PatchTable.default,
): RewrittenJavaScript? {
    if (!path.endsWith(".js", ignoreCase = true) &&
        !path.endsWith(".mjs", ignoreCase = true)
    ) {
        return null
    }
    val bytes = source.use(InputStream::readBytes)
    if (bytes.size > MAX_PATCHABLE_SCRIPT_BYTES) {
        return RewrittenJavaScript(ByteArrayInputStream(bytes), bytes.size.toLong())
    }
    val text = decodeUtf8OrNull(bytes)
        ?: return RewrittenJavaScript(ByteArrayInputStream(bytes), bytes.size.toLong())
    val result = patchTable.apply(path, text)
    if (!result.changed) {
        return RewrittenJavaScript(ByteArrayInputStream(bytes), bytes.size.toLong())
    }
    // Diagnostics must never break serving the script.
    runCatching {
        android.util.Log.i(
            "MakerPlay",
            "compat.patch path=$path patches=" +
                result.applied.joinToString(",") { "${it.id}x${it.replacements}" },
        )
    }
    val output = result.text.toByteArray(StandardCharsets.UTF_8)
    return RewrittenJavaScript(ByteArrayInputStream(output), output.size.toLong())
}

private fun decodeUtf8OrNull(bytes: ByteArray): String? =
    runCatching {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

// Bundled plugin files reach a few MiB; past this the file is data wearing a
// .js name and patching it would only cost memory and startup time.
private const val MAX_PATCHABLE_SCRIPT_BYTES = 32 * 1024 * 1024
