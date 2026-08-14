package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.stats.BattlePokemonSnapshot
import com.gashi.cobbleranked.core.model.stats.BattleRecord
import com.gashi.cobbleranked.core.repository.UsageStatsRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.sql.ResultSet

class SqlUsageStatsRepository(private val db: SqlDatabase) : UsageStatsRepository {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun saveBattleRecord(record: BattleRecord) {
        val pokemonJson = json.encodeToString(record.pokemon)
        db.execute(
            "INSERT INTO battle_records (season_name, format, elo_tier, timestamp, pokemon_json, is_winner, player_uuid, opponent_uuid) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            record.seasonName, record.format, record.eloTier, record.timestamp, pokemonJson, record.isWinner, record.playerUuid, record.opponentUuid
        )
    }

    override suspend fun findBattleRecords(seasonName: String, format: String, minElo: Int, maxElo: Int): List<BattleRecord> =
        db.queryList(
            "SELECT * FROM battle_records WHERE season_name = ? AND format = ? AND elo_tier >= ? AND elo_tier <= ?",
            seasonName, format, minElo, maxElo
        ) { it.toBattleRecord() }

    override suspend fun countBattles(seasonName: String, format: String, minElo: Int, maxElo: Int): Int =
        db.queryOne(
            "SELECT COUNT(*) as cnt FROM battle_records WHERE season_name = ? AND format = ? AND elo_tier >= ? AND elo_tier <= ?",
            seasonName, format, minElo, maxElo
        ) { it.getInt("cnt") } ?: 0

    override suspend fun deleteOldRecords(beforeTimestamp: Long) {
        db.execute(
            "DELETE FROM battle_records WHERE timestamp < ?",
            beforeTimestamp
        )
    }

    override suspend fun deleteBySeason(seasonName: String) {
        db.execute(
            "DELETE FROM battle_records WHERE season_name = ?",
            seasonName
        )
    }

    override suspend fun findRecentMatchesByPlayer(playerUuid: String, limit: Int): List<BattleRecord> =
        db.queryList(
            "SELECT * FROM battle_records WHERE player_uuid = ? ORDER BY timestamp DESC LIMIT ?",
            playerUuid, limit
        ) { it.toBattleRecord() }

    override suspend fun countMatchesByPlayer(playerUuid: String): Int =
        db.queryOne(
            "SELECT COUNT(*) as cnt FROM battle_records WHERE player_uuid = ?",
            playerUuid
        ) { it.getInt("cnt") } ?: 0

    private fun ResultSet.toBattleRecord(): BattleRecord {
        val pokemonJson = getString("pokemon_json")
        val pokemon = json.decodeFromString<List<BattlePokemonSnapshot>>(pokemonJson)
        return BattleRecord(
            id = getLong("id"),
            seasonName = getString("season_name"),
            format = getString("format"),
            eloTier = getInt("elo_tier"),
            timestamp = getLong("timestamp"),
            pokemon = pokemon,
            isWinner = try { getBoolean("is_winner") } catch (_: Exception) { false },
            playerUuid = try { getString("player_uuid") } catch (_: Exception) { "" },
            opponentUuid = try { getString("opponent_uuid") } catch (_: Exception) { "" }
        )
    }
}
