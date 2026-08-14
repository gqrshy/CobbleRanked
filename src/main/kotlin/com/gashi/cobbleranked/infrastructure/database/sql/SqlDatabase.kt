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

    open suspend fun <T> withConnection(block: suspend (Connection) -> T): T =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { block(it) }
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
            conn.prepareStatement(dialect.lastInsertIdQuery).use { stmt ->
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getInt(1) else -1
                }
            }
        }

    suspend fun executeBatch(sql: String, batches: List<Array<out Any?>>): IntArray =
        withConnection { conn ->
            val previousAutoCommit = conn.autoCommit
            try {
                conn.autoCommit = false
                val result = conn.prepareStatement(sql).use { stmt ->
                    for (params in batches) {
                        params.forEachIndexed { i, param -> stmt.setObject(i + 1, param) }
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
                result
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                try { conn.autoCommit = previousAutoCommit } catch (_: Exception) {}
            }
        }

}
