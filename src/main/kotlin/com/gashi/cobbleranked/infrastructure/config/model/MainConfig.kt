package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class MainConfig(
    val language: String = "en-us",
    /** Global server timezone in IANA format (e.g., "Asia/Tokyo", "America/New_York", "UTC"). Used by season scheduling, daily limits, and mission resets. */
    val timezone: String = "Asia/Tokyo",
    val crossServer: CrossServerConfig = CrossServerConfig(),
    val database: DatabaseConfig = DatabaseConfig(),
    val debug: DebugConfig = DebugConfig(),
    val music: MusicSystemConfig = MusicSystemConfig(),
    val stadiumCamera: StadiumCameraConfig = StadiumCameraConfig(),
    /**
     * Whether THIS server may open, close and pay out ranked seasons (and run the startup reward
     * reconcile and ELO decay) on the shared database. Set it to false on test servers that share
     * the production DB (Pruebas): they then follow the season state from the DB like a lobby.
     */
    val seasonAuthority: Boolean = true,
    val globalQueue: GlobalQueueConfig = GlobalQueueConfig()
)

/**
 * One ranked/casual queue shared by several region servers (Kanto + Kalos). Each server stays a normal
 * single-server CobbleRanked: when two players from different regions are paired, one region is picked at
 * random, the other player is moved there through Velocity (SCRankedProxy plugin), and the match then runs
 * exactly like a local one. Unrelated to the older [CrossServerConfig] (dedicated battle server), which must
 * stay disabled when this is on.
 */
@Serializable
data class GlobalQueueConfig(
    val enabled: Boolean = false,
    /** This server's name in Velocity's [servers] list ("kanto", "kalos"). Players are sent to it by this name. */
    val serverId: String = "",
    /** Servers sharing a queue must use the same group; Pruebas uses its own so it never pairs with production. */
    val group: String = "red",
    /** Name shown to players for this region ("Kanto"). Empty = serverId. */
    val displayName: String = "",
    val redisHost: String = "127.0.0.1",
    val redisPort: Int = 6379,
    val redisDatabase: Int = 0,
    /** File with the Redis password (one line); empty = no password. Keeps the secret out of config.yaml. */
    val redisPasswordFile: String = "/home/ubuntu/.sc-redis-pass",
    /** How long the host region waits for the travelling player to arrive before cancelling (no penalty). */
    val arrivalTimeoutSeconds: Int = 60,
    /** Seconds after a match ends before a travelling player is sent back to their region. */
    val returnDelaySeconds: Int = 6
)

@Serializable
data class StadiumCameraConfig(
    val enabled: Boolean = false
)

@Serializable
data class CrossServerConfig(
    val enabled: Boolean = false,
    val serverId: String = "server1",
    val battleServer: String = "",
    val redis: RedisConfig = RedisConfig(),
    val timing: CrossServerTimingConfig = CrossServerTimingConfig(),
    val transferMethod: TransferMethod = TransferMethod.PLUGIN_MESSAGE,
    val transferCommand: String = "server {server}",
    val allowQueueOnBattleServer: Boolean = false
) {
    fun isBattleServer(): Boolean = battleServer.isEmpty() || serverId == battleServer

    /**
     * Build the proxy command for transferring a player to another server.
     * Used when transferMethod is PROXY_COMMAND.
     */
    fun buildTransferCommand(playerName: String, targetServer: String): String {
        return transferCommand.replace("{player}", playerName).replace("{server}", targetServer)
    }
}

/**
 * Method to use for transferring players between servers via proxy.
 */
@Serializable
enum class TransferMethod {
    /**
     * Use BungeeCord plugin messaging channel (recommended for Velocity/BungeeCord).
     * Sends a custom payload packet that the proxy interprets as a server transfer request.
     */
    PLUGIN_MESSAGE,

    /**
     * Use proxy command packet (legacy method for some proxy setups).
     * Sends a command that the proxy executes to transfer the player.
     * The command format is: {proxyCommandPrefix} {playerName} {targetServer}
     * Example: "send Player1 battle" -> proxy executes "/send Player1 battle"
     */
    PROXY_COMMAND
}

