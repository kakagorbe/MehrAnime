package com.example.ui.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.AnimexApiClient
import com.example.data.remote.streaming.toDomainAnime
import com.example.domain.model.Anime
import com.example.domain.model.AnimeStatus
import com.example.domain.model.PagedAnimeResult
import com.example.domain.repository.AnimeRepository
import com.example.ui.home.AnimeCountryOption
import com.example.ui.home.AnimeGenreOption
import com.example.ui.search.SearchFilterChip
import com.example.ui.search.SearchViewMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class BrowseViewModel(
  private val animeRepository: AnimeRepository,
  // 1.0.10: the source genre list (DESIGN §3/§4). Optional on purpose —
  // MainShell passes the shared AnimexApiClient when it wires this
  // ViewModel; without it the static genre list stays and browse still
  // works, just with the built-in names instead of the live catalogue.
  private val animexApiClient: AnimexApiClient? = null,
) : ViewModel() {

  private val _uiState = MutableStateFlow(BrowseUiState())
  val uiState: StateFlow<BrowseUiState> = _uiState.asStateFlow()

  private var rawFetchedItems: List<Anime> = emptyList()
  private var loadJob: Job? = null
  private var nextPageJob: Job? = null
  private var genresJob: Job? = null
  private var countriesJob: Job? = null

  init {
    loadFirstPage(forceRefresh = false)
    loadGenres()
    loadCountries()
  }

  /**
   * 1.0.10: the genre chips come from the source catalogue
   * (`AnimexApiClient.fetchGenres()` — Persian names). On success the
   * static list is replaced; on failure it stays, so browse never
   * breaks when the genre endpoint is down. A genre the user picked
   * from the old list that the catalogue does not carry is dropped
   * (and the list reloads once) instead of filtering on a name the
   * server would never match.
   */
  fun loadGenres() {
    val client = animexApiClient ?: return
    genresJob?.cancel()
    genresJob =
      viewModelScope.launch {
        when (val result = client.fetchGenres()) {
          is NetworkResult.Success -> {
            val fetchedNames = result.data.filter { it.isNotBlank() }.distinct().sorted()
            if (fetchedNames.isEmpty()) return@launch
            val options =
              listOf(AnimeGenreOption(genreName = null, labelRes = R.string.genre_all)) +
                fetchedNames.map { name ->
                  AnimeGenreOption(genreName = name, customLabel = name)
                }
            val fetchedSet = fetchedNames.toSet()
            var pruned = false
            _uiState.update { state ->
              val keptGenres = state.selectedGenres.filter { it.genreName == null || it.genreName in fetchedSet }.toSet()
              val keptExcluded = state.excludedGenres.filter { it.genreName == null || it.genreName in fetchedSet }.toSet()
              pruned = keptGenres != state.selectedGenres || keptExcluded != state.excludedGenres
              state.copy(
                availableGenres = options,
                selectedGenres = keptGenres,
                excludedGenres = keptExcluded,
                // 1.0.79: prune the sheet draft the same way.
                draftGenres = state.draftGenres.filter { it.genreName == null || it.genreName in fetchedSet }.toSet(),
                draftExcludedGenres = state.draftExcludedGenres.filter { it.genreName == null || it.genreName in fetchedSet }.toSet(),
              )
            }
            if (pruned) loadFirstPage(forceRefresh = false)
          }
          is NetworkResult.Error -> {
            // Keep the static list: a failed genre fetch must not
            // empty the chips or block browsing.
          }
        }
      }
  }

  /** 1.0.15: country filter — multi-select since 1.0.32. Tapping a
   * country toggles it; tapping "All" clears the set. Every change
   * reloads page 1. A no-op tap does not reload. */
  fun toggleCountry(country: AnimeCountryOption?) {
    val current = _uiState.value.selectedCountries
    val newCountries =
      if (country == null) emptySet()
      else if (country in current) current - country
      else current + country
    if (newCountries == current) return
    _uiState.update { it.copy(selectedCountries = newCountries) }
    loadFirstPage(forceRefresh = false)
  }

  /**
   * 1.0.32: flip the country mode (include <-> "except"). The
   * countries stay picked; the list reloads page 1. A no-op does
   * not reload.
   */
  fun setCountryExclude(exclude: Boolean) {
    if (_uiState.value.countryExclude == exclude) return
    _uiState.update { it.copy(countryExclude = exclude) }
    loadFirstPage(forceRefresh = false)
  }

  /**
   * 1.0.15: the country chips come from the source taxonomy
   * ([AnimexApiClient.fetchCountries] — the animex WordPress `country`
   * terms, Persian names, most-used first). On failure the list stays
   * empty and the country row stays hidden, so browse never breaks
   * when the endpoint is down. A country the user picked that the
   * catalogue does not carry is dropped (and the list reloads once)
   * instead of filtering on a name the server would never match.
   */
  fun loadCountries() {
    val client = animexApiClient ?: return
    countriesJob?.cancel()
    countriesJob =
      viewModelScope.launch {
        when (val result = client.fetchCountries()) {
          is NetworkResult.Success -> {
            val options = result.data.map { AnimeCountryOption(id = it.id, name = it.name) }
            if (options.isEmpty()) return@launch
            val fetchedIds = options.map { it.id }.toSet()
            var pruned = false
            _uiState.update { state ->
              val kept =
                state.selectedCountries.filter { it.id in fetchedIds }.toSet()
              pruned = kept != state.selectedCountries
              state.copy(
                availableCountries = options,
                selectedCountries = kept,
              )
            }
            if (pruned) loadFirstPage(forceRefresh = false)
          }
          is NetworkResult.Error -> {
            // Keep the empty list: a failed country fetch must not
            // empty the chips or block browsing.
          }
        }
      }
  }

  fun selectSort(sort: BrowseSortOption) {
    if (_uiState.value.selectedSort == sort) return
    _uiState.update { it.copy(selectedSort = sort) }
    loadFirstPage(forceRefresh = false)
  }

  fun selectFilter(filter: SearchFilterChip) {
    if (_uiState.value.selectedFilter == filter) return
    _uiState.update { it.copy(selectedFilter = filter) }
    loadFirstPage(forceRefresh = false)
  }

  /**
   * 1.0.2 — multi-select genres. Tapping a genre toggles it in the set;
   * tapping it again removes it; tapping "All" (genreName == null)
   * clears the whole set. Every change reloads page 1, so the list always
   * reflects the current selection. A no-op tap (tapping "All" when
   * nothing is selected) does not reload.
   */
  fun toggleGenre(genre: AnimeGenreOption, forceRefresh: Boolean = false) {
    val current = _uiState.value.selectedGenres
    val newGenres =
      if (genre.genreName == null) emptySet()
      else if (genre in current) current - genre
      else current + genre
    if (newGenres == current && !forceRefresh) return
    _uiState.update {
      it.copy(
        selectedGenres = newGenres,
        // 1.0.5 (group F): a genre cannot be both included and excluded —
        // including it drops it from the exclusion set.
        excludedGenres =
          if (genre.genreName != null && genre !in current) it.excludedGenres - genre
          else it.excludedGenres,
      )
    }
    loadFirstPage(forceRefresh = forceRefresh)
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

  // 1.0.10: format / season filters are gone — the sources have no
  // equivalent (see BrowseModels.kt), so the panel no longer offers
  // them. Year and the status chip are the filters that survive.

  fun selectYear(year: Int?) {
    if (_uiState.value.selectedYear == year) return
    _uiState.update { it.copy(selectedYear = year) }
    loadFirstPage(forceRefresh = false)
  }

  fun toggleExcludedGenre(genre: AnimeGenreOption, forceRefresh: Boolean = false) {
    // The "All" chip clears the exclusion set; a genre toggles in/out.
    // A genre cannot be both included and excluded: excluding it also
    // drops it from the included set, and vice versa (see toggleGenre).
    if (genre.genreName == null) {
      if (_uiState.value.excludedGenres.isEmpty() && !forceRefresh) return
      _uiState.update { it.copy(excludedGenres = emptySet()) }
    } else {
      val current = _uiState.value.excludedGenres
      val newExcluded = if (genre in current) current - genre else current + genre
      if (newExcluded == current && !forceRefresh) return
      _uiState.update {
        it.copy(
          excludedGenres = newExcluded,
          selectedGenres = it.selectedGenres - genre,
        )
      }
    }
    loadFirstPage(forceRefresh = forceRefresh)
  }

  /**
   * 1.0.79: open the filter sheet, seeding the draft from the
   * applied filters. The sheet closes only via
   * [applyFilterSheet]; picks are draft until then.
   */
  fun openFilterSheet() {
    _uiState.update {
      it.copy(
        isFilterSheetOpen = true,
        draftGenres = it.selectedGenres,
        draftCountries = it.selectedCountries,
        draftCountryExclude = it.countryExclude,
        draftYear = it.selectedYear,
        draftExcludedGenres = it.excludedGenres,
      )
    }
  }

  /** Draft genre toggle — same set semantics as [toggleGenre],
   * no reload until Apply. */
  fun toggleDraftGenre(genre: AnimeGenreOption) {
    _uiState.update { state ->
      val current = state.draftGenres
      val newGenres =
        if (genre.genreName == null) emptySet()
        else if (genre in current) current - genre
        else current + genre
      state.copy(
        draftGenres = newGenres,
        draftExcludedGenres =
          if (genre.genreName != null && genre !in current) {
            state.draftExcludedGenres - genre
          } else {
            state.draftExcludedGenres
          },
      )
    }
  }

  /** Draft country toggle — "All" (null) clears the set. */
  fun toggleDraftCountry(country: AnimeCountryOption?) {
    _uiState.update { state ->
      val current = state.draftCountries
      state.copy(
        draftCountries =
          if (country == null) emptySet()
          else if (country in current) current - country
          else current + country
      )
    }
  }

  fun setDraftCountryExclude(exclude: Boolean) {
    _uiState.update { it.copy(draftCountryExclude = exclude) }
  }

  fun selectDraftYear(year: Int?) {
    _uiState.update { it.copy(draftYear = year) }
  }

  /** Draft excluded-genre toggle — excluding drops the genre
   * from the draft included set, and vice versa. */
  fun toggleDraftExcludedGenre(genre: AnimeGenreOption) {
    _uiState.update { state ->
      if (genre.genreName == null) {
        state.copy(draftExcludedGenres = emptySet())
      } else {
        val current = state.draftExcludedGenres
        val newExcluded =
          if (genre in current) current - genre else current + genre
        state.copy(
          draftExcludedGenres = newExcluded,
          draftGenres = state.draftGenres - genre,
        )
      }
    }
  }

  /**
   * X — deliberate cancel: close the sheet WITHOUT applying the
   * draft. The applied filters stay; the draft is reseeded from
   * them on the next open.
   */
  fun closeFilterSheet() {
    _uiState.update { it.copy(isFilterSheetOpen = false) }
  }

  /** «پاکسازی فیلتر» — clear the whole draft; sheet stays open. */
  fun resetFilterSheet() {
    _uiState.update {
      it.copy(
        draftGenres = emptySet(),
        draftCountries = emptySet(),
        draftCountryExclude = false,
        draftYear = null,
        draftExcludedGenres = emptySet(),
      )
    }
  }

  /** «اعمال فیلتر» — commit the draft, close, reload page 1. */
  fun applyFilterSheet() {
    _uiState.update {
      it.copy(
        isFilterSheetOpen = false,
        selectedGenres = it.draftGenres,
        selectedCountries = it.draftCountries,
        countryExclude = it.draftCountryExclude,
        selectedYear = it.draftYear,
        excludedGenres = it.draftExcludedGenres,
      )
    }
    loadFirstPage(forceRefresh = false)
  }

  /**
   * 1.0.6: a real reset — every browse filter goes back to its default in
   * one state update, then a single page-1 load. Genres, the status chip
   * and the sort used to survive a "reset" (only format / season / year /
   * exclusions were cleared), so the button's label ("بازنشانی فیلترها")
   * promised more than it did.
   * 1.0.10: format / season no longer exist to reset (removed above).
   */
  fun resetBrowseFilters() {
    nextPageJob?.cancel()
    _uiState.update {
      it.copy(
        selectedGenres = emptySet(),
        selectedFilter = SearchFilterChip.ALL,
        selectedSort = BrowseSortOption.POPULARITY_DESC,
        selectedYear = null,
        selectedCountries = emptySet(),
        countryExclude = false,
        excludedGenres = emptySet(),
      )
    }
    loadFirstPage(forceRefresh = false)
  }

  fun retry() {
    loadFirstPage(forceRefresh = true)
  }

  private fun loadFirstPage(forceRefresh: Boolean) {
    loadJob?.cancel()
    nextPageJob?.cancel()
    loadJob =
      viewModelScope.launch {
        val state = _uiState.value
        _uiState.update { it.copy(isLoading = true, errorMessage = null, currentPage = 1) }

        val result =
          fetchPage(
            sort = state.selectedSort,
            filter = state.selectedFilter,
            genres = state.selectedGenres,
            excludedGenres = state.excludedGenres,
            seasonYear = state.selectedYear,
            page = 1,
            forceRefresh = forceRefresh,
            countryIds = state.selectedCountries.map { it.id },
            countryExclude = state.countryExclude,
          )

        when (result) {
          is NetworkResult.Success -> {
            rawFetchedItems = result.data.items.distinctBy { it.id }
            val filtered =
              applyClientFilter(
                rawFetchedItems,
                _uiState.value.selectedFilter,
                _uiState.value.selectedGenres,
                _uiState.value.excludedGenres,
              )
            _uiState.update {
              it.copy(
                isLoading = false,
                items = filtered,
                currentPage = result.data.currentPage,
                hasNextPage = result.data.hasNextPage,
                errorMessage = null,
              )
            }
          }
          is NetworkResult.Error -> {
            // Keep the previous items on error: only the message is set.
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

  fun loadNextPage() {
    val state = _uiState.value
    if (state.isLoading || state.isLoadingMore || !state.hasNextPage) return

    val nextPage = state.currentPage + 1
    // Capture the sort/filter/genres the fetch starts with; if any changed
    // while the page was in flight, the result is stale and must be dropped.
    val capturedSort = state.selectedSort
    val capturedFilter = state.selectedFilter
    val capturedGenres = state.selectedGenres
    val capturedExcludedGenres = state.excludedGenres
    val capturedYear = state.selectedYear
    val capturedCountries = state.selectedCountries
    val capturedCountryExclude = state.countryExclude
    nextPageJob?.cancel()
    nextPageJob =
      viewModelScope.launch {
        _uiState.update { it.copy(isLoadingMore = true) }
        val result =
          fetchPage(
            sort = capturedSort,
            filter = capturedFilter,
            genres = capturedGenres,
            excludedGenres = capturedExcludedGenres,
            seasonYear = capturedYear,
            page = nextPage,
            forceRefresh = false,
            countryIds = capturedCountries.map { it.id },
            countryExclude = capturedCountryExclude,
          )

        val current = _uiState.value
        val stillCurrent =
          current.selectedSort == capturedSort &&
            current.selectedFilter == capturedFilter &&
            current.selectedGenres == capturedGenres &&
            current.excludedGenres == capturedExcludedGenres &&
            current.selectedYear == capturedYear &&
            current.selectedCountries == capturedCountries &&
            current.countryExclude == capturedCountryExclude
        if (!stillCurrent) {
          _uiState.update { it.copy(isLoadingMore = false) }
          return@launch
        }

        when (result) {
          is NetworkResult.Success -> {
            rawFetchedItems = (rawFetchedItems + result.data.items).distinctBy { it.id }
            val filtered =
              applyClientFilter(
                rawFetchedItems,
                _uiState.value.selectedFilter,
                _uiState.value.selectedGenres,
                _uiState.value.excludedGenres,
              )
            _uiState.update {
              it.copy(
                isLoadingMore = false,
                items = filtered,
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

  private suspend fun fetchPage(
    sort: BrowseSortOption,
    filter: SearchFilterChip,
    genres: Set<AnimeGenreOption>,
    excludedGenres: Set<AnimeGenreOption> = emptySet(),
    seasonYear: Int?,
    page: Int,
    forceRefresh: Boolean,
    countryIds: List<Int> = emptyList(),
    countryExclude: Boolean = false,
  ): NetworkResult<com.example.domain.model.PagedAnimeResult> {
    // 1.0.10: CURRENT_SEASON is a status now — the sources have no
    // season concept, so it means "currently airing" (RELEASING).
    // No season or year-from-date is computed any more.
    val status =
      when (filter) {
        SearchFilterChip.CURRENT_SEASON,
        SearchFilterChip.AIRING -> "RELEASING"
        SearchFilterChip.COMPLETED -> "FINISHED"
        else -> null
      }
    val genreNames = genres.mapNotNull { it.genreName }.distinct()

    // 1.0.15: a country selection switches browse to the WordPress
    // `anime?country=` endpoint (same site, same post ids — see
    // AnimexApiClient.fetchAnimeByCountry). Genre/status stay
    // client-side (applyClientFilter); sort is newest-first there,
    // since WP has no score sort. When the client is unavailable the
    // country is ignored and the normal path runs instead.
    // 1.0.32: multi-country is a parallel per-country union and
    // exclude mode is one `?country_exclude=` call (both verified
    // live against the WP API).
    val countryClient = animexApiClient
    if (countryIds.isNotEmpty() && countryClient != null) {
      val excludedNames =
        excludedGenres.mapNotNull { it.genreName }.distinct()
      // 1.0.81: genre/excluded/status/year picks go through the
      // filtered taxonomy scan — filtering one 20-item country
      // page client-side emptied valid combinations, and year
      // was not applied on this branch at all. A bare country
      // selection keeps the plain paged union.
      val result =
        if (
          genreNames.isNotEmpty() ||
            excludedNames.isNotEmpty() ||
            status != null ||
            seasonYear != null
        ) {
          countryClient.fetchAnimeByCountriesFiltered(
            countryIds = countryIds,
            countryExclude = countryExclude,
            includedGenres = genreNames,
            excludedGenres = excludedNames,
            status = status,
            year = seasonYear,
            page = page,
          )
        } else if (countryExclude) {
          countryClient.fetchAnimeExcludingCountries(countryIds = countryIds, page = page)
        } else {
          countryClient.fetchAnimeByCountries(countryIds = countryIds, page = page)
        }
      return when (result) {
        is NetworkResult.Success ->
          NetworkResult.Success(
            PagedAnimeResult(
              items = result.data.items.map { it.toDomainAnime() },
              currentPage = page,
              lastPage = result.data.totalPages,
              hasNextPage = result.data.hasNextPage,
            )
          )
        is NetworkResult.Error -> result
      }
    }

    // 1.0.81: ALL selected genres and exclusions go to the
    // repository, which builds the real intersection across the
    // catalogue (the source itself takes a single genre=).
    // Before, only the first genre reached the server and the
    // rest re-filtered one 20-item page, emptying valid pairs.
    return animeRepository.browseAnime(
      sort = listOf(sort.sortKey),
      status = status,
      seasonYear = seasonYear,
      genres = genreNames,
      genreNotIn = excludedGenres.mapNotNull { it.genreName }.distinct(),
      page = page,
      forceRefresh = forceRefresh,
    )
  }

  private fun applyClientFilter(
    items: List<Anime>,
    filter: SearchFilterChip,
    includedGenres: Set<AnimeGenreOption> = emptySet(),
    excludedGenres: Set<AnimeGenreOption> = emptySet(),
  ): List<Anime> {
    // 1.0.10: included genres are a real AND — an item must carry ALL
    // selected genres. The server only filtered on the first one, so
    // this runs on the fetched page; a page can come back shorter than
    // the server's 20 when genres bite, and hasNextPage still pages on,
    // so nothing is lost, just spread over more pages.
    val includedNames =
      includedGenres.mapNotNull { it.genreName }.toSet()
    val withIncluded =
      if (includedNames.isEmpty()) items
      else items.filter { anime -> includedNames.all { it in anime.genres } }
    // Excluded genres drop an item when ANY of its source genres is
    // excluded. Runs before the status filter, on the same fetched page.
    val excludedNames =
      excludedGenres.mapNotNull { it.genreName }.toSet()
    val withoutExcluded =
      if (excludedNames.isEmpty()) withIncluded
      else withIncluded.filter { anime -> anime.genres.none { it in excludedNames } }
    return when (filter) {
      SearchFilterChip.ALL -> withoutExcluded
      SearchFilterChip.CURRENT_SEASON,
      SearchFilterChip.AIRING -> withoutExcluded.filter { it.status == AnimeStatus.RELEASING }
      SearchFilterChip.COMPLETED -> withoutExcluded.filter { it.status == AnimeStatus.FINISHED }
    }
  }

  class Factory(
    private val animeRepository: AnimeRepository,
    // 1.0.10: optional — MainShell passes the shared AnimexApiClient
    // for the live genre list; null keeps the static list.
    private val animexApiClient: AnimexApiClient? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(BrowseViewModel::class.java)) {
        return BrowseViewModel(animeRepository, animexApiClient) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
