package io.github.gdlbo.makerplay.wolfformat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InitialMapTest {

    private fun map(events: List<MapFile.MapEvent>, width: Int = 20, height: Int = 15) = MapFile(
        v3 = true,
        revision = 0x66,
        title = "",
        tilesetId = 0,
        width = width,
        height = height,
        layers = listOf(IntArray(width * height)),
        events = events,
    )

    private fun event(trigger: Int, vararg types: Int) = MapFile.MapEvent(
        eventId = 0,
        title = "",
        x = 0,
        y = 0,
        pages = listOf(
            MapFile.Page(
                graphicChipId = -1,
                graphicFile = "",
                graphicRow = 0,
                graphicCol = 0,
                graphicOpacity = 255,
                triggerCondition = trigger,
                triggerSwitchesRaw = IntArray(4),
                triggerVariables = IntArray(4),
                triggerValues = IntArray(4),
                route = MoveRoute(0, 0, 0, 0, 0, 0, emptyList()),
                commands = types.map { EventCommand(1, it, IntArray(0), 0, emptyList(), null) },
                shadowGraphicId = 0,
                rangeExtensionX = 0,
                rangeExtensionY = 0,
            ),
        ),
    )

    private fun autorun(commands: Int, vararg extra: Int) =
        event(1, *IntArray(commands) { 101 }, *extra)

    @Test
    fun titleChoiceMapBeatsFieldMap() {
        val title = map(listOf(event(1, 101, 102, 300)))
        val field = map(List(8) { event(0, 101) })
        assertTrue(InitialMap.score("TitleMap", title)!! > InitialMap.score("Dungeon", field)!!)
        assertTrue(InitialMap.score("タイトル", title)!! > InitialMap.score("Map002", field)!!)
    }

    @Test
    fun placeholderNeverBoots() {
        val empty = map(emptyList(), width = 0, height = 0)
        assertNull(InitialMap.score("Map000", empty))
        val real = map(listOf(event(0, 101)))
        val chosen = InitialMap.choose(
            listOf(
                InitialMap.Candidate("Map000.mps", empty),
                InitialMap.Candidate("Map005.mps", real),
            ),
        )
        assertEquals("Map005.mps", chosen?.name)
        assertNull(InitialMap.choose(listOf(InitialMap.Candidate("Map000.mps", empty))))
    }

    @Test
    fun stubLosesToRealTitleButBeatsPlainField() {
        val stub = map(listOf(event(1, 300, 103)))
        val title = map(listOf(event(1, 102)))
        val field = map(listOf(event(0, 101)))
        assertTrue(InitialMap.score("TitleMap", title)!! > InitialMap.score("Map001", stub)!!)
        assertTrue(InitialMap.score("タイトル", title)!! > InitialMap.score("Map001", stub)!!)
        assertTrue(InitialMap.score("Map001", stub)!! > InitialMap.score("Map005", field)!!)
    }

    @Test
    fun conventional000TitleWinsOverEverything() {
        val boot = map(listOf(event(0, 101)))
        val title = map(listOf(event(1, 101, 102, 300)))
        val chosen = InitialMap.choose(
            listOf(
                InitialMap.Candidate("TitleMap.mps", title),
                InitialMap.Candidate("000title.mps", boot),
            ),
        )
        assertEquals("000title.mps", chosen?.name)
        assertEquals("Data/MapData/000title.mps", chosen?.path)
    }

    @Test
    fun map000OpeningBeatsLaterFieldMaps() {
        // A Map000 title/opening script (long autorun, choice menu) against
        // ordinary early field maps with their own autorun cutscenes.
        val opening = map(listOf(autorun(40, 102, 300)))
        val field = map(listOf(autorun(20)) + List(6) { event(0, 101) })
        val chosen = InitialMap.choose(
            listOf(
                InitialMap.Candidate("Map002.mps", field),
                InitialMap.Candidate("Map001.mps", field),
                InitialMap.Candidate("Map000.mps", opening),
            ),
        )
        assertEquals("Map000.mps", chosen?.name)
    }

    @Test
    fun fewerEventsAndLongerAutorunBreakTies() {
        val compact = map(listOf(autorun(30)))
        val busy = map(listOf(autorun(30)) + List(9) { event(0, 101) })
        assertTrue(InitialMap.score("Map003", compact)!! > InitialMap.score("Map003", busy)!!)
        val longer = map(listOf(autorun(60)))
        assertTrue(InitialMap.score("Map003", longer)!! > InitialMap.score("Map003", compact)!!)
    }

    private fun position(stem: String, x: Int, y: Int) =
        InitialMap.StartPosition(mapId = 0, mapStem = stem, x = x, y = y)

    @Test
    fun positionAgreeingWithTitleSuppliesHeroTile() {
        val candidates = listOf(
            InitialMap.Candidate("Dungeon.mps", map(List(8) { event(0, 101) })),
            InitialMap.Candidate("TitleMap.mps", map(listOf(event(1, 101, 102, 300)))),
        )
        val start = InitialMap.choose(candidates, position("TitleMap", 6, 6))
        assertEquals("TitleMap.mps", start?.candidate?.name)
        assertEquals(6 to 6, start?.hero)
    }

    @Test
    fun titleEvidenceBeatsFieldPosition() {
        // Position names the new-game field map; the title script must
        // still boot and teleport there itself.
        val candidates = listOf(
            InitialMap.Candidate("Field.mps", map(List(8) { event(0, 101) })),
            InitialMap.Candidate("TitleMap.mps", map(listOf(event(1, 101, 102, 300)))),
        )
        val start = InitialMap.choose(candidates, position("Field", 3, 4))
        assertEquals("TitleMap.mps", start?.candidate?.name)
        assertNull(start?.hero)
    }

    @Test
    fun positionWinsOverWeakScoring() {
        // No title evidence anywhere: the editor start is authoritative
        // even when another field map scores higher on autorun size.
        val candidates = listOf(
            InitialMap.Candidate("Map001.mps", map(listOf(autorun(40)))),
            InitialMap.Candidate("Map002.mps", map(List(8) { event(0, 101) })),
        )
        val start = InitialMap.choose(candidates, position("Map002", 7, 8))
        assertEquals("Map002.mps", start?.candidate?.name)
        assertEquals(7 to 8, start?.hero)
    }

    @Test
    fun stalePositionFallsBackToScoring() {
        val candidates = listOf(
            InitialMap.Candidate("Map001.mps", map(listOf(event(0, 101)))),
        )
        // Missing map, and a hero tile outside the named map.
        for (pos in listOf(position("Gone", 1, 1), position("Map001", 99, 1))) {
            val start = InitialMap.choose(candidates, pos)
            assertEquals("Map001.mps", start?.candidate?.name)
            assertNull(start?.hero)
        }
        assertNull(InitialMap.choose(candidates, null)?.hero)
    }

    @Test
    fun startingPositionReadsType7Row0AndType0Name() {
        fun dbType(positions: IntArray, entries: List<DataBaseDat.Entry>) =
            DataBaseDat.DbType(0, null, positions, entries)
        val types = mutableListOf(
            dbType(
                intArrayOf(DataBaseDat.STRING_START, DataBaseDat.INT_START),
                listOf(
                    DataBaseDat.Entry(intArrayOf(0), listOf("MapData/TitleMap.mps")),
                    DataBaseDat.Entry(intArrayOf(0), listOf("MapData/Field.mps")),
                ),
            ),
        )
        repeat(6) { types += dbType(IntArray(0), emptyList()) }
        types += dbType(
            intArrayOf(
                DataBaseDat.INT_START,
                DataBaseDat.INT_START + 1,
                DataBaseDat.INT_START + 2,
            ),
            listOf(DataBaseDat.Entry(intArrayOf(1, 3, 4), emptyList())),
        )
        assertEquals(
            InitialMap.StartPosition(1, "Field", 3, 4),
            InitialMap.startingPosition(DataBaseDat(v3 = true, types = types)),
        )
        assertNull(
            InitialMap.startingPosition(DataBaseDat(v3 = true, types = emptyList())),
        )
    }

    @Test
    fun scoreAcceptsPathAndFileName() {
        val title = map(listOf(event(1, 102)))
        assertEquals(
            InitialMap.score("TitleMap", title),
            InitialMap.score("Data/MapData/TitleMap.mps", title),
        )
    }
}
