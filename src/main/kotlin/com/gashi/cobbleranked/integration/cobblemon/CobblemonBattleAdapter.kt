package com.gashi.cobbleranked.integration.cobblemon

import com.cobblemon.mod.common.CobblemonNetwork
import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.api.storage.party.PartyStore
import com.cobblemon.mod.common.api.storage.party.PlayerPartyStore
import com.cobblemon.mod.common.battles.BattleBuilder
import com.cobblemon.mod.common.battles.BattleFormat
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.battles.BattleRules
import com.cobblemon.mod.common.battles.BattleStartResult
import com.cobblemon.mod.common.battles.ErroredBattleStart
import com.cobblemon.mod.common.battles.SuccessfulBattleStart
import com.cobblemon.mod.common.battles.pokemon.BattlePokemon
import com.cobblemon.mod.common.net.messages.client.battle.BattleInitializePacket
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat as CRBattleFormat
import com.gashi.cobbleranked.util.AsyncExecutor
import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import java.util.UUID

class CobblemonBattleAdapter {

    private val logger = LoggerFactory.getLogger("CobbleRanked-BattleAdapter")

    private fun setPokemonUuidArclightSafe(pokemon: Pokemon, uuid: UUID) {
        val pokemonClass = pokemon.javaClass

        try {
            pokemonClass.getDeclaredField("uuid").apply {
                isAccessible = true
                set(pokemon, uuid)
            }
            return
        } catch (_: Exception) {
        }

        try {
            val uuidField = pokemonClass.declaredFields.firstOrNull { it.type == UUID::class.java }
            if (uuidField != null) {
                uuidField.isAccessible = true
                uuidField.set(pokemon, uuid)
                return
            }
        } catch (_: Exception) {
        }

        logger.warn("[BattleAdapter] Failed to set Pokemon UUID. Battle will continue without UUID preservation.")
    }

    fun startBattleOnMainThread(
        player1: ServerPlayerEntity,
        player2: ServerPlayerEntity,
        team1: List<Pokemon>,
        team2: List<Pokemon>,
        format: CRBattleFormat,
        levelCap: Int? = null
    ): UUID? {
        return AsyncExecutor.awaitOnMainThread {
            if (isInBattle(player1)) {
                logger.warn("[BattleAdapter] Player ${player1.name.string} is already in battle, cannot start new battle")
                return@awaitOnMainThread null
            }
            if (isInBattle(player2)) {
                logger.warn("[BattleAdapter] Player ${player2.name.string} is already in battle, cannot start new battle")
                return@awaitOnMainThread null
            }
            startBattle(player1, player2, team1, team2, format, levelCap)
        }
    }

