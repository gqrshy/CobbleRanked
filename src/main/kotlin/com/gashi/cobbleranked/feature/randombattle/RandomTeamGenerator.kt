package com.gashi.cobbleranked.feature.randombattle

import com.cobblemon.mod.common.api.abilities.Abilities
import com.cobblemon.mod.common.api.moves.Moves
import com.cobblemon.mod.common.api.pokeball.PokeBalls
import com.cobblemon.mod.common.api.moves.categories.DamageCategories
import com.cobblemon.mod.common.api.pokemon.Natures
import com.cobblemon.mod.common.api.pokemon.stats.Stat
import com.cobblemon.mod.common.api.pokemon.stats.Stats
import com.cobblemon.mod.common.api.types.ElementalType
import com.cobblemon.mod.common.api.types.ElementalTypes
import com.cobblemon.mod.common.api.types.tera.TeraTypes
import com.cobblemon.mod.common.battles.ai.strongBattleAI.AIUtility
import com.cobblemon.mod.common.pokemon.FormData
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.RandomBattleRules
import com.gashi.cobbleranked.infrastructure.config.model.RandbatsStatsMode
import com.gashi.cobbleranked.infrastructure.config.model.RandomWeightingConfig
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.registry.Registries
import net.minecraft.util.Identifier
import org.slf4j.LoggerFactory
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

object RandomTeamGenerator {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Randbats")
    private val unresolvedItems: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val PERMANENT_STATS = listOf(Stats.HP, Stats.ATTACK, Stats.DEFENCE, Stats.SPECIAL_ATTACK, Stats.SPECIAL_DEFENCE, Stats.SPEED)

    private val selectableBalls = listOf(
        PokeBalls.POKE_BALL, PokeBalls.GREAT_BALL, PokeBalls.ULTRA_BALL, PokeBalls.MASTER_BALL,
        PokeBalls.PREMIER_BALL, PokeBalls.HEAL_BALL, PokeBalls.DUSK_BALL, PokeBalls.QUICK_BALL,
        PokeBalls.TIMER_BALL, PokeBalls.NEST_BALL, PokeBalls.NET_BALL, PokeBalls.DIVE_BALL,
        PokeBalls.REPEAT_BALL, PokeBalls.LUXURY_BALL, PokeBalls.CHERISH_BALL, PokeBalls.FAST_BALL,
        PokeBalls.LEVEL_BALL, PokeBalls.LURE_BALL, PokeBalls.MOON_BALL, PokeBalls.FRIEND_BALL,
        PokeBalls.LOVE_BALL, PokeBalls.DREAM_BALL
    )

    // randbats speciesId -> evolution-root randbats speciesId (cached).
    private val baseSpeciesCache = ConcurrentHashMap<String, String>()

