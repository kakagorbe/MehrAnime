package com.example.ui.comic

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.remote.comic.ComicVocabulary
import com.example.domain.model.ComicCountry
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicLanguage
import com.example.domain.model.ComicSort
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicTagGroup
import com.example.domain.model.ComicType
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.components.ScrollToTopOnCriteriaChange
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.components.PosterGridShimmerSkeleton
import com.example.ui.home.components.toPersianNumber
import com.example.ui.search.components.ActiveFilterChip
import com.example.ui.search.components.ActiveFilterChips
import com.example.ui.search.components.FilterButton
import com.example.ui.search.components.FilterPopup
import com.example.ui.search.components.FilterSheetItem
import com.example.ui.search.components.FilterTriggerGroup
import com.example.ui.search.components.FilterTriggerIcon
import com.example.ui.theme.LocalMehrColors
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 1.0.71: the «کمیک هنتای» tab of adults search — name query
 * (350 ms debounced) + the full filter popup (type / genre /
 * country / publication status / language / sort, every option
 * backed by a real source capability) + infinite-scroll grid.
 * Filter drafts apply on Apply, exactly like the other two tabs.
 */
@Composable
fun ComicSearchSection(
  viewModel: ComicBrowseViewModel,
  onOpenComicDetails: (ComicSummary) -> Unit,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  LaunchedEffect(Unit) { viewModel.start() }
  var filterOpen by remember { mutableStateOf(false) }
  var draft by remember { mutableStateOf(uiState.filters) }

  Column(modifier = modifier.fillMaxSize()) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      OutlinedTextField(
        value = uiState.filters.query,
        onValueChange = viewModel::onQueryChange,
        modifier = Modifier.weight(1f).testTag("comic_search_field"),
        placeholder = { Text(text = stringResource(R.string.comic_search_hint)) },
        leadingIcon = {
          Icon(imageVector = Icons.Default.Search, contentDescription = null)
        },
        trailingIcon = {
          if (uiState.filters.query.isNotEmpty()) {
            IconButton(onClick = { viewModel.onQueryChange("") }) {
              Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.action_cancel),
              )
            }
          }
        },
        singleLine = true,
      )
      Box {
        FilterButton(
          count = uiState.filters.activeCount,
          onClick = {
            draft = uiState.filters
            filterOpen = true
            viewModel.loadGenreOptions()
          },
          modifier = Modifier.testTag("comic_search_filter_button"),
        )
        if (filterOpen) {
          ComicFilterPopup(
            draft = draft,
            onDraftChange = { draft = it },
            genreOptions = uiState.genreOptions,
            isGenreLoading = uiState.isGenreLoading,
            popularOptions = uiState.popularOptions,
            vocabularySuggestions = uiState.vocabularySuggestions,
            vocabularyQuery = uiState.vocabularyQuery,
            isVocabularyLoading = uiState.isVocabularyLoading,
            onVocabularyQueryChange = viewModel::setVocabularyQuery,
            dimensionQueries = uiState.dimensionQueries,
            dimensionSuggestions = uiState.dimensionSuggestions,
            dimensionLoading = uiState.dimensionLoading,
            onDimensionQueryChange = viewModel::setDimensionQuery,
            resultCountText =
              stringResource(
                R.string.filter_current_results_count,
                toPersianNumber(uiState.items.size) +
                  (if (uiState.hasMore) "+" else ""),
              ),
            onReset = { draft = ComicFilters(query = draft.query) },
            // X = deliberate cancel: close without applying; the
            // draft is reseeded from the applied filters on reopen.
            onClose = { filterOpen = false },
            onApply = {
              filterOpen = false
              viewModel.applyFilters(draft)
            },
          )
        }
      }
    }

    val activeChips = comicActiveFilterChips(uiState.filters) { cleared ->
      viewModel.applyFilters(cleared)
    }
    if (activeChips.isNotEmpty()) {
      ActiveFilterChips(
        chips = activeChips,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
      )
    }

    ComicResultsGrid(
      scrollStateKey = "comic_search_scroll",
      uiState = uiState,
      onLoadMore = viewModel::loadMore,
      onRetry = { viewModel.refresh(forceRefresh = true) },
      onClearFilters = viewModel::clearFilters,
      onOpenComicDetails = onOpenComicDetails,
      modifier = Modifier.weight(1f),
    )
  }
}

