package io.github.gdlbo.makerplay.wolfformat

/**
 * Parser for WOLF RPG map files (Data/MapXXX/xxx.mps).
 *
 * Maps hold three tile layers (lower/upper + animation planes encoded as u4
 * pixels with autotile packing), the tileset reference, and the events with
 * their pages, triggers, move routes, and command lists.
 */
data class MapFile(
    val v3: Boolean,
    /** 0x65 = editor v2, 0x66 = v3. */
    val revision: Int,
    val title: String,
    val tilesetId: Int,
    val width: Int,
    val height: Int,
    /**
     * Three layers of width*height raw pixel words. Values >= 100000 encode
     * autotiles (id = value / 100000); otherwise they are base tile ids.
     */
    val layers: List<IntArray>,
    val events: List<MapEvent>,
) {
    data class MapEvent(
        val eventId: Int,
        val title: String,
        val x: Int,
        val y: Int,
        val pages: List<Page>,
    )

    data class Page(
        val graphicChipId: Int,
        val graphicFile: String,
        val graphicRow: Int,
        val graphicCol: Int,
        val graphicOpacity: Int,
        /** Graphic blend: 0 normal, 1 add, 2 subtract, 3 multiply. */
        val graphicRenderMode: Int = 0,
        /** 0 confirm key, 1 autorun, 2 parallel, 3 player touch, 4 event touch. */
        val triggerCondition: Int,
        /** Four packed switch-condition bytes (operator + enabled nibbles). */
        val triggerSwitchesRaw: IntArray,
        /** Four raw trigger variable references ("magic numbers"). */
        val triggerVariables: IntArray,
        /** Four signed trigger comparison values. */
        val triggerValues: IntArray,
        val route: MoveRoute,
        val commands: List<EventCommand>,
        val shadowGraphicId: Int,
        val rangeExtensionX: Int,
        val rangeExtensionY: Int,
    ) {
        override fun equals(other: Any?): Boolean = other is Page && other === this
        override fun hashCode(): Int = System.identityHashCode(this)
    }

    companion object {
        private const val EVENT_HEADER = 0x6F
        private const val EVENT_FOOTER = 0x70
        private const val PAGE_HEADER = 0x79
        private const val PAGE_FOOTER = 0x7A
        private const val MAP_FOOTER = 0x66
        private const val EMPTY_MAP_MARKER = -1

        fun parse(data: ByteArray): MapFile {
            // Alpha-era maps carry no plain magic: a 20-byte seed header
            // replaces it and the body from the revision byte on is
            // stride-scrambled like the v2 BasicData files. Only a
            // candidate that then parses through the footer is accepted
            // (the title-offset scan below is that check).
            var alpha = false
            val plain = try {
                validateMagic(data)
                data
            } catch (error: WolfFormatException) {
                alpha = true
                unscrambleAlpha(data) ?: throw error
            }
            // v3.5+ maps (revision byte at offset 20) LZ4-pack the body from
            // offset 25 onward; decompress into a header-prefixed buffer and
            // parse from there.
            val revision = if (plain.size > 20) plain[20].toInt() and 0xFF else 0
            var working = plain
            var bodyOffset = -1
            if (revision >= 0x65) {
                val head = BoundedReader(plain, offset = 25)
                val decompressedSize = head.readU4().toInt()
                val compressedSize = head.readU4().toInt()
                if (decompressedSize < 0 || compressedSize < 0 || compressedSize > head.remaining) {
                    throw WolfFormatException("Invalid v3.5 map compression header")
                }
                val compressed = head.readBytes(compressedSize, "v3.5 map payload")
                val decompressed = WolfLz4.decompress(compressed, decompressedSize)
                working = plain.copyOfRange(0, 25) + decompressed
                bodyOffset = 25
            }
            // Editor revisions add differing header fields before the map
            // title; scan candidate offsets for the title length field and
            // accept the first offset whose body parses through the footer.
            var lastError: WolfFormatException? = null
            for (titleLenOffset in (if (bodyOffset >= 0) bodyOffset..bodyOffset else TITLE_LEN_MIN..TITLE_LEN_MAX)) {
                if (titleLenOffset + 4 > working.size) break
                try {
                    return parseBody(working, titleLenOffset, revision, alpha)
                } catch (e: WolfFormatException) {
                    lastError = e
                }
            }
            throw lastError ?: WolfFormatException("Not a WOLF map file")
        }

        /** Parses everything from the title length field onward. */
        private fun parseBody(data: ByteArray, titleLenOffset: Int, revision: Int = 0, alpha: Boolean = false): MapFile {
            val head = BoundedReader(data)
            val magic = head.readBytes(16, "mps magic")
            val expectedTail = "WOLFM".map { it.code.toByte() }.toByteArray()
            if (!magic.copyOfRange(10, 15).contentEquals(expectedTail) ||
                (0 until 10).any { magic[it] != 0.toByte() } ||
                magic[15] != 0.toByte()
            ) {
                throw WolfFormatException("Not a WOLF map file")
            }
            val v3 = when (val version = head.readU1()) {
                WolfContainer.VERSION_V2 -> false
                WolfContainer.VERSION_V3 -> true
                else -> throw WolfFormatException("Unknown mps version 0x${version.toString(16)}")
            }
            val reader = BoundedReader(data, offset = titleLenOffset)
            val title = reader.readString(v3)
            val tilesetId = reader.readS4()
            val width = reader.readCount("map width")
            val height = reader.readCount("map height")
            // Editor 2.10 ships a placeholder map (Map000) that is 0x0 with
            // no events and no layer words: title, tileset, three zero
            // counts, footer.
            val placeholder = width == 0 && height == 0
            if ((!placeholder && (width <= 0 || height <= 0)) ||
                width.toLong() * height > BoundedReader.Limits.DEFAULT.maxCount
            ) {
                throw WolfFormatException("Unreasonable map size ${width}x$height")
            }
            val eventCount = reader.readCount("map event")
            if (placeholder && eventCount != 0) {
                throw WolfFormatException("Placeholder map must not declare events")
            }

            // v3.5+ maps record an extra word and the actual layer count.
            val layerCount = if (revision >= 0x67) {
                reader.readS4() // unknown4
                reader.readS4().coerceIn(1, 8)
            } else {
                3
            }

            // Map layers: three blocks of width*height*3? No — the layer area is
            // width*height pixels per plane across three planes; each block starts
            // at its recorded offset. We read linearly after validating the first
            // word of the block (0xFFFFFFFF marks an empty map).
            val totalPixels = width * height
            // One contiguous layer area of width*height*layerCount pixel words; a
            // leading 0xFFFFFFFF marks an empty (all-default) map. A placeholder
            // stores no layer words at all, not even the marker.
            val firstPixel = if (placeholder) -1L else reader.readU4()
            val layers: List<IntArray> = if (placeholder) {
                List(layerCount) { IntArray(0) }
            } else if (firstPixel == 0xFFFFFFFFL) {
                // Empty map: only the marker word is present.
                List(layerCount) { IntArray(totalPixels) }
            } else {
                val all = IntArray(totalPixels * layerCount)
                all[0] = firstPixel.toInt()
                for (i in 1 until totalPixels * layerCount) all[i] = reader.readU4().toInt()
                // Serialized cells run down each column. Expose row-major
                // layers to rendering and collision (engine uses [layer][x][y]).
                List(layerCount) { plane ->
                    IntArray(totalPixels) { index ->
                        val x = index % width
                        val y = index / width
                        all[plane * totalPixels + x * height + y]
                    }
                }
            }

            val events = ArrayList<MapEvent>(eventCount)
            repeat(eventCount) { events.add(readEvent(reader, v3, revision, alpha)) }
            reader.readU1() // footer byte varies by editor revision
            if (placeholder && reader.remaining != 0) {
                // The footer must be the last byte; otherwise this candidate
                // offset merely landed in a run of zeros inside a real map.
                throw WolfFormatException("Placeholder map has trailing bytes after the footer")
            }

            return MapFile(
                v3 = v3,
                revision = revision.takeIf { it > 0 } ?: if (v3) 0x66 else 0x65,
                title = title,
                tilesetId = tilesetId,
                width = width,
                height = height,
                layers = layers,
                events = events,
            )
        }

        /**
         * Rebuilds a plain map from the alpha-era scrambled form, or
         * null when the unscrambled header does not look like a map
         * header. Seeds sit at header bytes 0, 3 and 9, as in the
         * other BasicData files; the scramble is the same three
         * MSVC-rand stride passes (1, 2, 5) over the body starting at
         * the revision byte (offset 20).
         */
        private fun unscrambleAlpha(data: ByteArray): ByteArray? {
            if (data.size < 29) return null
            val body = data.copyOfRange(20, data.size)
            val seeds = intArrayOf(data[0].toInt() and 0xFF, data[3].toInt() and 0xFF, data[9].toInt() and 0xFF)
            val steps = intArrayOf(1, 2, 5)
            for (pass in 0..2) {
                val rand = MsvcRandom(seeds[pass])
                var i = 0
                while (i < body.size) {
                    body[i] = (body[i].toInt() xor (rand.next() ushr 12)).toByte()
                    i += steps[pass]
                }
            }
            // Revision byte, then three zero bytes before the next field.
            if ((body[0].toInt() and 0xFF) !in 0x60..0x64 ||
                body[1] != 0.toByte() || body[2] != 0.toByte() || body[3] != 0.toByte()
            ) {
                return null
            }
            val header = ByteArray(20)
            "WOLFM".forEachIndexed { index, c -> header[10 + index] = c.code.toByte() }
            header[16] = WolfContainer.VERSION_V2.toByte()
            return header + body
        }

        private fun validateMagic(data: ByteArray) {
            if (data.size < 16) throw WolfFormatException("Map file too small")
            val tail = "WOLFM".map { it.code.toByte() }.toByteArray()
            for (i in 0 until 10) if (data[i] != 0.toByte()) throw WolfFormatException("Bad mps magic zeros")
            for (i in 0 until 5) if (data[10 + i] != tail[i]) throw WolfFormatException("Bad mps magic")
            if (data[15] != 0.toByte()) throw WolfFormatException("Bad mps magic tail")
        }

        /** Earliest/latest observed byte offsets of the title length field. */
        private const val TITLE_LEN_MIN = 21
        private const val TITLE_LEN_MAX = 64

        private fun readEvent(reader: BoundedReader, v3: Boolean, revision: Int, alpha: Boolean = false): MapEvent {
            if (reader.readU1() != EVENT_HEADER) throw WolfFormatException("Event missing header")
            if (reader.readU4() != 0x3039L) throw WolfFormatException("Event missing header2")
            val eventId = reader.readS4()
            val title = reader.readString(v3)
            val x = reader.readS4()
            val y = reader.readS4()
            val pageCount = reader.readCount("event page")
            if (reader.readU4() != 0L) throw WolfFormatException("Event separator must be zero")
            val pages = ArrayList<Page>(pageCount)
            repeat(pageCount) { pages.add(readPage(reader, v3, revision, alpha)) }
            val eventFooter = reader.readU1()
            if (eventFooter != EVENT_FOOTER) {
                throw WolfFormatException(
                    "Event missing footer (got 0x${eventFooter.toString(16)} at ${reader.position() - 1})",
                )
            }
            return MapEvent(eventId, title, x, y, pages)
        }

        private fun readPage(reader: BoundedReader, v3: Boolean, revision: Int, alpha: Boolean = false): Page {
            if (reader.readU1() != PAGE_HEADER) throw WolfFormatException("Page missing header")
            val chipId = reader.readS4()
            val file = reader.readString(v3)
            val row = reader.readU1()
            val col = reader.readU1()
            val opacity = reader.readU1()
            val renderMode = reader.readU1()
            val triggerCondition = reader.readU1()
            if (triggerCondition !in 0..4) {
                throw WolfFormatException("Invalid page trigger $triggerCondition")
            }
            val triggerSwitches = IntArray(4) { reader.readU1() }
            val triggerVariables = IntArray(4) { reader.readU4().toInt() }
            val triggerValues = IntArray(4) { reader.readS4() }
            val route = MoveRoute.parse(reader)
            val commands = EventCommand.parseList(reader, v3, revision >= 0x67)
            // Feature flags word; values > 3 add a page-transfer byte.
            // Alpha pages store the word as the count of tail bytes
            // that follow (1 = shadow only, 3 = shadow plus range).
            val features = reader.readU4().toInt()
            val tail = IntArray(3)
            if (alpha) {
                for (i in 0 until features.coerceIn(0, 3)) tail[i] = reader.readU1()
                if (features > 3) reader.skip((features - 3).toLong(), "alpha page tail")
            } else {
                tail[0] = reader.readU1()
                tail[1] = reader.readU1()
                tail[2] = reader.readU1()
                if (features > 3) reader.readU1() // page transfer
            }
            val shadowGraphicId = tail[0]
            val rangeX = tail[1]
            val rangeY = tail[2]
            if (reader.readU1() != PAGE_FOOTER) throw WolfFormatException("Page missing footer")
            return Page(
                graphicChipId = chipId,
                graphicFile = file,
                graphicRow = row,
                graphicCol = col,
                graphicOpacity = opacity,
                graphicRenderMode = renderMode,
                triggerCondition = triggerCondition,
                triggerSwitchesRaw = triggerSwitches,
                triggerVariables = triggerVariables,
                triggerValues = triggerValues,
                route = route,
                commands = commands,
                shadowGraphicId = shadowGraphicId,
                rangeExtensionX = rangeX,
                rangeExtensionY = rangeY,
            )
        }

        private inline fun ByteArray.anyIndexed(from: Int, to: Int, predicate: (Byte) -> Boolean): Boolean {
            for (i in from until to) if (predicate(this[i])) return true
            return false
        }
    }
}
