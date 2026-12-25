package io.github.gdlbo.makerplay.translator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/** Progress of a bulk translation run, reported after every finished batch. */
data class TranslationProgress(
    val total: Int,
    val completed: Int,
    val fromCache: Int,
    val failed: Int,
) {
    val fraction: Float get() = if (total == 0) 1f else completed.toFloat() / total
}

data class TranslationResult(
    /** Source -> translation for every requested string (identity when skipped/failed). */
    val translations: Map<String, String>,
    val fromCache: Int,
    val translated: Int,
    val failed: Int,
    val skipped: Int,
)

/**
 * Batch orchestration shared by the runtime hook and mod generation:
 * dedupe, glossary and cache first, placeholder protection around the
 * provider call, chunking by count and characters, bounded parallelism.
 *
 * A string whose translation comes back with broken placeholder tokens
 * falls back to the original and counts as failed; it is not cached, so a
 * later run can retry it with a better model.
 */
class TranslationEngine(
    private val provider: TranslationProvider,
    private val cache: TranslationCache? = null,
) {

    suspend fun translateAll(
        texts: Collection<String>,
        config: TranslatorConfig,
        contexts: Map<String, String> = emptyMap(),
        onProgress: (TranslationProgress) -> Unit = {},
        flushCache: Boolean = true,
    ): TranslationResult {
        val unique = texts.filter { it.isNotEmpty() }.distinct()
        val result = HashMap<String, String>(unique.size)
        var fromCache = 0
        var skipped = 0
        val pending = mutableListOf<String>()

        for (text in unique) {
            val glossaryHit = config.glossary[text]
            val cached = if (glossaryHit == null) cache?.get(text) else null
            when {
                glossaryHit != null -> result[text] = glossaryHit
                cached != null -> {
                    result[text] = cached
                    fromCache++
                }
                !PlaceholderProtector.isTranslatable(text) ||
                    (config.sourceLanguage == TranslatorConfig.SOURCE_AUTO &&
                        PlaceholderProtector.looksAlreadyInTargetScript(
                            text,
                            config.targetLanguage,
                        )) ||
                    config.sourceLanguage == config.targetLanguage -> {
                    result[text] = text
                    skipped++
                }
                else -> pending += text
            }
        }

        val completed = AtomicInteger(result.size)
        val failed = AtomicInteger(0)
        val translated = AtomicInteger(0)
        onProgress(TranslationProgress(unique.size, completed.get(), fromCache, 0))
        if (pending.isEmpty()) {
            return TranslationResult(result, fromCache, 0, 0, skipped)
        }

        val batches = chunk(pending, config)
        val semaphore = Semaphore(config.parallelBatches)
        coroutineScope {
            batches.map { batch ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        val outcome = translateBatch(batch, config, contexts)
                        synchronized(result) { result.putAll(outcome.translations) }
                        translated.addAndGet(outcome.translated)
                        failed.addAndGet(outcome.failed)
                        val done = completed.addAndGet(batch.size)
                        onProgress(
                            TranslationProgress(unique.size, done, fromCache, failed.get()),
                        )
                    }
                }
            }.awaitAll()
        }
        if (flushCache) cache?.flush()
        return TranslationResult(
            translations = result,
            fromCache = fromCache,
            translated = translated.get(),
            failed = failed.get(),
            skipped = skipped,
        )
    }

    private data class BatchOutcome(
        val translations: Map<String, String>,
        val translated: Int,
        val failed: Int,
    )

    private suspend fun translateBatch(
        batch: List<String>,
        config: TranslatorConfig,
        contexts: Map<String, String>,
    ): BatchOutcome {
        // Leading/trailing whitespace is layout, not language: keep it out
        // of the request and re-apply it to the result.
        val cores = batch.map { it.trim() }
        val protected = cores.map { PlaceholderProtector.protect(it) }
        val masked = protected.map { it.text }
        val raw = try {
            provider.translateBatch(masked, batch.map { contexts[it].orEmpty() }, config)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TranslatorException) {
            // One bad batch must not sink a whole mod-generation run; the
            // strings stay untranslated and uncached for a later retry.
            // Auth/config errors are different: every batch would fail the
            // same way, so surface them immediately.
            if (failure.kind == TranslatorErrorKind.AUTH ||
                failure.kind == TranslatorErrorKind.INVALID_CONFIG
            ) {
                throw failure
            }
            // Estimate was off and the provider hit a context/output limit:
            // split and retry smaller instead of losing the whole batch.
            if (batch.size > 1 && isLimitFailure(failure)) {
                val half = batch.size / 2
                val first = translateBatch(batch.subList(0, half), config, contexts)
                val second = translateBatch(batch.subList(half, batch.size), config, contexts)
                return BatchOutcome(
                    first.translations + second.translations,
                    first.translated + second.translated,
                    first.failed + second.failed,
                )
            }
            return BatchOutcome(batch.associateWith { it }, translated = 0, failed = batch.size)
        }
        val translations = HashMap<String, String>(batch.size)
        var translated = 0
        var failed = 0
        batch.forEachIndexed { index, original ->
            val restored = PlaceholderProtector.restore(raw[index].trim(), protected[index].tokens)
            if (restored == null || restored.isBlank()) {
                translations[original] = original
                failed++
            } else {
                val lead = original.takeWhile { it.isWhitespace() }
                val trail = original.takeLastWhile { it.isWhitespace() }
                val full = lead + restored + trail
                translations[original] = full
                translated++
                cache?.put(original, full)
            }
        }
        return BatchOutcome(translations, translated, failed)
    }

    private fun isLimitFailure(failure: TranslatorException): Boolean {
        val message = failure.message.orEmpty().lowercase()
        return listOf(
            "context", "too long", "maximum", "token limit", "output token",
            "max_output_tokens", "max_tokens", "length",
        ).any { it in message }
    }

    private fun chunk(texts: List<String>, config: TranslatorConfig): List<List<String>> {
        // A batch must fit the context window (prompt + input + reserved
        // output) and produce an answer inside the output cap: translated
        // text is roughly the source size, plus JSON overhead per item.
        val inputBudget = config.batchInputTokenBudget()
        // Reasoning tokens come out of the same output cap as the answer.
        val answerShare = when (config.reasoningEffort) {
            "none", "default" -> 0.9
            "minimal", "low" -> 0.75
            "medium" -> 0.6
            "high" -> 0.45
            else -> 0.3
        }
        val outputBudget = (config.maxOutputTokens * answerShare).toInt()
        val batches = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentChars = 0
        var currentInputTokens = 0
        var currentOutputTokens = 0
        for (text in texts) {
            val length = text.length
            val inputTokens = TranslatorConfig.estimateTokens(text) + ITEM_OVERHEAD_TOKENS
            val outputTokens = (TranslatorConfig.estimateTokens(text) * 1.4).toInt() +
                ITEM_OVERHEAD_TOKENS
            if (current.isNotEmpty() &&
                (current.size >= config.batchSize ||
                    currentChars + length > config.maxCharsPerBatch ||
                    currentInputTokens + inputTokens > inputBudget ||
                    currentOutputTokens + outputTokens > outputBudget)
            ) {
                batches += current
                current = mutableListOf()
                currentChars = 0
                currentInputTokens = 0
                currentOutputTokens = 0
            }
            current += text
            currentChars += length
            currentInputTokens += inputTokens
            currentOutputTokens += outputTokens
        }
        if (current.isNotEmpty()) batches += current
        return batches
    }

    private companion object {
        /** JSON wrapper, id and context hint around one string. */
        const val ITEM_OVERHEAD_TOKENS = 16
    }
}
