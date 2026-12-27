package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand

/**
 * Host-side state for the basic WOLF commands that are not presentation:
 * Party Graphics (270), Chip Management (240/241/242), Automatic Input (125)
 * and Input Toggle / ban input (126), plus the 220 save/load selection.
 *
 * These classes are pure JVM state machines so they can be unit-tested without
 * Android; [WolfRuntimeBackend] owns one instance of each per session and
 * feeds them the raw commands the interpreter dispatches.
 *
 * Parameter layouts follow the wolfrpg-map-parser structures (the same source
 * the interpreter's other decodings cite):
 * - 270: params[0] packs operation (low nibble), special operation (next
 *   nibble) and a graphics-is-variable flag (bit 8); params[1] is the
 *   1-based member for remove/insert/replace (member 1 is the leader,
 *   below 1 also names the leader), itself possibly a variable
 *   reference; the graphic is strings[0], or a variable reference in
 *   params[2] when the flag is set. Insert puts the graphic at the
 *   member's position, so the party-init loop inserting members
 *   1, 2, 3 in order builds the party in order. Mirrors the Rust
 *   host's party commands.
 * - 240: params = [chip, options]; option bits are the tileset passability
 *   bits (1 no-down, 2 no-left, 4 no-right, 8 no-up, 16 above-hero/star,
 *   64 half-transparent, 128 counter, 512 match-lower-layer).
 * - 241: params = [chipset] (may be a variable reference; resolved by host).
 * - 242: params = [layer, x, y, width, height, chip].
 * - 125/126: params[0] packs option bytes; the top byte is the input type
 *   (0 basic, 16 keyboard, 32 mouse for 125; basic/device for 126).
 */

/** Party Graphics (270) state: up to six walk graphics, leader first. */
class WolfPartyState(initialGraphic: String? = null) {

    /** Walk graphic per member; null is a blank slot. Leader is index 0. */
    val members: MutableList<String?> = mutableListOf(initialGraphic?.takeIf { it.isNotBlank() })

    var transparent: Boolean = false
        private set
    var following: Boolean = true
        private set
    var synchro: Boolean = false
        private set

    private var savedMembers: List<String?>? = null
    private var savedTransparent: Boolean = false
    private var savedFollowing: Boolean = true

    /** Graphic the hero should be drawn with, or null to hide the hero. */
    fun leaderGraphic(): String? =
        if (transparent) null else members.firstOrNull { !it.isNullOrBlank() }

    fun heroVisible(): Boolean = leaderGraphic() != null

    /**
     * Walk graphics trailing the leader, nearest follower first. Blank slots
     * draw nothing and take no trail spacing; transparency and following-off
     * hide the whole party trail.
     */
    fun followerGraphics(): List<String> {
        if (transparent || !following) return emptyList()
        val visible = members.filter { !it.isNullOrBlank() }.filterNotNull()
        return visible.drop(1)
    }

    /** True for the 270 special that gathers the party onto the hero. */
    fun isWarpToHero(command: EventCommand): Boolean {
        val options = command.params.getOrNull(0) ?: return false
        return (options and 0x0F) == OP_SPECIAL &&
            ((options ushr 4) and 0x0F) == SPECIAL_WARP_TO_HERO
    }

    fun reset(initialGraphic: String?) {
        members.clear()
        members += initialGraphic?.takeIf { it.isNotBlank() }
        transparent = false
        following = true
        synchro = false
        savedMembers = null
    }

    /** Members stashed by SPECIAL_SAVE_MEMBERS, or null when never saved. */
    fun savedSnapshot(): List<String?>? = savedMembers?.toList()
    fun savedTransparent(): Boolean = savedTransparent
    fun savedFollowing(): Boolean = savedFollowing

    fun restoreSavedSnapshot(members: List<String?>?, transparent: Boolean, following: Boolean) {
        savedMembers = members?.toList()
        savedTransparent = transparent
        savedFollowing = following
    }

