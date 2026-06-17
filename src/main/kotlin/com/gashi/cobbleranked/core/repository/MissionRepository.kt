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
    suspend fun resetAllDaily()
    suspend fun resetAllWeekly()

    /**
     * Atomically claim a mission reward. Returns true only if the mission was
     * completed but not yet claimed, and this call successfully marked it claimed.
     * This prevents TOCTOU double-claim vulnerabilities.
     */
    suspend fun tryClaimMission(uuid: UUID, missionId: String): Boolean

    // Milestone operations
    suspend fun isMilestoneClaimed(uuid: UUID, milestoneId: String): Boolean
    suspend fun claimMilestone(uuid: UUID, milestoneId: String): Boolean
    suspend fun getClaimedMilestones(uuid: UUID): Set<String>
    suspend fun resetAllMilestones()

    /**
     * Wipe milestone claim history for a single player. Used by `/rankedadmin rewards resetAll`.
     */
    suspend fun resetClaimedMilestones(uuid: UUID): Int
}
