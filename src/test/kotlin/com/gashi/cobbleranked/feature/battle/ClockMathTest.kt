package com.gashi.cobbleranked.feature.battle

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClockMathTest {

    // ---- PlayerClock: real elapsed time, increment only on a real move ----

    @Test
    fun chargesRealMillisecondsNotWholeSeconds() {
        val c = PlayerClock(budgetMs = 300_000, incrementMs = 10_000)
        c.start(0)
        assertEquals(299_250, c.remainingMs(750))   // 0.75 s already counts
        c.stop(750, creditIncrement = false)
        assertEquals(299_250, c.remainingMs(10_000)) // stopped: no more drain
        assertEquals(750, c.usedMs(10_000))
    }

    @Test
    fun realMoveGetsIncrementCappedAtBudget() {
        val c = PlayerClock(300_000, 10_000)
        c.start(0); c.stop(4_000, creditIncrement = true)
        assertEquals(300_000, c.remainingMs(4_000))  // 296 s + 10 s, capped at 300 s
        c.start(10_000); c.stop(40_000, creditIncrement = true)
        assertEquals(280_000, c.remainingMs(40_000)) // 300 - 30 + 10
    }

    @Test
    fun autoPickedTurnGetsNoIncrement() {
        val c = PlayerClock(300_000, 10_000)
        c.start(0); c.stop(60_000, creditIncrement = false) // turn expired, server picked
        assertEquals(240_000, c.remainingMs(60_000))
    }

    @Test
    fun reArmDoesNotRefundSpentTime() {
        val c = PlayerClock(300_000, 10_000)
        c.start(0)
        c.start(20_000)            // re-arm of the same turn keeps the original start
        assertEquals(270_000, c.remainingMs(30_000))
    }

    @Test
    fun stallerRunsOutBeforeA25MinuteMatchTimer() {
        // Singles preset: 300 s, +10 s, turns answered at 55 s every time.
        val c = PlayerClock(300_000, 10_000)
        var t = 0L
        var turns = 0
        while (c.remainingMs(t) > 0 && turns < 100) {
            c.start(t)
            val answer = minOf(55_000L, c.remainingMs(t))
            t += answer
            if (c.remainingMs(t) <= 0) break
            c.stop(t, creditIncrement = true)
            t += 10_000 // animations, opponent
            turns++
        }
        assertTrue(t < 25 * 60_000, "the staller must lose on time before the match timer (t=${t / 1000}s)")
        assertTrue(turns <= 7, "about 6-7 slow turns, got $turns")
    }

    @Test
    fun movingAfterZeroDoesNotSaveThePlayer() {
        val c = PlayerClock(30_000, 10_000)
        c.start(0)
        c.stop(31_000, creditIncrement = true) // move lands 1 s after the clock hit zero
        assertTrue(c.exhausted)
        assertTrue(c.isOut(31_000))
        assertTrue(c.remainingMs(31_000) <= 0)   // no increment refund
    }

    @Test
    fun autoPickAfterZeroStillCountsAsOut() {
        val c = PlayerClock(30_000, 10_000)
        c.start(0)
        c.stop(60_000, creditIncrement = false)
        assertTrue(c.exhausted)
    }

    @Test
    fun stopWithoutStartIsNoOp() {
        val c = PlayerClock(300_000, 10_000)
        assertFalse(c.stop(1_000, true))
        assertEquals(300_000, c.remainingMs(5_000))
    }

    // ---- MatchTimerTiebreak ----

    private val a = UUID.randomUUID()
    private val b = UUID.randomUUID()

    @Test
    fun stallerLosesEvenWhenAhead() {
        val ahead = MatchTimerTiebreak.Standing(a, alive = 5, hpFraction = 0.9, usedMs = 280_000)
        val behind = MatchTimerTiebreak.Standing(b, alive = 2, hpFraction = 0.3, usedMs = 120_000)
        val out = MatchTimerTiebreak.decide(ahead, behind, 60_000, 1.5)
        assertIs<MatchTimerTiebreak.Outcome.Win>(out)
        assertEquals(b, out.winner); assertEquals(a, out.loser); assertTrue(out.byStall)
    }

    @Test
    fun smallClockDifferenceFallsBackToPokemonThenHp() {
        val x = MatchTimerTiebreak.Standing(a, 3, 0.5, 200_000)
        val y = MatchTimerTiebreak.Standing(b, 2, 0.9, 170_000) // 30 s gap < 60 s
        val out = MatchTimerTiebreak.decide(x, y, 60_000, 1.5)
        assertIs<MatchTimerTiebreak.Outcome.Win>(out)
        assertEquals(a, out.winner); assertFalse(out.byStall)
    }

    @Test
    fun bigGapButSmallRatioIsNotStall() {
        // 400 s vs 300 s: 100 s gap but only 1.33x -> both played long, use the board.
        val x = MatchTimerTiebreak.Standing(a, 2, 0.4, 400_000)
        val y = MatchTimerTiebreak.Standing(b, 2, 0.6, 300_000)
        val out = MatchTimerTiebreak.decide(x, y, 60_000, 1.5)
        assertIs<MatchTimerTiebreak.Outcome.Win>(out)
        assertEquals(b, out.winner); assertFalse(out.byStall)
    }

    @Test
    fun equalBoardIsDraw() {
        val x = MatchTimerTiebreak.Standing(a, 2, 0.5, 100_000)
        val y = MatchTimerTiebreak.Standing(b, 2, 0.5, 100_000)
        assertIs<MatchTimerTiebreak.Outcome.Draw>(MatchTimerTiebreak.decide(x, y, 60_000, 1.5))
    }

    @Test
    fun noClockDataUsesBoardOnly() {
        val x = MatchTimerTiebreak.Standing(a, 1, 0.5, null)
        val y = MatchTimerTiebreak.Standing(b, 2, 0.1, null)
        val out = MatchTimerTiebreak.decide(x, y, 60_000, 1.5)
        assertIs<MatchTimerTiebreak.Outcome.Win>(out)
        assertEquals(b, out.winner)
    }
}
