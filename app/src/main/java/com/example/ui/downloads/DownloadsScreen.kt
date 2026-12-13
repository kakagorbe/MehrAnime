package com.example.ui.downloads

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.download.detectContainerOf
import com.example.data.download.extractPersianSidecar
import com.example.data.download.findSubtitleSidecar
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamingSource
import com.example.domain.model.DownloadExportFailure
import com.example.domain.model.DownloadExportResult
import com.example.domain.model.DownloadItem
import com.example.domain.model.DownloadStatus
import com.example.ui.components.MehrLottieEmptyState
import com.example.ui.components.MehrToastHost
import com.example.ui.components.localizeQualityLabel
import com.example.ui.components.rememberMehrToastState
import com.example.ui.components.rememberStableLazyListState
import com.example.ui.home.components.HomeSectionHeader
import com.example.ui.home.components.toPersianDigitsString
import com.example.ui.home.components.toPersianNumber
import com.example.ui.player.PlayerActivity
import com.example.ui.player.PlayerQualityOption
import com.example.ui.theme.GlassBackground
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.ui.components.PosterImage

@Composable
fun DownloadsScreen(
  viewModel: DownloadsViewModel,
  onDiscoverAnimeClick: () -> Unit = {},
  // fix220: open a downloaded comic chapter in the reader
  // (offline, at its saved page).
  onOpenComicReader: (comicId: String, chapterId: String, page: Int) -> Unit =
    { _, _, _ -> },
  // fix227 + fix228: live adults-gate check. Comic downloads
  // AND adult video downloads are adult content: while the
  // gate is locked their titles/covers never render here and
  // nothing adult plays, shares or exports from this tab.
  // Default locked (safe).
  isAdultUnlocked: () -> Boolean = { false },
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  // 1.0.70: lazy sidecar backfill for files downloaded before 1.0.70
  // runs in this scope (extraction is IO work, never on the main
  // thread); the share / external-play intent fires when it finishes.
  val externalScope = rememberCoroutineScope()
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val exportingIds by viewModel.exportingIds.collectAsStateWithLifecycle()
  val selectMode by viewModel.selectMode.collectAsStateWithLifecycle()
  val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
  val toastState = rememberMehrToastState()
  val missingFileMsg = stringResource(R.string.downloads_file_missing_msg)
  val clearedMsg = stringResource(R.string.settings_msg_downloads_cleared)
  val unitMb = stringResource(R.string.unit_mb)
  val unitKb = stringResource(R.string.unit_kb)
  var showClearAllDialog by remember { mutableStateOf(false) }
  var showDeleteCompletedDialog by remember { mutableStateOf(false) }
  var pendingDeleteItem by remember { mutableStateOf<DownloadItem?>(null) }
  var missingFileItem by remember { mutableStateOf<DownloadItem?>(null) }
  // fix227: gate state refreshed on return (ON_RESUME) and while
  // the tab stays open (subscription expiry mid-page re-locks the
  // comic section without leaving the tab).
  var adultGateOpen by remember { mutableStateOf(isAdultUnlocked()) }
  val downloadsLifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(downloadsLifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        adultGateOpen = isAdultUnlocked()
      }
    }
    downloadsLifecycleOwner.lifecycle.addObserver(observer)
    onDispose { downloadsLifecycleOwner.lifecycle.removeObserver(observer) }
  }
  LaunchedEffect(Unit) {
    while (true) {
      delay(15_000L)
      adultGateOpen = isAdultUnlocked()
    }
  }

  // 1.0.18: "Save to phone" outcomes arrive here as one-shot events and
  // show as toasts — saved (with the file name) or a short reason.
  LaunchedEffect(Unit) {
    viewModel.exportEvents.collect { event ->
      val message =
        when (val result = event.result) {
          is DownloadExportResult.Saved ->
            context.getString(R.string.downloads_export_saved, result.fileName)
          is DownloadExportResult.Failed ->
            context.getString(
              when (result.reason) {
                DownloadExportFailure.SOURCE_MISSING ->
                  R.string.downloads_export_failed_source
                DownloadExportFailure.DESTINATION_UNAVAILABLE ->
                  R.string.downloads_export_failed_destination
                DownloadExportFailure.COPY_FAILED ->
                  R.string.downloads_export_failed_generic
              }
            )
        }
      toastState.show(message)
    }
  }

  // fix228: an adult video download (hentai / film 18+ /
  // animation id ranges). Locked gate = generic locked row
  // only, and every play/share/export tap re-checks live.
  fun isAdultDownload(item: DownloadItem): Boolean {
    val kind = SourceIds.kindOf(item.animeId)
    return kind == SourceIds.SourceKind.HANIME ||
      kind == SourceIds.SourceKind.HENTAI_FALLBACK ||
      kind == SourceIds.SourceKind.ANIMATION ||
      kind == SourceIds.SourceKind.SEXVIDEO
  }

  fun adultGateBlocks(item: DownloadItem): Boolean {
    if (isAdultDownload(item) && !isAdultUnlocked()) {
      adultGateOpen = false
      return true
    }
    return false
  }

  fun playDownloadedItem(item: DownloadItem) {
    if (adultGateBlocks(item)) return
    val file = item.localFilePath?.let(::File)?.takeIf { it.exists() }
    if (file == null) {
      // Missing file: do not just toast and leave a stale COMPLETED row —
      // offer to re-download it or delete the entry.
      missingFileItem = item
      return
    }
    // FileProvider content:// URI, not Uri.fromFile(): file:// URIs must not
    // be handed to another component, and the player reads content URIs
    // through its ExoPlayer data source. The grant flag is set even though
    // the player runs in-process, so the URI stays valid if playback ever
    // moves out of process.
    val localUri =
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        .toString()
    context.startActivity(
      PlayerActivity.createIntent(
        context = context,
        animeId = item.animeId,
        animeTitle = item.animeTitle,
        coverImageUrl = item.coverImageUrl,
        episodeNumber = item.episodeNumber,
        episodeTitle = item.episodeTitle,
        audioType = item.audioType,
        sourceName = item.sourceName,
        initialPositionMs = 0L,
        qualityOptions =
          listOf(
            PlayerQualityOption(
              url = localUri,
              qualityLabel = item.qualityLabel,
              referer = "",
              userAgent = item.userAgent,
            )
          ),
      ).apply { addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    )
  }

  // 1.0.70: the external-player intent for a finished download — video
  // alone, or video + Persian sidecar as "subs" extras.
  fun playExternally(item: DownloadItem, sidecar: File?) {
    val video = item.localFilePath?.let(::File)?.takeIf { it.exists() } ?: return
    val uri =
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", video)
    val intent =
      Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, detectContainerOf(video)?.mimeType ?: "video/*")
        putExtra("title", "${item.animeTitle} - ${item.episodeTitle}")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        sidecar?.let {
          val sidecarUri =
            FileProvider.getUriForFile(
              context,
              "${context.packageName}.fileprovider",
              it,
            )
          putExtra("subs", arrayOf(sidecarUri))
          putExtra("subs.enable", arrayOf(sidecarUri))
          // The sidecar is Persian, except AniVault's separate English
          // subtitle (its persianName says so).
          val subtitleNameRes =
            if (item.sourceName == StreamingSource.ANIVAULT.persianName) {
              R.string.badge_english_sub
            } else {
              R.string.badge_persian_sub
            }
          putExtra("subs.name", arrayOf(context.getString(subtitleNameRes)))
          putExtra("subs.filename", arrayOf(it.name))
        }
      }
    try {
      context.startActivity(
        Intent.createChooser(intent, context.getString(R.string.player_external_player))
      )
    } catch (e: ActivityNotFoundException) {
      toastState.show(context.getString(R.string.player_external_player_not_found))
    }
  }

  // 1.0.32: play a finished download in an external player (MX Player
  // / VLC / mpv-android, via the system chooser) — same intent pattern
  // as PlayerActivity.openWithExternalPlayer for a local file: the
  // container is sniffed from the file's own bytes, not its name. The
  // private file is the source, so this works no matter where the
  // export copy lives (public Downloads or the custom folder).
  // 1.0.70: a Persian sidecar next to the video goes along as "subs"
  // extras, so MX Player shows it by name instead of the dozens of
  // embedded "Animex" tracks. A file downloaded before 1.0.70 gets
  // its sidecar lazily here (on Dispatchers.IO); a failure plays the
  // video alone, like before.
  fun playWithExternalPlayer(item: DownloadItem) {
    if (adultGateBlocks(item)) return
    val file = item.localFilePath?.let(::File)?.takeIf { it.exists() }
    if (file == null) {
      missingFileItem = item
      return
    }
    val existing = findSubtitleSidecar(file)
    if (existing != null) {
      playExternally(item, existing)
      return
    }
    externalScope.launch {
      val sidecar =
        runCatching { withContext(Dispatchers.IO) { extractPersianSidecar(file) } }
          .getOrNull()
      playExternally(item, sidecar)
    }
  }

  // 1.0.70: the actual share intent — one file, or video + sidecar.
  fun shareFiles(video: File, sidecar: File?) {
    val videoUri =
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", video)
    if (sidecar == null) {
      val intent =
        Intent(Intent.ACTION_SEND).apply {
          type = detectContainerOf(video)?.mimeType ?: "video/*"
          putExtra(Intent.EXTRA_STREAM, videoUri)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
      context.startActivity(
        Intent.createChooser(intent, context.getString(R.string.downloads_share_file))
      )
      return
    }
    val sidecarUri =
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", sidecar)
    val intent =
      Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "*/*"
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(videoUri, sidecarUri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    context.startActivity(
      Intent.createChooser(intent, context.getString(R.string.downloads_share_file))
    )
  }

  // 1.0.32: share a finished download (video file) with any app — same
  // private file as the external player, so the custom-folder choice
  // does not matter here either.
  // 1.0.70: when a subtitle sidecar sits next to the video, BOTH files
  // go out with ACTION_SEND_MULTIPLE so the subtitle travels with the
  // episode. A file downloaded before 1.0.70 gets its sidecar lazily
  // here (on Dispatchers.IO); a failure shares the video alone, like
  // before. A sidecar that already exists shares at once, with no wait.
  fun shareDownloadedFile(item: DownloadItem) {
    if (adultGateBlocks(item)) return
    val file = item.localFilePath?.let(::File)?.takeIf { it.exists() }
    if (file == null) {
      missingFileItem = item
      return
    }
    val existing = findSubtitleSidecar(file)
    if (existing != null) {
      shareFiles(file, existing)
      return
    }
    externalScope.launch {
      val sidecar =
        runCatching { withContext(Dispatchers.IO) { extractPersianSidecar(file) } }
          .getOrNull()
      shareFiles(file, sidecar)
    }
  }

  // 1.0.20 (Glass): live blurred poster behind downloads — first
  // downloaded cover (completed first, then downloading / paused /
  // failed); null (plain Glass colour) while loading or empty.
  // fix228: the blurred background poster follows the gate too
  // — no adult cover behind the tab while locked.
  val posterCandidates =
    uiState.completed + uiState.downloading + uiState.queued +
      uiState.paused + uiState.failed
  val downloadsPosterUrl =
    posterCandidates
      .firstOrNull { adultGateOpen || !isAdultDownload(it) }
      ?.coverImageUrl
  val downloadsListState = rememberStableLazyListState("downloads_scroll")
  GlassBackground(
    posterUrl = downloadsPosterUrl,
    modifier = modifier,
  ) {
  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    if (uiState.isLoading) {
      Column(
        modifier = Modifier.align(Alignment.Center),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        CircularProgressIndicator()
        Text(
          text = stringResource(R.string.loading_lottie_label),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    } else if (uiState.isEmpty) {
      MehrLottieEmptyState(
        title = stringResource(R.string.downloads_empty_title),
        subtitle = stringResource(R.string.empty_state_discover_message),
        ctaLabel = stringResource(R.string.empty_state_discover_cta),
        onCtaClick = onDiscoverAnimeClick,
        modifier =
          Modifier.fillMaxWidth()
            .widthIn(max = 520.dp)
            .align(Alignment.Center)
            .testTag("downloads_empty_state"),
      )
    } else {
      LazyColumn(
        state = downloadsListState,
        modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("downloads_list"),
        contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        item(key = "downloads_page_title") {
          Text(
            text = stringResource(R.string.downloads_title),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.ExtraBold),
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
          )
        }

        item(key = "downloads_storage_summary") {
          val mehrColors = LocalMehrColors.current
          val formattedStorage = formatStoragePersian(uiState.totalStorageBytes, unitMb, unitKb)
          Surface(
            modifier =
              Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp)
                // 1.0.20 (Glass): real 10dp backdrop blur. No-op in other themes.
                .glassBackdropBlur(shape = RoundedCornerShape(18.dp)),
            shape = RoundedCornerShape(18.dp),
            color = mehrColors.glassSurface,
            border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.42f)),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = stringResource(R.string.downloads_storage_summary, formattedStorage),
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              OutlinedButton(
                onClick = { showClearAllDialog = true },
                shape = RoundedCornerShape(100.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier =
                  Modifier.minimumInteractiveComponentSize()
                    .testTag("downloads_clear_all_button"),
              ) {
                Icon(
                  imageVector = Icons.Outlined.DeleteForever,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.error,
                  modifier = Modifier.size(16.dp),
                )
                Text(
                  text = stringResource(R.string.downloads_clear_all),
                  style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                  color = MaterialTheme.colorScheme.error,
                  modifier = Modifier.padding(start = 4.dp),
                )
              }
            }
          }
        }

        // 1.0.69 (sample 2): bulk queue actions — pause all / resume all /
        // delete completed + select (sample 3). Pause-all / resume-all are
        // layered icons with no text on the button (Amin's pick);
        // delete-completed and select stay labeled chips — the sample's
        // bare trash icon was misread as the storage bar.
        item(key = "downloads_bulk_actions") {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            // 1.0.69 (Amin's pick): layered icon, no text on the button —
            // the pause symbol drawn three times, offset so the stack
            // reads as "for all".
            LayeredAllButton(
              paused = true,
              contentDescription = stringResource(R.string.downloads_pause_all),
              enabled = uiState.downloading.isNotEmpty() || uiState.queued.isNotEmpty(),
              onClick = { viewModel.pauseAllDownloads() },
              testTag = "downloads_pause_all_button",
            )
            LayeredAllButton(
              paused = false,
              contentDescription = stringResource(R.string.downloads_resume_all),
              enabled = uiState.paused.isNotEmpty(),
              onClick = { viewModel.resumeAllDownloads() },
              testTag = "downloads_resume_all_button",
            )
            DownloadsBulkAction(
              icon = Icons.Outlined.Delete,
              label = stringResource(R.string.downloads_delete_completed),
              enabled = uiState.completed.isNotEmpty(),
              onClick = { showDeleteCompletedDialog = true },
              testTag = "downloads_delete_completed_button",
              tint = MaterialTheme.colorScheme.error,
            )
            // 1.0.69 (sample 3): enter selection mode. Enabled while a
            // queue or paused rows exist — or while already in selection
            // mode, so the user can always tap it again to leave (the
            // popup hides when both lists empty, so this chip is the way
            // out). 1.0.69d: paused rows are selectable too — Amin
            // reported the chip was dead when everything was paused.
            DownloadsBulkAction(
              icon = Icons.Rounded.Check,
              label = stringResource(R.string.downloads_select),
              enabled = selectMode || uiState.queued.isNotEmpty() || uiState.paused.isNotEmpty(),
              onClick = { viewModel.toggleSelectMode() },
              testTag = "downloads_select_button",
            )
          }
        }

        if (uiState.downloading.isNotEmpty() || uiState.queued.isNotEmpty()) {
          item(key = "header_downloading") {
            HomeSectionHeader(
              title = stringResource(R.string.downloads_section_active),
              showSeeAll = false,
            )
          }
          items(items = uiState.downloading, key = { it.id }) { item ->
            if (isAdultDownload(item) && !adultGateOpen) {
              LockedAdultDownloadRow()
            } else {
            DownloadItemCard(
              item = item,
              onPause = { viewModel.pauseDownload(item.id) },
              onResume = { viewModel.resumeDownload(item.id) },
              onDelete = { pendingDeleteItem = item },
              onPlayCompleted = { playDownloadedItem(item) },
              onPlayExternal = { playWithExternalPlayer(item) },
              onShareFile = { shareDownloadedFile(item) },
              onExport = {
                if (!adultGateBlocks(item)) {
                  viewModel.exportDownload(item.id)
                }
              },
              isExporting = item.id in exportingIds,
            )
            }
          }
        }

        // 1.0.68: waiting rows, in queue order, right under the active
        // download — each shows its place in line (the active download
        // counts as 1, so the first waiter is 2).
        if (uiState.queued.isNotEmpty()) {
          itemsIndexed(items = uiState.queued, key = { _, item -> item.id }) { index, item ->
            if (isAdultDownload(item) && !adultGateOpen) {
              LockedAdultDownloadRow()
            } else {
            DownloadItemCard(
              item = item,
              // 1.0.68: place in line = active downloads + position
              // among the waiters (1-based).
              queuePosition = uiState.downloading.size + index + 1,
              // 1.0.69 (sample 3): selection mode — only waiting and
              // paused rows get a checkbox; the head never does.
              selectMode = selectMode,
              isSelected = item.id in selectedIds,
              onToggleSelection = { viewModel.toggleSelection(item.id) },
              onPause = { viewModel.pauseDownload(item.id) },
              onResume = { viewModel.resumeDownload(item.id) },
              onDelete = { pendingDeleteItem = item },
              onPlayCompleted = { playDownloadedItem(item) },
              onPlayExternal = { playWithExternalPlayer(item) },
              onShareFile = { shareDownloadedFile(item) },
              onExport = {
                if (!adultGateBlocks(item)) {
                  viewModel.exportDownload(item.id)
                }
              },
              isExporting = item.id in exportingIds,
            )
            }
          }
        }

        if (uiState.paused.isNotEmpty()) {
          item(key = "header_paused") {
            HomeSectionHeader(
              title = stringResource(R.string.downloads_section_paused),
              showSeeAll = false,
            )
          }
          items(items = uiState.paused, key = { it.id }) { item ->
            if (isAdultDownload(item) && !adultGateOpen) {
              LockedAdultDownloadRow()
            } else {
            DownloadItemCard(
              item = item,
              // 1.0.69d: paused rows are selectable and movable too
              // (same as waiting rows); the head never is.
              selectMode = selectMode,
              isSelected = item.id in selectedIds,
              onToggleSelection = { viewModel.toggleSelection(item.id) },
              onPause = { viewModel.pauseDownload(item.id) },
              onResume = { viewModel.resumeDownload(item.id) },
              onDelete = { pendingDeleteItem = item },
              onPlayCompleted = { playDownloadedItem(item) },
              onPlayExternal = { playWithExternalPlayer(item) },
              onShareFile = { shareDownloadedFile(item) },
              onExport = {
                if (!adultGateBlocks(item)) {
                  viewModel.exportDownload(item.id)
                }
              },
              isExporting = item.id in exportingIds,
            )
            }
          }
        }

        if (uiState.failed.isNotEmpty()) {
          item(key = "header_failed") {
            HomeSectionHeader(
              title = stringResource(R.string.downloads_section_failed),
              showSeeAll = false,
            )
          }
          items(items = uiState.failed, key = { it.id }) { item ->
            if (isAdultDownload(item) && !adultGateOpen) {
              LockedAdultDownloadRow()
            } else {
            DownloadItemCard(
              item = item,
              onPause = { viewModel.pauseDownload(item.id) },
              onResume = { viewModel.resumeDownload(item.id) },
              onDelete = { pendingDeleteItem = item },
              onPlayCompleted = { playDownloadedItem(item) },
              onPlayExternal = { playWithExternalPlayer(item) },
              onShareFile = { shareDownloadedFile(item) },
              onExport = {
                if (!adultGateBlocks(item)) {
                  viewModel.exportDownload(item.id)
                }
              },
              isExporting = item.id in exportingIds,
            )
            }
          }
        }

        if (uiState.completed.isNotEmpty()) {
          item(key = "header_completed") {
            HomeSectionHeader(
              title = stringResource(R.string.downloads_section_completed),
              showSeeAll = false,
            )
          }
          items(items = uiState.completed, key = { it.id }) { item ->
            if (isAdultDownload(item) && !adultGateOpen) {
              LockedAdultDownloadRow()
            } else {
            DownloadItemCard(
              item = item,
              onPause = { viewModel.pauseDownload(item.id) },
              onResume = { viewModel.resumeDownload(item.id) },
              onDelete = { pendingDeleteItem = item },
              onPlayCompleted = { playDownloadedItem(item) },
              onPlayExternal = { playWithExternalPlayer(item) },
              onShareFile = { shareDownloadedFile(item) },
              onExport = {
                if (!adultGateBlocks(item)) {
                  viewModel.exportDownload(item.id)
                }
              },
              isExporting = item.id in exportingIds,
            )
            }
          }
        }

        // fix220: comic chapter downloads — own section, own
        // queue and bulk actions, under the video downloads.
        // fix227: adult content — locked gate shows only a generic
        // locked row (no title, no cover, no actions); opening the
        // reader re-checks the gate live at tap time.
        if (uiState.comicDownloads.isNotEmpty() && !adultGateOpen) {
          item(key = "comic_downloads_locked") {
            Surface(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
              shape = RoundedCornerShape(18.dp),
              color = MaterialTheme.colorScheme.surfaceContainer,
              border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
              ),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.Lock,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = stringResource(R.string.adults_locked_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  Text(
                    text = stringResource(R.string.adults_locked_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }
          }
        } else if (adultGateOpen) {
        comicDownloadItems(
          items = uiState.comicDownloads,
          onOpenReader = { item ->
            if (isAdultUnlocked()) {
              viewModel.openComicDownload(item, onOpenComicReader)
            } else {
              adultGateOpen = false
            }
          },
          onPause = viewModel::pauseComicDownload,
          onResume = viewModel::resumeComicDownload,
          onDelete = viewModel::deleteComicDownload,
          onMove = viewModel::moveComicDownload,
          onPauseAll = viewModel::pauseAllComicDownloads,
          onResumeAll = viewModel::resumeAllComicDownloads,
          onDeleteCompleted = viewModel::deleteCompletedComicDownloads,
        )
        }
      }
    }

    // 1.0.69 (sample 3): the floating reorder popup — only in selection
    // mode, only while there is something to reorder (a queue or paused
    // rows). A small centered pill, only as wide as its content (never
    // full-width), floating above the list at the top of the screen.
    // 1.0.69d: the arrows are live when the selection can move in
    // EITHER list — a mixed selection moves in each list on its own.
    if (selectMode && (uiState.queued.isNotEmpty() || uiState.paused.isNotEmpty())) {
      val selectedReorderableIds =
        selectedIds.intersect(
          (uiState.queued + uiState.paused).map { it.id }.toSet()
        )
      SelectReorderPopup(
        selectedCount = selectedReorderableIds.size,
        canMoveUp =
          canMoveSelected(uiState.queued, selectedReorderableIds, moveUp = true) ||
            canMoveSelected(uiState.paused, selectedReorderableIds, moveUp = true),
        canMoveDown =
          canMoveSelected(uiState.queued, selectedReorderableIds, moveUp = false) ||
            canMoveSelected(uiState.paused, selectedReorderableIds, moveUp = false),
        onMoveUp = { viewModel.moveSelectedUp() },
        onMoveDown = { viewModel.moveSelectedDown() },
        onExit = { viewModel.exitSelectMode() },
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
      )
    }

    if (showClearAllDialog) {
      val formattedStorage = formatStoragePersian(uiState.totalStorageBytes, unitMb, unitKb)
      AlertDialog(
        onDismissRequest = { showClearAllDialog = false },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = {
          Text(
            text = stringResource(R.string.settings_clear_all_downloads_confirm_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          )
        },
        text = {
          Text(
            text =
              stringResource(
                R.string.settings_clear_all_downloads_confirm_msg,
                formattedStorage,
              ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        confirmButton = {
          Button(
            onClick = {
              showClearAllDialog = false
              viewModel.clearAllDownloads()
              toastState.show(clearedMsg)
            },
            shape = RoundedCornerShape(100.dp),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
              ),
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("downloads_clear_all_confirm"),
          ) {
            Text(text = stringResource(R.string.downloads_clear_all))
          }
        },
        dismissButton = {
          TextButton(
            onClick = { showClearAllDialog = false },
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("downloads_clear_all_cancel"),
          ) {
            Text(text = stringResource(R.string.action_cancel))
          }
        },
      )
    }

    // 1.0.69: delete-completed only — the sample's trash: completed rows
    // and their files go; active, queued and paused are untouched.
    if (showDeleteCompletedDialog) {
      AlertDialog(
        onDismissRequest = { showDeleteCompletedDialog = false },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = {
          Text(
            text = stringResource(R.string.downloads_delete_completed_confirm_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          )
        },
        text = {
          Text(
            text =
              stringResource(
                R.string.downloads_delete_completed_confirm_msg,
                toPersianNumber(uiState.completed.size),
              ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        confirmButton = {
          Button(
            onClick = {
              showDeleteCompletedDialog = false
              viewModel.deleteCompletedDownloads()
              toastState.show(context.getString(R.string.downloads_delete_completed_done))
            },
            shape = RoundedCornerShape(100.dp),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
              ),
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("downloads_delete_completed_confirm"),
          ) {
            Text(text = stringResource(R.string.downloads_delete_completed))
          }
        },
        dismissButton = {
          TextButton(
            onClick = { showDeleteCompletedDialog = false },
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("downloads_delete_completed_cancel"),
          ) {
            Text(text = stringResource(R.string.action_cancel))
          }
        },
      )
    }

    // Single-item delete confirmation, like clear-all: deleting removes the
    // downloaded file, so it asks first instead of deleting on one tap.
    pendingDeleteItem?.let { item ->
      AlertDialog(
        onDismissRequest = { pendingDeleteItem = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = {
          Text(
            text = stringResource(R.string.cd_delete_download),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          )
        },
        text = {
          Text(
            text =
              stringResource(
                R.string.downloads_delete_confirm_msg,
                if (isAdultDownload(item) && !adultGateOpen) {
                  stringResource(R.string.adults_locked_title)
                } else {
                  item.animeTitle
                },
              ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        confirmButton = {
          Button(
            onClick = {
              pendingDeleteItem = null
              viewModel.deleteDownload(item.id)
            },
            shape = RoundedCornerShape(100.dp),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
              ),
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("download_delete_confirm_${item.id}"),
          ) {
            Text(text = stringResource(R.string.library_action_remove))
          }
        },
        dismissButton = {
          TextButton(
            onClick = { pendingDeleteItem = null },
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("download_delete_cancel_${item.id}"),
          ) {
            Text(text = stringResource(R.string.action_cancel))
          }
        },
      )
    }

    // The row says COMPLETED but the file is gone: offer to download it
    // again or delete the stale entry, instead of only showing a toast.
    // (Marking the row FAILED here needs a repository method that does not
    // exist yet — see fix report.)
    missingFileItem?.let { item ->
      AlertDialog(
        onDismissRequest = { missingFileItem = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = {
          Text(
            text = stringResource(R.string.downloads_status_failed),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          )
        },
        text = {
          Text(
            text = missingFileMsg,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        confirmButton = {
          Button(
            onClick = {
              missingFileItem = null
              viewModel.resumeDownload(item.id)
            },
            shape = RoundedCornerShape(100.dp),
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("download_missing_file_retry_${item.id}"),
          ) {
            Text(text = stringResource(R.string.action_retry))
          }
        },
        dismissButton = {
          TextButton(
            onClick = {
              missingFileItem = null
              viewModel.deleteDownload(item.id)
            },
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("download_missing_file_delete_${item.id}"),
          ) {
            Text(
              text = stringResource(R.string.library_action_remove),
              color = MaterialTheme.colorScheme.error,
            )
          }
        },
      )
    }

    MehrToastHost(
      state = toastState,
      modifier = Modifier.align(Alignment.TopCenter),
    )
  }
  }
}

/**
 * fix228: generic locked row for an adult video download while
 * the gate is closed — no title, no cover, no actions (the
 * comic section below has its own identical locked row).
 */
@Composable
private fun LockedAdultDownloadRow() {
  Surface(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(
      1.dp,
      MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
    ),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = Icons.Rounded.Lock,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(22.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = stringResource(R.string.adults_locked_title),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text = stringResource(R.string.adults_locked_hint),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun DownloadItemCard(
  item: DownloadItem,
  // 1.0.68: place in the download queue (null when not waiting).
  queuePosition: Int? = null,
  // 1.0.69 (sample 3): selection mode — a square checkbox on waiting
  // rows only; the downloading head never gets one.
  selectMode: Boolean = false,
  isSelected: Boolean = false,
  onToggleSelection: (() -> Unit)? = null,
  onPause: () -> Unit,
  onResume: () -> Unit,
  onDelete: () -> Unit,
  onPlayCompleted: () -> Unit,
  onPlayExternal: () -> Unit,
  onShareFile: () -> Unit,
  onExport: () -> Unit,
  isExporting: Boolean,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  val cardShape = RoundedCornerShape(20.dp)
  val isCompleted = item.status == DownloadStatus.COMPLETED

  // 1.0.69c: these two are used by BOTH columns of the card — the percent
  // text in the middle column (hasKnownTotal) and the progress ring in the
  // action column (both) — so they live in the card's own scope, not
  // inside either column. (1.0.69 sample 2: the bar is gone, the action
  // button itself is the progress ring. Unknown total shows an
  // indeterminate ring while downloading and bytes-downloaded only — never
  // a fake 0% that later jumps to 100%. A waiting row shows its kept
  // progress, still — never a spinning "busy" ring for doing nothing.)
  val hasKnownTotal =
    isCompleted || item.totalBytes > 0L || item.status == DownloadStatus.QUEUED
  val progressFraction =
    if (isCompleted) 1f else (item.progressPercent.coerceIn(0, 100) / 100f)

  Surface(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .clip(cardShape)
        .then(
          if (isCompleted) Modifier.clickable(onClick = onPlayCompleted) else Modifier
        )
        .testTag("download_card_${item.id}"),
        // 1.0.20 (performance): NO backdrop blur here — this row
        // scrolls in a LazyColumn, and a Haze blur pass per visible
        // row per scroll frame is real jank. The translucent
        // glassSurface fill below is the light approximation: still
        // glassy, no live blur.
    shape = cardShape,
    color = mehrColors.glassSurface,
    border =
      BorderStroke(
        width = 1.dp,
        color =
          if (item.status == DownloadStatus.FAILED) {
            MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
          } else {
            mehrColors.glassBorder.copy(alpha = 0.42f)
          },
      ),
  ) {
    Column(modifier = Modifier.fillMaxWidth()) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        // 1.0.69 (sample 3): selection mode — a standard square
        // checkbox at the top of a waiting row; no checkbox on any
        // other row, and none outside selection mode. 1.0.69d: paused
        // rows get one too — the head (DOWNLOADING) still never does.
        if (selectMode &&
          (item.status == DownloadStatus.QUEUED || item.status == DownloadStatus.PAUSED)
        ) {
          Checkbox(
            checked = isSelected,
            onCheckedChange = { onToggleSelection?.invoke() },
            modifier = Modifier.align(Alignment.Top).testTag("download_select_${item.id}"),
          )
        }

        // Poster thumbnail (2:3 ratio)
        Surface(
          modifier = Modifier.width(64.dp).aspectRatio(2f / 3f),
          shape = RoundedCornerShape(14.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
          PosterImage(
            candidates = listOf(item.coverImageUrl),
            contentDescription = item.animeTitle,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
          )
        }

        // Details + Progress Bar
        Column(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text(
            text = item.animeTitle,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )

          val audioLabel = stringResource(item.audioType.labelRes)
          val localizedQuality = localizeQualityLabel(item.qualityLabel)
          val epTitleDisplay =
            item.episodeTitle.ifBlank {
              stringResource(R.string.episode_fallback_title, toPersianNumber(item.episodeNumber))
            }
          Text(
            text = "$epTitleDisplay • $localizedQuality • $audioLabel",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            val unitMb = stringResource(R.string.unit_mb)
            val sizeText =
              if (item.totalBytes > 0L) {
                "${formatMbPersian(item.downloadedBytes, unitMb)} / ${formatMbPersian(item.totalBytes, unitMb)}"
              } else {
                formatMbPersian(item.downloadedBytes, unitMb)
              }
            Text(
              text = sizeText,
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
              text =
                if (item.status == DownloadStatus.FAILED) {
                  stringResource(R.string.downloads_status_failed)
                } else if (isCompleted) {
                  stringResource(R.string.percent_format, toPersianNumber(100))
                } else if (hasKnownTotal) {
                  stringResource(
                    R.string.percent_format,
                    toPersianNumber(item.progressPercent),
                  )
                } else {
                  ""
                },
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
              color =
                if (item.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.primary,
            )
          }

          // 1.0.68: waiting rows show their place in line. (1.0.69
          // sample 3: moving happens from the floating popup, not from
          // per-row buttons — a waiting row shows only its place.)
          if (queuePosition != null) {
            Text(
              text =
                stringResource(
                  R.string.downloads_queued_position,
                  toPersianNumber(queuePosition),
                ),
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.primary,
            )
          }

          // Failed cards show why: the stored error message, at most 2 lines.
          if (item.status == DownloadStatus.FAILED && !item.errorMessage.isNullOrBlank()) {
            Text(
              text = item.errorMessage,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        // 1.0.69 (sample 2, progress ring): the action button itself is
        // the progress ring — no separate bar. Buttons are compact (30dp
        // visual): Surface + clickable, not IconButton — IconButton enforces
        // a 48dp minimum, so it cannot shrink to the sample's compact size.
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          // Ring progress from the real percent; unknown total while
          // downloading spins (null); a waiting row shows its kept
          // progress, still.
          val ringProgress: Float? =
            if (item.status == DownloadStatus.DOWNLOADING && !hasKnownTotal) null
            else progressFraction
          val ringColor =
            if (item.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary
          when (item.status) {
            // 1.0.68: a waiting row pauses the same way — it leaves the
            // queue and becomes PAUSED.
            DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
              RingActionButton(
                progress = ringProgress,
                ringColor = ringColor,
                filled = false,
                icon = Icons.Rounded.Pause,
                contentDescription = stringResource(R.string.cd_pause_download),
                onClick = onPause,
                testTag = "download_pause_${item.id}",
              )
            }
            DownloadStatus.PAUSED,
            DownloadStatus.FAILED -> {
              RingActionButton(
                progress = ringProgress,
                ringColor = ringColor,
                filled = true,
                icon = Icons.Rounded.PlayArrow,
                contentDescription = stringResource(R.string.cd_resume_download),
                onClick = onResume,
                testTag = "download_resume_${item.id}",
              )
            }
            DownloadStatus.COMPLETED -> {
              RingActionButton(
                progress = ringProgress,
                ringColor = ringColor,
                filled = true,
                icon = Icons.Rounded.PlayArrow,
                contentDescription = stringResource(R.string.cd_play_downloaded),
                onClick = onPlayCompleted,
                testTag = "download_play_${item.id}",
              )
            }
          }

          // 1.0.18: "Save to phone" — copies the finished file to the public
          // Downloads folder (local byte copy, never overwrites). Only on
          // completed rows whose file is still there; while a copy runs the
          // button shows a spinner and ignores taps.
          if (isCompleted && !item.localFilePath.isNullOrBlank()) {
            Surface(
              shape = CircleShape,
              color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
              modifier =
                Modifier.size(30.dp)
                  .clip(CircleShape)
                  .clickable(enabled = !isExporting, onClick = onExport)
                  .testTag("download_export_${item.id}"),
            ) {
              Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
              ) {
                if (isExporting) {
                  CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                  )
                } else {
                  Icon(
                    imageVector = Icons.Outlined.FileDownload,
                    contentDescription = stringResource(R.string.downloads_export_save_to_phone),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                  )
                }
              }
            }
          }

          Surface(
            shape = CircleShape,
            color = Color.Transparent,
            modifier =
              Modifier.size(30.dp)
                .clip(CircleShape)
                .clickable(onClick = onDelete)
                .testTag("download_delete_${item.id}"),
          ) {
            Box(
              contentAlignment = Alignment.Center,
              modifier = Modifier.fillMaxSize(),
            ) {
              Icon(
                imageVector = Icons.Outlined.Delete,
                contentDescription = stringResource(R.string.cd_delete_download),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
              )
            }
          }
        }
      }
      // 1.0.32: external player + share — only on completed rows whose
      // file is still there. Same private file as the in-app player,
      // so the export location does not matter.
      if (isCompleted && !item.localFilePath.isNullOrBlank()) {
        Row(
          modifier =
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          TextButton(
            onClick = onPlayExternal,
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("download_play_external_${item.id}"),
          ) {
            Icon(
              imageVector = Icons.Outlined.OpenInNew,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = stringResource(R.string.downloads_play_external),
              style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(start = 6.dp),
            )
          }
          TextButton(
            onClick = onShareFile,
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("download_share_${item.id}"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Share,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = stringResource(R.string.downloads_share_file),
              style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(start = 6.dp),
            )
          }
        }
      }
    }
  }
}

/**
 * 1.0.69 (sample 2): a compact 30dp circle button. Surface + clickable,
 * not IconButton: IconButton enforces a 48dp minimum, so it cannot shrink
 * to the sample's compact size.
 */
@Composable
private fun CompactCircleButton(
  icon: ImageVector,
  contentDescription: String,
  onClick: () -> Unit,
  testTag: String,
  background: Color,
  tint: Color,
  enabled: Boolean = true,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = CircleShape,
    color = background,
    modifier =
      modifier
        .size(30.dp)
        .clip(CircleShape)
        .clickable(enabled = enabled, onClick = onClick)
        .testTag(testTag),
  ) {
    Box(
      contentAlignment = Alignment.Center,
      modifier = Modifier.fillMaxSize(),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = tint,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

/**
 * 1.0.69 (sample 2, progress ring): a 40dp ring around the compact action
 * button. progress = null spins (unknown total while downloading); a
 * waiting row passes its kept progress, so the ring stands still.
 */
@Composable
private fun RingActionButton(
  progress: Float?,
  ringColor: Color,
  filled: Boolean,
  icon: ImageVector,
  contentDescription: String,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
) {
  Box(
    contentAlignment = Alignment.Center,
    modifier = modifier.size(40.dp),
  ) {
    if (progress != null) {
      val determinateProgress = progress
      CircularProgressIndicator(
        progress = { determinateProgress },
        modifier = Modifier.size(40.dp),
        strokeWidth = 3.dp,
        color = ringColor,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
      )
    } else {
      CircularProgressIndicator(
        modifier = Modifier.size(40.dp),
        strokeWidth = 3.dp,
        color = ringColor,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
      )
    }
    CompactCircleButton(
      icon = icon,
      contentDescription = contentDescription,
      onClick = onClick,
      testTag = testTag,
      background =
        if (filled) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
      tint =
        if (filled) MaterialTheme.colorScheme.onPrimary
        else MaterialTheme.colorScheme.primary,
    )
  }
}

/**
 * 1.0.69 (sample 2): a compact labeled bulk-action chip (~30dp tall).
 * Labeled on purpose — the sample's icon-only trash was misread as the
 * storage bar. Surface + clickable, not a Material Button: Button enforces
 * a 40dp minimum height.
 */
@Composable
private fun DownloadsBulkAction(
  icon: ImageVector,
  label: String,
  enabled: Boolean,
  onClick: () -> Unit,
  testTag: String,
  tint: Color = MaterialTheme.colorScheme.primary,
  modifier: Modifier = Modifier,
) {
  val contentAlpha = if (enabled) 1f else 0.38f
  Surface(
    shape = RoundedCornerShape(100.dp),
    color = tint.copy(alpha = if (enabled) 0.12f else 0.06f),
    border = BorderStroke(1.dp, tint.copy(alpha = if (enabled) 0.45f else 0.2f)),
    modifier =
      modifier
        .clip(RoundedCornerShape(100.dp))
        .clickable(enabled = enabled, onClick = onClick)
        .testTag(testTag),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = tint.copy(alpha = contentAlpha),
        modifier = Modifier.size(16.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
        color = tint.copy(alpha = contentAlpha),
        maxLines = 1,
      )
    }
  }
}

/**
 * 1.0.69 (Amin's pick): the pause-all / resume-all button — the pause
 * (two bars) or play (triangle) symbol drawn three times, each layer offset
 * so the stack reads as "for all". No text on the button. The icon is
 * deliberately small (14dp) with 2dp steps so the three layers fit cleanly
 * inside the compact 30dp button without crowding or overflowing; the
 * front layer carries the content description (the back layers are
 * decorative copies).
 */
@Composable
private fun LayeredAllButton(
  paused: Boolean,
  contentDescription: String,
  enabled: Boolean,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = CircleShape,
    color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 0.12f else 0.06f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 0.45f else 0.2f)),
    modifier =
      modifier
        .size(30.dp)
        .clip(CircleShape)
        .clickable(enabled = enabled, onClick = onClick)
        .testTag(testTag),
  ) {
    Box(
      contentAlignment = Alignment.Center,
      modifier = Modifier.fillMaxSize(),
    ) {
      // Back layer first (drawn underneath), front layer last. The group
      // stays centered: back peeks top-left, front sits bottom-right.
      val icon = if (paused) Icons.Rounded.Pause else Icons.Rounded.PlayArrow
      val layers = listOf((-2).dp to 0.45f, 0.dp to 0.7f, 2.dp to 1f)
      layers.forEachIndexed { index, (step, alpha) ->
        Icon(
          imageVector = icon,
          contentDescription = if (index == layers.lastIndex) contentDescription else null,
          tint =
            MaterialTheme.colorScheme.primary.copy(
              alpha = if (enabled) alpha else alpha * 0.38f
            ),
          modifier = Modifier.size(14.dp).offset(step, step),
        )
      }
    }
  }
}

/**
 * 1.0.69 (sample 3): can the selected block move one step? Up needs a
 * selected row with an unselected row directly above it (i.e. the block
 * is not already stuck at the head of the queue, under the downloading
 * item); down is symmetric.
 */
private fun canMoveSelected(
  queued: List<DownloadItem>,
  selectedIds: Set<String>,
  moveUp: Boolean,
): Boolean {
  val ids = queued.map { it.id }
  return ids.indices.any { i ->
    if (ids[i] !in selectedIds) false
    else if (moveUp) i > 0 && ids[i - 1] !in selectedIds
    else i < ids.size - 1 && ids[i + 1] !in selectedIds
  }
}

/**
 * 1.0.69 (sample 3): the floating reorder popup — a small pill, only as
 * wide as its content, centered at the top of the screen while selection
 * mode is on. Counter + up/down arrows + the x that leaves selection
 * mode (Amin: the exit button is a x, never a checkmark).
 */
@Composable
private fun SelectReorderPopup(
  selectedCount: Int,
  canMoveUp: Boolean,
  canMoveDown: Boolean,
  onMoveUp: () -> Unit,
  onMoveDown: () -> Unit,
  onExit: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(100.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    shadowElevation = 8.dp,
    modifier = modifier.testTag("downloads_select_popup"),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = stringResource(R.string.downloads_selected_count, toPersianNumber(selectedCount)),
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
      )
      CompactCircleButton(
        icon = Icons.Rounded.KeyboardArrowUp,
        contentDescription = stringResource(R.string.downloads_move_up),
        onClick = onMoveUp,
        testTag = "downloads_select_move_up",
        background = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
        tint =
          if (canMoveUp) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        enabled = canMoveUp,
      )
      CompactCircleButton(
        icon = Icons.Rounded.KeyboardArrowDown,
        contentDescription = stringResource(R.string.downloads_move_down),
        onClick = onMoveDown,
        testTag = "downloads_select_move_down",
        background = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
        tint =
          if (canMoveDown) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        enabled = canMoveDown,
      )
      // The exit button is a x (Close), never a checkmark — Amin's call.
      CompactCircleButton(
        icon = Icons.Rounded.Close,
        contentDescription = stringResource(R.string.downloads_cancel_selection),
        onClick = onExit,
        testTag = "downloads_select_exit",
        background = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
        tint = MaterialTheme.colorScheme.error,
      )
    }
  }
}

private fun formatMbPersian(bytes: Long, unitMb: String): String {
  val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
  return toPersianDigitsString(String.format(java.util.Locale.US, "%.1f %s", mb, unitMb))
}

private fun formatStoragePersian(bytes: Long, unitMb: String, unitKb: String): String {
  if (bytes <= 0L) return toPersianDigitsString("0 $unitMb")
  val kb = bytes / 1024.0
  val mb = kb / 1024.0
  val formatted =
    if (mb >= 1.0) String.format(java.util.Locale.US, "%.1f %s", mb, unitMb)
    else String.format(java.util.Locale.US, "%.0f %s", kb.coerceAtLeast(1.0), unitKb)
  return toPersianDigitsString(formatted)
}
