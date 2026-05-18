package com.gashi.cobbleranked.infrastructure.database.sql

interface SqlDialect {
    val autoIncrementKeyword: String
    val lastInsertIdQuery: String
    fun upsertSyntax(table: String, columns: List<String>, conflictColumn: String): String
}

object MySqlDialect : SqlDialect {
    override val autoIncrementKeyword = "AUTO_INCREMENT"
    override val lastInsertIdQuery = "SELECT LAST_INSERT_ID()"
    override fun upsertSyntax(table: String, columns: List<String>, conflictColumn: String): String {
        val placeholders = columns.map { "?" }.joinToString()
        val updates = columns.filter { it != conflictColumn }.map { "$it = VALUES($it)" }.joinToString()
        return "INSERT INTO $table (${columns.joinToString()}) VALUES ($placeholders) ON DUPLICATE KEY UPDATE $updates"
    }
}

object SqliteDialect : SqlDialect {
    override val autoIncrementKeyword = "AUTOINCREMENT"
    override val lastInsertIdQuery = "SELECT last_insert_rowid()"
    override fun upsertSyntax(table: String, columns: List<String>, conflictColumn: String): String {
        val placeholders = columns.map { "?" }.joinToString()
        return "INSERT OR REPLACE INTO $table (${columns.joinToString()}) VALUES ($placeholders)"
    }
}
