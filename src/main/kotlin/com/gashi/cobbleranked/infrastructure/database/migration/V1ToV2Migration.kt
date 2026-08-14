package com.gashi.cobbleranked.infrastructure.database.migration

import com.gashi.shaded.mongodb.client.MongoClients
import com.gashi.shaded.mongodb.client.MongoCollection
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.bson.Document
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URLDecoder
import java.sql.Connection
import java.sql.DriverManager

object V1ToV2Migration {

    private val logger = LoggerFactory.getLogger(V1ToV2Migration::class.java)

    enum class DatabaseType {
        SQLITE,
        MYSQL,
        MONGODB
    }

    data class DatabaseConfig(
        val type: DatabaseType,
        val sqlitePath: String? = null,
        val mysqlHost: String? = null,
        val mysqlPort: Int = 3306,
        val mysqlDatabase: String? = null,
        val mysqlUsername: String? = null,
        val mysqlPassword: String? = null,
        val mongoUri: String? = null,
        val mongoDatabase: String? = null
    ) {
        companion object {
            fun sqlite(path: String) = DatabaseConfig(
                type = DatabaseType.SQLITE,
                sqlitePath = path
            )

            fun mysql(host: String, port: Int, database: String, username: String, password: String) = DatabaseConfig(
                type = DatabaseType.MYSQL,
                mysqlHost = host,
                mysqlPort = port,
                mysqlDatabase = database,
                mysqlUsername = username,
                mysqlPassword = password
            )

            fun mongodb(uri: String, database: String) = DatabaseConfig(
                type = DatabaseType.MONGODB,
                mongoUri = uri,
                mongoDatabase = database
            )
        }
    }

    data class V1FormatStats(
        val eloPoints: Double,
        val totalWins: Int,
        val totalLosses: Int,
        val winStreak: Int,
        val highestElo: Double,
        val firstPlayTimestamp: Long,
        val lastPlayTimestamp: Long,
        val elosCollect: String,
        val glickoRating: Double,
        val glickoRD: Double,
        val glickoVolatility: Double,
        val casualWins: Int,
        val casualLosses: Int,
        val casualWinStreak: Int
    )

    data class V1PlayerStats(
        val eloPoints: Double,
        val winStreak: Int,
        val totalWins: Int,
        val totalLosses: Int,
        val winStreakReset: Boolean,
        val elosCollect: String,
        val fleeCount: Int,
        val fleePenaltyEndTime: Long,
        val lastFleeDecayTime: Long,
        val gamesPlayedToday: Int,
        val lastMatchTimestamp: Long,
        val dailyEloGained: Double,
        val lastDailyResetDate: Long
    )

    fun migrate(v1DbPath: String, v2DbPath: String, seasonName: String): MigrationResult {
        return migrate(
            v1Config = DatabaseConfig.sqlite(v1DbPath),
            v2Config = DatabaseConfig.sqlite(v2DbPath),
            seasonName = seasonName
        )
    }

    fun migrateMySQL(
        v1Host: String, v1Port: Int, v1Database: String, v1Username: String, v1Password: String,
        v2Host: String, v2Port: Int, v2Database: String, v2Username: String, v2Password: String,
        seasonName: String
    ): MigrationResult {
        return migrate(
            v1Config = DatabaseConfig.mysql(v1Host, v1Port, v1Database, v1Username, v1Password),
            v2Config = DatabaseConfig.mysql(v2Host, v2Port, v2Database, v2Username, v2Password),
            seasonName = seasonName
        )
    }

    fun migrateMongoDB(
        v1Uri: String, v1Database: String,
        v2Uri: String, v2Database: String,
        seasonName: String
    ): MigrationResult {
        return migrate(
            v1Config = DatabaseConfig.mongodb(v1Uri, v1Database),
            v2Config = DatabaseConfig.mongodb(v2Uri, v2Database),
            seasonName = seasonName
        )
    }

    fun migrate(v1Config: DatabaseConfig, v2Config: DatabaseConfig, seasonName: String): MigrationResult {
        logger.info("Starting v1 to v2 migration...")
        logger.info("  v1 type: ${v1Config.type}")
        logger.info("  v2 type: ${v2Config.type}")
        logger.info("  Season name: $seasonName")

        val result = MigrationResult()

        try {
            when {
                v1Config.type != DatabaseType.MONGODB && v2Config.type != DatabaseType.MONGODB -> {
                    migrateSqlToSql(v1Config, v2Config, seasonName, result)
                }
                v1Config.type == DatabaseType.MONGODB && v2Config.type == DatabaseType.MONGODB -> {
                    migrateMongoToMongo(v1Config, v2Config, seasonName, result)
                }
                v1Config.type != DatabaseType.MONGODB && v2Config.type == DatabaseType.MONGODB -> {
                    migrateSqlToMongo(v1Config, v2Config, seasonName, result)
                }
                v1Config.type == DatabaseType.MONGODB && v2Config.type != DatabaseType.MONGODB -> {
                    migrateMongoToSql(v1Config, v2Config, seasonName, result)
                }
            }

            logger.info("Migration completed!")
            logger.info("  Players migrated: ${result.playersMigrated}")
            logger.info("  Format stats migrated: ${result.formatStatsMigrated}")
            logger.info("  Seasons migrated: ${result.seasonsMigrated}")
            logger.info("  Errors: ${result.errors.size}")

        } catch (e: Exception) {
            logger.error("Migration failed: ${e.message}", e)
            result.errors.add("Migration failed: ${e.message}")
        }

        return result
    }