/** Shared results area: shimmer / unreachable / empty / grid. */
@Composable
fun ComicResultsGrid(
  scrollStateKey: String,
  uiState: ComicBrowseUiState,
  onLoadMore: () -> Unit,
  onRetry: () -> Unit,
  onClearFilters: () -> Unit,
  onOpenComicDetails: (ComicSummary) -> Unit,
  modifier: Modifier = Modifier,
) {
  val listState = rememberStableLazyListState(scrollStateKey)
  // fix257: grid rows chunked once per item list (see SearchScreen).
  val gridRows = remember(uiState.items) { uiState.items.chunked(3) }
  // Only a real query/filter change starts again at the top. Coming
  // back from comic details with the same filters keeps the position.
  ScrollToTopOnCriteriaChange(
    listState = listState,
    criteria = uiState.filters,
  )
  Box(
    modifier = modifier.fillMaxWidth(),
    contentAlignment = Alignment.TopCenter,
  ) {
    when {
      uiState.isLoading && uiState.items.isEmpty() -> {
        Column(modifier = Modifier.fillMaxWidth()) {
          MehrLottieLoadingBadge()
          PosterGridShimmerSkeleton(rows = 3)
        }
      }
      uiState.isUnreachable && uiState.items.isEmpty() -> {
        Column(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          Surface(
            shape = RoundedCornerShape(100.dp),
            color = LocalMehrColors.current.goldAccent.copy(alpha = 0.12f),
            border =
              BorderStroke(
                width = 1.dp,
                color = LocalMehrColors.current.goldAccent.copy(alpha = 0.5f),
              ),
          ) {
            Text(
              text = stringResource(R.string.adults_vpn_message),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onBackground,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
          }
          Button(onClick = onRetry) {
            Text(text = stringResource(R.string.action_retry))
          }
        }
      }
      uiState.items.isEmpty() -> {
        val hasFilters = uiState.filters.activeCount > 0
        MehrLottieEmptyState(
          title = stringResource(R.string.search_empty_title),
          subtitle = stringResource(R.string.search_empty_subtitle),
          ctaLabel =
            if (hasFilters) stringResource(R.string.search_filter_reset) else null,
          onCtaClick = if (hasFilters) onClearFilters else null,
        )
      }
      else -> {
        LaunchedEffect(listState) {
          snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible to totalItems
          }
            .distinctUntilChanged()
            .collect { (lastVisible, totalItems) ->
              if (totalItems > 0 && lastVisible >= totalItems - 3) {
                onLoadMore()
              }
            }
        }
        LazyColumn(
          state = listState,
          modifier =
            Modifier.fillMaxWidth().widthIn(max = 760.dp)
              .testTag("comic_results_list"),
          contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
          verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
          comicGridRows(
            items = uiState.items,
            keyPrefix = "comic_grid",
            onComicClick = onOpenComicDetails,
            rows = gridRows,
          )
          if (uiState.isLoadingMore) {
            item(key = "comic_loading_more") { MehrLottieLoadingBadge() }
          }
        }
      }
    }
  }
}

