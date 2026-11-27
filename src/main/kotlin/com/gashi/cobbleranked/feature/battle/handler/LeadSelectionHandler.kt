package com.gashi.cobbleranked.feature.battle.handler

import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.presentation.gui.screen.LeadSelectionGui
import kotlinx.coroutines.delay
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LeadSelectionHandler {
    private val config get() = ServiceLocator.config.battle
    private val musicConfig get() = ServiceLocator.config.music

    private val activeGuis = ConcurrentHashMap<UUID, LeadSelectionGui>()

    /**
     * Handle lead selection phase.
     * Returns teams reordered with leads first, or null if selection failed.
     */
    suspend fun handle(match: Match, teams: Map<UUID, List<Pokemon>>): Map<UUID, List<Pokemon>>? {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size != match.players.size) { com.gashi.cobbleranked.feature.battle.MatchAbsence.note(match.id); return null }

        val selectionTimeoutSeconds = config.timers.leadSelectionSeconds

        // Clear any stale state from previous matches
        match.players.forEach { LeadSelectionGui.clearState(it.uuid) }

        // NOTE: Team selection music continues playing from TeamSelectionHandler
        // No need to restart music here

        // Open GUI for each player pair
        val player1 = players[0]
        val player2 = players[1]

        val team1 = teams[player1.uuid] ?: return null
        val team2 = teams[player2.uuid] ?: return null

        // Open GUI on main thread
        ServiceLocator.server?.execute {
            val gui1 = LeadSelectionGui(player1, player2.uuid, team1, match.format)
            val gui2 = LeadSelectionGui(player2, player1.uuid, team2, match.format)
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
            val allReady = match.players.all { LeadSelectionGui.isReady(it.uuid) }
            if (allReady) break

            delay(1000)
            remaining--
        }

        // Collect lead selections
        val leadSelections = match.players.associate { player ->
            player.uuid to (LeadSelectionGui.getSelection(player.uuid) ?: emptyList())
        }

        // Clean up
        cleanupGuis(players)

        // Validate all players have lead selections
        if (leadSelections.values.any { it.isEmpty() }) return null

        // Validate all lead selections exist before reordering
        val missingLeads = match.players.any { player -> leadSelections[player.uuid] == null }
        if (missingLeads) {
            CobbleRankedMod.logger.warn("[LeadSelectionHandler] Missing lead selection for player in match ${match.id}")
            return null
        }

        // Reorder teams with leads first
        val reorderedTeams = teams.mapValues { (uuid, team) ->
            val leads = leadSelections[uuid]!!
            val leadUuids = leads.map { it.uuid }.toSet()
            // Leads first, then remaining Pokemon in original order
            leads + team.filter { it.uuid !in leadUuids }
        }

        return reorderedTeams
    }

    private fun cleanupGuis(players: List<ServerPlayerEntity>) {
        players.forEach { player ->
            activeGuis[player.uuid]?.cleanup()
            activeGuis.remove(player.uuid)
            LeadSelectionGui.clearState(player.uuid)
        }
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)

    fun stopLeadSelectionMusic(player: ServerPlayerEntity) {
        if (!musicConfig.enabled) return
        MusicService.stop(player)
    }
}
