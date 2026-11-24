package com.gashi.cobbleranked.feature.telemetry

import java.io.File
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TelemetryStoreTest {

    private lateinit var conn: Connection
    private val scope = "zztest"

    @BeforeTest
    fun open() {
        conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        TelemetryStore.createSchema(conn, scope, mysql = false)
    }

    @AfterTest
    fun close() = conn.close()

    private fun snap(id: UUID = UUID.randomUUID(), a: String = "aaaa", b: String = "bbbb", winner: String? = "aaaa", ended: Long = 5_000) =
        MatchSnapshot(
            id.toString(), "battle", "Season 5", "SINGLES", "RANKED", "kanto", 1_000, ended, 9_999, 7, "FORFEIT", true,
            MatchSnapshot.Participant(a, 2, 6, 30, "[\"garchomp\"]", 3, 1400),
            MatchSnapshot.Participant(b, 6, 6, 100, null, null, null),
            winner, 1300, null
        )

    @Test
    fun schemaIsIdempotent() {
        TelemetryStore.createSchema(conn, scope, mysql = false)
        TelemetryStore.createSchema(conn, scope, mysql = false)
    }

    @Test
    fun insertIsIdempotentAndKeepsNulls() {
        val s = snap()
        val x = TelemetryStore.Extras("Season 5", false, "NONE", mapOf("aaaa" to (1415 to 15)))
        assertTrue(TelemetryStore.insertMatch(conn, scope, false, s, x, "{\"v\":1}", 6_000))
        assertFalse(TelemetryStore.insertMatch(conn, scope, false, s, x, "{\"v\":1}", 7_000))
        conn.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*), MAX(a_elo_after), MAX(a_delta), MAX(b_elo_after), MAX(b_rank), MAX(turns), MAX(created_at) FROM wt_zztest_match").use { rs ->
                rs.next()
                assertEquals(1, rs.getInt(1))
                assertEquals(1415, rs.getInt(2)); assertEquals(15, rs.getInt(3))
                rs.getInt(4); assertTrue(rs.wasNull(), "ELO not delivered = NULL")
                rs.getInt(5); assertTrue(rs.wasNull(), "rank unknown = NULL")
                assertEquals(7, rs.getInt(6)); assertEquals(6_000, rs.getLong(7))
            }
        }
    }

    @Test
    fun logPackRoundTripsAndShaMatches() {
        val lines = (1..200).map { "|move|p1a: x|Tackle|p2a: y $it" }
        val p = TelemetryStore.pack(lines)
        assertFalse(p.truncated)
        val text = GZIPInputStream(p.gz.inputStream()).readBytes().toString(Charsets.UTF_8)
        assertEquals(lines.joinToString("\n"), text)
        val sha = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(sha, p.sha256)
        assertTrue(TelemetryStore.insertLog(conn, scope, false, "m1", "COBBLEMON", p, 1))
        assertFalse(TelemetryStore.insertLog(conn, scope, false, "m1", "COBBLEMON", p, 2))
        conn.createStatement().use { st ->
            st.executeQuery("SELECT log, sha256 FROM wt_zztest_match_log WHERE match_id = 'm1'").use { rs ->
                rs.next()
                val back = GZIPInputStream(rs.getBytes(1).inputStream()).readBytes().toString(Charsets.UTF_8)
                assertEquals(text, back); assertEquals(sha, rs.getString(2))
            }
        }
    }

    @Test
    fun oversizedLogIsCutFromTheBeginning() {
        val rnd = java.util.Random(1)
        val lines = (1..20_000).map { i -> "line $i " + (1..40).map { ('a' + rnd.nextInt(26)) }.joinToString("") }
        val p = TelemetryStore.pack(lines, maxBytes = 64 * 1024)
        assertTrue(p.truncated)
        assertTrue(p.gz.size <= 64 * 1024)
        val text = GZIPInputStream(p.gz.inputStream()).readBytes().toString(Charsets.UTF_8)
        assertTrue(text.endsWith(lines.last()), "the newest lines are kept")
        assertFalse(text.contains("line 1 "), "the oldest are dropped")
    }

    @Test
    fun heartbeatUpserts() {
        TelemetryStore.heartbeat(conn, scope, false, "kanto", "2.4.0", 1)
        TelemetryStore.heartbeat(conn, scope, false, "kanto", "2.4.1", 2)
        TelemetryStore.heartbeat(conn, scope, false, "kalos", "2.4.0", 3)
        conn.createStatement().use { st ->
            st.executeQuery("SELECT server_id, version, heartbeat_at FROM wt_zztest_writers ORDER BY server_id").use { rs ->
                rs.next(); assertEquals("kalos", rs.getString(1))
                rs.next(); assertEquals("kanto", rs.getString(1)); assertEquals("2.4.1", rs.getString(2)); assertEquals(2, rs.getLong(3))
                assertFalse(rs.next())
            }
        }
    }

    @Test
    fun historyFiltersByPlayerAndRival() {
        TelemetryStore.insertMatch(conn, scope, false, snap(a = "aaaa", b = "bbbb", ended = 1), TelemetryStore.Extras(), null, 1)
        TelemetryStore.insertMatch(conn, scope, false, snap(a = "aaaa", b = "cccc", ended = 2), TelemetryStore.Extras(), null, 1)
        TelemetryStore.insertMatch(conn, scope, false, snap(a = "bbbb", b = "cccc", winner = null, ended = 3), TelemetryStore.Extras(), null, 1)
        val all = TelemetryStore.history(conn, scope, "aaaa", null, 10)
        assertEquals(listOf(2L, 1L), all.map { it.endedAt })
        assertEquals(1, TelemetryStore.history(conn, scope, "aaaa", "bbbb", 10).size)
        val draw = TelemetryStore.history(conn, scope, "cccc", "bbbb", 10).single()
        assertNull(draw.winner)
        assertNull(draw.score)
        conn.createStatement().use { it.execute("INSERT INTO wt_zztest_score VALUES ('${draw.matchId}', 1, 20, '', 1), ('${draw.matchId}', 2, 45, '', 2)") }
        assertEquals(45, TelemetryStore.history(conn, scope, "cccc", "bbbb", 10).single().score, "latest rules version")
    }

    @Test
    fun purgeDeletesOnlyOldLogs() {
        val p = TelemetryStore.pack(listOf("|turn|1"))
        for (i in 1..25) TelemetryStore.insertLog(conn, scope, false, "old$i", "COBBLEMON", p, 100L + i)
        for (i in 1..5) TelemetryStore.insertLog(conn, scope, false, "new$i", "COBBLEMON", p, 10_000L + i)
        assertEquals(25, TelemetryStore.purgeLogs(conn, scope, false, olderThan = 5_000, batch = 10))
        conn.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM wt_zztest_match_log").use { rs -> rs.next(); assertEquals(5, rs.getInt(1)) }
        }
    }

    @Test
    fun scopeIsValidated() {
        val bad = runCatching { TelemetryStore.matchT("red; DROP TABLE x") }
        assertTrue(bad.isFailure)
        File(".").exists()
    }
}
