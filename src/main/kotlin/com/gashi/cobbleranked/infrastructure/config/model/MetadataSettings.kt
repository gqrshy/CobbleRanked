package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class MetadataSettings(
    val storeElo: Boolean = false,
    val storeWinsLosses: Boolean = false,
    val storeTier: Boolean = false,
    val storeMatches: Boolean = false,
    val keyPrefix: String = "cobbleranked"
)
