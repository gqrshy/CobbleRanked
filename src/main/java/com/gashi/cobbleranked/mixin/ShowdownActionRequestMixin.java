package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.battles.model.PokemonBattle;
import com.cobblemon.mod.common.api.battles.model.actor.BattleActor;
import com.cobblemon.mod.common.battles.ShowdownActionRequest;
import com.cobblemon.mod.common.battles.ShowdownMoveset;
import com.gashi.cobbleranked.ServiceLocator;
import com.gashi.cobbleranked.infrastructure.config.model.FormatConfig;
import com.gashi.cobbleranked.infrastructure.config.model.RandomBattleRules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(value = ShowdownActionRequest.class, remap = false, priority = 1500)
public class ShowdownActionRequestMixin {

    @Inject(method = "sanitize", at = @At("HEAD"), cancellable = true, remap = false)
    private void cobbleranked$randbatsGimmicks(PokemonBattle battle, BattleActor battleActor, CallbackInfo ci) {
        try {
            var match = ServiceLocator.INSTANCE.getBattleStateManager().getMatchByBattleId(battle.getBattleId());
            if (match == null) return;
            if (!match.getFormat().isRandomBattle()) return;
            var seasonManager = ServiceLocator.INSTANCE.getSeasonManager();
            if (seasonManager == null) return;
            RandomBattleRules rules = seasonManager.getCurrentPreset().getRandomRules(match.getFormat());
            if (rules == null) return;

            // randbats assumes no accessories; cancel to bypass Cobblemon/MegaShowdown accessory gating.
            List<ShowdownMoveset> active = ((ShowdownActionRequest) (Object) this).getActive();
            if (active != null) {
                for (ShowdownMoveset moveset : active) {
                    if (!rules.getMegaEvolution()) {
                        moveset.blockGimmick(ShowdownMoveset.Gimmick.MEGA_EVOLUTION);
                        moveset.blockGimmick(ShowdownMoveset.Gimmick.ULTRA_BURST);
                    }
                    if (!rules.getZMoves()) {
                        moveset.blockGimmick(ShowdownMoveset.Gimmick.Z_POWER);
                    }
                    if (!rules.getDynamax()) {
                        moveset.blockGimmick(ShowdownMoveset.Gimmick.DYNAMAX);
                        moveset.setMaxMoves(null);
                    }
                    if (!rules.getTerastallize()) {
                        moveset.blockGimmick(ShowdownMoveset.Gimmick.TERASTALLIZATION);
                    }
                }
            }
            ci.cancel();
        } catch (Exception ignored) {
        }
    }

    @Inject(method = "sanitize", at = @At("TAIL"), remap = false)
    private void cobbleranked$enforceGimmickRules(PokemonBattle battle, BattleActor battleActor, CallbackInfo ci) {
        try {
            var match = ServiceLocator.INSTANCE.getBattleStateManager().getMatchByBattleId(battle.getBattleId());
            if (match == null) return;

            var seasonManager = ServiceLocator.INSTANCE.getSeasonManager();
            if (seasonManager == null) return;
            FormatConfig formatConfig = seasonManager.getCurrentPreset().getFormat(match.getFormat());
            if (formatConfig == null) return;

            if (formatConfig.getMegaEvolution() && formatConfig.getZMoves()
                    && formatConfig.getDynamax() && formatConfig.getTerastallize()) return;

            List<ShowdownMoveset> active = ((ShowdownActionRequest) (Object) this).getActive();
            if (active == null) return;
            for (ShowdownMoveset moveset : active) {
                if (!formatConfig.getMegaEvolution()) {
                    moveset.blockGimmick(ShowdownMoveset.Gimmick.MEGA_EVOLUTION);
                    moveset.blockGimmick(ShowdownMoveset.Gimmick.ULTRA_BURST);
                }
                if (!formatConfig.getZMoves()) {
                    moveset.blockGimmick(ShowdownMoveset.Gimmick.Z_POWER);
                }
                if (!formatConfig.getDynamax()) {
                    moveset.blockGimmick(ShowdownMoveset.Gimmick.DYNAMAX);
                    moveset.setMaxMoves(null);
                }
                if (!formatConfig.getTerastallize()) {
                    moveset.blockGimmick(ShowdownMoveset.Gimmick.TERASTALLIZATION);
                }
            }
        } catch (Exception ignored) {
        }
    }
}
