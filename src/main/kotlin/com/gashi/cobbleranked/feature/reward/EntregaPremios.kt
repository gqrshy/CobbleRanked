package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.infrastructure.lang.LangService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.player.PlayerInventory
import net.minecraft.item.ItemStack
import net.minecraft.nbt.NbtCompound
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtSizeTracker
import net.minecraft.nbt.StringNbtReader
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.27 · One delivery path for every prize that runs console commands (mailbox rows and their tickets, milestones,
 * casual missions, end-of-battle prizes, a cross-server battle result).
 *
 * A prize command that gives items (`give`, `herreria givefragment`) spills what does not fit on the floor. In ranked
 * that floor is a place the player cannot pick up from (READY_CHECK / ARENA) or leaves seconds later (the traveller is
 * sent home), so the overflow was lost. While the commands of a delivery run, the item entities that appear next to
 * the player are taken back and stored as new mailbox rows (`pending_rewards`, type [TIPO]) with ids unique to that
 * delivery; the player claims them from the mailbox like any other prize, on any server of the same scope.
 *
 * 2.4.29 · Stacks are stored as compressed NBT in Base64 (any item fits in one line, whatever its text), rows are cut
 * by their size in bytes before the entity is removed, a claimed row waits in [porEntregar] until the server thread
 * hands it to the live player, and [alApagar] writes back whatever a stop caught in between.
 */
object EntregaPremios {
    const val PREFIJO = "sobra_"
    const val TIPO = "sobrante"

    /** Internal command word of a stored stack: `rksobra <count> <item id> <stack data>`. Never dispatched. */
    const val MARCA = "rksobra"
    private const val SEP = '~'
    /** Stack data written since 2.4.29: `b64:` + Base64 of the gzip NBT. Anything else is read as SNBT (2.4.27/28). */
    const val B64 = "b64:"
    /** Bytes of one row's commands; the column is TEXT (65 535 bytes). */
    const val MAX_FILA = 60_000
    private const val RADIO2 = 64.0
    /** ItemEntity.setDespawnImmediately (the pickup-animation copy `give` spawns when everything fitted). */
    private const val EDAD_FALSA = 5999

    private class Captura(val jugador: ServerPlayerEntity, val vistos: MutableList<ItemEntity> = ArrayList())
    private class Pendiente(val dueno: UUID, val nombre: String, val cmds: List<String>)

    /** Server thread only. */
    private var activa: Captura? = null

    /** Set once at SERVER_STOPPING: no claim of a stored row starts, every write is done in line. */
    @Volatile private var apagando = false
    /** Claims whose database step is running (their outcome is not known yet). */
    private val enVuelo: MutableSet<CompletableDeferred<Unit>> = ConcurrentHashMap.newKeySet()
    /** Rows already claimed in the database whose stacks the server thread has not handed over yet. */
    private val porEntregar = ConcurrentHashMap<String, Pendiente>()
    /** Background writes of new rows still running. */
    private val escrituras: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    // ------------------------------------------------------------------ pure helpers (tested)

    private fun ambito(): String = WinTradeGuard.logScope() ?: "sin"

    fun idNuevo(ambito: String, dueno: UUID, ahora: Long, azar: Long): String =
        "$PREFIJO$ambito$SEP${dueno.toString().take(8)}_${ahora.toString(36)}_${(azar and Long.MAX_VALUE).toString(36)}"

    fun esSobrante(rewardId: String): Boolean = rewardId.startsWith(PREFIJO)

    /** A stored overflow is paid back only on the servers of the scope that stored it (Pruebas shares the database). */
    fun esDeAmbito(rewardId: String, ambito: String): Boolean = rewardId.startsWith("$PREFIJO$ambito$SEP")

    fun cobrableAqui(rewardId: String): Boolean = esDeAmbito(rewardId, ambito())

    fun comando(cantidad: Int, item: String, datos: String): String = "$MARCA $cantidad $item $datos"

    data class Guardado(val cantidad: Int, val item: String, val snbt: String)

