package com.gashi.cobbleranked.integration.cobblemon

import kotlinx.coroutines.launch
import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.api.storage.party.PartyStore
import com.cobblemon.mod.common.api.storage.party.PlayerPartyStore
import com.cobblemon.mod.common.battles.BattleBuilder
import com.cobblemon.mod.common.battles.BattleFormat
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.battles.BattleStartResult
import com.cobblemon.mod.common.battles.ErroredBattleStart
import com.cobblemon.mod.common.battles.SuccessfulBattleStart
import com.cobblemon.mod.common.battles.pokemon.BattlePokemon
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.core.model.BattleFormat as CRBattleFormat
import com.gashi.cobbleranked.util.AsyncExecutor
import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Adapter for Cobblemon battle system integration.
 */
class CobblemonBattleAdapter {

    private val logger = LoggerFactory.getLogger("CobbleRanked-BattleAdapter")

    /**
     * Start a battle on the main server thread.
     * Required for thread safety - Cobblemon expects battle operations on the main thread.
     */
    fun startBattleOnMainThread(
        player1: ServerPlayerEntity,
        player2: ServerPlayerEntity,
        team1: List<Pokemon>,
        team2: List<Pokemon>,
        format: CRBattleFormat,
        levelCap: Int? = null,
        formatConfig: com.gashi.cobbleranked.infrastructure.config.model.FormatConfig? = null,
        onCreated: (UUID) -> Boolean = { true },
        // Runs in the same main-thread task that creates the battle, right before it: false = do not start.
        precheck: () -> Boolean = { true }
    ): UUID? {
        return AsyncExecutor.awaitOnMainThread {
            // Pre-check: ensure neither player is already in battle
            if (isInBattle(player1)) {
                logger.warn("[BattleAdapter] Player ${player1.name.string} is already in battle, cannot start new battle")
                return@awaitOnMainThread null
            }
            if (isInBattle(player2)) {
                logger.warn("[BattleAdapter] Player ${player2.name.string} is already in battle, cannot start new battle")
                return@awaitOnMainThread null
            }
            if (!precheck()) {
                logger.warn("[BattleAdapter] Pre-start check failed (players not at their arena spots), battle not created")
                return@awaitOnMainThread null
            }
            // A player still spectating another battle would keep receiving its packets (and its
            // end packet would close his own battle screen): take both out first.
            SpectatorCleanup.removeFromAllSpectating(
                listOf(player1.uuid, player2.uuid),
                mapOf(player1.uuid to player1.name.string, player2.uuid to player2.name.string)
            )
            val battleId = startBattle(player1, player2, team1, team2, format, levelCap, formatConfig)
                ?: return@awaitOnMainThread null
            // Same server tick as the battle's creation, before Showdown's first request is
            // dispatched: the caller registers the battle here so turn 1, an early forfeit or a
            // disconnect are never seen as "an untracked battle". If the match was closed while we
            // were starting, the fresh battle is torn down instead of left running untracked.
            if (!onCreated(battleId)) {
                logger.warn("[BattleAdapter] Match was closed while battle $battleId was starting — ending it")
                BattleRegistry.getBattle(battleId)?.let { com.gashi.cobbleranked.feature.battle.BattleTerminator.endWithoutResult(it) }
                // Release the anti-dupe clone registry after the same 5s recall window endMatch uses.
                com.gashi.cobbleranked.ServiceLocator.modScope.launch {
                    kotlinx.coroutines.delay(5000)
                    com.gashi.cobbleranked.feature.battle.BattleCloneRegistry.clearBattle(battleId)
                }
                return@awaitOnMainThread null
            }
            battleId
        }
    }

