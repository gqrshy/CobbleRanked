package com.gashi.cobbleranked.integration.permission

import com.gashi.cobbleranked.infrastructure.config.model.LuckPermsConfig
import com.gashi.cobbleranked.infrastructure.config.model.TierMapping
import net.luckperms.api.LuckPerms
import net.luckperms.api.context.ContextSet
import net.luckperms.api.context.ImmutableContextSet
import net.luckperms.api.model.user.User
import net.luckperms.api.node.Node
import net.luckperms.api.node.NodeType
import net.luckperms.api.node.types.InheritanceNode
import net.luckperms.api.node.types.MetaNode
import net.luckperms.api.node.types.PermissionNode
import net.luckperms.api.node.types.PrefixNode
import net.luckperms.api.node.types.SuffixNode
import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

class PermissionService(private val config: LuckPermsConfig) {
    private val logger = LoggerFactory.getLogger(PermissionService::class.java)
    private var luckPerms: LuckPerms? = null

    val isAvailable: Boolean get() = luckPerms != null

    fun initialize(): Boolean {
        return try {
            val providerClass = Class.forName("net.luckperms.api.LuckPermsProvider")
            val getMethod = providerClass.getMethod("get")
            luckPerms = getMethod.invoke(null) as? LuckPerms
            if (luckPerms != null) {
                logger.info("LuckPerms integration enabled")
                registerContextCalculator()
                true
            } else {
                logger.warn("LuckPerms API returned null")
                false
            }
        } catch (e: Throwable) {
            logger.info("LuckPerms not available - using fallback permission checks")
            false
        }
    }

    private fun registerContextCalculator() {
        if (!config.context.enableTierContext && !config.context.enableEloContext) return
        val isArclight = com.gashi.cobbleranked.integration.bukkit.BukkitBridge.isArclight
        val calcClassName = if (isArclight) {
            "com.gashi.cobbleranked.integration.permission.CobbleRankedContextCalculator"
        } else {
            "com.gashi.cobbleranked.integration.permission.FabricContextCalculator"
        }
        try {
            val calcClass = Class.forName(calcClassName)
            val calculator = calcClass.getConstructor(config.context.javaClass).newInstance(config.context)
            val contextManager = luckPerms?.contextManager ?: return
            val calcInterface = Class.forName("net.luckperms.api.context.ContextCalculator")
            contextManager.javaClass.getMethod("registerCalculator", calcInterface)
                .invoke(contextManager, calculator)
            logger.info("CobbleRanked context calculator registered (${if (isArclight) "Arclight" else "Fabric"}): tier=${config.context.enableTierContext}, elo=${config.context.enableEloContext}")
        } catch (e: Exception) {
            logger.warn("Failed to register context calculator: ${e.message}")
        }
    }

    fun hasPermission(player: ServerPlayerEntity, permission: String): Boolean {
        val lp = luckPerms ?: return fallbackCheck(player, permission)

        return try {
            val user = lp.userManager.getUser(player.uuid) ?: return fallbackCheck(player, permission)
            val queryOptions = lp.contextManager.getQueryOptions(user).orElse(null)
                ?: return fallbackCheck(player, permission)
            val result = user.cachedData.getPermissionData(queryOptions).checkPermission(permission)

            when (result) {
                net.luckperms.api.util.Tristate.TRUE -> true
                net.luckperms.api.util.Tristate.FALSE -> false
                net.luckperms.api.util.Tristate.UNDEFINED ->
                    if (permission.startsWith("cobbleranked.admin")) {
                        if (config.opBypassAdminPermissions) player.hasPermissionLevel(2) else false
                    } else {
                        !config.requiresExplicitPermission()
                    }
            }
        } catch (e: Exception) {
            logger.error("Error checking permission $permission", e)
            fallbackCheck(player, permission)
        }
    }

