package com.gashi.cobbleranked.core.model.mission

import kotlinx.serialization.Serializable

/**
 * Definition of a mission loaded from config
 */
@Serializable
data class MissionDefinition(
    val id: String,
    val type: MissionType,
    val targetValue: Int,
    val displayName: String,
    val description: List<String>,
    val rewards: List<String>,
    val parameters: MissionParameters = MissionParameters()
)

/**
 * User-friendly mission entry for YAML config.
 * Converts to MissionDefinition internally.
 *
 * Trigger values:
 *   WIN        - Win N matches
 *   PLAY       - Play N matches (win or lose)
 *   STREAK     - Achieve N win streak
 *   USE_TYPE   - Win with specific Pokemon type(s)
 *   FORMAT     - Win in specific format (SINGLES/DOUBLES/TRIPLES)
 *   DEFEAT     - Defeat N opposing Pokemon
 *   GENERATION - Use Pokemon from specific generation(s)
 *   EVOLUTION  - Use Pokemon at specific evolution stage
 */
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
    val description: List<String> = emptyList()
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
            )
        )
    }
}

/**
 * Type-specific mission parameters
 */
@Serializable
data class MissionParameters(
    val pokemonTypes: List<String> = emptyList(),
    val format: String? = null,
    val generations: List<Int> = emptyList(),
    val evolutionStage: String? = null,
    val minDefeated: Int = 1,
    val requireWin: Boolean = false
)

/**
 * Types of milestones for ranked battles (per-format)
 */
enum class MilestoneType {
    MATCHES,  // Total matches played in format
    WINS,     // Total wins in format
    ELO       // Reach specific ELO in format
}
