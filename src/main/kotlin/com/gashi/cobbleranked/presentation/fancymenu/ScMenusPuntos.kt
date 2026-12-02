package com.gashi.cobbleranked.presentation.fancymenu

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.integration.permission.Permissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/**
 * PokéNav red dot (2.4.58). SCMenus finds this class by name (`puntos.clases`) and calls it on the server thread:
 * `combate/ranked` is lit only while the player has a mailbox prize or reached milestone that can be claimed HERE,
 * so it goes out as soon as it is claimed and never lights on a server that would refuse the claim.
 */
object ScMenusPuntos {

    private const val SECCION = "combate/ranked"

    @Volatile
    private var avisado = false

    @JvmStatic
    fun scmenusPendientes(uuid: UUID): CompletionStage<Collection<String>> {
        val futuro = CompletableFuture<Collection<String>>()
        try {
            val player = ServiceLocator.server?.playerManager?.getPlayer(uuid)
            if (player == null || !puedeAbrirElBuzon(player)) {
                futuro.complete(emptyList())
                return futuro
            }
            ServiceLocator.modScope.launch(Dispatchers.IO) {
                try {
                    val hay = RankedMenu.cargarPendientes(uuid, RankedMenu.temporadaActual())
                        .any { !RankedMenu.bloqueadaAqui(it) }
                    futuro.complete(if (hay) listOf(SECCION) else emptyList())
                } catch (e: CancellationException) {
                    futuro.complete(emptyList())
                    throw e
                } catch (e: Exception) {
                    fallo(e)
                    futuro.complete(emptyList())
                }
            }
        } catch (e: Exception) {
            // services not ready (boot or stop): no dot
            fallo(e)
            futuro.complete(emptyList())
        }
        return futuro
    }

    private fun puedeAbrirElBuzon(player: net.minecraft.server.network.ServerPlayerEntity): Boolean {
        val pm = ServiceLocator.permissionService
        return pm.hasPermission(player, Permissions.Player.USE)
    }

    private fun fallo(e: Exception) {
        if (avisado) return
        avisado = true
        CobbleRankedMod.logger.warn("[ScMenusPuntos] pending prizes not read (logged once): ${e.message}")
    }
}
