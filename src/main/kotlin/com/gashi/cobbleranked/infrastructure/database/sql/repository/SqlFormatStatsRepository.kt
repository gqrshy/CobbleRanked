package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.repository.DecayedEntry
import com.gashi.cobbleranked.core.repository.FormatStatsRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.util.UUID

class SqlFormatStatsRepository(private val db: SqlDatabase) : FormatStatsRepository {

    override suspend fun find(uuid: UUID, format: BattleFormat, seasonName: String): FormatStats? =
        db.queryOne(
            "SELECT * FROM format_stats WHERE uuid = ? AND format = ? AND season_name = ?",
            uuid.toString(), format.name, seasonName
        ) { it.toFormatStats() }

    override suspend fun save(stats: FormatStats) {
        val sql = db.dialect.upsertSyntax(
            "format_stats",
            listOf("uuid", "format", "season_name", "elo", "highest_elo", "rd", "volatility", "matches", "wins", "current_streak", "best_streak", "flee_count", "last_match_at"),
            "uuid"
        )
        db.execute(sql, stats.uuid.toString(), stats.format.name, stats.seasonName,
            stats.elo, stats.highestElo, stats.rd, stats.volatility, stats.matches, stats.wins, stats.currentStreak, stats.bestStreak, stats.fleeCount, stats.lastMatchAt)
    }

    override suspend fun findAllByPlayer(uuid: UUID, seasonName: String): List<FormatStats> =
        db.queryList(
            "SELECT * FROM format_stats WHERE uuid = ? AND season_name = ?",
            uuid.toString(), seasonName
        ) { it.toFormatStats() }

    override suspend fun findTopByFormat(format: BattleFormat, seasonName: String, limit: Int): List<FormatStats> =
        db.queryList(
            // matches > 0: the season soft-reset carries every past player into the new season with
            // matches=0 and up to ~1250 ELO. Without this filter they sat in the top and collected
            // season rewards without playing (Season 2: 110 of 200 rewards, Season 3: 35).
            "SELECT * FROM format_stats WHERE format = ? AND season_name = ? AND matches > 0 ORDER BY elo DESC, uuid ASC LIMIT ?",
            format.name, seasonName, limit
        ) { it.toFormatStats() }

    override suspend fun findTopEligibleByFormat(
        format: BattleFormat,
        seasonName: String,
        limit: Int,
        minMatches: Int,
        minWins: Int,
        minOpponents: Int
    ): List<FormatStats> =
        db.queryList(
            // Distinct opponents come from battle_records (one row per player per ranked match).
            "SELECT f.* FROM format_stats f WHERE f.format = ? AND f.season_name = ? AND f.matches > 0 " +
                "AND f.matches >= ? AND f.wins >= ? " +
                "AND (SELECT COUNT(DISTINCT b.opponent_uuid) FROM battle_records b WHERE b.player_uuid = f.uuid " +
                "AND b.format = f.format AND b.season_name = f.season_name AND b.opponent_uuid <> '' " +
                "AND b.opponent_uuid <> f.uuid) >= ? " +
                "ORDER BY f.elo DESC, f.uuid ASC LIMIT ?",
            format.name, seasonName, minMatches, minWins, minOpponents, limit
        ) { it.toFormatStats() }

    override suspend fun getRank(uuid: UUID, format: BattleFormat, seasonName: String): Int {
        // Not ranked without a match this season (same rule as findTopByFormat).
        val own = find(uuid, format, seasonName)?.takeIf { it.matches > 0 } ?: return 0
        val elo = own.elo
        return db.queryOne(
            "SELECT COUNT(*) + 1 as rank FROM format_stats WHERE format = ? AND season_name = ? AND matches > 0 AND elo > ?",
            format.name, seasonName, elo
        ) { it.getInt("rank") } ?: 0
    }

    override suspend fun findAllBySeason(seasonName: String): List<FormatStats> =
        db.queryList(
            "SELECT * FROM format_stats WHERE season_name = ?",
            seasonName
        ) { it.toFormatStats() }

