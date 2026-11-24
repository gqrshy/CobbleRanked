package com.gashi.cobbleranked.integration.cobblemon

import com.cobblemon.mod.common.api.Priority
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.api.events.battles.BattleFledEvent
import com.cobblemon.mod.common.api.events.battles.BattleStartedEvent
import com.cobblemon.mod.common.api.events.battles.BattleVictoryEvent
import com.cobblemon.mod.common.api.events.pokemon.healing.PokemonHealedEvent
import com.cobblemon.mod.common.api.storage.pc.link.PCLinkManager
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.match.EndReason
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

/**
 * Handles Cobblemon events for ranked matches.
 */
object CobblemonEventListener {
    private var victorySubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<BattleVictoryEvent>? = null
    private var fledSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<BattleFledEvent>? = null
    private var lootDropSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<com.cobblemon.mod.common.api.events.drops.LootDroppedEvent>? = null
    private var healingSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<PokemonHealedEvent>? = null
    private var battleStartedSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<BattleStartedEvent.Post>? = null
    private var tradePreSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<com.cobblemon.mod.common.api.events.pokemon.TradeEvent.Pre>? = null

    fun register() {
        registerBattleEvents()
        registerLootDropPrevention()
        registerHealingPrevention()
        registerTradeRestriction()
    }

    fun unregister() {
        victorySubscription?.unsubscribe()
        fledSubscription?.unsubscribe()
        lootDropSubscription?.unsubscribe()
        healingSubscription?.unsubscribe()
        battleStartedSubscription?.unsubscribe()
        tradePreSubscription?.unsubscribe()
        victorySubscription = null
        fledSubscription = null
        lootDropSubscription = null
        healingSubscription = null
        battleStartedSubscription = null
        tradePreSubscription = null
    }

    private fun registerBattleEvents() {
        battleStartedSubscription = CobblemonEvents.BATTLE_STARTED_POST.subscribe(Priority.NORMAL) { event ->
            // Battle started event - currently unused but subscribed for future features
        }

        victorySubscription = CobblemonEvents.BATTLE_VICTORY.subscribe(Priority.NORMAL) { event ->
            handleBattleVictory(event)
        }

        fledSubscription = CobblemonEvents.BATTLE_FLED.subscribe(Priority.NORMAL) { event ->
            handleBattleFled(event)
        }
    }

    private fun registerLootDropPrevention() {
        lootDropSubscription = CobblemonEvents.LOOT_DROPPED.subscribe(Priority.NORMAL) { event ->
            if (event.entity is PokemonEntity) {
                val pokemonEntity = event.entity as PokemonEntity
                val world = pokemonEntity.world ?: return@subscribe

                // Check if any nearby player is in a ranked match
                val nearbyPlayers = world.getEntitiesByClass(
                    PlayerEntity::class.java,
                    pokemonEntity.boundingBox.expand(10.0)
                ) { it.isAlive && !it.isSpectator }

                for (player in nearbyPlayers) {
                    if (player is ServerPlayerEntity && isInRankedMatch(player.uuid)) {
                        event.cancel()
                        return@subscribe
                    }
                }
            }
        }
    }

    private fun registerHealingPrevention() {
        healingSubscription = CobblemonEvents.POKEMON_HEALED.subscribe(Priority.HIGH) { event ->
            // Allow forced healing (abilities, natural cure, etc.)
            if (event.source == com.cobblemon.mod.common.api.item.HealingSource.Force) {
                return@subscribe
            }

            val pokemon = event.pokemon
            val owner = pokemon.getOwnerPlayer() ?: return@subscribe

            // Block healing items during ranked battles
            if (isInRankedMatch(owner.uuid)) {
                event.cancel()
            }
        }
    }

