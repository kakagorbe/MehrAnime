@file:OptIn(
  androidx.compose.animation.ExperimentalSharedTransitionApi::class,
  androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.example.ui.home

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.remote.common.VpnDetector
import com.example.domain.model.Anime
import com.example.domain.model.ComicSummary
import com.example.domain.model.ContinueWatchingProgress
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.components.AdultsHomeSection
import com.example.ui.home.components.AdultsPasswordDialog
import com.example.ui.home.components.AmbientHomeTopBar
import com.example.ui.home.components.ContinueWatchingSection
import com.example.ui.home.components.GenreChipsShimmerSkeleton
import com.example.ui.home.components.GyroscopeParallaxHero
import com.example.ui.home.components.HeroShimmerSkeleton
import com.example.ui.home.components.HomeGenreChipsRow
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.PosterCarouselShimmerSkeleton
import com.example.ui.home.components.animePosterCarouselSection
import com.example.ui.home.components.rememberGyroscopeParallaxOffset
import com.example.ui.home.components.rememberPosterDominantColor
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianNumber
import com.example.ui.navigation.SearchPreset
import com.example.ui.navigation.SectionKind
import com.example.ui.theme.GlassBackground
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import com.example.ui.components.PosterImage

@Composable
fun HomeScreen(
  viewModel: HomeViewModel,
  onNavigateToSearch: (SearchPreset, String, String) -> Unit,
  onNavigateToSection: (SectionKind, String) -> Unit = { _, _ -> },
  onNavigateToHistory: () -> Unit,
  onNavigateToSettings: () -> Unit,
  onOpenAnimeDetails: (Anime, String) -> Unit,
  onPlayAnime: (Anime, String) -> Unit,
  onResumeWatching: (ContinueWatchingProgress) -> Unit = {},
  // 1.0.71: comics row navigation (see-all list + details).
  onOpenComicsSection: () -> Unit = {},
  onOpenComicDetails: (ComicSummary) -> Unit = {},
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  // 1.0.44: tiny IP-country flag in the top bar (null until the
  // first successful detection — the bar shows nothing, never a
  // wrong flag). Same detection as the 1.0.43 VPN bypass, no new
  // network call.
  val ipCountryCode by VpnDetector.countryCodeFlow.collectAsStateWithLifecycle()
  // fix227: the anime home source drops foreign IPs, so with a VPN
  // on the old "try again with a VPN" message was exactly backwards.
  // Three states: known non-Iranian IP (VPN on) -> turn it off;
  // known Iranian IP (VPN off) -> current message; check failed /
  // country unknown (seen in Amin's vc119 diag log: the VPN check
  // itself timed out) -> say both ways instead of guessing.
  val vpnCheckFailed by VpnDetector.checkFailedFlow
    .collectAsStateWithLifecycle()
  val vpnOn =
    !vpnCheckFailed && ipCountryCode != null && ipCountryCode != "IR"
  val vpnUnknown = vpnCheckFailed || ipCountryCode == null
  val vpnHomeError = stringResource(R.string.home_error_vpn_on)
  val vpnUnknownError = stringResource(R.string.home_error_vpn_unknown)
  val trendingTitle = stringResource(R.string.section_trending)
  val latestTitle = stringResource(R.string.section_latest_episodes)
  val topRatedTitle = stringResource(R.string.section_top_rated)
  val weeklyReleaseTitle = stringResource(R.string.section_weekly_release)
  val airingTitle = stringResource(R.string.section_airing)
  val completedTitle = stringResource(R.string.section_completed)
  val adultsTitle = stringResource(R.string.section_adults)
  val adultsNewestTitle = stringResource(R.string.adults_newest)
  // 1.0.35: sex-video rows (same Adults gate).
  val sexVideoTitle = stringResource(R.string.sex_video_trending)
  val sexVideoNewestTitle = stringResource(R.string.sex_video_newest)
  // fix235: top-rated sex-video row (same Adults gate).
  val sexVideoTopRatedTitle =
    stringResource(R.string.sex_video_top_rated)
  // 1.0.40: "full video 18+" row (FreePornVideos only).
  val sexVideoFullVideoTitle = stringResource(R.string.sex_video_full_video)
  // 1.0.42: "Brazzers" studio row (FreePornVideos only).
  val sexVideoBrazzersTitle = stringResource(R.string.sex_video_brazzers)
  val comicsTitle = stringResource(R.string.comics_title)
  val animationTitle = stringResource(R.string.animation_title)
  val animationNewestTitle =
    stringResource(R.string.animation_newest_title)
  val genreResultsPrefix = stringResource(R.string.genre_results_prefix)
  val selectedGenreLabel =
    uiState.selectedGenre.customLabel
      ?: uiState.selectedGenre.labelRes?.let { stringResource(it) }.orEmpty()

  // 1.0.2 — freshness: the ViewModel only loads in init / pull-to-refresh,
  // so returning to home (e.g. back from details) would otherwise keep a
  // stale list. Every ON_RESUME refetches the feeds (the data layer always
  // re-fetches home feeds, including the weekly schedule, on load); the
  // ViewModel skips the first resume, which fires while the init load runs.
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshOnReturn()
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  // 1.0.4 — no playability filtering: the home lists show every item
  // the metadata feeds return. Whether an anime plays is decided only
  // when the user opens it (resolve at tap time); a slow or failed
  // probe must never hide an anime from these lists.
  val heroItems = uiState.heroItems
  val trendingItems = uiState.trendingItems
  val latestItems = uiState.latestItems
  val topRatedItems = uiState.topRatedItems
  val weeklyReleaseItems = uiState.weeklyReleaseItems
  val airingItems = uiState.airingItems
  val completedItems = uiState.completedItems
  val genreFilteredItems = uiState.genreFilteredItems

  val listState = rememberStableLazyListState("home_feed_scroll")
  val density = LocalDensity.current
  // Measured hero height: the top bar fades out over exactly one hero height
  // instead of a hardcoded pixel constant (the hero card itself is 238dp).
  var heroHeightPx by remember { mutableIntStateOf(0) }
  val heroHeightFallbackPx = with(density) { 238.dp.toPx() }
  // fix257: kept as State and passed unread to the top bar —
  // reading it here recomposed the whole home feed on every
  // scroll tick.
  val scrollFraction = remember {
    derivedStateOf {
      val firstIdx = listState.firstVisibleItemIndex
      val offset = listState.firstVisibleItemScrollOffset
      val heroHeight = heroHeightPx.takeIf { it > 0 }?.toFloat() ?: heroHeightFallbackPx
      when {
        firstIdx > 0 -> 1f
        else -> (offset / heroHeight).coerceIn(0f, 1f)
      }
    }
  }

  // The ambient colour follows the hero actually shown, with the active
  // index clamped to the hero list.
  val activeHero =
    heroItems.getOrNull(uiState.activeHeroIndex.coerceIn(0, (heroItems.size - 1).coerceAtLeast(0)))
      ?: heroItems.firstOrNull()
  val paletteDominantColor =
    rememberPosterDominantColor(
      // The hero shows the banner image as its backdrop, so the ambient colour
      // is extracted from the same URL (banner when present, else cover).
      imageUrl = activeHero?.bannerImageUrl ?: activeHero?.coverImageUrl,
      fallbackHex = activeHero?.accentColorHex,
    )
  val parallaxOffset = rememberGyroscopeParallaxOffset()

  // 1.0.20 (Glass): live blurred hero poster behind the feed (banner
  // when present, else cover). In other themes GlassBackground is a
  // plain pass-through Box.
  GlassBackground(
    posterUrl = activeHero?.bannerImageUrl ?: activeHero?.coverImageUrl,
    modifier = modifier,
  ) {
  Column(modifier = Modifier.fillMaxSize()) {
    AmbientHomeTopBar(
      ambientColorHex = activeHero?.accentColorHex,
      dominantColor = paletteDominantColor,
      scrollFraction = scrollFraction,
      countryCode = ipCountryCode,
      onSearchClick = { onNavigateToSearch(SearchPreset.TRENDING, "", "") },
      onSettingsClick = onNavigateToSettings,
    )

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
      PullToRefreshBox(
        isRefreshing = uiState.isInitialLoading && heroItems.isNotEmpty(),
        onRefresh = { viewModel.pullToRefresh() },
        modifier = Modifier.fillMaxSize(),
      ) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("home_feed_list"),
          contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
          verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
          when {
            uiState.isInitialLoading && heroItems.isEmpty() -> {
              item(key = "skeleton_lottie") { MehrLottieLoadingBadge() }
              item(key = "skeleton_hero") { HeroShimmerSkeleton() }
              item(key = "skeleton_chips") { GenreChipsShimmerSkeleton() }
              item(key = "skeleton_carousel_1") { PosterCarouselShimmerSkeleton() }
              item(key = "skeleton_carousel_2") { PosterCarouselShimmerSkeleton() }
            }

            uiState.feedErrorMessage != null && heroItems.isEmpty() -> {
              if (uiState.continueWatching.isNotEmpty()) {
                item(key = "continue_watching_offline") {
                  ContinueWatchingSection(
                    items = uiState.continueWatching,
                    onContinueClick = onResumeWatching,
                    onSeeAllClick = onNavigateToHistory,
                    parallaxOffset = parallaxOffset,
                  )
                }
              }
              // 1.0.5: "next up" stays visible offline too — it is
              // derived from local continue-watching, not the feeds.
              if (uiState.nextUpItems.isNotEmpty()) {
                item(key = "next_up_offline") {
                  NextUpSection(
                    items = uiState.nextUpItems,
                    onNextUpClick = { item ->
                      onOpenAnimeDetails(item.toAnimeCardModel(), "next_up_poster_${item.animeId}")
                    },
                  )
                }
              }
              item(key = "home_error_state") {
                HomeErrorCard(
                  message =
                    when {
                      vpnOn -> vpnHomeError
                      vpnUnknown -> vpnUnknownError
                      else -> uiState.feedErrorMessage.orEmpty()
                    },
                  onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                )
              }
            }

            else -> {
              item(key = "hero_carousel") {
                GyroscopeParallaxHero(
                  items = heroItems,
                  watchlistIds = uiState.watchlistIds,
                  onActivePageChanged = viewModel::onHeroPageChanged,
                  onAnimeClick = onOpenAnimeDetails,
                  onPlayClick = onPlayAnime,
                  onToggleWatchlist = viewModel::toggleWatchlist,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  parallaxOffset = parallaxOffset,
                  modifier = Modifier.onSizeChanged { heroHeightPx = it.height },
                )
              }

              item(key = "genre_chips") {
                HomeGenreChipsRow(
                  genres = AnimeGenreOption.defaultGenres,
                  selectedGenre = uiState.selectedGenre,
                  onSelectGenre = { viewModel.selectGenre(it) },
                )
              }

              if (uiState.continueWatching.isNotEmpty()) {
                item(key = "continue_watching") {
                  ContinueWatchingSection(
                    items = uiState.continueWatching,
                    onContinueClick = onResumeWatching,
                    onSeeAllClick = onNavigateToHistory,
                    parallaxOffset = parallaxOffset,
                  )
                }
              }

              // 1.0.5: "next up" — the episode after the last watched one
              // of each started anime. A separate row from "continue
              // watching": an anime is in exactly one of the two rows
              // (see buildNextUpItems). Tapping opens that anime's
              // details, where the episode is one tap away.
              if (uiState.nextUpItems.isNotEmpty()) {
                item(key = "next_up") {
                  NextUpSection(
                    items = uiState.nextUpItems,
                    onNextUpClick = { item ->
                      onOpenAnimeDetails(item.toAnimeCardModel(), "next_up_poster_${item.animeId}")
                    },
                  )
                }
              }

              if (uiState.selectedGenre.genreName != null) {
                when {
                  uiState.isGenreLoading -> {
                    item(key = "genre_lottie") { MehrLottieLoadingBadge() }
                    item(key = "genre_loading_shimmer") { PosterCarouselShimmerSkeleton() }
                  }

                  uiState.genreErrorMessage != null && genreFilteredItems.isEmpty() -> {
                    item(key = "genre_error") {
                      HomeErrorCard(
                        message =
                          when {
                            vpnOn -> vpnHomeError
                            vpnUnknown -> vpnUnknownError
                            else -> uiState.genreErrorMessage.orEmpty()
                          },
                        onRetry = {
                          viewModel.selectGenre(uiState.selectedGenre, forceRefresh = true)
                        },
                      )
                    }
                  }

                  genreFilteredItems.isEmpty() -> {
                    item(key = "genre_empty") {
                      MehrLottieEmptyState(
                        title = stringResource(R.string.home_empty_title),
                        subtitle = stringResource(R.string.home_empty_message),
                        ctaLabel = stringResource(R.string.genre_all),
                        onCtaClick = { viewModel.selectGenre(AnimeGenreOption.defaultGenres.first()) },
                      )
                    }
                  }

                  else -> {
                    animePosterCarouselSection(
                      sectionKey = "genre_${uiState.selectedGenre.genreName}",
                      title = "$genreResultsPrefix $selectedGenreLabel",
                      items = genreFilteredItems,
                      maxItems = 30,
                      showEpisodeBadge = false,
                      parallaxOffset = parallaxOffset,
                      sharedTransitionScope = sharedTransitionScope,
                      animatedVisibilityScope = animatedVisibilityScope,
                      onSeeAllClick = {
                        onNavigateToSection(
                          SectionKind.GENRE,
                          uiState.selectedGenre.genreName.orEmpty(),
                        )
                      },
                      onAnimeClick = onOpenAnimeDetails,
                    )
                  }
                }
              } else {
                animePosterCarouselSection(
                  sectionKey = "trending",
                  title = trendingTitle,
                  items = trendingItems,
                  maxItems = 30,
                  showEpisodeBadge = false,
                  parallaxOffset = parallaxOffset,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onSeeAllClick = { onNavigateToSection(SectionKind.TRENDING, "") },
                  onAnimeClick = onOpenAnimeDetails,
                )

                if ("trending" in uiState.failedSections && trendingItems.isEmpty()) {
                  item(key = "trending_retry") {
                    HomeSectionRetryRow(
                      title = trendingTitle,
                      onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                    )
                  }
                }

                animePosterCarouselSection(
                  sectionKey = "latest",
                  title = latestTitle,
                  items = latestItems,
                  maxItems = 30,
                  showEpisodeBadge = true,
                  parallaxOffset = parallaxOffset,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onSeeAllClick = { onNavigateToSection(SectionKind.LATEST, "") },
                  onAnimeClick = onOpenAnimeDetails,
                )

                if ("latest" in uiState.failedSections && latestItems.isEmpty()) {
                  item(key = "latest_retry") {
                    HomeSectionRetryRow(
                      title = latestTitle,
                      onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                    )
                  }
                }

                animePosterCarouselSection(
                  sectionKey = "top_rated",
                  title = topRatedTitle,
                  items = topRatedItems,
                  maxItems = 30,
                  showEpisodeBadge = false,
                  parallaxOffset = parallaxOffset,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onSeeAllClick = { onNavigateToSection(SectionKind.TOP_RATED, "") },
                  onAnimeClick = onOpenAnimeDetails,
                )

                if ("top_rated" in uiState.failedSections && topRatedItems.isEmpty()) {
                  item(key = "top_rated_retry") {
                    HomeSectionRetryRow(
                      title = topRatedTitle,
                      onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                    )
                  }
                }

                animePosterCarouselSection(
                  sectionKey = "weekly_release",
                  title = weeklyReleaseTitle,
                  items = weeklyReleaseItems,
                  maxItems = 30,
                  showEpisodeBadge = true,
                  parallaxOffset = parallaxOffset,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onSeeAllClick = { onNavigateToSection(SectionKind.WEEKLY_RELEASE, "") },
                  onAnimeClick = onOpenAnimeDetails,
                )

                if ("weekly_release" in uiState.failedSections && weeklyReleaseItems.isEmpty()) {
                  item(key = "weekly_release_retry") {
                    HomeSectionRetryRow(
                      title = weeklyReleaseTitle,
                      onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                    )
                  }
                }

                animePosterCarouselSection(
                  sectionKey = "airing",
                  title = airingTitle,
                  items = airingItems,
                  maxItems = 30,
                  showEpisodeBadge = true,
                  parallaxOffset = parallaxOffset,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onSeeAllClick = { onNavigateToSection(SectionKind.AIRING, "") },
                  onAnimeClick = onOpenAnimeDetails,
                )

                if ("airing" in uiState.failedSections && airingItems.isEmpty()) {
                  item(key = "airing_retry") {
                    HomeSectionRetryRow(
                      title = airingTitle,
                      onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                    )
                  }
                }

                animePosterCarouselSection(
                  sectionKey = "completed",
                  title = completedTitle,
                  items = completedItems,
                  maxItems = 30,
                  showEpisodeBadge = false,
                  parallaxOffset = parallaxOffset,
                  sharedTransitionScope = sharedTransitionScope,
                  animatedVisibilityScope = animatedVisibilityScope,
                  onSeeAllClick = { onNavigateToSection(SectionKind.COMPLETED, "") },
                  onAnimeClick = onOpenAnimeDetails,
                )

                if ("completed" in uiState.failedSections && completedItems.isEmpty()) {
                  item(key = "completed_retry") {
                    HomeSectionRetryRow(
                      title = completedTitle,
                      onRetry = { viewModel.loadHomeFeeds(forceRefresh = true) },
                    )
                  }
                }

              }
            }
          }

          // fix228: adults section — manual-only, password-gated;
          // it never auto-loads with the normal feeds. It sits
          // OUTSIDE the feed when (loading / feed-error / genre
          // branches included) so a dead anime feed can never
          // hide the adults entry; the rows themselves still
          // render only after the password gate opens.
          AdultsHomeSection(
            state = uiState,
            onRefreshClick = { viewModel.onAdultsRefreshClicked() },
            onOpenAnimeDetails = onOpenAnimeDetails,
            adultsTitle = adultsTitle,
            adultsNewestTitle = adultsNewestTitle,
            sexVideoTitle = sexVideoTitle,
            sexVideoNewestTitle = sexVideoNewestTitle,
            sexVideoTopRatedTitle = sexVideoTopRatedTitle,
            sexVideoFullVideoTitle = sexVideoFullVideoTitle,
            sexVideoBrazzersTitle = sexVideoBrazzersTitle,
            parallaxOffset = parallaxOffset,
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = animatedVisibilityScope,
            onOpenAdultsSection = { kind -> onNavigateToSection(kind, "") },
            comicsTitle = comicsTitle,
            animationTitle = animationTitle,
            animationNewestTitle = animationNewestTitle,
            onOpenComicsSection = onOpenComicsSection,
            onOpenComicDetails = onOpenComicDetails,
          )
        }
      }
    }
  }
  }

  // 1.0.20c: adults password dialog — at the @Composable function body
  // level, after the LazyColumn closes. A dialog is a window, so its
  // position in the composition does not move it on screen.
  // 1.0.21: ENTER-only, one fixed password; "رمز رو بلد نیستم" opens
  // the maker's Telegram (https://t.me/Aminnoo99) — the Telegram app
  // when installed, otherwise the browser.
  val context = LocalContext.current
  if (uiState.showAdultsPasswordDialog) {
    AdultsPasswordDialog(
      error = uiState.adultsPasswordError,
      onConfirm = { password -> viewModel.onAdultsPasswordEntered(password) },
      onDismiss = { viewModel.onAdultsPasswordDialogDismissed() },
      onDontKnowPassword = {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/Aminnoo99"))
        context.startActivity(intent)
      },
    )
  }
}

