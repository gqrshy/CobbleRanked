package com.gashi.cobbleranked.integration.permission

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.CobbleRankedApi
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.ContextSettings
import kotlinx.coroutines.launch
import net.luckperms.api.context.ContextCalculator
import net.luckperms.api.context.ContextConsumer
import net.luckperms.api.context.ImmutableContextSet
import net.minecraft.server.network.ServerPlayerEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class FabricContextCalculator(
    private val config: ContextSettings
) : ContextCalculator<ServerPlayerEntity> {

    private val cache = ConcurrentHashMap<UUID, CachedContext>()
    private data class CachedContext(val tier: String, val elo: String?, val timestamp: Long)
    private val ttlMs = 60_000L
    private val refreshing = ConcurrentHashMap.newKeySet<UUID>()

    // LuckPerms calls this on the main thread; DB access happens only in the async refresh,
    // stale values are served until it completes.
    override fun calculate(player: ServerPlayerEntity, consumer: ContextConsumer) {
        val uuid = player.uuid
        val now = System.currentTimeMillis()

        val cached = cache[uuid]
        if (cached == null || now - cached.timestamp >= ttlMs) {
            refreshAsync(uuid, now)
        }
        if (cached == null) return

        if (config.enableTierContext) consumer.accept(config.tierKey, cached.tier)
        if (config.enableEloContext) cached.elo?.let { consumer.accept(config.eloKey, it) }
    }

    private fun refreshAsync(uuid: UUID, now: Long) {
        if (!refreshing.add(uuid)) return
        ServiceLocator.modScope.launch {
            try {
                val tier = CobbleRankedApi.getPlayerTier(uuid, BattleFormat.SINGLES).name.lowercase()
                val elo = CobbleRankedApi.getPlayerStats(uuid, BattleFormat.SINGLES)?.elo?.toString()
                cache[uuid] = CachedContext(tier, elo, now)
            } catch (_: Exception) {
            } finally {
                refreshing.remove(uuid)
            }
        }
    }

    override fun estimatePotentialContexts(): ImmutableContextSet = ImmutableContextSet.builder().build()
}
