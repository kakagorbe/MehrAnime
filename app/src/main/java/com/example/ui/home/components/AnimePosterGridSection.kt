@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.home.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.domain.model.Anime
import com.example.domain.model.AnimeStatus
import com.example.ui.theme.HeroFrame
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.LocalMehrThemeStyle
import com.example.ui.theme.isMangaTheme
import com.example.ui.theme.isNeonTheme
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.theme.neonBadgeGlow
import com.example.ui.components.PosterImage

/**
 * Shared poster placeholder/error/fallback painter: a flat surface tone shown
 * while a poster loads, when it fails, and when the URL is null. There is no
 * drawable asset for this, so a [ColorPainter] is used (same idea as the
 * details hero's plain AsyncImage, which itself carries no placeholder).
 */
@Composable
fun rememberPosterPlaceholderPainter(): Painter {
  val color = MaterialTheme.colorScheme.surfaceContainerLow
  return remember(color) { ColorPainter(color) }
}

/**
 * 1.0.20 (Library): small circular progress ring badge — real data only.
 * [fraction] is watched-episodes / total-episodes (0f..1f); the caller
 * passes null (and draws nothing) when there is no episode-progress data
 * or no known total, so a ring is never a fake 0% or 100%. Colours are
 * theme tokens only (primary arc on a surfaceContainerHighest track,
 * surface scrim behind, primary percent text) — no new colours, so the
 * badge follows the active theme. The percent reuses the existing
 * [R.string.percent_format] string. [showPercent] is false on history
 * cards: their bar already shows a (different) percent — the position
 * inside the current episode — and a second number on the same card
 * would read as a contradiction; the arc alone still shows the
 * episode-count progress.
 */
@Composable
fun ProgressRingBadge(
  fraction: Float,
  modifier: Modifier = Modifier,
  badgeSize: Dp = 36.dp,
  strokeWidth: Dp = 3.dp,
  fontSize: TextUnit = 10.sp,
  showPercent: Boolean = true,
) {
  val safeFraction = fraction.coerceIn(0f, 1f)
  val percent = (safeFraction * 100).toInt().coerceIn(0, 100)
  val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
  val progressColor = MaterialTheme.colorScheme.primary
  Surface(
    modifier = modifier,
    shape = CircleShape,
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
  ) {
    Box(
      modifier = Modifier.size(badgeSize),
      contentAlignment = Alignment.Center,
    ) {
      Canvas(modifier = Modifier.fillMaxSize().padding(3.dp)) {
        drawArc(
          color = trackColor,
          startAngle = -90f,
          sweepAngle = 360f,
          useCenter = false,
          style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round),
        )
        if (safeFraction > 0f) {
          drawArc(
            color = progressColor,
            startAngle = -90f,
            sweepAngle = 360f * safeFraction,
            useCenter = false,
            style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round),
          )
        }
      }
      if (showPercent) {
        Text(
          text = stringResource(R.string.percent_format, toPersianNumber(percent)),
          style =
            MaterialTheme.typography.labelSmall.copy(
              fontSize = fontSize,
              fontWeight = FontWeight.Bold,
            ),
          color = MaterialTheme.colorScheme.primary,
          maxLines = 1,
        )
      }
    }
  }
}

/**
 * Adds a section header and a horizontal snap-scrolling carousel of 2:3 poster cards
 * with 3D tilt + neon edge highlight.
 *
 * 1.0.26d: the pull-to-open gesture is GONE (Amin's call) — the
 * section header's "مشاهده همه" link ([onSeeAllClick]) is the only
 * way into the full section page. Rows show 30 posters.
 */
fun LazyListScope.animePosterCarouselSection(
  sectionKey: String,
  title: String,
  items: List<Anime>,
  maxItems: Int = 14,
  showEpisodeBadge: Boolean = false,
  parallaxOffset: State<ParallaxOffset> = ZeroParallaxOffsetState,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  // 1.0.2: called once per item when its card is composed (i.e. it is
  // visible, or about to be, in the carousel) so the caller can lazily
  // probe whether the item is playable in the sources. Never called for
  // items the user never scrolls to.
  onItemVisible: ((Anime) -> Unit)? = null,
  onSeeAllClick: (() -> Unit)?,
  onAnimeClick: (Anime, String) -> Unit,
) {
  if (items.isEmpty()) return

  val displayed = items.take(maxItems)

  item(key = "${sectionKey}_carousel") {
    val rowState = rememberStableLazyListState("home_row_${sectionKey}_scroll")
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = rowState)

    Column(
      modifier = Modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      HomeSectionHeader(
        title = title,
        showSeeAll = onSeeAllClick != null,
        seeAllTestTag = "${sectionKey}_see_all",
        onSeeAllClick = onSeeAllClick,
      )

      LazyRow(
        state = rowState,
        flingBehavior = snapFlingBehavior,
        modifier = Modifier.fillMaxWidth().testTag("${sectionKey}_carousel_row"),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        items(
          items = displayed,
          key = { anime -> "${sectionKey}_item_${anime.id}" },
        ) { anime ->
          // LaunchedEffect keyed on the id: fires when this card first
          // composes (becomes visible) and re-fires only if the id changes.
          // The ViewModel dedupes, so a recomposition never re-probes.
          LaunchedEffect(anime.id) { onItemVisible?.invoke(anime) }
          val sharedKey = "${sectionKey}_poster_${anime.id}"
          AnimePosterGridCard(
            anime = anime,
            showEpisodeBadge = showEpisodeBadge,
            sharedKey = sharedKey,
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = animatedVisibilityScope,
            parallaxOffset = parallaxOffset,
            onClick = { onAnimeClick(anime, sharedKey) },
            modifier = Modifier.width(124.dp),
          )
        }
      }
    }
  }
}

