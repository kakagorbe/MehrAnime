package com.example.data.download

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.data.local.db.dao.ComicDownloadDao
import com.example.domain.model.DownloadStatus
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * fix220: the comic download queue — the comic twin of
 * [DownloadQueuePump]. Exactly one comic chapter downloads at a
 * time, in tap order; the rest wait as QUEUED rows, so the queue
 * survives the app being closed or the phone restarting. The
 * comic queue is independent of the video queue (separate table,
 * separate pump), so a long video download never blocks a comic
 * chapter and the other way round.
 */
object ComicDownloadQueuePump {

  private val pumpMutex = Mutex()

  fun uniqueWorkName(downloadId: String): String =
    "mehr_comic_download_$downloadId"

  fun scheduleWorker(workManager: WorkManager, downloadId: String) {
    val constraints =
      Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    val request =
      OneTimeWorkRequestBuilder<ComicDownloadWorker>()
        .setConstraints(constraints)
        .setInputData(workDataOf(ComicDownloadWorker.KEY_DOWNLOAD_ID to downloadId))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .addTag(uniqueWorkName(downloadId))
        .build()

    workManager.enqueueUniqueWork(
      uniqueWorkName(downloadId),
      // KEEP: re-enqueueing while a worker is already queued/running
      // must not restart the same chapter download.
      ExistingWorkPolicy.KEEP,
      request,
    )
  }

  /**
   * Starts the next queued chapter when nothing is active. If
   * several rows are DOWNLOADING (a killed process left them
   * behind), the oldest stays head and the rest return to QUEUED
   * with their stored pages kept.
   */
  suspend fun pump(downloadDao: ComicDownloadDao, workManager: WorkManager) {
    pumpMutex.withLock {
      val active = downloadDao.getByStatus(DownloadStatus.DOWNLOADING.raw)
      if (active.size > 1) {
        active.drop(1).forEach { extra ->
          downloadDao.updateStatus(
            id = extra.id,
            status = DownloadStatus.QUEUED.raw,
            localDirPath = extra.localDirPath,
            errorMessage = null,
          )
          workManager.cancelUniqueWork(uniqueWorkName(extra.id))
        }
      }
      val stillActive = downloadDao.getByStatus(DownloadStatus.DOWNLOADING.raw)
      if (stillActive.isNotEmpty()) return@withLock
      val next = downloadDao.getOldestByStatus(DownloadStatus.QUEUED.raw)
        ?: return@withLock
      downloadDao.updateStatus(
        id = next.id,
        status = DownloadStatus.DOWNLOADING.raw,
        localDirPath = next.localDirPath,
        errorMessage = null,
      )
      scheduleWorker(workManager, next.id)
    }
  }
}
