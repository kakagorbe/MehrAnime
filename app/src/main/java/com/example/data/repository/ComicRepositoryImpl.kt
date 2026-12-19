package com.example.data.repository

import com.example.data.download.ComicDownloadStore
import com.example.data.local.db.dao.ComicChapterProgressDao
import com.example.data.local.db.dao.ComicContinueReadingDao
import com.example.data.local.db.dao.ComicDownloadDao
import com.example.data.local.db.entity.ComicChapterProgressEntity
import com.example.data.local.db.entity.ComicContinueReadingEntity
import com.example.data.remote.anilist.CoilImageConfig
import com.example.data.remote.comic.ComicSourceClient
import com.example.data.remote.comic.ComicVocabulary
import com.example.data.remote.comic.comicIdOf
import com.example.data.remote.comic.parseComicId
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.TitleNormalizer
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicChapterProgress
import com.example.domain.model.ComicContinueReading
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicListPage
import com.example.domain.model.ComicSort
import com.example.domain.model.ComicSourceKind
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicTagGroup
import com.example.domain.model.ComicTagRef
import com.example.domain.repository.ComicRepository
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 1.0.71: merged comics catalogue + local reading progress.
 *
 * The merge is deliberately simple and honest: every source the
 * filters allow is asked for the same page in parallel. fix234
 * separates the two priorities the old round-robin interleave
 * mixed together: title dedupe keeps the copy from the
 * highest-priority source in the chain, while display order on
 * a newest-first browse (home row / see-all / genre newest) is
 * the work's real date where a card carries one. Cards with no
 * date are placed by a position-calibrated estimate (see
 * orderMerged) so a dateless source is never exiled from the
 * home row, and no estimate is ever written into a summary.
 * Popular order and typed-query order keep the old interleave
 * exactly — popular stays popular, search stays relevance-led.
 * A source that fails or runs out stops contributing; the page
 * is an error
 * only when every allowed source failed. Adding a source later is
 * one client in [clients] — this file does not change (1.0.72
 * added four that way; only the genre merge learned their keys).
 */
