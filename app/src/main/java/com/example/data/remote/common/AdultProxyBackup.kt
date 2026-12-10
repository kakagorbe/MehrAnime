package com.example.data.remote.common

import android.content.Context
import java.io.IOException
import java.net.Authenticator as JvmAuthenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Authenticator as OkHttpAuthenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * Proxy backup for ONLY the four adult sources that block
 * Cloudflare egress IPs: XVideos, XNXX, Eporner and xHamster
 * (see [AdultHosts.PROXY_HOST_SUFFIXES] and their CDNs). Every other
 * adult host goes through a Cloudflare Worker
 * ([AdultWorkerInterceptor]); the two routes are mutually exclusive
 * per host, so they never interfere:
 *
 * - [AdultWorkerInterceptor] never wraps a proxy host.
 * - [AdultProxyBackupSelector] returns [Proxy.NO_PROXY] for every
 *   host that is not a proxy host (worker hosts included).
 *
 * Chain for the four sources (Amin's call): his private proxy
 * FIRST (the address saved by older app versions in Settings,
 * pushed here by MainShell / the download worker, otherwise
 * [ProxyEndpoint.DEFAULT_PRIMARY_ADDRESS]). If it dies, the public
 * ZEUS lists ([ZeusProxyList]) come back as backup-only: the
 * selector hands OkHttp the whole chain so a single request can
 * fall through inside itself, and in the background the candidates
 * are tested for real ([ProxyTester]) and the fastest healthy one
 * becomes the active proxy. The last healthy backup is remembered
 * in private preferences and sits right after the primary in the
 * chain on the next launch — the primary still goes first.
 *
 * There is no proxy UI: Settings keeps the approved adult-traffic
 * sample (status + IP + VPN state + switch-worker button) and
 * nothing here is shown or logged with credentials. While the VPN
 * bypass is on (non-Iranian IP), this route is off too and the
 * four sources go direct through the VPN, exactly like the worker
 * route.
 */
object AdultProxyBackup {

  /** Countries whose ZEUS lists feed the backup pool (tiny lists). */
  private val BACKUP_COUNTRIES =
    listOf("DE", "NL", "FR", "GB", "US", "FI", "SE", "PL", "TR", "AE")

  private const val PREFS_NAME = "adult_proxy_backup"
  private const val KEY_LAST_HEALTHY = "last_healthy_backup"

  /** Minimum gap between two background recovery runs. */
  private const val RECOVERY_THROTTLE_MS = 5 * 60 * 1000L

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @Volatile private var appContext: Context? = null

  @Volatile
  private var primary: ProxyEndpoint =
    ProxyEndpoint.parse(ProxyEndpoint.DEFAULT_PRIMARY_ADDRESS)!!

  /** The proxy tried first: the primary, until recovery replaces it. */
  @Volatile private var active: ProxyEndpoint = primary

  /** Last backup that passed a real test (persisted), if any. */
  @Volatile private var lastHealthy: ProxyEndpoint? = null

  /** ZEUS candidates known so far (cache first, refreshed on recovery). */
  @Volatile private var candidates: List<ProxyEndpoint> = emptyList()

  private val recoveryRunning = AtomicBoolean(false)

  @Volatile private var lastRecoveryAtMs = 0L

  /**
   * Stores the app context (ZEUS cache + last-healthy prefs) and
   * loads what is already on disk. Safe to call from every entry
   * point (app, download worker); later calls only refresh.
   */
  fun init(context: Context) {
    appContext = context.applicationContext
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    lastHealthy = ProxyEndpoint.parse(prefs.getString(KEY_LAST_HEALTHY, null))
    val cached =
      BACKUP_COUNTRIES.flatMap { ZeusProxyList.loadCached(context, it).orEmpty() }
    if (cached.isNotEmpty()) candidates = dedupe(cached)
  }

  /**
   * Pushes the saved private-proxy address (older Settings value).
   * An unparsable/blank value falls back to the default — the four
   * sources must never silently go direct while the VPN bypass is
   * off, because direct is filtered/blocked for them. A changed
   * primary becomes the active proxy again (private first).
   */
  fun updateAddress(address: String?) {
    val parsed =
      ProxyEndpoint.parse(address.orEmpty())
        ?: ProxyEndpoint.parse(ProxyEndpoint.DEFAULT_PRIMARY_ADDRESS)!!
    if (parsed != primary) {
      primary = parsed
      active = parsed
    }
  }

  fun current(): ProxyEndpoint = active

  /**
   * Ordered fallback chain for proxy hosts: active first, then the
   * private primary, then the last healthy backup, then the ZEUS
   * candidates. OkHttp tries the next proxy inside the same request
   * when connecting through one fails. Never DIRECT.
   */
  fun chain(): List<ProxyEndpoint> {
    val out = ArrayList<ProxyEndpoint>()
    fun add(endpoint: ProxyEndpoint?) {
      if (endpoint != null && out.none { it.key() == endpoint.key() }) out.add(endpoint)
    }
    add(active)
    add(primary)
    add(lastHealthy)
    for (endpoint in candidates) add(endpoint)
    return out
  }

  /** The chain endpoint owning [host]:[port], for proxy auth answers. */
  fun credentialsFor(host: String, port: Int): ProxyEndpoint? =
    chain().firstOrNull { it.host.equals(host, ignoreCase = true) && it.port == port }

  /**
   * The active proxy just failed to connect. Kick off one
   * background recovery (throttled, single-flight): refresh the
   * ZEUS lists, test the candidates for real, connect the fastest
   * healthy one. A failure of a non-active chain entry needs no
   * recovery — the request already fell through to the next proxy.
   */
  fun onConnectFailed(failed: InetSocketAddress?) {
    if (AdultWorkerManager.bypassActive) return
    val failedEndpoint =
      failed?.let { credentialsFor(it.hostString.orEmpty(), it.port) } ?: return
    if (failedEndpoint.key() != active.key()) return
    val now = System.currentTimeMillis()
    if (now - lastRecoveryAtMs < RECOVERY_THROTTLE_MS) return
    if (!recoveryRunning.compareAndSet(false, true)) return
    lastRecoveryAtMs = now
    scope.launch {
      try {
        recover()
      } catch (_: Exception) {
        // Recovery is best effort; the chain keeps trying per request.
      } finally {
        recoveryRunning.set(false)
      }
    }
  }

  private suspend fun recover() {
    val context = appContext ?: return
    // Refresh the backup pool. The lists are fetched DIRECTLY
    // (raw.githubusercontent.com is not a proxy host and not an
    // adult host, so neither route would touch it anyway; a plain
    // client keeps that obvious and recursion-proof).
    val plainClient = OkHttpClient()
    val fetched = coroutineScope {
      BACKUP_COUNTRIES.map { country ->
        async {
          runCatching { ZeusProxyList.fetchCountry(context, country, plainClient) }
            .getOrElse { ZeusProxyList.loadCached(context, country).orEmpty() }
        }
      }.awaitAll()
    }.flatten()
    val pool = dedupe(fetched + candidates)
    if (pool.isNotEmpty()) candidates = pool

    // Test the private primary together with the pool: if the
    // primary is actually healthy (transient failure), it wins
    // ties and stays active.
    val toTest = dedupe(listOf(primary) + pool)
    val outcomes = ProxyTester.testProxies(toTest)
    val winner = ProxyTester.pickBest(primary, outcomes)
    if (winner == null) {
      DiagLogger.log("PROXY", "recovery: no healthy proxy in pool of ${toTest.size}")
      return
    }
    active = winner
    if (winner.key() != primary.key()) {
      lastHealthy = winner
      runCatching {
        context
          .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          .edit()
          .putString(KEY_LAST_HEALTHY, winner.toUrl())
          .apply()
      }
    }
    DiagLogger.log(
      "PROXY",
      "recovery: active proxy now ${winner.host}:${winner.port} " +
        "(pool ${toTest.size}, healthy ${outcomes.count { it.latencyMs != null }})",
    )
  }

  private fun dedupe(endpoints: List<ProxyEndpoint>): List<ProxyEndpoint> {
    val seen = mutableSetOf<String>()
    return endpoints.filter { seen.add(it.key()) }
  }
}

/**
 * The shared client's ProxySelector: the proxy chain for proxy
 * hosts only, [Proxy.NO_PROXY] for everything else (worker hosts,
 * normal anime, subscription check). While the VPN bypass is on,
 * proxy hosts also go direct. Never throws.
 */
class AdultProxyBackupSelector : ProxySelector() {
  override fun select(uri: URI?): List<Proxy> {
    return try {
      val host = uri?.host?.lowercase().orEmpty()
      if (host.isBlank() || AdultWorkerManager.bypassActive) {
        return listOf(Proxy.NO_PROXY)
      }
      if (!AdultHosts.isProxyHost(host)) return listOf(Proxy.NO_PROXY)
      AdultProxyBackup.chain().map { it.toJavaProxy() }
    } catch (_: Exception) {
      listOf(Proxy.NO_PROXY)
    }
  }

  override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
    runCatching {
      val address = sa as? InetSocketAddress
      DiagLogger.log(
        "PROXY",
        "connect-failed host=${uri?.host ?: "?"} " +
          "proxy=${address?.let { "${it.hostString}:${it.port}" } ?: "?"} " +
          "err=${ioe?.let { it::class.simpleName } ?: "?"}",
      )
      AdultProxyBackup.onConnectFailed(address)
    }
  }
}

