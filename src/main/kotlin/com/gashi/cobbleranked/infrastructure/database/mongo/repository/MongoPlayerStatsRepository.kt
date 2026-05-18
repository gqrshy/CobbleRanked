package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.player.PlayerStats
import com.gashi.cobbleranked.core.repository.PlayerStatsRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.ReplaceOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document
import java.time.Instant
import java.util.UUID

class MongoPlayerStatsRepository(private val database: MongoDatabase) : PlayerStatsRepository {

    private val collection get() = database.getCollection("player_stats")

    override suspend fun find(uuid: UUID): PlayerStats? = withContext(Dispatchers.IO) {
        collection.find(Filters.eq("uuid", uuid.toString())).first()?.toPlayerStats()
    }

    override suspend fun save(stats: PlayerStats): Unit = withContext(Dispatchers.IO) {
        val doc = Document()
            .append("uuid", stats.uuid.toString())
            .append("total_matches", stats.totalMatches)
            .append("total_wins", stats.totalWins)
            .append("last_played_at", stats.lastPlayedAt?.toEpochMilli())

        collection.replaceOne(
            Filters.eq("uuid", stats.uuid.toString()),
            doc,
            ReplaceOptions().upsert(true)
        )
    }

    override suspend fun delete(uuid: UUID): Unit = withContext(Dispatchers.IO) {
        collection.deleteOne(Filters.eq("uuid", uuid.toString()))
    }

    override suspend fun findAll(): List<PlayerStats> = withContext(Dispatchers.IO) {
        collection.find().map { it.toPlayerStats() }.toList()
    }

    private fun Document.toPlayerStats() = PlayerStats(
        uuid = UUID.fromString(getString("uuid")),
        totalMatches = getInteger("total_matches", 0),
        totalWins = getInteger("total_wins", 0),
        lastPlayedAt = getLong("last_played_at")?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it) }
    )
}
