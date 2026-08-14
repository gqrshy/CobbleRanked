package com.gashi.cobbleranked.feature.leaderboard

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.feature.season.LeaderboardEntry
import com.gashi.cobbleranked.feature.season.SeasonState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object LeaderboardCache {
    private val logger = LoggerFactory.getLogger(LeaderboardCache::class.java)
    private val cache = ConcurrentHashMap<BattleFormat, CacheEntry>()
    private val archiveCache = ConcurrentHashMap<BattleFormat, List<LeaderboardEntry>>()
    private val archiveLoading = ConcurrentHashMap<BattleFormat, Boolean>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun ttlMs(): Long = ServiceLocator.config.main.leaderboard.cacheTtlMinutes.coerceAtLeast(1) * 60_000L

    private data class CacheEntry(
        val data: List<FormatStats>,
        val limit: Int,
        val timestamp: Long
    )

    fun get(format: BattleFormat, limit: Int = 25): List<FormatStats> {
        val seasonManager = ServiceLocator.seasonManager

        if (seasonManager?.state == SeasonState.OFF_SEASON) {
            return emptyList()
        }

        val entry = cache[format]
        val now = System.currentTimeMillis()

        if (entry == null) {
            scope.launch { loadFromDatabase(format, limit) }
            return emptyList()
        }

        if (now - entry.timestamp > ttlMs()) {
            val effectiveLimit = maxOf(limit, entry.limit)
            scope.launch { refreshCache(format, effectiveLimit) }
        }

        return entry.data.take(limit)
    }

    fun getArchive(format: BattleFormat): List<LeaderboardEntry> {
        archiveCache[format]?.let { return it }

        val seasonManager = ServiceLocator.seasonManager ?: return emptyList()

        val archive = seasonManager.getSeasonArchive().getLastEndedSeasonArchive()
        if (archive != null) {
            val entries = archive.leaderboards[format.name] ?: emptyList()
            archiveCache[format] = entries
            return entries
        }

        if (archiveLoading.putIfAbsent(format, true) != null) {
            return emptyList()
        }

        scope.launch {
            try {
                val lastSeason = ServiceLocator.seasonRepository.findLastEnded() ?: return@launch
                val entries = ServiceLocator.formatStatsRepository.findTopByFormat(format, lastSeason.name, 100).map { stats ->
                    LeaderboardEntry(
                        uuid = stats.uuid.toString(),
                        playerName = "",
                        elo = stats.elo,
                        wins = stats.wins,
                        matches = stats.matches,
                        winRate = if (stats.matches > 0) stats.wins.toDouble() / stats.matches else 0.0
                    )
                }
                archiveCache[format] = entries
                logger.info("Loaded off-season leaderboard from DB for $format: ${entries.size} entries")
            } catch (e: Exception) {
                logger.error("Failed to load archive leaderboard for $format", e)
            } finally {
                archiveLoading.remove(format)
            }
        }

        return emptyList()
    }

    private suspend fun loadFromDatabase(format: BattleFormat, limit: Int): List<FormatStats> {
        return try {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return emptyList()
            val data = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)
            cache[format] = CacheEntry(data, limit, System.currentTimeMillis())
            data
        } catch (e: Exception) {
            logger.error("Failed to load leaderboard for $format", e)
            emptyList()
        }
    }

    private suspend fun refreshCache(format: BattleFormat, limit: Int) {
        try {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return
            val data = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)
            cache[format] = CacheEntry(data, limit, System.currentTimeMillis())
            logger.debug("Refreshed leaderboard cache for $format")
        } catch (e: Exception) {
            logger.error("Failed to refresh leaderboard for $format", e)
        }
    }

    suspend fun preload(format: BattleFormat, limit: Int = 25) {
        if (ServiceLocator.seasonManager?.state == SeasonState.OFF_SEASON) {
            getArchive(format)
            return
        }

        try {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return
            val data = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)
            cache[format] = CacheEntry(data, limit, System.currentTimeMillis())
            logger.info("Preloaded leaderboard for $format: ${data.size} entries")
        } catch (e: Exception) {
            logger.error("Failed to preload leaderboard for $format", e)
        }
    }

    fun getPlayerRank(playerUuid: UUID, format: BattleFormat): Int {
        val seasonManager = ServiceLocator.seasonManager

        if (seasonManager?.state == SeasonState.OFF_SEASON) {
            val archiveEntries = getArchive(format)
            val index = archiveEntries.indexOfFirst { it.getUUID() == playerUuid }
            return if (index >= 0) index + 1 else 999
        }

        val entry = cache[format] ?: return 999
        val index = entry.data.indexOfFirst { it.uuid == playerUuid }
        return if (index >= 0) index + 1 else 999
    }

    fun invalidate(format: BattleFormat) {
        val oldLimit = cache[format]?.limit ?: 25
        cache.remove(format)
        scope.launch { preload(format, oldLimit) }
    }

    fun invalidateAll() {
        val formatsWithLimits = cache.map { it.key to it.value.limit }
        cache.clear()
        archiveCache.clear()
        archiveLoading.clear()
        scope.launch {
            formatsWithLimits.forEach { (format, limit) -> preload(format, limit) }
        }
    }

    fun clear() {
        cache.clear()
        archiveCache.clear()
        archiveLoading.clear()
    }
}
