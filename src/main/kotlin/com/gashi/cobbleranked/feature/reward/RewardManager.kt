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

/** 2.4.38 · A claim not attempted (row unreadable or reservation refused): nothing was claimed, the player retries. */
private val REINTENTAR: net.minecraft.text.Text =
    net.minecraft.text.Text.literal("§cNo se pudo cobrar ahora. Inténtalo de nuevo en un momento.")

class RewardManager(
    private val rewardRepo: RewardRepository,
    @Volatile private var config: RewardConfig
) {

    /** Millis after which an unclaimed reward is purged; 0 = never (config.rewardExpiryDays). */
    private val expirationMillis: Long
        get() = config.rewardExpiryDays.toLong() * 24L * 60L * 60L * 1000L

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
        // Expiry disabled (default) → NEVER purge. pending_rewards holds only high-value season/rank
        // rewards, so a top finisher who is away for weeks must not lose their prize to a sweep.
        if (config.rewardExpiryDays <= 0) return
        try {
            val deleted = rewardRepo.deleteExpired(expirationMillis)
            if (deleted > 0) {
                CobbleRankedMod.logger.info("[Rewards] Expiration sweep deleted $deleted pending row(s) older than ${config.rewardExpiryDays} days")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Rewards] Expiration sweep failed: ${e.message}")
        }
    }
    suspend fun getPendingRewards(uuid: UUID): List<PendingReward> =
        rewardRepo.findPendingRewards(uuid)

    suspend fun claimReward(player: ServerPlayerEntity, rewardId: String, avisar: Boolean = true, alEntregar: ((Boolean) -> Unit)? = null, emision: Long? = null, huella: String? = null): Boolean {
        // 2.3.0 · Prizes run their commands in THIS server's economy: Pruebas shares the cobbleranked database with
        // production, so only the production payout servers may consume a real row (test rows `prueba_*` anywhere).
        // 2.4.27 · A stored overflow row (EntregaPremios) holds real items of the scope that stored it: it is paid on
        // that scope's servers only, payout server or not (Pruebas stores and pays its own).
        val sobrante = EntregaPremios.esSobrante(rewardId)
        if (sobrante && !EntregaPremios.cobrableAqui(rewardId)) {
            CobbleRankedMod.logger.info("[Rewards] claim of $rewardId by ${player.name.string} refused: stored on another scope")
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(net.minecraft.text.Text.literal("§cEstos objetos se recogen en el servidor donde se guardaron.")) }
            return false
        }
        if (!sobrante && !rewardId.startsWith(BilletePremio.PREFIJO_PRUEBA) && !com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago()) {
            CobbleRankedMod.logger.info("[Rewards] claim of $rewardId by ${player.name.string} refused: not a payout server")
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(net.minecraft.text.Text.literal("§cLos premios de ranked se cobran en Kanto o Kalos.")) }
            return false
        }
        // 2.4.29 · Stored stacks are never dispatched as commands: same atomic claim, then straight into the inventory
        // of the live player, the rest back to the mailbox; a server stop in between writes them back (EntregaPremios).
        if (sobrante) {
            return EntregaPremios.cobrar(player, rewardId, avisar, alEntregar)
        }
        // 2.4.33 · in creative mode `give` deletes what does not fit: nothing is claimed
        if (player.abilities.creativeMode) {
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(EntregaPremios.SIN_CREATIVO) }
            return false
        }
        // Atomic claim: returns commands only if we successfully claimed (prevents double claims).
        // 2.3.0 · The owner is part of the same atomic update on every path (mailbox and Buzón ticket alike).
        // 2.4.36 · the row's commands are noted on disk as a new mailbox row BEFORE the claim (payout servers): a stop
        // after the claim and before the delivery leaves the note, and the next start puts the prize back in the mailbox
        // 2.4.38 · a read that failed or was cancelled (a stop under way) never leads to a claim without its reservation
        val leida = try {
            rewardRepo.findById(rewardId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Rewards] claim of $rewardId by ${player.name.string} not attempted: the row could not be read (${e.message})")
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(REINTENTAR) }
            return false
        }
        val previstos = leida
            ?.takeIf { it.uuid == player.uuid && !it.claimed }
            ?.commands?.filter { it.trim().removePrefix("/").isNotBlank() }
        if (previstos == null) {
            CobbleRankedMod.logger.info("[Rewards] claim of $rewardId by ${player.name.string}: no unclaimed row of this owner")
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(LangService.getText("reward_claim_fail_already")) }
            return false
        }
        // 2.4.37 · the claim stores the reservation's proof with itself: a note is only ever inserted for a stored claim
        var reserva = previstos.takeIf { it.isNotEmpty() }?.let { EntregaPremios.reservarCobro(player.uuid, player.name.string, it) }
        // 2.4.38 · where a reservation is possible (payout server, SQL storage, one row) a claim never runs without it
        if (reserva == null && previstos.isNotEmpty() && rewardRepo.fichasDeCobro &&
            com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago() && EntregaPremios.partir(previstos).size == 1) {
            CobbleRankedMod.logger.error("[Rewards] claim of $rewardId by ${player.name.string} not attempted: its reservation could not be made")
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(REINTENTAR) }
            return false
        }
        // 2.4.33/2.4.36 · not cancellable: a menu closed while the database writes the claim must not skip the delivery below
        var commands: List<String>? = null
        val ficha = reserva?.ficha
        EntregaPremios.reclamarReservado(reserva) {
            commands = rewardRepo.tryClaimForOwnerAndGetCommands(rewardId, player.uuid, emision, huella, ficha)
            commands != null
        }
        val reclamados = commands
        // The row changed between the read and the claim: the reservation does not match what was claimed, so it is
        // dropped and the claimed commands run (or are queued) as before 2.4.36.
        if (reserva != null && reclamados != null && reclamados.filter { it.trim().removePrefix("/").isNotBlank() } != previstos) {
            CobbleRankedMod.logger.warn("[Rewards] Reward '$rewardId' changed between the read and the claim: reservation ${reserva.nombre} dropped")
            EntregaPremios.descartarReserva(reserva)
            reserva = null
        }
        if (reclamados == null) {
            CobbleRankedMod.logger.info("[Rewards] tryClaimAndGetCommands returned null for $rewardId — already claimed or row missing")
            if (avisar && !player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_already"))
            }
            return false
        }
        if (reclamados.isEmpty()) {
            CobbleRankedMod.logger.warn("[Rewards] Reward $rewardId has empty command list — nothing to execute")
            if (avisar && !player.isRemoved) {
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

        val reservaFinal = reserva
        val server = ServiceLocator.server
        if (server == null) {
            // the note (if any) stays: the pass over the notes or the next start puts it back in the mailbox
            reservaFinal?.let { EntregaPremios.soltarReserva(it) }
            CobbleRankedMod.logger.error("[Rewards] Reward '$rewardId' of ${player.name.string} ($uuid) claimed with no server to deliver it")
            return true
        }
        server.execute {
            val toRun = reclamados.filter { it.trim().removePrefix("/").isNotBlank() } // same filter as the claim check
            var failed = 0
            fun ejecutar(player: ServerPlayerEntity) {
            toRun.forEach { cmd ->
                // FIX (audit B3): wrap the FULL command pipeline per-command. Previously a
                // placeholder-expansion exception would bubble out of the forEach and silently
                // kill every remaining command in the reward.
                try {
                    // 2.1.13 · rows queued before 20-10 may hold retired dead permissions: run their replacement
                    val vigente = ComandosRetirados.sustituto(cmd)?.also {
                        CobbleRankedMod.logger.info("[Rewards] Reward '$rewardId': retired command `${cmd.trim()}` → `$it` (${player.name.string}, $uuid)")
                    } ?: cmd
                    val command = TextPlaceholderApiIntegration.expandPlaceholders(vigente, player)
                        .trim()
                        .removePrefix("/")
                        .replace("{player}", safeName)
                        .replace("{uuid}", uuid)
                    // Capture the dispatcher result: false = NO dispatcher accepted the command
                    // (plugin missing / offline / misnamed). Previously ignored, which silently
                    // burned prizes. Now it is logged loudly so an admin can grant it manually.
                    val accepted = com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(command)
                    if (!accepted) {
                        failed++
                        CobbleRankedMod.logger.error("[Rewards] Reward '$rewardId': command REJECTED by all dispatchers (plugin missing/offline?): `$command` — ${player.name.string} ($uuid) may be missing part of this prize.")
                    }
                } catch (e: Exception) {
                    failed++
                    CobbleRankedMod.logger.error("[Rewards] Reward '$rewardId': failed to execute command `$cmd` for ${player.name.string}", e)
                }
            }
            }

            // Message the player based on ACTUAL delivery, not just that the row was claimed.
            fun informar(player: ServerPlayerEntity) {
            if (avisar && !player.isRemoved) {
                if (failed == 0) {
                    player.sendMessage(LangService.getText("reward_claimed"))
                } else {
                    player.sendMessage(LangService.getText("reward_claim_delivery_failed"))
                }
            }
            alEntregar?.invoke(failed == 0)
            if (failed > 0) {
                CobbleRankedMod.logger.error("[Rewards] DELIVERY INCOMPLETE for reward '$rewardId' (${player.name.string}): $failed/${toRun.size} command(s) did not run. Row is marked claimed — an admin must grant the missing items manually.")
            }
            }

            // 2.4.36 · reserved: paid now to a receiver (its note leaves the disk first) or left as the mailbox row
            if (reservaFinal != null) {
                var pagadoA: ServerPlayerEntity? = null
                EntregaPremios.pagarReserva(reservaFinal, "buzon:$rewardId") { pagadoA = it; ejecutar(it) }
                pagadoA?.let { informar(it) } ?: alEntregar?.invoke(true)
                return@execute
            }
            // 2.4.33 · the row is claimed: a player who cannot take the items now (gone, dead, creative) gets the same
            // commands back as a new mailbox row instead of a `give` with no receiver
            val player = EntregaPremios.receptor(player.uuid) ?: run {
                val ok = try { EntregaPremios.aplazarPremio(player.uuid, player.name.string, "buzon:$rewardId", toRun) } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] Reward '$rewardId' of ${player.name.string} ($uuid) could not be queued again: $toRun", e); false
                }
                if (!ok) CobbleRankedMod.logger.error("[Rewards] Reward '$rewardId' of ${player.name.string} ($uuid) claimed but NOT delivered: $toRun")
                alEntregar?.invoke(ok)
                return@execute
            }
            // 2.4.27 · what the commands leave on the floor goes to the mailbox (EntregaPremios)
            EntregaPremios.entregando(player, "buzon:$rewardId") { ejecutar(player) }
            informar(player)
        }
        return true
    }

    /**
     * True when the row was written (inserted, refreshed or identical) and its ticket was requested.
     * 2.3.26 · With [confirmarSinCobrar] (requeue only) the row is re-read by id afterwards and counts only when that
     * read confirms it is still UNCLAIMED; a failed read THROWS (written but unconfirmed: requeue lists it as a failed
     * tier and replies red, never «re-queued 0» in green; Codex cierre 24). The match-end
     * and /setelo paths skip that read: no extra database call between the two players' saves (Codex cierre 23).
     */
    suspend fun addRankReward(uuid: UUID, tier: String, seasonName: String, confirmarSinCobrar: Boolean = false): Boolean {
        // 2.3.4 · Rank prizes are real rows in the database Pruebas shares with production: only the production
        // payout servers queue them (a Pruebas rank-up must never become a prize the production servers pay).
        if (!com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago()) {
            CobbleRankedMod.logger.info("[Rewards] Rank reward for $uuid (tier=$tier) not queued: not a payout server")
            return false
        }
        val rewardData = config.rankRewards[tier] ?: run {
            CobbleRankedMod.logger.warn("[Rewards] No rankRewards entry for tier=$tier in rewards.yaml — skipping")
            return false
        }
        if (rewardData.commands.isEmpty()) {
            CobbleRankedMod.logger.info("[Rewards] Tier $tier has no commands configured — skipping (rewards.yaml decision)")
            return false
        }

        val rewardId = "rank_${tier}_${seasonName}_$uuid"

        // Only skip when the row is actually claimed. A previously-queued-but-not-claimed
        // row should be re-upserted in case the commands list changed in rewards.yaml.
        if (rewardRepo.wasDelivered(uuid, rewardId)) {
            CobbleRankedMod.logger.info("[Rewards] Rank reward $rewardId already delivered — skipping")
            return false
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
                return false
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
            BilletePremio.trasEncolar(rewardId, uuid)
        } else {
            CobbleRankedMod.logger.error("[Rewards] FAILED to queue rank reward for $uuid (tier=$tier)!")
            return false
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
        if (!confirmarSinCobrar) return true
        // a claim that raced the write leaves a claimed row: not counted as re-queued; an unreadable row is not either
        val fila = try { rewardRepo.findById(rewardId) } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Rewards] Requeue of $rewardId written but not confirmed unclaimed: ${e.message}")
            throw IllegalStateException("written but not confirmed (${e.message})", e)
        }
        return fila?.claimed == false
    }

    /** True when [rank] in [format] has a season reward that [addSeasonReward] would actually pay. */
    fun hasSeasonReward(format: BattleFormat, rank: Int): Boolean =
        config.seasonRewards[format.name]?.find { it.appliesTo(rank) }?.hasRewards() == true

    suspend fun addSeasonReward(uuid: UUID, format: BattleFormat, rank: Int, seasonName: String) {
        val formatRewards = config.seasonRewards[format.name] ?: return
        val rewardData = formatRewards.find { it.appliesTo(rank) } ?: return
        if (!rewardData.hasRewards()) return

        val rewardId = "season_${format.name}_${rewardData.id}_${seasonName}_$uuid"

        // ── PLACEMENT-INVARIANT DEDUPE (fixes "season reward received twice") ──
        // The id embeds the reward BRACKET (rewardData.id), not the placement. Distribution is
        // re-run in several situations (season-end paths, /rankedadmin season redistribute, and the
        // startup reconciliation on EVERY boot), and each run recomputes the rank from a LIVE
        // findTopByFormat query and the LIVE rewards.yaml. If the player's rank drifts across a
        // bracket boundary between runs — one late match resolving, an admin setelo, an edited
        // rankRange — the recomputed id DIFFERS. The old exact-id `wasDelivered` check then found
        // nothing and queued a SECOND full prize beside the one already claimed.
        //
        // Dedupe on the whole (player, format, season) instead: exactly ONE season reward each,
        // whatever bracket the recomputed rank lands in. This also matches legacy bracket-keyed ids
        // already in the DB, so deploying this does NOT re-pay anyone.
        val existing = rewardRepo.findSeasonRewardIds(uuid, format.name, seasonName)
        if (existing.isNotEmpty()) {
            CobbleRankedMod.logger.info("[Rewards] $uuid already has a season reward for ${format.name}/$seasonName (${existing.joinToString()}) — skipping duplicate (placement-invariant dedupe)")
            return
        }

        // 2.1.11 · `pickOne`: draw ONE entry now (uniform) and store it with the fixed commands, so the mailbox shows
        // the exact prize and later re-runs of the distribution (deduped above) can never draw again.
        val commands = rewardData.resolveCommands()
        if (rewardData.pool().isNotEmpty()) {
            CobbleRankedMod.logger.info("[Rewards] Season reward ${rewardData.id} for $uuid (format=$format, rank=$rank): drew 1 of ${rewardData.pool().size} → `${commands.last()}`")
        }

        // DB-first delivery — same flow as rank rewards.
        val reward = PendingReward(
            id = rewardId,
            uuid = uuid,
            seasonName = seasonName,
            rewardType = "season",
            commands = commands,
            claimed = false
        )
        // 2.1.11 (Codex): a drawn prize is insert-only, so a concurrent distribution of the same bracket keeps the first draw
        val queued = if (rewardData.pool().isNotEmpty()) rewardRepo.addPendingRewardKeepingCommands(reward) else rewardRepo.addPendingReward(reward)
        if (queued) {
            CobbleRankedMod.logger.info("[Rewards] Queued season reward for $uuid (format=$format, rank=$rank) in pending_rewards")
            BilletePremio.trasEncolar(rewardId, uuid)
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

    suspend fun claimMilestone(player: ServerPlayerEntity, format: BattleFormat, milestoneId: String, avisar: Boolean = true, alEntregar: ((Boolean) -> Unit)? = null): Boolean {
        // 2.3.19 · claimed_milestones is shared with Pruebas too: a milestone is paid (and marked) only on a production
        // payout server, never in another economy (same rule as the pending_rewards rows).
        if (!com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago()) {
            CobbleRankedMod.logger.info("[Rewards] milestone $milestoneId claim by ${player.name.string} refused: not a payout server")
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(net.minecraft.text.Text.literal("§cLos premios de ranked se cobran en Kanto o Kalos.")) }
            return false
        }
        // 2.4.33 · in creative mode `give` deletes what does not fit: nothing is claimed
        if (player.abilities.creativeMode) {
            if (avisar) ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(EntregaPremios.SIN_CREATIVO) }
            return false
        }
        val milestone = ServiceLocator.config.rewards.getMilestonesForFormat(format)
            .find { it.id == milestoneId }
        if (milestone == null) {
            CobbleRankedMod.logger.warn("[Rewards] Milestone $milestoneId not found in config for format=$format")
            if (avisar && !player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_not_found"))
            }
            return false
        }

        // Check if progress requirement is met
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                CobbleRankedMod.logger.warn("[Rewards] Cannot claim milestone $milestoneId — no active season")
                if (avisar && !player.isRemoved) {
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
            if (avisar && !player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_insufficient",
                    "{current}" to currentValue.toString(),
                    "{required}" to milestone.requirement.toString(),
                    "{type}" to milestone.type.name))
            }
            return false
        }

        // 2.4.36 · the prize is noted on disk as a mailbox row BEFORE the mark (payout servers): a stop after the mark and
        // before the delivery leaves the note, and the next start puts the prize in the mailbox
        // 2.4.37 · the mark stores the reservation's proof with itself: a note is only ever inserted for a stored mark
        val reserva = EntregaPremios.reservarCobro(player.uuid, player.name.string, milestone.commands)
        // Try to claim (atomic operation prevents double claims)
        // 2.4.33/2.4.36 · not cancellable: a menu closed while the database writes the mark must not skip the delivery
        // below (everything after this call runs without suspending)
        if (!EntregaPremios.reclamarReservado(reserva) { ServiceLocator.missionRepository.claimMilestone(player.uuid, milestoneId, reserva?.ficha) }) {
            CobbleRankedMod.logger.info("[Rewards] Milestone $milestoneId already claimed by ${player.uuid}")
            if (avisar && !player.isRemoved) {
                player.sendMessage(LangService.getText("reward_claim_fail_already"))
            }
            return false
        }

        // Claim already committed: deliver even if the player disconnected meanwhile (console commands work by
        // name, exactly like claimReward). Skipping them here used to burn the milestone with nothing delivered.

        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
        val uuid = player.uuid.toString()

        val server = ServiceLocator.server
        if (server == null) {
            // the note (if any) stays: the pass over the notes or the next start puts it in the mailbox
            reserva?.let { EntregaPremios.soltarReserva(it) }
            CobbleRankedMod.logger.error("[Rewards] milestone $milestoneId of ${player.name.string} ($uuid) claimed with no server to deliver it")
            return true
        }
        server.execute {
            var fallos = 0
            fun ejecutar(player: ServerPlayerEntity) {
            milestone.commands.filter { it.isNotBlank() }.forEach { cmd ->
                // FIX (audit B3): isolate each command from the others.
                try {
                    val command = TextPlaceholderApiIntegration.expandPlaceholders(cmd, player)
                        .trim()
                        .removePrefix("/")
                        .replace("{player}", safeName)
                        .replace("{uuid}", uuid)
                    if (!com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(command)) fallos++
                } catch (e: Exception) {
                    fallos++
                    CobbleRankedMod.logger.error("[Rewards] Failed to execute milestone command: $cmd", e)
                }
            }
            }
            // 2.4.36 · reserved: paid now to a receiver (its note leaves the disk first) or left as the mailbox row
            if (reserva != null) {
                var enVivo = false
                EntregaPremios.pagarReserva(reserva, "hito:$milestoneId") { enVivo = true; ejecutar(it) }
                alEntregar?.invoke(!enVivo || fallos == 0)
                return@execute
            }
            // 2.4.33 · the milestone is marked: a player who cannot take the items now (gone, dead, creative) gets its
            // commands as a mailbox row instead of a `give` with no receiver
            val player = EntregaPremios.receptor(player.uuid) ?: run {
                val cmds = milestone.commands.filter { it.isNotBlank() }
                val ok = try { EntregaPremios.aplazarPremio(player.uuid, player.name.string, "hito:$milestoneId", cmds) } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Rewards] milestone $milestoneId of ${player.name.string} ($uuid) could not be queued: $cmds", e); false
                }
                if (!ok) CobbleRankedMod.logger.error("[Rewards] milestone $milestoneId of ${player.name.string} ($uuid) claimed but NOT delivered: $cmds")
                alEntregar?.invoke(ok)
                return@execute
            }
            EntregaPremios.entregando(player, "hito:$milestoneId") { ejecutar(player) }
            alEntregar?.invoke(fallos == 0)
        }
        return true
    }
}
