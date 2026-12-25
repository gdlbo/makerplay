package io.github.gdlbo.makerplay.codec

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

class MvLzStringSaveCodec(
    private val maxEncodedBytes: Int = DEFAULT_MAX_BYTES,
    private val maxDecodedBytes: Int = DEFAULT_MAX_BYTES,
) : SaveCodec {
    init {
        require(maxEncodedBytes > 0) { "Encoded save limit must be positive" }
        require(maxDecodedBytes > 0) { "Decoded save limit must be positive" }
    }

    override val id: String = ID

    override fun encode(decoded: ByteArray): ByteArray {
        requireWithinLimit(decoded.size, maxDecodedBytes, "Decoded save")
        val text = decodeUtf8(decoded)
        val encoded = LzStringBase64.compress(text, maxEncodedBytes)
        return encoded.toByteArray(StandardCharsets.US_ASCII)
    }

    /**
     * Compresses save JSON text directly. LZ-String works on UTF-16 code
     * units, so this preserves the exact string (including unpaired
     * surrogates a plugin may have stored) where the byte API would first
     * have to encode it as UTF-8. The result is the same ASCII Base64 text
     * the engine's LZString.compressToBase64 produces.
     */
    fun encodeText(text: String): ByteArray {
        requireWithinLimit(text.length, maxDecodedBytes, "Decoded save")
        val encoded = LzStringBase64.compress(text, maxEncodedBytes)
        return encoded.toByteArray(StandardCharsets.US_ASCII)
    }

    /**
     * Decompresses stored save bytes back to JSON text, mirroring the
     * engine's LZString.decompressFromBase64 tolerance: unlike [decode] it
     * does not require the canonical form, so saves written by the engine
     * itself (or imported .rpgsave files) load exactly as they did when the
     * decompression ran in JavaScript.
     */
    fun decodeText(encoded: ByteArray): String {
        requireWithinLimit(encoded.size, maxEncodedBytes, "Encoded save")
        val value = decodeAscii(encoded)
        return LzStringBase64.decompress(value, maxDecodedBytes)
    }

    override fun decode(encoded: ByteArray): ByteArray {
        requireWithinLimit(encoded.size, maxEncodedBytes, "Encoded save")
        val value = decodeAscii(encoded)
        val text = LzStringBase64.decompress(value, maxDecodedBytes)
        val decoded = encodeUtf8(text)
        requireWithinLimit(decoded.size, maxDecodedBytes, "Decoded save")
        // Decompression ignores trailing bits after the end marker, so the
        // canonical form is verified by recompressing the decoded text.
        if (LzStringBase64.compress(text, maxEncodedBytes) != value) {
            throw SaveCodecException("MV save is not canonical LZ-String Base64")
        }
        return decoded
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (error: Exception) {
        throw SaveCodecException("Decoded MV save is not valid UTF-8", error)
    }

    private fun encodeUtf8(value: String): ByteArray = try {
        val buffer = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(value))
        ByteArray(buffer.remaining()).also(buffer::get)
    } catch (error: Exception) {
        throw SaveCodecException("MV save expands to invalid UTF-8", error)
    }

    private fun decodeAscii(bytes: ByteArray): String {
        if (bytes.any { it.toInt() !in 0..0x7f }) {
            throw SaveCodecException("MV save contains non-ASCII Base64 data")
        }
        return String(bytes, StandardCharsets.US_ASCII)
    }

    companion object {
        const val ID = "mv-lz-string-base64"
        const val DEFAULT_MAX_BYTES = 16 * 1024 * 1024
    }
}

