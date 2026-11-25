package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.feature.reward.EntregaPremios;
import net.minecraft.entity.player.PlayerInventory;
import com.gashi.cobbleranked.integration.fabric.CreativeSyncAccess;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.CreativeInventoryActionC2SPacket;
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
 * 2.4.39 · After any refusal the client's inventory is ahead of the server's until it has applied the resync, so the
 * same rule applies until the client confirms it (ping after the resync, {@link CreativeSyncAccess}), whatever the
 * restriction does meanwhile.
 * 2.4.40 · The rule while drops are restricted or the resync is pending: a creative packet is applied only when it
 * removes nothing from the server inventory (a valid stack put into an empty slot, or onto the same item without
 * lowering its count). Everything else is refused and the client resynced: a drop, a slot emptied or lowered (a
 * throw's slot half, a stack taken to the cursor, a second Q on a stale stack), a stack put over a different item.
 * A refused drop or a refused put-over carries a stack the client was holding on its cursor, which may have come from
 * a slot the server already emptied: that stack is put back (2.4.41: inventory, offhand, else the mailbox) so it is
 * never lost. In creative mode
 * the client can already create any stack through this packet, so a copy made here gives nothing new.
 */
@Mixin(ServerPlayNetworkHandler.class)
public class CreativeDropMixin {

    @Shadow public ServerPlayerEntity player;

    @Inject(method = "onCreativeInventoryAction", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onCreativeAction(CreativeInventoryActionC2SPacket packet, CallbackInfo ci) {
        // The first pass runs on the network thread and only re-schedules itself: decide on the server thread.
        if (this.player == null || !this.player.server.isOnThread()) {
            return;
        }
        CreativeSyncAccess sync = (CreativeSyncAccess) (Object) this;
        if (!sync.cobbleranked$esperandoSync()
                && !RestrictionService.INSTANCE.shouldBlockItemDrop(this.player.getUuid())) {
            return;
        }
        int slot = packet.slot();
        ItemStack nuevo = packet.stack();
        boolean valido = this.player.isCreative()
                && !nuevo.isEmpty()
                && nuevo.getCount() <= nuevo.getMaxCount()
                && nuevo.isItemEnabled(this.player.getWorld().getEnabledFeatures());
        boolean enRanura = slot >= 1 && slot <= 45;
        if (valido && enRanura) {
            ItemStack actual = this.player.playerScreenHandler.getSlot(slot).getStack();
            if (actual.isEmpty()) {
                return; // vanilla puts it into the empty slot: nothing is removed
            }
            if (ItemStack.areItemsAndComponentsEqual(actual, nuevo)) {
                if (nuevo.getCount() >= actual.getCount()) {
                    return; // vanilla raises (or keeps) the count: nothing is removed
                }
                // lowered: the slot keeps its stack (the rest the client took is still there)
                ci.cancel();
                sync.cobbleranked$resincronizar(this.player);
                return;
            }
        }
        ci.cancel();
        if (valido && (slot < 0 || enRanura)) {
            // a drop or a put-over a different item: the stack was on the client's cursor; keep it
            this.cobbleranked$guardar(nuevo.copy());
        }
        // a new resync for every refused packet: only the answer to the latest one ends the wait
        sync.cobbleranked$resincronizar(this.player);
    }

    /**
     * 2.4.41 · Puts [pila] back without ever deleting any of it (vanilla {@code insertStack} deletes in creative what
     * does not fit): merged into equal stacks of the main inventory, then into empty main slots, then the empty
     * offhand; what is left goes to the mailbox ({@link EntregaPremios#guardarPila}).
     */
    @Unique
    private void cobbleranked$guardar(ItemStack pila) {
        PlayerInventory inv = this.player.getInventory();
        for (int i = 0; i < inv.main.size() && !pila.isEmpty(); i++) {
            ItemStack s = inv.main.get(i);
            if (!s.isEmpty() && ItemStack.areItemsAndComponentsEqual(s, pila)) {
                int cabe = Math.min(pila.getCount(), Math.min(s.getMaxCount(), inv.getMaxCountPerStack()) - s.getCount());
                if (cabe > 0) {
                    s.increment(cabe);
                    pila.decrement(cabe);
                }
            }
        }
        for (int i = 0; i < inv.main.size() && !pila.isEmpty(); i++) {
            if (inv.main.get(i).isEmpty()) {
                inv.main.set(i, pila.split(Math.min(pila.getCount(), inv.getMaxCountPerStack())));
            }
        }
        if (!pila.isEmpty() && inv.offHand.get(0).isEmpty()) {
            inv.offHand.set(0, pila.split(pila.getCount()));
        }
        inv.markDirty();
        if (!pila.isEmpty()) {
            EntregaPremios.INSTANCE.guardarPila(this.player, pila, "creative-restriction");
        }
    }
}
