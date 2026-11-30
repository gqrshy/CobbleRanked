package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.service.QueueEntry
import java.util.UUID

/**
 * Pairs that already used their rewarded matches ([WinTradeGuard], rule REPEAT). The queue never
 * pairs them (2.4.54): a match between them would give nothing and still count as voided against
 * the season reward of both. Cached because matchmaking runs every second and must not wait for
 * the database; refreshed in the background by the queue. Unreadable database = the last list is
 * kept (its entries still expire by themselves); never loaded = nobody is blocked.
 */
object PairLimit {

    data class Played(val uuidA: String, val uuidB: String, val at: Long)

    const val REFRESH_MS = 3_000L

    /** Pair key -> moment it may play a rewarded match again. */
    @Volatile
    private var blocked: Map<Pair<String, String>, Long> = emptyMap()

    private fun key(a: String, b: String) = if (a < b) a to b else b to a

    /** Pure rule, unit-tested: pairs with [max] or more matches in the window, and until when. */
    internal fun compute(played: List<Played>, now: Long, windowMs: Long, max: Int): Map<Pair<String, String>, Long> {
        if (max <= 0) return emptyMap()
        val out = HashMap<Pair<String, String>, Long>()
        for ((pair, rows) in played.groupBy { key(it.uuidA, it.uuidB) }) {
            if (rows.size < max) continue
            // Free again once only max - 1 of them are still inside the window.
            val until = rows.map { it.at }.sorted()[rows.size - max] + windowMs
            if (until > now) out[pair] = until
        }
        return out
    }

    fun isBlocked(a: UUID, b: UUID, now: Long = System.currentTimeMillis()): Boolean =
        (blocked[key(a.toString(), b.toString())] ?: 0L) > now

    /** True when somebody in [waiting] would be a rival for [entry] and only the limit keeps them apart. */
    fun skipsAWaitingRival(
        entry: QueueEntry,
        waiting: List<QueueEntry>,
        now: Long = System.currentTimeMillis(),
        eloCompatible: (QueueEntry) -> Boolean
    ): Boolean = waiting.any {
        it.uuid != entry.uuid && it.format == entry.format && it.isRanked == entry.isRanked &&
            isBlocked(entry.uuid, it.uuid, now) && eloCompatible(it)
    }

    suspend fun refresh() {
        try {
            val played = WinTradeGuard.recentPairMatches() ?: return
            val c = ServiceLocator.config.battle.antiWinTrade
            blocked = compute(played, System.currentTimeMillis(), c.windowHours.coerceAtLeast(1) * 3_600_000L, c.maxMatchesPerPair)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[WinTrade] Could not refresh the pairs at their limit: ${e.message}")
        }
    }

    /** Tests only. */
    internal fun replaceForTest(map: Map<Pair<String, String>, Long>) {
        blocked = map
    }
}
