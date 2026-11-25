package com.gashi.cobbleranked.infrastructure.database.sql

import com.gashi.cobbleranked.core.repository.*
import com.gashi.cobbleranked.infrastructure.database.Database
import com.gashi.cobbleranked.infrastructure.database.sql.repository.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

abstract class SqlDatabase : Database {
    protected abstract val dataSource: DataSource
    internal abstract val dialect: SqlDialect

    override val playerStatsRepository: PlayerStatsRepository by lazy {
        SqlPlayerStatsRepository(this)
    }

    override val formatStatsRepository: FormatStatsRepository by lazy {
        SqlFormatStatsRepository(this)
    }

    override val seasonRepository: SeasonRepository by lazy {
        SqlSeasonRepository(this)
    }

    override val rewardRepository: RewardRepository by lazy {
        SqlRewardRepository(this)
    }

    override val missionRepository: MissionRepository by lazy {
        SqlMissionRepository(this)
    }

    override val usageStatsRepository: UsageStatsRepository by lazy {
        SqlUsageStatsRepository(this)
    }

    override val cosmeticRepository: com.gashi.cobbleranked.core.repository.CosmeticRepository by lazy {
        com.gashi.cobbleranked.infrastructure.database.sql.repository.SqlCosmeticRepository(this)
    }

    /**
     * Throw away [conn] instead of giving it back to the pool (e.g. a transaction whose rollback
     * failed: its state is unknown and resetting autoCommit on it could commit half of it).
     */
    /** 2.4.0 · Separate pool for best-effort work (telemetry); null = this backend has none (SQLite). */
    open fun separatePool(name: String): DataSource? = null

    /** True on MariaDB/MySQL. */
    val isMySql: Boolean get() = dialect is MySqlDialect

    open fun discard(conn: Connection) {
        try { conn.abort(Runnable::run) } catch (_: Exception) {}
    }

    /**
     * 2.4.37 · Runs [block] as ONE transaction: everything or nothing is stored. A rollback that fails throws the
     * connection away (resetting autoCommit on it could commit half of it).
     */
    suspend fun <T> enTransaccion(block: (Connection) -> T): T = withConnection { conn ->
        conn.autoCommit = false
        var descartar = false
        try {
            val r = block(conn)
            conn.commit()
            r
        } catch (t: Throwable) {
            descartar = try { conn.rollback(); conn.isClosed } catch (_: Exception) { true }
            throw t
        } finally {
            if (descartar) discard(conn)
            else try { conn.autoCommit = true } catch (_: Exception) { discard(conn) }
        }
    }

    /** 2.4.37 · Writes the proof [ficha] of a reserved claim inside the claim's own transaction [conn]. */
    fun anotarFicha(conn: Connection, ficha: String, uuid: String) {
        conn.prepareStatement("INSERT INTO entrega_fichas (ficha, uuid, creado) VALUES (?, ?, ?)").use { st ->
            st.setString(1, ficha)
            st.setString(2, uuid)
            st.setLong(3, System.currentTimeMillis())
            st.executeUpdate()
        }
    }

    suspend fun <T> withConnection(block: suspend (Connection) -> T): T =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { block(it) }
        }

    /**
     * Like [withConnection], but the pool wait is interruptible: a cancelled caller stops waiting
     * for a free connection instead of blocking an IO thread until the pool's own timeout. Only for
     * work that is safe to drop when its caller gives up (the win-trade guard).
     */
    suspend fun <T> withConnectionCancellable(block: suspend (Connection) -> T): T =
        withContext(Dispatchers.IO) {
            // The connection is stored INSIDE the interruptible block, so if the cancellation lands
            // right as the pool hands it over (runInterruptible throws after the assignment), the
            // outer finally still gives it back instead of leaking it.
            var conn: Connection? = null
            try {
                kotlinx.coroutines.runInterruptible { conn = dataSource.connection }
                block(conn!!)
            } finally {
                try { conn?.close() } catch (_: Exception) {}
            }
        }

    suspend fun <T> queryOne(
        sql: String,
        vararg params: Any?,
        mapper: (ResultSet) -> T
    ): T? = withConnection { conn ->
        conn.prepareStatement(sql).use { stmt ->
            params.forEachIndexed { i, param -> stmt.setObject(i + 1, param) }
            stmt.executeQuery().use { rs ->
                if (rs.next()) mapper(rs) else null
            }
        }
    }

    /**
     * 2.3.15 · [queryOne] with a JDBC query timeout ([segundos]): a statement MariaDB never answers ends with an
     * exception (and the connection goes back to the pool) instead of holding its caller forever.
     */
    suspend fun <T> queryOneConPlazo(
        segundos: Int,
        sql: String,
        vararg params: Any?,
        mapper: (ResultSet) -> T
    ): T? = withConnection { conn ->
        conn.prepareStatement(sql).use { stmt ->
            stmt.queryTimeout = segundos
            params.forEachIndexed { i, param -> stmt.setObject(i + 1, param) }
            stmt.executeQuery().use { rs ->
                if (rs.next()) mapper(rs) else null
            }
        }
    }

    suspend fun <T> queryList(
        sql: String,
        vararg params: Any?,
        mapper: (ResultSet) -> T
    ): List<T> = withConnection { conn ->
        conn.prepareStatement(sql).use { stmt ->
            params.forEachIndexed { i, param -> stmt.setObject(i + 1, param) }
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(mapper(rs)) }
            }
        }
    }

    suspend fun execute(sql: String, vararg params: Any?): Int =
        withConnection { conn ->
            conn.prepareStatement(sql).use { stmt ->
                params.forEachIndexed { i, param -> stmt.setObject(i + 1, param) }
                stmt.executeUpdate()
            }
        }

    suspend fun executeWithGeneratedKey(sql: String, vararg params: Any?): Int =
        withConnection { conn ->
            conn.prepareStatement(sql).use { stmt ->
                params.forEachIndexed { i, param -> stmt.setObject(i + 1, param) }
                stmt.executeUpdate()
            }
            // Use dialect-specific query for last insert ID
            conn.prepareStatement(dialect.lastInsertIdQuery).use { stmt ->
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getInt(1) else -1
                }
            }
        }

}
