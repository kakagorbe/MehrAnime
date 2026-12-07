package com.example.data.repository

import com.example.data.local.db.dao.ComicChapterProgressDao
import com.example.data.local.db.dao.ComicContinueReadingDao
import com.example.data.local.db.entity.ComicChapterProgressEntity
import com.example.data.local.db.entity.ComicContinueReadingEntity
import com.example.data.remote.comic.ComicSourceClient
import com.example.data.remote.comic.parseComicId
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicChapterProgress
import com.example.domain.model.ComicContinueReading
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicListPage
import com.example.domain.model.ComicSummary
import com.example.domain.repository.ComicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 1.0.71: merged comics catalogue + local reading progress.
 *
 * The merge is deliberately simple and honest: every source the
 * filters allow is asked for the same page in parallel, and the
 * results interleave (newest-first feeds stay newest-first-ish
 * without pretending two catalogues share one clock). A source
 * that fails or runs out stops contributing; the page is an error
 * only when every allowed source failed. Adding a source later is
 * one client in [clients] — this file does not change (1.0.72
 * added four that way; only the genre merge learned their keys).
 */
class ComicRepositoryImpl(
  private val clients: List<ComicSourceClient>,
  private val continueReadingDao: ComicContinueReadingDao,
  private val chapterProgressDao: ComicChapterProgressDao,
) : ComicRepository {

  // 1.0.88: speed. Fifteen sources answered in parallel but
  // with no per-source cap (a hung source held the page up to
  // the 60 s call timeout), no cache (home row, see-all page 1
  // and every load-more re-ran the whole fan-out), and the
  // genre vocabulary refetched on every new ViewModel. Pages
  // are now capped, stragglers cut once enough sources
  // answered, merged pages cached briefly, the next page
  // prefetched, and the vocabulary cached for the process.
  // Merge, interleave and blacklist behaviour are unchanged —
  // a cut source reads exactly like a failed one did.
  private val pageCacheLock = Any()
  private val pageCache =
    LinkedHashMap<String, Pair<Long, ComicListPage>>()
  private val prefetchScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val prefetching = HashSet<String>()
  private var genreOptionsCache: List<ComicGenreOption>? = null

  private fun pageCacheKey(filters: ComicFilters, page: Int): String =
    filters.query.trim().lowercase() + "|" +
      (filters.type?.name ?: "") + "|" +
      filters.genres.map { it.label }.sorted().joinToString(",") + "|" +
      (filters.country?.name ?: "") + "|" +
      (filters.status?.name ?: "") + "|" +
      (filters.language?.name ?: "") + "|" +
      filters.sort.name + "|" + page

  private fun cachedPage(key: String): ComicListPage? =
    synchronized(pageCacheLock) {
      val entry = pageCache[key] ?: return@synchronized null
      if (System.currentTimeMillis() - entry.first >= PAGE_CACHE_TTL_MS) {
        pageCache.remove(key)
        null
      } else {
        entry.second
      }
    }

  private fun storePage(key: String, page: ComicListPage) {
    if (page.items.isEmpty()) return
    synchronized(pageCacheLock) {
      pageCache[key] = System.currentTimeMillis() to page
      while (pageCache.size > MAX_CACHED_PAGES) {
        pageCache.remove(pageCache.keys.first())
      }
    }
  }

  private fun prefetchNextPage(filters: ComicFilters, page: Int) {
    val key = pageCacheKey(filters, page + 1)
    if (cachedPage(key) != null) return
    val started = synchronized(pageCacheLock) { prefetching.add(key) }
    if (!started) return
    prefetchScope.launch {
      try {
        delay(PREFETCH_DELAY_MS)
        searchInternal(filters, page + 1, prefetchNext = false)
      } catch (_: Exception) {
        // Best effort only; the real load-more refetches.
      } finally {
        synchronized(pageCacheLock) { prefetching.remove(key) }
      }
    }
  }

  /** One source call with a cap; a timeout reads as its failure. */
  private suspend fun cappedComicPage(
    timeoutMs: Long,
    block: suspend () -> NetworkResult<ComicListPage>,
  ): NetworkResult<ComicListPage> =
    withTimeoutOrNull(timeoutMs) { block() }
      ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())

  /**
   * Await the source jobs without letting stragglers hold the
   * page: past the soft deadline, enough answered sources with
   * enough items cut the rest (they read as failed, as a
   * timeout did). Order is preserved for the interleave.
   */
  private suspend fun awaitComicJobs(
    jobs: List<Deferred<NetworkResult<ComicListPage>>>,
  ): List<NetworkResult<ComicListPage>> {
    val startedAtMs = System.currentTimeMillis()
    val minDone = (jobs.size * 2 + 2) / 3
    while (true) {
      val ready = jobs.filter { it.isCompleted }
      if (ready.size == jobs.size) break
      val elapsedMs = System.currentTimeMillis() - startedAtMs
      if (elapsedMs >= HARD_DEADLINE_MS) break
      if (elapsedMs >= SOFT_DEADLINE_MS && ready.size >= minDone) {
        val readyItems =
          ready.sumOf { job ->
            (job.await() as? NetworkResult.Success)?.data?.items?.size ?: 0
          }
        if (readyItems >= MIN_ITEMS_SOFT_DEADLINE) break
      }
      delay(DEADLINE_POLL_MS)
    }
    jobs.forEach { if (!it.isCompleted) it.cancel() }
    return jobs.map { job ->
      if (job.isCompleted && !job.isCancelled) {
        job.await()
      } else {
        NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
    }
  }

  override suspend fun getHomeRow(limit: Int): NetworkResult<List<ComicSummary>> =
    when (val result = search(ComicFilters(), page = 1)) {
      is NetworkResult.Success -> NetworkResult.Success(result.data.items.take(limit))
      is NetworkResult.Error -> result
    }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> =
    searchInternal(filters, page, prefetchNext = true)

  private suspend fun searchInternal(
    filters: ComicFilters,
    page: Int,
    prefetchNext: Boolean,
  ): NetworkResult<ComicListPage> {
    val cacheKey = pageCacheKey(filters, page)
    cachedPage(cacheKey)?.let { cached ->
      if (prefetchNext && cached.hasMore) {
        prefetchNextPage(filters, page)
      }
      return NetworkResult.Success(cached)
    }
    val active = clients.filter { it.supports(filters) }
    // 1.0.81: multi-genre coverage. Only four sources AND genres
    // natively; the other eleven serve one genre archive at a
    // time and used to drop out entirely, so most genre pairs
    // (the merged vocabulary is 628 options, mostly
    // source-specific) had NO serving source and returned empty
    // even though the intersection exists (Amin's vc81 bug).
    // Those sources now answer through the archive intersection
    // below: fetch each genre's archive pages and keep the items
    // present in every one — a real AND, never a faked match.
    // A typed query stays native-only: with a query most clients
    // search text and ignore the genre, so intersecting their
    // pages would fake the genre filter.
    val archiveClients =
      if (filters.genres.size > 1 && filters.query.isBlank()) {
        clients.filter { client ->
          client !in active &&
            filters.genres.all { genre ->
              client.supports(filters.copy(genres = setOf(genre)))
            }
        }
      } else {
        emptyList()
      }
    if (active.isEmpty() && archiveClients.isEmpty()) {
      return NetworkResult.Success(ComicListPage(items = emptyList(), hasMore = false))
    }
    val results =
      coroutineScope {
        val nativeJobs =
          active.map { client ->
            async {
              cappedComicPage(SOURCE_TIMEOUT_MS) {
                client.search(filters, page)
              }
            }
          }
        val archiveJobs =
          archiveClients.map { client ->
            async {
              cappedComicPage(ARCHIVE_TIMEOUT_MS) {
                archiveIntersection(client, filters, page)
              }
            }
          }
        awaitComicJobs(nativeJobs + archiveJobs)
      }
    val successes = results.filterIsInstance<NetworkResult.Success<ComicListPage>>()
    if (successes.isEmpty()) {
      val failure =
        results.filterIsInstance<NetworkResult.Error>().firstOrNull()?.failure
          ?: NetworkFailure.Unknown()
      return NetworkResult.Error(failure)
    }
    val merged = interleave(successes.map { it.data.items })
      .distinctBy { it.id }
      // 1.0.73: the nhentai-catalogue mirrors (and the other
      // doujin archives) carry the same galleries under different
      // ids, so id-dedupe alone shows the same work several times
      // in one merged page. A second pass on the normalised title
      // keeps the first (highest-priority source) copy. Titles
      // that normalise to nothing are never merged away.
      .distinctBy { item ->
        val key = titleDedupeKey(item.title)
        if (key.isBlank()) item.id else "title:$key"
      }
    val resultPage =
      ComicListPage(
        items = merged,
        hasMore = successes.any { it.data.hasMore },
      )
    storePage(cacheKey, resultPage)
    if (prefetchNext && resultPage.hasMore) {
      prefetchNextPage(filters, page)
    }
    return NetworkResult.Success(resultPage)
  }

  /**
   * 1.0.81: one single-archive source's multi-genre AND. Fetches
   * a window of archive pages per genre (round by round, stopping
   * once the intersection is usefully full) and keeps the items
   * whose id appears in EVERY genre's archive. Page N reads the
   * Nth window, so paging walks deeper into the archives.
   * Live-verified 2026-12-07: e.g. big-breasts + sole-female
   * intersects to 34 ids within 4 pages on 3hentai and 36 on
   * hentaifox, where the old code returned nothing from them.
   * Blacklist filtering already happened inside each archive
   * page, so the intersection inherits it unchanged.
   */
  private suspend fun archiveIntersection(
    client: ComicSourceClient,
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    val genres = filters.genres.toList()
    val startPage = (page.coerceAtLeast(1) - 1) * ARCHIVE_WINDOW_PAGES + 1
    val perGenreItems = genres.map { ArrayList<ComicSummary>() }
    var anySuccess = false
    var hasMore = false
    var firstFailure: NetworkFailure? = null
    var intersection: List<ComicSummary> = emptyList()
    for (round in 0 until ARCHIVE_WINDOW_PAGES) {
      val roundResults =
        coroutineScope {
          genres
            .map { genre ->
              async {
                cappedComicPage(SOURCE_TIMEOUT_MS) {
                  client.search(
                    filters.copy(genres = setOf(genre)),
                    startPage + round,
                  )
                }
              }
            }
            .map { it.await() }
        }
      var roundHasMore = false
      roundResults.forEachIndexed { index, result ->
        when (result) {
          is NetworkResult.Success -> {
            anySuccess = true
            perGenreItems[index].addAll(result.data.items)
            if (result.data.hasMore) roundHasMore = true
          }
          is NetworkResult.Error -> {
            if (firstFailure == null) firstFailure = result.failure
          }
        }
      }
      hasMore = roundHasMore
      val otherIdSets =
        perGenreItems.drop(1).map { items -> items.map { it.id }.toSet() }
      intersection =
        perGenreItems.first()
          .distinctBy { it.id }
          .filter { item -> otherIdSets.all { item.id in it } }
      if (intersection.size >= ARCHIVE_INTERSECTION_TARGET) break
      if (!roundHasMore) break
    }
    if (!anySuccess) {
      return NetworkResult.Error(firstFailure ?: NetworkFailure.Unknown())
    }
    return NetworkResult.Success(
      ComicListPage(items = intersection, hasMore = hasMore)
    )
  }

  override suspend fun getGenreOptions(): NetworkResult<List<ComicGenreOption>> {
    // 1.0.88: the merged vocabulary is process-cached after the
    // first success; each source is capped so one hung client
    // cannot hold the filter sheet (completeness still wins
    // over the straggler cut here — no cut, only the cap).
    genreOptionsCache?.let { return NetworkResult.Success(it) }
    val results =
      coroutineScope {
        clients.map { client ->
          async {
            withTimeoutOrNull(SOURCE_TIMEOUT_MS) { client.genreOptions() }
              ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
          }
        }
          .map { it.await() }
      }
    val successes =
      results.filterIsInstance<NetworkResult.Success<List<ComicGenreOption>>>()
    if (successes.isEmpty()) {
      val failure =
        results.filterIsInstance<NetworkResult.Error>().firstOrNull()?.failure
          ?: NetworkFailure.Unknown()
      return NetworkResult.Error(failure)
    }
    // One option per genre: a genre several sources know carries
    // every source key, so picking it searches all of them. Labels
    // are normalised for the merge only (e-hentai namespaces and
    // 3hentai's "(female)"/"(male)" suffixes name the same genre
    // the other sources list plainly); the shown label stays the
    // first source's own wording.
    val byLabel = LinkedHashMap<String, ComicGenreOption>()
    for (option in successes.flatMap { it.data }) {
      val key = genreMergeKey(option.label)
      val existing = byLabel[key]
      byLabel[key] =
        if (existing == null) {
          option
        } else {
          existing.copy(
            nhentaiTagId = existing.nhentaiTagId ?: option.nhentaiTagId,
            nhentaiTagName = existing.nhentaiTagName ?: option.nhentaiTagName,
            manhwaSlug = existing.manhwaSlug ?: option.manhwaSlug,
            ehentaiTag = existing.ehentaiTag ?: option.ehentaiTag,
            threeHentaiSlug = existing.threeHentaiSlug ?: option.threeHentaiSlug,
            hentaiFoxSlug = existing.hentaiFoxSlug ?: option.hentaiFoxSlug,
            mangaDistrictSlug =
              existing.mangaDistrictSlug ?: option.mangaDistrictSlug,
            doujinsTagId = existing.doujinsTagId ?: option.doujinsTagId,
            imhentaiSlug = existing.imhentaiSlug ?: option.imhentaiSlug,
            nhentaiToSlug = existing.nhentaiToSlug ?: option.nhentaiToSlug,
            nhentaiXxxSlug = existing.nhentaiXxxSlug ?: option.nhentaiXxxSlug,
            hentaiEraSlug = existing.hentaiEraSlug ?: option.hentaiEraSlug,
            multpornSlug = existing.multpornSlug ?: option.multpornSlug,
            hentaiReadSlug =
              existing.hentaiReadSlug ?: option.hentaiReadSlug,
            threeHentaiToSlug =
              existing.threeHentaiToSlug ?: option.threeHentaiToSlug,
            hdPornComicsSlug =
              existing.hdPornComicsSlug ?: option.hdPornComicsSlug,
          )
        }
    }
    // imhentai.to and nhentai.to publish no popular-tags page, so
    // their clients return no vocabulary of their own; both use
    // the standard nhentai tag slugs, so an option merged from
    // the other sources gets their slug by slugifying the label.
    // 1.0.74: 3hentai.to and hentairead share that tag-slug
    // vocabulary. A slug that does not exist there simply
    // returns an empty page from that source — the merge never
    // fakes a match.
    val completed = byLabel.values.map { option ->
      val slug = genreSlugOf(option.label)
      option.copy(
        imhentaiSlug = option.imhentaiSlug ?: slug,
        nhentaiToSlug = option.nhentaiToSlug ?: slug,
        threeHentaiToSlug = option.threeHentaiToSlug ?: slug,
        hentaiReadSlug = option.hentaiReadSlug ?: slug,
      )
    }
    val sorted = completed.sortedBy { it.label.lowercase() }
    genreOptionsCache = sorted
    return NetworkResult.Success(sorted)
  }

  override suspend fun getDetails(comicId: String): NetworkResult<ComicDetails> {
    val (kind, sourceKey) =
      parseComicId(comicId) ?: return NetworkResult.Error(NetworkFailure.NotFound())
    val client =
      clients.firstOrNull { it.kind == kind }
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
    return client.details(sourceKey)
  }

  override suspend fun getChapter(
    comicId: String,
    chapterId: String,
  ): NetworkResult<ComicChapterContent> {
    val (kind, sourceKey) =
      parseComicId(comicId) ?: return NetworkResult.Error(NetworkFailure.NotFound())
    val client =
      clients.firstOrNull { it.kind == kind }
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
    return client.chapter(sourceKey, chapterId)
  }

  override fun observeContinueReading(
    limit: Int,
  ): Flow<List<ComicContinueReading>> =
    continueReadingDao.observeRecent(limit).map { rows ->
      rows.map { row ->
        ComicContinueReading(
          comicId = row.comicId,
          title = row.title,
          coverUrl = row.coverUrl,
          chapterId = row.chapterId,
          chapterTitle = row.chapterTitle,
          pageIndex = row.pageIndex,
          pageCount = row.pageCount,
          updatedAtEpochMs = row.updatedAtEpochMs,
        )
      }
    }

  override fun observeChapterProgress(
    comicId: String,
  ): Flow<List<ComicChapterProgress>> =
    chapterProgressDao.observeForComic(comicId).map { rows ->
      rows.map { row ->
        ComicChapterProgress(
          comicId = row.comicId,
          chapterId = row.chapterId,
          pageIndex = row.pageIndex,
          pageCount = row.pageCount,
          updatedAtEpochMs = row.updatedAtEpochMs,
        )
      }
    }

  override suspend fun getContinueReading(comicId: String): ComicContinueReading? =
    continueReadingDao.getForComic(comicId)?.let { row ->
      ComicContinueReading(
        comicId = row.comicId,
        title = row.title,
        coverUrl = row.coverUrl,
        chapterId = row.chapterId,
        chapterTitle = row.chapterTitle,
        pageIndex = row.pageIndex,
        pageCount = row.pageCount,
        updatedAtEpochMs = row.updatedAtEpochMs,
      )
    }

  override suspend fun saveProgress(
    details: ComicDetails,
    chapterId: String,
    chapterTitle: String,
    pageIndex: Int,
    pageCount: Int,
  ) {
    val now = System.currentTimeMillis()
    chapterProgressDao.upsert(
      ComicChapterProgressEntity(
        comicId = details.summary.id,
        chapterId = chapterId,
        pageIndex = pageIndex,
        pageCount = pageCount,
        updatedAtEpochMs = now,
      )
    )
    continueReadingDao.upsert(
      ComicContinueReadingEntity(
        comicId = details.summary.id,
        title = details.summary.title,
        coverUrl = details.summary.coverUrl,
        chapterId = chapterId,
        chapterTitle = chapterTitle,
        pageIndex = pageIndex,
        pageCount = pageCount,
        updatedAtEpochMs = now,
      )
    )
  }

  override suspend fun removeFromHistory(comicId: String) {
    continueReadingDao.deleteByComicId(comicId)
  }

  /**
   * Merge key for one genre label: lowercased, e-hentai namespace
   * prefix ("female:", "male:", "other:", …) and 3hentai's
   * trailing "(female)"/"(male)" stripped, so the same genre from
   * different vocabularies lands on one filter chip.
   */
  private fun genreMergeKey(label: String): String {
    var key = label.trim().lowercase()
    val colon = key.indexOf(':')
    if (colon in 1..12) key = key.substring(colon + 1).trim()
    for (suffix in listOf(" (female)", " (male)")) {
      if (key.endsWith(suffix)) key = key.dropLast(suffix.length).trim()
    }
    return key
  }

  /** Label -> nhentai-style tag slug ("Big Breasts" -> "big-breasts"). */
  private fun genreSlugOf(label: String): String? {
    val slug = genreMergeKey(label)
      .replace(Regex("[^a-z0-9]+"), "-")
      .trim('-')
    return slug.takeIf { it.isNotBlank() }
  }

  /**
   * Cross-source duplicate key for one title: bracketed segments
   * (artist credits, [English], [Digital], parody in parentheses)
   * and punctuation are dropped, so the same gallery listed by
   * several mirrors under slightly different titles still lands
   * on one key. The remaining words must match exactly.
   */
  private fun titleDedupeKey(title: String): String {
    val withoutBrackets = title
      .replace(Regex("\\[[^\\]]*\\]"), " ")
      .replace(Regex("\\([^)]*\\)"), " ")
    return withoutBrackets.lowercase()
      .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
      .trim()
      .replace(Regex("\\s+"), " ")
  }

  private companion object {
    // 1.0.81: archive-intersection window — up to 4 archive pages
    // per genre per UI page, stopping early once 12 intersecting
    // items are in hand.
    const val ARCHIVE_WINDOW_PAGES = 4
    const val ARCHIVE_INTERSECTION_TARGET = 12
    // 1.0.88: caps, straggler cut, page cache (see class head).
    const val SOURCE_TIMEOUT_MS = 20_000L
    const val ARCHIVE_TIMEOUT_MS = 40_000L
    const val SOFT_DEADLINE_MS = 9_000L
    const val HARD_DEADLINE_MS = 40_000L
    const val MIN_ITEMS_SOFT_DEADLINE = 60
    const val DEADLINE_POLL_MS = 100L
    const val PAGE_CACHE_TTL_MS = 5L * 60L * 1000L
    const val MAX_CACHED_PAGES = 24
    const val PREFETCH_DELAY_MS = 1_500L
  }

  /** Round-robin merge: a1, b1, a2, b2, … (order inside a source kept). */
  private fun interleave(lists: List<List<ComicSummary>>): List<ComicSummary> {
    val out = ArrayList<ComicSummary>(lists.sumOf { it.size })
    var index = 0
    while (lists.any { index < it.size }) {
      for (list in lists) {
        if (index < list.size) out.add(list[index])
      }
      index++
    }
    return out
  }
}
