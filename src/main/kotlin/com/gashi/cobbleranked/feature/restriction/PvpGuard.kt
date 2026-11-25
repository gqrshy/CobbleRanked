package com.gashi.cobbleranked.feature.restriction

import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.entity.Entity
import net.minecraft.entity.Tameable
import net.minecraft.entity.damage.DamageSource
import net.minecraft.entity.damage.DamageType
import net.minecraft.entity.damage.DamageTypes
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.registry.RegistryKey
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.19 · PvP is never on for a player in any ranked phase (queue, ready check, arena; casual queues included),
 * whatever their PvP toggle says: no damage caused by another player (melee, arrow, trident, thrown potion, tamed
 * pet...) reaches a ranked player, and a ranked player deals none to other players. Not configurable on purpose.
 *
 * 2.4.20 · Damage that arrives without an author although a player may have caused it (lingering/splash poison
 * ticks, bed/anchor/TNT explosions, channeled lightning, fireworks) never hurts a ranked player either. Self-damage
 * (own arrow, own potion) is allowed.
 */
object PvpGuard {
    private const val TARGET_KEY = "listener_target_in_ranked"
    private const val TARGET_DEFAULT = "§c¡Ese jugador está en ranked: no puedes atacarle!"
    private const val MESSAGE_EVERY_MS = 2_000L
    private const val PRUNE_ABOVE = 256
    private val lastMessage = ConcurrentHashMap<UUID, Long>()

    /** Damage types a player can cause without the damage source naming them. */
    private val UNATTRIBUTED: List<RegistryKey<DamageType>> = listOf(
        DamageTypes.MAGIC, DamageTypes.INDIRECT_MAGIC, DamageTypes.LIGHTNING_BOLT, DamageTypes.EXPLOSION,
        DamageTypes.PLAYER_EXPLOSION, DamageTypes.BAD_RESPAWN_POINT, DamageTypes.FIREWORKS,
    )

    /** True when damage from [attacker] to [victim] must be cancelled. Self-damage is never cancelled. */
    fun blocks(victim: UUID, attacker: UUID, inRanked: (UUID) -> Boolean = RestrictionService::isRestricted): Boolean =
        victim != attacker && (inRanked(victim) || inRanked(attacker))

    /**
     * Decision for one hit on a player [victim]: true = cancel. [attacker] is the player behind the source (or null),
     * [unattributed] whether the source is of a type a player could cause without being named.
     */
    fun cancels(
        victim: UUID, attacker: UUID?, unattributed: Boolean,
        inRanked: (UUID) -> Boolean = RestrictionService::isRestricted,
    ): Boolean = if (attacker != null) blocks(victim, attacker, inRanked) else unattributed && inRanked(victim)

    fun isUnattributedType(source: DamageSource): Boolean = UNATTRIBUTED.any { source.isOf(it) }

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
        val text = if (RestrictionService.isRestricted(attacker.uuid)) {
            LangService.getText("listener_cannot_pvp")
        } else if (LangService.hasKey(TARGET_KEY)) {
            LangService.getText(TARGET_KEY)
        } else {
            Text.literal(TARGET_DEFAULT)
        }
        attacker.sendMessage(text, false)
    }

    internal fun trackedForTest(): Int = lastMessage.size
}
