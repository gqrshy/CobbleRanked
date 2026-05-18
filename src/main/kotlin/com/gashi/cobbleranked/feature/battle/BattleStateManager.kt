package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.core.model.match.MatchType
import com.gashi.cobbleranked.ServiceLocator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BattleStateManager {
    private val matches = ConcurrentHashMap<UUID, Match>()
    private val playerToMatch = ConcurrentHashMap<UUID, UUID>()

    fun register(match: Match) {
        matches[match.id] = match
        match.players.forEach { player ->
            playerToMatch[player.uuid] = match.id
        }
        // Sync to Redis for cross-server matchmaking awareness
        syncBattleStateToRedis(match.players.map { it.uuid }, true)
    }

    fun unregister(matchId: UUID) {
        val match = matches.remove(matchId)
        if (match != null) {
            match.players.forEach { player ->
                playerToMatch.remove(player.uuid)
            }
            // Clear Redis battle state
            syncBattleStateToRedis(match.players.map { it.uuid }, false)
        }
    }

    fun updateState(matchId: UUID, state: MatchState) {
        matches.computeIfPresent(matchId) { _, match -> match.copy(state = state) }
    }

    fun getMatch(matchId: UUID): Match? = matches[matchId]

    fun getMatchByPlayer(playerUuid: UUID): Match? =
        playerToMatch[playerUuid]?.let { matches[it] }

    fun isInMatch(playerUuid: UUID): Boolean = playerToMatch.containsKey(playerUuid)

    fun getAllMatches(): List<Match> = matches.values.toList()

    /**
     * Get the battle ID for a player currently in an active battle.
     * Returns null if the player is not in an active battle.
     */
    fun getBattleIdByPlayer(playerUuid: UUID): UUID? {
        val match = getMatchByPlayer(playerUuid) ?: return null
        val state = match.state
        return if (state is MatchState.InProgress) state.battleId else null
    }

    /**
     * Check if a battle ID belongs to a ranked match.
     */
    fun isRankedBattle(battleId: UUID): Boolean {
        return matches.values.any { match ->
            val state = match.state
            state is MatchState.InProgress && state.battleId == battleId && match.type == MatchType.RANKED
        }
    }

    /**
     * Check if a battle ID belongs to any tracked match (ranked or casual).
     */
    fun isTrackedBattle(battleId: UUID): Boolean {
        return matches.values.any { match ->
            val state = match.state
            state is MatchState.InProgress && state.battleId == battleId
        }
    }

    /**
     * Get the match by battle ID.
     */
    fun getMatchByBattleId(battleId: UUID): Match? {
        return matches.values.find { match ->
            val state = match.state
            state is MatchState.InProgress && state.battleId == battleId
        }
    }

    /**
     * Sync player battle state to Redis for cross-server matchmaking awareness.
     * Prevents global queue from re-matching players already in battle.
     */
    private fun syncBattleStateToRedis(playerUuids: List<UUID>, inBattle: Boolean) {
        val crossServer = ServiceLocator.crossServerManager ?: return
        if (!crossServer.isEnabled) return
        val globalQueue = crossServer.globalQueueManager ?: return

        for (uuid in playerUuids) {
            if (inBattle) {
                globalQueue.setPlayerInBattleState(uuid)
            } else {
                globalQueue.clearPlayerBattleState(uuid)
            }
        }
    }
}
