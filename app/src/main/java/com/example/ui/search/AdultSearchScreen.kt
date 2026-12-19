@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.search

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import com.example.R
import com.example.data.remote.adult.AdultChannelOption
import com.example.data.remote.adult.AnimationVocabularyGroup
import com.example.data.remote.adult.AnimationVocabularyOption
import com.example.data.remote.adult.SexVideoGenres
import com.example.data.remote.adult.SexVideoSource
import com.example.domain.model.Anime
import com.example.domain.model.ComicSummary
import com.example.ui.comic.ComicBrowseViewModel
import com.example.ui.comic.ComicSearchSection
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.components.ScrollToTopOnCriteriaChange
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.AdultsPasswordError
import com.example.ui.home.components.AdultsPasswordDialog
import com.example.ui.home.components.AnimationWideCard
import com.example.ui.home.components.AnimePosterGridCard
import com.example.ui.home.components.ParallaxOffset
import com.example.ui.home.components.PosterGridShimmerSkeleton
import com.example.ui.home.components.ZeroParallaxOffsetState
import com.example.ui.home.components.toPersianNumber
import com.example.ui.search.components.ActiveFilterChip
import com.example.ui.search.components.ActiveFilterChips
import com.example.ui.search.components.FilterButton
import com.example.ui.search.components.FilterPopup
import com.example.ui.search.components.FilterSheetItem
import com.example.ui.search.components.FilterTriggerGroup
import com.example.ui.search.components.FilterTriggerIcon
import com.example.ui.theme.LocalMehrColors
import kotlinx.coroutines.launch

/**
 * 1.0.23: adults search — a separate, locked entry in the Search
 * screen. Tapping a result opens the normal adult details/player
 * path (HANIME ids already dispatch there). Adult titles NEVER leak
 * into main search, home, library, continue-watching or history:
 * this screen has its own ViewModel, its own state and its own
 * results list.
 *
 * Gate: the fixed-password dialog (the same [AdultsPasswordDialog]
 * as the home Adults section). If the section is already unlocked
 * in this session, the dialog is skipped. A wrong password keeps
 * the dialog open with the error; dismissing it goes back.
 * «رمز رو بلد نیستم» goes to the maker on Telegram, like the home
 * section. Unlock lasts the session only (closing the app re-locks).
 *
 * Search: name query (300 ms debounced) + filter popup (sample 3
 * as a popup, 1.0.35b — the same popup as the normal search
 * filter). Genres
 * are the REAL tags from the live Hanime catalog with per-genre
 * counts, sorted by frequency; the popup has a quick search field
 * to find a genre, Apply + Reset at the bottom, a count badge on
 * the 🎛️ فیلتر button, and removable chips under the search
 * bar. Name + genres combine (AND). Blank query + no genres shows
 * the whole catalog by views, 20 titles at a time (end-reached
 * infinite scroll appends the next page). A failed catalog load shows
 * the silent «فیلترشکن بزن» state, like the home section.
 *
 * 1.0.35: the top switch (هنتای | فیلم ۱۸+) changes the searched
 * side. The sex-video side searches the six 18+ movie sources with
 * the same name query plus genre AND country filters; its genre list
 * is the fixed proven vocabulary (no counts) and its country list
 * the 18 proven nationality terms. The country group never appears
 * on the hentai tab — Hanime carries no country data, so it is
 * hidden there rather than faked. Each tab keeps its own filters.
 */
