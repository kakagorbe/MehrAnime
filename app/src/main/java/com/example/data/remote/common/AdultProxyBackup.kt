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
 * Proxy backup whose PRIMARY hosts are the adult sources that
 * block Cloudflare egress IPs: XVideos, XNXX, Eporner and
 * xHamster (see [AdultHosts.PROXY_HOST_SUFFIXES] and their CDNs).
 * Every other adult host has a Cloudflare Worker
 * ([AdultWorkerInterceptor]) as its primary route. fix266: the
 * routes are primary, not exclusive — with the bypass OFF a
 * failed primary leg crosses once to the other route, so:
 *
 * - [AdultWorkerInterceptor] never wraps a proxy host on its
 *   primary leg, but a proxy host whose proxy leg failed retries
 *   once through the Worker loop.
 * - [AdultProxyBackupSelector] returns the chain for proxy hosts
 *   and, during a signalled proxy leg with the bypass OFF (the
 *   worker->proxy cross leg, and the primary proxy leg itself),
 *   for any adult host ([AdultHosts.isAdultHost]) — so a redirect
 *   from that leg to a different adult host (worker host included)
 *   stays on the chain instead of going direct. Redirects are
 *   followed downstream and never re-enter the application
 *   interceptor, so the selector is the only gate there. Every
 *   non-adult host — normal anime included — still gets
 *   [Proxy.NO_PROXY], signal or not. The selector also fails
 *   closed: an internal error while selecting still answers the
 *   chain for a proxy host (and, during a signalled leg with the
 *   bypass OFF, for any adult host), never [Proxy.NO_PROXY].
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
 * bypass is on (non-Iranian IP), the four sources go direct through
 * the VPN FIRST, exactly like the worker route — but direct is no
 * longer the only chance (fix264): when the direct attempt fails
 * (IOException, 403/429/5xx, blocked shell), [AdultWorkerInterceptor]
 * retries the same request once through this proxy chain, signalled
 * to the selector via [AdultProxyFallback]. A healthy direct answer
 * is never touched. While the bypass is OFF, adult hosts never go
 * direct: a failed primary leg crosses once to the other route
 * (fix266) and that cross leg is final.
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
   * Ordered fallback chain: active first, then the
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
    // fix264: during a bypass fallback the chain IS in use, so a
    // dead active proxy still deserves background recovery. Pure
    // bypass (direct only) keeps the old early return. fix266
    // cross legs run with the bypass OFF, so they never hit the
    // early return and recovery works there exactly as on the
    // primary proxy route.
    if (AdultWorkerManager.bypassActive && !AdultProxyFallback.isActive()) return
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
      "recovery: active proxy switched " +
        "(pool ${toTest.size}, healthy ${outcomes.count { it.latencyMs != null }})",
    )
  }

  private fun dedupe(endpoints: List<ProxyEndpoint>): List<ProxyEndpoint> {
    val seen = mutableSetOf<String>()
    return endpoints.filter { seen.add(it.key()) }
  }
}