/**
 * Adds a section header and a flat 3-column 2:3 poster grid directly into the parent LazyColumn.
 */
fun LazyListScope.animePosterGridSection(
  sectionKey: String,
  title: String,
  items: List<Anime>,
  maxItems: Int = 9,
  showEpisodeBadge: Boolean = false,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  onSeeAllClick: (() -> Unit)?,
  onAnimeClick: (Anime, String) -> Unit,
) {
  if (items.isEmpty()) return

  val displayed = items.take(maxItems)
  val chunkedRows = displayed.chunked(3)

  item(key = "${sectionKey}_header") {
    HomeSectionHeader(
      title = title,
      showSeeAll = onSeeAllClick != null,
      seeAllTestTag = "${sectionKey}_see_all",
      onSeeAllClick = onSeeAllClick,
    )
  }

  items(
    items = chunkedRows,
    key = { row -> "${sectionKey}_row_" + row.joinToString("_") { it.id.toString() } },
  ) { rowItems ->
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      rowItems.forEach { anime ->
        val sharedKey = "${sectionKey}_poster_${anime.id}"
        AnimePosterGridCard(
          anime = anime,
          showEpisodeBadge = showEpisodeBadge,
          sharedKey = sharedKey,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onClick = { onAnimeClick(anime, sharedKey) },
          modifier = Modifier.weight(1f),
        )
      }
      repeat(3 - rowItems.size) {
        Spacer(modifier = Modifier.weight(1f))
      }
    }
  }
}

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
fun AnimePosterGridCard(
  anime: Anime,
  showEpisodeBadge: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  sharedKey: String = "poster_${anime.id}",
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  parallaxOffset: State<ParallaxOffset> = ZeroParallaxOffsetState,
  onLongClick: (() -> Unit)? = null,
  onRemoveClick: (() -> Unit)? = null,
  // 1.0.20 (Library): watched-episodes / total-episodes fraction (0f..1f)
  // for the progress ring badge. Null = no episode-progress data, draws
  // nothing — never a fake 0% or 100%. Default null keeps every other
  // caller (home carousels/grids) exactly as before.
  progressRingFraction: Float? = null,
) {
  val mehrColors = LocalMehrColors.current
  // 1.0.20 (Neon/Manga): the poster frame itself is verified 1.0.13
  // (Neon CutCornerShape + glow border, Manga 1.6px white frame +
  // red shadow) — not duplicated here. Only the episode pill below
  // changes: Neon pink + glow, Manga -4deg tilt.
  val themeStyle = LocalMehrThemeStyle.current
  val isNeon = isNeonTheme()
  val isManga = isMangaTheme()
  val posterShape = themeStyle.posterShape
  val posterBorder =
    when (themeStyle.heroFrame) {
      HeroFrame.DOUBLE_GOLD ->
        BorderStroke(1.dp, mehrColors.goldAccent.copy(alpha = 0.6f))
      HeroFrame.CLIPPED ->
        BorderStroke(
          1.dp,
          (themeStyle.glowColor ?: MaterialTheme.colorScheme.primary).copy(alpha = 0.8f),
        )
      HeroFrame.GLASS ->
        BorderStroke(1.dp, Color.White.copy(alpha = 0.28f))
      HeroFrame.THICK_WHITE ->
        BorderStroke(1.6.dp, Color.White)
      HeroFrame.NONE ->
        BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.36f))
    }
  val interactionSource = remember { MutableInteractionSource() }

  Column(
    modifier =
      modifier
        .tilt3DCard(
          shape = posterShape,
          interactionSource = interactionSource,
          parallaxOffset = parallaxOffset,
        )
        .clip(posterShape)
        .combinedClickable(
          interactionSource = interactionSource,
          indication = null,
          onClick = onClick,
          onLongClick = onLongClick,
        )
        .testTag("poster_card_${anime.id}"),
    verticalArrangement = Arrangement.spacedBy(7.dp),
  ) {
    Surface(
      modifier =
        Modifier.fillMaxWidth()
          .aspectRatio(2f / 3f)
          .liquidMorphPoster(
            sharedKey = sharedKey,
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = animatedVisibilityScope,
          )
          // Manga sticker: red-tinted shadow under the poster.
          .then(
            if (themeStyle.heroFrame == HeroFrame.THICK_WHITE) {
              Modifier.shadow(
                elevation = 6.dp,
                shape = posterShape,
                spotColor = Color(0xFFE62E2E),
                ambientColor = Color(0xFFE62E2E),
              )
            } else {
              Modifier
            }
          ),
      shape = posterShape,
      color = MaterialTheme.colorScheme.surfaceContainerLow,
      border = posterBorder,
    ) {
      Box(modifier = Modifier.fillMaxSize()) {
        val posterPlaceholder = rememberPosterPlaceholderPainter()
        // fix230: sequential candidates — a dead poster host
        // falls to the same item's poster from the next source.
        PosterImage(
          candidates = anime.posterCandidates,
          contentDescription = anime.displayTitle.ifBlank { stringResource(R.string.anime_untitled) },
          contentScale = ContentScale.Crop,
          placeholder = posterPlaceholder,
          modifier = Modifier.fillMaxSize(),
        )

        if (onRemoveClick != null) {
          Surface(
            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
          ) {
            IconButton(
              onClick = onRemoveClick,
              modifier =
                Modifier.size(30.dp)
                  .minimumInteractiveComponentSize()
                  .testTag("poster_remove_${anime.id}"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.cd_remove_watchlist),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(16.dp),
              )
            }
          }
        }

        // Subtle bottom vignette for visual depth
        Box(
          modifier =
            Modifier.fillMaxWidth()
              .align(Alignment.BottomCenter)
              .background(
                Brush.verticalGradient(
                  colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))
                )
              )
              .padding(vertical = 18.dp)
        )

        // Rating badge in top corner (dark pill with accent text)
        anime.averageScore?.let { score ->
          Surface(
            modifier = Modifier.align(Alignment.TopEnd).padding(7.dp),
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Star,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(11.dp),
              )
              Text(
                text = formatScorePersian(score),
                style =
                  MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                  ),
                color = MaterialTheme.colorScheme.primary,
              )
            }
          }
        }

        // 1.0.20 (Library): progress ring badge at the poster's
        // bottom-end corner — real watched/total episode data only
        // (null draws nothing). The latest-episode pill, when shown,
        // sits at BottomStart, so the two never collide.
        progressRingFraction?.let { fraction ->
          ProgressRingBadge(
            fraction = fraction,
            modifier =
              Modifier.align(Alignment.BottomEnd)
                .padding(7.dp)
                .testTag("progress_ring_${anime.id}"),
          )
        }

        // Latest episode pill when relevant. The badge is only drawn when a
        // latest aired episode is actually known: episode 1 airing next means
        // nothing has aired yet, and an un-aired title shows no badge at all.
        if (showEpisodeBadge) {
          val latestEp: Int? =
            when {
              anime.nextAiringEpisode != null ->
                (anime.nextAiringEpisode.episode - 1).takeIf { it >= 1 }
              anime.status == AnimeStatus.FINISHED -> anime.episodesCount
              else ->
                anime.episodesCount?.takeIf { anime.status != AnimeStatus.NOT_YET_RELEASED }
            }
          latestEp?.let { ep ->
            // 1.0.20 (Neon): the "new episode" pill is a pink #ff2e7e
            // badge with a 0 0 10px pink glow. (Manga): it tilts
            // -4deg like the sample's badges. (There is no literal
            // 'جدید'/'داغ' badge in the app — this latest-episode
            // pill is the real "new" badge.)
            val pillShape = RoundedCornerShape(8.dp)
            Surface(
              modifier =
                Modifier.align(Alignment.BottomStart).padding(7.dp)
                  .then(
                    if (isManga) Modifier.graphicsLayer { rotationZ = -4f } else Modifier
                  )
                  .then(if (isNeon) Modifier.neonBadgeGlow(pillShape) else Modifier),
              shape = pillShape,
              color =
                if (isNeon) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.primary.copy(alpha = 0.90f),
            ) {
              Text(
                text = "${stringResource(R.string.episode_prefix)} ${toPersianNumber(ep)}",
                style =
                  MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                  ),
                color =
                  if (isNeon) Color.White else MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
          }
        }
      }
    }

    // Title below (max 2 lines, Bold 14sp)
    Text(
      text = anime.displayTitle.ifBlank { stringResource(R.string.anime_untitled) },
      style =
        MaterialTheme.typography.titleSmall.copy(
          fontSize = 14.sp,
          lineHeight = 20.sp,
          fontWeight = FontWeight.Bold,
        ),
      color = MaterialTheme.colorScheme.onBackground,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )

    // Year below (muted 12sp)
    val subLine =
      anime.seasonYear?.let { toPersianNumber(it) } ?: stringResource(anime.format.labelRes)
    Text(
      text = subLine,
      style =
        MaterialTheme.typography.bodySmall.copy(
          fontSize = 12.sp,
          lineHeight = 16.sp,
        ),
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
