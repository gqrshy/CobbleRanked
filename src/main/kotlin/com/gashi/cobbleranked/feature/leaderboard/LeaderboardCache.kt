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

/**
 * Cache for leaderboard data with off-season archive support.
 */
object LeaderboardCache {
    private val logger = LoggerFactory.getLogger(LeaderboardCache::class.java)
    private val cache = ConcurrentHashMap<BattleFormat, CacheEntry>()
    private val archiveCache = ConcurrentHashMap<BattleFormat, ArchiveCacheEntry>()
    private val archiveLoading = ConcurrentHashMap<BattleFormat, Boolean>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private const val TTL_MS = 30_000L
    private const val ARCHIVE_TTL_MS = 60_000L

    private data class ArchiveCacheEntry(
        val seasonName: String,
        val data: List<LeaderboardEntry>,
        val timestamp: Long
    )

    private data class CacheEntry(
        val seasonName: String,
        val data: List<FormatStats>,
        val limit: Int,
        val timestamp: Long
    )

    fun get(format: BattleFormat, limit: Int = 25): List<FormatStats> {
        val seasonManager = ServiceLocator.seasonManager

        if (seasonManager?.state == SeasonState.OFF_SEASON) {
            return emptyList()
        }

        // An entry built for another season (a refresh that was in flight when the season changed
        // and wrote back after clear()) is treated as missing, so the top never shows the old season.
        val entry = cache[format]?.takeIf { it.seasonName == seasonManager?.currentSeason?.name }
        val now = System.currentTimeMillis()

        if (entry == null) {
            scope.launch { loadFromDatabase(format, limit) }
            return emptyList()
        }

        if (now - entry.timestamp > TTL_MS) {
            val effectiveLimit = maxOf(limit, entry.limit)
            scope.launch { refreshCache(format, effectiveLimit) }
        }

        return entry.data.take(limit)
    }

    /**
     * Final top of the most recently ENDED season (shown while off-season).
     *
     * Source of truth is the shared database (`seasons` + `format_stats`), never the local JSON in
     * config/cobbleranked/archives: that file is written only by the instance that wins the
     * season-end CAS (markEndedIfActiveByName). On a network where several servers share one MySQL
     * the others never get it, and they kept showing an archive from seasons ago (Kanto and Kalos
     * still showed Season 1 after Season 3 ended on 2026-09-20; only Pruebas had the new file).
     * SeasonArchive also memoised its first answer for the whole JVM life, so even a new file was
     * never picked up until a restart.
     *
     * The cache is keyed by the season it was built from and refreshed every [ARCHIVE_TTL_MS], so
     * the top switches to the season that just ended as soon as it ends.
     */
    fun getArchive(format: BattleFormat): List<LeaderboardEntry> {
        val cached = archiveCache[format]
        val now = System.currentTimeMillis()
        if (cached == null || now - cached.timestamp > ARCHIVE_TTL_MS) {
            if (archiveLoading.putIfAbsent(format, true) == null) {
                scope.launch { loadArchive(format) }
            }
        }
        return cached?.data ?: emptyList()
    }

    /** Kick off loading the ended-season top for every ranked format (used right after a season ends). */
    fun preloadArchives() {
        BattleFormat.entries.filter { !it.isRandomBattle }.forEach { getArchive(it) }
    }

    private suspend fun loadArchive(format: BattleFormat) {
        try {
            val lastSeason = ServiceLocator.seasonRepository.findLastEnded() ?: return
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
            val previous = archiveCache.put(format, ArchiveCacheEntry(lastSeason.name, entries, System.currentTimeMillis()))
            if (previous?.seasonName != lastSeason.name) {
                logger.info("Loaded off-season leaderboard for $format from season '${lastSeason.name}': ${entries.size} entries")
            }
        } catch (e: Exception) {
            logger.error("Failed to load archive leaderboard for $format", e)
        } finally {
            archiveLoading.remove(format)
        }
    }

    private suspend fun loadFromDatabase(format: BattleFormat, limit: Int): List<FormatStats> {
        return try {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return emptyList()
            val data = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)
            cache[format] = CacheEntry(seasonName, data, limit, System.currentTimeMillis())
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
            cache[format] = CacheEntry(seasonName, data, limit, System.currentTimeMillis())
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
            cache[format] = CacheEntry(seasonName, data, limit, System.currentTimeMillis())
            logger.info("Preloaded leaderboard for $format: ${data.size} entries")
        } catch (e: Exception) {
            logger.error("Failed to preload leaderboard for $format", e)
        }
    }

    /**
     * 2.4.0 · The cached top of [format] for the current season as it is right now, or null. Never loads,
     * refreshes or touches the database (match telemetry reads it inside the match close).
     */
    fun peek(format: BattleFormat): List<FormatStats>? {
        val season = ServiceLocator.seasonManager?.currentSeason?.name ?: return null
        return cache[format]?.takeIf { it.seasonName == season }?.data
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
        // Every season start/end goes through here: the hologram/scoreboard placeholders cache
        // the top too and must switch season at the same moment as the GUI.
        com.gashi.cobbleranked.integration.placeholder.PlaceholderService.clearCache()
    }
}
