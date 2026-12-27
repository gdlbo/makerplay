package io.github.gdlbo.makerplay.feature.importer

import io.github.gdlbo.makerplay.model.GameSummary
import io.github.gdlbo.makerplay.model.defaultBackendId
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GamePath
import io.github.gdlbo.makerplay.vfs.IndexedGameFile
import io.github.gdlbo.makerplay.wolfformat.WolfArchiveProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GameImportEngine(
    private val detector: GameDetector = GameDetector(),
    private val now: () -> Long = System::currentTimeMillis,
    /** Parent directory for EVB spool files; null disables packed-exe expansion. */
    private val evbSpoolDir: File? = null,
) {
    suspend fun link(
        source: ImportSource,
        sourceRoot: File,
        store: PrivateGameStore,
        importId: String = UUID.randomUUID().toString(),
        onProgress: suspend (ImportProgress) -> Unit = {},
        sourceLocation: String? = null,
    ): ImportResult = withContext(Dispatchers.IO) {
        expandEvb(source) { expandedSource ->
            linkExpanded(
                expandedSource,
                sourceRoot,
                store,
                importId,
                onProgress,
                sourceLocation ?: sourceRoot.canonicalPath,
            )
        }
    }

    private suspend fun <T> expandEvb(source: ImportSource, block: suspend (ImportSource) -> T): T {
        val spoolDir = evbSpoolDir?.let { File(it, "evb-" + UUID.randomUUID()) }
        if (spoolDir == null) return block(source)
        try {
            return block(EvbExpandingImportSource(source, spoolDir))
        } finally {
            spoolDir.deleteRecursively()
        }
    }

    private suspend fun linkExpanded(
        source: ImportSource,
        sourceRoot: File,
        store: PrivateGameStore,
        importId: String,
        onProgress: suspend (ImportProgress) -> Unit,
        sourceLocation: String?,
    ): ImportResult = withContext(Dispatchers.IO) {
        val entries = scanEntries(source, onProgress)
        val detected = detector.detect(entries, source.rootName ?: sourceRoot.name)
        val selected = entries
            .filter { it.relativePath.startsWith(detected.sourcePrefix, ignoreCase = true) }
            .map { entry -> entry.copy(relativePath = entry.relativePath.drop(detected.sourcePrefix.length)) }
            .filter { it.relativePath.isNotBlank() }
            .filterNot(::isReservedRootFile)
        validateEntries(selected)

        val canonicalSource = sourceRoot.canonicalFile
        val actualSourcePrefix = entries
            .firstOrNull {
                it.relativePath.equals(
                    "${detected.sourcePrefix}index.html",
                    ignoreCase = true
                )
            }
            ?.relativePath
            ?.dropLast("index.html".length)
            .orEmpty()
        val contentRoot = actualSourcePrefix.removeSuffix("/")
            .takeIf(String::isNotEmpty)
            ?.let { File(canonicalSource, it).canonicalFile }
            ?: canonicalSource

        // Direct play can only see files on disk. Packed Game.exe / EVB entries are
        // expanded into synthetic ImportSource rows for detection, then discarded with
        // the spool — so fall back to copy when any selected game file is not loose.
        val contentRootUsable = contentRoot.isDirectory &&
            contentRoot.toPath().startsWith(canonicalSource.toPath())
        val missingLooseFiles = !contentRootUsable || selected.any { entry ->
            !File(contentRoot, entry.relativePath).isFile
        }
        if (missingLooseFiles) {
            return@withContext importExpanded(source, store, importId, onProgress, sourceLocation)
        }
        store.requireUniqueSource(sourceLocation, contentRoot.canonicalPath)

        val totalBytes = selected.sumOf { it.size.coerceAtLeast(0L) }
        onProgress(
            ImportProgress(
                ImportPhase.FINALIZING,
                0L,
                totalBytes,
                0L,
                selected.size.toLong()
            )
        )
        validateWolfArchives(contentRoot)

        val staging = store.begin(importId)
        try {
            val game = detected.toGameSummary(importId)
            GameFileIndex.build(contentRoot).write(staging)
            store.writeMetadata(
                staging,
                game,
                directSource = contentRoot,
                sourceLocation = sourceLocation,
            )
            val installed = store.commit(staging, game.id)
            onProgress(
                ImportProgress(
                    ImportPhase.FINALIZING,
                    totalBytes,
                    totalBytes,
                    selected.size.toLong(),
                    selected.size.toLong()
                )
            )
            ImportResult(game, installed.name)
        } catch (error: Throwable) {
            store.abort(staging)
            throw error
        }
    }

    suspend fun import(
        source: ImportSource,
        store: PrivateGameStore,
        importId: String = UUID.randomUUID().toString(),
        onProgress: suspend (ImportProgress) -> Unit = {},
        sourceLocation: String? = null,
    ): ImportResult = expandEvb(source) { expandedSource ->
        importExpanded(expandedSource, store, importId, onProgress, sourceLocation)
    }

    private suspend fun importExpanded(
        source: ImportSource,
        store: PrivateGameStore,
        importId: String,
        onProgress: suspend (ImportProgress) -> Unit,
        sourceLocation: String?,
    ): ImportResult = withContext(Dispatchers.IO) {
        store.requireUniqueSource(sourceLocation)
        val entries = scanEntries(source, onProgress)
        val fallbackTitle = source.rootName
        val sourceLayout = detector.detect(entries, fallbackTitle)
        val selected = entries
            .filter { it.relativePath.startsWith(sourceLayout.sourcePrefix, ignoreCase = true) }
            .map { entry -> entry.copy(relativePath = entry.relativePath.drop(sourceLayout.sourcePrefix.length)) }
            .filter { it.relativePath.isNotBlank() }
            .filterNot(::isReservedRootFile)
        validateEntries(selected)
        val totalBytes = selected.sumOf { it.size.coerceAtLeast(0L) }
        onProgress(ImportProgress(ImportPhase.COPYING, 0L, totalBytes, 0L, selected.size.toLong()))
        val staging = store.begin(importId)
        try {
            val copied = copyEntries(selected, staging, totalBytes, onProgress)
            onProgress(
                ImportProgress(
                    ImportPhase.FINALIZING,
                    copied.sumOf { it.size },
                    totalBytes,
                    selected.size.toLong(),
                    selected.size.toLong(),
                ),
            )
            validateWolfArchives(staging, selected.map { it.relativePath })
            val detected = detector.detect(
                copied.map { file ->
                    ImportEntry(
                        relativePath = file.path.value,
                        size = file.size,
                        open = { File(staging, file.path.value).inputStream() },
                    )
                },
                fallbackTitle,
            )
            val game = detected.toGameSummary(importId)
            GameFileIndex.build(staging, copied).write()
            store.writeMetadata(staging, game, sourceLocation = sourceLocation)
            val installed = store.commit(staging, game.id)
            ImportResult(game, installed.name)
        } catch (error: Throwable) {
            store.abort(staging)
            throw error
        }
    }

    /**
     * Copies [selected] into the fresh [staging] directory with a bounded
     * worker pool. Workers pull entries from a shared index, so queued work
     * stays O(1) regardless of file count, and the first failure cancels the
     * rest. Returns index rows for the copied files in entry order.
     */
    private suspend fun copyEntries(
        selected: List<ImportEntry>,
        staging: File,
        totalBytes: Long,
        onProgress: suspend (ImportProgress) -> Unit,
    ): List<IndexedGameFile> {
        val stagingRoot = staging.canonicalFile
        val destinations = selected.map { resolveDestination(stagingRoot, it.relativePath) }
        // Create directories up front so workers never race on mkdirs.
        destinations.mapNotNullTo(sortedSetOf(compareBy { it.path })) { it.parentFile }
            .forEach { parent ->
                check(parent.isDirectory || parent.mkdirs()) { "Unable to create import directory" }
            }

        val copied = arrayOfNulls<IndexedGameFile>(selected.size)
        val nextIndex = AtomicInteger(0)
        val copiedBytes = AtomicLong(0L)
        val copiedFiles = AtomicLong(0L)
        val progressMutex = Mutex()
        val progressThrottle = ProgressThrottle()

        suspend fun reportProgress(force: Boolean = false) {
            if (!force && !progressThrottle.shouldReport()) return
            // Progress callbacks are not required to be thread-safe.
            progressMutex.withLock {
                onProgress(
                    ImportProgress(
                        ImportPhase.COPYING,
                        copiedBytes.get(),
                        totalBytes,
                        copiedFiles.get(),
                        selected.size.toLong(),
                    ),
                )
            }
        }

        val workers = minOf(COPY_WORKERS, selected.size).coerceAtLeast(1)
        coroutineScope {
            (0 until workers).map {
                async(Dispatchers.IO) {
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        ensureActive()
                        val index = nextIndex.getAndIncrement()
                        if (index >= selected.size) break
                        val entry = selected[index]
                        val destination = destinations[index]
                        var fileBytes = 0L
                        entry.open().use { input ->
                            FileOutputStream(destination).use { output ->
                                while (true) {
                                    ensureActive()
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    output.write(buffer, 0, read)
                                    fileBytes += read
                                    if (fileBytes > MAX_FILE_BYTES) {
                                        throw ImportFailure("A game file exceeds the supported size.")
                                    }
                                    if (copiedBytes.addAndGet(read.toLong()) > MAX_TOTAL_BYTES) {
                                        throw ImportFailure("Import exceeds the supported size")
                                    }
                                    reportProgress()
                                }
                            }
                        }
                        // No per-file fsync: staging is discarded on failure and
                        // the index/metadata sync at publish time.
                        copied[index] = IndexedGameFile(
                            path = GamePath.parse(entry.relativePath),
                            size = fileBytes,
                            lastModifiedMillis = destination.lastModified(),
                        )
                        if (copiedFiles.incrementAndGet() == selected.size.toLong()) {
                            reportProgress(force = true)
                        } else {
                            reportProgress()
                        }
                    }
                }
            }.awaitAll()
        }
        return copied.map { requireNotNull(it) }
    }

    private suspend fun scanEntries(
        source: ImportSource,
        onProgress: suspend (ImportProgress) -> Unit,
    ): List<ImportEntry> {
        var discoveredFiles = 0L
        var discoveredBytes = 0L
        val progressThrottle = ProgressThrottle(SCAN_PROGRESS_INTERVAL_NANOS)
        onProgress(ImportProgress(ImportPhase.SCANNING, 0L, 0L, 0L, 0L))
        val entries = source.scanEntries { entry ->
            currentCoroutineContext().ensureActive()
            discoveredFiles++
            discoveredBytes += entry.size.coerceAtLeast(0L)
            if (discoveredFiles == 1L || progressThrottle.shouldReport()) {
                onProgress(
                    ImportProgress(
                        ImportPhase.SCANNING,
                        discoveredBytes,
                        0L,
                        discoveredFiles,
                        0L,
                    ),
                )
            }
        }
        if (discoveredFiles > 0L) {
            onProgress(
                ImportProgress(
                    ImportPhase.SCANNING,
                    discoveredBytes,
                    0L,
                    discoveredFiles,
                    0L,
                ),
            )
        }
        return validateEntries(entries)
    }

    private fun validateEntries(entries: List<ImportEntry>): List<ImportEntry> {
        if (entries.isEmpty()) throw ImportFailure("The selected folder is empty.")
        val seen = HashSet<String>(entries.size)
        entries.forEach { entry ->
            validateRelativePath(entry.relativePath)
            if (
                isReservedRootFile(entry) &&
                !entry.relativePath.equals(CONTROLLER_LAYOUT_FILE, ignoreCase = true)
            ) {
                throw ImportFailure("The selected folder contains an unsafe file path.")
            }
            if (entry.size > MAX_FILE_BYTES) throw ImportFailure("A game file exceeds the supported size.")
            if (!seen.add(entry.relativePath.lowercase(Locale.ROOT))) {
                throw ImportFailure("The selected folder contains duplicate file paths.")
            }
        }
        return entries
    }

    /** `.wolf` containers, plus the 1.x root archive named after the game. */
    private fun isWolfArchiveFile(root: File, file: File): Boolean =
        file.extension.equals("wolf", true) ||
            (file.extension.equals("data", true) &&
                file.parentFile == root &&
                !file.nameWithoutExtension.equals("Game", true))

    /**
     * Rejects `.wolf` archives in families the runtime reader does not
     * implement. Header probing only: table/entry decoding happens in the
     * Rust reader at launch, including custom keys from `Game.dat` and Pro
     * key archives beside the data archives.
     */
    private fun validateWolfArchives(root: File, knownRelativePaths: List<String>? = null) {
        val archives = if (knownRelativePaths != null) {
            knownRelativePaths
                .map { File(root, it) }
                .filter { isWolfArchiveFile(root, it) }
        } else {
            root.walkTopDown()
                .filter { it.isFile && isWolfArchiveFile(root, it) }
                .toList()
        }
        val hasDataArchive = archives.any { !WolfArchiveProbe.isProKeyArchiveName(it.name) }
        for (file in archives) {
            val rejection = WolfArchiveProbe.probe(file, hasDataArchive) ?: continue
            throw ImportFailure(
                "The game data archive ${file.name} is not supported: $rejection.",
            )
        }
    }

    private fun validateRelativePath(path: String) {
        val segments = path.split('/')
        if (
            path.isBlank() || path.startsWith('/') || path.contains('\\') ||
            segments.size > MAX_DEPTH || segments.any { it.isBlank() || it == "." || it == ".." } ||
            segments.any { '/' in it || '\\' in it } ||
            path.equals(PrivateGameStore.METADATA_FILE, ignoreCase = true)
        ) {
            throw ImportFailure("The selected folder contains an unsafe file path.")
        }
    }

    private fun isReservedRootFile(entry: ImportEntry): Boolean =
        '/' !in entry.relativePath &&
                entry.relativePath.lowercase(Locale.ROOT) in GameFileIndex.RESERVED_FILE_NAMES

    private fun resolveDestination(stagingRoot: File, relativePath: String): File {
        // Paths are validated segment by segment and staging is a fresh
        // directory only this import writes to, so a lexical check suffices.
        val destination = File(stagingRoot, relativePath)
        if (!destination.path.startsWith(stagingRoot.path + File.separator)) {
            throw ImportFailure("The selected folder contains an unsafe file path.")
        }
        return destination
    }

    private fun DetectedGame.toGameSummary(gameId: String) = GameSummary(
        id = gameId,
        title = title,
        engine = engine,
        backend = engine.defaultBackendId(),
        engineVersion = engineVersion,
        plugins = plugins,
        artworkRelativePath = artworkRelativePath,
        installedAtEpochMillis = now(),
    )

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val COPY_WORKERS = 4
        const val CONTROLLER_LAYOUT_FILE = "gamepad.json"
        const val MAX_DEPTH = 64
        const val MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024
        const val MAX_FILE_BYTES = MAX_TOTAL_BYTES
        const val MIN_EVB_IMAGE_BYTES = 1L * 1024 * 1024
        const val SCAN_PROGRESS_INTERVAL_NANOS = 200L * 1_000_000L
    }
}

private class ProgressThrottle(
    private val intervalNanos: Long = 150L * 1_000_000L,
) {
    private val lastReportNanos = AtomicLong(System.nanoTime())

    fun shouldReport(): Boolean {
        val now = System.nanoTime()
        val last = lastReportNanos.get()
        if (now - last < intervalNanos) return false
        return lastReportNanos.compareAndSet(last, now)
    }
}