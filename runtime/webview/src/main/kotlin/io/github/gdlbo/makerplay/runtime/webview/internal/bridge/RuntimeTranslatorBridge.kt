package io.github.gdlbo.makerplay.runtime.webview.internal.bridge

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.gdlbo.makerplay.runtime.webview.TranslatorSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Runtime translation bridge: the injected script hooks the engine's text
 * entry points, answers from the injected dictionary synchronously, and
 * posts cache misses here. Translations come back through
 * `__makerplayApplyTranslations`, which merges them and refreshes windows.
 */
internal object RuntimeTranslatorBridge {
    private const val OBJECT_NAME = "makerplayTranslator"
    private const val MAX_MESSAGE_CHARS = 128_000
    private const val MAX_TEXTS_PER_MESSAGE = 60
    private const val MAX_TEXT_CHARS = 500

    internal class Session internal constructor(internal val token: String)

    internal fun source(
        template: String,
        session: Session,
        dictionary: Map<String, String>,
    ): String {
        // Manual replacement, not renderRuntimeScript: dictionary content is
        // game text and may itself contain marker-shaped strings. The dict
        // travels as a JSON string literal parsed at runtime, so keys like
        // "__proto__" stay ordinary entries.
        val dictionaryJson = buildJsonObject {
            dictionary.forEach { (source, translation) -> put(source, translation) }
        }.toString()
        return template
            .replace("__MAKERPLAY_SESSION_TOKEN__", JsonPrimitive(session.token).toString())
            .replace(
                "__MAKERPLAY_TRANSLATOR_DICT__",
                JsonPrimitive(dictionaryJson).toString(),
            )
    }

    fun install(
        webView: WebView,
        allowedOrigin: String,
        scriptTemplate: String,
        translator: TranslatorSession,
    ): Session? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return null
        require(Uri.parse(allowedOrigin).scheme.equals("https", ignoreCase = true)) {
            "Translator bridge requires an HTTPS origin"
        }
        val session = Session(UUID.randomUUID().toString())
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView,
                OBJECT_NAME,
                setOf(allowedOrigin),
            ) { view, message, sourceOrigin, isMainFrame, _ ->
                if (!isMainFrame ||
                    !sourceOrigin.sameOrigin(Uri.parse(allowedOrigin)) ||
                    message.type != WebMessageCompat.TYPE_STRING
                ) return@addWebMessageListener
                val texts = parseRequest(message.data.orEmpty(), session.token)
                    ?: return@addWebMessageListener
                translator.request(texts) { translations ->
                    val payload = buildJsonObject {
                        translations.forEach { (source, translation) ->
                            put(source, translation)
                        }
                    }
                    view.post {
                        view.evaluateJavascript(
                            "globalThis.__makerplayApplyTranslations(" +
                                "${JsonPrimitive(session.token)},$payload);",
                            null,
                        )
                    }
                }
            }
        }
        WebViewCompat.addDocumentStartJavaScript(
            webView,
            source(scriptTemplate, session, translator.initialDictionary()),
            setOf(allowedOrigin),
        )
        return session
    }

    fun uninstall(webView: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(webView, OBJECT_NAME)
        }
    }

    internal fun parseRequest(message: String, expectedToken: String): List<String>? {
        if (message.length > MAX_MESSAGE_CHARS) return null
        return runCatching {
            val root = Json.parseToJsonElement(message).jsonObject
            if (root["v"]?.jsonPrimitive?.intOrNull != 1 ||
                root["token"]?.jsonPrimitive?.contentOrNull != expectedToken
            ) return null
            root["texts"]?.jsonArray
                ?.take(MAX_TEXTS_PER_MESSAGE)
                ?.mapNotNull { element ->
                    (element as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { it.isNotBlank() && it.length <= MAX_TEXT_CHARS }
                }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun Uri.sameOrigin(expected: Uri): Boolean =
        scheme.equals(expected.scheme, ignoreCase = true) &&
            host.equals(expected.host, ignoreCase = true) &&
            effectivePort() == expected.effectivePort()

    private fun Uri.effectivePort(): Int = when {
        port != -1 -> port
        scheme.equals("https", ignoreCase = true) -> 443
        else -> -1
    }
}
