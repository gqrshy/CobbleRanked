package com.gashi.cobbleranked.presentation.fancymenu

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.withLock

/**
 * 2.1.12 · An SCCosmetics cosmetic (`cosmetics admin grant|grantOffline <player> <id>`) as the PokéNav shows it: the
 * real item the wardrobe uses (base item + custom_model_data) and its display name. Read only from SCCosmetics'
 * own config files on this server (`config/SCCosmetics/`): the mod keeps its catalogue in a hot-swappable module
 * classloader with no public catalogue API, so the files are the stable source.
 *
 * Mirrors SCCosmetics `CosmeticCatalog.loadOne` + `CatalogOverrides.apply`:
 *  - base item: legacy `leather_horse_armor` on a wearable (hat, bag, wings, balloon, walking stick) counts as `auto`;
 *    `auto`/none → the type's default (heart_of_the_sea; leather piece for chest/leggings/boots; netherite_sword for
 *    tools; paper for sprays), a `bigHead` balloon → player_head, a tool → [ToolBaseDetector] keyword guess; an
 *    explicit material → that item, or heart_of_the_sea if it does not exist;
 *  - CMD: the .conf `customModelData` only if > 0 (0/-1 = automatic), else `cmd_registry.conf` `"<type>/<id>"=N`;
 *  - name: the .conf `displayName` (id if none), replaced by a non-blank `overrides.conf`
 *    `cosmetics.<folder>.<id>.displayName`.
 *
 * Threading (Codex 2.1.12): [info] NEVER touches the disk; it answers from an in-memory snapshot of the whole
 * catalogue. The snapshot is built by [asegurar] (blocking: call it only off the server thread, e.g. inside the
 * menu's Dispatchers.IO blocks) or refreshed in the background by [info] when it is older than [TTL_MS].
 */