    /**
     * Start a PvP battle between two players with their selected teams.
     */
    fun startBattle(
        player1: ServerPlayerEntity,
        player2: ServerPlayerEntity,
        team1: List<Pokemon>,
        team2: List<Pokemon>,
        format: CRBattleFormat,
        levelCap: Int? = null,
        formatConfig: com.gashi.cobbleranked.infrastructure.config.model.FormatConfig? = null
    ): UUID? {
        val baseFormat = when (format) {
            CRBattleFormat.SINGLES -> BattleFormat.GEN_9_SINGLES
            CRBattleFormat.DOUBLES -> BattleFormat.GEN_9_DOUBLES
            CRBattleFormat.TRIPLES -> BattleFormat.GEN_9_TRIPLES
            CRBattleFormat.RANDOM_SINGLES -> BattleFormat.GEN_9_SINGLES
            CRBattleFormat.RANDOM_DOUBLES -> BattleFormat.GEN_9_DOUBLES
            CRBattleFormat.RANDOM_TRIPLES -> BattleFormat.GEN_9_TRIPLES
        }

        // BANEO DE FORMAS (A): copia LOCAL del formato con las clauses de Showdown que toquen.
        // GimmickSanitizer.applyClauses NUNCA muta el singleton — ver el aviso en ese fichero.
        val battleFormat = GimmickSanitizer.applyClauses(baseFormat, formatConfig)

        // Validate teams not empty
        if (team1.isEmpty()) {
            logger.error("[BattleAdapter] Cannot start battle: Player1 ${player1.name.string} has no Pokemon selected")
            return null
        }
        if (team2.isEmpty()) {
            logger.error("[BattleAdapter] Cannot start battle: Player2 ${player2.name.string} has no Pokemon selected")
            return null
        }

        // Log fainted Pokemon warnings
        val team1Fainted = team1.filter { it.isFainted() }
        val team2Fainted = team2.filter { it.isFainted() }
        if (team1Fainted.isNotEmpty()) {
            logger.warn("[BattleAdapter] Player1 ${player1.name.string} has ${team1Fainted.size} fainted Pokemon: ${team1Fainted.map { it.species.name }}")
        }
        if (team2Fainted.isNotEmpty()) {
            logger.warn("[BattleAdapter] Player2 ${player2.name.string} has ${team2Fainted.size} fainted Pokemon: ${team2Fainted.map { it.species.name }}")
        }

        // Log battle details
        logger.info("[BattleAdapter] Starting battle: ${player1.name.string} vs ${player2.name.string}")
        logger.info("[BattleAdapter] Team1 (${team1.size}): ${team1.map { "${it.species.name} Lv${it.level} HP:${it.currentHealth}/${it.maxHealth}" }}")
        logger.info("[BattleAdapter] Team2 (${team2.size}): ${team2.map { "${it.species.name} Lv${it.level} HP:${it.currentHealth}/${it.maxHealth}" }}")
        logger.info("[BattleAdapter] Format: ${format.name}, LevelCap: ${levelCap ?: "none"}")

        // Track battle party stores for adding to battle
        val battlePartyStores = mutableListOf<PlayerPartyStore>()

        // 2.2.7 (Codex): the battle copies are built and sanitized HERE, before the battle exists (server thread), and the
        // FINAL copies are checked: one still owing GenesisForms' base ability or ending on a banned ability (the team
        // may have changed since it was validated) aborts the start
        fun copias(team: List<com.cobblemon.mod.common.pokemon.Pokemon>, jugador: String): List<com.cobblemon.mod.common.pokemon.Pokemon?> =
            team.map { pokemon ->
                try {
                    val clonedPokemon = pokemon.clone()
                    clonedPokemon.storeCoordinates.set(null)
                    if (levelCap != null && levelCap > 0) {
                        clonedPokemon.level = levelCap
                    }
                    clonedPokemon.heal()
                    // Fallback: other mods can cancel PokemonHealedEvent leaving HP at 0
                    if (clonedPokemon.currentHealth <= 0) {
                        clonedPokemon.currentHealth = clonedPokemon.maxHealth
                    }
                    // BANEO DE FORMAS (B): saneado del CLON (megapiedra, cristal Z, gmaxFactor).
                    // Cierra lo que las clauses no pueden. Solo toca el clon, jamas la party real.
                    GimmickSanitizer.sanitizeClone(clonedPokemon, formatConfig)?.let { saneado ->
                        logger.info("[BattleAdapter] Saneado ${clonedPokemon.species.name}: $saneado")
                    }
                    clonedPokemon
                } catch (e: Exception) {
                    logger.error("[BattleAdapter] Failed to clone Pokemon ${pokemon.species.name} of $jugador: ${e.message}")
                    // Skip slot — using the original Pokemon would let the battle modify the player's real party
                    null
                }
            }
        val copias1 = copias(team1, player1.name.string)
        val copias2 = copias(team2, player2.name.string)
        for (c in copias1 + copias2) {
            if (c == null) continue
            val pendiente = c.persistentData.contains("sc_hab_base")
            val prohibida = com.gashi.cobbleranked.feature.validation.TeamValidator.habilidadProhibida(c, format)
            if (pendiente || prohibida) {
                logger.error("[BattleAdapter] Cannot start battle: copy ${c.species.name} ${c.uuid} ends with " +
                    (if (pendiente) "a pending base ability" else "banned ability ${c.ability.name}"))
                return null
            }
        }

        val result = BattleBuilder.pvp1v1(
            player1 = player1,
            player2 = player2,
            leadingPokemonPlayer1 = null,
            leadingPokemonPlayer2 = null,
            battleFormat = battleFormat,
            cloneParties = false,
            healFirst = true,
            partyAccessor = { player ->
                val selectedTeam = when (player.uuid) {
                    player1.uuid -> team1
                    player2.uuid -> team2
                    else -> emptyList()
                }
                val tempStore = PlayerPartyStore(player.uuid)
                // 2.2.7: the copies built and checked above
                val preparadas = when (player.uuid) {
                    player1.uuid -> copias1
                    player2.uuid -> copias2
                    else -> emptyList()
                }
                preparadas.forEachIndexed { index, clonedPokemon ->
                    if (clonedPokemon != null) tempStore.set(index, clonedPokemon)
                }
                battlePartyStores.add(tempStore)
                tempStore as PartyStore
            }
        )

        return when (result) {
            is SuccessfulBattleStart -> {
                // Add temp stores to battle party stores
                battlePartyStores.forEach { tempStore ->
                    result.battle.battlePartyStores.add(tempStore)
                }

                // ANTI-DUPE: register every clone's UUID so all interaction with their entities is
                // blocked for the battle's whole lifetime. A lingering clone entity after a forfeit
                // let players pull the held item off the clone while the original kept its own.
                val cloneUuids = battlePartyStores.flatMap { store -> store.mapNotNull { it.uuid } }
                // 2.4.37 · the clone objects too: the entity cleanup removes only these, never an original
                val clones: List<Any> = battlePartyStores.flatMap { store -> store.toList() }
                com.gashi.cobbleranked.feature.battle.BattleCloneRegistry.register(result.battle.battleId, cloneUuids, clones)

                logger.info("[BattleAdapter] Battle started successfully: ${result.battle.battleId}")
                logger.info("[BattleAdapter] Added ${battlePartyStores.size} temp stores to battlePartyStores (${cloneUuids.size} clones registered)")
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

    /**
     * Force-end any existing battle for a player.
     * Used before starting a new battle to prevent duplicate battle errors.
     */
    fun endExistingBattle(player: ServerPlayerEntity): Boolean {
        val existingBattle = getBattleByPlayer(player) ?: return false
        return try {
            logger.warn("[BattleAdapter] Force-ending existing battle ${existingBattle.battleId} for player ${player.name.string} before starting new battle")
            BattleRegistry.closeBattle(existingBattle)
            true
        } catch (e: Exception) {
            logger.error("[BattleAdapter] Failed to end existing battle for player ${player.name.string}: ${e.message}", e)
            false
        }
    }
}
