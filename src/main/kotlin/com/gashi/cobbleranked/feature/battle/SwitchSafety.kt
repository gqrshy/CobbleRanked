package com.gashi.cobbleranked.feature.battle

import org.slf4j.LoggerFactory
import java.lang.reflect.Method
import java.util.UUID

/**
 * Asks SCShowdownNode (optional, 1.0.17+) whether a parked switch gate of this battle is unsafe to reopen because
 * Cobblemon's swap never finished. Reflection keeps CobbleRanked free of a hard dependency: without the mod (or on an
 * older version) the answer is always false and the watchdog behaves as before.
 */
internal object SwitchSafety {
    private val logger = LoggerFactory.getLogger("CobbleRanked-TurnTimer")

    private val method: Method? by lazy {
        try {
            Class.forName("com.chaktet.scshowdown.SwitchDeadline")
                .getMethod("unsafeToReopen", String::class.java)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: NoSuchMethodException) {
            null
        } catch (e: Throwable) {
            logger.warn("[Watchdog] SCShowdownNode presente pero no se pudo consultar: ${e.message}")
            null
        }
    }

    fun unsafeToReopen(battleId: UUID): Boolean = try {
        method?.invoke(null, battleId.toString()) as? Boolean ?: false
    } catch (e: Throwable) {
        logger.warn("[Watchdog] consulta a SCShowdownNode fallida: ${e.message}")
        false
    }
}
