package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.block.BlockState;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin to intercept portal usage and block based on restriction level.
 */
@Mixin(NetherPortalBlock.class)
public class PortalMixin {

    @Inject(
        method = "onEntityCollision",
        at = @At("HEAD"),
        cancellable = true
    )
    private void cobbleranked$onEntityCollision(BlockState state, World world, BlockPos pos, Entity entity, CallbackInfo ci) {
        if (world.isClient) {
            return;
        }

        if (!(entity instanceof ServerPlayerEntity player)) {
            return;
        }

        // Block during restrictions
        if (RestrictionService.INSTANCE.shouldBlockPortalUse(player.getUuid())) {
            player.resetPortalCooldown();
            ci.cancel();
        }
    }
}
