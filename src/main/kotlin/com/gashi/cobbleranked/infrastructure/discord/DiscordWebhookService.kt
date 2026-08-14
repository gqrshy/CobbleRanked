package com.gashi.cobbleranked.infrastructure.discord

import com.gashi.cobbleranked.infrastructure.config.model.DiscordConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

object DiscordWebhookService {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Discord")
    private var config: DiscordConfig = DiscordConfig()

    private val client by lazy {
        HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build()
    }

    fun initialize(cfg: DiscordConfig) {
        config = cfg
        if (cfg.enabled && cfg.webhookUrl.isNotBlank()) {
            logger.info("Discord webhook enabled (URL masked)")
        }
    }

    fun isEnabled(): Boolean = config.enabled && config.webhookUrl.isNotBlank()

    suspend fun sendRankUp(
        playerName: String,
        oldTier: String,
        newTier: String,
        format: String,
        seasonName: String
    ) {
        if (!isEnabled() || !config.events.rankUp) return
        val embed = buildRankUpEmbed(playerName, oldTier, newTier, format, seasonName)
        sendEmbed(embed)
    }

    suspend fun sendSeasonEnd(seasonName: String, topPlayersSummary: String) {
        if (!isEnabled() || !config.events.seasonEnd) return
        val embed = buildSeasonEndEmbed(seasonName, topPlayersSummary)
        sendEmbed(embed)
    }

    suspend fun sendMatchResult(
        winnerName: String,
        loserName: String,
        format: String,
        matchType: String,
        endReason: String,
        winnerEloChange: Int,
        loserEloChange: Int,
        seasonName: String
    ) {
        if (!isEnabled()) return
        val embed = buildMatchResultEmbed(winnerName, loserName, format, matchType, endReason, winnerEloChange, loserEloChange, seasonName)
        sendEmbed(embed)
    }

    suspend fun sendMatchResultDraw(
        player1Name: String,
        player2Name: String,
        format: String,
        matchType: String,
        endReason: String,
        seasonName: String
    ) {
        if (!isEnabled()) return
        val embed = buildDrawEmbed(player1Name, player2Name, format, matchType, endReason, seasonName)
        sendEmbed(embed)
    }

    private fun esc(value: String): String {
        val noColors = value.replace(Regex("§."), "")
        val sb = StringBuilder(noColors.length)
        for (c in noColors) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.toString()
    }

    private suspend fun sendEmbed(embed: String) {
        withContext(Dispatchers.IO) {
            try {
                val payload = """{"username":"${esc(config.username)}","embeds":[$embed]}"""
                val request = HttpRequest.newBuilder()
                    .uri(URI.create(config.webhookUrl))
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build()

                var attempt = 0
                while (attempt < 3) {
                    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                    when {
                        response.statusCode() in 200..299 -> return@withContext
                        response.statusCode() == 429 -> {
                            val retryAfter = (response.headers()
                                .firstValue("Retry-After").orElse("2").toLongOrNull() ?: 2)
                                .coerceIn(1, 30)
                            logger.debug("Discord rate limited, retrying after ${retryAfter}s")
                            Thread.sleep(retryAfter * 1000)
                        }
                        else -> {
                            logger.warn("Discord webhook returned ${response.statusCode()}: ${response.body().take(200)}")
                            return@withContext
                        }
                    }
                    attempt++
                }
            } catch (e: Exception) {
                logger.warn("Failed to send Discord webhook: ${e.message}")
            }
        }
    }

    private fun buildRankUpEmbed(
        player: String, oldTier: String, newTier: String, format: String, season: String
    ): String {
        val color = 0xE8A12C // amber
        return """{"title":"Rank Up!","description":"**${esc(player)}** ranked up!\n**${esc(oldTier)}** → **${esc(newTier)}**","color":$color,"fields":[{"name":"Format","value":"${esc(format)}","inline":true},{"name":"Season","value":"${esc(season)}","inline":true}],"footer":{"text":"CobbleRanked v2"},"timestamp":"${java.time.Instant.now().toString()}"}"""
    }

    private fun buildSeasonEndEmbed(season: String, summary: String): String {
        val color = 0x5865F2 // blurple
        return """{"title":"Season Ended","description":"**${esc(season)}** has ended!\n${esc(summary)}","color":$color,"footer":{"text":"CobbleRanked v2"},"timestamp":"${java.time.Instant.now().toString()}"}"""
    }

    private fun buildMatchResultEmbed(
        winner: String, loser: String, format: String, matchType: String,
        endReason: String, winnerElo: Int, loserElo: Int, season: String
    ): String {
        val color = 0x7CFC8E // POSITIVE green
        val eloLine = if (matchType.equals("Ranked", ignoreCase = true))
            "\n**ELO** ${esc(winner)} +$winnerElo / ${esc(loser)} $loserElo" else ""
        return """{"title":"Match Result","description":"**${esc(winner)}** defeated **${esc(loser)}**!$eloLine","color":$color,"fields":[{"name":"Format","value":"${esc(format)}","inline":true},{"name":"Type","value":"${esc(matchType)}","inline":true},{"name":"Reason","value":"${esc(endReason)}","inline":true},{"name":"Season","value":"${esc(season)}","inline":true}],"footer":{"text":"CobbleRanked v2"},"timestamp":"${java.time.Instant.now().toString()}"}"""
    }

    private fun buildDrawEmbed(
        p1: String, p2: String, format: String, matchType: String,
        endReason: String, season: String
    ): String {
        val color = 0xFFD54F // amber
        return """{"title":"Match Result - Draw","description":"**${esc(p1)}** vs **${esc(p2)}** ended in a draw!","color":$color,"fields":[{"name":"Format","value":"${esc(format)}","inline":true},{"name":"Type","value":"${esc(matchType)}","inline":true},{"name":"Reason","value":"${esc(endReason)}","inline":true},{"name":"Season","value":"${esc(season)}","inline":true}],"footer":{"text":"CobbleRanked v2"},"timestamp":"${java.time.Instant.now().toString()}"}"""
    }
}
