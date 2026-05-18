package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.stats.BattlePokemonSnapshot
import com.gashi.cobbleranked.core.model.stats.BattleRecord
import com.gashi.cobbleranked.core.repository.UsageStatsRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document

class MongoUsageStatsRepository(private val database: MongoDatabase) : UsageStatsRepository {

    private val collection get() = database.getCollection("battle_records")

    override suspend fun saveBattleRecord(record: BattleRecord): Unit = withContext(Dispatchers.IO) {
        val pokemonDocs = record.pokemon.map { poke ->
            Document()
                .append("species", poke.species)
                .append("ability", poke.ability)
                .append("item", poke.item)
                .append("moves", poke.moves)
                .append("nature", poke.nature)
                .append("evSpread", poke.evSpread)
        }

        val doc = Document()
            .append("season_name", record.seasonName)
            .append("format", record.format)
            .append("elo_tier", record.eloTier)
            .append("timestamp", record.timestamp)
            .append("pokemon", pokemonDocs)
            .append("is_winner", record.isWinner)
            .append("player_uuid", record.playerUuid)
            .append("opponent_uuid", record.opponentUuid)

        collection.insertOne(doc)
    }

    override suspend fun findBattleRecords(seasonName: String, format: String, minElo: Int, maxElo: Int): List<BattleRecord> =
        withContext(Dispatchers.IO) {
            collection.find(
                Filters.and(
                    Filters.eq("season_name", seasonName),
                    Filters.eq("format", format),
                    Filters.gte("elo_tier", minElo),
                    Filters.lte("elo_tier", maxElo)
                )
            ).map { it.toBattleRecord() }.toList()
        }

    override suspend fun countBattles(seasonName: String, format: String, minElo: Int, maxElo: Int): Int =
        withContext(Dispatchers.IO) {
            collection.countDocuments(
                Filters.and(
                    Filters.eq("season_name", seasonName),
                    Filters.eq("format", format),
                    Filters.gte("elo_tier", minElo),
                    Filters.lte("elo_tier", maxElo)
                )
            ).toInt()
        }

    override suspend fun deleteOldRecords(beforeTimestamp: Long): Unit = withContext(Dispatchers.IO) {
        collection.deleteMany(Filters.lt("timestamp", beforeTimestamp))
    }

    override suspend fun deleteBySeason(seasonName: String): Unit = withContext(Dispatchers.IO) {
        collection.deleteMany(Filters.eq("season_name", seasonName))
    }

    override suspend fun findRecentMatchesByPlayer(playerUuid: String, limit: Int): List<BattleRecord> =
        withContext(Dispatchers.IO) {
            collection.find(Filters.eq("player_uuid", playerUuid))
                .sort(Document("timestamp", -1))
                .limit(limit)
                .map { it.toBattleRecord() }
                .toList()
        }

    override suspend fun countMatchesByPlayer(playerUuid: String): Int =
        withContext(Dispatchers.IO) {
            collection.countDocuments(Filters.eq("player_uuid", playerUuid)).toInt()
        }

    @Suppress("UNCHECKED_CAST")
    private fun Document.toBattleRecord(): BattleRecord {
        val pokemonList = (get("pokemon") as? List<Document>)?.map { doc ->
            BattlePokemonSnapshot(
                species = doc.getString("species") ?: "",
                ability = doc.getString("ability") ?: "",
                item = doc.getString("item") ?: "None",
                moves = (doc.get("moves") as? List<String>) ?: emptyList(),
                nature = doc.getString("nature") ?: "",
                evSpread = doc.getString("evSpread") ?: ""
            )
        } ?: emptyList()

        return BattleRecord(
            id = getObjectId("_id")?.timestamp?.toLong() ?: 0,
            seasonName = getString("season_name") ?: "",
            format = getString("format") ?: "",
            eloTier = getInteger("elo_tier", 1000),
            timestamp = getLong("timestamp") ?: 0L,
            pokemon = pokemonList,
            isWinner = getBoolean("is_winner", false),
            playerUuid = getString("player_uuid") ?: "",
            opponentUuid = getString("opponent_uuid") ?: ""
        )
    }
}
