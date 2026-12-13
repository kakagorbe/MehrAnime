package com.example.data.remote.adult

import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Home-feed round of [SexVideoApiClient] (fix235), split out as
 * extension functions like SexVideoApiClientSources.kt so each
 * file stays under the single-file push size cap.
 *
 * Order / freshness rules (live-probed 2026-12-13):
 * - TRENDING merges only real most-viewed pages at weight 2
 *   (Pornhub mostviewed, RedTube /mostviewed HTML, Eporner
 *   most-popular, HQPorner /top, FreePornVideos most-popular,
 *   xHamster most-viewed, PornTrex most-popular, YouJizz
 *   homepage) plus Tube8 / Thumbzilla / TNAFlix at weight 1 —
 *   they have no most-viewed page (404 live), so their newest /
 *   featured listing still shows, just thinner. They are never
 *   dropped. Inside a source: views descending, stable, so a
 *   views-0 card (HQPorner / Tube8 / Thumbzilla / RedTube HTML)
 *   keeps its page order.
 * - NEWEST is a weighted round-robin by proven upload speed:
 *   PornTrex 4, Pornhub / RedTube 3, XVideos / FreePornVideos /
 *   xHamster 2, Eporner / HQPorner / Tube8 / Thumbzilla /
 *   TNAFlix 1. YouJizz is OUT: its feed is most-popular, not
 *   newest (no newest URL exists live); it stays in trending,
 *   top-rated and search. Inside a source: dated cards first,
 *   date descending; undated cards after them in page order —
 *   views never reshuffle the undated tail.
 * - TOP_RATED is an equal round-robin of the real top-rated
 *   pages (Pornhub rating, Eporner top-rated, PornTrex
 *   top-rated, YouJizz top-rated, FreePornVideos top-rated) in
 *   each site's own page order, plus TNAFlix from its featured
 *   feed sorted by rating descending, rated cards only. A
 *   source with no rating never enters this row.
 * - fullVideo / Brazzers are exactly as before.
 *
 * Canonical list orders (the merge weights are positional):
 * trending = PH, RT, EP, HQ, FPV, XH, PT, YJ, T8, TZ, TN;
 * newest = PT, PH, RT, XV, FPV, XH, EP, HQ, T8, TZ, TN;
 * topRated = PH, EP, PT, YJ, FPV, TN.
 */

/**
 * One feed fetch with the per-source cap — a timed-out source
 * reads as empty instead of holding the round hostage. Only
 * coroutine cancellation propagates. [source] labels the caller
 * for the diagnostics log: which source, how many items, how
 * long, and why it failed.
 */
