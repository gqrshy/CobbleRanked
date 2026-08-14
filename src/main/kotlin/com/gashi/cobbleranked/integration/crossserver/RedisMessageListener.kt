package com.gashi.cobbleranked.integration.crossserver

fun interface RedisMessageListener {
    fun onMessage(channel: String, message: RedisMessage)
}
