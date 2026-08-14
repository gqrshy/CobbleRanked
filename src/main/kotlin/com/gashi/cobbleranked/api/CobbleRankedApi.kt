package com.gashi.cobbleranked.api

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.core.model.season.Season
import kotlinx.coroutines.runBlocking
import java.util.UUID

object CobbleRankedApi {

    fun getPlayerElo(uuid: UUID, format: BattleFormat): Int {
        val seasonName = getCurrentSeasonName()
        return runBlocking {
            ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)?.elo ?: FormatStats.startingElo()
        }
    }

    fun getPlayerTier(uuid: UUID, format: BattleFormat): RankTier {
        val elo = getPlayerElo(uuid, format)
        return RankTier.fromElo(elo)
    }

    fun getPlayerStats(uuid: UUID, format: BattleFormat): FormatStats? {
        val seasonName = getCurrentSeasonName()
        return runBlocking {
            ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
        }
    }

    fun getPlayerRank(uuid: UUID, format: BattleFormat): Int {
        val seasonName = getCurrentSeasonName()
        return runBlocking {
            ServiceLocator.formatStatsRepository.getRank(uuid, format, seasonName)
        }
    }

    fun getTopPlayers(format: BattleFormat, limit: Int = 10): List<FormatStats> {
        val seasonName = getCurrentSeasonName()
        return runBlocking {
            ServiceLocator.formatStatsRepository.findTopByFormat(format, seasonName, limit)
        }
    }

    fun getCurrentSeason(): Season? = ServiceLocator.seasonManager?.currentSeason

    fun isPlayerInQueue(uuid: UUID): Boolean = ServiceLocator.queueManager.isInQueue(uuid)

    fun isPlayerInMatch(uuid: UUID): Boolean = ServiceLocator.battleStateManager.isInMatch(uuid)

    private fun getCurrentSeasonName(): String = getCurrentSeason()?.name ?: "Unknown"
}
