package com.gashi.cobbleranked.integration.cobblemon

import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.battles.BattleRegistry
import org.slf4j.LoggerFactory
import java.lang.reflect.Field
import java.util.UUID

/**
 * Takes ranked players out of any battle they are still spectating.
 *
 * Cobblemon only removes a spectator when the client sends RemoveSpectatorPacket (closing the
 * spectate screen). A player who is watching a friend's battle when his ranked starts gets his own
 * BattleInitializePacket, but stays in the other battle's `spectators` set: that battle keeps
 * sending him its updates and finally its BattleEndPacket, which closes his own battle screen. He
 * can no longer choose, the turn timer plays for him and he loses ELO (AndresJoestar46, Kalos
 * 16-11-2026). Must run on the main thread, right before the ranked battle is created.
 */
object SpectatorCleanup {

    private val logger = LoggerFactory.getLogger("CobbleRanked-Spectate")

    // BattleRegistry has no public "all battles" accessor in 1.8.x; the private map is read once.
    private val battleMapField: Field? = try {
        BattleRegistry::class.java.getDeclaredField("battleMap").apply { isAccessible = true }
    } catch (e: Exception) {
        logger.warn("[Spectate] BattleRegistry.battleMap not found (${e.javaClass.simpleName}); spectator cleanup disabled")
        null
    }

    private fun allBattles(): Collection<PokemonBattle> {
        val field = battleMapField ?: return emptyList()
        return try {
            @Suppress("UNCHECKED_CAST")
            (field.get(null) as? Map<UUID, PokemonBattle>)?.values?.toList() ?: emptyList()
        } catch (e: Exception) {
            logger.warn("[Spectate] Could not read BattleRegistry.battleMap: ${e.message}")
            emptyList()
        }
    }

    /** Removes [players] from every battle's spectator set. Returns how many entries were removed. */
    fun removeFromAllSpectating(players: Collection<UUID>, names: Map<UUID, String> = emptyMap()): Int {
        val removed = removeSpectators(allBattles().map { it.battleId to it.spectators }, players)
        removed.forEach { (player, battleId) ->
            logger.info("[Spectate] ${names[player] ?: player} was still spectating battle $battleId; removed before the ranked battle")
        }
        return removed.size
    }
}

/**
 * Pure core, unit-tested: (battleId, spectators) pairs → list of (player, battleId) removed.
 * Top-level (not inside the object) so tests never load BattleRegistry.
 */
internal fun removeSpectators(
    battles: Iterable<Pair<UUID, MutableSet<UUID>>>,
    players: Collection<UUID>
): List<Pair<UUID, UUID>> {
    val removed = mutableListOf<Pair<UUID, UUID>>()
    for ((battleId, spectators) in battles) {
        for (player in players) {
            if (spectators.remove(player)) removed += player to battleId
        }
    }
    return removed
}
