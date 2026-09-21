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

    fun register(battleId: UUID, cloneUuids: Collection<UUID>) {
        if (cloneUuids.isEmpty()) return
        byBattle.computeIfAbsent(battleId) { ConcurrentHashMap.newKeySet() }.addAll(cloneUuids)
        allClones.addAll(cloneUuids)
    }

    /** Hot path — O(1), no allocation. */
    fun isClone(pokemonUuid: UUID): Boolean = allClones.contains(pokemonUuid)

    /** Clear a battle's clones once its entities have been fully removed from the world. */
    fun clearBattle(battleId: UUID) {
        byBattle.remove(battleId)?.forEach { allClones.remove(it) }
    }

    fun clear() {
        byBattle.clear()
        allClones.clear()
    }
}