    fun generateTeam(
        teamSize: Int,
        rng: Random,
        statsMode: RandbatsStatsMode,
        optimizeStats: Boolean = true,
        format: BattleFormat? = null,
        weighting: RandomWeightingConfig = RandomWeightingConfig(),
        randomRules: RandomBattleRules? = null
    ): List<Pokemon> {
        val effectiveMode = when {
            statsMode != RandbatsStatsMode.OPTIMIZED -> statsMode
            !optimizeStats -> RandbatsStatsMode.FLAT
            else -> RandbatsStatsMode.OPTIMIZED
        }

        val setsFile = format?.let { RandbatsFiles.forFormat(it) }
            ?: com.gashi.cobbleranked.ServiceLocator.config.battle.randomBattle.setsFile

        val pool = buildPool(setsFile, weighting, randomRules)
        if (pool.isEmpty()) return emptyList()

        if (!weighting.enabled) {
            pool.shuffle(rng)
            val team = mutableListOf<Pokemon>()
            for (speciesId in pool) {
                if (team.size >= teamSize) break
                generatePokemon(setsFile, speciesId, rng, effectiveMode)?.let { team.add(it) }
            }
            if (team.size < teamSize) {
                logger.warn("[Randbats] Generated ${team.size}/$teamSize (pool too small; check limitedSpecies/excludedSpecies)")
            }
            return team
        }

        val team = mutableListOf<Pokemon>()
        val teamSpeciesIds = mutableListOf<String>()
        val excluded = mutableSetOf<String>()

        val usedBaseSpecies = mutableMapOf<String, Int>()
        val typeCount = mutableMapOf<ElementalType, Int>()
        val weaknessCount = mutableMapOf<ElementalType, Int>()
        val doubleWeaknessCount = mutableMapOf<ElementalType, Int>()

        while (team.size < teamSize && excluded.size < pool.size) {
            val candidate = weightedPick(setsFile, pool.filter { it !in excluded }, rng, weighting) ?: break
            val resolved = ShowdownNameResolver.resolve(candidate)
            if (resolved == null) { excluded.add(candidate); continue }

            val root = baseSpeciesId(candidate)
            val types = resolved.form.types.toList()

            if (!acceptSpecies(weighting, usedBaseSpecies, root)) { excluded.add(candidate); continue }
            if (!acceptTypes(weighting, typeCount, types)) { excluded.add(candidate); continue }
            if (!acceptWeakness(weighting, weaknessCount, doubleWeaknessCount, types)) { excluded.add(candidate); continue }

            val pokemon = generatePokemon(setsFile, candidate, rng, effectiveMode)
            if (pokemon == null) { excluded.add(candidate); continue }

            team.add(pokemon)
            teamSpeciesIds.add(candidate)
            usedBaseSpecies[root] = (usedBaseSpecies[root] ?: 0) + 1
            types.forEach { typeCount.merge(it, 1) { a, b -> a + b } }
            recordWeakness(types, weaknessCount, doubleWeaknessCount)
        }

        if (team.size < teamSize) {
            logger.warn("[Randbats] Constraints too tight (${team.size}/$teamSize); relaxing type/resistance diversity")
            val remaining = pool.filter { it !in teamSpeciesIds && it !in excluded }
                .filter { acceptSpecies(weighting, usedBaseSpecies, baseSpeciesId(it)) }
            for (speciesId in remaining) {
                if (team.size >= teamSize) break
                generatePokemon(setsFile, speciesId, rng, effectiveMode)?.let {
                    team.add(it)
                    teamSpeciesIds.add(speciesId)
                }
            }
        }
        if (team.size < teamSize) {
            logger.warn("[Randbats] Generated ${team.size}/$teamSize after fallback (pool too small; check limitedSpecies/excludedSpecies)")
        }
        return team
    }

    private fun buildPool(setsFile: String, weighting: RandomWeightingConfig, randomRules: RandomBattleRules?): MutableList<String> {
        val species = RandomBattleDataStore.species(setsFile)
        // Species ids in the store are already normalized; normalize the configured names to match
        // so punctuated entries ("Mr. Mime", "Flare-chu") line up.
        val limited = randomRules?.limitedSpecies?.takeIf { it.isNotEmpty() }
            ?.mapTo(mutableSetOf()) { ShowdownNameResolver.normalize(it) }
        val excludedIds = buildSet {
            randomRules?.excludedSpecies?.forEach { add(ShowdownNameResolver.normalize(it)) }
            if (weighting.enabled) weighting.exclusions.forEach { add(ShowdownNameResolver.normalize(it)) }
        }
        val filtered = (if (limited != null) species.filter { it in limited } else species)
            .filter { it !in excludedIds }
            .toMutableList()
        return if (filtered.isEmpty() && species.isNotEmpty()) {
            logger.warn("[Randbats] Pool filters (limited/excluded) removed all species; falling back to full pool")
            species.toMutableList()
        } else filtered
    }

    private fun weightedPick(setsFile: String, candidates: List<String>, rng: Random, weighting: RandomWeightingConfig): String? {
        if (candidates.isEmpty()) return null
        val multipliers = weighting.multipliers.mapKeys { ShowdownNameResolver.normalize(it.key) }
        val weights = candidates.associateWith { speciesId ->
            val base = RandomBattleDataStore.totalWeight(setsFile, speciesId).coerceAtLeast(1)
            val multiplier = multipliers[speciesId] ?: 1.0
            (base * multiplier).roundToInt().coerceAtLeast(0)
        }.filterValues { it > 0 }
        if (weights.isEmpty()) return candidates[rng.nextInt(candidates.size)]
        val total = weights.values.sum()
        if (total <= 0) return candidates[rng.nextInt(candidates.size)]
        var roll = rng.nextInt(total)
        for ((speciesId, w) in weights) {
            roll -= w
            if (roll < 0) return speciesId
        }
        return weights.keys.first()
    }

