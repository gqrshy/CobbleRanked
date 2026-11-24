package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.feature.battle.CloseAdmission
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.16 · Fixes after the Codex closing review 14 (E:/tmp/ranked-wt-fase1/codex-cierre14). */
class TelemetryRound14Test {

    private val files = mutableListOf<File>()

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        files.forEach { it.delete() }
    }

    private fun file(): File {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        return File(dir, "r14-${UUID.randomUUID()}.db").also { files += it }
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

    // --- H131: the disconnect mark and the close are decided in one step ---

    // The losing close cannot take the mark: whichever close is admitted first gets it.
    @Test
    fun theAdmittedCloseTakesTheMark() {
        val a = CloseAdmission(); val id = UUID.randomUUID()
        a.noteLeft(id) { true }
        assertEquals(true, a.admit(id), "the first admitted close sees the disconnect")
        assertNull(a.admit(id), "a second close is refused and takes nothing")
        assertEquals(0, a.marks())
        // Without a disconnect the admitted close reports CANCEL.
        val other = UUID.randomUUID()
        assertEquals(false, a.admit(other))
    }

    // A disconnect during a close already admitted leaves no mark (none can outlive the match).
    @Test
    fun noMarkAfterTheCloseWasAdmitted() {
        val a = CloseAdmission(); val id = UUID.randomUUID()
        assertEquals(false, a.admit(id))
        a.noteLeft(id) { true }
        assertEquals(0, a.marks())
        assertTrue(a.isEnding(id))
        // The match is gone after release: the eligibility check (registered + in selection) refuses it.
        a.release(id)
        a.noteLeft(id) { false }
        assertEquals(0, a.marks())
        // A server stop drops a match without a close: its mark is forgotten.
        val b = UUID.randomUUID()
        a.noteLeft(b) { true }
        a.forget(b)
        assertEquals(0, a.marks())
    }

    // Many threads: one admission per match, and the mark is never lost or left behind.
    @Test
    fun oneAdmissionPerMatchUnderRace() {
        repeat(200) {
            val a = CloseAdmission(); val id = UUID.randomUUID()
            a.noteLeft(id) { true }
            val start = CountDownLatch(1)
            val results = java.util.concurrent.ConcurrentLinkedQueue<Boolean?>()
            val ts = List(4) { Thread { start.await(); results += a.admit(id) }.apply { start() } }
            start.countDown(); ts.forEach { it.join(2_000) }
            assertEquals(listOf(true), results.filterNotNull(), "exactly one close admitted, and it saw the disconnect")
            assertEquals(0, a.marks())
        }
    }

    // --- H127: form ids stay distinct ---

    @Test
    fun oddFormNamesGetDistinctIds() {
        val names = mapOf(
            "Unown-!" to "unown-exclamation", "Unown-?" to "unown-question", "Zygarde-10%-C" to "zygarde-10pct-c",
            "Mr. Mime" to "mr-mime", "Farfetch\u2019d" to "farfetchd", "Type: Null" to "type-null",
            "Oricorio-Pa'u" to "oricorio-pau", "Flab\u00e9b\u00e9" to "flabx00e9bx00e9", "Ho_Oh" to "ho-oh"
        )
        names.forEach { (n, id) -> assertEquals(id, MatchSnapshot.teamId(n), n) }
        assertEquals(names.size, names.keys.map(MatchSnapshot::teamId).toSet().size)
        assertEquals("""["unown-exclamation","unown-question"]""", MatchSnapshot.teamJson(listOf("Unown-!", "Unown-?")))
        // Six of the longest allowed ids, serialized, still fit the column.
        val longest = MatchSnapshot.teamJson(List(6) { "x".repeat(MatchSnapshot.TEAM_ID_MAX) })
        assertTrue(longest.length <= TelemetryStore.TEAM_COL, "${longest.length} > ${TelemetryStore.TEAM_COL}")
    }

    // --- H124 / H132: the migration uses plain statements and widens BOTH team columns on MariaDB ---

    /** A connection that records (and does not run) the MariaDB-only «MODIFY» statements. */
    private fun recording(c: Connection, seen: MutableList<String>): Connection =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, m, a ->
            if (m.name == "getMetaData") throw AssertionError("the migration must not use driver metadata")
            val r = try { m.invoke(c, *(a ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
            if (r is Statement && m.name == "createStatement") {
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Statement::class.java)) { _, sm, sa ->
                    val sql = sa?.firstOrNull() as? String
                    if (sm.name.startsWith("execute") && sql != null && sql.contains(" MODIFY ")) { seen += sql; false }
                    else try { sm.invoke(r, *(sa ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
                }
            } else r
        } as Connection

    @Test
    fun theMariaDbMigrationWidensBothTeamColumns() {
        val f = file()
        DriverManager.getConnection("jdbc:sqlite:${f.absolutePath}").use { c ->
            TelemetryStore.createSchema(c, "zzp", false)
            val real = { t: String, col: String -> TelemetryStore.columnInfo(c, false, t, col) }
            assertEquals(TelemetryStore.TEAM_COL, real("wt_zzp_match", "a_team")?.size)
            assertNull(real("wt_zzp_match", "nope"))

            // An old MariaDB table: both team columns at 255.
            val seen = mutableListOf<String>()
            TelemetryStore.migrate(recording(c, seen), "zzp", true) { t, col ->
                if (col.endsWith("_team")) TelemetryStore.ColInfo(true, 255) else real(t, col)
            }
            assertTrue(seen.any { it.contains("MODIFY a_team VARCHAR(${TelemetryStore.TEAM_COL})") }, seen.toString())
            assertTrue(seen.any { it.contains("MODIFY b_team VARCHAR(${TelemetryStore.TEAM_COL})") }, seen.toString())

            // Already wide: nothing to modify.
            seen.clear()
            TelemetryStore.migrate(recording(c, seen), "zzp", true) { t, col ->
                if (col.endsWith("_team")) TelemetryStore.ColInfo(true, TelemetryStore.TEAM_COL) else real(t, col)
            }
            assertTrue(seen.none { it.contains("_team") }, seen.toString())
        }
    }

    // --- H130: stop() keeps to the budget while the writer is STILL blocked ---

    @Test
    fun stopKeepsTheBudgetWithTheWriterBlocked() {
        val f = file()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var writer: Thread? = null
        MatchTelemetry.startWith(ds(f), "zzq", false, "pruebas", "2.4.16", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteHook = {
            writer = Thread.currentThread(); entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        MatchTelemetry.submitNow(snap(), listOf("|turn|1"))
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        MatchTelemetry.closeAdmission(100)
        Thread.sleep(300)
        try {
            val t0 = System.nanoTime()
            MatchTelemetry.stop(3_000L)
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ms < 500, "stop() waited $ms ms with the writer still blocked")
        } finally {
            release.countDown()
        }
        writer!!.join(3_000)
        assertFalse(writer!!.isAlive)
        assertEquals(0, count(f, "wt_zzq_match"), "the write past the deadline sent no INSERT")
    }
}
