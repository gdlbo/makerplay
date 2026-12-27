package io.github.gdlbo.makerplay.wolfformat

/**
 * Parser for `CommonEvent.dat`: globally defined events with run conditions.
 *
 * Editor-only metadata (argument specifications, cself names, return values)
 * is validated and skipped so malformed files still fail loudly here while
 * keeping only interpreter-relevant fields in the model.
 */
data class CommonEventDat(
    val v3: Boolean,
    val events: List<CommonEvent>,
) {
    data class CommonEvent(
        val id: Int,
        /** 0 call-only, 1 auto start, 2 parallel, 3 parallel always. */
        val runCondition: Int,
        val conditionVariableRaw: Int,
        val conditionValue: Int,
        /** Comparison operator (high nibble): 0 >, 1 >=, 2 ==, 3 <=, 4 <,
         *  5 !=, 6 bitmask. */
        val conditionOperator: Int = 1,
        val title: String,
        val commands: List<EventCommand>,
        val numberArgCount: Int = 0,
        val stringArgCount: Int = 0,
        val numericArgDefaults: List<Int> = emptyList(),
        /** CSelf slot returned to the caller, or -1 when nothing is returned. */
        val returnSelfIndex: Int = -1,
    )

    companion object {
        private const val EVENT_HEADER = 0x8E
        private const val SEPARATOR_ARGS = 0x8F
        private const val SEPARATOR_COLOR = 0x90
        private const val SEPARATOR_CSELF = 0x91
        private const val SEPARATOR_RETURN = 0x92

        fun parse(data: ByteArray): CommonEventDat {
            var lastError: WolfFormatException? = null
            for (candidate in ProProtection.candidates(data, ProFileKind.CommonEvent)) {
                try {
                    return parsePlain(candidate.data)
                } catch (error: WolfFormatException) {
                    lastError = error
                }
            }
            throw lastError ?: WolfFormatException("No unprotected candidate")
        }

        private fun parsePlain(data: ByteArray): CommonEventDat {
            val data = WolfContainer.stripNoticePrefix(data)
            val reader = BoundedReader(data)
            val v3 = WolfContainer.readStandardDatHeader(reader, tagName = 'C')
            val v35 = (data[10].toInt() and 0xFF) == 0xCC || (data[10].toInt() and 0xFF) == 0x93
            val payload = if (v35) readV35Payload(reader) else reader
            val count = payload.readCount("common event")
            val events = ArrayList<CommonEvent>(count)
            repeat(count) { events.add(readEvent(payload, v3, v35)) }
            if (v35) {
                val footer = payload.readU1()
                if (footer < 0x89) throw WolfFormatException("Invalid v3.5 common event footer 0x${footer.toString(16)}")
            } else {
                WolfContainer.readFooter(payload, WolfContainer.COMMON_EVENT_FOOTERS)
            }
            return CommonEventDat(v3, events)
        }

        private fun readEvent(reader: BoundedReader, v3: Boolean, v35: Boolean): CommonEvent {
            if (reader.readU1() != EVENT_HEADER) {
                throw WolfFormatException("Common event missing header byte")
            }
            val id = reader.readS4()
            if (v35) {
                // Same 11-byte condition block as older revisions: packed
                // mode/operator byte, variable, value, argument counts.
                val conditionBits = reader.readU1()
                val runCondition = conditionBits and 0xF
                if (runCondition !in 0..3) {
                    throw WolfFormatException(
                        "Common event $id has invalid run condition $runCondition",
                    )
                }
                val conditionVariable = reader.readS4()
                val conditionValue = reader.readS4()
                val argumentNumberCount = reader.readU1()
                val argumentStringCount = reader.readU1()
                if (argumentNumberCount > 64 || argumentStringCount > 64) {
                    throw WolfFormatException("Common event $id has too many arguments")
                }
                val title = reader.readString(v3)
                val commands = EventCommand.parseList(reader, v3, v35)
                reader.readString(v3) // editor name
                reader.readString(v3) // memo
                requireSeparator(reader, SEPARATOR_ARGS, "arguments", id)
                return readEventMetadata(
                    reader, v3, id, runCondition, (conditionBits ushr 4) and 0xF,
                    conditionVariable, conditionValue, title, commands,
                    argumentNumberCount, argumentStringCount,
                )
            }
            // One byte of 4-bit fields: operator in the high nibble, run
            // condition in the low nibble.
            val conditionBits = reader.readU1()
            val runCondition = conditionBits and 0xF
            if (runCondition !in 0..3) {
                throw WolfFormatException("Common event $id has invalid run condition $runCondition")
            }
            val conditionVariable = reader.readU4().toInt()
            val conditionValue = reader.readU4().toInt()
            val argumentNumberCount = reader.readU1()
            val argumentStringCount = reader.readU1()
            if (argumentNumberCount > 64 || argumentStringCount > 64) {
                throw WolfFormatException("Common event $id has too many arguments")
            }
            val title = reader.readString(v3)
            val commands = EventCommand.parseList(reader, v3)

            // Trailing editor metadata block.
            reader.skip(5, "common event unknown block") // contents [1,0,0,0,0]
            reader.readString(v3) // memo
            // The oldest alpha records end at the memo with a 0x8E
            // terminator and carry no argument metadata at all.
            val separator = reader.readU1()
            if (separator == EVENT_HEADER) {
                return CommonEvent(
                    id = id,
                    runCondition = runCondition,
                    conditionVariableRaw = conditionVariable,
                    conditionValue = conditionValue,
                    conditionOperator = (conditionBits ushr 4) and 0xF,
                    title = title,
                    commands = commands,
                    numberArgCount = argumentNumberCount,
                    stringArgCount = argumentStringCount,
                    numericArgDefaults = emptyList(),
                    returnSelfIndex = -1,
                )
            }
            if (separator != SEPARATOR_ARGS) {
                throw WolfFormatException(
                    "Common event $id missing 'arguments' separator " +
                        "(expected 0x${SEPARATOR_ARGS.toString(16)}, " +
                        "got 0x${separator.toString(16)})",
                )
            }

            readStringArray(reader, v3) // argument names
            val modePageCount = reader.readCount("special specification mode page")
            repeat(modePageCount) { reader.readU1() } // special specification mode
            val optionStringPageCount = reader.readCount("option string page")
            repeat(optionStringPageCount) { readStringArray(reader, v3) }
            val optionValuePageCount = reader.readCount("option value page")
            repeat(optionValuePageCount) { readU4Array(reader) }
            val numericArgDefaults = readS4Array(reader)

            // Alpha-era records end here: a 0x8F terminator instead of
            // the colour / cself-name / return blocks later editors append.
            val tailSeparator = reader.readU1()
            val returnSelfIndex = if (tailSeparator == SEPARATOR_ARGS) {
                -1
            } else {
                if (tailSeparator != SEPARATOR_COLOR) {
                    throw WolfFormatException(
                        "Common event $id missing 'color' separator " +
                            "(expected 0x${SEPARATOR_COLOR.toString(16)}, " +
                            "got 0x${tailSeparator.toString(16)})",
                    )
                }
                reader.readU4() // color
                repeat(100) { reader.readString(v3) } // cself variable names
                requireSeparator(reader, SEPARATOR_CSELF, "cself", id)
                reader.skip(5, "common event unknown tail")
                requireSeparator(reader, SEPARATOR_RETURN, "return", id)
                reader.readString(v3) // return name
                val index = reader.readS4()
                requireSeparator(reader, SEPARATOR_RETURN, "return end", id)
                index
            }

            return CommonEvent(
                id = id,
                runCondition = runCondition,
                conditionVariableRaw = conditionVariable,
                conditionValue = conditionValue,
                conditionOperator = (conditionBits ushr 4) and 0xF,
                title = title,
                commands = commands,
                numberArgCount = argumentNumberCount,
                stringArgCount = argumentStringCount,
                numericArgDefaults = numericArgDefaults,
                returnSelfIndex = returnSelfIndex,
            )
        }

        private fun readEventMetadata(
            reader: BoundedReader,
            v3: Boolean,
            id: Int,
            runCondition: Int,
            conditionOperator: Int,
            conditionVariable: Int,
            conditionValue: Int,
            title: String,
            commands: List<EventCommand>,
            numberArgCount: Int,
            stringArgCount: Int,
        ): CommonEvent {
            readStringArray(reader, v3)
            val modePageCount = reader.readCount("special specification mode page")
            repeat(modePageCount) { reader.readU1() }
            val optionStringPageCount = reader.readCount("option string page")
            repeat(optionStringPageCount) { readStringArray(reader, v3) }
            val optionValuePageCount = reader.readCount("option value page")
            repeat(optionValuePageCount) { readU4Array(reader) }
            val numericArgDefaults = readS4Array(reader)
            requireSeparator(reader, SEPARATOR_COLOR, "color", id)
            reader.readU4()
            repeat(100) { reader.readString(v3) }
            requireSeparator(reader, SEPARATOR_CSELF, "cself", id)
            reader.readString(v3)
            val returnSeparator = reader.readU1()
            val returnSelfIndex = if (returnSeparator == SEPARATOR_RETURN) {
                reader.readString(v3)
                val value = reader.readS4()
                requireSeparator(reader, SEPARATOR_RETURN, "return end", id)
                value
            } else if (returnSeparator == SEPARATOR_CSELF) {
                -1
            } else {
                throw WolfFormatException("Common event $id has invalid return separator")
            }
            return CommonEvent(
                id, runCondition, conditionVariable, conditionValue,
                conditionOperator, title, commands,
                numberArgCount, stringArgCount, numericArgDefaults, returnSelfIndex,
            )
        }

        private fun readV35Payload(reader: BoundedReader): BoundedReader {
            val decompressedSize = reader.readU4().toInt()
            val compressedSize = reader.readU4().toInt()
            if (decompressedSize < 0 || compressedSize < 0 || compressedSize > reader.remaining) {
                throw WolfFormatException("Invalid v3.5 common event compression header")
            }
            val compressed = reader.readBytes(compressedSize, "v3.5 common event payload")
            return BoundedReader(WolfLz4.decompress(compressed, decompressedSize))
        }

        private fun requireSeparator(reader: BoundedReader, expected: Int, what: String, eventId: Int) {
            val actual = reader.readU1()
            if (actual != expected) {
                throw WolfFormatException(
                    "Common event $eventId missing '$what' separator " +
                        "(expected 0x${expected.toString(16)}, got 0x${actual.toString(16)})",
                )
            }
        }

        private fun readStringArray(reader: BoundedReader, v3: Boolean): List<String> {
            val count = reader.readCount("string array")
            val strings = ArrayList<String>(count)
            repeat(count) { strings.add(reader.readString(v3)) }
            return strings
        }

        private fun readU4Array(reader: BoundedReader): List<Int> {
            val count = reader.readCount("u4 array")
            val values = ArrayList<Int>(count)
            repeat(count) { values.add(reader.readS4()) }
            return values
        }

        private fun readS4Array(reader: BoundedReader): List<Int> {
            val count = reader.readCount("s4 array")
            val values = ArrayList<Int>(count)
            repeat(count) { values.add(reader.readS4()) }
            return values
        }
    }
}
