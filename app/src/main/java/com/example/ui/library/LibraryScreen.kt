@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.Anime
import com.example.domain.model.ComicContinueReading
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.DownloadStatus
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.WatchlistAnime
import com.example.domain.model.WatchlistStatus
import com.example.domain.repository.EpisodeProgress
import com.example.ui.comic.ComicCoverImage
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.ScrollToTopOnCriteriaChange
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.components.AdultsPasswordDialog
import com.example.ui.home.components.AnimePosterGridCard
import com.example.ui.comic.comicDownloadStatusText
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.PosterGridShimmerSkeleton
import com.example.ui.home.components.ProgressRingBadge
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianNumber
import com.example.ui.navigation.LibraryTab
import com.example.ui.theme.GlassBackground
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import com.example.ui.components.PosterImage

@Composable
fun LibraryScreen(
  viewModel: LibraryViewModel,
  initialTab: LibraryTab = LibraryTab.WATCHLIST,
  // fix230/fix252: (id, sharedKey, seedTitle, seedPosterUrl,
  // seedPosterAlternates, seedTitleAlternates).
  onOpenAnimeDetails:
    (Int, String, String?, String?, List<String>, List<String>) -> Unit,
  onDiscoverAnimeClick: () -> Unit = {},
  // 1.0.50: "رمز رو بلد نیستم" in the adults password dialog — same
  // Telegram link as the home Adults section and the adults search.
  onDontKnowPassword: () -> Unit = {},
  // 1.0.71: comic history — tap continues reading in the reader.
  onOpenComicReader: (comicId: String, chapterId: String, page: Int) -> Unit =
    { _, _, _ -> },
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  modifier: Modifier = Modifier,
) {
  val watchlist by viewModel.watchlist.collectAsStateWithLifecycle()
  val historyItems by viewModel.continueWatching.collectAsStateWithLifecycle()
  // 1.0.50: adults halves of both lists + the adults-view gate state.
  val adultWatchlist by viewModel.adultWatchlist.collectAsStateWithLifecycle()
  val adultHistory by viewModel.adultContinueWatching.collectAsStateWithLifecycle()
  // 1.0.71: adults history split — هنتای | فیلم ۱۸+ | کمیک.
  val hentaiHistory by viewModel.hentaiHistory.collectAsStateWithLifecycle()
  val sexVideoHistory by viewModel.sexVideoHistory.collectAsStateWithLifecycle()
  val animationHistory by viewModel.animationHistory.collectAsStateWithLifecycle()
  val comicHistory by viewModel.comicHistory.collectAsStateWithLifecycle()
  val comicDownloads by viewModel.comicDownloads.collectAsStateWithLifecycle()
  val adultsHistoryKind by viewModel.adultsHistoryKind.collectAsStateWithLifecycle()
  val adultsView by viewModel.adultsView.collectAsStateWithLifecycle()
  val showAdultsPasswordDialog by viewModel.showAdultsPasswordDialog.collectAsStateWithLifecycle()
  val adultsPasswordError by viewModel.adultsPasswordError.collectAsStateWithLifecycle()
  // 1.0.50: the list actually on screen — the adults half while an
  // adults view is open, the normal list otherwise. Every consumer
  // below (header counts, background poster, grid/list, removal)
  // reads these, never the raw normal lists.
  val activeWatchlist = if (adultsView == LibraryAdultsView.WATCHLIST) adultWatchlist else watchlist
  val activeHistory =
    when {
      adultsView != LibraryAdultsView.HISTORY -> historyItems
      adultsHistoryKind == AdultsHistoryKind.HENTAI -> hentaiHistory
      adultsHistoryKind == AdultsHistoryKind.SEX_VIDEO -> sexVideoHistory
      adultsHistoryKind == AdultsHistoryKind.ANIMATION -> animationHistory
      else -> adultHistory
    }
  // 1.0.20: progress rings — completed-episode counts + known totals per
  // anime (real data only; an anime with no rows or no known total gets
  // no ring — see libraryRingFraction).
  val episodeProgressCounts by viewModel.episodeProgressCounts.collectAsStateWithLifecycle()
  val totalEpisodesById by viewModel.totalEpisodesById.collectAsStateWithLifecycle()
  val sortMode by viewModel.sortMode.collectAsStateWithLifecycle()
  // 1.0.5: library-status filter (watchlist tab only) + per-status counts.
  val statusFilter by viewModel.statusFilter.collectAsStateWithLifecycle()
  val statusCounts by viewModel.statusCounts.collectAsStateWithLifecycle()
  // Both survive rotation: the tab (enum is saveable) and the pending removal,
  // which is keyed by anime id and resolved against the current list.
  // fix191: the tab is NOT keyed on initialTab — keying it (plus the
  // effect below) reset the tab to the route's initial tab every
  // time this composition was recreated (returning from details,
  // recreation), so entering the adults history from the history
  // tab landed back on the watchlist. initialTab is a one-time
  // navigation intent: applied only when it actually changes.
  var selectedTab by rememberSaveable { mutableStateOf(initialTab) }
  var appliedInitialTab by rememberSaveable { mutableStateOf(initialTab) }
  var pendingRemovalId by rememberSaveable { mutableStateOf<Int?>(null) }
  // Every library list owns a stable scroll state: normal/adult
  // watchlist, normal/adult history kinds, and comic history. The
  // LazyColumns used to create an implicit state inside conditional
  // tab branches, so opening details and returning landed at the top.
  val watchlistListState =
    rememberStableLazyListState("library_watchlist_${adultsView.name}_scroll")
  val historyListState =
    rememberStableLazyListState(
      "library_history_${adultsView.name}_${adultsHistoryKind.name}_scroll"
    )
  val comicHistoryListState =
    rememberStableLazyListState("library_comic_history_scroll")
  key(adultsView) {
    ScrollToTopOnCriteriaChange(
      listState = watchlistListState,
      criteria = listOf(statusFilter, sortMode),
    )
  }
  key(adultsView, adultsHistoryKind) {
    ScrollToTopOnCriteriaChange(
      listState = historyListState,
      criteria = sortMode,
    )
  }
  val pendingRemoval = activeWatchlist?.firstOrNull { it.animeId == pendingRemovalId }

  // 1.0.50: system back closes an open adults view instead of
  // leaving the Library; switching tabs closes it too, so an adults
  // view can never linger on the wrong tab.
  BackHandler(enabled = adultsView != LibraryAdultsView.NONE) {
    viewModel.onAdultsViewClosed()
  }

  LaunchedEffect(initialTab) {
    if (initialTab != appliedInitialTab) {
      appliedInitialTab = initialTab
      selectedTab = initialTab
      viewModel.onAdultsViewClosed()
    }
  }

  // fix191: an open adults view always owns its tab — entering the
  // adults history shows the history tab, the adults watchlist the
  // watchlist tab, whatever path flipped the tab before.
  LaunchedEffect(adultsView) {
    when (adultsView) {
      LibraryAdultsView.HISTORY -> selectedTab = LibraryTab.HISTORY
      LibraryAdultsView.WATCHLIST -> selectedTab = LibraryTab.WATCHLIST
      LibraryAdultsView.NONE -> Unit
    }
  }

  // 1.0.20 (Glass): live blurred poster behind the library — first
  // watchlist cover on the watchlist tab, first history cover on the
  // history tab; null (plain Glass colour) while loading or empty.
  // 1.0.50: in an adults view the first ADULT cover is used — the
  // view itself is password-gated, so that is the point.
  val libraryPosterUrl =
    if (selectedTab == LibraryTab.WATCHLIST) activeWatchlist?.firstOrNull()?.coverImageUrl
    else activeHistory?.firstOrNull()?.coverImageUrl
  GlassBackground(
    posterUrl = libraryPosterUrl,
    modifier = modifier,
  ) {
  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    Column(
      modifier = Modifier.fillMaxSize().widthIn(max = 760.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      LibraryHeaderAndTabs(
        selectedTab = selectedTab,
        watchlistCount = activeWatchlist?.size ?: 0,
        historyCount =
          if (
            adultsView == LibraryAdultsView.HISTORY &&
              adultsHistoryKind == AdultsHistoryKind.COMIC
          ) {
            comicHistory.size
          } else {
            activeHistory?.size ?: 0
          },
        onSelectTab = {
          selectedTab = it
          viewModel.onAdultsViewClosed()
        },
      )

      LibrarySortRow(
        selectedMode = sortMode,
        onSelectMode = viewModel::setSortMode,
      )

      // 1.0.5: status chips — watchlist tab only; the history tab has no
      // statuses to filter by. 1.0.50: hidden in the adults watchlist
      // view — the counts are normal-only and the adults list ignores
      // the status filter.
      if (selectedTab == LibraryTab.WATCHLIST && adultsView == LibraryAdultsView.NONE) {
        LibraryStatusFilterRow(
          selectedStatus = statusFilter,
          // "All" count is the unfiltered total, not the filtered list size.
          totalCount = statusCounts.values.sum(),
          counts = statusCounts,
          // 1.0.6: statusCounts starts as emptyMap, so before the first
          // database emission the chips would read "همه (۰)" while the
          // list below still shows its shimmer. The watchlist flow is
          // null until that first emission, so it is the loading signal:
          // hide the (false) zeros until the real counts arrive.
          showCounts = watchlist != null,
          onSelectStatus = viewModel::setStatusFilter,
        )
      }

      // 1.0.50: adults entries — one per tab, behind the password
      // gate. In an adults view this spot shows the back header
      // instead, so the entry can never sit above an open adults list.
      if (adultsView != LibraryAdultsView.NONE) {
        LibraryAdultsViewHeader(
          title =
            stringResource(
              if (adultsView == LibraryAdultsView.WATCHLIST) R.string.library_adults_watchlist_entry
              else R.string.library_adults_history_entry
            ),
          onBack = viewModel::onAdultsViewClosed,
        )
      } else {
        LibraryAdultsEntryRow(
          label =
            stringResource(
              if (selectedTab == LibraryTab.WATCHLIST) R.string.library_adults_watchlist_entry
              else R.string.library_adults_history_entry
            ),
          onClick =
            if (selectedTab == LibraryTab.WATCHLIST) viewModel::onAdultsWatchlistClicked
            else viewModel::onAdultsHistoryClicked,
        )
      }

      // 1.0.71: the three adults-history buttons — each list is
      // only its own kind, last viewed first, never mixed.
      if (adultsView == LibraryAdultsView.HISTORY) {
        AdultsHistoryKindRow(
          selected = adultsHistoryKind,
          onSelect = viewModel::setAdultsHistoryKind,
        )
      }

      when (selectedTab) {
        LibraryTab.WATCHLIST -> {
          val list = activeWatchlist
          if (list == null) {
            // First load: shimmer, not a false empty state.
            Box(
              modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 24.dp),
              contentAlignment = Alignment.TopCenter,
            ) {
              PosterGridShimmerSkeleton(rows = 3)
            }
          } else if (list.isEmpty()) {
            // 1.0.5: a status filter that matches nothing is a different
            // empty state from an empty watchlist — its CTA clears the
            // filter instead of sending the user off to discover anime.
            // 1.0.50: the adults view ignores the status filter, so a
            // stale filter must never trigger this state there.
            if (statusFilter != null && adultsView == LibraryAdultsView.NONE) {
              Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 24.dp),
                contentAlignment = Alignment.Center,
              ) {
                MehrLottieEmptyState(
                  title = stringResource(R.string.library_filter_empty),
                  subtitle = stringResource(R.string.library_filter_empty_subtitle),
                  ctaLabel = stringResource(R.string.library_filter_show_all),
                  onCtaClick = { viewModel.setStatusFilter(null) },
                  modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp).testTag("library_filter_empty_state"),
                )
              }
            } else if (adultsView == LibraryAdultsView.WATCHLIST) {
              // 1.0.50: empty adults watchlist — no discover CTA: the
              // adults view must never send the user to normal anime.
              Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 24.dp),
                contentAlignment = Alignment.Center,
              ) {
                MehrLottieEmptyState(
                  title = stringResource(R.string.library_adults_watchlist_empty),
                  subtitle = stringResource(R.string.library_adults_watchlist_empty_subtitle),
                  ctaLabel = null,
                  onCtaClick = null,
                  modifier =
                    Modifier.fillMaxWidth().widthIn(max = 520.dp).testTag("library_adults_watchlist_empty_state"),
                )
              }
            } else {
              Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 24.dp),
                contentAlignment = Alignment.Center,
              ) {
                MehrLottieEmptyState(
                  title = stringResource(R.string.library_empty_title),
                  subtitle = stringResource(R.string.empty_state_discover_message),
                  ctaLabel = stringResource(R.string.empty_state_discover_cta),
                  onCtaClick = onDiscoverAnimeClick,
                  modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp).testTag("library_empty_state"),
                )
              }
            }
          } else {
            val chunkedRows = list.chunked(3)
            LazyColumn(
              state = watchlistListState,
              modifier = Modifier.weight(1f).fillMaxWidth().testTag("library_grid"),
              contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
              verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
              item(key = "library_hint") {
                Text(
                  text = stringResource(R.string.library_hint_long_press),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.padding(horizontal = 16.dp),
                )
              }

              items(
                items = chunkedRows,
                key = { row -> "lib_row_" + row.joinToString("_") { it.animeId.toString() } },
              ) { rowItems ->
                Row(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                  horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                  rowItems.forEach { item ->
                    val sharedKey = "library_poster_${item.animeId}"
                    val anime = item.toAnimeCardModel()
                    AnimePosterGridCard(
                      anime = anime,
                      showEpisodeBadge = false,
                      sharedKey = sharedKey,
                      sharedTransitionScope = sharedTransitionScope,
                      animatedVisibilityScope = animatedVisibilityScope,
                      onClick = {
                        onOpenAnimeDetails(
                          item.animeId,
                          sharedKey,
                          item.title,
                          item.coverImageUrl,
                          // fix252: the saved banner is the
                          // card's known alternate poster, and
                          // the saved English/romaji titles are
                          // its alternate titles.
                          listOfNotNull(item.bannerImageUrl),
                          listOfNotNull(
                            item.englishTitle,
                            item.romajiTitle,
                          ),
                        )
                      },
                      onLongClick = { pendingRemovalId = item.animeId },
                      onRemoveClick = { pendingRemovalId = item.animeId },
                      // 1.0.20: progress ring — watched/total episodes,
                      // real data only (null = no ring).
                      progressRingFraction =
                        libraryRingFraction(
                          watchedCompleted = episodeProgressCounts[item.animeId],
                          totalEpisodes = totalEpisodesById[item.animeId],
                        ),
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

        LibraryTab.HISTORY -> {
          if (
            adultsView == LibraryAdultsView.HISTORY &&
              adultsHistoryKind == AdultsHistoryKind.COMIC
          ) {
            ComicHistoryList(
              listState = comicHistoryListState,
              items = comicHistory,
              downloads = comicDownloads,
              onOpenComicReader = onOpenComicReader,
              onRemove = viewModel::removeComicFromHistory,
              modifier = Modifier.weight(1f),
            )
          } else {
          val history = activeHistory
          if (history == null) {
            // First load: shimmer, not a false empty state.
            Box(
              modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 24.dp),
              contentAlignment = Alignment.TopCenter,
            ) {
              PosterGridShimmerSkeleton(rows = 3)
            }
          } else if (history.isEmpty()) {
            Box(
              modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 24.dp),
              contentAlignment = Alignment.Center,
            ) {
              MehrLottieEmptyState(
                // 1.0.50: empty adults history — its own copy, no
                // discover CTA (same rule as the adults watchlist).
                title =
                  stringResource(
                    if (adultsView == LibraryAdultsView.HISTORY) R.string.library_adults_history_empty
                    else R.string.library_history_empty_title
                  ),
                subtitle =
                  stringResource(
                    if (adultsView == LibraryAdultsView.HISTORY) R.string.library_adults_history_empty_subtitle
                    else R.string.empty_state_discover_message
                  ),
                ctaLabel = if (adultsView == LibraryAdultsView.HISTORY) null else stringResource(R.string.empty_state_discover_cta),
                onCtaClick = if (adultsView == LibraryAdultsView.HISTORY) null else onDiscoverAnimeClick,
                modifier =
                  Modifier.fillMaxWidth().widthIn(max = 520.dp)
                    .testTag(
                      if (adultsView == LibraryAdultsView.HISTORY) "library_adults_history_empty_state"
                      else "library_history_empty_state"
                    ),
              )
            }
          } else {
            LazyColumn(
              state = historyListState,
              modifier = Modifier.weight(1f).fillMaxWidth().testTag("library_history_list"),
              contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
              verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              // 1.0.50: no clear-all in the adults history view — it
              // clears EVERYTHING (normal history too), which is not
              // what the user asked for inside the adults view.
              if (adultsView == LibraryAdultsView.NONE) {
                item(key = "history_actions_row") {
                Row(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                  horizontalArrangement = Arrangement.End,
                ) {
                  TextButton(
                    onClick = viewModel::clearWatchHistory,
                    modifier =
                      Modifier.minimumInteractiveComponentSize().testTag("library_clear_history"),
                  ) {
                    Text(
                      text = stringResource(R.string.library_history_clear_all),
                      color = MaterialTheme.colorScheme.error,
                      style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    )
                  }
                }
              }
              }

              items(items = history, key = { "hist_${it.animeId}" }) { progress ->
                val sharedKey = "history_poster_${progress.animeId}"
                LibraryHistoryCard(
                  progress = progress,
                  // 1.0.20: progress ring — watched/total episodes,
                  // real data only (null = no ring). The total comes
                  // from the watchlist map: history items carry none.
                  ringFraction =
                    libraryRingFraction(
                      watchedCompleted = episodeProgressCounts[progress.animeId],
                      totalEpisodes = totalEpisodesById[progress.animeId],
                    ),
                  onClick = {
                    onOpenAnimeDetails(
                      progress.animeId,
                      sharedKey,
                      progress.animeTitle,
                      progress.coverImageUrl,
                      // A history row knows no alternates; the
                      // registry merge keeps any richer seed
                      // already known for this id.
                      emptyList(),
                      emptyList(),
                    )
                  },
                  onRemove = { viewModel.removeFromHistory(progress.animeId) },
                )
              }
            }
          }
          }
        }
      }
    }

    val removalTarget = pendingRemoval
    if (removalTarget != null) {
      AlertDialog(
        onDismissRequest = { pendingRemovalId = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = {
          Text(
            text = stringResource(R.string.library_remove_dialog_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          )
        },
        text = {
          Text(
            text = stringResource(R.string.library_remove_dialog_msg, removalTarget.title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        confirmButton = {
          Button(
            onClick = {
              viewModel.removeFromWatchlist(removalTarget.animeId)
              pendingRemovalId = null
            },
            shape = RoundedCornerShape(100.dp),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
              ),
            modifier = Modifier.minimumInteractiveComponentSize().testTag("library_confirm_remove"),
          ) {
            Text(text = stringResource(R.string.library_action_remove))
          }
        },
        dismissButton = {
          TextButton(
            onClick = { pendingRemovalId = null },
            modifier = Modifier.minimumInteractiveComponentSize().testTag("library_cancel_remove"),
          ) {
            Text(text = stringResource(R.string.action_cancel))
          }
        },
      )
    }

    // 1.0.50: the adults password dialog — the same dialog (and the
    // same fixed password) as the home Adults section and the adults
    // search. A correct password opens the pending adults view.
    if (showAdultsPasswordDialog) {
      AdultsPasswordDialog(
        error = adultsPasswordError,
        onConfirm = viewModel::onAdultsPasswordEntered,
        onDismiss = viewModel::onAdultsPasswordDialogDismissed,
        onDontKnowPassword = onDontKnowPassword,
      )
    }
  }
  }
}

@Composable
private fun LibraryHeaderAndTabs(
  selectedTab: LibraryTab,
  watchlistCount: Int,
  historyCount: Int,
  onSelectTab: (LibraryTab) -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  val activeCount = if (selectedTab == LibraryTab.WATCHLIST) watchlistCount else historyCount

  Column(
    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      HomeSectionHeader(
        title = stringResource(R.string.library_title),
        showSeeAll = false,
        modifier = Modifier.weight(1f),
      )
      Surface(
        shape = RoundedCornerShape(100.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
      ) {
        Text(
          text = stringResource(R.string.library_count_label, toPersianNumber(activeCount)),
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
      }
    }

    Surface(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp)
          // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
          .glassBackdropBlur(shape = RoundedCornerShape(100.dp)),
      shape = RoundedCornerShape(100.dp),
      color = mehrColors.glassSurface,
      border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.42f)),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        val tabs =
          listOf(
            LibraryTab.WATCHLIST to stringResource(R.string.library_tab_watchlist),
            LibraryTab.HISTORY to stringResource(R.string.library_tab_history),
          )
        tabs.forEach { (tab, label) ->
          val selected = tab == selectedTab
          val bgColor by
            animateColorAsState(
              targetValue =
                if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surface.copy(alpha = 0f),
              label = "lib_tab_bg_${tab.name}",
            )
          val textColor by
            animateColorAsState(
              targetValue =
                if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurfaceVariant,
              label = "lib_tab_text_${tab.name}",
            )
          Box(
            modifier =
              Modifier.weight(1f)
                .minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(100.dp))
                .background(bgColor)
                .clickable { onSelectTab(tab) }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("library_tab_${tab.name.lowercase()}"),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = label,
              style =
                MaterialTheme.typography.labelLarge.copy(
                  fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                ),
              color = textColor,
              maxLines = 1,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun LibrarySortRow(
  selectedMode: LibrarySortMode,
  onSelectMode: (LibrarySortMode) -> Unit,
  modifier: Modifier = Modifier,
) {
  val options =
    listOf(
      LibrarySortMode.RECENTLY_ADDED to stringResource(R.string.library_sort_recent),
      LibrarySortMode.TITLE to stringResource(R.string.library_sort_title),
    )
  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    options.forEach { (mode, label) ->
      val selected = mode == selectedMode
      Surface(
        modifier =
          Modifier.minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(100.dp))
            .clickable { onSelectMode(mode) }
            .testTag("library_sort_${mode.name.lowercase()}"),
        shape = RoundedCornerShape(100.dp),
        color =
          if (selected) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.surfaceContainerLow,
        border =
          if (selected) null
          else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Box(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = label,
            style =
              MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
              ),
            color =
              if (selected) MaterialTheme.colorScheme.onPrimary
              else MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

/**
 * 1.0.5: library-status filter chips ("همه" + the five statuses), same
 * pill style as [LibrarySortRow]. Horizontally scrollable — five
 * statuses plus "all" do not fit in one row on a narrow phone. Counts
 * are the per-status totals of the whole watchlist.
 */
@Composable
private fun LibraryStatusFilterRow(
  selectedStatus: WatchlistStatus?,
  totalCount: Int,
  counts: Map<WatchlistStatus, Int>,
  onSelectStatus: (WatchlistStatus?) -> Unit,
  modifier: Modifier = Modifier,
  // 1.0.6: false while the counts have not loaded yet (first database
  // emission still pending) — the chips then show the bare label with
  // no count, instead of a false "(۰)". A genuinely empty watchlist
  // still shows real zeros once loaded (showCounts = true then).
  showCounts: Boolean = true,
) {
  val options: List<Pair<WatchlistStatus?, Int>> =
    listOf(null to totalCount) +
      WatchlistStatus.entries.map { it to (counts[it] ?: 0) }
  Row(
    modifier =
      modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    options.forEach { (status, count) ->
      val selected = status == selectedStatus
      val label =
        if (status == null) {
          stringResource(R.string.library_status_all)
        } else {
          stringResource(status.labelRes)
        }
      Surface(
        modifier =
          Modifier.minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(100.dp))
            .clickable { onSelectStatus(status) }
            .testTag(
              "library_status_filter_${status?.name?.lowercase() ?: "all"}"
            ),
        shape = RoundedCornerShape(100.dp),
        color =
          if (selected) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.surfaceContainerLow,
        border =
          if (selected) null
          else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Box(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = if (showCounts) "$label (${toPersianNumber(count)})" else label,
            style =
              MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
              ),
            color =
              if (selected) MaterialTheme.colorScheme.onPrimary
              else MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

@Composable
private fun LibraryHistoryCard(
  progress: ContinueWatchingProgress,
  ringFraction: Float?,
  onClick: () -> Unit,
  onRemove: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  val cardShape = RoundedCornerShape(20.dp)
  val percent = (progress.progressFraction * 100).toInt().coerceIn(0, 100)

  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp)
        .clip(cardShape)
        .clickable(onClick = onClick)
        .testTag("history_card_${progress.animeId}"),
        // 1.0.20 (performance): NO backdrop blur here — this card
        // scrolls in a LazyColumn, and a Haze blur pass per visible
        // row per scroll frame is real jank. The translucent
        // glassSurface fill below is the light approximation: still
        // glassy, no live blur.
    shape = cardShape,
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.42f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier = Modifier.width(64.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
      ) {
        val posterPlaceholder = rememberPosterPlaceholderPainter()
        // fix230: repaired host + sequential fallback.
        PosterImage(
          candidates = listOf(progress.coverImageUrl),
          contentDescription = progress.animeTitle,
          contentScale = ContentScale.Crop,
          placeholder = posterPlaceholder,
          modifier = Modifier.fillMaxSize(),
        )
        Surface(
          modifier = Modifier.size(30.dp),
          shape = CircleShape,
          color = MaterialTheme.colorScheme.primary.copy(alpha = 0.92f),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Rounded.PlayArrow,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimary,
              modifier = Modifier.size(18.dp),
            )
          }
        }
        // 1.0.20: progress ring badge at the poster's bottom-end corner
        // — real watched/total episode data only (null draws nothing).
        // Arc only, no number: the card's bar already shows a (different)
        // percent — the position inside the current episode.
        ringFraction?.let { fraction ->
          ProgressRingBadge(
            fraction = fraction,
            showPercent = false,
            badgeSize = 28.dp,
            strokeWidth = 2.5.dp,
            modifier =
              Modifier.align(Alignment.BottomEnd)
                .padding(4.dp)
                .testTag("history_progress_ring_${progress.animeId}"),
          )
        }
      }

      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = progress.animeTitle,
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text =
            progress.episodeTitle.ifBlank {
              stringResource(
                R.string.continue_episode_label,
                toPersianNumber(progress.episodeNumber),
              )
            },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.primary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        // 0% draws as 0% — a minimum width is only applied when there is
        // real progress to show.
        Box(
          modifier =
            Modifier.fillMaxWidth()
              .height(5.dp)
              .clip(RoundedCornerShape(100.dp))
              .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        ) {
          val progressFraction = progress.progressFraction.coerceIn(0f, 1f)
          val barModifier =
            if (progressFraction > 0f) {
              Modifier.fillMaxWidth(progressFraction).widthIn(min = 6.dp)
            } else {
              Modifier.fillMaxWidth(0f)
            }
          Box(
            modifier =
              barModifier
                .fillMaxHeight()
                .clip(RoundedCornerShape(100.dp))
                .background(MaterialTheme.colorScheme.primary)
          )
        }
        Text(
          text = stringResource(R.string.continue_watched_percent, toPersianNumber(percent)),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 1.0.5: "watched" tick — the current episode counts as watched
        // at WATCHED_THRESHOLD_PERCENT (85%), the same read-time cut-off
        // as the details episode tick and the home "next episode" row.
        // The player save path is untouched; only this mapping changes.
        if (progress.progressFraction * 100f >= EpisodeProgress.WATCHED_THRESHOLD_PERCENT) {
          Surface(
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
          ) {
            Text(
              text = stringResource(R.string.details_episode_watched),
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            )
          }
        }
      }

      IconButton(
        onClick = onRemove,
        modifier =
          Modifier.minimumInteractiveComponentSize().testTag("history_remove_${progress.animeId}"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Delete,
          contentDescription = stringResource(R.string.library_action_remove),
          tint = MaterialTheme.colorScheme.error,
        )
      }
    }
  }
}

// 1.0.20: library progress ring — watched episodes / total episodes,
// real data only. Null = no ring: no episode-progress rows for the anime
// (watched == 0 or unknown), or no known total (episodesCount null —
// ongoing/unknown-length titles). Never a fake 0% or 100%. A watched
// count above the stored total (stale total, multi-season) caps at a
// full ring: the user has watched at least the known total.
private fun libraryRingFraction(watchedCompleted: Int?, totalEpisodes: Int?): Float? {
  if (watchedCompleted == null || watchedCompleted <= 0) return null
  val total = totalEpisodes?.takeIf { it > 0 } ?: return null
  return (watchedCompleted.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

// NOTE (m-H4, not fully fixable here): WatchlistAnime does not store
// seasonYear, season, nextAiringEpisode or accentColorHex, so library cards
// cannot carry them — they are only saved by the data layer when an anime is
// added to the watchlist. Until those fields are added to WatchlistAnime (and
// saved at toggle time), this mapping copies everything that exists.
private fun WatchlistAnime.toAnimeCardModel(): Anime =
  Anime(
    id = animeId,
    romajiTitle = romajiTitle,
    englishTitle = englishTitle,
    displayTitle = title,
    format = format,
    status = status,
    episodesCount = episodesCount,
    averageScore = averageScore,
    genres = genres,
    coverImageUrl = coverImageUrl,
    bannerImageUrl = bannerImageUrl,
  )

/**
 * 1.0.50: the adults entry row — one per Library tab (watchlist /
 * history). A clearly marked, lock-gated row: tapping it opens the
 * adults half of that list behind the password gate (or straight
 * away when the session is already unlocked). The "۱۸+" pill marks
 * it as adult at a glance; the row itself shows no titles, no
 * posters, no counts — nothing adult leaks before the gate.
 */
@Composable
private fun LibraryAdultsEntryRow(
  label: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .clip(RoundedCornerShape(20.dp))
        .clickable(onClick = onClick)
        .testTag("library_adults_entry"),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.42f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = Icons.Rounded.Lock,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(20.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.weight(1f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Surface(
        shape = RoundedCornerShape(100.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
      ) {
        Text(
          text = "۱۸+",
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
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
}

/**
 * 1.0.50: the header of an open adults view — back arrow + the
 * adults list title. Sits where the entry row was, so the entry can
 * never sit above an open adults list.
 */
@Composable
private fun LibraryAdultsViewHeader(
  title: String,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    IconButton(
      onClick = onBack,
      modifier = Modifier.minimumInteractiveComponentSize().testTag("library_adults_back"),
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
        contentDescription = stringResource(R.string.cd_back),
        tint = MaterialTheme.colorScheme.onSurface,
      )
    }
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
      color = MaterialTheme.colorScheme.onSurface,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

/**
 * 1.0.71: هنتای | فیلم ۱۸+ | کمیک — the adults-history kind
 * switch. Same pill family as the adults-search tab switch.
 */
@Composable
private fun AdultsHistoryKindRow(
  selected: AdultsHistoryKind,
  onSelect: (AdultsHistoryKind) -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    for (kind in AdultsHistoryKind.entries) {
      val isSelected = kind == selected
      val containerColor by
        animateColorAsState(
          targetValue =
            if (isSelected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceContainerLow,
          label = "adults_history_kind_bg",
        )
      val textColor by
        animateColorAsState(
          targetValue =
            if (isSelected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurface,
          label = "adults_history_kind_text",
        )
      Surface(
        onClick = { onSelect(kind) },
        shape = RoundedCornerShape(100.dp),
        color = containerColor,
        modifier =
          Modifier.weight(1f)
            .testTag("adults_history_kind_${kind.name.lowercase()}"),
      ) {
        Text(
          text =
            stringResource(
              when (kind) {
                AdultsHistoryKind.HENTAI -> R.string.adult_search_tab_hentai
                AdultsHistoryKind.SEX_VIDEO -> R.string.adult_search_tab_sex_video
                AdultsHistoryKind.COMIC -> R.string.library_history_comic
                AdultsHistoryKind.ANIMATION -> R.string.animation_title
              }
            ),
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          color = textColor,
          textAlign = androidx.compose.ui.text.style.TextAlign.Center,
          maxLines = 1,
          modifier = Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
        )
      }
    }
  }
}

/**
 * 1.0.71: comic continue-reading history — last read first, tap
 * resumes in the reader at the saved chapter/page. This list
 * exists only here, behind the adults gate; comics never appear
 * in the main home Continue Watching row.
 */
@Composable
private fun ComicHistoryList(
  listState: LazyListState,
  items: List<ComicContinueReading>,
  onOpenComicReader: (comicId: String, chapterId: String, page: Int) -> Unit,
  onRemove: (String) -> Unit,
  modifier: Modifier = Modifier,
  // fix220: downloaded chapters, above continue-reading.
  downloads: List<ComicDownloadItem> = emptyList(),
) {
  if (items.isEmpty() && downloads.isEmpty()) {
    Box(
      modifier = modifier.fillMaxWidth(),
      contentAlignment = Alignment.Center,
    ) {
      MehrLottieEmptyState(
        title = stringResource(R.string.library_comic_history_empty),
        subtitle = stringResource(R.string.library_comic_history_empty_subtitle),
        ctaLabel = null,
        onCtaClick = null,
        modifier =
          Modifier.fillMaxWidth().widthIn(max = 520.dp)
            .testTag("library_comic_history_empty_state"),
      )
    }
    return
  }
  LazyColumn(
    state = listState,
    modifier = modifier.fillMaxWidth().testTag("library_comic_history_list"),
    contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // fix220: downloaded chapters first — they open offline, at
    // the saved page when continue-reading points at the chapter.
    if (downloads.isNotEmpty()) {
      item(key = "library_comic_downloads_header") {
        HomeSectionHeader(
          title = stringResource(R.string.comic_downloads_section),
          showSeeAll = false,
        )
      }
      items(
        items = downloads,
        key = { item -> "comic_dl_hist_" + item.id },
      ) { item ->
        val savedPage = items
          .firstOrNull {
            it.comicId == item.comicId && it.chapterId == item.chapterId
          }
          ?.pageIndex ?: 0
        ComicDownloadHistoryCard(
          item = item,
          onClick = {
            if (item.status == DownloadStatus.COMPLETED) {
              onOpenComicReader(item.comicId, item.chapterId, savedPage)
            }
          },
        )
      }
      if (items.isNotEmpty()) {
        item(key = "library_comic_history_header") {
          HomeSectionHeader(
            title = stringResource(R.string.comic_continue_reading),
            showSeeAll = false,
          )
        }
      }
    }
    items(items = items, key = { item -> "comic_hist_${item.comicId}" }) { item ->
      ComicHistoryCard(
        item = item,
        onClick = { onOpenComicReader(item.comicId, item.chapterId, item.pageIndex) },
        onRemove = { onRemove(item.comicId) },
      )
    }
  }
}

@Composable
private fun ComicHistoryCard(
  item: ComicContinueReading,
  onClick: () -> Unit,
  onRemove: () -> Unit,
) {
  Surface(
    onClick = onClick,
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border =
      BorderStroke(
        width = 1.dp,
        color = LocalMehrColors.current.glassBorder.copy(alpha = 0.3f),
      ),
    modifier =
      Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        .testTag("comic_history_card_${item.comicId}"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        modifier = Modifier.width(54.dp).aspectRatio(2f / 3f),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
      ) {
        val placeholder = rememberPosterPlaceholderPainter()
        ComicCoverImage(
          candidates =
            listOf(item.localCoverUrl, item.coverUrl) +
              item.coverFallbackUrls,
          contentDescription = item.title,
          contentScale = ContentScale.Crop,
          placeholder = placeholder,
          modifier = Modifier.fillMaxSize(),
        )
      }
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = item.title,
          style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 2,
          overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Text(
          text =
            listOf(
              item.chapterTitle,
              stringResource(
                R.string.comic_reader_page_of,
                toPersianNumber(item.pageIndex + 1),
                toPersianNumber(item.pageCount),
              ),
            ).filter { it.isNotBlank() }.joinToString(" • "),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        androidx.compose.material3.LinearProgressIndicator(
          progress = { item.progressFraction },
          modifier =
            Modifier.fillMaxWidth().height(4.dp)
              .clip(RoundedCornerShape(100.dp)),
        )
      }
      IconButton(
        onClick = onRemove,
        modifier = Modifier.testTag("comic_history_remove_${item.comicId}"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Delete,
          contentDescription = stringResource(R.string.library_action_remove),
          tint = MaterialTheme.colorScheme.error,
        )
      }
    }
  }
}

/**
 * fix220: one downloaded chapter inside the gated comic history.
 * Completed chapters open the reader offline; anything else
 * shows its queue/download state (management lives in the
 * Downloads tab).
 */
@Composable
private fun ComicDownloadHistoryCard(
  item: ComicDownloadItem,
  onClick: () -> Unit,
) {
  Surface(
    onClick = onClick,
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border =
      BorderStroke(
        width = 1.dp,
        color = LocalMehrColors.current.glassBorder.copy(alpha = 0.3f),
      ),
    modifier =
      Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        .testTag("comic_download_history_card_" + item.id),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        modifier = Modifier.width(54.dp).aspectRatio(2f / 3f),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
      ) {
        val placeholder = rememberPosterPlaceholderPainter()
        ComicCoverImage(
          candidates =
            listOf(item.localCoverUrl, item.coverUrl) +
              item.coverFallbackUrls,
          contentDescription = item.comicTitle,
          contentScale = ContentScale.Crop,
          placeholder = placeholder,
          modifier = Modifier.fillMaxSize(),
        )
      }
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = item.comicTitle,
          style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = listOf(item.chapterTitle, comicDownloadStatusText(item))
            .filter { it.isNotBlank() }.joinToString(" • "),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (
          item.totalPages > 0 &&
            item.status != DownloadStatus.COMPLETED
        ) {
          androidx.compose.material3.LinearProgressIndicator(
            progress = { item.progressPercent / 100f },
            modifier = Modifier.fillMaxWidth().height(4.dp)
              .clip(RoundedCornerShape(100.dp)),
          )
        }
      }
    }
  }
}
