package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.season.Season
import com.gashi.cobbleranked.core.repository.SeasonRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.time.LocalDate

class SqlSeasonRepository(private val db: SqlDatabase) : SeasonRepository {

    override suspend fun findCurrent(): Season? =
        db.queryOne("SELECT * FROM seasons WHERE is_active = TRUE ORDER BY id DESC LIMIT 1") { it.toSeason() }

    override suspend fun find(seasonId: Int): Season? =
        db.queryOne("SELECT * FROM seasons WHERE id = ?", seasonId) { it.toSeason() }

    override suspend fun create(season: Season): Int {
        val existingId = db.queryOne("SELECT id FROM seasons WHERE name = ?", season.name) { it.getInt("id") }
        if (existingId != null) {
            db.execute(
                "UPDATE seasons SET start_date = ?, end_date = ?, is_active = ? WHERE id = ?",
                season.startDate.toString(), season.endDate.toString(), season.isActive, existingId
            )
            return existingId
        }
        return db.executeWithGeneratedKey(
            "INSERT INTO seasons (name, start_date, end_date, is_active) VALUES (?, ?, ?, ?)",
            season.name, season.startDate.toString(), season.endDate.toString(), season.isActive
        )
    }

    override suspend fun update(season: Season) {
        db.execute(
            "UPDATE seasons SET name = ?, start_date = ?, end_date = ?, is_active = ? WHERE id = ?",
            season.name, season.startDate.toString(), season.endDate.toString(), season.isActive, season.id
        )
    }

    override suspend fun markEnded(seasonId: Int) {
        db.execute("UPDATE seasons SET is_active = FALSE WHERE id = ?", seasonId)
    }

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
