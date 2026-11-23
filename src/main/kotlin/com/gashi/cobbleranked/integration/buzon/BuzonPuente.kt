package com.gashi.cobbleranked.integration.buzon

import com.gashi.cobbleranked.CobbleRankedMod
import net.minecraft.item.ItemStack
import java.lang.reflect.Method
import java.util.UUID

/**
 * 2.3.0 · The network Buzón (mod CustomCoreSCC 2.45.0+, PokéNav `/buzon`): cross-region, works with the player offline,
 * journaled. Entry point `Buzon.guardarSinConexion(UUID, Object itemStack, String clave)`, found by reflection so this
 * jar still runs where CustomCoreSCC is missing (then nothing is stored and the caller keeps today's flow).
 * The Buzón derives its row ref from [clave] and inserts with INSERT IGNORE: the same clave is stored once, whatever
 * region or retry calls it.
 */
object BuzonPuente {

    @Volatile private var probado = false
    @Volatile private var guardar: Method? = null

    @Synchronized
    private fun probar() {
        if (probado) return
        try {
            val c = Class.forName("com.venned.customcorescc.buzon.Buzon")
            guardar = c.getMethod("guardarSinConexion", UUID::class.java, Any::class.java, String::class.java)
            CobbleRankedMod.logger.info("[Buzon] CustomCoreSCC Buzón found: ranked prizes also go to the Buzón as tickets")
        } catch (t: Throwable) {
            CobbleRankedMod.logger.warn("[Buzon] CustomCoreSCC Buzón not available ($t): prizes stay only in /ranked")
        } finally {
            probado = true // published only after the lookup ended: a concurrent caller waits on the lock
        }
    }

    fun disponible(): Boolean {
        if (!probado) probar()
        return guardar != null
    }

    /** Server thread only. True = the stack is journaled in the owner's Buzón; false = not stored. */
    fun guardar(dueno: UUID, stack: ItemStack, clave: String): Boolean {
        if (stack.isEmpty || clave.isBlank() || !disponible()) return false
        return try {
            guardar?.invoke(null, dueno, stack, clave) == true
        } catch (t: Throwable) {
            CobbleRankedMod.logger.warn("[Buzon] could not store $clave for $dueno: $t")
            false
        }
    }
}
