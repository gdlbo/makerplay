package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Party Graphics (270), Chip Management (240-242), input ban/auto (125/126)
 *  and the 220 save/load selection state machines. */
class WolfCoreStateTest {

    private fun cmd(type: Int, params: List<Int> = emptyList(), strings: List<String> = emptyList()) =
        EventCommand(
            paramCount = params.size + 1,
            commandType = type,
            params = params.toIntArray(),
            branchDepth = 0,
            strings = strings,
            route = null,
        )

    // --- party --------------------------------------------------------------

    @Test
    fun partyInsertReplaceRemoveAndGraphicVariable() {
        val party = WolfPartyState("hero.png")
        // Members are 1-based: insert at member 2 appends a follower,
        // insert at member 1 puts the graphic in front.
        assertTrue(party.apply(cmd(270, listOf(1, 2), listOf("a.png"))) { null })
        assertEquals(listOf("hero.png", "a.png"), party.members)
        // Replace member 1 (the leader) with a graphic from a variable.
        assertTrue(party.apply(cmd(270, listOf(0x102, 1, 3_000_005))) { ref ->
            if (ref == 3_000_005) "b.png" else null
        })
        assertEquals("b.png", party.leaderGraphic())
        // Remove member 2.
        assertTrue(party.apply(cmd(270, listOf(0, 2))) { null })
        assertEquals(listOf("b.png"), party.members)
        // Remove by graphic.
        assertTrue(party.apply(cmd(270, listOf(3), listOf("b.png"))) { null })
        assertFalse(party.heroVisible())
        assertNull(party.leaderGraphic())
    }

    @Test
    fun partyMemberAndGraphicFromSelfVariables() {
        // Party-init common events loop over members: the member index
        // sits in a CSelf slot and the walk graphic in a CSelf string slot.
        val party = WolfPartyState(null)
        assertTrue(
            party.apply(
                cmd(270, listOf(257, 1_600_010, 1_600_009)),
                resolveMember = { ref -> if (ref == 1_600_010) 1 else -1 },
            ) { ref -> if (ref == 1_600_009) "hero.png" else null },
        )
        assertEquals("hero.png", party.leaderGraphic())
        assertTrue(party.heroVisible())
    }

    @Test
    fun partyInitLoopInsertsMembersInOrder() {
        // Erase all, then insert members 1, 2, 3: the party builds in
        // order with member 1 as leader.
        val party = WolfPartyState("hero.png")
        party.apply(cmd(270, listOf(4 or (1 shl 4)))) { null }
        party.apply(cmd(270, listOf(1, 1), listOf("a.png"))) { null }
        party.apply(cmd(270, listOf(1, 2), listOf("b.png"))) { null }
        party.apply(cmd(270, listOf(1, 3), listOf("c.png"))) { null }
        assertEquals(listOf("a.png", "b.png", "c.png", null), party.members)
        assertEquals("a.png", party.leaderGraphic())
        assertEquals(listOf("b.png", "c.png"), party.followerGraphics())
    }

    @Test
    fun partySpecialsTransparentSaveLoadFollowing() {
        val party = WolfPartyState("hero.png")
        party.apply(cmd(270, listOf(1, 2), listOf("a.png"))) { null }
        // Save members (special 7), erase all (1), load members (8).
        party.apply(cmd(270, listOf(4 or (7 shl 4)))) { null }
        party.apply(cmd(270, listOf(4 or (1 shl 4)))) { null }
        assertFalse(party.heroVisible())
        party.apply(cmd(270, listOf(4 or (8 shl 4)))) { null }
        assertEquals(listOf("hero.png", "a.png"), party.members)
        // Transparent on/off (5/6).
        party.apply(cmd(270, listOf(4 or (5 shl 4)))) { null }
        assertTrue(party.transparent)
        assertFalse(party.heroVisible())
        party.apply(cmd(270, listOf(4 or (6 shl 4)))) { null }
        assertTrue(party.heroVisible())
        // Following off/on (10/9).
        party.apply(cmd(270, listOf(4 or (10 shl 4)))) { null }
        assertFalse(party.following)
        party.apply(cmd(270, listOf(4 or (9 shl 4)))) { null }
        assertTrue(party.following)
    }