    /** null = not a stored-stack command. */
    fun leer(cmd: String): Guardado? {
        val p = cmd.trim().split(' ', limit = 4)
        if (p.size != 4 || p[0] != MARCA) return null
        val n = p[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Guardado(n, p[2].lowercase(Locale.ROOT), p[3])
    }

    fun bytes(cmd: String): Int = cmd.toByteArray(Charsets.UTF_8).size

    /** Cuts [cmds] into rows of at most [max] bytes each (one separator byte per command), keeping their order. */
    fun partir(cmds: List<String>, max: Int = MAX_FILA): List<List<String>> {
        val filas = ArrayList<List<String>>()
        var fila = ArrayList<String>()
        var peso = 0
        for (cmd in cmds) {
            val b = bytes(cmd) + 1
            if (fila.isNotEmpty() && peso + b > max) { filas += fila; fila = ArrayList(); peso = 0 }
            fila += cmd
            peso += b
        }
        if (fila.isNotEmpty()) filas += fila
        return filas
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
                // Encoded and measured BEFORE the entity goes: what cannot be stored stays on the floor, as before.
                val cmd = codificar(pila, player) ?: continue
                e.discard()
                cmds += cmd
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[Entrega] $origen: could not take back an overflow stack of ${player.name.string}", t)
            }
        }
        if (cmds.isNotEmpty()) guardar(player.uuid, player.name.string, origen, cmds, avisar = true)
        return cmds.size
    }

    /** null = this stack does not fit in a row. */
    private fun codificar(pila: ItemStack, player: ServerPlayerEntity): String? {
        val nbt = pila.encode(player.registryManager) as? NbtCompound ?: return null
        val salida = ByteArrayOutputStream()
        NbtIo.writeCompressed(nbt, salida)
        val cmd = comando(pila.count, Registries.ITEM.getId(pila.item).toString(), B64 + Base64.getEncoder().encodeToString(salida.toByteArray()))
        return cmd.takeIf { bytes(it) + 1 <= MAX_FILA }
    }

    private fun decodificar(g: Guardado, player: ServerPlayerEntity): ItemStack? = try {
        val nbt = if (g.snbt.startsWith(B64)) {
            NbtIo.readCompressed(ByteArrayInputStream(Base64.getDecoder().decode(g.snbt.substring(B64.length))), NbtSizeTracker.ofUnlimitedBytes())
        } else {
            StringNbtReader.parse(g.snbt)
        }
        ItemStack.fromNbt(player.registryManager, nbt).orElse(null)?.takeIf { !it.isEmpty }
    } catch (t: Throwable) {
        null
    }

    // ------------------------------------------------------------------ storing rows

    private fun fila(dueno: UUID, cmds: List<String>) = PendingReward(
        id = idNuevo(ambito(), dueno, System.currentTimeMillis(), java.util.concurrent.ThreadLocalRandom.current().nextLong()),
        uuid = dueno,
        seasonName = "",
        rewardType = TIPO,
        commands = cmds
    )

    private suspend fun insertar(fila: PendingReward, origen: String, intentos: Int): Boolean {
        for (intento in 1..intentos) {
            try {
                if (ServiceLocator.rewardRepository.addPendingReward(fila)) return true
            } catch (t: Throwable) {
                CobbleRankedMod.logger.warn("[Entrega] $origen: store attempt $intento of ${fila.id} failed: ${t.message}")
            }
            if (intento < intentos) delay(750L * intento)
        }
        return false
    }

    /**
     * Stores [cmds] as new mailbox rows of [dueno] (cut by size). In the background, and never cancelled halfway; in
     * line once the server is stopping. Last resort after the retries: at the feet of the player, owned.
     */
    private fun guardar(dueno: UUID, nombre: String, origen: String, cmds: List<String>, avisar: Boolean) {
        val filas = partir(cmds).map { fila(dueno, it) }
        if (apagando) {
            runBlocking { filas.forEach { f -> if (!insertar(f, origen, 2)) perdida(origen, nombre, dueno, f.commands) } }
            return
        }
        val job = ServiceLocator.modScope.launch {
            withContext(NonCancellable) {
                val fallidas = filas.filterNot { insertar(it, origen, 4) }
                val server = ServiceLocator.server
                if (server == null) {
                    fallidas.forEach { perdida(origen, nombre, dueno, it.commands) }
                    return@withContext
                }
                server.execute {
                    val guardadas = filas.size - fallidas.size
                    if (guardadas > 0) {
                        CobbleRankedMod.logger.info("[Entrega] $origen: ${cmds.size} stack(s) of $nombre stored in ${filas.size - fallidas.size} row(s): ${filas.filterNot { it in fallidas }.joinToString { it.id }}")
                        if (avisar) vivo(dueno)?.sendMessage(Text.literal("§eNo te cabía todo en el inventario: lo que sobra te espera en el buzón de /ranked."))
                    }
                    fallidas.forEach { alSuelo(origen, nombre, dueno, it.commands) }
                }
            }
        }
        escrituras += job
        job.invokeOnCompletion { escrituras -= job }
    }

    private fun perdida(origen: String, nombre: String, dueno: UUID, cmds: List<String>) =
        CobbleRankedMod.logger.error("[Entrega] $origen: COULD NOT STORE stacks of $nombre ($dueno) and there is nobody to hand them to. Stacks: $cmds")

    /** The entity the player controls now, alive (never the body he left behind on death or the one of an old session). */
    private fun vivo(dueno: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(dueno)?.takeIf { it.isAlive && !it.isRemoved && !it.isDisconnected }

    private fun alSuelo(origen: String, nombre: String, dueno: UUID, cmds: List<String>) {
        val player = vivo(dueno) ?: return perdida(origen, nombre, dueno, cmds)
        CobbleRankedMod.logger.error("[Entrega] $origen: COULD NOT STORE stacks of $nombre ($dueno); dropping them at his feet. Stacks: $cmds")
        for (cmd in cmds) {
            val pila = leer(cmd)?.let { decodificar(it, player) } ?: continue
            player.dropItem(pila, false)?.let { it.resetPickupDelay(); it.setOwner(player.uuid) }
        }
    }

    // ------------------------------------------------------------------ claiming a stored row

    /**
     * Claims a stored row and hands its stacks over. [reclamar] is the atomic database claim (null = not ours or
     * already claimed). Between that claim and the hand-over on the server thread the stacks live in [porEntregar],
     * so a server stop in that gap writes them back ([alApagar]) instead of losing them.
     */
    suspend fun cobrar(player: ServerPlayerEntity, rewardId: String, avisar: Boolean, alEntregar: ((Boolean) -> Unit)?, reclamar: suspend () -> List<String>?): Boolean {
        val marca = CompletableDeferred<Unit>()
        enVuelo += marca
        val cmds: List<String>? = try {
            if (apagando) return false
            withContext(NonCancellable) {
                reclamar()?.filter { it.isNotBlank() }?.also {
                    if (it.isNotEmpty()) porEntregar[rewardId] = Pendiente(player.uuid, player.name.string, it)
                }
            }
        } finally {
            marca.complete(Unit)
            enVuelo -= marca
        }
        if (cmds == null) {
            CobbleRankedMod.logger.info("[Rewards] stored row $rewardId: already claimed or missing")
            if (avisar && !player.isRemoved) player.sendMessage(LangService.getText("reward_claim_fail_already"))
            return false
        }
        if (cmds.isEmpty()) {
            CobbleRankedMod.logger.warn("[Rewards] stored row $rewardId is empty")
            if (avisar && !player.isRemoved) player.sendMessage(LangService.getText("reward_claim_fail_empty"))
            return false
        }
        ServiceLocator.server?.execute { entregarPendiente(rewardId, avisar, alEntregar) }
        return true
    }

    /** Server thread. Whoever removes the entry owns the stacks: this hand-over or [alApagar], never both. */
    private fun entregarPendiente(rewardId: String, avisar: Boolean, alEntregar: ((Boolean) -> Unit)?) {
        val p = porEntregar.remove(rewardId) ?: return
        devolver(p, rewardId, avisar)
        alEntregar?.invoke(true)
    }

    /**
     * Each stack goes into the inventory of the live player; what does not fit, cannot be read here, or has nobody
     * alive to receive it, goes back to the mailbox as new rows. Nothing touches the floor.
     */
    private fun devolver(p: Pendiente, rewardId: String, avisar: Boolean) {
        val player = vivo(p.dueno)
        if (player == null) {
            guardar(p.dueno, p.nombre, rewardId, p.cmds, avisar = false)
            return
        }
        val resto = ArrayList<String>()
        var dentro = 0
        for (cmd in p.cmds) {
            val g = leer(cmd)
            val pila = g?.let { decodificar(it, player) }
            if (g == null || pila == null) {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: stored stack unreadable on this server, kept in the mailbox: ${cmd.take(200)}")
                resto += cmd
                continue
            }
            val antes = pila.count
            try {
                meter(player.inventory, pila)
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: insert failed for ${p.nombre}", t)
            }
            if (pila.count < antes) dentro++
            if (pila.isEmpty) continue
            val otra = try { codificar(pila, player) } catch (t: Throwable) { null }
            if (otra != null) resto += otra
            else player.dropItem(pila, false)?.let { it.resetPickupDelay(); it.setOwner(player.uuid) }
        }
        if (dentro > 0) {
            player.inventory.markDirty()
            player.playerScreenHandler.sendContentUpdates()
        }
        if (resto.isNotEmpty()) guardar(p.dueno, p.nombre, rewardId, resto, avisar = false)
        if (avisar) {
            player.sendMessage(Text.literal(
                if (resto.isEmpty()) "§a¡Objetos recogidos!"
                else if (dentro > 0) "§eHas recogido una parte: haz hueco para el resto."
                else "§cTienes el inventario lleno: haz hueco y vuelve a cobrarlo."
            ))
        }
    }

    /**
     * Fills the 36 main slots only (never armour or off hand) and leaves in [pila] what did not fit. Not
     * PlayerInventory.insertStack: in creative mode that one empties the stack it could not place.
     */
    private fun meter(inv: PlayerInventory, pila: ItemStack) {
        val tope = minOf(pila.maxCount, inv.maxCountPerStack)
        for (i in inv.main.indices) {
            if (pila.isEmpty) return
            val s = inv.main[i]
            if (!s.isEmpty && s.count < tope && ItemStack.areItemsAndComponentsEqual(s, pila)) {
                val n = minOf(tope - s.count, pila.count)
                s.increment(n)
                pila.decrement(n)
            }
        }
        for (i in inv.main.indices) {
            if (pila.isEmpty) return
            if (inv.main[i].isEmpty) {
                val n = minOf(tope, pila.count)
                inv.main[i] = pila.copyWithCount(n)
                pila.decrement(n)
            }
        }
    }

    // ------------------------------------------------------------------ server stop

    /**
     * SERVER_STOPPING, on the server thread, while the database and modScope are still alive: no new claim starts,
     * the claims in flight finish their database step, every claimed row not handed over yet is written back as new
     * rows, and the background writes are awaited.
     */
    fun alApagar() {
        apagando = true
        try {
            runBlocking {
                withTimeoutOrNull(10_000) { enVuelo.toList().forEach { it.await() } }
                for (id in porEntregar.keys.toList()) {
                    val p = porEntregar.remove(id) ?: continue
                    partir(p.cmds).map { fila(p.dueno, it) }.forEach { f ->
                        if (insertar(f, "stop:$id", 2)) CobbleRankedMod.logger.info("[Entrega] stop: $id of ${p.nombre} not handed over yet, written back as ${f.id}")
                        else perdida("stop:$id", p.nombre, p.dueno, f.commands)
                    }
                }
                withTimeoutOrNull(15_000) { escrituras.toList().joinAll() }
            }
        } catch (t: Throwable) {
            CobbleRankedMod.logger.error("[Entrega] stop: could not finish the pending deliveries", t)
        }
    }
}
