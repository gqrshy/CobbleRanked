package com.gashi.cobbleranked.integration.placeholder

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.core.service.RatingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Placeholder resolution service with caching.
 *
 * Supported placeholders:
 *
 * PLAYER STATS (requires player context):
 * - %cobbleranked_singles_elo%      - Player's Singles Elo
 * - %cobbleranked_singles_rank%     - Player's Singles rank position
 * - %cobbleranked_singles_wins%     - Player's Singles wins
 * - %cobbleranked_singles_losses%   - Player's Singles losses
 * - %cobbleranked_singles_winrate%  - Player's Singles winrate
 * - %cobbleranked_singles_games%    - Player's total Singles games
 * - %cobbleranked_singles_tier%     - Player's Singles tier name
 * - %cobbleranked_doubles_*%        - Same for Doubles format
 * - %cobbleranked_triples_*%        - Same for Triples format
 *
 * TOP PLAYERS:
 * - %cobbleranked_top_<rank>_<field>%           - Top player (defaults to Singles)
 * - %cobbleranked_top_singles_<rank>_<field>%   - Format-specific top player
 * - %cobbleranked_top_doubles_<rank>_<field>%
 * - %cobbleranked_top_triples_<rank>_<field>%
 *
 * SEASON INFO:
 * - %cobbleranked_season_name%              - Current season name
 * - %cobbleranked_season_remaining%         - Formatted remaining time
 * - %cobbleranked_season_remaining_days%    - Days remaining
 * - %cobbleranked_season_remaining_hours%   - Hours remaining (0-23)
 * - %cobbleranked_season_remaining_minutes% - Minutes remaining (0-59)
 * - %cobbleranked_season_remaining_short%   - Short format (e.g., "5d")
 * - %cobbleranked_season_end_date%          - End date (yyyy-MM-dd)
 * - %cobbleranked_season_status%            - "active" or "ended"
 */
object PlaceholderService {
    private val cache = ConcurrentHashMap<String, CachedValue>()
    private const val CACHE_TTL = 60_000L // 60 seconds — refresh interval, NOT a blocking wait
    private val contextPlayer = ThreadLocal<ServerPlayerEntity?>()

    // TPS FIX: placeholders are resolved on the main server thread (scoreboard/tab refresh,
    // TPAPI request, etc). DB I/O must NEVER block that thread. We mirror LeaderboardCache:
    // serve the cached/stale (or a safe default) value immediately and fan a refresh out to
    // Dispatchers.IO that updates the cache for the next request. Per-key in-flight guard
    // avoids stampeding the DB when the same placeholder is requested every tick.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = ConcurrentHashMap<String, Boolean>()

    // seasonTag: active season when the value was COMPUTED. A value from another season is never
    // served, even if a slow refresh wrote it back after a season change cleared the cache.
    private data class CachedValue(val value: String, val timestamp: Long, val seasonTag: String? = null)

    private fun currentSeasonTag(): String? = ServiceLocator.seasonManager?.currentSeason?.name

    fun setPlayerContext(player: ServerPlayerEntity?) {
        if (player != null) {
            contextPlayer.set(player)
        } else {
            contextPlayer.remove()
        }
    }

    private fun getAndClearPlayerContext(): ServerPlayerEntity? {
        val player = contextPlayer.get()
        contextPlayer.remove()
        return player
    }

    fun resolve(placeholder: String, player: ServerPlayerEntity? = null): String {
        val key = placeholder.trim('%')
        val effectivePlayer = player ?: getAndClearPlayerContext()
        val cacheKey = if (effectivePlayer != null && isPlayerSpecific(key)) "${key}_${effectivePlayer.uuid}" else key

        // Season placeholders are computed from in-memory SeasonManager state (no DB I/O),
        // so they are safe to resolve synchronously on the calling thread.
        val isAsync = isDatabaseBacked(key)
        if (!isAsync) {
            val result = resolveSync(key, placeholder)
            cache[cacheKey] = CachedValue(result, System.currentTimeMillis())
            return result
        }

        val cached = cache[cacheKey]?.takeIf { it.seasonTag == currentSeasonTag() }
        val now = System.currentTimeMillis()

        if (cached != null) {
            // Stale-but-present: serve it now, refresh in the background for next time.
            if (now - cached.timestamp >= CACHE_TTL) {
                scheduleRefresh(cacheKey, key, effectivePlayer)
            }
            return cached.value
        }

        // Cold cache: serve a safe default immediately, populate cache async.
        scheduleRefresh(cacheKey, key, effectivePlayer)
        return defaultFor(key, effectivePlayer)
    }

