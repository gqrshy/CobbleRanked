package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.entity.Entity
import net.minecraft.entity.Tameable
import net.minecraft.entity.damage.DamageSource
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.19 · PvP is never on for a player in any ranked phase (queue, ready check, arena), whatever their PvP toggle
 * says: no damage caused by a player (melee, arrow, trident, thrown potion, tamed pet...) reaches a ranked player,
 * and a ranked player deals none to other players. Not configurable on purpose.
 */
object PvpGuard {
    private const val TARGET_KEY = "listener_target_in_ranked"
    private const val TARGET_DEFAULT = "§c¡Ese jugador está en ranked: no puedes atacarle!"
    private const val MESSAGE_EVERY_MS = 2_000L
    private val lastMessage = ConcurrentHashMap<UUID, Long>()

    /** True when damage from [attacker] to [victim] must be cancelled. */
    fun blocks(victim: UUID, attacker: UUID, inRanked: (UUID) -> Boolean = RestrictionService::isRestricted): Boolean =
        inRanked(victim) || inRanked(attacker)

    /** The player responsible for [source] (projectile owner included), or that of a tamed pet; null otherwise. */
    fun playerBehind(source: DamageSource): ServerPlayerEntity? = playerOf(source.attacker ?: source.source)

    internal fun playerOf(e: Entity?): ServerPlayerEntity? = when (e) {
        is ServerPlayerEntity -> e
        is Tameable -> e.owner as? ServerPlayerEntity
        else -> null
    }

    /** Tells [attacker] why the hit did nothing, at most once every 2 s. */
    fun tell(attacker: ServerPlayerEntity) {
        val now = System.currentTimeMillis()
        val last = lastMessage[attacker.uuid]
        if (last != null && now - last < MESSAGE_EVERY_MS) return
        lastMessage[attacker.uuid] = now
        val text = if (RestrictionService.isRestricted(attacker.uuid)) {
            LangService.getText("listener_cannot_pvp")
        } else if (LangService.hasKey(TARGET_KEY)) {
            LangService.getText(TARGET_KEY)
        } else {
            Text.literal(TARGET_DEFAULT)
        }
        attacker.sendMessage(text, false)
    }

}
