package com.gashi.cobbleranked.feature.validation

import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.BlacklistConfig
import com.gashi.cobbleranked.infrastructure.config.model.SpecialFormatType
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.item.ItemStack
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKeys
import net.minecraft.registry.tag.TagKey
import net.minecraft.util.Identifier

/**
 * Validates Pokemon teams against format-specific blacklist rules.
 */
object TeamValidator {

    private val EVASION_MOVES = setOf("doubleteam", "minimize")
    private val OHKO_MOVES = setOf("sheercold", "fissure", "guillotine", "horndrill")
    private val DEFAULT_FORM_NAMES = setOf("normal", "standard", "default", "base", "incarnate", "altered", "ordinary", "land", "avaricious", "hero")

    private fun normalizeMoveName(name: String): String {
        return name.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    /**
     * Validate a team for a specific battle format.
     */
    fun validate(team: List<Pokemon>, format: BattleFormat, minTeamSize: Int? = null): ValidationResult {
        val config = getBlacklist(format)
        val errors = mutableListOf<ValidationError>()

        val minRequired = minTeamSize ?: format.getEffectiveTeamSize()
        if (team.size < minRequired) {
            val reason = LangService.getColored(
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

        val preset = ServiceLocator.seasonManager?.currentPreset
        val formatConfig = preset?.getFormat(format)

        for (pokemon in team) {
            validatePokemon(pokemon, config, errors, formatConfig)
        }

        if (formatConfig?.speciesClause != false) {
            validateDuplicateSpecies(team, errors)
        }

        val maxDuplicateItems = formatConfig?.itemClause
        if (maxDuplicateItems != null) {
            validateItemClause(team, maxDuplicateItems, errors)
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

    private fun validatePokemon(pokemon: Pokemon, config: BlacklistConfig, errors: MutableList<ValidationError>, formatConfig: com.gashi.cobbleranked.infrastructure.config.model.FormatConfig?) {
        val speciesName = pokemon.species.name
        val formName = pokemon.form.name
        val allLabels = (pokemon.species.labels + pokemon.form.labels).distinct()

        if (isSpeciesBlacklisted(pokemon, config.pokemon)) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_SPECIES,
                LangService.getColored("validation_blacklisted_species", "{pokemon}" to speciesName)))
            return
        }

        val blacklistedLabel = allLabels.find { label ->
            config.labels.any { it.equals(label, ignoreCase = true) }
        }
        if (blacklistedLabel != null) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_LABEL,
                LangService.getColored("validation_blacklisted_label", "{pokemon}" to speciesName, "{label}" to blacklistedLabel)))
            return
        }

