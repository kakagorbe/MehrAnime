package com.example.data.remote.common

import com.example.data.remote.streaming.StreamingSource
import java.io.IOException
import java.net.Authenticator as JvmAuthenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Authenticator as OkHttpAuthenticator
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * 1.0.41: in-app proxy for the Adults section ONLY. Normal anime
 * traffic stays DIRECT — the proxy is never used for it.
 *
 * Amin's own proxy (verified live from the VM 2026-12-04: hanime.tv
 * 200 in 1.6 s, RedTube API 200 in 2.2 s with real JSON). Plain HTTP
 * proxy, no auth. The address lives in Settings (editable, no new
 * build when it changes); [ProxyEndpoint.DEFAULT_PRIMARY_ADDRESS] is
 * the default.
 *
 * How it works: ONE shared OkHttp client serves the whole app (see
 * [NetworkModule]), and this file's [AdultProxySelector] is that
 * client's ProxySelector. OkHttp consults the selector per request,
 * so a toggle/address change applies to the very next adult request
 * with no restart and no client rebuild. The selector only ever
 * returns proxies for [AdultProxyHosts.isAdultHost] — everything
 * else gets [Proxy.NO_PROXY].
 *
 * Fallback chain ([AdultProxyState.chain]): the ACTIVE proxy first
 * (the pinned/test winner, else the primary), then the primary when
 * it is not the active one, then the picked country's ZEUS list in
 * order. OkHttp tries the selector's proxies in sequence until one
 * connects (documented OkHttp behaviour), so a dead proxy fails
 * over to the next one inside the same request — never silently to
 * DIRECT (direct is filtered anyway). A dead proxy costs one
 * connect timeout (15 s) before the next is tried; the best-proxy
 * test is the fast path to a working first proxy.
 *
 * Auth: HTTP proxies authenticate through OkHttp's
 * [AdultProxyAuthenticator] (Proxy-Authorization header); SOCKS5
 * proxies authenticate through the JVM default
 * [AdultProxyJvmAuthenticator] (OkHttp never asks its own
 * authenticator for SOCKS — the JDK socket code asks the JVM one).
 * Credentials are looked up by proxy host:port from the live state
 * and are never logged.
 *
 * Privacy, plainly: a proxy sees the requested DOMAINS (CONNECT
 * hostnames) but HTTPS content stays encrypted end to end. The
 * primary is Amin's own; the ZEUS backups are PUBLIC shared proxies
 * (credentials in the open, anyone can use them, any entry can be
 * slow or die without notice) — that is why they are backup-only.
 */
/**
 * The live proxy state, read by [AdultProxySelector] (and both
 * authenticators) on every request. [MainShell] pushes the Settings
 * values here whenever the toggle/address/country/selection changes;
 * the Settings screen pushes a freshly fetched country list. The
 * default matches the default Settings (ON, Amin's proxy, country
 * DE, no pinned backup, empty list), so the proxy is correct even
 * before MainShell runs (e.g. a process started in the player).
 *
 * Chain order ([chain]): the ACTIVE proxy first — the pinned/test
 * winner ([selectedBackup]) when one is set, else the primary — then
 * the primary when it is not the active one, then the picked
 * country's ZEUS list in order (deduped). "Auto" means no pinned
 * backup, so the primary is first and the list follows. The WebView
 * override takes only the active proxy ([webViewEndpoint]).
 */
