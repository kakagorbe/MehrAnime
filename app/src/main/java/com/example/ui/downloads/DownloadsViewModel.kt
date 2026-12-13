package com.example.ui.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.DownloadExportResult
import com.example.domain.model.DownloadItem
import com.example.domain.model.DownloadStatus
import com.example.domain.repository.ComicDownloadRepository
import com.example.domain.repository.ComicRepository
import com.example.domain.repository.DownloadRepository
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DownloadsUiState(
  val downloading: List<DownloadItem> = emptyList(),
  // 1.0.68: waiting for their turn in the queue, in tap order; the active
  // download counts as place 1, so the first waiter is place 2.
  val queued: List<DownloadItem> = emptyList(),
  val paused: List<DownloadItem> = emptyList(),
  val failed: List<DownloadItem> = emptyList(),
  val completed: List<DownloadItem> = emptyList(),
  val totalStorageBytes: Long = 0L,
  val isLoading: Boolean = false,
  // fix220: comic chapter downloads, shown in their own section
  // under the video downloads (own queue, own bulk actions).
  val comicDownloads: List<ComicDownloadItem> = emptyList(),
) {
  val isEmpty: Boolean
    get() =
      downloading.isEmpty() && queued.isEmpty() && paused.isEmpty() && failed.isEmpty() &&
        completed.isEmpty() && comicDownloads.isEmpty()
}

/** 1.0.18: one "Save to phone" outcome for one download row. */
data class DownloadExportEvent(
  val downloadId: String,
  val result: DownloadExportResult,
)