    fun restore(saved: List<String?>, transparent: Boolean, following: Boolean, synchro: Boolean) {
        members.clear()
        members += saved.take(MAX_MEMBERS)
        if (members.isEmpty()) members += null
        this.transparent = transparent
        this.following = following
        this.synchro = synchro
    }

    /**
     * Applies one 270 command. [resolveGraphic] turns a variable reference
     * (params[2] when the graphics-is-variable flag is set) into a file name.
     * [resolveMember] turns a variable reference in params[1] into the member
     * index: party-init common events loop over members with the index in a
     * CSelf slot and the walk graphic in a CSelf string slot.
     * Returns true when visible state changed.
     */
    fun apply(
        command: EventCommand,
        resolveMember: (Int) -> Int = { it },
        resolveGraphic: (Int) -> String?,
    ): Boolean {
        val options = command.params.getOrNull(0) ?: return false
        val operation = options and 0x0F
        val special = (options ushr 4) and 0x0F
        val graphicIsVariable = (options and 0x100) != 0
        val memberRaw = command.params.getOrNull(1) ?: 0
        val member = if (memberRaw >= 1_000_000) resolveMember(memberRaw) else memberRaw
        val graphic = when {
            graphicIsVariable -> command.params.getOrNull(2)?.let(resolveGraphic)
            else -> command.strings.firstOrNull()
        }?.takeIf { it.isNotBlank() }

        // 1-based member to 0-based slot; below 1 is the leader.
        val index = maxOf(member, 1) - 1
        return when (operation) {
            OP_REMOVE -> {
                if (index in members.indices) {
                    members.removeAt(index)
                    if (members.isEmpty()) members += null
                    true
                } else {
                    false
                }
            }
            OP_INSERT -> {
                val at = index.coerceIn(0, members.size)
                members.add(at, graphic)
                trimToMax()
                true
            }
            OP_REPLACE -> {
                if (index >= MAX_MEMBERS) {
                    false
                } else {
                    while (members.size <= index) members += null
                    members[index] = graphic
                    true
                }
            }
            OP_REMOVE_GRAPHIC -> {
                if (graphic == null) {
                    false
                } else {
                    val removed = members.removeAll { it == graphic }
                    if (members.isEmpty()) members += null
                    removed
                }
            }
            OP_SPECIAL -> applySpecial(special, member)
            else -> false
        }
    }

    private fun applySpecial(special: Int, member: Int): Boolean = when (special) {
        SPECIAL_PUSH_TO_FRONT -> {
            // Push the named member to the front; with no member
            // named, compact the blanks out instead.
            val index = maxOf(member, 1) - 1
            if (member >= 2 && index in members.indices) {
                members.add(0, members.removeAt(index))
            } else if (member < 2) {
                val kept = members.filterNotNull()
                members.clear()
                members += kept
                if (members.isEmpty()) members += null
            }
            true
        }
        SPECIAL_ERASE_ALL -> {
            members.clear()
            members += null
            true
        }
        // The host resets the follower trail onto the hero for this one.
        SPECIAL_WARP_TO_HERO -> true
        SPECIAL_SYNCHRO_ON -> { synchro = true; true }
        SPECIAL_SYNCHRO_OFF -> { synchro = false; true }
        SPECIAL_TRANSPARENT_ON -> { transparent = true; true }
        SPECIAL_TRANSPARENT_OFF -> { transparent = false; true }
        SPECIAL_SAVE_MEMBERS -> {
            savedMembers = members.toList()
            savedTransparent = transparent
            savedFollowing = following
            true
        }
        SPECIAL_LOAD_MEMBERS -> {
            val saved = savedMembers ?: return false
            members.clear()
            members += saved
            transparent = savedTransparent
            following = savedFollowing
            true
        }
        SPECIAL_FOLLOWING_ON -> { following = true; true }
        SPECIAL_FOLLOWING_OFF -> { following = false; true }
        else -> false
    }

