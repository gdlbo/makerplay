package io.github.gdlbo.makerplay.runtime.webview

/**
 * Framing for the raw-text synchronous bridge methods, which return file or
 * save text directly instead of a JSON envelope with a Base64 payload.
 *
 * Every response carries one of these prefixes, so payload text that itself
 * starts with a prefix is unambiguous: the peer strips exactly one prefix
 * from a success response and treats an error response as prefix + reason
 * code (internal constants such as "missing", never payload text). The
 * leading U+FFFF cannot appear at the start of a reason, and a success
 * response is recognised by its prefix rather than by the absence of one.
 */
internal object RawBridgeSentinel {
    const val OK = "\uFFFFmp1:ok:"
    const val ERROR = "\uFFFFmp1:err:"
    const val ABSENT = "\uFFFFmp1:absent"

    fun ok(payload: String = ""): String = OK + payload

    fun error(reason: String): String = ERROR + reason
}