@Composable
private fun ComicFilterPopup(
  draft: ComicFilters,
  onDraftChange: (ComicFilters) -> Unit,
  genreOptions: List<ComicGenreOption>,
  isGenreLoading: Boolean,
  popularOptions: List<ComicGenreOption>,
  vocabularySuggestions: List<ComicGenreOption>,
  vocabularyQuery: String,
  isVocabularyLoading: Boolean,
  onVocabularyQueryChange: (String) -> Unit,
  dimensionQueries: Map<ComicTagGroup, String>,
  dimensionSuggestions: Map<ComicTagGroup, List<ComicGenreOption>>,
  dimensionLoading: Set<ComicTagGroup>,
  onDimensionQueryChange: (ComicTagGroup, String) -> Unit,
  resultCountText: String,
  onReset: () -> Unit,
  onApply: () -> Unit,
  onClose: () -> Unit,
) {
  FilterPopup(
    title = stringResource(R.string.adult_search_filter_title),
    onReset = onReset,
    onApply = onApply,
    onClose = onClose,
    testTag = "comic_search_filter_popup",
    resultCountText = resultCountText,
  ) {
    // 1.0.75: trigger groups (Amin's approved design); the six
    // groups, options and draft semantics are exactly as before.
    FilterTriggerGroup(
      title = stringResource(R.string.comic_filter_type),
      icon = FilterTriggerIcon.TYPE,
      selectedCount = if (draft.type != null) 1 else 0,
      stateKey = "comic_type",
      items =
        listOf(ComicType.MANGA, ComicType.MANHWA, ComicType.COMIC).map { type ->
          val label = comicTypeLabel(type)
          FilterSheetItem(
            key = type.name,
            label = label,
            selected = draft.type == type,
            onToggle = {
              onDraftChange(
                draft.copy(type = if (draft.type == type) null else type)
              )
            },
            searchText = "$label ${type.name}",
          )
        },
    )
    // Vocabulary groups on the animation pattern: popular tag
    // chips, then the parody / character / artist dimensions
    // (popular slices of the merged vocabulary), then
    // «همه تگ‌ها و دسته‌ها» searching the whole cached
    // vocabulary plus live autocomplete suggestions.
    ComicVocabularyGroup(
      title = stringResource(R.string.comic_filter_popular_tags),
      stateKey = "comic_popular_tags",
      options =
        if (genreOptions.isNotEmpty()) {
          ComicVocabulary.popularOf(genreOptions, ComicTagGroup.TAG, 93)
        } else {
          popularOptions
        },
      draft = draft,
      onDraftChange = onDraftChange,
      emptyText =
        stringResource(
          if (isGenreLoading) R.string.comic_filter_genres_loading
          else R.string.comic_vocabulary_empty
        ),
    )
    // fix203: every dimension group (parody / character /
    // artist / group) searches live beyond its popular slice;
    // «گروه» joins the sheet as its own group.
    for ((group, titleRes, stateKey) in listOf(
      Triple(
        ComicTagGroup.PARODY,
        R.string.comic_filter_parody,
        "comic_parody",
      ),
      Triple(
        ComicTagGroup.CHARACTER,
        R.string.comic_filter_character,
        "comic_character",
      ),
      Triple(
        ComicTagGroup.ARTIST,
        R.string.comic_filter_artist,
        "comic_artist",
      ),
      Triple(
        ComicTagGroup.GROUP,
        R.string.comic_filter_group,
        "comic_group",
      ),
    )) {
      val dimensionQuery = dimensionQueries[group].orEmpty()
      ComicVocabularyGroup(
        title = stringResource(titleRes),
        stateKey = stateKey,
        options =
          if (dimensionQuery.isBlank()) {
            ComicVocabulary.popularOf(genreOptions, group, 40)
          } else {
            dimensionSuggestions[group].orEmpty()
          },
        draft = draft,
        onDraftChange = onDraftChange,
        emptyText = stringResource(R.string.comic_vocabulary_empty),
        group = group,
        externalQuery = dimensionQuery,
        onExternalQueryChange = { query ->
          onDimensionQueryChange(group, query)
        },
        isLoading = group in dimensionLoading,
      )
    }
    val suggestionKeys = vocabularySuggestions.map { it.key }.toSet()
    val pinned =
      draft.genres.filter { it.key !in suggestionKeys }
    FilterTriggerGroup(
      title = stringResource(R.string.comic_filter_all_tags),
      icon = FilterTriggerIcon.GENRE,
      selectedCount = draft.genres.size,
      stateKey = "comic_all_tags",
      searchHint = stringResource(R.string.comic_vocabulary_search_hint),
      emptyText = stringResource(R.string.comic_vocabulary_empty),
      externalQuery = vocabularyQuery,
      onExternalQueryChange = onVocabularyQueryChange,
      isLoading = isVocabularyLoading,
      loadingText = stringResource(R.string.comic_vocabulary_loading),
      items =
        (pinned + vocabularySuggestions).map { option ->
          comicVocabularyItem(option, draft, onDraftChange)
        },
    )
    FilterTriggerGroup(
      title = stringResource(R.string.adult_search_filter_country),
      icon = FilterTriggerIcon.COUNTRY,
      selectedCount = if (draft.country != null) 1 else 0,
      stateKey = "comic_country",
      items =
        listOf(ComicCountry.JAPAN, ComicCountry.KOREA, ComicCountry.WESTERN)
          .map { country ->
            val label = comicCountryLabel(country)
            FilterSheetItem(
              key = country.name,
              label = label,
              selected = draft.country == country,
              onToggle = {
                onDraftChange(
                  draft.copy(
                    country = if (draft.country == country) null else country
                  )
                )
              },
              searchText = "$label ${country.name}",
            )
          },
    )
    FilterTriggerGroup(
      title = stringResource(R.string.comic_filter_status),
      icon = FilterTriggerIcon.STATUS,
      selectedCount = if (draft.status != null) 1 else 0,
      stateKey = "comic_status",
      items =
        listOf(
          ComicStatus.ONGOING,
          ComicStatus.COMPLETED,
          ComicStatus.HIATUS,
        ).map { status ->
          val label = comicStatusLabel(status)
          FilterSheetItem(
            key = status.name,
            label = label,
            selected = draft.status == status,
            onToggle = {
              onDraftChange(
                draft.copy(status = if (draft.status == status) null else status)
              )
            },
            searchText = "$label ${status.name}",
          )
        },
    )
    FilterTriggerGroup(
      title = stringResource(R.string.comic_filter_language),
      icon = FilterTriggerIcon.LANGUAGE,
      selectedCount = if (draft.language != null) 1 else 0,
      stateKey = "comic_language",
      items =
        ComicLanguage.entries.map { language ->
          val label = comicLanguageLabel(language)
          FilterSheetItem(
            key = language.name,
            label = label,
            selected = draft.language == language,
            onToggle = {
              onDraftChange(
                draft.copy(
                  language = if (draft.language == language) null else language
                )
              )
            },
            searchText = "$label ${language.name}",
          )
        },
    )
    FilterTriggerGroup(
      title = stringResource(R.string.comic_filter_sort),
      icon = FilterTriggerIcon.SORT,
      selectedCount = if (draft.sort != ComicSort.NEWEST) 1 else 0,
      stateKey = "comic_sort",
      items =
        ComicSort.entries.map { sort ->
          val label = comicSortLabel(sort)
          FilterSheetItem(
            key = sort.name,
            label = label,
            selected = draft.sort == sort,
            onToggle = { onDraftChange(draft.copy(sort = sort)) },
            searchText = "$label ${sort.name}",
          )
        },
    )
  }
}


