package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.mission.*
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createGuiItem
import com.gashi.cobbleranked.infrastructure.config.model.MissionConfig
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.text.Text
import java.util.concurrent.ConcurrentHashMap

/**
 * Casual missions GUI - currently disabled in v2.
 * Shows daily/weekly missions when enabled.
 */
class CasualMissionsGui(private val player: ServerPlayerEntity) : SimpleGui(LangService.getColored("missions_gui_title"), GuiConfigLoader.getMissionsGuiConfig().rows) {

    private val guiConfig get() = GuiConfigLoader.getMissionsGuiConfig()
    private val claimingInProgress = ConcurrentHashMap.newKeySet<String>()

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()
        val borderItem = createGuiItem(guiConfig.border.material, guiConfig.border.customModelData)
        borderItem.set(DataComponentTypes.CUSTOM_NAME, Text.literal(guiConfig.border.displayname))
        fillBorder(borderItem)

        val config = ServiceLocator.config.missions
        if (!config.enabled) {
            setItem(guiConfig.weeklyHeaderSlot, createDisabledItem())
            // Back button
            setItem(guiConfig.buttons.back.slot, createBackButton()) {
                allowClose()
                close(player)
                CasualGui(player).open()
            }
            return
        }

        loadMissions()

        // Back button
        setItem(guiConfig.buttons.back.slot, createBackButton()) {
            allowClose()
            close(player)
            CasualGui(player).open()
        }