private object LzStringBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/="

    fun compress(input: String, maxBytes: Int): String {
        val dictionary = CompressDictionary(input.length)
        var numberOfBits = 2
        var enlargeIn = 2
        var w = CompressDictionary.ROOT
        val output = BitWriter(maxBytes)

        for (character in input) {
            if (w == CompressDictionary.ROOT) {
                w = dictionary.charNode(character)
                continue
            }
            val wc = dictionary.child(w, character)
            if (wc >= 0) {
                w = wc
                continue
            }
            // The single character enters the dictionary before the longer
            // string so both receive the same codes as the reference encoder.
            val charNode = dictionary.charNode(character)
            if (writeDictionaryValue(w, dictionary, numberOfBits, output)) {
                enlargeIn--
                if (enlargeIn == 0) {
                    enlargeIn = 1 shl numberOfBits
                    numberOfBits++
                }
            }
            enlargeIn--
            if (enlargeIn == 0) {
                enlargeIn = 1 shl numberOfBits
                numberOfBits++
            }
            dictionary.addChild(w, character)
            w = charNode
        }

        if (w != CompressDictionary.ROOT) {
            if (writeDictionaryValue(w, dictionary, numberOfBits, output)) {
                enlargeIn--
                if (enlargeIn == 0) {
                    enlargeIn = 1 shl numberOfBits
                    numberOfBits++
                }
            }
            enlargeIn--
            if (enlargeIn == 0) {
                enlargeIn = 1 shl numberOfBits
                numberOfBits++
            }
        }
        output.write(2, numberOfBits)
        val result = output.finish()
        val padded = result + "===".take((4 - result.length % 4) % 4)
        requireWithinLimit(padded.length, maxBytes, "Encoded save")
        return padded
    }

    fun decompress(input: String, maxChars: Int): String {
        validateBase64(input)
        val reader = BitReader(input)
        val dictionary = ArrayList<String>(minOf(input.length * 2, maxChars + 4)).apply {
            add("")
            add("")
            add("")
        }
        var dictionaryChars = 0L
        var enlargeIn = 4
        var dictionarySize = 4
        var numberOfBits = 3
        val first = when (reader.read(2)) {
            0 -> reader.read(8).toChar().toString()
            1 -> reader.read(16).toChar().toString()
            2 -> return ""
            else -> throw SaveCodecException("MV save has an invalid LZ-String prefix")
        }
        dictionary += first
        dictionaryChars += first.length
        var w = first
        val result = StringBuilder().append(first)
        checkOutputSize(result.length.toLong(), maxChars)

        while (true) {
            var code = reader.read(numberOfBits)
            when (code) {
                0 -> {
                    addDictionaryEntry(
                        dictionary,
                        reader.read(8).toChar().toString(),
                        maxChars,
                        dictionaryChars
                    )
                    dictionaryChars += 1
                    code = dictionarySize++
                    enlargeIn--
                }

                1 -> {
                    addDictionaryEntry(
                        dictionary,
                        reader.read(16).toChar().toString(),
                        maxChars,
                        dictionaryChars
                    )
                    dictionaryChars += 1
                    code = dictionarySize++
                    enlargeIn--
                }

                2 -> return result.toString()
            }
            if (enlargeIn == 0) {
                enlargeIn = 1 shl numberOfBits
                numberOfBits++
            }
            val entry = when {
                code < dictionary.size -> dictionary[code]
                code == dictionarySize -> w + w[0]
                else -> throw SaveCodecException("MV save contains an invalid LZ-String code")
            }
            checkOutputSize(result.length.toLong() + entry.length, maxChars)
            result.append(entry)
            val next = w + entry[0]
            addDictionaryEntry(dictionary, next, maxChars, dictionaryChars)
            dictionaryChars += next.length
            dictionarySize++
            enlargeIn--
            w = entry
            if (enlargeIn == 0) {
                enlargeIn = 1 shl numberOfBits
                numberOfBits++
            }
        }
    }

    private fun writeDictionaryValue(
        node: Int,
        dictionary: CompressDictionary,
        numberOfBits: Int,
        output: BitWriter,
    ): Boolean {
        if (dictionary.consumePending(node)) {
            val character = dictionary.charOf(node).code
            if (character < 256) {
                output.write(0, numberOfBits)
                output.write(character, 8)
            } else {
                output.write(1, numberOfBits)
                output.write(character, 16)
            }
            return true
        }
        output.write(dictionary.codeOf(node), numberOfBits)
        return false
    }

    private fun validateBase64(input: String) {
        if (input.isEmpty() || input.length % 4 != 0) {
            throw SaveCodecException("MV save has invalid Base64 padding")
        }
        val paddingStart = input.indexOf('=').let { if (it == -1) input.length else it }
        val padding = input.length - paddingStart
        if (padding > 3 || input.substring(0, paddingStart)
                .any { ALPHABET.indexOf(it) !in 0..63 } ||
            input.substring(paddingStart).any { it != '=' }
        ) {
            throw SaveCodecException("MV save contains invalid Base64 data")
        }
    }

    private fun addDictionaryEntry(
        dictionary: MutableList<String>,
        value: String,
        maxChars: Int,
        currentChars: Long,
    ) {
        val dictionaryLimit = maxChars.toLong() * 4 + 4
        if (value.length > maxChars || currentChars + value.length > dictionaryLimit) {
            throw SaveCodecException("Decoded save exceeds the configured limit")
        }
        dictionary += value
    }

    private fun checkOutputSize(size: Long, maxChars: Int) {
        if (size > maxChars) throw SaveCodecException("Decoded save exceeds the configured limit")
    }

    /**
     * Compression dictionary as a trie: each node is one dictionary string and
     * each edge appends one character. Edges live in a primitive open-addressing
     * table keyed by (node, character), so extending the current match costs
     * one hash lookup instead of allocating and hashing the whole string.
     * Node 0 is the empty string; codes are assigned from 3 in insertion order.
     */
    private class CompressDictionary(expectedEntries: Int) {
        private var codes =
            IntArray((expectedEntries + 1).coerceIn(MIN_NODE_CAPACITY, MAX_INITIAL_NODE_CAPACITY))
        private var pending = BooleanArray(codes.size)
        private var chars = CharArray(codes.size)
        private var nodeCount = 1
        private var nextCode = 3

        private var edgeKeys: LongArray
        private var edgeValues: IntArray
        private var edgeMask: Int
        private var edgeShift: Int
        private var edgeCount = 0

        init {
            var capacity = MIN_EDGE_CAPACITY
            while (capacity < MAX_INITIAL_EDGE_CAPACITY &&
                capacity.toLong() < expectedEntries.toLong() * 2
            ) {
                capacity = capacity shl 1
            }
            edgeKeys = LongArray(capacity) { EMPTY_EDGE }
            edgeValues = IntArray(capacity)
            edgeMask = capacity - 1
            edgeShift = 64 - capacity.countTrailingZeroBits()
        }

        /** Returns the node for [node] extended by [character], or -1 if absent. */
        fun child(node: Int, character: Char): Int {
            val key = edgeKey(node, character)
            var index = edgeIndex(key)
            while (true) {
                val existing = edgeKeys[index]
                if (existing == EMPTY_EDGE) return -1
                if (existing == key) return edgeValues[index]
                index = (index + 1) and edgeMask
            }
        }

        /** Returns the single-character node, creating it as pending if new. */
        fun charNode(character: Char): Int {
            val existing = child(ROOT, character)
            return if (existing >= 0) existing else addNode(ROOT, character, pending = true)
        }

        /** Adds [parent] extended by [character]; the edge must not exist yet. */
        fun addChild(parent: Int, character: Char): Int =
            addNode(parent, character, pending = false)

        fun codeOf(node: Int): Int = codes[node]

        fun charOf(node: Int): Char = chars[node]

        /** Clears the pending flag of a not-yet-emitted character, if set. */
        fun consumePending(node: Int): Boolean {
            if (!pending[node]) return false
            pending[node] = false
            return true
        }

        private fun addNode(parent: Int, character: Char, pending: Boolean): Int {
            if (nodeCount == codes.size) growNodes()
            val node = nodeCount++
            codes[node] = nextCode++
            this.pending[node] = pending
            chars[node] = character
            putEdge(edgeKey(parent, character), node)
            return node
        }

        private fun putEdge(key: Long, value: Int) {
            if (edgeCount + 1 > edgeKeys.size / 2) growEdges()
            var index = edgeIndex(key)
            while (edgeKeys[index] != EMPTY_EDGE) {
                index = (index + 1) and edgeMask
            }
            edgeKeys[index] = key
            edgeValues[index] = value
            edgeCount++
        }

        private fun growEdges() {
            val oldKeys = edgeKeys
            val oldValues = edgeValues
            val capacity = oldKeys.size shl 1
            edgeKeys = LongArray(capacity) { EMPTY_EDGE }
            edgeValues = IntArray(capacity)
            edgeMask = capacity - 1
            edgeShift = 64 - capacity.countTrailingZeroBits()
            for (i in oldKeys.indices) {
                val key = oldKeys[i]
                if (key == EMPTY_EDGE) continue
                var index = edgeIndex(key)
                while (edgeKeys[index] != EMPTY_EDGE) {
                    index = (index + 1) and edgeMask
                }
                edgeKeys[index] = key
                edgeValues[index] = oldValues[i]
            }
        }

        private fun growNodes() {
            val capacity = codes.size shl 1
            codes = codes.copyOf(capacity)
            pending = pending.copyOf(capacity)
            chars = chars.copyOf(capacity)
        }

        private fun edgeKey(node: Int, character: Char): Long =
            (node.toLong() shl 16) or character.code.toLong()

        private fun edgeIndex(key: Long): Int =
            ((key * EDGE_HASH_MULTIPLIER) ushr edgeShift).toInt()

        companion object {
            const val ROOT = 0

            private const val EMPTY_EDGE = -1L
            private const val MIN_NODE_CAPACITY = 16
            private const val MAX_INITIAL_NODE_CAPACITY = 1 shl 16
            private const val MIN_EDGE_CAPACITY = 16
            private const val MAX_INITIAL_EDGE_CAPACITY = 1 shl 21

            // 2^64 divided by the golden ratio, as a signed odd multiplier.
            private const val EDGE_HASH_MULTIPLIER = -7046029254386353131L
        }
    }

    private class BitWriter(private val maxBytes: Int) {
        private val output = StringBuilder()
        private var value = 0
        private var position = 0

        fun write(number: Int, bits: Int) {
            var remaining = number
            repeat(bits) {
                value = (value shl 1) or (remaining and 1)
                if (position == 5) {
                    append(value)
                    value = 0
                    position = 0
                } else {
                    position++
                }
                remaining = remaining ushr 1
            }
        }

        fun finish(): String {
            while (true) {
                value = value shl 1
                if (position == 5) {
                    append(value)
                    return output.toString()
                }
                position++
            }
        }

        private fun append(index: Int) {
            if (output.length >= maxBytes) throw SaveCodecException("Encoded save exceeds the configured limit")
            output.append(ALPHABET[index])
        }
    }

    private class BitReader(private val input: String) {
        private var value = ALPHABET.indexOf(input[0])
        private var position = 32
        private var index = 1

        fun read(bits: Int): Int {
            var result = 0
            var power = 1
            repeat(bits) {
                val bit = value and position
                position = position ushr 1
                if (position == 0) {
                    position = 32
                    if (index >= input.length) throw SaveCodecException("MV save is truncated")
                    value = ALPHABET.indexOf(input[index++])
                    if (value < 0) throw SaveCodecException("MV save contains invalid Base64 data")
                }
                if (bit != 0) result = result or power
                power = power shl 1
            }
            return result
        }
    }
}