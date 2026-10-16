package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.infrastructure.config.model.ConsumablesConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BannedInventoryTest {

    // Production config only listed "cobblemon:revive", so Max Revive slipped through.
    @Test
    fun revivalSwitchBansEveryReviveNotOnlyTheListedOne() {
        val c = ConsumablesConfig(blockRevivalItems = true, blockedRevivalItems = listOf("cobblemon:revive"))
        val entries = BannedInventory.revivalEntries(c)
        assertTrue("#cobblemon:revives" in entries)       // revive + max_revive
        assertTrue("cobblemon:revival_herb" in entries)
        assertTrue("cobblemon:revive" in entries)
    }

    @Test
    fun eachSwitchAddsItsWholeFamily() {
        val c = ConsumablesConfig()
        assertTrue("#cobblemon:potions" in BannedInventory.healingEntries(c))
        assertTrue("#cobblemon:restores" in BannedInventory.statusEntries(c))
        assertTrue("#cobblemon:battle_items" in BannedInventory.battleItemEntries(c))
        assertTrue("cobblemon:max_elixir" in BannedInventory.battleItemEntries(c))
    }

    @Test
    fun switchedOffMeansNothingBanned() {
        val c = ConsumablesConfig(
            blockAllHealingItems = false, blockedHealingItems = listOf("cobblemon:potion"),
            blockStatusHealingItems = false, blockRevivalItems = false, blockBattleItems = false
        )
        assertEquals(emptyList(), BannedInventory.healingEntries(c))
        assertEquals(emptyList(), BannedInventory.statusEntries(c))
        assertEquals(emptyList(), BannedInventory.revivalEntries(c))
        assertEquals(emptyList(), BannedInventory.battleItemEntries(c))
    }
}
