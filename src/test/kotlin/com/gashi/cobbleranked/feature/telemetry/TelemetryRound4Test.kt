package com.gashi.cobbleranked.feature.telemetry

import org.sqlite.SQLiteDataSource
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 2.4.4 · One test per family fixed after the Codex closing review 2 (E:/tmp/ranked-wt-fase1/codex-cierre2). */
class TelemetryRound4Test {

    private val A = "00000000-0000-4000-8000-0000000000a1"
    private val B = "00000000-0000-4000-8000-0000000000b2"
    private val C = "00000000-0000-4000-8000-0000000000c3"

    private lateinit var dbFile: File
    private lateinit var ds: SQLiteDataSource

    @BeforeTest
    fun setUp() {
        MatchTelemetry.resetForTest()
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        dbFile = File(dir, "r4-${UUID.randomUUID()}.db")
        ds = SQLiteDataSource().apply { url = "jdbc:sqlite:${dbFile.absolutePath}" }
    }

    @AfterTest
    fun tearDown() {
        MatchTelemetry.resetForTest()
        dbFile.delete()
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(50) }
        return false
    }

    private fun count(table: String): Int = runCatching {
        ds.connection.use { c -> c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } } }
    }.getOrDefault(-1)

    private fun <T> one(sql: String, read: (java.sql.ResultSet) -> T): T = ds.connection.use { c ->
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); read(rs) } }
    }

    private fun snap(
        id: String = UUID.randomUUID().toString(), battle: UUID? = null, battleStart: Long? = null, matched: Long? = 100L,
        p1: String = A, p2: String = B, endedAt: Long = 1_000
    ) = MatchSnapshot.build(
        UUID.randomUUID(), listOf(UUID.fromString(p1), UUID.fromString(p2)), null, null, "TIMEOUT", endedAt,
        { battle }, { "S5" }, { "SINGLES" }, { "RANKED" }, { "pruebas" }, { battleStart }, { null }, { null },
        { null }, { null }, { null }, { null }, { null }, matchedAt = { matched }
    )!!.copy(matchId = id)

    // ---- Datos de combate en el cierre: duración desde la batalla, emparejamiento aparte ----

    @Test
    fun durationStartsAtTheBattleAndMatchingIsKeptApart() {
        val withBattle = snap(battle = UUID.randomUUID(), battleStart = 940L, matched = 100L)
        assertEquals(940L, withBattle.startedAt)
        assertEquals(100L, withBattle.matchedAt)
        val noBattle = snap(battle = null, battleStart = 940L, matched = 100L)
        assertNull(noBattle.startedAt, "no battle = no battle start")
        assertEquals(100L, noBattle.matchedAt)

        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.4", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.submitNow(withBattle.copy(matchId = "m1"), null)
        assertTrue(waitFor(3_000) { count("wt_zz4_match") == 1 })
        assertEquals(940L to 100L, one("SELECT started_at, matched_at FROM wt_zz4_match") { it.getLong(1) to it.getLong(2) })
    }

    @Test
    fun tablesFrom243GetTheMatchedAtColumn() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            c.createStatement().use { st ->
                // match table as 2.4.3 created it (no matched_at).
                st.execute(
                    "CREATE TABLE wt_zzm_match (seq INTEGER NULL, match_id VARCHAR(64) NOT NULL PRIMARY KEY, battle_id VARCHAR(36) NULL, " +
                        "season_started VARCHAR(64) NULL, season_v1 VARCHAR(64) NULL, format VARCHAR(32) NULL, type VARCHAR(16) NULL, " +
                        "region VARCHAR(32) NULL, started_at BIGINT NULL, ended_at BIGINT NOT NULL, season_end_scheduled BIGINT NULL, " +
                        "turns INT NULL, end_reason VARCHAR(16) NOT NULL, had_battle TINYINT NOT NULL, uuid_a VARCHAR(36) NOT NULL, " +
                        "uuid_b VARCHAR(36) NOT NULL, winner_uuid VARCHAR(36) NULL, created_at BIGINT NOT NULL, outcome VARCHAR(8) NULL)"
                )
            }
            TelemetryStore.createSchema(c, "zzm", false)
            TelemetryStore.createSchema(c, "zzm", false)   // safe to re-run
            val cols = c.metaData.getColumns(null, null, "wt_zzm_match", "matched_at").use { it.next() }
            assertTrue(cols, "matched_at added")
        }
    }

    @Test
    fun aCancelAfterTheBattleExistsKeepsHadBattle() {
        // A battle id known at the cancel (timeout during the start music): had_battle = 1, facts still to read.
        val s = snap(battle = UUID.randomUUID(), battleStart = 900L)
        assertTrue(s.hadBattle)
        assertEquals("NONE", s.outcome)
    }

    // ---- Coste de copiar el protocolo: una sola copia, compartida sin riesgo ----

    @Test
    fun theOwnedProtocolCopyIsReusedNotCopiedAgain() {
        val live = mutableListOf("|turn|1", "|win|a")
        val owned = MatchCapture.ownLog(live)
        live += "|later|"
        assertEquals(2, owned.size, "the copy never follows the live log")
        assertTrue(runCatching { (owned as MutableList<String>).add("x") }.isFailure, "unmodifiable")
        val (kept, cut) = MatchCapture.boundedOwned(owned)
        assertSame(owned, kept, "reused as is, no second walk")
        assertFalse(cut)
        val big = MatchCapture.ownLog(List(MatchTelemetry.MAX_LOG_ENTRIES + 5) { "|t|$it" })
        val (tail, cut2) = MatchCapture.boundedOwned(big)
        assertTrue(cut2)
        assertEquals(MatchTelemetry.MAX_LOG_ENTRIES, tail.size)
        assertEquals("|t|5", tail.first())
        assertTrue(runCatching { (tail as MutableList<String>).add("x") }.isFailure, "the bounded view is unmodifiable too")
    }

    // ---- Propiedad del escritor al reiniciar ----

    @Test
    fun aCloseAdmittedBeforeARestartNeverReachesTheNextStart() {
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.4", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        val old = MatchTelemetry.testAdmit(snap("m-old"))!!
        MatchTelemetry.stop(1_000)
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.4", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        // The old close reaches its finally only now, after the new start: everything of it is dropped.
        MatchTelemetry.noteV1("m-old", "S5", true, "PAIR")
        MatchTelemetry.noteElo("m-old", A, 1, 1, B, 1, -1)
        MatchTelemetry.submit(old)
        // A close of the new start still works, and takes its own extras.
        val fresh = MatchTelemetry.testAdmit(snap("m-new"))!!
        MatchTelemetry.noteV1("m-new", "S5", false, "NONE")
        MatchTelemetry.submit(fresh)
        assertTrue(waitFor(3_000) { count("wt_zz4_match") >= 1 })
        Thread.sleep(400)
        assertEquals(1, count("wt_zz4_match"))
        assertEquals("m-new" to "S5", one("SELECT match_id, season_v1 FROM wt_zz4_match") { it.getString(1) to it.getString(2) })
    }

    @Test
    fun extrasOfAMatchNeverAdmittedAreDropped() {
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.4", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.noteV1("never", "S5", true, "PAIR")
        MatchTelemetry.submitNow(snap("never"), null)
        assertTrue(waitFor(3_000) { count("wt_zz4_match") == 1 })
        assertNull(one("SELECT season_v1 FROM wt_zz4_match") { it.getString(1) })
    }

    @Test
    fun aZeroDrainBudgetNeverWaits() {
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.4", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteDelayMs = 10_000
        repeat(3) { MatchTelemetry.submitNow(snap(), null) }
        Thread.sleep(200)   // the worker is inside a 10 s write
        val t0 = System.nanoTime()
        MatchTelemetry.stop(0)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 1_000, "stop(0) took $ms ms")
    }

    // ---- Retención por temporada: cerrada solo si todas sus filas lo están ----

    private fun seasons(c: Connection, vararg rows: Pair<String, Int>) {
        c.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS seasons (id INTEGER PRIMARY KEY AUTOINCREMENT, name VARCHAR(64), is_active BOOLEAN)")
            rows.forEach { (n, a) -> st.execute("INSERT INTO seasons (name, is_active) VALUES ('$n', $a)") }
        }
    }

    @Test
    fun aDuplicateInactiveRowNeverClosesARunningSeason() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzs", false)
            seasons(c, "S5" to 0, "S5" to 1, "S4" to 0)
            assertEquals(1, TelemetryStore.markClosedSeasons(c, "zzs", false) { 1_000L })
            assertEquals(listOf("S4"), TelemetryStore.seasonsClosedBefore(c, "zzs", Long.MAX_VALUE))
            // A close recorded by 2.4.3 for that name (before this fix) is dropped and never purged meanwhile.
            c.createStatement().use { it.execute("INSERT INTO wt_zzs_season_closed (season_name, closed_at) VALUES ('S5', 500)") }
            assertEquals(listOf("S4"), TelemetryStore.seasonsClosedBefore(c, "zzs", Long.MAX_VALUE), "still active by name: not purged")
            TelemetryStore.markClosedSeasons(c, "zzs", false) { 2_000L }
            assertEquals(0, c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM wt_zzs_season_closed WHERE season_name = 'S5'").use { it.next(); it.getInt(1) } })
            // When every S5 row is inactive, its clock starts then.
            c.createStatement().use { it.execute("UPDATE seasons SET is_active = 0 WHERE name = 'S5'") }
            assertEquals(1, TelemetryStore.markClosedSeasons(c, "zzs", false) { 3_000L })
            assertEquals(listOf("S4"), TelemetryStore.seasonsClosedBefore(c, "zzs", 3_000L))
            assertEquals(listOf("S4", "S5"), TelemetryStore.seasonsClosedBefore(c, "zzs", 3_001L))
        }
    }

    // ---- Consulta de historial: cada lado por su índice, fusión y límite ----

    @Test
    fun historyMergesBothSidesNewestFirst() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzh", false)
            fun add(id: String, p1: String, p2: String, at: Long) =
                TelemetryStore.insertMatch(c, "zzh", false, snap(id, p1 = p1, p2 = p2, endedAt = at), TelemetryStore.Extras(), null, at)
            // B is uuid_b against A and uuid_a against C.
            add("ab1", A, B, 10); add("bc1", B, C, 20); add("ab2", A, B, 30); add("bc2", B, C, 40); add("ac", A, C, 50)
            assertEquals(listOf("bc2", "ab2", "bc1"), TelemetryStore.history(c, "zzh", B, null, 3).map { it.matchId })
            assertEquals(listOf("bc2", "ab2", "bc1", "ab1"), TelemetryStore.history(c, "zzh", B, null, 10).map { it.matchId })
            assertEquals(listOf("ab2", "ab1"), TelemetryStore.history(c, "zzh", B, A, 10).map { it.matchId })
            val idx = c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'wt_zzh_match'").use { rs ->
                    val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l
                }
            }
            assertTrue("idx_zzh_wtm_ua" in idx && "idx_zzh_wtm_ub" in idx, idx.toString())
        }
    }

    // ---- Cierre 3 · la generación se fija antes de capturar ----

    @Test
    fun aCaptureStampedBeforeARestartIsNotAdmittedByTheNextStart() {
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.5", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        val stamped = snap("m-cross").copy(gen = MatchTelemetry.capturingGen()!!)   // what capture does first
        MatchTelemetry.stop(1_000)
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.5", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        assertNull(MatchTelemetry.admit(stamped), "stamped by the old start: never admitted by the new one")
        MatchTelemetry.submit(stamped)
        Thread.sleep(400)
        assertEquals(0, count("wt_zz4_match"))
        assertNull(MatchTelemetry.admit(snap("m-unstamped")), "a snapshot never stamped is never admitted")
    }

    // ---- Cierre 3 · apagado: execute() en línea en el hilo que llama ----

    @Test
    fun aDeferredReadRunInlineOffTheServerThreadNeverReadsTheBattle() {
        // A stopping server runs execute() inline on the caller (a timer thread).
        MatchTelemetry.testExecutor = object : MatchTelemetry.ServerExec {
            override val isOnThread = false
            override fun execute(task: Runnable) = task.run()
        }
        MatchTelemetry.startWith(ds, "zz4", false, "pruebas", "2.4.5", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        var reads = 0
        MatchCapture.testBattleReader = { reads++; MatchCapture.BattleFacts(9, emptyMap(), listOf("|turn|9"), false) }
        val s = MatchTelemetry.testAdmit(snap("m-stop", battle = UUID.randomUUID(), battleStart = 900L).copy(needsFacts = true))!!
        MatchTelemetry.prefetch(s)
        MatchTelemetry.submit(s)
        assertTrue(waitFor(3_000) { count("wt_zz4_match") == 1 })
        assertEquals(0, reads, "the battle is never read off the server thread")
        assertNull(one("SELECT turns FROM wt_zz4_match") { r -> r.getInt(1).let { if (r.wasNull()) null else it } })
    }

    // ---- Cierre 3 · filas anteriores: started_at era el emparejamiento ----

    @Test
    fun rowsBefore244MoveTheirMatchingTimeOutOfStartedAt() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzo", false)
            c.createStatement().use { st ->
                // An old row (2.4.3: matching time in started_at, no matched_at) and a 2.4.4+ row.
                st.execute("INSERT INTO wt_zzo_match (match_id, started_at, ended_at, end_reason, had_battle, uuid_a, uuid_b, created_at) VALUES ('old', 100, 900, 'TIMEOUT', 1, 'a', 'b', 900)")
                st.execute("INSERT INTO wt_zzo_match (match_id, started_at, matched_at, ended_at, end_reason, had_battle, uuid_a, uuid_b, created_at) VALUES ('new', 500, 100, 900, 'TIMEOUT', 1, 'a', 'b', 900)")
            }
            TelemetryStore.createSchema(c, "zzo", false)
            TelemetryStore.createSchema(c, "zzo", false)   // safe to re-run
            val rows = c.createStatement().use { st ->
                st.executeQuery("SELECT match_id, started_at, matched_at FROM wt_zzo_match ORDER BY match_id").use { rs ->
                    val l = ArrayList<Triple<String, Long?, Long?>>()
                    while (rs.next()) {
                        val sa = rs.getLong(2).let { if (rs.wasNull()) null else it }
                        val ma = rs.getLong(3).let { if (rs.wasNull()) null else it }
                        l += Triple(rs.getString(1), sa, ma)
                    }
                    l
                }
            }
            assertEquals<List<Triple<String, Long?, Long?>>>(listOf(Triple("new", 500L, 100L), Triple("old", null, 100L)), rows)
            val hist = TelemetryStore.history(c, "zzo", "a", null, 10).associateBy { it.matchId }
            assertNull(hist["old"]!!.startedAt, "no duration from the preparation")
            assertEquals(500L, hist["new"]!!.startedAt)
        }
    }
    // ---- Cierre 4 · migración por lotes, sin escribir si no hay filas viejas ----

    @Test
    fun oldRowsMoveInBatchesAndAMigratedTableIsLeftAlone() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzb", false)
            c.autoCommit = false
            c.prepareStatement("INSERT INTO wt_zzb_match (match_id, started_at, ended_at, end_reason, had_battle, uuid_a, uuid_b, created_at) VALUES (?, ?, 900, 'TIMEOUT', 1, 'a', 'b', 900)").use { st ->
                repeat(1_234) { i -> st.setString(1, "old-$i"); st.setLong(2, 100L + i); st.addBatch() }
                st.executeBatch()
            }
            c.commit(); c.autoCommit = true
            TelemetryStore.moveOldMatchingTimes(c, "zzb")
            fun left() = c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM wt_zzb_match WHERE started_at IS NOT NULL OR matched_at IS NULL").use { it.next(); it.getInt(1) } }
            assertEquals(0, left())
            assertEquals(100L + 77, c.createStatement().use { st -> st.executeQuery("SELECT matched_at FROM wt_zzb_match WHERE match_id = 'old-77'").use { it.next(); it.getLong(1) } })
            val before = c.createStatement().use { st -> st.executeQuery("SELECT total_changes()").use { it.next(); it.getInt(1) } }
            TelemetryStore.moveOldMatchingTimes(c, "zzb")
            val after = c.createStatement().use { st -> st.executeQuery("SELECT total_changes()").use { it.next(); it.getInt(1) } }
            assertEquals(before, after, "nothing written once migrated")
        }
    }
}
