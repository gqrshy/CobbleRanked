package com.gashi.cobbleranked.integration.license

import com.gashi.cobbleranked.privatecore.PrivateReleaseIdentityLoader
import java.time.Instant

data class ReleaseIdentity(
    val customerId: String,
    val buildId: String,
    val issuedAt: Instant,
    val version: String,
    val fingerprint: String,
)

object ReleaseIdentityService {
    private var identity: ReleaseIdentity? = null

    val current: ReleaseIdentity
        get() = identity ?: error("CobbleRanked release identity has not been initialized")

    fun initialize(expectedVersion: String): ReleaseIdentity {
        check(identity == null) { "CobbleRanked release identity is already initialized" }
        val verified = PrivateReleaseIdentityLoader.loadAndVerify(expectedVersion)
        return ReleaseIdentity(
            customerId = verified.customerId,
            buildId = verified.buildId,
            issuedAt = verified.issuedAt,
            version = verified.version,
            fingerprint = verified.fingerprint,
        ).also { identity = it }
    }
}
