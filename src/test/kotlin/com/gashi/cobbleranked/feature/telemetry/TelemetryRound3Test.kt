package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.core.model.match.MatchType
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.feature.battle.handler.EndHandler
import org.sqlite.SQLiteDataSource
import java.io.File
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.3 · One test per family of the Codex closing review 1 (E:/tmp/ranked-wt-fase1/codex-cierre1). */
class TelemetryRound3Test {

    private val A = "00000000-0000-4000-8000-0000000000a1"
    private val B = "00000000-0000-4000-8000-0000000000b2"

    private lateinit var dbFile: File
    private lateinit var ds: SQLiteDataSource

    @BeforeTest
    fun setUp() {
        MatchTelemetry.resetForTest()
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        dbFile = File(dir, "r3-${UUID.randomUUID()}.db")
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

    private fun <T> one(sql: String, read: (java.sql.ResultSet) -> T): T = ds.connection.use { c ->
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); read(rs) } }
    }

    private fun snap(id: String, season: String? = "S5") = MatchSnapshot.build(
        UUID.randomUUID(), listOf(UUID.fromString(A), UUID.fromString(B)), null, null, "TIMEOUT", 1_000,
        { null }, { season }, { "SINGLES" }, { "RANKED" }, { "pruebas" }, { 1L }, { null }, { null },
        { null }, { null }, { null }, { null }, { null }
    )!!.copy(matchId = id)

    // ---- Aislamiento de la purga ----

    @Test
    fun closedSeasonsAreReadBeforeTheCloseTimeIsTaken() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            TelemetryStore.createSchema(c, "zz3", false)
            c.createStatement().use { st ->
                st.execute("CREATE TABLE seasons (id INTEGER PRIMARY KEY, name VARCHAR(64) UNIQUE, is_active BOOLEAN)")
                st.execute("INSERT INTO seasons (name, is_active) VALUES ('S4', 0), ('S5', 1)")
            }
            // The clock runs after the read: a season that closes «during» it is not recorded with an earlier time.
            val n = TelemetryStore.markClosedSeasons(c, "zz3", false) {
                c.createStatement().use { it.execute("UPDATE seasons SET is_active = 0 WHERE name = 'S5'") }
                7_000L
            }
            assertEquals(1, n)
            assertEquals(listOf("S4"), TelemetryStore.seasonsClosedBefore(c, "zz3", Long.MAX_VALUE))
            assertEquals(7_000L, c.createStatement().use { st -> st.executeQuery("SELECT closed_at FROM wt_zz3_season_closed").use { it.next(); it.getLong(1) } })
            // Next pass sees S5 closed, with a time taken after that read.
            TelemetryStore.markClosedSeasons(c, "zz3", false) { 9_000L }
            assertEquals(listOf("S4", "S5"), TelemetryStore.seasonsClosedBefore(c, "zz3", Long.MAX_VALUE))
        }
    }

    @Test
    fun aStuckPurgeNeverStopsRowsNorHeartbeat() {
        ds.connection.use { c ->
            TelemetryStore.createSchema(c, "zzs", false)
            c.createStatement().use { st ->
                st.execute("CREATE TABLE seasons (id INTEGER PRIMARY KEY, name VARCHAR(64) UNIQUE, is_active BOOLEAN)")
                st.execute("INSERT INTO seasons (name, is_active) VALUES ('S3', 0)")
            }
        }
        val gate = CountDownLatch(1)
        val purgeEntered = CountDownLatch(1)
        MatchTelemetry.testBeatEveryMs = 200
        MatchTelemetry.testPurgeHook = { purgeEntered.countDown(); gate.await() }   // a purge statement that never returns
        MatchTelemetry.startWith(ds, "zzs", false, "pruebas", "2.4.3", 10, purge = ds)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        assertTrue(purgeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS), "purge started and is stuck")
        val beat1 = one("SELECT heartbeat_at FROM wt_zzs_writers") { it.getLong(1) }
        MatchTelemetry.submitNow(snap("during-purge"), listOf("|turn|1", "|win|a"))
        assertTrue(waitFor(3_000) { one("SELECT COUNT(*) FROM wt_zzs_match") { it.getInt(1) } == 1 }, "row written while the purge is stuck")
        assertTrue(waitFor(3_000) { one("SELECT heartbeat_at FROM wt_zzs_writers") { it.getLong(1) } > beat1 }, "heartbeat renewed")
        gate.countDown()
    }

    // ---- Temporada atribuida al v1 ----

    @Test
    fun seasonV1IsOnlyTheSeasonActuallyBooked() {
        val a = UUID.randomUUID(); val b = UUID.randomUUID()
        assertNull(EndHandler.bookingOf(MatchType.RANKED, "S5", null, null, battleCreated = true, seasonAtClose = "S5"), "draw: no booking")
        assertNull(EndHandler.bookingOf(MatchType.RANKED, "S5", a, a, battleCreated = true, seasonAtClose = "S5"))
        assertEquals(WinTradeGuard.Booking.InSeason("S5"), EndHandler.bookingOf(MatchType.RANKED, "S5", a, b, true, "S6"))
        assertEquals(WinTradeGuard.Booking.InSeason("S6"), EndHandler.bookingOf(MatchType.CASUAL, "S5", a, b, true, "S6"))
        assertEquals(WinTradeGuard.Booking.NoSeason, EndHandler.bookingOf(MatchType.RANKED, "S5", a, b, false, "S5"))
        assertEquals(WinTradeGuard.Booking.NoSeason, EndHandler.bookingOf(MatchType.CASUAL, null, a, b, true, null))
    }

    // ---- Acciones y efectos en Showdown ----

    private fun battle(vararg body: String): ShowdownLogStats.Result = ShowdownLogStats.parse(listOf(
        (listOf(
            "|player|p1|$A|", "|player|p2|$B|", "|teamsize|p1|6", "|teamsize|p2|6", "|start",
            "|switch|p1a: A1|Pikachu|100/100", "|switch|p2a: B1|Snorlax|100/100", "|turn|1"
        ) + body.toList() + listOf("|", "|upkeep", "|win|$B")).joinToString("\n")
    ))

    private fun ShowdownLogStats.Result.a() = sides[A] ?: ShowdownLogStats.Side()
    private fun ShowdownLogStats.Result.b() = sides[B] ?: ShowdownLogStats.Side()

    @Test
    fun roarAndAllySwitchHaveAnEffect() {
        val roar = battle("|move|p1a: A1|Roar|p2a: B1", "|drag|p2a: B2|Mew|100/100")
        assertEquals(1, roar.a().actions); assertEquals(0, roar.a().noEffect)
        assertEquals(1, roar.b().forcedSwitches); assertEquals(0, roar.b().actions)
        val ally = battle("|move|p1a: A1|Ally Switch|p1a: A1", "|swap|p1b: A1|0|[from] move: Ally Switch")
        assertEquals(1, ally.a().actions); assertEquals(0, ally.a().noEffect)
    }

    @Test
    fun blocksAndZeroStatChangesAreNoEffect() {
        val r = battle(
            "|move|p1a: A1|Toxic|p2a: B1", "|-activate|p2a: B1|move: Safeguard", "|", "|upkeep", "|turn|2",
            "|move|p1a: A1|Confuse Ray|p2a: B1", "|-activate|p2a: B1|move: Misty Terrain", "|", "|upkeep", "|turn|3",
            "|move|p1a: A1|Swords Dance|p1a: A1", "|-boost|p1a: A1|atk|0", "|", "|upkeep", "|turn|4",
            "|move|p1a: A1|Swords Dance|p1a: A1", "|-boost|p1a: A1|atk|2"
        )
        assertEquals(4, r.a().actions); assertEquals(3, r.a().noEffect)
    }

    @Test
    fun ejectButtonReplacementIsForcedNotAnAction() {
        val r = battle(
            "|move|p1a: A1|Tackle|p2a: B1", "|-damage|p2a: B1|80/100", "|-enditem|p2a: B1|Eject Button",
            "|switch|p2a: B2|Mew|100/100"
        )
        assertEquals(0, r.b().actions); assertEquals(0, r.b().voluntarySwitches); assertEquals(1, r.b().forcedSwitches)
        assertEquals(1, r.a().actions); assertEquals(0, r.a().noEffect)
    }

    @Test
    fun confusionSelfHitIsALostAttempt() {
        val r = battle(
            "|-activate|p1a: A1|confusion", "|-damage|p1a: A1|90/100|[from] confusion",
            "|move|p2a: B1|Tackle|p1a: A1", "|-damage|p1a: A1|80/100", "|", "|upkeep", "|turn|2",
            "|-activate|p1a: A1|confusion", "|move|p1a: A1|Tackle|p2a: B1", "|-damage|p2a: B1|90/100"
        )
        assertEquals(2, r.a().actions); assertEquals(1, r.a().cant)
        assertEquals(1, r.b().actions)
        assertEquals(10.0, r.b().dmgDealtRaw, 0.01)
        assertEquals(10.0, r.a().dmgDealtRaw, 0.01, "the self-hit never counts as damage")
    }

    @Test
    fun dampLosesTheAttackersActionNotTheHolders() {
        val r = battle("|cant|p2a: B1|ability: Damp|Explosion|[of] p1a: A1")
        assertEquals(1, r.a().cant); assertEquals(1, r.a().actions)
        assertEquals(0, r.b().cant); assertEquals(0, r.b().actions)
    }

    @Test
    fun spreadMoveWithOneImmuneTargetIsOneActionWithEffect() {
        val r = battle("|move|p1a: A1|Earthquake|p2a: B1|[spread] p2a,p2b", "|-immune|p2b: B2", "|-damage|p2a: B1|50/100")
        assertEquals(1, r.a().actions); assertEquals(0, r.a().noEffect)
    }

    // ---- Autoría del daño directo ----

    @Test
    fun futureSightDamageBelongsToItsUser() {
        val r = battle(
            "|move|p1a: A1|Future Sight|p2a: B1", "|-start|p1a: A1|move: Future Sight", "|", "|upkeep", "|turn|2",
            "|move|p1a: A1|Calm Mind|p1a: A1", "|-boost|p1a: A1|spa|1", "|", "|upkeep", "|turn|3",
            "|move|p1a: A1|Calm Mind|p1a: A1", "|-boost|p1a: A1|spa|1",
            "|", "|-end|p2a: B1|move: Future Sight", "|-damage|p2a: B1|60/100", "|-damage|p2a: B1|50/100|[from] psn"
        )
        assertEquals(40.0, r.a().dmgDealtRaw, 0.01)
        assertEquals(3, r.a().actions)
    }

    @Test
    fun dancerCopyHitsForTheDancersSide() {
        val r = battle(
            "|move|p1a: A1|Revelation Dance|p2a: B1", "|-damage|p2a: B1|70/100",
            "|move|p2a: B1|Revelation Dance|p1a: A1|[from]ability: Dancer", "|-damage|p1a: A1|75/100"
        )
        assertEquals(30.0, r.a().dmgDealtRaw, 0.01); assertEquals(25.0, r.b().dmgDealtRaw, 0.01)
        assertEquals(1, r.a().actions); assertEquals(0, r.b().actions)
    }

    // ---- Prueba del cierre real: the telemetry code never reaches the game pool ----

    @Test
    fun telemetryNeverUsesTheGamePool() {
        val dir = File("src/main/kotlin/com/gashi/cobbleranked/feature/telemetry")
        assertTrue(dir.isDirectory, dir.absolutePath)
        dir.listFiles { f -> f.extension == "kt" }!!.forEach { f ->
            val src = f.readText()
            for (bad in listOf("withConnection", ".dataSource", "hikariDataSource", "Dispatchers.IO")) {
                assertTrue(!src.contains(bad), "${f.name} uses $bad")
            }
            val db = Regex("ServiceLocator\\.database").findAll(src).count()
            assertTrue(db <= 1, "${f.name}: ServiceLocator.database only to build separate pools")
        }
    }

    // ---- Permisos de la cuenta lectora ----

    @Test
    fun phaseOneGrantsAreReadOnly() {
        val sql = File("docs/ranked-grants.sql").readLines().filter { !it.trimStart().startsWith("--") }
        val grants = sql.filter { it.contains("GRANT", true) }
        assertTrue(grants.isNotEmpty())
        grants.forEach { g -> assertTrue(Regex("GRANT SELECT( \\(|\\s+ON)").containsMatchIn(g), "not read-only: $g") }
    }
}
