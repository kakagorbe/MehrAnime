package com.example.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.example.data.local.db.entity.DownloadItemEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {

  @Query("SELECT * FROM downloads ORDER BY updatedAtEpochMs DESC")
  fun observeAllDownloads(): Flow<List<DownloadItemEntity>>

  @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
  suspend fun getById(id: String): DownloadItemEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(item: DownloadItemEntity)

  @Query(
    "UPDATE downloads SET downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, progressPercent = :progressPercent, status = :status, localFilePath = :localFilePath, errorMessage = NULL, updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun updateProgress(
    id: String,
    downloadedBytes: Long,
    totalBytes: Long,
    progressPercent: Int,
    status: String,
    localFilePath: String?,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /**
   * 1.0.68: same as [updateProgress] but only writes while the row is
   * still DOWNLOADING. A worker that was cancelled (queue demotion,
   * pause, delete) must never resurrect a QUEUED/PAUSED row back to
   * DOWNLOADING with a late progress tick.
   */
  @Query(
    "UPDATE downloads SET downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, progressPercent = :progressPercent, status = :status, localFilePath = :localFilePath, errorMessage = NULL, updatedAtEpochMs = :updatedAt WHERE id = :id AND status = 'DOWNLOADING'"
  )
  suspend fun updateProgressIfDownloading(
    id: String,
    downloadedBytes: Long,
    totalBytes: Long,
    progressPercent: Int,
    status: String,
    localFilePath: String?,
    updatedAt: Long = System.currentTimeMillis(),
  )

  @Query(
    "UPDATE downloads SET status = :status, localFilePath = :localFilePath, errorMessage = :errorMessage, updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun updateStatus(
    id: String,
    status: String,
    localFilePath: String? = null,
    errorMessage: String? = null,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /**
   * 1.0.68: (re)joins the download queue at the tail — status QUEUED
   * and createdAtEpochMs moved to now, so queue order (oldest first)
   * puts this row last. Progress and the partial file are kept.
   */
  @Query(
    "UPDATE downloads SET status = :status, createdAtEpochMs = :queuedAt, localFilePath = :localFilePath, downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, progressPercent = :progressPercent, errorMessage = NULL, updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun requeueDownload(
    id: String,
    status: String,
    queuedAt: Long,
    localFilePath: String?,
    downloadedBytes: Long,
    totalBytes: Long,
    progressPercent: Int,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /**
   * 1.0.69: pause-all — every active or waiting row becomes PAUSED in one
   * write (progress and partial file kept). A paused head hands its turn
   * to nobody: the pump only starts QUEUED rows, and none are left.
   */
  @Query(
    "UPDATE downloads SET status = 'PAUSED', updatedAtEpochMs = :updatedAt WHERE status IN ('DOWNLOADING', 'QUEUED')"
  )
  suspend fun pauseAllDownloads(updatedAt: Long = System.currentTimeMillis())

  /**
   * 1.0.69: reorder — move the queue-order key of one row. createdAtEpochMs
   * is only the queue key (never displayed), so rewriting it is how a row
   * moves up or down in line.
   */
  @Query(
    "UPDATE downloads SET createdAtEpochMs = :createdAt, updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun updateCreatedAt(
    id: String,
    createdAt: Long,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /**
   * fix228 (mirror of comic fix225): heartbeat touch — bumps
   * updatedAtEpochMs only while the row is still DOWNLOADING,
   * so a slow resolve is never mistaken for a dead worker by
   * the stale-row checks, and a paused/queued row is never
   * resurrected by a late tick.
   */
  @Query(
    "UPDATE downloads SET updatedAtEpochMs = :updatedAt " +
      "WHERE id = :id AND status = 'DOWNLOADING'"
  )
  suspend fun touchIfDownloading(
    id: String,
    updatedAt: Long = System.currentTimeMillis(),
  )

  /**
   * fix267: swap in a freshly re-resolved link on resume
   * (expired-token recovery) without touching progress.
   */
  @Query(
    "UPDATE downloads SET streamUrl = :streamUrl, referer = :referer, " +
      "userAgent = :userAgent, subtitleUrl = :subtitleUrl, " +
      "sourceName = :sourceName, qualityLabel = :qualityLabel, " +
      "errorMessage = NULL, updatedAtEpochMs = :updatedAt WHERE id = :id"
  )
  suspend fun updateFreshLink(
    id: String,
    streamUrl: String,
    referer: String,
    userAgent: String,
    subtitleUrl: String?,
    sourceName: String,
    qualityLabel: String,
    updatedAt: Long = System.currentTimeMillis(),
  )

  @Query("DELETE FROM downloads WHERE id = :id")
  suspend fun deleteById(id: String)

  @Query("SELECT * FROM downloads ORDER BY updatedAtEpochMs DESC")
  suspend fun getAllOnce(): List<DownloadItemEntity>

  /**
   * 1.0.68 (queue): all rows in one status, oldest first (tap order).
   * The pump uses it to find the active head and to reconcile the old
   * parallel world (several DOWNLOADING rows) back to one head.
   */
  @Query("SELECT * FROM downloads WHERE status = :status ORDER BY createdAtEpochMs ASC")
  suspend fun getByStatus(status: String): List<DownloadItemEntity>

  /** 1.0.68 (queue): the next download in line (oldest QUEUED row). */
  @Query(
    "SELECT * FROM downloads WHERE status = :status ORDER BY createdAtEpochMs ASC, id ASC LIMIT 1"
  )
  suspend fun getOldestByStatus(status: String): DownloadItemEntity?

  @Transaction
  @Query("DELETE FROM downloads")
  suspend fun deleteAll()
}