    private fun migrateSqlToSql(v1Config: DatabaseConfig, v2Config: DatabaseConfig, seasonName: String, result: MigrationResult) {
        getConnection(v1Config).use { v1Conn ->
            getConnection(v2Config).use { v2Conn ->
                val previousAutoCommit = v2Conn.autoCommit
                v2Conn.autoCommit = false
                try {
                    ensureV2SqlTablesExist(v2Conn, v2Config.type)
                    migrateSqlPlayerStats(v1Conn, v2Conn, v2Config.type, result)
                    migrateSqlFormatStats(v1Conn, v2Conn, v2Config.type, seasonName, result)
                    migrateSqlSeasons(v1Conn, v2Conn, v2Config.type, result)
                    ensureTargetSeasonActive(v2Conn, v2Config.type, seasonName, result)
                    v2Conn.commit()
                } catch (e: Exception) {
                    try {
                        v2Conn.rollback()
                        logger.error("Migration rolled back due to error: ${e.message}")
                    } catch (re: Exception) {
                        logger.error("Rollback failed: ${re.message}")
                    }
                    throw e
                } finally {
                    v2Conn.autoCommit = previousAutoCommit
                }
            }
        }
    }

    private fun ensureTargetSeasonActive(conn: Connection, dbType: DatabaseType, seasonName: String, result: MigrationResult) {
        logger.info("Ensuring target season '$seasonName' is active...")

        val deactivateSql = "UPDATE seasons SET is_active = FALSE WHERE name != ?"
        conn.prepareStatement(deactivateSql).use { stmt ->
            stmt.setString(1, seasonName)
            val updated = stmt.executeUpdate()
            if (updated > 0) {
                logger.info("Deactivated $updated other seasons")
            }
        }

        val checkSql = "SELECT id, is_active FROM seasons WHERE name = ?"
        conn.prepareStatement(checkSql).use { stmt ->
            stmt.setString(1, seasonName)
            val rs = stmt.executeQuery()
            if (rs.next()) {
                val isActive = rs.getBoolean("is_active")
                if (!isActive) {
                    val activateSql = "UPDATE seasons SET is_active = TRUE WHERE name = ?"
                    conn.prepareStatement(activateSql).use { updateStmt ->
                        updateStmt.setString(1, seasonName)
                        updateStmt.executeUpdate()
                        logger.info("Activated existing season: $seasonName")
                    }
                } else {
                    logger.info("Season '$seasonName' is already active")
                }
            } else {
                val insertSql = if (dbType == DatabaseType.MYSQL) {
                    "INSERT INTO seasons (name, start_date, end_date, is_active) VALUES (?, ?, ?, TRUE)"
                } else {
                    "INSERT INTO seasons (name, start_date, end_date, is_active) VALUES (?, ?, ?, 1)"
                }
                conn.prepareStatement(insertSql).use { insertStmt ->
                    insertStmt.setString(1, seasonName)
                    insertStmt.setString(2, "1980-01-01")
                    insertStmt.setString(3, "2099-12-31")
                    insertStmt.executeUpdate()
                    logger.info("Created new active season: $seasonName")
                    result.seasonsMigrated++
                }
            }
        }
    }

    private fun getConnection(config: DatabaseConfig): Connection {
        return when (config.type) {
            DatabaseType.SQLITE -> {
                Class.forName("org.sqlite.JDBC")
                DriverManager.getConnection("jdbc:sqlite:${config.sqlitePath}")
            }
            DatabaseType.MYSQL -> {
                Class.forName("com.mysql.cj.jdbc.Driver")
                DriverManager.getConnection(
                    "jdbc:mysql://${config.mysqlHost}:${config.mysqlPort}/${config.mysqlDatabase}?useSSL=false&allowPublicKeyRetrieval=true",
                    config.mysqlUsername,
                    config.mysqlPassword
                )
            }
            DatabaseType.MONGODB -> throw IllegalArgumentException("Use MongoDB-specific methods for MongoDB")
        }
    }

