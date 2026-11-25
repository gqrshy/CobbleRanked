package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.mission.PlayerMission
import com.gashi.cobbleranked.core.repository.MissionRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.ReplaceOptions
import com.gashi.shaded.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document
import java.time.Instant
import java.util.UUID
import java.util.regex.Pattern

class MongoMissionRepository(private val database: MongoDatabase) : MissionRepository {

    private val missionsCollection get() = database.getCollection("player_missions")
    private val milestonesCollection get() = database.getCollection("claimed_milestones")

    override suspend fun find(uuid: UUID, missionId: String): PlayerMission? = withContext(Dispatchers.IO) {
        missionsCollection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("mission_id", missionId)
            )
        ).first()?.toPlayerMission()
    }

    override suspend fun save(mission: PlayerMission): Unit = withContext(Dispatchers.IO) {
        val doc = Document()
            .append("uuid", mission.uuid.toString())
            .append("mission_id", mission.missionId)
            .append("progress", mission.progress)
            .append("completed", mission.completed)
            .append("claimed", mission.claimed)
            .append("current_streak", mission.currentStreak)
            .append("last_reset_at", mission.lastResetAt.toEpochMilli())

        missionsCollection.replaceOne(
            Filters.and(
                Filters.eq("uuid", mission.uuid.toString()),
                Filters.eq("mission_id", mission.missionId)
            ),
            doc,
            ReplaceOptions().upsert(true)
        )
    }

    override suspend fun findAllByPlayer(uuid: UUID): List<PlayerMission> = withContext(Dispatchers.IO) {
        missionsCollection.find(Filters.eq("uuid", uuid.toString()))
            .map { it.toPlayerMission() }
            .toList()
    }

    override suspend fun resetDaily(uuid: UUID): Unit = withContext(Dispatchers.IO) {
        resetByPrefix(uuid, "daily_")
    }

    override suspend fun resetWeekly(uuid: UUID): Unit = withContext(Dispatchers.IO) {
        resetByPrefix(uuid, "weekly_")
    }

    override suspend fun resetAllDaily(): Unit = withContext(Dispatchers.IO) {
        resetAllByPrefix("daily_")
    }

    override suspend fun resetAllWeekly(): Unit = withContext(Dispatchers.IO) {
        resetAllByPrefix("weekly_")
    }

    private fun resetByPrefix(uuid: UUID, prefix: String) {
        missionsCollection.updateMany(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.regex("mission_id", Pattern.compile("^$prefix"))
            ),
            Updates.combine(
                Updates.set("progress", 0),
                Updates.set("completed", false),
                Updates.set("claimed", false),
                Updates.set("current_streak", 0),
                Updates.set("last_reset_at", Instant.now().toEpochMilli())
            )
        )
    }

    private fun resetAllByPrefix(prefix: String) {
        missionsCollection.updateMany(
            Filters.regex("mission_id", Pattern.compile("^$prefix")),
            Updates.combine(
                Updates.set("progress", 0),
                Updates.set("completed", false),
                Updates.set("claimed", false),
                Updates.set("current_streak", 0),
                Updates.set("last_reset_at", Instant.now().toEpochMilli())
            )
        )
    }

    override suspend fun tryClaimMission(uuid: UUID, missionId: String, ficha: String?): Boolean =
        withContext(Dispatchers.IO) {
            check(ficha == null) { "claim proofs need the SQL storage" }
            // Atomically update: only succeeds if completed=true and claimed=false
            val result = missionsCollection.updateOne(
                Filters.and(
                    Filters.eq("uuid", uuid.toString()),
                    Filters.eq("mission_id", missionId),
                    Filters.eq("completed", true),
                    Filters.eq("claimed", false)
                ),
                Updates.set("claimed", true)
            )
            result.modifiedCount > 0
        }

    override suspend fun isMilestoneClaimed(uuid: UUID, milestoneId: String): Boolean =
        withContext(Dispatchers.IO) {
            milestonesCollection.find(
                Filters.and(
                    Filters.eq("uuid", uuid.toString()),
                    Filters.eq("milestone_id", milestoneId)
                )
            ).first() != null
        }

    override suspend fun claimMilestone(uuid: UUID, milestoneId: String, ficha: String?): Boolean =
        withContext(Dispatchers.IO) {
            check(ficha == null) { "claim proofs need the SQL storage" }
            // Atomic insert - relies on unique index to prevent duplicates
            // If duplicate key error occurs, the milestone was already claimed
            try {
                val doc = Document()
                    .append("uuid", uuid.toString())
                    .append("milestone_id", milestoneId)
                    .append("claimed_at", Instant.now().toEpochMilli())

                milestonesCollection.insertOne(doc)
                true
            } catch (e: com.gashi.shaded.mongodb.MongoWriteException) {
                // Duplicate key error (code 11000) means already claimed
                false
            } catch (e: Exception) {
                false
            }
        }

    override suspend fun getClaimedMilestones(uuid: UUID): Set<String> = withContext(Dispatchers.IO) {
        milestonesCollection.find(Filters.eq("uuid", uuid.toString()))
            .map { it.getString("milestone_id") }
            .toSet()
    }

    override suspend fun resetAllMilestones(): Unit = withContext(Dispatchers.IO) {
        milestonesCollection.deleteMany(Filters.empty())
    }

    override suspend fun resetClaimedMilestones(uuid: UUID): Int = withContext(Dispatchers.IO) {
        milestonesCollection.deleteMany(Filters.eq("uuid", uuid.toString())).deletedCount.toInt()
    }

    private fun Document.toPlayerMission() = PlayerMission(
        uuid = UUID.fromString(getString("uuid")),
        missionId = getString("mission_id"),
        progress = getInteger("progress", 0),
        completed = getBoolean("completed", false),
        claimed = getBoolean("claimed", false),
        currentStreak = getInteger("current_streak", 0),
        lastResetAt = Instant.ofEpochMilli(getLong("last_reset_at") ?: System.currentTimeMillis())
    )
}
