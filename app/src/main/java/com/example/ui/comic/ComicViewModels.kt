package com.example.ui.comic

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.comic.ComicVocabulary
import com.example.data.remote.common.NetworkResult
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicChapterProgress
import com.example.domain.model.ComicContinueReading
import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicTagGroup
import com.example.domain.repository.ComicDownloadRepository
import com.example.domain.repository.ComicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 1.0.71: comics browse/search — one ViewModel for the see-all
 * list (blank filters, newest first) and the adults-search comics
 * tab (query + full filters). Infinite scroll: [loadMore] asks
 * every allowed source for the next page and appends, deduped.
 */
data class ComicBrowseUiState(
  val filters: ComicFilters = ComicFilters(),
  val items: List<ComicSummary> = emptyList(),
  val isLoading: Boolean = true,
  val isLoadingMore: Boolean = false,
  val hasMore: Boolean = false,
  val isUnreachable: Boolean = false,
  val genreOptions: List<ComicGenreOption> = emptyList(),
  val isGenreLoading: Boolean = false,
  // Vocabulary state, on the animation pattern: fixed popular
  // chips instantly, cached-vocabulary search results plus live
  // autocomplete suggestions for the long tail.
  val popularOptions: List<ComicGenreOption> = emptyList(),
  val vocabularySuggestions: List<ComicGenreOption> = emptyList(),
  val vocabularyQuery: String = "",
  val isVocabularyLoading: Boolean = false,
  // fix203: per-dimension live search (parody / character /
  // artist / group) — typing inside a dimension group searches
  // the whole cached vocabulary plus live autocomplete for
  // that dimension, not just its popular slice.
  val dimensionQueries: Map<ComicTagGroup, String> = emptyMap(),
  val dimensionSuggestions:
    Map<ComicTagGroup, List<ComicGenreOption>> = emptyMap(),
  val dimensionLoading: Set<ComicTagGroup> = emptySet(),
)

