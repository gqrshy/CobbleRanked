package com.gashi.cobbleranked.feature.telemetry

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 2.4.13 · Fixes after the Codex closing review 11 (E:/tmp/ranked-wt-fase1/codex-cierre11). */
class TelemetryRound11Test {

    private val files = mutableListOf<File>()

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        files.forEach { it.delete() }
    }

    private fun file(): File {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        return File(dir, "r11-${UUID.randomUUID()}.db").also { files += it }
    }

    private fun ds(f: File) = org.sqlite.SQLiteDataSource().apply { url = "jdbc:sqlite:${f.absolutePath}" }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(20) }
        return false
    }

    private fun count(f: File, table: String): Int = DriverManager.getConnection("jdbc:sqlite:${f.absolutePath}").use { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getInt(1) } }
    }

    private fun tableExists(f: File, table: String): Boolean = DriverManager.getConnection("jdbc:sqlite:${f.absolutePath}").use { c ->
        c.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$table'").use { it.next(); it.getInt(1) == 1 }
        }
    }

    private fun snap() = MatchSnapshot(
        UUID.randomUUID().toString(), "b", "Season 5", "SINGLES", "RANKED", "pruebas", 1, 2, null, 3, "BATTLE_END", true,
        MatchSnapshot.Participant("aaaa"), MatchSnapshot.Participant("bbbb"), "aaaa", null, null
    )

    /** Blocks the calling thread (ignoring stop()'s interrupt, like a JDBC call that does not answer it). */
    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var thread: Thread? = null
        fun hold() {
            thread = Thread.currentThread()
            entered.countDown()
            while (true) { try { release.await(); break } catch (_: InterruptedException) {} }
        }
    }

    // A write whose match insert returns after stop() never sends the protocol log.
    @Test
    fun aStopDuringTheMatchInsertSendsNoLog() {
        val f = file()
        val gate = Gate()
        try {
            MatchTelemetry.startWith(ds(f), "zzf", false, "pruebas", "2.4.13", 10)
            assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
            MatchTelemetry.testAfterMatchHook = { gate.hold() }
            MatchTelemetry.submitNow(snap(), listOf("|turn|1", "|win|a"))
            assertTrue(gate.entered.await(3, TimeUnit.SECONDS), "writer between its two inserts")
            MatchTelemetry.stop(0)
        } finally {
            gate.release.countDown()
        }
        gate.thread!!.join(3_000)
        assertFalse(gate.thread!!.isAlive)
        assertEquals(1, count(f, "wt_zzf_match"))
        assertEquals(0, count(f, "wt_zzf_match_log"), "no protocol log sent after the stop")
        assertEquals(Triple(0L, 1L, 0L), MatchTelemetry.stats(), "the cut write counts as lost")
    }

    // While running, the same write sends both rows (the check above only cuts a stopped start).
    @Test
    fun aRunningWriteSendsTheLog() {
        val f = file()
        MatchTelemetry.startWith(ds(f), "zzg", false, "pruebas", "2.4.13", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.submitNow(snap(), listOf("|turn|1", "|win|a"))
        assertTrue(waitFor(3_000) { MatchTelemetry.stats().first == 1L })
        assertEquals(1, count(f, "wt_zzg_match_log"))
    }

    // A heartbeat whose writers-table statement returns after stop() sends neither the heartbeat nor the schema.
    @Test
    fun aStopDuringTheWritersTableSendsNoHeartbeatNorSchema() {
        val f = file()
        val gate = Gate()
        try {
            MatchTelemetry.testBeatHook = { gate.hold() }
            MatchTelemetry.startWith(ds(f), "zzh", false, "pruebas", "2.4.13", 10)
            assertTrue(gate.entered.await(3, TimeUnit.SECONDS), "writer inside the first heartbeat")
            MatchTelemetry.stop(0)
        } finally {
            gate.release.countDown()
        }
        gate.thread!!.join(3_000)
        assertFalse(gate.thread!!.isAlive)
        assertTrue(tableExists(f, "wt_zzh_writers"))
        assertEquals(0, count(f, "wt_zzh_writers"), "no heartbeat after the stop")
        assertFalse(tableExists(f, "wt_zzh_match"), "no schema after the stop")
    }

    private fun seasons(c: Connection, vararg rows: Pair<String, Int>) {
        c.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS seasons (id INTEGER PRIMARY KEY AUTOINCREMENT, name VARCHAR(64), is_active BOOLEAN)")
            rows.forEach { (n, a) -> st.execute("INSERT INTO seasons (name, is_active) VALUES ('$n', $a)") }
        }
    }

    private fun n(c: Connection, sql: String) = c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getInt(1) } }

    // Purge: a stop ordered while its SELECT ran sends no DELETE nor INSERT.
    @Test
    fun aStoppedPurgeWritesNothingAfterItsSelect() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzi", false)
            seasons(c, "S4" to 0, "S5" to 1)
            c.createStatement().use { it.execute("INSERT INTO wt_zzi_season_closed (season_name, closed_at) VALUES ('S5', 1)") }
            val p = TelemetryStore.pack(listOf("|turn|1"))
            for (i in 1..3) {
                TelemetryStore.insertMatch(c, "zzi", false, snap().copy(matchId = "s4-$i", seasonStarted = "S4"), TelemetryStore.Extras(), null, 1)
                TelemetryStore.insertLog(c, "zzi", false, "s4-$i", "COBBLEMON", p, 1)
            }
            var asked = 0
            val stopAfterSelect = { asked++; false }
            assertEquals(0, TelemetryStore.markClosedSeasons(c, "zzi", false, alive = stopAfterSelect, clock = { 5L }))
            assertTrue(asked > 0)
            assertEquals(1, n(c, "SELECT COUNT(*) FROM wt_zzi_season_closed WHERE season_name = 'S5'"), "no DELETE")
            assertEquals(0, n(c, "SELECT COUNT(*) FROM wt_zzi_season_closed WHERE season_name = 'S4'"), "no INSERT")
            assertEquals(0, TelemetryStore.purgeBatch(c, "zzi", "S4", Long.MAX_VALUE, 10) { false })
            assertEquals(3, n(c, "SELECT COUNT(*) FROM wt_zzi_match_log"), "no DELETE")
            // Alive, the same calls do their work.
            assertEquals(1, TelemetryStore.markClosedSeasons(c, "zzi", false, clock = { 5L }))
            assertEquals(3, TelemetryStore.purgeBatch(c, "zzi", "S4", Long.MAX_VALUE, 10))
        }
    }

    // The victory/flee decision: capture off = the plain copy only (no private copy, no reflection, no reader).
    @Test
    fun captureOffSkipsEveryTelemetryOnlyStep() {
        val f = file()
        MatchTelemetry.startWith(ds(f), "zzj", false, "pruebas", "2.4.13", 10, capture = false)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        val owns = AtomicInteger(); val reasons = AtomicInteger(); val reads = AtomicInteger()
        val live = arrayListOf("|turn|1")
        fun inputs() = MatchCapture.closeInputs(
            MatchTelemetry.isCapturing(), live, "battle",
            { _ -> reasons.incrementAndGet(); TelemetryEndReason.FORFEIT },
            { _, _ -> reads.incrementAndGet(); null },
            own = { l -> owns.incrementAndGet(); MatchCapture.ownLog(l) }
        )
        val off = inputs()
        assertEquals(live, off.log)
        assertNull(off.reason); assertNull(off.facts)
        assertEquals(Triple(0, 0, 0), Triple(owns.get(), reasons.get(), reads.get()))

        MatchTelemetry.stop(0)
        MatchTelemetry.startWith(ds(file()), "zzk", false, "pruebas", "2.4.13", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isCapturing() })
        var seen: List<String>? = null
        val on = MatchCapture.closeInputs(
            MatchTelemetry.isCapturing(), live, "battle",
            { _ -> reasons.incrementAndGet(); TelemetryEndReason.FORFEIT },
            { _, owned -> reads.incrementAndGet(); seen = owned; null },
            own = { l -> owns.incrementAndGet(); MatchCapture.ownLog(l) }
        )
        assertEquals(1, owns.get()); assertEquals(1, reasons.get()); assertEquals(0, reads.get(), "read only by closeMatch")
        assertEquals(TelemetryEndReason.FORFEIT, on.reason)
        assertNotNull(on.facts).invoke()
        assertEquals(1, reads.get())
        assertSame(on.log, seen, "the reader reuses the close's own copy")
    }
}
