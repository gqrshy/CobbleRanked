package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
enum class ArenaSelectionMode {
    RANDOM,
    SEQUENTIAL
}

@Serializable
data class ArenaConfig(
    val selectionMode: ArenaSelectionMode = ArenaSelectionMode.RANDOM,
    val arenas: List<ArenaData> = emptyList()
)

@Serializable
data class ArenaData(
    val name: String,
    val world: String,
    val player1Position: PositionData,
    val player2Position: PositionData,
    val spectatorPosition: PositionData? = null,
    val exitPosition: PositionData,
    val fieldEffectCenter: PositionData? = null,
    val fieldEffectRadius: Int = 8,
    val enabled: Boolean = true,
    val stadiumId: String? = null
)

@Serializable
data class PositionData(
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float = 0f,
    val pitch: Float = 0f
)
