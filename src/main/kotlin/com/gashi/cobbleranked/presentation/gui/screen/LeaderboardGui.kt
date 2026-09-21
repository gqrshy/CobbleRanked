package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import com.gashi.cobbleranked.feature.season.SeasonState
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.mojang.authlib.GameProfile
import net.minecraft.block.entity.SkullBlockEntity
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.CustomModelDataComponent
import net.minecraft.component.type.LoreComponent
import net.minecraft.component.type.ProfileComponent
import net.minecraft.util.Identifier
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.launch
import net.minecraft.text.Text
import java.util.concurrent.TimeUnit

/**
 * Pyramid-style leaderboard for top 16 players.
 */
class LeaderboardGui(
    private val player: ServerPlayerEntity,
    private var format: BattleFormat = BattleFormat.SINGLES
) : SimpleGui(LangService.getColored("leaderboard_title", "{battle_format}" to format.name), GuiConfigLoader.getLeaderboardGuiConfig().rows) {

    companion object {
        private val SUPPORTED_FORMATS get() = BattleFormat.enabledFormats()
    }

    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getLeaderboardGuiConfig()

    // Pyramid layout from config (converts rank positions to slot indices)
    private val pyramidSlots: List<Int>
        get() {
            val slots = guiConfig.pyramidSlots
            return slots.rank1 + slots.rank2To4 + slots.rank5To9 + slots.rank10To16
        }

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()

        val borderConfig = guiConfig.border
        if (borderConfig.enabled) {
            val borderMaterial = try {
                val id = if (borderConfig.material.contains(":")) {
                    Identifier.of(borderConfig.material.split(":")[0], borderConfig.material.split(":")[1])
                } else {
                    Identifier.of("minecraft", borderConfig.material.lowercase())
                }
                net.minecraft.registry.Registries.ITEM.getOrEmpty(id).orElse(Items.GRAY_STAINED_GLASS_PANE)
            } catch (_: Exception) { Items.GRAY_STAINED_GLASS_PANE }
            val borderItem = ItemStack(borderMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(borderConfig.displayname))
                borderConfig.customModelData?.let { cmd ->
                    if (cmd > 0) set(DataComponentTypes.CUSTOM_MODEL_DATA, CustomModelDataComponent(cmd))
                }
            }
            fillBorder(borderItem)
        } else {
            fillBorder(ItemStack(Items.GRAY_STAINED_GLASS_PANE).apply { set(DataComponentTypes.CUSTOM_NAME, Text.empty()) })
        }

        val pageSize = config.gui.leaderboardPageSize.coerceAtMost(pyramidSlots.size)
        val isOffSeason = ServiceLocator.seasonManager?.state == SeasonState.OFF_SEASON

        // Use archive data during off-season, live data during active season
        if (isOffSeason) {
            val archiveEntries = LeaderboardCache.getArchive(format)
            archiveEntries.take(pyramidSlots.size).forEachIndexed { index, entry ->
                val slot = pyramidSlots[index]
                val rank = index + 1
                val item = createPlayerHead(entry.uuid, entry.elo, entry.wins, entry.matches - entry.wins, rank)
                setItem(slot, item)
            }
            // Empty slots for archive
            for (i in archiveEntries.size until pyramidSlots.size) {
                val slot = pyramidSlots[i]
                val rank = i + 1
                setItem(slot, createEmptySlot(rank))
            }
        } else {
            val topPlayers = LeaderboardCache.get(format, pageSize)
            // Display top players
            topPlayers.take(pyramidSlots.size).forEachIndexed { index, stats ->
                val slot = pyramidSlots[index]
                val rank = index + 1
                val item = createPlayerHead(stats.uuid.toString(), stats.elo, stats.wins, stats.matches - stats.wins, rank)
                setItem(slot, item)
            }

            // Empty slots
            for (i in topPlayers.size until pyramidSlots.size) {
                val slot = pyramidSlots[i]
                val rank = i + 1
                setItem(slot, createEmptySlot(rank))
            }
        }

        // Player's own rank (configurable slot)
        setItem(guiConfig.buttons.playerRank.slot, createPlayerRankDisplay())

        // Format toggle (configurable slot)
        setItem(guiConfig.buttons.formatToggle.slot, createFormatToggle()) {
            toggleFormat()
        }

        // Back button (configurable slot)
        setItem(guiConfig.buttons.back.slot, createBackButton()) {
            allowClose()
            close(player)
            RankedGui(player).open()
        }
    }

    private fun createPlayerHead(playerUuid: String, elo: Int, wins: Int, losses: Int, rank: Int): ItemStack {
        val item = ItemStack(Items.PLAYER_HEAD)
        val uuid = java.util.UUID.fromString(playerUuid)

        // Get player name
        val playerEntity = player.server.playerManager.getPlayer(uuid)
        val playerName = playerEntity?.name?.string
            ?: player.server.userCache?.getByUuid(uuid)?.orElse(null)?.name
            ?: playerUuid.substring(0, 8)

        // Set skull profile
        if (playerEntity != null) {
            item.set(DataComponentTypes.PROFILE, ProfileComponent(playerEntity.gameProfile))
        } else {
            // Use fallback immediately — resolve profile async to avoid blocking server thread
            item.set(DataComponentTypes.PROFILE, ProfileComponent(GameProfile(uuid, playerName)))
            ServiceLocator.modScope.launch {
                try {
                    val profileFuture = SkullBlockEntity.fetchProfileByUuid(uuid)
                    val profile = profileFuture?.get(3, TimeUnit.SECONDS)
                    if (profile?.isPresent == true) {
                        ServiceLocator.server?.execute {
                            item.set(DataComponentTypes.PROFILE, ProfileComponent(profile.get()))
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // Display name with rank badge
        val rankColor = when (rank) {
            1 -> "§6§l"  // Gold
            2 -> "§7§l"  // Silver
            3 -> "§c§l"  // Bronze
            in 4..10 -> "§e"
            else -> "§f"
        }
        val displayName = LangService.getColored(
            "leaderboard_rank_display",
            "{leaderboard_rank_color}" to rankColor,
            "{leaderboard_rank}" to rank.toString(),
            "{player_name}" to playerName
        )
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(displayName))

        // Lore with stats
        val total = wins + losses
        val winRate = if (total > 0) (wins * 100 / total) else 0
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            Text.literal(LangService.getColored("common_separator")),
            Text.literal(LangService.getColored("leaderboard_head_lore_elo", "{stats_elo}" to elo.toString())),
            Text.literal(LangService.getColored("leaderboard_head_lore_wins", "{stats_wins}" to wins.toString())),
            Text.literal(LangService.getColored("leaderboard_head_lore_losses", "{stats_losses}" to losses.toString())),
            Text.literal(LangService.getColored("leaderboard_head_lore_winrate", "{stats_winrate}" to winRate.toString())),
            Text.literal(LangService.getColored("common_separator"))
        )))

        return item
    }

    private fun createEmptySlot(rank: Int): ItemStack {
        val config = guiConfig.emptySlot
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("leaderboard_empty_slot_title", "{leaderboard_rank}" to rank.toString())))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("leaderboard_empty_slot_lore"))
            )))
        }
    }

    private fun createPlayerRankDisplay(): ItemStack {
        val rank = LeaderboardCache.getPlayerRank(player.uuid, format)
        val isUnranked = rank == 999
        val config = if (isUnranked) guiConfig.unrankedDisplay else guiConfig.playerRankDisplay
        val item = createItemFromMaterial(config.material, config.customModelData)
        item.set(DataComponentTypes.PROFILE, ProfileComponent(player.gameProfile))

        val rankText = if (isUnranked) LangService.getColored("leaderboard_player_unranked") else "#$rank"

        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("leaderboard_your_rank", "{leaderboard_rank}" to rankText)))
        val lore = mutableListOf<Text>(
            Text.literal(LangService.getColored("leaderboard_player_rank_lore_format", "{battle_format}" to format.name)),
            Text.literal(LangService.getColored("leaderboard_player_rank_lore_desc"))
        )
        // Season-end countdown (active season only) so players see how long is left on the ladder.
        val seasonManager = ServiceLocator.seasonManager
        seasonManager?.currentSeason?.let {
            lore.add(Text.empty())
            lore.add(LangService.getText("player_info_season_ends_in",
                "{season_time_remaining}" to seasonManager.getRemainingTimeFormatted()))
        }
        item.set(DataComponentTypes.LORE, LoreComponent(lore))

        return item
    }

    private fun createBackButton(): ItemStack {
        val config = guiConfig.buttons.back
        val item = createItemFromMaterial(config.material, config.customModelData)
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("gui_back_button")))
        return item
    }

    private fun createFormatToggle(): ItemStack {
        val toggleConfig = guiConfig.buttons.formatToggle
        val item = createItemFromMaterial(toggleConfig.material, toggleConfig.customModelData)
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("leaderboard_format_toggle", "{battle_format}" to format.name)))
        val lore = SUPPORTED_FORMATS.map { f ->
            val prefix = if (f == format) LangService.getColored("gui_selector_current") else LangService.getColored("gui_selector_other")
            Text.literal("$prefix${f.name}")
        } + listOf(Text.empty(), Text.literal(LangService.getColored("leaderboard_format_toggle_click")))
        item.set(DataComponentTypes.LORE, LoreComponent(lore))
        return item
    }

    private fun toggleFormat() {
        val currentIndex = SUPPORTED_FORMATS.indexOf(format)
        val newFormat = SUPPORTED_FORMATS[(currentIndex + 1) % SUPPORTED_FORMATS.size]
        SoundUtil.playButtonClick(player)

        // Reopen with new format
        allowClose()
        close(player)
        LeaderboardGui(player, newFormat).open()
    }

    fun open() {
        open(player)
    }
}
