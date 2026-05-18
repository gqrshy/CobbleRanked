package com.gashi.cobbleranked.integration.crossserver

/**
 * Listener for Redis pub/sub messages
 */
fun interface RedisMessageListener {
    fun onMessage(channel: String, message: RedisMessage)
}
