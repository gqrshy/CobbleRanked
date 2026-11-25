package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.CreativeInventoryActionC2SPacket;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 2.4.27 · Throwing a stack out of the creative inventory (slot &lt; 0) while drops are restricted: the action is
 * ignored at the packet, before any stack is created.
 * 2.4.29 · The creative client sends a throw as two packets (the drop, then the slot it reduced): refusing only the
 * drop left the slot reduced. While drops are restricted EVERY creative inventory action is ignored and the client is
 * put back in sync with the server inventory, so nothing is created, moved or destroyed.
 * 2.4.38 · The two packets are decided as one throw: after a refused drop, the very next creative packet of this
 * connection is refused too when it is that throw's slot half (a slot holding the same item reduced by exactly the
 * refused stack, emptied or not), even if the restriction ended in between (a match cancelled right then). No time
 * window: the client sends both halves back to back, so the next packet decides. Refusing a creative packet never
 * changes the server inventory (the client is resynced).
 */
@Mixin(ServerPlayNetworkHandler.class)
public class CreativeDropMixin {

    @Shadow public ServerPlayerEntity player;

    /** The stack of the last refused creative drop, until the next creative packet. Server thread only. */
    @Unique private ItemStack cobbleranked$dropRechazado = null;

    @Inject(method = "onCreativeInventoryAction", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onCreativeAction(CreativeInventoryActionC2SPacket packet, CallbackInfo ci) {
        // The first pass runs on the network thread and only re-schedules itself: decide on the server thread.
        if (this.player == null || !this.player.server.isOnThread()) {
            return;
        }
        ItemStack rechazado = this.cobbleranked$dropRechazado;
        this.cobbleranked$dropRechazado = null;
        if (RestrictionService.INSTANCE.shouldBlockItemDrop(this.player.getUuid())) {
            if (packet.slot() < 0) {
                this.cobbleranked$dropRechazado = packet.stack().copy();
            }
            ci.cancel();
            this.player.playerScreenHandler.syncState();
            return;
        }
        if (rechazado != null && packet.slot() >= 0 && this.cobbleranked$quitaLoTirado(packet, rechazado)) {
            // the slot half of a throw whose drop was refused: the slot keeps its stack
            ci.cancel();
            this.player.playerScreenHandler.syncState();
        }
    }

    /** Whether [packet] sets its slot to the server stack minus exactly [rechazado] (emptied or not). */
    @Unique
    private boolean cobbleranked$quitaLoTirado(CreativeInventoryActionC2SPacket packet, ItemStack rechazado) {
        ScreenHandler h = this.player.playerScreenHandler;
        int slot = packet.slot();
        if (slot >= h.slots.size()) {
            return false;
        }
        ItemStack actual = h.getSlot(slot).getStack();
        if (actual.isEmpty() || !ItemStack.areItemsAndComponentsEqual(actual, rechazado)) {
            return false;
        }
        int resto = actual.getCount() - rechazado.getCount();
        if (resto < 0) {
            return false;
        }
        ItemStack nuevo = packet.stack();
        if (nuevo.isEmpty()) {
            return resto == 0;
        }
        return ItemStack.areItemsAndComponentsEqual(nuevo, actual) && nuevo.getCount() == resto;
    }
}
