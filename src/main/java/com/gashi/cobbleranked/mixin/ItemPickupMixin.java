package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin to intercept item pickup and block based on restriction level.
 */
@Mixin(ItemEntity.class)
public class ItemPickupMixin {

    @Inject(
        method = "onPlayerCollision",
        at = @At("HEAD"),
        cancellable = true
    )
    private void cobbleranked$onPlayerCollision(PlayerEntity player, CallbackInfo ci) {
        if (!(player instanceof ServerPlayerEntity serverPlayer)) {
            return;
        }

        // Block during restrictions
        if (RestrictionService.INSTANCE.shouldBlockItemPickup(serverPlayer.getUuid())) {
            ci.cancel();
        }
    }
}