    fun startBattle(
        player1: ServerPlayerEntity,
        player2: ServerPlayerEntity,
        team1: List<Pokemon>,
        team2: List<Pokemon>,
        format: CRBattleFormat,
        levelCap: Int? = null
    ): UUID? {
        val battleFormat = when (format) {
            CRBattleFormat.SINGLES -> BattleFormat.GEN_9_SINGLES
            CRBattleFormat.DOUBLES -> BattleFormat.GEN_9_DOUBLES
            CRBattleFormat.TRIPLES -> BattleFormat.GEN_9_TRIPLES
            CRBattleFormat.RANDOM_SINGLES -> BattleFormat.GEN_9_SINGLES
            CRBattleFormat.RANDOM_DOUBLES -> BattleFormat.GEN_9_DOUBLES
            CRBattleFormat.RANDOM_TRIPLES -> BattleFormat.GEN_9_TRIPLES
        }

        val preset = ServiceLocator.seasonManager?.currentPreset
        val formatConfig = preset?.getFormat(format)
        val clauseRules = buildSet {
            val sleepClauseOn = if (format.isRandomBattle) {
                preset?.getRandomRules(format)?.sleepClause ?: true
            } else {
                formatConfig?.sleepClause == true
            }
            // Cobblemon jar labels it "Sleep Clause" but Showdown only accepts "Sleep Clause Mod".
            if (sleepClauseOn) add("Sleep Clause Mod")
            if (formatConfig?.endlessBattleClause == true) add(BattleRules.ENDLESS_BATTLE_CLAUSE)
        }
        val formatWithClauses = if (clauseRules.isEmpty()) battleFormat
            else battleFormat.copy(ruleSet = battleFormat.ruleSet + clauseRules)
        val effectiveBattleFormat = if (levelCap != null && levelCap > 0) {
            formatWithClauses.copy(adjustLevel = levelCap)
        } else {
            formatWithClauses
        }

        if (team1.isEmpty()) {
            logger.error("[BattleAdapter] Cannot start battle: Player1 ${player1.name.string} has no Pokemon selected")
            return null
        }
        if (team2.isEmpty()) {
            logger.error("[BattleAdapter] Cannot start battle: Player2 ${player2.name.string} has no Pokemon selected")
            return null
        }

        val team1Fainted = team1.filter { it.isFainted() }
        val team2Fainted = team2.filter { it.isFainted() }
        if (team1Fainted.isNotEmpty()) {
            logger.warn("[BattleAdapter] Player1 ${player1.name.string} has ${team1Fainted.size} fainted Pokemon: ${team1Fainted.map { it.species.name }}")
        }
        if (team2Fainted.isNotEmpty()) {
            logger.warn("[BattleAdapter] Player2 ${player2.name.string} has ${team2Fainted.size} fainted Pokemon: ${team2Fainted.map { it.species.name }}")
        }

        logger.info("[BattleAdapter] Starting battle: ${player1.name.string} vs ${player2.name.string}")
        logger.info("[BattleAdapter] Team1 (${team1.size}): ${team1.map { "${it.species.name} Lv${it.level} HP:${it.currentHealth}/${it.maxHealth}" }}")
        logger.info("[BattleAdapter] Team2 (${team2.size}): ${team2.map { "${it.species.name} Lv${it.level} HP:${it.currentHealth}/${it.maxHealth}" }}")
        logger.info("[BattleAdapter] Format: ${format.name}, LevelCap: ${levelCap ?: "none"}")

        val lead1Uuid = team1.firstOrNull()?.uuid
        val lead2Uuid = team2.firstOrNull()?.uuid

        logger.info("[BattleAdapter] Starting battle - Lead1 UUID: $lead1Uuid (${team1.firstOrNull()?.species?.name}), Lead2 UUID: $lead2Uuid (${team2.firstOrNull()?.species?.name})")
        logger.info("[BattleAdapter] Player1 entity: ${player1.name.string} (class: ${player1.javaClass.simpleName})")
        logger.info("[BattleAdapter] Player2 entity: ${player2.name.string} (class: ${player2.javaClass.simpleName})")

        val result = BattleBuilder.pvp1v1(
            player1 = player1,
            player2 = player2,
            leadingPokemonPlayer1 = lead1Uuid,
            leadingPokemonPlayer2 = lead2Uuid,
            battleFormat = effectiveBattleFormat,
            cloneParties = true,
            healFirst = true,
            partyAccessor = { player ->
                val selectedTeam = when (player.uuid) {
                    player1.uuid -> team1
                    player2.uuid -> team2
                    else -> emptyList()
                }
                val tempStore = PlayerPartyStore(player.uuid)
                selectedTeam.forEachIndexed { index, pokemon ->
                    try {
                        val clonedPokemon = pokemon.clone()
                        if (clonedPokemon.form != pokemon.form) {
                            clonedPokemon.form = pokemon.form
                            logger.info("[BattleAdapter] Restored form for ${pokemon.species.name}: ${pokemon.form.name}")
                        }
                        setPokemonUuidArclightSafe(clonedPokemon, pokemon.uuid)
                        clonedPokemon.storeCoordinates.set(null)
                        clonedPokemon.heldItemVisible = false
                        clonedPokemon.heal()
                        if (clonedPokemon.currentHealth <= 0) {
                            clonedPokemon.currentHealth = clonedPokemon.maxHealth
                        }
                        val clonedMoves = clonedPokemon.moveSet.getMoves().joinToString(",") { it.name }
                        logger.info("[BattleAdapter][diag] Cloned ${clonedPokemon.species.name} for ${player.name.string} slot $index: moves=[${clonedMoves}] storeCoordinates=${clonedPokemon.storeCoordinates.get() != null}")
                        tempStore.set(index, clonedPokemon)
                    } catch (e: Exception) {
                        logger.error("[BattleAdapter] Failed to clone Pokemon ${pokemon.species.name}: ${e.message}")
                    }
                }
                tempStore as PartyStore
            }
        )

        return when (result) {
            is SuccessfulBattleStart -> {
                result.battle.actors.forEach { actor ->
                    if (actor is com.cobblemon.mod.common.battles.actor.PlayerBattleActor) {
                    }
                    actor.pokemonList.forEach { bp ->
                        if (bp.effectedPokemon.form != bp.originalPokemon.form) {
                            bp.effectedPokemon.form = bp.originalPokemon.form
                        }
                    }
                    actor.pokemonList.firstOrNull()?.let { lead ->
                        val leadMoves = lead.effectedPokemon.moveSet.getMoves().joinToString(",") { it.name }
                        logger.info("[BattleAdapter][diag] Actor ${actor.uuid} lead ${lead.effectedPokemon.species.name}: moves=[$leadMoves]")
                    }
                }

                logger.info("[BattleAdapter] Battle started successfully: ${result.battle.battleId}")
                logger.info("[BattleAdapter] Actor1 pokemonList size: ${result.battle.side1.actors.first().pokemonList.size}")
                logger.info("[BattleAdapter] Actor2 pokemonList size: ${result.battle.side2.actors.first().pokemonList.size}")
                logger.info("[BattleAdapter] battlePartyStores size: ${result.battle.battlePartyStores.size}")

                val isArclight = com.gashi.cobbleranked.integration.bukkit.BukkitBridge.isArclight
                val needsDirectPacket = isArclight || result.battle.actors.any {
                    it is com.cobblemon.mod.common.battles.actor.PlayerBattleActor && it.entity == null
                }
                if (needsDirectPacket) {
                    logger.warn("[BattleAdapter] Actor entity is null (likely Arclight), sending BattleInitializePacket directly")
                    sendBattleInitializePacketDirectly(result.battle, player1, player2)
                }

                result.battle.battleId
            }
            is ErroredBattleStart -> {
                logger.error("[BattleAdapter] Battle start FAILED!")
                result.generalErrors.forEach { err ->
                    logger.error("[BattleAdapter] General error: ${err.javaClass.simpleName} - ${err.getMessageFor(player1).string}")
                }
                result.participantErrors.forEach { (actor, errors) ->
                    logger.error("[BattleAdapter] Participant '${actor.getName().string}' errors:")
                    actor.pokemonList.forEachIndexed { idx, bp ->
                        logger.error("[BattleAdapter]   Pokemon[$idx]: ${bp.effectedPokemon.species.name} Lv${bp.effectedPokemon.level} HP:${bp.health}/${bp.maxHealth}")
                    }
                    if (actor.pokemonList.isEmpty()) {
                        logger.error("[BattleAdapter]   (pokemonList is EMPTY)")
                    }
                    errors.forEach { err ->
                        logger.error("[BattleAdapter]   Error: ${err.javaClass.simpleName} - ${err.getMessageFor(player1).string}")
                    }
                }
                null
            }
            else -> {
                logger.error("[BattleAdapter] Battle start failed with unexpected result: ${result.javaClass.simpleName}")
                logger.error("[BattleAdapter] Result details: $result")
                null
            }
        }
    }

