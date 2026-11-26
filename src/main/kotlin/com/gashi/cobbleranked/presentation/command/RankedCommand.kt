package com.gashi.cobbleranked.presentation.command

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.permission.Permissions
import com.gashi.cobbleranked.presentation.gui.screen.RankedGui
import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.suggestion.SuggestionProvider
import kotlinx.coroutines.launch
import net.minecraft.server.command.CommandManager.argument
import net.minecraft.server.command.CommandManager.literal
import net.minecraft.server.command.ServerCommandSource
import net.minecraft.text.Text
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object RankedCommand {

    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

    /**
     * `/ranked menu ...` (main-menu tile and screen buttons) runs the same check as plain /ranked: a client without
     * FancyMenu, or with an older screen set, gets the chest menu instead of an openguiscreen it cannot show.
     */
    internal fun menuOCofre(player: net.minecraft.server.network.ServerPlayerEntity, args: List<String>) {
        if (!com.gashi.cobbleranked.presentation.fancymenu.Fm.tieneFancyMenu(player)) {
            // 2.2.0 · a client with only the PokéNav v3 shop screens still gets that shop (RankedExtra.soloV3)
            if (com.gashi.cobbleranked.presentation.fancymenu.RankedExtra.soloV3(player, args)) return
            if (ServiceLocator.permissionService.hasPermission(player, Permissions.Player.USE)) RankedGui(player).open()
            else player.sendMessage(LangService.getText("command_no_permission"))
            return
        }
        com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.comando(player, args)
    }

    fun register(dispatcher: CommandDispatcher<ServerCommandSource>) {
        dispatcher.register(
            literal("ranked")
                .executes { ctx ->
                    val player = ctx.source.playerOrThrow
                    // 2.3.4 · an active match step (closed with Esc or by another window) comes back first
                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.reabrirPaso(player)) return@executes Command.SINGLE_SUCCESS

                    // Check permission
                    if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.USE)) {
                        player.sendMessage(LangService.getText("command_no_permission"))
                        return@executes Command.SINGLE_SUCCESS
                    }

                    // 2.4.46 · PokéNav v3 T6: a capable mod draws the Jugar screen itself (RankedX3)
                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedX3.abreRuta(player, emptyList())) return@executes Command.SINGLE_SUCCESS

                    // 2.1.1: players who use our FancyMenu screens (and have FancyMenu) get the screen hub
                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedExtra.usaPantallas(player)) {
                        com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.comando(player, emptyList())
                        return@executes Command.SINGLE_SUCCESS
                    }
                    RankedGui(player).open()
                    Command.SINGLE_SUCCESS
                }
                // FancyMenu screens of the network menu (RankedMenu); plain /ranked keeps the chest menu.
                .then(
                    literal("menu")
                        .executes { ctx ->
                            val player = ctx.source.playerOrThrow
                            // 2.3.4 · same as plain /ranked: the active match step first, chest or FancyMenu alike
                            if (com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.reabrirPaso(player)) return@executes Command.SINGLE_SUCCESS
                            if (com.gashi.cobbleranked.presentation.fancymenu.RankedX3.abreRuta(player, emptyList())) return@executes Command.SINGLE_SUCCESS
                            menuOCofre(player, emptyList())
                            Command.SINGLE_SUCCESS
                        }
                        .then(
                            argument("args", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val player = ctx.source.playerOrThrow
                                    val tokens = StringArgumentType.getString(ctx, "args").trim().split(' ').filter { it.isNotEmpty() }
                                    // 2.4.46 · x3-marked orders of the mod's screens never run as the same words without the mark
                                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedX3.marcado(player, tokens)) return@executes Command.SINGLE_SUCCESS
                                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedX3.abreRuta(player, tokens)) return@executes Command.SINGLE_SUCCESS
                                    menuOCofre(player, tokens.take(6))
                                    Command.SINGLE_SUCCESS
                                }
                        )
                )
                .then(
                    literal("history")
                        .executes { ctx ->
                            val player = ctx.source.playerOrThrow
                            if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.HISTORY_VIEW)) {
                                player.sendMessage(LangService.getText("command_no_permission"))
                                return@executes Command.SINGLE_SUCCESS
                            }
                            showHistory(ctx.source, player.uuidAsString, player.name.string)
                            Command.SINGLE_SUCCESS
                        }
                        .then(
                            argument("player", StringArgumentType.word())
                                .suggests(SuggestionProvider { ctx, builder ->
                                    ctx.source.server.playerManager.playerList.forEach { player ->
                                        if (player.name.string.startsWith(builder.remainingLowerCase, ignoreCase = true)) {
                                            builder.suggest(player.name.string)
                                        }
                                    }
                                    builder.buildFuture()
                                })
                                .executes { ctx ->
                                    val player = ctx.source.playerOrThrow
                                    if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.HISTORY_VIEW_OTHERS)) {
                                        player.sendMessage(LangService.getText("command_no_permission"))
                                        return@executes Command.SINGLE_SUCCESS
                                    }
                                    val targetName = StringArgumentType.getString(ctx, "player")
                                    val targetPlayer = ctx.source.server.playerManager.getPlayer(targetName)
                                    if (targetPlayer == null) {
                                        player.sendMessage(LangService.getText("history_player_not_found", "{player}" to targetName))
                                        return@executes Command.SINGLE_SUCCESS
                                    }
                                    showHistory(ctx.source, targetPlayer.uuidAsString, targetPlayer.name.string)
                                    Command.SINGLE_SUCCESS
                                }
                        )
                )
        )
    }

    /** /ranked history for a player without FancyMenu who asked for it from the mod-drawn screens. */
    internal fun historialEnChat(p: net.minecraft.server.network.ServerPlayerEntity) {
        if (!ServiceLocator.permissionService.hasPermission(p, Permissions.Player.HISTORY_VIEW)) {
            p.sendMessage(LangService.getText("command_no_permission"))
            return
        }
        showHistory(p.commandSource, p.uuidAsString, p.name.string)
    }

    private fun showHistory(source: ServerCommandSource, playerUuid: String, playerName: String) {
        ServiceLocator.modScope.launch {
            val repo = ServiceLocator.usageStatsRepository ?: run {
                source.playerOrThrow.sendMessage(LangService.getText("history_unavailable"))
                return@launch
            }

            val records = repo.findRecentMatchesByPlayer(playerUuid, limit = 10)
            if (records.isEmpty()) {
                source.playerOrThrow.sendMessage(LangService.getText("history_no_matches", "{player}" to playerName))
                return@launch
            }

            val player = source.playerOrThrow

            // Header
            player.sendMessage(LangService.getText("history_header", "{player}" to playerName))

            for (record in records) {
                val resultIcon = if (record.isWinner) "§a✔" else "§c✖"
                val date = Instant.ofEpochMilli(record.timestamp)
                    .atZone(ZoneId.systemDefault())
                    .format(dateFormatter)
                val speciesList = record.pokemon.take(3).joinToString(", ") { it.species }
                val more = if (record.pokemon.size > 3) ", ..." else ""

                val line = Text.literal(" $resultIcon §7$date §8| §f${record.format} §8| §7$speciesList$more")
                player.sendMessage(line, false)
            }

            // Footer with match history URL if configured
            val matchHistoryUrl = ServiceLocator.config.api.sync.matchHistoryUrl
            if (!matchHistoryUrl.isNullOrBlank()) {
                val url = matchHistoryUrl.replace("{uuid}", playerUuid)
                player.sendMessage(LangService.getText("history_url", "{url}" to url))
            }

            val totalMatches = repo.countMatchesByPlayer(playerUuid)
            player.sendMessage(LangService.getText("history_total", "{count}" to totalMatches.toString(), "{player}" to playerName))
        }
    }
}
