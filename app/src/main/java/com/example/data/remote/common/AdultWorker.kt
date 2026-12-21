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
 * ([AdultHosts.PROXY_HOST_SUFFIXES]) are NOT wrapped here — their
 * PRIMARY route is the private-proxy backup ([AdultProxyBackup]).
 *
 * fix266 (audit holes: HQPorner search 403-challenged on the proxy
 * with no fallback; Pornhub animation API answering redirect HTML
 * instead of JSON; Thumbzilla age-wall shells; hdporncomics
 * 403-challenged on both Workers): the two routes are primary
 * routes, no longer the only route. With the bypass OFF, a failed
 * primary leg crosses ONCE to the other route — a worker host
 * whose whole Worker loop failed (403 / 429 / 5xx / blocked shell
 * / IOException on every Worker) retries once through the
 * private-proxy chain, and a proxy host whose proxy leg failed
 * (403 / 429 / 5xx / blocked shell / IOException) retries once
 * through the Worker loop. The cross leg itself never crosses
 * back, a healthy primary answer is returned untouched, and
 * while the bypass is OFF adult traffic still never falls back
 * to direct — redirects included: both proxy legs (primary and
 * cross) run signalled via [AdultProxyFallback], so a redirect
 * to a different adult host stays on the proxy chain instead of
 * going direct (redirects never re-enter this interceptor).
 * One exception: a request carrying a Range header (resumable
 * download / media segment) never crosses — its failure is
 * returned honestly, so one file is never spliced from two
 * egress routes; the caller's resume re-enters this layer with
 * a fresh Range request on the primary route. With the bypass
 * ON, fix264 is unchanged: direct first, then the primary
 * route, no third leg.
 */

