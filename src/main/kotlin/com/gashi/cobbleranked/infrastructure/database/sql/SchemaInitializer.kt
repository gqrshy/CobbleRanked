package com.gashi.cobbleranked.infrastructure.database.sql

import org.slf4j.LoggerFactory
import java.sql.Connection

object SchemaInitializer {
    private val logger = LoggerFactory.getLogger(SchemaInitializer::class.java)

    fun initialize(conn: Connection, dialect: SqlDialect) {
        val autoInc = dialect.autoIncrementKeyword

        // FIX (critical): create the base schema FIRST with idempotent `CREATE TABLE IF NOT EXISTS`,
        // THEN run the column migrations. Previously the migrations ran BEFORE these CREATEs; a
        // destructive SQLite recreate-table migration could DROP format_stats, and if any later
        // step threw before this block, the table was left PERMANENTLY missing across restarts
        // ("no such table: format_stats" — breaking setelo, redistribute, leaderboards, everything).
        // Creating tables first guarantees they always exist; on fresh/repaired DBs every column is
        // already present so the destructive migrations below simply skip.
        conn.createStatement().use { stmt ->
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS player_stats (
                    uuid VARCHAR(36) PRIMARY KEY,
                    total_matches INT DEFAULT 0,
                    total_wins INT DEFAULT 0,
                    last_played_at BIGINT
                )
            """.trimIndent())

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS format_stats (
                    uuid VARCHAR(36),
                    format VARCHAR(32),
                    season_name VARCHAR(64),
                    elo INT DEFAULT 1000,
                    highest_elo INT DEFAULT 1000,
                    rd DOUBLE DEFAULT 350.0,
                    volatility DOUBLE DEFAULT 0.06,
                    matches INT DEFAULT 0,
                    wins INT DEFAULT 0,
                    current_streak INT DEFAULT 0,
                    best_streak INT DEFAULT 0,
                    flee_count INT DEFAULT 0,
                    last_match_at BIGINT DEFAULT NULL,
                    PRIMARY KEY (uuid, format, season_name)
                )
            """.trimIndent())

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS seasons (
                    id INTEGER PRIMARY KEY $autoInc,
                    name VARCHAR(64) NOT NULL UNIQUE,
                    start_date DATE NOT NULL,
                    end_date DATE NOT NULL,
                    is_active BOOLEAN DEFAULT TRUE,
                    rewards_distributed BOOLEAN DEFAULT FALSE
                )
            """.trimIndent())

            // Existing installs: add the column (backfilled TRUE so already-paid seasons are never
            // re-distributed by the startup reconciliation).
            migrateSeasonsRewardsDistributed(conn, dialect)

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS pending_rewards (
                    id VARCHAR(128) PRIMARY KEY,
                    uuid VARCHAR(36) NOT NULL,
                    season_name VARCHAR(64),
                    reward_type VARCHAR(32),
                    commands TEXT,
                    claimed BOOLEAN DEFAULT FALSE,
                    created_at BIGINT DEFAULT 0
                )
            """.trimIndent())

            // Migration: add created_at column to existing pending_rewards tables.
            migratePendingRewardsCreatedAt(conn, dialect)

