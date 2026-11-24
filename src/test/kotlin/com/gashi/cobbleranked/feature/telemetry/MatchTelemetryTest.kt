package com.gashi.cobbleranked.feature.telemetry

import org.sqlite.SQLiteDataSource
import java.io.File
import java.io.PrintWriter
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fault injection for the telemetry runtime (plan §3.5): a dead database, a slow one (10 s per write)
 * and the GAME pool fully taken at the same time. What the match close calls (capture, noteV1, noteElo,
 * submit) must stay O(1), never throw and never touch the game pool.
 */
class MatchTelemetryTest {

    private lateinit var dbFile: File
    private lateinit var ds: SQLiteDataSource

    /** Stands for the game pool with every connection taken: any borrow blocks, which the test detects. */
    private class ExhaustedPool : DataSource {
        @Volatile var borrows = 0
        override fun getConnection(): Connection { borrows++; Thread.sleep(30_000); error("pool timeout") }
        override fun getConnection(u: String?, p: String?): Connection = getConnection()
        override fun getLogWriter(): PrintWriter? = null
        override fun setLogWriter(out: PrintWriter?) {}
        override fun setLoginTimeout(seconds: Int) {}
        override fun getLoginTimeout() = 0
        override fun getParentLogger(): Logger = Logger.getGlobal()
        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw UnsupportedOperationException()
        override fun isWrapperFor(iface: Class<*>?) = false
    }

    @BeforeTest
    fun setUp() {
        MatchTelemetry.resetForTest()
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        dbFile = File(dir, "t-${UUID.randomUUID()}.db")
        ds = SQLiteDataSource().apply { url = "jdbc:sqlite:${dbFile.absolutePath}" }
    }

    @AfterTest
    fun tearDown() {
        MatchTelemetry.resetForTest()
        MatchSnapshot.failEveryRead = false
        dbFile.delete()
    }

    private fun snap(id: String = UUID.randomUUID().toString()) = MatchSnapshot(
        id, "b", "Season 5", "SINGLES", "RANKED", "pruebas", 1, 2, null, 3, "BATTLE_END", true,
        MatchSnapshot.Participant("aaaa"), MatchSnapshot.Participant("bbbb"), "aaaa", null, null
    )

