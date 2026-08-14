package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.match.*
import com.gashi.cobbleranked.core.service.MatchPair
import com.gashi.cobbleranked.feature.arena.ArenaManager
import com.gashi.cobbleranked.feature.arena.PositionService
import com.gashi.cobbleranked.feature.battle.handler.*
import com.gashi.cobbleranked.feature.music.MusicService
import com.gashi.cobbleranked.feature.randombattle.RandomTeamGenerator
import com.gashi.cobbleranked.feature.restriction.RestrictionLevel
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.crossserver.CrossServerManager
import com.gashi.cobbleranked.integration.crossserver.VelocityTransfer
import com.gashi.cobbleranked.presentation.notification.AdminNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.math.Box
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.battles.pokemon.BattlePokemon
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.cobblemon.mod.common.pokemon.Pokemon

class BattleCoordinator(
    private val arenaManager: ArenaManager,
    private val stateManager: BattleStateManager,
    private val prepareHandler: PrepareHandler,
    private val teamSelectionHandler: TeamSelectionHandler,
    private val leadSelectionHandler: LeadSelectionHandler,
    private val startHandler: StartHandler,
    private val endHandler: EndHandler,
    private val scope: CoroutineScope
) {
    private val matchTeams = ConcurrentHashMap<UUID, Map<UUID, List<Pokemon>>>()

    // Guard against double-ending: prevents a race where endMatch and cancelMatch run concurrently.
    private val endingMatches = ConcurrentHashMap.newKeySet<UUID>()

    private val battleEntities = ConcurrentHashMap<UUID, MutableList<PokemonEntity>>()

    fun recordBattlePokemons(battleId: UUID, bps: List<BattlePokemon>) {
        if (bps.isEmpty()) return
        val entities = bps.mapNotNull { it.effectedPokemon.entity }
        if (entities.isNotEmpty()) {
            battleEntities.computeIfAbsent(battleId) { java.util.Collections.synchronizedList(mutableListOf()) }.addAll(entities)
        }
        for (bp in bps) {
            try {
                val pokemon = bp.effectedPokemon
                if (!pokemon.heldItem().isEmpty) {
                    pokemon.swapHeldItem(net.minecraft.item.ItemStack.EMPTY, false, false)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun consumeBattleEntities(battleId: UUID): List<PokemonEntity>? {
        return battleEntities.remove(battleId)?.toList()
    }

    // No-arena notifications are throttled to at most once per this interval.
    private val NOTIFICATION_COOLDOWN = 300000L
    private var lastNoArenaNotification = 0L
    fun startMatch(pair: MatchPair): Match? {
        val arena = arenaManager.acquireArena() ?: run {
            val now = System.currentTimeMillis()
            if (now - lastNoArenaNotification > NOTIFICATION_COOLDOWN) {
                AdminNotification.notifyNoArenas()
                lastNoArenaNotification = now
                CobbleRankedMod.logger.warn("[BattleCoordinator] No arenas available for match: ${pair.player1.uuid} vs ${pair.player2.uuid}")
            }
            return null
        }

        val match = Match(
            id = UUID.randomUUID(),
            format = pair.player1.format,
            type = if (pair.player1.isRanked) MatchType.RANKED else MatchType.CASUAL,
            arena = arena,
            players = listOf(
                MatchPlayer(pair.player1.uuid, team = 0, elo = pair.player1.elo),
                MatchPlayer(pair.player2.uuid, team = 1, elo = pair.player2.elo)
            ),
            state = MatchState.Preparing,
            startedAt = Instant.now()
        )

        stateManager.register(match)

        CobbleRankedEvents.MATCH_FOUND.invoker().onMatchFound(match)

        ServiceLocator.recentOpponentTracker.recordBattle(pair.player1.uuid, pair.player2.uuid)

        match.players.forEach { player ->
            RestrictionService.setLevel(player.uuid, RestrictionLevel.ARENA)
        }

        scope.launch {
            try {
                val timeoutMinutes = ServiceLocator.config.battle.competitive.pendingMatchTimeoutMinutes
                val completed = withTimeoutOrNull(timeoutMinutes.toLong() * 60_000L) {
                    runMatchLifecycle(match)
                }
                if (completed == null) {
                    CobbleRankedMod.logger.warn("[BattleCoordinator] Match ${match.id} timed out after $timeoutMinutes minutes (pending match timeout)")
                    cancelMatch(match, "Match timed out")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Exception in match lifecycle: ${e.message}", e)
                cancelMatch(match, "Internal error occurred")
            }
        }

        return match
    }

    // Cross-server entry: skips the ReadyGUI (players already confirmed on the lobby server).
    fun startMatchDirectly(pair: MatchPair): Match? {
        val arena = arenaManager.acquireArena() ?: run {
            val now = System.currentTimeMillis()
            if (now - lastNoArenaNotification > NOTIFICATION_COOLDOWN) {
                AdminNotification.notifyNoArenas()
                lastNoArenaNotification = now
                CobbleRankedMod.logger.warn("[BattleCoordinator] No arenas available for direct match: ${pair.player1.uuid} vs ${pair.player2.uuid}")
            }
            return null
        }

        val crossServerManager = ServiceLocator.crossServerManager
        if (crossServerManager != null && crossServerManager.isBattleServer()) {
            crossServerManager.getRedisManager()?.set(
                "available_arenas",
                arenaManager.getStatistics().available.toString(),
                5
            )
        }

        val match = Match(
            id = UUID.randomUUID(),
            format = pair.player1.format,
            type = if (pair.player1.isRanked) MatchType.RANKED else MatchType.CASUAL,
            arena = arena,
            players = listOf(
                MatchPlayer(pair.player1.uuid, team = 0, elo = pair.player1.elo),
                MatchPlayer(pair.player2.uuid, team = 1, elo = pair.player2.elo)
            ),
            state = MatchState.Preparing,
            startedAt = Instant.now()
        )

        stateManager.register(match)

        CobbleRankedEvents.MATCH_FOUND.invoker().onMatchFound(match)

        ServiceLocator.recentOpponentTracker.recordBattle(pair.player1.uuid, pair.player2.uuid)

        scope.launch {
            try {
                val timeoutMinutes = ServiceLocator.config.battle.competitive.pendingMatchTimeoutMinutes
                val completed = withTimeoutOrNull(timeoutMinutes.toLong() * 60_000L) {
                    runMatchLifecycleDirectly(match)
                }
                if (completed == null) {
                    CobbleRankedMod.logger.warn("[BattleCoordinator] Direct match ${match.id} timed out after $timeoutMinutes minutes (pending match timeout)")
                    cancelMatch(match, "Match timed out")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Exception in direct match lifecycle: ${e.message}", e)
                cancelMatch(match, "Internal error occurred")
            }
        }

        return match
    }

    // Cross-server lifecycle: position saving was already done on the lobby server.
    private suspend fun runMatchLifecycleDirectly(match: Match) {
        val timing = ServiceLocator.config.main.crossServer.timing

        delay(timing.matchFoundDelaySeconds.toLong() * 1000)

        match.players.forEach { matchPlayer ->
            RestrictionService.setLevel(matchPlayer.uuid, RestrictionLevel.ARENA)
        }

        val teleportSuccess = withTimeoutOrNull(timing.playerArrivalTimeoutSeconds.toLong() * 1000) {
            teleportAndCountdown(match)
        } ?: false
        if (!teleportSuccess) {
            cancelMatch(match, "A player disconnected during countdown")
            return
        }

        stateManager.updateState(match.id, MatchState.TeamSelection)
        val teamSelectionSkipped = match.format.isRandomBattle && ServiceLocator.config.battle.randomBattle.enabled
        val teams = resolveTeams(match)
        if (teams == null) {
            cancelMatch(match, "Team selection failed", teamSelectionHandler.getLastFailingPlayer(match.id))
            return
        }

        stateManager.updateState(match.id, MatchState.LeadSelection)
        val leadOrderedTeams = leadSelectionHandler.handle(match, teams, teamSelectionSkipped)
        if (leadOrderedTeams == null) {
            cancelMatch(match, "Lead selection failed", leadSelectionHandler.getLastFailingPlayer(match.id))
            return
        }

        matchTeams[match.id] = leadOrderedTeams

        stateManager.updateState(match.id, MatchState.Starting)

        delay(timing.battleStartDelaySeconds.toLong() * 1000)

        val battleId = startHandler.handle(match, leadOrderedTeams)
        if (battleId == null) {
            cancelMatch(match, "Failed to start battle")
            return
        }
        stateManager.updateState(match.id, MatchState.InProgress(battleId))
    }

    private suspend fun resolveTeams(match: Match): Map<UUID, List<Pokemon>>? {
        val rbConfig = ServiceLocator.config.battle.randomBattle
        return if (match.format.isRandomBattle && rbConfig.enabled) {
            val rng = java.util.Random(match.id.leastSignificantBits xor System.nanoTime())
            val randomRules = ServiceLocator.seasonManager?.currentPreset?.getRandomRules(match.format)
            match.players.associate { p -> p.uuid to RandomTeamGenerator.generateTeam(rbConfig.teamSize, rng, rbConfig.statsMode, rbConfig.optimizeStats, match.format, rbConfig.weighting, randomRules) }
        } else {
            teamSelectionHandler.handle(match)
        }
    }

    private suspend fun runMatchLifecycle(match: Match) {
        val prepared = prepareHandler.handle(match)
        if (!prepared) {
            cancelMatch(match, "A player disconnected during preparation")
            return
        }

        match.players.forEach { matchPlayer ->
            ServiceLocator.server?.playerManager?.getPlayer(matchPlayer.uuid)?.let { serverPlayer ->
                PositionService.save(serverPlayer)
            }
            RestrictionService.setLevel(matchPlayer.uuid, RestrictionLevel.ARENA)
        }

        val teleportSuccess = teleportAndCountdown(match)
        if (!teleportSuccess) {
            cancelMatch(match, "A player disconnected during countdown")
            return
        }

        stateManager.updateState(match.id, MatchState.TeamSelection)
        val teamSelectionSkipped = match.format.isRandomBattle && ServiceLocator.config.battle.randomBattle.enabled
        val teams = resolveTeams(match)
        if (teams == null) {
            cancelMatch(match, "Team selection failed", teamSelectionHandler.getLastFailingPlayer(match.id))
            return
        }

        stateManager.updateState(match.id, MatchState.LeadSelection)
        val leadOrderedTeams = leadSelectionHandler.handle(match, teams, teamSelectionSkipped)
        if (leadOrderedTeams == null) {
            cancelMatch(match, "Lead selection failed", leadSelectionHandler.getLastFailingPlayer(match.id))
            return
        }

        matchTeams[match.id] = leadOrderedTeams

        stateManager.updateState(match.id, MatchState.Starting)
        val battleId = startHandler.handle(match, leadOrderedTeams)
        if (battleId == null) {
            cancelMatch(match, "Failed to start battle")
            return
        }
        stateManager.updateState(match.id, MatchState.InProgress(battleId))
    }

    fun endMatch(matchId: UUID, result: MatchResult) {
        if (!endingMatches.add(matchId)) {
            CobbleRankedMod.logger.debug("endMatch already in progress for match $matchId, skipping duplicate call")
            return
        }

        val match = stateManager.getMatch(matchId)
        if (match == null) {
            endingMatches.remove(matchId)
            return
        }

        val currentState = match.state
        val teams = matchTeams[matchId] ?: emptyMap()
        scope.launch {
            var handlerCompleted = false
            try {
                handlerCompleted = withTimeoutOrNull(30_000L) {
                    endHandler.handle(match, result, teams)
                    true
                } ?: false

                if (!handlerCompleted) {
                    CobbleRankedMod.logger.error("[BattleCoordinator] endHandler.handle() timed out for match ${match.id}")
                }

                stateManager.updateState(matchId, MatchState.Ended(result))

                CobbleRankedEvents.MATCH_ENDED.invoker().onMatchEnded(match, result)

                val crossServerManager = ServiceLocator.crossServerManager
                if (crossServerManager != null && crossServerManager.isBattleServer()) {
                    crossServerManager.getRedisManager()?.set(
                        "available_arenas",
                        arenaManager.getStatistics().available.toString(),
                        5
                    )
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("Exception in endMatch: ${e.message}", e)
            } finally {
                val battleIdToCleanup = when {
                    currentState is MatchState.InProgress -> currentState.battleId
                    else -> {
                        val liveState = stateManager.getMatch(matchId)?.state
                        if (liveState is MatchState.InProgress) liveState.battleId else null
                    }
                }

                stateManager.unregister(matchId)
                if (!handlerCompleted) {
                    CobbleRankedMod.logger.warn("[BattleCoordinator] Forcing player return after incomplete endHandler for match ${match.id}")
                    ServiceLocator.server?.execute {
                        match.players.forEach { player ->
                            getPlayer(player.uuid)?.let { serverPlayer ->
                                PositionService.returnToExitOrOrigin(serverPlayer, match.arena)
                            }
                        }
                    }
                }
                arenaManager.setInUse(match.arena.name, false)
                matchTeams.remove(matchId)
                endingMatches.remove(matchId)

                match.players.forEach { player ->
                    RestrictionService.clear(player.uuid)
                }

                if (battleIdToCleanup != null) {
                    TurnTimerService.cleanupBattle(battleIdToCleanup)
                    BattleTimerService.cleanupBattle(battleIdToCleanup)
                    cleanupBattleEntities(battleIdToCleanup, match)
                    ForfeitTracker.discard(battleIdToCleanup)
                }
            }
        }
    }

    private fun cleanupBattleEntities(battleId: UUID, match: Match) {
        val entitiesToCleanup = mutableListOf<PokemonEntity>()

        try {
            val battle = BattleRegistry.getBattle(battleId)
            if (battle != null) {
                for (actor in battle.actors) {
                    for (bp in actor.pokemonList) {
                        bp.effectedPokemon.entity?.let { entitiesToCleanup.add(it) }
                    }
                }
                CobbleRankedMod.logger.info("[BattleCoordinator] Force-stopping battle $battleId")
                battle.stop()
            } else {
                CobbleRankedMod.logger.debug("[BattleCoordinator] Battle $battleId already ended naturally")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Failed to stop battle: ${e.message}")
        }

        consumeBattleEntities(battleId)?.let { entitiesToCleanup.addAll(it) }

        for (entity in entitiesToCleanup) {
            try {
                val pokemon = entity.pokemon
                if (!pokemon.heldItem().isEmpty) {
                    pokemon.swapHeldItem(net.minecraft.item.ItemStack.EMPTY, false, false)
                }
            } catch (_: Exception) {}
        }

        ServiceLocator.server?.execute {
            cleanupRemainingEntities(match)
        }
    }

    // Sweeps clones the battle left behind. Scoped to the arena rather than to where the players
    // happen to stand (they may already be back at the exit), and clones owned by another live
    // match are skipped — neighbouring arenas can easily fall inside the search box.
    private fun cleanupRemainingEntities(match: Match) {
        try {
            val server = ServiceLocator.server ?: return
            val arena = match.arena
            val world = server.getWorld(RegistryKey.of(RegistryKeys.WORLD, arena.world)) ?: run {
                CobbleRankedMod.logger.error("[BattleCoordinator] Arena world not found for cleanup: ${arena.world}")
                return
            }

            val foreignBattleIds = stateManager.getAllMatches()
                .filter { it.id != match.id }
                .mapNotNull { (it.state as? MatchState.InProgress)?.battleId }
                .toSet()
            val foreignEntityIds = foreignBattleIds
                .flatMap { battleEntities[it]?.toList().orEmpty() }
                .mapTo(HashSet()) { it.id }

            val margin = ServiceLocator.config.arenas.cleanupRadius.toDouble()
            val p1 = arena.player1Pos
            val p2 = arena.player2Pos
            val searchBox = Box(
                minOf(p1.x, p2.x) - margin,
                world.bottomY.toDouble(),
                minOf(p1.z, p2.z) - margin,
                maxOf(p1.x, p2.x) + margin,
                world.topY.toDouble(),
                maxOf(p1.z, p2.z) + margin
            )

            val pokemonEntities = world.getEntitiesByClass(PokemonEntity::class.java, searchBox) { entity ->
                if (!entity.isAlive || entity.isRemoved) return@getEntitiesByClass false
                // isBattleClone() avoids discarding the player's real walking Pokemon.
                if (entity.pokemon?.isBattleClone() != true) return@getEntitiesByClass false
                if (entity.id in foreignEntityIds) return@getEntitiesByClass false
                entity.battleId?.let { it !in foreignBattleIds } ?: true
            }

            for (entity in pokemonEntities) {
                entity.discard()
            }

            if (pokemonEntities.isNotEmpty()) {
                CobbleRankedMod.logger.info("[BattleCoordinator] Cleaned up ${pokemonEntities.size} remaining Pokemon entities in arena ${arena.name}")
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Failed to cleanup remaining Pokemon entities: ${e.message}")
        }
    }

    private suspend fun cancelMatch(match: Match, reason: String, fleeingPlayerUuid: UUID? = null) {
        if (!endingMatches.add(match.id)) {
            CobbleRankedMod.logger.debug("cancelMatch: match ${match.id} is already ending, skipping")
            return
        }

        try {
        if (match.type == MatchType.RANKED && fleeingPlayerUuid != null) {
            val fleePenaltyConfig = ServiceLocator.config.battle.competitive.fleePenalty
            if (fleePenaltyConfig.enabled) {
                val seasonName = ServiceLocator.getCurrentSeasonName()
                val stats = ServiceLocator.formatStatsRepository.find(fleeingPlayerUuid, match.format, seasonName)
                val newFleeCount = (stats?.fleeCount ?: 0) + 1
                val penaltyMinutes = fleePenaltyConfig.getPenaltyMinutes(newFleeCount)
                if (penaltyMinutes > 0) {
                    ServiceLocator.queueManager.addFleePenalty(fleeingPlayerUuid, penaltyMinutes * 60L)
                }
                CobbleRankedMod.logger.info("[cancelMatch] Applied flee penalty to $fleeingPlayerUuid: ${penaltyMinutes}min (fleeCount=$newFleeCount, reason=$reason)")

                val innocentPlayer = match.players.firstOrNull { it.uuid != fleeingPlayerUuid }
                if (innocentPlayer != null) {
                    ServiceLocator.server?.execute {
                        ServiceLocator.server?.playerManager?.getPlayer(innocentPlayer.uuid)?.let { p ->
                            p.sendMessage(LangService.getText("match_avoidance_notice"))
                        }
                    }
                }
            }
        }

            val cancelMessage = LangService.getText("match_cancelled_message", "{reason}" to reason)
            val crossServer = ServiceLocator.crossServerManager

            // Cross-server battle server: transfer players back to their original server.
            if (crossServer?.isEnabled == true && crossServer.isBattleServer()) {
                match.players.forEach { player ->
                    ServiceLocator.server?.playerManager?.getPlayer(player.uuid)?.let { serverPlayer ->
                        serverPlayer.sendMessage(cancelMessage)
                        MusicService.stopAll(serverPlayer)
                        val originServer = crossServer.getPlayerOriginServer(player.uuid).orEmpty()
                        if (crossServer.shouldReturnToLobby(originServer)) {
                            CobbleRankedMod.logger.info("[cancelMatch] Sending ${serverPlayer.name.string} back to lobby: $originServer")
                            RestrictionService.clear(player.uuid)
                            PositionService.clear(player.uuid)
                            val target = originServer
                            ServiceLocator.server?.execute {
                                if (!serverPlayer.isRemoved) {
                                    VelocityTransfer.transferPlayer(serverPlayer, target)
                                }
                            }
                        } else {
                            CobbleRankedMod.logger.info("[cancelMatch] Restoring ${serverPlayer.name.string} to pre-match position on battle server")
                            if (!PositionService.restore(serverPlayer)) {
                                CobbleRankedMod.logger.warn("[cancelMatch] Failed to restore position for ${serverPlayer.name.string}, but clearing restrictions to prevent soft-lock")
                            }
                            RestrictionService.clear(player.uuid)
                            PositionService.clear(player.uuid)
                        }
                    }
                }
                match.players.forEach { player ->
                    crossServer.getRedisManager()?.del("match_ready:${player.uuid}")
                }
            } else {
                match.players.forEach { player ->
                    ServiceLocator.server?.playerManager?.getPlayer(player.uuid)?.let { serverPlayer ->
                        serverPlayer.sendMessage(cancelMessage)
                        MusicService.stopAll(serverPlayer)
                        PositionService.returnToExitOrOrigin(serverPlayer, match.arena)
                    }
                    RestrictionService.clear(player.uuid)
                }
            }

            if (crossServer?.isEnabled == true && !crossServer.isBattleServer()) {
                match.players.forEach { player ->
                    crossServer.getRedisManager()?.del("match_ready:${player.uuid}")
                }
            }

            stateManager.updateState(match.id, MatchState.Cancelled)
            stateManager.unregister(match.id)

            if (crossServer?.isBattleServer() == true) {
                crossServer.getRedisManager()?.set("available_arenas", arenaManager.getStatistics().available.toString(), 5)
            }

            matchTeams.remove(match.id)
        } finally {
            arenaManager.setInUse(match.arena.name, false)
            endingMatches.remove(match.id)
        }
    }

    fun getMatch(matchId: UUID): Match? = stateManager.getMatch(matchId)

    fun getMatchByPlayer(playerUuid: UUID): Match? = stateManager.getMatchByPlayer(playerUuid)

    fun isInMatch(playerUuid: UUID): Boolean = stateManager.isInMatch(playerUuid)

    private suspend fun teleportAndCountdown(match: Match): Boolean {
        val players = match.players.mapNotNull { getPlayer(it.uuid) }
        if (players.size != match.players.size) return false

        val config = ServiceLocator.config.battle

        val arenaWorldKey = RegistryKey.of(RegistryKeys.WORLD, match.arena.world)
        val arenaWorld = ServiceLocator.server?.getWorld(arenaWorldKey)
        if (arenaWorld == null) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Arena world not found: ${match.arena.world}")
            return false
        }

        ServiceLocator.server?.execute {
            players.forEachIndexed { index, player ->
                val pos = if (index % 2 == 0) match.arena.player1Pos else match.arena.player2Pos
                player.teleport(
                    arenaWorld,
                    pos.x, pos.y, pos.z, setOf(), pos.yaw, pos.pitch
                )
            }
        }

        delay(500)
        val teleportSuccess = players.all { player ->
            val currentPlayer = getPlayer(player.uuid)
            currentPlayer != null && currentPlayer.world.registryKey == arenaWorldKey
        }
        if (!teleportSuccess) {
            CobbleRankedMod.logger.error("[BattleCoordinator] Failed to teleport all players to arena world: ${match.arena.world}")
            return false
        }

        val countdownSeconds = config.timers.countdownSeconds
        for (i in countdownSeconds downTo 1) {
            val currentPlayers = match.players.mapNotNull { getPlayer(it.uuid) }
            if (currentPlayers.size != match.players.size) return false

            val pitch = 1.0f + (0.2f * (countdownSeconds - i + 1))

            ServiceLocator.server?.execute {
                val titlePacket = TitleS2CPacket(
                    LangService.getText("match_countdown", "{match_countdown_seconds}" to i.toString())
                )
                val subtitlePacket = SubtitleS2CPacket(
                    LangService.getText("match_countdown_subtitle")
                )
                currentPlayers.forEach { player ->
                    if (!player.isRemoved) {
                        player.networkHandler.sendPacket(titlePacket)
                        player.networkHandler.sendPacket(subtitlePacket)
                    }
                }

                currentPlayers.forEach { player ->
                    com.gashi.cobbleranked.presentation.util.SoundUtil.playSound(
                        player,
                        ServiceLocator.config.sounds.queue.readyCountdown.copy(pitch = pitch)
                    )
                }
            }

            delay(1000)
        }

        return true
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)
}
