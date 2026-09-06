package com.gashi.cobbleranked.feature.restriction

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Marks the teleports the mod performs ITSELF, so the block on player teleports does not shoot us
 * in the foot.
 *
 * Blocking teleportation during a ranked match has to be unconditional to be worth anything: the
 * point is that no command, plugin, portal or pearl can pull a player out of the arena mid-battle
 * and leave the match half-dead. But CobbleRanked teleports players itself — into the arena at the
 * start, out of it at the end, and via the admin command — and the restriction level is already
 * ARENA by then, so a naive block would cancel our own teleports and no match could ever start.
 *
 * Hence an explicit allow-list rather than a "trust the caller" heuristic: our call sites wrap
 * themselves in [allowing], everything else is denied. Re-entrant (a counter, not a flag) so nested
 * calls cannot clear the permission early, and always released in a finally.
 */
object TeleportGuard {

    private val allowed = ConcurrentHashMap<UUID, Int>()

    /** Run [block] with teleportation temporarily permitted for [uuid]. */
    fun <T> allowing(uuid: UUID, block: () -> T): T {
        allowed.merge(uuid, 1, Int::plus)
        try {
            return block()
        } finally {
            allowed.computeIfPresent(uuid) { _, depth -> if (depth <= 1) null else depth - 1 }
        }
    }

    /** True while a mod-initiated teleport is in flight for this player. */
    fun isAllowed(uuid: UUID): Boolean = allowed.containsKey(uuid)

    fun clear(uuid: UUID) {
        allowed.remove(uuid)
    }
}
