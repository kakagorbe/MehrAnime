@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.home.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.Anime
import com.example.domain.model.ComicSummary
import com.example.ui.comic.comicPosterCarouselSection
import com.example.ui.home.AdultsStatus
import com.example.ui.home.HomeUiState
import com.example.ui.navigation.SectionKind
import com.example.ui.theme.LocalMehrColors

/**
 * 1.0.17: the adults section at the end of the home feed. Manual-only
 * and password-gated: it never auto-loads with the normal feeds, and
 * the lists stay hidden until the password gate unlocks them.
 *
 * A [LazyListScope] extension (like [animePosterCarouselSection]) so it
 * can add its rows straight into the home LazyColumn. The password
 * dialog is rendered by HomeScreen's @Composable body instead — a
 * dialog is a window, not a list row, so scrolling never dismisses it.
 */
// 1.0.20b: NOT @Composable — a plain LazyListScope extension called
// straight from the home LazyColumn, whose content lambda is not a
// @Composable context (same pattern as animePosterCarouselSection).
// The two titles arrive as plain Strings, resolved by the caller in
// @Composable context; the password dialog moved to HomeScreen's
// @Composable body for the same reason.
fun LazyListScope.AdultsHomeSection(
  state: HomeUiState,
  onRefreshClick: () -> Unit,
  onOpenAnimeDetails: (Anime, String) -> Unit,
  adultsTitle: String,
  adultsNewestTitle: String,
  // 1.0.35: sex-video rows (18+ movies, eight sources merged) — same
  // password gate as the hentai rows above.
  sexVideoTitle: String,
  sexVideoNewestTitle: String,
  // 1.0.40: "full video 18+" row — FreePornVideos ONLY.
  sexVideoFullVideoTitle: String,
  // 1.0.42: "Brazzers" studio row — FreePornVideos ONLY.
  sexVideoBrazzersTitle: String,
  parallaxOffset: State<ParallaxOffset> = ZeroParallaxOffsetState,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  // 1.0.26d: navigation for the "مشاهده همه" header link (the pull
  // gesture is gone — the header link opens the section page).
  // Null callback = no header link.
  onOpenAdultsSection: ((SectionKind) -> Unit)? = null,
  // 1.0.71: the single «کمیک هنتای» row — all comic sources in
  // this one row, newest first, «مشاهده همه» opens the full
  // infinite-scroll list. No other comics row/banner exists.
  comicsTitle: String = "",
  // 1.0.83: the single animation row.
  animationTitle: String = "",
  // fix234: separate newest-animation row title.
  animationNewestTitle: String = "",
  // fix235: top-rated sex-video row title.
  sexVideoTopRatedTitle: String = "",
  onOpenComicsSection: (() -> Unit)? = null,
  onOpenComicDetails: (ComicSummary) -> Unit = {},
) {
  item(key = "adults_header") {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(modifier = Modifier.weight(1f)) {
        HomeSectionHeader(
          title = stringResource(R.string.section_adults),
          showSeeAll = false,
        )
      }
      IconButton(
        onClick = onRefreshClick,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("adults_refresh"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Refresh,
          contentDescription = stringResource(R.string.adults_refresh),
        )
      }
    }
  }

  when (state.adultsStatus) {
    AdultsStatus.IDLE -> {
      item(key = "adults_hint") {
        Text(
          text = stringResource(R.string.adults_hint_idle),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
      }
    }
    AdultsStatus.CHECKING -> {
      item(key = "adults_checking") {
        Box(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
          contentAlignment = Alignment.CenterStart,
        ) {
          CircularProgressIndicator(modifier = Modifier.size(24.dp))
        }
      }
    }
    AdultsStatus.UNREACHABLE -> {
      item(key = "adults_unreachable") {
        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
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
        }
      }
    }
    AdultsStatus.UNLOCKED -> {
      // 1.0.43: a side that failed (slow proxy) shows an honest
      // retry state instead of silently vanishing rows — the rows
      // below render nothing when their list is empty, so without
      // this the user could not tell failure from "no hentai".
      // Both flags true never happens here (both failing is an
      // Error -> UNREACHABLE), so the hentai text wins if ever both.
      if (
        state.adultsHanimeFailed ||
          state.adultsSexVideoFailed ||
          state.adultsAnimationFailed ||
          state.adultsComicsFailed
      ) {
        item(key = "adults_partial_failed") {
          Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Surface(
              shape = RoundedCornerShape(16.dp),
              color = LocalMehrColors.current.goldAccent.copy(alpha = 0.12f),
              border =
                BorderStroke(
                  width = 1.dp,
                  color = LocalMehrColors.current.goldAccent.copy(alpha = 0.5f),
                ),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text =
                    stringResource(
                      when {
                        state.adultsHanimeFailed ->
                          R.string.adults_hanime_load_failed
                        state.adultsSexVideoFailed ->
                          R.string.adults_sexvideo_load_failed
                        state.adultsAnimationFailed ->
                          R.string.adults_animation_load_failed
                        else -> R.string.adults_comics_load_failed
                      },
                    ),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onBackground,
                  modifier = Modifier.weight(1f),
                )
                Button(onClick = onRefreshClick) {
                  Text(text = stringResource(R.string.action_retry))
                }
              }
            }
          }
        }
      }
      animePosterCarouselSection(
        sectionKey = "adults_trending",
        title = adultsTitle,
        items = state.adultsTrending,
        maxItems = 30,
        showEpisodeBadge = false,
        parallaxOffset = parallaxOffset,
        sharedTransitionScope = sharedTransitionScope,
        animatedVisibilityScope = animatedVisibilityScope,
        onSeeAllClick =
          onOpenAdultsSection?.let { openSection ->
            { openSection(SectionKind.ADULTS_TRENDING) }
          },
        onAnimeClick = onOpenAnimeDetails,
      )
      animePosterCarouselSection(
        sectionKey = "adults_newest",
        title = adultsNewestTitle,
        items = state.adultsNewest,
        maxItems = 30,
        showEpisodeBadge = false,
        parallaxOffset = parallaxOffset,
        sharedTransitionScope = sharedTransitionScope,
        animatedVisibilityScope = animatedVisibilityScope,
        onSeeAllClick =
          onOpenAdultsSection?.let { openSection ->
            { openSection(SectionKind.ADULTS_NEWEST) }
          },
        onAnimeClick = onOpenAnimeDetails,
      )
      // 1.0.35: sex-video rows — rendered only when the sources
      // actually returned videos (an empty row would look broken).
      // Wide 16:9 carousel cards, like animation: the full long
      // title shows instead of 2 cut lines under a poster.
      if (state.sexVideoTrending.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "sexvideo_trending",
          title = sexVideoTitle,
          items = state.sexVideoTrending,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick =
            onOpenAdultsSection?.let { openSection ->
              { openSection(SectionKind.SEXVIDEO_TRENDING) }
            },
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      if (state.sexVideoNewest.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "sexvideo_newest",
          title = sexVideoNewestTitle,
          items = state.sexVideoNewest,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick =
            onOpenAdultsSection?.let { openSection ->
              { openSection(SectionKind.SEXVIDEO_NEWEST) }
            },
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      // fix235: top-rated sex-video row — same wide card, same
      // gate; rendered only when the feed returned videos.
      if (state.sexVideoTopRated.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "sexvideo_top_rated",
          title = sexVideoTopRatedTitle,
          items = state.sexVideoTopRated,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick =
            onOpenAdultsSection?.let { openSection ->
              { openSection(SectionKind.SEXVIDEO_TOP_RATED) }
            },
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      // 1.0.40: "full video 18+" row — FreePornVideos ONLY (its
      // latest feed, "Full Video"-marked cards). Rendered only when
      // the feed actually returned full videos.
      if (state.sexVideoFullVideo.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "sexvideo_full_video",
          title = sexVideoFullVideoTitle,
          items = state.sexVideoFullVideo,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick =
            onOpenAdultsSection?.let { openSection ->
              { openSection(SectionKind.SEXVIDEO_FULL_VIDEO) }
            },
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      // 1.0.42: "Brazzers" studio row — FreePornVideos ONLY (its
      // /networks/brazzers-com/ feed). Rendered only when the feed
      // actually returned videos.
      if (state.sexVideoBrazzers.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "sexvideo_brazzers",
          title = sexVideoBrazzersTitle,
          items = state.sexVideoBrazzers,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick =
            onOpenAdultsSection?.let { openSection ->
              { openSection(SectionKind.SEXVIDEO_BRAZZERS) }
            },
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      // fix234: newest animation — only dated proven-fresh
      // sources, globally date-sorted. No see-all: the
      // section page is the diversity list, and sending this
      // row there would call that list newest when it is not.
      if (state.adultsAnimationNewest.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "adults_animation_newest",
          title = animationNewestTitle,
          items = state.adultsAnimationNewest,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick = null,
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      // 1.0.83: animation — exactly one row for every animation
      // source, newest first, with its own see-all page.
      if (state.adultsAnimation.isNotEmpty()) {
        animationCarouselSection(
          sectionKey = "adults_animation",
          title = animationTitle,
          items = state.adultsAnimation,
          maxItems = 30,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onSeeAllClick =
            onOpenAdultsSection?.let { openSection ->
              { openSection(SectionKind.ANIMATION) }
            },
          onAnimeClick = onOpenAnimeDetails,
        )
      }
      // 1.0.71: comics — exactly one row for every comic source.
      if (state.adultsComics.isNotEmpty()) {
        comicPosterCarouselSection(
          title = comicsTitle,
          items = state.adultsComics,
          onSeeAllClick = onOpenComicsSection,
          onComicClick = onOpenComicDetails,
        )
      }
    }
  }
}
