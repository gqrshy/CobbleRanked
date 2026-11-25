package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.CobbleRankedMod;
import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.feature.reward.EntregaPremios;
import com.gashi.cobbleranked.presentation.gui.CobbleRankedManagedScreen;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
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
 * A cancelled click needs no resync here: the click packet handler compares what the client predicted with the
 * unchanged server state and sends the difference back.
 */
@Mixin(ScreenHandler.class)
public class InventoryClickMixin {

    @Unique
    private Object cobbleranked$cierre;

    /**
     * 2.4.28 · Closing a screen with a stack on the cursor and no room for it spills the stack on the floor. A player
     * who cannot pick up (READY_CHECK / ARENA) would lose it, so that spill goes to the ranked mailbox instead.
     */
    @Inject(method = "onClosed", at = @At("HEAD"))
    private void cobbleranked$onClosedHead(PlayerEntity player, CallbackInfo ci) {
        if (player instanceof ServerPlayerEntity serverPlayer
            && !((ScreenHandler) (Object) this).getCursorStack().isEmpty()
            && RestrictionService.INSTANCE.shouldBlockItemPickup(serverPlayer.getUuid())) {
            this.cobbleranked$cierre = EntregaPremios.INSTANCE.empezar(serverPlayer);
        }
    }

    @Inject(method = "onClosed", at = @At("RETURN"))
    private void cobbleranked$onClosedReturn(PlayerEntity player, CallbackInfo ci) {
        Object token = this.cobbleranked$cierre;
        if (token != null) {
            this.cobbleranked$cierre = null;
            EntregaPremios.INSTANCE.terminar(token, "cursor");
        }
    }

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
            // 2.4.27 · Our GUIs handle their own buttons before this method runs; what reaches it is a click on the
            // player's own slots or outside the window. Throwing from there (THROW, or any click outside the window,
            // which drops the cursor) is refused here, before the stack leaves its slot or the cursor.
            if ((actionType == SlotActionType.THROW || slotIndex < 0)
                && RestrictionService.INSTANCE.shouldBlockItemDrop(serverPlayer.getUuid())) {
                ci.cancel();
                return;
            }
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
