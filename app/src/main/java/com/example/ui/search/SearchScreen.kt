@file:OptIn(
  androidx.compose.animation.ExperimentalSharedTransitionApi::class,
  androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.example.ui.search

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.Anime
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.components.ScrollToTopOnCriteriaChange
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.components.AnimePosterGridCard
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.PosterGridShimmerSkeleton
import com.example.ui.home.components.diagonalGlassShimmer
import com.example.ui.home.components.formatScorePersian
import com.example.ui.home.components.liquidMorphPoster
import com.example.ui.home.components.rememberGyroscopeParallaxOffset
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianNumber
import com.example.ui.search.components.ActiveFilterChip
import com.example.ui.search.components.ActiveFilterChips
import com.example.ui.search.components.FilterSheetItem
import com.example.ui.search.components.FilterTriggerGroup
import com.example.ui.search.components.FilterTriggerIcon
import com.example.ui.search.components.GlassSearchTopBar
import com.example.ui.search.components.SearchFilterChipsRow
import com.example.ui.theme.GlassBackground
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import kotlinx.coroutines.flow.distinctUntilChanged
import com.example.ui.components.PosterImage

@Composable
fun SearchScreen(
  viewModel: SearchViewModel,
  onBackClick: () -> Unit,
  onOpenAnimeDetails: (Anime, String) -> Unit,
  // 1.0.23: the adults search entry — navigates to the locked adults
  // search screen. MainShell passes the navigation; the default keeps
  // the old call working.
  onOpenAdultSearch: () -> Unit = {},
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  // 1.0.5 (group F): live suggestions (top 8 of the current search) and
  // search history, read from their own flows (see SearchViewModel).
  val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
  val searchHistory by viewModel.searchHistory.collectAsStateWithLifecycle()

  // 1.0.5 (group F): opening a result records the query that led to it,
  // so history fills from real searches, not from half-typed prefixes.
  val openDetails: (Anime, String) -> Unit = { anime, sharedKey ->
    viewModel.recordCurrentQueryAsHistory()
    onOpenAnimeDetails(anime, sharedKey)
  }

  // 1.0.20 (Glass): live blurred poster behind search — first result's
  // cover; null (plain Glass colour) while loading, empty or errored.
  // The top bar, suggestions and chips all sit inside, over the same bg.
  GlassBackground(
    posterUrl = uiState.results.firstOrNull()?.coverImageUrl,
    modifier = modifier,
  ) {
  Column(modifier = Modifier.fillMaxSize()) {
    GlassSearchTopBar(
      query = uiState.query,
      viewMode = uiState.viewMode,
      onQueryChange = viewModel::onQueryChange,
      onClearClick = viewModel::clearQuery,
      onBackClick = onBackClick,
      onToggleViewMode = viewModel::toggleViewMode,
      activeFilterCount = uiState.activeAdvancedFilterCount,
      // 1.0.35b: the 🎛️ فیلتر pill opens the filter popup (sample 3
      // as a popup, picked by the user) instead of the 1.0.23 bottom
      // sheet. The popup's groups live here, as the top bar's trailing
      // content lambda — the popup anchors to the pill in the bar.
      onOpenFilterPopup = viewModel::openFilterPopup,
      isFilterPopupOpen = uiState.isFilterPopupOpen,
      onFilterPopupReset = viewModel::resetFilterPopup,
      onFilterPopupApply = viewModel::applyFilterPopup,
      onFilterPopupClose = viewModel::closeFilterPopup,
      filterPopupTitle = stringResource(R.string.search_filter_popup_title),
      filterPopupResultCountText =
        stringResource(
          R.string.filter_current_results_count,
          toPersianNumber(uiState.results.size) +
            (if (uiState.hasNextPage) "+" else ""),
        ),
    ) {
      // Genre + country + status + year. Genre and country are
      // client-side ANDs with the seasonYear pass-through rule (see
      // SearchViewModel.applyFilter): a query search is never wiped
      // by them — they bite on the discover lists, whose items carry
      // genres, and on the WP country branch, whose items carry
      // both. The note below says so while a query is typed.
      if (uiState.query.isNotBlank()) {
        Text(
          text = stringResource(R.string.search_filter_query_note),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
      }
      // 1.0.75: every group is a trigger (Amin's approved design);
      // opening one shows its option search beside the trigger.
      // Options and draft semantics are exactly the pre-1.0.75 ones.
      FilterTriggerGroup(
        title = stringResource(R.string.search_filter_genre),
        icon = FilterTriggerIcon.GENRE,
        selectedCount = uiState.draftGenres.size,
        stateKey = "anime_genre",
        items =
          uiState.availableGenres
            .filter { it.genreName != null }
            .map { genre ->
              val label =
                genre.customLabel
                  ?: genre.labelRes?.let { stringResource(it) }.orEmpty()
              FilterSheetItem(
                key = genre.genreName ?: "",
                label = label,
                selected = genre in uiState.draftGenres,
                onToggle = { viewModel.toggleDraftGenre(genre) },
                searchText = "$label ${genre.genreName.orEmpty()}",
              )
            },
      )
      if (uiState.availableCountries.isNotEmpty()) {
        FilterTriggerGroup(
          title = stringResource(R.string.search_filter_country),
          icon = FilterTriggerIcon.COUNTRY,
          selectedCount = uiState.draftCountries.size,
          stateKey = "anime_country",
          items =
            buildList {
              // 1.0.32: country mode — include vs "except these
              // countries". Only shown once at least one country is
              // picked: with no selection the mode changes nothing.
              if (uiState.draftCountries.isNotEmpty()) {
                add(
                  FilterSheetItem(
                    key = "country_mode_include",
                    label = stringResource(R.string.search_filter_country_only),
                    selected = !uiState.draftCountryExclude,
                    onToggle = { viewModel.setDraftCountryExclude(false) },
                    searchText =
                      stringResource(R.string.search_filter_country_only) +
                        " only include",
                  )
                )
                add(
                  FilterSheetItem(
                    key = "country_mode_except",
                    label = stringResource(R.string.search_filter_country_except),
                    selected = uiState.draftCountryExclude,
                    onToggle = { viewModel.setDraftCountryExclude(true) },
                    searchText =
                      stringResource(R.string.search_filter_country_except) +
                        " except exclude",
                  )
                )
              }
              uiState.availableCountries.forEach { country ->
                add(
                  FilterSheetItem(
                    key = country.id.toString(),
                    label = country.name,
                    selected = country in uiState.draftCountries,
                    onToggle = { viewModel.toggleDraftCountry(country) },
                    searchText = "${country.name} ${country.id}",
                  )
                )
              }
            },
        )
      }
      FilterTriggerGroup(
        title = stringResource(R.string.search_filter_status),
        icon = FilterTriggerIcon.STATUS,
        selectedCount = if (uiState.draftStatus != SearchStatusFilter.ALL) 1 else 0,
        stateKey = "anime_status",
        items =
          SearchStatusFilter.entries.map { status ->
            val label = stringResource(status.labelRes)
            FilterSheetItem(
              key = status.name,
              label = label,
              selected = status == uiState.draftStatus,
              onToggle = { viewModel.setDraftStatus(status) },
              searchText = "$label ${status.name} ${status.statusKey.orEmpty()}",
            )
          },
      )
      FilterTriggerGroup(
        title = stringResource(R.string.search_filter_year),
        icon = FilterTriggerIcon.YEAR,
        selectedCount = if (uiState.draftYear != null) 1 else 0,
        stateKey = "anime_year",
        items =
          buildList {
            add(
              FilterSheetItem(
                key = "year_all",
                label = stringResource(R.string.filter_all),
                selected = uiState.draftYear == null,
                onToggle = { viewModel.setDraftYear(null) },
                searchText = stringResource(R.string.filter_all) + " all",
              )
            )
            SearchUiState.availableYears.forEach { year ->
              add(
                FilterSheetItem(
                  key = "year_$year",
                  label = toPersianNumber(year),
                  selected = uiState.draftYear == year,
                  onToggle = { viewModel.setDraftYear(year) },
                  searchText = "${toPersianNumber(year)} $year",
                )
              )
            }
          },
      )
    }

    // 1.0.23: the adults search entry — a separate, clearly locked
    // row under the main search field. Tapping it NEVER mixes adult
    // titles into the main search: it navigates to the locked adults
    // search screen (password gate there). The gold border + lock
    // mark it as a different, restricted section.
    Surface(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 4.dp)
          .clip(RoundedCornerShape(16.dp))
          .clickable(onClick = onOpenAdultSearch)
          .testTag("search_adults_entry"),
      shape = RoundedCornerShape(16.dp),
      color = LocalMehrColors.current.goldAccent.copy(alpha = 0.08f),
      border =
        BorderStroke(
          width = 1.dp,
          color = LocalMehrColors.current.goldAccent.copy(alpha = 0.45f),
        ),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Lock,
          contentDescription = null,
          tint = LocalMehrColors.current.goldAccent,
          modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.section_adults),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = stringResource(R.string.adult_search_entry_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Icon(
          imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(20.dp),
        )
      }
    }

    // 1.0.5 (group F): while a query is typed, the top 8 live suggestions
    // sit right under the field; with an empty field the recent searches
    // take the same place. Either box replaces the other, never both.
    if (uiState.query.isNotBlank() && suggestions.isNotEmpty()) {
      SearchSuggestionsBox(
        suggestions = suggestions,
        onSuggestionClick = { anime ->
          openDetails(anime, "search_suggestion_poster_${anime.id}")
        },
        modifier = Modifier.padding(bottom = 8.dp),
      )
    } else if (uiState.query.isBlank() && searchHistory.isNotEmpty()) {
      SearchHistoryBox(
        history = searchHistory,
        onHistoryItemClick = viewModel::onHistoryItemClick,
        onRemoveItem = viewModel::removeHistoryItem,
        onClearAll = viewModel::clearSearchHistory,
        modifier = Modifier.padding(bottom = 8.dp),
      )
    }

    SearchFilterChipsRow(
      selectedFilter = uiState.selectedFilter,
      onSelectFilter = viewModel::selectFilter,
      modifier = Modifier.padding(bottom = 8.dp),
    )

    // 1.0.23: the applied filters as removable chips under the search
    // bar (tapping X removes one filter). The genre/country/status/
    // year groups live in the filter popup now — the inline advanced
    // filters panel is gone (see SearchAdvancedFiltersPanel, unused
    // since this version).
    if (
      uiState.selectedGenres.isNotEmpty() ||
        uiState.selectedCountries.isNotEmpty() ||
        uiState.selectedStatus != SearchStatusFilter.ALL ||
        uiState.selectedYear != null
    ) {
      ActiveFilterChips(
        chips =
          buildList {
            uiState.selectedGenres.sortedBy { it.genreName }.forEach { genre ->
              add(
                ActiveFilterChip(
                  key = "genre_${genre.genreName}",
                  label =
                    genre.customLabel
                      ?: genre.labelRes?.let { stringResource(it) }.orEmpty(),
                  onRemove = { viewModel.removeGenre(genre) },
                ),
              )
            }
            // 1.0.32: in "except" mode the country chips below are
            // exclusions — this leading chip says so, and tapping its
            // X flips back to include mode (countries stay picked).
            if (uiState.countryExclude && uiState.selectedCountries.isNotEmpty()) {
              add(
                ActiveFilterChip(
                  key = "country_exclude_mode",
                  label = stringResource(R.string.search_filter_country_except),
                  onRemove = { viewModel.setCountryExclude(false) },
                ),
              )
            }
            uiState.selectedCountries.sortedBy { it.id }.forEach { country ->
              add(
                ActiveFilterChip(
                  key = "country_${country.id}",
                  label = country.name,
                  onRemove = { viewModel.removeCountry(country) },
                ),
              )
            }
            if (uiState.selectedStatus != SearchStatusFilter.ALL) {
              add(
                ActiveFilterChip(
                  key = "status_${uiState.selectedStatus.name}",
                  label = stringResource(uiState.selectedStatus.labelRes),
                  onRemove = viewModel::removeStatus,
                ),
              )
            }
            uiState.selectedYear?.let { year ->
              add(
                ActiveFilterChip(
                  key = "year_$year",
                  label = toPersianNumber(year),
                  onRemove = viewModel::removeYear,
                ),
              )
            }
          },
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
      )
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
      val headerTitle =
        if (uiState.query.isBlank()) {
          when (uiState.activePreset) {
            com.example.ui.navigation.SearchPreset.LATEST ->
              stringResource(R.string.search_preset_latest)
            com.example.ui.navigation.SearchPreset.TOP_RATED ->
              stringResource(R.string.search_preset_top_rated)
            com.example.ui.navigation.SearchPreset.WEEKLY_RELEASE ->
              stringResource(R.string.search_preset_weekly)
            com.example.ui.navigation.SearchPreset.AIRING ->
              stringResource(R.string.search_preset_airing)
            com.example.ui.navigation.SearchPreset.COMPLETED ->
              stringResource(R.string.search_preset_completed)
            com.example.ui.navigation.SearchPreset.GENRE ->
              stringResource(
                R.string.search_preset_genre,
                uiState.activeGenreLabel.ifBlank { uiState.activeGenre },
              )
            com.example.ui.navigation.SearchPreset.TRENDING ->
              stringResource(R.string.search_trending_suggestion_title)
          }
        } else {
          stringResource(R.string.search_results_count, toPersianNumber(uiState.results.size))
        }

      val listState = rememberStableLazyListState("search_results_scroll")
      val parallaxOffset = rememberGyroscopeParallaxOffset()
      // fix257: grid rows chunked once per result list, not on
      // every recomposition of the LazyColumn content.
      val gridRows = remember(uiState.results) { uiState.results.chunked(3) }

      // The scroll watcher is keyed only on listState: keying it on result
      // size / paging flags restarted it on every page load. Live state is
      // read from the ViewModel inside the collector instead of a stale
      // composition capture.
      LaunchedEffect(listState) {
        snapshotFlow {
          val layoutInfo = listState.layoutInfo
          val totalItems = layoutInfo.totalItemsCount
          val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
          lastVisible to totalItems
        }
          .distinctUntilChanged()
          .collect { (lastVisible, totalItems) ->
            val state = viewModel.uiState.value
            if (
              totalItems > 0 &&
                lastVisible >= totalItems - 3 &&
                state.hasNextPage &&
                !state.isLoading &&
                !state.isLoadingMore
            ) {
              viewModel.loadNextPage()
            }
          }
      }

      // Scroll back to the top only when the committed search actually
      // changes. Returning from details recreates this composition with
      // the same query/filters and must keep the restored position.
      ScrollToTopOnCriteriaChange(
        listState = listState,
        criteria =
          listOf(
            uiState.query,
            uiState.selectedFilter,
            uiState.selectedStatus,
            uiState.selectedYear,
            uiState.selectedGenres,
            uiState.selectedCountries,
            uiState.countryExclude,
            uiState.activePreset,
            uiState.activeGenre,
          ),
      )

      PullToRefreshBox(
        isRefreshing = uiState.isLoading && uiState.results.isNotEmpty(),
        onRefresh = viewModel::retry,
        modifier = Modifier.fillMaxSize(),
      ) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("search_results_list"),
          contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
          verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
          when {
            uiState.isLoading && uiState.results.isEmpty() -> {
              item(key = "search_lottie_loading") { MehrLottieLoadingBadge() }
              item(key = "search_shimmer_1") { PosterGridShimmerSkeleton(rows = 3) }
            }

            uiState.errorMessage != null && uiState.results.isEmpty() -> {
              item(key = "search_error") {
                SearchErrorCard(
                  message = uiState.errorMessage.orEmpty(),
                  onRetry = viewModel::retry,
                )
              }
            }

            uiState.results.isEmpty() -> {
              item(key = "search_empty") {
                // The preset itself (e.g. a genre) cannot be cleared from here:
                // resetting the chips would still show the same empty preset,
                // so for a genre preset the honest action is to go back.
                val isGenrePreset =
                  uiState.activePreset == com.example.ui.navigation.SearchPreset.GENRE
                MehrLottieEmptyState(
                  title = stringResource(R.string.search_empty_title),
                  subtitle = stringResource(R.string.search_empty_subtitle),
                  ctaLabel =
                    stringResource(
                      if (isGenrePreset) R.string.cd_back
                      else R.string.search_filter_reset
                    ),
                  onCtaClick = {
                    if (isGenrePreset) {
                      onBackClick()
                    } else {
                      viewModel.clearQuery()
                      viewModel.selectFilter(SearchFilterChip.ALL)
                      viewModel.resetAllFilters()
                    }
                  },
                )
              }
            }

            else -> {
              // A failed refresh keeps the previous results: surface the error
              // as a compact inline row instead of wiping the list.
              if (uiState.errorMessage != null) {
                item(key = "search_inline_error") {
                  SearchInlineErrorRow(
                    message = uiState.errorMessage.orEmpty(),
                    onRetry = viewModel::retry,
                  )
                }
              }
              item(key = "search_results_header") {
                HomeSectionHeader(
                  title = headerTitle,
                  showSeeAll = false,
                )
              }

              if (uiState.viewMode == SearchViewMode.GRID) {
                val rows = gridRows
                itemsIndexed(
                  items = rows,
                  key = { _, row -> "search_grid_" + row.joinToString("_") { it.id.toString() } },
                ) { _, rowItems ->
                  Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    rowItems.forEach { anime ->
                      val sharedKey = "search_grid_poster_${anime.id}"
                      AnimePosterGridCard(
                        anime = anime,
                        showEpisodeBadge = false,
                        sharedKey = sharedKey,
                        sharedTransitionScope = sharedTransitionScope,
                        animatedVisibilityScope = animatedVisibilityScope,
                        parallaxOffset = parallaxOffset,
                        onClick = { openDetails(anime, sharedKey) },
                        modifier = Modifier.weight(1f),
                      )
                    }
                    repeat(3 - rowItems.size) {
                      Spacer(modifier = Modifier.weight(1f))
                    }
                  }
                }
              } else {
                itemsIndexed(
                  items = uiState.results,
                  key = { _, anime -> "search_list_${anime.id}" },
                ) { _, anime ->
                  val sharedKey = "search_list_poster_${anime.id}"
                  SearchAnimeListCard(
                    anime = anime,
                    sharedKey = sharedKey,
                    sharedTransitionScope = sharedTransitionScope,
                    animatedVisibilityScope = animatedVisibilityScope,
                    onClick = { openDetails(anime, sharedKey) },
                  )
                }
              }

              if (uiState.isLoadingMore) {
                item(key = "search_loading_more") {
                  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    MehrLottieLoadingBadge()
                    Box(
                      modifier =
                        Modifier.fillMaxWidth()
                          .padding(horizontal = 16.dp)
                          .height(72.dp)
                          .clip(RoundedCornerShape(16.dp))
                          .diagonalGlassShimmer()
                    )
                  }
                }
              }
            }
          }
        }
      }
    }


  }
  }
}
/**
 * Search suggestions box, showing at most 8
 * rows (capped in the ViewModel), each with the poster, title, format,
 * year and status. Tapping a row opens details directly, without scrolling
 * the results grid. The box scrolls internally past 400 dp so it can never
 * push the filter chips off screen on a small phone.
 */
