package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.battles.model.actor.BattleActor;
import com.cobblemon.mod.common.battles.ShowdownActionResponse;
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor;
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
     * Inject into setActionResponses() to cancel timer when player chooses an action.
     */
    @Inject(method = "setActionResponses", at = @At("HEAD"))
    private void cobbleranked$onActionResponse(List<ShowdownActionResponse> responses, CallbackInfo ci) {
        try {
            BattleActor actor = (BattleActor) (Object) this;

            // Only handle player actors
            if (!(actor instanceof PlayerBattleActor)) {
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

            // Cancel timer for this actor
            TurnTimerService.INSTANCE.cancelTimer(battleId, actorUuid);
        } catch (Exception ignored) {
            // v2.0.29 parity: silently catch exceptions in mixin to prevent crashes
        }
    }
}
