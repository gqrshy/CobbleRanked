package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin to intercept inventory clicks and block based on restriction level.
 */
@Mixin(ScreenHandler.class)
public class InventoryClickMixin {

    @Inject(
        method = "onSlotClick",
        at = @At("HEAD"),
        cancellable = true
    )
    private void cobbleranked$onSlotClick(int slotIndex, int button, SlotActionType actionType, PlayerEntity player, CallbackInfo ci) {
        if (!(player instanceof ServerPlayerEntity serverPlayer)) {
            return;
        }

        // Block all slot clicks in arena mode (full lockdown)
        // Note: Equipment slot blocking during queue is handled by EquipmentSlotClickMixin
        if (RestrictionService.INSTANCE.shouldBlockItemDrop(serverPlayer.getUuid())) {
            ci.cancel();
        }
    }
}