@Composable
private fun SearchSuggestionsBox(
  suggestions: List<Anime>,
  onSuggestionClick: (Anime) -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  val posterPlaceholder = rememberPosterPlaceholderPainter()
  Surface(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .testTag("search_suggestions_box")
        // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
        .glassBackdropBlur(shape = RoundedCornerShape(20.dp)),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .heightIn(max = 400.dp)
          .verticalScroll(rememberScrollState())
          .padding(vertical = 6.dp),
    ) {
      Text(
        text = stringResource(R.string.search_suggestions_title),
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
      )
      suggestions.forEach { anime ->
        Row(
          modifier =
            Modifier.fillMaxWidth()
              .minimumInteractiveComponentSize()
              .clip(RoundedCornerShape(14.dp))
              .clickable { onSuggestionClick(anime) }
              .padding(horizontal = 14.dp, vertical = 6.dp)
              .testTag("search_suggestion_${anime.id}"),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          PosterImage(
            candidates = anime.posterCandidates,
            contentDescription = anime.displayTitle,
            contentScale = ContentScale.Crop,
            placeholder = posterPlaceholder,
            modifier =
              Modifier.size(width = 44.dp, height = 66.dp)
                .clip(RoundedCornerShape(10.dp)),
          )
          Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
          ) {
            Text(
              text = anime.displayTitle,
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            val meta =
              buildList {
                add(stringResource(anime.format.labelRes))
                anime.seasonYear?.let { add(toPersianNumber(it)) }
                add(stringResource(anime.status.labelRes))
              }.joinToString(" • ")
            Text(
              text = meta,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
    }
  }
}

/**
 * 1.0.5 (group F) — recent searches, shown in the suggestions box's place
 * while the field is empty. Tapping a row re-runs that search; the X
 * deletes one entry, "clear all" deletes the whole history.
 */
@Composable
private fun SearchHistoryBox(
  history: List<String>,
  onHistoryItemClick: (String) -> Unit,
  onRemoveItem: (String) -> Unit,
  onClearAll: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .testTag("search_history_box")
        // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
        .glassBackdropBlur(shape = RoundedCornerShape(20.dp)),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.search_history_title),
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
          onClick = onClearAll,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("search_history_clear_all"),
        ) {
          Text(
            text = stringResource(R.string.search_history_clear_all),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }
      history.forEachIndexed { index, query ->
        Row(
          modifier =
            Modifier.fillMaxWidth()
              .minimumInteractiveComponentSize()
              .clip(RoundedCornerShape(14.dp))
              .clickable { onHistoryItemClick(query) }
              .padding(horizontal = 14.dp, vertical = 4.dp)
              .testTag("search_history_item_$index"),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.Rounded.History,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = query,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          IconButton(
            onClick = { onRemoveItem(query) },
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("search_history_remove_$index"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Close,
              contentDescription = stringResource(R.string.search_history_remove_one),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(18.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SearchInlineErrorRow(
  message: String,
  onRetry: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp)
        // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
        .glassBackdropBlur(shape = RoundedCornerShape(16.dp)),
    shape = RoundedCornerShape(16.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f).padding(end = 8.dp),
      )
      TextButton(
        onClick = onRetry,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("search_inline_retry"),
      ) {
        Text(
          text = stringResource(R.string.action_retry),
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.error,
        )
      }
    }
  }
}

@Composable
private fun SearchAnimeListCard(
  anime: Anime,
  sharedKey: String,
  sharedTransitionScope: SharedTransitionScope?,
  animatedVisibilityScope: AnimatedVisibilityScope?,
  onClick: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  val cardShape = RoundedCornerShape(20.dp)
  val posterPlaceholder = rememberPosterPlaceholderPainter()

  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp)
        .height(132.dp)
        .minimumInteractiveComponentSize()
        .clip(cardShape)
        .clickable(onClick = onClick)
        .testTag("search_list_card_${anime.id}"),
        // 1.0.20 (performance): NO backdrop blur here — this card
        // scrolls in a list, and a Haze blur pass per visible row per
        // scroll frame is real jank. The translucent glassSurface
        // fill below is the light approximation: still glassy, no
        // live blur.
    shape = cardShape,
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.4f)),
  ) {
    Row(
      modifier = Modifier.fillMaxSize().padding(10.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      PosterImage(
        candidates = anime.posterCandidates,
        contentDescription = anime.displayTitle,
        contentScale = ContentScale.Crop,
        placeholder = posterPlaceholder,
        modifier =
          Modifier.fillMaxHeight()
            .aspectRatio(2f / 3f, matchHeightConstraintsFirst = true)
            .liquidMorphPoster(
              sharedKey = sharedKey,
              sharedTransitionScope = sharedTransitionScope,
              animatedVisibilityScope = animatedVisibilityScope,
            )
            .clip(RoundedCornerShape(14.dp)),
      )

      Column(
        modifier = Modifier.weight(1f).fillMaxHeight(),
        verticalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = anime.displayTitle,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          val episodeUnit = stringResource(R.string.episode_prefix)
          val formatLabel = stringResource(anime.format.labelRes)
          val meta =
            buildList {
              add(formatLabel)
              anime.seasonYear?.let { add(toPersianNumber(it)) }
              anime.episodesCount?.let { add("${toPersianNumber(it)} $episodeUnit") }
            }.joinToString(" • ")
          Text(
            text = meta,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = anime.genres.take(2).joinToString("، "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )

          anime.averageScore?.let { score ->
            Surface(
              shape = RoundedCornerShape(100.dp),
              color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
            ) {
              Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Star,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(12.dp),
                )
                Text(
                  text = formatScorePersian(score),
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                  color = MaterialTheme.colorScheme.primary,
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SearchErrorCard(
  message: String,
  onRetry: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    shape = RoundedCornerShape(24.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(22.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = stringResource(R.string.home_error_title),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.error,
      )
      Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      Button(
        onClick = onRetry,
        shape = RoundedCornerShape(100.dp),
        modifier = Modifier.minimumInteractiveComponentSize().testTag("search_retry_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Refresh,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(text = stringResource(R.string.action_retry))
      }
    }
  }
}
