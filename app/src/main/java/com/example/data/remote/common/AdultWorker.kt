package com.example.data.remote.common

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import com.example.data.remote.streaming.StreamingSource
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Adult traffic through Amin's Cloudflare Workers (replaces the old
 * old in-app routing entirely
 * in the app).
 *
 * Contract with each Worker: an adult request for target T is sent to
 * `https://<worker>/?u=<URL-encoded T>`. The Worker follows/returns
 * redirects with a rewritten Location (so OkHttp's redirect follow
 * lands back on a Worker URL and is never double-wrapped), supports
 * Range and video streaming, and answers `/?health=1` with 200.
 *
 * Worker addresses are NOT in the app. They live, obfuscated, in a
 * public repo file ([LIST_URLS], file `nodes.txt`): one address per
 * line, encoded as reverse(Base64(XOR(utf8(address), key))) with the
 * fixed key below (obfuscation only, not secrecy). On every app entry
 * the file is re-read, decoded, and one Worker is picked at random
 * for the session; a broken Worker (network error / 5xx / timeout)
 * falls over to the next one inside the same request and the winner
 * becomes current. If the file cannot be read, the last cached list
 * is used; if there is no list at all, adult requests fail honestly
 * with an IOException — never a silent direct fallback while the
 * Worker should be on.
 *
 * Behaviour kept from before: VPN detection ([VpnDetector]) —
 * a non-Iranian IP means a VPN is on, so adult traffic goes direct
 * through the VPN FIRST; a normal (Iranian) IP keeps the Worker on.
 * Only adult hosts ([AdultHosts]) are routed; normal anime always
 * stays direct.
 *
 * fix264 (device log vc149: VPN on in SE, feeds fine, but xnxx and
 * tube8 detail pages failed 5x each with a direct IOException and
 * no fallback at all): bypass direct is now only the FIRST leg.
 * When it fails — IOException (not a cancellation, repeatable
 * body), 403/429/5xx, or a blocked shell — the same request is
 * retried once on its normal route: worker hosts through the
 * Worker loop below, proxy hosts through the private-proxy chain
 * (signalled via [AdultProxyFallback]). A healthy direct answer is
 * returned untouched. The reverse rule is unchanged: while the
 * bypass is OFF, adult traffic never falls back to direct.
 *
 * Exception (Amin's decision): XVideos, XNXX, Eporner and xHamster
 * block Cloudflare egress IPs, so their hosts/CDNs
 * ([AdultHosts.PROXY_HOST_SUFFIXES]) are NOT wrapped here — they go
 * through the private-proxy backup ([AdultProxyBackup]) instead.
 * Every host has exactly one fallback route; the routes never
 * interfere.
 */

/** Which hosts belong to the Adults section (static suffixes + dynamic). */
object AdultHosts {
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
      // fix218: covers moved to s1.3hentai.xyz — without this
      // suffix they loaded direct (filtered/black) while the
      // list itself came through the Worker fine.
      "3hentai.xyz",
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
      // redirect/media hosts proven live.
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

  /**
   * The ONLY hosts on the private-proxy backup route: the four
   * sources that block Cloudflare egress IPs (XVideos, XNXX,
   * Eporner, xHamster) and their page/poster/media CDNs, plus
   * (fix218) the two comic cover CDNs that refuse datacenter IPs
   * outright — hentaifox's i3.hentaifoxcd.com and supercdn.site
   * (imhentai.to / nhentai.to covers) answered 403 through the
   * Worker, so their covers ride the proxy chain instead. Only
   * the cover CDNs move; the comic sites themselves stay on the
   * Worker route. Eporner's subdomains (www, static-eu-cdn
   * posters, vid-*-cdn MP4s, dash-*-cdn HLS, imggen) are covered
   * by "eporner.com". Everything else adult is on the Worker
   * route.
   */
  val PROXY_HOST_SUFFIXES =
    setOf(
      "eporner.com",
      "xvideos.com",
      "xnxx.com",
      "xhamster.com",
      "xhcdn.com",
      "xvideos-cdn.com",
      "xnxx-cdn.com",
      // fix218: comic cover CDNs that 403 datacenter IPs.
      "hentaifoxcd.com",
      "supercdn.site",
      // fix238: hosts the Workers cannot serve any more
      // (health check 2026-12-13): HentaiMama answers both
      // Workers with a Cloudflare 403 challenge while the
      // private proxy serves the full flow; e-hentai has a
      // temporary IP ban on both Workers (the ban page is a
      // 200, so worker fallback never fires) while the
      // proxy is clean — its cover host and signed page
      // hosts ride along so covers/pages stay on one route;
      // HQPorner challenges every route today, the proxy
      // chain is its best remaining chance and no worse
      // than the Worker 403 it replaces.
      "hentaimama.io",
      "e-hentai.org",
      "ehgt.org",
      "hath.network",
      "hqporner.com",
    )

  /** Sources whose dynamic stream hosts belong on the proxy route. */
  private val PROXY_SOURCES =
    setOf(
      StreamingSource.EPORNER,
      StreamingSource.XVIDEOS,
      StreamingSource.XNXX,
      StreamingSource.XHAMSTER,
      // fix238: their site hosts moved to the proxy route
      // above, so unknown/rotated media CDNs of theirs must
      // ride the same route (links can be IP-bound).
      StreamingSource.HENTAIMAMA,
      StreamingSource.HQPORNER,
    )

  private val dynamicWorkerHosts =
    Collections.synchronizedSet(mutableSetOf<String>())
  private val dynamicProxyHosts =
    Collections.synchronizedSet(mutableSetOf<String>())

  /**
   * Registers the host of one adult stream/download URL on exactly
   * one route (no-op when unparseable): proxy route when the host
   * matches [PROXY_HOST_SUFFIXES] or the stream came from one of
   * the four proxy sources (unknown/rotated CDN of theirs — its
   * links can be IP-bound to the proxy leg), worker route
   * otherwise. A proxy registration wins over an earlier worker
   * registration of the same host, never the reverse.
   */
  fun rememberStreamHost(url: String?, source: StreamingSource? = null) {
    val host =
      runCatching { URI(url.orEmpty()).host?.lowercase().orEmpty() }.getOrDefault("")
    if (host.isBlank() || "." !in host) return
    if (matchesSuffix(host, PROXY_HOST_SUFFIXES) || source in PROXY_SOURCES) {
      dynamicProxyHosts.add(host)
      dynamicWorkerHosts.remove(host)
    } else if (host !in dynamicProxyHosts) {
      dynamicWorkerHosts.add(host)
    }
  }

  private fun matchesSuffix(host: String, suffixes: Set<String>): Boolean =
    suffixes.any { suffix -> host == suffix || host.endsWith(".$suffix") }

  /** True when [host] is on the private-proxy backup route. */
  fun isProxyHost(host: String?): Boolean {
    val h = host?.lowercase().orEmpty()
    if (h.isBlank()) return false
    if (h in dynamicProxyHosts) return true
    return matchesSuffix(h, PROXY_HOST_SUFFIXES)
  }

  /** True when [host] is an adult host on the Worker route. */
  fun isWorkerHost(host: String?): Boolean {
    val h = host?.lowercase().orEmpty()
    if (h.isBlank() || isProxyHost(h)) return false
    if (h in dynamicWorkerHosts) return true
    return matchesSuffix(h, ADULT_HOST_SUFFIXES)
  }

  fun isAdultHost(host: String?): Boolean = isProxyHost(host) || isWorkerHost(host)
}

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

/** Tag carrying the original (unwrapped) adult URL for diagnostics. */
data class AdultOriginalRequest(val url: String)

/** Coarse worker status for Settings (never shows which worker). */
data class AdultWorkerStatus(val hasWorker: Boolean = false, val workerCount: Int = 0)

object AdultWorkerManager {

  // Obfuscation key for nodes.txt lines (see file header). Not a secret.
  private const val XOR_KEY = "mW9xK2pQ7z"
  private const val PREFS = "adult_worker"
  private const val KEY_CACHE = "nodes_cache"

  /** The address file, primary + CDN mirror of the same repo file. */
  private val LIST_URLS =
    listOf(
      "https://raw.githubusercontent.com/kakagorbe/Mehrwork-/main/nodes.txt",
      "https://cdn.jsdelivr.net/gh/kakagorbe/Mehrwork-@main/nodes.txt",
    )

  private val lock = Any()
  @Volatile private var appContext: Context? = null
  @Volatile private var workers: List<String> = emptyList()
  @Volatile private var current: String? = null
  @Volatile private var servedAdultRequest = false

  // fix257: in-memory cooldown per worker (address -> elapsed
  // realtime ms when it may be tried first again). A worker
  // that just failed (network error / 5xx / 429 / blocked
  // shell) goes to the END of the order for COOLDOWN_MS
  // instead of being retried first on every request; when
  // every worker is cooling down the plain order is used, so
  // a request is never blocked by the cooldown itself. A
  // success clears the worker's cooldown at once. Nothing is
  // persisted and nothing here reaches the UI (no worker
  // name/number is ever shown).
  private val cooldownUntilMs = mutableMapOf<String, Long>()
  private const val COOLDOWN_MS = 90_000L

  /** True while a VPN is on (non-Iranian IP): worker off, direct. */
  @Volatile var bypassActive: Boolean = false
    private set

  private val _bypassActiveFlow = MutableStateFlow(false)
  val bypassActiveFlow: StateFlow<Boolean> = _bypassActiveFlow.asStateFlow()

  private val _statusFlow = MutableStateFlow(AdultWorkerStatus())
  val statusFlow: StateFlow<AdultWorkerStatus> = _statusFlow.asStateFlow()

  fun updateBypass(active: Boolean) {
    synchronized(lock) {
      if (bypassActive == active) return
      bypassActive = active
      _bypassActiveFlow.value = active
    }
  }

  /** Whether adult traffic should go through a Worker right now. */
  fun workerActive(): Boolean = !bypassActive

  fun currentWorker(): String? = current

  private val directClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .callTimeout(8, TimeUnit.SECONDS)
      .build()
  }

  /**
   * App entry: load the cached list instantly (random pick), then
   * re-read the repo file in the background and re-pick at random —
   * unless an adult request was already served, in which case the
   * current worker stays (media links can be IP-bound to it).
   */
  fun init(context: Context) {
    appContext = context.applicationContext
    synchronized(lock) {
      if (workers.isEmpty()) {
        val cached = loadCachedLocked()
        if (cached.isNotEmpty()) applyListLocked(cached, repick = true)
      }
    }
    CoroutineScope(Dispatchers.IO).launch { refreshListBlocking() }
  }

  /** Re-reads the repo file now; true when a fresh list was applied. */
  suspend fun refreshList(): Boolean = withContext(Dispatchers.IO) { refreshListBlocking() }

  private fun refreshListBlocking(): Boolean {
    for (url in LIST_URLS) {
      val text = fetchText(url) ?: continue
      val decoded = decodeList(text)
      if (decoded.isEmpty()) continue
      synchronized(lock) {
        saveCacheLocked(text)
        applyListLocked(decoded, repick = !servedAdultRequest)
      }
      DiagLogger.log("WORKER", "list refreshed count=${decoded.size}")
      return true
    }
    DiagLogger.log("WORKER", "list refresh failed, cached count=${workers.size}")
    return false
  }

  private fun fetchText(url: String): String? =
    try {
      val request = Request.Builder().url(url).header("User-Agent", "MehrAnime").build()
      directClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) null else response.body?.string()
      }
    } catch (_: Exception) {
      null
    }

  private fun loadCachedLocked(): List<String> {
    val ctx = appContext ?: return emptyList()
    val text =
      runCatching {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CACHE, null)
      }.getOrNull() ?: return emptyList()
    return decodeList(text)
  }

  private fun saveCacheLocked(text: String) {
    val ctx = appContext ?: return
    runCatching {
      ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_CACHE, text).apply()
    }
  }

  private fun applyListLocked(list: List<String>, repick: Boolean) {
    workers = list
    // fix257: cooldowns for workers no longer in the list die
    // with the old list.
    cooldownUntilMs.keys.retainAll(list.toSet())
    current =
      when {
        list.isEmpty() -> null
        repick || current !in list -> list.random()
        else -> current
      }
    _statusFlow.value = AdultWorkerStatus(current != null, list.size)
  }

  /** Decodes nodes.txt: one reverse(Base64(XOR(address))) per line. */
  fun decodeList(text: String): List<String> =
    text.lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") }
      .mapNotNull { decodeLine(it) }
      .distinct()
      .toList()

  private fun decodeLine(line: String): String? =
    try {
      val bytes = Base64.decode(line.reversed(), Base64.DEFAULT)
      val key = XOR_KEY.toByteArray(Charsets.UTF_8)
      val plain = ByteArray(bytes.size) { i ->
        (bytes[i].toInt() xor key[i % key.size].toInt()).toByte()
      }
      val address = String(plain, Charsets.UTF_8).trim().trimEnd('/')
      val parsed = address.toHttpUrlOrNull()
      if (parsed != null && parsed.scheme == "https" && "." in parsed.host) address else null
    } catch (_: Exception) {
      null
    }

  /** Wraps [target] for [worker]: `https://<worker>/?u=<encoded target>`. */
  fun wrapUrl(worker: String, target: String): String =
    worker.trimEnd('/') + "/?u=" + URLEncoder.encode(target, "UTF-8")

  /** True when [url] is already a Worker URL (redirect follow). */
  fun isWorkerUrl(url: okhttp3.HttpUrl): Boolean {
    if (url.queryParameter("u").isNullOrBlank()) return false
    return workers.any { it.toHttpUrlOrNull()?.host == url.host }
  }

  /** The original target inside a Worker URL, or null when not wrapped. */
  fun unwrapUrl(url: okhttp3.HttpUrl): String? {
    if (!isWorkerUrl(url)) return null
    val target = url.queryParameter("u")?.takeIf { it.isNotBlank() } ?: return null
    return target.takeIf { it.toHttpUrlOrNull() != null }
  }

  /**
   * Ordered workers for one request: current first, then the rest.
   * When no list is loaded yet (first entry, no cache), reads the
   * repo file synchronously on this (OkHttp) thread, bounded by the
   * direct client's timeouts. Empty = no worker available.
   */
  fun orderedWorkersBlocking(): List<String> {
    if (workers.isEmpty()) refreshListBlocking()
    synchronized(lock) {
      val cur = current
      if (cur == null || workers.isEmpty()) return emptyList()
      val plain = listOf(cur) + workers.filter { it != cur }
      // fix257: cooling-down workers last (relative order
      // kept); all cooling down = plain order, never empty.
      val now = SystemClock.elapsedRealtime()
      val ready = plain.filter { (cooldownUntilMs[it] ?: 0L) <= now }
      if (ready.isEmpty() || ready.size == plain.size) return plain
      return ready + plain.filter { it !in ready }
    }
  }

  /** fix257: [worker] just failed; deprioritise it for a while. */
  fun markCooldown(worker: String) {
    synchronized(lock) {
      cooldownUntilMs[worker] =
        SystemClock.elapsedRealtime() + COOLDOWN_MS
    }
  }

  /** The worker that just answered becomes current for the session. */
  fun promote(worker: String) {
    synchronized(lock) {
      servedAdultRequest = true
      // fix257: a worker that just answered is healthy again.
      cooldownUntilMs.remove(worker)
      if (worker in workers) current = worker
      _statusFlow.value = AdultWorkerStatus(current != null, workers.size)
    }
  }

  /**
   * Settings "switch worker": refresh the list, then pick a different
   * worker at random, health-checking candidates (`/?health=1`)
   * until one answers. False when no other healthy worker exists
   * (the current one is kept). Never reveals which worker it is.
   */
  suspend fun switchWorker(): Boolean =
    withContext(Dispatchers.IO) {
      refreshListBlocking()
      val candidates =
        synchronized(lock) {
          // fix257: cooling-down workers are health-checked last.
          val now = SystemClock.elapsedRealtime()
          workers.filter { it != current }.shuffled()
            .sortedBy { if ((cooldownUntilMs[it] ?: 0L) > now) 1 else 0 }
        }
      for (candidate in candidates) {
        if (healthOk(candidate)) {
          synchronized(lock) {
            cooldownUntilMs.remove(candidate)
            current = candidate
            _statusFlow.value = AdultWorkerStatus(true, workers.size)
          }
          DiagLogger.log("WORKER", "switched by user")
          return@withContext true
        }
      }
      false
    }

  private fun healthOk(worker: String): Boolean =
    try {
      val request =
        Request.Builder().url(worker.trimEnd('/') + "/?health=1")
          .header("User-Agent", "MehrAnime").build()
      directClient.newCall(request).execute().use { it.isSuccessful }
    } catch (_: Exception) {
      false
    }
}

