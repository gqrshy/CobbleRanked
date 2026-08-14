package com.gashi.cobbleranked

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import com.gashi.cobbleranked.feature.randombattle.RandomBattleDataStore
import com.gashi.cobbleranked.feature.restriction.ActionRestrictionListener
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.network.NetworkRegistry
import com.gashi.cobbleranked.integration.cobblemon.CobblemonEventListener
import com.gashi.cobbleranked.integration.fabric.DeathListener
import com.gashi.cobbleranked.integration.fabric.PlayerConnectionListener
import com.gashi.cobbleranked.integration.license.ReleaseIdentityService
import com.gashi.cobbleranked.integration.maillib.MailLibIntegration
import com.gashi.cobbleranked.integration.permission.RankChangeListener
import com.gashi.cobbleranked.integration.placeholder.TextPlaceholderApiIntegration
import com.gashi.cobbleranked.presentation.command.AdminCommand
import com.gashi.cobbleranked.presentation.command.CasualCommand
import com.gashi.cobbleranked.presentation.command.MissionsCommand
import com.gashi.cobbleranked.presentation.command.RankedCommand
import kotlinx.coroutines.runBlocking
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.util.Locale

object CobbleRankedMod : ModInitializer {
    const val MOD_ID = "cobbleranked"
    val logger = LoggerFactory.getLogger(MOD_ID)

    @Volatile
    var shuttingDown: Boolean = false

    fun debug(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.enabled) {
            logger.info("[DEBUG] $message")
        }
    }

    fun debugMatchmaking(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.logMatchmaking) {
            logger.info("[MATCHMAKING] $message")
        }
    }

    fun debugGui(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.logGuiInteractions) {
            logger.info("[GUI] $message")
        }
    }

    override fun onInitialize() {
        logger.info("[$MOD_ID] Initializing CobbleRanked v2...")

        val releaseIdentity = ReleaseIdentityService.initialize(getModVersion())
        logger.info(
            "[$MOD_ID] Verified licensed build: customer={}, build={}, fingerprint={}",
            releaseIdentity.customerId,
            releaseIdentity.buildId,
            releaseIdentity.fingerprint,
        )

        NetworkRegistry.register()

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            RankedCommand.register(dispatcher)
            CasualCommand.register(dispatcher)
            MissionsCommand.register(dispatcher)
            AdminCommand.register(dispatcher)
        }

        CobblemonEventListener.register()
        ActionRestrictionListener.register()
        PlayerConnectionListener.register()
        DeathListener.register()
        RankChangeListener.register()
        com.gashi.cobbleranked.integration.discord.DiscordNotificationListener.register()

        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            logger.info("[$MOD_ID] Server started, initializing services...")
            runBlocking { ServiceLocator.initialize(server) }

            GuiConfigLoader.extractAllConfigs()

            TextPlaceholderApiIntegration.register(server)
            MailLibIntegration.initialize()
            // Arclight: register PlaceholderAPI expansion + Bukkit command bridge. No-op on pure-Fabric servers.
            com.gashi.cobbleranked.integration.bukkit.BukkitBridge.initialize()
            com.gashi.cobbleranked.infrastructure.discord.DiscordWebhookService.initialize(ServiceLocator.config.main.discord)

            runBlocking {
                val pageSize = ServiceLocator.config.battle.gui.leaderboardPageSize
                BattleFormat.enabledFormats().forEach { format ->
                    LeaderboardCache.preload(format, pageSize)
                }
            }

            if (ServiceLocator.config.battle.randomBattle.enabled) {
                runBlocking {
                    ServiceLocator.randbatsUpdateService?.ensureLoaded()
                }
                ServiceLocator.randbatsUpdateService?.start()
            }

            logger.info("[$MOD_ID] Services initialized")
            printConfigurationSummary()
        }

        ServerLifecycleEvents.SERVER_STOPPING.register { _ ->
            shuttingDown = true
            logger.info("[$MOD_ID] Server stopping...")
            CobblemonEventListener.unregister()
            RestrictionService.clearAll()
            ServiceLocator.arenaManager?.resetAllArenas()
            com.gashi.cobbleranked.feature.arena.PositionService.clearAll()
            ServiceLocator.shutdown()
        }

        logger.info("[$MOD_ID] Initialization complete")
    }

    private fun printConfigurationSummary() {
        val loader = FabricLoader.getInstance()
        val modVersion = getModVersion()

        val cobblemonVersion = loader.getModContainer("cobblemon")
            .map { it.metadata.version.friendlyString }
            .orElse("Unknown")

        val config = ServiceLocator.config
        val mode = if (config.main.crossServer.enabled) "Cross-Server" else "Single-Server"
        val dbType = config.main.database.type.uppercase(Locale.ROOT)
        val language = config.main.language
        val releaseIdentity = ReleaseIdentityService.current

        logger.info("")
        logger.info("""   ___      _     _     _        __             _            _ """)
        logger.info("""  / __\___ | |__ | |__ | | ___  /__\ __ _ _ __ | | _____  __| |""")
        logger.info(""" / /  / _ \| '_ \| '_ \| |/ _ \/ \/// _` | '_ \| |/ / _ \/ _` |""")
        logger.info("""/ /__| (_) | |_) | |_) | |  __/ _  \ (_| | | | |   <  __/ (_| |""")
        logger.info("""\____/\___/|_.__/|_.__/|_|\___\/ \_/\__,_|_| |_|_|\_\___|\__,_|""")
        logger.info("")
        logger.info("  Version: $modVersion")
        logger.info("  Licensed Customer: ${releaseIdentity.customerId}")
        logger.info("  Build ID: ${releaseIdentity.buildId}")
        logger.info("  Build Fingerprint: ${releaseIdentity.fingerprint}")
        logger.info("  Cobblemon: $cobblemonVersion")
        logger.info("  Mode: $mode")
        logger.info("  Database: $dbType")
        logger.info("  Language: $language")
        logger.info("")
    }

    private fun getModVersion(): String = FabricLoader.getInstance()
        .getModContainer(MOD_ID)
        .map { it.metadata.version.friendlyString }
        .orElse("Unknown")
}
