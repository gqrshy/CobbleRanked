package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.player.PlayerStats
import java.util.UUID

interface PlayerStatsRepository {
    suspend fun find(uuid: UUID): PlayerStats?
    suspend fun save(stats: PlayerStats)
    suspend fun delete(uuid: UUID)
    suspend fun findAll(): List<PlayerStats>
}
