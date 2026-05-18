package com.gashi.cobbleranked.infrastructure.api

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.infrastructure.config.model.ApiAuthConfig
import com.gashi.cobbleranked.infrastructure.config.model.ApiDebugConfig
import com.gashi.cobbleranked.infrastructure.config.model.ApiHttpConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * HTTP client wrapper for CobbleRanked API communication.
 * Uses Java 17+ HttpClient (no external dependencies).
 */
class ApiClient(
    private val baseUrl: String,
    private val auth: ApiAuthConfig,
    private val http: ApiHttpConfig,
    private val debug: ApiDebugConfig
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val httpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(http.timeoutSeconds.toLong()))
            .build()
    }

    /**
     * POST JSON payload to the API.
     * Retries on failure according to http.retryAttempts config.
     */
    suspend fun <T> post(path: String, payload: T, serializer: kotlinx.serialization.KSerializer<T>): Boolean {
        val body = json.encodeToString(serializer, payload)

        if (debug.logRequests) {
            CobbleRankedMod.logger.info("[ApiClient] POST $baseUrl$path body=${body.take(500)}")
        }

        return withContext(Dispatchers.IO) {
            var lastException: Exception? = null
            val attempts = http.retryAttempts.coerceAtLeast(1)

            for (attempt in 1..attempts) {
                try {
                    val requestBuilder = HttpRequest.newBuilder()
                        .uri(URI.create("$baseUrl$path"))
                        .timeout(Duration.ofSeconds(http.timeoutSeconds.toLong()))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))

                    // Auth headers
                    if (auth.apiKey.isNotEmpty()) {
                        requestBuilder.header("X-API-Key", auth.apiKey)
                    }
                    auth.headers.forEach { (key, value) ->
                        requestBuilder.header(key, value)
                    }

                    val startTime = System.currentTimeMillis()
                    val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
                    val elapsed = System.currentTimeMillis() - startTime

                    if (debug.logTiming) {
                        CobbleRankedMod.logger.info("[ApiClient] POST $path → ${response.statusCode()} (${elapsed}ms)")
                    }

                    if (response.statusCode() in 200..299) {
                        return@withContext true
                    }

                    CobbleRankedMod.logger.warn("[ApiClient] POST $path failed: ${response.statusCode()} ${response.body().take(200)}")
                    lastException = IllegalStateException("HTTP ${response.statusCode()}")
                } catch (e: Exception) {
                    CobbleRankedMod.logger.warn("[ApiClient] POST $path attempt $attempt/$attempts failed: ${e.message}")
                    lastException = e
                }

                if (attempt < attempts) {
                    delay(http.retryDelaySeconds * 1000L)
                }
            }

            CobbleRankedMod.logger.error("[ApiClient] POST $path failed after $attempts attempts: ${lastException?.message}")
            false
        }
    }
}
