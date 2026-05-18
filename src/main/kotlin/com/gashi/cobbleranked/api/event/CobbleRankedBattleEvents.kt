package com.gashi.cobbleranked.api.event

import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.api.battles.model.actor.BattleActor
import com.cobblemon.mod.common.battles.pokemon.BattlePokemon
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Battle-specific events that are fired from Mixins into Cobblemon's battle instructions.
 * These events allow other systems to react to specific battle moments.
 */
object CobbleRankedBattleEvents {
    @JvmStatic
    val INSTANCE = CobbleRankedBattleEvents

    val MOVE_USED = BattleEvent<MoveUsedEvent>()
    val SUPER_EFFECTIVE = BattleEvent<SuperEffectiveEvent>()
    val CRITICAL_HIT = BattleEvent<CriticalHitEvent>()
    val POKEMON_SWITCH = BattleEvent<PokemonSwitchEvent>()
    val POKEMON_HIT = BattleEvent<PokemonHitEvent>()
    val BATTLE_VICTORY = BattleEvent<BattleVictoryEvent>()
    val NOT_VERY_EFFECTIVE = BattleEvent<NotVeryEffectiveEvent>()
}

class BattleEvent<T> {
    private val subscribers = CopyOnWriteArrayList<(T) -> Unit>()

    fun subscribe(callback: (T) -> Unit) {
        subscribers.add(callback)
    }

    fun unsubscribe(callback: (T) -> Unit) {
        subscribers.remove(callback)
    }

    fun fire(event: T) {
        subscribers.forEach { it(event) }
    }
}

data class MoveUsedEvent(
    val battle: PokemonBattle,
    val pokemon: BattlePokemon?,
    val moveName: String?
)

data class SuperEffectiveEvent(
    val battle: PokemonBattle,
    val target: BattlePokemon?
)

data class CriticalHitEvent(
    val battle: PokemonBattle,
    val target: BattlePokemon?
)

data class PokemonSwitchEvent(
    val battle: PokemonBattle,
    val pokemon: BattlePokemon?,
    val isRecall: Boolean
)

data class PokemonHitEvent(
    val battle: PokemonBattle,
    val target: BattlePokemon?
)

data class BattleVictoryEvent(
    val battle: PokemonBattle,
    val winners: List<BattleActor>,
    val losers: List<BattleActor>
)

data class NotVeryEffectiveEvent(
    val battle: PokemonBattle,
    val target: BattlePokemon?
)