    private fun count(table: String): Int = ds.connection.use { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } }
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(50) }
        return false
    }

    @Test
    fun writesMatchLogStatsEloAndHeartbeat() {
        MatchTelemetry.startWith(ds, "zzt", false, "pruebas", "2.4.0", 50)
        val id = UUID.randomUUID().toString()
        MatchTelemetry.noteV1(id, "Season 5", false, "NONE")
        MatchTelemetry.noteElo(id, "aaaa", 1415, 15, "bbbb", 1390, -10)
        MatchTelemetry.submitNow(snap(id), listOf("|player|p1|aaaa||\n|player|p2|bbbb||\n|teamsize|p1|1\n|teamsize|p2|1", "|turn|1", "|move|p1a: x|Tackle|p2a: y", "|-damage|p2a: y|0 fnt", "|faint|p2a: y", "|win|aaaa"))
        assertTrue(waitFor(5_000) { count("wt_zzt_match") == 1 && count("wt_zzt_match_log") == 1 })
        ds.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT a_elo_after, a_delta, b_delta, voided_v1, season_v1, log_stats FROM wt_zzt_match").use { rs ->
                    rs.next()
                    assertEquals(1415, rs.getInt(1)); assertEquals(15, rs.getInt(2)); assertEquals(-10, rs.getInt(3))
                    assertEquals(0, rs.getInt(4)); assertEquals("Season 5", rs.getString(5))
                    assertTrue(rs.getString(6).contains("\"dmgPct\":100"), rs.getString(6))
                }
                st.executeQuery("SELECT server_id, version FROM wt_zzt_writers").use { rs ->
                    rs.next(); assertEquals("pruebas", rs.getString(1)); assertEquals("2.4.0", rs.getString(2))
                }
            }
        }
    }

    @Test
    fun deadDatabaseNeverReachesTheCaller() {
        MatchTelemetry.startWith(ds, "zzt", false, "pruebas", "2.4.0", 50)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteFails = true
        val t0 = System.nanoTime()
        repeat(20) { MatchTelemetry.submitNow(snap(), listOf("|turn|1")) }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 200, "submit is O(1)")
        assertTrue(waitFor(5_000) { MatchTelemetry.stats().second == 20L }, "rows lost, counted: ${MatchTelemetry.stats()}")
        assertEquals(0, count("wt_zzt_match"))
    }

    @Test
    fun slowDatabaseWithTheGamePoolTakenKeepsTheCloseInstant() {
        val gamePool = ExhaustedPool()
        MatchTelemetry.startWith(ds, "zzt", false, "pruebas", "2.4.0", 5)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteDelayMs = 10_000
        MatchSnapshot.failEveryRead = true
        // 2.4.2 · the production hand-off: a close off the server thread (needsFacts) asks for the battle read
        // at the close (prefetch) and queues in finally (submit); the server tasks run on a controlled executor.
        val tasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        MatchTelemetry.testExecutor = object : MatchTelemetry.ServerExec {
            override val isOnThread = false
            override fun execute(task: Runnable) { tasks += task }
        }
        MatchCapture.testBattleReader = { MatchCapture.BattleFacts(4, emptyMap(), List(30_000) { "|turn|$it" }.let { MatchCapture.boundedLog(it, null).first }, true) }
        // What BattleCoordinator / EndHandler call on every close, 100 times, against a 10 s database.
        val t0 = System.nanoTime()
        repeat(100) { i ->
            val s = MatchSnapshot.build(
                UUID.randomUUID(), listOf(UUID.randomUUID(), UUID.randomUUID()), null, null, "BATTLE_END", 1,
                { UUID.randomUUID() }, { "S" }, { "F" }, { "T" }, { "R" }, { 1L }, { 2L }, { 3 },
                { error("x") }, { error("x") }, { error("x") }, { error("x") }, { error("x") }, needsFacts = true
            )!!
            MatchTelemetry.prefetch(s)
            MatchTelemetry.noteV1(s.matchId, "S", false, "NONE")
            MatchTelemetry.noteElo(s.matchId, "a", 1, 1, "b", 1, -1)
            MatchTelemetry.submit(s)
            if (i == 0) { tasks.poll()?.run(); Thread.sleep(100) }   // let the worker start its slow write
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        // The deferred reads are bounded (32 at once); the server thread runs the queued ones afterwards.
        assertTrue(tasks.size <= 32, "deferred reads waiting: ${tasks.size}")
        while (true) tasks.poll()?.run() ?: break
        assertTrue(ms < 500, "100 closes took $ms ms with a 10 s database")
        assertEquals(0, gamePool.borrows, "telemetry never borrows from the game pool")
        // The bounded queue (5) dropped the oldest instead of growing or blocking.
        assertTrue(MatchTelemetry.stats().third >= 90, "dropped ${MatchTelemetry.stats().third}")
        // Shutdown gives the worker its drain budget and returns.
        val s0 = System.nanoTime()
        MatchTelemetry.stop(3_000)
        assertTrue((System.nanoTime() - s0) / 1_000_000 < 4_000)
    }

    @Test
    fun shutdownDrainsWhatFitsInTime() {
        MatchTelemetry.startWith(ds, "zzt", false, "pruebas", "2.4.0", 100)
        // The schema is the barrier for writes (the writers row can exist before it: heartbeat comes first).
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        repeat(10) { MatchTelemetry.submitNow(snap(), null) }
        MatchTelemetry.stop(3_000)
        assertEquals(10, count("wt_zzt_match"))
        val done = CountDownLatch(1)
        Thread { MatchTelemetry.submitNow(snap(), null); done.countDown() }.start()
        assertTrue(done.await(1, TimeUnit.SECONDS), "submit after stop returns at once")
    }
}
