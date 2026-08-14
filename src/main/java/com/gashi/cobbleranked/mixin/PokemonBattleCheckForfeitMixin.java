package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.battles.model.PokemonBattle;
import com.cobblemon.mod.common.api.battles.model.actor.BattleActor;
import com.cobblemon.mod.common.battles.ForfeitActionResponse;
import com.cobblemon.mod.common.battles.ShowdownActionRequest;
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor;
import com.cobblemon.mod.common.net.messages.client.battle.BattleMakeChoicePacket;
import com.cobblemon.mod.common.net.messages.client.battle.BattleQueueRequestPacket;
import com.gashi.cobbleranked.ServiceLocator;
import com.gashi.cobbleranked.feature.battle.ForfeitTracker;
import com.gashi.cobbleranked.infrastructure.config.model.ForfeitBlockConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.UUID;

@Mixin(value = PokemonBattle.class, remap = false)
public class PokemonBattleCheckForfeitMixin {

    @Inject(method = "checkForfeit", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onCheckForfeit(CallbackInfoReturnable<Boolean> cir) {
        try {
            PokemonBattle battle = (PokemonBattle) (Object) this;
            UUID battleId = battle.getBattleId();

            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }

            PlayerBattleActor forfeiter = null;
            for (BattleActor actor : battle.getActors()) {
                boolean hasForfeit = false;
                for (Object response : actor.getResponses()) {
                    if (response instanceof ForfeitActionResponse) {
                        hasForfeit = true;
                        break;
                    }
                }
                if (hasForfeit && actor instanceof PlayerBattleActor) {
                    forfeiter = (PlayerBattleActor) actor;
                    break;
                }
            }
            if (forfeiter == null) {
                return;
            }

            UUID playerUuid = forfeiter.getUuid();
            int turn = battle.getTurn();

            // Only record when the forfeit actually stands; recording a blocked one would misclassify a later natural loss.
            ForfeitBlockConfig blockCfg = ServiceLocator.INSTANCE.getConfig().getBattle().getCompetitive().getForfeitBlock();
            if (blockCfg.getEnabled() && turn < blockCfg.getMaxTurns()) {
                forfeiter.getResponses().clear();
                forfeiter.setMustChoose(true);
                ShowdownActionRequest request = forfeiter.getRequest();
                if (request != null) {
                    forfeiter.sendUpdate(new BattleQueueRequestPacket(request));
                }
                forfeiter.sendUpdate(new BattleMakeChoicePacket());

                ForfeitTracker.INSTANCE.notifyBlocked(playerUuid, blockCfg.getMaxTurns());

                cir.setReturnValue(false);
                return;
            }

            ForfeitTracker.INSTANCE.record(battleId, playerUuid, turn);
        } catch (Exception ignored) {
        }
    }
}
