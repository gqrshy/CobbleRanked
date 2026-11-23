package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.integration.buzon.BuzonPuente
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.component.type.NbtComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.nbt.NbtCompound
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.TypedActionResult
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.3.0 · Ranked prizes in the network Buzón (Felix 23-11: many Season 4 winners never opened /ranked to claim).
 *
 * The ticket is a POINTER, never the prize: a paper whose `custom_data.sc_ranked_premio` holds the `pending_rewards`
 * id. The row stays the truth. Right-click → [RewardManager.claimReward] with the owner inside the atomic UPDATE, so a
 * copied, duplicated or traded ticket can neither pay twice nor pay someone else. /ranked keeps working; a ticket for a
 * row claimed there is just dead (removed on use with «ya se cobró»).
 *
 * Only the production payout servers send or redeem tickets ([WinTradeGuard.esServidorDePago]): Pruebas shares the
 * `cobbleranked` database and runs its own economy, so a prize redeemed there would land in the wrong economy.
 * Sending is idempotent: Buzón clave `ranked:<rewardId>` (unique ref, INSERT IGNORE, rows are kept after delivery), so
 * distribution, the join re-send and the admin command can all call it safely.
 */
object BilletePremio {

    const val MARCA = "sc_ranked_premio"
    const val MARCA_EMISION = "sc_ranked_emision"

    /** Automatic tickets (distribution and join) only for these seasons and later (Felix 23-11: Season 4 onwards). */
    const val DESDE_TEMPORADA = 4

    /** Claves already handed to the Buzón this boot (avoids a journal write per join for the same ticket). */
    private val enviados = ConcurrentHashMap.newKeySet<String>()

    /** Players with a ticket claim in flight (a second click waits for the first). */
    private val cobrando = ConcurrentHashMap.newKeySet<UUID>()

    /** Buzón clave per ISSUE of a row: created_at is kept on re-queue, so only a reset + requeue (a new prize with the
     *  same id) gets a new ticket instead of being blocked by the old delivered one. */
    fun clave(rewardId: String, creado: Long) = "ranked:$rewardId@$creado"

    /** Test rows (`/rankedadmin buzon prueba`): harmless tellraw only, so they may be sent and redeemed on Pruebas too. */
    const val PREFIJO_PRUEBA = "prueba_"

    private fun permitido(rewardId: String) = WinTradeGuard.esServidorDePago() || rewardId.startsWith(PREFIJO_PRUEBA)

    // ------------------------------------------------------------------ text (pure, tested)

