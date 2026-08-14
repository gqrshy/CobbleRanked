package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.Cobblemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.queue.QueueResult
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createButtonFromConfig
import com.gashi.cobbleranked.feature.validation.TeamValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.text.Text

class CasualGui(private val player: ServerPlayerEntity) : SimpleGui(LangService.getColored("casual_gui_title"), GuiConfigLoader.getCasualGuiConfig().rows) {

    private val guiConfig get() = GuiConfigLoader.getCasualGuiConfig()
    private var isProcessing = false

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
                    net.minecraft.util.Identifier.of(borderConfig.material.split(":")[0], borderConfig.material.split(":")[1])
                } else {
                    net.minecraft.util.Identifier.of("minecraft", borderConfig.material.lowercase())
                }
                net.minecraft.registry.Registries.ITEM.getOrEmpty(id).orElse(Items.LIME_STAINED_GLASS_PANE)
            } catch (_: Exception) { Items.LIME_STAINED_GLASS_PANE }
            val borderItem = ItemStack(borderMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(borderConfig.displayname))
                borderConfig.customModelData?.let { cmd ->
                    if (cmd > 0) set(DataComponentTypes.CUSTOM_MODEL_DATA, net.minecraft.component.type.CustomModelDataComponent(cmd))
                }
            }
            fillBorder(borderItem)
        }

        val enabledFormats = BattleFormat.availableFormats()

        val isInQueue = ServiceLocator.queueManager.isInQueueLocal(player.uuid)
        val currentFormat = ServiceLocator.queueManager.getPlayerFormat(player.uuid)

        val formatSlots = guiConfig.formatSlots
        enabledFormats.take(formatSlots.size).forEachIndexed { index, format ->
            val buttonCfg = when (format) {
                BattleFormat.SINGLES -> guiConfig.formatButtons.singles
                BattleFormat.DOUBLES -> guiConfig.formatButtons.doubles
                BattleFormat.TRIPLES -> guiConfig.formatButtons.triples
                BattleFormat.RANDOM_SINGLES -> guiConfig.formatButtons.randomSingles
                BattleFormat.RANDOM_DOUBLES -> guiConfig.formatButtons.randomDoubles
                BattleFormat.RANDOM_TRIPLES -> guiConfig.formatButtons.randomTriples
            }
            val slot = buttonCfg.slot ?: formatSlots.getOrNull(index) ?: return@forEachIndexed
            setItem(slot, createFormatButton(format, isInQueue, currentFormat)) {
                handleQueueClick(format)
            }
        }

        if (ServiceLocator.config.missions.enabled) {
            setItem(guiConfig.missions.slot, createButtonFromConfig(guiConfig.missions)) {
                allowClose()
                close(player)
                CasualMissionsGui(player).open()
            }
        }
    }

    private fun createFormatButton(format: BattleFormat, isInQueue: Boolean, currentFormat: BattleFormat?): ItemStack {
        val queueSize = ServiceLocator.queueManager.getQueueSizeForDisplay(format, isRanked = false)
        val inThisQueue = currentFormat == format
        val inOtherQueue = isInQueue && currentFormat != format

        val buttonConfig = when {
            inOtherQueue -> guiConfig.formatButtons.inOtherQueue
            inThisQueue -> guiConfig.formatButtons.inQueue
            else -> when (format) {
                BattleFormat.SINGLES -> guiConfig.formatButtons.singles
                BattleFormat.DOUBLES -> guiConfig.formatButtons.doubles
                BattleFormat.TRIPLES -> guiConfig.formatButtons.triples
                BattleFormat.RANDOM_SINGLES -> guiConfig.formatButtons.randomSingles
                BattleFormat.RANDOM_DOUBLES -> guiConfig.formatButtons.randomDoubles
                BattleFormat.RANDOM_TRIPLES -> guiConfig.formatButtons.randomTriples
            }
        }

        val stack = createItemFromMaterial(buttonConfig.material, buttonConfig.customModelData)

        val displayName = when {
            inThisQueue -> LangService.getText("casual_format_leave", "{battle_format}" to format.displayName)
            inOtherQueue -> LangService.getText("casual_format_other_queue", "{battle_format}" to format.displayName)
            else -> LangService.getText("casual_format_available", "{battle_format}" to format.displayName)
        }
        stack.set(DataComponentTypes.CUSTOM_NAME, displayName)

        val lore = mutableListOf<Text>()
        lore.add(LangService.getText("casual_queue_format", "{battle_format}" to format.displayName))
        lore.add(LangService.getText("casual_in_queue_count", "{queue_size}" to queueSize.toString()))
        lore.add(LangService.getText("common_separator"))
        lore.add(LangService.getText("casual_queue_no_elo"))
        lore.add(LangService.getText("casual_queue_for_fun"))
        lore.add(LangService.getText("common_separator"))

        when {
            inThisQueue -> lore.add(LangService.getText("casual_queue_leave"))
            inOtherQueue -> lore.add(LangService.getText("casual_queue_leave_first"))
            else -> lore.add(LangService.getText("casual_queue_join"))
        }

        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    private fun handleQueueClick(format: BattleFormat) {
        if (isProcessing) return
        isProcessing = true

        val isInQueue = ServiceLocator.queueManager.isInQueueLocal(player.uuid)
        val currentFormat = ServiceLocator.queueManager.getPlayerFormat(player.uuid)

        if (isInQueue && currentFormat == format) {
            ServiceLocator.queueManager.removeFromQueue(player.uuid)
            SoundUtil.playQueueLeave(player)
            player.sendMessage(LangService.getText("casual_left_queue"))
            loadItems()
            isProcessing = false
            return
        }

        if (isInQueue) {
            SoundUtil.playError(player)
            player.sendMessage(LangService.getText("casual_leave_first_error"))
            isProcessing = false
            return
        }

        ServiceLocator.modScope.launch(Dispatchers.IO) {
            try {
                val party = Cobblemon.storage.getParty(player)
                val partyList = party.toList()
                val hasFainted = partyList.any { it.currentHealth <= 0 }

                val validationResult = TeamValidator.validate(partyList, format)
                if (!validationResult.isValid) {
                    val errorMessages = validationResult.errors.map { it.reason }
                    ServiceLocator.server?.execute {
                        handleQueueResult(QueueResult.ValidationError(errorMessages.joinToString("\n")), format)
                    }
                    return@launch
                }

                val bannedItems = checkBannedInventoryItems(format)

                val result = ServiceLocator.queueManager.addToQueue(
                    playerUuid = player.uuid,
                    format = format,
                    stats = null,
                    hasFaintedPokemon = hasFainted,
                    bannedItems = bannedItems,
                    isRanked = false
                )

                ServiceLocator.server?.execute {
                    handleQueueResult(result, format)
                }
            } finally {
                ServiceLocator.server?.execute { isProcessing = false }
            }
        }
    }

    private fun handleQueueResult(result: QueueResult, format: BattleFormat) {
        when (result) {
            is QueueResult.Success -> {
                SoundUtil.playQueueJoin(player)
                player.sendMessage(LangService.getText("casual_joined_queue", "{battle_format}" to format.displayName))
                loadItems()
            }
            is QueueResult.FaintedPokemon -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_fainted_pokemon"))
            }
            is QueueResult.BannedItems -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_banned_items", "{items}" to result.items.joinToString(", ")))
            }
            is QueueResult.ValidationError -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_error_validation_detail", "{reason}" to result.reason))
            }
            is QueueResult.Error -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("casual_join_error", "{error_message}" to result.message))
            }
            is QueueResult.AlreadyInQueue -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_already_in_queue"))
            }
            is QueueResult.OffSeason -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_off_season"))
            }
            is QueueResult.FleePenalty -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_flee_penalty",
                    "{remaining_seconds}" to result.remainingSeconds.toString()))
            }
            is QueueResult.MatchCooldown -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_match_cooldown",
                    "{remaining_seconds}" to result.remainingSeconds.toString()))
            }
            is QueueResult.QueueJoinCooldown -> {
                SoundUtil.playError(player)
                player.sendMessage(LangService.getText("queue_join_cooldown",
                    "{remaining_seconds}" to result.remainingSeconds.toString()))
            }
        }
    }

    fun open() {
        open(player)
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
        val itemId = net.minecraft.registry.Registries.ITEM.getId(stack.item).toString()

        for (entry in bannedEntries) {
            if (entry.startsWith("#")) {
                val tagId = entry.substring(1)
                val identifier = net.minecraft.util.Identifier.tryParse(tagId) ?: continue
                val tagKey = net.minecraft.registry.tag.TagKey.of(net.minecraft.registry.RegistryKeys.ITEM, identifier)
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
}
