package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Blocks voluntary item drops (Q key, throwing from a screen: retainOwnership = true) while the restriction says so.
 * 2.4.25 · Drops made for the player are never blocked: /give and inventory overflow (reward delivery from the
 * mailbox, milestones, FancyMenu, the ticket, casual missions), a closed screen's cursor and death drops all call
 * dropItem with retainOwnership = false. Cancelling them destroyed the items.
 * 2.4.26 · A blocked drop gives the stack back: by the time dropItem runs, Q / Ctrl+Q (dropSelectedItem) and the
 * screen throw have already taken it out of the inventory, so cancelling alone destroyed it. A full inventory
 * spills the rest through dropItem(stack, false), which is not blocked. Both handlers are resynced because the
 * client already removed the stack on its side.
 */
@Mixin(PlayerEntity.class)
public class ItemDropMixin {

    @Inject(
        method = "dropItem(Lnet/minecraft/item/ItemStack;ZZ)Lnet/minecraft/entity/ItemEntity;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void cobbleranked$onDropItem(ItemStack stack, boolean throwRandomly, boolean retainOwnership, CallbackInfoReturnable<ItemEntity> cir) {
        PlayerEntity player = (PlayerEntity) (Object) this;

        if (!(player instanceof ServerPlayerEntity serverPlayer)) {
            return;
        }

        // Only voluntary drops are blocked; overflow and death drops always land.
        if (retainOwnership && RestrictionService.INSTANCE.shouldBlockItemDrop(serverPlayer.getUuid())) {
            cir.setReturnValue(null);
            if (!stack.isEmpty()) serverPlayer.getInventory().offerOrDrop(stack);
            serverPlayer.playerScreenHandler.syncState();
            if (serverPlayer.currentScreenHandler != serverPlayer.playerScreenHandler) {
                serverPlayer.currentScreenHandler.syncState();
            }
        }
    }
}