    private fun baseSpeciesId(speciesId: String): String {
        baseSpeciesCache[speciesId]?.let { return it }
        val root = runCatching {
            val resolved = ShowdownNameResolver.resolve(speciesId) ?: return speciesId
            var current = resolved.species
            val visited = mutableSetOf(current)
            while (current.preEvolution != null) {
                val parent = current.preEvolution!!.species
                if (!visited.add(parent)) break // cycle guard
                current = parent
            }
            ShowdownNameResolver.speciesIdFor(current)
        }.getOrDefault(speciesId)
        baseSpeciesCache[speciesId] = root
        return root
    }

    private fun acceptSpecies(
        weighting: RandomWeightingConfig,
        usedBaseSpecies: Map<String, Int>,
        root: String
    ): Boolean {
        if (!weighting.speciesDuplication.enabled) return true
        return (usedBaseSpecies[root] ?: 0) < weighting.speciesDuplication.maxSameBaseSpecies
    }

    private fun acceptTypes(
        weighting: RandomWeightingConfig,
        typeCount: Map<ElementalType, Int>,
        types: List<ElementalType>
    ): Boolean {
        if (!weighting.typeDiversity.enabled) return true
        val cap = weighting.typeDiversity.maxPerType
        return types.all { (typeCount[it] ?: 0) < cap }
    }

    private fun acceptWeakness(
        weighting: RandomWeightingConfig,
        weaknessCount: Map<ElementalType, Int>,
        doubleWeaknessCount: Map<ElementalType, Int>,
        types: List<ElementalType>
    ): Boolean {
        if (!weighting.resistanceDiversity.enabled) return true
        val maxWeak = weighting.resistanceDiversity.maxWeaknesses
        val maxDoubleWeak = weighting.resistanceDiversity.maxDoubleWeaknesses
        for (atkType in ElementalTypes.all()) {
            val mult = overallMultiplier(atkType, types)
            if (mult >= 2.0 && (weaknessCount[atkType] ?: 0) >= maxWeak) return false
            if (mult >= 4.0 && (doubleWeaknessCount[atkType] ?: 0) >= maxDoubleWeak) return false
        }
        return true
    }

    private fun recordWeakness(
        types: List<ElementalType>,
        weaknessCount: MutableMap<ElementalType, Int>,
        doubleWeaknessCount: MutableMap<ElementalType, Int>
    ) {
        for (atkType in ElementalTypes.all()) {
            val mult = overallMultiplier(atkType, types)
            if (mult >= 2.0) weaknessCount.merge(atkType, 1) { a, b -> a + b }
            if (mult >= 4.0) doubleWeaknessCount.merge(atkType, 1) { a, b -> a + b }
        }
    }

    private fun overallMultiplier(atkType: ElementalType, defenderTypes: List<ElementalType>): Double =
        defenderTypes.fold(1.0) { acc, defType -> acc * AIUtility.getDamageMultiplier(atkType, defType) }

    fun generatePokemon(setsFile: String, speciesId: String, rng: Random, mode: RandbatsStatsMode): Pokemon? {
        val resolved = ShowdownNameResolver.resolve(speciesId) ?: run {
            logger.debug("[Randbats] Unresolved species: $speciesId")
            return null
        }
        val set = RandomBattleDataStore.pick(setsFile, speciesId, rng) ?: return null
        val chosenMoves = set.pickMoves(rng)
        val abilityId = set.pickAbility(rng)
        val teraId = set.pickTera(rng)
        val itemId = set.pickItem(rng)

        return Pokemon().apply {
            species = resolved.species
            form = resolved.form
            // forcedAspects survives clone(); form alone would revert on updateAspects().
            if (resolved.form.aspects.isNotEmpty()) {
                forcedAspects = resolved.form.aspects.toSet()
                updateAspects()
            }

            caughtBall = selectableBalls[rng.nextInt(selectableBalls.size)]

            Abilities.get(abilityId)?.create()?.let { updateAbility(it) }

            moveSet.clear()
            chosenMoves.forEach { moveName -> moveSet.add(Moves.getByNameOrDummy(moveName).create()) }
            // PP Max (Showdown parity): raisedPpStages=3 -> maxPp = basePP*8/5.
            if (com.gashi.cobbleranked.ServiceLocator.config.battle.randomBattle.maxPP) {
                moveSet.forEach { move ->
                    move.raisedPpStages = 3
                    move.currentPp = move.maxPp
                }
            }

            runCatching { TeraTypes.get(teraId) }.getOrNull()?.let { teraType = it }

            when (mode) {
                RandbatsStatsMode.OPTIMIZED -> applyOptimizedStats(resolved.form, chosenMoves)
                RandbatsStatsMode.OFFICIAL -> applyOfficialStats(chosenMoves)
                RandbatsStatsMode.FLAT -> applyFlatIVs()
            }

            level = set.level
            currentHealth = maxHealth

            if (itemId.isNotEmpty()) {
                resolveItem(itemId)?.let { swapHeldItem(ItemStack(it), false, false) }
            }
        }
    }

