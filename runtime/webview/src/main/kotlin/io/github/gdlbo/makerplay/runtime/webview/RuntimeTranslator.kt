package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.translator.OpenAiCompatibleClient
import io.github.gdlbo.makerplay.translator.TranslationCache
import io.github.gdlbo.makerplay.translator.TranslationEngine
import io.github.gdlbo.makerplay.translator.TranslatorConfig
import io.github.gdlbo.makerplay.translator.TranslatorException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Host-provided translator wiring: the app owns settings, secret storage and
 * on-disk locations; the runtime only consumes them per session.
 */
interface TranslatorHost {
    /** Current provider config, or null when the translator is not set up. */
    fun config(): TranslatorConfig?

    /** Persistent translation-memory file for one game and target language. */
    fun cacheFile(gameId: String, targetLanguage: String): File

    /** Generated translation-mod directory for one game and target language. */
    fun modDirectory(gameId: String, targetLanguage: String): File
}

/**
 * One game's runtime translation state: dictionary snapshot for injection,
 * an engine backed by the persistent cache, and in-flight deduplication so
 * a window redrawn every frame cannot queue the same string twice.
 */
class TranslatorSession(
    val config: TranslatorConfig,
    private val cache: TranslationCache,
    private val onError: (String) -> Unit = {},
) : AutoCloseable {
    private val engine = TranslationEngine(OpenAiCompatibleClient(), cache)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val requestsSinceFlush = java.util.concurrent.atomic.AtomicInteger(0)

    /** Dictionary to inject at document start, capped to keep the script sane. */
    fun initialDictionary(): Map<String, String> {
        val dictionary = cache.dictionary()
        if (dictionary.size <= MAX_INJECTED_ENTRIES) return dictionary
        return dictionary.entries.take(MAX_INJECTED_ENTRIES)
            .associate { it.key to it.value }
    }

    /**
     * Translates [texts] asynchronously and reports the new entries through
     * [onTranslated]. Cache hits are answered without a network call.
     */
    fun request(texts: List<String>, onTranslated: (Map<String, String>) -> Unit) {
        val fresh = texts.filter { inFlight.add(it) }
        if (fresh.isEmpty()) return
        scope.launch {
            try {
                val flush = requestsSinceFlush.incrementAndGet() % FLUSH_EVERY_REQUESTS == 0
                val result = engine.translateAll(fresh, config, flushCache = flush)
                val changed = result.translations.filter { (source, translation) ->
                    source != translation
                }
                if (changed.isNotEmpty()) onTranslated(changed)
            } catch (failure: TranslatorException) {
                onError("${failure.kind}: ${failure.message}")
            } catch (failure: Exception) {
                onError(failure.message ?: failure.javaClass.simpleName)
            } finally {
                fresh.forEach(inFlight::remove)
            }
        }
    }

    override fun close() {
        scope.cancel()
        cache.flush()
    }

    companion object {
        const val MAX_INJECTED_ENTRIES = 20_000
        private const val FLUSH_EVERY_REQUESTS = 20
    }
}
