package com.gashi.cobbleranked.infrastructure.database.sql

import com.gashi.cobbleranked.infrastructure.config.model.SqliteConfig
import com.gashi.cobbleranked.infrastructure.database.DatabaseType
import org.sqlite.SQLiteDataSource
import javax.sql.DataSource

class SqliteDatabase(private val config: SqliteConfig) : SqlDatabase() {

    override val dataSource: DataSource by lazy {
        val dbPath = config.path
        SQLiteDataSource().apply {
            url = "jdbc:sqlite:$dbPath"
        }
    }

    override val dialect: SqlDialect = SqliteDialect

    override suspend fun initialize() {
        withConnection { conn ->
            conn.createStatement().execute("PRAGMA foreign_keys = ON")
            SchemaInitializer.initialize(conn, dialect)
        }
    }

    override suspend fun isConnected(): Boolean =
        runCatching { withConnection { !it.isClosed } }.getOrDefault(false)

    override fun getDatabaseType() = DatabaseType.SQLITE

    override fun close() {
        // SQLite doesn't need explicit close
    }
}
