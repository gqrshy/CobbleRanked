package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.mission.MilestoneType
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.core.repository.RewardRepository
import com.gashi.cobbleranked.infrastructure.config.model.RewardConfig
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.maillib.MailLibIntegration
import com.gashi.cobbleranked.integration.placeholder.TextPlaceholderApiIntegration
import com.gashi.cobbleranked.ServiceLocator
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

class RewardManager(
    private val rewardRepo: RewardRepository,
    @Volatile private var config: RewardConfig
) {
    /**
     * Reload reward configuration at runtime.
     */
    fun reloadConfig(newConfig: RewardConfig) {
        config = newConfig
        CobbleRankedMod.logger.info("[Rewards] Reward config reloaded")
    }
    suspend fun getPendingRewards(uuid: UUID): List<PendingReward> =
        rewardRepo.findPendingRewards(uuid)

    suspend fun claimReward(player: ServerPlayerEntity, rewardId: String): Boolean {
        // Atomic claim: returns commands only if we successfully claimed (prevents double claims)
        val commands = rewardRepo.tryClaimAndGetCommands(rewardId) ?: return false

        // Claim already committed to DB — return true even if player disconnected
        // (returning false would make the reward permanently unclaimable)
        if (player.isRemoved) return true

        // Sanitize player name to prevent command injection
        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
        val uuid = player.uuid.toString()

        ServiceLocator.server?.execute {
            commands.filter { it.isNotBlank() }.forEach { cmd ->
                var command = TextPlaceholderApiIntegration.expandPlaceholders(cmd, player)
                    .trim()
                    .removePrefix("/")
                    .replace("{player}", safeName)
                    .replace("{uuid}", uuid)

                try {
                    ServiceLocator.server?.commandManager?.executeWithPrefix(
                        ServiceLocator.server?.commandSource,
                        command
                    )
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] Failed to execute reward command: $command", e)
                }
            }
        }

        // Check player still connected before sending message
        if (!player.isRemoved) {
            player.sendMessage(LangService.getText("reward_claimed"))
        }
        return true
    }

    suspend fun addRankReward(uuid: UUID, tier: String, seasonName: String) {
        val rewardData = config.rankRewards[tier] ?: return
        if (rewardData.commands.isEmpty()) return

        val rewardId = "rank_${tier}_${seasonName}_$uuid"

        // Check if already delivered (prevents double delivery on rank up/down cycles)
        if (rewardRepo.isClaimed(uuid, rewardId)) return

        // Check ELO still qualifies for tier
        val tierMinElo = ServiceLocator.config.elo.rankTiers.find { it.name.equals(tier, ignoreCase = true) }?.minElo
        if (tierMinElo != null && tierMinElo > 0) {
            val allStats = ServiceLocator.formatStatsRepository.findAllByPlayer(uuid, seasonName)
            val useHighestElo = config.rankRewardsUseHighestElo
            val playerBestElo = allStats.maxOfOrNull {
                if (useHighestElo) it.highestElo else it.elo
            } ?: FormatStats.DEFAULT_ELO
            if (playerBestElo < tierMinElo) {
                CobbleRankedMod.logger.info("[Rewards] Skipping rank reward for $uuid (tier=$tier): player ELO $playerBestElo < tier minimum $tierMinElo")
                return
            }
        }

        // Send via MailLib (required dependency)
        val sent = MailLibIntegration.sendRankReward(
            recipientUuid = uuid,
            tier = tier,
            seasonName = seasonName,
            commands = rewardData.commands,
            sender = rewardData.mailSender,
            title = rewardData.mailTitle,
            message = rewardData.mailMessage
        )

        if (sent) {
            // Mark as delivered to prevent double delivery
            val reward = PendingReward(
                id = rewardId,
                uuid = uuid,
                seasonName = seasonName,
                rewardType = "rank",
                commands = emptyList(),
                claimed = true
            )
            rewardRepo.addPendingReward(reward)
            CobbleRankedMod.logger.info("[Rewards] Sent rank reward to $uuid (tier=$tier) via MailLib")
        } else {
            CobbleRankedMod.logger.error("[Rewards] FAILED to send rank reward to $uuid (tier=$tier)! MailLib unavailable or send failed.")
        }
    }

    suspend fun addSeasonReward(uuid: UUID, format: BattleFormat, rank: Int, seasonName: String) {
        val formatRewards = config.seasonRewards[format.name] ?: return
        val rewardData = formatRewards.find { it.appliesTo(rank) } ?: return
        if (rewardData.commands.isEmpty()) return

        val rewardId = "season_${format.name}_${rewardData.id}_${seasonName}_$uuid"

        // Check if already delivered (prevents double delivery on restart)
        if (rewardRepo.isClaimed(uuid, rewardId)) return

        // Send via MailLib (required dependency)
        val sent = MailLibIntegration.sendSeasonReward(
            recipientUuid = uuid,
            format = format,
            rank = rank,
            seasonName = seasonName,
            commands = rewardData.commands,
            sender = rewardData.mailSender,
            title = rewardData.mailTitle,
            message = rewardData.mailMessage
        )

        if (sent) {
            // Mark as delivered to prevent double delivery
            val reward = PendingReward(
                id = rewardId,
                uuid = uuid,
                seasonName = seasonName,
                rewardType = "season",
                commands = emptyList(),
                claimed = true
            )
            rewardRepo.addPendingReward(reward)
            CobbleRankedMod.logger.info("[Rewards] Sent season reward to $uuid (format=$format, rank=$rank) via MailLib")
        } else {
            CobbleRankedMod.logger.error("[Rewards] FAILED to send season reward to $uuid (format=$format, rank=$rank)! MailLib unavailable or send failed.")
        }
    }

    suspend fun claimMilestone(player: ServerPlayerEntity, format: BattleFormat, milestoneId: String): Boolean {
        val milestone = ServiceLocator.config.rewards.getMilestonesForFormat(format)
            .find { it.id == milestoneId } ?: return false

        // Check if progress requirement is met
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                CobbleRankedMod.logger.warn("[Rewards] Cannot check milestone progress: no active season")
                return false
            }
        val stats = ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
        val currentValue = when (milestone.type) {
            MilestoneType.MATCHES -> stats?.matches ?: 0
            MilestoneType.WINS -> stats?.wins ?: 0
            MilestoneType.ELO -> stats?.elo ?: FormatStats.DEFAULT_ELO
        }
        if (currentValue < milestone.requirement) return false

        // Try to claim (atomic operation prevents double claims)
        if (!ServiceLocator.missionRepository.claimMilestone(player.uuid, milestoneId)) return false

        // Claim already committed — return true even if player disconnected
        if (player.isRemoved) return true

        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
        val uuid = player.uuid.toString()

        ServiceLocator.server?.execute {
            milestone.commands.filter { it.isNotBlank() }.forEach { cmd ->
                var command = TextPlaceholderApiIntegration.expandPlaceholders(cmd, player)
                    .trim()
                    .removePrefix("/")
                    .replace("{player}", safeName)
                    .replace("{uuid}", uuid)

                try {
                    ServiceLocator.server?.commandManager?.executeWithPrefix(
                        ServiceLocator.server?.commandSource,
                        command
                    )
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] Failed to execute milestone command: $command", e)
                }
            }
        }
        return true
    }
}