/**
 * 1.0.5: "next up" row — the episode after the last watched one of
 * each started anime. Same card size as the continue-watching row so
 * the two sit naturally together, but a different row with its own
 * title: tapping a card opens the anime's details screen (the
 * details route takes only an anime id — direct-to-playback would
 * need a route change, so the episode itself is one tap away there).
 * The row is hidden when empty.
 */
@Composable
private fun NextUpSection(
  items: List<NextUpItem>,
  onNextUpClick: (NextUpItem) -> Unit,
  modifier: Modifier = Modifier,
) {
  if (items.isEmpty()) return

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    HomeSectionHeader(
      title = stringResource(R.string.section_next_up),
      showSeeAll = false,
    )

    LazyRow(
      state = rememberStableLazyListState("home_next_up_scroll"),
      modifier = Modifier.fillMaxWidth().testTag("next_up_row"),
      contentPadding = PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      items(items = items, key = { it.animeId }) { item ->
        NextUpCard(
          item = item,
          onClick = { onNextUpClick(item) },
        )
      }
    }
  }
}

@Composable
private fun NextUpCard(
  item: NextUpItem,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  val cardShape = RoundedCornerShape(18.dp)

  Surface(
    modifier =
      modifier
        .width(248.dp)
        .height(104.dp)
        .minimumInteractiveComponentSize()
        .clip(cardShape)
        .clickable(onClick = onClick)
        .testTag("next_up_card_${item.animeId}"),
        // 1.0.20 (performance): NO backdrop blur here — this card
        // scrolls in a LazyRow, and a Haze blur pass per visible card
        // per scroll frame is real jank. The translucent glassSurface
        // fill below is the light approximation: still glassy, no
        // live blur.
    shape = cardShape,
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
    tonalElevation = 3.dp,
  ) {
    Row(
      modifier = Modifier.fillMaxSize().padding(10.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      // Poster thumbnail with circular play overlay
      Box(
        modifier =
          Modifier.fillMaxHeight()
            .aspectRatio(2f / 3f, matchHeightConstraintsFirst = true)
            .clip(RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
      ) {
        val posterPlaceholder = rememberPosterPlaceholderPainter()
        PosterImage(
          candidates = listOf(item.coverImageUrl),
          contentDescription = item.animeTitle,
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
      }

      Column(
        modifier = Modifier.weight(1f).fillMaxHeight(),
        verticalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = item.animeTitle,
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text =
            if (item.totalEpisodes != null) {
              stringResource(
                R.string.next_up_episode_of_total,
                toPersianNumber(item.nextEpisodeNumber),
                toPersianNumber(item.totalEpisodes),
              )
            } else {
              stringResource(
                R.string.episode_fallback_title,
                toPersianNumber(item.nextEpisodeNumber),
              )
            },
          style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
          color = MaterialTheme.colorScheme.primary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

// Minimal Anime for navigation only — the details screen reloads the
// full anime by id, so the missing fields are never shown. Same
// pattern as the library's WatchlistAnime.toAnimeCardModel.
private fun NextUpItem.toAnimeCardModel(): Anime =
  Anime(
    id = animeId,
    romajiTitle = animeTitle,
    displayTitle = animeTitle,
    coverImageUrl = coverImageUrl,
  )

/**
 * Compact retry row for one home section whose feed failed while other
 * sections loaded: the section stays visible instead of silently vanishing.
 */
@Composable
private fun HomeSectionRetryRow(
  title: String,
  onRetry: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp)
        // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
        .glassBackdropBlur(shape = RoundedCornerShape(20.dp)),
    shape = RoundedCornerShape(20.dp),
    color = mehrColors.glassSurface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.weight(1f),
      )
      Button(
        onClick = onRetry,
        shape = RoundedCornerShape(100.dp),
        modifier = Modifier.minimumInteractiveComponentSize().testTag("home_section_retry_button"),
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

@Composable
private fun HomeErrorCard(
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
        modifier = Modifier.minimumInteractiveComponentSize().testTag("home_retry_button"),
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
