package com.gashi.cobbleranked.feature.season

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.season.Season
import com.gashi.cobbleranked.infrastructure.config.model.ArchiveConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.io.path.*

class SeasonArchive(private val archivePath: Path) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Archive")
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    private var lastEndedSeasonArchive: SeasonArchiveData? = null

    init {
        archivePath.createDirectories()
    }

    suspend fun archiveSeason(
        season: Season,
        leaderboards: Map<BattleFormat, List<FormatStats>>,
        config: ArchiveConfig
    ): SeasonArchiveData {
        val archive = SeasonArchiveData(
            seasonId = season.id,
            name = season.name,
            startDate = season.startDate.toString(),
            endDate = season.endDate.toString(),
            archivedAt = Instant.now().toString(),
            leaderboards = leaderboards.mapKeys { it.key.name }.mapValues { (_, stats) ->
                val filtered = if (config.keepAllPlayers) stats else stats.take(config.topPlayersCount)
                filtered.map { it.toArchiveEntry() }
            },
            statistics = if (config.includeStatistics) calculateStatistics(leaderboards) else null
        )

        saveArchive(archive)
        lastEndedSeasonArchive = archive
        logger.info("Archived season ${season.id}: ${season.name}")
        return archive
    }

    fun getLastEndedSeasonArchive(): SeasonArchiveData? {
        if (lastEndedSeasonArchive != null) return lastEndedSeasonArchive

        // Try to load the most recent archive from disk
        val archives = try {
            archivePath.listDirectoryEntries("season_*.json")
                .sortedByDescending { path ->
                    // Sort numerically by season ID to avoid "season_10" < "season_2" string comparison bug
                    path.fileName.toString()
                        .removePrefix("season_")
                        .substringBefore("_")
                        .toIntOrNull() ?: 0
                }
        } catch (e: Exception) {
            logger.warn("Failed to list archive directory: ${e.message}")
            return null
        }

        if (archives.isEmpty()) return null

        return try {
            val content = archives.first().readText()
            json.decodeFromString<SeasonArchiveData>(content).also {
                lastEndedSeasonArchive = it
            }
        } catch (e: Exception) {
            logger.error("Failed to load last archive", e)
            null
        }
    }

    fun loadArchive(seasonId: Int): SeasonArchiveData? {
        val files = try {
            archivePath.listDirectoryEntries("season_${seasonId}_*.json")
        } catch (e: Exception) {
            logger.warn("Failed to list archive directory for season $seasonId: ${e.message}")
            return null
        }
        if (files.isEmpty()) return null

        return try {
            json.decodeFromString<SeasonArchiveData>(files.first().readText())
        } catch (e: Exception) {
            logger.error("Failed to load archive for season $seasonId", e)
            null
        }
    }

    private fun saveArchive(archive: SeasonArchiveData) {
        val fileName = "season_${archive.seasonId}_${archive.startDate}_${archive.endDate}.json"
        val filePath = archivePath / fileName

        try {
            filePath.writeText(json.encodeToString(archive))
        } catch (e: Exception) {
            logger.error("Failed to save archive", e)
        }
    }

    private fun calculateStatistics(leaderboards: Map<BattleFormat, List<FormatStats>>): ArchiveStatistics {
        val allStats = leaderboards.values.flatten()
        val uniquePlayers = allStats.map { it.uuid }.toSet().size
        val totalMatches = allStats.sumOf { it.matches } / 2 // Each match counts twice
        val averageElo = if (allStats.isNotEmpty()) allStats.sumOf { it.elo } / allStats.size else 0

        return ArchiveStatistics(
            totalMatches = totalMatches,
            uniquePlayers = uniquePlayers,
            averageElo = averageElo
        )
    }

    private fun FormatStats.toArchiveEntry() = LeaderboardEntry(
        uuid = uuid.toString(),
        playerName = "", // Will be filled when needed
        elo = elo,
        wins = wins,
        matches = matches,
        winRate = if (matches > 0) wins.toDouble() / matches else 0.0
    )
}

@Serializable
data class SeasonArchiveData(
    val seasonId: Int,
    val name: String,
    val startDate: String,
    val endDate: String,
    val archivedAt: String,
    val leaderboards: Map<String, List<LeaderboardEntry>>,
    val statistics: ArchiveStatistics? = null
)

@Serializable
data class LeaderboardEntry(
    val uuid: String,
    val playerName: String,
    val elo: Int,
    val wins: Int,
    val matches: Int,
    val winRate: Double
) {
    fun getUUID(): UUID? = try {
        UUID.fromString(uuid)
    } catch (_: IllegalArgumentException) {
        null
    }
}

@Serializable
data class ArchiveStatistics(
    val totalMatches: Int,
    val uniquePlayers: Int,
    val averageElo: Int
)
