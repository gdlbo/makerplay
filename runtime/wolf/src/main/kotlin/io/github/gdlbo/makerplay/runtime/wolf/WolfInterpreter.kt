package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.CommonEventDat
import io.github.gdlbo.makerplay.wolfformat.EventCommand
import io.github.gdlbo.makerplay.wolfformat.WolfxKeys

/**
 * Vertical-slice event interpreter (milestone 6).
 *
 * Executes [EventCommand] lists from map pages and common events against a
 * small machine state: numeric/string variable maps plus presentation hooks.
 * Blocking states (messages, choices, waits) suspend execution until the host
 * resolves them, mirroring the original engine's flow.
 *
 * Command codes follow the documented WolfRPG set (Sinflower/WolfTL table,
 * cross-checked with djytw/wolf-rpg-formats): 101 message, 102 choices,
 * 111/112 conditions, 121/122/124 assignments, 130 teleport, 140 sound,
 * 150 picture, 151 screen color, 160-162 transitions, 170/171/179/498 loops,
 * 180 wait, 210/211/300 common events, 220/221/222 save/load, 401/402/420/421
 * choice cases, 499 branch end, 103 comments, 172 break event. Unimplemented
 * opcodes are skipped and reported through [Host.onUnhandled] so real games
 * degrade gracefully instead of stalling.
 */
