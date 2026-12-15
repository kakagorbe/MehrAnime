package com.example.domain.repository

import com.example.data.remote.common.NetworkResult
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicChapterProgress
import com.example.domain.model.ComicContinueReading
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicListPage
import com.example.domain.model.ComicSummary
import kotlinx.coroutines.flow.Flow

/**
 * 1.0.71: the adults comics section behind one interface — the
 * merged multi-source catalogue (nhentai + manhwa18 this round;
 * a later source is one new client plus wiring in the impl) and
 * the local reading progress.
 *
 * Privacy contract: comic progress lives in its own tables and is
 * only ever surfaced in the gated Library history. Nothing here
 * touches continue-watching, the watchlist or episode progress,
 * and posters are Coil private-cache only, like every adult image.
 */
interface ComicRepository {

  /** The single «کمیک هنتای» home row: newest first, all sources. */
  suspend fun getHomeRow(
    limit: Int = 30,
    // fix212: manual refresh bypasses the merged page cache.
    forceRefresh: Boolean = false,
  ): NetworkResult<List<ComicSummary>>

  /**
   * One page of merged results for [filters]. [page] is 1-based and
   * advances every participating source together; a source that
   * fails or exhausts simply stops contributing — the other side
   * keeps paging. An error is returned only when every source the
   * filters allow failed on page 1.
   */
  suspend fun search(
    filters: ComicFilters,
    page: Int,
    forceRefresh: Boolean = false,
  ): NetworkResult<ComicListPage>

  /** The live genre/tag vocabulary of all sources, merged. */
  suspend fun getGenreOptions(): NetworkResult<List<ComicGenreOption>>

  /** Fixed popular tag chips, available instantly, no network. */
  fun popularVocabulary(): List<ComicGenreOption>

  /**
   * Search the cached merged vocabulary (tag / parody /
   * character / artist / group); answers from cache and
   * refreshes it in the background when stale.
   */
  suspend fun searchVocabulary(query: String): List<ComicGenreOption>

  /** Live autocomplete suggestions for the vocabulary long tail. */
  suspend fun suggestVocabulary(query: String): List<ComicGenreOption>

  // fix232: [forceRefresh] (the details «آپدیت» button and
  // the error-page retry) bypasses the cross-source
  // fallback cache; the own source is always fetched fresh
  // either way. fix252: it also always compares the own
  // chapter list against the most complete proven copy on
  // the other sources and completes it when that copy is
  // provably fuller.
  suspend fun getDetails(
    comicId: String,
    forceRefresh: Boolean = false,
  ): NetworkResult<ComicDetails>

  suspend fun getChapter(
    comicId: String,
    chapterId: String,
  ): NetworkResult<ComicChapterContent>

  /** Library comic history, last read first. */
  fun observeContinueReading(limit: Int = 200): Flow<List<ComicContinueReading>>

  fun observeChapterProgress(comicId: String): Flow<List<ComicChapterProgress>>

  suspend fun getContinueReading(comicId: String): ComicContinueReading?

  /**
   * Saves the reading position: the per-chapter row (details ticks)
   * and the one-row-per-comic continue-reading entry (Library).
   */
  suspend fun saveProgress(
    details: ComicDetails,
    chapterId: String,
    chapterTitle: String,
    pageIndex: Int,
    pageCount: Int,
  )

  /**
   * fix228: same save without loaded details — a downloaded
   * chapter read offline while its source is down still gets
   * its progress + continue-reading row, titled from the
   * download row.
   */
  suspend fun saveProgressOffline(
    comicId: String,
    title: String,
    coverUrl: String?,
    chapterId: String,
    chapterTitle: String,
    pageIndex: Int,
    pageCount: Int,
  )

  /** Removes only the Library history row; chapter progress stays. */
  suspend fun removeFromHistory(comicId: String)
}
