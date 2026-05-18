package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.mission.MilestoneType
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createButtonFromConfig
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.text.Text
import java.util.concurrent.ConcurrentHashMap

/**
 * Reward GUI showing season rewards and format-specific milestone rewards.
 */
class RewardGui(
    private val player: ServerPlayerEntity,
    private var format: BattleFormat = BattleFormat.SINGLES
) : SimpleGui(LangService.getColored("reward_gui_title", "{format_name}" to format.displayName), GuiConfigLoader.getRewardGuiConfig().rows) {

    companion object {
        private val SUPPORTED_FORMATS get() = BattleFormat.enabledFormats()
    }

    private val claimingInProgress = ConcurrentHashMap.newKeySet<String>()
    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getRewardGuiConfig()

    // Slots from config
    private val seasonSlots get() = guiConfig.seasonSlots
    private val milestoneSlots get() = guiConfig.milestoneSlots

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()

        val borderConfig = guiConfig.border
        if (borderConfig.enabled) {
            val borderMaterial = try {
                val id = if (borderConfig.material.contains(":")) {
                    net.minecraft.util.Identifier.of(borderConfig.material.split(":")[0], borderConfig.material.split(":")[1])
                } else {
                    net.minecraft.util.Identifier.of("minecraft", borderConfig.material.lowercase())
                }
                net.minecraft.registry.Registries.ITEM.getOrEmpty(id).orElse(Items.GRAY_STAINED_GLASS_PANE)
            } catch (_: Exception) { Items.GRAY_STAINED_GLASS_PANE }
            val borderItem = ItemStack(borderMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(borderConfig.displayname))
                borderConfig.customModelData?.let { cmd ->
                    if (cmd > 0) set(DataComponentTypes.CUSTOM_MODEL_DATA, net.minecraft.component.type.CustomModelDataComponent(cmd))
                }
            }
            fillBorder(borderItem)
        } else {
            fillBorder(ItemStack(Items.GRAY_STAINED_GLASS_PANE).apply { set(DataComponentTypes.CUSTOM_NAME, Text.empty()) })
        }

        loadSeasonRewards()
        loadMilestoneRewards()

        val headerConfig = guiConfig.seasonHeaderDisplay
        val headerItem = createItemFromMaterial(headerConfig.material, headerConfig.customModelData)
        setItem(guiConfig.seasonHeaderSlot, headerItem.apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("reward_gui_header_title", "{format_name}" to format.displayName)))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("reward_gui_header_separator")),
                Text.empty(),
                Text.literal(LangService.getColored("reward_gui_season_header")),
                Text.literal(LangService.getColored("reward_gui_season_desc_1")),
                Text.literal(LangService.getColored("reward_gui_season_desc_2")),
                Text.empty(),
                Text.literal(LangService.getColored("reward_gui_milestone_header")),
                Text.literal(LangService.getColored("reward_gui_milestone_desc")),
                Text.literal(LangService.getColored("reward_gui_milestone_click_hint")),
                Text.empty(),
                Text.literal(LangService.getColored("reward_gui_header_separator"))
            )))
        })

        // Format toggle (configurable slot)
        setItem(guiConfig.buttons.formatToggle.slot, createFormatToggle()) {
            toggleFormat()
        }

        // Rank rewards button (only if enabled in config)
        val rewardConfig = ServiceLocator.config.rewards
        if (rewardConfig.rankRewardsEnabled) {
            setItem(guiConfig.buttons.rankRewards.slot, createButtonFromConfig(guiConfig.buttons.rankRewards)) {
                SoundUtil.playButtonClick(player)
                allowClose()
                close(player)
                RankRewardGui(player, format).open()
            }
        }

        // Back button (configurable slot)
        setItem(guiConfig.buttons.back.slot, createBackButton()) {
            allowClose()
            close(player)
            RankedGui(player).open()
        }
    }

    private fun loadSeasonRewards() {
        val rewards = ServiceLocator.config.rewards.getSeasonRewardsForFormat(format)

        rewards.take(seasonSlots.size).forEachIndexed { index, reward ->
            val slot = seasonSlots[index]

            // Use displayItem from config or fallback to GOLD_INGOT
            val item = try {
                val itemId = reward.displayItem
                val identifier = if (itemId.contains(":")) {
                    net.minecraft.util.Identifier.of(itemId.split(":")[0], itemId.split(":")[1])
                } else {
                    net.minecraft.util.Identifier.of("minecraft", itemId)
                }
                val entry = net.minecraft.registry.Registries.ITEM.getOrEmpty(identifier)
                if (entry.isPresent) ItemStack(entry.get()) else ItemStack(Items.GOLD_INGOT)
            } catch (e: Exception) {
                ItemStack(Items.GOLD_INGOT)
            }

            // Set custom model data if specified
            if (reward.customModelData > 0) {
                item.set(DataComponentTypes.CUSTOM_MODEL_DATA,
                    net.minecraft.component.type.CustomModelDataComponent(reward.customModelData))
            }

            // Build lore from config (NOT commands)
            val loreLines = mutableListOf<Text>()
            loreLines.add(Text.literal(LangService.getColored("reward_gui_header_separator")))
            loreLines.add(Text.literal(LangService.getColored("reward_target_rank", "{reward_rank}" to reward.rankRange)))
            loreLines.add(Text.empty())

            // Show reward descriptions from lore config (human-readable)
            if (reward.lore.isNotEmpty()) {
                reward.lore.forEach { line ->
                    loreLines.add(Text.literal(line.replace("&", "§")))
                }
            }

            loreLines.add(Text.empty())
            loreLines.add(Text.literal(LangService.getColored("reward_gui_header_separator")))
            loreLines.add(Text.literal(LangService.getColored("reward_gui_season_awarded")))

            item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(reward.displayName.replace("&", "§")))
            item.set(DataComponentTypes.LORE, LoreComponent(loreLines))

            setItem(slot, item)
        }
    }

    private fun loadMilestoneRewards() {
        val milestones = ServiceLocator.config.rewards.getMilestonesForFormat(format)

        guiScope.launch {
            val claimedSet = try {
                ServiceLocator.missionRepository.getClaimedMilestones(player.uuid)
            } catch (e: Exception) {
                emptySet<String>()
            }

            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
                ?: run {
                    CobbleRankedMod.logger.warn("[RewardGui] No active season, milestones will show 0 progress")
                    null
                }
            val stats = if (seasonName != null) {
                ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
            } else null
            val currentMatches = stats?.matches ?: 0
            val currentWins = stats?.wins ?: 0
            val rewardConfig = ServiceLocator.config.rewards
            val currentElo = if (rewardConfig.rankRewardsUseHighestElo) {
                stats?.highestElo ?: 1000
            } else {
                stats?.elo ?: 1000
            }

            ServiceLocator.server?.execute {
                milestones.take(milestoneSlots.size).forEachIndexed { index, milestone ->
                    val slot = milestoneSlots[index]
                    val isClaimed = claimedSet.contains(milestone.id)

                    val currentProgress = when (milestone.type) {
                        MilestoneType.MATCHES -> currentMatches
                        MilestoneType.WINS -> currentWins
                        MilestoneType.ELO -> currentElo
                    }
                    val isCompleted = currentProgress >= milestone.requirement
                    val canClaim = isCompleted && !isClaimed

                    val displayName = milestone.displayName.replace("&", "§")
                    val item = when {
                        isClaimed -> ItemStack(Items.LIME_DYE).apply {
                            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("milestone_name_claimed_prefix") + displayName))
                        }
                        canClaim -> ItemStack(Items.EMERALD).apply {
                            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("milestone_name_claimable_prefix") + displayName))
                            set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
                        }
                        else -> ItemStack(Items.GRAY_DYE).apply {
                            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("milestone_name_locked_prefix") + displayName))
                        }
                    }

                    val progressText = when (milestone.type) {
                        MilestoneType.ELO -> LangService.getColored("milestone_progress_elo", "{current_progress}" to currentProgress.toString(), "{milestone_requirement}" to milestone.requirement.toString())
                        MilestoneType.WINS -> LangService.getColored("milestone_progress_wins", "{current_progress}" to currentProgress.toString(), "{milestone_requirement}" to milestone.requirement.toString())
                        MilestoneType.MATCHES -> LangService.getColored("milestone_progress_matches", "{current_progress}" to currentProgress.toString(), "{milestone_requirement}" to milestone.requirement.toString())
                    }

                    val lore = mutableListOf<Text>()
                    milestone.lore.forEach { lore.add(Text.literal(it.replace("&", "§"))) }
                    lore.add(Text.empty())
                    lore.add(Text.literal(progressText))

                    // Progress bar
                    if (!isClaimed) {
                        val bars = ((currentProgress.toFloat() / milestone.requirement.toFloat()) * 10).toInt().coerceIn(0, 10)
                        val filledColor = LangService.getColored("milestone_progress_bar_filled")
                        val emptyColor = LangService.getColored("milestone_progress_bar_empty")
                        lore.add(Text.literal("$filledColor${"█".repeat(bars)}$emptyColor${"█".repeat(10 - bars)}"))
                    }

                    lore.add(Text.empty())

                    if (isClaimed) {
                        lore.add(Text.literal(LangService.getColored("milestone_already_claimed")))
                    } else if (canClaim) {
                        lore.add(Text.literal(LangService.getColored("milestone_click_to_claim_now")))
                    } else {
                        lore.add(Text.literal(LangService.getColored("milestone_complete_to_unlock")))
                    }

                    item.set(DataComponentTypes.LORE, LoreComponent(lore))

                    setItem(slot, item) {
                        if (canClaim) {
                            claimMilestone(milestone.id)
                        }
                    }
                }
            }
        }
    }

    private fun claimMilestone(milestoneId: String) {
        val claimKey = "${player.uuid}:$milestoneId"
        if (!claimingInProgress.add(claimKey)) {
            player.sendMessage(LangService.getText("reward_processing"))
            return
        }

        guiScope.launch {
            try {
                val success = ServiceLocator.rewardManager.claimMilestone(player, format, milestoneId)
                ServiceLocator.server?.execute {
                    if (success) {
                        SoundUtil.playRewardClaim(player)
                        player.sendMessage(LangService.getText("reward_claimed"))
                        loadItems()
                    } else {
                        SoundUtil.playError(player)
                    }
                }
            } finally {
                claimingInProgress.remove(claimKey)
            }
        }
    }

    private fun createBackButton(): ItemStack {
        return createButtonFromConfig(guiConfig.buttons.back)
    }

    private fun createFormatToggle(): ItemStack {
        val toggleConfig = guiConfig.buttons.formatToggle
        return createItemFromMaterial(toggleConfig.material, toggleConfig.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("reward_format_toggle", "{battle_format}" to format.name)))
            val lore = SUPPORTED_FORMATS.map { f ->
                val prefix = if (f == format) LangService.getColored("gui_selector_current") else LangService.getColored("gui_selector_other")
                Text.literal("$prefix${f.name}")
            } + listOf(Text.empty(), Text.literal(LangService.getColored("reward_format_toggle_lore_click")))
            set(DataComponentTypes.LORE, LoreComponent(lore))
        }
    }

    private fun toggleFormat() {
        val formats = SUPPORTED_FORMATS
        if (formats.isEmpty()) return
        val currentIndex = formats.indexOf(format).coerceAtLeast(0)
        val newFormat = formats[(currentIndex + 1) % formats.size]
        SoundUtil.playButtonClick(player)

        allowClose()
        close(player)
        RewardGui(player, newFormat).open()
    }

    fun open() {
        open(player)
    }
}
