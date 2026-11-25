package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import net.minecraft.network.packet.c2s.play.CreativeInventoryActionC2SPacket;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 2.4.27 · Throwing a stack out of the creative inventory (slot &lt; 0) while drops are restricted: the action is
 * ignored at the packet, before any stack is created.
 * 2.4.29 · The creative client sends a throw as two packets (the drop, and the slot it emptied): refusing only the
 * drop left the slot emptied. While drops are restricted EVERY creative inventory action is ignored and the client is
 * put back in sync with the server inventory, so nothing is created, moved or destroyed.
 * 2.4.37 · The two packets are decided as one throw: when the drop was refused, the slot-emptying packet that follows
 * it (same player, within {@link #VENTANA} ticks) is refused too, even if the restriction ended in between (a match
 * cancelled right then). Otherwise the item thrown nowhere would leave the slot.
 */
@Mixin(ServerPlayNetworkHandler.class)
public class CreativeDropMixin {

    @Shadow public ServerPlayerEntity player;

    /** Server tick of the last refused creative drop, per player. Server thread only. */
    @Unique private static final Map<UUID, Integer> cobbleranked$dropRechazado = new HashMap<>();
    @Unique private static final int VENTANA = 2;

    @Inject(method = "onCreativeInventoryAction", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onCreativeAction(CreativeInventoryActionC2SPacket packet, CallbackInfo ci) {
        // The first pass runs on the network thread and only re-schedules itself: decide on the server thread.
        if (this.player == null || !this.player.server.isOnThread()) {
            return;
        }
        UUID uuid = this.player.getUuid();
        int ahora = this.player.server.getTicks();
        if (RestrictionService.INSTANCE.shouldBlockItemDrop(uuid)) {
            if (packet.slot() < 0) {
                cobbleranked$dropRechazado.put(uuid, ahora);
            }
            ci.cancel();
            this.player.playerScreenHandler.syncState();
            return;
        }
        Integer rechazado = cobbleranked$dropRechazado.get(uuid);
        if (rechazado == null) {
            return;
        }
        if (ahora - rechazado > VENTANA) {
            cobbleranked$dropRechazado.remove(uuid);
            return;
        }
        if (packet.slot() >= 0 && packet.stack().isEmpty()) {
            // the second half of a throw whose drop was refused: the slot keeps its stack
            cobbleranked$dropRechazado.remove(uuid);
            ci.cancel();
            this.player.playerScreenHandler.syncState();
        }
    }
}
