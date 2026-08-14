package com.gashi.cobbleranked.core.model.season

import com.gashi.cobbleranked.core.model.player.RankTier

data class SeasonReward(
    val id: String,
    val tier: RankTier,
    val rankRange: IntRange,
    val commands: List<String>
)
