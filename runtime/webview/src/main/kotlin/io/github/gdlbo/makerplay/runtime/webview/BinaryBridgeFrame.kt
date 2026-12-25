package io.github.gdlbo.makerplay.runtime.webview

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Framing for the binary asynchronous bridge surface (WebMessage
 * ArrayBuffer): a one-line JSON header, a '\n' byte, then the raw payload
 * bytes. Byte payloads cross without Base64 or JSON escaping; only the
 * small header is JSON. Version 2 distinguishes these frames from the
 * version 1 string protocol, which remains the fallback when the WebView
 * lacks the WEB_MESSAGE_ARRAY_BUFFER feature.
 */
internal object BinaryBridgeFrame {
    const val VERSION = 2
    const val MAX_HEADER_BYTES = 16 * 1024
    private val ID = Regex("[A-Za-z0-9-]{1,64}")

    class Parsed(
        val id: String,
        val op: String,
        val payload: ByteArray,
        private val fields: BridgeRequestFields,
    ) {
        fun string(name: String): String = fields.string(name)
        fun stringOrNull(name: String): String? = fields.stringOrNull(name)
        fun int(name: String): Int = fields.int(name)
        fun intOr(name: String, fallback: Int): Int = fields.intOr(name, fallback)
        fun boolean(name: String): Boolean = fields.boolean(name, false)
    }

    fun parse(message: ByteArray, maxPayloadBytes: Int): Parsed {
        require(message.size <= maxPayloadBytes + MAX_HEADER_BYTES) { "Message is too large" }
        val headerEnd = message.indexOf('\n'.code.toByte())
        require(headerEnd in 1..MAX_HEADER_BYTES) { "Invalid binary frame" }
        val header = String(message, 0, headerEnd, Charsets.UTF_8)
        val fields = JsonObjectBridgeRequest(Json.parseToJsonElement(header).jsonObject)
        val id = fields.string("id")
        require(ID.matches(id)) { "Invalid request ID" }
        require(fields.int("v") == VERSION) { "Unsupported protocol version" }
        val payload = message.copyOfRange(headerEnd + 1, message.size)
        require(payload.size <= maxPayloadBytes) { "Payload is too large" }
        return Parsed(id = id, op = fields.string("op"), payload = payload, fields = fields)
    }

    /**
     * Builds a response frame. [id] is validated to [A-Za-z0-9-] and
     * [error] is an internal constant, so the header needs no JSON
     * escaping; [extraHeader] is a pre-built `,"key":value` fragment for
     * the same kind of constant data.
     */
    fun build(
        id: String,
        ok: Boolean,
        payload: ByteArray = byteArrayOf(),
        error: String? = null,
        extraHeader: String = "",
    ): ByteArray {
        val header = buildString {
            append("{\"v\":").append(VERSION)
            append(",\"id\":\"").append(id).append('"')
            append(",\"ok\":").append(ok)
            if (error != null) append(",\"error\":\"").append(error).append('"')
            append(extraHeader)
            append("}\n")
        }.toByteArray(Charsets.UTF_8)
        return header + payload
    }

    fun busy(message: ByteArray, maxPayloadBytes: Int): ByteArray {
        val id = runCatching { parse(message, maxPayloadBytes).id }.getOrDefault("invalid")
        return build(id, ok = false, error = "busy")
    }
}
