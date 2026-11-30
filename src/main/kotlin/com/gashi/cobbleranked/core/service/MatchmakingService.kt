package com.gashi.cobbleranked.core.service

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.queue.RecentOpponentTracker
import com.gashi.cobbleranked.infrastructure.config.model.FormatMatchmaking
import com.gashi.cobbleranked.infrastructure.config.model.MatchmakingConfig
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.abs

data class QueueEntry(
    val uuid: UUID,
    val format: BattleFormat,
    val elo: Int,
    val joinedAt: Instant,
    val isRanked: Boolean = true
)

data class MatchPair(
    val player1: QueueEntry,
    val player2: QueueEntry
)

interface MatchmakingService {
    /** [canPlay]: extra condition of the caller (the shared queue: one of the two has a free arena). */
    fun findMatch(
        queue: List<QueueEntry>,
        format: BattleFormat,
        canPlay: (QueueEntry, QueueEntry) -> Boolean = { _, _ -> true }
    ): MatchPair?
    fun isEloCompatible(entry1: QueueEntry, entry2: QueueEntry): Boolean
}

class DefaultMatchmakingService(
    private val config: MatchmakingConfig,
    private val recentOpponentTracker: RecentOpponentTracker? = null,
    /** Pairs at their rewarded-match limit are never matched, ranked or casual. */
    private val pairBlocked: (UUID, UUID) -> Boolean = { a, b ->
        com.gashi.cobbleranked.feature.battle.PairLimit.isBlocked(a, b)
    }
) : MatchmakingService {

    override fun findMatch(
        queue: List<QueueEntry>,
        format: BattleFormat,
        canPlay: (QueueEntry, QueueEntry) -> Boolean
    ): MatchPair? {
        val battleStateManager = com.gashi.cobbleranked.ServiceLocator.battleStateManager
        val eligible = if (battleStateManager != null) {
            queue.filter { it.format == format && !battleStateManager.isInMatch(it.uuid) }
        } else {
            queue.filter { it.format == format }
        }

        val candidates = eligible.sortedBy { it.joinedAt }

        val rankedCandidates = candidates.filter { it.isRanked }
        val rankedMatch = findMatchAmong(rankedCandidates, canPlay)
        if (rankedMatch != null) return rankedMatch

        val casualCandidates = candidates.filter { !it.isRanked }
        return findMatchAmong(casualCandidates, canPlay)
    }

    private fun findMatchAmong(
        candidates: List<QueueEntry>,
        canPlay: (QueueEntry, QueueEntry) -> Boolean
    ): MatchPair? {
        if (candidates.size < 2) return null

        val tracker = if (config.recentOpponentAvoidance.enabled) recentOpponentTracker else null

        // Every pair that could play right now, oldest searches first.
        val playable = ArrayList<Pair<QueueEntry, QueueEntry>>()
        for (i in candidates.indices) {
            for (j in i + 1 until candidates.size) {
                val a = candidates[i]
                val b = candidates[j]
                if (isEloCompatible(a, b) && !pairBlocked(a.uuid, b.uuid) && canPlay(a, b)) playable += a to b
            }
        }
        // The recent-opponent rule only holds a pair back while the queue offers alternatives: players
        // nobody can be paired with do not count.
        val matchable = playable.flatMapTo(HashSet()) { listOf(it.first.uuid, it.second.uuid) }.size

        for ((a, b) in playable) {
            if (tracker != null) {
                val waitTime = Duration.between(a.joinedAt, Instant.now()).seconds
                if (tracker.areRecentOpponents(a.uuid, b.uuid, matchable, waitTime)) continue // Skip recent opponents
            }
            return MatchPair(a, b)
        }
        return null
    }

    private fun getMatchmakingConfig(format: BattleFormat): FormatMatchmaking {
        return com.gashi.cobbleranked.ServiceLocator.seasonManager
            ?.currentPreset?.getFormat(format)?.matchmaking
            ?: FormatMatchmaking()
    }

    override fun isEloCompatible(entry1: QueueEntry, entry2: QueueEntry): Boolean {
        val matchmakingConfig = getMatchmakingConfig(entry1.format)
        if (!matchmakingConfig.enforceEloRange) return true

        val eloDiff = abs(entry1.elo - entry2.elo)

        if (eloDiff <= matchmakingConfig.immediateMatchRange) return true

        val waitTime1 = Duration.between(entry1.joinedAt, Instant.now()).seconds
        val waitTime2 = Duration.between(entry2.joinedAt, Instant.now()).seconds
        val maxWait = maxOf(waitTime1, waitTime2)

        val expandedRange = matchmakingConfig.getExpandedRange(maxWait)
        return eloDiff <= expandedRange
    }
}
