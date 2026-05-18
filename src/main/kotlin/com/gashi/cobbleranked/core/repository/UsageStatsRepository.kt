package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.stats.BattleRecord

interface UsageStatsRepository {
    suspend fun saveBattleRecord(record: BattleRecord)
    suspend fun findBattleRecords(seasonName: String, format: String, minElo: Int, maxElo: Int = Int.MAX_VALUE): List<BattleRecord>
    suspend fun countBattles(seasonName: String, format: String, minElo: Int, maxElo: Int = Int.MAX_VALUE): Int
    suspend fun deleteOldRecords(beforeTimestamp: Long)
    suspend fun deleteBySeason(seasonName: String)

    suspend fun findRecentMatchesByPlayer(playerUuid: String, limit: Int = 20): List<BattleRecord>
    suspend fun countMatchesByPlayer(playerUuid: String): Int
}
