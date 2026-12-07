@file:OptIn(
  androidx.compose.animation.ExperimentalSharedTransitionApi::class,
  androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.example.ui.browse

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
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
import coil.compose.AsyncImage
import com.example.R
import com.example.domain.model.Anime
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.home.AnimeCountryOption
import com.example.ui.home.AnimeGenreOption
import com.example.ui.home.components.AnimePosterGridCard
import com.example.ui.home.components.PosterGridShimmerSkeleton
import com.example.ui.home.components.diagonalGlassShimmer
import com.example.ui.home.components.formatScorePersian
import com.example.ui.home.components.liquidMorphPoster
import com.example.ui.home.components.rememberGyroscopeParallaxOffset
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianNumber
import com.example.ui.search.SearchUiState
import com.example.ui.search.SearchViewMode
import com.example.ui.search.components.ActiveFilterChip
import com.example.ui.search.components.ActiveFilterChips
import com.example.ui.search.components.FilterSheetItem
import com.example.ui.search.components.FilterTriggerGroup
import com.example.ui.search.components.FilterTriggerIcon
import com.example.ui.search.components.SearchFilterChipsRow
import com.example.ui.theme.GlassBackground
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun BrowseScreen(
  viewModel: BrowseViewModel,
  onNavigateToSearch: () -> Unit,
  onOpenAnimeDetails: (Anime, String) -> Unit,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val mehrColors = LocalMehrColors.current

  // 1.0.20 (Glass): live blurred poster behind browse — first item's
  // cover; null (plain Glass colour) while loading, empty or errored.
  GlassBackground(
    posterUrl = uiState.items.firstOrNull()?.coverImageUrl,
    modifier = modifier,
  ) {
  Column(modifier = modifier.fillMaxSize()) {
    // Top Header Bar with Browse title, Sort badge, Search & ViewMode toggle
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.browse_title),
          style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.ExtraBold),
          color = MaterialTheme.colorScheme.onBackground,
        )
        if (!uiState.isLoading && uiState.items.isNotEmpty()) {
          Text(
            text = stringResource(R.string.browse_results_count, toPersianNumber(uiState.items.size)),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
          shape = CircleShape,
          color = mehrColors.glassSurface,
          border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
        ) {
          IconButton(
            onClick = onNavigateToSearch,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("browse_search_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Search,
              contentDescription = stringResource(R.string.cd_search),
              tint = MaterialTheme.colorScheme.onSurface,
            )
          }
        }

        // 1.0.5 (group F): full browse filters (year / excluded genres)
        // — same Tune button + badge pattern as the search top bar; the
        // panel itself sits under the genre row. 1.0.10: format / season
        // are gone — the sources have no equivalent, so the panel no
        // longer offers them.
        Surface(
          shape = CircleShape,
          color =
            if (uiState.isFiltersExpanded || uiState.activeBrowseFilterCount > 0) {
              MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)
            } else {
              mehrColors.glassSurface
            },
          border =
            BorderStroke(
              width = 1.dp,
              color =
                if (uiState.isFiltersExpanded || uiState.activeBrowseFilterCount > 0) {
                  MaterialTheme.colorScheme.primary
                } else {
                  mehrColors.glassBorder.copy(alpha = 0.45f)
                },
            ),
        ) {
          IconButton(
            onClick = viewModel::toggleFiltersExpanded,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("browse_filters_toggle"),
          ) {
            BadgedBox(
              badge = {
                if (uiState.activeBrowseFilterCount > 0) {
                  Badge(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                  ) {
                    Text(text = toPersianNumber(uiState.activeBrowseFilterCount))
                  }
                }
              }
            ) {
              Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = stringResource(R.string.search_advanced_filters),
                tint =
                  if (uiState.isFiltersExpanded || uiState.activeBrowseFilterCount > 0) {
                    MaterialTheme.colorScheme.primary
                  } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                  },
              )
            }
          }
        }

        Surface(
          shape = CircleShape,
          color = mehrColors.glassSurface,
          border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
        ) {
          IconButton(
            onClick = viewModel::toggleViewMode,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("browse_view_mode_toggle"),
          ) {
            Icon(
              imageVector =
                if (uiState.viewMode == SearchViewMode.GRID) Icons.AutoMirrored.Rounded.ViewList
                else Icons.Rounded.GridView,
              contentDescription = stringResource(R.string.cd_toggle_view_mode),
              tint = MaterialTheme.colorScheme.primary,
            )
          }
        }
      }
    }

    // Sorting Segmented Pill Row (امتیاز، محبوبیت، سال)
    BrowseSortRow(
      selectedSort = uiState.selectedSort,
      onSelectSort = viewModel::selectSort,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )

    Spacer(modifier = Modifier.height(6.dp))

    // Existing Filter Chips (همه، فصل جاری، در حال پخش، تمام شده)
    SearchFilterChipsRow(
      selectedFilter = uiState.selectedFilter,
      onSelectFilter = viewModel::selectFilter,
      modifier = Modifier.padding(bottom = 8.dp),
    )

    // 1.0.63: genre + country moved INTO the panel (Amin's call) —
    // only sort + status stay on top. The panel scrolls internally,
    // so its bottom (excluded genres) is always reachable.
    // 1.0.5 (group F): the toggleGenre lambda is on purpose —
    // `viewModel::toggleGenre` has a second (defaulted) parameter and
    // relying on the reference adapting to a 1-arg function type is a
    // needlessly uncertain compile point (known since 1.0.2).
    BrowseFiltersPanel(
      visible = uiState.isFiltersExpanded,
      availableGenres = uiState.availableGenres,
      selectedGenres = uiState.selectedGenres,
      availableCountries = uiState.availableCountries,
      selectedCountries = uiState.selectedCountries,
      countryExclude = uiState.countryExclude,
      selectedYear = uiState.selectedYear,
      excludedGenres = uiState.excludedGenres,
      activeFilterCount = uiState.activeBrowseFilterCount,
      activeResultCount = uiState.items.size,
      hasMoreResults = uiState.hasNextPage,
      onToggleGenre = { viewModel.toggleGenre(it) },
      onToggleCountry = viewModel::toggleCountry,
      onSetCountryExclude = viewModel::setCountryExclude,
      onSelectYear = viewModel::selectYear,
      onToggleExcludedGenre = { viewModel.toggleExcludedGenre(it) },
      onResetFilters = viewModel::resetBrowseFilters,
      modifier = Modifier.padding(bottom = 10.dp),
    )

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
      val listState = rememberLazyListState()
      val parallaxOffset = rememberGyroscopeParallaxOffset()

      // The scroll watcher is keyed only on listState: keying it on item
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

      // Scroll back to the top when the user commits a sort/filter/genre/country change.
      LaunchedEffect(
        uiState.selectedSort,
        uiState.selectedGenres,
        uiState.selectedFilter,
        uiState.selectedYear,
        uiState.selectedCountries,
        uiState.countryExclude,
        uiState.excludedGenres,
      ) {
        listState.scrollToItem(0)
      }

      PullToRefreshBox(
        isRefreshing = uiState.isLoading && uiState.items.isNotEmpty(),
        onRefresh = viewModel::retry,
        modifier = Modifier.fillMaxSize(),
      ) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("browse_results_list"),
          contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
          verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
          when {
            uiState.isLoading && uiState.items.isEmpty() -> {
              item(key = "browse_lottie_loading") { MehrLottieLoadingBadge() }
              item(key = "browse_shimmer") { PosterGridShimmerSkeleton(rows = 3) }
            }

            uiState.errorMessage != null && uiState.items.isEmpty() -> {
              item(key = "browse_error") {
                BrowseErrorCard(
                  message = uiState.errorMessage.orEmpty(),
                  onRetry = viewModel::retry,
                )
              }
            }

            uiState.items.isEmpty() -> {
              item(key = "browse_empty") {
                MehrLottieEmptyState(
                  title = stringResource(R.string.home_empty_title),
                  subtitle = stringResource(R.string.home_empty_message),
                  ctaLabel = stringResource(R.string.search_filter_reset),
                  // 1.0.10 (U4): one reset call — resetBrowseFilters
                  // already clears the status chip and the genres too,
                  // so the old extra selectFilter/toggleGenre calls
                  // only fired two more page-1 loads for nothing.
                  onCtaClick = { viewModel.resetBrowseFilters() },
                )
              }
            }

            else -> {
              // A failed refresh keeps the previous items: surface the error
              // as a compact inline row instead of wiping the list.
              if (uiState.errorMessage != null) {
                item(key = "browse_inline_error") {
                  BrowseInlineErrorRow(
                    message = uiState.errorMessage.orEmpty(),
                    onRetry = viewModel::retry,
                  )
                }
              }
              if (uiState.viewMode == SearchViewMode.GRID) {
                val rows = uiState.items.chunked(3)
                itemsIndexed(
                  items = rows,
                  key = { _, row -> "browse_grid_${row.first().id}_${row.sumOf { it.id }}" },
                ) { _, rowItems ->
                  Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    rowItems.forEach { anime ->
                      val sharedKey = "browse_grid_poster_${anime.id}"
                      AnimePosterGridCard(
                        anime = anime,
                        showEpisodeBadge = false,
                        sharedKey = sharedKey,
                        sharedTransitionScope = sharedTransitionScope,
                        animatedVisibilityScope = animatedVisibilityScope,
                        parallaxOffset = parallaxOffset,
                        onClick = { onOpenAnimeDetails(anime, sharedKey) },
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
                  items = uiState.items,
                  key = { index, anime -> "browse_list_${index}_${anime.id}" },
                ) { _, anime ->
                  val sharedKey = "browse_list_poster_${anime.id}"
                  BrowseAnimeListCard(
                    anime = anime,
                    sharedKey = sharedKey,
                    sharedTransitionScope = sharedTransitionScope,
                    animatedVisibilityScope = animatedVisibilityScope,
                    onClick = { onOpenAnimeDetails(anime, sharedKey) },
                  )
                }
              }

              if (uiState.isLoadingMore) {
                item(key = "browse_loading_more") {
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
 * 1.0.5 (group F) — full browse filters, laid out on the search
 * advanced-filters panel's pattern (same glass Surface, same pill rows).
 * 1.0.63: genre + country moved in from the top (Amin's call) — only
 * sort + status stay on top. The panel scrolls internally (capped at
 * [BROWSE_FILTERS_PANEL_MAX_HEIGHT]) so its bottom is always
 * reachable: before 1.0.63 the panel was a plain Column in the
 * screen's fixed Column and its bottom (excluded genres) clipped
 * below the screen with nothing to scroll. The excluded-genres row
 * is a wrapping FlowRow with a hint now — it was a single horizontal
 * LazyRow, so the options were invisible without sideways scrolling
 * and the section read as empty. A genre cannot be both included
 * and excluded: excluding it drops it from the included set and
 * vice versa.
 * 1.0.10: format / season rows are gone — the sources have no
 * equivalent for them, so they are not offered (not faked).
 */

/** 1.0.63: max height of the panel's scrollable content — the panel
 *  sits above the results list, so it must not eat the whole screen;
 *  everything below the cap is reached by scrolling inside the panel. */
private val BROWSE_FILTERS_PANEL_MAX_HEIGHT = 420.dp

@Composable
private fun BrowseFiltersPanel(
  visible: Boolean,
  availableGenres: List<AnimeGenreOption>,
  selectedGenres: Set<AnimeGenreOption>,
  availableCountries: List<AnimeCountryOption>,
  selectedCountries: Set<AnimeCountryOption>,
  countryExclude: Boolean,
  selectedYear: Int?,
  excludedGenres: Set<AnimeGenreOption>,
  activeFilterCount: Int,
  activeResultCount: Int,
  hasMoreResults: Boolean,
  onToggleGenre: (AnimeGenreOption) -> Unit,
  onToggleCountry: (AnimeCountryOption?) -> Unit,
  onSetCountryExclude: (Boolean) -> Unit,
  onSelectYear: (Int?) -> Unit,
  onToggleExcludedGenre: (AnimeGenreOption) -> Unit,
  onResetFilters: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current

  AnimatedVisibility(
    visible = visible,
    enter = fadeIn() + expandVertically(),
    exit = fadeOut() + shrinkVertically(),
    modifier = modifier.fillMaxWidth(),
  ) {
    Surface(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 4.dp)
          .testTag("browse_filters_panel")
          // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
          .glassBackdropBlur(shape = RoundedCornerShape(20.dp)),
      shape = RoundedCornerShape(20.dp),
      color = mehrColors.glassSurface,
      border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
    ) {
      // 1.0.63: the panel scrolls internally, capped at
      // BROWSE_FILTERS_PANEL_MAX_HEIGHT — heightIn goes BEFORE
      // verticalScroll (1.0.61 lesson: the other order caps the
      // measured content and the scroll range is zero).
      Column(
        modifier =
          Modifier.fillMaxWidth()
            .heightIn(max = BROWSE_FILTERS_PANEL_MAX_HEIGHT)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = stringResource(R.string.search_advanced_filters),
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text =
                stringResource(
                  R.string.filter_current_results_count,
                  toPersianNumber(activeResultCount) +
                    (if (hasMoreResults) "+" else ""),
                ),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (activeFilterCount > 0) {
            TextButton(
              onClick = onResetFilters,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("browse_filters_reset"),
            ) {
              Text(
                text = stringResource(R.string.search_filter_reset),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.primary,
              )
            }
          }
        }

        // 1.0.75: active browse filters as removable chips, like
        // the search screens. Removal reuses the same toggles the
        // trigger options call — no new filter logic.
        val activeChips = buildList {
          selectedGenres.sortedBy { it.genreName }.forEach { genre ->
            add(
              ActiveFilterChip(
                key = "browse_genre_${genre.genreName}",
                label =
                  genre.customLabel
                    ?: genre.labelRes?.let { stringResource(it) }.orEmpty(),
                onRemove = { onToggleGenre(genre) },
              )
            )
          }
          if (countryExclude && selectedCountries.isNotEmpty()) {
            add(
              ActiveFilterChip(
                key = "browse_country_except",
                label = stringResource(R.string.search_filter_country_except),
                onRemove = { onSetCountryExclude(false) },
              )
            )
          }
          selectedCountries.sortedBy { it.name }.forEach { country ->
            add(
              ActiveFilterChip(
                key = "browse_country_${country.id}",
                label = country.name,
                onRemove = { onToggleCountry(country) },
              )
            )
          }
          selectedYear?.let { year ->
            add(
              ActiveFilterChip(
                key = "browse_year_$year",
                label = toPersianNumber(year),
                onRemove = { onSelectYear(null) },
              )
            )
          }
          excludedGenres.sortedBy { it.genreName }.forEach { genre ->
            val label =
              genre.customLabel
                ?: genre.labelRes?.let { stringResource(it) }.orEmpty()
            add(
              ActiveFilterChip(
                key = "browse_excluded_${genre.genreName}",
                label =
                  stringResource(R.string.browse_filter_excluded_genres) +
                    ": " + label,
                onRemove = { onToggleExcludedGenre(genre) },
              )
            )
          }
        }
        if (activeChips.isNotEmpty()) {
          ActiveFilterChips(chips = activeChips)
        }

        // 1.0.75: trigger groups (Amin's approved design), same
        // options and immediate-apply behaviour as the old rows:
        // genre (with its All chip), country (All + mode + list),
        // year, excluded genres (with hint).
        FilterTriggerGroup(
          title = stringResource(R.string.search_filter_genre),
          icon = FilterTriggerIcon.GENRE,
          selectedCount = selectedGenres.size,
          stateKey = "browse_genre",
          items =
            availableGenres.map { genre ->
              val label =
                genre.customLabel
                  ?: genre.labelRes?.let { stringResource(it) }.orEmpty()
              FilterSheetItem(
                key = genre.genreName ?: "all",
                label = label,
                selected =
                  if (genre.genreName == null) selectedGenres.isEmpty()
                  else genre in selectedGenres,
                onToggle = { onToggleGenre(genre) },
                searchText = "$label ${genre.genreName.orEmpty()}",
              )
            },
        )

        if (availableCountries.isNotEmpty()) {
          FilterTriggerGroup(
            title = stringResource(R.string.search_filter_country),
            icon = FilterTriggerIcon.COUNTRY,
            selectedCount = selectedCountries.size,
            stateKey = "browse_country",
            items =
              buildList {
                add(
                  FilterSheetItem(
                    key = "country_all",
                    label = stringResource(R.string.country_all),
                    selected = selectedCountries.isEmpty(),
                    onToggle = { onToggleCountry(null) },
                    searchText =
                      stringResource(R.string.country_all) + " all countries",
                  )
                )
                if (selectedCountries.isNotEmpty()) {
                  add(
                    FilterSheetItem(
                      key = "country_mode_include",
                      label = stringResource(R.string.search_filter_country_only),
                      selected = !countryExclude,
                      onToggle = { onSetCountryExclude(false) },
                      searchText =
                        stringResource(R.string.search_filter_country_only) +
                          " only include",
                    )
                  )
                  add(
                    FilterSheetItem(
                      key = "country_mode_except",
                      label = stringResource(R.string.search_filter_country_except),
                      selected = countryExclude,
                      onToggle = { onSetCountryExclude(true) },
                      searchText =
                        stringResource(R.string.search_filter_country_except) +
                          " except exclude",
                    )
                  )
                }
                availableCountries.forEach { country ->
                  add(
                    FilterSheetItem(
                      key = country.id.toString(),
                      label = country.name,
                      selected = country in selectedCountries,
                      onToggle = { onToggleCountry(country) },
                      searchText = "${country.name} ${country.id}",
                    )
                  )
                }
              },
          )
        }

        FilterTriggerGroup(
          title = stringResource(R.string.search_filter_year),
          icon = FilterTriggerIcon.YEAR,
          selectedCount = if (selectedYear != null) 1 else 0,
          stateKey = "browse_year",
          items =
            buildList {
              add(
                FilterSheetItem(
                  key = "year_all",
                  label = stringResource(R.string.filter_all),
                  selected = selectedYear == null,
                  onToggle = { onSelectYear(null) },
                  searchText = stringResource(R.string.filter_all) + " all",
                )
              )
              SearchUiState.availableYears.forEach { year ->
                add(
                  FilterSheetItem(
                    key = "year_$year",
                    label = toPersianNumber(year),
                    selected = selectedYear == year,
                    onToggle = { onSelectYear(year) },
                    searchText = "${toPersianNumber(year)} $year",
                  )
                )
              }
            },
        )

        FilterTriggerGroup(
          title = stringResource(R.string.browse_filter_excluded_genres),
          icon = FilterTriggerIcon.EXCLUDED,
          selectedCount = excludedGenres.size,
          stateKey = "browse_excluded_genres",
          description = stringResource(R.string.browse_filter_excluded_genres_hint),
          items =
            availableGenres.map { genre ->
              val label =
                genre.customLabel
                  ?: genre.labelRes?.let { stringResource(it) }.orEmpty()
              FilterSheetItem(
                key = genre.genreName ?: "all",
                label = label,
                selected =
                  if (genre.genreName == null) excludedGenres.isEmpty()
                  else genre in excludedGenres,
                onToggle = { onToggleExcludedGenre(genre) },
                searchText = "$label ${genre.genreName.orEmpty()}",
              )
            },
        )
      }
    }
  }
}

@Composable
private fun BrowseInlineErrorRow(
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
        modifier = Modifier.minimumInteractiveComponentSize().testTag("browse_inline_retry"),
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
private fun BrowseSortRow(
  selectedSort: BrowseSortOption,
  onSelectSort: (BrowseSortOption) -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(100.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.42f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(4.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.Sort,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 8.dp).size(18.dp),
      )

      BrowseSortOption.entries.forEach { sortOption ->
        val selected = sortOption == selectedSort
        val bgColor by
          animateColorAsState(
            targetValue =
              if (selected) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0f),
            label = "browse_sort_bg_${sortOption.name}",
          )
        val textColor by
          animateColorAsState(
            targetValue =
              if (selected) MaterialTheme.colorScheme.onPrimary
              else MaterialTheme.colorScheme.onSurfaceVariant,
            label = "browse_sort_text_${sortOption.name}",
          )

        Box(
          modifier =
            Modifier.weight(1f)
              .minimumInteractiveComponentSize()
              .clip(RoundedCornerShape(100.dp))
              .background(bgColor)
              .clickable { onSelectSort(sortOption) }
              .padding(horizontal = 10.dp, vertical = 8.dp)
              .testTag("browse_sort_${sortOption.name.lowercase()}"),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = stringResource(sortOption.labelRes),
            style =
              MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
              ),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
private fun BrowseAnimeListCard(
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
        .testTag("browse_list_card_${anime.id}"),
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
      AsyncImage(
        model = anime.coverImageUrl,
        contentDescription = anime.displayTitle,
        contentScale = ContentScale.Crop,
        placeholder = posterPlaceholder,
        error = posterPlaceholder,
        fallback = posterPlaceholder,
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
private fun BrowseErrorCard(
  message: String,
  onRetry: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp)
        // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
        .glassBackdropBlur(shape = RoundedCornerShape(24.dp)),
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
        modifier = Modifier.minimumInteractiveComponentSize().testTag("browse_retry_button"),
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