class DownloadsViewModel(
  private val downloadRepository: DownloadRepository,
  // fix220: comic chapter downloads + reading position lookup
  // for opening a downloaded chapter where the user left it.
  // Nullable so other call sites keep compiling.
  private val comicDownloadRepository: ComicDownloadRepository? = null,
  private val comicRepository: ComicRepository? = null,
) : ViewModel() {

  // Throttle for the disk scan in getTotalDownloadedBytes(): at most one
  // recompute per 2s, or sooner when the item count / completed count
  // changed (progress ticks alone must not re-scan the disk every time).
  private var lastStorageBytes: Long = 0L
  private var lastStorageComputeMs: Long = 0L
  private var lastStorageItemCount: Int = -1
  private var lastStorageCompletedCount: Int = -1

  /** 1.0.18: ids currently being copied to the phone ("Save to phone"). */
  private val _exportingIds = MutableStateFlow<Set<String>>(emptySet())
  val exportingIds: StateFlow<Set<String>> = _exportingIds.asStateFlow()

  /** 1.0.18: one-shot export outcomes, shown as toasts by the screen. */
  private val _exportEvents = MutableSharedFlow<DownloadExportEvent>(extraBufferCapacity = 1)
  val exportEvents: SharedFlow<DownloadExportEvent> = _exportEvents.asSharedFlow()

  val uiState: StateFlow<DownloadsUiState> =
    combine(
      downloadRepository.observeAllDownloads(),
      comicDownloadRepository?.observeAll() ?: flowOf(emptyList()),
    ) { items, comicItems ->
        val now = System.currentTimeMillis()
        val completedCount = items.count { it.status == DownloadStatus.COMPLETED }
        val diskBytes =
          if (
            now - lastStorageComputeMs >= STORAGE_RECOMPUTE_MIN_INTERVAL_MS ||
              items.size + comicItems.size != lastStorageItemCount ||
              completedCount != lastStorageCompletedCount
          ) {
            lastStorageComputeMs = now
            lastStorageItemCount = items.size + comicItems.size
            lastStorageCompletedCount = completedCount
            lastStorageBytes =
              withContext(Dispatchers.IO) {
                downloadRepository.getTotalDownloadedBytes() +
                  (comicDownloadRepository?.getTotalDownloadedBytes() ?: 0L)
              }
            lastStorageBytes
          } else {
            lastStorageBytes
          }
        DownloadsUiState(
          downloading = items.filter { it.status == DownloadStatus.DOWNLOADING },
          queued =
            items
              .filter { it.status == DownloadStatus.QUEUED }
              .sortedBy { it.createdAtEpochMs },
          // 1.0.69d: paused rows display in queue-key order, like the
          // queue — observeAllDownloads() arrives in updatedAt DESC
          // order, so without this sort a reorder of paused rows
          // (their createdAtEpochMs swap) would be invisible.
          paused =
            items
              .filter { it.status == DownloadStatus.PAUSED }
              .sortedBy { it.createdAtEpochMs },
          failed = items.filter { it.status == DownloadStatus.FAILED },
          completed = items.filter { it.status == DownloadStatus.COMPLETED },
          // Disk is the source of truth; the old maxOf(disk, db) summed
          // phantom bytes (e.g. stale DB counters for deleted files).
          totalStorageBytes = diskBytes,
          isLoading = false,
          comicDownloads = comicItems,
        )
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DownloadsUiState(isLoading = true),
      )

  init {
    reconcileStaleDownloadingRowsOnce()
  }

  /**
   * App-start reconciliation (no Application class exists in this codebase,
   * so the first DownloadsViewModel in the process does it): a DOWNLOADING
   * row whose worker died with the process would otherwise sit forever in
   * "downloading" with a dead worker. Flip such orphans to PAUSED once.
   *
   * Only rows that have not been updated for over a minute are flipped: a
   * live download updates its row at least every ~350ms while downloading,
   * so a fresh download the user just started (e.g. opened this screen right
   * after tapping download) is never paused by this. pauseDownload() also
   * cancels the (dead) unique work, so nothing restarts behind our back.
   */
  private fun reconcileStaleDownloadingRowsOnce() {
    if (!reconciliationDone.compareAndSet(false, true)) return
    viewModelScope.launch {
      runCatching {
        val now = System.currentTimeMillis()
        val items = downloadRepository.observeAllDownloads().first()
        items
          .filter {
            it.status == DownloadStatus.DOWNLOADING &&
              now - it.updatedAtEpochMs > STALE_DOWNLOADING_AGE_MS
          }
          .forEach { downloadRepository.pauseDownload(it.id) }
        // fix220: same orphan rule for comic chapter downloads —
        // a DOWNLOADING row untouched for over a minute has no
        // live worker; pause it (stored pages kept) so the comic
        // queue can move on instead of stalling behind a ghost.
        val comicRepo = comicDownloadRepository
        if (comicRepo != null) {
          comicRepo.observeAll().first()
            .filter {
              it.status == DownloadStatus.DOWNLOADING &&
                now - it.updatedAtEpochMs > STALE_DOWNLOADING_AGE_MS
            }
            .forEach { comicRepo.pauseDownload(it.id) }
        }
      }
    }
  }

  /**
   * fix220: comic actions — the comic queue mirrors the video
   * one (pause keeps stored pages, resume rejoins the tail,
   * delete removes row + folder, move swaps queue order).
   */
  fun pauseComicDownload(downloadId: String) {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch { repo.pauseDownload(downloadId) }
  }

  fun resumeComicDownload(downloadId: String) {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch { repo.resumeDownload(downloadId) }
  }

  fun deleteComicDownload(downloadId: String) {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch { repo.deleteDownload(downloadId) }
  }

  fun moveComicDownload(downloadId: String, moveUp: Boolean) {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch {
      repo.moveSelectedDownloads(setOf(downloadId), moveUp)
    }
  }

  fun pauseAllComicDownloads() {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch { repo.pauseAllDownloads() }
  }

  fun resumeAllComicDownloads() {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch { repo.resumeAllDownloads() }
  }

  fun deleteCompletedComicDownloads() {
    val repo = comicDownloadRepository ?: return
    viewModelScope.launch { repo.deleteCompletedDownloads() }
  }

  /**
   * fix220: open a downloaded chapter in the reader at the saved
   * page when the continue-reading row points at this chapter,
   * otherwise at its first page.
   */
  fun openComicDownload(
    item: ComicDownloadItem,
    onOpenReader: (comicId: String, chapterId: String, page: Int) -> Unit,
  ) {
    viewModelScope.launch {
      val saved = runCatching {
        comicRepository?.getContinueReading(item.comicId)
      }.getOrNull()
      val page =
        if (saved != null && saved.chapterId == item.chapterId) {
          saved.pageIndex
        } else {
          0
        }
      onOpenReader(item.comicId, item.chapterId, page)
    }
  }

  fun pauseDownload(downloadId: String) {
    viewModelScope.launch { downloadRepository.pauseDownload(downloadId) }
  }

  fun resumeDownload(downloadId: String) {
    viewModelScope.launch { downloadRepository.resumeDownload(downloadId) }
  }

  fun deleteDownload(downloadId: String) {
    viewModelScope.launch { downloadRepository.deleteDownload(downloadId) }
  }

  fun clearAllDownloads() {
    // fix228: "all downloads" means all — comic chapters too,
    // not only video (the storage total already counted both).
    viewModelScope.launch {
      downloadRepository.clearAllDownloads()
      comicDownloadRepository?.clearAllDownloads()
    }
  }

  /** 1.0.69: pause-all — active + waiting rows become PAUSED. */
  fun pauseAllDownloads() {
    viewModelScope.launch { downloadRepository.pauseAllDownloads() }
  }

  /** 1.0.69: resume-all — every PAUSED row returns to the queue. */
  fun resumeAllDownloads() {
    viewModelScope.launch { downloadRepository.resumeAllDownloads() }
  }

  /**
   * 1.0.69: delete-completed — only COMPLETED rows (and files)
   * go. fix228: completed comic chapters go too (the comic
   * section keeps its own button for comic-only cleanup).
   */
  fun deleteCompletedDownloads() {
    viewModelScope.launch {
      downloadRepository.deleteCompletedDownloads()
      comicDownloadRepository?.deleteCompletedDownloads()
    }
  }

  /**
   * 1.0.69 (sample 3): selection mode — the user picks one or several
   * QUEUED rows (square checkboxes on the waiting rows) and moves them
   * together with the floating arrow popup. Only QUEUED rows can be
   * selected; the DOWNLOADING head is locked out.
   */
  private val _selectMode = MutableStateFlow(false)
  val selectMode: StateFlow<Boolean> = _selectMode.asStateFlow()

  private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
  val selectedIds: StateFlow<Set<String>> = _selectedIds.asStateFlow()

  /** 1.0.69 (sample 3): enter selection mode, or leave it (clears). */
  fun toggleSelectMode() {
    if (_selectMode.value) exitSelectMode() else _selectMode.value = true
  }

  /** 1.0.69 (sample 3): tick/untick one QUEUED or PAUSED row. */
  fun toggleSelection(downloadId: String) {
    if (!_selectMode.value) return
    _selectedIds.update { if (downloadId in it) it - downloadId else it + downloadId }
  }

  /** 1.0.69 (sample 3): move every selected QUEUED or PAUSED row one place up (each inside its own list). */
  fun moveSelectedUp() {
    moveSelected(moveUp = true)
  }

  /** 1.0.69 (sample 3): move every selected QUEUED or PAUSED row one place down (each inside its own list). */
  fun moveSelectedDown() {
    moveSelected(moveUp = false)
  }

  private fun moveSelected(moveUp: Boolean) {
    // Only ids still movable count — a row that left the queue and
    // the paused list while selected (finished, deleted) is silently
    // ignored. 1.0.69d: paused rows move inside the paused list.
    val ids =
      _selectedIds.value.intersect(
        (uiState.value.queued + uiState.value.paused).map { it.id }.toSet()
      )
    if (ids.isEmpty()) return
    viewModelScope.launch { downloadRepository.moveSelectedDownloads(ids, moveUp) }
  }

  /** 1.0.69 (sample 3): leave selection mode and clear the ticks. */
  fun exitSelectMode() {
    _selectMode.value = false
    _selectedIds.value = emptySet()
  }

  /**
   * 1.0.18: copies a completed download to the public Downloads folder.
   * A second tap while a copy is running is ignored; the outcome (saved
   * / short reason) reaches the screen as an [DownloadExportEvent].
   */
  fun exportDownload(downloadId: String) {
    if (downloadId in _exportingIds.value) return
    viewModelScope.launch {
      _exportingIds.update { it + downloadId }
      try {
        val result = withContext(Dispatchers.IO) { downloadRepository.exportDownload(downloadId) }
        _exportEvents.emit(DownloadExportEvent(downloadId, result))
      } finally {
        _exportingIds.update { it - downloadId }
      }
    }
  }

  companion object {
    private const val STORAGE_RECOMPUTE_MIN_INTERVAL_MS = 2_000L
    private const val STALE_DOWNLOADING_AGE_MS = 60_000L

    /** Process-wide guard: reconcile orphaned rows once per app start. */
    private val reconciliationDone = AtomicBoolean(false)
  }

  class Factory(
    private val downloadRepository: DownloadRepository,
    private val comicDownloadRepository: ComicDownloadRepository? = null,
    private val comicRepository: ComicRepository? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(DownloadsViewModel::class.java)) {
        return DownloadsViewModel(
          downloadRepository,
          comicDownloadRepository,
          comicRepository,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