    fun reportUnresolvedItems(): Set<String> = unresolvedItems.toSet()

    // Showdown Randbats: 85 EVs everywhere, neutral nature, IV 31; attack/speed EVs zeroed for special-only or Trick Room / Gyro Ball sets.
    private fun Pokemon.applyOfficialStats(moves: List<String>) {
        applyFlatIVs()
        for (stat in PERMANENT_STATS) runCatching { setEV(stat, 85) }
        val hasPhysical = moves.any {
            Moves.getByNameOrDummy(it).damageCategory == DamageCategories.PHYSICAL
        }
        if (!hasPhysical) {
            runCatching { setEV(Stats.ATTACK, 0) }
            runCatching { setIV(Stats.ATTACK, 0) }
        }
        val hasSpeedZero = moves.any {
            it.equals("trickroom", ignoreCase = true) || it.equals("gyroball", ignoreCase = true)
        }
        if (hasSpeedZero) {
            runCatching { setEV(Stats.SPEED, 0) }
            runCatching { setIV(Stats.SPEED, 0) }
        }
        Natures.getNature("serious")?.let { nature = it }
    }

    private fun Pokemon.applyOptimizedStats(form: FormData, moves: List<String>) {
        applyFlatIVs()
        val category = runCatching { decideAttackCategory(form, moves) }.getOrNull() ?: return
        runCatching {
            when (category) {
                AttackCategory.PHYSICAL -> {
                    Natures.getNature("adamant")?.let { nature = it }
                    setEVs(primary = Stats.ATTACK)
                }
                AttackCategory.SPECIAL -> {
                    Natures.getNature("modest")?.let { nature = it }
                    setEVs(primary = Stats.SPECIAL_ATTACK)
                }
            }
        }
    }

    private fun Pokemon.applyFlatIVs() {
        for (stat in PERMANENT_STATS) runCatching { setIV(stat, 31) }
    }

    private fun Pokemon.setEVs(primary: Stat) {
        runCatching { setEV(Stats.HP, 252) }
        runCatching { setEV(primary, 252) }
        for (stat in listOf(Stats.DEFENCE, Stats.SPECIAL_DEFENCE, Stats.SPEED)) runCatching { setEV(stat, 4) }
    }

    private enum class AttackCategory { PHYSICAL, SPECIAL }

    private fun decideAttackCategory(form: FormData, moves: List<String>): AttackCategory {
        val baseStats = form.baseStats
        var physScore = (baseStats[Stats.ATTACK] ?: 0).toDouble()
        var specScore = (baseStats[Stats.SPECIAL_ATTACK] ?: 0).toDouble()
        for (moveName in moves) {
            val tmpl = Moves.getByNameOrDummy(moveName)
            when (tmpl.damageCategory) {
                DamageCategories.PHYSICAL -> physScore += 40
                DamageCategories.SPECIAL -> specScore += 40
                else -> {}
            }
        }
        return if (physScore >= specScore) AttackCategory.PHYSICAL else AttackCategory.SPECIAL
    }

    // Reverse map: showdown item id -> Minecraft Item, via CobblemonHeldItemManager.showdownId (also picks up side-mod remaps like MegaShowdown).
    private val showdownItemMap: Map<String, Item> by lazy {
        val map = mutableMapOf<String, Item>()
        Registries.ITEM.forEach { item ->
            val sd = com.cobblemon.mod.common.pokemon.helditem.CobblemonHeldItemManager.showdownId(net.minecraft.item.ItemStack(item))
            if (!sd.isNullOrEmpty()) {
                map[sd] = item
            }
        }
        logger.info("[Randbats] Item resolver built: ${map.size} showdown items mapped")
        map
    }

    private fun resolveItem(showdownId: String): Item? {
        showdownItemMap[showdownId]?.let { return it }
        logger.warn("[Randbats] Could not resolve item '$showdownId'")
        unresolvedItems.add(showdownId)
        return null
    }
}
