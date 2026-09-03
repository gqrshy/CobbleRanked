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
