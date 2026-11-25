package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.integration.fabric.CreativeSyncAccess;
import net.minecraft.network.packet.c2s.play.CreativeInventoryActionC2SPacket;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 2.4.27 · Throwing a stack out of the creative inventory (slot &lt; 0) while drops are restricted: the action is
 * ignored at the packet, before any stack is created.
 * 2.4.29 · The creative client sends a throw as two packets (the drop, then the slot it reduced): while drops are
 * restricted EVERY creative inventory action is ignored and the client is put back in sync with the server inventory,
 * so nothing is created, moved or destroyed.
 * 2.4.39 · After any refusal the client's inventory is ahead of the server's until it has applied the resync, so
 * every creative packet is refused until the client confirms it (ping after the resync, {@link CreativeSyncAccess}),
 * whatever the restriction does meanwhile. A throw's slot half, a second Q on the stale stack or any other action
 * written on the stale inventory never reaches the server inventory. Refusing a creative packet never changes the
 * server inventory.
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
        if (sync.cobbleranked$esperandoSync() || RestrictionService.INSTANCE.shouldBlockItemDrop(this.player.getUuid())) {
            ci.cancel();
            // a new resync for every refused packet: only the answer to the latest one ends the wait
            sync.cobbleranked$resincronizar(this.player);
        }
    }
}