    /** Placeholders whose value comes from the database (require async refresh). */
    private fun isDatabaseBacked(key: String): Boolean =
        isPlayerSpecific(key) || key.contains("top_")

    private fun resolveSync(key: String, placeholder: String): String = when {
        key.startsWith("cobbleranked:season_") -> resolveSeason(key)
        key.startsWith("cobbleranked_season_") -> resolveSeason(key)
        else -> placeholder
    }

    /**
     * Background refresh: runs the DB query on Dispatchers.IO and writes the result into the
     * cache. Never blocks the caller. Per-key guard prevents duplicate concurrent queries.
     */
    private fun scheduleRefresh(cacheKey: String, key: String, player: ServerPlayerEntity?) {
        if (refreshing.putIfAbsent(cacheKey, true) != null) return
        val startedEpoch = epoch
        val startedTag = currentSeasonTag()
        scope.launch {
            try {
                val result = computeDatabaseValue(key, player)
                // A season change cleared the cache while this query ran: its value belongs to the
                // old season and must not be put back.
                if (epoch == startedEpoch) {
                    cache[cacheKey] = CachedValue(result, System.currentTimeMillis(), startedTag)
                }
            } finally {
                refreshing.remove(cacheKey)
            }
        }
    }

    /** Suspend computation of a DB-backed placeholder. Runs off the main thread. */
    private suspend fun computeDatabaseValue(key: String, player: ServerPlayerEntity?): String = when {
        key.startsWith("cobbleranked:singles_") -> computeFormatStat(key, "singles", BattleFormat.SINGLES, player)
        key.startsWith("cobbleranked:doubles_") -> computeFormatStat(key, "doubles", BattleFormat.DOUBLES, player)
        key.startsWith("cobbleranked:triples_") -> computeFormatStat(key, "triples", BattleFormat.TRIPLES, player)
        key.startsWith("cobbleranked:top_singles_") -> computeFormatTopPlayer(key, "singles", BattleFormat.SINGLES)
        key.startsWith("cobbleranked:top_doubles_") -> computeFormatTopPlayer(key, "doubles", BattleFormat.DOUBLES)
        key.startsWith("cobbleranked:top_triples_") -> computeFormatTopPlayer(key, "triples", BattleFormat.TRIPLES)
        key.startsWith("cobbleranked:top_") -> computeTopPlayer(key)
        key.startsWith("cobbleranked_singles_") -> computeFormatStat(key, "singles", BattleFormat.SINGLES, player)
        key.startsWith("cobbleranked_doubles_") -> computeFormatStat(key, "doubles", BattleFormat.DOUBLES, player)
        key.startsWith("cobbleranked_triples_") -> computeFormatStat(key, "triples", BattleFormat.TRIPLES, player)
        key.startsWith("cobbleranked_top_singles_") -> computeFormatTopPlayer(key, "singles", BattleFormat.SINGLES)
        key.startsWith("cobbleranked_top_doubles_") -> computeFormatTopPlayer(key, "doubles", BattleFormat.DOUBLES)
        key.startsWith("cobbleranked_top_triples_") -> computeFormatTopPlayer(key, "triples", BattleFormat.TRIPLES)
        key.startsWith("cobbleranked_top_") -> computeTopPlayer(key)
        else -> key
    }

    /** Safe default served immediately on cold cache, before the async refresh lands. */
    private fun defaultFor(key: String, player: ServerPlayerEntity?): String = when {
        key.contains("top_") -> {
            val field = key.substringAfterLast('_')
            getTopPlayerFallback(field)
        }
        isPlayerSpecific(key) -> {
            val stat = key.substringAfterLast('_')
            formatStatFallback(stat, player == null).let { it ?: key }
        }
        else -> key
    }

