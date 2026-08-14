package com.gashi.cobbleranked.feature.leaderboard

import com.gashi.cobbleranked.ServiceLocator
import com.mojang.authlib.GameProfile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object PlayerProfileCache {
    private val cache = ConcurrentHashMap<UUID, Entry>()

    private data class Entry(val profile: GameProfile, val timestamp: Long)

    private fun ttlMs(): Long =
        ServiceLocator.config.main.leaderboard.profileCacheTtlMinutes.coerceAtLeast(1) * 60_000L

    fun get(uuid: UUID): GameProfile? {
        val entry = cache[uuid] ?: return null
        if (System.currentTimeMillis() - entry.timestamp > ttlMs()) {
            cache.remove(uuid, entry)
            return null
        }
        return entry.profile
    }

    fun put(uuid: UUID, profile: GameProfile) {
        cache[uuid] = Entry(profile, System.currentTimeMillis())
    }

    fun clear() {
        cache.clear()
    }
}
