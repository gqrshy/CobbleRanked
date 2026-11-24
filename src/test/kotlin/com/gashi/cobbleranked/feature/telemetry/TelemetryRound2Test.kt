package com.gashi.cobbleranked.feature.telemetry

import org.sqlite.SQLiteDataSource
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 2.4.2 · One test per family of Codex review round 2 (E:/tmp/ranked-wt-fase1, H5/H6/H8/H19 + H28-H32). */
class TelemetryRound2Test {

    private lateinit var dbFile: File
    private lateinit var ds: SQLiteDataSource
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    @BeforeTest
    fun setUp() {
        MatchTelemetry.resetForTest()
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        dbFile = File(dir, "r2-${UUID.randomUUID()}.db")
        ds = SQLiteDataSource().apply { url = "jdbc:sqlite:${dbFile.absolutePath}" }
        tasks.clear()
    }

    @AfterTest
    fun tearDown() {
        MatchTelemetry.resetForTest()
        dbFile.delete()
    }

    private fun offThreadServer() {
        MatchTelemetry.testExecutor = object : MatchTelemetry.ServerExec {
            // The queued task runs «on the server thread» (as the real one does); anything else is off it.
            private val serving = ThreadLocal.withInitial { false }
            override val isOnThread get() = serving.get()
            override fun execute(task: Runnable) { tasks += Runnable { serving.set(true); try { task.run() } finally { serving.set(false) } } }
        }
    }

    private fun runServerTasks() { while (true) tasks.poll()?.run() ?: break }