    /** «Season 4» → 4; anything else → null. */
    fun numeroTemporada(season: String?): Int? =
        season?.let { Regex("""(?i)^\s*season\s+(\d{1,4})\s*$""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

    fun cuentaAutomatica(r: PendingReward): Boolean =
        !r.claimed && (r.rewardType == "season" || r.rewardType == "rank") &&
            (numeroTemporada(r.seasonName) ?: 0) >= DESDE_TEMPORADA

    fun titulo(r: PendingReward): String {
        val t = r.seasonName.ifBlank { "Ranked" }
        return when (r.rewardType) {
            "season" -> {
                val fmt = r.id.removePrefix("season_").substringBefore('_').uppercase(Locale.ROOT)
                val modo = when (fmt) { "SINGLES" -> "Individual"; "DOUBLES" -> "Dobles"; "TRIPLES" -> "Triples"; else -> null }
                "Premio ranked · $t" + (modo?.let { " · $it" } ?: "")
            }
            "rank" -> "Premio de rango · $t"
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

    /** What the stored commands give, one line each, in Spanish. Unknown commands are not listed. */
    fun lineasPremio(commands: List<String>): List<String> {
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
            Regex("""(?i)givefragment\s+megashard\s+(\d+)""").find(c)?.let { out += "${it.groupValues[1]}× Fragmento de megapiedra"; continue }
            if (Regex("""(?i)^cosmetics\s""").containsMatchIn(c)) { out += "Cosmético exclusivo"; continue }
            if (Regex("""(?i)permission\s+set\s+sc\.titulo""").containsMatchIn(c)) { out += "Título exclusivo"; continue }
        }
        return out.distinct().ifEmpty { listOf("Premio de la temporada") }
    }

    // ------------------------------------------------------------------ item

    fun crear(r: PendingReward): ItemStack {
        val s = ItemStack(Items.PAPER)
        val t = NbtCompound()
        t.putString(MARCA, r.id)
        t.putLong(MARCA_EMISION, r.createdAt)
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(t))
        s.set(DataComponentTypes.MAX_STACK_SIZE, 1)
        s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        s.set(DataComponentTypes.CUSTOM_NAME, Text.literal(titulo(r)).styled { it.withColor(0xF2C94C).withItalic(false).withBold(true) })
        val lore = mutableListOf<Text>()
        lore += Text.literal("Contiene:").styled { it.withColor(0xAAAAAA).withItalic(false) }
        lineasPremio(r.commands).forEach { l -> lore += Text.literal(" • $l").styled { it.withColor(0xFFFFFF).withItalic(false) } }
        lore += Text.empty()
        lore += Text.literal("Clic derecho para cobrarlo").styled { it.withColor(0x55FF55).withItalic(false) }
        lore += Text.literal("Solo vale para su dueño").styled { it.withColor(0x777777).withItalic(false) }
        s.set(DataComponentTypes.LORE, LoreComponent(lore))
        return s
    }

    /** The reward id a ticket points to, or null when [s] is not a ticket. */
    fun idDe(s: ItemStack): String? {
        if (s.isEmpty) return null
        val data = s.get(DataComponentTypes.CUSTOM_DATA) ?: return null
        val nbt = data.copyNbt()
        return if (nbt.contains(MARCA)) nbt.getString(MARCA).takeIf { it.isNotBlank() } else null
    }

    /** The row issue (created_at) a ticket was made for, or null on a ticket without it. */
    fun emisionDe(s: ItemStack): Long? {
        val nbt = s.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt() ?: return null
        return if (nbt.contains(MARCA_EMISION)) nbt.getLong(MARCA_EMISION) else null
    }

    // ------------------------------------------------------------------ sending

    /** One ticket store at a time, ~5 per tick at most: each store writes the Buzón journal to disk. */
    private val ritmo = kotlinx.coroutines.sync.Mutex()

    /**
     * Server thread. Stores the ticket of [r] in its owner's Buzón. True = journaled now or earlier this boot.
     * Callers decide eligibility; this only refuses off the payout servers and rows already claimed.
     */
    fun guardar(r: PendingReward): Boolean {
        if (r.claimed || !permitido(r.id)) return false
        val k = clave(r.id, r.createdAt)
        if (k in enviados) return true
        val ok = BuzonPuente.guardar(r.uuid, crear(r), k)
        if (ok) {
            enviados += k
            CobbleRankedMod.logger.info("[Buzon] ticket for ${r.id} stored for ${r.uuid}")
        }
        return ok
    }

    /** After a row is queued (distribution, rank-up): read it back (the persisted commands) and send its ticket. */
    suspend fun trasEncolar(rewardId: String) {
        if (!WinTradeGuard.esServidorDePago() || !BuzonPuente.disponible()) return
        val r = try { ServiceLocator.rewardRepository.findById(rewardId) } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Buzon] could not read $rewardId to send its ticket (retried at the owner's next join): ${e.message}")
            null
        } ?: return
        if (!cuentaAutomatica(r)) return
        val server = ServiceLocator.server ?: return
        ritmo.withLock {
            server.execute { try { guardar(r) } catch (e: Exception) { CobbleRankedMod.logger.warn("[Buzon] ticket for $rewardId failed: ${e.message}") } }
            kotlinx.coroutines.delay(10)
        }
    }

    /**
     * Startup (payout servers): re-send (idempotent) every unclaimed row of the seasons that count, covering a crash
     * between row and ticket. At startup nobody is online, so the Buzón's online badge count is never bumped by a
     * duplicate that INSERT IGNORE drops (Codex cierre). 5 per server task, one task per tick.
     */
    suspend fun conciliarAlArrancar() {
        if (!WinTradeGuard.esServidorDePago() || !BuzonPuente.disponible()) return
        val actual = try { ServiceLocator.seasonRepository.findHistory(100).mapNotNull { it.name } } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[Buzon] startup reconcile skipped: ${e.message}"); return
        }
        val temporadas = actual.filter { (numeroTemporada(it) ?: 0) >= DESDE_TEMPORADA }
        val filas = temporadas.flatMap { t ->
            try { ServiceLocator.rewardRepository.findUnclaimedBySeason(t) } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[Buzon] startup reconcile: could not read $t: ${e.message}"); emptyList()
            }
        }.filter { cuentaAutomatica(it) }
        var ok = 0
        for (lote in filas.chunked(5)) {
            val hecho = kotlinx.coroutines.CompletableDeferred<Unit>()
            val server = ServiceLocator.server ?: return
            server.execute {
                try {
                    // an owner already online is left for the next start: the Buzón bumps an online badge even when
                    // INSERT IGNORE drops a duplicate
                    lote.forEach { r -> if (server.playerManager.getPlayer(r.uuid) == null && (try { guardar(r) } catch (_: Exception) { false })) ok++ }
                } finally { hecho.complete(Unit) }
            }
            hecho.await()
            kotlinx.coroutines.delay(50)
        }
        CobbleRankedMod.logger.info("[Buzon] startup reconcile: ${filas.size} unclaimed rows of $temporadas, $ok tickets in the Buzón (new or already there)")
    }

    // ------------------------------------------------------------------ redeeming

    fun registrar() {
        UseItemCallback.EVENT.register { player, world, hand ->
            val stack = player.getStackInHand(hand)
            val id = idDe(stack) ?: return@register TypedActionResult.pass(stack)
            if (world.isClient || player !is ServerPlayerEntity) return@register TypedActionResult.pass(stack)
            usar(player, id, emisionDe(stack))
            TypedActionResult.fail(stack)
        }
    }

    private fun aviso(p: ServerPlayerEntity, ok: Boolean, msg: String) {
        if (p.isRemoved) return
        p.sendMessage(Text.literal("✉ ").styled { it.withColor(0xF2C94C) }
            .append(Text.literal(msg).styled { it.withColor(if (ok) 0x55FF55 else 0xFF7777) }))
    }

    /** Removes ONE ticket pointing to [id] from the player's inventory (server thread). */
    private fun quitar(p: ServerPlayerEntity, id: String) {
        val inv = p.inventory
        for (i in 0 until inv.size()) {
            val s = inv.getStack(i)
            if (idDe(s) == id) { s.decrement(1); inv.markDirty(); return }
        }
    }

    /** Tag `sc_ranked_incompleto` on the ticket(s) of [id]: proof of a partial delivery, never removed by a re-click. */
    private const val MARCA_INCOMPLETO = "sc_ranked_incompleto"

    private fun marcarIncompleto(p: ServerPlayerEntity, id: String) {
        val inv = p.inventory
        for (i in 0 until inv.size()) {
            val s = inv.getStack(i)
            if (idDe(s) != id) continue
            val nbt = s.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt() ?: NbtCompound()
            nbt.putBoolean(MARCA_INCOMPLETO, true)
            s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt))
            s.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Premio a medias · enséñalo al staff").styled { it.withColor(0xFF7777).withItalic(false).withBold(true) })
        }
        inv.markDirty()
        CobbleRankedMod.logger.error("[Buzon] ticket $id of ${p.name.string} (${p.uuid}) marked INCOMPLETE: see the DELIVERY INCOMPLETE line above")
    }

    private fun esIncompleto(p: ServerPlayerEntity, id: String): Boolean {
        val inv = p.inventory
        for (i in 0 until inv.size()) {
            val s = inv.getStack(i)
            if (idDe(s) == id && s.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt()?.getBoolean(MARCA_INCOMPLETO) == true) return true
        }
        return false
    }

    private fun usar(p: ServerPlayerEntity, id: String, emision: Long?) {
        if (!permitido(id)) {
            aviso(p, false, "Este premio se cobra en Kanto o Kalos.")
            return
        }
        if (!cobrando.add(p.uuid)) return
        ServiceLocator.modScope.launch {
            try {
                val pagado = ServiceLocator.rewardManager.claimReward(p, id, avisar = false, emision = emision, alEntregar = { entero ->
                    // server thread, after the commands ran. A partial delivery keeps the ticket as proof for staff
                    // (the log line «DELIVERY INCOMPLETE» names the commands that did not run).
                    if (entero) { quitar(p, id); aviso(p, true, "¡Premio cobrado!") }
                    else { marcarIncompleto(p, id); aviso(p, false, "Parte del premio no se pudo entregar. Guarda este billete y avisa al staff.") }
                })
                if (!pagado) {
                    val r = ServiceLocator.rewardRepository.findById(id)
                    ServiceLocator.server?.execute {
                        when {
                            esIncompleto(p, id) -> aviso(p, false, "Este billete quedó a medias: enséñaselo al staff.")
                            r == null -> { quitar(p, id); aviso(p, false, "Este premio ya no existe.") }
                            r.uuid != p.uuid -> aviso(p, false, "Este premio es de otro jugador.")
                            emision != null && r.createdAt != emision -> { quitar(p, id); aviso(p, false, "Este billete es de un premio anterior que ya no vale.") }
                            r.claimed -> { quitar(p, id); aviso(p, false, "Este premio ya se cobró.") }
                            else -> aviso(p, false, "No se pudo cobrar ahora. Prueba otra vez en un momento.")
                        }
                    }
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[Buzon] ticket $id of ${p.name.string}: claim failed, ticket kept: ${e.message}")
                ServiceLocator.server?.execute { aviso(p, false, "No se pudo cobrar ahora. Prueba otra vez en un momento.") }
            } finally {
                cobrando.remove(p.uuid)
            }
        }
    }
}
