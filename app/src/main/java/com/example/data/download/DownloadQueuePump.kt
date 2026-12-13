package com.example.data.download

import androidx.work.BackoffPolicy
import androidx.work.WorkInfo
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.data.local.db.dao.DownloadDao
import com.example.domain.model.DownloadStatus
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/**
 * 1.0.68: the download queue (Amin's order: strictly one at a time, in
 * tap order — no parallel mode, no switch). Exactly one download is
 * active at a time; the rest wait as QUEUED rows in the database, so the
 * queue survives the app being closed or the phone restarting.
 *
 * The pump is the only place that starts a worker: it runs after every
 * queue event (enqueue, pause, resume, delete, worker finish) and also
 * reconciles the old parallel world (several DOWNLOADING rows from
 * before 1.0.68) back to one active head. All callers share one [Mutex]
 * so two events can never start two workers.
 */
object DownloadQueuePump {

  private val pumpMutex = Mutex()

  fun uniqueWorkName(downloadId: String): String = "mehr_download_$downloadId"

  fun scheduleWorker(workManager: WorkManager, downloadId: String) {
    val constraints =
      Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    val request =
      OneTimeWorkRequestBuilder<EpisodeDownloadWorker>()
        .setConstraints(constraints)
        .setInputData(workDataOf(EpisodeDownloadWorker.KEY_DOWNLOAD_ID to downloadId))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .addTag(uniqueWorkName(downloadId))
        .build()

    workManager.enqueueUniqueWork(
      uniqueWorkName(downloadId),
      // fix228 (mirror of comic fix225): REPLACE, not KEEP.
      // Pause cancels the worker asynchronously; a fast resume
      // flips the row back to DOWNLOADING while the old worker
      // is still cancelling, and KEEP would drop the new
      // request, leaving a DOWNLOADING row with no worker and a
      // stalled queue. Scheduling only happens on a queue
      // transition or dead-head recovery, so replacing a
      // cancelling worker is exactly right.
      ExistingWorkPolicy.REPLACE,
      request,
    )
  }

  /**
   * Starts the next queued download when nothing is active. Steps:
   * 1. Reconcile: if several rows are DOWNLOADING (old parallel
   *    downloads from before 1.0.68), keep the oldest as the head and
   *    demote the rest to QUEUED (progress kept) + cancel their workers.
   * 2. If a head is still active, stop — one at a time.
   * 3. Otherwise take the oldest QUEUED row, flip it to DOWNLOADING and
   *    schedule its worker.
   */
  suspend fun pump(downloadDao: DownloadDao, workManager: WorkManager) {
    pumpMutex.withLock {
      val active = downloadDao.getByStatus(DownloadStatus.DOWNLOADING.raw)
      if (active.size > 1) {
        // Old parallel world: keep the oldest head, queue the rest.
        active.drop(1).forEach { extra ->
          downloadDao.updateStatus(
            id = extra.id,
            status = DownloadStatus.QUEUED.raw,
            localFilePath = extra.localFilePath,
            errorMessage = null,
          )
          workManager.cancelUniqueWork(uniqueWorkName(extra.id))
        }
      }
      val stillActive = downloadDao.getByStatus(DownloadStatus.DOWNLOADING.raw)
      if (stillActive.isNotEmpty()) {
        // fix228 (mirror of comic fix225): a DOWNLOADING head
        // whose worker no longer exists (cancelled while the
        // process was dead, work pruned) used to stall the
        // whole queue until the downloads tab reconciled it to
        // PAUSED. If no live work backs the head and it has
        // been untouched for a minute, restart its worker; the
        // partial file is kept by the worker itself.
        val head = stillActive.first()
        val stale =
          System.currentTimeMillis() - head.updatedAtEpochMs > 60_000L
        if (stale) {
          val infos = runCatching {
            withContext(Dispatchers.IO) {
              workManager.getWorkInfosForUniqueWork(
                uniqueWorkName(head.id)
              ).get()
            }
          }.getOrDefault(emptyList())
          val hasLiveWork = infos.any {
            it.state == WorkInfo.State.RUNNING ||
              it.state == WorkInfo.State.ENQUEUED ||
              it.state == WorkInfo.State.BLOCKED
          }
          if (!hasLiveWork) scheduleWorker(workManager, head.id)
        }
        return@withLock
      }
      val next = downloadDao.getOldestByStatus(DownloadStatus.QUEUED.raw) ?: return@withLock
      downloadDao.updateStatus(
        id = next.id,
        status = DownloadStatus.DOWNLOADING.raw,
        localFilePath = next.localFilePath,
        errorMessage = null,
      )
      scheduleWorker(workManager, next.id)
    }
  }
}
