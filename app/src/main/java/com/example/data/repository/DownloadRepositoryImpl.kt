package com.example.data.repository

import android.content.Context
import android.util.Log
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.download.DownloadQueuePump
import com.example.data.download.deleteSubtitleSidecars
import com.example.data.download.exportToPublicDownloads
import com.example.data.download.readableDownloadName
import com.example.data.local.db.dao.DownloadDao
import com.example.data.local.db.entity.DownloadItemEntity
import com.example.data.remote.streaming.JsoupStreamingScraper
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.pickNearestQualityIndex
import com.example.domain.model.Anime
import com.example.domain.model.DownloadExportFailure
import com.example.domain.model.DownloadExportResult
import com.example.domain.model.DownloadItem
import com.example.domain.model.DownloadStatus
import com.example.domain.model.Episode
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.DownloadRepository
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import com.example.domain.model.repairStoredPosterUrl

class DownloadRepositoryImpl(
  private val appContext: Context,
  private val downloadDao: DownloadDao,
  // fix267: optional so other call sites keep compiling;
  // when present, a FAILED resume re-resolves a fresh link.
  private val animeRepository: AnimeRepository? = null,
) : DownloadRepository {

  private val workManager: WorkManager by lazy { WorkManager.getInstance(appContext) }

  @Volatile private var loggedUnknownStatus = false
  @Volatile private var loggedUnknownAudioType = false

  override fun observeAllDownloads(): Flow<List<DownloadItem>> =
    downloadDao.observeAllDownloads().map { list -> list.map { it.toDomain() } }

  /**
   * Enqueues a download for the given [streamLink] — i.e. exactly the
   * quality the caller picked (the link's [StreamLink.qualityLabel] is
   * stored on the row and drives the HLS variant choice in
   * [com.example.data.download.EpisodeDownloadWorker]). Callers that let the user choose a quality
   * pass the link whose label matches the choice; the default is the saved
   * playback quality (720p) — see NOTES.md for the exact call signature
   * the details screen must use.
   *
   * 1.0.2 crash fix: this must never throw. It runs on the Main dispatcher
   * from DetailsViewModel, so any exception from Room or from WorkManager
   * (e.g. WorkManager not initialized, enqueue rejected) used to propagate
   * as an uncaught crash right after tapping download. Now a failure marks
   * the row FAILED (best effort) and returns the id, so the user sees a
   * failed row with a retry instead of the app closing.
   */
  override suspend fun enqueueDownload(
    anime: Anime,
    episode: Episode,
    streamLink: StreamLink,
  ): String {
    val downloadId = "${anime.id}_ep_${episode.episodeNumber}_${streamLink.audioType.name}"
    // 1.0.2: getById must not escape — enqueueDownload never throws, so a
    // Room failure here degrades to "no existing row" (fresh download) and
    // the upsert below (inside try) still reports failures as FAILED.
    val existing = runCatching { downloadDao.getById(downloadId) }.getOrNull()
    val now = System.currentTimeMillis()

    // Never re-enqueue/resume a completed download into the same file: if
    // the finished file is still there, this is a no-op.
    if (existing != null && existing.status == DownloadStatus.COMPLETED.raw) {
      val finishedFile = existing.localFilePath?.let(::File)
      if (finishedFile != null && finishedFile.exists()) return downloadId
      // Completed row but the file is gone: fall through to a fresh
      // re-download with reset progress (handled below).
    }

    // A different stream URL means the old partial file (and its HLS resume
    // meta) belongs to another playlist: delete it and restart at 0 instead
    // of appending new segments onto foreign bytes.
    val streamChanged = existing != null && existing.streamUrl != streamLink.url
    if (streamChanged) {
      existing?.localFilePath?.let { deleteFileAndMeta(File(it)) }
    }
    val existingFileMissing =
      existing?.localFilePath?.let { !File(it).exists() } ?: true
    if (existingFileMissing) {
      // Stale progress with no file on disk (e.g. the file was deleted
      // outside the app): drop the orphaned resume meta and restart at 0.
      existing?.localFilePath?.let { path ->
        val oldFile = File(path)
        val segMeta = oldFile.parentFile?.let { parent -> File(parent, "${oldFile.name}.seg") }
        if (segMeta != null && segMeta.exists()) segMeta.delete()
      }
    }
    val keepProgress = existing != null && !streamChanged && !existingFileMissing

    val entity =
      DownloadItemEntity(
        id = downloadId,
        animeId = anime.id,
        animeTitle = anime.displayTitle,
        // fix230: store the repaired host; alternates back a dead cover.
        coverImageUrl =
          repairStoredPosterUrl(anime.coverImageUrl)
            ?: anime.posterAlternates.firstNotNullOfOrNull {
              repairStoredPosterUrl(it)
            },
        episodeNumber = episode.episodeNumber,
        episodeTitle = episode.title,
        qualityLabel = streamLink.qualityLabel,
        audioType = streamLink.audioType.name,
        sourceName = streamLink.source.persianName,
        streamUrl = streamLink.url,
        referer = streamLink.headers["Referer"].orEmpty(),
        userAgent =
          streamLink.headers["User-Agent"].orEmpty().ifBlank {
            JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT
          },
        // 1.0.70: a separate subtitle file for this episode, when the
        // source serves one (Filmjoo / AniVault) — the worker downloads
        // it to the sidecar path next to the video. Null for the
        // sources whose subtitles are embedded or burned in.
        subtitleUrl = streamLink.subtitleUrl,
        localFilePath = if (keepProgress) existing?.localFilePath else null,
        downloadedBytes = if (keepProgress) existing?.downloadedBytes ?: 0L else 0L,
        totalBytes = if (keepProgress) existing?.totalBytes ?: 0L else 0L,
        progressPercent = if (keepProgress) existing?.progressPercent ?: 0 else 0,
        // 1.0.68 (queue): a fresh tap joins the queue; only the pump
        // starts workers. An already-active head that is re-tapped keeps
        // its DOWNLOADING status (its worker is revived below if dead).
        status =
          if (existing?.status == DownloadStatus.DOWNLOADING.raw) DownloadStatus.DOWNLOADING.raw
          else DownloadStatus.QUEUED.raw,
        errorMessage = null,
        createdAtEpochMs = existing?.createdAtEpochMs ?: now,
        updatedAtEpochMs = now,
      )
    try {
      downloadDao.upsert(entity)
      if (entity.status == DownloadStatus.DOWNLOADING.raw) {
        // Head re-tapped: revive its worker if it died (KEEP no-ops
        // while it is still running).
        DownloadQueuePump.scheduleWorker(workManager, downloadId)
      }
    } catch (e: Exception) {
      Log.w("DownloadRepository", "Failed to enqueue download $downloadId", e)
      runCatching {
        downloadDao.updateStatus(
          id = downloadId,
          status = DownloadStatus.FAILED.raw,
          localFilePath = null,
          errorMessage = e.localizedMessage,
        )
      }
      // 1.0.68: a failed enqueue must not stall the queue — if this row
      // was the head, the next waiting download gets its turn.
      runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
      return downloadId
    }
    if (entity.status == DownloadStatus.QUEUED.raw) {
      runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
    }
    return downloadId
  }

  override suspend fun pauseDownload(downloadId: String) {
    val existing = downloadDao.getById(downloadId) ?: return
    downloadDao.updateStatus(
      id = downloadId,
      status = DownloadStatus.PAUSED.raw,
      localFilePath = existing.localFilePath,
      errorMessage = null,
    )
    workManager.cancelUniqueWork(DownloadQueuePump.uniqueWorkName(downloadId))
    // 1.0.68: pausing the head hands the turn to the next queued download.
    runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
  }

  override suspend fun resumeDownload(downloadId: String) {
    val existing = downloadDao.getById(downloadId) ?: return
    val now = System.currentTimeMillis()
    if (existing.status == DownloadStatus.COMPLETED.raw) {
      // Completed: only resume when the finished file is actually gone (then
      // this is a fresh re-download); if the file exists, do nothing.
      val finishedFile = existing.localFilePath?.let(::File)
      if (finishedFile != null && finishedFile.exists()) return
      // 1.0.68: a fresh re-download joins the queue at the tail.
      downloadDao.requeueDownload(
        id = downloadId,
        status = DownloadStatus.QUEUED.raw,
        queuedAt = now,
        localFilePath = null,
        downloadedBytes = 0L,
        totalBytes = 0L,
        progressPercent = 0,
      )
      runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
      return
    }
    // 1.0.68: an active head or a row already waiting needs no resume.
    if (
      existing.status == DownloadStatus.DOWNLOADING.raw ||
        existing.status == DownloadStatus.QUEUED.raw
    ) {
      return
    }
    // fix267: a FAILED (typically expired-token) resume first
    // re-resolves a FRESH link for the same episode/quality;
    // the partial file is kept when the quality matches, and
    // the old link remains the fallback when resolve fails.
    var keepBytes = existing.downloadedBytes
    var keepTotal = existing.totalBytes
    var keepPercent = existing.progressPercent
    var keepPath = existing.localFilePath
    if (existing.status == DownloadStatus.FAILED.raw) {
      val fresh = runCatching { freshLinkFor(existing) }.getOrNull()
      if (fresh != null) {
        val sameQuality =
          fresh.qualityLabel.equals(existing.qualityLabel, ignoreCase = true)
        downloadDao.updateFreshLink(
          id = downloadId,
          streamUrl = fresh.url,
          referer = fresh.headers["Referer"].orEmpty(),
          userAgent = fresh.headers["User-Agent"].orEmpty().ifBlank {
            JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT
          },
          subtitleUrl = fresh.subtitleUrl,
          sourceName = fresh.source.persianName,
          qualityLabel = fresh.qualityLabel,
        )
        if (!sameQuality) {
          // Different encode: never splice — restart clean.
          existing.localFilePath?.let { deleteFileAndMeta(File(it)) }
          keepBytes = 0L
          keepTotal = 0L
          keepPercent = 0
          keepPath = null
        }
      }
    }
    // 1.0.68: resume joins the queue at the tail (never jumps the line);
    // only the pump starts the worker when its turn comes. Progress and
    // the partial file are kept, so the resume is lossless.
    downloadDao.requeueDownload(
      id = downloadId,
      status = DownloadStatus.QUEUED.raw,
      queuedAt = now,
      localFilePath = keepPath,
      downloadedBytes = keepBytes,
      totalBytes = keepTotal,
      progressPercent = keepPercent,
    )
    runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
  }

  /**
   * fix267: fresh downloadable link for a failed row — next
   * downloadable source included, nearest quality rule.
   */
  private suspend fun freshLinkFor(
    existing: DownloadItemEntity,
  ): StreamLink? {
    val repo = animeRepository ?: return null
    val anime = (repo.getAnimeDetails(existing.animeId)
      as? NetworkResult.Success)?.data ?: return null
    val audioType = runCatching {
      StreamAudioType.valueOf(existing.audioType)
    }.getOrDefault(StreamAudioType.PERSIAN_SUB)
    val excluded = mutableSetOf<StreamingSource>()
    repeat(4) {
      val result = repo.resolveEpisodeStreams(
        anime = anime,
        episodeNumber = existing.episodeNumber,
        audioType = audioType,
        excludedSources = excluded,
      )
      val data = (result as? NetworkResult.Success)?.data ?: return null
      val downloadable = data.links.filter { link ->
        link.isDirectHlsOrVideo &&
          link.source != StreamingSource.HSTREAM &&
          link.source != StreamingSource.OPPAISTREAM &&
          !(link.downloadUrl ?: link.url)
            .substringBefore('?').endsWith(".mpd", ignoreCase = true)
      }
      val chosen = downloadable.getOrNull(
        pickNearestQualityIndex(
          downloadable.map { it.qualityLabel },
          existing.qualityLabel,
        ),
      )
      if (chosen != null) {
        return chosen.downloadUrl?.takeIf { it.isNotBlank() }
          ?.let { chosen.copy(url = it) } ?: chosen
      }
      if (!excluded.add(data.activeSource)) return null
    }
    return null
  }

  override suspend fun deleteDownload(downloadId: String) {
    // cancelUniqueWork is async: wait until no worker for this download is
    // RUNNING/ENQUEUED anymore before deleting anything, otherwise the
    // worker could recreate the file (and the row) after we deleted it.
    // If the worker does not go quiet in time, keep the row untouched.
    if (!awaitWorkerQuiescence(downloadId)) return
    val existing = downloadDao.getById(downloadId)
    val path = existing?.localFilePath
    if (path != null) {
      val file = File(path)
      if (file.exists() && !file.delete()) {
        // File delete failed: keep the row so the entry (and its file) is
        // not lost silently.
        return
      }
      val segMeta = file.parentFile?.let { File(it, "${file.name}.seg") }
      if (segMeta != null && segMeta.exists()) segMeta.delete()
      // 1.0.70: no orphan subtitle — the sidecar goes with its video.
      deleteSubtitleSidecars(file)
    }
    downloadDao.deleteById(downloadId)
    // 1.0.68: deleting the head hands the turn to the next queued download.
    runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
  }

  override suspend fun clearAllDownloads() {
    val allItems = downloadDao.getAllOnce()
    allItems.forEach { item ->
      workManager.cancelUniqueWork(DownloadQueuePump.uniqueWorkName(item.id))
      item.localFilePath?.let { path ->
        deleteFileAndMeta(File(path))
      }
    }
    val downloadsDir = File(appContext.filesDir, "downloads")
    if (downloadsDir.exists() && downloadsDir.isDirectory) {
      // Recursive: stale subdirectories (if any) must go too, not just
      // top-level files.
      downloadsDir.listFiles()?.forEach { it.deleteRecursively() }
    }
    downloadDao.deleteAll()
  }

  /**
   * 1.0.69: pause-all — active + waiting rows become PAUSED in one write
   * (progress and partial files kept), their workers cancelled. No pump:
   * nothing is QUEUED anymore, so nobody gets a turn.
   */
  override suspend fun pauseAllDownloads() {
    val ids =
      (downloadDao.getByStatus(DownloadStatus.DOWNLOADING.raw) +
          downloadDao.getByStatus(DownloadStatus.QUEUED.raw))
        .map { it.id }
    if (ids.isEmpty()) return
    downloadDao.pauseAllDownloads()
    ids.forEach { workManager.cancelUniqueWork(DownloadQueuePump.uniqueWorkName(it)) }
  }

  /**
   * 1.0.69: resume-all — every PAUSED row returns to the queue in its
   * previous relative order (the old head first, then the waiters in
   * order), appended after any rows already waiting. Only the pump starts
   * a worker, when the first one's turn comes.
   */
  override suspend fun resumeAllDownloads() {
    val paused = downloadDao.getByStatus(DownloadStatus.PAUSED.raw)
    if (paused.isEmpty()) return
    val now = System.currentTimeMillis()
    paused.forEachIndexed { index, row ->
      downloadDao.requeueDownload(
        id = row.id,
        status = DownloadStatus.QUEUED.raw,
        queuedAt = now + index,
        localFilePath = row.localFilePath,
        downloadedBytes = row.downloadedBytes,
        totalBytes = row.totalBytes,
        progressPercent = row.progressPercent,
      )
    }
    runCatching { DownloadQueuePump.pump(downloadDao, workManager) }
  }

  /**
   * 1.0.69: delete-completed — only COMPLETED rows (and their files) go.
   * Active, queued and paused downloads are untouched.
   */
  override suspend fun deleteCompletedDownloads() {
    val completed = downloadDao.getByStatus(DownloadStatus.COMPLETED.raw)
    completed.forEach { item ->
      workManager.cancelUniqueWork(DownloadQueuePump.uniqueWorkName(item.id))
      item.localFilePath?.let { deleteFileAndMeta(File(it)) }
      downloadDao.deleteById(item.id)
    }
  }

  /**
   * 1.0.69 (sample 3): reorder — every selected QUEUED row moves one
   * place up or down together, keeping their relative order. The work
   * happens on a mutable copy of the list in queue order; each swap
   * exchanges the two rows' PLACES in the list AND their queue-order
   * keys in the database (createdAtEpochMs) — the list must really
   * reorder, or a selected row below a just-moved one would still see
   * the moved row above it and the block would split. A selected row
   * only swaps with the unselected row directly above/below it, so a
   * block of selected rows moves as one and can never jump over the
   * active head. Same-millisecond ties (two taps in one ms) get a 1ms
   * nudge so the swap is real (fix169 rule). Rows outside the lists
   * (DOWNLOADING head, FAILED, COMPLETED) and ids that are in neither
   * list are ignored.
   * 1.0.69d: PAUSED rows move too, inside the paused list — the two
   * lists are processed separately, so a mixed selection moves in
   * each list on its own. Reordering paused rows sets the order
   * resume-all brings them back in (resumeAll requeues in
   * createdAtEpochMs order), which is the visible payoff.
   */
  override suspend fun moveSelectedDownloads(ids: Set<String>, moveUp: Boolean) {
    if (ids.isEmpty()) return
    // One list at a time: the queued rows, then the paused rows. Each
    // list moves as its own block; a row never crosses lists.
    suspend fun moveWithinList(rows: List<DownloadItemEntity>) {
      if (rows.size < 2) return
      val selected = ids.intersect(rows.map { it.id }.toSet())
      if (selected.isEmpty()) return
      // Working copy of this list's order: (id, current queue key).
      val order = rows.map { it.id to it.createdAtEpochMs }.toMutableList()
      // Swap the selected row at [moving] with its neighbour at [other]:
      // the two rows exchange PLACES in the working list and exchange
      // their queue keys in the database (1ms nudge when the two keys
      // are tied). Suspend: it writes to the DAO.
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
        // Top to bottom: a row that just moved up sits above the scan
        // and is never processed twice.
        for (i in order.indices) {
          if (order[i].first in selected && i > 0 && order[i - 1].first !in selected) {
            swapWithNeighbour(moving = i, other = i - 1)
          }
        }
      } else {
        // Bottom to top, symmetric.
        for (i in order.indices.reversed()) {
          if (order[i].first in selected && i < order.size - 1 && order[i + 1].first !in selected) {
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
    runCatching {
      val downloadsDir = File(appContext.filesDir, "downloads")
      if (!downloadsDir.exists() || !downloadsDir.isDirectory) return@runCatching 0L
      // Count only real media files that a download row actually references:
      // ".seg" HLS resume meta files and orphaned files (no DB row) are not
      // downloaded media and must not inflate the total.
      val knownPaths = downloadDao.getAllOnce().mapNotNull { it.localFilePath }.toSet()
      downloadsDir.listFiles()?.sumOf { file ->
        if (file.isFile && !file.name.endsWith(".seg") && file.absolutePath in knownPaths) {
          file.length()
        } else {
          0L
        }
      } ?: 0L
    }.getOrDefault(0L)

  /**
   * 1.0.18: "Save to phone" — copies a completed download's file to the
   * public Downloads folder. Only COMPLETED rows with a file still on
   * disk qualify; anything else reports SOURCE_MISSING and the screen
   * shows a short reason instead of pretending it worked. No active
   * worker can be writing this file: a COMPLETED row has no worker (a
   * re-download flips the row to DOWNLOADING first).
   */
  override suspend fun exportDownload(downloadId: String): DownloadExportResult =
    withContext(Dispatchers.IO) {
      val existing = runCatching { downloadDao.getById(downloadId) }.getOrNull()
        ?: return@withContext DownloadExportResult.Failed(DownloadExportFailure.SOURCE_MISSING)
      if (existing.status != DownloadStatus.COMPLETED.raw) {
        return@withContext DownloadExportResult.Failed(DownloadExportFailure.SOURCE_MISSING)
      }
      val file =
        existing.localFilePath?.let(::File)?.takeIf { it.exists() && it.isFile }
          ?: return@withContext DownloadExportResult.Failed(DownloadExportFailure.SOURCE_MISSING)
      // 1.0.32: the public copy gets a readable name (title + episode +
      // quality) in Download/MehrAnime — the private file keeps its
      // own name, so resume still finds it.
      exportToPublicDownloads(
        appContext,
        file,
        readableDownloadName(
          animeTitle = existing.animeTitle,
          episodeNumber = existing.episodeNumber,
          qualityLabel = existing.qualityLabel,
          extension = file.extension,
        ),
      )
    }

  /**
   * Cancels the unique work for [downloadId] and waits (up to ~5s) until no
   * worker for it is RUNNING or ENQUEUED anymore. Returns false when the
   * worker does not go quiet in time (or cannot be observed) — the caller
   * must then leave the row alone.
   */
  private suspend fun awaitWorkerQuiescence(
    downloadId: String,
    timeoutMs: Long = 5_000L,
  ): Boolean {
    val name = DownloadQueuePump.uniqueWorkName(downloadId)
    workManager.cancelUniqueWork(name)
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      val infos =
        try {
          withContext(Dispatchers.IO) {
            workManager.getWorkInfosForUniqueWork(name).get()
          }
        } catch (e: Exception) {
          return false
        }
      val stillActive =
        infos.any {
          it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
        }
      if (!stillActive) return true
      delay(200L)
    }
    return false
  }

  private fun deleteFileAndMeta(file: File) {
    if (file.exists()) file.delete()
    val segMeta = file.parentFile?.let { File(it, "${file.name}.seg") }
    if (segMeta != null && segMeta.exists()) segMeta.delete()
    // 1.0.70: no orphan subtitle — the sidecar goes with its video.
    deleteSubtitleSidecars(file)
  }

  private fun DownloadItemEntity.toDomain(): DownloadItem =
    DownloadItem(
      id = id,
      animeId = animeId,
      animeTitle = animeTitle,
      // fix230: heal stored Bolbol poster hosts on read.
      coverImageUrl = repairStoredPosterUrl(coverImageUrl),
      episodeNumber = episodeNumber,
      episodeTitle = episodeTitle,
      qualityLabel = qualityLabel,
      audioType =
        runCatching { StreamAudioType.valueOf(audioType) }.getOrElse {
          logUnknownAudioTypeOnce(audioType)
          StreamAudioType.RAW
        },
      sourceName = sourceName,
      streamUrl = streamUrl,
      referer = referer,
      userAgent = userAgent,
      localFilePath = localFilePath,
      downloadedBytes = downloadedBytes,
      totalBytes = totalBytes,
      progressPercent = progressPercent,
      // NOTE: DownloadStatus.fromRaw lives in the (unowned) domain model and
      // still defaults unknown values to PAUSED; the mapping here applies the
      // corrected default instead: an unknown stored status is FAILED, never
      // silently "paused".
      status =
        DownloadStatus.entries.firstOrNull { it.raw.equals(status, ignoreCase = true) }
          ?: run {
            logUnknownStatusOnce(status)
            DownloadStatus.FAILED
          },
      errorMessage = errorMessage,
      createdAtEpochMs = createdAtEpochMs,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  private fun logUnknownStatusOnce(raw: String) {
    if (!loggedUnknownStatus) {
      loggedUnknownStatus = true
      Log.w("DownloadRepository", "Unknown DownloadStatus raw value \"$raw\"; treating as FAILED")
    }
  }

  private fun logUnknownAudioTypeOnce(raw: String) {
    if (!loggedUnknownAudioType) {
      loggedUnknownAudioType = true
      Log.w("DownloadRepository", "Unknown StreamAudioType raw value \"$raw\"; treating as RAW")
    }
  }
}
