package com.example.data.repository

import android.content.Context
import android.util.Log
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.download.ComicDownloadQueuePump
import com.example.data.download.ComicDownloadStore
import com.example.data.local.db.dao.ComicDownloadDao
import com.example.data.local.db.entity.ComicDownloadEntity
import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.DownloadStatus
import com.example.domain.repository.ComicDownloadRepository
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * fix220: comic chapter downloads — queue management mirroring
 * [DownloadRepositoryImpl] rule for rule: enqueue joins the tail,
 * only the pump starts workers, pause keeps stored pages, resume
 * rejoins the tail, delete waits for the worker to go quiet
 * before removing files, reorder swaps queue-order keys inside
 * the queued and paused lists separately.
 */
class ComicDownloadRepositoryImpl(
  private val appContext: Context,
  private val downloadDao: ComicDownloadDao,
) : ComicDownloadRepository {

  private val workManager: WorkManager by lazy {
    WorkManager.getInstance(appContext)
  }

  override fun observeAll(): Flow<List<ComicDownloadItem>> =
    downloadDao.observeAll().map { rows -> rows.map { it.toDomain() } }

  override fun observeForComic(comicId: String): Flow<List<ComicDownloadItem>> =
    downloadDao.observeForComic(comicId).map { rows ->
      rows.map { it.toDomain() }
    }

  override suspend fun enqueueChapter(
    details: ComicDetails,
    chapter: ComicChapter,
  ): String {
    // fix230: remember every cover candidate (own cover
    // first, next-source covers after) beside the download,
    // even on the already-completed no-op path below — the
    // worker and the download card both read this list.
    ComicDownloadStore.writeCoverCandidates(
      appContext.filesDir,
      details.summary.id,
      listOf(details.summary.coverUrl) +
        details.summary.coverFallbackUrls,
    )
    val downloadId = ComicDownloadStore.downloadIdOf(details.summary.id, chapter.id)
    // Never throws (same contract as video enqueue): a Room or
    // WorkManager failure marks the row FAILED with a retry in
    // the UI instead of crashing the details screen.
    val existing = runCatching { downloadDao.getById(downloadId) }.getOrNull()
    val now = System.currentTimeMillis()

    if (existing != null) {
      when (existing.status) {
        DownloadStatus.COMPLETED.raw -> {
          // Completed with its folder intact: no-op. Folder gone:
          // fall through to a fresh re-download at the tail.
          val dir = existing.localDirPath?.let(::File)
          if (dir != null && dir.exists() &&
            ComicDownloadStore.isChapterComplete(dir)
          ) {
            return downloadId
          }
        }
        DownloadStatus.DOWNLOADING.raw,
        DownloadStatus.QUEUED.raw -> return downloadId
        else -> Unit
      }
    }

    val chapterDir = ComicDownloadStore.chapterDir(
      appContext.filesDir,
      details.summary.id,
      chapter.id,
    )
    val dirExists = chapterDir.exists()
    // Stored pages are kept across pause/failure; counters are
    // re-read from disk so a row whose files vanished restarts
    // honestly at zero instead of claiming phantom progress.
    val manifest = if (dirExists) ComicDownloadStore.readManifest(chapterDir) else null
    val totalPages = manifest?.pages?.size ?: existing?.totalPages ?: 0
    val (storedPages, storedBytes) =
      if (dirExists && totalPages > 0) {
        ComicDownloadStore.storedPages(chapterDir, totalPages)
      } else {
        0 to 0L
      }

    val entity = ComicDownloadEntity(
      id = downloadId,
      comicId = details.summary.id,
      chapterId = chapter.id,
      comicTitle = details.summary.title,
      chapterTitle = chapter.title,
      chapterNumber = chapter.number,
      coverUrl =
        details.summary.coverUrl?.takeIf { it.isNotBlank() }
          ?: details.summary.coverFallbackUrls.firstOrNull(),
      comicType = details.summary.type.name,
      comicCountry = details.summary.country.name,
      comicStatus = details.summary.status.name,
      localDirPath = if (dirExists) chapterDir.absolutePath else null,
      downloadedPages = storedPages,
      totalPages = totalPages,
      downloadedBytes = storedBytes,
      progressPercent =
        if (totalPages > 0) storedPages * 100 / totalPages else 0,
      status = DownloadStatus.QUEUED.raw,
      errorMessage = null,
      // A re-queued paused/failed chapter joins the tail; a brand
      // new row starts its queue life now.
      createdAtEpochMs = now,
      updatedAtEpochMs = now,
    )
    try {
      downloadDao.upsert(entity)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to enqueue comic download $downloadId", e)
      runCatching {
        downloadDao.updateStatus(
          id = downloadId,
          status = DownloadStatus.FAILED.raw,
          localDirPath = entity.localDirPath,
          errorMessage = e.localizedMessage,
        )
      }
      return downloadId
    }
    runCatching { ComicDownloadQueuePump.pump(downloadDao, workManager) }
    return downloadId
  }

  override suspend fun enqueueAllChapters(details: ComicDetails): Int {
    var queued = 0
    // Chapter order (oldest first) with a 1 ms queue-key step per
    // chapter, so the queue really runs in chapter order even
    // when every row is inserted inside the same millisecond.
    details.chapters.forEach { chapter ->
      val before = runCatching {
        downloadDao.getByComicChapter(details.summary.id, chapter.id)
      }.getOrNull()
      val alreadyIn =
        before != null &&
          before.status in setOf(
            DownloadStatus.DOWNLOADING.raw,
            DownloadStatus.QUEUED.raw,
            DownloadStatus.COMPLETED.raw,
          )
      enqueueChapter(details, chapter)
      if (!alreadyIn) {
        queued++
        delay(1L)
      }
    }
    return queued
  }

  override suspend fun pauseDownload(downloadId: String) {
    val existing = downloadDao.getById(downloadId) ?: return
    if (existing.status == DownloadStatus.COMPLETED.raw) return
    downloadDao.updateStatus(
      id = downloadId,
      status = DownloadStatus.PAUSED.raw,
      localDirPath = existing.localDirPath,
      errorMessage = null,
    )
    workManager.cancelUniqueWork(ComicDownloadQueuePump.uniqueWorkName(downloadId))
    runCatching { ComicDownloadQueuePump.pump(downloadDao, workManager) }
  }

  override suspend fun resumeDownload(downloadId: String) {
    val existing = downloadDao.getById(downloadId) ?: return
    val now = System.currentTimeMillis()
    if (existing.status == DownloadStatus.COMPLETED.raw) {
      val dir = existing.localDirPath?.let(::File)
      if (dir != null && dir.exists() &&
        ComicDownloadStore.isChapterComplete(dir)
      ) {
        return
      }
      downloadDao.requeueDownload(
        id = downloadId,
        status = DownloadStatus.QUEUED.raw,
        queuedAt = now,
        localDirPath = null,
        downloadedPages = 0,
        totalPages = 0,
        downloadedBytes = 0L,
        progressPercent = 0,
      )
      runCatching { ComicDownloadQueuePump.pump(downloadDao, workManager) }
      return
    }
    if (
      existing.status == DownloadStatus.DOWNLOADING.raw ||
        existing.status == DownloadStatus.QUEUED.raw
    ) {
      return
    }
    downloadDao.requeueDownload(
      id = downloadId,
      status = DownloadStatus.QUEUED.raw,
      queuedAt = now,
      localDirPath = existing.localDirPath,
      downloadedPages = existing.downloadedPages,
      totalPages = existing.totalPages,
      downloadedBytes = existing.downloadedBytes,
      progressPercent = existing.progressPercent,
    )
    runCatching { ComicDownloadQueuePump.pump(downloadDao, workManager) }
  }

  override suspend fun deleteDownload(downloadId: String) {
    // cancelUniqueWork is async: wait until no worker for this
    // chapter is running before deleting its folder, otherwise
    // the worker could recreate files after the delete.
    if (!awaitWorkerQuiescence(downloadId)) return
    val existing = downloadDao.getById(downloadId)
    val dir = existing?.localDirPath?.let(::File)
      ?: existing?.let {
        ComicDownloadStore.chapterDir(appContext.filesDir, it.comicId, it.chapterId)
      }
    if (dir != null && dir.exists()) {
      ComicDownloadStore.deleteChapterDir(dir)
    }
    downloadDao.deleteById(downloadId)
    runCatching { ComicDownloadQueuePump.pump(downloadDao, workManager) }
  }

  override suspend fun pauseAllDownloads() {
    val ids = (
      downloadDao.getByStatus(DownloadStatus.DOWNLOADING.raw) +
        downloadDao.getByStatus(DownloadStatus.QUEUED.raw)
      ).map { it.id }
    if (ids.isEmpty()) return
    downloadDao.pauseAllDownloads()
    ids.forEach {
      workManager.cancelUniqueWork(ComicDownloadQueuePump.uniqueWorkName(it))
    }
  }

  override suspend fun resumeAllDownloads() {
    val paused = downloadDao.getByStatus(DownloadStatus.PAUSED.raw)
    if (paused.isEmpty()) return
    val now = System.currentTimeMillis()
    paused.forEachIndexed { index, row ->
      downloadDao.requeueDownload(
        id = row.id,
        status = DownloadStatus.QUEUED.raw,
        queuedAt = now + index,
        localDirPath = row.localDirPath,
        downloadedPages = row.downloadedPages,
        totalPages = row.totalPages,
        downloadedBytes = row.downloadedBytes,
        progressPercent = row.progressPercent,
      )
    }
    runCatching { ComicDownloadQueuePump.pump(downloadDao, workManager) }
  }

  override suspend fun clearAllDownloads() {
    // Pause everything first so the pump cannot start the next
    // chapter while folders are being deleted, then wait for
    // each worker to go quiet before removing its folder.
    val rows = downloadDao.getAllOnce()
    if (rows.isEmpty()) return
    runCatching { pauseAllDownloads() }
    rows.forEach { row ->
      awaitWorkerQuiescence(row.id)
      val dir = row.localDirPath?.let(::File)
        ?: ComicDownloadStore.chapterDir(
          appContext.filesDir,
          row.comicId,
          row.chapterId,
        )
      if (dir.exists()) ComicDownloadStore.deleteChapterDir(dir)
      downloadDao.deleteById(row.id)
    }
  }

  override suspend fun deleteCompletedDownloads() {
    val completed = downloadDao.getByStatus(DownloadStatus.COMPLETED.raw)
    completed.forEach { row ->
      workManager.cancelUniqueWork(ComicDownloadQueuePump.uniqueWorkName(row.id))
      row.localDirPath?.let { ComicDownloadStore.deleteChapterDir(File(it)) }
      downloadDao.deleteById(row.id)
    }
  }

  /**
   * Same block-move rule as video downloads: selected rows move
   * one place together inside their own list (queued, then
   * paused), swapping queue-order keys with the unselected
   * neighbour; the active head never moves.
   */
  override suspend fun moveSelectedDownloads(ids: Set<String>, moveUp: Boolean) {
    if (ids.isEmpty()) return
    suspend fun moveWithinList(rows: List<ComicDownloadEntity>) {
      if (rows.size < 2) return
      val selected = ids.intersect(rows.map { it.id }.toSet())
      if (selected.isEmpty()) return
      val order = rows.map { it.id to it.createdAtEpochMs }.toMutableList()
      suspend fun swapWithNeighbour(moving: Int, other: Int) {
        val (movingId, movingKey) = order[moving]
        val (otherId, otherKey) = order[other]
        if (movingKey == otherKey) {
          val nudged = if (moveUp) otherKey - 1 else otherKey + 1
          downloadDao.updateCreatedAt(movingId, nudged)
          order[moving] = otherId to otherKey
          order[other] = movingId to nudged
        } else {
          downloadDao.updateCreatedAt(movingId, otherKey)
          downloadDao.updateCreatedAt(otherId, movingKey)
          order[moving] = otherId to movingKey
          order[other] = movingId to otherKey
        }
      }
      if (moveUp) {
        for (i in order.indices) {
          if (order[i].first in selected && i > 0 &&
            order[i - 1].first !in selected
          ) {
            swapWithNeighbour(moving = i, other = i - 1)
          }
        }
      } else {
        for (i in order.indices.reversed()) {
          if (order[i].first in selected && i < order.size - 1 &&
            order[i + 1].first !in selected
          ) {
            swapWithNeighbour(moving = i, other = i + 1)
          }
        }
      }
    }
    moveWithinList(
      downloadDao.getByStatus(DownloadStatus.QUEUED.raw).sortedWith(
        compareBy({ it.createdAtEpochMs }, { it.id })
      )
    )
    moveWithinList(
      downloadDao.getByStatus(DownloadStatus.PAUSED.raw).sortedWith(
        compareBy({ it.createdAtEpochMs }, { it.id })
      )
    )
  }

  override suspend fun getTotalDownloadedBytes(): Long =
    withContext(Dispatchers.IO) {
      runCatching {
        downloadDao.getAllOnce().sumOf { row ->
          val dir = row.localDirPath?.let(::File) ?: return@sumOf 0L
          if (!dir.exists()) {
            0L
          } else {
            dir.listFiles()
              ?.filter { it.isFile && !it.name.endsWith(".part") }
              ?.sumOf { it.length() }
              ?: 0L
          }
        }
      }.getOrDefault(0L)
    }

  private suspend fun awaitWorkerQuiescence(
    downloadId: String,
    timeoutMs: Long = 5_000L,
  ): Boolean {
    val name = ComicDownloadQueuePump.uniqueWorkName(downloadId)
    workManager.cancelUniqueWork(name)
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      val infos = try {
        withContext(Dispatchers.IO) {
          workManager.getWorkInfosForUniqueWork(name).get()
        }
      } catch (e: Exception) {
        return false
      }
      val stillActive = infos.any {
        it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
      }
      if (!stillActive) return true
      delay(200L)
    }
    return false
  }

  private fun ComicDownloadEntity.toDomain(): ComicDownloadItem =
    ComicDownloadItem(
      id = id,
      comicId = comicId,
      chapterId = chapterId,
      comicTitle = comicTitle,
      chapterTitle = chapterTitle,
      chapterNumber = chapterNumber,
      coverUrl = coverUrl,
      localDirPath = localDirPath,
      downloadedPages = downloadedPages,
      totalPages = totalPages,
      downloadedBytes = downloadedBytes,
      progressPercent = progressPercent,
      status = DownloadStatus.entries
        .firstOrNull { it.raw.equals(status, ignoreCase = true) }
        ?: DownloadStatus.FAILED,
      errorMessage = errorMessage,
      createdAtEpochMs = createdAtEpochMs,
      updatedAtEpochMs = updatedAtEpochMs,
      // fix230: card cover order — stored file, row URL,
      // then the next-source covers remembered at enqueue.
      localCoverUrl =
        ComicDownloadStore.localCoverUri(appContext.filesDir, comicId),
      coverFallbackUrls =
        ComicDownloadStore
          .readCoverCandidates(appContext.filesDir, comicId)
          .filter { it != coverUrl },
    )

  private companion object {
    const val TAG = "ComicDownloadRepository"
  }
}
