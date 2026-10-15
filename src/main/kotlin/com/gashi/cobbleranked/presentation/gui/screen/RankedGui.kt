package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.Cobblemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.feature.queue.QueueResult
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createButtonFromConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.component.type.ProfileComponent
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKeys
import net.minecraft.registry.tag.TagKey
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class RankedGui(private val player: ServerPlayerEntity) : SimpleGui(LangService.getColored("ranked_gui_title"), GuiConfigLoader.getRankedGuiConfig().rows) {

    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getRankedGuiConfig()

    companion object {
        private val refreshCooldowns = ConcurrentHashMap<UUID, Long>()

        private fun getRefreshCooldownMs(): Long = ServiceLocator.config.battle.gui.statsRefreshCooldownMs

        fun canRefreshStats(uuid: UUID): Boolean {
            val last = refreshCooldowns[uuid] ?: 0L
            return System.currentTimeMillis() - last >= getRefreshCooldownMs()
        }

        fun recordRefresh(uuid: UUID) {
            refreshCooldowns[uuid] = System.currentTimeMillis()
        }

        fun getRemainingCooldown(uuid: UUID): Int {
            val last = refreshCooldowns[uuid] ?: 0L
            val remaining = getRefreshCooldownMs() - (System.currentTimeMillis() - last)
            return if (remaining > 0) (remaining / 1000).toInt() + 1 else 0
        }
    }

    init {
        // Clear stale restrictions when opening GUI (handles edge cases)
        cleanupStaleRestrictions()
        loadItems()
    }

    /**
     * Clear restrictions if player is not actually in queue or match.
     * This prevents the bug where restrictions persist after failed queue attempts.
     */
    private fun cleanupStaleRestrictions() {
        if (!RestrictionService.isRestricted(player.uuid)) return

        val isInQueue = ServiceLocator.queueManager.isInQueue(player.uuid)
        val isInMatch = ServiceLocator.battleCoordinator.isInMatch(player.uuid)

        if (!isInQueue && !isInMatch) {
            RestrictionService.clear(player.uuid)
        }
    }

    fun loadItems() {
        clearItems()

        // Use border config if available, fall back to hardcoded gray glass pane
        val borderConfig = guiConfig.border
        if (borderConfig.enabled) {
            val borderMaterial = try {
                val id = if (borderConfig.material.contains(":")) {
                    Identifier.of(borderConfig.material.split(":")[0], borderConfig.material.split(":")[1])
                } else {
                    Identifier.of("minecraft", borderConfig.material.lowercase())
                }
                Registries.ITEM.getOrEmpty(id).orElse(Items.GRAY_STAINED_GLASS_PANE)
            } catch (_: Exception) {
                Items.GRAY_STAINED_GLASS_PANE
            }
            val borderItem = ItemStack(borderMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(borderConfig.displayname))
                borderConfig.customModelData?.let { cmd ->
                    if (cmd > 0) {
                        set(DataComponentTypes.CUSTOM_MODEL_DATA, net.minecraft.component.type.CustomModelDataComponent(cmd))
                    }
                }
            }
            fillBorder(borderItem)
        } else {
            fillBorder(ItemStack(Items.GRAY_STAINED_GLASS_PANE).apply { set(DataComponentTypes.CUSTOM_NAME, Text.empty()) })
        }

        val enabledFormats = BattleFormat.enabledFormats()
            .filter { !it.isRandomBattle }

        val isInQueue = ServiceLocator.queueManager.isInQueue(player.uuid)
        val currentFormat = ServiceLocator.queueManager.getPlayerFormat(player.uuid)

        // Player info button (configurable slot).
        // TPS FIX: build the item synchronously WITHOUT touching the DB (placeholder lore),
        // then load the per-format stats off the main thread and repopulate this slot
        // on completion. Opening the GUI must never block the server tick on JDBC.
        setItem(guiConfig.playerInfoSlot, createMultiFormatStatsItem(null)) {
            if (canRefreshStats(player.uuid)) {
                recordRefresh(player.uuid)
                SoundUtil.playButtonClick(player)
                player.sendMessage(LangService.getText("player_info_refreshed"))
                loadItems()
            } else {
                val remaining = getRemainingCooldown(player.uuid)
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("player_info_refresh_cooldown",
                    "{cooldown_seconds}" to remaining.toString()))
            }
        }
        loadPlayerStatsAsync()

        // Format queue buttons (configurable slots and items)
        enabledFormats.forEach { format ->
            val formatButtonConfig = when (format) {
                BattleFormat.SINGLES -> guiConfig.formatButtons.singles
                BattleFormat.DOUBLES -> guiConfig.formatButtons.doubles
                BattleFormat.TRIPLES -> guiConfig.formatButtons.triples
                else -> return@forEach
            }
            val slot = formatButtonConfig.slot
            val button = createQueueItemWithValidation(format, isInQueue, currentFormat)
            setItem(slot, button) { handleQueueClick(format) }
        }

        // Bottom row buttons (configurable via buttons.*.slot and GuiButtonConfig)
        setItem(guiConfig.buttons.blacklist.slot, createButtonFromConfig(guiConfig.buttons.blacklist)) {
            SoundUtil.playBlacklistView(player)
            allowClose()
            close(player)
            BlacklistGui(player).open()
        }

        setItem(guiConfig.buttons.leaderboard.slot, createButtonFromConfig(guiConfig.buttons.leaderboard)) {
            SoundUtil.playLeaderboardOpen(player)
            allowClose()
            close(player)
            LeaderboardGui(player).open()
        }

        // Cosmetic battle-effect shop (SCC). Hidden entirely when cosmetics are disabled.
        val cosmeticsConfig = guiConfig.buttons.cosmetics
        if (cosmeticsConfig.enabled && ServiceLocator.config.cosmetics.enabled) {
            setItem(cosmeticsConfig.slot, createButtonFromConfig(cosmeticsConfig)) {
                SoundUtil.playButtonClick(player)
                allowClose()
                close(player)
                CosmeticsGui(player).open()
            }
        }

        // Reward catalog ("what can I earn") — now a top-level entry instead of being buried two
        // clicks deep inside the pending-rewards mailbox, where players never found it.
        val progressionConfig = guiConfig.buttons.progression
        if (progressionConfig.enabled) {
            setItem(progressionConfig.slot, createButtonFromConfig(progressionConfig)) {
                SoundUtil.playButtonClick(player)
                allowClose()
                close(player)
                RewardGui(player).open()
            }
        }

        // Pending-rewards mailbox. The unclaimed count + glint are filled in by the async loader so
        // players can see they have something to claim WITHOUT opening it.
        setItem(guiConfig.buttons.rewards.slot, createPendingRewardsButton(null)) {
            SoundUtil.playButtonClick(player)
            allowClose()
            close(player)
            PendingRewardsGui(player).open()
        }
        loadPendingRewardsCountAsync()
    }

    /**
     * Build the pending-rewards (mailbox) button.
     * @param pendingCount unclaimed reward count, or null while the async load is in flight.
     */
    private fun createPendingRewardsButton(pendingCount: Int?): ItemStack {
        val cfg = guiConfig.buttons.rewards
        val stack = createButtonFromConfig(cfg)

        val lore = mutableListOf<Text>()
        cfg.lore.forEach { lore.add(LangService.getText(it)) }
        when {
            pendingCount == null -> lore.add(LangService.getText("player_info_loading"))
            pendingCount > 0 -> {
                lore.add(Text.literal(""))
                lore.add(LangService.getText("ranked_gui_rewards_pending_count",
                    "{pending_count}" to pendingCount.toString()))
                // Glint makes an unclaimed reward impossible to miss at a glance.
                stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
            }
            else -> {
                lore.add(Text.literal(""))
                lore.add(LangService.getText("ranked_gui_rewards_none_pending"))
            }
        }
        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    /**
     * Load the unclaimed reward count off the main thread (JDBC) and repopulate the mailbox button
     * on the server thread. Mirrors [loadPlayerStatsAsync] — opening the GUI must never block a tick.
     */
    private fun loadPendingRewardsCountAsync() {
        guiScope.launch(Dispatchers.IO) {
            val count = try {
                ServiceLocator.rewardManager?.getPendingRewards(player.uuid)?.size ?: 0
            } catch (e: Exception) {
                com.gashi.cobbleranked.CobbleRankedMod.logger.error(
                    "[RankedGui] Failed to load pending reward count (player=${player.uuid}): ${e.message}", e
                )
                return@launch
            }
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                setItem(guiConfig.buttons.rewards.slot, createPendingRewardsButton(count)) {
                    SoundUtil.playButtonClick(player)
                    allowClose()
                    close(player)
                    PendingRewardsGui(player).open()
                }
            }
        }
    }

    private fun createQueueItemWithValidation(format: BattleFormat, isInQueue: Boolean, currentFormat: BattleFormat?): ItemStack {
        val queueSize = ServiceLocator.queueManager.getQueueSize(format)
        val inThisQueue = currentFormat == format
        val inOtherQueue = isInQueue && !inThisQueue

        // Get format button config
        val formatButtonConfig = when (format) {
            BattleFormat.SINGLES -> guiConfig.formatButtons.singles
            BattleFormat.DOUBLES -> guiConfig.formatButtons.doubles
            BattleFormat.TRIPLES -> guiConfig.formatButtons.triples
            else -> guiConfig.formatButtons.singles
        }

        // Use barrier block if player is in a different queue, otherwise use configured material
        val stack = if (inOtherQueue) {
            ItemStack(Items.BARRIER)
        } else {
            createItemFromMaterial(formatButtonConfig.material)
        }

        // Apply custom model data if configured
        formatButtonConfig.customModelData?.let { cmd ->
            if (cmd > 0) {
                stack.set(net.minecraft.component.DataComponentTypes.CUSTOM_MODEL_DATA,
                    net.minecraft.component.type.CustomModelDataComponent(cmd))
            }
        }
        val title = when {
            inThisQueue -> LangService.getColored("ranked_gui_format_in_queue", "{battle_format}" to format.displayName)
            inOtherQueue -> LangService.getColored("ranked_gui_format_title", "{battle_format}" to format.displayName)
            else -> LangService.getColored("ranked_gui_format_title", "{battle_format}" to format.displayName)
        }
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(title))

        val lore = mutableListOf<Text>()
        lore.add(Text.literal(LangService.getColored("ranked_gui_team_size", "{team_size}" to format.getEffectiveTeamSize().toString())))
        lore.add(Text.literal(LangService.getColored("ranked_gui_select_count", "{select_count}" to format.getEffectiveSelectCount().toString())))
        lore.add(Text.literal(""))
        lore.add(Text.literal(LangService.getColored("ranked_gui_in_queue_count", "{queue_size}" to queueSize.toString())))

        // Validation preview (only show when not in other queue)
        if (!inOtherQueue) {
            val party = Cobblemon.storage.getParty(player)
            val hasFainted = party.any { it.currentHealth <= 0 }
            val partySize = party.count()

            if (partySize == 0) {
                lore.add(Text.literal(""))
                lore.add(LangService.getText("ranked_gui_no_pokemon"))
            } else if (partySize < format.getEffectiveTeamSize()) {
                lore.add(Text.literal(""))
                lore.add(LangService.getText("ranked_gui_need_pokemon", "{required_count}" to format.getEffectiveTeamSize().toString()))
                lore.add(LangService.getText("ranked_gui_have_pokemon", "{current_count}" to partySize.toString()))
            } else if (hasFainted) {
                lore.add(Text.literal(""))
                lore.add(LangService.getText("ranked_gui_fainted_pokemon"))
            }
        }

        lore.add(Text.literal(""))
        when {
            inThisQueue -> lore.add(LangService.getText("ranked_gui_click_leave"))
            inOtherQueue -> lore.add(LangService.getText("ranked_gui_already_in_queue"))
            else -> lore.add(LangService.getText("ranked_gui_click_join"))
        }

        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    /**
     * Build the player-info item.
     *
     * @param statsByFormat per-format stats already loaded off-thread, or null while the
     * async load is still in flight (renders a "loading" placeholder instead of blocking).
     */
    private fun createMultiFormatStatsItem(statsByFormat: Map<BattleFormat, FormatStats?>?): ItemStack {
        val displayConfig = guiConfig.playerInfoDisplay
        val stack = createItemFromMaterial(displayConfig.material, displayConfig.customModelData)
        stack.set(DataComponentTypes.PROFILE, ProfileComponent(player.gameProfile))
        stack.set(DataComponentTypes.CUSTOM_NAME, LangService.getText("player_info_title",
            "{player_name}" to player.name.string))

        val lore = mutableListOf<Text>()
        lore.add(Text.literal(LangService.getColored("common_separator_long")))

        val enabledFormats = BattleFormat.enabledFormats()
            .filter { !it.isRandomBattle }

        if (statsByFormat == null) {
            // Stats not loaded yet — show a non-blocking loading line. The async loader
            // will repopulate this slot with real numbers as soon as the DB query returns.
            lore.add(Text.literal(""))
            lore.add(LangService.getText("player_info_loading"))
        } else {
            enabledFormats.forEach { format ->
                val stats = statsByFormat[format]
                val elo = stats?.elo ?: FormatStats.DEFAULT_ELO
                val wins = stats?.wins ?: 0
                val matches = stats?.matches ?: 0
                val losses = matches - wins
                val winRate = if (matches > 0) (wins * 100 / matches) else 0

                lore.add(Text.literal(""))
                lore.add(LangService.getText("player_info_format_header", "{battle_format}" to format.displayName))
                lore.add(LangService.getText("player_info_elo", "{stats_elo}" to elo.toString()))
                lore.add(LangService.getText("player_info_record",
                    "{stats_wins}" to wins.toString(),
                    "{stats_losses}" to losses.toString(),
                    "{stats_winrate}" to winRate.toString()))
            }

            // Next-rank teaser: gives players a concrete target and nudges them toward the reward
            // catalog, instead of leaving progression invisible.
            val bestElo = enabledFormats.mapNotNull { statsByFormat[it]?.elo }.maxOrNull()
                ?: FormatStats.DEFAULT_ELO
            val nextTier = RankTier.entries.firstOrNull { it.minElo > bestElo }
            if (nextTier != null) {
                lore.add(Text.literal(""))
                lore.add(LangService.getText("player_info_next_rank",
                    "{next_rank}" to nextTier.displayName,
                    "{elo_needed}" to (nextTier.minElo - bestElo).toString()))
            }
        }

        // Season info + season-end countdown so players see how long is left before ranked resets.
        val seasonManager = ServiceLocator.seasonManager
        seasonManager?.currentSeason?.let { season ->
            lore.add(Text.literal(""))
            lore.add(Text.literal(LangService.getColored("common_separator_long")))
            lore.add(LangService.getText("player_info_season_name", "{season_name}" to season.name))
            lore.add(LangService.getText("player_info_season_ends_in",
                "{season_time_remaining}" to seasonManager.getRemainingTimeFormatted()))
        }

        lore.add(Text.literal(""))
        lore.add(LangService.getText("player_info_click_refresh"))

        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    /**
     * Load this player's per-format stats off the main server thread and, once they are
     * available, repopulate the player-info slot on the main thread. Replaces the previous
     * runBlocking-at-open that stalled the server tick on JDBC.
     *
     * NOTE: only the stats READ moves async. Inventory mutation (setItem) is marshalled back
     * to the server thread, so the GUI stays consistent with the rest of the tick.
     */
    private fun loadPlayerStatsAsync() {
        val enabledFormats = BattleFormat.enabledFormats()
            .filter { !it.isRandomBattle }

        guiScope.launch(Dispatchers.IO) {
            val loaded: Map<BattleFormat, FormatStats?> = try {
                // Get seasonName: prefer SeasonManager, fall back to DB query, then default to "Unknown"
                // This handles cross-server scenarios where SeasonManager might not be fully synced
                val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
                    ?: ServiceLocator.seasonRepository.findCurrent()?.name
                    ?: "Unknown"
                enabledFormats.associateWith { format ->
                    ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
                }
            } catch (e: Exception) {
                com.gashi.cobbleranked.CobbleRankedMod.logger.error(
                    "[RankedGui] Failed to load stats for player-info item (player=${player.uuid}): ${e.message}", e
                )
                // Render defaults rather than spinning on "loading" forever.
                enabledFormats.associateWith { null }
            }

            // Marshal the inventory update back onto the server main thread.
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                setItem(guiConfig.playerInfoSlot, createMultiFormatStatsItem(loaded)) {
                    if (canRefreshStats(player.uuid)) {
                        recordRefresh(player.uuid)
                        SoundUtil.playButtonClick(player)
                        player.sendMessage(LangService.getText("player_info_refreshed"))
                        loadItems()
                    } else {
                        val remaining = getRemainingCooldown(player.uuid)
                        SoundUtil.playError(player)
                        player.sendMessage(LangService.getText("player_info_refresh_cooldown",
                            "{cooldown_seconds}" to remaining.toString()))
                    }
                }
                // Inventory mutation happened on the server thread; GenericContainerScreenHandler
                // picks up the changed slot in its per-tick sendContentUpdates (same mechanism the
                // existing click-to-refresh path relies on), so the client sees the fresh lore.
            }
        }
    }


    private fun handleQueueClick(format: BattleFormat) {
        val isInQueue = ServiceLocator.queueManager.isInQueue(player.uuid)
        val currentFormat = ServiceLocator.queueManager.getPlayerFormat(player.uuid)

        if (isInQueue && currentFormat == format) {
            ServiceLocator.queueManager.removeFromQueue(player.uuid)
            SoundUtil.playQueueLeave(player)
            // Stop queue music when leaving queue
            stopQueueMusic()
            player.sendMessage(LangService.getText("queue_left"))
            loadItems()
            return
        }

        if (isInQueue) {
            playErrorSound()
            player.sendMessage(LangService.getText("queue_already_in_format",
                "{battle_format}" to (currentFormat?.displayName ?: "")))
            return
        }

        val cursorItem = player.currentScreenHandler.cursorStack
        if (cursorItem != null && !cursorItem.isEmpty) {
            val blacklist = TeamValidator.getBlacklist(format)
            val allBannedEntries = mutableSetOf<String>()
            allBannedEntries.addAll(blacklist.inventoryItems)
            val consumables = blacklist.consumables
            if (consumables.blockAllHealingItems) allBannedEntries.addAll(consumables.blockedHealingItems)
            if (consumables.blockStatusHealingItems) allBannedEntries.addAll(consumables.blockedStatusItems)
            if (consumables.blockRevivalItems) allBannedEntries.addAll(consumables.blockedRevivalItems)
            if (allBannedEntries.isNotEmpty() && isItemBanned(cursorItem, allBannedEntries)) {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_banned_cursor_item",
                    "{item_name}" to cursorItem.name.string))
                return
            }
        }

        ServiceLocator.modScope.launch(Dispatchers.IO) {
            // Get seasonName: prefer SeasonManager, fall back to DB query
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
                ?: ServiceLocator.seasonRepository.findCurrent()?.name
                ?: "Unknown"
            // Defensive: a DB error here (e.g. a missing/locked format_stats table) must NOT
            // silently kill this coroutine and leave the player un-queued with zero feedback —
            // that manifested as "matchmaking doesn't search". Fall back to default ELO + log.
            val stats = try {
                ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
            } catch (e: Exception) {
                com.gashi.cobbleranked.CobbleRankedMod.logger.error(
                    "[RankedGui] Failed to load stats for queue join (player=${player.uuid}, format=$format, season=$seasonName): ${e.message}", e
                )
                null
            }

            val party = Cobblemon.storage.getParty(player)
            val partyList = party.toList()
            val hasFainted = partyList.any { it.currentHealth <= 0 }

            // Validate team against format rules (blacklist, species, moves, abilities, items, etc.)
            val validationResult = TeamValidator.validate(partyList, format)
            if (!validationResult.isValid) {
                val errorMessages = validationResult.errors.map { it.reason }
                ServiceLocator.server?.execute {
                    handleQueueResult(QueueResult.ValidationError(errorMessages.joinToString("\n")), format, stats)
                }
                return@launch
            }

            // Check for banned inventory items
            val bannedItems = checkBannedInventoryItems(format)

            // Check for banned trinket items (if Trinkets mod is present)
            val bannedTrinketItems = checkBannedTrinketItems(format)
            // Check for banned accessories items (if Accessories mod is present)
            val bannedAccessoriesItems = checkBannedAccessoriesItems(format)
            val allBannedItems = (bannedItems + bannedTrinketItems + bannedAccessoriesItems).distinct()

            // Quick sync check for lobby servers if in off-season state
            ServiceLocator.seasonManager?.trySyncIfOffSeason()

            val result = ServiceLocator.queueManager.addToQueue(
                playerUuid = player.uuid,
                format = format,
                stats = stats,
                hasFaintedPokemon = hasFainted,
                bannedItems = allBannedItems
            )

            ServiceLocator.server?.execute {
                handleQueueResult(result, format, stats)
            }
        }
    }

    private fun handleQueueResult(result: QueueResult, format: BattleFormat, stats: com.gashi.cobbleranked.core.model.player.FormatStats?) {
        when (result) {
            is QueueResult.Success -> {
                SoundUtil.playQueueJoin(player)
                // Play queue music
                playQueueMusic()
                player.sendMessage(LangService.getText("queue_joined", "{battle_format}" to format.displayName))

                // Broadcast queue join announcement
                broadcastQueueJoin(format, stats)

                loadItems()
            }
            is QueueResult.AlreadyInQueue -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_already_in_queue"))
            }
            is QueueResult.FleePenalty -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_flee_penalty",
                    "{remaining_seconds}" to result.remainingSeconds.toString()))
            }
            is QueueResult.MatchCooldown -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_match_cooldown",
                    "{remaining_seconds}" to result.remainingSeconds.toString()))
            }
            is QueueResult.QueueJoinCooldown -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_join_cooldown",
                    "{remaining_seconds}" to result.remainingSeconds.toString()))
            }
            is QueueResult.OffSeason -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_off_season"))
            }
            is QueueResult.FaintedPokemon -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_fainted_pokemon"))
            }
            is QueueResult.BannedItems -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_banned_items",
                    "{banned_items_list}" to result.items.joinToString(", ")))
            }
            is QueueResult.ValidationError -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_error_validation_detail", "{reason}" to result.reason))
            }
            is QueueResult.Error -> {
                playErrorSound()
                player.sendMessage(LangService.getText("queue_error_generic", "{error_message}" to result.message))
            }
        }
    }

    private fun playErrorSound() {
        SoundUtil.playError(player)
    }

    private fun broadcastQueueJoin(format: BattleFormat, stats: com.gashi.cobbleranked.core.model.player.FormatStats?) {
        val announcementConfig = config.announcements.queueJoin
        if (!announcementConfig.enabled) return

        val queueCount = ServiceLocator.queueManager.getQueueSize(format)

        // Build placeholder values based on config
        val playerName = if (announcementConfig.showPlayerName) player.name.string else "???"
        val formatName = if (announcementConfig.showFormat) format.displayName else ""
        val queueCountStr = if (announcementConfig.showQueueCount) queueCount.toString() else ""
        val tierName = if (announcementConfig.showTier) (stats?.tier?.displayName ?: "Unranked") else ""
        val eloStr = if (announcementConfig.showElo) (stats?.elo?.toString() ?: FormatStats.DEFAULT_ELO.toString()) else ""

        val message = LangService.getText("queue_join_announcement",
            "{player_name}" to playerName,
            "{battle_format}" to formatName,
            "{queue_count}" to queueCountStr,
            "{tier}" to tierName,
            "{elo}" to eloStr
        )

        ServiceLocator.server?.playerManager?.playerList?.forEach { p ->
            p.sendMessage(message, false)
        }
    }

    private fun checkBannedInventoryItems(format: BattleFormat): List<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val bannedItems = mutableListOf<String>()

        // Collect all banned entries (item IDs and tags)
        val allBannedEntries = mutableSetOf<String>()
        allBannedEntries.addAll(blacklist.inventoryItems)
        // Devices of the gimmicks this format disables (Dynamax Band, Z-Ring...), derived from the format
        // switches so the hand-written list can never drift from them again.
        allBannedEntries.addAll(com.gashi.cobbleranked.integration.cobblemon.GimmickDevices.bannedDeviceIds(format))

        val consumables = blacklist.consumables
        if (consumables.blockAllHealingItems) {
            allBannedEntries.addAll(consumables.blockedHealingItems)
        }
        if (consumables.blockStatusHealingItems) {
            allBannedEntries.addAll(consumables.blockedStatusItems)
        }
        if (consumables.blockRevivalItems) {
            allBannedEntries.addAll(consumables.blockedRevivalItems)
        }

        if (allBannedEntries.isEmpty()) return emptyList()

        // Check player's inventory
        for (slot in 0 until player.inventory.size()) {
            val stack = player.inventory.getStack(slot)
            if (stack.isEmpty) continue

            if (isItemBanned(stack, allBannedEntries)) {
                bannedItems.add(stack.name.string)
            }
        }

        return bannedItems.distinct()
    }

    /**
     * Check if an item matches any banned entry.
     * Supports both direct item IDs (e.g., "cobblemon:potion") and item tags (e.g., "#cobblemon:berries").
     */
    private fun isItemBanned(stack: ItemStack, bannedEntries: Set<String>): Boolean {
        val itemId = Registries.ITEM.getId(stack.item).toString()

        for (entry in bannedEntries) {
            if (entry.startsWith("#")) {
                // Tag entry (e.g., "#cobblemon:berries")
                val tagId = entry.substring(1)
                val identifier = Identifier.tryParse(tagId) ?: continue
                val tagKey = TagKey.of(RegistryKeys.ITEM, identifier)
                if (stack.isIn(tagKey)) {
                    return true
                }
            } else {
                // Direct item ID match
                if (entry.equals(itemId, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Check for banned items in trinket slots (if Trinkets mod is present).
     * Uses reflection to avoid hard dependency on Trinkets.
     */
    private fun checkBannedTrinketItems(format: BattleFormat): List<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val bannedItems = mutableListOf<String>()

        // Collect all banned entries (item IDs and tags)
        val allBannedEntries = mutableSetOf<String>()
        allBannedEntries.addAll(blacklist.inventoryItems)
        // Devices of the gimmicks this format disables (Dynamax Band, Z-Ring...), derived from the format
        // switches so the hand-written list can never drift from them again.
        allBannedEntries.addAll(com.gashi.cobbleranked.integration.cobblemon.GimmickDevices.bannedDeviceIds(format))

        val consumables = blacklist.consumables
        if (consumables.blockAllHealingItems) {
            allBannedEntries.addAll(consumables.blockedHealingItems)
        }
        if (consumables.blockStatusHealingItems) {
            allBannedEntries.addAll(consumables.blockedStatusItems)
        }
        if (consumables.blockRevivalItems) {
            allBannedEntries.addAll(consumables.blockedRevivalItems)
        }

        if (allBannedEntries.isEmpty()) return emptyList()

        // Try to check trinket slots using Trinkets API via reflection
        try {
            val trinketsApiClass = Class.forName("dev.emi.trinkets.api.TrinketsApi")
            val getTrinketComponentMethod = trinketsApiClass.getMethod("getTrinketComponent", net.minecraft.entity.LivingEntity::class.java)
            val optionalComponent = getTrinketComponentMethod.invoke(null, player) as? java.util.Optional<*>

            optionalComponent?.ifPresent { component ->
                // Call forEach on the TrinketComponent
                val forEachMethod = component.javaClass.getMethod("forEach", java.util.function.BiConsumer::class.java)
                forEachMethod.invoke(component, java.util.function.BiConsumer<Any, ItemStack> { _, stack ->
                    if (!stack.isEmpty && isItemBanned(stack, allBannedEntries)) {
                        bannedItems.add(stack.name.string)
                    }
                })
            }
        } catch (e: ClassNotFoundException) {
            // Trinkets mod not installed - skip trinket check
        } catch (e: Exception) {
            // Log error but don't crash
            org.slf4j.LoggerFactory.getLogger("CobbleRanked").debug("Failed to check trinket items", e)
        }

        return bannedItems.distinct()
    }

    /**
     * Check for banned items in accessories slots (if Accessories mod is present).
     * Uses reflection to avoid hard dependency on Accessories.
     */
    private fun checkBannedAccessoriesItems(format: BattleFormat): List<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val bannedItems = mutableListOf<String>()

        val allBannedEntries = mutableSetOf<String>()
        allBannedEntries.addAll(blacklist.inventoryItems)
        // Devices of the gimmicks this format disables (Dynamax Band, Z-Ring...), derived from the format
        // switches so the hand-written list can never drift from them again.
        allBannedEntries.addAll(com.gashi.cobbleranked.integration.cobblemon.GimmickDevices.bannedDeviceIds(format))

        val consumables = blacklist.consumables
        if (consumables.blockAllHealingItems) {
            allBannedEntries.addAll(consumables.blockedHealingItems)
        }
        if (consumables.blockStatusHealingItems) {
            allBannedEntries.addAll(consumables.blockedStatusItems)
        }
        if (consumables.blockRevivalItems) {
            allBannedEntries.addAll(consumables.blockedRevivalItems)
        }

        if (allBannedEntries.isEmpty()) return emptyList()

        try {
            val accessoriesCapabilityClass = Class.forName("io.wispforest.accessories.api.AccessoriesCapability")
            val getOptionallyMethod = accessoriesCapabilityClass.getMethod("getOptionally", net.minecraft.entity.LivingEntity::class.java)
            val optionalCapability = getOptionallyMethod.invoke(null, player) as? java.util.Optional<*>

            optionalCapability?.ifPresent { capability ->
                val forEachMethod = capability.javaClass.getMethod("forEach", java.util.function.BiConsumer::class.java)
                forEachMethod.invoke(capability, java.util.function.BiConsumer<Any, ItemStack> { _, stack ->
                    if (!stack.isEmpty && isItemBanned(stack, allBannedEntries)) {
                        bannedItems.add(stack.name.string)
                    }
                })
            }
        } catch (e: ClassNotFoundException) {
            // Accessories mod not installed - skip check
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger("CobbleRanked").debug("Failed to check accessories items", e)
        }

        return bannedItems.distinct()
    }

    private fun playQueueMusic() {
        val musicConfig = ServiceLocator.config.music
        if (!musicConfig.enabled) return

        val entry = musicConfig.queueMusic.randomOrNull() ?: return
        MusicService.play(player, entry.music, entry.volume, entry.pitch)
    }

    private fun stopQueueMusic() {
        val musicConfig = ServiceLocator.config.music
        if (!musicConfig.enabled) return

        MusicService.stop(player)
    }

    fun open() {
        open(player)
    }
}
