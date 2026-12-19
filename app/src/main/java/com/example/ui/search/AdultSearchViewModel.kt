package com.example.ui.search

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewModelScope
import com.example.data.remote.adult.AdultChannelOption
import com.example.data.remote.adult.AdultChannelVocabularyCache
import com.example.data.remote.adult.AdultChannels
import com.example.data.remote.adult.AdultGenreCount
import com.example.data.remote.adult.AdultPasswordStore
import com.example.data.remote.adult.AnimationVocabulary
import com.example.data.remote.adult.AnimationVocabularyGroup
import com.example.data.remote.adult.AnimationVocabularyOption
import com.example.data.remote.adult.PasswordCheckOutcome
import com.example.data.remote.adult.SexVideoSource
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.TitleNormalizer
import com.example.domain.model.Anime
import com.example.domain.repository.AnimeRepository
import com.example.ui.home.AdultsPasswordError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * fix209: most channels "select all results" may pick at
 * once. Past this the button disables (narrow the search
 * first) instead of building hundreds of chips.
 */
internal const val MAX_SELECT_ALL_CHANNELS = 200

/**
 * 1.0.23: adults search — name search + genre filter over the live
 * Hanime catalog, behind the same fixed-password gate as the home
 * Adults section. The unlock lasts the session only: [isUnlocked]
 * starts from [AdultPasswordStore.isUnlockedThisSession], so
 * unlocking in the home section (or here) unlocks both for the
 * session, and closing the app locks both again.
 *
 * The catalog comes from [AnimeRepository.searchAdultCatalog] (same
 * 30-min cache as the home feeds), so typing costs no network.
 * Name query + selected genres combine (AND). Results come back as
 * the full matched list and are shown 20 at a time — [loadMore]
 * appends the next page from the cached full list, so paging never
 * re-fetches the catalog. Nothing here ever touches main search, home,
 * library, continue-watching or history: the state and the results
 * live only in this ViewModel.
 *
 * 1.0.35: the [AdultSearchTab.SEX_VIDEO] tab searches the six
 * sex-video sources instead ([AnimeRepository.searchSexVideoCatalog]):
 * name query + genres + countries (AND). Genres are the fixed proven
 * vocabulary, countries the 18 proven nationality terms; the country
 * group never appears on the hentai tab (Hanime carries no country
 * data). Each tab keeps its own selections: switching tabs saves the
 * current tab's genres/countries and restores the other tab's, so
 * nothing from one vocabulary ever filters the other side.
 *
 * 1.0.36: the sex-video tab pages endlessly, like anime browse —
 * [loadMore] fetches the next server page (same query + filters)
 * when the cached list runs out, until no source has more pages.
 * The hentai tab still slices its cached catalog only.
 *
 * 1.0.59: the hentai tab is now two-phase — after the Hanime rows
 * are shown, the six fallback sources search in parallel and their
 * rows are appended ([AnimeRepository.searchHentaiFallbacks], in
 * [fallbackJob]). A name query with no genres only; a blank query
 * or a genre filter stays Hanime-only, and a fallback failure never
 * touches the Hanime rows.
 */