internal class CosmeticoSc(
    private val base: Path,
    /** Does this item id exist in the registry? (injectable for tests; the live one asks Registries.ITEM). */
    private val existe: (String) -> Boolean,
) {
    data class Info(val item: String, val cmd: Int?, val nombre: String)

    private class Foto(val datos: Map<String, Info>, val hecha: Long)

    @Volatile private var foto: Foto? = null
    private val refrescando = AtomicBoolean(false)

    /** From memory only. null = unknown id or no snapshot yet (a background refresh is started when needed). */
    fun info(id: String): Info? {
        val f = foto
        if (f == null || System.currentTimeMillis() - f.hecha > TTL_MS) refrescarEnSegundoPlano()
        return f?.datos?.get(id)
    }

    /** 2.3.19 · ONE catalogue load at a time; waiters suspend on it (no thread held) and then find the fresh snapshot. */
    private val carga = kotlinx.coroutines.sync.Mutex()

    private fun fresca(): Boolean = foto?.let { System.currentTimeMillis() - it.hecha <= TTL_MS } == true

    /** Suspending: builds the snapshot if missing or stale (the disk read runs on Dispatchers.IO). */
    suspend fun asegurarSuspendido() {
        if (fresca()) return
        carga.withLock {
            if (fresca()) return
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { foto = Foto(leerTodo(), System.currentTimeMillis()) } catch (_: Exception) {}
            }
        }
    }

    /** Blocking form of [asegurarSuspendido], tests only (2.3.20): the menus suspend on the load and the background
     *  refresh blocks only its own [HILO] thread, so no Dispatchers.IO thread is ever parked waiting for it. */
    fun asegurar() {
        if (fresca()) return
        kotlinx.coroutines.runBlocking { asegurarSuspendido() }
    }

    private fun refrescarEnSegundoPlano() {
        if (!refrescando.compareAndSet(false, true)) return
        try {
            HILO.execute {
                // 2.3.20 · the same suspended, locked load as the menus; only this dedicated thread blocks on it
                try { kotlinx.coroutines.runBlocking { asegurarSuspendido() } } finally { refrescando.set(false) }
            }
        } catch (_: Exception) { refrescando.set(false) }
    }

    private fun leerTodo(): Map<String, Info> {
        val registro = registro()
        val nombres = nombresOverrides()
        val out = HashMap<String, Info>()
        val dir = base.resolve("cosmetics")
        for (t in TIPOS) {
            val d = dir.resolve(t.carpeta)
            if (!Files.isDirectory(d)) continue
            Files.list(d).use { s ->
                s.filter { it.fileName.toString().endsWith(".conf") }.forEach { f ->
                    val id = f.fileName.toString().removeSuffix(".conf")
                    if (!ID.matches(id) || out.containsKey(id)) return@forEach
                    try { out[id] = definir(t, id, Files.readString(f), registro, nombres) } catch (_: Exception) {}
                }
            }
        }
        return out
    }

    private fun definir(t: Tipo, id: String, txt: String, registro: Map<String, Int>, nombres: Map<String, String>): Info {
        var mat = MATERIAL.find(txt)?.groupValues?.get(1)?.trim()
        if (mat != null) {
            val norm = mat.lowercase().removePrefix("minecraft:")
            if (norm == "leather_horse_armor" && t.inerte) mat = null
        }
        val item = if (mat.isNullOrBlank() || mat.equals("auto", ignoreCase = true)) {
            var b = t.defecto
            if (t.clave == "balloon" && BIGHEAD.containsMatchIn(txt)) b = "minecraft:player_head"
            if (t.clave == "tool") ToolBaseDetector.detect(id)?.let { b = resolver(it) }
            b
        } else resolver(mat)
        val explicito = CMD_CONF.find(txt)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val cmd = if (explicito > 0) explicito else registro["${t.clave}/$id"]
        val nombre = nombres["${t.carpeta}/$id"]
            ?: DISPLAY.find(txt)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: id
        return Info(item, cmd, nombre)
    }

    /** SCCosmetics `resolveItem`: «x» → «minecraft:x» (lower-cased), unknown → heart_of_the_sea. */
    private fun resolver(idLike: String): String {
        val n = if (idLike.contains(':')) idLike else "minecraft:" + idLike.lowercase()
        return if (n != "minecraft:air" && existe(n)) n else "minecraft:heart_of_the_sea"
    }

    /** cmd_registry.conf → «type/id» → CMD. */
    private fun registro(): Map<String, Int> {
        val f = base.resolve("cmd_registry.conf")
        if (!Files.isRegularFile(f)) return emptyMap()
        val m = HashMap<String, Int>()
        Files.readAllLines(f).forEach { l -> REG.find(l)?.let { m.putIfAbsent(it.groupValues[1], it.groupValues[2].toInt()) } }
        return m
    }

    /** overrides.conf → «folder/id» → non-blank displayName under `cosmetics { <folder> { <id> { … } } }`. */
    private fun nombresOverrides(): Map<String, String> {
        val f = base.resolve("overrides.conf")
        if (!Files.isRegularFile(f)) return emptyMap()
        val m = HashMap<String, String>()
        val pila = ArrayList<String>()
        for (crudo in Files.readAllLines(f)) {
            val l = crudo.substringBefore(" #").trim()
            if (l.isEmpty() || l.startsWith("#") || l.startsWith("//")) continue
            val abre = BLOQUE.find(l)?.takeIf { it.range.first == 0 }
            when {
                abre != null && l.endsWith("}") -> {
                    // one-line block «"id" { displayName = "x" }»
                    val k = abre.groupValues[1].ifEmpty { abre.groupValues[2] }
                    if (pila.size == 2 && pila[0] == "cosmetics") DISPLAY_OV.find(l)?.let {
                        if (it.groupValues[1].isNotBlank()) m["${pila[1]}/$k"] = it.groupValues[1]
                    }
                }
                abre != null -> pila += abre.groupValues[1].ifEmpty { abre.groupValues[2] }
                l == "}" -> if (pila.isNotEmpty()) pila.removeAt(pila.size - 1)
                pila.size == 3 && pila[0] == "cosmetics" -> DISPLAY_OV.matchEntire(l)?.let {
                    val v = it.groupValues[1]
                    if (v.isNotBlank()) m["${pila[1]}/${pila[2]}"] = v
                }
            }
        }
        return m
    }

    private class Tipo(val carpeta: String, val clave: String, val defecto: String, val inerte: Boolean)

    companion object {
        const val TTL_MS = 5 * 60_000L
        private val HILO = Executors.newSingleThreadExecutor { r -> Thread(r, "cobbleranked-cosmeticos").apply { isDaemon = true } }
        private val ID = Regex("[a-z0-9_]{1,96}")
        private val DISPLAY = Regex("(?m)^\\s*displayName\\s*=\\s*\"(.*)\"\\s*$")
        private val DISPLAY_OV = Regex("\"?displayName\"?\\s*[=:]\\s*\"(.*)\"")
        private val MATERIAL = Regex("(?m)^\\s*material\\s*=\\s*\"?([A-Za-z0-9_:]+)\"?\\s*$")
        private val CMD_CONF = Regex("(?m)^\\s*customModelData\\s*=\\s*(-?\\d{1,9})\\s*$")
        private val BIGHEAD = Regex("(?m)^\\s*bigHead\\s*=\\s*true\\s*$")
        private val REG = Regex("^\\s*\"([a-z_]+/[a-z0-9_]+)\"\\s*=\\s*(\\d{1,9})\\s*$")
        private val BLOQUE = Regex("(?:\"([^\"]+)\"|([A-Za-z0-9_.-]+))\\s*[=:]?\\s*\\{")
        /** CosmeticType: folder, key (registry prefix), default base, wearable with the legacy leather alias. */
        private val TIPOS = listOf(
            Tipo("hats", "hat", "minecraft:heart_of_the_sea", true),
            Tipo("bags", "bag", "minecraft:heart_of_the_sea", true),
            Tipo("wings", "wings", "minecraft:heart_of_the_sea", true),
            Tipo("chest", "chest", "minecraft:leather_chestplate", false),
            Tipo("leggings", "leggings", "minecraft:leather_leggings", false),
            Tipo("boots", "boots", "minecraft:leather_boots", false),
            Tipo("balloons", "balloon", "minecraft:heart_of_the_sea", true),
            Tipo("walking_sticks", "wstick", "minecraft:heart_of_the_sea", true),
            Tipo("tools", "tool", "minecraft:netherite_sword", false),
            Tipo("sprays", "spray", "minecraft:paper", false),
        )

        /** The live server's catalogue (`config/SCCosmetics`). */
        val vivo: CosmeticoSc by lazy {
            CosmeticoSc(net.fabricmc.loader.api.FabricLoader.getInstance().configDir.resolve("SCCosmetics")) { id ->
                try {
                    net.minecraft.util.Identifier.tryParse(id)?.let { net.minecraft.registry.Registries.ITEM.containsId(it) } ?: false
                } catch (_: Throwable) { false }
            }
        }
    }
}