    /**
     * Block Cobblemon trades for restricted players (queue/arena).
     * Prevents smuggling banned Pokemon or items while in ranked activities.
     */
    private fun registerTradeRestriction() {
        tradePreSubscription = CobblemonEvents.TRADE_EVENT_PRE.subscribe(Priority.HIGH) { event ->
            val uuid1 = event.tradeParticipant1.uuid
            val uuid2 = event.tradeParticipant2.uuid
            if (RestrictionService.isRestricted(uuid1) || RestrictionService.isRestricted(uuid2)) {
                event.cancel()
            }
        }
    }

    private fun handleBattleVictory(event: BattleVictoryEvent) {
        val battle = event.battle

        // Only ranked matches matter. Wild / PvE / non-ranked battles fire BattleVictoryEvent
        // constantly with an empty player list on the non-player side — that is NORMAL, not an
        // anomaly. Resolve the ranked match FIRST and return silently when this battle is not a
        // tracked ranked match, so wild battles no longer spam the log every few seconds.
        val matchId = findMatchIdByBattle(battle.battleId) ?: return
        val match = ServiceLocator.battleStateManager.getMatch(matchId) ?: return

        if (match.state !is MatchState.InProgress) return

        val winners = event.winners.flatMap { it.getPlayerUUIDs() }
        val losers = event.losers.flatMap { it.getPlayerUUIDs() }

        // Now empty lists ARE a genuine anomaly: a tracked ranked match missing a player side.
        if (winners.isEmpty() || losers.isEmpty()) {
            CobbleRankedMod.logger.warn("[CobblemonEventListener] Ranked match $matchId ended with empty winners/losers lists. Battle ID: ${battle.battleId}")
            return
        }

        // Capture fainted counts and remaining HP from battle actors before battle cleanup
        // Each player's fainted count = how many of their own Pokemon fainted
        val winnersFainted = event.winners.flatMap { it.pokemonList }.count { it.health <= 0 }
        val losersFainted = event.losers.flatMap { it.pokemonList }.count { it.health <= 0 }
        val faintedCounts = mutableMapOf<UUID, Int>()
        winners.forEach { faintedCounts[it] = losersFainted }
        losers.forEach { faintedCounts[it] = winnersFainted }

        // Capture actual remaining HP from battle (clones), not original party Pokemon
        val hpRemaining = mutableMapOf<UUID, Int>()
        for (actor in battle.actors) {
            val uuid = actor.getPlayerUUIDs().firstOrNull() ?: continue
            hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
        }

        // 2.4.7 · ONE copy of the protocol on the server thread, owned by this close: telemetry reuses it as is;
        // MATCH_ENDED subscribers get their own mutable copy, made off the server thread (BattleCoordinator).
        // 2.4.12 · Capture off: the 2.3.35 copy, published as is (no private copy, no second copy, no reflection).
        val capturing = com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.isCapturing()
        val owned = if (capturing) com.gashi.cobbleranked.feature.telemetry.MatchCapture.ownLog(battle.battleLog) else battle.battleLog.toList()
        val result = MatchResult(
            winnerUuids = winners,
            loserUuids = losers,
            reason = EndReason.BATTLE_END,
            faintedCounts = faintedCounts,
            hpRemaining = hpRemaining,
            battleLog = owned,
            turnCount = battle.turn
        )

        // 2.4.0 · telemetry: the battle is already out of BattleRegistry here; endMatch reads it through this
        // reader (server thread) only once its idempotency guard admitted the close (2.4.3).
        // 2.4.11 · A forfeit from Cobblemon's battle UI also arrives here: telemetry stores it as FORFEIT.
        if (!capturing) { ServiceLocator.battleCoordinator.closeMatch(matchId, result); return }
        val nativeReason = com.gashi.cobbleranked.feature.telemetry.MatchCapture.nativeEndReason(battle)
        ServiceLocator.battleCoordinator.closeMatch(matchId, result, telemetryReason = nativeReason) {
            com.gashi.cobbleranked.feature.telemetry.MatchCapture.factsOf(battle, owned)
        }
    }