/**
 * Application interceptor on the shared + image clients (the image
 * client is built from the shared one, so posters get exactly the
 * same routing and the same fix264 fallback): worker-host requests
 * are rewritten to the current Worker, with in-request fallback to
 * the next Worker on network error / 5xx / timeout. Proxy hosts
 * (the four Cloudflare-blocked sources) pass through unwrapped —
 * [AdultProxyBackupSelector] routes them through the private
 * proxy. Everything else (normal anime, subscription check, list
 * file, VPN trace) passes through direct and untouched.
 *
 * While the VPN bypass is on, adult requests go direct FIRST
 * (fix264): only a failed direct leg (IOException / 403 / 429 /
 * 5xx / blocked shell, repeatable body, not cancelled) retries the
 * same request once on its normal route — Workers for worker
 * hosts, the private-proxy chain for proxy hosts. A healthy
 * direct answer is returned exactly as received. While the bypass
 * is OFF nothing here ever falls back to direct.
 *
 * The final response's request URL is unwrapped back to the original
 * target, so callers that read `response.request.url` (redirect-
 * resolved media links) keep seeing the real URL, not the Worker.
 */
class AdultWorkerInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    if (AdultWorkerManager.isWorkerUrl(request.url)) {
      return unwrapResponse(chain.proceed(request))
    }
    val workerHost = AdultHosts.isWorkerHost(request.url.host)
    val proxyHost = !workerHost && AdultHosts.isProxyHost(request.url.host)
    if (!workerHost && !proxyHost) return chain.proceed(request)
    if (!AdultWorkerManager.workerActive()) {
      return bypassDirectFirst(chain, request, workerHost)
    }
    if (proxyHost) return chain.proceed(request)
    val workers = AdultWorkerManager.orderedWorkersBlocking()
    if (workers.isEmpty()) {
      throw IOException("Adult worker list unavailable")
    }
    return proceedViaWorkers(chain, request, workers)
  }

  /**
   * fix264: bypass leg. Direct first; on failure, one retry on the
   * host's normal route. Never loops: the fallback leg's answer or
   * error is final and honest.
   */
  private fun bypassDirectFirst(
    chain: Interceptor.Chain,
    request: Request,
    workerHost: Boolean,
  ): Response {
    val retryableBody = retryableBody(request)
    // Proxy hosts only: `Connection: close` on the direct leg so
    // its connection is never pooled and silently reused by the
    // proxy fallback leg (same host) instead of really going
    // through the proxy. Worker hosts need no such guard — the
    // fallback leg targets a different host. Trade-off: bypass
    // direct requests to proxy hosts lose keep-alive reuse.
    val directRequest =
      if (workerHost) {
        request
      } else {
        request.newBuilder().header("Connection", "close").build()
      }
    val directResponse =
      try {
        chain.proceed(directRequest)
      } catch (e: IOException) {
        if (!retryableBody || chain.call().isCanceled()) throw e
        DiagLogger.log(
          if (workerHost) "WORKER" else "PROXY",
          "bypass direct failed host=${request.url.host} " +
            "err=${DiagLogger.errLabel(e)}, fallback",
        )
        return fallbackAfterDirectFailure(chain, request, workerHost, e)
      }
    if (!retryableBody || chain.call().isCanceled() ||
      !isDirectFailure(directResponse)
    ) {
      return directResponse
    }
    DiagLogger.log(
      if (workerHost) "WORKER" else "PROXY",
      "bypass direct failed host=${request.url.host} " +
        "code=${directResponse.code}, fallback",
    )
    if (workerHost) {
      val workers = AdultWorkerManager.orderedWorkersBlocking()
      // No Worker to try: the direct answer stands as the honest
      // result instead of being replaced by a list error.
      if (workers.isEmpty()) return directResponse
      directResponse.close()
      return proceedViaWorkers(chain, request, workers)
    }
    directResponse.close()
    return proceedViaProxyFallback(chain, request, null)
  }

  /** Fallback leg after the direct attempt threw [directError]. */
  private fun fallbackAfterDirectFailure(
    chain: Interceptor.Chain,
    request: Request,
    workerHost: Boolean,
    directError: IOException,
  ): Response {
    if (!workerHost) return proceedViaProxyFallback(chain, request, directError)
    val workers = AdultWorkerManager.orderedWorkersBlocking()
    // No Worker to try: surface the original direct error, honest
    // and unmasked.
    if (workers.isEmpty()) throw directError
    return proceedViaWorkers(chain, request, workers)
  }

  /**
   * One retry of a proxy-host request through the private-proxy
   * chain. [AdultProxyFallback] tells the selector (same thread,
   * synchronous proceed) to answer with the chain despite the
   * bypass; it is cleared in a finally inside [withProxy].
   */
  private fun proceedViaProxyFallback(
    chain: Interceptor.Chain,
    request: Request,
    directError: IOException?,
  ): Response =
    AdultProxyFallback.withProxy {
      try {
        chain.proceed(request)
      } catch (e: IOException) {
        if (directError != null && e !== directError) {
          e.addSuppressed(directError)
        }
        throw e
      }
    }

  /**
   * True when a direct bypass answer is a failure worth one
   * fallback retry: 403/429/5xx, or a blocked shell. Everything
   * else (2xx media/JSON/HTML, 206 ranges, 3xx handled downstream,
   * honest 404/410) is returned untouched.
   */
  private fun isDirectFailure(response: Response): Boolean =
    response.code == 403 || response.code == 429 ||
      response.code in 500..599 || looksLikeBlockedShell(response)

  private fun retryableBody(request: Request): Boolean =
    request.body?.let { !it.isOneShot() && !it.isDuplex() } ?: true

  /**
   * The Worker loop, shared by the normal route (bypass off) and
   * the fix264 bypass fallback: current Worker first, fall over on
   * network error / 429 / 5xx / blocked shell, cooldown + promote
   * exactly as before. [workers] is non-empty (callers check).
   */
  private fun proceedViaWorkers(
    chain: Interceptor.Chain,
    request: Request,
    workers: List<String>,
  ): Response {
    val retryableBody = retryableBody(request)
    var lastError: IOException? = null
    for ((index, worker) in workers.withIndex()) {
      val last = index == workers.lastIndex
      val wrappedUrl =
        AdultWorkerManager.wrapUrl(worker, request.url.toString())
          .toHttpUrlOrNull() ?: continue
      val wrapped =
        request.newBuilder()
          .url(wrappedUrl)
          .tag(AdultOriginalRequest::class.java, AdultOriginalRequest(request.url.toString()))
          .build()
      try {
        val response = chain.proceed(wrapped)
        // fix257: 429 falls over to the next worker exactly
        // like 5xx (a rate-limited worker must not sink the
        // request while another worker can serve it). The
        // failed worker also cools down, so following requests
        // try a healthy worker first; the last worker's answer
        // is still returned as-is, cooldown or not.
        if ((response.code in 500..599 || response.code == 429) &&
          retryableBody && !chain.call().isCanceled()
        ) {
          AdultWorkerManager.markCooldown(worker)
          if (!last) {
            DiagLogger.log(
              "WORKER",
              "worker ${response.code} host=${request.url.host}, next worker",
            )
            response.close()
            continue
          }
        }
        // fix238: a 200 can still be a dead end — one Worker
        // serves Pornhub/Tube8/Thumbzilla as an empty shell
        // (200, no cards) while the other serves them whole,
        // and challenge/ban pages also arrive as 200/403.
        // The session picks a Worker at random, so without
        // this half the sessions saw those sources empty.
        // Peek (never consume) and fall to the next Worker;
        // the last Worker's answer is always returned as-is.
        if (!last && retryableBody && !chain.call().isCanceled() &&
          looksLikeBlockedShell(response)
        ) {
          // fix257: a blocked-shell worker cools down too.
          AdultWorkerManager.markCooldown(worker)
          DiagLogger.log(
            "WORKER",
            "worker shell host=${request.url.host} code=${response.code}, next worker",
          )
          response.close()
          continue
        }
        // fix257: a last-worker's 5xx/429 is returned as-is
        // but must not promote (promote clears the cooldown
        // just marked above and would crown a failing worker
        // as current).
        if (response.code !in 500..599 && response.code != 429) {
          AdultWorkerManager.promote(worker)
        }
        return unwrapResponse(response)
      } catch (e: IOException) {
        lastError = e
        // fix257: network/timeout failure cools this worker
        // down (unless the caller cancelled — that says
        // nothing about the worker's health).
        if (!chain.call().isCanceled()) {
          AdultWorkerManager.markCooldown(worker)
        }
        if (last || !retryableBody || chain.call().isCanceled()) throw e
        DiagLogger.log(
          "WORKER",
          "worker failed host=${request.url.host} err=${DiagLogger.errLabel(e)}, next worker",
        )
      }
    }
    throw lastError ?: IOException("Adult worker unavailable")
  }

  /**
   * True when an HTML answer is a block page rather than the
   * target: a Cloudflare challenge, an IP-ban page, or an
   * empty shell (tiny body with no links at all — real list
   * and detail pages are far larger and always link out).
   * Only the first bytes are peeked; the body is never
   * consumed, and non-HTML answers (media, JSON, images)
   * are never judged here.
   */
  private fun looksLikeBlockedShell(response: Response): Boolean {
    if (response.code != 200 && response.code != 403) return false
    val body = response.body ?: return false
    val type = body.contentType()?.toString()?.lowercase().orEmpty()
    if ("text/html" !in type) return false
    val text =
      runCatching { response.peekBody(32_768).string().lowercase() }
        .getOrDefault("")
    if (text.isEmpty()) return response.code == 200
    val markers =
      listOf(
        "challenge-platform",
        "cf-chl",
        "just a moment",
        "attention required",
        "enable javascript and cookies to continue",
        "temporarily banned",
        "your ip address has been banned",
        "ip address has been temporarily banned",
      )
    if (markers.any { it in text }) return true
    if (response.code != 200) return false
    val declared = body.contentLength()
    val tiny = declared in 0..8192 || text.length < 8192
    return tiny && "<a " !in text && "<a>" !in text
  }

  private fun unwrapResponse(response: Response): Response {
    val target = AdultWorkerManager.unwrapUrl(response.request.url) ?: return response
    val targetUrl = target.toHttpUrlOrNull() ?: return response
    return response.newBuilder()
      .request(response.request.newBuilder().url(targetUrl).build())
      .build()
  }
}