/**
 * OkHttp proxy authenticator (407s). The shared instance answers
 * for every endpoint in the chain; [forEndpoint] answers for one
 * fixed endpoint (the throwaway test clients in [ProxyTester]).
 */
class AdultProxyBackupAuthenticator(
  private val fixed: ProxyEndpoint? = null,
) : OkHttpAuthenticator {
  override fun authenticate(route: Route?, response: Response): Request? {
    if (response.request.header("Proxy-Authorization") != null) return null
    val address = route?.proxy?.address() as? InetSocketAddress ?: return null
    val endpoint =
      fixed ?: AdultProxyBackup.credentialsFor(address.hostString.orEmpty(), address.port)
    if (endpoint == null || !endpoint.hasAuth) return null
    if (!endpoint.host.equals(address.hostString, ignoreCase = true) ||
      endpoint.port != address.port
    ) {
      return null
    }
    return response.request.newBuilder()
      .header(
        "Proxy-Authorization",
        Credentials.basic(endpoint.username!!, endpoint.password!!),
      )
      .build()
  }

  companion object {
    fun forEndpoint(endpoint: ProxyEndpoint): AdultProxyBackupAuthenticator =
      AdultProxyBackupAuthenticator(endpoint)
  }
}

/**
 * JVM-wide authenticator for SOCKS5 proxy logins (OkHttp never asks
 * its own authenticator for SOCKS). Answers only for chain
 * endpoints. Installed once from MehrAnimeApp.onCreate.
 */
object AdultProxyBackupJvmAuthenticator : JvmAuthenticator() {
  private val installed = AtomicBoolean(false)

  fun install() {
    if (!installed.compareAndSet(false, true)) return
    runCatching { JvmAuthenticator.setDefault(this) }
  }

  override fun getPasswordAuthentication(): PasswordAuthentication? {
    return try {
      val host = requestingHost ?: return null
      val endpoint = AdultProxyBackup.credentialsFor(host, requestingPort)
      if (endpoint == null || !endpoint.hasAuth) return null
      PasswordAuthentication(endpoint.username, endpoint.password!!.toCharArray())
    } catch (_: Exception) {
      null
    }
  }
}