    private fun handleBattleFled(event: BattleFledEvent) {
        val battle = event.battle
        val fledPlayer = event.player

        val matchId = findMatchIdByBattle(battle.battleId) ?: return
        val match = ServiceLocator.battleStateManager.getMatch(matchId) ?: return

        if (match.state !is MatchState.InProgress) return

        val allPlayers = match.players.map { it.uuid }
        val fledUuid = fledPlayer.uuid
        val winnerUuids = allPlayers.filter { it != fledUuid }

        // Guard against empty winnerUuids (should not happen in valid 1v1+ battles)
        if (winnerUuids.isEmpty()) {
            CobbleRankedMod.logger.error("[CobblemonEventListener] Battle fled event resulted in empty winnerUuids. Match ID: $matchId, Fled player: $fledUuid")
            return
        }

        // Apply flee penalty asynchronously to avoid blocking the event handler thread
        val fleePenaltyConfig = ServiceLocator.config.battle.competitive.fleePenalty
        if (fleePenaltyConfig.enabled) {
            val format = match.format
            ServiceLocator.modScope.launch(Dispatchers.IO) {
                val seasonName = ServiceLocator.getCurrentSeasonName()
                val currentFleeCount = ServiceLocator.formatStatsRepository.find(fledUuid, format, seasonName)?.fleeCount ?: 0
                val newFleeCount = currentFleeCount + 1
                val penaltyMinutes = fleePenaltyConfig.getPenaltyMinutes(newFleeCount)
                if (penaltyMinutes > 0) {
                    ServiceLocator.queueManager.addFleePenalty(fledUuid, penaltyMinutes * 60L)
                }
            }
        }

        // Capture remaining HP and fainted counts from battle actors
        val hpRemaining = mutableMapOf<UUID, Int>()
        val faintedCounts = mutableMapOf<UUID, Int>()
        for (actor in battle.actors) {
            val uuid = actor.getPlayerUUIDs().firstOrNull() ?: continue
            hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
            faintedCounts[uuid] = actor.pokemonList.count { it.health <= 0 }
        }

        // 2.4.12 · Capture off: the 2.3.35 copy, published as is.
        val capturing = com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.isCapturing()
        val owned = if (capturing) com.gashi.cobbleranked.feature.telemetry.MatchCapture.ownLog(battle.battleLog) else battle.battleLog.toList()
        val result = MatchResult(
            winnerUuids = winnerUuids,
            loserUuids = listOf(fledUuid),
            reason = EndReason.FORFEIT,
            faintedCounts = faintedCounts,
            hpRemaining = hpRemaining,
            battleLog = owned,
            turnCount = battle.turn
        )

        // 2.4.0 · telemetry: read through endMatch once the close is admitted (2.4.3), as for a victory.
        if (!capturing) { ServiceLocator.battleCoordinator.closeMatch(matchId, result); return }
        ServiceLocator.battleCoordinator.closeMatch(matchId, result) {
            com.gashi.cobbleranked.feature.telemetry.MatchCapture.factsOf(battle, owned)
        }
    }

    /**
     * Check and close PC access for restricted players.
     * Called periodically to enforce PC blocking.
     */
    fun closePcIfRestricted(player: ServerPlayerEntity) {
        if (RestrictionService.shouldBlockPcAccess(player.uuid)) {
            if (PCLinkManager.getLink(player.uuid) != null) {
                PCLinkManager.removeLink(player.uuid)
            }
        }
    }

    private fun findMatchIdByBattle(battleId: UUID): UUID? {
        return ServiceLocator.battleStateManager.getAllMatches()
            .firstOrNull { match ->
                val state = match.state
                state is MatchState.InProgress && state.battleId == battleId
            }?.id
    }

    private fun isInRankedMatch(uuid: UUID): Boolean {
        return ServiceLocator.battleStateManager.getAllMatches()
            .any { match ->
                match.players.any { it.uuid == uuid } &&
                    match.state is MatchState.InProgress
            }
    }
}
