package com.example.ui.comic

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicChapterProgress
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.DownloadStatus
import com.example.ui.components.DetailsRefreshButton
import com.example.ui.components.EpisodeSortButton
import com.example.ui.components.MehrToastHost
import com.example.ui.components.rememberMehrToastState
import com.example.ui.components.GenreTrigger
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.toPersianDigitsString
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors

/**
 * 1.0.71: classic comic details (Amin's chosen template) — cover,
 * title, statistics, the small «ژانرها» trigger, synopsis, chapter
 * list with read status, and the read/continue button. Chapters
 * are oldest first by default with the sort capsule to reverse,
 * the same rule as anime/hentai/sex-video episode lists.
 */
@Composable
fun ComicDetailsScreen(
  viewModel: ComicDetailsViewModel,
  onBackClick: () -> Unit,
  onOpenReader: (chapterId: String, page: Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  // fix228: ask for the notification permission on the first
  // comic download too (only video downloads asked before, so
  // a comic-first user on Android 13+ got no progress or
  // completed notifications). The download itself is never
  // held hostage to the answer.
  val context = LocalContext.current
  val toastState = rememberMehrToastState()
  // fix232/fix233: manual «آپدیت» result toast, three
  // states — success, no update needed, error.
  LaunchedEffect(Unit) {
    viewModel.refreshResult.collect { result ->
      when {
        // fix252: «آپدیت» from the error page brought the
        // details back — say so, not a chapter count.
        result.recovered ->
          toastState.show(
            context.getString(R.string.details_refresh_recovered)
          )
        result.addedCount > 0 ->
          toastState.show(
            context.getString(
              R.string.details_refresh_chapters_added,
              toPersianNumber(result.addedCount),
            )
          )
        result.failed ->
          toastState.show(
            context.getString(R.string.details_refresh_error),
            isError = true,
          )
        else ->
          toastState.show(
            context.getString(R.string.details_refresh_none)
          )
      }
    }
  }
  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(
      ActivityResultContracts.RequestPermission()
    ) { }
  fun requestNotificationPermissionIfNeeded() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(
          context,
          Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
      if (!granted) {
        notificationPermissionLauncher.launch(
          Manifest.permission.POST_NOTIFICATIONS
        )
      }
    }
  }
  Box(modifier = modifier.fillMaxSize()) {
  Column(
    modifier = Modifier.fillMaxSize().statusBarsPadding(),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBackClick) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.ArrowBack,
          contentDescription = stringResource(R.string.cd_back),
        )
      }
      Text(
        text = stringResource(R.string.comics_title),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.weight(1f),
      )
    }
    when {
      uiState.isLoading && uiState.details == null -> {
        MehrLottieLoadingBadge()
      }
      uiState.details == null -> {
        Column(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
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
              text =
                stringResource(
                  if (uiState.isNotFound) R.string.err_not_found
                  else R.string.adults_vpn_message
                ),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onBackground,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
          }
          // fix252: retry and «آپدیت» both bypass the
          // fallback cache; the update capsule is the same
          // one the chapter header carries, so the error
          // page is no longer a dead end with only retry.
          Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Button(
              onClick = viewModel::retry,
              enabled = !uiState.isRefreshingChapters,
            ) {
              Text(text = stringResource(R.string.action_retry))
            }
            DetailsRefreshButton(
              isRefreshing = uiState.isRefreshingChapters,
              progressText =
                if (uiState.isRefreshingChapters) {
                  stringResource(
                    R.string.details_refresh_checking,
                  )
                } else {
                  null
                },
              onClick = { viewModel.refreshChapters() },
            )
          }
        }
      }
      else -> {
        val details = uiState.details!!
        var newestFirst by remember(details.summary.id) { mutableStateOf(false) }
        val chapters =
          if (newestFirst) details.chapters.reversed() else details.chapters
        // fix230: a continue row whose chapter is not in THIS
        // details list (cross-source substitute details, or a
        // renumbered source) must never open a chapter id the
        // shown list does not contain.
        val continueReading =
          uiState.continueReading?.takeIf { row ->
            details.chapters.any { it.id == row.chapterId }
          }
        // fix220: completed-download delete asks first (files go).
        var pendingDeleteDownload by remember(details.summary.id) {
          mutableStateOf<ComicDownloadItem?>(null)
        }
        val readTargetChapter =
          continueReading?.chapterId
            ?: details.chapters.firstOrNull()?.id
        val readTargetPage = continueReading?.pageIndex ?: 0

        LazyColumn(
          modifier =
            Modifier.fillMaxWidth().widthIn(max = 760.dp)
              .navigationBarsPadding()
              .testTag("comic_details_list"),
          contentPadding = PaddingValues(bottom = 28.dp),
          verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
          item(key = "comic_details_hero") {
            ComicDetailsHero(details = details)
          }
          item(key = "comic_details_read") {
            Button(
              onClick = {
                readTargetChapter?.let { onOpenReader(it, readTargetPage) }
              },
              enabled = readTargetChapter != null,
              shape = RoundedCornerShape(100.dp),
              modifier =
                Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                  .testTag("comic_read_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.AutoStories,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(
                text =
                  stringResource(
                    if (continueReading != null) R.string.comic_continue_reading
                    else R.string.comic_read
                  ),
                style =
                  MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
              )
            }
          }
          // fix220: download every chapter for offline reading.
          // Chapters already downloaded or waiting are skipped by
          // the repository; the button disables when none remain.
          if (details.chapters.size > 1) {
            item(key = "comic_details_download_all") {
              val remaining = details.chapters.count { chapter ->
                val status = uiState.downloadsByChapter[chapter.id]?.status
                status != DownloadStatus.COMPLETED &&
                  status != DownloadStatus.QUEUED &&
                  status != DownloadStatus.DOWNLOADING
              }
              OutlinedButton(
                onClick = {
                  requestNotificationPermissionIfNeeded()
                  viewModel.downloadAllChapters()
                },
                enabled = remaining > 0,
                shape = RoundedCornerShape(100.dp),
                modifier =
                  Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                    .testTag("comic_download_all_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Download,
                  contentDescription = null,
                  modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = stringResource(R.string.comic_download_all_chapters),
                  style =
                    MaterialTheme.typography.labelLarge.copy(
                      fontWeight = FontWeight.Bold
                    ),
                )
              }
            }
          }
          if (details.summary.genres.isNotEmpty()) {
            item(key = "comic_details_genres") {
              GenreTrigger(
                genres = details.summary.genres,
                stateKey = details.summary.id,
              )
            }
          }
          details.synopsis?.takeIf { it.isNotBlank() }?.let { synopsis ->
            item(key = "comic_details_synopsis") {
              Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Text(
                  text = stringResource(R.string.comic_synopsis),
                  style =
                    MaterialTheme.typography.titleMedium.copy(
                      fontWeight = FontWeight.Bold
                    ),
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = synopsis,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
          item(key = "comic_details_chapters_header") {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Box(modifier = Modifier.weight(1f)) {
                HomeSectionHeader(
                  title = stringResource(R.string.comic_chapters),
                  showSeeAll = false,
                )
              }
              // fix232: «آپدیت» capsule, even for a single
              // chapter; the list stays while it runs.
              DetailsRefreshButton(
                // fix254: first-entry load / automatic rescue
                // spins the same capsule — visible healing.
                isRefreshing =
                  uiState.isRefreshingChapters || uiState.isLoading,
                progressText =
                  if (uiState.isRefreshingChapters ||
                    uiState.isLoading
                  ) {
                    stringResource(
                      R.string.details_refresh_checking,
                    )
                  } else {
                    null
                  },
                onClick = { viewModel.refreshChapters() },
                modifier =
                  Modifier.padding(
                    end = if (details.chapters.size > 1) 8.dp else 16.dp,
                  ),
              )
              if (details.chapters.size > 1) {
                EpisodeSortButton(
                  newestFirst = newestFirst,
                  onToggle = { newestFirst = !newestFirst },
                  modifier = Modifier.padding(end = 16.dp),
                )
              }
            }
          }
          if (chapters.isEmpty()) {
            item(key = "comic_chapters_empty") {
              // fix254: seed-only comic page says checking /
              // load failed + retry, never silent emptiness.
              Column(
                modifier =
                  Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                if (uiState.isLoading) {
                  CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp),
                  )
                }
                Text(
                  text =
                    stringResource(
                      if (uiState.isLoading) {
                        R.string.details_refresh_checking
                      } else {
                        R.string.details_load_failed
                      }
                    ),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                if (!uiState.isLoading) {
                  Button(onClick = viewModel::retry) {
                    Text(text = stringResource(R.string.action_retry))
                  }
                }
              }
            }
          }
          items(
            items = chapters,
            key = { chapter -> "comic_chapter_${chapter.id}" },
          ) { chapter ->
            val downloadItem = uiState.downloadsByChapter[chapter.id]
            ComicChapterRow(
              chapter = chapter,
              progress = uiState.progressByChapter[chapter.id],
              isSingleChapter = details.chapters.size == 1,
              downloadItem = downloadItem,
              onDownloadClick = {
                requestNotificationPermissionIfNeeded()
                viewModel.downloadChapter(chapter)
              },
              onPauseDownload = {
                downloadItem?.let(viewModel::pauseChapterDownload)
              },
              onResumeDownload = {
                requestNotificationPermissionIfNeeded()
                downloadItem?.let(viewModel::resumeChapterDownload)
              },
              onDeleteDownloadRequest = {
                pendingDeleteDownload = downloadItem
              },
              onClick = {
                val page =
                  uiState.progressByChapter[chapter.id]?.pageIndex ?: 0
                onOpenReader(chapter.id, page)
              },
            )
          }
        }
        pendingDeleteDownload?.let { item ->
          AlertDialog(
            onDismissRequest = { pendingDeleteDownload = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            title = {
              Text(
                text = stringResource(R.string.comic_download_delete_title),
                style =
                  MaterialTheme.typography.titleMedium.copy(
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
                  pendingDeleteDownload = null
                  viewModel.deleteChapterDownload(item)
                },
                shape = RoundedCornerShape(100.dp),
                modifier = Modifier.testTag("comic_download_delete_confirm"),
              ) {
                Text(text = stringResource(R.string.comic_download_delete))
              }
            },
            dismissButton = {
              TextButton(onClick = { pendingDeleteDownload = null }) {
                Text(text = stringResource(R.string.action_cancel))
              }
            },
          )
        }
      }
    }
  }
  MehrToastHost(
    state = toastState,
    modifier = Modifier.align(Alignment.TopCenter),
  )
  }
}