    fun getBattle(battleId: UUID): PokemonBattle? = BattleRegistry.getBattle(battleId)

    fun getBattleByPlayer(player: ServerPlayerEntity): PokemonBattle? {
        return BattleRegistry.getBattleByParticipatingPlayer(player)
    }

    fun isInBattle(player: ServerPlayerEntity): Boolean =
        getBattleByPlayer(player) != null

    private fun sendBattleInitializePacketDirectly(battle: PokemonBattle, player1: ServerPlayerEntity, player2: ServerPlayerEntity) {
        try {
            val actor1 = battle.actors.find { it.uuid == player1.uuid }
            val actor2 = battle.actors.find { it.uuid == player2.uuid }

            if (actor1 == null || actor2 == null) {
                logger.error("[BattleAdapter] Failed to find actors for players: actor1=$actor1, actor2=$actor2")
                return
            }

            val side1 = actor1.getSide()
            val side2 = actor2.getSide()

            val packet1 = BattleInitializePacket(battle, side1)
            val packet2 = BattleInitializePacket(battle, side2)

            CobblemonNetwork.sendPacketToPlayer(player1, packet1)
            CobblemonNetwork.sendPacketToPlayer(player2, packet2)

            logger.info("[BattleAdapter] Sent BattleInitializePacket directly to ${player1.name.string} and ${player2.name.string}")
        } catch (e: Exception) {
            logger.error("[BattleAdapter] Failed to send BattleInitializePacket directly: ${e.message}", e)
        }
    }
}
