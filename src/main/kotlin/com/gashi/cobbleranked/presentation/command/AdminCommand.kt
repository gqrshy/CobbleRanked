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
import com.gashi.cobbleranked.integration.permission.Permissions
import com.gashi.cobbleranked.integration.placeholder.PlaceholderService
import com.gashi.cobbleranked.integration.placeholder.TextPlaceholderApiIntegration
import com.gashi.cobbleranked.integration.license.ReleaseIdentityService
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

    private fun hasAdminPermission(source: ServerCommandSource, permission: String): Boolean {
        val player = source.player ?: return true
        return ServiceLocator.permissionService.hasPermission(player, permission)
    }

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
        ctx.source.server.playerManager.playerList.forEach { player ->
            if (player.name.string.startsWith(input, ignoreCase = true)) {
                builder.suggest(player.name.string)
                suggested.add(player.name.string.lowercase())
            }
        }
        // Reflect into userCache's private byName map: vanilla exposes no by-prefix lookup.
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
                .then(literal("reload")
                    .requires { hasAdminPermission(it, Permissions.Admin.CONFIG_RELOAD) }
                    .executes { reloadConfig(it.source) }
                )
                .then(literal("buildinfo")
                    .requires { hasAdminPermission(it, Permissions.Admin.CONFIG_VIEW) }
                    .executes { showBuildInfo(it.source) }
                )
                .then(literal("arena")
                    .then(literal("create")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_CREATE) }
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
                    .then(literal("setexit")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_EDIT) }
                        .then(argument("arena_name", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeSetExit(ctx.source, StringArgumentType.getString(ctx, "arena_name"))
                            }
                        )
                    )
                    .then(literal("teleport")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_TELEPORT) }
                        .then(argument("arena", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeTeleportArena(ctx.source, StringArgumentType.getString(ctx, "arena"))
                            }
                        )
                    )
                    .then(literal("status")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_LIST) }
                        .executes { executeArenaStatus(it.source) }
                    )
                    .then(literal("enable")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_EDIT) }
                        .then(argument("arena_name", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeArenaEnable(ctx.source, StringArgumentType.getString(ctx, "arena_name"))
                            }
                        )
                    )
                    .then(literal("disable")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_EDIT) }
                        .then(argument("arena_name", StringArgumentType.word())
                            .suggests(arenaSuggestions)
                            .executes { ctx ->
                                executeArenaDisable(ctx.source, StringArgumentType.getString(ctx, "arena_name"))
                            }
                        )
                    )
                    .then(literal("setcenter")
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_EDIT) }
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
                        .requires { hasAdminPermission(it, Permissions.Admin.ARENA_EDIT) }
                        .executes { executeArenaReset(it.source) }
                    )
                )
                .then(literal("setelo")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_SET_ELO) }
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
                .then(literal("addelo")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_SET_ELO) }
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
                .then(literal("removeelo")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_SET_ELO) }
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
                .then(literal("banranked")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_MANAGE) }
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx ->
                            val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                ?: return@executes 0
                            banRanked(ctx.source, uuid, name)
                        }
                    )
                )
                .then(literal("unbanranked")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_MANAGE) }
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx ->
                            val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                ?: return@executes 0
                            unbanRanked(ctx.source, uuid, name)
                        }
                    )
                )
                .then(literal("setflee")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_MANAGE) }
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
                .then(literal("clearpenalty")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLAYER_MANAGE) }
                    .then(argument("player", StringArgumentType.word())
                        .suggests(playerSuggestions)
                        .executes { ctx ->
                            val (uuid, name) = resolvePlayer(ctx.source, StringArgumentType.getString(ctx, "player"))
                                ?: return@executes 0
                            ServiceLocator.queueManager.clearFleePenalty(uuid)
                            ctx.source.sendFeedback({ LangService.getText("admin_flee_cleared", "{player_name}" to name) }, true)
                            1
                        }
                    )
                )
                .then(literal("season")
                    .then(literal("info")
                        .requires { hasAdminPermission(it, Permissions.Admin.SEASON_VIEW) }
                        .executes { seasonInfo(it.source) }
                    )
                    .then(literal("rotate")
                        .requires { hasAdminPermission(it, Permissions.Admin.SEASON_MANAGE) }
                        .executes { rotateSeason(it.source) }
                    )
                    .then(literal("pause")
                        .requires { hasAdminPermission(it, Permissions.Admin.SEASON_MANAGE) }
                        .executes { pauseSeason(it.source) }
                    )
                    .then(literal("resume")
                        .requires { hasAdminPermission(it, Permissions.Admin.SEASON_MANAGE) }
                        .executes { resumeSeason(it.source) }
                    )
                )
                .then(literal("queue")
                    .then(literal("clear")
                        .requires { hasAdminPermission(it, Permissions.Admin.QUEUE_CLEAR) }
                        .executes { clearQueue(it.source) }
                    )
                )
                .then(literal("usage")
                    .requires { hasAdminPermission(it, Permissions.Admin.USAGE_MANAGE) }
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
                .then(literal("leaderboard")
                    .requires { hasAdminPermission(it, Permissions.Admin.LEADERBOARD_EXPORT) }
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
                .then(literal("placeholder")
                    .requires { hasAdminPermission(it, Permissions.Admin.PLACEHOLDER_MANAGE) }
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
                .then(literal("migrate")
                    .requires { hasAdminPermission(it, Permissions.Admin.MIGRATION) }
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
                .then(literal("api")
                    .requires { hasAdminPermission(it, Permissions.Admin.API_MANAGE) }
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
                .then(literal("forceend")
                    .requires { hasAdminPermission(it, Permissions.Admin.FORCEEND) }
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

    private fun showBuildInfo(source: ServerCommandSource): Int {
        val identity = ReleaseIdentityService.current
        source.sendFeedback({ LangService.getText("admin_build_info_header") }, false)
        source.sendFeedback({
            LangService.getText("admin_build_info_customer", "{customer_id}" to identity.customerId)
        }, false)
        source.sendFeedback({
            LangService.getText("admin_build_info_build", "{build_id}" to identity.buildId)
        }, false)
        source.sendFeedback({
            LangService.getText("admin_build_info_issued", "{issued_at}" to identity.issuedAt.toString())
        }, false)
        source.sendFeedback({
            LangService.getText("admin_build_info_fingerprint", "{fingerprint}" to identity.fingerprint)
        }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun reloadConfig(source: ServerCommandSource): Int {
        com.gashi.cobbleranked.infrastructure.lang.LangService.reload()
        com.gashi.cobbleranked.infrastructure.config.PresetLoader.reloadAll()
        com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader.reloadAll()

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

        if (ServiceLocator.reloadRewardConfig()) {
            source.sendFeedback({ LangService.getText("admin_config_reward_reloaded") }, false)
        } else {
            source.sendError(LangService.getText("admin_config_reward_reload_failed"))
        }
        if (ServiceLocator.reloadMissionConfig()) {
            source.sendFeedback({ LangService.getText("admin_config_mission_reloaded") }, false)
        } else {
            source.sendError(LangService.getText("admin_config_mission_reload_failed"))
        }

        ServiceLocator.reloadEloConfig()

        if (ServiceLocator.reloadBattleConfig()) {
            ServiceLocator.modScope.launch {
                ServiceLocator.reloadRandbats()
                source.server.execute {
                    source.sendFeedback({ LangService.getText("admin_config_battle_reloaded") }, false)
                }
            }
        } else {
            source.sendError(LangService.getText("admin_config_battle_reload_failed"))
        }

        ServiceLocator.arenaManager.reloadFromDisk()

        source.sendFeedback({ LangService.getText("admin_config_reload_success") }, true)
        source.sendFeedback({ LangService.getText("admin_config_reload_note") }, false)
        return Command.SINGLE_SUCCESS
    }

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

    private fun executeSetExit(source: ServerCommandSource, arenaName: String): Int {
        val player = source.player
        if (player == null) {
            source.sendError(LangService.getText("admin_player_only_command"))
            return 0
        }

        val position = Position(
            player.x, player.y, player.z,
            player.yaw, player.pitch
        )
        val world = player.world.registryKey.value.toString()

        ServiceLocator.arenaManager.setArenaPosition(arenaName, "exit", position, world)

        source.sendFeedback({
            LangService.getText("admin_arena_position_set_at",
                "{arena_name}" to arenaName,
                "{arena_position}" to "exit",
                "{arena_x}" to position.x.toInt().toString(),
                "{arena_y}" to position.y.toInt().toString(),
                "{arena_z}" to position.z.toInt().toString()
            )
        }, true)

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

        source.sendFeedback({ LangService.getText("admin_arena_status_header") }, false)
        source.sendFeedback({ LangService.getText("admin_arena_status_summary",
            "{total}" to stats.total.toString(),
            "{available}" to stats.available.toString(),
            "{in_use}" to stats.inUse.toString(),
            "{disabled}" to stats.disabled.toString()) }, false)
        source.sendFeedback({ Text.literal("") }, false)

        arenas.sortedBy { it.name }.forEach { arena ->
            val inUse = ServiceLocator.arenaManager.isInUse(arena.name)
            val statusKey = when {
                !arena.enabled -> "admin_arena_status_disabled"
                inUse -> "admin_arena_status_in_use"
                else -> "admin_arena_status_available"
            }
            val status = LangService.getColored(statusKey)
            source.sendFeedback({
                LangService.getText("admin_arena_status_row",
                    "{status}" to status,
                    "{arena_name}" to arena.name,
                    "{x}" to arena.player1Pos.x.toInt().toString(),
                    "{y}" to arena.player1Pos.y.toInt().toString(),
                    "{z}" to arena.player1Pos.z.toInt().toString())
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

    private fun resolvePlayer(source: ServerCommandSource, input: String): Pair<UUID, String>? {
        val onlinePlayer = source.server.playerManager.getPlayer(input)
        if (onlinePlayer != null) {
            return onlinePlayer.uuid to onlinePlayer.name.string
        }

        try {
            val uuid = UUID.fromString(input)
            val name = source.server.userCache?.getByUuid(uuid)?.orElse(null)?.name ?: input
            return uuid to name
        } catch (_: IllegalArgumentException) { }

        val profile = source.server.userCache?.findByName(input)?.orElse(null)
        if (profile != null) {
            return profile.id to profile.name
        }

        source.sendError(LangService.getText("admin_player_not_found", "{player_name}" to input))
        return null
    }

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
                CobbleRankedEvents.RANK_CHANGED.invoker().onRankChanged(uuid, oldTier, newTier, format)
            }
        }

        source.sendFeedback({
            LangService.getText("admin_elo_set",
                "{player_name}" to playerName,
                "{battle_format}" to format.displayName,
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
                "{battle_format}" to format.displayName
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
                "{battle_format}" to format.displayName
            )
        }, true)

        return Command.SINGLE_SUCCESS
    }

    private fun banRanked(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        val permissionService = ServiceLocator.permissionService
        if (!permissionService.isAvailable) {
            source.sendError(LangService.getText("admin_ranked_ban_luckperms_required"))
            return 0
        }
        runBlocking { permissionService.denyPermission(uuid, Permissions.Player.USE) }
        source.sendFeedback({
            LangService.getText("admin_ranked_ban_success", "{player_name}" to playerName)
        }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun unbanRanked(source: ServerCommandSource, uuid: UUID, playerName: String): Int {
        val permissionService = ServiceLocator.permissionService
        if (!permissionService.isAvailable) {
            source.sendError(LangService.getText("admin_ranked_ban_luckperms_required"))
            return 0
        }
        runBlocking { permissionService.revokePermission(uuid, Permissions.Player.USE) }
        source.sendFeedback({
            LangService.getText("admin_ranked_unban_success", "{player_name}" to playerName)
        }, true)
        return Command.SINGLE_SUCCESS
    }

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

    private fun placeholderTest(source: ServerCommandSource, input: String): Int {
        val player = source.player

        val normalized = input
            .replace("%cobbleranked:", "%cobbleranked_")
            .let { if (!it.startsWith("%")) "%$it" else it }
            .let { if (!it.endsWith("%")) "$it%" else it }

        val resolved = PlaceholderService.resolve(normalized, player)

        source.sendFeedback({ LangService.getText("admin_placeholder_test_header") }, false)
        source.sendFeedback({ LangService.getText("admin_placeholder_test_input", "{input}" to input) }, false)
        source.sendFeedback({ LangService.getText("admin_placeholder_test_normalized", "{normalized}" to normalized) }, false)
        source.sendFeedback({ LangService.getText("admin_placeholder_test_result", "{resolved}" to resolved) }, false)

        if (input.contains(":")) {
            source.sendFeedback({ Text.literal("") }, false)
            source.sendFeedback({ LangService.getText("admin_placeholder_test_note") }, false)
            source.sendFeedback({ LangService.getText("admin_placeholder_test_use") }, false)
        }

        return Command.SINGLE_SUCCESS
    }

    private fun placeholderClear(source: ServerCommandSource): Int {
        PlaceholderService.clearCache()
        source.sendFeedback({ LangService.getText("admin_placeholder_cache_cleared") }, true)
        return Command.SINGLE_SUCCESS
    }

    private fun placeholderList(source: ServerCommandSource): Int {
        val isApiAvailable = TextPlaceholderApiIntegration.isAvailable()

        val lines = listOf(
            LangService.getColored("admin_placeholder_list_header"),
            "",
            LangService.getColored("admin_placeholder_list_tpapi", "{status}" to (if (isApiAvailable) LangService.getColored("common_available") else LangService.getColored("common_not_installed"))),
            "",
            LangService.getColored("admin_placeholder_list_player_stats"),
            "§f  %cobbleranked:singles_elo%",
            "§f  %cobbleranked:singles_rank%",
            "§f  %cobbleranked:singles_wins%",
            "§f  %cobbleranked:singles_losses%",
            "§f  %cobbleranked:singles_winrate%",
            "§f  %cobbleranked:singles_games%",
            "§f  %cobbleranked:singles_tier%",
            LangService.getColored("admin_placeholder_list_also_formats", "{formats}" to "doubles_*, triples_*"),
            "",
            LangService.getColored("admin_placeholder_list_top_players"),
            "§f  %cobbleranked:top_1_name%",
            "§f  %cobbleranked:top_1_elo%",
            "§f  %cobbleranked:top_singles_1_name%",
            "§f  %cobbleranked:top_doubles_1_elo%",
            LangService.getColored("admin_placeholder_list_fields", "{fields}" to "name, elo, wins, losses, games, winrate"),
            "",
            LangService.getColored("admin_placeholder_list_season_info"),
            "§f  %cobbleranked:season_name%",
            "§f  %cobbleranked:season_status%",
            "§f  %cobbleranked:season_remaining%",
            "§f  %cobbleranked:season_remaining_short%",
            "§f  %cobbleranked:season_remaining_days%",
            "§f  %cobbleranked:season_end_date%",
            "",
            LangService.getColored("admin_placeholder_list_test_cmd"),
            LangService.getColored("admin_placeholder_list_cache", "{seconds}" to "60")
        )

        lines.forEach { line ->
            source.sendFeedback({ LangService.parseText(line) }, false)
        }

        return Command.SINGLE_SUCCESS
    }

    private fun executeMigrationSqlite(source: ServerCommandSource, v1DbPath: String, seasonName: String): Int {
        val v2DbPath = "config/cobbleranked/cobbleranked.db"

        source.sendFeedback({ LangService.getText("admin_migration_start", "{db_type}" to "SQLite") }, false)
        source.sendFeedback({ LangService.getText("admin_migration_v1_db", "{path}" to v1DbPath) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_v2_db", "{path}" to v2DbPath) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_season_name", "{season_name}" to seasonName) }, false)

        try {
            val result = V1ToV2Migration.migrate(v1DbPath, v2DbPath, seasonName)
            displayMigrationResult(source, result)
        } catch (e: Exception) {
            source.sendError(LangService.getText("admin_migration_failed", "{error}" to (e.message ?: "")))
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
        val (host, port) = if (v1Host.contains(":")) {
            val parts = v1Host.split(":")
            parts[0] to (parts[1].toIntOrNull() ?: 3306)
        } else {
            v1Host to 3306
        }

        val config = ServiceLocator.config
        val v2Host = config.main.database.mysql.host
        val v2Port = config.main.database.mysql.port
        val v2Database = config.main.database.mysql.database
        val v2Username = config.main.database.mysql.username
        val v2Password = config.main.database.mysql.password

        source.sendFeedback({ LangService.getText("admin_migration_start", "{db_type}" to "MySQL") }, false)
        source.sendFeedback({ LangService.getText("admin_migration_v1_mysql", "{host}" to host, "{port}" to port.toString(), "{database}" to v1Database) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_v2_mysql", "{host}" to v2Host, "{port}" to v2Port.toString(), "{database}" to v2Database) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_season_name", "{season_name}" to seasonName) }, false)

        try {
            val result = V1ToV2Migration.migrateMySQL(
                host, port, v1Database, v1Username, v1Password,
                v2Host, v2Port, v2Database, v2Username, v2Password,
                seasonName
            )
            displayMigrationResult(source, result)
        } catch (e: Exception) {
            source.sendError(LangService.getText("admin_migration_failed", "{error}" to (e.message ?: "")))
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
        val config = ServiceLocator.config
        val v2Uri = config.main.database.mongodb.connectionString
        val v2Database = config.main.database.mongodb.database

        source.sendFeedback({ LangService.getText("admin_migration_start", "{db_type}" to "MongoDB") }, false)
        source.sendFeedback({ LangService.getText("admin_migration_v1_mongo", "{uri}" to v1Uri, "{database}" to v1Database) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_v2_mongo", "{uri}" to v2Uri, "{database}" to v2Database) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_season_name", "{season_name}" to seasonName) }, false)

        try {
            val result = V1ToV2Migration.migrateMongoDB(
                v1Uri, v1Database,
                v2Uri, v2Database,
                seasonName
            )
            displayMigrationResult(source, result)
        } catch (e: Exception) {
            source.sendError(LangService.getText("admin_migration_failed", "{error}" to (e.message ?: "")))
            return 0
        }

        return Command.SINGLE_SUCCESS
    }

    private fun displayMigrationResult(source: ServerCommandSource, result: V1ToV2Migration.MigrationResult) {
        if (result.success) {
            source.sendFeedback({ LangService.getText("admin_migration_success") }, true)
            source.sendFeedback({ LangService.getText("admin_migration_players", "{count}" to result.playersMigrated.toString()) }, false)
            source.sendFeedback({ LangService.getText("admin_migration_format_stats", "{count}" to result.formatStatsMigrated.toString()) }, false)
            source.sendFeedback({ LangService.getText("admin_migration_seasons", "{count}" to result.seasonsMigrated.toString()) }, false)
        } else {
            source.sendFeedback({ LangService.getText("admin_migration_errors_header") }, true)
            source.sendFeedback({ LangService.getText("admin_migration_players", "{count}" to result.playersMigrated.toString()) }, false)
            source.sendFeedback({ LangService.getText("admin_migration_format_stats", "{count}" to result.formatStatsMigrated.toString()) }, false)
            source.sendFeedback({ LangService.getText("admin_migration_errors_count", "{count}" to result.errors.size.toString()) }, false)
            result.errors.take(5).forEach { error ->
                source.sendFeedback({ LangService.getText("admin_migration_error_item", "{error}" to error) }, false)
            }
            if (result.errors.size > 5) {
                source.sendFeedback({ LangService.getText("admin_migration_more_errors", "{count}" to (result.errors.size - 5).toString()) }, false)
            }
        }

        source.sendFeedback({ LangService.getText("admin_migration_restart") }, false)
    }

    private fun executeMigrationSeasonConfig(source: ServerCommandSource, v1ConfigPath: String): Int {
        val v2ConfigPath = "config/cobbleranked/season.yaml"

        source.sendFeedback({ LangService.getText("admin_migration_season_start") }, false)
        source.sendFeedback({ LangService.getText("admin_migration_season_v1", "{path}" to v1ConfigPath) }, false)
        source.sendFeedback({ LangService.getText("admin_migration_season_v2", "{path}" to v2ConfigPath) }, false)

        try {
            val result = V1ToV2Migration.migrateSeasonConfig(v1ConfigPath, v2ConfigPath)

            if (result.success) {
                source.sendFeedback({ LangService.getText("admin_migration_season_success") }, true)
                source.sendFeedback({ LangService.getText("admin_migration_season_name_done", "{name}" to (result.seasonName ?: "")) }, false)
                source.sendFeedback({ LangService.getText("admin_migration_season_dates") }, false)
                source.sendFeedback({ LangService.getText("admin_migration_season_reload") }, false)
            } else {
                source.sendError(LangService.getText("admin_migration_season_failed_msg", "{message}" to (result.message ?: "")))
                return 0
            }
        } catch (e: Exception) {
            source.sendError(LangService.getText("admin_migration_season_failed", "{error}" to (e.message ?: "")))
            return 0
        }

        return Command.SINGLE_SUCCESS
    }

    private fun placeholderStatus(source: ServerCommandSource): Int {
        val isModLoaded = TextPlaceholderApiIntegration.isModLoaded()
        val isDetected = TextPlaceholderApiIntegration.isDetected()
        val isAvailable = TextPlaceholderApiIntegration.isAvailable()
        val lastError = TextPlaceholderApiIntegration.getLastError()

        val yesNo = { b: Boolean -> LangService.getColored(if (b) "common_yes" else "common_no") }
        source.sendFeedback({ LangService.getText("admin_tpapi_status_header") }, false)
        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ LangService.getText("admin_tpapi_mod_loaded", "{status}" to yesNo(isModLoaded)) }, false)
        source.sendFeedback({ LangService.getText("admin_tpapi_classes_detected", "{status}" to yesNo(isDetected)) }, false)
        source.sendFeedback({ LangService.getText("admin_tpapi_integration_working", "{status}" to yesNo(isAvailable)) }, false)
        if (lastError != null) {
            source.sendFeedback({ LangService.getText("admin_tpapi_last_error", "{error}" to lastError) }, false)
        }
        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ LangService.getText("admin_tpapi_check_logs") }, false)
        return Command.SINGLE_SUCCESS
    }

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
                        source.sendFeedback({ LangService.getText("admin_api_sync_usage") }, false)
                    }
                    if (result.leaderboardSynced) {
                        source.sendFeedback({ LangService.getText("admin_api_sync_leaderboard") }, false)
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
        val yesNo = { b: Boolean -> LangService.getColored(if (b) "common_yes" else "common_no") }

        source.sendFeedback({ LangService.getText("admin_api_status_header") }, false)
        source.sendFeedback({ LangService.getText("admin_api_status_enabled", "{status}" to yesNo(config.enabled)) }, false)

        if (!config.enabled) {
            source.sendFeedback({ LangService.getText("admin_api_status_enable_hint") }, false)
            return Command.SINGLE_SUCCESS
        }

        val status = service?.getStatus()
        if (status != null) {
            source.sendFeedback({ LangService.getText("admin_api_status_running", "{status}" to yesNo(status.isRunning)) }, false)
            val battleServer = if (status.isBattleServer) LangService.getColored("admin_api_battle_server_yes") else LangService.getColored("admin_api_battle_server_no")
            source.sendFeedback({ LangService.getText("admin_api_status_battle_server", "{status}" to battleServer) }, false)
            source.sendFeedback({ LangService.getText("admin_api_status_last_sync", "{time}" to (status.lastSyncTime?.toString() ?: LangService.getColored("common_never"))) }, false)
            source.sendFeedback({ LangService.getText("admin_api_status_next_sync", "{time}" to (status.nextSyncTime?.toString() ?: LangService.getColored("common_na"))) }, false)
        }

        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ LangService.getText("admin_api_status_endpoint", "{url}" to config.endpoint.baseUrl) }, false)
        source.sendFeedback({ LangService.getText("admin_api_status_interval", "{minutes}" to config.sync.intervalMinutes.toString()) }, false)

        val dataTypes = mutableListOf<String>()
        if (config.sync.dataTypes.usageStats) dataTypes.add(LangService.get("admin_api_data_type_usage_stats"))
        if (config.sync.dataTypes.leaderboard) dataTypes.add(LangService.get("admin_api_data_type_leaderboard"))
        source.sendFeedback({ LangService.getText("admin_api_status_data_types", "{types}" to dataTypes.joinToString(", ")) }, false)

        return Command.SINGLE_SUCCESS
    }

    private fun executeApiTest(source: ServerCommandSource): Int {
        val config = ServiceLocator.config.api
        if (!config.enabled) {
            source.sendError(LangService.getText("admin_api_disabled"))
            return 0
        }

        source.sendFeedback({ LangService.getText("admin_api_test_start") }, false)
        source.sendFeedback({ LangService.getText("admin_api_test_endpoint", "{url}" to config.endpoint.baseUrl) }, false)
        val keyDisplay = if (config.auth.apiKey.isNotBlank()) "***${config.auth.apiKey.takeLast(4)}" else LangService.getColored("common_not_set")
        source.sendFeedback({ LangService.getText("admin_api_test_api_key", "{key}" to keyDisplay) }, false)

        if (config.auth.apiKey.isBlank()) {
            source.sendError(LangService.getText("admin_api_test_key_error"))
            return 0
        }

        try {
            java.net.URI.create(config.endpoint.baseUrl)
            source.sendFeedback({ LangService.getText("admin_api_test_endpoint_valid") }, false)
        } catch (e: Exception) {
            source.sendError(LangService.getText("admin_api_test_endpoint_invalid", "{error}" to (e.message ?: "")))
            return 0
        }

        source.sendFeedback({ Text.literal("") }, false)
        source.sendFeedback({ LangService.getText("admin_api_test_valid") }, false)
        source.sendFeedback({ LangService.getText("admin_api_test_sync_hint") }, false)

        return Command.SINGLE_SUCCESS
    }

    private fun showActiveBattles(source: ServerCommandSource): Int {
        val player = source.player
        if (player != null) {
            val permissionService = ServiceLocator.permissionService
            if (!permissionService.hasPermission(player, com.gashi.cobbleranked.integration.permission.Permissions.Admin.FORCEEND)) {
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
        val player = source.player
        if (player != null) {
            val permissionService = ServiceLocator.permissionService
            if (!permissionService.hasPermission(player, com.gashi.cobbleranked.integration.permission.Permissions.Admin.FORCEEND)) {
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
                // EndHandler only cleans up our match state; close the underlying Cobblemon battle explicitly.
                if (match.state is com.gashi.cobbleranked.core.model.match.MatchState.InProgress) {
                    val battleId = (match.state as com.gashi.cobbleranked.core.model.match.MatchState.InProgress).battleId
                    val battle = com.cobblemon.mod.common.battles.BattleRegistry.getBattle(battleId)
                    if (battle != null) {
                        com.cobblemon.mod.common.battles.BattleRegistry.closeBattle(battle)
                        com.gashi.cobbleranked.CobbleRankedMod.logger.info("[ForceEnd] Closed Cobblemon battle $battleId")
                    }
                }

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

        // Vanilla userCache exposes lookup by name but not by UUID; reflect into the private byName map.
        val userCache = server?.userCache
        if (userCache != null) {
            try {
                val byNameField = userCache.javaClass.getDeclaredField("byName")
                byNameField.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                val byName = byNameField.get(userCache) as? Map<*, *> ?: return uuid.toString().take(8)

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
