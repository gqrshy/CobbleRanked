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

object DeathListener {

    fun register() {
        ServerLivingEntityEvents.ALLOW_DEATH.register { entity, _, _ ->
            if (entity is ServerPlayerEntity) {
                handlePlayerDeath(entity)
            }
            true
        }
    }

    private fun handlePlayerDeath(player: ServerPlayerEntity) {
        val uuid = player.uuid

        MusicService.stopAll(player)

        RestrictionService.clear(uuid)

        ServiceLocator.queueManager.removeFromQueue(uuid, applyQueueJoinCooldown = false)

        handleMatchForfeit(uuid)
    }

    private fun handleMatchForfeit(uuid: UUID) {
        val match = ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match -> match.players.any { it.uuid == uuid } }
            ?: return

        if (match.state !is MatchState.InProgress) return

        val winnerUuids = match.players.filter { it.uuid != uuid }.map { it.uuid }
        val loserUuids = listOf(uuid)

        val result = MatchResult(
            winnerUuids = winnerUuids,
            loserUuids = loserUuids,
            reason = EndReason.DEATH
        )

        ServiceLocator.battleCoordinator.endMatch(match.id, result)
    }
}
