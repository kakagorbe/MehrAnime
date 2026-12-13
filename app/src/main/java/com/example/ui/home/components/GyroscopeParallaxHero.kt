@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.home.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.Anime
import com.example.ui.theme.CutCornerShape
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.LocalMehrThemeMode
import com.example.ui.theme.MangaSticker
import com.example.ui.theme.isMangaTheme
import com.example.ui.theme.isNeonTheme
import com.example.ui.theme.mangaHardShadow
import com.example.ui.theme.neonBadgeGlow
import com.example.ui.theme.primaryButtonGlow
import com.example.ui.theme.primaryButtonShape
import com.example.ui.theme.withNeonTitleGlow
import com.example.ui.components.PosterImage

@Composable
fun GyroscopeParallaxHero(
  items: List<Anime>,
  watchlistIds: Set<Int>,
  onActivePageChanged: (Int) -> Unit,
  onAnimeClick: (Anime, String) -> Unit,
  onPlayClick: (Anime, String) -> Unit,
  onToggleWatchlist: (Anime) -> Unit,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  // 1.0.2: like the carousels, reports each page's anime when it composes
  // (visible page + neighbours) so the caller can lazily probe playability.
  onItemVisible: ((Anime) -> Unit)? = null,
  // Single gyroscope listener lives in HomeScreen; the offset is passed in so
  // this hero does not register a second sensor listener.
  parallaxOffset: ParallaxOffset = ParallaxOffset(),
  modifier: Modifier = Modifier,
) {
  if (items.isEmpty()) return

  val pagerState = rememberPagerState(pageCount = { items.size })
  val pulseAlpha = rememberNeonPulseAlpha()

  // If the hero list identity changes (e.g. a refresh returns a shorter list)
  // and the current page no longer exists, go back to the first page instead
  // of leaving the pager on an out-of-range page.
  LaunchedEffect(items) {
    if (items.isNotEmpty() && pagerState.currentPage >= items.size) {
      pagerState.scrollToPage(0)
    }
  }

  LaunchedEffect(pagerState.currentPage) {
    onActivePageChanged(pagerState.currentPage)
  }

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(12.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    HorizontalPager(
      state = pagerState,
      contentPadding = PaddingValues(horizontal = 16.dp),
      pageSpacing = 14.dp,
      modifier = Modifier.fillMaxWidth().testTag("hero_carousel_pager"),
    ) { page ->
      val anime = items.getOrNull(page) ?: return@HorizontalPager
      LaunchedEffect(anime.id) { onItemVisible?.invoke(anime) }
      val sharedKey = "hero_poster_${anime.id}"
      val isFocused = page == pagerState.currentPage
      HeroGlassCard(
        anime = anime,
        sharedKey = sharedKey,
        sharedTransitionScope = sharedTransitionScope,
        animatedVisibilityScope = animatedVisibilityScope,
        isInWatchlist = anime.id in watchlistIds,
        parallaxOffset = if (isFocused) parallaxOffset else ParallaxOffset(),
        pulseAlpha = if (isFocused) pulseAlpha else 0.35f,
        onCardClick = { onAnimeClick(anime, sharedKey) },
        onPlayClick = { onPlayClick(anime, sharedKey) },
        onToggleWatchlist = { onToggleWatchlist(anime) },
      )
    }

    HeroPagerIndicators(
      pageCount = items.size,
      currentPage = pagerState.currentPage,
    )
  }
}

