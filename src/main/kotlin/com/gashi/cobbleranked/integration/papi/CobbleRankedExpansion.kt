package com.gashi.cobbleranked.integration.papi

import com.gashi.cobbleranked.api.CobbleRankedApi
import com.gashi.cobbleranked.core.model.BattleFormat
import me.clip.placeholderapi.expansion.PlaceholderExpansion
import org.bukkit.OfflinePlayer
import java.util.UUID

class CobbleRankedExpansion : PlaceholderExpansion() {
    override fun getIdentifier() = "cobbleranked"
    override fun getAuthor() = "GashiStudios"
    override fun getVersion() = "2.1.10"
    override fun persist() = true

    override fun onRequest(player: OfflinePlayer?, params: String): String {
        val uuid = player?.uniqueId ?: return ""
        return resolve(params.lowercase(), uuid)
    }

    private fun resolve(params: String, uuid: UUID): String {
        if (params == "season_name") return CobbleRankedApi.getCurrentSeason()?.name ?: ""
        if (params == "in_queue") return CobbleRankedApi.isPlayerInQueue(uuid).toString()
        if (params == "in_match") return CobbleRankedApi.isPlayerInMatch(uuid).toString()

        val (format, field) = parseFormatField(params) ?: return ""
        val stats = CobbleRankedApi.getPlayerStats(uuid, format) ?: return "0"
        return when (field) {
            "elo" -> stats.elo.toString()
            "rank" -> CobbleRankedApi.getPlayerRank(uuid, format).toString()
            "wins" -> stats.wins.toString()
            "losses" -> (stats.matches - stats.wins).coerceAtLeast(0).toString()
            "games", "matches" -> stats.matches.toString()
            "winrate" -> {
                val total = stats.matches
                if (total == 0) "0%" else "${stats.wins * 100 / total}%"
            }
            "tier" -> CobbleRankedApi.getPlayerTier(uuid, format).name
            else -> ""
        }
    }

    private fun parseFormatField(params: String): Pair<BattleFormat, String>? = when {
        params.startsWith("singles_") -> BattleFormat.SINGLES to params.removePrefix("singles_")
        params.startsWith("doubles_") -> BattleFormat.DOUBLES to params.removePrefix("doubles_")
        params.startsWith("triples_") -> BattleFormat.TRIPLES to params.removePrefix("triples_")
        else -> null
    }
}
