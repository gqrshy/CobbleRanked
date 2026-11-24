package com.gashi.cobbleranked.feature.telemetry

import java.io.PrintWriter
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 2.4.15 · Fixes after the Codex closing review 13 (E:/tmp/ranked-wt-fase1/codex-cierre13). */
class TelemetryRound13Test {

    /** A DataSource over one connection that counts how often it is asked. */
    private class CountingDs(private val c: Connection) : DataSource {
        val asked = AtomicInteger()
        private val noClose: Connection = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, m, a ->
            if (m.name == "close") null else m.invoke(c, *(a ?: emptyArray()))
        } as Connection
        override fun getConnection(): Connection { asked.incrementAndGet(); return noClose }
        override fun getConnection(u: String?, p: String?) = connection
        override fun getLogWriter(): PrintWriter? = null
        override fun setLogWriter(out: PrintWriter?) {}
        override fun setLoginTimeout(seconds: Int) {}
        override fun getLoginTimeout() = 0
        override fun getParentLogger() = throw java.sql.SQLFeatureNotSupportedException()
        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException()
        override fun isWrapperFor(iface: Class<*>?) = false
    }

    // A closed gate never asks the pool (no connection opened or validated for a stopped start).
    @Test
    fun aClosedGateNeverAsksThePool() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { raw ->
            val ds = CountingDs(raw)
            assertFailsWith<SQLException> { GatedSql.borrow(ds) { false } }
            assertEquals(0, ds.asked.get())
            GatedSql.borrow(ds) { true }.use { c -> c.createStatement().use { it.execute("SELECT 1") } }
            assertEquals(1, ds.asked.get())
        }
    }

    // Metadata calls pass the gate too: a migration stopped between two column checks sends no further query.
    @Test
    fun metadataCallsPassTheGate() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { raw ->
            raw.createStatement().use { it.execute("CREATE TABLE t (x INTEGER)") }
            val open = AtomicBoolean(true)
            val c = GatedSql.connection(raw) { open.get() }
            val md = c.metaData
            md.getColumns(null, null, "t", null).use { assertTrue(it.next()) }
            open.set(false)
            assertFailsWith<SQLException> { md.getColumns(null, null, "t", null) }
            assertFailsWith<SQLException> { c.metaData }
            assertFailsWith<SQLException> { c.autoCommit = false }
            c.close() // returning the connection is always allowed
        }
    }

    // Whole form ids: none of the long Cobblemon ids is cut, and six of the longest allowed fit the column.
    @Test
    fun teamIdsAreKeptWhole() {
        assertEquals("""["dudunsparce-three-segment","urshifu-rapid-strike-gmax"]""",
            MatchSnapshot.teamJson(listOf("Dudunsparce-Three-Segment", "Urshifu-Rapid-Strike-Gmax")))
        val longest = MatchSnapshot.teamJson(List(6) { "a".repeat(MatchSnapshot.TEAM_ID_MAX) })
        assertTrue(longest.length <= TelemetryStore.TEAM_COL, "${longest.length} > ${TelemetryStore.TEAM_COL}")
        assertEquals("[]", MatchSnapshot.teamJson(listOf("a".repeat(MatchSnapshot.TEAM_ID_MAX + 1))))
    }

    // The schema migration widens old team columns (sqlite reports the declared size).
    @Test
    fun theMigrationWidensTheTeamColumns() {
        val dir = java.io.File("build/tmp/telemetry-test").apply { mkdirs() }
        val f = java.io.File(dir, "r13-${java.util.UUID.randomUUID()}.db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${f.absolutePath}").use { c ->
                TelemetryStore.createSchema(c, "zzo", false)
                c.metaData.getColumns(null, null, "wt_zzo_match", "a_team").use { rs ->
                    assertTrue(rs.next()); assertEquals(TelemetryStore.TEAM_COL, rs.getInt("COLUMN_SIZE"))
                }
            }
        } finally { f.delete() }
    }
}
