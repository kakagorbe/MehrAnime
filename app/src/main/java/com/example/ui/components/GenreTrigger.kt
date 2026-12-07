package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LocalOffer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalMehrColors

/**
 * 1.0.71: the genres trigger — Amin's approved sample. A small
 * content-width capsule (tag icon + «ژانرها» + arrow, like the
 * downloads selection capsule): tap expands every genre as chips,
 * tap again hides them. One component for all four details kinds
 * (anime / hentai / sex-video / comic) so the behaviour is
 * identical everywhere. Renders nothing when there are no genres.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GenreTrigger(
  genres: List<String>,
  modifier: Modifier = Modifier,
  stateKey: String = "",
) {
  val clean = genres.map { it.trim() }.filter { it.isNotBlank() }.distinct()
  if (clean.isEmpty()) return
  var expanded by rememberSaveable(stateKey) { mutableStateOf(false) }
  Column(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Surface(
      onClick = { expanded = !expanded },
      shape = RoundedCornerShape(100.dp),
      color = MaterialTheme.colorScheme.surfaceContainerLow,
      border =
        BorderStroke(
          width = 1.dp,
          color = LocalMehrColors.current.goldAccent.copy(alpha = 0.45f),
        ),
      modifier = Modifier.testTag("genre_trigger"),
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.LocalOffer,
          contentDescription = null,
          tint = LocalMehrColors.current.goldAccent,
          modifier = Modifier.size(16.dp),
        )
        Text(
          text = stringResource(R.string.details_genres),
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
        )
        Icon(
          imageVector =
            if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(18.dp),
        )
      }
    }
    AnimatedVisibility(
      visible = expanded,
      enter = expandVertically() + fadeIn(),
      exit = shrinkVertically() + fadeOut(),
    ) {
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        clean.forEach { genre ->
          Surface(
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
          ) {
            Text(
              text = genre,
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
          }
        }
      }
    }
  }
}

/**
 * 1.0.71: the chapter/episode order toggle — same small capsule
 * family as [GenreTrigger]. Default is oldest first everywhere;
 * tapping reverses to newest first (and back). The label names
 * the order currently shown.
 */
@Composable
fun EpisodeSortButton(
  newestFirst: Boolean,
  onToggle: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    onClick = onToggle,
    shape = RoundedCornerShape(100.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border =
      BorderStroke(
        width = 1.dp,
        color = LocalMehrColors.current.goldAccent.copy(alpha = 0.45f),
      ),
    modifier = modifier.testTag("episode_sort_button"),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.Sort,
        contentDescription = null,
        tint = LocalMehrColors.current.goldAccent,
        modifier = Modifier.size(16.dp),
      )
      Text(
        text =
          stringResource(
            if (newestFirst) R.string.sort_newest_first else R.string.sort_oldest_first
          ),
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
      )
    }
  }
}
