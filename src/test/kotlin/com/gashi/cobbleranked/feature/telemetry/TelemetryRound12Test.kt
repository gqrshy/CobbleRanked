package com.gashi.cobbleranked.feature.telemetry

import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 2.4.14 · Fixes after the Codex closing review 12 (E:/tmp/ranked-wt-fase1/codex-cierre12). */
class TelemetryRound12Test {

    private val files = mutableListOf<File>()

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        files.forEach { it.delete() }
    }

    private fun file(): File {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        return File(dir, "r12-${UUID.randomUUID()}.db").also { files += it }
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

    private fun snap() = MatchSnapshot(
        UUID.randomUUID().toString(), "b", "Season 5", "SINGLES", "RANKED", "pruebas", 1, 2, null, 3, "BATTLE_END", true,
        MatchSnapshot.Participant("aaaa"), MatchSnapshot.Participant("bbbb"), "aaaa", null, null
    )

    // The gate: a statement prepared while open is never sent once it closed; a closed gate hands no connection.
    @Test
    fun theGateSendsNothingOnceClosed() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { raw ->
            val open = AtomicBoolean(true)
            val c = GatedSql.connection(raw) { open.get() }
            c.createStatement().use { it.execute("CREATE TABLE t (x INTEGER)") }
            c.prepareStatement("INSERT INTO t (x) VALUES (?)").use { st ->
                st.setInt(1, 1); st.executeUpdate()
                open.set(false)
                st.setInt(1, 2)
                assertFailsWith<SQLException> { st.executeUpdate() }
            }
            assertFailsWith<SQLException> { c.createStatement().use { it.executeQuery("SELECT 1") } }
            assertFailsWith<SQLException> { GatedSql.connection(raw) { false } }
            assertEquals(1, raw.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM t").use { it.next(); it.getInt(1) } })
        }
    }

    // ONE drain budget, counted from closeAdmission: a write that runs past it sends nothing, and stop() adds no wait.
    @Test
    fun theDrainBudgetStartsAtCloseAdmission() {
        val f = file()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var writer: Thread? = null
        MatchTelemetry.startWith(ds(f), "zzl", false, "pruebas", "2.4.14", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteHook = {
            writer = Thread.currentThread(); entered.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        MatchTelemetry.submitNow(snap(), listOf("|turn|1"))
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        MatchTelemetry.closeAdmission(100)
        Thread.sleep(300)
        // 2.4.15 · Released past the deadline while this start is STILL current (no stop yet): only the deadline refuses it.
        release.countDown()
        assertTrue(waitFor(3_000) { MatchTelemetry.stats().second == 1L }, "the write past the deadline is refused before any stop()")
        assertEquals(0, count(f, "wt_zzl_match"))
        val t0 = System.nanoTime()
        MatchTelemetry.stop(3_000L)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 500, "stop() waited $ms ms past the budget fixed at closeAdmission")
        writer!!.join(3_000)
        assertFalse(writer!!.isAlive)
        assertEquals(0, count(f, "wt_zzl_match"), "the write past the deadline sent no INSERT")
        assertEquals(1L, MatchTelemetry.stats().second)
    }

    // Within the budget the queued rows are still written after admission closed.
    @Test
    fun theDrainWritesWithinItsBudget() {
        val f = file()
        MatchTelemetry.startWith(ds(f), "zzm", false, "pruebas", "2.4.14", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteDelayMs = 100
        repeat(2) { MatchTelemetry.submitNow(snap(), listOf("|turn|1")) }
        MatchTelemetry.closeAdmission(3_000)
        MatchTelemetry.stop(3_000)
        assertEquals(2, count(f, "wt_zzm_match"))
        assertEquals(2, count(f, "wt_zzm_match_log"))
    }

    // A history request admitted before a stop sends no SQL once it stopped.
    @Test
    fun aHistoryRequestAdmittedBeforeAStopSendsNoSql() {
        val f = file()
        MatchTelemetry.startWith(ds(f), "zzn", false, "pruebas", "2.4.14", 10, reader = ds(f))
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        val out = MatchTelemetry.historySession { s ->
            assertEquals(1, s.query { c, _ -> c.createStatement().use { st -> st.executeQuery("SELECT 1").use { it.next(); it.getInt(1) } } })
            MatchTelemetry.stop(0)
            runCatching { s.query { c, _ -> c.createStatement().use { st -> st.executeQuery("SELECT 1").use { it.next() } } } }
        }
        val r = assertIs<MatchTelemetry.Read.Ok<Result<Boolean>>>(out)
        assertIs<SQLException>(r.value.exceptionOrNull())
    }

    // Team entries keep the form: regional and alternate forms stay apart.
    @Test
    fun teamEntriesKeepTheForm() {
        val team = listOf(
            MatchCapture.monId("Ninetales", "Alola"), MatchCapture.monId("Ninetales", "Normal"),
            MatchCapture.monId("Rotom", "Wash"), MatchCapture.monId("Garchomp", null)
        )
        assertEquals("""["ninetales-alola","ninetales","rotom-wash","garchomp"]""", MatchSnapshot.teamJson(team))
    }
}
