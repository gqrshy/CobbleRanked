package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.core.repository.RewardRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.FindOneAndUpdateOptions
import com.gashi.shaded.mongodb.client.model.ReplaceOptions
import com.gashi.shaded.mongodb.client.model.ReturnDocument
import com.gashi.shaded.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document
import java.util.UUID

class MongoRewardRepository(private val database: MongoDatabase) : RewardRepository {

    private val collection get() = database.getCollection("pending_rewards")

    override suspend fun findPendingRewards(uuid: UUID): List<PendingReward> = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("claimed", false)
            )
        ).map { it.toPendingReward() }.toList()
    }

    override suspend fun addPendingReward(reward: PendingReward): Boolean = withContext(Dispatchers.IO) {
        val doc = Document()
            .append("id", reward.id)
            .append("uuid", reward.uuid.toString())
            .append("season_name", reward.seasonName)
            .append("reward_type", reward.rewardType)
            .append("commands", reward.commands)
            .append("claimed", reward.claimed)
            .append("executed", reward.executed)

        val result = collection.replaceOne(
            Filters.eq("id", reward.id),
            doc,
            ReplaceOptions().upsert(true)
        )
        result.wasAcknowledged()
    }

    override suspend fun tryInsertPending(reward: PendingReward): Boolean = withContext(Dispatchers.IO) {
        val doc = Document()
            .append("id", reward.id)
            .append("uuid", reward.uuid.toString())
            .append("season_name", reward.seasonName)
            .append("reward_type", reward.rewardType)
            .append("commands", reward.commands)
            .append("claimed", reward.claimed)
            .append("executed", reward.executed)
        try {
            collection.insertOne(doc)
            true
        } catch (e: com.gashi.shaded.mongodb.MongoWriteException) {
            false
        }
    }

    override suspend fun markClaimed(rewardId: String): Boolean = withContext(Dispatchers.IO) {
        val result = collection.updateOne(
            Filters.eq("id", rewardId),
            Updates.set("claimed", true)
        )
        result.modifiedCount > 0
    }

    override suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("id", rewardId),
                Filters.eq("uuid", uuid.toString())
            )
        ).first() != null
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun tryClaimAndGetCommands(rewardId: String): List<String>? = withContext(Dispatchers.IO) {
        val doc = collection.findOneAndUpdate(
            Filters.and(
                Filters.eq("id", rewardId),
                Filters.eq("claimed", false)
            ),
            Updates.set("claimed", true),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE)
        )

        doc?.let { (it.get("commands") as? List<String>) ?: emptyList() }
    }

    override suspend fun findClaimedNotExecuted(uuid: UUID): List<PendingReward> = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("claimed", true),
                Filters.eq("executed", false)
            )
        ).map { it.toPendingReward() }.toList()
    }

    override suspend fun markExecuted(rewardId: String): Boolean = withContext(Dispatchers.IO) {
        val result = collection.updateOne(
            Filters.eq("id", rewardId),
            Updates.set("executed", true)
        )
        result.modifiedCount > 0
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun tryMarkExecutedAndGetCommands(rewardId: String): List<String>? = withContext(Dispatchers.IO) {
        val doc = collection.findOneAndUpdate(
            Filters.and(
                Filters.eq("id", rewardId),
                Filters.eq("executed", false)
            ),
            Updates.set("executed", true),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE)
        )
        doc?.let { (it.get("commands") as? List<String>) ?: emptyList() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Document.toPendingReward() = PendingReward(
        id = getString("id"),
        uuid = UUID.fromString(getString("uuid")),
        seasonName = getString("season_name") ?: "",
        rewardType = getString("reward_type"),
        commands = (get("commands") as? List<String>) ?: emptyList(),
        claimed = getBoolean("claimed", false),
        executed = if (containsKey("executed")) getBoolean("executed", false) else getBoolean("claimed", false)
    )
}
