package com.example.data.remote.common

import android.os.SystemClock
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 1.0.41: the best-proxy test. Tests each candidate with a REAL
 * request routed through THAT proxy — a tiny GET to Android's own
 * captive-portal check endpoint (`generate_204`: 204, empty body,
 * fast, reliable) — never just a TCP connect. Latency is the TOTAL
 * request time (connect + first byte + body, which is empty here),
 * measured with the monotonic clock.
 *
 * Budgets: 4 s per proxy, at most 6 tested at once, at most 40
 * candidates (the ZEUS lists are tiny — DE has 2 lines, US 5, TR 1
 * — so the cap is only a safety net). Since the Worker migration
 * this tester only runs in the background when the private proxy
 * dies: [AdultProxyBackup] tests the ZEUS candidates and connects
 * the fastest healthy one automatically. There is no proxy UI.
 *
 * Each candidate gets its own throwaway client with that proxy (and
 * that proxy's credentials for HTTP). SOCKS5 credentials come from
 * the JVM default authenticator ([AdultProxyBackupJvmAuthenticator],
 * installed at app start). Nothing here logs or displays a
 * credential — an outcome carries only the endpoint, its latency,
 * and a generic error word.
 */
data class ProxyTestOutcome(
  val endpoint: ProxyEndpoint,
  /** Total request time in ms, or null when the proxy failed. */
  val latencyMs: Long?,
  /** Generic failure word ("timeout", "http 502", ...) — never a credential. */
  val error: String?,
)

object ProxyTester {
  private const val TEST_URL = "https://connectivitycheck.gstatic.com/generate_204"
  private const val PER_PROXY_TIMEOUT_MS = 4_000L
  private const val MAX_CANDIDATES = 40
  private const val MAX_CONCURRENT = 6

  /**
   * Tests [candidates] concurrently. Never throws — a failure is an
   * outcome with `latencyMs == null`. The caller cancels the job to
   * stop a test (e.g. the user leaves Settings).
   */
  suspend fun testProxies(candidates: List<ProxyEndpoint>): List<ProxyTestOutcome> =
    coroutineScope {
      val semaphore = Semaphore(MAX_CONCURRENT)
      candidates.take(MAX_CANDIDATES).map { endpoint ->
        async(Dispatchers.IO) {
          semaphore.acquire()
          try {
            testOne(endpoint)
          } finally {
            semaphore.release()
          }
        }
      }.map { it.await() }
    }

  /**
   * 1.0.45: tests ONE endpoint (the configured primary proxy) with
   * the same real generate_204 request as [testProxies]. Never
   * throws — a failure is an outcome with `latencyMs == null`.
   */
  suspend fun testSingle(endpoint: ProxyEndpoint): ProxyTestOutcome = testOne(endpoint)

  /**
   * Picks the winner: the fastest working proxy. The primary wins
   * ties (same latency → his own proxy stays). Null when nothing
   * worked — the caller keeps the previous active proxy and says so.
   */
  fun pickBest(
    primary: ProxyEndpoint?,
    outcomes: List<ProxyTestOutcome>,
  ): ProxyEndpoint? {
    val working = outcomes.filter { it.latencyMs != null }
    if (working.isEmpty()) return null
    val fastest = working.minOf { it.latencyMs!! }
    val winners = working.filter { it.latencyMs == fastest }
    // Primary first on a tie (his own proxy stays when it is just as fast).
    return winners.firstOrNull { primary != null && it.endpoint == primary }?.endpoint
      ?: winners.first().endpoint
  }

  private fun testOne(endpoint: ProxyEndpoint): ProxyTestOutcome {
    val client =
      OkHttpClient.Builder()
        .proxy(endpoint.toJavaProxy())
        .proxyAuthenticator(AdultProxyBackupAuthenticator.forEndpoint(endpoint))
        .connectTimeout(PER_PROXY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PER_PROXY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PER_PROXY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()
    val start = SystemClock.elapsedRealtime()
    return try {
      client.newCall(Request.Builder().url(TEST_URL).build()).execute().use { response ->
        val latency = SystemClock.elapsedRealtime() - start
        if (response.isSuccessful) {
          ProxyTestOutcome(endpoint, latency, null)
        } else {
          ProxyTestOutcome(endpoint, null, "http ${response.code}")
        }
      }
    } catch (e: java.io.IOException) {
      val word = if (e is java.net.SocketTimeoutException) "timeout" else "unreachable"
      ProxyTestOutcome(endpoint, null, word)
    } catch (_: Exception) {
      ProxyTestOutcome(endpoint, null, "unreachable")
    } finally {
      // Throwaway clients share no pool worth keeping; evict so a
      // dead proxy's sockets do not linger.
      runCatching { client.dispatcher.executorService.shutdown() }
      runCatching { client.connectionPool.evictAll() }
    }
  }
}
