package com.gashi.cobbleranked.feature.reward

/**
 * 2.1.13 · Reward commands retired from rewards.yaml that may still sit in pending_rewards rows queued before the
 * change (commands are snapshotted when a reward is queued). Felix 20-10, option D: the season-4 exclusive permission
 * and the «Campeón» title permission were read by nothing; they became real SCCosmetics cosmetics. At claim time (and
 * when the PokéNav describes a queued row) each retired command is swapped for its replacement, so a dead permission
 * is never set. grantOffline of an already-owned cosmetic does nothing, so the swap is idempotent.
 */
object ComandosRetirados {
    const val ALAS = "cosmetics admin grantOffline {uuid} ec_red_dragon_animated_set_v1_wing"
    const val KABUTO = "cosmetics admin grantOffline {uuid} samurai_samurai_helmet1"

    private val EXCLUSIVO = Regex("""^lp user \S+ permission set sc\.cosmetico\.ranked_s4_exclusivo(?: true)?$""", RegexOption.IGNORE_CASE)
    private val TITULO = Regex("""^lp user \S+ permission set sc\.titulo\.ranked_s4_campeon_(?:singles|doubles|triples)(?: true)?$""", RegexOption.IGNORE_CASE)

    /** The replacement for a retired command (still with its {uuid} placeholder), or null if [cmd] is not retired. */
    fun sustituto(cmd: String): String? {
        val c = cmd.trim().removePrefix("/").trim().replace(Regex("""\s+"""), " ")
        return when {
            EXCLUSIVO.matches(c) -> ALAS
            TITULO.matches(c) -> KABUTO
            else -> null
        }
    }

    /** [cmd] itself, or its replacement. */
    fun actual(cmd: String): String = sustituto(cmd) ?: cmd
}