    // "top_singles_1_name" also contains "singles_": without the top_ exclusion every global top
    // placeholder was cached and queried once PER PLAYER instead of once.
    private fun isPlayerSpecific(key: String): Boolean =
        !key.contains("top_") && listOf("singles_", "doubles_", "triples_").any { key.contains(it) }

    /**
     * Season whose numbers the stat/top placeholders show: the active one, or — off-season — the
     * one that just ended, so holograms and scoreboards show the final standings instead of "N/A"
     * (or the ghost rows written under "Unknown"). Same source as the off-season GUI top.
     */
    private suspend fun statsSeasonName(): String? =
        ServiceLocator.seasonManager?.currentSeason?.name
            ?: ServiceLocator.seasonRepository.findLastEnded()?.name

    /** Fallback value for a player format stat. Returns null when [stat] is unrecognized. */
    private fun formatStatFallback(stat: String, @Suppress("UNUSED_PARAMETER") noPlayer: Boolean): String? = when (stat) {
        "elo" -> RatingService.getStartingElo().toString()
        "wins", "games", "losses" -> "0"
        "winrate" -> "0.0%"
        "tier" -> "Unranked"
        "rank" -> "-"
        else -> null
    }

    private suspend fun computeFormatStat(key: String, prefix: String, format: BattleFormat, player: ServerPlayerEntity?): String {
        val stat = if (key.contains(":")) {
            key.removePrefix("cobbleranked:${prefix}_")
        } else {
            key.removePrefix("cobbleranked_${prefix}_")
        }

        if (player == null) return formatStatFallback(stat, noPlayer = true) ?: key

        return try {
            val seasonName = statsSeasonName() ?: return formatStatFallback(stat, noPlayer = false) ?: key
            val stats = ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
            val elo = stats?.elo ?: RatingService.getStartingElo()
            val wins = stats?.wins ?: 0
            val losses = (stats?.matches ?: 0) - wins

            when (stat) {
                "elo" -> elo.toString()
                "wins" -> wins.toString()
                "losses" -> losses.toString()
                "games" -> (wins + losses).toString()
                "winrate" -> if (wins + losses > 0) "%.1f%%".format(wins * 100.0 / (wins + losses)) else "0.0%"
                "tier" -> getTierName(elo)
                "rank" -> getPlayerRank(player.uuid, format)
                else -> key
            }
        } catch (e: Exception) {
            formatStatFallback(stat, noPlayer = false) ?: key
        }
    }

    private fun resolveSeason(key: String): String {
        val season = ServiceLocator.seasonManager?.currentSeason ?: return when {
            key.endsWith("_name") -> "No Season"
            key.endsWith("_status") -> "none"
            key.endsWith("_remaining_days") -> "0"
            key.endsWith("_remaining_hours") -> "0"
            key.endsWith("_remaining_minutes") -> "0"
            else -> "-"
        }

        val now = java.time.LocalDate.now()
        val endDate = season.endDate
        val daysRemaining = java.time.temporal.ChronoUnit.DAYS.between(now, endDate).coerceAtLeast(0)

        return when {
            key.endsWith("_name") -> season.name
            key.endsWith("_status") -> if (season.isEnded()) "ended" else "active"
            key.endsWith("_remaining_days") -> daysRemaining.toString()
            key.endsWith("_remaining_hours") -> "0" // Days-based season doesn't have hour precision
            key.endsWith("_remaining_minutes") -> "0"
            key.endsWith("_remaining_short") -> formatRemainingShort(endDate)
            key.endsWith("_remaining") -> formatRemaining(endDate)
            key.endsWith("_end_date") -> endDate.toString()
            else -> key
        }
    }

    private suspend fun computeTopPlayer(key: String): String {
        val prefixToRemove = if (key.contains(":")) "cobbleranked:top_" else "cobbleranked_top_"
        val parts = key.removePrefix(prefixToRemove).split("_", limit = 2)
        if (parts.size != 2) return key

        val rank = parts[0].toIntOrNull() ?: return key
        val field = parts[1]

        return computeTopPlayerField(rank, field, BattleFormat.SINGLES)
    }

