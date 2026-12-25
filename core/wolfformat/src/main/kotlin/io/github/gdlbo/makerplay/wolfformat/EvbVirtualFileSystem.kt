package io.github.gdlbo.makerplay.wolfformat

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Seek-based reader for virtual files embedded in packed game executables.
 * The reader avoids loading a complete image into memory.
 */
class EvbVirtualFileSystem private constructor(private val input: SeekableInput) : Closeable {

    /** Minimal random-access view used by the parser and extractor. */
    interface SeekableInput {
        val size: Long
        fun readAt(offset: Long, length: Int): ByteArray
    }

    data class Entry(
        val path: String,
        val dataOffset: Int,
        val storedSize: Int,
        val originalSize: Int,
    ) {
        val isCompressed: Boolean get() = storedSize != originalSize
    }

    private var parsed = false
    private var fileList: List<Entry> = emptyList()

    private data class Record(
        val name: String,
        val type: Int,
        val objectsCount: Int,
        val dataOffset: Int,
        val storedSize: Int,
        val originalSize: Int,
    )

    fun entries(): List<Entry> {
        ensureParsed()
        return fileList
    }

    /** Reads and (if needed) aPLib-decompresses one file entry. Use for small files. */
    fun extract(entry: Entry): ByteArray {
        validateBounds(entry)
        val raw = input.readAt(entry.dataOffset.toLong(), entry.storedSize)
        return if (entry.isCompressed) AplibDecompressor.decompress(raw) else raw
    }

    /**
     * Memory-bounded extraction: streams [entry] into [out] in fixed chunks.
     * Stored entries never materialize fully in memory; compressed entries are
     * decompressed one at a time because the decoder needs its full input.
     */
    fun extractTo(entry: Entry, out: java.io.OutputStream) {
        validateBounds(entry)
        if (!entry.isCompressed) {
            var remaining = entry.storedSize
            var offset = entry.dataOffset.toLong()
            while (remaining > 0) {
                val chunk = input.readAt(offset, minOf(COPY_CHUNK_BYTES, remaining))
                out.write(chunk)
                offset += chunk.size
                remaining -= chunk.size
            }
        } else {
            out.write(extract(entry))
        }
    }

    override fun close() {
        (input as? Closeable)?.close()
    }