@OptIn(FlowPreview::class)
class AdultSearchViewModel(
  private val animeRepository: AnimeRepository,
  private val adultPasswordStore: AdultPasswordStore,
  // fix209 workA: process-death restore of query/tab/applied
  // filters. Default keeps non-navigation callers compiling;
  // the Factory passes the real handle from CreationExtras.
  private val savedStateHandle: SavedStateHandle =
    SavedStateHandle(),
) : ViewModel() {

  private val _uiState =
    MutableStateFlow(restoredUiState())
  val uiState: StateFlow<AdultSearchUiState> = _uiState.asStateFlow()

  private val _isUnlocked =
    MutableStateFlow(adultPasswordStore.isUnlockedThisSession)
  val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

  // fix209 workA: set when the subscription ran out mid-session
  // so the screen can reopen the dialog with the honest
  // subscription error instead of silently locking.
  private val _subscriptionExpired = MutableStateFlow(false)
  val subscriptionExpired: StateFlow<Boolean> =
    _subscriptionExpired.asStateFlow()
  private var expiryJob: Job? = null

  private val searchQueryFlow =
    MutableStateFlow(_uiState.value.query)
  private var searchJob: Job? = null
  // 1.0.23: search generation — typing (debounced) and filter
  // applies launch separate searches; a stale one finishing late
  // must never overwrite a newer result.
  private var searchGeneration = 0
  // 1.0.26: the full result list from the resolver; [AdultSearchUiState.results]
  // holds only the visible window (first page), and [loadMore] slices
  // the next page from this list — no re-fetch per page.
  private var allResults: List<Anime> = emptyList()
  // 1.0.36: sex-video endless paging — page 1 comes from runSearch;
  // later pages are fetched by loadMore when the cached list runs
  // out. [sexVideoHasMore] is the server's word (any source's raw
  // page non-empty); [sexVideoSeenIds] dedupes across pages (one
  // shared sticky card appears on XVideos page 1 and 2).
  private var sexVideoNextPage = 2
  private var sexVideoHasMore = false
  private var sexVideoLoadingMore = false
  private var sexVideoPageJob: Job? = null
  private val sexVideoSeenIds = HashSet<Int>()
  // 1.0.59: the fallback half of hentai search (six sources, in
  // parallel) runs in its own job AFTER the Hanime rows are shown,
  // and appends its rows. A new search / tab switch cancels it — its
  // rows belong to the old query. It never errors the UI: on failure
  // the Hanime rows simply stay the whole result.
  private var fallbackJob: Job? = null
  // 1.0.83: animation search paging (hentai tab + animation/style
  // genre). Same endless server paging shape as sex-video.
  private var animationNextPage = 2
  private var animationHasMore = false
  private var animationLoadingMore = false
  private var animationPageJob: Job? = null
  private val animationSeenIds = HashSet<Int>()
  private var vocabularyJob: Job? = null
  private var vocabularyGeneration = 0
  // fix203: live channel/model suggestion job + generation,
  // same guard shape as the animation vocabulary.
  private var channelJob: Job? = null
  private var channelGeneration = 0
  // fix209: channel-vocabulary loads in flight, per tab. The
  // load itself is slot-correct (each tab has its own
  // vocabulary field), so it is never cancelled on a tab
  // switch; what raced was the single shared loading flag —
  // opening the filter on the new tab saw the old tab's load
  // and never started its own, leaving an empty sheet.
  private val channelVocabularyInFlight =
    mutableSetOf<AdultSearchTab>()
  // fix209: when each tab's channel vocabulary was loaded.
  // It used to load once per process (needsLoad was only
  // "is empty"), so renamed/removed channels kept stale
  // names in the sheet even after the data-layer cache
  // expired; now it reloads on the same 6 h TTL.
  private val channelVocabularyLoadedAt =
    HashMap<AdultSearchTab, Long>()

  // Loaded results are kept per adult tab, together with the visible
  // window and paging state. Switching tabs used to clear the list and
  // refetch page 1, so returning to a tab lost every loaded page even
  // though its filters were restored. A snapshot is reused only when
  // the shared query and that tab's restored filters still match.
  private data class AdultTabCriteria(
    val query: String,
    val genres: Set<String>,
    val countries: Set<String>,
    val sources: Set<SexVideoSource>,
    val channelKeys: Set<String> = emptySet(),
  )

  private data class AdultTabSnapshot(
    val criteria: AdultTabCriteria,
    val visibleResults: List<Anime>,
    val allResults: List<Anime>,
    val hasMoreResults: Boolean,
    val genreCounts: List<AdultGenreCount>,
    val sexVideoNextPage: Int,
    val sexVideoHasMore: Boolean,
    val sexVideoSeenIds: Set<Int>,
    val animationNextPage: Int,
    val animationHasMore: Boolean,
    val animationSeenIds: Set<Int>,
    // fix212: when these results were loaded. A snapshot used
    // to be restored forever with no age check, so returning
    // to a tab hours later showed the same list.
    val savedAtMs: Long = 0L,
  )

  private val tabSnapshots = mutableMapOf<AdultSearchTab, AdultTabSnapshot>()
  // fix212: load time of the current tab's results (carried
  // into its snapshot on switch-away, restored on return).
  private var currentTabLoadedAtMs: Long = 0L

  private fun criteriaFor(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    sources: Set<SexVideoSource>,
    channels: Set<AdultChannelOption> = emptySet(),
  ): AdultTabCriteria =
    AdultTabCriteria(
      query, genres, countries, sources,
      channels.map { it.key }.toSet(),
    )

  private fun saveCurrentTabSnapshot(state: AdultSearchUiState) {
    if (state.tab == AdultSearchTab.COMIC) return
    val settled =
      !state.isLoading &&
        !state.isUnreachable &&
        state.results.isNotEmpty() &&
        allResults.isNotEmpty() &&
        !sexVideoLoadingMore &&
        !animationLoadingMore &&
        fallbackJob?.isActive != true
    if (!settled) {
      tabSnapshots.remove(state.tab)
      return
    }
    tabSnapshots[state.tab] =
      AdultTabSnapshot(
        criteria =
          criteriaFor(
            query = state.query,
            genres = state.selectedGenres,
            countries = state.selectedCountries,
            sources = state.selectedSources,
            channels = state.selectedChannels,
          ),
        visibleResults = state.results,
        allResults = allResults,
        hasMoreResults = state.hasMoreResults,
        genreCounts = state.genreCounts,
        sexVideoNextPage = sexVideoNextPage,
        sexVideoHasMore = sexVideoHasMore,
        sexVideoSeenIds = sexVideoSeenIds.toSet(),
        animationNextPage = animationNextPage,
        animationHasMore = animationHasMore,
        animationSeenIds = animationSeenIds.toSet(),
        savedAtMs = currentTabLoadedAtMs,
      )
  }

  private fun resetAnimationPaging() {
    animationPageJob?.cancel()
    animationPageJob = null
    animationNextPage = 2
    animationHasMore = false
    animationLoadingMore = false
    animationSeenIds.clear()
  }

  private fun isAnimationSearch(state: AdultSearchUiState): Boolean =
    state.tab == AdultSearchTab.ANIMATION

  private fun selectedAnimationOptions(
    state: AdultSearchUiState,
  ): List<AnimationVocabularyOption> =
    state.selectedGenres.mapNotNull { state.selectedAnimationOptions[it] }

  /** 1.0.36: forget the sex-video paging state (new search / tab switch). */
  private fun resetSexVideoPaging() {
    sexVideoPageJob?.cancel()
    sexVideoPageJob = null
    sexVideoNextPage = 2
    sexVideoHasMore = false
    sexVideoLoadingMore = false
    sexVideoSeenIds.clear()
  }

  init {
    observeDebouncedSearch()
    // fix209 workA: persist query/tab/applied filters on every
    // change (small fields only — never results, never unlock).
    viewModelScope.launch {
      _uiState.collect { persistUiState(it) }
    }
    scheduleSubscriptionExpiry()
  }

  // ---- fix209 workA: SavedState (process death) ----
  // Restored: query, tab, applied + per-tab saved filters
  // (genres/countries/sources/channels/animation options).
  // Deliberately NOT restored: the unlock (session-only rule —
  // after a kill the password dialog shows, then unlock()
  // re-runs the restored search) and results/drafts/popup.

  private fun restoredUiState(): AdultSearchUiState {
    fun strings(key: String): Set<String> =
      savedStateHandle.get<ArrayList<String>>(key)
        ?.toSet() ?: emptySet()
    fun channels(key: String): Set<AdultChannelOption> =
      strings(key).mapNotNull { decodeChannel(it) }.toSet()
    fun sources(key: String): Set<SexVideoSource> =
      strings(key).mapNotNull { name ->
        SexVideoSource.entries.firstOrNull { it.name == name }
      }.toSet()
    fun options(
      key: String,
    ): Map<String, AnimationVocabularyOption> =
      strings(key).mapNotNull { decodeAnimationOption(it) }
        .associateBy { it.key }
    val tab = savedStateHandle.get<String>(KEY_TAB)
      ?.let { name ->
        AdultSearchTab.entries.firstOrNull { it.name == name }
      } ?: AdultSearchTab.HENTAI
    return AdultSearchUiState(
      query = savedStateHandle.get<String>(KEY_QUERY) ?: "",
      tab = tab,
      selectedGenres = strings(KEY_GENRES),
      selectedCountries = strings(KEY_COUNTRIES),
      selectedSources = sources(KEY_SOURCES),
      selectedChannels = channels(KEY_CHANNELS),
      selectedAnimationOptions = options(KEY_ANIM_OPTIONS),
      savedHentaiGenres = strings(KEY_SAVED_HENTAI_GENRES),
      savedSexVideoGenres = strings(KEY_SAVED_SEX_GENRES),
      savedSexVideoCountries = strings(KEY_SAVED_SEX_COUNTRIES),
      savedSexVideoSources = sources(KEY_SAVED_SEX_SOURCES),
      savedAnimationGenres = strings(KEY_SAVED_ANIM_GENRES),
      savedAnimationOptions = options(KEY_SAVED_ANIM_OPTIONS),
      savedHentaiChannels = channels(KEY_SAVED_HENTAI_CHANNELS),
      savedSexVideoChannels = channels(KEY_SAVED_SEX_CHANNELS),
      savedAnimationChannels =
        channels(KEY_SAVED_ANIM_CHANNELS),
    )
  }

  private fun persistUiState(state: AdultSearchUiState) {
    fun put(key: String, values: Collection<String>) {
      savedStateHandle[key] = ArrayList(values)
    }
    savedStateHandle[KEY_QUERY] = state.query
    savedStateHandle[KEY_TAB] = state.tab.name
    put(KEY_GENRES, state.selectedGenres)
    put(KEY_COUNTRIES, state.selectedCountries)
    put(KEY_SOURCES, state.selectedSources.map { it.name })
    put(KEY_CHANNELS, state.selectedChannels.map {
      encodeChannel(it)
    })
    put(KEY_ANIM_OPTIONS,
      state.selectedAnimationOptions.values.map {
        encodeAnimationOption(it)
      })
    put(KEY_SAVED_HENTAI_GENRES, state.savedHentaiGenres)
    put(KEY_SAVED_SEX_GENRES, state.savedSexVideoGenres)
    put(KEY_SAVED_SEX_COUNTRIES, state.savedSexVideoCountries)
    put(KEY_SAVED_SEX_SOURCES,
      state.savedSexVideoSources.map { it.name })
    put(KEY_SAVED_ANIM_GENRES, state.savedAnimationGenres)
    put(KEY_SAVED_ANIM_OPTIONS,
      state.savedAnimationOptions.values.map {
        encodeAnimationOption(it)
      })
    put(KEY_SAVED_HENTAI_CHANNELS,
      state.savedHentaiChannels.map { encodeChannel(it) })
    put(KEY_SAVED_SEX_CHANNELS,
      state.savedSexVideoChannels.map { encodeChannel(it) })
    put(KEY_SAVED_ANIM_CHANNELS,
      state.savedAnimationChannels.map { encodeChannel(it) })
  }

  private fun encodeChannel(
    option: AdultChannelOption,
  ): String =
    listOf(option.key, option.label, option.sourceLabel)
      .joinToString(FIELD_SEP)

  private fun decodeChannel(
    raw: String,
  ): AdultChannelOption? {
    val parts = raw.split(FIELD_SEP)
    if (parts.size < 3 || parts[0].isBlank()) return null
    return AdultChannelOption(
      key = parts[0],
      label = parts[1],
      sourceLabel = parts[2],
    )
  }

  private fun encodeAnimationOption(
    option: AnimationVocabularyOption,
  ): String =
    listOf(
      option.key,
      option.label,
      option.group.name,
      option.count.toString(),
      option.aliases.joinToString(ALIAS_SEP),
      option.popularRank?.toString() ?: "",
      option.rule34VideoSlug ?: "",
      option.rule34VideoIsCategory.toString(),
      option.rule34TubeSlug ?: "",
      option.rule34TubeIsCategory.toString(),
      option.epornerCategorySlug ?: "",
      option.porn3dxTagId?.toString() ?: "",
      option.porn3dxSlug ?: "",
      option.hentaigasmGenreSlug ?: "",
      option.watchHentaiGenreSlug ?: "",
      option.hentaiMamaGenreSlug ?: "",
    ).joinToString(FIELD_SEP)

  private fun decodeAnimationOption(
    raw: String,
  ): AnimationVocabularyOption? {
    val p = raw.split(FIELD_SEP)
    if (p.size < 16 || p[0].isBlank()) return null
    fun str(i: Int): String? = p[i].takeIf { it.isNotBlank() }
    return AnimationVocabularyOption(
      key = p[0],
      label = p[1],
      group = AnimationVocabularyGroup.entries
        .firstOrNull { it.name == p[2] }
        ?: AnimationVocabularyGroup.OTHER,
      count = p[3].toLongOrNull() ?: 0L,
      aliases = p[4].split(ALIAS_SEP)
        .filter { it.isNotBlank() },
      popularRank = p[5].toIntOrNull(),
      rule34VideoSlug = str(6),
      rule34VideoIsCategory = p[7].toBoolean(),
      rule34TubeSlug = str(8),
      rule34TubeIsCategory = p[9].toBoolean(),
      epornerCategorySlug = str(10),
      porn3dxTagId = p[11].toLongOrNull(),
      porn3dxSlug = str(12),
      hentaigasmGenreSlug = str(13),
      watchHentaiGenreSlug = str(14),
      hentaiMamaGenreSlug = str(15),
    )
  }

  // ---- fix209 workA: subscription expiry mid-search ----

  private fun scheduleSubscriptionExpiry() {
    expiryJob?.cancel()
    // fix257: wait on the monotonic remaining time, not the
    // wall clock — a clock change must neither extend the
    // subscription nor wake this early and strand it unlocked.
    val waitMs = adultPasswordStore.subscriptionRemainingMs()
      ?: return
    if (!_isUnlocked.value) return
    expiryJob = viewModelScope.launch {
      if (waitMs > 0) delay(waitMs)
      if (adultPasswordStore.isSubscriptionExpired()) {
        lockForSubscriptionExpiry()
      } else if (_isUnlocked.value) {
        // Woke before the monotonic deadline (should not
        // happen); re-arm instead of staying unlocked forever.
        scheduleSubscriptionExpiry()
      }
    }
  }

  /** True when this call locked the section (expired). */
  private fun checkSubscriptionExpiry(): Boolean {
    if (!_isUnlocked.value) return false
    if (!adultPasswordStore.isSubscriptionExpired()) {
      return false
    }
    lockForSubscriptionExpiry()
    return true
  }

  private fun lockForSubscriptionExpiry() {
    adultPasswordStore.lock()
    // Invalidate + stop everything in flight: no partial or
    // late result may land after the lock.
    searchGeneration += 1
    channelGeneration += 1
    vocabularyGeneration += 1
    searchJob?.cancel(); searchJob = null
    sexVideoPageJob?.cancel(); sexVideoPageJob = null
    animationPageJob?.cancel(); animationPageJob = null
    fallbackJob?.cancel(); fallbackJob = null
    channelJob?.cancel(); channelJob = null
    vocabularyJob?.cancel(); vocabularyJob = null
    tabSnapshots.clear()
    allResults = emptyList()
    resetSexVideoPaging()
    resetAnimationPaging()
    _isUnlocked.value = false
    _subscriptionExpired.value = true
    _uiState.update {
      it.copy(
        isLoading = false,
        isCatalogLoading = false,
        isUnreachable = false,
        errorKind = AdultSearchErrorKind.NONE,
        results = emptyList(),
        hasMoreResults = false,
        isFilterPopupOpen = false,
        channelSuggestions = emptyList(),
        animationVocabularySuggestions = emptyList(),
      )
    }
  }

  /**
   * On return from a details page, re-map the loaded results from
   * the registries: an animation details load enriches the full
   * title/profile and a sex-video details page may borrow a
   * poster — the card must show both on return, like the home
   * and section lists already do. Local only, no refetch, no
   * scroll reset. Tab snapshots are patched too, so switching
   * tabs cannot resurrect the stale copy.
   */
  fun refreshCardMetadata() {
    val state = _uiState.value
    if (state.tab == AdultSearchTab.COMIC) return
    val ids = (state.results + allResults).map { it.id }.distinct()
    if (ids.isEmpty()) return
    viewModelScope.launch {
      val cards =
        runCatching { animeRepository.getAdultRegistryCards(ids) }.getOrNull()
          ?: return@launch
      if (cards.isEmpty()) return@launch
      allResults = allResults.patchRegistryCards(cards)
      for ((tab, snapshot) in tabSnapshots.toList()) {
        tabSnapshots[tab] =
          snapshot.copy(
            visibleResults = snapshot.visibleResults.patchRegistryCards(cards),
            allResults = snapshot.allResults.patchRegistryCards(cards),
          )
      }
      _uiState.update { s ->
        s.copy(results = s.results.patchRegistryCards(cards))
      }
    }
  }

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

  /**
   * Verify the password. On success the session flag is set (inside
   * [AdultPasswordStore.verifyPasswordOrSubscription]) and the
   * catalog loads. Returns null when unlocked — the dialog closes;
   * otherwise the error to show (a wrong password, an invalid/
   * expired subscription key, or no answer from the Worker).
   * Suspend: the subscription check is a network call.
   *
   * 1.0.53: fixed password first, then a subscription key against
   * the Worker — same rule as the home Adults section.
   */
  suspend fun unlock(password: String): AdultsPasswordError? {
    return when (adultPasswordStore.verifyPasswordOrSubscription(password)) {
      PasswordCheckOutcome.OK -> {
        _isUnlocked.value = true
        _subscriptionExpired.value = false
        scheduleSubscriptionExpiry()
        refresh()
        null
      }
      PasswordCheckOutcome.WRONG -> AdultsPasswordError.WRONG
      PasswordCheckOutcome.SUBSCRIPTION_INVALID -> AdultsPasswordError.SUBSCRIPTION_INVALID
      PasswordCheckOutcome.UNREACHABLE -> AdultsPasswordError.UNREACHABLE
      PasswordCheckOutcome.TOO_MANY_ATTEMPTS ->
        AdultsPasswordError.TOO_MANY_ATTEMPTS
    }
  }

  /** Name query (300 ms debounced, like the main search). */
  fun onQueryChange(query: String) {
    if (query == _uiState.value.query) return
    // fix256: typing preempts the list load at the first
    // keystroke. The initial blank-query list (staged source
    // merges + auto-pages), any paging fetch and the hentai
    // fallback half are cancelled now, not after they finish;
    // the debounced emission then starts the user's search
    // through refresh(). The generation bump keeps stale
    // partials/title patches from publishing meanwhile.
    searchJob?.cancel()
    searchJob = null
    sexVideoPageJob?.cancel()
    sexVideoPageJob = null
    sexVideoLoadingMore = false
    animationPageJob?.cancel()
    animationPageJob = null
    animationLoadingMore = false
    fallbackJob?.cancel()
    fallbackJob = null
    searchGeneration += 1
    _uiState.update {
      it.copy(
        query = query,
        isLoading =
          if (_isUnlocked.value && it.tab != AdultSearchTab.COMIC) {
            true
          } else {
            it.isLoading
          },
      )
    }
    searchQueryFlow.value = query
  }

  /**
   * 1.0.35: switch the search side. The current tab's selections are
   * saved and the other tab's restored, so a hentai genre can never
   * filter a sex-video search (different vocabularies). The open
   * filter sheet (if any) closes — its drafts belong to the old tab.
   */
  fun selectTab(tab: AdultSearchTab) {
    val current = _uiState.value
    if (current.tab == tab) return
    // fix203: stale channel suggestions never land on a new tab.
    channelJob?.cancel()
    channelGeneration++
    // fix209: same for the animation tag vocabulary — cancel
    // alone is cooperative, a result already past its last
    // suspension could still publish into the new tab.
    vocabularyJob?.cancel()
    vocabularyGeneration++
    saveCurrentTabSnapshot(current)
    val savedHentaiGenres =
      if (current.tab == AdultSearchTab.HENTAI) current.selectedGenres else current.savedHentaiGenres
    val savedSexVideoGenres =
      if (current.tab == AdultSearchTab.SEX_VIDEO) current.selectedGenres else current.savedSexVideoGenres
    val savedSexVideoCountries =
      if (current.tab == AdultSearchTab.SEX_VIDEO) current.selectedCountries else current.savedSexVideoCountries
    // 1.0.40: the sex-video source picker is saved/restored with the
    // tab like the other filters (the hentai tab has no sources).
    val savedSexVideoSources =
      if (current.tab == AdultSearchTab.SEX_VIDEO) current.selectedSources else current.savedSexVideoSources
    val savedAnimationGenres =
      if (current.tab == AdultSearchTab.ANIMATION) current.selectedGenres
      else current.savedAnimationGenres
    val savedAnimationOptions =
      if (current.tab == AdultSearchTab.ANIMATION) {
        current.selectedAnimationOptions
      } else {
        current.savedAnimationOptions
      }
    // fix199 work8: channel selections save/restore per tab,
    // like genres — a Hanime brand never filters sex-video.
    val savedHentaiChannels =
      if (current.tab == AdultSearchTab.HENTAI) {
        current.selectedChannels
      } else {
        current.savedHentaiChannels
      }
    val savedSexVideoChannels =
      if (current.tab == AdultSearchTab.SEX_VIDEO) {
        current.selectedChannels
      } else {
        current.savedSexVideoChannels
      }
    val savedAnimationChannels =
      if (current.tab == AdultSearchTab.ANIMATION) {
        current.selectedChannels
      } else {
        current.savedAnimationChannels
      }
    val restoredChannels =
      when (tab) {
        AdultSearchTab.HENTAI -> savedHentaiChannels
        AdultSearchTab.SEX_VIDEO -> savedSexVideoChannels
        AdultSearchTab.COMIC -> emptySet()
        AdultSearchTab.ANIMATION -> savedAnimationChannels
      }
    // 1.0.71: the COMIC tab keeps its own state in its own
    // ViewModel — switching to it only parks the video tabs'
    // selections; switching back restores them untouched.
    val restoredGenres =
      when (tab) {
        AdultSearchTab.HENTAI -> savedHentaiGenres
        AdultSearchTab.SEX_VIDEO -> savedSexVideoGenres
        AdultSearchTab.COMIC -> emptySet()
        AdultSearchTab.ANIMATION -> savedAnimationGenres
      }
    val restoredCountries =
      if (tab == AdultSearchTab.SEX_VIDEO) savedSexVideoCountries else emptySet()
    val restoredSources =
      if (tab == AdultSearchTab.SEX_VIDEO) savedSexVideoSources else emptySet()
    val restoredSnapshot =
      tabSnapshots[tab]?.takeIf { snapshot ->
        snapshot.criteria ==
          criteriaFor(
            query = current.query,
            genres = restoredGenres,
            countries = restoredCountries,
            sources = restoredSources,
            channels = restoredChannels,
          )
      }
    _uiState.update {
      it.copy(
        tab = tab,
        savedHentaiGenres = savedHentaiGenres,
        savedSexVideoGenres = savedSexVideoGenres,
        savedSexVideoCountries = savedSexVideoCountries,
        savedSexVideoSources = savedSexVideoSources,
        savedAnimationGenres = savedAnimationGenres,
        savedAnimationOptions = savedAnimationOptions,
        savedHentaiChannels = savedHentaiChannels,
        savedSexVideoChannels = savedSexVideoChannels,
        savedAnimationChannels = savedAnimationChannels,
        selectedChannels = restoredChannels,
        draftChannels = emptySet(),
        selectedAnimationOptions =
          if (tab == AdultSearchTab.ANIMATION) savedAnimationOptions
          else emptyMap(),
        draftAnimationOptions = emptyMap(),
        selectedGenres = restoredGenres,
        selectedCountries = restoredCountries,
        selectedSources = restoredSources,
        draftGenres = emptySet(),
        draftCountries = emptySet(),
        draftSources = emptySet(),
        genreSearchQuery = "",
        countrySearchQuery = "",
        animationVocabularyQuery = "",
        animationVocabularySuggestions = emptyList(),
        isAnimationVocabularyLoading = false,
        channelQuery = "",
        channelSuggestions = emptyList(),
        isChannelSuggestLoading = false,
        // fix209: the spinner belongs to the tab being shown;
        // a vocabulary load still running for the tab just
        // left must not spin (or block) this tab's sheet.
        isChannelVocabularyLoading =
          tab in channelVocabularyInFlight,
        isFilterPopupOpen = false,
        isLoading =
          restoredSnapshot == null && _isUnlocked.value && tab != AdultSearchTab.COMIC,
        isCatalogLoading =
          if (restoredSnapshot != null) false else it.isCatalogLoading,
        isUnreachable = false,
        errorKind = AdultSearchErrorKind.NONE,
        results = restoredSnapshot?.visibleResults ?: emptyList(),
        hasMoreResults = restoredSnapshot?.hasMoreResults ?: false,
        genreCounts = restoredSnapshot?.genreCounts ?: it.genreCounts,
      )
    }
    // Invalidate and stop work belonging to the tab being left. Its
    // settled results/paging are in the snapshot above; an in-flight
    // search is deliberately not snapshotted and reruns on return.
    searchGeneration += 1
    searchJob?.cancel()
    searchJob = null
    allResults = restoredSnapshot?.allResults ?: emptyList()
    resetSexVideoPaging()
    resetAnimationPaging()
    if (restoredSnapshot != null) {
      sexVideoNextPage = restoredSnapshot.sexVideoNextPage
      sexVideoHasMore = restoredSnapshot.sexVideoHasMore
      sexVideoSeenIds.addAll(restoredSnapshot.sexVideoSeenIds)
      animationNextPage = restoredSnapshot.animationNextPage
      animationHasMore = restoredSnapshot.animationHasMore
      animationSeenIds.addAll(restoredSnapshot.animationSeenIds)
    }
    fallbackJob?.cancel()
    fallbackJob = null
    vocabularyJob?.cancel()
    vocabularyJob = null
    if (restoredSnapshot != null) {
      currentTabLoadedAtMs = restoredSnapshot.savedAtMs
    }
    // Locked (password dialog still up): switch the tab visually,
    // but do not search — unlock() runs the search. A restored tab
    // keeps its loaded pages and does not refetch page 1.
    if (restoredSnapshot == null && _isUnlocked.value && tab != AdultSearchTab.COMIC) {
      refresh()
    } else if (restoredSnapshot != null &&
      _isUnlocked.value &&
      tab != AdultSearchTab.COMIC &&
      System.currentTimeMillis() - restoredSnapshot.savedAtMs >=
        SNAPSHOT_STALE_MS
    ) {
      // fix212: stale snapshot — it stays on screen (loaded
      // pages and scroll intact) while page 1 refreshes
      // behind it; the page caches decide the real cost.
      refresh(silent = true)
    }
  }

  /** (Re)load for the current query + filters + tab. */
  fun refresh(
    forceRefresh: Boolean = false,
    silent: Boolean = false,
  ) {
    // 1.0.71: comics search lives in ComicBrowseViewModel.
    if (_uiState.value.tab == AdultSearchTab.COMIC) return
    searchJob?.cancel()
    sexVideoPageJob?.cancel()
    animationPageJob?.cancel()
    fallbackJob?.cancel()
    fallbackJob = null
    searchJob =
      viewModelScope.launch {
        runSearch(forceRefresh = forceRefresh, silent = silent)
      }
  }

  /**
   * Retry after an unreachable (VPN) failure.
   * fix212: forced — a retry inside the page-cache TTL used
   * to repaint the same cached page.
   */
  fun retry() {
    refresh(forceRefresh = true)
  }

  /**
   * 1.0.26: append the next page of the current full result list.
   * Instant local slicing over [allResults] — no network, no loading
   * spinner. A no-op when everything is already visible.
   *
   * 1.0.36: on the sex-video tab the cached list runs out — then the
   * next server page is fetched (same query + filters) and appended.
   * A source failing or exhausting on a later page stops the paging
   * silently and keeps the items, like the section pages.
   */
  fun loadMore() {
    if (checkSubscriptionExpiry()) return
    if (_uiState.value.tab == AdultSearchTab.SEX_VIDEO) {
      loadMoreSexVideo()
      return
    }
    if (isAnimationSearch(_uiState.value)) {
      loadMoreAnimation()
      return
    }
    val visible = _uiState.value.results.size
    if (visible >= allResults.size) return
    val next = allResults.take(visible + ADULT_SEARCH_PAGE_SIZE)
    _uiState.update {
      it.copy(
        results = next,
        hasMoreResults = allResults.size > next.size,
      )
    }
  }

  /** 1.0.36: sex-video load-more — slice the cache, else fetch the next server page. */
  private fun loadMoreSexVideo() {
    if (_uiState.value.isLoading) return
    val visible = _uiState.value.results.size
    // Cached remainder first — same instant slicing as before.
    if (visible < allResults.size) {
      val next = allResults.take(visible + ADULT_SEARCH_PAGE_SIZE)
      _uiState.update {
        it.copy(
          results = next,
          hasMoreResults = allResults.size > next.size || sexVideoHasMore,
        )
      }
      return
    }
    if (!sexVideoHasMore || sexVideoLoadingMore) return
    sexVideoLoadingMore = true
    val generation = searchGeneration
    val targetCount = visible + ADULT_SEARCH_PAGE_SIZE
    sexVideoPageJob?.cancel()
    sexVideoPageJob =
      viewModelScope.launch {
        // 1.0.81: one raw page can filter down to nothing while
        // later pages hold matches — keep pulling (capped) until
        // the visible window can actually grow.
        fetchSexVideoPagesUntil(
          minCount = targetCount,
          maxPages = SEX_VIDEO_AUTO_PAGE_CAP,
          generation = generation,
        )
        sexVideoLoadingMore = false
        if (generation != searchGeneration) return@launch
        val nextVisible = allResults.take(targetCount)
        _uiState.update {
          it.copy(
            results = nextVisible,
            hasMoreResults = allResults.size > nextVisible.size || sexVideoHasMore,
          )
        }
      }
  }

  /** 1.0.83: animation load-more — slice cache, else next server page. */
  private fun loadMoreAnimation() {
    if (_uiState.value.isLoading) return
    val visible = _uiState.value.results.size
    if (visible < allResults.size) {
      val next = allResults.take(visible + ADULT_SEARCH_PAGE_SIZE)
      _uiState.update {
        it.copy(
          results = next,
          hasMoreResults = allResults.size > next.size || animationHasMore,
        )
      }
      return
    }
    if (!animationHasMore || animationLoadingMore) return
    animationLoadingMore = true
    val generation = searchGeneration
    val targetCount = visible + ADULT_SEARCH_PAGE_SIZE
    animationPageJob?.cancel()
    animationPageJob =
      viewModelScope.launch {
        fetchAnimationPagesUntil(
          minCount = targetCount,
          maxPages = SEX_VIDEO_AUTO_PAGE_CAP,
          generation = generation,
        )
        animationLoadingMore = false
        if (generation != searchGeneration) return@launch
        val nextVisible = allResults.take(targetCount)
        _uiState.update {
          it.copy(
            results = nextVisible,
            hasMoreResults =
              allResults.size > nextVisible.size || animationHasMore,
          )
        }
      }
  }

  /**
   * Background title strengthening patch for one search
   * generation: shown cards whose weak title improved are
   * patched in place by id — same list, same order, same
   * visible window, loading flags untouched. A patch from
   * a superseded search is dropped (the registry still
   * holds the strong title). Tab snapshots patch too, so
   * switching tabs cannot resurrect the stale copy.
   */
  private fun titlePatch(
    generation: Int,
  ): (List<Anime>) -> Unit =
    { updated ->
      if (updated.isNotEmpty()) {
        val cards = updated.associateBy { it.id }
        viewModelScope.launch {
          if (generation == searchGeneration) {
            allResults = allResults.patchRegistryCards(cards)
            for ((tab, snapshot) in tabSnapshots.toList()) {
              tabSnapshots[tab] =
                snapshot.copy(
                  visibleResults =
                    snapshot.visibleResults.patchRegistryCards(cards),
                  allResults =
                    snapshot.allResults.patchRegistryCards(cards),
                )
            }
            _uiState.update { s ->
              if (s.results.isEmpty()) {
                s
              } else {
                s.copy(
                  results =
                    allResults.take(
                      maxOf(s.results.size, ADULT_SEARCH_PAGE_SIZE),
                    ),
                )
              }
            }
          }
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

  /**
   * Staged-loading merge: items already shown keep their
   * place (patched with the fresher copy, e.g. a strengthened
   * title), new ids append in snapshot order. No scroll jump,
   * no duplicates.
   */
  private fun mergeIntoAllResults(
    incoming: List<Anime>,
    seenIds: MutableSet<Int>,
  ) {
    if (incoming.isEmpty()) return
    val byId = incoming.associateBy { it.id }
    allResults =
      allResults.map { old ->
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
      } + incoming.filter { seenIds.add(it.id) }
  }

  private suspend fun fetchAnimationPagesUntil(
    minCount: Int,
    maxPages: Int,
    generation: Int,
  ): Boolean {
    var fetched = 0
    while (
      allResults.size < minCount &&
        animationHasMore &&
        fetched < maxPages &&
        generation == searchGeneration
    ) {
      val state = _uiState.value
      val sizeBeforePage = allResults.size
      when (
        val result =
          animeRepository.searchAnimationCatalog(
            query = state.query,
            selected = selectedAnimationOptions(state),
            page = animationNextPage,
            channels = state.selectedChannels,
            onPartial = { partial ->
              if (generation == searchGeneration) {
                mergeIntoAllResults(partial, animationSeenIds)
                _uiState.update {
                  it.copy(
                    results =
                      allResults.take(
                        maxOf(it.results.size, minCount),
                      ),
                    hasMoreResults = true,
                    isCatalogLoading = false,
                  )
                }
              }
            },
            onTitlesUpdated = titlePatch(generation),
          )
      ) {
        is NetworkResult.Success -> {
          if (generation != searchGeneration) return true
          mergeIntoAllResults(result.data.results, animationSeenIds)
          animationNextPage += 1
          // fix208: a fresh page whose items are ALL already
          // seen (source repeating a page) ends paging —
          // otherwise load-more loops on duplicates forever.
          // An empty filtered page still pages on (1.0.81).
          animationHasMore =
            result.data.hasMore &&
              !(result.data.results.isNotEmpty() &&
                allResults.size == sizeBeforePage)
          fetched += 1
        }
        is NetworkResult.Error -> {
          animationHasMore = false
          return false
        }
      }
    }
    return true
  }

  /** 1.0.35b: open the filter popup (draft seeded from applied). */
  fun openFilterPopup() {
    _uiState.update {
      it.copy(
        isFilterPopupOpen = true,
        draftGenres = it.selectedGenres,
        draftCountries = it.selectedCountries,
        draftSources = it.selectedSources,
        draftChannels = it.selectedChannels,
        draftAnimationOptions = it.selectedAnimationOptions,
        animationPopularOptions =
          if (it.tab == AdultSearchTab.ANIMATION &&
            it.animationPopularOptions.isEmpty()
          ) {
            animeRepository.popularAnimationVocabulary()
          } else {
            it.animationPopularOptions
          },
      )
    }
    if (_uiState.value.tab == AdultSearchTab.ANIMATION) {
      loadAnimationVocabulary(_uiState.value.animationVocabularyQuery)
    }
    loadChannelVocabulary()
    loadChannelSuggestions(_uiState.value.channelQuery)
  }

  /**
   * fix199 work8: fetch the tab's channel vocabulary once
   * (sex-video / animation index pages, cached in the data
   * layer). Hentai brands already ride the catalog outcome,
   * so that tab needs no fetch. A failure leaves the group
   * empty for this open; reopening retries.
   */
  private fun loadChannelVocabulary() {
    val state = _uiState.value
    val loadedAt = channelVocabularyLoadedAt[state.tab] ?: 0L
    val stale =
      System.currentTimeMillis() - loadedAt >=
        AdultChannelVocabularyCache.TTL_MS
    val needsLoad =
      when (state.tab) {
        AdultSearchTab.SEX_VIDEO ->
          state.sexChannelVocabulary.isEmpty() || stale
        AdultSearchTab.ANIMATION ->
          state.animationChannelVocabulary.isEmpty() || stale
        // fix203: hentai brands ride the catalog, but Oppai
        // studios are fetched once for the merged group.
        AdultSearchTab.HENTAI ->
          state.oppaiStudioVocabulary.isEmpty() || stale
        else -> false
      }
    // fix209: only this tab's own in-flight load blocks a
    // reload; another tab's load runs beside it (each writes
    // its own vocabulary slot) instead of starving this tab.
    if (!needsLoad || state.tab in channelVocabularyInFlight) {
      return
    }
    channelVocabularyInFlight.add(state.tab)
    _uiState.update { it.copy(isChannelVocabularyLoading = true) }
    viewModelScope.launch {
      val options =
        try {
          when (state.tab) {
            AdultSearchTab.SEX_VIDEO ->
              animeRepository.sexVideoChannelVocabulary()
            AdultSearchTab.ANIMATION ->
              animeRepository.animationChannelVocabulary()
            AdultSearchTab.HENTAI ->
              animeRepository.hentaiStudioVocabulary()
            else -> emptyList()
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          emptyList()
        }
      channelVocabularyInFlight.remove(state.tab)
      // fix209: a failed/empty refresh never wipes a
      // vocabulary already on screen (stale beats empty,
      // and the next popup open retries); a fresh one
      // also re-labels picked channels by key, so a
      // renamed channel's chip/draft shows its new name
      // instead of the name it was picked under.
      if (options.isNotEmpty()) {
        channelVocabularyLoadedAt[state.tab] =
          System.currentTimeMillis()
      }
      val freshByKey = options.associateBy { it.key }
      fun relabel(
        picked: Set<AdultChannelOption>,
      ): Set<AdultChannelOption> =
        if (freshByKey.isEmpty()) {
          picked
        } else {
          picked.map { freshByKey[it.key] ?: it }.toSet()
        }
      _uiState.update {
        // fix209: the flag follows the tab on screen — this
        // load finishing must not clear the spinner of a
        // different tab whose load is still running, nor
        // leave it spinning after a switch away and back.
        val loading = it.tab in channelVocabularyInFlight
        val relabelled = it.copy(
          selectedChannels = relabel(it.selectedChannels),
          draftChannels = relabel(it.draftChannels),
          savedHentaiChannels = relabel(it.savedHentaiChannels),
          savedSexVideoChannels =
            relabel(it.savedSexVideoChannels),
          savedAnimationChannels =
            relabel(it.savedAnimationChannels),
        )
        when (state.tab) {
          AdultSearchTab.SEX_VIDEO ->
            relabelled.copy(
              sexChannelVocabulary =
                options.ifEmpty { it.sexChannelVocabulary },
              isChannelVocabularyLoading = loading,
            )
          AdultSearchTab.ANIMATION ->
            relabelled.copy(
              animationChannelVocabulary =
                options.ifEmpty {
                  it.animationChannelVocabulary
                },
              isChannelVocabularyLoading = loading,
            )
          AdultSearchTab.HENTAI ->
            relabelled.copy(
              oppaiStudioVocabulary =
                options.ifEmpty { it.oppaiStudioVocabulary },
              isChannelVocabularyLoading = loading,
            )
          else ->
            relabelled.copy(isChannelVocabularyLoading = loading)
        }
      }
      // The grown vocabulary re-ranks the current query
      // locally; live suggestions are not re-fetched for it.
      // fix209: only while its sheet is still open — a closed
      // sheet re-runs suggestions on the next open anyway.
      if (_uiState.value.tab == state.tab &&
        _uiState.value.isFilterPopupOpen
      ) {
        val current = _uiState.value
        if (current.channelQuery.isBlank()) {
          loadChannelSuggestions(current.channelQuery)
        } else {
          val cached =
            AdultChannels.search(
              channelVocabularyOf(current),
              current.channelQuery,
            )
          _uiState.update {
            it.copy(
              channelSuggestions =
                AdultChannels.search(
                  AdultChannels.merge(
                    cached,
                    it.channelSuggestions,
                  ),
                  current.channelQuery,
                ),
            )
          }
        }
      }
    }
  }

  /** The tab's cached channel vocabulary (never suggestions). */
  private fun channelVocabularyOf(
    state: AdultSearchUiState,
  ): List<AdultChannelOption> =
    when (state.tab) {
      AdultSearchTab.HENTAI ->
        state.brandCounts.map {
          AdultChannels.brandOption(it.tag, it.count)
        } + state.oppaiStudioVocabulary
      AdultSearchTab.SEX_VIDEO -> state.sexChannelVocabulary
      AdultSearchTab.ANIMATION -> state.animationChannelVocabulary
      AdultSearchTab.COMIC -> emptyList()
    }

  /**
   * fix203: typing in the channel filter searches the cached
   * vocabulary instantly, then live source suggestions merge
   * in (cache sample preferred on dedupe, blacklist already
   * applied in the data layer). Debounced with a generation
   * guard, exactly like the animation vocabulary. Hentai is
   * local-only: brands + studios are already complete lists.
   */
  fun setChannelQuery(query: String) {
    // fix208: a pasted profile URL shows (and searches) its
    // slug; punctuation-only text stays visible but searches
    // like blank (effectiveChannelQuery).
    val display = AdultChannels.pastedUrlSlug(query) ?: query
    _uiState.update { it.copy(channelQuery = display) }
    loadChannelSuggestions(query)
  }

  private fun loadChannelSuggestions(rawQuery: String) {
    val query = AdultChannels.effectiveChannelQuery(rawQuery)
    channelJob?.cancel()
    val generation = ++channelGeneration
    val tab = _uiState.value.tab
    _uiState.update { it.copy(isChannelSuggestLoading = true) }
    channelJob =
      viewModelScope.launch {
        if (query.isNotBlank()) delay(SEARCH_DEBOUNCE_MS)
        val cached =
          AdultChannels.search(
            channelVocabularyOf(_uiState.value),
            query,
          )
        if (generation != channelGeneration) return@launch
        _uiState.update {
          if (generation != channelGeneration || it.tab != tab) {
            it
          } else {
            it.copy(
              channelSuggestions = cached,
              isChannelSuggestLoading =
                query.isNotBlank() &&
                  tab != AdultSearchTab.HENTAI,
            )
          }
        }
        if (query.isBlank() || tab == AdultSearchTab.HENTAI ||
          tab == AdultSearchTab.COMIC
        ) {
          return@launch
        }
        // fix205: live answers stream in per source and rank
        // ahead of equal cached matches; the cached side is
        // recomputed at merge time so a vocabulary that grew
        // during the wait is never overwritten by a snapshot.
        val live = ArrayList<AdultChannelOption>()
        fun publishLive(part: List<AdultChannelOption>) {
          if (generation != channelGeneration) return
          val all =
            synchronized(live) {
              live.addAll(part)
              AdultChannels.clean(live)
            }
          _uiState.update {
            // fix209: re-check inside the atomic update —
            // publishLive runs on source threads, so the
            // generation check above can pass and a tab
            // switch still land before this write; the old
            // tab's suggestions must never appear on the new
            // tab. The cached side is read from the same
            // state snapshot the write applies to.
            if (generation != channelGeneration ||
              it.tab != tab
            ) {
              it
            } else {
              val freshCached =
                AdultChannels.search(
                  channelVocabularyOf(it), query,
                )
              it.copy(
                channelSuggestions =
                  AdultChannels.search(
                    AdultChannels.merge(freshCached, all),
                    query,
                    liveKeys = all.map { o -> o.key }.toSet(),
                  ),
              )
            }
          }
        }
        val suggested =
          try {
            when (tab) {
              AdultSearchTab.SEX_VIDEO ->
                animeRepository.suggestSexVideoChannels(
                  query, ::publishLive,
                )
              AdultSearchTab.ANIMATION ->
                animeRepository.suggestAnimationChannels(
                  query, ::publishLive,
                )
              else -> emptyList()
            }
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (generation != channelGeneration) return@launch
        _uiState.update {
          if (generation != channelGeneration || it.tab != tab) {
            it
          } else {
            val freshCached =
              AdultChannels.search(
                channelVocabularyOf(it), query,
              )
            it.copy(
              channelSuggestions =
                AdultChannels.search(
                  AdultChannels.merge(freshCached, suggested),
                  query,
                  liveKeys = suggested.map { o -> o.key }.toSet(),
                ),
              isChannelSuggestLoading = false,
            )
          }
        }
      }
  }

  /**
   * Toggle one channel in the popup draft (multi-select).
   * fix208: identity is the key alone — the same channel can
   * arrive as a cached sample and a live suggestion with a
   * different label/count, and full-object equality then
   * added it twice instead of toggling it off.
   */
  fun toggleDraftChannel(option: AdultChannelOption) {
    _uiState.update {
      it.copy(
        draftChannels =
          if (it.draftChannels.any { o -> o.key == option.key }) {
            it.draftChannels.filter { o -> o.key != option.key }
              .toSet()
          } else {
            it.draftChannels + option
          },
      )
    }
  }

  /**
   * fix209: select every channel currently shown in the
   * sheet (the ranked suggestions for the typed query).
   * The list is re-cleaned here, so a blocked name can
   * never be selected even if it somehow reached the
   * sheet, and the cap keeps a blank query (the whole
   * ~25k vocabulary) from becoming 25k chips and a
   * search over every channel at once — the button is
   * disabled past the cap, this guard is the backstop.
   * Already-picked channels outside the results stay.
   */
  fun selectAllDraftChannels() {
    val shown =
      AdultChannels.clean(_uiState.value.channelSuggestions)
    if (shown.isEmpty() ||
      shown.size > MAX_SELECT_ALL_CHANNELS
    ) {
      return
    }
    _uiState.update {
      it.copy(
        draftChannels =
          (it.draftChannels + shown)
            .distinctBy { o -> o.key }.toSet(),
      )
    }
  }

  /** fix209: clear every picked channel in the draft. */
  fun clearDraftChannels() {
    if (_uiState.value.draftChannels.isEmpty()) return
    _uiState.update { it.copy(draftChannels = emptySet()) }
  }

  /** Remove one applied channel chip (by key) and re-search. */
  fun removeChannel(option: AdultChannelOption) {
    if (_uiState.value.selectedChannels.none { it.key == option.key }) {
      return
    }
    _uiState.update {
      it.copy(
        selectedChannels =
          it.selectedChannels.filter { o -> o.key != option.key }
            .toSet(),
      )
    }
    refresh()
  }

  fun toggleDraftAnimationOption(option: AnimationVocabularyOption) {
    _uiState.update {
      if (option.key in it.draftGenres) {
        it.copy(
          draftGenres = it.draftGenres - option.key,
          draftAnimationOptions = it.draftAnimationOptions - option.key,
        )
      } else {
        it.copy(
          draftGenres = it.draftGenres + option.key,
          draftAnimationOptions =
            it.draftAnimationOptions + (option.key to option),
        )
      }
    }
  }

  fun setAnimationVocabularyQuery(query: String) {
    _uiState.update { it.copy(animationVocabularyQuery = query) }
    // fix208: punctuation-only behaves like blank.
    loadAnimationVocabulary(
      AdultChannels.effectiveChannelQuery(query),
    )
  }

  private fun loadAnimationVocabulary(query: String) {
    vocabularyJob?.cancel()
    val generation = ++vocabularyGeneration
    _uiState.update { it.copy(isAnimationVocabularyLoading = true) }
    vocabularyJob =
      viewModelScope.launch {
        if (query.isNotBlank()) delay(SEARCH_DEBOUNCE_MS)
        val cached =
          try {
            animeRepository.searchAnimationVocabulary(query)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (generation != vocabularyGeneration) return@launch
        // Show cached results first; live suggestions merge in
        // after, without blanking the sheet meanwhile.
        _uiState.update {
          // fix209: never publish into another tab's state.
          if (generation != vocabularyGeneration ||
            it.tab != AdultSearchTab.ANIMATION
          ) {
            it
          } else {
            it.copy(
              animationVocabularySuggestions = cached,
              isAnimationVocabularyLoading = query.isNotBlank(),
            )
          }
        }
        if (query.isBlank()) return@launch
        val suggested =
          try {
            animeRepository.suggestAnimationVocabulary(query)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        if (generation != vocabularyGeneration) return@launch
        _uiState.update {
          if (generation != vocabularyGeneration ||
            it.tab != AdultSearchTab.ANIMATION
          ) {
            it
          } else {
            it.copy(
              animationVocabularySuggestions =
                AnimationVocabulary.merge(
                  emptyList(), cached + suggested,
                ).let { merged ->
                  AnimationVocabulary.search(merged, query)
                },
              isAnimationVocabularyLoading = false,
            )
          }
        }
      }
  }

  /** Close the popup without applying (draft is discarded). */
  fun closeFilterPopup() {
    // fix209: closing invalidates in-flight suggestion work
    // exactly like a tab switch — a late result must not
    // repopulate the sheet behind the user's back and flash
    // stale on the next open (reopening reloads both lists).
    channelJob?.cancel()
    channelGeneration++
    vocabularyJob?.cancel()
    vocabularyGeneration++
    _uiState.update {
      it.copy(
        isFilterPopupOpen = false,
        channelSuggestions = emptyList(),
        isChannelSuggestLoading = false,
        animationVocabularySuggestions = emptyList(),
        isAnimationVocabularyLoading = false,
      )
    }
  }

  /** Toggle one genre in the popup draft (multi-select). */
  fun toggleDraftGenre(tag: String) {
    _uiState.update {
      it.copy(
        draftGenres =
          if (tag in it.draftGenres) it.draftGenres - tag
          else it.draftGenres + tag,
      )
    }
  }

  /** 1.0.35: toggle one country in the popup draft (multi-select). */
  fun toggleDraftCountry(term: String) {
    _uiState.update {
      it.copy(
        draftCountries =
          if (term in it.draftCountries) it.draftCountries - term
          else it.draftCountries + term,
      )
    }
  }

  /** 1.0.40: toggle one source in the popup draft (multi-select). */
  fun toggleDraftSource(source: SexVideoSource) {
    _uiState.update {
      it.copy(
        draftSources =
          if (source in it.draftSources) it.draftSources - source
          else it.draftSources + source,
      )
    }
  }

  /** The quick search field inside the popup (finds a genre). */
  fun setGenreSearchQuery(query: String) {
    _uiState.update { it.copy(genreSearchQuery = query) }
  }

  /** 1.0.35: the quick search field inside the popup (finds a country). */
  fun setCountrySearchQuery(query: String) {
    _uiState.update { it.copy(countrySearchQuery = query) }
  }

  /** Apply — copy the draft to the applied set, close, re-search. */
  fun applyFilterPopup() {
    _uiState.update {
      it.copy(
        isFilterPopupOpen = false,
        selectedGenres = it.draftGenres,
        selectedCountries = it.draftCountries,
        // fix208: one entry per channel key, even if the
        // draft somehow holds two samples of it.
        selectedChannels =
          it.draftChannels.distinctBy { o -> o.key }.toSet(),
        // 1.0.40: picking all eight sources is the default (no
        // restriction) — normalise it back to empty, so the badge
        // and the search both treat it as "all".
        selectedSources =
          if (it.draftSources.size >= SexVideoSource.entries.size) emptySet()
          else it.draftSources,
        genreSearchQuery = "",
        countrySearchQuery = "",
        selectedAnimationOptions =
          if (it.tab == AdultSearchTab.ANIMATION) {
            it.draftAnimationOptions
          } else {
            it.selectedAnimationOptions
          },
        animationVocabularyQuery = "",
        animationVocabularySuggestions = emptyList(),
        isAnimationVocabularyLoading = false,
        channelQuery = "",
        channelSuggestions = emptyList(),
        isChannelSuggestLoading = false,
      )
    }
    vocabularyJob?.cancel()
    vocabularyGeneration++
    channelJob?.cancel()
    channelGeneration++
    refresh()
  }

  /** Reset — clear the sheet draft only (Apply still needed). */
  fun resetFilterPopup() {
    _uiState.update {
      it.copy(
        draftGenres = emptySet(),
        draftCountries = emptySet(),
        draftSources = emptySet(),
        draftChannels = emptySet(),
        draftAnimationOptions = emptyMap(),
      )
    }
  }

  /** Remove one applied genre chip (tapping its X) and re-search. */
  fun removeGenre(tag: String) {
    if (tag !in _uiState.value.selectedGenres) return
    val remaining = _uiState.value.selectedGenres - tag
    _uiState.update {
      it.copy(
        selectedGenres = remaining,
        selectedAnimationOptions = it.selectedAnimationOptions - tag,
      )
    }
    refresh()
  }

  /** 1.0.35: remove one applied country chip and re-search. */
  fun removeCountry(term: String) {
    if (term !in _uiState.value.selectedCountries) return
    val remaining = _uiState.value.selectedCountries - term
    _uiState.update { it.copy(selectedCountries = remaining) }
    refresh()
  }

  /** 1.0.40: remove one applied source chip and re-search. */
  fun removeSource(source: SexVideoSource) {
    if (source !in _uiState.value.selectedSources) return
    val remaining = _uiState.value.selectedSources - source
    _uiState.update { it.copy(selectedSources = remaining) }
    refresh()
  }

  /** Clear all applied genres (empty-state CTA) and re-search. */
  fun clearAllGenres() {
    if (_uiState.value.selectedGenres.isEmpty()) return
    _uiState.update {
      it.copy(
        selectedGenres = emptySet(),
        selectedAnimationOptions = emptyMap(),
      )
    }
    refresh()
  }

  /** 1.0.35: clear all applied countries and re-search. */
  fun clearAllCountries() {
    if (_uiState.value.selectedCountries.isEmpty()) return
    _uiState.update { it.copy(selectedCountries = emptySet()) }
    refresh()
  }

  /** 1.0.35: clear every applied filter (genres + countries). */
  fun clearAllFilters() {
    if (_uiState.value.selectedGenres.isEmpty() && _uiState.value.selectedCountries.isEmpty() && _uiState.value.selectedSources.isEmpty() && _uiState.value.selectedChannels.isEmpty()) return
    _uiState.update {
      it.copy(
        selectedGenres = emptySet(),
        selectedCountries = emptySet(),
        selectedSources = emptySet(),
        selectedChannels = emptySet(),
        selectedAnimationOptions = emptyMap(),
      )
    }
    refresh()
  }

  /** 1.0.40: clear the applied source restriction and re-search. */
  fun clearAllSources() {
    if (_uiState.value.selectedSources.isEmpty()) return
    _uiState.update { it.copy(selectedSources = emptySet()) }
    refresh()
  }

  private fun observeDebouncedSearch() {
    viewModelScope.launch {
      searchQueryFlow
        .debounce(SEARCH_DEBOUNCE_MS)
        .collect { query ->
          if (!_isUnlocked.value) return@collect
          // fix256: never run the search inside this collect.
          // collect is serial, so the initial list load used
          // to block the collector and a typed query could not
          // even be received until the whole list finished —
          // the search could not skip it. refresh() launches
          // in searchJob and cancels whatever list/paging/
          // fallback work is still in flight.
          refresh()
        }
    }
  }

  /**
   * 1.0.81: keep fetching sex-video pages until [allResults]
   * holds at least [minCount] rows, the sources run out, or
   * [maxPages] extra pages were fetched. A filtered page can
   * come back empty while later pages hold the intersection
   * (hasMore is judged on the raw pages); without this the empty
   * state dead-ended the search — loadMore is only called from
   * inside a non-empty list. Returns false on a fetch error
   * (paging stops, rows stay).
   */
  private suspend fun fetchSexVideoPagesUntil(
    minCount: Int,
    maxPages: Int,
    generation: Int,
  ): Boolean {
    var fetched = 0
    while (
      allResults.size < minCount &&
        sexVideoHasMore &&
        fetched < maxPages &&
        generation == searchGeneration
    ) {
      val state = _uiState.value
      val sizeBeforePage = allResults.size
      when (
        val result =
          animeRepository.searchSexVideoCatalogPage(
            query = state.query,
            genres = state.selectedGenres,
            countries = state.selectedCountries,
            page = sexVideoNextPage,
            sources = state.selectedSources,
            channels = state.selectedChannels,
            onPartial = { partial ->
              if (generation == searchGeneration) {
                mergeIntoAllResults(partial, sexVideoSeenIds)
                _uiState.update {
                  it.copy(
                    results =
                      allResults.take(
                        maxOf(it.results.size, minCount),
                      ),
                    hasMoreResults = true,
                    isCatalogLoading = false,
                  )
                }
              }
            },
            onTitlesUpdated = titlePatch(generation),
          )
      ) {
        is NetworkResult.Success -> {
          if (generation != searchGeneration) return true
          mergeIntoAllResults(result.data.results, sexVideoSeenIds)
          sexVideoNextPage += 1
          // fix208: same duplicate-page stop as animation.
          sexVideoHasMore =
            result.data.hasMore &&
              !(result.data.results.isNotEmpty() &&
                allResults.size == sizeBeforePage)
          fetched += 1
        }
        is NetworkResult.Error -> {
          sexVideoHasMore = false
          // fix209 workA: auto-paging died with nothing shown —
          // record the honest error (runSearch keeps it instead
          // of overwriting with a plain empty success).
          if (allResults.isEmpty()) {
            _uiState.update {
              it.copy(
                isUnreachable = true,
                errorKind = errorKindFor(
                  result.failure, state,
                ),
              )
            }
          }
          return false
        }
      }
    }
    return true
  }

  /**
   * One search run, for the current tab. The first successful run
   * also clears [AdultSearchUiState.isCatalogLoading] (the genre
   * sheet needs the counts); a failure shows the silent
   * «فیلترشکن بزن» state, like the home section — never a crash,
   * never fake titles.
   *
   * 1.0.35: the hentai tab searches the Hanime catalog (name +
   * genres); the sex-video tab searches the eight sex-video sources
   * (name + genres + countries). The sex-video run never fills
   * [AdultSearchUiState.genreCounts] — its genre list is the fixed
   * proven vocabulary, shown without counts.
   */
  private suspend fun runSearch(
    forceRefresh: Boolean = false,
    silent: Boolean = false,
  ) {
    if (checkSubscriptionExpiry()) return
    if (!_isUnlocked.value) return
    val state = _uiState.value
    // fix212: silent = stale-snapshot background refresh: the
    // shown list/window stays until the fresh page lands, and
    // a failure keeps it instead of the error state.
    val window =
      if (silent) {
        maxOf(state.results.size, ADULT_SEARCH_PAGE_SIZE)
      } else {
        ADULT_SEARCH_PAGE_SIZE
      }
    val generation = ++searchGeneration
    // 1.0.36: a new search drops any in-flight sex-video page fetch;
    // the paging state is re-seeded from the page-1 result below.
    sexVideoPageJob?.cancel()
    animationPageJob?.cancel()
    // 1.0.59: a new search drops any in-flight fallback search — its
    // rows belong to the old query.
    fallbackJob?.cancel()
    fallbackJob = null
    if (!silent) {
      _uiState.update {
        it.copy(
          isLoading = true,
          isUnreachable = false,
          errorKind = AdultSearchErrorKind.NONE,
        )
      }
    }
    if (state.tab == AdultSearchTab.SEX_VIDEO) {
      when (
        val result =
          animeRepository.searchSexVideoCatalog(
            query = state.query,
            genres = state.selectedGenres,
            countries = state.selectedCountries,
            sources = state.selectedSources,
            channels = state.selectedChannels,
            // Staged: primary source first, then every landed
            // source re-merges in. isLoading stays true (the
            // badge shows above the growing list) until the
            // final merge replaces the snapshot.
            forceRefresh = forceRefresh,
            onPartial = { partial ->
              if (
                !silent &&
                  generation == searchGeneration &&
                  _isUnlocked.value &&
                  partial.isNotEmpty()
              ) {
                allResults = keepStrongerTitles(partial, allResults)
                sexVideoSeenIds.clear()
                sexVideoSeenIds.addAll(partial.map { it.id })
                _uiState.update {
                  it.copy(
                    results =
                      allResults.take(ADULT_SEARCH_PAGE_SIZE),
                    hasMoreResults = true,
                    isCatalogLoading = false,
                    isUnreachable = false,
                  )
                }
              }
            },
            onTitlesUpdated = titlePatch(generation),
          )
      ) {
        is NetworkResult.Success -> {
          if (generation != searchGeneration) return
          currentTabLoadedAtMs = System.currentTimeMillis()
          allResults =
            keepStrongerTitles(result.data.results, allResults)
          sexVideoNextPage = 2
          sexVideoHasMore = result.data.hasMore
          sexVideoLoadingMore = false
          sexVideoSeenIds.clear()
          sexVideoSeenIds.addAll(allResults.map { it.id })
          // 1.0.81: a short/empty filtered first page with more
          // raw pages behind it must not dead-end in the empty
          // state — pull further pages until a full window (or
          // the cap) is reached.
          var autoPageFailed = false
          if (allResults.size < window && sexVideoHasMore) {
            autoPageFailed = !fetchSexVideoPagesUntil(
              minCount = window,
              maxPages = SEX_VIDEO_AUTO_PAGE_CAP,
              generation = generation,
            )
            if (generation != searchGeneration) return
          }
          _uiState.update {
            it.copy(
              isLoading = false,
              isCatalogLoading = false,
              results = allResults.take(window),
              hasMoreResults = allResults.size > window || sexVideoHasMore,
              // fix209 workA: keep the honest error when the
              // auto-pages all failed and nothing ever landed.
              isUnreachable =
                autoPageFailed && allResults.isEmpty(),
              errorKind =
                if (autoPageFailed && allResults.isEmpty()) {
                  it.errorKind
                } else {
                  AdultSearchErrorKind.NONE
                },
            )
          }
        }
        is NetworkResult.Error -> {
          if (generation != searchGeneration) return
          if (silent && allResults.isNotEmpty()) return
          sexVideoHasMore = false
          sexVideoLoadingMore = false
          // fix209 workA: drop stale rows from the previous
          // search — they must not pose as this query's result.
          allResults = emptyList()
          _uiState.update {
            it.copy(
              isLoading = false,
              isCatalogLoading = false,
              isUnreachable = true,
              errorKind = errorKindFor(result.failure, state),
              results = emptyList(),
              hasMoreResults = false,
            )
          }
        }
      }
      return
    }
    if (isAnimationSearch(state)) {
      when (
        val result =
          animeRepository.searchAnimationCatalog(
            query = state.query,
            selected = selectedAnimationOptions(state),
            page = 1,
            channels = state.selectedChannels,
            forceRefresh = forceRefresh,
            onPartial = { partial ->
              if (
                !silent &&
                  generation == searchGeneration &&
                  _isUnlocked.value &&
                  partial.isNotEmpty()
              ) {
                allResults = keepStrongerTitles(partial, allResults)
                animationSeenIds.clear()
                animationSeenIds.addAll(partial.map { it.id })
                _uiState.update {
                  it.copy(
                    results =
                      allResults.take(ADULT_SEARCH_PAGE_SIZE),
                    hasMoreResults = true,
                    isCatalogLoading = false,
                    isUnreachable = false,
                  )
                }
              }
            },
            onTitlesUpdated = titlePatch(generation),
          )
      ) {
        is NetworkResult.Success -> {
          if (generation != searchGeneration) return
          currentTabLoadedAtMs = System.currentTimeMillis()
          allResults =
            keepStrongerTitles(result.data.results, allResults)
          animationNextPage = 2
          animationHasMore = result.data.hasMore
          animationLoadingMore = false
          animationSeenIds.clear()
          animationSeenIds.addAll(allResults.map { it.id })
          if (allResults.size < window && animationHasMore) {
            fetchAnimationPagesUntil(
              minCount = window,
              maxPages = SEX_VIDEO_AUTO_PAGE_CAP,
              generation = generation,
            )
            if (generation != searchGeneration) return
          }
          _uiState.update {
            it.copy(
              isLoading = false,
              isCatalogLoading = false,
              results = allResults.take(window),
              hasMoreResults =
                allResults.size > window || animationHasMore,
              isUnreachable = false,
              errorKind = AdultSearchErrorKind.NONE,
            )
          }
        }
        is NetworkResult.Error -> {
          if (generation != searchGeneration) return
          if (silent && allResults.isNotEmpty()) return
          animationHasMore = false
          animationLoadingMore = false
          allResults = emptyList()
          _uiState.update {
            it.copy(
              isLoading = false,
              isCatalogLoading = false,
              isUnreachable = true,
              errorKind = errorKindFor(result.failure, state),
              results = emptyList(),
              hasMoreResults = false,
            )
          }
        }
      }
      return
    }
    when (
      val result =
        animeRepository.searchAdultCatalog(
          query = state.query,
          genres = state.selectedGenres,
          forceRefresh = forceRefresh,
          brands =
            state.selectedChannels
              .filter { it.key.startsWith("BRAND:") }
              .map { it.label }
              .toSet(),
          studios =
            state.selectedChannels
              .filter { it.key.startsWith("STUDIO:") }
              .map { it.label }
              .toSet(),
        )
    ) {
      is NetworkResult.Success -> {
        if (generation != searchGeneration) return
        currentTabLoadedAtMs = System.currentTimeMillis()
        allResults = result.data.results
        _uiState.update {
          it.copy(
            isLoading = false,
            isCatalogLoading = false,
            results = allResults.take(window),
            hasMoreResults = allResults.size > window,
            genreCounts = result.data.genreCounts,
            brandCounts = result.data.brandCounts,
            isUnreachable = false,
            errorKind = AdultSearchErrorKind.NONE,
          )
        }
        // 1.0.59: two-phase search — the Hanime rows are already on
        // screen; now the six fallback sources run in parallel and
        // their rows are APPENDED (never replace the Hanime rows).
        // Only for a name query with no genres: a blank query shows
        // the whole Hanime catalog by views (the fallback sites have
        // no whole-catalog listing), and fallback rows carry no genre
        // data. Best-effort: a fallback failure simply keeps the
        // Hanime rows. The generation guard stops a stale job from
        // appending rows to a newer search.
        // A brand (channel) filter stays Hanime-only too: the
        // fallback rows carry no brand data.
        if (state.query.isNotBlank() && state.selectedGenres.isEmpty() &&
          state.selectedChannels.isEmpty()
        ) {
          val hanimeSnapshot = allResults
          fallbackJob =
            viewModelScope.launch {
              val fresh =
                try {
                  animeRepository.searchHentaiFallbacks(
                    query = state.query,
                    hanimeResults = hanimeSnapshot,
                  )
                } catch (e: CancellationException) {
                  throw e
                } catch (_: Exception) {
                  emptyList()
                }
              if (generation != searchGeneration) return@launch
              if (fresh.isEmpty()) return@launch
              // fix236: fallback rows join by relevance band +
              // freshness, not glued after every catalog row.
              // fix258: re-ranking the whole shown list with the
              // fallback rows is CPU work; off main, and the
              // query is normalized once, not per candidate.
              val normalizedQuery =
                TitleNormalizer.normalizeSearchText(state.query)
              allResults =
                withContext(Dispatchers.Default) {
                  TitleNormalizer.rankByRelevanceThenFreshness(
                    allResults + fresh,
                    score = { anime ->
                      anime.titleCandidates.maxOfOrNull { candidate ->
                        TitleNormalizer.scoreNormalized(
                          normalizedQuery = normalizedQuery,
                          normalizedTitle =
                            TitleNormalizer
                              .normalizeSearchText(candidate),
                          rawQuery = state.query,
                          rawTitle = candidate,
                        )
                      } ?: 0.0
                    },
                    dateEpochSec = { it.publishedAtUnix },
                  )
                }
              val visible = _uiState.value.results.size
              _uiState.update {
                it.copy(
                  results = allResults.take(maxOf(visible, ADULT_SEARCH_PAGE_SIZE)),
                  hasMoreResults = allResults.size > maxOf(visible, ADULT_SEARCH_PAGE_SIZE),
                )
              }
            }
        }
      }
      is NetworkResult.Error -> {
        if (generation != searchGeneration) return
        if (silent && allResults.isNotEmpty()) return
        // fix228: the primary catalog is down, but a typed
        // query can still be answered by the six fallback
        // sources — run them with no catalog rows to dedupe
        // against. The unreachable state stays only when
        // they also come back empty. With a genre pick the
        // catalog fallback already tried the genre archives;
        // a brand pick keeps the honest error.
        if (state.query.isNotBlank() &&
          state.selectedGenres.isEmpty() &&
          state.selectedChannels.isEmpty()
        ) {
          val fresh =
            try {
              animeRepository.searchHentaiFallbacks(
                query = state.query,
                hanimeResults = emptyList(),
              )
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              emptyList()
            }
          if (generation != searchGeneration) return
          if (fresh.isNotEmpty()) {
            currentTabLoadedAtMs = System.currentTimeMillis()
            allResults = fresh
            _uiState.update {
              it.copy(
                isLoading = false,
                isCatalogLoading = false,
                results = allResults.take(window),
                hasMoreResults = allResults.size > window,
                isUnreachable = false,
                errorKind = AdultSearchErrorKind.NONE,
              )
            }
            return
          }
        }
        allResults = emptyList()
        _uiState.update {
          it.copy(
            isLoading = false,
            isCatalogLoading = false,
            isUnreachable = true,
            errorKind = errorKindFor(result.failure, state),
            results = emptyList(),
            hasMoreResults = false,
          )
        }
      }
    }
  }

  /**
   * fix209 workA: SourceUnavailable from the sex-video client
   * means every picked source/channel failed (see
   * SexVideoApiClient.searchSexVideos / searchChannelVideos);
   * anything else keeps the old unreachable/VPN wording.
   */
  private fun errorKindFor(
    failure: NetworkFailure,
    state: AdultSearchUiState,
  ): AdultSearchErrorKind =
    when {
      failure !is NetworkFailure.SourceUnavailable ->
        AdultSearchErrorKind.UNREACHABLE
      state.selectedChannels.isNotEmpty() ->
        AdultSearchErrorKind.CHANNEL_UNAVAILABLE
      state.tab == AdultSearchTab.SEX_VIDEO ->
        AdultSearchErrorKind.ALL_SOURCES_FAILED
      else -> AdultSearchErrorKind.UNREACHABLE
    }

  class Factory(
    private val animeRepository: AnimeRepository,
    private val adultPasswordStore: AdultPasswordStore,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(
      modelClass: Class<T>,
      extras: CreationExtras,
    ): T {
      if (modelClass.isAssignableFrom(AdultSearchViewModel::class.java)) {
        return AdultSearchViewModel(
          animeRepository = animeRepository,
          adultPasswordStore = adultPasswordStore,
          // fix209 workA: real SavedStateHandle — survives
          // process death via the nav back-stack entry.
          savedStateHandle = extras.createSavedStateHandle(),
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(AdultSearchViewModel::class.java)) {
        return AdultSearchViewModel(
          animeRepository = animeRepository,
          adultPasswordStore = adultPasswordStore,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }

  private companion object {
    // Same 300 ms debounce as the main search.
    const val SEARCH_DEBOUNCE_MS = 300L
    // fix212: tab snapshot staleness guard (page cache TTL).
    const val SNAPSHOT_STALE_MS = 5L * 60L * 1000L
    // 1.0.26: search page size — the visible window grows by this
    // many titles per [loadMore] call.
    const val ADULT_SEARCH_PAGE_SIZE = 20
    // 1.0.81: extra pages auto-fetched when a filtered page comes
    // back short/empty but the sources still have raw pages.
    const val SEX_VIDEO_AUTO_PAGE_CAP = 5
    // fix209 workA: SavedState keys + field separators (unit /
    // record separators never occur in labels or slugs).
    const val FIELD_SEP = "\u001F"
    const val ALIAS_SEP = "\u001E"
    const val KEY_QUERY = "adult_search_query"
    const val KEY_TAB = "adult_search_tab"
    const val KEY_GENRES = "adult_search_genres"
    const val KEY_COUNTRIES = "adult_search_countries"
    const val KEY_SOURCES = "adult_search_sources"
    const val KEY_CHANNELS = "adult_search_channels"
    const val KEY_ANIM_OPTIONS = "adult_search_anim_options"
    const val KEY_SAVED_HENTAI_GENRES = "adult_search_saved_hentai_genres"
    const val KEY_SAVED_SEX_GENRES = "adult_search_saved_sex_genres"
    const val KEY_SAVED_SEX_COUNTRIES = "adult_search_saved_sex_countries"
    const val KEY_SAVED_SEX_SOURCES = "adult_search_saved_sex_sources"
    const val KEY_SAVED_ANIM_GENRES = "adult_search_saved_anim_genres"
    const val KEY_SAVED_ANIM_OPTIONS = "adult_search_saved_anim_options"
    const val KEY_SAVED_HENTAI_CHANNELS = "adult_search_saved_hentai_channels"
    const val KEY_SAVED_SEX_CHANNELS = "adult_search_saved_sex_channels"
    const val KEY_SAVED_ANIM_CHANNELS = "adult_search_saved_anim_channels"
  }
}