class ComicRepositoryImpl(
  private val clients: List<ComicSourceClient>,
  private val continueReadingDao: ComicContinueReadingDao,
  private val chapterProgressDao: ComicChapterProgressDao,
  private val vocabularyCacheDir: File? = null,
  // fix220: downloaded chapters (offline reading). Nullable so
  // other call sites keep compiling; without them details and
  // the reader are network-only, exactly as before.
  private val comicDownloadDao: ComicDownloadDao? = null,
  private val filesDir: File? = null,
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
  // fix215: definitive multi-genre proof verdicts (proven /
  // rejected), LRU-capped; key = comic id + picked genre keys +
  // expected refs, so a verdict never leaks across genre sets.
  private val proofCacheLock = Any()
  private val proofCache =
    LinkedHashMap<String, Boolean>(16, 0.75f, true)
  // fix228: last-seen cards, so a dead source's details
  // can be looked up by its known title on other sources.
  private val knownSummariesLock = Any()
  private val knownSummaries =
    LinkedHashMap<String, ComicSummary>()
  // fix228: proven cross-source substitute per original
  // id (same title key), remembered for the chapter open.
  private val fallbackByOriginalId =
    LinkedHashMap<String, ComicSummary>()
  // fix230: proven substitute details shared between the
  // details page and the reader (they used to fan out
  // twice), plus a short negative cache so a dead title
  // does not re-search every source on every open.
  private val fallbackLock = Any()
  private val fallbackCache =
    LinkedHashMap<String, Pair<Long, ComicDetails?>>()
  private val fallbackInFlight =
    HashMap<String, Deferred<ComicDetails?>>()
  private var genreOptionsCache: List<ComicGenreOption>? = null
  private var genreOptionsCacheAtMs: Long = 0L
  private var vocabularyRefreshing = false

  private fun pageCacheKey(filters: ComicFilters, page: Int): String =
    filters.query.trim().lowercase() + "|" +
      (filters.type?.name ?: "") + "|" +
      filters.genres.map { it.key }.sorted().joinToString(",") + "|" +
      (filters.country?.name ?: "") + "|" +
      (filters.status?.name ?: "") + "|" +
      (filters.language?.name ?: "") + "|" +
      filters.sort.name + "|" + page

  // fix212: Pair.first is the entry's EXPIRY — a complete page
  // (every source answered) keeps 5 min, an incomplete one
  // (cut/failed source) only 60 s, so a slow source's newest
  // chapter surfaces on the next load.
  private fun cachedPage(key: String): ComicListPage? =
    synchronized(pageCacheLock) {
      val entry = pageCache[key] ?: return@synchronized null
      if (System.currentTimeMillis() >= entry.first) {
        pageCache.remove(key)
        null
      } else {
        entry.second
      }
    }

  private fun storePage(
    key: String,
    page: ComicListPage,
    complete: Boolean = true,
  ) {
    if (page.items.isEmpty()) return
    synchronized(pageCacheLock) {
      pageCache[key] =
        System.currentTimeMillis() +
          (if (complete) PAGE_CACHE_TTL_MS
          else INCOMPLETE_PAGE_TTL_MS) to page
      while (pageCache.size > MAX_CACHED_PAGES) {
        pageCache.remove(pageCache.keys.first())
      }
    }
  }

  private fun prefetchNextPage(filters: ComicFilters, page: Int) {
    // fix258: Data Saver means no speculative downloads — the
    // next page loads when the user actually scrolls to it.
    if (CoilImageConfig.isDataSaverEnabled) return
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

  override suspend fun getHomeRow(
    limit: Int,
    forceRefresh: Boolean,
  ): NetworkResult<List<ComicSummary>> =
    when (
      val result = search(ComicFilters(), page = 1, forceRefresh)
    ) {
      is NetworkResult.Success -> NetworkResult.Success(result.data.items.take(limit))
      is NetworkResult.Error -> result
    }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
    forceRefresh: Boolean,
  ): NetworkResult<ComicListPage> =
    searchInternal(filters, page, prefetchNext = true, forceRefresh)

  private suspend fun searchInternal(
    filters: ComicFilters,
    page: Int,
    prefetchNext: Boolean,
    forceRefresh: Boolean = false,
  ): NetworkResult<ComicListPage> {
    val cacheKey = pageCacheKey(filters, page)
    if (!forceRefresh) cachedPage(cacheKey)?.let { cached ->
      if (prefetchNext && cached.hasMore) {
        prefetchNextPage(filters, page)
      }
      return NetworkResult.Success(cached)
    }
    val multiGenre = filters.genres.size > 1
    val supported = clients.filter { it.supports(filters) }
    // fix215: on a multi-genre search a native source stays
    // native only when its AND is proven another way (manhwa18's
    // internal check) or it can state the evidence refs a match
    // must carry (expectedTagRefs) for the verification below.
    // A native source that can do neither is demoted to the
    // archive intersection — which proves AND by construction —
    // or, with a typed query (where intersection would fake the
    // genre filter), left out honestly. Single-genre and plain
    // browsing are untouched.
    val active =
      if (!multiGenre) {
        supported
      } else {
        supported.filter { client ->
          client.kind == ComicSourceKind.MANHWA18 ||
            client.expectedTagRefs(filters.genres)
              ?.let { normalizeTagRefs(it) }
              ?.isNotEmpty() == true
        }
      }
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
    // fix215: keep each page's provenance (client + archive or
    // native) so multi-genre verification knows which items are
    // already proven and which client can prove the rest.
    val jobClients =
      active.map { it to false } + archiveClients.map { it to true }
    val successPages =
      jobClients.zip(results).mapNotNull { (clientAndArchive, result) ->
        (result as? NetworkResult.Success<ComicListPage>)?.let {
          Triple(clientAndArchive.first, clientAndArchive.second, it.data)
        }
      }
    if (successPages.isEmpty()) {
      val failure =
        results.filterIsInstance<NetworkResult.Error>().firstOrNull()?.failure
          ?: NetworkFailure.Unknown()
      return NetworkResult.Error(failure)
    }
    // fix234: keep each candidate's three separate ranks —
    // chain priority (dedupe winner), position inside its own
    // source page (freshness evidence for dateless cards) and
    // round-robin display index (the old order, kept for
    // popular / typed-query pages and as the final tiebreak).
    // fix258: interleave + dedupe-by-id + priority sort over
    // every source page is pure CPU work; off the main thread.
    // Same candidates, same order.
    val candidates =
      withContext(Dispatchers.Default) {
        val perSource =
          successPages.map { (client, archive, pageData) ->
            // fix218: a card with no cover or no title is a black
            // card — drop it here, once, for every source, before
            // dedupe (so a covered same-title copy from another
            // source survives). hasMore below still comes from the
            // raw pages, so paging never stalls on a dropped card.
            // fix252: a card whose id does not route back to its
            // own source (blank / unknown prefix / mismatched
            // sourceKey) drops here too — it used to render and
            // its click could only ever NotFound.
            pageData.items
              .filter {
                !it.coverUrl.isNullOrBlank() && it.title.isNotBlank() &&
                  hasValidComicId(it)
              }
              .mapIndexed { position, item ->
                ComicCandidate(
                  item = item,
                  client = client,
                  provenByConstruction =
                    archive || client.kind == ComicSourceKind.MANHWA18,
                  priority = clients.indexOf(client),
                  sourcePosition = position,
                  displayIndex = Int.MAX_VALUE,
                )
              }
          }
        val displayIndexById =
          interleave(perSource)
            .distinctBy { it.item.id }
            .mapIndexed { index, candidate -> candidate.item.id to index }
            .toMap()
        // Chain order from here on: grouping, multi-genre proof
        // attempts and dedupe all meet the highest-priority copy
        // of a work first. Display order is decided at the end.
          perSource.flatten()
            .map { candidate ->
              candidate.copy(
                displayIndex =
                  displayIndexById[candidate.item.id] ?: Int.MAX_VALUE
              )
            }
            .distinctBy { it.item.id }
            .sortedWith(
              compareBy<ComicCandidate> { it.priority }
                .thenBy { it.sourcePosition }
            )
      }
    // fix215: verify the multi-genre AND before title dedupe, so
    // a same-title group keeps its first PROVEN copy instead of
    // whichever copy happened to merge first.
    val verification =
      if (multiGenre) {
        verifyMultiGenre(candidates, filters)
      } else {
        null
      }
    // fix230: every verified candidate is remembered BEFORE
    // dedupe, so a copy the merge hides can still be looked
    // up by title when it is opened from downloads/library
    // after a restart (its title was unknown before, and the
    // cross-source fallback never even started).
    rememberSummaries(candidates.map { it.item })
    // 1.0.73: the nhentai-catalogue mirrors (and the other
    // doujin archives) carry the same galleries under different
    // ids, so id-dedupe alone shows the same work several times
    // in one merged page. A second pass on the normalised title
    // keeps the highest-priority copy (fix234). Titles that
    // normalise to nothing
    // are never merged away. fix230: the hidden copies are no
    // longer thrown away whole — their covers ride on the
    // winner as sequential fallbacks, in client-priority
    // order, at zero extra requests. Multi-genre pages
    // already collapsed each group inside verification,
    // where only cheaply-proven copies donate covers.
    // fix258: title dedupe + final ordering off main too.
    val (mergedResult, merged) =
      withContext(Dispatchers.Default) {
        val result = verification ?: dedupeWithCoverFallbacks(candidates)
        result to orderMerged(result, candidates, filters)
      }
    val resultPage =
      ComicListPage(
        items = merged,
        hasMore = successPages.any { it.third.hasMore },
        incomplete = mergedResult.incomplete,
      )
    // fix215: a page whose verification dropped unchecked
    // candidates caches only briefly (the incomplete TTL), so
    // the next load retries them instead of serving the short
    // page for the full complete-page TTL.
    rememberSummaries(merged)
    storePage(
      cacheKey,
      resultPage,
      successPages.size == results.size && !mergedResult.incomplete,
    )
    if (prefetchNext && resultPage.hasMore) {
      prefetchNextPage(filters, page)
    }
    return NetworkResult.Success(resultPage)
  }

  /** fix215: one merged candidate with its proof provenance. */
  private data class ComicCandidate(
    val item: ComicSummary,
    val client: ComicSourceClient,
    /** Archive-intersection / manhwa18: AND already proven. */
    val provenByConstruction: Boolean,
    /** fix234: index in [clients] — the dedupe priority. */
    val priority: Int,
    /** fix234: rank inside its own source page (0 = first). */
    val sourcePosition: Int,
    /** fix234: round-robin rank — the pre-fix234 display order. */
    val displayIndex: Int,
  )

  /**
   * fix234: ordering evidence for one deduped work, kept apart
   * from the summary itself so no other copy's date or rank is
   * ever written into the winner's shown fields. [dateEpochSec]
   * is the newest sane card date among the copies that may
   * speak for the work; [bestSourcePosition] / [displayIndex]
   * are the best ranks among those same copies.
   */
  private data class ComicOrderKey(
    val dateEpochSec: Long?,
    val bestSourcePosition: Int,
    val displayIndex: Int,
  )

  private data class ComicVerification(
    val items: List<ComicSummary>,
    val incomplete: Boolean,
    /** fix234: ordering evidence by winner id. */
    val orderKeys: Map<String, ComicOrderKey> = emptyMap(),
  )

  /** Sane card date: positive, not more than a day ahead. */
  private fun saneDateEpochSec(value: Long?): Long? {
    val date = value ?: return null
    val nowSec = System.currentTimeMillis() / 1000L
    if (date <= 0L || date > nowSec + 86_400L) return null
    return minOf(date, nowSec)
  }

  private fun orderKeyOf(
    copies: List<ComicCandidate>,
  ): ComicOrderKey =
    ComicOrderKey(
      dateEpochSec =
        copies.mapNotNull { saneDateEpochSec(it.item.updatedAtEpochSec) }
          .maxOrNull(),
      bestSourcePosition =
        copies.minOfOrNull { it.sourcePosition } ?: Int.MAX_VALUE,
      displayIndex =
        copies.minOfOrNull { it.displayIndex } ?: Int.MAX_VALUE,
    )

  /**
   * fix234 display order, decided once for the merged page.
   *
   * Popular sort and typed queries keep the exact old
   * round-robin order (by the group's best display index), so
   * popular stays the sources' popular order and search stays
   * relevance-led. A newest-first browse with no query sorts
   * by real card date, newest first. A work whose copies carry
   * no date gets an ordering-only estimate: the median real
   * date of dated cards at the same source-page position on
   * this page (nearest position with data, forced monotonic),
   * so a fresh dateless card still lands near the top and a
   * dated months-old card sinks below it — while no source is
   * exiled from the home row just for not printing dates.
   * With no dated card on the page at all, the old order
   * stands unchanged. Ties break real-date-before-estimate,
   * then by the old display index, so the order is stable.
   */
  private fun orderMerged(
    result: ComicVerification,
    candidates: List<ComicCandidate>,
    filters: ComicFilters,
  ): List<ComicSummary> {
    fun keyOf(item: ComicSummary): ComicOrderKey =
      result.orderKeys[item.id]
        ?: ComicOrderKey(
          dateEpochSec = saneDateEpochSec(item.updatedAtEpochSec),
          bestSourcePosition = Int.MAX_VALUE,
          displayIndex = Int.MAX_VALUE,
        )
    if (filters.sort == ComicSort.POPULAR) {
      // fix236: one honest popular unit across sources —
      // the work's best rank inside a source's own popular
      // feed (views, likes or the site's top order, whatever
      // that source really sorts by). Raw views/favorites
      // exist on only a few cards, so a numeric sort would
      // exile the rest; rank invents no number and no source
      // drops out. Ties keep the old round-robin order.
      return result.items.sortedWith(
        compareBy<ComicSummary> { keyOf(it).bestSourcePosition }
          .thenBy { keyOf(it).displayIndex },
      )
    }
    if (filters.query.isNotBlank()) {
      // fix236: typed search — relevance band first, then
      // freshness (newest copy date); round-robin tiebreak.
      // fix258: normalize the query once, not per card.
      val normalizedQuery =
        TitleNormalizer.normalizeSearchText(filters.query)
      return TitleNormalizer.rankByRelevanceThenFreshness(
        result.items.sortedBy { keyOf(it).displayIndex },
        score = {
          TitleNormalizer.scoreNormalized(
            normalizedQuery = normalizedQuery,
            normalizedTitle =
              TitleNormalizer.normalizeSearchText(it.title),
            rawQuery = filters.query,
            rawTitle = it.title,
          )
        },
        dateEpochSec = { keyOf(it).dateEpochSec },
      )
    }
    val datesByPosition =
      candidates.groupBy { it.sourcePosition }
        .mapValues { (_, atPosition) ->
          atPosition
            .mapNotNull { saneDateEpochSec(it.item.updatedAtEpochSec) }
            .sorted()
        }
        .filterValues { it.isNotEmpty() }
    if (datesByPosition.isEmpty()) {
      return result.items.sortedBy { keyOf(it).displayIndex }
    }
    val maxPosition =
      maxOf(
        datesByPosition.keys.max(),
        result.items.maxOfOrNull { keyOf(it).bestSourcePosition }
          ?.takeIf { it != Int.MAX_VALUE } ?: 0,
      )
    // Median real date per source position (upper of the two
    // middle values on an even count, so one slow dated source
    // cannot drag every dateless card down with it — the old
    // interleave also placed a dateless first card in the top
    // round), nearest-filled, then forced
    // non-increasing so a deeper card never estimates fresher
    // than a shallower one.
    val estimateByPosition = LongArray(maxPosition + 1)
    var lastKnown: Long? = null
    for (position in 0..maxPosition) {
      val dates = datesByPosition[position]
      if (dates != null) {
        lastKnown = dates[dates.size / 2]
      }
      estimateByPosition[position] = lastKnown ?: Long.MAX_VALUE
    }
    var nextKnown: Long? = null
    for (position in maxPosition downTo 0) {
      if (estimateByPosition[position] == Long.MAX_VALUE) {
        estimateByPosition[position] = nextKnown ?: 0L
      } else {
        nextKnown = estimateByPosition[position]
      }
    }
    for (position in 1..maxPosition) {
      if (estimateByPosition[position] >
        estimateByPosition[position - 1]
      ) {
        estimateByPosition[position] =
          estimateByPosition[position - 1]
      }
    }
    fun sortDate(item: ComicSummary): Long {
      val key = keyOf(item)
      key.dateEpochSec?.let { return it }
      val position =
        key.bestSourcePosition.coerceIn(0, maxPosition)
      return estimateByPosition[position]
    }
    return result.items.sortedWith(
      compareByDescending<ComicSummary> { sortDate(it) }
        .thenBy { if (keyOf(it).dateEpochSec != null) 0 else 1 }
        .thenBy { keyOf(it).displayIndex }
    )
  }

  /**
   * fix215: prove the multi-genre AND for native candidates
   * whose source cannot be trusted to AND every dimension
   * server-side. Candidates group by the title-dedupe key; a
   * group keeps its first proven copy (proven by construction,
   * by complete/partial card evidence carrying every expected
   * ref, or by a cached verdict). Otherwise the details page
   * of up to two copies per title decides: every expected ref
   * present proves, a complete tag set missing one rejects,
   * anything else (error, timeout, partial evidence) is
   * unknown. Rejected and unknown groups drop — never faked
   * into the page — and unknown/cap-dropped groups mark the
   * page incomplete so it caches only briefly while hasMore
   * stays. Details checks run at most
   * [MULTI_GENRE_DETAILS_PARALLELISM] at once, each capped at
   * [MULTI_GENRE_DETAILS_TIMEOUT_MS], at most
   * [MULTI_GENRE_MAX_CHECKS_PER_PAGE] per page; definitive
   * verdicts cache in an LRU of [PROOF_CACHE_MAX_ENTRIES].
   * Comparison is on normalized (dimension, key) pairs only,
   * so a parody never matches a same-named tag and e-hentai
   * female/male namespaces never mix.
   */
  private suspend fun verifyMultiGenre(
    candidates: List<ComicCandidate>,
    filters: ComicFilters,
  ): ComicVerification {
    // Precomputed before the parallel group checks: the map is
    // only read inside them, never written concurrently.
    val expectedByKind =
      clients.associate { client ->
        client.kind to
          client.expectedTagRefs(filters.genres)
            ?.let { normalizeTagRefs(it) }
            ?.takeIf { it.isNotEmpty() }
      }
    fun expectedFor(client: ComicSourceClient): Set<ComicTagRef>? =
      expectedByKind[client.kind]
    val groups = LinkedHashMap<String, MutableList<ComicCandidate>>()
    for (candidate in candidates) {
      val key = titleDedupeKey(candidate.item.title)
      val groupKey =
        if (key.isBlank()) candidate.item.id else "title:$key"
      groups.getOrPut(groupKey) { ArrayList() }.add(candidate)
    }
    val checksStarted = AtomicInteger(0)
    val incomplete = AtomicBoolean(false)
    val semaphore = Semaphore(MULTI_GENRE_DETAILS_PARALLELISM)
    val chosen =
      coroutineScope {
        groups.values.map { group ->
          async {
            chooseVerifiedCandidate(
              group = group,
              filters = filters,
              expectedFor = ::expectedFor,
              semaphore = semaphore,
              checksStarted = checksStarted,
              incomplete = incomplete,
            )
          }
        }.map { it.await() }
      }
    val winners = chosen.filterNotNull()
    return ComicVerification(
      items = winners.map { it.first },
      incomplete = incomplete.get(),
      orderKeys = winners.associate { it.first.id to it.second },
    )
  }

  private suspend fun chooseVerifiedCandidate(
    group: List<ComicCandidate>,
    filters: ComicFilters,
    expectedFor: (ComicSourceClient) -> Set<ComicTagRef>?,
    semaphore: Semaphore,
    checksStarted: AtomicInteger,
    incomplete: AtomicBoolean,
  ): Pair<ComicSummary, ComicOrderKey>? {
    // fix230: a copy proven without a details call (by
    // construction, card evidence, or a cached verdict) may
    // donate its cover to the winner. An unproven copy never
    // does — its cover could belong to a same-title work
    // outside the picked genres.
    fun cheapProven(candidate: ComicCandidate): Boolean {
      if (candidate.provenByConstruction) return true
      val expected = expectedFor(candidate.client) ?: return false
      val cardRefs =
        candidate.item.tagRefs?.let { normalizeTagRefs(it) }
      if (cardRefs != null && cardRefs.containsAll(expected)) {
        return true
      }
      return cachedProof(candidate, filters, expected) == true
    }
    fun winner(
      candidate: ComicCandidate,
    ): Pair<ComicSummary, ComicOrderKey> {
      // fix234: only copies that may speak for this work in
      // this genre set (the winner plus cheaply-proven copies)
      // donate ordering evidence — an unproven same-title copy
      // could be a different work outside the picked genres.
      val speakers =
        group.filter {
          it.item.id == candidate.item.id || cheapProven(it)
        }
      val summary =
        withCoverFallbacks(
          candidate.item,
          speakers
            .filter { it.item.id != candidate.item.id }
            .sortedWith(
              compareBy<ComicCandidate> { it.priority }
                .thenBy { it.sourcePosition }
            )
            .map { it.item },
        )
      return summary to orderKeyOf(speakers)
    }
    // First proven copy wins: by construction, by card evidence
    // carrying every expected ref, or by a cached verdict.
    for (candidate in group) {
      if (candidate.provenByConstruction) return winner(candidate)
      val expected = expectedFor(candidate.client) ?: continue
      val cardRefs = candidate.item.tagRefs?.let { normalizeTagRefs(it) }
      if (cardRefs != null && cardRefs.containsAll(expected)) {
        return winner(candidate)
      }
      if (cachedProof(candidate, filters, expected) == true) {
        return winner(candidate)
      }
    }
    var attempts = 0
    for (candidate in group) {
      if (attempts >= MULTI_GENRE_MAX_ATTEMPTS_PER_TITLE) break
      if (candidate.provenByConstruction) continue
      val expected = expectedFor(candidate.client) ?: continue
      val cardRefs = candidate.item.tagRefs?.let { normalizeTagRefs(it) }
      // A complete card tag set missing an expected ref is a
      // definitive rejection — no details call needed.
      if (candidate.item.tagRefsComplete &&
        cardRefs != null &&
        !cardRefs.containsAll(expected)
      ) {
        continue
      }
      if (cachedProof(candidate, filters, expected) == false) continue
      if (checksStarted.incrementAndGet() >
        MULTI_GENRE_MAX_CHECKS_PER_PAGE
      ) {
        // Unchecked because of the cap: drop the title, keep
        // hasMore, mark the page incomplete (short cache TTL).
        incomplete.set(true)
        return null
      }
      attempts += 1
      val details =
        try {
          semaphore.withPermit {
            withTimeoutOrNull(MULTI_GENRE_DETAILS_TIMEOUT_MS) {
              candidate.client.details(candidate.item.sourceKey)
            }
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
      val summary =
        (details as? NetworkResult.Success<ComicDetails>)
          ?.data?.summary
      if (summary == null || summary.id != candidate.item.id) {
        incomplete.set(true)
        continue
      }
      val detailRefs = summary.tagRefs?.let { normalizeTagRefs(it) }
      when {
        detailRefs != null && detailRefs.containsAll(expected) -> {
          storeProof(candidate, filters, expected, proven = true)
          return winner(candidate)
        }
        summary.tagRefsComplete && detailRefs != null -> {
          storeProof(candidate, filters, expected, proven = false)
        }
        else -> incomplete.set(true)
      }
    }
    return null
  }

  private fun normalizeTagRefs(
    refs: List<ComicTagRef>,
  ): Set<ComicTagRef> =
    refs
      .map {
        ComicTagRef(
          it.dimension.trim().lowercase(),
          it.key.trim().lowercase(),
        )
      }
      .filter { it.dimension.isNotBlank() && it.key.isNotBlank() }
      .toSet()

  private fun proofCacheKey(
    candidate: ComicCandidate,
    filters: ComicFilters,
    expected: Set<ComicTagRef>,
  ): String =
    candidate.item.id + "|" +
      filters.genres.map { it.key }.sorted().joinToString(",") + "|" +
      expected
        .map { it.dimension + ":" + it.key }
        .sorted()
        .joinToString(",")

  private fun cachedProof(
    candidate: ComicCandidate,
    filters: ComicFilters,
    expected: Set<ComicTagRef>,
  ): Boolean? =
    synchronized(proofCacheLock) {
      proofCache[proofCacheKey(candidate, filters, expected)]
    }

  private fun storeProof(
    candidate: ComicCandidate,
    filters: ComicFilters,
    expected: Set<ComicTagRef>,
    proven: Boolean,
  ) {
    synchronized(proofCacheLock) {
      proofCache[proofCacheKey(candidate, filters, expected)] = proven
      while (proofCache.size > PROOF_CACHE_MAX_ENTRIES) {
        proofCache.remove(proofCache.keys.first())
      }
    }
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

  /**
   * The merged comic vocabulary (tag / parody / character /
   * artist / group), on the animation pattern: fixed popular
   * chips instantly, the full vocabulary cached on disk for a
   * week, refreshed in the background when stale — a filter
   * opening never waits on the refresh, and the blacklist is
   * applied to the whole vocabulary before it is cached or
   * shown.
   */
  override fun popularVocabulary(): List<ComicGenreOption> =
    ComicVocabulary.popularOptions

  override suspend fun searchVocabulary(
    query: String,
  ): List<ComicGenreOption> {
    val vocabulary = cachedVocabulary()
    kickVocabularyRefreshIfStale()
    return ComicVocabulary.search(vocabulary, query)
  }

  override suspend fun suggestVocabulary(
    query: String,
  ): List<ComicGenreOption> {
    if (query.isBlank()) return emptyList()
    val results =
      coroutineScope {
        clients.map { client ->
          async {
            withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
              client.suggestVocabulary(query)
            } ?: NetworkResult.Success(emptyList())
          }
        }.map { it.await() }
      }
    val suggested =
      results
        .filterIsInstance<NetworkResult.Success<List<ComicGenreOption>>>()
        .flatMap { it.data }
        .map { ComicVocabulary.completeSlugs(it) }
    return ComicVocabulary.merge(emptyList(), suggested)
      .sortedByDescending { it.count }
  }

  override suspend fun getGenreOptions(): NetworkResult<List<ComicGenreOption>> {
    val cached = cachedVocabularyOrNull()
    if (cached != null) {
      kickVocabularyRefreshIfStale()
      return NetworkResult.Success(cached)
    }
    val fetched = fetchVocabulary()
    if (fetched.isEmpty()) {
      return NetworkResult.Error(NetworkFailure.SourceUnavailable())
    }
    storeVocabulary(fetched)
    return NetworkResult.Success(fetched)
  }

  /** Memory cache, else disk cache loaded once, else popular. */
  private fun cachedVocabulary(): List<ComicGenreOption> =
    cachedVocabularyOrNull() ?: ComicVocabulary.popularOptions

  private fun cachedVocabularyOrNull(): List<ComicGenreOption>? {
    genreOptionsCache?.let { return it }
    val disk = loadVocabularyDiskCache() ?: return null
    genreOptionsCache = disk.first
    genreOptionsCacheAtMs = disk.second
    return disk.first
  }

  @Synchronized
  private fun kickVocabularyRefreshIfStale() {
    val fresh =
      genreOptionsCache != null &&
        System.currentTimeMillis() - genreOptionsCacheAtMs <
          VOCABULARY_CACHE_TTL_MS
    if (fresh || vocabularyRefreshing) return
    vocabularyRefreshing = true
    prefetchScope.launch {
      try {
        val fetched = fetchVocabulary()
        if (fetched.size >= MIN_USEFUL_VOCABULARY) {
          storeVocabulary(fetched)
        }
      } catch (_: Exception) {
        // Stale cache stays usable; next opening retries.
      } finally {
        synchronized(this@ComicRepositoryImpl) {
          vocabularyRefreshing = false
        }
      }
    }
  }

  private fun storeVocabulary(options: List<ComicGenreOption>) {
    genreOptionsCache = options
    genreOptionsCacheAtMs = System.currentTimeMillis()
    saveVocabularyDiskCache(options)
  }

  /**
   * One vocabulary fetch: every source's dimension indexes in
   * parallel (capped, partial success kept), merged by
   * canonical group+label with every serving key retained,
   * slug-completed for the mirrors, blacklist-filtered inside
   * the merge, popular chips folded in so their rank survives.
   */
  private suspend fun fetchVocabulary(): List<ComicGenreOption> {
    val results =
      coroutineScope {
        clients.map { client ->
          async {
            withTimeoutOrNull(SOURCE_TIMEOUT_MS) { client.genreOptions() }
              ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
          }
        }.map { it.await() }
      }
    val successes =
      results.filterIsInstance<NetworkResult.Success<List<ComicGenreOption>>>()
    if (successes.isEmpty()) return emptyList()
    var merged = ComicVocabulary.popularOptions
    for (result in successes) {
      merged =
        ComicVocabulary.merge(
          merged,
          result.data.map { ComicVocabulary.completeSlugs(it) },
        )
    }
    return merged.sortedWith(
      compareBy<ComicGenreOption> { it.popularRank ?: Int.MAX_VALUE }
        .thenByDescending { it.count }
        .thenBy { it.label.lowercase() }
    )
  }

  private fun loadVocabularyDiskCache(): Pair<List<ComicGenreOption>, Long>? {
    val dir = vocabularyCacheDir ?: return null
    return try {
      val file = File(dir, VOCABULARY_CACHE_FILE)
      if (!file.isFile) return null
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val savedAt = root.optLong("savedAtMs", 0L)
      val array = root.optJSONArray("options") ?: return null
      val options = ArrayList<ComicGenreOption>(array.length())
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val option = vocabularyOptionFromJson(obj) ?: continue
        // The blacklist runs again on load: a cache written
        // before a list change never shows a blocked item.
        if (!ComicVocabulary.isBlocked(option)) options.add(option)
      }
      if (options.isEmpty()) null else options to savedAt
    } catch (_: Exception) {
      null
    }
  }

  private fun saveVocabularyDiskCache(options: List<ComicGenreOption>) {
    val dir = vocabularyCacheDir ?: return
    try {
      dir.mkdirs()
      val array = JSONArray()
      options.forEach { array.put(vocabularyOptionToJson(it)) }
      val root =
        JSONObject()
          .put("savedAtMs", System.currentTimeMillis())
          .put("options", array)
      File(dir, VOCABULARY_CACHE_FILE).writeText(root.toString(), Charsets.UTF_8)
    } catch (_: Exception) {
      // A failed cache write only means the next opening
      // refreshes again; vocabulary still answers from memory.
    }
  }

  private fun vocabularyOptionToJson(option: ComicGenreOption): JSONObject =
    JSONObject()
      .put("key", option.key)
      .put("label", option.label)
      .put("group", option.group.name)
      .put("count", option.count)
      .put("aliases", JSONArray(option.aliases))
      .put("popularRank", option.popularRank ?: JSONObject.NULL)
      .put("nhentaiTagId", option.nhentaiTagId ?: JSONObject.NULL)
      .put("nhentaiTagName", option.nhentaiTagName ?: JSONObject.NULL)
      .put("manhwaSlug", option.manhwaSlug ?: JSONObject.NULL)
      .put("ehentaiTag", option.ehentaiTag ?: JSONObject.NULL)
      .put("threeHentaiSlug", option.threeHentaiSlug ?: JSONObject.NULL)
      .put("hentaiFoxSlug", option.hentaiFoxSlug ?: JSONObject.NULL)
      .put("mangaDistrictSlug", option.mangaDistrictSlug ?: JSONObject.NULL)
      .put("doujinsTagId", option.doujinsTagId ?: JSONObject.NULL)
      .put("imhentaiSlug", option.imhentaiSlug ?: JSONObject.NULL)
      .put("nhentaiToSlug", option.nhentaiToSlug ?: JSONObject.NULL)
      .put("nhentaiXxxSlug", option.nhentaiXxxSlug ?: JSONObject.NULL)
      .put("hentaiEraSlug", option.hentaiEraSlug ?: JSONObject.NULL)
      .put("multpornSlug", option.multpornSlug ?: JSONObject.NULL)
      .put("hentaiReadSlug", option.hentaiReadSlug ?: JSONObject.NULL)
      .put("threeHentaiToSlug", option.threeHentaiToSlug ?: JSONObject.NULL)
      .put("hdPornComicsSlug", option.hdPornComicsSlug ?: JSONObject.NULL)

  private fun vocabularyOptionFromJson(
    obj: JSONObject,
  ): ComicGenreOption? {
    val key = obj.optString("key").trim()
    val label = obj.optString("label").trim()
    if (key.isBlank() || label.isBlank()) return null
    val aliases = ArrayList<String>()
    val aliasArray = obj.optJSONArray("aliases")
    if (aliasArray != null) {
      for (i in 0 until aliasArray.length()) {
        aliasArray.optString(i).trim()
          .takeIf { it.isNotBlank() }
          ?.let { aliases.add(it) }
      }
    }
    fun nullableString(name: String): String? =
      obj.optString(name).trim().takeIf { it.isNotBlank() && it != "null" }
    return ComicGenreOption(
      key = key,
      label = label,
      nhentaiTagId = obj.optInt("nhentaiTagId", -1).takeIf { it > 0 },
      nhentaiTagName = nullableString("nhentaiTagName"),
      manhwaSlug = nullableString("manhwaSlug"),
      ehentaiTag = nullableString("ehentaiTag"),
      threeHentaiSlug = nullableString("threeHentaiSlug"),
      hentaiFoxSlug = nullableString("hentaiFoxSlug"),
      mangaDistrictSlug = nullableString("mangaDistrictSlug"),
      doujinsTagId = obj.optInt("doujinsTagId", -1).takeIf { it > 0 },
      imhentaiSlug = nullableString("imhentaiSlug"),
      nhentaiToSlug = nullableString("nhentaiToSlug"),
      nhentaiXxxSlug = nullableString("nhentaiXxxSlug"),
      hentaiEraSlug = nullableString("hentaiEraSlug"),
      multpornSlug = nullableString("multpornSlug"),
      hentaiReadSlug = nullableString("hentaiReadSlug"),
      threeHentaiToSlug = nullableString("threeHentaiToSlug"),
      hdPornComicsSlug = nullableString("hdPornComicsSlug"),
      group =
        runCatching {
          ComicTagGroup.valueOf(obj.optString("group"))
        }.getOrDefault(ComicTagGroup.TAG),
      count = obj.optLong("count", 0L),
      aliases = aliases,
      popularRank = obj.optInt("popularRank", -1).takeIf { it >= 0 },
    )
  }

  /**
   * fix252: a card is only mergeable / rememberable when its
   * id really routes back to its own source: known prefix,
   * non-blank source key, and id == comicIdOf(source,
   * sourceKey). Anything else can never open, so it must
   * never be shown or remembered as a known title.
   */
  private fun hasValidComicId(item: ComicSummary): Boolean {
    if (item.sourceKey.isBlank()) return false
    val parsed = parseComicId(item.id) ?: return false
    return parsed.first == item.source &&
      parsed.second == item.sourceKey &&
      item.id == comicIdOf(item.source, item.sourceKey)
  }

  private fun rememberSummaries(items: List<ComicSummary>) {
    synchronized(knownSummariesLock) {
      for (item in items) {
        if (!hasValidComicId(item)) continue
        // fix230: merge, never downgrade — a later bare copy
        // (details with no cover, a candidate card) must not
        // erase the cover candidates an earlier merge knew.
        val existing = knownSummaries[item.id]
        knownSummaries[item.id] =
          if (existing == null) {
            item
          } else {
            val cover =
              item.coverUrl?.takeIf { it.isNotBlank() }
                ?: existing.coverUrl
            item.copy(
              coverUrl = cover,
              coverFallbackUrls =
                (
                  item.coverFallbackUrls +
                    existing.coverFallbackUrls +
                    listOfNotNull(existing.coverUrl)
                  ).distinct()
                  .filter { it != cover }
                  .take(MAX_COVER_FALLBACKS),
              chapterCount = item.chapterCount ?: existing.chapterCount,
              pageCount = item.pageCount ?: existing.pageCount,
            )
          }
      }
      while (knownSummaries.size > 2_000) {
        knownSummaries.remove(knownSummaries.keys.first())
      }
    }
  }

  /** Last-seen card for [comicId], if this process saw one. */
  private fun knownSummary(comicId: String): ComicSummary? {
    synchronized(knownSummariesLock) {
      knownSummaries[comicId]?.let { return it }
    }
    synchronized(pageCacheLock) {
      for ((_, page) in pageCache.values) {
        page.items.firstOrNull { it.id == comicId }
          ?.let { return it }
      }
    }
    return null
  }

  /** Known title for [comicId]: card, history, downloads. */
  private suspend fun knownTitle(comicId: String): String? {
    knownSummary(comicId)?.title
      ?.takeIf { it.isNotBlank() }
      ?.let { return it }
    runCatching {
      continueReadingDao.getForComic(comicId)?.title
    }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    return localDetails(comicId)?.summary?.title
      ?.takeIf { it.isNotBlank() }
  }

  /** Own cover first, then next-source covers, distinct. */
  private fun coverCandidatesOf(summary: ComicSummary): List<String> =
    (
      listOfNotNull(summary.coverUrl?.takeIf { it.isNotBlank() }) +
        summary.coverFallbackUrls
      ).distinct()

  /**
   * fix230: [winner] carrying the covers of [others] (already
   * in client-priority order) as sequential fallbacks.
   */
  private fun withCoverFallbacks(
    winner: ComicSummary,
    others: List<ComicSummary>,
  ): ComicSummary {
    val fallbacks =
      (
        winner.coverFallbackUrls +
          others.flatMap { coverCandidatesOf(it) }
        ).distinct()
        .filter { it != winner.coverUrl }
        .take(MAX_COVER_FALLBACKS)
    return if (fallbacks == winner.coverFallbackUrls) {
      winner
    } else {
      winner.copy(coverFallbackUrls = fallbacks)
    }
  }

  /**
   * fix230: title dedupe that keeps the hidden copies'
   * covers on the winner (see searchInternal). fix234: the
   * winner is the highest-priority copy in the chain — never
   * whichever copy the display order happened to surface
   * first — and the group's ordering evidence rides along
   * separately for orderMerged.
   */
  private fun dedupeWithCoverFallbacks(
    candidates: List<ComicCandidate>,
  ): ComicVerification {
    val groups =
      LinkedHashMap<String, MutableList<ComicCandidate>>()
    for (candidate in candidates) {
      val key = titleDedupeKey(candidate.item.title)
      val groupKey =
        if (key.isBlank()) candidate.item.id else "title:$key"
      groups.getOrPut(groupKey) { ArrayList() }.add(candidate)
    }
    val winners =
      groups.values.map { group ->
        val ordered =
          group.sortedWith(
            compareBy<ComicCandidate> { it.priority }
              .thenBy { it.sourcePosition }
          )
        val winner = ordered.first()
        withCoverFallbacks(
          winner.item,
          ordered.drop(1).map { it.item },
        ) to orderKeyOf(group)
      }
    return ComicVerification(
      items = winners.map { it.first },
      incomplete = false,
      orderKeys = winners.associate { it.first.id to it.second },
    )
  }

  /**
   * fix230 identity guards on top of the title key, applied
   * only when both sides are known: same type, and for a
   * single-gallery work the same page count. Multi-chapter
   * chapter counts never reject (sources update at
   * different speeds); the exact chapter number is the
   * guard there instead.
   */
  private fun identityGuardsPass(
    known: ComicSummary?,
    candidate: ComicSummary,
  ): Boolean {
    if (known == null) return true
    if (known.type != candidate.type) return false
    val knownPages = known.pageCount
    val candidatePages = candidate.pageCount
    if (knownPages != null && candidatePages != null &&
      (known.chapterCount == null || known.chapterCount == 1) &&
      (candidate.chapterCount == null ||
        candidate.chapterCount == 1) &&
      knownPages != candidatePages
    ) {
      return false
    }
    return true
  }

  /**
   * fix228/fix230: same-title candidates on the OTHER
   * sources, in client-priority order. The title key is the
   * merge dedupe key (brackets and punctuation dropped,
   * remaining words exact) — a candidate must land on the
   * very same key and pass the type/page-count guards.
   * Search goes through the clients' own filtered paths,
   * exactly like an ordinary card, so the blacklist and the
   * gate behave identically; no URL is ever guessed. The
   * deduped-key query runs first; only when it finds no
   * candidate at all does the full title get one sequential
   * try (some clients never return the item for the key).
   * Everything shares [deadlineMs] — the fallback as a
   * whole is capped, not each step.
   */
  private suspend fun crossSourceCandidates(
    comicId: String,
    ownKind: ComicSourceKind,
    deadlineMs: Long,
  ): List<ComicSummary> {
    val known = knownSummary(comicId)
    val title = known?.title?.takeIf { it.isNotBlank() }
      ?: knownTitle(comicId)
      ?: return emptyList()
    val key = titleDedupeKey(title)
    if (key.isBlank()) return emptyList()
    fun remainingMs(): Long =
      (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
    val queries =
      listOf(key, title.trim())
        .filter { it.isNotBlank() }
        .distinct()
    for (query in queries) {
      if (remainingMs() <= 0L) return emptyList()
      val filters = ComicFilters(query = query)
      val pages =
        coroutineScope {
          clients
            .filter { it.kind != ownKind && it.supports(filters) }
            .map { client ->
              async {
                try {
                  withTimeoutOrNull(
                    minOf(FALLBACK_SEARCH_TIMEOUT_MS, remainingMs()),
                  ) {
                    client.search(filters, page = 1)
                  }
                } catch (e: CancellationException) {
                  throw e
                } catch (_: Exception) {
                  null
                }
              }
            }
            .map { it.await() }
        }
      val candidates =
        pages
          .filterIsInstance<NetworkResult.Success<ComicListPage>>()
          .flatMap { it.data.items }
          .filter { item ->
            item.id != comicId &&
              item.source != ownKind &&
              hasValidComicId(item) &&
              item.title.isNotBlank() &&
              titleDedupeKey(item.title) == key &&
              identityGuardsPass(known, item)
          }
          .distinctBy { it.id }
          // fix236: most complete / freshest card first
          // (chapter count, then sane date, then pages);
          // client priority is only the tiebreak now.
          .sortedWith(
            compareByDescending<ComicSummary> { it.chapterCount ?: 0 }
              .thenByDescending {
                saneDateEpochSec(it.updatedAtEpochSec) ?: Long.MIN_VALUE
              }
              .thenByDescending { it.pageCount ?: 0 }
              .thenBy { item ->
                clients.indexOfFirst { it.kind == item.source }
                  .let { if (it < 0) Int.MAX_VALUE else it }
              },
          )
      if (candidates.isNotEmpty()) {
        rememberSummaries(candidates)
        return candidates
      }
    }
    return emptyList()
  }

  /**
   * fix230: one candidate's details, accepted only when it
   * proves itself — own id, same title key, type/page-count
   * guards, chapters present, and a cover (its own, or the
   * candidate card's). A chapterless or coverless payload
   * rejects the candidate; the caller tries the next
   * source instead of stopping at a hollow page. The
   * accepted summary carries every known cover of the work
   * as sequential fallbacks, candidate first, the original
   * card's covers last.
   */
  private suspend fun fetchCandidateDetails(
    candidate: ComicSummary,
    known: ComicSummary?,
    key: String,
    deadlineMs: Long,
  ): ComicDetails? {
    val remainingMs =
      (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
    if (remainingMs <= 0L) return null
    val client =
      clients.firstOrNull { it.kind == candidate.source }
        ?: return null
    val result =
      try {
        withTimeoutOrNull(
          minOf(FALLBACK_CANDIDATE_TIMEOUT_MS, remainingMs),
        ) {
          client.details(candidate.sourceKey)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
    val data =
      (result as? NetworkResult.Success<ComicDetails>)?.data
        ?: return null
    if (data.summary.id != candidate.id ||
      !hasValidComicId(data.summary) ||
      data.summary.title.isBlank() ||
      titleDedupeKey(data.summary.title) != key ||
      data.chapters.isEmpty() ||
      !identityGuardsPass(known, data.summary)
    ) {
      return null
    }
    val cover =
      data.summary.coverUrl?.takeIf { it.isNotBlank() }
        ?: candidate.coverUrl?.takeIf { it.isNotBlank() }
        ?: return null
    val fallbacks =
      (
        coverCandidatesOf(candidate) +
          data.summary.coverFallbackUrls +
          known?.let { coverCandidatesOf(it) }.orEmpty()
        ).distinct()
        .filter { it != cover }
        .take(MAX_COVER_FALLBACKS)
    return data.copy(
      summary =
        data.summary.copy(
          coverUrl = cover,
          coverFallbackUrls = fallbacks,
        ),
    )
  }

  /**
   * fix228/fix230: details of a proven same-title copy on
   * another source, under ITS OWN id (never rendered under
   * the original card's id). Candidates are tried
   * sequentially in client-priority order until one proves
   * itself or the total deadline ends — no fixed count.
   * The result (and a short-lived negative) is cached and
   * shared in flight between details and reader, so the
   * fan-out runs once. Null when no copy proves itself.
   */
  private suspend fun crossSourceDetails(
    comicId: String,
    ownKind: ComicSourceKind,
    totalMs: Long = FALLBACK_TOTAL_TIMEOUT_MS,
    // fix232: manual «آپدیت» bypasses the fallback cache
    // (positive and negative) and any in-flight probe;
    // the fresh verdict is still written back below.
    forceRefresh: Boolean = false,
  ): ComicDetails? {
    val now = System.currentTimeMillis()
    val deferred: Deferred<ComicDetails?>
    synchronized(fallbackLock) {
      if (!forceRefresh) {
        fallbackCache[comicId]?.let { (atMs, cached) ->
          val ttlMs =
            if (cached != null) {
              FALLBACK_POSITIVE_CACHE_MS
            } else {
              FALLBACK_NEGATIVE_CACHE_MS
            }
          if (now - atMs < ttlMs) return cached
        }
      }
      val inFlight =
        if (forceRefresh) null else fallbackInFlight[comicId]
      if (inFlight != null) {
        deferred = inFlight
      } else {
        val created =
          prefetchScope.async {
            try {
              crossSourceDetailsInternal(comicId, ownKind, totalMs)
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              null
            }
          }
        fallbackInFlight[comicId] = created
        deferred = created
      }
    }
    val result =
      try {
        deferred.await()
      } finally {
        synchronized(fallbackLock) {
          if (fallbackInFlight[comicId] === deferred) {
            fallbackInFlight.remove(comicId)
          }
        }
      }
    // A short-budget probe (incomplete offline details)
    // never poisons the negative cache for a full attempt.
    if (result != null || totalMs >= FALLBACK_TOTAL_TIMEOUT_MS) {
      synchronized(fallbackLock) {
        fallbackCache[comicId] =
          System.currentTimeMillis() to result
        while (fallbackCache.size > FALLBACK_CACHE_MAX_ENTRIES) {
          fallbackCache.remove(fallbackCache.keys.first())
        }
      }
    }
    return result
  }

  /**
   * fix236: completeness key of PROVEN details — chapter
   * rows, then highest chapter number, then gallery pages,
   * then freshness (newest sane summary/chapter date).
   * Compared only between proven copies; identity proof is
   * unchanged and runs first for every candidate.
   * fix252: the hollow fields join the key AFTER the chapter
   * evidence — a real synopsis, then authors/artists, then
   * genres — so a copy with the same chapters but a filled
   * synopsis is provably more complete than a hollow one,
   * while no synopsis ever outranks a missing chapter.
   */
  private fun ComicDetails.chapterCompletenessKey(): List<Double> =
    listOf(
      chapters.size.toDouble(),
      chapters.maxOfOrNull { it.number } ?: 0.0,
      (summary.pageCount ?: 0).toDouble(),
    )

  private fun ComicDetails.completenessKey(): List<Double> {
    val synopsisText = synopsis?.trim().orEmpty()
    val synopsisScore =
      if (synopsisText.isEmpty()) {
        0.0
      } else {
        1.0 + minOf(synopsisText.length, 500) / 1000.0
      }
    return chapterCompletenessKey() +
      listOf(
        synopsisScore,
        (authors.size + artists.size).toDouble(),
        summary.genres.size.toDouble(),
        maxOf(
          saneDateEpochSec(summary.updatedAtEpochSec) ?: 0L,
          chapters.maxOfOrNull {
            saneDateEpochSec(it.publishedAtEpochSec) ?: 0L
          } ?: 0L,
        ).toDouble(),
      )
  }

  private fun compareCompletenessKeys(
    a: List<Double>,
    b: List<Double>,
  ): Int {
    for (i in a.indices) {
      val result = a[i].compareTo(b[i])
      if (result != 0) return result
    }
    return 0
  }

  /** Strictly more chapter evidence (rows / top number / pages). */
  private fun ComicDetails.isChapterMoreCompleteThan(
    other: ComicDetails,
  ): Boolean =
    compareCompletenessKeys(
      chapterCompletenessKey(),
      other.chapterCompletenessKey(),
    ) > 0

  /** Strictly more complete overall, hollow fields included. */
  private fun ComicDetails.isMoreCompleteThan(
    other: ComicDetails,
  ): Boolean =
    compareCompletenessKeys(
      completenessKey(),
      other.completenessKey(),
    ) > 0

  /**
   * fix252: [own] keeps its id and chapter list; only its
   * hollow fields fill from the proven same-title [proven]
   * copy (synopsis / alternate title / authors / artists /
   * language / genres / page count / cover fallbacks). Used
   * when the proven copy is fuller but its chapters are not
   * provably more complete, so progress and downloads stay
   * bound to the id the user opened.
   */
  private fun fillHollowFields(
    own: ComicDetails,
    proven: ComicDetails,
  ): ComicDetails {
    val summary = own.summary
    val filledSummary =
      summary.copy(
        genres = summary.genres.ifEmpty { proven.summary.genres },
        pageCount = summary.pageCount ?: proven.summary.pageCount,
        coverFallbackUrls =
          (
            summary.coverFallbackUrls +
              coverCandidatesOf(proven.summary)
            ).distinct()
            .filter { it != summary.coverUrl }
            .take(MAX_COVER_FALLBACKS),
      )
    return own.copy(
      summary = filledSummary,
      alternateTitle =
        own.alternateTitle?.takeIf { it.isNotBlank() }
          ?: proven.alternateTitle,
      synopsis =
        own.synopsis?.takeIf { it.isNotBlank() } ?: proven.synopsis,
      authors = own.authors.ifEmpty { proven.authors },
      artists = own.artists.ifEmpty { proven.artists },
      language =
        own.language?.takeIf { it.isNotBlank() } ?: proven.language,
    )
  }

  /**
   * fix252: the most complete PROVEN same-title copy on the
   * other sources, for completing a healthy-but-incomplete
   * own payload (see completeOwnDetails). Identity proof is
   * exactly the fallback's (title key + type/page guards +
   * blacklist through the clients' own search); only the
   * acceptance differs — the caller compares completeness
   * instead of taking any proven copy. A fresh fallback-cache
   * verdict (positive or negative) answers without a fan-out
   * unless [forceRefresh] (manual «آپدیت» / error retry)
   * bypasses it; a fresh proven copy is written back to the
   * same cache, but a no-copy verdict is NOT negative-cached
   * here, so it can never block the error fallback.
   */
  private suspend fun provenCopyForCompletion(
    comicId: String,
    ownKind: ComicSourceKind,
    budgetMs: Long,
    forceRefresh: Boolean,
  ): ComicDetails? {
    if (!forceRefresh) {
      synchronized(fallbackLock) {
        fallbackCache[comicId]?.let { (atMs, cached) ->
          val ttlMs =
            if (cached != null) {
              FALLBACK_POSITIVE_CACHE_MS
            } else {
              FALLBACK_NEGATIVE_CACHE_MS
            }
          if (System.currentTimeMillis() - atMs < ttlMs) {
            return cached
          }
        }
      }
    }
    val deadlineMs = System.currentTimeMillis() + budgetMs
    val known = knownSummary(comicId)
    val title = known?.title?.takeIf { it.isNotBlank() }
      ?: knownTitle(comicId)
      ?: return null
    val key = titleDedupeKey(title)
    if (key.isBlank()) return null
    val proven =
      bestProvenDetails(
        crossSourceCandidates(comicId, ownKind, deadlineMs),
        known, key, deadlineMs,
      ) ?: return null
    synchronized(knownSummariesLock) {
      fallbackByOriginalId[comicId] = proven.summary
    }
    synchronized(fallbackLock) {
      fallbackCache[comicId] =
        System.currentTimeMillis() to proven
      while (fallbackCache.size > FALLBACK_CACHE_MAX_ENTRIES) {
        fallbackCache.remove(fallbackCache.keys.first())
      }
    }
    rememberSummaries(listOf(proven.summary))
    return proven
  }

  /**
   * fix252: a healthy own payload used to be accepted as-is
   * the moment it had a title and one chapter — chapters the
   * card promised but the list lacked, and a hollow synopsis,
   * never completed from a fuller proven copy, not even on
   * manual «آپدیت». Now the own list is compared against the
   * card's / its own summary's promised chapter count and
   * its hollow fields; when either says incomplete — or on
   * every manual update — the most complete proven copy is
   * fetched and compared: strictly more chapter evidence
   * takes the proven copy whole (under its own id, like the
   * fallback), fuller hollow fields alone fill into [own],
   * and anything else keeps [own] untouched. A complete-
   * looking payload on an ordinary open pays no fan-out.
   */
  private suspend fun completeOwnDetails(
    own: ComicDetails,
    comicId: String,
    ownKind: ComicSourceKind,
    forceRefresh: Boolean,
  ): ComicDetails {
    val known = knownSummary(comicId)
    val promised =
      maxOf(
        known?.chapterCount ?: 0,
        own.summary.chapterCount ?: 0,
      )
    val chapterShort = promised > own.chapters.size
    val hollow =
      own.synopsis.isNullOrBlank() &&
        (
          own.chapters.size > 1 || promised > 1 ||
            (
              own.authors.isEmpty() && own.artists.isEmpty() &&
                own.summary.genres.isEmpty()
              )
          )
    if (!forceRefresh && !chapterShort && !hollow) return own
    val proven =
      provenCopyForCompletion(
        comicId = comicId,
        ownKind = ownKind,
        budgetMs =
          if (chapterShort || hollow) {
            FALLBACK_TOTAL_TIMEOUT_MS
          } else {
            FALLBACK_SHORT_TIMEOUT_MS
          },
        forceRefresh = forceRefresh,
      ) ?: return own
    return when {
      proven.isChapterMoreCompleteThan(own) -> proven
      proven.isMoreCompleteThan(own) -> fillHollowFields(own, proven)
      else -> own
    }
  }

  private fun bestOfProven(
    proven: List<ComicDetails>,
  ): ComicDetails? =
    proven.maxWithOrNull { a, b ->
      val ka = a.completenessKey()
      val kb = b.completenessKey()
      var result = 0
      for (i in ka.indices) {
        result = ka[i].compareTo(kb[i])
        if (result != 0) break
      }
      result
    }

  /**
   * fix236: prove the top-ranked candidates (up to 3, one
   * per source) in parallel and keep the most complete /
   * freshest proven copy instead of the first that answers;
   * if none of them proves itself, the rest of the list is
   * walked sequentially exactly as before, so coverage
   * never shrinks. [accept] narrows proven copies further
   * (chapter path); identity proof itself is untouched.
   */
  private suspend fun bestProvenDetails(
    candidates: List<ComicSummary>,
    known: ComicSummary?,
    key: String,
    deadlineMs: Long,
    accept: (ComicDetails) -> Boolean = { true },
  ): ComicDetails? {
    if (candidates.isEmpty()) return null
    val head = candidates.distinctBy { it.source }.take(3)
    val proven =
      coroutineScope {
        head.map { candidate ->
          async {
            fetchCandidateDetails(candidate, known, key, deadlineMs)
          }
        }.map { it.await() }
      }.filterNotNull().filter(accept)
    bestOfProven(proven)?.let { return it }
    val headIds = head.map { it.id }.toSet()
    for (candidate in candidates) {
      if (candidate.id in headIds) continue
      if (System.currentTimeMillis() >= deadlineMs) return null
      val data =
        fetchCandidateDetails(candidate, known, key, deadlineMs)
          ?: continue
      if (accept(data)) return data
    }
    return null
  }

  private suspend fun crossSourceDetailsInternal(
    comicId: String,
    ownKind: ComicSourceKind,
    totalMs: Long,
  ): ComicDetails? {
    val deadlineMs = System.currentTimeMillis() + totalMs
    val known = knownSummary(comicId)
    val title = known?.title?.takeIf { it.isNotBlank() }
      ?: knownTitle(comicId)
      ?: return null
    val key = titleDedupeKey(title)
    if (key.isBlank()) return null
    val data =
      bestProvenDetails(
        crossSourceCandidates(comicId, ownKind, deadlineMs),
        known, key, deadlineMs,
      ) ?: return null
    synchronized(knownSummariesLock) {
      fallbackByOriginalId[comicId] = data.summary
    }
    rememberSummaries(listOf(data.summary))
    return data
  }

  /**
   * fix230: chapter content from a proven same-title copy.
   * The chapter is matched by id (opened from the
   * substitute's own list), else by exact UNIQUE number —
   * a duplicate or missing number rejects the candidate
   * and the next source is tried — else, for a work not
   * known to be multi-chapter, the substitute's single
   * gallery. Sequential, one total deadline, content under
   * the substitute's real id.
   */
  private suspend fun crossSourceChapter(
    comicId: String,
    ownKind: ComicSourceKind,
    chapterId: String,
    chapterNumber: Double?,
  ): ComicChapterContent? {
    val deadlineMs =
      System.currentTimeMillis() + FALLBACK_TOTAL_TIMEOUT_MS
    val known = knownSummary(comicId)
    val title = known?.title?.takeIf { it.isNotBlank() }
      ?: knownTitle(comicId)
      ?: return null
    val key = titleDedupeKey(title)
    if (key.isBlank()) return null
    val knownCount = known?.chapterCount
    // fix236: most complete proven copy that actually holds
    // the requested chapter first; the sequential walk below
    // still covers every other candidate if its content
    // fetch fails.
    val allCandidates =
      crossSourceCandidates(comicId, ownKind, deadlineMs)
    fun holdsChapter(data: ComicDetails): Boolean {
      val sameNumber =
        if (chapterNumber == null) {
          emptyList()
        } else {
          data.chapters.filter {
            kotlin.math.abs(it.number - chapterNumber) < 0.0001
          }
        }
      return data.chapters.any { it.id == chapterId } ||
        sameNumber.size == 1 ||
        (data.chapters.size == 1 &&
          (knownCount == null || knownCount == 1))
    }
    val best =
      bestProvenDetails(allCandidates, known, key, deadlineMs) {
        holdsChapter(it)
      }
    val orderedCandidates =
      if (best == null) {
        allCandidates
      } else {
        allCandidates.sortedByDescending { it.id == best.summary.id }
      }
    for (candidate in orderedCandidates) {
      if (System.currentTimeMillis() >= deadlineMs) return null
      val data =
        if (best != null && candidate.id == best.summary.id) {
          best
        } else {
          fetchCandidateDetails(candidate, known, key, deadlineMs)
            ?: continue
        }
      val sameNumber =
        if (chapterNumber == null) {
          emptyList()
        } else {
          data.chapters.filter {
            kotlin.math.abs(it.number - chapterNumber) < 0.0001
          }
        }
      val chapter =
        data.chapters.firstOrNull { it.id == chapterId }
          ?: sameNumber.singleOrNull()
          ?: data.chapters.singleOrNull()?.takeIf {
            knownCount == null || knownCount == 1
          }
          ?: continue
      val client =
        clients.firstOrNull { it.kind == candidate.source }
          ?: continue
      val remainingMs =
        (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
      if (remainingMs <= 0L) return null
      val result =
        try {
          withTimeoutOrNull(
            minOf(FALLBACK_CANDIDATE_TIMEOUT_MS, remainingMs),
          ) {
            client.chapter(candidate.sourceKey, chapter.id)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
      val content =
        (result as? NetworkResult.Success<ComicChapterContent>)?.data
          ?: continue
      if (content.comicId != candidate.id || content.pages.isEmpty()) {
        continue
      }
      synchronized(knownSummariesLock) {
        fallbackByOriginalId[comicId] = data.summary
      }
      synchronized(fallbackLock) {
        fallbackCache[comicId] = System.currentTimeMillis() to data
      }
      rememberSummaries(listOf(data.summary))
      return content
    }
    return null
  }

  /** Chapter number of a known chapter id, when recorded. */
  private suspend fun knownChapterNumber(
    comicId: String,
    chapterId: String,
  ): Double? {
    localDetails(comicId)?.chapters
      ?.firstOrNull { it.id == chapterId }
      ?.let { return it.number }
    val dao = comicDownloadDao ?: return null
    return runCatching { dao.getForComicOnce(comicId) }
      .getOrNull()
      ?.firstOrNull { it.chapterId == chapterId }
      ?.chapterNumber
  }

  /**
   * fix230: a healthy details payload keeps its chapters
   * untouched; only the cover is completed — fallbacks from
   * the known card, and when the cover itself is blank,
   * the first cover a proven same-title candidate offers.
   * A covered healthy page pays no network at all.
   */
  private suspend fun enrichDetailsCover(
    data: ComicDetails,
    comicId: String,
    ownKind: ComicSourceKind,
  ): ComicDetails {
    val known = knownSummary(comicId)
    val summary = data.summary
    val knownCovers =
      known?.let { coverCandidatesOf(it) }.orEmpty()
    if (!summary.coverUrl.isNullOrBlank()) {
      val fallbacks =
        (summary.coverFallbackUrls + knownCovers)
          .distinct()
          .filter { it != summary.coverUrl }
          .take(MAX_COVER_FALLBACKS)
      return if (fallbacks == summary.coverFallbackUrls) {
        data
      } else {
        data.copy(summary = summary.copy(coverFallbackUrls = fallbacks))
      }
    }
    val knownCover = knownCovers.firstOrNull()
    if (knownCover != null) {
      return data.copy(
        summary =
          summary.copy(
            coverUrl = knownCover,
            coverFallbackUrls =
              knownCovers.filter { it != knownCover }
                .take(MAX_COVER_FALLBACKS),
          ),
      )
    }
    val deadlineMs =
      System.currentTimeMillis() + FALLBACK_COVER_FILL_TIMEOUT_MS
    val covers =
      crossSourceCandidates(comicId, ownKind, deadlineMs)
        .flatMap { coverCandidatesOf(it) }
        .distinct()
    if (covers.isEmpty()) return data
    return data.copy(
      summary =
        summary.copy(
          coverUrl = covers.first(),
          coverFallbackUrls =
            covers.drop(1).take(MAX_COVER_FALLBACKS),
        ),
    )
  }

  override suspend fun getDetails(
    comicId: String,
    forceRefresh: Boolean,
  ): NetworkResult<ComicDetails> {
    val (kind, sourceKey) =
      parseComicId(comicId) ?: return NetworkResult.Error(NetworkFailure.NotFound())
    val client =
      clients.firstOrNull { it.kind == kind }
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
    // fix228: 20 s cap on the own source, so a hung
    // source reaches the fallback instead of the call
    // timeout. A timeout reads as its failure.
    var result =
      try {
        withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
          client.details(sourceKey)
        } ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        NetworkResult.Error(NetworkFailure.Unknown(e))
      }
    // Identity guard: a details payload whose own id is not the
    // requested comic id must never render under this card.
    // fix229: mismatch and empty success (blank title / no
    // chapters from a partial parse) take the same offline +
    // cross-source fallback path as an error instead of an
    // instant dead page.
    result =
      if (
        result is NetworkResult.Success &&
          (result.data.summary.id != comicId ||
            !hasValidComicId(result.data.summary) ||
            result.data.summary.title.isBlank() ||
            result.data.chapters.isEmpty())
      ) {
        NetworkResult.Error(NetworkFailure.NotFound())
      } else {
        result
      }
    if (result is NetworkResult.Error) {
      // fix220: offline details. When the source cannot answer
      // (no network, VPN off, source down) but the user downloaded
      // chapters of this comic, the details page renders from the
      // download rows instead of an error — downloaded chapters
      // stay reachable and readable with no connection at all.
      // fix230: a KNOWN-incomplete local list (fewer chapters
      // than the card promised) first gives a proven
      // same-title copy one short-budget try, so one
      // downloaded chapter no longer hides the full work;
      // the local page still wins when no copy proves itself.
      val local = localDetails(comicId)
      val knownCount = knownSummary(comicId)?.chapterCount
      if (local != null && !forceRefresh &&
        (knownCount == null || local.chapters.size >= knownCount)
      ) {
        return NetworkResult.Success(local)
      }
      if (local != null) {
        // fix252: the proven copy only replaces the downloaded
        // list when its chapter evidence is strictly greater;
        // a fuller synopsis alone fills into the local page,
        // and a thinner copy never hides downloaded chapters.
        val substitute =
          crossSourceDetails(
            comicId,
            kind,
            totalMs = FALLBACK_SHORT_TIMEOUT_MS,
            forceRefresh = forceRefresh,
          )
        return NetworkResult.Success(
          when {
            substitute == null -> local
            substitute.isChapterMoreCompleteThan(local) -> substitute
            substitute.isMoreCompleteThan(local) ->
              fillHollowFields(local, substitute)
            else -> local
          }
        )
      }
      // fix228: own source down — a proven same-title
      // copy on another source opens instead.
      crossSourceDetails(
        comicId, kind, forceRefresh = forceRefresh,
      )?.let { return NetworkResult.Success(it) }
      return result
    }
    // fix230: complete only the cover of a healthy payload.
    var data =
      enrichDetailsCover(
        (result as NetworkResult.Success<ComicDetails>).data,
        comicId,
        kind,
      )
    rememberSummaries(listOf(data.summary))
    // fix252: then complete the chapters / hollow fields
    // themselves when the card promise or the payload says
    // incomplete, and on every manual «آپدیت» (forceRefresh
    // also bypasses the fallback cache inside the probe).
    data = completeOwnDetails(data, comicId, kind, forceRefresh)
    rememberSummaries(listOf(data.summary))
    // fix220: a downloaded chapter the source no longer lists
    // (removed/renumbered) must not vanish from details while
    // its files are on the phone; append it after the live list.
    // fix252: only under the SAME id — when a proven copy took
    // over whole, the own source's downloaded chapter ids must
    // not mix into its list (they stay reachable from
    // downloads / library under their own id, as in the
    // error fallback).
    val local = localDetails(comicId)
      ?: return NetworkResult.Success(data)
    if (data.summary.id != comicId) {
      return NetworkResult.Success(data)
    }
    val liveIds = data.chapters.map { it.id }.toSet()
    val missing = local.chapters.filter { it.id !in liveIds }
    if (missing.isEmpty()) return NetworkResult.Success(data)
    data = data.copy(chapters = data.chapters + missing)
    return NetworkResult.Success(data)
  }

  /** fix220: details built from this comic's download rows, if any. */
  private suspend fun localDetails(comicId: String): ComicDetails? {
    val dao = comicDownloadDao ?: return null
    val dir = filesDir ?: return null
    val rows = runCatching { dao.getForComicOnce(comicId) }.getOrNull()
      ?: return null
    if (rows.isEmpty()) return null
    return ComicDownloadStore.localDetails(dir, rows)
  }

  override suspend fun getChapter(
    comicId: String,
    chapterId: String,
  ): NetworkResult<ComicChapterContent> {
    // fix220: a completed download opens from disk first — no
    // network, no waiting, works fully offline, and the saved
    // reading position keeps working because details fall back
    // to the download rows the same way. A chapter that is only
    // partly downloaded never renders from disk (placeholder
    // holes); it loads from the source like before.
    localChapter(comicId, chapterId)?.let {
      return NetworkResult.Success(it)
    }
    val (kind, sourceKey) =
      parseComicId(comicId) ?: return NetworkResult.Error(NetworkFailure.NotFound())
    val client =
      clients.firstOrNull { it.kind == kind }
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
    var result =
      try {
        withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
          client.chapter(sourceKey, chapterId)
        } ?: NetworkResult.Error(NetworkFailure.SourceUnavailable())
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        NetworkResult.Error(NetworkFailure.Unknown(e))
      }
    result =
      if (
        result is NetworkResult.Success &&
          (result.data.comicId != comicId ||
            result.data.pages.isEmpty())
      ) {
        NetworkResult.Error(NetworkFailure.NotFound())
      } else {
        result
      }
    if (result is NetworkResult.Error) {
      // fix230: proven same-title copy, chapter matched by
      // id / exact unique number / single gallery (see
      // crossSourceChapter). Content returns under the
      // substitute's real id, and the reader binds
      // progress/downloads to that id.
      crossSourceChapter(
        comicId = comicId,
        ownKind = kind,
        chapterId = chapterId,
        chapterNumber = knownChapterNumber(comicId, chapterId),
      )?.let { return NetworkResult.Success(it) }
    }
    return result
  }

  /** fix220: the offline reader payload, when fully downloaded. */
  private suspend fun localChapter(
    comicId: String,
    chapterId: String,
  ): ComicChapterContent? {
    val dao = comicDownloadDao ?: return null
    val dir = filesDir ?: return null
    val rows = runCatching { dao.getForComicOnce(comicId) }.getOrNull()
      ?: return null
    val row = rows.firstOrNull { it.chapterId == chapterId } ?: return null
    val siblings = rows.sortedWith(
      compareBy({ it.chapterNumber }, { it.createdAtEpochMs })
    )
    return runCatching {
      ComicDownloadStore.localChapterContent(dir, row, siblings)
    }.getOrNull()
  }

  override fun observeContinueReading(
    limit: Int,
  ): Flow<List<ComicContinueReading>> =
    continueReadingDao.observeRecent(limit).map { rows ->
      rows.map { row -> row.toContinueDomain() }
    }

  /**
   * fix230: continue row plus its cover chain — stored
   * cover file first (when downloaded), then the stored
   * URL, then the next-source covers this process knows.
   */
  private fun ComicContinueReadingEntity.toContinueDomain():
    ComicContinueReading {
    val known = knownSummary(comicId)
    val localCover =
      filesDir?.let { ComicDownloadStore.localCoverUri(it, comicId) }
    return ComicContinueReading(
      comicId = comicId,
      title = title,
      coverUrl = coverUrl,
      chapterId = chapterId,
      chapterTitle = chapterTitle,
      pageIndex = pageIndex,
      pageCount = pageCount,
      updatedAtEpochMs = updatedAtEpochMs,
      localCoverUrl = localCover,
      coverFallbackUrls =
        (
          known?.coverFallbackUrls.orEmpty() +
            listOfNotNull(known?.coverUrl)
          ).distinct()
          .filter { it != coverUrl && it != localCover }
          .take(MAX_COVER_FALLBACKS),
    )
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
    continueReadingDao.getForComic(comicId)?.toContinueDomain()

  override suspend fun saveProgress(
    details: ComicDetails,
    chapterId: String,
    chapterTitle: String,
    pageIndex: Int,
    pageCount: Int,
  ) {
    // fix230: keep the cover chain known for the Library
    // row, and store the first real cover even when the
    // details payload itself was coverless.
    rememberSummaries(listOf(details.summary))
    saveProgressRows(
      comicId = details.summary.id,
      title = details.summary.title,
      coverUrl =
        details.summary.coverUrl?.takeIf { it.isNotBlank() }
          ?: details.summary.coverFallbackUrls.firstOrNull(),
      chapterId = chapterId,
      chapterTitle = chapterTitle,
      pageIndex = pageIndex,
      pageCount = pageCount,
    )
  }

  override suspend fun saveProgressOffline(
    comicId: String,
    title: String,
    coverUrl: String?,
    chapterId: String,
    chapterTitle: String,
    pageIndex: Int,
    pageCount: Int,
  ) {
    saveProgressRows(
      comicId = comicId,
      title = title,
      coverUrl = coverUrl,
      chapterId = chapterId,
      chapterTitle = chapterTitle,
      pageIndex = pageIndex,
      pageCount = pageCount,
    )
  }

  private suspend fun saveProgressRows(
    comicId: String,
    title: String,
    coverUrl: String?,
    chapterId: String,
    chapterTitle: String,
    pageIndex: Int,
    pageCount: Int,
  ) {
    val now = System.currentTimeMillis()
    chapterProgressDao.upsert(
      ComicChapterProgressEntity(
        comicId = comicId,
        chapterId = chapterId,
        pageIndex = pageIndex,
        pageCount = pageCount,
        updatedAtEpochMs = now,
      )
    )
    continueReadingDao.upsert(
      ComicContinueReadingEntity(
        comicId = comicId,
        title = title,
        coverUrl = coverUrl,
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
    const val INCOMPLETE_PAGE_TTL_MS = 60L * 1000L
    const val MAX_CACHED_PAGES = 24
    const val PREFETCH_DELAY_MS = 1_500L
    const val VOCABULARY_CACHE_FILE = "comic_vocabulary.json"
    const val VOCABULARY_CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val MIN_USEFUL_VOCABULARY = 200
    // fix215: multi-genre verification budget (see
    // verifyMultiGenre): parallel details checks, per-check
    // timeout, checks per page, attempts per title, proof LRU.
    const val MULTI_GENRE_DETAILS_PARALLELISM = 8
    const val MULTI_GENRE_DETAILS_TIMEOUT_MS = 6_000L
    const val MULTI_GENRE_MAX_CHECKS_PER_PAGE = 60
    const val MULTI_GENRE_MAX_ATTEMPTS_PER_TITLE = 2
    const val PROOF_CACHE_MAX_ENTRIES = 500
    // fix230: sequential cover/detail fallback budget. The
    // total caps the whole cross-source walk; each candidate
    // and the candidate search are capped inside it, so the
    // worst case is the total, never a sum of timeouts. The
    // healthy path never touches any of these.
    const val MAX_COVER_FALLBACKS = 8
    const val FALLBACK_TOTAL_TIMEOUT_MS = 45_000L
    const val FALLBACK_SHORT_TIMEOUT_MS = 20_000L
    const val FALLBACK_COVER_FILL_TIMEOUT_MS = 25_000L
    const val FALLBACK_SEARCH_TIMEOUT_MS = 15_000L
    const val FALLBACK_CANDIDATE_TIMEOUT_MS = 10_000L
    const val FALLBACK_POSITIVE_CACHE_MS = 10L * 60L * 1000L
    const val FALLBACK_NEGATIVE_CACHE_MS = 60_000L
    const val FALLBACK_CACHE_MAX_ENTRIES = 64
  }

  /** Round-robin merge: a1, b1, a2, b2, … (order inside a source kept). */
  private fun <T> interleave(lists: List<List<T>>): List<T> {
    val out = ArrayList<T>(lists.sumOf { it.size })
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
