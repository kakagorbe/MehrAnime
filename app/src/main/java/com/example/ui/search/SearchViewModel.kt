package com.example.ui.search

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.toDomainAnime
import com.example.domain.model.Anime
import com.example.domain.model.AnimeStatus
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.LibraryRepository
import com.example.ui.home.AnimeCountryOption
import com.example.ui.home.AnimeGenreOption
import com.example.ui.navigation.SearchPreset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// 1.0.5 (group F): search-history DataStore. Same pattern as
// SettingsDataStore (preferencesDataStore delegate on Context, corrupt-read
// fallback to empty) — a separate file so history never touches settings.
private val Context.searchHistoryDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "mehr_anime_search_history")

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class SearchViewModel(
  private val animeRepository: AnimeRepository,
  // 1.0.2: the Persian-title mapping below was removed. The data layer now
  // matches a query against ALL titles itself (english / romaji / native /
  // synonyms + the user's Persian title mappings) and falls back to the
  // untouched server page if its client-side matcher would empty a page,
  // so the raw query is passed through unchanged. Re-mapping the query to
  // a single stored English/Romaji title here would narrow the search back
  // to that one title. The parameter is kept so the Factory signature (and
  // the MainShell call site, owned by the coordinator) does not change.
  @Suppress("unused")
  private val libraryRepository: LibraryRepository,
  private val initialPreset: SearchPreset = SearchPreset.TRENDING,
  private val initialGenre: String = "",
  private val initialGenreLabel: String = "",
  // 1.0.5 (group F): search history store. Optional on purpose — MainShell
  // passes SearchHistoryDataStore(appContext) for persistence; without it
  // history still works for the session (in-memory store below), so this
  // ViewModel compiles and runs with the old Factory call unchanged.
  searchHistoryStore: SearchHistoryStore? = null,
  // 1.0.23: the shared Animex client for the filter sheet (live genre
  // list + WP country list + the WP country fetch branch). Optional on
  // purpose — MainShell passes the shared client; without it the genre
  // list stays static, the country group stays hidden, and the country
  // branch falls back to the normal discover path.
  private val animexApiClient: AnimexApiClient? = null,
) : ViewModel() {

  // 1.0.5 (group F): live suggestions (top 8 of the current results) and
  // search history. Kept as separate flows on purpose — SearchUiState
  // lives in SearchModels.kt (owned by another group), so no new fields
  // are added there; the Screen reads these two flows directly.
  private val _suggestions = MutableStateFlow<List<Anime>>(emptyList())
  val suggestions: StateFlow<List<Anime>> = _suggestions.asStateFlow()
  private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
  val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

  private val historyStore: SearchHistoryStore =
    searchHistoryStore ?: InMemorySearchHistoryStore()

  private val _uiState =
    MutableStateFlow(
      SearchUiState(
        activePreset = initialPreset,
        activeGenre = initialGenre,
        activeGenreLabel = initialGenreLabel,
      )
    )
  val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

  private data class FilterCriteria(
    val chip: SearchFilterChip = SearchFilterChip.ALL,
    val status: SearchStatusFilter = SearchStatusFilter.ALL,
    val year: Int? = null,
    // 1.0.23: countries are server-side criteria (the WP country branch
    // in fetchPageForState), so they live here and refetch on change.
    val countries: Set<AnimeCountryOption> = emptySet(),
    // 1.0.81: genres are criteria too. They used to be client-side
    // only, so applying two genres merely re-filtered the small
    // preset list already on screen and emptied valid pairs whose
    // intersection was not in it (Amin's vc81 bug). Now a genre
    // change refetches through the real intersection browse.
    val genres: Set<AnimeGenreOption> = emptySet(),
    // 1.0.32: exclude mode — the same countries, excluded server-side
    // (`?country_exclude=`). Part of the criteria: flipping it refetches.
    val countryExclude: Boolean = false,
  )

  private val searchQueryFlow = MutableStateFlow("")
  private val criteriaFlow = MutableStateFlow(FilterCriteria())
  private val retryTriggerFlow = MutableStateFlow(0)

  private var rawFetchedItems: List<Anime> = emptyList()
  // fix256: the debounced-search collector, tracked so
  // typing can cancel the in-flight list load immediately
  // (see onQueryChange) instead of after the debounce.
  private var searchObserverJob: Job? = null
  private var nextPageJob: Job? = null
  private var genresJob: Job? = null
  private var countriesJob: Job? = null

  init {
    observeDebouncedSearch()
    observeSearchHistory()
    observeSettledQueryForHistory()
    loadGenres()
    loadCountries()
  }

  // 1.0.5 (group F): history is whatever the store holds, most recent first.
  private fun observeSearchHistory() {
    viewModelScope.launch {
      historyStore.historyFlow.collect { _searchHistory.value = it }
    }
  }

  /**
   * 1.0.5 (group F): records a query once it has "settled" — the user
   * stopped typing for 1 s AND the search for that exact text finished
   * without an error. The 1 s settle (longer than the 300 ms search
   * debounce) is what keeps half-typed prefixes ("nar", "naru") out of
   * the history; only queries that actually returned results are kept.
   * Taps record immediately too, via [recordCurrentQueryAsHistory].
   */
  private fun observeSettledQueryForHistory() {
    viewModelScope.launch {
      searchQueryFlow
        .debounce(1000L)
        .distinctUntilChanged()
        .collect { query ->
          val trimmed = query.trim()
          if (trimmed.length < 2) return@collect
          val state = _uiState.value
          if (
            state.query == query &&
              !state.isLoading &&
              state.errorMessage == null
          ) {
            historyStore.record(trimmed)
          }
        }
    }
  }

  /** 1.0.5 (group F): record the current query (tap on a suggestion/result). */
  fun recordCurrentQueryAsHistory() {
    val trimmed = _uiState.value.query.trim()
    if (trimmed.length < 2) return
    viewModelScope.launch { historyStore.record(trimmed) }
  }

  /** 1.0.5 (group F): re-run a history entry (recording moves it to the top). */
  fun onHistoryItemClick(query: String) {
    onQueryChange(query)
  }

  /** 1.0.5 (group F): delete one history entry. */
  fun removeHistoryItem(query: String) {
    viewModelScope.launch { historyStore.remove(query) }
  }

  /** 1.0.5 (group F): delete the whole search history. */
  fun clearSearchHistory() {
    viewModelScope.launch { historyStore.clearAll() }
  }

  private fun observeDebouncedSearch() {
    searchObserverJob =
      viewModelScope.launch {
      combine(
          searchQueryFlow.debounce(300L).distinctUntilChanged(),
          criteriaFlow,
          retryTriggerFlow,
        ) { query, criteria, _ ->
          query to criteria
        }
        .flatMapLatest { (rawQuery, criteria) ->
          flow {
            _uiState.update {
              it.copy(
                isLoading = true,
                errorMessage = null,
                currentPage = 1,
              )
            }
            // 1.0.5 (group F): suggestions belong to the query being
            // fetched — drop the previous query's rows while loading so a
            // stale row can never be tapped for the new text.
            _suggestions.value = emptyList()

            val networkResult =
              fetchPageForState(
                query = rawQuery.trim(),
                criteria = criteria,
                page = 1,
              )

            emit(criteria to networkResult)
          }
        }
        .collect { (criteria, result) ->
          when (result) {
            is NetworkResult.Success -> {
              // Page 1 replaces the list; drop duplicate ids so Lazy lists
              // can never see the same Anime.id twice.
              rawFetchedItems = result.data.items.distinctBy { it.id }
              // 1.0.23: genre/country apply here too (pass-through rule —
              // query hits carry neither, so a query search is never
              // wiped by them).
              val filtered =
                applyFilter(
                  rawFetchedItems,
                  criteria.chip,
                  currentGenreFilterNames(),
                  currentCountryFilterNames(),
                  criteria.countryExclude,
                )
              // 1.0.5 (group F): live suggestions are the top rows of this
              // same debounced search — no second network call per
              // keystroke; the search itself is already debounced at
              // 300 ms. The Screen only shows them while a query is typed.
              _suggestions.value = filtered.take(SUGGESTION_MAX_ROWS)
              _uiState.update {
                it.copy(
                  isLoading = false,
                  results = filtered,
                  currentPage = result.data.currentPage,
                  hasNextPage = result.data.hasNextPage,
                  errorMessage = null,
                )
              }
            }
            is NetworkResult.Error -> {
              // Keep the previous results on error: only the message is set.
              // When this was the initial load there is nothing to keep, so
              // the error state still shows.
              _uiState.update {
                it.copy(
                  isLoading = false,
                  errorMessage = result.failure.persianMessage,
                )
              }
            }
          }
        }
    }
  }

  fun onQueryChange(newQuery: String) {
    if (newQuery == _uiState.value.query) return
    nextPageJob?.cancel()
    _uiState.update { it.copy(query = newQuery) }
    searchQueryFlow.value = newQuery
    // fix256: typing preempts the list load at the first
    // keystroke. flatMapLatest alone only cancelled the
    // preset-list fetch once the 300 ms debounce emitted,
    // so the list kept loading (and competing for the
    // network) while the user typed. Restarting the
    // collector cancels that fetch now; the fresh collector
    // replays the latest criteria and emits the typed query
    // after the same debounce.
    searchObserverJob?.cancel()
    observeDebouncedSearch()
  }

  fun clearQuery() {
    onQueryChange("")
  }

  fun selectFilter(filter: SearchFilterChip) {
    if (_uiState.value.selectedFilter == filter) return
    nextPageJob?.cancel()
    _uiState.update { it.copy(selectedFilter = filter) }
    criteriaFlow.update { it.copy(chip = filter) }
  }

  // 1.0.10: the format filter is gone (no source equivalent — see
  // SearchModels.kt), so there is no selectFormat any more. Status +
  // year are the only advanced filters, and both are honoured by the
  // source calls below. 1.0.23: status/year moved into the filter
  // sheet (sample A, picked by the user) — selectStatus,
  // selectYear and toggleAdvancedFilters are gone; the sheet's draft
  // API (openFilterPopup / setDraftStatus / setDraftYear /
  // applyFilterPopup) replaces them.

  /**
   * 1.0.35b: open the filter popup (sample 3 as a popup, picked by
   * the user). Draft selections are seeded from the applied ones, so
   * Cancel/dismiss discards unapplied changes and the popup reopens
   * on the applied state.
   */
  fun openFilterPopup() {
    _uiState.update {
      it.copy(
        isFilterPopupOpen = true,
        draftGenres = it.selectedGenres,
        draftCountries = it.selectedCountries,
        draftCountryExclude = it.countryExclude,
        draftStatus = it.selectedStatus,
        draftYear = it.selectedYear,
      )
    }
  }

  /** 1.0.35b: close the popup without applying (draft is discarded). */
  fun closeFilterPopup() {
    _uiState.update { it.copy(isFilterPopupOpen = false) }
  }

  /** 1.0.23: toggle one genre in the popup draft (multi-select). */
  fun toggleDraftGenre(genre: AnimeGenreOption) {
    if (genre.genreName == null) return
    _uiState.update {
      it.copy(
        draftGenres =
          if (genre in it.draftGenres) it.draftGenres - genre
          else it.draftGenres + genre,
      )
    }
  }

  /** 1.0.23: toggle one country in the popup draft (multi-select). */
  fun toggleDraftCountry(country: AnimeCountryOption) {
    _uiState.update {
      it.copy(
        draftCountries =
          if (country in it.draftCountries) it.draftCountries - country
          else it.draftCountries + country,
      )
    }
  }

  /** 1.0.32: country mode inside the popup draft — include vs "except". */
  fun setDraftCountryExclude(exclude: Boolean) {
    _uiState.update { it.copy(draftCountryExclude = exclude) }
  }

  /** 1.0.23: status inside the popup draft (single-select). */
  fun setDraftStatus(status: SearchStatusFilter) {
    _uiState.update { it.copy(draftStatus = status) }
  }

  /** 1.0.23: year inside the popup draft (single-select; null = all). */
  fun setDraftYear(year: Int?) {
    _uiState.update { it.copy(draftYear = year) }
  }

  /**
   * 1.0.23: Apply — copy the draft to the applied sets and close the
   * popup. Status/year/country/genres are all criteria, so any
   * change refetches through criteriaFlow (1.0.81: genres joined
   * the criteria — re-filtering the on-screen preset list emptied
   * valid multi-genre pairs).
   */
  fun applyFilterPopup() {
    nextPageJob?.cancel()
    val draft = _uiState.value
    _uiState.update {
      it.copy(
        isFilterPopupOpen = false,
        selectedGenres = it.draftGenres,
        selectedCountries = it.draftCountries,
        countryExclude = it.draftCountryExclude,
        selectedStatus = it.draftStatus,
        selectedYear = it.draftYear,
      )
    }
    criteriaFlow.update {
      it.copy(
        status = draft.draftStatus,
        year = draft.draftYear,
        countries = draft.draftCountries,
        countryExclude = draft.draftCountryExclude,
        genres = draft.draftGenres,
      )
    }
    recomputeResultsFromRaw()
  }

  /** 1.0.35b: Reset — clear the popup draft only (Apply still needed). */
  fun resetFilterPopup() {
    _uiState.update {
      it.copy(
        draftGenres = emptySet(),
        draftCountries = emptySet(),
        draftCountryExclude = false,
        draftStatus = SearchStatusFilter.ALL,
        draftYear = null,
      )
    }
  }

  /** 1.0.23: remove one applied genre chip (tapping its X). */
  fun removeGenre(genre: AnimeGenreOption) {
    if (genre !in _uiState.value.selectedGenres) return
    val remaining = _uiState.value.selectedGenres - genre
    _uiState.update { it.copy(selectedGenres = remaining) }
    criteriaFlow.update { it.copy(genres = remaining) }
    recomputeResultsFromRaw()
  }

  /**
   * 1.0.32: flip the applied country mode (include <-> "except") from
   * the mode chip's X. The countries stay selected; the list refetches
   * through the criteria flow.
   */
  fun setCountryExclude(exclude: Boolean) {
    if (_uiState.value.countryExclude == exclude) return
    _uiState.update { it.copy(countryExclude = exclude) }
    criteriaFlow.update { it.copy(countryExclude = exclude) }
    recomputeResultsFromRaw()
  }

  /**
   * 1.0.23: remove one applied country chip (tapping its X). The
   * country branch is server-side, so the criteria flow is updated
   * too and the list refetches.
   */
  fun removeCountry(country: AnimeCountryOption) {
    if (country !in _uiState.value.selectedCountries) return
    val remaining = _uiState.value.selectedCountries - country
    _uiState.update { it.copy(selectedCountries = remaining) }
    criteriaFlow.update { it.copy(countries = remaining) }
    recomputeResultsFromRaw()
  }

  /**
   * 1.0.23: remove the applied status chip (tapping its X). Status
   * is server-side, so the criteria flow is updated too and the
   * list refetches.
   */
  fun removeStatus() {
    if (_uiState.value.selectedStatus == SearchStatusFilter.ALL) return
    _uiState.update { it.copy(selectedStatus = SearchStatusFilter.ALL) }
    criteriaFlow.update { it.copy(status = SearchStatusFilter.ALL) }
    recomputeResultsFromRaw()
  }

  /**
   * 1.0.23: remove the applied year chip (tapping its X). Year is
   * server-side, so the criteria flow is updated too and the list
   * refetches.
   */
  fun removeYear() {
    if (_uiState.value.selectedYear == null) return
    _uiState.update { it.copy(selectedYear = null) }
    criteriaFlow.update { it.copy(year = null) }
    recomputeResultsFromRaw()
  }

  /**
   * 1.0.23: clear ALL applied filters (genre + country + status +
   * year). Replaces the old resetAdvancedFilters (the inline panel
   * is gone). Used by the empty-state CTA.
   */
  fun resetAllFilters() {
    nextPageJob?.cancel()
    _uiState.update {
      it.copy(
        selectedStatus = SearchStatusFilter.ALL,
        selectedYear = null,
        selectedGenres = emptySet(),
        selectedCountries = emptySet(),
        countryExclude = false,
      )
    }
    criteriaFlow.update {
      it.copy(
        status = SearchStatusFilter.ALL,
        year = null,
        countries = emptySet(),
        countryExclude = false,
        genres = emptySet(),
      )
    }
    recomputeResultsFromRaw()
  }

  /**
   * 1.0.23: the genre filter names that currently apply, client-side:
   * the selected sheet genres plus the preset genre (GENRE preset,
   * e.g. tapped from Browse) — the preset genre must stay applied
   * even on the WP country branch, where the server never sees it.
   */
  private fun currentGenreFilterNames(): Set<String> {
    val selected =
      _uiState.value.selectedGenres.mapNotNull { it.genreName }.toSet()
    val presetGenre =
      initialGenre.takeIf { initialPreset == SearchPreset.GENRE && it.isNotBlank() }
    return if (presetGenre != null) selected + presetGenre else selected
  }

  /** 1.0.23: the country filter names that currently apply. */
  private fun currentCountryFilterNames(): Set<String> =
    _uiState.value.selectedCountries.map { it.name }.toSet()

  /** 1.0.32: whether the country filter currently excludes. */
  private fun currentCountryExclude(): Boolean = _uiState.value.countryExclude

  /** 1.0.23: re-run the client-side filter on the fetched page. */
  private fun recomputeResultsFromRaw() {
    val state = _uiState.value
    _uiState.update {
      it.copy(
        results =
          applyFilter(
            rawFetchedItems,
            state.selectedFilter,
            currentGenreFilterNames(),
            currentCountryFilterNames(),
            currentCountryExclude(),
          ),
      )
    }
  }

  /**
   * 1.0.23: live genre list for the filter sheet — same source as
   * Browse (Animex `/wp-json/app/v1/genres`), with the static list
   * kept as the fallback when the fetch fails. The "All" option
   * (genreName == null) is kept first for consistency with Browse;
   * the sheet hides it (multi-select + Apply/Reset has no use for
   * it). A fetch that prunes a selected genre recomputes the list.
   */
  private fun loadGenres() {
    val client = animexApiClient ?: return
    genresJob?.cancel()
    genresJob =
      viewModelScope.launch {
        when (val result = client.fetchGenres()) {
          is NetworkResult.Success -> {
            val fetchedNames =
              result.data.filter { it.isNotBlank() }.distinct().sorted()
            if (fetchedNames.isEmpty()) return@launch
            val options =
              fetchedNames.map { name ->
                AnimeGenreOption(genreName = name, customLabel = name)
              }
            val fetchedSet = fetchedNames.toSet()
            var pruned = false
            _uiState.update { state ->
              val keptSelected =
                state.selectedGenres
                  .filter { it.genreName == null || it.genreName in fetchedSet }
                  .toSet()
              val keptDraft =
                state.draftGenres
                  .filter { it.genreName == null || it.genreName in fetchedSet }
                  .toSet()
              pruned =
                keptSelected != state.selectedGenres ||
                  keptDraft != state.draftGenres
              state.copy(
                availableGenres =
                  listOf(
                    AnimeGenreOption(
                      genreName = null,
                      labelRes = R.string.genre_all,
                    ),
                  ) + options,
                selectedGenres = keptSelected,
                draftGenres = keptDraft,
              )
            }
            if (pruned) recomputeResultsFromRaw()
          }
          is NetworkResult.Error -> {
            // Keep the static list (defaultGenres) — the sheet still works.
          }
        }
      }
  }

  /**
   * 1.0.23: country list for the filter sheet — the animex WP country
   * taxonomy, same source as Browse. There is no static fallback, so
   * when the fetch fails the list stays empty and the country group
   * stays hidden in the sheet. A fetch that prunes a selected
   * country updates the criteria flow so the list refetches.
   */
  private fun loadCountries() {
    val client = animexApiClient ?: return
    countriesJob?.cancel()
    countriesJob =
      viewModelScope.launch {
        when (val result = client.fetchCountries()) {
          is NetworkResult.Success -> {
            val options =
              result.data.map { AnimeCountryOption(id = it.id, name = it.name) }
            if (options.isEmpty()) return@launch
            val fetchedIds = options.map { it.id }.toSet()
            var pruned = false
            _uiState.update { state ->
              val keptSelected =
                state.selectedCountries.filter { it.id in fetchedIds }.toSet()
              val keptDraft =
                state.draftCountries.filter { it.id in fetchedIds }.toSet()
              pruned =
                keptSelected != state.selectedCountries ||
                  keptDraft != state.draftCountries
              state.copy(
                availableCountries = options,
                selectedCountries = keptSelected,
                draftCountries = keptDraft,
              )
            }
            if (pruned) {
              criteriaFlow.update {
                it.copy(countries = _uiState.value.selectedCountries)
              }
            }
          }
          is NetworkResult.Error -> {
            // Keep the empty list — the country group stays hidden.
          }
        }
      }
  }

  fun toggleViewMode() {
    _uiState.update {
      it.copy(
        viewMode =
          if (it.viewMode == SearchViewMode.GRID) SearchViewMode.LIST
          else SearchViewMode.GRID
      )
    }
  }

  fun retry() {
    nextPageJob?.cancel()
    retryTriggerFlow.update { it + 1 }
  }

  fun loadNextPage() {
    val state = _uiState.value
    if (state.isLoading || state.isLoadingMore || !state.hasNextPage) return

    val nextPage = state.currentPage + 1
    // Capture the query + criteria the fetch starts with; if either changed
    // while the page was in flight, the result is stale and must be dropped.
    val capturedQuery = state.query
    val capturedCriteria =
      FilterCriteria(
        chip = state.selectedFilter,
        status = state.selectedStatus,
        year = state.selectedYear,
        countries = state.selectedCountries,
        countryExclude = state.countryExclude,
        genres = state.selectedGenres,
      )
    // 1.0.23: genres are client-side only (not in FilterCriteria) —
    // capture them separately for the same staleness check.
    val capturedGenres = currentGenreFilterNames()
    nextPageJob?.cancel()
    nextPageJob =
      viewModelScope.launch {
        _uiState.update { it.copy(isLoadingMore = true) }
        val result =
          fetchPageForState(
            query = capturedQuery.trim(),
            criteria = capturedCriteria,
            page = nextPage,
          )

        // Drop the result if the query or any criterion changed meanwhile.
        val current = _uiState.value
        val stillCurrent =
          current.query == capturedQuery &&
            current.selectedFilter == capturedCriteria.chip &&
            current.selectedStatus == capturedCriteria.status &&
            current.selectedYear == capturedCriteria.year &&
            current.selectedCountries == capturedCriteria.countries &&
            current.countryExclude == capturedCriteria.countryExclude &&
            currentGenreFilterNames() == capturedGenres
        if (!stillCurrent) {
          _uiState.update { it.copy(isLoadingMore = false) }
          return@launch
        }

        when (result) {
          is NetworkResult.Success -> {
            rawFetchedItems = (rawFetchedItems + result.data.items).distinctBy { it.id }
            val filtered =
              applyFilter(
                rawFetchedItems,
                _uiState.value.selectedFilter,
                currentGenreFilterNames(),
                currentCountryFilterNames(),
                currentCountryExclude(),
              )
            _uiState.update {
              it.copy(
                isLoadingMore = false,
                results = filtered,
                currentPage = result.data.currentPage,
                hasNextPage = result.data.hasNextPage,
              )
            }
          }
          is NetworkResult.Error -> {
            _uiState.update { it.copy(isLoadingMore = false) }
          }
        }
      }
  }

  /**
   * 1.0.23: genre + country are client-side ANDs on top of the chip
   * filter, with the seasonYear pass-through rule: an item that
   * carries no data for a field passes that field through instead of
   * being dropped for data it never had. Verified in the impl: query
   * search hits carry NO genres and NO country, so a genre/country
   * selection never wipes a query search; it bites on the discover
   * lists (items carry genres) and on the WP country branch (items
   * carry both). Genre is ALL-of (an item must carry every selected
   * genre); country is ANY-of (one of the selected countries) — or,
   * in 1.0.32 exclude mode, NONE-of (none of the selected countries).
   */
  private fun applyFilter(
    items: List<Anime>,
    filter: SearchFilterChip,
    genreNames: Set<String> = emptySet(),
    countryNames: Set<String> = emptySet(),
    countryExclude: Boolean = false,
  ): List<Anime> {
    val withGenres =
      if (genreNames.isEmpty()) items
      else {
        items.filter { anime ->
          anime.genres.isEmpty() || genreNames.all { it in anime.genres }
        }
      }
    val withCountries =
      if (countryNames.isEmpty()) withGenres
      else if (countryExclude) {
        withGenres.filter { anime ->
          anime.countryOfOrigin == null || anime.countryOfOrigin !in countryNames
        }
      } else {
        withGenres.filter { anime ->
          anime.countryOfOrigin == null || anime.countryOfOrigin in countryNames
        }
      }
    return when (filter) {
      SearchFilterChip.ALL -> withCountries
      SearchFilterChip.CURRENT_SEASON,
      SearchFilterChip.AIRING ->
        withCountries.filter { it.status == AnimeStatus.RELEASING }
      SearchFilterChip.COMPLETED ->
        withCountries.filter { it.status == AnimeStatus.FINISHED }
    }
  }

  // 1.0.10: the source home feeds, cached across pages of one preset
  // load. The repo itself caches successful feeds for 5 minutes, so
  // this is only about not re-slicing the same lists twice in a row.
  private var cachedHomeFeeds: AnimeRepository.SourceHomeFeeds? = null

  /**
   * 1.0.10: one page of a preset (discover) list, sliced from the
   * source home feeds. The feeds carry the whole list — there is no
   * server paging for presets — so page 1 returns the list and any
   * later page is empty with hasNextPage = false.
   */
  private suspend fun fetchPresetPage(
    preset: SearchPreset,
    page: Int,
  ): NetworkResult<com.example.domain.model.PagedAnimeResult> {
    val feeds =
      cachedHomeFeeds
        ?: when (val result = animeRepository.getSourceHomeFeeds()) {
          is NetworkResult.Success -> {
            cachedHomeFeeds = result.data
            result.data
          }
          is NetworkResult.Error -> return NetworkResult.Error(result.failure)
        }
    val items =
      if (page <= 1) {
        when (preset) {
          SearchPreset.TRENDING -> feeds.trending
          SearchPreset.LATEST -> feeds.latest
          SearchPreset.TOP_RATED -> feeds.topRated
          SearchPreset.WEEKLY_RELEASE -> feeds.weekly
          SearchPreset.AIRING -> feeds.airing
          SearchPreset.COMPLETED -> feeds.completed
          // GENRE never reaches here (it goes through browseAnime below).
          SearchPreset.GENRE -> emptyList()
        }
      } else {
        emptyList()
      }
    return NetworkResult.Success(
      com.example.domain.model.PagedAnimeResult(
        items = items,
        currentPage = page,
        lastPage = 1,
        hasNextPage = false,
      )
    )
  }

  private suspend fun fetchPageForState(
    query: String,
    criteria: FilterCriteria,
    page: Int,
  ): NetworkResult<com.example.domain.model.PagedAnimeResult> {
    val genreFilter = initialGenre.takeIf { initialPreset == SearchPreset.GENRE && it.isNotBlank() }
    // 1.0.10: CURRENT_SEASON is a status now — the sources have no
    // season concept, so it means "currently airing" (RELEASING).
    val chipStatus =
      when (criteria.chip) {
        SearchFilterChip.CURRENT_SEASON,
        SearchFilterChip.AIRING -> "RELEASING"
        SearchFilterChip.COMPLETED -> "FINISHED"
        else -> null
      }
    val effectiveStatus = criteria.status.statusKey ?: chipStatus
    val effectiveYear = criteria.year
    val hasServerFilters = effectiveStatus != null || effectiveYear != null

    // 1.0.81: every selected genre (sheet picks + GENRE preset)
    // goes to the browse/country calls below, which build the
    // real intersection. Before, only the preset genre reached
    // the server and sheet genres re-filtered one small page.
    val genreNames =
      (criteria.genres.mapNotNull { it.genreName } +
          listOfNotNull(genreFilter))
        .distinct()
    return when {
      query.isNotBlank() ->
        // 1.0.10: source search (Filmjoo + Animex + Bolbol, merged by
        // the repo). Format is not passed: no source can filter on it.
        // fix215: every selected genre goes with the query — the
        // repo enriches genre-less hits and applies the AND, so
        // genre+keyword is a real intersection (country stays
        // client-side only, applyFilter's pass-through rule).
        animeRepository.searchAnime(
          query = query,
          genre = genreFilter,
          genres = genreNames,
          status = effectiveStatus,
          seasonYear = effectiveYear,
          page = page,
        )
      criteria.countries.isNotEmpty() ->
        // 1.0.23: country filter (empty query) — the animex WP
        // country endpoint. 1.0.81: with genres/status/year picked
        // it goes through the filtered taxonomy scan, so the
        // combination returns its real intersection instead of
        // filtering one 20-item page. Without a wired client,
        // fall back to the normal discover path.
        fetchCountryPage(
          countries = criteria.countries,
          countryExclude = criteria.countryExclude,
          page = page,
          genreNames = genreNames,
          status = effectiveStatus,
          year = effectiveYear,
        )
      genreNames.isNotEmpty() || hasServerFilters -> {
        val sort =
          when (initialPreset) {
            SearchPreset.TOP_RATED -> listOf("SCORE_DESC")
            SearchPreset.LATEST -> listOf("START_DATE_DESC")
            else -> listOf("POPULARITY_DESC")
          }
        animeRepository.browseAnime(
          sort = sort,
          status = effectiveStatus,
          seasonYear = effectiveYear,
          genres = genreNames,
          page = page,
        )
      }
      else -> fetchPresetPage(initialPreset, page)
    }
  }

  /**
   * 1.0.23: one page from the animex WP country endpoint.
   * 1.0.32: multi-country is a parallel per-country union
   * ([AnimexApiClient.fetchAnimeByCountries] — the WP API takes one
   * `country=` id per call, verified live), and exclude mode is one
   * server call ([AnimexApiClient.fetchAnimeExcludingCountries],
   * `?country_exclude=`, verified live). [toDomainAnime] fills genres
   * + countryOfOrigin from the WP post, so the client-side filter
   * can still see them (it re-applies the same rule on the union).
   */
  private suspend fun fetchCountryPage(
    countries: Set<AnimeCountryOption>,
    countryExclude: Boolean,
    page: Int,
    genreNames: List<String> = emptyList(),
    status: String? = null,
    year: Int? = null,
  ): NetworkResult<com.example.domain.model.PagedAnimeResult> {
    val client = animexApiClient ?: return fetchPresetPage(initialPreset, page)
    val countryIds = countries.map { it.id }
    // 1.0.81: any genre/status/year pick needs the filtered scan;
    // a bare country selection keeps the plain paged union.
    val result =
      if (genreNames.isNotEmpty() || status != null || year != null) {
        client.fetchAnimeByCountriesFiltered(
          countryIds = countryIds,
          countryExclude = countryExclude,
          includedGenres = genreNames,
          excludedGenres = emptyList(),
          status = status,
          year = year,
          page = page,
        )
      } else if (countryExclude) {
        client.fetchAnimeExcludingCountries(countryIds = countryIds, page = page)
      } else {
        client.fetchAnimeByCountries(countryIds = countryIds, page = page)
      }
    return when (result) {
      is NetworkResult.Success ->
        NetworkResult.Success(
          com.example.domain.model.PagedAnimeResult(
            items = result.data.items.map { it.toDomainAnime() },
            currentPage = page,
            lastPage = result.data.totalPages,
            hasNextPage = result.data.hasNextPage,
          ),
        )
      // fix228: the Animex country endpoint errored (host down) —
      // the same country/genre/status/year rule over the Bolbol
      // catalog instead of an error page. Only reached on Error,
      // so the healthy country path is unchanged.
      is NetworkResult.Error ->
        animeRepository.browseCountryFallback(
          countries = countries.map { it.name },
          countryExclude = countryExclude,
          genres = genreNames,
          status = status,
          seasonYear = year,
          page = page,
        )
    }
  }

  class Factory(
    private val animeRepository: AnimeRepository,
    private val libraryRepository: LibraryRepository,
    private val initialPreset: SearchPreset = SearchPreset.TRENDING,
    private val initialGenre: String = "",
    private val initialGenreLabel: String = "",
    // 1.0.5 (group F): optional — MainShell passes
    // SearchHistoryDataStore(appContext); null keeps the old call working
    // with session-only history.
    private val searchHistoryStore: SearchHistoryStore? = null,
    // 1.0.23: optional — MainShell passes the shared Animex client for
    // the filter sheet; null keeps the old call working (static genre
    // list, no country group, no WP country branch).
    private val animexApiClient: AnimexApiClient? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(SearchViewModel::class.java)) {
        return SearchViewModel(
          animeRepository = animeRepository,
          libraryRepository = libraryRepository,
          initialPreset = initialPreset,
          initialGenre = initialGenre,
          initialGenreLabel = initialGenreLabel,
          searchHistoryStore = searchHistoryStore,
          animexApiClient = animexApiClient,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }

  private companion object {
    // 1.0.5 (group F): live-suggestion rows under the search field
    // (research §3.4: at most 8, like the Miruro-style suggestions).
    const val SUGGESTION_MAX_ROWS = 8
  }
}

/**
 * 1.0.5 (group F) — search-history storage. The ViewModel only talks to
 * this interface: [SearchHistoryDataStore] persists to DataStore when
 * MainShell wires it, [InMemorySearchHistoryStore] keeps history for the
 * session when nothing is wired. Most recent first, max 10 entries.
 */
interface SearchHistoryStore {
  val historyFlow: Flow<List<String>>
  suspend fun record(query: String)
  suspend fun remove(query: String)
  suspend fun clearAll()
}

/**
 * DataStore-backed history. One file, one key, no migration: the
 * queries are stored as ONE delimited string (most recent first), NOT
 * a string set — DataStore sets do not preserve order, so a set would
 * scramble "most recent first" after every restart. The separator is
 * U+001F (unit separator), which never appears in a typed query.
 * A corrupt/odd read falls back to empty instead of crashing (same
 * rule as SettingsDataStore).
 *
 * NOTE (wiring, coordinator): MainShell must pass
 * `SearchHistoryDataStore(appContext)` to `SearchViewModel.Factory`; the
 * class lives in this file so the wiring is a single import + argument.
 * It can move to data/local/ later without changing the interface.
 */
class SearchHistoryDataStore(private val context: Context) : SearchHistoryStore {

  override val historyFlow: Flow<List<String>> =
    context.searchHistoryDataStore.data
      .catch { emit(emptyPreferences()) }
      .map { prefs -> parseStored(prefs[Keys.RECENT_QUERIES]) }

  override suspend fun record(query: String) {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return
    context.searchHistoryDataStore.edit { prefs ->
      val current = parseStored(prefs[Keys.RECENT_QUERIES]).toMutableList()
      current.remove(trimmed)
      current.add(0, trimmed)
      prefs[Keys.RECENT_QUERIES] = current.take(MAX_HISTORY_ITEMS).joinToString(SEPARATOR)
    }
  }

  override suspend fun remove(query: String) {
    context.searchHistoryDataStore.edit { prefs ->
      val current = parseStored(prefs[Keys.RECENT_QUERIES]).toMutableList()
      if (current.remove(query)) {
        prefs[Keys.RECENT_QUERIES] = current.joinToString(SEPARATOR)
      }
    }
  }

  override suspend fun clearAll() {
    context.searchHistoryDataStore.edit { prefs ->
      prefs.remove(Keys.RECENT_QUERIES)
    }
  }

  private fun parseStored(stored: String?): List<String> =
    stored?.split(SEPARATOR)?.filter { it.isNotEmpty() } ?: emptyList()

  private object Keys {
    val RECENT_QUERIES = stringPreferencesKey("recent_queries")
  }

  companion object {
    const val MAX_HISTORY_ITEMS = 10
    // Unit separator — never typed in a search query.
    private const val SEPARATOR = "\u001F"
  }
}

/** Session-only history: same ordering and cap, no disk writes. */
class InMemorySearchHistoryStore : SearchHistoryStore {
  private val _history = MutableStateFlow<List<String>>(emptyList())
  override val historyFlow: Flow<List<String>> = _history.asStateFlow()

  override suspend fun record(query: String) {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return
    _history.update { current ->
      (listOf(trimmed) + current.filter { it != trimmed })
        .take(SearchHistoryDataStore.MAX_HISTORY_ITEMS)
    }
  }

  override suspend fun remove(query: String) {
    _history.update { it - query }
  }

  override suspend fun clearAll() {
    _history.value = emptyList()
  }
}
