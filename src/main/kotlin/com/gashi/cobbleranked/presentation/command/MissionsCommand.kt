package com.gashi.cobbleranked.presentation.command

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.permission.Permissions
import com.gashi.cobbleranked.presentation.gui.screen.CasualMissionsGui
import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import net.minecraft.server.command.CommandManager.literal
import net.minecraft.server.command.ServerCommandSource

// Missions can be scoped to ranked matches too, so they need a way in that isn't behind /casual.
object MissionsCommand {

    fun register(dispatcher: CommandDispatcher<ServerCommandSource>) {
        dispatcher.register(
            literal("missions")
                .executes { ctx ->
                    val player = ctx.source.playerOrThrow

                    if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.USE)) {
                        player.sendMessage(LangService.getText("command_no_permission"))
                        return@executes Command.SINGLE_SUCCESS
                    }

                    CasualMissionsGui(player).open()
                    Command.SINGLE_SUCCESS
                }
        )
    }
}