/**
 * Per-thread signal that the CURRENT synchronous `chain.proceed`
 * is a leg that must ride the private-proxy chain even though
 * the plain selector rules would not send it there:
 *
 * - fix264: the proxy fallback leg of a bypass request whose
 *   direct attempt just failed (proxy host, bypass ON).
 * - fix266: the worker->proxy cross leg of a worker host whose
 *   whole Worker loop just failed (worker host, bypass OFF).
 * - fix266 (redirect closure): the primary proxy leg itself
 *   (proxy host, bypass OFF), signalled for the same reason —
 *   a redirect from it to a worker host must not go direct.
 *
 * The signal carries exactly ONE host — the host of the request
 * being retried — and only runs for that one leg. What the
 * selector does with it depends on the bypass: with the bypass
 * ON (fix264, unchanged) the chain answers only for that one
 * proxy host; with the bypass OFF the chain answers for any
 * adult host during the leg, because the leg's own redirects
 * land on other adult hosts without re-entering the interceptor
 * and must never fall back to direct. Non-adult hosts never get
 * the chain either way.
 *
 * Why a ThreadLocal is safe here:
 * - OkHttp application interceptors run synchronously: the retry
 *   `chain.proceed` in [AdultWorkerInterceptor] executes the
 *   whole downstream chain — route selection
 *   ([AdultProxyBackupSelector.select]) included — on the very
 *   thread that set this flag, before `proceed` returns. There
 *   is no thread hand-off inside a single call, for synchronous
 *   and asynchronous calls alike (an async call's dispatcher
 *   thread runs the interceptors itself).
 * - The flag is set immediately before that one `proceed` and
 *   removed in a `finally`, so it cannot outlive the leg: the
 *   next request that reuses this pooled dispatcher thread
 *   starts clean, and concurrent requests on other threads never
 *   see it.
 * - Even in the worst case (a hypothetical nested synchronous
 *   call on the same thread during the leg), the selector still
 *   gates on the host: with the bypass ON only the one signalled
 *   proxy host gets the chain; with the bypass OFF only adult
 *   hosts do (a nested worker-host call is wrapped to a Worker
 *   URL by the interceptor first, so the selector sees the
 *   Worker domain — non-adult — and answers [Proxy.NO_PROXY]
 *   exactly as usual). It can never send a normal-anime or any
 *   other non-adult host through the proxy, and it can never
 *   make an adult host go direct while the bypass is OFF.
 */
object AdultProxyFallback {
  // null = no leg running; "" = legacy host-less leg (proxy
  // hosts only, see the host-less withProxy below); anything
  // else = the one signalled host, lowercased.
  private val active = ThreadLocal<String>()

  fun isActive(): Boolean = active.get() != null

  /** True only when the running leg was signalled for [host]. */
  fun isActiveFor(host: String): Boolean {
    val signalled = active.get() ?: return false
    return signalled.isNotEmpty() && signalled == host.lowercase()
  }

  /**
   * True when a host-carrying leg is running (the legacy
   * host-less form does not count). With the bypass OFF the
   * selector uses this to keep the leg's redirects to other
   * adult hosts on the chain; with the bypass ON it changes
   * nothing (fix264 stays pinned to the signalled proxy host).
   */
  fun hasSignalledHost(): Boolean = !active.get().isNullOrEmpty()

  /**
   * True when the running leg may route the proxy host [host]:
   * signalled for exactly that host, or a legacy host-less leg.
   * The selector additionally gates on [AdultHosts.isProxyHost],
   * so the legacy form can still only ever route proxy hosts.
   */
  fun isActiveForProxyHost(host: String): Boolean =
    active.get() == "" || isActiveFor(host)

  /**
   * Runs [block] with the fallback flag set for exactly [host];
   * always clears it. A blank host signals nothing and just runs
   * the block, so a malformed request can never widen the flag.
   * (Bypass OFF, the selector widens a signalled leg to adult
   * redirect targets only — see the object doc; non-adult hosts
   * are never widened to.)
   */
  fun <T> withProxy(host: String, block: () -> T): T {
    val signalled = host.lowercase().trim()
    if (signalled.isEmpty()) return block()
    return withFlag(signalled, block)
  }

  /**
   * Legacy host-less form (fix264 callers): routes proxy hosts
   * only and never widens to adult redirect targets. New code
   * passes the request host so the leg is pinned to one host
   * (plus, bypass OFF, that leg's adult redirects).
   */
  fun <T> withProxy(block: () -> T): T = withFlag("", block)

  private fun <T> withFlag(flag: String, block: () -> T): T {
    val previous = active.get()
    active.set(flag)
    try {
      return block()
    } finally {
      if (previous == null) active.remove() else active.set(previous)
    }
  }
}

