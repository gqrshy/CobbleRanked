package com.gashi.cobbleranked.feature.validation

import com.cobblemon.mod.common.api.moves.MoveTemplate
import com.cobblemon.mod.common.api.pokemon.moves.Learnset
import com.cobblemon.mod.common.api.pokemon.moves.LearnsetQuery
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.BlacklistConfig
import com.gashi.cobbleranked.infrastructure.config.model.MoveLegalityMode
import com.gashi.cobbleranked.infrastructure.config.model.SpecialFormatType
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.item.ItemStack
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKeys
import net.minecraft.registry.tag.TagKey
import net.minecraft.util.Identifier

object TeamValidator {

    private val EVASION_MOVES = setOf("doubleteam", "minimize")
    private val OHKO_MOVES = setOf("sheercold", "fissure", "guillotine", "horndrill")
    private val SLEEP_MOVES = setOf("spore", "hypnosis", "lovelykiss", "grasswhistle", "sing", "sleeppowder", "darkvoid", "relicsong")
    private val DEFAULT_FORM_NAMES = setOf("normal", "standard", "default", "base", "incarnate", "altered", "ordinary", "land", "avaricious", "hero")
    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]")

    private fun normalizeMoveName(name: String): String {
        return name.lowercase().replace(NON_ALPHANUMERIC, "")
    }

    fun validate(team: List<Pokemon>, format: BattleFormat, minTeamSize: Int? = null): ValidationResult {
        // Random Battle: skip player-oriented rules; only guard against an empty team (would crash Cobblemon).
        if (format.isRandomBattle) {
            return if (team.isNotEmpty()) ValidationResult.success()
                else ValidationResult.failure(ValidationError(
                    pokemon = null,
                    type = ValidationErrorType.INSUFFICIENT_POKEMON,
                    reason = "Random Battle generated an empty team"
                ))
        }

        val config = getBlacklist(format)
        val errors = mutableListOf<ValidationError>()

        val minRequired = minTeamSize ?: format.getEffectiveTeamSize()
        if (team.size < minRequired) {
            val reason = LangService.getRaw(
                "validation_minimum_pokemon",
                "{validation_required_count}" to minRequired.toString(),
                "{battle_format}" to format.displayName,
                "{validation_current_count}" to team.size.toString()
            )
            return ValidationResult.failure(ValidationError(
                pokemon = null,
                type = ValidationErrorType.INSUFFICIENT_POKEMON,
                reason = reason
            ))
        }

        val normalizedBlacklistedMoves = config.moves.mapTo(HashSet(config.moves.size)) { normalizeBlacklistEntry(it) }
        val normalizedBlacklistedAbilities = config.abilities.mapTo(HashSet(config.abilities.size)) { normalizeBlacklistEntry(it) }
        val preset = ServiceLocator.seasonManager?.currentPreset
        val formatConfig = preset?.getFormat(format)

        for (pokemon in team) {
            validatePokemon(
                pokemon,
                config,
                normalizedBlacklistedMoves,
                normalizedBlacklistedAbilities,
                errors,
                formatConfig
            )
        }

        if (formatConfig?.speciesClause != false) {
            validateDuplicateSpecies(team, errors)
        }

        val maxDuplicateItems = formatConfig?.itemClause
        if (maxDuplicateItems != null) {
            validateItemClause(team, maxDuplicateItems, errors)
        }

        // Sleep handling: smogonSleepClause = full ban; limitSleepMoves = team-building limit of 1.
        if (formatConfig?.smogonSleepClause == true) {
            validateBanSleepMoves(team, errors)
        } else if (formatConfig?.limitSleepMoves == true) {
            validateSleepClause(team, errors)
        }

        validateLabelLimits(team, config.labelLimits, errors)

        validateRestrictedCount(
            team,
            formatConfig?.restrictedCount ?: 0,
            formatConfig?.restrictedPokemon ?: emptyList(),
            errors
        )

        validateSpecialFormat(team, config.specialFormat.type, config.specialFormat, errors)

        return if (errors.isEmpty()) ValidationResult.success() else ValidationResult.failure(errors)
    }

    private fun validatePokemon(
        pokemon: Pokemon,
        config: BlacklistConfig,
        normalizedBlacklistedMoves: Set<String>,
        normalizedBlacklistedAbilities: Set<String>,
        errors: MutableList<ValidationError>,
        formatConfig: com.gashi.cobbleranked.infrastructure.config.model.FormatConfig?
    ) {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name
        val allLabels = (pokemon.species.labels + pokemon.form.labels).distinct()

        if (isSpeciesBlacklisted(pokemon, config.pokemon)) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_SPECIES,
                "$speciesName is blacklisted"))
            return
        }

        val blacklistedLabel = allLabels.find { label ->
            config.labels.any { it.equals(label, ignoreCase = true) }
        }
        if (blacklistedLabel != null) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_LABEL,
                "$speciesName has blacklisted label: $blacklistedLabel"))
            return
        }

        val moveLegality = formatConfig?.moveLegality ?: MoveLegalityMode.DISABLED
        val learnset = pokemon.form.moves
        for (move in pokemon.moveSet.getMoves()) {
            val moveNormalized = normalizeMoveName(move.name)
            if (moveNormalized in normalizedBlacklistedMoves) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                    "$speciesName has blacklisted move: ${move.displayName.string}"))
            }
            if (formatConfig?.evasionClause == true && moveNormalized in EVASION_MOVES) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                    "$speciesName has evasion move: ${move.displayName.string} (evasion clause)"))
            }
            if (formatConfig?.ohkoClause == true && moveNormalized in OHKO_MOVES) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                    "$speciesName has OHKO move: ${move.displayName.string} (OHKO clause)"))
            }
            if (!isMoveLegal(move.template, learnset, moveLegality)) {
                errors.add(ValidationError(
                    pokemon,
                    ValidationErrorType.ILLEGAL_MOVE,
                    LangService.getRaw(
                        "validation_illegal_move",
                        "{pokemon}" to speciesName,
                        "{move}" to move.displayName.string
                    )
                ))
            }
        }

        val abilityNormalized = normalizeMoveName(pokemon.ability.name)
        if (abilityNormalized in normalizedBlacklistedAbilities) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ABILITY,
                "$speciesName has blacklisted ability: ${pokemon.ability.name}"))
        }

        val heldItem = pokemon.heldItem()
        if (!heldItem.isEmpty) {
            val matchedEntry = findMatchingItemEntry(heldItem, config.heldItems)
            if (matchedEntry != null) {
                val itemId = Registries.ITEM.getId(heldItem.item).toString()
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                    "$speciesName has blacklisted item: $itemId"))
            } else {
                val itemId = Registries.ITEM.getId(heldItem.item).toString()
                if (formatConfig != null) {
                    checkMegaShowdownGimmickItems(heldItem, itemId, pokemon, formatConfig, errors)
                }
            }
        }
    }

    private fun isMoveLegal(
        move: MoveTemplate,
        learnset: Learnset,
        mode: MoveLegalityMode,
    ): Boolean {
        return when (mode) {
            MoveLegalityMode.DISABLED -> true
            MoveLegalityMode.CURRENT -> LearnsetQuery.LEGAL.canLearn(move, learnset)
            MoveLegalityMode.CURRENT_AND_LEGACY ->
                LearnsetQuery.LEGAL.canLearn(move, learnset) ||
                    LearnsetQuery.LEGACY_MOVES.canLearn(move, learnset)
            MoveLegalityMode.ANY -> LearnsetQuery.ANY.canLearn(move, learnset)
        }
    }

    private fun checkMegaShowdownGimmickItems(
        heldItem: ItemStack,
        itemId: String,
        pokemon: Pokemon,
        formatConfig: com.gashi.cobbleranked.infrastructure.config.model.FormatConfig,
        errors: MutableList<ValidationError>
    ) {
        if (itemId.startsWith("cobblemon:")) {
            val itemName = itemId.substringAfter("cobblemon:")
            if (itemName == "key_stone" && !formatConfig.megaEvolution) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                    "${pokemon.species.name} has Key Stone but mega evolution is disabled"))
            }
            return
        }

        if (!itemId.startsWith("mega_showdown:")) return
        val itemName = itemId.substringAfter("mega_showdown:")

        val isMegaStone = itemName.endsWith("_ite") || itemName.endsWith("_stone") ||
            itemName == "keystone" || itemName == "mega_stone" ||
            itemName.startsWith("mega_bracelet") || itemName == "may_bracelet" ||
            itemName == "mega_ring" || itemName == "lysandre_ring" ||
            itemName.endsWith("_mega_cuff") || itemName.endsWith("_glove") ||
            itemName.endsWith("_glasses") || itemName.endsWith("_anchor") ||
            itemName.endsWith("_tiara")

        val isZCrystal = itemName.endsWith("_z") || itemName.startsWith("z_ring") ||
            itemName == "blank_z" || itemName.startsWith("sparkling_stone")

        val isDynamaxItem = itemName == "dynamax_band" || itemName.endsWith("_soup") ||
            itemName == "max_honey" || itemName == "dynamax_candy" || itemName == "wishing_star"

        val isTeraItem = itemName == "tera_orb" || itemName.endsWith("_tera_shard") ||
            itemName == "custom_tera_shard" || itemName.endsWith("_tera_pouch") ||
            itemName == "likos_pendant"

        val isOmniRing = itemName == "omni_ring"

        if (isMegaStone && !formatConfig.megaEvolution) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                "${pokemon.species.name} has Mega Stone/item but mega evolution is disabled: $itemId"))
        }
        if (isZCrystal && !formatConfig.zMoves) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                "${pokemon.species.name} has Z-Crystal/item but Z-moves are disabled: $itemId"))
        }
        if (isDynamaxItem && !formatConfig.dynamax) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                "${pokemon.species.name} has Dynamax item but dynamax is disabled: $itemId"))
        }
        if (isTeraItem && !formatConfig.terastallize) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                "${pokemon.species.name} has Tera item but terastallization is disabled: $itemId"))
        }
        if (isOmniRing && !(formatConfig.megaEvolution && formatConfig.zMoves && formatConfig.dynamax && formatConfig.terastallize)) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                "${pokemon.species.name} has OmniRing but some gimmicks are disabled: $itemId"))
        }
    }

    private fun findMatchingItemEntry(stack: ItemStack, entries: List<String>): String? {
        val itemId = Registries.ITEM.getId(stack.item).toString()

        for (entry in entries) {
            if (entry.startsWith("#")) {
                val tagId = entry.substring(1)
                val identifier = Identifier.tryParse(tagId) ?: continue
                val tagKey = TagKey.of(RegistryKeys.ITEM, identifier)
                if (stack.isIn(tagKey)) {
                    return entry
                }
            } else {
                if (entry.equals(itemId, ignoreCase = true)) {
                    return entry
                }
            }
        }
        return null
    }

    private fun isSpeciesBlacklisted(pokemon: Pokemon, blacklist: List<String>): Boolean {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name

        return blacklist.any { entry ->
            val normalized = normalizeBlacklistEntry(entry)
            val pokemonNormalized = normalizeSpeciesName(speciesName)
            val pokemonWithForm = normalizeSpeciesName("$speciesName-$formName")

            if (normalized == pokemonNormalized) return@any true
            if (normalized == pokemonWithForm) return@any true

            if (entry.contains("-") && !isSpecialColonPokemon(entry)) {
                val parts = entry.split("-", limit = 2)
                if (parts.size == 2) {
                    val (name, formOrAspect) = parts
                    if (!normalizeSpeciesName(name).equals(pokemonNormalized, ignoreCase = true)) return@any false

                    val normalizedForm = normalizeSpeciesName(formOrAspect)
                    val isDefaultForm = normalizedForm in DEFAULT_FORM_NAMES
                    val pokemonIsBaseForm = normalizeSpeciesName(formName) in DEFAULT_FORM_NAMES

                    return@any normalizeSpeciesName(formName).equals(normalizedForm, ignoreCase = true) ||
                        (isDefaultForm && pokemonIsBaseForm) ||
                        pokemon.aspects.any {
                            val normalizedAspect = normalizeSpeciesName(it)
                            normalizedAspect.equals(normalizedForm, ignoreCase = true) ||
                                normalizedAspect.contains(normalizedForm)
                        }
                }
            }

            false
        }
    }

    private fun normalizeSpeciesName(name: String): String {
        return name.lowercase().replace(NON_ALPHANUMERIC, "")
    }

    private fun normalizeBlacklistEntry(entry: String): String {
        return entry.lowercase().replace(NON_ALPHANUMERIC, "")
    }

    // Detect names like "Type: Null" so the "-" based form split doesn't mis-parse them.
    private fun isSpecialColonPokemon(entry: String): Boolean {
        val normalized = entry.lowercase().replace(" ", "")
        return normalized.startsWith("type:") || normalized == "typenull" || normalized == "type:null"
    }

    private fun validateDuplicateSpecies(team: List<Pokemon>, errors: MutableList<ValidationError>) {
        val dexCounts = team.groupingBy { it.species.nationalPokedexNumber }.eachCount()
        for ((dexNum, count) in dexCounts) {
            if (count > 1) {
                val pokemon = team.first { it.species.nationalPokedexNumber == dexNum }
                errors.add(ValidationError(pokemon, ValidationErrorType.DUPLICATE_SPECIES,
                    "Duplicate Pokemon: ${pokemon.species.name} (#$dexNum)"))
                break
            }
        }
    }

    private fun validateItemClause(team: List<Pokemon>, maxDuplicates: Int, errors: MutableList<ValidationError>) {
        if (maxDuplicates <= 0) return

        val itemCounts = mutableMapOf<String, Int>()
        for (pokemon in team) {
            val heldItem = pokemon.heldItem()
            if (!heldItem.isEmpty) {
                val itemId = Registries.ITEM.getId(heldItem.item).toString()
                itemCounts[itemId] = itemCounts.getOrDefault(itemId, 0) + 1
            }
        }

        for ((itemId, count) in itemCounts) {
            if (count > maxDuplicates) {
                val pokemon = team.first {
                    val held = it.heldItem()
                    !held.isEmpty && Registries.ITEM.getId(held.item).toString() == itemId
                }
                errors.add(ValidationError(pokemon, ValidationErrorType.DUPLICATE_ITEM,
                    "Item clause violation: $itemId held by $count Pokemon (max: $maxDuplicates)"))
                break
            }
        }
    }

    private fun validateSleepClause(team: List<Pokemon>, errors: MutableList<ValidationError>) {
        var sleepMoveCount = 0
        var lastSleepPokemon: Pokemon? = null

        for (pokemon in team) {
            for (move in pokemon.moveSet.getMoves()) {
                val moveNormalized = normalizeMoveName(move.name)
                if (moveNormalized in SLEEP_MOVES) {
                    sleepMoveCount++
                    lastSleepPokemon = pokemon
                    if (sleepMoveCount > 1) {
                        errors.add(ValidationError(lastSleepPokemon, ValidationErrorType.BLACKLISTED_MOVE,
                            "Sleep clause violation: Multiple sleep-inducing moves on team (${move.displayName.string})"))
                        return
                    }
                }
            }
        }
    }

    private fun validateBanSleepMoves(team: List<Pokemon>, errors: MutableList<ValidationError>) {
        for (pokemon in team) {
            for (move in pokemon.moveSet.getMoves()) {
                val moveNormalized = normalizeMoveName(move.name)
                if (moveNormalized in SLEEP_MOVES) {
                    errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                        "Smogon Sleep Clause: Sleep-inducing moves are banned (${move.displayName.string})"))
                    return
                }
            }
        }
    }

    private fun validateLabelLimits(team: List<Pokemon>, limits: Map<String, Int>, errors: MutableList<ValidationError>) {
        val normalizedLimits = limits.mapKeys { it.key.lowercase() }

        val labelCounts = mutableMapOf<String, Int>()
        for (pokemon in team) {
            val allLabels = (pokemon.species.labels + pokemon.form.labels).distinct()
            for (label in allLabels) {
                val labelLower = label.lowercase()
                if (normalizedLimits.containsKey(labelLower)) {
                    labelCounts[labelLower] = labelCounts.getOrDefault(labelLower, 0) + 1
                }
            }
        }

        for ((label, limit) in normalizedLimits) {
            val count = labelCounts.getOrDefault(label, 0)
            if (count > limit) {
                errors.add(ValidationError(null, ValidationErrorType.LABEL_LIMIT_EXCEEDED,
                    "Too many '$label' Pokemon: $count (max: $limit)"))
                break
            }
        }
    }

    // restrictedCount: -1 = no limit, 0 = ban all, positive = max from restrictedPokemon.
    private fun validateRestrictedCount(
        team: List<Pokemon>,
        restrictedCount: Int,
        restrictedPokemon: List<String>,
        errors: MutableList<ValidationError>
    ) {
        if (restrictedCount < 0) return
        if (restrictedPokemon.isEmpty()) return

        val restrictedOnTeam = team.filter { isSpeciesInRestrictedList(it, restrictedPokemon) }
        if (restrictedOnTeam.size > restrictedCount) {
            errors.add(ValidationError(null, ValidationErrorType.LABEL_LIMIT_EXCEEDED,
                "Too many restricted Pokemon: ${restrictedOnTeam.joinToString(", ") { it.species.name }} (${restrictedOnTeam.size}, max: $restrictedCount)"))
        }
    }

    private fun isSpeciesInRestrictedList(pokemon: Pokemon, restrictedList: List<String>): Boolean {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name

        return restrictedList.any { entry ->
            val normalized = normalizeBlacklistEntry(entry)
            val pokemonNormalized = normalizeSpeciesName(speciesName)
            val pokemonWithForm = normalizeSpeciesName("$speciesName-$formName")

            if (normalized == pokemonNormalized) return@any true
            if (normalized == pokemonWithForm) return@any true

            if (entry.contains("-") && !isSpecialColonPokemon(entry)) {
                val parts = entry.split("-", limit = 2)
                if (parts.size == 2) {
                    val (name, formOrAspect) = parts
                    if (!normalizeSpeciesName(name).equals(pokemonNormalized, ignoreCase = true)) return@any false

                    val normalizedForm = normalizeSpeciesName(formOrAspect)
                    val isDefaultForm = normalizedForm in DEFAULT_FORM_NAMES
                    val pokemonIsBaseForm = normalizeSpeciesName(formName) in DEFAULT_FORM_NAMES

                    return@any normalizeSpeciesName(formName).equals(normalizedForm, ignoreCase = true) ||
                        (isDefaultForm && pokemonIsBaseForm) ||
                        pokemon.aspects.any {
                            val normalizedAspect = normalizeSpeciesName(it)
                            normalizedAspect.equals(normalizedForm, ignoreCase = true) ||
                                normalizedAspect.contains(normalizedForm)
                        }
                }
            }

            false
        }
    }

    private fun validateSpecialFormat(
        team: List<Pokemon>,
        type: SpecialFormatType,
        config: com.gashi.cobbleranked.infrastructure.config.model.SpecialFormatConfig,
        errors: MutableList<ValidationError>
    ) {
        if (!config.enabled || type == SpecialFormatType.NONE) return

        val error: String? = when (type) {
            SpecialFormatType.BABY_CUP -> validateBabyCup(team)
            SpecialFormatType.LITTLE_CUP -> validateLittleCup(team)
            SpecialFormatType.MONOTYPE -> validateMonotype(team)
            SpecialFormatType.SHINY_ONLY -> validateShinyOnly(team)
            SpecialFormatType.DEX_RANGE -> validateDexRange(team, config.dexRangeMin, config.dexRangeMax)
            SpecialFormatType.NFE -> validateNfe(team)
            SpecialFormatType.NONE -> null
        }

        if (error != null) {
            errors.add(ValidationError(null, ValidationErrorType.FORMAT_VIOLATION, error))
        }
    }

    private fun validateBabyCup(team: List<Pokemon>): String? {
        for (pokemon in team) {
            if (pokemon.species.preEvolution != null) {
                return "${pokemon.species.name} has a pre-evolution (Baby Cup: only base forms)"
            }
            if (pokemon.form.evolutions.isEmpty()) {
                return "${pokemon.species.name} cannot evolve (Baby Cup: evolution required)"
            }
        }
        return null
    }

    private fun validateLittleCup(team: List<Pokemon>): String? {
        for (pokemon in team) {
            if (pokemon.species.preEvolution != null) {
                return "${pokemon.species.name} is not a base form (Little Cup)"
            }
        }
        return null
    }

    private fun validateMonotype(team: List<Pokemon>): String? {
        if (team.size <= 1) return null

        val commonTypes = team.map { getTypes(it) }.reduce { a, b -> a intersect b }
        if (commonTypes.isEmpty()) {
            return "Team is not monotype (no common type across all members)"
        }
        return null
    }

    private fun validateShinyOnly(team: List<Pokemon>): String? {
        for (pokemon in team) {
            if (!pokemon.shiny) {
                return "${pokemon.species.name} is not shiny (Shiny Only format)"
            }
        }
        return null
    }

    private fun validateDexRange(team: List<Pokemon>, min: Int, max: Int): String? {
        for (pokemon in team) {
            val dex = pokemon.species.nationalPokedexNumber
            if (dex !in min..max) {
                return "${pokemon.species.name} (#$dex) outside range #$min-#$max"
            }
        }
        return null
    }

    private fun validateNfe(team: List<Pokemon>): String? {
        for (pokemon in team) {
            if (pokemon.form.evolutions.isEmpty()) {
                return "${pokemon.species.name} is fully evolved (NFE: must be able to evolve)"
            }
        }
        return null
    }

    private fun getTypes(pokemon: Pokemon): Set<String> {
        val types = mutableSetOf(pokemon.primaryType.name.lowercase())
        pokemon.secondaryType?.let { types.add(it.name.lowercase()) }
        return types
    }

    fun getBlacklist(format: BattleFormat): BlacklistConfig {
        val seasonManager = ServiceLocator.seasonManager ?: return BlacklistConfig()
        return seasonManager.currentPreset.getFormat(format).blacklist
    }
}
