package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class ContextSettings(
    val enableServerContext: Boolean = false,
    val enableWorldContext: Boolean = false,
    val serverKey: String = "server",
    val worldKey: String = "world",
    val enableTierContext: Boolean = false,
    val enableEloContext: Boolean = false,
    val tierKey: String = "cobbleranked_tier",
    val eloKey: String = "cobbleranked_elo"
)
