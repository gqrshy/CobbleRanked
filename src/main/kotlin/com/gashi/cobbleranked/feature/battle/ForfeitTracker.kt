package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object ForfeitTracker {
    private data class ForfeitRecord(val uuid: UUID, val turn: Int)
    private val records = ConcurrentHashMap<UUID, ForfeitRecord>()

    fun record(battleId: UUID, uuid: UUID, turn: Int) {
        records[battleId] = ForfeitRecord(uuid, turn)
    }

    // Get and remove (atomic) the forfeit record for battleId.
    fun consume(battleId: UUID): Pair<UUID, Int>? {
        val r = records.remove(battleId) ?: return null
        return r.uuid to r.turn
    }

    // Cleanup on battle end (drops records never consumed via handleBattleVictory).
    fun discard(battleId: UUID) {
        records.remove(battleId)
    }

    fun notifyBlocked(playerUuid: UUID, maxTurns: Int) {
        val player = ServiceLocator.server?.playerManager?.getPlayer(playerUuid) ?: return
        player.sendMessage(LangService.getText("forfeit_blocked", "{max_turns}" to maxTurns.toString()))
    }
}
