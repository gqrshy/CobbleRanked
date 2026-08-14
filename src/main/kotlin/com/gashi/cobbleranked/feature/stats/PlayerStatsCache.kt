package com.gashi.cobbleranked.feature.stats

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object PlayerStatsCache {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = ConcurrentHashMap<UUID, Entry>()

    data class Entry(val byFormat: Map<BattleFormat, FormatStats>, val timestamp: Long)

    private fun ttlMs(): Long =
        ServiceLocator.config.main.leaderboard.statsCacheTtlMinutes.coerceAtLeast(1) * 60_000L

    fun get(uuid: UUID): Entry? {
        val entry = cache[uuid] ?: return null
        if (System.currentTimeMillis() - entry.timestamp > ttlMs()) return null
        return entry
    }

    fun requestLoad(uuid: UUID, onComplete: ((Entry) -> Unit)? = null) {
        scope.launch {
            try {
                val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return@launch
                val list = ServiceLocator.formatStatsRepository.findAllByPlayer(uuid, seasonName)
                val entry = Entry(list.associateBy { it.format }, System.currentTimeMillis())
                cache[uuid] = entry
                onComplete?.let { callback ->
                    ServiceLocator.server?.execute { callback(entry) }
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[PlayerStatsCache] Load failed for $uuid: ${e.message}")
            }
        }
    }

    fun invalidate(uuid: UUID) {
        cache.remove(uuid)
    }

    fun clear() {
        cache.clear()
    }
}
