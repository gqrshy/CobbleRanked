package com.gashi.cobbleranked

import com.gashi.cobbleranked.feature.restriction.ActionRestrictionListener
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.network.NetworkRegistry
import com.gashi.cobbleranked.integration.cobblemon.CobblemonEventListener
import com.gashi.cobbleranked.integration.fabric.DeathListener
import com.gashi.cobbleranked.integration.fabric.PlayerConnectionListener
import com.gashi.cobbleranked.integration.maillib.MailLibIntegration
import com.gashi.cobbleranked.integration.placeholder.TextPlaceholderApiIntegration
import com.gashi.cobbleranked.presentation.command.AdminCommand
import com.gashi.cobbleranked.presentation.command.CasualCommand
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

    /**
     * Debug logging that checks config.debug.enabled setting.
     * Only logs when debug mode is enabled in config.yaml.
     */
    fun debug(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.enabled) {
            logger.info("[DEBUG] $message")
        }
    }

    /**
     * Debug logging for matchmaking that checks config.debug.logMatchmaking setting.
     */
    fun debugMatchmaking(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.logMatchmaking) {
            logger.info("[MATCHMAKING] $message")
        }
    }

    /**
     * Debug logging for battle events that checks config.debug.logBattleEvents setting.
     */
    fun debugBattle(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.logBattleEvents) {
            logger.info("[BATTLE] $message")
        }
    }

    /**
     * Debug logging for GUI interactions that checks config.debug.logGuiInteractions setting.
     */
    fun debugGui(message: String) {
        if (ServiceLocator.isInitialized() && ServiceLocator.config.main.debug.logGuiInteractions) {
            logger.info("[GUI] $message")
        }
    }

    override fun onInitialize() {
        logger.info("[$MOD_ID] Initializing CobbleRanked v2...")

        NetworkRegistry.register()

        // 2.4.46 · PokéNav v3 T6: the ranked screens drawn by the mod (contract x3)
        com.gashi.cobbleranked.presentation.fancymenu.RankedX3.init()
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            RankedCommand.register(dispatcher)
            CasualCommand.register(dispatcher)
            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.init()
            AdminCommand.register(dispatcher)
        }

        // Register event listeners
        CobblemonEventListener.register()
        ActionRestrictionListener.register()
        com.gashi.cobbleranked.feature.reward.BilletePremio.registrar()
        com.gashi.cobbleranked.feature.reward.EntregaPremios.registrar()
        PlayerConnectionListener.register()
        DeathListener.register()

        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            logger.info("[$MOD_ID] Server started, initializing services...")
            runBlocking { ServiceLocator.initialize(server) }
            com.gashi.cobbleranked.feature.reward.EntregaPremios.alArrancar()

            // Extract default GUI configs
            GuiConfigLoader.extractAllConfigs()

            TextPlaceholderApiIntegration.register(server)
            MailLibIntegration.initialize()
            com.gashi.cobbleranked.integration.arclight.CommandExecutor.initialize()
            // 2.4.0 · anti win-trade v2 telemetry (own thread, own connection; never blocks the boot).
            try {
                val v = FabricLoader.getInstance().getModContainer(MOD_ID).map { it.metadata.version.friendlyString }.orElse("?")
                com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.start(v)
            } catch (e: Throwable) { logger.warn("[$MOD_ID] Telemetry not started: ${e.message}") }
            logger.info("[$MOD_ID] Services initialized")
            printConfigurationSummary()
        }

        ServerLifecycleEvents.SERVER_STOPPING.register { _ ->
            // 2.3.34/2.3.35 · recovery commands: admission closed before anything else, even the log line (Codex cierres 32-33)
            try { com.gashi.cobbleranked.presentation.command.AdminCommand.cerrarAdmision() } catch (_: Throwable) {}
            logger.info("[$MOD_ID] Server stopping...")
            try {
                if (ServiceLocator.isInitialized()) ServiceLocator.battleCoordinator.onServerStopping()
            } catch (e: Exception) {
                logger.error("[$MOD_ID] Match cleanup on stop failed: ${e.message}", e)
            }
            // 2.4.13 · Telemetry only closes its admission here: waiting for its drain before ServiceLocator.shutdown()
            // would keep the game's scope alive 3 s more (an ELO save without its rewards). The drain runs after it,
            // on telemetry's own pools and with the config captured at its start.
            // 2.4.14 · ONE 3 s drain budget, counted from here; stop() runs even if the game's shutdown throws.
            try { com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.closeAdmission(3_000L) } catch (_: Throwable) {}
            try {
                CobblemonEventListener.unregister()
                RestrictionService.clearAll()
                ServiceLocator.shutdown()
            } finally {
                try { com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.stop(3_000L) } catch (_: Throwable) {}
            }
        }

        logger.info("[$MOD_ID] Initialization complete")
    }

    private fun printConfigurationSummary() {
        val loader = FabricLoader.getInstance()

        // Get mod versions
        val modVersion = loader.getModContainer(MOD_ID)
            .map { it.metadata.version.friendlyString }
            .orElse("Unknown")

        val cobblemonVersion = loader.getModContainer("cobblemon")
            .map { it.metadata.version.friendlyString }
            .orElse("Unknown")

        // Get configuration values
        val config = ServiceLocator.config
        val mode = if (config.main.crossServer.enabled) "Cross-Server" else "Single-Server"
        val dbType = config.main.database.type.uppercase(Locale.ROOT)
        val language = config.main.language

        // Print ASCII art banner and configuration summary
        logger.info("")
        logger.info("""   ___      _     _     _        __             _            _ """)
        logger.info("""  / __\___ | |__ | |__ | | ___  /__\ __ _ _ __ | | _____  __| |""")
        logger.info(""" / /  / _ \| '_ \| '_ \| |/ _ \/ \/// _` | '_ \| |/ / _ \/ _` |""")
        logger.info("""/ /__| (_) | |_) | |_) | |  __/ _  \ (_| | | | |   <  __/ (_| |""")
        logger.info("""\____/\___/|_.__/|_.__/|_|\___\/ \_/\__,_|_| |_|_|\_\___|\__,_|""")
        logger.info("")
        logger.info("  Version: $modVersion")
        logger.info("  Cobblemon: $cobblemonVersion")
        logger.info("  Mode: $mode")
        logger.info("  Database: $dbType")
        logger.info("  Language: $language")
        logger.info("")
    }
}