    override suspend fun incrementFleeCount(uuid: UUID, format: BattleFormat, seasonName: String) {
        val d = FormatStats(uuid, format, seasonName)
        val cols = "uuid, format, season_name, elo, highest_elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count, last_match_at"
        val values = "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)"
        val sql = if (db.dialect is com.gashi.cobbleranked.infrastructure.database.sql.SqliteDialect) {
            "INSERT INTO format_stats ($cols) $values ON CONFLICT(uuid, format, season_name) DO UPDATE SET flee_count = COALESCE(flee_count, 0) + 1"
        } else {
            "INSERT INTO format_stats ($cols) $values ON DUPLICATE KEY UPDATE flee_count = COALESCE(flee_count, 0) + 1"
        }
        db.execute(sql, uuid.toString(), format.name, seasonName, d.elo, d.highestElo, d.rd, d.volatility,
            d.matches, d.wins, d.currentStreak, d.bestStreak, d.lastMatchAt)
    }

    override suspend fun decrementFleeCounts(seasonName: String, decayRate: Int) {
        val rows = db.execute(
            "UPDATE format_stats SET flee_count = CASE WHEN flee_count - ? < 0 THEN 0 ELSE flee_count - ? END WHERE season_name = ? AND flee_count > 0",
            decayRate, decayRate, seasonName
        )
        com.gashi.cobbleranked.CobbleRankedMod.logger.info("[FormatStats] Flee decay: updated $rows rows (rate=$decayRate, season=$seasonName)")
    }

    override suspend fun decayInactiveElo(
        seasonName: String,
        thresholdMs: Long,
        minimumElo: Int,
        decayPerDay: Int,
        floorElo: Int
    ): List<DecayedEntry> {
        val now = System.currentTimeMillis()
        val cutoffTime = now - thresholdMs
        val msPerDay = 86_400_000L

        // Find eligible players: above minimumElo, last match older than threshold
        // Exclude NULL last_match_at (pre-migration players without timestamp data)
        val inactive = db.queryList(
            "SELECT * FROM format_stats WHERE season_name = ? AND elo >= ? AND last_match_at IS NOT NULL AND last_match_at < ?",
            seasonName, minimumElo, cutoffTime
        ) { it.toFormatStats() }

        if (inactive.isEmpty()) return emptyList()

        val results = mutableListOf<DecayedEntry>()
        val decayBoundaryTime = now - thresholdMs
        for (stats in inactive) {
            val lastMatch = stats.lastMatchAt ?: continue
            val inactiveMs = now - lastMatch
            val daysPastThreshold = ((inactiveMs - thresholdMs) / msPerDay).toInt().coerceAtLeast(0)
            if (daysPastThreshold <= 0) continue

            val decay = daysPastThreshold * decayPerDay
            val newElo = (stats.elo - decay).coerceAtLeast(floorElo)
            if (newElo >= stats.elo) continue

            // Update elo and set last_match_at to decay boundary to prevent compounding.
            // Next run will only apply incremental decay instead of recalculating from original timestamp.
            db.execute(
                "UPDATE format_stats SET elo = ?, last_match_at = ? WHERE uuid = ? AND format = ? AND season_name = ?",
                newElo, decayBoundaryTime, stats.uuid.toString(), stats.format.name, seasonName
            )
            results.add(DecayedEntry(stats.uuid, stats.format, stats.elo, newElo))
        }

        com.gashi.cobbleranked.CobbleRankedMod.logger.info("[FormatStats] ELO decay: ${results.size} players decayed (season=$seasonName)")
        return results
    }

    private fun ResultSet.toFormatStats(): FormatStats {
        val formatName = getString("format")
        val format = BattleFormat.fromName(formatName)
            ?: throw IllegalStateException("Unknown battle format in database: $formatName")
        val elo = getInt("elo")
        val highestElo = try {
            val value = getInt("highest_elo")
            if (value > 0) value else elo
        } catch (_: Exception) { elo }
        return FormatStats(
            uuid = UUID.fromString(getString("uuid")),
            format = format,
            seasonName = getString("season_name"),
            elo = elo,
            highestElo = highestElo,
            rd = getDouble("rd"),
            volatility = getDouble("volatility"),
            matches = getInt("matches"),
            wins = getInt("wins"),
            currentStreak = getInt("current_streak"),
            bestStreak = getInt("best_streak"),
            fleeCount = try { getInt("flee_count") } catch (_: Exception) { 0 },
            lastMatchAt = try { getLong("last_match_at").let { if (it == 0L) null else it } } catch (_: Exception) { null }
        )
    }
}
