@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.details.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.remote.streaming.SourceIds
import com.example.domain.model.Anime
import com.example.ui.home.components.formatScorePersian
import com.example.ui.home.components.liquidMorphPoster
import com.example.ui.home.components.neonEdgeGlow
import com.example.ui.home.components.parseHexColorOrNull
import com.example.ui.home.components.rememberNeonPulseAlpha
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.HeroFrame
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.LocalMehrThemeStyle
import com.example.ui.theme.MangaSticker
import com.example.ui.theme.isGlassThemeActive
import com.example.ui.theme.withNeonTitleGlow
import com.example.ui.components.PosterImage

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailsHeroHeader(
  anime: Anime,
  sharedKey: String,
  sharedTransitionScope: SharedTransitionScope?,
  animatedVisibilityScope: AnimatedVisibilityScope?,
  onBackClick: () -> Unit,
  // 1.0.12: highest-watched episode number (null = nothing watched
  // yet) — shown as the small badge above the title (Solution 2).
  highestWatchedEpisodeNumber: Int? = null,
  // fix230: every poster candidate failed to load — the
  // caller borrows the same title's poster from the next
  // source. Fires once per candidate set.
  onPosterAllFailed: (() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  // 1.0.13 (Phase 3): the hero is framed per theme — double gold
  // frame (Royal / Emerald Cinema / Blend / Gold), cut corners +
  // glow (Crimson / Neon), glass (Violet / Glass), thick white
  // frame + red shadow (Manga). The banner layout itself is
  // untouched; only its framing changes.
  val themeStyle = LocalMehrThemeStyle.current
  val pulseAlpha = rememberNeonPulseAlpha()
  val bgColor = MaterialTheme.colorScheme.background
  val accentColor = parseHexColorOrNull(anime.accentColorHex) ?: MaterialTheme.colorScheme.primary
  // 1.0.20 (Glass): the sample's hero image radius is 24px. The shared
  // posterShape token stays 20dp for the grid cards — only the hero
  // poster itself takes 24dp, and only in Glass.
  val posterShape =
    if (isGlassThemeActive()) RoundedCornerShape(24.dp) else themeStyle.posterShape
  // m-P13: shared placeholder/error/fallback paint for banner and poster.
  val imageFallback = ColorPainter(MaterialTheme.colorScheme.surfaceContainerLow)

  Box(modifier = modifier.fillMaxWidth()) {
    // Banner Image with atmospheric fade to background color
    Box(
      modifier =
        Modifier.fillMaxWidth()
          .height(256.dp)
          .liquidMorphPoster(
            sharedKey = "${sharedKey}_banner",
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = animatedVisibilityScope,
          )
    ) {
      // 1.0.29: cleaned title — no season suffix in the hero.
      val safeTitle = anime.cleanTitle.ifBlank { stringResource(R.string.anime_untitled) }
      PosterImage(
        candidates =
          listOf(anime.bannerImageUrl, anime.coverImageUrl) +
            anime.posterAlternates,
        contentDescription = safeTitle,
        contentScale = ContentScale.Crop,
        // m-P13: never show a blank hole while loading or when the URL fails.
        placeholder = imageFallback,
        modifier = Modifier.fillMaxSize(),
      )

      // Top subtle scrim for back button readability + bottom smooth fade into background
      Box(
        modifier =
          Modifier.fillMaxSize()
            .background(
              Brush.verticalGradient(
                0.0f to Color.Black.copy(alpha = 0.55f),
                0.40f to accentColor.copy(alpha = 0.14f),
                0.78f to bgColor.copy(alpha = 0.78f),
                1.0f to bgColor,
              )
            )
      )

      // 1.0.13: double gold frame — outer gold rule at the banner's
      // edge + an inset gold rule (the "curtain frame") + a gold line
      // along the banner's bottom. Glass themes get a translucent
      // white rule instead.
      if (themeStyle.heroFrame == HeroFrame.DOUBLE_GOLD) {
        Box(
          modifier =
            Modifier.fillMaxSize()
              .padding(6.dp)
              .border(
                width = 1.dp,
                color = mehrColors.goldAccent.copy(alpha = 0.7f),
                shape = RoundedCornerShape(8.dp),
              )
        )
        Box(
          modifier =
            Modifier.fillMaxSize()
              .padding(10.dp)
              .border(
                width = 1.dp,
                color = mehrColors.goldAccent.copy(alpha = 0.35f),
                shape = RoundedCornerShape(6.dp),
              )
        )
        Box(
          modifier =
            Modifier.align(Alignment.BottomCenter)
              .fillMaxWidth()
              .height(2.dp)
              .background(
                Brush.horizontalGradient(
                  colors =
                    listOf(
                      Color.Transparent,
                      mehrColors.goldAccent.copy(alpha = 0.9f),
                      Color.Transparent,
                    )
                )
              )
        )
      }
      if (themeStyle.heroFrame == HeroFrame.GLASS) {
        Box(
          modifier =
            Modifier.fillMaxSize()
              .padding(6.dp)
              .border(
                width = 1.dp,
                color = Color.White.copy(alpha = 0.25f),
                shape = RoundedCornerShape(12.dp),
              )
        )
      }

      // Top overlay glassmorphic back button
      Surface(
        modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 16.dp, vertical = 12.dp),
        shape = CircleShape,
        color = mehrColors.glassSurface.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.5f)),
      ) {
        IconButton(
          onClick = onBackClick,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("details_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = stringResource(R.string.cd_back),
            tint = MaterialTheme.colorScheme.onSurface,
          )
        }
      }

      // 1.0.20 (Manga): tilted sticker on the banner's inline-end
      // corner (top-left in RTL) — top 30dp, 10dp in from the edge.
      // RULE, real data only: the anime's REAL score as 'N.N ★'
      // (formatScorePersian: percent → tenths, e.g. 85 → "۸٫۵").
      // No score means no sticker — never a guessed number. The
      // banner's top-left corner is empty (the back button sits at
      // the top-start/right), so nothing collides here.
      anime.averageScore?.let { score ->
        MangaSticker(
          text = "${formatScorePersian(score)} ★",
          modifier = Modifier.align(Alignment.TopEnd).padding(top = 30.dp, end = 10.dp),
        )
      }
    }

    // Overlapping Poster (Right in RTL) + Metadata (Left in RTL)
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .padding(top = 168.dp, start = 16.dp, end = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(16.dp),
      verticalAlignment = Alignment.Bottom,
    ) {
      // 1.0.29: cleaned title — no season suffix in the hero.
      val safeTitle = anime.cleanTitle.ifBlank { stringResource(R.string.anime_untitled) }
      // Overlapping 2:3 Poster receiving Liquid Morph transition
      PosterImage(
        candidates = anime.posterCandidates,
        contentDescription = safeTitle,
        contentScale = ContentScale.Crop,
        // m-P13: placeholder so a missing poster is a tinted
        // surface, not an empty gap.
        placeholder = imageFallback,
        onAllFailed = onPosterAllFailed,
        modifier =
          Modifier.width(118.dp)
            .aspectRatio(2f / 3f)
            .liquidMorphPoster(
              sharedKey = sharedKey,
              sharedTransitionScope = sharedTransitionScope,
              animatedVisibilityScope = animatedVisibilityScope,
            )
            .clip(posterShape)
            .then(
              when (themeStyle.heroFrame) {
                // Cut corners + glow edge in the theme's glow colour.
                HeroFrame.CLIPPED ->
                  Modifier.neonEdgeGlow(
                    shape = posterShape,
                    enabled = true,
                    accentColor = themeStyle.glowColor ?: MaterialTheme.colorScheme.primary,
                    secondaryAccent = accentColor,
                    pulseAlpha = pulseAlpha,
                    borderWidth = 1.dp,
                  )
                // Thick white frame + red offset shadow.
                HeroFrame.THICK_WHITE ->
                  Modifier.shadow(
                    elevation = 8.dp,
                    shape = posterShape,
                    spotColor = Color(0xFFE62E2E),
                    ambientColor = Color(0xFFE62E2E),
                  ).border(
                    width = 1.6.dp,
                    color = Color.White,
                    shape = posterShape,
                  )
                // Double-gold themes: a gold frame on the poster itself.
                HeroFrame.DOUBLE_GOLD ->
                  Modifier.border(
                    width = 1.5.dp,
                    color = mehrColors.goldAccent.copy(alpha = 0.85f),
                    shape = posterShape,
                  )
                // Glass and unframed themes keep the existing glow.
                HeroFrame.GLASS,
                HeroFrame.NONE ->
                  Modifier.neonEdgeGlow(
                    shape = posterShape,
                    enabled = true,
                    accentColor = MaterialTheme.colorScheme.primary,
                    secondaryAccent = accentColor,
                    pulseAlpha = pulseAlpha,
                    borderWidth = 1.dp,
                  )
              }
            ),
      )

      Column(
        modifier = Modifier.weight(1f).padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        // 1.0.12: "last watched episode" badge (Solution 2 — Amin's
        // choice): a small pill ABOVE the title, carrying only the
        // episode number — the percentage stays in the continue banner
        // and on the episode row. Colours are the sample's exact
        // values (dark-green pill, light-green text).
        if (highestWatchedEpisodeNumber != null) {
          Surface(
            shape = RoundedCornerShape(999.dp),
            color = Color(0xFF0E2A1F),
            border = BorderStroke(1.dp, Color(0xFF1D4A38)),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 11.dp, vertical = 3.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = Color(0xFFC9F2DD),
                modifier = Modifier.size(13.dp),
              )
              Text(
                text =
                  stringResource(
                    R.string.details_last_watched_episode_short,
                    toPersianNumber(highestWatchedEpisodeNumber),
                  ),
                style = MaterialTheme.typography.labelMedium,
                color = Color(0xFFC9F2DD),
              )
            }
          }
        }

        Text(
          text = safeTitle,
          // 1.0.20 (Neon): app/details titles glow 0 0 12px
          // rgba(0,224,255,.45). No-op outside Neon.
          style =
            MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
              .withNeonTitleGlow(),
          color = MaterialTheme.colorScheme.onBackground,
        )

        // 1.0.29: the subtitle hides when the romaji equals the title
        // being shown (cleaned) OR the raw title — a suffixed romaji
        // ("X Season 2") must not smuggle the season back under the
        // cleaned title.
        anime.romajiTitle.takeIf { it.isNotBlank() && it != anime.cleanTitle && it != anime.displayTitle }?.let { romaji ->
          Text(
            text = romaji,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          // 1.0.49 (Fix 3): trailer badge — sex-video only, details
          // page only (never on list cards, feeds or search). A badge,
          // never an exclusion: duration alone WILL catch some real
          // short movies, and keywords miss trailers that don't say
          // so — no source ships a ground-truth "is_trailer" flag.
          if (isTrailerLike(anime)) {
            MetaPill(
              text = stringResource(R.string.trailer_badge),
              containerColor = Color(0xFF4A3600),
              contentColor = Color(0xFFFFCA28),
            )
          }
          anime.averageScore?.let { score ->
            MetaPill(
              text = formatScorePersian(score),
              leadingStar = true,
              containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.20f),
              contentColor = MaterialTheme.colorScheme.primary,
            )
          }
          anime.seasonYear?.let { year ->
            MetaPill(
              text = toPersianNumber(year),
              containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
              contentColor = MaterialTheme.colorScheme.onSurface,
            )
          }
          // 1.0.65: the tag under the title is kind-based for adult
          // items (see detailsKindTagText below); normal anime keep
          // the format pill exactly as before.
          MetaPill(
            text = detailsKindTagText(anime),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
          )
          MetaPill(
            text = stringResource(anime.status.labelRes),
            containerColor = mehrColors.glassSurface,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

/**
 * 1.0.49 (Fix 3): "trailer-like" — duration under 3 minutes, OR the
 * title says trailer/teaser/preview/promo, OR a tag says trailer.
 * Duration comes from the parsed durationMinutes (null duration
 * falls back to the title/tags rule only). The 180 s line is exact
 * on minutes: durationMinutes 2 means the real length is in
 * [120, 180) — always under 180; 3 means [180, 240) — never under.
 * Sex-video only: that is where the user saw the trailers.
 */
private val TRAILER_KEYWORDS = listOf("trailer", "teaser", "preview", "promo")

private fun isTrailerLike(anime: Anime): Boolean {
  if (SourceIds.kindOf(anime.id) != SourceIds.SourceKind.SEXVIDEO) return false
  val durationSeconds = anime.durationMinutes?.times(60)
  if (durationSeconds != null && durationSeconds < 180) return true
  if (TRAILER_KEYWORDS.any { anime.displayTitle.contains(it, ignoreCase = true) }) return true
  if (anime.genres.any { it.contains("trailer", ignoreCase = true) }) return true
  return false
}

/**
 * 1.0.65: the small tag under the details title, by content kind.
 * A sex video or a hentai title never sets a format, so the format
 * pill defaulted to UNKNOWN ("انیمه") for them. Normal anime keep
 * the format pill exactly as before (UNKNOWN still reads "انیمه").
 * Detection reuses [SourceIds.kindOf] — the same mechanism the
 * trailer badge above already uses. Only this tag changes; the
 * format pill on list cards, search and home is untouched.
 */
@Composable
private fun detailsKindTagText(anime: Anime): String =
  when (SourceIds.kindOf(anime.id)) {
    SourceIds.SourceKind.ANIMATION -> stringResource(R.string.animation_title)
    SourceIds.SourceKind.SEXVIDEO -> stringResource(R.string.details_kind_sex_video)
    SourceIds.SourceKind.HANIME, SourceIds.SourceKind.HENTAI_FALLBACK ->
      stringResource(R.string.adult_search_tab_hentai)
    else -> stringResource(anime.format.labelRes)
  }

@Composable
private fun MetaPill(
  text: String,
  containerColor: Color,
  contentColor: Color,
  leadingStar: Boolean = false,
) {
  Surface(
    shape = RoundedCornerShape(100.dp),
    color = containerColor,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      if (leadingStar) {
        Icon(
          imageVector = Icons.Rounded.Star,
          contentDescription = null,
          tint = contentColor,
          modifier = Modifier.size(12.dp),
        )
      }
      Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
        color = contentColor,
        maxLines = 1,
      )
    }
  }
}
