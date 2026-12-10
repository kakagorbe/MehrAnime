package com.example.data.repository

import com.example.data.local.db.dao.ComicChapterProgressDao
import com.example.data.local.db.dao.ComicContinueReadingDao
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
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicTagGroup
import com.example.domain.repository.ComicRepository
import java.io.File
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
    storePage(cacheKey, resultPage, successes.size == results.size)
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

  override suspend fun getDetails(comicId: String): NetworkResult<ComicDetails> {
    val (kind, sourceKey) =
      parseComicId(comicId) ?: return NetworkResult.Error(NetworkFailure.NotFound())
    val client =
      clients.firstOrNull { it.kind == kind }
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
    val result = client.details(sourceKey)
    // Identity guard: a details payload whose own id is not the
    // requested comic id must never render under this card.
    if (
      result is NetworkResult.Success &&
        result.data.summary.id != comicId
    ) {
      return NetworkResult.Error(NetworkFailure.NotFound())
    }
    return result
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
    val result = client.chapter(sourceKey, chapterId)
    if (
      result is NetworkResult.Success &&
        result.data.comicId != comicId
    ) {
      return NetworkResult.Error(NetworkFailure.NotFound())
    }
    return result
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
