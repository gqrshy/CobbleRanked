package com.gashi.cobbleranked.presentation.fancymenu

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.mission.MissionDefinition
import com.gashi.cobbleranked.core.model.mission.PlayerMission
import com.gashi.cobbleranked.feature.cosmetics.CosmeticService
import com.gashi.cobbleranked.feature.cosmetics.PurchaseResult
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticEffect
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticTrigger
import com.gashi.cobbleranked.integration.economy.SccBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.minecraft.server.network.ServerPlayerEntity
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 2.1.1 — Ranked functions that only existed as chests (audit 16-10): the combat effects shop (CosmeticsGui +
 * CosmeticBuyConfirmGui) and the casual missions (CasualMissionsGui), as FancyMenu screens of the ranked family.
 * Money goes through [CosmeticService.purchase] (atomic SccBridge.charge, refund when the grant fails) behind a
 * one-time voucher bound to effect + price; mission claims through MissionService.claimMissionReward (its own
 * conditional claim). Also remembers who uses the screens (usan-menus.txt), so plain /ranked and /casual open them.
 *
 * <pre>
 *   /ranked menu cosmeticos [ko|victoria|transformacion|entrada] [pág]
 *   /ranked menu cosmeticos equipar &lt;id&gt; | quitar &lt;categoría&gt; | comprar &lt;id&gt; | pagar &lt;vale&gt;
 *   /ranked menu misiones [diarias|semanales] [pág] | misiones reclamar &lt;vale&gt;
 * </pre>
 */
object RankedExtra {

    private const val POR_COSMETICOS = 6
    private const val POR_MISIONES = 5
    private const val CANAL_MISION = 144
    private const val VALE_MS = 2 * 60_000L
    private val azar = SecureRandom()

    private data class Vale(val token: String, val id: String, val precio: Int, val hasta: Long, val v3: Boolean = false)

    /** What a quote gives back: the effect (null = gone), or why not ([error]); with a voucher when it was issued. */
    private class Cotizacion(val e: CosmeticEffect?, val error: String?, val vale: Vale?, val saldo: Int)

    // 2.2.0 · PokéNav v3 shop (PLAN-TECNICO §6, §8, §9.6): a second way to show the same shop, chosen per player
    /** Off by default: config/cobbleranked/tienda3.yml (`tienda3: activa: true`), read again when it changes. */
    private val tienda3 = Tienda3.Interruptor(java.io.File("config/cobbleranked/tienda3.yml"))
    /** Present while the player's last way into the shop was the v3 list; dropped by today's list and on quit. */
    private val vistas3 = ConcurrentHashMap<UUID, Tienda3.Vista>()
    private val gastados = Tienda3.Gastados()

    private val vales = ConcurrentHashMap<UUID, Vale>()
    private val gastado = ConcurrentHashMap<UUID, Pair<String, Long>>()
    private val pagando = ConcurrentHashMap.newKeySet<UUID>()
    private val categoria = ConcurrentHashMap<UUID, CosmeticTrigger>()
    private val paginaCos = ConcurrentHashMap<UUID, Int>()
    private val valesMision = ConcurrentHashMap<UUID, Map<String, String>>()
    private val reclamando = ConcurrentHashMap.newKeySet<UUID>()
    private val vistaMision = ConcurrentHashMap<UUID, Pair<String, Int>>()
    /** 2.3.30 · the one navigation counter shared with RankedMenu (Codex cierre 27). */
    private val nav: ConcurrentHashMap<UUID, AtomicLong> get() = RankedMenu.navCompartida
    /**
     * Codex r5: the steps Ranked takes itself (every [navegar]), apart from [nav], which other commands also move
     * ([adelanta]). The answer to a payment yields only to these: a newer screen of this shop (list, quote, notice).
     */
    private val propios = ConcurrentHashMap<UUID, AtomicLong>()
    /** Per player: purchase, equip and unequip never interleave (Codex review: two effects of one trigger equipped). */
    private val cerrojos = ConcurrentHashMap<UUID, Mutex>()
    private fun cerrojo(u: UUID) = cerrojos.computeIfAbsent(u) { Mutex() }

    fun olvidar(u: UUID) {
        vales.remove(u); gastado.remove(u); categoria.remove(u); paginaCos.remove(u); valesMision.remove(u)
        vistas3.remove(u); gastados.olvida(u)
        vistaMision.remove(u); nav.remove(u); propios.remove(u); cerrojos.remove(u)
    }

    private fun navegar(u: UUID): Long {
        propios.computeIfAbsent(u) { AtomicLong() }.incrementAndGet()
        return nav.computeIfAbsent(u) { AtomicLong() }.incrementAndGet()
    }

    /** The current step of Ranked's own ([propios]), read right after [navegar]. */
    private fun propio(u: UUID): Long = propios[u]?.get() ?: 0L

