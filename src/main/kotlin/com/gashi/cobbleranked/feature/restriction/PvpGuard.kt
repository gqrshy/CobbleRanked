package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.entity.Entity
import net.minecraft.entity.Tameable
import net.minecraft.entity.damage.DamageSource
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * PvP is never on for a player in ranked, whatever their PvP toggle says: no damage caused by another player (melee,
 * arrow, trident, thrown potion, tamed pet...) reaches them, and they deal none to other players. Not configurable.
 *
 * «In ranked» (2.4.21) = any restriction level (queue, ready check, arena; casual queues included), a registered
 * match (preparing or in progress), or a cross-region match being set up (host waiting, traveller leaving or just
 * arrived: GlobalQueueService.isBusy).
 *
 * Out of scope on purpose: environment traps with no author in the damage source (lava, fire, TNT/bed explosions,
 * dispensers, lingering poison ticks, channeled lightning). They are the same for any player with PvP off and are
 * left to the region/claim protections.
 */
object PvpGuard {
    private const val TARGET_KEY = "listener_target_in_ranked"
    private const val TARGET_DEFAULT = "§c¡Ese jugador está en ranked: no puedes atacarle!"
    private const val MESSAGE_EVERY_MS = 2_000L
    private const val PRUNE_ABOVE = 256
    private val lastMessage = ConcurrentHashMap<UUID, Long>()

    fun inRanked(uuid: UUID): Boolean =
        RestrictionService.isRestricted(uuid) ||
            ServiceLocator.battleCoordinator.isInMatch(uuid) ||
            ServiceLocator.globalQueue?.isBusy(uuid) == true

    /** True when damage from [attacker] to [victim] must be cancelled. Self-damage is never cancelled. */
    fun blocks(victim: UUID, attacker: UUID, inRanked: (UUID) -> Boolean = ::inRanked): Boolean =
        victim != attacker && (inRanked(victim) || inRanked(attacker))

    /** UUID of the player responsible for [source] (projectile owner included), or of a tamed pet's owner. */
    fun playerBehind(source: DamageSource): UUID? = playerOf(source.attacker) ?: playerOf(source.source)

    internal fun playerOf(e: Entity?): UUID? = when (e) {
        is PlayerEntity -> e.uuid
        is Tameable -> e.ownerUuid // known even while the owner is in another dimension or offline
        else -> null
    }

    /** Tells [attacker] why the hit did nothing, at most once every 2 s. */
    fun tell(attacker: ServerPlayerEntity) {
        val now = System.currentTimeMillis()
        val last = lastMessage[attacker.uuid]
        if (last != null && now - last < MESSAGE_EVERY_MS) return
        lastMessage[attacker.uuid] = now
        if (lastMessage.size > PRUNE_ABOVE) lastMessage.entries.removeIf { now - it.value >= MESSAGE_EVERY_MS }
        val text = if (inRanked(attacker.uuid)) {
            LangService.getText("listener_cannot_pvp")
        } else if (LangService.hasKey(TARGET_KEY)) {
            LangService.getText(TARGET_KEY)
        } else {
            Text.literal(TARGET_DEFAULT)
        }
        attacker.sendMessage(text, false)
    }
}
