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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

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

  override suspend fun getHomeRow(limit: Int): NetworkResult<List<ComicSummary>> =
    when (val result = search(ComicFilters(), page = 1)) {
      is NetworkResult.Success -> NetworkResult.Success(result.data.items.take(limit))
      is NetworkResult.Error -> result
    }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    val active = clients.filter { it.supports(filters) }
    if (active.isEmpty()) {
      return NetworkResult.Success(ComicListPage(items = emptyList(), hasMore = false))
    }
    val results =
      coroutineScope {
        active.map { client -> async { client.search(filters, page) } }
          .map { it.await() }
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
    return NetworkResult.Success(
      ComicListPage(
        items = merged,
        hasMore = successes.any { it.data.hasMore },
      )
    )
  }

  override suspend fun getGenreOptions(): NetworkResult<List<ComicGenreOption>> {
    val results =
      coroutineScope {
        clients.map { client -> async { client.genreOptions() } }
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
          )
        }
    }
    return NetworkResult.Success(byLabel.values.sortedBy { it.label.lowercase() })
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
