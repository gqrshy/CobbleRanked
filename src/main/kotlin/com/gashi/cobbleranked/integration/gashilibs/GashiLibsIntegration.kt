package com.gashi.cobbleranked.integration.gashilibs

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.gashilibs.api.v1.GashiLibsApi
import com.gashi.gashilibs.api.v1.GashiLibsService

object GashiLibsIntegration {

    private var _service: GashiLibsService? = null

    val service: GashiLibsService
        get() = _service ?: throw IllegalStateException(
            "GashiLibsIntegration.initialize() has not run (or failed). " +
            "Connections must be requested after ServiceLocator initialization starts."
        )

    fun initialize() {
        val svc = GashiLibsApi.instance()
            ?: throw IllegalStateException(
                "gashilibs v1 service is not available. The installed gashilibs jar is too old " +
                "(CobbleRanked needs gashilibs >= 1.2.0) or failed to initialize - check the log " +
                "above for gashilibs errors, update the jar, and restart."
            )

        val runtimeVersion = svc.apiVersion()
        if (runtimeVersion < GashiLibsApi.API_VERSION) {
            throw IllegalStateException(
                "gashilibs jar is TOO OLD: provides API v$runtimeVersion, CobbleRanked needs " +
                "v${GashiLibsApi.API_VERSION}. Update the gashilibs jar on this server and restart."
            )
        }

        _service = svc
        CobbleRankedMod.logger.info("[GashiLibs] Integration enabled (API v$runtimeVersion)")
    }
}
