package com.gashi.cobbleranked.integration.cobblemon

import com.cobblemon.mod.common.battles.BattleFormat
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.infrastructure.config.model.FormatConfig
import net.minecraft.registry.Registries
import org.slf4j.LoggerFactory

/**
 * Aplica los baneos de formas (Mega / Z / Dynamax / Gigantamax / Tera) de la config de ranked.
 *
 * POR QUE EXISTE
 * --------------
 * El baneo que habia solo miraba `pokemon.heldItem()` en el TeamValidator, y eso no puede funcionar:
 *  - Los accesorios de GenesisForms (Mega Ring, Tera Orb, Dynamax Band...) viven en el INVENTARIO del
 *    jugador, no equipados en el Pokemon, asi que el validador no los ve nunca.
 *  - Terastalizacion y Dynamax NO requieren objeto equipado: basta la Tera Orb en la mochila.
 *  - Cobblemon no valida el `gimmickID` en ningun punto del servidor, asi que cualquier bloqueo que
 *    viva en la UI (sanitize/blockGimmick/key items) es cosmetico, no enforcement.
 *
 * Por eso el bloqueo se hace en los dos unicos sitios que son AUTORITATIVOS para el simulador:
 *  (A) [applyClauses]  -> clauses nativas de Showdown en el formato del combate.
 *  (B) [sanitizeClone] -> saneado del CLON del Pokemon, antes de que exista la batalla.
 *
 * ALCANCE: solo combates de CobbleRanked. Se invoca desde [CobblemonBattleAdapter.startBattle], que es
 * el unico call site de BattleBuilder del repo. Un salvaje, un PvE o un /battle normal ni pasan por
 * aqui: siguen usando los singletons de BattleFormat intactos.
 */
object GimmickSanitizer {

    private val logger = LoggerFactory.getLogger("CobbleRanked-GimmickSanitizer")

    /** GenesisForms' HabilidadMega.restaurar(Pokemon), looked up once (null = not installed / older version). */
    private val restaurarHabilidad: java.lang.reflect.Method? by lazy {
        try {
            Class.forName("me.unariginal.genesisforms.utils.HabilidadMega").getMethod("restaurar", Pokemon::class.java)
        } catch (e: Throwable) {
            logger.info("[Gimmick] GenesisForms sin HabilidadMega: la copia mega no recupera su habilidad base")
            null
        }
    }

