package com.gashi.cobbleranked.presentation.command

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
                // season <info|rotate|pause|resume>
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

        player.teleport(
            player.serverWorld,
            arena.player1Pos.x, arena.player1Pos.y, arena.player1Pos.z,
            arena.player1Pos.yaw, arena.player1Pos.pitch
        )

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

            ServiceLocator.formatStatsRepository.save(stats.copy(elo = elo))
            LeaderboardCache.invalidate(format)

            if (oldTier != newTier) {
                CobbleRankedEvents.RANK_CHANGED.invoker().onRankChanged(uuid, oldTier, newTier)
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

        ServiceLocator.modScope.launch {
            try {
                // Close Cobblemon battle if in progress
                if (match.state is com.gashi.cobbleranked.core.model.match.MatchState.InProgress) {
                    val battleId = (match.state as com.gashi.cobbleranked.core.model.match.MatchState.InProgress).battleId
                    val battle = com.cobblemon.mod.common.battles.BattleRegistry.getBattle(battleId)
                    if (battle != null) {
                        com.cobblemon.mod.common.battles.BattleRegistry.closeBattle(battle)
                        com.gashi.cobbleranked.CobbleRankedMod.logger.info("[ForceEnd] Closed Cobblemon battle $battleId")
                    }
                }

                // Call EndHandler to clean up the match properly
                val endHandler = com.gashi.cobbleranked.feature.battle.handler.EndHandler(
                    ServiceLocator.playerStatsRepository,
                    ServiceLocator.formatStatsRepository
                )
                val drawResult = com.gashi.cobbleranked.core.model.match.MatchResult(
                    winnerUuids = emptyList(),
                    loserUuids = emptyList(),
                    reason = com.gashi.cobbleranked.core.model.match.EndReason.ADMIN_CANCEL
                )
                endHandler.handle(match, drawResult)

                source.server?.execute {
                    source.sendFeedback({
                        LangService.getText("admin_forceend_success",
                            "{battle_id}" to matchIdStr,
                            "{player1}" to player1Name,
                            "{player2}" to player2Name
                        )
                    }, true)
                }
            } catch (e: Exception) {
                com.gashi.cobbleranked.CobbleRankedMod.logger.error("[ForceEnd] Failed to force-end match $matchIdStr: ${e.message}", e)
                source.server?.execute {
                    source.sendError(LangService.getText("admin_forceend_failed", "{error_message}" to (e.message ?: "Unknown error")))
                }
            }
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
