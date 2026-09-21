package com.gashi.cobbleranked.core.repository

import java.util.UUID

/**
 * Ownership + equipped state for purchasable cosmetic battle effects.
 *
 * Lives in the shared database so a purchase made on one region is instantly valid on every other
 * one (same reason season stats/rewards live there).
 */
interface CosmeticRepository {

    /** Cosmetic ids this player owns. */
    suspend fun findOwned(uuid: UUID): Set<String>

    /** Cosmetic ids this player currently has equipped (at most one per trigger — service-enforced). */
    suspend fun findEquipped(uuid: UUID): Set<String>

    suspend fun isOwned(uuid: UUID, cosmeticId: String): Boolean

    /**
     * Record ownership. Idempotent: returns true if the player owns it after the call, whether or
     * not this call was the one that inserted it. NEVER un-equips an already-owned cosmetic.
     */
    suspend fun grant(uuid: UUID, cosmeticId: String): Boolean

    /** Equip or unequip one owned cosmetic. */
    suspend fun setEquipped(uuid: UUID, cosmeticId: String, equipped: Boolean)

    /** Unequip every listed cosmetic — used to clear the previous pick within a trigger category. */
    suspend fun unequipAll(uuid: UUID, cosmeticIds: Collection<String>)
}
