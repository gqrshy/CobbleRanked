package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.service.DefaultMatchmakingService
import com.gashi.cobbleranked.core.service.QueueEntry
import com.gashi.cobbleranked.feature.queue.RecentOpponentTracker
import com.gashi.cobbleranked.infrastructure.config.model.MatchmakingConfig
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairLimitTest {

    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 100 * day

    @AfterTest
    fun clean() = PairLimit.replaceForTest(emptyMap())

    private fun played(vararg hoursAgo: Int) = hoursAgo.map { PairLimit.Played("a", "b", now - it * hour) }

    @Test
    fun twoMatchesDoNotBlockThePair() {
        assertTrue(PairLimit.compute(played(1, 2), now, day, 3).isEmpty())
    }

    @Test
    fun thirdMatchBlocksUntilTheOldestLeavesTheWindow() {
        val blocked = PairLimit.compute(played(1, 2, 20), now, day, 3)
        assertEquals(now - 20 * hour + day, blocked["a" to "b"])
    }

    @Test
    fun voidedExtraMatchesKeepThePairBlockedLonger() {
        // 4 in the window: two must expire before the next one would be rewarded.
        val blocked = PairLimit.compute(played(1, 2, 10, 20), now, day, 3)
        assertEquals(now - 10 * hour + day, blocked["a" to "b"])
        // Same moment as the verdict's own countdown after the 4th match.
        val prior = listOf(now - 20 * hour, now - 10 * hour, now - 2 * hour)
        assertEquals(
            now - hour + WinTradeGuard.msUntilRewarded(prior, now - hour, day, 3),
            blocked.getValue("a" to "b")
        )
    }

    @Test
    fun oldMatchesAndDisabledLimitBlockNothing() {
        assertTrue(PairLimit.compute(played(25, 26, 27), now, day, 3).isEmpty())
        assertTrue(PairLimit.compute(played(1, 2, 3), now, day, 0).isEmpty())
    }

    @Test
    fun orderOfThePlayersDoesNotMatter() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val rows = listOf(
            PairLimit.Played(a.toString(), b.toString(), now - hour),
            PairLimit.Played(b.toString(), a.toString(), now - 2 * hour),
            PairLimit.Played(a.toString(), b.toString(), now - 3 * hour)
        )
        PairLimit.replaceForTest(PairLimit.compute(rows, now, day, 3))
        assertTrue(PairLimit.isBlocked(a, b, now))
        assertTrue(PairLimit.isBlocked(b, a, now))
        assertFalse(PairLimit.isBlocked(a, b, now + 22 * hour))
    }

    @Test
    fun noticeOnlyWhenABlockedRivalIsSearchingTheSameMode() {
        val a = entry(UUID.randomUUID(), 40)
        val b = entry(UUID.randomUUID(), 5)
        val key = listOf(a.uuid.toString(), b.uuid.toString()).sorted()
        PairLimit.replaceForTest(mapOf((key[0] to key[1]) to now + hour))
        assertTrue(PairLimit.skipsAWaitingRival(a, listOf(a, b), now) { true })
        assertFalse(PairLimit.skipsAWaitingRival(a, listOf(a), now) { true })
        assertFalse(PairLimit.skipsAWaitingRival(a, listOf(a, b.copy(isRanked = false)), now) { true })
        assertFalse(PairLimit.skipsAWaitingRival(a, listOf(a, b), now) { false })
    }

    @Test
    fun aPairNobodyCanHostDoesNotHoldBackTheNextOne() {
        val a = entry(UUID.randomUUID(), 90)
        val b = entry(UUID.randomUUID(), 80)
        val c = entry(UUID.randomUUID(), 10)
        val service = DefaultMatchmakingService(MatchmakingConfig(), null) { _, _ -> false }
        // Only pairs with c have a free arena, so the oldest pair (a, b) has no host.
        val pair = service.findMatch(listOf(a, b, c), BattleFormat.SINGLES) { x, y -> x.uuid == c.uuid || y.uuid == c.uuid }!!
        assertEquals(setOf(a.uuid, c.uuid), setOf(pair.player1.uuid, pair.player2.uuid))
    }

    @Test
    fun playersNobodyCanPlayDoNotMakeTheRecentRivalRuleStrict() {
        val a = entry(UUID.randomUUID(), 20)
        val b = entry(UUID.randomUUID(), 15)
        val c = entry(UUID.randomUUID(), 10)
        val d = entry(UUID.randomUUID(), 5)
        val tracker = RecentOpponentTracker(minimumQueueSize = 4, relaxAfterSeconds = 60)
        tracker.recordBattle(a.uuid, b.uuid)
        // c and d can play nobody, so the queue really holds two players.
        val service = DefaultMatchmakingService(MatchmakingConfig(), tracker) { x, y ->
            setOf(x, y) != setOf(a.uuid, b.uuid)
        }
        val pair = service.findMatch(listOf(a, b, c, d), BattleFormat.SINGLES)!!
        assertEquals(setOf(a.uuid, b.uuid), setOf(pair.player1.uuid, pair.player2.uuid))
    }

    private fun entry(id: UUID, secondsAgo: Long, ranked: Boolean = true) =
        QueueEntry(id, BattleFormat.SINGLES, 1000, Instant.now().minusSeconds(secondsAgo), ranked)

    @Test
    fun queueSkipsABlockedPairAndTakesTheNextRival() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val c = UUID.randomUUID()
        val service = DefaultMatchmakingService(MatchmakingConfig(), null) { x, y -> setOf(x, y) == setOf(a, b) }

        assertNull(service.findMatch(listOf(entry(a, 90), entry(b, 80)), BattleFormat.SINGLES))
        assertNull(service.findMatch(listOf(entry(a, 90, false), entry(b, 80, false)), BattleFormat.SINGLES))

        val pair = service.findMatch(listOf(entry(a, 90), entry(b, 80), entry(c, 10)), BattleFormat.SINGLES)!!
        assertEquals(setOf(a, c), setOf(pair.player1.uuid, pair.player2.uuid))
    }
}
