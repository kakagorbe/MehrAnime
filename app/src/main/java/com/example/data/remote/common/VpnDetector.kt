package com.example.data.remote.common

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 1.0.43: automatic VPN detection for the adult worker.
 *
 * The problem (Amin, 2026-12-04): with his phone VPN ON, adult
 * traffic still went through the worker — a double hop that
 * fails, and the app showed the "use a VPN" message even though a
 * VPN was already on. The fix: detect the device's public IP
 * country. Iranian IP → the worker stays on.
 * Non-Iranian IP (a VPN is on) → the worker is BYPASSED and adult
 * traffic goes direct through the VPN.
 *
 * The check is a tiny GET to Cloudflare's trace endpoint
 * (`https://www.cloudflare.com/cdn-cgi/trace`, ~300 bytes, returns a
 * `loc=XX` line — verified live from the VM 2026-12-04: 200 in
 * 0.44 s, `loc=US` for the VM's own IP). It runs on a DEDICATED
 * direct client — never through the worker, or
 * the answer would always look routed. 3 s timeouts; the result
 * is cached for [CACHE_TTL_MS] and re-checked on app start, on
 * entering the Adults section, and after a network change
 * (which only invalidates the cache — see [invalidate]).
 *
 * Failure of the check itself (no internet, endpoint down, no
 * `loc=` line) keeps the previous answer; with no previous answer
 * the safe default is "Iranian" (worker ON).
 *
 * 1.0.44: the last known country code is also exposed on
 * [countryCodeFlow] — the home top bar shows it as a tiny flag.
 * A failed check keeps the previous code, so the flag never shows
 * a wrong country.
 */
object VpnDetector {

  private const val TRACE_URL = "https://www.cloudflare.com/cdn-cgi/trace"
  private const val CHECK_TIMEOUT_MS = 3_000L

  /** Session cache TTL: re-check at most once per 10 minutes. */
  const val CACHE_TTL_MS = 10L * 60L * 1000L

  // Dedicated direct client: this check must NEVER go through
  // the worker (cloudflare.com is not an adult host, but the
  // dedicated client keeps that guarantee structural).
  private val directClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .readTimeout(CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .callTimeout(CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .build()
  }

  @Volatile private var lastCheckAtMs: Long = 0L
  // Safe default: assume Iranian (worker ON) until a check proves otherwise.
  @Volatile private var lastIranian: Boolean = true
  /**
   * 1.0.45: when the last check FAILED (no country code yet). A
   * failed check used to advance lastCheckAtMs and back off for
   * the full 10 min TTL, so one failed first check (e.g. at
   * startup, before the VPN tunnel was up) left the bypass off —
   * and the worker on — for 10 minutes even with the VPN on. A
   * failure now backs off only [FAILURE_BACKOFF_MS].
   */
  @Volatile private var lastFailureAtMs: Long = 0L

  /** Backoff after a failed IP-country check: retry soon, not in 10 min. */
  private const val FAILURE_BACKOFF_MS = 30_000L

  /** Last known 2-letter IP country code (e.g. "IR"), null until the first successful check. */
  @Volatile private var lastCountryCode: String? = null

  /** 1.0.46: why the last check failed (exception class, "http-<code>", or "no-loc"). */
  @Volatile private var lastFailureName: String? = null

  private val _countryCodeFlow = MutableStateFlow<String?>(null)

  /**
   * 1.0.44: flow of the last known IP country code — the home top
   * bar shows it as a tiny flag. Null until the first successful
   * check; a failed check keeps the previous code, so the UI never
   * shows a wrong flag and never flickers to nothing.
   */
  val countryCodeFlow: StateFlow<String?> = _countryCodeFlow.asStateFlow()

  private val _ipFlow = MutableStateFlow<String?>(null)

  /** Last known public IP (Settings adult-traffic section), null until known. */
  val ipFlow: StateFlow<String?> = _ipFlow.asStateFlow()

  /**
   * Re-checks the IP country when the cached answer is older than
   * [CACHE_TTL_MS] (or [force] is true) and applies the bypass.
   * No-op when the cache is fresh. Never throws.
   */
  suspend fun refreshIfStale(force: Boolean = false) {
    val now = System.currentTimeMillis()
    if (!force && now - lastCheckAtMs < CACHE_TTL_MS) return
    // 1.0.45: after a FAILED check with no answer yet, retry after
    // the short failure backoff instead of the full TTL (see
    // [lastFailureAtMs]).
    if (!force && lastCountryCode == null && now - lastFailureAtMs < FAILURE_BACKOFF_MS) return
    // 1.0.46: time the check for the diagnostics log.
    val checkStartMs = System.currentTimeMillis()
    val detected = detectCountryCode()
    val countryCode = detected?.first
    val checkMs = System.currentTimeMillis() - checkStartMs
    // A failed check keeps the previous answer (worker ON on the very
    // first check) and backs off briefly, so a dead endpoint does
    // not add a 3 s delay to every Adults entry — but the next
    // entry retries instead of waiting out the 10 min TTL.
    if (countryCode == null) {
      lastFailureAtMs = now
      DiagLogger.log(
        "VPN",
        "check FAIL ms=$checkMs err=${lastFailureName ?: "unknown"} bypass-kept=${!lastIranian}",
      )
      return
    }
    lastCheckAtMs = now
    lastCountryCode = countryCode
    _countryCodeFlow.value = countryCode
    detected?.second?.let { _ipFlow.value = it }
    lastIranian = countryCode == "IR"
    AdultWorkerManager.updateBypass(!lastIranian)
    DiagLogger.log(
      "VPN",
      "check country=$countryCode bypass=${!lastIranian} ms=$checkMs",
    )
  }

  /** Drops the cached answer — the next Adults entry re-checks. */
  fun invalidate() {
    lastCheckAtMs = 0L
    // 1.0.45: a network change is exactly when a retry is most
    // likely to succeed, so it clears the failure backoff too.
    lastFailureAtMs = 0L
    DiagLogger.log("VPN", "invalidate (network changed, cache cleared)")
  }

  /** (country code, public IP) from the trace, null on any failure. */
  private suspend fun detectCountryCode(): Pair<String, String?>? =
    withContext(Dispatchers.IO) {
      try {
        val request =
          Request.Builder()
            .url(TRACE_URL)
            .header("User-Agent", "MehrAnime")
            .build()
        directClient.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            lastFailureName = "http-${response.code}"
            return@withContext null
          }
          val body = response.body?.string().orEmpty()
          val loc =
            body.lineSequence()
              .firstOrNull { it.startsWith("loc=") }
              ?.removePrefix("loc=")
              ?.trim()
              ?.uppercase()
          val ip =
            body.lineSequence()
              .firstOrNull { it.startsWith("ip=") }
              ?.removePrefix("ip=")
              ?.trim()
              ?.takeIf { it.isNotBlank() }
          val result = when {
            loc.isNullOrBlank() -> null
            loc.length == 2 && loc.all { it in 'A'..'Z' } -> loc
            else -> null
          }
          if (result == null) lastFailureName = "no-loc"
          result?.let { it to ip }
        }
      } catch (e: Exception) {
        lastFailureName = e::class.simpleName
        null
      }
    }
}
