package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.config.model.RankRewardData
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.DesignSystem
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createButtonFromConfig
import com.gashi.cobbleranked.presentation.gui.createGuiItem
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text

class RankRewardGui(
    private val player: ServerPlayerEntity,
    private var format: BattleFormat = Companion.getDefaultFormat()
) : SimpleGui(LangService.getColored("rank_reward_gui_title", "{format_name}" to format.displayName), GuiConfigLoader.getRankRewardGuiConfig().rows) {

    private val guiConfig get() = GuiConfigLoader.getRankRewardGuiConfig()

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()

        if (guiConfig.border.enabled) {
            val borderItem = createGuiItem(guiConfig.border.material, guiConfig.border.customModelData)
            borderItem.set(DataComponentTypes.CUSTOM_NAME, Text.literal(guiConfig.border.displayname))
            fillBorder(borderItem)
        }

        loadRankRewards()

        val enabledFormats = Companion.getSupportedFormats()
        if (enabledFormats.size > 1) {
            setItem(guiConfig.buttons.formatToggle.slot, createFormatDisplay()) {
                val currentIndex = enabledFormats.indexOf(format)
                val newFormat = enabledFormats[(currentIndex + 1) % enabledFormats.size]
                SoundUtil.playButtonClick(player)
                allowClose()
                close(player)
                RankRewardGui(player, newFormat).open()
            }
        } else {
            setItem(guiConfig.buttons.formatToggle.slot, createFormatDisplay())
        }

        setItem(guiConfig.buttons.back.slot, createBackButton()) {
            SoundUtil.playButtonClick(player)
            allowClose()
            close(player)
            RewardGui(player, format).open()
        }
    }

    private fun loadRankRewards() {
        guiScope.launch {
            val currentSeason = ServiceLocator.seasonManager?.currentSeason?.name
                ?: run {
                    com.gashi.cobbleranked.CobbleRankedMod.logger.warn("[RankRewardGui] No active season, rank rewards will show default ELO")
                    null
                }
            val stats: FormatStats? = if (currentSeason != null) {
                try {
                    ServiceLocator.formatStatsRepository.find(player.uuid, format, currentSeason)
                } catch (_: Exception) {
                    null
                }
            } else null

            val rewardConfig = ServiceLocator.config.rewards
            val playerElo = if (rewardConfig.rankRewardsUseHighestElo) {
                stats?.highestElo ?: FormatStats.startingElo()
            } else {
                stats?.elo ?: FormatStats.startingElo()
            }

            val allTiers = RankTier.entries
            val rewardSlots = guiConfig.rewardSlots

            val claimStatusMap = mutableMapOf<String, Boolean>()
            allTiers.take(rewardSlots.size).forEach { tier ->
                val tierName = tier.name
                val rewardId = "rank_${tierName}_${currentSeason}_${player.uuid}"
                val isClaimed = try {
                    ServiceLocator.rewardRepository.isClaimed(player.uuid, rewardId)
                } catch (_: Exception) {
                    false
                }
                claimStatusMap[tierName] = isClaimed
            }

            ServiceLocator.server?.execute {
                allTiers.take(rewardSlots.size).forEachIndexed { index, tier ->
                    val slot = rewardSlots[index]
                    val tierName = tier.name
                    val hasRewards = rewardConfig.rankRewards.containsKey(tierName)
                    val isClaimed = claimStatusMap[tierName] ?: false
                    val hasReachedTier = playerElo >= tier.minElo
                    val ballItem = getBallItemForTier(tier)

                    val item = when {
                        isClaimed -> getSlateBallItem().also { stack ->
                            stack.set(DataComponentTypes.CUSTOM_NAME,
                                LangService.getText("rank_reward_name_claimed", "{tier_display}" to tier.displayName))
                        }
                        hasReachedTier && hasRewards -> ballItem.also { stack ->
                            stack.set(DataComponentTypes.CUSTOM_NAME,
                                LangService.getText("rank_reward_name_unlocked", "{tier_display}" to tier.displayName))
                            stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
                        }
                        hasReachedTier && !hasRewards -> ballItem.also { stack ->
                            stack.set(DataComponentTypes.CUSTOM_NAME,
                                LangService.getText("rank_reward_name_no_rewards", "{tier_display}" to tier.displayName))
                        }
                        else -> ballItem.also { stack ->
                            stack.set(DataComponentTypes.CUSTOM_NAME,
                                LangService.getText("rank_reward_name_locked", "{tier_display}" to tier.displayName))
                        }
                    }

                    item.set(DataComponentTypes.LORE, LoreComponent(
                        buildRankRewardLore(tier, playerElo, isClaimed, hasReachedTier, hasRewards)
                    ))
                    setItem(slot, item)
                }
            }
        }
    }

    private fun buildRankRewardLore(
        tier: RankTier,
        playerElo: Int,
        isClaimed: Boolean,
        hasReachedTier: Boolean,
        hasRewards: Boolean
    ): List<Text> {
        val lines = mutableListOf<Text>()

        lines.add(LangService.getText("reward_gui_header_separator"))
        lines.add(LangService.getText("rank_reward_tier", "{tier_display}" to tier.displayName))
        lines.add(LangService.getText("rank_reward_requirement", "{min_elo}" to tier.minElo.toString()))
        lines.add(Text.empty())

        if ((hasReachedTier || isClaimed) && hasRewards) {
            val rewardData = ServiceLocator.config.rewards.rankRewards[tier.name]
            if (rewardData != null) {
                lines.add(LangService.getText("rank_reward_rewards_header"))
                rewardData.commands.forEach { cmd ->
                    val category = when {
                        cmd.contains("exp_candy", true) || cmd.contains("rare_candy", true) -> "Items & Candies"
                        cmd.contains("economy give", true) || cmd.contains("tropimon", true) -> "Currency"
                        cmd.contains("lp user", true) || cmd.contains("luckperms", true) -> "Rank/Title"
                        else -> "Special Reward"
                    }
                    lines.add(Text.empty()
                        .append(Text.literal("\u2022 ").styled { it.withColor(0xFFFFFF).withItalic(false) })
                        .append(Text.literal(category).styled { it.withColor(0x9BA3AF).withItalic(false) }))
                }
                lines.add(Text.empty())
            }
        } else if (!hasRewards && hasReachedTier) {
            lines.add(LangService.getText("rank_reward_no_rewards_configured"))
        }

        when {
            isClaimed -> lines.add(LangService.getText("rank_reward_already_claimed"))
            hasReachedTier && hasRewards -> lines.add(LangService.getText("rank_reward_check_mail"))
            !hasRewards && hasReachedTier -> lines.add(LangService.getText("rank_reward_no_rewards"))
            else -> lines.add(LangService.getText("rank_reward_progress",
                "{current_elo}" to playerElo.toString(),
                "{target_elo}" to tier.minElo.toString()))
        }

        lines.add(Text.empty())
        lines.add(LangService.getText("reward_gui_header_separator"))
        return lines
    }

    private fun getBallItemForTier(tier: RankTier): ItemStack {
        val ballId = when (tier) {
            RankTier.POKEBALL -> "cobblemon:poke_ball"
            RankTier.GREATBALL -> "cobblemon:great_ball"
            RankTier.ULTRABALL -> "cobblemon:ultra_ball"
            RankTier.MASTERBALL -> "cobblemon:master_ball"
            RankTier.BEASTBALL -> "cobblemon:beast_ball"
            RankTier.CHERISH -> "cobblemon:cherish_ball"
        }
        return createGuiItem(ballId)
    }

    private fun getSlateBallItem(): ItemStack = createGuiItem("cobblemon:slate_ball")

    private fun createBackButton(): ItemStack = createButtonFromConfig(guiConfig.buttons.back)

    private fun createFormatDisplay(): ItemStack {
        val stack = createGuiItem(guiConfig.buttons.formatToggle.material, guiConfig.buttons.formatToggle.customModelData)
        stack.set(DataComponentTypes.CUSTOM_NAME,
            LangService.getText("rank_reward_format_toggle", "{battle_format}" to format.displayName))

        val loreLines = Companion.getSupportedFormats().map { f ->
            val prefix = if (f == format) LangService.getText("gui_selector_current") else LangService.getText("gui_selector_other")
            Text.empty().append(prefix).append(Text.literal(f.displayName).styled { it.withColor(DesignSystem.HINT_RGB).withItalic(false) })
        }
        stack.set(DataComponentTypes.LORE, LoreComponent(loreLines))
        return stack
    }

    fun open() {
        open(player)
    }

    companion object {
        fun getSupportedFormats(): List<BattleFormat> {
            return BattleFormat.enabledFormats()
        }

        fun getDefaultFormat(): BattleFormat = BattleFormat.firstEnabledOrFallback()
    }
}