    /**
     * Opens one entry as a lazy [InputStream]. Stored entries are streamed in
     * fixed chunks (constant memory); compressed entries are decompressed once
     * (the decoder needs the compressed entry as a complete stream).
     */
    fun openStream(entry: Entry): java.io.InputStream {
        validateBounds(entry)
        if (!entry.isCompressed) {
            return object : java.io.InputStream() {
                private var remaining = entry.storedSize
                private var chunkPos = 0
                private var chunk = ByteArray(0)
                private var offset = entry.dataOffset.toLong()

                override fun read(): Int {
                    val b = ByteArray(1)
                    return if (read(b) == -1) -1 else b[0].toInt() and 0xFF
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0) return -1
                    if (chunkPos >= chunk.size) {
                        chunk = input.readAt(offset, minOf(COPY_CHUNK_BYTES, remaining))
                        chunkPos = 0
                        offset += chunk.size
                    }
                    val n = minOf(len, chunk.size - chunkPos, remaining)
                    System.arraycopy(chunk, chunkPos, b, off, n)
                    chunkPos += n
                    remaining -= n
                    return n
                }
            }
        }
        return extract(entry).inputStream()
    }

    private fun validateBounds(entry: Entry) {
        if (entry.dataOffset < 0 || entry.dataOffset.toLong() + entry.storedSize > input.size) {
            throw WolfFormatException("EVB entry out of bounds: ${entry.path}")
        }
    }

    // --- Parsing ---------------------------------------------------------------

    private fun ensureParsed() {
        if (parsed) return
        parsed = true
        fileList = try {
            parse()
        } catch (e: WolfFormatException) {
            throw e
        } catch (e: Exception) {
            throw WolfFormatException("EVB parse failed", e)
        }
    }

    private fun parse(): List<Entry> {
        val size = input.size
        val magicOffset = findMagic(size)
            ?: throw WolfFormatException("EVB filesystem magic not found")
        var pos = (magicOffset + PACK_HEADER_SIZE).toLong()

        // Main node: size(I) + pad(8s) + objects_count(I)
        if (pos + HEADER_NODE_SIZE > size) throw WolfFormatException("EVB truncated at main node")
        val mainNode = input.readAt(pos, HEADER_NODE_SIZE)
        val mainSize = readU32(mainNode, 0).toInt()
        val mainObjectsCount = readU32(mainNode, 12).toInt()
        pos += HEADER_NODE_SIZE
        // Per reference: abs_offset = tell + size - 12, then seek(-1, 1)
        var absDataOffset = pos.toInt() + mainSize - 12
        pos -= 1

        // Flat sequential enumeration of all records until object budget exhausted
        val cursor = TableCursor(input, pos, size)
        val records = mutableListOf<Record>()
        var maxObjectCount = 0
        var currentObjectCount = 0
        while (true) {
            if (cursor.remaining() < HEADER_NODE_SIZE) break

            // Header node: size(I) + padding(8s) + objects_count(I)
            val objectsCount = cursor.u32At(12)
            cursor.skip(HEADER_NODE_SIZE)

            // Named node: UTF-16LE chars until double-null, then 1 type byte
            val name = cursor.utf16z() ?: return emptyList() // corrupted table
            if (cursor.remaining() <= 0) break
            val type = cursor.u8()

            when (type) {
                NODE_TYPE_FILE -> {
                    if (cursor.remaining() < OPTIONAL_FILE_NODE_SIZE) break
                    val originalSize = cursor.u32At(2)
                    val storedSize = cursor.u32At(49)
                    cursor.skip(OPTIONAL_FILE_NODE_SIZE)
                    records.add(Record(name, type, objectsCount, absDataOffset, storedSize, originalSize))
                    absDataOffset += storedSize
                    currentObjectCount++
                }
                NODE_TYPE_FOLDER -> {
                    cursor.skip(FOLDER_SKIP_SIZE)
                    maxObjectCount += objectsCount
                    currentObjectCount++
                    records.add(Record(name, type, objectsCount, 0, 0, 0))
                }
                else -> return emptyList() // finished (or corrupted)
            }
            if (currentObjectCount > maxObjectCount && maxObjectCount > 0) break
        }

        // Recursive path assignment mirroring traverse_next_node()
        val files = mutableListOf<Entry>()
        val iterator = records.iterator()

        fun descend(prefix: String, count: Int) {
            repeat(count) {
                if (!iterator.hasNext()) return
                val record = iterator.next()
                when (record.type) {
                    NODE_TYPE_FOLDER -> {
                        val folderName = FOLDER_ALTNAMES[record.name] ?: record.name
                        validateName(folderName)
                        val childPrefix = if (folderName.isEmpty()) prefix else "$prefix$folderName/"
                        descend(childPrefix, record.objectsCount)
                    }
                    NODE_TYPE_FILE -> {
                        validateName(record.name)
                        files.add(
                            Entry(
                                path = prefix + record.name,
                                dataOffset = record.dataOffset,
                                storedSize = record.storedSize,
                                originalSize = record.originalSize,
                            ),
                        )
                    }
                }
            }
        }
        descend("", mainObjectsCount)
        return files
    }

    private fun findMagic(size: Long): Int? {
        // Scan in chunks to avoid loading the whole image. Chunks are searched
        // as read; only the few bytes that can straddle a chunk boundary are copied.
        var base = 0L
        var carry = ByteArray(0)
        while (base < size) {
            val len = minOf(MAGIC_SCAN_CHUNK_BYTES.toLong(), size - base).toInt()
            val chunk = input.readAt(base, len)
            if (carry.isNotEmpty()) {
                val overlap = carry + chunk.copyOf(minOf(MAGIC.size - 1, chunk.size))
                val idx = indexOf(overlap, MAGIC)
                if (idx in 0 until carry.size) return (base - carry.size + idx).toInt()
            }
            val idx = indexOf(chunk, MAGIC)
            if (idx >= 0) return (base + idx).toInt()
            carry = if (chunk.size >= MAGIC.size - 1) {
                chunk.copyOfRange(chunk.size - (MAGIC.size - 1), chunk.size)
            } else {
                val tail = carry + chunk
                tail.copyOfRange(maxOf(0, tail.size - (MAGIC.size - 1)), tail.size)
            }
            base += len
        }
        return null
    }

    companion object {
        const val NODE_TYPE_MAIN = 0
        const val NODE_TYPE_FILE = 2
        const val NODE_TYPE_FOLDER = 3

        private const val PACK_HEADER_SIZE = 64      // 4s signature + 60s padding
        private const val HEADER_NODE_SIZE = 16      // I size + 8s pad + I objects_count
        private const val OPTIONAL_FILE_NODE_SIZE = 53
        private const val FOLDER_SKIP_SIZE = 25
        private const val COPY_CHUNK_BYTES = 1024 * 1024
        private const val MAGIC_SCAN_CHUNK_BYTES = 1024 * 1024
        private const val TABLE_WINDOW_BYTES = 256 * 1024
        private const val MAX_NAME_CHARS = 16 * 1024
        private val MAGIC = byteArrayOf('E'.code.toByte(), 'V'.code.toByte(), 'B'.code.toByte(), 0)

        private val FOLDER_ALTNAMES = mapOf("%DEFAULT FOLDER%" to "")

        /** Opens an EVB filesystem backed by [file] (memory-efficient). */
        fun open(file: File): EvbVirtualFileSystem {
            val raf = RandomAccessFile(file, "r")
            // The image is treated as immutable while open, so its length is
            // read once instead of stat-ing the file on every bounds check.
            val length = raf.length()
            return EvbVirtualFileSystem(object : SeekableInput, Closeable {
                override val size: Long get() = length
                override fun readAt(offset: Long, length: Int): ByteArray {
                    raf.seek(offset)
                    val buf = ByteArray(length)
                    raf.readFully(buf)
                    return buf
                }
                override fun close() = raf.close()
            })
        }

        /** Opens an EVB filesystem over an in-memory image. */
        fun fromMemory(data: ByteArray): EvbVirtualFileSystem =
            EvbVirtualFileSystem(object : SeekableInput {
                override val size: Long = data.size.toLong()
                override fun readAt(offset: Long, length: Int): ByteArray =
                    data.copyOfRange(offset.toInt(), offset.toInt() + length)
            })

        /**
         * Opens one [entry] of [file] as a lazy stream. The returned stream
         * owns the underlying image handle and releases it on close.
         */
        fun openEntryStream(file: File, entry: Entry): java.io.InputStream {
            val vfs = open(file)
            val stream = try {
                vfs.openStream(entry)
            } catch (e: Exception) {
                runCatching(vfs::close)
                throw e
            }
            return object : java.io.FilterInputStream(stream) {
                override fun close() {
                    try { super.close() } finally { runCatching(vfs::close) }
                }
            }
        }

        /**
         * Streams every virtual file matching [predicate] to [sink], one file at
         * a time. Engine-agnostic and memory-bounded — suitable for Android.
         */
        inline fun extractMatching(
            file: File,
            predicate: (path: String) -> Boolean,
            sink: (path: String, bytes: ByteArray) -> Unit,
        ) {
            open(file).use { vfs ->
                for (entry in vfs.entries()) {
                    if (predicate(entry.path)) {
                        sink(entry.path, vfs.extract(entry))
                    }
                }
            }
        }

        private fun validateName(name: String) {
            require(!name.contains('\\') && !name.contains('/') && !name.contains(':')) {
                "Invalid character in EVB node name: $name"
            }
            require(name != ".." && name != ".") { "Invalid EVB node name: $name" }
        }

        private fun readU32(data: ByteArray, offset: Int): Long =
            (data[offset].toLong() and 0xFF) or
                ((data[offset + 1].toLong() and 0xFF) shl 8) or
                ((data[offset + 2].toLong() and 0xFF) shl 16) or
                ((data[offset + 3].toLong() and 0xFF) shl 24)

        private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
            outer@ for (i in 0..haystack.size - needle.size) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }

        /**
         * Sequential reader over the record table. Records are read through one
         * bounded window instead of a seek and read per name character. The
         * image size is captured once by the caller.
         */
        private class TableCursor(
            private val input: SeekableInput,
            start: Long,
            private val size: Long,
        ) {
            private var pos = start
            private var windowStart = -1L
            private var window = ByteArray(0)

            fun remaining(): Long = size - pos

            fun skip(count: Int) {
                pos += count
            }

            /** Reads a little-endian u32 at [delta] from the cursor without advancing it. */
            fun u32At(delta: Int): Int {
                ensure(delta + 4)
                val offset = (pos + delta - windowStart).toInt()
                return (window[offset].toInt() and 0xFF) or
                    ((window[offset + 1].toInt() and 0xFF) shl 8) or
                    ((window[offset + 2].toInt() and 0xFF) shl 16) or
                    ((window[offset + 3].toInt() and 0xFF) shl 24)
            }

            fun u8(): Int {
                ensure(1)
                val value = window[(pos - windowStart).toInt()].toInt() and 0xFF
                pos += 1
                return value
            }

            /**
             * Reads a UTF-16LE name up to its double-null terminator, or null when
             * the table ends first or the name exceeds [MAX_NAME_CHARS].
             */
            fun utf16z(): String? {
                val name = StringBuilder()
                while (true) {
                    if (pos + 2 > size) return null
                    ensure(2)
                    val offset = (pos - windowStart).toInt()
                    val ch = (window[offset].toInt() and 0xFF) or
                        ((window[offset + 1].toInt() and 0xFF) shl 8)
                    pos += 2
                    if (ch == 0) return name.toString()
                    if (name.length >= MAX_NAME_CHARS) return null
                    name.append(ch.toChar())
                }
            }

            // Callers check remaining() first, so the window always covers count bytes.
            private fun ensure(count: Int) {
                if (pos >= windowStart && pos + count <= windowStart + window.size) return
                val length = minOf(TABLE_WINDOW_BYTES.toLong(), size - pos).toInt()
                window = input.readAt(pos, length)
                windowStart = pos
            }
        }
    }
}
