package com.gashi.cobbleranked.feature.cosmetics

import com.cobblemon.mod.common.api.Priority
import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.battles.pokemon.BattlePokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticTrigger
import net.minecraft.server.world.ServerWorld
import net.minecraft.util.math.Vec3d
import java.util.UUID

/**
 * Fires the players' equipped cosmetic effects on real Cobblemon battle events.
 *
 * Only runs inside TRACKED ranked/casual matches, and only reads the CACHED equipped set
 * ([CosmeticService.equippedFor]) — no DB access on a battle hot path.
 */
object CosmeticBattleListener {

    fun register() {
        // ---- K.O. — a rival Pokémon fainted. The KILLER's effect plays on the corpse. ----
        CobblemonEvents.BATTLE_FAINTED.subscribe(Priority.LOWEST) { event ->
            safely("BATTLE_FAINTED") {
                val battle = event.battle
                if (!isTracked(battle)) return@safely
                val killed: BattlePokemon = event.killed
                val victimActorUuid = killed.actor.uuid
                // The killer is any player actor that is NOT the victim's.
                val killerUuid = battle.actors
                    .filter { it.uuid != victimActorUuid }
                    .flatMap { it.getPlayerUUIDs().toList() }
                    .firstOrNull() ?: return@safely
                val effect = CosmeticService.equippedFor(killerUuid, CosmeticTrigger.KO) ?: return@safely
                // Prefer the fainted Pokémon's own position; fall back to the victim player.
                val at = entityPos(killed) ?: playerPos(victimPlayerUuid(battle, victimActorUuid)) ?: return@safely
                CosmeticEffectPlayer.play(at.first, at.second, effect)
            }
        }

        // ---- VICTORY — every winning player gets their effect at their feet. ----
        CobblemonEvents.BATTLE_VICTORY.subscribe(Priority.LOWEST) { event ->
            safely("BATTLE_VICTORY") {
                if (!isTracked(event.battle)) return@safely
                event.winners.flatMap { it.getPlayerUUIDs().toList() }.forEach { uuid ->
                    val effect = CosmeticService.equippedFor(uuid, CosmeticTrigger.VICTORY) ?: return@forEach
                    val at = playerPos(uuid) ?: return@forEach
                    CosmeticEffectPlayer.play(at.first, at.second, effect)
                }
            }
        }

        // ---- TRANSFORM — mega evolution / terastallization / Z-power all share one effect slot. ----
        CobblemonEvents.MEGA_EVOLUTION.subscribe(Priority.LOWEST) { event ->
            safely("MEGA_EVOLUTION") { playTransform(event.battle, event.pokemon) }
        }
        CobblemonEvents.TERASTALLIZATION.subscribe(Priority.LOWEST) { event ->
            safely("TERASTALLIZATION") { playTransform(event.battle, event.pokemon) }
        }
        CobblemonEvents.ZPOWER_USED.subscribe(Priority.LOWEST) { event ->
            safely("ZPOWER_USED") { playTransform(event.battle, event.pokemon) }
        }

        // ---- ENTRANCE — battle just started. ----
        CobblemonEvents.BATTLE_STARTED_POST.subscribe(Priority.LOWEST) { event ->
            safely("BATTLE_STARTED_POST") {
                val battle = event.battle
                if (!isTracked(battle)) return@safely
                battle.actors.flatMap { it.getPlayerUUIDs().toList() }.forEach { uuid ->
                    val effect = CosmeticService.equippedFor(uuid, CosmeticTrigger.ENTRANCE) ?: return@forEach
                    val at = playerPos(uuid) ?: return@forEach
                    CosmeticEffectPlayer.play(at.first, at.second, effect)
                }
            }
        }

        CobbleRankedMod.logger.info("[Cosmetics] Battle effect hooks registered (KO / VICTORY / TRANSFORM / ENTRANCE)")
    }

    private fun playTransform(battle: PokemonBattle, pokemon: BattlePokemon) {
        if (!isTracked(battle)) return
        val ownerUuid = pokemon.actor.getPlayerUUIDs().toList().firstOrNull() ?: return
        val effect = CosmeticService.equippedFor(ownerUuid, CosmeticTrigger.TRANSFORM) ?: return
        val at = entityPos(pokemon) ?: playerPos(ownerUuid) ?: return
        CosmeticEffectPlayer.play(at.first, at.second, effect)
    }

    private fun isTracked(battle: PokemonBattle): Boolean =
        CosmeticService.isEnabled() &&
            ServiceLocator.battleStateManager.isTrackedBattle(battle.battleId)

    /** World + position of a battle Pokémon's live entity, or null if it is not in the world. */
    private fun entityPos(bp: BattlePokemon): Pair<ServerWorld, Vec3d>? {
        val entity = bp.effectedPokemon.entity ?: return null
        val world = entity.world as? ServerWorld ?: return null
        return world to entity.pos
    }

    private fun playerPos(uuid: UUID?): Pair<ServerWorld, Vec3d>? {
        if (uuid == null) return null
        val p = ServiceLocator.server?.playerManager?.getPlayer(uuid) ?: return null
        val world = p.world as? ServerWorld ?: return null
        return world to p.pos
    }

    private fun victimPlayerUuid(battle: PokemonBattle, victimActorUuid: UUID): UUID? =
        battle.actors.firstOrNull { it.uuid == victimActorUuid }
            ?.getPlayerUUIDs()?.toList()?.firstOrNull()

    /** Cosmetics must NEVER break a battle: every hook body is swallowed + logged at debug. */
    private inline fun safely(hook: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            CobbleRankedMod.logger.debug("[Cosmetics] hook $hook failed: ${e.message}")
        }
    }
}
