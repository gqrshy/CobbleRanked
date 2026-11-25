package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.core.repository.RewardRepository
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.infrastructure.lang.LangService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * 2.4.31 · Two rules make every stack live in exactly one place at any moment:
 * - New rows are noted on this server's disk ([DiarioEntregas], `insertar`) BEFORE anything else; the insert is
 *   idempotent by id (a row that exists is never touched), so the background insert, the periodic pass over the notes
 *   and a restart can all repeat it. Nothing is ever dropped on the floor.
 * - Claiming a stored row runs whole on the server thread: a `restaurar` note with a fresh mark goes to disk first,
 *   then one compare-and-set claims the row writing that mark, then the stacks go into the inventory and the note is
 *   swapped for the notes of what did not fit, in one write. Nothing else runs on the server thread meanwhile, so a
 *   stop never lands in between; a claim whose answer got lost keeps its note, and the pass gives the row back only
 *   while it still shows that mark. A stop waits for nothing.
 */
object EntregaPremios {
    const val PREFIJO = "sobra_"
    const val TIPO = "sobrante"
    /**
     * 2.4.33 · A command prize (match, mission, milestone, mailbox row) whose player could not receive it when it was
     * paid (gone, dead, in creative mode) or whose match was cut by a stop: an ordinary mailbox row, claimed on the
     * payout servers like any other.
     */
    const val PREFIJO_APLAZADO = "aplazado_"
    const val TIPO_APLAZADO = "aplazado"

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
    /** Longest a database step may hold the server thread during a claim. */
    private const val PLAZO_CANJE = 4_000L
    private const val PLAZO_LECTURA = 2_000L
    private const val CADA_DIARIO = 5 * 60_000L
    /** A claim whose answer got lost may still be applied by the database a little later: its note is kept this long. */
    private const val EDAD_DUDA = 10 * 60_000L

    private class Captura(val jugador: ServerPlayerEntity, val vistos: MutableList<ItemEntity> = ArrayList())

    /** Server thread only. */
    private var activa: Captura? = null

    /** Set once at SERVER_STOPPING: no claim of a stored row starts any more. */
    @Volatile private var apagando = false

    /** Rows a claim (server thread) or the pass over the notes is working with right now; guarded by itself. */
    private val ocupadas = HashSet<String>()

    internal var diario = DiarioEntregas(java.nio.file.Path.of("config", "cobbleranked", "entregas-pendientes.jsonl")) { m, t ->
        CobbleRankedMod.logger.error("[Entrega] $m", t)
    }

    /** Unique per attempt, fits reward_type (VARCHAR 32). */
    fun marcaNueva(azar: Long, ahora: Long): String = "e:" + (azar and Long.MAX_VALUE).toString(36) + "." + (ahora and 0xFFFFFFFFFFL).toString(36)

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
                // `give` marks its overflow with the receiver: a stack owned by somebody else belongs to him.
                val amo = e.owner
                if (amo != null && amo.uuid != player.uuid) continue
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

