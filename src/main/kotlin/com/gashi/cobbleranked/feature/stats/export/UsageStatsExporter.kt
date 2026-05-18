package com.gashi.cobbleranked.feature.stats.export

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.stats.UsageStatsService
import net.fabricmc.loader.api.FabricLoader
import java.io.File

class UsageStatsExporter(
    private val statsService: UsageStatsService
) {
    private val outputDir: File by lazy {
        FabricLoader.getInstance().configDir.resolve("cobbleranked/usage_stats").toFile()
    }

    private val eloTiers = listOf(1000, 1300, 1500)

    /**
     * Convert season name to URL-safe directory name.
     */
    private fun toDirectoryName(seasonName: String): String =
        seasonName.replace(" ", "_").lowercase()

    /**
     * Export all statistics for a season to static HTML files.
     */
    suspend fun exportAll(seasonName: String): ExportResult {
        val startTime = System.currentTimeMillis()
        var pagesGenerated = 0
        var errors = 0

        try {
            outputDir.mkdirs()

            // Get directory name from season name
            val seasonDirName = toDirectoryName(seasonName)

            // Get available formats from config
            val formats = BattleFormat.enabledFormats().map { it.name }

            // Generate index page
            val indexHtml = HtmlTemplates.indexPage(seasonName, seasonDirName, formats)
            writeFile("index.html", indexHtml)
            pagesGenerated++

            // Generate pages for each format and Elo tier
            for (format in formats) {
                for (eloTier in eloTiers) {
                    try {
                        val stats = statsService.calculateStatistics(seasonName, format, eloTier)

                        if (stats.totalBattles == 0) {
                            CobbleRankedMod.logger.info("[UsageStats] No battles for $format at $eloTier+, skipping...")
                            continue
                        }

                        // Create directory structure using actual season name
                        val dirPath = "$seasonDirName/${format.lowercase()}/$eloTier"
                        File(outputDir, dirPath).mkdirs()

                        // Generate single page with all Pokemon data embedded
                        val pageHtml = HtmlTemplates.usageStatsPage(
                            seasonName, seasonDirName, format, eloTier, stats, formats, eloTiers
                        )
                        writeFile("$dirPath/index.html", pageHtml)
                        pagesGenerated++

                        CobbleRankedMod.logger.info("[UsageStats] Generated page for $format at $eloTier+ (${stats.species.size} Pokemon)")
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[UsageStats] Error generating pages for $format at $eloTier: ${e.message}")
                        errors++
                    }
                }
            }

            // Generate leaderboard pages for each format
            for (formatName in formats) {
                try {
                    val format = com.gashi.cobbleranked.core.model.BattleFormat.fromName(formatName) ?: continue
                    val topPlayers = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, 100)

                    if (topPlayers.isEmpty()) {
                        CobbleRankedMod.logger.info("[UsageStats] No players for $formatName leaderboard, skipping...")
                        continue
                    }

                    val entries = topPlayers.mapIndexed { index, stats ->
                        val playerName = resolvePlayerName(stats.uuid)
                        val winRate = if (stats.matches > 0) (stats.wins.toDouble() / stats.matches * 100) else 0.0

                        HtmlTemplates.LeaderboardEntry(
                            rank = index + 1,
                            uuid = stats.uuid.toString(),
                            playerName = playerName,
                            elo = stats.elo,
                            tier = stats.tier.displayName,
                            wins = stats.wins,
                            matches = stats.matches,
                            winRate = winRate,
                            bestStreak = stats.bestStreak
                        )
                    }

                    val html = HtmlTemplates.leaderboardPage(seasonName, formatName, entries, formats)
                    writeFile("$seasonDirName/leaderboard_${formatName.lowercase()}.html", html)
                    pagesGenerated++

                    CobbleRankedMod.logger.info("[UsageStats] Generated leaderboard for $formatName (${entries.size} players)")
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[UsageStats] Error generating $formatName leaderboard: ${e.message}")
                    errors++
                }
            }

            val duration = System.currentTimeMillis() - startTime
            CobbleRankedMod.logger.info("[UsageStats] Export completed: $pagesGenerated pages in ${duration}ms")

            return ExportResult(
                success = errors == 0,
                pagesGenerated = pagesGenerated,
                errors = errors,
                outputPath = outputDir.absolutePath,
                durationMs = duration
            )
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[UsageStats] Export failed: ${e.message}", e)
            return ExportResult(
                success = false,
                pagesGenerated = pagesGenerated,
                errors = errors + 1,
                outputPath = outputDir.absolutePath,
                durationMs = System.currentTimeMillis() - startTime,
                errorMessage = e.message
            )
        }
    }

    /**
     * Export statistics for a specific format and Elo tier.
     */
    suspend fun exportFormatTier(seasonName: String, format: String, eloTier: Int): ExportResult {
        val startTime = System.currentTimeMillis()
        var pagesGenerated = 0

        try {
            val stats = statsService.calculateStatistics(seasonName, format, eloTier)

            if (stats.totalBattles == 0) {
                return ExportResult(
                    success = true,
                    pagesGenerated = 0,
                    errors = 0,
                    outputPath = outputDir.absolutePath,
                    durationMs = 0,
                    errorMessage = "No battles recorded for $format at $eloTier+"
                )
            }

            val seasonDirName = toDirectoryName(seasonName)
            val formats = BattleFormat.enabledFormats().map { it.name }
            val dirPath = "$seasonDirName/${format.lowercase()}/$eloTier"
            File(outputDir, dirPath).mkdirs()

            // Generate single page with all Pokemon data embedded
            val pageHtml = HtmlTemplates.usageStatsPage(
                seasonName, seasonDirName, format, eloTier, stats, formats, eloTiers
            )
            writeFile("$dirPath/index.html", pageHtml)
            pagesGenerated++

            return ExportResult(
                success = true,
                pagesGenerated = pagesGenerated,
                errors = 0,
                outputPath = "$outputDir/$dirPath",
                durationMs = System.currentTimeMillis() - startTime
            )
        } catch (e: Exception) {
            return ExportResult(
                success = false,
                pagesGenerated = pagesGenerated,
                errors = 1,
                outputPath = outputDir.absolutePath,
                durationMs = System.currentTimeMillis() - startTime,
                errorMessage = e.message
            )
        }
    }

    /**
     * Export leaderboard for all formats in a season.
     */
    suspend fun exportLeaderboard(seasonName: String, limit: Int = 100): ExportResult {
        val startTime = System.currentTimeMillis()
        var pagesGenerated = 0
        var errors = 0

        try {
            outputDir.mkdirs()

            val seasonDirName = toDirectoryName(seasonName)
            val formats = BattleFormat.enabledFormats().map { it.name }

            // Create season directory for leaderboards
            File(outputDir, seasonDirName).mkdirs()

            for (formatName in formats) {
                try {
                    val format = com.gashi.cobbleranked.core.model.BattleFormat.fromName(formatName)
                    if (format == null) {
                        CobbleRankedMod.logger.warn("[Leaderboard] Unknown format: $formatName, skipping...")
                        continue
                    }
                    val topPlayers = ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)

                    if (topPlayers.isEmpty()) {
                        CobbleRankedMod.logger.info("[Leaderboard] No players for $formatName, skipping...")
                        continue
                    }

                    val entries = topPlayers.mapIndexed { index, stats ->
                        val playerName = resolvePlayerName(stats.uuid)
                        val winRate = if (stats.matches > 0) (stats.wins.toDouble() / stats.matches * 100) else 0.0

                        HtmlTemplates.LeaderboardEntry(
                            rank = index + 1,
                            uuid = stats.uuid.toString(),
                            playerName = playerName,
                            elo = stats.elo,
                            tier = stats.tier.displayName,
                            wins = stats.wins,
                            matches = stats.matches,
                            winRate = winRate,
                            bestStreak = stats.bestStreak
                        )
                    }

                    val html = HtmlTemplates.leaderboardPage(seasonName, formatName, entries, formats)
                    writeFile("$seasonDirName/leaderboard_${formatName.lowercase()}.html", html)
                    pagesGenerated++

                    CobbleRankedMod.logger.info("[Leaderboard] Generated leaderboard for $formatName (${entries.size} players)")
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[Leaderboard] Error generating $formatName leaderboard: ${e.message}")
                    errors++
                }
            }

            val duration = System.currentTimeMillis() - startTime
            CobbleRankedMod.logger.info("[Leaderboard] Export completed: $pagesGenerated pages in ${duration}ms")

            return ExportResult(
                success = errors == 0,
                pagesGenerated = pagesGenerated,
                errors = errors,
                outputPath = outputDir.absolutePath,
                durationMs = duration
            )
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[Leaderboard] Export failed: ${e.message}", e)
            return ExportResult(
                success = false,
                pagesGenerated = pagesGenerated,
                errors = errors + 1,
                outputPath = outputDir.absolutePath,
                durationMs = System.currentTimeMillis() - startTime,
                errorMessage = e.message
            )
        }
    }

    /**
     * Resolve player name from UUID using server's user cache.
     */
    private fun resolvePlayerName(uuid: java.util.UUID): String {
        return ServiceLocator.server?.userCache?.getByUuid(uuid)?.orElse(null)?.name
            ?: "Player_${uuid.toString().take(8)}"
    }

    /**
     * Get the output directory path.
     */
    fun getOutputPath(): String = outputDir.absolutePath

    private fun writeFile(relativePath: String, content: String) {
        val file = File(outputDir, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    data class ExportResult(
        val success: Boolean,
        val pagesGenerated: Int,
        val errors: Int,
        val outputPath: String,
        val durationMs: Long,
        val errorMessage: String? = null
    )
}
