package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.net.messages.server.RequestMoveSwapPacket;
import com.cobblemon.mod.common.net.serverhandling.storage.RequestMoveSwapHandler;
import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin to block move swapping during queue and battle.
 * This prevents players from changing their Pokemon's move order
 * after joining queue, which would bypass move blacklist validation.
 */
@Mixin(value = RequestMoveSwapHandler.class, remap = false)
public class MoveSwapMixin {

    @Inject(
        method = "handle",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private void cobbleranked$onMoveSwap(RequestMoveSwapPacket packet, MinecraftServer server, ServerPlayerEntity player, CallbackInfo ci) {
        if (RestrictionService.INSTANCE.shouldBlockMoveSwap(player.getUuid())) {
            ci.cancel();
        }
    }
}