@Serializable
data class DatabaseConfig(
    val type: String = "sqlite",
    val sqlite: SqliteConfig = SqliteConfig(),
    val mysql: MysqlConfig = MysqlConfig(),
    val mongodb: MongoDbConfig = MongoDbConfig()
)

@Serializable
data class SqliteConfig(
    val path: String = "config/cobbleranked/data.db"
)

@Serializable
data class MysqlConfig(
    val host: String = "localhost",
    val port: Int = 3306,
    val database: String = "cobbleranked",
    val username: String = "root",
    val password: String = "",
    val pool: PoolConfig = PoolConfig()
)

@Serializable
data class PoolConfig(
    val maxSize: Int = 10,
    val minIdle: Int = 2
)

@Serializable
data class MongoDbConfig(
    val connectionString: String = "mongodb://localhost:27017",
    val database: String = "cobbleranked"
)

@Serializable
data class DebugConfig(
    val enabled: Boolean = false,
    val logBattleEvents: Boolean = false,
    val logMatchmaking: Boolean = false,
    val logGuiInteractions: Boolean = false,
    val logMusicEvents: Boolean = false
)

@Serializable
data class RedisConfig(
    val host: String = "localhost",
    val port: Int = 6379,
    val password: String = "",
    val database: Int = 0,
    val useSsl: Boolean = false
)

@Serializable
data class CrossServerTimingConfig(
    val matchFoundDelaySeconds: Int = 5,
    val battleStartDelaySeconds: Int = 10,
    val playerArrivalTimeoutSeconds: Int = 30
)

@Serializable
data class MusicSystemConfig(
    val enabled: Boolean = true,
    val queueMusic: List<MusicEntry> = listOf(
        MusicEntry("cobbleranked:music.queue.battle_factory_sinnoh"),
        MusicEntry("cobbleranked:music.queue.bw_10"),
        MusicEntry("cobbleranked:music.queue.hall_of_fame_sinnoh"),
        MusicEntry("cobbleranked:music.queue.route113_hoenn2"),
        MusicEntry("cobbleranked:music.queue.south_province_paldea"),
        MusicEntry("cobbleranked:music.queue.sycamore")
    ),
    val teamSelectionMusic: List<MusicEntry> = listOf(
        MusicEntry("cobbleranked:music.selection.team_selection_music"),
        MusicEntry("cobbleranked:music.selection.smvictory"),
        MusicEntry("cobbleranked:music.selection.worldt")
    ),
    val battleMusic: List<EloBattleMusicEntry> = listOf(
        EloBattleMusicEntry(0, 1500, listOf(
            MusicEntry("cobbleranked:music.battle.normal.bdsp_trainer"),
            MusicEntry("cobbleranked:music.battle.normal.bw_battle_subway"),
            MusicEntry("cobbleranked:music.battle.normal.dppt_trainer"),
            MusicEntry("cobbleranked:music.battle.normal.hgss_trainer_johto"),
            MusicEntry("cobbleranked:music.battle.normal.hgss_trainer_kanto"),
            MusicEntry("cobbleranked:music.battle.normal.oras_trainer"),
            MusicEntry("cobbleranked:music.battle.normal.sm_trainer"),
            MusicEntry("cobbleranked:music.battle.normal.swsh_trainer"),
            MusicEntry("cobbleranked:music.battle.normal.usum_trainer"),
            MusicEntry("cobbleranked:music.battle.normal.xy_trainer")
        )),
        EloBattleMusicEntry(1500, 99999, listOf(
            MusicEntry("cobbleranked:music.battle.high_elo.battle_lorekeeper_zinnia_hoenn"),
            MusicEntry("cobbleranked:music.battle.high_elo.vgc_battle_music")
        ))
    )
)

@Serializable
data class MusicEntry(
    val music: String = "",
    val volume: Float = 1.0f,
    val pitch: Float = 1.0f
)

@Serializable
data class EloBattleMusicEntry(
    val minElo: Int = 0,
    val maxElo: Int = Int.MAX_VALUE,
    val musicList: List<MusicEntry> = emptyList()
) {
    fun matches(elo: Int): Boolean = elo in minElo..maxElo
    fun randomMusic(): MusicEntry? = musicList.randomOrNull()
}