    private fun trimToMax() {
        while (members.size > MAX_MEMBERS) members.removeAt(members.lastIndex)
    }

    companion object {
        const val MAX_MEMBERS = 6
        const val OP_REMOVE = 0
        const val OP_INSERT = 1
        const val OP_REPLACE = 2
        const val OP_REMOVE_GRAPHIC = 3
        const val OP_SPECIAL = 4

        const val SPECIAL_PUSH_TO_FRONT = 0
        const val SPECIAL_ERASE_ALL = 1
        const val SPECIAL_WARP_TO_HERO = 2
        const val SPECIAL_SYNCHRO_ON = 3
        const val SPECIAL_SYNCHRO_OFF = 4
        const val SPECIAL_TRANSPARENT_ON = 5
        const val SPECIAL_TRANSPARENT_OFF = 6
        const val SPECIAL_SAVE_MEMBERS = 7
        const val SPECIAL_LOAD_MEMBERS = 8
        const val SPECIAL_FOLLOWING_ON = 9
        const val SPECIAL_FOLLOWING_OFF = 10
    }
}

/**
 * Chip Management (240/241/242) overrides for the current map.
 *
 * All three operations revert when the map changes, so the host clears this
 * on every map replace / load / return to title.
 */
class WolfChipState {

    /** Chip index -> passability option bits (240). */
    val chipSettings: MutableMap<Int, Int> = mutableMapOf()

    /** Tileset id override (241), or null for the map's own tileset. */
    var chipsetOverride: Int? = null
        private set

    /** Overwritten cells (242): (layer, x, y) -> chip number. */
    val overwritten: MutableMap<Triple<Int, Int, Int>, Int> = mutableMapOf()

    fun clear() {
        chipSettings.clear()
        chipsetOverride = null
        overwritten.clear()
    }

    fun restore(
        settings: Map<Int, Int>,
        chipset: Int?,
        cells: Map<Triple<Int, Int, Int>, Int>,
    ) {
        clear()
        chipSettings.putAll(settings)
        chipsetOverride = chipset
        overwritten.putAll(cells)
    }

    /**
     * Applies one chip command. [resolveValue] resolves variable references
     * (241's chipset may be one). Returns true when state changed.
     */
    fun apply(command: EventCommand, resolveValue: (Int) -> Int): Boolean {
        val p = command.params
        return when (command.commandType) {
            240 -> {
                // Change Map Chip Settings. A negative chip is the editor's
                // reset form: revert every chip's passability.
                val chip = p.getOrNull(0) ?: return false
                if (chip < 0) {
                    val had = chipSettings.isNotEmpty()
                    chipSettings.clear()
                    had
                } else {
                    chipSettings[chip] = p.getOrNull(1) ?: 0
                    true
                }
            }
            241 -> {
                val raw = p.getOrNull(0) ?: return false
                chipsetOverride = resolveValue(raw).takeIf { it >= 0 }
                true
            }
            242 -> {
                if (p.size < 6) return false
                val layer = p[0]
                val x = p[1]
                val y = p[2]
                val width = p[3].coerceIn(0, MAX_OVERWRITE_SPAN)
                val height = p[4].coerceIn(0, MAX_OVERWRITE_SPAN)
                // Chip numbers 0..15 name autotile slots, stored in map
                // layers as (slot + 1) * 100000; 16+ are base chips as-is.
                val chip = if (p[5] in 0..15) (p[5] + 1) * 100000 else p[5]
                if (width == 0 || height == 0) return false
                for (dy in 0 until height) {
                    for (dx in 0 until width) {
                        overwritten[Triple(layer, x + dx, y + dy)] = chip
                    }
                }
                true
            }
            else -> false
        }
    }

    /** Effective raw chip at a cell, honouring 242 overwrites. */
    fun chipAt(layer: Int, x: Int, y: Int, original: Int): Int =
        overwritten[Triple(layer, x, y)] ?: original

