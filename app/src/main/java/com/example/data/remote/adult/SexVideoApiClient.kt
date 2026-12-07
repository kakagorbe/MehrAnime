package com.example.data.remote.adult

import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.streaming.normalizeQualityLabel
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
)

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
)

class SexVideoApiClient(
  private val okHttpClient: OkHttpClient,
) {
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
  ): NetworkResult<SexVideoPage> {
    return try {
      val trimmedQuery = query.trim()
      val genreList = genres.mapNotNull { SexVideoGenres.GENRE_BY_KEY[it] }
      // 1.0.40: only the picked sources are queried, in the fixed
      // best-first order (empty = all thirteen).
      val activeSources =
        if (sources.isEmpty()) SexVideoSource.entries
        else SexVideoSource.entries.filter { it in sources }
      val rawPerSource =
        coroutineScope {
          activeSources.map { source ->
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
                DiagLogger.log(
                  "SEARCH",
                  "source=${source.name} result=FAIL err=${e::class.simpleName} " +
                    "ms=${System.currentTimeMillis() - searchStartMs}",
                )
                emptyList()
              }
            }
          }.awaitAll()
        }
      // 1.0.36: hasMore is judged on the RAW pages (see SexVideoPage).
      val hasMore = rawPerSource.any { it.isNotEmpty() }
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
      NetworkResult.Success(SexVideoPage(items = merged, hasMore = hasMore))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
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
  suspend fun fetchFeeds(): NetworkResult<SexVideoFeeds> {
    return try {
      // One parallel round: each source page is fetched exactly once
      // and shared by the trending + newest derivations below.
      val (phMostViewed, phNewest, redTube, eporner, hqTop, hqNew, fpvMostPopular, fpvLatest, fpvBrazzers, xVideosNew, xHamsterNewest, pornTrexLatest, youJizzPopular, tube8Newest, thumbzillaHome, tnaFlixFeatured) =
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
          FeedPages(phMv.await(), phNew.await(), rt.await(), ep.await(), hqT.await(), hqN.await(), fpvMp.await(), fpvLat.await(), fpvBrz.await(), xv.await(), xh.await(), pt.await(), yj.await(), t8.await(), tz.await(), tn.await())
        }
      val trending =
        roundRobinMerge(
          listOf(
            phMostViewed.sortedByDescending { it.views },
            redTube.sortedByDescending { it.views },
            eporner.sortedByDescending { it.views },
            // 1.0.39: HQPorner cards carry no views — the list keeps
            // page order (views 0) and round-robin still shows it.
            hqTop.sortedByDescending { it.views },
            fpvMostPopular.sortedByDescending { it.views },
            xHamsterNewest.sortedByDescending { it.views },
            // 1.0.58: the five new feeds join the trending merge
            // like xHamsterNewest (their own lists, views-sorted;
            // Tube8/Thumbzilla cards carry no views, so they keep
            // page order — views 0 — like HQPorner).
            pornTrexLatest.sortedByDescending { it.views },
            youJizzPopular.sortedByDescending { it.views },
            tube8Newest.sortedByDescending { it.views },
            thumbzillaHome.sortedByDescending { it.views },
            tnaFlixFeatured.sortedByDescending { it.views },
          ),
        ).take(FEED_SIZE)
      val newest =
        roundRobinMerge(
          listOf(phNewest, redTube, eporner, hqNew, fpvLatest, xVideosNew, xHamsterNewest, pornTrexLatest, youJizzPopular, tube8Newest, thumbzillaHome, tnaFlixFeatured).map { list ->
            list.sortedWith(
              compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
                .thenByDescending { it.views },
            )
          },
        ).take(FEED_SIZE)
      // 1.0.40: "full video 18+" row — FreePornVideos ONLY, latest
      // feed filtered to the site's own "Full Video"-marked cards.
      val fullVideo = fpvLatest.filter { it.isFullVideo }.take(FEED_SIZE)
      // 1.0.42: "Brazzers" studio row — FreePornVideos ONLY, its
      // /networks/brazzers-com/ feed (all full-length studio videos,
      // page order = the site's own Popular order).
      val brazzers = fpvBrazzers.take(FEED_SIZE)
      if (trending.isEmpty() && newest.isEmpty()) {
        NetworkResult.Error(NetworkFailure.SourceUnavailable())
      } else {
        NetworkResult.Success(SexVideoFeeds(trending = trending, newest = newest, fullVideo = fullVideo, brazzers = brazzers))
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
  suspend fun fetchFeedPage(trending: Boolean, page: Int): NetworkResult<SexVideoPage> {
    return try {
      val rawLists =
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
          jobs.awaitAll()
        }
      val hasMore = rawLists.any { it.isNotEmpty() }
      val merged =
        if (trending) {
          roundRobinMerge(rawLists.map { it.sortedByDescending { item -> item.views } })
        } else {
          roundRobinMerge(
            rawLists.map { list ->
              list.sortedWith(
                compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
                  .thenByDescending { it.views },
              )
            },
          )
        }
      NetworkResult.Success(SexVideoPage(items = merged, hasMore = hasMore))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * One "full video 18+" page for its «مشاهده همه» section page
   * (1.0.40): FreePornVideos ONLY, latest feed filtered to the
   * site's own "Full Video"-marked cards, newest-first. Pages
   * endlessly like the other sex-video sections: [SexVideoPage.hasMore]
   * is judged on the RAW latest page (a filtered-empty page never
   * ends the paging early — later pages can still hold full videos).
   */
  suspend fun fetchFullVideoFeedPage(page: Int): NetworkResult<SexVideoPage> {
    return try {
      val raw = freePornVideosLatest(page)
      val items =
        raw.filter { it.isFullVideo }
          .sortedWith(
            compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
              .thenByDescending { it.views },
          )
      NetworkResult.Success(SexVideoPage(items = items, hasMore = raw.isNotEmpty()))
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
  suspend fun fetchBrazzersFeedPage(page: Int): NetworkResult<SexVideoPage> {
    return try {
      val raw = freePornVideosBrazzers(page)
      val items =
        raw.sortedWith(
          compareByDescending<SexVideoItem> { it.publishedAtUnix ?: Long.MIN_VALUE }
            .thenByDescending { it.views },
        )
      NetworkResult.Success(SexVideoPage(items = items, hasMore = raw.isNotEmpty()))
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
   * the per-country fan-out). Scrape sources return no tags, so
   * the keyword search IS their filter and there is nothing to
   * re-check.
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
      val genresOk =
        genres.all { genre ->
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

  private suspend fun pornhubSearch(
    keyword: String,
    category: String?,
    page: Int = 1,
  ): List<SexVideoItem> {
    val url =
      buildString {
        append("https://www.pornhub.com/webmasters/search?search=")
        append(encode(keyword))
        if (!category.isNullOrBlank()) {
          append("&category=")
          append(encode(category))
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
          // 1.0.47: validated — Pornhub's pix-cdn77 /plain/ thumbs
          // all 403 (verified live; the API carries no other thumb
          // field, so these become the neutral placeholder).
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

  private suspend fun redTubeSearch(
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
  private fun redTubeTokenVkey(token: String): String? {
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
      val img = section.selectFirst("img[src]")
      val slug = href.substringAfter("/hdporn/").substringBefore(".html").trim()
      val title =
        img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
          ?: section.selectFirst("h3.meta-data-title a")?.text()?.trim()?.takeIf { it.isNotBlank() }
          ?: slug.substringAfter("-", "").replace('_', ' ').replace('-', ' ').trim()
      if (title.isBlank()) continue
      val rawId = Regex("/hdporn/(\\d+)-").find(pageUrl)?.groupValues?.getOrNull(1).orEmpty()
      if (rawId.isBlank()) continue
      val thumb = img?.attr("src")?.trim()?.takeIf { it.isNotBlank() }?.let { makeAbsoluteUrl(it) }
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
   * title attr), `img[src]` thumb, `span.duration` ("16:09" or
   * "Full Video 47:29" — the "Full Video" prefix is the site's own
   * full-length marker and feeds [SexVideoItem.isFullVideo]),
   * `div.rating` ("100%"), `div.views` ("1.2K"). No tags on the
   * cards (scrape source — the keyword search IS the filter) and
   * no publish date.
   */
  private fun parseFreePornVideosCards(html: String): List<SexVideoItem> {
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
      val thumb =
        block.selectFirst("img[src]")?.attr("src")?.trim()?.takeIf { it.isNotBlank() }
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
    val linkRegex = Regex("get_file/8512/[0-9a-f]{40}/\\d+/\\d+_(\\d+)m\\.mp4/")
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

  private suspend fun fetchFpvText(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return fpvSessionClient.fetchTextCancellable(request)
  }

  // ------------------------------------------------------------------
  // XVideos / XNXX (HTML scraping — same card family)
  // ------------------------------------------------------------------

  private suspend fun xVideosSearch(
    keyword: String,
    genres: List<SexVideoGenre>,
    page: Int = 1,
  ): List<SexVideoItem> {
    val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
    // 1.0.36: 0-based `p` — verified live 2026-12-04 (p=0 vs p=1:
    // 28 vs 28 cards, 1 shared sticky card, deduped by pageUrl).
    val url = "https://www.xvideos.com/?k=" + encode(q) + "&p=${(page - 1).coerceAtLeast(0)}"
    return parseXVideosCards(fetchText(url), SexVideoSource.XVIDEOS)
  }

  private suspend fun xVideosNew(page: Int = 1): List<SexVideoItem> {
    // 1.0.36: /new/<1-based>/ — verified live 2026-12-04 (/new/1/
    // vs /new/2/: 28 vs 28 cards, 1 shared sticky card).
    return parseXVideosCards(fetchText("https://www.xvideos.com/new/${page.coerceAtLeast(1)}/"), SexVideoSource.XVIDEOS)
  }

  private suspend fun xNxxSearch(
    keyword: String,
    genres: List<SexVideoGenre>,
    page: Int = 1,
  ): List<SexVideoItem> {
    val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
    // 1.0.36: 0-based page segment — verified live 2026-12-04
    // (/0/ vs /1/: 36 vs 36 cards, zero overlap).
    val url = "https://www.xnxx.com/search/" + encode(q) + "/${(page - 1).coerceAtLeast(0)}/"
    return parseXVideosCards(fetchText(url), SexVideoSource.XNXX)
  }

  /**
   * `div.thumb-block` cards: `a[href^=/video.]` (XVideos) or
   * `a[href^=/video-]` (XNXX), title from `p.title a` (or the link's
   * title attr), thumb from `img[data-src]`, duration from `.duration`,
   * views from the metadata line when present.
   * 1.0.47: `link.absUrl("href")` is always "" — Jsoup.parse here
   * has NO base URI — so every card was dropped (feed n=0, verified
   * live 2026-12-04: /new/1/ returns 200 with 27 thumb-blocks and
   * relative `/video.<hash>/...` hrefs). Relative hrefs are now
   * resolved explicitly, same pattern as the FPV parser. XNXX cards
   * have no `p.title` — their title link is `div.thumb-under p a`
   * (title attr) — that fallback is what makes XNXX parse at all
   * (absUrl fix alone still yields 0 XNXX cards). Durations now
   * read "17 min" / "8min" (not "17:32"), and views read "149.6k
   * - Views" (capital V, dash separator) or bare "174.8k" (XNXX,
   * eye icon, no word) — [parseDuration]/[parseCompactCount]
   * tolerate both (verified live 2026-12-04).
   */
  private fun parseXVideosCards(
    html: String,
    source: SexVideoSource,
  ): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val hrefPrefix = if (source == SexVideoSource.XVIDEOS) "/video." else "/video-"
    val baseUrl = if (source == SexVideoSource.XVIDEOS) "https://www.xvideos.com" else "https://www.xnxx.com"
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("div.thumb-block")) {
      val link = block.selectFirst("a[href^=\"$hrefPrefix\"]") ?: continue
      // 1.0.47: resolve the relative href explicitly — absUrl is
      // always "" here (no base URI); see the KDoc above.
      val rawHref = link.attr("href").trim()
      val pageUrl =
        when {
          rawHref.startsWith("http") -> rawHref
          rawHref.startsWith("/") -> baseUrl + rawHref
          else -> ""
        }.substringBefore("#").trim()
      if (pageUrl.isBlank()) continue
      val title =
        listOfNotNull(
          block.selectFirst("p.title a"),
          block.selectFirst("div.thumb-under p a"),
        ).firstNotNullOfOrNull { el ->
          el.attr("title").trim().ifBlank { el.text().trim() }.takeIf { it.isNotBlank() }
        } ?: link.attr("title").trim()
      if (title.isBlank()) continue
      val rawId =
        pageUrl.substringAfter(hrefPrefix).substringBefore("/").trim()
      if (rawId.isBlank()) continue
      val thumb =
        block.selectFirst("img[data-src]")?.attr("data-src")?.trim()
          ?.takeIf { it.isNotBlank() }
          ?: block.selectFirst("img[src]")?.attr("src")?.trim()?.takeIf { it.isNotBlank() }
      val metadataText = block.selectFirst(".metadata, p.metadata")?.text().orEmpty()
      val durationText =
        block.selectFirst(".duration")?.text()?.trim().orEmpty()
          .ifBlank {
            Regex("(\\d+)\\s*min").find(metadataText)?.groupValues?.getOrNull(0).orEmpty()
          }
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = source,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = thumb?.takeIf { !it.contains("lightbox-blank") }?.let { upgradeXVideosThumb(it) }?.let { validThumbUrl(it) },
          durationSeconds = parseDuration(durationText),
          views = parseCompactCount(metadataText),
          ratingPercent = null,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  /**
   * 1.0.38: XVideos/XNXX card thumbs are `_t.jpg` (600x337); the
   * same frame exists as `_p.jpg` (1280x720). Only rewrite URLs
   * that actually end in `_t.jpg`; anything else is left alone.
   * `_p` 404s for ~1 in 8 XVideos and ~1 in 2 XNXX thumbs, so the
   * Coil interceptor in CoilImageConfig retries a failed `_p.jpg`
   * with the `_t.jpg` URL — never ship `_p` without that fallback.
   */
  private fun upgradeXVideosThumb(url: String): String =
    if (url.endsWith("_t.jpg")) url.removeSuffix("_t.jpg") + "_p.jpg" else url

  private suspend fun xVideosVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = fetchText(pageUrl)
    val out = ArrayList<SexVideoLink>()
    val high = Regex("setVideoUrlHigh\\('([^']+\\.mp4[^']*)'\\)").find(html)?.groupValues?.getOrNull(1)
    val low = Regex("setVideoUrlLow\\('([^']+\\.mp4[^']*)'\\)").find(html)?.groupValues?.getOrNull(1)
    if (!high.isNullOrBlank()) {
      out.add(SexVideoLink(url = high, qualityLabel = normalizeQualityLabel("360p"), height = 360, isDirectMp4 = true))
    }
    if (!low.isNullOrBlank() && low != high) {
      out.add(SexVideoLink(url = low, qualityLabel = normalizeQualityLabel("240p"), height = 240, isDirectMp4 = true))
    }
    return out
  }

  // ------------------------------------------------------------------
  // xHamster (HTML + embedded video JSON)
  // ------------------------------------------------------------------

  private suspend fun xHamsterSearch(
    keyword: String,
    genres: List<SexVideoGenre>,
    page: Int = 1,
  ): List<SexVideoItem> {
    val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
    // 1.0.36: `?page=` (1-based) — verified live 2026-12-04
    // (pageLinkTemplate `?page={#}`; page 1 vs 2: 46 vs 46 videos,
    // zero overlap).
    val url = "https://xhamster.com/search/" + encode(q) + "?page=${page.coerceAtLeast(1)}"
    return parseXHamsterObjects(fetchText(url))
  }

  private suspend fun xHamsterNewest(page: Int = 1): List<SexVideoItem> {
    // 1.0.36: /newest/<1-based>/ — verified live 2026-12-04
    // (pageLinkTemplate `/newest/{#}`; page 1 vs /2: 46 vs 46
    // videos, zero overlap; `?page=` is IGNORED here, so the
    // segment form is the only one that pages).
    val url =
      if (page <= 1) "https://xhamster.com/newest"
      else "https://xhamster.com/newest/${page.coerceAtLeast(1)}"
    return parseXHamsterObjects(fetchText(url))
  }

  /**
   * The pages embed video objects (`videoThumbProps` array on search;
   * the same object shape on /newest). Preferred path: extract the
   * array and parse it as JSON (escaping handled natively). Fallback:
   * scan for the objects with a field-order regex.
   */
  private fun parseXHamsterObjects(html: String): List<SexVideoItem> {
    val arrayJson = extractJsonArray(html, "\"videoThumbProps\"")
    if (arrayJson != null) {
      try {
        val arr = JSONArray(arrayJson)
        val out = ArrayList<SexVideoItem>(arr.length())
        for (i in 0 until arr.length()) {
          xHamsterItem(arr.optJSONObject(i))?.let { out.add(it) }
        }
        if (out.isNotEmpty()) return out
      } catch (_: Exception) {
        // Fall through to the regex scan below.
      }
    }
    val out = LinkedHashMap<String, SexVideoItem>()
    val objRegex =
      Regex(
        "\"id\":(\\d+),\"duration\":(\\d+),\"created\":(\\d+),\"title\":\"((?:[^\"\\\\]|\\\\.)*)\",\"thumbId\":\\d+,\"videoType\":\"video\",\"pageURL\":\"(https://xhamster\\.com/videos/[^\"]+)\",\"thumbURL\":\"([^\"]+)\"(?:,\"imageURL\":\"([^\"]+)\")?",
      )
    for (match in objRegex.findAll(html)) {
      val pageUrl = match.groupValues[5]
      out.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.XHAMSTER,
          rawId = match.groupValues[1],
          title = jsonUnescape(match.groupValues[4]),
          pageUrl = pageUrl,
          thumbUrl =
            xHamsterThumbUrl(
              thumbUrl = match.groupValues[6].takeIf { it.isNotBlank() },
              imageUrl = match.groupValues[7].takeIf { it.isNotBlank() },
              createdUnix = match.groupValues[3].toLongOrNull(),
            ),
          durationSeconds = match.groupValues[2].toIntOrNull(),
          views = 0L,
          ratingPercent = null,
          publishedAtUnix = match.groupValues[3].toLongOrNull(),
          tags = emptyList(),
        )
      }
    }
    return out.values.toList()
  }

  private fun xHamsterItem(obj: JSONObject?): SexVideoItem? {
    if (obj == null) return null
    val pageUrl = obj.optString("pageURL").trim()
    val title = obj.optString("title").trim()
    val id = obj.optString("id").trim()
    if (pageUrl.isBlank() || title.isBlank() || id.isBlank()) return null
    val created = obj.optLong("created", 0L).takeIf { it > 0 }
    return SexVideoItem(
      source = SexVideoSource.XHAMSTER,
      rawId = id,
      title = title,
      pageUrl = pageUrl,
      thumbUrl =
        xHamsterThumbUrl(
          thumbUrl = obj.optString("thumbURL").takeIf { it.isNotBlank() },
          imageUrl = obj.optString("imageURL").takeIf { it.isNotBlank() },
          createdUnix = created,
        ),
      durationSeconds = obj.optInt("duration", 0).takeIf { it > 0 },
      views = obj.optLong("views", 0L),
      ratingPercent = null,
      publishedAtUnix = created,
      tags = emptyList(),
    )
  }

  /**
   * 1.0.38: `imageURL` is the site's own og:image at 1280x720, vs
   * `thumbURL` at 526x298 — but for old/low-res videos `imageURL`
   * can be SMALLER than `thumbURL` (2013-2015 uploads measured
   * smaller). Trust it only for recent videos (created >= 2019-01-01);
   * older or undated videos keep `thumbURL`.
   */
  private fun xHamsterThumbUrl(
    thumbUrl: String?,
    imageUrl: String?,
    createdUnix: Long?,
  ): String? {
    // 1.0.47: validated — one place covers both call sites.
    if (imageUrl != null && createdUnix != null &&
      createdUnix >= XHAMSTER_IMAGE_URL_MIN_CREATED_UNIX
    ) {
      return validThumbUrl(imageUrl)
    }
    return validThumbUrl(thumbUrl)
  }

  private suspend fun xHamsterVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = fetchText(pageUrl)
    val out = ArrayList<SexVideoLink>()
    val mp4Regex = Regex("https://video\\d*\\.xhcdn\\.com/[^\"'\\s]*?/(\\d+)p\\.h264\\.mp4")
    for (match in mp4Regex.findAll(html)) {
      val height = match.groupValues[1].toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      val url = match.value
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
    if (out.isNotEmpty()) return out.sortedByDescending { it.height ?: 0 }
    // HLS fallback: the manifest carries every rendition (144p-2160p);
    // ExoPlayer picks the rendition, so one "Auto" link is enough.
    val hls = Regex("https://video-nss\\.xhcdn\\.com/[^\"'\\s]*?\\.m3u8").find(html)?.value
    if (!hls.isNullOrBlank()) {
      return listOf(
        SexVideoLink(
          url = hls,
          qualityLabel = "Auto",
          height = null,
          isDirectMp4 = false,
        ),
      )
    }
    return emptyList()
  }

  // ------------------------------------------------------------------
  // PornTrex (HTML scraping — KVS tube, 1.0.58)
  // ------------------------------------------------------------------

  /** Own session client (same pattern as FPV): the video page sets the session cookies the `get_file` MP4s require. */
  private val pornTrexSessionClient: OkHttpClient by lazy {
    okHttpClient.newBuilder()
      .cookieJar(InMemoryCookieJar())
      .build()
  }

  private suspend fun pornTrexSearch(
    keyword: String,
    page: Int = 1,
  ): List<SexVideoItem> {
    // 1.0.58: page 1 is `?q=`; page 2+ is the PATH form
    // `/search/<term>/<page>/` (verified live 2026-12-04: 85 vs 85
    // cards, 0 overlap; multi-word terms work with `+` AND `%20`
    // in the path — URLEncoder's `+` is used).
    val url =
      if (page <= 1) {
        "https://www.porntrex.com/search/?q=" + encode(keyword)
      } else {
        "https://www.porntrex.com/search/" + encode(keyword) + "/${page.coerceAtLeast(1)}/"
      }
    return parsePornTrexCards(fetchText(url))
  }

  private suspend fun pornTrexFeed(page: Int = 1): List<SexVideoItem> {
    // 1.0.58: `/latest-updates/` (85/page, verified 2026-12-04;
    // p1 vs p2 share 2 sticky cards, deduped by pageUrl in the
    // merge). One listing serves both merges, like RedTube's
    // single feed: trending sorts it by views, newest keeps the
    // site's own newest-first order (cards carry no publish date).
    val url =
      if (page <= 1) {
        "https://www.porntrex.com/latest-updates/"
      } else {
        "https://www.porntrex.com/latest-updates/${page.coerceAtLeast(1)}/"
      }
    return parsePornTrexCards(fetchText(url))
  }

  /**
   * One `div.video-preview-screen.video-item` card holds everything:
   * `a.thumb > img.cover[data-src]` (thumb), `div.viewsthumb`
   * ("11 130 views" — the space is the thousands separator),
   * `div.durations` ("8:10"), `p.inf > a` (title attr) and the
   * rating % in the `ul.list-unstyled` ("100%"). The age ("5 years
   * ago") is relative text, never parsed into a date.
   */
  private fun parsePornTrexCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("div.video-preview-screen")) {
      val link = block.selectFirst("a[href^=\"https://www.porntrex.com/video/\"]") ?: continue
      val pageUrl = link.attr("href").trim().substringBefore("#").trim()
      if (pageUrl.isBlank()) continue
      val rawId =
        Regex("/video/(\\d+)/").find(pageUrl)?.groupValues?.getOrNull(1)
          ?.takeIf { it.isNotBlank() } ?: continue
      val title =
        link.attr("title").trim().ifBlank { link.text().trim() }
          .takeIf { it.isNotBlank() } ?: continue
      val thumb =
        block.selectFirst("img.cover[data-src]")?.attr("data-src")?.trim()
          ?.takeIf { it.isNotBlank() }
          ?: block.selectFirst("img.cover[src]")?.attr("src")?.trim()?.takeIf { it.isNotBlank() }
      val durationText = block.selectFirst("div.durations")?.text()?.trim().orEmpty()
      // Collapse digit-space-digit ("11 130" -> "11130") before the
      // compact-count parse, or the space reads as a separator and
      // "11 130 views" parses as 130.
      val viewsText =
        block.selectFirst("div.viewsthumb")?.text()?.trim().orEmpty()
          .replace(Regex("(\\d)\\s+(\\d)"), "$1$2")
      val rating =
        Regex("(\\d+)%").find(block.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.PORNTREX,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = thumb?.let { validThumbUrl(it) },
          durationSeconds = parseDuration(durationText),
          views = parseCompactCount(viewsText),
          ratingPercent = rating,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  /**
   * Per-quality `get_file` MP4s from the video page (`video_url`
   * + `video_alt_url`, with their `*_text` labels), each resolved
   * in-session to its signed CDN URL — the same pattern as
   * [freePornVideosVideoLinks]. Empty when the page carries no
   * resolvable MP4.
   */
  private suspend fun pornTrexVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = fetchPornTrexText(pageUrl)
    val out = ArrayList<SexVideoLink>()
    val found = LinkedHashMap<Int, String>()
    val pairs =
      listOf(
        Regex("video_url: '([^']+)'").find(html)?.groupValues?.getOrNull(1) to
          Regex("video_url_text: '([^']+)'").find(html)?.groupValues?.getOrNull(1),
        Regex("video_alt_url: '([^']+)'").find(html)?.groupValues?.getOrNull(1) to
          Regex("video_alt_url_text: '([^']+)'").find(html)?.groupValues?.getOrNull(1),
      )
    for ((getFileUrl, label) in pairs) {
      if (getFileUrl.isNullOrBlank() || label.isNullOrBlank()) continue
      val height = Regex("(\\d+)").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      found.getOrPut(height) { getFileUrl }
    }
    for ((height, getFileUrl) in found.entries.sortedByDescending { it.key }) {
      val cdnUrl = resolvePornTrexMp4(getFileUrl, pageUrl) ?: continue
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
   * Returns null when the resolve fails (410 without the session,
   * timeout) — the caller tries the next quality or reports the
   * source unavailable. The Range header keeps the probe to 1 KB:
   * only the final URL matters, never the bytes.
   *
   * 1.0.58 NOTE: from this VM the resolve 410s even WITH the
   * session cookies (the kt_ips cookie lists the IPs the session
   * has seen, and the VM's egress IPv6 rotates per connection, so
   * the next request comes from an IP the session does not know).
   * The phone keeps one IP per session (and adult traffic goes
   * through one route — proxy or VPN), so the phone test is the
   * real proof for PornTrex playback.
   */
  private suspend fun resolvePornTrexMp4(getFileUrl: String, referer: String): String? {
    return try {
      val request =
        Request.Builder()
          .url(getFileUrl)
          .header("Accept", "video/mp4,*/*;q=0.8")
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", referer)
          .header("Range", "bytes=0-1023")
          .build()
      pornTrexSessionClient.executeCancellable(request).use { response ->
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

  private suspend fun fetchPornTrexText(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return pornTrexSessionClient.fetchTextCancellable(request)
  }

  // ------------------------------------------------------------------
  // YouJizz (HTML scraping + dataEncodings JSON, 1.0.58)
  // ------------------------------------------------------------------

  private suspend fun youJizzSearch(
    keyword: String,
    page: Int = 1,
  ): List<SexVideoItem> {
    // 1.0.58: page 1 is `/search?q=` (302s to
    // `/search/<q>-1.html` — OkHttp follows); page 2+ is
    // `/search/<slug>-<N>.html`, the slug being the query words
    // joined with `-` (verified live 2026-12-04: 24 vs 24 cards,
    // 0 overlap).
    val url =
      if (page <= 1) {
        "https://www.youjizz.com/search?q=" + encode(keyword)
      } else {
        val slug = encode(keyword.trim().replace(Regex("\\s+"), "-"))
        "https://www.youjizz.com/search/$slug-${page.coerceAtLeast(1)}.html"
      }
    return parseYouJizzCards(fetchText(url))
  }

  private suspend fun youJizzFeed(page: Int = 1): List<SexVideoItem> {
    // 1.0.58: the homepage IS the most-popular listing; page 2+
    // is `/most-popular/<N>.html` (verified live 2026-12-04: 24
    // cards). One listing serves both merges, like RedTube's
    // single feed (cards carry no publish date).
    val url =
      if (page <= 1) {
        "https://www.youjizz.com/"
      } else {
        "https://www.youjizz.com/most-popular/${page.coerceAtLeast(1)}.html"
      }
    return parseYouJizzCards(fetchText(url))
  }

  /**
   * `div.video-thumb[data-videoId]` cards: `a.frame.video[href]`
   * (`/videos/<slug>-<id>.html`), `img[data-original]` (thumb),
   * `div.video-title a` (title — UPPERCASE as the site emits it,
   * kept as-is), `span.time` ("1:07:12"), `span.format-views`
   * (plain digits). The `data-clip` attribute is a PREVIEW clip,
   * never a stream — it is ignored here.
   */
  private fun parseYouJizzCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("div.video-thumb[data-videoId]")) {
      val link = block.selectFirst("a.frame.video[href]") ?: continue
      val rawHref = link.attr("href").trim()
      val pageUrl =
        when {
          rawHref.startsWith("http") -> rawHref
          rawHref.startsWith("/") -> "https://www.youjizz.com" + rawHref
          else -> ""
        }.substringBefore("#").trim()
      if (pageUrl.isBlank()) continue
      val rawId =
        Regex("-(\\d+)\\.html").find(pageUrl)?.groupValues?.getOrNull(1)
          ?.takeIf { it.isNotBlank() } ?: continue
      val title =
        block.selectFirst("div.video-title a")?.text()?.trim()
          ?.takeIf { it.isNotBlank() } ?: continue
      val thumb =
        block.selectFirst("img[data-original]")?.attr("data-original")?.trim()
          ?.takeIf { it.isNotBlank() }
          ?: block.selectFirst("img[src]")?.attr("src")?.trim()?.takeIf { it.isNotBlank() }
      val durationText = block.selectFirst("span.time")?.text()?.trim().orEmpty()
      val viewsText = block.selectFirst("span.format-views")?.text()?.trim().orEmpty()
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.YOUJIZZ,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = thumb?.let { validThumbUrl(it) },
          durationSeconds = parseDuration(durationText),
          views = viewsText.replace(",", "").toLongOrNull() ?: 0L,
          ratingPercent = null,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  /**
   * `dataEncodings` JSON on the video page: one entry per quality
   * for the direct MP4 (cdne-mobile.youjizz.com) AND one for the
   * HLS master (abre-videos.youjizz.com `...-h264.mp4/master.m3u8`),
   * plus an "Auto" urlset master (skipped — the per-quality
   * masters cover it). MP4s first (downloadable), HLS after
   * (playback-only), each tallest first.
   *
   * 1.0.58 NOTE: the research report called this source HLS-only,
   * but the in-round live probe Range-GETs the cdne-mobile MP4s
   * 206 (video/mp4) — so MP4s are offered. If they fail on the
   * phone, drop the MP4 entries and keep HLS only.
   */
  private suspend fun youJizzVideoLinks(pageUrl: String): List<SexVideoLink> {
    val html = fetchText(pageUrl)
    val jsonArray = extractJsonArray(html, "dataEncodings") ?: return emptyList()
    val entries = runCatching { JSONArray(jsonArray) }.getOrNull() ?: return emptyList()
    val mp4s = ArrayList<SexVideoLink>()
    val hls = ArrayList<SexVideoLink>()
    for (i in 0 until entries.length()) {
      val entry = entries.optJSONObject(i) ?: continue
      val name = entry.optString("name").trim()
      if (name.equals("Auto", ignoreCase = true)) continue
      val filename = entry.optString("filename").trim().replace("&amp;", "&")
      if (filename.isBlank() || !filename.startsWith("//")) continue
      val height = entry.optString("quality").toIntOrNull() ?: continue
      if (height > MAX_ADULT_HEIGHT) continue
      val url = "https:$filename"
      val link =
        SexVideoLink(
          url = url,
          qualityLabel = normalizeQualityLabel(name),
          height = height,
          isDirectMp4 = !filename.contains("abre-videos"),
        )
      if (link.isDirectMp4) {
        if (mp4s.none { it.url == url }) mp4s.add(link)
      } else {
        if (hls.none { it.url == url }) hls.add(link)
      }
    }
    return (mp4s.sortedByDescending { it.height ?: 0 } + hls.sortedByDescending { it.height ?: 0 })
  }

  // ------------------------------------------------------------------
  // Tube8 / Thumbzilla (Aylo engine — mediaDefinitions token, 1.0.58)
  // ------------------------------------------------------------------

  private suspend fun tube8Search(
    keyword: String,
    page: Int = 1,
  ): List<SexVideoItem> {
    // 1.0.58: `/searches.html?q=` (32/page) + `&page=` (verified
    // live 2026-12-04: 32 vs 32 cards, 4 shared sticky cards,
    // deduped by pageUrl). Page 1 carries no `page` param.
    val url =
      "https://www.tube8.com/searches.html?q=" + encode(keyword) +
        if (page > 1) "&page=${page.coerceAtLeast(1)}" else ""
    return parseTube8Cards(fetchText(url))
  }

  private suspend fun tube8Feed(page: Int = 1): List<SexVideoItem> {
    // 1.0.58: homepage is the newest listing; page 2+ is
    // `/newest/page/<N>/` (verified live 2026-12-04: 36 cards).
    val url =
      if (page <= 1) {
        "https://www.tube8.com/"
      } else {
        "https://www.tube8.com/newest/page/${page.coerceAtLeast(1)}/"
      }
    return parseTube8Cards(fetchText(url))
  }

  /**
   * `article.video-box[data-video-id]` cards: title from the
   * `aria-label` attribute, link `/porn-video/<id>/`, duration
   * from `div.video-duration span`. NO views on the cards (views
   * 0, page order kept) and NO usable thumb: the `data-src` is a
   * pix-cdn77 `/plain/` transform that 403s without a Referer,
   * and the image pipeline sends none — so thumbUrl stays null
   * and the placeholder shows (same rule as Pornhub's broken
   * /plain/ thumbs in 1.0.47).
   */
  private fun parseTube8Cards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("article.video-box[data-video-id]")) {
      val rawId = block.attr("data-video-id").trim().takeIf { it.isNotBlank() } ?: continue
      val link = block.selectFirst("a[href^=\"/porn-video/\"]") ?: continue
      val pageUrl = ("https://www.tube8.com" + link.attr("href").trim()).substringBefore("#").trim()
      if (pageUrl.isBlank()) continue
      val title = block.attr("aria-label").trim().takeIf { it.isNotBlank() } ?: continue
      val durationText = block.selectFirst("div.video-duration span")?.text()?.trim().orEmpty()
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.TUBE8,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = null,
          durationSeconds = parseDuration(durationText),
          views = 0L,
          ratingPercent = null,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  private suspend fun tube8VideoLinks(item: SexVideoItem): List<SexVideoLink> {
    val html = fetchText(item.pageUrl)
    return ayloMediaLinks(html, item, kind = "mp4", isDirectMp4 = true, siteBase = "https://www.tube8.com")
  }

  private suspend fun thumbzillaSearch(
    keyword: String,
    page: Int = 1,
  ): List<SexVideoItem> {
    // 1.0.58: `/search/?query=` (32/page) + `&page=` (verified
    // live 2026-12-04: 32 vs 32 cards, 0 overlap). Page 1
    // carries no `page` param.
    val url =
      "https://www.thumbzilla.com/search/?query=" + encode(keyword) +
        if (page > 1) "&page=${page.coerceAtLeast(1)}" else ""
    return parseThumbzillaCards(fetchText(url))
  }

  private suspend fun thumbzillaFeed(page: Int = 1): List<SexVideoItem> {
    // 1.0.58: the homepage listing; page 2+ is `/?page=<N>`
    // (verified live 2026-12-04: 44 cards).
    val url =
      if (page <= 1) {
        "https://www.thumbzilla.com/"
      } else {
        "https://www.thumbzilla.com/?page=${page.coerceAtLeast(1)}"
      }
    return parseThumbzillaCards(fetchText(url))
  }

  /**
   * Same `article.video-box[data-video-id]` family as Tube8, but
   * the link is `/watch/<id>/` and the thumb IS a real `.jpg`
   * (`img[data-src]`, fi1-ph.ypncdn.com — validThumbUrl accepts
   * it). Duration from `div.video-duration span`; no views on the
   * cards (views 0, page order kept).
   */
  private fun parseThumbzillaCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("article.video-box[data-video-id]")) {
      val rawId = block.attr("data-video-id").trim().takeIf { it.isNotBlank() } ?: continue
      val link = block.selectFirst("a[href^=\"/watch/\"]") ?: continue
      val pageUrl = ("https://www.thumbzilla.com" + link.attr("href").trim()).substringBefore("#").trim()
      if (pageUrl.isBlank()) continue
      val title = block.attr("aria-label").trim().takeIf { it.isNotBlank() } ?: continue
      val thumb =
        block.selectFirst("img[data-src]")?.attr("data-src")?.trim()
          ?.takeIf { it.isNotBlank() }
      val durationText = block.selectFirst("div.video-duration span")?.text()?.trim().orEmpty()
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.THUMBZILLA,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = thumb?.let { validThumbUrl(it) },
          durationSeconds = parseDuration(durationText),
          views = 0L,
          ratingPercent = null,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  private suspend fun thumbzillaVideoLinks(item: SexVideoItem): List<SexVideoLink> {
    val html = fetchText(item.pageUrl)
    return ayloMediaLinks(html, item, kind = "hls", isDirectMp4 = false, siteBase = "https://www.thumbzilla.com")
  }

  /**
   * The Aylo `mediaDefinitions` token flow, shared by Tube8 and
   * Thumbzilla (and the same shape as RedTube's [redTubeMediaLinks],
   * whose token regex and vkey check are reused): the video page
   * carries `/media/<kind>/?s=<base64url token>` links (JSON-escaped
   * as `\/media\/<kind>\/?s=`); the token's `vkey` must equal the
   * video's own id (a token for another video — related videos'
   * embeds on the same page — is skipped); the endpoint returns a
   * JSON array of {format, quality, videoUrl}. Only the first token
   * that yields links is used. Tube8 asks for `mp4` (direct MP4s),
   * Thumbzilla for `hls` (its direct MP4s 410 in all qualities).
   */
  private suspend fun ayloMediaLinks(
    html: String,
    item: SexVideoItem,
    kind: String,
    isDirectMp4: Boolean,
    siteBase: String,
  ): List<SexVideoLink> {
    val tokenRegex = Regex("""\\?/media\\?/$kind\\?/?\?s=([A-Za-z0-9+/=_-]+)""")
    val out = ArrayList<SexVideoLink>()
    for (match in tokenRegex.findAll(html)) {
      val token = match.groupValues[1]
      if (redTubeTokenVkey(token) != item.rawId) continue
      val endpoint =
        "$siteBase/media/$kind?s=" + URLEncoder.encode(token, "UTF-8")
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

  // ------------------------------------------------------------------
  // TNAFlix (HTML scraping, 1.0.58)
  // ------------------------------------------------------------------

  private suspend fun tnaFlixSearch(
    keyword: String,
    page: Int = 1,
  ): List<SexVideoItem> {
    // 1.0.58: the search param is `what`, NOT `query` (`?query=`
    // returns an empty 200 — verified live 2026-12-04). 52/page
    // + `&page=` (0 overlap p1 vs p2). Page 1 carries no `page`
    // param.
    val url =
      "https://www.tnaflix.com/search?what=" + encode(keyword) +
        if (page > 1) "&page=${page.coerceAtLeast(1)}" else ""
    return parseTnaFlixCards(fetchText(url))
  }

  private suspend fun tnaFlixFeed(page: Int = 1): List<SexVideoItem> {
    // 1.0.58: the homepage IS the featured listing; page 2+ is
    // `/featured/<N>` (verified live 2026-12-04: 56 cards).
    val url =
      if (page <= 1) {
        "https://www.tnaflix.com/"
      } else {
        "https://www.tnaflix.com/featured/${page.coerceAtLeast(1)}"
      }
    return parseTnaFlixCards(fetchText(url))
  }

  /**
   * `div[data-vid]` cards: `a.video-thumb[href]` (the video page),
   * `img[data-src]` (thumb), `div.thumb-icon.video-duration`
   * ("14:31"), `div.thumb-icon.max-quality` ("720p" — the site's
   * claim, never trusted for the stream label), `a.video-title`
   * (title), views from the eye-icon div ("27.3K"), rating % from
   * the thumb-up div ("92%").
   */
  private fun parseTnaFlixCards(html: String): List<SexVideoItem> {
    val doc = Jsoup.parse(html)
    val byUrl = LinkedHashMap<String, SexVideoItem>()
    for (block in doc.select("div[data-vid]")) {
      val rawId = block.attr("data-vid").trim().takeIf { it.isNotBlank() } ?: continue
      val link = block.selectFirst("a.video-thumb[href]") ?: continue
      val pageUrl = link.attr("href").trim().substringBefore("#").trim()
      if (pageUrl.isBlank()) continue
      val title =
        block.selectFirst("a.video-title")?.text()?.trim()
          ?.takeIf { it.isNotBlank() } ?: continue
      val thumb =
        block.selectFirst("img[data-src]")?.attr("data-src")?.trim()
          ?.takeIf { it.isNotBlank() }
      val durationText = block.selectFirst("div.thumb-icon.video-duration")?.text()?.trim().orEmpty()
      val viewsText = block.selectFirst("i.icon-eye")?.parent()?.text()?.trim().orEmpty()
      val rating =
        block.selectFirst("i.icon-thumb-up")?.parent()?.text()?.let { text ->
          Regex("(\\d+)%").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
      byUrl.getOrPut(pageUrl) {
        SexVideoItem(
          source = SexVideoSource.TNAFLIX,
          rawId = rawId,
          title = title,
          pageUrl = pageUrl,
          thumbUrl = thumb?.let { validThumbUrl(it) },
          durationSeconds = parseDuration(durationText),
          views = parseCompactCount(viewsText),
          ratingPercent = rating,
          publishedAtUnix = null,
          tags = emptyList(),
        )
      }
    }
    return byUrl.values.toList()
  }

  /**
   * Direct MP4s in the video page HTML:
   * `cdnl.tnaflix.com/<3 path parts>/<id>/<slug>-<N>p.mp4?secure=...`.
   * The match requires the video's own id in the path AND a
   * `-<N>p.mp4` filename — related videos' `trailer.mp4` links
   * (same host, other ids) can never match. Qualities seen live:
   * 144/240/360/480 — the 480p cap is the site's, not ours.
   */
  private suspend fun tnaFlixVideoLinks(item: SexVideoItem): List<SexVideoLink> {
    val html = fetchText(item.pageUrl)
    val out = ArrayList<SexVideoLink>()
    val mp4Regex =
      Regex("https://[a-z0-9]+\\.tnaflix\\.com/\\d+/\\d+/\\d+/${item.rawId}/[^\"'\\s<>]*?-(\\d+)p\\.mp4[^\"'\\s<>]*")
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
    return out.sortedByDescending { it.height ?: 0 }
  }

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------

  private suspend fun fetchText(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  /**
   * Same as [fetchText] plus a Referer. HQPorner's mydaddy embed
   * page carries no MP4s without the video-page Referer (verified
   * live 2026-12-04) — the plain fetch is not enough there.
   */
  private suspend fun fetchTextWithReferer(url: String, referer: String): String {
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
   * - Pornhub `pix-cdn77` `/plain/` transformation URLs (`.mov` /
   *   `.mp4` / `.png` / `.jpg` alike — all 403, verified live; the
   *   bare originals 403 too, and the API carries no other thumb
   *   field: `thumb` == `default_thumb`, `thumbs[]` is 16 copies of
   *   the same URL — placeholder-only for Pornhub until the API
   *   changes).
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
    if ("/plain/" in path) return null
    val lower = path.lowercase()
    if (lower.endsWith(".mov") || lower.endsWith(".mp4")) return null
    return absolute
  }

  private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

  /**
   * "10:55" -> 655; "1:02:03" -> 3723; "17 min" / "8min" -> minutes
   * (XVideos/XNXX live markup, 2026-12-04); anything else -> null.
   */
  private fun parseDuration(raw: String): Int? {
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
  private fun parseCompactCount(raw: String): Long {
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
  private fun extractJsonArray(html: String, key: String): String? {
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
  private fun jsonUnescape(raw: String): String {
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

  private fun mapFailure(e: Exception): NetworkFailure =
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

  private data class FeedPages(
    val phMostViewed: List<SexVideoItem>,
    val phNewest: List<SexVideoItem>,
    val redTube: List<SexVideoItem>,
    val eporner: List<SexVideoItem>,
    val hqpornerTop: List<SexVideoItem>,
    val hqpornerNewest: List<SexVideoItem>,
    val fpvMostPopular: List<SexVideoItem>,
    val fpvLatest: List<SexVideoItem>,
    val fpvBrazzers: List<SexVideoItem>,
    val xVideosNew: List<SexVideoItem>,
    val xHamsterNewest: List<SexVideoItem>,
    val pornTrexLatest: List<SexVideoItem>,
    val youJizzPopular: List<SexVideoItem>,
    val tube8Newest: List<SexVideoItem>,
    val thumbzillaHome: List<SexVideoItem>,
    val tnaFlixFeatured: List<SexVideoItem>,
  )

  private companion object {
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
  }
}
