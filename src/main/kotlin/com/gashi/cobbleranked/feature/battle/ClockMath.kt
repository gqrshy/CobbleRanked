package com.gashi.cobbleranked.feature.battle

import java.util.UUID

/**
 * One player's chess clock, charged in REAL elapsed time (milliseconds), not whole seconds.
 * Pure logic, no Minecraft types, so it is unit-tested directly. Not thread-safe by itself:
 * PlayerTimerService guards each instance with `synchronized`.
 *
 * - [start] opens a thinking window (a re-start while already running keeps the original start,
 *   so re-arming a turn can never refund time already spent).
 * - [stop] charges the window; [creditIncrement] adds the per-move increment, capped at the
 *   starting budget. The server's own auto-pick on an expired turn passes false: not playing must
 *   not refill the clock.
 */
class PlayerClock(private val budgetMs: Long, private val incrementMs: Long) {
    private var bankMs: Long = budgetMs
    private var runningSinceMs: Long? = null
    private var usedMs: Long = 0

    val isRunning: Boolean get() = runningSinceMs != null

    fun start(nowMs: Long) {
        if (runningSinceMs == null) runningSinceMs = nowMs
    }

    /** @return true if a running window was closed. */
    fun stop(nowMs: Long, creditIncrement: Boolean): Boolean {
        val since = runningSinceMs ?: return false
        val spent = (nowMs - since).coerceAtLeast(0)
        bankMs -= spent
        usedMs += spent
        runningSinceMs = null
        // Reaching zero is final: a move (or the server's auto-pick) that lands after the clock
        // ran out does not earn the increment back and does not undo the loss.
        if (bankMs <= 0) {
            exhausted = true
        } else if (creditIncrement && incrementMs > 0) {
            bankMs = (bankMs + incrementMs).coerceAtMost(budgetMs)
        }
        return true
    }

    /** True once the clock has reached zero (sticky): this player has lost on time. */
    var exhausted: Boolean = false
        private set

    /** Live check: the clock is at zero now, or reached it earlier. */
    fun isOut(nowMs: Long): Boolean = exhausted || remainingMs(nowMs) <= 0

    fun remainingMs(nowMs: Long): Long {
        val since = runningSinceMs ?: return bankMs
        return bankMs - (nowMs - since).coerceAtLeast(0)
    }

    /** Total thinking time this player has consumed so far (live window included). */
    fun usedMs(nowMs: Long): Long {
        val since = runningSinceMs ?: return usedMs
        return usedMs + (nowMs - since).coerceAtLeast(0)
    }
}

/**
 * Who wins when the overall MATCH timer runs out.
 *
 * 1. Stall rule: if one player has used clearly more of their own thinking time than the other
 *    (at least [marginMs] more AND at least [ratio] times as much), that player loses, even if
 *    ahead on the board. Playing slowly to run the match timer out can never win.
 * 2. Otherwise official VGC order: Pokemon remaining, then % HP remaining, then a draw.
 */
object MatchTimerTiebreak {
    data class Standing(val uuid: UUID, val alive: Int, val hpFraction: Double, val usedMs: Long?)

    sealed class Outcome {
        data class Win(val winner: UUID, val loser: UUID, val byStall: Boolean) : Outcome()
        object Draw : Outcome()
    }

    fun decide(a: Standing, b: Standing, marginMs: Long, ratio: Double): Outcome {
        val ua = a.usedMs
        val ub = b.usedMs
        if (ua != null && ub != null && marginMs > 0) {
            val (slow, fast) = if (ua >= ub) a to b else b to a
            val slowUsed = slow.usedMs!!
            val fastUsed = fast.usedMs!!
            val bigGap = slowUsed - fastUsed >= marginMs
            val bigRatio = ratio <= 1.0 || slowUsed >= fastUsed * ratio
            if (bigGap && bigRatio) return Outcome.Win(fast.uuid, slow.uuid, byStall = true)
        }
        if (a.alive != b.alive) {
            return if (a.alive > b.alive) Outcome.Win(a.uuid, b.uuid, false) else Outcome.Win(b.uuid, a.uuid, false)
        }
        if (kotlin.math.abs(a.hpFraction - b.hpFraction) >= 1e-6) {
            return if (a.hpFraction > b.hpFraction) Outcome.Win(a.uuid, b.uuid, false) else Outcome.Win(b.uuid, a.uuid, false)
        }
        return Outcome.Draw
    }
}