/** Copy of SCCosmetics `ToolBaseDetector` (2.39): tool id keyword → functional base item. */
internal object ToolBaseDetector {
    private val MAP = listOf(
        "fishing_rod" to "fishing_rod", "fishing" to "fishing_rod", "crossbow" to "crossbow", "trident" to "trident",
        "shield" to "shield", "pickaxe" to "netherite_pickaxe", "shovel" to "netherite_shovel", "hoe" to "netherite_hoe",
        "hammer" to "mace", "mace" to "mace", "axe" to "netherite_axe", "bow" to "bow", "scythe" to "netherite_sword",
        "spear" to "netherite_sword", "sword" to "netherite_sword", "drill" to "netherite_pickaxe",
        "slayer" to "netherite_sword", "dagger" to "netherite_sword", "blade" to "netherite_sword",
        "staff" to "netherite_sword", "katana" to "netherite_sword", "saber" to "netherite_sword",
        "sabre" to "netherite_sword", "club" to "netherite_sword", "hands" to "netherite_sword", "hand" to "netherite_sword",
    )
    private val TOKEN_ONLY = setOf("hoe", "hand", "hands")

    fun detect(id: String?): String? {
        if (id == null) return null
        val lc = id.lowercase()
        val us = lc.lastIndexOf('_')
        if (us >= 0 && us + 1 < lc.length) matchIn(lc.substring(us + 1))?.let { return it }
        return matchIn(lc)
    }

    private fun matchIn(s: String): String? {
        for ((kw, item) in MAP) {
            val hit = if (kw in TOKEN_ONLY) containsToken(s, kw) else s.contains(kw)
            if (hit) return item
        }
        return null
    }

    private fun containsToken(lc: String, kw: String) =
        lc == kw || lc.startsWith(kw + "_") || lc.endsWith("_$kw") || lc.contains("_${kw}_")
}
