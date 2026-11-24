package com.gashi.cobbleranked.feature.battle

import java.util.UUID

/**
 * 2.4.16 · One close per match, and the «a player left during team/lead selection» mark, decided in one step
 * (Codex closing review 14). A mark can only be added while no close was admitted for the match; the close that
 * is admitted takes the mark in the same step, so whichever close wins (the server-thread DISCONNECT close or the
 * selector's cancelMatch) sees it, and no mark outlives its match. Telemetry only: the game result never reads it.
 */
internal class CloseAdmission {
    private val ending = HashSet<UUID>()
    private val left = HashSet<UUID>()

    /** Marks [id] when no close was admitted for it yet and [eligible] (registered, in selection) holds now. */
    @Synchronized
    fun noteLeft(id: UUID, eligible: () -> Boolean) {
        if (id !in ending && eligible()) left.add(id)
    }

    /** null = another close already holds [id]; otherwise admitted, and whether a player left during selection. */
    @Synchronized
    fun admit(id: UUID): Boolean? = if (!ending.add(id)) null else left.remove(id)

    /** The admitted close finished (or gave up): the match may be closed again only if it is still registered. */
    @Synchronized
    fun release(id: UUID) { ending.remove(id) }

    @Synchronized
    fun isEnding(id: UUID): Boolean = id in ending

    /** A match dropped without a close (server stop): forget its mark. */
    @Synchronized
    fun forget(id: UUID) { left.remove(id) }

    /** Tests: marks still held. */
    @Synchronized
    internal fun marks(): Int = left.size
}