class ComicBrowseViewModel(
  private val comicRepository: ComicRepository,
) : ViewModel() {

  private val _uiState = MutableStateFlow(ComicBrowseUiState())
  val uiState: StateFlow<ComicBrowseUiState> = _uiState.asStateFlow()

  private var page = 1
  private var searchJob: Job? = null
  // fix256: paging fetch, tracked so typing/refresh can
  // cancel it instead of letting it run to completion
  // behind the user's search.
  private var loadMoreJob: Job? = null
  private var queryJob: Job? = null
  private var vocabularyJob: Job? = null
  private var vocabularyGeneration = 0
  private val dimensionJobs = HashMap<ComicTagGroup, Job?>()
  private val dimensionGenerations = HashMap<ComicTagGroup, Int>()
  private var generation = 0
  private var started = false
  // fix212: when page 1 last loaded — start() used to be a
  // one-shot for the whole process, so returning to the comic
  // tab hours later showed the same list forever.
  private var lastLoadedAtMs = 0L

  private companion object {
    // fix212: return-to-tab staleness guard (page cache TTL).
    const val STALE_REFRESH_MS = 5L * 60L * 1000L
  }

  /**
   * First load, called by the screen when it actually shows.
   * Deliberately not init: the adults-search ViewModel is created
   * before the password gate opens, and no comic traffic may run
   * while the section is still locked.
   */
  fun start() {
    if (!started) {
      started = true
      refresh()
      return
    }
    // fix212: stale return — keep the shown list, refresh
    // page 1 behind it (the merged cache is expired by then,
    // so this is a real reload, not a repaint).
    if (System.currentTimeMillis() - lastLoadedAtMs >=
      STALE_REFRESH_MS &&
      !_uiState.value.isLoading
    ) {
      refresh(silent = true)
    }
  }

  fun onQueryChange(query: String) {
    if (query == _uiState.value.filters.query) return
    // fix256: typing preempts the list load at the first
    // keystroke — the initial newest list and any paging
    // fetch are cancelled now; the debounced refresh below
    // starts the user's search. Generation bump keeps a
    // stale page from publishing meanwhile.
    generation += 1
    searchJob?.cancel()
    searchJob = null
    loadMoreJob?.cancel()
    loadMoreJob = null
    _uiState.update {
      it.copy(
        filters = it.filters.copy(query = query),
        isLoading = true,
        isLoadingMore = false,
      )
    }
    queryJob?.cancel()
    queryJob =
      viewModelScope.launch {
        delay(350L)
        refresh()
      }
  }

  fun applyFilters(filters: ComicFilters) {
    _uiState.update { it.copy(filters = filters) }
    refresh()
  }

  fun clearFilters() {
    val query = _uiState.value.filters.query
    applyFilters(ComicFilters(query = query))
  }

  fun loadGenreOptions() {
    // Popular chips are fixed and instant, like animation.
    if (_uiState.value.popularOptions.isEmpty()) {
      _uiState.update {
        it.copy(popularOptions = comicRepository.popularVocabulary())
      }
    }
    loadVocabulary(_uiState.value.vocabularyQuery)
    if (_uiState.value.genreOptions.isNotEmpty() || _uiState.value.isGenreLoading) return
    _uiState.update { it.copy(isGenreLoading = true) }
    viewModelScope.launch {
      when (val result = comicRepository.getGenreOptions()) {
        is NetworkResult.Success ->
          _uiState.update {
            it.copy(genreOptions = result.data, isGenreLoading = false)
          }
        is NetworkResult.Error ->
          _uiState.update { it.copy(isGenreLoading = false) }
      }
    }
  }

  /** fix203: typing inside one dimension filter group. */
  fun setDimensionQuery(group: ComicTagGroup, query: String) {
    _uiState.update {
      it.copy(
        dimensionQueries = it.dimensionQueries + (group to query),
      )
    }
    loadDimension(group, query)
  }

  private fun loadDimension(group: ComicTagGroup, query: String) {
    dimensionJobs[group]?.cancel()
    val generation = (dimensionGenerations[group] ?: 0) + 1
    dimensionGenerations[group] = generation
    if (query.isBlank()) {
      _uiState.update {
        it.copy(
          dimensionSuggestions =
            it.dimensionSuggestions - group,
          dimensionLoading = it.dimensionLoading - group,
        )
      }
      return
    }
    _uiState.update {
      it.copy(dimensionLoading = it.dimensionLoading + group)
    }
    dimensionJobs[group] =
      viewModelScope.launch {
        delay(350L)
        val cached =
          try {
            comicRepository.searchVocabulary(query)
              .filter { it.group == group }
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (dimensionGenerations[group] != generation) {
          return@launch
        }
        _uiState.update {
          it.copy(
            dimensionSuggestions =
              it.dimensionSuggestions + (group to cached),
          )
        }
        val suggested =
          try {
            comicRepository.suggestVocabulary(query)
              .filter { it.group == group }
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (dimensionGenerations[group] != generation) {
          return@launch
        }
        _uiState.update {
          it.copy(
            dimensionSuggestions =
              it.dimensionSuggestions + (group to
                ComicVocabulary.merge(emptyList(), cached + suggested)
                  .let { merged ->
                    ComicVocabulary.search(merged, query)
                  }),
            dimensionLoading = it.dimensionLoading - group,
          )
        }
      }
  }

  fun setVocabularyQuery(query: String) {
    _uiState.update { it.copy(vocabularyQuery = query) }
    loadVocabulary(query)
  }

  private fun loadVocabulary(query: String) {
    vocabularyJob?.cancel()
    val generation = ++vocabularyGeneration
    _uiState.update { it.copy(isVocabularyLoading = true) }
    vocabularyJob =
      viewModelScope.launch {
        if (query.isNotBlank()) delay(350L)
        val cached =
          try {
            comicRepository.searchVocabulary(query)
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (generation != vocabularyGeneration) return@launch
        // Cached results first; live suggestions merge in after,
        // without blanking the sheet meanwhile.
        _uiState.update {
          it.copy(
            vocabularySuggestions = cached,
            isVocabularyLoading = query.isNotBlank(),
          )
        }
        if (query.isBlank()) return@launch
        val suggested =
          try {
            comicRepository.suggestVocabulary(query)
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (generation != vocabularyGeneration) return@launch
        _uiState.update {
          it.copy(
            vocabularySuggestions =
              ComicVocabulary.merge(emptyList(), cached + suggested)
                .let { merged -> ComicVocabulary.search(merged, query) },
            isVocabularyLoading = false,
          )
        }
      }
  }

  fun refresh(
    forceRefresh: Boolean = false,
    silent: Boolean = false,
  ) {
    val gen = ++generation
    page = 1
    searchJob?.cancel()
    // fix256: a paging fetch belongs to the old list.
    loadMoreJob?.cancel()
    loadMoreJob = null
    if (!silent) {
      _uiState.update {
        it.copy(isLoading = true, isLoadingMore = false, isUnreachable = false)
      }
    }
    searchJob =
      viewModelScope.launch {
        when (
          val result = comicRepository.search(
            _uiState.value.filters,
            page = 1,
            forceRefresh = forceRefresh,
          )
        ) {
          is NetworkResult.Success -> {
            if (gen != generation) return@launch
            lastLoadedAtMs = System.currentTimeMillis()
            _uiState.update {
              it.copy(
                items = result.data.items,
                hasMore = result.data.hasMore,
                isLoading = false,
                isUnreachable = false,
              )
            }
          }
          is NetworkResult.Error -> {
            if (gen != generation) return@launch
            // fix212: a silent refresh failure keeps the shown
            // list instead of replacing it with the error state.
            if (silent && _uiState.value.items.isNotEmpty()) {
              return@launch
            }
            _uiState.update {
              it.copy(
                items = emptyList(),
                hasMore = false,
                isLoading = false,
                isUnreachable = true,
              )
            }
          }
        }
      }
  }

  fun loadMore() {
    val state = _uiState.value
    if (state.isLoading || state.isLoadingMore || !state.hasMore) return
    val gen = generation
    val nextPage = page + 1
    _uiState.update { it.copy(isLoadingMore = true) }
    loadMoreJob =
      viewModelScope.launch {
      when (val result = comicRepository.search(state.filters, page = nextPage)) {
        is NetworkResult.Success -> {
          if (gen != generation) return@launch
          page = nextPage
          _uiState.update {
            val seen = it.items.map { item -> item.id }.toSet()
            it.copy(
              items = it.items + result.data.items.filter { item -> item.id !in seen },
              hasMore = result.data.hasMore,
              isLoadingMore = false,
            )
          }
        }
        is NetworkResult.Error -> {
          if (gen != generation) return@launch
          // A later page failing stops the paging silently and
          // keeps the items, like the section pages.
          _uiState.update { it.copy(hasMore = false, isLoadingMore = false) }
        }
      }
    }
  }

  class Factory(
    private val comicRepository: ComicRepository,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(ComicBrowseViewModel::class.java)) {
        return ComicBrowseViewModel(comicRepository) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}

/** 1.0.71: classic comic details + chapter read states. */
data class ComicDetailsUiState(
  val details: ComicDetails? = null,
  val isLoading: Boolean = true,
  val isUnreachable: Boolean = false,
  // 1.0.77: a refused/removed item (NotFound, e.g. a
  // blacklisted details page) is not a network problem and
  // must not show the VPN hint.
  val isNotFound: Boolean = false,
  val progressByChapter: Map<String, ComicChapterProgress> = emptyMap(),
  val continueReading: ComicContinueReading? = null,
  // fix220: download state per chapter id (queued/downloading/
  // paused/completed/failed), for the chapter download buttons.
  val downloadsByChapter: Map<String, ComicDownloadItem> = emptyMap(),
  // fix232: manual «آپدیت» running; the chapter list
  // stays exactly as shown until fresh chapters land.
  val isRefreshingChapters: Boolean = false,
  // fix254: first-entry load + automatic rescue finished
  // with no chapters — the seed page says the load failed
  // (with retry) instead of looking like real details.
  val autoRescueFailed: Boolean = false,
)

/**
 * fix232/fix233: one finished comic chapter refresh.
 * fix252: [recovered] = the refresh ran from the error page
 * (no details were shown) and brought the details back, so
 * the toast says that instead of counting every chapter as
 * newly added.
 */
data class ComicRefreshResult(
  val addedCount: Int,
  val failed: Boolean,
  val recovered: Boolean = false,
)

class ComicDetailsViewModel(
  private val comicId: String,
  private val comicRepository: ComicRepository,
  // fix220: chapter downloads. Nullable so other call sites keep
  // compiling; without it the download buttons stay hidden.
  private val comicDownloadRepository: ComicDownloadRepository? = null,
  // fix252: the clicked card itself. Comic details used to
  // open with no seed at all (blank until the source answered,
  // error page when it did not); now the card's title, cover
  // and cover fallbacks show at once, exactly like the anime
  // seed, and stay if the load fails — the refresh button is
  // the retry. Chapters stay empty until real details land:
  // nothing is invented.
  private val seedSummary: ComicSummary? = null,
) : ViewModel() {

  private val _uiState =
    MutableStateFlow(
      ComicDetailsUiState(
        details =
          seedSummary
            ?.takeIf { it.id == comicId && it.title.isNotBlank() }
            ?.let { ComicDetails(summary = it) },
        isLoading = true,
      )
    )
  val uiState: StateFlow<ComicDetailsUiState> = _uiState.asStateFlow()

  // fix232: one result event per manual chapter refresh.
  private val _refreshResult =
    MutableSharedFlow<ComicRefreshResult>(extraBufferCapacity = 1)
  val refreshResult: SharedFlow<ComicRefreshResult> =
    _refreshResult.asSharedFlow()
  private var refreshJob: Job? = null

  // fix230: progress / continue / downloads bind to the
  // REAL details id. When the own source is down and the
  // details come from a proven same-title copy, that copy's
  // id is the one chapters download and progress saves
  // under — observing the route id showed empty ticks and
  // hid the downloads the page itself had queued.
  private var boundComicId: String? = null
  private var progressJob: Job? = null
  private var continueJob: Job? = null
  private var downloadsJob: Job? = null

  init {
    bindObservations(comicId)
    load()
  }

  private fun bindObservations(id: String) {
    if (boundComicId == id) return
    boundComicId = id
    progressJob?.cancel()
    continueJob?.cancel()
    downloadsJob?.cancel()
    // Rows of the previous id must not flash under the new
    // details while its own rows load.
    _uiState.update {
      it.copy(
        progressByChapter = emptyMap(),
        continueReading = null,
        downloadsByChapter = emptyMap(),
      )
    }
    progressJob =
      viewModelScope.launch {
        comicRepository.observeChapterProgress(id).collect { rows ->
          _uiState.update {
            it.copy(
              progressByChapter =
                rows.associateBy { row -> row.chapterId },
            )
          }
        }
      }
    continueJob =
      viewModelScope.launch {
        val continueReading = comicRepository.getContinueReading(id)
        _uiState.update { state ->
          state.copy(
            continueReading =
              continueReading?.takeIf { row ->
                val chapters = state.details?.chapters
                chapters == null ||
                  chapters.any { it.id == row.chapterId }
              },
          )
        }
      }
    val downloads = comicDownloadRepository
    if (downloads != null) {
      downloadsJob =
        viewModelScope.launch {
          downloads.observeForComic(id).collect { rows ->
            _uiState.update {
              it.copy(
                downloadsByChapter =
                  rows.associateBy { row -> row.chapterId },
              )
            }
          }
        }
    }
  }

  /** fix220: queue one chapter for offline reading. */
  fun downloadChapter(chapter: ComicChapter) {
    val details = _uiState.value.details ?: return
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.enqueueChapter(details, chapter) }
  }

  /** fix220: queue every chapter not already downloaded/queued. */
  fun downloadAllChapters() {
    val details = _uiState.value.details ?: return
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.enqueueAllChapters(details) }
  }

  fun pauseChapterDownload(item: ComicDownloadItem) {
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.pauseDownload(item.id) }
  }

  fun resumeChapterDownload(item: ComicDownloadItem) {
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.resumeDownload(item.id) }
  }

  fun deleteChapterDownload(item: ComicDownloadItem) {
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.deleteDownload(item.id) }
  }

  /**
   * fix252: error-page retry is a manual action, so it
   * bypasses the cross-source fallback cache (negative 60 s
   * / positive 10 min) exactly like «آپدیت» — it used to
   * re-read the cached failure and fail identically.
   */
  fun retry() {
    if (_uiState.value.isRefreshingChapters) return
    load(forceRefresh = true)
  }

  /**
   * fix232: the manual «آپدیت» button — fresh getDetails
   * with the fallback cache bypassed. The current chapter
   * list stays on screen while it runs; on success the
   * fresh list replaces it only when it is at least as
   * complete (a shorter fresh list unions by chapter id,
   * so downloaded/known chapters never vanish), and one
   * result event reports added chapters / completeness.
   * Cross-source chapter union is a separate round.
   */
  fun refreshChapters() {
    val current = _uiState.value
    if (current.isRefreshingChapters) return
    // fix252: with a seed card on screen the refresh button
    // is visible during the first load; a manual refresh
    // racing that load could land the older snapshot last.
    // Once the load settles (success or failure) refresh is
    // the retry, as before. It also runs from the error page
    // (details == null); the error stays visible with the
    // button spinning until fresh details land or the result
    // event reports failure.
    if (current.isLoading) return
    val hadDetails = current.details != null
    val beforeIds =
      current.details?.chapters?.map { it.id }?.toSet()
        ?: emptySet()
    _uiState.update { it.copy(isRefreshingChapters = true) }
    refreshJob =
      viewModelScope.launch {
        var complete = false
        try {
          when (
            val result =
              comicRepository.getDetails(comicId, forceRefresh = true)
          ) {
            is NetworkResult.Success -> {
              complete = true
              bindObservations(result.data.summary.id)
              _uiState.update { state ->
                val known = state.details
                val merged =
                  if (known == null ||
                    known.summary.id != result.data.summary.id
                  ) {
                    result.data
                  } else {
                    val freshIds =
                      result.data.chapters.map { it.id }.toSet()
                    val missing =
                      known.chapters.filter { it.id !in freshIds }
                    if (missing.isEmpty()) {
                      result.data
                    } else {
                      result.data.copy(
                        chapters = result.data.chapters + missing,
                      )
                    }
                  }
                state.copy(
                  details = merged,
                  isLoading = false,
                  isUnreachable = false,
                  isNotFound = false,
                  continueReading =
                    state.continueReading?.takeIf { row ->
                      merged.chapters.any { chapter ->
                        chapter.id == row.chapterId
                      }
                    },
                )
              }
            }
            is NetworkResult.Error -> {
              // Keep the shown list; only the result event
              // says the check did not finish.
            }
          }
        } catch (t: Throwable) {
          if (t is CancellationException) throw t
          complete = false
        }
        val afterIds =
          _uiState.value.details?.chapters?.map { it.id }?.toSet()
            ?: beforeIds
        _uiState.update { it.copy(isRefreshingChapters = false) }
        _refreshResult.emit(
          ComicRefreshResult(
            addedCount =
              if (hadDetails) (afterIds - beforeIds).size else 0,
            // fix252: a completed check that still leaves the
            // chapter list EMPTY is not «no update needed» —
            // the honest state is the error one. Only a
            // non-empty list with nothing added may say
            // everything is up to date.
            failed = !complete || afterIds.isEmpty(),
            recovered = complete && !hadDetails,
          )
        )
      }
  }

  private fun load(forceRefresh: Boolean = false) {
    _uiState.update {
      it.copy(
        isLoading = true,
        isUnreachable = false,
        isNotFound = false,
        autoRescueFailed = false,
      )
    }
    viewModelScope.launch {
      var result = comicRepository.getDetails(comicId, forceRefresh)
      // fix253: automatic first-entry rescue, same as the
      // other sections — a first load that errors, lands
      // with no chapters, or lands short of the promised
      // chapter count immediately re-runs the forced walk
      // the «آپدیت» button runs (fallback cache bypassed),
      // instead of waiting for a tap. A healthy complete
      // page pays nothing extra, and the forced result only
      // replaces the first when it is actually better, so a
      // failed rescue never hides what already landed. The
      // seed card stays on screen while it runs.
      if (!forceRefresh) {
        val hollow =
          when (result) {
            is NetworkResult.Error -> true
            is NetworkResult.Success ->
              result.data.chapters.isEmpty() ||
                (result.data.summary.chapterCount ?: 0) >
                  result.data.chapters.size
          }
        if (hollow) {
          val forced =
            try {
              comicRepository.getDetails(comicId, forceRefresh = true)
            } catch (t: Throwable) {
              if (t is CancellationException) throw t
              null
            }
          if (forced is NetworkResult.Success) {
            val first = result
            val better =
              first is NetworkResult.Error ||
                (first is NetworkResult.Success &&
                  forced.data.chapters.size >
                    first.data.chapters.size)
            if (better) result = forced
          }
          // fix254: second forced walk, like the manual
          // «آپدیت» tap that used to be needed — still hollow
          // after the first rescue gets one more chance
          // before the page honestly reports failure.
          val stillHollow =
            when (val r = result) {
              is NetworkResult.Error -> true
              is NetworkResult.Success ->
                r.data.chapters.isEmpty()
            }
          if (stillHollow) {
            val second =
              try {
                comicRepository.getDetails(
                  comicId,
                  forceRefresh = true,
                )
              } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
              }
            if (second is NetworkResult.Success &&
              second.data.chapters.isNotEmpty()
            ) {
              result = second
            }
          }
        }
      }
      when (result) {
        is NetworkResult.Success -> {
          // fix230: rebind to the real (possibly substitute)
          // id before the chapter list renders its ticks.
          bindObservations(result.data.summary.id)
          _uiState.update {
            it.copy(
              details = result.data,
              isLoading = false,
              isUnreachable = false,
              isNotFound = false,
              autoRescueFailed = result.data.chapters.isEmpty(),
              continueReading =
                it.continueReading?.takeIf { row ->
                  result.data.chapters.any { chapter ->
                    chapter.id == row.chapterId
                  }
                },
            )
          }
        }
        is NetworkResult.Error ->
          _uiState.update {
            it.copy(
              isLoading = false,
              isUnreachable = true,
              isNotFound = result.failure is NetworkFailure.NotFound,
              autoRescueFailed = true,
            )
          }
      }
    }
  }

  class Factory(
    private val comicId: String,
    private val comicRepository: ComicRepository,
    private val comicDownloadRepository: ComicDownloadRepository? = null,
    private val seedSummary: ComicSummary? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(ComicDetailsViewModel::class.java)) {
        return ComicDetailsViewModel(
          comicId,
          comicRepository,
          comicDownloadRepository,
          seedSummary,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}

/**
 * 1.0.71: the reader — details (for the chapter list) + the open
 * chapter's pages. Progress saves are debounced: scrolling fires
 * a page change per page, Room only needs the resting position.
 */
data class ComicReaderUiState(
  val details: ComicDetails? = null,
  val content: ComicChapterContent? = null,
  val initialPage: Int = 0,
  val isLoading: Boolean = true,
  val isUnreachable: Boolean = false,
  // 1.0.77: see ComicDetailsUiState.isNotFound.
  val isNotFound: Boolean = false,
  // fix267: a failed chapter switch stays VISIBLE over the
  // current chapter (it used to fail silently behind it),
  // with the failure kind for an honest message + retry.
  val chapterError: NetworkFailure? = null,
  val failedChapterId: String? = null,
  // fix220: download state per chapter id; the top bar shows the
  // current chapter's state (download / progress / downloaded).
  val downloadsByChapter: Map<String, ComicDownloadItem> = emptyMap(),
) {
  /** fix220: true when the open chapter renders from disk. */
  val isOfflineChapter: Boolean
    get() = content?.pages?.firstOrNull()?.imageUrl?.startsWith("file:") == true
}

class ComicReaderViewModel(
  private val comicId: String,
  private val initialChapterId: String,
  private val initialPage: Int,
  private val comicRepository: ComicRepository,
  // fix220: chapter downloads from the reader top bar. Nullable
  // so other call sites keep compiling.
  private val comicDownloadRepository: ComicDownloadRepository? = null,
) : ViewModel() {

  private val _uiState = MutableStateFlow(ComicReaderUiState(initialPage = initialPage))
  val uiState: StateFlow<ComicReaderUiState> = _uiState.asStateFlow()

  private var saveJob: Job? = null
  private var loadJob: Job? = null
  // fix228: last resting page, flushed on exit (the 400 ms
  // debounce used to lose it on a fast close) and used when
  // details arrive after the user already scrolled.
  private var lastPageIndex: Int = initialPage

  // fix230: the id the open content really belongs to —
  // the route id until details/content prove a substitute
  // copy served them. Downloads observe THIS id.
  private var boundComicId: String? = null
  private var downloadsJob: Job? = null

  init {
    bindDownloads(comicId)
    loadDetails()
    openChapter(initialChapterId, initialPage)
  }

  private fun bindDownloads(id: String) {
    if (boundComicId == id) return
    boundComicId = id
    downloadsJob?.cancel()
    _uiState.update { it.copy(downloadsByChapter = emptyMap()) }
    val downloads = comicDownloadRepository ?: return
    downloadsJob =
      viewModelScope.launch {
        downloads.observeForComic(id).collect { rows ->
          _uiState.update {
            it.copy(
              downloadsByChapter =
                rows.associateBy { row -> row.chapterId },
            )
          }
        }
      }
  }

  /** fix220: queue the open chapter for offline reading. */
  fun downloadCurrentChapter() {
    val details = _uiState.value.details ?: return
    val content = _uiState.value.content ?: return
    // fix230: never queue a chapter under a details id the
    // content does not belong to (substitute chapter under
    // the original id, or the reverse) — the row would
    // resolve against the wrong source forever.
    if (details.summary.id != content.comicId) return
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch {
      downloads.enqueueChapter(details, content.chapter)
    }
  }

  fun pauseCurrentChapterDownload() {
    val item = currentDownload() ?: return
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.pauseDownload(item.id) }
  }

  fun resumeCurrentChapterDownload() {
    val item = currentDownload() ?: return
    val downloads = comicDownloadRepository ?: return
    viewModelScope.launch { downloads.resumeDownload(item.id) }
  }

  private fun currentDownload(): ComicDownloadItem? {
    val chapterId = _uiState.value.content?.chapter?.id ?: return null
    return _uiState.value.downloadsByChapter[chapterId]
  }

  fun retry() {
    // fix267: retry the chapter that actually failed.
    val chapterId = _uiState.value.failedChapterId
      ?: _uiState.value.content?.chapter?.id ?: initialChapterId
    loadDetails()
    openChapter(chapterId, _uiState.value.initialPage)
  }

  fun openChapter(chapterId: String, page: Int = 0) {
    lastPageIndex = page
    loadJob?.cancel()
    _uiState.update {
      it.copy(
        isLoading = true,
        isUnreachable = false,
        isNotFound = false,
        chapterError = null,
        failedChapterId = null,
        initialPage = page,
      )
    }
    loadJob =
      viewModelScope.launch {
        // fix230: once a substitute proved itself, later
        // chapters open under its real id directly instead
        // of re-running the cross-source search per chapter.
        val loadedDetails = _uiState.value.details
        val requestComicId =
          when {
            // Picked from the shown chapter list: that
            // list's own id owns the chapter id.
            loadedDetails != null &&
              loadedDetails.chapters.any { it.id == chapterId } ->
              loadedDetails.summary.id
            // Next/previous from the open content: the
            // content's real id owns its neighbour ids.
            boundComicId != null && boundComicId != comicId ->
              boundComicId!!
            else -> comicId
          }
        when (
          val result =
            comicRepository.getChapter(requestComicId, chapterId)
        ) {
          is NetworkResult.Success -> {
            bindDownloads(result.data.comicId)
            _uiState.update {
              it.copy(
                content = result.data,
                isLoading = false,
                isUnreachable = false,
                isNotFound = false,
                chapterError = null,
                failedChapterId = null,
                initialPage =
                  page.coerceIn(0, (result.data.pages.size - 1).coerceAtLeast(0)),
              )
            }
            saveProgressNow(_uiState.value.initialPage)
          }
          is NetworkResult.Error ->
            _uiState.update {
              it.copy(
                isLoading = false,
                isUnreachable = true,
                isNotFound = result.failure is NetworkFailure.NotFound,
                chapterError = result.failure,
                failedChapterId = chapterId,
              )
            }
        }
      }
  }

  /** Debounced position save (chapter tick + Library history row). */
  fun onPageChanged(pageIndex: Int) {
    lastPageIndex = pageIndex
    saveJob?.cancel()
    saveJob =
      viewModelScope.launch {
        delay(400L)
        saveProgressNow(pageIndex)
      }
  }

  private suspend fun saveProgressNow(pageIndex: Int) {
    val content = _uiState.value.content ?: return
    if (content.pages.isEmpty()) return
    val page = pageIndex.coerceIn(0, content.pages.size - 1)
    val details = _uiState.value.details
    // fix230: progress saves under the CONTENT's real id,
    // and the details payload is only used when it is that
    // same comic — substitute details must never absorb
    // the original chapter's progress (or the reverse).
    if (details != null && details.summary.id == content.comicId) {
      comicRepository.saveProgress(
        details = details,
        chapterId = content.chapter.id,
        chapterTitle = content.chapter.title,
        pageIndex = page,
        pageCount = content.pages.size,
      )
      return
    }
    if (details != null) {
      // Same proven work, different id: title/cover are
      // honest for the content id, the chapter is its own.
      comicRepository.saveProgressOffline(
        comicId = content.comicId,
        title = details.summary.title,
        coverUrl =
          details.summary.coverUrl?.takeIf { it.isNotBlank() }
            ?: details.summary.coverFallbackUrls.firstOrNull(),
        chapterId = content.chapter.id,
        chapterTitle = content.chapter.title,
        pageIndex = page,
        pageCount = content.pages.size,
      )
      return
    }
    // fix228: details never loaded (source down) but the
    // chapter is downloaded — save from the download row's
    // title/cover instead of dropping the progress.
    val download =
      _uiState.value.downloadsByChapter[content.chapter.id]
        ?.takeIf { it.comicId == content.comicId }
        ?: return
    comicRepository.saveProgressOffline(
      comicId = content.comicId,
      title = download.comicTitle,
      coverUrl = download.localCoverUrl ?: download.coverUrl,
      chapterId = content.chapter.id,
      chapterTitle = content.chapter.title,
      pageIndex = page,
      pageCount = content.pages.size,
    )
  }

  override fun onCleared() {
    // fix228: flush the resting page on a fast exit; the
    // viewModelScope is already cancelled here, so the final
    // Room write runs on its own IO scope.
    val page = lastPageIndex
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
      runCatching { saveProgressNow(page) }
    }
    super.onCleared()
  }

  private fun loadDetails() {
    viewModelScope.launch {
      when (val result = comicRepository.getDetails(comicId)) {
        is NetworkResult.Success -> {
          // fix230: downloads follow the real details id;
          // the content bind (when it lands) wins if the
          // two ever disagree.
          if (_uiState.value.content == null) {
            bindDownloads(result.data.summary.id)
          }
          _uiState.update { it.copy(details = result.data) }
          // The chapter may have loaded first; record the resting
          // position now that the details (title/cover) exist.
          if (_uiState.value.content != null) {
            saveProgressNow(lastPageIndex)
          }
        }
        is NetworkResult.Error -> Unit
      }
    }
  }

  class Factory(
    private val comicId: String,
    private val initialChapterId: String,
    private val initialPage: Int,
    private val comicRepository: ComicRepository,
    private val comicDownloadRepository: ComicDownloadRepository? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(ComicReaderViewModel::class.java)) {
        return ComicReaderViewModel(
          comicId,
          initialChapterId,
          initialPage,
          comicRepository,
          comicDownloadRepository,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
