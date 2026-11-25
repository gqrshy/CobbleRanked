package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.integration.buzon.BuzonPuente
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.component.type.NbtComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.nbt.NbtCompound
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.TypedActionResult
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 2.3.0 · Ranked prizes in the network Buzón (Felix 23-11: many Season 4 winners never opened /ranked to claim).
 *
 * The ticket is a POINTER, never the prize: a banner-pattern sheet (2.3.20; was paper) whose custom_data holds the `pending_rewards` id, the row's issue
 * (`created_at`) and a fingerprint of its commands. The row stays the truth. Right-click → [RewardManager.claimReward]
 * with owner, issue and fingerprint inside the atomic compare-and-set, so a copied, duplicated, traded or outdated
 * ticket can neither pay twice, pay someone else, nor pay a prize different from the one it shows. /ranked keeps
 * working; a ticket for a row claimed there is just dead (removed on use with «ya se cobró»).
 *
 * Only the production payout servers send or redeem tickets ([WinTradeGuard.esServidorDePago]): Pruebas shares the
 * `cobbleranked` database and runs its own economy. Each row has ONE send in flight: re-read off-thread right before
 * storing (only its current pending issue goes on), then ONE queue drained at most [POR_TICK] per tick
 * (each store writes the Buzón journal to disk) and only while the owner is OFFLINE: the Buzón bumps an online player's
 * badge even when its INSERT IGNORE drops a duplicate, so an online owner's tickets wait until he disconnects.
 * Buzón clave = `ranked:<id>@<created_at>#<fingerprint>` (unique ref, INSERT IGNORE, rows kept after delivery).
 */
object BilletePremio {

    const val MARCA = "sc_ranked_premio"
    const val MARCA_EMISION = "sc_ranked_emision"
    const val MARCA_HUELLA = "sc_ranked_huella"
    private const val MARCA_INCOMPLETO = "sc_ranked_incompleto"

    /** Automatic tickets (distribution and startup) only for these seasons and later (Felix 23-11: Season 4 onwards). */
    const val DESDE_TEMPORADA = 4

    /** Test rows (`/rankedadmin buzon prueba`): harmless tellraw only, so they may be sent and redeemed on Pruebas too. */
    const val PREFIJO_PRUEBA = "prueba_"

    private const val POR_TICK = 3

    /** Claves already handed to the Buzón this boot. */
    private val enviados = ConcurrentHashMap.newKeySet<String>()

    /**
     * Row ids with a send in flight (being re-read, in [cola] or in [aplazados]): ONE per row. The value says a new
     * request came while it was in flight: when that cycle ends (stored or dropped) the row is read again, so a prize
     * that changed and came back while an older read was in flight is never lost.
     */
    private val enVuelo = ConcurrentHashMap<String, Vuelo>()

    /**
     * [manual] = the cycle in flight serves an admin send (no season filter). [repetir]: 0 none, [REPITE_AUTO] only
     * automatic requests came meanwhile (the repeat keeps the season filter), [REPITE_MANUAL] an admin send came.
     */
    private data class Vuelo(val manual: Boolean, val repetir: Int = 0)
    private const val REPITE_AUTO = 1
    private const val REPITE_MANUAL = 2

    /** Rows just re-read and still the current pending issue: stored by the tick. */
    private val cola = ConcurrentLinkedQueue<PendingReward>()

    /** Tickets of owners who were online when their turn came: re-read and re-queued when they disconnect. */
    private val aplazados = ConcurrentHashMap<UUID, MutableList<PendingReward>>()

    /** Re-reads run one at a time (a big admin send never floods the pool). */
    private val lectura = kotlinx.coroutines.sync.Mutex()
    private const val REINTENTOS = 10
    private const val ESPERA_REINTENTO_MS = 30_000L

    /** Players with a ticket claim in flight (a second click waits for the first). */
    private val cobrando = ConcurrentHashMap.newKeySet<UUID>()

    private fun permitido(rewardId: String) =
        if (EntregaPremios.esSobrante(rewardId)) EntregaPremios.cobrableAqui(rewardId)
        else WinTradeGuard.esServidorDePago() || rewardId.startsWith(PREFIJO_PRUEBA)