data class AdultProxyState(
  val enabled: Boolean = true,
  val primary: ProxyEndpoint? =
    ProxyEndpoint.parse(ProxyEndpoint.DEFAULT_PRIMARY_ADDRESS),
  val country: String = ZeusProxyList.DEFAULT_COUNTRY,
  val selectedBackup: ProxyEndpoint? = null,
  val countryProxies: List<ProxyEndpoint> = emptyList(),
) {
  /** The proxy tried first for an adult request. */
  val active: ProxyEndpoint?
    get() = selectedBackup ?: primary

  /** Ordered fallback chain for [AdultProxySelector]. Never DIRECT. */
  fun chain(): List<ProxyEndpoint> {
    if (!enabled) return emptyList()
    val ordered = ArrayList<ProxyEndpoint>()
    val seen = mutableSetOf<String>()
    fun add(endpoint: ProxyEndpoint?) {
      if (endpoint != null && seen.add(endpoint.key())) ordered.add(endpoint)
    }
    add(active)
    add(primary)
    for (endpoint in countryProxies) add(endpoint)
    return ordered
  }

  /** The single proxy the WebView override takes, or null when off.
   *
   * 1.0.43: also null while the VPN bypass is active (the device IP
   * is not Iranian) — the WebView must go direct through the VPN
   * like everything else. Both override call sites (MainShell and
   * HanimeWebSigner) read this, so one check covers both. */
  fun webViewEndpoint(): ProxyEndpoint? =
    if (enabled && !AdultProxyConfigHolder.bypassActive) active else null

  /** Credentials for a proxy host:port, or null (OkHttp + JVM auth). */
  fun credentialsFor(host: String, port: Int): ProxyEndpoint? {
    val h = host.lowercase()
    // chain() is empty when the proxy is off, so nothing answers then.
    return chain().firstOrNull {
      it.hasAuth && it.host.lowercase() == h && it.port == port
    }
  }

  /**
   * Credentials for a proxy host (no port — the WebView auth callback
   * only gives the host). Matches the first endpoint on that host.
   */
  fun credentialsForHost(host: String): ProxyEndpoint? {
    val h = host.lowercase()
    return chain().firstOrNull { it.hasAuth && it.host.lowercase() == h }
  }
}

object AdultProxyConfigHolder {
  @Volatile var current: AdultProxyState = AdultProxyState()

  /**
   * 1.0.43: VPN bypass — true when the device's public IP is NOT
   * Iranian (a VPN is on, see [VpnDetector]). While true, adult
   * traffic goes DIRECT through the VPN instead of the in-app
   * proxy. In-memory only, default false (proxy on). The master
   * proxy toggle still wins: when it is OFF nothing is proxied
   * anyway, bypass or not.
   */
  @Volatile var bypassActive: Boolean = false
    private set

  private val _bypassActiveFlow = MutableStateFlow(false)

  /** Flow of [bypassActive] — MainShell re-applies the WebView override on change. */
  val bypassActiveFlow: StateFlow<Boolean> = _bypassActiveFlow.asStateFlow()

  /** Sets the bypass; only notifies when the value actually changes. */
  fun updateBypass(active: Boolean) {
    synchronized(this) {
      if (bypassActive == active) return
      bypassActive = active
      _bypassActiveFlow.value = active
    }
  }

  /**
   * 1.0.43: whether automatic VPN detection is on (Settings toggle,
   * default ON). Pushed by MainShell from the Settings. When OFF,
   * [VpnDetector] does nothing and the bypass stays off — plain
   * 1.0.41 behaviour.
   */
  @Volatile var autoDetectVpn: Boolean = true

  fun updateAutoDetect(enabled: Boolean) {
    autoDetectVpn = enabled
  }

  /** Replaces the whole state (MainShell, on any Settings change). */
  fun update(state: AdultProxyState) {
    synchronized(this) { current = state }
  }

  /** Replaces just the fetched country list (Settings screen / MainShell cache load). */
  fun updateCountryProxies(proxies: List<ProxyEndpoint>) {
    synchronized(this) { current = current.copy(countryProxies = proxies) }
  }
}

/**
 * Which hosts belong to the Adults section. Two layers:
 *
 * 1. Static suffixes — every page/API/CDN host the adult sources are
 *    known to use (enumerated from the code + live checks 2026-12-04:
 *    `*.xvideos-cdn.com` / `*.xnxx-cdn.com` thumbs, HStream's five
 *    stream-domain suffixes from the live player API, Hanime m3u8s on
 *    `hanime.tv` / `hanime-cdn.com` / `m3u8s.highwinds-cdn.com`,
 *    WatchHentai MP4s on `hstorage.xyz`). A host matches when it IS a
 *    suffix or a subdomain of one — never a substring of an unrelated
 *    host (`nothanime.tv` does not match `hanime.tv`).
 * 2. [rememberStreamHost] — hosts of adult stream URLs seen at
 *    resolve/playback/download time. Covers hosts no static list can
 *    know (HentaiMama/WatchHentai MP4 hosts from embed pages, rotated
 *    CDNs). In-memory only; re-registered on every resolve.
 *
 * WHEN A NEW ADULT SOURCE LANDS, extend the suffix list here (and
 * [ADULT_STREAMING_SOURCES]) — otherwise its traffic goes direct and
 * stays filtered. `freepornvideos.xxx` / `fpvcdn.com` are listed for
 * the 1.0.40 source (FreePornVideos).
 */
