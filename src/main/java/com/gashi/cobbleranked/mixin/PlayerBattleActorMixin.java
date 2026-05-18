package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.net.NetworkPacket;
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor;
import com.cobblemon.mod.common.net.messages.client.battle.BattleMakeChoicePacket;
import com.gashi.cobbleranked.ServiceLocator;
import com.gashi.cobbleranked.core.model.match.Match;
import com.gashi.cobbleranked.feature.battle.TurnTimerService;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

/**
 * Mixin to start turn timer when BattleMakeChoicePacket is sent to player.
 * This catches both normal turns and forced switches (Emergency Exit, etc.).
 */
@Mixin(value = PlayerBattleActor.class, remap = false)
public class PlayerBattleActorMixin {

    /**
     * Inject at HEAD of sendUpdate() to detect when BattleMakeChoicePacket is sent.
     */
    @Inject(method = "sendUpdate", at = @At("HEAD"))
    private void cobbleranked$onSendUpdate(NetworkPacket<?> packet, CallbackInfo ci) {
        try {
            if (!(packet instanceof BattleMakeChoicePacket)) {
                return;
            }

            PlayerBattleActor actor = (PlayerBattleActor) (Object) this;
            UUID battleId = actor.getBattle().getBattleId();

            // Only start timer for tracked battles
            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }

            // Check if player needs to make a choice
            if (!actor.getMustChoose()) {
                return;
            }

            // Get timeout from season preset based on format
            Match match = ServiceLocator.INSTANCE.getBattleStateManager().getMatchByBattleId(battleId);
            int timeoutSeconds = 90; // default

            if (match != null) {
                var seasonManager = ServiceLocator.INSTANCE.getSeasonManager();
                if (seasonManager != null) {
                    var formatRule = seasonManager.getCurrentPreset().getFormat(match.getFormat());
                    timeoutSeconds = formatRule.getTurnTimer();
                }
            }

            // Start turn timer
            TurnTimerService.INSTANCE.startTimer(battleId, actor, timeoutSeconds);
        } catch (Exception ignored) {
            // v2.0.29 parity: silently catch exceptions in mixin to prevent crashes
        }
    }
}
