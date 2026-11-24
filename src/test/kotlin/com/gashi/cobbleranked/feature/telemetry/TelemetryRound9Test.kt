package com.gashi.cobbleranked.feature.telemetry

import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.10 · Fixes after the Codex closing review 8 (E:/tmp/ranked-wt-fase1/codex-cierre8). */
class TelemetryRound9Test {

    @AfterTest
    fun reset() = MatchTelemetry.resetForTest()

    // Expired entries leave memory on the periodic sweep, with no new hold or retire.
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

    // Telemetry off: nothing is held.
    @Test
    fun noHoldWhileTelemetryIsNotCapturing() {
        assertNull(MatchTelemetry.capturingGen())
        MatchCapture.hold(UUID.randomUUID())
        assertEquals(0, MatchCapture.held.size())
    }
}
