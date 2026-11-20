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

    /** True once the unique (uuid, format, season_name) index is verified; gates upserting increments. */
    @Volatile private var formatStatsUnique = false

    override val formatStatsRepository: FormatStatsRepository by lazy {
        MongoFormatStatsRepository(database!!) { formatStatsUnique }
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
     * non-unique index could create two. Adds a unique index on those keys when the data allows it.
     */
    private val UNIQUE_FORMAT_STATS_INDEX = "uniq_uuid_format_season"

    private fun ensureUniqueFormatStats(coll: com.gashi.shaded.mongodb.client.MongoCollection<com.gashi.shaded.bson.Document>) {
        val keyNames = listOf("uuid", "format", "season_name")
        try {
            val existing = coll.listIndexes().toList()
            // Only a FULL unique index counts: a partial one allows duplicates outside its filter.
            val uniqueThere = existing.any { ix ->
                (ix.get("key") as? com.gashi.shaded.bson.Document)?.keys?.toList() == keyNames &&
                    ix.getBoolean("unique", false) && !ix.containsKey("partialFilterExpression")
            }
            if (uniqueThere) { formatStatsUnique = true; return }

            val keys = com.gashi.shaded.bson.Document("uuid", 1).append("format", 1).append("season_name", 1)
            // Never deletes data. MongoDB refuses two indexes on the same keys that differ only in
            // `unique`, so the old one is swapped out; if duplicates already exist the unique build
            // fails, the plain index is put back and an admin must merge them by hand (logged).
            // Only the PLAIN index is dropped (never a unique one another instance just built), and
            // the unique one has its own name, so two servers booting together converge: the
            // second one's drop finds nothing (ignored) and its create of the same named unique
            // index is a no-op.
            existing.filter { ix ->
                (ix.get("key") as? com.gashi.shaded.bson.Document)?.keys?.toList() == keyNames &&
                    !ix.getBoolean("unique", false)
            }.forEach { ix -> try { coll.dropIndex(ix.getString("name")) } catch (_: Exception) {} }
            try {
                coll.createIndex(keys, IndexOptions().unique(true).name(UNIQUE_FORMAT_STATS_INDEX))
                formatStatsUnique = true
            } catch (e: Exception) {
                logger.error("format_stats: duplicate (uuid, format, season_name) documents exist, unique index not created; merge them by hand (${e.message})")
                try { coll.createIndex(keys) } catch (_: Exception) {}
            }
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
