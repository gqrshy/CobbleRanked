package com.gashi.cobbleranked.integration.crossserver

import com.google.gson.Gson
import com.google.gson.JsonObject

/**
 * Message sent through Redis pub/sub
 */
data class RedisMessage(
    val type: RedisMessageType,
    val payload: JsonObject,
    val timestamp: Long = System.currentTimeMillis()
) {
    fun serialize(): String {
        val json = JsonObject()
        json.addProperty("type", type.name)
        json.add("payload", payload)
        json.addProperty("timestamp", timestamp)
        return GSON.toJson(json)
    }

    companion object {
        private val GSON = Gson()

        fun deserialize(json: String): RedisMessage? {
            return try {
                val obj = GSON.fromJson(json, JsonObject::class.java) ?: return null
                val typeStr = obj.get("type")?.asString ?: return null
                val type = RedisMessageType.valueOf(typeStr)
                val payload = obj.getAsJsonObject("payload") ?: JsonObject()
                val timestamp = obj.get("timestamp")?.asLong ?: System.currentTimeMillis()
                RedisMessage(type, payload, timestamp)
            } catch (e: Exception) {
                null
            }
        }
    }
}
