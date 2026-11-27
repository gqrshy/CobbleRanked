package com.gashi.cobbleranked.feature.battle.handler

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.screen.TeamSelectionGui
import kotlinx.coroutines.delay
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TeamSelectionHandler {
    private val config get() = ServiceLocator.config.battle
    private val musicConfig get() = ServiceLocator.config.music

    private val activeGuis = ConcurrentHashMap<UUID, TeamSelectionGui>()

    suspend fun handle(match: Match): Map<UUID, List<Pokemon>>? {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size != match.players.size) { com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id); return null }

        val selectionTimeoutSeconds = config.timers.teamSelectionSeconds

        // Re-validate party at match start (party may have changed since queue join)
        for (matchPlayer in match.players) {
            val player = getPlayer(matchPlayer.uuid) ?: continue
            val party = Cobblemon.storage.getParty(player)
            val partyList = party.toList()
            val validationResult = TeamValidator.validate(partyList, match.format)
            if (!validationResult.isValid) {
                val errors = validationResult.errors.joinToString { it.reason }
                CobbleRankedMod.logger.warn("[TeamSelectionHandler] Player ${player.name.string} has invalid party at match start: $errors")
                player.sendMessage(LangService.getText("queue_error_validation_detail", "{reason}" to validationResult.errors.first().reason))
                return null
            }
        }

        // Clear any stale state from previous matches
        match.players.forEach { TeamSelectionGui.clearState(it.uuid) }

        // Stop queue music and play team selection music
        players.forEach { player ->
            stopQueueMusic(player)
            playTeamSelectionMusic(player)
        }

        // Open GUI for each player pair
        val player1 = players[0]
        val player2 = players[1]

        // NOTE: Team validation re-checked above at match start (party may change after queue join)

        // Open GUI on main thread
        ServiceLocator.server?.execute {
            val gui1 = TeamSelectionGui(player1, player2, match) { }
            val gui2 = TeamSelectionGui(player2, player1, match) { }
            activeGuis[player1.uuid] = gui1
            activeGuis[player2.uuid] = gui2
            gui1.open()
            gui2.open()
        }

        // Wait for both players to be ready or timeout
        // Add buffer time to allow GUI's auto-select to complete
        val bufferSeconds = 3
        var remaining = selectionTimeoutSeconds + bufferSeconds
        while (remaining > 0) {
            // 2.4.50 · A player pressed «Salir» in the room: the match is cancelled (AbandonoSala).
            if (com.gashi.cobbleranked.feature.battle.AbandonoSala.abandonada(match.id)) {
                cleanupGuis(players)
                return null
            }
            // Check for disconnects FIRST (early exit - prevents waiting full timeout)
            if (players.any { getPlayer(it.uuid) == null }) {
                com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id)
                cleanupGuis(players)
                return null
            }

            // Check if both players are ready
            val allReady = match.players.all { TeamSelectionGui.isReady(it.uuid) }
            if (allReady) break

            delay(1000)
            remaining--
        }

        // Collect results
        val result = match.players.associate { player ->
            player.uuid to (TeamSelectionGui.getSelection(player.uuid) ?: emptyList())
        }

        // Clean up
        cleanupGuis(players)

        // Validate all teams have selections
        return result.takeIf { it.values.all { team -> team.isNotEmpty() } }
    }

    private fun cleanupGuis(players: List<ServerPlayerEntity>) {
        players.forEach { player ->
            activeGuis[player.uuid]?.cleanup()
            activeGuis.remove(player.uuid)
            TeamSelectionGui.clearState(player.uuid)
        }
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private fun stopQueueMusic(player: ServerPlayerEntity) {
        if (!musicConfig.enabled) return
        MusicService.stop(player)
    }

    private fun playTeamSelectionMusic(player: ServerPlayerEntity) {
        if (!musicConfig.enabled) return
        val entry = musicConfig.teamSelectionMusic.randomOrNull() ?: return
        MusicService.play(player, entry.music, entry.volume, entry.pitch)
    }

    fun stopTeamSelectionMusic(player: ServerPlayerEntity) {
        if (!musicConfig.enabled) return
        MusicService.stop(player)
    }
}
