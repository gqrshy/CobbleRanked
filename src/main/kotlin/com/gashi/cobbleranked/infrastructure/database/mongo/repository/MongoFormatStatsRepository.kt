package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.repository.DecayedEntry
import com.gashi.cobbleranked.core.repository.FormatStatsRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.ReplaceOptions
import com.gashi.shaded.mongodb.client.model.Sorts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document
import java.util.UUID

class MongoFormatStatsRepository(
    private val database: MongoDatabase,
    /** True once the unique (uuid, format, season_name) index exists (MongoDatabase verifies it). */
    private val uniqueIndexReady: () -> Boolean = { false }
) : FormatStatsRepository {

    private val collection get() = database.getCollection("format_stats")

    override suspend fun find(uuid: UUID, format: BattleFormat, seasonName: String): FormatStats? =
        withContext(Dispatchers.IO) {
            collection.find(
                Filters.and(
                    Filters.eq("uuid", uuid.toString()),
                    Filters.eq("format", format.name),
                    Filters.eq("season_name", seasonName)
                )
            ).first()?.toFormatStats()
        }

    override suspend fun save(stats: FormatStats): Unit = withContext(Dispatchers.IO) {
        val doc = Document()
            .append("uuid", stats.uuid.toString())
            .append("format", stats.format.name)
            .append("season_name", stats.seasonName)
            .append("elo", stats.elo)
            .append("highest_elo", stats.highestElo)
            .append("rd", stats.rd)
            .append("volatility", stats.volatility)
            .append("matches", stats.matches)
            .append("wins", stats.wins)
            .append("current_streak", stats.currentStreak)
            .append("best_streak", stats.bestStreak)
            .append("flee_count", stats.fleeCount)
            .append("last_match_at", stats.lastMatchAt)

        collection.replaceOne(
            Filters.and(
                Filters.eq("uuid", stats.uuid.toString()),
                Filters.eq("format", stats.format.name),
                Filters.eq("season_name", stats.seasonName)
            ),
            doc,
            ReplaceOptions().upsert(true)
        )
    }

    override suspend fun findAllByPlayer(uuid: UUID, seasonName: String): List<FormatStats> =
        withContext(Dispatchers.IO) {
            collection.find(
                Filters.and(
                    Filters.eq("uuid", uuid.toString()),
                    Filters.eq("season_name", seasonName)
                )
            ).map { it.toFormatStats() }.toList()
        }

    override suspend fun findTopByFormat(format: BattleFormat, seasonName: String, limit: Int): List<FormatStats> =
        withContext(Dispatchers.IO) {
            collection.find(
                Filters.and(
                    Filters.eq("format", format.name),
                    Filters.eq("season_name", seasonName),
                    // Same rule as the SQL repository: carried-over players with no match this
                    // season are not ranked.
                    Filters.gt("matches", 0)
                )
            )
                .sort(Sorts.orderBy(Sorts.descending("elo"), Sorts.ascending("uuid")))
                .limit(limit)
                .map { it.toFormatStats() }
                .toList()
        }

    override suspend fun getRank(uuid: UUID, format: BattleFormat, seasonName: String): Int =
        withContext(Dispatchers.IO) {
            val own = find(uuid, format, seasonName)?.takeIf { it.matches > 0 } ?: return@withContext 0
            val elo = own.elo
            val higherCount = collection.countDocuments(
                Filters.and(
                    Filters.eq("format", format.name),
                    Filters.eq("season_name", seasonName),
                    Filters.gt("elo", elo),
                    Filters.gt("matches", 0)
                )
            )
            (higherCount + 1).toInt()
        }

    override suspend fun findAllBySeason(seasonName: String): List<FormatStats> =
        withContext(Dispatchers.IO) {
            collection.find(Filters.eq("season_name", seasonName))
                .map { it.toFormatStats() }
                .toList()
        }

    override suspend fun incrementFleeCount(uuid: UUID, format: BattleFormat, seasonName: String): Unit =
        withContext(Dispatchers.IO) {
            val d = FormatStats(uuid, format, seasonName)
            val filter = Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("format", format.name),
                Filters.eq("season_name", seasonName)
            )
            fun keep(field: String, default: Any?) = Document("\$ifNull", listOf("\$$field", default))
            // Pipeline update (one atomic write): a null/missing flee_count counts as 0, existing
            // fields are kept, defaults only fill a document this upsert creates.
            val pipeline = listOf(
                Document(
                    "\$set", Document()
                        .append("flee_count", Document("\$add", listOf(keep("flee_count", 0), 1)))
                        .append("elo", keep("elo", d.elo))
                        // Migrated docs may lack highest_elo: fall back to their own elo, and to the
                        // default only when elo is missing too.
                        .append("highest_elo", Document("\$ifNull", listOf("\$highest_elo", keep("elo", d.highestElo))))
                        .append("rd", keep("rd", d.rd))
                        .append("volatility", keep("volatility", d.volatility))
                        .append("matches", keep("matches", d.matches))
                        .append("wins", keep("wins", d.wins))
                        .append("current_streak", keep("current_streak", d.currentStreak))
                        .append("best_streak", keep("best_streak", d.bestStreak))
                        .append("last_match_at", keep("last_match_at", d.lastMatchAt))
                )
            )
            // Without the verified unique index an upsert racing a save could create a second
            // document, so then only an existing document is updated.
            collection.updateOne(
                filter,
                pipeline,
                com.gashi.shaded.mongodb.client.model.UpdateOptions().upsert(uniqueIndexReady())
            )
            Unit
        }

    override suspend fun decrementFleeCounts(seasonName: String, decayRate: Int) =
        withContext(Dispatchers.IO) {
            val filter = Filters.and(
                Filters.eq("season_name", seasonName),
                Filters.gt("flee_count", 0)
            )
            val result = collection.updateMany(filter, Document("\$inc", Document("flee_count", -decayRate)))
            // Clamp negative values to 0 (in case decayRate > flee_count)
            collection.updateMany(
                Filters.and(Filters.eq("season_name", seasonName), Filters.lt("flee_count", 0)),
                Document("\$set", Document("flee_count", 0))
            )
            com.gashi.cobbleranked.CobbleRankedMod.logger.info("[FormatStats] Flee decay: updated ${result.modifiedCount} documents (rate=$decayRate, season=$seasonName)")
        }

    private fun Document.toFormatStats(): FormatStats {
        val elo = getInteger("elo", FormatStats.DEFAULT_ELO)
        return FormatStats(
            uuid = UUID.fromString(getString("uuid")),
            format = BattleFormat.fromName(getString("format")) ?: BattleFormat.SINGLES,
            seasonName = getString("season_name") ?: "",
            elo = elo,
            highestElo = getInteger("highest_elo", elo),
            rd = getDouble("rd") ?: 350.0,
            volatility = getDouble("volatility") ?: 0.06,
            matches = getInteger("matches", 0),
            wins = getInteger("wins", 0),
            currentStreak = getInteger("current_streak", 0),
            bestStreak = getInteger("best_streak", 0),
            fleeCount = getInteger("flee_count", 0),
            lastMatchAt = getLong("last_match_at")?.let { if (it == 0L) null else it }
        )
    }

    override suspend fun decayInactiveElo(
        seasonName: String,
        thresholdMs: Long,
        minimumElo: Int,
        decayPerDay: Int,
        floorElo: Int
    ): List<DecayedEntry> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cutoffTime = now - thresholdMs
        val msPerDay = 86_400_000L

        // Find eligible players: above minimumElo, last match older than threshold
        // Exclude NULL/missing last_match_at (pre-migration players without timestamp data)
        val filter = Filters.and(
            Filters.eq("season_name", seasonName),
            Filters.gte("elo", minimumElo),
            Filters.exists("last_match_at", true),
            Filters.ne("last_match_at", null),
            Filters.lt("last_match_at", cutoffTime)
        )

        val inactive = collection.find(filter).map { it.toFormatStats() }.toList()
        if (inactive.isEmpty()) return@withContext emptyList()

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

            // Update elo and set last_match_at to decay boundary to prevent compounding
            collection.updateOne(
                Filters.and(
                    Filters.eq("uuid", stats.uuid.toString()),
                    Filters.eq("format", stats.format.name),
                    Filters.eq("season_name", seasonName)
                ),
                Document("\$set", Document(mapOf("elo" to newElo, "last_match_at" to decayBoundaryTime)))
            )
            results.add(DecayedEntry(stats.uuid, stats.format, stats.elo, newElo))
        }

        com.gashi.cobbleranked.CobbleRankedMod.logger.info("[FormatStats] ELO decay: ${results.size} players decayed (season=$seasonName)")
        results
    }
}