    private fun ensureV2SqlTablesExist(conn: Connection, dbType: DatabaseType) {
        val autoIncrement = if (dbType == DatabaseType.MYSQL) "AUTO_INCREMENT" else "AUTOINCREMENT"
        val varcharType = if (dbType == DatabaseType.MYSQL) "VARCHAR" else "TEXT"

        conn.createStatement().use { stmt ->
            stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS player_stats (
                    uuid $varcharType(36) PRIMARY KEY,
                    total_matches INT DEFAULT 0,
                    total_wins INT DEFAULT 0,
                    last_played_at BIGINT
                )
            """.trimIndent())

            stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS format_stats (
                    uuid $varcharType(36),
                    format $varcharType(32),
                    season_name $varcharType(64),
                    elo INT DEFAULT 1000,
                    rd DOUBLE DEFAULT 350.0,
                    volatility DOUBLE DEFAULT 0.06,
                    matches INT DEFAULT 0,
                    wins INT DEFAULT 0,
                    current_streak INT DEFAULT 0,
                    best_streak INT DEFAULT 0,
                    flee_count INT DEFAULT 0,
                    PRIMARY KEY (uuid, format, season_name)
                )
            """.trimIndent())

            stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS seasons (
                    id INTEGER PRIMARY KEY $autoIncrement,
                    name $varcharType(64) NOT NULL UNIQUE,
                    start_date DATE NOT NULL,
                    end_date DATE NOT NULL,
                    is_active BOOLEAN DEFAULT TRUE
                )
            """.trimIndent())
        }
    }

    private fun migrateSqlPlayerStats(v1Conn: Connection, v2Conn: Connection, dbType: DatabaseType, result: MigrationResult) {
        logger.info("Migrating player_stats...")

        val selectSql = "SELECT player_uuid, ranked_serialize, last_updated FROM player_ranked_stats"
        val insertSql = if (dbType == DatabaseType.MYSQL) {
            "INSERT INTO player_stats (uuid, total_matches, total_wins, last_played_at) VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE total_matches = VALUES(total_matches), total_wins = VALUES(total_wins), last_played_at = VALUES(last_played_at)"
        } else {
            "INSERT OR REPLACE INTO player_stats (uuid, total_matches, total_wins, last_played_at) VALUES (?, ?, ?, ?)"
        }

        v1Conn.createStatement().use { stmt ->
            val rs = stmt.executeQuery(selectSql)

            v2Conn.prepareStatement(insertSql).use { insertStmt ->
                while (rs.next()) {
                    try {
                        val uuid = rs.getString("player_uuid")
                        val serialized = rs.getString("ranked_serialize")
                        val v1Stats = parseV1PlayerStats(serialized)

                        insertStmt.setString(1, uuid)
                        insertStmt.setInt(2, v1Stats.totalWins + v1Stats.totalLosses)
                        insertStmt.setInt(3, v1Stats.totalWins)
                        insertStmt.setLong(4, v1Stats.lastMatchTimestamp)
                        insertStmt.executeUpdate()

                        result.playersMigrated++
                    } catch (e: Exception) {
                        val uuid = rs.getString("player_uuid")
                        logger.warn("Failed to migrate player $uuid: ${e.message}")
                        result.errors.add("Player $uuid: ${e.message}")
                    }
                }
            }
        }
    }

    private fun migrateSqlFormatStats(v1Conn: Connection, v2Conn: Connection, dbType: DatabaseType, seasonName: String, result: MigrationResult) {
        logger.info("Migrating format_stats...")

        val selectSql = "SELECT player_uuid, format, ranked_serialize FROM format_stats"
        val insertSql = if (dbType == DatabaseType.MYSQL) {
            """
            INSERT INTO format_stats (uuid, format, season_name, elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE elo = VALUES(elo), rd = VALUES(rd), volatility = VALUES(volatility),
                matches = VALUES(matches), wins = VALUES(wins), current_streak = VALUES(current_streak),
                best_streak = VALUES(best_streak), flee_count = VALUES(flee_count)
            """.trimIndent()
        } else {
            """
            INSERT OR REPLACE INTO format_stats
            (uuid, format, season_name, elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        }

        v1Conn.createStatement().use { stmt ->
            val rs = stmt.executeQuery(selectSql)

            v2Conn.prepareStatement(insertSql).use { insertStmt ->
                while (rs.next()) {
                    try {
                        val uuid = rs.getString("player_uuid")
                        val format = rs.getString("format")
                        val serialized = rs.getString("ranked_serialize")
                        val v1Stats = parseV1FormatStats(serialized)

                        insertStmt.setString(1, uuid)
                        insertStmt.setString(2, format)
                        insertStmt.setString(3, seasonName)
                        insertStmt.setInt(4, v1Stats.eloPoints.toInt())
                        insertStmt.setDouble(5, v1Stats.glickoRD)
                        insertStmt.setDouble(6, v1Stats.glickoVolatility)
                        insertStmt.setInt(7, v1Stats.totalWins + v1Stats.totalLosses)
                        insertStmt.setInt(8, v1Stats.totalWins)
                        insertStmt.setInt(9, v1Stats.winStreak)
                        insertStmt.setInt(10, v1Stats.winStreak)
                        insertStmt.setInt(11, 0)
                        insertStmt.executeUpdate()

                        result.formatStatsMigrated++
                    } catch (e: Exception) {
                        val uuid = rs.getString("player_uuid")
                        val format = rs.getString("format")
                        logger.warn("Failed to migrate format stats $uuid/$format: ${e.message}")
                        result.errors.add("FormatStats $uuid/$format: ${e.message}")
                    }
                }
            }
        }
    }

    private fun migrateSqlSeasons(v1Conn: Connection, v2Conn: Connection, dbType: DatabaseType, result: MigrationResult) {
        logger.info("Migrating seasons...")

        val selectSql = "SELECT season_name, start_date, end_date, is_active FROM seasons"
        val insertSql = if (dbType == DatabaseType.MYSQL) {
            "INSERT IGNORE INTO seasons (name, start_date, end_date, is_active) VALUES (?, ?, ?, ?)"
        } else {
            "INSERT OR IGNORE INTO seasons (name, start_date, end_date, is_active) VALUES (?, ?, ?, ?)"
        }

        try {
            v1Conn.createStatement().use { stmt ->
                val rs = stmt.executeQuery(selectSql)

                v2Conn.prepareStatement(insertSql).use { insertStmt ->
                    while (rs.next()) {
                        val name = rs.getString("season_name") ?: "Season ${result.seasonsMigrated + 1}"
                        val startDate = rs.getString("start_date")
                        val endDate = rs.getString("end_date")
                        val isActive = rs.getInt("is_active") == 1

                        insertStmt.setString(1, name)
                        insertStmt.setString(2, startDate)
                        insertStmt.setString(3, endDate)
                        insertStmt.setBoolean(4, isActive)
                        insertStmt.executeUpdate()

                        result.seasonsMigrated++
                    }
                }
            }
        } catch (e: Exception) {
            logger.warn("Failed to migrate seasons: ${e.message}")
            result.errors.add("Seasons: ${e.message}")
        }
    }

    private fun migrateMongoToMongo(v1Config: DatabaseConfig, v2Config: DatabaseConfig, seasonName: String, result: MigrationResult) {
        val v1Client = MongoClients.create(v1Config.mongoUri!!)
        val v2Client = MongoClients.create(v2Config.mongoUri!!)

        try {
            val v1Db = v1Client.getDatabase(v1Config.mongoDatabase!!)
            val v2Db = v2Client.getDatabase(v2Config.mongoDatabase!!)

            migrateMongoPlayerStats(v1Db, v2Db, result)
            migrateMongoFormatStats(v1Db, v2Db, seasonName, result)
            migrateMongoSeasons(v1Db, v2Db, result)
            ensureTargetSeasonActiveMongo(v2Db, seasonName, result)

        } finally {
            v1Client.close()
            v2Client.close()
        }
    }

    private fun ensureTargetSeasonActiveMongo(db: MongoDatabase, seasonName: String, result: MigrationResult) {
        logger.info("Ensuring target season '$seasonName' is active in MongoDB...")

        val collection = db.getCollection("seasons")

        collection.updateMany(
            Document("name", Document("\$ne", seasonName)),
            Document("\$set", Document("is_active", false))
        )

        val existing = collection.find(Document("name", seasonName)).first()
        if (existing != null) {
            val hasId = existing.getInteger("id") != null
            val isActive = existing.getBoolean("is_active", false)

            if (!hasId) {
                val nextId = getNextMongoSequence(db, "season_id")
                collection.updateOne(
                    Document("name", seasonName),
                    Document("\$set", Document("id", nextId).append("is_active", true))
                )
                logger.info("Added missing id ($nextId) and activated season: $seasonName")
            } else if (!isActive) {
                collection.updateOne(
                    Document("name", seasonName),
                    Document("\$set", Document("is_active", true))
                )
                logger.info("Activated existing season: $seasonName")
            } else {
                logger.info("Season '$seasonName' is already active")
            }
        } else {
            val nextId = getNextMongoSequence(db, "season_id")
            val seasonDoc = Document()
                .append("id", nextId)
                .append("name", seasonName)
                .append("start_date", "1980-01-01")
                .append("end_date", "2099-12-31")
                .append("is_active", true)
            collection.insertOne(seasonDoc)
            logger.info("Created new active season: $seasonName (id: $nextId)")
            result.seasonsMigrated++
        }
    }

    private fun getNextMongoSequence(db: MongoDatabase, name: String): Int {
        val countersCollection = db.getCollection("counters")
        val result = countersCollection.findOneAndUpdate(
            Document("_id", name),
            Document("\$inc", Document("seq", 1)),
            com.gashi.shaded.mongodb.client.model.FindOneAndUpdateOptions()
                .upsert(true)
                .returnDocument(com.gashi.shaded.mongodb.client.model.ReturnDocument.AFTER)
        )
        return result?.getInteger("seq") ?: 1
    }

    private fun migrateMongoPlayerStats(v1Db: MongoDatabase, v2Db: MongoDatabase, result: MigrationResult) {
        logger.info("Migrating MongoDB player_stats...")

        val v1Collection = v1Db.getCollection("player_ranked_stats")
        val v2Collection = v2Db.getCollection("player_stats")

        v1Collection.find().forEach { doc ->
            try {
                val uuid = doc.getString("player_uuid") ?: doc.getString("_id")
                val serialized = doc.getString("ranked_serialize")

                if (serialized != null) {
                    val v1Stats = parseV1PlayerStats(serialized)

                    val v2Doc = Document()
                        .append("_id", uuid)
                        .append("uuid", uuid)
                        .append("total_matches", v1Stats.totalWins + v1Stats.totalLosses)
                        .append("total_wins", v1Stats.totalWins)
                        .append("last_played_at", v1Stats.lastMatchTimestamp)

                    v2Collection.replaceOne(
                        Document("_id", uuid),
                        v2Doc,
                        com.gashi.shaded.mongodb.client.model.ReplaceOptions().upsert(true)
                    )

                    result.playersMigrated++
                }
            } catch (e: Exception) {
                logger.warn("Failed to migrate MongoDB player: ${e.message}")
                result.errors.add("MongoDB Player: ${e.message}")
            }
        }
    }

    private fun migrateMongoFormatStats(v1Db: MongoDatabase, v2Db: MongoDatabase, seasonName: String, result: MigrationResult) {
        logger.info("Migrating MongoDB format_stats...")

        val v1Collection = v1Db.getCollection("format_stats")
        val v2Collection = v2Db.getCollection("format_stats")

        v1Collection.find().forEach { doc ->
            try {
                val uuid = doc.getString("player_uuid")
                val format = doc.getString("format")
                val serialized = doc.getString("ranked_serialize")

                if (uuid != null && format != null && serialized != null) {
                    val v1Stats = parseV1FormatStats(serialized)
                    val docId = "${uuid}_${format}_${seasonName}"

                    val v2Doc = Document()
                        .append("_id", docId)
                        .append("uuid", uuid)
                        .append("format", format)
                        .append("season_name", seasonName)
                        .append("elo", v1Stats.eloPoints.toInt())
                        .append("rd", v1Stats.glickoRD)
                        .append("volatility", v1Stats.glickoVolatility)
                        .append("matches", v1Stats.totalWins + v1Stats.totalLosses)
                        .append("wins", v1Stats.totalWins)
                        .append("current_streak", v1Stats.winStreak)
                        .append("best_streak", v1Stats.winStreak)
                        .append("flee_count", 0)

                    v2Collection.replaceOne(
                        Document("_id", docId),
                        v2Doc,
                        com.gashi.shaded.mongodb.client.model.ReplaceOptions().upsert(true)
                    )

                    result.formatStatsMigrated++
                }
            } catch (e: Exception) {
                logger.warn("Failed to migrate MongoDB format stats: ${e.message}")
                result.errors.add("MongoDB FormatStats: ${e.message}")
            }
        }
    }

    private fun migrateMongoSeasons(v1Db: MongoDatabase, v2Db: MongoDatabase, result: MigrationResult) {
        logger.info("Migrating MongoDB seasons...")

        try {
            val v1Collection = v1Db.getCollection("seasons")
            val v2Collection = v2Db.getCollection("seasons")

            v1Collection.find().forEach { doc ->
                try {
                    val name = doc.getString("season_name") ?: "Season ${result.seasonsMigrated + 1}"

                    val existing = v2Collection.find(Document("name", name)).first()
                    val seasonId = existing?.getInteger("id") ?: getNextMongoSequence(v2Db, "season_id")

                    val v2Doc = Document()
                        .append("id", seasonId)
                        .append("name", name)
                        .append("start_date", doc.getString("start_date"))
                        .append("end_date", doc.getString("end_date"))
                        .append("is_active", doc.getBoolean("is_active", false))

                    v2Collection.replaceOne(
                        Document("name", name),
                        v2Doc,
                        com.gashi.shaded.mongodb.client.model.ReplaceOptions().upsert(true)
                    )

                    result.seasonsMigrated++
                } catch (e: Exception) {
                    logger.warn("Failed to migrate MongoDB season: ${e.message}")
                    result.errors.add("MongoDB Season: ${e.message}")
                }
            }
        } catch (e: Exception) {
            logger.warn("Failed to migrate MongoDB seasons: ${e.message}")
            result.errors.add("MongoDB Seasons: ${e.message}")
        }
    }

    private fun migrateSqlToMongo(v1Config: DatabaseConfig, v2Config: DatabaseConfig, seasonName: String, result: MigrationResult) {
        val v2Client = MongoClients.create(v2Config.mongoUri!!)

        try {
            val v2Db = v2Client.getDatabase(v2Config.mongoDatabase!!)

            getConnection(v1Config).use { v1Conn ->
                logger.info("Migrating SQL player_stats to MongoDB...")
                val playerCollection = v2Db.getCollection("player_stats")

                v1Conn.createStatement().use { stmt ->
                    val rs = stmt.executeQuery("SELECT player_uuid, ranked_serialize FROM player_ranked_stats")
                    while (rs.next()) {
                        try {
                            val uuid = rs.getString("player_uuid")
                            val serialized = rs.getString("ranked_serialize")
                            val v1Stats = parseV1PlayerStats(serialized)

                            val doc = Document()
                                .append("_id", uuid)
                                .append("uuid", uuid)
                                .append("total_matches", v1Stats.totalWins + v1Stats.totalLosses)
                                .append("total_wins", v1Stats.totalWins)
                                .append("last_played_at", v1Stats.lastMatchTimestamp)

                            playerCollection.replaceOne(
                                Document("_id", uuid),
                                doc,
                                com.gashi.shaded.mongodb.client.model.ReplaceOptions().upsert(true)
                            )
                            result.playersMigrated++
                        } catch (e: Exception) {
                            result.errors.add("SQL→MongoDB Player: ${e.message}")
                        }
                    }
                }

                logger.info("Migrating SQL format_stats to MongoDB...")
                val formatCollection = v2Db.getCollection("format_stats")

                v1Conn.createStatement().use { stmt ->
                    val rs = stmt.executeQuery("SELECT player_uuid, format, ranked_serialize FROM format_stats")
                    while (rs.next()) {
                        try {
                            val uuid = rs.getString("player_uuid")
                            val format = rs.getString("format")
                            val serialized = rs.getString("ranked_serialize")
                            val v1Stats = parseV1FormatStats(serialized)
                            val docId = "${uuid}_${format}_${seasonName}"

                            val doc = Document()
                                .append("_id", docId)
                                .append("uuid", uuid)
                                .append("format", format)
                                .append("season_name", seasonName)
                                .append("elo", v1Stats.eloPoints.toInt())
                                .append("rd", v1Stats.glickoRD)
                                .append("volatility", v1Stats.glickoVolatility)
                                .append("matches", v1Stats.totalWins + v1Stats.totalLosses)
                                .append("wins", v1Stats.totalWins)
                                .append("current_streak", v1Stats.winStreak)
                                .append("best_streak", v1Stats.winStreak)
                                .append("flee_count", 0)

                            formatCollection.replaceOne(
                                Document("_id", docId),
                                doc,
                                com.gashi.shaded.mongodb.client.model.ReplaceOptions().upsert(true)
                            )
                            result.formatStatsMigrated++
                        } catch (e: Exception) {
                            result.errors.add("SQL→MongoDB FormatStats: ${e.message}")
                        }
                    }
                }
            }

            ensureTargetSeasonActiveMongo(v2Db, seasonName, result)
        } finally {
            v2Client.close()
        }
    }

    private fun migrateMongoToSql(v1Config: DatabaseConfig, v2Config: DatabaseConfig, seasonName: String, result: MigrationResult) {
        val v1Client = MongoClients.create(v1Config.mongoUri!!)

        try {
            val v1Db = v1Client.getDatabase(v1Config.mongoDatabase!!)

            getConnection(v2Config).use { v2Conn ->
                ensureV2SqlTablesExist(v2Conn, v2Config.type)

                logger.info("Migrating MongoDB player_stats to SQL...")
                val insertPlayerSql = if (v2Config.type == DatabaseType.MYSQL) {
                    "INSERT INTO player_stats (uuid, total_matches, total_wins, last_played_at) VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE total_matches = VALUES(total_matches)"
                } else {
                    "INSERT OR REPLACE INTO player_stats (uuid, total_matches, total_wins, last_played_at) VALUES (?, ?, ?, ?)"
                }

                v1Db.getCollection("player_ranked_stats").find().forEach { doc ->
                    try {
                        val uuid = doc.getString("player_uuid") ?: doc.getString("_id")
                        val serialized = doc.getString("ranked_serialize")

                        if (serialized != null) {
                            val v1Stats = parseV1PlayerStats(serialized)

                            v2Conn.prepareStatement(insertPlayerSql).use { stmt ->
                                stmt.setString(1, uuid)
                                stmt.setInt(2, v1Stats.totalWins + v1Stats.totalLosses)
                                stmt.setInt(3, v1Stats.totalWins)
                                stmt.setLong(4, v1Stats.lastMatchTimestamp)
                                stmt.executeUpdate()
                            }
                            result.playersMigrated++
                        }
                    } catch (e: Exception) {
                        result.errors.add("MongoDB→SQL Player: ${e.message}")
                    }
                }

                logger.info("Migrating MongoDB format_stats to SQL...")
                val insertFormatSql = if (v2Config.type == DatabaseType.MYSQL) {
                    "INSERT INTO format_stats (uuid, format, season_name, elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE elo = VALUES(elo)"
                } else {
                    "INSERT OR REPLACE INTO format_stats (uuid, format, season_name, elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                }

                v1Db.getCollection("format_stats").find().forEach { doc ->
                    try {
                        val uuid = doc.getString("player_uuid")
                        val format = doc.getString("format")
                        val serialized = doc.getString("ranked_serialize")

                        if (uuid != null && format != null && serialized != null) {
                            val v1Stats = parseV1FormatStats(serialized)

                            v2Conn.prepareStatement(insertFormatSql).use { stmt ->
                                stmt.setString(1, uuid)
                                stmt.setString(2, format)
                                stmt.setString(3, seasonName)
                                stmt.setInt(4, v1Stats.eloPoints.toInt())
                                stmt.setDouble(5, v1Stats.glickoRD)
                                stmt.setDouble(6, v1Stats.glickoVolatility)
                                stmt.setInt(7, v1Stats.totalWins + v1Stats.totalLosses)
                                stmt.setInt(8, v1Stats.totalWins)
                                stmt.setInt(9, v1Stats.winStreak)
                                stmt.setInt(10, v1Stats.winStreak)
                                stmt.setInt(11, 0)
                                stmt.executeUpdate()
                            }
                            result.formatStatsMigrated++
                        }
                    } catch (e: Exception) {
                        result.errors.add("MongoDB→SQL FormatStats: ${e.message}")
                    }
                }

                ensureTargetSeasonActive(v2Conn, v2Config.type, seasonName, result)
            }
        } finally {
            v1Client.close()
        }
    }

    private fun parseV1PlayerStats(serialized: String): V1PlayerStats {
        val parts = serialized.split(",")

        return V1PlayerStats(
            eloPoints = parts.getOrNull(0)?.toDoubleOrNull() ?: 1000.0,
            winStreak = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            totalWins = parts.getOrNull(2)?.toIntOrNull() ?: 0,
            totalLosses = parts.getOrNull(3)?.toIntOrNull() ?: 0,
            winStreakReset = parts.getOrNull(4)?.toBooleanStrictOrNull() ?: false,
            elosCollect = parts.getOrNull(5) ?: "",
            fleeCount = parts.getOrNull(6)?.toIntOrNull() ?: 0,
            fleePenaltyEndTime = parts.getOrNull(7)?.toLongOrNull() ?: 0L,
            lastFleeDecayTime = parts.getOrNull(8)?.toLongOrNull() ?: 0L,
            gamesPlayedToday = parts.getOrNull(9)?.toIntOrNull() ?: 0,
            lastMatchTimestamp = parts.getOrNull(10)?.toLongOrNull() ?: 0L,
            dailyEloGained = parts.getOrNull(11)?.toDoubleOrNull() ?: 0.0,
            lastDailyResetDate = parts.getOrNull(12)?.toLongOrNull() ?: 0L
        )
    }

    private fun parseV1FormatStats(serialized: String): V1FormatStats {
        val parts = serialized.split(",")

        return V1FormatStats(
            eloPoints = parts.getOrNull(0)?.toDoubleOrNull() ?: 1000.0,
            totalWins = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            totalLosses = parts.getOrNull(2)?.toIntOrNull() ?: 0,
            winStreak = parts.getOrNull(3)?.toIntOrNull() ?: 0,
            highestElo = parts.getOrNull(4)?.toDoubleOrNull() ?: 1000.0,
            firstPlayTimestamp = parts.getOrNull(5)?.toLongOrNull() ?: 0L,
            lastPlayTimestamp = parts.getOrNull(6)?.toLongOrNull() ?: 0L,
            elosCollect = decodeElosCollect(parts.getOrNull(7) ?: ""),
            glickoRating = parts.getOrNull(8)?.toDoubleOrNull() ?: 1500.0,
            glickoRD = parts.getOrNull(9)?.toDoubleOrNull() ?: 350.0,
            glickoVolatility = parts.getOrNull(10)?.toDoubleOrNull() ?: 0.06,
            casualWins = parts.getOrNull(11)?.toIntOrNull() ?: 0,
            casualLosses = parts.getOrNull(12)?.toIntOrNull() ?: 0,
            casualWinStreak = parts.getOrNull(13)?.toIntOrNull() ?: 0
        )
    }

    private fun decodeElosCollect(encoded: String): String {
        return try {
            URLDecoder.decode(encoded, "UTF-8")
        } catch (e: Exception) {
            encoded
        }
    }

    data class MigrationResult(
        var playersMigrated: Int = 0,
        var formatStatsMigrated: Int = 0,
        var seasonsMigrated: Int = 0,
        val errors: MutableList<String> = mutableListOf()
    ) {
        val success: Boolean
            get() = errors.isEmpty()
    }

    data class SeasonConfigResult(
        var success: Boolean = false,
        var seasonName: String = "",
        var message: String = ""
    )

    fun migrateSeasonConfig(v1ConfigPath: String, v2ConfigPath: String): SeasonConfigResult {
        val result = SeasonConfigResult()

        try {
            val v1File = File(v1ConfigPath)
            if (!v1File.exists()) {
                result.message = "v1 config file not found: $v1ConfigPath"
                return result
            }

            val v1Content = v1File.readText()

            val timezone = extractJsonValue(v1Content, "timezone") ?: "Asia/Tokyo"

            val seasonName = extractSeasonName(v1Content)
            result.seasonName = seasonName

            val v2Content = generateV2SeasonConfig(seasonName, timezone)

            val v2File = File(v2ConfigPath)
            v2File.parentFile?.mkdirs()
            v2File.writeText(v2Content)

            result.success = true
            result.message = "Season config migrated: $seasonName"
            logger.info("Season config migrated successfully")
            logger.info("  v1: $v1ConfigPath")
            logger.info("  v2: $v2ConfigPath")
            logger.info("  Season name: $seasonName")
            logger.info("  Timezone: $timezone")

        } catch (e: Exception) {
            result.message = "Failed to migrate season config: ${e.message}"
            logger.error("Season config migration failed: ${e.message}", e)
        }

        return result
    }

    private fun extractSeasonName(v1Content: String): String {
        val scheduledMatch = Regex(""""scheduled_seasons"\s*:\s*\[\s*\{[^}]*"name"\s*:\s*"([^"]+)"""").find(v1Content)
        if (scheduledMatch != null) {
            return scheduledMatch.groupValues[1]
        }

        val recurringMatch = Regex(""""recurring_seasons"\s*:\s*\[\s*\{[^}]*"name"\s*:\s*"([^"]+)"""").find(v1Content)
        if (recurringMatch != null) {
            val name = recurringMatch.groupValues[1]
            return name.replace("{year}", java.time.Year.now().value.toString())
        }

        val legacyMatch = Regex(""""default_season_name"\s*:\s*"([^"]+)"""").find(v1Content)
        if (legacyMatch != null && legacyMatch.groupValues[1].isNotBlank()) {
            return legacyMatch.groupValues[1]
        }

        return "Migrated Season"
    }

    private fun extractJsonValue(content: String, key: String): String? {
        val match = Regex(""""$key"\s*:\s*"([^"]+)"""").find(content)
        return match?.groupValues?.get(1)
    }

    private fun generateV2SeasonConfig(seasonName: String, timezone: String): String {
        return """# CobbleRanked Reloaded v2.0 - Season Configuration
# Migrated from v1 configuration

checkIntervalMinutes: 1

# Server timezone in IANA format (e.g., "Asia/Tokyo", "America/New_York", "UTC")
timezone: "$timezone"

# Season schedule
# Date format: "YYYY-MM-DD" (starts at 00:00:00, ends at 23:59:59)
schedule:
  - name: "$seasonName"
    startDate: "1980-01-01"
    endDate: "2099-12-31 23:59:59"
    preset: "default"

# Season end behavior
onSeasonEnd:
  resetElo: false
  softResetElo: true
  softResetFactor: 0.5
  resetWinLoss: true
  resetStreak: true

offSeason:
  allowCasual: true
  allowRankedView: true

archive:
  enabled: true
  keepAllPlayers: false
  topPlayersCount: 100
  includeStatistics: true

announcements:
  enabled: true
  intervalMinutes: 30
  showRemainingDays: true
"""
    }
}
