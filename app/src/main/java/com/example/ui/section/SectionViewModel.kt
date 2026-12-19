package com.example.ui.section

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.remote.adult.AdultPasswordStore
import com.example.data.remote.adult.PasswordCheckOutcome
import com.example.data.remote.adult.SexVideoFeedKind
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.map
import com.example.domain.model.Anime
import com.example.domain.model.PagedAnimeResult
import com.example.domain.repository.AnimeRepository
import com.example.ui.home.AdultsPasswordError
import com.example.ui.navigation.SectionKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 1.0.26: one full section page — the "see all" behind a home row.
 * Page size is [SECTION_PAGE_SIZE] (20) everywhere.
 *
 * Data mapping (exact):
 * - TRENDING: [AnimeRepository.getSourceHomeFeeds] (cached) ->
 *   feeds.trending, page 1 only. The server has NO trending sort —
 *   AnimexItemsSort is only LATEST / RATING — so the home feed's 20
 *   popular-week items are all there is; there is no page 2.
 * - LATEST: browseAnime(sort = START_DATE_DESC), server pages.
 * - TOP_RATED: browseAnime(sort = SCORE_DESC), server pages.
 * - WEEKLY_RELEASE: [AnimeRepository.getSourceHomeFeeds] -> the full
 *   weekly schedule list, client-side paging 20/page.
 * - AIRING: browseAnime(sort = START_DATE_DESC, status = RELEASING).
 * - COMPLETED: browseAnime(sort = START_DATE_DESC, status = FINISHED).
 * - GENRE: browseAnime(sort = START_DATE_DESC, genres = [genre]).
 * - ADULTS_TRENDING / ADULTS_NEWEST:
 *   [AnimeRepository.getAdultSectionFeeds] -> the full trending /
 *   newest list, client-side paging 20/page.
 * - SEXVIDEO_TRENDING / SEXVIDEO_NEWEST (1.0.35): same call, the
 *   sex-video trending / newest lists instead. 1.0.36: server pages
 *   now — [AnimeRepository.getSexVideoFeedPage] fetches the next
 *   feed page per kind (TRENDING = most-viewed, NEWEST =
 *   newest-first) as the user scrolls, exactly like the anime
 *   server-paged kinds; no more slicing one fetched list.
 * - SEXVIDEO_TOP_RATED (fix235): same server paging, the
 *   top-rated feed page (kind = TOP_RATED).
 * - SEXVIDEO_FULL_VIDEO (1.0.40): same server paging, the
 *   FreePornVideos-only "full video 18+" feed
 *   ([AnimeRepository.getSexVideoFullVideoFeedPage]).
 * - SEXVIDEO_BRAZZERS (1.0.42): same server paging, the
 *   FreePornVideos-only "Brazzers" studio feed
 *   ([AnimeRepository.getSexVideoBrazzersFeedPage]).
 *
 * Client-side pages never re-fetch: the full list is fetched once
 * (page 1) and sliced. Server-paged kinds (anime + 1.0.36 sex-video)
 * fetch the next page per scroll instead. A page-1 error shows the
 * silent unreachable state; a later-page error keeps the items and
 * stops paging silently. Appended pages are deduped by id — no title
 * appears twice across pages.
 *
 * Adults gate: the adults kinds load nothing until
 * [AdultPasswordStore.isUnlockedThisSession] is true (unlocking in
 * the home section or the adults search unlocks here too for the
 * session). [unlock] verifies via the store, like
 * AdultSearchViewModel.unlock, then loads page 1. Closing the app
 * locks both again.
 */
