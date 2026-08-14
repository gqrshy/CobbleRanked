package com.gashi.cobbleranked.feature.randombattle

import com.cobblemon.mod.common.api.moves.MoveTemplate
import com.cobblemon.mod.common.api.moves.categories.DamageCategories
import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.pokemon.FormData
import com.cobblemon.mod.common.pokemon.abilities.HiddenAbility
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RandbatsAutoSetsConfig
import com.gashi.cobbleranked.infrastructure.config.model.RandbatsMovePool
import org.slf4j.LoggerFactory

/**
 * Builds randbats sets for species that have no entry in the sets file, using the species'
 * own Cobblemon data (learnset, ability pool, types). This is what lets custom species from a
 * Fakemon datapack appear in Random Battle without hand-writing a sets JSON for them.
 */
object AutoSetGenerator {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Randbats")

    // STAB is worth roughly a 20 BP bump when ranking which attacks make the pool.
    private const val STAB_BONUS = 20.0

    fun generate(existing: Set<String>): Map<String, List<RandbatsSet>> {
        val config = ServiceLocator.config.battle.randomBattle.autoSets
        if (!config.enabled) return emptyMap()

        val targets = targets(config, existing)
        if (targets.isEmpty()) {
            logger.warn("[Randbats] autoSets is enabled but resolved to 0 species (set 'species' or 'includeAllMissing')")
            return emptyMap()
        }

        val generated = HashMap<String, List<RandbatsSet>>(targets.size)
        val unresolved = mutableListOf<String>()
        for (speciesId in targets) {
            val resolved = ShowdownNameResolver.resolve(speciesId)
            if (resolved == null) {
                unresolved.add(speciesId)
                continue
            }
            val set = buildSet(config, resolved.form) ?: continue
            generated[speciesId] = listOf(set)
        }
        if (unresolved.isNotEmpty()) {
            logger.warn("[Randbats] autoSets: ${unresolved.size} configured species are not registered in Cobblemon: ${unresolved.joinToString(",")}")
        }
        logger.info("[Randbats] autoSets: generated ${generated.size} species from Cobblemon data")
        return generated
    }

    private fun targets(config: RandbatsAutoSetsConfig, existing: Set<String>): List<String> {
        val listed = config.species.map { ShowdownNameResolver.normalize(it) }
        val discovered = if (config.includeAllMissing) {
            PokemonSpecies.species.map { ShowdownNameResolver.speciesIdFor(it) }
        } else {
            emptyList()
        }
        val excluded = config.excludedSpecies.mapTo(mutableSetOf()) { ShowdownNameResolver.normalize(it) }
        return (listed + discovered)
            .distinct()
            .filter { it.isNotEmpty() && it !in existing && it !in excluded }
    }

    private fun buildSet(config: RandbatsAutoSetsConfig, form: FormData): RandbatsSet? {
        val abilities = form.abilities
            .filter { config.includeHiddenAbilities || it !is HiddenAbility }
            .map { it.template.name }
            .filter { it.isNotEmpty() }
            .distinct()
        if (abilities.isEmpty()) return null

        val moves = pickMovePool(config, form)
        if (moves.isEmpty()) return null

        return RandbatsSet(
            level = config.level.coerceIn(1, 100),
            abilities = abilities,
            items = config.items.ifEmpty { listOf("") },
            moves = moves,
            teraTypes = form.types.map { it.showdownId },
            weight = 1
        )
    }

    // Attacks first, ranked by power (+STAB), then status moves fill the rest; the picker draws 4 of these.
    private fun pickMovePool(config: RandbatsAutoSetsConfig, form: FormData): List<String> {
        val learnset = form.moves
        val candidates: Set<MoveTemplate> = when (config.movePool) {
            RandbatsMovePool.LEVEL_UP -> learnset.getLevelUpMovesUpTo(config.level)
            RandbatsMovePool.TM -> learnset.getLevelUpMovesUpTo(config.level) + learnset.tmMoves
            RandbatsMovePool.ALL -> learnset.getAllLegalMoves()
        }
        if (candidates.isEmpty()) return emptyList()

        val poolSize = config.maxMovePool.coerceAtLeast(4)
        val stabTypes = form.types.toSet()
        val (attacking, status) = candidates.partition { it.damageCategory != DamageCategories.STATUS }
        val attackSlots = ((poolSize * 3) / 4).coerceAtLeast(1)

        val chosenAttacks = attacking
            .sortedByDescending { it.power + if (it.elementalType in stabTypes) STAB_BONUS else 0.0 }
            .take(attackSlots)
        val chosenStatus = status.take(poolSize - chosenAttacks.size)

        return (chosenAttacks + chosenStatus).map { it.name }
    }
}