/**
 * The shared client's ProxySelector: the proxy chain for proxy
 * hosts, [Proxy.NO_PROXY] for everything else (normal anime,
 * subscription check). While the VPN bypass is on, proxy hosts
 * go direct — except during the one fallback leg signalled by
 * [AdultProxyFallback] (fix264), where the chain answers for
 * exactly the signalled host; bypass-ON behaviour is unchanged
 * by fix266. With the bypass OFF, during a signalled proxy leg
 * (the primary proxy leg or the worker->proxy cross leg) any
 * adult host gets the chain, so a redirect from that leg to a
 * different adult host — worker host included — never goes
 * direct (redirects never re-enter the application interceptor,
 * so this selector is the only gate). Outside a signalled leg
 * a worker host is [Proxy.NO_PROXY], which is correct because
 * the interceptor wraps it to a Worker URL before route
 * selection; every non-adult host is always [Proxy.NO_PROXY].
 *
 * fix266 (final): selection fails closed, never direct. The host
 * and its proxy/adult classification (plus the bypass and signal
 * state the catch needs) are resolved BEFORE the try, so an
 * internal error inside selection can still answer the chain
 * for a proxy host — and, during a signalled leg with the
 * bypass OFF, for any adult host — instead of leaking that
 * request direct via [Proxy.NO_PROXY]. A non-adult host still
 * gets [Proxy.NO_PROXY] on error, exactly as on success. If
 * even building the chain in the catch fails, that error
 * propagates and the request fails honestly rather than going
 * direct.
 */
class AdultProxyBackupSelector : ProxySelector() {
  override fun select(uri: URI?): List<Proxy> {
    val host = uri?.host?.lowercase().orEmpty()
    val proxyHost = host.isNotBlank() && AdultHosts.isProxyHost(host)
    val adultHost = host.isNotBlank() && AdultHosts.isAdultHost(host)
    val bypassActive = AdultWorkerManager.bypassActive
    val signalledLeg = AdultProxyFallback.hasSignalledHost()
    return try {
      if (host.isBlank()) return listOf(Proxy.NO_PROXY)
      if (proxyHost) {
        if (bypassActive &&
          !AdultProxyFallback.isActiveForProxyHost(host)
        ) {
          return listOf(Proxy.NO_PROXY)
        }
        return AdultProxyBackup.chain().map { it.toJavaProxy() }
      }
      // fix266, bypass OFF, signalled proxy leg (primary proxy
      // leg or worker->proxy cross leg): any adult host gets
      // the chain. Proxy hosts already returned above, so this
      // is what keeps the leg's own request (cross leg: the
      // signalled worker host) and its redirects to other adult
      // hosts — above all a worker host, which the interceptor
      // never sees because redirects are followed downstream —
      // off the direct route. Never with the bypass on (fix264:
      // there the chain stays pinned to the signalled proxy
      // host and adult redirects ride the VPN direct, as
      // before), and never for a non-adult host: normal anime
      // falls through to NO_PROXY below, signal or not.
      if (!bypassActive && adultHost && signalledLeg) {
        return AdultProxyBackup.chain().map { it.toJavaProxy() }
      }
      listOf(Proxy.NO_PROXY)
    } catch (_: Exception) {
      // Fail closed (see the class doc): a proxy host, and an
      // adult host during a signalled leg with the bypass OFF,
      // get the chain on an internal selection error too —
      // never a silent direct leak. Non-adult hosts keep
      // NO_PROXY. Classification was resolved before the try,
      // so it is available here even if selection itself threw.
      if (proxyHost || (!bypassActive && adultHost && signalledLeg)) {
        AdultProxyBackup.chain().map { it.toJavaProxy() }
      } else {
        listOf(Proxy.NO_PROXY)
      }
    }
  }

  override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
    runCatching {
      val address = sa as? InetSocketAddress
      DiagLogger.log(
        "PROXY",
        "connect-failed host=${uri?.host ?: "?"} " +
          "err=${ioe?.let { DiagLogger.errLabel(it) } ?: "?"}",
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
