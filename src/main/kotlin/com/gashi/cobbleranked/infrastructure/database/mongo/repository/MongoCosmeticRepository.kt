package com.gashi.cobbleranked.infrastructure.database.mongo.repository

import com.gashi.cobbleranked.core.repository.CosmeticRepository
import com.gashi.shaded.mongodb.client.MongoDatabase
import com.gashi.shaded.mongodb.client.model.Filters
import com.gashi.shaded.mongodb.client.model.UpdateOptions
import com.gashi.shaded.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

class MongoCosmeticRepository(private val database: MongoDatabase) : CosmeticRepository {

    private val collection get() = database.getCollection("player_cosmetics")

    override suspend fun findOwned(uuid: UUID): Set<String> = withContext(Dispatchers.IO) {
        collection.find(Filters.eq("uuid", uuid.toString()))
            .map { it.getString("cosmetic_id") }
            .toList()
            .filterNotNull()
            .toSet()
    }

    override suspend fun findEquipped(uuid: UUID): Set<String> = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("equipped", true)
            )
        ).map { it.getString("cosmetic_id") }.toList().filterNotNull().toSet()
    }

    override suspend fun isOwned(uuid: UUID, cosmeticId: String): Boolean = withContext(Dispatchers.IO) {
        collection.find(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("cosmetic_id", cosmeticId)
            )
        ).first() != null
    }

    override suspend fun grant(uuid: UUID, cosmeticId: String): Boolean = withContext(Dispatchers.IO) {
        // $setOnInsert only: an existing row keeps its `equipped` value, so a re-grant can never
        // silently unequip what the player had on.
        val result = collection.updateOne(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("cosmetic_id", cosmeticId)
            ),
            Updates.combine(
                Updates.setOnInsert("equipped", false),
                Updates.setOnInsert("acquired_at", System.currentTimeMillis())
            ),
            UpdateOptions().upsert(true)
        )
        result.wasAcknowledged()
    }

    override suspend fun setEquipped(uuid: UUID, cosmeticId: String, equipped: Boolean): Unit = withContext(Dispatchers.IO) {
        collection.updateOne(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.eq("cosmetic_id", cosmeticId)
            ),
            Updates.set("equipped", equipped)
        )
        Unit
    }

    override suspend fun unequipAll(uuid: UUID, cosmeticIds: Collection<String>): Unit = withContext(Dispatchers.IO) {
        if (cosmeticIds.isEmpty()) return@withContext
        collection.updateMany(
            Filters.and(
                Filters.eq("uuid", uuid.toString()),
                Filters.`in`("cosmetic_id", cosmeticIds)
            ),
            Updates.set("equipped", false)
        )
        Unit
    }
}
