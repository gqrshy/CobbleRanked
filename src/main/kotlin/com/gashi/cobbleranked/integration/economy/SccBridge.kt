package com.gashi.cobbleranked.integration.economy

import com.gashi.cobbleranked.CobbleRankedMod
import java.lang.reflect.Method
import java.util.UUID

/**
 * Reflection bridge to the CustomCoreSCC Fabric mod (E:/PROYECTOS-MC/CustomCoreSCC,
 * mod id "customcorescc", package com.venned.customcorescc) for the "SCC" premium currency.
 *
 * Verified against that mod's source:
 *  - `com.venned.customcorescc.api.PlayerAPI` — STATIC, explicitly documented as the surface
 *    "para plugins externos": `tryDebitScc(UUID,int)` and `addScc(UUID,int)`, both atomic +
 *    cross-region. These move real currency, so we bind them from the official API.
 *  - `getScc(UUID)` is NOT on PlayerAPI — it only exists on
 *    `Main.getInstance().getPlayerManager().getScc(uuid)`. Balance is display-only, so binding it
 *    is OPTIONAL: if it fails the GUI shows "?" but purchases keep working.
 *
 * Reflection (not a compile dependency) keeps CustomCoreSCC optional: absent → [available] = false
 * → the cosmetics shop disables itself instead of breaking the mod.
 */
object SccBridge {

    // Money-moving calls — official static PlayerAPI. Required.
    private var tryDebitMethod: Method? = null
    private var addSccMethod: Method? = null

    // Balance — internal PlayerManager. Optional (display only).
    private var playerManager: Any? = null
    private var getSccMethod: Method? = null

    @Volatile
    var available: Boolean = false
        private set

    /** Resolve the CustomCoreSCC API. Safe to call once at startup. */
    fun bind() {
        // 1) REQUIRED: the official static API for debiting/refunding.
        try {
            val api = Class.forName("com.venned.customcorescc.api.PlayerAPI")
            tryDebitMethod = api.getMethod("tryDebitScc", UUID::class.java, Int::class.javaPrimitiveType)
            addSccMethod = api.getMethod("addScc", UUID::class.java, Int::class.javaPrimitiveType)
            available = true
            CobbleRankedMod.logger.info("[SCC] Bound to CustomCoreSCC PlayerAPI — cosmetic purchases are available.")
        } catch (t: Throwable) {
            available = false
            CobbleRankedMod.logger.info("[SCC] CustomCoreSCC not found (${t.javaClass.simpleName}) — cosmetic purchases are disabled.")
            return
        }

        // 2) OPTIONAL: balance lookup. getScc lives on PlayerManager, not PlayerAPI.
        try {
            val mainClass = Class.forName("com.venned.customcorescc.Main")
            val main = mainClass.getMethod("getInstance").invoke(null)
            val pm = main?.javaClass?.getMethod("getPlayerManager")?.invoke(main)
            if (pm != null) {
                playerManager = pm
                getSccMethod = pm.javaClass.getMethod("getScc", UUID::class.java)
            }
        } catch (t: Throwable) {
            getSccMethod = null
            CobbleRankedMod.logger.warn("[SCC] Could not bind getScc (balance will show as '?'), purchases still work: ${t.message}")
        }
    }

    /** Current SCC balance, or -1 if unknown. Display only — never gate a purchase on this. */
    fun balance(uuid: UUID): Int {
        if (!available) return -1
        val m = getSccMethod ?: return -1
        return try {
            (m.invoke(playerManager, uuid) as? Int) ?: -1
        } catch (t: Throwable) {
            -1
        }
    }

    /**
     * Atomically charge [amount] SCC via PlayerAPI.tryDebitScc (static).
     * Returns true ONLY if the player had enough AND paid — the single authoritative check.
     */
    fun charge(uuid: UUID, amount: Int): Boolean {
        if (!available || amount <= 0) return false
        return try {
            (tryDebitMethod?.invoke(null, uuid, amount) as? Boolean) == true
        } catch (t: Throwable) {
            CobbleRankedMod.logger.warn("[SCC] charge failed for $uuid ($amount SCC): ${t.message}")
            false
        }
    }

    /**
     * Give SCC back via PlayerAPI.addScc (static) when an action fails AFTER charging.
     * Logs loudly on failure — the only safety net for real currency.
     */
    fun refund(uuid: UUID, amount: Int): Boolean {
        if (!available || amount <= 0) return false
        return try {
            val ok = (addSccMethod?.invoke(null, uuid, amount) as? Boolean) == true
            if (!ok) CobbleRankedMod.logger.error("[SCC] REFUND returned false — uuid=$uuid amount=$amount")
            ok
        } catch (t: Throwable) {
            CobbleRankedMod.logger.error("[SCC] REFUND FAILED — uuid=$uuid amount=$amount : ${t.message}", t)
            false
        }
    }
}
