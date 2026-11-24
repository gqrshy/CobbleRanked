package com.gashi.cobbleranked.feature.telemetry

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

/**
 * 2.4.14 · One gate for every statement telemetry sends. A connection wrapped here re-checks [open] before each
 * execute of each statement it creates (and once when wrapped, i.e. after the pool handed it over): a thread back
 * from any blocking call (pool wait, a slow statement, a migration step) after its start was stopped can finish
 * reading, but never sends another statement. Replaces the scattered per-call checks of 2.4.12-2.4.13.
 */
internal object GatedSql {
    private val EXECUTE = setOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch")
    private val CREATE = setOf("createStatement", "prepareStatement", "prepareCall")

    fun closed() = SQLException("telemetría parada: sentencia no enviada")

    fun connection(c: Connection, open: () -> Boolean): Connection {
        if (!open()) throw closed()
        return Proxy.newProxyInstance(GatedSql::class.java.classLoader, arrayOf(Connection::class.java)) { _, m, args ->
            val res = call(c, m, args)
            if (m.name in CREATE && res is Statement) statement(res, m.returnType, open) else res
        } as Connection
    }

    private fun statement(s: Statement, type: Class<*>, open: () -> Boolean): Any =
        Proxy.newProxyInstance(GatedSql::class.java.classLoader, arrayOf(type)) { _, m, args ->
            if (m.name in EXECUTE && !open()) throw closed()
            call(s, m, args)
        }

    private fun call(target: Any, m: Method, args: Array<out Any?>?): Any? =
        try { m.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
}