object AdultProxyHosts {
  private val ADULT_HOST_SUFFIXES =
    setOf(
      // Hentai — pages, APIs, CDNs.
      "hanime.tv",
      "hanime-cdn.com",
      "highwinds-cdn.com",
      "freeanimehentai.net",
      "watchhentai.net",
      "hstorage.xyz",
      "hentaimama.io",
      "hstream.moe",
      // 1.0.56: Oppai.stream — search API + myspacecat CDN (the
      // WebM and .vtt live on s1.myspacecat.pictures; the suffix
      // match covers every sN subdomain).
      "oppai.stream",
      "myspacecat.pictures",
      // 1.0.57: Hentaigasm — site + mirrors (video file on hgasm2/
      // hgasm3, preview thumbs on hgasm1).
      "hentaigasm.com",
      "hgasm1.com",
      "hgasm2.com",
      "hgasm3.com",
      "ane-h.xyz",
      "imoto-h.xyz",
      "musume-h.xyz",
      "rorikon-h.xyz",
      "shoujo-h.org",
      // 1.0.58: HentaiPlay — site + the hentaiplanet.info file
      // host (the direct MP4s live there, not on the site).
      "hentaiplay.net",
      "hentaiplanet.info",
      // 1.0.58: PornTrex — site + the pcdn.cdntrex.com CDN the
      // session-resolved MP4s land on (a different domain than
      // the site, so it needs its own suffix).
      "porntrex.com",
      "pcdn.cdntrex.com",
      // 1.0.58: YouJizz — site + mobile file/picture/HLS CDNs
      // (all end in .youjizz.com, covered by the one suffix).
      "youjizz.com",
      // 1.0.58: Tube8 — site + Aylo CDNs (ev-ph.t8cdn.com MP4s,
      // pix-cdn77.t8cdn.com thumbs — both end in .t8cdn.com).
      "tube8.com",
      "t8cdn.com",
      // 1.0.58: Thumbzilla — site + Aylo CDNs (ev-ph/ev-h-ph/fi1
      // -ph.ypncdn.com — all end in .ypncdn.com).
      "thumbzilla.com",
      "ypncdn.com",
      // 1.0.58: TNAFlix — site; its cdnl.tnaflix.com file host
      // ends in .tnaflix.com, covered by the one suffix.
      "tnaflix.com",
      // Sex-video — pages and APIs.
      "pornhub.com",
      "redtube.com",
      "eporner.com",
      "xvideos.com",
      "xnxx.com",
      "xhamster.com",
      "hqporner.com",
      "freepornvideos.xxx",
      // Sex-video — thumbs and direct MP4/HLS CDNs.
      "phncdn.com",
      "rdtcdn.com",
      "bigcdn.cc",
      "xhcdn.com",
      "xvideos-cdn.com",
      "xnxx-cdn.com",
      "fpvcdn.com",
      // Comics (1.0.71) — nhentai API + image hosts (t./i. are
      // subdomains, covered by the suffix), manhwa18 site + image
      // CDN (min. covered) and its chapter-image host.
      "nhentai.net",
      "manhwa18.net",
      "pornwa.us",
      // Comics (1.0.72) — e-hentai site, cover host and the
      // signed page-image hosts (random *.hath.network
      // subdomains, covered by the suffix); 3hentai site + image
      // CDN (s1. covered); hentaifox site + image CDN (i/i2/i3
      // covered — its CDN refuses direct datacenter IPs, so this
      // route matters); mangadistrict site + cover/chapter CDN
      // (cdn. covered).
      "e-hentai.org",
      "ehgt.org",
      "hath.network",
      "3hentai.net",
      "hentaifox.com",
      "hentaifoxcd.com",
      "mangadistrict.com",
      // Comics (1.0.73) — doujins site + signed-image host
      // (static. covered); the four nhentai-catalogue mirrors and
      // their image CDNs (supercdn.site serves imhentai.to and
      // nhentai.to covers/pages; i5.nhentaimg.com serves
      // nhentai.xxx; m11.hentaiera.com is covered by its suffix).
      "doujins.com",
      "imhentai.to",
      "supercdn.site",
      "nhentai.to",
      "nhentai.xxx",
      "nhentaimg.com",
      "hentaiera.com",
      // Comics (1.0.74) — multporn site/images, hentairead site
      // + readimg page CDN, and the 3hentai.to mirror + its
      // image host.
      "multporn.net",
      "hentairead.moe",
      "readimg.site",
      "3hentai.to",
      "3-hentai.xyz",
      // Comics (1.0.76) — hdporncomics site + its l./im./e./
      // image. page-image hosts, covered by the one suffix.
      "hdporncomics.com",
      // Animation (1.0.83) — dedicated sources, their CDNs, and
      // redirect/media hosts proven live through the proxy.
      "rule34video.com",
      "boomio-cdn.com",
      "porn3dx.com",
      "rulevid.com",
      "ahcdn.com",
      "userfiles.net",
      "gdvid.info",
      "hentaidoge.org",
      // Animation (1.0.84) — rule34.tube site, posters and
      // get_file on the bare domain, final media on
      // cdn.rule34.tube (subdomain, covered by the suffix).
      // Eporner animation needs no new suffix: "eporner.com"
      // above already covers www, static-eu-cdn (posters),
      // vid-*-cdn (MP4s), dash-*-cdn (HLS) and imggen.
      "rule34.tube",
    )

