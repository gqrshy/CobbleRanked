package com.gashi.cobbleranked.presentation.fancymenu

import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import net.minecraft.registry.Registries
import net.minecraft.util.Identifier
import java.util.Locale

/**
 * 2.1.8 · One reward command of rewards.yaml turned into what the PokéNav shows (Felix 19-10, NORMAS-MENUS rule 12:
 * «ver lo que vas a conseguir», never «Premio especial»): the real item (agreed icons: ₽ relic coin, tokens gold
 * nugget, SCC coin, keys tripwire hook with glint), the Pokémon in 3D, and its exact name. Same mapping as
 * CustomBattlePass 2.6.1 `Premio.de`. Read only: nothing here runs a command.
 */
internal data class PremioRk(
    val item: String,
    val nbt: String,
    /** Name without the amount («llave Evento», «Caramelo raro»); the amount goes in front. */
    val nombre: String,
    val cantidad: Long,
    val dinero: Boolean = false,
    val poke: Boolean = false,
    /** false = a command the menu does not know (shown with its own command word, never «Premio especial»). */
    val conocido: Boolean = true,
    /** 2.1.12 · an SCCosmetics cosmetic: [nombre] is its own display name (no amount in front). */
    val cosmetico: Boolean = false,
) {
    /** Short form for a card line: «50.000 ₽», «3 llaves Evento», «1 ruleta», «Victini». */
    fun corto(): String = when {
        dinero -> "${Fm.num(cantidad)} ₽"
        cantidad == 1L && (poke || cosmetico || !conocido || nombre.startsWith("Cosmético")) -> nombre
        else -> "${Fm.num(cantidad)} ${plural()}"
    }

    /** Full form for the hover of a sheet tile: «50.000 PokéDólares». */
    fun largo(): String = if (dinero) "${Fm.num(cantidad)} PokéDólares" else if (cosmetico) "Cosmético: $nombre" else corto()

    private fun plural(): String {
        if (cantidad == 1L) return nombre
        return when {
            nombre.startsWith("llave ") -> "llaves " + nombre.removePrefix("llave ")
            nombre == "ruleta" -> "ruletas"
            nombre == "token" -> "tokens"
            else -> nombre
        }
    }

    companion object {
        private val NUM = Regex("-?\\d+")
        private val SPECIES = Regex("[a-z0-9_]{1,48}")
        private const val GLINT = "[enchantment_glint_override=true]"
        /** SCC icon: the SC coin (resource-pack model sc:item/moneda_scc, GUIA «Moneda SCC»); cobblemon:amulet_coin does not exist in 1.8.2. */
        const val ICONO_SCC = "minecraft:paper"
        const val NBT_SCC = "[custom_model_data=91010]"

        fun de(cmds: List<String>): List<PremioRk> = cmds.mapNotNull { de(it) }

        /** null = nothing to show (empty command). The display name is sanitised here (config text never reaches a
         *  FancyMenu variable raw); ids and components are validated separately. */
        fun de(raw: String): PremioRk? = deCrudo(raw)?.let { it.copy(nombre = Fm.limpio(it.nombre)) }

        private fun deCrudo(raw: String): PremioRk? {
            // 2.1.13 · a queued row with a retired command shows what claiming it really gives
            val limpio = com.gashi.cobbleranked.feature.reward.ComandosRetirados.actual(raw).trim().removePrefix("/")
            val t = limpio.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (t.isEmpty()) return null
            val cmd = t[0].substringAfter(':')
            fun n(i: Int): Long = t.getOrNull(i)?.takeIf { NUM.matches(it) }?.toLongOrNull()?.coerceAtLeast(1) ?: 1
            return when {
                (cmd == "economy" || cmd == "eco") && t.getOrNull(1) == "give" ->
                    PremioRk("cobblemon:relic_coin", "", "PokéDólares", n(t.size - 1), dinero = true)
                cmd == "admineconomy" && t.getOrNull(2) == "token" -> PremioRk("minecraft:gold_nugget", "", "token", n(4))
                cmd == "admineconomy" && t.getOrNull(2) == "scc" -> PremioRk(ICONO_SCC, NBT_SCC, "SCC", n(4))
                cmd == "ruleta" && t.getOrNull(1) == "add" -> PremioRk("minecraft:paper", "[custom_model_data=91014]", "ruleta", n(3))
                cmd == "crates" && t.getOrNull(1) == "key" ->
                    PremioRk("minecraft:tripwire_hook", GLINT, "llave " + llave(t.getOrNull(4)?.removePrefix("llave_") ?: ""), n(5))
                cmd == "herreria" && t.getOrNull(1) == "givefragment" -> when (t.getOrNull(2)) {
                    "megashard" -> PremioRk("minecraft:emerald", "[custom_model_data=157]", "frag. Mega", n(3))
                    "shinyshard" -> PremioRk("minecraft:emerald", "[custom_model_data=159]", "frag. Variocolor", n(3))
                    "particleshard" -> PremioRk("minecraft:emerald", "[custom_model_data=160]", "frag. Partícula", n(3))
                    "glowshard" -> PremioRk("minecraft:emerald", "[custom_model_data=161]", "frag. Áureo", n(3))
                    else -> PremioRk("minecraft:paper", "", "Premio «herreria ${t.getOrNull(2) ?: ""}»", 1, conocido = false)
                }
                cmd == "give" && t.size >= 3 -> give(limpio.split(Regex("\\s+"), limit = 3).getOrNull(2) ?: "")
                // 2.4.27 · a stored overflow stack (EntregaPremios): shown like the give that produced it
                cmd == com.gashi.cobbleranked.feature.reward.EntregaPremios.MARCA ->
                    com.gashi.cobbleranked.feature.reward.EntregaPremios.leer(limpio)?.let { give("${it.item} ${it.cantidad}") }
                        ?: PremioRk("minecraft:chest", "", "Objeto guardado", 1)
                cmd == "pokegive" || cmd == "pokegiveother" -> pokemon(t.drop(2))
                // 2.1.12 · `cosmetics admin grant|grantOffline <player> <id>`: the cosmetic's real item and name, read
                // from SCCosmetics' config on this server. (The sc.titulo branch is gone: no system shows titles.)
                cmd == "cosmetics" && t.getOrNull(1) == "admin" && (t.getOrNull(2) == "grant" || t.getOrNull(2) == "grantoffline") ->
                    cosmetico(t.getOrNull(4) ?: "")
                cmd == "lp" && t.any { it.startsWith("sc.cosmetico.") } ->
                    PremioRk("minecraft:blaze_powder", "", "Cosmético " + nodo(t.first { it.startsWith("sc.cosmetico.") }.removePrefix("sc.cosmetico.")), 1)
                else -> PremioRk("minecraft:paper", "", "Premio «$cmd»", 1, conocido = false)
            }
        }

        /** Test hook: the catalogue to read (null = the live server's config/SCCosmetics). */
        @Volatile internal var catalogo: CosmeticoSc? = null

        /** Blocking form, tests only (2.3.20): the menus call [precargarSuspendido] so no IO thread waits on the load. */
        fun precargar() { try { (catalogo ?: CosmeticoSc.vivo).asegurar() } catch (_: Throwable) {} }

        /** 2.3.19 · Suspending [precargar]: waits for a load in progress without holding a thread. */
        suspend fun precargarSuspendido() { try { (catalogo ?: CosmeticoSc.vivo).asegurarSuspendido() } catch (_: Throwable) {} }

        private fun cosmetico(id: String): PremioRk {
            val info = try { (catalogo ?: CosmeticoSc.vivo).info(id) } catch (_: Throwable) { null }
            if (info == null) return PremioRk("minecraft:leather_helmet", "", "Cosmético " + id.replace('_', ' '), 1, cosmetico = true)
            val key = Fm.id(info.item, "minecraft:heart_of_the_sea")
            return PremioRk(key, info.cmd?.let { "[custom_model_data=$it]" } ?: "", info.nombre, 1, cosmetico = true)
        }

        private val CMD_DATA = Regex("(?:minecraft:)?custom_model_data\\s*=\\s*(\\d{1,9})")
        private val GLINT_ON = Regex("(?:minecraft:)?enchantment_glint_override\\s*=\\s*(true|false)")

        /**
         * «<id>[components] [count]» (what follows «give <player>»): the id, the bracket section read with nested brackets
         * and quotes (so components with spaces do not shift the amount), then the count. Only the simple safe components
         * are kept for the drawn item (custom_model_data, enchantment_glint_override).
         */
        private fun give(resto: String): PremioRk {
            val s = resto.trim()
            var i = 0
            while (i < s.length && s[i] != '[' && !s[i].isWhitespace()) i++
            val idCrudo = s.substring(0, i).lowercase(Locale.ROOT)
            var comp = ""
            if (i < s.length && s[i] == '[') {
                var prof = 0
                var comilla: Char? = null
                val ini = i
                while (i < s.length) {
                    val c = s[i]
                    if (comilla != null) {
                        if (c == '\\') i++ else if (c == comilla) comilla = null
                    } else when (c) {
                        '"', '\'' -> comilla = c
                        '[', '{' -> prof++
                        ']', '}' -> { prof--; if (prof == 0) { i++; break } }
                    }
                    i++
                }
                comp = s.substring(ini, i.coerceAtMost(s.length))
            }
            val cuenta = s.substring(i.coerceAtMost(s.length)).trim().split(Regex("\\s+")).firstOrNull()
                ?.takeIf { NUM.matches(it) }?.toLongOrNull()?.coerceAtLeast(1) ?: 1
            val id = if (idCrudo.contains(':')) idCrudo else "minecraft:$idCrudo"
            val partes = buildList {
                CMD_DATA.find(comp)?.let { add("custom_model_data=${it.groupValues[1]}") }
                GLINT_ON.find(comp)?.let { add("enchantment_glint_override=${it.groupValues[1]}") }
            }
            val item = Identifier.tryParse(id)?.let { if (Registries.ITEM.containsId(it)) Registries.ITEM.get(it) else null }
            val nombre = item?.name?.string?.takeIf { it.isNotBlank() } ?: id.substringAfter(':').replace('_', ' ')
            val key = Fm.id(id, "minecraft:paper")
            return PremioRk(key, if (partes.isEmpty() || key == "minecraft:paper" && id != key) "" else "[${partes.joinToString(",")}]",
                nombre, cuenta, conocido = item != null)
        }

        /**
         * pokegive(other) arguments after the player: species (plain or «species=x»; none or «random» = any species),
         * «shiny» / «shiny=true» / «shiny:true», «aspect=x», «aspects=x,y», «form=x». The 3D model gets the species and
         * those aspects; the name says shiny and form. Random is said as such (the sheet cannot show which).
         */
        private fun pokemon(args: List<String>): PremioRk {
            var sp: String? = null
            var shiny = false
            val aspectos = linkedSetOf<String>()
            var forma: String? = null
            for (a in args) {
                val (k, v) = Regex("^([a-z_]+)[=:](.*)$").find(a)?.destructured?.let { (x, y) -> x to y } ?: (null to a)
                when (k) {
                    null -> if (a == "shiny") shiny = true else if (sp == null) sp = a
                    "species", "cobblemon" -> if (k == "species" || sp == null) sp = v
                    "shiny" -> shiny = v == "true" || v == "yes" || v == "1"
                    "aspect", "aspects" -> v.split(',').map { it.trim() }.filter { SPECIES.matches(it) }.forEach { aspectos += it }
                    "form" -> if (SPECIES.matches(v)) { forma = v; aspectos += v }
                }
            }
            if (shiny) aspectos += "shiny"
            val especie = sp?.removePrefix("cobblemon:")?.takeIf { SPECIES.matches(it) && it != "random" }
            if (especie == null) return PremioRk("cobblemon:poke_ball", "", if (shiny) "Pokémon variocolor al azar" else "Pokémon al azar", 1)
            val species = try { PokemonSpecies.getByName(especie) } catch (_: Throwable) { null }
            val nombre = (species?.name ?: especie.replaceFirstChar { it.uppercase() }) +
                (forma?.let { " (forma ${it.replace('_', ' ')})" } ?: "") + if (shiny) " variocolor" else ""
            val asp = aspectos.joinToString(",") { "\"$it\"" }
            return PremioRk("cobblemon:pokemon_model", "[cobblemon:pokemon_item={species:\"cobblemon:$especie\",aspects:[$asp]}]", nombre, 1, poke = true)
        }

        /** Crate key id (without «llave_») → its name in the PokéNav. */
        fun llave(k: String) = when (k) {
            "evento" -> "Evento"; "objetos_evolutivos" -> "Evolución"; "z" -> "Z"; "megapiedra" -> "Megapiedra"
            "temporada" -> "Temporada"; "legendarios" -> "Legendario"; "pokemon_shiny" -> "Shiny"; "pokemon" -> "Pokémon"
            "legendarios_shiny" -> "Leg. Shiny"; "muebles" -> "Peluches"
            else -> k.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }

        private val PALABRAS = mapOf("campeon" to "Campeón", "singles" to "Singles", "doubles" to "Dobles", "triples" to "Triples",
            "exclusivo" to "exclusivo", "ranked" to "Ranked")

        /** Permission node → words: «ranked_s4_campeon_singles» → «Ranked Campeón Singles (temporada 4)». */
        private fun nodo(s: String): String {
            val partes = s.removeSuffix(" true").split('_').filter { it.isNotEmpty() }
            var temporada: String? = null
            val palabras = partes.mapNotNull { p ->
                if (Regex("s\\d{1,3}").matches(p)) { temporada = p.drop(1); null }
                else PALABRAS[p] ?: p.replaceFirstChar { it.uppercase() }
            }
            return palabras.joinToString(" ") + (temporada?.let { " (temporada $it)" } ?: "")
        }
    }
}