    /** null = this stack does not fit in a row ([sinTope]: never null, for what already lived in a row). */
    private fun codificar(pila: ItemStack, player: ServerPlayerEntity, sinTope: Boolean = false): String? {
        val nbt = pila.encode(player.registryManager) as? NbtCompound ?: return null
        val salida = ByteArrayOutputStream()
        NbtIo.writeCompressed(nbt, salida)
        val cmd = comando(pila.count, Registries.ITEM.getId(pila.item).toString(), B64 + Base64.getEncoder().encodeToString(salida.toByteArray()))
        return cmd.takeIf { sinTope || bytes(it) + 1 <= MAX_FILA }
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

    fun idAplazado(dueno: UUID, ahora: Long, azar: Long): String =
        "$PREFIJO_APLAZADO${dueno.toString().take(8)}_${ahora.toString(36)}_${(azar and Long.MAX_VALUE).toString(36)}"

    private fun fila(dueno: UUID, cmds: List<String>, ahora: Long, tipo: String) = PendingReward(
        id = java.util.concurrent.ThreadLocalRandom.current().nextLong().let {
            if (tipo == TIPO_APLAZADO) idAplazado(dueno, ahora, it) else idNuevo(ambito(), dueno, ahora, it)
        },
        uuid = dueno,
        seasonName = "",
        rewardType = tipo,
        commands = cmds,
        createdAt = ahora
    )

    private fun nota(f: PendingReward, nombre: String) =
        DiarioEntregas.Entrada(DiarioEntregas.INSERTAR, f.id, null, f.uuid.toString(), nombre, f.commands, f.createdAt, f.rewardType)

    private fun deNota(e: DiarioEntregas.Entrada): PendingReward? {
        val id = e.id ?: return null
        val dueno = try { UUID.fromString(e.uuid) } catch (t: Throwable) { return null }
        val cmds = e.cmds?.takeIf { it.isNotEmpty() } ?: return null
        val tipo = e.fila ?: TIPO
        return PendingReward(id = id, uuid = dueno, seasonName = "", rewardType = tipo, commands = cmds, createdAt = if (e.ts > 0) e.ts else System.currentTimeMillis())
    }

    /**
     * 2.4.32 · The prize of a match whose player is not on this server when it is paid: its commands (placeholders
     * untouched, the claim fills them in) become an ordinary mailbox row, through the same notes as stored stacks.
     * Server thread. Only a payout server queues it (Pruebas shares the database and must never queue real prizes).
     */
    fun aplazarPremio(dueno: UUID, nombre: String, origen: String, cmds: List<String>): Boolean {
        val validos = cmds.filter { it.isNotBlank() }
        if (validos.isEmpty()) return false
        if (!WinTradeGuard.esServidorDePago()) {
            CobbleRankedMod.logger.warn("[Entrega] $origen: $nombre ($dueno) could not receive the prize, not queued: not a payout server")
            return false
        }
        guardar(dueno, nombre, origen, validos, avisar = false, tipo = TIPO_APLAZADO)
        return true
    }

    /** 2.4.45 · Where [guardarPila] keeps a stack too large for a mailbox row. */
    internal var carpetaGrandes: java.nio.file.Path = java.nio.file.Path.of("config", "cobbleranked", "pilas-grandes")

    /**
     * 2.4.41 · A stack the drop restriction refused (creative cursor) that fits nowhere in [player]'s inventory: stored
     * as an overflow mailbox row, through the same notes. 2.4.45 · A stack too large for a row is written to its own
     * file in [carpetaGrandes] (never left in the world, where a hopper or lava could take it) and given back by staff.
     * Server thread.
     */
    fun guardarPila(player: ServerPlayerEntity, pila: ItemStack, origen: String) {
        if (pila.isEmpty) return
        val cmd = try { codificar(pila, player) } catch (t: Throwable) { null }
        if (cmd != null) {
            guardar(player.uuid, player.name.string, origen, listOf(cmd), avisar = true)
            return
        }
        if (guardarEnDisco(player, pila, origen)) return
        CobbleRankedMod.logger.error("[Entrega] $origen: a stack of ${player.name.string} fits neither a mailbox row nor a file, dropped at his feet")
        // Last resort (disk write failed): only he may pick it up, and it never despawns.
        player.dropItem(pila.copy(), false, true)?.let { it.resetPickupDelay(); it.setOwner(player.uuid); it.setNeverDespawn() }
    }

    /** One gzip NBT file per stack: `pila` (the stack), `dueno`, `nombre`, `origen`, `ts`. Written whole or not at all. */
    private fun guardarEnDisco(player: ServerPlayerEntity, pila: ItemStack, origen: String): Boolean = try {
        val datos = pila.encode(player.registryManager) as? NbtCompound
        if (datos == null) {
            false
        } else {
            val ahora = System.currentTimeMillis()
            val raiz = NbtCompound()
            raiz.put("pila", datos)
            raiz.putString("dueno", player.uuid.toString())
            raiz.putString("nombre", player.name.string)
            raiz.putString("origen", origen)
            raiz.putLong("ts", ahora)
            java.nio.file.Files.createDirectories(carpetaGrandes)
            val nombre = "${player.uuid}_${ahora.toString(36)}_${(java.util.concurrent.ThreadLocalRandom.current().nextLong() and Long.MAX_VALUE).toString(36)}.nbt"
            val tmp = carpetaGrandes.resolve("$nombre.tmp")
            NbtIo.writeCompressed(raiz, tmp)
            val fin = java.nio.file.Files.move(tmp, carpetaGrandes.resolve(nombre), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            CobbleRankedMod.logger.error("[Entrega] $origen: a stack of ${player.name.string} (${player.uuid}) is too large for the mailbox; kept in $fin, give it back by hand")
            player.sendMessage(Text.literal("§eUna pila demasiado grande para el Buzón se ha guardado aparte en el servidor. Pídesela a Chaktet."), false)
            true
        }
    } catch (t: Throwable) {
        CobbleRankedMod.logger.error("[Entrega] $origen: could not write a large stack of ${player.name.string} to disk", t)
        false
    }

    /**
     * 2.4.33 · Who may get the items of a command prize now: the live entity of [dueno] on this server, alive (never the
     * body on the death screen), connected, and not in creative mode (there `give` deletes what does not fit, so the
     * capture never sees it). null = the prize must go to the mailbox instead. Server thread.
     */
    fun receptor(dueno: UUID): ServerPlayerEntity? = vivo(dueno)?.takeIf { !it.abilities.creativeMode }

    /** Told to a player in creative mode who tries to claim a command prize (nothing is claimed). */
    val SIN_CREATIVO: Text get() = Text.literal("§cSal del modo creativo para cobrar premios: en creativo se pierde lo que no cabe en el inventario.")

    /**
     * 2.4.33 · The prize of one player in one match, noted on disk as a mailbox row BEFORE the result is written, so
     * that a stop during the pauses of the result never keeps the rating change and loses the prize. While this
     * server still pays it, the row is held ([ocupadas]): the pass over the notes leaves it alone. The next start
     * inserts what a stop left in the notes.
     */
    class Reserva internal constructor(internal val fila: PendingReward, internal val nota: DiarioEntregas.Entrada, val nombre: String) {
        /** 2.4.37 · Proof id the claim must write with itself (claims only; null for match prizes). */
        val ficha: String? get() = nota.ficha
    }

    /** One player's prize to reserve: owner, name for the logs, configured commands. */
    data class Pedido(val dueno: UUID, val nombre: String, val cmds: List<String>)

    /**
     * Any thread. Reserves the prizes of one match together: every note goes to the diary in ONE call (one write), so
     * a stop never keeps one player's prize and drops the other's. A stop under way does not refuse it: the notes are
     * written all the same and the next start inserts them. Players missing from the result get nothing reserved (not
     * a payout server, no commands, or a prize too big for one row): the caller pays them live as before 2.4.33.
     */
    fun reservarPremios(pedidos: List<Pedido>): Map<UUID, Reserva> = reservar(pedidos, conFicha = false)

    private fun reservar(pedidos: List<Pedido>, conFicha: Boolean): Map<UUID, Reserva> {
        if (!WinTradeGuard.esServidorDePago()) return emptyMap()
        val ahora = System.currentTimeMillis()
        val reservas = LinkedHashMap<UUID, Reserva>()
        for (p in pedidos) {
            val validos = p.cmds.filter { it.isNotBlank() }
            if (validos.isEmpty() || partir(validos).size != 1 || reservas.containsKey(p.dueno)) continue
            val f = fila(p.dueno, validos, ahora, TIPO_APLAZADO)
            val n = nota(f, p.nombre).let { if (conFicha) it.copy(ficha = f.id) else it }
            reservas[p.dueno] = Reserva(f, n, p.nombre)
        }
        if (reservas.isEmpty()) return reservas
        // held before the notes exist: the pass over the notes never sees them free while the match pays them
        reservas.values.forEach { tomar(it.fila.id) }
        if (!diario.anotarSiempre(reservas.values.map { it.nota })) {
            CobbleRankedMod.logger.error("[Entrega] match prizes ${reservas.values.joinToString { it.fila.id }} noted in memory only, the disk refused them")
        }
        return reservas
    }

    /**
     * Server thread. Pays [r] exactly once: to [receptor] now when there is one (its note leaves the disk first, so
     * nothing can replay it), otherwise as the mailbox row it was reserved as. [ejecutar] runs the commands for the
     * given player inside the overflow capture.
     */
    fun pagarReserva(r: Reserva, origen: String, ejecutar: (ServerPlayerEntity) -> Unit) {
        try {
            val p = receptor(r.fila.uuid)
            if (p != null && !apagando) {
                if (diario.quitar(r.nota)) {
                    entregando(p, origen) { ejecutar(p) }
                    return
                }
                // The disk still holds the note: paying live now could pay it twice after a restart.
                diario.anotarSiempre(listOf(r.nota))
                CobbleRankedMod.logger.warn("[Entrega] $origen: the note of ${r.fila.id} (${r.nombre}) could not leave the disk, the prize goes to the mailbox")
            }
            if (apagando) {
                CobbleRankedMod.logger.warn("[Entrega] $origen: stopping, ${r.fila.id} of ${r.nombre} left in the notes for the next start")
                return
            }
            CobbleRankedMod.logger.info("[Entrega] $origen: ${r.nombre} (${r.fila.uuid}) could not receive the prize now: ${r.fila.id} goes to the mailbox")
            insertarEnSegundoPlano(r.fila.uuid, r.nombre, origen, listOf(r.fila), listOf(r.nota), avisar = false)
        } finally {
            soltar(r.fila.id)
        }
    }

    /** The match ended without paying [r] (an error): the pass over the notes turns its note into a mailbox row. */
    fun soltarReserva(r: Reserva) {
        soltar(r.fila.id)
    }

    /**
     * 2.4.36 · Runs the database claim [reclamar] for a prize reserved as [r] (null = nothing reserved: not a payout
     * server, or a prize too big for one row). The claim runs not cancellable and its answer is kept even when the
     * caller's coroutine is cancelled meanwhile (a closed menu): a written claim always returns true so the delivery
     * that follows runs. A claim that did not happen drops [r].
     *
     * 2.4.37 · [reclamar] stores [Reserva.ficha] in the claim's own transaction. A claim that threw (unknown outcome)
     * leaves the note to that proof: the pass over the notes inserts the prize only if the claim was stored. A note a
     * stop leaves behind is decided the same way at the next start, so a claim that never got written is never paid.
     */
    suspend fun reclamarReservado(r: Reserva?, reclamar: suspend () -> Boolean): Boolean {
        var hecho: Boolean? = null
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { hecho = reclamar() }
        } catch (t: Throwable) {
            if (hecho == null) {
                if (r != null) {
                    if (r.ficha != null) {
                        CobbleRankedMod.logger.warn("[Entrega] claim for ${r.fila.id} (${r.nombre}) failed (${t.message}): its note waits for the claim proof")
                        soltar(r.fila.id)
                    } else {
                        descartarReserva(r)
                    }
                }
                throw t
            }
            // the claim has its answer: a cancellation arriving now must not skip the delivery
        }
        if (hecho != true) r?.let { descartarReserva(it) }
        return hecho == true
    }

    /**
     * The prize of one claim (mission, milestone, mailbox row) reserved before the claim, with a proof id the claim
     * writes in its own transaction ([Reserva.ficha]). null = nothing reserved (not a payout server, storage without
     * claim proofs, or a prize too big for one row): the caller pays it the way it did before 2.4.36.
     */
    fun reservarCobro(dueno: UUID, nombre: String, cmds: List<String>): Reserva? {
        if (!ServiceLocator.rewardRepository.fichasDeCobro) return null
        return reservar(listOf(Pedido(dueno, nombre, cmds)), conFicha = true)[dueno]
    }

    /**
     * 2.4.36 · Any thread. The claim [r] was reserved for did NOT happen (already claimed, refused, or the database
     * failed): its note leaves the disk so nothing ever inserts it, then the hold is released. If the disk refuses, the
     * row stays held (nothing inserts it while this server runs) and the error is logged.
     */
    fun descartarReserva(r: Reserva) {
        if (diario.quitar(r.nota)) {
            soltar(r.fila.id)
            return
        }
        CobbleRankedMod.logger.error("[Entrega] the note of ${r.fila.id} (${r.nombre}) could not leave the disk after a failed claim: kept held, check the notes before the next start")
    }

    /**
     * Stores [cmds] as new mailbox rows of [dueno] (cut by size): first a note per row on this server's disk (in one
     * write, which also drops [fuera] when given), then the inserts in the background. Every insert leaves an existing
     * row untouched, so whoever repeats it (this job, the pass over the notes, the next start) never doubles a stack.
     */
    private fun guardar(dueno: UUID, nombre: String, origen: String, cmds: List<String>, avisar: Boolean, fuera: DiarioEntregas.Entrada? = null, tipo: String = TIPO) {
        val ahora = System.currentTimeMillis()
        val filas = partir(cmds).map { fila(dueno, it, ahora, tipo) }
        val notas = filas.map { nota(it, nombre) }
        if (!diario.anotarSiempre(notas, fuera)) {
            CobbleRankedMod.logger.error("[Entrega] $origen: the notes of ${filas.joinToString { it.id }} ($nombre) are in memory only, the disk refused them")
        }
        if (apagando) {
            // The next start inserts them from the notes; a note the disk refused gets one more chance in alApagar.
            CobbleRankedMod.logger.warn("[Entrega] $origen: stopping, ${filas.size} row(s) of $nombre left in the notes for the next start")
            return
        }
        insertarEnSegundoPlano(dueno, nombre, origen, filas, notas, avisar)
    }

    /** Inserts [filas] (each already noted as the matching entry of [notas]) and drops each note once its row exists. */
    private fun insertarEnSegundoPlano(dueno: UUID, nombre: String, origen: String, filas: List<PendingReward>, notas: List<DiarioEntregas.Entrada>, avisar: Boolean) {
        ServiceLocator.modScope.launch {
            var guardadas = 0
            for ((f, n) in filas.zip(notas)) {
                if (insertarConReintentos(f, origen, 3)) {
                    diario.quitar(n)
                    guardadas++
                }
            }
            if (guardadas > 0) CobbleRankedMod.logger.info("[Entrega] $origen: stacks of $nombre stored as ${filas.joinToString { it.id }}")
            val faltan = filas.size - guardadas
            if (faltan > 0) CobbleRankedMod.logger.warn("[Entrega] $origen: $faltan row(s) of $nombre not stored yet, kept in the notes")
            ServiceLocator.server?.execute {
                if (avisar && guardadas > 0) vivo(dueno)?.sendMessage(Text.literal("§eNo te cabía todo en el inventario: lo que sobra te espera en el buzón de /ranked."))
                if (avisar && faltan > 0) vivo(dueno)?.sendMessage(Text.literal("§eParte de tus objetos te llegará al buzón de /ranked en unos minutos."))
            }
        }
    }

    private suspend fun insertarConReintentos(f: PendingReward, origen: String, intentos: Int): Boolean {
        for (intento in 1..intentos) {
            try {
                ServiceLocator.rewardRepository.insertarSobrante(f)
                return true
            } catch (t: Throwable) {
                CobbleRankedMod.logger.warn("[Entrega] $origen: store attempt $intento of ${f.id} failed: ${t.message}")
            }
            if (intento < intentos) delay(750L * intento)
        }
        return false
    }

    // ------------------------------------------------------------------ the disk notes

    private fun tomar(id: String): Boolean = synchronized(ocupadas) { ocupadas.add(id) }
    private fun soltar(id: String) { synchronized(ocupadas) { ocupadas.remove(id) } }

    /** Once per start, after the database is up: works through the notes soon and every few minutes. */
    fun alArrancar() {
        ServiceLocator.modScope.launch {
            delay(15_000)
            while (isActive && !apagando) {
                try { procesarDiario() } catch (t: Throwable) { CobbleRankedMod.logger.warn("[Entrega] notes: ${t.message}") }
                delay(CADA_DIARIO)
            }
        }
    }

    private suspend fun procesarDiario() {
        val repo = ServiceLocator.rewardRepository
        // A write that failed earlier (an empty list included) gets another chance before anything else.
        if (!diario.reescribirSiSucio()) CobbleRankedMod.logger.warn("[Entrega] notes: the notes file is still behind memory")
        // 2.4.37 · claim proofs are only read for notes a stop left behind (minutes old): 30 days is plenty
        if (repo.fichasDeCobro) {
            try { repo.purgarFichas(System.currentTimeMillis() - 30L * 24 * 3600 * 1000) } catch (t: Throwable) {
                CobbleRankedMod.logger.warn("[Entrega] notes: purge of old claim proofs failed: ${t.message}")
            }
        }
        for (e in diario.todas()) {
            if (apagando) return
            val id = e.id ?: continue
            if (!tomar(id)) continue // a claim on the server thread holds this row now: next pass
            try {
                // Re-read under the hold: a claim may have finished (and dropped its note) since the copy was taken.
                if (!diario.contiene(e)) continue
                when (e.tipo) {
                    DiarioEntregas.INSERTAR -> {
                        val f = deNota(e)
                        val ficha = e.ficha
                        if (f == null) {
                            CobbleRankedMod.logger.error("[Entrega] notes: unreadable insert note dropped: $e")
                        } else if (ficha != null && !repo.hayFicha(ficha)) {
                            // 2.4.37 · the claim this prize was reserved for was never stored: the original is still
                            // claimable, inserting this would pay it twice
                            CobbleRankedMod.logger.info("[Entrega] notes: ${e.id} of ${e.nombre} dropped, its claim was never stored")
                        } else {
                            repo.insertarSobrante(f)
                            CobbleRankedMod.logger.info("[Entrega] notes: ${e.id} of ${e.nombre} is in the mailbox now")
                        }
                        diario.quitar(e)
                    }
                    DiarioEntregas.RESTAURAR -> {
                        val marca = e.marca
                        if (marca == null) {
                            diario.quitar(e)
                        } else if (repo.revertirSobrante(id, marca, TIPO) > 0) {
                            diario.quitar(e)
                            CobbleRankedMod.logger.info("[Entrega] notes: $id of ${e.nombre} was claimed ($marca) and never handed over: back in the mailbox")
                        } else if (System.currentTimeMillis() - e.ts > EDAD_DUDA) {
                            diario.quitar(e) // that claim never took the row (or it is back already)
                        }
                    }
                    else -> diario.quitar(e)
                }
            } catch (t: Throwable) {
                CobbleRankedMod.logger.warn("[Entrega] notes: ${e.tipo} ${e.id} still waiting: ${t.message}")
            } finally {
                soltar(id)
            }
        }
    }

    /** The entity the player controls now, alive (never the body he left behind on death or the one of an old session). */
    private fun vivo(dueno: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(dueno)?.takeIf { it.isAlive && !it.isRemoved && !it.isDisconnected }

    // ------------------------------------------------------------------ claiming a stored row

    /**
     * Claims a stored row and hands its stacks over. The row is read here (any thread); everything after that runs on
     * the server thread in one go ([cobrarEnHilo]).
     */
    suspend fun cobrar(player: ServerPlayerEntity, rewardId: String, avisar: Boolean, alEntregar: ((Boolean) -> Unit)?): Boolean {
        if (apagando) return false
        val leida = try {
            ServiceLocator.rewardRepository.leerSobrante(rewardId, player.uuid)
        } catch (t: Throwable) {
            CobbleRankedMod.logger.warn("[Entrega] claim of $rewardId: could not read the row (${t.message})")
            if (avisar) avisarEnHilo(player, Text.literal("§cNo se ha podido cobrar ahora mismo. Tus objetos siguen guardados: vuelve a intentarlo en unos minutos."))
            return false
        }
        if (leida == null) {
            CobbleRankedMod.logger.info("[Rewards] stored row $rewardId: already claimed or missing")
            if (avisar) avisarEnHilo(player, LangService.getText("reward_claim_fail_already"))
            return false
        }
        val server = ServiceLocator.server ?: return false
        if (server.isOnThread) return cobrarEnHilo(player, rewardId, leida, avisar, alEntregar)
        val r = CompletableDeferred<Boolean>()
        server.execute {
            r.complete(try {
                cobrarEnHilo(player, rewardId, leida, avisar, alEntregar)
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[Entrega] claim of $rewardId failed", t)
                false
            })
        }
        return r.await()
    }

    private fun avisarEnHilo(player: ServerPlayerEntity, texto: Text) {
        ServiceLocator.server?.execute { if (!player.isRemoved) player.sendMessage(texto) }
    }

    /** Server thread: a database call awaited at most [ms]; no answer in time is an exception (the call may still land). */
    private fun <T> enLinea(ms: Long, bloque: suspend () -> T): T {
        val d = ServiceLocator.modScope.async { bloque() }
        return runBlocking { withTimeout(ms) { d.await() } }
    }

    private fun cobrarEnHilo(player: ServerPlayerEntity, rewardId: String, leida: RewardRepository.Sobrante, avisar: Boolean, alEntregar: ((Boolean) -> Unit)?): Boolean {
        fun decir(t: Text) { if (avisar) vivo(player.uuid)?.sendMessage(t) }
        val reintenta = Text.literal("§cNo se ha podido cobrar ahora mismo. Tus objetos siguen guardados: vuelve a intentarlo en unos minutos.")
        if (apagando) return false
        val p = vivo(player.uuid) ?: return false
        if (!tomar(rewardId)) { decir(reintenta); return false }
        try {
            // A note about this row = an earlier claim here whose outcome is still being settled.
            if (diario.hay(rewardId)) { decir(reintenta); return false }
            val cmds = leida.cmds.filter { it.isNotBlank() }
            if (cmds.isEmpty()) {
                CobbleRankedMod.logger.warn("[Rewards] stored row $rewardId is empty")
                decir(LangService.getText("reward_claim_fail_empty"))
                return false
            }
            val pilas = cmds.map { cmd -> cmd to leer(cmd)?.let { decodificar(it, p) } }
            if (pilas.none { (_, pila) -> pila != null && cabeAlgo(p.inventory, pila) }) {
                // Nothing would enter: the row is not touched.
                decir(Text.literal("§cTienes el inventario lleno: haz hueco y vuelve a cobrarlo."))
                return false
            }
            val marca = marcaNueva(java.util.concurrent.ThreadLocalRandom.current().nextLong(), System.currentTimeMillis())
            val nota = DiarioEntregas.Entrada(DiarioEntregas.RESTAURAR, rewardId, marca, p.uuid.toString(), p.name.string, null, System.currentTimeMillis())
            if (!diario.anotar(nota)) { decir(reintenta); return false }
            val cambiadas = try {
                enLinea(PLAZO_CANJE) { ServiceLocator.rewardRepository.canjearSobrante(rewardId, p.uuid, leida, marca) }
            } catch (t: Throwable) {
                // The UPDATE may or may not have been applied: the mark written with it tells.
                CobbleRankedMod.logger.warn("[Entrega] claim $marca of $rewardId: no answer from the database (${t.message}), checking the row")
                val st = try { enLinea(PLAZO_LECTURA) { ServiceLocator.rewardRepository.estadoFila(rewardId) } } catch (t2: Throwable) { null }
                if (st != null && st.cobrada && st.tipo == marca) 1
                else {
                    // Not ours as far as the row shows now; the note stays in case the database applies it late.
                    CobbleRankedMod.logger.warn("[Entrega] claim $marca of $rewardId: outcome unknown, the note gives the row back if it took it")
                    decir(reintenta)
                    return false
                }
            }
            if (cambiadas == 0) {
                diario.quitar(nota)
                CobbleRankedMod.logger.info("[Rewards] stored row $rewardId: already claimed or changed")
                decir(LangService.getText("reward_claim_fail_already"))
                return false
            }
            entregar(p, rewardId, pilas, nota, avisar)
            alEntregar?.invoke(true)
            return true
        } finally {
            soltar(rewardId)
        }
    }

    /**
     * The row is claimed with [nota]'s mark: each stack goes into the live player's 36 main slots; what does not fit
     * or cannot be read here becomes new rows, noted in the same disk write that drops [nota].
     */
    private fun entregar(p: ServerPlayerEntity, rewardId: String, pilas: List<Pair<String, ItemStack?>>, nota: DiarioEntregas.Entrada, avisar: Boolean) {
        val resto = ArrayList<String>()
        var dentro = 0
        for ((cmd, pila) in pilas) {
            if (pila == null) {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: stored stack unreadable on this server, kept in the mailbox: ${cmd.take(200)}")
                resto += cmd
                continue
            }
            val antes = pila.count
            try {
                meter(p.inventory, pila)
            } catch (t: Throwable) {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: insert failed for ${p.name.string}", t)
            }
            if (pila.isEmpty) { dentro++; continue }
            if (pila.count == antes) { resto += cmd; continue } // untouched: the very command that was stored
            dentro++
            val otra = try { codificar(pila, p, sinTope = true) } catch (t: Throwable) { null }
            if (otra != null) resto += otra
            else {
                CobbleRankedMod.logger.error("[Entrega] $rewardId: remainder of a stack could not be encoded, dropped at the feet of ${p.name.string}")
                p.dropItem(pila, false)?.let { it.resetPickupDelay(); it.setOwner(p.uuid) }
            }
        }
        if (dentro > 0) {
            p.inventory.markDirty()
            p.playerScreenHandler.sendContentUpdates()
        }
        if (resto.isNotEmpty()) {
            guardar(p.uuid, p.name.string, "claim:$rewardId", resto, avisar = false, fuera = nota)
        } else {
            diario.quitar(nota)
        }
        CobbleRankedMod.logger.info("[Entrega] $rewardId handed to ${p.name.string}: $dentro stack(s) in, ${resto.size} back to the mailbox")
        if (avisar) {
            p.sendMessage(Text.literal(
                if (resto.isEmpty()) "§a¡Objetos recogidos!"
                else "§eHas recogido una parte: haz hueco para el resto."
            ))
        }
    }

    /** Whether at least one item of [pila] would enter the 36 main slots ([meter]'s rules). */
    private fun cabeAlgo(inv: PlayerInventory, pila: ItemStack): Boolean {
        val tope = minOf(pila.maxCount, inv.maxCountPerStack)
        return inv.main.any { it.isEmpty || (it.count < tope && ItemStack.areItemsAndComponentsEqual(it, pila)) }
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

    /** SERVER_STOPPING, on the server thread, before the game tasks are cancelled: no claim starts any more. No I/O. */
    fun alApagar() {
        apagando = true
    }

    /**
     * 2.4.32 · SERVER_STOPPING, AFTER the game tasks were cancelled (the disk is never waited on before that): every
     * pending row lives in a note, and a disk that is behind memory (a failed write, an empty list included) gets one
     * more write.
     */
    fun alApagarFinal() {
        try {
            val notas = diario.todas()
            if (!diario.reescribirSiSucio()) CobbleRankedMod.logger.error("[Entrega] stop: COULD NOT WRITE ${notas.size} note(s) to disk: $notas")
            else if (notas.isNotEmpty()) CobbleRankedMod.logger.info("[Entrega] stop: ${notas.size} note(s) left for the next start")
        } catch (t: Throwable) {
            CobbleRankedMod.logger.error("[Entrega] stop: notes", t)
        }
    }
}