  private val dynamicHosts = Collections.synchronizedSet(mutableSetOf<String>())

  /**
   * 1.0.53: registers the host of the subscription Worker's URL, so
   * the key check ([SubscriptionKeyChecker]) goes through the same
   * route as adult traffic: the proxy chain while the proxy is on,
   * DIRECT while the VPN bypass is on. The Worker host is one fixed
   * host — exact match only, never a suffix. No-op when unparseable.
   */
  fun rememberSubscriptionWorkerHost(url: String?) {
    val host =
      runCatching { URI(url.orEmpty()).host?.lowercase().orEmpty() }.getOrDefault("")
    if (host.isNotBlank() && "." in host) dynamicHosts.add(host)
  }

  /** Registers the host of one adult stream/download URL (no-op when unparseable). */
  fun rememberStreamHost(url: String?) {
    val host =
      runCatching { URI(url.orEmpty()).host?.lowercase().orEmpty() }.getOrDefault("")
    if (host.isNotBlank() && "." in host) dynamicHosts.add(host)
  }

  fun isAdultHost(host: String?): Boolean {
    val h = host?.lowercase().orEmpty()
    if (h.isBlank()) return false
    if (h in dynamicHosts) return true
    return ADULT_HOST_SUFFIXES.any { suffix -> h == suffix || h.endsWith(".$suffix") }
  }
}

/**
 * Adult [StreamingSource]s — the gate for dynamic host registration
 * at playback/download time. Extend when a new adult source lands
 * (e.g. FREEPORNVIDEOS in 1.0.40); normal sources must never be here.
 */
val ADULT_STREAMING_SOURCES =
  setOf(
    StreamingSource.HANIME,
    StreamingSource.WATCHHENTAI,
    StreamingSource.HENTAIMAMA,
    StreamingSource.HSTREAM,
    StreamingSource.OPPAISTREAM, // 1.0.56: 5th hentai source
    StreamingSource.HENTAIGASM, // 1.0.57: 6th hentai source
    StreamingSource.HENTAIPLAY, // 1.0.58: 7th hentai source
    StreamingSource.PORNHUB,
    StreamingSource.REDTUBE,
    StreamingSource.EPORNER,
    StreamingSource.XVIDEOS,
    StreamingSource.XNXX,
    StreamingSource.XHAMSTER,
    StreamingSource.HQPORNER,
    StreamingSource.FREEPORNVIDEOS, // 1.0.40: 8th sex-video source
    StreamingSource.PORNTREX, // 1.0.58: 9th sex-video source
    StreamingSource.YOUJIZZ, // 1.0.58: 10th sex-video source
    StreamingSource.TUBE8, // 1.0.58: 11th sex-video source
    StreamingSource.THUMBZILLA, // 1.0.58: 12th sex-video source
    StreamingSource.TNAFLIX, // 1.0.58: 13th sex-video source
    StreamingSource.RULE34VIDEO, // 1.0.83: animation
    StreamingSource.PORN3DX, // 1.0.83: animation
    StreamingSource.RULEVID, // 1.0.83: animation
    StreamingSource.RULE34TUBE, // 1.0.84: animation
  )

val StreamingSource.isAdultSource: Boolean
  get() = this in ADULT_STREAMING_SOURCES

/**
 * The shared client's ProxySelector (see [NetworkModule]): the
 * fallback chain for adult hosts, [Proxy.NO_PROXY] for everything
 * else. Never throws — any surprise degrades to DIRECT, never a
 * crash. OkHttp tries the returned proxies in sequence until one
 * connects; a dead proxy fails the adult call over to the next one
 * inside the same request. There is deliberately NO silent fallback
 * to direct (the chain never contains it), because direct is
 * filtered anyway — when every proxy fails, the call fails with an
 * honest unreachable state.
 */
