package com.gashi.cobbleranked.feature.battle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WinTradeGuardTest {

    @Test
    fun firstMatchesOfAPairAreRated() {
        for (prior in 0..1) {
            val v = WinTradeGuard.decide(prior, sameIp = false, maxMatchesPerPair = 3)
            assertFalse(v.voided)
            assertFalse(v.lastRewarded)
            assertEquals(prior + 1, v.pairMatches)
        }
    }

    @Test
    fun thirdMatchIsRatedAndWarnsItWasTheLast() {
        val v = WinTradeGuard.decide(2, sameIp = false, maxMatchesPerPair = 3)
        assertFalse(v.voided)
        assertTrue(v.lastRewarded)
    }

    @Test
    fun fourthAndLaterAreVoidedForRepeat() {
        for (prior in 3..10) {
            val v = WinTradeGuard.decide(prior, sameIp = false, maxMatchesPerPair = 3)
            assertTrue(v.voided)
            assertEquals(WinTradeGuard.Reason.REPEAT, v.reason)
        }
    }

    @Test
    fun sameIpIsVoidedFromTheFirstMatch() {
        val v = WinTradeGuard.decide(0, sameIp = true, maxMatchesPerPair = 3)
        assertTrue(v.voided)
        assertEquals(WinTradeGuard.Reason.SAME_IP, v.reason)
    }

    @Test
    fun zeroLimitDisablesTheRepeatRule() {
        val v = WinTradeGuard.decide(50, sameIp = false, maxMatchesPerPair = 0)
        assertFalse(v.voided)
        assertFalse(v.lastRewarded)
    }

    @Test
    fun durationIsRemainingTimeNeverAClock() {
        assertEquals("1 min", WinTradeMessages.duration(1))
        assertEquals("45 min", WinTradeMessages.duration(45 * 60_000L))
        assertEquals("2 h", WinTradeMessages.duration(2 * 3_600_000L))
        assertEquals("3 h 5 min", WinTradeMessages.duration(3 * 3_600_000L + 5 * 60_000L))
    }

    @Test
    fun rewardsComeBackWhenTheWindowDropsBelowTheLimit() {
        val h = 3_600_000L
        // 3 earlier matches + this one, limit 3: the 2nd oldest must expire.
        assertEquals(8_000L, WinTradeGuard.msUntilRewarded(listOf(1_000L, 2_000L, 3_000L), 4_000L, 10_000L, 3))
        // 6 earlier in a 24 h window (one per hour from t=0), now t=6h, limit 3: 5th oldest (t=4h) must expire.
        val prior = (0L until 6L).map { it * h }
        assertEquals(22 * h, WinTradeGuard.msUntilRewarded(prior, 6 * h, 24 * h, 3))
        assertEquals(0L, WinTradeGuard.msUntilRewarded(emptyList(), 0L, 24 * h, 0))
    }
}
