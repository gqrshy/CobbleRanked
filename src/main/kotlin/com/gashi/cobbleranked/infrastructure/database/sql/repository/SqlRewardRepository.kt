package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.core.repository.RewardRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.util.UUID

class SqlRewardRepository(private val db: SqlDatabase) : RewardRepository {

    override suspend fun findPendingRewards(uuid: UUID): List<PendingReward> =
        db.queryList(
            "SELECT * FROM pending_rewards WHERE uuid = ? AND claimed = FALSE",
            uuid.toString()
        ) { it.toPendingReward() }

    override suspend fun addPendingReward(reward: PendingReward): Boolean {
        val sql = db.dialect.upsertSyntax(
            "pending_rewards",
            listOf("id", "uuid", "season_name", "reward_type", "commands", "claimed", "created_at"),
            "id"
        )
        return db.execute(
            sql,
            reward.id,
            reward.uuid.toString(),
            reward.seasonName,
            reward.rewardType,
            joinCommands(reward.commands),
            reward.claimed,
            reward.createdAt
        ) > 0
    }

    // FIX (audit B6): commands previously joined with `;` corrupted anything containing
    // a semicolon (`tellraw @s {"text":"hi;bye"}` etc.). Use U+0001 SOH which never appears
    // in real Minecraft commands. We still SPLIT on both `` AND `;` so existing rows
    // written by older versions still parse.
    private fun joinCommands(cmds: List<String>): String = cmds.joinToString("")
    private fun splitCommands(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        val parts = if ('' in raw) raw.split('') else raw.split(';')
        return parts.filter { it.isNotEmpty() }
    }

    override suspend fun markClaimed(rewardId: String): Boolean =
        db.execute("UPDATE pending_rewards SET claimed = TRUE WHERE id = ?", rewardId) > 0

    override suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM pending_rewards WHERE id = ? AND uuid = ?",
            rewardId, uuid.toString()
        ) { true } ?: false

    override suspend fun wasDelivered(uuid: UUID, rewardId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM pending_rewards WHERE id = ? AND uuid = ? AND claimed = TRUE",
            rewardId, uuid.toString()
        ) { true } ?: false

    override suspend fun deleteAllForPlayer(uuid: UUID): Int =
        db.execute("DELETE FROM pending_rewards WHERE uuid = ?", uuid.toString())

    override suspend fun deleteExpired(maxAgeMillis: Long): Int {
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        return db.execute(
            "DELETE FROM pending_rewards WHERE claimed = FALSE AND created_at > 0 AND created_at < ?",
            cutoff
        )
    }

    override suspend fun tryClaimAndGetCommands(rewardId: String): List<String>? {
        // First, atomically update: only succeeds if not already claimed
        val rowsAffected = db.execute(
            "UPDATE pending_rewards SET claimed = TRUE WHERE id = ? AND claimed = FALSE",
            rewardId
        )
        if (rowsAffected == 0) return null

        // If update succeeded, fetch the commands
        return db.queryOne(
            "SELECT commands FROM pending_rewards WHERE id = ?",
            rewardId
        ) { splitCommands(it.getString("commands")) }
    }

    private fun ResultSet.toPendingReward(): PendingReward {
        val createdAtRaw = try { getLong("created_at") } catch (_: Exception) { 0L }
        return PendingReward(
            id = getString("id"),
            uuid = UUID.fromString(getString("uuid")),
            seasonName = getString("season_name") ?: "",
            rewardType = getString("reward_type"),
            commands = splitCommands(getString("commands")),
            claimed = getBoolean("claimed"),
            createdAt = if (createdAtRaw > 0L) createdAtRaw else System.currentTimeMillis()
        )
    }
}
