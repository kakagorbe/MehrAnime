package com.example.data.remote.adult

import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.common.fetchTextPartialCancellable
import com.example.data.remote.streaming.normalizeQualityLabel
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Sex-video (18+ real movies, NOT hentai) sources (1.0.35).
 *
 * Thirteen sources, best first — every one verified live from the VM on
 * 2026-12-03 / 2026-12-04 (search works, genre/country dimensions real, direct
 * MP4 extraction verified):
 *
 * 1. Pornhub — official Webmasters JSON API (no key): search (30/page,
 *    `page` works), server-side `category=` filter (verified: 30/30
 *    returned videos carry the requested category), per-video
 *    tags/categories/pornstars, thumbs, duration/views/rating/
 *    publish_date. Video page `mediaDefinitions` carry HLS (1080p)
 *    + direct ev.phncdn.com MP4s.
 * 2. RedTube — official JSON API (no key): search (20/page), server-side
 *    `tags[]=` filter (verified: `tags[]=Asian` returns Asian titles),
 *    per-video tags, thumbs, duration/views/rating/publish_date.
 *    Video page carries direct signed ev-ph.rdtcdn.com MP4s (360p
 *    seen; the page lists the main video's own qualities).
 *    NOTE: the `category=` param is IGNORED by searchVideos (verified:
 *    category 9 and 5 return identical lists) — genre filtering here
 *    goes through `tags[]` + the client-side tag check.
 * 3. Eporner — official JSON API v2 (no key): search, per-video
 *    keywords, thumbs, length/views/rate/added. NOTE: its `category=`
 *    param is IGNORED (verified: real and nonsense values return the
 *    same list) — genres filter client-side on `keywords`. Direct MP4
 *    from the embed page (`gvideo.eporner.com/<id>/<id>.mp4`); a GET
 *    of that MP4 403s from this VM (proxy/hotlink protection) — the
 *    phone test is the real proof for Eporner playback.
 * 4. HQPorner — HTML scraping (1.0.39): search `/?q=<q>&p=<1-based>`
 *    (46/page, p.1 vs p.2 zero overlap, verified 2026-12-04),
 *    `/category/<slug>` pages, `/top` (most-viewed, `/top/<n>`)
 *    and the homepage (newest, `/<n>`). Cards carry title (img alt
 *    / h2), thumb (`_main.jpg`) and duration ("37m 37s") — NO views
 *    and NO publish date, so HQPorner items carry views 0 and sort
 *    last in views-desc merges; that is honest, never faked.
 *    Video page -> `altplayer.php?i=//mydaddy.cc/video/<hash>/`
 *    -> mydaddy embed page -> direct bigcdn.cc MP4s (360/720/1080;
 *    720p cap drops 1080). NOTE: the mydaddy fetch REQUIRES the
 *    video-page Referer (verified: without it the page carries no
 *    MP4s). NOTE: every bigcdn MP4 GET 404s from this VM — plain
 *    requests AND the maintained unofficial client's own downloader
 *    (curl_cffi impersonation) — while the same client is tested
 *    working on Android 16, so this smells like the VM's datacenter
 *    IP being blocked, exactly like Eporner's VM 403: the phone
 *    test is the real proof for HQPorner playback. If phone
 *    playback fails, demote/remove the source — never fake it.
 * 5. XVideos — HTML scraping: search page `/?k=<q>&p=<0-based>` and
 *    `/new/1/` browse, `div.thumb-block` cards; video page
 *    `setVideoUrlHigh/Low('...mp4')` (360p/240p, signed).
 * 6. XNXX — same family as XVideos: search `/search/<q>/<0-based>/`,
 *    same card markup, same `setVideoUrlHigh/Low` MP4s. Search-only
 *    (no verified browse page: `/new/1/` 404s).
 * 7. xHamster — HTML + embedded JSON: search `/search/<q>` and
 *    `/newest` pages carry `videoThumbProps` video objects (id,
 *    duration, created, title, pageURL, thumbURL, imageURL, views); video page
 *    carries direct `480p.h264.mp4` (+ HLS manifest fallback).
 * 8. FreePornVideos (1.0.40) — KVS tube, ~148k videos, HTML scraping:
 *    search `/search/<q>/` + `/<n>/` (24/page, 0 overlap p1 vs p2),
 *    categories `/categories/<slug>/` (361 slugs, 68 map onto the
 *    218-genre vocabulary — see
 *    [SexVideoGenres.FREE_PORN_VIDEOS_CATEGORY_BY_KEY], 15/15
 *    spot-checked), feeds `/most-popular/` + `/latest-updates/`
 *    (24/page, 0 overlap). Cards carry title, duration, views,
 *    rating %, thumbs. Video page carries per-quality `get_file`
 *    MP4s (480m/720m, 2160m on 4K videos — dropped by the 720p cap);
 *    the MP4s are SESSION-BOUND: the `get_file` URL 410s without the
 *    video page's cookies and 302s to a signed CDN URL with them, so
 *    the resolver follows the redirect in-session ([fpvSessionClient])
 *    and returns the final CDN URL (IP-bound, ~2 h expiry — resolve
 *    per-play, never cache). Cards marked "Full Video" in the
 *    duration span feed the "full video 18+" home row
 *    ([SexVideoItem.isFullVideo]). No country dimension, no HLS.
 * 9. PornTrex (1.0.58) — KVS tube: search `/search/?q=` (85/page)
 *    + `/search/<term>/<page>/` (0 overlap p1 vs p2, verified
 *    2026-12-04), `/latest-updates/` feed (85/page). Cards carry
 *    title, duration, views, rating %, thumbs. Video page carries
 *    per-quality `get_file` MP4s (`video_url` 480p + `video_alt_url`
 *    720p); the MP4s are SESSION-BOUND like FPV (own session
 *    client, same cookie pattern) — the VM's rotating egress IPv6
 *    410s the get_file in-round even with cookies (the kt_ips
 *    cookie lists the IPs the session has seen, and the next
 *    request comes from a new one), so the phone test is the real
 *    proof for PornTrex playback; the signed CDN URL expires in
 *    ~1 h — resolve per-play, never cache.
 * 10. YouJizz (1.0.58) — search `/search?q=` (24/page, 302s to
 *    `/search/<q>-1.html`) + `/search/<q>-<N>.html` (0 overlap),
 *    `/most-popular/<N>.html` feed. Cards carry title (UPPERCASE
 *    as the site emits it — kept as-is), duration, views, thumbs.
 *    Video page carries `dataEncodings` JSON: per-quality HLS
 *    masters (abre-videos.youjizz.com) AND direct MP4s
 *    (cdne-mobile.youjizz.com, Range 206 verified in-round — the
 *    research report called it HLS-only; MP4s are offered first,
 *    HLS after, and the phone test decides: if MP4s fail there,
 *    drop them). Signed ~5 h. Least overlap with the current
 *    sources. No country dimension.
 * 11. Tube8 (1.0.58) — Aylo engine: search `/searches.html?q=`
 *    (32/page) + `&page=` (4 shared sticky cards p1 vs p2,
 *    deduped by pageUrl), `/newest/page/<N>/` feed.
 *    `article.video-box` cards carry the title (aria-label),
 *    duration — NO views and NO usable thumb (the `data-src` is a
 *    pix-cdn77 `/plain/` transform that 403s without a Referer,
 *    and the image pipeline sends none — so thumbs are null and
 *    the placeholder shows, like Pornhub's broken /plain/
 *    thumbs). Video page `mediaDefinitions` token ->
 *    `/media/mp4/?s=` JSON (1080/720/480/240, capped at 720p).
 *    High overlap with Pornhub/RedTube (all Aylo).
 * 12. Thumbzilla (1.0.58) — Aylo engine: search
 *    `/search/?query=` (32/page) + `&page=` (0 overlap), homepage
 *    `/?page=<N>` feed. Same `article.video-box` cards, real
 *    `.jpg` thumbs (fi1-ph.ypncdn.com). Video page
 *    `mediaDefinitions` token -> `/media/hls/?s=` JSON
 *    (720/480/240/1080 masters); the direct MP4s 410 in all 4
 *    qualities — HLS only. High Aylo overlap.
 * 13. TNAFlix (1.0.58) — search `/search?what=` (52/page — NOT
 *    `?query=`, which returns an empty 200) + `&page=` (0
 *    overlap), `/featured/<N>` feed. `div[data-vid]` cards carry
 *    title, duration, views, rating %, thumbs. Video page carries
 *    direct `cdnl.tnaflix.com/<id>/<slug>-<N>p.mp4` links
 *    (144/240/360/480 — 480p cap; `trailer.mp4` is excluded by
 *    the `-<N>p.mp4` match). High Aylo overlap.
 *
 * DROPPED after live probing (never shipped broken): YouPorn API
 * (api.youporn.com unreachable, www.youporn.com/api 404), Beeg API
 * v6 (unreachable), SpankBang (Cloudflare 403), TXXX (JS SPA shell,
 * no server-rendered video links).
 *
 * Genre/country application: the query text + country terms are
 * searched as text on every source (verified live: `iranian` returns
 * real Iranian titles on Pornhub/RedTube/Eporner/XVideos/XNXX/
 * xHamster). Genres go server-side where the source supports it
 * (Pornhub `category=`, RedTube `tags[]=`; FreePornVideos serves its
 * mapped category page when the query is blank — see
 * [freePornVideosSearch]) and are ALWAYS re-checked
 * client-side against the video's own tags/categories/keywords
 * ([SexVideoGenres.tagsCarryGenre]) — so a source ignoring its filter
 * param can never leak a wrong-genre video. Scrape sources have no
 * tags in their lists: the genre term is part of their search keyword
 * and cannot be re-checked, which is documented, never faked.
 * Countries are re-checked client-side where tags exist
 * ([SexVideoGenres.mentionsCountry]); on scrape sources the country
 * term is part of the search keyword.
 *
 * 720p cap: the app-wide adult cap applies here exactly as on
 * HentaiMama — links with a known height above 720p are dropped at
 * parse time. Single "Auto" MP4s of unknown height (Eporner gvideo,
 * like WatchHentai's single MP4) pass through, as before.
 *
 * 1.0.36: endless paging — every source's page param verified live
 * 2026-12-04 (page 1 vs 2, zero overlap except one shared sticky
 * card on XVideos lists): Pornhub/RedTube/Eporner `page=` (1-based),
 * XVideos search `p=` (0-based) + `/new/<n>/`, XNXX
 * `/search/<q>/<0-based>/`, xHamster search `?page=` + newest
 * `/newest/<n>/` (`?page=` is ignored on /newest). 1.0.40:
 * FreePornVideos search `/search/<q>/<n>/` + categories
 * `/categories/<slug>/<n>/` + `/most-popular/<n>/` +
 * `/latest-updates/<n>/` (all 1-based, 24/page, zero overlap).
 *
 * 1.0.39: HQPorner joins as source 4 (after Eporner, before
 * XVideos): search `/?q=<q>&p=<1-based>`, `/top` + `/top/<n>`
 * (trending), homepage + `/<n>` (newest) — all verified live
 * 2026-12-04 (46/46/46 links, page 1 vs 2 zero overlap).
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
enum class SexVideoSource(
  val baseUrl: String,
) {
  PORNHUB("https://www.pornhub.com"),
  REDTUBE("https://www.redtube.com"),
  EPORNER("https://www.eporner.com"),
  HQPORNER("https://hqporner.com"),
  // 1.0.40: FreePornVideos slots here (after HQPorner, before
  // XVideos) — the order is Pornhub -> RedTube -> Eporner
  // -> HQPorner -> FreePornVideos -> XVideos -> XNXX -> xHamster.
  FREEPORNVIDEOS("https://www.freepornvideos.xxx"),
  XVIDEOS("https://www.xvideos.com"),
  XNXX("https://www.xnxx.com"),
  XHAMSTER("https://xhamster.com"),
  // 1.0.58: five more sources, appended AFTER xHamster — they are
  // tried last in the resolve/search order (SexVideoSource.entries
  // is the order). PornTrex first (real MP4s, independent KVS
  // catalog), YouJizz second (HLS, least overlap), then the three
  // Aylo-family tubes last (high overlap with Pornhub/RedTube).
  PORNTREX("https://www.porntrex.com"),
  YOUJIZZ("https://www.youjizz.com"),
  TUBE8("https://www.tube8.com"),
  THUMBZILLA("https://www.thumbzilla.com"),
  TNAFLIX("https://www.tnaflix.com"),
}

/** One real video from one sex-video source. [pageUrl] is the identity. */
data class SexVideoItem(
  val source: SexVideoSource,
  /** Source-native id (video_id / slug / numeric id). */
  val rawId: String,
  val title: String,
  val pageUrl: String,
  val thumbUrl: String?,
  val durationSeconds: Int?,
  val views: Long,
  /** 0-100 when the source reports one. */
  val ratingPercent: Int?,
  /** Unix seconds when the source reports one. */
  val publishedAtUnix: Long?,
  /** Raw genre-ish tags/categories/keywords from the source. */
  val tags: List<String>,
  /**
   * 1.0.40: true when the source itself marks the video as a full
   * video (FreePornVideos' "Full Video" duration label). Only the
   * "full video 18+" row reads it; every other source leaves it
   * false. Default keeps all existing construction sites compiling.
   */
  val isFullVideo: Boolean = false,
  /** fix209 workB: real description from the video page (enrich). */
  val description: String? = null,
  /** fix209 workB: uploader/channel/model name (enrich). */
  val uploader: String? = null,
  /** fix209 workB: trailer/teaser, labelled in details, never dropped. */
  val isTrailer: Boolean = false,
  /** fix209 workB: premium/paid video (page markers, enrich). */
  val isPremium: Boolean = false,
)

/**
 * fix209 workB: trailer/teaser by title — the only signal the
 * list APIs carry (Pornhub Webmasters + FPV cards have no
 * trailer field; live titles read "(OFFICIAL TRAILER)",
 * "(Trailer)", "... Teaser Trailer"). Word-boundary match so
 * "trailer park" scenes are not labelled: a bare "trailer"
 * only counts parenthesised or as the last word.
 */
internal fun isTrailerTitle(title: String): Boolean {
  val t = title.trim().lowercase()
  if (t.isBlank()) return false
  if ("(trailer)" in t || "(official trailer)" in t) return true
  if ("teaser trailer" in t || "official trailer" in t) return true
  if (t.endsWith(" trailer") || t.endsWith(" teaser")) return true
  return false
}

/** One real playable link of a sex video. */
data class SexVideoLink(
  val url: String,
  /** Real label ("720p", "360p", "Auto") — never guessed. */
  val qualityLabel: String,
  /** Known height in px, or null (single "Auto" MP4). */
  val height: Int?,
  /** True for direct MP4 (downloadable); false for HLS (playback-only). */
  val isDirectMp4: Boolean,
)

data class SexVideoFeeds(
  val trending: List<SexVideoItem>,
  val newest: List<SexVideoItem>,
  // fix212: false when a source was cut at the soft deadline —
  // the page cache then keeps this only briefly (60 s), so the
  // cut source's newest items are not hidden for 5 minutes.
  val complete: Boolean = true,
  /** 1.0.40: "full video 18+" row — FreePornVideos latest feed, "Full Video"-marked cards only. */
  val fullVideo: List<SexVideoItem> = emptyList(),
  /** 1.0.42: "Brazzers" studio row — FreePornVideos ONLY, its /networks/brazzers-com/ feed (all full-length studio videos). */
  val brazzers: List<SexVideoItem> = emptyList(),
)

/**
 * One page of sex-video results (1.0.36: search + feed pages page
 * endlessly instead of stopping at a cap). [hasMore] is true while
 * at least one source's RAW page is non-empty — it may have more
 * pages. A page where every source comes back empty ends the paging:
 * servers return consecutive pages, so an empty page means the
 * source is exhausted, never a gap before more results. It is judged
 * on the raw pages, never on the client-filtered ones: the
 * genre/country re-check can shrink a page to nothing while later
 * pages still match.
 */
data class SexVideoPage(
  val items: List<SexVideoItem>,
  val hasMore: Boolean,
  // fix212: see SexVideoFeeds.complete.
  val complete: Boolean = true,
)

class SexVideoApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /**
   * 1.0.88: await per-source lists without letting one hung
   * source hold the page hostage. Every job is already capped
   * at [SOURCE_TIMEOUT_MS]; once the soft deadline passes with
   * enough sources and items in hand, stragglers are cut and
   * read as empty — exactly like their own timeout, just
   * earlier. Order is preserved for the merge. When few
   * sources answered, the page still waits for the full cap.
   */
  private suspend fun awaitSourceLists(
    deferreds: List<Deferred<List<SexVideoItem>>>,
    minDone: Int,
    minItems: Int,
    // Staged loading: called with the per-source lists landed
    // so far (empty for pending sources, order preserved) each
    // time another source lands. The first snapshot waits for
    // the primary (first, biggest) source, unless three other
    // sources or FIRST_SNAPSHOT_MS beat it — the page never
    // waits for the slowest source to show anything.
    onSnapshot: ((List<List<SexVideoItem>>) -> Unit)? = null,
  ): Pair<List<List<SexVideoItem>>, Boolean> {
    val startedAtMs = System.currentTimeMillis()
    var emittedDone = 0
    while (true) {
      val ready = deferreds.filter { it.isCompleted }
      if (ready.size == deferreds.size) break
      val elapsedMs = System.currentTimeMillis() - startedAtMs
      if (elapsedMs >= SOURCE_TIMEOUT_MS) break
      if (onSnapshot != null && ready.size > emittedDone) {
        val primaryReady =
          deferreds.firstOrNull()?.let {
            it.isCompleted && !it.isCancelled && it.await().isNotEmpty()
          } == true
        val readyItems = ready.sumOf {
          if (it.isCancelled) 0 else it.await().size
        }
        val firstDue =
          emittedDone == 0 &&
            readyItems > 0 &&
            (primaryReady ||
              ready.size >= 3 ||
              elapsedMs >= FIRST_SNAPSHOT_MS)
        if (firstDue || emittedDone > 0) {
          emittedDone = ready.size
          onSnapshot(
            deferreds.map { deferred ->
              if (deferred.isCompleted && !deferred.isCancelled) {
                deferred.await()
              } else {
                emptyList()
              }
            },
          )
        }
      }
      if (elapsedMs >= SOFT_DEADLINE_MS && ready.size >= minDone) {
        if (ready.sumOf { it.await().size } >= minItems) break
      }
      delay(DEADLINE_POLL_MS)
    }
    // fix212: complete = every source answered before the cut.
    val complete =
      deferreds.all { it.isCompleted && !it.isCancelled }
    deferreds.forEach { if (!it.isCompleted) it.cancel() }
    return deferreds.map { deferred ->
      if (deferred.isCompleted && !deferred.isCancelled) {
        deferred.await()
      } else {
        emptyList()
      }
    } to complete
  }


  // Title strengthening: weak card titles (see AdultTitles)
  // are fixed from a fuller same-page duplicate or the URL
  // slug for free, and EVERY still-weak title on the page —
  // no per-page cap — then gets its own details-page fetch in
  // the background: display order first (visible cards
  // first), a shared semaphore bounds the proxy traffic,
  // each fetch is timed out, and results (negative too) are
  // cached for the session. The page itself returns at once
  // with the free fixes; strengthened cards stream back
  // through onTitlesUpdated in small batches, so loading and
  // scrolling never wait on titles. Every candidate still
  // passes the shared blacklist before use.
  private val titleCacheLock = Any()
  private val titleCache = LinkedHashMap<String, String>()
  private val titleScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val titleSemaphore = Semaphore(TITLE_FETCH_CONCURRENCY)

  // Session title cache key: source + pageUrl (see
  // AnimationApiClient.titleCacheKey). Blank pageUrl: no slot.
  internal fun titleCacheKey(item: SexVideoItem): String? =
    item.pageUrl.takeIf { it.isNotBlank() }
      ?.let { item.source.name + "|" + it }

  private fun cachedTitle(item: SexVideoItem): String? {
    val key = titleCacheKey(item) ?: return null
    return synchronized(titleCacheLock) {
      titleCache[key]?.takeIf { it.isNotBlank() }
    }
  }

  private fun cheapTitle(
    item: SexVideoItem,
    candidates: List<String>,
  ): SexVideoItem {
    if (!AdultTitles.isWeak(item.title)) return item
    val candidate =
      listOfNotNull(
        cachedTitle(item),
        AdultTitles.prefixBorrow(item.title, candidates),
        AdultTitles.slugTitle(item.pageUrl),
      ).firstOrNull { !AdultTitles.isBlockedCandidate(it) }
    val better = AdultTitles.better(item.title, candidate)
    return if (better != item.title) item.copy(title = better)
    else item
  }

  internal fun cheapTitles(
    items: List<SexVideoItem>,
    candidates: List<String> = items.map { it.title },
  ): List<SexVideoItem> = items.map { cheapTitle(it, candidates) }

  /**
   * Free fixes now, every remaining weak title fetched in
   * the background (see the block comment above). Returns
   * immediately; [onTitlesUpdated] receives batches of the
   * cards whose title actually improved.
   */
  internal fun strengthenTitles(
    items: List<SexVideoItem>,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)?,
  ): List<SexVideoItem> {
    val cheap = cheapPosters(cheapTitles(items))
    launchTitleFetches(cheap, onTitlesUpdated)
    launchPosterFetches(cheap, onTitlesUpdated)
    return cheap
  }

  /**
   * Same background pass for an already-shown list (a cached
   * page being re-shown): free fixes are reported through
   * [onTitlesUpdated] too, then every still-weak title is
   * fetched. Already-cached results, positive or negative,
   * never cost another request.
   */
  fun strengthenTitlesInBackground(
    items: List<SexVideoItem>,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)?,
  ) {
    val cheap = cheapPosters(cheapTitles(items))
    val cheapChanged =
      cheap.filterIndexed { index, item ->
        item.title != items[index].title ||
          item.thumbUrl != items[index].thumbUrl
      }
    if (cheapChanged.isNotEmpty()) {
      runCatching { onTitlesUpdated?.invoke(cheapChanged) }
    }
    launchTitleFetches(cheap, onTitlesUpdated)
    launchPosterFetches(cheap, onTitlesUpdated)
  }

  private fun launchTitleFetches(
    cheap: List<SexVideoItem>,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)?,
  ) {
    val weak =
      cheap.filter { AdultTitles.isWeak(it.title) }
        .distinctBy { titleCacheKey(it) }
        .filter { item ->
          val key = titleCacheKey(item)
          key != null &&
            synchronized(titleCacheLock) { key !in titleCache }
        }
    if (weak.isEmpty()) return
    titleScope.launch {
      val pending = ArrayList<SexVideoItem>()
      val pendingLock = Any()
      fun flush() {
        val batch =
          synchronized(pendingLock) {
            val copy = pending.toList()
            pending.clear()
            copy
          }
        if (batch.isNotEmpty()) {
          runCatching { onTitlesUpdated?.invoke(batch) }
        }
      }
      // Batch the card patches: one UI update per flush
      // window instead of one per fetched title.
      val flusher =
        launch {
          while (isActive) {
            delay(TITLE_FLUSH_MS)
            flush()
          }
        }
      try {
        coroutineScope {
          weak.map { item ->
            async {
              // Launched in display order; the semaphore
              // hands permits out in that order, so the
              // visible top of the page strengthens first
              // and later pages queue behind earlier ones.
              val candidate =
                titleSemaphore.withPermit {
                  fetchPageTitle(item)
                }?.takeIf { !AdultTitles.isBlockedCandidate(it) }
              val better =
                AdultTitles.better(item.title, candidate)
              if (better != item.title) {
                synchronized(pendingLock) {
                  pending.add(item.copy(title = better))
                }
              }
            }
          }.awaitAll()
        }
      } catch (_: CancellationException) {
        // Background pass only; cached results stay usable.
      } finally {
        flusher.cancel()
        flush()
      }
    }
  }

  // fix218: RedTube poster enrichment. API thumb is the
  // broken `videos//original` template (nulled at parse;
  // genre pages 0/20 posters); details og:image is a
  // healthy signed pix-cdn77.rdtcdn URL (live 2026-12-12).
  // Like title strengthening: session cache, shared
  // semaphore, display order, batched patches. Only
  // posterless RedTube cards qualify.
  private val posterCacheLock = Any()
  private val posterCache = LinkedHashMap<String, String>()

  private fun cachedPoster(item: SexVideoItem): String? =
    titleCacheKey(item)?.let { key ->
      synchronized(posterCacheLock) {
        posterCache[key]?.takeIf { it.isNotBlank() }
      }
    }

  /** Free fix: session-cached posters applied at once. */
  private fun cheapPosters(items: List<SexVideoItem>) =
    items.map { item ->
      if (item.source == SexVideoSource.REDTUBE &&
        item.thumbUrl.isNullOrBlank()
      ) {
        cachedPoster(item)?.let { item.copy(thumbUrl = it) } ?: item
      } else {
        item
      }
    }

  private fun launchPosterFetches(
    cheap: List<SexVideoItem>,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)?,
  ) {
    val posterless = cheap.filter {
      it.source == SexVideoSource.REDTUBE &&
        it.thumbUrl.isNullOrBlank()
    }.distinctBy { titleCacheKey(it) }.filter { item ->
      val key = titleCacheKey(item)
      key != null &&
        synchronized(posterCacheLock) { key !in posterCache }
    }
    if (posterless.isEmpty()) return
    titleScope.launch {
      val pending = ArrayList<SexVideoItem>()
      val pendingLock = Any()
      fun flush() {
        val batch = synchronized(pendingLock) {
          pending.toList().also { pending.clear() }
        }
        if (batch.isNotEmpty()) {
          runCatching { onTitlesUpdated?.invoke(batch) }
        }
      }
      val flusher = launch {
        while (isActive) {
          delay(TITLE_FLUSH_MS)
          flush()
        }
      }
      try {
        coroutineScope {
          posterless.map { item ->
            async {
              val poster = titleSemaphore.withPermit {
                fetchPagePoster(item)
              }
              if (poster != null) {
                synchronized(pendingLock) {
                  pending.add(item.copy(thumbUrl = poster))
                }
              }
            }
          }.awaitAll()
        }
      } catch (_: CancellationException) {
        // Background pass only; cached results stay usable.
      } finally {
        flusher.cancel()
        flush()
      }
    }
  }

  /** Details og:image, validated like a parse-time thumb. */
  private suspend fun fetchPagePoster(item: SexVideoItem): String? {
    val cacheKey = titleCacheKey(item)
    if (cacheKey != null) {
      synchronized(posterCacheLock) {
        posterCache[cacheKey]?.let {
          return it.takeIf { poster -> poster.isNotBlank() }
        }
      }
    }
    // Transient failure: no negative cache (fetched page
    // with no valid og:image only).
    var fetched = false
    val poster =
      try {
        withTimeoutOrNull(TITLE_FETCH_TIMEOUT_MS) {
          val html = fetchTextWithReferer(
            item.pageUrl, item.source.baseUrl + "/",
          )
          fetched = true
          val doc = Jsoup.parse(html, item.pageUrl)
          validThumbUrl(
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    if (cacheKey != null && (poster != null || fetched)) {
      synchronized(posterCacheLock) {
        posterCache[cacheKey] = poster.orEmpty()
        while (posterCache.size > MAX_CACHED_TITLES) {
          posterCache.remove(posterCache.keys.first())
        }
      }
    }
    return poster
  }

  /** Own-page title (og:title, twitter:title, h1, title tag). */
  private suspend fun fetchPageTitle(item: SexVideoItem): String? {
    val cacheKey = titleCacheKey(item)
    if (cacheKey != null) {
      synchronized(titleCacheLock) {
        titleCache[cacheKey]?.let {
          return it.takeIf { title -> title.isNotBlank() }
        }
      }
    }
    // fix208: a gate/lite bot response must not negative-
    // cache the title for the session — the next visit may
    // get the real page. Positive titles still cache.
    var botResponse = false
    val title =
      try {
        withTimeoutOrNull(TITLE_FETCH_TIMEOUT_MS) {
          val html =
            fetchTextWithReferer(
              item.pageUrl,
              item.source.baseUrl + "/",
            )
          botResponse =
            "<title>Pornhub</title>" in html ||
              (html.length < 20_000 && "ageDisclaimer" in html)
          val doc = Jsoup.parse(html, item.pageUrl)
          AdultTitles.cleanPageTitle(
            doc.selectFirst("meta[property=og:title]")
              ?.attr("content"),
          ) ?: AdultTitles.cleanPageTitle(
            doc.selectFirst("meta[name=twitter:title]")
              ?.attr("content"),
          ) ?: AdultTitles.cleanPageTitle(
            doc.selectFirst("h1")?.text(),
          ) ?: AdultTitles.cleanPageTitle(doc.title())
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    if (cacheKey != null && (title != null || !botResponse)) {
      synchronized(titleCacheLock) {
        titleCache[cacheKey] = title.orEmpty()
        while (titleCache.size > MAX_CACHED_TITLES) {
          titleCache.remove(titleCache.keys.first())
        }
      }
    }
    return title
  }

  /**
   * One source only, by title — used by the resolver's cross-source
   * fallback (same title on the next source). No filters: the caller
   * proves the identity itself. A failing source yields an empty
   * list, never an error.
   */
  suspend fun searchSource(
    source: SexVideoSource,
    query: String,
  ): List<SexVideoItem> {
    return searchSourceOutcome(source, query).first
  }

  /**
   * 1.0.51: like [searchSource] but reports whether the search itself
   * failed (network/parse) vs simply found nothing — the dead-video
   * proof in SexVideoResolver needs the distinction: a failed search
   * is transient and blocks the dead marking, an empty one is a
   * completed attempt with no match.
   */
  suspend fun searchSourceOutcome(
    source: SexVideoSource,
    query: String,
  ): Pair<List<SexVideoItem>, Boolean> {
    return try {
      searchOneSource(source, query.trim(), emptyList(), emptySet()) to false
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList<SexVideoItem>() to true
    }
  }

  /**
   * Search across all thirteen sources in parallel. [genres] are canonical
   * genre keys ([SexVideoGenres.GENRE_BY_KEY]); [countries] are English
   * nationality terms ([SexVideoGenres.COUNTRIES]). A failing source
   * contributes nothing instead of failing the whole search.
   *
   * 1.0.40: [sources] restricts the search to the picked sources
   * (empty = all thirteen — the filter default). Only the picked
   * sources are queried, and [SexVideoPage.hasMore] is judged on
   * their raw pages only, so an unpicked source can neither add
   * results nor keep the paging alive.
   *
   * Merge: blank query -> views desc (browse mode, like the hentai
   * catalog); non-blank query -> round-robin over the per-source
   * relevance orders (cross-source view counts are not comparable:
   * Pornhub counts hundreds of millions, RedTube thousands).
   *
   * 1.0.36: [page] is 1-based and shared by all thirteen sources (each
   * maps it to its own convention — Pornhub/RedTube/Eporner/HQPorner
   * take it as-is, XVideos/XNXX take page-1, xHamster search takes
   * `?page=`, FreePornVideos takes `/<page>/`).
   * The old 150-result cap is gone: the caller pages on while
   * [SexVideoPage.hasMore] is true. Each page is merged on its own,
   * so a blank-query page is views-sorted within itself.
   */
  suspend fun searchSexVideos(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    page: Int = 1,
    sources: Set<SexVideoSource> = emptySet(),
    // fix199 work8: picked channels restrict the search to
    // those channels' own listings (union); empty = the
    // ordinary multi-source keyword search below.
    channels: Set<AdultChannelOption> = emptySet(),
    // Staged loading: merged snapshot each time another
    // source lands (see awaitSourceLists). The final result
    // is the same merge over every source; weak titles keep
    // strengthening in the background afterwards.
    onPartial: ((SexVideoPage) -> Unit)? = null,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
  ): NetworkResult<SexVideoPage> {
    if (channels.isNotEmpty()) {
      return searchChannelVideos(
        query = query,
        genres = genres,
        countries = countries,
        channels = channels,
        page = page,
        sources = sources,
        onPartial = onPartial,
        onTitlesUpdated = onTitlesUpdated,
      )
    }
    return try {
      val trimmedQuery = query.trim()
      val genreList = genres.mapNotNull { SexVideoGenres.GENRE_BY_KEY[it] }
      // 1.0.40: only the picked sources are queried, in the fixed
      // best-first order (empty = all thirteen).
      val activeSources =
        if (sources.isEmpty()) SexVideoSource.entries
        else SexVideoSource.entries.filter { it in sources }
      // fix209 workA: a source that errors/times out used to read
      // as an empty page, so ALL sources dying still returned
      // Success(empty) and the UI said "no results". Count real
      // failures (soft-deadline cancellation is not one: it
      // rethrows CancellationException below) so an all-dead
      // search can fail honestly. A source that answers empty
      // (even via a parser that swallows its own error) still
      // counts as answered — one answered source keeps the
      // honest empty state.
      val failedSources = AtomicInteger(0)
      val (rawPerSource, sourcesComplete) =
        coroutineScope {
          val jobs = activeSources.map { source ->
            async {
              // 1.0.46: log the per-source outcome (never the query).
              val searchStartMs = System.currentTimeMillis()
              try {
                // 1.0.43: per-source cap (see SOURCE_TIMEOUT_MS) — a
                // slow source drops out instead of holding the
                // whole search hostage.
                val result = withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                  // 1.0.81: several countries mean ANY of them.
                  // One keyword carrying every country ANDed them
                  // (tag-spam intersection); instead each country
                  // is searched on its own and the pages union.
                  if (countries.size <= 1) {
                    searchOneSource(source, trimmedQuery, genreList, countries, page)
                  } else {
                    coroutineScope {
                      countries
                        .map { country ->
                          async {
                            searchOneSource(
                              source,
                              trimmedQuery,
                              genreList,
                              setOf(country),
                              page,
                            )
                          }
                        }
                        .awaitAll()
                    }
                      .flatten()
                      .distinctBy { it.pageUrl }
                  }
                }
                if (result == null) {
                  failedSources.incrementAndGet()
                  DiagLogger.log("SEARCH", "source=${source.name} result=TIMEOUT ms=$SOURCE_TIMEOUT_MS")
                  emptyList()
                } else {
                  DiagLogger.log(
                    "SEARCH",
                    "source=${source.name} result=OK n=${result.size} " +
                      "ms=${System.currentTimeMillis() - searchStartMs}",
                  )
                  result
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                failedSources.incrementAndGet()
                DiagLogger.log(
                  "SEARCH",
                  "source=${source.name} result=FAIL err=${e::class.simpleName} " +
                    "ms=${System.currentTimeMillis() - searchStartMs}",
                )
                emptyList()
              }
            }
          }
          awaitSourceLists(
            deferreds = jobs,
            minDone = (activeSources.size * 2 + 2) / 3,
            minItems = MIN_ITEMS_SOFT_DEADLINE,
            onSnapshot =
              if (onPartial == null) {
                null
              } else {
                { snapshot ->
                  onPartial(
                    mergeSearchPage(
                      snapshot,
                      activeSources,
                      genreList,
                      countries,
                      trimmedQuery,
                    ),
                  )
                }
              },
          )
        }
      // fix215: 2+ genres — prove the tagless sources' cards
      // once on the final raw lists (snapshots above showed
      // the cheap title/slug proof only). 0/1 genre and the
      // three tagged sources are exactly as before.
      val (verifiedRaw, verifyComplete) =
        if (genreList.size >= 2) {
          verifyMultiGenreRaw(rawPerSource, activeSources, genreList)
        } else {
          rawPerSource to true
        }
      val mergedPage =
        mergeSearchPage(
          verifiedRaw,
          activeSources,
          genreList,
          countries,
          trimmedQuery,
          // hasMore stays on the untouched raw pages: proof
          // dropping a whole page must not end the paging.
          hasMoreOverride = rawPerSource.any { it.isNotEmpty() },
        )
      // fix209 workA: every picked source failed and nothing
      // landed — that is an outage, not "no results".
      if (mergedPage.items.isEmpty() &&
        activeSources.isNotEmpty() &&
        failedSources.get() >= activeSources.size
      ) {
        return NetworkResult.Error(
          NetworkFailure.SourceUnavailable(),
        )
      }
      NetworkResult.Success(
        mergedPage.copy(
          items = strengthenTitles(mergedPage.items, onTitlesUpdated),
          complete =
            sourcesComplete && failedSources.get() == 0 &&
              verifyComplete,
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * The one search merge, shared by staged snapshots and the
   * final page: genre/country re-check per source, then
   * views-desc (blank query) or round-robin (name query),
   * deduped by page URL, cheap title strengthening applied.
   * hasMore is judged on the RAW pages (see SexVideoPage).
   */
  private fun mergeSearchPage(
    rawPerSource: List<List<SexVideoItem>>,
    activeSources: List<SexVideoSource>,
    genreList: List<SexVideoGenre>,
    countries: Set<String>,
    trimmedQuery: String,
    hasMoreOverride: Boolean? = null,
  ): SexVideoPage {
    val hasMore = hasMoreOverride ?: rawPerSource.any { it.isNotEmpty() }
    val perSource =
      rawPerSource.mapIndexed { index, raw ->
        filterSearchResults(activeSources[index], raw, genreList, countries)
      }
    val merged =
      if (trimmedQuery.isBlank()) {
        perSource.flatten().distinctBy { it.pageUrl }
          .sortedByDescending { it.views }
      } else {
        roundRobinMerge(perSource)
      }
    return SexVideoPage(
      items = cheapTitles(merged, perSource.flatten().map { it.title }),
      hasMore = hasMore,
    )
  }

  /**
   * 1.0.43: one feed fetch with the per-source cap (see
   * [SOURCE_TIMEOUT_MS]) — a timed-out source reads as empty
   * instead of holding awaitAll hostage. Only coroutine
   * cancellation propagates; every other failure is an empty list.
   */
  /**
   * 1.0.46: [source] labels the caller for the diagnostics log — a
   * capped-out or failed source used to vanish silently as an empty
   * list, which is exactly how a home row disappeared with no
   * trace. The log line says which source, how many items, how long
   * it took, and why it failed (timeout / exception class).
   */
  private suspend fun cappedFeedFetch(
    source: String,
    fetch: suspend () -> List<SexVideoItem>,
  ): List<SexVideoItem> {
    val startMs = System.currentTimeMillis()
    return try {
      val result = withTimeoutOrNull(SOURCE_TIMEOUT_MS) { fetch() }
      if (result == null) {
        DiagLogger.log("FEED", "source=$source result=TIMEOUT ms=$SOURCE_TIMEOUT_MS")
        emptyList()
      } else {
        DiagLogger.log(
          "FEED",
          "source=$source result=OK n=${result.size} ms=${System.currentTimeMillis() - startMs}",
        )
        result
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      DiagLogger.log(
        "FEED",
        "source=$source result=FAIL err=${e::class.simpleName} " +
          "ms=${System.currentTimeMillis() - startMs}",
      )
      emptyList()
    }
  }

  /**
   * Home feeds, one parallel round. Trending = each source's
   * most-viewed page, internally views-sorted, round-robin merged
   * (cross-source view counts are not comparable). Newest = each
   * source's latest page, internally date-sorted, round-robin merged.
   * XNXX has no verified browse page, so it is search-only and never
   * appears in the feeds — documented, not faked.
   */
  /**
   * Home-row derivations from the 16 source pages, shared
   * by staged snapshots and the final feeds. Pending
   * sources are empty lists, so their rows simply grow
   * when they land. Cheap title strengthening applied.
   */
  private fun buildFeeds(
    pages: List<List<SexVideoItem>>,
  ): SexVideoFeeds {
    val trending =
      roundRobinMerge(
        listOf(
          pages[0].sortedByDescending { it.views },
          pages[2].sortedByDescending { it.views },
          pages[3].sortedByDescending { it.views },
          // 1.0.39: HQPorner cards carry no views — the list keeps
          // page order (views 0) and round-robin still shows it.
          pages[4].sortedByDescending { it.views },
          pages[6].sortedByDescending { it.views },
          pages[10].sortedByDescending { it.views },
          // 1.0.58: the five new feeds join the trending merge
          // like pages[10] (their own lists, views-sorted;
          // Tube8/Thumbzilla cards carry no views, so they keep
          // page order — views 0 — like HQPorner).
          pages[11].sortedByDescending { it.views },
          pages[12].sortedByDescending { it.views },
          pages[13].sortedByDescending { it.views },
          pages[14].sortedByDescending { it.views },
          pages[15].sortedByDescending { it.views },
        ),
      ).take(FEED_SIZE)
    val newest =
      roundRobinMerge(
        listOf(pages[1], pages[2], pages[3], pages[5], pages[7], pages[9], pages[10], pages[11], pages[12], pages[13], pages[14], pages[15]).map { list ->
          list.sortedWith(
            compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
              .thenByDescending { it.views },
          )
        },
      ).take(FEED_SIZE)
    // 1.0.40: "full video 18+" row — FreePornVideos ONLY, latest
    // feed filtered to the site's own "Full Video"-marked cards.
    val fullVideo = pages[7].filter { it.isFullVideo }.take(FEED_SIZE)
    // 1.0.42: "Brazzers" studio row — FreePornVideos ONLY, its
    // /networks/brazzers-com/ feed (all full-length studio videos,
    // page order = the site's own Popular order).
    val brazzers = pages[8].take(FEED_SIZE)
    val candidates = pages.flatten().map { it.title }
    return SexVideoFeeds(
      trending = cheapTitles(trending, candidates),
      newest = cheapTitles(newest, candidates),
      fullVideo = cheapTitles(fullVideo, candidates),
      brazzers = cheapTitles(brazzers, candidates),
    )
  }

  suspend fun fetchFeeds(
    // Staged loading: home rows as each source lands.
    onPartial: ((SexVideoFeeds) -> Unit)? = null,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
  ): NetworkResult<SexVideoFeeds> {
    return try {
      // One parallel round: each source page is fetched exactly once
      // and shared by the trending + newest derivations below.
      val (pages, feedsComplete) =
        coroutineScope {
          val phMv = async { cappedFeedFetch("PORNHUB-MV") { pornhubFeed(orderingMostViewed = true) } }
          val phNew = async { cappedFeedFetch("PORNHUB-NEW") { pornhubFeed(orderingMostViewed = false) } }
          val rt = async { cappedFeedFetch("REDTUBE") { redTubeFeed() } }
          val ep = async { cappedFeedFetch("EPORNER") { epornerFeed() } }
          val hqT = async { cappedFeedFetch("HQPORNER-TOP") { hqpornerTop() } }
          val hqN = async { cappedFeedFetch("HQPORNER-NEW") { hqpornerNewest() } }
          val fpvMp = async { cappedFeedFetch("FPV-POPULAR") { freePornVideosMostPopular() } }
          val fpvLat = async { cappedFeedFetch("FPV-LATEST") { freePornVideosLatest() } }
          val fpvBrz = async { cappedFeedFetch("FPV-BRAZZERS") { freePornVideosBrazzers() } }
          val xv = async { cappedFeedFetch("XVIDEOS") { xVideosNew() } }
          val xh = async { cappedFeedFetch("XHAMSTER") { xHamsterNewest() } }
          // 1.0.58: five more feeds, same single-round pattern.
          val pt = async { cappedFeedFetch("PORNTREX") { pornTrexFeed() } }
          val yj = async { cappedFeedFetch("YOUJIZZ") { youJizzFeed() } }
          val t8 = async { cappedFeedFetch("TUBE8") { tube8Feed() } }
          val tz = async { cappedFeedFetch("THUMBZILLA") { thumbzillaFeed() } }
          val tn = async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed() } }
          awaitSourceLists(
            deferreds =
              listOf(
                phMv, phNew, rt, ep, hqT, hqN, fpvMp, fpvLat,
                fpvBrz, xv, xh, pt, yj, t8, tz, tn,
              ),
            minDone = 11,
            minItems = 120,
            onSnapshot =
              if (onPartial == null) {
                null
              } else {
                { snapshot -> onPartial(buildFeeds(snapshot)) }
              },
          )
        }
      val feeds = buildFeeds(pages)
      if (feeds.trending.isEmpty() && feeds.newest.isEmpty()) {
        NetworkResult.Error(NetworkFailure.SourceUnavailable())
      } else {
        // One title-strengthening pass over every row
        // together (deduped by page URL): free fixes now,
        // every weak title fetched in the background.
        val combined =
          (feeds.trending + feeds.newest +
            feeds.fullVideo + feeds.brazzers)
            .distinctBy { it.pageUrl }
        val strengthened =
          strengthenTitles(combined, onTitlesUpdated)
            .associateBy { it.pageUrl }
        fun row(items: List<SexVideoItem>): List<SexVideoItem> =
          items.map { strengthened[it.pageUrl] ?: it }
        NetworkResult.Success(
          SexVideoFeeds(
            trending = row(feeds.trending),
            newest = row(feeds.newest),
            complete = feedsComplete,
            fullVideo = row(feeds.fullVideo),
            brazzers = row(feeds.brazzers),
          ),
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * One feed page for a «مشاهده همه» section page (1.0.36: the
   * sex-video section pages page endlessly instead of slicing one
   * fetched list). [trending] picks the most-viewed derivation,
   * otherwise newest-first. Same source sets and merge rules as
   * [fetchFeeds] (XNXX stays search-only — no browse page); only
   * the pages its kind needs are fetched. [SexVideoPage.hasMore]
   * is true while any source's raw page is non-empty.
   */
  suspend fun fetchFeedPage(
    trending: Boolean,
    page: Int,
    // Staged loading: merged snapshot per landed source.
    onPartial: ((SexVideoPage) -> Unit)? = null,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
  ): NetworkResult<SexVideoPage> {
    return try {
      val (rawLists, feedComplete) =
        coroutineScope {
          val jobs =
            if (trending) {
              listOf(
                async { cappedFeedFetch("PORNHUB-MV") { pornhubFeed(orderingMostViewed = true, page) } },
                async { cappedFeedFetch("REDTUBE") { redTubeFeed(page) } },
                async { cappedFeedFetch("EPORNER") { epornerFeed(page) } },
                async { cappedFeedFetch("HQPORNER-TOP") { hqpornerTop(page) } },
                async { cappedFeedFetch("FPV-POPULAR") { freePornVideosMostPopular(page) } },
                async { cappedFeedFetch("XHAMSTER") { xHamsterNewest(page) } },
                async { cappedFeedFetch("PORNTREX") { pornTrexFeed(page) } },
                async { cappedFeedFetch("YOUJIZZ") { youJizzFeed(page) } },
                async { cappedFeedFetch("TUBE8") { tube8Feed(page) } },
                async { cappedFeedFetch("THUMBZILLA") { thumbzillaFeed(page) } },
                async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed(page) } },
              )
            } else {
              listOf(
                async { cappedFeedFetch("PORNHUB-NEW") { pornhubFeed(orderingMostViewed = false, page) } },
                async { cappedFeedFetch("REDTUBE") { redTubeFeed(page) } },
                async { cappedFeedFetch("EPORNER") { epornerFeed(page) } },
                async { cappedFeedFetch("HQPORNER-NEW") { hqpornerNewest(page) } },
                async { cappedFeedFetch("FPV-LATEST") { freePornVideosLatest(page) } },
                async { cappedFeedFetch("XVIDEOS") { xVideosNew(page) } },
                async { cappedFeedFetch("XHAMSTER") { xHamsterNewest(page) } },
                async { cappedFeedFetch("PORNTREX") { pornTrexFeed(page) } },
                async { cappedFeedFetch("YOUJIZZ") { youJizzFeed(page) } },
                async { cappedFeedFetch("TUBE8") { tube8Feed(page) } },
                async { cappedFeedFetch("THUMBZILLA") { thumbzillaFeed(page) } },
                async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed(page) } },
              )
            }
          awaitSourceLists(
            deferreds = jobs,
            minDone = (jobs.size * 2 + 2) / 3,
            minItems = MIN_ITEMS_SOFT_DEADLINE,
            onSnapshot =
              if (onPartial == null) {
                null
              } else {
                { snapshot ->
                  onPartial(mergeFeedPage(snapshot, trending))
                }
              },
          )
        }
      val mergedPage = mergeFeedPage(rawLists, trending)
      NetworkResult.Success(
        mergedPage.copy(
          items = strengthenTitles(mergedPage.items, onTitlesUpdated),
          complete = feedComplete,
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * The one feed-page merge, shared by staged snapshots and
   * the final page: per-source sort (views or date), then
   * round-robin, deduped by page URL, cheap titles applied.
   * hasMore is true while any raw page is non-empty.
   */
  private fun mergeFeedPage(
    rawLists: List<List<SexVideoItem>>,
    trending: Boolean,
  ): SexVideoPage {
    val merged =
      if (trending) {
        roundRobinMerge(
          rawLists.map { it.sortedByDescending { item -> item.views } },
        )
      } else {
        roundRobinMerge(
          rawLists.map { list ->
            list.sortedWith(
              compareByDescending<SexVideoItem> {
                it.publishedAtUnix ?: Long.MIN_VALUE
              }.thenByDescending { it.views },
            )
          },
        )
      }
    return SexVideoPage(
      items = cheapTitles(merged, rawLists.flatten().map { it.title }),
      hasMore = rawLists.any { it.isNotEmpty() },
    )
  }

  /**
   * One "full video 18+" page for its «مشاهده همه» section page
   * (1.0.40): FreePornVideos ONLY, latest feed filtered to the
   * site's own "Full Video"-marked cards, newest-first. Pages
   * endlessly like the other sex-video sections: [SexVideoPage.hasMore]
   * is judged on the RAW latest page (a filtered-empty page never
   * ends the paging early — later pages can still hold full videos).
   */
  suspend fun fetchFullVideoFeedPage(
    page: Int,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
  ): NetworkResult<SexVideoPage> {
    return try {
      val raw = freePornVideosLatest(page)
      val items =
        raw.filter { it.isFullVideo }
          .sortedWith(
            compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
              .thenByDescending { it.views },
          )
      NetworkResult.Success(
        SexVideoPage(
          items = strengthenTitles(items, onTitlesUpdated),
          hasMore = raw.isNotEmpty(),
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * One "Brazzers" studio page for its «مشاهده همه» section page
   * (1.0.42): FreePornVideos ONLY, its /networks/brazzers-com/ feed
   * (all full-length studio videos). Pages endlessly like the other
   * sex-video sections: [SexVideoPage.hasMore] is judged on the RAW
   * networks page.
   */
  suspend fun fetchBrazzersFeedPage(
    page: Int,
    onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
  ): NetworkResult<SexVideoPage> {
    return try {
      val raw = freePornVideosBrazzers(page)
      val items =
        raw.sortedWith(
          compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
            .thenByDescending { it.views },
        )
      NetworkResult.Success(
        SexVideoPage(
          items = strengthenTitles(items, onTitlesUpdated),
          hasMore = raw.isNotEmpty(),
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * Direct playable links for one video, from its own page.
   * MP4s first (downloadable), HLS after (playback-only). Empty when
   * the page carries no playable link at all.
   */
  suspend fun fetchVideoLinks(item: SexVideoItem): NetworkResult<List<SexVideoLink>> {
    return try {
      val links =
        when (item.source) {
          SexVideoSource.PORNHUB -> pornhubVideoLinks(item.pageUrl)
          SexVideoSource.REDTUBE -> redTubeVideoLinks(item)
          SexVideoSource.EPORNER -> epornerVideoLinks(item)
          SexVideoSource.HQPORNER -> hqpornerVideoLinks(item.pageUrl)
          SexVideoSource.FREEPORNVIDEOS -> freePornVideosVideoLinks(item.pageUrl)
          SexVideoSource.XVIDEOS -> xVideosVideoLinks(item.pageUrl)
          SexVideoSource.XNXX -> xVideosVideoLinks(item.pageUrl)
          SexVideoSource.XHAMSTER -> xHamsterVideoLinks(item.pageUrl)
          SexVideoSource.PORNTREX -> pornTrexVideoLinks(item.pageUrl)
          SexVideoSource.YOUJIZZ -> youJizzVideoLinks(item.pageUrl)
          SexVideoSource.TUBE8 -> tube8VideoLinks(item)
          SexVideoSource.THUMBZILLA -> thumbzillaVideoLinks(item)
          SexVideoSource.TNAFLIX -> tnaFlixVideoLinks(item)
        }
      if (links.isEmpty()) {
        NetworkResult.Error(NetworkFailure.SourceUnavailable())
      } else {
        NetworkResult.Success(links)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  // Animation-mode entry points (fetchAnimationTag,
  // fetchAnimationFeed, fetchAnimationCategoryIntersection,
  // searchAnimation, fetchAnimationTags,
  // fetchAnimationVideoLinks) live in
  // SexVideoApiClientAnimation.kt as extension functions
  // (fix199 split for the single-file push size cap).

  // ------------------------------------------------------------------
  // Search: one source
  // ------------------------------------------------------------------

  private suspend fun searchOneSource(
    source: SexVideoSource,
    query: String,
    genres: List<SexVideoGenre>,
    countries: Set<String>,
    page: Int = 1,
  ): List<SexVideoItem> {
    // 1.0.81: EVERY selected genre reaches the server. Before,
    // only the first genre was sent (and six sources got none)
    // while the client re-check demanded all of them, so the
    // second genre only ever deleted results — blonde+anal
    // filtered RedTube and Eporner page 1 to zero (verified live
    // 2026-12-07). Keyword sources take every genre key in the
    // keyword; Pornhub takes the first mappable genre as its
    // category (repeated/comma categories do not AND) with the
    // rest in the search text; RedTube takes a tags[] per genre.
    val baseParts = (listOf(query) + countries.sorted()).filter { it.isNotBlank() }
    val keywordWithGenres =
      (baseParts + genres.map { it.key }).joinToString(" ").trim()
    val baseKeyword = baseParts.joinToString(" ").trim()
    // 1.0.36: the RAW page — the caller applies the client-side
    // re-check ([filterSearchResults]) and judges hasMore on the raw
    // page, so a filtered-empty page never ends the paging early.
    return when (source) {
      SexVideoSource.PORNHUB -> {
        val categoryGenre = genres.firstOrNull { it.pornhubCategory != null }
        val restKeys =
          genres.filter { it !== categoryGenre }.map { it.key }
        pornhubSearch(
          keyword = (baseParts + restKeys).joinToString(" ").trim(),
          category = categoryGenre?.pornhubCategory,
          page = page,
        )
      }
      SexVideoSource.REDTUBE -> {
        val tags = genres.mapNotNull { it.redTubeTag }
        val restKeys =
          genres.filter { it.redTubeTag == null }.map { it.key }
        redTubeSearch(
          keyword = (baseParts + restKeys).joinToString(" ").trim(),
          tags = tags,
          page = page,
        )
      }
      SexVideoSource.EPORNER -> epornerSearch(keywordWithGenres, page)
      SexVideoSource.HQPORNER -> hqpornerSearch(baseKeyword, genres, page)
      SexVideoSource.FREEPORNVIDEOS ->
        freePornVideosSearch(baseKeyword, genres, page)
      SexVideoSource.XVIDEOS -> xVideosSearch(baseKeyword, genres, page)
      SexVideoSource.XNXX -> xNxxSearch(baseKeyword, genres, page)
      SexVideoSource.XHAMSTER -> xHamsterSearch(baseKeyword, genres, page)
      SexVideoSource.PORNTREX -> pornTrexSearch(keywordWithGenres, page)
      SexVideoSource.YOUJIZZ -> youJizzSearch(keywordWithGenres, page)
      SexVideoSource.TUBE8 -> tube8Search(keywordWithGenres, page)
      SexVideoSource.THUMBZILLA -> thumbzillaSearch(keywordWithGenres, page)
      SexVideoSource.TNAFLIX -> tnaFlixSearch(keywordWithGenres, page)
    }
  }

  /**
   * Client-side re-check where the source returns tags: every
   * selected genre must be carried (AND); a country mention is
   * ANY-of (1.0.81 — several countries mean any of them, matching
   * the per-country fan-out). Scrape sources return no tags:
   * with 0/1 genre the keyword search IS their filter; with
   * 2+ genres fix215 demands title/slug or details-tag proof.
   */
  private fun filterSearchResults(
    source: SexVideoSource,
    raw: List<SexVideoItem>,
    genres: List<SexVideoGenre>,
    countries: Set<String>,
  ): List<SexVideoItem> {
    if (genres.isEmpty() && countries.isEmpty()) return raw
    return raw.filter { item ->
      val tags = item.tags
      // fix215: 2+ genres on a tagless source need proof —
      // cheap title/slug words, or real tags (the verified
      // enriched card swapped into the raw list). Unproven
      // cards stay out of snapshots and out of the final
      // page unless verifyMultiGenreRaw proves them.
      val genresOk =
        if (genres.size >= 2 &&
          source in SEX_VIDEO_SOURCES_WITHOUT_CARD_TAGS
        ) {
          SexVideoGenres.titleOrSlugCarriesAllGenres(
            item.title,
            item.pageUrl,
            genres,
          ) || SexVideoGenres.tagsCarryAllGenres(tags, genres)
        } else genres.all { genre ->
          when (source) {
            SexVideoSource.HQPORNER, SexVideoSource.FREEPORNVIDEOS, SexVideoSource.XVIDEOS, SexVideoSource.XNXX, SexVideoSource.XHAMSTER, SexVideoSource.PORNTREX, SexVideoSource.YOUJIZZ, SexVideoSource.TUBE8, SexVideoSource.THUMBZILLA, SexVideoSource.TNAFLIX ->
              true // no tags in the list — keyword search already applied
            else -> SexVideoGenres.tagsCarryGenre(tags, genre.key)
          }
        }
      val countriesOk =
        countries.isEmpty() || countries.any { country ->
          when (source) {
            SexVideoSource.HQPORNER, SexVideoSource.FREEPORNVIDEOS, SexVideoSource.XVIDEOS, SexVideoSource.XNXX, SexVideoSource.XHAMSTER, SexVideoSource.PORNTREX, SexVideoSource.YOUJIZZ, SexVideoSource.TUBE8, SexVideoSource.THUMBZILLA, SexVideoSource.TNAFLIX ->
              true // no tags in the list — keyword search already applied
            else -> SexVideoGenres.mentionsCountry(tags, item.title, country)
          }
        }
      genresOk && countriesOk
    }
  }

  /** Round-robin merge preserving each source's own order. */
  private fun roundRobinMerge(lists: List<List<SexVideoItem>>): List<SexVideoItem> {
    val out = ArrayList<SexVideoItem>()
    val seen = HashSet<String>()
    var index = 0
    var added: Boolean
    do {
      added = false
      for (list in lists) {
        val item = list.getOrNull(index) ?: continue
        if (seen.add(item.pageUrl)) {
          out.add(item)
          added = true
        }
      }
      index++
    } while (added)
    return out
  }

  // ------------------------------------------------------------------
  // Pornhub (Webmasters JSON API)
  // ------------------------------------------------------------------

  internal suspend fun pornhubSearch(
    keyword: String,
    category: String?,
    page: Int = 1,
    ordering: String? = null,
  ): List<SexVideoItem> {
    val url =
      buildString {
        append("https://www.pornhub.com/webmasters/search?search=")
        append(encode(keyword))
        if (!category.isNullOrBlank()) {
          append("&category=")
          append(encode(category))
        }
        if (!ordering.isNullOrBlank()) {
          append("&ordering=")
          append(encode(ordering))
        }
        // 1.0.36: 1-based page — verified live 2026-12-04 (page 1 vs
        // 2: 30 vs 30 videos, zero overlap).
        append("&page=")
        append(page.coerceAtLeast(1))
      }
    // 1.0.81: via the proxy roughly half the answers are an
    // anti-bot HTML page (HTTP 200) instead of JSON (verified
    // live 2026-12-07: 4 of 8). One retry turns most of those
    // silent zeroes back into results.
    var body = fetchText(url)
    if (!body.trimStart().startsWith("{")) {
      body = fetchText(url)
    }
    return parsePornhubVideos(body)
  }

  private suspend fun pornhubFeed(orderingMostViewed: Boolean, page: Int = 1): List<SexVideoItem> {
    val ordering = if (orderingMostViewed) "mostviewed" else "newest"
    val url = "https://www.pornhub.com/webmasters/search?search=&ordering=$ordering&page=${page.coerceAtLeast(1)}"
    return parsePornhubVideos(fetchText(url))
  }

  private fun parsePornhubVideos(body: String): List<SexVideoItem> {
    // 1.0.43: via some proxy IPs the API answers an anti-bot HTML
    // challenge (HTTP 200) instead of JSON — that is a dead source,
    // not a parse error: return nothing instead of throwing.
    if (!body.trimStart().startsWith("{")) return emptyList()
    val root = JSONObject(body)
    val videos = root.optJSONArray("videos") ?: JSONArray()
    val out = ArrayList<SexVideoItem>(videos.length())
    for (i in 0 until videos.length()) {
      val obj = videos.optJSONObject(i) ?: continue
      val url = obj.optString("url").trim()
      val title = obj.optString("title").trim()
      val videoId = obj.optString("video_id").trim()
      if (url.isBlank() || title.isBlank() || videoId.isBlank()) continue
      val tags = ArrayList<String>()
      obj.optJSONArray("tags")?.let { arr ->
        for (j in 0 until arr.length()) {
          arr.optJSONObject(j)?.optString("tag_name")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
        }
      }
      obj.optJSONArray("categories")?.let { arr ->
        for (j in 0 until arr.length()) {
          arr.optJSONObject(j)?.optString("category")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
        }
      }
      out.add(
        SexVideoItem(
          source = SexVideoSource.PORNHUB,
          rawId = videoId,
          title = title,
          pageUrl = url,
          // 1.0.47 validated; fix211 keeps the signed /plain/
          // thumbs the API ships today (200 live-probed).
          thumbUrl = validThumbUrl(obj.optString("default_thumb").takeIf { it.isNotBlank() }),
          durationSeconds = parseDuration(obj.optString("duration")),
          views = obj.optLong("views", 0L),
          ratingPercent = obj.optDouble("rating", Double.NaN).takeIf { !it.isNaN() }?.toInt(),
          publishedAtUnix = parseDateTime(obj.optString("publish_date")),
          tags = tags,
        ),
      )
    }
    return out
  }

  private suspend fun pornhubVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = fetchText(pageUrl)
    val out = ArrayList<SexVideoLink>()
    // Direct MP4s: ev.phncdn.com/.../240P_1000K_<id>.mp4?... (quality
    // is in the URL itself). pix-fl URLs are image-processing URLs,
    // not video — never collected (they contain "/plain/").
    val mp4Regex = Regex("https://ev\\.phncdn\\.com/[^\"'\\s]*?(\\d+)P_\\d+K_[^\"'\\s]*?\\.mp4[^\"'\\s]*")
    for (match in mp4Regex.findAll(html)) {
      val height = match.groupValues[1].toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      val url = match.value.replace("&amp;", "&")
      if (out.none { it.url == url }) {
        out.add(
          SexVideoLink(
            url = url,
            qualityLabel = normalizeQualityLabel("${height}p"),
            height = height,
            isDirectMp4 = true,
          ),
        )
      }
    }
    // HLS fallback: em-h.phncdn.com/.../720P_4000K_<id>.mp4/master.m3u8
    val hlsRegex = Regex("https://em-h\\.phncdn\\.com/[^\"'\\s]*?(\\d+)P_\\d+K_[^\"'\\s]*?/master\\.m3u8[^\"'\\s]*")
    for (match in hlsRegex.findAll(html)) {
      val height = match.groupValues[1].toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      val url = match.value.replace("&amp;", "&")
      if (out.none { it.url == url }) {
        out.add(
          SexVideoLink(
            url = url,
            qualityLabel = normalizeQualityLabel("${height}p"),
            height = height,
            isDirectMp4 = false,
          ),
        )
      }
    }
    return out.sortedByDescending { it.height ?: 0 }
  }

  // ------------------------------------------------------------------
  // RedTube (JSON API)
  // ------------------------------------------------------------------

  internal suspend fun redTubeSearch(
    keyword: String,
    tags: List<String>,
    page: Int = 1,
  ): List<SexVideoItem> {
    val url =
      buildString {
        append("https://api.redtube.com/?data=redtube.Videos.searchVideos&search=")
        append(encode(keyword))
        // 1.0.81: one tags[] per selected genre — the API ANDs
        // them server-side (verified live: blonde+anal 20 -> 19
        // kept, vs 0 when only the first tag was sent).
        for (tag in tags) {
          if (tag.isNotBlank()) {
            append("&tags[]=")
            append(encode(tag))
          }
        }
        // 1.0.36: 1-based page — verified live 2026-12-04 (page 1 vs
        // 2: 20 vs 20 videos, zero overlap).
        append("&output=json&page=")
        append(page.coerceAtLeast(1))
      }
    return parseRedTubeVideos(fetchText(url))
  }

  private suspend fun redTubeFeed(page: Int = 1): List<SexVideoItem> {
    val url = "https://api.redtube.com/?data=redtube.Videos.searchVideos&search=&output=json&page=${page.coerceAtLeast(1)}"
    return parseRedTubeVideos(fetchText(url))
  }

  private fun parseRedTubeVideos(body: String): List<SexVideoItem> {
    val root = JSONObject(body)
    val videos = root.optJSONArray("videos") ?: JSONArray()
    val out = ArrayList<SexVideoItem>(videos.length())
    for (i in 0 until videos.length()) {
      val video = videos.optJSONObject(i)?.optJSONObject("video") ?: continue
      val url = video.optString("url").trim()
      val title = video.optString("title").trim()
      val videoId = video.optString("video_id").trim()
      if (url.isBlank() || title.isBlank() || videoId.isBlank()) continue
      val tags = ArrayList<String>()
      video.optJSONArray("tags")?.let { arr ->
        for (j in 0 until arr.length()) {
          arr.optJSONObject(j)?.optString("tag_name")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
        }
      }
      val defaultThumb = video.optString("default_thumb").takeIf { it.isNotBlank() }
      out.add(
        SexVideoItem(
          source = SexVideoSource.REDTUBE,
          rawId = videoId,
          title = title,
          pageUrl = url,
          // 1.0.47: validated + salvaged (see redTubeThumbUrl) — a
          // broken default no longer ships as a doomed request.
          thumbUrl = redTubeThumbUrl(video, defaultThumb),
          durationSeconds = parseDuration(video.optString("duration")),
          views = video.optLong("views", 0L),
          ratingPercent = video.optString("rating").toDoubleOrNull()?.toInt(),
          publishedAtUnix = parseDateTime(video.optString("publish_date")),
          tags = tags,
        ),
      )
    }
    return out
  }

  /**
   * 1.0.38: `default_thumb` is only 180x135. `thumbs[]` carries the
   * same 16 frames in 5 sizes; `big` is 432x324. Return the `big`
   * entry whose frame number matches `default_thumb`'s trailing
   * frame number, so the poster is the same scene, just bigger.
   * Frame-0 defaults have no same-frame `big` (`thumbs[]` is frames
   * 1-16): those keep the 180x135 default rather than showing a
   * different scene's frame 1.
   */
  private fun redTubeBigThumb(video: JSONObject, defaultThumb: String?): String? {
    if (defaultThumb.isNullOrBlank() || !defaultThumb.endsWith(".jpg")) return null
    val frame = defaultThumb.substringBeforeLast(".jpg").takeLastWhile { it.isDigit() }
    if (frame.isBlank() || frame == "0") return null
    val thumbs = video.optJSONArray("thumbs") ?: return null
    for (i in 0 until thumbs.length()) {
      val entry = thumbs.optJSONObject(i) ?: continue
      if (entry.optString("size") != "big") continue
      val src = entry.optString("src").takeIf { it.isNotBlank() } ?: continue
      if (!src.endsWith(".jpg")) continue
      if (src.substringBeforeLast(".jpg").takeLastWhile { it.isDigit() } == frame) {
        // 1.0.47: the big entry is validated too — keep looking if
        // it is the same broken template as the default.
        validThumbUrl(src)?.let { return it }
      }
    }
    return null
  }

  /**
   * 1.0.47: RedTube thumb resolution with salvage. A valid default
   * keeps the 1.0.38 rule (same-frame `big`, else the default
   * itself — frame-0 videos keep the small default, never another
   * frame's poster, because the default WORKS). A BROKEN default
   * (empty path segment — the API's template for videos whose
   * thumbs were never generated) is salvaged in order: (1) another
   * size of the same frame, (2) any other frame of the same video
   * (a real frame beats a placeholder); nothing valid -> null.
   * Verified live 2026-12-04: for the broken videos ALL 80
   * `thumbs[]` entries are broken too (frame 0: 200 + 14-byte HTML,
   * frames 1+: 410), so they land on the placeholder — but the
   * salvage runs anyway, so a future mixed API response still
   * yields a real poster instead of nothing.
   */
  private fun redTubeThumbUrl(video: JSONObject, defaultThumb: String?): String? {
    val validDefault = validThumbUrl(defaultThumb)
    if (validDefault != null) {
      return redTubeBigThumb(video, validDefault) ?: validDefault
    }
    return redTubeSalvageThumb(video, defaultThumb)
  }

  private fun redTubeSalvageThumb(video: JSONObject, defaultThumb: String?): String? {
    val defaultFrame =
      defaultThumb?.substringBeforeLast(".jpg")?.takeLastWhile { it.isDigit() }.orEmpty()
    val thumbs = video.optJSONArray("thumbs") ?: return null
    // Rank: same frame first, `big` size first. Every candidate is
    // validated — a `//` URL never escapes, whatever the API ships.
    val candidates = ArrayList<Pair<Int, String>>()
    for (i in 0 until thumbs.length()) {
      val entry = thumbs.optJSONObject(i) ?: continue
      val src = validThumbUrl(entry.optString("src").takeIf { it.isNotBlank() }) ?: continue
      val frame = src.substringBeforeLast(".jpg").takeLastWhile { it.isDigit() }
      val rank =
        (if (frame == defaultFrame && defaultFrame.isNotEmpty()) 0 else 1) * 2 +
          if (entry.optString("size") == "big") 0 else 1
      candidates.add(rank to src)
    }
    return candidates.minByOrNull { it.first }?.second
  }

  private suspend fun redTubeVideoLinks(item: SexVideoItem): List<SexVideoLink> {
    val html = fetchText(item.pageUrl)
    val out = ArrayList<SexVideoLink>()
    // 1.0.49 (Fix 2b): RedTube no longer embeds the main video's
    // direct MP4s on the page — the stale _fb.mp4 scrape below
    // finds ZERO own-id links, even for old videos with real thumbs
    // (verified live 2026-12-04 on 314218311 and on 198849051), so
    // every no-thumb RedTube feed video failed playback with a link
    // error. Streams now come from the tokenized media endpoints
    // embedded in the page: /media/mp4?s=<token> returns a JSON
    // array of signed MP4s (1080/720/480/240), /media/hls?s=<token>
    // the HLS masters. The token is base64url JSON {"vkey":<id>,...}
    // — only the token whose vkey matches this video is used, so a
    // related video's token can never be served for it. The signed
    // URLs are time-bound (~2 h) and resolved per play, like
    // Pornhub's. MP4 first, HLS as fallback, legacy scrape last.
    out += redTubeMediaLinks(html, item, "mp4", isDirectMp4 = true)
    if (out.isEmpty()) {
      out += redTubeMediaLinks(html, item, "hls", isDirectMp4 = false)
    }
    if (out.isEmpty()) {
      out += redTubeLegacyFbLinks(html, item)
    }
    return out.sortedByDescending { it.height ?: 0 }
  }

  /**
   * One tokenized media endpoint (/media/mp4 or /media/hls): find
   * the token for THIS video's vkey, fetch its JSON, build links.
   * The page embeds the token with escaped slashes
   * (\/media\/mp4?s=...) — the regex tolerates both forms.
   */
  private suspend fun redTubeMediaLinks(
    html: String,
    item: SexVideoItem,
    kind: String,
    isDirectMp4: Boolean,
  ): List<SexVideoLink> {
    val tokenRegex = Regex("""\\?/media\\?/$kind\?s=([A-Za-z0-9+/=_-]+)""")
    val out = ArrayList<SexVideoLink>()
    for (match in tokenRegex.findAll(html)) {
      val token = match.groupValues[1]
      if (redTubeTokenVkey(token) != item.rawId) continue
      val endpoint =
        "https://www.redtube.com/media/$kind?s=" + URLEncoder.encode(token, "UTF-8")
      val json =
        runCatching { fetchTextWithReferer(endpoint, item.pageUrl) }.getOrNull() ?: continue
      val entries = runCatching { JSONArray(json) }.getOrNull() ?: continue
      for (i in 0 until entries.length()) {
        val entry = entries.optJSONObject(i) ?: continue
        if (entry.optString("format") != kind) continue
        val height = entry.optString("quality").toIntOrNull() ?: continue
        if (height > MAX_ADULT_HEIGHT) continue
        val url = entry.optString("videoUrl").replace("&amp;", "&")
        if (url.isBlank() || out.any { it.url == url }) continue
        out.add(
          SexVideoLink(
            url = url,
            qualityLabel = normalizeQualityLabel("${height}p"),
            height = height,
            isDirectMp4 = isDirectMp4,
          ),
        )
      }
      if (out.isNotEmpty()) return out
    }
    return out
  }

  /** The vkey inside a /media/ token (base64url JSON), or null. */
  internal fun redTubeTokenVkey(token: String): String? {
    return try {
      val padded = token + "=".repeat((4 - token.length % 4) % 4)
      val decoded = Base64.getUrlDecoder().decode(padded).decodeToString()
      Regex("""\"vkey\":(\d+)""").find(decoded)?.groupValues?.get(1)
    } catch (_: Exception) {
      null
    }
  }

  /**
   * The pre-1.0.49 scrape: direct _fb.mp4 links carrying the video
   * id. Kept as a last resort — it returns nothing on RedTube's
   * current pages, but if the site reverts, playback still works.
   */
  private fun redTubeLegacyFbLinks(html: String, item: SexVideoItem): List<SexVideoLink> {
    val out = ArrayList<SexVideoLink>()
    // Only the MAIN video's own MP4s: the URL carries the video id
    // (…/<id>/360P_360K_<id>_fb.mp4); the page also lists related
    // videos' MP4s, which must never be served for this video.
    val mp4Regex = Regex("https://ev-ph\\.rdtcdn\\.com/[^\"'\\s]*?(\\d+)P_\\d+K_(\\d+)_fb\\.mp4[^\"'\\s]*")
    for (match in mp4Regex.findAll(html)) {
      if (match.groupValues[2] != item.rawId) continue
      val height = match.groupValues[1].toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      val url = match.value.replace("&amp;", "&")
      if (out.none { it.url == url }) {
        out.add(
          SexVideoLink(
            url = url,
            qualityLabel = normalizeQualityLabel("${height}p"),
            height = height,
            isDirectMp4 = true,
          ),
        )
      }
    }
    return out.sortedByDescending { it.height ?: 0 }
  }

  // ------------------------------------------------------------------
  // Eporner (JSON API v2)
  // ------------------------------------------------------------------

  private suspend fun epornerSearch(keyword: String, page: Int = 1): List<SexVideoItem> {
    // 1.0.36: 1-based page — verified live 2026-12-04 (page 1 vs 2:
    // 5 vs 5 videos at per_page=5, zero overlap).
    val url =
      "https://www.eporner.com/api/v2/video/search/?query=" + encode(keyword) +
        "&per_page=20&page=${page.coerceAtLeast(1)}&thumbsize=big&order=latest&gay=0&lq=0&format=json"
    return parseEpornerVideos(fetchText(url))
  }

  private suspend fun epornerFeed(page: Int = 1): List<SexVideoItem> {
    val url =
      "https://www.eporner.com/api/v2/video/search/?query=&per_page=20&page=${page.coerceAtLeast(1)}" +
        "&thumbsize=big&order=latest&gay=0&lq=0&format=json"
    return parseEpornerVideos(fetchText(url))
  }

  private fun parseEpornerVideos(body: String): List<SexVideoItem> {
    val root = JSONObject(body)
    val videos = root.optJSONArray("videos") ?: JSONArray()
    val out = ArrayList<SexVideoItem>(videos.length())
    for (i in 0 until videos.length()) {
      val obj = videos.optJSONObject(i) ?: continue
      val url = obj.optString("url").trim()
      val title = obj.optString("title").trim()
      val id = obj.optString("id").trim()
      if (url.isBlank() || title.isBlank() || id.isBlank()) continue
      val tags =
        obj.optString("keywords").split(',')
          .map { it.trim() }.filter { it.isNotBlank() }
      val lengthSeconds =
        obj.optInt("length_min", 0) * 60 + obj.optInt("length_sec", 0)
      out.add(
        SexVideoItem(
          source = SexVideoSource.EPORNER,
          rawId = id,
          title = title,
          pageUrl = url,
          // 1.0.47: validated (see validThumbUrl).
          thumbUrl = validThumbUrl(obj.optJSONObject("default_thumb")?.optString("src")?.takeIf { it.isNotBlank() }),
          durationSeconds = lengthSeconds.takeIf { it > 0 },
          views = obj.optLong("views", 0L),
          ratingPercent = obj.optString("rate").toDoubleOrNull()?.let { (it / 5.0 * 100).toInt() },
          publishedAtUnix = parseDateTime(obj.optString("added")),
          tags = tags,
        ),
      )
    }
    return out
  }

  private suspend fun epornerVideoLinks(item: SexVideoItem): List<SexVideoLink> {
    // The embed page carries the direct MP4: gvideo.eporner.com/<id>/<id>.mp4
    // NOTE 1.0.84: that gvideo MP4 proved decorative — 403 in
    // every mode through the proxy and direct (live 2026-12-07),
    // so real-film Eporner playback likely hits the same 403.
    // This real-film path is deliberately untouched in fix185;
    // animation playback uses the proven /xhr/video path instead
    // ([fetchAnimationVideoLinks]).
    val embedHtml =
      runCatching { fetchText("https://www.eporner.com/embed/${item.rawId}/") }.getOrNull()
    val mp4Regex = Regex("https://gvideo\\.eporner\\.com/[^\"'\\s]+\\.mp4")
    val fromEmbed = embedHtml?.let { mp4Regex.find(it)?.value }
    if (!fromEmbed.isNullOrBlank()) {
      return listOf(
        SexVideoLink(
          url = fromEmbed,
          qualityLabel = "Auto",
          height = null,
          isDirectMp4 = true,
        ),
      )
    }
    // Fallback: the video page's download path (240p).
    val pageHtml = runCatching { fetchText(item.pageUrl) }.getOrNull() ?: return emptyList()
    val dload = Regex("dload/${Regex.escape(item.rawId)}/240/[^\"'\\s]+-240p\\.mp4").find(pageHtml)?.value
    if (!dload.isNullOrBlank()) {
      return listOf(
        SexVideoLink(
          url = "https://www.eporner.com/$dload",
          qualityLabel = normalizeQualityLabel("240p"),
          height = 240,
          isDirectMp4 = true,
        ),
      )
    }
    val fromPage = mp4Regex.find(pageHtml)?.value
    if (!fromPage.isNullOrBlank()) {
      return listOf(
        SexVideoLink(
          url = fromPage,
          qualityLabel = "Auto",
          height = null,
          isDirectMp4 = true,
        ),
      )
    }
    return emptyList()
  }

  // ------------------------------------------------------------------
  // Eporner animation mode (1.0.84): tag feed + xhr playback.
  // Separate identity from real-film Eporner: items are registered
  // as animation by AnimationApiClient and never enter the
  // sex-video registry or home rows.
  // ------------------------------------------------------------------

  internal fun epornerTagUrl(slug: String, page: Int): String =
    if (page <= 1) "https://www.eporner.com/tag/$slug/"
    else "https://www.eporner.com/tag/$slug/$page/"

  /** "<query>-animation" slug; blank when the query has no slug tokens. */
  internal fun epornerAnimationSlug(query: String): String {
    val tokens =
      query.lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.isNotBlank() }
        .distinct()
        .toMutableList()
    if (tokens.isEmpty()) return ""
    if ("animation" !in tokens) tokens.add("animation")
    return tokens.joinToString("-")
  }

  /**
   * Tag-page cards (`div.mb`, live 2026-12-07): video link
   * /video-<vid>/<slug>/, poster on static-eu-cdn.eporner.com,
   * title p.mbtit, duration span.mbtim, views span.mbvie. Cards
   * carry NO tags and NO publish date — both stay empty/null,
   * never faked; detail tags come from [fetchAnimationTags].
   */
  internal fun parseEpornerAnimationCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html, "https://www.eporner.com")
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (card in doc.select("div.mb")) {
      val link = card.selectFirst("a[href*=/video-]") ?: continue
      val href = link.attr("href").trim()
      val vid =
        Regex("/video-([^/]+)/").find(href)
          ?.groupValues?.getOrNull(1) ?: continue
      val pageUrl =
        if (href.startsWith("http")) href.substringBefore("#")
        else "https://www.eporner.com" + href.substringBefore("#")
      val title =
        card.selectFirst("p.mbtit a")?.text()?.trim()
          ?.takeIf { it.isNotBlank() }
          ?: card.selectFirst("img")?.attr("alt")?.trim()
            ?.takeIf { it.isNotBlank() }
          ?: continue
      // fix218: lazy cards carry the poster in data-src
      // (~59% black). First VALID attr wins.
      val img = card.selectFirst("img")
      val thumb =
        firstValidThumb(img?.attr("data-src"), img?.attr("src"))
      val duration =
        parseDuration(card.selectFirst("span.mbtim")?.text().orEmpty())
      val viewsText = card.selectFirst("span.mbvie")?.text().orEmpty()
      val views =
        parseCompactCount(viewsText).takeIf { it > 0 }
          ?: viewsText.replace(",", "").trim().toLongOrNull()
          ?: 0L
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.EPORNER,
          rawId = vid,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = thumb,
          durationSeconds = duration,
          views = views,
          ratingPercent = null,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  internal suspend fun epornerAnimationVideoLinks(
    item: SexVideoItem,
  ): List<SexVideoLink> {
    val html = fetchTextWithReferer(item.pageUrl, "https://www.eporner.com/")
    // Raw detail tags/categories first: a blacklisted item never
    // reaches the player exchange. AnimationApiClient already
    // checked via fetchDetails; this page was fetched anyway.
    val doc = Jsoup.parse(html, item.pageUrl)
    val rawTags = ArrayList<String>()
    for (element in doc.select("li.vit-tag a[href], li.vit-category a[href]")) {
      val href = element.attr("href")
      val slug =
        href.substringAfter("/tag/", "")
          .ifBlank { href.substringAfter("/cat/", "") }
          .substringBefore("/")
          .substringBefore("?")
          .trim()
      if (slug.isNotBlank()) rawTags.add(slug.replace('-', ' '))
      val text = element.text().trim()
      if (text.isNotBlank()) rawTags.add(text)
    }
    if (AnimationBlacklist.isBlockedTags(rawTags)) return emptyList()
    val vid =
      Regex("EP\\.video\\.player\\.vid\\s*=\\s*'([^']+)'")
        .find(html)?.groupValues?.getOrNull(1)?.trim()
        ?.takeIf { it.isNotBlank() }
        ?: Regex("/video-([^/]+)/").find(item.pageUrl)
          ?.groupValues?.getOrNull(1)
        ?: item.rawId.takeIf { it.isNotBlank() }
        ?: return emptyList()
    val hash =
      Regex("EP\\.video\\.player\\.hash\\s*=\\s*'([0-9a-fA-F]{32})'")
        .find(html)?.groupValues?.getOrNull(1)
        ?: return emptyList()
    // Player JS: four 8-char hex chunks, each parseInt(16).toString(36).
    val hash36 =
      hash.chunked(8).joinToString("") { chunk ->
        chunk.toLong(16).toString(36)
      }
    val xhrUrl =
      "https://www.eporner.com/xhr/video/" + vid +
        "?hash=" + hash36 +
        "&domain=www.eporner.com&pixelRatio=1&playerWidth=1280" +
        "&playerHeight=720&fallback=false&embed=false" +
        "&supportedFormats=hls,mp4&_=" + System.currentTimeMillis()
    val body = fetchTextWithReferer(xhrUrl, item.pageUrl)
    val root = JSONObject(body)
    if (!root.optBoolean("available", false)) return emptyList()
    val sources = root.optJSONObject("sources") ?: return emptyList()
    val out = ArrayList<SexVideoLink>()
    val mp4 = sources.optJSONObject("mp4")
    if (mp4 != null) {
      val keys = mp4.keys()
      while (keys.hasNext()) {
        val key = keys.next()
        val height =
          Regex("([0-9]{3,4})").find(key)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
        if (height > MAX_ADULT_HEIGHT) continue
        val url = epornerSourceUrl(mp4.opt(key)) ?: continue
        if (out.none { it.url == url }) {
          out.add(
            SexVideoLink(
              url = url,
              qualityLabel = normalizeQualityLabel("${height}p"),
              height = height,
              isDirectMp4 = true,
            ),
          )
        }
      }
    }
    out.sortByDescending { it.height ?: 0 }
    val hlsUrl = epornerSourceUrl(sources.optJSONObject("hls")?.opt("auto"))
    if (!hlsUrl.isNullOrBlank() && out.none { it.url == hlsUrl }) {
      out.add(
        SexVideoLink(
          url = hlsUrl,
          qualityLabel = "Auto",
          height = null,
          isDirectMp4 = false,
        ),
      )
    }
    return out
  }

  /** xhr source value: plain URL string, or an object carrying one. */
  private fun epornerSourceUrl(value: Any?): String? {
    val raw =
      when (value) {
        is String -> value
        is JSONObject ->
          value.optString("src")
            .ifBlank { value.optString("url") }
            .ifBlank { value.optString("file") }
        else -> ""
      }.trim()
    return raw.takeIf { it.startsWith("http") }
  }

  // ------------------------------------------------------------------
  // HQPorner (HTML scraping — 1.0.39)
  // ------------------------------------------------------------------

  private suspend fun hqpornerSearch(
    keyword: String,
    genres: List<SexVideoGenre>,
    page: Int = 1,
  ): List<SexVideoItem> {
    val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
    // 1.0.39: 1-based `p` — verified live 2026-12-04 (p=1 vs p=2:
    // 46 vs 46 cards, zero overlap).
    val url = "https://hqporner.com/?q=" + encode(q) + "&p=${page.coerceAtLeast(1)}"
    return parseHQPornerCards(fetchText(url))
  }

  private suspend fun hqpornerTop(page: Int = 1): List<SexVideoItem> {
    // 1.0.39: /top + /top/<n> — verified live 2026-12-04 (page 1
    // vs /2: 46 vs 46 cards, zero overlap).
    val url =
      if (page <= 1) "https://hqporner.com/top"
      else "https://hqporner.com/top/${page.coerceAtLeast(1)}"
    return parseHQPornerCards(fetchText(url))
  }

  private suspend fun hqpornerNewest(page: Int = 1): List<SexVideoItem> {
    // 1.0.39: the homepage IS the newest listing. 1.0.47: page 2+
    // is `/?p=<n>` — the old `/<n>` form now returns HTTP 404 (the
    // 1.0.39 probe read the 404 body with curl and counted cards,
    // but the app's fetchText throws on a non-2xx status, so
    // endless newest paging died on page 2). Verified live
    // 2026-12-04: /?p=2 -> 200, 50 cards, zero overlap with page 1.
    val url =
      if (page <= 1) "https://hqporner.com/"
      else "https://hqporner.com/?p=${page.coerceAtLeast(1)}"
    return parseHQPornerCards(fetchText(url))
  }

  /**
   * `section.box.feature` cards (markup changed — the old
   * `div.img-container` selector matches ZERO cards on the live
   * page, verified 2026-12-04): the card's `a[href^=/hdporn/]`
   * wraps the thumb `img` (`_main.jpg`, protocol-relative, alt =
   * title); the title also sits in `h3.meta-data-title a` and the
   * duration in `span.fa-clock-o` ("34m 25s"). Cards carry NO views
   * and NO publish date — views 0 / publishedAt null, never faked.
   * NOTE: each section holds TWO /hdporn/ links (image + title) —
   * dedup by pageUrl. The clock span is selected by `fa-clock-o`,
   * NOT by `meta-data`: the hover-circle spans share `meta-data`
   * and come first (empty text).
   * 1.0.47: /top + homepage + search all share this markup
   * (50 cards each, verified live 2026-12-04 with the app's own
   * desktop Chrome UA — no mobile redirect).
   */
  private fun parseHQPornerCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (section in doc.select("section.box.feature")) {
      val link = section.selectFirst("a[href^=\"/hdporn/\"]") ?: continue
      val href = link.attr("href").trim()
      if (href.isBlank()) continue
      val pageUrl = "https://hqporner.com$href"
      val img = section.selectFirst("img[data-src], img[src]")
      val slug = href.substringAfter("/hdporn/").substringBefore(".html").trim()
      val title =
        img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
          ?: section.selectFirst("h3.meta-data-title a")?.text()?.trim()?.takeIf { it.isNotBlank() }
          ?: slug.substringAfter("-", "").replace('_', ' ').replace('-', ' ').trim()
      if (title.isBlank()) continue
      val rawId = Regex("/hdporn/(\\d+)-").find(pageUrl)?.groupValues?.getOrNull(1).orEmpty()
      if (rawId.isBlank()) continue
      // fix218: defensive data-src-first, first valid wins.
      val thumb =
        firstValidThumb(
          img?.attr("data-src")?.let { makeAbsoluteUrl(it) },
          img?.attr("src")?.let { makeAbsoluteUrl(it) },
        )
      val durationText = section.selectFirst("span.fa-clock-o")?.text()?.trim().orEmpty()
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.HQPORNER,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = validThumbUrl(thumb),
          durationSeconds = parseHQPornerDuration(durationText),
          views = 0L,
          ratingPercent = null,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  /** "37m 37s" -> 2257; "1h 5m 3s" -> 3903; "45s" -> 45. */
  private fun parseHQPornerDuration(raw: String): Int? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    if (text.contains(':')) return parseDuration(text)
    var total = 0
    var found = false
    for (match in Regex("(\\d+)\\s*([hms])").findAll(text)) {
      val value = match.groupValues[1].toIntOrNull() ?: continue
      total +=
        when (match.groupValues[2]) {
          "h" -> value * 3600
          "m" -> value * 60
          else -> value
        }
      found = true
    }
    return total.takeIf { found && it > 0 }
  }

  /**
   * Direct MP4s for one HQPorner video, via the mydaddy embed:
   * video page -> `altplayer.php?i=//mydaddy.cc/video/<hash>/`
   * -> mydaddy page -> bigcdn.cc `<source src=".../<q>.mp4">`.
   * The mydaddy fetch REQUIRES the video-page Referer (verified:
   * without it the page carries no MP4s). `&alt` is the fallback
   * when the first embed page yields nothing. 720p cap applies.
   */
  private suspend fun hqpornerVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = runCatching { fetchText(pageUrl) }.getOrNull() ?: return emptyList()
    val cdnPath =
      Regex("url: '/blocks/altplayer\\.php\\?i=//([^']+)'").find(html)?.groupValues?.getOrNull(1)
        ?: Regex("/blocks/(?:alt|native)player\\.php\\?i=//([^'\"]+)").find(html)?.groupValues?.getOrNull(1)
        ?: return emptyList()
    val embedUrl = "https://$cdnPath"
    val first = runCatching { fetchTextWithReferer(embedUrl, pageUrl) }.getOrNull().orEmpty()
    val links = extractHQPornerMp4s(first)
    if (links.isNotEmpty()) return links
    val alt = runCatching { fetchTextWithReferer("$embedUrl&alt", pageUrl) }.getOrNull().orEmpty()
    return extractHQPornerMp4s(alt)
  }

  private fun extractHQPornerMp4s(html: String): List<SexVideoLink> {
    val out = ArrayList<SexVideoLink>()
    val mp4Regex = Regex("//[a-z0-9]+\\.bigcdn\\.cc/pubs/[a-z0-9.]+/(\\d+)\\.mp4")
    for (match in mp4Regex.findAll(html)) {
      val height = match.groupValues[1].toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      val url = "https:" + match.value
      if (out.none { it.url == url }) {
        out.add(
          SexVideoLink(
            url = url,
            qualityLabel = normalizeQualityLabel("${height}p"),
            height = height,
            isDirectMp4 = true,
          ),
        )
      }
    }
    return out.sortedByDescending { it.height ?: 0 }
  }

  // ------------------------------------------------------------------
  // FreePornVideos (HTML scraping — KVS tube, 1.0.40)
  // ------------------------------------------------------------------

  /**
   * Dedicated client for FreePornVideos link resolution: the shared
   * client carries no CookieJar, and FPV's `get_file` MP4s 410
   * without the video page's cookies (they 302 to a signed CDN URL
   * with them — verified live 2026-12-04: no-cookie 410, in-session
   * + Range 206 video/mp4). This client shares the pool/dispatcher
   * with the shared client and keeps an in-memory per-host jar, so
   * the page fetch and the `get_file` follow-up run in one session.
   * Only FPV uses it; nothing else in the app sends cookies.
   */
  private val fpvSessionClient: OkHttpClient by lazy {
    okHttpClient.newBuilder()
      .cookieJar(InMemoryCookieJar())
      .build()
  }

  /** Minimal in-memory CookieJar: per-host cookies, expired ones dropped. */
  private class InMemoryCookieJar : CookieJar {
    private val store = LinkedHashMap<String, MutableList<Cookie>>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
      val now = System.currentTimeMillis()
      val kept = cookies.filter { it.expiresAt > now }
      if (kept.isEmpty()) return
      val list = store.getOrPut(url.host) { mutableListOf() }
      for (cookie in kept) {
        list.removeAll { it.name == cookie.name }
        list.add(cookie)
      }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
      val now = System.currentTimeMillis()
      val list = store[url.host] ?: return emptyList()
      list.removeAll { it.expiresAt <= now }
      return list.toList()
    }
  }

  /** Own session client (same pattern as FPV): the video page sets the session cookies the `get_file` MP4s require. */
  internal val pornTrexSessionClient: OkHttpClient by lazy {
    okHttpClient.newBuilder()
      .cookieJar(InMemoryCookieJar())
      .build()
  }

  private suspend fun freePornVideosSearch(
    keyword: String,
    genres: List<SexVideoGenre>,
    page: Int = 1,
  ): List<SexVideoItem> {
    // Blank query + exactly one genre that maps onto an FPV
    // category: the category page is the precise server-side
    // filter (68 of the 218 genres map — see
    // SexVideoGenres.FREE_PORN_VIDEOS_CATEGORY_BY_KEY). With
    // several genres the keyword search carries all of them
    // (1.0.81 — the category page alone dropped the rest).
    val categorySlug =
      if (keyword.isBlank() && genres.size == 1) {
        SexVideoGenres.FREE_PORN_VIDEOS_CATEGORY_BY_KEY[genres.first().key]
      } else {
        null
      }
    if (categorySlug != null) {
      val url =
        if (page <= 1) "https://www.freepornvideos.xxx/categories/$categorySlug/"
        else "https://www.freepornvideos.xxx/categories/$categorySlug/${page.coerceAtLeast(1)}/"
      return parseFreePornVideosCards(fetchText(url))
    }
    val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
    // Blank query + no genre: browse mode — most-popular (the merged
    // blank-query list is views-sorted, so newest would be noise).
    if (q.isBlank()) return freePornVideosMostPopular(page)
    // 1.0.40: `/search/<q>/<1-based>/` — verified live 2026-12-04
    // (page 1 vs 2: 24 vs 24 videos, zero overlap). URLEncoder
    // spaces become `+` (verified 200); `%20` in the path 403s,
    // so the query must never be %-encoded with spaces.
    val url =
      if (page <= 1) "https://www.freepornvideos.xxx/search/" + encode(q) + "/"
      else "https://www.freepornvideos.xxx/search/" + encode(q) + "/${page.coerceAtLeast(1)}/"
    return parseFreePornVideosCards(fetchText(url))
  }

  private suspend fun freePornVideosMostPopular(page: Int = 1): List<SexVideoItem> {
    // 1.0.40: `/most-popular/<1-based>/` — verified live 2026-12-04
    // (page 1 vs 2: 24 vs 24 videos, zero overlap).
    val url =
      if (page <= 1) "https://www.freepornvideos.xxx/most-popular/"
      else "https://www.freepornvideos.xxx/most-popular/${page.coerceAtLeast(1)}/"
    return parseFreePornVideosCards(fetchText(url))
  }

  private suspend fun freePornVideosLatest(page: Int = 1): List<SexVideoItem> {
    // 1.0.40: `/latest-updates/<1-based>/` — verified live 2026-12-04
    // (page 1 vs 2: 24 vs 24 videos, zero overlap; ~6,181 pages).
    val url =
      if (page <= 1) "https://www.freepornvideos.xxx/latest-updates/"
      else "https://www.freepornvideos.xxx/latest-updates/${page.coerceAtLeast(1)}/"
    return parseFreePornVideosCards(fetchText(url))
  }

  private suspend fun freePornVideosBrazzers(page: Int = 1): List<SexVideoItem> {
    // 1.0.42: `/networks/brazzers-com/<1-based>/` — verified live
    // 2026-12-04 (page 1 vs 2: 24 vs 24 videos, zero overlap;
    // 258 pages; same `div.item` cards as the other FPV listings,
    // so the shared parser reads them as-is; every card carries
    // the "Full Video" prefix — full-length studio videos only).
    val url =
      if (page <= 1) "https://www.freepornvideos.xxx/networks/brazzers-com/"
      else "https://www.freepornvideos.xxx/networks/brazzers-com/${page.coerceAtLeast(1)}/"
    return parseFreePornVideosCards(fetchText(url))
  }

  /**
   * `div.item` cards: `a.thumb_img[href^=/videos/]` (page URL +
   * title attr), `img[data-src]` thumb (fix218 lazy), `span.duration` ("16:09" or
   * "Full Video 47:29" — the "Full Video" prefix is the site's own
   * full-length marker and feeds [SexVideoItem.isFullVideo]),
   * `div.rating` ("100%"), `div.views` ("1.2K"). No tags on the
   * cards (scrape source — the keyword search IS the filter) and
   * no publish date.
   */
  internal fun parseFreePornVideosCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("div.item")) {
      val link = block.selectFirst("a.thumb_img[href]") ?: continue
      // Card hrefs are absolute in the HTML; resolve a relative one
      // explicitly instead of relying on absUrl (Jsoup.parse here
      // has no base URI).
      val rawHref = link.attr("href").trim()
      val pageUrl =
        when {
          rawHref.startsWith("http") -> rawHref
          rawHref.startsWith("/") -> "https://www.freepornvideos.xxx" + rawHref
          else -> ""
        }.substringBefore("#").trim()
      if (pageUrl.isBlank() || !pageUrl.contains("/videos/")) continue
      val title =
        link.attr("title").trim()
          .ifBlank { block.selectFirst("strong.title")?.text()?.trim().orEmpty() }
      if (title.isBlank()) continue
      val rawId =
        pageUrl.substringAfter("/videos/").substringBefore("/").trim()
      if (rawId.isBlank() || !rawId.all { it.isDigit() }) continue
      // fix218: 18/24 cards: data: placeholder src, real
      // poster in data-src (live 2026-12-12). Valid first.
      val img = link.selectFirst("img") ?: block.selectFirst("img")
      val thumb =
        firstValidThumb(img?.attr("data-src"), img?.attr("src"))
      val durationText =
        block.selectFirst("span.duration")?.text().orEmpty()
      val durationSeconds =
        Regex("(\\d+:\\d+(?::\\d+)?)").find(durationText)?.groupValues?.getOrNull(1)
          ?.let { parseDuration(it) }
      val ratingPercent =
        Regex("(\\d+)\\s*%").find(block.selectFirst("div.rating")?.text().orEmpty())
          ?.groupValues?.getOrNull(1)?.toIntOrNull()
      val viewsText = block.selectFirst("div.views")?.text()?.trim().orEmpty()
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.FREEPORNVIDEOS,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = validThumbUrl(thumb),
          durationSeconds = durationSeconds,
          views = parseCompactCount("$viewsText views"),
          ratingPercent = ratingPercent,
          publishedAtUnix = null,
          tags = emptyList(),
          isFullVideo = durationText.trim().startsWith("Full Video"),
          isTrailer = isTrailerTitle(title),
          // fix209 workB: premium badge inside the card only
          // (the FPV premium list itself was empty live
          // 2026-12-10; this guards a future premium card).
          isPremium =
            block.select("[class*=premium]").any {
              it.text().contains("premium", ignoreCase = true)
            },
        )
      }
    }
    return byUrl.values.toList()
  }

  /**
   * Direct playable links for one FreePornVideos video. The page
   * carries per-quality `get_file` MP4s (480m/720m, 2160m on 4K
   * videos — dropped by the 720p cap), but they are session-bound:
   * the `get_file` URL 410s without the page's cookies and 302s to
   * a signed CDN URL with them. Each quality is therefore resolved
   * in-session ([fpvSessionClient] carries the page's cookies) and
   * the FINAL CDN URL is returned — the player and the downloader
   * never see the `get_file` URL. The CDN link is IP-bound with a
   * ~2 h expiry, so it is resolved fresh per play, never cached.
   * Empty when the page carries no resolvable MP4 at all.
   */
  private suspend fun freePornVideosVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = fetchFpvText(pageUrl)
    val out = ArrayList<SexVideoLink>()
    // One token per quality (480m and 720m differ) — collect every
    // quality, then resolve each in-session to its CDN URL.
    val found = LinkedHashMap<Int, String>()
    // fix198: FPV changed get_file shape (live 2026-12-10):
    // 42-hex token (was 40) and a bucket segment before the id
    // (get_file/8512/<42hex>/<bucket>/<id>/<id>_720m.mp4/). The
    // old regex matched ZERO links, so every FPV video failed
    // to open. Accept both shapes: 32+ hex, 1+ numeric segments.
    val linkRegex = Regex("get_file/\\d+/[0-9a-f]{32,}/(?:\\d+/)+\\d+_(\\d+)m\\.mp4/")
    for (match in linkRegex.findAll(html)) {
      val height = match.groupValues[1].toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      found.getOrPut(height) { "https://www.freepornvideos.xxx/" + match.value }
    }
    for ((height, getFileUrl) in found.entries.sortedByDescending { it.key }) {
      val cdnUrl = resolveFpvMp4(getFileUrl, pageUrl) ?: continue
      if (out.none { it.url == cdnUrl }) {
        out.add(
          SexVideoLink(
            url = cdnUrl,
            qualityLabel = normalizeQualityLabel("${height}p"),
            height = height,
            isDirectMp4 = true,
          ),
        )
      }
    }
    return out
  }

  /**
   * Follows one `get_file` URL in-session to its signed CDN URL.
   * Returns null when the resolve fails (410 without cookies,
   * Cloudflare challenge, timeout) — the caller tries the next
   * quality or reports the source unavailable. The Range header
   * keeps the probe to 1 KB: only the final URL matters, never
   * the bytes.
   */
  private suspend fun resolveFpvMp4(getFileUrl: String, referer: String): String? {
    return try {
      val request =
        Request.Builder()
          .url(getFileUrl)
          .header("Accept", "video/mp4,*/*;q=0.8")
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", referer)
          .header("Range", "bytes=0-1023")
          .build()
      fpvSessionClient.executeCancellable(request).use { response ->
        if (!response.isSuccessful) return null
        val finalUrl = response.request.url.toString()
        finalUrl.takeIf { it.contains(".mp4") }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  internal suspend fun fetchFpvText(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return fpvSessionClient.fetchTextCancellable(request)
  }

  // XVideos/XNXX, xHamster, PornTrex, YouJizz, Tube8, Thumbzilla
  // and TNAFlix live in SexVideoApiClientSources.kt as internal
  // extension functions on this class (split out in fix184b so
  // each file stays under the push size cap); behavior unchanged.

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------

  internal suspend fun fetchText(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  /**
   * fix207: [fetchText] that keeps a truncated body. Profile
   * pages prove themselves from the head of the page
   * (canonical, h1, video links), so a connection dying at
   * 600 KB of 730 KB must not discard the proof.
   */
  internal suspend fun fetchTextTolerant(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return okHttpClient.fetchTextPartialCancellable(request)
  }

  /**
   * Same as [fetchText] plus a Referer. HQPorner's mydaddy embed
   * page carries no MP4s without the video-page Referer (verified
   * live 2026-12-04) — the plain fetch is not enough there.
   */
  internal suspend fun fetchTextWithReferer(url: String, referer: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .header("Referer", referer)
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  /** "//host/path" -> "https://host/path"; "/path" -> hqporner + path. */
  private fun makeAbsoluteUrl(raw: String): String {
    val trimmed = raw.trim()
    return when {
      trimmed.startsWith("//") -> "https:$trimmed"
      trimmed.startsWith("/") -> "https://hqporner.com$trimmed"
      else -> trimmed
    }
  }

  /**
   * 1.0.47: a thumb URL is usable only if it is a well-formed image
   * URL — the vc-47 log proved two sources ship dead thumbs that
   * Coil then retried 3x into black posters, and the fix is to
   * reject them at parse time (neutral placeholder, no request):
   * - RedTube `default_thumb`/`thumbs[]` with an EMPTY path segment
   *   (`.../videos//original/...`) — the API's template for videos
   *   whose thumbs were never generated (frame 0 returns 200 +
   *   14-byte text/html, frames 1+ 410; verified live 2026-12-04).
   * - Pornhub `/plain/` transformation URLs WITHOUT a signature
   *   (unsigned ones 403, verified live). fix211: signed ones
   *   (`hash=` / `hdnea=` in the query, what the API and the
   *   channel/model listing cards ship today) serve 200
   *   image/jpeg — live-probed 2026-12-11 on the ntr-anime model
   *   page and the webmasters API — so they are kept; Coil sends
   *   a pornhub Referer for phncdn hosts, which pix-cdn77
   *   requires.
   * Protocol-relative (`//host/path`) URLs are normalized to
   * `https:` so Coil can fetch them. A bare video file (`.mov` /
   * `.mp4`) is never an image. Applied to the FINAL thumbUrl of
   * every source, so no malformed thumb ever reaches Coil.
   * 1.0.48: internal (was private) — [SexVideoResolver.borrowPoster]
   * validates borrowed thumbs with the same rule.
   */
  internal fun validThumbUrl(raw: String?): String? {
    val url = raw?.trim().takeIf { !it.isNullOrBlank() } ?: return null
    val absolute =
      when {
        url.startsWith("https://") || url.startsWith("http://") -> url
        url.startsWith("//") -> "https:$url"
        else -> return null
      }
    // Path only — a `//` or `/plain/` inside a query string must not
    // reject an otherwise good URL.
    val path = absolute.substringBefore('?').substringBefore('#')
    if ("//" in path.substringAfter("://")) return null
    if ("/plain/" in path) {
      val query = absolute.substringAfter('?', "")
      if ("hash=" !in query && "hdnea=" !in query) return null
    }
    val lower = path.lowercase()
    if (lower.endsWith(".mov") || lower.endsWith(".mp4")) return null
    // fix218: raw THUMBNUM template (404; parser rewrites
    // it to frame 1 first) and lightbox-blank never poster.
    if ("THUMBNUM" in path || "lightbox-blank" in lower) return null
    return absolute
  }

  /**
   * fix218: first VALID thumb among [candidates] — not
   * first non-blank (lazy placeholders: data: URIs,
   * lightbox-blank, unsigned /plain/). data-src first.
   */
  internal fun firstValidThumb(vararg candidates: String?): String? {
    for (candidate in candidates) {
      validThumbUrl(candidate)?.let { return it }
    }
    return null
  }

  internal fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

  /**
   * "10:55" -> 655; "1:02:03" -> 3723; "17 min" / "8min" -> minutes
   * (XVideos/XNXX live markup, 2026-12-04); anything else -> null.
   */
  internal fun parseDuration(raw: String): Int? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    Regex("^(\\d+)\\s*min$").find(text)?.let { match ->
      return match.groupValues[1].toIntOrNull()?.times(60)?.takeIf { it > 0 }
    }
    val parts = text.split(':').mapNotNull { it.toIntOrNull() }
    if (parts.isEmpty()) return null
    var total = 0
    for (part in parts) total = total * 60 + part
    return total.takeIf { it > 0 }
  }

  /** "2026-12-03 19:29:27" -> unix seconds; anything else -> null. */
  private fun parseDateTime(raw: String): Long? {
    if (raw.isBlank()) return null
    return try {
      val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
      format.parse(raw.trim())?.time?.div(1000L)
    } catch (_: Exception) {
      null
    }
  }

  /**
   * "1.2M views" -> 1_200_000; "45K" -> 45_000; plain digits as-is.
   * 1.0.47: "149.6k - Views" (XVideos: capital V, and a " - "
   * separator between the count and the word) needs a
   * case-insensitive match with an optional dash; bare "174.8k"
   * (XNXX, eye icon, no word at all) falls back to the first
   * K/M-suffixed number (verified live 2026-12-04).
   */
  internal fun parseCompactCount(raw: String): Long {
    val match =
      Regex("([\\d.,]+)\\s*([KMBkmb]?)\\s*(?:-\\s*)?views?", RegexOption.IGNORE_CASE).find(raw)
        ?: Regex("([\\d.,]+)\\s*([KkMm])\\b").find(raw)
        ?: return 0L
    val number = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0L
    val multiplier =
      when (match.groupValues[2].uppercase()) {
        "K" -> 1_000L
        "M" -> 1_000_000L
        "B" -> 1_000_000_000L
        else -> 1L
      }
    return (number * multiplier).toLong()
  }

  /** Extracts the JSON array following `"key":` by bracket matching. */
  internal fun extractJsonArray(html: String, key: String): String? {
    val keyIndex = html.indexOf(key)
    if (keyIndex < 0) return null
    val start = html.indexOf('[', keyIndex)
    if (start < 0) return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until html.length) {
      val c = html[i]
      if (inString) {
        if (escaped) escaped = false
        else if (c == '\\') escaped = true
        else if (c == '"') inString = false
      } else {
        when (c) {
          '"' -> inString = true
          '[' -> depth++
          ']' -> {
            depth--
            if (depth == 0) return html.substring(start, i + 1)
          }
        }
      }
    }
    return null
  }

  /** Minimal JSON string unescape for the regex-scan fallback. */
  internal fun jsonUnescape(raw: String): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
      val c = raw[i]
      if (c == '\\' && i + 1 < raw.length) {
        when (raw[i + 1]) {
          '"' -> out.append('"')
          '\\' -> out.append('\\')
          '/' -> out.append('/')
          'n' -> out.append('\n')
          't' -> out.append('\t')
          'r' -> out.append('\r')
          'u' -> {
            if (i + 5 < raw.length) {
              raw.substring(i + 2, i + 6).toIntOrNull(16)?.let { out.append(it.toChar()) }
              i += 4
            }
          }
          else -> out.append(raw[i + 1])
        }
        i += 2
      } else {
        out.append(c)
        i++
      }
    }
    return out.toString()
  }

  internal fun mapFailure(e: Exception): NetworkFailure =
    when (e) {
      is UnknownHostException -> NetworkFailure.NoInternet(e)
      is SocketTimeoutException -> NetworkFailure.Timeout(e)
      is HttpStatusException ->
        when (e.code) {
          404 -> NetworkFailure.NotFound(e)
          429 -> NetworkFailure.RateLimited(null, e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is JSONException -> NetworkFailure.ParsingError(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }


  internal companion object {
    // App-wide adult cap (same as Hanime/HentaiMama): nothing above
    // 720p is ever offered.
    const val MAX_ADULT_HEIGHT = 720
    // 1.0.38: xHamster `imageURL` is only trusted for videos created
    // on/after 2019-01-01 (Unix 1546300800) — older uploads can have
    // a smaller `imageURL` than `thumbURL`.
    const val XHAMSTER_IMAGE_URL_MIN_CREATED_UNIX = 1_546_300_800L
    // 1.0.36: the old 150-result search cap is gone — search pages
    // endlessly while SexVideoPage.hasMore is true.
    const val FEED_SIZE = 30
    // 1.0.43: per-source cap for one fan-out call (search, feeds).
    // Without it, awaitAll waits for the SLOWEST source — up to the
    // shared client's 60 s call timeout — so one dying proxy hop
    // holds the whole search/feed hostage. A source that misses its
    // cap drops out as empty; the other sources still show.
    // 1.0.45: 12 s -> 20 s. On the phone the 12 s cap cut the
    // biggest FPV pages (latest 172 KB, Brazzers 230 KB) whenever
    // the image flood shared the same dispatcher — the two FPV-only
    // rows vanished while the other rows survived. Images now have
    // their own client, and 20 s is still a bounded wait on a slow
    // phone leg.
    const val SOURCE_TIMEOUT_MS = 20_000L
    // 1.0.88: straggler cut (see awaitSourceLists).
    const val SOFT_DEADLINE_MS = 9_000L
    const val MIN_ITEMS_SOFT_DEADLINE = 40
    const val DEADLINE_POLL_MS = 100L
    // Staged loading: first snapshot deadline when the
    // primary source is slower than the rest.
    const val FIRST_SNAPSHOT_MS = 2_500L
    // Title strengthening (see strengthenTitles): no
    // per-page cap — every weak title is fetched — but at
    // most this many details pages at once across all
    // pages, so the proxy is never flooded. The session
    // cache holds whole pages of results (negative too),
    // so a re-shown page costs no new requests.
    const val TITLE_FETCH_CONCURRENCY = 4
    const val TITLE_FETCH_TIMEOUT_MS = 6_000L
    const val TITLE_FLUSH_MS = 400L
    const val MAX_CACHED_TITLES = 2000
    const val DETAILS_FETCH_TIMEOUT_MS = 12_000L
  }
}