private suspend fun SexVideoApiClient.cappedFeedFetch(
  source: String,
  fetch: suspend () -> List<SexVideoItem>,
): List<SexVideoItem> {
  val startMs = System.currentTimeMillis()
  return try {
    val result =
      withTimeoutOrNull(SexVideoApiClient.SOURCE_TIMEOUT_MS) { fetch() }
    if (result == null) {
      DiagLogger.log(
        "FEED",
        "source=$source result=TIMEOUT ms=${SexVideoApiClient.SOURCE_TIMEOUT_MS}",
      )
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
 * Smooth weighted round-robin: item k (0-based) of a weight-w
 * source lands at key (k+1)/w, so a weight-4 source interleaves
 * through the row instead of bursting four at a time. Deduped
 * by page URL, first occurrence wins.
 */
private fun weightedRoundRobinMerge(
  lists: List<List<SexVideoItem>>,
  weights: List<Int>,
): List<SexVideoItem> {
  val entries = ArrayList<Triple<Double, Int, SexVideoItem>>()
  lists.forEachIndexed { sourceIndex, list ->
    val weight = weights.getOrElse(sourceIndex) { 1 }.coerceAtLeast(1)
    list.forEachIndexed { itemIndex, item ->
      entries.add(Triple((itemIndex + 1).toDouble() / weight, sourceIndex, item))
    }
  }
  entries.sortWith(
    compareBy<Triple<Double, Int, SexVideoItem>> { it.first }
      .thenBy { it.second },
  )
  val out = ArrayList<SexVideoItem>()
  val seen = HashSet<String>()
  for (entry in entries) {
    if (seen.add(entry.third.pageUrl)) out.add(entry.third)
  }
  return out
}

/** Trending merge over the canonical trending order (see file KDoc). */
private fun SexVideoApiClient.mergeTrending(
  lists: List<List<SexVideoItem>>,
): List<SexVideoItem> =
  weightedRoundRobinMerge(
    // Stable views-descending inside each source: views-0 cards
    // keep page order (the site's own most-viewed order).
    lists.map { list -> list.sortedByDescending { it.views } },
    listOf(2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1),
  )

/** Newest merge over the canonical newest order (see file KDoc). */
private fun SexVideoApiClient.mergeNewest(
  lists: List<List<SexVideoItem>>,
): List<SexVideoItem> =
  weightedRoundRobinMerge(
    // Stable date-descending, undated last in page order: the
    // sort key is the date only, never views, so the undated
    // tail keeps the site's own newest-first page order.
    lists.map { list ->
      list.sortedByDescending { it.publishedAtUnix ?: Long.MIN_VALUE }
    },
    listOf(4, 3, 3, 2, 2, 2, 1, 1, 1, 1, 1),
  )

/** Top-rated merge over the canonical top-rated order (see file KDoc). */
private fun SexVideoApiClient.mergeTopRated(
  lists: List<List<SexVideoItem>>,
): List<SexVideoItem> =
  roundRobinMerge(
    lists.mapIndexed { index, list ->
      // Last list is TNAFlix featured (no top-rated page live):
      // rated cards only, rating descending, stable.
      if (index == 5) {
        list.filter { it.ratingPercent != null }
          .sortedByDescending { it.ratingPercent ?: Int.MIN_VALUE }
      } else {
        // Real top-rated pages keep the site's own order.
        list
      }
    },
  )

/** The one merge per kind, shared by home rows and section pages. */
private fun SexVideoApiClient.mergeKind(
  kind: SexVideoFeedKind,
  lists: List<List<SexVideoItem>>,
): List<SexVideoItem> =
  when (kind) {
    SexVideoFeedKind.TRENDING -> mergeTrending(lists)
    SexVideoFeedKind.NEWEST -> mergeNewest(lists)
    SexVideoFeedKind.TOP_RATED -> mergeTopRated(lists)
  }

/**
 * Home-row derivations from the 25 source pages, shared by
 * staged snapshots and the final feeds. Pending sources are
 * empty lists, so their rows simply grow when they land.
 * Index map (0-15 as before fix235, 16-24 appended):
 * 0 PH mostviewed, 1 PH newest, 2 RT api newest, 3 EP latest,
 * 4 HQ top, 5 HQ newest, 6 FPV most-popular, 7 FPV latest,
 * 8 FPV brazzers, 9 XV new, 10 XH newest, 11 PT latest,
 * 12 YJ home, 13 T8 newest, 14 TZ home, 15 TN featured,
 * 16 EP most-popular, 17 EP top-rated, 18 PH rating,
 * 19 RT mostviewed HTML, 20 XH most-viewed, 21 PT most-popular,
 * 22 PT top-rated, 23 YJ top-rated, 24 FPV top-rated.
 */
private fun SexVideoApiClient.buildFeeds(
  pages: List<List<SexVideoItem>>,
): SexVideoFeeds {
  fun page(index: Int): List<SexVideoItem> =
    pages.getOrElse(index) { emptyList() }
  val trending =
    mergeTrending(
      listOf(
        page(0), page(19), page(16), page(4), page(6), page(20),
        page(21), page(12), page(13), page(14), page(15),
      ),
    ).take(SexVideoApiClient.FEED_SIZE)
  val newest =
    mergeNewest(
      listOf(
        page(11), page(1), page(2), page(9), page(7), page(10),
        page(3), page(5), page(13), page(14), page(15),
      ),
    ).take(SexVideoApiClient.FEED_SIZE)
  val topRated =
    mergeTopRated(
      listOf(page(18), page(17), page(22), page(23), page(24), page(15)),
    ).take(SexVideoApiClient.FEED_SIZE)
  // "full video 18+" row — FreePornVideos ONLY, latest feed
  // filtered to the site's own "Full Video"-marked cards.
  val fullVideo =
    page(7).filter { it.isFullVideo }.take(SexVideoApiClient.FEED_SIZE)
  // "Brazzers" studio row — FreePornVideos ONLY, its
  // /networks/brazzers-com/ feed, page order kept.
  val brazzers = page(8).take(SexVideoApiClient.FEED_SIZE)
  val candidates = pages.flatten().map { it.title }
  return SexVideoFeeds(
    trending = cheapTitles(trending, candidates),
    newest = cheapTitles(newest, candidates),
    fullVideo = cheapTitles(fullVideo, candidates),
    brazzers = cheapTitles(brazzers, candidates),
    topRated = cheapTitles(topRated, candidates),
  )
}

/**
 * Home feeds, one parallel round: every source page is fetched
 * exactly once and shared by the row derivations. XNXX has no
 * verified browse page, so it is search-only and never appears
 * in the feeds — documented, not faked.
 */
suspend fun SexVideoApiClient.fetchFeeds(
  // Staged loading: home rows as each source lands.
  onPartial: ((SexVideoFeeds) -> Unit)? = null,
  onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
): NetworkResult<SexVideoFeeds> {
  return try {
    val (pages, feedsComplete) =
      coroutineScope {
        val phMv = async { cappedFeedFetch("PORNHUB-MV") { pornhubFeed("mostviewed") } }
        val phNew = async { cappedFeedFetch("PORNHUB-NEW") { pornhubFeed("newest") } }
        val rt = async { cappedFeedFetch("REDTUBE") { redTubeFeed() } }
        val ep = async { cappedFeedFetch("EPORNER") { epornerFeed() } }
        val hqT = async { cappedFeedFetch("HQPORNER-TOP") { hqpornerTop() } }
        val hqN = async { cappedFeedFetch("HQPORNER-NEW") { hqpornerNewest() } }
        val fpvMp = async { cappedFeedFetch("FPV-POPULAR") { freePornVideosMostPopular() } }
        val fpvLat = async { cappedFeedFetch("FPV-LATEST") { freePornVideosLatest() } }
        val fpvBrz = async { cappedFeedFetch("FPV-BRAZZERS") { freePornVideosBrazzers() } }
        val xv = async { cappedFeedFetch("XVIDEOS") { xVideosNew() } }
        val xh = async { cappedFeedFetch("XHAMSTER") { xHamsterNewest() } }
        val pt = async { cappedFeedFetch("PORNTREX") { pornTrexFeed() } }
        val yj = async { cappedFeedFetch("YOUJIZZ") { youJizzFeed() } }
        val t8 = async { cappedFeedFetch("TUBE8") { tube8Feed() } }
        val tz = async { cappedFeedFetch("THUMBZILLA") { thumbzillaFeed() } }
        val tn = async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed() } }
        // fix235: real most-viewed / top-rated pages, appended
        // after index 15 so the old numbering never shifts.
        val epMp = async { cappedFeedFetch("EPORNER-MP") { epornerFeed(order = "most-popular") } }
        val epTr = async { cappedFeedFetch("EPORNER-TR") { epornerFeed(order = "top-rated") } }
        val phRating = async { cappedFeedFetch("PORNHUB-RATING") { pornhubFeed("rating") } }
        val rtMv = async { cappedFeedFetch("REDTUBE-MV") { redTubeMostViewed() } }
        val xhMv = async { cappedFeedFetch("XHAMSTER-MV") { xHamsterMostViewed() } }
        val ptMp = async { cappedFeedFetch("PORNTREX-MP") { pornTrexMostPopular() } }
        val ptTr = async { cappedFeedFetch("PORNTREX-TR") { pornTrexTopRated() } }
        val yjTr = async { cappedFeedFetch("YOUJIZZ-TR") { youJizzTopRated() } }
        val fpvTr = async { cappedFeedFetch("FPV-TR") { freePornVideosTopRated() } }
        awaitSourceLists(
          deferreds =
            listOf(
              phMv, phNew, rt, ep, hqT, hqN, fpvMp, fpvLat,
              fpvBrz, xv, xh, pt, yj, t8, tz, tn,
              epMp, epTr, phRating, rtMv, xhMv, ptMp, ptTr,
              yjTr, fpvTr,
            ),
          // 11 of 16 before fix235 -> 17 of 25, same share, so
          // the soft deadline cuts at the same point of the
          // round; minItems stays 120 (items land faster now).
          minDone = 17,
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
    if (
      feeds.trending.isEmpty() && feeds.newest.isEmpty() &&
      feeds.topRated.isEmpty()
    ) {
      NetworkResult.Error(NetworkFailure.SourceUnavailable())
    } else {
      // One title-strengthening pass over every row together
      // (deduped by page URL): free fixes now, every weak
      // title fetched in the background.
      val combined =
        (feeds.trending + feeds.newest + feeds.topRated +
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
          topRated = row(feeds.topRated),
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
 * One feed page for a section page: [kind] picks the derivation,
 * same source sets and merge rules as [fetchFeeds] (XNXX stays
 * search-only — no browse page); only the pages its kind needs
 * are fetched, in the canonical order of that kind.
 * [SexVideoPage.hasMore] is true while any source's RAW page is
 * non-empty.
 */
suspend fun SexVideoApiClient.fetchFeedPage(
  kind: SexVideoFeedKind,
  page: Int,
  // Staged loading: merged snapshot per landed source.
  onPartial: ((SexVideoPage) -> Unit)? = null,
  onTitlesUpdated: ((List<SexVideoItem>) -> Unit)? = null,
): NetworkResult<SexVideoPage> {
  return try {
    val (rawLists, feedComplete) =
      coroutineScope {
        val jobs =
          when (kind) {
            SexVideoFeedKind.TRENDING ->
              listOf(
                async { cappedFeedFetch("PORNHUB-MV") { pornhubFeed("mostviewed", page) } },
                async { cappedFeedFetch("REDTUBE-MV") { redTubeMostViewed(page) } },
                async { cappedFeedFetch("EPORNER-MP") { epornerFeed(page, "most-popular") } },
                async { cappedFeedFetch("HQPORNER-TOP") { hqpornerTop(page) } },
                async { cappedFeedFetch("FPV-POPULAR") { freePornVideosMostPopular(page) } },
                async { cappedFeedFetch("XHAMSTER-MV") { xHamsterMostViewed(page) } },
                async { cappedFeedFetch("PORNTREX-MP") { pornTrexMostPopular(page) } },
                async { cappedFeedFetch("YOUJIZZ") { youJizzFeed(page) } },
                async { cappedFeedFetch("TUBE8") { tube8Feed(page) } },
                async { cappedFeedFetch("THUMBZILLA") { thumbzillaFeed(page) } },
                async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed(page) } },
              )
            SexVideoFeedKind.NEWEST ->
              listOf(
                async { cappedFeedFetch("PORNTREX") { pornTrexFeed(page) } },
                async { cappedFeedFetch("PORNHUB-NEW") { pornhubFeed("newest", page) } },
                async { cappedFeedFetch("REDTUBE") { redTubeFeed(page) } },
                async { cappedFeedFetch("XVIDEOS") { xVideosNew(page) } },
                async { cappedFeedFetch("FPV-LATEST") { freePornVideosLatest(page) } },
                async { cappedFeedFetch("XHAMSTER") { xHamsterNewest(page) } },
                async { cappedFeedFetch("EPORNER") { epornerFeed(page) } },
                async { cappedFeedFetch("HQPORNER-NEW") { hqpornerNewest(page) } },
                async { cappedFeedFetch("TUBE8") { tube8Feed(page) } },
                async { cappedFeedFetch("THUMBZILLA") { thumbzillaFeed(page) } },
                async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed(page) } },
              )
            SexVideoFeedKind.TOP_RATED ->
              listOf(
                async { cappedFeedFetch("PORNHUB-RATING") { pornhubFeed("rating", page) } },
                async { cappedFeedFetch("EPORNER-TR") { epornerFeed(page, "top-rated") } },
                async { cappedFeedFetch("PORNTREX-TR") { pornTrexTopRated(page) } },
                async { cappedFeedFetch("YOUJIZZ-TR") { youJizzTopRated(page) } },
                async { cappedFeedFetch("FPV-TR") { freePornVideosTopRated(page) } },
                async { cappedFeedFetch("TNAFLIX") { tnaFlixFeed(page) } },
              )
          }
        awaitSourceLists(
          deferreds = jobs,
          minDone = (jobs.size * 2 + 2) / 3,
          minItems = SexVideoApiClient.MIN_ITEMS_SOFT_DEADLINE,
          onSnapshot =
            if (onPartial == null) {
              null
            } else {
              { snapshot -> onPartial(mergeFeedPage(snapshot, kind)) }
            },
        )
      }
    val mergedPage = mergeFeedPage(rawLists, kind)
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
 * The one feed-page merge, shared by staged snapshots and the
 * final page: the kind merge over the canonical order, cheap
 * titles applied. hasMore is true while any RAW page is
 * non-empty (never judged on the merged/filtered result).
 */
private fun SexVideoApiClient.mergeFeedPage(
  rawLists: List<List<SexVideoItem>>,
  kind: SexVideoFeedKind,
): SexVideoPage =
  SexVideoPage(
    items =
      cheapTitles(
        mergeKind(kind, rawLists),
        rawLists.flatten().map { it.title },
      ),
    hasMore = rawLists.any { it.isNotEmpty() },
  )
