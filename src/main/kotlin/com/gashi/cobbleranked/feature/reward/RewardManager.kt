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

    /** 30 days — pending rewards older than this and still unclaimed get purged. */
    private val expirationMillis: Long = 30L * 24L * 60L * 60L * 1000L

    /**
     * Reload reward configuration at runtime.
     */
    fun reloadConfig(newConfig: RewardConfig) {
        config = newConfig
        CobbleRankedMod.logger.info("[Rewards] Reward config reloaded")
    }

    /**
     * Delete unclaimed pending_rewards rows older than [expirationMillis].
     * Called at server startup and on a recurring 6h timer from ServiceLocator.
     */
    suspend fun sweepExpiredRewards() {
        try {
            val deleted = rewardRepo.deleteExpired(expirationMillis)
            if (deleted > 0) {
                CobbleRankedMod.logger.info("[Rewards] Expiration sweep deleted $deleted pending row(s) older than 30 days")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Rewards] Expiration sweep failed: ${e.message}")
        }
    }
    suspend fun getPendingRewards(uuid: UUID): List<PendingReward> =
        rewardRepo.findPendingRewards(uuid)

    suspend fun claimReward(player: ServerPlayerEntity, rewardId: String): Boolean {
        // Atomic claim: returns commands only if we successfully claimed (prevents double claims)
        val commands = rewardRepo.tryClaimAndGetCommands(rewardId)
        if (commands == null) {
            CobbleRankedMod.logger.info("[Rewards] tryClaimAndGetCommands returned null for $rewardId — already claimed or row missing")
            if (!player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_already"))
            }
            return false
        }
        if (commands.isEmpty()) {
            CobbleRankedMod.logger.warn("[Rewards] Reward $rewardId has empty command list — nothing to execute")
            if (!player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_empty"))
            }
            return false
        }

        // FIX (audit E12): execute commands EVEN if player disconnected mid-claim. We've
        // already committed claimed=true to the DB, so refusing to run the commands here
        // would mean the player lost the reward forever. Console-source commands work
        // against an offline player as long as the placeholder substitution gives a name
        // (Arclight/Bukkit plugins routinely handle offline targets via UUID/name).
        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
        val uuid = player.uuid.toString()

        ServiceLocator.server?.execute {
            commands.filter { it.isNotBlank() }.forEach { cmd ->
                // FIX (audit B3): wrap the FULL command pipeline per-command. Previously a
                // placeholder-expansion exception would bubble out of the forEach and silently
                // kill every remaining command in the reward.
                try {
                    val command = TextPlaceholderApiIntegration.expandPlaceholders(cmd, player)
                        .trim()
                        .removePrefix("/")
                        .replace("{player}", safeName)
                        .replace("{uuid}", uuid)
                    com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(command)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] Failed to execute reward command: $cmd", e)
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
        val rewardData = config.rankRewards[tier] ?: run {
            CobbleRankedMod.logger.warn("[Rewards] No rankRewards entry for tier=$tier in rewards.yaml — skipping")
            return
        }
        if (rewardData.commands.isEmpty()) {
            CobbleRankedMod.logger.info("[Rewards] Tier $tier has no commands configured — skipping (rewards.yaml decision)")
            return
        }

        val rewardId = "rank_${tier}_${seasonName}_$uuid"

        // Only skip when the row is actually claimed. A previously-queued-but-not-claimed
        // row should be re-upserted in case the commands list changed in rewards.yaml.
        if (rewardRepo.wasDelivered(uuid, rewardId)) {
            CobbleRankedMod.logger.info("[Rewards] Rank reward $rewardId already delivered — skipping")
            return
        }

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

        // DB-first delivery: insert the row with the actual commands so the player can
        // claim it from the in-game PendingRewardsGui — even when offline. Atomic dedupe
        // is handled by RewardRepository.tryClaimAndGetCommands at claim time.
        val reward = PendingReward(
            id = rewardId,
            uuid = uuid,
            seasonName = seasonName,
            rewardType = "rank",
            commands = rewardData.commands,
            claimed = false
        )
        val queued = rewardRepo.addPendingReward(reward)
        if (queued) {
            CobbleRankedMod.logger.info("[Rewards] Queued rank reward for $uuid (tier=$tier) in pending_rewards")
        } else {
            CobbleRankedMod.logger.error("[Rewards] FAILED to queue rank reward for $uuid (tier=$tier)!")
            return
        }

        // Best-effort mirror to MailLib so existing mailbox users still get a notification.
        // Failure here is logged but non-fatal — DB is the source of truth.
        try {
            MailLibIntegration.sendRankReward(
                recipientUuid = uuid,
                tier = tier,
                seasonName = seasonName,
                commands = emptyList(), // commands live in DB; mail is notification-only
                sender = rewardData.mailSender,
                title = rewardData.mailTitle,
                message = rewardData.mailMessage
            )
        } catch (e: Exception) {
            CobbleRankedMod.logger.debug("[Rewards] MailLib mirror for rank reward $rewardId failed: ${e.message}")
        }
    }

    suspend fun addSeasonReward(uuid: UUID, format: BattleFormat, rank: Int, seasonName: String) {
        val formatRewards = config.seasonRewards[format.name] ?: return
        val rewardData = formatRewards.find { it.appliesTo(rank) } ?: return
        if (rewardData.commands.isEmpty()) return

        val rewardId = "season_${format.name}_${rewardData.id}_${seasonName}_$uuid"

        // Only skip if actually delivered; re-upsert unclaimed rows so command list stays fresh.
        if (rewardRepo.wasDelivered(uuid, rewardId)) {
            CobbleRankedMod.logger.info("[Rewards] Season reward $rewardId already delivered — skipping")
            return
        }

        // DB-first delivery — same flow as rank rewards.
        val reward = PendingReward(
            id = rewardId,
            uuid = uuid,
            seasonName = seasonName,
            rewardType = "season",
            commands = rewardData.commands,
            claimed = false
        )
        val queued = rewardRepo.addPendingReward(reward)
        if (queued) {
            CobbleRankedMod.logger.info("[Rewards] Queued season reward for $uuid (format=$format, rank=$rank) in pending_rewards")
        } else {
            CobbleRankedMod.logger.error("[Rewards] FAILED to queue season reward for $uuid (format=$format, rank=$rank)!")
            return
        }

        // Best-effort MailLib mirror for legacy mailbox notification.
        try {
            MailLibIntegration.sendSeasonReward(
                recipientUuid = uuid,
                format = format,
                rank = rank,
                seasonName = seasonName,
                commands = emptyList(),
                sender = rewardData.mailSender,
                title = rewardData.mailTitle,
                message = rewardData.mailMessage
            )
        } catch (e: Exception) {
            CobbleRankedMod.logger.debug("[Rewards] MailLib mirror for season reward $rewardId failed: ${e.message}")
        }
    }

    suspend fun claimMilestone(player: ServerPlayerEntity, format: BattleFormat, milestoneId: String): Boolean {
        val milestone = ServiceLocator.config.rewards.getMilestonesForFormat(format)
            .find { it.id == milestoneId }
        if (milestone == null) {
            CobbleRankedMod.logger.warn("[Rewards] Milestone $milestoneId not found in config for format=$format")
            if (!player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_not_found"))
            }
            return false
        }

        // Check if progress requirement is met
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                CobbleRankedMod.logger.warn("[Rewards] Cannot claim milestone $milestoneId — no active season")
                if (!player.isRemoved) {
                    player.sendMessage(LangService.getText("reward_claim_fail_no_season"))
                }
                return false
            }
        val stats = ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
        // For ELO milestones honour the rankRewardsUseHighestElo flag so a brief ELO dip
        // doesn't lock the player out of a milestone they already legitimately reached.
        val useHighestElo = config.rankRewardsUseHighestElo
        val currentValue = when (milestone.type) {
            MilestoneType.MATCHES -> stats?.matches ?: 0
            MilestoneType.WINS -> stats?.wins ?: 0
            MilestoneType.ELO -> {
                val cur = stats?.elo ?: FormatStats.DEFAULT_ELO
                val high = stats?.highestElo ?: FormatStats.DEFAULT_ELO
                if (useHighestElo) maxOf(cur, high) else cur
            }
        }
        if (currentValue < milestone.requirement) {
            CobbleRankedMod.logger.info(
                "[Rewards] Milestone $milestoneId NOT eligible for ${player.uuid}: " +
                    "type=${milestone.type} current=$currentValue required=${milestone.requirement} " +
                    "format=$format season=$seasonName statsFound=${stats != null}"
            )
            if (!player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_insufficient",
                    "{current}" to currentValue.toString(),
                    "{required}" to milestone.requirement.toString(),
                    "{type}" to milestone.type.name))
            }
            return false
        }

        // Try to claim (atomic operation prevents double claims)
        if (!ServiceLocator.missionRepository.claimMilestone(player.uuid, milestoneId)) {
            CobbleRankedMod.logger.info("[Rewards] Milestone $milestoneId already claimed by ${player.uuid}")
            if (!player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_already"))
            }
            return false
        }

        // Claim already committed — return true even if player disconnected
        if (player.isRemoved) return true

        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
        val uuid = player.uuid.toString()

        ServiceLocator.server?.execute {
            milestone.commands.filter { it.isNotBlank() }.forEach { cmd ->
                // FIX (audit B3): isolate each command from the others.
                try {
                    val command = TextPlaceholderApiIntegration.expandPlaceholders(cmd, player)
                        .trim()
                        .removePrefix("/")
                        .replace("{player}", safeName)
                        .replace("{uuid}", uuid)
                    com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(command)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] Failed to execute milestone command: $cmd", e)
                }
            }
        }
        return true
    }
}
