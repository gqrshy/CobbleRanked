package com.gashi.cobbleranked.core.model.stats

import kotlinx.serialization.Serializable

@Serializable
data class BattleRecord(
    val id: Long = 0,
    val seasonName: String,
    val format: String,
    val eloTier: Int,  // 1000, 1300, 1500
    val timestamp: Long,
    val pokemon: List<BattlePokemonSnapshot>,
    val isWinner: Boolean = false,
    val playerUuid: String = "",
    val opponentUuid: String = ""
)
