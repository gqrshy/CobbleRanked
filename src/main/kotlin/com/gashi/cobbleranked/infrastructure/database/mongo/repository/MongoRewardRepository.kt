package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.core.repository.RewardRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.FindOneAndUpdateOptions
import com.gashi.shaded.mongodb.client.model.ReturnDocument
import com.gashi.shaded.mongodb.client.model.UpdateOptions
import com.gashi.shaded.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.gashi.shaded.bson.Document
import java.util.UUID

class MongoRewardRepository(private val database: MongoDatabase) : RewardRepository {

    private val collection get() = database.getCollection("pending_rewards")

    override suspend fun findSeasonRewardIds(uuid: UUID, formatName: String, seasonName: String): List<String> = withContext(Dispatchers.IO) {
        val prefix = "season_${formatName}_"
        collection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("season_name", seasonName),
                Filters.eq("reward_type", "season")
            )
        ).map { it.getString("id") }
            .toList()
            .filterNotNull()
            .filter { it.startsWith(prefix) }
    }

    override suspend fun findPendingRewards(uuid: UUID): List<PendingReward> = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("claimed", false)
            )
        ).map { it.toPendingReward() }.toList()
    }

    override suspend fun addPendingRewardKeepingCommands(reward: PendingReward): Boolean = withContext(Dispatchers.IO) {
        val result = collection.updateOne(
            Filters.eq("id", reward.id),
            Updates.combine(
                Updates.setOnInsert("uuid", reward.uuid.toString()),
                Updates.setOnInsert("season_name", reward.seasonName),
                Updates.setOnInsert("reward_type", reward.rewardType),
                Updates.setOnInsert("commands", reward.commands),
                Updates.setOnInsert("created_at", reward.createdAt),
                Updates.setOnInsert("claimed", reward.claimed)
            ),
            UpdateOptions().upsert(true)
        )
        result.wasAcknowledged()
    }

    override suspend fun addPendingReward(reward: PendingReward): Boolean = withContext(Dispatchers.IO) {
        // CRITICAL: `claimed` uses $setOnInsert so it is written ONLY when inserting a new doc.
        // On an existing doc (re-queue from a second distribution run / redistribute / carryover)
        // the command list is refreshed but the `claimed` flag is left untouched — an already
        // claimed reward must NOT be re-armed for a second claim. Mirrors the SQL upsertPreserving.
        val result = collection.updateOne(
            Filters.eq("id", reward.id),
            Updates.combine(
                Updates.set("uuid", reward.uuid.toString()),
                Updates.set("season_name", reward.seasonName),
                Updates.set("reward_type", reward.rewardType),
                Updates.set("commands", reward.commands),
                // created_at + claimed use $setOnInsert so a re-queue never resets the expiry clock
                // nor un-claims an already-claimed reward.
                Updates.setOnInsert("created_at", reward.createdAt),
                Updates.setOnInsert("claimed", reward.claimed)
            ),
            UpdateOptions().upsert(true)
        )
        result.wasAcknowledged()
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

    override suspend fun wasDelivered(uuid: UUID, rewardId: String): Boolean = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("id", rewardId),
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("claimed", true)
            )
        ).first() != null
    }

    override suspend fun deleteAllForPlayer(uuid: UUID): Int = withContext(Dispatchers.IO) {
        val result = collection.deleteMany(Filters.eq("uuid", uuid.toString()))
        result.deletedCount.toInt()
    }

    override suspend fun deleteExpired(maxAgeMillis: Long): Int = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        val result = collection.deleteMany(
            Filters.and(
                Filters.eq("claimed", false),
                Filters.gt("created_at", 0L),
                Filters.lt("created_at", cutoff)
            )
        )
        result.deletedCount.toInt()
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun tryClaimAndGetCommands(rewardId: String): List<String>? = withContext(Dispatchers.IO) {
        // Atomic findOneAndUpdate: only matches if claimed=false, then sets claimed=true
        // Returns the original document (before update) if match found, null otherwise
        val doc = collection.findOneAndUpdate(
            Filters.and(
                Filters.eq("id", rewardId),
                Filters.eq("claimed", false)
            ),
            Updates.set("claimed", true),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE)
        )

        // If doc is null, either reward doesn't exist or was already claimed
        doc?.let { (it.get("commands") as? List<String>) ?: emptyList() }
    }

    override suspend fun findUnclaimedBySeason(seasonName: String): List<PendingReward> = withContext(Dispatchers.IO) {
        collection.find(Filters.and(Filters.eq("season_name", seasonName), Filters.eq("claimed", false)))
            .map { it.toPendingReward() }.toList()
    }

    override suspend fun findById(rewardId: String): PendingReward? = withContext(Dispatchers.IO) {
        collection.find(Filters.eq("id", rewardId)).first()?.toPendingReward()
    }

    @Suppress("UNCHECKED_CAST")
    // MongoDB backend is out of scope for Buzón tickets (production runs MariaDB): [huella] is not checked here.
    override suspend fun tryClaimForOwnerAndGetCommands(rewardId: String, owner: UUID, emision: Long?, huella: String?, ficha: String?): List<String>? = withContext(Dispatchers.IO) {
        check(ficha == null) { "claim proofs need the SQL storage" }
        val doc = collection.findOneAndUpdate(
            Filters.and(
                Filters.eq("id", rewardId),
                Filters.eq("uuid", owner.toString()),
                Filters.eq("claimed", false),
                if (emision != null) Filters.eq("created_at", emision) else Filters.empty()
            ),
            Updates.set("claimed", true),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE)
        )
        doc?.let { (it.get("commands") as? List<String>) ?: emptyList() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Document.toPendingReward(): PendingReward {
        val createdAtRaw = (get("created_at") as? Number)?.toLong() ?: 0L
        return PendingReward(
            id = getString("id"),
            uuid = UUID.fromString(getString("uuid")),
            seasonName = getString("season_name") ?: "",
            rewardType = getString("reward_type"),
            commands = (get("commands") as? List<String>) ?: emptyList(),
            claimed = getBoolean("claimed", false),
            createdAt = if (createdAtRaw > 0L) createdAtRaw else System.currentTimeMillis()
        )
    }
}
