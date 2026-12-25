package io.github.gdlbo.makerplay.vfs

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class IndexedGameFile(
    val path: GamePath,
    val size: Long,
    val lastModifiedMillis: Long,
    /** Lowercase lookup key, persisted in the prebuilt cache so loading never re-folds paths. */
    val foldedPath: String = path.folded,
)

class GameFileIndex private constructor(
    private val root: File,
    entries: List<IndexedGameFile>,
    prebuiltChildren: Map<String, List<String>>? = null,
) {
    val entries: List<IndexedGameFile> =
        Collections.unmodifiableList(entries.sortedBy { it.path.value })
    private val exact = buildMap {
        this@GameFileIndex.entries.forEach { entry ->
            require(put(entry.path.value, entry) == null) { "Game index contains duplicate paths" }
        }
    }
    private val folded = buildMap {
        this@GameFileIndex.entries.forEach { entry ->
            val previous = put(entry.foldedPath, entry)
            require(previous == null || previous.path == entry.path) {
                "Game files collide when matched case-insensitively"
            }
        }
    }
    private val directoryChildren: Map<String, List<String>> =
        prebuiltChildren ?: buildDirectoryChildren(this.entries)

    /** Entries bucketed by lowercase extension (no dot), each bucket in path order. */
    private val byExtension: Map<String, List<IndexedGameFile>> =
        this.entries.groupBy { extensionOf(it.foldedPath) }

    /**
     * Parent directories already verified link-free and inside [root], by
     * relative path. Bounded by the indexed directories; entries are fixed
     * for the life of the index, so the cache is never invalidated. A
     * directory swapped for a link after its first verification is not
     * rechecked — the final file still is (see [file] / GameFileSystem.open).
     */
    private val verifiedDirectories = ConcurrentHashMap<String, File>()

    fun exact(path: GamePath): IndexedGameFile? = exact[path.value]

    fun folded(path: GamePath): IndexedGameFile? = folded[path.folded]

    fun list(rawPath: String): List<String>? {
        val key = rawPath.trim('/').lowercase(Locale.ROOT)
        return directoryChildren[key]
    }

    /** All indexed files with [extension] (with or without dot, any case), in path order. */
    fun entriesWithExtension(extension: String): List<IndexedGameFile> =
        byExtension[extension.trimStart('.').lowercase(Locale.ROOT)].orEmpty()

    /**
     * Every entry, with files whose extension is in [priorityExtensions] first
     * (in the given extension order), the rest in path order. Extensionless
     * asset probes hit the common formats without scanning the whole index.
     */
    fun enumerate(priorityExtensions: List<String> = DEFAULT_ENUMERATION_PRIORITY): List<IndexedGameFile> {
        val seen = HashSet<String>()
        val ordered = ArrayList<IndexedGameFile>(entries.size)
        priorityExtensions.forEach { extension ->
            val key = extension.trimStart('.').lowercase(Locale.ROOT)
            if (seen.add(key)) ordered += byExtension[key].orEmpty()
        }
        entries.forEach { entry ->
            if (extensionOf(entry.foldedPath) !in seen) ordered += entry
        }
        return ordered
    }

    /**
     * On-disk file for [entry], or null when a path segment is a link or the
     * parent directory is unavailable. The parent directory is verified once
     * and cached; the final segment is link-checked on every call.
     */
    fun file(entry: IndexedGameFile): File? {
        val file = fileForOpen(entry) ?: return null
        return file.takeUnless { Files.isSymbolicLink(it.toPath()) }
    }

    /**
     * [file] without the final-segment link check: GameFileSystem.open
     * validates the final file with its single readAttributes instead of
     * paying a second stat here.
     */
    internal fun fileForOpen(entry: IndexedGameFile): File? {
        val value = entry.path.value
        val separator = value.lastIndexOf('/')
        if (separator < 0) return File(root, value)
        val directory = verifiedDirectory(value.substring(0, separator)) ?: return null
        return File(directory, value.substring(separator + 1))
    }

    private fun verifiedDirectory(relativePath: String): File? {
        verifiedDirectories[relativePath]?.let { return it }
        var directory = root
        relativePath.split('/').forEach { segment ->
            directory = File(directory, segment)
            if (Files.isSymbolicLink(directory.toPath())) return null
        }
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val canonical = directory.canonicalFile
        if (!canonical.toPath().startsWith(root.toPath())) return null
        return verifiedDirectories.putIfAbsent(relativePath, canonical) ?: canonical
    }

    /**
     * Persists the prebuilt cache: folded keys, directory listings and a
     * fingerprint per directory (mtime; the root uses a hash of its visible
     * child names because save/log noise and the cache file itself keep
     * bumping the root mtime). Loading validates fingerprints only, so a
     * repeat launch stats directories instead of every file. A file edited
     * in place without touching its directory is not detected here; opening
     * it still fails closed on the recorded size/mtime.
     */
    fun write(indexRoot: File = root) {
        indexRoot.mkdirs()
        val target = File(indexRoot, INDEX_FILE)
        val temporary = File(indexRoot, INDEX_TEMP_FILE)
        // Fingerprints need the on-disk casing; listing keys are folded.
        val actualDirectories = HashMap<String, String>()
        entries.forEach { entry ->
            val segments = entry.path.value.split('/')
            for (end in 1 until segments.size) {
                val actual = segments.take(end).joinToString("/")
                actualDirectories.putIfAbsent(actual.lowercase(Locale.ROOT), actual)
            }
        }
        val directories = directoryChildren.keys.sorted()
        FileOutputStream(temporary).use { fileOutput ->
            DataOutputStream(BufferedOutputStream(fileOutput)).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(FORMAT_VERSION)
                output.writeLong(rootChildHash(root))
                output.writeInt(directories.size)
                directories.forEach { directory ->
                    val actual = actualDirectories[directory].orEmpty()
                    output.writeUTF(directory)
                    output.writeUTF(actual)
                    output.writeLong(directoryModifiedMillis(actual))
                    val children = directoryChildren.getValue(directory)
                    output.writeInt(children.size)
                    children.forEach(output::writeUTF)
                }
                output.writeInt(entries.size)
                entries.forEach { entry ->
                    output.writeUTF(entry.path.value)
                    output.writeUTF(entry.foldedPath)
                    output.writeLong(entry.size)
                    output.writeLong(entry.lastModifiedMillis)
                }
                output.flush()
                fileOutput.fd.sync()
            }
        }
        try {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temporary.delete()
        }
    }

    private fun directoryModifiedMillis(directory: String): Long {
        if (directory.isEmpty()) return 0L
        val file = File(root, directory)
        return try {
            Files.getLastModifiedTime(file.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis()
        } catch (_: Exception) {
            -1L
        }
    }

    companion object {
        const val INDEX_FILE = ".makerplay-vfs-index"
        private const val INDEX_TEMP_FILE = ".makerplay-vfs-index.tmp"
        private const val MAGIC = 0x47455646
        private const val FORMAT_VERSION = 2
        private const val MAX_DEPTH = 64
        private const val MAX_ENTRIES = 2_000_000
        private const val PRIVATE_METADATA_FILE = ".makerplay.properties"
        private const val CONTROLLER_LAYOUT_FILE = "gamepad.json"
        private const val MAX_SCAN_THREADS = 8
        private const val PARALLEL_VALIDATE_MIN_DIRECTORIES = 32

        /** Formats extensionless RPG Maker asset probes resolve to most often. */
        val DEFAULT_ENUMERATION_PRIORITY: List<String> = listOf(
            "png", "png_", "rpgmvp", "jpg", "jpeg", "webp", "gif", "bmp",
            "ogg", "ogg_", "rpgmvo", "m4a", "m4a_", "rpgmvm", "mp3", "wav",
            "json", "js", "html", "css", "txt",
        )
        private val EXTENSION_PRIORITY: Map<String, Int> =
            DEFAULT_ENUMERATION_PRIORITY.withIndex().associate { (index, ext) -> ext to index }

        val RESERVED_FILE_NAMES: Set<String> = setOf(
            INDEX_FILE.lowercase(Locale.ROOT),
            INDEX_TEMP_FILE.lowercase(Locale.ROOT),
            CONTROLLER_LAYOUT_FILE.lowercase(Locale.ROOT),
        )

        /** Runtime/log/save noise that would invalidate a persisted index on every launch. */
        fun isVolatileGamePath(path: String): Boolean {
            val lower = path.lowercase(Locale.ROOT)
            if (lower == "logs.txt" || lower == "debug.log") return true
            if (lower == "save" || lower.startsWith("save/")) return true
            if (lower.endsWith(".rpgsave") || lower.endsWith(".rmmzsave")) return true
            return false
        }

        fun loadOrBuild(
            root: File,
            indexRoot: File = root,
            entryScanner: (() -> List<IndexedGameFile>?)? = null,
        ): GameFileIndex = try {
            read(root, indexRoot)
        } catch (_: Exception) {
            build(root, entryScanner?.invoke()).also { it.write(indexRoot) }
        }

        fun build(root: File, preScanned: List<IndexedGameFile>? = null): GameFileIndex {
            val canonicalRoot = root.canonicalFile
            require(canonicalRoot.isDirectory) { "Game root is not a directory" }
            if (preScanned != null) {
                val filtered = preScanned.filterNot { entry ->
                    val value = entry.path.value
                    val parent = value.substringBeforeLast('/', missingDelimiterValue = "")
                    isVolatileGamePath(value) ||
                        (parent.isEmpty() && (
                            value.lowercase(Locale.ROOT) in RESERVED_FILE_NAMES ||
                                value.equals(PRIVATE_METADATA_FILE, ignoreCase = true)
                            ))
                }
                return GameFileIndex(canonicalRoot, filtered)
            }
            return GameFileIndex(canonicalRoot, scan(canonicalRoot))
        }

        /**
         * Parallel tree scan used when the native scanner is unavailable.
         * Directories are the work units; each child costs one NOFOLLOW stat
         * and relative paths are carried as strings, so no canonicalization
         * happens per file. Symlinks are rejected, which also keeps the walk
         * inside the root.
         */
        private fun scan(canonicalRoot: File): List<IndexedGameFile> {
            val entries = ConcurrentLinkedQueue<IndexedGameFile>()
            val failure = AtomicReference<Throwable>()
            val pending = AtomicInteger(1)
            val threads = minOf(
                MAX_SCAN_THREADS,
                Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            )
            val pool = Executors.newFixedThreadPool(threads) { runnable ->
                Thread(runnable, "makerplay-vfs-scan").apply { isDaemon = true }
            }

            fun submit(directory: File, relativeDir: String, depth: Int) {
                pool.execute {
                    try {
                        if (failure.get() == null) {
                            require(depth <= MAX_DEPTH) { "Game tree is nested too deeply" }
                            Files.newDirectoryStream(directory.toPath()).use { children ->
                                children.forEach { childPath ->
                                    if (failure.get() != null) return@forEach
                                    val name = childPath.fileName.toString()
                                    val relative =
                                        if (relativeDir.isEmpty()) name else "$relativeDir/$name"
                                    val attributes = Files.readAttributes(
                                        childPath,
                                        BasicFileAttributes::class.java,
                                        LinkOption.NOFOLLOW_LINKS,
                                    )
                                    require(!attributes.isSymbolicLink) {
                                        "Game tree contains a file link"
                                    }
                                    when {
                                        attributes.isDirectory -> {
                                            if (!isVolatileGamePath(relative)) {
                                                pending.incrementAndGet()
                                                submit(childPath.toFile(), relative, depth + 1)
                                            }
                                        }
                                        attributes.isRegularFile -> {
                                            val isRootReserved = relativeDir.isEmpty() && (
                                                name.lowercase(Locale.ROOT) in RESERVED_FILE_NAMES ||
                                                    name.equals(PRIVATE_METADATA_FILE, ignoreCase = true)
                                                )
                                            if (!isRootReserved && !isVolatileGamePath(relative)) {
                                                entries += IndexedGameFile(
                                                    path = GamePath.parse(relative),
                                                    size = attributes.size(),
                                                    lastModifiedMillis =
                                                        attributes.lastModifiedTime().toMillis(),
                                                )
                                            }
                                        }
                                        else -> error("Game tree contains an unsupported item")
                                    }
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    } finally {
                        if (pending.decrementAndGet() == 0) pool.shutdown()
                    }
                }
            }

            submit(canonicalRoot, "", 0)
            pool.awaitTermination(Long.MAX_VALUE, TimeUnit.MILLISECONDS)
            failure.get()?.let { throw it }
            return entries.toList()
        }

        private fun read(root: File, indexRoot: File): GameFileIndex {
            val canonicalRoot = root.canonicalFile
            DataInputStream(
                BufferedInputStream(FileInputStream(File(indexRoot, INDEX_FILE))),
            ).use { input ->
                require(input.readInt() == MAGIC) { "Invalid VFS index" }
                require(input.readInt() == FORMAT_VERSION) { "Unsupported VFS index version" }
                require(input.readLong() == rootChildHash(canonicalRoot)) { "VFS index is stale" }
                val directoryCount = input.readInt()
                require(directoryCount in 0..MAX_ENTRIES) { "Invalid VFS index size" }
                val fingerprints = ArrayList<Pair<String, Long>>(directoryCount)
                val children = HashMap<String, List<String>>(directoryCount)
                repeat(directoryCount) {
                    val directory = input.readUTF()
                    val actual = input.readUTF()
                    require(actual.isEmpty() || GamePath.parse(actual).value == actual) {
                        "Invalid VFS index directory"
                    }
                    fingerprints += actual to input.readLong()
                    val childCount = input.readInt()
                    require(childCount in 0..MAX_ENTRIES) { "Invalid VFS index size" }
                    children[directory] = List(childCount) { input.readUTF() }
                }
                val count = input.readInt()
                require(count in 0..MAX_ENTRIES) { "Invalid VFS index size" }
                val entries = List(count) {
                    val path = GamePath.parse(input.readUTF())
                    val foldedPath = input.readUTF()
                    val size = input.readLong()
                    val modified = input.readLong()
                    require(size >= 0L && modified >= 0L) { "Invalid VFS file metadata" }
                    IndexedGameFile(path, size, modified, foldedPath)
                }
                require(input.read() == -1) { "VFS index contains trailing data" }
                validateFingerprints(canonicalRoot, fingerprints)
                return GameFileIndex(canonicalRoot, entries, children)
            }
        }

        /** Directory mtimes change when a child is added, removed or renamed. */
        private fun validateFingerprints(root: File, fingerprints: List<Pair<String, Long>>) {
            fun check(fingerprint: Pair<String, Long>) {
                val (directory, expected) = fingerprint
                if (directory.isEmpty()) return
                val actual = try {
                    Files.getLastModifiedTime(
                        File(root, directory).toPath(),
                        LinkOption.NOFOLLOW_LINKS,
                    ).toMillis()
                } catch (_: Exception) {
                    -1L
                }
                require(actual == expected) { "VFS index is stale" }
            }
            if (fingerprints.size < PARALLEL_VALIDATE_MIN_DIRECTORIES) {
                fingerprints.forEach(::check)
                return
            }
            val threads = minOf(
                MAX_SCAN_THREADS,
                Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            )
            val pool = Executors.newFixedThreadPool(threads) { runnable ->
                Thread(runnable, "makerplay-vfs-validate").apply { isDaemon = true }
            }
            try {
                fingerprints.map { fingerprint -> pool.submit { check(fingerprint) } }
                    .forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }

        /** Hash of the root's indexed-visible child names; save/log/cache noise excluded. */
        private fun rootChildHash(root: File): Long {
            val names = root.list().orEmpty()
                .filterNot { name ->
                    val lower = name.lowercase(Locale.ROOT)
                    lower in RESERVED_FILE_NAMES ||
                        name.equals(PRIVATE_METADATA_FILE, ignoreCase = true) ||
                        isVolatileGamePath(name)
                }
                .sorted()
            var hash = -3750763034362895579L // FNV-1a 64 offset basis
            names.forEach { name ->
                name.forEach { char ->
                    hash = (hash xor char.code.toLong()) * 1099511628211L
                }
                hash = (hash xor 0xffL) * 1099511628211L
            }
            return hash
        }

        private fun buildDirectoryChildren(
            entries: List<IndexedGameFile>,
        ): Map<String, List<String>> {
            val children = HashMap<String, LinkedHashSet<String>>()
            val directories = HashSet<String>()
            entries.forEach { entry ->
                val segments = entry.path.value.split('/')
                for (childIndex in segments.indices) {
                    val directory =
                        segments.take(childIndex).joinToString("/").lowercase(Locale.ROOT)
                    children.getOrPut(directory, ::linkedSetOf).add(segments[childIndex])
                    if (childIndex < segments.lastIndex) {
                        directories += segments.take(childIndex + 1)
                            .joinToString("/").lowercase(Locale.ROOT)
                    }
                }
            }
            return children.mapValues { (directory, names) ->
                // Directories first, then common asset formats, then the rest:
                // consumers probing children in order hit likely files early.
                names.sortedWith(
                    compareBy(
                        { name: String ->
                            val child = if (directory.isEmpty()) {
                                name.lowercase(Locale.ROOT)
                            } else {
                                "$directory/${name.lowercase(Locale.ROOT)}"
                            }
                            if (child in directories) 0 else 1
                        },
                        { name: String ->
                            EXTENSION_PRIORITY[extensionOf(name.lowercase(Locale.ROOT))]
                                ?: Int.MAX_VALUE
                        },
                        { name: String -> name.lowercase(Locale.ROOT) },
                    ),
                )
            }
        }

        private fun extensionOf(foldedPath: String): String {
            val name = foldedPath.substringAfterLast('/')
            val dot = name.lastIndexOf('.')
            return if (dot <= 0) "" else name.substring(dot + 1)
        }
    }
}
