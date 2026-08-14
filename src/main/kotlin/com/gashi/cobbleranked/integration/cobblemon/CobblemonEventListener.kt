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
import com.gashi.cobbleranked.feature.battle.ForfeitTracker
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import kotlinx.coroutines.launch
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID

object CobblemonEventListener {
    private var victorySubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<BattleVictoryEvent>? = null
    private var fledSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<BattleFledEvent>? = null
    private var lootDropSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<com.cobblemon.mod.common.api.events.drops.LootDroppedEvent>? = null
    private var healingSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<PokemonHealedEvent>? = null
    private var battleStartedSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<BattleStartedEvent.Post>? = null
    private var tradePreSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<com.cobblemon.mod.common.api.events.pokemon.TradeEvent.Pre>? = null
    private var faintedSubscription: com.cobblemon.mod.common.api.reactive.ObservableSubscription<com.cobblemon.mod.common.api.events.battles.BattleFaintedEvent>? = null

    fun register() {
        registerBattleEvents()
        registerLootDropPrevention()
        registerHealingPrevention()
        registerTradeRestriction()
        registerTiePrevention()
    }

    fun unregister() {
        victorySubscription?.unsubscribe()
        fledSubscription?.unsubscribe()
        lootDropSubscription?.unsubscribe()
        healingSubscription?.unsubscribe()
        battleStartedSubscription?.unsubscribe()
        tradePreSubscription?.unsubscribe()
        faintedSubscription?.unsubscribe()
        victorySubscription = null
        fledSubscription = null
        lootDropSubscription = null
        healingSubscription = null
        battleStartedSubscription = null
        tradePreSubscription = null
        faintedSubscription = null
    }

    private fun registerBattleEvents() {
        victorySubscription = CobblemonEvents.BATTLE_VICTORY.subscribe(Priority.NORMAL) { event ->
            try {
                handleBattleVictory(event)
            } catch (e: Throwable) {
                CobbleRankedMod.logger.error("[CobblemonEventListener] Error handling BATTLE_VICTORY for battle ${event.battle.battleId}", e)
            }
        }

        fledSubscription = CobblemonEvents.BATTLE_FLED.subscribe(Priority.NORMAL) { event ->
            try {
                handleBattleFled(event)
            } catch (e: Throwable) {
                CobbleRankedMod.logger.error("[CobblemonEventListener] Error handling BATTLE_FLED for battle ${event.battle.battleId}", e)
            }
        }
    }

