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

class CasualMissionsGui(private val player: ServerPlayerEntity) : SimpleGui(LangService.getColored("missions_gui_title"), GuiConfigLoader.getMissionsGuiConfig().rows) {

    private val guiConfig get() = GuiConfigLoader.getMissionsGuiConfig()
    // Client-side dedup; the real guard is the server-side claim CAS.
    private val claimingInProgress = ConcurrentHashMap.newKeySet<String>()

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()

        val borderConfig = guiConfig.border
        if (borderConfig.enabled) {
            val borderItem = createGuiItem(borderConfig.material, borderConfig.customModelData)
            borderItem.set(DataComponentTypes.CUSTOM_NAME, Text.literal(borderConfig.displayname))
            fillBorder(borderItem)
        }

        val config = ServiceLocator.config.missions
        if (!config.enabled) {
            setItem(guiConfig.weeklyHeaderSlot, createDisabledItem())
            setItem(guiConfig.buttons.back.slot, createBackButton()) {
                allowClose()
                close(player)
                CasualGui(player).open()
            }
            return
        }

        loadMissions()

        setItem(guiConfig.buttons.back.slot, createBackButton()) {
            allowClose()
            close(player)
            CasualGui(player).open()
        }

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
        setItem(guiConfig.dailyHeaderSlot, createGuiItem(guiConfig.dailyHeader.material).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.dailyHeader.displayname))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                LangService.getText("missions_daily_desc_2")
            )))
        })

        val dailySlots = guiConfig.dailyMissionSlots
        config.resolvedDailyMissions().take(dailySlots.size).forEachIndexed { index, mission ->
            val missionId = "daily_${mission.id}"
            val progress = allProgress[missionId]
            val item = createMissionItem(mission, progress)
            setItem(dailySlots[index], item) {
                handleMissionClick(missionId)
            }
        }

        setItem(guiConfig.weeklyHeaderSlot, createGuiItem(guiConfig.weeklyHeader.material).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.weeklyHeader.displayname))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                LangService.getText("missions_weekly_desc_2")
            )))
        })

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
        val item = if (mission.displayItem != null) {
            createGuiItem(mission.displayItem.material, mission.displayItem.customModelData)
        } else {
            createGuiItem(statusConfig.material, statusConfig.customModelData)
        }

        val titleText = mission.displayItem?.name?.takeIf { it.isNotEmpty() }
            ?.let { LangService.parseText(it) }
            ?: LangService.parseText(mission.displayName)
        item.set(DataComponentTypes.CUSTOM_NAME, titleText)

        val lore = mutableListOf<Text>()
        if (mission.displayItem?.lore?.isNotEmpty() == true) {
            mission.displayItem.lore.forEach { line ->
                lore.add(LangService.parseText(resolveMissionPlaceholders(line, mission, progress)))
            }
        } else {
            mission.description.forEach { lore.add(LangService.parseText(it)) }
            lore.add(Text.empty())

            if (claimed) {
                lore.add(LangService.getText("missions_progress_claimed"))
            } else if (completed) {
                lore.add(LangService.getText("missions_progress_completed"))
            } else {
                val percent = ((currentValue.toFloat() / mission.targetValue.toFloat()) * 100).toInt()
                val bars = (currentValue.toFloat() / mission.targetValue.toFloat() * 10).toInt()
                lore.add(LangService.getText("missions_progress_text",
                    "{mission_current}" to currentValue.toString(),
                    "{mission_target}" to mission.targetValue.toString(),
                    "{progress_percent}" to percent.toString()
                ))
                lore.add(
                    Text.empty()
                        .append(Text.literal("█".repeat(bars)).styled { it.withColor(0x7CFC8E).withItalic(false) })
                        .append(Text.literal("█".repeat(10 - bars)).styled { it.withColor(0x3A4155).withItalic(false) })
                )
            }
        }

        item.set(DataComponentTypes.LORE, LoreComponent(lore))
        return item
    }

    private fun resolveMissionPlaceholders(line: String, mission: MissionDefinition, progress: PlayerMission?): String {
        return line.replace("%title%", mission.displayName)
            .replace("%required%", mission.targetValue.toString())
            .replace("%progress%", (progress?.progress ?: 0).toString())
            .replace("%status%", when {
                progress?.claimed == true -> "claimed"
                progress?.completed == true -> "completed"
                else -> "pending"
            })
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
        item.set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.buttons.back.displayname))
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            LangService.getText("missions_back_desc")
        )))
        return item
    }

    private fun createInfoItem(): ItemStack {
        val item = createGuiItem(guiConfig.buttons.info.material)
        item.set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.buttons.info.displayname))
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            LangService.getText("missions_info_intro"),
            Text.empty(),
            LangService.getText("missions_info_daily_title"),
            LangService.getText("missions_info_daily_easy"),
            LangService.getText("missions_info_daily_reset"),
            Text.empty(),
            LangService.getText("missions_info_weekly_title"),
            LangService.getText("missions_info_weekly_bigger"),
            LangService.getText("missions_info_weekly_reset"),
            Text.empty(),
            LangService.getText("missions_info_click_claim")
        )))
        return item
    }

    private fun createDisabledItem(): ItemStack {
        val item = createGuiItem(guiConfig.buttons.disabled.material)
        item.set(DataComponentTypes.CUSTOM_NAME, LangService.getText(guiConfig.buttons.disabled.displayname))
        item.set(DataComponentTypes.LORE, LoreComponent(listOf(
            LangService.getText("missions_disabled_desc_1"),
            LangService.getText("missions_disabled_desc_2")
        )))
        return item
    }

    fun open() = open(player)
}
