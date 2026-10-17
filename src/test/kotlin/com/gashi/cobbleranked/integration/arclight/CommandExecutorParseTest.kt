package com.gashi.cobbleranked.integration.arclight

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType.integer
import com.mojang.brigadier.arguments.StringArgumentType.word
import com.mojang.brigadier.builder.LiteralArgumentBuilder.literal
import com.mojang.brigadier.builder.RequiredArgumentBuilder.argument
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CommandExecutorParseTest {

    // Same shape as the real trees (item ids without namespace: word() rejects ":"): `give <player> <item> [count]` and a `cobblemon` root with other subcommands.
    private val dispatcher = CommandDispatcher<Any>().apply {
        register(
            literal<Any>("give").then(
                argument<Any, String>("player", word()).then(
                    argument<Any, String>("item", word()).executes { 1 }
                        .then(argument<Any, Int>("count", integer()).executes { 1 })
                )
            )
        )
        register(literal<Any>("cobblemon").then(literal<Any>("reload").executes { 1 }))
        register(literal<Any>("run").redirect(root))
    }

    private fun problem(cmd: String) = CommandExecutor.parseProblem(dispatcher.parse(cmd, Any()))

    @Test
    fun validCommandsParse() {
        assertNull(problem("give Steve rare_candy 1"))
        assertNull(problem("give Steve rare_candy"))
        assertNull(problem("run give Steve rare_candy 1"))
    }

    // battle.yaml shipped `cobblemon give <p> rare_candy 1`: the root exists, the subcommand does not.
    @Test
    fun unknownSubcommandIsRejected() {
        assertNotNull(problem("cobblemon give Steve rare_candy 1"))
    }

    @Test
    fun incompleteOrUnknownIsRejected() {
        assertNotNull(problem("give Steve"))
        assertNotNull(problem("nosuchcommand foo"))
        assertNotNull(problem("give Steve rare_candy notanumber"))
    }
}
