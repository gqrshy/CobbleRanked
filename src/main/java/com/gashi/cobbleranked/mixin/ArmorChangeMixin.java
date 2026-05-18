package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin to intercept armor equipping and block based on restriction level.
 */
@Mixin(PlayerEntity.class)
public class ArmorChangeMixin {

    @Inject(
        method = "equipStack",
        at = @At("HEAD"),
        cancellable = true
    )
    private void cobbleranked$onEquipStack(EquipmentSlot slot, ItemStack stack, CallbackInfo ci) {
        PlayerEntity player = (PlayerEntity) (Object) this;

        if (!(player instanceof ServerPlayerEntity serverPlayer)) {
            return;
        }

        // Only check armor slots
        if (slot.getType() != EquipmentSlot.Type.HUMANOID_ARMOR) {
            return;
        }

        // Block during restrictions
        if (RestrictionService.INSTANCE.shouldBlockEquipmentChange(serverPlayer.getUuid())) {
            ci.cancel();
        }
    }
}
