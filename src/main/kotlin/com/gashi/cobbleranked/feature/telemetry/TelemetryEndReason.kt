package com.gashi.cobbleranked.feature.telemetry

/**
 * 2.4.11-2.4.12 · The real cause of a close, stored by telemetry as `end_reason` when the game's [EndReason] does not
 * say it (the game keeps its own reason: ELO, queue penalties and the v1 verdict never see these). Each value is
 * passed by the branch that decides the close (BattleCoordinator.closeMatch `telemetryReason`). At most 16 characters
 * (column `end_reason VARCHAR(16)`).
 */
enum class TelemetryEndReason {
    /** Cobblemon's own forfeit (its battle UI): the game sees a normal victory (BATTLE_END). */
    FORFEIT,
    /** Automatic loss for inactivity (turn watchdog): the game sees FORFEIT for the queue penalty. */
    AFK,
    /** A player left during team or lead selection: the game closes it as ADMIN_CANCEL (no ELO). */
    DISCONNECT,
    /** The battle vanished from Cobblemon's registry with players still online (match clock or watchdog). */
    BATTLE_GONE,
    /** The battle engine stopped advancing and every nudge failed (watchdog). */
    ENGINE_STALL,
    /** Recovering a choice Showdown rejected threw: the stuck side loses (the game sees TIMEOUT). */
    RECOVERY_FAIL,
    /** Every Pokémon on both sides fainted (the game sees TIMEOUT; outcome DRAW). */
    KNOCKOUT
}
