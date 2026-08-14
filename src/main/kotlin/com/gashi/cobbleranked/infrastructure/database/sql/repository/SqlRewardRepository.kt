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
            listOf("id", "uuid", "season_name", "reward_type", "commands", "claimed", "executed"),
            "id"
        )
        return db.execute(sql, reward.id, reward.uuid.toString(), reward.seasonName,
            reward.rewardType, reward.commands.joinToString(";"), reward.claimed, reward.executed) > 0
    }

    override suspend fun tryInsertPending(reward: PendingReward): Boolean {
        val sql = db.dialect.ignoreInsertSyntax(
            "pending_rewards",
            listOf("id", "uuid", "season_name", "reward_type", "commands", "claimed", "executed")
        )
        return db.execute(sql, reward.id, reward.uuid.toString(), reward.seasonName,
            reward.rewardType, reward.commands.joinToString(";"), reward.claimed, reward.executed) > 0
    }

    override suspend fun markClaimed(rewardId: String): Boolean =
        db.execute("UPDATE pending_rewards SET claimed = TRUE WHERE id = ?", rewardId) > 0

    override suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM pending_rewards WHERE id = ? AND uuid = ?",
            rewardId, uuid.toString()
        ) { true } ?: false

    override suspend fun tryClaimAndGetCommands(rewardId: String): List<String>? {
        return db.withConnection { conn ->
            val previousAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                val rowsAffected = conn.prepareStatement(
                    "UPDATE pending_rewards SET claimed = TRUE WHERE id = ? AND claimed = FALSE"
                ).use { stmt ->
                    stmt.setString(1, rewardId)
                    stmt.executeUpdate()
                }
                if (rowsAffected == 0) {
                    conn.rollback()
                    return@withConnection null
                }
                val commands = conn.prepareStatement(
                    "SELECT commands FROM pending_rewards WHERE id = ?"
                ).use { stmt ->
                    stmt.setString(1, rewardId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            rs.getString("commands")?.split(";")?.filter { it.isNotEmpty() } ?: emptyList()
                        } else emptyList()
                    }
                }
                conn.commit()
                commands
            } catch (e: Exception) {
                try { conn.rollback() } catch (_: Exception) {}
                throw e
            } finally {
                try { conn.autoCommit = previousAutoCommit } catch (_: Exception) {}
            }
        }
    }

    override suspend fun findClaimedNotExecuted(uuid: UUID): List<PendingReward> =
        db.queryList(
            "SELECT * FROM pending_rewards WHERE uuid = ? AND claimed = TRUE AND executed = FALSE",
            uuid.toString()
        ) { it.toPendingReward() }

    override suspend fun markExecuted(rewardId: String): Boolean =
        db.execute("UPDATE pending_rewards SET executed = TRUE WHERE id = ?", rewardId) > 0

    override suspend fun tryMarkExecutedAndGetCommands(rewardId: String): List<String>? {
        return db.withConnection { conn ->
            val previousAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                val rowsAffected = conn.prepareStatement(
                    "UPDATE pending_rewards SET executed = TRUE WHERE id = ? AND executed = FALSE"
                ).use { stmt ->
                    stmt.setString(1, rewardId)
                    stmt.executeUpdate()
                }
                if (rowsAffected == 0) {
                    conn.rollback()
                    return@withConnection null
                }
                val commands = conn.prepareStatement(
                    "SELECT commands FROM pending_rewards WHERE id = ?"
                ).use { stmt ->
                    stmt.setString(1, rewardId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            rs.getString("commands")?.split(";")?.filter { it.isNotEmpty() } ?: emptyList()
                        } else emptyList()
                    }
                }
                conn.commit()
                commands
            } catch (e: Exception) {
                try { conn.rollback() } catch (_: Exception) {}
                throw e
            } finally {
                try { conn.autoCommit = previousAutoCommit } catch (_: Exception) {}
            }
        }
    }

    private fun ResultSet.toPendingReward() = PendingReward(
        id = getString("id"),
        uuid = UUID.fromString(getString("uuid")),
        seasonName = getString("season_name") ?: "",
        rewardType = getString("reward_type"),
        commands = getString("commands")?.split(";")?.filter { it.isNotEmpty() } ?: emptyList(),
        claimed = getBoolean("claimed"),
        executed = try { getBoolean("executed") } catch (_: Exception) { getBoolean("claimed") }
    )
}
