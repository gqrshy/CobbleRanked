package com.gashi.cobbleranked.integration.fabric;

import net.minecraft.server.network.ServerPlayerEntity;

/**
 * 2.4.39 · Implemented on every server network handler by {@code CreativeSyncMixin}. After CobbleRanked refuses a
 * creative inventory packet, the client's inventory is ahead of the server's: [resincronizar] sends the server
 * inventory followed by a ping, and [esperandoSync] stays true until the client answers that ping, i.e. until every
 * creative packet the client wrote on its stale inventory has already been processed. Server thread only.
 */
public interface CreativeSyncAccess {
    void cobbleranked$resincronizar(ServerPlayerEntity player);

    boolean cobbleranked$esperandoSync();
}
