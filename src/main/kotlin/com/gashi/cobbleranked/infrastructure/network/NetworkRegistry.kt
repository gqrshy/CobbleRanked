package com.gashi.cobbleranked.infrastructure.network

import org.slf4j.LoggerFactory

object NetworkRegistry {
    private val logger = LoggerFactory.getLogger(NetworkRegistry::class.java)

    fun register() {
        logger.info("Network registry initialized")
    }
}
