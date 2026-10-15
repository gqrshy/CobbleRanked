package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.item.ItemStack
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKeys
import net.minecraft.registry.tag.TagKey
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier

/**
 * Queue-join checks shared by the chest menu (RankedGui) and the FancyMenu screens (RankedMenu), so both entry points
 * apply exactly the same rules: banned items in the inventory, trinket and accessory slots, the join announcement and
 * the queue music.
 */
object QueueChecks {

    /** Every banned entry (item ids and #tags) of the format: inventory items plus the blocked consumables. */
    fun bannedEntries(format: BattleFormat): Set<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val all = mutableSetOf<String>()
        all.addAll(blacklist.inventoryItems)
        val c = blacklist.consumables
        if (c.blockAllHealingItems) all.addAll(c.blockedHealingItems)
        if (c.blockStatusHealingItems) all.addAll(c.blockedStatusItems)
        if (c.blockRevivalItems) all.addAll(c.blockedRevivalItems)
        return all
    }

    /** Supports item ids ("cobblemon:potion") and item tags ("#cobblemon:berries"). */
    fun isItemBanned(stack: ItemStack, bannedEntries: Set<String>): Boolean {
        val itemId = Registries.ITEM.getId(stack.item).toString()
        for (entry in bannedEntries) {
            if (entry.startsWith("#")) {
                val identifier = Identifier.tryParse(entry.substring(1)) ?: continue
                if (stack.isIn(TagKey.of(RegistryKeys.ITEM, identifier))) return true
            } else if (entry.equals(itemId, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    fun bannedInventoryItems(player: ServerPlayerEntity, format: BattleFormat): List<String> {
        val banned = bannedEntries(format)
        if (banned.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        for (slot in 0 until player.inventory.size()) {
            val stack = player.inventory.getStack(slot)
            if (!stack.isEmpty && isItemBanned(stack, banned)) out.add(stack.name.string)
        }
        return out.distinct()
    }

    /** Trinkets mod slots, by reflection (no hard dependency). */
    fun bannedTrinketItems(player: ServerPlayerEntity, format: BattleFormat): List<String> {
        val banned = bannedEntries(format)
        if (banned.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        try {
            val api = Class.forName("dev.emi.trinkets.api.TrinketsApi")
            val get = api.getMethod("getTrinketComponent", net.minecraft.entity.LivingEntity::class.java)
            (get.invoke(null, player) as? java.util.Optional<*>)?.ifPresent { component ->
                component.javaClass.getMethod("forEach", java.util.function.BiConsumer::class.java)
                    .invoke(component, java.util.function.BiConsumer<Any, ItemStack> { _, stack ->
                        if (!stack.isEmpty && isItemBanned(stack, banned)) out.add(stack.name.string)
                    })
            }
        } catch (_: ClassNotFoundException) {
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger("CobbleRanked").debug("Failed to check trinket items", e)
        }
        return out.distinct()
    }

    /** Accessories mod slots, by reflection (no hard dependency). */
    fun bannedAccessoriesItems(player: ServerPlayerEntity, format: BattleFormat): List<String> {
        val banned = bannedEntries(format)
        if (banned.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        try {
            val cap = Class.forName("io.wispforest.accessories.api.AccessoriesCapability")
            val get = cap.getMethod("getOptionally", net.minecraft.entity.LivingEntity::class.java)
            (get.invoke(null, player) as? java.util.Optional<*>)?.ifPresent { capability ->
                capability.javaClass.getMethod("forEach", java.util.function.BiConsumer::class.java)
                    .invoke(capability, java.util.function.BiConsumer<Any, ItemStack> { _, stack ->
                        if (!stack.isEmpty && isItemBanned(stack, banned)) out.add(stack.name.string)
                    })
            }
        } catch (_: ClassNotFoundException) {
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger("CobbleRanked").debug("Failed to check accessories items", e)
        }
        return out.distinct()
    }

    fun allBannedItems(player: ServerPlayerEntity, format: BattleFormat): List<String> =
        (bannedInventoryItems(player, format) + bannedTrinketItems(player, format) + bannedAccessoriesItems(player, format)).distinct()

    fun broadcastQueueJoin(player: ServerPlayerEntity, format: BattleFormat, stats: FormatStats?) {
        val cfg = ServiceLocator.config.battle.announcements.queueJoin
        if (!cfg.enabled) return
        val queueCount = ServiceLocator.queueManager.getQueueSize(format)
        val message = LangService.getText("queue_join_announcement",
            "{player_name}" to (if (cfg.showPlayerName) player.name.string else "???"),
            "{battle_format}" to (if (cfg.showFormat) format.displayName else ""),
            "{queue_count}" to (if (cfg.showQueueCount) queueCount.toString() else ""),
            "{tier}" to (if (cfg.showTier) (stats?.tier?.displayName ?: "Unranked") else ""),
            "{elo}" to (if (cfg.showElo) (stats?.elo?.toString() ?: FormatStats.DEFAULT_ELO.toString()) else "")
        )
        ServiceLocator.server?.playerManager?.playerList?.forEach { it.sendMessage(message, false) }
    }

    fun playQueueMusic(player: ServerPlayerEntity) {
        val music = ServiceLocator.config.music
        if (!music.enabled) return
        val entry = music.queueMusic.randomOrNull() ?: return
        MusicService.play(player, entry.music, entry.volume, entry.pitch)
    }

    fun stopQueueMusic(player: ServerPlayerEntity) {
        if (!ServiceLocator.config.music.enabled) return
        MusicService.stop(player)
    }
}
