package com.example.ui.downloads

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.DownloadStatus
import com.example.ui.comic.comicDownloadSizeText
import com.example.ui.comic.comicDownloadStatusText
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors

/**
 * fix220: the comic half of the Downloads tab — its own section
 * under the video downloads, with the same management the video
 * queue has: pause / resume / retry / delete per chapter,
 * up/down reorder inside the queue and the paused list, queue
 * position, page progress, and comic-only bulk actions
 * (pause all / resume all / delete completed) that never touch
 * video rows. Tapping a completed chapter opens the reader
 * offline at its saved page.
 */
fun LazyListScope.comicDownloadItems(
  items: List<ComicDownloadItem>,
  onOpenReader: (item: ComicDownloadItem) -> Unit,
  onPause: (String) -> Unit,
  onResume: (String) -> Unit,
  onDelete: (String) -> Unit,
  onMove: (String, Boolean) -> Unit,
  onPauseAll: () -> Unit,
  onResumeAll: () -> Unit,
  onDeleteCompleted: () -> Unit,
) {
  if (items.isEmpty()) return
  val downloading = items.filter { it.status == DownloadStatus.DOWNLOADING }
  val queued = items
    .filter { it.status == DownloadStatus.QUEUED }
    .sortedBy { it.createdAtEpochMs }
  val paused = items
    .filter { it.status == DownloadStatus.PAUSED }
    .sortedBy { it.createdAtEpochMs }
  val failed = items.filter { it.status == DownloadStatus.FAILED }
  val completed = items.filter { it.status == DownloadStatus.COMPLETED }

  item(key = "header_comic_downloads") {
    HomeSectionHeader(
      title = stringResource(R.string.comic_downloads_section),
      showSeeAll = false,
    )
  }
  item(key = "comic_downloads_bulk_actions") {
    var showDeleteCompleted by remember { mutableStateOf(false) }
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      ComicBulkAction(
        icon = Icons.Rounded.Pause,
        label = stringResource(R.string.downloads_pause_all),
        enabled = downloading.isNotEmpty() || queued.isNotEmpty(),
        onClick = onPauseAll,
        testTag = "comic_downloads_pause_all_button",
      )
      ComicBulkAction(
        icon = Icons.Rounded.PlayArrow,
        label = stringResource(R.string.downloads_resume_all),
        enabled = paused.isNotEmpty(),
        onClick = onResumeAll,
        testTag = "comic_downloads_resume_all_button",
      )
      ComicBulkAction(
        icon = Icons.Outlined.Delete,
        label = stringResource(R.string.downloads_delete_completed),
        enabled = completed.isNotEmpty(),
        onClick = { showDeleteCompleted = true },
        testTag = "comic_downloads_delete_completed_button",
      )
    }
    if (showDeleteCompleted) {
      AlertDialog(
        onDismissRequest = { showDeleteCompleted = false },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = {
          Text(
            text = stringResource(
              R.string.comic_downloads_delete_completed_title
            ),
            style = MaterialTheme.typography.titleMedium.copy(
              fontWeight = FontWeight.Bold
            ),
          )
        },
        text = {
          Text(
            text = stringResource(
              R.string.comic_downloads_delete_completed_msg,
              toPersianNumber(completed.size),
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        confirmButton = {
          Button(
            onClick = {
              showDeleteCompleted = false
              onDeleteCompleted()
            },
            shape = RoundedCornerShape(100.dp),
            modifier = Modifier.testTag(
              "comic_downloads_delete_completed_confirm"
            ),
          ) {
            Text(text = stringResource(R.string.downloads_delete_completed))
          }
        },
        dismissButton = {
          TextButton(onClick = { showDeleteCompleted = false }) {
            Text(text = stringResource(R.string.action_cancel))
          }
        },
      )
    }
  }

  items(
    items = downloading + queued,
    key = { "comic_dl_" + it.id },
  ) { item ->
    val queuePosition =
      if (item.status == DownloadStatus.QUEUED) {
        downloading.size + queued.indexOf(item) + 1
      } else {
        null
      }
    ComicDownloadCard(
      item = item,
      queuePosition = queuePosition,
      canMove = item.status == DownloadStatus.QUEUED,
      onOpenReader = { onOpenReader(item) },
      onPause = { onPause(item.id) },
      onResume = { onResume(item.id) },
      onDelete = { onDelete(item.id) },
      onMoveUp = { onMove(item.id, true) },
      onMoveDown = { onMove(item.id, false) },
    )
  }
  items(items = paused, key = { "comic_dl_" + it.id }) { item ->
    ComicDownloadCard(
      item = item,
      queuePosition = null,
      canMove = true,
      onOpenReader = { onOpenReader(item) },
      onPause = { onPause(item.id) },
      onResume = { onResume(item.id) },
      onDelete = { onDelete(item.id) },
      onMoveUp = { onMove(item.id, true) },
      onMoveDown = { onMove(item.id, false) },
    )
  }
  items(items = failed, key = { "comic_dl_" + it.id }) { item ->
    ComicDownloadCard(
      item = item,
      queuePosition = null,
      canMove = false,
      onOpenReader = { onOpenReader(item) },
      onPause = { onPause(item.id) },
      onResume = { onResume(item.id) },
      onDelete = { onDelete(item.id) },
      onMoveUp = {},
      onMoveDown = {},
    )
  }
  items(items = completed, key = { "comic_dl_" + it.id }) { item ->
    ComicDownloadCard(
      item = item,
      queuePosition = null,
      canMove = false,
      onOpenReader = { onOpenReader(item) },
      onPause = { onPause(item.id) },
      onResume = { onResume(item.id) },
      onDelete = { onDelete(item.id) },
      onMoveUp = {},
      onMoveDown = {},
    )
  }
}

@Composable
private fun ComicBulkAction(
  icon: ImageVector,
  label: String,
  enabled: Boolean,
  onClick: () -> Unit,
  testTag: String,
) {
  OutlinedButton(
    onClick = onClick,
    enabled = enabled,
    shape = RoundedCornerShape(100.dp),
    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    modifier = Modifier.testTag(testTag),
  ) {
    Icon(
      imageVector = icon,
      contentDescription = null,
      modifier = Modifier.size(16.dp),
    )
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium.copy(
        fontWeight = FontWeight.Bold
      ),
      modifier = Modifier.padding(start = 4.dp),
    )
  }
}

@Composable
private fun ComicDownloadCard(
  item: ComicDownloadItem,
  queuePosition: Int?,
  canMove: Boolean,
  onOpenReader: () -> Unit,
  onPause: () -> Unit,
  onResume: () -> Unit,
  onDelete: () -> Unit,
  onMoveUp: () -> Unit,
  onMoveDown: () -> Unit,
) {
  var showDeleteConfirm by remember(item.id) { mutableStateOf(false) }
  val isCompleted = item.status == DownloadStatus.COMPLETED
  Surface(
    onClick = { if (isCompleted) onOpenReader() },
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(
      width = 1.dp,
      color = LocalMehrColors.current.glassBorder.copy(alpha = 0.3f),
    ),
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
      .testTag("comic_download_card_" + item.id),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Surface(
        modifier = Modifier.width(54.dp).aspectRatio(2f / 3f),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
      ) {
        val placeholder = rememberPosterPlaceholderPainter()
        AsyncImage(
          model = item.coverUrl,
          contentDescription = item.comicTitle,
          contentScale = ContentScale.Crop,
          placeholder = placeholder,
          error = placeholder,
          fallback = placeholder,
          modifier = Modifier.fillMaxSize(),
        )
      }
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = item.comicTitle,
          style = MaterialTheme.typography.bodyLarge.copy(
            fontWeight = FontWeight.Bold
          ),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        if (item.chapterTitle.isNotBlank()) {
          Text(
            text = item.chapterTitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        val statusLine = listOf(
          if (queuePosition != null) {
            stringResource(
              R.string.downloads_queued_position,
              toPersianNumber(queuePosition),
            )
          } else {
            comicDownloadStatusText(item)
          },
          comicDownloadSizeText(item.downloadedBytes),
        ).filter { it.isNotBlank() }.joinToString(" • ")
        Text(
          text = statusLine,
          style = MaterialTheme.typography.labelMedium,
          color = if (item.status == DownloadStatus.FAILED) {
            MaterialTheme.colorScheme.error
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (
          item.totalPages > 0 &&
          item.status != DownloadStatus.COMPLETED
        ) {
          LinearProgressIndicator(
            progress = { item.progressPercent / 100f },
            modifier = Modifier.fillMaxWidth().height(4.dp)
              .clip(RoundedCornerShape(100.dp)),
          )
        }
        Row(
          horizontalArrangement = Arrangement.spacedBy(2.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          when (item.status) {
            DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
              IconButton(
                onClick = onPause,
                modifier = Modifier.size(36.dp)
                  .testTag("comic_download_pause_" + item.id),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Pause,
                  contentDescription = stringResource(
                    R.string.comic_download_pause
                  ),
                  modifier = Modifier.size(20.dp),
                )
              }
            }
            DownloadStatus.PAUSED -> {
              IconButton(
                onClick = onResume,
                modifier = Modifier.size(36.dp)
                  .testTag("comic_download_resume_" + item.id),
              ) {
                Icon(
                  imageVector = Icons.Rounded.PlayArrow,
                  contentDescription = stringResource(
                    R.string.comic_download_resume
                  ),
                  modifier = Modifier.size(20.dp),
                )
              }
            }
            DownloadStatus.FAILED -> {
              IconButton(
                onClick = onResume,
                modifier = Modifier.size(36.dp)
                  .testTag("comic_download_retry_" + item.id),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Refresh,
                  contentDescription = stringResource(
                    R.string.comic_download_retry
                  ),
                  tint = MaterialTheme.colorScheme.error,
                  modifier = Modifier.size(20.dp),
                )
              }
            }
            DownloadStatus.COMPLETED -> {
              TextButton(
                onClick = onOpenReader,
                modifier = Modifier.testTag(
                  "comic_download_read_" + item.id
                ),
              ) {
                Text(text = stringResource(R.string.comic_read))
              }
            }
          }
          if (canMove) {
            IconButton(
              onClick = onMoveUp,
              modifier = Modifier.size(36.dp)
                .testTag("comic_download_move_up_" + item.id),
            ) {
              Icon(
                imageVector = Icons.Rounded.KeyboardArrowUp,
                contentDescription = stringResource(R.string.downloads_move_up),
                modifier = Modifier.size(20.dp),
              )
            }
            IconButton(
              onClick = onMoveDown,
              modifier = Modifier.size(36.dp)
                .testTag("comic_download_move_down_" + item.id),
            ) {
              Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = stringResource(
                  R.string.downloads_move_down
                ),
                modifier = Modifier.size(20.dp),
              )
            }
          }
          IconButton(
            onClick = { showDeleteConfirm = true },
            modifier = Modifier.size(36.dp)
              .testTag("comic_download_delete_" + item.id),
          ) {
            Icon(
              imageVector = Icons.Outlined.Delete,
              contentDescription = stringResource(
                R.string.comic_download_delete
              ),
              tint = MaterialTheme.colorScheme.error,
              modifier = Modifier.size(20.dp),
            )
          }
        }
      }
    }
  }
  if (showDeleteConfirm) {
    AlertDialog(
      onDismissRequest = { showDeleteConfirm = false },
      containerColor = MaterialTheme.colorScheme.surfaceContainer,
      title = {
        Text(
          text = stringResource(R.string.comic_download_delete_title),
          style = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.Bold
          ),
        )
      },
      text = {
        Text(
          text = stringResource(R.string.comic_download_delete_msg),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      },
      confirmButton = {
        Button(
          onClick = {
            showDeleteConfirm = false
            onDelete()
          },
          shape = RoundedCornerShape(100.dp),
          modifier = Modifier.testTag(
            "comic_download_delete_confirm_" + item.id
          ),
        ) {
          Text(text = stringResource(R.string.comic_download_delete))
        }
      },
      dismissButton = {
        TextButton(onClick = { showDeleteConfirm = false }) {
          Text(text = stringResource(R.string.action_cancel))
        }
      },
    )
  }
}
