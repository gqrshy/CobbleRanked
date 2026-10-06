package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.battles.model.actor.BattleActor;
import com.cobblemon.mod.common.battles.MoveActionResponse;
import com.cobblemon.mod.common.battles.ShowdownActionResponse;
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor;
import com.cobblemon.mod.common.exception.IllegalActionChoiceException;
import com.gashi.cobbleranked.ServiceLocator;
import com.gashi.cobbleranked.feature.battle.TurnTimerService;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.UUID;

/**
 * Mixin to cancel turn timer when player selects an action.
 */
@Mixin(value = BattleActor.class, remap = false)
public abstract class BattleActorMixin {

    /**
     * SECURITY (audit): valida los campos crudos que manda el cliente ANTES de que Cobblemon
     * construya la orden de Showdown. MoveActionResponse.gimmickID / moveName / targetPnx se leen del
     * paquete con readString() sin filtro y se concatenan EN CRUDO en la linea ">..." que
     * sim/battle-stream.js parte por "\n" y pasa por eval() para toda linea que empiece por ">"
     * (verificado en el bytecode de Cobblemon 1.7.3 y en el bundle JS desplegado en las regiones). Un
     * cliente modificado que mande gimmickID = "max\n>eval <js>" logra ejecucion de JavaScript
     * arbitrario dentro del contexto GraalJS del simulador. Ningun valor legitimo contiene jamas
     * '\n', '\r' ni '>', asi que los rechazamos en HEAD lanzando IllegalActionChoiceException — la
     * UNICA ruta de rechazo que Cobblemon recupera limpiamente (BattleSelectActionsHandler vuelve a
     * pedir la eleccion). DEBE quedar FUERA del try/catch que traga del inject de RETURN y NUNCA
     * hacer ci.cancel() (dejaria a Showdown esperando una eleccion que no llega).
     */
    @Inject(method = "setActionResponses", at = @At("HEAD"))
    private void cobbleranked$validateActionResponses(List<ShowdownActionResponse> responses, CallbackInfo ci) {
        BattleActor actor = (BattleActor) (Object) this;
        cobbleranked$rechazaEleccionTardia(actor);
        cobbleranked$rechazaSinTiempo(actor);
        for (ShowdownActionResponse response : responses) {
            if (!(response instanceof MoveActionResponse)) {
                continue;
            }
            MoveActionResponse move = (MoveActionResponse) response;
            if (cobbleranked$hasIllegalChars(move.getGimmickID())
                    || cobbleranked$hasIllegalChars(move.getMoveName())
                    || cobbleranked$hasIllegalChars(move.getTargetPnx())) {
                throw new IllegalActionChoiceException(actor, "Illegal characters in battle action");
            }
        }
    }

