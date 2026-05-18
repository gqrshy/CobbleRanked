package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.season.Season
import com.gashi.cobbleranked.core.repository.SeasonRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.Sorts
import com.gashi.shaded.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document
import java.time.LocalDate

class MongoSeasonRepository(private val database: MongoDatabase) : SeasonRepository {

    private val collection get() = database.getCollection("seasons")
    private val countersCollection get() = database.getCollection("counters")

    override suspend fun findCurrent(): Season? = withContext(Dispatchers.IO) {
        collection.find(Filters.eq("is_active", true))
            .sort(Sorts.descending("id"))
            .first()
            ?.toSeason()
    }

    override suspend fun find(seasonId: Int): Season? = withContext(Dispatchers.IO) {
        collection.find(Filters.eq("id", seasonId)).first()?.toSeason()
    }

    override suspend fun create(season: Season): Int = withContext(Dispatchers.IO) {
        val nextId = getNextSequence("season_id")

        val doc = Document()
            .append("id", nextId)
            .append("name", season.name)
            .append("start_date", season.startDate.toString())
            .append("end_date", season.endDate.toString())
            .append("is_active", season.isActive)

        collection.insertOne(doc)
        nextId
    }

    override suspend fun update(season: Season): Unit = withContext(Dispatchers.IO) {
        collection.updateOne(
            Filters.eq("id", season.id),
            Updates.combine(
                Updates.set("name", season.name),
                Updates.set("start_date", season.startDate.toString()),
                Updates.set("end_date", season.endDate.toString()),
                Updates.set("is_active", season.isActive)
            )
        )
    }

    override suspend fun markEnded(seasonId: Int): Unit = withContext(Dispatchers.IO) {
        collection.updateOne(
            Filters.eq("id", seasonId),
            Updates.set("is_active", false)
        )
    }

    override suspend fun findHistory(limit: Int): List<Season> = withContext(Dispatchers.IO) {
        collection.find()
            .sort(Sorts.descending("id"))
            .limit(limit)
            .map { it.toSeason() }
            .toList()
    }

    override suspend fun findLastEnded(): Season? = withContext(Dispatchers.IO) {
        collection.find(Filters.eq("is_active", false))
            .sort(Sorts.descending("id"))
            .first()
            ?.toSeason()
    }

    private fun getNextSequence(name: String): Int {
        val result = countersCollection.findOneAndUpdate(
            Filters.eq("_id", name),
            Updates.inc("seq", 1),
            com.gashi.shaded.mongodb.client.model.FindOneAndUpdateOptions()
                .upsert(true)
                .returnDocument(com.gashi.shaded.mongodb.client.model.ReturnDocument.AFTER)
        )
        return result?.getInteger("seq") ?: 1
    }

    private fun Document.toSeason() = Season(
        id = getInteger("id"),
        name = getString("name"),
        startDate = parseDate(getString("start_date")),
        endDate = parseDate(getString("end_date")),
        isActive = getBoolean("is_active", false)
    )

    /**
     * Parse date string that might include time (e.g., "2025-12-29" or "2025-12-29 23:30:01")
     */
    private fun parseDate(dateStr: String): LocalDate {
        // If string contains space (datetime format), extract just the date part
        val dateOnly = if (dateStr.contains(" ")) {
            dateStr.substringBefore(" ")
        } else {
            dateStr
        }
        return LocalDate.parse(dateOnly)
    }
}