    /**
     * 2.2.0 · Codex r2 #4: the player sent a command, any command of any plugin or mod (CommandExecutionMixin, on the
     * packet). A shop list of Ranked still being read off the server thread (v3 or today's) must not open over the
     * screen that command opened, e.g. the sc_revisa of another shop: the counter is moved on and the pending
     * publication is dropped. Players with no shop step pending have no counter: nothing is created here.
     * Codex r3 #1: Ranked's own payment (`ranked menu cosmeticos pagar …`) is left to [pagar], which moves the step
     * only when it answers: a repeated payment that ends in silence must not drop the result still on its way.
     */
    fun comando(u: UUID, comando: String?) {
        if (TiendaV3.esPago(comando)) return
        // 2.4.50 · a client mod's background command (PokéNav usage counter, x3 acks) opens nothing: it must not drop
        // the Ranked screen still loading for the command sent with it
        if (ComandoDeFondo.es(comando)) return
        // B5-2b: the mixin runs at the HEAD of the packet handler, which can be the network thread (Arclight runs it
        // there only), before the commands reach the server thread. Moving the step there let a later command of
        // another shop move it BEFORE Ranked's own command took its step, so the Ranked list still opened on top.
        // Queued on the server thread, the move keeps the order in which the commands arrive.
        val server = ServiceLocator.server
        if (server == null || server.isOnThread) adelanta(u) else server.execute { adelanta(u) }
    }

    /** Moves the step on without creating a counter: drops a publication still pending, if there is one. */
    private fun adelanta(u: UUID) {
        nav[u]?.incrementAndGet()
    }

    /** The current step, without moving it: a publication of today's path that must only yield to newer steps. */
    private fun paso(u: UUID): Long = nav.computeIfAbsent(u) { AtomicLong() }.get()

    private fun luego(p: ServerPlayerEntity, n: Long, f: () -> Unit) = luego(p, n, false, 0L, null, f)

    /**
     * Publishes on the server thread unless a newer step took over (TiendaV3.publica). [pago]: this publication
     * carries the notice that answers a payment (Codex r5): it waits on «Comprando…» in sc_revisa, so a command of
     * another plugin or mod that ended in silence (it moved [nav]) must not drop it; only a newer step of Ranked's
     * own does ([m], read from [propios]). Lists and other publications keep yielding to any command (Codex r2 #4).
     */
    private fun luego(p: ServerPlayerEntity, n: Long, pago: Boolean, m: Long, aviso: Pair<Boolean, String>?, f: () -> Unit) {
        ServiceLocator.server?.execute {
            if (p.isRemoved) return@execute
            // 2.3.23 · a match step (ready check, team, lead) is waiting on the player: no shop screen opens over it;
            // the answer to a payment still reaches them, in the chat (Codex cierre 20). 2.3.26 · checked BEFORE the
            // navigation filter: a button of the match step moves the shop's counter, and must not drop the payment's
            // answer (Codex cierre 24)
            // 2.3.28 · any part of a ranked match (step on screen, between steps, battle), and any result notice
            // (purchase, mission claim) goes to the chat; plain lists are dropped (Codex cierre 25)
            if (RankedMenu.enPartida(p.uuid)) {
                if (aviso != null) avisoEnChat(p, aviso)
                return@execute
            }
            // 2.3.29 · a newer step took over: the screen is not opened, but a result notice still reaches the
            // player once, in the chat (Codex cierre 26)
            if (!TiendaV3.publica(pago, nav[p.uuid]?.get() == n, propio(p.uuid) == m)) { aviso?.let { avisoEnChat(p, it) }; return@execute }
            f()
        }
    }

    private fun avisoEnChat(p: ServerPlayerEntity, aviso: Pair<Boolean, String>) =
        p.sendMessage(net.minecraft.text.Text.literal(aviso.second.replace("%n%", " "))
            .styled { it.withColor(if (aviso.first) 0x55FF55 else 0xFF7777) })

    /** 2.3.23 · A match step was brought back on screen: any shop list still on its way is dropped (payments are not). */
    fun pasoReabierto(u: UUID) = adelanta(u)

    // ================================================================ who gets the screens

    private val conocidos = ConcurrentHashMap.newKeySet<UUID>()
    @Volatile private var cargados = false
    private val fichero: Path = Path.of("config/cobbleranked/usan-menus.txt")

    private fun conocido(u: UUID): Boolean {
        if (!cargados) synchronized(conocidos) {
            if (!cargados) {
                cargados = true
                try {
                    if (Files.exists(fichero)) Files.readAllLines(fichero).forEach { l ->
                        runCatching { UUID.fromString(l.trim()) }.getOrNull()?.let { conocidos.add(it) }
                    }
                } catch (e: Exception) {
                    CobbleRankedMod.logger.warn("[RankedMenu] usan-menus.txt: ${e.message}")
                }
            }
        }
        return u in conocidos
    }

    /** Called by every /ranked menu: remembers the player (file append off the server thread). */
    fun conoce(u: UUID) {
        if (conocido(u) || !conocidos.add(u)) return
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            synchronized(conocidos) {
                try {
                    Files.createDirectories(fichero.parent)
                    Files.writeString(fichero, "$u${System.lineSeparator()}", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.warn("[RankedMenu] usan-menus.txt: ${e.message}")
                }
            }
        }
    }

    /**
     * Plain /ranked and /casual open the screens for players who used them here and whose client has FancyMenu. 2.4.55 ·
     * also for a client whose mod draws the screens (x3 capable): /casual missions gave such a player the old chest.
     */
    fun usaPantallas(p: ServerPlayerEntity): Boolean = (conocido(p.uuid) || RankedX3.capaz(p)) && Fm.tieneFancyMenu(p)

    // ================================================================ combat effects shop

    private val TRIGGERS = listOf(
        CosmeticTrigger.KO to "ko", CosmeticTrigger.VICTORY to "victoria",
        CosmeticTrigger.TRANSFORM to "transformacion", CosmeticTrigger.ENTRANCE to "entrada")

