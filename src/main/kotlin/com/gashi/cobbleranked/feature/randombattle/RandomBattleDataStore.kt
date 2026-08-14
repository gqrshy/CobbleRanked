package com.gashi.cobbleranked.feature.randombattle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.util.Random

// A randbats set for one species; ability/item/move/tera are pools (compact format -> single-element pools).
data class RandbatsSet(
    val level: Int,
    val abilities: List<String>,
    val items: List<String>,
    val moves: List<String>,
    val teraTypes: List<String>,
    val weight: Int
) {
    fun pickAbility(rng: Random): String = abilities[rng.nextInt(abilities.size)]
    fun pickItem(rng: Random): String = if (items.isEmpty()) "" else items[rng.nextInt(items.size)]
    fun pickTera(rng: Random): String = if (teraTypes.isEmpty()) "" else teraTypes[rng.nextInt(teraTypes.size)]
    fun pickMoves(rng: Random): List<String> =
        if (moves.size <= 4) moves else moves.shuffled(rng).take(4)
}

object RandomBattleDataStore {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Randbats")
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var datasets: Map<String, Map<String, List<RandbatsSet>>> = emptyMap()

    // Auto-detects: a `roles` key means options/roles format, otherwise compact weighted.
    private fun parse(rawJson: String): Map<String, List<RandbatsSet>> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        if (root.isEmpty()) return emptyMap()
        val firstValue = root.entries.first().value
        val isOptions = firstValue is JsonObject && (firstValue as JsonObject)["roles"] != null
        return if (isOptions) parseOptions(root) else parseCompact(root)
    }

    private fun parseOptions(root: JsonObject): Map<String, List<RandbatsSet>> {
        val parsed = HashMap<String, List<RandbatsSet>>(root.size)
        for ((speciesDisplay, speciesNode) in root) {
            val speciesObj = speciesNode as? JsonObject ?: continue
            val species = strip(speciesDisplay)
            val level = speciesObj["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: continue
            val roles = speciesObj["roles"]?.jsonObject ?: continue
            val list = mutableListOf<RandbatsSet>()
            for ((_, roleNode) in roles) {
                val role = roleNode as? JsonObject ?: continue
                val abilities = role.stringPool("abilities")
                val items = role.stringPool("items")
                val teraTypes = role.stringPool("teraTypes")
                val moves = role.stringPool("moves")
                if (abilities.isEmpty() || moves.isEmpty()) continue
                list.add(RandbatsSet(level, abilities, items, moves, teraTypes, weight = 1))
            }
            if (list.isNotEmpty()) parsed[species] = list
        }
        return parsed
    }

    // compact weighted: key = "level,item,ability,m1,...,mN,tera", value = weight.
    private fun parseCompact(root: JsonObject): Map<String, List<RandbatsSet>> {
        val parsed = HashMap<String, List<RandbatsSet>>(root.size)
        for ((species, entries) in root) {
            val entriesObj = entries as? JsonObject ?: continue
            val list = mutableListOf<RandbatsSet>()
            for ((key, weightNode) in entriesObj) {
                val parts = key.split(",")
                if (parts.size < 5) continue
                val level = parts[0].toIntOrNull() ?: continue
                val item = parts[1]
                val ability = parts[2]
                val tera = parts.last()
                val moves = parts.subList(3, parts.size - 1)
                val weight = weightNode.jsonPrimitive.content.toIntOrNull() ?: 1
                list.add(RandbatsSet(level, listOf(ability), listOf(item), moves, listOf(tera), weight))
            }
            if (list.isNotEmpty()) parsed[species] = list
        }
        return parsed
    }

    private fun JsonObject.stringPool(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { runCatching { strip(it.jsonPrimitive.content) }.getOrNull() } ?: emptyList()

    private fun strip(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    // Returns false (and inserts nothing) if the document plus auto-generated sets amount to 0 species.
    // Requires ShowdownNameResolver to be built already: auto-generated sets resolve species through it.
    @Synchronized
    fun load(setsFile: String, rawJson: String): Boolean {
        val parsed = parse(rawJson)
        val merged = parsed + AutoSetGenerator.generate(parsed.keys)
        if (merged.isEmpty()) {
            logger.warn("[Randbats] '$setsFile' parsed to 0 species; not loading")
            return false
        }
        datasets = datasets + (setsFile to merged)
        logger.info("Loaded randbats '$setsFile': ${merged.size} species (${merged.values.sumOf { it.size }} sets)")
        return true
    }

    fun loadAndResolve(setsFile: String, rawJson: String): Boolean {
        ShowdownNameResolver.build()
        if (!load(setsFile, rawJson)) return false
        ShowdownNameResolver.validateAndReport(setsFile, species(setsFile))
        return true
    }

    fun initialize(setsFile: String, resourcePath: String) {
        val stream = RandomBattleDataStore::class.java.getResourceAsStream(resourcePath)
        if (stream == null) {
            logger.error("Randbats data not found on classpath: $resourcePath")
            return
        }
        val raw = stream.bufferedReader().use { it.readText() }
        loadAndResolve(setsFile, raw)
    }

    fun isReady(setsFile: String): Boolean = datasets.containsKey(setsFile)

    fun species(setsFile: String): Set<String> = datasets[setsFile]?.keys ?: emptySet()

    fun totalWeight(setsFile: String, species: String): Int =
        datasets[setsFile]?.get(species)?.sumOf { it.weight } ?: 0

    fun pick(setsFile: String, species: String, rng: Random): RandbatsSet? {
        val list = datasets[setsFile]?.get(species) ?: return null
        val total = list.sumOf { it.weight }
        if (total <= 0) return list.first()
        var roll = rng.nextInt(total)
        for (entry in list) {
            roll -= entry.weight
            if (roll < 0) return entry
        }
        return list.last()
    }
}
