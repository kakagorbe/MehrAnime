package com.example.data.remote.adult

import com.example.data.remote.common.NetworkModule
import com.example.data.remote.common.VpnDetector
import com.example.data.remote.common.executeCancellable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 1.0.53: outcome of a subscription-key check against Amin's
 * Cloudflare Worker (see [AdultPasswordStore.SUBSCRIPTION_WORKER_URL]).
 *
 * VALID: the Worker says the key exists and has not expired.
 * INVALID: the Worker says the key does not exist or is expired —
 * the dialog shows the Worker's exact error text (see
 * `adults_password_subscription_invalid`).
 * UNREACHABLE: no answer from the Worker at all (no internet,
 * Worker down, timeout, non-200, malformed body). This is NEVER
 * an invalid key — the caller shows the honest unreachable error
 * and does not unlock.
 */
sealed interface SubscriptionCheckResult {
  /**
   * fix209 workA: [expiresAtMs] is the Worker's own expiry
   * (epoch ms), kept so the unlock can lock again mid-session
   * instead of lasting forever. Null = the Worker sent no
   * expiry (session-only unlock, the old behaviour).
   */
  data class Valid(
    val expiresAtMs: Long?,
    /**
     * fix257: the Worker's own remaining time, kept as a
     * duration so the unlock deadline can be measured on the
     * monotonic clock (elapsedRealtime + remainingMs) instead
     * of the wall clock. Null when the Worker sent neither an
     * expiry nor a remaining time.
     */
    val remainingMs: Long? = null,
    /**
     * fix220: short-lived assistant token the Worker issues with
     * a valid subscription (same subscription, no second key).
     * Memory-only; null when the Worker does not send one.
     */
    val assistantToken: String? = null,
  ) : SubscriptionCheckResult

  data object Invalid : SubscriptionCheckResult
  data object Unreachable : SubscriptionCheckResult
}

/**
 * 1.0.53: checks a subscription key against the Cloudflare Worker.
 *
 * Contract (verified live 2026-12-04 against the deployed Worker):
 * POST {workerUrl}/api/check, JSON body {"key": "..."} →
 * 200 {"valid": true, "name": ..., "expiresAt": <epoch ms>,
 * "remainingMs": ...} or {"valid": false, "reason":
 * "not_found"|"expired", "error": "<Worker's exact error text>"}.
 * The server-side lookup is case-insensitive. Non-200 (500 when
 * the Worker's D1 is missing, 429 over the 60/min limit) is
 * UNREACHABLE, not INVALID.
 *
 * Routing: the request goes through the SHARED streaming client
 * ([NetworkModule.provideStreamingOkHttpClient]) but is NOT adult
 * traffic: the subscription hosts are never registered as adult
 * hosts, so the worker interceptor leaves them DIRECT (panel domain
 * first, original Worker address as fallback — unchanged). A
 * derived client bounds the call
 * (10 s connect/read, 20 s call) — the shared client's 60 s call
 * timeout is too long for a password prompt.
 *
 * Privacy: the entered key is NEVER logged — not here, not in
 * [DiagLogger]. It travels only in the POST JSON body, never in a
 * URL or query string (the shared client's diagnostics interceptor
 * logs host + path only, and the body is never read for logging).
 * The call is cancellable ([executeCancellable]): leaving the
 * dialog cancels the in-flight check.
 */
class SubscriptionKeyChecker(
  private val client: OkHttpClient = NetworkModule.provideStreamingOkHttpClient(),
) {

  private val checkClient: OkHttpClient by lazy {
    client.newBuilder()
      .connectTimeout(CHECK_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .readTimeout(CHECK_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .callTimeout(CHECK_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .build()
  }

  /**
   * Short-timeout client for the FIRST address (the panel domain):
   * when the domain is healthy it answers just as fast as before,
   * and when it is broken the check falls back to the original
   * Worker address within seconds instead of hanging.
   */
  private val firstCheckClient: OkHttpClient by lazy {
    client.newBuilder()
      .connectTimeout(FIRST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .readTimeout(FIRST_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .callTimeout(FIRST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .build()
  }

  /**
   * Checks [key] against the subscription addresses in order
   * (panel domain first, original Worker address as fallback).
   * A VALID or INVALID answer from any address is final — the
   * fallback runs ONLY when an address gives no answer at all
   * (network error, timeout, 5xx, malformed body), so a broken
   * domain never turns into a wrong verdict and the normal case
   * stays as fast as a single check. Never throws (except
   * [CancellationException], which the caller must let through).
   */
  suspend fun check(workerUrls: List<String>, key: String): SubscriptionCheckResult {
    val bases =
      workerUrls.map { it.trim().trimEnd('/') }
        .filter { it.startsWith("https://") } // fix257: HTTPS only
        .distinct()
    if (bases.isEmpty()) return SubscriptionCheckResult.Unreachable
    bases.forEachIndexed { index, base ->
      val attemptClient = if (index == 0 && bases.size > 1) firstCheckClient else checkClient
      val result = checkOnce(base, key, attemptClient)
      if (result != SubscriptionCheckResult.Unreachable) return result
    }
    return SubscriptionCheckResult.Unreachable
  }

  /** One check attempt against a single [base] address. */
  private suspend fun checkOnce(
    base: String,
    key: String,
    attemptClient: OkHttpClient,
  ): SubscriptionCheckResult {
    // Keep the VPN-bypass answer fresh for the adult traffic that
    // follows a successful unlock. No-op when the cache is fresh.
    VpnDetector.refreshIfStale()
    val bodyJson = JSONObject().put("key", key).toString()
    val request =
      Request.Builder()
        .url("$base/api/check")
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .post(bodyJson.toRequestBody("application/json".toMediaType()))
        .build()
    return try {
      attemptClient.executeCancellable(request).use { response ->
        if (!response.isSuccessful) return@use SubscriptionCheckResult.Unreachable
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) return@use SubscriptionCheckResult.Unreachable
        val json = JSONObject(body)
        if (json.optBoolean("valid", false)) {
          // fix209 workA: keep the expiry the Worker already
          // sends (expiresAt epoch ms, else remainingMs).
          val expiresAt = json.optLong("expiresAt", 0L)
          val remaining = json.optLong("remainingMs", 0L)
          SubscriptionCheckResult.Valid(
            assistantToken =
              json.optString("assistantToken").trim().ifBlank { null },
            expiresAtMs = when {
              expiresAt > 0L -> expiresAt
              remaining > 0L ->
                System.currentTimeMillis() + remaining
              else -> null
            },
            remainingMs = when {
              remaining > 0L -> remaining
              expiresAt > 0L ->
                (expiresAt - System.currentTimeMillis())
                  .takeIf { it > 0L }
              else -> null
            },
          )
        } else {
          SubscriptionCheckResult.Invalid
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      SubscriptionCheckResult.Unreachable
    }
  }

  companion object {
    private const val CHECK_CONNECT_TIMEOUT_SECONDS = 10L
    private const val CHECK_READ_TIMEOUT_SECONDS = 10L
    private const val CHECK_CALL_TIMEOUT_SECONDS = 20L
    private const val FIRST_CONNECT_TIMEOUT_SECONDS = 5L
    private const val FIRST_READ_TIMEOUT_SECONDS = 5L
    private const val FIRST_CALL_TIMEOUT_SECONDS = 8L
  }
}
