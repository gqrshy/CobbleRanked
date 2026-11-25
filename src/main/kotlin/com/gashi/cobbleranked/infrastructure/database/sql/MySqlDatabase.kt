package com.gashi.cobbleranked.infrastructure.database.sql

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.infrastructure.config.model.MysqlConfig
import com.gashi.cobbleranked.infrastructure.database.DatabaseType
import com.gashi.shaded.hikari.HikariConfig
import com.gashi.shaded.hikari.HikariDataSource
import java.sql.DriverManager
import javax.sql.DataSource

class MySqlDatabase(private val config: MysqlConfig) : SqlDatabase() {

    private var hikariDataSource: HikariDataSource? = null

    /**
     * 2.3.17/2.3.18 · Shared by the startup connection and the pool. Network timeouts: a connection whose socket stops
     * answering fails (60 s read, 10 s connect) instead of holding its caller, the boot included, and any lock it
     * holds forever; no query of this mod takes anywhere near that long.
     */
    private val opciones = "useSSL=false&allowPublicKeyRetrieval=true&socketTimeout=60000&connectTimeout=10000"

    private fun ensureDatabaseExists() {
        val url = "jdbc:mysql://${config.host}:${config.port}/?$opciones"

        try {
            DriverManager.getConnection(url, config.username, config.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("CREATE DATABASE IF NOT EXISTS `${config.database}`")
                    CobbleRankedMod.logger.info("Ensured database '${config.database}' exists")
                }
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("Failed to create database '${config.database}'", e)
            throw e
        }
    }

    override val dataSource: DataSource by lazy {
        ensureDatabaseExists()
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = "jdbc:mysql://${config.host}:${config.port}/${config.database}?$opciones"
            username = config.username
            password = config.password
            maximumPoolSize = config.pool.maxSize
            minimumIdle = config.pool.minIdle
        }).also { hikariDataSource = it }
    }

    override val dialect: SqlDialect = MySqlDialect

    /**
     * 2.4.0 · A pool of its own for best-effort side work (match telemetry): one connection, 1 s to get it,
     * 10 s socket timeout. Never shares a connection with the game pool, so a slow or dead database here can
     * never take a connection the match close, ELO or rewards need. The caller closes it.
     */
    override fun separatePool(name: String): DataSource? = HikariDataSource(HikariConfig().apply {
        jdbcUrl = separatePoolUrl(config.host, config.port, config.database)
        username = config.username
        password = config.password
        poolName = name
        maximumPoolSize = 1
        minimumIdle = 0
        connectionTimeout = 1000
        validationTimeout = 1000
        initializationFailTimeout = -1
        // 2.4.18 · No background keepalive ping (it would run outside the telemetry gate).
        keepaliveTime = 0
        // 2.4.18 · The server stops waiting and running on its own, before the client's 10 s socket timeout: a
        // timed-out write never keeps a row lock or a statement alive on MariaDB after its connection is gone.
        // max_statement_time is MariaDB-only (versioned comment, ignored by MySQL).
        connectionInitSql = SEPARATE_POOL_SESSION
    })

    internal companion object {
        /**
         * 2.4.17 · queryTimeoutKillsConnection: when a statement timeout fires, Connector/J closes THIS connection
         * instead of opening a second one to send KILL QUERY (that second connection would bypass the telemetry
         * gate and the one-connection cap). Checked in Connector/J 9.1 CancelQueryTaskImpl.
         */
        /** 2.4.18 · Per-session limits of the telemetry pools (seconds). */
        const val SEPARATE_POOL_SESSION = "SET SESSION innodb_lock_wait_timeout = 5 /*M!, max_statement_time = 8 */"

        fun separatePoolUrl(host: String, port: Int, database: String): String =
            "jdbc:mysql://$host:$port/$database?useSSL=false&allowPublicKeyRetrieval=true&socketTimeout=10000&connectTimeout=1000" +
                "&queryTimeoutKillsConnection=true"
    }

    override fun discard(conn: java.sql.Connection) {
        val pool = hikariDataSource
        if (pool != null) {
            // Evicts the pool entry and closes the physical connection (no rollback / autoCommit reset).
            try { pool.evictConnection(conn); return } catch (_: Exception) {}
        }
        super.discard(conn)
    }

    override suspend fun initialize() {
        withConnection { conn ->
            SchemaInitializer.initialize(conn, dialect)
        }
    }

    override suspend fun isConnected(): Boolean =
        runCatching { withConnection { it.isValid(5) } }.getOrDefault(false)

    override fun getDatabaseType() = DatabaseType.MYSQL

    override fun close() {
        (dataSource as? HikariDataSource)?.close()
    }
}
