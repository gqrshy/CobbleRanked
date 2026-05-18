package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class ContextSettings(
    val enableServerContext: Boolean = false,
    val enableWorldContext: Boolean = false,
    val serverKey: String = "server",
    val worldKey: String = "world"
)
