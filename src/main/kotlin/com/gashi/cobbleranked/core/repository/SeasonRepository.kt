package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.season.Season

interface SeasonRepository {
    suspend fun findCurrent(): Season?
    suspend fun find(seasonId: Int): Season?
    suspend fun create(season: Season): Int
    suspend fun update(season: Season)
    suspend fun markEnded(seasonId: Int)
    suspend fun findHistory(limit: Int): List<Season>
    /** Find the most recently ended season (for stats carryover on crash recovery) */
    suspend fun findLastEnded(): Season?
}
