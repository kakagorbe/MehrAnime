@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.example.ui.home.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.domain.model.Anime
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.theme.LocalMehrColors

/**
 * Animation videos carry long descriptive titles, so their card
 * is horizontal 16:9 with room for 2-3 title lines plus real
 * duration/views. Missing metadata is hidden, never invented.
 */
@Composable
fun AnimationWideCard(
  anime: Anime,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  sharedKey: String = "animation_poster_${anime.id}",
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
) {
  Row(
    modifier =
      modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .clickable(onClick = onClick)
        .padding(vertical = 6.dp)
        .testTag("animation_card_${anime.id}"),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    AnimationThumbnail(
      anime = anime,
      sharedKey = sharedKey,
      sharedTransitionScope = sharedTransitionScope,
      animatedVisibilityScope = animatedVisibilityScope,
      modifier = Modifier.width(168.dp),
    )
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Text(
        text = anime.displayTitle.ifBlank {
          stringResource(R.string.anime_untitled)
        },
        style = MaterialTheme.typography.bodyMedium.copy(
          fontWeight = FontWeight.SemiBold,
        ),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
      )
      AnimationMetaText(anime)
    }
  }
}

@Composable
fun AnimationCarouselCard(
  anime: Anime,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  sharedKey: String = "animation_poster_${anime.id}",
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
) {
  Column(
    modifier =
      modifier
        .width(260.dp)
        .clip(RoundedCornerShape(16.dp))
        .clickable(onClick = onClick)
        .testTag("animation_card_${anime.id}"),
    verticalArrangement = Arrangement.spacedBy(7.dp),
  ) {
    AnimationThumbnail(
      anime = anime,
      sharedKey = sharedKey,
      sharedTransitionScope = sharedTransitionScope,
      animatedVisibilityScope = animatedVisibilityScope,
      modifier = Modifier.fillMaxWidth(),
    )
    Text(
      text = anime.displayTitle.ifBlank {
        stringResource(R.string.anime_untitled)
      },
      style = MaterialTheme.typography.bodyMedium.copy(
        fontWeight = FontWeight.SemiBold,
      ),
      color = MaterialTheme.colorScheme.onSurface,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
    AnimationMetaText(anime)
  }
}

@Composable
private fun AnimationThumbnail(
  anime: Anime,
  sharedKey: String,
  sharedTransitionScope: SharedTransitionScope?,
  animatedVisibilityScope: AnimatedVisibilityScope?,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  val shape = RoundedCornerShape(14.dp)
  Surface(
    modifier =
      modifier
        .aspectRatio(16f / 9f)
        .liquidMorphPoster(
          sharedKey = sharedKey,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
        ),
    shape = shape,
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.36f)),
  ) {
    Box(modifier = Modifier.fillMaxSize()) {
      val placeholder = rememberPosterPlaceholderPainter()
      AsyncImage(
        model = anime.coverImageUrl,
        contentDescription =
          anime.displayTitle.ifBlank {
            stringResource(R.string.anime_untitled)
          },
        contentScale = ContentScale.Crop,
        placeholder = placeholder,
        error = placeholder,
        fallback = placeholder,
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
}

@Composable
private fun AnimationMetaText(anime: Anime) {
  val duration = formatAnimationDuration(anime.durationSeconds)
  val views =
    if (anime.views > 0L) {
      stringResource(
        R.string.animation_views_format,
        formatCompactViews(anime.views),
      )
    } else {
      null
    }
  val meta = listOfNotNull(duration, views).joinToString(" • ")
  if (meta.isNotBlank()) {
    Text(
      text = meta,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

private fun formatAnimationDuration(seconds: Int?): String? {
  val value = seconds?.takeIf { it > 0 } ?: return null
  val hours = value / 3600
  val minutes = (value % 3600) / 60
  val rest = value % 60
  return if (hours > 0) {
    "%d:%02d:%02d".format(hours, minutes, rest)
  } else {
    "%d:%02d".format(minutes, rest)
  }
}

private fun formatCompactViews(views: Long): String =
  when {
    views >= 1_000_000L -> "%.1fM".format(views / 1_000_000.0)
    views >= 1_000L -> "%.1fK".format(views / 1_000.0)
    else -> views.toString()
  }

fun androidx.compose.foundation.lazy.LazyListScope.animationCarouselSection(
  sectionKey: String,
  title: String,
  items: List<Anime>,
  maxItems: Int = 30,
  sharedTransitionScope: SharedTransitionScope? = null,
  animatedVisibilityScope: AnimatedVisibilityScope? = null,
  onSeeAllClick: (() -> Unit)? = null,
  onAnimeClick: (Anime, String) -> Unit,
) {
  if (items.isEmpty()) return
  item(key = "${sectionKey}_header") {
    HomeSectionHeader(
      title = title,
      showSeeAll = onSeeAllClick != null,
      onSeeAllClick = onSeeAllClick ?: {},
    )
  }
  item(key = "${sectionKey}_row") {
    androidx.compose.foundation.lazy.LazyRow(
      state = rememberStableLazyListState("home_row_${sectionKey}_scroll"),
      contentPadding =
        androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      items(
        items = items.take(maxItems),
        key = { anime -> "${sectionKey}_${anime.id}" },
      ) { anime ->
        val sharedKey = "${sectionKey}_poster_${anime.id}"
        AnimationCarouselCard(
          anime = anime,
          sharedKey = sharedKey,
          sharedTransitionScope = sharedTransitionScope,
          animatedVisibilityScope = animatedVisibilityScope,
          onClick = { onAnimeClick(anime, sharedKey) },
        )
      }
    }
  }
}