@Composable
fun AdultSearchScreen(
  viewModel: AdultSearchViewModel,
  onBackClick: () -> Unit,
  onOpenAnimeDetails: (Anime, String) -> Unit,
  onDontKnowPassword: () -> Unit,
  // 1.0.71: the «کمیک هنتای» tab — its own ViewModel + details
  // navigation; null keeps the two video tabs exactly as before.
  comicViewModel: ComicBrowseViewModel? = null,
  onOpenComicDetails: (ComicSummary) -> Unit = {},
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  parallaxOffset: State<ParallaxOffset> = ZeroParallaxOffsetState,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  // fix257: grid rows chunked once per result list (see SearchScreen).
  val gridRows = remember(uiState.results) { uiState.results.chunked(3) }
  val isUnlocked by viewModel.isUnlocked.collectAsStateWithLifecycle()
  var passwordError by remember { mutableStateOf<AdultsPasswordError?>(null) }
  // fix209 workA: subscription expired mid-session — the
  // ViewModel locked and cleared results; reopen the dialog
  // with the honest subscription error.
  val subscriptionExpired by
    viewModel.subscriptionExpired.collectAsStateWithLifecycle()
  LaunchedEffect(subscriptionExpired) {
    if (subscriptionExpired) {
      passwordError = AdultsPasswordError.SUBSCRIPTION_INVALID
    }
  }
  // 1.0.53: the unlock is suspend (the subscription check is a
  // network call) — the dialog's confirm launches it here.
  val scope = rememberCoroutineScope()

  // On every return from a details page, pick up the title/poster
  // the details load enriched in the registry (animation details
  // fetch the full title/profile; sex-video details may borrow a
  // poster) — same resume hook as the section page, local only,
  // no refetch, no scroll reset.
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        viewModel.refreshCardMetadata()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  if (!isUnlocked) {
    AdultsPasswordDialog(
      error = passwordError,
      onConfirm = { password ->
        scope.launch {
          passwordError = viewModel.unlock(password)
        }
      },
      onDismiss = onBackClick,
      onDontKnowPassword = onDontKnowPassword,
    )
  }

  Column(
    modifier =
      Modifier
        .fillMaxSize()
        .statusBarsPadding(),
  ) {
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBackClick) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.ArrowBack,
          contentDescription = stringResource(R.string.cd_back),
        )
      }
      Text(
        text = stringResource(R.string.adult_search_title),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.weight(1f),
      )
    }

    // 1.0.35: the search-side switch (هنتای | فیلم ۱۸+). Same pill
    // pattern as the details Related/Similar switch.
    AdultSearchTabSwitch(
      selected = uiState.tab,
      onSelect = { tab -> if (isUnlocked) viewModel.selectTab(tab) },
      modifier =
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp),
    )

    // 1.0.71: comics tab — separate section (own query, filters,
    // infinite scroll); the video search below never sees it.
    if (uiState.tab == AdultSearchTab.COMIC) {
      if (!isUnlocked) {
        Text(
          text = stringResource(R.string.adult_search_locked_hint),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
        )
      } else {
        comicViewModel?.let { comicVm ->
          ComicSearchSection(
            viewModel = comicVm,
            onOpenComicDetails = onOpenComicDetails,
            modifier = Modifier.weight(1f),
          )
        }
      }
      return@Column
    }

    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      OutlinedTextField(
        value = uiState.query,
        onValueChange = viewModel::onQueryChange,
        modifier = Modifier.weight(1f).testTag("adult_search_field"),
        placeholder = { Text(text = stringResource(R.string.adult_search_hint)) },
        leadingIcon = {
          Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
          )
        },
        trailingIcon = {
          if (uiState.query.isNotEmpty()) {
            IconButton(onClick = { viewModel.onQueryChange("") }) {
              Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.action_cancel),
              )
            }
          }
        },
        singleLine = true,
        enabled = isUnlocked,
      )
      // 1.0.35b: the labeled 🎛️ فیلتر pill; the Box anchors the
      // popup to it, exactly like the 1.0.19 download menu.
      Box {
        FilterButton(
          count = uiState.activeFilterCount,
          onClick = viewModel::openFilterPopup,
          modifier = Modifier.testTag("adult_search_filter_button"),
          enabled = isUnlocked,
        )
        if (uiState.isFilterPopupOpen) {
          FilterPopup(
            title = stringResource(R.string.adult_search_filter_title),
            onReset = viewModel::resetFilterPopup,
            onApply = viewModel::applyFilterPopup,
            onClose = viewModel::closeFilterPopup,
            testTag = "adult_search_filter_popup",
            resultCountText =
              stringResource(
                R.string.filter_current_results_count,
                toPersianNumber(uiState.results.size) +
                  (if (uiState.hasMoreResults) "+" else ""),
              ),
          ) {
          // 1.0.75: trigger groups (Amin's approved design). The
          // genre vocabulary still depends on the tab — live Hanime
          // tags with counts on hentai, the fixed proven sex-video
          // vocabulary on sex-video — and each tab's draft/applied
          // selections stay separate in the ViewModel as before.
          if (uiState.tab == AdultSearchTab.ANIMATION) {
            AnimationFilterGroups(uiState = uiState, viewModel = viewModel)
          } else {
          FilterTriggerGroup(
            title = stringResource(R.string.search_filter_genre),
            icon = FilterTriggerIcon.GENRE,
            selectedCount = uiState.draftGenres.size,
            stateKey =
              if (uiState.tab == AdultSearchTab.SEX_VIDEO) "sex_video_genre"
              else "hentai_genre",
            searchHint = stringResource(R.string.adult_search_filter_search_hint),
            emptyText = stringResource(R.string.adult_search_no_genres),
            items =
              if (uiState.tab == AdultSearchTab.SEX_VIDEO) {
                SexVideoGenres.GENRES.map { genre ->
                  FilterSheetItem(
                    key = genre.key,
                    label = genre.label,
                    count = null,
                    selected = genre.key in uiState.draftGenres,
                    onToggle = { viewModel.toggleDraftGenre(genre.key) },
                    searchText = "${genre.label} ${genre.key}",
                  )
                }
              } else {
                uiState.genreCounts.map { genre ->
                  FilterSheetItem(
                    key = genre.tag,
                    label = genre.tag,
                    count = genre.count,
                    selected = genre.tag in uiState.draftGenres,
                    onToggle = { viewModel.toggleDraftGenre(genre.tag) },
                    searchText = genre.tag,
                  )
                }
              },
          )
          }
          // fix199 work8: the channel/creator group on every
          // video tab — Hanime brands / sex-video channels /
          // animation creators (vocabulary switches by tab).
          ChannelFilterGroup(uiState = uiState, viewModel = viewModel)
          // 1.0.35: the country group exists ONLY on the sex-video tab —
          // hentai carries no country data, so it is hidden there rather
          // than faked. The 18 countries are the proven nationality
          // terms; labels are Persian, keys are the English terms.
          if (uiState.tab == AdultSearchTab.SEX_VIDEO) {
            FilterTriggerGroup(
              title = stringResource(R.string.adult_search_filter_country),
              icon = FilterTriggerIcon.COUNTRY,
              selectedCount = uiState.draftCountries.size,
              stateKey = "sex_video_country",
              searchHint =
                stringResource(R.string.adult_search_filter_country_search_hint),
              emptyText = stringResource(R.string.adult_search_no_countries),
              items =
                SexVideoGenres.COUNTRIES.map { country ->
                  FilterSheetItem(
                    key = country.term,
                    label = country.persianName,
                    count = null,
                    selected = country.term in uiState.draftCountries,
                    onToggle = { viewModel.toggleDraftCountry(country.term) },
                    searchText = "${country.persianName} ${country.term}",
                  )
                },
            )
          }
          // 1.0.40: the source group exists ONLY on the sex-video
          // tab — the hentai tab searches all hentai sources together,
          // so there is nothing to pick there. The chips carry the
          // REAL site names (Amin's explicit approval) ONLY here in
          // the filter, never on video cards or home rows.
          if (uiState.tab == AdultSearchTab.SEX_VIDEO) {
            FilterTriggerGroup(
              title = stringResource(R.string.adult_search_filter_source),
              icon = FilterTriggerIcon.SOURCE,
              selectedCount =
                if (
                  uiState.draftSources.isNotEmpty() &&
                    uiState.draftSources.size < SexVideoSource.entries.size
                ) {
                  uiState.draftSources.size
                } else {
                  0
                },
              stateKey = "sex_video_source",
              items =
                SexVideoSource.entries.map { source ->
                  FilterSheetItem(
                    key = source.name,
                    label = sexVideoSourceDisplayName(source),
                    count = null,
                    selected = source in uiState.draftSources,
                    onToggle = { viewModel.toggleDraftSource(source) },
                    searchText =
                      "${sexVideoSourceDisplayName(source)} ${source.name}",
                  )
                },
            )
          }
          }
        }
      }
    }

    if (uiState.selectedGenres.isNotEmpty() || uiState.selectedCountries.isNotEmpty() || uiState.isSourceFilterActive || uiState.selectedChannels.isNotEmpty()) {
      val chips =
        uiState.selectedGenres.sorted().map { tag ->
          ActiveFilterChip(
            key = "genre_$tag",
            label =
              when (uiState.tab) {
                AdultSearchTab.SEX_VIDEO ->
                  SexVideoGenres.GENRE_BY_KEY[tag]?.label ?: tag
                AdultSearchTab.ANIMATION ->
                  uiState.selectedAnimationOptions[tag]?.label ?: tag
                else -> tag
              },
            onRemove = { viewModel.removeGenre(tag) },
          )
        } +
          uiState.selectedCountries.sorted().map { term ->
            ActiveFilterChip(
              key = "country_$term",
              label =
                SexVideoGenres.COUNTRY_BY_TERM[term]?.persianName ?: term,
              onRemove = { viewModel.removeCountry(term) },
            )
          } +
          // 1.0.40: one removable chip per picked source (real site
          // name, like the picker — see sexVideoSourceDisplayName).
          uiState.selectedSources.sortedBy { it.ordinal }.map { source ->
            ActiveFilterChip(
              key = "source_${source.name}",
              label = sexVideoSourceDisplayName(source),
              onRemove = { viewModel.removeSource(source) },
            )
          } +
          // fix199 work8: one removable chip per picked channel.
          // The label is the channel name alone — the site name
          // stays inside the filter sheet (standing rule).
          uiState.selectedChannels
            .distinctBy { it.key }
            .sortedBy { it.label.lowercase() }
            .map { channel ->
              ActiveFilterChip(
                key = "channel_${channel.key}",
                label = channel.label,
                onRemove = { viewModel.removeChannel(channel) },
              )
            }
      ActiveFilterChips(
        chips = chips,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
      )
    }

    // Each adult tab owns its scroll position. The state and criteria
    // watcher live above the loading/empty/results branches: if they
    // were inside the results branch, a filter change made from an
    // empty state would lose the watcher and could restore the old
    // position for the new results. key(tab) restarts the watcher for
    // the restored tab without scrolling it to the top.
    key(uiState.tab) {
      val listState =
        rememberStableLazyListState("adult_search_${uiState.tab.name}_scroll")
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
                state.hasMoreResults &&
                !state.isLoading
            ) {
              viewModel.loadMore()
            }
          }
      }
      ScrollToTopOnCriteriaChange(
        listState = listState,
        criteria =
          listOf(
            uiState.query,
            uiState.selectedGenres,
            uiState.selectedCountries,
            uiState.selectedSources,
            uiState.selectedChannels,
          ),
      )
    Box(
      modifier = Modifier.weight(1f).fillMaxWidth(),
      contentAlignment = Alignment.TopCenter,
    ) {
      when {
        !isUnlocked -> {
          // The password dialog is on top; behind it a locked hint.
          Text(
            text = stringResource(R.string.adult_search_locked_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
          )
        }

        uiState.isCatalogLoading && uiState.results.isEmpty() -> {
          Column(modifier = Modifier.fillMaxWidth()) {
            MehrLottieLoadingBadge()
            PosterGridShimmerSkeleton(rows = 3)
          }
        }

        uiState.errorKind != AdultSearchErrorKind.NONE &&
          uiState.results.isEmpty() -> {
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
                // fix209 workA: honest wording per failure —
                // all sources dead / channel banned-or-removed
                // is not "turn on the VPN" and not "no results".
                text = stringResource(
                  when (uiState.errorKind) {
                    AdultSearchErrorKind.ALL_SOURCES_FAILED ->
                      R.string.adult_search_all_sources_failed_title
                    AdultSearchErrorKind.CHANNEL_UNAVAILABLE ->
                      R.string.adult_search_channel_unavailable_title
                    else -> R.string.adults_vpn_message
                  },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
              )
            }
            if (uiState.errorKind ==
              AdultSearchErrorKind.ALL_SOURCES_FAILED
            ) {
              Text(
                text = stringResource(
                  R.string
                    .adult_search_all_sources_failed_subtitle,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color =
                  MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
              )
            }
            if (uiState.errorKind ==
              AdultSearchErrorKind.CHANNEL_UNAVAILABLE
            ) {
              Text(
                text = stringResource(
                  R.string
                    .adult_search_channel_unavailable_subtitle,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color =
                  MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
              )
            }
            Button(onClick = viewModel::retry) {
              Text(text = stringResource(R.string.action_retry))
            }
            if (uiState.errorKind ==
              AdultSearchErrorKind.CHANNEL_UNAVAILABLE
            ) {
              Button(onClick = viewModel::clearAllFilters) {
                Text(
                  text = stringResource(
                    R.string.search_filter_reset,
                  ),
                )
              }
            }
          }
        }

        uiState.results.isEmpty() -> {
          val hasFilters =
            uiState.selectedGenres.isNotEmpty() ||
              uiState.selectedCountries.isNotEmpty() ||
              uiState.selectedChannels.isNotEmpty()
          // fix208: on the animation tab a picked channel may
          // simply have no animated content (a real-video
          // model) — say that, instead of the generic
          // "nothing found" that reads like a broken search.
          val animationChannelEmpty =
            uiState.tab == AdultSearchTab.ANIMATION &&
              uiState.selectedChannels.isNotEmpty()
          // fix209 workA: a sex-video channel that loads but
          // has nothing for these filters says so, instead of
          // the generic "no results" (fix208 animation twin).
          val sexChannelEmpty =
            uiState.tab == AdultSearchTab.SEX_VIDEO &&
              uiState.selectedChannels.isNotEmpty()
          MehrLottieEmptyState(
            title =
              stringResource(
                when {
                  animationChannelEmpty ->
                    R.string
                      .adult_search_animation_channel_empty_title
                  sexChannelEmpty ->
                    R.string.adult_search_channel_empty_title
                  else -> R.string.search_empty_title
                },
              ),
            subtitle =
              stringResource(
                when {
                  animationChannelEmpty ->
                    R.string
                      .adult_search_animation_channel_empty_subtitle
                  sexChannelEmpty ->
                    R.string
                      .adult_search_channel_empty_subtitle
                  else -> R.string.search_empty_subtitle
                },
              ),
            ctaLabel =
              if (hasFilters) {
                stringResource(R.string.search_filter_reset)
              } else {
                null
              },
            onCtaClick =
              if (hasFilters) {
                viewModel::clearAllFilters
              } else {
                null
              },
          )
        }

        else -> {
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("adult_search_results_list"),
            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            if (uiState.isLoading) {
              item(key = "adult_search_loading") { MehrLottieLoadingBadge() }
            }
            if (
              uiState.tab == AdultSearchTab.ANIMATION ||
                uiState.tab == AdultSearchTab.SEX_VIDEO
            ) {
              // Long descriptive titles: the wide 16:9 card shows
              // the full title (the poster grid cut it to 2 lines).
              itemsIndexed(
                items = uiState.results,
                key = { _, anime -> "adult_wide_${uiState.tab.name}_${anime.id}" },
              ) { _, anime ->
                val sharedKey = "adult_search_${uiState.tab.name}_poster_${anime.id}"
                AnimationWideCard(
                  anime = anime,
                  sharedKey = sharedKey,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onClick = { onOpenAnimeDetails(anime, sharedKey) },
                  modifier = Modifier.padding(horizontal = 16.dp),
                )
              }
            } else {
            val rows = gridRows
            itemsIndexed(
              items = rows,
              key = { _, row -> "adult_search_grid_${uiState.tab.name}_" + row.joinToString("_") { it.id.toString() } },
            ) { _, rowItems ->
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                rowItems.forEach { anime ->
                  val sharedKey = "adult_search_${uiState.tab.name}_poster_${anime.id}"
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
            }
          }
        }
      }
    }
    }
  }

}

