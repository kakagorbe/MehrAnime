package com.example.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.remote.adult.AdultPasswordStore
import com.example.data.remote.adult.PasswordCheckOutcome
import com.example.data.remote.streaming.SourceIds
import com.example.domain.model.ComicContinueReading
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.WatchlistAnime
import com.example.domain.model.WatchlistStatus
import com.example.domain.repository.ComicDownloadRepository
import com.example.domain.repository.ComicRepository
import com.example.domain.repository.LibraryRepository
import com.example.ui.home.AdultsPasswordError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class LibrarySortMode {
  TITLE,
  RECENTLY_ADDED,
}

/** 1.0.50: which adults list the Library is showing, if any. NONE is the normal lists. */
enum class LibraryAdultsView {
  NONE,
  HISTORY,
  WATCHLIST,
}

/**
 * 1.0.71: the three adults-history buttons (هنتای | فیلم ۱۸+ |
 * کمیک). Each shows only its own history, last viewed first —
 * the lists are never mixed.
 */
enum class AdultsHistoryKind {
  HENTAI,
  SEX_VIDEO,
  COMIC,
  ANIMATION,
}

class LibraryViewModel(
  private val libraryRepository: LibraryRepository,
  // 1.0.50: the SAME AdultPasswordStore instance as the home Adults
  // section and the adults search (MainShell creates it once) — the
  // session unlock is shared: unlocking once unlocks all of them for
  // the session, closing the app locks them again. Nullable so other
  // call sites keep compiling; without it the gate never unlocks.
  private val adultPasswordStore: AdultPasswordStore? = null,
  // 1.0.71: comic continue-reading history. Nullable so other
  // call sites keep compiling; without it the comic tab is empty.
  private val comicRepository: ComicRepository? = null,
  // fix220: downloaded comic chapters for the gated comic
  // history. Nullable so other call sites keep compiling.
  private val comicDownloadRepository: ComicDownloadRepository? = null,
) : ViewModel() {

  init {
    // fix228: a subscription expiring while an adults view is
    // open re-locks it (back to the normal lists) instead of
    // leaving adult posters/titles on screen until the user
    // leaves the view by hand.
    viewModelScope.launch {
      while (true) {
        delay(15_000L)
        if (_adultsView.value != LibraryAdultsView.NONE &&
          adultPasswordStore?.isUnlockedThisSession != true
        ) {
          _adultsView.value = LibraryAdultsView.NONE
          pendingAdultsView = LibraryAdultsView.NONE
          _showAdultsPasswordDialog.value = false
        }
      }
    }
  }

  private val _sortMode = MutableStateFlow(LibrarySortMode.RECENTLY_ADDED)
  val sortMode: StateFlow<LibrarySortMode> = _sortMode.asStateFlow()

  fun setSortMode(mode: LibrarySortMode) {
    _sortMode.value = mode
  }

  // 1.0.5: library-status filter. Null = "all statuses" (the old
  // unfiltered list). The filter survives rotation via the ViewModel,
  // like the sort mode; it is not persisted — reopening the library
  // always starts unfiltered.
  private val _statusFilter = MutableStateFlow<WatchlistStatus?>(null)
  val statusFilter: StateFlow<WatchlistStatus?> = _statusFilter.asStateFlow()

  fun setStatusFilter(status: WatchlistStatus?) {
    _statusFilter.value = status
  }

  // Raw watchlist, shared by the filtered list and the per-status
  // counts below so the database is observed once, not twice.
  private val rawWatchlist: StateFlow<List<WatchlistAnime>?> =
    libraryRepository.observeWatchlist()
      // 1.0.17: adult titles never appear in the library (list or counts).
      // 1.0.50: the 1.0.17 filter only named HANIME — SEXVIDEO (added
      // 1.0.35) leaked into the normal lists too. Both adult kinds are
      // excluded now; their items live in adultWatchlist below, shown
      // only behind the password gate.
      .map { list -> list?.filter { !isAdultId(it.animeId) } }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  /**
   * 1.0.50: the adults half of the watchlist — HANIME + SEXVIDEO only.
   * Same sort as the normal list; the status filter does not apply
   * here (its chips are hidden in the adults view). Shown only behind
   * the adults password gate (see onAdultsWatchlistClicked).
   */
  val adultWatchlist: StateFlow<List<WatchlistAnime>?> =
    combine(
        libraryRepository.observeWatchlist(),
        _sortMode,
      ) { list, mode ->
        val adults = list.filter { isAdultId(it.animeId) }
        when (mode) {
          LibrarySortMode.TITLE -> adults.sortedBy { it.title.lowercase() }
          else -> adults.sortedByDescending { it.addedAtEpochMs }
        }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  /** Per-status counts of the whole watchlist (ignores the active filter). */
  val statusCounts: StateFlow<Map<WatchlistStatus, Int>> =
    rawWatchlist
      .map { list -> list.orEmpty().groupingBy { it.libraryStatus }.eachCount() }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyMap(),
      )

  // Null until the first database emission arrives, so the UI can show a
  // shimmer instead of a false empty state on first load.
  val watchlist: StateFlow<List<WatchlistAnime>?> =
    combine(
        rawWatchlist,
        _sortMode,
        _statusFilter,
      ) { list, mode, filter ->
        val filtered =
          if (list == null) null
          else if (filter == null) list
          else list.filter { it.libraryStatus == filter }
        when {
          filtered == null -> null
          mode == LibrarySortMode.TITLE -> filtered.sortedBy { it.title.lowercase() }
          else -> filtered.sortedByDescending { it.addedAtEpochMs }
        }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  val continueWatching: StateFlow<List<ContinueWatchingProgress>?> =
    combine(
        libraryRepository.observeContinueWatching(limit = 50),
        _sortMode,
      ) { list, mode ->
        // 1.0.17: adult titles never appear in the library history.
        // 1.0.50: same SEXVIDEO gap as the watchlist above — both
        // adult kinds are excluded now; their items live in
        // adultContinueWatching below, shown only behind the gate.
        val normal = list.filter { !isAdultId(it.animeId) }
        when (mode) {
          LibrarySortMode.TITLE -> normal.sortedBy { it.animeTitle.lowercase() }
          LibrarySortMode.RECENTLY_ADDED -> normal.sortedByDescending { it.updatedAtEpochMs }
        }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  /**
   * 1.0.50: the adults half of the watch history — HANIME + SEXVIDEO
   * only, same sort as the normal history. The window is wider than
   * the normal history's 50 (200 recent rows): adult items are sparse
   * among recent history, and a 50-row window could miss them
   * entirely when the user watched a lot of normal anime since. Shown
   * only behind the adults password gate (see onAdultsHistoryClicked).
   */
  val adultContinueWatching: StateFlow<List<ContinueWatchingProgress>?> =
    combine(
        libraryRepository.observeContinueWatching(limit = 200),
        _sortMode,
      ) { list, mode ->
        val adults = list.filter { isAdultId(it.animeId) }
        when (mode) {
          LibrarySortMode.TITLE -> adults.sortedBy { it.animeTitle.lowercase() }
          LibrarySortMode.RECENTLY_ADDED -> adults.sortedByDescending { it.updatedAtEpochMs }
        }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  // 1.0.71: adults history split by kind, always last-viewed
  // first (the library sort mode does not apply inside the
  // adults history — Amin's rule for the three buttons).
  val hentaiHistory: StateFlow<List<ContinueWatchingProgress>?> =
    adultContinueWatching
      .map { list ->
        list
          ?.filter { progress ->
            val kind = SourceIds.kindOf(progress.animeId)
            kind == SourceIds.SourceKind.HANIME ||
              kind == SourceIds.SourceKind.HENTAI_FALLBACK
          }
          ?.sortedByDescending { it.updatedAtEpochMs }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  val sexVideoHistory: StateFlow<List<ContinueWatchingProgress>?> =
    adultContinueWatching
      .map { list ->
        list
          ?.filter { progress ->
            SourceIds.kindOf(progress.animeId) == SourceIds.SourceKind.SEXVIDEO
          }
          ?.sortedByDescending { it.updatedAtEpochMs }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  /** Comic continue-reading — Library only, never any home row. */
  val comicHistory: StateFlow<List<ComicContinueReading>> =
    (comicRepository?.observeContinueReading() ?: flowOf(emptyList()))
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  /**
   * fix220: downloaded comic chapters — shown only inside the
   * gated comic history, above continue-reading, so a downloaded
   * chapter is reachable offline even with no reading history.
   */
  val comicDownloads: StateFlow<List<ComicDownloadItem>> =
    (comicDownloadRepository?.observeAll() ?: flowOf(emptyList()))
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  val animationHistory: StateFlow<List<ContinueWatchingProgress>?> =
    adultContinueWatching
      .map { list ->
        list
          ?.filter { progress ->
            SourceIds.kindOf(progress.animeId) ==
              SourceIds.SourceKind.ANIMATION
          }
          ?.sortedByDescending { it.updatedAtEpochMs }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null,
      )

  private val _adultsHistoryKind = MutableStateFlow(AdultsHistoryKind.HENTAI)
  val adultsHistoryKind: StateFlow<AdultsHistoryKind> =
    _adultsHistoryKind.asStateFlow()

  fun setAdultsHistoryKind(kind: AdultsHistoryKind) {
    _adultsHistoryKind.value = kind
  }

  fun removeComicFromHistory(comicId: String) {
    viewModelScope.launch {
      comicRepository?.removeFromHistory(comicId)
    }
  }

  fun removeFromWatchlist(animeId: Int) {
    viewModelScope.launch {
      libraryRepository.removeFromWatchlist(animeId)
    }
  }

  // 1.0.20: library progress rings — completed-episode counts per anime.
  // The count is the number of DISTINCT (season, episode) rows whose
  // position passed WATCHED_THRESHOLD_PERCENT (EpisodeProgress.isCompleted)
  // — the same read-time cut-off as the details episode tick. One
  // observeEpisodeProgress flow per anime id currently in the watchlist
  // or the history; an anime with no episode-progress rows at all is
  // absent from the map, and the UI draws no ring for it (never a fake
  // 0% or 100%). No new repository/DAO method — only the existing
  // observeEpisodeProgress(animeId) is surfaced here.
  val episodeProgressCounts: StateFlow<Map<Int, Int>> =
    combine(rawWatchlist, continueWatching, adultWatchlist, adultContinueWatching) { watchlist, history, adultList, adultHistory ->
        val ids = LinkedHashSet<Int>()
        watchlist.orEmpty().forEach { ids += it.animeId }
        history.orEmpty().forEach { ids += it.animeId }
        // 1.0.50: the adults views need their rings too — their ids
        // were invisible here while the adults lists were ungated.
        adultList.orEmpty().forEach { ids += it.animeId }
        adultHistory.orEmpty().forEach { ids += it.animeId }
        ids.toList()
      }
      .flatMapLatest { ids ->
        if (ids.isEmpty()) {
          flowOf(emptyMap())
        } else {
          combine(
            ids.map { id ->
              libraryRepository.observeEpisodeProgress(id).map { rows ->
                id to
                  rows.filter { it.isCompleted }
                    .distinctBy { it.seasonNumber to it.episodeNumber }
                    .size
              }
            }
          ) { pairs ->
            pairs.toMap()
          }
        }
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyMap(),
      )

  // 1.0.20: known total episode counts per anime id, from the watchlist
  // rows (episodesCount saved at add time). The history items carry no
  // total themselves, so their rings read the total from this map; an
  // anime that is not in the watchlist (or has no known total) gets no
  // ring. Lives on rawWatchlist, not the filtered list, so an active
  // status filter can never hide a history ring. 1.0.50: the adults
  // watchlist contributes too, so adult history rings work as well.
  val totalEpisodesById: StateFlow<Map<Int, Int>> =
    combine(rawWatchlist, adultWatchlist) { list, adultList ->
        (list.orEmpty() + adultList.orEmpty()).mapNotNull { item ->
          item.episodesCount?.takeIf { it > 0 }?.let { item.animeId to it }
        }.toMap()
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyMap(),
      )

  /**
   * 1.0.50: an adult anime id — either adult kind (HANIME hentai or
   * SEXVIDEO film 18+). The normal library lists exclude these ids;
   * the adults lists include only these ids.
   *
   * 1.0.59: the third adult kind — HENTAI_FALLBACK (multi-source
   * search rows) — joins them.
   */
  private fun isAdultId(animeId: Int): Boolean {
    val kind = SourceIds.kindOf(animeId)
    return kind == SourceIds.SourceKind.HANIME ||
      kind == SourceIds.SourceKind.HENTAI_FALLBACK ||
      kind == SourceIds.SourceKind.ANIMATION ||
      kind == SourceIds.SourceKind.SEXVIDEO
  }

  // 1.0.50: adults gate — the Library's entries for the adults
  // history/watchlist. Same session unlock as the home Adults section
  // and the adults search: the shared AdultPasswordStore flag.
  private val _adultsView = MutableStateFlow(LibraryAdultsView.NONE)
  val adultsView: StateFlow<LibraryAdultsView> = _adultsView.asStateFlow()

  private val _showAdultsPasswordDialog = MutableStateFlow(false)
  val showAdultsPasswordDialog: StateFlow<Boolean> = _showAdultsPasswordDialog.asStateFlow()

  private val _adultsPasswordError = MutableStateFlow<AdultsPasswordError?>(null)
  val adultsPasswordError: StateFlow<AdultsPasswordError?> = _adultsPasswordError.asStateFlow()

  // Which adults view the password prompt is for (the dialog outlives
  // the tap that opened it). Cleared on success and on dismiss.
  private var pendingAdultsView: LibraryAdultsView = LibraryAdultsView.NONE

  fun onAdultsHistoryClicked() {
    onAdultsEntryClicked(LibraryAdultsView.HISTORY)
  }

  fun onAdultsWatchlistClicked() {
    onAdultsEntryClicked(LibraryAdultsView.WATCHLIST)
  }

  private fun onAdultsEntryClicked(view: LibraryAdultsView) {
    // Already unlocked this session — open straight away, no second
    // password prompt (same rule as the home Adults section).
    if (adultPasswordStore?.isUnlockedThisSession == true) {
      _adultsView.value = view
      return
    }
    pendingAdultsView = view
    _adultsPasswordError.value = null
    _showAdultsPasswordDialog.value = true
  }

  /**
   * A correct password closes the dialog and opens the pending adults
   * view; a wrong one keeps the dialog open with the error shown.
   * Ignored when no dialog is showing.
   *
   * 1.0.53: a subscription key is accepted too (same rule as the
   * home Adults section — fixed first, then the Worker). A valid
   * subscription opens the pending view exactly like the fixed
   * password; an invalid/expired key shows the Worker's exact error
   * text; no answer from the Worker shows the unreachable error and
   * never unlocks.
   */
  fun onAdultsPasswordEntered(password: String) {
    if (!_showAdultsPasswordDialog.value) return
    viewModelScope.launch {
      when (adultPasswordStore?.verifyPasswordOrSubscription(password)) {
        PasswordCheckOutcome.OK -> {
          _showAdultsPasswordDialog.value = false
          _adultsPasswordError.value = null
          _adultsView.value = pendingAdultsView
          pendingAdultsView = LibraryAdultsView.NONE
        }
        PasswordCheckOutcome.WRONG, null -> {
          _adultsPasswordError.value = AdultsPasswordError.WRONG
        }
        PasswordCheckOutcome.SUBSCRIPTION_INVALID -> {
          _adultsPasswordError.value = AdultsPasswordError.SUBSCRIPTION_INVALID
        }
        PasswordCheckOutcome.UNREACHABLE -> {
          _adultsPasswordError.value = AdultsPasswordError.UNREACHABLE
        }
        PasswordCheckOutcome.TOO_MANY_ATTEMPTS -> {
          _adultsPasswordError.value = AdultsPasswordError.TOO_MANY_ATTEMPTS
        }
      }
    }
  }

  fun onAdultsPasswordDialogDismissed() {
    _showAdultsPasswordDialog.value = false
    _adultsPasswordError.value = null
    pendingAdultsView = LibraryAdultsView.NONE
  }

  /** Back from an adults view (back button or tab switch) — the unlock itself stays for the session. */
  fun onAdultsViewClosed() {
    _adultsView.value = LibraryAdultsView.NONE
  }

  fun removeFromHistory(animeId: Int) {
    viewModelScope.launch {
      libraryRepository.removeContinueWatching(animeId)
    }
  }

  fun clearWatchHistory() {
    viewModelScope.launch {
      libraryRepository.clearContinueWatching()
    }
  }

  class Factory(
    private val libraryRepository: LibraryRepository,
    private val adultPasswordStore: AdultPasswordStore? = null,
    private val comicRepository: ComicRepository? = null,
    private val comicDownloadRepository: ComicDownloadRepository? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(LibraryViewModel::class.java)) {
        return LibraryViewModel(
          libraryRepository,
          adultPasswordStore,
          comicRepository,
          comicDownloadRepository,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
