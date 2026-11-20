package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.season.Season
import com.gashi.cobbleranked.core.repository.SeasonRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.time.LocalDate

class SqlSeasonRepository(private val db: SqlDatabase) : SeasonRepository {

    override suspend fun findCurrent(): Season? =
        db.queryOne("SELECT * FROM seasons WHERE is_active = TRUE ORDER BY id DESC LIMIT 1") { it.toSeason() }

    override suspend fun isClosedByName(name: String): Boolean =
        db.queryOne(
            "SELECT COUNT(*) AS n, SUM(CASE WHEN is_active = TRUE THEN 1 ELSE 0 END) AS act FROM seasons WHERE name = ?",
            name
        ) { it.getInt("n") > 0 && it.getInt("act") == 0 } ?: false

    override suspend fun find(seasonId: Int): Season? =
        db.queryOne("SELECT * FROM seasons WHERE id = ?", seasonId) { it.toSeason() }

    override suspend fun create(season: Season): Int =
        db.executeWithGeneratedKey(
            "INSERT INTO seasons (name, start_date, end_date, is_active) VALUES (?, ?, ?, ?)",
            season.name, season.startDate.toString(), season.endDate.toString(), season.isActive
        )

    override suspend fun update(season: Season) {
        db.execute(
            "UPDATE seasons SET name = ?, start_date = ?, end_date = ?, is_active = ? WHERE id = ?",
            season.name, season.startDate.toString(), season.endDate.toString(), season.isActive, season.id
        )
    }

    override suspend fun markEnded(seasonId: Int) {
        db.execute("UPDATE seasons SET is_active = FALSE WHERE id = ?", seasonId)
    }

    override suspend fun areRewardsDistributed(name: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM seasons WHERE name = ? AND rewards_distributed = TRUE",
            name
        ) { true } ?: false

    override suspend fun markRewardsDistributed(name: String) {
        db.execute("UPDATE seasons SET rewards_distributed = TRUE WHERE name = ?", name)
    }

    override suspend fun markEndedIfActiveByName(name: String): Boolean =
        // Atomic CAS by name: the first instance to run this closes ALL active rows for the season
        // and gets rows > 0; concurrent callers then match 0 rows. Also collapses legacy duplicates.
        db.execute(
            "UPDATE seasons SET is_active = FALSE WHERE name = ? AND is_active = TRUE",
            name
        ) > 0

    override suspend fun findHistory(limit: Int): List<Season> =
        db.queryList("SELECT * FROM seasons ORDER BY id DESC LIMIT ?", limit) { it.toSeason() }

    override suspend fun findLastEnded(): Season? =
        db.queryOne("SELECT * FROM seasons WHERE is_active = FALSE ORDER BY id DESC LIMIT 1") { it.toSeason() }

    private fun ResultSet.toSeason() = Season(
        id = getInt("id"),
        name = getString("name"),
        startDate = LocalDate.parse(getString("start_date")),
        endDate = LocalDate.parse(getString("end_date")),
        isActive = getBoolean("is_active")
    )
}