private fun animationOptionItem(
  option: AnimationVocabularyOption,
  selected: Boolean,
  onToggle: () -> Unit,
): FilterSheetItem =
  FilterSheetItem(
    key = option.key,
    label = option.label,
    count =
      option.count.takeIf { it > 0L }
        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
    selected = selected,
    onToggle = onToggle,
    searchText = option.searchText,
  )

/**
 * fix199 work8 + fix203: the «چنل» trigger group, shared by
 * the three video tabs. Typing searches the cached vocabulary
 * AND live source suggestions (models included — a typed name
 * finds its profile even outside the popular index), merged
 * in the ViewModel; with externalQuery the list passed here
 * is already filtered/ranked, so the trigger must not filter
 * it again. The site name rides the chip label ONLY here in
 * the sheet; active chips outside show the name alone.
 * Picked-but-unlisted options stay pinned at the top so a
 * selection never becomes invisible. No chip cap: rendering
 * is incremental inside FilterTriggerGroup.
 */
@Composable
private fun ChannelFilterGroup(
  uiState: AdultSearchUiState,
  viewModel: AdultSearchViewModel,
) {
  val items =
    remember(
      uiState.channelSuggestions,
      uiState.draftChannels,
      uiState.tab,
    ) {
      val suggestionKeys =
        uiState.channelSuggestions.map { it.key }.toSet()
      val pinned =
        uiState.draftChannels.filter { it.key !in suggestionKeys }
      (pinned + uiState.channelSuggestions).map { option ->
        FilterSheetItem(
          key = option.key,
          label = option.label + " · " + option.sourceLabel,
          count = option.count,
          // fix208: selected by key, like the toggle.
          selected =
            uiState.draftChannels.any { it.key == option.key },
          onToggle = { viewModel.toggleDraftChannel(option) },
          searchText =
            option.label + " " + option.sourceLabel + " " +
              option.slug.replace('-', ' ').replace('.', ' '),
        )
      }
    }
  FilterTriggerGroup(
    title = stringResource(R.string.adult_search_filter_channel),
    icon = FilterTriggerIcon.SOURCE,
    selectedCount =
      uiState.draftChannels.distinctBy { it.key }.size,
    stateKey = "adult_channel_${uiState.tab.name.lowercase()}",
    searchHint =
      stringResource(R.string.adult_search_filter_channel_hint),
    emptyText =
      stringResource(R.string.adult_search_no_channels),
    externalQuery = uiState.channelQuery,
    onExternalQueryChange = viewModel::setChannelQuery,
    isLoading =
      uiState.isChannelVocabularyLoading ||
        uiState.isChannelSuggestLoading,
    loadingText =
      stringResource(R.string.adult_search_channels_loading),
    // fix209: select-all picks the shown results only and
    // disables past the cap (a blank query shows the whole
    // vocabulary — selecting that would hang the sheet);
    // clear empties the channel draft alone, other groups
    // keep their picks (sheet reset still clears all).
    selectAllLabel =
      stringResource(R.string.adult_search_channel_select_all),
    clearAllLabel =
      stringResource(R.string.adult_search_channel_clear),
    onSelectAll = viewModel::selectAllDraftChannels,
    onClearAll = viewModel::clearDraftChannels,
    selectAllEnabled =
      uiState.channelSuggestions.size in
        1..MAX_SELECT_ALL_CHANNELS,
    clearAllEnabled = uiState.draftChannels.isNotEmpty(),
    items = items,
  )
}

