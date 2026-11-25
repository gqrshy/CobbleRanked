package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.mission.PlayerMission
import com.gashi.cobbleranked.core.repository.MissionRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

class SqlMissionRepository(private val db: SqlDatabase) : MissionRepository {

    override suspend fun find(uuid: UUID, missionId: String): PlayerMission? =
        db.queryOne(
            "SELECT * FROM player_missions WHERE uuid = ? AND mission_id = ?",
            uuid.toString(), missionId
        ) { it.toPlayerMission() }

    override suspend fun save(mission: PlayerMission) {
        val sql = db.dialect.upsertSyntax(
            "player_missions",
            listOf("uuid", "mission_id", "progress", "completed", "claimed", "current_streak", "last_reset_at"),
            "uuid"
        )
        db.execute(
            sql, mission.uuid.toString(), mission.missionId, mission.progress,
            mission.completed, mission.claimed, mission.currentStreak, mission.lastResetAt.toEpochMilli()
        )
    }

    override suspend fun findAllByPlayer(uuid: UUID): List<PlayerMission> =
        db.queryList("SELECT * FROM player_missions WHERE uuid = ?", uuid.toString()) { it.toPlayerMission() }

    override suspend fun resetDaily(uuid: UUID) = resetByPrefix(uuid, "daily_%")

    override suspend fun resetWeekly(uuid: UUID) = resetByPrefix(uuid, "weekly_%")

    override suspend fun resetAllDaily() {
        db.execute(
            "UPDATE player_missions SET progress = 0, completed = FALSE, claimed = FALSE, current_streak = 0, last_reset_at = ? WHERE mission_id LIKE ?",
            Instant.now().toEpochMilli(), "daily_%"
        )
    }

    override suspend fun resetAllWeekly() {
        db.execute(
            "UPDATE player_missions SET progress = 0, completed = FALSE, claimed = FALSE, current_streak = 0, last_reset_at = ? WHERE mission_id LIKE ?",
            Instant.now().toEpochMilli(), "weekly_%"
        )
    }

    private suspend fun resetByPrefix(uuid: UUID, prefix: String) {
        db.execute(
            "UPDATE player_missions SET progress = 0, completed = FALSE, claimed = FALSE, current_streak = 0, last_reset_at = ? WHERE uuid = ? AND mission_id LIKE ?",
            Instant.now().toEpochMilli(), uuid.toString(), prefix
        )
    }

    override suspend fun tryClaimMission(uuid: UUID, missionId: String, ficha: String?): Boolean {
        // Atomically update: only succeeds if completed=TRUE and claimed=FALSE
        val sql = "UPDATE player_missions SET claimed = TRUE WHERE uuid = ? AND mission_id = ? AND completed = TRUE AND claimed = FALSE"
        if (ficha == null) return db.execute(sql, uuid.toString(), missionId) > 0
        // 2.4.37 · claim and its proof in one transaction: a note left by a stop is inserted only if this was stored
        return db.enTransaccion { conn ->
            val n = conn.prepareStatement(sql).use { st ->
                st.setString(1, uuid.toString())
                st.setString(2, missionId)
                st.executeUpdate()
            }
            if (n > 0) db.anotarFicha(conn, ficha, uuid.toString())
            n > 0
        }
    }

    override suspend fun isMilestoneClaimed(uuid: UUID, milestoneId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM claimed_milestones WHERE uuid = ? AND milestone_id = ?",
            uuid.toString(), milestoneId
        ) { true } ?: false

    override suspend fun claimMilestone(uuid: UUID, milestoneId: String, ficha: String?): Boolean {
        // CRITICAL FIX (audit B4): only swallow constraint-violation exceptions (= already
        // claimed). Connection drops or schema errors must NOT silently report success.
        val sql = "INSERT INTO claimed_milestones (uuid, milestone_id, claimed_at) VALUES (?, ?, ?)"
        return try {
            if (ficha == null) {
                db.execute(sql, uuid.toString(), milestoneId, Instant.now().toEpochMilli())
            } else {
                // 2.4.37 · claim and its proof in one transaction (a duplicate claim rolls both back)
                db.enTransaccion { conn ->
                    conn.prepareStatement(sql).use { st ->
                        st.setString(1, uuid.toString())
                        st.setString(2, milestoneId)
                        st.setLong(3, Instant.now().toEpochMilli())
                        st.executeUpdate()
                    }
                    db.anotarFicha(conn, ficha, uuid.toString())
                }
            }
            true
        } catch (e: java.sql.SQLIntegrityConstraintViolationException) {
            // Already claimed — duplicate primary key. Expected race-loser path.
            false
        } catch (e: java.sql.SQLException) {
            // SQLState 23xxx is the standard family for constraint violations across vendors.
            if (e.sqlState?.startsWith("23") == true) {
                false
            } else {
                com.gashi.cobbleranked.CobbleRankedMod.logger.error(
                    "[SqlMissionRepository] claimMilestone DB error for $uuid/$milestoneId (state=${e.sqlState}): ${e.message}", e
                )
                throw e
            }
        }
    }

    override suspend fun getClaimedMilestones(uuid: UUID): Set<String> =
        db.queryList(
            "SELECT milestone_id FROM claimed_milestones WHERE uuid = ?",
            uuid.toString()
        ) { it.getString("milestone_id") }.toSet()

    override suspend fun resetAllMilestones() {
        db.execute("DELETE FROM claimed_milestones")
    }

    override suspend fun resetClaimedMilestones(uuid: UUID): Int =
        db.execute("DELETE FROM claimed_milestones WHERE uuid = ?", uuid.toString())

    private fun ResultSet.toPlayerMission() = PlayerMission(
        uuid = UUID.fromString(getString("uuid")),
        missionId = getString("mission_id"),
        progress = getInt("progress"),
        completed = getBoolean("completed"),
        claimed = getBoolean("claimed"),
        currentStreak = getInt("current_streak"),
        lastResetAt = Instant.ofEpochMilli(getLong("last_reset_at"))
    )
}
