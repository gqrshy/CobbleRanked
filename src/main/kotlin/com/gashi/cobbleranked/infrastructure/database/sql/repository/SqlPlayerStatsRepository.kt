package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.player.PlayerStats
import com.gashi.cobbleranked.core.repository.PlayerStatsRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

class SqlPlayerStatsRepository(private val db: SqlDatabase) : PlayerStatsRepository {

    override suspend fun find(uuid: UUID): PlayerStats? =
        db.queryOne("SELECT * FROM player_stats WHERE uuid = ?", uuid.toString()) { it.toPlayerStats() }

    override suspend fun save(stats: PlayerStats) {
        val sql = db.dialect.upsertSyntax(
            "player_stats",
            listOf("uuid", "total_matches", "total_wins", "last_played_at"),
            "uuid"
        )
        db.execute(sql, stats.uuid.toString(), stats.totalMatches, stats.totalWins, stats.lastPlayedAt?.toEpochMilli())
    }

    override suspend fun delete(uuid: UUID) {
        db.execute("DELETE FROM player_stats WHERE uuid = ?", uuid.toString())
    }

    override suspend fun findAll(): List<PlayerStats> =
        db.queryList("SELECT * FROM player_stats") { it.toPlayerStats() }

    private fun ResultSet.toPlayerStats() = PlayerStats(
        uuid = UUID.fromString(getString("uuid")),
        totalMatches = getInt("total_matches"),
        totalWins = getInt("total_wins"),
        lastPlayedAt = getLong("last_played_at").let { v ->
            if (wasNull() || v <= 0) null else Instant.ofEpochMilli(v)
        }
    )
}
