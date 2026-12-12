package com.example.ui.comic

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.DownloadStatus
import com.example.ui.home.components.toPersianDigitsString
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors
import java.util.Locale

/**
 * fix220: the per-chapter download button shared by comic
 * details and the reader top bar. One button, state-driven:
 * no row = download, QUEUED = waiting (tap pauses it out of the
 * queue), DOWNLOADING = progress ring (tap pauses), PAUSED =
 * resume, FAILED = retry, COMPLETED = downloaded check (tap
 * asks to delete — the caller confirms).
 */
@Composable
fun ComicChapterDownloadButton(
  item: ComicDownloadItem?,
  onDownload: () -> Unit,
  onPause: () -> Unit,
  onResume: () -> Unit,
  onDeleteRequest: () -> Unit,
  modifier: Modifier = Modifier,
) {
  when (item?.status) {
    null -> {
      IconButton(
        onClick = onDownload,
        modifier = modifier.testTag("comic_chapter_download_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Download,
          contentDescription = stringResource(R.string.comic_download_chapter),
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    DownloadStatus.QUEUED -> {
      IconButton(
        onClick = onPause,
        modifier = modifier.testTag("comic_chapter_download_queued"),
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Icon(
            imageVector = Icons.Rounded.DownloadForOffline,
            contentDescription = stringResource(R.string.comic_download_queued),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = stringResource(R.string.comic_download_queued_short),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
    DownloadStatus.DOWNLOADING -> {
      IconButton(
        onClick = onPause,
        modifier = modifier.testTag("comic_chapter_download_pause"),
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          CircularProgressIndicator(
            progress = { item.progressPercent / 100f },
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.5.dp,
          )
          Text(
            text = stringResource(
              R.string.percent_format,
              toPersianNumber(item.progressPercent),
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
    DownloadStatus.PAUSED -> {
      IconButton(
        onClick = onResume,
        modifier = modifier.testTag("comic_chapter_download_resume"),
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = stringResource(R.string.comic_download_resume),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = stringResource(
              R.string.percent_format,
              toPersianNumber(item.progressPercent),
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
    DownloadStatus.FAILED -> {
      IconButton(
        onClick = onResume,
        modifier = modifier.testTag("comic_chapter_download_retry"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Refresh,
          contentDescription = stringResource(R.string.comic_download_retry),
          tint = MaterialTheme.colorScheme.error,
        )
      }
    }
    DownloadStatus.COMPLETED -> {
      IconButton(
        onClick = onDeleteRequest,
        modifier = modifier.testTag("comic_chapter_downloaded"),
      ) {
        Icon(
          imageVector = Icons.Rounded.CheckCircle,
          contentDescription = stringResource(R.string.comic_downloaded),
          tint = LocalMehrColors.current.goldAccent,
        )
      }
    }
  }
}

/** fix220: one-line status of a comic download row, for cards. */
@Composable
fun comicDownloadStatusText(item: ComicDownloadItem): String {
  val pages = if (item.totalPages > 0) {
    stringResource(
      R.string.comic_download_pages_of,
      toPersianNumber(item.downloadedPages),
      toPersianNumber(item.totalPages),
    )
  } else {
    ""
  }
  val percent = stringResource(
    R.string.percent_format,
    toPersianNumber(item.progressPercent),
  )
  return when (item.status) {
    DownloadStatus.DOWNLOADING ->
      listOf(stringResource(R.string.downloads_section_active), pages, percent)
        .filter { it.isNotBlank() }.joinToString(" • ")
    DownloadStatus.QUEUED -> stringResource(R.string.comic_download_queued)
    DownloadStatus.PAUSED ->
      listOf(stringResource(R.string.downloads_section_paused), pages, percent)
        .filter { it.isNotBlank() }.joinToString(" • ")
    DownloadStatus.FAILED -> stringResource(R.string.downloads_status_failed)
    DownloadStatus.COMPLETED ->
      listOf(stringResource(R.string.comic_downloaded), pages)
        .filter { it.isNotBlank() }.joinToString(" • ")
  }
}

/** fix220: stored size of a comic download, Persian digits. */
@Composable
fun comicDownloadSizeText(bytes: Long): String {
  if (bytes <= 0L) return ""
  val unitMb = stringResource(R.string.unit_mb)
  val unitKb = stringResource(R.string.unit_kb)
  return if (bytes >= 1024L * 1024L) {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    toPersianDigitsString(String.format(Locale.US, "%.1f", mb)) + " " + unitMb
  } else {
    toPersianNumber((bytes / 1024L).toInt().coerceAtLeast(1)) + " " + unitKb
  }
}
