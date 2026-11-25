package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.feature.battle.MatchAbsence
import com.gashi.cobbleranked.infrastructure.database.sql.MySqlDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2.4.18 · Fixes after the Codex closing review 16 (E:/tmp/ranked-wt-fase1/codex-cierre16). */
class TelemetryRound16Test {

    private val files = mutableListOf<File>()

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        MatchAbsence.clearForTest()
        files.forEach { it.delete() }
    }

    private fun file(): File {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        return File(dir, "r16-${UUID.randomUUID()}.db").also { files += it }
    }

    private fun ds(f: File) = org.sqlite.SQLiteDataSource().apply { url = "jdbc:sqlite:${f.absolutePath}" }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(20) }
        return false
    }

    private fun snap() = MatchSnapshot(
        UUID.randomUUID().toString(), "b", "Season 5", "SINGLES", "RANKED", "pruebas", 1, 2, null, 3, "BATTLE_END", true,
        MatchSnapshot.Participant("aaaa"), MatchSnapshot.Participant("bbbb"), "aaaa", null, null
    )

    // A pre-battle step that gave up because a player was gone is reported once, and only with capture on.
    @Test
    fun absenceIsNotedOnlyWhileCapturing() {
        val id = UUID.randomUUID()
        MatchAbsence.testCapturing = false
        MatchAbsence.note(id)
        assertEquals(0, MatchAbsence.size(), "capture off: nothing kept")
        assertFalse(MatchAbsence.take(id))
        MatchAbsence.testCapturing = true
        MatchAbsence.note(id); MatchAbsence.note(id)
        assertTrue(MatchAbsence.take(id), "the close sees the absence")
        assertFalse(MatchAbsence.take(id), "and takes it: nothing outlives the match")
        assertEquals(0, MatchAbsence.size())
    }

    // H124 · The server stops waiting for locks and running statements before the client's socket timeout.
    @Test
    fun telemetrySessionsHaveServerLimits() {
        val s = MySqlDatabase.SEPARATE_POOL_SESSION
        assertTrue(s.contains("innodb_lock_wait_timeout = 5"), s)
        assertTrue(s.contains("/*M!") && s.contains("max_statement_time = 8"), s)
    }

    // H139 · Past the deadline: the row being parsed is not packed, and no other row is taken from the queue.
    @Test
    fun nothingIsProcessedPastTheDrainDeadline() {
        val f = file()
        val stages = ConcurrentLinkedQueue<String>()
        val inParse = CountDownLatch(1)
        val release = CountDownLatch(1)
        MatchTelemetry.startWith(ds(f), "zzt", false, "pruebas", "2.4.18", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testStageHook = { st ->
            stages += st
            if (st == "parse" && stages.size == 1) { inParse.countDown(); release.await(5, TimeUnit.SECONDS) }
        }
        MatchTelemetry.submitNow(snap(), listOf("|turn|1"))
        assertTrue(inParse.await(3, TimeUnit.SECONDS))
        MatchTelemetry.submitNow(snap(), listOf("|turn|1"))
        MatchTelemetry.submitNow(snap(), listOf("|turn|1"))
        MatchTelemetry.closeAdmission(100)
        Thread.sleep(300)
        release.countDown()
        Thread.sleep(300)
        assertEquals(listOf("parse"), stages.toList(), "no pack after the deadline, no other row taken")
        MatchTelemetry.stop(1_000L)
    }

    // Before the deadline the same hooks see every stage (the test above is not passing by accident).
    @Test
    fun stagesAreSeenBeforeTheDeadline() {
        val f = file()
        val stages = ConcurrentLinkedQueue<String>()
        MatchTelemetry.startWith(ds(f), "zzu", false, "pruebas", "2.4.18", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testStageHook = { stages += it }
        MatchTelemetry.submitNow(snap(), listOf("|turn|1"))
        assertTrue(waitFor(3_000) { stages.size >= 2 })
        assertEquals(listOf("parse", "pack"), stages.toList())
        MatchTelemetry.stop(1_000L)
    }
}
