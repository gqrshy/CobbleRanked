package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.integration.fabric.InventarioSync;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 2.4.27 · Q / Ctrl+Q while drops are restricted: refused before the stack leaves the hand, so the selected slot
 * keeps exactly what it had. The client already removed the item on its side, hence the resync.
 */
@Mixin(ServerPlayerEntity.class)
public class DropSelectedMixin {

    @Inject(method = "dropSelectedItem", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onDropSelected(boolean entireStack, CallbackInfoReturnable<Boolean> cir) {
        ServerPlayerEntity player = (ServerPlayerEntity) (Object) this;
        if (RestrictionService.INSTANCE.shouldBlockItemDrop(player.getUuid())) {
            cir.setReturnValue(false);
            // 2.4.43 · never the creative cursor (InventarioSync)
            InventarioSync.reenviar(player, player.playerScreenHandler);
            if (player.currentScreenHandler != player.playerScreenHandler) {
                InventarioSync.reenviar(player, player.currentScreenHandler);
            }
        }
    }
}
