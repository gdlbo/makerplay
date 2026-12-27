package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.MapFile
import io.github.gdlbo.makerplay.wolfformat.MoveRoute
import io.github.gdlbo.makerplay.wolfformat.TileSetData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the fixed-timestep game state machine (milestone 5). */
class WolfGameEngineTest {

    private fun project(tileSize: Int = 40, speed: Int = 4) = GameDat(
        v3 = true,
        wolfVersionWord = 0x0300,
        title = "T",
        serial = "",
        encryptionKey = "K",
        startingHeroGraphic = "",
        screenWidth = 800,
        screenHeight = 600,
        tileSize = tileSize,
        fps = 60,
        // Custom table keeps the standard stage at 1 px/frame whatever
        // the tile size, so movement tests count pixels directly. A
        // preset speed (other than the 1x default) exercises scaling.
        heroMoveSpeed = if (speed == 4) 9 else speed,
        eventMoveSpeed = 9,
        heroSpeedStages = listOf(2, 2, 2, 2, 4, 4, 4),
        eventSpeedStages = listOf(2, 2, 2, 2, 4, 4, 4),
    )

    private fun passability(vararg notPassable: String): TileSetData.Passability {
        var raw = 0
        if ("up" in notPassable) raw = raw or (1 shl 3)
        if ("right" in notPassable) raw = raw or (1 shl 2)
        if ("left" in notPassable) raw = raw or (1 shl 1)
        if ("down" in notPassable) raw = raw or 1
        return TileSetData.Passability(
            counterEnabled = false, square = false, quarterTile = false, star = false,
            topLeftPassable = false, topRightPassable = false,
            bottomLeftPassable = false, bottomRightPassable = false,
            upwardsNotPassable = "up" in notPassable,
            rightwardsNotPassable = "right" in notPassable,
            leftwardsNotPassable = "left" in notPassable,
            downwardsNotPassable = "down" in notPassable,
            downArrow = false, triangle = false, raw = raw,
        )
    }

    private fun tileset(passabilityByTile: List<TileSetData.Passability>) = TileSetData(
        v3 = true,
        tilesets = listOf(
            TileSetData.Tileset(
                title = "ts", baseTilesetFile = "MapChip/t.png",
                autoTileFiles = List(31) { "" },
                tagNumbers = emptyList(),
                tilePassability = List(32) { passability() } + passabilityByTile,
            ),
        ),
    )

    private fun page(
        triggerCondition: Int,
        graphicFile: String = "",
        route: MoveRoute = MoveRoute(0, 0, 0, 0, 0, 0, emptyList()),
        rangeX: Int = 0,
        rangeY: Int = 0,
        switches: IntArray = IntArray(4),
        variables: IntArray = IntArray(4),
        values: IntArray = IntArray(4),
    ) = MapFile.Page(
        graphicChipId = 0, graphicFile = graphicFile, graphicRow = 0, graphicCol = 0,
        graphicOpacity = 255,
        triggerCondition = triggerCondition,
        triggerSwitchesRaw = switches,
        triggerVariables = variables, triggerValues = values,
        route = route,
        commands = emptyList(), shadowGraphicId = 0,
        rangeExtensionX = rangeX, rangeExtensionY = rangeY,
    )

    private fun event(id: Int, x: Int, y: Int, pages: List<MapFile.Page>) =
        MapFile.MapEvent(eventId = id, title = "e$id", x = x, y = y, pages = pages)

    private fun map(
        width: Int = 4,
        height: Int = 4,
        layer0: List<Int>,
        events: List<MapFile.MapEvent> = emptyList(),
        extraLayers: List<List<Int>> = emptyList(),
    ) = MapFile(
        v3 = true, revision = 0x66, title = "m", tilesetId = 0, width = width, height = height,
        layers = listOf(layer0.toIntArray()) +
            extraLayers.map { it.toIntArray() } +
            listOf(IntArray(width * height), IntArray(width * height)),
        events = events,
    )

    private fun routeStep(type: Int, vararg args: Int) =
        MoveRoute.Step(type, args, IntArray(0))

    private fun npcRoute(
        mode: Int,
        steps: List<MoveRoute.Step> = emptyList(),
        options: Int = 0,
        behavior: Int = 0,
        speed: Int = 8,
        frequency: Int = 0,
    ) = MoveRoute(
        animationFrequency = 0, moveSpeed = speed, moveFrequency = frequency,
        moveRouteMode = mode, behaviorOptionsRaw = behavior,
        routeOptionsRaw = options, steps = steps,
    )

    private fun flatMapLayer(width: Int = 4, height: Int = 4, value: () -> Int) =
        List(width * height) { value() }