    /** GenesisForms' HabilidadMega.revertirCopia(Pokemon) (sc39+), looked up once (null = older GenesisForms). */
    private val revertirCopiaGenesis: java.lang.reflect.Method? by lazy {
        try {
            Class.forName("me.unariginal.genesisforms.utils.HabilidadMega").getMethod("revertirCopia", Pokemon::class.java)
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * 2.2.13 (Codex): takes a battle COPY out of its outside-battle mega with GenesisForms' own logic (an ability edited
     * while mega is kept, else the saved base ability comes back), so the simulation and the final copy agree with what
     * GenesisForms does on the real Pokémon. Older GenesisForms: the 2.2.2 steps. True when the copy was mega.
     */
    fun revertirCopia(copia: Pokemon): Boolean {
        revertirCopiaGenesis?.let { m ->
            return try {
                m.invoke(null, copia) as? Boolean ?: false
            } catch (e: Throwable) {
                logger.warn("[Gimmick] GenesisForms no pudo revertir la copia ${copia.uuid}: ${e.message}")
                false
            }
        }
        if (!copia.features.removeIf { it.name.equals("mega_evolution", ignoreCase = true) }) return false
        copia.updateAspects()
        copia.updateForm()
        restauraHabilidadBase(copia)
        return true
    }

    private val FORMAS_COMBATE = setOf("mega", "mega_x", "mega-x", "mega_y", "mega-y", "mega_z", "mega-z", "primal")

    /**
     * 2.2.5 (Codex): READ-ONLY (the validator may run off the server thread). True when the Pokémon would enter with the
     * wrong ability: GenesisForms' saved base ability is pending on a Pokémon already out of its mega (a revert cut
     * halfway), or a forced battle aspect keeps it mega (its clone cannot get the base ability back). GenesisForms
     * fixes both at the next join.
     */
    fun necesitaReentrar(pokemon: Pokemon): Boolean {
        return try {
            val mega = pokemon.features.any { it.name.equals("mega_evolution", ignoreCase = true) }
            (!mega && pokemon.persistentData.contains("sc_hab_base"))
                || pokemon.forcedAspects.any { it.lowercase() in FORMAS_COMBATE }
        } catch (e: Throwable) {
            logger.warn("[Gimmick] comprobacion de habilidad pendiente fallida para ${pokemon.uuid}: ${e.message}")
            true
        }
    }

    /**
     * 2.2.8: for the validator, SERVER THREAD ONLY: a throwaway clone of a Pokémon mega evolved outside battle, taken out
     * of its mega with its base ability back exactly as [sanitizeClone] does; null when it is not mega or the
     * simulation fails. The real Pokémon is never touched.
     */
    fun copiaFinal(pokemon: Pokemon): Pokemon? {
        return try {
            if (pokemon.features.none { it.name.equals("mega_evolution", ignoreCase = true) }) return null
            val c = pokemon.clone()
            revertirCopia(c)
            c
        } catch (e: Throwable) {
            logger.warn("[Gimmick] no se pudo simular la copia de ${pokemon.uuid}: ${e.message}")
            null
        }
    }

    /** 2.2.10: what the simulated battle copy ends with. */
    data class Simulacion(val habilidad: String, val pendiente: Boolean)

    /**
     * 2.2.12 (Codex): SERVER THREAD. The ability a battle copy of this Pokémon would enter with: its current one when it
     * is not mega evolved; else the result of [copiaFinal] (null when that simulation fails). No cache (the menu clones
     * at most one copy per mega and format).
     */
    fun habilidadEfectiva(pokemon: Pokemon): Simulacion? {
        return try {
            if (pokemon.features.none { it.name.equals("mega_evolution", ignoreCase = true) }) {
                // 2.2.13 (Codex): in this same server task, a record or forced battle aspect left on a non-mega one
                Simulacion(pokemon.ability.name, necesitaReentrar(pokemon))
            } else {
                val c = copiaFinal(pokemon) ?: return null
                Simulacion(c.ability.name, c.persistentData.contains("sc_hab_base")
                    || pokemon.forcedAspects.any { it.lowercase() in FORMAS_COMBATE })
            }
        } catch (e: Throwable) {
            logger.warn("[Gimmick] habilidad efectiva no calculada para ${pokemon.uuid}: ${e.message}")
            null
        }
    }

    /** 2.2.2: puts GenesisForms' saved pre-mega ability back on a clone that was just taken out of its mega. */
    internal fun restauraHabilidadBase(clone: Pokemon): Boolean {
        val m = restaurarHabilidad ?: return false
        return try {
            m.invoke(null, clone) as? Boolean ?: false
        } catch (e: Throwable) {
            logger.warn("[Gimmick] no se pudo restaurar la habilidad base de la copia ${clone.uuid}: ${e.message}")
            false
        }
    }

    private val MEGA_DEVICES = setOf("key_stone", "mega_ring", "mega_bracelet", "mega_cuff", "mega_charm")
    private val Z_DEVICES = setOf("z_ring", "z_power_ring", "sparkling_stone")

    /**
     * (A) Devuelve el formato a usar en ESTE combate, con las clauses de Showdown que correspondan.
     *
     * ⛔⛔ AVISO CRITICO — NO CAMBIAR A `.ruleSet.add(...)` ⛔⛔
     * `BattleFormat.GEN_9_SINGLES/DOUBLES/TRIPLES` son SINGLETONS ESTATICOS compartidos por TODO el
     * servidor, y su `ruleSet` es un `var` construido con `mutableSetOf(...)`. Mutarlo en sitio
     * contaminaria PERMANENTEMENTE todos los combates del servidor — salvajes, PvE y los de otros
     * mods — hasta reiniciar. `Set + String` en Kotlin crea un LinkedHashSet NUEVO, y `copy()` deja el
     * original intacto: por eso esta funcion SIEMPRE devuelve una copia y nunca toca el recibido.
     *
     * Las clauses son autoritativas a nivel simulador:
     *  - "Dynamax Clause": su onBegin pone `side.dynamaxUsed = true` en ambos bandos, asi que el
     *    `|request|` nunca lleva `canDynamax` ni `maxMoves`. Una eleccion "move N max" forjada por un
     *    cliente modificado la rechaza el propio Showdown. Sin Dynamax tampoco hay Gigantamax: el
     *    G-Max move solo se resuelve dentro de getMaxMove, alcanzable solo por el volatil `dynamax`.
     *  - "Terastal Clause": su onBegin recorre getAllPokemon() y pone `canTerastallize = null`
     *    (tambien el banquillo), y ese null sobrevive todo el combate.
     *
     * ⛔ NO añadir "Mega Rayquaza Clause": su onBegin llama `canTerastallize(pokemon)` para Rayquaza y
     *    GenesisForms reescribio esa funcion para devolver teraType incondicionalmente -> le DEVUELVE
     *    la Tera a Rayquaza. Justo lo contrario de lo que queremos.
     * ⛔ NO añadir "Z-Move Clause": es ValidatorRule (su logica vive en onValidateSet) y Cobblemon
     *    nunca ejecuta el TeamValidator de Showdown. No haria nada. Los cristales Z se quitan en (B).
     */
    fun applyClauses(base: BattleFormat, config: FormatConfig?): BattleFormat {
        if (config == null) return base

        val extraRules = buildSet {
            if (!config.dynamax) add("Dynamax Clause")
            if (!config.terastallize) add("Terastal Clause")
        }
        if (extraRules.isEmpty()) return base

        // copy() + (Set + Set): ambos crean colecciones nuevas. El singleton NO se toca.
        val copy = base.copy(ruleSet = base.ruleSet + extraRules)
        logger.info("[Gimmick] Formato '${base.battleType.name}' con clauses ranked: $extraRules (copia local, singleton intacto)")
        return copy
    }

    /**
     * (B) Sanea el CLON de un Pokemon antes de que entre al combate.
     *
     * Cierra lo que las clauses no pueden: la Mega (que se deriva del objeto equipado) y las formas
     * persistentes que GenesisForms aplica FUERA de combate (gmaxFactor por Max Soup, features de tera).
     * Opera SIEMPRE sobre el clon, nunca sobre la party real del jugador.
     *
     * @return breve descripcion de lo saneado, o null si no se toco nada (para log).
     */
    fun sanitizeClone(clone: Pokemon, config: FormatConfig?): String? {
        if (config == null) return null
        val changes = mutableListOf<String>()

        try {
            // ── Mega aplicada FUERA de combate (siempre, este permitida la Mega o no) ──────
            // GenesisForms corre con `allow_mega_outside_battles: true`: con el Mega Ring puedes
            // megaevolucionar en el mundo y queda guardado como feature `mega_evolution` (las 93 megas
            // del servidor usan ese nombre). Un Pokemon asi entra al combate YA como especie Mega, y
            // Showdown calcula `canMegaEvo = null` (no puede volver a megaevolucionar). Como
            // `canTerastallize` solo bloquea la Tera cuando `canMegaEvo` esta puesto, ese Pokemon queda
            // libre para teracristalizar tambien: Mega + Tera en el mismo Pokemon. Reportado 2026-10-15
            // con un Garchomp. Al devolverlo a su forma base, si lleva la megapiedra Showdown pone
            // `canMegaEvo` y la regla normal vuelve a aplicarse: o Mega o Tera, nunca las dos.
            // Mismos pasos que `CobblemonEventHandler.revertMega` de GenesisForms. Solo toca el clon.
            // 2.2.2/2.2.13 (ticket #0035, GenesisForms sc18+): the mega ability is no longer forced, so a plain removal
            // would leave the base form with what Cobblemon maps the mega ability to (Sableye: Keen Eye instead of
            // Prankster). GenesisForms' own copy revert is used on the CLONE (an edit made while mega is kept).
            if (revertirCopia(clone)) {
                changes += "mega-fuera-de-combate"
            }
            // 2.2.5: the validator refuses the cases where this can happen; a clone still owing its base ability here is logged
            if (clone.persistentData.contains("sc_hab_base")) {
                logger.warn("[Gimmick] la copia ${clone.uuid} sigue con la habilidad base pendiente")
            }

            // ── Mega ──────────────────────────────────────────────────────────────────────
            // El simulador deriva `canMegaEvo` del objeto equipado: sin megapiedra no hay gimmick ni
            // para un cliente parcheado. Ademas removeHeldItem() dispara HELD_ITEM_POST ->
            // revertFormByItem -> revertMega, asi que un clon que ya venia mega-evolucionado se
            // revierte solo.
            if (!config.megaEvolution && isMegaItem(clone)) {
                clone.removeHeldItem()
                changes += "megapiedra"
            }

            // ── Cristales Z / Ultra Burst ─────────────────────────────────────────────────
            if (!config.zMoves && isZItem(clone)) {
                clone.removeHeldItem()
                changes += "cristal-Z"
            }

            // ── Gigantamax ────────────────────────────────────────────────────────────────
            // gmaxFactor es persistente y se aplica FUERA de combate con Max Soup. Y ojo: en la fase
            // QUEUE de restrictions.yaml `blockItemUse` esta a false, asi que hoy se puede usar la
            // sopa mientras esperas en cola y entrar con la Gigantamax ya habilitada.
            if (!config.dynamax && clone.gmaxFactor) {
                clone.gmaxFactor = false
                changes += "gmaxFactor"
            }
        } catch (e: Exception) {
            // Nunca dejar que un fallo del sanitizer tumbe el slot: el catch del partyAccessor
            // SALTARIA el Pokemon entero y el jugador entraria con un miembro menos.
            logger.error("[Gimmick] Fallo saneando ${clone.species.name}: ${e.message}", e)
            return null
        }

        return if (changes.isEmpty()) null else changes.joinToString(", ")
    }

    /** Megapiedras (`*ite`, `*ite-x/y/z`) y dispositivos mega. Excluye "meteorite" (falso positivo). */
    private fun isMegaItem(pokemon: Pokemon): Boolean {
        val name = heldItemName(pokemon) ?: return false
        val isStone = name != "meteorite" &&
            (name.endsWith("ite") || name.endsWith("ite-x") || name.endsWith("ite-y") || name.endsWith("ite-z"))
        return isStone || name in MEGA_DEVICES
    }

    /** Cristales Z: terminan en "ium-z" (incluido ultranecrozium-z) o son dispositivos Z. */
    private fun isZItem(pokemon: Pokemon): Boolean {
        val name = heldItemName(pokemon) ?: return false
        return name.endsWith("ium-z") || name in Z_DEVICES
    }

    /**
     * Nombre normalizado del objeto equipado (sin namespace, guiones bajos -> guiones, minusculas),
     * o null si no lleva nada. Mismo criterio que TeamValidator para que ambos coincidan.
     */
    private fun heldItemName(pokemon: Pokemon): String? {
        val stack = pokemon.heldItem()
        if (stack.isEmpty) return null
        return Registries.ITEM.getId(stack.item).path.lowercase().replace('_', '-')
    }
}