    @Test
    fun followerGraphicsSkipLeaderAndBlanksAndHideWithParty() {
        val party = WolfPartyState("hero.png")
        party.apply(cmd(270, listOf(1, 2), listOf("a.png"))) { null }
        party.apply(cmd(270, listOf(1, 3))) { null }
        party.apply(cmd(270, listOf(1, 4), listOf("b.png"))) { null }
        assertEquals(listOf("a.png", "b.png"), party.followerGraphics())
        // Removing member 1 (the leader) promotes the next member.
        party.apply(cmd(270, listOf(0, 1))) { null }
        assertEquals("a.png", party.leaderGraphic())
        assertEquals(listOf("b.png"), party.followerGraphics())
        // Following off and transparency both hide the trail.
        party.apply(cmd(270, listOf(4 or (10 shl 4)))) { null }
        assertEquals(emptyList<String>(), party.followerGraphics())
        party.apply(cmd(270, listOf(4 or (9 shl 4)))) { null }
        party.apply(cmd(270, listOf(4 or (5 shl 4)))) { null }
        assertEquals(emptyList<String>(), party.followerGraphics())
        // Warp-to-hero special is recognised for the host trail reset.
        assertTrue(party.isWarpToHero(cmd(270, listOf(4 or (2 shl 4)))))
        assertFalse(party.isWarpToHero(cmd(270, listOf(4 or (9 shl 4)))))
        assertFalse(party.isWarpToHero(cmd(270, listOf(1, 1), listOf("c.png"))))
    }

    @Test
    fun partyCapsAtSixMembers() {
        val party = WolfPartyState("hero.png")
        repeat(8) { i ->
            party.apply(
                cmd(270, listOf(1, party.members.size + 1), listOf("m$i.png")),
            ) { null }
        }
        assertEquals(6, party.members.count { it != null })
    }

    // --- chips --------------------------------------------------------------

    @Test
    fun chipSettingsSwitchOverwriteAndReset() {
        val chips = WolfChipState()
        assertTrue(chips.apply(cmd(240, listOf(20, 0x0F))) { it })
        assertEquals(0x0F, chips.chipSettings[20])
        assertTrue(chips.apply(cmd(241, listOf(2_000_003))) { 7 })
        assertEquals(7, chips.chipsetOverride)
        // Overwrite a 2x2 block with base chip 33.
        assertTrue(chips.apply(cmd(242, listOf(0, 4, 5, 2, 2, 33))) { it })
        assertEquals(33, chips.chipAt(0, 5, 6, 1))
        assertEquals(1, chips.chipAt(0, 6, 6, 1))
        // Autotile slot 3 stores as (3+1)*100000.
        assertTrue(chips.apply(cmd(242, listOf(1, 0, 0, 1, 1, 3))) { it })
        assertEquals(400000, chips.chipAt(1, 0, 0, 1))
        // Negative chip resets settings only.
        assertTrue(chips.apply(cmd(240, listOf(-1, 0))) { it })
        assertTrue(chips.chipSettings.isEmpty())
        assertEquals(7, chips.chipsetOverride)
        chips.clear()
        assertNull(chips.chipsetOverride)
        assertTrue(chips.overwritten.isEmpty())
    }

    @Test
    fun chipOperandsResolveVariableReferences() {
        val chips = WolfChipState()
        val vars = mapOf(2_000_001 to 20, 2_000_002 to 0x0F, 2_000_003 to 33)
        val resolve = { raw: Int -> vars[raw] ?: raw }
        assertTrue(chips.apply(cmd(240, listOf(2_000_001, 2_000_002)), resolve))
        assertEquals(0x0F, chips.chipSettings[20])
        assertTrue(
            chips.apply(
                cmd(242, listOf(0, 2_000_001, 5, 1, 1, 2_000_003)),
                resolve,
            ),
        )
        assertEquals(33, chips.chipAt(0, 20, 5, 1))
    }

    // --- input --------------------------------------------------------------

    @Test
    fun banInputBasicDeviceAndLegacyForms() {
        val input = WolfInputState()
        // Legacy flag.
        input.applyBan(cmd(126, listOf(1)))
        assertTrue(input.allBanned)
        input.applyBan(cmd(126, listOf(0)))
        assertFalse(input.allBanned)
        // Basic form: directions selected, mode 1 (movement NO, key OK),
        // as Nasu's title issues (496): confirm polling stays alive.
        input.applyBan(cmd(126, listOf(496)))
        assertTrue(input.isMovementBanned(WolfInputState.KEY_UP))
        assertTrue(input.isMovementBanned(WolfInputState.KEY_DOWN))
        assertFalse(input.isBanned(WolfInputState.KEY_CONFIRM))
        assertFalse(input.isBanned(WolfInputState.KEY_UP))
        // Mode 2 bans key polling too; mode 0 re-enables.
        input.applyBan(cmd(126, listOf(0x01 or (2 shl 8))))
        assertTrue(input.isBanned(WolfInputState.KEY_CONFIRM))
        input.applyBan(cmd(126, listOf(0xF1)))
        assertFalse(input.isBanned(WolfInputState.KEY_CONFIRM))
        assertFalse(input.isMovementBanned(WolfInputState.KEY_UP))
        // Device form, keyboard key 10, disable (enabled byte != 0).
        input.applyBan(cmd(126, listOf((1 shl 24) or (1 shl 8), 10)))
        assertTrue(input.isBanned(WolfInputState.KEY_CONFIRM))
        // Device form enable-all (enabled byte 0, all devices).
        input.applyBan(cmd(126, listOf((1 shl 24) or 3)))
        assertFalse(input.allBanned)
        assertTrue(input.bannedSnapshot().isEmpty())
    }

