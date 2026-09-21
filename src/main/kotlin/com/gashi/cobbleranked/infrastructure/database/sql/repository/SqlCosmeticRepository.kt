package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.repository.CosmeticRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.util.UUID

class SqlCosmeticRepository(private val db: SqlDatabase) : CosmeticRepository {

    override suspend fun findOwned(uuid: UUID): Set<String> =
        db.queryList(
            "SELECT cosmetic_id FROM player_cosmetics WHERE uuid = ?",
            uuid.toString()
        ) { it.getString("cosmetic_id") }.filterNotNull().toSet()

    override suspend fun findEquipped(uuid: UUID): Set<String> =
        db.queryList(
            "SELECT cosmetic_id FROM player_cosmetics WHERE uuid = ? AND equipped = TRUE",
            uuid.toString()
        ) { it.getString("cosmetic_id") }.filterNotNull().toSet()

    override suspend fun isOwned(uuid: UUID, cosmeticId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM player_cosmetics WHERE uuid = ? AND cosmetic_id = ?",
            uuid.toString(), cosmeticId
        ) { true } ?: false

    override suspend fun grant(uuid: UUID, cosmeticId: String): Boolean {
        // Idempotent by design: already-owned is a success, and we must never touch `equipped` on an
        // existing row (a re-grant must not silently unequip what the player had on).
        if (isOwned(uuid, cosmeticId)) return true
        return try {
            db.execute(
                "INSERT INTO player_cosmetics (uuid, cosmetic_id, equipped, acquired_at) VALUES (?, ?, ?, ?)",
                uuid.toString(), cosmeticId, false, System.currentTimeMillis()
            ) > 0
        } catch (e: Exception) {
            // Lost a race against a concurrent grant → the PK rejected the duplicate, which means
            // the player owns it anyway. Anything else is a real failure.
            isOwned(uuid, cosmeticId)
        }
    }

    override suspend fun setEquipped(uuid: UUID, cosmeticId: String, equipped: Boolean) {
        db.execute(
            "UPDATE player_cosmetics SET equipped = ? WHERE uuid = ? AND cosmetic_id = ?",
            equipped, uuid.toString(), cosmeticId
        )
    }

    override suspend fun unequipAll(uuid: UUID, cosmeticIds: Collection<String>) {
        if (cosmeticIds.isEmpty()) return
        val placeholders = cosmeticIds.joinToString(",") { "?" }
        val args = mutableListOf<Any>(uuid.toString())
        args.addAll(cosmeticIds)
        db.execute(
            "UPDATE player_cosmetics SET equipped = FALSE WHERE uuid = ? AND cosmetic_id IN ($placeholders)",
            *args.toTypedArray()
        )
    }
}