    @Test
    fun refusedMoveIntoATouchEventStillFiresIt() {
        // WOLF fires a "player touch" trigger on the ATTEMPT to enter a tile.
        // Doors and exits are routinely authored on fully blocked cells, so
        // firing only after a successful move makes them unreachable.
        val blocked = passability("up", "down", "left", "right")
        val tilesets = TileSetData(v3 = true, tilesets = listOf(
            TileSetData.Tileset("t", "base.png", emptyList(), emptyList(), listOf(blocked, blocked, blocked)),
        ))
        // Hero starts at (1,1); the door event sits on the blocked tile (2,1).
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[1 * 4 + 2] = 1 }
        val door = event(7, 2, 1, listOf(page(triggerCondition = 3)))
        val engine = WolfGameEngine(
            project = project(),
            map = map(layer0 = layer0, events = listOf(door)),
            tilesets = tilesets,
            initialX = 1,
            initialY = 1,
        )
        // The tile really is impassable.
        assertFalse(
            "the door tile must be blocked for this test to mean anything",
            engine.walkable(2, 1, WolfGameEngine.Direction.RIGHT),
        )
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), confirmPressed = false)
        val fired = mutableListOf<WolfGameEngine.FiredTrigger>()
        repeat(40) {
            engine.tick()
            fired += engine.drainFiredTriggers()
        }
        assertEquals(
            "pressing into a blocked door tile must fire its player-touch event exactly once",
            1,
            fired.count { it.eventId == 7 },
        )
        // And the hero must not have entered the tile.
        assertEquals(1, engine.position().tileX)
    }

    @Test
    fun replaceMapResetsTransferAndPlacesHero() {
        val engine = WolfGameEngine(project(), map(layer0 = flatMapLayer { 0 }))
        val next = map(width = 6, height = 6, layer0 = flatMapLayer(6, 6) { 0 })
        engine.replaceMap(next, tileX = 3, tileY = 4)
        assertEquals(3, engine.position().tileX)
        assertEquals(4, engine.position().tileY)
        assertNull(engine.pendingTransfer)
    }

    @Test
    fun holdingRightMovesPlayerAndUpdatesFacing() {
        val engine = WolfGameEngine(project(), map(layer0 = flatMapLayer { 0 }))
        val startX = engine.playerPixelX
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), confirmPressed = false)
        repeat(8) { engine.tick() }
        assertEquals(WolfGameEngine.Direction.RIGHT, engine.facing)
        // 8 ticks * (standard stage -> 1 px/frame) = 8 px.
        assertEquals(startX + 8.0, engine.playerPixelX, 0.001)
    }

    @Test
    fun tapCompletesOneTileAndNextTapStepsAgain() {
        val engine = followerEngine()
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        engine.tick()
        engine.setInput(emptySet(), false)
        repeat(60) { engine.tick() }
        assertEquals(80.0, engine.playerPixelX, 0.001)
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        engine.tick()
        engine.setInput(emptySet(), false)
        repeat(60) { engine.tick() }
        assertEquals(120.0, engine.playerPixelX, 0.001)
    }

    @Test
    fun releasingHoldMidStepStillCompletesThatTileOnly() {
        val engine = followerEngine()
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(5) { engine.tick() }
        engine.setInput(emptySet(), false)
        repeat(80) { engine.tick() }
        assertEquals(80.0, engine.playerPixelX, 0.001)
        assertFalse(engine.heroMoving)
    }

    @Test
    fun fasterSpeedMultiplierCoversMoreGround() {
        // Preset 2x at tile 16: standard stage is 8 px/frame.
        val fast = WolfGameEngine(
            project(tileSize = 16, speed = 8), map(layer0 = flatMapLayer { 0 }),
        )
        fast.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(4) { fast.tick() }
        assertEquals(32.0, fast.playerPixelX, 0.001)
    }

    @Test
    fun presetSpeedScalesWithTileSize() {
        // Tile 48 at preset 1x: standard stage crosses a tile in
        // 4 frames, same as tile 16.
        val engine = WolfGameEngine(
            project(tileSize = 48, speed = 5).copy(heroMoveSpeed = 4),
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }),
        )
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(4) { engine.tick() }
        assertEquals(48.0, engine.playerPixelX, 0.001)
    }

    private fun followerEngine() = WolfGameEngine(
        project(),
        map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }),
        initialX = 1,
        initialY = 1,
    )

    @Test
    fun followersTrailOneTileApartAlongHeroPath() {
        val engine = followerEngine()
        // Stacked on the hero until the trail is long enough.
        assertEquals(40.0, engine.followerStates(2)[0].pixelX, 0.001)
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(120) { engine.tick() }
        val followers = engine.followerStates(2)
        assertEquals(160.0, engine.playerPixelX, 0.001)
        assertEquals(120.0, followers[0].pixelX, 0.001)
        assertEquals(80.0, followers[1].pixelX, 0.001)
        assertEquals(WolfGameEngine.Direction.RIGHT, followers[0].facing)
        assertTrue(followers[0].moving)
        assertTrue(followers[0].walkFrames > 0)
        // Stopping does not let followers catch up or keep animating.
        engine.setInput(emptySet(), false)
        engine.tick()
        val stopped = engine.followerStates(2)
        assertEquals(120.0, stopped[0].pixelX, 0.001)
        assertFalse(stopped[0].moving)
    }

    @Test
    fun followersTurnTheCornerInsteadOfCuttingAcross() {
        val engine = followerEngine()
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(80) { engine.tick() }
        engine.setInput(setOf(WolfGameEngine.Direction.DOWN), false)
        repeat(80) { engine.tick() }
        val followers = engine.followerStates(2)
        // Hero at (120, 120); nearest follower is one tile up the same leg.
        assertEquals(120.0, followers[0].pixelX, 0.001)
        assertEquals(80.0, followers[0].pixelY, 0.001)
        assertEquals(WolfGameEngine.Direction.DOWN, followers[0].facing)
        // Second follower is exactly on the corner, still facing along the
        // leg it travelled to get there.
        assertEquals(120.0, followers[1].pixelX, 0.001)
        assertEquals(40.0, followers[1].pixelY, 0.001)
        assertEquals(WolfGameEngine.Direction.RIGHT, followers[1].facing)
    }

    @Test
    fun followersFollowHeroRoutesAndGatherOnWarpAndMapChange() {
        val engine = followerEngine()
        engine.queueHeroRoute(
            steps = listOf(routeStep(2), routeStep(2)),
            waitUntilDone = true,
            skipImpossible = true,
            moveSpeedSetting = 8,
        )
        repeat(45) { engine.advanceRouteAndEffects() }
        assertEquals(120.0, engine.playerPixelX, 0.001)
        assertEquals(80.0, engine.followerStates(1)[0].pixelX, 0.001)

        engine.warpFollowersToHero()
        val warped = engine.followerStates(1)[0]
        assertEquals(engine.playerPixelX, warped.pixelX, 0.001)
        assertFalse(warped.moving)

        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(80) { engine.tick() }
        engine.replaceMap(
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }),
            tileX = 5,
            tileY = 6,
        )
        val gathered = engine.followerStates(2)
        assertEquals(200.0, gathered[0].pixelX, 0.001)
        assertEquals(240.0, gathered[0].pixelY, 0.001)
        assertEquals(gathered[0].pixelX, gathered[1].pixelX, 0.001)
    }

    /** Tileset where chip 0 is fully open and chip 1 blocks left/right. */
    private fun twoChipTileset() = tileset(listOf(passability(), passability("left", "right")))

    @Test
    fun impassableTileBlocksMovementInThatDirection() {
        // Tile (1,y) uses chip 1 which blocks crossing leftwards/rightwards.
        val layer = flatMapLayer { 0 }.toMutableList()
        layer[1] = 1
        val engine = WolfGameEngine(project(), map(layer0 = layer), tilesets = twoChipTileset())
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(20) { engine.tick() }
        // Tile-step collision: the player never enters the blocking tile.
        assertEquals(0.0, engine.playerPixelX, 0.0)
    }

    @Test
    fun passabilityIsDirectional() {
        val layer = flatMapLayer { 0 }.toMutableList()
        layer[1] = 1 // blocks left/right but not up/down
        val ts = tileset(listOf(passability(), passability("left", "right")))
        val engine = WolfGameEngine(project(), map(layer0 = layer), tilesets = ts)
        assertTrue(engine.walkable(1, 0, WolfGameEngine.Direction.UP))
        assertTrue(!engine.walkable(1, 0, WolfGameEngine.Direction.RIGHT))
        assertTrue(!engine.walkable(1, 0, WolfGameEngine.Direction.LEFT))
    }

    @Test
    fun mapEdgesClampPosition() {
        val engine = WolfGameEngine(project(), map(layer0 = flatMapLayer { 0 }))
        engine.setInput(setOf(WolfGameEngine.Direction.UP, WolfGameEngine.Direction.LEFT), false)
        repeat(30) { engine.tick() }
        assertEquals(0.0, engine.playerPixelX, 0.001)
        assertEquals(0.0, engine.playerPixelY, 0.001)
    }

    @Test
    fun steppingOntoPlayerTouchEventFiresIt() {
        val layer = flatMapLayer { 0 }.toMutableList()
        val touchMap = map(layer0 = layer, events = listOf(event(7, x = 1, y = 0, pages = listOf(page(3)))))
        val engine = WolfGameEngine(project(), touchMap)
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(60) { engine.tick() } // cross into tile (1,0)
        val fired = engine.drainFiredTriggers()
        assertTrue(fired.any { it.eventId == 7 && it.trigger == WolfGameEngine.Trigger.PLAYER_TOUCH })
    }

    @Test
    fun confirmKeyTriggersAdjacentFacingEvent() {
        // A pictured event is solid, so the hero bumps it and stays
        // on the adjacent tile facing it.
        val touchMap = map(layer0 = flatMapLayer { 0 }, events = listOf(event(9, x = 1, y = 0, pages = listOf(page(0, graphicFile = "CharaChip/npc.png")))))
        val engine = WolfGameEngine(project(), touchMap)
        // Face right toward the adjacent event first; the tap step
        // runs into it and ends against the solid tile.
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(30) { engine.tick() }
        engine.drainFiredTriggers()
        engine.setInput(emptySet(), confirmPressed = true)
        engine.tick()
        val fired = engine.drainFiredTriggers()
        assertTrue(fired.any { it.eventId == 9 && it.trigger == WolfGameEngine.Trigger.CONFIRM_KEY })
    }

    @Test
    fun bumpingIntoEventTouchEventFiresIt() {
        val layer = flatMapLayer { 0 }.toMutableList()
        layer[1] = 1 // wall so the player cannot enter the tile
        val ev = event(3, x = 1, y = 0, pages = listOf(page(4))) // event touch
        val engine = WolfGameEngine(project(), map(layer0 = layer, events = listOf(ev)), tilesets = twoChipTileset())
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(10) {
            engine.tick()
            engine.drainFiredTriggers()
        }
        // Player is pressed against (never enters) the event tile.
        assertEquals(0.0, engine.playerPixelX, 0.0)
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        engine.tick()
        val fired = engine.drainFiredTriggers()
        assertTrue(fired.any { it.eventId == 3 && it.trigger == WolfGameEngine.Trigger.EVENT_TOUCH })
    }

    @Test
    fun autorunPagesFireEveryTickWhileActive() {
        val autoMap = map(layer0 = flatMapLayer { 0 }, events = listOf(event(5, x = 99, y = 99, pages = listOf(page(1)))))
        val engine = WolfGameEngine(project(), autoMap)
        engine.setInput(emptySet(), false)
        engine.tick()
        assertEquals(1, engine.drainFiredTriggers().count { it.trigger == WolfGameEngine.Trigger.AUTORUN })
        engine.tick()
        assertEquals(1, engine.drainFiredTriggers().count { it.trigger == WolfGameEngine.Trigger.AUTORUN })
    }

    @Test
    fun conditionalPagesStayInactiveWithoutInterpreterState() {
        val conditional = MapFile.Page(
            graphicChipId = 0, graphicFile = "", graphicRow = 0, graphicCol = 0, graphicOpacity = 255,
            triggerCondition = 1,
            triggerSwitchesRaw = intArrayOf(1, 0, 0, 0), // switch condition present
            triggerVariables = IntArray(4), triggerValues = IntArray(4),
            route = MoveRoute(0, 0, 0, 0, 0, 0, emptyList()),
            commands = emptyList(), shadowGraphicId = 0, rangeExtensionX = 0, rangeExtensionY = 0,
        )
        val autoMap = map(layer0 = flatMapLayer { 0 }, events = listOf(event(6, x = 0, y = 0, pages = listOf(conditional))))
        val engine = WolfGameEngine(project(), autoMap)
        engine.tick()
        assertNull(engine.drainFiredTriggers().firstOrNull { it.eventId == 6 })
    }

    @Test
    fun transferQueueIsExposedForTheInterpreter() {
        val engine = WolfGameEngine(project(), map(layer0 = flatMapLayer { 0 }))
        engine.queueTransfer(mapId = 3, tileX = 5, tileY = 6)
        assertNotNull(engine.pendingTransfer)
        assertEquals(3 to (5 to 6), engine.pendingTransfer)
        // Frozen while a transfer is pending.
        val before = engine.playerPixelX
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        engine.tick()
        assertEquals(before, engine.playerPixelX, 0.0)
    }

    @Test
    fun upperLayerBlocksAndDownArrowDefersToLowerLayer() {
        val open = passability()
        val wall = passability("up", "down", "left", "right")
        val downArrow = wall.copy(downArrow = true)
        val ts = tileset(listOf(open, wall, downArrow))
        // (1,0): wall on layer 1. (2,0): down-arrow on layer 1 over open ground.
        // (3,0): down-arrow on layer 1 over a wall on layer 0.
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[3] = 1 }
        val layer1 = flatMapLayer { 0 }.toMutableList().also {
            it[1] = 1; it[2] = 2; it[3] = 2
        }
        val engine = WolfGameEngine(
            project(), map(layer0 = layer0, extraLayers = listOf(layer1)), tilesets = ts,
        )
        assertFalse(engine.walkable(1, 0, WolfGameEngine.Direction.RIGHT))
        assertTrue(engine.walkable(2, 0, WolfGameEngine.Direction.RIGHT))
        assertFalse(engine.walkable(3, 0, WolfGameEngine.Direction.RIGHT))
        assertTrue(engine.walkable(0, 0, WolfGameEngine.Direction.RIGHT))
    }

    @Test
    fun counterBlocksMovementButConfirmReachesBehindIt() {
        val counter = passability().copy(counterEnabled = true)
        val ts = tileset(listOf(passability(), counter))
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[1] = 1 }
        val shopkeeper = event(4, 2, 0, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(), map(layer0 = layer0, events = listOf(shopkeeper)), tilesets = ts,
        )
        assertFalse(engine.walkable(1, 0, WolfGameEngine.Direction.RIGHT))
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        engine.tick() // face right, refused by the counter
        engine.drainFiredTriggers()
        engine.setInput(emptySet(), confirmPressed = true)
        engine.tick()
        assertTrue(engine.drainFiredTriggers().any { it.eventId == 4 })
    }

    @Test
    fun quarterTileChecksEntrySideCorners() {
        val quarter = passability().copy(
            quarterTile = true,
            topLeftPassable = true, bottomLeftPassable = true,
            topRightPassable = false, bottomRightPassable = true,
        )
        val ts = tileset(listOf(passability(), quarter))
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[1] = 1 }
        val engine = WolfGameEngine(project(), map(layer0 = layer0), tilesets = ts)
        assertTrue(engine.walkable(1, 0, WolfGameEngine.Direction.RIGHT)) // left quarters open
        assertFalse(engine.walkable(1, 0, WolfGameEngine.Direction.LEFT)) // top-right closed
        assertFalse(engine.walkable(1, 0, WolfGameEngine.Direction.DOWN)) // top-right closed
        assertTrue(engine.walkable(1, 0, WolfGameEngine.Direction.UP)) // bottom quarters open
    }

    @Test
    fun autotilePassabilityUsesFileCountPlusBlankSlot() {
        val wall = passability("up", "down", "left", "right")
        // Palette order: blank + 15 autotile cells precede base chips.
        val entries = List(16) { if (it == 1) wall else passability() } +
            listOf(passability(), passability())
        val ts = TileSetData(v3 = false, tilesets = listOf(
            TileSetData.Tileset("t", "base.png", List(15) { "" }, emptyList(), entries),
        ))
        // raw 200000 = autotile file 0, palette entry 1 = wall.
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[1] = 200000 }
        val engine = WolfGameEngine(project(), map(layer0 = layer0), tilesets = ts)
        assertFalse(engine.walkable(1, 0, WolfGameEngine.Direction.RIGHT))
    }

    @Test
    fun customRouteNpcWalksAndRepeats() {
        val npc = event(1, 1, 1, listOf(page(
            0, graphicFile = "npc.png",
            route = npcRoute(mode = 1, steps = listOf(routeStep(2), routeStep(1)),
                options = WolfGameEngine.ROUTE_REPEAT or WolfGameEngine.ROUTE_SKIP_IMPOSSIBLE),
        )))
        val engine = WolfGameEngine(
            project(), map(width = 6, height = 6, layer0 = flatMapLayer(6, 6) { 0 },
                events = listOf(npc)),
            initialX = 5, initialY = 5,
        )
        val seenX = mutableSetOf<Double>()
        repeat(240) {
            engine.tick()
            seenX.add(engine.eventStates().single().pixelX)
        }
        assertTrue("NPC must leave its start tile", seenX.any { it > 40.0 })
        assertTrue("repeat route returns", seenX.any { it == 40.0 })
    }

    @Test
    fun consecutiveRouteStepsHaveNoIdleFrameBetweenThem() {
        // Standard stage is 1 px/frame in the fixture table on a 40 px
        // tile: two steps take exactly 80 frames, moving at once.
        val npc = event(1, 1, 1, listOf(page(
            0, graphicFile = "npc.png",
            route = npcRoute(mode = 1, steps = listOf(routeStep(2), routeStep(2)),
                speed = 3),
        )))
        val engine = WolfGameEngine(
            project(), map(width = 6, height = 6, layer0 = flatMapLayer(6, 6) { 0 },
                events = listOf(npc)),
            initialX = 5, initialY = 5,
        )
        engine.tick()
        assertEquals(41.0, engine.eventStates().single().pixelX, 0.001)
        repeat(79) { engine.tick() }
        assertEquals(120.0, engine.eventStates().single().pixelX, 0.001)
    }

    @Test
    fun randomAndTowardHeroNpcsMoveWithoutEnteringWalls() {
        val wall = passability("up", "down", "left", "right")
        val ts = tileset(listOf(passability(), wall))
        val layer0 = flatMapLayer(8, 8) { 0 }.toMutableList()
        for (y in 0 until 8) layer0[y * 8 + 4] = 1 // vertical wall at x=4
        val wanderer = event(1, 2, 2, listOf(page(0, graphicFile = "a.png",
            route = npcRoute(mode = 2))))
        val chaser = event(2, 6, 6, listOf(page(0, graphicFile = "b.png",
            route = npcRoute(mode = 3))))
        val engine = WolfGameEngine(
            project(), map(width = 8, height = 8, layer0 = layer0,
                events = listOf(wanderer, chaser)),
            tilesets = ts, initialX = 7, initialY = 5,
        )
        var wandererMoved = false
        repeat(600) {
            engine.tick()
            val states = engine.eventStates()
            val w = states.first { it.event.eventId == 1 }
            if (w.pixelX != 80.0 || w.pixelY != 80.0) wandererMoved = true
            assertTrue("wanderer crossed the wall", w.pixelX < 4 * 40.0)
            val c = states.first { it.event.eventId == 2 }
            assertTrue("chaser entered the hero tile",
                !(c.pixelX == 7 * 40.0 && c.pixelY == 5 * 40.0))
        }
        assertTrue(wandererMoved)
        val chaserState = engine.eventStates().first { it.event.eventId == 2 }
        assertTrue("chaser approaches the hero",
            chaserState.pixelX > 6 * 40.0 || chaserState.pixelY != 6 * 40.0)
    }

    @Test
    fun solidNpcBlocksHeroAndEventRouteMovesNpc() {
        val npc = event(3, 1, 0, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(), map(layer0 = flatMapLayer { 0 }, events = listOf(npc)),
        )
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(20) { engine.tick() }
        assertEquals(0.0, engine.playerPixelX, 0.001)
        // Command route on the NPC: one tile down; routesIdle gates the wait.
        engine.setInput(emptySet(), false)
        assertTrue(engine.queueEventRoute(3, listOf(routeStep(0)), skipImpossible = false))
        assertFalse(engine.routesIdle())
        repeat(60) { engine.tick() }
        assertTrue(engine.routesIdle())
        assertEquals(40.0, engine.eventStates().single().pixelY, 0.001)
    }

    @Test
    fun eventTouchDoesNotFireFromAdjacencyAlone() {
        val npc = event(3, 1, 0, listOf(page(4, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(), map(layer0 = flatMapLayer { 0 }, events = listOf(npc)),
        )
        engine.setInput(emptySet(), false)
        repeat(10) { engine.tick() }
        assertTrue(engine.drainFiredTriggers().none { it.eventId == 3 })
    }

    @Test
    fun playerTouchFiresOncePerEntryAndRangeExtensionWidensArea() {
        val trap = event(8, 2, 0, listOf(page(3, rangeX = 1)))
        val engine = WolfGameEngine(
            project(), map(width = 6, height = 2, layer0 = flatMapLayer(6, 2) { 0 },
                events = listOf(trap)),
        )
        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        var fired = 0
        repeat(200) {
            engine.tick()
            fired += engine.drainFiredTriggers().count { it.eventId == 8 }
        }
        // Enters the extended area at x=1, leaves at x=4: exactly one firing
        // while crossing, no per-tick spam.
        assertEquals(1, fired)
    }

    @Test
    fun autorunRearmsWhenPageChanges() {
        var flag = 0
        val first = page(1)
        val second = page(
            1,
            switches = intArrayOf(0x21, 0, 0, 0), // enabled, operator 2 (==)
            variables = intArrayOf(2_000_001, 0, 0, 0),
            values = intArrayOf(1, 0, 0, 0),
        )
        val ev = event(5, 3, 3, listOf(first, second))
        val engine = WolfGameEngine(
            project(), map(layer0 = flatMapLayer { 0 }, events = listOf(ev)),
            readVariable = { flag },
        )
        engine.setInput(emptySet(), false)
        engine.tick()
        assertEquals(1, engine.drainFiredTriggers().count { it.trigger == WolfGameEngine.Trigger.AUTORUN })
        engine.markAutorunStarted(5)
        engine.tick()
        assertEquals(0, engine.drainFiredTriggers().count { it.trigger == WolfGameEngine.Trigger.AUTORUN })
        flag = 1 // second page activates: autorun re-arms
        engine.tick()
        assertEquals(1, engine.drainFiredTriggers().count { it.trigger == WolfGameEngine.Trigger.AUTORUN })
    }

    @Test
    fun teleportEventMovesNpcNotHero() {
        val npc = event(3, 1, 0, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(), map(layer0 = flatMapLayer { 0 }, events = listOf(npc)),
        )
        assertTrue(engine.teleportEvent(3, 3, 2))
        val state = engine.eventStates().single()
        assertEquals(120.0, state.pixelX, 0.001)
        assertEquals(80.0, state.pixelY, 0.001)
        assertEquals(0.0, engine.playerPixelX, 0.001)
    }

    @Test
    fun characterShiftAndQueriesSharePixelPositions() {
        val open = passability()
        val tilesets = TileSetData(
            v3 = true,
            tilesets = listOf(
                TileSetData.Tileset(
                    title = "ts", baseTilesetFile = "MapChip/t.png",
                    autoTileFiles = List(31) { "" },
                    tagNumbers = List(32) { 0 } + listOf(0, 7, 2),
                    tilePassability = List(35) { open },
                ),
            ),
        )
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[1 * 4 + 0] = 1 }
        val layer1 = flatMapLayer { 0 }.toMutableList().also { it[1 * 4 + 0] = 2 }
        val npc = event(3, 3, 0, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(), map(layer0 = layer0, events = listOf(npc), extraLayers = listOf(layer1)),
            tilesets = tilesets, initialX = 1, initialY = 1,
        )
        assertTrue(engine.shiftCharacter(-2, -1, 5))
        assertTrue(engine.shiftCharacter(-2, -1, 5))
        assertEquals(0, engine.characterField(-2, 0))
        assertEquals(1, engine.characterField(-2, 1))
        assertEquals(1, engine.characterField(-2, 2))
        assertEquals(2, engine.characterField(-2, 9))
        assertEquals(7, engine.positionField(8, 0, 1))
        assertEquals(2, engine.positionField(9, 0, 1))
        assertTrue(engine.setCharacterOpacity(3, 255))
        assertTrue(engine.shiftCharacter(3, -40, 0))
        assertEquals(2, engine.characterField(3, 0))
        assertEquals(3, engine.positionField(1, 2, 0))
        assertTrue(engine.shakeCharacter(3, 2, 10, 3))
        assertTrue(engine.setCharacterToggle(-2, 11, 1))
        assertTrue(engine.setCharacterToggle(-2, 12, 0))
        assertTrue(engine.heroIdleAnimation)
        assertFalse(engine.heroMoveAnimation)
        // Type 8 is a stored switch, as in the Rust host.
        assertTrue(engine.setCharacterToggle(-2, 8, 1))
        assertTrue(engine.setCharacterToggle(3, 8, 0))
    }

    @Test
    fun scrollAxisLocksHoldOneAxisAndResetReleasesBoth() {
        // 40x40 tiles at 40px, 800x600 screen: hero at (600, 400) puts
        // the follow camera at (220, 120), screen position (380, 280).
        val engine = WolfGameEngine(
            project(), map(width = 40, height = 40, layer0 = flatMapLayer(40, 40) { 0 }),
            initialX = 15, initialY = 10,
        )
        assertEquals(380, engine.characterField(-2, 6))
        assertEquals(280, engine.characterField(-2, 7))
        engine.lockScrollX()
        assertTrue(engine.isScrollLockedX())
        assertFalse(engine.isScrollLockedY())
        assertEquals(220 to 0, engine.cameraOffset())
        // Moving right/down: X camera stays, Y camera follows.
        assertTrue(engine.shiftCharacter(-2, 80, 80))
        assertEquals(460, engine.characterField(-2, 6))
        assertEquals(280, engine.characterField(-2, 7))
        // Locking Y anchors it at the current follow camera (200).
        engine.lockScrollY()
        assertTrue(engine.shiftCharacter(-2, 80, 80))
        assertEquals(540, engine.characterField(-2, 6))
        assertEquals(360, engine.characterField(-2, 7))
        // Unlock releases both axes back to hero-follow.
        engine.unlockScroll()
        assertFalse(engine.isScrollLocked())
        assertEquals(380, engine.characterField(-2, 6))
        assertEquals(280, engine.characterField(-2, 7))
        // MoveScreen locks both, shifts and clamps to the map edge.
        engine.scrollBy(10_000, -10_000)
        assertTrue(engine.isScrollLockedX() && engine.isScrollLockedY())
        assertEquals(800 to 0, engine.cameraOffset())
        val snapshot = engine.placementSnapshot()
        assertTrue(snapshot.scrollLockedX && snapshot.scrollLockedY)
        engine.unlockScroll()
        engine.restorePlacement(snapshot.copy(scrollLockedY = false))
        assertTrue(engine.isScrollLockedX())
        assertFalse(engine.isScrollLockedY())
    }

    @Test
    fun chipCommandsChangeWalkabilityAndRevertOnMapChange() {
        val open = passability()
        val blocked = passability("up", "down", "left", "right")
        val tilesets = tileset(listOf(open, blocked) + List(32) { blocked })
        val engine = WolfGameEngine(
            project = project(),
            map = map(layer0 = flatMapLayer { 0 }),
            tilesets = tilesets,
            initialX = 1,
            initialY = 1,
        )
        fun cmd(type: Int, params: List<Int>) =
            io.github.gdlbo.makerplay.wolfformat.EventCommand(
                paramCount = params.size + 1, commandType = type,
                params = params.toIntArray(), branchDepth = 0,
                strings = emptyList(), route = null,
            )
        assertTrue(engine.walkable(2, 1, WolfGameEngine.Direction.RIGHT))
        // 240: chip 0 blocks every direction.
        engine.applyChipChange(cmd(240, listOf(0, 0x0F))) { it }
        assertFalse(engine.walkable(2, 1, WolfGameEngine.Direction.RIGHT))
        // 240 reset form reverts settings.
        engine.applyChipChange(cmd(240, listOf(-1, 0))) { it }
        assertTrue(engine.walkable(2, 1, WolfGameEngine.Direction.RIGHT))
        // 242: overwrite the cell with a blocked base chip.
        engine.applyChipChange(cmd(242, listOf(0, 2, 1, 1, 1, 17))) { it }
        assertFalse(engine.walkable(2, 1, WolfGameEngine.Direction.RIGHT))
        // Map change reverts overwrites.
        engine.replaceMap(map(layer0 = flatMapLayer { 0 }), tileX = 1, tileY = 1)
        assertTrue(engine.walkable(2, 1, WolfGameEngine.Direction.RIGHT))
        assertTrue(engine.chipState.overwritten.isEmpty())
    }

    @Test
    fun characterFieldsReportTargetAndWalkPatternAndShiftClamps() {
        val engine = WolfGameEngine(
            project(), map(layer0 = flatMapLayer { 0 }),
            initialX = 1, initialY = 1,
        )
        assertEquals(-2, engine.characterField(-2, 10))
        assertEquals(-3, engine.characterField(-3, 10))
        // Standing pattern is the middle column; a sideways shift
        // starts the walk cycle at its first column.
        assertEquals(1, engine.characterField(-2, 16))
        assertTrue(engine.shiftCharacter(-2, 1, 0))
        assertEquals(1, engine.characterField(-2, 16))
        // A follower shift clamps to the last tile origin (3 * 40).
        assertTrue(engine.shiftCharacter(-3, 10_000, 10_000))
        assertEquals(3, engine.characterField(-3, 0))
        assertEquals(3, engine.characterField(-3, 1))
        assertEquals(6, engine.characterField(-3, 5))
        assertTrue(engine.shiftCharacter(-3, -10_000, -10_000))
        assertEquals(0, engine.characterField(-3, 0))
        assertEquals(4, engine.characterField(-3, 5))
    }

    @Test
    fun positionPassableQueryIgnoresNoClip() {
        val blocked = passability("up", "down", "left", "right")
        val tilesets = tileset(listOf(passability(), blocked) + List(32) { blocked })
        val layer0 = flatMapLayer { 0 }.toMutableList().also { it[1 * 4 + 2] = 1 }
        val engine = WolfGameEngine(
            project = project(), map = map(layer0 = layer0),
            tilesets = tilesets, initialX = 1, initialY = 1,
        )
        assertEquals(1, engine.positionField(2, 2, 1))
        engine.noClip = true
        assertEquals(1, engine.positionField(2, 2, 1))
        assertEquals(0, engine.positionField(2, 1, 1))
    }

    @Test
    fun routeInstantStepsUseCallbacksAndResolveVariablesAtExecution() {
        val engine = followerEngine()
        val variables = mutableMapOf(
            2_000_001 to 7,
            2_000_002 to 128,
            2_000_003 to 1,
        )
        val sounds = mutableListOf<Int>()
        engine.routeVariableReader = { raw -> variables[raw] ?: 0 }
        engine.routeVariableWriter = { raw, value -> variables[raw] = value }
        engine.routeGraphicResolver = { entry -> "graphic-$entry.png" }
        engine.routeSoundPlayer = { entry -> sounds += entry }
        engine.queueHeroRoute(
            steps = listOf(
                routeStep(44, 2_000_001),
                routeStep(46, 3),
                routeStep(28, 2_000_005, 2_000_003),
                routeStep(45, 2_000_002),
                routeStep(52),
                routeStep(35),
                routeStep(36),
                routeStep(38),
                routeStep(40),
            ),
            waitUntilDone = true,
            skipImpossible = true,
        )
        variables[2_000_001] = 9
        variables[2_000_002] = 64
        variables[2_000_003] = 2
        engine.advanceRouteAndEffects()

        assertEquals("graphic-9.png", engine.heroGraphicFile)
        assertEquals(listOf(3), sounds)
        assertEquals(2, variables[2_000_005])
        assertEquals(64, engine.characterField(-2, 18))
        assertEquals(2, engine.heroPatternColumn)
        assertFalse(engine.heroMoveAnimation)
        assertTrue(engine.heroAboveHero)
        assertTrue(engine.routesIdle())
    }

    @Test
    fun unknownRouteStepsAreSkippedAndReportedOncePerType() {
        val engine = followerEngine()
        val reported = mutableListOf<Pair<Int, List<Int>>>()
        engine.routeUnknownStepHandler = { type, args -> reported += type to args }
        engine.queueHeroRoute(
            steps = listOf(
                routeStep(63, 1),
                routeStep(99),
                routeStep(162, 2, 3),
                routeStep(200),
                routeStep(63, 9),
                routeStep(45, 90),
            ),
            waitUntilDone = true,
            skipImpossible = true,
        )
        engine.advanceRouteAndEffects()
        assertEquals(
            listOf(63 to listOf(1), 99 to emptyList(), 162 to listOf(2, 3), 200 to emptyList()),
            reported,
        )
        // The known step after them still applies.
        assertEquals(90, engine.characterField(-2, 18))
        assertTrue(engine.routesIdle())
    }

    @Test
    fun routeWaitGatesTileStepsButForcedRouteIgnoresFrequency() {
        val engine = followerEngine()
        engine.queueHeroRoute(
            steps = listOf(
                routeStep(47, 2),
                routeStep(30, 6),
                routeStep(2),
                routeStep(2),
            ),
            waitUntilDone = true,
            skipImpossible = true,
            moveSpeedSetting = 8,
        )
        repeat(2) { engine.advanceRouteAndEffects() }
        assertEquals(40.0, engine.playerPixelX, 0.001)
        // Frequency gates autonomous movement only: both forced steps
        // run back to back despite frequency 6.
        repeat(60) { engine.advanceRouteAndEffects() }
        assertEquals(120.0, engine.playerPixelX, 0.001)
        assertTrue(engine.routesIdle())
    }

    @Test
    fun followerRouteDetachesThenCatchesUpWhenHeroMoves() {
        val engine = followerEngine()
        assertTrue(
            engine.queueFollowerRoute(
                index = 0,
                steps = listOf(routeStep(2)),
                skipImpossible = true,
                moveSpeedSetting = 8,
            ),
        )
        assertFalse(engine.routesIdle())
        repeat(25) { engine.advanceRouteAndEffects() }
        assertEquals(80.0, engine.followerStates(1)[0].pixelX, 0.001)
        assertTrue(engine.routesIdle())

        repeat(10) { engine.advanceRouteAndEffects() }
        assertEquals(80.0, engine.followerStates(1)[0].pixelX, 0.001)

        engine.setInput(setOf(WolfGameEngine.Direction.RIGHT), false)
        repeat(120) { engine.tick() }
        assertEquals(160.0, engine.playerPixelX, 0.001)
        assertEquals(120.0, engine.followerStates(1)[0].pixelX, 0.001)
    }

    @Test
    fun followerAnimationFrequencyCanFreezeIdleAnimation() {
        val engine = followerEngine()
        assertTrue(
            engine.queueFollowerRoute(
                index = 0,
                steps = listOf(routeStep(32), routeStep(31, 0)),
                skipImpossible = true,
            ),
        )
        repeat(5) { engine.advanceRouteAndEffects() }
        assertEquals(0L, engine.followerStates(1)[0].walkFrames)
        assertTrue(engine.followerStates(1)[0].idleAnimation)
        assertEquals(0, engine.followerStates(1)[0].animationFrequency)

        assertTrue(
            engine.queueFollowerRoute(
                index = 0,
                steps = listOf(routeStep(31, 2)),
                skipImpossible = true,
            ),
        )
        repeat(3) { engine.advanceRouteAndEffects() }
        assertTrue(engine.followerStates(1)[0].walkFrames > 0)
    }

    @Test
    fun approachAutoMoveForwardAndTurnTowardStepsMoveActors() {
        val npc = event(3, 3, 1, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(),
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }, events = listOf(npc)),
            initialX = 1,
            initialY = 1,
        )
        assertTrue(engine.queueEventRoute(3, listOf(routeStep(26)), skipImpossible = true))
        engine.advanceRouteAndEffects()
        assertEquals(WolfGameEngine.Direction.LEFT, engine.eventStates().single().facing)

        assertTrue(
            engine.queueEventRoute(
                3,
                listOf(routeStep(54, 1, 1)),
                skipImpossible = true,
                moveSpeedSetting = 8,
            ),
        )
        repeat(25) { engine.advanceRouteAndEffects() }
        assertEquals(80.0, engine.eventStates().single().pixelX, 0.001)

        // Step 60 is auto-move pathfinding, not a warp: the NPC
        // walks to the tile over several frames.
        assertTrue(
            engine.queueEventRoute(
                3,
                listOf(routeStep(60, 3, 3)),
                skipImpossible = true,
                moveSpeedSetting = 8,
            ),
        )
        repeat(200) { engine.advanceRouteAndEffects() }
        assertEquals(120.0, engine.eventStates().single().pixelX, 0.001)
        assertEquals(120.0, engine.eventStates().single().pixelY, 0.001)

        engine.queueHeroRoute(
            steps = listOf(routeStep(10), routeStep(19)),
            waitUntilDone = true,
            skipImpossible = true,
            moveSpeedSetting = 8,
        )
        repeat(25) { engine.advanceRouteAndEffects() }
        assertEquals(80.0, engine.playerPixelX, 0.001)
    }

    @Test
    fun crossMapEventTeleportParksPlacementUntilMapLoads() {
        val npc = event(3, 2, 1, listOf(page(0, graphicFile = "npc.png")))
        val first = map(
            width = 10,
            height = 10,
            layer0 = flatMapLayer(10, 10) { 0 },
            events = listOf(npc),
        )
        val engine = WolfGameEngine(project(), first, initialX = 1, initialY = 1)
        engine.currentMapKey = "first"
        assertTrue(engine.teleportEventToMap(3, "second", 3, 2))
        assertTrue(engine.eventStates().isEmpty())
        assertEquals(40.0, engine.playerPixelX, 0.001)

        val second = map(
            width = 10,
            height = 10,
            layer0 = flatMapLayer(10, 10) { 0 },
            events = listOf(npc),
        )
        engine.replaceMap(second, tileX = 1, tileY = 1, mapKey = "second")
        val state = engine.eventStates().single()
        assertEquals(120.0, state.pixelX, 0.001)
        assertEquals(80.0, state.pixelY, 0.001)
    }

    @Test
    fun diagonalFacingUsesDiagonalBlockOnEightDirectionSheets() {
        val project = project().copy(charaDirections = 8, moveDirections = 8)
        val npc = event(3, 3, 3, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project,
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }, events = listOf(npc)),
            initialX = 1,
            initialY = 1,
        )
        // Step 13 faces down-right; the diagonal block rows run
        // down-left, down-right, up-left, up-right.
        assertTrue(engine.queueEventRoute(3, listOf(routeStep(13)), skipImpossible = true))
        engine.advanceRouteAndEffects()
        val facing = engine.eventStates().single().facing
        assertEquals(WolfGameEngine.Direction.DOWN_RIGHT, facing)
        assertEquals(1, facing.sheetRow)
        assertEquals(
            4,
            WolfSceneLoader.charaColumn(facing, 1, directions = 8, patterns = 3),
        )
        assertEquals(
            1,
            WolfSceneLoader.charaColumn(facing, 1, directions = 4, patterns = 3),
        )
    }

    @Test
    fun diagonalFacingResolvesToCardinalOnFourDirectionSheets() {
        val npc = event(3, 3, 3, listOf(page(0, graphicFile = "npc.png")))
        val engine = WolfGameEngine(
            project(),
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }, events = listOf(npc)),
            initialX = 1,
            initialY = 1,
        )
        // Face left, then step down-right: facing left is against the
        // horizontal component, so the sprite keeps the horizontal row.
        assertTrue(
            engine.queueEventRoute(
                3,
                listOf(routeStep(9), routeStep(5)),
                skipImpossible = true,
                moveSpeedSetting = 8,
            ),
        )
        repeat(30) { engine.advanceRouteAndEffects() }
        val state = engine.eventStates().single()
        assertEquals(WolfGameEngine.Direction.RIGHT, state.facing)
        assertEquals(160.0, state.pixelX, 0.001)
        assertEquals(160.0, state.pixelY, 0.001)
    }

    @Test
    fun pageFacingByteIsNumpad() {
        val npc = event(
            3, 3, 3,
            listOf(page(0, graphicFile = "npc.png").copy(graphicRow = 8)),
        )
        val engine = WolfGameEngine(
            project(),
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }, events = listOf(npc)),
            initialX = 1,
            initialY = 1,
        )
        engine.advanceRouteAndEffects()
        assertEquals(
            WolfGameEngine.Direction.UP,
            engine.eventStates().single().facing,
        )
    }

    @Test
    fun autonomousPauseFollowsSquaredFrequency() {
        // Frequency 1 pauses 20 frames between autonomous steps.
        val npc = event(
            3, 5, 5,
            listOf(
                page(
                    0,
                    graphicFile = "npc.png",
                    route = npcRoute(mode = 2, frequency = 1),
                ),
            ),
        )
        val engine = WolfGameEngine(
            project(),
            map(width = 12, height = 12, layer0 = flatMapLayer(12, 12) { 0 }, events = listOf(npc)),
            initialX = 1,
            initialY = 1,
        )
        // The first step also waits the pause after the page shows.
        repeat(10) { engine.advanceRouteAndEffects() }
        var state = engine.eventStates().single()
        assertEquals(200.0, state.pixelX, 0.001)
        assertEquals(200.0, state.pixelY, 0.001)
        repeat(80) { engine.advanceRouteAndEffects() }
        state = engine.eventStates().single()
        assertTrue(state.pixelX != 200.0 || state.pixelY != 200.0)
    }

    @Test
    fun squareHitboxBlocksHalfTileStepAboveFeet() {
        // Square (1x1) event at (3,3); hero half-steps right along its
        // row, into the half-row the 1x1 hitbox reaches into and must stop before its column.
        val behavior = 1 shl 5
        val npc = event(
            3, 3, 3,
            listOf(
                page(
                    0,
                    graphicFile = "npc.png",
                    route = npcRoute(mode = 0, behavior = behavior),
                ),
            ),
        )
        val engine = WolfGameEngine(
            project().copy(heroSquareHitbox = false),
            map(width = 10, height = 10, layer0 = flatMapLayer(10, 10) { 0 }, events = listOf(npc)),
            initialX = 1,
            initialY = 3,
        )
        engine.queueHeroRoute(
            steps = listOf(routeStep(48), routeStep(2), routeStep(2), routeStep(2), routeStep(2)),
            waitUntilDone = true,
            skipImpossible = true,
            moveSpeedSetting = 8,
        )
        repeat(200) { engine.advanceRouteAndEffects() }
        // Blocked entering the half column left of the event's feet.
        assertTrue(engine.playerPixelX < 100.0)
    }

    @Test
    fun jumpArcsInsteadOfTeleporting() {
        val engine = followerEngine()
        engine.queueHeroRoute(
            steps = listOf(routeStep(21, 2, 0)),
            waitUntilDone = true,
            skipImpossible = true,
        )
        var frames = 0
        var peak = 0
        while (!engine.routesIdle() && frames < 200) {
            engine.advanceRouteAndEffects()
            frames++
            peak = maxOf(peak, engine.heroHeightPx)
        }
        assertTrue("jump took $frames frames", frames > 10)
        assertTrue("jump rose $peak px", peak > 10)
        // Landed two tiles right, back on the ground.
        assertEquals(120.0, engine.playerPixelX, 0.001)
        assertEquals(0, engine.heroHeightPx)
        // Followers gather on the hero after a jump.
        assertEquals(120.0, engine.followerStates(1)[0].pixelX, 0.001)
    }

    @Test
    fun jumpOffMapOrInPlaceIsSkipped() {
        val engine = followerEngine()
        engine.queueHeroRoute(
            steps = listOf(routeStep(21, 0, 0), routeStep(21, -5, 0)),
            waitUntilDone = true,
            skipImpossible = true,
        )
        repeat(10) { engine.advanceRouteAndEffects() }
        assertTrue(engine.routesIdle())
        assertEquals(40.0, engine.playerPixelX, 0.001)
        assertEquals(0, engine.heroHeightPx)
    }

    @Test
    fun characterEffectsDriveActorState() {
        val engine = followerEngine()
        // Forced cell (5) is 1-based and restores at zero.
        assertTrue(engine.setCharacterToggle(-2, 5, 3))
        assertEquals(2, engine.heroPatternColumn)
        assertTrue(engine.setCharacterToggle(-2, 5, 0))
        assertEquals(null, engine.heroPatternColumn)
        // Height offset (6) shows in the drawn height.
        assertTrue(engine.setCharacterToggle(-2, 6, 12))
        assertEquals(12, engine.heroHeightPx)
        // Force walk (8) animates standing; step animation (10) off
        // holds the move column.
        assertTrue(engine.setCharacterToggle(-2, 8, 1))
        assertTrue(engine.heroIdleAnimation)
        assertTrue(engine.setCharacterToggle(-2, 10, 0))
        assertFalse(engine.heroMoveAnimation)
        // Direction (9) takes numpad values.
        assertTrue(engine.setCharacterToggle(-2, 9, 6))
        assertEquals(WolfGameEngine.Direction.RIGHT, engine.facing)
        // Through/above/speed/frequency/animation speed/step width
        // and standing pattern (13-19) apply without error.
        for ((kind, value) in listOf(
            13 to 1, 14 to 1, 15 to 4, 16 to 2, 17 to 5, 18 to 0, 19 to 2,
        )) {
            assertTrue("kind $kind", engine.setCharacterToggle(-2, kind, value))
        }
        assertTrue(engine.heroAboveHero)
        assertEquals(5, engine.heroAnimationFrequency)
    }

    @Test
    fun autoMoveVariableAddHeightAndAbsoluteJumpSteps() {
        val engine = followerEngine()
        val variables = HashMap<Int, Int>()
        engine.routeVariableReader = { raw -> variables[raw] ?: 0 }
        engine.routeVariableWriter = { raw, value -> variables[raw] = value }
        variables[2_000_005] = 10
        engine.queueHeroRoute(
            steps = listOf(
                routeStep(55, 2_000_005, 7),
                routeStep(55, 9_000_034, 3),
                routeStep(58, 12),
                routeStep(60, 3, 1),
            ),
            waitUntilDone = true,
            skipImpossible = true,
            moveSpeedSetting = 8,
        )
        repeat(100) { engine.advanceRouteAndEffects() }
        assertEquals(17, variables[2_000_005])
        assertEquals(3, variables[9_000_034])
        assertEquals(12, engine.heroHeightPx)
        assertEquals(120.0, engine.playerPixelX, 0.001)
        assertTrue(engine.routesIdle())
        // Single-step auto-move walks one tile only.
        engine.queueHeroRoute(
            steps = listOf(routeStep(160, 1, 1)),
            waitUntilDone = true,
            skipImpossible = true,
            moveSpeedSetting = 8,
        )
        repeat(100) { engine.advanceRouteAndEffects() }
        assertEquals(80.0, engine.playerPixelX, 0.001)
        // Absolute jump lands on the named tile.
        engine.queueHeroRoute(
            steps = listOf(routeStep(62, 3, 3)),
            waitUntilDone = true,
            skipImpossible = true,
        )
        var peak = 0
        repeat(100) {
            engine.advanceRouteAndEffects()
            peak = maxOf(peak, engine.heroHeightPx)
        }
        assertTrue("jump peak $peak", peak > 12)
        assertEquals(120.0, engine.playerPixelX, 0.001)
        assertEquals(120.0, engine.playerPixelY, 0.001)
        assertEquals(12, engine.heroHeightPx)
    }
}
