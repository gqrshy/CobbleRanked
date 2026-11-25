package com.gashi.cobbleranked.feature.battle

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Registry of the Pokémon UUIDs that are BATTLE CLONES of an active/just-ended ranked match.
 *
 * Why this exists (dupe exploit): our battles run on CLONES of the players' Pokémon
 * (CobblemonBattleAdapter partyAccessor). After a forfeit/battle end the clone ENTITY can linger in
 * the arena for a few seconds (recall animation + our delayed entity cleanup) — and match
 * restrictions are already cleared by then. A player standing next to the arena could interact with
 * the lingering clone of their own Pokémon and TAKE ITS HELD ITEM, while the original in their
 * party still holds the real one → item duplication.
 *
 * Every clone's UUID is registered here for the battle's whole lifetime (start → entity cleanup
 * complete) and [ActionRestrictionListener] blocks ALL interaction with (and attacks on) any
 * PokemonEntity whose UUID is registered — regardless of restriction state, match state or timing.
 */
object BattleCloneRegistry {

    /** battleId → clone Pokémon UUIDs (for scoped clearing). */
    private val byBattle = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    /** Global lookup set — the hot path for the interaction listener. */
    private val allClones = ConcurrentHashMap.newKeySet<UUID>()

    /**
     * 2.4.37 · battleId → the clone objects themselves (identity). A clone keeps its original's UUID, so the UUID
     * alone cannot tell a lingering clone from the original the player sent out after the match.
     */
    private val objectsByBattle = ConcurrentHashMap<UUID, Set<Any>>()

    fun register(battleId: UUID, cloneUuids: Collection<UUID>, clones: Collection<Any> = emptyList()) {
        if (clones.isNotEmpty()) {
            val set = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
            set.addAll(clones)
            objectsByBattle[battleId] = java.util.Collections.synchronizedSet(set)
        }
        if (cloneUuids.isEmpty()) return
        byBattle.computeIfAbsent(battleId) { ConcurrentHashMap.newKeySet() }.addAll(cloneUuids)
        allClones.addAll(cloneUuids)
    }

    /** Hot path — O(1), no allocation. */
    fun isClone(pokemonUuid: UUID): Boolean = allClones.contains(pokemonUuid)

    /** 2.4.37 · Whether [pokemon] is one of the clone objects of [battleId] (never the player's own Pokémon). */
    fun isCloneOf(battleId: UUID, pokemon: Any): Boolean = objectsByBattle[battleId]?.contains(pokemon) == true

    /** Clear a battle's clones once its entities have been fully removed from the world. */
    fun clearBattle(battleId: UUID) {
        byBattle.remove(battleId)?.forEach { allClones.remove(it) }
        objectsByBattle.remove(battleId)
    }

    fun clear() {
        byBattle.clear()
        allClones.clear()
        objectsByBattle.clear()
    }
}
