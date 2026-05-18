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
            listOf("id", "uuid", "season_name", "reward_type", "commands", "claimed"),
            "id"
        )
        return db.execute(sql, reward.id, reward.uuid.toString(), reward.seasonName,
            reward.rewardType, reward.commands.joinToString(";"), reward.claimed) > 0
    }

    override suspend fun markClaimed(rewardId: String): Boolean =
        db.execute("UPDATE pending_rewards SET claimed = TRUE WHERE id = ?", rewardId) > 0

    override suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM pending_rewards WHERE id = ? AND uuid = ?",
            rewardId, uuid.toString()
        ) { true } ?: false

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
        ) { it.getString("commands")?.split(";")?.filter { cmd -> cmd.isNotEmpty() } ?: emptyList() }
    }

    private fun ResultSet.toPendingReward() = PendingReward(
        id = getString("id"),
        uuid = UUID.fromString(getString("uuid")),
        seasonName = getString("season_name") ?: "",
        rewardType = getString("reward_type"),
        commands = getString("commands")?.split(";")?.filter { it.isNotEmpty() } ?: emptyList(),
        claimed = getBoolean("claimed")
    )
}
