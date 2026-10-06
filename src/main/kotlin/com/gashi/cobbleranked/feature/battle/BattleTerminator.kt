package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.battles.BattleRegistry
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Ends a Cobblemon battle with a DECISIVE loser, using the simulator's own surrender lever.
 *
 * WHY THIS EXISTS
 * ---------------
 * Every forced ending in this mod used to go through `PokemonBattle.stop()`, and that is what made
 * timed-out battles "not end properly":
 *
 *   stop()  @8  ldc ">forcetie"   @13 writeShowdownAction   @17 end()
 *
 * It tells the simulator the game was a TIE, and Showdown answers with `|tie|` — but
 * ShowdownInterpreter registers parsers for `faint`, `turn` and `win` only. There is NO `tie`
 * parser, so that message falls into the void: no winners are set, BATTLE_VICTORY never fires and
 * Cobblemon's natural teardown never runs, while the plugin separately applies a win and a loss.
 * The simulator and the mod end up telling two different stories about the same match.
 *
 * THE CORRECT LEVER
 * -----------------
 * `>forcelose <showdownId>` — which is not something we invented: it is exactly what Cobblemon's own
 * `PokemonBattle.checkForfeit()` writes (the `">forcelose "` constant lives in that same
 * class). It is the game's surrender button. Showdown maps it to `Battle.lose(side)`, which returns
 * `win(side.foe)` and emits `|win|` — and `win` DOES have a parser, so the whole natural chain runs:
 * setWinners/setLosers, BATTLE_VICTORY, end(), BattleEndPacket, closeBattle, and the JS-side
 * teardown too.
 *
 * Deliberately NOT `>forcewin`: on a bad token its branch leaves the simulator with `ended = true`
 * and a tie, which is unrecoverable. `>forcelose` with a bad token is a plain no-op — it fails safe,
 * and our watchdog still gets a turn.
 */
object BattleTerminator {

    private val logger = LoggerFactory.getLogger("CobbleRanked-BattleEnd")

    /** Showdown side ids are always p1..p9; anything else means we resolved the wrong thing. */
    private val SHOWDOWN_ID = Regex("^p[1-9]$")

    /**
     * Make [loserUuid] lose [battleId] inside the simulator, so Cobblemon runs its own victory
     * teardown for the opponent.
     *
     * MUST be called on the server thread: writeShowdownAction reaches GraalJS and the resulting
     * `|win|` is interpreted re-entrantly on the same thread.
     *
     * Callers must capture any HP/fainted snapshot BEFORE calling this — `>forcelose` does not
     * faint anybody, so the loser keeps their HP and a snapshot taken afterwards is still accurate,
     * but the battle may be torn down by the time you look.
     *
     * @return true if the surrender was written; false if the battle was gone, already ended, not
     *         started, or the actor could not be resolved — in which case the caller must close the
     *         match on the plugin side by itself.
     */
    fun forceLoss(battleId: UUID, loserUuid: UUID): Boolean {
        return try {
            val battle = BattleRegistry.getBattle(battleId) ?: run {
                logger.debug("[BattleEnd] battle $battleId ya no existe; cierre solo del lado del mod")
                return false
            }
            if (battle.ended) {
                logger.debug("[BattleEnd] battle $battleId ya terminada; cierre solo del lado del mod")
                return false
            }
            // side.foe is only wired up in Battle.start(); forcing a loss before that would resolve
            // to an undefined opponent.
            if (!battle.started) {
                logger.warn("[BattleEnd] battle $battleId aun no ha arrancado; no se fuerza la derrota")
                return false
            }

            val loser = battle.actors.firstOrNull { actor ->
                actor.getPlayerUUIDs().any { it == loserUuid }
            } ?: run {
                logger.warn("[BattleEnd] no encuentro al actor de $loserUuid en battle $battleId")
                return false
            }

            // getShowdownId() is lateinit: reading it too early throws instead of returning null.
            val showdownId = try {
                loser.showdownId
            } catch (e: Exception) {
                logger.warn("[BattleEnd] showdownId no inicializado para $loserUuid: ${e.message}")
                return false
            }
            if (!SHOWDOWN_ID.matches(showdownId)) {
                logger.warn("[BattleEnd] showdownId inesperado '$showdownId' para $loserUuid; abortando")
                return false
            }

            // Repose the drain gate first. tick() bails at `ifeq` on dispatchResult before it ever
            // polls the queue, so on a battle that is already hung the |win| would just sit in the
            // queue unexecuted and we would have surrendered for nothing.
            battle.dispatchResult = com.cobblemon.mod.common.battles.dispatch.GO

            // Order matters and is NOT the usual ">p1 <action>" shape: Cobblemon's own checkForfeit
            // builds ">forcelose " + showdownId (constant ">forcelose " in PokemonBattle), and
            // the stream parses `case "forcelose": battle.lose(message)` with the side id as the
            // message. Writing ">p1 forcelose" would be an unknown command and do nothing.
            battle.writeShowdownAction(">forcelose $showdownId")
            logger.info("[BattleEnd] derrota forzada en battle $battleId para $loserUuid ($showdownId)")
            true
        } catch (e: Exception) {
            logger.error("[BattleEnd] fallo forzando la derrota de $loserUuid en battle $battleId: ${e.message}", e)
            false
        }
    }

    /**
     * True when Showdown has already decided this battle (`|win|` or `|tie`) but Cobblemon has not
     * finished it yet: WinInstruction announces the result and waits ~2 s before battle.end() and
     * BATTLE_VICTORY. A timer firing in that window must not overwrite the real result.
     */
    fun hasPendingResult(battle: PokemonBattle): Boolean {
        if (battle.ended) return true
        return try {
            battle.showdownMessages.takeLast(3).any { message ->
                message.lineSequence().any { it.startsWith("|win|") || it == "|tie" || it.startsWith("|tie|") }
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Tear a battle down without claiming any result — for draws and cancellations.
     *
     * Uses [PokemonBattle.end] directly instead of [PokemonBattle.stop]: `end()` is the half that
     * actually cleans up (BattleEndPacket + closeBattle), while `stop()` first writes `>forcetie`
     * to a stream that may already be closed, producing an uninterpreted `|tie|` at best and a
     * TypeError inside Graal at worst (`sendBattleMessage` looks the battle up and calls `.write()`
     * with no null check, unlike `endBattle`).
     */
    fun endWithoutResult(battle: PokemonBattle) {
        try {
            if (battle.ended) return
            battle.dispatchResult = com.cobblemon.mod.common.battles.dispatch.GO
            battle.end()
        } catch (e: Exception) {
            logger.error("[BattleEnd] fallo cerrando la batalla ${battle.battleId}: ${e.message}", e)
        }
    }
}
