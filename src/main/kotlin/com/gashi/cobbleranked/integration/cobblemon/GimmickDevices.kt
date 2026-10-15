package com.gashi.cobbleranked.integration.cobblemon

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.FormatConfig
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity

/**
 * Trainer devices (Dynamax Band, Z-Ring, Tera Orb, Mega Ring...) of every gimmick a format disables.
 *
 * WHY THIS IS DERIVED AND NOT CONFIGURED
 * --------------------------------------
 * The ban on carrying these used to live only in each format's hand-written `blacklist.inventoryItems`.
 * In production that list drifted: singles listed `genesisforms:dynamax_band`, doubles did not, and nothing
 * listed the Z-Ring although `zMoves: false`. A player could queue with a Dynamax Band in a format where
 * Dynamax is banned. Deriving the list from the format's own `megaEvolution / zMoves / dynamax /
 * terastallize` switches makes it impossible for the two to disagree again.
 *
 * Ids verified against GenesisForms 1.2.6 (`GenesisForms.id()` = namespace `genesisforms`) and the deployed
 * JSON files in `config/GenesisForms/items/accessories/`.
 */
object GimmickDevices {

    private const val NS = "genesisforms"
    private val MEGA = listOf("key_stone", "mega_ring", "mega_bracelet", "mega_cuff", "mega_charm")
    private val Z = listOf("z_ring", "z_power_ring", "sparkling_stone")
    private val DYNAMAX = listOf("dynamax_band")
    private val TERA = listOf("tera_orb")

    /** Item ids of the devices of every gimmick [config] disables. */
    fun bannedDeviceIds(config: FormatConfig?): Set<String> {
        if (config == null) return emptySet()
        return buildSet {
            if (!config.megaEvolution) MEGA.forEach { add("$NS:$it") }
            if (!config.zMoves) Z.forEach { add("$NS:$it") }
            if (!config.dynamax) DYNAMAX.forEach { add("$NS:$it") }
            if (!config.terastallize) TERA.forEach { add("$NS:$it") }
        }
    }

    fun bannedDeviceIds(format: BattleFormat): Set<String> =
        bannedDeviceIds(ServiceLocator.seasonManager?.currentPreset?.getFormat(format))

    /**
     * Display names of the banned devices [player] carries. `PlayerInventory` covers the main inventory,
     * armour and off-hand. No Trinkets/Accessories mod runs on the regions, so devices cannot sit elsewhere.
     */
    fun carried(player: ServerPlayerEntity, format: BattleFormat): List<String> {
        val banned = bannedDeviceIds(format)
        if (banned.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        for (slot in 0 until player.inventory.size()) {
            val stack = player.inventory.getStack(slot)
            if (stack.isEmpty) continue
            if (Registries.ITEM.getId(stack.item).toString().lowercase() in banned) out.add(stack.name.string)
        }
        return out.distinct()
    }
}
