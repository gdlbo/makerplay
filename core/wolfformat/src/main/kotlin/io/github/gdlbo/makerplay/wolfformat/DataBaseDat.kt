package io.github.gdlbo.makerplay.wolfformat

/**
 * Parser for `DataBase.dat` (also the layout used by SysDatabase content
 * records): database types with property layouts and per-entry data blocks.
 *
 * Entries keep raw property values; the interpreter resolves them lazily via
 * [DbType.propertyPositions] (block 0 = string pool, block 1 = number pool).
 */
data class DataBaseDat(
    val v3: Boolean,
    val types: List<DbType>,
    /**
     * XOR seed for the matching `.project` sidecar when this file was
     * Pro-protected; null for plain files.
     */
    val projectSeed: Int? = null,
) {
    data class DbType(
        val dataIdMethod: Int,
        /** Optional type-level string present when [dataIdMethod] is [STRING_INDICATOR]. */
        val dataIdString: String?,
        /** Per-property encoding: 1000+ = number slot, 2000+ = string slot. */
        val propertyPositions: IntArray,
        val entries: List<Entry>,
    ) {
        override fun equals(other: Any?): Boolean = other is DbType &&
            dataIdMethod == other.dataIdMethod &&
            dataIdString == other.dataIdString &&
            propertyPositions.contentEquals(other.propertyPositions) &&
            entries == other.entries

        override fun hashCode(): Int = dataIdMethod * 31 + entries.size
    }

    data class Entry(val numbers: IntArray, val strings: List<String>) {
        override fun equals(other: Any?): Boolean = other is Entry &&
            numbers.contentEquals(other.numbers) && strings == other.strings

        override fun hashCode(): Int = numbers.size * 31 + strings.size
    }

    companion object {
        /** Little-endian `FE FF FF FF` read unsigned. */
        private const val TYPE_HEADER = 0xFFFFFFFEL

        /** When [DbType.dataIdMethod] equals this, a type string follows. */
        const val STRING_INDICATOR = 0x0001D4C0

        const val INT_START = 1_000
        const val STRING_START = 2_000

        fun parse(data: ByteArray): DataBaseDat {
            var lastError: WolfFormatException? = null
            for (candidate in ProProtection.candidates(data, ProFileKind.DataBase)) {
                try {
                    return parsePlain(candidate.data).copy(projectSeed = candidate.projectSeed)
                } catch (error: WolfFormatException) {
                    lastError = error
                }
            }
            throw lastError ?: WolfFormatException("No unprotected candidate")
        }

        private fun parsePlain(data: ByteArray): DataBaseDat {
            val data = WolfContainer.stripNoticePrefix(data)
            // v3.5 databases (revision 0xC4 at offset 10) LZ4-pack the body
            // from offset 11 onward, keeping the standard header prefix.
            val working = if (data.size > 10 && (data[10].toInt() and 0xFF) == 0xC4) {
                val head = BoundedReader(data, offset = 11)
                val decompressedSize = head.readU4().toInt()
                val compressedSize = head.readU4().toInt()
                if (decompressedSize < 0 || compressedSize < 0 || compressedSize > head.remaining) {
                    throw WolfFormatException("Invalid v3.5 database compression header")
                }
                val compressed = head.readBytes(compressedSize, "v3.5 database payload")
                data.copyOfRange(0, 11) + WolfLz4.decompress(compressed, decompressedSize)
            } else {
                data
            }
            val revision = if (working.size > 10) working[10].toInt() and 0xFF else 0
            val reader = BoundedReader(working)
            val v3 = WolfContainer.readStandardDatHeader(reader)
            val count = reader.readCount("database type")
            val types = ArrayList<DbType>(count)
            repeat(count) {
                types.add(
                    if (revision == WolfContainer.FOOTER_V1) {
                        readAlphaType(reader, v3)
                    } else {
                        readType(reader, v3)
                    },
                )
            }
            WolfContainer.readFooter(reader)
            return DataBaseDat(v3, types)
        }

        private fun readType(reader: BoundedReader, v3: Boolean): DbType {
            if (reader.readU4() != TYPE_HEADER) {
                throw WolfFormatException("Database type missing sub-header")
            }
            val dataIdMethod = reader.readU4().toInt()
            // Layout order matters: the header is
            //   [u4 TYPE_HEADER][u4 dataID method][u4 field count]
            //                [optional type string][u4 field positions...]
            // The type string follows the field count, not the method word.
            // Reading it before the count desynchronises the stream, which is
            // what produced "property position count ... exceeds limit" on
            // CDataBase.dat and "type missing sub-header" on SysDatabase.dat.
            val propertyCount = reader.readCount("property position")
            val dataIdString = if (dataIdMethod == STRING_INDICATOR) {
                reader.readString(v3)
            } else {
                null
            }
            return readTypeBody(reader, v3, dataIdMethod, dataIdString, propertyCount)
        }

        /**
         * 1.x type record (revision 0xC0): the bare body, optionally
         * preceded by a 0xFFFFFFFF word where later editors write the
         * type sub-header and data-id method.
         */
        private fun readAlphaType(reader: BoundedReader, v3: Boolean): DbType {
            val first = reader.readU4()
            val propertyCount = when {
                first == 0xFFFFFFFFL -> reader.readCount("property position")
                first in 0..100_000L -> first.toInt()
                else -> throw WolfFormatException(
                    "Unreasonable database property count $first",
                )
            }
            return readTypeBody(reader, v3, 0, null, propertyCount)
        }

        /**
         * Type body without the sub-header: positions, then entries. This is
         * the whole record in `SysDataBaseBasic.dat`, which carries no type
         * header, data-id method or type string.
         */
        internal fun readBareType(reader: BoundedReader, v3: Boolean): DbType {
            val propertyCount = reader.readCount("property position")
            return readTypeBody(reader, v3, 0, null, propertyCount)
        }

        private fun readTypeBody(
            reader: BoundedReader,
            v3: Boolean,
            dataIdMethod: Int,
            dataIdString: String?,
            propertyCount: Int,
        ): DbType {
            if (propertyCount > BoundedReader.Limits.DEFAULT.maxStringBytes / 4) {
                throw WolfFormatException("Property count too large")
            }
            val positions = IntArray(propertyCount) { reader.readU4().toInt() }
            val entryCount = reader.readCount("database entry")

            // Slot classification matches the editor: anything below
            // STRING_START is a number slot, everything else is a string
            // slot. Unused slots keep their raw value (0, or another small
            // marker) and still occupy a number position, so they must be
            // counted here or every entry shifts and the stream desyncs.
            val numberCount = positions.count { it < STRING_START }
            val stringCount = positions.count { it >= STRING_START }

            val entries = ArrayList<Entry>(entryCount)
            repeat(entryCount) {
                val numbers = IntArray(numberCount) { reader.readS4() }
                val strings = ArrayList<String>(stringCount)
                repeat(stringCount) { strings.add(reader.readString(v3)) }
                entries.add(Entry(numbers, strings))
            }
            return DbType(
                dataIdMethod = dataIdMethod,
                dataIdString = dataIdString,
                propertyPositions = positions,
                entries = entries,
            )
        }
    }
}