    private fun trigger(s: String?): CosmeticTrigger? = TRIGGERS.firstOrNull { it.second == s }?.first
    private fun claveTrigger(t: CosmeticTrigger) = TRIGGERS.first { it.first == t }.second
    private fun nombreTrigger(t: CosmeticTrigger) = when (t) {
        CosmeticTrigger.KO -> "Al debilitar"; CosmeticTrigger.VICTORY -> "Al ganar"
        CosmeticTrigger.TRANSFORM -> "Al transformar"; CosmeticTrigger.ENTRANCE -> "Al empezar"
    }

    fun cosmeticos(p: ServerPlayerEntity, a: List<String>, args: List<String>) {
        // 2.2.0 · every command of today's screens but the payment puts the player on today's path
        if (a.getOrNull(1) != "pagar" && a.getOrNull(1) != null) vistas3.remove(p.uuid)
        when (a.getOrNull(1)) {
            "equipar" -> equipar(p, args.getOrNull(2))
            "quitar" -> quitar(p, trigger(a.getOrNull(2)))
            "comprar" -> comprar(p, args.getOrNull(2))
            "pagar" -> pagar(p, args.getOrNull(2))
            // 2.2.0 · the bare entry command decides the path (§6.2): the v3 list, or today's code untouched
            null -> if (usaV3(p)) t3(p, emptyList()) else {
                vistas3.remove(p.uuid)
                tienda(p, null)
            }
            else -> {
                trigger(a.getOrNull(1))?.let { categoria[p.uuid] = it; paginaCos[p.uuid] = 0 }
                a.getOrNull(2)?.toIntOrNull()?.let { paginaCos[p.uuid] = it.coerceIn(0, 99) }
                tienda(p, null)
            }
        }
    }

