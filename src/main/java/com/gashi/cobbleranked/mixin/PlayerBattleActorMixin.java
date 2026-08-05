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

            // FIX (freeze): do NOT gate on getMustChoose(). On FORCED SWITCHES (post-faint
            // replacement, U-turn/Volt Switch, Emergency Exit, Eject Button, Red Card) Cobblemon's
            // upkeep() sends this packet BEFORE it sets mustChoose=true, so a mustChoose guard skips
            // arming the timer on essentially every KO — freezing the battle for an AFK player.
            // A BattleMakeChoicePacket is only ever sent when a choice is actually required, and the
            // pending request is the reliable signal (set before BOTH turn() and upkeep() send-sites).
            if (actor.getRequest() == null) {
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

                    // Forced-switch / post-faint replacement screen: no move decision is made here, so
                    // use the SHORTER forced-switch timeout to stop a KO being abused to burn the full
                    // turn timer on every faint (up to ~6 per game). forceSwitch is Cobblemon's own
                    // discriminant for this screen and is already populated at this send-site. 0 falls
                    // back to the normal turn timer.
                    var request = actor.getRequest();
                    if (request != null && request.getForceSwitch() != null
                            && request.getForceSwitch().contains(Boolean.TRUE)) {
                        int forced = formatRule.getForcedSwitchTimer();
                        if (forced > 0) {
                            timeoutSeconds = forced;
                        }
                    }
                }
            }

            // Never arm a 0/negative countdown (empty range → instant timeout → unplayable/stall).
            if (timeoutSeconds < 1) {
                timeoutSeconds = 1;
            }

            // Start turn timer
            TurnTimerService.INSTANCE.startTimer(battleId, actor, timeoutSeconds);
        } catch (Exception e) {
            // Log instead of swallowing: a failed arm is the ONLY signal that would let ops attribute
            // a battle freeze to the timer not starting.
            org.slf4j.LoggerFactory.getLogger("CobbleRanked-TurnTimer")
                .warn("[TurnTimer] Failed to arm turn timer on sendUpdate: {}", e.toString());
        }
    }
}
