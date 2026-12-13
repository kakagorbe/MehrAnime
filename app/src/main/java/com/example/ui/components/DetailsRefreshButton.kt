package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R

/**
 * fix232: the small «🔄 آپدیت» capsule beside the episode /
 * chapter list header on every details page (anime,
 * hentai, 18+ video, animation, comic). While a refresh
 * runs it shows a spinner plus a generic checking label
 * ([progressText] — never a source name, fix233) and
 * ignores taps; the list below stays
 * exactly as it was until fresh rows land.
 */
@Composable
fun DetailsRefreshButton(
  isRefreshing: Boolean,
  progressText: String?,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(100.dp),
    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
    border =
      BorderStroke(
        width = 1.dp,
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
      ),
    modifier =
      modifier
        .alpha(if (isRefreshing) 0.75f else 1f)
        .clickable(enabled = !isRefreshing) { onClick() },
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (isRefreshing) {
        CircularProgressIndicator(
          modifier = Modifier.size(14.dp),
          strokeWidth = 2.dp,
          color = MaterialTheme.colorScheme.primary,
        )
      } else {
        Icon(
          imageVector = Icons.Rounded.Refresh,
          contentDescription = null,
          modifier = Modifier.size(15.dp),
          tint = MaterialTheme.colorScheme.primary,
        )
      }
      Spacer(modifier = Modifier.width(5.dp))
      Text(
        text =
          if (isRefreshing && !progressText.isNullOrBlank()) {
            progressText
          } else {
            stringResource(R.string.details_refresh_button)
          },
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
      )
    }
  }
}