private fun comicVocabularyItem(
  option: ComicGenreOption,
  draft: ComicFilters,
  onDraftChange: (ComicFilters) -> Unit,
): FilterSheetItem =
  FilterSheetItem(
    key = option.key,
    label = option.label,
    count =
      option.count.takeIf { it > 0L }
        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
    selected = draft.genres.any { it.key == option.key },
    onToggle = {
      // Real multi-select — toggling one option adds/removes
      // only it; the rest stay picked.
      onDraftChange(
        draft.copy(
          genres =
            if (draft.genres.any { it.key == option.key }) {
              draft.genres.filterNot { it.key == option.key }.toSet()
            } else {
              draft.genres + option
            }
        )
      )
    },
    searchText = option.searchText,
  )

@Composable
private fun ComicVocabularyGroup(
  title: String,
  stateKey: String,
  options: List<ComicGenreOption>,
  draft: ComicFilters,
  onDraftChange: (ComicFilters) -> Unit,
  emptyText: String,
  group: ComicTagGroup? = null,
  externalQuery: String? = null,
  onExternalQueryChange: ((String) -> Unit)? = null,
  isLoading: Boolean = false,
) {
  // A live dimension group stays visible while typing even
  // before its first suggestions land.
  if (options.isEmpty() && externalQuery.isNullOrBlank()) return
  val optionKeys = options.map { it.key }.toSet()
  val pinned =
    if (externalQuery.isNullOrBlank()) {
      emptyList()
    } else {
      draft.genres.filter {
        it.key !in optionKeys && (group == null || it.group == group)
      }
    }
  FilterTriggerGroup(
    title = title,
    icon = FilterTriggerIcon.GENRE,
    selectedCount = draft.genres.count { it.key in optionKeys },
    stateKey = stateKey,
    searchHint = stringResource(R.string.comic_vocabulary_search_hint),
    emptyText = emptyText,
    externalQuery = externalQuery,
    onExternalQueryChange = onExternalQueryChange,
    isLoading = isLoading,
    loadingText = stringResource(R.string.comic_vocabulary_loading),
    items =
      (pinned + options).map { option ->
        comicVocabularyItem(option, draft, onDraftChange)
      },
  )
}