@Composable
private fun ComicDetailsHero(details: ComicDetails) {
  val summary = details.summary
  Row(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Surface(
      modifier = Modifier.width(132.dp).aspectRatio(2f / 3f),
      shape = RoundedCornerShape(16.dp),
      color = MaterialTheme.colorScheme.surfaceContainerLow,
      border =
        BorderStroke(
          width = 1.dp,
          color = LocalMehrColors.current.glassBorder.copy(alpha = 0.36f),
        ),
    ) {
      ComicCoverImage(
        comic = summary,
        modifier = Modifier.fillMaxSize(),
      )
    }
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = summary.title,
        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
      )
      details.alternateTitle?.let { alternate ->
        Text(
          text = alternate,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
      ComicStatLine(
        label = stringResource(R.string.comic_filter_type),
        value = comicTypeLabel(summary.type),
      )
      ComicStatLine(
        label = stringResource(R.string.adult_search_filter_country),
        value = comicCountryLabel(summary.country),
      )
      ComicStatLine(
        label = stringResource(R.string.comic_filter_status),
        value = comicStatusLabel(summary.status),
      )
      summary.rating?.let { rating ->
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.Star,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
          )
          Text(
            text =
              toPersianDigitsString(
                String.format(java.util.Locale.US, "%.1f", rating)
              ),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
      }
      val countText =
        when {
          details.chapters.size > 1 ->
            stringResource(
              R.string.comic_chapters_count,
              toPersianNumber(details.chapters.size),
            )
          summary.pageCount != null ->
            stringResource(
              R.string.comic_pages_count,
              toPersianNumber(summary.pageCount),
            )
          else -> null
        }
      countText?.let { text ->
        Text(
          text = text,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      val people = (details.authors + details.artists).distinct()
      if (people.isNotEmpty()) {
        Text(
          text = people.joinToString(", "),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun ComicStatLine(label: String, value: String) {
  Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(
      text = "$label:",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = value,
      style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
      color = MaterialTheme.colorScheme.onSurface,
    )
  }
}

@Composable
private fun ComicChapterRow(
  chapter: ComicChapter,
  progress: ComicChapterProgress?,
  isSingleChapter: Boolean,
  onClick: () -> Unit,
  // fix220: chapter download state + actions (details only).
  downloadItem: ComicDownloadItem? = null,
  onDownloadClick: () -> Unit = {},
  onPauseDownload: () -> Unit = {},
  onResumeDownload: () -> Unit = {},
  onDeleteDownloadRequest: () -> Unit = {},
) {
  Surface(
    onClick = onClick,
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border =
      BorderStroke(
        width = 1.dp,
        color = LocalMehrColors.current.glassBorder.copy(alpha = 0.3f),
      ),
    modifier =
      Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        .testTag("comic_chapter_row_${chapter.id}"),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text =
            chapter.title.ifBlank {
              if (isSingleChapter) {
                stringResource(R.string.comic_single_chapter)
              } else {
                stringResource(
                  R.string.comic_chapter_number,
                  toPersianNumber(chapter.number.toInt()),
                )
              }
            },
          style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        when {
          progress?.isFinished == true -> {
            Icon(
              imageVector = Icons.Rounded.CheckCircle,
              contentDescription = stringResource(R.string.comic_chapter_read),
              tint = LocalMehrColors.current.goldAccent,
              modifier = Modifier.size(20.dp),
            )
          }
          progress != null -> {
            Text(
              text =
                stringResource(
                  R.string.comic_chapter_progress_page,
                  toPersianNumber(progress.pageIndex + 1),
                  toPersianNumber(progress.pageCount),
                ),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        // fix220: download / queued / progress / resume / retry /
        // downloaded, one state-driven button per chapter.
        ComicChapterDownloadButton(
          item = downloadItem,
          onDownload = onDownloadClick,
          onPause = onPauseDownload,
          onResume = onResumeDownload,
          onDeleteRequest = onDeleteDownloadRequest,
        )
      }
      if (
        downloadItem != null &&
          downloadItem.status != DownloadStatus.COMPLETED &&
          downloadItem.status != DownloadStatus.QUEUED
      ) {
        Text(
          text = comicDownloadStatusText(downloadItem),
          style = MaterialTheme.typography.labelMedium,
          color =
            if (downloadItem.status == DownloadStatus.FAILED) {
              MaterialTheme.colorScheme.error
            } else {
              MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (downloadItem.totalPages > 0) {
          LinearProgressIndicator(
            progress = { downloadItem.progressPercent / 100f },
            modifier =
              Modifier.fillMaxWidth().height(4.dp)
                .clip(RoundedCornerShape(100.dp)),
          )
        }
      }
      if (progress != null && !progress.isFinished && progress.progressFraction > 0f) {
        LinearProgressIndicator(
          progress = { progress.progressFraction },
          modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(100.dp)),
        )
      }
    }
  }
}
