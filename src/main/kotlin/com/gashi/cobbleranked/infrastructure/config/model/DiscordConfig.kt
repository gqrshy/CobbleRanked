package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class DiscordConfig(
    val enabled: Boolean = false,
    val webhookUrl: String = "",
    val username: String = "CobbleRanked",
    val events: DiscordEvents = DiscordEvents()
)

@Serializable
data class DiscordEvents(
    val rankUp: Boolean = true,
    val seasonEnd: Boolean = true,
    val matchResultRanked: Boolean = true,
    val matchResultCasual: Boolean = false
)
