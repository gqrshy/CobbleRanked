package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.Cobblemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.stats.PlayerStatsCache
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
        cleanupStaleRestrictions()
        loadItems()
    }

    private fun cleanupStaleRestrictions() {
        if (!RestrictionService.isRestricted(player.uuid)) return

        val isInQueue = ServiceLocator.queueManager.isInQueueLocal(player.uuid)
        val isInMatch = ServiceLocator.battleCoordinator.isInMatch(player.uuid)

        if (!isInQueue && !isInMatch) {
            RestrictionService.clear(player.uuid)
        }
    }

    fun loadItems() {
        clearItems()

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
        }

        val enabledFormats = BattleFormat.availableFormats()

        val isInQueue = ServiceLocator.queueManager.isInQueueLocal(player.uuid)
        val currentFormat = ServiceLocator.queueManager.getPlayerFormat(player.uuid)

        setItem(guiConfig.playerInfoSlot, createMultiFormatStatsItem()) {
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

        enabledFormats.forEach { format ->
            val formatButtonConfig = when (format) {
                BattleFormat.SINGLES -> guiConfig.formatButtons.singles
                BattleFormat.DOUBLES -> guiConfig.formatButtons.doubles
                BattleFormat.TRIPLES -> guiConfig.formatButtons.triples
                BattleFormat.RANDOM_SINGLES -> guiConfig.formatButtons.randomSingles
                BattleFormat.RANDOM_DOUBLES -> guiConfig.formatButtons.randomDoubles
                BattleFormat.RANDOM_TRIPLES -> guiConfig.formatButtons.randomTriples
            }
            val slot = formatButtonConfig.slot
            val button = createQueueItemWithValidation(format, isInQueue, currentFormat)
            setItem(slot, button) { handleQueueClick(format) }
        }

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

        setItem(guiConfig.buttons.rewards.slot, createButtonFromConfig(guiConfig.buttons.rewards)) {
            SoundUtil.playButtonClick(player)
            allowClose()
            close(player)
            RewardGui(player).open()
        }
    }

    private fun createQueueItemWithValidation(format: BattleFormat, isInQueue: Boolean, currentFormat: BattleFormat?): ItemStack {
        val queueSize = ServiceLocator.queueManager.getQueueSizeForDisplay(format, isRanked = true)
        val inThisQueue = currentFormat == format
        val inOtherQueue = isInQueue && !inThisQueue

        val formatButtonConfig = when (format) {
            BattleFormat.SINGLES -> guiConfig.formatButtons.singles
            BattleFormat.DOUBLES -> guiConfig.formatButtons.doubles
            BattleFormat.TRIPLES -> guiConfig.formatButtons.triples
            BattleFormat.RANDOM_SINGLES -> guiConfig.formatButtons.randomSingles
            BattleFormat.RANDOM_DOUBLES -> guiConfig.formatButtons.randomDoubles
            BattleFormat.RANDOM_TRIPLES -> guiConfig.formatButtons.randomTriples
        }

        val stack = when {
            inOtherQueue -> ItemStack(Items.BARRIER)
            inThisQueue -> createItemFromMaterial("cobblemon:slate_ball")
            else -> createItemFromMaterial(formatButtonConfig.material)
        }

        formatButtonConfig.customModelData?.let { cmd ->
            if (cmd > 0) {
                stack.set(net.minecraft.component.DataComponentTypes.CUSTOM_MODEL_DATA,
                    net.minecraft.component.type.CustomModelDataComponent(cmd))
            }
        }
        val title = when {
            inThisQueue -> LangService.getText("ranked_gui_format_in_queue", "{battle_format}" to format.displayName)
            inOtherQueue -> LangService.getText("ranked_gui_format_title", "{battle_format}" to format.displayName)
            else -> LangService.getText("ranked_gui_format_title", "{battle_format}" to format.displayName)
        }
        stack.set(DataComponentTypes.CUSTOM_NAME, title)

        val lore = mutableListOf<Text>()
        lore.add(LangService.getText("ranked_gui_team_size", "{team_size}" to format.getEffectiveTeamSize().toString()))
        lore.add(LangService.getText("ranked_gui_select_count", "{select_count}" to format.getEffectiveSelectCount().toString()))
        lore.add(LangService.getText("common_separator"))
        lore.add(LangService.getText("ranked_gui_in_queue_count", "{queue_size}" to queueSize.toString()))

        if (!inOtherQueue) {
            val party = Cobblemon.storage.getParty(player)
            val hasFainted = party.any { it.currentHealth <= 0 }
            val partySize = party.count()

            if (partySize == 0) {
                lore.add(LangService.getText("common_separator"))
                lore.add(LangService.getText("ranked_gui_no_pokemon"))
            } else if (partySize < format.getEffectiveTeamSize()) {
                lore.add(LangService.getText("common_separator"))
                lore.add(LangService.getText("ranked_gui_need_pokemon", "{required_count}" to format.getEffectiveTeamSize().toString()))
                lore.add(LangService.getText("ranked_gui_have_pokemon", "{current_count}" to partySize.toString()))
            } else if (hasFainted) {
                lore.add(LangService.getText("common_separator"))
                lore.add(LangService.getText("ranked_gui_fainted_pokemon"))
            }
        }

        lore.add(LangService.getText("common_separator"))
        when {
            inThisQueue -> lore.add(LangService.getText("ranked_gui_click_leave"))
            inOtherQueue -> lore.add(LangService.getText("ranked_gui_already_in_queue"))
            else -> lore.add(LangService.getText("ranked_gui_click_join"))
        }

        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    private fun createMultiFormatStatsItem(): ItemStack {
        val displayConfig = guiConfig.playerInfoDisplay
        val stack = createItemFromMaterial(displayConfig.material, displayConfig.customModelData)
        stack.set(DataComponentTypes.PROFILE, ProfileComponent(player.gameProfile))
        stack.set(DataComponentTypes.CUSTOM_NAME, LangService.getText("player_info_title",
            "{player_name}" to player.name.string))

        val lore = mutableListOf<Text>()
        lore.add(LangService.getText("common_separator_long"))

        val enabledFormats = BattleFormat.availableFormats()

        val cached = PlayerStatsCache.get(player.uuid)
        if (cached != null) {
            enabledFormats.forEach { format ->
                val stats = cached.byFormat[format]
                val elo = stats?.elo ?: FormatStats.startingElo()
                val wins = stats?.wins ?: 0
                val matches = stats?.matches ?: 0
                val losses = matches - wins
                val winRate = if (matches > 0) (wins * 100 / matches) else 0

                lore.add(LangService.getText("common_separator"))
                lore.add(LangService.getText("player_info_format_header", "{battle_format}" to format.displayName))
                lore.add(LangService.getText("player_info_elo", "{stats_elo}" to elo.toString()))
                lore.add(LangService.getText("player_info_record",
                    "{stats_wins}" to wins.toString(),
                    "{stats_losses}" to losses.toString(),
                    "{stats_winrate}" to winRate.toString()))
            }
        } else {
            lore.add(LangService.getText("player_info_loading"))
            PlayerStatsCache.requestLoad(player.uuid) { loadItems() }
        }

        ServiceLocator.seasonManager?.currentSeason?.let { season ->
            lore.add(LangService.getText("common_separator"))
            lore.add(LangService.getText("common_separator_long"))
            lore.add(LangService.getText("player_info_season_name", "{season_name}" to season.name))
        }

        lore.add(LangService.getText("common_separator"))
        lore.add(LangService.getText("player_info_click_refresh"))

        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }


    private fun handleQueueClick(format: BattleFormat) {
        val isInQueue = ServiceLocator.queueManager.isInQueueLocal(player.uuid)
        val currentFormat = ServiceLocator.queueManager.getPlayerFormat(player.uuid)

        if (isInQueue && currentFormat == format) {
            ServiceLocator.queueManager.removeFromQueue(player.uuid)
            SoundUtil.playQueueLeave(player)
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
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
                ?: ServiceLocator.seasonRepository.findCurrent()?.name
                ?: "Unknown"
            val stats = ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)

            val party = Cobblemon.storage.getParty(player)
            val partyList = party.toList()
            val hasFainted = partyList.any { it.currentHealth <= 0 }

            val validationResult = TeamValidator.validate(partyList, format)
            if (!validationResult.isValid) {
                val errorMessages = validationResult.errors.map { it.reason }
                ServiceLocator.server?.execute {
                    handleQueueResult(QueueResult.ValidationError(errorMessages.joinToString("\n")), format, stats)
                }
                return@launch
            }

            val bannedItems = checkBannedInventoryItems(format)

            val bannedTrinketItems = checkBannedTrinketItems(format)
            val bannedAccessoriesItems = checkBannedAccessoriesItems(format)
            val allBannedItems = (bannedItems + bannedTrinketItems + bannedAccessoriesItems).distinct()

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
                playQueueMusic()
                player.sendMessage(LangService.getText("queue_joined", "{battle_format}" to format.displayName))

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

        val queueCount = ServiceLocator.queueManager.getQueueSizeForDisplay(format, isRanked = true)

        val playerName = if (announcementConfig.showPlayerName) player.name.string else "???"
        val formatName = if (announcementConfig.showFormat) format.displayName else ""
        val queueCountStr = if (announcementConfig.showQueueCount) queueCount.toString() else ""
        val tierName = if (announcementConfig.showTier) (stats?.tier?.displayName ?: "Unranked") else ""
        val eloStr = if (announcementConfig.showElo) (stats?.elo?.toString() ?: FormatStats.startingElo().toString()) else ""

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

        val allBannedEntries = mutableSetOf<String>()
        allBannedEntries.addAll(blacklist.inventoryItems)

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

        for (slot in 0 until player.inventory.size()) {
            val stack = player.inventory.getStack(slot)
            if (stack.isEmpty) continue

            if (isItemBanned(stack, allBannedEntries)) {
                bannedItems.add(stack.name.string)
            }
        }

        return bannedItems.distinct()
    }

    private fun isItemBanned(stack: ItemStack, bannedEntries: Set<String>): Boolean {
        val itemId = Registries.ITEM.getId(stack.item).toString()

        for (entry in bannedEntries) {
            if (entry.startsWith("#")) {
                val tagId = entry.substring(1)
                val identifier = Identifier.tryParse(tagId) ?: continue
                val tagKey = TagKey.of(RegistryKeys.ITEM, identifier)
                if (stack.isIn(tagKey)) {
                    return true
                }
            } else {
                if (entry.equals(itemId, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    // Reflective scan of Trinkets slots (avoids a hard dependency on Trinkets).
    private fun checkBannedTrinketItems(format: BattleFormat): List<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val bannedItems = mutableListOf<String>()

        val allBannedEntries = mutableSetOf<String>()
        allBannedEntries.addAll(blacklist.inventoryItems)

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
            val trinketsApiClass = Class.forName("dev.emi.trinkets.api.TrinketsApi")
            val getTrinketComponentMethod = trinketsApiClass.getMethod("getTrinketComponent", net.minecraft.entity.LivingEntity::class.java)
            val optionalComponent = getTrinketComponentMethod.invoke(null, player) as? java.util.Optional<*>

            optionalComponent?.ifPresent { component ->
                val forEachMethod = component.javaClass.getMethod("forEach", java.util.function.BiConsumer::class.java)
                forEachMethod.invoke(component, java.util.function.BiConsumer<Any, ItemStack> { _, stack ->
                    if (!stack.isEmpty && isItemBanned(stack, allBannedEntries)) {
                        bannedItems.add(stack.name.string)
                    }
                })
            }
        } catch (e: ClassNotFoundException) {
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger("CobbleRanked").debug("Failed to check trinket items", e)
        }

        return bannedItems.distinct()
    }

    // Reflective scan of Accessories slots (avoids a hard dependency on Accessories).
    private fun checkBannedAccessoriesItems(format: BattleFormat): List<String> {
        val blacklist = TeamValidator.getBlacklist(format)
        val bannedItems = mutableListOf<String>()

        val allBannedEntries = mutableSetOf<String>()
        allBannedEntries.addAll(blacklist.inventoryItems)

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
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger("CobbleRanked").debug("Failed to check accessories items", e)
        }

        return bannedItems.distinct()
    }

    private fun playQueueMusic() {
        val musicConfig = ServiceLocator.config.sounds.music
        if (!musicConfig.enabled) return

        val entry = musicConfig.queueMusic.randomOrNull() ?: return
        MusicService.play(player, entry.music, entry.volume, entry.pitch)
    }

    private fun stopQueueMusic() {
        val musicConfig = ServiceLocator.config.sounds.music
        if (!musicConfig.enabled) return

        MusicService.stop(player)
    }

    fun open() {
        open(player)
    }
}