        // Info button
        setItem(guiConfig.buttons.info.slot, createInfoItem())
    }

    private fun loadMissions() {
        val config = ServiceLocator.config.missions
        guiScope.launch {
            try {
                val progressMap = ServiceLocator.missionService.getAllProgress(player.uuid)
                    .associateBy { it.missionId }
                ServiceLocator.server?.execute {
                    if (!player.isRemoved) {
                        updateGuiWithProgress(config, progressMap)
                    }
                }
            } catch (_: Exception) {
                ServiceLocator.server?.execute {
                    if (!player.isRemoved) {
                        player.sendMessage(LangService.getText("missions_load_error"))
                        close(player)
                    }
                }
            }
        }
    }

    private fun updateGuiWithProgress(config: MissionConfig, allProgress: Map<String, PlayerMission>) {
        // Daily header
        setItem(guiConfig.dailyHeaderSlot, createGuiItem(guiConfig.dailyHeader.material).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.dailyHeader.displayname)))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("missions_daily_desc_2"))
            )))
        })

        // Daily missions (use resolvedDailyMissions to support both config formats)
        val dailySlots = guiConfig.dailyMissionSlots
        config.resolvedDailyMissions().take(dailySlots.size).forEachIndexed { index, mission ->
            val missionId = "daily_${mission.id}"
            val progress = allProgress[missionId]
            val item = createMissionItem(mission, progress)
            setItem(dailySlots[index], item) {
                handleMissionClick(missionId)
            }
        }

        // Weekly header
        setItem(guiConfig.weeklyHeaderSlot, createGuiItem(guiConfig.weeklyHeader.material).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.weeklyHeader.displayname)))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("missions_weekly_desc_2"))
            )))
        })

        // Weekly missions (use resolvedWeeklyMissions to support both config formats)
        val weeklySlots = guiConfig.weeklyMissionSlots
        config.resolvedWeeklyMissions().take(weeklySlots.size).forEachIndexed { index, mission ->
            val missionId = "weekly_${mission.id}"
            val progress = allProgress[missionId]
            val item = createMissionItem(mission, progress)
            setItem(weeklySlots[index], item) {
                handleMissionClick(missionId)
            }
        }
    }

    private fun createMissionItem(mission: MissionDefinition, progress: PlayerMission?): ItemStack {
        val currentValue = progress?.progress ?: 0
        val completed = progress?.completed ?: false
        val claimed = progress?.claimed ?: false

        val statusConfig = when {
            claimed -> guiConfig.missionStatus.claimed
            completed -> guiConfig.missionStatus.completed
            else -> guiConfig.missionStatus.pending
        }
        val item = createGuiItem(statusConfig.material)

        val statusColorKey = when {
            claimed -> "missions_status_color_claimed"
            completed -> "missions_status_color_completed"
            else -> "missions_status_color_pending"
        }
        val statusColor = LangService.getColored(statusColorKey)

        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal("$statusColor${mission.displayName}"))

        val lore = mutableListOf<Text>()
        val descColor = LangService.getColored("missions_description_color")
        mission.description.forEach { lore.add(Text.literal("$descColor$it")) }
        lore.add(Text.empty())

        if (claimed) {
            lore.add(Text.literal(LangService.getColored("missions_progress_claimed")))
        } else if (completed) {
            lore.add(Text.literal(LangService.getColored("missions_progress_completed")))
        } else {
            val percent = ((currentValue.toFloat() / mission.targetValue.toFloat()) * 100).toInt()
            val bars = (currentValue.toFloat() / mission.targetValue.toFloat() * 10).toInt()
            lore.add(Text.literal(LangService.getColored("missions_progress_text",
                "{mission_current}" to currentValue.toString(),
                "{mission_target}" to mission.targetValue.toString(),
                "{progress_percent}" to percent.toString()
            )))
            val filledColor = LangService.getColored("missions_progress_bar_filled")
            val emptyColor = LangService.getColored("missions_progress_bar_empty")
            lore.add(Text.literal("$filledColor${"█".repeat(bars)}$emptyColor${"█".repeat(10 - bars)}"))
        }

        item.set(DataComponentTypes.LORE, LoreComponent(lore))
        return item
    }

    private fun handleMissionClick(missionId: String) {
        val claimKey = "${player.uuid}:$missionId"
        if (!claimingInProgress.add(claimKey)) {
            player.sendMessage(LangService.getText("missions_claim_processing"))
            return
        }

        guiScope.launch {
            try {
                val success = ServiceLocator.missionService.claimMissionReward(player, missionId)
                ServiceLocator.server?.execute {
                    if (success) {
                        SoundUtil.playRewardClaim(player)
                        player.sendMessage(LangService.getText("missions_reward_claimed", "{mission_name}" to missionId))
                        loadItems()
                    } else {
                        SoundUtil.playError(player)
                        player.sendMessage(LangService.getText("missions_not_completed_error"))
                    }
                }
            } finally {
                claimingInProgress.remove(claimKey)
            }
        }
    }

    private fun createBackButton(): ItemStack {
        val item = createGuiItem(guiConfig.buttons.back.material)
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.buttons.back.displayname)))
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            Text.literal(LangService.getColored("missions_back_desc"))
        )))
        return item
    }

    private fun createInfoItem(): ItemStack {
        val item = createGuiItem(guiConfig.buttons.info.material)
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.buttons.info.displayname)))
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            Text.literal(LangService.getColored("missions_info_intro")),
            Text.empty(),
            Text.literal(LangService.getColored("missions_info_daily_title")),
            Text.literal(LangService.getColored("missions_info_daily_easy")),
            Text.literal(LangService.getColored("missions_info_daily_reset")),
            Text.empty(),
            Text.literal(LangService.getColored("missions_info_weekly_title")),
            Text.literal(LangService.getColored("missions_info_weekly_bigger")),
            Text.literal(LangService.getColored("missions_info_weekly_reset")),
            Text.empty(),
            Text.literal(LangService.getColored("missions_info_click_claim"))
        )))
        return item
    }

    private fun createDisabledItem(): ItemStack {
        val item = createGuiItem(guiConfig.buttons.disabled.material)
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored(guiConfig.buttons.disabled.displayname)))
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            Text.literal(LangService.getColored("missions_disabled_desc_1")),
            Text.literal(LangService.getColored("missions_disabled_desc_2"))
        )))
        return item
    }

    fun open() = open(player)
}
