package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.MapFile
import io.github.gdlbo.makerplay.wolfformat.MoveRoute
import io.github.gdlbo.makerplay.wolfformat.TileSetData
import java.util.ArrayDeque
import java.util.Deque
import kotlin.math.abs
import kotlin.math.floor
import kotlin.random.Random

/**
 * Deterministic fixed-timestep WOLF game state machine.
 *
 * Pure JVM logic: hero and NPC movement in sub-tile steps, tile/event
 * passability collisions, event page triggers, autonomous NPC movement,
 * move routes and map transfers. Presentation is driven separately.
 *
 * Time base: one tick = one logical frame at [GameDat.fps]. Move speed
 * settings are stage indices (0..6, 3 standard) resolved through the
 * project's hero/event speed tables ([GameDat.heroStagePx]).
 */
class WolfGameEngine(
    private val project: GameDat,
    private var map: MapFile,
    private val tilesets: TileSetData = TileSetData(v3 = true, tilesets = emptyList()),
    initialX: Int = 0,
    initialY: Int = 0,
    /** Optional shared variable lookup for page appearance conditions. */
    private val readVariable: (Int) -> Int = { 0 },
    randomSeed: Long = 0x5EEDL,
) {
    /**
     * Per-event self-variable lookup for page conditions, by event id
     * and decoded key; null falls back to [readVariable].
     */
    var eventSelfReader: ((Int, Int) -> Int?)? = null
    companion object {

        /** Page behavior option bits (wolfrpg-map-parser page options). */
        const val BEHAVIOR_IDLE_ANIMATION = 1 shl 0
        const val BEHAVIOR_MOVE_ANIMATION = 1 shl 1
        const val BEHAVIOR_FIXED_DIRECTION = 1 shl 2
        const val BEHAVIOR_SLIP_THROUGH = 1 shl 3
        const val BEHAVIOR_ABOVE_HERO = 1 shl 4
        const val BEHAVIOR_SQUARE_HITBOX = 1 shl 5
        const val BEHAVIOR_HALF_STEP = 1 shl 6

        /** Route option bits: repeat / skip impossible / wait for completion. */
        const val ROUTE_REPEAT = 1 shl 0
        const val ROUTE_SKIP_IMPOSSIBLE = 1 shl 1
        const val ROUTE_WAIT = 1 shl 2

        /** Six party members at most, so five trail behind the leader. */
        const val MAX_FOLLOWERS = 5
    }

    /**
     * Facing. Diagonal values only surface when the game uses
     * 8-direction movement; on 4-direction sheets they resolve to a
     * cardinal row for drawing (see [sheetRow]).
     */
    enum class Direction {
        UP, DOWN, LEFT, RIGHT, DOWN_LEFT, DOWN_RIGHT, UP_LEFT, UP_RIGHT;

        val isDiagonal: Boolean get() = ordinal >= DOWN_LEFT.ordinal

        /** Row inside its sheet block; diagonals live in a second block. */
        val sheetRow: Int
            get() = when (this) {
                DOWN, DOWN_LEFT -> 0
                LEFT, DOWN_RIGHT -> 1
                RIGHT, UP_LEFT -> 2
                UP, UP_RIGHT -> 3
            }

        val dx: Int
            get() = when (this) {
                LEFT, DOWN_LEFT, UP_LEFT -> -1
                RIGHT, DOWN_RIGHT, UP_RIGHT -> 1
                else -> 0
            }

        val dy: Int
            get() = when (this) {
                DOWN, DOWN_LEFT, DOWN_RIGHT -> 1
                UP, UP_LEFT, UP_RIGHT -> -1
                else -> 0
            }

        /** Numpad notation the editor stores (1 down-left .. 9 up-right). */
        val numpad: Int
            get() = when (this) {
                DOWN_LEFT -> 1
                DOWN -> 2
                DOWN_RIGHT -> 3
                LEFT -> 4
                RIGHT -> 6
                UP_LEFT -> 7
                UP -> 8
                UP_RIGHT -> 9
            }

        val opposite: Direction
            get() = when (this) {
                DOWN -> UP
                UP -> DOWN
                LEFT -> RIGHT
                RIGHT -> LEFT
                DOWN_LEFT -> UP_RIGHT
                UP_RIGHT -> DOWN_LEFT
                DOWN_RIGHT -> UP_LEFT
                UP_LEFT -> DOWN_RIGHT
            }

        fun rotateRight(): Direction = when (this) {
            UP -> RIGHT
            RIGHT -> DOWN
            DOWN -> LEFT
            LEFT -> UP
            UP_RIGHT -> DOWN_RIGHT
            DOWN_RIGHT -> DOWN_LEFT
            DOWN_LEFT -> UP_LEFT
            UP_LEFT -> UP_RIGHT
        }

        fun rotateLeft(): Direction = when (this) {
            UP -> LEFT
            LEFT -> DOWN
            DOWN -> RIGHT
            RIGHT -> UP
            UP_LEFT -> DOWN_LEFT
            DOWN_LEFT -> DOWN_RIGHT
            DOWN_RIGHT -> UP_RIGHT
            UP_RIGHT -> UP_LEFT
        }

        /**
         * Facing after stepping this way. 8-direction sheets keep the
         * diagonal; 4-direction sheets take the vertical component,
         * or the horizontal one when [current] faces against it.
         */
        fun resolveStepFacing(current: Direction, diagonalSprites: Boolean): Direction {
            if (!isDiagonal || diagonalSprites) return this
            val vertical = if (dy > 0) DOWN else UP
            val horizontal = if (dx > 0) RIGHT else LEFT
            return if (current == horizontal.opposite) horizontal else vertical
        }

        companion object {
            fun fromDelta(dx: Int, dy: Int): Direction? = when {
                dx == 0 && dy == 0 -> null
                dx == 0 -> if (dy > 0) DOWN else UP
                dy == 0 -> if (dx > 0) RIGHT else LEFT
                dx < 0 && dy > 0 -> DOWN_LEFT
                dx > 0 && dy > 0 -> DOWN_RIGHT
                dx < 0 -> UP_LEFT
                else -> UP_RIGHT
            }

            fun fromNumpad(value: Int): Direction? =
                entries.firstOrNull { it.numpad == value }
        }
    }
    enum class Trigger { CONFIRM_KEY, AUTORUN, PARALLEL, PLAYER_TOUCH, EVENT_TOUCH }

    data class Position(val tileX: Int, val tileY: Int, val offsetX: Double = 0.0, val offsetY: Double = 0.0)

    /** A trigger whose conditions are satisfied and awaits interpreter handling. */
    data class FiredTrigger(
        val eventId: Int,
        val page: MapFile.Page,
        val trigger: Trigger,
    )

    /** Runtime snapshot of one party follower for presentation. */
    data class FollowerState(
        val pixelX: Double,
        val pixelY: Double,
        val facing: Direction,
        val moving: Boolean,
        val walkFrames: Long,
        val opacity: Int = 255,
        val colourOffset: Triple<Int, Int, Int> = Triple(0, 0, 0),
        val graphicFile: String? = null,
        val patternColumn: Int? = null,
        val idleAnimation: Boolean = false,
        val moveAnimation: Boolean = true,
        val aboveHero: Boolean = false,
        val animationFrequency: Int = 3,
        /** Pixels above the ground (jump arc). */
        val heightPx: Int = 0,
    )

    /** Runtime snapshot of one map event for presentation. */
    data class EventState(
        val event: MapFile.MapEvent,
        val page: MapFile.Page,
        val pixelX: Double,
        val pixelY: Double,
        val facing: Direction,
        val opacity: Int,
        val moving: Boolean,
        val walkFrames: Long,
        val colourOffset: Triple<Int, Int, Int> = Triple(0, 0, 0),
        val graphicFile: String? = null,
        val patternColumn: Int? = null,
        val idleAnimation: Boolean = false,
        val moveAnimation: Boolean = true,
        val aboveHero: Boolean = false,
        val animationFrequency: Int = 3,
        /** Pixels above the ground (jump arc). */
        val heightPx: Int = 0,
    )

    var tickCount: Long = 0L
        private set

    private class Actor(
        var pixelX: Double,
        var pixelY: Double,
        var facing: Direction = Direction.DOWN,
    ) {
        var slipThrough = false
        var aboveHero = false
        var fixedDirection = false
        var idleAnimation = false
        var moveAnimation = true
        var squareHitbox = false
        var halfTileMovement = false
        var graphicEntry: Int? = null
        var graphicFile: String? = null
        var patternColumn: Int? = null
        var basePatternColumn = 1
        var moveSpeedSetting = 3
        var moveFrequency = 0
        var animationFrequency = 3
        var opacity = 255
        var moving = false
        var walkFrames = 0L
        /** Pixels above the ground (jump arc); the shadow stays grounded. */
        var heightPx = 0.0
        /** Standing height offset (effect 6, route step 58). */
        var heightOffsetPx = 0.0
        /** Forced sprite pattern column (effect 5), 0-based. */
        var forcedCell: Int? = null
        /** Effect 8: walk cycle runs even while standing. */
        var forceWalkAnimation = false
        /** Effect 10: stepping animates the walk cycle. */
        var stepAnimation = true
        var route: RoutePlayback? = null
        /** 290 character-effect visual state. */
        var shakeFrames = 0
        var shakeTotal = 0
        var shakeDx = 0
        var shakeDy = 0
        var flashFrames = 0
        var flashTotal = 0
        var flashRgb = Triple(0, 0, 0)
        var flickerRgb = Triple(0, 0, 0)
        var flickerDuration = 0
        var flickerSaw = false
        var flickerStartTick = 0L
        val effectToggles = HashMap<Int, Int>()
    }

    private class EventActor(val event: MapFile.MapEvent, val actor: Actor) {
        var page: MapFile.Page? = null
        var pageIndex: Int = -1
        var cooldown: Int = 0
        var customRouteDone: Boolean = false
        var departed: Boolean = false
    }

    private class RoutePlayback(
        val steps: List<MoveRoute.Step>,
        val skipImpossible: Boolean,
        val repeat: Boolean,
        /** Command routes (opcode 201) gate WaitForMove; page routes do not. */
        val commandRoute: Boolean,
        val waitUntilDone: Boolean = false,
        var pauseAfterStepFrames: Int,
        var moveSpeed: Double,
        /** Speed steps resolve through the hero table, not the event one. */
        val heroSpeedTable: Boolean = false,
        var halfTileMovement: Boolean = false,
    ) {
        var index: Int = 0
        var waitFrames: Int = 0
        var remainingPx: Double = 0.0
        var dirX: Int = 0
        var dirY: Int = 0
        var blockedFrames: Int = 0
        var jump: JumpState? = null
        /** Remaining auto-move directions (steps 59-61, 159-161). */
        val path = ArrayDeque<Pair<Int, Int>>()
        var pathGoal: Pair<Int, Int>? = null
    }

    private class JumpState(
        val fromX: Double,
        val fromY: Double,
        val toX: Double,
        val toY: Double,
        val frames: Int,
        val peakPx: Double,
    ) {
        var frame: Int = 0
    }

    private val hero = Actor(
        initialX * project.tileSize.toDouble(),
        initialY * project.tileSize.toDouble(),
    ).apply {
        squareHitbox = project.heroSquareHitbox
    }

    /** One hero path sample; [distance] is arc length from the trail start. */
    private class TrailPoint(val pixelX: Double, val pixelY: Double, val distance: Double)

    /**
     * Hero path the party trails along, oldest first. Followers sit one tile
     * of arc length apart behind the hero and ignore passability: the hero
     * already proved the path walkable, and a follower must not get stuck on
     * a door or NPC that moved onto it since.
     */
    private val heroTrail: Deque<TrailPoint> = ArrayDeque()
    private val followerSlots = Array(MAX_FOLLOWERS) {
        FollowerState(hero.pixelX, hero.pixelY, Direction.DOWN, moving = false, walkFrames = 0L)
    }
    private val followerActors = Array(MAX_FOLLOWERS) {
        Actor(hero.pixelX, hero.pixelY).apply {
            basePatternColumn = project.charaPatterns.coerceIn(3, 5) / 2
            moveSpeedSetting = 3
        }
    }
    private val followerDetached = BooleanArray(MAX_FOLLOWERS)

    /** Resolves a route graphic entry (system database type 8) to a file. */
    var routeGraphicResolver: (Int) -> String? = { null }

    /** Plays a route sound entry (system database type 3, SE channel). */
    var routeSoundPlayer: (Int) -> Unit = {}

    /** Reads a raw variable reference used as a route-step operand. */
    var routeVariableReader: (Int) -> Int = { raw ->
        if (raw >= 1_000_000) readVariable(decodePageVarRef(raw)) else raw
    }

    /** Writes a raw variable reference from a route variable step. */
    var routeVariableWriter: (Int, Int) -> Unit = { _, _ -> }

    /**
     * A route step type with no playback model: skipped, reported
     * here once per type per engine, like onUnhandled for opcodes.
     * Args are the raw step operands.
     */
    var routeUnknownStepHandler: (Int, List<Int>) -> Unit = { _, _ -> }

    private val reportedUnknownRouteSteps = HashSet<Int>()

    /** Identity of the loaded map, used to park cross-map event moves. */
    var currentMapKey: String? = null

    private data class ParkedEvent(
        val tileX: Int,
        val tileY: Int,
        val facing: Direction,
        val opacity: Int,
        val slipThrough: Boolean,
        val aboveHero: Boolean,
        val fixedDirection: Boolean,
        val idleAnimation: Boolean,
        val moveAnimation: Boolean,
        val squareHitbox: Boolean,
        val halfTileMovement: Boolean,
        val graphicEntry: Int?,
        val graphicFile: String?,
        val patternColumn: Int?,
        val moveSpeedSetting: Int,
        val moveFrequency: Int,
        val animationFrequency: Int,
    )

    private val parkedEvents = HashMap<String, HashMap<Int, ParkedEvent>>()
    private var eventActors: List<EventActor> = emptyList()
    private val random = Random(randomSeed)

    var playerPixelX: Double
        get() = hero.pixelX
        private set(value) { hero.pixelX = value }
    var playerPixelY: Double
        get() = hero.pixelY
        private set(value) { hero.pixelY = value }
    // val + setFacing(): a private setter would clash on the JVM with
    // the setFacing function the runtime host calls.
    val facing: Direction
        get() = hero.facing
    val heroMoving: Boolean get() = hero.moving
    val heroWalkFrames: Long get() = hero.walkFrames
    val heroGraphicFile: String? get() = hero.graphicFile
    val heroPatternColumn: Int? get() = hero.forcedCell ?: hero.patternColumn
    val heroIdleAnimation: Boolean get() = hero.idleAnimation || hero.forceWalkAnimation
    val heroMoveAnimation: Boolean get() = hero.moveAnimation && hero.stepAnimation
    val heroAboveHero: Boolean get() = hero.aboveHero
    val heroHeightPx: Int get() = kotlin.math.round(hero.heightPx + hero.heightOffsetPx).toInt()
    val heroAnimationFrequency: Int get() = hero.animationFrequency
    var heroOpacity: Int
        get() = hero.opacity
        set(value) { hero.opacity = value.coerceIn(0, 255) }

    /** Event whose interpreter is running; move-route target -1 resolves to it. */
    var currentEventId: Int? = null

    /** 230/231: autonomous map-event movement while an event is processed. */
    var moveDuringEvent: Boolean = true

    /** One map event's runtime placement, for saves. */
    data class EventPlacement(
        val eventId: Int, val pixelX: Double, val pixelY: Double,
        val facing: String, val opacity: Int, val slipThrough: Boolean,
        val aboveHero: Boolean, val fixedDirection: Boolean,
        val cooldown: Int, val customRouteDone: Boolean,
        val departed: Boolean = false,
        val idleAnimation: Boolean = false,
        val moveAnimation: Boolean = true,
        val squareHitbox: Boolean = false,
        val halfTileMovement: Boolean = false,
    )

    /** Hero/scroll/event placement that a save must carry besides the tile. */
    data class PlacementSnapshot(
        val heroPixelX: Double = -1.0, val heroPixelY: Double = -1.0,
        val heroOpacity: Int = 255, val heroSlipThrough: Boolean = false,
        val heroAboveHero: Boolean = false, val heroFixedDirection: Boolean = false,
        val scrollLocked: Boolean = false, val scrollPixelX: Int = 0,
        val scrollPixelY: Int = 0,
        val scrollLockedX: Boolean = scrollLocked,
        val scrollLockedY: Boolean = scrollLocked,
        val events: List<EventPlacement> = emptyList(),
        val completedAutoruns: Map<Int, Int> = emptyMap(),
    )

    fun placementSnapshot(): PlacementSnapshot = PlacementSnapshot(
        heroPixelX = hero.pixelX, heroPixelY = hero.pixelY,
        heroOpacity = hero.opacity, heroSlipThrough = hero.slipThrough,
        heroAboveHero = hero.aboveHero, heroFixedDirection = hero.fixedDirection,
        scrollLocked = scrollLockedX || scrollLockedY,
        scrollPixelX = scrollPixelX, scrollPixelY = scrollPixelY,
        scrollLockedX = scrollLockedX, scrollLockedY = scrollLockedY,
        events = eventActors.map { ea ->
            EventPlacement(
                ea.event.eventId, ea.actor.pixelX, ea.actor.pixelY,
                ea.actor.facing.name, ea.actor.opacity, ea.actor.slipThrough,
                ea.actor.aboveHero, ea.actor.fixedDirection, ea.cooldown,
                ea.customRouteDone, ea.departed, ea.actor.idleAnimation,
                ea.actor.moveAnimation, ea.actor.squareHitbox,
                ea.actor.halfTileMovement,
            )
        },
        completedAutoruns = HashMap(completedAutoruns),
    )

    /** Applies a saved placement after [replaceMap] rebuilt the actors. */
    fun restorePlacement(snapshot: PlacementSnapshot) {
        if (snapshot.heroPixelX >= 0) hero.pixelX = snapshot.heroPixelX
        if (snapshot.heroPixelY >= 0) hero.pixelY = snapshot.heroPixelY
        hero.opacity = snapshot.heroOpacity.coerceIn(0, 255)
        hero.slipThrough = snapshot.heroSlipThrough
        hero.aboveHero = snapshot.heroAboveHero
        hero.fixedDirection = snapshot.heroFixedDirection
        scrollLockedX = snapshot.scrollLockedX
        scrollLockedY = snapshot.scrollLockedY
        scrollPixelX = snapshot.scrollPixelX
        scrollPixelY = snapshot.scrollPixelY
        val byId = eventActors.associateBy { it.event.eventId }
        for (saved in snapshot.events) {
            val ea = byId[saved.eventId] ?: continue
            ea.actor.pixelX = saved.pixelX
            ea.actor.pixelY = saved.pixelY
            runCatching { ea.actor.facing = Direction.valueOf(saved.facing) }
            ea.actor.opacity = saved.opacity.coerceIn(0, 255)
            ea.actor.slipThrough = saved.slipThrough
            ea.actor.aboveHero = saved.aboveHero
            ea.actor.fixedDirection = saved.fixedDirection
            ea.cooldown = saved.cooldown
            ea.customRouteDone = saved.customRouteDone
            ea.departed = saved.departed
            ea.actor.idleAnimation = saved.idleAnimation
            ea.actor.moveAnimation = saved.moveAnimation
            ea.actor.squareHitbox = saved.squareHitbox
            ea.actor.halfTileMovement = saved.halfTileMovement
        }
        completedAutoruns.clear()
        completedAutoruns.putAll(snapshot.completedAutoruns)
    }

    /** Set when an event transfers; consumed by the host. */
    var pendingTransfer: Pair<Int, Pair<Int, Int>>? = null
        private set

    /** Cheat surface: ignore tile/event passability for the hero. */
    var noClip: Boolean = false

    private val firedTriggers: Deque<FiredTrigger> = ArrayDeque()
    private var lastRefusedTouch: Pair<Int, Int>? = null
    /** Autorun pages fire once per activation: eventId to page index. */
    private val completedAutoruns = HashMap<Int, Int>()
    private val heldDirections = mutableSetOf<Direction>()
    private var confirmPressedThisTick = false
    private var scrollLockedX = false
    private var scrollLockedY = false
    private var scrollPixelX = 0
    private var scrollPixelY = 0
    private val mapShake = WolfMapShake()
    /** Player-touch events the hero currently overlaps (entry-edge detection). */
    private val insidePlayerTouch = HashSet<Int>()

    /** Chip Management (240/241/242) overrides; revert on map change. */
    val chipState = WolfChipState()

    /** Tile passability cache for the current map's tileset. */
    private var passability: List<TileSetData.Passability>? = null
    private var autotileCellCount: Int = 0

    /** Picture and bitmap caches owned outside the engine; set by the runtime host. */
    var onMapReplaced: () -> Unit = {}

    init {
        hero.basePatternColumn = project.charaPatterns.coerceIn(3, 5) / 2
        hero.moveSpeedSetting = 3
        refreshTilesetState()
        resetEventActors()
        resetFollowerTrail()
    }

    /**
     * Palette cells before the base chips (blank cell plus autotile slots:
     * v2 carries 15 autotile files, v3 carries 31). Tag/passability entries
     * follow palette order.
     */
    private fun refreshTilesetState() {
        val tileset = tilesets.tilesets
            .getOrNull(chipState.chipsetOverride ?: map.tilesetId)
        passability = tileset?.tilePassability
        autotileCellCount = (tileset?.autoTileFiles?.size ?: 0) + 1
    }

    private fun resetEventActors() {
        val ts = project.tileSize.toDouble()
        eventActors = map.events.map { event ->
            EventActor(event, Actor(event.x * ts, event.y * ts))
        }
        refreshEventPages(initial = true)
    }

    /** Applies a successful map transfer and discards triggers from the prior map. */
    fun replaceMap(nextMap: MapFile, tileX: Int, tileY: Int, mapKey: String? = null) {
        if (mapKey != null) currentMapKey = mapKey
        // Chip overrides are per-map in WOLF; a transfer reverts them.
        chipState.clear()
        map = nextMap
        refreshTilesetState()
        val ts = project.tileSize.toDouble()
        val clampedX = tileX.coerceIn(0, (nextMap.width - 1).coerceAtLeast(0))
        val clampedY = tileY.coerceIn(0, (nextMap.height - 1).coerceAtLeast(0))
        hero.pixelX = clampedX * ts
        hero.pixelY = clampedY * ts
        hero.route = null
        cancelHeroStep()
        hero.slipThrough = false
        hero.aboveHero = false
        hero.fixedDirection = false
        hero.moving = false
        // Followers gather on the hero; the old map's path means nothing here.
        resetFollowerTrail()
        pendingTransfer = null
        firedTriggers.clear()
        lastRefusedTouch = null
        completedAutoruns.clear()
        insidePlayerTouch.clear()
        heldDirections.clear()
        scrollLockedX = false
        scrollLockedY = false
        mapShake.reset()
        resetEventActors()
        applyParkedEvents()
        onMapReplaced()
    }

    private fun applyParkedEvents() {
        val key = currentMapKey ?: return
        val parked = parkedEvents[key] ?: return
        val ts = project.tileSize.toDouble()
        for (ea in eventActors) {
            val saved = parked[ea.event.eventId] ?: continue
            val actor = ea.actor
            actor.pixelX = saved.tileX.coerceIn(0, (map.width - 1).coerceAtLeast(0)) * ts
            actor.pixelY = saved.tileY.coerceIn(0, (map.height - 1).coerceAtLeast(0)) * ts
            actor.facing = saved.facing
            actor.opacity = saved.opacity.coerceIn(0, 255)
            actor.slipThrough = saved.slipThrough
            actor.aboveHero = saved.aboveHero
            actor.fixedDirection = saved.fixedDirection
            actor.idleAnimation = saved.idleAnimation
            actor.moveAnimation = saved.moveAnimation
            actor.squareHitbox = saved.squareHitbox
            actor.halfTileMovement = saved.halfTileMovement
            actor.graphicEntry = saved.graphicEntry
            actor.graphicFile = saved.graphicFile
            actor.patternColumn = saved.patternColumn
            actor.moveSpeedSetting = saved.moveSpeedSetting.coerceIn(0, 6)
            actor.moveFrequency = saved.moveFrequency
            actor.animationFrequency = saved.animationFrequency
            actor.route = null
            actor.moving = false
            ea.departed = false
        }
    }

    fun setFacing(direction: Direction) {
        hero.facing = direction
    }

    /** Applies a 240/241/242 chip command against the current map. */
    fun applyChipChange(command: io.github.gdlbo.makerplay.wolfformat.EventCommand, resolveValue: (Int) -> Int): Boolean {
        val changed = chipState.apply(command, resolveValue)
        if (changed && command.commandType == 241) refreshTilesetState()
        return changed
    }

    /** Restores chip overrides from a save without clearing them on replace. */
    fun restoreChipState(
        settings: Map<Int, Int>,
        chipset: Int?,
        cells: Map<Triple<Int, Int, Int>, Int>,
    ) {
        chipState.restore(settings, chipset, cells)
        refreshTilesetState()
    }

    fun position(): Position {
        val ts = project.tileSize.toDouble()
        return Position(
            tileX = floor(hero.pixelX / ts).toInt(),
            tileY = floor(hero.pixelY / ts).toInt(),
            offsetX = (hero.pixelX % ts) / ts,
            offsetY = (hero.pixelY % ts) / ts,
        )
    }

    fun eventStates(): List<EventState> = eventActors.mapNotNull { ea ->
        if (ea.departed) return@mapNotNull null
        val page = ea.page ?: return@mapNotNull null
        val shakeSign = if ((ea.actor.shakeTotal - ea.actor.shakeFrames) % 2 == 0) 1 else -1
        EventState(
            event = ea.event,
            page = page,
            pixelX = ea.actor.pixelX +
                if (ea.actor.shakeFrames > 0) ea.actor.shakeDx * shakeSign else 0,
            pixelY = ea.actor.pixelY +
                if (ea.actor.shakeFrames > 0) ea.actor.shakeDy * shakeSign else 0,
            facing = ea.actor.facing,
            opacity = ea.actor.opacity,
            colourOffset = colourOffset(ea.actor),
            moving = ea.actor.moving,
            walkFrames = ea.actor.walkFrames,
            graphicFile = ea.actor.graphicFile,
            patternColumn = ea.actor.forcedCell ?: ea.actor.patternColumn,
            idleAnimation = ea.actor.idleAnimation || ea.actor.forceWalkAnimation,
            moveAnimation = ea.actor.moveAnimation && ea.actor.stepAnimation,
            aboveHero = ea.actor.aboveHero,
            animationFrequency = ea.actor.animationFrequency,
            heightPx = kotlin.math.round(ea.actor.heightPx + ea.actor.heightOffsetPx).toInt(),
        )
    }

    /**
     * First [count] followers, nearest first. Slots are tracked whether or
     * not a member currently occupies them, so inserting a member mid-map
     * places it on the trail instead of on the hero.
     */
    fun followerStates(count: Int): List<FollowerState> =
        followerSlots.take(count.coerceIn(0, MAX_FOLLOWERS)).mapIndexed { index, state ->
            val actor = followerActors[index]
            val sign = if ((actor.shakeTotal - actor.shakeFrames) % 2 == 0) 1 else -1
            state.copy(
                pixelX = state.pixelX + if (actor.shakeFrames > 0) actor.shakeDx * sign else 0,
                pixelY = state.pixelY + if (actor.shakeFrames > 0) actor.shakeDy * sign else 0,
                opacity = actor.opacity,
                colourOffset = colourOffset(actor),
                heightPx = kotlin.math.round(actor.heightPx + actor.heightOffsetPx).toInt(),
            )
        }

    fun heroColourOffset(): Triple<Int, Int, Int> = colourOffset(hero)

    private fun colourOffset(actor: Actor): Triple<Int, Int, Int> {
        var r = 0
        var g = 0
        var b = 0
        if (actor.flashFrames > 0 && actor.flashTotal > 0) {
            r += actor.flashRgb.first * 255 / 100 * actor.flashFrames / actor.flashTotal
            g += actor.flashRgb.second * 255 / 100 * actor.flashFrames / actor.flashTotal
            b += actor.flashRgb.third * 255 / 100 * actor.flashFrames / actor.flashTotal
        }
        if (actor.flickerDuration > 0 && actor.flickerRgb != Triple(0, 0, 0)) {
            val duration = actor.flickerDuration.toLong()
            // Phase runs from the effect start, not the global clock.
            val elapsed = (tickCount - actor.flickerStartTick).coerceAtLeast(0)
            val strength = if (actor.flickerSaw) {
                1.0 - (elapsed % duration).toDouble() / duration
            } else if (elapsed % (duration * 2) < duration) {
                1.0
            } else {
                0.0
            }
            r += (actor.flickerRgb.first * 2.55 * strength).toInt()
            g += (actor.flickerRgb.second * 2.55 * strength).toInt()
            b += (actor.flickerRgb.third * 2.55 * strength).toInt()
        }
        return Triple(r, g, b)
    }

    /** Gathers every follower onto the hero (270 warp-to-hero special). */
    fun warpFollowersToHero() {
        resetFollowerTrail()
    }

    private fun followerStateOf(index: Int): FollowerState {
        val actor = followerActors[index]
        return FollowerState(
            pixelX = actor.pixelX,
            pixelY = actor.pixelY,
            facing = actor.facing,
            moving = actor.moving,
            walkFrames = actor.walkFrames,
            opacity = actor.opacity,
            graphicFile = actor.graphicFile,
            patternColumn = actor.forcedCell ?: actor.patternColumn,
            idleAnimation = actor.idleAnimation || actor.forceWalkAnimation,
            moveAnimation = actor.moveAnimation && actor.stepAnimation,
            aboveHero = actor.aboveHero,
            animationFrequency = actor.animationFrequency,
            heightPx = kotlin.math.round(actor.heightPx + actor.heightOffsetPx).toInt(),
        )
    }

    private fun resetFollowerTrail() {
        heroTrail.clear()
        heroTrail.addLast(TrailPoint(hero.pixelX, hero.pixelY, 0.0))
        for (index in followerSlots.indices) {
            val actor = followerActors[index]
            actor.pixelX = hero.pixelX
            actor.pixelY = hero.pixelY
            actor.facing = hero.facing
            actor.route = null
            actor.moving = false
            followerDetached[index] = false
            followerSlots[index] = followerStateOf(index)
        }
    }

    /** Records the hero's end-of-frame position and re-seats the followers. */
    private fun sampleFollowerTrail() {
        val last = heroTrail.peekLast() ?: run {
            resetFollowerTrail()
            return
        }
        val dx = hero.pixelX - last.pixelX
        val dy = hero.pixelY - last.pixelY
        val step = kotlin.math.hypot(dx, dy)
        if (step > 0.001) {
            heroTrail.addLast(TrailPoint(hero.pixelX, hero.pixelY, last.distance + step))
            // Keep a tile of slack past the last follower so interpolation
            // at the cutoff still has a segment to sit on.
            val keepFrom = heroTrail.peekLast().distance -
                (MAX_FOLLOWERS + 1) * project.tileSize
            while (heroTrail.size > 2 && heroTrail.elementAt(1).distance <= keepFrom) {
                heroTrail.pollFirst()
            }
        }
        val heroMoved = step > 0.001
        val total = heroTrail.peekLast().distance
        for (index in followerSlots.indices) {
            val actor = followerActors[index]
            val target = total - (index + 1) * project.tileSize
            val (pixelX, pixelY, facing) = trailPointAt(target)
            if (actor.route != null) {
                followerSlots[index] = followerStateOf(index)
                continue
            }
            if (followerDetached[index]) {
                if (heroMoved) {
                    val dx = pixelX - actor.pixelX
                    val dy = pixelY - actor.pixelY
                    val distance = kotlin.math.hypot(dx, dy)
                    val speed = maxOf(heroSpeed(), routeSpeed(actor.moveSpeedSetting, heroTable = true))
                    if (distance <= speed) {
                        actor.pixelX = pixelX
                        actor.pixelY = pixelY
                        actor.facing = facing
                        actor.moving = distance > 0.001
                        followerDetached[index] = false
                    } else {
                        actor.pixelX += dx / distance * speed
                        actor.pixelY += dy / distance * speed
                        actor.facing = directionOf(dx, dy)
                        actor.moving = true
                    }
                    if (actor.moving) actor.walkFrames += actor.animationFrequency
                } else {
                    actor.moving = false
                }
                followerSlots[index] = followerStateOf(index)
                continue
            }
            val moved = abs(pixelX - actor.pixelX) > 0.001 ||
                abs(pixelY - actor.pixelY) > 0.001
            actor.pixelX = pixelX
            actor.pixelY = pixelY
            actor.facing = facing
            actor.moving = moved
            if (moved) actor.walkFrames += actor.animationFrequency
            followerSlots[index] = followerStateOf(index)
        }
    }

    /** Position and travel direction [distance] along the recorded path. */
    private fun trailPointAt(distance: Double): Triple<Double, Double, Direction> {
        val first = heroTrail.peekFirst()
        if (distance <= first.distance || heroTrail.size == 1) {
            // Not enough path yet: stacked where the trail began, facing the
            // way the hero set off (or the hero's facing before any step).
            val next = heroTrail.elementAtOrNull(1)
            val facing = if (next == null) {
                hero.facing
            } else {
                directionOf(next.pixelX - first.pixelX, next.pixelY - first.pixelY)
            }
            return Triple(first.pixelX, first.pixelY, facing)
        }
        var previous = first
        for (point in heroTrail) {
            if (point.distance >= distance) {
                val segment = point.distance - previous.distance
                val fraction = if (segment > 0.001) {
                    (distance - previous.distance) / segment
                } else {
                    0.0
                }
                return Triple(
                    previous.pixelX + (point.pixelX - previous.pixelX) * fraction,
                    previous.pixelY + (point.pixelY - previous.pixelY) * fraction,
                    directionOf(point.pixelX - previous.pixelX, point.pixelY - previous.pixelY),
                )
            }
            previous = point
        }
        val last = heroTrail.peekLast()
        return Triple(last.pixelX, last.pixelY, hero.facing)
    }

    private fun directionOf(dx: Double, dy: Double): Direction {
        val direction = Direction.fromDelta(
            when {
                dx < -0.001 -> -1
                dx > 0.001 -> 1
                else -> 0
            },
            when {
                dy < -0.001 -> -1
                dy > 0.001 -> 1
                else -> 0
            },
        ) ?: return hero.facing
        return direction.resolveStepFacing(hero.facing, project.charaDirections == 8)
    }

    /** Current input state; called once per tick before [tick]. */
    fun setInput(directions: Set<Direction>, confirmPressed: Boolean) {
        heldDirections.clear()
        heldDirections.addAll(directions)
        confirmPressedThisTick = confirmPressed
    }

    /** Free-movement step in progress: releasing the key mid-step
     * still completes it, and the next tap starts the next tile. */
    private var heroStepTargetX: Double? = null
    private var heroStepTargetY: Double? = null
    private var heroStepDirX = 0
    private var heroStepDirY = 0

    private fun cancelHeroStep() {
        heroStepTargetX = null
        heroStepTargetY = null
        heroStepDirX = 0
        heroStepDirY = 0
    }

    /** Advances exactly one logical frame. */
    fun tick() {
        if (pendingTransfer != null) return
        advanceRouteAndEffects(sampleTrail = false)
        val routeBlocksInput = hero.route?.let { it.commandRoute && it.waitUntilDone } == true
        if (routeBlocksInput) cancelHeroStep()
        if (!routeBlocksInput && heroStepTargetX == null && heldDirections.isNotEmpty()) {
            val direction = inputDirection(heldDirections)
            hero.facing = direction.resolveStepFacing(hero.facing, project.charaDirections == 8)
            val ts = project.tileSize.toDouble()
            heroStepDirX = direction.dx
            heroStepDirY = direction.dy
            heroStepTargetX = kotlin.math.round(hero.pixelX / ts) * ts + direction.dx * ts
            heroStepTargetY = kotlin.math.round(hero.pixelY / ts) * ts + direction.dy * ts
        }
        if (!routeBlocksInput && heroStepTargetX != null) {
            val diagonal = heroStepDirX != 0 && heroStepDirY != 0
            val remaining = maxOf(
                abs(heroStepTargetX!! - hero.pixelX),
                abs(heroStepTargetY!! - hero.pixelY),
            )
            val distance = minOf(
                heroSpeed() * if (diagonal) 0.7071 else 1.0,
                remaining,
            )
            if (distance <= 0.001 ||
                tryMove(hero, isHero = true, heroStepDirX, heroStepDirY, distance) <= 0.0
            ) {
                // Blocked steps end where they stand instead of
                // retrying against the wall every frame.
                cancelHeroStep()
                hero.moving = false
            } else if (abs(heroStepTargetX!! - hero.pixelX) <= 0.001 &&
                abs(heroStepTargetY!! - hero.pixelY) <= 0.001
            ) {
                cancelHeroStep()
            }
        } else if (!routeBlocksInput && heldDirections.isEmpty()) {
            checkActionTrigger()
        }
        sampleFollowerTrail()
        detectTouchTriggers()
        detectStandingTriggers()
    }

    /** Advances routes/NPCs/effects while an event interpreter is active. */
    fun advanceRouteAndEffects(sampleTrail: Boolean = true) {
        if (pendingTransfer != null) return
        refreshEventPages()
        tickActorRoute(hero, isHero = true)
        for (actor in followerActors) tickActorRoute(actor, isHero = false)
        for (ea in eventActors) {
            if (ea.departed || ea.page == null) continue
            val route = ea.actor.route
            if (route != null) {
                if (!moveDuringEvent && !route.commandRoute) {
                    ea.actor.moving = false
                    continue
                }
                tickActorRoute(ea.actor, isHero = false)
                if (ea.actor.route == null && !route.commandRoute) {
                    // Autonomous step/route finished: pause per move frequency.
                    ea.cooldown = pauseFrames(ea.page!!.route.moveFrequency)
                    if (!route.repeat && ea.page!!.route.moveRouteMode == 1) {
                        ea.customRouteDone = true
                    }
                }
            } else if (moveDuringEvent) {
                // A route that starts this frame also moves this frame.
                tickAutonomous(ea)
                val started = ea.actor.route
                if (started != null) {
                    tickActorRoute(ea.actor, isHero = false)
                    if (ea.actor.route == null && !started.commandRoute) {
                        ea.cooldown = pauseFrames(ea.page!!.route.moveFrequency)
                        if (!started.repeat && ea.page!!.route.moveRouteMode == 1) {
                            ea.customRouteDone = true
                        }
                    }
                }
            }
        }
        mapShake.tick(project.fps)
        for (actor in listOf(hero) + followerActors.toList() + eventActors.map { it.actor }) {
            if ((actor.idleAnimation || actor.forceWalkAnimation) && !actor.moving) {
                actor.walkFrames += actor.animationFrequency
            }
            if (actor.shakeFrames > 0) actor.shakeFrames--
            if (actor.flashFrames > 0) actor.flashFrames--
        }
        if (sampleTrail) sampleFollowerTrail()
        tickCount++
    }

    private fun heroSpeed(): Double = project.heroStagePx(hero.moveSpeedSetting)

    private fun routeSpeed(setting: Int, heroTable: Boolean = false): Double =
        if (heroTable) project.heroStagePx(setting) else project.eventStagePx(setting)

    /**
     * Pause between autonomous steps, by move-frequency setting
     * (0..6, standard 3): the idle counter must pass 20 * f^2 frames
     * at 60 fps, so higher values wait longer and 0 never waits.
     * Forced command routes are not gated by frequency.
     */
    private fun pauseFrames(frequency: Int): Int {
        val f = frequency.coerceIn(0, 6)
        return 20 * f * f * project.fps.coerceAtLeast(1) / 60
    }

    /** Queues a custom move route on the hero. */
    fun queueHeroRoute(
        steps: List<MoveRoute.Step>,
        waitUntilDone: Boolean,
        skipImpossible: Boolean,
        repeat: Boolean = false,
        moveSpeedSetting: Int = -1,
    ) {
        if (moveSpeedSetting >= 0) hero.moveSpeedSetting = moveSpeedSetting.coerceIn(0, 6)
        cancelHeroStep()
        hero.route = RoutePlayback(
            steps = steps,
            skipImpossible = skipImpossible,
            repeat = repeat,
            commandRoute = true,
            waitUntilDone = waitUntilDone,
            pauseAfterStepFrames = 0,
            moveSpeed = routeSpeed(hero.moveSpeedSetting, heroTable = true),
            heroSpeedTable = true,
            halfTileMovement = hero.halfTileMovement,
        )
    }

    /** Queues a custom move route on a party follower (0 = first member). */
    fun queueFollowerRoute(
        index: Int,
        steps: List<MoveRoute.Step>,
        skipImpossible: Boolean,
        repeat: Boolean = false,
        moveSpeedSetting: Int = -1,
    ): Boolean {
        val actor = followerActors.getOrNull(index) ?: return false
        if (moveSpeedSetting >= 0) actor.moveSpeedSetting = moveSpeedSetting.coerceIn(0, 6)
        followerDetached[index] = true
        actor.route = RoutePlayback(
            steps = steps,
            skipImpossible = skipImpossible,
            repeat = repeat,
            commandRoute = true,
            pauseAfterStepFrames = 0,
            moveSpeed = routeSpeed(actor.moveSpeedSetting, heroTable = true),
            heroSpeedTable = true,
            halfTileMovement = actor.halfTileMovement,
        )
        followerSlots[index] = followerStateOf(index)
        return true
    }

    /** Queues a custom move route on a map event. False when no such event. */
    fun queueEventRoute(
        eventId: Int,
        steps: List<MoveRoute.Step>,
        skipImpossible: Boolean,
        repeat: Boolean = false,
        moveSpeedSetting: Int = -1,
    ): Boolean {
        val ea = eventActors.firstOrNull { it.event.eventId == eventId } ?: return false
        // A route addressed to a parked event means the script expects
        // it on this map; bring it back instead of dropping both.
        ea.departed = false
        if (moveSpeedSetting >= 0) ea.actor.moveSpeedSetting = moveSpeedSetting.coerceIn(0, 6)
        ea.actor.route = RoutePlayback(
            steps = steps,
            skipImpossible = skipImpossible,
            repeat = repeat,
            commandRoute = true,
            pauseAfterStepFrames = 0,
            moveSpeed = routeSpeed(ea.actor.moveSpeedSetting),
            halfTileMovement = ea.actor.halfTileMovement,
        )
        return true
    }

    /** True when no opcode-201 command route is running on hero or events. */
    fun routesIdle(): Boolean =
        hero.route?.commandRoute != true &&
            followerActors.none { it.route?.commandRoute == true } &&
            eventActors.none { it.actor.route?.commandRoute == true }

    /** Moves the hero instantly within the current map. */
    fun teleportHero(tileX: Int, tileY: Int) {
        val ts = project.tileSize.toDouble()
        hero.pixelX = tileX.coerceIn(0, (map.width - 1).coerceAtLeast(0)) * ts
        hero.pixelY = tileY.coerceIn(0, (map.height - 1).coerceAtLeast(0)) * ts
        hero.route = null
        cancelHeroStep()
        hero.moving = false
        hero.heightPx = 0.0
        resetFollowerTrail()
    }

    /** Moves an event instantly (teleport command targeting an event). */
    fun teleportEvent(eventId: Int, tileX: Int, tileY: Int): Boolean {
        val ea = eventActors.firstOrNull { it.event.eventId == eventId } ?: return false
        val ts = project.tileSize.toDouble()
        ea.actor.pixelX = tileX.coerceIn(0, (map.width - 1).coerceAtLeast(0)) * ts
        ea.actor.pixelY = tileY.coerceIn(0, (map.height - 1).coerceAtLeast(0)) * ts
        ea.actor.route = null
        ea.actor.moving = false
        ea.departed = false
        currentMapKey?.let { key ->
            parkedEvents.getOrPut(key) { HashMap() }[eventId] =
                parkedEventOf(ea.actor, tileX, tileY)
        }
        return true
    }

    /**
     * Parks an event on another map. It leaves the current map at once and
     * is placed when that map loads; the placement is kept for later visits.
     */
    fun teleportEventToMap(eventId: Int, mapKey: String, tileX: Int, tileY: Int): Boolean {
        if (mapKey == currentMapKey) return teleportEvent(eventId, tileX, tileY)
        val ea = eventActors.firstOrNull { it.event.eventId == eventId }
        val actor = ea?.actor
        parkedEvents.getOrPut(mapKey) { HashMap() }[eventId] = if (actor != null) {
            parkedEventOf(actor, tileX, tileY)
        } else {
            ParkedEvent(
                tileX = tileX, tileY = tileY, facing = Direction.DOWN, opacity = 255,
                slipThrough = false, aboveHero = false, fixedDirection = false,
                idleAnimation = false, moveAnimation = true, squareHitbox = false,
                halfTileMovement = false, graphicEntry = null, graphicFile = null,
                patternColumn = null, moveSpeedSetting = 3,
                moveFrequency = 0, animationFrequency = 3,
            )
        }
        if (ea != null) {
            ea.departed = true
            ea.actor.route = null
            ea.actor.moving = false
        }
        return true
    }

    private fun parkedEventOf(actor: Actor, tileX: Int, tileY: Int) = ParkedEvent(
        tileX = tileX,
        tileY = tileY,
        facing = actor.facing,
        opacity = actor.opacity,
        slipThrough = actor.slipThrough,
        aboveHero = actor.aboveHero,
        fixedDirection = actor.fixedDirection,
        idleAnimation = actor.idleAnimation,
        moveAnimation = actor.moveAnimation,
        squareHitbox = actor.squareHitbox,
        halfTileMovement = actor.halfTileMovement,
        graphicEntry = actor.graphicEntry,
        graphicFile = actor.graphicFile,
        patternColumn = actor.patternColumn,
        moveSpeedSetting = actor.moveSpeedSetting,
        moveFrequency = actor.moveFrequency,
        animationFrequency = actor.animationFrequency,
    )

    private fun actorForTarget(target: Int): Pair<Actor, EventActor?>? = when (target) {
        -2 -> hero to null
        -1 -> currentEventId?.let { id ->
            eventActors.firstOrNull { it.event.eventId == id && !it.departed }
                ?.let { it.actor to it }
        }
        in -7..-3 -> followerActors.getOrNull(-target - 3)?.let { it to null }
        in 0..Int.MAX_VALUE ->
            eventActors.firstOrNull { it.event.eventId == target && !it.departed }
                ?.let { it.actor to it }
        else -> null
    }

    private fun rawChipAt(layer: Int, tileX: Int, tileY: Int): Int {
        if (tileX !in 0 until map.width || tileY !in 0 until map.height) return -1
        val plane = map.layers.getOrNull(layer) ?: return -1
        return chipState.chipAt(layer, tileX, tileY, plane[tileY * map.width + tileX])
    }

    private fun isClearChip(layer: Int, raw: Int): Boolean =
        // Autotile ID 1 is the reserved blank chip, whatever its pattern.
        raw < 0 || (layer > 0 && raw == 0) || raw in 100000 until 200000

    private fun chipNumberAt(layer: Int, tileX: Int, tileY: Int): Int {
        val raw = rawChipAt(layer, tileX, tileY)
        if (isClearChip(layer, raw)) return 0
        return if (raw >= 100000) raw / 100000 else raw
    }

    private fun tagOfChip(raw: Int): Int {
        if (raw < 0) return 0
        val tileset = tilesets.tilesets
            .getOrNull(chipState.chipsetOverride ?: map.tilesetId) ?: return 0
        val index = if (raw >= 100000) raw / 100000 - 1 else autotileCellCount + raw
        return tileset.tagNumbers.getOrNull(index) ?: 0
    }

    private fun layerTagAt(layer: Int, tileX: Int, tileY: Int): Int {
        val raw = rawChipAt(layer, tileX, tileY)
        return if (isClearChip(layer, raw)) 0 else tagOfChip(raw)
    }

    private fun uppermostLayer(tileX: Int, tileY: Int): Int? {
        for (layer in map.layers.indices.reversed()) {
            val raw = rawChipAt(layer, tileX, tileY)
            if (raw >= 0 && !isClearChip(layer, raw)) return layer
        }
        return null
    }

    /** Hero-follow camera origin, clamped to the map. */
    private fun followCameraPixel(): Pair<Int, Int> {
        val ts = project.tileSize.coerceAtLeast(1)
        val mapPixelW = map.width * ts
        val mapPixelH = map.height * ts
        val screenW = project.screenWidth.takeIf { it > 0 } ?: mapPixelW
        val screenH = project.screenHeight.takeIf { it > 0 } ?: mapPixelH
        val x = (hero.pixelX.toInt() + ts / 2 - screenW / 2)
            .coerceIn(0, (mapPixelW - screenW).coerceAtLeast(0))
        val y = (hero.pixelY.toInt() + ts / 2 - screenH / 2)
            .coerceIn(0, (mapPixelH - screenH).coerceAtLeast(0))
        return x to y
    }

    private fun cameraPixel(): Pair<Int, Int> {
        val (followX, followY) = followCameraPixel()
        return (if (scrollLockedX) scrollPixelX else followX) to
            (if (scrollLockedY) scrollPixelY else followY)
    }

    /** Pattern column as drawn: walk cycle while animated, else the
     *  set/base column, plus the diagonal block on 8-direction sheets. */
    private fun drawPatternColumn(actor: Actor): Int {
        val animated = (actor.moving && actor.moveAnimation) ||
            (!actor.moving && actor.idleAnimation)
        val column = if (animated) {
            WolfSceneLoader.charaWalkColumn(project.charaPatterns, actor.walkFrames)
        } else {
            (actor.patternColumn ?: actor.basePatternColumn).coerceAtLeast(0)
        }
        return if (actor.facing.isDiagonal && project.charaDirections == 8) {
            column + if (project.charaPatterns == 5) 5 else 3
        } else {
            column
        }
    }

    /**
     * 124 character field query. Fields: 0/1 tile X/Y, 2/3 precise
     * (half-tile) X/Y, 4 height, 5 direction, 6/7 screen X/Y, 8 shadow,
     * 9 tile tag, 10 event id, 11 on screen, 12 active page, 13 run
     * condition, 14/15 range extension, 16 pattern, 17 moving,
     * 28/29 screen X/Y with map zoom reflected (same value here).
     */
    fun characterField(target: Int, field: Int): Int? {
        val (actor, eventActor) = actorForTarget(target) ?: return null
        val tile = project.tileSize.coerceAtLeast(1)
        val tileX = floor(actor.pixelX / tile).toInt()
        val tileY = floor(actor.pixelY / tile).toInt()
        val (cameraX, cameraY) = cameraPixel()
        val screenX = actor.pixelX.toInt() - cameraX
        val screenY = actor.pixelY.toInt() - cameraY
        val page = eventActor?.page
        return when (field) {
            0 -> tileX
            1 -> tileY
            2 -> floor(actor.pixelX / (tile / 2.0)).toInt()
            3 -> floor(actor.pixelY * 2 / tile).toInt() - 1
            4 -> kotlin.math.round(actor.heightPx).toInt()
            5 -> actor.facing.numpad
            6, 28 -> screenX
            7, 29 -> screenY
            8 -> page?.shadowGraphicId ?: 0
            // A tag-0 chip is transparent for the current-tile-tag query.
            9 -> map.layers.indices.reversed()
                .firstNotNullOfOrNull { layerTagAt(it, tileX, tileY).takeIf { tag -> tag != 0 } } ?: 0
            10 -> eventActor?.event?.eventId ?: target
            11 -> if (screenX >= -tile && screenY >= -tile &&
                screenX < project.screenWidth && screenY < project.screenHeight
            ) 1 else 0
            12 -> eventActor?.let { if (it.pageIndex >= 0) it.pageIndex + 1 else 0 } ?: 0
            13 -> page?.triggerCondition ?: 0
            14 -> page?.rangeExtensionX ?: 0
            15 -> page?.rangeExtensionY ?: 0
            16 -> drawPatternColumn(actor)
            17 -> if (actor.moving) 1 else 0
            18 -> actor.opacity
            else -> null
        }
    }

    /**
     * 124 position field query: 0 uppermost tag, 1 event id, 2 passable
     * (tile), 3 passable (tile + event), 4 uppermost chip, 5/6/7 layer
     * chip, 8/9/10 layer tag. Passable answers YES=0, NO=1.
     */
    fun positionField(field: Int, tileX: Int, tileY: Int): Int? {
        val tilePassable = tileX in 0 until map.width && tileY in 0 until map.height &&
            listOf(Direction.DOWN, Direction.LEFT, Direction.RIGHT, Direction.UP)
                .any { walkable(tileX, tileY, it, forQuery = true) } &&
            !isCounterTile(tileX, tileY)
        return when (field) {
            // A tag-0 chip is transparent for the uppermost-tag query.
            0 -> map.layers.indices.reversed()
                .firstNotNullOfOrNull { layerTagAt(it, tileX, tileY).takeIf { tag -> tag != 0 } } ?: 0
            1 -> eventAt(tileX, tileY)?.eventId ?: -1
            2 -> if (tilePassable) 0 else 1
            3 -> if (tilePassable && eventAt(tileX, tileY) == null) 0 else 1
            4 -> uppermostLayer(tileX, tileY)?.let { chipNumberAt(it, tileX, tileY) } ?: 0
            in 5..7 -> chipNumberAt(field - 5, tileX, tileY)
            in 8..10 -> layerTagAt(field - 8, tileX, tileY)
            else -> null
        }
    }

    fun mapSize(): Pair<Int, Int> = map.width to map.height

    /** Tileset id in effect: the 241 override, else the map's own. */
    fun tilesetIdInEffect(): Int = chipState.chipsetOverride ?: map.tilesetId

    /** Map events on the current map. */
    fun eventCount(): Int = map.events.size

    /** Virtual screen size in pixels. */
    fun screenSize(): Pair<Int, Int> = project.screenWidth to project.screenHeight

    /** Event id standing under a screen pixel, or -1. */
    fun eventIdAtScreen(x: Int, y: Int): Int {
        val tile = project.tileSize.coerceAtLeast(1)
        val (cameraX, cameraY) = cameraPixel()
        val tileX = Math.floorDiv(x + cameraX, tile)
        val tileY = Math.floorDiv(y + cameraY, tile)
        return eventAt(tileX, tileY)?.eventId ?: -1
    }

    /**
     * 290 character position shift (type 7): pixel offset applied at
     * once; scripts re-issue it every frame with velocity values.
     */
    fun shiftCharacter(target: Int, dx: Int, dy: Int): Boolean {
        val (actor, _) = actorForTarget(target) ?: return false
        val tile = project.tileSize.coerceAtLeast(1)
        // Hero shifts respect tile passability, so a scripted gravity
        // velocity rests on the ground instead of sinking through it.
        // Event shifts stay unclamped: scripts move them freely.
        var nextX = actor.pixelX + dx
        var nextY = actor.pixelY + dy
        if (target == -2) {
            if (dx != 0) {
                val destTile = floor(nextX / tile).toInt()
                val direction = if (dx < 0) Direction.LEFT else Direction.RIGHT
                if (destTile != floor(actor.pixelX / tile).toInt() &&
                    !walkable(destTile, floor(actor.pixelY / tile).toInt(), direction)
                ) nextX = actor.pixelX
            }
            if (dy != 0) {
                val destTile = floor(nextY / tile).toInt()
                val direction = if (dy < 0) Direction.UP else Direction.DOWN
                if (destTile != floor(actor.pixelY / tile).toInt() &&
                    !walkable(floor(nextX / tile).toInt(), destTile, direction)
                ) nextY = actor.pixelY
            }
        }
        actor.pixelX = nextX
            .coerceIn(0.0, ((map.width - 1).coerceAtLeast(0) * tile).toDouble())
        actor.pixelY = nextY
            .coerceIn(0.0, ((map.height - 1).coerceAtLeast(0) * tile).toDouble())
        actor.moving = dx != 0 || dy != 0
        if (dx < 0 && !actor.fixedDirection) actor.facing = Direction.LEFT
        if (dx > 0 && !actor.fixedDirection) actor.facing = Direction.RIGHT
        return true
    }

    fun setCharacterOpacity(target: Int, value: Int): Boolean {
        val actor = effectActor(target) ?: return false
        actor.opacity = value.coerceIn(0, 255)
        return true
    }

    private fun effectActor(target: Int): Actor? = when {
        target in -7..-3 -> followerActors.getOrNull(-3 - target)
        else -> actorForTarget(target)?.first
    }

    fun shakeCharacter(target: Int, duration: Int, dx: Int, dy: Int): Boolean {
        val actor = effectActor(target) ?: return false
        actor.shakeFrames = if (duration > 0) duration else 10
        actor.shakeTotal = actor.shakeFrames
        actor.shakeDx = dx
        actor.shakeDy = dy
        return true
    }

    fun flashCharacter(
        target: Int,
        duration: Int,
        rgb: Triple<Int, Int, Int> = Triple(100, 100, 100),
    ): Boolean {
        val actor = effectActor(target) ?: return false
        actor.flashFrames = if (duration > 0) duration else 6
        actor.flashTotal = actor.flashFrames
        actor.flashRgb = rgb
        return true
    }

    /**
     * 290 character settings: flicker/auto-flash colour (2/3), forced
     * sprite cell (5, 1-based, <=0 restores), height offset (6, px,
     * at once), force walk animation (8), direction (9, numpad),
     * step animation (10), animation toggles (11 idle, 12 move) and
     * 13-19 through/above/speed/frequency/animation speed/step
     * width/standing pattern, which drive the actor flags.
     */
    fun setCharacterToggle(
        target: Int,
        kind: Int,
        value: Int,
        rgb: Triple<Int, Int, Int> = Triple(value, 0, 0),
        duration: Int = 0,
    ): Boolean {
        val actor = effectActor(target) ?: return false
        actor.effectToggles[kind] = value
        when (kind) {
            5 -> actor.forcedCell = if (value > 0) value - 1 else null
            6 -> actor.heightOffsetPx = value.toDouble()
            8 -> actor.forceWalkAnimation = value.coerceIn(0, 1) != 0
            9 -> Direction.fromNumpad(value)?.let { direction ->
                actor.facing = direction.resolveStepFacing(
                    actor.facing, project.charaDirections == 8,
                )
            }
            10 -> actor.stepAnimation = value != 0
            11 -> actor.idleAnimation = value != 0
            12 -> actor.moveAnimation = value != 0
            13 -> actor.slipThrough = value != 0
            14 -> actor.aboveHero = value != 0
            15 -> {
                actor.moveSpeedSetting = value.coerceIn(0, 6)
                actor.route?.let { route ->
                    route.moveSpeed = routeSpeed(
                        actor.moveSpeedSetting, route.heroSpeedTable,
                    )
                }
            }
            16 -> actor.moveFrequency = value.coerceIn(0, 6)
            17 -> actor.animationFrequency = value.coerceIn(0, 16)
            // Step width: 0 (or 50%) is a half tile, else full.
            18 -> {
                actor.halfTileMovement = value == 0 || value == 50
                actor.route?.halfTileMovement = actor.halfTileMovement
            }
            19 -> {
                actor.basePatternColumn = (value - 1).coerceAtLeast(0)
                actor.patternColumn = null
            }
        }
        if (kind == 2 || kind == 3) {
            if (rgb == Triple(0, 0, 0) || duration <= 0) {
                actor.flickerDuration = 0
                actor.flickerRgb = Triple(0, 0, 0)
            } else {
                // A parallel event re-issuing the same toggle keeps
                // the running phase.
                if (actor.flickerRgb != rgb || actor.flickerDuration != duration ||
                    actor.flickerSaw != (kind == 3)
                ) {
                    actor.flickerStartTick = tickCount
                }
                actor.flickerRgb = rgb
                actor.flickerDuration = duration
                actor.flickerSaw = kind == 3
            }
        }
        return true
    }

    /** 280 map shake; false when the mode nibble is not 0, 1 or 2. */
    fun configureMapShake(flags: Int, durationFrames: Int): Boolean =
        mapShake.configure(flags, durationFrames)

    /** 290 map-effect shake: per-axis pixel amplitudes. */
    fun startMapShakeAmplitude(dx: Int, dy: Int, durationFrames: Int) {
        mapShake.configureAmplitude(dx, dy, durationFrames, project.tileSize)
    }

    /** Locks both scroll axes at the current camera, or releases both. */
    fun setScrollLock(locked: Boolean) {
        if (locked) {
            lockScrollX()
            lockScrollY()
        } else {
            unlockScroll()
        }
    }

    /** Opcode 281 op 4: locks the camera X axis where it currently is. */
    fun lockScrollX() {
        if (!scrollLockedX) scrollPixelX = followCameraPixel().first
        scrollLockedX = true
    }

    /** Opcode 281 op 5: locks the camera Y axis where it currently is. */
    fun lockScrollY() {
        if (!scrollLockedY) scrollPixelY = followCameraPixel().second
        scrollLockedY = true
    }

    /** MoveScreen: locks both axes and shifts the camera, clamped to the map. */
    fun scrollBy(dx: Int, dy: Int) {
        lockScrollX()
        lockScrollY()
        val maxX = (map.width * project.tileSize - project.screenWidth).coerceAtLeast(0)
        val maxY = (map.height * project.tileSize - project.screenHeight).coerceAtLeast(0)
        scrollPixelX = (scrollPixelX.toLong() + dx).coerceIn(0L, maxX.toLong()).toInt()
        scrollPixelY = (scrollPixelY.toLong() + dy).coerceIn(0L, maxY.toLong()).toInt()
    }

    /** BackToHero / UnlockScroll: releases both axes. */
    fun unlockScroll() {
        scrollLockedX = false
        scrollLockedY = false
    }

    /**
     * Per-axis camera value for the compositor: the absolute locked
     * origin on a locked axis, the shake offset on a following axis.
     * Shake applies on both.
     */
    fun cameraOffset(): Pair<Int, Int> {
        val (shakeX, shakeY) = mapShake.pixels(project.tileSize)
        return (if (scrollLockedX) scrollPixelX + shakeX else shakeX) to
            (if (scrollLockedY) scrollPixelY + shakeY else shakeY)
    }

    fun isScrollLocked(): Boolean = scrollLockedX || scrollLockedY

    fun isScrollLockedX(): Boolean = scrollLockedX

    fun isScrollLockedY(): Boolean = scrollLockedY

    fun drainFiredTriggers(): List<FiredTrigger> {
        val out = mutableListOf<FiredTrigger>()
        while (firedTriggers.poll()?.let(out::add) == true) { /* drain */ }
        return out
    }

    // ---- Event pages ----------------------------------------------------

    internal fun activePage(event: MapFile.MapEvent): MapFile.Page? =
        event.pages.lastOrNull { page -> pageConditionsMet(page, event.eventId) }

    private fun activePageIndex(event: MapFile.MapEvent): Int =
        event.pages.indexOfLast { page -> pageConditionsMet(page, event.eventId) }

    /**
     * Re-evaluates active pages. A page change re-arms autorun, restarts
     * autonomous movement and re-applies page appearance options; the
     * event keeps its current position.
     */
    private fun refreshEventPages(initial: Boolean = false) {
        for (ea in eventActors) {
            val index = activePageIndex(ea.event)
            if (!initial && index == ea.pageIndex) continue
            ea.pageIndex = index
            ea.page = ea.event.pages.getOrNull(index)
            // The first autonomous step waits the same frequency pause.
            ea.cooldown = ea.page?.let { pauseFrames(it.route.moveFrequency) } ?: 0
            ea.customRouteDone = false
            if (ea.actor.route?.commandRoute != true) ea.actor.route = null
            ea.actor.moving = false
            val page = ea.page
            if (page != null) {
                val options = page.route.behaviorOptionsRaw
                ea.actor.idleAnimation = options and BEHAVIOR_IDLE_ANIMATION != 0
                ea.actor.moveAnimation = options and BEHAVIOR_MOVE_ANIMATION != 0
                ea.actor.fixedDirection = options and BEHAVIOR_FIXED_DIRECTION != 0
                ea.actor.slipThrough = options and BEHAVIOR_SLIP_THROUGH != 0
                ea.actor.aboveHero = options and BEHAVIOR_ABOVE_HERO != 0
                ea.actor.squareHitbox = options and BEHAVIOR_SQUARE_HITBOX != 0
                ea.actor.halfTileMovement = options and BEHAVIOR_HALF_STEP != 0
                ea.actor.graphicEntry = null
                ea.actor.graphicFile = null
                ea.actor.patternColumn = null
                ea.actor.basePatternColumn = page.graphicCol
                ea.actor.moveSpeedSetting = page.route.moveSpeed.coerceIn(0, 6)
                ea.actor.moveFrequency = page.route.moveFrequency
                ea.actor.animationFrequency = page.route.animationFrequency
                ea.actor.opacity = page.graphicOpacity.coerceIn(0, 255)
                // The page byte is the initial facing in numpad notation.
                ea.actor.facing = (Direction.fromNumpad(page.graphicRow) ?: Direction.DOWN)
                    .resolveStepFacing(Direction.DOWN, project.charaDirections == 8)
            }
            // Autorun re-arms when its page deactivates or changes.
            if (completedAutoruns[ea.event.eventId] != index) {
                completedAutoruns.remove(ea.event.eventId)
            }
        }
    }

    internal fun pageConditionsMet(page: MapFile.Page, eventId: Int = -1): Boolean {
        for (i in page.triggerSwitchesRaw.indices) {
            val sw = page.triggerSwitchesRaw[i]
            if ((sw and 0x0F) == 0) continue
            val rawVar = page.triggerVariables.getOrNull(i) ?: continue
            val expected = page.triggerValues.getOrNull(i) ?: 0
            val key = decodePageVarRef(rawVar)
            val actual = if (eventId >= 0 && key in -1_000_099..-1_000_000) {
                eventSelfReader?.invoke(eventId, key) ?: readVariable(key)
            } else {
                readVariable(key)
            }
            val ok = when ((sw ushr 4) and 0x0F) {
                0 -> actual > expected
                1 -> actual >= expected
                2 -> actual == expected
                3 -> actual <= expected
                4 -> actual < expected
                5 -> actual != expected
                6 -> (actual and expected) != 0
                else -> false
            }
            if (!ok) return false
        }
        return true
    }

    private fun decodePageVarRef(raw: Int): Int = when (raw) {
        // Same banks the interpreter writes, so page conditions see the
        // values scripts actually set (CSelf and 9M system vars included).
        in 2_000_000..2_999_999 -> raw - 2_000_000
        in 8_000_000..8_999_999 -> -(raw - 8_000_000) - 1
        in 9_000_000..9_000_999 -> -2_000_000 - (raw - 9_000_000)
        in 1_600_000..1_699_999 -> -1_000_000 - (raw - 1_600_000)
        else -> raw
    }

    // ---- Autonomous movement ---------------------------------------------

    private fun tickAutonomous(ea: EventActor) {
        val page = ea.page ?: return
        val route = page.route
        if (route.moveRouteMode == 0) return
        if (ea.cooldown > 0) {
            ea.cooldown--
            return
        }
        when (route.moveRouteMode) {
            1 -> { // Custom route authored on the page.
                if (ea.customRouteDone || route.steps.isEmpty()) return
                ea.actor.route = RoutePlayback(
                    steps = route.steps,
                    skipImpossible = route.routeOptionsRaw and ROUTE_SKIP_IMPOSSIBLE != 0,
                    repeat = route.routeOptionsRaw and ROUTE_REPEAT != 0,
                    commandRoute = false,
                    pauseAfterStepFrames = pauseFrames(route.moveFrequency),
                    moveSpeed = routeSpeed(route.moveSpeed),
                    halfTileMovement = ea.actor.halfTileMovement,
                )
            }
            2 -> startAutonomousStep(ea, randomDirection())
            3 -> { // Toward hero; far away it wanders (editor manual).
                val ts = project.tileSize.toDouble()
                val dxTiles = floor(hero.pixelX / ts).toInt() - floor(ea.actor.pixelX / ts).toInt()
                val dyTiles = floor(hero.pixelY / ts).toInt() - floor(ea.actor.pixelY / ts).toInt()
                if (maxOf(abs(dxTiles), abs(dyTiles)) > 8 || (dxTiles == 0 && dyTiles == 0)) {
                    startAutonomousStep(ea, randomDirection())
                } else {
                    startAutonomousStep(ea, towardDelta(dxTiles, dyTiles) ?: randomDirection())
                }
            }
        }
    }

    private fun startAutonomousStep(ea: EventActor, direction: Direction) {
        val route = ea.page!!.route
        ea.actor.route = RoutePlayback(
            steps = listOf(MoveRoute.Step(stepTypeOf(direction), IntArray(0), IntArray(0))),
            skipImpossible = true,
            repeat = false,
            commandRoute = false,
            pauseAfterStepFrames = 0,
            moveSpeed = routeSpeed(route.moveSpeed),
            halfTileMovement = ea.actor.halfTileMovement,
        )
    }

    private fun randomDirection(): Direction {
        val pool = if (project.moveDirections == 8) {
            Direction.entries
        } else {
            Direction.entries.take(4)
        }
        return pool[random.nextInt(pool.size)]
    }

    /** Step direction toward a tile delta; diagonal in 8-direction games. */
    private fun towardDelta(dx: Int, dy: Int): Direction? {
        if (dx == 0 && dy == 0) return null
        if (project.moveDirections == 8 && dx != 0 && dy != 0) {
            return Direction.fromDelta(dx.coerceIn(-1, 1), dy.coerceIn(-1, 1))
        }
        return if (abs(dx) >= abs(dy) && dx != 0) {
            if (dx > 0) Direction.RIGHT else Direction.LEFT
        } else {
            if (dy > 0) Direction.DOWN else Direction.UP
        }
    }

    private fun stepTypeOf(direction: Direction): Int = when (direction) {
        Direction.DOWN -> 0
        Direction.LEFT -> 1
        Direction.RIGHT -> 2
        Direction.UP -> 3
        Direction.DOWN_LEFT -> 4
        Direction.DOWN_RIGHT -> 5
        Direction.UP_LEFT -> 6
        Direction.UP_RIGHT -> 7
    }

    // ---- Move routes ------------------------------------------------------

    /**
     * Advances an in-progress tile step by one frame. A step that starts
     * this frame also moves this frame, so consecutive steps have no
     * idle frame between them at the tile boundary.
     */
    private fun advanceMovement(actor: Actor, route: RoutePlayback, isHero: Boolean) {
        val diagonal = route.dirX != 0 && route.dirY != 0
        val perAxis = route.moveSpeed * if (diagonal) 0.7071 else 1.0
        val distance = minOf(perAxis, route.remainingPx)
        val beforeX = actor.pixelX
        val beforeY = actor.pixelY
        val moved = tryMove(actor, isHero, route.dirX, route.dirY, distance)
        if (moved <= 0.001) {
            route.blockedFrames++
            val giveUpAfter = when {
                route.skipImpossible -> 2
                route.commandRoute -> project.fps.coerceAtLeast(1) * 3
                else -> project.fps.coerceAtLeast(1) * 10
            }
            if (route.blockedFrames > giveUpAfter) {
                route.blockedFrames = 0
                route.remainingPx = 0.0
                route.path.clear()
                route.pathGoal = null
                route.index++
                finishStep(actor, route)
            }
        } else {
            route.blockedFrames = 0
            actor.moving = true
            route.remainingPx -= maxOf(abs(actor.pixelX - beforeX), abs(actor.pixelY - beforeY))
            if (route.remainingPx <= 0.001) {
                route.remainingPx = 0.0
                route.index++
                finishStep(actor, route)
            }
        }
    }

    private fun tickActorRoute(actor: Actor, isHero: Boolean) {
        actor.moving = false
        val route = actor.route ?: return
        if (route.waitFrames > 0) {
            route.waitFrames--
            return
        }
        route.jump?.let { jump ->
            jump.frame++
            val t = (jump.frame.toDouble() / jump.frames.coerceAtLeast(1))
                .coerceAtMost(1.0)
            actor.pixelX = jump.fromX + (jump.toX - jump.fromX) * t
            actor.pixelY = jump.fromY + (jump.toY - jump.fromY) * t
            actor.heightPx = 4.0 * jump.peakPx * t * (1.0 - t)
            actor.moving = true
            if (jump.frame >= jump.frames) {
                actor.pixelX = jump.toX
                actor.pixelY = jump.toY
                actor.heightPx = 0.0
                route.jump = null
                route.index++
                finishStep(actor, route)
                // A jump is not a path followers can walk; they gather
                // on the hero.
                if (actor === hero) resetFollowerTrail()
            }
            return
        }
        if (route.remainingPx > 0.0) {
            advanceMovement(actor, route, isHero)
            return
        }
        // Consume instant steps until a tile step starts or the route ends.
        var guard = 0
        while ((route.index < route.steps.size || route.path.isNotEmpty()) && guard++ < 256) {
            if (route.path.isNotEmpty()) {
                val goal = route.pathGoal
                if (goal != null && atPathGoal(actor, goal.first, goal.second, exact = true)) {
                    route.path.clear()
                    route.pathGoal = null
                    continue
                }
                val (dx, dy) = route.path.removeFirst()
                if (route.path.isEmpty()) route.pathGoal = null
                startTileStep(actor, route, dx, dy)
                if (route.remainingPx > 0.0) {
                    advanceMovement(actor, route, isHero)
                    return
                }
                continue
            }
            val step = route.steps[route.index]
            fun rawArg(index: Int): Int = step.argsU4.getOrNull(index) ?: 0
            fun arg(index: Int = 0): Int = resolveRouteValue(rawArg(index))
            when (step.type) {
                0 -> startTileStep(actor, route, 0, 1)
                1 -> startTileStep(actor, route, -1, 0)
                2 -> startTileStep(actor, route, 1, 0)
                3 -> startTileStep(actor, route, 0, -1)
                4 -> startTileStep(actor, route, -1, 1)
                5 -> startTileStep(actor, route, 1, 1)
                6 -> startTileStep(actor, route, -1, -1)
                7 -> startTileStep(actor, route, 1, -1)
                8 -> { turn(actor, Direction.DOWN); route.index++ }
                9 -> { turn(actor, Direction.LEFT); route.index++ }
                10 -> { turn(actor, Direction.RIGHT); route.index++ }
                11 -> { turn(actor, Direction.UP); route.index++ }
                12 -> { turn(actor, Direction.DOWN_LEFT); route.index++ }
                13 -> { turn(actor, Direction.DOWN_RIGHT); route.index++ }
                14 -> { turn(actor, Direction.UP_LEFT); route.index++ }
                15 -> { turn(actor, Direction.UP_RIGHT); route.index++ }
                16 -> startTileStep(actor, route, randomDirection())
                17 -> {
                    val direction = towardHero(actor, flee = false, stopAtTarget = true)
                    if (direction == null) route.index++
                    else startTileStep(actor, route, direction)
                }
                18 -> startTileStep(actor, route, towardHero(actor, flee = true) ?: actor.facing)
                19 -> startTileStep(actor, route, actor.facing)
                20 -> {
                    // Backward keeps the current facing.
                    val facing = actor.facing
                    startTileStep(actor, route, facing.opposite)
                    actor.facing = facing
                }
                21 -> {
                    if (!startJump(actor, route, arg(0), arg(1))) route.index++
                }
                22 -> { turn(actor, actor.facing.rotateRight()); route.index++ }
                23 -> { turn(actor, actor.facing.rotateLeft()); route.index++ }
                24 -> {
                    // Random turn: 90 degrees either way.
                    val direction = if (random.nextBoolean()) {
                        actor.facing.rotateRight()
                    } else {
                        actor.facing.rotateLeft()
                    }
                    turn(actor, direction)
                    route.index++
                }
                25 -> { turn(actor, randomDirection()); route.index++ }
                54 -> {
                    val direction = towardPosition(actor, arg(0), arg(1))
                    if (direction == null) route.index++
                    else startTileStep(actor, route, direction)
                }
                26 -> { turn(actor, towardHero(actor, flee = false) ?: actor.facing); route.index++ }
                27 -> { turn(actor, towardHero(actor, flee = true) ?: actor.facing); route.index++ }
                28 -> {
                    if (step.argsU4.size >= 2) {
                        routeVariableWriter(rawArg(0), arg(1))
                    }
                    route.index++
                }
                29 -> {
                    actor.moveSpeedSetting = arg().coerceIn(0, 6)
                    route.moveSpeed = routeSpeed(actor.moveSpeedSetting, route.heroSpeedTable)
                    route.index++
                }
                30 -> {
                    actor.moveFrequency = arg().coerceIn(0, 6)
                    // Frequency gates autonomous movement only; a forced
                    // command route runs whatever it is set to.
                    if (!route.commandRoute) {
                        route.pauseAfterStepFrames = pauseFrames(actor.moveFrequency)
                    }
                    route.index++
                }
                31 -> {
                    actor.animationFrequency = arg().coerceIn(0, 16)
                    route.index++
                }
                32 -> { actor.idleAnimation = true; route.index++ }
                33 -> { actor.idleAnimation = false; route.index++ }
                34 -> { actor.moveAnimation = true; route.index++ }
                35 -> { actor.moveAnimation = false; route.index++ }
                36 -> { actor.fixedDirection = true; route.index++ }
                37 -> { actor.fixedDirection = false; route.index++ }
                38 -> { actor.slipThrough = true; route.index++ }
                39 -> { actor.slipThrough = false; route.index++ }
                40 -> { actor.aboveHero = true; route.index++ }
                41 -> { actor.aboveHero = false; route.index++ }
                42 -> { actor.squareHitbox = true; route.index++ }
                43 -> { actor.squareHitbox = false; route.index++ }
                44 -> {
                    val entry = arg()
                    actor.graphicEntry = entry
                    actor.graphicFile = if (entry < 0) {
                        null
                    } else {
                        routeGraphicResolver(entry)
                    }
                    route.index++
                }
                45 -> { actor.opacity = arg().coerceIn(0, 255); route.index++ }
                46 -> {
                    val entry = arg()
                    if (entry >= 0) routeSoundPlayer(entry)
                    route.index++
                }
                47 -> {
                    route.waitFrames = arg().coerceIn(0, 3600)
                    route.index++
                    return
                }
                48 -> {
                    actor.halfTileMovement = true
                    route.halfTileMovement = true
                    route.index++
                }
                49 -> {
                    actor.halfTileMovement = false
                    route.halfTileMovement = false
                    route.index++
                }
                // Patterns 1..5 select sheet columns 0..4 directly.
                50, 51, 52, 56, 57 -> {
                    val column = when (step.type) {
                        50 -> 0
                        51 -> 1
                        52 -> 2
                        56 -> 3
                        else -> 4
                    }
                    val patterns = project.charaPatterns.coerceIn(3, 5)
                    actor.patternColumn = column.coerceAtMost(patterns - 1)
                    route.index++
                }
                53 -> {
                    val direction = towardEvent(actor, arg())
                    if (direction == null) route.index++
                    else startTileStep(actor, route, direction)
                }
                55 -> {
                    if (step.argsU4.size >= 2) {
                        addRouteVariable(actor, rawArg(0), arg(1))
                    }
                    route.index++
                }
                58 -> { actor.heightOffsetPx = arg().toDouble(); route.index++ }
                // Auto-move pathfinding to a tile: 59 short, 60 short
                // avoiding characters, 61 deep avoiding characters;
                // 159-161 plan the same way but walk one step only.
                // The sample game's "Auto Move [Smart]" route is 60.
                59, 60, 61, 159, 160, 161 -> {
                    val goalX = arg(0)
                    val goalY = arg(1)
                    val plan = findPath(
                        actor, goalX, goalY,
                        avoidCharacters = step.type in listOf(60, 61, 160, 161),
                        deep = step.type == 61 || step.type == 161,
                    )
                    val walk = if (step.type >= 159) plan.take(1) else plan
                    if (walk.isEmpty()) {
                        route.index++
                    } else {
                        route.path.addAll(walk)
                        route.pathGoal = goalX to goalY
                    }
                }
                // Jump to a tile: arc height and length grow with the
                // half-tile distance, less the speed stage.
                62 -> {
                    if (!startAbsoluteJump(actor, route, arg(0), arg(1))) {
                        route.index++
                    }
                }
                else -> {
                    if (reportedUnknownRouteSteps.add(step.type)) {
                        routeUnknownStepHandler(step.type, step.argsU4.toList())
                    }
                    route.index++
                }
            }
            if (route.jump != null) return
            if (route.remainingPx > 0.0) {
                advanceMovement(actor, route, isHero)
                return
            }
        }
        if (route.index >= route.steps.size && route.path.isEmpty()) {
            if (route.repeat && route.steps.isNotEmpty()) {
                route.index = 0
            } else {
                actor.route = null
            }
        }
    }

    private fun finishStep(actor: Actor, route: RoutePlayback) {
        if (route.index >= route.steps.size && route.path.isEmpty()) {
            if (route.repeat && route.steps.isNotEmpty()) {
                route.index = 0
            } else {
                actor.route = null
                return
            }
        }
        if (route.pauseAfterStepFrames > 0) route.waitFrames = route.pauseAfterStepFrames
    }

    private fun turn(actor: Actor, direction: Direction) {
        if (!actor.fixedDirection) {
            actor.facing = direction.resolveStepFacing(actor.facing, project.charaDirections == 8)
        }
    }

    private fun resolveRouteValue(raw: Int): Int =
        if (raw >= 1_000_000) routeVariableReader(raw) else raw


    /** Step 55: destination += value, wrapping. */
    private fun addRouteVariable(actor: Actor, rawDestination: Int, value: Int) {
        // Actor-property destinations (9100000+10*event+field,
        // 9180000+10*member+field, 9190000+field): field 4 is the
        // character height, so the add lands on its height offset.
        val prop = when (rawDestination) {
            in 9_100_000..9_179_999 -> {
                val rest = rawDestination - 9_100_000
                (rest / 10) to (rest % 10)
            }
            in 9_180_000..9_189_999 -> {
                val rest = rawDestination - 9_180_000
                (-2 - rest / 10) to (rest % 10)
            }
            in 9_190_000..9_199_999 ->
                (currentEventId ?: -1) to (rawDestination - 9_190_000)
            else -> null
        }
        if (prop != null) {
            if (prop.second == 4) {
                effectActor(prop.first)?.let { it.heightOffsetPx += value }
            }
            return
        }
        // Sys34 is the moving character's Y offset.
        if (rawDestination == 9_000_034) {
            actor.heightOffsetPx += value
        }
        routeVariableWriter(
            rawDestination,
            routeVariableReader(rawDestination) + value,
        )
    }

    private fun atPathGoal(
        actor: Actor,
        goalX: Int,
        goalY: Int,
        exact: Boolean = false,
    ): Boolean {
        val half = project.tileSize.coerceAtLeast(1) / 2.0
        val halfX = kotlin.math.round(actor.pixelX / half).toInt()
        val halfY = kotlin.math.round(actor.pixelY / half).toInt()
        // Planning treats within half a tile as arrived; consuming a
        // plan must not stop half a tile short of the goal tile.
        val tolerance = if (exact) 0 else 1
        return abs(halfX - goalX * 2) <= tolerance &&
            abs(halfY - goalY * 2) <= tolerance
    }

    /**
     * Breadth-first auto-move plan to a tile. Avoiding characters
     * treats occupied tiles as walls (the goal stays enterable);
     * the short form gives up after a bounded search.
     */
    private fun findPath(
        actor: Actor,
        goalX: Int,
        goalY: Int,
        avoidCharacters: Boolean,
        deep: Boolean,
    ): List<Pair<Int, Int>> {
        if (atPathGoal(actor, goalX, goalY)) return emptyList()
        if (goalX !in 0 until map.width || goalY !in 0 until map.height) {
            return emptyList()
        }
        val ts = project.tileSize.toDouble()
        val start = floor(actor.pixelX / ts).toInt() to floor(actor.pixelY / ts).toInt()
        val dirs = mutableListOf(0 to 1, -1 to 0, 1 to 0, 0 to -1)
        if (project.moveDirections == 8) {
            dirs += listOf(-1 to 1, 1 to 1, -1 to -1, 1 to -1)
        }
        dirs.sortByDescending { (dx, dy) ->
            (goalX - start.first).coerceIn(-1, 1) * dx +
                (goalY - start.second).coerceIn(-1, 1) * dy
        }
        val budget = if (deep) map.width * map.height else 512
        val cameFrom = HashMap<Pair<Int, Int>, Pair<Pair<Int, Int>, Pair<Int, Int>>>()
        val visited = HashSet<Pair<Int, Int>>()
        val queue = ArrayDeque<Pair<Int, Int>>()
        visited += start
        queue.addLast(start)
        var expansions = 0
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current == (goalX to goalY)) break
            if (++expansions > budget) return emptyList()
            for ((dx, dy) in dirs) {
                val next = (current.first + dx) to (current.second + dy)
                if (next.first !in 0 until map.width ||
                    next.second !in 0 until map.height ||
                    next in visited
                ) continue
                if (!actor.slipThrough) {
                    val terrainOk = if (dx != 0 && dy != 0) {
                        walkable(next.first, next.second, if (dx > 0) Direction.RIGHT else Direction.LEFT) &&
                            walkable(next.first, next.second, if (dy > 0) Direction.DOWN else Direction.UP) &&
                            walkable(next.first, current.second, if (dx > 0) Direction.RIGHT else Direction.LEFT) &&
                            walkable(current.first, next.second, if (dy > 0) Direction.DOWN else Direction.UP)
                    } else {
                        walkable(
                            next.first, next.second,
                            Direction.fromDelta(dx, dy) ?: Direction.DOWN,
                        )
                    }
                    if (!terrainOk) continue
                    if (avoidCharacters && next != (goalX to goalY) &&
                        occupied(next.first, next.second, self = actor)
                    ) continue
                }
                visited += next
                cameFrom[next] = current to (dx to dy)
                queue.addLast(next)
            }
        }
        if ((goalX to goalY) !in cameFrom) return emptyList()
        val plan = mutableListOf<Pair<Int, Int>>()
        var current = goalX to goalY
        while (current != start) {
            val (previous, dir) = cameFrom.getValue(current)
            plan += dir
            current = previous
        }
        return plan.reversed()
    }

    private fun startAbsoluteJump(
        actor: Actor,
        route: RoutePlayback,
        destX: Int,
        destY: Int,
    ): Boolean {
        val ts = project.tileSize.coerceAtLeast(1).toDouble()
        val tileX = floor(actor.pixelX / ts).toInt()
        val tileY = floor(actor.pixelY / ts).toInt()
        if (destX !in 0 until map.width || destY !in 0 until map.height) return false
        if (destX == tileX && destY == tileY) return false
        val dx = (destX - tileX) * 2.0
        val dy = (destY - tileY) * 2.0
        val peak = ((floor(kotlin.math.hypot(dx, dy)).toInt() -
            actor.moveSpeedSetting + 15) / 2).coerceAtLeast(1)
        route.jump = JumpState(
            fromX = actor.pixelX,
            fromY = actor.pixelY,
            toX = destX * ts,
            toY = destY * ts,
            frames = peak * 2,
            peakPx = peak.toDouble(),
        )
        actor.moving = true
        return true
    }

    private fun warpActor(actor: Actor, tileX: Int, tileY: Int) {
        val ts = project.tileSize.toDouble()
        actor.pixelX = tileX.coerceIn(0, (map.width - 1).coerceAtLeast(0)) * ts
        actor.pixelY = tileY.coerceIn(0, (map.height - 1).coerceAtLeast(0)) * ts
        actor.moving = false
        if (actor === hero) resetFollowerTrail()
    }

    private fun startTileStep(actor: Actor, route: RoutePlayback, direction: Direction) =
        startTileStep(actor, route, direction.dx, direction.dy)

    private fun startTileStep(actor: Actor, route: RoutePlayback, dirX: Int, dirY: Int) {
        if (dirX == 0 && dirY == 0) {
            route.index++
            return
        }
        if (!actor.fixedDirection) {
            Direction.fromDelta(dirX, dirY)?.let { direction ->
                actor.facing =
                    direction.resolveStepFacing(actor.facing, project.charaDirections == 8)
            }
        }
        route.dirX = dirX
        route.dirY = dirY
        route.blockedFrames = 0
        route.remainingPx = project.tileSize * if (route.halfTileMovement) 0.5 else 1.0
    }

    private fun towardHero(
        actor: Actor,
        flee: Boolean,
        stopAtTarget: Boolean = false,
    ): Direction? {
        val ts = project.tileSize.toDouble()
        val dx = floor(hero.pixelX / ts).toInt() - floor(actor.pixelX / ts).toInt()
        val dy = floor(hero.pixelY / ts).toInt() - floor(actor.pixelY / ts).toInt()
        if (stopAtTarget && dx == 0 && dy == 0) return null
        val toward = towardDelta(dx, dy) ?: actor.facing
        return if (flee) toward.opposite else toward
    }

    private fun towardEvent(actor: Actor, eventId: Int): Direction? {
        val target = eventActors.firstOrNull {
            it.event.eventId == eventId && !it.departed
        }?.actor
            ?: return null
        val ts = project.tileSize.toDouble()
        val dx = floor(target.pixelX / ts).toInt() - floor(actor.pixelX / ts).toInt()
        val dy = floor(target.pixelY / ts).toInt() - floor(actor.pixelY / ts).toInt()
        return towardDelta(dx, dy)
    }

    private fun towardPosition(actor: Actor, tileX: Int, tileY: Int): Direction? {
        val ts = project.tileSize.toDouble()
        val dx = tileX - floor(actor.pixelX / ts).toInt()
        val dy = tileY - floor(actor.pixelY / ts).toInt()
        return towardDelta(dx, dy)
    }

    /**
     * Starts a jump arc toward the tile [dx]/[dy] away: the actor lerps
     * across over a distance-scaled frame count while [Actor.heightPx]
     * follows a parabola, so the sprite rises and lands instead of
     * teleporting. False when the destination is off-map or the same tile.
     */
    private fun startJump(actor: Actor, route: RoutePlayback, dx: Int, dy: Int): Boolean {
        val ts = project.tileSize.toDouble()
        val tileX = floor(actor.pixelX / ts).toInt()
        val tileY = floor(actor.pixelY / ts).toInt()
        val destX = tileX + dx
        val destY = tileY + dy
        if (destX !in 0 until map.width || destY !in 0 until map.height) return false
        if (destX == tileX && destY == tileY) return false
        val tile = project.tileSize.coerceAtLeast(1).toDouble()
        val distTiles = kotlin.math.hypot(
            (destX - tileX).toDouble(), (destY - tileY).toDouble(),
        )
        val frames = kotlin.math.round(
            distTiles * 18.0 * project.fps.coerceAtLeast(1) / 60.0,
        ).toInt().coerceIn(12, 90)
        route.jump = JumpState(
            fromX = actor.pixelX,
            fromY = actor.pixelY,
            toX = destX * tile,
            toY = destY * tile,
            frames = frames,
            peakPx = minOf(tile * (0.5 + 0.25 * distTiles), tile * 1.5),
        )
        actor.moving = true
        return true
    }

    /**
     * Held keys as one step direction. 8-direction games combine both
     * axes; 4-direction games keep the vertical key when both are held.
     */
    private fun inputDirection(directions: Set<Direction>): Direction {
        val dx = when {
            Direction.LEFT in directions -> -1
            Direction.RIGHT in directions -> 1
            else -> 0
        }
        val dy = when {
            Direction.UP in directions -> -1
            Direction.DOWN in directions -> 1
            else -> 0
        }
        if (project.moveDirections != 8 && dx != 0 && dy != 0) {
            return if (dy > 0) Direction.DOWN else Direction.UP
        }
        return Direction.fromDelta(dx, dy) ?: hero.facing
    }

    // ---- Movement and collision -------------------------------------------

    /**
     * Attempts to move [actor] by [distance] px per axis. Returns the
     * per-axis distance actually moved (0 when blocked).
     */
    private fun tryMove(actor: Actor, isHero: Boolean, dirX: Int, dirY: Int, distance: Double): Double {
        if (distance <= 0.0 || (dirX == 0 && dirY == 0)) return 0.0
        val ts = project.tileSize.toDouble()
        val targetX = actor.pixelX + dirX * distance
        val targetY = actor.pixelY + dirY * distance
        val destTileX = when {
            dirX > 0 -> floor((targetX + ts - 0.01) / ts).toInt()
            dirX < 0 -> floor(targetX / ts).toInt()
            else -> floor(actor.pixelX / ts).toInt()
        }
        val destTileY = when {
            dirY > 0 -> floor((targetY + ts - 0.01) / ts).toInt()
            dirY < 0 -> floor(targetY / ts).toInt()
            else -> floor(actor.pixelY / ts).toInt()
        }
        val currentTileX = floor(actor.pixelX / ts).toInt()
        val currentTileY = floor(actor.pixelY / ts).toInt()
        val slip = actor.slipThrough || (isHero && noClip)
        if (!slip && (destTileX != currentTileX || destTileY != currentTileY)) {
            val terrainOk = when {
                dirX != 0 && dirY != 0 ->
                    walkable(destTileX, destTileY, if (dirX > 0) Direction.RIGHT else Direction.LEFT) &&
                        walkable(destTileX, destTileY, if (dirY > 0) Direction.DOWN else Direction.UP) &&
                        walkable(destTileX, currentTileY, if (dirX > 0) Direction.RIGHT else Direction.LEFT) &&
                        walkable(currentTileX, destTileY, if (dirY > 0) Direction.DOWN else Direction.UP)
                dirX != 0 -> walkable(destTileX, destTileY, if (dirX > 0) Direction.RIGHT else Direction.LEFT)
                else -> walkable(destTileX, destTileY, if (dirY > 0) Direction.DOWN else Direction.UP)
            }
            if (!terrainOk || occupied(destTileX, destTileY, self = actor) ||
                squareOccupied(actor, targetX, targetY, dirX, dirY)
            ) {
                if (isHero) onHeroRefused(destTileX, destTileY)
                return 0.0
            }
        }
        actor.pixelX = targetX.coerceIn(0.0, ((map.width - 1) * ts).coerceAtLeast(0.0))
        actor.pixelY = targetY.coerceIn(0.0, ((map.height - 1) * ts).coerceAtLeast(0.0))
        actor.moving = true
        actor.walkFrames += actor.animationFrequency
        if (isHero) {
            lastRefusedTouch = null
        }
        return distance
    }

    /** Solid events (visible graphic, not slip-through/above-hero) block tiles. */
    private fun occupied(tileX: Int, tileY: Int, self: Actor): Boolean {
        val ts = project.tileSize.toDouble()
        if (self !== hero &&
            floor(hero.pixelX / ts).toInt() == tileX &&
            floor(hero.pixelY / ts).toInt() == tileY
        ) return true
        return eventActors.any { ea ->
            ea.actor !== self && !ea.departed && ea.page != null && isSolid(ea) &&
                floor(ea.actor.pixelX / ts).toInt() == tileX &&
                floor(ea.actor.pixelY / ts).toInt() == tileY
        }
    }

    /**
     * 1x1 hitboxes reach one half-tile above the feet: a square actor
     * blocks the half-row just above its feet, and a square mover also
     * tests its own upper half-row. Half coordinates keep this exact
     * for half-tile steps, where the effect is visible.
     */
    private fun squareOccupied(
        self: Actor,
        targetX: Double,
        targetY: Double,
        dirX: Int,
        dirY: Int,
    ): Boolean {
        val half = project.tileSize / 2.0
        val destHalfX = floor(
            (targetX + if (dirX > 0) project.tileSize - 0.01 else 0.0) / half,
        ).toInt()
        val destHalfY = floor(
            (targetY + if (dirY > 0) project.tileSize - 0.01 else 0.0) / half,
        ).toInt()
        fun blockedAt(halfY: Int): Boolean {
            fun covers(actor: Actor): Boolean {
                if (!actor.squareHitbox) return false
                val feetHalfX = floor(actor.pixelX / half).toInt()
                val feetHalfY = floor(actor.pixelY / half).toInt() + 1
                return abs(feetHalfX - destHalfX) <= 1 && feetHalfY == halfY + 1
            }
            if (self !== hero && covers(hero)) return true
            return eventActors.any { ea ->
                ea.actor !== self && !ea.departed && ea.page != null && isSolid(ea) &&
                    covers(ea.actor)
            }
        }
        if (blockedAt(destHalfY)) return true
        return self.squareHitbox && blockedAt(destHalfY - 1)
    }

    private fun isSolid(ea: EventActor): Boolean {
        val page = ea.page ?: return false
        if (ea.departed || ea.actor.slipThrough || ea.actor.aboveHero ||
            ea.actor.opacity <= 0
        ) return false
        val graphic = ea.actor.graphicFile
        return if (graphic != null) graphic.isNotBlank()
        else page.graphicFile.isNotBlank() || page.graphicChipId > 0
    }

    private fun onHeroRefused(destTileX: Int, destTileY: Int) {
        // Player-touch fires on the attempt to enter (doors on blocked
        // cells), once per held attempt. Event-touch repeats while the
        // hero keeps pressing into the event.
        val key = destTileX to destTileY
        if (lastRefusedTouch != key) {
            lastRefusedTouch = key
            fireTriggerAt(destTileX, destTileY, Trigger.PLAYER_TOUCH)
        }
        fireTriggerAt(destTileX, destTileY, Trigger.EVENT_TOUCH)
    }

    /**
     * Passability entry deciding a cell (with its effective raw chip, after
     * 242 overwrites), top layer first; null = no entry.
     */
    private fun entryAt(tileX: Int, tileY: Int): Pair<TileSetData.Passability, Int>? {
        val entries = passability ?: return null
        for (layerIndex in map.layers.indices.reversed()) {
            val raw = chipState.chipAt(
                layerIndex, tileX, tileY,
                map.layers[layerIndex][tileY * map.width + tileX],
            )
            // Empty upper cell: chip 0 or autotile pattern 0000. Slot 1
            // pattern 4444 (104444) is a real passable overlay.
            if ((layerIndex > 0 && raw == 0) || raw in 100000 until 200000) continue
            val entry = if (raw >= 100000) {
                entries.getOrNull(raw / 100000 - 1)
            } else {
                entries.getOrNull(autotileCellCount + raw)
            } ?: continue
            if (entry.downArrow && layerIndex > 0) continue // defer to lower layer
            return entry to raw
        }
        return null
    }

    internal fun walkable(
        tileX: Int,
        tileY: Int,
        direction: Direction,
        forQuery: Boolean = false,
    ): Boolean {
        if (tileX < 0 || tileY < 0 || tileX >= map.width || tileY >= map.height) return false
        // The cheat must not change what scripts read as passable.
        if (noClip && !forQuery) return true
        val (entry, raw) = entryAt(tileX, tileY) ?: return true
        if (entry.counterEnabled) return false
        // 240 settings replace the entry's direction bits wholesale. Chip
        // numbers 0..15 name autotile slots; 16+ name base chips directly.
        val chipNumber = if (raw >= 100000) raw / 100000 - 1 else raw
        chipState.chipSettings[chipNumber]?.let { bits ->
            return !when (direction) {
                Direction.DOWN -> bits and 0x01 != 0
                Direction.LEFT -> bits and 0x02 != 0
                Direction.RIGHT -> bits and 0x04 != 0
                Direction.UP -> bits and 0x08 != 0
                // Diagonal entry is blocked when either component side is.
                Direction.DOWN_LEFT -> bits and 0x03 != 0
                Direction.DOWN_RIGHT -> bits and 0x05 != 0
                Direction.UP_LEFT -> bits and 0x0A != 0
                Direction.UP_RIGHT -> bits and 0x0C != 0
            }
        }
        if (entry.quarterTile) {
            // Entry-side quarters must both be passable.
            return when (direction) {
                Direction.RIGHT -> entry.topLeftPassable && entry.bottomLeftPassable
                Direction.LEFT -> entry.topRightPassable && entry.bottomRightPassable
                Direction.DOWN -> entry.topLeftPassable && entry.topRightPassable
                Direction.UP -> entry.bottomLeftPassable && entry.bottomRightPassable
                Direction.DOWN_LEFT ->
                    entry.topLeftPassable && entry.topRightPassable && entry.bottomRightPassable
                Direction.DOWN_RIGHT ->
                    entry.topLeftPassable && entry.topRightPassable && entry.bottomLeftPassable
                Direction.UP_LEFT ->
                    entry.bottomLeftPassable && entry.bottomRightPassable && entry.topRightPassable
                Direction.UP_RIGHT ->
                    entry.bottomLeftPassable && entry.bottomRightPassable && entry.topLeftPassable
            }
        }
        return !when (direction) {
            Direction.UP -> entry.upwardsNotPassable
            Direction.DOWN -> entry.downwardsNotPassable
            Direction.LEFT -> entry.leftwardsNotPassable
            Direction.RIGHT -> entry.rightwardsNotPassable
            Direction.DOWN_LEFT -> entry.downwardsNotPassable || entry.leftwardsNotPassable
            Direction.DOWN_RIGHT -> entry.downwardsNotPassable || entry.rightwardsNotPassable
            Direction.UP_LEFT -> entry.upwardsNotPassable || entry.leftwardsNotPassable
            Direction.UP_RIGHT -> entry.upwardsNotPassable || entry.rightwardsNotPassable
        }
    }

    internal fun isCounterTile(tileX: Int, tileY: Int): Boolean {
        if (tileX !in 0 until map.width || tileY !in 0 until map.height) return false
        return entryAt(tileX, tileY)?.first?.counterEnabled == true
    }

    internal fun eventAt(tileX: Int, tileY: Int): MapFile.MapEvent? {
        val ts = project.tileSize.toDouble()
        return eventActors.firstOrNull {
            !it.departed &&
                floor(it.actor.pixelX / ts).toInt() == tileX &&
                floor(it.actor.pixelY / ts).toInt() == tileY
        }?.event
    }

    // ---- Triggers ----------------------------------------------------------

    private fun areaContains(ea: EventActor, tileX: Int, tileY: Int): Boolean {
        val page = ea.page ?: return false
        val ts = project.tileSize.toDouble()
        val ex = floor(ea.actor.pixelX / ts).toInt()
        val ey = floor(ea.actor.pixelY / ts).toInt()
        return abs(tileX - ex) <= page.rangeExtensionX.coerceAtLeast(0) &&
            abs(tileY - ey) <= page.rangeExtensionY.coerceAtLeast(0)
    }

    private fun triggerMatches(page: MapFile.Page, trigger: Trigger): Boolean = when (trigger) {
        Trigger.CONFIRM_KEY -> page.triggerCondition == 0
        Trigger.PLAYER_TOUCH -> page.triggerCondition == 3
        Trigger.EVENT_TOUCH -> page.triggerCondition == 4
        else -> false
    }

    /** Fires the first matching event whose trigger area covers the tile. */
    private fun fireTriggerAt(tileX: Int, tileY: Int, trigger: Trigger): Boolean {
        if (tileX !in 0 until map.width || tileY !in 0 until map.height) return false
        val ea = eventActors.firstOrNull { ea ->
            !ea.departed &&
                ea.page?.let { triggerMatches(it, trigger) } == true &&
                areaContains(ea, tileX, tileY)
        } ?: return false
        firedTriggers.add(FiredTrigger(ea.event.eventId, ea.page!!, trigger))
        return true
    }

    private fun checkActionTrigger() {
        if (!confirmPressedThisTick) return
        val pos = position()
        // Standing tile first (menus place options under the hero), then the
        // faced tile, then through a counter chip to the tile beyond it.
        if (fireTriggerAt(pos.tileX, pos.tileY, Trigger.CONFIRM_KEY)) return
        val facedX = pos.tileX + hero.facing.dx
        val facedY = pos.tileY + hero.facing.dy
        if (fireTriggerAt(facedX, facedY, Trigger.CONFIRM_KEY)) return
        if (isCounterTile(facedX, facedY)) {
            fireTriggerAt(facedX + hero.facing.dx, facedY + hero.facing.dy, Trigger.CONFIRM_KEY)
        }
    }

    private fun detectTouchTriggers() {
        val pos = position()
        // Player touch: entry edge into the trigger area only.
        val nowInside = HashSet<Int>()
        for (ea in eventActors) {
            if (ea.departed) continue
            val page = ea.page ?: continue
            if (page.triggerCondition == 3 && areaContains(ea, pos.tileX, pos.tileY)) {
                nowInside.add(ea.event.eventId)
                if (ea.event.eventId !in insidePlayerTouch) {
                    firedTriggers.add(FiredTrigger(ea.event.eventId, page, Trigger.PLAYER_TOUCH))
                }
            }
            // Event touch: overlap, repeating while the overlap holds.
            if (page.triggerCondition == 4 && areaContains(ea, pos.tileX, pos.tileY)) {
                firedTriggers.add(FiredTrigger(ea.event.eventId, page, Trigger.EVENT_TOUCH))
            }
        }
        insidePlayerTouch.clear()
        insidePlayerTouch.addAll(nowInside)
    }

    private fun detectStandingTriggers() {
        var autorunQueued = firedTriggers.any { it.trigger == Trigger.AUTORUN }
        for (ea in eventActors) {
            if (ea.departed) continue
            val page = ea.page ?: continue
            when (page.triggerCondition) {
                1 -> {
                    if (!autorunQueued && completedAutoruns[ea.event.eventId] != ea.pageIndex) {
                        firedTriggers.add(FiredTrigger(ea.event.eventId, page, Trigger.AUTORUN))
                        autorunQueued = true
                    }
                }
                2 -> firedTriggers.add(FiredTrigger(ea.event.eventId, page, Trigger.PARALLEL))
            }
        }
    }

    /** Records that an autorun event has been started by the host. */
    fun markAutorunStarted(eventId: Int) {
        val ea = eventActors.firstOrNull { it.event.eventId == eventId } ?: return
        completedAutoruns[eventId] = ea.pageIndex
    }

    /** Applies a queued transfer result; used by tests and the interpreter. */
    internal fun queueTransfer(mapId: Int, tileX: Int, tileY: Int) {
        pendingTransfer = mapId to (tileX to tileY)
    }

    /** Drops a transfer whose destination map could not be resolved. */
    internal fun clearPendingTransfer() {
        pendingTransfer = null
    }
}
