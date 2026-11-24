package com.gashi.cobbleranked.presentation.command

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.api.event.CobbleRankedEvents
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.arena.Position
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache
import com.gashi.cobbleranked.infrastructure.database.migration.V1ToV2Migration
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.infrastructure.api.ApiSyncService
import com.gashi.cobbleranked.integration.placeholder.PlaceholderService
import com.gashi.cobbleranked.integration.placeholder.TextPlaceholderApiIntegration
import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.minecraft.server.command.CommandManager.argument
import net.minecraft.server.command.CommandManager.literal
import net.minecraft.server.command.ServerCommandSource
import net.minecraft.text.ClickEvent
import net.minecraft.text.Text
import java.util.UUID

object AdminCommand {

    private val formatSuggestions = SuggestionProvider<ServerCommandSource> { _, builder ->
        BattleFormat.enabledFormats().forEach { builder.suggest(it.name) }
        builder.buildFuture()
    }

    private val arenaSuggestions = SuggestionProvider<ServerCommandSource> { _, builder ->
        ServiceLocator.arenaManager.getAllArenas().forEach { builder.suggest(it.name) }
        builder.buildFuture()
    }

    private val positionSuggestions = SuggestionProvider<ServerCommandSource> { _, builder ->
        listOf("pos1", "pos2", "exit", "spectator").forEach { builder.suggest(it) }
        builder.buildFuture()
    }

    private val playerSuggestions = SuggestionProvider<ServerCommandSource> { ctx, builder ->
        val input = builder.remainingLowerCase
        val suggested = mutableSetOf<String>()
        // Online players
        ctx.source.server.playerManager.playerList.forEach { player ->
            if (player.name.string.startsWith(input, ignoreCase = true)) {
                builder.suggest(player.name.string)
                suggested.add(player.name.string.lowercase())
            }
        }
        // Cached offline players from userCache byName map
        val userCache = ctx.source.server.userCache
        if (userCache != null && input.length >= 2) {
            try {
                val byNameField = userCache.javaClass.getDeclaredField("byName")
                byNameField.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                val byName = byNameField.get(userCache) as? Map<String, *>
                if (byName != null) {
                    byName.keys.forEach { name ->
                        if (name.startsWith(input, ignoreCase = true) && name.lowercase() !in suggested) {
                            builder.suggest(name)
                        }
                    }
                }
            } catch (_: Exception) { }
        }
        builder.buildFuture()
    }

