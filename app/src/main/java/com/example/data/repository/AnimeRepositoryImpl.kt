package com.example.data.repository

import com.example.data.local.db.dao.BrokenLinkReportDao
import com.example.data.local.db.dao.ContinueWatchingDao
import com.example.data.local.db.dao.TitleMappingDao
import com.example.data.local.db.dao.WatchlistDao
import com.example.data.local.db.entity.BrokenLinkReportEntity
import com.example.data.local.db.entity.TitleMappingEntity
import com.example.data.remote.adult.AdultResolver
import com.example.data.remote.adult.AnimationApiClient
import com.example.data.remote.adult.AnimationVocabulary
import com.example.data.remote.adult.AnimationVocabularyOption
import com.example.data.remote.adult.HStreamApiClient
import com.example.data.remote.adult.HanimeApiClient
import com.example.data.remote.adult.HanimeWebSigner
import com.example.data.remote.adult.HentaiMamaApiClient
import com.example.data.remote.adult.HentaiPlayApiClient
import com.example.data.remote.adult.HentaigasmApiClient
import com.example.data.remote.adult.OppaiStreamApiClient
import com.example.data.remote.adult.SexVideoApiClient
import com.example.data.remote.adult.SexVideoResolver
import com.example.data.remote.adult.WatchHentaiApiClient
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.ReportSender
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.AniVaultApiClient
import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.AnimexHome
import com.example.data.remote.streaming.AnimexHomeItem
import com.example.data.remote.streaming.AnimexItemsPage
import com.example.data.remote.streaming.AnimexAiring
import com.example.data.remote.streaming.AnimexItemsSort
import com.example.data.remote.streaming.BolbolJanClient
import com.example.data.remote.streaming.FilmjooApiClient
import com.example.data.remote.streaming.FilmjooEpisodeEntry
import com.example.data.remote.streaming.FilmjooSearchResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamingFallbackResolver
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.TitleCleaner
import com.example.data.remote.streaming.TitleMatcher
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.remote.streaming.toDomainAnime
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import com.example.domain.model.PagedAnimeResult
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.AnimeRepository.AdultHomeFeeds
import com.example.domain.repository.AnimeRepository.SourceHomeFeeds
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class AnimeRepositoryImpl(
  private val titleMappingDao: TitleMappingDao,
  private val streamingFallbackResolver: StreamingFallbackResolver = StreamingFallbackResolver(),
  // 1.0.2: new — "broken link" reports. Wiring (MainShell.kt,
  // PlayerActivity.kt) must pass database.brokenLinkReportDao(); see NOTES.md.
  private val brokenLinkReportDao: BrokenLinkReportDao,
  // 1.0.3: Filmjoo knows Persian titles. Null when the caller does not
  // provide one; search/details then degrade (search returns an error
  // when no source client is wired at all).
  private val filmjooApiClient: FilmjooApiClient? = null,
  // 1.0.5 (group F): multi-source search. Same nullable-optional pattern
  // as filmjooApiClient above: MainShell passes the real clients and
  // search merges them; without them search is source-less.
  internal val animexApiClient: AnimexApiClient? = null,
  private val bolbolJanClient: BolbolJanClient? = null,
  // fix213: AniVault joins the details-page episode union as a
  // proven-episode probe (see enrichNormalEpisodes). Same
  // nullable-optional pattern; MainShell wires it with a long
  // call timeout, other callers may omit it.
  private val aniVaultApiClient: AniVaultApiClient? = null,
  // 1.0.10: legacy (positive-id) details look up the title from the
  // watchlist / history row (see [legacyDetails]). Null when the caller
  // does not provide one; legacy details then fall back to title
  // mappings only, and to NotFound when there is no title anywhere.
  private val watchlistDao: WatchlistDao? = null,
  private val continueWatchingDao: ContinueWatchingDao? = null,
  // 1.0.17: adults section. Same nullable-optional pattern as the
  // other source clients: MainShell passes the real clients; without
  // them the adult functions degrade (see [adultResolver]) instead of
  // crashing.
  private val hanimeApiClient: HanimeApiClient? = null,
  private val watchHentaiApiClient: WatchHentaiApiClient? = null,
  private val hanimeSigner: HanimeWebSigner? = null,
  // 1.0.25: adult fallbacks after WatchHentai (HentaiMama, then
  // HStream). Same nullable-optional pattern: without them the adult
  // chain simply skips those sources (see [adultResolver]).
  private val hentaiMamaApiClient: HentaiMamaApiClient? = null,
  private val hStreamApiClient: HStreamApiClient? = null,
  // 1.0.56: Oppai.stream, last hentai fallback. Same nullable-optional
  // pattern: without it the adult chain simply skips that source.
  private val oppaiStreamApiClient: OppaiStreamApiClient? = null,
  // 1.0.57: Hentaigasm, before Oppai in the chain. Same
  // nullable-optional pattern: without it the adult chain simply
  // skips that source.
  private val hentaigasmApiClient: HentaigasmApiClient? = null,
  // 1.0.58: HentaiPlay, after Hentaigasm and before Oppai in the
  // chain. Same nullable-optional pattern: without it the adult
  // chain simply skips that source.
  private val hentaiPlayApiClient: HentaiPlayApiClient? = null,
  // 1.0.35: sex-video sources (Pornhub -> RedTube -> Eporner ->
  // XVideos -> XNXX -> xHamster). Same nullable-optional pattern;
  // the cache dir backs the sex-video registry (see [adultResolver]).
  private val sexVideoApiClient: SexVideoApiClient? = null,
  // 1.0.83: animation sources, same nullable-optional pattern.
  private val animationApiClient: AnimationApiClient? = null,
  private val streamingCacheDir: File? = null,
) : AnimeRepository {

  // 1.0.10: in-memory cache of the last successful home feeds (5 min).
  // Only full results are cached — a failed section stays empty until a
  // forceRefresh (pull-to-refresh / section retry) re-fetches.
  private var cachedHomeFeeds: SourceHomeFeeds? = null
  private var cachedHomeFeedsAtMs: Long = 0L

  // 1.0.88: browse pages and merged search results are cached
  // briefly (same 5-min TTL as the home feeds): returning to a
  // section page or re-typing a query answers instantly
  // instead of re-running the source requests. Only non-empty
  // successes are stored; a manual forceRefresh bypasses.
  internal val browsePageCacheLock = Any()
  private val browsePageCache =
    LinkedHashMap<String, Pair<Long, PagedAnimeResult>>()
  private val searchResultCache =
    LinkedHashMap<String, Pair<Long, List<Anime>>>()
  internal val searchGenreCache = LinkedHashMap<Int, List<String>>()

  private fun <T> freshCached(
    cache: LinkedHashMap<String, Pair<Long, T>>,
    key: String,
  ): T? =
    synchronized(browsePageCacheLock) {
      val entry = cache[key] ?: return@synchronized null
      if (System.currentTimeMillis() - entry.first >=
        HOME_FEEDS_CACHE_TTL_MS
      ) {
        cache.remove(key)
        null
      } else {
        entry.second
      }
    }

  private fun <T> storeCached(
    cache: LinkedHashMap<String, Pair<Long, T>>,
    key: String,
    value: T,
  ) {
    synchronized(browsePageCacheLock) {
      cache[key] = System.currentTimeMillis() to value
      while (cache.size > MAX_CACHED_PAGES) {
        cache.remove(cache.keys.first())
      }
    }
  }

  // 1.0.81: multi-genre intersection cache. The source takes ONE
  // genre= per call (repeated/comma forms are last-wins / OR —
  // verified live 2026-12-07), so a real AND is built by scanning
  // every page of the smallest selected genre and keeping the
  // items that carry all of them. The filtered list is cached per
  // criteria so paging through it does not rescan.
  // fix212: entries carry an expiry (Pair.first) — the scan used
  // to live for the whole process, hiding new titles from the
  // multi-genre filter until restart. Same 5-min TTL as pages.
  private val genreIntersectionCache =
    LinkedHashMap<String, Pair<Long, List<Anime>>>()

  // 1.0.17: the adults resolver, built only when all three adult
  // clients are wired. Null-safe by construction: any missing client
  // means the adult functions below return SourceUnavailable/NotFound
  // instead of crashing.
  private val adultResolver: AdultResolver? by lazy {
    val hanime = hanimeApiClient
    val watchHentai = watchHentaiApiClient
    val signer = hanimeSigner
    if (hanime == null || watchHentai == null || signer == null) null
    else {
      // 1.0.35: the sex-video resolver is built here too (same lazy,
      // same null-safety): without its client or cache dir the adult
      // resolver still works — only the sex-video functions degrade.
      val sexVideoResolver =
        if (sexVideoApiClient == null || streamingCacheDir == null) null
        else SexVideoResolver(sexVideoApiClient, streamingCacheDir)
      AdultResolver(
        hanime = hanime,
        watchHentai = watchHentai,
        signer = signer,
        hentaiMama = hentaiMamaApiClient,
        hStream = hStreamApiClient,
        oppaiStream = oppaiStreamApiClient,
        hentaigasm = hentaigasmApiClient,
        hentaiPlay = hentaiPlayApiClient,
        sexVideo = sexVideoResolver,
        animation = animationApiClient,
        // 1.0.59: the hentai fallback registry persists here (same
        // cache dir as the sex-video registry).
        registryDir = streamingCacheDir,
      )
    }
  }

  // 1.0.10: Filmjoo search hits by mediaId, so [filmjooDetails] can build
  // metadata for a Filmjoo id without re-searching. The episodes API
  // carries no title and the media page needs the slug, so without a
  // cached hit (or a saved title mapping) a Filmjoo title cannot be
  // recovered from the mediaId alone — see [filmjooDetails]. Bounded:
  // the cache is cleared once it grows past the cap.
  private val filmjooHitCache = mutableMapOf<Int, FilmjooSearchResult>()

  // 1.0.11: mediaIds whose Filmjoo slug was already persisted to the
  // title_mappings table this process (see saveFilmjooSlug) — the
  // details slug fallback reads it back after a process restart, when
  // the hit cache above is empty. Process-only: the table is the
  // durable store.
  private val filmjooSlugSaved = mutableSetOf<Int>()

  // fix212: short memory cache of enrichNormalEpisodes results
  // (key: anime id + main list shape, value: expiry to result,
  // null result = nothing to add). Quick back-and-forth to the
  // same details page must not re-search every other source.
  private val enrichEpisodesCache =
    LinkedHashMap<String, Pair<Long, Anime?>>()

  /** Merge the five home sections; a null section is pending. */
  private fun sourceHomeFeeds(
    home: NetworkResult<AnimexHome>?,
    topRated: NetworkResult<AnimexItemsPage>?,
    schedule: NetworkResult<List<AnimexHomeItem>>?,
    airing: NetworkResult<AnimexItemsPage>?,
    completed: NetworkResult<AnimexItemsPage>?,
  ): SourceHomeFeeds {
    val homeData = (home as? NetworkResult.Success)?.data
    val topRatedItems =
      (topRated as? NetworkResult.Success)?.data?.items ?: emptyList()
    val weeklyItems =
      (schedule as? NetworkResult.Success)?.data
        ?.distinctBy { it.id } ?: emptyList()
    val airingItems =
      (airing as? NetworkResult.Success)?.data?.items ?: emptyList()
    val completedItems =
      (completed as? NetworkResult.Success)?.data?.items ?: emptyList()
    return SourceHomeFeeds(
      trending = homeData?.popularWeek.orEmpty().map { it.toDomainAnime() },
      latest = homeData?.latestEpisodes.orEmpty().map { it.toDomainAnime() },
      topRated = topRatedItems.map { it.toDomainAnime() },
      weekly = weeklyItems.map { it.toDomainAnime() },
      airing = airingItems.map { it.toDomainAnime() },
      completed = completedItems.map { it.toDomainAnime() },
      featured = homeData?.featured.orEmpty().map { it.toDomainAnime() },
    )
  }

  override suspend fun getSourceHomeFeeds(
    forceRefresh: Boolean,
    onPartial: ((SourceHomeFeeds) -> Unit)?,
  ): NetworkResult<SourceHomeFeeds> {
    if (!forceRefresh) {
      val cached = cachedHomeFeeds
      if (
        cached != null &&
          System.currentTimeMillis() - cachedHomeFeedsAtMs < HOME_FEEDS_CACHE_TTL_MS
      ) {
        return NetworkResult.Success(cached)
      }
    }
    val client = animexApiClient
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    // All five fetches run in parallel and fail independently: one dead
    // section must not fail the home screen. The whole call fails only
    // when ALL sections fail.
    val sections = coroutineScope {
      val homeDeferred = async { safeSection { client.fetchHome() } }
      val topRatedDeferred =
        async {
          safeSection {
            client.fetchItemsPage(
              sort = AnimexItemsSort.RATING,
              airing = null,
              genre = null,
              year = null,
              page = 1,
            )
          }
        }
      val scheduleDeferred = async { safeSection { client.fetchSchedule() } }
      val airingDeferred =
        async {
          safeSection {
            client.fetchItemsPage(
              sort = AnimexItemsSort.LATEST,
              airing = AnimexAiring.AIRING,
              genre = null,
              year = null,
              page = 1,
            )
          }
        }
      val completedDeferred =
        async {
          safeSection {
            client.fetchItemsPage(
              sort = AnimexItemsSort.LATEST,
              airing = AnimexAiring.ENDED,
              genre = null,
              year = null,
              page = 1,
            )
          }
        }
      // 1.0.88: stream a partial snapshot as each section
      // lands; the slowest of the five no longer gates the
      // whole home screen behind the initial spinner.
      if (onPartial != null) {
        val deferreds =
          listOf(
            homeDeferred, topRatedDeferred, scheduleDeferred,
            airingDeferred, completedDeferred,
          )
        var emittedDone = 0
        while (true) {
          val doneCount = deferreds.count { it.isCompleted }
          if (doneCount == deferreds.size) break
          if (doneCount > emittedDone) {
            emittedDone = doneCount
            onPartial(
              sourceHomeFeeds(
                home =
                  if (homeDeferred.isCompleted) {
                    homeDeferred.await()
                  } else {
                    null
                  },
                topRated =
                  if (topRatedDeferred.isCompleted) {
                    topRatedDeferred.await()
                  } else {
                    null
                  },
                schedule =
                  if (scheduleDeferred.isCompleted) {
                    scheduleDeferred.await()
                  } else {
                    null
                  },
                airing =
                  if (airingDeferred.isCompleted) {
                    airingDeferred.await()
                  } else {
                    null
                  },
                completed =
                  if (completedDeferred.isCompleted) {
                    completedDeferred.await()
                  } else {
                    null
                  },
              ),
            )
          }
          delay(100)
        }
      }
      HomeSectionResults(
        home = homeDeferred.await(),
        topRated = topRatedDeferred.await(),
        schedule = scheduleDeferred.await(),
        airing = airingDeferred.await(),
        completed = completedDeferred.await(),
      )
    }
    val results =
      listOf(
        sections.home,
        sections.topRated,
        sections.schedule,
        sections.airing,
        sections.completed,
      )
    if (results.none { it is NetworkResult.Success }) {
      val firstError = results.firstOrNull { it is NetworkResult.Error } as? NetworkResult.Error
      return firstError
        ?: NetworkResult.Error(
          NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
        )
    }
    val feeds =
      sourceHomeFeeds(
        home = sections.home,
        topRated = sections.topRated,
        schedule = sections.schedule,
        airing = sections.airing,
        completed = sections.completed,
      )
    cachedHomeFeeds = feeds
    cachedHomeFeedsAtMs = System.currentTimeMillis()
    return NetworkResult.Success(feeds)
  }

  /**
   * One home section, failure-isolated: a rogue throw from a client
   * becomes that section's error (empty list) instead of failing the
   * whole home call. Parent cancellation still propagates.
   */
  private suspend fun <T> safeSection(block: suspend () -> NetworkResult<T>): NetworkResult<T> =
    try {
      // 1.0.88: one stuck section used to hold the whole home
      // call up to the 60 s call timeout; cap it like every
      // other fan-out. A timeout is that section's error.
      withTimeoutOrNull(HOME_SECTION_TIMEOUT_MS) { block() }
        ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }

  /** The five parallel home-section fetches (see [getSourceHomeFeeds]). */
  private data class HomeSectionResults(
    val home: NetworkResult<AnimexHome>,
    val topRated: NetworkResult<AnimexItemsPage>,
    val schedule: NetworkResult<List<AnimexHomeItem>>,
    val airing: NetworkResult<AnimexItemsPage>,
    val completed: NetworkResult<AnimexItemsPage>,
  )

  override suspend fun browseAnime(
    sort: List<String>,
    status: String?,
    format: String?,
    seasonYear: Int?,
    season: String?,
    genre: String?,
    genres: List<String>?,
    genreNotIn: List<String>?,
    page: Int,
    forceRefresh: Boolean,
  ): NetworkResult<PagedAnimeResult> {
    // 1.0.10: Animex `/items`. `format`, `season` and `genreNotIn` have
    // NO source equivalent and are ignored server-side — the Browse UI
    // hides the format + season chips rather than faking them (see
    // DESIGN.md §2). `forceRefresh` is accepted for signature
    // compatibility; browse is fetched fresh on every call (no page
    // cache in the repository).
    val client = animexApiClient
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    // Animex has no popularity/trending sort: SCORE_DESC /
    // POPULARITY_DESC -> rating, START_DATE_DESC / TRENDING_DESC ->
    // latest (the closest server sorts). An unknown sort value falls
    // back to latest rather than failing the browse.
    val animexSort =
      when (sort.firstOrNull()) {
        "SCORE_DESC", "POPULARITY_DESC" -> AnimexItemsSort.RATING
        else -> AnimexItemsSort.LATEST
      }
    val airing =
      when (status) {
        "RELEASING" -> AnimexAiring.AIRING
        "FINISHED" -> AnimexAiring.ENDED
        else -> null
      }
    val includedGenres =
      ((genres.orEmpty()) + listOfNotNull(genre?.takeIf { it.isNotBlank() }))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    val excludedGenres =
      genreNotIn.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    // 1.0.81: a real multi-genre AND (or any exclusion) cannot be
    // served by one server page — the source takes a single
    // genre= (repeated params are last-wins, comma is OR; both
    // verified live 2026-12-07). Filtering one 20-item page
    // client-side emptied valid pairs whose intersection lives
    // deeper in the catalogue (Amin's vc81 bug), so these go
    // through the full intersection scan below.
    if (includedGenres.size > 1 || excludedGenres.isNotEmpty()) {
      return browseGenreIntersection(
        client = client,
        sort = animexSort,
        airing = airing,
        year = seasonYear,
        includedGenres = includedGenres,
        excludedGenres = excludedGenres,
        page = page,
        forceRefresh = forceRefresh,
      )
    }
    // 1.0.88: brief page cache (see browsePageCache) — section
    // pages revisited within the TTL answer instantly.
    val browseCacheKey =
      listOf(
        animexSort.param,
        airing?.param.orEmpty(),
        includedGenres.firstOrNull().orEmpty(),
        seasonYear?.toString().orEmpty(),
        page.toString(),
      ).joinToString("|")
    if (!forceRefresh) {
      freshCached(browsePageCache, browseCacheKey)?.let {
        return NetworkResult.Success(it)
      }
    }
    return when (
      val result =
        client.fetchItemsPage(
          sort = animexSort,
          airing = airing,
          genre = includedGenres.firstOrNull(),
          year = seasonYear,
          page = page,
        )
    ) {
      is NetworkResult.Success -> {
        val paged =
          PagedAnimeResult(
            items = result.data.items.map { it.toDomainAnime() },
            currentPage = page,
            lastPage = result.data.totalPages,
            hasNextPage = result.data.hasNextPage,
          )
        if (paged.items.isNotEmpty()) {
          storeCached(browsePageCache, browseCacheKey, paged)
        }
        NetworkResult.Success(paged)
      }
      is NetworkResult.Error -> result
    }
  }

  /**
   * 1.0.81: the multi-genre AND. Fetches page 1 (50 items, the
   * server maximum) of every selected genre, scans the remaining
   * pages of the SMALLEST genre in parallel batches, and keeps
   * the items carrying every included genre and none of the
   * excluded ones. With exclusions only, the base catalogue is
   * scanned the same way. The filtered list is cached per
   * criteria; pages of 20 are sliced from it, so a valid pair
   * returns its real intersection instead of whatever happened
   * to share page 1. A page that fails mid-scan contributes
   * nothing (the partial intersection is still real, just
   * shorter) and is not cached; only when every first page fails
   * is the result an error.
   */
  private suspend fun browseGenreIntersection(
    client: AnimexApiClient,
    sort: AnimexItemsSort,
    airing: AnimexAiring?,
    year: Int?,
    includedGenres: List<String>,
    excludedGenres: List<String>,
    page: Int,
    forceRefresh: Boolean,
  ): NetworkResult<PagedAnimeResult> {
    val cacheKey =
      listOf(
        sort.param,
        airing?.param.orEmpty(),
        year?.toString().orEmpty(),
        includedGenres.sorted().joinToString(","),
        excludedGenres.sorted().joinToString(","),
      )
        .joinToString("|")
    val cached =
      if (forceRefresh) null
      else synchronized(genreIntersectionCache) {
        genreIntersectionCache[cacheKey]
          ?.takeIf { System.currentTimeMillis() < it.first }
          ?.second
      }
    val filtered: List<Anime>
    if (cached != null) {
      filtered = cached
    } else {
      // Candidates to scan: each included genre, or the base
      // catalogue (null) when only exclusions are selected.
      val candidates: List<String?> =
        if (includedGenres.isEmpty()) listOf(null) else includedGenres
      val firstPages =
        coroutineScope {
          candidates
            .map { candidate ->
              async {
                candidate to
                  client.fetchItemsPage(
                    sort = sort,
                    airing = airing,
                    genre = candidate,
                    year = year,
                    page = 1,
                    perPage = GENRE_SCAN_PER_PAGE,
                  )
              }
            }
            .awaitAll()
        }
      val successes =
        firstPages.mapNotNull { (candidate, result) ->
          (result as? NetworkResult.Success)?.let { candidate to it.data }
        }
      if (successes.isEmpty()) {
        val firstError =
          firstPages.firstNotNullOfOrNull { (_, result) ->
            result as? NetworkResult.Error
          }
        return firstError
          ?: NetworkResult.Error(
            NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
          )
      }
      val (scanGenre, firstPage) =
        successes.minByOrNull { it.second.totalPages } ?: successes.first()
      val totalPages = firstPage.totalPages.coerceAtLeast(1)
      val scannedItems = ArrayList<AnimexHomeItem>(firstPage.items)
      var complete = true
      var nextPage = 2
      while (nextPage <= totalPages) {
        val batchEnd = minOf(nextPage + GENRE_SCAN_BATCH_PAGES - 1, totalPages)
        val batch =
          coroutineScope {
            (nextPage..batchEnd)
              .map { pageNumber ->
                async {
                  client.fetchItemsPage(
                    sort = sort,
                    airing = airing,
                    genre = scanGenre,
                    year = year,
                    page = pageNumber,
                    perPage = GENRE_SCAN_PER_PAGE,
                  )
                }
              }
              .awaitAll()
          }
        for (result in batch) {
          when (result) {
            is NetworkResult.Success -> scannedItems.addAll(result.data.items)
            is NetworkResult.Error -> complete = false
          }
        }
        nextPage = batchEnd + 1
      }
      filtered =
        scannedItems
          .distinctBy { it.id }
          .filter { item ->
            includedGenres.all { it in item.genres } &&
              excludedGenres.none { it in item.genres }
          }
          .map { it.toDomainAnime() }
      if (complete) {
        synchronized(genreIntersectionCache) {
          if (genreIntersectionCache.size >= MAX_GENRE_INTERSECTION_CACHE) {
            genreIntersectionCache.clear()
          }
          genreIntersectionCache[cacheKey] =
            System.currentTimeMillis() + HOME_FEEDS_CACHE_TTL_MS to filtered
        }
      }
    }
    val pageSize = GENRE_INTERSECTION_PAGE_SIZE
    val fromIndex = (page.coerceAtLeast(1) - 1) * pageSize
    val pageItems =
      if (fromIndex >= filtered.size) emptyList()
      else filtered.subList(fromIndex, minOf(fromIndex + pageSize, filtered.size))
    val lastPage =
      if (filtered.isEmpty()) page.coerceAtLeast(1)
      else (filtered.size + pageSize - 1) / pageSize
    return NetworkResult.Success(
      PagedAnimeResult(
        items = pageItems,
        currentPage = page,
        lastPage = lastPage,
        hasNextPage = fromIndex + pageSize < filtered.size,
      )
    )
  }

  override suspend fun searchAnime(
    query: String,
    genre: String?,
    genres: List<String>?,
    format: String?,
    status: String?,
    seasonYear: Int?,
    sort: List<String>?,
    page: Int,
    forceRefresh: Boolean,
  ): NetworkResult<PagedAnimeResult> {
    val trimmedQuery = query.trim()
    // Sources cannot search without a query text; filter-only browsing
    // is browseAnime's job. An empty query is an empty page, not an
    // error — the caller asked for nothing.
    if (trimmedQuery.isEmpty()) {
      return NetworkResult.Success(
        PagedAnimeResult(
          items = emptyList(),
          currentPage = page,
          lastPage = page,
          hasNextPage = false,
        )
      )
    }
    if (filmjooApiClient == null && animexApiClient == null && bolbolJanClient == null) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    }
    // 1.0.88: brief merged-result cache — backspacing to a
    // query already searched in this session answers instantly
    // instead of re-running the three sources.
    val includedGenres =
      (genres.orEmpty() + listOfNotNull(genre?.takeIf { it.isNotBlank() }))
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val searchCacheKey =
      trimmedQuery.lowercase() + "|" + (seasonYear?.toString() ?: "") +
        "|" + includedGenres.map(::normalizeGenreName).sorted().joinToString(",")
    if (!forceRefresh) {
      freshCached(searchResultCache, searchCacheKey)?.let { cached ->
        return NetworkResult.Success(
          PagedAnimeResult(
            items = cached,
            currentPage = page,
            lastPage = page,
            hasNextPage = false,
          ),
        )
      }
    }
    // 1.0.6: each source is time-boxed — without a cap, a stuck source
    // (Bolbol Jan's first call downloads + parses a 28 MB index) held
    // the whole search up to the client's 60 s call timeout. A timeout
    // counts exactly like any other failure: "that source contributed
    // nothing" (null below).
    val (filmjooHits, animexHits, bolbolHits) = coroutineScope {
      val filmjoo =
        async {
          withTimeoutOrNull(SOURCE_SEARCH_TIMEOUT_MS) { searchFilmjoo(trimmedQuery) }
        }
      val animex =
        async {
          withTimeoutOrNull(SOURCE_SEARCH_TIMEOUT_MS) { searchAnimex(trimmedQuery) }
        }
      val bolbol =
        async {
          // Bolbol Jan's first search downloads the 28 MB index, so it
          // gets the longer cap; later searches hit the disk cache.
          withTimeoutOrNull(BOLBOL_SEARCH_TIMEOUT_MS) { searchBolbol(trimmedQuery) }
        }
      val filmjooHits = filmjoo.await()
      val animexHits = animex.await()
      // 1.0.11: Bolbol Jan must not block the fast sources. Its first
      // search can take the full 15 s cap (cold 28 MB index download)
      // while Filmjoo/Animex already answered — so after the fast
      // sources finish, Bolbol Jan gets a short grace and then this
      // search goes on without it (its index download is abandoned for
      // this search and restarts on the next one; on a warm disk cache
      // it answers in under a second and always lands inside the
      // grace). A timeout counts exactly like any other failure: "that
      // source contributed nothing" (null below).
      val bolbolHits = withTimeoutOrNull(BOLBOL_SEARCH_GRACE_MS) { bolbol.await() }
      Triple(filmjooHits, animexHits, bolbolHits)
    }
    if (filmjooHits == null && animexHits == null && bolbolHits == null) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    }
    // Canonical order is the priority order: Filmjoo first, then Animex,
    // then Bolbol Jan (see mergeSearchHits).
    val merged =
      mergeSearchHits(
        filmjooHits.orEmpty(),
        animexHits.orEmpty(),
        bolbolHits.orEmpty(),
      )
    // 1.0.11: relevance re-rank. The merge keeps source-priority order
    // (all Filmjoo, then Animex, then Bolbol Jan), so a poor Filmjoo
    // match outranked an exact Animex match. Re-rank by the best
    // normalized-title score of each hit's own titles (exact 1.0 /
    // contains 0.9 / all-tokens 0.85 / fuzzy); sortedByDescending is
    // stable, so equal scores keep the priority order. No extra I/O:
    // Anime.titleCandidates is a pure computed property.
    val normalizedQuery = TitleNormalizer.normalizeSearchText(trimmedQuery)
    val ranked =
      merged.sortedByDescending { anime ->
        anime.titleCandidates.maxOfOrNull { candidate ->
          TitleNormalizer.scoreNormalized(
            normalizedQuery,
            TitleNormalizer.normalizeSearchText(candidate),
            trimmedQuery,
            candidate,
          )
        }
          ?: 0.0
      }
    // fix215: genres = hard AND after ranking; unknown dropped.
    val yearFiltered =
      if (seasonYear == null) ranked
      else ranked.filter { anime ->
        SourceIds.kindOf(anime.id) != SourceIds.SourceKind.ANIMEX ||
          anime.seasonYear == seasonYear
      }
    val filtered =
      if (includedGenres.isEmpty()) yearFiltered
      else {
        val selectedNorms = includedGenres.map(::normalizeGenreName).toSet()
        enrichSearchGenres(yearFiltered, animexHits.orEmpty())
          .filter { anime ->
            val norms = anime.genres.map(::normalizeGenreName).toSet()
            selectedNorms.all { it in norms }
          }
      }
    if (filtered.isNotEmpty()) {
      storeCached(searchResultCache, searchCacheKey, filtered)
    }
    // Page > 1 repeats the same merge (sources are cheap; dedupe within
    // the page only). hasNextPage stays false: there is no server
    // pagination to advance — a second page would return the same hits.
    return NetworkResult.Success(
      PagedAnimeResult(
        items = filtered,
        currentPage = page,
        lastPage = page,
        hasNextPage = false,
      )
    )
  }

  /**
   * 1.0.10: multi-source search merge. The three sources are searched in
   * parallel by the caller and their hits are merged into ONE list,
   * deduped by normalized title ([TitleNormalizer.isDuplicate]) — never
   * grouped source-by-source and with no source name anywhere in the
   * result. Priority Filmjoo > Animex > Bolbol Jan: the first source's
   * hit is the canonical entry and the losers' titles join its synonyms.
   *
   * Never throws (except parent cancellation, which propagates): every
   * source failure degrades to "that source contributed nothing" (null).
   */
  private fun mergeSearchHits(vararg sourcesInPriorityOrder: List<Anime>): List<Anime> {
    val canonical = mutableListOf<Anime>()
    for (hit in sourcesInPriorityOrder.flatMap { it }) {
      val existingIndex =
        canonical.indexOfFirst { kept ->
          kept.titleCandidates.any { keptTitle ->
            hit.titleCandidates.any { hitTitle ->
              TitleNormalizer.isDuplicate(keptTitle, hitTitle)
            }
          }
        }
      if (existingIndex >= 0) {
        val kept = canonical[existingIndex]
        val mergedSynonyms =
          (kept.synonyms + hit.titleCandidates)
            .distinct()
            .filter { it.isNotBlank() }
            .filter { it != kept.romajiTitle && it != kept.englishTitle && it != kept.displayTitle }
        canonical[existingIndex] =
          kept.copy(
            synonyms = mergedSynonyms,
            genres = (kept.genres + hit.genres)
              .map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
          )
      } else {
        canonical.add(hit)
      }
    }
    return canonical
  }

  /**
   * Filmjoo search: every hit needs its mediaId (details cannot open
   * without it), fetched per hit in parallel with a short timeout; hits
   * without a mediaId are dropped. Null = the source failed (search or
   * every mediaId fetch failed); an empty list = the source answered
   * with no hits.
   */
  private suspend fun searchFilmjoo(query: String): List<Anime>? {
    val client = filmjooApiClient ?: return null
    val hits =
      try {
        client.search(query)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        return null
      }.take(MAX_SEARCH_HITS_PER_SOURCE)
    if (hits.isEmpty()) return emptyList()
    return coroutineScope {
      hits
        .map { hit ->
          async {
            val mediaId =
              withTimeoutOrNull(FILMJO0_MEDIA_ID_TIMEOUT_MS) {
                try {
                  client.fetchMediaId(hit.slug)
                } catch (e: CancellationException) {
                  throw e
                } catch (_: Exception) {
                  null
                }
              } ?: return@async null
            synchronized(filmjooHitCache) {
              if (filmjooHitCache.size >= MAX_FILMJO0_CACHED_HITS) filmjooHitCache.clear()
              filmjooHitCache[mediaId] = hit
            }
            // 1.0.11: persist the slug now, while it is known — after
            // a process restart the hit cache is empty and this saved
            // slug is what lets details recover the title (see
            // filmjooDetailsFromSlug). Best-effort; never fails the search.
            saveFilmjooSlug(hit, mediaId)
            filmjooSearchResultToAnime(hit, mediaId)
          }
        }
        .awaitAll()
        .filterNotNull()
    }
  }

  /** Animex search: hits already carry their item id — no extra fetch. */
  private suspend fun searchAnimex(query: String): List<Anime>? {
    val client = animexApiClient ?: return null
    val hits =
      try {
        client.search(query)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        return null
      }.take(MAX_SEARCH_HITS_PER_SOURCE)
    return hits.map { result ->
      val display = result.titleFa.takeIf { it.isNotBlank() } ?: result.title
      Anime(
        id = SourceIds.animexDomainId(result.id),
        romajiTitle = result.title,
        englishTitle = result.title.takeIf { it.isNotBlank() },
        displayTitle = display,
        synonyms = listOf(result.titleFa).filter { it.isNotBlank() && it != result.title },
        // The search model carries no genres and no airing status
        // (sub_status is the subtitle status, not airing) — both stay
        // unknown rather than guessed.
        episodesCount = result.episodesAired,
        seasonYear = result.year,
        coverImageUrl = result.poster,
      )
    }
  }

  /** Bolbol Jan search over the downloaded index (best-match first). */
  private suspend fun searchBolbol(query: String): List<Anime>? {
    val client = bolbolJanClient ?: return null
    val hits =
      try {
        client.searchIndex(query)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        return null
      }.take(MAX_SEARCH_HITS_PER_SOURCE)
    return hits.mapNotNull { entry ->
      // postId is a Long in the index; the id scheme only fits post ids
      // below 1_000_000 — anything larger cannot be encoded and is
      // dropped rather than truncated into a colliding id.
      val postId = entry.postId
      if (postId < 1 || postId > 999_999) return@mapNotNull null
      val display = entry.faTitle.takeIf { it.isNotBlank() } ?: entry.title
      Anime(
        id = SourceIds.bolbolDomainId(postId.toInt()),
        romajiTitle = entry.title.takeIf { it.isNotBlank() } ?: display,
        englishTitle = entry.title.takeIf { it.isNotBlank() },
        displayTitle = display,
        synonyms =
          listOf(entry.faTitle, entry.normalizedTitle)
            .filter { it.isNotBlank() && it != entry.title && it != display },
        // fix215: carry index genres.
        genres = entry.genres,
      )
    }
  }

  /** Maps one Filmjoo search hit to a domain [Anime] with its source id. */
  private fun filmjooSearchResultToAnime(
    hit: FilmjooSearchResult,
    mediaId: Int,
  ): Anime {
    val display = hit.titleFa.takeIf { it.isNotBlank() } ?: hit.titleEn
    return Anime(
      id = SourceIds.filmjooDomainId(mediaId),
      romajiTitle = hit.titleEn.takeIf { it.isNotBlank() } ?: display,
      englishTitle = hit.titleEn.takeIf { it.isNotBlank() },
      displayTitle = display,
      synonyms = listOf(hit.titleFa).filter { it.isNotBlank() && it != hit.titleEn },
      description = hit.synopsis,
      // 1.0.6 (#8): a missing rating_mal stays null (unknown) — the
      // client parses it with a presence check, and this mapping
      // preserves the null instead of turning it into a 0 score.
      averageScore = hit.ratingMal?.let { (it * 10).toInt().coerceIn(0, 100) },
      // The search model carries no year, genres or airing status —
      // all stay unknown rather than guessed.
      coverImageUrl = hit.posterUrl,
    )
  }

  override suspend fun probeAdultReachability(): Boolean =
    adultResolver?.probeReachability() ?: false

  /**
   * 1.0.46: one-line merge summary for the diagnostics log — per-side
   * item counts, or the failure class when a side failed. This is the
   * line that explains why a home row is empty.
   */
  private fun adultFeedsSummary(
    hanimeResult: NetworkResult<com.example.data.remote.adult.AdultFeeds>,
    sexVideoResult: NetworkResult<com.example.data.remote.adult.SexVideoHomeFeeds>,
    animationResult: NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>,
  ): String {
    val hanime =
      (hanimeResult as? NetworkResult.Success)?.data?.let {
        "OK trending=${it.trending.size} newest=${it.newest.size}"
      } ?: "FAIL err=${(hanimeResult as? NetworkResult.Error)?.failure?.let { it::class.simpleName } ?: "?"}"
    val sexVideo =
      (sexVideoResult as? NetworkResult.Success)?.data?.let {
        "OK trending=${it.trending.size} newest=${it.newest.size} " +
          "full=${it.fullVideo.size} brazzers=${it.brazzers.size}"
      } ?: "FAIL err=${(sexVideoResult as? NetworkResult.Error)?.failure?.let { it::class.simpleName } ?: "?"}"
    val animation =
      (animationResult as? NetworkResult.Success)?.data?.let {
        "OK n=${it.items.size}"
      } ?: "FAIL err=${(animationResult as? NetworkResult.Error)?.failure?.let { it::class.simpleName } ?: "?"}"
    return "hanime=$hanime sexVideo=$sexVideo animation=$animation"
  }

  /** Merge the three home sides; a null side is still pending. */
  private fun adultHomeFeeds(
    hanimeResult: NetworkResult<com.example.data.remote.adult.AdultFeeds>?,
    sexVideoResult: NetworkResult<com.example.data.remote.adult.SexVideoHomeFeeds>?,
    animationResult: NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>?,
  ): AdultHomeFeeds {
    val hanimeFeeds =
      (hanimeResult as? NetworkResult.Success)?.data
    val sexVideoFeeds =
      (sexVideoResult as? NetworkResult.Success)?.data
    val animationFeeds =
      (animationResult as? NetworkResult.Success)?.data
    return AdultHomeFeeds(
      trending = hanimeFeeds?.trending ?: emptyList(),
      newest = hanimeFeeds?.newest ?: emptyList(),
      sexVideoTrending = sexVideoFeeds?.trending ?: emptyList(),
      sexVideoNewest = sexVideoFeeds?.newest ?: emptyList(),
      sexVideoFullVideo = sexVideoFeeds?.fullVideo ?: emptyList(),
      sexVideoBrazzers = sexVideoFeeds?.brazzers ?: emptyList(),
      // 1.0.43: surface the per-side failure — the UI shows a
      // retry state for the failed side instead of hiding rows.
      // A pending (null) side is not failed yet.
      hanimeFailed = hanimeResult is NetworkResult.Error,
      sexVideoFailed = sexVideoResult is NetworkResult.Error,
      animation = animationFeeds?.items ?: emptyList(),
      animationFailed = animationResult is NetworkResult.Error,
    )
  }

  override suspend fun getAdultFeeds(
    forceRefresh: Boolean,
    onPartial: ((AdultHomeFeeds) -> Unit)?,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ): NetworkResult<AdultHomeFeeds> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    // 1.0.35: the Hanime feeds and the sex-video feeds load in
    // parallel and merge here. Each side fails independently: a
    // sex-video failure leaves the hentai rows intact (and vice
    // versa) — only a failure on BOTH sides is an error.
    // 1.0.88: partial snapshots stream to the UI as each side
    // lands; the animation fan-out no longer gates the rest.
    // Staged loading goes one level deeper now: the sex-video
    // and animation sides also stream a snapshot each time
    // one of THEIR sources lands, so the home rows fill in
    // source by source instead of side by side.
    var hanimeResult:
      NetworkResult<com.example.data.remote.adult.AdultFeeds>? = null
    var sexVideoResult:
      NetworkResult<com.example.data.remote.adult.SexVideoHomeFeeds>? =
      null
    var animationResult:
      NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>? =
      null
    val emitLock = Any()
    fun emitPartial(update: () -> Unit) {
      synchronized(emitLock) {
        update()
        onPartial?.invoke(
          adultHomeFeeds(hanimeResult, sexVideoResult, animationResult),
        )
      }
    }
    coroutineScope {
      val hanimeDeferred =
        async {
          resolver.fetchFeeds(forceRefresh).also { result ->
            emitPartial { hanimeResult = result }
          }
        }
      val sexVideoDeferred =
        async {
          resolver.fetchSexVideoFeeds(
            forceRefresh,
            onPartial = { partial ->
              emitPartial {
                sexVideoResult = NetworkResult.Success(partial)
              }
            },
            onTitlesUpdated = onTitlesUpdated,
          ).also { result ->
            emitPartial { sexVideoResult = result }
          }
        }
      val animationDeferred =
        async {
          resolver.fetchAnimationFeedPage(
            1,
            forceRefresh,
            onPartial = { items ->
              emitPartial {
                animationResult =
                  NetworkResult.Success(
                    com.example.data.remote.adult.SexVideoFeedPage(
                      items = items,
                      hasMore = true,
                    ),
                  )
              }
            },
            onTitlesUpdated = onTitlesUpdated,
          ).also { result ->
            emitPartial { animationResult = result }
          }
        }
      hanimeDeferred.await()
      sexVideoDeferred.await()
      animationDeferred.await()
    }
    val hanimeFinal = hanimeResult
    val sexVideoFinal = sexVideoResult
    val animationFinal = animationResult
    if (
      hanimeFinal == null ||
        sexVideoFinal == null ||
        animationFinal == null
    ) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    }
    DiagLogger.log(
      "FEED",
      "merge kind=home ${adultFeedsSummary(hanimeFinal, sexVideoFinal, animationFinal)}",
    )
    if (hanimeFinal is NetworkResult.Error &&
      sexVideoFinal is NetworkResult.Error &&
      animationFinal is NetworkResult.Error
    ) {
      return NetworkResult.Error(hanimeFinal.failure)
    }
    return NetworkResult.Success(
      adultHomeFeeds(hanimeFinal, sexVideoFinal, animationFinal),
    )
  }

  override suspend fun getAdultSectionFeeds(
    forceRefresh: Boolean,
  ): NetworkResult<AdultHomeFeeds> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    // 1.0.88: the only callers are the hentai trending/newest
    // section pages, which slice the full Hanime lists. This
    // used to also fetch the sex-video feeds (16 requests) and
    // the animation page (9 sources) and wait for all of them
    // before showing a hentai list — 25 wasted requests gating
    // the page. Hanime only now; the other rows stay empty in
    // the returned shape, exactly as the section pages expect.
    val hanimeResult = resolver.fetchFullFeeds(forceRefresh)
    DiagLogger.log(
      "FEED",
      "merge kind=section hanime=" +
        when (hanimeResult) {
          is NetworkResult.Success ->
            "OK trending=${hanimeResult.data.trending.size} " +
              "newest=${hanimeResult.data.newest.size}"
          is NetworkResult.Error ->
            "FAIL err=${hanimeResult.failure::class.simpleName}"
        },
    )
    return when (hanimeResult) {
      is NetworkResult.Success ->
        NetworkResult.Success(
          AdultHomeFeeds(
            trending = hanimeResult.data.trending,
            newest = hanimeResult.data.newest,
          ),
        )
      is NetworkResult.Error -> NetworkResult.Error(hanimeResult.failure)
    }
  }

  override suspend fun searchSexVideoCatalog(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    sources: Set<com.example.data.remote.adult.SexVideoSource>,
    channels: Set<com.example.data.remote.adult.AdultChannelOption>,
    onPartial: ((List<Anime>) -> Unit)?,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoSearchOutcome> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.searchSexVideo(
      query = query,
      genres = genres,
      countries = countries,
      sources = sources,
      channels = channels,
      onPartial =
        if (onPartial == null) {
          null
        } else {
          { partial -> onPartial(partial.results) }
        },
      onTitlesUpdated = onTitlesUpdated,
      forceRefresh = forceRefresh,
    )
  }

  override suspend fun searchSexVideoCatalogPage(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    page: Int,
    sources: Set<com.example.data.remote.adult.SexVideoSource>,
    channels: Set<com.example.data.remote.adult.AdultChannelOption>,
    onPartial: ((List<Anime>) -> Unit)?,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoSearchOutcome> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.searchSexVideoPage(
      query = query,
      genres = genres,
      countries = countries,
      page = page,
      sources = sources,
      channels = channels,
      onPartial =
        if (onPartial == null) {
          null
        } else {
          { partial -> onPartial(partial.results) }
        },
      onTitlesUpdated = onTitlesUpdated,
      forceRefresh = forceRefresh,
    )
  }

  override suspend fun getSexVideoFeedPage(
    trending: Boolean,
    page: Int,
    onPartial: ((List<Anime>) -> Unit)?,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.fetchSexVideoFeedPage(
      trending = trending,
      page = page,
      forceRefresh = forceRefresh,
      onPartial =
        if (onPartial == null) {
          null
        } else {
          { partial -> onPartial(partial.items) }
        },
      onTitlesUpdated = onTitlesUpdated,
    )
  }

  override suspend fun getSexVideoFullVideoFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.fetchFullVideoFeedPage(
      page = page,
      onTitlesUpdated = onTitlesUpdated,
      forceRefresh = forceRefresh,
    )
  }

  override suspend fun getSexVideoBrazzersFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.fetchBrazzersFeedPage(
      page = page,
      onTitlesUpdated = onTitlesUpdated,
      forceRefresh = forceRefresh,
    )
  }

  override suspend fun getAnimationFeedPage(
    page: Int,
    onPartial: ((List<Anime>) -> Unit)?,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.fetchAnimationFeedPage(
      page = page,
      forceRefresh = forceRefresh,
      onPartial = onPartial,
      onTitlesUpdated = onTitlesUpdated,
    )
  }

  override suspend fun searchAnimationCatalog(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    channels: Set<com.example.data.remote.adult.AdultChannelOption>,
    onPartial: ((List<Anime>) -> Unit)?,
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.SexVideoSearchOutcome> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.searchAnimation(
      query = query,
      selected = selected,
      page = page,
      channels = channels,
      onPartial = onPartial,
      onTitlesUpdated = onTitlesUpdated,
      forceRefresh = forceRefresh,
    )
  }

  override fun popularAnimationVocabulary(): List<AnimationVocabularyOption> =
    adultResolver?.popularAnimationVocabulary()
      ?: AnimationVocabulary.popularOptions

  override suspend fun searchAnimationVocabulary(
    query: String,
  ): List<AnimationVocabularyOption> =
    adultResolver?.searchAnimationVocabulary(query)
      ?: AnimationVocabulary.search(
        AnimationVocabulary.popularOptions,
        query,
      )

  override suspend fun suggestAnimationVocabulary(
    query: String,
  ): List<AnimationVocabularyOption> =
    adultResolver?.suggestAnimationVocabulary(query) ?: emptyList()

  override suspend fun sexVideoChannelVocabulary():
    List<com.example.data.remote.adult.AdultChannelOption> =
    adultResolver?.sexVideoChannelVocabulary() ?: emptyList()

  override suspend fun animationChannelVocabulary():
    List<com.example.data.remote.adult.AdultChannelOption> =
    adultResolver?.animationChannelVocabulary() ?: emptyList()

  override suspend fun suggestSexVideoChannels(
    query: String,
    onPart: ((
      List<com.example.data.remote.adult.AdultChannelOption>
    ) -> Unit)?,
  ): List<com.example.data.remote.adult.AdultChannelOption> =
    adultResolver?.suggestSexVideoChannels(query, onPart)
      ?: emptyList()

  override suspend fun suggestAnimationChannels(
    query: String,
    onPart: ((
      List<com.example.data.remote.adult.AdultChannelOption>
    ) -> Unit)?,
  ): List<com.example.data.remote.adult.AdultChannelOption> =
    adultResolver?.suggestAnimationChannels(query, onPart)
      ?: emptyList()

  override suspend fun hentaiStudioVocabulary():
    List<com.example.data.remote.adult.AdultChannelOption> =
    adultResolver?.hentaiStudioVocabulary() ?: emptyList()

  override suspend fun searchAdultCatalog(
    query: String,
    genres: Set<String>,
    brands: Set<String>,
    studios: Set<String>,
    forceRefresh: Boolean,
  ): NetworkResult<com.example.data.remote.adult.AdultSearchOutcome> {
    val resolver = adultResolver
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    return resolver.searchCatalog(
      query = query,
      genres = genres,
      brands = brands,
      studios = studios,
      forceRefresh = forceRefresh,
    )
  }

  override suspend fun searchHentaiFallbacks(
    query: String,
    hanimeResults: List<Anime>,
  ): List<Anime> {
    val resolver = adultResolver ?: return emptyList()
    return resolver.searchFallbackRows(query = query, hanimeResults = hanimeResults)
  }

  override suspend fun getAnimeDetails(
    animeId: Int,
    forceRefresh: Boolean,
  ): NetworkResult<Anime> {
    // 1.0.10: dispatch on the id's source. `forceRefresh` is accepted
    // for signature compatibility; details are fetched fresh on every
    // call (no per-item cache in the repository).
    return when (SourceIds.kindOf(animeId)) {
      SourceIds.SourceKind.FILMJOO -> filmjooDetails(animeId)
      SourceIds.SourceKind.ANIMEX ->
        animexDetails(
          SourceIds.animexId(animeId)
            ?: return NetworkResult.Error(NetworkFailure.NotFound())
        )
      SourceIds.SourceKind.BOLBOL_JAN -> bolbolDetails(animeId)
      SourceIds.SourceKind.HANIME ->
        adultResolver?.fetchDetails(animeId)
          ?: NetworkResult.Error(NetworkFailure.NotFound())
      // 1.0.59: a hentai fallback id (minted by the multi-source
      // search) opens from the fallback registry, same resolver.
      SourceIds.SourceKind.HENTAI_FALLBACK,
      SourceIds.SourceKind.ANIMATION ->
        adultResolver?.fetchDetails(animeId)
          ?: NetworkResult.Error(NetworkFailure.NotFound())
      SourceIds.SourceKind.SEXVIDEO ->
        adultResolver?.fetchSexVideoDetails(animeId)
          ?: NetworkResult.Error(NetworkFailure.NotFound())
      SourceIds.SourceKind.LEGACY_ANILIST -> legacyDetails(animeId)
      null -> NetworkResult.Error(NetworkFailure.NotFound())
    }
  }

  override suspend fun borrowSexVideoPoster(animeId: Int): String? {
    // 1.0.48: details-page only; non-sex-video ids have no poster
    // to borrow and return null without touching any source.
    if (SourceIds.kindOf(animeId) != SourceIds.SourceKind.SEXVIDEO) return null
    return adultResolver?.borrowSexVideoPoster(animeId)
  }

  override suspend fun enrichSexVideoDetails(animeId: Int): Anime? {
    // fix209 workB: details-page only, sex videos only.
    if (SourceIds.kindOf(animeId) != SourceIds.SourceKind.SEXVIDEO) return null
    return adultResolver?.enrichSexVideoDetails(animeId)
  }

  /**
   * fix212/fix213: episode union across the normal sources.
   * Details are single-source by id (home/browse ids are
   * Animex), so a newest episode only another source has
   * never got a row — resolve already races every source.
   * Runs AFTER details emitted, never delays them: sources
   * in parallel, best-effort, [onPartial] fires with a
   * growing snapshot as each answers. Identity must pass
   * [TitleMatcher] (0.80 + token/season) and the year when
   * both sides know it. Union by (season, episode), main
   * metadata wins, nothing removed; null if nothing added.
   * fix213: AniVault joins as a proven-episode probe (watch
   * success only, strict identity + year, capped,
   * single-season lists only); Filmjoo searched raw, only
   * the matched hit's mediaId fetched, queries ordered per
   * source script; existence entries count, aired count
   * fills a small gap; empty fetches fall through to the
   * next hit/query; next season asked too; nothing-added
   * cached only briefly.
   */
  override suspend fun enrichNormalEpisodes(
    anime: Anime,
    onPartial: ((Anime) -> Unit)?,
  ): Anime? {
    val kind = SourceIds.kindOf(anime.id)
    if (kind != SourceIds.SourceKind.FILMJOO &&
      kind != SourceIds.SourceKind.ANIMEX &&
      kind != SourceIds.SourceKind.BOLBOL_JAN
    ) {
      return null
    }
    val maxKey =
      anime.episodes.maxWithOrNull(
        compareBy<Episode> { it.seasonNumber ?: 1 }
          .thenBy { it.episodeNumber },
      )?.let { (it.seasonNumber ?: 1).toString() + ":" + it.episodeNumber }
        ?: "none"
    val cacheKey = anime.id.toString() + "|" + maxKey + "|" +
      anime.episodes.size
    synchronized(enrichEpisodesCache) {
      enrichEpisodesCache[cacheKey]
        ?.takeIf { System.currentTimeMillis() < it.first }
        ?.let { return it.second }
    }
    val candidates =
      (titleCandidatesFor(anime) + anime.displayTitle)
        .filter { it.isNotBlank() }
        .distinct()
    if (candidates.isEmpty()) return null
    val mainSeasons =
      anime.episodes.map { it.seasonNumber ?: 1 }
        .distinct().sorted()
    // Filmjoo seasons: the list's own plus the next one
    // (new-season episode 1); clamped answers are filtered
    // by season number in filmjooUnionEpisodes.
    val filmjooSeasons =
      (mainSeasons.ifEmpty { listOf(1) } +
        listOf((mainSeasons.maxOrNull() ?: 1) + 1))
        .distinct().filter { it in 1..MAX_FILMJO0_SEASONS }
    val merged = LinkedHashMap<Pair<Int, Int>, Episode>()
    anime.episodes.forEach { episode ->
      merged.putIfAbsent(
        (episode.seasonNumber ?: 1) to episode.episodeNumber,
        episode,
      )
    }
    val mainCount = merged.size
    val mergedLock = Any()

    fun snapshotLocked(): Anime {
      val episodes =
        merged.values.sortedWith(
          compareBy<Episode> { it.seasonNumber ?: 1 }
            .thenBy { it.episodeNumber },
        )
      return anime.copy(
        episodes = episodes,
        episodesCount =
          maxOf(anime.episodesCount ?: 0, episodes.size)
            .takeIf { it > 0 },
      )
    }

    // Merge one source's episodes; emit only on growth.
    fun mergeAndEmit(episodes: List<Episode>) {
      if (episodes.isEmpty()) return
      val snapshot =
        synchronized(mergedLock) {
          val before = merged.size
          episodes.forEach { episode ->
            if (episode.episodeNumber > 0) {
              merged.putIfAbsent(
                (episode.seasonNumber ?: 1) to episode.episodeNumber,
                episode,
              )
            }
          }
          if (merged.size == before) null else snapshotLocked()
        }
      if (snapshot != null) onPartial?.invoke(snapshot)
    }

    // Highest gap-free episode of [season] from [start]:
    // AniVault probes after this (fast sources' rows are
    // skipped, a gap is still probed).
    fun contiguousAfter(season: Int, start: Int): Int =
      synchronized(mergedLock) {
        var current = start
        while (merged.containsKey(season to (current + 1))) {
          current++
        }
        current
      }

    coroutineScope {
      val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
      val filmjoo = filmjooApiClient
      if (kind != SourceIds.SourceKind.FILMJOO && filmjoo != null) {
        jobs += async {
          mergeAndEmit(
            enrichFrom(
              queries = enrichQueries(candidates, persianFirst = true),
              candidates = candidates,
              anime = anime,
              timeoutMs = FILMJOO_ENRICH_TIMEOUT_MS,
              search = { query ->
                filmjoo.search(query)
                  .take(MAX_SEARCH_HITS_PER_SOURCE)
              },
              titles = { hit -> listOf(hit.titleEn, hit.titleFa) },
              year = { null },
              episodes = { hit ->
                filmjooUnionEpisodes(hit, anime.id, filmjooSeasons)
              },
            )
          )
        }
      }
      if (kind != SourceIds.SourceKind.ANIMEX &&
        animexApiClient != null
      ) {
        jobs += async {
          mergeAndEmit(
            enrichFrom(
              queries = enrichQueries(candidates, persianFirst = false),
              candidates = candidates,
              anime = anime,
              timeoutMs = ENRICH_SOURCE_TIMEOUT_MS,
              search = { query -> searchAnimex(query).orEmpty() },
              titles = { hit -> hit.titleCandidates + hit.displayTitle },
              year = { hit -> hit.seasonYear },
              episodes = { hit -> animexUnionEpisodes(hit, anime.id) },
            )
          )
        }
      }
      if (kind != SourceIds.SourceKind.BOLBOL_JAN &&
        bolbolJanClient?.isIndexReady() == true
      ) {
        jobs += async {
          mergeAndEmit(
            enrichFrom(
              queries = enrichQueries(candidates, persianFirst = true),
              candidates = candidates,
              anime = anime,
              timeoutMs = ENRICH_SOURCE_TIMEOUT_MS,
              search = { query -> searchBolbol(query).orEmpty() },
              titles = { hit -> hit.titleCandidates + hit.displayTitle },
              year = { hit -> hit.seasonYear },
              episodes = { hit -> bolbolUnionEpisodes(hit, anime.id) },
            )
          )
        }
      }
      // AniVault probe: single-season lists only.
      val aniVault = aniVaultApiClient
      val singleSeason = mainSeasons.singleOrNull()
      val lastEpisode =
        anime.episodes
          .filter { (it.seasonNumber ?: 1) == singleSeason }
          .maxOfOrNull { it.episodeNumber }
      if (aniVault != null && singleSeason != null &&
        lastEpisode != null && lastEpisode > 0
      ) {
        jobs += async {
          withTimeoutOrNull(ANIVAULT_ENRICH_TIMEOUT_MS) {
            try {
              aniVault.probeEpisodesAfter(
                titleCandidates = candidates,
                seasonYear = anime.seasonYear,
                searchQueries =
                  enrichQueries(candidates, persianFirst = false),
                afterEpisode = {
                  contiguousAfter(singleSeason, lastEpisode)
                },
                maxProbe = ANIVAULT_MAX_PROBE,
                onProven = { episodeNumber ->
                  mergeAndEmit(
                    listOf(
                      Episode(
                        animeId = anime.id,
                        episodeNumber = episodeNumber,
                        title = "",
                        seasonNumber = singleSeason,
                      )
                    )
                  )
                },
              )
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              // Best-effort: AniVault failing adds nothing.
            }
          }
          Unit
        }
      }
      jobs.awaitAll()
    }
    val result =
      synchronized(mergedLock) {
        if (merged.size == mainCount) null else snapshotLocked()
      }
    synchronized(enrichEpisodesCache) {
      if (enrichEpisodesCache.size >= MAX_CACHED_PAGES) {
        enrichEpisodesCache.clear()
      }
      // fix213: positive union cached 5 min; nothing-added
      // (maybe just a timeout) only briefly, so reopening
      // retries instead of replaying the failure.
      val ttl =
        if (result != null) {
          HOME_FEEDS_CACHE_TTL_MS
        } else {
          ENRICH_NEGATIVE_CACHE_TTL_MS
        }
      enrichEpisodesCache[cacheKey] =
        System.currentTimeMillis() + ttl to result
    }
    return result
  }

  /**
   * fix213: search strings for one union source, best first:
   * its filing script first (Persian Filmjoo/Bolbol, Latin
   * Animex/AniVault), plus short colon-prefix variants.
   * Identity is proven against the full candidates only.
   */
  private fun enrichQueries(
    candidates: List<String>,
    persianFirst: Boolean,
  ): List<String> {
    fun isPersianScript(title: String): Boolean =
      title.any { it.code in 0x0600..0x06FF }
    val ordered =
      candidates.sortedByDescending {
        isPersianScript(it) == persianFirst
      }
    return buildList {
      ordered.forEach { title ->
        add(title)
        val prefix = title.substringBefore(':').trim()
        if (prefix.length >= 3 && prefix != title) add(prefix)
      }
    }.distinct().take(MAX_ENRICH_QUERIES)
  }

  /**
   * fix212/fix213: one other source's episodes, or empty.
   * Strict-matched hits tried best-first; an empty episode
   * fetch falls through to the next hit/query. Capped and
   * failure-isolated.
   */
  private suspend fun <T> enrichFrom(
    queries: List<String>,
    candidates: List<String>,
    anime: Anime,
    timeoutMs: Long,
    search: suspend (String) -> List<T>,
    titles: (T) -> List<String>,
    year: (T) -> Int?,
    episodes: suspend (T) -> List<Episode>,
  ): List<Episode> =
    withTimeoutOrNull(timeoutMs) {
      for (query in queries) {
        val hits =
          try {
            search(query)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            continue
          }
        val matched =
          hits
            .mapNotNull { hit ->
              val hitYear = year(hit)
              if (anime.seasonYear != null && hitYear != null &&
                anime.seasonYear != hitYear
              ) {
                return@mapNotNull null
              }
              val score =
                TitleMatcher.findBestMatch(candidates, titles(hit))
                  ?.score ?: return@mapNotNull null
              hit to score
            }
            .sortedByDescending { it.second }
            .take(MAX_ENRICH_HITS_TO_TRY)
        for ((hit, _) in matched) {
          val found =
            try {
              episodes(hit)
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              emptyList()
            }
          if (found.isNotEmpty()) return@withTimeoutOrNull found
        }
      }
      emptyList()
    } ?: emptyList()

  /**
   * fix212/fix213: Filmjoo episodes for the seasons asked;
   * only the matched hit's mediaId is fetched (one retry,
   * longer cap); existence entries count.
   */
  private suspend fun filmjooUnionEpisodes(
    hit: FilmjooSearchResult,
    domainId: Int,
    seasons: List<Int>,
  ): List<Episode> {
    val client = filmjooApiClient ?: return emptyList()
    var mediaId: Int? = null
    repeat(2) {
      if (mediaId == null) {
        mediaId =
          withTimeoutOrNull(FILMJO0_MEDIA_ID_TIMEOUT_MS * 3) {
            try {
              client.fetchMediaId(hit.slug)
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              null
            }
          }
      }
    }
    val resolvedMediaId = mediaId ?: return emptyList()
    // Remember the hit like the search path does.
    synchronized(filmjooHitCache) {
      if (filmjooHitCache.size >= MAX_FILMJO0_CACHED_HITS) {
        filmjooHitCache.clear()
      }
      filmjooHitCache[resolvedMediaId] = hit
    }
    saveFilmjooSlug(hit, resolvedMediaId)
    return coroutineScope {
      seasons.map { season ->
        async {
          when (val result = bestEffort {
            client.fetchEpisodes(
              resolvedMediaId, season, includeUnplayable = true,
            )
          }) {
            is NetworkResult.Success ->
              result.data
                .filter {
                  it.seasonNumber == season && it.episodeNumber > 0
                }
                .map { entry ->
                  Episode(
                    animeId = domainId,
                    episodeNumber = entry.episodeNumber,
                    title = "",
                    seasonNumber = entry.seasonNumber,
                    fileSizeBytes = parseFileSizeBytes(entry.fileSize),
                  )
                }
            else -> emptyList()
          }
        }
      }.awaitAll().flatten()
    }
  }

  /**
   * fix212/fix213: Animex group episodes (existence entries
   * included) plus a small aired-count gap fill.
   */
  private suspend fun animexUnionEpisodes(
    hit: Anime,
    domainId: Int,
  ): List<Episode> {
    val client = animexApiClient ?: return emptyList()
    val animexId = SourceIds.animexId(hit.id) ?: return emptyList()
    val entries =
      when (val result = bestEffort {
        client.fetchItemAllEpisodes(animexId, includeUnplayable = true)
      }) {
        is NetworkResult.Success -> result.data
        else -> return emptyList()
      }
    val episodes =
      entries
        .filter { it.episodeNumber > 0 }
        .map { entry ->
          Episode(
            animeId = domainId,
            episodeNumber = entry.episodeNumber,
            title = "",
            seasonNumber = entry.seasonNumber,
            fileSizeBytes = entry.fileSize,
          )
        }
        .toMutableList()
    val aired = hit.episodesCount
    val seasons = episodes.map { it.seasonNumber ?: 1 }.distinct()
    if (aired != null && seasons.size <= 1) {
      val season = seasons.singleOrNull() ?: 1
      val maxEpisode = episodes.maxOfOrNull { it.episodeNumber } ?: 0
      if (aired > maxEpisode && aired - maxEpisode <= MAX_AIRED_GAP_FILL) {
        for (number in (maxEpisode + 1)..aired) {
          episodes.add(
            Episode(
              animeId = domainId,
              episodeNumber = number,
              title = "",
              seasonNumber = season,
            )
          )
        }
      }
    }
    return episodes
  }

  /** fix212: Bolbol episodes from the post page links. */
  private suspend fun bolbolUnionEpisodes(
    hit: Anime,
    domainId: Int,
  ): List<Episode> {
    val client = bolbolJanClient ?: return emptyList()
    val postId = SourceIds.bolbolPostId(hit.id) ?: return emptyList()
    return when (val result = bestEffort {
      client.fetchPostDetails(postId)
    }) {
      is NetworkResult.Success ->
        result.data.episodes
          .filter { it.number > 0 }
          .map { ref ->
            Episode(
              animeId = domainId,
              episodeNumber = ref.number,
              title = "",
              seasonNumber = ref.season,
            )
          }
      else -> emptyList()
    }
  }

  override suspend fun getSexVideoThumbs(domainIds: Collection<Int>): Map<Int, String> {
    if (domainIds.isEmpty()) return emptyMap()
    return adultResolver?.sexVideoThumbs(domainIds) ?: emptyMap()
  }

  override suspend fun getAdultRegistryCards(
    domainIds: Collection<Int>,
  ): Map<Int, Anime> {
    if (domainIds.isEmpty()) return emptyMap()
    return adultResolver?.registryCards(domainIds) ?: emptyMap()
  }

  override suspend fun getDeadSexVideoIds(domainIds: Collection<Int>): Set<Int> {
    if (domainIds.isEmpty()) return emptySet()
    return adultResolver?.deadSexVideoIds(domainIds) ?: emptySet()
  }

  override suspend fun getRelatedAnime(animeId: Int): NetworkResult<List<Anime>> {
    // 1.0.29: related titles are a same-franchise search, not a
    // relations endpoint — no source offers one (repo-wide check at
    // 1.0.29: no producer of Anime.relations exists anywhere, and
    // AniList is gone). Adult ids have no franchise search: the
    // Hanime catalog is grouped separately (AdultResolver) and its
    // titles must never be searched as normal anime.
    if (
      SourceIds.kindOf(animeId) == SourceIds.SourceKind.HANIME ||
        SourceIds.kindOf(animeId) == SourceIds.SourceKind.HENTAI_FALLBACK ||
        SourceIds.kindOf(animeId) == SourceIds.SourceKind.ANIMATION ||
        SourceIds.kindOf(animeId) == SourceIds.SourceKind.SEXVIDEO
    ) {
      return NetworkResult.Success(emptyList())
    }
    // 1.0.30: a throw from the details lookup used to propagate out
    // of getRelatedAnime and kill the caller's coroutine (crash). A
    // throw now returns Error, same as a failed lookup; the caller
    // (DetailsViewModel) treats it as an empty related list.
    val detailsResult: NetworkResult<Anime> =
      try {
        getAnimeDetails(animeId)
      } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return NetworkResult.Error(
          NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
        )
      }
    val base =
      when (detailsResult) {
        is NetworkResult.Success -> detailsResult.data
        is NetworkResult.Error -> return detailsResult
      }
    // Cleaned queries, best first: the display title, then the
    // romaji/English titles (a Persian display title searches the
    // Persian sources well, but the Latin spelling may be what
    // another source filed the sequel under). Every query is tried
    // and the results are unioned — a Persian query cannot match a
    // Latin-filed sequel and vice versa, so stopping at the first
    // non-empty answer would lose cross-script relatives.
    val queries =
      listOf(base.displayTitle, base.romajiTitle, base.englishTitle)
        .mapNotNull { it?.takeIf { title -> title.isNotBlank() } }
        .map { TitleCleaner.cleanTitleForDisplay(it) }
        .filter { it.isNotBlank() }
        .distinct()
    if (queries.isEmpty()) return NetworkResult.Success(emptyList())
    var anySourceAnswered = false
    val found = mutableListOf<Anime>()
    for (query in queries) {
      // 1.0.30: a throw in one query's search must not kill the whole
      // related load (or the caller's coroutine) — skip that query.
      val related =
        try {
          searchRelatedTitles(base, query)
        } catch (t: Throwable) {
          if (t is CancellationException) throw t
          null
        } ?: continue
      anySourceAnswered = true
      found += related
    }
    if (!anySourceAnswered) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    }
    // Dedupe the union: the same source entry matched by two queries,
    // then the same title text filed by two sources (same normalized
    // raw title — the raw form keeps the season marker, so "X Season
    // 2" and "X Season 3" never collapse into one). Sequels first.
    val deduped =
      found
        .distinctBy { it.id }
        .distinctBy { TitleNormalizer.normalizeSearchText(it.displayTitle) }
    val ordered =
      deduped.sortedWith(
        compareBy { TitleCleaner.extractSeasonNumber(it.displayTitle) ?: Int.MAX_VALUE }
      )
    return NetworkResult.Success(ordered.take(MAX_RELATED_ANIME))
  }

  /**
   * 1.0.34: "similar" suggestions — anime roughly the same genre/style
   * as the base title, NOT franchise relatives (those live in
   * [getRelatedAnime] and are excluded here). Animex is the only source
   * with a server-side genre filter (`fetchItemsPage(genre=...)`,
   * Persian vocabulary — verified live 2026-12-03: `genre=اکشن` returns
   * action titles with their genre arrays, and `sort=rating` returns
   * the best-rated ones first). The base genres come from the details
   * when the source reported them (Animex details, Bolbol index
   * entries); Filmjoo/AniVault details carry no genres, so those
   * resolve through Animex (search + identity match + item details).
   * Candidates are ranked by shared-genre count, then MAL score.
   * Best-effort like Related: any failure yields an empty list, never
   * an error — except a details error, which is returned as-is (the
   * base title is unknown). Adult (Hanime) ids always return an empty
   * list: adult titles are never searched as normal anime.
   */
  override suspend fun getSimilarAnime(animeId: Int): NetworkResult<List<Anime>> {
    if (
      SourceIds.kindOf(animeId) == SourceIds.SourceKind.HANIME ||
        SourceIds.kindOf(animeId) == SourceIds.SourceKind.HENTAI_FALLBACK ||
        SourceIds.kindOf(animeId) == SourceIds.SourceKind.ANIMATION ||
        SourceIds.kindOf(animeId) == SourceIds.SourceKind.SEXVIDEO
    ) {
      return NetworkResult.Success(emptyList())
    }
    val base =
      when (
        val detailsResult =
          try {
            getAnimeDetails(animeId)
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return NetworkResult.Error(
              NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
            )
          }
      ) {
        is NetworkResult.Success -> detailsResult.data
        is NetworkResult.Error -> return detailsResult
      }
    val queryGenres = usableGenres(base)
    if (queryGenres.isEmpty()) return NetworkResult.Success(emptyList())
    val baseGenreNorms = queryGenres.map(::normalizeGenreName).toSet()
    val client = animexApiClient ?: return NetworkResult.Success(emptyList())
    // One top-rated page per base genre, in parallel — a failing genre
    // contributes nothing instead of failing the whole lookup.
    val pages =
      try {
        coroutineScope {
          queryGenres.take(MAX_SIMILAR_GENRE_QUERIES).map { genre ->
            async {
              try {
                client.fetchItemsPage(
                  sort = AnimexItemsSort.RATING,
                  genre = genre,
                  page = 1,
                )
              } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
              }
            }
          }.awaitAll()
        }
      } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return NetworkResult.Success(emptyList())
      }
    val baseForms = titleForms(base)
    val scored =
      pages
        .filterNotNull()
        .flatMap { page ->
          when (page) {
            is NetworkResult.Success -> page.data.items
            is NetworkResult.Error -> emptyList()
          }
        }
        .map { it.toDomainAnime() }
        .distinctBy { it.id }
        .filter { it.id != base.id }
        .map { hit -> hit to hit.genres.count { normalizeGenreName(it) in baseGenreNorms } }
        .filter { (_, shared) -> shared > 0 }
        .filterNot { (hit, _) ->
          // Franchise relatives belong to the Related tab, never here.
          val hitForms = titleForms(hit)
          baseForms.any { baseForm ->
            hitForms.any { hitForm -> isRelativeTitlePair(baseForm, hitForm) }
          }
        }
        .sortedWith(
          compareByDescending<Pair<Anime, Int>> { it.second }
            .thenByDescending { it.first.averageScore ?: -1 },
        )
        .distinctBy { TitleNormalizer.normalizeSearchText(it.first.displayTitle) }
        .map { it.first }
    return NetworkResult.Success(scored.take(MAX_SIMILAR_ANIME))
  }

  /**
   * 1.0.34: the base genres for [getSimilarAnime], as the server
   * spells them (Persian, e.g. "اکشن") — the details' own genres when
   * the source reported any, otherwise resolved through Animex (see
   * [resolveAnimexGenres]). Generic tags carry no signal and are
   * dropped. Empty means "no genre data anywhere": the Similar tab
   * stays empty rather than guessing.
   */
  private suspend fun usableGenres(base: Anime): List<String> {
    val direct =
      base.genres
        .map { it.trim() }
        .filter { it.isNotBlank() && normalizeGenreName(it) !in GENERIC_GENRE_NAMES }
        .distinct()
    if (direct.isNotEmpty()) return direct
    return resolveAnimexGenres(base)
  }

  /**
   * 1.0.34: resolve the base title's genres through Animex when the
   * details carry none (Filmjoo/AniVault). Search by the cleaned
   * title, take the first hit whose title is the same title in any
   * script ([TitleNormalizer.isDuplicate]), then read its genres from
   * the item details. Nothing matched, or any failure, is an empty
   * list — never a guessed genre.
   */
  internal suspend fun resolveAnimexGenres(
    base: Anime,
    keepGeneric: Boolean = false,
  ): List<String> {
    val client = animexApiClient ?: return emptyList()
    val queries =
      listOf(base.displayTitle, base.romajiTitle, base.englishTitle)
        .mapNotNull { it?.takeIf { title -> title.isNotBlank() } }
        .map { TitleCleaner.cleanTitleForDisplay(it) }
        .filter { it.isNotBlank() }
        .distinct()
    for (query in queries) {
      val hits =
        try {
          client.search(query)
        } catch (t: Throwable) {
          if (t is CancellationException) throw t
          continue
        }
      val best =
        hits.firstOrNull { hit ->
          listOf(base.displayTitle, base.romajiTitle, base.englishTitle).any { baseTitle ->
            baseTitle != null &&
              (
                TitleNormalizer.isDuplicate(hit.title, baseTitle) ||
                  (
                    hit.titleFa.isNotBlank() &&
                      TitleNormalizer.isDuplicate(hit.titleFa, baseTitle)
                  )
              )
          }
        } ?: continue
      val details = client.fetchItemDetails(best.id)
      if (details is NetworkResult.Success) {
        val genres =
          details.data.genres
            .map { it.trim() }
            .filter {
              it.isNotBlank() &&
                (keepGeneric || normalizeGenreName(it) !in GENERIC_GENRE_NAMES)
            }
            .distinct()
        if (genres.isNotEmpty()) return genres
      }
    }
    return emptyList()
  }

  /**
   * 1.0.34: genre names for comparison only — the two sources spell
   * the same genre differently ("علمی-تخیلی" on Animex vs "علمی تخیلی"
   * on Bolbol, "مدرسه‌ای" vs "مدرسه ای"), so separators, tatweel and
   * the half-space are stripped. The ORIGINAL spelling is what goes
   * to the server query, never this form.
   */
  internal fun normalizeGenreName(genre: String): String =
    genre
      .trim()
      .replace("ـ", "")
      .replace("\u200C", "")
      .replace("-", "")
      .replace("_", "")
      .replace(" ", "")

  /**
   * 1.0.29: one franchise search for [getRelatedAnime]. Same per-source
   * calls and timeouts as [searchAnime], but the results are NEVER
   * routed through [mergeSearchHits]: that merge dedupes by
   * [TitleNormalizer.isDuplicate], whose contains leg (0.9) collapses
   * "X" and "X Season 2" into one entry — exactly the season variants
   * this section must keep distinct. Null = every source failed; an
   * empty list = the sources answered and nothing is related.
   */
  private suspend fun searchRelatedTitles(
    base: Anime,
    query: String,
  ): List<Anime>? {
    val (filmjooHits, animexHits, bolbolHits) = coroutineScope {
      val filmjoo =
        async {
          withTimeoutOrNull(SOURCE_SEARCH_TIMEOUT_MS) { searchFilmjoo(query) }
        }
      val animex =
        async {
          withTimeoutOrNull(SOURCE_SEARCH_TIMEOUT_MS) { searchAnimex(query) }
        }
      val bolbol =
        async {
          withTimeoutOrNull(BOLBOL_SEARCH_TIMEOUT_MS) { searchBolbol(query) }
        }
      val filmjooHits = filmjoo.await()
      val animexHits = animex.await()
      // Same grace as searchAnime: Bolbol Jan must not block the fast
      // sources (see searchAnime).
      val bolbolHits = withTimeoutOrNull(BOLBOL_SEARCH_GRACE_MS) { bolbol.await() }
      Triple(filmjooHits, animexHits, bolbolHits)
    }
    if (filmjooHits == null && animexHits == null && bolbolHits == null) return null
    // Source-priority order, as in searchAnime: Filmjoo, Animex,
    // Bolbol Jan.
    val candidates = filmjooHits.orEmpty() + animexHits.orEmpty() + bolbolHits.orEmpty()
    return filterRelatedTitles(base, candidates)
  }

  /**
   * 1.0.29: keeps only real franchise relatives of [base] from raw
   * per-source search hits, in source-priority order:
   * - the title itself is dropped (same id, or the same title text
   *   under another source's id with no season distinction);
   * - a hit is a relative when any of its CLEANED title forms differs
   *   from any of the base's cleaned forms but shares the franchise:
   *   every token of the shorter cleaned form appears in the longer
   *   one ("Naruto" vs "Naruto Shippuden", "Naruto" vs "Boruto:
   *   Naruto Next Generations"), or the cleaned forms are equal and
   *   the RAW forms differ by a season marker ("X" vs "X Season 2",
   *   "X" vs "X فصل ۲" — the raw form keeps the marker, the cleaned
   *   form does not);
   * - the same entry from two sources is kept once (same normalized
   *   raw title), first source wins.
   *
   * 1.0.33: the forms are display, romaji AND English — not display
   * alone. Animex files some entries under a mixed-script title_fa
   * ("بلک کلاور فصل 2 | Black Clover Season 2"): its cleaned display
   * tokens {بلک, کلاور, فصل, 2, black, clover} match no real
   * relative, so "Black Clover 2nd Season" showed zero Related while
   * plain "Black Clover" showed the movie. The Latin form
   * ("Black Clover") is the same franchise in the other script, so
   * the gate must be able to match on it.
   *
   * On the cleaned titles: this gate is a DISPLAY/grouping decision,
   * not an identity proof — it never feeds
   * [verifyResolvedIdentity], [titleCandidatesFor] or resolve, and
   * no [Anime.displayTitle] is ever replaced by a cleaned title
   * here, so the raw-title identity chain is untouched. The cleaned
   * comparison is exactly what lets season variants stay distinct
   * instead of collapsing the way [mergeSearchHits] would.
   *
   * Limits: cross-language duplicates survive (a Persian and a Latin
   * spelling of the same sequel look like two titles — no AniList id
   * exists to dedupe them); a one-token base title ("Fate") matches
   * anything carrying that token. Nothing is invented: every kept
   * item is a real catalog entry with its source id.
   */
  private fun filterRelatedTitles(
    base: Anime,
    candidates: List<Anime>,
  ): List<Anime> {
    val baseForms = titleForms(base)
    if (baseForms.isEmpty()) return emptyList()
    val kept = mutableListOf<Anime>()
    val seenRawNorm = mutableSetOf<String>()
    for (hit in candidates) {
      if (hit.id == base.id) continue
      val hitRawNorm = TitleNormalizer.normalizeSearchText(hit.displayTitle)
      if (hitRawNorm.isBlank()) continue
      if (!seenRawNorm.add(hitRawNorm)) continue
      val hitForms = titleForms(hit)
      if (hitForms.isEmpty()) continue
      val isRelative =
        baseForms.any { baseForm ->
          hitForms.any { hitForm -> isRelativeTitlePair(baseForm, hitForm) }
        }
      if (isRelative) kept.add(hit)
    }
    return kept
  }

  /**
   * 1.0.33: one title form = (cleaned normalized title, raw normalized
   * title, cleaned tokens). Display, romaji and English are separate
   * forms: a Persian display and a Latin romaji are the same title in
   * two scripts, and the gate must be able to match on either.
   */
  private data class TitleForm(
    val cleanNorm: String,
    val rawNorm: String,
    val tokens: Set<String>,
  )

  private fun titleForms(anime: Anime): List<TitleForm> =
    listOf(anime.displayTitle, anime.romajiTitle, anime.englishTitle)
      .mapNotNull { it?.takeIf { title -> title.isNotBlank() } }
      .map { raw ->
        val cleanNorm =
          TitleNormalizer.normalizeSearchText(
            TitleCleaner.cleanTitleForDisplay(raw),
          )
        TitleForm(
          cleanNorm = cleanNorm,
          rawNorm = TitleNormalizer.normalizeSearchText(raw),
          tokens = cleanNorm.split(' ').filter { it.isNotBlank() }.toSet(),
        )
      }
      .filter { it.cleanNorm.isNotBlank() }
      .distinctBy { it.cleanNorm }

  private fun isRelativeTitlePair(base: TitleForm, hit: TitleForm): Boolean {
    if (hit.cleanNorm == base.cleanNorm) {
      // Same base name: only a real season distinction makes it
      // a relative (a different season entry), not the same title
      // filed under another source.
      return hit.rawNorm != base.rawNorm
    }
    val shorter = if (base.tokens.size <= hit.tokens.size) base.tokens else hit.tokens
    val longer = if (base.tokens.size <= hit.tokens.size) hit.tokens else base.tokens
    return shorter.isNotEmpty() && shorter.all { it in longer }
  }

  /**
   * 1.0.10: Filmjoo details. Metadata comes from a fresh Filmjoo search
   * hit (title/poster/synopsis/rating) and episodes from the episodes
   * API. The hit is taken from the in-memory search cache when the
   * details call follows a search; otherwise the title is recovered
   * from the user's own title mappings and re-searched (verified by
   * mediaId). When neither yields a hit, NotFound is returned — the
   * episodes API carries no title and the media page needs the slug, so
   * a title cannot be recovered from the mediaId alone and none is
   * invented.
   */
  private suspend fun filmjooDetails(domainId: Int): NetworkResult<Anime> {
    val client = filmjooApiClient
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    val mediaId = SourceIds.filmjooMediaId(domainId)
      ?: return NetworkResult.Error(NetworkFailure.NotFound())
    // 1.0.11: the episode fetch needs only the mediaId, so it starts
    // in parallel with the metadata recovery (which can take up to
    // 15 s of re-searching saved titles) instead of waiting for it.
    // The episode result is awaited only after the metadata is known.
    return coroutineScope {
      val episodesDeferred = async { fetchFilmjooAllEpisodes(client, mediaId, domainId) }
      val hit =
        synchronized(filmjooHitCache) { filmjooHitCache[mediaId] }
          ?: findFilmjooHitForMediaId(client, domainId, mediaId)
      val anime =
        if (hit != null) {
          filmjooSearchResultToAnime(hit, mediaId)
        } else {
          // 1.0.11: last resort before NotFound — the slug persisted
          // at search time (see saveFilmjooSlug). The media page
          // carries the Persian title, so the details page can still
          // be built (poster/synopsis stay null, honestly).
          filmjooDetailsFromSlug(client, domainId, mediaId)
            ?: return@coroutineScope NetworkResult.Error(NetworkFailure.NotFound())
        }
      val episodes = episodesDeferred.await()
      NetworkResult.Success(
        anime.copy(
          episodes = episodes,
          episodesCount = episodes.size.takeIf { it > 0 },
        )
      )
    }
  }

  /**
   * 1.0.11: persists the Filmjoo slug for [mediaId] at search time, so
   * [filmjooDetails] can still build a details page after a process
   * restart (when the in-memory hit cache is empty) — see
   * [filmjooDetailsFromSlug]. Stored as a row in title_mappings
   * (filmjooSlug column, v6) with the hit's titles, so it also feeds
   * the saved-title recovery. Best-effort: a DAO failure must never
   * fail the search. Process-level dedupe via [filmjooSlugSaved].
   */
  private suspend fun saveFilmjooSlug(hit: FilmjooSearchResult, mediaId: Int) {
    val domainId = SourceIds.filmjooDomainId(mediaId)
    // Same synchronized style as filmjooHitCache: search runs several
    // hits in parallel, and a plain set is not thread-safe.
    val isNew = synchronized(filmjooSlugSaved) { filmjooSlugSaved.add(mediaId) }
    if (!isNew) return
    runCatching {
      titleMappingDao.upsert(
        TitleMappingEntity(
          animeId = domainId,
          persianTitle = hit.titleFa.ifBlank { hit.titleEn },
          englishTitle = hit.titleEn.takeIf { it.isNotBlank() },
          romajiTitle = null,
          preferredSourceQuery = null,
          filmjooSlug = hit.slug,
        )
      )
    }
  }

  /**
   * 1.0.11: builds a Filmjoo Anime from the slug persisted at search
   * time (see [saveFilmjooSlug]) when there is no cached hit and no
   * saved title recovers one — e.g. opening a Filmjoo watchlist row
   * after a process restart. The media page carries the Persian title
   * (h1.ag-main-fa-title) and the English title (the <title> tag);
   * poster/synopsis/rating are not on the page and stay null, which
   * the details UI already handles. Null when the slug is unknown or
   * the page yields no title — the caller then returns NotFound as
   * before, so this path can never make a working details page worse.
   */
  private suspend fun filmjooDetailsFromSlug(
    client: FilmjooApiClient,
    domainId: Int,
    mediaId: Int,
  ): Anime? {
    val slug =
      runCatching { titleMappingDao.getForAnime(domainId) }
        .getOrNull()
        .orEmpty()
        .firstOrNull { !it.filmjooSlug.isNullOrBlank() }
        ?.filmjooSlug
        ?: return null
    val mediaTitle =
      runCatching { client.fetchMediaTitle(slug) }.getOrNull() ?: return null
    val persianTitle = mediaTitle.persianTitle?.takeIf { it.isNotBlank() } ?: return null
    return Anime(
      id = domainId,
      romajiTitle = mediaTitle.englishTitle?.takeIf { it.isNotBlank() } ?: persianTitle,
      englishTitle = mediaTitle.englishTitle?.takeIf { it.isNotBlank() },
      displayTitle = persianTitle,
      synonyms = listOf(persianTitle),
    )
  }

  /**
   * Recovers a Filmjoo search hit for [mediaId] by searching the user's
   * saved titles for this anime and keeping the first hit whose mediaId
   * matches. Null when there is no saved title or no hit matches. The
   * whole recovery is time-boxed — it is best-effort, and a slow source
   * must not hold the details screen.
   */
  private suspend fun findFilmjooHitForMediaId(
    client: FilmjooApiClient,
    domainId: Int,
    mediaId: Int,
  ): FilmjooSearchResult? =
    withTimeoutOrNull(FILMJO0_DETAILS_SEARCH_TIMEOUT_MS) {
      val candidates =
        runCatching { titleMappingDao.getForAnime(domainId) }
          .getOrNull()
          .orEmpty()
          .flatMap { mapping ->
            listOfNotNull(
              mapping.preferredSourceQuery?.takeIf { it.isNotBlank() },
              mapping.persianTitle.takeIf { it.isNotBlank() },
              mapping.englishTitle?.takeIf { it.isNotBlank() },
              mapping.romajiTitle?.takeIf { it.isNotBlank() },
            )
          }
          .distinct()
          .take(MAX_FILMJO0_TITLE_CANDIDATES)
      for (candidate in candidates) {
        val hits =
          try {
            client.search(candidate)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            continue
          }.take(MAX_FILMJO0_HITS_TO_VERIFY)
        for (hit in hits) {
          val hitMediaId =
            withTimeoutOrNull(FILMJO0_MEDIA_ID_TIMEOUT_MS) {
              try {
                client.fetchMediaId(hit.slug)
              } catch (e: CancellationException) {
                throw e
              } catch (_: Exception) {
                null
              }
            }
          if (hitMediaId == mediaId) {
            synchronized(filmjooHitCache) {
              if (filmjooHitCache.size >= MAX_FILMJO0_CACHED_HITS) filmjooHitCache.clear()
              filmjooHitCache[mediaId] = hit
            }
            return@withTimeoutOrNull hit
          }
        }
      }
      null
    }

  /**
   * All Filmjoo episodes for [mediaId]: seasons probed 1..N until a
   * season returns zero episodes (cap 10), all pages per season (the
   * client's per-season call returns the season's full list). The API
   * clamps an out-of-range season to season 1, so a season whose
   * entries carry no entry of the requested season ends the probe —
   * and entries are kept only for their own season, so a clamped
   * response can never duplicate season 1 under a later season number.
   * Best-effort: a failed season ends the probe and the episodes
   * collected so far are returned (metadata stays valid even when the
   * episode list is partial).
   */
  /**
   * 1.0.12: parses Filmjoo's raw `file_size` string into bytes.
   * Anything unrecognised yields null (unknown size) instead of a
   * crash or a wrong number; commas are treated as thousands
   * separators ("1,200 MB" → 1200 MB).
   */
  private fun parseFileSizeBytes(raw: String?): Long? {
    val trimmed = raw?.trim()?.replace(",", "")?.takeIf { it.isNotBlank() } ?: return null
    trimmed.toLongOrNull()?.let { return it.takeIf { bytes -> bytes > 0 } }
    val match = FILE_SIZE_PATTERN.find(trimmed) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    val multiplier =
      when (match.groupValues[2].uppercase()) {
        "KB" -> 1024L
        "MB" -> 1024L * 1024L
        "GB" -> 1024L * 1024L * 1024L
        "TB" -> 1024L * 1024L * 1024L * 1024L
        "B" -> 1L
        else -> return null
      }
    return (value * multiplier).toLong().takeIf { it > 0 }
  }

  private suspend fun fetchFilmjooAllEpisodes(
    client: FilmjooApiClient,
    mediaId: Int,
    domainId: Int,
  ): List<Episode> {
    val collected = LinkedHashMap<Pair<Int, Int>, Episode>()
    // Collects one season's entries; returns false when the probe must
    // stop after this season (empty, or clamped to another season).
    fun collect(entries: List<FilmjooEpisodeEntry>, season: Int): Boolean {
      if (entries.isEmpty()) return false
      if (entries.none { it.seasonNumber == season }) return false
      entries
        .filter { it.seasonNumber == season && it.episodeNumber > 0 }
        .forEach { entry ->
          collected[entry.seasonNumber to entry.episodeNumber] =
            Episode(
              animeId = domainId,
              episodeNumber = entry.episodeNumber,
              title = "",
              seasonNumber = entry.seasonNumber,
              fileSizeBytes = parseFileSizeBytes(entry.fileSize),
            )
        }
      return true
    }
    // 1.0.11: season 1 is fetched first (a movie / single-season title
    // usually ends here — one round-trip, as before); seasons 2..N are
    // then probed in parallel instead of one round-trip per season.
    // The merge still applies the old serial rules in season order
    // (empty / clamped / failed season ends the probe), so the result
    // is identical to the old loop — only the waiting is gone.
    val first =
      when (val result = bestEffort {
        // fix213: existence entries count for the list (a
        // dubbed / link-less newest episode still gets its
        // row; resolve never plays a dub).
        client.fetchEpisodes(mediaId, 1, includeUnplayable = true)
      }) {
        is NetworkResult.Success -> result.data
        else -> return emptyList()
      }
    if (!collect(first, season = 1)) return emptyList()
    val rest = coroutineScope {
      (2..MAX_FILMJO0_SEASONS).map { season ->
        async {
          when (val result = bestEffort {
            client.fetchEpisodes(
              mediaId, season, includeUnplayable = true,
            )
          }) {
            is NetworkResult.Success -> result.data
            else -> emptyList()
          }
        }
      }.awaitAll()
    }
    for ((index, entries) in rest.withIndex()) {
      if (!collect(entries, season = index + 2)) break
    }
    return collected.values
      .sortedWith(compareBy({ it.seasonNumber ?: 0 }, { it.episodeNumber }))
  }

  /**
   * 1.0.10: Animex details — `fetchItemDetails` for the metadata plus
   * real episodes from the download groups (`fetchItemAllEpisodes`,
   * sub-only, season derived from the group title); when the groups are
   * absent the aired range (1..aired, from the item mapping) is kept.
   * Trailer/characters come from `/extras` when present (best-effort —
   * a missing extras fetch leaves the Anime exactly as the item mapping
   * built it, and the details UI hides both sections then).
   */
  private suspend fun animexDetails(animexId: Int): NetworkResult<Anime> {
    val client = animexApiClient
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    // 1.0.11: the three calls only need the animexId, so they run in
    // parallel instead of one after another (details + episodes +
    // extras was three round-trips). Same result as before: details
    // is required, episodes/extras stay best-effort.
    val (detailsResult, episodesResult, extrasResult) = coroutineScope {
      val details = async { client.fetchItemDetails(animexId) }
      val episodes = async {
        bestEffort {
          // fix213: existence entries count for the list
          // (locked / dubbed / link-less rows still appear;
          // resolve never plays a dub).
          client.fetchItemAllEpisodes(animexId, includeUnplayable = true)
        }
      }
      val extras = async { bestEffort { client.fetchItemExtras(animexId) } }
      Triple(details.await(), episodes.await(), extras.await())
    }
    val base =
      when (detailsResult) {
        is NetworkResult.Success -> detailsResult.data.toDomainAnime()
        is NetworkResult.Error -> return detailsResult
      }
    val realEpisodes =
      when (episodesResult) {
        is NetworkResult.Success ->
          episodesResult.data
            .distinctBy { it.seasonNumber to it.episodeNumber }
            .filter { it.episodeNumber > 0 }
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
            .map { entry ->
              Episode(
                animeId = base.id,
                episodeNumber = entry.episodeNumber,
                title = "",
                seasonNumber = entry.seasonNumber,
                fileSizeBytes = entry.fileSize,
              )
            }
        else -> emptyList()
      }
    val extras =
      when (extrasResult) {
        is NetworkResult.Success -> extrasResult.data
        else -> null
      }
    // fix213: aired count ahead of the download groups fills
    // a small gap above the single season; a large gap or a
    // multi-season item is not trusted.
    val aired = (detailsResult as? NetworkResult.Success)
      ?.data?.episodesAired
    val groupSeasons =
      realEpisodes.map { it.seasonNumber ?: 1 }.distinct()
    val filledEpisodes =
      if (aired != null && realEpisodes.isNotEmpty() &&
        groupSeasons.size == 1
      ) {
        val season = groupSeasons.single()
        val maxEpisode = realEpisodes.maxOf { it.episodeNumber }
        if (aired > maxEpisode &&
          aired - maxEpisode <= MAX_AIRED_GAP_FILL
        ) {
          realEpisodes + ((maxEpisode + 1)..aired).map { number ->
            Episode(
              animeId = base.id,
              episodeNumber = number,
              title = "",
              seasonNumber = season,
            )
          }
        } else {
          realEpisodes
        }
      } else {
        realEpisodes
      }
    return NetworkResult.Success(
      base.copy(
        episodes = filledEpisodes.ifEmpty { base.episodes },
        episodesCount =
          base.episodesCount ?: filledEpisodes.maxOfOrNull { it.episodeNumber },
        characters = extras?.characters.orEmpty().ifEmpty { base.characters },
      )
    )
  }

  /**
   * 1.0.10: Bolbol Jan details — `fetchPostDetails` (title/thumb/year/
   * imdb/genres + episode list parsed from post-page links). No
   * synopsis: the post details carry none, so the description stays
   * null rather than guessed.
   */
  private suspend fun bolbolDetails(domainId: Int): NetworkResult<Anime> {
    val client = bolbolJanClient
      ?: return NetworkResult.Error(
        NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
      )
    val postId = SourceIds.bolbolPostId(domainId)
      ?: return NetworkResult.Error(NetworkFailure.NotFound())
    return when (val result = client.fetchPostDetails(postId)) {
      is NetworkResult.Success -> {
        val details = result.data
        val display = details.faTitle.takeIf { it.isNotBlank() } ?: details.title
        val episodes =
          details.episodes
            .distinctBy { it.season to it.number }
            .filter { it.number > 0 }
            .sortedWith(compareBy({ it.season }, { it.number }))
            .map { ref ->
              Episode(
                animeId = domainId,
                episodeNumber = ref.number,
                title = "",
                seasonNumber = ref.season,
              )
            }
        NetworkResult.Success(
          Anime(
            id = domainId,
            romajiTitle = details.title.takeIf { it.isNotBlank() } ?: display,
            englishTitle = details.title.takeIf { it.isNotBlank() },
            displayTitle = display,
            synonyms =
              listOf(details.faTitle, details.title)
                .filter { it.isNotBlank() && it != display },
            seasonYear = details.year,
            averageScore = details.imdbRate?.let { (it * 10).toInt().coerceIn(0, 100) },
            genres = details.genres,
            coverImageUrl = details.thumb,
            episodesCount = episodes.size.takeIf { it > 0 },
            episodes = episodes,
          )
        )
      }
      is NetworkResult.Error -> result
    }
  }

  /**
   * 1.0.10: legacy details (positive id — an old watchlist/history row
   * from the AniList era). The title is looked up from the watchlist
   * row, the history row and the user's title mappings, then
   * source-searched; the matched source Anime (its negative id) is
   * returned. No title anywhere -> Error NotFound (nothing is
   * invented). A source-search error is returned as-is — "sources
   * unreachable" is not "not found".
   */
  private suspend fun legacyDetails(animeId: Int): NetworkResult<Anime> {
    val titles = legacyTitlesFor(animeId)
    if (titles.isEmpty()) return NetworkResult.Error(NetworkFailure.NotFound())
    for (query in titles.take(MAX_LEGACY_TITLE_CANDIDATES)) {
      when (val result = searchAnime(query = query, page = 1)) {
        is NetworkResult.Success -> {
          val first = result.data.items.firstOrNull() ?: continue
          return NetworkResult.Success(first)
        }
        is NetworkResult.Error -> return result
      }
    }
    return NetworkResult.Error(NetworkFailure.NotFound())
  }

  /**
   * Titles known for a legacy anime, best first: the user's own
   * mappings (preferred source query, English, Romaji, Persian), then
   * the watchlist row (English, Romaji, display title), then the
   * history row's title. A DAO failure degrades to "that row has no
   * title" — a dead DAO must not fail the details call.
   */
  private suspend fun legacyTitlesFor(animeId: Int): List<String> {
    val watchlist =
      runCatching { watchlistDao?.getByAnimeId(animeId) }.getOrNull()
    val mappings =
      runCatching { titleMappingDao.getForAnime(animeId) }.getOrNull().orEmpty()
    val historyTitle =
      runCatching {
        continueWatchingDao?.observeForAnime(animeId)?.first()?.animeTitle
      }.getOrNull()
    return buildList {
      mappings.forEach { mapping ->
        mapping.preferredSourceQuery?.takeIf { it.isNotBlank() }?.let(::add)
        mapping.englishTitle?.takeIf { it.isNotBlank() }?.let(::add)
        mapping.romajiTitle?.takeIf { it.isNotBlank() }?.let(::add)
        mapping.persianTitle.takeIf { it.isNotBlank() }?.let(::add)
      }
      watchlist?.englishTitle?.takeIf { it.isNotBlank() }?.let(::add)
      watchlist?.romajiTitle?.takeIf { it.isNotBlank() }?.let(::add)
      watchlist?.title?.takeIf { it.isNotBlank() }?.let(::add)
      historyTitle?.takeIf { it.isNotBlank() }?.let(::add)
    }.distinct()
  }

  /**
   * Best-effort [NetworkResult] call: a failure becomes null, but parent
   * cancellation still propagates (never swallowed as a failure).
   */
  private suspend fun <T> bestEffort(block: suspend () -> NetworkResult<T>): NetworkResult<T>? =
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }

  override suspend fun resolveEpisodeStreams(
    anime: Anime,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
    preferredAudioLanguage: String?,
    excludedSources: Set<StreamingSource>,
  ): NetworkResult<ResolvedStreamsResult> {
    // 1.0.17: adult ids never go through the normal fallback resolver —
    // the adult resolver (Hanime + WatchHentai fallback, and 1.0.35
    // the sex-video resolver) owns them.
    val result: NetworkResult<ResolvedStreamsResult> =
      if (
        SourceIds.kindOf(anime.id) == SourceIds.SourceKind.HANIME ||
          SourceIds.kindOf(anime.id) == SourceIds.SourceKind.HENTAI_FALLBACK ||
          SourceIds.kindOf(anime.id) == SourceIds.SourceKind.ANIMATION ||
          SourceIds.kindOf(anime.id) == SourceIds.SourceKind.SEXVIDEO
      ) {
        // 1.0.22: forward the player's exclusion — the adult branch used
        // to drop it, so a failed Hanime re-resolve handed Hanime back
        // again and the player gave up with the error card.
        adultResolver?.resolveStreams(
          anime,
          episodeNumber,
          seasonNumber,
          excludedSources = excludedSources,
        )
          ?: NetworkResult.Error(
            NetworkFailure.SourceUnavailable("منبع پخش در دسترس نیست.")
          )
      } else {
        // 1.0.2: dub removed — the audioType argument is accepted for binary
        // compatibility with existing callers and ignored; only Persian-subtitled
        // links are ever resolved (see StreamingFallbackResolver).
        streamingFallbackResolver.resolveWithFallback(
          titleCandidates = titleCandidatesFor(anime),
          episodeNumber = episodeNumber,
          audioType = StreamAudioType.PERSIAN_SUB,
          seasonNumber = seasonNumber,
          excludedSources = excludedSources,
          preferredAudioLanguage = preferredAudioLanguage,
        )
      }
    // 1.0.24: identity proof for every resolved episode, on every path
    // (details, player re-resolve, downloads, ADM) — see
    // [verifyResolvedIdentity].
    return verifyResolvedIdentity(
      anime = anime,
      result = result,
      episodeNumber = episodeNumber,
      audioType = audioType,
      seasonNumber = seasonNumber,
      preferredAudioLanguage = preferredAudioLanguage,
      excludedSources = excludedSources,
    )
  }

  /**
   * 1.0.24: identity proof — a resolved episode is either PROVEN to be
   * the requested title or it is not played. The served title is the
   * title the winning source itself reported for the links
   * (StreamLink.matchedTitle); it must match the details title in
   * either direction at the streaming threshold (0.80, see
   * [TitleNormalizer.isDuplicate]). A blank served title is unknown,
   * never a mismatch: it plays as before, so a source that reports no
   * title can never be blocked by missing metadata. On a proven
   * mismatch the offending source is excluded and the resolve is tried
   * once more without it; the retry is verified the same way, and the
   * exclusion set only grows, so this always terminates. When no source
   * is left, the honest error is returned instead of a different video.
   */
  private suspend fun verifyResolvedIdentity(
    anime: Anime,
    result: NetworkResult<ResolvedStreamsResult>,
    episodeNumber: Int,
    audioType: StreamAudioType,
    seasonNumber: Int?,
    preferredAudioLanguage: String?,
    excludedSources: Set<StreamingSource>,
  ): NetworkResult<ResolvedStreamsResult> {
    if (result !is NetworkResult.Success) return result
    val servedTitle =
      result.data.links.firstOrNull { it.isDirectHlsOrVideo }?.matchedTitle
        ?: result.data.links.firstOrNull()?.matchedTitle
    val expectedTitle = anime.displayTitle
    if (servedTitle.isNullOrBlank() || expectedTitle.isBlank()) return result
    if (TitleNormalizer.isDuplicate(expectedTitle, servedTitle)) return result
    val failedSource = result.data.activeSource
    if (failedSource in excludedSources) {
      return NetworkResult.Error(
        NetworkFailure.SourceUnavailable(
          "عنوان پخش‌شده با عنوان انتخاب‌شده مطابقت ندارد."
        )
      )
    }
    return resolveEpisodeStreams(
      anime = anime,
      episodeNumber = episodeNumber,
      audioType = audioType,
      seasonNumber = seasonNumber,
      preferredAudioLanguage = preferredAudioLanguage,
      excludedSources = excludedSources + failedSource,
    )
  }

  override suspend fun reportBrokenLink(
    animeId: Int,
    animeTitle: String,
    seasonNumber: Int?,
    episodeNumber: Int,
    sourceName: String?,
    streamUrl: String?,
  ) {
    // Local row first (the on-device record), then queue the same
    // report for delivery to Amin on Telegram via the Worker
    // (ReportSender). The queue is persisted before any network call
    // and retried with backoff, so a failed send never loses the
    // report; a queue failure must not fail the local insert either.
    brokenLinkReportDao.insert(
      BrokenLinkReportEntity(
        animeId = animeId,
        animeTitle = animeTitle,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        sourceName = sourceName,
        streamUrl = streamUrl,
      )
    )
    runCatching {
      ReportSender.enqueueBrokenLink(
        animeId = animeId,
        animeTitle = animeTitle,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        sourceName = sourceName,
        streamUrl = streamUrl,
      )
    }
  }

  /**
   * Title candidates for source matching: the user's own mappings first
   * (preferred query, Persian, English, Romaji), then the anime's titles
   * (english, romaji, native, synonyms). Used by episode resolve, so
   * resolve and the details paths agree on what "this anime" means to
   * the sources.
   */
  private suspend fun titleCandidatesFor(anime: Anime): List<String> {
    val customMappings =
      runCatching { titleMappingDao.getForAnime(anime.id) }.getOrNull().orEmpty()
    return buildList {
      customMappings.forEach { mapping ->
        mapping.preferredSourceQuery?.takeIf { it.isNotBlank() }?.let(::add)
        mapping.persianTitle.takeIf { it.isNotBlank() }?.let(::add)
        mapping.englishTitle?.takeIf { it.isNotBlank() }?.let(::add)
        mapping.romajiTitle?.takeIf { it.isNotBlank() }?.let(::add)
      }
      addAll(anime.titleCandidates)
    }.distinct()
  }

  private companion object {
    // 1.0.81: genre-intersection scan — 50 is the server maximum
    // per page (100 is rejected, verified live 2026-12-07);
    // batches keep the parallel fan-out polite; UI pages stay 20.
    private const val GENRE_SCAN_PER_PAGE = 50
    private const val GENRE_SCAN_BATCH_PAGES = 6
    private const val GENRE_INTERSECTION_PAGE_SIZE = 20
    private const val MAX_GENRE_INTERSECTION_CACHE = 8
    // 1.0.10: in-memory cache TTL for the home feeds.
    const val HOME_FEEDS_CACHE_TTL_MS = 5 * 60 * 1000L
    const val HOME_SECTION_TIMEOUT_MS = 15_000L
    const val MAX_CACHED_PAGES = 24
    // fix212/fix213: union caps. The old single 12 s cap
    // killed slow Filmjoo searches; background work can be
    // generous without delaying the page.
    const val FILMJOO_ENRICH_TIMEOUT_MS = 45_000L
    const val ENRICH_SOURCE_TIMEOUT_MS = 30_000L
    const val ANIVAULT_ENRICH_TIMEOUT_MS = 180_000L
    const val ANIVAULT_MAX_PROBE = 6
    const val MAX_ENRICH_QUERIES = 6
    const val MAX_ENRICH_HITS_TO_TRY = 3
    const val ENRICH_NEGATIVE_CACHE_TTL_MS = 60_000L
    const val MAX_AIRED_GAP_FILL = 12
    // 1.0.6: per-source caps for the multi-source search merge (see
    // searchAnime). A timeout is "that source contributed nothing",
    // never a search failure.
    const val SOURCE_SEARCH_TIMEOUT_MS = 10_000L
    const val BOLBOL_SEARCH_TIMEOUT_MS = 15_000L
    // 1.0.11: after Filmjoo/Animex have answered, how long a search
    // waits for Bolbol Jan before going on without it (see searchAnime).
    const val BOLBOL_SEARCH_GRACE_MS = 5_000L
    // 1.0.10: per-hit cap for the Filmjoo mediaId fetch, and the overall
    // cap for recovering a Filmjoo hit from saved titles in details.
    const val FILMJO0_MEDIA_ID_TIMEOUT_MS = 5_000L
    const val FILMJO0_DETAILS_SEARCH_TIMEOUT_MS = 15_000L
    // 1.0.10: at most this many hits per source are kept per search page.
    const val MAX_SEARCH_HITS_PER_SOURCE = 10
    // 1.0.29: at most this many related titles are returned by
    // getRelatedAnime (see filterRelatedTitles).
    const val MAX_RELATED_ANIME = 10
    // 1.0.34: at most this many similar titles are returned by
    // getSimilarAnime, and at most this many genre pages are fetched
    // in parallel for them.
    const val MAX_SIMILAR_ANIME = 10
    const val MAX_SIMILAR_GENRE_QUERIES = 6
    // 1.0.34: genre names that carry no signal (Bolbol files every
    // title under "انیمه"/"انیمیشن") — never used for matching or for
    // the server query. Compared after [normalizeGenreName].
    // 1.0.10: Filmjoo details — season probe cap (1..N until a season
    // returns zero episodes), title-candidate cap and hit-verification
    // cap for the mapping recovery, and the in-memory hit-cache cap.
    const val MAX_FILMJO0_SEASONS = 10
    const val MAX_FILMJO0_TITLE_CANDIDATES = 3
    const val MAX_FILMJO0_HITS_TO_VERIFY = 5
    const val MAX_FILMJO0_CACHED_HITS = 64
    // 1.0.10: legacy details — at most this many saved titles are
    // source-searched before giving up with NotFound.
    const val MAX_LEGACY_TITLE_CANDIDATES = 3
    // 1.0.12: Filmjoo reports an episode's file size as a raw string
    // ("450 MB", "1.2 GB", or a plain byte count — format unverified).
    val FILE_SIZE_PATTERN =
      Regex("""^([\d.]+)\s*([KMGT]?B)$""", RegexOption.IGNORE_CASE)
  }
}
