package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents
import net.minecraft.entity.ItemEntity
import net.minecraft.item.ItemStack
import net.minecraft.nbt.StringNbtReader
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.Locale
import java.util.UUID

/**
 * 2.4.27 · One delivery path for every prize that runs console commands (mailbox rows and their tickets, milestones,
 * casual missions, end-of-battle prizes, a cross-server battle result).
 *
 * A prize command that gives items (`give`, `herreria givefragment`) spills what does not fit on the floor. In ranked
 * that floor is a place the player cannot pick up from (READY_CHECK / ARENA) or leaves seconds later (the traveller is
 * sent home), so the overflow was lost. While the commands of a delivery run, the item entities that appear next to
 * the player are taken back and stored as one new mailbox row (`pending_rewards`, type [TIPO]) with an id unique to
 * that delivery; the player claims it from the mailbox like any other prize, on any server of the same scope.
 */
object EntregaPremios {
    const val PREFIJO = "sobra_"
    const val TIPO = "sobrante"

    /** Internal command word of a stored stack: `rksobra <count> <item id> <stack SNBT>`. Never dispatched. */
    const val MARCA = "rksobra"
    private const val SEP = '~'
    private const val MAX_SNBT = 60_000
    private const val RADIO2 = 64.0
    /** ItemEntity.setDespawnImmediately (the pickup-animation copy `give` spawns when everything fitted). */
    private const val EDAD_FALSA = 5999

    private class Captura(val jugador: ServerPlayerEntity, val vistos: MutableList<ItemEntity> = ArrayList())

    /** Server thread only. */
    private var activa: Captura? = null

    // ------------------------------------------------------------------ pure helpers (tested)

    private fun ambito(): String = WinTradeGuard.logScope() ?: "sin"

    fun idNuevo(ambito: String, dueno: UUID, ahora: Long, azar: Long): String =
        "$PREFIJO$ambito$SEP${dueno.toString().take(8)}_${ahora.toString(36)}_${(azar and Long.MAX_VALUE).toString(36)}"

    fun esSobrante(rewardId: String): Boolean = rewardId.startsWith(PREFIJO)

    /** A stored overflow is paid back only on the servers of the scope that stored it (Pruebas shares the database). */
    fun esDeAmbito(rewardId: String, ambito: String): Boolean = rewardId.startsWith("$PREFIJO$ambito$SEP")

    fun cobrableAqui(rewardId: String): Boolean = esDeAmbito(rewardId, ambito())

    fun comando(cantidad: Int, item: String, snbt: String): String = "$MARCA $cantidad $item $snbt"

    data class Guardado(val cantidad: Int, val item: String, val snbt: String)