    fun register(dispatcher: CommandDispatcher<ServerCommandSource>) {
        dispatcher.register(
            literal("rankedadmin")
                .requires { it.hasPermissionLevel(4) }
                // reload
                .then(literal("reload")
                    .executes { reloadConfig(it.source) }
                )
                // setArena <arena_name> <pos1|pos2|exit|spectator>
                .then(literal("setArena")
                    .then(argument("arena_name", StringArgumentType.word())
                        .suggests(arenaSuggestions)
                        .then(argument("pos", StringArgumentType.word())
                            .suggests(positionSuggestions)
                            .executes { ctx ->
                                executeSetArena(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "arena_name"),
                                    StringArgumentType.getString(ctx, "pos")
                                )
                            }
                        )
                    )
                )
                // setexit
                .then(literal("setexit")
                    .executes { executeSetExit(it.source) }
                )
                // teleportArena <arena>
                .then(literal("teleportArena")
                    .then(argument("arena", StringArgumentType.word())
                        .suggests(arenaSuggestions)
                        .executes { ctx ->
                            executeTeleportArena(ctx.source, StringArgumentType.getString(ctx, "arena"))
                        }
                    )
                )
                // arena <status|enable|disable|setcenter|reset>
                .then(literal("arena")
                    .then(literal("status")
                        .executes { executeArenaStatus(it.source) }
                    )
                    .then(literal("enable")
                        .then(argument("arena_name", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeArenaEnable(ctx.source, StringArgumentType.getString(ctx, "arena_name"))
                            }
                        )
                    )
                    .then(literal("disable")
                        .then(argument("arena_name", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeArenaDisable(ctx.source, StringArgumentType.getString(ctx, "arena_name"))
                            }
                        )
                    )
                    .then(literal("setcenter")
                        .then(argument("arena_name", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeArenaSetCenter(ctx.source, StringArgumentType.getString(ctx, "arena_name"), 8)
                            }
                            .then(argument("radius", IntegerArgumentType.integer(1, 50))
                                .executes { ctx ->
                                    executeArenaSetCenter(
                                        ctx.source,
                                        StringArgumentType.getString(ctx, "arena_name"),
                                        IntegerArgumentType.getInteger(ctx, "radius")
                                    )
                                }
                            )
                        )
                    )
                    .then(literal("reset")
                        .executes { executeArenaReset(it.source) }
                    )
                )
                // setelo <player> <format> <elo>
                .then(literal("setelo")
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .then(argument("format", StringArgumentType.word())
                            .suggests(formatSuggestions)
                            .then(argument("elo", IntegerArgumentType.integer(0))
                                .executes { ctx ->
                                    val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                        ?: return@executes 0
                                    setElo(
                                        ctx.source,
                                        uuid,
                                        name,
                                        StringArgumentType.getString(ctx, "format"),
                                        IntegerArgumentType.getInteger(ctx, "elo")
                                    )
                                }
                            )
                        )
                    )
                )
                // addelo <amount> <player> <format>
                .then(literal("addelo")
                    .then(argument("amount", IntegerArgumentType.integer(1))
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .then(argument("format", StringArgumentType.word())
                                .suggests(formatSuggestions)
                                .executes { ctx ->
                                    val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                        ?: return@executes 0
                                    addElo(
                                        ctx.source,
                                        IntegerArgumentType.getInteger(ctx, "amount"),
                                        uuid,
                                        name,
                                        StringArgumentType.getString(ctx, "format")
                                    )
                                }
                            )
                        )
                    )
                )
                // removeelo <amount> <player> <format>
                .then(literal("removeelo")
                    .then(argument("amount", IntegerArgumentType.integer(1))
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .then(argument("format", StringArgumentType.word())
                                .suggests(formatSuggestions)
                                .executes { ctx ->
                                    val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                        ?: return@executes 0
                                    removeElo(
                                        ctx.source,
                                        IntegerArgumentType.getInteger(ctx, "amount"),
                                        uuid,
                                        name,
                                        StringArgumentType.getString(ctx, "format")
                                    )
                                }
                            )
                        )
                    )
                )
                // setflee <player> <amount>
                .then(literal("setflee")
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .then(argument("amount", IntegerArgumentType.integer(0))
                            .executes { ctx ->
                                val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                    ?: return@executes 0
                                setFlee(
                                    ctx.source,
                                    uuid,
                                    name,
                                    IntegerArgumentType.getInteger(ctx, "amount")
                                )
                            }
                        )
                    )
                )
                // season <info|rotate|pause|resume|redistribute|verify>
                .then(literal("season")
                    .then(literal("info")
                        .executes { seasonInfo(it.source) }
                    )
                    .then(literal("rotate")
                        .executes { rotateSeason(it.source) }
                    )
                    .then(literal("pause")
                        .executes { pauseSeason(it.source) }
                    )
                    .then(literal("resume")
                        .executes { resumeSeason(it.source) }
                    )
                    .then(literal("redistribute")
                        .then(argument("seasonName", StringArgumentType.greedyString())
                            .executes { ctx ->
                                executeSeasonRedistribute(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "seasonName")
                                )
                            }
                        )
                    )
                    .then(literal("verify")
                        .then(argument("seasonName", StringArgumentType.greedyString())
                            .executes { ctx ->
                                executeSeasonVerify(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "seasonName")
                                )
                            }
                        )
                    )
                )
                // queue clear
                .then(literal("queue")
                    .then(literal("clear")
                        .executes { clearQueue(it.source) }
                    )
                )
                // usage <export|clear|info>
                .then(literal("usage")
                    .then(literal("export")
                        .executes { ctx ->
                            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
                            exportUsageStats(ctx.source, seasonName)
                        }
                        .then(argument("seasonName", StringArgumentType.string())
                            .executes { ctx ->
                                exportUsageStats(ctx.source, StringArgumentType.getString(ctx, "seasonName"))
                            }
                        )
                    )
                    .then(literal("clear")
                        .then(argument("seasonName", StringArgumentType.string())
                            .executes { ctx ->
                                clearUsageStats(ctx.source, StringArgumentType.getString(ctx, "seasonName"))
                            }
                        )
                    )
                    .then(literal("info")
                        .executes { usageStatsInfo(it.source) }
                    )
                )
                // leaderboard <export>
                .then(literal("leaderboard")
                    .then(literal("export")
                        .executes { ctx ->
                            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"
                            exportLeaderboard(ctx.source, seasonName, 100)
                        }
                        .then(argument("seasonName", StringArgumentType.string())
                            .executes { ctx ->
                                exportLeaderboard(ctx.source, StringArgumentType.getString(ctx, "seasonName"), 100)
                            }
                            .then(argument("limit", IntegerArgumentType.integer(10, 500))
                                .executes { ctx ->
                                    exportLeaderboard(
                                        ctx.source,
                                        StringArgumentType.getString(ctx, "seasonName"),
                                        IntegerArgumentType.getInteger(ctx, "limit")
                                    )
                                }
                            )
                        )
                    )
                )
                // placeholder <test|clear|list>
                .then(literal("placeholder")
                    .then(literal("test")
                        .then(argument("placeholder", StringArgumentType.greedyString())
                            .executes { ctx ->
                                placeholderTest(ctx.source, StringArgumentType.getString(ctx, "placeholder"))
                            }
                        )
                    )
                    .then(literal("clear")
                        .executes { placeholderClear(it.source) }
                    )
                    .then(literal("list")
                        .executes { placeholderList(it.source) }
                    )
                    .then(literal("status")
                        .executes { placeholderStatus(it.source) }
                    )
                )
                // migrate sqlite <v1_db_path> <season_name>
                // migrate mysql <v1_host> <v1_db> <v1_user> <v1_pass> <season_name>
                // migrate mongodb <v1_uri> <v1_db> <season_name>
                // migrate season <v1_seasons_json5_path>
                .then(literal("migrate")
                    .then(literal("sqlite")
                        .then(argument("v1_db_path", StringArgumentType.string())
                            .then(argument("season_name", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    executeMigrationSqlite(
                                        ctx.source,
                                        StringArgumentType.getString(ctx, "v1_db_path"),
                                        StringArgumentType.getString(ctx, "season_name")
                                    )
                                }
                            )
                        )
                    )
                    .then(literal("mysql")
                        .then(argument("v1_host", StringArgumentType.string())
                            .then(argument("v1_database", StringArgumentType.string())
                                .then(argument("v1_username", StringArgumentType.string())
                                    .then(argument("v1_password", StringArgumentType.string())
                                        .then(argument("season_name", StringArgumentType.greedyString())
                                            .executes { ctx ->
                                                executeMigrationMysql(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "v1_host"),
                                                    StringArgumentType.getString(ctx, "v1_database"),
                                                    StringArgumentType.getString(ctx, "v1_username"),
                                                    StringArgumentType.getString(ctx, "v1_password"),
                                                    StringArgumentType.getString(ctx, "season_name")
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                        )
                    )
                    .then(literal("mongodb")
                        .then(argument("v1_uri", StringArgumentType.string())
                            .then(argument("v1_database", StringArgumentType.string())
                                .then(argument("season_name", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        executeMigrationMongodb(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "v1_uri"),
                                            StringArgumentType.getString(ctx, "v1_database"),
                                            StringArgumentType.getString(ctx, "season_name")
                                        )
                                    }
                                )
                            )
                        )
                    )
                    // migrate season <v1_seasons_json5_path>
                    .then(literal("season")
                        .then(argument("v1_config_path", StringArgumentType.string())
                            .executes { ctx ->
                                executeMigrationSeasonConfig(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "v1_config_path")
                                )
                            }
                        )
                    )
                )
                // api <sync|status|test>
                .then(literal("api")
                    .then(literal("sync")
                        .executes { executeApiSync(it.source) }
                    )
                    .then(literal("status")
                        .executes { executeApiStatus(it.source) }
                    )
                    .then(literal("test")
                        .executes { executeApiTest(it.source) }
                    )
                )
                // rewards reset <player> / rewards requeue <player> / rewards resetAll <player>
                .then(literal("rewards")
                    .then(literal("reset")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx -> enOrden(ctx.source, "reset", StringArgumentType.getString(ctx, "player")) { u, n -> executeRewardsReset(ctx.source, u, n) } }
                        )
                    )
                    .then(literal("requeue")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx -> enOrden(ctx.source, "requeue", StringArgumentType.getString(ctx, "player")) { u, n -> executeRewardsRequeue(ctx.source, u, n) } }
                        )
                    )
                    .then(literal("resetAll")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx -> enOrden(ctx.source, "resetAll", StringArgumentType.getString(ctx, "player")) { u, n -> executeRewardsResetAll(ctx.source, u, n) } }
                        )
                    )
                )
                // 2.3.0 · buzon enviar <season> [seco] | buzon prueba <player>: prize tickets in the network Buzón
                .then(literal("buzon")
                    .then(literal("enviar")
                        .then(argument("season", StringArgumentType.string())
                            .executes { ctx -> executeBuzonEnviar(ctx.source, StringArgumentType.getString(ctx, "season"), false) }
                            .then(literal("seco")
                                .executes { ctx -> executeBuzonEnviar(ctx.source, StringArgumentType.getString(ctx, "season"), true) }
                            )
                        )
                    )
                    .then(literal("prueba")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx -> executeBuzonPrueba(ctx.source, StringArgumentType.getString(ctx, "player")) }
                        )
                    )
                )
                // wintrade [player] — anti win-trading: most flagged players, or one player's voided matches
                // 2.4.0 · historial <player> [rival|*] [n] — anti win-trade v2 telemetry, read only
                .then(literal("historial")
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx -> executeHistorial(ctx.source, StringArgumentType.getString(ctx, "player"), null, 10) }
                        .then(literal("*")
                            .executes { ctx -> executeHistorial(ctx.source, StringArgumentType.getString(ctx, "player"), null, 10) }
                            .then(argument("n", IntegerArgumentType.integer(1, 50))
                                .executes { ctx ->
                                    executeHistorial(ctx.source, StringArgumentType.getString(ctx, "player"), null, IntegerArgumentType.getInteger(ctx, "n"))
                                }
                            )
                        )
                        .then(argument("rival", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx ->
                                executeHistorial(ctx.source, StringArgumentType.getString(ctx, "player"), StringArgumentType.getString(ctx, "rival"), 10)
                            }
                            .then(argument("n", IntegerArgumentType.integer(1, 50))
                                .executes { ctx ->
                                    executeHistorial(
                                        ctx.source, StringArgumentType.getString(ctx, "player"),
                                        StringArgumentType.getString(ctx, "rival"), IntegerArgumentType.getInteger(ctx, "n")
                                    )
                                }
                            )
                        )
                    )
                )
                .then(literal("wintrade")
                    .executes { ctx -> executeWinTrade(ctx.source, null, null) }
                    .then(literal("prueba")
                        .executes { ctx ->
                            val source = ctx.source
                            ServiceLocator.modScope.launch {
                                val fails = com.gashi.cobbleranked.feature.battle.WinTradeGuard.selfTest()
                                val msg = if (fails.isEmpty()) "§a[WinTrade] AUTOPRUEBA OK"
                                    else "§c[WinTrade] AUTOPRUEBA FALLA: " + fails.joinToString("; ")
                                source.server.execute { source.sendFeedback({ Text.literal(msg) }, false) }
                            }
                            Command.SINGLE_SUCCESS
                        }
                    )
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx ->
                            // Name resolution may hit Mojang when the name is not cached: never on
                            // the server thread.
                            val source = ctx.source
                            val input = StringArgumentType.getString(ctx, "player")
                            val online = source.server.playerManager.getPlayer(input)
                            if (online != null) return@executes executeWinTrade(source, online.uuid, online.name.string)
                            ServiceLocator.modScope.launch {
                                val profile = try {
                                    runCatching { UUID.fromString(input) }.getOrNull()
                                        ?.let { u -> com.mojang.authlib.GameProfile(u, source.server.userCache?.getByUuid(u)?.orElse(null)?.name ?: input) }
                                        ?: source.server.userCache?.findByName(input)?.orElse(null)
                                } catch (e: Exception) { null }
                                source.server.execute {
                                    if (profile == null) {
                                        source.sendError(LangService.getText("admin_player_not_found", "{player_name}" to input))
                                    } else {
                                        executeWinTrade(source, profile.id, profile.name)
                                    }
                                }
                            }
                            Command.SINGLE_SUCCESS
                        }
                    )
                )
                // clearrestriction <player> — emergency clear of stale RestrictionLevel
                // menuprueba <player> — 2.1.6: logs the rank cards of the FancyMenu rewards screen (first time / repeated)
                .then(literal("menuprueba")
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx ->
                            val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                ?: return@executes 0
                            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.pruebaRangos(uuid, name)
                            ctx.source.sendFeedback({ Text.literal("§a[RankedMenu] prueba de $name en el log del servidor") }, false)
                            Command.SINGLE_SUCCESS
                        }
                    )
                )
                .then(literal("clearrestriction")
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx ->
                            val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                ?: return@executes 0
                            executeClearRestriction(ctx.source, uuid, name)
                        }
                    )
                )
                // debug commands — diagnose claim issues
                .then(literal("debug")
                    .then(literal("stats")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx ->
                                val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                    ?: return@executes 0
                                executeDebugStats(ctx.source, uuid, name)
                            }
                        )
                    )
                    .then(literal("milestones")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx ->
                                val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                    ?: return@executes 0
                                executeDebugMilestones(ctx.source, uuid, name)
                            }
                        )
                    )
                    .then(literal("pending")
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx ->
                                val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                    ?: return@executes 0
                                executeDebugPending(ctx.source, uuid, name)
                            }
                        )
                    )
                    .then(literal("config")
                        .executes { executeDebugConfig(it.source) }
                        .then(argument("player", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes { ctx ->
                                val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                    ?: return@executes 0
                                executeDebugConfigForPlayer(ctx.source, uuid, name)
                            }
                        )
                    )
                )
                // forceend - Show active battles with clickable [×] to force-end
                .then(literal("forceend")
                    .executes { showActiveBattles(it.source) }
                    .then(argument("match_id", StringArgumentType.word())
                        .suggests { _, builder ->
                            ServiceLocator.battleStateManager.getAllMatches().forEach { match ->
                                builder.suggest(match.id.toString())
                            }
                            builder.buildFuture()
                        }
                        .executes { ctx ->
                            forceEndMatch(
                                ctx.source,
                                StringArgumentType.getString(ctx, "match_id")
                            )
                        }
                    )
                )
        )
    }

    private fun reloadConfig(source: ServerCommandSource): Int {
        // Reload language files
        com.gashi.cobbleranked.infrastructure.lang.LangService.reload()

        // Reload season presets
        com.gashi.cobbleranked.infrastructure.config.PresetLoader.reloadAll()

        // Reload GUI configs (clear cache, will reload on next GUI open)
        com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader.reloadAll()

        // Reload season config and reinitialize SeasonManager
        ServiceLocator.modScope.launch {
            val success = ServiceLocator.reloadSeasonConfig()
            source.server.execute {
                if (success) {
                    source.sendFeedback({ LangService.getText("admin_config_season_reload_success") }, true)
                } else {
                    source.sendError(LangService.getText("admin_config_season_reload_failed"))
                }
            }
        }

        // Reload reward and mission configs
        if (ServiceLocator.reloadRewardConfig()) {
            source.sendFeedback({ Text.literal("§aReward config reloaded") }, false)
        } else {
            source.sendError(Text.literal("§cFailed to reload reward config"))
        }
        if (ServiceLocator.reloadMissionConfig()) {
            source.sendFeedback({ Text.literal("§aMission config reloaded") }, false)
        } else {
            source.sendError(Text.literal("§cFailed to reload mission config"))
        }

        // Reload ELO config and restart decay task
        ServiceLocator.reloadEloConfig()

        // Reload arena config (preserves in-use arenas for active battles)
        ServiceLocator.arenaManager.reloadFromDisk()

        source.sendFeedback({ LangService.getText("admin_config_reload_success") }, true)
        source.sendFeedback({ LangService.getText("admin_config_reload_note") }, false)
        return Command.SINGLE_SUCCESS
    }

    // ==================== ARENA COMMANDS ====================

    private fun executeSetArena(source: ServerCommandSource, arenaName: String, pos: String): Int {
        val player = source.player
        if (player == null) {
            source.sendError(LangService.getText("admin_player_only_command"))
            return 0
        }

        val validPositions = listOf("pos1", "pos2", "exit", "spectator")
        if (pos !in validPositions) {
            source.sendError(LangService.getText("admin_arena_invalid_position"))
            return 0
        }

        val position = Position(
            player.x, player.y, player.z,
            player.yaw, player.pitch
        )
        val world = player.world.registryKey.value.toString()

        ServiceLocator.arenaManager.setArenaPosition(arenaName, pos, position, world)

        source.sendFeedback({
            LangService.getText("admin_arena_position_set_at",
                "{arena_name}" to arenaName,
                "{arena_position}" to pos,
                "{arena_x}" to position.x.toInt().toString(),
                "{arena_y}" to position.y.toInt().toString(),
                "{arena_z}" to position.z.toInt().toString()
            )
        }, true)

        // Guide message
        when (pos) {
            "pos1" -> source.sendFeedback({ LangService.getText("admin_arena_setup_next_pos2", "{arena_name}" to arenaName) }, false)
            "pos2" -> {
                source.sendFeedback({ LangService.getText("admin_arena_ready") }, false)
                val isCrossServer = ServiceLocator.crossServerManager?.isEnabled == true
                if (isCrossServer) {
                    source.sendFeedback({ LangService.getText("admin_arena_exit_optional", "{arena_name}" to arenaName) }, false)
                    source.sendFeedback({ LangService.getText("admin_arena_cross_server_note") }, false)
                } else {
                    source.sendFeedback({ LangService.getText("admin_arena_set_exit_hint", "{arena_name}" to arenaName) }, false)
                }
            }
        }

        return Command.SINGLE_SUCCESS
    }

    private fun executeSetExit(source: ServerCommandSource): Int {
        val player = source.player
        if (player == null) {
            source.sendError(LangService.getText("admin_player_only_command"))
            return 0
        }

        val position = Position(
            player.x, player.y, player.z,
            player.yaw, player.pitch
        )

        ServiceLocator.arenaManager.setGlobalExitPosition(position)

        source.sendFeedback({
            LangService.getText("admin_arena_global_exit_set",
                "{arena_x}" to position.x.toInt().toString(),
                "{arena_y}" to position.y.toInt().toString(),
                "{arena_z}" to position.z.toInt().toString()
            )
        }, true)
        source.sendFeedback({ LangService.getText("admin_arena_global_exit_note") }, false)

        return Command.SINGLE_SUCCESS
    }

    private fun executeTeleportArena(source: ServerCommandSource, arenaName: String): Int {
        val player = source.player
        if (player == null) {
            source.sendError(LangService.getText("admin_player_only_command"))
            return 0
        }

        val arena = ServiceLocator.arenaManager.getArena(arenaName)
        if (arena == null) {
            source.sendError(LangService.getText("admin_arena_not_found", "{arena_name}" to arenaName))
            return 0
        }

        // Guarded so an admin inspecting an arena is not blocked by their own restriction level.
        com.gashi.cobbleranked.feature.restriction.TeleportGuard.allowing(player.uuid) {
            player.teleport(
                player.serverWorld,
                arena.player1Pos.x, arena.player1Pos.y, arena.player1Pos.z,
                arena.player1Pos.yaw, arena.player1Pos.pitch
            )
        }

        source.sendFeedback({ LangService.getText("admin_arena_teleport", "{arena_name}" to arenaName) }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun executeArenaStatus(source: ServerCommandSource): Int {
        val arenas = ServiceLocator.arenaManager.getAllArenas()
        val stats = ServiceLocator.arenaManager.getStatistics()

        if (arenas.isEmpty()) {
            source.sendFeedback({ LangService.getText("admin_arena_no_arenas_configured") }, false)
            return 0
        }

        source.sendFeedback({ Text.literal("§6§l=== Arena Status ===") }, false)
        source.sendFeedback({ Text.literal("§7Total: ${stats.total} | Available: §a${stats.available} §7| In Use: §c${stats.inUse} §7| Disabled: §8${stats.disabled}") }, false)
        source.sendFeedback({ Text.literal("") }, false)

        arenas.sortedBy { it.name }.forEach { arena ->
            val inUse = ServiceLocator.arenaManager.isInUse(arena.name)
            val status = when {
                !arena.enabled -> "§8[DISABLED]"
                inUse -> "§c[IN USE]"
                else -> "§a[AVAILABLE]"
            }
            source.sendFeedback({
                Text.literal("$status §f${arena.name} §7- pos1: (${arena.player1Pos.x.toInt()}, ${arena.player1Pos.y.toInt()}, ${arena.player1Pos.z.toInt()})")
            }, false)
        }

        return Command.SINGLE_SUCCESS
    }

    private fun executeArenaEnable(source: ServerCommandSource, arenaName: String): Int {
        if (ServiceLocator.arenaManager.setArenaEnabled(arenaName, true)) {
            source.sendFeedback({ LangService.getText("admin_arena_enabled", "{arena_name}" to arenaName) }, true)
        } else {
            source.sendError(LangService.getText("admin_arena_not_found", "{arena_name}" to arenaName))
            return 0
        }
        return Command.SINGLE_SUCCESS
    }

    private fun executeArenaDisable(source: ServerCommandSource, arenaName: String): Int {
        if (ServiceLocator.arenaManager.isInUse(arenaName)) {
            source.sendError(LangService.getText("admin_arena_cannot_disable_in_use", "{arena_name}" to arenaName))
            return 0
        }
        if (ServiceLocator.arenaManager.setArenaEnabled(arenaName, false)) {
            source.sendFeedback({ LangService.getText("admin_arena_disabled", "{arena_name}" to arenaName) }, true)
        } else {
            source.sendError(LangService.getText("admin_arena_not_found", "{arena_name}" to arenaName))
            return 0
        }
        return Command.SINGLE_SUCCESS
    }

    private fun executeArenaSetCenter(source: ServerCommandSource, arenaName: String, radius: Int): Int {
        val player = source.player
        if (player == null) {
            source.sendError(LangService.getText("admin_player_only_command"))
            return 0
        }

        val center = Position(player.x, player.y, player.z, player.yaw, player.pitch)
        if (ServiceLocator.arenaManager.setFieldEffectCenter(arenaName, center, radius)) {
            source.sendFeedback({
                LangService.getText("admin_arena_setcenter_success", "{arena_name}" to arenaName)
            }, true)
            source.sendFeedback({
                LangService.getText("admin_arena_setcenter_position",
                    "{arena_center_x}" to center.x.toInt().toString(),
                    "{arena_center_y}" to center.y.toInt().toString(),
                    "{arena_center_z}" to center.z.toInt().toString()
                )
            }, false)
            source.sendFeedback({
                LangService.getText("admin_arena_setcenter_radius", "{arena_field_radius}" to radius.toString())
            }, false)
        } else {
            source.sendError(LangService.getText("admin_arena_not_found", "{arena_name}" to arenaName))
            return 0
        }
        return Command.SINGLE_SUCCESS
    }

    private fun executeArenaReset(source: ServerCommandSource): Int {
        val resetCount = ServiceLocator.arenaManager.resetAllArenas()
        source.sendFeedback({ LangService.getText("admin_arena_reset_count", "{arena_count}" to resetCount.toString()) }, true)
        return Command.SINGLE_SUCCESS
    }

    // ==================== PLAYER RESOLUTION ====================

    /**
     * Resolve a player identifier (name or UUID) to (UUID, display name).
     * Works for both online and offline players.
     */
    private fun resolvePlayer(source: ServerCommandSource, input: String): Pair<UUID, String>? {
        // Try online player by name
        val onlinePlayer = source.server.playerManager.getPlayer(input)
        if (onlinePlayer != null) {
            return onlinePlayer.uuid to onlinePlayer.name.string
        }

        // Try parsing as UUID directly
        try {
            val uuid = UUID.fromString(input)
            val name = source.server.userCache?.getByUuid(uuid)?.orElse(null)?.name ?: input
            return uuid to name
        } catch (_: IllegalArgumentException) { }

        // Try GameProfile cache by name
        val profile = source.server.userCache?.findByName(input)?.orElse(null)
        if (profile != null) {
            return profile.id to profile.name
        }

        source.sendError(LangService.getText("admin_player_not_found", "{player_name}" to input))
        return null
    }

    // ==================== ELO COMMANDS ====================

    private fun setElo(source: ServerCommandSource, uuid: UUID, playerName: String, formatName: String, elo: Int): Int {
        val format = BattleFormat.fromName(formatName)
        if (format == null) {
            source.sendError(LangService.getText("admin_format_unknown", "{format_name}" to formatName))
            return 0
        }

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                source.sendError(LangService.getText("admin_no_active_season"))
                return 0
            }

        runBlocking {
            val stats = ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
                ?: com.gashi.cobbleranked.core.model.player.FormatStats(uuid, format, seasonName)

            val oldTier = RankTier.fromElo(stats.elo)
            val newTier = RankTier.fromElo(elo)

            // Persist new ELO + update highestElo so tier-reward eligibility check passes.
            val updatedStats = stats.copy(
                elo = elo,
                highestElo = maxOf(stats.highestElo, elo)
            )
            ServiceLocator.formatStatsRepository.save(updatedStats)
            LeaderboardCache.invalidate(format)

            if (oldTier != newTier) {
                CobbleRankedEvents.RANK_CHANGED.invoker().onRankChanged(uuid, oldTier, newTier)

                // Queue rank reward for every tier crossed upwards. EndHandler does this on
                // match-end; admin /setelo bypassed that path so we re-do it here. addRankReward
                // is idempotent (isClaimed dedupe), so even if a match-end later triggers the
                // same tier it will not double-deliver.
                if (newTier.ordinal > oldTier.ordinal) {
                    val rewardManager = ServiceLocator.rewardManager
                    if (rewardManager != null) {
                        try {
                            rewardManager.addRankReward(uuid, newTier.name, seasonName)
                            CobbleRankedMod.logger.info(
                                "[AdminCommand] /setelo queued rank reward for $playerName (tier=${newTier.name})"
                            )
                        } catch (e: Exception) {
                            CobbleRankedMod.logger.error(
                                "[AdminCommand] Failed to queue rank reward for $playerName via /setelo: ${e.message}", e
                            )
                        }
                    }
                }
            }
        }

        source.sendFeedback({
            LangService.getText("admin_elo_set",
                "{player_name}" to playerName,
                "{battle_format}" to format.name,
                "{elo_amount}" to elo.toString()
            )
        }, true)

        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin rewards reset <player>` — wipe every pending_rewards row for the given
     * player. Useful when migrating from an older format where rows were inserted with
     * empty commands or pre-marked as claimed.
     */
    /**
     * `/rankedadmin rewards resetAll <player>` — wipes pending_rewards rows AND claimed
     * milestones for the player. ELO / format_stats are PRESERVED, so every milestone the
     * player still qualifies for (by current/highest ELO, wins, etc.) immediately becomes
     * reclaimable again, and rank rewards re-queue on the next setelo. Use this to re-test
     * the claim flow without wiping a player's progression.
     */

    /**
     * `/rankedadmin clearrestriction <player>` — force-clear a stuck RestrictionLevel.
     * Used when a player's restriction map entry leaked (crash, abnormal disconnect, etc.)
     * and is now silently blocking their GUI clicks.
     */
    private fun executeClearRestriction(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        val before = com.gashi.cobbleranked.feature.restriction.RestrictionService.getLevel(uuid)
        com.gashi.cobbleranked.feature.restriction.RestrictionService.clear(uuid)
        source.sendFeedback({
            Text.literal("§a[Restriction] Cleared for §e$playerName§a (was §f$before§a → §fNONE§a)")
        }, true)
        CobbleRankedMod.logger.info("[AdminCommand] /clearrestriction for $playerName: $before → NONE")
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin debug stats <player>` — print every FormatStats row for the player
     * across all formats and the current season. Pinpoints whether setelo actually wrote.
     */
    private fun executeDebugStats(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        runBlocking {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "<no active season>"
            val sb = StringBuilder("§6[Debug Stats] §e$playerName§r §7(season=§f$seasonName§7)\n")
            for (format in com.gashi.cobbleranked.core.model.BattleFormat.entries
                .filter { !it.isRandomBattle }) {
                val stats = try {
                    ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
                } catch (_: Exception) { null }
                if (stats == null) {
                    sb.append("  §c$format§7: §cNO STATS ROW\n")
                } else {
                    sb.append("  §a$format§7: elo=§f${stats.elo}§7 highestElo=§f${stats.highestElo}§7 ")
                        .append("wins=§f${stats.wins}§7/§f${stats.matches}§r\n")
                }
            }
            source.sendFeedback({ Text.literal(sb.toString().trimEnd()) }, false)
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin debug config` — runtime diagnostic of which config actually loaded and
     * whether the tier->reward linkage is coherent. Fast answer to "why aren't rewards
     * delivering" without reading server logs: surfaces missing rankRewards keys (silent-skip)
     * and tiers whose commands are empty (no delivery, often by design).
     */
    private fun executeDebugConfig(source: ServerCommandSource): Int {
        val cfg = ServiceLocator.config
        val rewards = cfg.rewards
        val elo = cfg.elo
        val configDir = java.io.File("config/cobbleranked")
        val tiers = try { RankTier.entries } catch (_: Throwable) { emptyList() }
        val rankRewardKeys = rewards.rankRewards.keys

        val sb = StringBuilder("§6[Debug Config] §7carga de configuración en runtime\n")
        sb.append("  §7dir: §f${configDir.absolutePath}§7 exists=§f${configDir.exists()}\n")
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "§c<sin season activa>§r"
        sb.append("  §7season activa: §f$seasonName\n")
        sb.append("  §7rating: §f${elo.ratingSystem}§7 startingElo=§f${elo.startingElo}§7 floor=§f${elo.floorElo}\n")
        sb.append("  §7rankRewardsEnabled=§f${rewards.rankRewardsEnabled}§7 useHighestElo=§f${rewards.rankRewardsUseHighestElo}\n")
        sb.append("  §7elo.rankTiers=§f${elo.rankTiers.size}§7  RankTier.entries=§f${tiers.size}§7  rankRewards=§f${rankRewardKeys.size}\n")

        val missing = tiers.map { it.name }.filter { it !in rankRewardKeys }
        when {
            tiers.isEmpty() ->
                sb.append("  §c✘ RankTier.entries vacío — elo.yaml no cargó\n")
            missing.isEmpty() ->
                sb.append("  §a✔ cada tier tiene clave en rankRewards (sin skips por clave faltante)\n")
            else ->
                sb.append("  §c✘ tiers SIN clave en rankRewards (recompensa OMITIDA): §f${missing.joinToString(", ")}\n")
        }

        val emptyCmd = tiers.filter { (rewards.rankRewards[it.name]?.commands ?: emptyList()).isEmpty() }.map { it.name }
        if (emptyCmd.isNotEmpty()) {
            sb.append("  §e○ tiers con commands vacíos (no entregan, suele ser por diseño): §f${emptyCmd.joinToString(", ")}\n")
        }

        sb.append("  §7seasonRewards: ")
            .append(if (rewards.seasonRewards.isEmpty()) "§c<vacío>" else rewards.seasonRewards.entries.joinToString("§7, ") { "§f${it.key}§7(${it.value.size})" })
            .append("\n")
        sb.append("  §7milestones: ")
            .append(if (rewards.milestones.isEmpty()) "§c<vacío>" else rewards.milestones.entries.joinToString("§7, ") { "§f${it.key}§7(${it.value.size})" })
            .append("\n")

        val formats = BattleFormat.enabledFormats().joinToString(", ") { it.name }
        sb.append("  §7formatos activos: §f${if (formats.isEmpty()) "§c<ninguno>" else formats}\n")
        val arenaStats = ServiceLocator.arenaManager.getStatistics()
        sb.append("  §7arenas: §f${arenaStats.available}§7 libres / §f${arenaStats.total}§7 total (§f${arenaStats.inUse}§7 en uso)\n")
        sb.append("  §8tip: §7/rankedadmin debug config <jugador> §8para ver tier+recompensa calculados")

        source.sendFeedback({ Text.literal(sb.toString().trimEnd()) }, false)
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin debug config <player>` — for each format, show the player's elo/highestElo,
     * which value the reward system uses, the computed RankTier, and whether that tier maps to a
     * deliverable reward (distinguishes "missing key" vs "empty commands" vs "would deliver").
     */
    private fun executeDebugConfigForPlayer(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        runBlocking {
            val rewards = ServiceLocator.config.rewards
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: run {
                source.sendError(Text.literal("§cNo hay season activa — no se puede calcular tier/recompensa"))
                return@runBlocking
            }
            val useHighest = rewards.rankRewardsUseHighestElo
            val tiers = try { RankTier.entries } catch (_: Throwable) { emptyList() }
            val sb = StringBuilder("§6[Debug Config] §e$playerName§7 (season=§f$seasonName§7, useHighestElo=§f$useHighest§7, rankRewardsEnabled=§f${rewards.rankRewardsEnabled}§7)\n")

            for (format in BattleFormat.entries.filter { !it.isRandomBattle }) {
                val stats = try { ServiceLocator.formatStatsRepository.find(uuid, format, seasonName) } catch (_: Exception) { null }
                if (stats == null) {
                    sb.append("  §c$format§7: §cNO STATS ROW (no ha jugado este formato)\n")
                    continue
                }
                val effectiveElo = if (useHighest) stats.highestElo else stats.elo
                val tier = RankTier.fromElo(effectiveElo)
                val reward = rewards.rankRewards[tier.name]
                val cmds = reward?.commands ?: emptyList()
                val flag = when {
                    reward == null -> "§c✘ sin clave en rankRewards → OMITIDO"
                    cmds.isEmpty() -> "§e○ commands vacíos → no entrega (¿por diseño?)"
                    else -> "§a✔ ${cmds.size} comando(s) → entregaría"
                }
                sb.append("  §a$format§7: elo=§f${stats.elo}§7 highest=§f${stats.highestElo}§7 → usa §f$effectiveElo\n")
                sb.append("      tier=§f${tier.name}§r §7(${tier.displayName}§7, ord=${tier.ordinal})  reward: $flag\n")
                val next = tiers.firstOrNull { it.ordinal == tier.ordinal + 1 }
                if (next != null) {
                    val faltan = (next.minElo - effectiveElo).coerceAtLeast(0)
                    sb.append("      §7siguiente: §f${next.name}§7 a §f${next.minElo}§7 ELO (faltan §f$faltan§7)\n")
                } else {
                    sb.append("      §7(tier máximo alcanzado)\n")
                }
            }
            source.sendFeedback({ Text.literal(sb.toString().trimEnd()) }, false)
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin debug milestones <player>` — show eligible vs claimed milestones
     * for the player. Reveals whether claim is blocked by progress or claimed-status.
     */
    private fun executeDebugMilestones(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        runBlocking {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: run {
                source.sendError(Text.literal("§cNo active season"))
                return@runBlocking
            }
            val claimed = ServiceLocator.missionRepository.getClaimedMilestones(uuid)
            val sb = StringBuilder("§6[Debug Milestones] §e$playerName§r §7(season=§f$seasonName§7)\n")
            sb.append("  §7Claimed total: §f${claimed.size}\n")
            for (format in com.gashi.cobbleranked.core.model.BattleFormat.entries
                .filter { !it.isRandomBattle }) {
                val milestones = ServiceLocator.config.rewards.getMilestonesForFormat(format)
                if (milestones.isEmpty()) continue
                val stats = ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
                sb.append("  §a$format§7:\n")
                for (m in milestones) {
                    val cur = when (m.type) {
                        com.gashi.cobbleranked.core.model.mission.MilestoneType.MATCHES -> stats?.matches ?: 0
                        com.gashi.cobbleranked.core.model.mission.MilestoneType.WINS -> stats?.wins ?: 0
                        com.gashi.cobbleranked.core.model.mission.MilestoneType.ELO -> stats?.elo ?: com.gashi.cobbleranked.core.model.player.FormatStats.DEFAULT_ELO
                    }
                    val flag = when {
                        claimed.contains(m.id) -> "§9CLAIMED"
                        cur >= m.requirement -> "§aELIGIBLE"
                        else -> "§7locked"
                    }
                    sb.append("    §f${m.id}§7 [${m.type} ${cur}/${m.requirement}] §r$flag§r\n")
                }
            }
            source.sendFeedback({ Text.literal(sb.toString().trimEnd()) }, false)
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin debug pending <player>` — dump every pending_rewards row for the player
     * with claimed status + commands count. Reveals whether queue/dedupe is doing the right thing.
     */
    private fun executeDebugPending(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        runBlocking {
            val all = ServiceLocator.rewardRepository.findPendingRewards(uuid)
            val sb = StringBuilder("§6[Debug Pending] §e$playerName§7 — ${all.size} unclaimed row(s)\n")
            if (all.isEmpty()) {
                sb.append("  §7(no rows — use §6/rankedadmin setelo§7 to trigger a queue)")
            } else {
                for (r in all.take(30)) {
                    sb.append("  §a${r.id}§7 type=${r.rewardType} cmds=${r.commands.size}\n")
                }
                if (all.size > 30) sb.append("  §7... and ${all.size - 30} more")
            }
            source.sendFeedback({ Text.literal(sb.toString().trimEnd()) }, false)
        }
        return Command.SINGLE_SUCCESS
    }

    /** `/rankedadmin wintrade [player]` — read-only staff view of WinTradeGuard's records (DB off the server thread). */
    /** 2.3.0 · Sends (idempotent) the Buzón ticket of every unclaimed row of [season]; [seco] only counts. */
    private fun executeBuzonEnviar(source: ServerCommandSource, season: String, seco: Boolean): Int {
        val fb: (String) -> Unit = { m -> source.server.execute { source.sendFeedback({ Text.literal(m) }, true) } }
        if (!seco && !com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago()) {
            source.sendError(Text.literal("[Buzon] Solo los servidores de pago (Kanto/Kalos) envían billetes."))
            return 0
        }
        // 2.3.20 · a real send needs a Buzón that can store now (present, initialised, buzon.activo); a dry run only counts
        if (!seco && !com.gashi.cobbleranked.integration.buzon.BuzonPuente.operativo()) {
            source.sendError(Text.literal("[Buzon] El Buzón de CustomCoreSCC no está activo en este servidor (falta, está apagado o no arrancó)."))
            return 0
        }
        // 2.3.32 · same local queue as reset/resetAll/requeue/season redistribute, in the order received: a send or a
        // dry count typed after a redistribute reads the rows it wrote (Codex cierre 30)
        encolar(source, "rankedadmin buzon enviar \"$season\"" + (if (seco) " seco" else "")) { runBlocking {
            val rows = try { ServiceLocator.rewardRepository.findUnclaimedBySeason(season) } catch (e: Exception) {
                fb("§c[Buzon] No se pudo leer pending_rewards: ${e.message}"); return@runBlocking
            }
            if (seco) {
                fb("§e[Buzon] SECO · $season: ${rows.size} premios sin cobrar (${rows.groupingBy { it.rewardType }.eachCount()}) · " +
                    "servidor de pago: ${if (com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago()) "sí" else "no"}")
                if (rows.any { com.gashi.cobbleranked.feature.reward.BilletePremio.tieneCosmetico(it.commands) })
                    com.gashi.cobbleranked.presentation.fancymenu.PremioRk.precargarSuspendido() // cosmetic names (one shared load, suspended)
                rows.take(40).forEach { r -> fb("§7 ${r.uuid} · ${com.gashi.cobbleranked.feature.reward.BilletePremio.titulo(r)} · " +
                    com.gashi.cobbleranked.feature.reward.BilletePremio.seccionesPremio(r.commands).joinToString(" | ") { sec ->
                        (sec.condicion?.let { "$it " } ?: "") + sec.lineas.joinToString(", ") }) }
                return@runBlocking
            }
            // one shared queue drains them (max per tick, owners offline only: online ones wait for their disconnect)
            val n = rows.count { com.gashi.cobbleranked.feature.reward.BilletePremio.encolar(it) }
            CobbleRankedMod.logger.info("[Buzon] admin send $season: ${rows.size} unclaimed, $n tickets queued (the rest already sent/queued this boot)")
            fb("§a[Buzon] $season: ${rows.size} sin cobrar · $n billetes en cola (el resto ya enviados o en cola). Se guardan unos pocos por tick; " +
                "los de jugadores conectados, al desconectarse (si se reinicia antes, vuelve a lanzar el comando).")
        } }
        return Command.SINGLE_SUCCESS
    }

    /** 2.3.0 · A harmless test row (tellraw only) and its ticket for an online player; works on Pruebas too. */
    private fun executeBuzonPrueba(source: ServerCommandSource, name: String): Int {
        val p = source.server.playerManager.getPlayer(name)
        if (p == null) { source.sendError(Text.literal("[Buzon] $name no está conectado aquí.")); return 0 }
        // 2.3.20 · checked BEFORE the test row is inserted: a Buzón that cannot store would leave a pending row in /ranked
        if (!com.gashi.cobbleranked.integration.buzon.BuzonPuente.operativo()) {
            source.sendError(Text.literal("[Buzon] El Buzón de CustomCoreSCC no está activo en este servidor (falta, está apagado o no arrancó)."))
            return 0
        }
        val reward = com.gashi.cobbleranked.core.model.reward.PendingReward(
            id = com.gashi.cobbleranked.feature.reward.BilletePremio.PREFIJO_PRUEBA + p.uuid.toString().take(8) + "_" + System.currentTimeMillis(),
            uuid = p.uuid,
            seasonName = "Prueba",
            rewardType = "prueba",
            commands = listOf("tellraw {player} {\"text\":\"[Ranked] Premio de prueba entregado\",\"color\":\"green\"}"),
        )
        ServiceLocator.modScope.launch {
            val ok = try { ServiceLocator.rewardRepository.addPendingReward(reward) } catch (e: Exception) { false }
            // the queue re-reads the stored row itself (with its retries): the ticket carries its created_at and commands
            val enCola = ok && com.gashi.cobbleranked.feature.reward.BilletePremio.encolarFila(reward.id, p.uuid)
            source.server.execute {
                source.sendFeedback({ Text.literal(if (enCola) "§a[Buzon] Billete de prueba ${reward.id} en cola para el Buzón de $name"
                    else "§c[Buzon] No se pudo crear el billete de prueba (fila=$ok)") }, true)
            }
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * 2.4.0 · Last matches of a player from the telemetry table (wt_<scope>_match): relative date, format,
     * result, ELO ±, turns, duration, reason, remaining HP and the bot score.
     * Server thread: online players and uuid inputs are resolved here, from the live player list.
     * IO (2.4.2): the whole request is admitted first (one at a time per server, MatchTelemetry.historySession);
     * inside that slot, names still missing are looked up in the user cache ON the server thread
     * (resolverSinConexion: the cache is only ever touched there), then the query runs on the telemetry history
     * reader (its own pool of size 1, never the game pool). Rows are formatted back on the server thread.
     */
    private fun executeHistorial(source: ServerCommandSource, playerIn: String, rivalIn: String?, n: Int): Int {
        val server = source.server
        fun online(input: String): Pair<UUID, String>? {
            server.playerManager.getPlayer(input)?.let { return it.uuid to it.name.string }
            runCatching { UUID.fromString(input) }.getOrNull()?.let { u ->
                return u to (server.playerManager.getPlayer(u)?.name?.string ?: input.take(8))
            }
            return null
        }
        val playerNow = online(playerIn)
        val rivalNow = rivalIn?.let { online(it) }
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val lines = mutableListOf<String>()
            var rows: List<com.gashi.cobbleranked.feature.telemetry.TelemetryStore.HistRow>? = null
            var me: UUID? = null
            try {
                val found = mutableListOf<String>()
                val r = com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.historySession { session ->
                    // Admitted: only now resolve what was not online (user cache, on the server thread only).
                    // 2.4.6 · The player first; the rival is looked up only when the query can go on.
                    val pl = playerNow?.let { Busqueda.Hallado(it) } ?: buscarSinConexion(source, playerIn)
                    val player = (pl as? Busqueda.Hallado)?.v
                    val rl = if (player == null || rivalIn == null) null else rivalNow?.let { Busqueda.Hallado(it) } ?: buscarSinConexion(source, rivalIn)
                    val rival = (rl as? Busqueda.Hallado)?.v
                    when {
                        pl is Busqueda.Agotado -> found += "§e[Historial] La búsqueda de $playerIn tardó demasiado (servidor ocupado). Prueba en unos segundos."
                        player == null -> found += "§c[Historial] Jugador no encontrado: $playerIn"
                        rl is Busqueda.Agotado -> found += "§e[Historial] La búsqueda de $rivalIn tardó demasiado (servidor ocupado). Prueba en unos segundos."
                        rivalIn != null && rival == null -> found += "§c[Historial] Rival no encontrado: $rivalIn"
                        rival != null && rival.first == player.first -> found += "§c[Historial] El rival no puede ser el mismo jugador."
                        else -> {
                            me = player.first
                            val list = session.query { c, scope ->
                                com.gashi.cobbleranked.feature.telemetry.TelemetryStore.history(c, scope, player.first.toString(), rival?.first?.toString(), n)
                            }
                            rows = list
                            found += "§6[Historial] ${player.second}${rival?.let { " contra ${it.second}" } ?: ""} — ${list.size} partida(s) (${session.scope}):"
                            if (list.isEmpty()) found += "§7  (sin partidas registradas desde la 2.4.0)"
                        }
                    }
                }
                when (r) {
                    is com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.Read.Ok -> lines += found
                    com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.Read.Busy ->
                        lines += "§e[Historial] Hay otra consulta de historial en curso en este servidor. Prueba en unos segundos."
                    com.gashi.cobbleranked.feature.telemetry.MatchTelemetry.Read.NotReady ->
                        lines += "§e[Historial] Las tablas de telemetría aún no están listas (arrancando, sin conexión o parada). Prueba en un minuto."
                }
            } catch (e: Exception) {
                lines += "§c[Historial] Error leyendo la base de datos: ${e.message}"
            }
            server.execute {
                // 2.4.4 · A stopping server runs execute() inline on this IO thread: no player list or profile
                // cache reads off the server thread; the reply is dropped.
                if (!server.isOnThread) return@execute
                fun nameOf(u: String): String = runCatching { UUID.fromString(u) }.getOrNull()?.let { id ->
                    server.playerManager.getPlayer(id)?.name?.string ?: server.userCache?.getByUuid(id)?.orElse(null)?.name
                } ?: u.take(8)
                val out = ArrayList(lines)
                val mine = me?.toString()
                val now = System.currentTimeMillis()
                rows?.forEach { r ->
                    val other = if (r.uuidA == mine) r.uuidB else r.uuidA
                    val myHp = if (r.uuidA == mine) r.aHp else r.bHp
                    val oHp = if (r.uuidA == mine) r.bHp else r.aHp
                    val delta = if (r.uuidA == mine) r.aDelta else r.bDelta
                    // 2.4.2 · The result the close decided (outcome), apart from the reason: a TIMEOUT can be a real
                    // draw (clock ran out tied) or an unattributable close. Rows from before 2.4.2 have no outcome:
                    // without a winner they stay ambiguous unless Showdown itself said DRAW.
                    val res = when {
                        r.winner == mine -> "§aganó a"
                        r.winner != null -> "§cperdió con"
                        r.outcome == "DRAW" || (r.outcome == null && r.endReason == "DRAW") -> "§7empató con"
                        r.outcome == null -> "§8empate o sin resultado con"
                        else -> "§8sin resultado con"
                    }
                    // 2.4.11 · Exact, never rounded up: seconds under a minute, whole minutes above.
                    val ago = elapsedText(now - r.endedAt)
                    val dur = r.startedAt?.let { elapsedText(r.endedAt - it) } ?: "?"
                    val elo = delta?.let { (if (it >= 0) "+" else "") + it } ?: if (r.type == "RANKED" && r.winner != null) "sin dato" else "—"
                    val v1 = if (r.voidedV1 == true) " §c[anulada v1]" else ""
                    out += "  §7hace $ago §f${r.format ?: "?"} $res §e${nameOf(other)} §7ELO $elo · ${r.turns ?: "?"} turnos · $dur · " +
                        "${r.endReason} · vida ${myHp ?: "?"}%/${oHp ?: "?"}% · bot ${r.score ?: "—"}$v1"
                }
                out.forEach { l -> source.sendFeedback({ Text.literal(l) }, false) }
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun executeWinTrade(source: ServerCommandSource, uuid: UUID?, playerName: String?): Int {
        val server = source.server
        val retainAt = ServiceLocator.config.battle.antiWinTrade.seasonRewardRetainAt
        fun nameOf(u: UUID): String =
            server.playerManager.getPlayer(u)?.name?.string
                ?: server.userCache?.getByUuid(u)?.orElse(null)?.name
                ?: u.toString().take(8)
        ServiceLocator.modScope.launch {
            val lines = mutableListOf<String>()
            try {
                val season = ServiceLocator.seasonManager?.currentSeason?.name ?: ServiceLocator.getCurrentSeasonName()
                if (uuid == null) {
                    val top = com.gashi.cobbleranked.feature.battle.WinTradeGuard.topFlagged(season, 15)
                    lines += "§6[WinTrade] $season — partidas anuladas por jugador (retención con $retainAt):"
                    if (top.isEmpty()) lines += "§7  (ninguna)"
                    top.forEach { (u, n) -> lines += "  ${if (retainAt in 1..n) "§c" else "§e"}${nameOf(u)} §7$n" }
                } else {
                    val rows = com.gashi.cobbleranked.feature.battle.WinTradeGuard.playerFlags(season, uuid, 15)
                    lines += "§6[WinTrade] $playerName — ${rows.size} anulada(s) recientes en $season:"
                    val now = System.currentTimeMillis()
                    rows.forEach { r ->
                        val other = UUID.fromString(if (r[0] == uuid.toString()) r[1] else r[0])
                        val won = r[2] == uuid.toString()
                        val ago = com.gashi.cobbleranked.feature.battle.WinTradeMessages.duration(now - r[4].toLong())
                        lines += "  §7hace $ago §f${if (won) "ganó a" else "perdió con"} §e${nameOf(other)} §7${r[3]} ${r[5]}"
                    }
                }
            } catch (e: Exception) {
                lines += "§c[WinTrade] Error leyendo la base de datos: ${e.message}"
            }
            server.execute { lines.forEach { l -> source.sendFeedback({ Text.literal(l) }, false) } }
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * 2.3.15 · pending_rewards is shared with Pruebas, and Buzón tickets point at its rows: deleting or re-queuing
     * real prizes is refused off the production payout servers (rank prizes cannot be rebuilt there anyway).
     */
    private fun soloEnServidorDePago(source: ServerCommandSource): Boolean {
        if (com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago()) return true
        source.sendError(Text.literal("§c[Rewards] Los premios de ranked son de producción: este comando solo funciona en Kanto o Kalos."))
        return false
    }

    /**
     * 2.3.24 · `rewards reset | resetAll | requeue` run one after another, in the order staff typed them, on their own
     * thread (never the server thread, never the shared IO pool): a reset followed by a requeue for the same player can
     * no longer run backwards (Codex cierre 21). The offline player lookup by name (it may ask Mojang) runs there too.
     * The payout-server check stays on the server thread, before anything is queued.
     */
    private val COLA_RECUPERACION = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    private val HILO_RECUPERACION = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        COLA_RECUPERACION) { r -> Thread(r, "cobbleranked-recuperacion").apply { isDaemon = true } }

    /**
     * 2.3.32 · Server stopping: no new recovery command is taken and the ones already accepted (a redistribute, a
     * reset…) get up to 60 s to finish before the database closes (Codex cierre 30). Called by ServiceLocator.shutdown.
     */
    /** 2.3.34 · SERVER_STOPPING, first thing: no recovery command starts from now on (Codex cierre 32). */
    fun cerrarAdmision() { synchronized(cerrojoCola) { parando = true } }

    fun pararRecuperacion() {
        // 2.3.33 · commands still waiting in the queue are refused (staff reruns them after the restart); only the one
        // already running gets the 60 s, and the log names it if it does not finish (Codex cierre 31).
        // 2.3.34 · the waiting ones are taken out of the queue and refused right now, each named in the log (Codex cierre 32)
        cerrarAdmision()
        val pendientes = ArrayList<Runnable>()
        COLA_RECUPERACION.drainTo(pendientes)
        pendientes.forEach { try { it.run() } catch (_: Throwable) {} }
        HILO_RECUPERACION.shutdown()
        try {
            if (!HILO_RECUPERACION.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS))
                CobbleRankedMod.logger.error("[AdminCommand] recovery command '${enCurso ?: "?"}' still running at shutdown: not finished, rerun it after the restart (idempotent)")
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    @Volatile private var parando = false
    private val cerrojoCola = Any()
    @Volatile private var enCurso: String? = null

    /** Queues [cuerpo] on [HILO_RECUPERACION]: refused (staff told) once the server started stopping. */
    private fun encolar(source: ServerCommandSource, nombre: String, cuerpo: () -> Unit) {
        val rechazo = {
            CobbleRankedMod.logger.warn("[AdminCommand] recovery command '$nombre' refused: server stopping (rerun it after the restart)")
            source.server.execute { source.sendError(Text.literal("§c[Rewards] El servidor se está apagando: «$nombre» no se ha ejecutado. Repítelo tras el reinicio.")) }
        }
        if (parando) { rechazo(); return }
        try {
            HILO_RECUPERACION.execute {
                // pending → running and the admission close are one step: none starts after SERVER_STOPPING began
                val empieza = synchronized(cerrojoCola) { if (parando) false else { enCurso = nombre; true } }
                if (!empieza) { rechazo(); return@execute }
                try { cuerpo() } finally { enCurso = null }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { rechazo() }
    }

    private fun enOrden(source: ServerCommandSource, verbo: String, input: String, accion: (UUID, String) -> Unit): Int {
        if (!soloEnServidorDePago(source)) return 0
        val online = source.server.playerManager.getPlayer(input)?.let { it.uuid to it.name.string }
        encolar(source, "rankedadmin rewards $verbo $input") {
            try {
                val r = online ?: resolverSinConexion(source, input)
                if (r == null) source.server.execute {
                    source.sendError(LangService.getText("admin_player_not_found", "{player_name}" to input))
                } else accion(r.first, r.second)
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[AdminCommand] rewards command for $input failed", t)
                source.server.execute { source.sendError(Text.literal("§c[Rewards] Error: ${t.message}")) }
            }
        }
        return Command.SINGLE_SUCCESS
    }

    /** Outcome of [buscarSinConexion]: found, no such name, or the server thread did not get to it in time. */
    private sealed class Busqueda {
        data class Hallado(val v: Pair<UUID, String>) : Busqueda()
        object NoExiste : Busqueda()
        object Agotado : Busqueda()
    }

    /** Off the server thread only: UUID text, else the profile cache by name (may ask Mojang for an unknown name). */
    private fun resolverSinConexion(source: ServerCommandSource, input: String): Pair<UUID, String>? =
        (buscarSinConexion(source, input) as? Busqueda.Hallado)?.v

    /**
     * 2.4.6 · As [resolverSinConexion], telling a timed-out lookup apart from an unknown name. On timeout the queued
     * server task is cancelled and also marked stale, so a late server thread never asks Mojang for a request
     * that already answered.
     */
    private fun buscarSinConexion(source: ServerCommandSource, input: String): Busqueda {
        try {
            val uuid = UUID.fromString(input)
            return Busqueda.Hallado(uuid to (source.server.userCache?.getByUuid(uuid)?.orElse(null)?.name ?: input))
        } catch (_: IllegalArgumentException) { }
        // 2.3.31 · UserCache.findByName may add the profile and save usercache.json from this thread, racing the save
        // a player join does on the server thread (Codex cierre 29): the lookup runs ON the server thread instead.
        // This thread waits for it (bounded); the server thread may ask Mojang for an unknown name (staff tool, rare).
        val vigente = java.util.concurrent.atomic.AtomicBoolean(true)
        var tarea: java.util.concurrent.CompletableFuture<com.mojang.authlib.GameProfile?>? = null
        val profile = try {
            // 2.3.34 · a stopped server runs submit() inline on THIS thread: the cache is touched only on the server thread
            tarea = source.server.submit(java.util.function.Supplier {
                if (!source.server.isOnThread || !vigente.get()) null else source.server.userCache?.findByName(input)?.orElse(null)
            })
            tarea.get(15, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            vigente.set(false); tarea?.cancel(false)
            CobbleRankedMod.logger.warn("[AdminCommand] name lookup for $input timed out (server thread busy)")
            return Busqueda.Agotado
        } catch (e: Exception) {
            vigente.set(false); tarea?.cancel(false)
            CobbleRankedMod.logger.warn("[AdminCommand] name lookup for $input failed: ${e.message}"); null
        } ?: return Busqueda.NoExiste
        return Busqueda.Hallado(profile.id to profile.name)
    }

    private fun respuestas(source: ServerCommandSource): Pair<(String) -> Unit, (String) -> Unit> =
        ({ m: String -> source.server.execute { source.sendFeedback({ Text.literal(m) }, true) } }) to
            ({ m: String -> source.server.execute { source.sendError(Text.literal(m)) } })

    /** Runs on [HILO_RECUPERACION] (see [enOrden]). */
    private fun executeRewardsResetAll(source: ServerCommandSource, uuid: UUID, playerName: String) {
        val (ok, err) = respuestas(source)
        runBlocking {
            try {
                val deletedPending = ServiceLocator.rewardRepository.deleteAllForPlayer(uuid)
                // 2.3.26 · two separate deletes (different repositories): if the second fails, say the first one already ran
                val deletedMilestones = try { ServiceLocator.missionRepository.resetClaimedMilestones(uuid) } catch (e: Exception) {
                    err("§c[Rewards] resetAll for $playerName PARTIAL: $deletedPending pending_rewards row(s) WERE deleted, " +
                        "but resetting claimed milestones failed: ${e.message}")
                    CobbleRankedMod.logger.error("[AdminCommand] /rewards resetAll for $playerName: pending=$deletedPending deleted, milestones failed", e)
                    return@runBlocking
                }
                ok("§a[Rewards] resetAll for §e$playerName§a complete:\n" +
                    "  §7pending_rewards deleted:    §f$deletedPending\n" +
                    "  §7claimed milestones deleted: §f$deletedMilestones")
                CobbleRankedMod.logger.info("[AdminCommand] /rewards resetAll for $playerName: pending=$deletedPending milestones=$deletedMilestones")
            } catch (e: Exception) {
                err("§cresetAll failed: ${e.message}")
                CobbleRankedMod.logger.error("[AdminCommand] /rewards resetAll failed for $playerName", e)
            }
        }
    }

    /** Runs on [HILO_RECUPERACION] (see [enOrden]). */
    private fun executeRewardsReset(source: ServerCommandSource, uuid: UUID, playerName: String) {
        val (ok, err) = respuestas(source)
        runBlocking {
            try {
                val deleted = ServiceLocator.rewardRepository.deleteAllForPlayer(uuid)
                ok("§a[Rewards] Deleted $deleted pending_rewards row(s) for §e$playerName")
                CobbleRankedMod.logger.info("[AdminCommand] /rewards reset for $playerName deleted $deleted rows")
            } catch (e: Exception) {
                err("§cFailed to reset rewards for $playerName: ${e.message}")
                CobbleRankedMod.logger.error("[AdminCommand] /rewards reset failed for $playerName", e)
            }
        }
    }

    /**
     * Runs on [HILO_RECUPERACION] (see [enOrden]). For every tier the player qualifies for, addRankReward (its own
     * eligibility checks). Counted by addRankReward's own result (a pending row rewritten with new commands counts);
     * tiers whose write failed are listed and the reply turns red.
     */
    private fun executeRewardsRequeue(source: ServerCommandSource, uuid: UUID, playerName: String) {
        val (ok, err) = respuestas(source)
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
        if (seasonName == null) {
            source.server.execute { source.sendError(LangService.getText("admin_no_active_season")) }
            return
        }
        val rewardManager = ServiceLocator.rewardManager
        if (rewardManager == null) { err("§cReward manager not initialised"); return }
        runBlocking {
            val tiers = ServiceLocator.config.elo.rankTiers.sortedBy { it.minElo }
            var queued = 0
            val fallidos = mutableListOf<String>()
            for (tierData in tiers) {
                try {
                    if (rewardManager.addRankReward(uuid, tierData.name, seasonName, confirmarSinCobrar = true)) queued++
                } catch (e: Exception) {
                    fallidos += tierData.name
                    CobbleRankedMod.logger.warn("[AdminCommand] Requeue for ${tierData.name} failed: ${e.message}")
                }
            }
            if (fallidos.isEmpty()) ok("§a[Rewards] Re-queued §e$queued§a tier reward(s) for §e$playerName§a (season $seasonName)")
            else err("§c[Rewards] Requeue for $playerName ${if (queued == 0) "FAILED" else "PARTIAL"}: " +
                "$queued written, failed or unconfirmed tiers: ${fallidos.joinToString(", ")} (season $seasonName)")
            CobbleRankedMod.logger.info("[AdminCommand] /rewards requeue for $playerName queued $queued rewards, failed=$fallidos")
        }
    }

    /**
     * `/rankedadmin rewards requeue <player>` — for every tier the player currently
     * qualifies for (by highest ELO across formats), call addRankReward. Combined with
     * `rewards reset` this gives a clean re-delivery of all configured tier rewards.
     */

    private fun addElo(source: ServerCommandSource, amount: Int, uuid: UUID, playerName: String, formatName: String): Int {
        val format = BattleFormat.fromName(formatName)
        if (format == null) {
            source.sendError(LangService.getText("admin_format_unknown", "{format_name}" to formatName))
            return 0
        }

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                source.sendError(LangService.getText("admin_no_active_season"))
                return 0
            }

        runBlocking {
            val stats = ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
                ?: com.gashi.cobbleranked.core.model.player.FormatStats(uuid, format, seasonName)

            val newElo = stats.elo + amount
            ServiceLocator.formatStatsRepository.save(stats.copy(elo = newElo))
            LeaderboardCache.invalidate(format)
        }

        source.sendFeedback({
            LangService.getText("admin_elo_add",
                "{elo_amount}" to amount.toString(),
                "{player_name}" to playerName,
                "{battle_format}" to format.name
            )
        }, true)

        return Command.SINGLE_SUCCESS
    }

    private fun removeElo(source: ServerCommandSource, amount: Int, uuid: UUID, playerName: String, formatName: String): Int {
        val format = BattleFormat.fromName(formatName)
        if (format == null) {
            source.sendError(LangService.getText("admin_format_unknown", "{format_name}" to formatName))
            return 0
        }

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                source.sendError(LangService.getText("admin_no_active_season"))
                return 0
            }

        runBlocking {
            val stats = ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
                ?: com.gashi.cobbleranked.core.model.player.FormatStats(uuid, format, seasonName)

            val newElo = (stats.elo - amount).coerceAtLeast(0)
            ServiceLocator.formatStatsRepository.save(stats.copy(elo = newElo))
            LeaderboardCache.invalidate(format)
        }

        source.sendFeedback({
            LangService.getText("admin_elo_remove",
                "{elo_amount}" to amount.toString(),
                "{player_name}" to playerName,
                "{battle_format}" to format.name
            )
        }, true)

        return Command.SINGLE_SUCCESS
    }

    // ==================== FLEE COMMAND ====================

    private fun setFlee(source: ServerCommandSource, uuid: UUID, playerName: String, amount: Int): Int {
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name
            ?: run {
                source.sendError(LangService.getText("admin_no_active_season"))
                return 0
            }

        runBlocking {
            BattleFormat.enabledFormats().filter { !it.isRandomBattle }.forEach { format ->
                val stats = ServiceLocator.formatStatsRepository.find(uuid, format, seasonName)
                if (stats != null) {
                    ServiceLocator.formatStatsRepository.save(stats.copy(fleeCount = amount))
                }
            }
        }

        source.sendFeedback({
            LangService.getText("admin_flee_set",
                "{player_name}" to playerName,
                "{flee_count}" to amount.toString()
            )
        }, true)

        return Command.SINGLE_SUCCESS
    }

    // ==================== SEASON COMMANDS ====================

    private fun seasonInfo(source: ServerCommandSource): Int {
        val seasonManager = ServiceLocator.seasonManager
        val season = seasonManager?.currentSeason
        if (season == null) {
            source.sendError(LangService.getText("admin_season_no_active"))
            return 0
        }

        source.sendFeedback({ LangService.getText("admin_season_info_header") }, false)
        source.sendFeedback({ LangService.getText("admin_season_info_name", "{season_name}" to season.name) }, false)
        source.sendFeedback({ LangService.getText("admin_season_info_start", "{season_start_date}" to season.startDate.toString()) }, false)
        source.sendFeedback({ LangService.getText("admin_season_info_end", "{season_end_date}" to season.endDate.toString()) }, false)
        source.sendFeedback({ LangService.getText("admin_season_info_remaining", "{season_remaining_time}" to "${seasonManager.getRemainingDays()} days") }, false)
        if (seasonManager.isPaused()) {
            source.sendFeedback({ LangService.getText("admin_season_paused") }, false)
        }

        return Command.SINGLE_SUCCESS
    }

    private fun rotateSeason(source: ServerCommandSource): Int {
        runBlocking {
            ServiceLocator.seasonManager?.checkSeasonRotation()
        }
        source.sendFeedback({ LangService.getText("admin_season_rotation_checked") }, true)
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin season redistribute <seasonName>` — re-runs the season reward
     * distribution loop for a (typically already-ended) season. wasDelivered dedupe
     * means players who already claimed don't get a duplicate row; players who never
     * received their reward get it queued in pending_rewards.
     */
    private fun executeSeasonRedistribute(source: ServerCommandSource, seasonName: String): Int {
        val sm = ServiceLocator.seasonManager
        if (sm == null) {
            source.sendError(Text.literal("§cSeason manager not initialised"))
            return 0
        }
        source.sendFeedback({
            Text.literal("§e[Rewards] Redistributing season rewards for §6$seasonName§e...")
        }, true)
        // 2.3.31 · same local queue as rewards reset/resetAll/requeue, in the order received and off the server
        // thread: a reset typed before it always runs first (Codex cierre 29)
        val (ok, err) = respuestas(source)
        encolar(source, "rankedadmin season redistribute $seasonName") {
            runBlocking {
                try {
                    val (success, fail) = sm.redistributeSeasonRewards(seasonName)
                    ok("§a[Rewards] Redistribute complete: §e$success§a queued, §c$fail§a failed (season $seasonName)")
                } catch (e: Exception) {
                    err("§cRedistribute failed: ${e.message}")
                    CobbleRankedMod.logger.error("[AdminCommand] /season redistribute failed for $seasonName", e)
                }
            }
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * `/rankedadmin season verify <seasonName>` — inspect how many season rewards are
     * eligible vs queued vs claimed for an arbitrary season. Useful for confirming
     * that distribution completed correctly before/after a rotation.
     * 2.3.31 · runs on the recovery queue after any reset/resetAll/requeue typed before it (Codex cierre 29).
     */
    private fun executeSeasonVerify(source: ServerCommandSource, seasonName: String): Int {
        val sm = ServiceLocator.seasonManager
        if (sm == null) {
            source.sendError(Text.literal("§cSeason manager not initialised"))
            return 0
        }
        val (_, err) = respuestas(source)
        val privado = { m: String -> source.server.execute { source.sendFeedback({ Text.literal(m) }, false) } }
        encolar(source, "rankedadmin season verify $seasonName") {
            runBlocking {
                try {
                    val (eligible, queued, claimed) = sm.countDeliveredSeasonRewards(seasonName)
                    val pendingNotYetClaimed = (eligible - claimed - queued).coerceAtLeast(0)
                    privado(
                        "§6[Season Verify] §f$seasonName\n" +
                            "  §eEligible:        §f$eligible\n" +
                            "  §aClaimed:         §f$claimed\n" +
                            "  §bQueued unclaimed:§f $queued\n" +
                            "  §cMissing rows:   §f$pendingNotYetClaimed"
                    )
                    if (pendingNotYetClaimed > 0) {
                        privado("§e→ Run §6/rankedadmin season redistribute $seasonName §eto queue missing rewards.")
                    }
                } catch (e: Exception) {
                    err("§cVerify failed: ${e.message}")
                    CobbleRankedMod.logger.error("[AdminCommand] /season verify failed for $seasonName", e)
                }
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun pauseSeason(source: ServerCommandSource): Int {
        val seasonManager = ServiceLocator.seasonManager
        if (seasonManager == null) {
            source.sendError(LangService.getText("admin_season_no_active"))
            return 0
        }
        if (seasonManager.pauseSeason()) {
            source.sendFeedback({ LangService.getText("admin_season_paused") }, true)
            return Command.SINGLE_SUCCESS
        }
        source.sendError(LangService.getText("admin_season_pause_failed"))
        return 0
    }

    private fun resumeSeason(source: ServerCommandSource): Int {
        val seasonManager = ServiceLocator.seasonManager
        if (seasonManager == null) {
            source.sendError(LangService.getText("admin_season_no_active"))
            return 0
        }
        if (seasonManager.resumeSeason()) {
            source.sendFeedback({ LangService.getText("admin_season_resumed") }, true)
            return Command.SINGLE_SUCCESS
        }
        source.sendError(LangService.getText("admin_season_resume_failed"))
        return 0
    }

    private fun clearQueue(source: ServerCommandSource): Int {
        ServiceLocator.queueManager.shutdown()
        source.sendFeedback({ LangService.getText("admin_queue_cleared") }, true)
        return Command.SINGLE_SUCCESS
    }

    // ==================== USAGE STATS COMMANDS ====================

    private fun exportUsageStats(source: ServerCommandSource, seasonName: String): Int {
        val exporter = ServiceLocator.usageStatsExporter
        if (exporter == null) {
            source.sendError(LangService.getText("admin_usage_exporter_not_init"))
            return 0
        }

        source.sendFeedback({ LangService.getText("admin_usage_exporting", "{season_name}" to seasonName) }, false)

        runBlocking {
            val result = exporter.exportAll(seasonName)
            if (result.success) {
                source.sendFeedback({
                    LangService.getText("admin_usage_export_success",
                        "{pages_count}" to result.pagesGenerated.toString(),
                        "{duration_ms}" to result.durationMs.toString()
                    )
                }, true)
                source.sendFeedback({
                    LangService.getText("admin_usage_export_output", "{output_path}" to result.outputPath)
                }, false)
            } else {
                source.sendError(LangService.getText("admin_usage_export_failed",
                    "{error_message}" to (result.errorMessage ?: "Unknown error")
                ))
            }
        }

        return Command.SINGLE_SUCCESS
    }

    private fun clearUsageStats(source: ServerCommandSource, seasonName: String): Int {
        val statsService = ServiceLocator.usageStatsService
        if (statsService == null) {
            source.sendError(LangService.getText("admin_usage_service_not_init"))
            return 0
        }

        runBlocking {
            statsService.clearSeason(seasonName)
        }

        source.sendFeedback({
            LangService.getText("admin_usage_cleared", "{season_name}" to seasonName)
        }, true)

        return Command.SINGLE_SUCCESS
    }

    private fun usageStatsInfo(source: ServerCommandSource): Int {
        val statsService = ServiceLocator.usageStatsService
        val exporter = ServiceLocator.usageStatsExporter
        if (statsService == null) {
            source.sendError(LangService.getText("admin_usage_service_not_init"))
            return 0
        }

        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: "Unknown"

        source.sendFeedback({ LangService.getText("admin_usage_info_header") }, false)
        source.sendFeedback({ LangService.getText("admin_usage_info_season", "{season_name}" to seasonName) }, false)

        runBlocking {
            val formats = BattleFormat.enabledFormats().map { it.name }
            for (format in formats) {
                val count = statsService.getBattleCount(seasonName, format, 1000)
                if (count > 0) {
                    source.sendFeedback({
                        LangService.getText("admin_usage_info_format",
                            "{battle_format}" to format,
                            "{battle_count}" to count.toString()
                        )
                    }, false)
                }
            }
        }

        if (exporter != null) {
            source.sendFeedback({ LangService.getText("admin_usage_info_output_dir", "{output_path}" to exporter.getOutputPath()) }, false)
        }

        source.sendFeedback({ LangService.getText("admin_usage_info_export_hint", "{season_name}" to seasonName) }, false)

        return Command.SINGLE_SUCCESS
    }

    // ==================== LEADERBOARD COMMANDS ====================

    private fun exportLeaderboard(source: ServerCommandSource, seasonName: String, limit: Int): Int {
        val exporter = ServiceLocator.usageStatsExporter
        if (exporter == null) {
            source.sendError(LangService.getText("admin_usage_exporter_not_init"))
            return 0
        }

        source.sendFeedback({
            LangService.getText("admin_leaderboard_exporting",
                "{season_name}" to seasonName,
                "{limit}" to limit.toString()
            )
        }, false)

        runBlocking {
            val result = exporter.exportLeaderboard(seasonName, limit)
            if (result.success) {
                source.sendFeedback({
                    LangService.getText("admin_leaderboard_export_success",
                        "{pages_count}" to result.pagesGenerated.toString(),
                        "{duration_ms}" to result.durationMs.toString()
                    )
                }, true)
                source.sendFeedback({
                    LangService.getText("admin_leaderboard_export_output", "{output_path}" to result.outputPath)
                }, false)
            } else {
                source.sendError(LangService.getText("admin_leaderboard_export_failed",
                    "{error_message}" to (result.errorMessage ?: "Unknown error")
                ))
            }
        }

        return Command.SINGLE_SUCCESS
    }

    // ==================== PLACEHOLDER COMMANDS ====================

    /**
     * Test a placeholder and show the resolved value.
     *
     * Supports both formats:
     * - Text Placeholder API format: %cobbleranked:singles_elo%
     * - Internal format: %cobbleranked_singles_elo%
     *
     * The test converts Text Placeholder API format (colon) to internal format (underscore)
     * to show what the placeholder would resolve to.
     */
    private fun placeholderTest(source: ServerCommandSource, input: String): Int {
        val player = source.player

        // Normalize the placeholder format
        // Text Placeholder API uses: %cobbleranked:singles_elo%
        // Internal PlaceholderService uses: %cobbleranked_singles_elo%
        val normalized = input
            .replace("%cobbleranked:", "%cobbleranked_")  // Convert API format to internal
            .let { if (!it.startsWith("%")) "%$it" else it }  // Ensure starts with %
            .let { if (!it.endsWith("%")) "$it%" else it }    // Ensure ends with %

        val resolved = PlaceholderService.resolve(normalized, player)

        source.sendFeedback({ Text.literal("§6§l[Placeholder Test]") }, false)
        source.sendFeedback({ Text.literal("§7Input: §f$input") }, false)
        source.sendFeedback({ Text.literal("§7Normalized: §f$normalized") }, false)
        source.sendFeedback({ Text.literal("§7Result: §a$resolved") }, false)

        // Show note about Text Placeholder API format
        if (input.contains(":")) {
            source.sendFeedback({ Text.literal("") }, false)
            source.sendFeedback({ Text.literal("§8Note: This is the Text Placeholder API format.") }, false)
            source.sendFeedback({ Text.literal("§8Use %cobbleranked:...% in plugins that support TPAPI.") }, false)
        }

        return Command.SINGLE_SUCCESS
    }

    private fun placeholderClear(source: ServerCommandSource): Int {
        PlaceholderService.clearCache()
        source.sendFeedback({ Text.literal("§aPlaceholder cache cleared.") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun placeholderList(source: ServerCommandSource): Int {
        val isApiAvailable = TextPlaceholderApiIntegration.isAvailable()

        val lines = listOf(
            "§6§l===== CobbleRanked Placeholders =====",
            "",
            "§7Text Placeholder API: ${if (isApiAvailable) "§a✓ Available" else "§c✗ Not installed"}",
            "",
            "§e§lPlayer Stats §7(requires player context):",
            "§f  %cobbleranked:singles_elo%",
            "§f  %cobbleranked:singles_rank%",
            "§f  %cobbleranked:singles_wins%",
            "§f  %cobbleranked:singles_losses%",
            "§f  %cobbleranked:singles_winrate%",
            "§f  %cobbleranked:singles_games%",
            "§f  %cobbleranked:singles_tier%",
            "§8  (Also: doubles_*, triples_*)",
            "",
            "§e§lTop Players §7(rank 1-10):",
            "§f  %cobbleranked:top_1_name%",
            "§f  %cobbleranked:top_1_elo%",
            "§f  %cobbleranked:top_singles_1_name%",
            "§f  %cobbleranked:top_doubles_1_elo%",
            "§8  (Fields: name, elo, wins, losses, games, winrate)",
            "",
            "§e§lSeason Info:",
            "§f  %cobbleranked:season_name%",
            "§f  %cobbleranked:season_status%",
            "§f  %cobbleranked:season_remaining%",
            "§f  %cobbleranked:season_remaining_short%",
            "§f  %cobbleranked:season_remaining_days%",
            "§f  %cobbleranked:season_end_date%",
            "",
            "§7Test: §f/rankedadmin placeholder test %cobbleranked:singles_elo%",
            "§8Cache duration: 60 seconds"
        )

        lines.forEach { line ->
            source.sendFeedback({ Text.literal(line) }, false)
        }

        return Command.SINGLE_SUCCESS
    }

    // ==================== MIGRATION COMMANDS ====================

    private fun executeMigrationSqlite(source: ServerCommandSource, v1DbPath: String, seasonName: String): Int {
        val v2DbPath = "config/cobbleranked/cobbleranked.db"

        source.sendFeedback({ Text.literal("§6Starting SQLite migration...") }, false)
        source.sendFeedback({ Text.literal("§7  v1 database: $v1DbPath") }, false)
        source.sendFeedback({ Text.literal("§7  v2 database: $v2DbPath") }, false)
        source.sendFeedback({ Text.literal("§7  Season name: $seasonName") }, false)

        try {
            val result = V1ToV2Migration.migrate(v1DbPath, v2DbPath, seasonName)
            displayMigrationResult(source, result)
        } catch (e: Exception) {
            source.sendError(Text.literal("§c✗ Migration failed: ${e.message}"))
            return 0
        }

        return Command.SINGLE_SUCCESS
    }

    private fun executeMigrationMysql(
        source: ServerCommandSource,
        v1Host: String,
        v1Database: String,
        v1Username: String,
        v1Password: String,
        seasonName: String
    ): Int {
        // Parse host:port
        val (host, port) = if (v1Host.contains(":")) {
            val parts = v1Host.split(":")
            parts[0] to (parts[1].toIntOrNull() ?: 3306)
        } else {
            v1Host to 3306
        }

        // Get v2 MySQL config from current config
        val config = ServiceLocator.config
        val v2Host = config.main.database.mysql.host
        val v2Port = config.main.database.mysql.port
        val v2Database = config.main.database.mysql.database
        val v2Username = config.main.database.mysql.username
        val v2Password = config.main.database.mysql.password

        source.sendFeedback({ Text.literal("§6Starting MySQL migration...") }, false)
        source.sendFeedback({ Text.literal("§7  v1: $host:$port/$v1Database") }, false)
        source.sendFeedback({ Text.literal("§7  v2: $v2Host:$v2Port/$v2Database") }, false)
        source.sendFeedback({ Text.literal("§7  Season name: $seasonName") }, false)

        try {
            val result = V1ToV2Migration.migrateMySQL(
                host, port, v1Database, v1Username, v1Password,
                v2Host, v2Port, v2Database, v2Username, v2Password,
                seasonName
            )
            displayMigrationResult(source, result)
        } catch (e: Exception) {
            source.sendError(Text.literal("§c✗ Migration failed: ${e.message}"))
            return 0
        }

        return Command.SINGLE_SUCCESS
    }

    private fun executeMigrationMongodb(
        source: ServerCommandSource,
        v1Uri: String,
        v1Database: String,
        seasonName: String
    ): Int {
        // Get v2 MongoDB config from current config
        val config = ServiceLocator.config
        val v2Uri = config.main.database.mongodb.connectionString
        val v2Database = config.main.database.mongodb.database

        source.sendFeedback({ Text.literal("§6Starting MongoDB migration...") }, false)
        source.sendFeedback({ Text.literal("§7  v1: $v1Uri / $v1Database") }, false)
        source.sendFeedback({ Text.literal("§7  v2: $v2Uri / $v2Database") }, false)
        source.sendFeedback({ Text.literal("§7  Season name: $seasonName") }, false)

        try {
            val result = V1ToV2Migration.migrateMongoDB(
                v1Uri, v1Database,
                v2Uri, v2Database,
                seasonName
            )
            displayMigrationResult(source, result)
        } catch (e: Exception) {
            source.sendError(Text.literal("§c✗ Migration failed: ${e.message}"))
            return 0
        }

        return Command.SINGLE_SUCCESS
    }

    private fun displayMigrationResult(source: ServerCommandSource, result: V1ToV2Migration.MigrationResult) {
        if (result.success) {
            source.sendFeedback({ Text.literal("§a✓ Migration completed successfully!") }, true)
            source.sendFeedback({ Text.literal("§a  Players migrated: ${result.playersMigrated}") }, false)
            source.sendFeedback({ Text.literal("§a  Format stats migrated: ${result.formatStatsMigrated}") }, false)
            source.sendFeedback({ Text.literal("§a  Seasons migrated: ${result.seasonsMigrated}") }, false)
        } else {
            source.sendFeedback({ Text.literal("§e⚠ Migration completed with errors:") }, true)
            source.sendFeedback({ Text.literal("§a  Players migrated: ${result.playersMigrated}") }, false)
            source.sendFeedback({ Text.literal("§a  Format stats migrated: ${result.formatStatsMigrated}") }, false)
            source.sendFeedback({ Text.literal("§e  Errors: ${result.errors.size}") }, false)
            result.errors.take(5).forEach { error ->
                source.sendFeedback({ Text.literal("§c    - $error") }, false)
            }
            if (result.errors.size > 5) {
                source.sendFeedback({ Text.literal("§7    ... and ${result.errors.size - 5} more errors") }, false)
            }
        }

        source.sendFeedback({ Text.literal("§7Restart server or run /rankedadmin reload to apply changes.") }, false)
    }

    private fun executeMigrationSeasonConfig(source: ServerCommandSource, v1ConfigPath: String): Int {
        val v2ConfigPath = "config/cobbleranked/season.yaml"

        source.sendFeedback({ Text.literal("§6Starting season config migration...") }, false)
        source.sendFeedback({ Text.literal("§7  v1 config: $v1ConfigPath") }, false)
        source.sendFeedback({ Text.literal("§7  v2 config: $v2ConfigPath") }, false)

        try {
            val result = V1ToV2Migration.migrateSeasonConfig(v1ConfigPath, v2ConfigPath)

            if (result.success) {
                source.sendFeedback({ Text.literal("§a✓ Season config migrated successfully!") }, true)
                source.sendFeedback({ Text.literal("§a  Season name: ${result.seasonName}") }, false)
                source.sendFeedback({ Text.literal("§a  Dates: 1980-01-01 ~ 2099-12-31") }, false)
                source.sendFeedback({ Text.literal("§7Run /rankedadmin reload to apply changes.") }, false)
            } else {
                source.sendError(Text.literal("§c✗ ${result.message}"))
                return 0
            }
        } catch (e: Exception) {
            source.sendError(Text.literal("§c✗ Season config migration failed: ${e.message}"))
            return 0
        }

        return Command.SINGLE_SUCCESS
    }

    // ==================== PLACEHOLDER STATUS COMMAND ====================

    private fun placeholderStatus(source: ServerCommandSource): Int {
        val isModLoaded = TextPlaceholderApiIntegration.isModLoaded()
        val isDetected = TextPlaceholderApiIntegration.isDetected()
        val isAvailable = TextPlaceholderApiIntegration.isAvailable()
        val lastError = TextPlaceholderApiIntegration.getLastError()

        source.sendFeedback({ Text.literal("§6§l===== TPAPI Status =====") }, false)
        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ Text.literal("§7Mod loaded (Fabric): ${if (isModLoaded) "§aYes" else "§cNo"}") }, false)
        source.sendFeedback({ Text.literal("§7Classes detected: ${if (isDetected) "§aYes" else "§cNo"}") }, false)
        source.sendFeedback({ Text.literal("§7Integration working: ${if (isAvailable) "§aYes" else "§cNo"}") }, false)
        if (lastError != null) {
            source.sendFeedback({ Text.literal("§7Last error: §c$lastError") }, false)
        }
        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ Text.literal("§8Check server logs for [TPAPI] messages for details") }, false)
        return Command.SINGLE_SUCCESS
    }

    // ==================== API COMMANDS ====================

    private fun executeApiSync(source: ServerCommandSource): Int {
        val service = ServiceLocator.apiSyncService
        if (service == null) {
            source.sendError(LangService.getText("admin_api_disabled"))
            return 0
        }

        source.sendFeedback({ LangService.getText("admin_api_sync_starting") }, false)

        ServiceLocator.modScope.launch {
            val result = service.performSync()
            ServiceLocator.server?.execute {
                if (result.success) {
                    source.sendFeedback({
                        LangService.getText("admin_api_sync_success", "{duration_ms}" to result.durationMs.toString())
                    }, true)
                    if (result.usageStatsSynced) {
                        source.sendFeedback({ Text.literal("§7  - Usage stats synced") }, false)
                    }
                    if (result.leaderboardSynced) {
                        source.sendFeedback({ Text.literal("§7  - Leaderboard synced") }, false)
                    }
                } else {
                    source.sendError(LangService.getText("admin_api_sync_failed",
                        "{error_message}" to result.errors.joinToString(", ")))
                }
            }
        }

        return Command.SINGLE_SUCCESS
    }

    private fun executeApiStatus(source: ServerCommandSource): Int {
        val config = ServiceLocator.config.api
        val service = ServiceLocator.apiSyncService

        source.sendFeedback({ Text.literal("§6§l=== Web API Status ===") }, false)
        source.sendFeedback({ Text.literal("§7Enabled: ${if (config.enabled) "§aYes" else "§cNo"}") }, false)

        if (!config.enabled) {
            source.sendFeedback({ Text.literal("§8(Enable in config/cobbleranked/api.yaml)") }, false)
            return Command.SINGLE_SUCCESS
        }

        val status = service?.getStatus()
        if (status != null) {
            source.sendFeedback({ Text.literal("§7Running: ${if (status.isRunning) "§aYes" else "§cNo"}") }, false)
            source.sendFeedback({ Text.literal("§7Battle Server: ${if (status.isBattleServer) "§aYes (this server syncs)" else "§cNo (lobby)"}") }, false)
            source.sendFeedback({ Text.literal("§7Last Sync: ${status.lastSyncTime ?: "Never"}") }, false)
            source.sendFeedback({ Text.literal("§7Next Sync: ${status.nextSyncTime ?: "N/A"}") }, false)
        }

        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ Text.literal("§7Endpoint: §f${config.endpoint.baseUrl}") }, false)
        source.sendFeedback({ Text.literal("§7Interval: §f${config.sync.intervalMinutes} minutes") }, false)

        val dataTypes = mutableListOf<String>()
        if (config.sync.dataTypes.usageStats) dataTypes.add("Usage Stats")
        if (config.sync.dataTypes.leaderboard) dataTypes.add("Leaderboard")
        source.sendFeedback({ Text.literal("§7Data Types: §f${dataTypes.joinToString(", ")}") }, false)

        return Command.SINGLE_SUCCESS
    }

    private fun executeApiTest(source: ServerCommandSource): Int {
        val config = ServiceLocator.config.api
        if (!config.enabled) {
            source.sendError(LangService.getText("admin_api_disabled"))
            return 0
        }

        source.sendFeedback({ Text.literal("§6Testing API configuration...") }, false)
        source.sendFeedback({ Text.literal("§7Endpoint: ${config.endpoint.baseUrl}") }, false)
        source.sendFeedback({ Text.literal("§7API Key: ${if (config.auth.apiKey.isNotBlank()) "***${config.auth.apiKey.takeLast(4)}" else "§c(not set)"}") }, false)

        if (config.auth.apiKey.isBlank()) {
            source.sendError(Text.literal("§cAPI key is not configured. Set it in api.yaml"))
            return 0
        }

        try {
            java.net.URI.create(config.endpoint.baseUrl)
            source.sendFeedback({ Text.literal("§aEndpoint URL is valid") }, false)
        } catch (e: Exception) {
            source.sendError(Text.literal("§cInvalid endpoint URL: ${e.message}"))
            return 0
        }

        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ Text.literal("§aConfiguration looks valid!") }, false)
        source.sendFeedback({ Text.literal("§7Run §f/rankedadmin api sync §7to perform a manual sync") }, false)

        return Command.SINGLE_SUCCESS
    }

    // ==================== FORCEEND COMMAND ====================

    private fun showActiveBattles(source: ServerCommandSource): Int {
        // Check LuckPerms permission for non-OP players
        val player = source.player
        if (player != null) {
            val permissionService = ServiceLocator.permissionService
            if (permissionService != null && !permissionService.hasPermission(player, com.gashi.cobbleranked.integration.permission.Permissions.Admin.FORCEEND)) {
                source.sendError(LangService.getText("admin_forceend_no_permission"))
                return 0
            }
        }

        val matches = ServiceLocator.battleStateManager.getAllMatches()

        if (matches.isEmpty()) {
            source.sendFeedback({ LangService.getText("admin_forceend_no_battles") }, true)
            return Command.SINGLE_SUCCESS
        }

        source.sendFeedback({ LangService.getText("admin_forceend_header") }, false)
        source.sendFeedback({ LangService.getText("admin_forceend_format_hint") }, false)
        source.sendFeedback({ Text.literal("") }, false)

        matches.forEach { match ->
            val players = match.players
            if (players.size >= 2) {
                val player1Name = getPlayerName(players[0].uuid)
                val player2Name = getPlayerName(players[1].uuid)
                val matchId = match.id.toString().take(8)

                val battleText = Text.literal("")
                    .append(Text.literal("§e$matchId §7- §f"))
                    .append(Text.literal("$player1Name §7vs §f"))
                    .append(Text.literal("$player2Name "))
                    .append(
                        Text.literal("§c[×]")
                            .styled { style ->
                                style.withClickEvent(
                                    ClickEvent(
                                        ClickEvent.Action.RUN_COMMAND,
                                        "/rankedadmin forceend ${match.id}"
                                    )
                                )
                            }
                            .styled { style ->
                                style.withHoverEvent(
                                    net.minecraft.text.HoverEvent(
                                        net.minecraft.text.HoverEvent.Action.SHOW_TEXT,
                                        LangService.getText("admin_forceend_hover")
                                    )
                                )
                            }
                    )

                source.sendFeedback({ battleText }, false)
            }
        }

        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ LangService.getText("admin_forceend_click_hint") }, false)

        return Command.SINGLE_SUCCESS
    }

    private fun forceEndMatch(source: ServerCommandSource, matchIdStr: String): Int {
        // Check LuckPerms permission for non-OP players
        val player = source.player
        if (player != null) {
            val permissionService = ServiceLocator.permissionService
            if (permissionService != null && !permissionService.hasPermission(player, com.gashi.cobbleranked.integration.permission.Permissions.Admin.FORCEEND)) {
                source.sendError(LangService.getText("admin_forceend_no_permission"))
                return 0
            }
        }

        val matchId = try {
            java.util.UUID.fromString(matchIdStr)
        } catch (e: Exception) {
            source.sendError(LangService.getText("admin_forceend_invalid_id", "{battle_id}" to matchIdStr))
            return 0
        }

        val match = ServiceLocator.battleStateManager.getMatch(matchId)
        if (match == null) {
            source.sendError(LangService.getText("admin_forceend_not_found", "{battle_id}" to matchIdStr))
            return 0
        }

        val player1Name = getPlayerName(match.players[0].uuid)
        val player2Name = match.players.getOrNull(1)?.let { getPlayerName(it.uuid) } ?: "Unknown"

        source.sendFeedback({
            LangService.getText("admin_forceend_ending",
                "{battle_id}" to matchIdStr,
                "{player1}" to player1Name,
                "{player2}" to player2Name
            )
        }, false)

        // FIX (audit): enrutar por BattleCoordinator.endMatch, el UNICO camino que libera TODOS los recursos en su
        // bloque finally (stateManager.unregister, arena, RestrictionService, timers, BattleCloneRegistry). Con listas
        // vacias + ADMIN_CANCEL, EndHandler.handle sale por handleDraw: sin ELO.
        // 2.4.4 · Decided HERE, on the server thread the command runs on (never a coroutine plus execute(), which a
        // stopping server runs inline on the caller): telemetry reads the battle in this same task, and the success
        // message is sent only when endMatch admitted this close (false = already closing, e.g. the server stop).
        try {
            val drawResult = com.gashi.cobbleranked.core.model.match.MatchResult(
                winnerUuids = emptyList(),
                loserUuids = emptyList(),
                reason = com.gashi.cobbleranked.core.model.match.EndReason.ADMIN_CANCEL
            )
            if (ServiceLocator.battleCoordinator.closeMatch(matchId, drawResult)) {
                source.sendFeedback({
                    LangService.getText("admin_forceend_success",
                        "{battle_id}" to matchIdStr,
                        "{player1}" to player1Name,
                        "{player2}" to player2Name
                    )
                }, true)
            } else {
                source.sendError(LangService.getText("admin_forceend_not_found", "{battle_id}" to matchIdStr))
            }
        } catch (e: Exception) {
            com.gashi.cobbleranked.CobbleRankedMod.logger.error("[ForceEnd] Failed to force-end match $matchIdStr: ${e.message}", e)
            source.sendError(LangService.getText("admin_forceend_failed", "{error_message}" to (e.message ?: "Unknown error")))
        }

        return Command.SINGLE_SUCCESS
    }

    private fun getPlayerName(uuid: UUID): String {
        val server = ServiceLocator.server
        val onlinePlayer = server?.playerManager?.getPlayer(uuid)
        if (onlinePlayer != null) {
            return onlinePlayer.name.string
        }

        // Try offline player cache
        val userCache = server?.userCache
        if (userCache != null) {
            try {
                val byNameField = userCache.javaClass.getDeclaredField("byName")
                byNameField.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                val byName = byNameField.get(userCache) as? Map<*, *> ?: return uuid.toString().take(8)

                // Reverse lookup: find key by value
                for ((name, profile) in byName) {
                    val profileId = profile?.javaClass?.getDeclaredField("id")?.let { field ->
                        field.isAccessible = true
                        field.get(profile) as? java.util.UUID
                    }
                    if (profileId == uuid) {
                        return name.toString()
                    }
                }
            } catch (_: Exception) { }
        }

        return uuid.toString().take(8)
    }
}

/** 2.4.11 · Staff history times: «45 s», «1 min», «2 h 5 min»; floored, never rounded up (negative = 0 s). */
internal fun elapsedText(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    if (s < 60) return "$s s"
    val totalMin = s / 60
    val h = totalMin / 60
    val m = totalMin % 60
    return when {
        h > 0 && m > 0 -> "$h h $m min"
        h > 0 -> "$h h"
        else -> "$m min"
    }
}
