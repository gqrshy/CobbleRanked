package com.gashi.cobbleranked.feature.telemetry

import org.sqlite.SQLiteDataSource
import java.io.File
import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.1 · One test per family of Codex review round 1 (E:/tmp/ranked-wt-fase1, H1-H27). */
class TelemetryRound1Test {

    private lateinit var dbFile: File
    private lateinit var ds: SQLiteDataSource

    @BeforeTest
    fun setUp() {
        MatchTelemetry.resetForTest()
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        dbFile = File(dir, "r1-${UUID.randomUUID()}.db")
        ds = SQLiteDataSource().apply { url = "jdbc:sqlite:${dbFile.absolutePath}" }
    }

    @AfterTest
    fun tearDown() {
        MatchTelemetry.resetForTest()
        dbFile.delete()
    }

    private fun count(d: DataSource, table: String): Int = runCatching {
        d.connection.use { c -> c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } } }
    }.getOrDefault(-1)

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(50) }
        return false
    }

    private fun snap(id: String = UUID.randomUUID().toString(), season: String = "S5") = MatchSnapshot(
        id, "b", season, "SINGLES", "RANKED", "pruebas", 1, 2, null, 3, "BATTLE_END", true,
        MatchSnapshot.Participant("aaaa"), MatchSnapshot.Participant("bbbb"), "aaaa", null, null
    )

    /** A data source whose close() hangs, like Hikari waiting on a stuck JDBC call. */
    private class HangingClose(val inner: DataSource) : DataSource by inner, AutoCloseable {
        @Volatile var closed = false
        override fun close() { Thread.sleep(10_000); closed = true }
        override fun getLogWriter(): PrintWriter? = null
        override fun getParentLogger(): Logger = Logger.getGlobal()
    }

    // ---- H2 · shutdown never waits for the pool close ----
    @Test
    fun stopNeverWaitsForAHangingPoolClose() {
        val pool = HangingClose(ds)
        MatchTelemetry.startWith(pool, "zzr", false, "pruebas", "2.4.1", 10)
        assertTrue(waitFor(3_000) { count(ds, "wt_zzr_writers") == 1 })
        val t0 = System.nanoTime()
        MatchTelemetry.stop(3_000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 1_000, "stop took $ms ms with a pool close that hangs 10 s")
        assertFalse(MatchTelemetry.isReady())
    }

    // ---- H3 · a new start never receives the old start's work ----
    @Test
    fun restartIsolatesRuntimes() {
        MatchTelemetry.startWith(ds, "zzr", false, "pruebas", "2.4.1", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.noteV1("m-old", "S5", true, "PAIR")
        MatchTelemetry.stop(1_000)
        MatchTelemetry.noteV1("m-late", "S5", true, "PAIR")          // after stop: dropped
        MatchTelemetry.startWith(ds, "zzr", false, "pruebas", "2.4.1", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.submitNow(snap("m-old"), null)
        MatchTelemetry.submitNow(snap("m-late"), null)
        assertTrue(waitFor(3_000) { count(ds, "wt_zzr_match") == 2 })
        ds.connection.use { c -> c.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM wt_zzr_match WHERE voided_v1 IS NOT NULL").use { rs -> rs.next(); assertEquals(0, rs.getInt(1), "no extras leak across starts") }
        } }
    }

    // ---- H17 · capture off still keeps the schema and the heartbeat ----
    @Test
    fun captureOffKeepsSchemaAndHeartbeatButNoRows() {
        MatchTelemetry.startWith(ds, "zzr", false, "kanto", "2.4.1", 10, capture = false)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() && count(ds, "wt_zzr_writers") == 1 })
        assertFalse(MatchTelemetry.isCapturing())
        MatchTelemetry.submit(snap())
        MatchTelemetry.submitNow(snap(), null)
        Thread.sleep(1_500)
        assertEquals(0, count(ds, "wt_zzr_match"))
    }

    // ---- H20 / H7 · history reader: not ready, then one query at a time, never the game pool ----
    @Test
    fun historyReaderIsGatedAndBounded() {
        assertEquals(MatchTelemetry.Read.NotReady, MatchTelemetry.readHistory { _, _ -> 1 })
        MatchTelemetry.startWith(ds, "zzr", false, "pruebas", "2.4.1", 10, reader = ds)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        var inner: MatchTelemetry.Read<Int>? = null
        val outer = MatchTelemetry.readHistory { _, scope -> inner = MatchTelemetry.readHistory { _, _ -> 2 }; scope }
        assertEquals(MatchTelemetry.Read.Ok("zzr"), outer)
        assertEquals(MatchTelemetry.Read.Busy, inner)
        assertEquals(MatchTelemetry.Read.Ok(3), MatchTelemetry.readHistory { _, _ -> 3 })
    }

    @Test
    fun historyWithoutReaderPoolIsNotReady() {
        MatchTelemetry.startWith(ds, "zzr", false, "pruebas", "2.4.1", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        assertEquals(MatchTelemetry.Read.NotReady, MatchTelemetry.readHistory { _, _ -> 1 })
    }

    // ---- H1 / H4 / H21 · facts: had_battle = a battle was created; deferred facts filled later ----
    @Test
    fun battleCreatedWithoutReadableFactsIsStillHadBattle() {
        val p1 = UUID.randomUUID(); val p2 = UUID.randomUUID()
        val s = MatchSnapshot.build(
            UUID.randomUUID(), listOf(p1, p2), p1, p2, "BATTLE_END", 10,
            { UUID.randomUUID() }, { "S5" }, { "SINGLES" }, { "RANKED" }, { "kanto" }, { 1L }, { 2L },
            { null }, { null }, { null }, { null }, { null }, { null }, needsFacts = true
        )!!
        assertTrue(s.hadBattle); assertTrue(s.needsFacts); assertNull(s.turns); assertNull(s.a.hpPct)
        val view = MatchSnapshot.ActorView(alive = 2, teamSize = 3, hpPct = 40, team = listOf("Garchomp"))
        val filled = MatchSnapshot.withFacts(s, 7, { u -> if (u == p1) view else null }, listOf("|turn|7"), logCut = false)
        assertFalse(filled.needsFacts)
        assertEquals(7, filled.turns)
        val mine = if (filled.a.uuid == p1.toString()) filled.a else filled.b
        val other = if (filled.a.uuid == p1.toString()) filled.b else filled.a
        assertEquals(40, mine.hpPct); assertEquals(2, mine.alive); assertEquals("[\"garchomp\"]", mine.team)
        assertNull(other.hpPct, "unreadable side stays NULL, never 0")
        assertEquals(listOf("|turn|7"), filled.battleLog)
    }

    @Test
    fun cancelWithoutBattleBlanksCombatFields() {
        val s = MatchSnapshot.build(
            UUID.randomUUID(), listOf(UUID.randomUUID(), UUID.randomUUID()), null, null, "CANCEL", 10,
            { null }, { "S5" }, { "SINGLES" }, { "RANKED" }, { "kanto" }, { 1L }, { 2L },
            { 3 }, { MatchSnapshot.ActorView(1, 1, 1, listOf("x")) }, { null }, { null }, { null }, { listOf("x") }, needsFacts = true
        )!!
        assertFalse(s.hadBattle); assertFalse(s.needsFacts); assertNull(s.turns); assertNull(s.battleLog); assertNull(s.a.hpPct)
        assertNull(s.winnerUuid)
    }

    // ---- H15 / cut logs · log_stats from the copy, cut copies marked partial and truncated ----
    @Test
    fun cutLogIsPartialAndTruncated() {
        MatchTelemetry.startWith(ds, "zzr", false, "pruebas", "2.4.1", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.submitNow(snap("cut").copy(logCut = true), listOf("|turn|1", "|win|aaaa"))
        assertTrue(waitFor(3_000) { count(ds, "wt_zzr_match_log") == 1 })
        // submitNow keeps logCut from the snapshot copy
        ds.connection.use { c -> c.createStatement().use { st ->
            st.executeQuery("SELECT m.log_stats, l.truncated FROM wt_zzr_match m JOIN wt_zzr_match_log l ON l.match_id = m.match_id").use { rs ->
                rs.next(); assertTrue(rs.getString(1).contains("\"parcial\":true"), rs.getString(1)); assertEquals(1, rs.getInt(2))
            }
        } }
    }

    // ---- H11 / H18 / H19 / H22 · retention by season END, never the running season ----
    @Test
    fun purgeRemovesOnlySeasonsEndedBeforeTheCut() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzp", false)
            val p = TelemetryStore.pack(listOf("|turn|1"))
            fun add(id: String, season: String?, at: Long) {
                TelemetryStore.insertMatch(c, "zzp", false, snap(id, season ?: "x").copy(seasonStarted = season), TelemetryStore.Extras(), null, at)
                TelemetryStore.insertLog(c, "zzp", false, id, "COBBLEMON", p, at)
            }
            // S3 ended at t=1000 (old), S4 ended at t=9000 (recent), S5 is running (old rows too).
            for (i in 1..7) add("s3-$i", "S3", 100L + i * 100)
            for (i in 1..3) add("s4-$i", "S4", 8_000L + i * 300)
            add("s5-1", "S5", 50)
            add("nul-old", null, 200); add("nul-new", null, 9_500)
            TelemetryStore.insertLog(c, "zzp", false, "orphan-old", "COBBLEMON", p, 300)
            val n = TelemetryStore.purgeEndedSeasons(c, "zzp", current = "S5", endedBefore = 5_000, batch = 3)
            assertEquals(9, n, "7 of S3 + 1 null-season old + 1 orphan old")
            val left = c.createStatement().use { st -> st.executeQuery("SELECT match_id FROM wt_zzp_match_log ORDER BY match_id").use { rs ->
                val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l } }
            assertEquals(listOf("nul-new", "s4-1", "s4-2", "s4-3", "s5-1"), left)
            assertEquals(0, TelemetryStore.purgeEndedSeasons(c, "zzp", current = "S5", endedBefore = 5_000), "idempotent")
        }
    }

    // ---- H27 · rival filter is the ordered pair; rival = player refused ----
    @Test
    fun historyRivalIsTheOrderedPair() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zzh", false)
            fun add(a: String, b: String) = TelemetryStore.insertMatch(c, "zzh", false,
                snap().copy(a = MatchSnapshot.Participant(a), b = MatchSnapshot.Participant(b), winnerUuid = a), TelemetryStore.Extras(), null, 1)
            add("aaaa", "bbbb"); add("aaaa", "cccc"); add("bbbb", "cccc")
            assertEquals(1, TelemetryStore.history(c, "zzh", "bbbb", "aaaa", 10).size)
            assertEquals(1, TelemetryStore.history(c, "zzh", "cccc", "bbbb", 10).size)
            assertEquals(2, TelemetryStore.history(c, "zzh", "aaaa", null, 10).size)
            assertTrue(runCatching { TelemetryStore.history(c, "zzh", "aaaa", "aaaa", 10) }.isFailure)
            assertTrue(TelemetryStore.history(c, "zzh", "aaaa", null, 10).all { it.hadBattle })
        }
    }

    // ---- H13 / H14 · protocol boundaries and positions ----
    private val A = "00000000-0000-4000-8000-0000000000a1"
    private val B = "00000000-0000-4000-8000-0000000000b2"
    private fun header() = listOf(
        "update\n|player|p1|$A||\n|player|p2|$B||\n|teamsize|p1|3\n|teamsize|p2|3\n|gametype|doubles\n|start",
        "|switch|p1a: x1|Garchomp, x1|100/100\n|switch|p1b: x2|Pikachu, x2|100/100\n" +
            "|switch|p2a: y1|Gengar, y1|100/100\n|switch|p2b: y2|Skarmory, y2|100/100\n|turn|1"
    )

    @Test
    fun residualAfterTheLastMoveNeverGivesItAnEffect() {
        val log = header() + listOf(
            "|\n|t:|1",
            "|move|p1a: x1|Stone Edge|p2a: y1", "|-miss|p1a: x1|p2a: y1",
            "|\n|-damage|p2a: y1|88/100 psn|[from] psn\n|-heal|p1b: x2|100/100|[from] item: Leftovers\n|upkeep\n|turn|2",
            "|win|$A"
        )
        val a = ShowdownLogStats.parse(log).sides.getValue(A)
        assertEquals(1, a.actions); assertEquals(1, a.noEffect, "the missed move stays without effect"); assertEquals(0, a.dmgPct)
    }

    @Test
    fun confusionActivationOpensTheNextAttempt() {
        val log = header() + listOf(
            "|move|p1a: x1|Protect|p1a: x1", "|-fail|p1a: x1",
            "|-activate|p2a: y1|confusion", "|-damage|p2a: y1|90/100|[from] confusion",
            "|turn|2\n|win|$A"
        )
        val a = ShowdownLogStats.parse(log).sides.getValue(A)
        assertEquals(1, a.noEffect)
    }

    @Test
    fun doublesPivotBeforeTheHoleIsFilledStaysAPivot() {
        val log = header() + listOf(
            "|move|p2a: y1|Shadow Ball|p1a: x1", "|-damage|p1a: x1|0 fnt", "|faint|p1a: x1",
            "|move|p1b: x2|U-turn|p2a: y1", "|-damage|p2a: y1|80/100",
            "|switch|p1b: x3|Rotom, x3|100/100",                      // pivot of p1b, p1a still empty
            "|\n|upkeep",
            "|switch|p1a: x4|Ditto, x4|100/100",                      // replacement of the fainted p1a
            "|turn|2",
            "|switch|p1a: x1b|Mew, x1b|100/100",                       // voluntary: also an action
            "|turn|3\n|win|$B"
        )
        val a = ShowdownLogStats.parse(log).sides.getValue(A)
        assertEquals(1, a.pivots); assertEquals(1, a.forcedSwitches); assertEquals(1, a.voluntarySwitches)
        assertEquals(2, a.actions, "U-turn + the voluntary switch")
    }
}
