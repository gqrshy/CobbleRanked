package com.gashi.cobbleranked.integration.fabric

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

/**
 * Handles player death during ranked activities.
 */
object DeathListener {

    fun register() {
        ServerLivingEntityEvents.ALLOW_DEATH.register { entity, _, _ ->
            if (entity is ServerPlayerEntity) {
                handlePlayerDeath(entity)
            }
            true // Always allow death to proceed
        }
    }

    private fun handlePlayerDeath(player: ServerPlayerEntity) {
        val uuid = player.uuid

        MusicService.stopAll(player)

        // Clear restrictions, except while a cross-region match waits for its rival or this player leaves for it
        // (2.4.21: dying there must not lift the ranked PvP block, see PvpGuard)
        if (ServiceLocator.globalQueue?.isBusy(uuid) != true) RestrictionService.clear(uuid)

        // Remove from queue (no cooldown for death)
        ServiceLocator.queueManager.removeFromQueue(uuid, applyQueueJoinCooldown = false)

        // Handle active match forfeit
        handleMatchForfeit(uuid)
    }

    private fun handleMatchForfeit(uuid: UUID) {
        val match = ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match -> match.players.any { it.uuid == uuid } }
            ?: return

        // Only process forfeit for in-progress battles
        // For Preparing/TeamSelection states, the existing flow (cancelMatch) handles cleanup
        if (match.state !is MatchState.InProgress) return

        // Determine winner and loser
        val winnerUuids = match.players.filter { it.uuid != uuid }.map { it.uuid }
        val loserUuids = listOf(uuid)

        // ELO calculation is handled by EndHandler - don't duplicate here
        val result = MatchResult(
            winnerUuids = winnerUuids,
            loserUuids = loserUuids,
            reason = EndReason.DEATH
        )

        ServiceLocator.battleCoordinator.endMatch(match.id, result)
    }
}
