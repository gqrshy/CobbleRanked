package com.gashi.cobbleranked.feature.queue

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks recent opponents to avoid repeated matchups.
 */
class RecentOpponentTracker(
    private val avoidCount: Int = 3,
    private val expirationSeconds: Int = 300,
    private val minimumQueueSize: Int = 4,
    private val relaxAfterSeconds: Long = 60
) {
    private data class OpponentRecord(val opponentUuid: UUID, val timestamp: Long = System.currentTimeMillis())
    private val recentOpponents = ConcurrentHashMap<UUID, MutableList<OpponentRecord>>()

    /**
     * Record a battle between two players.
     */
    fun recordBattle(player1: UUID, player2: UUID) {
        val now = System.currentTimeMillis()

        addRecord(player1, OpponentRecord(player2, now))
        addRecord(player2, OpponentRecord(player1, now))
    }

    private fun addRecord(player: UUID, record: OpponentRecord) {
        val opponents = recentOpponents.computeIfAbsent(player) { mutableListOf() }
        synchronized(opponents) {
            opponents.add(record)
            if (opponents.size > avoidCount) {
                repeat(opponents.size - avoidCount) { opponents.removeAt(0) }
            }
        }
    }

    /**
     * Check if two players are recent opponents.
     */
    fun areRecentOpponents(
        player1: UUID,
        player2: UUID,
        queueSize: Int = Int.MAX_VALUE,
        waitTimeSeconds: Long = 0
    ): Boolean {
        if (queueSize < minimumQueueSize) return false
        if (relaxAfterSeconds > 0 && waitTimeSeconds >= relaxAfterSeconds) return false

        val opponents = recentOpponents[player1] ?: return false
        synchronized(opponents) {
            cleanExpired(opponents)
            return opponents.any { it.opponentUuid == player2 }
        }
    }

    /**
     * Get recent opponents for a player.
     */
    fun getRecentOpponents(player: UUID): List<UUID> {
        val opponents = recentOpponents[player] ?: return emptyList()
        synchronized(opponents) {
            cleanExpired(opponents)
            return opponents.map { it.opponentUuid }
        }
    }

    private fun cleanExpired(opponents: MutableList<OpponentRecord>) {
        if (expirationSeconds <= 0) return
        val cutoff = System.currentTimeMillis() - expirationSeconds * 1000L
        opponents.removeIf { it.timestamp < cutoff }
    }

    fun clearPlayer(player: UUID) { recentOpponents.remove(player) }
    fun clearAll() = recentOpponents.clear()

    /**
     * Forget a specific pair (both directions). Called from `BattleCoordinator.cancelMatch`
     * so two players whose match was cancelled can immediately be re-paired without waiting
     * for [expirationSeconds] or for [relaxAfterSeconds] to elapse.
     */
    fun clearPair(player1: UUID, player2: UUID) {
        recentOpponents[player1]?.let { list ->
            synchronized(list) { list.removeIf { it.opponentUuid == player2 } }
        }
        recentOpponents[player2]?.let { list ->
            synchronized(list) { list.removeIf { it.opponentUuid == player1 } }
        }
    }
}
