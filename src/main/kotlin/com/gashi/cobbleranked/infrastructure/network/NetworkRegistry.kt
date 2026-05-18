package com.gashi.cobbleranked.infrastructure.network

import org.slf4j.LoggerFactory

/**
 * Registers all network packets with Fabric API.
 * Called during mod initialization.
 */
object NetworkRegistry {
    private val logger = LoggerFactory.getLogger(NetworkRegistry::class.java)

    fun register() {
        // Music is now handled via Cobblemon's BattleMusicPacket - no custom packets needed
        logger.info("Network registry initialized")
    }
}