@Composable
private fun comicActiveFilterChips(
  filters: ComicFilters,
  onApply: (ComicFilters) -> Unit,
): List<ActiveFilterChip> {
  val chips = ArrayList<ActiveFilterChip>()
  filters.type?.let { type ->
    chips.add(
      ActiveFilterChip(
        key = "comic_type_${type.name}",
        label = comicTypeLabel(type),
        onRemove = { onApply(filters.copy(type = null)) },
      )
    )
  }
  filters.genres.sortedBy { it.label.lowercase() }.forEach { genre ->
    chips.add(
      ActiveFilterChip(
        key = "comic_genre_${genre.key}",
        label = genre.label,
        onRemove = {
          onApply(
            filters.copy(
              genres = filters.genres.filterNot { it.key == genre.key }.toSet()
            )
          )
        },
      )
    )
  }
  filters.country?.let { country ->
    chips.add(
      ActiveFilterChip(
        key = "comic_country_${country.name}",
        label = comicCountryLabel(country),
        onRemove = { onApply(filters.copy(country = null)) },
      )
    )
  }
  filters.status?.let { status ->
    chips.add(
      ActiveFilterChip(
        key = "comic_status_${status.name}",
        label = comicStatusLabel(status),
        onRemove = { onApply(filters.copy(status = null)) },
      )
    )
  }
  filters.language?.let { language ->
    chips.add(
      ActiveFilterChip(
        key = "comic_language_${language.name}",
        label = comicLanguageLabel(language),
        onRemove = { onApply(filters.copy(language = null)) },
      )
    )
  }
  if (filters.sort != ComicSort.NEWEST) {
    chips.add(
      ActiveFilterChip(
        key = "comic_sort_${filters.sort.name}",
        label = comicSortLabel(filters.sort),
        onRemove = { onApply(filters.copy(sort = ComicSort.NEWEST)) },
      )
    )
  }
  return chips
}

@Composable
fun comicTypeLabel(type: ComicType): String =
  stringResource(
    when (type) {
      ComicType.MANGA -> R.string.comic_type_manga
      ComicType.MANHWA -> R.string.comic_type_manhwa
      ComicType.COMIC -> R.string.comic_type_comic
    }
  )

@Composable
fun comicCountryLabel(country: ComicCountry): String =
  stringResource(
    when (country) {
      ComicCountry.JAPAN -> R.string.comic_country_japan
      ComicCountry.KOREA -> R.string.comic_country_korea
      ComicCountry.WESTERN -> R.string.comic_country_western
    }
  )

@Composable
fun comicLanguageLabel(language: ComicLanguage): String =
  stringResource(
    when (language) {
      ComicLanguage.ENGLISH -> R.string.comic_language_english
      ComicLanguage.JAPANESE -> R.string.comic_language_japanese
    }
  )

@Composable
fun comicSortLabel(sort: ComicSort): String =
  stringResource(
    when (sort) {
      ComicSort.NEWEST -> R.string.comic_sort_newest
      ComicSort.POPULAR -> R.string.comic_sort_popular
    }
  )
