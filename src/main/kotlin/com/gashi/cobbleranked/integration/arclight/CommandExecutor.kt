package com.gashi.cobbleranked.integration.arclight

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.mojang.brigadier.ParseResults
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.server.MinecraftServer

/**
 * Single-dispatch command executor for hybrid Fabric/Arclight environments.
 *
 * Every command is executed by EXACTLY ONE dispatcher:
 * - If its root literal is registered in the vanilla Brigadier tree (vanilla, Fabric mods, and — on
 *   Arclight — Bukkit plugin commands, which Arclight merges into that tree), it goes through
 *   `CommandManager.executeWithPrefix`.
 * - Otherwise, on Arclight, it goes through `Bukkit.getServer().dispatchCommand(console, cmd)`.
 *
 * History (2.0.91): this used to run the vanilla path AND the Bukkit path for every command. On
 * Arclight both dispatchers know every command (plugin commands live in the Brigadier tree and
 * vanilla/mod commands live in Bukkit's CommandMap), so every reward command ran TWICE: one season
 * reward claim paid `admineconomy add scc`, `ruleta add` and `crates key give` two times each
 * (Kalos log 2026-09-20 22:00:34, TommyTT7 1481 -> 2731 SCC for a 1250 SCC prize). Milestones,
 * rank rewards, battle-end and mission commands were doubled the same way.
 *
 * All Bukkit interaction is reflection-only so this class does NOT compile-depend on Bukkit.
 */
object CommandExecutor {

    /** True if Arclight (Bukkit-on-Fabric) is present at runtime. Cached. */
    val isArclight: Boolean by lazy { detectArclight() }

    /** Cached `org.bukkit.Bukkit` class reference (null on non-Arclight). */
    private val bukkitClass: Class<*>? by lazy {
        if (!isArclight) null else runCatching { Class.forName("org.bukkit.Bukkit") }.getOrNull()
    }

    /**
     * Execute a single command exactly once. Strips leading `/` if present.
     *
     * @return true if a dispatcher accepted the command (does not guarantee success).
     */
    fun execute(server: MinecraftServer, command: String): Boolean {
        val cleaned = command.trim().removePrefix("/")
        if (cleaned.isEmpty()) return false

        val useVanilla = !isArclight || isInBrigadierTree(server, cleaned)
        val accepted = if (useVanilla) dispatchVanilla(server, cleaned) else dispatchBukkit(cleaned)

        if (!accepted) {
            // ERROR not warn: a rejected command usually means a plugin is missing/offline, which
            // for a reward command silently burns a real prize. Ops must see this.
            CobbleRankedMod.logger.error("[CommandExecutor] No dispatcher accepted command `$cleaned` — is the target plugin installed and enabled?")
        }
        return accepted
    }

    /** True if the command's root literal is registered in the server's Brigadier dispatcher. */
    private fun isInBrigadierTree(server: MinecraftServer, command: String): Boolean {
        val root = command.substringBefore(' ')
        return try {
            val tree = server.commandManager.dispatcher.root
            // exact literal only: Brigadier is case-sensitive, so "ECO give" must go to Bukkit (which is not)
            tree.getChild(root) != null
        } catch (e: Exception) {
            // Can't inspect the tree: prefer Bukkit on Arclight (its CommandMap also wraps vanilla
            // and mod commands), never both.
            CobbleRankedMod.logger.debug("[CommandExecutor] Could not inspect Brigadier tree for `$command`: ${e.message}")
            false
        }
    }