    companion object {
        /** Bounds a malformed overwrite rectangle so it cannot flood memory. */
        const val MAX_OVERWRITE_SPAN = 512
    }
}

/**
 * Input gating: ban input (126) and automatic input (125).
 *
 * Ban state is per basic input (directions, confirm, cancel, sub) so a script
 * can ban movement while leaving confirm alive. Automatic input synthesises
 * one virtual key press; it is consumed by the next input poll / frame, the
 * same expiry the Rust frame host documents for the empty form.
 */
class WolfInputState {

    /** Basic inputs banned for key polling, by WOLF key id. */
    private val bannedKeys = mutableSetOf<Int>()

    /** Basic inputs banned for hero movement only (126 mode 1). */
    private val movementBannedKeys = mutableSetOf<Int>()

    /** True when every basic input is banned. */
    val allBanned: Boolean get() = bannedKeys.containsAll(BASIC_KEYS)

    fun isBanned(key: Int): Boolean = key in bannedKeys

    fun isMovementBanned(key: Int): Boolean = key in movementBannedKeys || key in bannedKeys

    fun clear() {
        bannedKeys.clear()
        movementBannedKeys.clear()
        autoKey = 0
        autoFrames = 0
    }

    fun restore(banned: Collection<Int>) {
        bannedKeys.clear()
        bannedKeys += banned.filter { it in BASIC_KEYS }
        movementBannedKeys.clear()
        movementBannedKeys += bannedKeys
    }

    fun bannedSnapshot(): List<Int> = bannedKeys.sorted()

    /**
     * Applies a 126 Input Toggle command.
     *
     * Basic form: byte 0 selects inputs, byte 1 is the mode (0 movement
     * and key input OK, 1 movement NO / key input OK, 2 both NO), byte 3
     * is the input type. Device form (type != 0) addresses a whole device; with
     * no separate pad/mouse player input here it maps onto all basic inputs
     * except a lone keyboard-key form, which bans just that key when it is a
     * basic key id.
     */
    fun applyBan(command: EventCommand) {
        val word = command.params.getOrNull(0)
        if (word == null) {
            // Legacy shape seen in fixtures: a bare nonzero flag bans all.
            bannedKeys.clear()
            bannedKeys += BASIC_KEYS
            movementBannedKeys.clear()
            movementBannedKeys += BASIC_KEYS
            return
        }
        if (command.params.size == 1 && word in 0..1) {
            bannedKeys.clear()
            movementBannedKeys.clear()
            if (word != 0) {
                bannedKeys += BASIC_KEYS
                movementBannedKeys += BASIC_KEYS
            }
            return
        }
        // Byte 0 selects inputs, byte 1 is the mode (0 movement+key OK,
        // 1 movement NO / key OK, 2 movement+key NO), byte 3 the type.
        val addressed = word and 0xFF
        val mode = (word ushr 8) and 0xFF
        val type = (word ushr 24) and 0xFF
        if (type != 0) {
            // Device form: mode byte 0 means enable.
            val enable = mode == 0
            val keyCode = command.params.getOrNull(1)
            if (addressed == DEVICE_KEYBOARD_KEY && keyCode != null && keyCode in BASIC_KEYS) {
                if (enable) {
                    bannedKeys -= keyCode
                    movementBannedKeys -= keyCode
                } else {
                    bannedKeys += keyCode
                    movementBannedKeys += keyCode
                }
            } else {
                bannedKeys.clear()
                movementBannedKeys.clear()
                if (!enable) {
                    bannedKeys += BASIC_KEYS
                    movementBannedKeys += BASIC_KEYS
                }
            }
            return
        }
        for ((bit, key) in BASIC_INPUT_BITS) {
            if (addressed and bit == 0) continue
            when (mode) {
                0 -> {
                    bannedKeys -= key
                    movementBannedKeys -= key
                }
                1 -> {
                    bannedKeys -= key
                    movementBannedKeys += key
                }
                else -> {
                    bannedKeys += key
                    movementBannedKeys += key
                }
            }
        }
    }