    /** null = not a stored-stack command. */
    fun leer(cmd: String): Guardado? {
        val p = cmd.trim().split(' ', limit = 4)
        if (p.size != 4 || p[0] != MARCA) return null
        val n = p[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Guardado(n, p[2].lowercase(Locale.ROOT), p[3])
    }

    // ------------------------------------------------------------------ capture

    fun registrar() {
        ServerEntityEvents.ENTITY_LOAD.register { entidad, mundo ->
            val c = activa ?: return@register
            if (entidad is ItemEntity && mundo === c.jugador.world && entidad.squaredDistanceTo(c.jugador) <= RADIO2) c.vistos += entidad
        }
    }

    /**
     * Runs [bloque] (the commands of one delivery, on the server thread) and moves the item stacks it left on the
     * floor next to [player] into the mailbox. Returns how many stacks went to the mailbox.
     */
    fun entregando(player: ServerPlayerEntity?, origen: String, bloque: () -> Unit): Int {
        val c = empezar(player)
        try {
            bloque()
        } finally {
            if (c != null) activa = null
        }
        return if (c == null) 0 else recoger(c as Captura, origen)
    }

    /**
     * Two-step form for a mixin (HEAD / RETURN of one method): starts taking note of the stacks that land next to
     * [player]; null = nothing started (off the server thread, player gone, or a capture already running).
     */
    fun empezar(player: ServerPlayerEntity?): Any? {
        val server = ServiceLocator.server
        if (player == null || player.isRemoved || server == null || !server.isOnThread || activa != null) return null
        return Captura(player).also { activa = it }
    }

    /** Ends a capture started with [empezar] and stores what it saw. */
    fun terminar(token: Any?, origen: String): Int {
        val c = token as? Captura ?: return 0
        if (activa === c) activa = null
        return recoger(c, origen)
    }

    private fun recoger(c: Captura, origen: String): Int {
        val player = c.jugador
        val cmds = ArrayList<String>()
        for (e in c.vistos) {
            try {
                if (!e.isAlive || e.itemAge >= EDAD_FALSA) continue
                val pila = e.stack
                if (pila.isEmpty) continue
                val cmd = codificar(pila, player) ?: continue // cannot be stored: it stays on the floor, as before
                e.discard()
                cmds += cmd
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[Entrega] $origen: could not take back an overflow stack of ${player.name.string}", t)
            }
        }
        if (cmds.isNotEmpty()) guardar(player, origen, cmds)
        return cmds.size
    }

    private fun codificar(pila: ItemStack, player: ServerPlayerEntity): String? {
        val snbt = pila.encode(player.registryManager).asString()
        if (snbt.length > MAX_SNBT || '\u0001' in snbt || '\n' in snbt) return null
        return comando(pila.count, Registries.ITEM.getId(pila.item).toString(), snbt)
    }

    private fun decodificar(g: Guardado, player: ServerPlayerEntity): ItemStack? = try {
        ItemStack.fromNbt(player.registryManager, StringNbtReader.parse(g.snbt)).orElse(null)?.takeIf { !it.isEmpty }
    } catch (t: Throwable) {
        null
    }

    /** Stores [cmds] as one new mailbox row of [player]; last resort after the retries: back on the floor, owned. */
    private fun guardar(player: ServerPlayerEntity, origen: String, cmds: List<String>) {
        val fila = PendingReward(
            id = idNuevo(ambito(), player.uuid, System.currentTimeMillis(), java.util.concurrent.ThreadLocalRandom.current().nextLong()),
            uuid = player.uuid,
            seasonName = "",
            rewardType = TIPO,
            commands = cmds
        )
        ServiceLocator.modScope.launch {
            var ok = false
            for (intento in 1..4) {
                try {
                    if (ServiceLocator.rewardRepository.addPendingReward(fila)) { ok = true; break }
                } catch (t: Throwable) {
                    CobbleRankedMod.logger.warn("[Entrega] $origen: store attempt $intento of ${fila.id} failed: ${t.message}")
                }
                delay(750L * intento)
            }
            val guardado = ok
            ServiceLocator.server?.execute {
                if (guardado) {
                    CobbleRankedMod.logger.info("[Entrega] $origen: ${cmds.size} overflow stack(s) of ${player.name.string} stored as ${fila.id}")
                    if (!player.isRemoved) player.sendMessage(Text.literal("§eNo te cabía todo en el inventario: lo que sobra te espera en el buzón de /ranked."))
                } else {
                    CobbleRankedMod.logger.error("[Entrega] $origen: COULD NOT STORE the overflow of ${player.name.string} (${player.uuid}); dropping it at his feet. Stacks: $cmds")
                    alSuelo(player, cmds)
                }
            }
        }
    }

    private fun alSuelo(player: ServerPlayerEntity, cmds: List<String>) {
        if (player.isRemoved) return
        for (cmd in cmds) {
            val pila = leer(cmd)?.let { decodificar(it, player) } ?: continue
            player.dropItem(pila, false)?.let { it.resetPickupDelay(); it.setOwner(player.uuid) }
        }
    }

    /**
     * Pays a claimed overflow row (server thread): each stack goes into the inventory; what still does not fit, or
     * cannot be read here, goes back to the mailbox as a new row. Nothing touches the floor.
     */
    fun devolver(player: ServerPlayerEntity, rewardId: String, cmds: List<String>, avisar: Boolean, alEntregar: ((Boolean) -> Unit)?) {
        val resto = ArrayList<String>()
        var dentro = 0
        for (cmd in cmds) {
            val g = leer(cmd)
            if (g == null) {
                if (cmd.isNotBlank()) CobbleRankedMod.logger.error("[Entrega] $rewardId: unknown stored command kept in the mailbox: $cmd")
                if (cmd.isNotBlank()) resto += cmd
                continue
            }
            if (player.isRemoved) { resto += cmd; continue }
            val pila = decodificar(g, player)
            if (pila == null) {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: stored stack unreadable on this server, kept in the mailbox: $cmd")
                resto += cmd
                continue
            }
            try {
                player.inventory.insertStack(pila)
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: insert failed for ${player.name.string}", t)
            }
            if (pila.isEmpty) dentro++
            else {
                if (pila.count < g.cantidad) dentro++
                val otra = try { codificar(pila, player) } catch (t: Throwable) { null }
                if (otra != null) resto += otra
                else player.dropItem(pila, false)?.let { it.resetPickupDelay(); it.setOwner(player.uuid) }
            }
        }
        if (dentro > 0) player.playerScreenHandler.sendContentUpdates()
        if (resto.isNotEmpty()) guardarResto(player, rewardId, resto)
        if (avisar && !player.isRemoved) {
            player.sendMessage(Text.literal(
                if (resto.isEmpty()) "§a¡Objetos recogidos!"
                else if (dentro > 0) "§eHas recogido una parte: haz hueco para el resto."
                else "§cTienes el inventario lleno: haz hueco y vuelve a cobrarlo."
            ))
        }
        alEntregar?.invoke(true)
    }

    private fun guardarResto(player: ServerPlayerEntity, rewardId: String, resto: List<String>) {
        val fila = PendingReward(
            id = idNuevo(ambito(), player.uuid, System.currentTimeMillis(), java.util.concurrent.ThreadLocalRandom.current().nextLong()),
            uuid = player.uuid,
            seasonName = "",
            rewardType = TIPO,
            commands = resto
        )
        ServiceLocator.modScope.launch {
            var ok = false
            for (intento in 1..4) {
                try {
                    if (ServiceLocator.rewardRepository.addPendingReward(fila)) { ok = true; break }
                } catch (t: Throwable) {
                    CobbleRankedMod.logger.warn("[Entrega] $rewardId: re-store attempt $intento as ${fila.id} failed: ${t.message}")
                }
                delay(750L * intento)
            }
            if (!ok) {
                ServiceLocator.server?.execute {
                    CobbleRankedMod.logger.error("[Entrega] $rewardId: COULD NOT RE-STORE the rest for ${player.name.string} (${player.uuid}); dropping it at his feet. Stacks: $resto")
                    alSuelo(player, resto)
                }
            }
        }
    }
}