@Composable
private fun HeroGlassCard(
  anime: Anime,
  sharedKey: String,
  sharedTransitionScope: SharedTransitionScope?,
  animatedVisibilityScope: AnimatedVisibilityScope?,
  isInWatchlist: Boolean,
  parallaxOffset: ParallaxOffset,
  pulseAlpha: Float,
  onCardClick: () -> Unit,
  onPlayClick: () -> Unit,
  onToggleWatchlist: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  // 1.0.20 (Neon/Manga/Royal): the hero card + poster take the Neon
  // 10px chamfer in Neon only; the play button takes the per-theme
  // shape/glow/shadow (see ThemeOverlays.kt). Other themes keep the
  // 1.0.13 rounded card (24dp) and poster (18dp).
  val themeMode = LocalMehrThemeMode.current
  val isNeon = isNeonTheme()
  val isManga = isMangaTheme()
  val cardShape =
    if (isNeon) CutCornerShape(10.dp) else RoundedCornerShape(24.dp)
  val density = LocalDensity.current

  val bgShiftX = with(density) { (parallaxOffset.x * 8.dp.toPx()) }
  val bgShiftY = with(density) { (parallaxOffset.y * 6.dp.toPx()) }
  val posterShiftX = with(density) { (parallaxOffset.x * 16.dp.toPx()) }
  val posterShiftY = with(density) { (parallaxOffset.y * 12.dp.toPx()) }
  val textShiftX = with(density) { (parallaxOffset.x * 22.dp.toPx()) }
  val textShiftY = with(density) { (parallaxOffset.y * 14.dp.toPx()) }

  val posterDominantColor =
    remember(anime.accentColorHex) { parseHexColorOrNull(anime.accentColorHex) }
  val ambientAccent = posterDominantColor ?: MaterialTheme.colorScheme.primary

  Box(
    modifier =
      Modifier.fillMaxWidth()
        .height(238.dp)
        .clip(cardShape)
        .background(mehrColors.glassSurface)
        .neonEdgeGlow(
          shape = cardShape,
          enabled = true,
          accentColor = MaterialTheme.colorScheme.primary,
          secondaryAccent = ambientAccent,
          pulseAlpha = pulseAlpha,
          borderWidth = 1.dp,
        )
        .clickable(onClick = onCardClick)
        .testTag("hero_card_${anime.id}"),
  ) {
    val posterPlaceholder = rememberPosterPlaceholderPainter()
    // Layer 1 (Slowest): Atmospheric blurred/tinted backdrop + ambient light behind card
    PosterImage(
      candidates =
        listOf(anime.bannerImageUrl, anime.coverImageUrl) +
          anime.posterAlternates,
      contentDescription = null,
      contentScale = ContentScale.Crop,
      placeholder = posterPlaceholder,
      modifier =
        Modifier.fillMaxSize()
          .graphicsLayer {
            scaleX = 1.12f
            scaleY = 1.12f
            translationX = bgShiftX
            translationY = bgShiftY
          }
          .alpha(0.24f),
    )

    Box(
      modifier =
        Modifier.fillMaxSize()
          .background(
            Brush.horizontalGradient(
              colors =
                listOf(
                  MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                  mehrColors.glassSurface.copy(alpha = 0.82f),
                  ambientAccent.copy(alpha = 0.16f),
                )
            )
          )
    )

    // Content Split: 40% Poster on Right (Start in RTL), 60% Info on Left (End in RTL)
    Row(
      modifier = Modifier.fillMaxSize().padding(14.dp),
      horizontalArrangement = Arrangement.spacedBy(14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      // Layer 2 (Medium speed): 40% Right-side Poster with 2:3 ratio & Liquid Morph sharedElement
      Box(
        modifier =
          Modifier.weight(0.40f)
            .fillMaxHeight()
            .graphicsLayer {
              translationX = posterShiftX
              translationY = posterShiftY
            },
        contentAlignment = Alignment.Center,
      ) {
        val posterShape =
          if (isNeon) CutCornerShape(10.dp) else RoundedCornerShape(18.dp)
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
              .clip(posterShape)
              .neonEdgeGlow(
                shape = posterShape,
                enabled = true,
                accentColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                secondaryAccent = ambientAccent.copy(alpha = 0.5f),
                pulseAlpha = pulseAlpha,
                borderWidth = 1.dp,
              ),
        )

        // 1.0.20 (Manga): tilted sticker on the poster's inline-end
        // corner (top-left in RTL) — top 30dp, 10dp in from the edge.
        // RULE, real data only: shown only while the anime is
        // currently airing AND its latest aired episode is fresh —
        // the next episode airs within 7 days, so the latest episode
        // aired within the current weekly cycle. The text is the real
        // latest episode number ("قسمت N"). No next-airing info, or
        // nothing aired yet, shows no sticker at all — never a guess.
        // (The poster has no 'جدید'/'داغ' badge to rotate; the
        // trending badge below is the real "hot" badge.)
        heroStickerEpisode(anime)?.let { episode ->
          MangaSticker(
            text = "${stringResource(R.string.episode_prefix)} ${toPersianNumber(episode)}",
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 30.dp, end = 10.dp),
          )
        }
      }

      // Layer 3 (Foreground speed): 60% Left-side Info, Badges, Score, and Pill Play CTA
      Column(
        modifier =
          Modifier.weight(0.60f)
            .fillMaxHeight()
            .graphicsLayer {
              translationX = textShiftX
              translationY = textShiftY
            },
        verticalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Surface(
              // 1.0.20 (Neon): badges are pink #ff2e7e with a 0 0 10px
              // pink glow. (Manga): the "hot" badge tilts -4deg.
              // There is no 'جدید'/'داغ' badge in the app — this
              // trending badge is the real "hot" badge.
              modifier =
                Modifier.then(
                  if (isManga) Modifier.graphicsLayer { rotationZ = -4f } else Modifier
                ).then(
                  if (isNeon) Modifier.neonBadgeGlow(RoundedCornerShape(100.dp)) else Modifier
                ),
              shape = RoundedCornerShape(100.dp),
              color =
                if (isNeon) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
            ) {
              Text(
                text = stringResource(R.string.hero_trending_badge),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color =
                  if (isNeon) Color.White else MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
              )
            }

            anime.averageScore?.let { score ->
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Star,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(14.dp),
                )
                Text(
                  text = formatScorePersian(score),
                  style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                  color = MaterialTheme.colorScheme.onSurface,
                )
              }
            }
          }

          Text(
            text = anime.displayTitle,
            // 1.0.20 (Neon): app/details titles glow 0 0 12px
            // rgba(0,224,255,.45). No-op outside Neon.
            style =
              MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                .withNeonTitleGlow(),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )

          // 1.0.2: dub removed — everything the app plays is Persian
          // subtitled, so only the subtitle badge is shown. (The dub badge
          // colours still exist in the theme — ui/theme is not owned here —
          // and DetailsScreen, owned by another round, may still use them.)
          Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            AudioGlassBadge(
              icon = Icons.Rounded.ClosedCaption,
              label = stringResource(R.string.badge_persian_sub),
              containerColor = mehrColors.subBadgeContainer,
              contentColor = mehrColors.subBadgeContent,
            )
          }

          Text(
            text = buildHeroMetaLine(anime),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          // 1.0.20 (Neon/Manga/Royal): primary button — Neon chamfer
          // (10px cut) + cyan button glow, Manga 3px radius + 3px 3px
          // 0 #e62e2e hard shadow + 1.6px #0d0d0d border, Royal /
          // Emerald Cinema emerald button glow. See ThemeOverlays.kt.
          val playShape = primaryButtonShape(themeMode)
          Button(
            onClick = onPlayClick,
            modifier =
              Modifier.weight(1f)
                .minimumInteractiveComponentSize()
                .testTag("hero_play_${anime.id}")
                .primaryButtonGlow(themeMode, playShape)
                .then(
                  if (isManga) Modifier.mangaHardShadow(playShape) else Modifier
                ),
            shape = playShape,
            border =
              if (isManga) BorderStroke(1.6.dp, MaterialTheme.colorScheme.onPrimary)
              else null,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
              ),
          ) {
            Icon(
              imageVector = Icons.Rounded.PlayArrow,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
              text = stringResource(R.string.hero_play_cta),
              style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
              maxLines = 1,
            )
          }

          Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
          ) {
            IconButton(
              onClick = onToggleWatchlist,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("hero_bookmark_${anime.id}"),
            ) {
              Icon(
                imageVector =
                  if (isInWatchlist) Icons.Rounded.Bookmark else Icons.Outlined.BookmarkBorder,
                contentDescription = stringResource(R.string.cd_bookmark),
                tint =
                  if (isInWatchlist) MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.onSurface,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun AudioGlassBadge(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  label: String,
  containerColor: Color,
  contentColor: Color,
) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = containerColor.copy(alpha = 0.88f),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = contentColor,
        modifier = Modifier.size(12.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = contentColor,
        maxLines = 1,
      )
    }
  }
}

