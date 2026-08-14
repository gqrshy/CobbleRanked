package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.battles.ActiveBattlePokemon;
import com.cobblemon.mod.common.battles.InBattleMove;
import com.cobblemon.mod.common.battles.MoveActionResponse;
import com.cobblemon.mod.common.battles.ShowdownMoveset;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = MoveActionResponse.class, remap = false)
public class MoveActionResponseMixin {

    @Shadow
    private String moveName;

    @Shadow
    private String gimmickID;

    @Inject(method = "isValid", at = @At("HEAD"), cancellable = true, remap = false)
    private void cobbleranked$blockDisabledMoves(ActiveBattlePokemon activeBattlePokemon, ShowdownMoveset showdownMoveSet, boolean forceSwitch, CallbackInfoReturnable<Boolean> cir) {
        try {
            if (gimmickID != null || showdownMoveSet == null) return;
            for (InBattleMove move : showdownMoveSet.getMoves()) {
                if (move.getId().equals(moveName)) {
                    if (!move.canBeUsed()) {
                        cir.setReturnValue(false);
                    }
                    return;
                }
            }
        } catch (Exception ignored) {
        }
    }
}
