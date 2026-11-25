package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.integration.fabric.CreativeSyncAccess;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.ScreenHandlerSlotUpdateS2CPacket;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.network.packet.c2s.common.CommonPongC2SPacket;
import net.minecraft.network.packet.s2c.common.CommonPingS2CPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 2.4.39 · See {@link CreativeSyncAccess}. The client handles packets in order, so its answer to the ping comes after
 * it applied the inventory sent just before it; and the answer is handed to the server thread through the same task
 * queue as the creative packets, so every creative packet written before the client saw the sync is processed (and
 * refused) before the answer clears the wait. Only the answer to the latest ping clears it.
 */
@Mixin(ServerCommonNetworkHandler.class)
public abstract class CreativeSyncMixin implements CreativeSyncAccess {

    @Shadow @Final protected MinecraftServer server;

    @Shadow public abstract void sendPacket(Packet<?> packet);

    /** Server thread only. */
    @Unique private int cobbleranked$pingEsperado;
    @Unique private boolean cobbleranked$esperando;

    @Override
    public void cobbleranked$resincronizar(ServerPlayerEntity player) {
        // 2.4.42 · Slots only, never the cursor: syncState() would also send the server's (empty) cursor and delete
        // what the creative client holds there, which may be a real stack whose slot the server already emptied.
        // -2 = the player's inventory itself (main, armor, offhand), whatever screen the client has open.
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            this.sendPacket(new ScreenHandlerSlotUpdateS2CPacket(-2, 0, i, inv.getStack(i).copy()));
        }
        // the 2x2 crafting grid and its result exist only in the player screen handler
        PlayerScreenHandler h = player.playerScreenHandler;
        for (int i = 0; i <= 4; i++) {
            this.sendPacket(new ScreenHandlerSlotUpdateS2CPacket(h.syncId, h.nextRevision(), i, h.getSlot(i).getStack().copy()));
        }
        int id = ThreadLocalRandom.current().nextInt();
        this.cobbleranked$pingEsperado = id;
        this.cobbleranked$esperando = true;
        this.sendPacket(new CommonPingS2CPacket(id));
    }

    @Override
    public boolean cobbleranked$esperandoSync() {
        return this.cobbleranked$esperando;
    }

    @Inject(method = "onPong", at = @At("HEAD"))
    private void cobbleranked$onPong(CommonPongC2SPacket packet, CallbackInfo ci) {
        int id = packet.getParameter();
        this.server.execute(() -> {
            if (this.cobbleranked$esperando && id == this.cobbleranked$pingEsperado) {
                this.cobbleranked$esperando = false;
            }
        });
    }
}