    private fun count(table: String): Int = runCatching {
        ds.connection.use { c -> c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } } }
    }.getOrDefault(-1)

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(50) }
        return false
    }

    private fun <T> one(sql: String, read: (java.sql.ResultSet) -> T): T = ds.connection.use { c ->
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); read(rs) } }
    }

    /** A snapshot as MatchCapture.capture leaves it for a close off the server thread. */
    private fun deferred(id: UUID = UUID.randomUUID()) = MatchSnapshot.build(
        id, listOf(UUID.fromString("00000000-0000-0000-0000-00000000000a"), UUID.fromString("00000000-0000-0000-0000-00000000000b")),
        null, null, "TIMEOUT", 1_000,
        { UUID.randomUUID() }, { "S5" }, { "SINGLES" }, { "RANKED" }, { "pruebas" }, { 1L }, { null }, { null },
        { null }, { null }, { null }, { null }, { null }, needsFacts = true
    )!!

    private fun facts(turns: Int) = MatchCapture.BattleFacts(turns, emptyMap(), listOf("|turn|$turns"), false)

    // ---- H28 (regresión de H4) · the battle is read at the close, not when the row is queued ----
    @Test
    fun deferredFactsAreReadAtTheCloseNotAtSubmit() {
        offThreadServer()
        MatchTelemetry.startWith(ds, "zz2", false, "pruebas", "2.4.2", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        var turnNow = 5
        MatchCapture.testBattleReader = { facts(turnNow) }
        val s = MatchTelemetry.testAdmit(deferred())!!
        MatchTelemetry.prefetch(s)          // at the close
        runServerTasks()                    // next server task: reads turn 5
        turnNow = 9                         // the battle moves on during the verdict / EndHandler
        assertEquals(0, count("wt_zz2_match"), "nothing queued before finally")
        MatchTelemetry.submit(s)            // finally
        assertTrue(waitFor(3_000) { count("wt_zz2_match") == 1 })
        assertEquals(5, one("SELECT turns FROM wt_zz2_match") { it.getInt(1) })
    }

    @Test
    fun submitBeforeTheServerReadQueuesWhenTheReadRuns() {
        offThreadServer()
        MatchTelemetry.startWith(ds, "zz2", false, "pruebas", "2.4.2", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchCapture.testBattleReader = { facts(7) }
        val s = MatchTelemetry.testAdmit(deferred())!!
        MatchTelemetry.prefetch(s)
        MatchTelemetry.submit(s)            // finally reached before the server task ran
        Thread.sleep(300)
        assertEquals(0, count("wt_zz2_match"))
        runServerTasks()
        assertTrue(waitFor(3_000) { count("wt_zz2_match") == 1 })
        assertEquals(7, one("SELECT turns FROM wt_zz2_match") { it.getInt(1) })
        runServerTasks()
        Thread.sleep(200)
        assertEquals(1, count("wt_zz2_match"), "queued exactly once")
    }

    @Test
    fun withoutAPrefetchTheBattleIsNeverReadLate() {
        offThreadServer()
        MatchTelemetry.startWith(ds, "zz2", false, "pruebas", "2.4.2", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        var reads = 0
        MatchCapture.testBattleReader = { reads++; facts(3) }
        MatchTelemetry.submit(MatchTelemetry.testAdmit(deferred()))   // no prefetch (e.g. over the cap)
        assertTrue(waitFor(3_000) { count("wt_zz2_match") == 1 })
        runServerTasks()
        assertEquals(0, reads)
        assertEquals(true, one("SELECT turns FROM wt_zz2_match") { it.getInt(1); it.wasNull() }, "turns unknown (NULL), never read late")
    }

    // ---- H5 (2.4.3, regresión) · telemetry keeps ONE unmodifiable copy of its own, never the MATCH_ENDED list ----
    @Test
    fun protocolCopyIsOwnedAndImmutable() {
        val shared = ArrayList(List(10) { "|turn|$it" })
        val (kept, cut) = MatchCapture.boundedLog(shared)
        assertNotSame(shared, kept); assertEquals(shared, kept); assertEquals(false, cut)
        shared.removeIf { it.endsWith("3") }                       // a MATCH_ENDED subscriber filters in place
        assertEquals(10, kept!!.size, "our copy is unchanged")
        assertTrue(runCatching { (kept as MutableList<String>).add("x") }.isFailure, "and cannot be changed")
        val big = List(MatchTelemetry.MAX_LOG_ENTRIES + 5) { "|l|$it" }
        val (tail, cut2) = MatchCapture.boundedLog(big)
        assertEquals(true, cut2); assertEquals(MatchTelemetry.MAX_LOG_ENTRIES, tail!!.size); assertEquals("|l|5", tail.first())
        assertEquals(null to false, MatchCapture.boundedLog(null))
    }

    // ---- H30 (regresión de H5) · a protocol cut at capture has an unknown sha256, never the tail's ----
    @Test
    fun cutProtocolStoresNoHash() {
        MatchTelemetry.startWith(ds, "zz2", false, "pruebas", "2.4.2", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        val base = deferred().copy(needsFacts = false)
        MatchTelemetry.submitNow(base.copy(matchId = "cut", logCut = true), listOf("|turn|1", "|win|a"))
        MatchTelemetry.submitNow(base.copy(matchId = "full"), listOf("|turn|1", "|win|a"))
        assertTrue(waitFor(3_000) { count("wt_zz2_match_log") == 2 })
        assertNull(one("SELECT sha256 FROM wt_zz2_match_log WHERE match_id = 'cut'") { it.getString(1) })
        assertEquals(1, one("SELECT truncated FROM wt_zz2_match_log WHERE match_id = 'cut'") { it.getInt(1) })
        assertEquals(TelemetryStore.pack(listOf("|turn|1", "|win|a")).sha256, one("SELECT sha256 FROM wt_zz2_match_log WHERE match_id = 'full'") { it.getString(1) })
    }

    // ---- H29 (regresión de H10) · the close's own outcome is stored apart from the reason ----
    @Test
    fun outcomeIsStoredApartFromTheReason() {
        val a = UUID.fromString("00000000-0000-0000-0000-00000000000a")
        val b = UUID.fromString("00000000-0000-0000-0000-00000000000b")
        fun s(winner: UUID?, reason: String, draw: Boolean) = MatchSnapshot.build(
            UUID.randomUUID(), listOf(a, b), winner, if (winner == a) b else null, reason, 5,
            { null }, { "S5" }, { "F" }, { "RANKED" }, { "r" }, { 1L }, { null }, { null },
            { null }, { null }, { null }, { null }, { null }, draw = draw
        )!!
        assertEquals("DRAW", s(null, "TIMEOUT", draw = true).outcome)
        assertEquals("NONE", s(null, "TIMEOUT", draw = false).outcome)
        assertEquals("DRAW", s(null, "DRAW", draw = false).outcome)
        assertEquals("WIN", s(a, "TIMEOUT", draw = false).outcome)
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzo", false)
            val tie = s(null, "TIMEOUT", draw = true)
            TelemetryStore.insertMatch(c, "zzo", false, tie, TelemetryStore.Extras(), null, 10)
            TelemetryStore.insertMatch(c, "zzo", false, s(null, "TIMEOUT", draw = false), TelemetryStore.Extras(), null, 11)
            val rows = TelemetryStore.history(c, "zzo", a.toString(), null, 10)
            assertEquals(setOf("DRAW", "NONE"), rows.map { it.outcome }.toSet())
            assertEquals("DRAW", rows.first { it.matchId == tie.matchId }.outcome)
        }
    }

    // ---- H19 · retention counts from the persisted close of each season ----
    private fun seasons(c: Connection, vararg rows: Pair<String, Int>) {
        c.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS seasons (id INTEGER PRIMARY KEY, name VARCHAR(64) UNIQUE, start_date DATE, end_date DATE, is_active BOOLEAN DEFAULT TRUE)")
            rows.forEach { (n, active) -> st.execute("INSERT OR REPLACE INTO seasons (name, start_date, end_date, is_active) VALUES ('$n', '2026-01-01', '2026-02-01', $active)") }
        }
    }

    @Test
    fun retentionCountsFromThePersistedSeasonClose() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzp", false)
            val p = TelemetryStore.pack(listOf("|turn|1"))
            fun add(id: String, season: String?, at: Long) {
                TelemetryStore.insertMatch(c, "zzp", false, deferred().copy(matchId = id, seasonStarted = season, needsFacts = false), TelemetryStore.Extras(), null, at)
                TelemetryStore.insertLog(c, "zzp", false, id, "COBBLEMON", p, at)
            }
            // S4: its last match was long before its close (quiet end of season). S5 is running.
            for (i in 1..7) add("s4-$i", "S4", 100L + i)
            add("s5-1", "S5", 50)
            add("nul-old", null, 200); add("nul-new", null, 90_000)
            TelemetryStore.insertLog(c, "zzp", false, "orphan-old", "COBBLEMON", p, 300)
            seasons(c, "S4" to 1, "S5" to 1)
            TelemetryStore.markClosedSeasons(c, "zzp", false) { 1_000 }
            assertEquals(emptyList(), TelemetryStore.seasonsClosedBefore(c, "zzp", Long.MAX_VALUE), "nothing closed yet")
            seasons(c, "S4" to 0)                                   // S4 closes; first seen closed at t=50 000
            TelemetryStore.markClosedSeasons(c, "zzp", false) { 50_000 }
            TelemetryStore.markClosedSeasons(c, "zzp", false) { 80_000 }   // re-run keeps the first sighting
            // Cut 40 000: S4 closed at 50 000 is still within retention although its rows are from t≈100.
            assertEquals(emptyList(), TelemetryStore.seasonsClosedBefore(c, "zzp", 40_000))
            assertEquals(listOf("S4"), TelemetryStore.seasonsClosedBefore(c, "zzp", 60_000))
            var n = 0
            while (true) { val d = TelemetryStore.purgeBatch(c, "zzp", "S4", 60_000, 3); n += d; if (d < 3) break }
            while (true) { val d = TelemetryStore.purgeBatch(c, "zzp", null, 60_000, 3); n += d; if (d < 3) break }
            assertEquals(9, n, "7 of S4 + 1 null-season old + 1 orphan old")
            val left = c.createStatement().use { st -> st.executeQuery("SELECT match_id FROM wt_zzp_match_log ORDER BY match_id").use { rs ->
                val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l } }
            assertEquals(listOf("nul-new", "s5-1"), left, "the running season is never touched")
        }
    }

    // ---- H31 (regresión de H17) · a long purge runs one batch per idle turn: rows and heartbeat keep going ----
    @Test
    fun purgeBacklogNeverStallsWritesOrHeartbeat() {
        ds.connection.use { c ->
            TelemetryStore.createSchema(c, "zzq", false)
            seasons(c, "S3" to 0)
            c.createStatement().use { st -> st.execute("INSERT INTO wt_zzq_season_closed (season_name, closed_at) VALUES ('S3', 1)") }
            val p = TelemetryStore.pack(listOf("|turn|1"))
            c.autoCommit = false
            for (i in 1..1_600) {
                TelemetryStore.insertMatch(c, "zzq", false, deferred().copy(matchId = "old-$i", seasonStarted = "S3", needsFacts = false), TelemetryStore.Extras(), null, 1)
                TelemetryStore.insertLog(c, "zzq", false, "old-$i", "COBBLEMON", p, 1)
            }
            c.commit(); c.autoCommit = true
        }
        MatchTelemetry.startWith(ds, "zzq", false, "pruebas", "2.4.2", 50, purge = ds)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        // Rows submitted while the purge is draining are written promptly.
        repeat(5) { MatchTelemetry.submitNow(deferred().copy(matchId = "new-$it", seasonStarted = "S5", needsFacts = false), null) }
        assertTrue(waitFor(3_000) { count("wt_zzq_match") == 1_605 }, "new rows written during the purge")
        assertTrue(waitFor(10_000) { count("wt_zzq_match_log") == 0 }, "purge completes in batches")
        assertEquals(1, count("wt_zzq_writers"))
    }

    // ---- H8 · a history request is admitted before any name lookup ----
    @Test
    fun historyAdmitsBeforeResolving() {
        MatchTelemetry.startWith(ds, "zz2", false, "pruebas", "2.4.2", 10, reader = ds)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        var resolvedInside = 0
        val outer = MatchTelemetry.historySession { session ->
            // A second request while this one resolves names is refused without resolving anything.
            val inner = MatchTelemetry.historySession { resolvedInside++; 0 }
            assertEquals(MatchTelemetry.Read.Busy, inner)
            session.query { _, scope -> scope }
        }
        assertEquals(MatchTelemetry.Read.Ok("zz2"), outer)
        assertEquals(0, resolvedInside)
    }
}