    private fun fallbackCheck(player: ServerPlayerEntity, permission: String): Boolean {
        return if (permission.startsWith("cobbleranked.admin")) {
            player.hasPermissionLevel(2)
        } else {
            if (config.requiresExplicitPermission()) player.hasPermissionLevel(2) else true
        }
    }

    fun hasAnyPermission(player: ServerPlayerEntity, vararg permissions: String): Boolean =
        permissions.any { hasPermission(player, it) }

    suspend fun grantPermission(playerUuid: UUID, permission: String): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            user.data().clear { node ->
                node.type == NodeType.PERMISSION && node.key == permission
            }
            user.data().add(PermissionNode.builder(permission).build())
            luckPerms?.userManager?.saveUser(user)
            return true
        } catch (e: Exception) {
            logger.error("Failed to grant permission '$permission' to $playerUuid", e)
            return false
        }
    }

    suspend fun denyPermission(playerUuid: UUID, permission: String): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            user.data().clear { node ->
                node.type == NodeType.PERMISSION && node.key == permission
            }
            user.data().add(PermissionNode.builder(permission).value(false).build())
            luckPerms?.userManager?.saveUser(user)
            return true
        } catch (e: Exception) {
            logger.error("Failed to deny permission '$permission' to $playerUuid", e)
            return false
        }
    }

    suspend fun grantTemporaryPermission(playerUuid: UUID, permission: String, durationSeconds: Long): Boolean {
        if (durationSeconds <= 0) return grantPermission(playerUuid, permission)

        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            user.data().clear { node ->
                node.type == NodeType.PERMISSION && node.key == permission && node.hasExpiry()
            }

            val node = PermissionNode.builder(permission)
                .expiry(durationSeconds, TimeUnit.SECONDS)
                .build()
            user.data().add(node)
            luckPerms?.userManager?.saveUser(user)
            return true
        } catch (e: Exception) {
            logger.error("Failed to grant temporary permission '$permission' to $playerUuid", e)
            return false
        }
    }

    suspend fun revokePermission(playerUuid: UUID, permission: String): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            user.data().clear { node ->
                node.type == NodeType.PERMISSION && node.key == permission
            }

            luckPerms?.userManager?.saveUser(user)
            return true
        } catch (e: Exception) {
            logger.error("Failed to revoke permission '$permission' from $playerUuid", e)
            return false
        }
    }

    suspend fun updateRankPermissions(playerUuid: UUID, oldRankKey: String?, newRankKey: String) {
        if (!config.enabled || luckPerms == null) return

        val user = getOrLoadUser(playerUuid) ?: return

        try {
            if (oldRankKey != null && oldRankKey != newRankKey) {
                removeRankPermission(user, oldRankKey)
            }

            addRankPermission(user, newRankKey)

            val oldMapping = oldRankKey?.let { config.tierMappings[it.uppercase()] }
            val newMapping = config.tierMappings[newRankKey.uppercase()]

            if (config.removeOnRankLoss && oldMapping != null && oldRankKey != newRankKey) {
                removeRankDisplay(user, oldMapping)
            }

            if (newMapping != null) {
                addRankDisplay(user, newMapping)
            }

            try {
                luckPerms?.userManager?.saveUser(user)
                logger.info("Updated rank permissions for $playerUuid: $oldRankKey -> $newRankKey")
            } catch (saveError: Exception) {
                logger.error("Failed to save LuckPerms data for $playerUuid", saveError)
            }
        } catch (e: Exception) {
            logger.error("Error updating rank permissions for $playerUuid", e)
        }
    }

    private fun removeRankPermission(user: User, rankKey: String) {
        val rankPermission = Permissions.Rank.forRank(rankKey)
        val titlePermission = Permissions.Rank.titleForRank(rankKey)

        user.data().clear { node ->
            node.type == NodeType.PERMISSION && (
                node.key == rankPermission ||
                node.key == titlePermission
            )
        }
    }

    private fun addRankPermission(user: User, rankKey: String) {
        val rankPermission = Permissions.Rank.forRank(rankKey)
        val titlePermission = Permissions.Rank.titleForRank(rankKey)

        user.data().clear { node ->
            node.type == NodeType.PERMISSION && (
                node.key == rankPermission ||
                node.key == titlePermission
            )
        }

        user.data().add(PermissionNode.builder(rankPermission).build())
        user.data().add(PermissionNode.builder(titlePermission).build())
    }

    private fun removeRankDisplay(user: User, mapping: TierMapping) {
        if (config.shouldSyncPrefix() && mapping.prefix != null) {
            user.data().clear { node ->
                node.type == NodeType.PREFIX &&
                node is PrefixNode &&
                node.metaValue == mapping.prefix
            }
        }
        if (config.shouldSyncSuffix() && mapping.suffix != null) {
            user.data().clear { node ->
                node.type == NodeType.SUFFIX &&
                node is SuffixNode &&
                node.metaValue == mapping.suffix
            }
        }
        if (config.shouldSyncGroup() && mapping.group != null) {
            user.data().clear { node ->
                node.type == NodeType.INHERITANCE &&
                node is InheritanceNode &&
                node.groupName == mapping.group
            }
        }
    }

    private fun addRankDisplay(user: User, mapping: TierMapping) {
        if (config.shouldSyncPrefix() && mapping.prefix != null) {
            user.data().clear { node ->
                node.type == NodeType.PREFIX &&
                node is PrefixNode &&
                node.metaValue == mapping.prefix
            }
            user.data().add(PrefixNode.builder(mapping.prefix, mapping.weight).build())
        }
        if (config.shouldSyncSuffix() && mapping.suffix != null) {
            user.data().clear { node ->
                node.type == NodeType.SUFFIX &&
                node is SuffixNode &&
                node.metaValue == mapping.suffix
            }
            user.data().add(SuffixNode.builder(mapping.suffix, mapping.weight).build())
        }
        if (config.shouldSyncGroup() && mapping.group != null) {
            user.data().clear { node ->
                node.type == NodeType.INHERITANCE &&
                node is InheritanceNode &&
                node.groupName == mapping.group
            }
            user.data().add(InheritanceNode.builder(mapping.group).build())
        }
    }

    fun getContextSet(player: ServerPlayerEntity? = null): ContextSet {
        val builder = ImmutableContextSet.builder()

        if (config.context.enableServerContext && player != null) {
            val serverName = com.gashi.cobbleranked.ServiceLocator.config.main.crossServer.serverId
            builder.add(config.context.serverKey, serverName)
        }
        if (config.context.enableWorldContext && player != null) {
            val worldName = player.world?.registryKey?.value?.path ?: "overworld"
            builder.add(config.context.worldKey, worldName)
        }

        return builder.build()
    }

    fun createContextSet(vararg contexts: Pair<String, String>): ContextSet {
        val builder = ImmutableContextSet.builder()
        contexts.forEach { (key, value) -> builder.add(key, value) }
        return builder.build()
    }

    suspend fun grantPermissionWithContext(playerUuid: UUID, permission: String, contextSet: ContextSet): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            val node = PermissionNode.builder(permission).withContext(contextSet).build()
            val result = user.data().add(node)
            if (result.wasSuccessful()) {
                luckPerms?.userManager?.saveUser(user)
                return true
            }
            return false
        } catch (e: Exception) {
            logger.error("Failed to grant permission with context '$permission' to $playerUuid", e)
            return false
        }
    }

    suspend fun updatePlayerMetadata(
        playerUuid: UUID,
        elo: Int? = null,
        wins: Int? = null,
        losses: Int? = null,
        matches: Int? = null,
        tier: String? = null,
        format: String? = null
    ): Boolean {
        if (!config.enabled || luckPerms == null) return false

        val meta = config.metadata
        if (!meta.storeElo && !meta.storeWinsLosses && !meta.storeTier && !meta.storeMatches) return false

        val user = getOrLoadUser(playerUuid) ?: return false
        val prefix = meta.keyPrefix

        try {
            val formatSuffix = format?.let { "_${it.lowercase()}" } ?: ""

            user.data().clear { node ->
                if (node is MetaNode) {
                    val key = node.metaKey
                    key.startsWith("${prefix}_") && (format == null || key.endsWith(formatSuffix))
                } else false
            }

            if (meta.storeElo && elo != null) {
                user.data().add(MetaNode.builder("${prefix}_elo$formatSuffix", elo.toString()).build())
            }
            if (meta.storeWinsLosses) {
                if (wins != null) {
                    user.data().add(MetaNode.builder("${prefix}_wins$formatSuffix", wins.toString()).build())
                }
                if (losses != null) {
                    user.data().add(MetaNode.builder("${prefix}_losses$formatSuffix", losses.toString()).build())
                }
            }
            if (meta.storeTier && tier != null) {
                user.data().add(MetaNode.builder("${prefix}_tier$formatSuffix", tier).build())
            }
            if (meta.storeMatches && matches != null) {
                user.data().add(MetaNode.builder("${prefix}_matches$formatSuffix", matches.toString()).build())
            }

            luckPerms?.userManager?.saveUser(user)
            return true
        } catch (e: Exception) {
            logger.error("Error updating metadata for $playerUuid", e)
            return false
        }
    }

    fun getMetaValue(playerUuid: UUID, key: String): String? {
        val user = luckPerms?.userManager?.getUser(playerUuid) ?: return null
        val metaKey = "${config.metadata.keyPrefix}_$key"
        return user.cachedData.metaData.getMetaValue(metaKey)
    }

    fun getPrimaryGroup(playerUuid: UUID): String? {
        val user = luckPerms?.userManager?.getUser(playerUuid) ?: return null
        return user.primaryGroup
    }

    suspend fun setPrimaryGroup(playerUuid: UUID, groupName: String): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            val node = InheritanceNode.builder(groupName).build()
            val result = user.data().add(node)
            if (result.wasSuccessful()) {
                luckPerms?.userManager?.saveUser(user)
                return true
            }
            return false
        } catch (e: Exception) {
            logger.error("Failed to set primary group for $playerUuid", e)
            return false
        }
    }

    suspend fun addPrefix(playerUuid: UUID, prefix: String, priority: Int): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            val node = PrefixNode.builder(prefix, priority).build()
            val result = user.data().add(node)
            if (result.wasSuccessful()) {
                luckPerms?.userManager?.saveUser(user)
                return true
            }
            return false
        } catch (e: Exception) {
            logger.error("Failed to add prefix for $playerUuid", e)
            return false
        }
    }

    suspend fun addSuffix(playerUuid: UUID, suffix: String, priority: Int): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            val node = SuffixNode.builder(suffix, priority).build()
            val result = user.data().add(node)
            if (result.wasSuccessful()) {
                luckPerms?.userManager?.saveUser(user)
                return true
            }
            return false
        } catch (e: Exception) {
            logger.error("Failed to add suffix for $playerUuid", e)
            return false
        }
    }

    suspend fun clearChatMeta(playerUuid: UUID): Boolean {
        val user = getOrLoadUser(playerUuid) ?: return false

        try {
            user.data().clear { it is PrefixNode }
            user.data().clear { it is SuffixNode }
            luckPerms?.userManager?.saveUser(user)
            return true
        } catch (e: Exception) {
            logger.error("Error clearing chat meta for $playerUuid", e)
            return false
        }
    }

    private suspend fun getOrLoadUser(uuid: UUID): User? {
        val lp = luckPerms ?: return null
        return try {
            lp.userManager.getUser(uuid)
                ?: withTimeout(5.seconds) {
                    lp.userManager.loadUser(uuid).await()
                }
        } catch (e: TimeoutException) {
            logger.warn("Timed out loading LuckPerms user data for $uuid")
            null
        } catch (e: Exception) {
            logger.error("Failed to load user $uuid: ${e.message}", e)
            null
        }
    }
}
