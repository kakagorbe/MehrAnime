package com.example.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.remote.adult.AdultPasswordStore
import com.example.data.remote.adult.PasswordCheckOutcome
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.VpnDetector
import com.example.data.remote.streaming.SourceIds
import com.example.domain.model.Anime
import com.example.domain.model.ComicSummary
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.ComicRepository
import com.example.domain.repository.LibraryRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class HomeViewModel(
  private val animeRepository: AnimeRepository,
  private val libraryRepository: LibraryRepository,
  // 1.0.9: true when the device itself is online (MainShell wires the
  // real check). Only used to phrase the empty-home error honestly:
  // "no internet" is shown only when the device really is offline.
  private val isDeviceOnline: () -> Boolean = { true },
  // 1.0.17: adults-section password store. 1.0.21: one fixed password
  // for everyone — the store only verifies it, nothing is persisted.
  // Nullable so other call sites keep compiling; without it the gate
  // never unlocks.
  private val adultPasswordStore: AdultPasswordStore? = null,
  // 1.0.71: comics row source. Nullable so other call sites keep
  // compiling; without it the row simply stays empty.
  private val comicRepository: ComicRepository? = null,
) : ViewModel() {

  private val _uiState = MutableStateFlow(HomeUiState())
  val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

  private var feedsJob: Job? = null
  // 1.0.3: when the home feeds were last loaded (see refreshOnReturn).
  private var lastFeedsLoadedAtMs = 0L
  // fix212: adult rows had no return trigger at all — once
  // unlocked they stayed frozen for the whole session. Their
  // last successful load is tracked separately (5-min guard,
  // matching the page caches, so a guarded refresh inside the
  // window costs no requests).
  private var lastAdultsLoadedAtMs = 0L
  private var adultsJob: Job? = null
  // fix257: the comics row loads in its own launch (see
  // loadAdultsFeeds) so it lands the moment it arrives instead
  // of after the whole video feed. The generation counter
  // invalidates a superseded/locked load whose request returns
  // despite cancellation.
  private var adultsComicsJob: Job? = null
  private var adultsLoadGeneration = 0

  private companion object {
    const val ADULTS_STALE_REFRESH_MS = 5L * 60L * 1000L

    // fix258: anime home return guard, aligned with the adult
    // rows above, the comic tab and the repo's own 5-min home
    // cache (see refreshOnReturn).
    const val FEEDS_STALE_REFRESH_MS = 5L * 60L * 1000L
  }
  private var genreJob: Job? = null
  // 1.0.5: total episode counts by anime id, merged from the watchlist
  // (which stores them) and the feed items. Drives the "next up" row:
  // a next episode past the total means the series is fully watched.
  // Unknown totals stay absent (null) — never guessed.
  private var episodesCountByAnimeId: Map<Int, Int?> = emptyMap()

  init {
    observeLibraryData()
    loadHomeFeeds(forceRefresh = false)
    // fix228: the adults gate is shared — if it was opened in
    // search/library/assistant before home was created, show the
    // rows without a second password; if the subscription
    // expires while home stays open, re-lock and clear the rows.
    syncAdultsGate()
    viewModelScope.launch {
      while (true) {
        delay(15_000L)
        syncAdultsGate()
      }
    }
  }

  /**
   * fix228: sync the home adults state with the shared gate.
   * Open gate + home still locked (IDLE) -> load the rows
   * silently, no password again. Locked/expired gate + rows on
   * screen -> clear every adult row and fall back to IDLE, so
   * no adult title or cover stays visible after expiry.
   * UNREACHABLE is left alone (manual refresh retries it) so a
   * dead feed is never hammered by the periodic check.
   */
  private fun syncAdultsGate() {
    val store = adultPasswordStore ?: return
    val status = _uiState.value.adultsStatus
    if (store.isUnlockedThisSession) {
      if (status == AdultsStatus.IDLE && adultsJob?.isActive != true && adultsComicsJob?.isActive != true) {
        loadAdultsFeeds(silent = true)
      }
    } else if (status == AdultsStatus.UNLOCKED ||
      status == AdultsStatus.CHECKING
    ) {
      adultsJob?.cancel()
      adultsComicsJob?.cancel()
      adultsLoadGeneration++
      _uiState.update {
        it.copy(
          adultsTrending = emptyList(),
          adultsNewest = emptyList(),
          sexVideoTrending = emptyList(),
          sexVideoNewest = emptyList(),
          sexVideoTopRated = emptyList(),
          sexVideoFullVideo = emptyList(),
          sexVideoBrazzers = emptyList(),
          adultsAnimation = emptyList(),
          adultsAnimationNewest = emptyList(),
          adultsComics = emptyList(),
          adultsHanimeFailed = false,
          adultsSexVideoFailed = false,
          adultsAnimationFailed = false,
          adultsComicsFailed = false,
          adultsStatus = AdultsStatus.IDLE,
          showAdultsPasswordDialog = false,
          adultsPasswordError = null,
        )
      }
    }
  }

  private fun observeLibraryData() {
    viewModelScope.launch {
      combine(
          libraryRepository.observeContinueWatching(limit = 12),
          libraryRepository.observeWatchlist(),
        ) { continueList, watchlist ->
          continueList to watchlist
        }
        .collect { (continueList, watchlist) ->
          // 1.0.17: adult ids never appear in the normal home rows —
          // filter them out of continue-watching, the watchlist ids
          // and (via buildNextUpItems) the next-up row. 1.0.50: the
          // 1.0.17 filter only named HANIME — SEXVIDEO (added 1.0.35)
          // leaked through, and a sex video showed in Continue
          // Watching on home (user's screenshot, 2026-12-04). Both
          // adult kinds are excluded now; the progress data itself
          // stays recorded (the Library reads it for the gated
          // adults history), only this row filters it out.
          val normalContinue = continueList.filter { !isAdultId(it.animeId) }
          val normalWatchlist = watchlist.filter { !isAdultId(it.animeId) }
          // 1.0.5: watchlist rows carry the stored episode counts.
          // Only known counts are merged — a null count must never
          // erase a count learned from the feeds.
          episodesCountByAnimeId =
            episodesCountByAnimeId +
              normalWatchlist
                .filter { it.episodesCount != null }
                .associate { it.animeId to it.episodesCount }
          _uiState.update {
            it.copy(
              continueWatching = normalContinue,
              watchlistIds = normalWatchlist.map { item -> item.animeId }.toSet(),
              nextUpItems = buildNextUpItems(normalContinue, episodesCountByAnimeId),
            )
          }
        }
    }
  }

  /**
   * 1.0.50: an adult anime id — either adult kind (HANIME hentai or
   * SEXVIDEO film 18+). Used by the home-row filters above so adult
   * titles never appear in the normal home rows.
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

  /**
   * 1.0.10: the home lists come from ONE [AnimeRepository.getSourceHomeFeeds]
   * call — the six sections (trending / latest / top-rated / weekly /
   * airing / completed) are all Animex lists now, and there is no AniList
   * feed left to fall back to. A failed call keeps the previously loaded
   * items (if any) and marks every section failed, so the UI can offer a
   * per-section retry instead of silently dropping the sections; the
   * feed-level error is shown only when there is nothing to show at all.
   */
  fun loadHomeFeeds(forceRefresh: Boolean = false) {
    feedsJob?.cancel()
    feedsJob =
      viewModelScope.launch {
        _uiState.update { it.copy(isInitialLoading = true, feedErrorMessage = null) }

        // Read once here (feed lists are only written by this loader, so
        // this matches what the update below would have seen as `state`).
        val previous = _uiState.value
        // 1.0.10: DESIGN §2 — getSourceHomeFeeds(forceRefresh) bypasses
        // the repo's 5-min in-memory cache, like the other feed calls.
        // 1.0.88: rows appear as each of the five section
        // fetches lands; a pending section is empty, so its
        // current row is kept until the final result lands.
        val result =
          animeRepository.getSourceHomeFeeds(
            forceRefresh = forceRefresh,
            onPartial = { partial ->
              _uiState.update { state ->
                val trending =
                  partial.trending.distinctBy { it.id }
                state.copy(
                  isInitialLoading =
                    state.isInitialLoading &&
                      trending.isEmpty() &&
                      partial.latest.isEmpty() &&
                      partial.topRated.isEmpty() &&
                      partial.weekly.isEmpty() &&
                      partial.airing.isEmpty() &&
                      partial.completed.isEmpty(),
                  heroItems =
                    if (trending.isNotEmpty()) {
                      trending.take(6)
                    } else {
                      state.heroItems
                    },
                  trendingItems =
                    if (trending.isNotEmpty()) {
                      trending
                    } else {
                      state.trendingItems
                    },
                  latestItems =
                    if (partial.latest.isNotEmpty()) {
                      partial.latest.distinctBy { it.id }
                    } else {
                      state.latestItems
                    },
                  topRatedItems =
                    if (partial.topRated.isNotEmpty()) {
                      partial.topRated.distinctBy { it.id }
                    } else {
                      state.topRatedItems
                    },
                  weeklyReleaseItems =
                    if (partial.weekly.isNotEmpty()) {
                      partial.weekly.distinctBy { it.id }
                    } else {
                      state.weeklyReleaseItems
                    },
                  airingItems =
                    if (partial.airing.isNotEmpty()) {
                      partial.airing.distinctBy { it.id }
                    } else {
                      state.airingItems
                    },
                  completedItems =
                    if (partial.completed.isNotEmpty()) {
                      partial.completed.distinctBy { it.id }
                    } else {
                      state.completedItems
                    },
                )
              }
            },
          )
        when (result) {
          is NetworkResult.Success -> {
            val feeds = result.data
            val trending = feeds.trending.distinctBy { it.id }
            val latest = feeds.latest.distinctBy { it.id }
            val topRated = feeds.topRated.distinctBy { it.id }
            val weekly = feeds.weekly.distinctBy { it.id }
            val airing = feeds.airing.distinctBy { it.id }
            val completed = feeds.completed.distinctBy { it.id }
            // fix263: an all-empty Success is a failed load, not
            // a healthy one. It used to overwrite shown lists
            // with empty ones, clear every failure flag (so no
            // retry row could appear) and stamp the 5-min return
            // guard — a silent empty home. Keep whatever is on
            // screen, mark the sections failed and do not stamp
            // the guard, exactly like the Error branch below.
            if (trending.isEmpty() && latest.isEmpty() &&
              topRated.isEmpty() && weekly.isEmpty() &&
              airing.isEmpty() && completed.isEmpty()
            ) {
              DiagLogger.log(
                "HOME",
                "feed EMPTY-SUCCESS counts=0/0/0/0/0/0 online=" +
                  isDeviceOnline(),
              )
              val hasAnyContent =
                previous.trendingItems.isNotEmpty() ||
                  previous.latestItems.isNotEmpty() ||
                  previous.topRatedItems.isNotEmpty() ||
                  previous.weeklyReleaseItems.isNotEmpty() ||
                  previous.airingItems.isNotEmpty() ||
                  previous.completedItems.isNotEmpty()
              _uiState.update {
                it.copy(
                  isInitialLoading = false,
                  failedSections =
                    setOf(
                      "trending", "latest", "top_rated",
                      "weekly_release", "airing", "completed",
                    ),
                  feedErrorMessage =
                    if (!hasAnyContent) {
                      NetworkFailure.InfoServerUnreachable()
                        .persianMessage
                    } else {
                      null
                    },
                )
              }
              return@launch
            }
            _uiState.update { state ->
              val newHeroItems = trending.take(6)
              // 1.0.5: feed items carry episode counts too — merge them
              // into the "next up" source of truth, then rebuild the row
              // (the continue list itself did not change here).
              val feedCounts =
                (trending + latest + topRated + weekly + airing + completed)
                  .filter { it.episodesCount != null }
                  .associate { it.id to it.episodesCount }
              episodesCountByAnimeId = episodesCountByAnimeId + feedCounts
              state.copy(
                isInitialLoading = false,
                heroItems = newHeroItems,
                // Do not reset the hero pager on a silent refresh: keep the
                // active index unless it is now out of range of the new list.
                activeHeroIndex =
                  if (newHeroItems.isEmpty()) 0
                  else state.activeHeroIndex.coerceIn(0, newHeroItems.lastIndex),
                trendingItems = trending,
                latestItems = latest,
                topRatedItems = topRated,
                weeklyReleaseItems = weekly,
                airingItems = airing,
                completedItems = completed,
                failedSections = emptySet(),
                feedErrorMessage = null,
                nextUpItems = buildNextUpItems(state.continueWatching, episodesCountByAnimeId),
              )
            }
            // 1.0.3: mark the load time (see refreshOnReturn). Only a
            // successful load counts: a failed load must still be
            // retried when the user comes back to home.
            lastFeedsLoadedAtMs = System.currentTimeMillis()
          }
          is NetworkResult.Error -> {
            // fix227: home feed failures were invisible in the
            // diag log (vc119 log had only VPN/WORKER lines), so
            // the cause could not be read from it. Log the failure
            // kind + the VPN-check state that phrases the message.
            DiagLogger.log(
              "HOME",
              "feed FAIL failure=" +
                result.failure::class.simpleName +
                " online=" + isDeviceOnline() +
                " country=" + VpnDetector.countryCodeFlow.value +
                " vpnCheckFailed=" +
                VpnDetector.checkFailedFlow.value,
            )
            val hasAnyContent =
              previous.trendingItems.isNotEmpty() ||
                previous.latestItems.isNotEmpty() ||
                previous.topRatedItems.isNotEmpty() ||
                previous.weeklyReleaseItems.isNotEmpty() ||
                previous.airingItems.isNotEmpty() ||
                previous.completedItems.isNotEmpty()
            _uiState.update {
              it.copy(
                isInitialLoading = false,
                // The single source call failed, so every section is
                // failed; the screen only shows a retry row for a
                // section whose list is empty, so loaded sections stay
                // visible.
                failedSections =
                  setOf("trending", "latest", "top_rated", "weekly_release", "airing", "completed"),
                feedErrorMessage =
                  if (!hasAnyContent) {
                    // The device is probably offline — but say so only
                    // when it really is. When the device is online, the
                    // info server is the problem, not the user's
                    // connection.
                    if (isDeviceOnline()) {
                      NetworkFailure.InfoServerUnreachable().persianMessage
                    } else {
                      result.failure.persianMessage
                    }
                  } else {
                    null
                  },
              )
            }
          }
        }
      }
  }

  /**
   * 1.0.2 — freshness on returning home. Called from HomeScreen on every
   * ON_RESUME: the data layer re-fetches every home feed (including the
   * weekly schedule) whenever [loadHomeFeeds] is called, so a refetch only
   * happens if this is called — the ViewModel surviving a navigation does
   * not refresh by itself. The guard only skips the very first resume,
   * which fires while the `init` load is still running; every later return
   * to home refetches with `forceRefresh = true` unless the feeds were
   * loaded less than 5 min ago (1.0.3: a return used to re-fetch all
   * six feeds every time, even seconds after the last load; fix258
   * widened 60 s to the same 5 min the adult rows, the comic tab and
   * the repo home cache already use — at 61 s the forced refetch
   * bypassed that cache and re-downloaded every feed for a list
   * that could not have changed meaningfully. Pull-to-refresh and
   * section retry still force a fresh load at any age).
   */
  /**
   * fix212: pull-to-refresh refreshes the adult rows too (they
   * used to ignore it entirely), forced like the manual adult
   * refresh button, but silent so the rows do not collapse
   * into the checking spinner.
   */
  fun pullToRefresh() {
    // fix228: manual refresh also syncs with the shared gate
    // (rows appear after an unlock elsewhere; expired rows go).
    syncAdultsGate()
    loadHomeFeeds(forceRefresh = true)
    if (_uiState.value.adultsStatus == AdultsStatus.UNLOCKED &&
      adultsJob?.isActive != true && adultsComicsJob?.isActive != true
    ) {
      loadAdultsFeeds(forceRefresh = true, silent = true)
    }
  }

  fun refreshOnReturn() {
    // fix228: returning from search/library/assistant where the
    // gate was opened (or expired) syncs the rows at once.
    syncAdultsGate()
    // 1.0.49 (Fix 1): a poster borrowed on the details page must
    // reach the already-loaded home lists — re-map their covers from
    // the registry (no network, no refetch). Runs even inside the
    // 60 s window below: the lists are fresh, only the thumbs lag.
    // The same re-map now carries the full title/profile an
    // animation details load enriched, animation row included.
    refreshAdultCardMetadata()
    // 1.0.52: a video proven dead on its details page must vanish
    // from the already-loaded home lists on return — re-filter the
    // four sex-video rows against the dead set (local only, same
    // place as the thumb re-map above, before the 60 s early return
    // below). No network, no refetch, no scroll reset: the rows just
    // lose their dead items. A full refresh on every return was
    // deliberately NOT done — it would re-download the Hanime catalog
    // (~4.5 MB) + all 8 sex-video feeds on every back-navigation.
    refreshDeadVideos()
    // fix212: unlocked adult rows refresh on return too, once
    // they are older than the page-cache TTL. Silent: the rows
    // stay on screen while the fresh ones load behind them.
    if (_uiState.value.adultsStatus == AdultsStatus.UNLOCKED &&
      adultsJob?.isActive != true && adultsComicsJob?.isActive != true &&
      System.currentTimeMillis() - lastAdultsLoadedAtMs >=
        ADULTS_STALE_REFRESH_MS
    ) {
      loadAdultsFeeds(forceRefresh = false, silent = true)
    }
    if (_uiState.value.isInitialLoading) return
    // 1.0.3/fix258: no refetch within 5 min of the last load — the
    // lists on screen are fresh enough, and every return used to
    // fire a network request. Pull-to-refresh and section retry
    // still force a fresh load.
    // fix263: the guard only protects lists actually on
    // screen. An empty home always retries on return, even
    // inside the window.
    val stateNow = _uiState.value
    val hasAnimeContent =
      stateNow.trendingItems.isNotEmpty() ||
        stateNow.latestItems.isNotEmpty() ||
        stateNow.topRatedItems.isNotEmpty() ||
        stateNow.weeklyReleaseItems.isNotEmpty() ||
        stateNow.airingItems.isNotEmpty() ||
        stateNow.completedItems.isNotEmpty()
    if (hasAnimeContent &&
      System.currentTimeMillis() - lastFeedsLoadedAtMs <
      FEEDS_STALE_REFRESH_MS
    ) {
      return
    }
    loadHomeFeeds(forceRefresh = true)
  }

  /**
   * 1.0.49 (Fix 1): re-map the visible sex-video items' covers from
   * the registry, where the details-page borrow persisted them.
   * Extended to the animation row and to titles: an animation
   * details load enriches the registry entry with the full
   * title/profile, and the already-loaded card must show it on
   * return. Local only — no network, no feed refetch, no restart,
   * no scroll reset.
   */
  private fun refreshAdultCardMetadata() {
    val state = _uiState.value
    // fix230: the hentai home rows patch too — a healed
    // poster / enriched registry card must show on return
    // there exactly like the film and animation rows.
    val ids =
      (state.adultsTrending + state.adultsNewest +
          state.sexVideoTrending + state.sexVideoNewest +
          state.sexVideoTopRated + state.sexVideoFullVideo +
          state.sexVideoBrazzers + state.adultsAnimation +
          state.adultsAnimationNewest)
        .map { it.id }
        .distinct()
    if (ids.isEmpty()) return
    viewModelScope.launch {
      val cards =
        runCatching { animeRepository.getAdultRegistryCards(ids) }.getOrNull()
          ?: return@launch
      if (cards.isEmpty()) return@launch
      _uiState.update { s ->
        s.copy(
          adultsTrending = s.adultsTrending.patchRegistryCards(cards),
          adultsNewest = s.adultsNewest.patchRegistryCards(cards),
          sexVideoTrending = s.sexVideoTrending.patchRegistryCards(cards),
          sexVideoNewest = s.sexVideoNewest.patchRegistryCards(cards),
          sexVideoTopRated = s.sexVideoTopRated.patchRegistryCards(cards),
          sexVideoFullVideo = s.sexVideoFullVideo.patchRegistryCards(cards),
          sexVideoBrazzers = s.sexVideoBrazzers.patchRegistryCards(cards),
          adultsAnimation = s.adultsAnimation.patchRegistryCards(cards),
          adultsAnimationNewest =
            s.adultsAnimationNewest.patchRegistryCards(cards),
        )
      }
    }
  }

  /**
   * 1.0.52: re-filter the visible sex-video rows against the 1.0.51
   * dead set, so a video proven dead while the user was on its
   * details page is gone the moment they come back — no waiting for
   * the next network refresh (the 60 s window below). Local only:
   * the dead ids are read from the in-memory set (disk file read
   * once, on first use), the lists are filtered in place, and
   * nothing is refetched — scroll position is untouched. The dead
   * rule itself is unchanged (1.0.51); this only re-applies it to
   * lists that were loaded before the video died.
   */
  private fun refreshDeadVideos() {
    val state = _uiState.value
    val ids =
      (state.sexVideoTrending + state.sexVideoNewest +
        state.sexVideoTopRated + state.sexVideoFullVideo +
        state.sexVideoBrazzers)
        .map { it.id }
        .distinct()
    if (ids.isEmpty()) return
    viewModelScope.launch {
      val dead = runCatching { animeRepository.getDeadSexVideoIds(ids) }.getOrNull()
        ?: return@launch
      if (dead.isEmpty()) return@launch
      _uiState.update { s ->
        s.copy(
          sexVideoTrending = s.sexVideoTrending.filter { it.id !in dead },
          sexVideoNewest = s.sexVideoNewest.filter { it.id !in dead },
          sexVideoTopRated = s.sexVideoTopRated.filter { it.id !in dead },
          sexVideoFullVideo = s.sexVideoFullVideo.filter { it.id !in dead },
          sexVideoBrazzers = s.sexVideoBrazzers.filter { it.id !in dead },
        )
      }
    }
  }

  // 1.0.4: no playability probing on home any more. The home lists show
  // metadata exactly as the sources return it; whether an anime plays is
  // decided only when the user opens it (resolve at tap time). Probing
  // every visible card fired a full source resolve per card and hid
  // anime whose probe failed for network reasons, which no reference
  // app does. (1.0.6: the dead `playability` map was removed from
  // HomeUiState; 1.0.10: the `isPlayableInSources` repo method is gone.)

  /**
   * 1.0.17: adults section — the refresh state machine. Order is exact:
   * CHECKING -> probe reachability (silent UNREACHABLE on failure, no
   * toast/dialog/crash) -> password dialog (1.0.21: one fixed password
   * for everyone, ENTER-only) -> [loadAdultsFeeds] on success.
   */
  fun onAdultsRefreshClicked() {
    if (_uiState.value.adultsStatus == AdultsStatus.CHECKING) return
    // fix228: gate already open elsewhere -> load straight away,
    // no probe and no second password. Gate expired under shown
    // rows -> clear them first, then the normal probe + dialog.
    val gateOpen = adultPasswordStore?.isUnlockedThisSession == true
    if (gateOpen &&
      _uiState.value.adultsStatus != AdultsStatus.UNLOCKED
    ) {
      loadAdultsFeeds(forceRefresh = true)
      return
    }
    if (!gateOpen) syncAdultsGate()
    // 1.0.22: already unlocked in this session — re-fetch straight
    // away, no second password prompt. The probe + dialog run only
    // for the first unlock of the session.
    if (_uiState.value.adultsStatus == AdultsStatus.UNLOCKED) {
      // 1.0.88: a manual refresh bypasses the animation page
      // cache instead of repainting the same row.
      loadAdultsFeeds(forceRefresh = true)
      return
    }
    _uiState.update {
      it.copy(
        adultsStatus = AdultsStatus.CHECKING,
        showAdultsPasswordDialog = false,
        adultsPasswordError = null,
      )
    }
    viewModelScope.launch {
      // 1.0.43: re-check the IP country before the probe when the
      // cached answer is stale (10 min TTL) — a VPN turned on since
      // the last check bypasses the worker, so the probe goes
      // direct through the VPN instead of double-hopping through the
      // worker and failing. No-op when the cache is fresh.
      VpnDetector.refreshIfStale()
      val reachable =
        runCatching { animeRepository.probeAdultReachability() }.getOrDefault(false)
      if (!reachable) {
        _uiState.update { it.copy(adultsStatus = AdultsStatus.UNREACHABLE) }
        return@launch
      }
      _uiState.update {
        it.copy(
          adultsStatus = AdultsStatus.IDLE,
          showAdultsPasswordDialog = true,
          adultsPasswordError = null,
        )
      }
    }
  }

  /**
   * 1.0.21: the adults password is one fixed password for everyone
   * ([AdultPasswordStore.verify]). A correct password closes the
   * dialog and loads the lists; a wrong one keeps the dialog open
   * with the error shown. Ignored when no dialog is showing.
   *
   * 1.0.53: a subscription key is accepted too
   * ([AdultPasswordStore.verifyPasswordOrSubscription]) — fixed
   * first, then the Worker. A valid subscription unlocks exactly
   * like the fixed password; an invalid/expired key shows the
   * Worker's exact error text; no answer from the Worker shows the
   * unreachable error and never unlocks.
   */
  fun onAdultsPasswordEntered(password: String) {
    if (!_uiState.value.showAdultsPasswordDialog) return
    viewModelScope.launch {
      when (adultPasswordStore?.verifyPasswordOrSubscription(password)) {
        PasswordCheckOutcome.OK -> {
          _uiState.update {
            it.copy(showAdultsPasswordDialog = false, adultsPasswordError = null)
          }
          loadAdultsFeeds()
        }
        PasswordCheckOutcome.WRONG, null -> {
          _uiState.update { it.copy(adultsPasswordError = AdultsPasswordError.WRONG) }
        }
        PasswordCheckOutcome.SUBSCRIPTION_INVALID -> {
          _uiState.update {
            it.copy(adultsPasswordError = AdultsPasswordError.SUBSCRIPTION_INVALID)
          }
        }
        PasswordCheckOutcome.UNREACHABLE -> {
          _uiState.update { it.copy(adultsPasswordError = AdultsPasswordError.UNREACHABLE) }
        }
        PasswordCheckOutcome.TOO_MANY_ATTEMPTS -> {
          _uiState.update {
            it.copy(adultsPasswordError = AdultsPasswordError.TOO_MANY_ATTEMPTS)
          }
        }
      }
    }
  }

  fun onAdultsPasswordDialogDismissed() {
    _uiState.update { it.copy(showAdultsPasswordDialog = false, adultsPasswordError = null) }
  }

  /**
   * Background title strengthening patch: shown adult cards
   * whose weak title improved are patched in place by id —
   * same rows, same order, no scroll move. Runs on the
   * main scope; batches arrive from a background scope.
   */
  private fun onAdultTitlesUpdated(updated: List<Anime>) {
    if (updated.isEmpty()) return
    val cards = updated.associateBy { it.id }
    viewModelScope.launch {
      _uiState.update { s ->
        s.copy(
          adultsTrending = s.adultsTrending.patchRegistryCards(cards),
          adultsNewest = s.adultsNewest.patchRegistryCards(cards),
          sexVideoTrending = s.sexVideoTrending.patchRegistryCards(cards),
          sexVideoNewest = s.sexVideoNewest.patchRegistryCards(cards),
          sexVideoTopRated = s.sexVideoTopRated.patchRegistryCards(cards),
          sexVideoFullVideo = s.sexVideoFullVideo.patchRegistryCards(cards),
          sexVideoBrazzers = s.sexVideoBrazzers.patchRegistryCards(cards),
          adultsAnimation = s.adultsAnimation.patchRegistryCards(cards),
          adultsAnimationNewest =
            s.adultsAnimationNewest.patchRegistryCards(cards),
        )
      }
    }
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

  private fun loadAdultsFeeds(
    forceRefresh: Boolean = false,
    silent: Boolean = false,
  ) {
    // 1.0.22: show the section spinner while the catalog loads — after
    // a correct password the dialog is already closed, and without this
    // a slow catalog fetch looked like nothing was happening. CHECKING
    // also guards onAdultsRefreshClicked, so a second tap mid-load is
    // ignored instead of starting a duplicate fetch.
    // fix212: a silent refresh keeps UNLOCKED (rows stay
    // visible); only the first unlock / manual refresh shows
    // the checking spinner.
    if (!silent) {
      _uiState.update { it.copy(adultsStatus = AdultsStatus.CHECKING) }
    }
    // fix212: never two adult loads at once (silent return
    // refresh vs manual tap) — the newer one wins.
    adultsJob?.cancel()
    adultsComicsJob?.cancel()
    val generation = ++adultsLoadGeneration
    // fix257: shared outcome of this load. Both launches run on
    // the main scope, so these vars are only touched sequentially.
    // comicsOutcome null = comics still loading; videoFailed null
    // = video feed still loading.
    var comicsOutcome: Pair<List<ComicSummary>, Boolean>? = null
    var videoFailed: Boolean? = null
    fun isCurrentLoad(): Boolean =
      generation == adultsLoadGeneration &&
        adultPasswordStore?.isUnlockedThisSession != false

    // fix257: the comics row loads in its OWN launch and lands in
    // state the moment it arrives — before, it was async-started
    // but only awaited after getAdultFeeds returned, so a fast
    // comics row waited for the slowest video side. Status is
    // never changed here except reconciling a video feed that
    // already failed (the exact old final branches), so lock /
    // expiry / error behaviour is unchanged: CHECKING keeps the
    // row hidden until the partial/final unlock, a silent
    // UNLOCKED refresh shows it at once, and a superseded or
    // re-locked load drops its result via isCurrentLoad.
    adultsComicsJob = viewModelScope.launch {
      val comicsResult =
        comicRepository?.getHomeRow(forceRefresh = forceRefresh)
      if (!isCurrentLoad()) return@launch
      val comics =
        (comicsResult as? NetworkResult.Success)?.data.orEmpty()
          .distinctBy { comic -> comic.id }
      val comicsFailed = comicsResult is NetworkResult.Error
      comicsOutcome = comics to comicsFailed
      when (videoFailed) {
        true -> {
          // Video side already failed: settle exactly as the old
          // combined final branch did.
          if (silent && _uiState.value.adultsStatus ==
            AdultsStatus.UNLOCKED
          ) {
            // Silent refresh failure keeps the shown rows; only a
            // fresh comics row still lands.
            if (comics.isNotEmpty()) {
              lastAdultsLoadedAtMs = System.currentTimeMillis()
              _uiState.update {
                it.copy(
                  adultsComics = comics,
                  adultsComicsFailed = false,
                )
              }
            }
          } else if (comics.isNotEmpty()) {
            // The video side is unreachable but comics loaded —
            // unlock with the comics row and honest failure flags.
            _uiState.update {
              it.copy(
                adultsHanimeFailed = true,
                adultsSexVideoFailed = true,
                adultsAnimation = emptyList(),
                adultsAnimationNewest = emptyList(),
                adultsAnimationFailed = true,
                adultsComics = comics,
                adultsComicsFailed = false,
                adultsStatus = AdultsStatus.UNLOCKED,
              )
            }
          } else {
            _uiState.update {
              it.copy(
                adultsComicsFailed = comicsFailed,
                adultsStatus = AdultsStatus.UNREACHABLE,
              )
            }
          }
        }
        false -> {
          // Video side already unlocked; the comics row lands now.
          _uiState.update {
            it.copy(
              adultsComics = comics,
              adultsComicsFailed = comicsFailed,
            )
          }
        }
        null -> {
          // Video side still loading. A silent refresh keeps the
          // shown row on an empty/failed comics answer until the
          // video outcome decides (old semantics); anything else
          // lands in state immediately.
          if (!(silent && comics.isEmpty())) {
            _uiState.update {
              it.copy(
                adultsComics = comics,
                adultsComicsFailed = comicsFailed,
              )
            }
          }
        }
      }
    }

    adultsJob = viewModelScope.launch {
      // 1.0.43: same re-check as the probe path (cheap no-op when the
      // cache is fresh) — covers the password-entry path, where the
      // probe ran just before but the bypass must still be current.
      VpnDetector.refreshIfStale()
      // 1.0.88: rows appear as each side lands instead of all
      // waiting for the slowest (the animation fan-out). A
      // pending side is empty + not failed, so its current row
      // is kept until the final result replaces everything.
      val result =
        animeRepository.getAdultFeeds(
          forceRefresh = forceRefresh,
          onPartial = { partial ->
            if (isCurrentLoad()) _uiState.update { s ->
              val sexReady =
                partial.sexVideoTrending.isNotEmpty() ||
                  partial.sexVideoNewest.isNotEmpty() ||
                  partial.sexVideoTopRated.isNotEmpty() ||
                  partial.sexVideoFullVideo.isNotEmpty() ||
                  partial.sexVideoBrazzers.isNotEmpty() ||
                  partial.sexVideoFailed
              s.copy(
                adultsTrending =
                  if (partial.trending.isNotEmpty() ||
                    partial.hanimeFailed
                  ) {
                    partial.trending.distinctBy { anime -> anime.id }
                  } else {
                    s.adultsTrending
                  },
                adultsNewest =
                  if (partial.newest.isNotEmpty() ||
                    partial.hanimeFailed
                  ) {
                    partial.newest.distinctBy { anime -> anime.id }
                  } else {
                    s.adultsNewest
                  },
                sexVideoTrending =
                  if (sexReady) {
                    partial.sexVideoTrending
                      .distinctBy { anime -> anime.id }
                  } else {
                    s.sexVideoTrending
                  },
                sexVideoNewest =
                  if (sexReady) {
                    partial.sexVideoNewest
                      .distinctBy { anime -> anime.id }
                  } else {
                    s.sexVideoNewest
                  },
                sexVideoTopRated =
                  if (sexReady) {
                    partial.sexVideoTopRated
                      .distinctBy { anime -> anime.id }
                  } else {
                    s.sexVideoTopRated
                  },
                sexVideoFullVideo =
                  if (sexReady) {
                    partial.sexVideoFullVideo
                      .distinctBy { anime -> anime.id }
                  } else {
                    s.sexVideoFullVideo
                  },
                sexVideoBrazzers =
                  if (sexReady) {
                    partial.sexVideoBrazzers
                      .distinctBy { anime -> anime.id }
                  } else {
                    s.sexVideoBrazzers
                  },
                adultsHanimeFailed =
                  if (partial.trending.isNotEmpty() ||
                    partial.hanimeFailed
                  ) {
                    partial.hanimeFailed
                  } else {
                    s.adultsHanimeFailed
                  },
                adultsSexVideoFailed =
                  if (sexReady) {
                    partial.sexVideoFailed
                  } else {
                    s.adultsSexVideoFailed
                  },
                adultsAnimation =
                  if (partial.animation.isNotEmpty() ||
                    partial.animationFailed
                  ) {
                    partial.animation.distinctBy { anime -> anime.id }
                  } else {
                    s.adultsAnimation
                  },
                adultsAnimationFailed =
                  if (partial.animation.isNotEmpty() ||
                    partial.animationFailed
                  ) {
                    partial.animationFailed
                  } else {
                    s.adultsAnimationFailed
                  },
                adultsAnimationNewest =
                  if (partial.animation.isNotEmpty() ||
                    partial.animationNewest.isNotEmpty() ||
                    partial.animationFailed
                  ) {
                    partial.animationNewest
                      .distinctBy { anime -> anime.id }
                  } else {
                    s.adultsAnimationNewest
                  },
                adultsStatus = AdultsStatus.UNLOCKED,
              )
            }
          },
          onTitlesUpdated = { updated ->
            if (isCurrentLoad()) onAdultTitlesUpdated(updated)
          },
        )
      if (!isCurrentLoad()) return@launch
      when (result) {
        is NetworkResult.Success -> {
          videoFailed = false
          lastAdultsLoadedAtMs = System.currentTimeMillis()
          val outcome = comicsOutcome
          _uiState.update {
            it.copy(
              adultsTrending = result.data.trending.distinctBy { anime -> anime.id },
              adultsNewest = result.data.newest.distinctBy { anime -> anime.id },
              sexVideoTrending = keepStrongerTitles(
                result.data.sexVideoTrending.distinctBy { anime -> anime.id },
                it.sexVideoTrending,
              ),
              sexVideoNewest = keepStrongerTitles(
                result.data.sexVideoNewest.distinctBy { anime -> anime.id },
                it.sexVideoNewest,
              ),
              sexVideoTopRated = keepStrongerTitles(
                result.data.sexVideoTopRated.distinctBy { anime -> anime.id },
                it.sexVideoTopRated,
              ),
              sexVideoFullVideo = keepStrongerTitles(
                result.data.sexVideoFullVideo.distinctBy { anime -> anime.id },
                it.sexVideoFullVideo,
              ),
              sexVideoBrazzers = keepStrongerTitles(
                result.data.sexVideoBrazzers.distinctBy { anime -> anime.id },
                it.sexVideoBrazzers,
              ),
              adultsHanimeFailed = result.data.hanimeFailed,
              adultsSexVideoFailed = result.data.sexVideoFailed,
              adultsAnimation = keepStrongerTitles(
                result.data.animation.distinctBy { anime -> anime.id },
                it.adultsAnimation,
              ),
              adultsAnimationFailed = result.data.animationFailed,
              adultsAnimationNewest = keepStrongerTitles(
                result.data.animationNewest
                  .distinctBy { anime -> anime.id },
                it.adultsAnimationNewest,
              ),
              // fix257: comics still loading -> keep the current
              // row; the comics launch replaces it on arrival.
              adultsComics = outcome?.first ?: it.adultsComics,
              adultsComicsFailed = outcome?.second ?: it.adultsComicsFailed,
              adultsStatus = AdultsStatus.UNLOCKED,
            )
          }
        }
        is NetworkResult.Error -> {
          videoFailed = true
          val outcome = comicsOutcome
          if (outcome == null) {
            // fix257: comics still loading — do not wait for it
            // here and do not flash UNREACHABLE either: CHECKING
            // (or the silent UNLOCKED rows) stays until the
            // comics launch reconciles above, exactly where the
            // old combined branch landed.
          } else if (silent && _uiState.value.adultsStatus ==
            AdultsStatus.UNLOCKED
          ) {
            // fix212: a silent refresh failure keeps the shown
            // rows; only a fresh comics row still lands.
            if (outcome.first.isNotEmpty()) {
              lastAdultsLoadedAtMs = System.currentTimeMillis()
              _uiState.update {
                it.copy(
                  adultsComics = outcome.first,
                  adultsComicsFailed = false,
                )
              }
            }
          } else if (outcome.first.isNotEmpty()) {
            // The video side is unreachable but comics loaded —
            // unlock with the comics row and honest failure flags.
            _uiState.update {
              it.copy(
                adultsHanimeFailed = true,
                adultsSexVideoFailed = true,
                adultsAnimation = emptyList(),
                adultsAnimationNewest = emptyList(),
                adultsAnimationFailed = true,
                adultsComics = outcome.first,
                adultsComicsFailed = false,
                adultsStatus = AdultsStatus.UNLOCKED,
              )
            }
          } else {
            // Silent: the section just reports unreachable, no toast.
            _uiState.update {
              it.copy(
                adultsComicsFailed = outcome.second,
                adultsStatus = AdultsStatus.UNREACHABLE,
              )
            }
          }
        }
      }
    }
  }

  fun onHeroPageChanged(index: Int) {
    _uiState.update { it.copy(activeHeroIndex = index.coerceAtLeast(0)) }
  }

  fun selectGenre(genre: AnimeGenreOption, forceRefresh: Boolean = false) {
    if (genre == _uiState.value.selectedGenre && !forceRefresh) return
    _uiState.update { it.copy(selectedGenre = genre, genreErrorMessage = null) }

    genreJob?.cancel()
    // 1.0.10: the genre row is filtered through the source browse call —
    // [AnimeGenreOption.genreName] is the Persian genre name the source
    // catalogue uses, so it goes straight into `genre=`. There is no
    // separate genre feed any more.
    val genreName = genre.genreName
    if (genreName == null) {
      _uiState.update { it.copy(isGenreLoading = false, genreFilteredItems = emptyList()) }
      return
    }

    genreJob =
      viewModelScope.launch {
        _uiState.update { it.copy(isGenreLoading = true) }
        when (
          val result = animeRepository.browseAnime(genre = genreName, page = 1, forceRefresh = forceRefresh)
        ) {
          is NetworkResult.Success -> {
            _uiState.update {
              it.copy(
                isGenreLoading = false,
                genreFilteredItems = result.data.items.distinctBy { item -> item.id },
                genreErrorMessage = null,
              )
            }
          }
          is NetworkResult.Error -> {
            DiagLogger.log(
              "HOME",
              "genre FAIL failure=" +
                result.failure::class.simpleName +
                " genre=" + genreName +
                " country=" + VpnDetector.countryCodeFlow.value +
                " vpnCheckFailed=" +
                VpnDetector.checkFailedFlow.value,
            )
            // Keep the previously loaded genre items: only the error is set.
            _uiState.update {
              it.copy(
                isGenreLoading = false,
                genreErrorMessage = result.failure.persianMessage,
              )
            }
          }
        }
      }
  }

  fun toggleWatchlist(anime: Anime) {
    viewModelScope.launch { libraryRepository.toggleWatchlist(anime) }
  }

  /**
   * 1.0.49 (Fix 1): patch null covers with borrowed thumbs from the
   * registry map. Items that already have a cover, and ids the map
   * does not hold, are returned unchanged. The episode thumbnail
   * is patched the same way — only when it is blank.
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

  class Factory(
    private val animeRepository: AnimeRepository,
    private val libraryRepository: LibraryRepository,
    private val isDeviceOnline: () -> Boolean = { true },
    private val adultPasswordStore: AdultPasswordStore? = null,
    private val comicRepository: ComicRepository? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(HomeViewModel::class.java)) {
        return HomeViewModel(
          animeRepository,
          libraryRepository,
          isDeviceOnline,
          adultPasswordStore,
          comicRepository,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
