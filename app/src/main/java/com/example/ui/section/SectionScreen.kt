@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.section

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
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
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.Anime
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.AdultsPasswordError
import com.example.ui.home.components.AdultsPasswordDialog
import com.example.ui.home.components.AnimationWideCard
import com.example.ui.home.components.AnimePosterGridCard
import com.example.ui.home.components.ParallaxOffset
import com.example.ui.home.components.PosterGridShimmerSkeleton
import com.example.ui.home.components.ZeroParallaxOffsetState
import com.example.ui.navigation.SectionKind
import com.example.ui.theme.LocalMehrColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 1.0.26: one full section page — the "see all" behind a home row
 * (or a genre row). The same 3-column poster grid as the adults
 * search, paged 20 at a time: scrolling to the last rows loads the
 * next page. Titles come from the existing section_* strings; a
 * genre page is titled with the genre name itself.
 *
 * Gate: the two adults kinds show the same fixed-password dialog
 * as the home Adults section / adults search. If the section is
 * already unlocked in this session, the dialog is skipped. A wrong
 * password keeps the dialog open with the error; dismissing it goes
 * back. «رمز رو بلد نیستم» goes to the maker on Telegram, like the
 * home section. Unlock lasts the session only (closing the app
 * re-locks).
 *
 * A failed first page shows the silent «فیلترشکن بزن» state, like
 * the adults search — never a crash, never fake titles.
 */
@Composable
fun SectionScreen(
  viewModel: SectionViewModel,
  onBackClick: () -> Unit,
  onOpenAnimeDetails: (Anime, String) -> Unit,
  onDontKnowPassword: () -> Unit,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  parallaxOffset: State<ParallaxOffset> = ZeroParallaxOffsetState,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  // fix257: grid rows chunked once per item list (see SearchScreen).
  val gridRows = remember(uiState.items) { uiState.items.chunked(3) }
  var passwordError by remember { mutableStateOf<AdultsPasswordError?>(null) }
  // 1.0.53: the unlock is suspend (the subscription check is a
  // network call) — the dialog's confirm launches it here.
  val scope = rememberCoroutineScope()

  // 1.0.49 (Fix 1): on every return, pick up posters borrowed on a
  // details page — the same resume hook HomeScreen uses for
  // refreshOnReturn. refreshCardMetadata also picks up the full
  // title/profile an animation details load enriched; it is a
  // no-op for non-adults kinds and never refetches.
  // 1.0.52: same hook, drop videos proven dead on a details page —
  // refreshDeadVideos filters the already-loaded page against the
  // dead set (local only, no refetch, no scroll reset).
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        viewModel.refreshCardMetadata()
        viewModel.refreshDeadVideos()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  if (uiState.isLocked) {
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

  val title =
    when (viewModel.kind) {
      SectionKind.TRENDING -> stringResource(R.string.section_trending)
      SectionKind.LATEST -> stringResource(R.string.section_latest_episodes)
      SectionKind.TOP_RATED -> stringResource(R.string.section_top_rated)
      SectionKind.WEEKLY_RELEASE -> stringResource(R.string.section_weekly_release)
      SectionKind.AIRING -> stringResource(R.string.section_airing)
      SectionKind.COMPLETED -> stringResource(R.string.section_completed)
      SectionKind.ADULTS_TRENDING -> stringResource(R.string.section_adults)
      SectionKind.ADULTS_NEWEST -> stringResource(R.string.adults_newest)
      SectionKind.SEXVIDEO_TRENDING -> stringResource(R.string.sex_video_trending)
      SectionKind.SEXVIDEO_NEWEST -> stringResource(R.string.sex_video_newest)
      SectionKind.SEXVIDEO_TOP_RATED -> stringResource(R.string.sex_video_top_rated)
      SectionKind.SEXVIDEO_FULL_VIDEO -> stringResource(R.string.sex_video_full_video)
      SectionKind.SEXVIDEO_BRAZZERS -> stringResource(R.string.sex_video_brazzers)
      SectionKind.ANIMATION -> stringResource(R.string.animation_title)
      SectionKind.GENRE -> viewModel.genre
    }

  val listState =
    rememberStableLazyListState("section_${viewModel.kind.name}_${viewModel.genre}_scroll")

  // The scroll watcher is keyed only on listState: keying it on result
  // size / paging flags restarted it on every page load. Live state is
  // read from the ViewModel inside the collector instead of a stale
  // composition capture. (Same pattern as SearchScreen.)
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
        text = title,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.weight(1f),
      )
    }

    Box(
      modifier = Modifier.weight(1f).fillMaxWidth(),
      contentAlignment = Alignment.TopCenter,
    ) {
      when {
        uiState.isLocked -> {
          // The password dialog is on top; nothing loads behind it.
        }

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
            Button(onClick = viewModel::retry) {
              Text(text = stringResource(R.string.action_retry))
            }
          }
        }

        uiState.items.isEmpty() -> {
          MehrLottieEmptyState(
            title = stringResource(R.string.search_empty_title),
            subtitle = stringResource(R.string.search_empty_subtitle),
            ctaLabel = null,
          )
        }

        else -> {
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("section_results_list"),
            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            if (
              viewModel.kind == SectionKind.ANIMATION ||
                viewModel.kind == SectionKind.SEXVIDEO_TRENDING ||
                viewModel.kind == SectionKind.SEXVIDEO_NEWEST ||
                viewModel.kind == SectionKind.SEXVIDEO_TOP_RATED ||
                viewModel.kind == SectionKind.SEXVIDEO_FULL_VIDEO ||
                viewModel.kind == SectionKind.SEXVIDEO_BRAZZERS
            ) {
              // Long descriptive titles: the wide 16:9 card shows
              // the full title (the poster grid cut it to 2 lines).
              itemsIndexed(
                items = uiState.items,
                key = { _, anime -> "section_wide_${viewModel.kind.name}_${anime.id}" },
              ) { _, anime ->
                val sharedKey = "section_${viewModel.kind.name}_poster_${anime.id}"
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
              key = { _, row -> "section_grid_${viewModel.kind.name}_" + row.joinToString("_") { it.id.toString() } },
            ) { _, rowItems ->
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                rowItems.forEach { anime ->
                  val sharedKey = "section_${viewModel.kind.name}_poster_${anime.id}"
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
            if (uiState.isLoadingMore) {
              item(key = "section_loading_more") { MehrLottieLoadingBadge() }
            }
          }
        }
      }
    }
  }
}
