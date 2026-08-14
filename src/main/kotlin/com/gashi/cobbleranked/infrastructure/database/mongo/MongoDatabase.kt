package com.gashi.cobbleranked.infrastructure.database.mongo

import com.gashi.cobbleranked.core.repository.*
import com.gashi.cobbleranked.infrastructure.config.model.MongoDbConfig
import com.gashi.cobbleranked.infrastructure.database.Database
import com.gashi.cobbleranked.infrastructure.database.DatabaseType
import com.gashi.cobbleranked.infrastructure.database.mongo.repository.*
import com.gashi.cobbleranked.integration.gashilibs.GashiLibsIntegration
import com.gashi.gashilibs.api.v1.GashiMongo
import com.gashi.gashilibs.api.v1.MongoConfig
import com.gashi.shaded.mongodb.client.model.IndexOptions
import com.gashi.shaded.mongodb.client.MongoDatabase as MongoDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class MongoDatabase(private val config: MongoDbConfig) : Database {
    private val logger = LoggerFactory.getLogger("CobbleRanked-MongoDB")

    private var gashiMongo: GashiMongo? = null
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

    override suspend fun initialize() {
        try {
            val mongo = GashiLibsIntegration.service.mongo(
                MongoConfig.builder()
                    .connectionString(config.connectionString)
                    .defaultDatabase(config.database)
                    .optimizedForSystem()
                    .build()
            )
            gashiMongo = mongo
            database = mongo.getDatabase(config.database)

            createIndexes()

            logger.info("MongoDB connected to database: ${config.database}")
        } catch (e: Exception) {
            logger.error("Failed to connect to MongoDB: ${e.message}")
            throw e
        }
    }

    private fun createIndexes() {
        val db = database ?: return
        try {
            db.getCollection("player_stats").createIndex(
                com.gashi.shaded.bson.Document("uuid", 1)
            )

            db.getCollection("format_stats").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(com.gashi.shaded.bson.Document("format", 1).append("season_name", 1).append("elo", -1))
                createIndex(com.gashi.shaded.bson.Document("uuid", 1).append("format", 1).append("season_name", 1))
            }

            db.getCollection("seasons").apply {
                createIndex(com.gashi.shaded.bson.Document("is_active", 1))
            }

            db.getCollection("pending_rewards").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(com.gashi.shaded.bson.Document("uuid", 1).append("claimed", 1))
                createIndex(com.gashi.shaded.bson.Document("id", 1), IndexOptions().unique(true))
            }

            db.getCollection("player_missions").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(com.gashi.shaded.bson.Document("uuid", 1).append("mission_id", 1))
                createIndex(com.gashi.shaded.bson.Document("mission_id", 1))
            }

            db.getCollection("claimed_milestones").apply {
                createIndex(com.gashi.shaded.bson.Document("uuid", 1))
                createIndex(
                    com.gashi.shaded.bson.Document("uuid", 1).append("milestone_id", 1),
                    IndexOptions().unique(true)
                )
            }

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
        val db = database ?: return@withContext false
        try {
            db.runCommand(com.gashi.shaded.bson.Document("ping", 1))
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun getDatabaseType(): DatabaseType = DatabaseType.MONGODB

    override fun close() {
        try {
            gashiMongo?.close()
            gashiMongo = null
            database = null
            logger.info("MongoDB connection closed")
        } catch (e: Exception) {
            logger.error("Error closing MongoDB connection: ${e.message}")
        }
    }
}
