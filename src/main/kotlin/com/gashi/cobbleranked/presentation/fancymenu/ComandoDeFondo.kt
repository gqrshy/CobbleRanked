package com.gashi.cobbleranked.presentation.fancymenu

import java.util.Locale

/**
 * 2.4.50 · Commands a client mod sends by itself in the background, without the player asking for any screen: the
 * PokéNav's usage counter and data refresh (`/scnav3 usos|datos|abierta|hola|fav`), seen marks (`/scvisto`), the
 * screen-set report (`/scpantallas`), balance refreshes (`/cartera nav3 saldos`) and the x3 acknowledgements of a screen
 * already shown (`/x3 <family> hola|abierto|listo|visto`).
 *
 * They must never move the navigation step: the PokéNav sends `/scnav3 usos` in the same instant as the search result's
 * `/ranked menu`, and that moved the step while the Jugar data was still being read, so the screen was dropped and
 * nothing opened (Felix 27-11: «la primera vez no abre, la segunda sí»; the second click sends no counter).
 */
object ComandoDeFondo {
    private val X3_ACUSES = setOf("hola", "abierto", "listo", "visto")

    fun es(comando: String?): Boolean {
        val p = comando?.trim()?.removePrefix("/")?.lowercase(Locale.ROOT)?.split(Regex("\\s+")) ?: return false
        if (p.isEmpty() || p[0].isEmpty()) return false
        return when (p[0].substringAfter(':')) {
            "scnav3", "scvisto", "scpantallas" -> true
            "cartera" -> p.getOrNull(1) == "nav3"
            "x3" -> p.size >= 3 && p[2] in X3_ACUSES
            else -> false
        }
    }
}
