package com.gashi.cobbleranked.infrastructure.database

import com.gashi.cobbleranked.infrastructure.config.AppConfig
import com.gashi.cobbleranked.infrastructure.config.model.DatabaseConfig
import com.gashi.cobbleranked.infrastructure.database.mongo.MongoDatabase
import com.gashi.cobbleranked.infrastructure.database.sql.MySqlDatabase
import com.gashi.cobbleranked.infrastructure.database.sql.SqliteDatabase

object DatabaseFactory {
    fun create(config: AppConfig): Database {
        return create(config.main.database)
    }

    private fun create(config: DatabaseConfig): Database {
        return when (config.type.lowercase()) {
            "mysql" -> MySqlDatabase(config.mysql)
            "mongodb" -> MongoDatabase(config.mongodb)
            else -> SqliteDatabase(config.sqlite)
        }
    }
}