class SectionViewModel(
  val kind: SectionKind,
  val genre: String,
  private val animeRepository: AnimeRepository,
  private val adultPasswordStore: AdultPasswordStore?,
) : ViewModel() {

  private val isAdultsKind =
    kind == SectionKind.ADULTS_TRENDING || kind == SectionKind.ADULTS_NEWEST ||
      kind == SectionKind.SEXVIDEO_TRENDING || kind == SectionKind.SEXVIDEO_NEWEST ||
      kind == SectionKind.SEXVIDEO_TOP_RATED ||
      kind == SectionKind.SEXVIDEO_FULL_VIDEO || kind == SectionKind.SEXVIDEO_BRAZZERS ||
      kind == SectionKind.ANIMATION

  private val _uiState =
    MutableStateFlow(
      SectionUiState(
        isLocked = isAdultsKind && adultPasswordStore?.isUnlockedThisSession != true,
        isLoading = !(isAdultsKind && adultPasswordStore?.isUnlockedThisSession != true),
      )
    )
  val uiState: StateFlow<SectionUiState> = _uiState.asStateFlow()

  // Client-side paging: the full list, fetched once on page 1.
  private var fullClientList: List<Anime>? = null
  private var currentPage = 1
  private var loadJob: Job? = null

  init {
    if (!_uiState.value.isLocked) {
      loadPage(1)
    }
  }

  /**
   * Verify the password. On success the session flag is set (inside
   * [AdultPasswordStore.verifyPasswordOrSubscription]) and page 1
   * loads. Returns null when unlocked — the dialog closes; otherwise
   * the error to show (a wrong password, an invalid/expired
   * subscription key, or no answer from the Worker). Suspend: the
   * subscription check is a network call. Without a store there is
   * nothing to verify against, so this always fails.
   *
   * 1.0.53: fixed password first, then a subscription key against
   * the Worker — same rule as the home Adults section.
   */
  suspend fun unlock(password: String): AdultsPasswordError? {
    val store = adultPasswordStore ?: return AdultsPasswordError.WRONG
    return when (store.verifyPasswordOrSubscription(password)) {
      PasswordCheckOutcome.OK -> {
        _uiState.update { it.copy(isLocked = false) }
        loadPage(1)
        null
      }
      PasswordCheckOutcome.WRONG -> AdultsPasswordError.WRONG
      PasswordCheckOutcome.SUBSCRIPTION_INVALID -> AdultsPasswordError.SUBSCRIPTION_INVALID
      PasswordCheckOutcome.UNREACHABLE -> AdultsPasswordError.UNREACHABLE
      PasswordCheckOutcome.TOO_MANY_ATTEMPTS ->
        AdultsPasswordError.TOO_MANY_ATTEMPTS
    }
  }

  /**
   * Retry page 1 after an unreachable (VPN) failure.
   * fix212: forced — a retry inside the 5-min page cache used
   * to repaint the same cached page (a fake refresh).
   */
  fun retry() {
    loadPage(1, forceRefresh = true)
  }

  /**
   * 1.0.49 (Fix 1): the section-page half of the home re-map —
   * a poster borrowed on the details page must reach this already-
   * loaded page too, with no refetch. Called on resume from
   * SectionScreen. Adults kinds only; other kinds never hold
   * registry cards, so the map comes back empty for them.
   * Animation included: its details load enriches the registry
   * entry with the full title/profile, and the card must show it
   * on return.
   */
  fun refreshCardMetadata() {
    if (!isAdultsKind) return
    val ids = _uiState.value.items.map { it.id }.distinct()
    if (ids.isEmpty()) return
    viewModelScope.launch {
      val cards =
        runCatching { animeRepository.getAdultRegistryCards(ids) }.getOrNull()
          ?: return@launch
      if (cards.isEmpty()) return@launch
      _uiState.update { s -> s.copy(items = s.items.patchRegistryCards(cards)) }
    }
  }

  /**
   * 1.0.52: the section-page half of the home re-filter — a video
   * proven dead on its details page must vanish from this
   * already-loaded page on return, with no refetch. Same resume hook
   * as [refreshCardMetadata] (SectionScreen calls both). Adults kinds
   * only; the dead set holds sex-video ids only, so Hanime items
   * are never matched. No network, no scroll reset.
   */
  fun refreshDeadVideos() {
    if (!isAdultsKind || kind == SectionKind.ANIMATION) return
    val ids = _uiState.value.items.map { it.id }.distinct()
    if (ids.isEmpty()) return
    viewModelScope.launch {
      val dead = runCatching { animeRepository.getDeadSexVideoIds(ids) }.getOrNull()
        ?: return@launch
      if (dead.isEmpty()) return@launch
      _uiState.update { s -> s.copy(items = s.items.filter { it.id !in dead }) }
    }
  }

  /**
   * Same patch as HomeViewModel — title/cover/duration/views from
   * the registry card win over the stale list copy; everything
   * else is returned unchanged. (Duplicated rather than shared:
   * the ViewModels live in different packages and stay
   * self-contained.)
   */
  private fun List<Anime>.patchRegistryCards(
    cards: Map<Int, Anime>,
  ): List<Anime> =
    map { anime ->
      val card = cards[anime.id] ?: return@map anime
      // Identity guard: bare-id patching must never borrow the
      // title/cover of a DIFFERENT item that reused this id.
      // Both sides carry their page URL on the episode; when
      // both are known and differ, this card stays untouched.
      val cardUrl = card.episodes.firstOrNull()?.externalSiteUrl
      val animeUrl = anime.episodes.firstOrNull()?.externalSiteUrl
      if (
        !cardUrl.isNullOrBlank() &&
          !animeUrl.isNullOrBlank() &&
          cardUrl != animeUrl
      ) {
        return@map anime
      }
      val title =
        card.displayTitle.takeIf { it.isNotBlank() } ?: anime.displayTitle
      val cover =
        card.coverImageUrl?.takeIf { it.isNotBlank() } ?: anime.coverImageUrl
      val duration = card.durationSeconds ?: anime.durationSeconds
      val views = maxOf(anime.views, card.views)
      if (
        title == anime.displayTitle &&
          cover == anime.coverImageUrl &&
          duration == anime.durationSeconds &&
          views == anime.views
      ) {
        return@map anime
      }
      anime.copy(
        displayTitle = title,
        romajiTitle = title,
        coverImageUrl = cover,
        durationSeconds = duration,
        durationMinutes = card.durationMinutes ?: anime.durationMinutes,
        views = views,
        episodes =
          anime.episodes.map { episode ->
            if (episode.thumbnailUrl.isNullOrBlank() && !cover.isNullOrBlank()) {
              episode.copy(thumbnailUrl = cover)
            } else {
              episode
            }
          },
      )
    }

  /** Append the next page (guarded by hasNextPage + loading flags). */
  fun loadNextPage() {
    val state = _uiState.value
    if (state.isLocked || state.isLoading || state.isLoadingMore || !state.hasNextPage) return
    loadPage(currentPage + 1)
  }

  private fun loadPage(page: Int, forceRefresh: Boolean = false) {
    if (_uiState.value.isLocked) return
    loadJob?.cancel()
    loadJob =
      viewModelScope.launch {
        if (page <= 1) {
          _uiState.update { it.copy(isLoading = true, isUnreachable = false) }
        } else {
          _uiState.update { it.copy(isLoadingMore = true) }
        }
        when (
          val result =
            fetchPage(
              page,
              forceRefresh = forceRefresh,
              onPartial = { partial ->
              // Staged loading: page 1 grows source by source;
              // later pages append/patch in place. Loading
              // flags stay on until the final merge lands.
              _uiState.update {
                it.copy(
                  items =
                    if (page <= 1) {
                      partial.distinctBy { anime -> anime.id }
                    } else {
                      mergeItems(it.items, partial)
                    },
                  isUnreachable = false,
                )
              }
              },
              onTitlesUpdated = { updated ->
                // Background title strengthening: patch the
                // shown cards in place by id — same list,
                // same order, loading flags untouched, so
                // scrolling and load-more never wait.
                if (updated.isNotEmpty()) {
                  val cards = updated.associateBy { it.id }
                  viewModelScope.launch {
                    _uiState.update { s ->
                      s.copy(
                        items = s.items.patchRegistryCards(cards),
                      )
                    }
                  }
                }
              },
            )
        ) {
          is NetworkResult.Success -> {
            val pageItems = result.data.items
            _uiState.update {
              it.copy(
                isLoading = false,
                isLoadingMore = false,
                items =
                  if (page <= 1) {
                    keepStrongerTitles(pageItems, it.items)
                  } else {
                    mergeItems(it.items, pageItems)
                  },
                isUnreachable = false,
                hasNextPage = result.data.hasNextPage,
              )
            }
            currentPage = result.data.currentPage
          }
          is NetworkResult.Error -> {
            if (page <= 1) {
              _uiState.update { it.copy(isLoading = false, isUnreachable = true) }
            } else {
              // Silent stop: keep the items, no more pages.
              _uiState.update { it.copy(isLoadingMore = false, hasNextPage = false) }
            }
          }
        }
      }
  }

  /**
   * One page of this section. Server-paged kinds go straight to
   * [AnimeRepository.browseAnime]; the feed kinds slice the full
   * list fetched once on page 1 (see [slicePage]). The [map] call
   * passes a feed error straight through as a page error.
   */
  /**
   * Append/patch merge for staged snapshots and final pages:
   * shown items keep their place (patched with the fresher
   * copy), new ids append in order. No duplicates, no jump.
   */
  private fun mergeItems(
    existing: List<Anime>,
    incoming: List<Anime>,
  ): List<Anime> {
    if (incoming.isEmpty()) return existing
    val byId = incoming.associateBy { it.id }
    val seen = existing.map { it.id }.toHashSet()
    return existing.map { old ->
      val fresh = byId[old.id] ?: return@map old
      // A background-strengthened title already on screen
      // must not regress to the fresh copy's weak one.
      val title =
        com.example.data.remote.adult.AdultTitles.better(
          fresh.displayTitle,
          old.displayTitle,
        )
      if (title == fresh.displayTitle) {
        fresh
      } else {
        fresh.copy(displayTitle = title, romajiTitle = title)
      }
    } + incoming.filter { seen.add(it.id) }
  }

  /** A patched strong title must survive the final merge. */
  private fun keepStrongerTitles(
    incoming: List<Anime>,
    current: List<Anime>,
  ): List<Anime> {
    if (current.isEmpty()) return incoming
    val byId = current.associateBy { it.id }
    return incoming.map { fresh ->
      val old = byId[fresh.id] ?: return@map fresh
      val title =
        com.example.data.remote.adult.AdultTitles.better(
          fresh.displayTitle,
          old.displayTitle,
        )
      if (title == fresh.displayTitle) {
        fresh
      } else {
        fresh.copy(displayTitle = title, romajiTitle = title)
      }
    }
  }

  private suspend fun fetchPage(
    page: Int,
    forceRefresh: Boolean = false,
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
  ): NetworkResult<PagedAnimeResult> {
    return when (kind) {
      SectionKind.TRENDING -> {
        // Page 1 only: the home feed's trending list IS the 20
        // popular-week items (no server trending sort exists), so
        // the slice never has a page 2.
        val cached = fullClientList
        if (cached != null && !forceRefresh) {
          NetworkResult.Success(slicePage(cached, page))
        } else {
          animeRepository.getSourceHomeFeeds(forceRefresh).map { feeds ->
            val full = feeds.trending.take(SECTION_PAGE_SIZE)
            fullClientList = full
            slicePage(full, page)
          }
        }
      }
      SectionKind.LATEST ->
        animeRepository.browseAnime(
          sort = listOf("START_DATE_DESC"),
          page = page,
          forceRefresh = forceRefresh,
        )
      SectionKind.TOP_RATED ->
        animeRepository.browseAnime(
          sort = listOf("SCORE_DESC"),
          page = page,
          forceRefresh = forceRefresh,
        )
      SectionKind.WEEKLY_RELEASE -> {
        val cached = fullClientList
        if (cached != null && !forceRefresh) {
          NetworkResult.Success(slicePage(cached, page))
        } else {
          animeRepository.getSourceHomeFeeds(forceRefresh).map { feeds ->
            fullClientList = feeds.weekly
            slicePage(feeds.weekly, page)
          }
        }
      }
      SectionKind.AIRING ->
        animeRepository.browseAnime(
          sort = listOf("START_DATE_DESC"),
          status = "RELEASING",
          page = page,
          forceRefresh = forceRefresh,
        )
      SectionKind.COMPLETED ->
        animeRepository.browseAnime(
          sort = listOf("START_DATE_DESC"),
          status = "FINISHED",
          page = page,
          forceRefresh = forceRefresh,
        )
      SectionKind.GENRE ->
        animeRepository.browseAnime(
          sort = listOf("START_DATE_DESC"),
          genres = listOf(genre),
          page = page,
          forceRefresh = forceRefresh,
        )
      SectionKind.ADULTS_TRENDING -> {
        val cached = fullClientList
        if (cached != null && !forceRefresh) {
          NetworkResult.Success(slicePage(cached, page))
        } else {
          animeRepository.getAdultSectionFeeds(forceRefresh).map { feeds ->
            fullClientList = feeds.trending
            slicePage(feeds.trending, page)
          }
        }
      }
      SectionKind.ADULTS_NEWEST -> {
        val cached = fullClientList
        if (cached != null && !forceRefresh) {
          NetworkResult.Success(slicePage(cached, page))
        } else {
          animeRepository.getAdultSectionFeeds(forceRefresh).map { feeds ->
            fullClientList = feeds.newest
            slicePage(feeds.newest, page)
          }
        }
      }
      SectionKind.SEXVIDEO_TRENDING -> {
        // 1.0.36: server pages — the next most-viewed feed page is
        // fetched as the user scrolls (no more slicing one list).
        animeRepository.getSexVideoFeedPage(
          kind = SexVideoFeedKind.TRENDING,
          page = page,
          onPartial = onPartial,
          onTitlesUpdated = onTitlesUpdated,
          forceRefresh = forceRefresh,
        ).map { feedPage ->
          PagedAnimeResult(
            items = feedPage.items,
            currentPage = page,
            lastPage = if (feedPage.hasMore) page + 1 else page,
            hasNextPage = feedPage.hasMore,
          )
        }
      }
      SectionKind.SEXVIDEO_NEWEST -> {
        // 1.0.36: server pages — the next newest-first feed page is
        // fetched as the user scrolls (no more slicing one list).
        animeRepository.getSexVideoFeedPage(
          kind = SexVideoFeedKind.NEWEST,
          page = page,
          onPartial = onPartial,
          onTitlesUpdated = onTitlesUpdated,
          forceRefresh = forceRefresh,
        ).map { feedPage ->
          PagedAnimeResult(
            items = feedPage.items,
            currentPage = page,
            lastPage = if (feedPage.hasMore) page + 1 else page,
            hasNextPage = feedPage.hasMore,
          )
        }
      }
      SectionKind.SEXVIDEO_TOP_RATED -> {
        // fix235: server pages — the next top-rated feed page is
        // fetched as the user scrolls (no more slicing one list).
        animeRepository.getSexVideoFeedPage(
          kind = SexVideoFeedKind.TOP_RATED,
          page = page,
          onPartial = onPartial,
          onTitlesUpdated = onTitlesUpdated,
          forceRefresh = forceRefresh,
        ).map { feedPage ->
          PagedAnimeResult(
            items = feedPage.items,
            currentPage = page,
            lastPage = if (feedPage.hasMore) page + 1 else page,
            hasNextPage = feedPage.hasMore,
          )
        }
      }
      SectionKind.SEXVIDEO_FULL_VIDEO -> {
        // 1.0.40: server pages — the next "full video 18+" page
        // (FreePornVideos only, "Full Video"-marked cards) is
        // fetched as the user scrolls, like the other sex-video kinds.
        animeRepository.getSexVideoFullVideoFeedPage(
          page = page,
          onTitlesUpdated = onTitlesUpdated,
          forceRefresh = forceRefresh,
        ).map { feedPage ->
          PagedAnimeResult(
            items = feedPage.items,
            currentPage = page,
            lastPage = if (feedPage.hasMore) page + 1 else page,
            hasNextPage = feedPage.hasMore,
          )
        }
      }
      SectionKind.SEXVIDEO_BRAZZERS -> {
        // 1.0.42: server pages — the next "Brazzers" studio page
        // (FreePornVideos only, /networks/brazzers-com/) is fetched
        // as the user scrolls, like the other sex-video kinds.
        animeRepository.getSexVideoBrazzersFeedPage(
          page = page,
          onTitlesUpdated = onTitlesUpdated,
          forceRefresh = forceRefresh,
        ).map { feedPage ->
          PagedAnimeResult(
            items = feedPage.items,
            currentPage = page,
            lastPage = if (feedPage.hasMore) page + 1 else page,
            hasNextPage = feedPage.hasMore,
          )
        }
      }
      SectionKind.ANIMATION -> {
        // 1.0.83: server pages — every animation source merged,
        // newest first, fetched page by page as the user scrolls.
        animeRepository.getAnimationFeedPage(
          page = page,
          onPartial = onPartial,
          onTitlesUpdated = onTitlesUpdated,
          forceRefresh = forceRefresh,
        ).map { feedPage ->
          PagedAnimeResult(
            items = feedPage.items,
            currentPage = page,
            lastPage = if (feedPage.hasMore) page + 1 else page,
            hasNextPage = feedPage.hasMore,
          )
        }
      }
    }
  }

  /** Slice [page] (1-based) out of a full client-side list. */
  private fun slicePage(full: List<Anime>, page: Int): PagedAnimeResult {
    val from = (page - 1) * SECTION_PAGE_SIZE
    val to = minOf(from + SECTION_PAGE_SIZE, full.size)
    val items = if (from < full.size) full.subList(from, to) else emptyList()
    val lastPage = maxOf(1, (full.size + SECTION_PAGE_SIZE - 1) / SECTION_PAGE_SIZE)
    return PagedAnimeResult(
      items = items,
      currentPage = page,
      lastPage = lastPage,
      hasNextPage = to < full.size,
    )
  }

  class Factory(
    private val kind: SectionKind,
    private val genre: String,
    private val animeRepository: AnimeRepository,
    private val adultPasswordStore: AdultPasswordStore?,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(SectionViewModel::class.java)) {
        return SectionViewModel(
          kind = kind,
          genre = genre,
          animeRepository = animeRepository,
          adultPasswordStore = adultPasswordStore,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
