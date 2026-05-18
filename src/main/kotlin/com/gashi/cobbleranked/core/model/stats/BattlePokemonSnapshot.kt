package com.gashi.cobbleranked.core.model.stats

import kotlinx.serialization.Serializable

@Serializable
data class BattlePokemonSnapshot(
    val species: String,
    val ability: String,
    val item: String,
    val moves: List<String>,
    val nature: String,
    val evSpread: String  // "252 Atk / 4 Def / 252 Spe"
)