class WolfInterpreter(
    private val host: Host,
    private val commonEvents: Map<Int, List<EventCommand>> = emptyMap(),
    private val commonEventsByName: Map<String, List<EventCommand>> = emptyMap(),
    initialVariables: Map<Int, Int> = emptyMap(),
    initialStrings: Map<Int, String> = emptyMap(),
    sharedVariables: MutableMap<Int, Int>? = null,
    sharedStrings: MutableMap<Int, String>? = null,
    private val fps: Int = 60,
    randomSeed: Int = DEFAULT_RANDOM_SEED,
    private val commonEventDefinitions: List<CommonEventDat.CommonEvent> = emptyList(),
    parallelContext: Boolean = false,
    /**
     * Persistent common-event self variables by common-event id, as
     * (numbers, strings) in decoded keys. Shared by the host across
     * runners; a call loads its event's slots and writes them back.
     */
    val commonSelfStore: MutableMap<Int, Pair<MutableMap<Int, Int>, MutableMap<Int, String>>> =
        HashMap(),
) {
    var parallelContext: Boolean = parallelContext
        private set

    /** WOLF3 data (transition phase = frames) against WOLF2
     *  (phase = frames + 1); the host sets this from Game.dat. */
    var wolf3: Boolean = true

    /** Last 160 transition selection, for the 162 event lock. */
    private var transitionConfig: WolfScreenEffectState.TransitionConfig? = null

    fun setParallelContext(parallel: Boolean) {
        parallelContext = parallel
    }
    /** LCG state for 121 random / 8M random refs; identical in the Rust mirror. */
    var randomState: Int = if (randomSeed == 0) DEFAULT_RANDOM_SEED else randomSeed

    /** `.wolfx` decryption keys set by ProFeature subcommand 7. */
    val wolfxKeys = WolfxKeys()

    interface Host {
        fun database(): WolfDatabase? = null

        /** Shows a message window; call [advance] to resume once dismissed. */
        fun onMessage(text: String)

        /** Shows a choice window; call [choose] with the selected option index. */
        fun onChoices(options: List<String>)

        /** Force Close Message (105) dismissed the message window. */
        fun onMessageClosed() {}
        /** 105 from a parallel runner: close the main event's window. */
        fun onForceCloseMessage() { onMessageClosed() }

        /** Expand escape tags in message / choice text before presentation. */
        fun expandText(text: String): String = text

        /** Sound hook (BGM/SE); [opcode] is the raw command type (140). */
        fun onSound(command: EventCommand) {}

        /** Picture lifecycle hook (show/move/erase), opcode 150. */
        fun onPicture(command: EventCommand) {}

        /** Screen color/effect hook, opcodes 151/160/161/162. */
        fun onScreenEffect(command: EventCommand) {}

        /** Player transfer request; the engine applies it after the event ends. */
        fun onTeleport(mapId: Int, tileX: Int, tileY: Int) {}

        /**
         * Location move with an explicit target. Opcode 130 swaps the
         * hero/calling sentinels versus 124/201/290: -1 hero, -2 calling
         * event, >= 0 map event id. Default keeps the hero-only behaviour
         * for hosts that do not implement event targets.
         */
        fun onTeleportTarget(mapId: Int, tileX: Int, tileY: Int, target: Int) {
            if (target == -1) onTeleport(mapId, tileX, tileY)
        }

        /** 124 character query: -2 hero, -1 calling event, >= 0 event id. */
        fun onCharacterQuery(target: Int, field: Int): Int? = null

        /** 124 position query at tile (x, y); field selects the attribute. */
        fun onPositionQuery(field: Int, x: Int, y: Int): Int? = null

        /** 124 picture query for one slot/field. */
        fun onPictureQuery(slot: Int, field: Int): Int? = null

        /** 124 "other" query (map id/size, mouse, caller id). */
        fun onOtherQuery(field: Int): Int? = null

        /**
         * Keyboard-form 123 poll. Codes are 100 + DirectInput scancode
         * (Z = 144, Enter = 128). With [specific], returns that code
         * while the key is down and 0 otherwise.
         */
        fun onKeyboardPoll(specific: Int?): Int = 0

        /** Save/load hooks; return true when the operation succeeded. */
        fun onSave(slot: Int): Boolean = true
        fun onLoad(slot: Int): Boolean = false

        /** Probes a runtime file (Save/..) existence for 122 GET_FILE_EXIST. */
        fun onFileExists(name: String): Boolean = false

        /** Deletes a runtime save file for 122 DEL_FILE; true when removed. */
        fun onDeleteFile(name: String): Boolean = false

        /** 122 directory probe (`<<GET_DIRECTORY_EXIST>>`); game-relative name. */
        fun onDirectoryExists(name: String): Boolean = false

        /**
         * 122 read-file operation: file text, or null when absent.
         * Hosts keep reads inside the game/save folders.
         */
        fun onReadTextFile(name: String): String? = null

        /**
         * 122 write-file operation. Hosts keep writes inside the save
         * folder and refuse shipped database files.
         */
        fun onWriteTextFile(name: String, content: String): Boolean = false

        /** 122 list-directory operation: entry names, or null when absent. */
        fun onListDirectory(name: String): List<String>? = null

        /** Writes a named save probe file (System.sav / AUTOn.sav markers). */
        fun onSaveFile(name: String): Boolean = false

        /** Field form of 221/222: one variable of a named save file. */
        fun onReadSaveNumber(name: String, field: Int): Int = 0
        fun onWriteSaveNumber(name: String, field: Int, value: Int): Boolean = false
        /** Field form with a string-variable destination/value. */
        fun onReadSaveString(name: String, field: Int): String = ""
        fun onWriteSaveString(name: String, field: Int, value: String): Boolean = false

        /** Key-wait poll (123); return true once the awaited key is pressed. */
        fun onKeyWait(command: EventCommand): Boolean = true

        /** InputKey poll (123): currently-pressed WOLF key id, 0 = none.
         *  Ids as published by the backend mapping: 8 up, 2 down, 4 left,
         *  6 right, 10 confirm, 11 cancel, 7 shift, 17 menu, 20 pointer. */
        fun onKeyPoll(): Int = 0

        /** Clears a one-shot key latch after a waiting InputKey accepts it. */
        fun onKeyConsumed() {}

        /**
         * 122 user-input form. Return the entered text, or null to block
         * the event until the host calls [submitStringInput] (the Android
         * name-entry dialog). Hosts without a keyboard answer at once.
         */
        fun onStringInput(maxLength: Int, current: String): String? =
            current.ifBlank { "Hero" }

        /** Input gating (125 auto input, 126 ban/unban). */
        fun onAutoInput(command: EventCommand) {}
        fun onBanInput(banned: Boolean) {}

        /** Full 126 command; the default collapses it to the legacy flag. */
        fun onBanInputCommand(command: EventCommand) {
            onBanInput(command.params.firstOrNull() != 0)
        }

        /** Event movement (201 move, 202 wait-for-move poll). */
        fun onMove(command: EventCommand) {}
        fun onMoveFinished(): Boolean = true

        /** 177/178: freeze or resume every layer except pictures >= 0. */
        fun onStopNonPicture(stopped: Boolean) {}

        /** 230/231: autonomous map-event movement during event processing. */
        fun onMoveDuringEvent(enabled: Boolean) {}

        /** Map event selected through the variable form of 210/211. */
        fun onCallMapEvent(eventId: Int, reserve: Boolean): Boolean = false

        /** Database operations (250 read/write, 251/252/255 import family). */
        fun onDatabase(command: EventCommand) {}

        /** Party changes (270). */
        fun onParty(command: EventCommand) {}

        /** Map-level effects: 280 map effect, 281 scroll, 290 effect. */
        fun onMapEffect(command: EventCommand) {}
        fun onScroll(command: EventCommand) {}
        fun onEffect(command: EventCommand) {}

        /** Tile changes (240 chip, 242 chipset). */
        fun onChipChange(command: EventCommand) {}

        /** Flow exits: 174 return to title, 175 end game. */
        fun onReturnToTitle() {}
        fun onEndGame() {}

        /**
         * Cursor position in the game's virtual pixel space, or null when no
         * pointer is present. WOLF's picture menus hit-test pictures against
         * the mouse cursor (SetVariableEx with source 0x4000), so a host that
         * cannot report a cursor can never satisfy them.
         */
        fun onPointerPosition(): Pair<Int, Int>? = null

        /**
         * Index (relative to [firstSlot]) of the picture under the cursor among
         * `firstSlot until firstSlot + count`, or -1. Later slots win, matching
         * draw order.
         */
        fun onPictureAt(x: Int, y: Int, firstSlot: Int, count: Int): Int = -1

        /**
         * 1000 ProFeature; params[0] selects the function: 0/4
         * screenshot JPG/PNG (strings[0] save path), 1 create folder
         * (strings[0]), 2 copy file (strings[0] -> strings[1]), 3
         * delete file (strings[0], outside `Data/`), 6 restart
         * (strings[0] launch arguments), 9 gamepad vibration
         * (params[1] power 0-1000, params[2] time ms). String fields
         * arrive expanded and the numeric fields resolved.
         * Subcommands 5 (full-stop wait), 7/8 (set/reset `.wolfx`
         * keys) are applied by the interpreter itself and also
         * reported here.
         */
        fun onProFeature(command: EventCommand) {}

        /**
         * 1002 in a parallel runner: interrupt the main event when it
         * is inside a common event. The host owns the main runner.
         */
        fun onForceInterruptMain() {}

        /** Called for opcodes this interpreter does not implement yet. */
        fun onUnhandled(command: EventCommand) {}

        /**
         * A known opcode in a sub-form this interpreter does not
         * implement (an operator nibble, a query field). Reported once
         * per sub-form; execution continues with the documented
         * fallback, so hosts log it instead of failing the frame.
         */
        fun onUnsupportedSubform(what: String) {}
    }

    sealed class Blocking {
        data class Message(val text: String) : Blocking()
        data class Choices(
            val options: List<String>,
            /** Original 102 position of each visible option (blanks filtered). */
            val optionPositions: List<Int> = options.indices.toList(),
            /** Cancel behaviour from the 102 options word. */
            val cancelMode: Int = CANCEL_SEPARATE,
            val cancelChoice: Int = -1,
            val leftCase: Boolean = false,
            val rightCase: Boolean = false,
            val forceExitCase: Boolean = false,
        ) : Blocking() {
            companion object {
                const val CANCEL_SEPARATE = 0
                const val CANCEL_NONE = 1
                const val CANCEL_CHOICE = 2
            }
        }
        data class Wait(val remainingTicks: Int, val deadlineElapsedMs: Long = 0L) : Blocking()
        data class KeyWait(val command: EventCommand) : Blocking()
        data class MoveWait(val command: EventCommand) : Blocking()
        /** 122 name entry waiting for [submitStringInput]. */
        data class StringInput(
            val maxLength: Int,
            val current: String,
            val targetKey: Int,
        ) : Blocking()
    }

    // Machine state exposed for saves and cheat surfaces.
    val variables: MutableMap<Int, Int> = sharedVariables ?: HashMap(initialVariables)

    /**
     * Live census of executed opcodes for this run: opcode -> execution count.
     * Diagnostics read this to state which commands a real play session
     * actually reached, instead of inferring coverage from static data.
     */
    val opcodeCensus: MutableMap<Int, Int> = HashMap()
    val strings: MutableMap<Int, String> = sharedStrings ?: HashMap(initialStrings)

    private val frames = ArrayDeque<Frame>()
    private var blocking: Blocking? = null

    /** Sub-forms already reported, so a per-frame query logs once. */
    private val reportedSubforms = HashSet<String>()

    private fun reportSubform(what: String) {
        if (reportedSubforms.add(what)) host.onUnsupportedSubform(what)
    }

    /**
     * Message shown together with the open choice window: a 102
     * directly after a 101 displays both at once instead of waiting
     * for the message to be dismissed first.
     */
    var choiceMessage: String? = null
        private set
    /**
     * A message/choice just closed: hold the next window one frame, so
     * parallel events see Sys12=0 for a frame before the next window
     * opens. The basic system's window common event toggles its frame
     * on speaker changes and only resets on that closed frame;
     * without the gap alternate dialogs lost their window entirely.
     */
    private var windowCloseGap: Boolean = false
    private var lastLoggedBlocking: String? = null
    private var blockHoldTicks: Int = 0
    var finished: Boolean = true
        private set

    /** Active loop: where to jump back to and how many iterations remain (null = infinite). */
    private class LoopMarker(
        val frame: Frame,
        val startPc: Int,
        var remaining: Int?,
        /** Loop2 condition params re-evaluated at the 498 marker. */
        val conditionParams: IntArray?,
    )

    private val loops = ArrayDeque<LoopMarker>()

    companion object {
        private const val DEBUG_TAG = "WolfRuntime"

        /** Ceiling for the foreground event per tick, at the measured
         *  WOLF2 rate; the wall-clock guard below yields sooner on a
         *  slow device so a runaway loop cannot stall the frame. */
        const val MAX_COMMANDS_PER_TICK = 500_000

        /** Wall-clock ceiling for one tick's command run. */
        const val MAX_TICK_NANOS = 12_000_000L

        /** Parallel pages/CEs must not stall the frame; they resume next tick. */
        const val MAX_PARALLEL_COMMANDS_PER_TICK = 4_000

        /** Longest single Wait: ten minutes at 60 fps (movie-length waits). */
        const val MAX_WAIT_FRAMES = 36_000

        /** Commands that open a skippable body closed by 499. */
        val BRANCH_OPENERS = setOf(111, 112, 170, 179, 401, 402, 420, 421)

        /** Loop openers; 176 only with a condition word (see isLoopOpener). */
        val LOOP_OPENERS = setOf(170, 179)

        /** Case headers of a condition/choice branch (401 family). */
        val CASE_HEADERS = setOf(401, 402, 420, 421)

        const val DEFAULT_RANDOM_SEED = 123456789
        private const val EXTRA_LEFT = -2
        private const val EXTRA_RIGHT = -3
        private const val EXTRA_FORCE = -4

        /** Decoded keys for CSelf 1600000..1600099 (see decodeVariableRef). */
        val SELF_VAR_KEYS = (-1_000_000 downTo -1_000_099).toSet()

        /** System variable keys (`Sys n`, raw `9_000_000 + n`): `-2_000_000 - n`. */
        fun sysVarKey(n: Int): Int = -2_000_000 - n
    }

    private var pendingChoiceTargets: List<Pair<Int, Boolean>> = emptyList() // (jumpOffset, isCancel)
    private var pendingChoiceCancel = false
    private var pendingChoiceCancelMode = Blocking.Choices.CANCEL_SEPARATE
    private var pendingChoiceExtra = 0

    /** Result of the most recent 102 choice, for inline 401/402/420/421 cases. */
    private var lastChoiceIndex = -1
    private var lastChoiceCancel = false
    private var lastBranchWasChoice = false
    private var lastConditionSatisfied = false

    private class Frame(
        val commands: List<EventCommand>,
        var pc: Int = 0,
        val root: Boolean = false,
        val commonEventId: Int? = null,
        val savedSelf: Map<Int, Int>? = null,
        val savedSelfStrings: Map<Int, String>? = null,
        val returnDestination: Int? = null,
        val returnSelfIndex: Int = -1,
    )

    data class ReservedCommonEvent(
        val id: Int,
        val selfVariables: Map<Int, Int>,
        val selfStrings: Map<Int, String>,
        val returnDestination: Int? = null,
        val returnSelfIndex: Int = -1,
    )

    private val reservedCommonEvents = ArrayDeque<ReservedCommonEvent>()

    fun takeReservedCommonEvents(): List<ReservedCommonEvent> {
        val out = reservedCommonEvents.toList()
        reservedCommonEvents.clear()
        return out
    }

    fun hasReservedCommonEvents(): Boolean = reservedCommonEvents.isNotEmpty()

    fun currentCommonEventId(): Int? =
        frames.asReversed().firstNotNullOfOrNull { it.commonEventId }

    /** True while a common event is anywhere in this runner's stack. */
    fun inCommonEvent(): Boolean = frames.any { it.commonEventId != null }

    /**
     * 1002 from a parallel runner: unwind this (main) event's whole
     * stack, but only inside a common event. A blocked message/choice
     * window goes with it, so a skip-recovery autorun can start next
     * tick instead of waiting for input.
     */
    fun abortMainEvent() {
        if (inCommonEvent()) {
            setMessageWindow(null)
            choiceMessage = null
            finishCurrentRun()
        }
    }

    /** Starts executing an event's command list, resetting any prior run. */
    fun start(commands: List<EventCommand>) {
        frames.clear()
        loops.clear()
        blocking = null
        finished = commands.isEmpty()
        if (commands.isNotEmpty()) frames.addLast(Frame(commands, root = true))
    }

    fun startCommonEvent(id: Int): Boolean {
        val body = commonEvents[id] ?: commonEventDefinitions.lastOrNull { it.id == id }?.commands
            ?: return false
        loadCommonSelves(id)
        frames.clear()
        loops.clear()
        blocking = null
        finished = body.isEmpty() && reservedCommonEvents.isEmpty()
        if (body.isNotEmpty()) frames.addLast(Frame(body, root = true, commonEventId = id))
        return true
    }

    fun startReservedCommonEvent(reserved: ReservedCommonEvent): Boolean {
        val body = commonEvents[reserved.id]
            ?: commonEventDefinitions.lastOrNull { it.id == reserved.id }?.commands
            ?: return false
        clearSelfVars()
        clearSelfStrings()
        variables.putAll(reserved.selfVariables)
        strings.putAll(reserved.selfStrings)
        frames.clear()
        loops.clear()
        blocking = null
        finished = body.isEmpty() && reservedCommonEvents.isEmpty()
        if (body.isNotEmpty()) {
            frames.addLast(
                Frame(
                    body, root = true, commonEventId = reserved.id,
                    returnDestination = reserved.returnDestination,
                    returnSelfIndex = reserved.returnSelfIndex,
                ),
            )
        }
        return true
    }

    private fun startNextReservedCommonEvent(): Boolean {
        val reserved = reservedCommonEvents.removeFirstOrNull() ?: return false
        val body = commonEvents[reserved.id]
            ?: commonEventDefinitions.lastOrNull { it.id == reserved.id }?.commands
            ?: return startNextReservedCommonEvent()
        clearSelfVars()
        clearSelfStrings()
        variables.putAll(reserved.selfVariables)
        strings.putAll(reserved.selfStrings)
        frames.clear()
        loops.clear()
        blocking = null
        finished = body.isEmpty()
        if (body.isNotEmpty()) {
            frames.addLast(
                Frame(
                    body, root = true, commonEventId = reserved.id,
                    returnDestination = reserved.returnDestination,
                    returnSelfIndex = reserved.returnSelfIndex,
                ),
            )
        }
        return true
    }

    private fun finishCurrentRun() {
        frames.clear()
        loops.clear()
        blocking = null
        if (parallelContext || !startNextReservedCommonEvent()) finished = true
    }

    /**
     * Advances one logical frame: executes commands until a blocking state is
     * reached, decrements active waits, and finishes cleanly when all frames
     * complete. Parallel runners should pass [MAX_PARALLEL_COMMANDS_PER_TICK].
     */
    fun tick(maxCommands: Int = MAX_COMMANDS_PER_TICK) {
        commandBudget = maxCommands.coerceAtLeast(1)
        if (finished) {
            if (parallelContext || !startNextReservedCommonEvent()) return
        }
        val current = blocking
        when (current) {
            is Blocking.Wait -> {
                // Waits count presented frames like picture tweens do;
                // expiring by wall clock would let a slow frame skip
                // the animation the wait is pacing.
                val remaining = current.remainingTicks - 1
                if (remaining <= 0) {
                    blocking = null
                    lastLoggedBlocking = null
                } else {
                    blocking = current.copy(remainingTicks = remaining)
                    logBlocking("Wait($remaining)")
                    return
                }
            }
            is Blocking.KeyWait -> {
                val key = pollInputKey(current.command)
                if (key != 0) {
                    val target = current.command.params.getOrNull(0)
                    if (target != null) variables[decodeVariableRef(target)] = key
                    host.onKeyConsumed()
                    blocking = null
                    lastLoggedBlocking = null
                    debugLog("KeyWait resolved key=$key")
                } else {
                    logBlocking("KeyWait params=${current.command.params.toList()}")
                    return
                }
            }
            is Blocking.MoveWait -> {
                if (host.onMoveFinished()) {
                    blocking = null
                    lastLoggedBlocking = null
                    debugLog("MoveWait resolved")
                } else {
                    logBlocking("MoveWait")
                    return
                }
            }
            is Blocking.Message -> {
                logBlocking("Message")
                return
            }
            is Blocking.Choices -> {
                logBlocking("Choices(${current.options.size})")
                return
            }
            is Blocking.StringInput -> {
                logBlocking("StringInput")
                return
            }
            null -> Unit
        }
        if (blocking != null) return // message/choice still unresolved
        runUntilBlocked()
    }

    /** Answers a blocked 122 name-entry form and resumes the event. */
    fun submitStringInput(value: String) {
        val input = blocking as? Blocking.StringInput ?: return
        strings[input.targetKey] = if (input.maxLength > 0) {
            value.take(input.maxLength)
        } else {
            value
        }
        blocking = null
        lastLoggedBlocking = null
    }

    /** Dismisses the current message window. */
    fun advance() {
        if (blocking is Blocking.Message) {
            blocking = null
            setMessageWindow(null)
            windowCloseGap = true
        }
    }

    /** Force-closes this runner's message/choice window (105 from parallel). */
    fun forceCloseWindow(): Boolean = when (blocking) {
        is Blocking.Message -> {
            blocking = null
            setMessageWindow(null)
            windowCloseGap = true
            true
        }
        is Blocking.Choices -> forceExitChoice()
        else -> false
    }

    /** Ends this run immediately (return to title / end game / load). */
    fun stopRun() {
        frames.clear()
        loops.clear()
        blocking = null
        reservedCommonEvents.clear()
        finished = true
    }

    /** Selects a visible choice option (0-based host index). */
    fun choose(index: Int) {
        val choices = blocking as? Blocking.Choices ?: return
        if (index < 0 || index >= choices.options.size) {
            cancelChoice()
            return
        }
        val position = choices.optionPositions.getOrElse(index) { index }
        finishChoice(position, cancel = false)
    }

    /**
     * Cancel key on a choice window. Returns false when the 102 command
     * forbids cancelling, so the host keeps the window open.
     */
    fun cancelChoice(): Boolean {
        val choices = blocking as? Blocking.Choices ?: return false
        return when (choices.cancelMode) {
            Blocking.Choices.CANCEL_NONE -> false
            Blocking.Choices.CANCEL_CHOICE -> {
                finishChoice(choices.cancelChoice, cancel = false)
                true
            }
            else -> {
                finishChoice(-1, cancel = true)
                true
            }
        }
    }

    /** Left/right key case of a choice window; false when not declared. */
    fun chooseExtraCase(left: Boolean): Boolean {
        val choices = blocking as? Blocking.Choices ?: return false
        if (left && !choices.leftCase) return false
        if (!left && !choices.rightCase) return false
        finishChoice(if (left) EXTRA_LEFT else EXTRA_RIGHT, cancel = true)
        return true
    }

    /** Force-exit case, issued by a parallel event; false when not declared. */
    fun forceExitChoice(): Boolean {
        val choices = blocking as? Blocking.Choices ?: return false
        if (!choices.forceExitCase) return false
        finishChoice(EXTRA_FORCE, cancel = true)
        return true
    }

    private fun finishChoice(position: Int, cancel: Boolean) {
        choiceMessage = null
        blocking = null
        setMessageWindow(null)
        windowCloseGap = true
        lastChoiceCancel = cancel
        lastBranchWasChoice = true
        val bodies = extractChoiceBodies()
        // Case headers are not always 1..N (title menus use 2/3/4); map the
        // option's original position onto the sorted case ids actually present.
        val orderedIds = bodies.cases.keys.sorted()
        val wolfIndex = orderedIds.getOrNull(position) ?: (position + 1)
        lastChoiceIndex = wolfIndex
        val body = when {
            position == EXTRA_LEFT -> bodies.left
            position == EXTRA_RIGHT -> bodies.right
            position == EXTRA_FORCE -> bodies.forceExit
            cancel -> bodies.cancel
            else -> bodies.cases[wolfIndex] ?: bodies.cancel
        } ?: emptyList()
        if (body.isNotEmpty()) frames.addLast(Frame(body, commonEventId = currentCommonEventId()))
        else if (bodies.resumedFromPc >= 0) frames.lastOrNull()?.let { it.pc = bodies.resumedFromPc }
    }

    /** True while a message/choice/wait is unresolved. */
    fun isBlocked(): Boolean = blocking != null || !finished && frames.isEmpty()

    /** PC of the innermost frame, for diagnostics. */
    fun currentPc(): Int = frames.lastOrNull()?.pc ?: -1

    fun currentBlocking(): Blocking? = blocking

    private var commandBudget = MAX_COMMANDS_PER_TICK

    private fun runUntilBlocked() {
        // Safety valve: a malformed event whose loop never blocks would
        // otherwise hang the render loop; cap work per tick and bail out.
        var executed = 0
        val deadline = System.nanoTime() + MAX_TICK_NANOS
        while (!finished && blocking == null) {
            if (frames.isEmpty()) {
                if (parallelContext || !startNextReservedCommonEvent()) {
                    finished = true
                    return
                }
                continue
            }
            val frame = frames.last()
            if (frame.pc >= frame.commands.size) {
                popFrame()
                continue
            }
            // Hold the next window for one frame after a close so
            // parallel events observe Sys12=0 (see windowCloseGap);
            // other commands after the close run immediately.
            val next = frame.commands[frame.pc]
            if (windowCloseGap && (next.commandType == 101 || next.commandType == 102)) {
                windowCloseGap = false
                return
            }
            execute(frame.commands[frame.pc++])
            executed++
            if (executed > commandBudget ||
                ((executed and 0xFFF) == 0 && System.nanoTime() >= deadline)
            ) {
                // Yield to the next tick instead of aborting the whole event
                // (party-init loops can be large right after New Game).
                return
            }
        }
    }

    private fun execute(command: EventCommand) {
        opcodeCensus.merge(command.commandType, 1, Int::plus)
        when (command.commandType) {
            0 -> Unit // blank padding line
            99 -> Unit // checkpoint
            101 -> showMessage(command)
            102 -> showChoices(command)
            103, 104 -> Unit // comment, and parameterless 104 lines in the example games
            105 -> {
                // Force Close Message: a parallel event dismisses the window
                // the main event is blocked on, so route through the host
                // when this runner is not the one showing it.
                if (blocking is Blocking.Message) {
                    blocking = null
                    setMessageWindow(null)
                    host.onMessageClosed()
                } else if (blocking is Blocking.Choices) {
                    if (!forceExitChoice()) host.onForceCloseMessage()
                } else {
                    host.onForceCloseMessage()
                }
            }
            106, 107 -> Unit // debug message / clear debug text
            111 -> evaluateNumberCondition(command)
            112 -> evaluateStringCondition(command)
            121 -> setVariable(command)
            122 -> setString(command)
            123 -> {
                // InputKey: params[0]=dest var; options carry wait_for_input in
                // bit7 (map-parser BasicOptions/KeyOptions). Poll-only forms
                // must not block when no key is down — title anti-repeat CEs
                // spin on non-waiting 123 until keys clear.
                val key = pollInputKey(command)
                val target = command.params.getOrNull(0)
                val waits = inputKeyWaits(command)
                if (target != null) {
                    variables[decodeVariableRef(target)] = key
                }
                when {
                    key == 0 && waits -> blocking = Blocking.KeyWait(command)
                    key != 0 && waits -> host.onKeyConsumed()
                }
            }
            124 -> setVariablePlus(command)
            125 -> host.onAutoInput(resolveCommandRefs(command))
            126 -> host.onBanInputCommand(command)
            130 -> teleport(command)
            140 -> host.onSound(command)
            150, 152 -> emitPicture(command)
            // Tone/transition parameters may be variable references in any
            // position (fade common events pass the duration that way).
            151, 160 -> {
                val resolved = resolveAllRefs(command)
                if (command.commandType == 160) {
                    val decoded = WolfScreenEffectState.decodeTransition(resolved.params)
                    // Type -2 does not overwrite the current selection.
                    if (decoded != null &&
                        decoded.maskId != WolfScreenEffectState.MASK_REUSE
                    ) {
                        transitionConfig = decoded
                    }
                }
                host.onScreenEffect(resolved)
            }
            161 -> host.onScreenEffect(command)
            162 -> {
                host.onScreenEffect(command)
                // Event lock: whole transition with the wait flag, the
                // to-black phase without it via black, else none.
                val lock = transitionConfig?.eventLockTicks(wolf3) ?: 0
                if (lock > 0) beginWaitTicks(lock)
            }
            170 -> beginLoop(command, remaining = null)
            171 -> breakLoop()
            172, 173 -> {
                val frame = frames.lastOrNull() ?: return
                if (frame.root || command.commandType == 173) {
                    while (frames.size > 1) popFrame()
                    if (frames.lastOrNull()?.returnDestination != null) popFrame()
                    finishCurrentRun()
                } else {
                    popFrame()
                    if (frames.isEmpty()) finishCurrentRun()
                }
            }
            174 -> {
                host.onReturnToTitle()
                stopRun()
            }
            175 -> {
                host.onEndGame()
                stopRun()
            }
            176 -> if (command.params.size >= 3) beginLoop2(command) else continueLoop()
            177 -> host.onStopNonPicture(true)
            178 -> host.onStopNonPicture(false)
            179 -> beginLoop(command, remaining = loopCount(command))
            180 -> beginWait(command)
            201 -> host.onMove(command)
            202 -> { blocking = Blocking.MoveWait(command) }
            212 -> Unit // label marker: resolved by 213 scans
            213 -> jumpToLabel(command)
            210 -> callCommonEventById(command, reserve = false)
            211 -> callCommonEventById(command, reserve = true)
            220 -> {
                // Save/load a slot directly: params[0] is 0 save /
                // 1 load, params[1] the slot. The basic system draws
                // its own save screen; a host selection here would
                // overlap the scripted window.
                val mode = command.params.getOrNull(0) ?: 0
                val rawSlot = command.params.getOrNull(1) ?: 0
                val slot = if (rawSlot >= 1_000_000) varValue(rawSlot) else rawSlot
                if (mode == 1) {
                    if (host.onLoad(slot)) stopRun()
                } else {
                    host.onSave(slot)
                }
            }
            221 -> {
                // Title/New Game scripts issue field/file 221 probes; only a
                // full-slot load may replace the live map.
                if (isFullSlotLoad(command)) {
                    // A successful load replaces the session; the issuing
                    // event does not resume. A missing slot just continues.
                    if (host.onLoad(saveLoadSlot(command))) stopRun()
                } else {
                    // Field probe: params[0]=result var, params[1]=save target.
                    val dest = command.params.getOrNull(0)
                    if (dest != null) {
                        val name = saveTargetName(command)
                        val rawField = command.params.getOrNull(2)
                        val field = rawField?.let {
                            if ((command.params.getOrNull(3) ?: 0) and 1 != 0) {
                                varValue(it)
                            } else {
                                it
                            }
                        }
                        if (field != null && (isStringRef(dest) || saveFieldIsString(field))) {
                            strings[decodeStringRef(dest)] = if (name.isBlank()) {
                                ""
                            } else {
                                host.onReadSaveString(name, field)
                            }
                        } else {
                            variables[decodeVariableRef(dest)] = when {
                                name.isBlank() -> 0
                                field != null -> host.onReadSaveNumber(name, field)
                                else -> if (host.onFileExists(name)) 1 else 0
                            }
                        }
                    }
                }
            }
            222 -> {
                if (isFullSlotLoad(command)) {
                    host.onSave(saveLoadSlot(command))
                } else {
                    val name = saveTargetName(command)
                    if (name.isNotBlank()) {
                        val rawField = command.params.getOrNull(2)
                        if (rawField != null) {
                            val field = if ((command.params.getOrNull(3) ?: 0) and 1 != 0) {
                                varValue(rawField)
                            } else {
                                rawField
                            }
                            val valueRef = command.params[0]
                            if (isStringRef(valueRef) || saveFieldIsString(field) ||
                                saveFieldIsString(valueRef)
                            ) {
                                val value = if (saveFieldIsString(valueRef) &&
                                    !isStringRef(valueRef)
                                ) {
                                    host.database()?.readStringRef(valueRef).orEmpty()
                                } else {
                                    strings[decodeStringRef(valueRef)].orEmpty()
                                }
                                host.onWriteSaveString(name, field, value)
                            } else {
                                // The value operand is a literal for plain
                                // numbers (gallery flags write 1), a
                                // reference otherwise.
                                val value = if (valueRef >= 1_000_000) {
                                    varValue(valueRef)
                                } else {
                                    valueRef
                                }
                                host.onWriteSaveNumber(name, field, value)
                            }
                        } else {
                            host.onSaveFile(name)
                        }
                    }
                }
            }
            230 -> host.onMoveDuringEvent(true)
            231 -> host.onMoveDuringEvent(false)
            240, 241, 242 -> host.onChipChange(command)
            // Database + XY-array family. GamePro.exe dispatches all six:
            // 250/251/252 to the database stores (sub_A23E80 / sub_A29180 /
            // sub_A29EA0) and 255/256/257 to the XY-array routines
            // (sub_A2ACA0 / sub_A2BD90 / sub_A2C500). WolfDatabase routes
            // them accordingly; see docs/wolf-ida-vm-reference.md.
            250, 251, 252, 255, 256, 257 -> host.onDatabase(command)
            270 -> host.onParty(command)
            280 -> host.onMapEffect(resolveCommandRefs(command))
            281 -> host.onScroll(resolveCommandRefs(command))
            290 -> host.onEffect(resolveCommandRefs(command))
            300 -> callCommonEventByName(command)
            401, 402 -> {
                // Case body marker: follows either a 102 choice or a 111/112
                // condition (true-case). Enter the body only when the source
                // branch matches. When the source is a condition whose multi-
                // case bodies are delimited by sibling headers, a matched case
                // must NOT fall through into its siblings: jumping to the end
                // of the branch and running the body as a sub-frame keeps the
                // parent pc past the branch.
                val enter = if (lastBranchWasChoice) {
                    (command.params.firstOrNull() ?: -1) == lastChoiceIndex && !lastChoiceCancel
                } else {
                    lastConditionSatisfied
                }
                if (!enter) skipCaseBody(frames.last(), command.branchDepth)
            }
            420, 421 -> {
                val enter = if (lastBranchWasChoice) lastChoiceCancel else !lastConditionSatisfied
                if (!enter) skipCaseBody(frames.last(), command.branchDepth)
            }
            498 -> loopEnd()
            499 -> Unit // branch end: natural flow
            1000 -> proFeature(command)
            // Pro runtime initialisation marker: no runtime effect.
            1001 -> Unit
            1002 -> proSkipMarker()
            else -> host.onUnhandled(command)
        }
    }

    private fun loopCount(command: EventCommand): Int? {
        // LoopTimes operators may reference a variable (>=1M); resolve it.
        // 0 runs the body zero times (skip the loop entirely). No count cap:
        // the per-tick command budget already yields long loops across
        // frames, and capping silently truncated legitimate init loops.
        return operandValue(command.params.firstOrNull() ?: 0).coerceAtLeast(0)
    }

    /** True when InputKey options request blocking until a key is pressed. */
    private fun inputKeyWaits(command: EventCommand): Boolean {
        // Byte 0 of the options word is BasicOptions/KeyOptions; bit 7 waits.
        val options = command.params.getOrNull(1) ?: return true
        return (options and 0x80) != 0
    }

    /**
     * Polls one 123 command. Byte 1 low nibble is the input kind
     * (0 basic, 1 keyboard, 2 pad, 3 mouse); bit 4 of byte 1 restricts
     * a keyboard/pad poll to the key code in params[2].
     */
    private fun pollInputKey(command: EventCommand): Int {
        val options = command.params.getOrNull(1) ?: 0
        val inputType = (options shr 8) and 0x0F
        if (inputType == 1 || inputType == 2) {
            val specific = if (options and 0x1000 != 0) {
                command.params.getOrNull(2)
            } else {
                null
            }
            return host.onKeyboardPoll(specific)
        }
        return filterInputKey(host.onKeyPoll(), command)
    }

    /** 123 basic-form key selection: low nibble direction set, bits
     *  4/5/6 confirm/cancel/sub. Zero selection accepts any key. */
    private fun filterInputKey(key: Int, command: EventCommand): Int {
        if (key == 0) return 0
        val options = command.params.getOrNull(1) ?: 0
        if (((options shr 8) and 0x0F) != 0) return key
        if ((options and 0x7F) == 0) return key
        val directions = when (options and 0x0F) {
            1, 2 -> setOf(2, 4, 6, 8)
            3 -> setOf(8)
            4 -> setOf(2)
            5 -> setOf(4)
            6 -> setOf(6)
            7 -> setOf(8, 2)
            8 -> setOf(4, 6)
            else -> emptySet()
        }
        return if (key in directions ||
            ((options and 0x10) != 0 && key == 10) ||
            ((options and 0x20) != 0 && key == 11) ||
            ((options and 0x40) != 0 && key == 7)
        ) key else 0
    }

    /**
     * 176 with a condition word opens a loop; bare 176 is the basic
     * system's continue-to-loop-top marker at the end of a branch.
     */
    private fun isLoopOpener(command: EventCommand): Boolean =
        command.commandType in LOOP_OPENERS ||
            (command.commandType == 176 && command.params.size >= 3)

    /** Bare 176: jump back to the innermost loop top, popping any
     *  case/common-event sub-frames between here and that loop. */
    private fun continueLoop() {
        val marker = loops.lastOrNull() ?: return
        if (frames.none { it === marker.frame }) return
        while (frames.isNotEmpty() && frames.last() !== marker.frame) {
            popFrame()
        }
        if (frames.lastOrNull() !== marker.frame) return
        val remaining = marker.remaining
        if (remaining != null) {
            if (remaining <= 1) {
                breakLoop()
                return
            }
            marker.remaining = remaining - 1
        }
        marker.frame.pc = marker.startPc
    }

    private fun beginLoop(command: EventCommand, remaining: Int?) {
        val frame = frames.lastOrNull() ?: return
        if (remaining != null && remaining <= 0) {
            // Zero iterations: skip the body up to the matching loop end.
            var pending = 1
            while (frame.pc < frame.commands.size) {
                val c = frame.commands[frame.pc]
                frame.pc++
                if (isLoopOpener(c)) pending++
                else if (c.commandType == 498) {
                    pending--
                    if (pending == 0) break
                }
            }
            return
        }
        loops.addLast(LoopMarker(frame, frame.pc, remaining, conditionParams = null))
    }

    private fun beginLoop2(command: EventCommand) {
        val frame = frames.lastOrNull() ?: return
        // Loop2 re-checks its condition params at the closing 498.
        loops.addLast(LoopMarker(frame, frame.pc, remaining = null, conditionParams = command.params))
    }

    private fun loopEnd() {
        val frame = frames.lastOrNull() ?: return
        // Discard markers from already-popped frames.
        loops.removeAll { it.frame !== frame }
        val marker = loops.lastOrNull() ?: return
        if (marker.conditionParams != null) {
            // Loop2: continue while the first condition pair still holds.
            val p = marker.conditionParams
            val continueLoop = if (p.size >= 3) {
                compare(varValue(p[0]), p[2], operandValue(p[1]))
            } else {
                false
            }
            if (continueLoop) {
                frame.pc = marker.startPc
            } else {
                loops.removeLast()
            }
        } else if (marker.remaining != null) {
            val remaining = marker.remaining!! - 1
            if (remaining > 0) {
                marker.remaining = remaining
                frame.pc = marker.startPc
            } else {
                loops.removeLast()
            }
        } else {
            frame.pc = marker.startPc
        }
    }

    private fun breakLoop() {
        // Choice/common-event subframes often issue BreakLoop for a loop that
        // lives on a parent frame. Target that frame instead of wiping parent
        // markers with a subframe-local filter.
        val marker = loops.lastOrNull() ?: return
        val frame = marker.frame
        while (frames.isNotEmpty() && frames.last() !== frame) {
            popFrame()
        }
        if (frames.lastOrNull() !== frame) return
        loops.removeLast()
        debugLog("BreakLoop -> skip to end depth=${frames.size}")
        // Skip forward past the matching loop-end marker (498), accounting for
        // nested loop constructs so an inner 498 cannot end an outer loop early.
        var pending = 1
        while (frame.pc < frame.commands.size) {
            val command = frame.commands[frame.pc]
            frame.pc++
            if (isLoopOpener(command)) pending++
            else if (command.commandType == 498) {
                pending--
                if (pending == 0) break
            }
        }
    }

    private fun jumpToLabel(command: EventCommand) {
        val targetParam = command.params.firstOrNull()
        val targetString = command.strings.firstOrNull()?.takeIf { it.isNotBlank() }?.let { expandText(it) }
        if (targetParam == null && targetString == null) return
        fun matches(candidate: EventCommand): Boolean {
            if (candidate.commandType != 212) return false
            if (targetString != null) {
                return candidate.strings.firstOrNull() == targetString
            }
            return candidate.params.firstOrNull() == targetParam
        }
        // Search from the innermost frame outward: condition/choice case bodies
        // are temporary sub-frames, while labels live on the enclosing event.
        for (frameIndex in frames.indices.reversed()) {
            val frame = frames[frameIndex]
            for (i in frame.pc until frame.commands.size) {
                if (matches(frame.commands[i])) {
                    while (frames.size - 1 > frameIndex) popFrame()
                    frame.pc = i + 1
                    return
                }
            }
            for (i in 0 until frame.pc) {
                if (matches(frame.commands[i])) {
                    while (frames.size - 1 > frameIndex) popFrame()
                    frame.pc = i + 1
                    return
                }
            }
        }
    }

    private fun beginKeyWait(command: EventCommand) {
        blocking = Blocking.KeyWait(command)
    }

    /** Normalizes Picture and LoadPictureCustom into the picture-state command shape. */
    private fun emitPicture(command: EventCommand) {
        val resolved = resolveCommandRefs(command).copy(commandType = 150)
        val expandedStrings = command.strings.map { str ->
            WolfText.interpolate(str, variables, strings, host.database())
        }
        val withExpanded = resolved.copy(strings = expandedStrings)
        // File-from-string forms keep a CSelf/string id in the raw params;
        // copy that resolved filename into the picture command before the host
        // applies it to WolfPictureState.
        if (expandedStrings.all { it.isBlank() }) {
            // Geometry operands are CSelf refs too, so take the last ref
            // that actually holds a string, not the first ref in the word.
            val path = command.params.drop(1)
                .filter { it in 1_600_000..1_699_999 || it in 3_000_000..3_000_999 }
                .mapNotNull { strings[decodeStringRef(it)] }
                .lastOrNull { it.isNotBlank() }
            host.onPicture(
                if (path == null) withExpanded
                else withExpanded.copy(strings = listOf(expandText(path))),
            )
        } else {
            host.onPicture(withExpanded)
        }
    }

    private fun expandText(text: String): String =
        host.expandText(WolfText.interpolate(text, variables, strings, host.database()))

    /**
     * Engine-maintained message system variables: Sys0 carries the `@NN`
     * prefix of the current message (face/window scripts key off it) and
     * Sys12 is 1 while a message window is up, which is what the basic
     * system's window common event waits on. A choice alone does not
     * raise it, or the title menu summons an empty message frame.
     */
    private fun setMessageWindow(text: String?) {
        if (text != null) {
            val trimmed = text.trimStart()
            if (trimmed.startsWith('@')) {
                trimmed.drop(1).takeWhile { it.isDigit() }.toIntOrNull()?.let {
                    variables[sysVarKey(0)] = it
                }
            }
            variables[sysVarKey(12)] = 1
        } else {
            variables[sysVarKey(12)] = 0
            variables[sysVarKey(0)] = -1
        }
    }

    private fun showMessage(command: EventCommand) {
        val joined = command.strings.joinToString("\n")
        setMessageWindow(joined)
        val text = expandText(joined).ifBlank { "…" }
        val next = frames.lastOrNull()?.let { it.commands.getOrNull(it.pc) }
        if (next?.commandType == 102 && next.strings.any { it.isNotBlank() }) {
            choiceMessage = text
        } else {
            choiceMessage = null
            blocking = Blocking.Message(text)
        }
        host.onMessage(text)
    }

    private fun showChoices(command: EventCommand) {
        // 102 options word (wolfrpg-map-parser Options): low byte packs the
        // choice count in the low nibble and the cancel case in the high
        // nibble (0 separate, 1 none, n+2 = choice n); the next byte flags
        // left/right/force-exit cases. Commands without params keep the
        // legacy separate-cancel behaviour.
        val word = command.params.getOrNull(0)
        val cancelNibble = if (word == null) 0 else (word ushr 4) and 0x0F
        val extra = if (word == null) 0 else (word ushr 8) and 0xFF
        val cancelMode = when {
            word == null || cancelNibble == 0 -> Blocking.Choices.CANCEL_SEPARATE
            cancelNibble == 1 -> Blocking.Choices.CANCEL_NONE
            else -> Blocking.Choices.CANCEL_CHOICE
        }
        // Blank options (including \s[?]/\v[?] expanding to nothing) are not
        // shown or selectable; keep each visible option's original position
        // so it still maps onto its case body.
        val expanded = command.strings.map { expandText(it) }
        val visible = expanded.withIndex().filter { it.value.isNotBlank() }
        val options = if (visible.isEmpty()) listOf("…") else visible.map { it.value }
        val positions = if (visible.isEmpty()) listOf(0) else visible.map { it.index }
        if (choiceMessage == null) setMessageWindow(null)
        blocking = Blocking.Choices(
            options = options,
            optionPositions = positions,
            cancelMode = cancelMode,
            cancelChoice = if (cancelMode == Blocking.Choices.CANCEL_CHOICE) cancelNibble - 2 else -1,
            leftCase = extra and 0x01 != 0,
            rightCase = extra and 0x02 != 0,
            forceExitCase = extra and 0x04 != 0,
        )
        pendingChoiceCancelMode = cancelMode
        pendingChoiceExtra = extra
        host.onChoices(options)
    }

    private class ChoiceBodies(
        val cases: MutableMap<Int, List<EventCommand>> = mutableMapOf(),
        var cancel: List<EventCommand>? = null,
        val specials: MutableList<List<EventCommand>> = mutableListOf(),
        var left: List<EventCommand>? = null,
        var right: List<EventCommand>? = null,
        var forceExit: List<EventCommand>? = null,
        /** Position after the full choices region; -1 while unknown. */
        var resumedFromPc: Int = -1,
    )

    /**
     * Consumes the choice-case region following a 102 command: sibling
     * `[401 index]` / `[402|420|421]` special cases demarcated by their
     * headers, closed by one 499. Returns extracted bodies and moves the
     * enclosing frame past the region.
     */
    private fun extractChoiceBodies(): ChoiceBodies {
        val result = ChoiceBodies()
        val frame = frames.lastOrNull() ?: return result

        // Cases are demarcated by sibling headers and one 499 closes the
        // whole cluster. Inside a case, 102/111/112 open a nested cluster
        // closed by its own 499 and loops are closed by 498; case headers
        // open nothing. A header or 499 therefore ends the case only at
        // zero depth on both counts.
        while (frame.pc < frame.commands.size &&
            frame.commands[frame.pc].commandType in CASE_HEADERS
        ) {
            val header = frame.commands[frame.pc]
            val activeIndex = if (header.commandType == 401) {
                header.params.firstOrNull() ?: -1
            } else {
                null // cancel/special case
            }
            val isCancel = header.commandType != 401
            frame.pc++
            val bodyStart = frame.pc
            var bodyEnd = frame.commands.size
            var clusterDepth = 0
            var loopDepth = 0
            while (frame.pc < frame.commands.size) {
                val commandType = frame.commands[frame.pc].commandType
                if (clusterDepth == 0 && loopDepth == 0) {
                    if (commandType in CASE_HEADERS) {
                        bodyEnd = frame.pc
                        break
                    }
                    if (commandType == 499) {
                        bodyEnd = frame.pc
                        frame.pc++ // consume the cluster terminator
                        break
                    }
                }
                when (commandType) {
                    102, 111, 112 -> clusterDepth++
                    499 -> if (clusterDepth > 0) clusterDepth--
                    170, 179 -> loopDepth++
                    176 -> if (isLoopOpener(frame.commands[frame.pc])) loopDepth++
                    498 -> if (loopDepth > 0) loopDepth--
                }
                frame.pc++
            }
            val segment = frame.commands.subList(bodyStart, bodyEnd).toList()
            if (isCancel) result.specials += segment
            else activeIndex?.let { result.cases[it] = segment }
        }
        result.resumedFromPc = frame.pc
        // Special bodies follow the choice cases in declaration order:
        // separate cancel first, then left, right and force-exit cases for
        // whichever of those the 102 options word declared.
        var specialIndex = 0
        if (pendingChoiceCancelMode == Blocking.Choices.CANCEL_SEPARATE) {
            result.cancel = result.specials.getOrNull(specialIndex++)
        }
        if (pendingChoiceExtra and 0x01 != 0) result.left = result.specials.getOrNull(specialIndex++)
        if (pendingChoiceExtra and 0x02 != 0) result.right = result.specials.getOrNull(specialIndex++)
        if (pendingChoiceExtra and 0x04 != 0) result.forceExit = result.specials.getOrNull(specialIndex++)
        // Legacy streams without declared extras: any remaining special body
        // is the cancel body.
        if (result.cancel == null) result.cancel = result.specials.getOrNull(specialIndex)
        return result
    }

    private fun evaluateNumberCondition(command: EventCommand) {
        // Real-data layout: params are packed from the leading
        // mode value ([0]) + condition triplets {variableRef, value, operator};
        // the loop is bounded by the real param count. The first satisfied
        // condition enters its case; otherwise the whole branch is skipped.
        val p = command.params
        // Low nibble is the condition count; upper bits are mode flags
        // (seen as 0x11/0x12/0x13 in title/menu scripts).
        val wantCount = (p.getOrNull(0) ?: 0).and(0x0F).coerceAtLeast(0)
        var satisfied = false
        var matchedCases = 0
        var i = 1
        while (matchedCases < wantCount && i + 2 < p.size) {
            val expected = operandValue(p[i + 1])
            val operatorCode = p[i + 2]
            // The left side is a full operand too: packed database
            // references and string variables must resolve, not read 0.
            val actual = varValue(p[i])
            if (compare(actual, operatorCode, expected)) {
                satisfied = true
                break
            }
            i += 3
            matchedCases++
        }
        lastConditionSatisfied = satisfied
        lastBranchWasChoice = false
        if (!satisfied) {
            val frame = frames.lastOrNull()
            val nextCommandType = frame?.commands?.getOrNull(frame.pc)?.commandType
            if (nextCommandType !in CASE_HEADERS) {
                skipCurrentBranch()
            }
            return
        } else {
            // Run ONLY the matched case body as a sub-frame and continue the
            // parent after the branch: sibling case bodies are demarcated by
            // the 401-family headers, so linear flow would fall through into
            // the next case otherwise.
            val frame = frames.lastOrNull()
            if (frame == null || p.size <= 4) return
            val headerPc = frame.pc
            var caseIndex = 0
            var cursor = headerPc
            // Walk sibling case headers: the k-th satisfied case body ends at
            // the next case header / balancing 499 / list end.
            while (cursor < frame.commands.size) {
                val head = frame.commands[cursor]
                if (head.commandType !in CASE_HEADERS) break
                val endPc = caseBodyEnd(frame, cursor)
                if (caseIndex == matchedCases) {
                    val body = frame.commands.subList(cursor, endPc).toList()
                    frame.pc = branchEndAfter(frame, endPc)
                    // Case bodies are nested frames; root=true would make 172
                    // BreakEvent wipe the whole interpreter (title/chapter CEs).
                    if (body.isNotEmpty()) frames.addLast(Frame(body, root = false, commonEventId = currentCommonEventId()))
                    return
                }
                caseIndex++
                cursor = endPc
            }
        }
    }

    /** Pure walk: pc of the first command after the case body at [headerPc]. */
    private fun caseBodyEnd(frame: Frame, headerPc: Int): Int {
        var pc = headerPc + 1
        while (pc < frame.commands.size) {
            val type = frame.commands[pc].commandType
            when (type) {
                499 -> return pc + 1
                in CASE_HEADERS -> return pc
                111, 112 -> pc = conditionClusterEnd(frame, pc)
                170, 179 -> pc = loopBodyEnd(frame, pc)
                176 -> pc = if (isLoopOpener(frame.commands[pc])) {
                    loopBodyEnd(frame, pc)
                } else {
                    pc + 1
                }
                else -> pc++
            }
        }
        return pc
    }

    /** Pure walk: pc after a 111/112 and its whole case-cluster. */
    private fun conditionClusterEnd(frame: Frame, condPc: Int): Int {
        var pc = condPc + 1
        while (pc < frame.commands.size) {
            val c = frame.commands[pc]
            if (c.commandType !in CASE_HEADERS) return pc
            pc = caseBodyEnd(frame, pc)
        }
        return pc
    }

    /** Pure walk: pc after an open loop body (to its balancing 498). */
    private fun loopBodyEnd(frame: Frame, loopPc: Int): Int {
        var pc = loopPc + 1
        var depth = 1
        while (pc < frame.commands.size && depth > 0) {
            val type = frame.commands[pc].commandType
            when (type) {
                170, 179 -> {
                    depth++
                    pc++
                }
                176 -> {
                    if (isLoopOpener(frame.commands[pc])) depth++
                    pc++
                }
                498 -> {
                    depth--
                    pc++
                }
                111, 112 -> pc = conditionClusterEnd(frame, pc)
                in CASE_HEADERS -> pc = caseBodyEnd(frame, pc)
                else -> pc++
            }
        }
        return pc
    }

    /** Pure walk: skip remaining sibling cases after [afterBodyPc]. */
    private fun branchEndAfter(frame: Frame, afterBodyPc: Int): Int {
        var pc = afterBodyPc
        while (pc < frame.commands.size) {
            val c = frame.commands[pc]
            if (c.commandType !in CASE_HEADERS) return pc
            pc = caseBodyEnd(frame, pc)
        }
        return pc
    }

    private fun evaluateStringCondition(command: EventCommand) {
        // params[0] low nibble is the case count, params[1..] the string
        // refs, strings[i] the literal case i compares against.
        val count = ((command.params.firstOrNull() ?: 0) and 0x0F).coerceAtLeast(0)
        var matched = -1
        for (index in 0 until count) {
            val rawRef = command.params.getOrNull(1 + index) ?: break
            val expected = command.strings.getOrNull(index).orEmpty()
            if ((strings[decodeStringRef(rawRef)] ?: "") == expected) {
                matched = index
                break
            }
        }
        lastConditionSatisfied = matched >= 0
        lastBranchWasChoice = false
        if (matched < 0) {
            val nextIsCase = frames.lastOrNull()?.let { frame ->
                frame.commands.getOrNull(frame.pc)?.commandType in CASE_HEADERS
            } ?: false
            if (!nextIsCase) skipCurrentBranch()
            return
        }
        if (count <= 1) return
        val frame = frames.lastOrNull() ?: return
        var caseIndex = 0
        var cursor = frame.pc
        while (cursor < frame.commands.size) {
            if (frame.commands[cursor].commandType !in CASE_HEADERS) break
            val endPc = caseBodyEnd(frame, cursor)
            if (caseIndex == matched) {
                val body = frame.commands.subList(cursor, endPc).toList()
                frame.pc = branchEndAfter(frame, endPc)
                if (body.isNotEmpty()) frames.addLast(Frame(body, root = false, commonEventId = currentCommonEventId()))
                return
            }
            caseIndex++
            cursor = endPc
        }
    }

    internal fun compare(actual: Int, operatorCode: Int, expected: Int): Boolean = when (operatorCode) {
        0 -> actual > expected
        1 -> actual >= expected
        2 -> actual == expected
        3 -> actual <= expected
        4 -> actual < expected
        5 -> actual != expected
        6 -> (actual and expected) != 0
        else -> false
    }

    private fun setVariable(command: EventCommand) {
        // Set Variable (121): params[3] packs the assignment op in bits
        // 8..11 and the calculation between params[1] and params[2] in
        // bits 12..15.
        //   calculation: 0 +, 1 -, 2 *, 3 /, 4 %, 5 bitwise AND,
        //                6 random in [a, b] inclusive, 7 bitwise OR,
        //                8 bitwise XOR, 9 signed shift (left by b,
        //                right when b is negative), 15 nothing (a)
        //   assignment:  0 =, 1 +=, 2 -=, 3 *=, 4 /=, 5 %=,
        //                6 lower bound (max), 7 upper bound (min), 8 abs,
        //                9 plain set, or angle[x10] of slope (a = X,
        //                b = Y) when the calculation is 15,
        //                10 sin[x1000] of the calculated angle[x10],
        //                11 cos[x1000] of it, 12 square root
        // Low bits: 0 clamps the result to +-999999, 2/3 keep the
        // left/right operand literal even in a reference range, 4/5/6
        // dereference the destination/left/right operand one more time.
        // Bit 16 with a fifth parameter applies the same operation to
        // that many further consecutive variables: menu scripts scale a
        // whole x/y/width/height block by the coordinate ratio and then
        // divide the block by ten in one command.
        val p = command.params
        if (p.isEmpty()) return
        val packed = p.getOrElse(3) { 0 }
        if (packed and 0x02 != 0) {
            // Real-number mode has no integer-bank equivalent; the
            // integer result below is what scripts can observe here.
            reportSubform("121 real-number mode")
        }
        val extra = if (packed and 0x1_0000 != 0) {
            p.getOrElse(4) { 0 }.coerceIn(0, 100_000)
        } else {
            0
        }
        for (offset in 0..extra) {
            setOneVariable(p[0] + offset, p, packed)
        }
    }

    private fun setOneVariable(targetRawIn: Int, p: IntArray, packed: Int) {
        fun operand(raw: Int, literal: Boolean, indirect: Boolean): Int = when {
            literal -> raw
            indirect -> operandValue(operandValue(raw))
            else -> operandValue(raw)
        }
        val a = operand(p.getOrElse(1) { 0 }, packed and 0x04 != 0, packed and 0x20 != 0)
        val b = operand(p.getOrElse(2) { 0 }, packed and 0x08 != 0, packed and 0x40 != 0)
        val calc = (packed ushr 12) and 0x0F
        val value = when (calc) {
            0 -> a + b
            1 -> a - b
            2 -> a * b
            3 -> if (b != 0) a / b else 0
            4 -> if (b != 0) a % b else 0
            5 -> a and b
            6 -> randomInRange(a, b)
            7 -> a or b
            8 -> a xor b
            9 -> signedShift(a, b)
            15 -> a
            else -> {
                reportSubform("121 calculation $calc")
                return
            }
        }
        val targetRaw = if (packed and 0x10 != 0) operandValue(targetRawIn) else targetRawIn
        val target = decodeVariableRef(targetRaw)
        val assignment = (packed ushr 8) and 0x0F
        val current = if (targetRaw >= 1_000_000_000) varValue(targetRaw) else variables[target] ?: 0
        val result = when {
            assignment == 9 && calc == 15 -> angleOfSlope(a, b)
            assignment == 0 || assignment == 9 -> value
            assignment in 1..8 || assignment in 10..12 ->
                applyAssignment(current, value, assignment)
            else -> {
                reportSubform("121 assignment $assignment")
                return
            }
        }
        val clamped = if (packed and 0x01 != 0) {
            result.coerceIn(-999_999, 999_999)
        } else {
            result
        }
        if (targetRaw >= 1_000_000_000) {
            host.database()?.writeRef(targetRaw, clamped)
        } else {
            variables[target] = clamped
        }
    }

    /** Assignment operators shared by 121 and 124 (see [setVariable]). */
    private fun applyAssignment(current: Int, value: Int, assignment: Int): Int =
        when (assignment) {
            1 -> current + value
            2 -> current - value
            3 -> current * value
            4 -> if (value != 0) current / value else 0
            5 -> if (value != 0) current % value else 0
            6 -> maxOf(current, value)
            7 -> minOf(current, value)
            8 -> kotlin.math.abs(value)
            10 -> sinX1000(value)
            11 -> cosX1000(value)
            12 -> integerSqrt(value)
            else -> value
        }

    /** 121 calculation 9: left by [by], arithmetic right when negative. */
    private fun signedShift(value: Int, by: Int): Int = when {
        by >= 32 -> 0
        by <= -32 -> if (value < 0) -1 else 0
        by >= 0 -> value shl by
        else -> value shr -by
    }

    /** Floor of the square root; negative inputs read as 0. */
    private fun integerSqrt(value: Int): Int =
        if (value <= 0) 0 else kotlin.math.sqrt(value.toDouble()).toInt()

    /** Angle[x10] of the slope (x, y); 0 = right, growing clockwise (y down). */
    private fun angleOfSlope(x: Int, y: Int): Int {
        if (x == 0 && y == 0) return 0
        val degrees = kotlin.math.atan2(y.toDouble(), x.toDouble()) * 180.0 / kotlin.math.PI
        val scaled = kotlin.math.round(degrees * 10.0).toInt()
        return ((scaled % 3600) + 3600) % 3600
    }

    private fun sinX1000(angleX10: Int): Int =
        kotlin.math.round(kotlin.math.sin(angleX10 * kotlin.math.PI / 1800.0) * 1000.0).toInt()

    private fun cosX1000(angleX10: Int): Int =
        kotlin.math.round(kotlin.math.cos(angleX10 * kotlin.math.PI / 1800.0) * 1000.0).toInt()

    /**
     * Inclusive random in [low, high] (either order). One LCG step per roll;
     * the Rust mirror uses the identical recurrence so the differential
     * corpus can pin random results.
     */
    fun randomInRange(low: Int, high: Int): Int {
        val lo = minOf(low, high).toLong()
        val hi = maxOf(low, high).toLong()
        randomState = randomState * 1103515245 + 12345
        val roll = (randomState ushr 1).toLong() and 0x7FFF_FFFFL
        return (lo + roll % (hi - lo + 1)).toInt()
    }

    /** Resolves a 121 operand: values in variable-reference ranges are refs. */
    private fun operandValue(raw: Int): Int =
        if (raw >= 1_000_000) varValue(raw) else raw

    private fun varValue(ref: Int): Int = when (ref) {
        // 8000000+X: random value from 0 to X, rolled on every read.
        in 8_000_000..8_999_999 -> randomInRange(0, ref - 8_000_000)
        // 3000000+X: string variable read as a number (leading numeric prefix).
        in 3_000_000..3_999_999 -> stringToNumber(strings[ref - 3_000_000].orEmpty())
        // Packed database operand (user/changeable/system bands).
        in 1_000_000_000..Int.MAX_VALUE -> host.database()?.readRef(ref) ?: 0
        else -> variables[decodeVariableRef(ref)] ?: 0
    }

    /** "234" -> 234, "82g1A" -> 82, "A42" -> 0, "-7x" -> -7. */
    private fun stringToNumber(text: String): Int {
        val match = Regex("""^\s*([+-]?\d+)""").find(text) ?: return 0
        return match.groupValues[1].toLongOrNull()
            ?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt() ?: 0
    }

    /**
     * Operand resolution including the position-addressing references:
     * 9100000+10*event+field, 9180000+10*member+field (member 0 is the
     * hero), 9190000+field (this event). Their shadow/direction field
     * numbers (5/6) differ from the 124 character fields (8/5).
     */
    private fun operandValueHost(raw: Int): Int {
        val (target, field) = when (raw) {
            in 9_100_000..9_179_999 -> {
                val rest = raw - 9_100_000
                (rest / 10) to (rest % 10)
            }
            in 9_180_000..9_189_999 -> {
                val rest = raw - 9_180_000
                (-2 - rest / 10) to (rest % 10)
            }
            in 9_190_000..9_199_999 -> -1 to (raw - 9_190_000)
            else -> return operandValue(raw)
        }
        val characterField = when (field) {
            5 -> 8
            6 -> 5
            else -> field
        }
        return host.onCharacterQuery(target, characterField) ?: 0
    }

    private fun setVariablePlus(command: EventCommand) {
        // Header word: byte 0 options, byte 1 packs the assignment
        // operator in its low nibble and the query kind in its high
        // nibble (1 character, 2 position, 3 other, 4 picture). The
        // position kind keeps its field selector in byte 2, so the
        // layer-tag forms read [dest, 0x082000, xRef, yRef] (layer 1)
        // and [dest, 0x092000, xRef, yRef] (layer 2). A kind outside
        // 1..4 and a field the host cannot answer read as 0 and are
        // reported once, never as a stray operand value.
        val p = command.params
        if (p.isEmpty()) return
        val header = p.getOrNull(1) ?: 0
        val kind = (header shr 12) and 0x0F
        val value = when (kind) {
            1 -> {
                val field = p.getOrNull(3) ?: 0
                val answer = host.onCharacterQuery(
                    operandValueHost(p.getOrNull(2) ?: 0),
                    field,
                )
                if (answer == null && field !in 0..18 && field != 28 && field != 29) {
                    reportSubform("124 character field $field")
                }
                answer ?: 0
            }
            2 -> {
                val field = (header shr 16) and 0xFF
                val answer = host.onPositionQuery(
                    field,
                    operandValueHost(p.getOrNull(2) ?: 0),
                    operandValueHost(p.getOrNull(3) ?: 0),
                )
                if (answer == null) reportSubform("124 position field $field")
                answer ?: 0
            }
            3 -> {
                val field = p.getOrNull(2) ?: 0
                // Fields the interpreter itself owns: the running
                // common event and the program counter.
                when (field) {
                    17 -> currentCommonEventId() ?: -1
                    19 -> frames.lastOrNull()?.pc ?: 0
                    else -> {
                        val answer = host.onOtherQuery(field)
                        if (answer == null) reportSubform("124 other field $field")
                        answer ?: 0
                    }
                }
            }
            4 -> {
                val field = p.getOrNull(3) ?: 0
                val answer = host.onPictureQuery(
                    operandValueHost(p.getOrNull(2) ?: 0),
                    field,
                )
                if (answer == null) reportSubform("124 picture field $field")
                answer ?: 0
            }
            else -> {
                reportSubform("124 kind $kind")
                0
            }
        }
        val assignment = (header shr 8) and 0x0F
        if (assignment > 12) {
            reportSubform("124 assignment $assignment")
            return
        }
        val dest = decodeVariableRef(p[0])
        val current = variables[dest] ?: 0
        variables[dest] = applyAssignment(current, value, assignment)
    }

    private fun setString(command: EventCommand) {
        val p = command.params
        if (p.isEmpty()) return
        val options = p.getOrNull(1) ?: 0
        // Bit 4: the destination word names a numeric variable holding
        // the string-variable reference to write.
        val target = if (options and 0x10 != 0) {
            decodeStringRef(varValue(p[0]))
        } else {
            decodeStringRef(p[0])
        }
        // User-input form: options low nibble 3, params[2] max length.
        if ((options and 0x0F) == 3 && command.strings.all { it.isEmpty() }) {
            val maxLength = p.getOrNull(2) ?: 0
            val current = strings[target].orEmpty()
            val value = host.onStringInput(maxLength, current)
            if (value == null) {
                blocking = Blocking.StringInput(maxLength, current, target)
            } else {
                strings[target] = if (maxLength > 0) value.take(maxLength) else value
            }
            return
        }
        // Options low nibble is the source kind (0 literal, 1 string
        // variable, 2 packed database reference held in a variable,
        // 3 keyboard input above); bits 8..11 are the operation:
        // 0 assign, 1 append, 2 first line of the source, 3 cut the
        // first line off the source, 4 cut its first character,
        // 5 read the named file, 6 write the named file, 7 list the
        // named directory, 8 delete a substring of the target,
        // 9 replace a substring, 10/11 the part of the target before /
        // after the delimiter (the source value).
        val sourceKind = options and 0x0F
        val operation = (options shr 8) and 0x0F
        if (sourceKind > 3) reportSubform("122 source kind $sourceKind")
        val sourceKey = p.getOrNull(2)?.let(::decodeStringRef)
        val value = when (sourceKind) {
            1 -> systemKeyName(p.getOrNull(2)) ?: sourceKey?.let { strings[it] }.orEmpty()
            2 -> {
                val packed = p.getOrNull(2)?.let(::varValue) ?: 0
                host.database()?.readStringRef(packed) ?: "<<ERROR>>"
            }
            else -> expandText(command.strings.firstOrNull().orEmpty())
        }
        // Hidden pseudo-commands ride in a literal assign (and in the
        // read-file operation, whose source is the query itself).
        if ((operation == 0 || operation == 5) && sourceKind == 0) {
            if (value.startsWith("<<GET_FILE_EXIST>>")) {
                val file = value.removePrefix("<<GET_FILE_EXIST>>").trim()
                strings[target] = if (host.onFileExists(file)) "1" else "0"
                return
            }
            if (value.startsWith("<<GET_DIRECTORY_EXIST>>")) {
                val dir = value.removePrefix("<<GET_DIRECTORY_EXIST>>").trim()
                strings[target] = if (host.onDirectoryExists(dir)) "1" else "0"
                return
            }
            if (value.startsWith("<<DEL_FILE>>")) {
                val file = value.removePrefix("<<DEL_FILE>>").trim()
                strings[target] =
                    if (file.isNotEmpty() && host.onDeleteFile(file)) "1" else "0"
                return
            }
        }
        val current = strings[target].orEmpty()
        strings[target] = when (operation) {
            0 -> value
            1 -> current + value
            2 -> value.substringBefore('\n').removeSuffix("\r")
            3, 4 -> {
                val (head, rest) = if (operation == 3) {
                    val split = value.indexOf('\n')
                    if (split >= 0) {
                        value.substring(0, split).removeSuffix("\r") to
                            value.substring(split + 1)
                    } else {
                        value to ""
                    }
                } else if (value.isNotEmpty()) {
                    val first = value.codePointAt(0)
                    val width = Character.charCount(first)
                    value.substring(0, width) to value.substring(width)
                } else {
                    "" to ""
                }
                if (sourceKey != null && sourceKey != target) strings[sourceKey] = rest
                head
            }
            5 -> host.onReadTextFile(value.trim()) ?: "<NoFile>"
            6 -> {
                // The file name is the source value; the content rides
                // in the second string, or is the target's own text
                // when the command carries no second string.
                val content = command.strings.getOrNull(1)?.let(::expandText) ?: current
                if (host.onWriteTextFile(value.trim(), content)) "1" else "0"
            }
            7 -> host.onListDirectory(value.trim())?.joinToString("\n") ?: "<NoFile>"
            8 -> if (value.isEmpty()) current else current.replace(value, "")
            9 -> if (value.isEmpty()) {
                current
            } else {
                current.replace(value, expandText(command.strings.getOrNull(1).orEmpty()))
            }
            10, 11 -> {
                val index = if (value.isEmpty()) -1 else current.indexOf(value)
                when {
                    index < 0 -> "<<NotFound>>"
                    operation == 10 -> current.substring(0, index)
                    else -> current.substring(index + value.length)
                }
            }
            else -> {
                reportSubform("122 operation $operation")
                return
            }
        }
    }

    /**
     * WolfRPG variable references pack their namespace in the millions digit:
     * 2000000-2999999 are normal variables, 9000000-9000999 system variables
     * in their own bank below CSelf (menu scripts poll a key into CSelf13
     * while gating on Sys13, so the banks must not collide). Higher 9M
     * values are position-addressing refs, intercepted before here. Reads
     * of 8000000+X (random) and 3000000+X (string as number) are
     * intercepted in [varValue] before decoding; a write to an 8M ref
     * still lands in the negative bank below.
     */
    private fun decodeVariableRef(raw: Int): Int = when (raw) {
        in 2_000_000..2_999_999 -> raw - 2_000_000
        in 8_000_000..8_999_999 -> -(raw - 8_000_000) - 1 // system vars: negative ids
        in 9_000_000..9_000_999 -> sysVarKey(raw - 9_000_000)
        // CSelf variables (1.6M range) used by menu scripts; mapped below
        // zero so they never collide with normal variables.
        in 1_600_000..1_699_999 -> -1_000_000 - (raw - 1_600_000)
        else -> raw
    }

    /**
     * String-variable reference. CSelf slots (1.6M) hold numbers and
     * strings in the same range, so they do not decide the 221/222 form.
     */
    private fun isStringRef(raw: Int): Boolean = raw in 3_000_000..3_999_999

    // System key-name strings the basic system's settings screen
    // reads through 122: 9900001..9900003 keyboard decide/cancel/sub,
    // 9900004..9900006 pad. No rebinding is stored, defaults answer.
    private fun systemKeyName(raw: Int?): String? = when (raw) {
        9_900_001 -> "Z"
        9_900_002 -> "X"
        9_900_003 -> "C"
        9_900_004 -> "Button 1"
        9_900_005 -> "Button 2"
        9_900_006 -> "Button 3"
        else -> null
    }

    private fun decodeStringRef(raw: Int): Int = when (raw) {
        in 3_000_000..3_999_999 -> raw - 3_000_000
        // CSelf string slots share the 1.6M range with numeric CSelf.
        in 1_600_000..1_699_999 -> -1_000_000 - (raw - 1_600_000)
        else -> raw
    }

    private fun teleport(command: EventCommand) {
        // WOLF location-move command: {target, x, y, mapId, flags}. The
        // target is -1 for the protagonist and -2 for the calling event
        // (130 swaps the sentinels versus 124/201/290). Map/position
        // operands may be variable references. Preserve the old
        // three-field subset for legacy fixtures.
        val p = command.params
        val mapIndex = if (p.size >= 4) 3 else 0
        val xIndex = if (p.size >= 4) 1 else 1
        val yIndex = if (p.size >= 4) 2 else 2
        val mapId = p.getOrNull(mapIndex)?.let(::operandValue) ?: return
        val tileX = p.getOrNull(xIndex)?.let(::operandValue) ?: return
        val tileY = p.getOrNull(yIndex)?.let(::operandValue) ?: return
        val target = if (p.size >= 4) operandValue(p[0]) else -1
        if (mapId >= -1) host.onTeleportTarget(mapId, tileX, tileY, target)
    }

    private fun beginWait(command: EventCommand) {
        // Duration may be a CSelf/variable ref (fade CEs use 1600000).
        // The cap must cover a movie-length Wait (an opening video is
        // waited out in frames: 60 s at 60 fps is 3600), while still
        // bounding a malformed duration instead of hanging forever.
        val raw = command.params.firstOrNull() ?: 0
        // References live below 10M; a larger literal is malformed, not a
        // variable read, and still gets the cap instead of vanishing.
        val frames_ = (if (raw >= 10_000_000) raw else operandValue(raw))
            .coerceIn(0, MAX_WAIT_FRAMES)
        beginWaitTicks(frames_)
    }

    private fun beginWaitTicks(frames: Int) {
        if (frames > 0) {
            val ms = frames * 1000L / fps.coerceAtLeast(1)
            val deadline = System.nanoTime() / 1_000_000L + ms
            blocking = Blocking.Wait(frames, deadline)
        }
    }

    /**
     * 1002, the Pro force-interrupt (skip) marker. In the main event
     * it ends the whole call stack when a common event is in it, and
     * does nothing otherwise. In a parallel runner it asks the host
     * to interrupt the main event and itself runs on.
     */
    private fun proSkipMarker() {
        if (parallelContext) {
            host.onForceInterruptMain()
        } else {
            abortMainEvent()
        }
    }

    /**
     * 1000 ProFeature. The editor dialog has two string fields and two
     * numeric fields; subcommand ids and field meanings are the ones
     * the editor labels (screenshot, folder, copy, delete, full-stop
     * wait, restart, `.wolfx` key set/reset, gamepad vibration).
     */
    private fun proFeature(command: EventCommand) {
        val sub = command.params.firstOrNull() ?: -1
        when (sub) {
            7 -> {
                // The key is a literal; only the path may carry escapes.
                wolfxKeys.set(
                    expandText(command.strings.getOrNull(0) ?: ""),
                    command.strings.getOrNull(1) ?: "",
                )
                host.onProFeature(command)
            }
            8 -> {
                // Reset-all, not per-folder: the editor label says so.
                wolfxKeys.clear()
                host.onProFeature(command)
            }
            5 -> {
                // Full-stop wait: params[1] is milliseconds. The frame
                // loop keeps presenting the frozen frame, which is what
                // a stopped screen looks like to the player.
                val ms = operandValue(command.params.getOrNull(1) ?: 0)
                    .coerceIn(0, 600_000)
                val frames_ = ((ms.toLong() * fps.coerceAtLeast(1) + 999) / 1000)
                    .toInt()
                    .coerceAtMost(MAX_WAIT_FRAMES)
                if (frames_ > 0) {
                    val deadline = System.nanoTime() / 1_000_000L + ms
                    blocking = Blocking.Wait(frames_, deadline)
                }
                host.onProFeature(command)
            }
            else -> {
                // Host-applied subcommands get expanded string fields
                // and resolved numeric fields, like picture shows do.
                val params = command.params.copyOf()
                if (sub == 9) {
                    for (index in 1 until minOf(params.size, 3)) {
                        params[index] = operandValue(params[index])
                    }
                }
                host.onProFeature(
                    command.copy(
                        params = params,
                        strings = command.strings.map { expandText(it) },
                    ),
                )
                if (sub == 6) {
                    // Restart ends the issuing event, like 174/175.
                    stopRun()
                }
            }
        }
    }

    private sealed class CommonEventTarget {
        data class Common(val id: Int) : CommonEventTarget()
        data class MapEvent(val id: Int) : CommonEventTarget()
    }

    private data class CommonEventCall(
        val numericArgs: List<Int>,
        val stringArgs: List<String>,
        val returnDestination: Int?,
        val returnSelfIndex: Int,
    )

    private fun callCommonEventById(command: EventCommand, reserve: Boolean) {
        val rawId = command.params.firstOrNull() ?: return
        when (val target = resolveCommonEventTarget(rawId)) {
            is CommonEventTarget.Common -> {
                if (reserve) {
                    reserveCommonEvent(target.id, command)
                    // The key that triggered a reserved event (menu open
                    // on cancel) must not still be latched when that
                    // event starts polling, or it closes itself.
                    host.onKeyConsumed()
                } else {
                    callCommonEvent(target.id, command)
                }
            }
            is CommonEventTarget.MapEvent -> host.onCallMapEvent(target.id, reserve)
        }
    }

    private fun resolveCommonEventTarget(raw: Int): CommonEventTarget {
        if (raw >= 1_000_000) {
            val value = varValue(raw)
            return if (value >= 500_000) {
                CommonEventTarget.Common(value - 500_000)
            } else {
                CommonEventTarget.MapEvent(value)
            }
        }
        if (raw in 500_000 until 600_000) return CommonEventTarget.Common(raw - 500_000)
        if (raw in 600_050..600_150) {
            val current = currentCommonEventId()
            return CommonEventTarget.Common(
                if (current != null) current + raw - 600_100 else raw - 600_000,
            )
        }
        if (raw in 600_000 until 700_000) return CommonEventTarget.Common(raw - 600_000)
        return CommonEventTarget.Common(raw)
    }

    private fun reserveCommonEvent(id: Int, command: EventCommand) {
        if (commonEvents[id] == null &&
            commonEventDefinitions.none { it.id == id }
        ) return
        val definition = commonEventDefinitions.lastOrNull { it.id == id }
        val call = decodeCommonEventCall(command, definition)
        val stored = commonSelfStore[id]
        val selfVariables = HashMap(stored?.first ?: emptyMap())
        val selfStrings = HashMap(stored?.second ?: emptyMap())
        call.numericArgs.forEachIndexed { index, value ->
            selfVariables[decodeVariableRef(1_600_000 + index)] = value
        }
        call.stringArgs.forEachIndexed { index, value ->
            selfStrings[decodeStringRef(1_600_005 + index)] = value
        }
        reservedCommonEvents.addLast(
            ReservedCommonEvent(
                id, selfVariables, selfStrings,
                call.returnDestination, call.returnSelfIndex,
            ),
        )
    }

    private fun callCommonEventByName(command: EventCommand) {
        val rawName = command.strings.firstOrNull() ?: return
        val name = WolfText.interpolate(rawName, variables, strings, host.database())
        val definition = commonEventDefinitions.lastOrNull { it.title == name }
        if (definition != null) {
            callCommonEvent(definition.id, command)
            return
        }
        val body = commonEventsByName[name] ?: return
        pushCommonEventFrame(null, body, decodeCommonEventCall(command, null))
    }

    private fun callCommonEvent(id: Int, command: EventCommand) {
        val definition = commonEventDefinitions.lastOrNull { it.id == id }
        val body = commonEvents[id] ?: definition?.commands ?: return
        pushCommonEventFrame(id, body, decodeCommonEventCall(command, definition))
    }

    private fun decodeCommonEventCall(
        command: EventCommand,
        definition: CommonEventDat.CommonEvent?,
    ): CommonEventCall {
        val word = command.params.getOrNull(1) ?: 0
        val numericCount = (word and 0x0F).coerceIn(0, 5)
        val stringCount = ((word ushr 4) and 0x0F).coerceIn(0, 5)
        var cursor = 2
        val numericArgs = ArrayList<Int>()
        repeat(numericCount) {
            val raw = command.params.getOrNull(cursor) ?: return@repeat
            cursor++
            numericArgs.add(operandValue(raw))
        }
        if (definition != null) {
            val wanted = definition.numberArgCount.coerceIn(0, 5)
            while (numericArgs.size < wanted) {
                numericArgs.add(
                    definition.numericArgDefaults.getOrElse(numericArgs.size) { 0 },
                )
            }
        }
        val stringArgs = ArrayList<String>()
        repeat(stringCount) { index ->
            val raw = command.params.getOrNull(cursor) ?: return@repeat
            cursor++
            stringArgs.add(stringCallArg(command, raw, index))
        }
        val returnSelfIndex = definition?.returnSelfIndex ?: -1
        val hasReturnDestination = word and 0x0100_0000 != 0 ||
            (returnSelfIndex >= 0 && cursor < command.params.size) ||
            (definition == null && cursor < command.params.size)
        return CommonEventCall(
            numericArgs = numericArgs,
            stringArgs = stringArgs,
            returnDestination = if (hasReturnDestination) {
                command.params.getOrNull(cursor)
            } else null,
            returnSelfIndex = returnSelfIndex,
        )
    }

    private fun logBlocking(label: String) {
        // Ignore Wait countdown churn; only the blocking kind matters for stalls.
        val kind = if (label.startsWith("Wait(")) "Wait" else label
        if (kind != lastLoggedBlocking) {
            lastLoggedBlocking = kind
            blockHoldTicks = 0
            debugLog("block $label")
        } else if (++blockHoldTicks == 120 || blockHoldTicks == 600) {
            debugLog("block still $label ticks=$blockHoldTicks")
        }
    }

    private fun debugLog(@Suppress("UNUSED_PARAMETER") message: String) = Unit

    private fun stringCallArg(command: EventCommand, raw: Int, index: Int): String {
        if (raw >= 1_000_000) {
            return strings[decodeStringRef(raw)]
                ?: strings[decodeVariableRef(raw)]
                ?: strings[raw]
                ?: ""
        }
        return command.strings.getOrElse(index + 1) { "" }
    }

    private fun pushCommonEventFrame(
        id: Int?,
        body: List<EventCommand>,
        call: CommonEventCall,
    ) {
        if (frames.size >= 64) return
        val saved = snapshotSelfVars()
        val savedStrings = snapshotSelfStrings()
        clearSelfVars()
        clearSelfStrings()
        if (id != null) loadCommonSelves(id)
        call.numericArgs.forEachIndexed { index, value ->
            variables[decodeVariableRef(1_600_000 + index)] = value
        }
        call.stringArgs.forEachIndexed { index, value ->
            strings[decodeStringRef(1_600_005 + index)] = value
        }
        frames.addLast(
            Frame(
                body,
                root = false,
                commonEventId = id,
                savedSelf = saved,
                savedSelfStrings = savedStrings,
                returnDestination = call.returnDestination,
                returnSelfIndex = call.returnSelfIndex,
            ),
        )
    }

    private fun popFrame() {
        val frame = frames.removeLastOrNull() ?: return
        loops.removeAll { it.frame === frame }
        val destination = frame.returnDestination
        val numericReturn = if (destination != null && frame.returnSelfIndex !in 5..9) {
            if (frame.returnSelfIndex >= 0) {
                variables[decodeVariableRef(1_600_000 + frame.returnSelfIndex)] ?: 0
            } else 0
        } else null
        val stringReturn = if (destination != null && frame.returnSelfIndex in 5..9) {
            strings[decodeStringRef(1_600_000 + frame.returnSelfIndex)].orEmpty()
        } else null
        frame.commonEventId?.let { id ->
            commonSelfStore[id] =
                HashMap(snapshotSelfVars()) to HashMap(snapshotSelfStrings())
        }
        frame.savedSelf?.let { saved ->
            clearSelfVars()
            variables.putAll(saved)
        }
        frame.savedSelfStrings?.let { saved ->
            clearSelfStrings()
            strings.putAll(saved)
        }
        if (destination != null && numericReturn != null) {
            if (destination >= 1_000_000_000) {
                host.database()?.writeRef(destination, numericReturn)
            } else {
                variables[decodeVariableRef(destination)] = numericReturn
            }
        }
        if (destination != null && stringReturn != null) {
            strings[decodeStringRef(destination)] = stringReturn
        }
    }

    private fun loadCommonSelves(id: Int) {
        val stored = commonSelfStore[id] ?: return
        clearSelfVars()
        clearSelfStrings()
        variables.putAll(stored.first)
        strings.putAll(stored.second)
    }

    private fun snapshotSelfVars(): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        for ((key, value) in variables) {
            if (key in SELF_VAR_KEYS) out[key] = value
        }
        return out
    }

    private fun clearSelfVars() {
        val keys = variables.keys.filter { it in SELF_VAR_KEYS }
        keys.forEach { variables.remove(it) }
    }

    private fun snapshotSelfStrings(): Map<Int, String> {
        val out = HashMap<Int, String>()
        for ((key, value) in strings) {
            if (key in SELF_VAR_KEYS || key in 1_600_000..1_699_999) out[key] = value
        }
        return out
    }

    private fun clearSelfStrings() {
        val keys = strings.keys.filter { it in SELF_VAR_KEYS || it in 1_600_000..1_699_999 }
        keys.forEach { strings.remove(it) }
    }

    private fun saveSlot(command: EventCommand): Int {
        val raw = command.params.firstOrNull() ?: 0
        return if (raw >= 1_000_000) varValue(raw) else raw
    }

    /**
     * Resolves a SaveGame/LoadGame slot. Named files (Save/AUTO{n}.sav,
     * Save/Manual{n}.sav) store the trailing number in a string var at
     * params[1]; System.sav maps to slot 0. Numeric slots keep their value.
     */
    private fun saveLoadSlot(command: EventCommand): Int {
        val p = command.params
        val filenameRef = p.getOrNull(1)
        if (filenameRef != null && filenameRef >= 1_000_000) {
            val name = strings[decodeStringRef(filenameRef)]
                ?: strings[decodeVariableRef(filenameRef)]
                .orEmpty()
            if (name.isNotBlank()) {
                val digits = Regex("""(\d+)\.sav""")
                    .find(name)
                    ?.groupValues
                    ?.getOrNull(1)
                if (digits != null) {
                    return digits.toIntOrNull()?.coerceIn(0, 99) ?: 0
                }
                if (name.contains("System")) return 0
            }
        }
        return saveSlot(command)
    }

    /**
     * Save file a field-form 221/222 addresses. params[1] is a
     * filename string variable, a slot-number variable (the basic
     * system's load screen probes Sys24 through its CSelf slot
     * number), or a literal slot number (gallery flags read slot
     * 45). Slot 0 is the system file.
     */
    private fun saveTargetName(command: EventCommand): String {
        val targetRef = command.params.getOrNull(1) ?: return ""
        if (targetRef < 1_000_000) return slotSaveName(targetRef)
        val name = strings[decodeStringRef(targetRef)]
            ?: strings[decodeVariableRef(targetRef)]
            .orEmpty()
        if (name.isNotBlank()) return name
        // Only the field form (params[2] present) addresses a slot
        // by number; the two-parameter existence/named-save form
        // holds a filename, and an empty one addresses nothing.
        return if (command.params.size < 3) "" else slotSaveName(varValue(targetRef))
    }

    private fun slotSaveName(slot: Int): String = when (slot) {
        0 -> "Save/System.sav"
        in 1..999 -> "Save/SaveData%02d.sav".format(slot)
        else -> ""
    }

    /**
     * True when a save field holds text: a string-variable field, or
     * a packed database reference to a string field (the save screen
     * reads member names and face graphics that way into CSelf).
     */
    private fun saveFieldIsString(field: Int): Boolean =
        isStringRef(field) || host.database()?.isStringRef(field) == true

    /** True when 221 should load a whole save slot rather than one file field. */
    private fun isFullSlotLoad(command: EventCommand): Boolean {
        val p = command.params
        if (p.isEmpty()) return true
        val dest = p[0]
        val second = p.getOrNull(1) ?: return true
        // The field form always carries params[2] (the field) and
        // params[3] (flags); a whole-slot save/load is one or two
        // parameters. Reading a literal slot's field (slot 45
        // gallery flags) must not turn into a whole-slot load of
        // the dest var.
        if (p.size >= 3) return false
        // Name-based / field loads used by title scripts: dest+filename string var,
        // or system-var filename in the 1.6M range (Save/System.sav holders).
        if (dest in 2_000_000..2_999_999 && second in 3_000_000..3_999_999) return false
        if (dest in 2_000_000..2_999_999 && p.size >= 3 && p.getOrNull(2) == dest) return false
        if (second in 1_600_000..1_699_999 || dest in 1_600_000..1_699_999) return false
        if (p.size >= 3 && second >= 1_000_000) return false
        return true
    }

    /** Like [resolveCommandRefs], but params[0] may also be a reference. */
    private fun resolveAllRefs(command: EventCommand): EventCommand {
        val resolved = IntArray(command.params.size) { i ->
            val raw = command.params[i]
            if (raw in 1_600_000..1_699_999 || raw in 2_000_000..2_999_999 ||
                raw in 8_000_000..9_999_999
            ) {
                varValue(raw)
            } else {
                raw
            }
        }
        return EventCommand(
            paramCount = command.paramCount,
            commandType = command.commandType,
            params = resolved,
            branchDepth = command.branchDepth,
            strings = command.strings,
            route = command.route,
        )
    }

    /**
     * Picture/sound parameters carry variable references (e.g. picture slot
     * stored in a system variable); resolve them against machine state before
     * handing the command to presentation hooks.
     */
    private fun resolveCommandRefs(command: EventCommand): EventCommand {
        val resolved = IntArray(command.params.size) { i ->
            val raw = command.params[i]
            // Always resolve variable refs for slots/geometry. File-from-string
            // picture paths are recovered in the host from the original params.
            if (raw >= 1_000_000 && i > 0) varValue(raw) else raw
        }
        return EventCommand(
            paramCount = command.paramCount,
            commandType = command.commandType,
            params = resolved,
            branchDepth = command.branchDepth,
            strings = command.strings,
            route = command.route,
        )
    }

    /**
     * Skips the remainder of the current conditional body. Branch structure is
     * expressed with the command stream's own depth markers: we scan forward
     * for the matching 499 using the branch depth recorded per command.
     */
    private fun skipCurrentBranch() {
        if (frames.isEmpty()) return
        val frame = frames.last()
        // v3.5 structure: a condition (111/112) is followed by its case
        // headers (401/402/420/421). Each case body extends until the next
        // SIBLING case header, its own balancing 499 (nested conditions
        // inside the body are consumed as clusters), or the list end. A false
        // condition therefore advances to the first non-case command. Bodies
        // without case headers (legacy shape) use a balanced 499 walk.
        val next = frame.commands.getOrNull(frame.pc) ?: return
        if (next.commandType !in CASE_HEADERS) {
            // Legacy header-less body: skip to the balancing branch end.
            var pending = 1
            while (frame.pc < frame.commands.size) {
                val c = frame.commands[frame.pc]
                frame.pc++
                if (c.commandType in BRANCH_OPENERS) pending++
                else if (c.commandType == 499) {
                    pending--
                    if (pending == 0) break
                }
            }
            return
        }
        while (true) {
            val head = frame.commands.getOrNull(frame.pc) ?: return
            if (head.commandType !in CASE_HEADERS) return
            skipOneCase(frame)
        }
    }

    /** frame.pc is at a case header; consumes the header and its body. */
    private fun skipOneCase(frame: Frame) {
        val headerDepth = frame.commands.getOrNull(frame.pc)?.branchDepth ?: 0
        frame.pc++ // consume the case header
        skipCaseBody(frame, headerDepth)
    }

    /** frame.pc is just past a case header; consumes its body. */
    private fun skipCaseBody(frame: Frame, headerDepth: Int) {
        while (frame.pc < frame.commands.size) {
            val type = frame.commands[frame.pc].commandType
            when (type) {
                499 -> {
                    frame.pc++
                    return
                }
                in CASE_HEADERS -> return // sibling case header ends this body
                111, 112 -> {
                    skipConditionCluster(frame)
                    // A nested cluster whose last consumed command is the case's
                    // own shared terminator (499) ends the enclosing case too
                    // when no further case header follows. Only a terminator
                    // at this case's own depth is the shared one; a deeper
                    // 499 closed the nested cluster and this case body
                    // continues after it.
                    val prev = frame.commands.getOrNull(frame.pc - 1)
                    val nextType = frame.commands.getOrNull(frame.pc)?.commandType
                    if (prev?.commandType == 499 && prev.branchDepth <= headerDepth &&
                        nextType != null && nextType !in CASE_HEADERS
                    ) return
                    continue
                }
                170, 179 -> {
                    skipLoopBody(frame)
                    continue
                }
                176 -> {
                    if (isLoopOpener(frame.commands[frame.pc])) skipLoopBody(frame)
                    else frame.pc++
                    continue
                }
                else -> frame.pc++
            }
        }
    }

    /** frame.pc is at a 111/112; consumes it plus its whole case cluster. */
    private fun skipConditionCluster(frame: Frame) {
        frame.pc++ // consume the condition
        while (true) {
            val next = frame.commands.getOrNull(frame.pc) ?: return
            if (next.commandType !in CASE_HEADERS) return
            skipOneCase(frame)
        }
    }

    /** frame.pc is at a loop opener; consumes the open-loop body to its 498. */
    private fun skipLoopBody(frame: Frame) {
        frame.pc++ // consume the loop opener
        var depth = 1
        while (frame.pc < frame.commands.size && depth > 0) {
            val type = frame.commands[frame.pc].commandType
            when (type) {
                170, 179 -> {
                    frame.pc++
                    depth++
                }
                176 -> {
                    if (isLoopOpener(frame.commands[frame.pc])) depth++
                    frame.pc++
                }
                498 -> {
                    frame.pc++
                    depth--
                }
                111, 112 -> {
                    skipConditionCluster(frame)
                    continue
                }
                in CASE_HEADERS -> {
                    skipOneCase(frame)
                    continue
                }
                else -> frame.pc++
            }
        }
    }

    private fun applyOperation(current: Int, operation: Int, operand: Int): Int = when (operation) {
        0 -> operand // assign
        1 -> current + operand
        2 -> current - operand
        3 -> current * operand
        4 -> if (operand != 0) current / operand else 0
        5 -> if (operand != 0) current % operand else 0
        else -> operand
    }
}
