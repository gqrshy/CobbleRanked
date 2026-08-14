package com.gashi.cobbleranked.integration.placeholder

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.core.service.RatingService
import kotlinx.coroutines.runBlocking
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object PlaceholderService {
    private val cache = ConcurrentHashMap<String, CachedValue>()
    private const val CACHE_TTL = 60_000L
    private val PLACEHOLDER_PATTERN = Regex("%cobbleranked[:_][^%]+%")
    private val contextPlayer = ThreadLocal<ServerPlayerEntity?>()

    private data class CachedValue(val value: String, val timestamp: Long)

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

        cache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestamp < CACHE_TTL) return cached.value
        }

        val result = when {
            key.startsWith("cobbleranked:singles_") -> resolveFormatStat(key, "singles", BattleFormat.SINGLES, effectivePlayer)
            key.startsWith("cobbleranked:doubles_") -> resolveFormatStat(key, "doubles", BattleFormat.DOUBLES, effectivePlayer)
            key.startsWith("cobbleranked:triples_") -> resolveFormatStat(key, "triples", BattleFormat.TRIPLES, effectivePlayer)
            key.startsWith("cobbleranked:season_") -> resolveSeason(key)
            key.startsWith("cobbleranked:top_singles_") -> resolveFormatTopPlayer(key, "singles", BattleFormat.SINGLES)
            key.startsWith("cobbleranked:top_doubles_") -> resolveFormatTopPlayer(key, "doubles", BattleFormat.DOUBLES)
            key.startsWith("cobbleranked:top_triples_") -> resolveFormatTopPlayer(key, "triples", BattleFormat.TRIPLES)
            key.startsWith("cobbleranked:top_") -> resolveTopPlayer(key)
            key.startsWith("cobbleranked_singles_") -> resolveFormatStat(key, "singles", BattleFormat.SINGLES, effectivePlayer)
            key.startsWith("cobbleranked_doubles_") -> resolveFormatStat(key, "doubles", BattleFormat.DOUBLES, effectivePlayer)
            key.startsWith("cobbleranked_triples_") -> resolveFormatStat(key, "triples", BattleFormat.TRIPLES, effectivePlayer)
            key.startsWith("cobbleranked_season_") -> resolveSeason(key)
            key.startsWith("cobbleranked_top_singles_") -> resolveFormatTopPlayer(key, "singles", BattleFormat.SINGLES)
            key.startsWith("cobbleranked_top_doubles_") -> resolveFormatTopPlayer(key, "doubles", BattleFormat.DOUBLES)
            key.startsWith("cobbleranked_top_triples_") -> resolveFormatTopPlayer(key, "triples", BattleFormat.TRIPLES)
            key.startsWith("cobbleranked_top_") -> resolveTopPlayer(key)
            else -> placeholder
        }

        cache[cacheKey] = CachedValue(result, System.currentTimeMillis())
        return result
    }

    private fun isPlayerSpecific(key: String): Boolean =
        key.contains("singles_") || key.contains("doubles_") || key.contains("triples_")

    private fun resolveFormatStat(key: String, prefix: String, format: BattleFormat, player: ServerPlayerEntity?): String {
        val stat = if (key.contains(":")) {
            key.removePrefix("cobbleranked:${prefix}_")
        } else {
            key.removePrefix("cobbleranked_${prefix}_")
        }

        if (player == null) return when (stat) {
            "elo" -> RatingService.getStartingElo().toString()
            "wins", "games", "losses" -> "0"
            "winrate" -> "0.0%"
            "tier" -> "Unranked"
            "rank" -> "-"
            else -> key
        }

        return runBlocking {
            try {
                val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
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
                when (stat) {
                    "elo" -> RatingService.getStartingElo().toString()
                    "wins", "losses", "games" -> "0"
                    "winrate" -> "0.0%"
                    "tier" -> "Unranked"
                    "rank" -> "-"
                    else -> key
                }
            }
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
            key.endsWith("_remaining_hours") -> "0"
            key.endsWith("_remaining_minutes") -> "0"
            key.endsWith("_remaining_short") -> formatRemainingShort(endDate)
            key.endsWith("_remaining") -> formatRemaining(endDate)
            key.endsWith("_end_date") -> endDate.toString()
            else -> key
        }
    }

    private fun resolveTopPlayer(key: String): String {
        val prefixToRemove = if (key.contains(":")) "cobbleranked:top_" else "cobbleranked_top_"
        val parts = key.removePrefix(prefixToRemove).split("_", limit = 2)
        if (parts.size != 2) return key

        val rank = parts[0].toIntOrNull() ?: return key
        val field = parts[1]

        return resolveTopPlayerField(rank, field, BattleFormat.SINGLES)
    }

    private fun resolveFormatTopPlayer(key: String, prefix: String, format: BattleFormat): String {
        val prefixToRemove = if (key.contains(":")) "cobbleranked:top_${prefix}_" else "cobbleranked_top_${prefix}_"
        val parts = key.removePrefix(prefixToRemove).split("_", limit = 2)
        if (parts.size != 2) return key

        val rank = parts[0].toIntOrNull() ?: return key
        val field = parts[1]

        return resolveTopPlayerField(rank, field, format)
    }

    private fun resolveTopPlayerField(rank: Int, field: String, format: BattleFormat): String {
        if (rank < 1 || rank > 100) return "-"

        return runBlocking {
            try {
                val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
                val topPlayers = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, rank)

                if (topPlayers.size < rank) return@runBlocking getTopPlayerFallback(field)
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
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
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
        return PLACEHOLDER_PATTERN.replace(text) { match ->
            resolve(match.value, player)
        }
    }

    fun clearCache() = cache.clear()
}