    private fun registerLootDropPrevention() {
        lootDropSubscription = CobblemonEvents.LOOT_DROPPED.subscribe(Priority.NORMAL) { event ->
            if (event.entity is PokemonEntity) {
                val pokemonEntity = event.entity as PokemonEntity
                val world = pokemonEntity.world ?: return@subscribe

                val nearbyPlayers = world.getEntitiesByClass(
                    PlayerEntity::class.java,
                    pokemonEntity.boundingBox.expand(16.0)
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
            if (event.source == com.cobblemon.mod.common.api.item.HealingSource.Force) {
                return@subscribe
            }

            val pokemon = event.pokemon
            val owner = pokemon.getOwnerPlayer() ?: return@subscribe

            if (isInRankedMatch(owner.uuid)) {
                event.cancel()
            }
        }
    }

    private fun registerTradeRestriction() {
        tradePreSubscription = CobblemonEvents.TRADE_EVENT_PRE.subscribe(Priority.HIGH) { event ->
            val uuid1 = event.tradeParticipant1.uuid
            val uuid2 = event.tradeParticipant2.uuid
            if (RestrictionService.isRestricted(uuid1) || RestrictionService.isRestricted(uuid2)) {
                event.cancel()
            }
        }
    }

    private fun registerTiePrevention() {
        faintedSubscription = CobblemonEvents.BATTLE_FAINTED.subscribe(Priority.LOWEST) { event ->
            val battle = event.battle
            val match = ServiceLocator.battleStateManager.getMatchByBattleId(battle.battleId) ?: return@subscribe
            if (match.state !is MatchState.InProgress) return@subscribe

            val allFainted = battle.actors.all { actor ->
                actor.pokemonList.all { it.effectedPokemon.isFainted() }
            }
            if (allFainted) {
                ServiceLocator.modScope.launch {
                    kotlinx.coroutines.delay(3000)
                    val current = ServiceLocator.battleStateManager.getMatchByBattleId(battle.battleId)
                        ?: return@launch
                    if (current.state !is MatchState.InProgress) return@launch
                    CobbleRankedMod.logger.info("[TiePrevention] All Pokémon fainted and no BATTLE_VICTORY after grace period (|tie| not parsed by Cobblemon) — force-ending as draw.")
                    ServiceLocator.battleCoordinator.endMatch(current.id, MatchResult(
                        winnerUuids = emptyList(),
                        loserUuids = emptyList(),
                        reason = EndReason.BATTLE_END,
                        faintedCounts = mapOf(),
                        hpRemaining = mapOf(),
                        battleLog = battle.battleLog.toList(),
                        turnCount = battle.turn
                    ))
                }
            }
        }
    }

    private fun handleBattleVictory(event: BattleVictoryEvent) {
        val battle = event.battle
        val winners = event.winners.flatMap { it.getPlayerUUIDs() }
        val losers = event.losers.flatMap { it.getPlayerUUIDs() }

        if (winners.isEmpty() || losers.isEmpty()) {
            CobbleRankedMod.logger.warn("[CobblemonEventListener] Battle victory event with empty winners or losers lists. Battle ID: ${battle.battleId}")
            return
        }

        val match = ServiceLocator.battleStateManager.getMatchByBattleId(battle.battleId) ?: return

        if (match.state !is MatchState.InProgress) return

        val winnersFainted = event.winners.flatMap { it.pokemonList }.count { it.health <= 0 }
        val losersFainted = event.losers.flatMap { it.pokemonList }.count { it.health <= 0 }
        val faintedCounts = mutableMapOf<UUID, Int>()
        winners.forEach { faintedCounts[it] = losersFainted }
        losers.forEach { faintedCounts[it] = winnersFainted }

        val hpRemaining = mutableMapOf<UUID, Int>()
        for (actor in battle.actors) {
            val uuid = actor.getPlayerUUIDs().firstOrNull() ?: continue
            hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
        }

        val isForfeit = ForfeitTracker.consume(battle.battleId) != null
        val result = MatchResult(
            winnerUuids = winners,
            loserUuids = losers,
            reason = if (isForfeit) EndReason.FORFEIT else EndReason.BATTLE_END,
            faintedCounts = faintedCounts,
            hpRemaining = hpRemaining,
            battleLog = battle.battleLog.toList(),
            turnCount = battle.turn
        )

        val battlePokemons = battle.actors.flatMap { it.pokemonList }
        if (battlePokemons.isNotEmpty()) {
            ServiceLocator.battleCoordinator.recordBattlePokemons(battle.battleId, battlePokemons)
        }

        ServiceLocator.battleCoordinator.endMatch(match.id, result)
    }

    private fun handleBattleFled(event: BattleFledEvent) {
        val battle = event.battle
        val fledPlayer = event.player

        val match = ServiceLocator.battleStateManager.getMatchByBattleId(battle.battleId) ?: return

        if (match.state !is MatchState.InProgress) return

        val allPlayers = match.players.map { it.uuid }
        val fledUuid = fledPlayer.uuid
        val winnerUuids = allPlayers.filter { it != fledUuid }

        if (winnerUuids.isEmpty()) {
            CobbleRankedMod.logger.error("[CobblemonEventListener] Battle fled event resulted in empty winnerUuids. Match ID: ${match.id}, Fled player: $fledUuid")
            return
        }

        // Flee penalty is applied once by EndHandler via reason=FORFEIT (applying it here too would double it).

        val hpRemaining = mutableMapOf<UUID, Int>()
        val ownFainted = mutableMapOf<UUID, Int>()
        for (actor in battle.actors) {
            val uuid = actor.getPlayerUUIDs().firstOrNull() ?: continue
            hpRemaining[uuid] = actor.pokemonList.sumOf { it.health }
            ownFainted[uuid] = actor.pokemonList.count { it.health <= 0 }
        }
        val totalFainted = ownFainted.values.sum()
        val faintedCounts = ownFainted.mapValues { totalFainted - it.value }

        val result = MatchResult(
            winnerUuids = winnerUuids,
            loserUuids = listOf(fledUuid),
            reason = EndReason.FORFEIT,
            faintedCounts = faintedCounts,
            hpRemaining = hpRemaining,
            battleLog = battle.battleLog.toList(),
            turnCount = battle.turn
        )

        ServiceLocator.battleCoordinator.endMatch(match.id, result)
    }

    fun closePcIfRestricted(player: ServerPlayerEntity) {
        if (RestrictionService.shouldBlockPcAccess(player.uuid)) {
            if (PCLinkManager.getLink(player.uuid) != null) {
                PCLinkManager.removeLink(player.uuid)
            }
        }
    }

    private fun isInRankedMatch(uuid: UUID): Boolean {
        return ServiceLocator.battleStateManager.getAllMatches()
            .any { match ->
                match.players.any { it.uuid == uuid } &&
                    match.state is MatchState.InProgress
            }
    }
}
