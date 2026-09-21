package com.gashi.cobbleranked.infrastructure.database

import com.gashi.cobbleranked.core.repository.*

enum class DatabaseType { SQLITE, MYSQL, MONGODB }

interface Database : AutoCloseable {
    val playerStatsRepository: PlayerStatsRepository
    val formatStatsRepository: FormatStatsRepository
    val seasonRepository: SeasonRepository
    val rewardRepository: RewardRepository
    val missionRepository: MissionRepository
    val usageStatsRepository: UsageStatsRepository
    val cosmeticRepository: CosmeticRepository

    suspend fun initialize()
    suspend fun isConnected(): Boolean
    fun getDatabaseType(): DatabaseType
}
