package com.gashi.cobbleranked.core.model.mission

import kotlinx.serialization.Serializable

@Serializable
data class DisplayItemConfig(
    val material: String,
    val name: String = "",
    val lore: List<String> = emptyList(),
    val customModelData: Int? = null
)

@Serializable
data class ItemConfig(
    val material: String,
    val amount: Int = 1,
    val name: String? = null,
    val lore: List<String>? = null
)

@Serializable
data class RewardsConfig(
    val commands: List<String> = emptyList(),
    val items: List<ItemConfig> = emptyList()
)

// rewards keys are rank specs like "1", "2-3", "4-10" interpreted by RankRange.appliesTo.
@Serializable
data class LeaderboardConfig(
    val enabled: Boolean = false,
    val top: Int = 10,
    val rewards: Map<String, RewardsConfig> = emptyMap()
)
