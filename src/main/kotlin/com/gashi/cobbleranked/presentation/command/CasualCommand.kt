package com.gashi.cobbleranked.presentation.command

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.permission.Permissions
import com.gashi.cobbleranked.presentation.gui.screen.CasualGui
import com.gashi.cobbleranked.presentation.gui.screen.CasualMissionsGui
import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import net.minecraft.server.command.CommandManager.literal
import net.minecraft.server.command.ServerCommandSource

object CasualCommand {

    fun register(dispatcher: CommandDispatcher<ServerCommandSource>) {
        dispatcher.register(
            literal("casual")
                .executes { ctx ->
                    val player = ctx.source.playerOrThrow
                    // 2.3.4 · an active match step (closed with Esc or by another window) comes back first
                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.reabrirPaso(player)) return@executes Command.SINGLE_SUCCESS

                    // Check permission
                    if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.CASUAL_USE)) {
                        player.sendMessage(LangService.getText("command_no_permission"))
                        return@executes Command.SINGLE_SUCCESS
                    }

                    // 2.1.1: players who use our FancyMenu screens (and have FancyMenu) get the casual queue screen; 2.4.55: an
                    // x3-capable mod too, which draws it (kit ranked_v, with its Misiones button)
                    if (com.gashi.cobbleranked.presentation.fancymenu.RankedExtra.usaPantallas(player)) {
                        com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.comando(player, listOf("cola", "casual"))
                        return@executes Command.SINGLE_SUCCESS
                    }
                    CasualGui(player).open()
                    Command.SINGLE_SUCCESS
                }
                .then(literal("missions")
                    .executes { ctx ->
                        val player = ctx.source.playerOrThrow

                        // Check permission
                        if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.CASUAL_USE)) {
                            player.sendMessage(LangService.getText("command_no_permission"))
                            return@executes Command.SINGLE_SUCCESS
                        }

                        if (com.gashi.cobbleranked.presentation.fancymenu.RankedExtra.usaPantallas(player)) {
                            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.comando(player, listOf("misiones"))
                            return@executes Command.SINGLE_SUCCESS
                        }
                        CasualMissionsGui(player).open()
                        Command.SINGLE_SUCCESS
                    }
                )
        )
    }
}
