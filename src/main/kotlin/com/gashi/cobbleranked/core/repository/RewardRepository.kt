package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import java.util.UUID

interface RewardRepository {
    /**
     * Every season-reward id this player holds for the given season + format, claimed or not.
     *
     * Needed for PLACEMENT-INVARIANT dedupe. The reward id embeds the reward BRACKET
     * (`season_<format>_<bracketId>_<season>_<uuid>`), so if a player's rank drifts across a bracket
     * boundary between distribution runs the recomputed id differs and the exact-id `wasDelivered`
     * check reports "not delivered" — queueing a SECOND full prize next to the one already claimed.
     * Callers use this to dedupe on (player, format, season) instead of on the bracket.
     */
    suspend fun findSeasonRewardIds(uuid: UUID, formatName: String, seasonName: String): List<String>

    suspend fun findPendingRewards(uuid: UUID): List<PendingReward>
    suspend fun addPendingReward(reward: PendingReward): Boolean

    /**
     * 2.1.11 · Like [addPendingReward] but an existing row keeps its commands too (insert-only for the content):
     * a `pickOne` prize drawn by a concurrent distribution run is never overwritten by another draw.
     */
    suspend fun addPendingRewardKeepingCommands(reward: PendingReward): Boolean
    suspend fun markClaimed(rewardId: String): Boolean

    /**
     * Check if a reward record exists (regardless of claimed flag).
     * Kept for legacy callers; new code should prefer [wasDelivered] when the intent is
     * "skip because the player already received this reward".
     */
    suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean

    /**
     * Check if a reward was actually delivered to the player (`claimed = TRUE`).
     * Use this for re-delivery dedupe so that a previously-queued-but-unclaimed reward
     * can still be replaced/upserted with up-to-date commands.
     */
    suspend fun wasDelivered(uuid: UUID, rewardId: String): Boolean

    /**
     * Atomically claims a reward if not already claimed.
     * Returns the reward commands if successfully claimed, null if already claimed.
     * This prevents race conditions in concurrent claim attempts.
     */
    suspend fun tryClaimAndGetCommands(rewardId: String): List<String>?

    /** 2.3.0 · Every unclaimed row of [seasonName] (admin: send the Buzón tickets of a season). */
    suspend fun findUnclaimedBySeason(seasonName: String): List<PendingReward>

    /** 2.3.0 · One row by id, claimed or not; null when missing. */
    suspend fun findById(rewardId: String): PendingReward?

    /** 2.3.15 · Legacy one-command «scdk unavez» rows → versioned format (SQL); rows rewritten. Other backends: 0. */
    suspend fun normalizarUnaVez(): Int = 0

    /**
     * 2.3.0 · Like [tryClaimAndGetCommands] but the owner is part of the same atomic update
     * (`id`, `uuid` and `claimed = false`): a Buzón ticket in another player's hands can never pay him.
     */
    suspend fun tryClaimForOwnerAndGetCommands(rewardId: String, owner: UUID, emision: Long? = null, huella: String? = null, ficha: String? = null): List<String>?

    // ---- 2.4.37 · claim proofs (`entrega_fichas`). Only the SQL storage implements them.

    /**
     * True when the claims ([tryClaimForOwnerAndGetCommands], [MissionRepository.tryClaimMission],
     * [MissionRepository.claimMilestone]) can store a proof id in the same transaction as the claim itself.
     */
    val fichasDeCobro: Boolean get() = false

    /** Whether the claim reserved under [ficha] was written. Throws when it could not tell. */
    suspend fun hayFicha(ficha: String): Boolean = throw UnsupportedOperationException("hayFicha")

    /** Deletes proofs older than [antesDe] (epoch ms). Rows deleted. */
    suspend fun purgarFichas(antesDe: Long): Int = 0

    // ---- 2.4.31 · stored stacks (EntregaPremios). Only the SQL storage implements them.

    /** An unclaimed stored-stack row of [owner], exactly as stored. */
    data class Sobrante(val raw: String, val cmds: List<String>, val creado: Long)

    /** A row whoever owns it: claimed flag, reward_type. null = no such row. */
    data class EstadoFila(val cobrada: Boolean, val tipo: String?)

    suspend fun leerSobrante(rewardId: String, owner: UUID): Sobrante? = throw UnsupportedOperationException("leerSobrante")

    suspend fun estadoFila(rewardId: String): EstadoFila? = throw UnsupportedOperationException("estadoFila")

    /**
     * Compare-and-set on the row exactly as read by [leerSobrante] (same commands, same created_at, still unclaimed):
     * claimed, with [marca] in reward_type in the same statement. Rows changed (0 or 1).
     */
    suspend fun canjearSobrante(rewardId: String, owner: UUID, leida: Sobrante, marca: String): Int =
        throw UnsupportedOperationException("canjearSobrante")

    /** Undoes a [canjearSobrante] made with [marca] (only while the row still shows it): unclaimed, reward_type = [tipo]. */
    suspend fun revertirSobrante(rewardId: String, marca: String, tipo: String): Int =
        throw UnsupportedOperationException("revertirSobrante")

    /** Inserts the row unless a row with its id exists (then nothing changes). Throws only when it could not tell. */
    suspend fun insertarSobrante(reward: PendingReward) { throw UnsupportedOperationException("insertarSobrante") }

    /**
     * Delete the pending_rewards rows of a player (both claimed and unclaimed), except stored stacks (`sobra_`) and
     * prizes queued while he could not receive them (`aplazado_`): those are his, nothing rebuilds them (2.4.32).
     * Intended for admin recovery after schema/format migrations. Returns rows deleted.
     */
    suspend fun deleteAllForPlayer(uuid: UUID): Int

    /**
     * Sweep pending_rewards rows older than [maxAgeMillis] that are still unclaimed.
     * Returns the number of rows purged. Used by the 30-day expiration task.
     */
    suspend fun deleteExpired(maxAgeMillis: Long): Int
}
