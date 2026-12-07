package com.example.ui.home.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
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
import com.example.domain.model.ContinueWatchingProgress
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.theme.LocalMehrColors

@Composable
fun ContinueWatchingSection(
  items: List<ContinueWatchingProgress>,
  onContinueClick: (ContinueWatchingProgress) -> Unit,
  onSeeAllClick: () -> Unit,
  parallaxOffset: ParallaxOffset = ParallaxOffset(),
  modifier: Modifier = Modifier,
) {
  if (items.isEmpty()) return

  val rowState = rememberStableLazyListState("home_continue_watching_scroll")
  val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = rowState)

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    HomeSectionHeader(
      title = stringResource(R.string.section_continue_watching),
      seeAllTestTag = "continue_watching_see_all",
      onSeeAllClick = onSeeAllClick,
    )

    LazyRow(
      state = rowState,
      flingBehavior = snapFlingBehavior,
      modifier = Modifier.fillMaxWidth().testTag("continue_watching_row"),
      contentPadding = PaddingValues(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      items(items = items, key = { it.animeId }) { item ->
        ContinueWatchingCard(
          item = item,
          parallaxOffset = parallaxOffset,
          onClick = { onContinueClick(item) },
        )
      }
    }
  }
}

@Composable
private fun ContinueWatchingCard(
  item: ContinueWatchingProgress,
  parallaxOffset: ParallaxOffset,
  onClick: () -> Unit,
) {
  val mehrColors = LocalMehrColors.current
  val cardShape = RoundedCornerShape(18.dp)
  val interactionSource = remember { MutableInteractionSource() }

  Surface(
    modifier =
      Modifier.width(248.dp)
        .height(104.dp)
        .minimumInteractiveComponentSize()
        .tilt3DCard(
          shape = cardShape,
          interactionSource = interactionSource,
          parallaxOffset = parallaxOffset,
          maxTiltDegrees = 3.5f,
        )
        .clip(cardShape)
        .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
        .testTag("continue_watching_card_${item.animeId}"),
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
        AsyncImage(
          model = item.coverImageUrl,
          contentDescription = item.animeTitle,
          contentScale = ContentScale.Crop,
          placeholder = posterPlaceholder,
          error = posterPlaceholder,
          fallback = posterPlaceholder,
          modifier = Modifier.fillMaxSize(),
        )
        Box(
          modifier =
            Modifier.fillMaxSize()
              .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.35f))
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
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = item.animeTitle,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text =
              item.episodeTitle.ifBlank {
                stringResource(
                  R.string.continue_episode_label,
                  toPersianNumber(item.episodeNumber),
                )
              },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          val percent = (item.progressFraction * 100).toInt().coerceIn(0, 100)
          Text(
            text = stringResource(R.string.continue_watched_percent, toPersianNumber(percent)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          // Accent Progress Track: 0% draws as 0% — a minimum width is only
          // applied when there is real progress to show.
          Box(
            modifier =
              Modifier.fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(100.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
          ) {
            val progressFraction = item.progressFraction.coerceIn(0f, 1f)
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
        }
      }
    }
  }
}
