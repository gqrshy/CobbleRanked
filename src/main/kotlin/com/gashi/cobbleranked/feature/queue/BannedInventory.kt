package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.infrastructure.config.model.ConsumablesConfig
import com.gashi.cobbleranked.integration.cobblemon.GimmickDevices
import net.minecraft.item.ItemStack
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKeys
import net.minecraft.registry.tag.TagKey
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import org.slf4j.LoggerFactory

/**
 * The single "may this player carry this into the queue / match" check.
 *
 * WHY IT EXISTS
 * -------------
 * The same entry list used to be rebuilt by hand in RankedGui (3 copies), CasualGui and the cursor check, and
 * MatchReadyGui's re-queue path never checked items at all, so a player could get back into the queue carrying
 * potions. The consumable switches (`blockAllHealingItems`, `blockRevivalItems`...) also only blocked the ids
 * listed by hand next to them: production listed `cobblemon:revive` but not `cobblemon:max_revive`, so Max Revive
 * was allowed although "revival items" were blocked. Each switch now also bans every Cobblemon item of its kind
 * (from Cobblemon's own item tags), on top of whatever the config lists.
 */
object BannedInventory {

    private val logger = LoggerFactory.getLogger("CobbleRanked-BannedInventory")

    /** Potions, Full Restore and every other item that restores HP. */
    private val HEALING = listOf(
        "#cobblemon:potions", // potion, super, hyper, max, full_restore
        "cobblemon:berry_juice", "cobblemon:moomoo_milk",
        "cobblemon:remedy", "cobblemon:fine_remedy", "cobblemon:superb_remedy",
        "cobblemon:energy_root", "cobblemon:medicinal_leek"
    )

    /** Status cures. */
    private val STATUS = listOf(
        "#cobblemon:restores", // antidote, awakening, burn/ice/paralyze heal, full_heal, full_restore
        "cobblemon:heal_powder"
    )

    /** Everything that brings back a fainted Pokemon. */
    private val REVIVAL = listOf(
        "#cobblemon:revives", // revive, max_revive
        "cobblemon:revival_herb"
    )

    /** In-battle boosters and PP restoration. */
    private val BATTLE = listOf(
        "#cobblemon:battle_items", // X items, Dire Hit, Guard Spec
        "cobblemon:ether", "cobblemon:max_ether", "cobblemon:elixir", "cobblemon:max_elixir"
    )

    fun healingEntries(c: ConsumablesConfig): List<String> =
        if (c.blockAllHealingItems) (HEALING + c.blockedHealingItems).distinct() else emptyList()

    fun statusEntries(c: ConsumablesConfig): List<String> =
        if (c.blockStatusHealingItems) (STATUS + c.blockedStatusItems).distinct() else emptyList()

    fun revivalEntries(c: ConsumablesConfig): List<String> =
        if (c.blockRevivalItems) (REVIVAL + c.blockedRevivalItems).distinct() else emptyList()

    fun battleItemEntries(c: ConsumablesConfig): List<String> =
        if (c.blockBattleItems) BATTLE else emptyList()

    /** Item ids and `#tags` nobody may carry into [format]. */
    fun bannedEntries(format: BattleFormat): Set<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val c = blacklist.consumables
        return buildSet {
            addAll(blacklist.inventoryItems)
            addAll(GimmickDevices.bannedDeviceIds(format))
            addAll(healingEntries(c))
            addAll(statusEntries(c))
            addAll(revivalEntries(c))
            addAll(battleItemEntries(c))
        }
    }

    /** [entries] with every `#tag` replaced by the item ids in it, for showing players one item per id. */
    fun expandToItemIds(entries: List<String>): List<String> = entries.flatMap { entry ->
        if (!entry.startsWith("#")) return@flatMap listOf(entry)
        val id = Identifier.tryParse(entry.substring(1)) ?: return@flatMap emptyList()
        Registries.ITEM.iterateEntries(TagKey.of(RegistryKeys.ITEM, id))
            .mapNotNull { it.key.orElse(null)?.value?.toString() }
    }.distinct()

    /** Matches a direct id (`cobblemon:potion`) or a tag (`#cobblemon:potions`). */
    fun isBanned(stack: ItemStack, entries: Set<String>): Boolean {
        if (stack.isEmpty) return false
        val itemId = Registries.ITEM.getId(stack.item).toString()
        for (entry in entries) {
            if (entry.startsWith("#")) {
                val id = Identifier.tryParse(entry.substring(1)) ?: continue
                if (stack.isIn(TagKey.of(RegistryKeys.ITEM, id))) return true
            } else if (entry.equals(itemId, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    /**
     * Display names of the banned items [player] carries: main inventory, armour, off-hand and, when those mods
     * are installed, Trinkets and Accessories slots.
     */
    fun carried(player: ServerPlayerEntity, format: BattleFormat): List<String> {
        val entries = bannedEntries(format)
        if (entries.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        for (slot in 0 until player.inventory.size()) {
            val stack = player.inventory.getStack(slot)
            if (isBanned(stack, entries)) out.add(stack.name.string)
        }
        forEachModSlot(player, "dev.emi.trinkets.api.TrinketsApi", "getTrinketComponent") { stack ->
            if (isBanned(stack, entries)) out.add(stack.name.string)
        }
        forEachModSlot(player, "io.wispforest.accessories.api.AccessoriesCapability", "getOptionally") { stack ->
            if (isBanned(stack, entries)) out.add(stack.name.string)
        }
        return out.distinct()
    }

    /** Reflection so neither Trinkets nor Accessories is a hard dependency. */
    private fun forEachModSlot(player: ServerPlayerEntity, apiClass: String, getter: String, action: (ItemStack) -> Unit) {
        try {
            val api = Class.forName(apiClass)
            val optional = api.getMethod(getter, net.minecraft.entity.LivingEntity::class.java)
                .invoke(null, player) as? java.util.Optional<*>
            optional?.ifPresent { component ->
                component.javaClass.getMethod("forEach", java.util.function.BiConsumer::class.java)
                    .invoke(component, java.util.function.BiConsumer<Any, ItemStack> { _, stack -> action(stack) })
            }
        } catch (_: ClassNotFoundException) {
            // Mod not installed.
        } catch (e: Exception) {
            logger.debug("Failed to check $apiClass slots", e)
        }
    }
}