    /** Virtual key synthesised by the last 125, 0 = none. */
    var autoKey: Int = 0
        private set

    /**
     * Applies a 125 Automatic Input command.
     *
     * Basic form (type 0): byte 0 is a mask of basic inputs to press; the
     * first set bit wins. Keyboard form (type 16): params[1] is a virtual-key
     * code; values that name a basic WOLF key press it, anything else (the
     * common `<= 100` empty form) presses nothing. Mouse form (type 32)
     * presses the pointer button.
     */
    fun applyAutoInput(command: EventCommand) {
        val word = command.params.getOrNull(0) ?: return
        val type = (word ushr 24) and 0xFF
        autoFrames = 2
        autoKey = when (type) {
            TYPE_KEYBOARD -> {
                val code = command.params.getOrNull(1) ?: 0
                if (code in BASIC_KEYS || code == POINTER_KEY) code else 0
            }
            TYPE_MOUSE -> POINTER_KEY
            else -> {
                val mask = word and 0xFF
                BASIC_INPUT_BITS.firstOrNull { (bit, _) -> mask and bit != 0 }?.second ?: 0
            }
        }
    }

    private var autoFrames: Int = 0

    /** Ages the synthesised key; it lives for two frames so the event that
     *  set it and the next poll both observe it, then expires. */
    fun tickAuto() {
        if (autoFrames > 0 && --autoFrames == 0) autoKey = 0
    }

    /** Returns and clears the synthesised key. */
    fun consumeAutoKey(): Int {
        val key = autoKey
        autoKey = 0
        autoFrames = 0
        return key
    }

    companion object {
        // WOLF key ids as published by the backend input mapping.
        const val KEY_DOWN = 2
        const val KEY_LEFT = 4
        const val KEY_RIGHT = 6
        const val KEY_SHIFT = 7
        const val KEY_UP = 8
        const val KEY_CONFIRM = 10
        const val KEY_CANCEL = 11
        const val KEY_MENU = 17
        const val POINTER_KEY = 20

        val BASIC_KEYS: Set<Int> = setOf(
            KEY_UP, KEY_DOWN, KEY_LEFT, KEY_RIGHT, KEY_CONFIRM, KEY_CANCEL, KEY_SHIFT,
        )

        /** Basic-input mask bits (125/126 byte 0), confirm/cancel/sub low. */
        val BASIC_INPUT_BITS: List<Pair<Int, Int>> = listOf(
            0x01 to KEY_CONFIRM,
            0x02 to KEY_CANCEL,
            0x04 to KEY_SHIFT,
            0x10 to KEY_DOWN,
            0x20 to KEY_LEFT,
            0x40 to KEY_RIGHT,
            0x80 to KEY_UP,
        )

        private const val DEVICE_KEYBOARD_KEY = 0
        private const val TYPE_KEYBOARD = 16
        private const val TYPE_MOUSE = 32
    }
}

/** One row of the 220 save/load selection. */
data class WolfSaveSlotInfo(
    val slot: Int,
    val occupied: Boolean,
    val mapPath: String = "",
    val tileX: Int = 0,
    val tileY: Int = 0,
    /** Occupied by a shipped official save rather than a MakerPlay snapshot. */
    val official: Boolean = false,
)

/**
 * 220 Save/Load selection state: choose Save or Load, then a slot.
 *
 * Pure state machine; the backend renders [lines] through the in-frame
 * message/choice path and feeds it key ids.
 */
class WolfSaveLoadUi(val slots: List<WolfSaveSlotInfo>) {

    enum class Mode { CHOOSE_ACTION, CHOOSE_SLOT }
    enum class Action { SAVE, LOAD }