    /**
     * 2.1.4: `executeWithPrefix` never throws on a parse error — it prints "Unknown or incomplete
     * command" to the console and returns, so a misconfigured reward (`cobblemon give <p> rare_candy 1`
     * in battle.yaml, a command that does not exist) counted as delivered: 6.162 candy rewards lost in
     * 30 days with no ERROR line. Parse first (side-effect free) and reject what would not execute.
     */
    private fun dispatchVanilla(server: MinecraftServer, command: String): Boolean =
        try {
            val problem = parseProblem(server.commandManager.dispatcher.parse(command, server.commandSource))
            if (problem != null) {
                CobbleRankedMod.logger.error("[CommandExecutor] Command `$command` does not parse ($problem) — not executed")
                false
            } else {
                server.commandManager.executeWithPrefix(server.commandSource, command)
                true
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.debug("[CommandExecutor] Vanilla dispatch failed for `$command`: ${e.message}")
            false
        }
    /**
     * Why [parse] would not execute, or null if it would. Mirrors Brigadier's own checks: leftover input
     * means an unknown command or bad argument; no command at the end of the (redirect) chain means the
     * command is incomplete.
     */
    internal fun parseProblem(parse: ParseResults<*>): String? {
        var ctx = parse.context
        while (ctx.child != null) ctx = ctx.child
        if (!parse.reader.canRead() && ctx.command != null) return null
        return parse.exceptions.values.firstOrNull()?.message
            ?: if (parse.reader.canRead()) "unknown command or invalid argument at position ${parse.reader.cursor}"
            else "incomplete command"
    }

    /**
     * Execute a list of commands. Skips blanks. Logs failures but does not throw.
     */
    fun executeAll(server: MinecraftServer, commands: List<String>) {
        commands.filter { it.isNotBlank() }.forEach { cmd ->
            try {
                execute(server, cmd)
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[CommandExecutor] Failed to execute `$cmd`: ${e.message}", e)
            }
        }
    }

    /**
     * Dispatch via Bukkit using reflection. Reflection used to avoid compile-time dep on Bukkit
     * (mod must still build on plain Fabric).
     *
     * Equivalent Bukkit call: `Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), command)`
     */
    private fun dispatchBukkit(command: String): Boolean {
        val bukkit = bukkitClass ?: return false
        return try {
            val getServer = bukkit.getMethod("getServer")
            val getConsoleSender = bukkit.getMethod("getConsoleSender")
            val serverInstance = getServer.invoke(null) ?: return false
            val consoleSender = getConsoleSender.invoke(null) ?: return false

            val dispatchMethod = serverInstance.javaClass.methods.firstOrNull {
                it.name == "dispatchCommand" && it.parameterCount == 2
            } ?: return false

            val result = dispatchMethod.invoke(serverInstance, consoleSender, command)
            // FIX (audit E11): dispatchCommand returns `boolean`. If reflection yields a
            // non-Boolean (shouldn't happen, but JVM weirdness with primitive boxing has
            // been observed), treat that as a failure rather than silent success.
            (result as? Boolean) ?: false
        } catch (e: Throwable) {
            CobbleRankedMod.logger.warn("[CommandExecutor] Bukkit dispatch failed for `$command`: ${e.message}")
            false
        }
    }

    /**
     * Detect Arclight presence. Tries multiple signals (Fabric loader mod id + reflection probe).
     */
    private fun detectArclight(): Boolean {
        // Signal 1: Fabric Loader knows arclight mod id
        try {
            val loader = FabricLoader.getInstance()
            if (loader.isModLoaded("arclight") || loader.isModLoaded("arclight-fabric")) {
                CobbleRankedMod.logger.info("[CommandExecutor] Arclight detected via FabricLoader")
                return true
            }
        } catch (_: Throwable) {
            // FabricLoader unavailable — keep probing
        }

        // Signal 2: org.bukkit.Bukkit class on classpath
        return try {
            Class.forName("org.bukkit.Bukkit")
            CobbleRankedMod.logger.info("[CommandExecutor] Arclight detected via org.bukkit.Bukkit classpath probe")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    /** Force initialization of detection (call from mod init for early logging). */
    fun initialize() {
        if (isArclight) {
            CobbleRankedMod.logger.info("[CommandExecutor] Hybrid mode ACTIVE — plugin commands will be routed through Bukkit dispatcher")
        } else {
            CobbleRankedMod.logger.info("[CommandExecutor] Vanilla Fabric mode — using server.commandManager only")
        }
    }

    /** Convenience: execute using ServiceLocator.server. Returns false if server null. */
    fun execute(command: String): Boolean {
        val server = ServiceLocator.server ?: return false
        return execute(server, command)
    }

    /** Convenience: execute list using ServiceLocator.server. */
    fun executeAll(commands: List<String>) {
        val server = ServiceLocator.server ?: return
        executeAll(server, commands)
    }
}