/** Which hosts belong to the Adults section (static suffixes + dynamic). */
object AdultHosts {
  private val ADULT_HOST_SUFFIXES =
    setOf(
      // Hentai — pages, APIs, CDNs.
      "hanime.tv",
      "hanime-cdn.com",
      // fix267: Hanime HLS segment + key hosts ride the Worker
      // route like the rest of Hanime (they were direct before).
      "htv-tsukuyomi.com",
      "htv-services.com",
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
   * The hosts whose PRIMARY route is the private-proxy backup:
   * the four
   * sources that block Cloudflare egress IPs (XVideos, XNXX,
   * Eporner, xHamster) and their page/poster/media CDNs, plus
   * (fix218) the two comic cover CDNs that refuse datacenter IPs
   * outright — hentaifox's i3.hentaifoxcd.com and supercdn.site
   * (imhentai.to / nhentai.to covers) answered 403 through the
   * Worker, so their covers ride the proxy chain instead. Only
   * the cover CDNs move; the comic sites themselves stay on the
   * Worker route. Eporner's subdomains (www, static-eu-cdn
   * posters, vid-*-cdn MP4s, dash-*-cdn HLS, imggen) are covered
   * by "eporner.com". Everything else adult has the Worker as
   * its primary route. fix266: primary is not exclusive any
   * more — after a failed primary leg a request crosses once
   * to the other route (see the file header); these suffixes
   * still decide which route goes first.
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
      // fix267: PornTrex session flow (page cookies -> get_file
      // -> signed CDN) must stay on ONE egress IP; the Worker
      // route split it and the resolve answered 410. The whole
      // flow, CDN included, rides the private proxy now.
      "porntrex.com",
      "cdntrex.com",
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
      StreamingSource.PORNTREX,
    )

  private val dynamicWorkerHosts =
    Collections.synchronizedSet(mutableSetOf<String>())
  private val dynamicProxyHosts =
    Collections.synchronizedSet(mutableSetOf<String>())

  /**
   * Registers the host of one adult stream/download URL on its
   * primary route (no-op when unparseable): proxy route when the
   * host matches [PROXY_HOST_SUFFIXES] or the stream came from
   * one of the four proxy sources (unknown/rotated CDN of theirs
   * — its links can be IP-bound to the proxy leg), worker route
   * otherwise. A proxy registration wins over an earlier worker
   * registration of the same host, never the reverse. fix266:
   * the registration picks the FIRST route only; a failed first
   * leg may still cross once to the other route.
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

  /** True when [host]'s primary route is the private proxy. */
  fun isProxyHost(host: String?): Boolean {
    val h = host?.lowercase().orEmpty()
    if (h.isBlank()) return false
    if (h in dynamicProxyHosts) return true
    return matchesSuffix(h, PROXY_HOST_SUFFIXES)
  }

  /** True when [host] is an adult host with the Worker primary. */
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
 * same routing and the same fallbacks): worker-host requests are
 * rewritten to the current Worker, with in-request fallback to the
 * next Worker on network error / 403 / 429 / 5xx / blocked shell.
 * Proxy hosts pass through unwrapped — [AdultProxyBackupSelector]
 * routes them through the private proxy. Everything else (normal
 * anime, subscription check, list file, VPN trace) passes through
 * direct and untouched.
 *
 * fix266, bypass OFF: a failed primary leg crosses ONCE to the
 * other route (worker host -> private-proxy chain after the whole
 * Worker loop failed; proxy host -> Worker loop after the proxy
 * leg failed). The cross leg never crosses back and a healthy
 * primary answer is returned untouched, so the healthy path costs
 * nothing beyond the peek that already existed. Both proxy legs
 * run signalled ([AdultProxyFallback]) so their redirects to
 * other adult hosts stay on the chain, never direct. A request
 * with a Range header never crosses (see [hasRangeHeader]): its
 * primary failure stands honestly and a resume re-enters here
 * with a fresh request.
 *
 * While the VPN bypass is on, adult requests go direct FIRST
 * (fix264): only a failed direct leg (IOException / 403 / 429 /
 * 5xx / blocked shell, repeatable body, not cancelled) retries the
 * same request once on its primary route — Workers for worker
 * hosts, the private-proxy chain for proxy hosts — with NO cross
 * leg after that. A healthy direct answer is returned exactly as
 * received. While the bypass is OFF nothing here ever falls back
 * to direct.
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
    // fix266: proxy primary leg, one Worker-loop cross leg on
    // failure (never the reverse inside that leg).
    if (proxyHost) return proceedViaProxyThenWorkers(chain, request)
    val workers = AdultWorkerManager.orderedWorkersBlocking()
    if (workers.isEmpty()) {
      // fix266: no Worker at all is a failed primary leg too —
      // one private-proxy cross leg instead of an instant error,
      // unless the body cannot be replayed, the caller left, or
      // the request carries a Range header (Range requests never
      // cross; the list error stands honestly and a resume
      // re-enters this layer with a fresh request).
      val listError = IOException("Adult worker list unavailable")
      // fix267: no Worker at all means no byte was served, so
      // even a Range request may cross once (see hasRangeHeader).
      if (!retryableBody(request) || chain.call().isCanceled()) {
        throw listError
      }
      return proceedViaProxyCross(chain, request, null, listError)
    }
    return proceedViaWorkers(chain, request, workers, crossFallback = true)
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
      !isFailureResponse(directResponse)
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
      return proceedViaWorkers(chain, request, workers, crossFallback = false)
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
    return proceedViaWorkers(chain, request, workers, crossFallback = false)
  }

  /**
   * fix264 bypass leg: one retry of a proxy-host request through
   * the private-proxy chain. [AdultProxyFallback] tells the
   * selector (same thread, synchronous proceed) to answer with
   * the chain for exactly this host despite the bypass; it is
   * cleared in a finally inside `withProxy`.
   */
  private fun proceedViaProxyFallback(
    chain: Interceptor.Chain,
    request: Request,
    directError: IOException?,
  ): Response =
    AdultProxyFallback.withProxy(request.url.host) {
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
   * fix266, bypass OFF, proxy host: the private-proxy chain is
   * the primary leg; on failure (403 / 429 / 5xx / blocked shell
   * / IOException, repeatable body, not cancelled) the same
   * request crosses ONCE to the Worker loop, which itself never
   * crosses back. A Range request never crosses (see
   * [hasRangeHeader]): its proxy failure — answer or error — is
   * returned honestly. A healthy proxy answer is returned
   * untouched.
   * If the cross leg throws, a first-leg error answer (403 / 429
   * / 5xx) is returned as the honest result instead of being
   * masked by the second leg's network error; a first-leg shell
   * (a useless 200) is closed and the cross error surfaces, with
   * the shell code in the diagnostic log. If both legs answer,
   * the cross leg's answer is final.
   *
   * The primary leg runs signalled ([AdultProxyFallback] for
   * exactly this host; this function only runs with the bypass
   * OFF) purely for redirect closure: the leg itself already
   * gets the chain as a proxy host, but a redirect from it to a
   * worker host is followed downstream without re-entering this
   * interceptor, and unsignalled the selector would answer
   * NO_PROXY for that worker host — a direct adult request with
   * the bypass OFF. Signalled, the selector keeps any adult
   * redirect target on the chain; non-adult targets still go
   * direct. The signal is cleared before the cross leg, which
   * targets Worker URLs and needs no proxy routing.
   */
  private fun proceedViaProxyThenWorkers(
    chain: Interceptor.Chain,
    request: Request,
  ): Response {
    val retryableBody = retryableBody(request)
    // fix266 (final): a Range request (resumable download /
    // segment) never crosses to the Workers — bytes for one
    // file must not splice from two egress routes. Its failure
    // below is returned honestly; the resume re-enters the
    // interceptor with a fresh Range request.
    val rangeRequest = hasRangeHeader(request)
    val proxyResponse =
      try {
        AdultProxyFallback.withProxy(request.url.host) {
          chain.proceed(request)
        }
      } catch (e: IOException) {
        // fix267: a connection failure before any byte arrived
        // may cross even for Range; an error ANSWER may not.
        if (!retryableBody || chain.call().isCanceled()) throw e
        val workers = AdultWorkerManager.orderedWorkersBlocking()
        // No Worker to cross to: the proxy error stands, honest
        // and unmasked.
        if (workers.isEmpty()) throw e
        DiagLogger.log(
          "PROXY",
          "cross fallback proxy->worker host=${request.url.host} " +
            "err=${DiagLogger.errLabel(e)}",
        )
        return try {
          proceedViaWorkers(chain, request, workers, crossFallback = false)
        } catch (crossError: IOException) {
          if (crossError !== e) crossError.addSuppressed(e)
          throw crossError
        }
      }
    if (!retryableBody || chain.call().isCanceled() || rangeRequest ||
      !isFailureResponse(proxyResponse)
    ) {
      return proxyResponse
    }
    val workers = AdultWorkerManager.orderedWorkersBlocking()
    // No Worker to cross to: the proxy answer stands as the
    // honest result instead of being replaced by a list error.
    if (workers.isEmpty()) return proxyResponse
    DiagLogger.log(
      "PROXY",
      "cross fallback proxy->worker host=${request.url.host} " +
        "code=${proxyResponse.code}",
    )
    val crossResponse =
      try {
        proceedViaWorkers(chain, request, workers, crossFallback = false)
      } catch (e: IOException) {
        if (chain.call().isCanceled() ||
          !(isErrorCode(proxyResponse.code) || isResolveLikeGone(proxyResponse))
        ) {
          proxyResponse.close()
          throw e
        }
        DiagLogger.log(
          "WORKER",
          "cross fallback proxy->worker failed host=${request.url.host} " +
            "err=${DiagLogger.errLabel(e)}, returning proxy answer " +
            "code=${proxyResponse.code}",
        )
        return proxyResponse
      } catch (e: RuntimeException) {
        proxyResponse.close()
        throw e
      }
    proxyResponse.close()
    return crossResponse
  }

  /**
   * fix266, bypass OFF, worker host: the ONE private-proxy cross
   * leg after the Worker loop failed as a whole (or no Worker
   * list exists at all). [AdultProxyFallback] tells the selector
   * to answer with the chain for this request's host — and, for
   * this synchronous leg only, for any adult host its redirects
   * land on, so a redirect to a different adult host never goes
   * direct (non-adult targets still do). The leg never crosses
   * back to the Workers. First-leg preservation
   * mirrors [proceedViaProxyThenWorkers]: a first-leg error
   * answer survives a cross-leg IOException, a first-leg shell
   * does not mask it, a first-leg IOException rides along as
   * suppressed, and when both legs answer the cross answer is
   * final.
   */
  private fun proceedViaProxyCross(
    chain: Interceptor.Chain,
    request: Request,
    firstResponse: Response?,
    firstError: IOException?,
  ): Response {
    DiagLogger.log(
      "WORKER",
      "cross fallback worker->proxy host=${request.url.host} " +
        (firstResponse?.let { "code=${it.code}" }
          ?: "err=${firstError?.let { DiagLogger.errLabel(it) } ?: "?"}"),
    )
    val crossResponse =
      try {
        AdultProxyFallback.withProxy(request.url.host) {
          chain.proceed(request)
        }
      } catch (e: IOException) {
        if (chain.call().isCanceled()) {
          firstResponse?.close()
          throw e
        }
        if (firstError != null && e !== firstError) {
          e.addSuppressed(firstError)
        }
        if (firstResponse != null &&
          (isErrorCode(firstResponse.code) || isResolveLikeGone(firstResponse))
        ) {
          DiagLogger.log(
            "PROXY",
            "cross fallback worker->proxy failed host=${request.url.host} " +
              "err=${DiagLogger.errLabel(e)}, returning worker answer " +
              "code=${firstResponse.code}",
          )
          return unwrapResponse(firstResponse)
        }
        firstResponse?.close()
        throw e
      } catch (e: RuntimeException) {
        firstResponse?.close()
        throw e
      }
    firstResponse?.close()
    return crossResponse
  }

  /**
   * True when an answer is a failure worth one fallback retry
   * (fix264 direct leg, fix266 cross legs): 403 / 429 / 5xx, or
   * a blocked shell. Everything else (2xx media/JSON/HTML, 206
   * ranges, 3xx handled downstream, honest 404/410) is returned
   * untouched.
   */
  private fun isErrorCode(code: Int): Boolean =
    code == 403 || code == 429 || code in 500..599

  private fun isFailureResponse(response: Response): Boolean =
    isErrorCode(response.code) || isResolveLikeGone(response) ||
      looksLikeBlockedShell(response)

  /** Original target path (unwrapped from the Worker URL). */
  private fun targetPath(response: Response): String {
    val target =
      AdultWorkerManager.unwrapUrl(response.request.url)
        ?: response.request.url.toString()
    return target.toHttpUrlOrNull()?.encodedPath?.lowercase().orEmpty()
  }

  private fun targetHost(response: Response): String {
    val target =
      AdultWorkerManager.unwrapUrl(response.request.url)
        ?: response.request.url.toString()
    return target.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
  }

  /**
   * fix267: a 404/410 on a resolve-stage page (video/detail/
   * gallery/embed) gets ONE controlled cross leg — the other
   * egress may serve a page this one reports gone. Media files,
   * posters and API list calls keep their honest 404: no cross,
   * no extra traffic for every dead thumbnail.
   */
  private fun isResolveLikeGone(response: Response): Boolean {
    if (response.code != 404 && response.code != 410) return false
    val path = targetPath(response)
    val mediaExt =
      listOf(".mp4", ".m3u8", ".jpg", ".jpeg", ".png", ".webp", ".gif", ".ts")
    if (mediaExt.any { path.endsWith(it) }) return false
    val markers =
      listOf(
        "view_video", "/video/", "/videos/", "/watch/", "/embed/",
        "/gallery/", "/g/", "/manga/", "/hdporn/", "/porn-video/",
        "/episode", "/chapter",
      )
    return markers.any { it in path }
  }

  private fun retryableBody(request: Request): Boolean =
    request.body?.let { !it.isOneShot() && !it.isDuplex() } ?: true

  /**
   * True when the request carries a (non-blank) Range header:
   * a resumable download or a media segment. fix266 (final):
   * such a request never takes the cross leg. The primary leg
   * may already have served earlier bytes of the same file from
   * its egress route, and a Content-Range offset check cannot
   * prove the cross route serves the identical encode, so
   * crossing could splice one file from two outputs. The
   * primary failure (answer or IOException) is returned
   * honestly instead; the caller's resume issues a fresh Range
   * request, which re-enters this interceptor and takes the
   * primary route again. Only the cross leg is gated — the
   * primary legs themselves (Worker loop fallover, proxy chain
   * fallthrough, fix264 bypass fallback) are unchanged.
   */
  private fun hasRangeHeader(request: Request): Boolean =
    !request.header("Range").isNullOrBlank()

  /**
   * The Worker loop: current Worker first, fall over to the next
   * on network error / 403 / 429 / 5xx / blocked shell, cooldown
   * on every failed Worker, promote only a Worker that answered
   * healthy. [workers] is non-empty (callers check).
   *
   * fix266: [crossFallback] is true only for the normal route
   * (bypass OFF, worker host primary). When the LAST Worker also
   * fails, the request crosses once to the private-proxy chain
   * ([proceedViaProxyCross]) instead of returning the failure.
   * It is false for the fix264 bypass fallback leg and for the
   * proxy->worker cross leg, so no request ever crosses twice
   * and bypass behaviour is unchanged: there the last Worker's
   * answer/error is final, exactly as before. A Range request
   * never crosses either (see [hasRangeHeader]): the last
   * Worker's failure stands honestly, while fallover between
   * Workers inside this primary loop is unchanged.
   */
  private fun proceedViaWorkers(
    chain: Interceptor.Chain,
    request: Request,
    workers: List<String>,
    crossFallback: Boolean,
  ): Response {
    val retryableBody = retryableBody(request)
    // fix266 (final): Range requests never cross to the proxy
    // chain (see hasRangeHeader); every other cross condition
    // is unchanged.
    // fix267: an error ANSWER never crosses for Range (bytes
    // may already be spliced), but a connection failure before
    // any byte may cross once like any other request.
    val crossAllowed = crossFallback && !hasRangeHeader(request)
    val crossAllowedOnError = crossFallback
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
        // request while another worker can serve it).
        // fix266: 403 falls over too — a challenge/block page
        // is per-egress-IP, so the next Worker (and after the
        // loop, the proxy chain) may serve the same host whole;
        // before, a non-shell 403 was promoted and returned from
        // the first Worker. The failed worker cools down either
        // way, so following requests try a healthy worker first.
        val errorCode =
          isErrorCode(response.code) || isResolveLikeGone(response)
        // fix238: a 200 can still be a dead end — one Worker
        // serves Pornhub/Tube8/Thumbzilla as an empty shell
        // (200, no cards) while the other serves them whole,
        // and challenge/ban pages also arrive as 200. The
        // session picks a Worker at random, so without this
        // half the sessions saw those sources empty. Peek
        // (never consume); an error code needs no peek, it is
        // already a failure. fix266: the last Worker's shell
        // is a failure too (cooldown, no promote, cross leg
        // when allowed) instead of being promoted as healthy.
        val shell = !errorCode && looksLikeBlockedShell(response)
        if ((errorCode || shell) && retryableBody &&
          !chain.call().isCanceled()
        ) {
          AdultWorkerManager.markCooldown(worker)
          if (!last) {
            DiagLogger.log(
              "WORKER",
              if (shell) {
                "worker shell host=${request.url.host} " +
                  "code=${response.code}, next worker"
              } else {
                "worker ${response.code} host=${request.url.host}, next worker"
              },
            )
            response.close()
            continue
          }
          if (crossAllowed) {
            return proceedViaProxyCross(chain, request, response, null)
          }
          return unwrapResponse(response)
        }
        // fix257: a failing answer must not promote (promote
        // clears the cooldown just marked above and would crown
        // a failing worker as current). fix266 extends that to
        // 403 and shells; a one-shot/duplex failure answer is
        // returned as-is here, unpromoted and unretried.
        if (!errorCode && !shell) {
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
        if (!retryableBody || chain.call().isCanceled()) throw e
        if (!last) {
          DiagLogger.log(
            "WORKER",
            "worker failed host=${request.url.host} " +
              "err=${DiagLogger.errLabel(e)}, next worker",
          )
          continue
        }
        // fix266: every Worker threw — one proxy cross leg on
        // the normal route (never for a Range request); final
        // and honest everywhere else.
        if (crossAllowedOnError) {
          return proceedViaProxyCross(chain, request, null, e)
        }
        throw e
      }
    }
    throw lastError ?: IOException("Adult worker unavailable")
  }

  /**
   * True when an answer is a block page rather than the target:
   * a Cloudflare challenge, an IP-ban page, an empty shell (tiny
   * body with no links at all — real list and detail pages are
   * far larger and always link out), or (fix266) an HTML answer
   * to a `/webmasters/` API path (that API must answer JSON; a
   * redirect/challenge HTML page there is a dead end even at
   * 200) or an age-wall page with no real video card/link in it.
   * Only the first bytes are peeked; the body is never consumed,
   * and non-HTML answers (media, JSON, images) are never judged
   * here — the one exception is the `/webmasters/` path check,
   * which peeks just enough to tell JSON from HTML because a
   * mislabelled content type must not hide the shell.
   */
  private fun looksLikeBlockedShell(response: Response): Boolean {
    if (response.code != 200 && response.code != 403) return false
    val body = response.body ?: return false
    val type = body.contentType()?.toString()?.lowercase().orEmpty()
    val apiPath = isWebmastersApiPath(response)
    if ("text/html" !in type && !apiPath) return false
    val text =
      runCatching { response.peekBody(32_768).string().lowercase() }
        .getOrDefault("")
    if (text.isEmpty()) return response.code == 200
    if (apiPath) {
      val trimmed = text.trimStart()
      // Real API JSON, whatever the content type claims.
      if (trimmed.startsWith("{") || trimmed.startsWith("[")) return false
      if ("text/html" in type || trimmed.startsWith("<!doctype") ||
        trimmed.startsWith("<html")
      ) {
        return true
      }
      // Neither JSON nor HTML: not judged as a shell here.
      return false
    }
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
    // fix267: usable content first — a small healthy AJAX /
    // embed / API answer (HentaiMama player fragment) and a
    // comic page carrying real gallery cards (imhentai) are
    // NOT shells, however small or age-worded they look.
    if (hasUsableContent(text)) return false
    val host = targetHost(response)
    val path = targetPath(response)
    // fix267: Pornhub gate page with no mediaDefinitions is a
    // dead end even when related-video links decorate it; one
    // cross leg may serve the real page.
    if ("pornhub" in host && "mediadefinitions" !in text &&
      listOf("age", "verify", "confirm", "gate", "18+").any { it in text }
    ) {
      return true
    }
    // fix267: a search/category 200 with zero cards on these
    // tubes is a shell answer, not an empty result — cross once.
    val searchPath =
      listOf("/search", "searches", "/categories/", "/category/")
        .any { it in path }
    if (searchPath && !hasSearchCard(host, text) &&
      listOf("tube8", "thumbzilla", "freepornvideos").any { it in host }
    ) {
      return true
    }
    // fix266: age-wall shells (Thumbzilla answered one with zero
    // cards and no retry). Age wording alone is NOT a shell —
    // healthy pages carry it in the footer — so it only counts
    // when the peeked page holds no real video card/link at all.
    val ageMarkers =
      listOf(
        "age verification",
        "age-verification",
        "verify your age",
        "confirm your age",
        "age gate",
        "age-gate",
        "agegate",
        "are you 18",
        "you must be 18",
        "must be 18 years",
        "18 years of age or older",
      )
    if (ageMarkers.any { it in text } && !hasVideoCardLink(text)) {
      return true
    }
    val declared = body.contentLength()
    val tiny = declared in 0..8192 || text.length < 8192
    return tiny && "<a " !in text && "<a>" !in text &&
      !hasVideoCardLink(text) && !hasComicCard(text)
  }

  /**
   * fix267: strong usable-content markers — a real player
   * fragment, media definition, embed iframe or comic gallery
   * card. Generic related-video links do NOT count here, so an
   * age-wall decorated with them still reads as a shell above.
   */
  private fun hasUsableContent(text: String): Boolean {
    val markers =
      listOf(
        "mediadefinitions", "video_url", "get_file", ".m3u8",
        "<video", "dt_embed", "sources:", "sources =",
        "gallery_title", "gallery_cat", "comic-card",
        "chapterimages", "data-page=",
      )
    if (markers.any { it in text }) return true
    if ("<iframe" in text && ("embed" in text || "player" in text)) {
      return true
    }
    return hasComicCard(text)
  }

  /** fix267: a real comic gallery card/link in the peeked HTML. */
  private fun hasComicCard(text: String): Boolean {
    val markers =
      listOf(
        "/gallery/", "gallery-thumb", "gallery_thumb",
        "class=\"gallery", "class='gallery", "/galleries/",
        "comic-thumb", "manga-card",
      )
    return markers.any { it in text }
  }

  /** fix267: one real search card for the zero-card shell check. */
  private fun hasSearchCard(host: String, text: String): Boolean =
    when {
      "freepornvideos" in host ->
        "thumb_img" in text || "/videos/" in text
      else ->
        "video-box" in text || "data-video-id" in text ||
          "/porn-video/" in text || "/watch/" in text
    }

  /**
   * True when the ORIGINAL target path is a `/webmasters/` API
   * path. On the Worker route the response request URL is the
   * wrapped Worker URL, so it is unwrapped first; on the direct
   * and proxy routes the request URL already is the target.
   */
  private fun isWebmastersApiPath(response: Response): Boolean {
    val target =
      AdultWorkerManager.unwrapUrl(response.request.url)
        ?: response.request.url.toString()
    val path = target.toHttpUrlOrNull()?.encodedPath?.lowercase().orEmpty()
    return "/webmasters/" in path
  }

  /**
   * True when the peeked HTML holds a real video card/link
   * (detail/watch/embed hrefs or card markup), as opposed to an
   * age-wall's exit/terms links. Deliberately conservative: a
   * healthy page misread here only costs one fallback leg,
   * while an age-wall read as healthy costs the whole section.
   */
  private fun hasVideoCardLink(text: String): Boolean {
    val cardMarkers =
      listOf(
        "/video/",
        "/videos/",
        "view_video",
        "/watch/",
        "watch?v=",
        "/embed/",
        "/hdporn/",
        "video-thumb",
        "video-card",
        "data-video",
      )
    return cardMarkers.any { it in text }
  }

  private fun unwrapResponse(response: Response): Response {
    val target = AdultWorkerManager.unwrapUrl(response.request.url) ?: return response
    val targetUrl = target.toHttpUrlOrNull() ?: return response
    return response.newBuilder()
      .request(response.request.newBuilder().url(targetUrl).build())
      .build()
  }
}
