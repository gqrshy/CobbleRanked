package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.infrastructure.database.sql.MySqlDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.17 · Fixes after the Codex closing review 15 (E:/tmp/ranked-wt-fase1/codex-cierre15). */
class TelemetryRound15Test {

    private val files = mutableListOf<File>()

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        files.forEach { it.delete() }
    }

    private fun file(): File {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        return File(dir, "r15-${UUID.randomUUID()}.db").also { files += it }
    }

    private fun ds(f: File) = org.sqlite.SQLiteDataSource().apply { url = "jdbc:sqlite:${f.absolutePath}" }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(20) }
        return false
    }

    // H124 · A statement timeout closes the telemetry connection itself (no second KILL QUERY connection).
    @Test
    fun separatePoolClosesOnQueryTimeout() {
        val url = MySqlDatabase.separatePoolUrl("h", 3306, "db")
        assertTrue(url.contains("queryTimeoutKillsConnection=true"), url)
        assertTrue(url.contains("socketTimeout=10000") && url.contains("connectTimeout=1000"), url)
    }

    // The row's server id comes from the running writer of that start, never from a config read.
    @Test
    fun serverIdIsTheRunningStarts() {
        MatchTelemetry.startWith(ds(file()), "zzr", false, "kalos", "2.4.17", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        val gen = MatchTelemetry.capturingGen()!!
        assertEquals("kalos", MatchTelemetry.serverIdOf(gen))
        assertEquals("unknown", MatchTelemetry.serverIdOf(gen + 1))
        MatchTelemetry.stop(1_000L)
        assertEquals("unknown", MatchTelemetry.serverIdOf(gen), "a stopped start names no server")
    }

    // H127 · The team read when the battle was created wins over the one read at the close (megas reverted).
    @Test
    fun startTeamOverridesTheCloseTeam() {
        val atClose = MatchSnapshot.ActorView(0, 2, 0, listOf("charizard", "venusaur"))
        val start = listOf("charizard-mega-x", "venusaur")
        assertEquals(start, MatchCapture.withStartTeam(atClose, start)!!.team)
        assertEquals(atClose, MatchCapture.withStartTeam(atClose, null))
        assertNull(MatchCapture.withStartTeam(null, start), "no actor view, nothing to fill")
    }

    // The start teams share the held battles' bookkeeping: clear drops them.
    @Test
    fun startTeamsAreCleared() {
        val id = UUID.randomUUID(); val u = UUID.randomUUID()
        MatchCapture.startTeams.hold(id, mapOf(u to listOf("pikachu")))
        assertEquals(listOf("pikachu"), MatchCapture.startTeams.get(id)?.get(u))
        MatchCapture.clearHeld()
        assertNull(MatchCapture.startTeams.get(id))
    }
    // The drain-deadline test moved to TelemetryRound16Test (it now watches the parse and pack stages).
}
