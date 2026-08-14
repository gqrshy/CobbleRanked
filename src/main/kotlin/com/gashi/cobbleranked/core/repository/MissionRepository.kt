package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.mission.ClaimedMilestone
import com.gashi.cobbleranked.core.model.mission.PlayerMission
import java.util.UUID

interface MissionRepository {
    suspend fun find(uuid: UUID, missionId: String): PlayerMission?
    suspend fun save(mission: PlayerMission)
    suspend fun findAllByPlayer(uuid: UUID): List<PlayerMission>
    suspend fun resetDaily(uuid: UUID)
    suspend fun resetWeekly(uuid: UUID)
    // Idempotent: only rows with last_reset_at < cutoffEpochMs are reset, so re-running after a restart is safe.
    suspend fun resetAllDaily(cutoffEpochMs: Long)
    suspend fun resetAllWeekly(cutoffEpochMs: Long)

    suspend fun tryClaimMission(uuid: UUID, missionId: String): Boolean

    suspend fun isMilestoneClaimed(uuid: UUID, milestoneId: String): Boolean
    suspend fun claimMilestone(uuid: UUID, milestoneId: String): Boolean
    suspend fun getClaimedMilestones(uuid: UUID): Set<String>
    suspend fun resetAllMilestones()
}