@Composable
private fun AnimationFilterGroups(
  uiState: AdultSearchUiState,
  viewModel: AdultSearchViewModel,
) {
  val groups =
    listOf(
      Triple(
        AnimationVocabularyGroup.STYLE,
        R.string.animation_filter_style,
        "animation_style",
      ),
      Triple(
        AnimationVocabularyGroup.CONTENT,
        R.string.animation_filter_content,
        "animation_content",
      ),
      Triple(
        AnimationVocabularyGroup.THEME,
        R.string.animation_filter_theme,
        "animation_theme",
      ),
    )
  for ((group, titleRes, stateKey) in groups) {
    val options =
      uiState.animationPopularOptions.filter { it.group == group }
    FilterTriggerGroup(
      title = stringResource(titleRes),
      icon = FilterTriggerIcon.GENRE,
      selectedCount =
        uiState.draftAnimationOptions.values.count { it.group == group },
      stateKey = stateKey,
      searchHint =
        stringResource(R.string.animation_vocabulary_search_hint),
      emptyText = stringResource(R.string.animation_vocabulary_empty),
      items =
        options.map { option ->
          animationOptionItem(
            option = option,
            selected = option.key in uiState.draftGenres,
            onToggle = { viewModel.toggleDraftAnimationOption(option) },
          )
        },
    )
  }
  val suggestionKeys =
    uiState.animationVocabularySuggestions.map { it.key }.toSet()
  val pinned =
    uiState.draftAnimationOptions.values
      .filter { it.key !in suggestionKeys }
  val allOptions = pinned + uiState.animationVocabularySuggestions
  FilterTriggerGroup(
    title = stringResource(R.string.animation_filter_all_tags),
    icon = FilterTriggerIcon.GENRE,
    selectedCount = uiState.draftGenres.size,
    stateKey = "animation_all_tags",
    searchHint = stringResource(R.string.animation_vocabulary_search_hint),
    emptyText = stringResource(R.string.animation_vocabulary_empty),
    externalQuery = uiState.animationVocabularyQuery,
    onExternalQueryChange = viewModel::setAnimationVocabularyQuery,
    isLoading = uiState.isAnimationVocabularyLoading,
    loadingText = stringResource(R.string.animation_vocabulary_loading),
    items =
      allOptions.map { option ->
        animationOptionItem(
          option = option,
          selected = option.key in uiState.draftGenres,
          onToggle = { viewModel.toggleDraftAnimationOption(option) },
        )
      },
  )
}

