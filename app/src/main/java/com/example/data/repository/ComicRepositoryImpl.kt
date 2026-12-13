package com.example.data.repository

import com.example.data.download.ComicDownloadStore
import com.example.data.local.db.dao.ComicChapterProgressDao
import com.example.data.local.db.dao.ComicContinueReadingDao
import com.example.data.local.db.dao.ComicDownloadDao
import com.example.data.local.db.entity.ComicChapterProgressEntity
import com.example.data.local.db.entity.ComicContinueReadingEntity
import com.example.data.remote.comic.ComicSourceClient
import com.example.data.remote.comic.ComicVocabulary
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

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
    val candidates =
      interleave(
        successPages.map { (client, archive, pageData) ->
          // fix218: a card with no cover or no title is a black
          // card — drop it here, once, for every source, before
          // dedupe (so a covered same-title copy from another
          // source survives). hasMore below still comes from the
          // raw pages, so paging never stalls on a dropped card.
          pageData.items
            .filter { !it.coverUrl.isNullOrBlank() && it.title.isNotBlank() }
            .map { item ->
              ComicCandidate(
                item = item,
                client = client,
                provenByConstruction =
                  archive || client.kind == ComicSourceKind.MANHWA18,
              )
            }
        }
      ).distinctBy { it.item.id }
    // fix215: verify the multi-genre AND before title dedupe, so
    // a same-title group keeps its first PROVEN copy instead of
    // whichever copy happened to merge first.
    val verification =
      if (multiGenre) {
        verifyMultiGenre(candidates, filters)
      } else {
        ComicVerification(candidates.map { it.item }, incomplete = false)
      }
    val merged = verification.items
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
        hasMore = successPages.any { it.third.hasMore },
        incomplete = verification.incomplete,
      )
    // fix215: a page whose verification dropped unchecked
    // candidates caches only briefly (the incomplete TTL), so
    // the next load retries them instead of serving the short
    // page for the full complete-page TTL.
    rememberSummaries(merged)
    storePage(
      cacheKey,
      resultPage,
      successPages.size == results.size && !verification.incomplete,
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
  )

  private data class ComicVerification(
    val items: List<ComicSummary>,
    val incomplete: Boolean,
  )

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
    return ComicVerification(
      items = chosen.filterNotNull(),
      incomplete = incomplete.get(),
    )
  }

  private suspend fun chooseVerifiedCandidate(
    group: List<ComicCandidate>,
    filters: ComicFilters,
    expectedFor: (ComicSourceClient) -> Set<ComicTagRef>?,
    semaphore: Semaphore,
    checksStarted: AtomicInteger,
    incomplete: AtomicBoolean,
  ): ComicSummary? {
    // First proven copy wins: by construction, by card evidence
    // carrying every expected ref, or by a cached verdict.
    for (candidate in group) {
      if (candidate.provenByConstruction) return candidate.item
      val expected = expectedFor(candidate.client) ?: continue
      val cardRefs = candidate.item.tagRefs?.let { normalizeTagRefs(it) }
      if (cardRefs != null && cardRefs.containsAll(expected)) {
        return candidate.item
      }
      if (cachedProof(candidate, filters, expected) == true) {
        return candidate.item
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
          return candidate.item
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

  private fun rememberSummaries(items: List<ComicSummary>) {
    synchronized(knownSummariesLock) {
      for (item in items) knownSummaries[item.id] = item
      while (knownSummaries.size > 2_000) {
        knownSummaries.remove(knownSummaries.keys.first())
      }
    }
  }

  /** Known title for [comicId]: card, history, downloads. */
  private suspend fun knownTitle(comicId: String): String? {
    synchronized(knownSummariesLock) {
      knownSummaries[comicId]?.title
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    }
    synchronized(pageCacheLock) {
      for ((_, page) in pageCache.values) {
        page.items.firstOrNull { it.id == comicId }
          ?.title?.takeIf { it.isNotBlank() }
          ?.let { return it }
      }
    }
    runCatching {
      continueReadingDao.getForComic(comicId)?.title
    }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    return localDetails(comicId)?.summary?.title
      ?.takeIf { it.isNotBlank() }
  }

  /**
   * fix228: same-title candidates on the OTHER sources.
   * The title key is the merge dedupe key (brackets and
   * punctuation dropped, remaining words exact) — a
   * candidate must land on the very same key. Search and
   * details go through the clients' own filtered paths,
   * exactly like an ordinary card.
   */
  private suspend fun crossSourceCandidates(
    comicId: String,
    ownKind: ComicSourceKind,
  ): List<ComicSummary> {
    val title = knownTitle(comicId) ?: return emptyList()
    val key = titleDedupeKey(title)
    if (key.isBlank()) return emptyList()
    val filters = ComicFilters(query = key)
    val pages =
      coroutineScope {
        clients
          .filter { it.kind != ownKind && it.supports(filters) }
          .map { client ->
            async {
              try {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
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
    return pages
      .filterIsInstance<NetworkResult.Success<ComicListPage>>()
      .flatMap { it.data.items }
      .filter {
        it.id != comicId &&
          !it.coverUrl.isNullOrBlank() &&
          titleDedupeKey(it.title) == key
      }
      .distinctBy { it.id }
      .also { rememberSummaries(it) }
  }

  /**
   * fix228: details of a proven same-title copy on
   * another source, under ITS OWN id (never rendered
   * under the original card's id). Null when no copy
   * proves itself.
   */
  private suspend fun crossSourceDetails(
    comicId: String,
    ownKind: ComicSourceKind,
  ): ComicDetails? {
    for (candidate in crossSourceCandidates(comicId, ownKind)
      .take(3)) {
      val client =
        clients.firstOrNull { it.kind == candidate.source }
          ?: continue
      val result =
        try {
          withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
            client.details(candidate.sourceKey)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
      val data =
        (result as? NetworkResult.Success<ComicDetails>)?.data
          ?: continue
      if (data.summary.id != candidate.id) continue
      if (titleDedupeKey(data.summary.title) !=
        titleDedupeKey(candidate.title)
      ) {
        continue
      }
      synchronized(knownSummariesLock) {
        fallbackByOriginalId[comicId] = data.summary
      }
      rememberSummaries(listOf(data.summary))
      return data
    }
    return null
  }

  override suspend fun getDetails(comicId: String): NetworkResult<ComicDetails> {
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
            result.data.summary.title.isBlank() ||
            result.data.chapters.isEmpty())
      ) {
        NetworkResult.Error(NetworkFailure.NotFound())
      } else {
        result
      }
    // fix220: offline details. When the source cannot answer
    // (no network, VPN off, source down) but the user downloaded
    // chapters of this comic, the details page renders from the
    // download rows instead of an error — downloaded chapters
    // stay reachable and readable with no connection at all.
    if (result is NetworkResult.Error) {
      localDetails(comicId)?.let { return NetworkResult.Success(it) }
      // fix228: own source down — a proven same-title
      // copy on another source opens instead.
      crossSourceDetails(comicId, kind)
        ?.let { return NetworkResult.Success(it) }
      return result
    }
    rememberSummaries(
      listOf(
        (result as NetworkResult.Success<ComicDetails>)
          .data.summary,
      ),
    )
    // fix220: a downloaded chapter the source no longer lists
    // (removed/renumbered) must not vanish from details while
    // its files are on the phone; append it after the live list.
    val data = (result as NetworkResult.Success).data
    val local = localDetails(comicId) ?: return result
    val liveIds = data.chapters.map { it.id }.toSet()
    val missing = local.chapters.filter { it.id !in liveIds }
    if (missing.isEmpty()) return result
    return NetworkResult.Success(
      data.copy(chapters = data.chapters + missing)
    )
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
      // fix228: cross-source chapter, ONLY for a proven
      // single-gallery copy (one chapter in its details)
      // of a title not known to be multi-chapter — chapter
      // numbering is never mapped across sources.
      val knownCount =
        synchronized(knownSummariesLock) {
          knownSummaries[comicId]?.chapterCount
        }
      if (knownCount == null || knownCount == 1) {
        val substitute =
          synchronized(knownSummariesLock) {
            fallbackByOriginalId[comicId]
          }
        val details =
          if (substitute != null) {
            val subClient =
              clients.firstOrNull { it.kind == substitute.source }
            try {
              subClient?.let {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                  it.details(substitute.sourceKey)
                }
              }
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              null
            }?.let {
              (it as? NetworkResult.Success<ComicDetails>)?.data
            }
          } else {
            crossSourceDetails(comicId, kind)
          }
        val onlyChapter = details?.chapters?.singleOrNull()
        if (details != null && onlyChapter != null) {
          val subClient =
            clients.firstOrNull {
              it.kind == details.summary.source
            }
          val content =
            try {
              subClient?.let {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                  it.chapter(
                    details.summary.sourceKey,
                    onlyChapter.id,
                  )
                }
              }
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              null
            }
          if (content is NetworkResult.Success &&
            content.data.comicId == details.summary.id &&
            content.data.pages.isNotEmpty()
          ) {
            return content
          }
        }
      }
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
    saveProgressRows(
      comicId = details.summary.id,
      title = details.summary.title,
      coverUrl = details.summary.coverUrl,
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
