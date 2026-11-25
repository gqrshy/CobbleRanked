package com.gashi.cobbleranked.integration.fabric;

import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.network.packet.s2c.play.ScreenHandlerSlotUpdateS2CPacket;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.network.ServerPlayerEntity;

/**
 * 2.4.43 · How CobbleRanked puts a client back in sync after refusing an inventory action, without ever deleting what
 * a creative client holds on its cursor. In creative mode the player inventory's cursor lives on the client (it even
 * survives closing the screen, MC-87935) and may hold a real stack whose slot the server already emptied;
 * {@code syncState()} would send the server's (empty) cursor and delete it. So for the player inventory of a creative
 * player only the slots are sent. Any other screen, or a player not in creative mode, keeps the full
 * {@code syncState()} (there the server's cursor is the real one). Server thread only.
 */
public final class InventarioSync {

    private InventarioSync() {
    }

    /** Resyncs [handler] of [player]: slots only for a creative player's own inventory, otherwise syncState(). */
    public static void reenviar(ServerPlayerEntity player, ScreenHandler handler) {
        if (handler == player.playerScreenHandler && player.isCreative()) {
            ranuras(player);
        } else {
            handler.syncState();
        }
    }

    /**
     * Sends every slot of [player]'s own inventory and nothing else: the 41 {@link PlayerInventory} indices with sync
     * id -2 (the client sets its player inventory directly, whatever screen is open), then the 2x2 crafting grid and
     * its result (player screen handler slots 0..4). Never the cursor.
     */
    public static void ranuras(ServerPlayerEntity player) {
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            player.networkHandler.sendPacket(new ScreenHandlerSlotUpdateS2CPacket(-2, 0, i, inv.getStack(i).copy()));
        }
        PlayerScreenHandler h = player.playerScreenHandler;
        for (int i = 0; i <= 4; i++) {
            player.networkHandler.sendPacket(new ScreenHandlerSlotUpdateS2CPacket(h.syncId, h.nextRevision(), i, h.getSlot(i).getStack().copy()));
        }
    }
}
