package com.gashi.cobbleranked.feature.cosmetics

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticEffect
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticTrigger
import com.gashi.cobbleranked.integration.economy.SccBridge
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Outcome of an SCC purchase. Every branch is player-visible — nobody loses SCC silently. */
sealed class PurchaseResult {
    object Success : PurchaseResult()
    object AlreadyOwned : PurchaseResult()
    object Unavailable : PurchaseResult()
    data class Insufficient(val price: Int, val balance: Int) : PurchaseResult()
    /** Charged but the grant failed. [refunded] = whether the SCC made it back. */
    data class Failed(val refunded: Boolean, val price: Int) : PurchaseResult()
}

/**
 * Ownership, purchase and equip logic for cosmetic battle effects.
 *
 * The equipped set is CACHED per player: the K.O. hook fires mid-battle on the server thread and
 * must never block on JDBC. The cache is filled on join / after an equip and dropped on quit.
 */
object CosmeticService {

    private val config get() = ServiceLocator.config.cosmetics
    private val repo get() = ServiceLocator.cosmeticRepository

    /** uuid -> equipped effect per trigger. Read by the battle hooks (hot path, must stay sync). */
    private val equippedCache = ConcurrentHashMap<UUID, Map<CosmeticTrigger, CosmeticEffect>>()

    fun isEnabled(): Boolean = config.enabled

    /** Effects the player may equip: purchased, free (price 0), or unlocked by permission. */
    suspend fun availableToEquip(uuid: UUID): Set<String> {
        val owned = try { repo.findOwned(uuid) } catch (e: Exception) { emptySet() }
        val free = config.effects.filter { it.priceScc <= 0 }.map { it.id }
        return owned + free
    }

    suspend fun isUnlocked(uuid: UUID, effect: CosmeticEffect): Boolean {
        if (effect.priceScc <= 0) return true
        // Optional donor-rank style unlock: the permission grants it without an SCC purchase.
        if (effect.permission.isNotBlank()) {
            val online = ServiceLocator.server?.playerManager?.getPlayer(uuid)
            if (online != null && ServiceLocator.permissionService.hasPermission(online, effect.permission)) {
                return true
            }
        }
        return try { repo.isOwned(uuid, effect.id) } catch (e: Exception) { false }
    }

    /** Refresh the equipped cache for a player (call on join and after any equip change). */
    suspend fun refreshCache(uuid: UUID) {
        try {
            val equippedIds = repo.findEquipped(uuid)
            val map = equippedIds
                .mapNotNull { config.byId(it) }
                .associateBy { it.trigger }
            equippedCache[uuid] = map
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Cosmetics] Failed to load equipped effects for $uuid: ${e.message}")
        }
    }

    fun clearCache(uuid: UUID) {
        equippedCache.remove(uuid)
    }

    /** Hot path: the effect this player has equipped for [trigger], or null. Never hits the DB. */
    fun equippedFor(uuid: UUID, trigger: CosmeticTrigger): CosmeticEffect? {
        if (!config.enabled) return null
        return equippedCache[uuid]?.get(trigger)
    }

    /**
     * Buy an effect with SCC. Follows the DittoParty purchase pattern exactly:
     * guard → pre-check → ATOMIC charge → action → refund on failure.
     */
    suspend fun purchase(uuid: UUID, effect: CosmeticEffect): PurchaseResult {
        // 1. Guards — degrade cleanly when the feature or the SCC mod is unavailable.
        if (!config.enabled || !effect.purchasable) return PurchaseResult.Unavailable
        if (!SccBridge.available) return PurchaseResult.Unavailable

        // 2. Pre-check BEFORE touching currency.
        if (isUnlocked(uuid, effect)) return PurchaseResult.AlreadyOwned

        val price = effect.priceScc
        // 3. Atomic charge — the ONLY authoritative "did they pay?" check.
        if (!SccBridge.charge(uuid, price)) {
            return PurchaseResult.Insufficient(price, SccBridge.balance(uuid))
        }

        // 4. Action; refund if it fails after we already took the money.
        val granted = try {
            repo.grant(uuid, effect.id)
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[Cosmetics] grant failed after charging $price SCC (uuid=$uuid, effect=${effect.id})", e)
            false
        }
        if (!granted) {
            val refunded = SccBridge.refund(uuid, price)
            if (!refunded) {
                CobbleRankedMod.logger.error("[Cosmetics] CRITICAL: charged $price SCC but could NOT grant NOR refund — uuid=$uuid effect=${effect.id}")
            }
            return PurchaseResult.Failed(refunded, price)
        }

        CobbleRankedMod.logger.info("[Cosmetics] $uuid bought '${effect.id}' for $price SCC")
        return PurchaseResult.Success
    }

    /** Equip an effect, clearing any previous pick for the same trigger. */
    suspend fun equip(uuid: UUID, effect: CosmeticEffect): Boolean {
        if (!isUnlocked(uuid, effect)) return false
        return try {
            // Only one effect per trigger may be active.
            val sameTrigger = config.byTrigger(effect.trigger).map { it.id }
            repo.unequipAll(uuid, sameTrigger)
            // A free effect may have no ownership row yet — make sure one exists before equipping.
            repo.grant(uuid, effect.id)
            repo.setEquipped(uuid, effect.id, true)
            refreshCache(uuid)
            true
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[Cosmetics] equip failed (uuid=$uuid, effect=${effect.id})", e)
            false
        }
    }

    /** Unequip whatever is active for this trigger. */
    suspend fun unequip(uuid: UUID, trigger: CosmeticTrigger): Boolean {
        return try {
            repo.unequipAll(uuid, config.byTrigger(trigger).map { it.id })
            refreshCache(uuid)
            true
        } catch (e: Exception) {
            false
        }
    }
}