        for (move in pokemon.moveSet.getMoves()) {
            val moveNormalized = normalizeMoveName(move.name)
            if (config.moves.any { normalizeBlacklistEntry(it) == moveNormalized }) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                    LangService.getColored("validation_blacklisted_move", "{pokemon}" to speciesName, "{move}" to move.displayName.string)))
            }
        }

        if (formatConfig?.evasionClause == true) {
            for (move in pokemon.moveSet.getMoves()) {
                val moveNormalized = normalizeMoveName(move.name)
                if (moveNormalized in EVASION_MOVES) {
                    errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                        LangService.getColored("validation_evasion_move", "{pokemon}" to speciesName, "{move}" to move.displayName.string)))
                }
            }
        }

        if (formatConfig?.ohkoClause == true) {
            for (move in pokemon.moveSet.getMoves()) {
                val moveNormalized = normalizeMoveName(move.name)
                if (moveNormalized in OHKO_MOVES) {
                    errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_MOVE,
                        LangService.getColored("validation_ohko_move", "{pokemon}" to speciesName, "{move}" to move.displayName.string)))
                }
            }
        }

        // 2.2.3 (Codex, ticket #0035): a Pokémon mega evolved outside battle carries its mega ability now, but it enters
        // the battle with GenesisForms' saved base ability (GimmickSanitizer puts it back on the clone), so both count
        // 2.2.5 (Codex): read-only (this can run off the server thread): a saved base ability left pending on a Pokémon
        // already back in its base form, or a mega kept by a forced battle aspect (its clone could not get its base
        // ability back), refuse the team; GenesisForms fixes both at the next join
        if (com.gashi.cobbleranked.integration.cobblemon.GimmickSanitizer.necesitaReentrar(pokemon)) {
            errors.add(ValidationError(pokemon, ValidationErrorType.FORMAT_VIOLATION,
                "§c$speciesName tiene pendiente volver a su habilidad o forma normal. Vuelve a entrar al servidor e inténtalo de nuevo."))
        }
        // 2.2.9 (Codex): a Pokémon mega evolved outside battle enters with its BASE ability (the copy is taken out of its
        // mega), so its temporary mega ability is not checked: only the copy's (below, server thread; else the adapter)
        val esMega = try {
            pokemon.features.any { it.name.equals("mega_evolution", ignoreCase = true) }
        } catch (_: Throwable) {
            false
        }
        val habilidades = if (esMega) linkedSetOf<String>() else linkedSetOf(pokemon.ability.name)
        // 2.2.8 (Codex): on the server thread, the ability the battle copy will REALLY have (a throwaway clone out of its
        // mega, exactly as GimmickSanitizer does: GenesisForms may land on another form's slot, so the saved name alone
        // could refuse a team for an ability it will never have). The clone is always made on the server thread; the battle
        // adapter checks the final copies on the server thread right before the battle anyway.
        // 2.2.11 (Codex): off the server thread (the chest menus validate from a coroutine) the simulation is asked to the
        // server thread and waited for (at most 2 s); no answer = refused, never queued unchecked
        val srv = ServiceLocator.server
        if (esMega && srv != null) {
            val final = if (srv.isOnThread) {
                com.gashi.cobbleranked.integration.cobblemon.GimmickSanitizer.simulaCopia(pokemon)
            } else try {
                srv.submit(java.util.function.Supplier {
                    com.gashi.cobbleranked.integration.cobblemon.GimmickSanitizer.simulaCopia(pokemon)
                }).get(2, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Throwable) {
                errors.add(ValidationError(pokemon, ValidationErrorType.FORMAT_VIOLATION,
                    "§c$speciesName: no se pudo comprobar su habilidad ahora mismo. Inténtalo de nuevo."))
                null
            }
            if (final != null) {
                habilidades += final.habilidad
                if (final.pendiente) {
                    errors.add(ValidationError(pokemon, ValidationErrorType.FORMAT_VIOLATION,
                        "§c$speciesName tiene pendiente volver a su habilidad o forma normal. Vuelve a entrar al servidor e inténtalo de nuevo."))
                }
            }
        }
        for (habilidad in habilidades) {
            val abilityNormalized = normalizeMoveName(habilidad)
            if (config.abilities.any { normalizeBlacklistEntry(it) == abilityNormalized }) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ABILITY,
                    LangService.getColored("validation_blacklisted_ability", "{pokemon}" to speciesName, "{ability}" to habilidad)))
                break
            }
        }

        val heldItem = pokemon.heldItem()
        if (!heldItem.isEmpty) {
            val matchedEntry = findMatchingItemEntry(heldItem, config.heldItems)
            if (matchedEntry != null) {
                errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                    LangService.getColored("validation_blacklisted_item", "{pokemon}" to speciesName, "{item}" to heldItem.name.string)))
            } else {
                val itemId = Registries.ITEM.getId(heldItem.item).toString()
                if (formatConfig != null) {
                    checkGimmickItems(heldItem, itemId, pokemon, formatConfig, errors)
                }
            }
        }
    }

    /**
     * Check held gimmick items (cobblemon / mega_showdown / genesisforms namespaces)
     * against the format's mechanics toggles (megaEvolution / zMoves / dynamax / terastallize).
     */
    private fun checkGimmickItems(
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
                    LangService.getColored("validation_keystone_disabled", "{pokemon}" to pokemon.species.name)))
            }
            return
        }

        if (itemId.startsWith("genesisforms:")) {
            checkGenesisFormsGimmick(heldItem, itemId.substringAfter("genesisforms:"), pokemon, formatConfig, errors)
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

        val itemDisplay = heldItem.name.string
        if (isMegaStone && !formatConfig.megaEvolution) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_mega_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isZCrystal && !formatConfig.zMoves) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_zmove_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isDynamaxItem && !formatConfig.dynamax) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_dynamax_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isTeraItem && !formatConfig.terastallize) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_tera_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isOmniRing && !(formatConfig.megaEvolution && formatConfig.zMoves && formatConfig.dynamax && formatConfig.terastallize)) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_omniring_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
    }

    /**
     * Classify and gate a GenesisForms (`genesisforms:`) held item against the mechanics
     * toggles. GenesisForms uses a HYPHEN-based naming convention (verified against the mod's
     * 242 item models) that differs from mega_showdown's underscore style, so it needs its own
     * classifier:
     *   - Mega stones : end in "ite" (venusaurite) plus the X/Y/Z mega variants
     *                   "ite-x"/"ite-y"/"ite-z" (charizardite-x, mewtwonite-y, absolite-z,
     *                   garchompite-z, lucarionite-z). `meteorite` is the ONLY "ite" item that
     *                   is not a mega (Deoxys form item) and is excluded.
     *   - Mega devices: key_stone, mega_ring, mega_bracelet, mega_cuff, mega_charm.
     *   - Z-Crystals  : end in "ium-z" (buginium-z … ultranecrozium-z). The "ite-z" mega
     *                   variants do NOT end in "ium-z", so they are correctly excluded here.
     *   - Z devices   : z_ring, z_power_ring, sparkling_stone.
     *   - Dynamax     : dynamax_band, dynamax_candy, max_honey, max_soup, max_mushrooms,
     *                   wishing_star.
     *   - Tera        : tera_orb and every "<type>_tera_shard".
     * Every other GenesisForms item (Arceus plates, Silvally memories, Genesect drives,
     * form-change items, etc.) is intentionally left untouched.
     */
    private fun checkGenesisFormsGimmick(
        heldItem: ItemStack,
        itemName: String,
        pokemon: Pokemon,
        formatConfig: com.gashi.cobbleranked.infrastructure.config.model.FormatConfig,
        errors: MutableList<ValidationError>
    ) {
        val itemDisplay = heldItem.name.string
        val megaDevices = setOf("key_stone", "mega_ring", "mega_bracelet", "mega_cuff", "mega_charm")
        val zDevices = setOf("z_ring", "z_power_ring", "sparkling_stone")
        val dynamaxItems = setOf("dynamax_band", "dynamax_candy", "max_honey", "max_soup", "max_mushrooms", "wishing_star")

        val isMegaStone = itemName != "meteorite" && (itemName.endsWith("ite") ||
            itemName.endsWith("ite-x") || itemName.endsWith("ite-y") || itemName.endsWith("ite-z"))
        val isMega = isMegaStone || itemName in megaDevices
        val isZCrystal = itemName.endsWith("ium-z") || itemName in zDevices
        val isDynamax = itemName in dynamaxItems
        val isTera = itemName == "tera_orb" || itemName.endsWith("_tera_shard")

        if (isMega && !formatConfig.megaEvolution) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_mega_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isZCrystal && !formatConfig.zMoves) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_zmove_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isDynamax && !formatConfig.dynamax) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_dynamax_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
        if (isTera && !formatConfig.terastallize) {
            errors.add(ValidationError(pokemon, ValidationErrorType.BLACKLISTED_ITEM,
                LangService.getColored("validation_tera_disabled", "{pokemon}" to pokemon.species.name, "{item}" to itemDisplay)))
        }
    }

    /**
     * Check if an item matches any entry in the list.
     */
    private fun findMatchingItemEntry(stack: ItemStack, entries: List<String>): String? {
        val itemId = Registries.ITEM.getId(stack.item).toString()
        // FIX (audit D2): also compare a normalized form so admins can write
        // "Ultranecrozium-Z" or "ultranecrozium_z" interchangeably for the canonical
        // "genesisforms:ultranecrozium-z". Hyphen vs underscore vs case all collapse.
        val itemIdNorm = normalizeItemId(itemId)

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
                // Normalized fallback — strip hyphens/underscores/spaces, lowercase.
                if (normalizeItemId(entry) == itemIdNorm) {
                    return entry
                }
            }
        }
        return null
    }

    /**
     * Normalise an item identifier so that `genesisforms:ultranecrozium-z`,
     * `genesisforms:ultranecrozium_z` and even `Ultranecrozium-Z` (no namespace) all
     * collapse to the same comparison key. Strips namespace, separators, and case.
     */
    private fun normalizeItemId(raw: String): String {
        val withoutNamespace = if (":" in raw) raw.substringAfter(":") else raw
        return withoutNamespace.lowercase().replace(Regex("[^a-z0-9]"), "")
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

    /**
     * Normalize species/form names by removing special characters (%, :, spaces) and lowercasing.
     * This handles: "Type: Null" -> "typenull", "Zygarde-10%" -> "zygarde10"
     */
    private fun normalizeSpeciesName(name: String): String {
        return name.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    /**
     * Normalize blacklist entry the same way as species names.
     */
    private fun normalizeBlacklistEntry(entry: String): String {
        return entry.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    /**
     * Check if entry is a Pokemon with colon in its name (Type: Null).
     */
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

    private fun validateLabelLimits(team: List<Pokemon>, limits: Map<String, Int>, errors: MutableList<ValidationError>) {
        if (limits.isEmpty()) return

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

    /**
     * Validate team doesn't exceed restricted Pokemon count.
     */
    private fun validateRestrictedCount(
        team: List<Pokemon>,
        restrictedCount: Int,
        restrictedPokemon: List<String>,
        errors: MutableList<ValidationError>
    ) {
        if (restrictedCount <= 0) return

        if (restrictedPokemon.isEmpty()) return

        val restrictedOnTeam = team.filter { isSpeciesInRestrictedList(it, restrictedPokemon) }
        if (restrictedOnTeam.size > restrictedCount) {
            errors.add(ValidationError(null, ValidationErrorType.LABEL_LIMIT_EXCEEDED,
                "Too many restricted Pokemon: ${restrictedOnTeam.joinToString(", ") { it.species.name }} (${restrictedOnTeam.size}, max: $restrictedCount)"))
        }
    }

    /**
     * Check if a Pokemon species is in the restricted list.
     */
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

    // Special format validators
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

        val firstTypes = getTypes(team[0])
        for (pokemon in team.drop(1)) {
            val types = getTypes(pokemon)
            if (firstTypes.intersect(types).isEmpty()) {
                return "Team is not monotype (${pokemon.species.name} breaks type requirement)"
            }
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

    /**
     * Get blacklist for format from season preset.
     */
    /** 2.2.7: whether this Pokémon's CURRENT ability is banned in the format (used on the final battle copies). */
    fun habilidadProhibida(pokemon: Pokemon, format: BattleFormat): Boolean {
        val n = normalizeMoveName(pokemon.ability.name)
        return getBlacklist(format).abilities.any { normalizeBlacklistEntry(it) == n }
    }

    fun getBlacklist(format: BattleFormat): BlacklistConfig {
        val seasonManager = ServiceLocator.seasonManager ?: return BlacklistConfig()
        return seasonManager.currentPreset.getFormat(format).blacklist
    }
}
