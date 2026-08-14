package com.gashi.cobbleranked.feature.randombattle

import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.pokemon.Species
import com.cobblemon.mod.common.pokemon.FormData
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

object ShowdownNameResolver {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Randbats")
    private val byShowdownId = ConcurrentHashMap<String, Pair<Species, FormData>>()

    private val REGIONAL_FORM_PREFIX = mapOf(
        "alola" to "alolan",
        "galar" to "galarian",
        "hisui" to "hisuian",
        "paldea" to "paldean"
    )

    data class Resolved(val species: Species, val form: FormData)

    fun build() {
        byShowdownId.clear()
        for (species in PokemonSpecies.species) {
            // Base form is keyed by the bare species showdownId (standardForm.formOnlyShowdownId() is "normal").
            val formsToIndex = species.forms.ifEmpty { listOf(species.standardForm) }
            for (form in formsToIndex) {
                val baseId = strip(species.showdownId())
                if (form == species.standardForm) {
                    byShowdownId[baseId] = species to form
                } else {
                    val formId = form.formOnlyShowdownId()
                    // Cobblemon form id: "ninetalesalola".
                    byShowdownId[strip(baseId + formId)] = species to form
                    // Showdown/randbats form id: "alolanninetales".
                    val prefix = REGIONAL_FORM_PREFIX[formId.lowercase()]
                    if (prefix != null) {
                        byShowdownId[strip(prefix + baseId)] = species to form
                    }
                }
            }
        }
        logger.info("ShowdownNameResolver built: ${byShowdownId.size} species+form entries")
    }

    fun resolve(showdownId: String): Resolved? {
        val key = strip(showdownId)
        val pair = byShowdownId[key] ?: return null
        return Resolved(pair.first, pair.second)
    }

    fun speciesIdFor(species: Species): String = strip(species.showdownId())

    // Same normalisation the sets files go through, so config-written names match the index.
    fun normalize(name: String): String = strip(name)

    // Validates that every randbats species id resolves; logs the missing ones for tuning.
    fun validateAndReport(setsFile: String, needed: Set<String>): Set<String> {
        val missing = needed.filter { resolve(it) == null }.sorted()
        if (missing.isNotEmpty()) {
            logger.warn("[Randbats] $setsFile: ${missing.size} species did not resolve to a Cobblemon species+form: ${missing.joinToString(",") { it }}")
        } else {
            logger.info("[Randbats] $setsFile: all ${needed.size} randbats species resolved successfully")
        }
        return missing.toSet()
    }

    private fun strip(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")
}
