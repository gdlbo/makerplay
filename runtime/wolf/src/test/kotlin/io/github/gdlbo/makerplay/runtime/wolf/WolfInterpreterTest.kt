package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.CommonEventDat
import io.github.gdlbo.makerplay.wolfformat.EventCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Milestone-6 contract: the interpreter covers each vertical slice, exercised
 * here against synthetic fixture events built from EventCommand's model.
 */
class WolfInterpreterTest {

    // --- fixture helpers ----------------------------------------------------

    private fun cmd(
        type: Int,
        params: List<Int> = emptyList(),
        strings: List<String> = emptyList(),
        depth: Int = 0,
    ) = EventCommand(
        paramCount = if (type == 0) 0 else params.size + 1,
        commandType = type,
        params = params.toIntArray(),
        branchDepth = depth,
        strings = strings,
        route = null,
    )

    private class RecordingHost : WolfInterpreter.Host {
        val messages = mutableListOf<String>()
        val choices = mutableListOf<List<String>>()
        val sounds = mutableListOf<EventCommand>()
        val pictures = mutableListOf<EventCommand>()
        val screenEffects = mutableListOf<EventCommand>()
        val teleports = mutableListOf<Triple<Int, Int, Int>>()
        val saves = mutableListOf<Int>()
        val loads = mutableListOf<Int>()
        val unhandled = mutableListOf<EventCommand>()
        val moves = mutableListOf<EventCommand>()
        val database = mutableListOf<EventCommand>()
        val parties = mutableListOf<EventCommand>()
        val mapEffects = mutableListOf<EventCommand>()
        val scrolls = mutableListOf<EventCommand>()
        val effects = mutableListOf<EventCommand>()
        val chipChanges = mutableListOf<EventCommand>()
        val banInput = mutableListOf<Boolean>()
        val autoInputs = mutableListOf<EventCommand>()
        var returnToTitle = 0
        var endGames = 0
        var keyWaitPolls = 0
        var keyWaitResult = true
        var keyPollResult: Int = 0
        var keyConsumed = 0
        var moveFinished = true
        val stopNonPicture = mutableListOf<Boolean>()
        val moveDuringEvent = mutableListOf<Boolean>()
        val mapEventCalls = mutableListOf<Pair<Int, Boolean>>()

        override fun onMessage(text: String) { messages.add(text) }
        override fun onChoices(options: List<String>) { choices.add(options) }
        override fun onSound(command: EventCommand) { sounds.add(command) }
        override fun onPicture(command: EventCommand) { pictures.add(command) }
        override fun onScreenEffect(command: EventCommand) { screenEffects.add(command) }
        override fun onTeleport(mapId: Int, tileX: Int, tileY: Int) {
            teleports.add(Triple(mapId, tileX, tileY))
        }
        override fun onTeleportTarget(mapId: Int, tileX: Int, tileY: Int, target: Int) {
            teleports.add(Triple(mapId, tileX, tileY))
        }
        override fun onSave(slot: Int): Boolean { saves.add(slot); return true }
        override fun onLoad(slot: Int): Boolean { loads.add(slot); return true }
        override fun onUnhandled(command: EventCommand) { unhandled.add(command) }
        override fun onMove(command: EventCommand) { moves.add(command) }
        override fun onMoveFinished(): Boolean = moveFinished
        override fun onDatabase(command: EventCommand) { database.add(command) }
        override fun onParty(command: EventCommand) { parties.add(command) }
        override fun onMapEffect(command: EventCommand) { mapEffects.add(command) }
        override fun onScroll(command: EventCommand) { scrolls.add(command) }
        override fun onEffect(command: EventCommand) { effects.add(command) }
        override fun onChipChange(command: EventCommand) { chipChanges.add(command) }
        override fun onBanInput(banned: Boolean) { banInput.add(banned) }
        override fun onAutoInput(command: EventCommand) { autoInputs.add(command) }
        override fun onReturnToTitle() { returnToTitle++ }
        override fun onEndGame() { endGames++ }
        override fun onKeyWait(command: EventCommand): Boolean {
            keyWaitPolls++
            return keyWaitResult
        }
        override fun onKeyPoll(): Int = keyPollResult
        override fun onKeyConsumed() { keyConsumed++ }
        val deletedFiles = mutableListOf<String>()
        override fun onDeleteFile(name: String): Boolean {
            deletedFiles.add(name)
            return name.endsWith(".sav")
        }
        var pointer: Pair<Int, Int>? = null
        val hovered = mutableListOf<Int>()
        override fun onPointerPosition(): Pair<Int, Int>? = pointer
        override fun onPictureAt(x: Int, y: Int, firstSlot: Int, count: Int): Int {
            hovered.add(firstSlot + count + x * 0 + y * 0)
            return if (pointer != null && count > 0) count - 1 else -1
        }
        var heldKeyboard: List<Int> = emptyList()
        override fun onCharacterQuery(target: Int, field: Int): Int = target * 100 + field
        override fun onPositionQuery(field: Int, x: Int, y: Int): Int =
            field * 1000 + x * 10 + y
        override fun onPictureQuery(slot: Int, field: Int): Int = slot * 10 + field
        override fun onOtherQuery(field: Int): Int = 1000 + field
        override fun onStopNonPicture(stopped: Boolean) { stopNonPicture.add(stopped) }
        override fun onMoveDuringEvent(enabled: Boolean) { moveDuringEvent.add(enabled) }
        override fun onCallMapEvent(eventId: Int, reserve: Boolean): Boolean {
            mapEventCalls.add(eventId to reserve)
            return true
        }
        val proFeatures = mutableListOf<EventCommand>()
        override fun onProFeature(command: EventCommand) { proFeatures.add(command) }
        val unsupportedSubforms = mutableListOf<String>()
        override fun onUnsupportedSubform(what: String) { unsupportedSubforms.add(what) }
        val textFiles = mutableMapOf<String, String>()
        val writtenFiles = mutableListOf<Pair<String, String>>()
        var directoryExists = false
        override fun onDirectoryExists(name: String): Boolean = directoryExists
        override fun onReadTextFile(name: String): String? = textFiles[name]
        override fun onWriteTextFile(name: String, content: String): Boolean {
            writtenFiles.add(name to content)
            return true
        }
        override fun onListDirectory(name: String): List<String>? =
            if (name == "Save") listOf("a.sav", "b.txt") else null
        var forceInterrupts = 0
        override fun onForceInterruptMain() { forceInterrupts++ }
        override fun onKeyboardPoll(specific: Int?): Int = when {
            specific != null -> if (specific in heldKeyboard) specific else 0
            else -> heldKeyboard.firstOrNull() ?: 0
        }
    }

    private fun host() = RecordingHost()

    // --- message slice ------------------------------------------------------

    @Test
    fun messageShowsTextAndBlocksUntilAdvanced() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(101, strings = listOf("こんにちは")), cmd(101, strings = listOf("次"))))
        interpreter.tick()
        assertEquals(listOf("こんにちは"), h.messages)
        assertTrue(interpreter.isBlocked())
        // Second message does not run until advance().
        interpreter.tick()
        assertEquals(1, h.messages.size)
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        assertEquals(2, h.messages.size)
        interpreter.advance()
        interpreter.tick()
        assertTrue(interpreter.finished)
    }

    // --- choices slice ------------------------------------------------------

    @Test
    fun choicesPresentOptionsAndRouteToSelectedCase() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(102, strings = listOf("はい", "いいえ")),
                cmd(401, params = listOf(0), depth = 1),          // case "はい"
                cmd(101, strings = listOf("YES"), depth = 1),
                cmd(499, depth = 1),
                cmd(401, params = listOf(1), depth = 1),          // case "いいえ"
                cmd(101, strings = listOf("NO"), depth = 1),
                cmd(499, depth = 1),
            ),
        )
        interpreter.tick()
        assertEquals(listOf(listOf("はい", "いいえ")), h.choices)
        interpreter.choose(1)
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("NO"), h.messages.filter { it == "NO" })
        assertFalse(h.messages.contains("YES"))
    }

    @Test
    fun choiceCancelCaseRoutesWhenCancelledFlagSet() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(102, strings = listOf("A", "B")),
                cmd(402, params = listOf(-1), depth = 1),         // cancel case
                cmd(101, strings = listOf("CANCELLED"), depth = 1),
                cmd(499, depth = 1),
            ),
        )
        interpreter.tick()
        interpreter.choose(index = 5) // out of range → cancel routing
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("CANCELLED"), h.messages)
    }

    // --- variables / switches slice ------------------------------------------

    @Test
    fun setVariableAssignsAndOperates() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(121, params = listOf(10, 42, 0)),   // v10 = 42
                cmd(121, params = listOf(10, 8, 0, 0x100)), // v10 += 8
                cmd(121, params = listOf(11, 3, 0, 0x200)), // v11 -= 3 → -3
            ),
        )
        interpreter.tick()
        assertEquals(50, interpreter.variables[10])
        assertEquals(-3, interpreter.variables[11])
        assertEquals(0, h.unhandled.size)
    }

    @Test
    fun setVariableRangeAppliesToConsecutiveVariables() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // A scaled x/y/width/height block divided back by ten in one
        // command: bit 16 plus a fifth parameter covers three further
        // variables.
        for ((key, value) in listOf(22 to 600, 23 to 1080, 24 to 11600, 25 to 1440, 26 to 7)) {
            interpreter.variables[-1_000_000 - key] = value
        }
        interpreter.start(listOf(cmd(121, params = listOf(1_600_022, 10, 0, 0x1_0400, 3))))
        interpreter.tick()
        assertEquals(60, interpreter.variables[-1_000_022])
        assertEquals(108, interpreter.variables[-1_000_023])
        assertEquals(1160, interpreter.variables[-1_000_024])
        assertEquals(144, interpreter.variables[-1_000_025])
        assertEquals(7, interpreter.variables[-1_000_026])
    }

