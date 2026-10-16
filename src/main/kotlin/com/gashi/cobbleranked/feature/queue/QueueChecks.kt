package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.item.ItemStack
import net.minecraft.server.network.ServerPlayerEntity

/**
 * Queue-join checks shared by the chest menu (RankedGui) and the FancyMenu screens (RankedMenu), so both entry points
 * apply exactly the same rules: banned items in the inventory, trinket and accessory slots, the join announcement and
 * the queue music.
 */
object QueueChecks {

    // Banned-item checks delegate to BannedInventory (production 2.0.96-2.0.98), so the FancyMenu screens apply
    // exactly the same rules as the chest menus: gimmick devices, every healing/status/revival/battle item of its
    // kind, and the Trinkets and Accessories slots, for ranked AND casual.

    /** Every banned entry (item ids and #tags) of the format. */
    fun bannedEntries(format: BattleFormat): Set<String> = BannedInventory.bannedEntries(format)

    /** Supports item ids ("cobblemon:potion") and item tags ("#cobblemon:berries"). */
    fun isItemBanned(stack: ItemStack, bannedEntries: Set<String>): Boolean = BannedInventory.isBanned(stack, bannedEntries)

    /** Banned items carried anywhere (inventory, armour, off-hand, Trinkets, Accessories). */
    fun bannedInventoryItems(player: ServerPlayerEntity, format: BattleFormat): List<String> =
        BannedInventory.carried(player, format)

    fun allBannedItems(player: ServerPlayerEntity, format: BattleFormat): List<String> =
        BannedInventory.carried(player, format)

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
