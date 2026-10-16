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

    private data class Vale(val token: String, val id: String, val precio: Int, val hasta: Long)

    private val vales = ConcurrentHashMap<UUID, Vale>()
    private val gastado = ConcurrentHashMap<UUID, Pair<String, Long>>()
    private val pagando = ConcurrentHashMap.newKeySet<UUID>()
    private val categoria = ConcurrentHashMap<UUID, CosmeticTrigger>()
    private val paginaCos = ConcurrentHashMap<UUID, Int>()
    private val valesMision = ConcurrentHashMap<UUID, Map<String, String>>()
    private val reclamando = ConcurrentHashMap.newKeySet<UUID>()
    private val vistaMision = ConcurrentHashMap<UUID, Pair<String, Int>>()
    private val nav = ConcurrentHashMap<UUID, AtomicLong>()
    /** Per player: purchase, equip and unequip never interleave (Codex review: two effects of one trigger equipped). */
    private val cerrojos = ConcurrentHashMap<UUID, Mutex>()
    private fun cerrojo(u: UUID) = cerrojos.computeIfAbsent(u) { Mutex() }

    fun olvidar(u: UUID) {
        vales.remove(u); gastado.remove(u); categoria.remove(u); paginaCos.remove(u); valesMision.remove(u)
        vistaMision.remove(u); nav.remove(u); cerrojos.remove(u)
    }

    private fun navegar(u: UUID): Long = nav.computeIfAbsent(u) { AtomicLong() }.incrementAndGet()
    private fun luego(p: ServerPlayerEntity, n: Long, f: () -> Unit) {
        ServiceLocator.server?.execute { if (!p.isRemoved && nav[p.uuid]?.get() == n) f() }
    }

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

    /** Plain /ranked and /casual open the screens for players who used them here and whose client has FancyMenu. */
    fun usaPantallas(p: ServerPlayerEntity): Boolean = conocido(p.uuid) && Fm.tieneFancyMenu(p)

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
        when (a.getOrNull(1)) {
            "equipar" -> equipar(p, args.getOrNull(2))
            "quitar" -> quitar(p, trigger(a.getOrNull(2)))
            "comprar" -> comprar(p, args.getOrNull(2))
            "pagar" -> pagar(p, args.getOrNull(2))
            else -> {
                trigger(a.getOrNull(1))?.let { categoria[p.uuid] = it; paginaCos[p.uuid] = 0 }
                a.getOrNull(2)?.toIntOrNull()?.let { paginaCos[p.uuid] = it.coerceIn(0, 99) }
                tienda(p, null)
            }
        }
    }

    /** Pushes the shop (own effects and equipped ones are read off the server thread) and opens it, or a notice. */
    private fun tienda(p: ServerPlayerEntity, aviso: Pair<Boolean, String>?) {
        val n = navegar(p.uuid)
        val cfg = ServiceLocator.config.cosmetics
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val propios = try { CosmeticService.availableToEquip(p.uuid) } catch (_: Exception) { emptySet() }
            val puestos = try { ServiceLocator.cosmeticRepository.findEquipped(p.uuid) } catch (_: Exception) { emptySet() }
            luego(p, n) {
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
                fm.set("sc_rk_c_ant", ((pag - 1 + np) % np).toString())
                fm.set("sc_rk_c_sig", ((pag + 1) % np).toString())
                if (aviso != null) fm.aviso(aviso.first, aviso.second.split("%n%"), "sc_ranked_cosmeticos")
                else fm.abrir("sc_ranked_cosmeticos")
            }
        }
    }

    private fun efecto(id: String?): CosmeticEffect? = id?.let { ServiceLocator.config.cosmetics.byId(it) }

    private fun equipar(p: ServerPlayerEntity, id: String?) {
        val e = efecto(id) ?: return tienda(p, null)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val ok = cerrojo(p.uuid).withLock { try { CosmeticService.equip(p.uuid, e) } catch (_: Exception) { false } } // checks ownership itself
            ServiceLocator.server?.execute {
                if (p.isRemoved) return@execute
                categoria[p.uuid] = e.trigger
                tienda(p, if (ok) null else false to "No tienes ese efecto.")
            }
        }
    }

    private fun quitar(p: ServerPlayerEntity, t: CosmeticTrigger?) {
        val tr = t ?: categoria[p.uuid] ?: CosmeticTrigger.KO
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            cerrojo(p.uuid).withLock { try { CosmeticService.unequip(p.uuid, tr) } catch (_: Exception) { } }
            ServiceLocator.server?.execute { if (!p.isRemoved) tienda(p, null) }
        }
    }

    /** Buy: re-checks the effect, then the confirmation dialog with a one-time voucher bound to effect + price. */
    private fun comprar(p: ServerPlayerEntity, id: String?) {
        val e = efecto(id) ?: return tienda(p, null)
        if (!e.purchasable || !SccBridge.available || !ServiceLocator.config.cosmetics.enabled) {
            return tienda(p, false to "La tienda de efectos no está disponible ahora mismo.")
        }
        val token = (1..12).map { "abcdefghjkmnpqrstuvwxyz23456789"[azar.nextInt(31)] }.joinToString("")
        vales[p.uuid] = Vale(token, e.id, e.priceScc, System.currentTimeMillis() + VALE_MS)
        val saldo = SccBridge.balance(p.uuid)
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
        val g = gastado[u]
        if (token != null && g != null && g.first == token && System.currentTimeMillis() - g.second < 3000) return // double click
        val v = vales[u]
        if (token == null || v == null || v.token != token || !vales.remove(u, v)) {
            return tienda(p, false to "Esa compra ya no es válida.%n%No se te ha cobrado nada.")
        }
        gastado[u] = token to System.currentTimeMillis()
        if (System.currentTimeMillis() > v.hasta) return tienda(p, false to "La confirmación ha caducado.%n%No se te ha cobrado nada.")
        val e = efecto(v.id)
        if (e == null || e.priceScc != v.precio) return tienda(p, false to "El precio ha cambiado.%n%No se te ha cobrado nada.")
        if (!pagando.add(u)) return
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
                val nombre = Fm.texto(e.displayName, 200)
                tienda(p, when (r) {
                    is PurchaseResult.Success -> true to ("Has comprado $nombre por ${Fm.num(e.priceScc)} SCC.%n%" +
                        if (puesto) "Ya lo llevas puesto." else "No se pudo equipar: pulsa Equipar.")
                    is PurchaseResult.AlreadyOwned -> true to "Ya tenías $nombre.%n%No se te ha cobrado nada."
                    is PurchaseResult.Insufficient -> false to "No tienes SCC suficientes.%n%Cuesta ${Fm.num(r.price)} SCC. No se te ha cobrado nada."
                    is PurchaseResult.Unavailable -> false to "La tienda de efectos no está disponible ahora mismo.%n%No se te ha cobrado nada."
                    is PurchaseResult.Failed -> false to (if (r.refunded) "No se pudo guardar la compra.%n%Te hemos devuelto los ${Fm.num(r.price)} SCC."
                        else "No se pudo guardar la compra.%n%Avisa al staff: se te cobraron ${Fm.num(r.price)} SCC.")
                })
            }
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

    private fun pintarMisiones(p: ServerPlayerEntity, aviso: Pair<Boolean, String>?) {
        val n = navegar(p.uuid)
        val cfg = ServiceLocator.config.missions
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val progreso: Map<String, PlayerMission>? = if (!cfg.enabled) emptyMap() else try {
                ServiceLocator.missionService.getAllProgress(p.uuid).associateBy { it.missionId }
            } catch (e: Exception) { null }
            luego(p, n) {
                val fm = Fm(p)
                if (progreso == null) return@luego fm.aviso(false, "No se han podido cargar las misiones. Prueba otra vez.", "sc_ranked_casual")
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
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val ok = try { ServiceLocator.missionService.claimMissionReward(p, id) } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] mission claim failed: ${e.message}", e); false
            } finally { reclamando.remove(p.uuid) }
            ServiceLocator.server?.execute {
                if (!p.isRemoved) pintarMisiones(p, if (ok) true to "Recompensa de la misión reclamada." else false to "Esa misión no se puede reclamar ahora.")
            }
        }
    }
}
