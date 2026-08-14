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
    private val musicConfig get() = ServiceLocator.config.sounds.music

    private val activeGuis = ConcurrentHashMap<UUID, LeadSelectionGui>()

    // Failing player (timeout/disconnect) keyed by matchId.
    private val failingPlayers = ConcurrentHashMap<UUID, UUID>()

    fun getLastFailingPlayer(matchId: UUID): UUID? = failingPlayers.remove(matchId)

    suspend fun handle(match: Match, teams: Map<UUID, List<Pokemon>>, teamSelectionSkipped: Boolean = false): Map<UUID, List<Pokemon>>? {
        failingPlayers.remove(match.id)
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size != match.players.size) {
            match.players.firstOrNull { getPlayer(it.uuid) == null }?.uuid?.let { failingPlayers[match.id] = it }
            return null
        }

        val selectionTimeoutSeconds = config.timers.leadSelectionSeconds

        match.players.forEach { LeadSelectionGui.clearState(it.uuid) }

        val player1 = players[0]
        val player2 = players[1]

        val team1 = teams[player1.uuid] ?: return null
        val team2 = teams[player2.uuid] ?: return null

        // Only when TeamSelection was skipped do we play the selection music here (otherwise TeamSelectionHandler already did).
        if (teamSelectionSkipped) {
            players.forEach { playTeamSelectionMusic(it) }
        }

        // Skip the lead-selection GUI for random battles when configured; team[0] becomes the lead.
        if (match.format.isRandomBattle && config.randomBattle.skipLeadSelection) {
            return teams
        }

        ServiceLocator.server?.execute {
            val gui1 = LeadSelectionGui(player1, player2.uuid, team1, match.format)
            val gui2 = LeadSelectionGui(player2, player1.uuid, team2, match.format)
            activeGuis[player1.uuid] = gui1
            activeGuis[player2.uuid] = gui2
            gui1.open()
            gui2.open()
        }

        val bufferSeconds = 3
        var remaining = selectionTimeoutSeconds + bufferSeconds
        while (remaining > 0) {
            val disconnected = players.firstOrNull { getPlayer(it.uuid) == null }
            if (disconnected != null) {
                failingPlayers[match.id] = disconnected.uuid
                cleanupGuis(players)
                return null
            }

            val allReady = match.players.all { LeadSelectionGui.isReady(it.uuid) }
            if (allReady) break

            delay(1000)
            remaining--
        }

        // Capture who didn't ready before cleanup (cleanup sets isReady=true).
        val notReadyPlayer = match.players.firstOrNull { !LeadSelectionGui.isReady(it.uuid) }
        if (notReadyPlayer != null) {
            failingPlayers[match.id] = notReadyPlayer.uuid
        }

        val leadSelections = match.players.associate { player ->
            player.uuid to (LeadSelectionGui.getSelection(player.uuid) ?: emptyList())
        }

        cleanupGuis(players)

        if (leadSelections.values.any { it.isEmpty() }) return null

        val reorderedTeams = teams.mapValues { (uuid, team) ->
            val leads = leadSelections[uuid] ?: return@mapValues team
            val leadUuids = leads.map { it.uuid }.toSet()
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

    private fun playTeamSelectionMusic(player: ServerPlayerEntity) {
        if (!musicConfig.enabled) return
        val entry = musicConfig.teamSelectionMusic.randomOrNull() ?: return
        MusicService.play(player, entry.music, entry.volume, entry.pitch)
    }
}