    /**
     * Pushes the shop (own effects and equipped ones are read off the server thread) and opens it, or a notice.
     * [pago]: the notice answers a payment (Codex r5, see [luego]).
     */
    private fun tienda(p: ServerPlayerEntity, aviso: Pair<Boolean, String>?, pago: Boolean = false) {
        val n = navegar(p.uuid)
        val m = propio(p.uuid)
        val cfg = ServiceLocator.config.cosmetics
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val propios = try { CosmeticService.availableToEquip(p.uuid) } catch (_: Exception) { emptySet() }
            val puestos = try { ServiceLocator.cosmeticRepository.findEquipped(p.uuid) } catch (_: Exception) { emptySet() }
            luego(p, n, pago && aviso != null, m, aviso) {
                val fm = Fm(p)
                val t = categoria[p.uuid] ?: CosmeticTrigger.KO
                val lista = cfg.byTrigger(t)
                val np = ((lista.size + POR_COSMETICOS - 1) / POR_COSMETICOS).coerceAtLeast(1)
                val pag = (paginaCos[p.uuid] ?: 0).coerceIn(0, np - 1)
                paginaCos[p.uuid] = pag
                val saldo = SccBridge.balance(p.uuid)
                fm.set("sc_rk_c_tab", claveTrigger(t))
                fm.set("sc_rk_c_saldo", if (saldo < 0) "-" else "${Fm.num(saldo)} SCC")
                fm.set("sc_rk_c_cat", nombreTrigger(t))
                fm.set("sc_rk_c_vacio", lista.isEmpty() || !cfg.enabled)
                for (k in 0 until POR_COSMETICOS) {
                    val c = "sc_rk_c${k}_"
                    val e = lista.getOrNull(pag * POR_COSMETICOS + k)?.takeIf { cfg.enabled }
                    fm.set(c + "hay", e != null)
                    if (e == null) continue
                    val tiene = e.id in propios || e.priceScc <= 0
                    val puesto = e.id in puestos
                    fm.set(c + "id", Fm.id(e.id, "-"))
                    fm.set(c + "item", Fm.id(e.icon, "minecraft:blaze_powder"))
                    fm.set(c + "nbt", e.customModelData?.let { "[minecraft:custom_model_data=$it]" } ?: "-")
                    fm.set(c + "nombre", Fm.texto(e.displayName, 112, true))
                    val (l1, l2) = Fm.dosLineas(Fm.texto(e.lore.joinToString(" "), 400), 112)
                    fm.set(c + "d1", l1)
                    fm.set(c + "d2", l2)
                    val est = when {
                        puesto -> "puesto"
                        tiene -> "equipar"
                        !e.purchasable -> "retirado"
                        !SccBridge.available -> "cerrada"
                        saldo in 0 until e.priceScc -> "sinsaldo"
                        else -> "comprar"
                    }
                    fm.set(c + "est", est)
                    fm.set(c + "bt", when (est) {
                        "comprar" -> "Comprar · ${Fm.num(e.priceScc)} SCC"
                        "sinsaldo" -> "Faltan ${Fm.num(e.priceScc - saldo)} SCC"
                        else -> "-"
                    })
                }
                fm.set("sc_rk_c_varias", np > 1)
                fm.set("sc_rk_c_pagtxt", "${pag + 1}/$np")
                fm.set("sc_rk_c_pag", pag.toString()) // 2.4.57 · Cancelar of the purchase dialog comes back to this tab and page
                fm.set("sc_rk_c_ant", ((pag - 1 + np) % np).toString())
                fm.set("sc_rk_c_sig", ((pag + 1) % np).toString())
                if (aviso != null) fm.aviso(aviso.first, aviso.second.split("%n%"), "sc_ranked_cosmeticos")
                else fm.abrir("sc_ranked_cosmeticos")
            }
        }
    }

    private fun efecto(id: String?): CosmeticEffect? = id?.let { ServiceLocator.config.cosmetics.byId(it) }

    /** [v3]: asked from the v3 list (`t3 equipar`): the same change, then the v3 list instead of today's. */
    private fun equipar(p: ServerPlayerEntity, id: String?, v3: Boolean = false) {
        val e = efecto(id) ?: return sale(p, v3, null)
        val publica = alVolver(p, v3)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val ok = cerrojo(p.uuid).withLock { try { CosmeticService.equip(p.uuid, e) } catch (_: Exception) { false } } // checks ownership itself
            publica {
                if (!v3) categoria[p.uuid] = e.trigger
                sale(p, v3, if (ok) null else false to "No tienes ese efecto.")
            }
        }
    }

    private fun quitar(p: ServerPlayerEntity, t: CosmeticTrigger?, v3: Boolean = false) {
        val tr = t ?: categoria[p.uuid] ?: CosmeticTrigger.KO
        val publica = alVolver(p, v3)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            cerrojo(p.uuid).withLock { try { CosmeticService.unequip(p.uuid, tr) } catch (_: Exception) { } }
            publica { sale(p, v3, null) }
        }
    }

    /**
     * How the answer of an equip/unequip is published on the server thread. v3 (`t3 equipar|quitar`): only if the
     * player made no newer navigation step meanwhile (Codex r1 #2: `t3 comprar` right after `t3 equipar` must not get
     * the list opened over its sc_revisa). Today's path (Codex r2 #5): the step is captured without moving it, so it
     * publishes exactly as before 2.2.0 unless the player made a newer step meanwhile (a `t3` step, or any command:
     * [comando]), whose screen it must not cover.
     */
    private fun alVolver(p: ServerPlayerEntity, v3: Boolean): (() -> Unit) -> Unit {
        if (!v3) {
            val n = paso(p.uuid)
            return { f -> luego(p, n, f) }
        }
        val n = navegar(p.uuid)
        return { f -> luego(p, n, f) }
    }

    /**
     * The player left the shop for another screen of /ranked menu: a list of the shop still being read off the server
     * thread must not open over it (Codex r1 #3). Only while the player's way into the shop was the v3 list: today's
     * path stays exactly as before 2.2.0.
     */
    fun deja(u: UUID) {
        if (vistas3.containsKey(u)) navegar(u)
    }

    /**
     * The quote, whole: every check of today, in today's order, and the voucher of today. It shows nothing; [comprar]
     * (today's dialog) and [t3Comprar] (sc_revisa) are its two outputs. [v3] only travels in the voucher, to know
     * which list the result goes back to.
     */
    private fun cotiza(p: ServerPlayerEntity, id: String?, v3: Boolean): Cotizacion {
        // a quote is a newer navigation step on both paths: a list still being read (today's or v3) must not open
        // over the dialog that follows (Codex r1 #3); every output of the quote navigates again on its own
        navegar(p.uuid)
        val e = efecto(id) ?: return Cotizacion(null, null, null, -1)
        if (!e.purchasable || !SccBridge.available || !ServiceLocator.config.cosmetics.enabled) {
            return Cotizacion(e, "La tienda de efectos no está disponible ahora mismo.", null, -1)
        }
        val token = (1..12).map { "abcdefghjkmnpqrstuvwxyz23456789"[azar.nextInt(31)] }.joinToString("")
        val vale = Vale(token, e.id, e.priceScc, System.currentTimeMillis() + VALE_MS, v3)
        vales[p.uuid] = vale
        return Cotizacion(e, null, vale, SccBridge.balance(p.uuid))
    }

    /** Buy: re-checks the effect, then the confirmation dialog with a one-time voucher bound to effect + price. */
    private fun comprar(p: ServerPlayerEntity, id: String?) {
        val q = cotiza(p, id, false)
        val e = q.e ?: return tienda(p, null)
        if (q.error != null) return tienda(p, false to q.error)
        val token = q.vale!!.token
        val saldo = q.saldo
        val fm = Fm(p)
        fm.set("sc_rk_cc_tok", token)
        fm.set("sc_rk_cc_item", Fm.id(e.icon, "minecraft:blaze_powder"))
        fm.set("sc_rk_cc_nbt", e.customModelData?.let { "[minecraft:custom_model_data=$it]" } ?: "-")
        fm.set("sc_rk_cc_l1", Fm.texto("${Fm.texto(e.displayName, 200)} · ${Fm.num(e.priceScc)} SCC", 284))
        fm.set("sc_rk_cc_l2", when {
            saldo < 0 -> "Saldo: no disponible"
            saldo >= e.priceScc -> "Saldo después: ${Fm.num(saldo - e.priceScc)} SCC"
            else -> "Te faltan ${Fm.num(e.priceScc - saldo)} SCC"
        })
        fm.set("sc_rk_cc_l3", "Se equipa nada más comprarlo")
        fm.abrir("sc_ranked_cosmeticos_confirmar")
    }

    /** Pays: spends the voucher once, re-checks price, then CosmeticService.purchase (atomic charge, refund on failure). */
    private fun pagar(p: ServerPlayerEntity, token: String?) {
        val u = p.uuid
        // 2.2.0 · v3, §8.3: a second click on a voucher this player has just spent gets silence (its result is on
        // screen or on its way). In front of today's checks; it never lets a payment through. Only v3 vouchers are
        // recorded (below), so today's answers never change; a v3 voucher stays silent even if the switch went off
        // meanwhile (Codex r3 #2: its sc_revisa is still on the client's screen).
        if (token != null && gastados.repetido(u, token)) return
        val usa = usaV3(p)
        val g = gastado[u]
        if (token != null && g != null && g.first == token && System.currentTimeMillis() - g.second < 3000) return // double click
        // Codex r3 #1: from here on the payment answers (but for the silent «another purchase» branch of today's path),
        // so it is a newer step: a Ranked list still being read must not open over its answer. The command mixin
        // leaves this command to us so that the silent returns above drop nothing.
        val v = vales[u]
        // only decides which list the result goes back to: the voucher's origin when the token is this player's
        // voucher, else the player's last way into the shop. Looked at before the voucher is taken.
        val deV3 = if (token != null && v != null && v.token == token) v.v3 else vistas3.containsKey(u)
        if (token == null || v == null || v.token != token || !vales.remove(u, v)) {
            adelanta(u)
            return sale(p, deV3, pago = true, aviso = false to "Esa compra ya no es válida.%n%No se te ha cobrado nada.")
        }
        gastado[u] = token to System.currentTimeMillis()
        if (deV3) gastados.gasta(u, token)
        if (System.currentTimeMillis() > v.hasta) {
            adelanta(u)
            return sale(p, deV3, pago = true, aviso = false to "La confirmación ha caducado.%n%No se te ha cobrado nada.")
        }
        val e = efecto(v.id)
        if (e == null || e.priceScc != v.precio) {
            adelanta(u)
            return sale(p, deV3, pago = true, aviso = false to "El precio ha cambiado.%n%No se te ha cobrado nada.")
        }
        if (!pagando.add(u)) {
            // Another purchase of this player is still running, so this voucher is a different one (cancelled dialog,
            // new quote, confirm). Today: silence. On v3 the dialog would stay on «Comprando…» and then show the
            // result of the other purchase as if it were this one: say so. Nothing was charged for this voucher.
            // A v3 voucher (sc_revisa on screen) is always answered, even if the switch went off meanwhile (Codex r2
            // #2): `sale` then picks today's list or just closes.
            if (deV3 || TiendaV3.v3Ahora(deV3, usa, Fm.tieneFancyMenu(p))) {
                adelanta(u)
                sale(p, deV3, pago = true, aviso = false to "Hay otra compra en curso.%n%Esta no se ha cobrado: espera a que termine.")
            }
            return
        }
        adelanta(u) // the purchase runs: its result (published by `sale` when it arrives) is what the player waits for
        val m0 = propio(u) // 2.3.30 · a newer shop screen of the player's own (another quote) is not covered (Codex cierre 27)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            var puesto = false
            val r = try {
                cerrojo(u).withLock {
                    val res = try { CosmeticService.purchase(u, e) } catch (ex: Exception) {
                        CobbleRankedMod.logger.error("[RankedMenu] cosmetic purchase failed: ${ex.message}", ex); PurchaseResult.Unavailable
                    }
                    if (res is PurchaseResult.Success) puesto = try { CosmeticService.equip(u, e) } catch (_: Exception) { false }
                    res
                }
            } finally { pagando.remove(u) }
            ServiceLocator.server?.execute {
                if (p.isRemoved) return@execute
                categoria[u] = e.trigger
                vistas3[u]?.let { it.categoria = TRIGGERS.indexOfFirst { t -> t.first == e.trigger }.coerceAtLeast(0) }
                val nombre = Fm.texto(e.displayName, 200)
                // the path is decided when the answer arrives (the switch may have changed meanwhile)
                val aviso = when (r) {
                    is PurchaseResult.Success -> true to ("Has comprado $nombre por ${Fm.num(e.priceScc)} SCC.%n%" +
                        if (puesto) "Ya lo llevas puesto." else "No se pudo equipar: pulsa Equipar.")
                    is PurchaseResult.AlreadyOwned -> true to "Ya tenías $nombre.%n%No se te ha cobrado nada."
                    is PurchaseResult.Insufficient -> false to "No tienes SCC suficientes.%n%Cuesta ${Fm.num(r.price)} SCC. No se te ha cobrado nada."
                    is PurchaseResult.Unavailable -> false to "La tienda de efectos no está disponible ahora mismo.%n%No se te ha cobrado nada."
                    is PurchaseResult.Failed -> false to (if (r.refunded) "No se pudo guardar la compra.%n%Te hemos devuelto los ${Fm.num(r.price)} SCC."
                        else "No se pudo guardar la compra.%n%Avisa al staff: se te cobraron ${Fm.num(r.price)} SCC.")
                }
                if (propio(u) != m0) return@execute avisoEnChat(p, aviso)
                sale(p, deV3, pago = true, aviso = aviso)
            }
        }
    }

    // ================================================================ 2.2.0 · PokéNav v3 shop (sc_t3_ranked)

    /**
     * `usaV3` (§6.2): this mod's switch, a FancyMenu client and a screen set that has the three screens. It does not
     * ask for today's screens.
     */
    fun usaV3(p: ServerPlayerEntity): Boolean =
        Fm.fancy(p) && Tienda3.usa(tienda3.activa(), p.commandTags, TiendaV3.PANTALLA, Tienda3.REVISA, Tienda3.AVISO)

    /** The client has the three v3 screens, whatever the switch says (Codex r3 #2: payments of a v3 dialog). */
    private fun pantallasV3(p: ServerPlayerEntity): Boolean =
        Fm.fancy(p) && Tienda3.usa(true, p.commandTags, TiendaV3.PANTALLA, Tienda3.REVISA, Tienda3.AVISO)

    /**
     * `/ranked menu …` from a client that cannot show today's screens (Fm.tieneFancyMenu false). The v3 path asks
     * only for its own screens (§6.2): such a client gets the v3 list for the entry command, its `t3` commands and
     * the payment of sc_revisa. Any other command cannot have come from a screen it has: false, and the caller opens
     * the chest as before 2.2.0. With the switch off, a payment still reaches [pagar] (Codex r3 #2: a repeated click
     * on a spent v3 voucher must get its silence, not a chest over the result); entry and `t3` commands get the chest.
     */
    fun soloV3(p: ServerPlayerEntity, args: List<String>): Boolean {
        val a = args.map { it.lowercase() }
        val pago = a.getOrNull(0) == "cosmeticos" && a.getOrNull(1) == "pagar"
        if (!TiendaV3.atiendeSinHoy(usaV3(p), pantallasV3(p), a)) return false
        if (!ServiceLocator.permissionService.hasPermission(p, com.gashi.cobbleranked.integration.permission.Permissions.Player.USE)) {
            // Codex r4: the permission went away between the quote and the payment. The caller would answer by chat
            // only and leave sc_revisa on «Comprando…»: a payment gets the error window instead (it answers, so it is
            // a newer step). Nothing is bought and the voucher is not touched.
            if (!TiendaV3.avisaSinPermiso(a)) return false
            adelanta(p.uuid)
            Fm(p).aviso(false, TiendaV3.SIN_PERMISO, Tienda3.VACIO)
            return true
        }
        when {
            a[0] == "t3" -> t3(p, args.drop(1))
            pago -> pagar(p, args.getOrNull(2))
            else -> t3(p, emptyList())
        }
        return true
    }

    /**
     * `/ranked menu t3 …`: everything a v3 screen sends. `t3` · `t3 <cat> <page>` (cat 0 Al debilitar, 1 Al
     * ganar, 2 Al transformar, 3 Al empezar; page base 1) · `t3 filtro` · `t3 volver` · `t3 comprar <id>` (quote) ·
     * `t3 equipar <id>` · `t3 quitar <cat>`. Without `usaV3` (switch turned off mid-session) it opens today's list
     * and quotes nothing.
     */
    fun t3(p: ServerPlayerEntity, args: List<String>) {
        val u = p.uuid
        if (!usaV3(p)) return sale(p, false, null)
        val sub = args.getOrNull(0)?.lowercase() ?: ""
        val dato = args.getOrNull(1) ?: ""
        if (sub.isEmpty()) vistas3[u] = Tienda3.Vista() // the way in: first category, first page, no filter
        val v = vistas3.computeIfAbsent(u) { Tienda3.Vista() }
        when (sub) {
            "" -> pinta3(p, null)
            "comprar" -> t3Comprar(p, dato)
            "equipar" -> equipar(p, dato, true)
            "quitar" -> quitar(p, TRIGGERS[TiendaV3.categoria(dato)].first, true)
            "filtro" -> {
                v.filtro = !v.filtro
                v.pagina = 1
                pinta3(p, null)
            }
            "volver" -> {
                vales.remove(u) // «Cancelar»: the quote on screen is gone
                pinta3(p, null)
            }
            else -> {
                val cat = TiendaV3.categoria(sub)
                if (cat != v.categoria) v.pagina = 1
                v.categoria = cat
                if (args.size > 1) v.pagina = Tienda3.numero(dato)
                pinta3(p, null)
            }
        }
    }

    /**
     * Where a result of the shop goes, decided at the moment of answering. v3 (quoted there and still on, or a client
     * with only the v3 screens): the v3 list repainted, with the notice over it. Otherwise today's list, exactly
     * today's call. A client left with neither list (only the v3 screens and v3 went off): the notice alone, which
     * just closes, or the screen closed. [pago]: the notice answers a payment (Codex r5): it is published even when
     * a command of another plugin or mod came in while the list was read (see [luego]).
     */
    private fun sale(p: ServerPlayerEntity, deV3: Boolean, aviso: Pair<Boolean, String>?, pago: Boolean = false) {
        // 2.3.24 · a match step waits on the player: no shop screen over it, a notice goes to the chat (Codex cierre 21)
        if (RankedMenu.enPartida(p.uuid)) { aviso?.let { avisoEnChat(p, it) }; return }
        val hoy = Fm.tieneFancyMenu(p)
        if (TiendaV3.v3Ahora(deV3, usaV3(p), hoy)) return pinta3(p, aviso, pago)
        vistas3.remove(p.uuid)
        when {
            hoy -> tienda(p, aviso, pago)
            aviso != null -> Fm(p).aviso(aviso.first, aviso.second.split("%n%"), Tienda3.VACIO)
            else -> Fm(p).cerrar()
        }
    }

    /**
     * Sends the v3 list as the player's view says (category, page, filter) and opens it, or a notice over it. Two
     * steps, as today's list: own and equipped effects are read off the server thread, everything is published on it,
     * and a newer navigation step of the player drops this one. [pago]: the notice answers a payment (Codex r5): only a
     * newer step of Ranked's own drops it (see [luego]).
     */
    private fun pinta3(p: ServerPlayerEntity, aviso: Pair<Boolean, String>?, pago: Boolean = false) {
        val n = navegar(p.uuid)
        val m = propio(p.uuid)
        val cfg = ServiceLocator.config.cosmetics
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val propios = try { CosmeticService.availableToEquip(p.uuid) } catch (_: Exception) { emptySet() }
            val puestos = try { ServiceLocator.cosmeticRepository.findEquipped(p.uuid) } catch (_: Exception) { emptySet() }
            luego(p, n, pago && aviso != null, m, aviso) {
                val u = p.uuid
                // the switch may have gone off while the effects were read: never open a list that is off
                if (!usaV3(p)) return@luego sale(p, false, aviso, pago)
                val fm = Fm(p)
                val v = vistas3.computeIfAbsent(u) { Tienda3.Vista() }
                v.categoria = v.categoria.coerceIn(0, TRIGGERS.size - 1)
                val todos = if (cfg.enabled) cfg.byTrigger(TRIGGERS[v.categoria].first) else emptyList()
                val saldo = SccBridge.balance(u)
                val abierta = SccBridge.available
                val lista = todos.map { it to estado3(it, propios, puestos, saldo, abierta, v.categoria) }
                    // «Puedo comprarlo» is a filter of the view, applied before paging; the purchase checks again
                    .filter { !v.filtro || it.second.comprable() }
                val pg = Tienda3.pagina(lista.size, Tienda3.Variante.REJILLA.porPagina, v.pagina)
                v.pagina = pg.pagina()
                val c = Tienda3.Cabecera()
                c.sub = TiendaV3.sub(v.categoria, todos.size)
                c.saldo = if (saldo < 0) null else TiendaV3.MONEDA.precio(saldo.toLong())
                c.pagina = pg
                c.antCmd = if (pg.pagina() > 1) "${TiendaV3.BASE} ${v.categoria} ${pg.pagina() - 1}" else null
                c.sigCmd = if (pg.pagina() < pg.paginas()) "${TiendaV3.BASE} ${v.categoria} ${pg.pagina() + 1}" else null
                c.pestanas = TiendaV3.pestanas(v.categoria)
                c.filtro = v.filtro
                c.filtroCmd = "${TiendaV3.BASE} filtro"
                val tarjetas = ArrayList<Tienda3.Tarjeta>()
                for (i in pg.desde() until pg.hasta()) {
                    val (e, est) = lista[i]
                    val t = TiendaV3.tarjeta(est)
                    t.obj = Fm.id(e.icon, "minecraft:blaze_powder")
                    t.nbt = e.customModelData?.let { "[minecraft:custom_model_data=$it]" }
                    tarjetas.add(t)
                }
                Tienda3.lista(fm.envio(), TiendaV3.PREFIJO, Tienda3.Variante.REJILLA, c, tarjetas)
                if (aviso != null) fm.aviso(aviso.first, aviso.second.split("%n%"), TiendaV3.PANTALLA)
                else fm.abrir(TiendaV3.PANTALLA)
            }
        }
    }

    /** One effect as today's card reads it ([tienda]): same sources, same order of states. */
    private fun estado3(e: CosmeticEffect, propios: Set<String>, puestos: Set<String>, saldo: Int, abierta: Boolean, cat: Int) =
        TiendaV3.Estado(Fm.id(e.id, "-"), Fm.texto(e.displayName, 400), Fm.texto(e.lore.joinToString(" "), 400), e.priceScc,
            saldo, e.id in propios || e.priceScc <= 0, e.id in puestos, e.purchasable, abierta, cat)

    /** `t3 comprar <id>`: today's quote, shown in sc_revisa. The list is not repainted under the dialog. */
    private fun t3Comprar(p: ServerPlayerEntity, id: String) {
        val u = p.uuid
        val q = cotiza(p, id, true)
        val e = q.e ?: return pinta3(p, false to "Ese efecto ya no está en la tienda.")
        if (q.error != null) return pinta3(p, false to q.error)
        val vale = q.vale!!
        // a list still being read off the server thread must not open over the dialog: this is a newer step
        navegar(u)
        val r = TiendaV3.revisa(Fm.texto(e.displayName, 200), e.priceScc, q.saldo, vale.token)
        r.obj = Fm.id(e.icon, "minecraft:blaze_powder")
        r.nbt = e.customModelData?.let { "[minecraft:custom_model_data=$it]" }
        // today the quote is issued without looking at the balance; a dialog that shows no payment command (balance
        // known to be short) must not leave a voucher that could still be paid
        if (r.okCmd == null) vales.remove(u, vale)
        try {
            Tienda3.revisa(Fm(p).envio(), r)
        } catch (x: RuntimeException) {
            // the dialog could not be published whole: it stays closed, the quote is dropped and the player is told
            vales.remove(u, vale)
            CobbleRankedMod.logger.warn("[RankedMenu] sc_revisa de ${p.name.string}: ${x.message}")
            pinta3(p, false to "No se ha podido abrir la compra.%n%Inténtalo de nuevo.")
        }
    }

    // ================================================================ casual missions

    fun misiones(p: ServerPlayerEntity, a: List<String>, args: List<String>) {
        if (a.getOrNull(1) == "reclamar") return reclamar(p, args.getOrNull(2))
        val antes = vistaMision[p.uuid] ?: ("diarias" to 0)
        val tab = when (a.getOrNull(1)) { "diarias" -> "diarias"; "semanales" -> "semanales"; else -> antes.first }
        val pag = a.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 99) ?: if (a.getOrNull(1) == null) antes.second else 0
        vistaMision[p.uuid] = tab to pag
        pintarMisiones(p, null)
    }

    private fun pintarMisiones(p: ServerPlayerEntity, aviso: Pair<Boolean, String>?, desde: Long? = null) {
        val n = desde ?: navegar(p.uuid)
        val cfg = ServiceLocator.config.missions
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val progreso: Map<String, PlayerMission>? = if (!cfg.enabled) emptyMap() else try {
                ServiceLocator.missionService.getAllProgress(p.uuid).associateBy { it.missionId }
            } catch (e: Exception) { null }
            luego(p, n, false, 0L, aviso) { // 2.3.28 · the mission claim's answer reaches the chat during a match
                val fm = Fm(p)
                if (progreso == null) {
                    aviso?.let { avisoEnChat(p, it) } // 2.3.29 · the claim already ran: its answer is not lost
                    return@luego fm.aviso(false, "No se han podido cargar las misiones. Prueba otra vez.", "sc_ranked_casual")
                }
                val (tab, pedida) = vistaMision[p.uuid] ?: ("diarias" to 0)
                val lista: List<Pair<String, MissionDefinition>> = if (!cfg.enabled) emptyList()
                    else if (tab == "semanales") cfg.resolvedWeeklyMissions().map { "weekly_${it.id}" to it }
                    else cfg.resolvedDailyMissions().map { "daily_${it.id}" to it }
                val np = ((lista.size + POR_MISIONES - 1) / POR_MISIONES).coerceAtLeast(1)
                val pag = pedida.coerceIn(0, np - 1)
                vistaMision[p.uuid] = tab to pag
                fm.set("sc_rk_m_tab", tab)
                fm.set("sc_rk_m_vacio", if (!cfg.enabled) "off" else if (lista.isEmpty()) "1" else "0")
                val mapa = HashMap<String, String>()
                var listas = 0
                for ((id, _) in lista) {
                    val pr = progreso[id]
                    if (pr != null && pr.completed && !pr.claimed) listas++
                }
                fm.set("sc_rk_m_listas", if (listas == 1) "1 por reclamar" else "$listas por reclamar")
                for (k in 0 until POR_MISIONES) {
                    val c = "sc_rk_m${k}_"
                    val par = lista.getOrNull(pag * POR_MISIONES + k)
                    fm.set(c + "hay", par != null)
                    if (par == null) continue
                    val (id, m) = par
                    val pr = progreso[id]
                    val actual = (pr?.progress ?: 0).coerceAtLeast(0)
                    val objetivo = m.targetValue.coerceAtLeast(1)
                    val est = when { pr?.claimed == true -> "hecha"; pr?.completed == true -> "lista"; else -> "curso" }
                    fm.set(c + "nombre", Fm.texto(m.displayName, 250, true))
                    fm.set(c + "desc", Fm.texto(m.description.joinToString(" "), 250))
                    fm.set(c + "est", est)
                    fm.set(c + "txt", if (est == "curso") "${Fm.num(minOf(actual, objetivo))} / ${Fm.num(objetivo)}" else if (est == "lista") "¡Completada!" else "Reclamada")
                    val w = if (est != "curso") CANAL_MISION else if (actual <= 0) 0 else maxOf(10, CANAL_MISION * minOf(actual, objetivo) / objetivo)
                    fm.set(c + "w", w.toString())
                    if (est == "lista") {
                        val v = (1..10).map { "abcdefghjkmnpqrstuvwxyz23456789"[azar.nextInt(31)] }.joinToString("")
                        mapa[v] = id
                        fm.set(c + "tok", v)
                    }
                }
                valesMision[p.uuid] = mapa
                fm.set("sc_rk_m_varias", np > 1)
                fm.set("sc_rk_m_pagtxt", "${pag + 1}/$np")
                fm.set("sc_rk_m_ant", ((pag - 1 + np) % np).toString())
                fm.set("sc_rk_m_sig", ((pag + 1) % np).toString())
                if (aviso != null) fm.aviso(aviso.first, aviso.second.split("%n%"), "sc_ranked_misiones")
                else fm.abrir("sc_ranked_misiones")
            }
        }
    }

    /** Claim: the voucher names the mission; MissionService claims it conditionally (once) and runs its rewards. */
    private fun reclamar(p: ServerPlayerEntity, token: String?) {
        val id = token?.let { valesMision[p.uuid]?.get(it) } ?: return pintarMisiones(p, null)
        valesMision.computeIfPresent(p.uuid) { _, m -> m - token }
        if (!reclamando.add(p.uuid)) return
        val n0 = navegar(p.uuid) // 2.3.30 · the click is the step its answer belongs to (Codex cierre 27)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val ok = try { ServiceLocator.missionService.claimMissionReward(p, id) } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] mission claim failed: ${e.message}", e); false
            } finally { reclamando.remove(p.uuid) }
            ServiceLocator.server?.execute {
                if (!p.isRemoved) pintarMisiones(p, if (ok) true to "Recompensa de la misión reclamada." else false to "Esa misión no se puede reclamar ahora.", n0)
            }
        }
    }
}
