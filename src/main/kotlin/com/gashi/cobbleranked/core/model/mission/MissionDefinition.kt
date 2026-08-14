package com.gashi.cobbleranked.core.model.mission

import kotlinx.serialization.Serializable

// Which match types advance a mission. Set globally in missions.yaml, overridable per mission.
@Serializable
enum class MissionMatchType {
    CASUAL,
    RANKED,
    ANY;

    fun accepts(isRanked: Boolean): Boolean = when (this) {
        CASUAL -> !isRanked
        RANKED -> isRanked
        ANY -> true
    }

    companion object {
        fun parse(raw: String?): MissionMatchType? =
            raw?.let { value -> entries.firstOrNull { it.name.equals(value, ignoreCase = true) } }
    }
}

@Serializable
data class MissionDefinition(
    val id: String,
    val type: MissionType,
    val targetValue: Int,
    val displayName: String,
    val description: List<String>,
    val rewards: List<String>,
    val parameters: MissionParameters = MissionParameters(),
    val chance: Int = 100,
    val preventCheating: Boolean = true,
    val displayItem: DisplayItemConfig? = null,
    // null = fall back to the global matchType in missions.yaml.
    val matchType: MissionMatchType? = null
)

@Serializable
data class MissionEntry(
    val title: String,
    val trigger: String,
    val required: Int = 1,
    val rewards: List<String> = emptyList(),
    val types: List<String> = emptyList(),
    val format: String? = null,
    val minDefeated: Int = 1,
    val generations: List<Int> = emptyList(),
    val evolution: String? = null,
    val requireWin: Boolean = false,
    val description: List<String> = emptyList(),
    val chance: Int = 100,
    val preventCheating: Boolean = true,
    val displayItem: DisplayItemConfig? = null,
    val matchType: String? = null
) {
    fun toDefinition(prefix: String, key: String): MissionDefinition {
        val type = when (trigger.uppercase()) {
            "WIN" -> MissionType.WIN_COUNT
            "PLAY" -> MissionType.MATCH_COUNT
            "STREAK" -> MissionType.WIN_STREAK
            "USE_TYPE" -> MissionType.POKEMON_TYPE_USAGE
            "FORMAT" -> MissionType.FORMAT_PARTICIPATION
            "DEFEAT" -> MissionType.POKEMON_DEFEATED
            "GENERATION" -> MissionType.GENERATION_USAGE
            "EVOLUTION" -> MissionType.EVOLUTION_STAGE
            else -> MissionType.MATCH_COUNT
        }
        return MissionDefinition(
            id = key,
            type = type,
            targetValue = required,
            displayName = title,
            description = description.ifEmpty { listOf(title) },
            rewards = rewards,
            parameters = MissionParameters(
                pokemonTypes = types,
                format = format,
                generations = generations,
                evolutionStage = evolution,
                minDefeated = minDefeated,
                requireWin = requireWin
            ),
            chance = chance,
            preventCheating = preventCheating,
            displayItem = displayItem,
            matchType = MissionMatchType.parse(matchType)
        )
    }
}

@Serializable
data class MissionParameters(
    val pokemonTypes: List<String> = emptyList(),
    val format: String? = null,
    val generations: List<Int> = emptyList(),
    val evolutionStage: String? = null,
    val minDefeated: Int = 1,
    val requireWin: Boolean = false
)

enum class MilestoneType {
    MATCHES,
    WINS,
    ELO
}
