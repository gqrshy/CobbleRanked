package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2.4.12 · Fixes after the Codex closing review 10 (E:/tmp/ranked-wt-fase1/codex-cierre10). */
class TelemetryRound10Test {

    private val files = mutableListOf<File>()

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        files.forEach { it.delete() }
    }

    private fun db(): org.sqlite.SQLiteDataSource {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        val f = File(dir, "r10-${UUID.randomUUID()}.db").also { files += it }
        return org.sqlite.SQLiteDataSource().apply { url = "jdbc:sqlite:${f.absolutePath}" }
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(20) }
        return false
    }

    private fun snap() = MatchSnapshot(
        UUID.randomUUID().toString(), "b", "Season 5", "SINGLES", "RANKED", "pruebas", 1, 2, null, 3, "BATTLE_END", true,
        MatchSnapshot.Participant("aaaa"), MatchSnapshot.Participant("bbbb"), "aaaa", null, null
    )

    // Every real cause fits end_reason VARCHAR(16) and replaces only the stored reason.
    @Test
    fun everyTelemetryReasonFitsAndOverrides() {
        val r = MatchResult(emptyList(), emptyList(), EndReason.ADMIN_CANCEL)
        for (t in TelemetryEndReason.values()) {
            assertTrue(t.name.length <= 16, t.name)
            assertEquals(t.name, MatchCapture.endReasonOf(r, t))
        }
        assertEquals("ADMIN_CANCEL", MatchCapture.endReasonOf(r, null))
        assertEquals(EndReason.ADMIN_CANCEL, r.reason)
    }

    // A writer stuck in a write past stop() finishes after the next start: it never touches the new start's counters.
    @Test
    fun aStaleWriterNeverTouchesTheNextStartsCounters() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MatchTelemetry.startWith(db(), "zza", false, "pruebas", "2.4.12", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        MatchTelemetry.testWriteHook = {
            entered.countDown()
            // Ignores the interrupt stop() sends, like a JDBC call that does not answer it.
            while (true) { try { release.await(); break } catch (_: InterruptedException) {} }
            throw java.sql.SQLException("late failure of the old writer")
        }
        MatchTelemetry.submitNow(snap(), null)
        assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS), "old writer inside its write")
        MatchTelemetry.stop(0)
        MatchTelemetry.testWriteHook = null
        MatchTelemetry.startWith(db(), "zzb", false, "pruebas", "2.4.12", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        release.countDown()
        Thread.sleep(300)
        assertEquals(Triple(0L, 0L, 0L), MatchTelemetry.stats(), "the new start counts nothing of the old one")
        MatchTelemetry.submitNow(snap(), null)
        assertTrue(waitFor(3_000) { MatchTelemetry.stats() == Triple(1L, 0L, 0L) }, "new start: ${MatchTelemetry.stats()}")
    }

    // A deferred battle read queued before stop() and run after the next start never reads the battle.
    @Test
    fun aDeferredReadFromAStoppedStartNeverReadsTheBattle() {
        val tasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        MatchTelemetry.testExecutor = object : MatchTelemetry.ServerExec {
            private val serving = ThreadLocal.withInitial { false }
            override val isOnThread get() = serving.get()
            override fun execute(task: Runnable) { tasks += Runnable { serving.set(true); try { task.run() } finally { serving.set(false) } } }
        }
        val reads = AtomicInteger()
        MatchCapture.testBattleReader = { reads.incrementAndGet(); MatchCapture.BattleFacts(4, emptyMap(), listOf("|turn|1"), false) }
        MatchTelemetry.startWith(db(), "zzc", false, "pruebas", "2.4.12", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        fun closeOffThread(): MatchSnapshot = MatchTelemetry.testAdmit(MatchSnapshot.build(
            UUID.randomUUID(), listOf(UUID.randomUUID(), UUID.randomUUID()), null, null, "BATTLE_END", 1,
            { UUID.randomUUID() }, { "S" }, { "F" }, { "T" }, { "R" }, { 1L }, { 2L }, { 3 },
            { error("x") }, { error("x") }, { error("x") }, { error("x") }, { error("x") }, needsFacts = true
        )!!)!!
        MatchTelemetry.prefetch(closeOffThread())
        assertEquals(1, tasks.size)
        MatchTelemetry.stop(0)
        MatchTelemetry.startWith(db(), "zzd", false, "pruebas", "2.4.12", 10)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        tasks.poll()!!.run()
        assertEquals(0, reads.get(), "the stopped start's read was skipped")
        // The running start still reads its own.
        MatchTelemetry.prefetch(closeOffThread())
        tasks.poll()!!.run()
        assertEquals(1, reads.get())
    }

    // Capture off (telemetry.enabled false): the victory/flee closes see isCapturing() false and skip the
    // telemetry-only copy and reflection.
    @Test
    fun captureOffIsSeenByTheCloses() {
        MatchTelemetry.startWith(db(), "zze", false, "pruebas", "2.4.12", 10, capture = false)
        assertTrue(waitFor(3_000) { MatchTelemetry.isReady() })
        assertFalse(MatchTelemetry.isCapturing())
    }
}
