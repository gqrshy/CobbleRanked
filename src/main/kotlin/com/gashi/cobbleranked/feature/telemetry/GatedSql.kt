package com.gashi.cobbleranked.feature.telemetry

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

/**
 * 2.4.14 · One gate for every statement telemetry sends. 2.4.15 · The gate is checked before the pool is asked
 * ([borrow]), again once the pool handed the connection over, before every Connection call that can reach the
 * server (everything except close/isClosed and the Object/Wrapper basics), before every DatabaseMetaData call
 * (Connector/J runs SQL inside getColumns), and before every execute of every statement it creates. A thread back
 * from any blocking call after its start was stopped can finish reading what it already has, but sends nothing more.
 */
internal object GatedSql {
    private val EXECUTE = setOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch")
    private val CREATE = setOf("createStatement", "prepareStatement", "prepareCall")
    /** Connection calls that never need the gate: returning the connection to the pool and local bookkeeping. */
    private val FREE = setOf("close", "isClosed", "unwrap", "isWrapperFor", "getWarnings", "clearWarnings")

    fun closed() = SQLException("telemetría parada: sentencia no enviada")

    /** Asks [ds] for a connection only while [open], and hands it back gated (closed again if the gate shut meanwhile). */
    fun borrow(ds: DataSource, open: () -> Boolean): Connection {
        if (!open()) throw closed()
        val raw = ds.connection
        return try { connection(raw, open) } catch (e: Throwable) { runCatching { raw.close() }; throw e }
    }

    fun connection(c: Connection, open: () -> Boolean): Connection {
        if (!open()) throw closed()
        return Proxy.newProxyInstance(GatedSql::class.java.classLoader, arrayOf(Connection::class.java)) { _, m, args ->
            if (m.declaringClass != Any::class.java && m.name !in FREE && !open()) throw closed()
            val res = call(c, m, args)
            when {
                m.name in CREATE && res is Statement -> statement(res, m.returnType, open)
                res is DatabaseMetaData -> metaData(res, open)
                else -> res
            }
        } as Connection
    }

    private fun statement(s: Statement, type: Class<*>, open: () -> Boolean): Any =
        Proxy.newProxyInstance(GatedSql::class.java.classLoader, arrayOf(type)) { _, m, args ->
            if (m.name in EXECUTE && !open()) throw closed()
            call(s, m, args)
        }

    /** Every metadata call may query the server (SHOW FULL COLUMNS, information_schema): all of them pass the gate. */
    private fun metaData(md: DatabaseMetaData, open: () -> Boolean): DatabaseMetaData =
        Proxy.newProxyInstance(GatedSql::class.java.classLoader, arrayOf(DatabaseMetaData::class.java)) { _, m, args ->
            if (m.declaringClass != Any::class.java && !open()) throw closed()
            call(md, m, args)
        } as DatabaseMetaData

    private fun call(target: Any, m: Method, args: Array<out Any?>?): Any? =
        try { m.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
}
