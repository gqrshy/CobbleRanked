package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.core.model.match.MatchType
import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.pokemon.Pokemon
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
        syncBattleStateToRedis(match.players.map { it.uuid }, true)
    }

    fun unregister(matchId: UUID) {
        val match = matches.remove(matchId)
        val playerUuids = if (match != null) {
            match.players.map { it.uuid }
        } else {
            playerToMatch.entries.filter { it.value == matchId }.map { it.key }
        }
        playerUuids.forEach { uuid -> playerToMatch.remove(uuid) }
        if (playerUuids.isNotEmpty()) {
            syncBattleStateToRedis(playerUuids, false)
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

    fun getBattleIdByPlayer(playerUuid: UUID): UUID? {
        val match = getMatchByPlayer(playerUuid) ?: return null
        val state = match.state
        return if (state is MatchState.InProgress) state.battleId else null
    }

    fun isRankedBattle(battleId: UUID): Boolean {
        return matches.values.any { match ->
            val state = match.state
            state is MatchState.InProgress && state.battleId == battleId && match.type == MatchType.RANKED
        }
    }

    fun isTrackedBattle(battleId: UUID): Boolean {
        return matches.values.any { match ->
            val state = match.state
            state is MatchState.InProgress && state.battleId == battleId
        }
    }

    fun getMatchByBattleId(battleId: UUID): Match? {
        return matches.values.find { match ->
            val state = match.state
            state is MatchState.InProgress && state.battleId == battleId
        }
    }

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
