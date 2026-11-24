package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.presentation.command.elapsedText
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.10-2.4.11 · Fixes after the Codex closing reviews 8 and 9 (E:/tmp/ranked-wt-fase1/codex-cierre8, -9). */
class TelemetryRound9Test {

    private var dbFile: File? = null

    @AfterTest
    fun reset() {
        MatchTelemetry.resetForTest()
        dbFile?.delete()
    }

    private fun startTelemetry() {
        val dir = File("build/tmp/telemetry-test").apply { mkdirs() }
        val f = File(dir, "r9-${UUID.randomUUID()}.db").also { dbFile = it }
        val ds = org.sqlite.SQLiteDataSource().apply { url = "jdbc:sqlite:${f.absolutePath}" }
        MatchTelemetry.startWith(ds, "zz9", false, "pruebas", "2.4.11", 10)
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(50) }
        return false
    }

    // Expired entries leave memory on a sweep, with no new hold or retire.
    @Test
    fun sweepDropsExpiredEntriesOnItsOwn() {
        var now = 0L
        val h = HeldBattles<String>(maxHeld = 10, retireMs = 100, maxAgeMs = 1_000, clock = { now })
        val a = UUID.randomUUID(); val b = UUID.randomUUID()
        assertTrue(h.hold(a, "a")); assertTrue(h.hold(b, "b"))
        now = 999
        h.sweep()
        assertEquals(2, h.size())
        now = 1_000
        h.sweep()
        assertEquals(0, h.size())
    }

    // A completed read drops the reference at once.
    @Test
    fun removeDropsTheReference() {
        val h = HeldBattles<String>()
        val a = UUID.randomUUID()
        h.hold(a, "a")
        h.remove(null)
        assertEquals(1, h.size())
        h.remove(a)
        assertEquals(0, h.size())
        assertNull(h.get(a))
    }

    // The same battle is held while telemetry captures and skipped while it does not (the gate of MatchCapture.hold).
    @Test
    fun holdOnlyWhileTelemetryCaptures() {
        val cache = HeldBattles<String>()
        val id = UUID.randomUUID()
        assertNull(MatchTelemetry.capturingGen())
        assertFalse(MatchCapture.holdIfCapturing(cache, id) { "battle" })
        assertEquals(0, cache.size())
        startTelemetry()
        assertTrue(waitFor(3_000) { MatchTelemetry.capturingGen() != null })
        assertTrue(MatchCapture.holdIfCapturing(cache, id) { "battle" })
        assertEquals("battle", cache.get(id))
    }

    // The telemetry worker itself sweeps held battles: an expired one leaves with no other battle held or retired.
    @Test
    fun theWriterSweepsExpiredHeldBattles() {
        var now = 0L
        val original = MatchCapture.held
        val fake = HeldBattles<com.cobblemon.mod.common.api.battles.model.PokemonBattle>(maxAgeMs = 1_000, clock = { now })
        @Suppress("UNCHECKED_CAST")
        (fake as HeldBattles<Any>).hold(UUID.randomUUID(), "battle")
        try {
            MatchCapture.held = fake
            now = 5_000
            assertEquals(1, fake.size(), "nothing swept it yet")
            startTelemetry()
            assertTrue(waitFor(3_000) { fake.size() == 0 }, "the worker swept the expired entry")
            assertTrue(MatchTelemetry.capturingGen() != null, "swept by the running worker, not by stop()")
        } finally {
            MatchTelemetry.stop(0)
            MatchCapture.held = original
        }
    }

    class FakeBattle(private val r: Any?) { fun getEndResult(): Any? = r }
    enum class FakeEnd { VICTORY, FORFEIT, FLED }

    // Cobblemon's own forfeit (endResult = FORFEIT before BATTLE_VICTORY) is told apart from a normal victory.
    @Test
    fun nativeForfeitIsReadFromTheBattle() {
        assertEquals(TelemetryEndReason.FORFEIT, MatchCapture.nativeEndReason(FakeBattle(FakeEnd.FORFEIT)))
        assertNull(MatchCapture.nativeEndReason(FakeBattle(FakeEnd.VICTORY)))
        assertNull(MatchCapture.nativeEndReason(FakeBattle(null)))
        assertNull(MatchCapture.nativeEndReason(Any()), "no endResult: never throws")
    }

    // Telemetry's end_reason: its own when given (native FORFEIT, AFK), else the game's; the game's result is untouched.
    @Test
    fun telemetryReasonOverridesOnlyTheStoredReason() {
        val r = MatchResult(listOf(UUID.randomUUID()), listOf(UUID.randomUUID()), EndReason.FORFEIT)
        assertEquals("AFK", MatchCapture.endReasonOf(r, TelemetryEndReason.AFK))
        assertEquals("FORFEIT", MatchCapture.endReasonOf(r, null))
        assertEquals(EndReason.FORFEIT, r.reason)
    }

    // Staff history: exact elapsed times, never rounded up.
    @Test
    fun historyTimesAreNotRoundedUp() {
        assertEquals("0 s", elapsedText(-5))
        assertEquals("0 s", elapsedText(999))
        assertEquals("45 s", elapsedText(45_000))
        assertEquals("1 min", elapsedText(61_000))
        assertEquals("1 min", elapsedText(119_999))
        assertEquals("1 h", elapsedText(3_600_000))
        assertEquals("2 h 5 min", elapsedText(7_500_000))
    }
}