@Test
    fun setVariableBitwiseShiftSqrtAndLowBits() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[20] = 2_000_021
        interpreter.variables[21] = 77
        interpreter.variables[22] = 2_000_023
        interpreter.variables[23] = 55
        interpreter.start(
            listOf(
                cmd(121, params = listOf(1, 0b1100, 0b1010, 0x7000)), // OR = 14
                cmd(121, params = listOf(2, 0b1100, 0b1010, 0x8000)), // XOR = 6
                cmd(121, params = listOf(3, 3, 4, 0x9000)), // 3 shl 4 = 48
                cmd(121, params = listOf(4, -64, -2, 0x9000)), // -64 shr 2 = -16
                cmd(121, params = listOf(5, 1, 40, 0x9000)), // past width = 0
                cmd(121, params = listOf(6, 144, 0, 0x0C00)), // sqrt = 12
                cmd(121, params = listOf(7, -9, 0, 0x0C00)), // sqrt negative = 0
                cmd(121, params = listOf(8, 5, 5, 0x0900)), // assign 9 + add = set 10
                cmd(121, params = listOf(9, 999_999, 999_999, 0x0001)), // clamp sum
                cmd(121, params = listOf(10, 2_000_021, 0, 0x0004)), // literal
                cmd(121, params = listOf(11, 2_000_020, 0, 0x0020)), // indirect lhs
                cmd(121, params = listOf(2_000_022, 33, 0, 0x0010)), // indirect dest
                cmd(121, params = listOf(12, 1, 1, 0xA000)), // unknown calc
                cmd(121, params = listOf(13, 1, 1, 0x0D00)), // unknown assign
                cmd(121, params = listOf(12, 1, 1, 0xA000)), // reported once
            ),
        )
        interpreter.tick()
        assertEquals(14, interpreter.variables[1])
        assertEquals(6, interpreter.variables[2])
        assertEquals(48, interpreter.variables[3])
        assertEquals(-16, interpreter.variables[4])
        assertEquals(0, interpreter.variables[5])
        assertEquals(12, interpreter.variables[6])
        assertEquals(0, interpreter.variables[7])
        assertEquals(10, interpreter.variables[8])
        assertEquals(999_999, interpreter.variables[9])
        assertEquals(2_000_021, interpreter.variables[10])
        assertEquals(77, interpreter.variables[11])
        assertEquals(33, interpreter.variables[23])
        assertNull(interpreter.variables[12])
        assertNull(interpreter.variables[13])
        assertEquals(
            listOf("121 calculation 10", "121 assignment 13"),
            h.unsupportedSubforms,
        )
    }

    @Test
    fun setStringLineSliceAndFileOperations() {
        val h = host()
        h.directoryExists = true
        h.textFiles["Save/note.txt"] = "file body"
        val interpreter = WolfInterpreter(h)
        interpreter.strings[1] = "alpha\nbeta"
        interpreter.strings[2] = "key=value;rest"
        interpreter.strings[6] = "a;rest"
        interpreter.variables[30] = 3_000_031
        interpreter.start(
            listOf(
                cmd(122, params = listOf(3_000_003, 0x0201, 3_000_001)),
                cmd(122, params = listOf(3_000_002, 0x0A00), strings = listOf("=")),
                cmd(122, params = listOf(3_000_006, 0x0B00), strings = listOf(";")),
                cmd(122, params = listOf(3_000_007, 0x0A00), strings = listOf("?")),
                cmd(122, params = listOf(3_000_008, 0x0500), strings = listOf("Save/note.txt")),
                cmd(122, params = listOf(3_000_009, 0x0500), strings = listOf("Save/absent.txt")),
                cmd(
                    122,
                    params = listOf(3_000_010, 0x0600),
                    strings = listOf("Save/out.txt", "written"),
                ),
                cmd(122, params = listOf(3_000_011, 0x0700), strings = listOf("Save")),
                cmd(122, params = listOf(3_000_012, 0x0700), strings = listOf("Nowhere")),
                cmd(122, params = listOf(3_000_013), strings = listOf("<<GET_DIRECTORY_EXIST>>Save")),
                cmd(122, params = listOf(2_000_030, 0x10), strings = listOf("indirect")),
                cmd(122, params = listOf(3_000_003, 0x0C00), strings = listOf("nope")),
            ),
        )
        interpreter.tick()
        assertEquals("alpha", interpreter.strings[3])
        assertEquals("alpha\nbeta", interpreter.strings[1])
        assertEquals("key", interpreter.strings[2])
        assertEquals("rest", interpreter.strings[6])
        assertEquals("<<NotFound>>", interpreter.strings[7])
        assertEquals("file body", interpreter.strings[8])
        assertEquals("<NoFile>", interpreter.strings[9])
        assertEquals("1", interpreter.strings[10])
        assertEquals(listOf("Save/out.txt" to "written"), h.writtenFiles)
        assertEquals("a.sav\nb.txt", interpreter.strings[11])
        assertEquals("<NoFile>", interpreter.strings[12])
        assertEquals("1", interpreter.strings[13])
        assertEquals("indirect", interpreter.strings[31])
        assertEquals(listOf("122 operation 12"), h.unsupportedSubforms)
    }

    @Test
    fun setVariableExUnknownKindAndOwnedFields() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[1] = 41
        interpreter.start(
            listOf(
                cmd(124, params = listOf(1, 0x5000, 7, 7)), // kind 5: 0
                cmd(124, params = listOf(2, 0x3000, 17)), // common id: none
                cmd(124, params = listOf(3, 0x3000, 1)), // host other field 1
                cmd(124, params = listOf(4, 0x0C00, 0)), // kind 0, sqrt assign
            ),
        )
        interpreter.tick()
        assertEquals(0, interpreter.variables[1])
        assertEquals(-1, interpreter.variables[2])
        assertEquals(1001, interpreter.variables[3])
        assertEquals(0, interpreter.variables[4])
        assertEquals(listOf("124 kind 5", "124 kind 0"), h.unsupportedSubforms)
    }

    @Test
    fun setStringStoresValue() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(122, params = listOf(5), strings = listOf("モノクロ"))))
        interpreter.tick()
        assertEquals("モノクロ", interpreter.strings[5])
    }

    @Test
    fun setVariableRunAssignsConsecutiveSlots() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // The fifth parameter counts further variables past the first.
        for (key in listOf(21, 22, 23, 24)) interpreter.variables[-1_000_000 - key] = 60
        interpreter.start(
            listOf(cmd(121, params = listOf(1_600_021, 0, 0, 65536, 2))),
        )
        interpreter.tick()
        assertEquals(0, interpreter.variables[-1_000_021])
        assertEquals(0, interpreter.variables[-1_000_022])
        assertEquals(0, interpreter.variables[-1_000_023])
        assertEquals(60, interpreter.variables[-1_000_024])
    }

    @Test
    fun setStringAppendCopyAndCutForms() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.strings[-1_000_005] = "30"
        interpreter.start(
            listOf(
                cmd(122, params = listOf(1_600_008, 1025, 1_600_005)),
                cmd(122, params = listOf(1_600_008, 256), strings = listOf("!")),
                cmd(122, params = listOf(1_600_009, 1, 1_600_005)),
            ),
        )
        interpreter.tick()
        assertEquals("3!", interpreter.strings[-1_000_008])
        assertEquals("0", interpreter.strings[-1_000_005])
        assertEquals("0", interpreter.strings[-1_000_009])
    }

    // --- condition branch slice ----------------------------------------------

    @Test
    fun numberConditionTakesBranchWhenSatisfied() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[3] = 10
        interpreter.start(
            listOf(
                cmd(111, params = listOf(1, 3, 10, 2)), // if v3 == 10
                cmd(101, strings = listOf("EQUAL"), depth = 1),
                cmd(499, depth = 1),
                cmd(101, strings = listOf("AFTER")),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("EQUAL", "AFTER"), h.messages)
    }

    @Test
    fun numberConditionSkipsBodyWhenNotSatisfied() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[3] = 5
        interpreter.start(
            listOf(
                cmd(111, params = listOf(1, 3, 10, 2)), // if v3 == 10
                cmd(101, strings = listOf("EQUAL"), depth = 1),
                cmd(499, depth = 1),
                cmd(101, strings = listOf("AFTER")),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        interpreter.tick()
        assertEquals(listOf("AFTER"), h.messages)
    }

    @Test
    fun numberConditionResolvesStringVariableOperand() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.strings[1] = "200"
        interpreter.start(
            listOf(
                cmd(111, params = listOf(17, 3_000_001, 1, 3)), // if s1 <= 1
                cmd(101, strings = listOf("LOW"), depth = 1),
                cmd(499, depth = 1),
                cmd(101, strings = listOf("AFTER")),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        interpreter.tick()
        assertEquals(listOf("AFTER"), h.messages)
    }

    @Test
    fun stringConditionComparesStoredStrings() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.strings[2] = "モノクロ"
        interpreter.start(
            listOf(
                cmd(112, params = listOf(1, 3_000_002), strings = listOf("モノクロ"), depth = 1),
                cmd(401, params = listOf(1)),
                cmd(101, strings = listOf("MATCH"), depth = 1),
                cmd(499, depth = 1),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        interpreter.tick()
        assertEquals(listOf("MATCH"), h.messages)
    }

    // --- wait slice ------------------------------------------------------------

    @Test
    fun waitBlocksForConfiguredFramesThenResumes() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(180, params = listOf(3)),
                cmd(101, strings = listOf("done")),
            ),
        )
        interpreter.tick()
        val blocking = interpreter.currentBlocking()
        assertTrue(blocking is WolfInterpreter.Blocking.Wait)
        interpreter.tick() // remaining 2
        interpreter.tick() // remaining 1
        assertTrue(interpreter.isBlocked())
        interpreter.tick() // resumes and immediately hits the message
        val message = interpreter.currentBlocking()
        assertTrue(message is WolfInterpreter.Blocking.Message)
        interpreter.advance()
        interpreter.tick()
        assertEquals(listOf("done"), h.messages)
        assertFalse(interpreter.isBlocked())
    }

    @Test
    fun movieLengthWaitIsNotTruncated() {
        // A 60-second opening video at 60 fps is waited out as 3600 frames;
        // truncating that would erase the video a minute early.
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(180, params = listOf(3600)),
                cmd(101, strings = listOf("done")),
            ),
        )
        interpreter.tick()
        val blocking = interpreter.currentBlocking()
        assertTrue(blocking is WolfInterpreter.Blocking.Wait)
        assertEquals(3600, (blocking as WolfInterpreter.Blocking.Wait).remainingTicks)
    }

    @Test
    fun absurdWaitIsStillBounded() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(180, params = listOf(Int.MAX_VALUE))))
        interpreter.tick()
        val blocking = interpreter.currentBlocking()
        assertTrue(blocking is WolfInterpreter.Blocking.Wait)
        assertEquals(
            WolfInterpreter.MAX_WAIT_FRAMES,
            (blocking as WolfInterpreter.Blocking.Wait).remainingTicks,
        )
    }

    // --- teleport slice ---------------------------------------------------------

    @Test
    fun teleportNotifiesHostWithMapAndPosition() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(130, params = listOf(7, 12, 34))))
        interpreter.tick()
        assertEquals(listOf(Triple(7, 12, 34)), h.teleports)
    }

    @Test
    fun v35TeleportUsesFourthParameterAsDestinationMap() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(130, params = listOf(-1, 12, 34, 7, 0))))
        interpreter.tick()
        assertEquals(listOf(Triple(7, 12, 34)), h.teleports)
    }

    // --- sound / picture / screen effect slices ---------------------------------

    @Test
    fun soundPictureAndScreenEffectHooksFire() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(140, params = listOf(1)),
                cmd(150, params = listOf(3)),
                cmd(151, params = listOf(9)),
            ),
        )
        interpreter.tick()
        assertEquals(1, h.sounds.size)
        assertEquals(1, h.pictures.size)
        assertEquals(1, h.screenEffects.size)
        assertEquals(0, h.unhandled.size)
    }

    @Test
    fun loadPictureCustomResolvesStringAndSelfVariableFileNames() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(122, params = listOf(3_000_005), strings = listOf("SystemFile/title.jpg")),
                cmd(122, params = listOf(1_600_006), strings = listOf("SystemFile/logo.png")),
                cmd(152, params = listOf(0, 20, 3_000_005, 0, 1, 1, 255, 30, 40)),
                cmd(152, params = listOf(0, 21, 1_600_006, 0, 1, 1, 255, 50, 60)),
            ),
        )

        interpreter.tick()

        assertEquals(2, h.pictures.size)
        assertEquals(150, h.pictures[0].commandType)
        assertEquals(listOf("SystemFile/title.jpg"), h.pictures[0].strings)
        assertEquals(listOf("SystemFile/logo.png"), h.pictures[1].strings)
        assertEquals(20, h.pictures[0].params[1])
        assertEquals(30, h.pictures[0].params[7])
        assertEquals(40, h.pictures[0].params[8])
    }

    // --- save / load slices -------------------------------------------------------

    @Test
    fun saveAndLoadCommandsReachHostSlots() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(222, params = listOf(2)),
                cmd(221, params = listOf(2)),
            ),
        )
        interpreter.tick()
        assertEquals(listOf(2), h.saves)
        assertEquals(listOf(2), h.loads)
    }

    @Test
    fun namedStringFieldRoundTripsThroughHost() {
        val fields = HashMap<Pair<String, Int>, String>()
        val h = object : WolfInterpreter.Host {
            override fun onMessage(text: String) = Unit
            override fun onChoices(options: List<String>) = Unit
            override fun onWriteSaveString(name: String, field: Int, value: String): Boolean {
                fields[name to field] = value
                return true
            }
            override fun onReadSaveString(name: String, field: Int): String =
                fields[name to field].orEmpty()
        }
        val interpreter = WolfInterpreter(h)
        interpreter.strings[4] = "Save/System.sav"
        interpreter.strings[1] = "主人公"
        interpreter.start(
            listOf(
                cmd(222, params = listOf(3_000_001, 3_000_004, 3_000_009, 0)),
                cmd(221, params = listOf(3_000_002, 3_000_004, 3_000_009, 0)),
            ),
        )
        interpreter.tick()
        assertEquals("主人公", fields["Save/System.sav" to 3_000_009])
        assertEquals("主人公", interpreter.strings[2])
    }

    @Test
    fun saveFieldFormsAddressSlotsByNumberAndLiteral() {
        val fields = HashMap<Pair<String, Int>, Int>()
        val h = object : WolfInterpreter.Host {
            override fun onMessage(text: String) = Unit
            override fun onChoices(options: List<String>) = Unit
            override fun onWriteSaveNumber(name: String, field: Int, value: Int): Boolean {
                fields[name to field] = value
                return true
            }
            override fun onReadSaveNumber(name: String, field: Int): Int =
                fields[name to field] ?: 0
        }
        val interpreter = WolfInterpreter(h)
        // The basic system's load screen probes Sys24 through the
        // CSelf holding the slot number; gallery flags use a
        // literal slot.
        interpreter.variables[-1_000_012] = 1
        fields["Save/SaveData01.sav" to 9_000_024] = 1
        fields["Save/SaveData45.sav" to 1_152_005_000] = 7
        interpreter.start(
            listOf(
                // The save screen builds the packed database field it
                // probes with a literal left operand (packed bit 2).
                cmd(121, params = listOf(1_600_062, 1_100_000_000, 0, 4)),
                cmd(121, params = listOf(1_600_062, 1_000_000, 1_600_012, 8452)),
                cmd(221, params = listOf(1_600_013, 1_600_012, 9_000_024, 0)),
                cmd(221, params = listOf(1_600_050, 45, 1_152_005_000, 0)),
                cmd(222, params = listOf(1, 45, 1_152_000_000, 0)),
            ),
        )
        interpreter.tick()
        assertEquals(1_101_000_000, interpreter.variables[-1_000_062])
        assertEquals(1, interpreter.variables[-1_000_013])
        assertEquals(7, interpreter.variables[-1_000_050])
        assertEquals(1, fields["Save/SaveData45.sav" to 1_152_000_000])
    }

    @Test
    fun nameEntryBlocksUntilSubmitted() {
        val h = object : WolfInterpreter.Host {
            override fun onMessage(text: String) = Unit
            override fun onChoices(options: List<String>) = Unit
            override fun onStringInput(maxLength: Int, current: String): String? = null
        }
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(122, params = listOf(3_000_001, 8195, 4)),
                cmd(122, params = listOf(3_000_002), strings = listOf("done")),
            ),
        )
        interpreter.tick()
        val blocking = interpreter.currentBlocking()
        assertTrue(blocking is WolfInterpreter.Blocking.StringInput)
        assertEquals(4, (blocking as WolfInterpreter.Blocking.StringInput).maxLength)
        assertNull(interpreter.strings[2])
        interpreter.submitStringInput("Heroine")
        interpreter.tick()
        assertEquals("Hero", interpreter.strings[1])
        assertEquals("done", interpreter.strings[2])
    }

    // --- common event slices --------------------------------------------------------

    @Test
    fun commonEventByIdRunsItsCommands() {
        val h = host()
        val common = mapOf(15 to listOf(cmd(101, strings = listOf("COMMON!"))))
        val interpreter = WolfInterpreter(h, commonEvents = common)
        interpreter.start(
            listOf(
                cmd(210, params = listOf(15)),
                cmd(101, strings = listOf("after")),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        interpreter.advance()
        assertEquals(listOf("COMMON!", "after"), h.messages)
    }

    @Test
    fun commonEventByIdResolvesV35Namespace() {
        val h = host()
        val interpreter = WolfInterpreter(
            h,
            commonEvents = mapOf(15 to listOf(cmd(101, strings = listOf("NAMESPACED")))),
        )
        interpreter.start(listOf(cmd(210, params = listOf(600_015))))
        interpreter.tick()
        assertEquals(listOf("NAMESPACED"), h.messages)
    }

    @Test
    fun commonEventByNameResolvesThroughNameTable() {
        val h = host()
        val byName = mapOf("オープニング" to listOf(cmd(101, strings = listOf("OP"))))
        val interpreter = WolfInterpreter(h, commonEventsByName = byName)
        interpreter.start(listOf(cmd(300, strings = listOf("オープニング"))))
        interpreter.tick()
        interpreter.advance()
        assertEquals(listOf("OP"), h.messages)
    }


    private fun definition(
        id: Int,
        title: String,
        commands: List<EventCommand>,
        numberArgCount: Int = 0,
        stringArgCount: Int = 0,
        numericArgDefaults: List<Int> = emptyList(),
        returnSelfIndex: Int = -1,
    ) = CommonEventDat.CommonEvent(
        id = id,
        runCondition = 0,
        conditionVariableRaw = 2_000_000,
        conditionValue = 0,
        conditionOperator = 2,
        title = title,
        commands = commands,
        numberArgCount = numberArgCount,
        stringArgCount = stringArgCount,
        numericArgDefaults = numericArgDefaults,
        returnSelfIndex = returnSelfIndex,
    )

    private fun interpreterWith(
        h: RecordingHost,
        definitions: List<CommonEventDat.CommonEvent>,
        parallel: Boolean = false,
    ) = WolfInterpreter(
        h,
        commonEvents = definitions.associate { it.id to it.commands },
        commonEventsByName = definitions.associate { it.title to it.commands },
        commonEventDefinitions = definitions,
        parallelContext = parallel,
    )

    @Test
    fun stringArgumentsDefaultsAndNumericReturnUseCselfSlots() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(
                definition(
                    7,
                    "args",
                    listOf(
                        cmd(121, params = listOf(2_000_001, 1_600_000, 0, 0)),
                        cmd(121, params = listOf(2_000_002, 1_600_001, 0, 0)),
                        cmd(101, strings = listOf("""\cself[5]""")),
                        cmd(121, params = listOf(1_600_010, 77, 0, 0)),
                    ),
                    numberArgCount = 2,
                    stringArgCount = 1,
                    numericArgDefaults = listOf(10, 20),
                    returnSelfIndex = 10,
                ),
            ),
        )
        interpreter.variables[-1_000_000] = 111
        interpreter.variables[-1_000_001] = 222
        interpreter.strings[-1_000_005] = "caller"
        interpreter.strings[0] = "hello"
        interpreter.start(
            listOf(cmd(210, params = listOf(500_007, 0x0100_0011, 42, 3_000_000, 1_600_001))),
        )
        interpreter.tick()
        assertEquals(listOf("hello"), h.messages)
        interpreter.advance()
        interpreter.tick()
        assertEquals(42, interpreter.variables[1])
        assertEquals(20, interpreter.variables[2])
        assertEquals(111, interpreter.variables[-1_000_000])
        assertEquals(77, interpreter.variables[-1_000_001])
        assertEquals("caller", interpreter.strings[-1_000_005])
    }

    @Test
    fun stringReturnIsWrittenAfterCallerBankIsRestored() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(
                definition(
                    8,
                    "string return",
                    listOf(cmd(122, params = listOf(1_600_005), strings = listOf("result"))),
                    returnSelfIndex = 5,
                ),
            ),
        )
        interpreter.strings[-1_000_005] = "caller"
        interpreter.strings[1] = "old"
        interpreter.start(listOf(cmd(210, params = listOf(8, 0x0100_0000, 3_000_001))))
        interpreter.tick()
        assertEquals("result", interpreter.strings[1])
        assertEquals("caller", interpreter.strings[-1_000_005])
    }

    @Test
    fun variableTargetCanCallCommonOrMapEvent() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(
                definition(
                    7,
                    "target",
                    listOf(cmd(121, params = listOf(2_000_003, 9, 0, 0))),
                ),
            ),
        )
        interpreter.variables[-1_000_010] = 500_007
        interpreter.variables[-1_000_011] = 12
        interpreter.start(
            listOf(
                cmd(210, params = listOf(1_600_010, 0)),
                cmd(210, params = listOf(1_600_011, 0)),
            ),
        )
        interpreter.tick()
        assertEquals(9, interpreter.variables[3])
        assertEquals(listOf(12 to false), h.mapEventCalls)
    }

    @Test
    fun relativeCallUsesCurrentCommonEvent() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(
                definition(9, "wrong", listOf(cmd(101, strings = listOf("wrong")))),
                definition(10, "current", listOf(cmd(210, params = listOf(600_101, 0)))),
                definition(11, "next", listOf(cmd(101, strings = listOf("next")))),
            ),
        )
        assertTrue(interpreter.startCommonEvent(10))
        interpreter.tick()
        assertEquals(listOf("next"), h.messages)
    }

    @Test
    fun nameCallExpandsNameAndLaterDuplicatesWin() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(
                definition(1, "duplicate", listOf(cmd(101, strings = listOf("first")))),
                definition(2, "duplicate", listOf(cmd(101, strings = listOf("second")))),
                definition(3, "dynamic", listOf(cmd(101, strings = listOf("dynamic")))),
            ),
        )
        interpreter.strings[-1_000_005] = "dynamic"
        interpreter.start(
            listOf(
                cmd(300, params = listOf(0, 0), strings = listOf("duplicate")),
                cmd(300, params = listOf(0, 0), strings = listOf("""\cself[5]""")),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("second", "dynamic"), h.messages)
    }

    @Test
    fun commonEventSelfVariablesPersistAcrossCalls() {
        val h = host()
        val event = definition(
            12,
            "stored",
            listOf(
                cmd(121, params = listOf(2_000_020, 1_600_003, 0, 0)),
                cmd(121, params = listOf(2_000_021, 1_600_000, 0, 0)),
                cmd(121, params = listOf(1_600_003, 99, 0, 0)),
                cmd(122, params = listOf(1_600_006), strings = listOf("stored")),
            ),
            numberArgCount = 1,
        )
        val store = mutableMapOf(
            12 to (
                mutableMapOf(-1_000_000 to 5, -1_000_003 to 41) to
                    mutableMapOf(-1_000_006 to "seed")
                ),
        )
        val interpreter = WolfInterpreter(
            h,
            commonEvents = mapOf(event.id to event.commands),
            commonEventDefinitions = listOf(event),
            commonSelfStore = store,
        )
        interpreter.variables[-1_000_003] = 123
        interpreter.start(listOf(cmd(210, params = listOf(500_012, 1, 7))))
        interpreter.tick()
        assertEquals(41, interpreter.variables[20])
        assertEquals(7, interpreter.variables[21])
        assertEquals(123, interpreter.variables[-1_000_003])
        assertEquals(7, store[12]?.first?.get(-1_000_000))
        assertEquals(99, store[12]?.first?.get(-1_000_003))
        assertEquals("stored", store[12]?.second?.get(-1_000_006))

        interpreter.start(listOf(cmd(210, params = listOf(500_012, 1, 8))))
        interpreter.tick()
        assertEquals(99, interpreter.variables[20])
        assertEquals(8, interpreter.variables[21])

        interpreter.start(listOf(cmd(211, params = listOf(500_012, 1, 9))))
        interpreter.tick()
        interpreter.tick()
        assertEquals(99, interpreter.variables[20])
        assertEquals(9, interpreter.variables[21])
    }

    @Test
    fun reservedCommonEventsRunInOrderAfterRootEvent() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(
                definition(1, "one", listOf(cmd(101, strings = listOf("reserved one")))),
                definition(2, "two", listOf(cmd(101, strings = listOf("reserved two")))),
            ),
        )
        interpreter.start(
            listOf(
                cmd(211, params = listOf(500_001, 0)),
                cmd(211, params = listOf(500_002, 0)),
                cmd(101, strings = listOf("root")),
            ),
        )
        interpreter.tick()
        assertEquals(listOf("root"), h.messages)
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("root", "reserved one"), h.messages)
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("root", "reserved one", "reserved two"), h.messages)
    }

    @Test
    fun parallelReserveIsQueuedForForeground() {
        val h = host()
        val interpreter = interpreterWith(
            h,
            listOf(definition(1, "reserved", listOf(cmd(101, strings = listOf("reserved"))))),
            parallel = true,
        )
        interpreter.start(
            listOf(
                cmd(211, params = listOf(500_001, 0)),
                cmd(121, params = listOf(2_000_004, 6, 0, 0)),
            ),
        )
        interpreter.tick()
        assertEquals(emptyList<String>(), h.messages)
        assertEquals(6, interpreter.variables[4])
        val reserved = interpreter.takeReservedCommonEvents()
        assertEquals(1, reserved.size)
        assertEquals(1, reserved[0].id)
    }

    @Test
    fun stopNonPictureAndMoveDuringEventReachHost() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(177), cmd(231), cmd(178), cmd(230)))
        interpreter.tick()
        assertEquals(listOf(true, false), h.stopNonPicture)
        assertEquals(listOf(false, true), h.moveDuringEvent)
    }

    @Test
    fun messageChoiceAndStringAssignmentExpandLocalTags() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[12] = 5
        interpreter.variables[-1_000_000] = 9
        interpreter.strings[-1_000_005] = "name"
        interpreter.strings[0] = "text"
        interpreter.start(
            listOf(
                cmd(
                    101,
                    strings = listOf("""\v[12] \cself[0] \cself[5] \s[0] \cself[\v[12]]"""),
                ),
                cmd(122, params = listOf(3_000_002), strings = listOf("""\cself[5]-\v[12]""")),
                cmd(102, strings = listOf("""\cself[5]""", "other")),
            ),
        )
        interpreter.tick()
        assertEquals(listOf("5 9 name text name"), h.messages)
        interpreter.advance()
        interpreter.tick()
        interpreter.tick()
        assertEquals("name-5", interpreter.strings[2])
        assertEquals(listOf(listOf("name", "other")), h.choices)
    }

    // --- robustness -------------------------------------------------------------------

    @Test
    fun unknownOpcodesAreReportedAndSkipped() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(9999, params = listOf(1)),
                cmd(101, strings = listOf("still works")),
            ),
        )
        interpreter.tick()
        interpreter.advance()
        assertEquals(1, h.unhandled.size)
        assertEquals(listOf("still works"), h.messages)
    }

    @Test
    fun breakEventStopsExecutionImmediately() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(172),
                cmd(101, strings = listOf("never")),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.finished)
        assertTrue(h.messages.isEmpty())
    }

    // --- operator semantics ---------------------------------------------------------------

    @Test
    fun comparisonOperatorTableMatchesWolfCodes() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        assertTrue(interpreter.compare(5, 0, 4)) // greater than
        assertTrue(interpreter.compare(4, 1, 4)) // greater or equal
        assertTrue(interpreter.compare(4, 2, 4)) // equal
        assertTrue(interpreter.compare(4, 3, 4)) // less or equal
        assertTrue(interpreter.compare(3, 4, 4)) // less than
        assertTrue(interpreter.compare(5, 5, 4)) // not equal
        assertTrue(interpreter.compare(12, 6, 4)) // bitwise and
        assertFalse(interpreter.compare(4, 0, 4))
    }

    // --- control flow: loops, labels, input ---------------------------------

    @Test
    fun loopTimesResolvesVariableReferenceCount() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(121, params = listOf(7, 4)), // v7 = 4
                cmd(179, params = listOf(2_000_007)), // loop 4x = (v7) via var ref
                cmd(101, strings = listOf("tick")),
                cmd(498),
                cmd(101, strings = listOf("after")),
            ),
        )
        // One tick runs the full loop body (messages queue in order); the
        // message at body start blocks, so execute stepwise.
        repeat(4) {
            interpreter.tick()
            interpreter.tick()
            interpreter.advance()
        }
        interpreter.tick()
        interpreter.tick()
        assertEquals(listOf("tick", "tick", "tick", "tick", "after"), h.messages.take(5))
    }

    @Test
    fun loopTimesRunsBodyConfiguredIterations() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // 179 LoopTimes(3); 121 SetVariable(v1, +1); 498 LoopEnd
        interpreter.start(
            listOf(
                cmd(179, params = listOf(3)),
                cmd(121, params = listOf(1, 1, 0, 0x100)),
                cmd(498),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.finished)
        assertEquals(3, interpreter.variables[1])
    }

    @Test
    fun loopTimesRunsMoreThan64Iterations() {
        val interpreter = WolfInterpreter(host())
        interpreter.start(
            listOf(
                cmd(179, params = listOf(200)),
                cmd(121, params = listOf(1, 1, 0, 0x100)),
                cmd(498),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.finished)
        assertEquals(200, interpreter.variables[1])
    }

    @Test
    fun deleteFileStringCommandReachesHost() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(122, params = listOf(5), strings = listOf("<<DEL_FILE>>Save/AUTO1.sav")),
                cmd(122, params = listOf(6), strings = listOf("<<DEL_FILE>>Save/missing.txt")),
            ),
        )
        interpreter.tick()
        assertEquals(listOf("Save/AUTO1.sav", "Save/missing.txt"), h.deletedFiles)
        assertEquals("1", interpreter.strings[5])
        assertEquals("0", interpreter.strings[6])
    }

    @Test
    fun infiniteLoopWithBreakExitsEarly() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // 170 StartLoop; increment v1; if v1 >= 3 break (111 unsatisfied path
        // inverted: use satisfied branch to break); 171 BreakLoop; 498 LoopEnd
        interpreter.start(
            listOf(
                cmd(170),
                cmd(121, params = listOf(1, 1, 0, 0x100)), // v1 += 1
                cmd(111, params = listOf(1, 1, 2, 1)), // if v1 >= 2 (op 1)
                cmd(171), // BreakLoop
                cmd(499),
                cmd(498),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.finished)
        assertEquals(2, interpreter.variables[1])
    }

    @Test
    fun loop2RepeatsUntilConditionFails() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[2] = 0
        // 176 Loop2(cond: v2 < 3 → ref=2, expected=3, op=4 less-than)
        // body: v2 += 1; 498
        interpreter.start(
            listOf(
                cmd(176, params = listOf(2, 3, 4)),
                cmd(121, params = listOf(2, 1, 0, 0x100)),
                cmd(498),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.finished)
        assertEquals(3, interpreter.variables[2])
    }

    @Test
    fun jumpToLabelResumesAfterLabelMarker() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(213, params = listOf(7)), // jump to label 7
                cmd(101, strings = listOf("skipped")),
                cmd(212, params = listOf(7)), // label 7
                cmd(101, strings = listOf("landed")),
            ),
        )
        interpreter.tick()
        assertEquals(listOf("landed"), h.messages)
    }

    @Test
    fun keyWaitPollStoresPressedKey() {
        val h = host()
        h.keyPollResult = 6
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(123, params = listOf(0, 1)),
                cmd(101, strings = listOf("after key")),
            ),
        )
        interpreter.tick()
        assertEquals(6, interpreter.variables[0])
        assertTrue(interpreter.currentBlocking() is WolfInterpreter.Blocking.Message)
    }

    @Test
    fun moveAndWaitBlocksUntilMoveFinishes() {
        val h = host()
        h.moveFinished = false
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(201, params = listOf(1)),
                cmd(202),
                cmd(101, strings = listOf("arrived")),
            ),
        )
        interpreter.tick()
        assertEquals(1, h.moves.size)
        assertTrue(h.messages.isEmpty())
        h.moveFinished = true
        interpreter.tick()
        assertEquals(listOf("arrived"), h.messages)
    }

    @Test
    fun breakLoopFromChoiceSubframeExitsParentLoop() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // Mirrors DB OP-skip menu: loop { choices; 401/2 -> BreakLoop }; after loop set v1=9
        interpreter.start(
            listOf(
                cmd(170),
                cmd(102, strings = listOf("Watch", "Skip")),
                cmd(401, params = listOf(2)),
                cmd(171),
                cmd(401, params = listOf(3)),
                cmd(121, params = listOf(1, 1, 0, 0)),
                cmd(171),
                cmd(499),
                cmd(498),
                cmd(121, params = listOf(1, 9, 0, 0)),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.currentBlocking() is WolfInterpreter.Blocking.Choices)
        interpreter.choose(0) // Watch -> BreakLoop in subframe
        interpreter.tick()
        assertEquals(9, interpreter.variables[1])
        assertTrue(interpreter.finished || interpreter.currentBlocking() == null)
    }

    @Test
    fun engineHooksFireForDatabasePartyEffectsAndFlow() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(250, params = listOf(1, 2, 3)),
                cmd(270, params = listOf(1, 1)),
                cmd(280),
                cmd(281),
                cmd(290),
                cmd(242),
                cmd(240),
                cmd(126, params = listOf(1)),
                cmd(174),
                cmd(175),
            ),
        )
        interpreter.tick()
        assertEquals(1, h.database.size)
        assertEquals(1, h.parties.size)
        assertEquals(1, h.mapEffects.size)
        assertEquals(1, h.scrolls.size)
        assertEquals(1, h.effects.size)
        assertEquals(2, h.chipChanges.size)
        assertEquals(listOf(true), h.banInput)
        assertEquals(1, h.returnToTitle)
        // Return to title stops the run, so the trailing 175 never executes.
        assertEquals(0, h.endGames)
        assertTrue(interpreter.finished)
        assertTrue(h.unhandled.isEmpty())
    }

    // --- remaining reached families ---------------------------------------

    @Test
    fun autoInputAndSaveLoadReachTheirHooks() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(125, params = listOf(1, 0)),
                // 220 saves a slot directly; it opens no host UI.
                cmd(220, params = listOf(0, 45)),
            ),
        )
        interpreter.tick()
        assertEquals(1, h.autoInputs.size)
        assertEquals(listOf(45), h.saves)
        assertTrue("125/220 must not fall through to onUnhandled", h.unhandled.isEmpty())
    }

    @Test
    fun autoInputResolvesVariableReferences() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[10] = 113
        interpreter.start(
            listOf(cmd(125, params = listOf(16 shl 24, 2_000_010))),
        )
        interpreter.tick()
        assertEquals(1, h.autoInputs.size)
        // The options word stays literal; the key operand resolves.
        assertEquals(listOf(16 shl 24, 113), h.autoInputs[0].params.toList())
    }

    @Test
    fun setVariableExUsesTheSameVariableBank() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // 124 assigns from a special/ex value; the interpreter must resolve its
        // destination like 121 does rather than treating it as unhandled.
        interpreter.start(listOf(cmd(124, params = listOf(7, 0, 0, 0, 1))))
        interpreter.tick()
        assertTrue("124 must be handled", h.unhandled.isEmpty())
    }

    @Test
    fun transitionTrioReachesTheScreenEffectHook() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // 160 sets the transition, 161 prepares it, 162 executes it. All three
        // share the host screen-effect channel, as the engine's own
        // sub_A1F130/sub_A1F1A0/sub_A1F1E0 trio do.
        interpreter.start(
            listOf(
                cmd(160, params = listOf(1)),
                cmd(161, params = listOf(1)),
                cmd(162, params = listOf(1)),
            ),
        )
        interpreter.tick()
        assertEquals(3, h.screenEffects.size)
        assertTrue(h.unhandled.isEmpty())
    }

    @Test
    fun transitionExecuteLocksTheEventPerWaitFlagAndMode() {
        // Wait flag: locked for the whole 3-frame phase.
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(160, params = listOf(-1, 0x10000 or 3)),
                cmd(162),
                cmd(140, params = listOf(1)),
            ),
        )
        interpreter.tick()
        assertTrue("locked at execute", h.sounds.isEmpty())
        repeat(2) { interpreter.tick() }
        assertTrue("still locked after 2 ticks", h.sounds.isEmpty())
        interpreter.tick()
        assertEquals("resumes after 3 ticks", 1, h.sounds.size)

        // No wait flag, direct: no lock.
        val h2 = host()
        val direct = WolfInterpreter(h2)
        direct.start(
            listOf(
                cmd(160, params = listOf(-1, 30)),
                cmd(162),
                cmd(140, params = listOf(1)),
            ),
        )
        direct.tick()
        assertEquals(1, h2.sounds.size)

        // No wait flag via black (mode 2): locked for the first phase.
        val h3 = host()
        val black = WolfInterpreter(h3)
        black.start(
            listOf(
                cmd(160, params = listOf(-1, 2, 2)),
                cmd(162),
                cmd(140, params = listOf(1)),
            ),
        )
        black.tick()
        assertTrue(h3.sounds.isEmpty())
        black.tick()
        assertTrue(h3.sounds.isEmpty())
        black.tick()
        assertEquals(1, h3.sounds.size)
    }

    @Test
    fun setVariableExCharacterQueryReadsTargetField() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(124, params = listOf(7, 4096, -2, 9)),
                cmd(124, params = listOf(8, 4352, -2, 2)),
                cmd(124, params = listOf(9, 4096, -1, 6)),
            ),
        )
        interpreter.variables[8] = 10
        interpreter.tick()
        assertEquals(-191, interpreter.variables[7])
        assertEquals(-188, interpreter.variables[8])
        assertEquals(-94, interpreter.variables[9])
    }

    @Test
    fun setVariableExPositionQueryReadsLayerTagAtCharacterTile() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(124, params = listOf(7, 532480, 9190000, 9190001)),
                cmd(124, params = listOf(8, 598016, 9180000, 9180001)),
            ),
        )
        interpreter.tick()
        assertEquals(6901, interpreter.variables[7])
        assertEquals(6801, interpreter.variables[8])
    }

    @Test
    fun setVariableExOtherAndPictureQueries() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(124, params = listOf(7, 0x3000, 0)),
                cmd(124, params = listOf(8, 0x4000, 1, 3)),
            ),
        )
        interpreter.tick()
        assertEquals(1000, interpreter.variables[7])
        assertEquals(13, interpreter.variables[8])
    }

    @Test
    fun inputKeyKeyboardSpecificAndBasicPollForms() {
        val h = host()
        h.heldKeyboard = listOf(144)
        h.keyPollResult = 6
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(123, params = listOf(7, 4352, 144)),
                cmd(123, params = listOf(8, 131073)),
            ),
        )
        interpreter.tick()
        assertEquals(144, interpreter.variables[7])
        assertEquals(6, interpreter.variables[8])

        val h2 = host()
        val i2 = WolfInterpreter(h2)
        i2.start(listOf(cmd(123, params = listOf(7, 4352, 144))))
        i2.tick()
        assertEquals(0, i2.variables[7])
    }

    @Test
    fun pointerButtonCodeIsVisibleToInputKey() {
        // 123 polls whatever the host reports; the runtime returns mouse button
        // codes (20/21/22) while the pointer is down so picture menus match.
        val h = host()
        h.keyPollResult = 20
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(123, params = listOf(5, 3 shl 8))))
        interpreter.tick()
        assertEquals("pressed code must be stored", 20, interpreter.variables[5])
    }

    @Test
    fun everyReachedOpcodeHasAHandler() {
        // The opcodes a real play session reached on device (task-1 census).
        // None may fall through to onUnhandled, which is the task-5 gate.
        val reached = listOf(
            0, 99, 101, 102, 103, 106, 111, 112, 121, 122, 123, 124, 130, 140,
            150, 151, 170, 171, 172, 176, 179, 180, 201, 210, 212, 213, 250,
            290, 300, 401, 420, 498, 499,
        )
        for (opcode in reached) {
            val h = host()
            val interpreter = WolfInterpreter(h)
            interpreter.start(listOf(cmd(opcode, params = listOf(0, 0, 0, 0, 0))))
            interpreter.tick()
            assertTrue(
                "opcode $opcode reached in real play but hit onUnhandled",
                h.unhandled.isEmpty(),
            )
        }
    }

    // --- basic commands: variables, choices, flow exits ---------------------

    @Test
    fun setVariableCalculationAndAssignmentNibbles() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[1] = 10
        interpreter.variables[2] = 10
        interpreter.start(
            listOf(
                cmd(121, listOf(3, 7, 3, 0x3000)), // divide
                cmd(121, listOf(4, 7, 3, 0x4000)), // remainder
                cmd(121, listOf(5, 7, 3, 0x5000)), // bitwise and
                cmd(121, listOf(6, 3, 6, 0x6000)), // random 3..6, first roll
                cmd(121, listOf(1, 5, 0, 0x0600)), // lower bound: max(10,5)
                cmd(121, listOf(2, 5, 0, 0x0700)), // upper bound: min(10,5)
                cmd(121, listOf(7, 600, 0, 0x0A00)), // sin 60.0 x1000
                cmd(121, listOf(8, 600, 0, 0x0B00)), // cos 60.0 x1000
                cmd(121, listOf(9, 1, 1, 0xF900)), // angle of slope (1,1) x10
                cmd(121, listOf(10, 300, 600, 0x0A00)), // sin of 300+600
                cmd(121, listOf(11, 300, 300, 0x0B00)), // cos of 300+300
            ),
        )
        interpreter.tick()
        assertEquals(2, interpreter.variables[3])
        assertEquals(1, interpreter.variables[4])
        assertEquals(3, interpreter.variables[5])
        assertEquals(4, interpreter.variables[6])
        assertEquals(10, interpreter.variables[1])
        assertEquals(5, interpreter.variables[2])
        assertEquals(866, interpreter.variables[7])
        assertEquals(500, interpreter.variables[8])
        assertEquals(450, interpreter.variables[9])
        assertEquals(1000, interpreter.variables[10])
        assertEquals(500, interpreter.variables[11])
        assertEquals(500_000, WolfInterpreter.MAX_COMMANDS_PER_TICK)
    }

    @Test
    fun randomAndStringRefsReadAsNumbers() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.strings[3] = "82g1A"
        interpreter.start(
            listOf(
                cmd(121, listOf(1, 8_000_100, 0, 0)),
                cmd(121, listOf(2, 3_000_003, 0, 0)),
            ),
        )
        interpreter.tick()
        assertEquals(67, interpreter.variables[1])
        assertEquals(82, interpreter.variables[2])
    }

    @Test
    fun blankChoicesHiddenAndCancelModes() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(102, listOf(0), listOf("", "GO")),
                cmd(401, listOf(1), depth = 1),
                cmd(121, listOf(1, 1, 0, 0)),
                cmd(401, listOf(2), depth = 1),
                cmd(121, listOf(1, 2, 0, 0)),
                cmd(499),
            ),
        )
        interpreter.tick()
        assertEquals(listOf(listOf("GO")), h.choices)
        interpreter.choose(0)
        interpreter.tick()
        assertEquals(2, interpreter.variables[1])

        // Cancel = none refuses; cancel = choice 0 selects it.
        val h2 = host()
        val i2 = WolfInterpreter(h2)
        i2.start(listOf(cmd(102, listOf(0x10), listOf("ONLY")), cmd(499)))
        i2.tick()
        assertFalse(i2.cancelChoice())
        assertTrue(i2.currentBlocking() is WolfInterpreter.Blocking.Choices)

        val h3 = host()
        val i3 = WolfInterpreter(h3)
        i3.start(
            listOf(
                cmd(102, listOf(0x20), listOf("GO", "STOP")),
                cmd(401, listOf(1), depth = 1),
                cmd(121, listOf(1, 1, 0, 0)),
                cmd(401, listOf(2), depth = 1),
                cmd(121, listOf(1, 2, 0, 0)),
                cmd(499),
            ),
        )
        i3.tick()
        assertTrue(i3.cancelChoice())
        i3.tick()
        assertEquals(1, i3.variables[1])
    }

    @Test
    fun returnToTitleAndEndGameStopTheRun() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(cmd(174), cmd(121, listOf(1, 7, 0, 0))),
        )
        interpreter.tick()
        assertEquals(1, h.returnToTitle)
        assertTrue(interpreter.finished)
        assertNull(interpreter.variables[1])

        val h2 = host()
        val i2 = WolfInterpreter(h2)
        i2.start(listOf(cmd(175), cmd(121, listOf(1, 7, 0, 0))))
        i2.tick()
        assertEquals(1, h2.endGames)
        assertTrue(i2.finished)
        assertNull(i2.variables[1])
    }

    @Test
    fun proFeatureSubcommand7RegistersWolfxKeyAnd8ResetsAll() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(1000, listOf(7), listOf("Data/Picture/sample.png", "sample-key")),
                cmd(1000, listOf(3), listOf("Save/sample.txt")),
            ),
        )
        interpreter.tick()
        assertEquals(listOf(7, 3), h.proFeatures.map { it.params.first() })
        assertEquals(
            "sample-key",
            interpreter.wolfxKeys.keyFor("Picture/sample.png.wolfx"),
        )
        interpreter.start(listOf(cmd(1000, listOf(8))))
        interpreter.tick()
        assertTrue(interpreter.wolfxKeys.isEmpty())
    }

    @Test
    fun proFeatureSubcommand5WaitsMilliseconds() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[3] = 250
        interpreter.start(
            listOf(
                cmd(1000, listOf(5, 2_000_003)),
                cmd(121, listOf(7, 1, 0, 0x100)),
            ),
        )
        interpreter.tick()
        assertTrue(interpreter.isBlocked())
        assertNull(interpreter.variables[7])
        repeat(20) { interpreter.tick() }
        assertEquals(1, interpreter.variables[7])
    }

    @Test
    fun proFeatureRestartExpandsArgumentsAndStopsTheEvent() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[0] = 7
        interpreter.start(
            listOf(
                cmd(1000, listOf(6), listOf("""-basic "R\v[0]"""")),
                cmd(121, listOf(7, 1, 0, 0x100)),
            ),
        )
        interpreter.tick()
        assertEquals(1, h.proFeatures.size)
        assertEquals(listOf("""-basic "R7""""), h.proFeatures[0].strings)
        assertTrue(interpreter.finished)
        assertNull(interpreter.variables[7])
    }

    @Test
    fun proFeatureVibrationResolvesNumericFields() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[1] = 500
        interpreter.start(listOf(cmd(1000, listOf(9, 2_000_001, 120))))
        interpreter.tick()
        assertEquals(listOf(9, 500, 120), h.proFeatures[0].params.toList())
    }

    @Test
    fun proSkipMarkerEndsTheMainStackInsideACommonEvent() {
        val h = host()
        val interpreter = WolfInterpreter(
            h,
            commonEvents = mapOf(
                5 to listOf(cmd(1002), cmd(121, listOf(7, 1, 0, 0x100))),
            ),
        )
        interpreter.start(
            listOf(cmd(210, listOf(5)), cmd(121, listOf(8, 1, 0, 0x100))),
        )
        interpreter.tick()
        assertTrue(interpreter.finished)
        assertNull(interpreter.variables[7])
        assertNull(interpreter.variables[8])
    }

    @Test
    fun proSkipMarkerOutsideACommonEventDoesNothing() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(cmd(1001), cmd(1002), cmd(121, listOf(7, 1, 0, 0x100))),
        )
        interpreter.tick()
        assertEquals(1, interpreter.variables[7])
        assertEquals(0, h.unhandled.size)
        assertEquals(0, h.forceInterrupts)
    }

    @Test
    fun proSkipMarkerInAParallelRunnerAsksTheHostToInterruptMain() {
        val h = host()
        val main = WolfInterpreter(
            h,
            commonEvents = mapOf(
                5 to listOf(
                    cmd(101, strings = listOf("line")),
                    cmd(121, listOf(7, 1, 0, 0x100)),
                ),
            ),
        )
        main.start(listOf(cmd(210, listOf(5)), cmd(121, listOf(8, 1, 0, 0x100))))
        main.tick()
        assertTrue(main.currentBlocking() is WolfInterpreter.Blocking.Message)
        val parallel = WolfInterpreter(h, parallelContext = true)
        parallel.start(listOf(cmd(1002), cmd(121, listOf(9, 1, 0, 0x100))))
        parallel.tick()
        assertEquals(1, h.forceInterrupts)
        assertEquals(1, parallel.variables[9])
        // The host side of the interrupt unwinds the blocked main stack.
        main.abortMainEvent()
        assertTrue(main.finished)
        assertNull(main.currentBlocking())
        assertNull(main.variables[7])
        assertNull(main.variables[8])
    }

    @Test
    fun forceCloseWindowClearsMessageAndChoice() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(listOf(cmd(101, strings = listOf("hi"))))
        interpreter.tick()
        assertTrue(interpreter.forceCloseWindow())
        assertNull(interpreter.currentBlocking())
        assertFalse(interpreter.forceCloseWindow())
    }

    @Test
    fun systemVariablesDoNotCollideWithCself() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(121, params = listOf(9_000_013, 7, 0, 0)),
                cmd(121, params = listOf(1_600_013, 9, 0, 0)),
                cmd(121, params = listOf(2_000_001, 9_000_013, 0, 0)),
                cmd(121, params = listOf(2_000_002, 1_600_013, 0, 0)),
            ),
        )
        interpreter.tick()
        assertEquals(7, interpreter.variables[WolfInterpreter.sysVarKey(13)])
        assertEquals(9, interpreter.variables[-1_000_013])
        assertEquals(7, interpreter.variables[1])
        assertEquals(9, interpreter.variables[2])
    }

    @Test
    fun messagePrefixAndWindowStateDriveSys0AndSys12() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(101, strings = listOf("@12 hello")),
                cmd(102, strings = listOf("yes")),
                cmd(401, params = listOf(1), depth = 1),
                cmd(0, depth = 1),
                cmd(499),
                cmd(420, depth = 1),
                cmd(0, depth = 1),
                cmd(499),
                cmd(101, strings = listOf("@13 again")),
            ),
        )
        // A message directly followed by a choice opens as one
        // window: Sys0 carries the speaker prefix, Sys12 is up.
        interpreter.tick()
        assertEquals(12, interpreter.variables[WolfInterpreter.sysVarKey(0)])
        assertEquals(1, interpreter.variables[WolfInterpreter.sysVarKey(12)])
        assertTrue(interpreter.cancelChoice())
        assertEquals(0, interpreter.variables[WolfInterpreter.sysVarKey(12)])
        assertEquals(-1, interpreter.variables[WolfInterpreter.sysVarKey(0)])
        // One closed frame separates the windows so parallel events
        // observe Sys12=0 before the next window opens.
        interpreter.tick()
        assertEquals(0, interpreter.variables[WolfInterpreter.sysVarKey(12)])
        interpreter.tick()
        assertEquals(13, interpreter.variables[WolfInterpreter.sysVarKey(0)])
        assertEquals(1, interpreter.variables[WolfInterpreter.sysVarKey(12)])
        interpreter.advance()
        assertEquals(0, interpreter.variables[WolfInterpreter.sysVarKey(12)])
        assertEquals(-1, interpreter.variables[WolfInterpreter.sysVarKey(0)])
    }

    @Test
    fun sysInterpolationReadsSystemBank() {
        assertEquals(
            "face3",
            WolfText.interpolate(
                "face\\sys[0]",
                mapOf(WolfInterpreter.sysVarKey(0) to 3, -1_000_000 to 9),
                emptyMap(),
            ),
        )
        assertEquals("a  b", WolfText.stripPresentationMarkup("a  b"))
    }

    @Test
    fun falseBranchWithNestedConditionDoesNotSwallowLaterBranches() {
        // Menu-draw shape: sequential single-case conditions on one CSelf,
        // an early false branch containing a nested condition, and the
        // matching branch last. Skipping must land on each next condition.
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.variables[-1_000_000] = 0
        fun cond(value: Int) = cmd(111, params = listOf(1, 1_600_000, value, 2))
        interpreter.start(
            listOf(
                cond(-1),
                cmd(401, params = listOf(1)),
                cmd(101, strings = listOf("erase"), depth = 1),
                cmd(172, depth = 1),
                cmd(0, depth = 1),
                cmd(499),
                cond(1),
                cmd(401, params = listOf(1)),
                cmd(111, params = listOf(1, 1_600_001, -2, 2), depth = 1),
                cmd(401, params = listOf(1), depth = 1),
                cmd(172, depth = 2),
                cmd(0, depth = 2),
                cmd(499, depth = 1),
                cmd(101, strings = listOf("cursor"), depth = 1),
                cmd(172, depth = 1),
                cmd(0, depth = 1),
                cmd(499),
                cond(2),
                cmd(401, params = listOf(1)),
                cmd(101, strings = listOf("profile"), depth = 1),
                cmd(0, depth = 1),
                cmd(499),
                cond(0),
                cmd(401, params = listOf(1)),
                cmd(101, strings = listOf("draw"), depth = 1),
                cmd(0, depth = 1),
                cmd(499),
            ),
        )
        interpreter.tick()
        assertEquals(listOf("draw"), h.messages)
    }

    @Test
    fun bare176ContinuesToLoopTop() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        interpreter.start(
            listOf(
                cmd(170),
                cmd(121, params = listOf(2_000_010, 1, 0, 0x100)),
                cmd(111, params = listOf(1, 2_000_010, 3, 4)),
                cmd(401, params = listOf(1)),
                cmd(176),
                cmd(499),
                cmd(171),
                cmd(498),
                cmd(101, strings = listOf("done")),
            ),
        )
        interpreter.tick()
        assertEquals(3, interpreter.variables[10])
        assertEquals(listOf("done"), h.messages)
    }

    @Test
    fun pictureFileFromStringTakesLastNonEmptyRef() {
        val h = host()
        val interpreter = WolfInterpreter(h)
        // Geometry CSelf refs may hold strings too; the filename ref is last.
        interpreter.strings[-1_000_000] = "geometry.png"
        interpreter.strings[-1_000_005] = "face.png"
        interpreter.start(
            listOf(
                cmd(
                    150,
                    params = listOf(0, 1, 1_600_000, 1_600_005),
                    strings = listOf(""),
                ),
            ),
        )
        interpreter.tick()
        assertEquals(listOf("face.png"), h.pictures.single().strings)
    }

    @Test
    fun reserveCommonEventConsumesLatchedKey() {
        val h = host()
        val interpreter = WolfInterpreter(
            h,
            commonEvents = mapOf(5 to listOf(cmd(101, strings = listOf("menu")))),
        )
        interpreter.start(listOf(cmd(211, params = listOf(5))))
        interpreter.tick()
        assertEquals(listOf("menu"), h.messages)
        assertEquals(1, h.keyConsumed)
    }
}