    /**
     * v2.0.90 · Rechaza la eleccion que llega DESPUES de que el reloj haya contestado por el mismo
     * turno. Reporte del staff: "cuando estan en el cambio de pokemon y cambian justo antes de que
     * se acabe el tiempo se bugea la partida".
     *
     * <p>Cobblemon no comprueba {@code mustChoose} en {@code setActionResponses}: ANADE la
     * respuesta a la lista. Si el reloj ya mando el `default` del post-KO y 100 ms despues entra el
     * cambio que el jugador pulso, el mismo request recibe dos elecciones, Showdown rechaza la
     * segunda, la lambda de salida del Pokemon revienta y el `switchFuture` se queda sin completar:
     * el gate {@code dispatchResult} no vuelve a abrirse y la partida se congela hasta que el
     * watchdog la cierra como empate (medido en Kanto el 20-sept 20:45).
     *
     * <p>Lanzar {@code IllegalActionChoiceException} es la via limpia: Cobblemon la recoge y vuelve
     * a pedir la eleccion, igual que hace la validacion de caracteres de arriba. La marca se borra
     * al armar el turno siguiente, asi que esto nunca puede bloquear una eleccion legitima.
     *
     * <p>2.0.93: this guard did NOT fix the draws. In Cobblemon 1.8.1 BattleSelectActionsHandler
     * already drops any choice that arrives with mustChoose=false, so the late choice never reaches
     * this method. The real cause was the timer itself answering a forced switch with Showdown's
     * {@code default}, which crashes Cobblemon's Showdown fork (see SafeAutoChoice). Kept only as a
     * harmless defensive check for other callers of setActionResponses.
     */
    private static void cobbleranked$rechazaEleccionTardia(BattleActor actor) {
        try {
            if (!(actor instanceof PlayerBattleActor)) {
                return;
            }
            UUID actorUuid = actor.getUuid();
            UUID battleId = ServiceLocator.INSTANCE.getBattleStateManager().getBattleIdByPlayer(actorUuid);
            if (battleId == null) {
                return;
            }
            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }
            if (!TurnTimerService.yaRespondioElReloj(battleId, actorUuid)) {
                return;
            }
            // El actor ya no debe elegir: su turno lo cerro el reloj. Cualquier respuesta que llegue
            // ahora es la tardia, y es la que congela el combate.
            if (actor.getMustChoose()) {
                return;
            }
        } catch (Exception ignored) {
            return;   // ante la duda, no se estorba al combate
        }
        throw new IllegalActionChoiceException(actor,
                "El tiempo del turno ya se agoto y se jugo la accion por defecto");
    }

    /**
     * 2.0.95 · A choice that arrives after the player's total clock reached zero must never reach
     * Showdown: Cobblemon writes it to the simulator inside setActionResponses, and a winning move
     * would produce a |win| that the time loss could no longer override. The loss is scheduled and
     * the choice rejected (IllegalActionChoiceException is the rejection Cobblemon recovers from).
     */
    private static void cobbleranked$rechazaSinTiempo(BattleActor actor) {
        boolean out;
        try {
            if (!(actor instanceof PlayerBattleActor)) {
                return;
            }
            UUID battleId = actor.getBattle().getBattleId();
            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }
            out = com.gashi.cobbleranked.feature.battle.PlayerTimerService.claimTimeoutIfOut(battleId, actor.getUuid());
        } catch (Exception ignored) {
            return;
        }
        if (out) {
            throw new IllegalActionChoiceException(actor, "Se te ha acabado el tiempo total del combate");
        }
    }

    private static boolean cobbleranked$hasIllegalChars(String s) {
        if (s == null) {
            return false;
        }
        return s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('>') >= 0;
    }

    /**
     * Inject at RETURN of setActionResponses() to cancel the timer only when the choice is actually
     * ACCEPTED. Cobblemon throws IllegalActionChoiceException on an invalid submission BEFORE the
     * method returns, so injecting at RETURN (instead of HEAD) leaves the timer running when the
     * choice was rejected — the player still owes a move and the timer/watchdog can re-handle it.
     */
    @Inject(method = "setActionResponses", at = @At("RETURN"))
    private void cobbleranked$onActionResponse(List<ShowdownActionResponse> responses, CallbackInfo ci) {
        try {
            BattleActor actor = (BattleActor) (Object) this;

            // Only handle player actors
            if (!(actor instanceof PlayerBattleActor)) {
                return;
            }

            // setActionResponses has TWO silent no-op returns (request==null; oversized response
            // list — verified in 1.7.3 bytecode) where NOTHING was submitted and the choice is
            // still owed. @At("RETURN") fires on those too. Only cancel the timer when the choice
            // was actually ACCEPTED, which is exactly when mustChoose flipped to false.
            if (actor.getMustChoose()) {
                return;
            }

            // The turn timer is answering for an AFK player: TurnTimerService does its own
            // bookkeeping (AFK counters, clock) right after; treating this as "the player acted"
            // would reset the AFK streak every single time.
            if (TurnTimerService.isAutoSubmitting()) {
                return;
            }

            UUID actorUuid = actor.getUuid();
            UUID battleId = ServiceLocator.INSTANCE.getBattleStateManager().getBattleIdByPlayer(actorUuid);

            if (battleId == null) {
                return;
            }

            // Only cancel timer for tracked battles (ranked or casual)
            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }

            // The player is present and playing — reset their AFK streak. This has to be a separate
            // call rather than living inside cancelTimer: startTimer calls cancelTimer as its first
            // line, so folding it in there would clear the streak on every arm and the AFK rule
            // could never trigger. Reaching this point means mustChoose already flipped to false,
            // which is the only proof in the codebase that the choice was ACCEPTED.
            TurnTimerService.INSTANCE.notePlayerActed(battleId, actorUuid);

            // Cancel timer for this actor
            TurnTimerService.INSTANCE.cancelTimer(battleId, actorUuid);
        } catch (Exception ignored) {
            // v2.0.29 parity: silently catch exceptions in mixin to prevent crashes
        }
    }
}
