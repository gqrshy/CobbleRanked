package com.gashi.cobbleranked.infrastructure.database.sql

interface SqlDialect {
    val autoIncrementKeyword: String
    val lastInsertIdQuery: String
    fun upsertSyntax(table: String, columns: List<String>, conflictColumn: String): String

    /**
     * Upsert that, ON CONFLICT, refreshes every column EXCEPT those listed in [preserveOnConflict].
     * Used by pending_rewards so re-queuing a reward (e.g. a second distribution run) updates the
     * command list of an UNCLAIMED row but NEVER resets the `claimed` flag of an already-claimed row
     * back to false — which would let a player claim the same reward twice. The column list / args
     * are identical to [upsertSyntax]; only the conflict-update clause changes.
     */
    fun upsertPreserving(
        table: String,
        columns: List<String>,
        conflictColumn: String,
        preserveOnConflict: Set<String>
    ): String
}

object MySqlDialect : SqlDialect {
    override val autoIncrementKeyword = "AUTO_INCREMENT"
    override val lastInsertIdQuery = "SELECT LAST_INSERT_ID()"
    override fun upsertSyntax(table: String, columns: List<String>, conflictColumn: String): String {
        val placeholders = columns.map { "?" }.joinToString()
        val updates = columns.filter { it != conflictColumn }.map { "$it = VALUES($it)" }.joinToString()
        return "INSERT INTO $table (${columns.joinToString()}) VALUES ($placeholders) ON DUPLICATE KEY UPDATE $updates"
    }

    override fun upsertPreserving(
        table: String,
        columns: List<String>,
        conflictColumn: String,
        preserveOnConflict: Set<String>
    ): String {
        val placeholders = columns.map { "?" }.joinToString()
        val updates = columns
            .filter { it != conflictColumn && it !in preserveOnConflict }
            .joinToString { "$it = VALUES($it)" }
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

    override fun upsertPreserving(
        table: String,
        columns: List<String>,
        conflictColumn: String,
        preserveOnConflict: Set<String>
    ): String {
        val placeholders = columns.map { "?" }.joinToString()
        // Native SQLite UPSERT (sqlite >= 3.24). Unlike INSERT OR REPLACE this does NOT delete+reinsert
        // the row, so columns omitted from the SET clause keep their existing values.
        val updates = columns
            .filter { it != conflictColumn && it !in preserveOnConflict }
            .joinToString { "$it = excluded.$it" }
        return "INSERT INTO $table (${columns.joinToString()}) VALUES ($placeholders) " +
            "ON CONFLICT($conflictColumn) DO UPDATE SET $updates"
    }
}