class AdultProxySelector : ProxySelector() {
  override fun select(uri: URI?): List<Proxy> {
    return try {
      val state = AdultProxyConfigHolder.current
      val host = uri?.host?.lowercase().orEmpty()
      // 1.0.43: VPN bypass — a non-Iranian IP means a VPN is on, so
      // adult traffic goes DIRECT through it (no double hop through
      // the in-app proxy).
      if (!state.enabled || AdultProxyConfigHolder.bypassActive || host.isBlank()) {
        return listOf(Proxy.NO_PROXY)
      }
      if (!AdultProxyHosts.isAdultHost(host)) return listOf(Proxy.NO_PROXY)
      val chain = state.chain().map { it.toJavaProxy() }
      if (chain.isEmpty()) listOf(Proxy.NO_PROXY) else chain
    } catch (_: Exception) {
      listOf(Proxy.NO_PROXY)
    }
  }

  override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
    // 1.0.46: a dead proxy in the chain is invisible otherwise —
    // the call just fails with its own IOException. Log which proxy
    // died (a SocketAddress carries no credentials). Never throws.
    runCatching {
      val proxy =
        (sa as? InetSocketAddress)?.let { "${it.hostString}:${it.port}" } ?: "?"
      DiagLogger.log(
        "PROXY",
        "connect-failed host=${uri?.host ?: "?"} proxy=$proxy " +
          "err=${ioe?.let { it::class.simpleName } ?: "?"}",
      )
    }
    // No-op otherwise: a failed proxy connection surfaces as the
    // call's own IOException, which the callers already map to
    // unreachable.
  }
}

/**
 * OkHttp proxy authenticator for HTTP proxies (the shared client's
 * `proxyAuthenticator`). Answers the proxy's 407 — and OkHttp's
 * preemptive call before every CONNECT — with a
 * `Proxy-Authorization` header built from the live state's
 * credentials for that proxy's host:port. Returns null when the
 * header is already present (no 407 loop on bad credentials) or no
 * credentials exist for the proxy. Never logs anything.
 */
class AdultProxyAuthenticator : OkHttpAuthenticator {
  override fun authenticate(route: Route?, response: Response): Request? {
    if (response.request.header("Proxy-Authorization") != null) return null
    val address = route?.proxy?.address() as? InetSocketAddress ?: return null
    val endpoint =
      AdultProxyConfigHolder.current.credentialsFor(address.hostString, address.port)
        ?: return null
    val user = endpoint.username ?: return null
    val pass = endpoint.password ?: return null
    return response.request.newBuilder()
      .header("Proxy-Authorization", Credentials.basic(user, pass))
      .build()
  }

  companion object {
    /**
     * Single-endpoint variant for throwaway clients ([ProxyTester]):
     * the credentials come from that endpoint, not the holder.
     */
    fun forEndpoint(endpoint: ProxyEndpoint): OkHttpAuthenticator =
      OkHttpAuthenticator { _, response ->
        if (response.request.header("Proxy-Authorization") != null) {
          null
        } else {
          val user = endpoint.username
          val pass = endpoint.password
          if (user == null || pass == null) {
            null
          } else {
            response.request.newBuilder()
              .header("Proxy-Authorization", Credentials.basic(user, pass))
              .build()
          }
        }
      }
  }
}

/**
 * JVM-wide authenticator for SOCKS5 proxy logins (and for
 * HttpURLConnection proxy auth). OkHttp never asks its own
 * authenticator for SOCKS — the JDK socket code asks the JVM
 * default instead — so this is installed once at app start (from
 * MehrAnimeApp.onCreate). It answers ONLY when the requesting host:port
 * matches a known proxy endpoint in the live state; everything else
 * gets null. Never logs anything.
 */
object AdultProxyJvmAuthenticator : JvmAuthenticator() {
  private val installed = AtomicBoolean(false)

  fun install() {
    if (!installed.compareAndSet(false, true)) return
    runCatching { JvmAuthenticator.setDefault(this) }
  }

  override fun getPasswordAuthentication(): PasswordAuthentication? {
    return try {
      val host = requestingHost ?: return null
      val endpoint =
        AdultProxyConfigHolder.current.credentialsFor(host, requestingPort)
          ?: return null
      val user = endpoint.username ?: return null
      val pass = endpoint.password ?: return null
      PasswordAuthentication(user, pass.toCharArray())
    } catch (_: Exception) {
      null
    }
  }
}