    private suspend fun computeFormatTopPlayer(key: String, prefix: String, format: BattleFormat): String {
        val prefixToRemove = if (key.contains(":")) "cobbleranked:top_${prefix}_" else "cobbleranked_top_${prefix}_"
        val parts = key.removePrefix(prefixToRemove).split("_", limit = 2)
        if (parts.size != 2) return key

        val rank = parts[0].toIntOrNull() ?: return key
        val field = parts[1]

        return computeTopPlayerField(rank, field, format)
    }

    private suspend fun computeTopPlayerField(rank: Int, field: String, format: BattleFormat): String {
        if (rank < 1 || rank > 100) return "-"

        return try {
            val seasonName = statsSeasonName() ?: return getTopPlayerFallback(field)
            val topPlayers = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, rank)

            if (topPlayers.size < rank) return getTopPlayerFallback(field)
            val stats = topPlayers[rank - 1]
            val losses = stats.matches - stats.wins

            when (field) {
                "name" -> getPlayerName(stats.uuid)
                "elo" -> stats.elo.toString()
                "wins" -> stats.wins.toString()
                "losses" -> losses.toString()
                "games" -> stats.matches.toString()
                "winrate" -> if (stats.matches > 0) "%.1f%%".format(stats.wins * 100.0 / stats.matches) else "0.0%"
                else -> "-"
            }
        } catch (e: Exception) {
            getTopPlayerFallback(field)
        }
    }

    private fun getTopPlayerFallback(field: String): String = when (field) {
        "name" -> "N/A"
        "elo" -> "-"
        "wins", "losses", "games" -> "0"
        "winrate" -> "0.0%"
        else -> "-"
    }

    private fun getTierName(elo: Int): String = RankTier.fromElo(elo).displayName

    private suspend fun getPlayerRank(uuid: UUID, format: BattleFormat): String {
        val seasonName = statsSeasonName() ?: return "-"
        val topPlayers = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, 100)
        val index = topPlayers.indexOfFirst { it.uuid == uuid }
        return if (index >= 0) (index + 1).toString() else "-"
    }

    private fun getPlayerName(uuid: UUID): String {
        val server = ServiceLocator.server ?: return uuid.toString().take(8)
        return server.playerManager.getPlayer(uuid)?.name?.string
            ?: server.userCache?.getByUuid(uuid)?.orElse(null)?.name
            ?: uuid.toString().take(8)
    }

    private fun formatRemaining(endDate: java.time.LocalDate): String {
        val now = java.time.LocalDate.now()
        val days = java.time.temporal.ChronoUnit.DAYS.between(now, endDate)
        return when {
            days <= 0 -> "Ended"
            days == 1L -> "1 day"
            else -> "$days days"
        }
    }

    private fun formatRemainingShort(endDate: java.time.LocalDate): String {
        val days = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.now(), endDate)
        return if (days <= 0) "-" else "${days}d"
    }

    fun replaceAll(text: String, player: ServerPlayerEntity? = null): String {
        var result = text
        Regex("%cobbleranked[:_][^%]+%").findAll(text).forEach { match ->
            result = result.replace(match.value, resolve(match.value, player))
        }
        return result
    }

    /**
     * Optional pre-warm hook (e.g. on battle-end): refresh this player's per-format stat
     * placeholders in the background so the next scoreboard/tab tick serves fresh values
     * instead of a one-tick-stale snapshot. Fire-and-forget, never blocks the caller.
     */
    fun prewarmPlayer(player: ServerPlayerEntity) {
        val uuid = player.uuid
        val formats = listOf("singles", "doubles", "triples")
        val stats = listOf("elo", "wins", "losses", "games", "winrate", "tier", "rank")
        for (format in formats) {
            for (stat in stats) {
                val key = "cobbleranked_${format}_$stat"
                scheduleRefresh("${key}_$uuid", key, player)
            }
        }
    }

    /** Bumped by [clearCache]; refreshes started before a clear do not write back. */
    @Volatile
    private var epoch = 0L

    /** Drop every cached value. Called by SeasonManager whenever a season starts or ends. */
    fun clearCache() {
        epoch++
        cache.clear()
        refreshing.clear()
    }
}