    var mode: Mode = Mode.CHOOSE_ACTION
        private set
    var action: Action = Action.SAVE
        private set
    var cursor: Int = 0
        private set

    sealed class Result {
        object None : Result()
        object Cancelled : Result()
        data class Confirmed(val action: Action, val slot: Int) : Result()
    }

    /** Rows to draw, with the cursor row prefixed. */
    fun lines(): List<String> = when (mode) {
        Mode.CHOOSE_ACTION -> listOf("Save", "Load").mapIndexed { i, label ->
            if (i == cursor) "> $label" else "  $label"
        }
        Mode.CHOOSE_SLOT -> {
            // One page of slots at a time: twenty rows overflow the message
            // window and push the cursor off screen.
            val pageStart = (cursor / PAGE_SIZE) * PAGE_SIZE
            slots.subList(pageStart, minOf(pageStart + PAGE_SIZE, slots.size))
                .mapIndexed { offset, info ->
                    val i = pageStart + offset
                    val marker = if (i == cursor) ">" else " "
                    val detail = if (info.occupied) {
                        val map = info.mapPath.substringAfterLast('/')
                            .substringBeforeLast('.')
                        val where = if (map.isBlank()) "" else "$map (${info.tileX},${info.tileY})"
                        if (info.official) {
                            if (where.isBlank()) "official save" else "$where [official]"
                        } else {
                            where
                        }
                    } else {
                        "----"
                    }
                    "$marker ${info.slot}: $detail"
                }
        }
    }

    /** Feeds one WOLF key id; returns the outcome of this press. */
    fun onKey(key: Int): Result {
        val rowCount = if (mode == Mode.CHOOSE_ACTION) 2 else slots.size
        return when (key) {
            WolfInputState.KEY_UP -> {
                if (rowCount > 0) cursor = (cursor - 1 + rowCount) % rowCount
                Result.None
            }
            WolfInputState.KEY_DOWN -> {
                if (rowCount > 0) cursor = (cursor + 1) % rowCount
                Result.None
            }
            WolfInputState.KEY_LEFT -> {
                if (mode == Mode.CHOOSE_SLOT && rowCount > 0) {
                    cursor = (cursor - PAGE_SIZE).coerceAtLeast(0)
                } else if (rowCount > 0) {
                    cursor = (cursor - 1 + rowCount) % rowCount
                }
                Result.None
            }
            WolfInputState.KEY_RIGHT -> {
                if (mode == Mode.CHOOSE_SLOT && rowCount > 0) {
                    cursor = (cursor + PAGE_SIZE).coerceAtMost(rowCount - 1)
                } else if (rowCount > 0) {
                    cursor = (cursor + 1) % rowCount
                }
                Result.None
            }
            WolfInputState.KEY_CANCEL -> {
                if (mode == Mode.CHOOSE_SLOT) {
                    mode = Mode.CHOOSE_ACTION
                    cursor = if (action == Action.SAVE) 0 else 1
                    Result.None
                } else {
                    Result.Cancelled
                }
            }
            WolfInputState.KEY_CONFIRM, WolfInputState.POINTER_KEY -> confirm()
            else -> Result.None
        }
    }

    private fun confirm(): Result {
        if (mode == Mode.CHOOSE_ACTION) {
            action = if (cursor == 0) Action.SAVE else Action.LOAD
            mode = Mode.CHOOSE_SLOT
            // Loading starts on the first occupied slot, saving on slot 1.
            cursor = if (action == Action.LOAD) {
                slots.indexOfFirst { it.occupied }.coerceAtLeast(0)
            } else {
                0
            }
            return Result.None
        }
        val info = slots.getOrNull(cursor) ?: return Result.None
        // Loading an empty slot is not a choice; stay in the list.
        if (action == Action.LOAD && !info.occupied) return Result.None
        return Result.Confirmed(action, info.slot)
    }

    companion object {
        const val PAGE_SIZE = 10
    }
}
