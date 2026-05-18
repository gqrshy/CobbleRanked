package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

/**
 * LuckPerms integration configuration.
 */
@Serializable
data class LuckPermsConfig(
    val enabled: Boolean = false,
    val syncMode: SyncMode = SyncMode.SUFFIX,
    val removeOnRankLoss: Boolean = true,
    val updateIntervalSeconds: Int = 0,
    val permissionMode: PermissionMode = PermissionMode.ALLOW_BY_DEFAULT,
    val metadata: MetadataSettings = MetadataSettings(),
    val context: ContextSettings = ContextSettings(),
    val tierMappings: Map<String, TierMapping> = defaultTierMappings(),
    val customMappings: Map<String, TierMapping> = emptyMap()
) {
    @Serializable
    enum class SyncMode { PREFIX, SUFFIX, GROUP, ALL }

    @Serializable
    enum class PermissionMode { ALLOW_BY_DEFAULT, REQUIRE_PERMISSION }

    fun requiresExplicitPermission(): Boolean = permissionMode == PermissionMode.REQUIRE_PERMISSION

    fun shouldSyncPrefix(): Boolean = enabled && (syncMode == SyncMode.PREFIX || syncMode == SyncMode.ALL)
    fun shouldSyncSuffix(): Boolean = enabled && (syncMode == SyncMode.SUFFIX || syncMode == SyncMode.ALL)
    fun shouldSyncGroup(): Boolean = enabled && (syncMode == SyncMode.GROUP || syncMode == SyncMode.ALL)

    fun getMappingForTier(tierKey: String): TierMapping? = tierMappings[tierKey.uppercase()]
    fun getCustomMapping(format: String, tierKey: String): TierMapping? =
        customMappings["${format.uppercase()}:${tierKey.uppercase()}"] ?: getMappingForTier(tierKey)

    companion object {
        fun defaultTierMappings() = mapOf(
            "POKEBALL" to TierMapping(group = "pokeball_rank", suffix = " &f[Poké Ball]&r", weight = 100),
            "GREATBALL" to TierMapping(group = "greatball_rank", suffix = " &9[Great Ball]&r", weight = 101),
            "ULTRABALL" to TierMapping(group = "ultraball_rank", suffix = " &e[Ultra Ball]&r", weight = 102),
            "MASTERBALL" to TierMapping(group = "masterball_rank", suffix = " &5[Master Ball]&r", weight = 103),
            "BEASTBALL" to TierMapping(group = "beastball_rank", suffix = " &b[Beast Ball]&r", weight = 104),
            "CHERISH" to TierMapping(group = "cherish_rank", suffix = " &c[Cherish Ball]&r", weight = 105)
        )
    }
}

/**
 * Mapping for a single rank tier to LuckPerms properties.
 */
@Serializable
data class TierMapping(
    val group: String? = null,
    val prefix: String? = null,
    val suffix: String? = null,
    val weight: Int = 100,
    val metadata: Map<String, String> = emptyMap()
)
