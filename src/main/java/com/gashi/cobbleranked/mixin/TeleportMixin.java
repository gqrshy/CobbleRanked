package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.world.TeleportTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Mixin to intercept player teleportation and block based on restriction level.
 */
@Mixin(Entity.class)
public class TeleportMixin {

    @Inject(
        method = "teleportTo(Lnet/minecraft/world/TeleportTarget;)Lnet/minecraft/entity/Entity;",
        at = @At("HEAD"),
        cancellable = true,
        require = 0
    )
    private void cobbleranked$onTeleportTo(TeleportTarget target, CallbackInfoReturnable<Entity> cir) {
        Entity entity = (Entity) (Object) this;

        if (!(entity instanceof ServerPlayerEntity player)) {
            return;
        }

        // Block during restrictions
        if (RestrictionService.INSTANCE.shouldBlockTeleport(player.getUuid())) {
            cir.setReturnValue(entity);
        }
    }
}
