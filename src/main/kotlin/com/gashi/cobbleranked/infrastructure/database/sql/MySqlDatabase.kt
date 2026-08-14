package com.gashi.cobbleranked.infrastructure.database.sql

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.infrastructure.config.model.MysqlConfig
import com.gashi.cobbleranked.infrastructure.database.DatabaseType
import com.gashi.cobbleranked.integration.gashilibs.GashiLibsIntegration
import com.gashi.gashilibs.api.v1.DatabaseConfig
import com.gashi.gashilibs.api.v1.GashiDatabase
import java.sql.Connection
import java.sql.DriverManager
import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MySqlDatabase(private val config: MysqlConfig) : SqlDatabase() {

    private var gashiDatabase: GashiDatabase? = null

    private fun ensureDatabaseExists() {
        val url = "jdbc:mysql://${config.host}:${config.port}/?useSSL=false&allowPublicKeyRetrieval=true"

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
        GashiLibsIntegration.service.database(DatabaseConfig.builder()
            .url("jdbc:mysql://${config.host}:${config.port}/${config.database}?useSSL=false&allowPublicKeyRetrieval=true")
            .username(config.username)
            .password(config.password)
            .maxPoolSize(config.pool.maxSize)
            .minIdle(config.pool.minIdle)
            .build()
        ).also { gashiDatabase = it }.dataSource
    }

    override val dialect: SqlDialect = MySqlDialect

    override suspend fun <T> withConnection(block: suspend (Connection) -> T): T {
        val db = gashiDatabase ?: throw IllegalStateException("MySQL database has been closed")
        return withContext(Dispatchers.IO) {
            db.dataSource.connection.use { block(it) }
        }
    }

    override suspend fun initialize() {
        dataSource
        withConnection { conn ->
            SchemaInitializer.initialize(conn, dialect)
        }
    }

    override suspend fun isConnected(): Boolean =
        runCatching { withConnection { it.isValid(5) } }.getOrDefault(false)

    override fun getDatabaseType() = DatabaseType.MYSQL

    override fun close() {
        gashiDatabase?.close()
        gashiDatabase = null
    }
}
