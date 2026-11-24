package com.gashi.cobbleranked.feature.telemetry

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.9 · References to the battles of tracked ranked matches, taken on the server thread in the tick each battle
 * is created (BattleCoordinator.trackBattle). Cobblemon removes a battle from BattleRegistry on its own paths
 * (its player-disconnect handler runs before ours; a battle that ends by itself), and a close that reads the
 * battle after that (DISCONNECT forfeit, the battle timer closing a match whose battle disappeared, a cancel)
 * found nothing: had_battle = 1 with no turns, HP, teams or protocol. The held object is still readable
 * (the victory/flee events read the same kind of already-removed battle).
 *
 * Bounded and expiring: at most [maxHeld] entries; [remove] once the close read it; [retire] (every close) keeps an
 * entry only [retireMs] more (enough for the close's deferred server-thread read), and an entry never retired is
 * dropped after [maxAgeMs]. 2.4.10 · Expired entries are dropped by [sweep] (telemetry worker, once a minute), not only
 * when another battle is held or retired; [clear] when telemetry stops.
 * Only read on the server thread (MatchCapture); [T] is generic so the bookkeeping is testable without Cobblemon.
 */
internal class HeldBattles<T : Any>(
    private val maxHeld: Int = 512,
    private val retireMs: Long = 120_000L,
    private val maxAgeMs: Long = 4 * 60 * 60 * 1000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private class Entry<T>(val battle: T, @Volatile var until: Long)

    private val held = ConcurrentHashMap<UUID, Entry<T>>()

    /** Keep [battle] for [id]. False = not kept (cap reached after dropping expired entries). */
    fun hold(id: UUID, battle: T): Boolean {
        sweep()
        if (held.size >= maxHeld && !held.containsKey(id)) return false
        held[id] = Entry(battle, clock() + maxAgeMs)
        return true
    }

    /** The match closed: keep the entry only [retireMs] more, never longer than it already had. */
    fun retire(id: UUID?) {
        if (id != null) held[id]?.let { e -> e.until = minOf(e.until, clock() + retireMs) }
        sweep()
    }

    /** The held battle, unless it expired. */
    fun get(id: UUID): T? = held[id]?.takeIf { it.until > clock() }?.battle

    /** The close read this battle: drop the reference now. */
    fun remove(id: UUID?) {
        if (id != null) held.remove(id)
    }

    fun size(): Int = held.size

    fun clear() = held.clear()

    fun sweep() {
        val now = clock()
        held.entries.removeIf { it.value.until <= now }
    }
}