    // ------------------------------------------------------------------ pure helpers (tested)

    /**
     * Fingerprint of a row's command list: a re-queue that changes the prize changes it. Each command is prefixed by
     * its length, so ["a", "b"] and ["a\nb"] never share a fingerprint.
     */
    fun huella(commands: List<String>): String {
        val d = MessageDigest.getInstance("SHA-1").digest(commands.joinToString("") { "${it.length}:$it;" }.toByteArray(Charsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }

    fun clave(rewardId: String, creado: Long, huella: String) = "ranked:$rewardId@$creado#$huella"

    /** «Season 4» → 4; anything else → null. */
    fun numeroTemporada(season: String?): Int? =
        season?.let { Regex("""(?i)^\s*season\s+(\d{1,4})\s*$""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

    fun cuentaAutomatica(r: PendingReward): Boolean =
        !r.claimed && (r.rewardType == "season" || r.rewardType == "rank") &&
            (numeroTemporada(r.seasonName) ?: 0) >= DESDE_TEMPORADA

    /** 2.3.25 · The tier key of a rank row id (`rank_<tier>_<season>_<uuid>`), as /ranked reads it. */
    fun claveRango(r: PendingReward): String? {
        if (!r.id.startsWith("rank_")) return null
        val sin = r.id.removePrefix("rank_")
        val i = sin.indexOf("_${r.seasonName}_")
        return (if (i > 0) sin.substring(0, i) else sin.substringBefore("_")).takeIf { it.isNotBlank() }
    }

    /** The tier's display name (as /ranked shows it), or the raw key when the tier is no longer configured. */
    fun nombreRango(r: PendingReward): String? = claveRango(r)?.let { k ->
        try { com.gashi.cobbleranked.core.model.player.RankTier.entries.firstOrNull { it.name.equals(k, true) }?.displayName } catch (_: Throwable) { null } ?: k
    }

    fun titulo(r: PendingReward): String {
        val t = r.seasonName.ifBlank { "Ranked" }
        return when (r.rewardType) {
            "season" -> {
                val fmt = r.id.removePrefix("season_").substringBefore('_').uppercase(Locale.ROOT)
                val modo = when (fmt) { "SINGLES" -> "Individual"; "DOUBLES" -> "Dobles"; "TRIPLES" -> "Triples"; else -> null }
                "Premio ranked · $t" + (modo?.let { " · $it" } ?: "")
            }
            "rank" -> "Premio de rango" + (nombreRango(r)?.let { " $it" } ?: "") + " · $t"
            else -> "Premio ranked · $t"
        }
    }

    private fun miles(n: Long): String = String.format(Locale.ROOT, "%,d", n).replace(',', '.')

    private fun nombreLlave(k: String): String {
        val base = k.lowercase(Locale.ROOT).removePrefix("llave_").replace('_', ' ').trim()
        if (base.isEmpty()) return "Llave"
        return "Llave " + base.split(' ').joinToString(" ") { w ->
            if (w.length <= 1) w.uppercase(Locale.ROOT) else w.replaceFirstChar { it.titlecase(Locale.ROOT) }
        }
    }

    /**
     * What the stored commands give, one line each, in Spanish. Unknown commands are not listed. Retired commands are
     * described by their replacement, the one the claim runs ([ComandosRetirados]).
     */
    fun lineasPremio(commands: List<String>): List<String> =
        reconocidas(commands.map(ComandosRetirados::actual)).ifEmpty { listOf("Premio de la temporada") }

    /**
     * A rank entry of rewards.yaml after ranked_rework.py: «scdk unavez {player} ranked_<tier> <first> || <later>»:
     * SCDiariasKits runs [primera] the first time the account reaches that rank and [despues] after; [resto] (the other
     * commands of the list, e.g. an exclusive cosmetic) always run. Shared with RankedMenu (one parser).
     */
    class UnaVez(val clave: String, val primera: List<String>, val despues: List<String>, val resto: List<String>)

    fun unaVez(cmds: List<String>): UnaVez? {
        val i = cmds.indexOfFirst { val t = it.trim().removePrefix("/").split(Regex("\\s+")); t.size >= 5 && t[0].equals("scdk", true) && t[1].equals("unavez", true) }
        if (i < 0) return null
        val t = cmds[i].trim().removePrefix("/").split(Regex("\\s+"), limit = 5)
        val partes = t[4].split(Regex("\\s*\\|\\|\\s*"), limit = 2)
        fun lista(x: String?) = x?.split(Regex("\\s*;\\s*"))?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return UnaVez(t[3].lowercase(Locale.ROOT), lista(partes[0]), lista(partes.getOrNull(1)), cmds.filterIndexed { k, _ -> k != i })
    }

    /** One block of the ticket text: an optional condition and what it gives. */
    data class Seccion(val condicion: String?, val lineas: List<String>)

    /** The ticket text: a «scdk unavez» prize shows its first-time and repeat lists apart (only one of them is paid). */
    fun seccionesPremio(commands: List<String>): List<Seccion> {
        // same top-level swap as the claim (each stored command, before running it)
        val uv = unaVez(commands.map(ComandosRetirados::actual)) ?: return listOf(Seccion(null, lineasPremio(commands)))
        val out = mutableListOf<Seccion>()
        reconocidas(uv.resto).takeIf { it.isNotEmpty() }?.let { out += Seccion(null, it) }
        out += Seccion("Si nunca has cobrado el premio de este rango:", reconocidas(uv.primera).ifEmpty { listOf("Premio especial") })
        out += Seccion("Si ya lo cobraste antes:", reconocidas(uv.despues).ifEmpty {
            listOf(if (uv.despues.isEmpty()) "Sin premio al repetirlo" else "Premio especial") })
        return out
    }

    /**
     * One line per stored command, from the same descriptor as /ranked and the PokéNav (PremioRk: the Pokémon of a
     * pokegive, each cosmetic by its own name, every amount); a command it does not know falls back to the older
     * patterns (sccvinculado, titles) and otherwise shows its own command word. No merging of equal lines: two prizes
     * stay two lines. Cosmetic names need [com.gashi.cobbleranked.presentation.fancymenu.PremioRk.precargar] first (IO).
     */
    private fun reconocidas(commands: List<String>): List<String> = commands.mapNotNull { c ->
        val p = com.gashi.cobbleranked.presentation.fancymenu.PremioRk.de(c) ?: return@mapNotNull null
        if (p.conocido) p.corto() else patronesAntiguos(listOf(c)).firstOrNull() ?: p.corto()
    }

    private fun patronesAntiguos(commands: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (raw in commands.flatMap { it.split(" ; ", "||") }) {
            val c = raw.trim().removePrefix("/")
            Regex("""(?i)\b(?:economy|eco)\s+give\s+\S+\s+(\d+)""").find(c)?.let { out += "${miles(it.groupValues[1].toLong())} ₽"; continue }
            Regex("""(?i)crates\s+key\s+give\s+\S+\s+(\S+)\s+(\d+)""").find(c)?.let {
                out += "${it.groupValues[2]}× ${nombreLlave(it.groupValues[1])}"; continue
            }
            Regex("""(?i)ruleta\s+add\s+\S+\s+(\d+)""").find(c)?.let {
                val n = it.groupValues[1].toInt()
                out += if (n == 1) "1 tirada de la ruleta" else "$n tiradas de la ruleta"; continue
            }
            Regex("""(?i)admineconomy\s+add\s+(scc|sccvinculado|token)\s+\S+\s+(\d+)""").find(c)?.let {
                out += "${miles(it.groupValues[2].toLong())} " + when (it.groupValues[1].lowercase(Locale.ROOT)) { "token" -> "Tokens"; "sccvinculado" -> "SCC vinculados"; else -> "SCC" }; continue
            }
            Regex("""(?i)givefragment\s+megashard\s+(\d+)""").find(c)?.let { out += "${it.groupValues[1]}× Fragmento de megapiedra"; continue }
            if (Regex("""(?i)^cosmetics\s""").containsMatchIn(c)) { out += "Cosmético exclusivo"; continue }
            if (Regex("""(?i)permission\s+set\s+sc\.titulo""").containsMatchIn(c)) { out += "Título exclusivo"; continue }
        }
        return out.distinct()
    }

    // ------------------------------------------------------------------ item

    fun crear(r: PendingReward): ItemStack {
        // 2.3.20 · a banner pattern, not paper: no crafting recipe takes it (paper made rockets, maps and books eat
        // the ticket), the loom never consumes it and it has no use action; its pattern line is hidden
        val s = ItemStack(Items.GLOBE_BANNER_PATTERN)
        s.set(DataComponentTypes.HIDE_ADDITIONAL_TOOLTIP, net.minecraft.util.Unit.INSTANCE)
        val t = NbtCompound()
        t.putString(MARCA, r.id)
        t.putLong(MARCA_EMISION, r.createdAt)
        t.putString(MARCA_HUELLA, huella(r.commands))
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(t))
        s.set(DataComponentTypes.MAX_STACK_SIZE, 1)
        s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        s.set(DataComponentTypes.CUSTOM_NAME, Text.literal(titulo(r)).styled { it.withColor(0xF2C94C).withItalic(false).withBold(true) })
        val lore = mutableListOf<Text>()
        lore += Text.literal("Contiene:").styled { it.withColor(0xAAAAAA).withItalic(false) }
        for (sec in seccionesPremio(r.commands)) {
            sec.condicion?.let { c -> lore += Text.literal(c).styled { it.withColor(0xF2C94C).withItalic(false) } }
            sec.lineas.forEach { l -> lore += Text.literal(" • $l").styled { it.withColor(0xFFFFFF).withItalic(false) } }
        }
        lore += Text.empty()
        lore += Text.literal("Clic derecho para cobrarlo").styled { it.withColor(0x55FF55).withItalic(false) }
        lore += Text.literal("Solo vale para su dueño").styled { it.withColor(0x777777).withItalic(false) }
        s.set(DataComponentTypes.LORE, LoreComponent(lore))
        return s
    }

    private fun nbtDe(s: ItemStack): NbtCompound? = if (s.isEmpty) null else s.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt()

    /** The reward id a ticket points to, or null when [s] is not a ticket. */
    fun idDe(s: ItemStack): String? {
        val nbt = nbtDe(s) ?: return null
        return if (nbt.contains(MARCA)) nbt.getString(MARCA).takeIf { it.isNotBlank() } else null
    }

    /** What exactly a ticket points to: row id, issue and fingerprint (null parts on an older ticket). */
    data class Ref(val id: String, val emision: Long?, val huella: String?)

    fun refDe(s: ItemStack): Ref? {
        val nbt = nbtDe(s) ?: return null
        val id = if (nbt.contains(MARCA)) nbt.getString(MARCA).takeIf { it.isNotBlank() } else null
        id ?: return null
        return Ref(id, if (nbt.contains(MARCA_EMISION)) nbt.getLong(MARCA_EMISION) else null,
            if (nbt.contains(MARCA_HUELLA)) nbt.getString(MARCA_HUELLA) else null)
    }

    private fun incompleto(s: ItemStack) = nbtDe(s)?.getBoolean(MARCA_INCOMPLETO) == true

    // ------------------------------------------------------------------ sending (one queue)

    /**
     * Queues the ticket of [r]'s row (any thread). The row is re-read off the server thread right before storing, so
     * what gets stored is its CURRENT pending issue (never a prize already claimed in another region meanwhile).
     * False = not allowed here, claimed, already sent this boot, or a send of this row already in flight (that one
     * reads the row again when it ends).
     */
    fun encolar(r: PendingReward): Boolean {
        if (r.claimed || !permitido(r.id) || !BuzonPuente.disponible()) return false
        if (clave(r.id, r.createdAt, huella(r.commands)) in enviados) return false
        return iniciar(r.id, r.uuid, automatico = false)
    }

    /** True when describing [commands] needs the SCCosmetics catalogue (a cosmetic, or a retired command that becomes one). */
    fun tieneCosmetico(commands: List<String>): Boolean =
        commands.any { it.contains("cosmetics", ignoreCase = true) || ComandosRetirados.sustituto(it) != null }

    /** Queues the ticket of row [id] of [owner] by id (the read happens in the queue, with its retries). Any season. */
    fun encolarFila(id: String, owner: UUID): Boolean =
        permitido(id) && BuzonPuente.disponible() && iniciar(id, owner, automatico = false)

    /** Starts a send of row [id] or flags the one in flight. [automatico] = only seasons >= 4 (checked on the read). */
    private fun iniciar(id: String, uuid: UUID, automatico: Boolean): Boolean {
        var nuevo = false
        val modo = if (automatico) REPITE_AUTO else REPITE_MANUAL
        enVuelo.compute(id) { _, v -> if (v == null) { nuevo = true; Vuelo(manual = !automatico) } else v.copy(repetir = maxOf(v.repetir, modo)) }
        if (nuevo) releer(id, uuid, automatico)
        return nuevo
    }

    /**
     * Ends the in-flight cycle of [id]; if a request came meanwhile, the row is read again (new cycle). [servido] =
     * false when the cycle's read was discarded unused: an admin send it carried stays manual in the new cycle.
     */
    private fun terminar(id: String, uuid: UUID, servido: Boolean = true) {
        var otra: Vuelo? = null
        enVuelo.compute(id) { _, v ->
            if (v != null && v.repetir > 0) Vuelo(manual = v.repetir == REPITE_MANUAL || (v.manual && !servido)).also { otra = it }
            else null
        }
        otra?.let { releer(id, uuid, automatico = !it.manual) }
    }

    /** Mode of the cycle in flight for [id] (parked rows keep it): true = automatic (season filter). */
    private fun esAutomatico(id: String) = enVuelo[id]?.manual == false

    /**
     * Off-thread: reads the row and passes it to [cola] only if it is still pending, of [uuid], allowed here and its
     * current issue was not stored yet. DB down: 10 tries 30 s apart, then dropped (the prize stays in /ranked; the
     * next start re-sends seasons >= 4, an admin send any season). [automatico]: also only rows that [cuentaAutomatica]
     * (a cycle is automatic unless an admin send asked for that row).
     */
    private fun releer(id: String, uuid: UUID, automatico: Boolean) {
        ServiceLocator.modScope.launch {
            var leida: Result<PendingReward?> = Result.failure(IllegalStateException("not read"))
            for (intento in 1..REINTENTOS) {
                leida = lectura.withLock { runCatching { ServiceLocator.rewardRepository.findById(id) } }
                if (leida.isSuccess) break
                if (intento < REINTENTOS) kotlinx.coroutines.delay(ESPERA_REINTENTO_MS)
            }
            val ahora = leida.getOrElse { e ->
                CobbleRankedMod.logger.warn("[Buzon] ticket for $id not sent: row unreadable after $REINTENTOS tries (${e.message})")
                terminar(id, uuid); return@launch
            }
            if (ahora == null || ahora.claimed || ahora.uuid != uuid || !permitido(ahora.id) || (automatico && !cuentaAutomatica(ahora)) ||
                clave(ahora.id, ahora.createdAt, huella(ahora.commands)) in enviados) {
                terminar(id, uuid); return@launch
            }
            // cosmetic names for the ticket text (IO, here; one shared load), only when the prize has a cosmetic
            if (tieneCosmetico(ahora.commands)) com.gashi.cobbleranked.presentation.fancymenu.PremioRk.precargarSuspendido()
            cola.add(ahora)
        }
    }

    /** Server thread, from the tick: stores the ticket now. True = journaled (now or earlier this boot). */
    private fun guardar(r: PendingReward): Boolean {
        val k = clave(r.id, r.createdAt, huella(r.commands))
        if (k in enviados) return true
        val ok = BuzonPuente.guardar(r.uuid, crear(r), k)
        if (ok) {
            enviados += k
            CobbleRankedMod.logger.info("[Buzon] ticket for ${r.id} stored for ${r.uuid}")
        } else {
            CobbleRankedMod.logger.warn("[Buzon] ticket for ${r.id} NOT stored for ${r.uuid} (retried at the next start or admin send)")
        }
        return ok
    }

    private fun alTick(server: net.minecraft.server.MinecraftServer) {
        var n = 0
        while (n < POR_TICK) {
            val r = cola.poll() ?: return
            // a newer request came after this read (the prize may have changed): read the row again, store nothing now
            if ((enVuelo[r.id]?.repetir ?: 0) > 0) { terminar(r.id, r.uuid, servido = false); n++; continue }
            if (server.playerManager.getPlayer(r.uuid) != null && !r.id.startsWith(PREFIJO_PRUEBA)) {
                // still in flight: re-read when he disconnects
                aplazados.computeIfAbsent(r.uuid) { java.util.Collections.synchronizedList(mutableListOf()) }.add(r)
                n++
                continue
            }
            try { guardar(r) } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[Buzon] ticket for ${r.id} failed: ${e.message}")
            } finally { terminar(r.id, r.uuid) }
            n++
        }
    }

    /**
     * After a row of [owner] is queued (distribution, rank-up): its ticket goes through the same re-read (with its
     * retries) as every send, filtered there to the automatic seasons. Fire-and-forget: a distribution (even one run
     * under runBlocking by /rankedadmin season redistribute) never waits for it.
     */
    fun trasEncolar(rewardId: String, owner: UUID) {
        if (!WinTradeGuard.esServidorDePago() || !BuzonPuente.disponible()) return
        iniciar(rewardId, owner, automatico = true)
    }

    private suspend fun <T> conReintentos(leer: suspend () -> T): T {
        var ultimo: Exception? = null
        for (intento in 1..REINTENTOS) {
            try { return leer() } catch (e: Exception) { ultimo = e }
            if (intento < REINTENTOS) kotlinx.coroutines.delay(ESPERA_REINTENTO_MS)
        }
        throw ultimo ?: IllegalStateException("no read")
    }

    /** Startup (payout servers): queue (idempotent) every unclaimed row of the seasons that count. */
    suspend fun conciliarAlArrancar() {
        if (!WinTradeGuard.esServidorDePago() || !BuzonPuente.disponible()) return
        // every read retried (10 × 30 s, like a ticket's own re-read): a DB blip at boot must not skip the reconcile
        val temporadas = try { conReintentos { ServiceLocator.seasonRepository.findHistory(100).map { it.name } } } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Buzon] startup reconcile skipped after $REINTENTOS tries: ${e.message}"); return
        }.filter { (numeroTemporada(it) ?: 0) >= DESDE_TEMPORADA }
        var n = 0
        for (t in temporadas) {
            val filas = try { conReintentos { ServiceLocator.rewardRepository.findUnclaimedBySeason(t) } } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[Buzon] startup reconcile: could not read $t: ${e.message}"); null
            } ?: continue
            filas.filter { cuentaAutomatica(it) }.forEach { if (encolar(it)) n++ }
        }
        CobbleRankedMod.logger.info("[Buzon] startup reconcile: $n tickets queued for $temporadas (sent while their owners are offline)")
    }

    // ------------------------------------------------------------------ events

    fun registrar() {
        ServerTickEvents.END_SERVER_TICK.register { server -> if (cola.isNotEmpty()) alTick(server) }
        ServerPlayConnectionEvents.DISCONNECT.register { handler, server ->
            val u = handler.player.uuid
            // next tick: the player is out of the list by then; the tick re-checks anyway
            // parked rows are re-read (their current issue goes on, a claimed one is dropped)
            server.execute { aplazados.remove(u)?.let { l -> synchronized(l) { l.toList() }.forEach { releer(it.id, it.uuid, esAutomatico(it.id)) } } }
        }
        UseItemCallback.EVENT.register { player, world, hand ->
            val stack = player.getStackInHand(hand)
            val ref = refDe(stack) ?: return@register TypedActionResult.pass(stack)
            if (world.isClient || player !is ServerPlayerEntity || player.isSpectator) return@register TypedActionResult.pass(stack)
            usar(player, ref)
            TypedActionResult.fail(stack)
        }
    }

    // ------------------------------------------------------------------ redeeming

    private fun aviso(p: ServerPlayerEntity, ok: Boolean, msg: String) {
        if (p.isRemoved) return
        p.sendMessage(Text.literal("✉ ").styled { it.withColor(0xF2C94C) }
            .append(Text.literal(msg).styled { it.withColor(if (ok) 0x55FF55 else 0xFF7777) }))
    }

    /** Removes ONE ticket matching [ref] exactly (id, issue, fingerprint), never one marked incomplete. Server thread. */
    private fun quitar(p: ServerPlayerEntity, ref: Ref) {
        val inv = p.inventory
        for (i in 0 until inv.size()) {
            val s = inv.getStack(i)
            if (refDe(s) == ref && !incompleto(s)) { s.decrement(1); inv.markDirty(); return }
        }
    }

    /** Marks the ticket(s) matching [ref]: proof of a partial delivery, never removed by a later click. */
    private fun marcarIncompleto(p: ServerPlayerEntity, ref: Ref) {
        val inv = p.inventory
        for (i in 0 until inv.size()) {
            val s = inv.getStack(i)
            if (refDe(s) != ref) continue
            val nbt = nbtDe(s) ?: NbtCompound()
            nbt.putBoolean(MARCA_INCOMPLETO, true)
            s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt))
            s.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Premio a medias · enséñalo al staff").styled { it.withColor(0xFF7777).withItalic(false).withBold(true) })
        }
        inv.markDirty()
        CobbleRankedMod.logger.error("[Buzon] ticket ${ref.id} of ${p.name.string} (${p.uuid}) marked INCOMPLETE: see the DELIVERY INCOMPLETE line above")
    }

    private fun tieneIncompleto(p: ServerPlayerEntity, ref: Ref): Boolean {
        val inv = p.inventory
        for (i in 0 until inv.size()) {
            val s = inv.getStack(i)
            if (refDe(s) == ref && incompleto(s)) return true
        }
        return false
    }

    private fun usar(p: ServerPlayerEntity, ref: Ref) {
        if (!permitido(ref.id)) {
            aviso(p, false, "Este premio se cobra en Kanto o Kalos.")
            return
        }
        if (ref.emision == null || ref.huella == null) {
            aviso(p, false, "Billete antiguo: cobra este premio desde /ranked.")
            return
        }
        if (tieneIncompleto(p, ref)) {
            aviso(p, false, "Este billete quedó a medias: enséñaselo al staff.")
            return
        }
        if (!cobrando.add(p.uuid)) return
        ServiceLocator.modScope.launch {
            try {
                val pagado = ServiceLocator.rewardManager.claimReward(p, ref.id, avisar = false, emision = ref.emision, huella = ref.huella,
                    alEntregar = { entero ->
                        // server thread, after the commands ran. A partial delivery keeps the ticket as proof for staff
                        // (the log line «DELIVERY INCOMPLETE» names the commands that did not run).
                        if (entero) { quitar(p, ref); aviso(p, true, "¡Premio cobrado!") }
                        else { marcarIncompleto(p, ref); aviso(p, false, "Parte del premio no se pudo entregar. Guarda este billete y avisa al staff.") }
                    })
                if (!pagado) {
                    val r = ServiceLocator.rewardRepository.findById(ref.id)
                    ServiceLocator.server?.execute {
                        when {
                            r == null -> { quitar(p, ref); aviso(p, false, "Este premio ya no existe.") }
                            r.uuid != p.uuid -> aviso(p, false, "Este premio es de otro jugador.")
                            // created_at only moves forward: a reset issue never comes back → the ticket is dead
                            ref.emision != null && r.createdAt != ref.emision ->
                                { quitar(p, ref); aviso(p, false, "Este billete es de un premio anterior y ya no vale.") }
                            // the prize changed (re-queue with other commands): the ticket is KEPT, it becomes valid
                            // again if the prize returns to what it shows; the current prize has its own ticket
                            !r.claimed && ref.huella != null && huella(r.commands) != ref.huella ->
                                aviso(p, false, "Este premio ha cambiado: usa su billete nuevo o cóbralo desde /ranked.")
                            r.claimed -> { quitar(p, ref); aviso(p, false, "Este premio ya se cobró.") }
                            else -> aviso(p, false, "No se pudo cobrar ahora. Prueba otra vez en un momento.")
                        }
                    }
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[Buzon] ticket ${ref.id} of ${p.name.string}: claim failed, ticket kept: ${e.message}")
                ServiceLocator.server?.execute { aviso(p, false, "No se pudo cobrar ahora. Prueba otra vez en un momento.") }
            } finally {
                cobrando.remove(p.uuid)
            }
        }
    }
}
