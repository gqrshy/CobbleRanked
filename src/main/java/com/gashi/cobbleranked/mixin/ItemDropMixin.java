package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.CobbleRankedMod;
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
 * 2.4.27 · No longer blocks anything. By the time dropItem runs the stack has already left the inventory, so
 * cancelling here destroyed it (until 2.4.25) and giving it back moved it to another slot, re-dropped it without an
 * owner or added a creative copy (2.4.26). Voluntary drops are now refused where they start, before the inventory
 * changes: Q / Ctrl+Q in {@link DropSelectedMixin}, slot and cursor throws in {@link InventoryClickMixin}, the creative
 * throw in {@link CreativeDropMixin}. This is only a tripwire: a voluntary drop that still gets here while drops are
 * restricted comes from an origin nobody covers; the item lands (never destroyed) and the log names it.
 */
@Mixin(PlayerEntity.class)
public class ItemDropMixin {

    @Inject(
        method = "dropItem(Lnet/minecraft/item/ItemStack;ZZ)Lnet/minecraft/entity/ItemEntity;",
        at = @At("HEAD")
    )
    private void cobbleranked$onDropItem(ItemStack stack, boolean throwRandomly, boolean retainOwnership, CallbackInfoReturnable<ItemEntity> cir) {
        PlayerEntity player = (PlayerEntity) (Object) this;
        if (!(player instanceof ServerPlayerEntity serverPlayer) || !retainOwnership || stack.isEmpty()) {
            return;
        }
        if (RestrictionService.INSTANCE.shouldBlockItemDrop(serverPlayer.getUuid())) {
            CobbleRankedMod.INSTANCE.getLogger().warn(
                "[ItemDropMixin] voluntary drop of {} x{} by {} reached dropItem while drops are restricted (uncovered origin)",
                stack.getItem(), stack.getCount(), serverPlayer.getName().getString(), new Throwable("origin")
            );
        }
    }
}