/**
 * 1.0.35: the search-side switch (هنتای | فیلم ۱۸+). Same pill
 * pattern as the details Related/Similar switch: two equal pills,
 * the selected one filled with the primary color.
 */
@Composable
private fun AdultSearchTabSwitch(
  selected: AdultSearchTab,
  onSelect: (AdultSearchTab) -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    for (tab in AdultSearchTab.entries) {
      val isSelected = tab == selected
      val containerColor by
        animateColorAsState(
          targetValue =
            if (isSelected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceContainerLow,
          animationSpec = spring(),
          label = "adult_search_tab_bg",
        )
      val textColor by
        animateColorAsState(
          targetValue =
            if (isSelected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurface,
          animationSpec = spring(),
          label = "adult_search_tab_text",
        )
      Surface(
        onClick = { onSelect(tab) },
        shape = RoundedCornerShape(100.dp),
        color = containerColor,
        modifier =
          Modifier.weight(1f)
            .testTag("adult_search_tab_${tab.name.lowercase()}"),
      ) {
        Text(
          text =
            stringResource(
              when (tab) {
                AdultSearchTab.HENTAI -> R.string.adult_search_tab_hentai
                AdultSearchTab.SEX_VIDEO -> R.string.adult_search_tab_sex_video
                AdultSearchTab.COMIC -> R.string.comics_title
                AdultSearchTab.ANIMATION -> R.string.animation_title
              },
            ),
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          color = textColor,
          textAlign = TextAlign.Center,
          maxLines = 1,
          modifier = Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
        )
      }
    }
  }
}

/**
 * 1.0.40: the display name of a sex-video source, used ONLY by the
 * adult-search source filter (picker chips + active chips). Real
 * site names appear nowhere else in the UI — never on video cards,
 * home rows or section pages (standing rule; Amin 2026-12-04
 * explicitly allowed them in the filter picker only, so he can pick
 * one site and see only its videos). Order is the fixed best-first
 * merge order.
 */
private fun sexVideoSourceDisplayName(source: SexVideoSource): String =
  when (source) {
    SexVideoSource.PORNHUB -> "Pornhub"
    SexVideoSource.REDTUBE -> "RedTube"
    SexVideoSource.EPORNER -> "Eporner"
    SexVideoSource.HQPORNER -> "HQPorner"
    SexVideoSource.FREEPORNVIDEOS -> "FreePornVideos"
    SexVideoSource.XVIDEOS -> "XVideos"
    SexVideoSource.XNXX -> "XNXX"
    SexVideoSource.XHAMSTER -> "xHamster"
    SexVideoSource.PORNTREX -> "PornTrex"
    SexVideoSource.YOUJIZZ -> "YouJizz"
    SexVideoSource.TUBE8 -> "Tube8"
    SexVideoSource.THUMBZILLA -> "Thumbzilla"
    SexVideoSource.TNAFLIX -> "TNAFlix"
  }
