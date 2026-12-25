package io.github.gdlbo.makerplay.runtime.webview

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object RuntimeAsyncExecutor {
    private const val MAX_WORKERS = 4
    private const val QUEUE_PER_WORKER = 32
    private const val REQUESTS_PER_WORKER = 16
    private const val MAX_ATTACHMENT_REQUESTS = 64
    private const val MAX_ATTACHMENT_CHARS = 32L * 1024L * 1024L

    internal val workerCount: Int = workerCount(Runtime.getRuntime().availableProcessors())
    internal val attachmentLimit: Int =
        (workerCount * REQUESTS_PER_WORKER).coerceIn(8, MAX_ATTACHMENT_REQUESTS)
    internal val maxAttachmentChars: Long = MAX_ATTACHMENT_CHARS

    internal fun workerCount(availableProcessors: Int): Int = when {
        availableProcessors <= 2 -> 1
        availableProcessors <= 4 -> 2
        else -> minOf(MAX_WORKERS, maxOf(2, availableProcessors / 2))
    }

    internal fun create(name: String): ThreadPoolExecutor =
        ThreadPoolExecutor(
            workerCount,
            workerCount,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(workerCount * QUEUE_PER_WORKER),
            NamedThreadFactory(name),
        ).apply {
            allowCoreThreadTimeOut(true)
        }

    private class NamedThreadFactory(private val name: String) : ThreadFactory {
        private val sequence = AtomicInteger(0)

        override fun newThread(task: Runnable): Thread =
            Thread(task, "$name-${sequence.incrementAndGet()}").apply { isDaemon = true }
    }
}

/**
 * Bounded FIFO queue over a shared executor. Exclusive entries (the
 * default) run alone and act as a barrier: nothing submitted after them
 * starts until they finish, so mutation ordering is preserved exactly as
 * with a strictly serial queue. Non-exclusive entries may run concurrently
 * with each other, up to [maxConcurrent], which lets read-only filesystem
 * operations use the worker pool instead of serializing behind one another.
 */
internal class RuntimeSerialQueue(
    private val executor: Executor,
    private val capacity: Int = RuntimeAsyncExecutor.attachmentLimit,
    private val maxWeight: Long = RuntimeAsyncExecutor.maxAttachmentChars,
    private val maxConcurrent: Int = 1,
) {
    private data class Entry(
        val weight: Int,
        val exclusive: Boolean,
        val task: () -> Unit,
        val rejected: () -> Unit,
    )

    private val lock = Any()
    private val pending = ArrayDeque<Entry>()
    private var outstanding = 0
    private var outstandingWeight = 0L
    private var active = 0
    private var activeExclusive = false
    private var closed = false

    init {
        require(maxConcurrent >= 1) { "maxConcurrent must be positive" }
    }

    fun submit(
        weight: Int,
        exclusive: Boolean = true,
        task: () -> Unit,
        rejected: () -> Unit,
    ): Boolean {
        require(weight >= 0) { "weight must not be negative" }
        val launch = synchronized(lock) {
            if (closed || outstanding >= capacity || outstandingWeight + weight > maxWeight) {
                return false
            }
            pending.addLast(Entry(weight, exclusive, task, rejected))
            outstanding += 1
            outstandingWeight += weight
            takeLaunchableLocked()
        }
        launch.forEach(::dispatch)
        return true
    }

    fun close() {
        val dropped = synchronized(lock) {
            if (closed) return
            closed = true
            drainPendingLocked()
        }
        dropped.forEach { it.rejected() }
    }

    /** Entries that may start now, removed from [pending] and counted active. */
    private fun takeLaunchableLocked(): List<Entry> {
        if (closed || activeExclusive) return emptyList()
        val launch = mutableListOf<Entry>()
        while (pending.isNotEmpty()) {
            val head = pending.first()
            if (head.exclusive) {
                if (active > 0) break
                pending.removeFirst()
                active += 1
                activeExclusive = true
                launch += head
                break
            }
            if (active >= maxConcurrent) break
            pending.removeFirst()
            active += 1
            launch += head
        }
        return launch
    }

    private fun dispatch(entry: Entry) {
        try {
            executor.execute { runEntry(entry) }
        } catch (_: RejectedExecutionException) {
            // The executor is shutting down; drop this entry and everything
            // still pending, as the serial queue did. Entries already
            // running on other workers finish normally.
            val dropped = synchronized(lock) {
                active -= 1
                if (entry.exclusive) activeExclusive = false
                outstanding -= 1
                outstandingWeight -= entry.weight
                closed = true
                drainPendingLocked()
            }
            entry.rejected()
            dropped.forEach { it.rejected() }
        }
    }

    private fun runEntry(entry: Entry) {
        try {
            entry.task()
        } finally {
            val launch = synchronized(lock) {
                active -= 1
                if (entry.exclusive) activeExclusive = false
                outstanding -= 1
                outstandingWeight -= entry.weight
                takeLaunchableLocked()
            }
            launch.forEach(::dispatch)
        }
    }

    private fun drainPendingLocked(): List<Entry> {
        val dropped = buildList {
            while (pending.isNotEmpty()) add(pending.removeFirst())
        }
        outstanding -= dropped.size
        outstandingWeight -= dropped.sumOf { it.weight.toLong() }
        return dropped
    }
}