    @Test
    fun autoInputFormsAndExpiry() {
        val input = WolfInputState()
        // Basic mask: confirm bit.
        input.applyAutoInput(cmd(125, listOf(0x01)))
        assertEquals(WolfInputState.KEY_CONFIRM, input.autoKey)
        input.tickAuto()
        assertEquals(WolfInputState.KEY_CONFIRM, input.autoKey)
        input.tickAuto()
        assertEquals(0, input.autoKey)
        // Keyboard form with a basic key code.
        input.applyAutoInput(cmd(125, listOf(16 shl 24, 11)))
        assertEquals(WolfInputState.KEY_CANCEL, input.consumeAutoKey())
        assertEquals(0, input.autoKey)
        // Keyboard empty form presses nothing.
        input.applyAutoInput(cmd(125, listOf(16 shl 24, 0)))
        assertEquals(0, input.autoKey)
        // Mouse form presses the pointer.
        input.applyAutoInput(cmd(125, listOf(32 shl 24)))
        assertEquals(WolfInputState.POINTER_KEY, input.autoKey)
    }

    // --- 220 UI -------------------------------------------------------------

    @Test
    fun saveLoadUiNavigationAndEmptyLoadBlocked() {
        val ui = WolfSaveLoadUi(
            listOf(
                WolfSaveSlotInfo(1, occupied = true, mapPath = "Data/MapData/town.mps", tileX = 3, tileY = 4),
                WolfSaveSlotInfo(2, occupied = false),
            ),
        )
        assertEquals(listOf("> Save", "  Load"), ui.lines())
        // Down wraps to Load, confirm opens slots.
        ui.onKey(WolfInputState.KEY_DOWN)
        assertEquals(WolfSaveLoadUi.Result.None, ui.onKey(WolfInputState.KEY_CONFIRM))
        assertEquals(WolfSaveLoadUi.Action.LOAD, ui.action)
        assertTrue(ui.lines()[0].contains("town (3,4)"))
        // Empty slot cannot be loaded.
        ui.onKey(WolfInputState.KEY_DOWN)
        assertEquals(WolfSaveLoadUi.Result.None, ui.onKey(WolfInputState.KEY_CONFIRM))
        // Cancel returns to action choice, cancel again cancels.
        ui.onKey(WolfInputState.KEY_CANCEL)
        assertEquals(WolfSaveLoadUi.Mode.CHOOSE_ACTION, ui.mode)
        assertEquals(WolfSaveLoadUi.Result.Cancelled, ui.onKey(WolfInputState.KEY_CANCEL))
    }

    @Test
    fun saveLoadUiPagesSlotsAndMarksOfficial() {
        val slots = (1..20).map { slot ->
            WolfSaveSlotInfo(
                slot = slot,
                occupied = slot == 15,
                mapPath = "Data/MapData/town.mps",
                tileX = 1,
                tileY = 2,
                official = slot == 15,
            )
        }
        val ui = WolfSaveLoadUi(slots)
        ui.onKey(WolfInputState.KEY_DOWN)
        ui.onKey(WolfInputState.KEY_CONFIRM)
        // Load starts on the first occupied slot, on its page.
        assertEquals(10, ui.lines().size)
        assertTrue(ui.lines().first().contains("11:"))
        assertTrue(ui.lines().any { it.contains("> 15: town (1,2) [official]") })
        ui.onKey(WolfInputState.KEY_LEFT)
        assertTrue(ui.lines().first().contains("1:"))
        ui.onKey(WolfInputState.KEY_RIGHT)
        assertTrue(ui.lines().first().contains("11:"))
        val result = ui.onKey(WolfInputState.KEY_CONFIRM)
        assertEquals(
            WolfSaveLoadUi.Result.Confirmed(WolfSaveLoadUi.Action.LOAD, 15),
            result,
        )
    }

    @Test
    fun saveLoadUiConfirmSaveSlot() {
        val ui = WolfSaveLoadUi(listOf(WolfSaveSlotInfo(1, occupied = false)))
        ui.onKey(WolfInputState.KEY_CONFIRM) // Save
        val result = ui.onKey(WolfInputState.KEY_CONFIRM)
        assertEquals(
            WolfSaveLoadUi.Result.Confirmed(WolfSaveLoadUi.Action.SAVE, 1),
            result,
        )
    }
}