            // Purchasable cosmetic battle effects: ownership + equipped state. Lives in the shared
            // DB so a purchase on one region is instantly valid on every other one.
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS player_cosmetics (
                    uuid VARCHAR(36) NOT NULL,
                    cosmetic_id VARCHAR(64) NOT NULL,
                    equipped BOOLEAN DEFAULT FALSE,
                    acquired_at BIGINT DEFAULT 0,
                    PRIMARY KEY (uuid, cosmetic_id)
                )
            """.trimIndent())

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS player_missions (
                    uuid VARCHAR(36),
                    mission_id VARCHAR(64),
                    progress INT DEFAULT 0,
                    completed BOOLEAN DEFAULT FALSE,
                    claimed BOOLEAN DEFAULT FALSE,
                    current_streak INT DEFAULT 0,
                    last_reset_at BIGINT,
                    PRIMARY KEY (uuid, mission_id)
                )
            """.trimIndent())

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS claimed_milestones (
                    uuid VARCHAR(36),
                    milestone_id VARCHAR(64),
                    claimed_at BIGINT,
                    PRIMARY KEY (uuid, milestone_id)
                )
            """.trimIndent())

            // 2.4.37 · Proof that a reserved claim (mission, milestone, mailbox row) was written: stored in the same
            // transaction as the claim, read when a note left by a stop decides whether to insert its prize.
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS entrega_fichas (
                    ficha VARCHAR(128) PRIMARY KEY,
                    uuid VARCHAR(36) NOT NULL,
                    creado BIGINT NOT NULL
                )
            """.trimIndent())

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS battle_records (
                    id INTEGER PRIMARY KEY $autoInc,
                    season_name VARCHAR(64) NOT NULL,
                    format VARCHAR(32) NOT NULL,
                    elo_tier INT NOT NULL,
                    timestamp BIGINT NOT NULL,
                    pokemon_json TEXT NOT NULL,
                    is_winner BOOLEAN DEFAULT FALSE,
                    player_uuid VARCHAR(36) DEFAULT '',
                    opponent_uuid VARCHAR(36) DEFAULT ''
                )
            """.trimIndent())

            // Create index for battle_records queries
            try {
                stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_battle_records_query
                    ON battle_records(season_name, format, elo_tier)
                """.trimIndent())
            } catch (e: Exception) {
                // Index might already exist
            }

            // Create index for format_stats leaderboard and ranking queries
            try {
                stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_format_stats_leaderboard
                    ON format_stats(format, season_name, elo DESC)
                """.trimIndent())
            } catch (e: Exception) {
                // Index might already exist
            }

            // Create index for format_stats player lookup
            try {
                stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_format_stats_player
                    ON format_stats(uuid, season_name)
                """.trimIndent())
            } catch (e: Exception) {
                // Index might already exist
            }

            // Create index for pending_rewards claim queries
            try {
                stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_pending_rewards_claim
                    ON pending_rewards(uuid, claimed)
                """.trimIndent())
            } catch (e: Exception) {
                // Index might already exist
            }
        }

        // Column migrations run AFTER the base tables exist (see note above). Each is
        // independently guarded (tableExists/hasColumn) and swallows its own errors, so a single
        // failing migration can never prevent the base schema from being present.
        migrateFromV1IfNeeded(conn, dialect)
        migratePendingRewardsIdColumn(conn, dialect)
        migrateToSeasonName(conn, dialect)
        migrateHighestEloColumn(conn, dialect)
        migrateIsWinnerColumn(conn, dialect)
        migrateLastMatchAtColumn(conn, dialect)
        migrateBattleRecordsUuidColumns(conn, dialect)
        cleanupPartialMigration(conn, dialect)
    }

    /**
     * Migrate from CobbleRanked v1 schema to v2 schema if needed.
     * v1 used different column names: season_id -> id, season_name -> name
     */
    private fun migrateFromV1IfNeeded(conn: Connection, dialect: SqlDialect) {
        try {
            // Skip if seasons table doesn't exist yet (fresh install)
            if (!tableExists(conn, "seasons")) return

            // Check if seasons table exists with v1 schema (has season_name column)
            val hasV1SeasonsSchema = hasColumn(conn, "seasons", "season_name")

            if (hasV1SeasonsSchema) {
                logger.info("[CobbleRanked] Detected v1 database schema, migrating to v2...")
                migrateSeasonsTable(conn, dialect)
                logger.info("[CobbleRanked] Migration completed successfully!")
            }
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] Schema migration check failed: ${e.message}")
        }
    }

    /**
     * Migrate from season_id (INT) to season_name (VARCHAR) for all tables.
     * This allows season identification by name instead of auto-increment ID.
     * Each table is checked independently to handle partial migrations.
     */
    private fun migrateToSeasonName(conn: Connection, dialect: SqlDialect) {
        try {
            // Skip if tables don't exist yet (fresh install)
            if (!tableExists(conn, "format_stats") && !tableExists(conn, "pending_rewards") && !tableExists(conn, "battle_records")) return

            // Check each table independently for season_id column
            val hasFormatStatsSeasonId = hasColumn(conn, "format_stats", "season_id")
            val hasPendingRewardsSeasonId = hasColumn(conn, "pending_rewards", "season_id")
            val hasBattleRecordsSeasonId = hasColumn(conn, "battle_records", "season_id")

            // Skip if no tables need migration
            if (!hasFormatStatsSeasonId && !hasPendingRewardsSeasonId && !hasBattleRecordsSeasonId) return

            logger.info("[CobbleRanked] Migrating from season_id to season_name...")
            logger.info("[CobbleRanked] Tables to migrate: format_stats=$hasFormatStatsSeasonId, pending_rewards=$hasPendingRewardsSeasonId, battle_records=$hasBattleRecordsSeasonId")

            when (dialect) {
                is MySqlDialect -> migrateToSeasonNameMySQL(conn, hasFormatStatsSeasonId, hasPendingRewardsSeasonId, hasBattleRecordsSeasonId)
                is SqliteDialect -> migrateToSeasonNameSQLite(conn, hasFormatStatsSeasonId, hasPendingRewardsSeasonId, hasBattleRecordsSeasonId)
            }

            logger.info("[CobbleRanked] Season name migration completed!")
        } catch (e: Exception) {
            logger.error("[CobbleRanked] Season name migration failed: ${e.message}", e)
        }
    }

    private fun migrateToSeasonNameMySQL(conn: Connection, migrateFormatStats: Boolean, migratePendingRewards: Boolean, migrateBattleRecords: Boolean) {
        conn.createStatement().use { stmt ->
            // format_stats: Add season_name column, populate from seasons table, drop season_id
            if (migrateFormatStats) {
                try {
                    stmt.execute("ALTER TABLE format_stats ADD COLUMN season_name VARCHAR(64)")
                    stmt.execute("""
                        UPDATE format_stats f
                        JOIN seasons s ON f.season_id = s.id
                        SET f.season_name = s.name
                    """.trimIndent())
                    // Set default for records without matching season
                    stmt.execute("UPDATE format_stats SET season_name = 'Unknown' WHERE season_name IS NULL")
                    stmt.execute("ALTER TABLE format_stats DROP PRIMARY KEY")
                    stmt.execute("ALTER TABLE format_stats ADD PRIMARY KEY (uuid, format, season_name)")
                    stmt.execute("ALTER TABLE format_stats DROP COLUMN season_id")
                    logger.info("[CobbleRanked] Migrated format_stats to season_name")
                } catch (e: Exception) {
                    logger.debug("format_stats migration: ${e.message}")
                }
            }

            // pending_rewards: Add season_name column, populate from seasons table, drop season_id
            if (migratePendingRewards) {
                try {
                    stmt.execute("ALTER TABLE pending_rewards ADD COLUMN season_name VARCHAR(64)")
                    stmt.execute("""
                        UPDATE pending_rewards p
                        JOIN seasons s ON p.season_id = s.id
                        SET p.season_name = s.name
                    """.trimIndent())
                    stmt.execute("UPDATE pending_rewards SET season_name = 'Unknown' WHERE season_name IS NULL")
                    stmt.execute("ALTER TABLE pending_rewards DROP COLUMN season_id")
                    logger.info("[CobbleRanked] Migrated pending_rewards to season_name")
                } catch (e: Exception) {
                    logger.debug("pending_rewards migration: ${e.message}")
                }
            }

            // battle_records: Add season_name column, populate from seasons table, drop season_id
            if (migrateBattleRecords) {
                try {
                    // Check if season_name column already exists (partial migration recovery)
                    val hasSeasonName = hasColumn(conn, "battle_records", "season_name")
                    if (!hasSeasonName) {
                        stmt.execute("ALTER TABLE battle_records ADD COLUMN season_name VARCHAR(64)")
                        stmt.execute("""
                            UPDATE battle_records b
                            JOIN seasons s ON b.season_id = s.id
                            SET b.season_name = s.name
                        """.trimIndent())
                        stmt.execute("UPDATE battle_records SET season_name = 'Unknown' WHERE season_name IS NULL")
                    }
                    // Always try to drop season_id if it still exists
                    try { stmt.execute("DROP INDEX idx_battle_records_query ON battle_records") } catch (_: Exception) {}
                    stmt.execute("ALTER TABLE battle_records DROP COLUMN season_id")
                    stmt.execute("CREATE INDEX idx_battle_records_query ON battle_records(season_name, format, elo_tier)")
                    logger.info("[CobbleRanked] Migrated battle_records to season_name")
                } catch (e: Exception) {
                    logger.debug("battle_records migration: ${e.message}")
                }
            }
        }
    }

    private fun migrateToSeasonNameSQLite(conn: Connection, migrateFormatStats: Boolean, migratePendingRewards: Boolean, migrateBattleRecords: Boolean) {
        conn.createStatement().use { stmt ->
            // SQLite requires table recreation for column changes

            // format_stats migration
            if (migrateFormatStats) {
                // Atomic recreate (see migrateHighestEloColumn): never leave format_stats dropped
                // on a mid-sequence failure. Clean leftover temp table from a prior aborted run.
                val prevAutoCommit = conn.autoCommit
                conn.autoCommit = false
                try {
                    stmt.execute("DROP TABLE IF EXISTS format_stats_new")
                    // Create temp table with new schema
                    stmt.execute("""
                        CREATE TABLE format_stats_new (
                            uuid VARCHAR(36),
                            format VARCHAR(32),
                            season_name VARCHAR(64),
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
                    // Copy data with season name lookup
                    stmt.execute("""
                        INSERT INTO format_stats_new (uuid, format, season_name, elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count)
                        SELECT f.uuid, f.format, COALESCE(s.name, 'Unknown'), f.elo, f.rd, f.volatility, f.matches, f.wins, f.current_streak, f.best_streak, f.flee_count
                        FROM format_stats f
                        LEFT JOIN seasons s ON f.season_id = s.id
                    """.trimIndent())
                    stmt.execute("DROP TABLE format_stats")
                    stmt.execute("ALTER TABLE format_stats_new RENAME TO format_stats")
                    conn.commit()
                    logger.info("[CobbleRanked] Migrated format_stats to season_name (SQLite)")
                } catch (e: Exception) {
                    conn.rollback()
                    logger.debug("SQLite format_stats migration: ${e.message}")
                } finally {
                    conn.autoCommit = prevAutoCommit
                }
            }

            // pending_rewards migration
            if (migratePendingRewards) {
                try {
                    stmt.execute("""
                        CREATE TABLE pending_rewards_new (
                            id VARCHAR(128) PRIMARY KEY,
                            uuid VARCHAR(36) NOT NULL,
                            season_name VARCHAR(64),
                            reward_type VARCHAR(32),
                            commands TEXT,
                            claimed BOOLEAN DEFAULT FALSE
                        )
                    """.trimIndent())
                    stmt.execute("""
                        INSERT INTO pending_rewards_new (id, uuid, season_name, reward_type, commands, claimed)
                        SELECT p.id, p.uuid, COALESCE(s.name, 'Unknown'), p.reward_type, p.commands, p.claimed
                        FROM pending_rewards p
                        LEFT JOIN seasons s ON p.season_id = s.id
                    """.trimIndent())
                    stmt.execute("DROP TABLE pending_rewards")
                    stmt.execute("ALTER TABLE pending_rewards_new RENAME TO pending_rewards")
                    logger.info("[CobbleRanked] Migrated pending_rewards to season_name (SQLite)")
                } catch (e: Exception) {
                    logger.debug("SQLite pending_rewards migration: ${e.message}")
                }
            }

            // battle_records migration
            if (migrateBattleRecords) {
                try {
                    stmt.execute("""
                        CREATE TABLE battle_records_new (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            season_name VARCHAR(64) NOT NULL,
                            format VARCHAR(32) NOT NULL,
                            elo_tier INT NOT NULL,
                            timestamp BIGINT NOT NULL,
                            pokemon_json TEXT NOT NULL
                        )
                    """.trimIndent())
                    stmt.execute("""
                        INSERT INTO battle_records_new (id, season_name, format, elo_tier, timestamp, pokemon_json)
                        SELECT b.id, COALESCE(s.name, 'Unknown'), b.format, b.elo_tier, b.timestamp, b.pokemon_json
                        FROM battle_records b
                        LEFT JOIN seasons s ON b.season_id = s.id
                    """.trimIndent())
                    stmt.execute("DROP TABLE battle_records")
                    stmt.execute("ALTER TABLE battle_records_new RENAME TO battle_records")
                    stmt.execute("CREATE INDEX idx_battle_records_query ON battle_records(season_name, format, elo_tier)")
                    logger.info("[CobbleRanked] Migrated battle_records to season_name (SQLite)")
                } catch (e: Exception) {
                    logger.debug("SQLite battle_records migration: ${e.message}")
                }
            }
        }
    }

    /**
     * Migrate pending_rewards.id column from VARCHAR(64) to VARCHAR(128) if needed.
     */
    /**
     * Add `created_at` column to pending_rewards if missing. Used by the 30-day expiration
     * cleanup task to identify stale unclaimed rows.
     */
    /**
     * Adds `seasons.rewards_distributed`, the marker that stops the startup reconciliation from
     * re-running distribution on every boot forever (which re-derived ranks from a live leaderboard
     * and handed out second season prizes).
     *
     * CRITICAL: existing rows are backfilled to TRUE. Every season already in the table has already
     * had its rewards distributed, so defaulting them to FALSE would make the very first boot after
     * this update re-distribute them — exactly the bug we are fixing.
     */
    private fun migrateSeasonsRewardsDistributed(conn: Connection, dialect: SqlDialect) {
        try {
            if (!tableExists(conn, "seasons")) return
            if (hasColumn(conn, "seasons", "rewards_distributed")) return

            logger.info("[CobbleRanked] Migrating seasons: adding rewards_distributed column...")
            conn.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE seasons ADD COLUMN rewards_distributed BOOLEAN DEFAULT FALSE")
                // Backfill: pre-existing seasons were already paid out — never reconcile them again.
                stmt.execute("UPDATE seasons SET rewards_distributed = TRUE")
            }
            logger.info("[CobbleRanked] seasons.rewards_distributed migration complete (existing seasons marked as already distributed)")
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] seasons.rewards_distributed migration failed (will retry next start): ${e.message}")
        }
    }

    private fun migratePendingRewardsCreatedAt(conn: Connection, dialect: SqlDialect) {
        try {
            if (!tableExists(conn, "pending_rewards")) return
            if (hasColumn(conn, "pending_rewards", "created_at")) return

            logger.info("[CobbleRanked] Migrating pending_rewards: adding created_at column...")
            conn.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE pending_rewards ADD COLUMN created_at BIGINT DEFAULT 0")
                // Backfill existing rows with current time so they aren't immediately expired.
                stmt.execute("UPDATE pending_rewards SET created_at = ${System.currentTimeMillis()} WHERE created_at = 0")
            }
            logger.info("[CobbleRanked] pending_rewards.created_at migration complete")
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] pending_rewards.created_at migration failed (will retry next start): ${e.message}")
        }
    }

    private fun migratePendingRewardsIdColumn(conn: Connection, dialect: SqlDialect) {
        try {
            // Skip if table doesn't exist yet (fresh install)
            if (!tableExists(conn, "pending_rewards")) return

            val meta = conn.metaData
            meta.getColumns(null, null, "pending_rewards", "id").use { rs ->
                if (rs.next()) {
                    val columnSize = rs.getInt("COLUMN_SIZE")
                    if (columnSize < 128) {
                        logger.info("[CobbleRanked] Migrating pending_rewards.id column to VARCHAR(128)...")
                        conn.createStatement().use { stmt ->
                            when (dialect) {
                                is MySqlDialect -> stmt.execute("ALTER TABLE pending_rewards MODIFY COLUMN id VARCHAR(128)")
                                is SqliteDialect -> {
                                    // SQLite doesn't support ALTER COLUMN, but VARCHAR size isn't enforced anyway
                                    logger.info("[CobbleRanked] SQLite does not enforce VARCHAR size limits, skipping migration")
                                }
                            }
                        }
                        logger.info("[CobbleRanked] Migration completed")
                    }
                }
            }
        } catch (e: Exception) {
            logger.debug("pending_rewards id column migration check failed: ${e.message}")
        }
    }

    /**
     * Migrate highest_elo column to format_stats table if needed.
     * For existing databases, adds the column and initializes it from current elo values.
     */
    private fun migrateHighestEloColumn(conn: Connection, dialect: SqlDialect) {
        try {
            // Skip if table doesn't exist yet (fresh install)
            if (!tableExists(conn, "format_stats")) return

            if (hasColumn(conn, "format_stats", "highest_elo")) return

            logger.info("[CobbleRanked] Migrating highest_elo column to format_stats...")
            conn.createStatement().use { stmt ->
                when (dialect) {
                    is MySqlDialect -> {
                        stmt.execute("ALTER TABLE format_stats ADD COLUMN highest_elo INT DEFAULT 1000")
                        stmt.execute("UPDATE format_stats SET highest_elo = elo WHERE highest_elo = 1000")
                    }
                    is SqliteDialect -> {
                        // SQLite requires table recreation for column additions. Run the whole
                        // drop+rename ATOMICALLY: a mid-sequence failure (e.g. failed RENAME)
                        // previously left format_stats dropped → "no such table: format_stats".
                        // Also drop any leftover temp table from a prior aborted run first.
                        val prevAutoCommit = conn.autoCommit
                        conn.autoCommit = false
                        try {
                            stmt.execute("DROP TABLE IF EXISTS format_stats_highest_elo")
                            stmt.execute("""
                                CREATE TABLE format_stats_highest_elo (
                                    uuid VARCHAR(36),
                                    format VARCHAR(32),
                                    season_name VARCHAR(64),
                                    elo INT DEFAULT 1000,
                                    highest_elo INT DEFAULT 1000,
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
                            stmt.execute("""
                                INSERT INTO format_stats_highest_elo
                                SELECT uuid, format, season_name, elo, elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count
                                FROM format_stats
                            """.trimIndent())
                            stmt.execute("DROP TABLE format_stats")
                            stmt.execute("ALTER TABLE format_stats_highest_elo RENAME TO format_stats")
                            conn.commit()
                        } catch (e: Exception) {
                            conn.rollback()
                            throw e
                        } finally {
                            conn.autoCommit = prevAutoCommit
                        }
                    }
                }
            }
            logger.info("[CobbleRanked] highest_elo column migration completed!")
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] highest_elo migration failed: ${e.message}")
        }
    }

    private fun migrateIsWinnerColumn(conn: Connection, dialect: SqlDialect) {
        // Skip if table doesn't exist yet (fresh install)
        if (!tableExists(conn, "battle_records")) return

        if (hasColumn(conn, "battle_records", "is_winner")) return
        try {
            conn.createStatement().use { stmt ->
                when (dialect) {
                    is MySqlDialect -> {
                        stmt.execute("ALTER TABLE battle_records ADD COLUMN is_winner BOOLEAN DEFAULT FALSE")
                    }
                    is SqliteDialect -> {
                        // SQLite doesn't support ADD COLUMN with DEFAULT before 3.23.
                        // Atomic recreate (see migrateHighestEloColumn): never leave battle_records
                        // dropped on a mid-sequence failure. Clean leftover temp first.
                        val autoInc = dialect.autoIncrementKeyword
                        val prevAutoCommit = conn.autoCommit
                        conn.autoCommit = false
                        try {
                            stmt.execute("DROP TABLE IF EXISTS battle_records_is_winner")
                            stmt.execute("""
                                CREATE TABLE battle_records_is_winner (
                                    id INTEGER PRIMARY KEY $autoInc,
                                    season_name VARCHAR(64) NOT NULL,
                                    format VARCHAR(32) NOT NULL,
                                    elo_tier INT NOT NULL,
                                    timestamp BIGINT NOT NULL,
                                    pokemon_json TEXT NOT NULL,
                                    is_winner BOOLEAN DEFAULT FALSE
                                )
                            """.trimIndent())
                            stmt.execute("""
                                INSERT INTO battle_records_is_winner (id, season_name, format, elo_tier, timestamp, pokemon_json, is_winner)
                                SELECT id, season_name, format, elo_tier, timestamp, pokemon_json, FALSE
                                FROM battle_records
                            """.trimIndent())
                            stmt.execute("DROP TABLE battle_records")
                            stmt.execute("ALTER TABLE battle_records_is_winner RENAME TO battle_records")
                            stmt.execute("CREATE INDEX IF NOT EXISTS idx_battle_records_query ON battle_records(season_name, format, elo_tier)")
                            conn.commit()
                        } catch (e: Exception) {
                            conn.rollback()
                            throw e
                        } finally {
                            conn.autoCommit = prevAutoCommit
                        }
                    }
                }
            }
            logger.info("[CobbleRanked] Added is_winner column to battle_records")
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] is_winner migration failed: ${e.message}")
        }
    }

    /**
     * Migrate last_match_at column to format_stats table if needed.
     * Used for ELO decay tracking — records when a player last played a match.
     */
    private fun migrateLastMatchAtColumn(conn: Connection, dialect: SqlDialect) {
        // Skip if table doesn't exist yet (fresh install)
        if (!tableExists(conn, "format_stats")) return

        if (hasColumn(conn, "format_stats", "last_match_at")) return
        try {
            logger.info("[CobbleRanked] Adding last_match_at column to format_stats...")
            conn.createStatement().use { stmt ->
                when (dialect) {
                    is MySqlDialect -> {
                        stmt.execute("ALTER TABLE format_stats ADD COLUMN last_match_at BIGINT DEFAULT NULL")
                    }
                    is SqliteDialect -> {
                        // Atomic drop+rename (see migrateHighestEloColumn): never leave
                        // format_stats dropped on a mid-sequence failure. Clean leftover temp first.
                        val prevAutoCommit = conn.autoCommit
                        conn.autoCommit = false
                        try {
                            stmt.execute("DROP TABLE IF EXISTS format_stats_last_match")
                            stmt.execute("""
                                CREATE TABLE format_stats_last_match (
                                    uuid VARCHAR(36),
                                    format VARCHAR(32),
                                    season_name VARCHAR(64),
                                    elo INT DEFAULT 1000,
                                    highest_elo INT DEFAULT 1000,
                                    rd DOUBLE DEFAULT 350.0,
                                    volatility DOUBLE DEFAULT 0.06,
                                    matches INT DEFAULT 0,
                                    wins INT DEFAULT 0,
                                    current_streak INT DEFAULT 0,
                                    best_streak INT DEFAULT 0,
                                    flee_count INT DEFAULT 0,
                                    last_match_at BIGINT DEFAULT NULL,
                                    PRIMARY KEY (uuid, format, season_name)
                                )
                            """.trimIndent())
                            stmt.execute("""
                                INSERT INTO format_stats_last_match
                                SELECT uuid, format, season_name, elo, highest_elo, rd, volatility, matches, wins, current_streak, best_streak, flee_count, NULL
                                FROM format_stats
                            """.trimIndent())
                            stmt.execute("DROP TABLE format_stats")
                            stmt.execute("ALTER TABLE format_stats_last_match RENAME TO format_stats")
                            conn.commit()
                        } catch (e: Exception) {
                            conn.rollback()
                            throw e
                        } finally {
                            conn.autoCommit = prevAutoCommit
                        }
                    }
                }
            }
            logger.info("[CobbleRanked] last_match_at column migration completed!")
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] last_match_at migration failed: ${e.message}")
        }
    }

    /**
     * Migrate player_uuid and opponent_uuid columns to battle_records for match history.
     */
    private fun migrateBattleRecordsUuidColumns(conn: Connection, dialect: SqlDialect) {
        // Skip if table doesn't exist yet (fresh install)
        if (!tableExists(conn, "battle_records")) return

        if (hasColumn(conn, "battle_records", "player_uuid")) return
        try {
            logger.info("[CobbleRanked] Adding player_uuid/opponent_uuid columns to battle_records...")
            conn.createStatement().use { stmt ->
                when (dialect) {
                    is MySqlDialect -> {
                        stmt.execute("ALTER TABLE battle_records ADD COLUMN player_uuid VARCHAR(36) DEFAULT ''")
                        stmt.execute("ALTER TABLE battle_records ADD COLUMN opponent_uuid VARCHAR(36) DEFAULT ''")
                        stmt.execute("CREATE INDEX IF NOT EXISTS idx_battle_records_player ON battle_records(player_uuid, timestamp DESC)")
                    }
                    is SqliteDialect -> {
                        val autoInc = dialect.autoIncrementKeyword
                        stmt.execute("""
                            CREATE TABLE battle_records_uuids (
                                id INTEGER PRIMARY KEY $autoInc,
                                season_name VARCHAR(64) NOT NULL,
                                format VARCHAR(32) NOT NULL,
                                elo_tier INT NOT NULL,
                                timestamp BIGINT NOT NULL,
                                pokemon_json TEXT NOT NULL,
                                is_winner BOOLEAN DEFAULT FALSE,
                                player_uuid VARCHAR(36) DEFAULT '',
                                opponent_uuid VARCHAR(36) DEFAULT ''
                            )
                        """.trimIndent())
                        stmt.execute("""
                            INSERT INTO battle_records_uuids (id, season_name, format, elo_tier, timestamp, pokemon_json, is_winner)
                            SELECT id, season_name, format, elo_tier, timestamp, pokemon_json, is_winner
                            FROM battle_records
                        """.trimIndent())
                        stmt.execute("DROP TABLE battle_records")
                        stmt.execute("ALTER TABLE battle_records_uuids RENAME TO battle_records")
                        stmt.execute("CREATE INDEX idx_battle_records_query ON battle_records(season_name, format, elo_tier)")
                        stmt.execute("CREATE INDEX idx_battle_records_player ON battle_records(player_uuid, timestamp DESC)")
                    }
                }
            }
            logger.info("[CobbleRanked] battle_records UUID columns migration completed!")
        } catch (e: Exception) {
            logger.warn("[CobbleRanked] battle_records UUID migration failed: ${e.message}")
        }
    }

    private fun tableExists(conn: Connection, table: String): Boolean {
        return try {
            val meta = conn.metaData
            meta.getTables(null, null, table, null).use { rs ->
                rs.next()
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun hasColumn(conn: Connection, table: String, column: String): Boolean {
        return try {
            val meta = conn.metaData
            meta.getColumns(null, null, table, column).use { rs ->
                rs.next()
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Cleanup partial migrations: if a table has BOTH season_id and season_name columns,
     * drop season_id to complete the migration. This handles cases where migration was
     * interrupted after adding season_name but before dropping season_id.
     */
    private fun cleanupPartialMigration(conn: Connection, dialect: SqlDialect) {
        try {
            // Skip if table doesn't exist yet (fresh install)
            if (!tableExists(conn, "battle_records")) return

            // Check for partial migration state in battle_records
            val hasBattleRecordsSeasonId = hasColumn(conn, "battle_records", "season_id")
            val hasBattleRecordsSeasonName = hasColumn(conn, "battle_records", "season_name")

            if (hasBattleRecordsSeasonId && hasBattleRecordsSeasonName) {
                logger.warn("[CobbleRanked] Detected partial migration in battle_records (has both season_id and season_name). Cleaning up...")
                conn.createStatement().use { stmt ->
                    when (dialect) {
                        is MySqlDialect -> {
                            // Fill any remaining NULL season_name values
                            stmt.execute("UPDATE battle_records SET season_name = 'Unknown' WHERE season_name IS NULL OR season_name = ''")
                            // Drop the old season_id column
                            try { stmt.execute("DROP INDEX idx_battle_records_query ON battle_records") } catch (_: Exception) {}
                            stmt.execute("ALTER TABLE battle_records DROP COLUMN season_id")
                            stmt.execute("CREATE INDEX idx_battle_records_query ON battle_records(season_name, format, elo_tier)")
                        }
                        is SqliteDialect -> {
                            // SQLite: recreate table without season_id
                            val autoInc = dialect.autoIncrementKeyword
                            stmt.execute("""
                                CREATE TABLE IF NOT EXISTS battle_records_cleanup (
                                    id INTEGER PRIMARY KEY $autoInc,
                                    season_name VARCHAR(64) NOT NULL,
                                    format VARCHAR(32) NOT NULL,
                                    elo_tier INT NOT NULL,
                                    timestamp BIGINT NOT NULL,
                                    pokemon_json TEXT NOT NULL
                                )
                            """.trimIndent())
                            stmt.execute("""
                                INSERT INTO battle_records_cleanup (id, season_name, format, elo_tier, timestamp, pokemon_json)
                                SELECT id, COALESCE(season_name, 'Unknown'), format, elo_tier, timestamp, pokemon_json
                                FROM battle_records
                            """.trimIndent())
                            stmt.execute("DROP TABLE battle_records")
                            stmt.execute("ALTER TABLE battle_records_cleanup RENAME TO battle_records")
                            stmt.execute("CREATE INDEX idx_battle_records_query ON battle_records(season_name, format, elo_tier)")
                        }
                    }
                }
                logger.info("[CobbleRanked] Cleaned up battle_records partial migration")
            }
        } catch (e: Exception) {
            logger.error("[CobbleRanked] Failed to cleanup partial migration: ${e.message}", e)
        }
    }

    private fun migrateSeasonsTable(conn: Connection, dialect: SqlDialect) {
        conn.createStatement().use { stmt ->
            when (dialect) {
                is MySqlDialect -> {
                    // MySQL: Use CHANGE COLUMN to rename
                    try {
                        stmt.execute("ALTER TABLE seasons CHANGE COLUMN season_id id INT AUTO_INCREMENT")
                    } catch (e: Exception) {
                        logger.debug("season_id column already migrated or doesn't exist")
                    }
                    try {
                        stmt.execute("ALTER TABLE seasons CHANGE COLUMN season_name name VARCHAR(64)")
                    } catch (e: Exception) {
                        logger.debug("season_name column already migrated or doesn't exist")
                    }
                }
                is SqliteDialect -> {
                    // SQLite: Need to recreate table (SQLite doesn't support RENAME COLUMN before 3.25)
                    // Create new table, copy data, drop old, rename new
                    try {
                        stmt.execute("""
                            CREATE TABLE IF NOT EXISTS seasons_v2 (
                                id INTEGER PRIMARY KEY AUTOINCREMENT,
                                name VARCHAR(64) NOT NULL,
                                start_date DATE NOT NULL,
                                end_date DATE NOT NULL,
                                is_active BOOLEAN DEFAULT TRUE
                            )
                        """.trimIndent())
                        stmt.execute("""
                            INSERT INTO seasons_v2 (id, name, start_date, end_date, is_active)
                            SELECT season_id, season_name, start_date, end_date, is_active
                            FROM seasons
                        """.trimIndent())
                        stmt.execute("DROP TABLE seasons")
                        stmt.execute("ALTER TABLE seasons_v2 RENAME TO seasons")
                    } catch (e: Exception) {
                        logger.debug("SQLite seasons migration failed: ${e.message}")
                    }
                }
            }
        }
    }
}
