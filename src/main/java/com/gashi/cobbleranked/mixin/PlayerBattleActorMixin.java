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

@Mixin(value = PlayerBattleActor.class, remap = false)
public class PlayerBattleActorMixin {

    // Shared single-thread executor (daemon) - avoids leaking a thread per turn.
    private static final java.util.concurrent.ScheduledExecutorService DELAY_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cobbleranked-turn-timer-delay");
                t.setDaemon(true);
                return t;
            });

    @Inject(method = "sendUpdate", at = @At("HEAD"))
    private void cobbleranked$onSendUpdate(NetworkPacket<?> packet, CallbackInfo ci) {
        try {
            if (!(packet instanceof BattleMakeChoicePacket)) {
                return;
            }

            PlayerBattleActor actor = (PlayerBattleActor) (Object) this;
            UUID battleId = actor.getBattle().getBattleId();

            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }

            if (!actor.getMustChoose()) {
                return;
            }

            Match match = ServiceLocator.INSTANCE.getBattleStateManager().getMatchByBattleId(battleId);
            final int timeoutSeconds;

            if (match != null) {
                var seasonManager = ServiceLocator.INSTANCE.getSeasonManager();
                if (seasonManager != null) {
                    var formatRule = seasonManager.getCurrentPreset().getFormat(match.getFormat());
                    timeoutSeconds = formatRule.getTurnTimer();
                } else {
                    timeoutSeconds = 90;
                }
            } else {
                timeoutSeconds = 90;
            }

            if (timeoutSeconds <= 0) return;

            // Delay needed for Arclight/offline-mode battle state stabilization.
            DELAY_EXECUTOR.schedule(() -> {
                try {
                    TurnTimerService.INSTANCE.startTimer(battleId, actor, timeoutSeconds);
                } catch (Exception ignored) {
                }
            }, 250, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }
}
