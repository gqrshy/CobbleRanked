package com.gashi.cobbleranked.infrastructure.database.mongo

import com.gashi.cobbleranked.core.repository.*
import com.gashi.cobbleranked.infrastructure.config.model.MongoDbConfig
import com.gashi.cobbleranked.infrastructure.database.Database
import com.gashi.cobbleranked.infrastructure.database.DatabaseType
import com.gashi.cobbleranked.infrastructure.database.mongo.repository.*
import com.gashi.shaded.mongodb.client.MongoClient
import com.gashi.shaded.mongodb.client.MongoClients
import com.gashi.shaded.mongodb.client.model.IndexOptions
import com.gashi.shaded.mongodb.client.MongoDatabase as MongoDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class MongoDatabase(private val config: MongoDbConfig) : Database {
    private val logger = LoggerFactory.getLogger("CobbleRanked-MongoDB")

    private var client: MongoClient? = null
    private var database: MongoDb? = null

    override val playerStatsRepository: PlayerStatsRepository by lazy {
        MongoPlayerStatsRepository(database!!)
    }

    override val formatStatsRepository: FormatStatsRepository by lazy {
        MongoFormatStatsRepository(database!!)
    }

    override val seasonRepository: SeasonRepository by lazy {
        MongoSeasonRepository(database!!)
    }

    override val rewardRepository: RewardRepository by lazy {
        MongoRewardRepository(database!!)
    }

    override val missionRepository: MissionRepository by lazy {
        MongoMissionRepository(database!!)
    }

    override val usageStatsRepository: UsageStatsRepository by lazy {
        MongoUsageStatsRepository(database!!)
    }

    override val cosmeticRepository: com.gashi.cobbleranked.core.repository.CosmeticRepository by lazy {
        com.gashi.cobbleranked.infrastructure.database.mongo.repository.MongoCosmeticRepository(database!!)
    }

    override suspend fun initialize() {
        try {
            val mongoClient = MongoClients.create(config.connectionString)
            client = mongoClient
            database = mongoClient.getDatabase(config.database)

            // Create indexes for better query performance
            createIndexes()

            logger.info("MongoDB connected to database: ${config.database}")
        } catch (e: Exception) {
            logger.error("Failed to connect to MongoDB: ${e.message}")
            throw e
        }
    }

    /**
     * One document per (uuid, format, season_name): upserts (save, incrementFleeCount) racing on a
     * non-unique index could create two. Duplicates left by older versions are collapsed first
     * (the most played, then highest-ELO document stays), then the old non-unique index on the same
     * keys is replaced by a unique one.
     */
    private fun ensureUniqueFormatStats(coll: com.gashi.shaded.mongodb.client.MongoCollection<com.gashi.shaded.bson.Document>) {
        val keyNames = listOf("uuid", "format", "season_name")
        try {
            val existing = coll.listIndexes().toList()
            val uniqueThere = existing.any { ix ->
                (ix.get("key") as? com.gashi.shaded.bson.Document)?.keys?.toList() == keyNames && ix.getBoolean("unique", false)
            }
            if (uniqueThere) return

            val groups = coll.aggregate(
                listOf(
                    com.gashi.shaded.bson.Document(
                        "\$group",
                        com.gashi.shaded.bson.Document(
                            "_id",
                            com.gashi.shaded.bson.Document("u", "\$uuid").append("f", "\$format").append("s", "\$season_name")
                        )
                            .append("docs", com.gashi.shaded.bson.Document("\$push",
                                com.gashi.shaded.bson.Document("id", "\$_id").append("m", "\$matches").append("e", "\$elo")))
                            .append("n", com.gashi.shaded.bson.Document("\$sum", 1))
                    ),
                    com.gashi.shaded.bson.Document("\$match", com.gashi.shaded.bson.Document("n", com.gashi.shaded.bson.Document("\$gt", 1)))
                )
            ).allowDiskUse(true)
            var removed = 0L
            for (g in groups) {
                val docs = g.getList("docs", com.gashi.shaded.bson.Document::class.java)
                    .sortedWith(
                        compareByDescending<com.gashi.shaded.bson.Document> { (it.get("m") as? Number)?.toInt() ?: 0 }
                            .thenByDescending { (it.get("e") as? Number)?.toInt() ?: 0 }
                    )
                val drop = docs.drop(1).map { it.get("id") }
                if (drop.isNotEmpty()) {
                    removed += coll.deleteMany(com.gashi.shaded.mongodb.client.model.Filters.`in`("_id", drop)).deletedCount
                }
            }
            if (removed > 0) logger.warn("format_stats: removed $removed duplicate document(s) before adding the unique index")

            existing.filter { ix ->
                (ix.get("key") as? com.gashi.shaded.bson.Document)?.keys?.toList() == keyNames
            }.forEach { ix -> coll.dropIndex(ix.getString("name")) }
            coll.createIndex(
                com.gashi.shaded.bson.Document("uuid", 1).append("format", 1).append("season_name", 1),
                IndexOptions().unique(true)
            )
        } catch (e: Exception) {
            logger.error("format_stats: unique (uuid, format, season_name) index not applied: ${e.message}")
        }
    }

    private fun createIndexes() {
        val db = database ?: return
        try {
            // Player stats indexes
            db.getCollection("player_stats").createIndex(
                com.gashi.shaded.bson.Document("uuid", 1)
            )

            // Format stats indexes
            db.getCollection("format_stats").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(com.gashi.shaded.bson.Document("format", 1).append("season_name", 1).append("elo", -1))
            }
            ensureUniqueFormatStats(db.getCollection("format_stats"))

            // Season indexes
            db.getCollection("seasons").apply {
                createIndex(com.gashi.shaded.bson.Document("is_active", 1))
            }

            // Pending rewards indexes
            db.getCollection("pending_rewards").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(com.gashi.shaded.bson.Document("uuid", 1).append("claimed", 1))
                // Unique index on id to prevent duplicate rewards
                createIndex(com.gashi.shaded.bson.Document("id", 1), IndexOptions().unique(true))
            }

            // Mission indexes
            db.getCollection("player_missions").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(com.gashi.shaded.bson.Document("uuid", 1).append("mission_id", 1))
                createIndex(com.gashi.shaded.bson.Document("mission_id", 1))
            }

            db.getCollection("claimed_milestones").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                // Unique compound index to prevent double claiming (equivalent to SQL PRIMARY KEY)
                createIndex(
                    com.gashi.shaded.bson.Document("uuid", 1).append("milestone_id", 1),
                    IndexOptions().unique(true)
                )
            }

            // Battle records indexes (for usage statistics)
            db.getCollection("battle_records").apply {
                createIndex(com.gashi.shaded.bson.Document("season_name", 1).append("format", 1).append("elo_tier", 1))
                createIndex(com.gashi.shaded.bson.Document("timestamp", 1))
            }

            logger.info("MongoDB indexes created successfully")
        } catch (e: Exception) {
            logger.warn("Failed to create some indexes: ${e.message}")
        }
    }

    override suspend fun isConnected(): Boolean = withContext(Dispatchers.IO) {
        try {
            client != null && database != null
        } catch (e: Exception) {
            false
        }
    }

    override fun getDatabaseType(): DatabaseType = DatabaseType.MONGODB

    override fun close() {
        try {
            client?.close()
            client = null
            database = null
            logger.info("MongoDB connection closed")
        } catch (e: Exception) {
            logger.error("Error closing MongoDB connection: ${e.message}")
        }
    }
}