@Composable
private fun HeroPagerIndicators(
  pageCount: Int,
  currentPage: Int,
) {
  Row(
    horizontalArrangement = Arrangement.spacedBy(6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    repeat(pageCount) { index ->
      val selected = index == currentPage
      val width by
        animateDpAsState(
          targetValue = if (selected) 24.dp else 7.dp,
          animationSpec = spring(),
          label = "pager_dot_width",
        )
      val color by
        animateColorAsState(
          targetValue =
            if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
          label = "pager_dot_color",
        )
      Box(
        modifier =
          Modifier.height(7.dp)
            .width(width)
            .clip(CircleShape)
            .background(color)
      )
    }
  }
}

/**
 * 1.0.20 (Manga home sticker): the latest aired episode number, or
 * null when there is nothing genuinely new to say. The rule is
 * strict on purpose — the sticker must never claim "new" from a
 * guess: the anime must have a next airing episode scheduled within
 * 7 days (so the latest episode aired within the current weekly
 * cycle) and at least one episode must have aired already. Finished
 * shows (no next airing) and unknown schedules show no sticker.
 */
private fun heroStickerEpisode(anime: Anime): Int? {
  val next = anime.nextAiringEpisode ?: return null
  val latest = (next.episode - 1).takeIf { it >= 1 } ?: return null
  val fresh = next.timeUntilAiringSec?.let { it in 0L..7L * 24 * 3600 } ?: false
  return if (fresh) latest else null
}

@Composable
private fun buildHeroMetaLine(anime: Anime): String {
  val formatLabel = stringResource(anime.format.labelRes)
  val epUnit = stringResource(R.string.episode_prefix)
  return buildList {
    add(formatLabel)
    anime.seasonYear?.let { add(toPersianNumber(it)) }
    anime.episodesCount?.let { add("${toPersianNumber(it)} $epUnit") }
    if (anime.genres.isNotEmpty()) {
      add(anime.genres.take(2).joinToString("، "))
    }
  }.joinToString(" • ")
}

internal fun formatScorePersian(scorePercent: Int): String {
  val tenths = (scorePercent / 10.0)
  val formatted = String.format(java.util.Locale.US, "%.1f", tenths).replace('.', '٫')
  return toPersianDigitsString(formatted)
}

internal fun toPersianNumber(value: Int): String = toPersianDigitsString(value.toString())

internal fun toPersianDigitsString(input: String): String {
  if (!com.example.ui.theme.NumberFormatConfig.shouldUsePersianDigits()) return input
  val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
  return input.map { ch ->
    if (ch in '0'..'9') persianDigits[ch - '0'] else ch
  }.joinToString("")
}
