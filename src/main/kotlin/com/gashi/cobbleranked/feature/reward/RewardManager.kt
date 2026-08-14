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
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.future.await

class RewardManager(
    private val rewardRepo: RewardRepository,
    @Volatile private var config: RewardConfig
) {
    fun reloadConfig(newConfig: RewardConfig) {
        config = newConfig
        CobbleRankedMod.logger.info("[Rewards] Reward config reloaded")
    }
    suspend fun getPendingRewards(uuid: UUID): List<PendingReward> =
        rewardRepo.findPendingRewards(uuid)

    suspend fun claimReward(player: ServerPlayerEntity, rewardId: String): Boolean {
        val commands = rewardRepo.tryClaimAndGetCommands(rewardId) ?: return false

        // Claim already committed to DB; return true even if disconnected (executed=FALSE replays on re-login).
        if (player.isRemoved) return true

        executeRewardCommands(player, commands)
        rewardRepo.markExecuted(rewardId)

        if (!player.isRemoved) {
            player.sendMessage(LangService.getText("reward_claimed"))
        }
        return true
    }

    // Re-runs commands for claimed-but-not-executed rows on player re-login; atomic per-row transition prevents double execution.
    suspend fun replayCommandsIfPending(player: ServerPlayerEntity) {
        val pending = rewardRepo.findClaimedNotExecuted(player.uuid)
        if (pending.isEmpty()) return
        for (reward in pending) {
            if (player.isRemoved) return
            val commands = rewardRepo.tryMarkExecutedAndGetCommands(reward.id) ?: continue
            if (commands.isEmpty()) {
                CobbleRankedMod.logger.info("[Rewards] Marked commandless pending reward executed for ${player.uuid}: ${reward.id}")
                continue
            }
            executeRewardCommands(player, commands)
            CobbleRankedMod.logger.info("[Rewards] Replayed pending reward commands for ${player.uuid}: ${reward.id}")
        }
    }

    private fun executeRewardCommands(player: ServerPlayerEntity, commands: List<String>) {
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
                    // BukkitBridge first (Arclight/Vault/LP), fall back to the Fabric command manager.
                    if (!com.gashi.cobbleranked.integration.bukkit.BukkitBridge.dispatchCommand(command, player.uuid)) {
                        ServiceLocator.server?.commandManager?.executeWithPrefix(
                            ServiceLocator.server?.commandSource,
                            command
                        )
                    }
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] Failed to execute reward command: $command", e)
                }
            }
        }
    }

    suspend fun addRankReward(uuid: UUID, tier: String, seasonName: String, format: BattleFormat) {
        val rewardData = config.rankRewards[tier] ?: return
        if (rewardData.commands.isEmpty()) return

        val rewardId = "rank_${tier}_${seasonName}_$uuid"

        val tierMinElo = ServiceLocator.config.elo.rankTiers.find { it.name.equals(tier, ignoreCase = true) }?.minElo
        if (tierMinElo != null && tierMinElo > 0) {
            val stats = ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
            val useHighestElo = config.rankRewardsUseHighestElo
            val playerElo = stats?.let { if (useHighestElo) it.highestElo else it.elo }
                ?: FormatStats.startingElo()
            if (playerElo < tierMinElo) {
                CobbleRankedMod.logger.info("[Rewards] Skipping rank reward for $uuid (tier=$tier, format=$format): player ELO $playerElo < tier minimum $tierMinElo")
                return
            }
        }

        // tryInsertPending: DB atomic insert with UNIQUE id; prevents double delivery across rank-ups / restarts.
        if (!rewardRepo.tryInsertPending(PendingReward(
                id = rewardId, uuid = uuid, seasonName = seasonName,
                rewardType = "rank", commands = emptyList(), claimed = false, executed = false
        ))) {
            CobbleRankedMod.logger.info("[Rewards] Rank reward $rewardId already delivered for $uuid — skipping")
            return
        }

        try {
            val sent = MailLibIntegration.sendRankReward(
                recipientUuid = uuid,
                tier = tier,
                seasonName = seasonName,
                commands = rewardData.commands,
                sender = rewardData.mailSender,
                title = rewardData.mailTitle,
                message = rewardData.mailMessage
            ).await()

            if (sent) {
                val reward = PendingReward(
                    id = rewardId,
                    uuid = uuid,
                    seasonName = seasonName,
                    rewardType = "rank",
                    commands = emptyList(),
                    claimed = true,
                    executed = true
                )
                rewardRepo.addPendingReward(reward)
                CobbleRankedMod.logger.info("[Rewards] Sent rank reward to $uuid (tier=$tier) via MailLib")
            } else {
                CobbleRankedMod.logger.error("[Rewards] FAILED to send rank reward to $uuid (tier=$tier)! MailLib unavailable or send failed.")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[Rewards] Exception sending rank reward to $uuid (tier=$tier)", e)
        }
    }

    suspend fun addSeasonReward(uuid: UUID, format: BattleFormat, rank: Int, seasonName: String) {
        val formatRewards = config.seasonRewards[format.name] ?: return
        val rewardData = formatRewards.find { it.appliesTo(rank) } ?: return
        if (rewardData.commands.isEmpty()) return

        val rewardId = "season_${format.name}_${rewardData.id}_${seasonName}_$uuid"

        // tryInsertPending: DB atomic insert with UNIQUE id; prevents double delivery across season-end / restarts.
        if (!rewardRepo.tryInsertPending(PendingReward(
                id = rewardId, uuid = uuid, seasonName = seasonName,
                rewardType = "season", commands = emptyList(), claimed = false, executed = false
        ))) {
            CobbleRankedMod.logger.info("[Rewards] Season reward $rewardId already delivered for $uuid — skipping")
            return
        }

        try {
            val sent = MailLibIntegration.sendSeasonReward(
                recipientUuid = uuid,
                format = format,
                rank = rank,
                seasonName = seasonName,
                commands = rewardData.commands,
                sender = rewardData.mailSender,
                title = rewardData.mailTitle,
                message = rewardData.mailMessage
            ).await()

            if (sent) {
                val reward = PendingReward(
                    id = rewardId,
                    uuid = uuid,
                    seasonName = seasonName,
                    rewardType = "season",
                    commands = emptyList(),
                    claimed = true,
                    executed = true
                )
                rewardRepo.addPendingReward(reward)
                CobbleRankedMod.logger.info("[Rewards] Sent season reward to $uuid (format=$format, rank=$rank) via MailLib")
            } else {
                CobbleRankedMod.logger.error("[Rewards] FAILED to send season reward to $uuid (format=$format, rank=$rank)! MailLib unavailable or send failed.")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[Rewards] Exception sending season reward to $uuid (format=$format, rank=$rank)", e)
        }
    }

    suspend fun claimMilestone(player: ServerPlayerEntity, format: BattleFormat, milestoneId: String): Boolean {
        val milestone = ServiceLocator.config.rewards.getMilestonesForFormat(format)
            .find { it.id == milestoneId } ?: return false

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                CobbleRankedMod.logger.warn("[Rewards] Cannot check milestone progress: no active season")
                return false
            }
        val stats = ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
        val currentValue = when (milestone.type) {
            MilestoneType.MATCHES -> stats?.matches ?: 0
            MilestoneType.WINS -> stats?.wins ?: 0
            MilestoneType.ELO -> stats?.elo ?: FormatStats.startingElo()
        }
        if (currentValue < milestone.requirement) return false

        if (!ServiceLocator.missionRepository.claimMilestone(player.uuid, milestoneId)) return false

        val milestoneRewardId = "milestone_${format.name}_${milestoneId}_${player.uuid}"
        rewardRepo.addPendingReward(PendingReward(
            id = milestoneRewardId,
            uuid = player.uuid,
            seasonName = seasonName,
            rewardType = "milestone",
            commands = milestone.commands,
            claimed = true,
            executed = false
        ))

        // Claim already committed; on disconnect executed=FALSE replays on re-login.
        if (player.isRemoved) return true

        executeRewardCommands(player, milestone.commands)
        rewardRepo.markExecuted(milestoneRewardId)
        return true
    }
}
