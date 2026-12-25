package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.api.GameSaveStore
import io.github.gdlbo.makerplay.vfs.ByteRange
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import io.github.gdlbo.makerplay.vfs.GamePath
import io.github.gdlbo.makerplay.vfs.VfsOpenResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.Locale

sealed interface OverlayAsset {
    data object Missing : OverlayAsset
    data object Deleted : OverlayAsset
    data class Metadata(val length: Long, val lastModifiedMillis: Long) : OverlayAsset
    data class Present(val bytes: ByteArray, val lastModifiedMillis: Long) : OverlayAsset {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Present

            if (lastModifiedMillis != other.lastModifiedMillis) return false
            if (!bytes.contentEquals(other.bytes)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = lastModifiedMillis.hashCode()
            result = 31 * result + bytes.contentHashCode()
            return result
        }
    }
}

internal class NodeFileProtocol(
    private val gameFileSystem: GameFileSystem,
    dataRoot: File,
    private val gameId: String? = null,
    private val saveStore: GameSaveStore? = null,
    private val fileSystemSandboxEnabled: Boolean = true,
) {
    internal fun overlayAsset(rawPath: String): OverlayAsset = overlayAsset(rawPath, metadataOnly = false)

    internal fun overlayMetadata(rawPath: String): OverlayAsset = overlayAsset(rawPath, metadataOnly = true)

    private fun overlayAsset(rawPath: String, metadataOnly: Boolean): OverlayAsset = synchronized(lock) {
        when (val path = virtualPath(rawPath)) {
            is VirtualPath.Game -> when {
                isGameDeleted(path) -> OverlayAsset.Deleted
                else -> gameOverlayFile(path, allowRoot = false).let { file ->
                    val attributes = file.attributesOrNull()
                    if (attributes != null && attributes.isRegularFile) {
                        val modified = attributes.lastModifiedTime().toMillis()
                        if (metadataOnly) OverlayAsset.Metadata(attributes.size(), modified)
                        else OverlayAsset.Present(file.readBytes(), modified)
                    } else {
                        OverlayAsset.Missing
                    }
                }
            }
            else -> OverlayAsset.Missing
        }
    }

    private val requestedDataRoot = dataRoot.absoluteFile
    private val dataRoot: File
    private val gameOverlayPath: File
    private val gameDeletedPath: File
    private val gameOverlayRoot: File
    private val gameDeletedRoot: File
    private val contentRootAlias: String?
    private val lock = Any()

    // Parent directories already verified link-free, by root-relative path,
    // mirroring GameFileIndex.verifiedDirectories: a directory swapped for a
    // link after its first verification is not rechecked, but the final path
    // component and the root itself are checked on every call. All protocol
    // entry points hold [lock] while touching these, so plain maps suffice.
    private val verifiedDataDirectories = HashMap<String, File>()
    private val verifiedOverlayDirectories = HashMap<String, File>()
    private val verifiedDeletedDirectories = HashMap<String, File>()

    // Deletion markers loaded once from disk, then maintained by this
    // instance (the sole writer of the reserved deletion index during a
    // session), so the common no-deletion case costs no stat per segment.
    private var deletedMarkers: MutableSet<String>? = null

    init {
        require((gameId == null) == (saveStore == null)) {
            "Game ID and save store must be provided together"
        }
        require(requestedDataRoot.mkdirs() || requestedDataRoot.isDirectory) {
            "Unable to create the Node compatibility data directory"
        }
        require(!Files.isSymbolicLink(requestedDataRoot.toPath())) {
            "Node compatibility data directory must not be a symbolic link"
        }
        this.dataRoot = requestedDataRoot.canonicalFile
        gameOverlayPath = File(this.dataRoot, GAME_OVERLAY_DIRECTORY).absoluteFile
        gameDeletedPath = File(this.dataRoot, GAME_DELETED_DIRECTORY).absoluteFile
        gameOverlayRoot = gameOverlayPath.canonicalFile
        gameDeletedRoot = gameDeletedPath.canonicalFile
        val logs = File(this.dataRoot, "logs")
        require(!Files.isSymbolicLink(logs.toPath())) { "Log directory must not be a symbolic link" }
        require(logs.mkdirs() || logs.isDirectory) { "Unable to create the log directory" }
        listOf("tmp", "cache").forEach { name ->
            val directory = File(this.dataRoot, name)
            require(!Files.isSymbolicLink(directory.toPath())) {
                "$name directory must not be a symbolic link"
            }
            require(directory.mkdirs() || directory.isDirectory) { "Unable to create $name directory" }
        }
        require(!Files.isSymbolicLink(gameOverlayPath.toPath())) {
            "Writable game overlay must not be a symbolic link"
        }
        require(gameOverlayPath.mkdirs() || gameOverlayPath.isDirectory) {
            "Unable to create the writable game overlay"
        }
        require(gameOverlayPath.canonicalFile == gameOverlayRoot) {
            "Writable game overlay changed during setup"
        }
        require(gameOverlayRoot.toPath().startsWith(this.dataRoot.toPath())) {
            "Writable game overlay escapes the data root"
        }
        require(!Files.isSymbolicLink(gameDeletedPath.toPath())) {
            "Game deletion index must not be a symbolic link"
        }
        require(gameDeletedPath.mkdirs() || gameDeletedPath.isDirectory) {
            "Unable to create the game deletion index"
        }
        require(gameDeletedPath.canonicalFile == gameDeletedRoot) {
            "Game deletion index changed during setup"
        }
        require(gameDeletedRoot.toPath().startsWith(this.dataRoot.toPath())) {
            "Game deletion index escapes the data root"
        }
        // NW.js resolves relative paths against the package root, so games whose content lives in
        // `www/` keep addressing it as `www/...` (their `process.cwd()` is the package root).
        // A real `www` folder inside the mounted root always wins over this alias.
        contentRootAlias = if (
            gameFileSystem.list(WWW_DIRECTORY) == null &&
            !File(gameOverlayRoot, WWW_DIRECTORY).isDirectory
        ) {
            WWW_DIRECTORY
        } else {
            null
        }
        cleanupManagedGarbage()
    }

    /**
     * If this is a game-file read that can be served by non-blocking native IO,
     * start the async read and invoke [onResult] later. Returns true when accepted.
     */
    fun handleReadAsyncIfPossible(message: String, onResult: (String) -> Unit): Boolean {
        if (!io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.isAvailable()) {
            return false
        }
        // Scanned, not DOM-parsed: this probe also runs for multi-megabyte
        // writes, which it only has to decline.
        val request = scanBridgeRequest(message, PAYLOAD_KEYS) ?: runCatching {
            JsonObjectBridgeRequest(Json.parseToJsonElement(message).jsonObject)
        }.getOrNull() ?: return false
        val requestId = request.primitiveContentOrNull("id") ?: return false
        if (request.primitiveContentOrNull("op") != "read") return false
        val rawPath = request.primitiveContentOrNull("path") ?: return false
        val absolute = nativeReadTarget(rawPath) ?: return false
        io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.nativeReadFileAsync(
            absolute,
            object : io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.BytesCallback {
                override fun onSuccess(bytes: ByteArray) {
                    val response = try {
                        require(bytes.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
                        success(
                            requestId,
                            JsonPrimitive(Base64.getEncoder().encodeToString(bytes)),
                        )
                    } catch (error: Throwable) {
                        failure(requestId, error.message ?: "native read failed")
                    }
                    onResult(response)
                }

                override fun onError(message: String) {
                    onResult(failure(requestId, message))
                }
            },
        )
        return true
    }

    /** Absolute path of a plain game file eligible for non-blocking native reads, if any. */
    private fun nativeReadTarget(rawPath: String): String? = synchronized(lock) {
        val path = runCatching { virtualPath(rawPath) }.getOrNull() ?: return@synchronized null
        if (path !is VirtualPath.Game) return@synchronized null
        if (isGameDeleted(path)) return@synchronized null
        if (gameOverlayFile(path, allowRoot = false).exists()) return@synchronized null
        gameFileSystem.absoluteFile(path.path)?.absolutePath
    }

    /**
     * Raw-text synchronous bridge surface: the file content crosses as a
     * plain string framed by [RawBridgeSentinel], with no JSON envelope and
     * no Base64. UTF-8 decoding replaces malformed sequences, matching
     * Node's readFileSync(path, "utf8").
     */
    fun readText(rawPath: String): String = try {
        val bytes = synchronized(lock) { read(rawPath) }
        RawBridgeSentinel.ok(String(bytes, Charsets.UTF_8))
    } catch (error: ProtocolFailure) {
        RawBridgeSentinel.error(error.reason)
    } catch (_: Exception) {
        RawBridgeSentinel.error("invalid")
    }

    fun writeText(rawPath: String, text: String, append: Boolean): String = try {
        // UTF-8 bytes are never fewer than the char count, so this bounds
        // the encode allocation before the payload limit check in write().
        require(text.length <= MAX_PAYLOAD_BYTES) { "File is too large" }
        // Unpaired surrogates become U+FFFD, as in Node's Buffer.from(text);
        // String.toByteArray would substitute '?' instead.
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
            .replaceWith(byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte()))
        val buffer = encoder.encode(java.nio.CharBuffer.wrap(text))
        val payload = ByteArray(buffer.remaining()).also(buffer::get)
        synchronized(lock) { write(rawPath, payload, append) }
        RawBridgeSentinel.ok()
    } catch (error: ProtocolFailure) {
        RawBridgeSentinel.error(error.reason)
    } catch (_: Exception) {
        RawBridgeSentinel.error("invalid")
    }

    /** 1 when the path exists, 0 when it does not, -1 when the check itself failed. */
    fun existsPath(rawPath: String): Int = try {
        if (synchronized(lock) { exists(rawPath) }) 1 else 0
    } catch (_: Exception) {
        -1
    }

    /**
     * Binary asynchronous bridge surface (WebMessage ArrayBuffer): a frame
     * is a one-line JSON header, a '\n' byte, then the raw payload bytes.
     * Only operations with a byte payload in or out use it; everything else
     * stays on the string protocol. The response frame mirrors the shape,
     * with the payload present for read/readRange/hash/zlib.
     */
    fun handleBinary(message: ByteArray): ByteArray {
        var requestId = INVALID_ID
        return try {
            val frame = BinaryBridgeFrame.parse(message, MAX_PAYLOAD_BYTES)
            requestId = frame.id
            val payload = when (frame.op) {
                "read" -> synchronized(lock) { read((frame.stringOrNull("path") ?: "")) }
                "readRange" -> synchronized(lock) {
                    readRange((frame.stringOrNull("path") ?: ""), frame.int("position"), frame.int("size"))
                }

                "write" -> {
                    synchronized(lock) { write((frame.stringOrNull("path") ?: ""), frame.payload, append = false) }
                    byteArrayOf()
                }

                "append" -> {
                    synchronized(lock) { write((frame.stringOrNull("path") ?: ""), frame.payload, append = true) }
                    byteArrayOf()
                }

                "writeRange" -> {
                    synchronized(lock) {
                        writeRange(
                            (frame.stringOrNull("path") ?: ""),
                            position = frame.int("position"),
                            payload = frame.payload,
                            append = frame.boolean("append"),
                        )
                    }
                    byteArrayOf()
                }

                // Pure transforms over the payload; no filesystem state, so
                // they stay off the protocol lock like the read fast path.
                "hash" -> NodeHashSupport.digest(frame.string("algo"), frame.payload)
                "zlib" -> NodeZlibSupport.transform(
                    format = frame.string("format"),
                    level = frame.intOr("level", -1),
                    payload = frame.payload,
                )

                else -> throw ProtocolFailure("unsupported")
            }
            BinaryBridgeFrame.build(requestId, ok = true, payload = payload)
        } catch (error: ProtocolFailure) {
            BinaryBridgeFrame.build(requestId, ok = false, error = error.reason)
        } catch (_: Exception) {
            BinaryBridgeFrame.build(requestId, ok = false, error = "invalid")
        }
    }

    /**
     * Binary counterpart of [handleReadAsyncIfPossible]: plain game-file
     * reads keep the non-blocking native IO path and reply with a binary
     * frame instead of a Base64 JSON response.
     */
    fun handleBinaryReadAsyncIfPossible(message: ByteArray, onResult: (ByteArray) -> Unit): Boolean {
        if (!io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.isAvailable()) {
            return false
        }
        val frame = runCatching { BinaryBridgeFrame.parse(message, MAX_PAYLOAD_BYTES) }.getOrNull() ?: return false
        if (frame.op != "read") return false
        val absolute = nativeReadTarget((frame.stringOrNull("path") ?: "")) ?: return false
        io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.nativeReadFileAsync(
            absolute,
            object : io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.BytesCallback {
                override fun onSuccess(bytes: ByteArray) {
                    val response = try {
                        require(bytes.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
                        BinaryBridgeFrame.build(frame.id, ok = true, payload = bytes)
                    } catch (_: Throwable) {
                        BinaryBridgeFrame.build(frame.id, ok = false, error = "invalid")
                    }
                    onResult(response)
                }

                override fun onError(message: String) {
                    onResult(BinaryBridgeFrame.build(frame.id, ok = false, error = "missing"))
                }
            },
        )
        return true
    }

    fun busyBinary(message: ByteArray): ByteArray =
        BinaryBridgeFrame.busy(message, MAX_PAYLOAD_BYTES)

    internal fun isConcurrentSafeBinaryRequest(message: ByteArray): Boolean {
        val frame = runCatching { BinaryBridgeFrame.parse(message, MAX_PAYLOAD_BYTES) }.getOrNull()
            ?: return false
        return frame.op in CONCURRENT_SAFE_OPS
    }

    fun handle(message: String): String {
        // One scan (or, for messages the scanner declines, one DOM parse)
        // feeds both the read fast path and the locked dispatch; the
        // payload string is never tree-parsed on the scanned path.
        if (message.length <= MAX_MESSAGE_CHARS) {
            scanBridgeRequest(message, PAYLOAD_KEYS)?.let { request ->
                return handleRequest(request)
            }
            val request = runCatching {
                JsonObjectBridgeRequest(Json.parseToJsonElement(message).jsonObject)
            }.getOrNull()
            if (request != null) {
                return handleRequest(request)
            }
        }
        return synchronized(lock) { handleLocked(message) }
    }

    /**
     * Whether [message] is a read-only operation that may run concurrently
     * with other read-only operations in the async queue. Anything the
     * scanner declines (or a mutation) stays exclusive, so ordering between
     * a write and every other operation is preserved.
     */
    internal fun isConcurrentSafeRequest(message: String): Boolean {
        if (message.length > MAX_MESSAGE_CHARS) return false
        val request = scanBridgeRequest(message, PAYLOAD_KEYS) ?: return false
        return request.stringOrNull("op") in CONCURRENT_SAFE_OPS
    }

    private fun handleRequest(request: BridgeRequestFields): String {
        runCatching { readOperation(request) }.getOrNull()?.let { operation ->
            return handleReadOperation(operation)
        }
        val requestId = request.stringOrNull("id")?.takeIf(ID::matches)
        if (requestId != null && request.intOrNull("v") == VERSION) {
            try {
                // Pure CPU work (hash/zlib) and Base64 payload decoding run
                // outside the lock; only the filesystem mutation is locked.
                when (request.stringOrNull("op")) {
                    "hash" -> return success(
                        requestId,
                        JsonPrimitive(
                            Base64.getEncoder().encodeToString(
                                NodeHashSupport.digest(request.string("algo"), request.payload()),
                            ),
                        ),
                    )

                    "hmac" -> return success(
                        requestId,
                        JsonPrimitive(
                            Base64.getEncoder().encodeToString(
                                NodeHashSupport.hmac(
                                    request.string("algo"),
                                    request.base64("key"),
                                    request.payload(),
                                ),
                            ),
                        ),
                    )

                    "zlib" -> return success(
                        requestId,
                        JsonPrimitive(
                            Base64.getEncoder().encodeToString(
                                NodeZlibSupport.transform(
                                    format = request.string("format"),
                                    level = request.intOr("level", -1),
                                    payload = request.payload(),
                                ),
                            ),
                        ),
                    )

                    "write", "append", "writeRange" -> {
                        val payload = request.payload()
                        return synchronized(lock) { handleLocked(request, payload) }
                    }
                }
            } catch (error: ProtocolFailure) {
                return failure(requestId, error.reason)
            } catch (_: Exception) {
                return failure(requestId, "invalid")
            }
        }
        return synchronized(lock) { handleLocked(request, preparedPayload = null) }
    }

    /**
     * Read snapshots need the lock while resolving overlays and opening their backing file, but
     * Base64 and JSON response construction are pure CPU work and must not delay a pending write.
     */
    private fun handleReadOperation(operation: ReadOperation): String = try {
        val payload = synchronized(lock) {
            when (operation) {
                is ReadOperation.File -> read(operation.path)
                is ReadOperation.Range -> readRange(operation.path, operation.position, operation.size)
            }
        }
        success(operation.id, JsonPrimitive(Base64.getEncoder().encodeToString(payload)))
    } catch (error: ProtocolFailure) {
        failure(operation.id, error.reason)
    } catch (_: Exception) {
        failure(operation.id, "invalid")
    }

    private fun readOperation(request: BridgeRequestFields): ReadOperation? {
        val requestId = request.stringOrNull("id") ?: return null
        if (!ID.matches(requestId) || request.intOrNull("v") != VERSION) return null
        return when (request.stringOrNull("op")) {
            "read" -> request.stringOrNull("path")?.let { ReadOperation.File(requestId, it) }
            "readRange" -> {
                val path = request.stringOrNull("path") ?: return null
                val position = request.intOrNull("position") ?: return null
                val size = request.intOrNull("size") ?: return null
                ReadOperation.Range(requestId, path, position, size)
            }

            else -> null
        }
    }

    /**
     * Entry for messages that were neither scanned nor DOM-parsed by
     * [handle]: oversized (rejected before any parse) or unparseable.
     */
    private fun handleLocked(message: String): String = try {
        require(message.length <= MAX_MESSAGE_CHARS) { "Message is too large" }
        handleLocked(
            JsonObjectBridgeRequest(Json.parseToJsonElement(message).jsonObject),
            preparedPayload = null,
        )
    } catch (_: Exception) {
        failure(INVALID_ID, "invalid")
    }

    private fun handleLocked(request: BridgeRequestFields, preparedPayload: ByteArray?): String {
        var requestId = INVALID_ID
        return try {
            requestId = request.string("id")
            require(ID.matches(requestId)) { "Invalid request ID" }
            require(request.int("v") == VERSION) { "Unsupported protocol version" }
            when (request.string("op")) {
                "exists" -> success(requestId, JsonPrimitive(exists(request.string("path"))))
                "read" -> success(
                    requestId,
                    JsonPrimitive(Base64.getEncoder().encodeToString(read(request.string("path")))),
                )

                "write" -> {
                    write(request.string("path"), preparedPayload ?: request.payload(), append = false)
                    success(requestId)
                }

                "append" -> {
                    write(request.string("path"), preparedPayload ?: request.payload(), append = true)
                    success(requestId)
                }

                "unlink" -> {
                    unlink(request.string("path"))
                    success(requestId)
                }

                "mkdir" -> {
                    val directory = writableFile(request.string("path"), allowRoot = true)
                    if (!directory.isDirectory && directory.exists()) {
                        throw ProtocolFailure("exists")
                    }
                    require(directory.mkdirs() || directory.isDirectory) { "Unable to create directory" }
                    success(requestId)
                }

                "rename" -> {
                    rename(request.string("path"), request.string("target"))
                    success(requestId)
                }

                "rmdir" -> {
                    val path = request.string("path")
                    val value = stat(path)
                    if (value.getValue("directory").jsonPrimitive.booleanOrNull != true) {
                        notDirectory()
                    }
                    remove(path, recursive = false, force = false)
                    success(requestId)
                }

                "readdir" -> {
                    val entries = list(request.string("path"))
                    success(
                        requestId,
                        buildJsonArray {
                            entries.forEach { add(JsonPrimitive(it)) }
                        },
                    )
                }

                "readdirStat" -> success(requestId, readdirStat(request.string("path")))

                "copy" -> {
                    copyFile(request.string("path"), request.string("target"))
                    success(requestId)
                }

                "truncate" -> {
                    truncate(request.string("path"), request.int("size"))
                    success(requestId)
                }

                "readRange" -> {
                    val payload = readRange(
                        request.string("path"),
                        position = request.int("position"),
                        size = request.int("size"),
                    )
                    success(requestId, JsonPrimitive(Base64.getEncoder().encodeToString(payload)))
                }

                "writeRange" -> {
                    val written = writeRange(
                        request.string("path"),
                        position = request.int("position"),
                        payload = preparedPayload ?: request.payload(),
                        append = request.boolean("append", false),
                    )
                    success(requestId, JsonPrimitive(written))
                }

                "rm" -> {
                    remove(
                        request.string("path"),
                        recursive = request.boolean("recursive", false),
                        force = request.boolean("force", false),
                    )
                    success(requestId)
                }

                "stat" -> success(requestId, stat(request.string("path")))

                // Synchronous Crypto/zlib support: the browser only offers async SubtleCrypto, but
                // games hash and (de)compress synchronously. Both run on the platform providers,
                // so no extra native payload is required.
                "hash" -> success(
                    requestId,
                    JsonPrimitive(
                        Base64.getEncoder()
                            .encodeToString(NodeHashSupport.digest(request.string("algo"), request.payload())),
                    ),
                )

                "hmac" -> success(
                    requestId,
                    JsonPrimitive(
                        Base64.getEncoder().encodeToString(
                            NodeHashSupport.hmac(
                                request.string("algo"),
                                request.base64("key"),
                                request.payload(),
                            ),
                        ),
                    ),
                )

                "zlib" -> success(
                    requestId,
                    JsonPrimitive(
                        Base64.getEncoder().encodeToString(
                            NodeZlibSupport.transform(
                                format = request.string("format"),
                                level = request.intOr("level", -1),
                                payload = request.payload(),
                            ),
                        ),
                    ),
                )

                else -> failure(requestId, "unsupported")
            }
        } catch (error: ProtocolFailure) {
            failure(requestId, error.reason)
        } catch (_: Exception) {
            failure(requestId, "invalid")
        }
    }

    fun busy(message: String): String {
        if (message.length > MAX_MESSAGE_CHARS) return failure(INVALID_ID, "busy")
        val request = scanBridgeRequest(message, PAYLOAD_KEYS) ?: runCatching {
            JsonObjectBridgeRequest(Json.parseToJsonElement(message).jsonObject)
        }.getOrNull()
        val id = request?.let {
            runCatching { it.string("id").takeIf(ID::matches) }.getOrNull()
        } ?: INVALID_ID
        return failure(id, "busy")
    }

    private fun exists(rawPath: String): Boolean = when (val path = virtualPath(rawPath)) {
        VirtualPath.GameRoot -> true
        is VirtualPath.Game -> when {
            gameOverlayFile(path, allowRoot = false).exists() -> true
            nativeSaveKey(path)?.let(::nativeSaveExists) == true -> true
            else -> !isGameDeleted(path) &&
                    (gameFileSystem.resolve(path.path) != null || gameFileSystem.list(path.path) != null)
        }

        VirtualPath.DataRoot -> dataRoot.isDirectory
        is VirtualPath.Data -> runCatching {
            writableFile(
                path,
                allowRoot = false
            ).exists()
        }.getOrDefault(false)
    }

    private fun list(rawPath: String): List<String> = when (val path = virtualPath(rawPath)) {
        VirtualPath.GameRoot -> mergedEntries(
            gameFileSystem.list(""),
            gameOverlayRoot,
            deletedEntries(VirtualPath.Game("")),
        )

        is VirtualPath.Game -> {
            val overlay = gameOverlayFile(path, allowRoot = false)
            if (overlay.exists() && (!overlay.isDirectory || Files.isSymbolicLink(overlay.toPath()))) {
                notDirectory()
            }
            val indexed = gameFileSystem.list(path.path)
            val entries = mergedEntries(
                indexed.orEmpty() + nativeSaveEntries(path),
                overlay.takeIf(File::isDirectory),
                deletedEntries(path),
            )
            when {
                overlay.isDirectory || entries.isNotEmpty() -> entries
                indexed != null && !isGameDeleted(path) -> entries
                isGameDeleted(path) -> missing()
                gameFileSystem.resolve(path.path) != null -> notDirectory()
                else -> missing()
            }
        }

        VirtualPath.DataRoot -> dataRoot.entries().filterNot(::isReservedDataEntry)
        is VirtualPath.Data -> {
            val directory = writableFile(path, allowRoot = true)
            if (!directory.exists()) missing()
            directory.entries()
        }
    }

    private fun File.entries(): List<String> {
        if (!isDirectory || Files.isSymbolicLink(toPath())) notDirectory()
        return listFiles().orEmpty().map(File::getName).sorted()
    }

    private fun mergedEntries(
        gameEntries: List<String>?,
        overlay: File?,
        deleted: Set<String> = emptySet(),
    ): List<String> = (gameEntries.orEmpty() + overlay?.entries().orEmpty())
        .distinct()
        .filterNot(deleted::contains)
        .sorted()

    private fun copyFile(rawSource: String, rawTarget: String) {
        val source = virtualPath(rawSource)
        val target = virtualPath(rawTarget)
        if (source is VirtualPath.Data && target is VirtualPath.Data) {
            val from = writableFile(rawSource, allowRoot = false)
            val to = writableFile(rawTarget, allowRoot = false)
            if (!from.exists()) missing()
            if (from.isDirectory) isDirectory()
            if (!from.isFile || Files.isSymbolicLink(from.toPath())) missing()
            require(from.length() <= MAX_PAYLOAD_BYTES) { "File is too large" }
            to.parentFile?.let { parent ->
                require(parent.mkdirs() || parent.isDirectory) { "Unable to create target directory" }
            }
            require(!Files.isSymbolicLink(to.toPath())) { "Symbolic links are not allowed" }
            FileInputStream(from).use { input ->
                FileOutputStream(to).use { output -> input.copyTo(output, 64 * 1024) }
            }
            return
        }
        write(rawTarget, read(rawSource), append = false)
    }

    private fun read(rawPath: String): ByteArray = when (val path = virtualPath(rawPath)) {
        VirtualPath.GameRoot, VirtualPath.DataRoot -> isDirectory()
        is VirtualPath.Game -> {
            nativeSaveKey(path)?.let { key ->
                nativeSaveRead(key)?.let { return it }
            }
            val overlay = gameOverlayFile(path, allowRoot = false)
            if (overlay.exists()) {
                if (overlay.isDirectory) isDirectory()
                if (!overlay.isFile || Files.isSymbolicLink(overlay.toPath())) missing()
                require(overlay.length() <= MAX_PAYLOAD_BYTES) { "File is too large" }
                overlay.readBytes()
            } else {
                if (isGameDeleted(path)) missing()
                nativeGameBytes(path.path)?.let { return it }
                if (gameFileSystem.resolve(path.path) == null && gameFileSystem.list(path.path) != null) {
                    isDirectory()
                }
                when (val opened = gameFileSystem.open(path.path)) {
                    is VfsOpenResult.Found -> opened.stream.use { stream ->
                        require(opened.contentLength <= MAX_PAYLOAD_BYTES) { "File is too large" }
                        stream.readBytes()
                    }

                    else -> missing()
                }
            }
        }

        is VirtualPath.Data -> {
            val file = writableFile(path, allowRoot = false)
            if (!file.exists()) missing()
            if (file.isDirectory) isDirectory()
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) missing()
            require(file.length() <= MAX_PAYLOAD_BYTES) { "File is too large" }
            file.readBytes()
        }
    }

    private fun nativeGameBytes(logicalPath: String): ByteArray? {
        if (!io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.isAvailable()) return null
        val file = gameFileSystem.absoluteFile(logicalPath) ?: return null
        val bytes = runCatching {
            io.github.gdlbo.makerplay.runtime.webview.nativebridge.RpgmNative.nativeReadFile(file.absolutePath)
        }.getOrNull() ?: return null
        require(bytes.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
        return bytes
    }

    private fun missing(): Nothing = throw ProtocolFailure("missing")

    private fun notDirectory(): Nothing = throw ProtocolFailure("notdir")

    private fun isDirectory(): Nothing = throw ProtocolFailure("isdir")

    private fun notEmpty(): Nothing = throw ProtocolFailure("notempty")

    private fun write(rawPath: String, payload: ByteArray, append: Boolean) {
        require(payload.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
        val virtualPath = virtualPath(rawPath)
        if (virtualPath is VirtualPath.Game) {
            nativeSaveKey(virtualPath)?.let { key ->
                val output =
                    if (append) (nativeSaveRead(key) ?: byteArrayOf()) + payload else payload
                require(output.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
                nativeSaveStore().write(nativeGameId(), key, output)
                val overlay = gameOverlayFile(virtualPath, allowRoot = false)
                if (overlay.exists()) {
                    require(overlay.isFile && !Files.isSymbolicLink(overlay.toPath())) { "Not a file" }
                    check(overlay.delete()) { "Unable to remove legacy save overlay" }
                }
                clearGameDeleted(virtualPath)
                return
            }
        }
        val file = writableFile(rawPath, allowRoot = false)
        file.parentFile?.let { parent ->
            require(parent.mkdirs() || parent.isDirectory) { "Unable to create parent directory" }
            require(!Files.isSymbolicLink(parent.toPath())) { "Symbolic links are not allowed" }
        }
        if (file.exists() && file.isDirectory) isDirectory()
        require(!file.exists() || file.isFile && !Files.isSymbolicLink(file.toPath())) { "Not a file" }
        if (append && !file.exists() && virtualPath is VirtualPath.Game && !isGameDeleted(
                virtualPath
            )
        ) {
            when (val opened = gameFileSystem.open(virtualPath.path)) {
                is VfsOpenResult.Found -> opened.stream.use { stream ->
                    require(opened.contentLength <= MAX_PAYLOAD_BYTES) { "File is too large" }
                    FileOutputStream(file).use { output -> stream.copyTo(output) }
                }

                else -> Unit
            }
        }
        if (virtualPath is VirtualPath.Game) clearGameDeleted(virtualPath)
        val finalSize = if (append) file.length() + payload.size else payload.size.toLong()
        require(finalSize <= MAX_PAYLOAD_BYTES) { "File is too large" }
        if (append) {
            FileOutputStream(file, true).use { it.write(payload) }
        } else {
            val temporary = File.createTempFile(".makerplay-", ".tmp", file.parentFile)
            try {
                FileOutputStream(temporary).use { it.write(payload) }
                try {
                    Files.move(
                        temporary.toPath(),
                        file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        temporary.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                Files.deleteIfExists(temporary.toPath())
            }
        }
    }

    private fun truncate(rawPath: String, size: Int) {
        require(size in 0..MAX_PAYLOAD_BYTES) { "Invalid file size" }
        val path = virtualPath(rawPath)
        if (path is VirtualPath.Game && nativeSaveKey(path) != null) {
            val payload = read(rawPath)
            write(rawPath, payload.copyOf(size), append = false)
            return
        }
        val file = writableFile(rawPath, allowRoot = false)
        if (!file.exists() && path is VirtualPath.Game && !isGameDeleted(path)) {
            val payload = read(rawPath)
            write(rawPath, payload, append = false)
        }
        if (!file.exists() || Files.isSymbolicLink(file.toPath())) missing()
        if (file.isDirectory) isDirectory()
        RandomAccessFile(file, "rw").use { it.setLength(size.toLong()) }
    }

    private fun readRange(rawPath: String, position: Int, size: Int): ByteArray {
        require(position >= 0 && size in 0..MAX_PAYLOAD_BYTES) {
            "Invalid read range"
        }
        return when (val path = virtualPath(rawPath)) {
            VirtualPath.GameRoot, VirtualPath.DataRoot -> isDirectory()
            is VirtualPath.Game -> readGameRange(path, position, size)
            is VirtualPath.Data -> readWritableRange(writableFile(path, allowRoot = false), position, size)
        }
    }

    private fun readGameRange(path: VirtualPath.Game, position: Int, size: Int): ByteArray {
        nativeSaveKey(path)?.let { key ->
            nativeSaveRead(key)?.let { return rangeOf(it, position, size) }
        }
        val overlay = gameOverlayFile(path, allowRoot = false)
        if (overlay.exists()) return readWritableRange(overlay, position, size)
        if (isGameDeleted(path)) missing()
        if (gameFileSystem.resolve(path.path) == null && gameFileSystem.list(path.path) != null) {
            isDirectory()
        }
        val end = position.toLong() + maxOf(size - 1, 0)
        return when (val opened = gameFileSystem.open(path.path, ByteRange(position.toLong(), end))) {
            is VfsOpenResult.Found -> opened.stream.use { stream ->
                if (size == 0) return@use byteArrayOf()
                require(opened.contentLength <= size.toLong()) { "Invalid read range" }
                stream.readBytes()
            }

            is VfsOpenResult.RangeNotSatisfiable -> byteArrayOf()
            else -> missing()
        }
    }

    private fun readWritableRange(file: File, position: Int, size: Int): ByteArray {
        if (!file.exists()) missing()
        if (file.isDirectory) isDirectory()
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) missing()
        RandomAccessFile(file, "r").use { input ->
            val available = input.length() - position.toLong()
            if (size == 0 || available <= 0L) return byteArrayOf()
            val count = minOf(available, size.toLong()).toInt()
            return ByteArray(count).also { payload ->
                input.seek(position.toLong())
                input.readFully(payload)
            }
        }
    }

    private fun rangeOf(payload: ByteArray, position: Int, size: Int): ByteArray {
        if (size == 0 || position >= payload.size) return byteArrayOf()
        return payload.copyOfRange(position, minOf(payload.size, position + size))
    }

    private fun writeRange(
        rawPath: String,
        position: Int,
        payload: ByteArray,
        append: Boolean
    ): Int {
        require(position in 0..MAX_PAYLOAD_BYTES) { "Invalid write position" }
        val path = virtualPath(rawPath)
        if (path is VirtualPath.Game && nativeSaveKey(path) != null) {
            val current = runCatching { read(rawPath) }.getOrDefault(byteArrayOf())
            val targetPosition = if (append) current.size else position
            require(targetPosition + payload.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
            val output = current.copyOf(maxOf(current.size, targetPosition + payload.size))
            payload.copyInto(output, targetPosition)
            write(rawPath, output, append = false)
            return payload.size
        }
        val file = writableFile(rawPath, allowRoot = false)
        file.parentFile?.let { parent ->
            require(parent.mkdirs() || parent.isDirectory) { "Unable to create parent directory" }
            require(!Files.isSymbolicLink(parent.toPath())) { "Symbolic links are not allowed" }
        }
        if (!file.exists() && path is VirtualPath.Game && !isGameDeleted(path)) {
            val immutable = gameFileSystem.resolve(path.path)
            if (immutable != null) write(rawPath, read(rawPath), append = false)
        }
        if (file.exists() && file.isDirectory) isDirectory()
        require(!file.exists() || file.isFile && !Files.isSymbolicLink(file.toPath())) { "Not a file" }
        if (path is VirtualPath.Game) clearGameDeleted(path)
        RandomAccessFile(file, "rw").use { output ->
            val targetPosition = if (append) output.length() else position.toLong()
            require(targetPosition + payload.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
            output.seek(targetPosition)
            output.write(payload)
        }
        return payload.size
    }

    private fun unlink(rawPath: String) {
        when (val path = virtualPath(rawPath)) {
            VirtualPath.GameRoot, VirtualPath.DataRoot -> isDirectory()
            is VirtualPath.Data -> {
                val file = writableFile(path, allowRoot = false)
                if (!file.exists() || Files.isSymbolicLink(file.toPath())) missing()
                if (file.isDirectory) isDirectory()
                check(file.delete()) { "Unable to delete file" }
            }

            is VirtualPath.Game -> {
                nativeSaveKey(path)?.let { key ->
                    val overlay = gameOverlayFile(path, allowRoot = false)
                    val existed = nativeSaveStore().delete(nativeGameId(), key) || overlay.isFile
                    if (!existed) missing()
                    if (overlay.exists()) {
                        require(overlay.isFile && !Files.isSymbolicLink(overlay.toPath())) { "Not a file" }
                        check(overlay.delete()) { "Unable to delete file" }
                    }
                    clearGameDeleted(path)
                    return
                }
                val overlay = gameOverlayFile(path, allowRoot = false)
                val immutableExists =
                    !isGameDeleted(path) && gameFileSystem.resolve(path.path) != null
                if (!overlay.isFile && !immutableExists) return
                if (overlay.exists()) {
                    require(overlay.isFile && !Files.isSymbolicLink(overlay.toPath())) { "Not a file" }
                    check(overlay.delete()) { "Unable to delete file" }
                }
                if (immutableExists) markGameDeleted(path)
            }
        }
    }

    private fun rename(rawPath: String, rawTarget: String) {
        val sourcePath = virtualPath(rawPath)
        val targetPath = virtualPath(rawTarget)
        if (
            sourcePath is VirtualPath.Game && nativeSaveKey(sourcePath) != null ||
            targetPath is VirtualPath.Game && nativeSaveKey(targetPath) != null
        ) {
            write(rawTarget, read(rawPath), append = false)
            unlink(rawPath)
            return
        }
        if (sourcePath is VirtualPath.Game && targetPath is VirtualPath.Game) {
            val sourceOverlay = gameOverlayFile(sourcePath, allowRoot = false)
            if (!sourceOverlay.exists() && !isGameDeleted(sourcePath) && gameFileSystem.resolve(
                    sourcePath.path
                ) != null
            ) {
                write(rawTarget, read(rawPath), append = false)
                unlink(rawPath)
                return
            }
        }
        val source = writableFile(rawPath, allowRoot = false)
        val target = writableFile(rawTarget, allowRoot = false)
        if (!source.exists()) missing()
        require(source.isFile && !Files.isSymbolicLink(source.toPath())) { "Not a file" }
        target.parentFile?.let { parent ->
            require(parent.mkdirs() || parent.isDirectory) { "Unable to create target directory" }
        }
        require(!Files.isSymbolicLink(target.toPath())) { "Symbolic links are not allowed" }
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        if (targetPath is VirtualPath.Game) clearGameDeleted(targetPath)
        if (sourcePath is VirtualPath.Game) clearGameDeleted(sourcePath)
    }

    private fun remove(rawPath: String, recursive: Boolean, force: Boolean) {
        val path = virtualPath(rawPath)
        if (path is VirtualPath.Game && nativeSaveKey(path) != null) {
            if (!exists(rawPath)) {
                if (!force) missing()
                return
            }
            unlink(rawPath)
            return
        }
        if (path is VirtualPath.Game) {
            if (!exists(rawPath)) {
                if (!force) missing()
                return
            }
            val value = stat(rawPath)
            val directory = value.getValue("directory").jsonPrimitive.booleanOrNull == true
            if (directory && !recursive && list(rawPath).isNotEmpty()) notEmpty()
            val overlay = gameOverlayFile(path, allowRoot = false)
            if (overlay.exists()) {
                val deleted = if (overlay.isDirectory) deleteTree(overlay) else overlay.delete()
                check(deleted && !overlay.exists()) { "Unable to remove overlay path" }
            }
            markGameDeleted(path)
            return
        }
        val file = writableFile(rawPath, allowRoot = false)
        if (!file.exists()) {
            if (!force) missing()
            return
        }
        require(!Files.isSymbolicLink(file.toPath())) { "Symbolic links are not allowed" }
        if (file.isDirectory) {
            if (!recursive && !file.listFiles().orEmpty().isEmpty()) notEmpty()
            val deleted = if (recursive) deleteTree(file) else file.delete()
            check(deleted && !file.exists()) { "Unable to remove directory" }
        } else {
            check(file.delete()) { "Unable to remove file" }
        }
    }

    private fun stat(rawPath: String): JsonObject = when (val path = virtualPath(rawPath)) {
        VirtualPath.GameRoot, VirtualPath.DataRoot -> statResult(
            isFile = false,
            isDirectory = true,
            size = 0,
            modifiedMillis = dataRoot.lastModified(),
        )

        is VirtualPath.Game -> {
            nativeSaveKey(path)?.let { key ->
                nativeSaveSize(key)?.let { size ->
                    return statResult(isFile = true, isDirectory = false, size = size)
                }
            }
            val overlay = gameOverlayFile(path, allowRoot = false)
            val overlayAttributes = overlay.attributesOrNull()
            if (overlayAttributes != null) {
                statResult(
                    overlayAttributes.isRegularFile,
                    overlayAttributes.isDirectory,
                    overlayAttributes.size(),
                    overlayAttributes.lastModifiedTime().toMillis(),
                )
            } else {
                if (isGameDeleted(path)) missing()
                val asset = gameFileSystem.resolve(path.path)
                when {
                    asset != null -> statResult(
                        isFile = true,
                        isDirectory = false,
                        size = asset.storedSize,
                        modifiedMillis = asset.lastModifiedMillis,
                    )

                    gameFileSystem.list(path.path) != null -> statResult(
                        isFile = false,
                        isDirectory = true,
                        size = 0,
                    )

                    else -> missing()
                }
            }
        }

        is VirtualPath.Data -> {
            val file = writableFile(path, allowRoot = false)
            val attributes = file.attributesOrNull() ?: missing()
            statResult(
                attributes.isRegularFile,
                attributes.isDirectory,
                attributes.size(),
                attributes.lastModifiedTime().toMillis(),
            )
        }
    }

    /**
     * [list] plus per-entry file/directory flags, resolving the parent once
     * instead of running a full [stat] (path parse, overlay/deleted walks,
     * native-save lookup) for every entry. Precedence matches [stat]:
     * native save, then overlay, then the indexed game files.
     */
    private fun readdirStat(rawPath: String): JsonArray {
        val entries = list(rawPath)
        val kinds = when (val path = virtualPath(rawPath)) {
            VirtualPath.GameRoot -> gameEntryKinds("", entries)
            is VirtualPath.Game -> gameEntryKinds(path.path, entries)
            VirtualPath.DataRoot -> dataEntryKinds(dataRoot, entries)
            is VirtualPath.Data -> dataEntryKinds(writableFile(path, allowRoot = true), entries)
        }
        return buildJsonArray {
            entries.forEach { name ->
                val (isFile, isDirectory) = kinds.getValue(name)
                add(buildJsonObject {
                    put("name", JsonPrimitive(name))
                    put("file", JsonPrimitive(isFile))
                    put("directory", JsonPrimitive(isDirectory))
                })
            }
        }
    }

    private fun gameEntryKinds(
        parentPath: String,
        entries: List<String>,
    ): Map<String, Pair<Boolean, Boolean>> {
        val overlayDirectory = if (parentPath.isEmpty()) {
            gameOverlayRoot
        } else {
            gameOverlayFile(VirtualPath.Game(parentPath), allowRoot = false)
        }
        val overlayChildren = overlayDirectory.listFiles().orEmpty().associateBy(File::getName)
        val nativeNames = if (parentPath == "save") {
            nativeSaveEntries(VirtualPath.Game(parentPath)).toSet()
        } else {
            emptySet()
        }
        return entries.associateWith { name ->
            when {
                name in nativeNames -> true to false
                else -> {
                    val overlayChild = overlayChildren[name]
                    if (overlayChild != null) {
                        require(!Files.isSymbolicLink(overlayChild.toPath())) {
                            "Symbolic links are not allowed"
                        }
                        overlayChild.isFile to overlayChild.isDirectory
                    } else {
                        val childPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
                        when {
                            gameFileSystem.resolve(childPath) != null -> true to false
                            gameFileSystem.list(childPath) != null -> false to true
                            else -> missing()
                        }
                    }
                }
            }
        }
    }

    private fun dataEntryKinds(
        directory: File,
        entries: List<String>,
    ): Map<String, Pair<Boolean, Boolean>> {
        val children = directory.listFiles().orEmpty().associateBy(File::getName)
        return entries.associateWith { name ->
            val child = children[name] ?: missing()
            require(!Files.isSymbolicLink(child.toPath())) { "Symbolic links are not allowed" }
            child.isFile to child.isDirectory
        }
    }

    private fun statResult(
        isFile: Boolean,
        isDirectory: Boolean,
        size: Long,
        modifiedMillis: Long = 0L,
    ) = buildJsonObject {
        put("file", JsonPrimitive(isFile))
        put("directory", JsonPrimitive(isDirectory))
        put("size", JsonPrimitive(size))
        put("mtimeMs", JsonPrimitive(modifiedMillis.coerceAtLeast(0L)))
    }

    private fun nativeSaveKey(path: VirtualPath.Game): String? {
        if (saveStore == null || gameId == null) return null
        val filename = path.path.removePrefix("save/")
        if (filename == path.path || '/' in filename || !SAVE_FILENAME.matches(filename)) return null
        val backup = filename.endsWith(ENGINE_BACKUP_SUFFIX, ignoreCase = true)
        val primaryName = if (backup) filename.dropLast(ENGINE_BACKUP_SUFFIX.length) else filename
        val key = when {
            primaryName.equals("config.rpgsave", ignoreCase = true) -> "config"
            primaryName.equals("global.rpgsave", ignoreCase = true) -> "global"
            FILE_SAVE.matches(primaryName) -> {
                val suffix = FILE_SAVE.matchEntire(primaryName)!!.groupValues[1]
                if (suffix.all(Char::isDigit)) "file$suffix" else "plugin-$suffix"
            }

            primaryName.endsWith(".rpgsave", ignoreCase = true) ->
                primaryName.dropLast(".rpgsave".length)

            else -> "node-$primaryName"
        }
        if (!SAVE_KEY.matches(key)) return null
        return if (backup) "$key-engine-backup" else key
    }

    private fun nativeSaveEntries(path: VirtualPath.Game): List<String> {
        if (path.path != "save" || saveStore == null || gameId == null) return emptyList()
        return saveStore.keys(gameId).mapNotNull(::nativeSaveFilename)
    }

    private fun nativeSaveFilename(key: String): String? {
        val backup = key.endsWith("-engine-backup")
        val primaryKey = if (backup) key.removeSuffix("-engine-backup") else key
        val filename = when {
            primaryKey == "config" -> "config.rpgsave"
            primaryKey == "global" -> "global.rpgsave"
            FILE_KEY.matches(primaryKey) -> "$primaryKey.rpgsave"
            primaryKey.startsWith("plugin-") -> "file${primaryKey.removePrefix("plugin-")}.rpgsave"
            primaryKey.startsWith("node-") -> primaryKey.removePrefix("node-")
            SAVE_KEY.matches(primaryKey) -> "$primaryKey.rpgsave"
            else -> return null
        }
        return if (backup) "$filename.bak" else filename
    }

    private fun nativeSaveRead(key: String): ByteArray? =
        nativeSaveStore().read(nativeGameId(), key)

    private fun nativeSaveExists(key: String): Boolean =
        nativeSaveStore().exists(nativeGameId(), key)

    private fun nativeSaveSize(key: String): Long? =
        nativeSaveStore().size(nativeGameId(), key)

    private fun nativeSaveStore(): GameSaveStore = checkNotNull(saveStore)

    private fun nativeGameId(): String = checkNotNull(gameId)

    private fun writableFile(rawPath: String, allowRoot: Boolean): File = when (
        val path = virtualPath(rawPath)
    ) {
        VirtualPath.DataRoot -> {
            require(allowRoot) { "The data root is not a file" }
            dataRoot
        }

        is VirtualPath.Data -> writableFile(path, allowRoot)
        is VirtualPath.Game -> gameOverlayFile(path, allowRoot)
        VirtualPath.GameRoot -> {
            require(allowRoot) { "The game root is not a file" }
            gameOverlayRoot
        }
    }

    private fun writableFile(path: VirtualPath.Data, allowRoot: Boolean): File {
        if (path.host) {
            check(!fileSystemSandboxEnabled) { "Host filesystem access is disabled" }
            return File(path.path).canonicalFile
        }
        require(!isReservedDataPath(path.path)) { "Path is reserved for runtime internals" }
        return confinedFile(
            dataRoot,
            path.path,
            allowRoot,
            verifiedDataDirectories,
            "The data root is not a file",
        )
    }

    private fun gameOverlayFile(path: VirtualPath.Game, allowRoot: Boolean): File =
        confinedFile(
            gameOverlayRoot,
            path.path,
            allowRoot,
            verifiedOverlayDirectories,
            "The game root is not a file",
        )

    private fun gameDeletedFile(path: VirtualPath.Game): File =
        confinedFile(
            gameDeletedRoot,
            path.path + DELETED_SUFFIX,
            allowRoot = false,
            verifiedDeletedDirectories,
            "The deletion index is not a file",
        )

    /**
     * Resolves a normalized root-relative path without canonicalizing it:
     * [GamePath] already rejects `..`/`.` segments, the root is canonical
     * from setup, and every existing component is verified not to be a
     * symbolic link, so the lexical candidate cannot escape [root]. Parent
     * directories are verified once and cached (see the cache fields); the
     * root and the final component are rechecked on every call.
     */
    private fun confinedFile(
        root: File,
        relativePath: String,
        allowRoot: Boolean,
        verifiedDirectories: MutableMap<String, File>,
        rootNotFileMessage: String,
    ): File {
        require(allowRoot || relativePath.isNotEmpty()) { rootNotFileMessage }
        requireNotSymbolicLink(root)
        if (relativePath.isEmpty()) return root
        val separator = relativePath.lastIndexOf('/')
        val parent = when {
            separator < 0 -> root
            else -> {
                val parentPath = relativePath.substring(0, separator)
                verifiedDirectories[parentPath]
                    ?: verifyParentDirectory(root, parentPath, verifiedDirectories)
            }
        }
        val candidate = File(parent, relativePath.substring(separator + 1))
        requireNotSymbolicLink(candidate)
        return candidate
    }

    private fun verifyParentDirectory(
        root: File,
        parentPath: String,
        verifiedDirectories: MutableMap<String, File>,
    ): File {
        var directory = root
        var cacheable = true
        for (segment in parentPath.split('/')) {
            directory = File(directory, segment)
            if (!cacheable) continue
            val attributes = directory.attributesOrNull()
            when {
                attributes == null -> cacheable = false
                attributes.isSymbolicLink ->
                    throw IllegalArgumentException("Symbolic links are not allowed")

                !attributes.isDirectory -> cacheable = false
            }
        }
        if (cacheable) {
            if (verifiedDirectories.size >= MAX_VERIFIED_DIRECTORIES) {
                verifiedDirectories.clear()
            }
            verifiedDirectories[parentPath] = directory
        }
        return directory
    }

    private fun requireNotSymbolicLink(file: File) {
        val attributes = file.attributesOrNull() ?: return
        require(!attributes.isSymbolicLink) { "Symbolic links are not allowed" }
    }

    private fun File.attributesOrNull(): BasicFileAttributes? = try {
        Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun isGameDeleted(path: VirtualPath.Game): Boolean {
        val markers = deletedMarkers()
        if (markers.isEmpty()) return false
        var candidate = path.path
        while (true) {
            if (candidate in markers) return true
            val separator = candidate.lastIndexOf('/')
            if (separator < 0) return false
            candidate = candidate.substring(0, separator)
        }
    }

    private fun markGameDeleted(path: VirtualPath.Game) {
        val markers = deletedMarkers()
        val marker = gameDeletedFile(path)
        marker.parentFile?.let { require(it.mkdirs() || it.isDirectory) { "Unable to update deletion index" } }
        require(!Files.isSymbolicLink(marker.toPath())) { "Symbolic links are not allowed" }
        if (!marker.exists()) check(marker.createNewFile()) { "Unable to update deletion index" }
        markers += path.path
    }

    private fun clearGameDeleted(path: VirtualPath.Game) {
        val markers = deletedMarkers()
        if (markers.isEmpty()) return
        var candidate = path.path
        while (true) {
            if (candidate in markers) {
                Files.deleteIfExists(gameDeletedFile(VirtualPath.Game(candidate)).toPath())
                markers -= candidate
            }
            val separator = candidate.lastIndexOf('/')
            if (separator < 0) return
            candidate = candidate.substring(0, separator)
        }
    }

    private fun deletedEntries(path: VirtualPath.Game): Set<String> {
        val markers = deletedMarkers()
        if (markers.isEmpty()) return emptySet()
        val prefix = if (path.path.isEmpty()) "" else path.path + "/"
        return markers.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
            .filter { it.isNotEmpty() && '/' !in it }
            .toSet()
    }

    private fun deletedMarkers(): MutableSet<String> =
        deletedMarkers ?: loadDeletedMarkers().also { deletedMarkers = it }

    private fun loadDeletedMarkers(): MutableSet<String> {
        val markers = HashSet<String>()
        if (!gameDeletedRoot.isDirectory) return markers
        val rootPath = gameDeletedRoot.toPath()
        // A failed scan leaves deletions unapplied rather than failing every
        // operation; markers written later in the session are still tracked.
        runCatching {
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attributes: BasicFileAttributes,
                    ): FileVisitResult {
                        val name = file.fileName.toString()
                        if (attributes.isRegularFile && !attributes.isSymbolicLink &&
                            name.endsWith(DELETED_SUFFIX)
                        ) {
                            val relative = rootPath.relativize(file).toString()
                                .replace(File.separatorChar, '/')
                            markers += relative.removeSuffix(DELETED_SUFFIX)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        error: java.io.IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        }
        return markers
    }

    private fun dataPath(rawPath: String): VirtualPath.Data {
        val path = GamePath.parse(rawPath).value
        require(!isReservedDataPath(path)) { "Path is reserved for runtime internals" }
        return VirtualPath.Data(path)
    }

    private fun isReservedDataPath(path: String): Boolean =
        isReservedDataEntry(path.substringBefore('/'))

    private fun isReservedDataEntry(name: String): Boolean =
        name.lowercase(Locale.ROOT) in RESERVED_DATA_ENTRIES

    private fun deleteTree(directory: File): Boolean {
        val root = directory.toPath()
        require(!Files.isSymbolicLink(root)) { "Symbolic links are not allowed" }
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: Path,
                    error: java.io.IOException?
                ): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
    }

    private fun virtualPath(rawPath: String): VirtualPath {
        require(rawPath.length <= MAX_PATH_CHARS && rawPath.none { it.code < 0x20 }) {
            "Invalid path"
        }
        val normalized = stripContentRootAlias(rawPath.replace('\\', '/').ifBlank { "/game" })
        return when {
            normalized == "/game" -> VirtualPath.GameRoot
            normalized.startsWith("/game/") -> VirtualPath.Game(
                GamePath.parse(normalized.removePrefix("/game/")).value,
            )

            normalized == "/data" -> VirtualPath.DataRoot
            normalized.startsWith("/data/") -> dataPath(normalized.removePrefix("/data/"))

            normalized == "/logs" -> VirtualPath.Data("logs")
            normalized.startsWith("/logs/") -> VirtualPath.Data(
                GamePath.parse("logs/" + normalized.removePrefix("/logs/")).value,
            )

            normalized.startsWith('/') || DRIVE_PATH.matches(normalized) -> {
                require(!fileSystemSandboxEnabled) { "Path is outside the virtual roots" }
                VirtualPath.Data(File(normalized).canonicalPath, host = true)
            }

            else -> VirtualPath.Game(GamePath.parse(normalized).value)
        }
    }

    /**
     * A game whose content lives in a `www/` directory is addressed by NW.js plugins through the
     * package root, because that is their `process.cwd()`. Exposing the mounted directory as an
     * alias prefix keeps paths such as `www/img/pictures` resolvable.
     */
    private fun stripContentRootAlias(normalized: String): String {
        val alias = contentRootAlias ?: return normalized
        val prefix = "/game/$alias"
        return when {
            normalized == prefix -> "/game"
            normalized.startsWith("$prefix/") -> "/game/" + normalized.removePrefix("$prefix/")
            else -> normalized
        }
    }

    private fun BridgeRequestFields.payload(): ByteArray = base64("data")

    private fun BridgeRequestFields.base64(name: String): ByteArray {
        val value = string(name)
        require(value.length <= MAX_BASE64_CHARS && value.length % 4 == 0) { "Invalid payload" }
        return Base64.getDecoder().decode(value).also {
            require(it.size <= MAX_PAYLOAD_BYTES) { "File is too large" }
        }
    }

    private fun success(id: String, data: JsonElement? = null): String = response(id, true, data)

    private fun failure(id: String, error: String): String = response(id, false, error = error)

    private fun response(
        id: String,
        ok: Boolean,
        data: JsonElement? = null,
        error: String? = null,
    ): String = buildJsonObject {
        put("v", JsonPrimitive(VERSION))
        put("id", JsonPrimitive(id))
        put("ok", JsonPrimitive(ok))
        data?.let { put("data", it) }
        error?.let { put("error", JsonPrimitive(it)) }
    }.toString()

    private fun cleanupManagedGarbage(now: Long = System.currentTimeMillis()) {
        val marker = File(dataRoot, CLEANUP_MARKER)
        if (Files.isSymbolicLink(marker.toPath())) return
        if (marker.isFile && now - marker.lastModified() < CLEANUP_INTERVAL_MILLIS) return
        MANAGED_GARBAGE.forEach { policy ->
            runCatching { cleanupDirectory(File(dataRoot, policy.name), policy, now) }
        }
        runCatching {
            if (!marker.exists()) marker.createNewFile()
            marker.setLastModified(now)
        }
    }

    private fun cleanupDirectory(directory: File, policy: GarbagePolicy, now: Long) {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return
        val files = mutableListOf<File>()
        val directories = mutableListOf<File>()
        var visited = 0
        Files.walkFileTree(
            directory.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (visited++ >= MAX_CLEANUP_ENTRIES) return FileVisitResult.TERMINATE
                    directories += dir.toFile()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (visited++ >= MAX_CLEANUP_ENTRIES) return FileVisitResult.TERMINATE
                    if (attrs.isRegularFile && !attrs.isSymbolicLink) files += file.toFile()
                    return FileVisitResult.CONTINUE
                }
            },
        )
        files.filter { now - it.lastModified() > policy.maxAgeMillis }.forEach { it.delete() }
        val retained = files.filter(File::exists).sortedBy(File::lastModified).toMutableList()
        var bytes = retained.sumOf(File::length)
        while (bytes > policy.maxBytes && retained.isNotEmpty()) {
            val oldest = retained.removeAt(0)
            val size = oldest.length()
            if (oldest.delete()) bytes -= size
        }
        directories.asReversed()
            .filter { it != directory }
            .forEach { if (it.listFiles().orEmpty().isEmpty()) it.delete() }
    }

    /**
     * Clears per-session scratch output (`tmp`, `cache`, `logs`) on close. The persistent game
     * overlay, deletion index, and any other game-written files are preserved.
     */
    internal fun clearTransientCaches() {
        synchronized(lock) {
            MANAGED_GARBAGE.forEach { policy ->
                runCatching { deleteDirectoryContents(File(dataRoot, policy.name)) }
            }
        }
    }

    private fun deleteDirectoryContents(directory: File) {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return
        directory.listFiles().orEmpty().forEach(::deleteEntry)
    }

    private fun deleteEntry(entry: File) {
        if (Files.isSymbolicLink(entry.toPath())) {
            entry.delete()
            return
        }
        if (entry.isDirectory) {
            entry.listFiles().orEmpty().forEach(::deleteEntry)
        }
        entry.delete()
    }

    private sealed interface ReadOperation {
        val id: String

        data class File(override val id: String, val path: String) : ReadOperation
        data class Range(
            override val id: String,
            val path: String,
            val position: Int,
            val size: Int,
        ) : ReadOperation
    }

    private sealed interface VirtualPath {
        data object GameRoot : VirtualPath
        data class Game(val path: String) : VirtualPath
        data object DataRoot : VirtualPath
        data class Data(val path: String, val host: Boolean = false) : VirtualPath
    }

    private companion object {
        const val GAME_OVERLAY_DIRECTORY = "game-overlay"
        const val GAME_DELETED_DIRECTORY = "game-deleted"
        const val DELETED_SUFFIX = ".deleted"
        const val WWW_DIRECTORY = "www"
        const val VERSION = 1
        const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
        const val MAX_BASE64_CHARS = ((MAX_PAYLOAD_BYTES + 2) / 3) * 4
        const val MAX_MESSAGE_CHARS = MAX_BASE64_CHARS + 2048
        const val MAX_PATH_CHARS = 1024
        const val INVALID_ID = "invalid"
        const val CLEANUP_MARKER = ".makerplay-last-cleanup"
        const val CLEANUP_INTERVAL_MILLIS = 6 * 60 * 60 * 1000L
        const val MAX_CLEANUP_ENTRIES = 2048
        const val MAX_VERIFIED_DIRECTORIES = 4096
        val CONCURRENT_SAFE_OPS = setOf(
            "read", "readRange", "exists", "stat", "readdir", "readdirStat",
            "hash", "hmac", "zlib",
        )
        // Fields whose Base64 string may be arbitrarily long in a scanned
        // request: the payload itself and the HMAC key.
        val PAYLOAD_KEYS = setOf("data", "key")
        val ID = Regex("[A-Za-z0-9-]{1,64}")
        val DRIVE_PATH = Regex("^[a-zA-Z]:.*")
        val SAVE_FILENAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val SAVE_KEY = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val FILE_SAVE = Regex("file([A-Za-z0-9._-]+)\\.rpgsave", RegexOption.IGNORE_CASE)
        val FILE_KEY = Regex("file[0-9]+")
        const val ENGINE_BACKUP_SUFFIX = ".bak"
        val RESERVED_DATA_ENTRIES = setOf(
            GAME_OVERLAY_DIRECTORY,
            GAME_DELETED_DIRECTORY,
            CLEANUP_MARKER,
        )
        val MANAGED_GARBAGE = listOf(
            GarbagePolicy("tmp", 7 * 24 * 60 * 60 * 1000L, 32L * 1024 * 1024),
            GarbagePolicy("cache", 14 * 24 * 60 * 60 * 1000L, 64L * 1024 * 1024),
            GarbagePolicy("logs", 30 * 24 * 60 * 60 * 1000L, 16L * 1024 * 1024),
        )
    }

    private data class GarbagePolicy(
        val name: String,
        val maxAgeMillis: Long,
        val maxBytes: Long,
    )
}

/**
 * Field access over one bridge request message, whether it was scanned or
 * DOM-parsed. The accessor semantics mirror the previous JsonObject
 * extensions exactly, including that [intOrNull] and [booleanOrNull] parse
 * the primitive content, so a string `"1"` reads as version 1 just as it
 * did through kotlinx JsonPrimitive.
 */
internal interface BridgeRequestFields {
    /** String field value; throws IllegalArgumentException when absent or not a string. */
    fun string(name: String): String

    /** String field value, or null when absent or not a string. */
    fun stringOrNull(name: String): String?

    /** Primitive content as JsonPrimitive.contentOrNull: null when absent or JSON null. */
    fun primitiveContentOrNull(name: String): String?

    fun intOrNull(name: String): Int?

    fun booleanOrNull(name: String): Boolean?

    fun int(name: String): Int = intOrNull(name) ?: throw IllegalArgumentException("Missing field")

    fun intOr(name: String, fallback: Int): Int = intOrNull(name) ?: fallback

    fun boolean(name: String, fallback: Boolean): Boolean = booleanOrNull(name) ?: fallback
}

/** DOM-backed [BridgeRequestFields]; the fallback for anything the scanner declines. */
internal class JsonObjectBridgeRequest(private val request: JsonObject) : BridgeRequestFields {
    override fun string(name: String): String =
        stringOrNull(name) ?: throw IllegalArgumentException("Missing field")

    override fun stringOrNull(name: String): String? =
        (request[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    override fun primitiveContentOrNull(name: String): String? =
        (request[name] as? JsonPrimitive)?.contentOrNull

    override fun intOrNull(name: String): Int? =
        (request[name] as? JsonPrimitive)?.intOrNull

    override fun booleanOrNull(name: String): Boolean? =
        (request[name] as? JsonPrimitive)?.booleanOrNull
}

/**
 * Single-scan alternative to DOM-parsing a bridge message.
 *
 * Bridge messages are flat JSON objects whose only large member is a
 * Base64 payload string. DOM-parsing one builds a tree node and an
 * unescaped copy of that payload, and the Node protocol used to do it up
 * to three times per write (async-read probe, read probe, dispatch). This
 * scanner walks the object once, recording each primitive field's raw
 * range in [message]; string values are materialized only when read, so
 * the payload is copied once, as the substring handed to the Base64
 * decoder. [payloadKeys] names the fields allowed to be arbitrarily long
 * without content validation.
 *
 * The scanner is deliberately conservative: anything it does not model
 * exactly returns null and the caller falls back to the DOM parse, which
 * then decides validity and errors as before. That covers nested
 * object/array values, malformed structure, invalid escapes or numbers,
 * trailing content, oversized keys, and long non-payload strings.
 * Duplicate keys keep the last value, matching JsonObject.
 *
 * One accepted leniency: raw control characters inside a payload string
 * are not checked (that would need a char loop over megabytes). The
 * Base64 decoder still rejects them when the payload is consumed; only
 * the error id/code of such a malformed message can differ from a DOM
 * parse failure. The bridge peer generates messages with JSON.stringify,
 * which never emits raw control characters.
 */
internal fun scanBridgeRequest(message: String, payloadKeys: Set<String>): BridgeRequestFields? =
    BridgeRequestScanner(message, payloadKeys).scan()

private enum class BridgeFieldKind { STRING, NUMBER, BOOLEAN, NULL }

private class ScannedBridgeField(
    val kind: BridgeFieldKind,
    /** Raw content range in the message, quotes excluded for strings. */
    val start: Int,
    val end: Int,
    val escapes: Boolean,
)

private class ScannedBridgeRequest(
    private val message: String,
    private val fields: Map<String, ScannedBridgeField>,
) : BridgeRequestFields {
    override fun string(name: String): String =
        stringOrNull(name) ?: throw IllegalArgumentException("Missing field")

    override fun stringOrNull(name: String): String? =
        fields[name]?.takeIf { it.kind == BridgeFieldKind.STRING }?.let(::decodeString)

    override fun primitiveContentOrNull(name: String): String? = fields[name]?.let { field ->
        when (field.kind) {
            BridgeFieldKind.STRING -> decodeString(field)
            BridgeFieldKind.NULL -> null
            BridgeFieldKind.NUMBER, BridgeFieldKind.BOOLEAN ->
                message.substring(field.start, field.end)
        }
    }

    override fun intOrNull(name: String): Int? = primitiveContentOrNull(name)?.toIntOrNull()

    override fun booleanOrNull(name: String): Boolean? =
        primitiveContentOrNull(name)?.toBooleanStrictOrNull()

    private fun decodeString(field: ScannedBridgeField): String =
        if (field.escapes) {
            unescapeBridgeString(message, field.start, field.end)
        } else {
            message.substring(field.start, field.end)
        }
}

/** Unescapes a string content range whose escapes the scanner already validated. */
private fun unescapeBridgeString(message: String, start: Int, end: Int): String {
    val out = StringBuilder(end - start)
    var index = start
    while (index < end) {
        val char = message[index]
        if (char != '\\') {
            out.append(char)
            index++
            continue
        }
        when (val escaped = message[index + 1]) {
            '"' -> out.append('"')
            '\\' -> out.append('\\')
            '/' -> out.append('/')
            'b' -> out.append('\b')
            'f' -> out.append('\u000C')
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'u' -> {
                out.append(message.substring(index + 2, index + 6).toInt(16).toChar())
                index += 4
            }

            else -> out.append(escaped)
        }
        index += 2
    }
    return out.toString()
}

private class BridgeRequestScanner(
    private val message: String,
    private val payloadKeys: Set<String>,
) {
    private var pos = 0

    fun scan(): BridgeRequestFields? {
        skipWhitespace()
        if (!consume('{')) return null
        val fields = HashMap<String, ScannedBridgeField>()
        skipWhitespace()
        if (consume('}')) return finish(fields)
        while (true) {
            skipWhitespace()
            val keyField = scanString(validateContent = true) ?: return null
            if (keyField.end - keyField.start > MAX_KEY_CHARS) return null
            val key = if (keyField.escapes) {
                unescapeBridgeString(message, keyField.start, keyField.end)
            } else {
                message.substring(keyField.start, keyField.end)
            }
            skipWhitespace()
            if (!consume(':')) return null
            skipWhitespace()
            val value = scanValue(isPayload = key in payloadKeys) ?: return null
            fields[key] = value
            skipWhitespace()
            when {
                consume(',') -> continue
                consume('}') -> return finish(fields)
                else -> return null
            }
        }
    }

    private fun finish(fields: Map<String, ScannedBridgeField>): BridgeRequestFields? {
        skipWhitespace()
        return if (pos == message.length) ScannedBridgeRequest(message, fields) else null
    }

    private fun scanValue(isPayload: Boolean): ScannedBridgeField? {
        if (pos >= message.length) return null
        return when (message[pos]) {
            '"' -> scanString(validateContent = !isPayload)
            't' -> scanLiteral("true", BridgeFieldKind.BOOLEAN)
            'f' -> scanLiteral("false", BridgeFieldKind.BOOLEAN)
            'n' -> scanLiteral("null", BridgeFieldKind.NULL)
            '-', in '0'..'9' -> scanNumber()
            // Nested objects/arrays and anything else: DOM fallback decides.
            else -> null
        }
    }

    private fun scanLiteral(literal: String, kind: BridgeFieldKind): ScannedBridgeField? {
        if (!message.startsWith(literal, pos)) return null
        val start = pos
        pos += literal.length
        return ScannedBridgeField(kind, start, pos, escapes = false)
    }

    private fun scanNumber(): ScannedBridgeField? {
        val start = pos
        if (message[pos] == '-') pos++
        if (pos >= message.length) return null
        when {
            message[pos] == '0' -> pos++
            message[pos] in '1'..'9' -> while (pos < message.length && message[pos].isDigit()) pos++
            else -> return null
        }
        if (pos < message.length && message[pos] == '.') {
            pos++
            if (pos >= message.length || !message[pos].isDigit()) return null
            while (pos < message.length && message[pos].isDigit()) pos++
        }
        if (pos < message.length && (message[pos] == 'e' || message[pos] == 'E')) {
            pos++
            if (pos < message.length && (message[pos] == '+' || message[pos] == '-')) pos++
            if (pos >= message.length || !message[pos].isDigit()) return null
            while (pos < message.length && message[pos].isDigit()) pos++
        }
        return ScannedBridgeField(BridgeFieldKind.NUMBER, start, pos, escapes = false)
    }

    /**
     * Scans a string starting at the opening quote. The common case (no
     * escapes, which includes every Base64 payload) is two intrinsic
     * indexOf passes; escapes switch to a validating char loop.
     * [validateContent] additionally rejects raw control characters and
     * caps the length, so only payload strings skip the char loop.
     */
    private fun scanString(validateContent: Boolean): ScannedBridgeField? {
        if (pos >= message.length || message[pos] != '"') return null
        val contentStart = pos + 1
        val quote = message.indexOf('"', contentStart)
        if (quote < 0) return null
        val backslash = message.indexOf('\\', contentStart)
        if (backslash < 0 || backslash > quote) {
            if (validateContent) {
                if (quote - contentStart > MAX_VALIDATED_STRING_CHARS) return null
                for (index in contentStart until quote) {
                    if (message[index] < ' ') return null
                }
            }
            pos = quote + 1
            return ScannedBridgeField(BridgeFieldKind.STRING, contentStart, quote, escapes = false)
        }
        var index = contentStart
        while (index < message.length) {
            val char = message[index]
            when {
                char == '"' -> {
                    if (validateContent && index - contentStart > MAX_VALIDATED_STRING_CHARS) {
                        return null
                    }
                    pos = index + 1
                    return ScannedBridgeField(
                        BridgeFieldKind.STRING, contentStart, index, escapes = true,
                    )
                }

                char == '\\' -> {
                    if (index + 1 >= message.length) return null
                    when (message[index + 1]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> index += 2
                        'u' -> {
                            if (index + 5 >= message.length) return null
                            for (hexIndex in index + 2..index + 5) {
                                if (!message[hexIndex].isHexDigit()) return null
                            }
                            index += 6
                        }

                        else -> return null
                    }
                }

                char < ' ' -> return null
                else -> index++
            }
        }
        return null
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun skipWhitespace() {
        while (pos < message.length) {
            val char = message[pos]
            if (char != ' ' && char != '\t' && char != '\n' && char != '\r') return
            pos++
        }
    }

    private fun consume(char: Char): Boolean {
        if (pos >= message.length || message[pos] != char) return false
        pos++
        return true
    }

    private companion object {
        const val MAX_KEY_CHARS = 1024
        const val MAX_VALIDATED_STRING_CHARS = 8192
    }
}
