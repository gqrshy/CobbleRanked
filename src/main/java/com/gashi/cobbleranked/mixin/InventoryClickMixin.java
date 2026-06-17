package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.CobbleRankedMod;
import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.presentation.gui.CobbleRankedManagedScreen;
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
 *
 * NOTE: Skips screen handlers that implement {@link CobbleRankedManagedScreen}, because
 * those are our own GUIs (RankedGui, PendingRewardsGui, ...) and their click handlers
 * never actually drop items — they only route to mod logic. Without this exemption a
 * stale arena/queue restriction would silently swallow every reward-claim click.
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

        // Exempt our own managed GUIs from the global drop-block.
        // The cast is safe via instanceof; the mixin runs on the actual handler object.
        boolean isOurs = (Object) this instanceof CobbleRankedManagedScreen;
        if (isOurs) {
            CobbleRankedMod.INSTANCE.getLogger().debug(
                "[InventoryClickMixin] PASS through (managed GUI) slot={} action={}", slotIndex, actionType
            );
            return;
        }

        // Block all slot clicks in arena mode (full lockdown)
        if (RestrictionService.INSTANCE.shouldBlockItemDrop(serverPlayer.getUuid())) {
            CobbleRankedMod.INSTANCE.getLogger().info(
                "[InventoryClickMixin] BLOCKED click for {} (drop restriction active, handler={})",
                serverPlayer.getName().getString(),
                this.getClass().getName()
            );
            ci.cancel();
        }
    }
}
