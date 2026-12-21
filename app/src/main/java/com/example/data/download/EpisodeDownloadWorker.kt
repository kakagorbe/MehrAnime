package com.example.data.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.R
import com.example.data.local.SettingsDataStoreRepository
import com.example.data.local.db.MehrAnimeDatabase
import com.example.data.remote.common.AdultHosts
import com.example.data.remote.common.AdultProxyBackup
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkModule
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.JsoupStreamingScraper
import com.example.domain.model.DownloadExportResult
import com.example.domain.model.DownloadLocation
import com.example.domain.model.DownloadStatus
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class EpisodeDownloadWorker(
  appContext: Context,
  workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

  private val downloadDao = MehrAnimeDatabase.getInstance(appContext).downloadDao()
  // 1.0.4: the streaming client, NOT the AniList client. The AniList
  // client paces every request through AniListRateLimitInterceptor (667 ms
  // minimum interval, up to 120 s sleep on a 429) — correct for AniList,
  // fatal for a download: an HLS episode has hundreds of segment fetches,
  // each of which would be paced, so downloads crawled. The streaming
  // client has no interceptor. Two timeouts are kept from the old setup:
  // readTimeout 90s (a slow segment fetch that is still making progress
  // must not die), and a call timeout of 300s (was 0 = disabled in 1.0.4,
  // so a trickling connection that never went 90s without a byte could
  // stall a fetch forever). 300s still lets a large segment finish on a
  // slow connection, but bounds every fetch — and cancellation no longer
  // depends on the timeout at all: fetchText/fetchBytes/downloadDirectVideo
  // now run through fetchTextCancellable/executeCancellable, so stopping
  // (pause/delete) cancels the in-flight call immediately, and the
  // isStopped checks in the download loops still guard the body reads.
  // fix257: that 300s cap stays for HLS playlists/segments only. A
  // direct file can legitimately take far longer than 5 minutes on a
  // slow leg, so the direct lane below drops the call cap entirely
  // (0 = disabled, like the player) and relies on the 90s read
  // timeout to kill a truly stalled connection. Both lanes are
  // newBuilder() copies of the streaming client, so the adult
  // worker/proxy routing is inherited unchanged on each.
  private val okHttpClient: OkHttpClient =
    NetworkModule.provideStreamingOkHttpClient()
      .newBuilder()
      .readTimeout(90, TimeUnit.SECONDS)
      .callTimeout(300, TimeUnit.SECONDS)
      .build()
  private val directOkHttpClient: OkHttpClient =
    okHttpClient.newBuilder()
      .readTimeout(90, TimeUnit.SECONDS)
      .callTimeout(0, TimeUnit.SECONDS)
      .build()

  override suspend fun doWork(): Result =
    withContext(Dispatchers.IO) {
      val downloadId = inputData.getString(KEY_DOWNLOAD_ID) ?: return@withContext Result.failure()
      val entity = downloadDao.getById(downloadId) ?: return@withContext Result.failure()

      // Guard against stale or replayed runs: never (re)download a row that
      // is already PAUSED (user paused it, or a previous attempt stopped),
      // COMPLETED, or QUEUED (waiting for its turn — only the queue pump
      // starts it). Without this, a WorkManager retry after a pause would
      // silently resume the download the user just paused, and a retried
      // run could download a queued row out of turn.
      if (
        entity.status == DownloadStatus.PAUSED.raw ||
          entity.status == DownloadStatus.COMPLETED.raw ||
          entity.status == DownloadStatus.QUEUED.raw
      ) {
        return@withContext Result.success()
      }

      // 1.0.41: adult downloads resume across restarts, when the
      // in-memory host registry is empty — re-register this download's
      // host first so its bytes go through the adult worker. Gated on
      // the title kind (Hanime / sex-video): normal downloads never
      // land here.
      val downloadKind = SourceIds.kindOf(entity.animeId)
      val isAdultDownload =
        downloadKind == SourceIds.SourceKind.HANIME ||
          downloadKind == SourceIds.SourceKind.HENTAI_FALLBACK ||
          downloadKind == SourceIds.SourceKind.ANIMATION ||
          downloadKind == SourceIds.SourceKind.SEXVIDEO
      // fix228: adult downloads never carry their title into a
      // notification (lock screen included) — same rule as the
      // comic worker (fix227). Only a generic title + percent.
      val notifAnimeTitle =
        if (isAdultDownload) {
          applicationContext.getString(R.string.downloads_title)
        } else {
          entity.animeTitle
        }
      val notifEpisodeTitle =
        if (isAdultDownload) "" else entity.episodeTitle
      if (downloadKind == SourceIds.SourceKind.HANIME ||
          downloadKind == SourceIds.SourceKind.HENTAI_FALLBACK ||
          downloadKind == SourceIds.SourceKind.ANIMATION ||
          downloadKind == SourceIds.SourceKind.SEXVIDEO
      ) {
        // Cold process (no MainShell): load the proxy-backup
        // cache and honour the saved private-proxy address before
        // any byte is fetched.
        AdultProxyBackup.init(applicationContext)
        runCatching {
          val saved =
            SettingsDataStoreRepository(applicationContext).settingsFlow.first()
          AdultProxyBackup.updateAddress(saved.adultProxyAddress)
        }
        AdultHosts.rememberStreamHost(entity.streamUrl)
      }

      val downloadsDir = File(applicationContext.filesDir, "downloads").apply { mkdirs() }
      val isHls = entity.streamUrl.contains(".m3u8", ignoreCase = true)
      val userAgent =
        entity.userAgent.ifBlank { JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT }
      var targetFile: File? = null

      // fix228 (mirror of comic fix225): heartbeat so a slow
      // resolve or segment fetch is never mistaken for a dead
      // worker by the stale-row checks.
      val heartbeat = launch {
        while (isActive) {
          delay(20_000L)
          runCatching { downloadDao.touchIfDownloading(downloadId) }
        }
      }
      try {
        // 1.0.25: fail fast on DASH manifests. The worker downloads
        // direct files and HLS only — a `.mpd` URL used to fall through
        // to downloadDirectVideo, which saved the XML manifest itself
        // as a "completed" .mp4. No DASH link should ever reach here
        // (DetailsViewModel filters them out of the menu, the in-app
        // download and ADM), but if one does — an old queued row, a
        // future caller — it must fail loudly with a clean message,
        // never a fake completed file. The message is the existing
        // "no direct link" string: there is no downloadable file for
        // this episode, and playback is still available.
        if (
          entity.streamUrl.substringBefore('?').substringBefore('#')
            .endsWith(".mpd", ignoreCase = true)
        ) {
          throw IllegalStateException(
            applicationContext.getString(R.string.downloads_no_direct_link_msg)
          )
        }
        // For a fresh HLS download, resolve the media playlist first: the
        // presence of an #EXT-X-MAP init segment decides the container
        // (fMP4 -> .mp4, plain TS segments -> .ts). A resumed download keeps
        // its existing file and extension.
        val hlsMedia =
          if (isHls && entity.localFilePath == null) {
            resolveMediaPlaylist(
              playlistUrl = entity.streamUrl,
              referer = entity.referer,
              userAgent = userAgent,
              qualityLabel = entity.qualityLabel,
            )
          } else {
            null
          }
        val extension =
          if (!isHls) {
            "mp4"
          } else if (hlsMedia != null && hasInitSegment(hlsMedia.second)) {
            "mp4"
          } else {
            "ts"
          }
        val target =
          entity.localFilePath?.let(::File)
            ?: File(downloadsDir, "${downloadId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.$extension")
        targetFile = target

        trySetForeground(downloadId, notifAnimeTitle, notifEpisodeTitle)

        downloadDao.updateProgressIfDownloading(
          id = downloadId,
          downloadedBytes = entity.downloadedBytes,
          totalBytes = entity.totalBytes,
          progressPercent = entity.progressPercent,
          status = DownloadStatus.DOWNLOADING.raw,
          localFilePath = target.absolutePath,
        )

        if (isHls) {
          val (mediaPlaylistUrl, mediaText) =
            hlsMedia
              ?: resolveMediaPlaylist(
                playlistUrl = entity.streamUrl,
                referer = entity.referer,
                userAgent = userAgent,
                qualityLabel = entity.qualityLabel,
              )
          downloadHlsStream(
            downloadId = downloadId,
            mediaPlaylistUrl = mediaPlaylistUrl,
            mediaText = mediaText,
            referer = entity.referer,
            userAgent = userAgent,
            outputFile = target,
            metaFile = File(downloadsDir, "${target.name}.seg"),
            animeTitle = notifAnimeTitle,
            episodeTitle = notifEpisodeTitle,
          )
        } else {
          downloadDirectVideo(
            downloadId = downloadId,
            videoUrl = entity.streamUrl,
            referer = entity.referer,
            userAgent = userAgent,
            outputFile = target,
            animeTitle = notifAnimeTitle,
            episodeTitle = notifEpisodeTitle,
          )
        }

        // 1.0.16: the finished file keeps its true container. A direct
        // download was always named ".mp4", but Filmjoo and animex serve
        // mkv bytes — an mkv wearing a .mp4 name hides its embedded
        // subtitle and audio tracks from players that key off the
        // extension (MX Player). Sniff the real container from the
        // file's own magic bytes and rename when the extension lies; a
        // failed rename never fails the download. HLS outputs keep the
        // container the playlist analysis already chose (fMP4 -> .mp4,
        // TS -> .ts), so they are left alone.
        var finalFile = target
        if (!isHls) {
          val container = detectContainerOf(target)
          if (container != null && target.extension.lowercase() != container.extension) {
            val renamed =
              File(target.parentFile, "${target.nameWithoutExtension}.${container.extension}")
            if (target.renameTo(renamed)) finalFile = renamed
          }
        }
        // 1.0.70: Persian subtitle sidecar — a downloaded animex .mkv
        // may carry dozens of embedded subtitle tracks, all titled
        // "Animex", and MX Player cannot tell which one is Persian.
        // Extract the Persian track (when the file has one) to
        // "<stem>.srt" next to the video, so the external player
        // attaches it by name. When the file has no Persian track but
        // the download carries a separate subtitle URL (Filmjoo,
        // AniVault), that file is downloaded to the same sidecar path
        // instead. HLS outputs are skipped for extraction (their
        // subtitles live inside the segments). Any failure here only
        // logs — a finished download never fails over its subtitle.
        // Downloads finished before 1.0.70 get their sidecar lazily,
        // on first external play / share / publish, instead.
        var sidecarCreated = false
        if (!isHls) {
          sidecarCreated =
            runCatching { extractPersianSidecar(finalFile) }
              .onFailure { e ->
                Log.w("EpisodeDownloadWorker", "Persian sidecar extraction failed", e)
              }.getOrNull() != null
        }
        if (!sidecarCreated && !entity.subtitleUrl.isNullOrBlank()) {
          runCatching {
            downloadSeparateSubtitle(
              subtitleUrl = entity.subtitleUrl,
              videoFile = finalFile,
              isAdult = downloadKind == SourceIds.SourceKind.HANIME ||
                downloadKind == SourceIds.SourceKind.HENTAI_FALLBACK ||
                downloadKind == SourceIds.SourceKind.ANIMATION ||
                downloadKind == SourceIds.SourceKind.SEXVIDEO,
              referer = entity.referer,
              userAgent = userAgent,
            )
          }.onFailure { e ->
            Log.w("EpisodeDownloadWorker", "Separate subtitle download failed", e)
          }
        }
        // 1.0.16: the REAL quality of the finished file, probed from the
        // file itself (never guessed from the URL or the source label).
        // Only overwrites the stored label when the probe knows better;
        // a failed probe keeps the source-reported label. HLS outputs
        // keep their source label (the probe runs on direct files only).
        val probedLabel = if (isHls) null else probeVideoQualityLabel(finalFile)
        val finalSize = finalFile.length().coerceAtLeast(1L)
        downloadDao.upsert(
          entity.copy(
            qualityLabel = probedLabel?.takeIf { it != entity.qualityLabel }
              ?: entity.qualityLabel,
            localFilePath = finalFile.absolutePath,
            downloadedBytes = finalSize,
            totalBytes = finalSize,
            progressPercent = 100,
            status = DownloadStatus.COMPLETED.raw,
            updatedAtEpochMs = System.currentTimeMillis(),
          )
        )
        // 1.0.18: publish the finished file to the location the user picked
        // in Settings (public Downloads / custom folder). The download
        // itself always lands in private storage; this is a byte copy of
        // the finished file. Any failure keeps the private file and the
        // COMPLETED row — never fail a finished download.
        // 1.0.32: the published copy gets the readable name (same
        // name the "Save to phone" button uses); the probed quality
        // is the one that goes in it, like the stored row.
        publishFinishedDownloadIfNeeded(
          finalFile,
          readableDownloadName(
            animeTitle = entity.animeTitle,
            episodeNumber = entity.episodeNumber,
            qualityLabel =
              probedLabel?.takeIf { it != entity.qualityLabel } ?: entity.qualityLabel,
            extension = finalFile.extension,
          ),
        )
        showCompletedNotification(notifAnimeTitle, notifEpisodeTitle, downloadId.hashCode())
        // 1.0.68: the queue moves on — the next waiting download starts.
        runCatching {
          DownloadQueuePump.pump(downloadDao, WorkManager.getInstance(applicationContext))
        }
        Result.success()
      } catch (cancelled: CancellationException) {
        cancelProgressNotification(downloadId)
        // Worker cancelled due to Pause or Delete; leave existing
        // status intact unless still DOWNLOADING.
        // fix228 (mirror of comic fix225): the whole handler runs
        // NonCancellable — Room suspend calls in a cancelled
        // scope throw immediately, which used to leave the row
        // DOWNLOADING with no worker.
        withContext(NonCancellable) {
          val latest = downloadDao.getById(downloadId)
          if (latest != null && latest.status == DownloadStatus.DOWNLOADING.raw) {
            downloadDao.updateStatus(
              id = downloadId,
              status = DownloadStatus.PAUSED.raw,
              localFilePath = targetFile?.absolutePath,
              errorMessage = null,
            )
            // 1.0.68: the worker itself paused the head (e.g. the
            // system stopped it) — the next queued download gets
            // its turn. A user pause is pumped by the repository
            // instead: there the row is already PAUSED, so this
            // branch does not run.
            runCatching {
              DownloadQueuePump.pump(
                downloadDao,
                WorkManager.getInstance(applicationContext),
              )
            }
          }
        }
        throw cancelled
      } catch (e: Exception) {
        cancelProgressNotification(downloadId)
        if (isStopped) {
          val latest = downloadDao.getById(downloadId)
          if (latest != null && latest.status == DownloadStatus.DOWNLOADING.raw) {
            downloadDao.updateStatus(
              id = downloadId,
              status = DownloadStatus.PAUSED.raw,
              localFilePath = targetFile?.absolutePath,
              errorMessage = null,
            )
            // 1.0.68: same as the CancellationException branch above.
            runCatching {
              withContext(NonCancellable) {
                DownloadQueuePump.pump(downloadDao, WorkManager.getInstance(applicationContext))
              }
            }
          }
          // Stopped (not failed): ask WorkManager to retry with backoff
          // instead of reporting success, so an interrupted download is not
          // silently marked done. The PAUSED guard at the top of doWork()
          // keeps a retry after a user pause from re-downloading.
          return@withContext Result.retry()
        }
        // fix257: a transient failure (network drop, timeout,
        // 408/429/5xx, truncated body) is not a failed download:
        // the row stays DOWNLOADING (queue head, partial file
        // kept) and WorkManager retries with its exponential
        // backoff, up to MAX_TRANSIENT_ATTEMPTS attempts in
        // total. No queue pump here — the head has not given up
        // its turn, so the one-at-a-time queue is preserved.
        // Permanent failures (403/404 and other 4xx, encrypted
        // HLS, DASH, empty playlist/body) fall through to FAILED.
        if (isTransientFailure(e) &&
          runAttemptCount < MAX_TRANSIENT_ATTEMPTS - 1
        ) {
          val latest = downloadDao.getById(downloadId)
          if (latest != null &&
            latest.status == DownloadStatus.DOWNLOADING.raw
          ) {
            // Fresh timestamp for the stale-row checks while
            // the backoff runs (the work itself stays ENQUEUED,
            // so the pump sees live work and does not replace it).
            runCatching { downloadDao.touchIfDownloading(downloadId) }
            return@withContext Result.retry()
          }
          // Row was paused/deleted/re-queued under us: not ours
          // to retry or fail any more.
          return@withContext Result.success()
        }
        downloadDao.updateStatus(
          id = downloadId,
          status = DownloadStatus.FAILED.raw,
          localFilePath = targetFile?.absolutePath,
          // fix267: categorized Persian message, never a raw
          // exception string on the row.
          errorMessage = categorizedDownloadError(e),
        )
        // 1.0.68: a failed head hands the turn to the next queued download.
        runCatching {
          DownloadQueuePump.pump(downloadDao, WorkManager.getInstance(applicationContext))
        }
        Result.failure()
      } finally {
        heartbeat.cancel()
      }
    }

  private suspend fun downloadDirectVideo(
    downloadId: String,
    videoUrl: String,
    referer: String,
    userAgent: String,
    outputFile: File,
    animeTitle: String,
    episodeTitle: String,
  ) {
    var startOffset = if (outputFile.exists()) outputFile.length().coerceAtLeast(0L) else 0L
    var retriedAfter416 = false
    var retriedAfterRangeMismatch = false

    // HTTP 416 (Range Not Satisfiable) means the saved offset is no longer
    // valid for this URL: delete the partial file and retry once from byte 0
    // without a Range header, instead of failing or appending garbage.
    while (true) {
      var retryFromZero = false
      val requestBuilder =
        Request.Builder()
          .url(videoUrl)
          .header("User-Agent", userAgent)
          .apply {
            if (referer.isNotBlank()) header("Referer", referer)
            if (startOffset > 0L) header("Range", "bytes=$startOffset-")
          }

      // 1.0.6: cancellable execution — stopping the download (pause /
      // delete) cancels the in-flight call instead of waiting for the
      // read/call timeout; the isStopped check in the read loop below
      // still guards the body copy itself.
      // fix257: direct lane — no call cap, 90s read timeout
      // (see directOkHttpClient); HLS keeps the 300s cap.
      directOkHttpClient.executeCancellable(requestBuilder.build()).use { response ->
        if (response.code == 416 && !retriedAfter416) {
          retriedAfter416 = true
          outputFile.delete()
          startOffset = 0L
          retryFromZero = true
          return@use
        }
        if (!response.isSuccessful && response.code != 206) {
          throw IllegalStateException("HTTP ${response.code}")
        }
        val body =
          response.body
            ?: throw IllegalStateException(applicationContext.getString(R.string.download_err_empty_body))
        // fix257: a 206 must start exactly at the offset we
        // asked for. Appending a range that starts anywhere
        // else would silently corrupt the file, so a mismatch
        // restarts once from byte 0 (like the 416 path) and a
        // second mismatch is a transient failure for the
        // WorkManager retry, never appended garbage. A plain
        // 200 to a Range request keeps the old behaviour:
        // truncate and write from 0 (appendMode stays false).
        val contentRange = parseContentRange(response.header("Content-Range"))
        if (response.code == 206 && contentRange != null &&
          contentRange.first != startOffset
        ) {
          if (!retriedAfterRangeMismatch) {
            retriedAfterRangeMismatch = true
            outputFile.delete()
            startOffset = 0L
            retryFromZero = true
            return@use
          }
          throw IOException(
            "Content-Range start ${contentRange.first} != offset $startOffset"
          )
        }
        val isPartialResume = response.code == 206 && startOffset > 0L
        val appendMode = isPartialResume
        val downloadStart = if (isPartialResume) startOffset else 0L
        val contentLen = body.contentLength().coerceAtLeast(0L)
        // The range total (when the server sends one) is the
        // true file size even when this response is chunked.
        val rangeTotal =
          if (response.code == 206) contentRange?.second else null
        val totalBytes = when {
          rangeTotal != null -> rangeTotal
          contentLen > 0L -> downloadStart + contentLen
          else -> 0L
        }
        // A declared Content-Length only counts the wire bytes
        // when no content-encoding rewrites them in flight.
        val expectedBodyBytes =
          if (contentLen > 0L && response.header("Content-Encoding") == null) {
            contentLen
          } else {
            0L
          }

        var downloaded = downloadStart
        body.byteStream().use { input ->
          FileOutputStream(outputFile, appendMode).use { output ->
            // fix257: 64 KB copy buffer (was the 8 KB default).
            val buffer = ByteArray(64 * 1024)
            var lastDbUpdateMs = 0L
            var lastPercent = -1

            while (true) {
              if (isStopped) {
                throw CancellationException("Download paused")
              }
              val read = input.read(buffer)
              if (read == -1) break
              output.write(buffer, 0, read)
              downloaded += read

              // fix257: progress row + notification at most
              // once a second, unless the percent moved.
              val percent =
                if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                else 0
              val now = System.currentTimeMillis()
              if (now - lastDbUpdateMs >= 1_000L || percent != lastPercent) {
                lastDbUpdateMs = now
                lastPercent = percent
                setProgress(workDataOf(KEY_PROGRESS to percent))
                downloadDao.updateProgressIfDownloading(
                  id = downloadId,
                  downloadedBytes = downloaded,
                  totalBytes = totalBytes,
                  progressPercent = percent,
                  status = DownloadStatus.DOWNLOADING.raw,
                  localFilePath = outputFile.absolutePath,
                )
                showProgressNotification(
                  downloadId = downloadId,
                  animeTitle = animeTitle,
                  episodeTitle = episodeTitle,
                  // Unknown total: indeterminate, never a fake 0%.
                  percent = if (totalBytes > 0L) percent else null,
                )
              }
            }
            output.flush()
          }
        }
        // fix257: completeness — a body that ends early (or
        // overruns) against a known total/length is a
        // transient failure: the partial file stays and the
        // retry resumes from its real length, instead of the
        // truncated file being marked COMPLETED.
        if (expectedBodyBytes > 0L &&
          downloaded - downloadStart != expectedBodyBytes
        ) {
          throw IOException(
            "Truncated body: ${downloaded - downloadStart} of $expectedBodyBytes bytes"
          )
        }
        if (totalBytes > 0L && downloaded != totalBytes) {
          throw IOException(
            "Incomplete download: $downloaded of $totalBytes bytes"
          )
        }
      }
      if (!retryFromZero) return
    }
  }

  private suspend fun downloadHlsStream(
    downloadId: String,
    mediaPlaylistUrl: String,
    mediaText: String,
    referer: String,
    userAgent: String,
    outputFile: File,
    metaFile: File,
    animeTitle: String,
    episodeTitle: String,
  ) {
    // Parse first, before touching the output file: an encrypted playlist
    // must fail fast instead of writing undecrypted bytes as a "completed"
    // download. Real AES-128/CBC decryption is deliberately NOT attempted
    // here — key/IV handling cannot be verified correct without a live
    // encrypted stream and a device test.
    val parsed = parseMediaPlaylist(mediaText, mediaPlaylistUrl)
    val segments = parsed.segments

    if (segments.isEmpty()) {
      throw IllegalStateException(applicationContext.getString(R.string.download_err_no_hls_segments))
    }

    val playlistSha = sha256Hex(mediaText)
    val startSegmentIndex =
      readResumeIndex(
        metaFile = metaFile,
        outputFile = outputFile,
        mediaPlaylistUrl = mediaPlaylistUrl,
        playlistSha = playlistSha,
        segmentCount = segments.size,
      )

    var downloadedBytes = if (outputFile.exists()) outputFile.length() else 0L
    var lastProgressMs = 0L
    var lastPercent = -1
    // Next byte offset per URL for #EXT-X-BYTERANGE entries without an
    // explicit offset (they continue where the previous range for that URL ended).
    val byteRangeOffsets = mutableMapOf<String, Long>()
    var lastWrittenInitUri: String? = null

    FileOutputStream(outputFile, startSegmentIndex > 0).use { output ->
      for (index in startSegmentIndex until segments.size) {
        if (isStopped) {
          writeResumeMeta(metaFile, mediaPlaylistUrl, playlistSha, index)
          throw CancellationException("HLS download paused")
        }

        val segment = segments[index]

        // #EXT-X-MAP init segment: fetch (once, or again after a
        // discontinuity, when the map changes) before the media it prefixes.
        if (
          parsed.initSegmentUri != null &&
            (lastWrittenInitUri != parsed.initSegmentUri || segment.discontinuityBefore)
        ) {
          val initRange =
            parsed.initSegmentByteRange?.let { rangeHeaderFor(it, parsed.initSegmentUri, byteRangeOffsets) }
          val initBytes = fetchBytes(parsed.initSegmentUri, referer, userAgent, initRange)
          output.write(initBytes)
          output.flush()
          downloadedBytes += initBytes.size
          lastWrittenInitUri = parsed.initSegmentUri
        }

        val segmentRange =
          segment.byteRange?.let { rangeHeaderFor(it, segment.url, byteRangeOffsets) }
        val segmentBytes = fetchBytes(segment.url, referer, userAgent, segmentRange)
        output.write(segmentBytes)
        output.flush()
        downloadedBytes += segmentBytes.size
        writeResumeMeta(metaFile, mediaPlaylistUrl, playlistSha, index + 1)

        // fix257: resume meta above is written per segment
        // (cheap, keeps resume exact); the progress row +
        // notification are throttled to once a second unless
        // the percent moved. The final COMPLETED upsert in
        // doWork always lands, throttled or not.
        val percent = (((index + 1) * 100) / segments.size).coerceIn(0, 99)
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastProgressMs >= 1_000L || percent != lastPercent) {
          lastProgressMs = nowMs
          lastPercent = percent
          val estimatedTotal =
            ((downloadedBytes.toDouble() / (index + 1)) * segments.size).toLong().coerceAtLeast(downloadedBytes)
          setProgress(workDataOf(KEY_PROGRESS to percent))
          downloadDao.updateProgressIfDownloading(
            id = downloadId,
            downloadedBytes = downloadedBytes,
            totalBytes = estimatedTotal,
            progressPercent = percent,
            status = DownloadStatus.DOWNLOADING.raw,
            localFilePath = outputFile.absolutePath,
          )
          showProgressNotification(
            downloadId = downloadId,
            animeTitle = animeTitle,
            episodeTitle = episodeTitle,
            percent = percent,
          )
        }
      }
    }

    if (metaFile.exists()) metaFile.delete()
  }

  private data class HlsSegment(
    val url: String,
    /** Raw "#EXT-X-BYTERANGE" value ("n" or "n@offset"), or null. */
    val byteRange: String?,
    /** True when an #EXT-X-DISCONTINUITY tag preceded this segment. */
    val discontinuityBefore: Boolean,
  )

  private data class ParsedMediaPlaylist(
    val segments: List<HlsSegment>,
    /** Resolved absolute URL of the #EXT-X-MAP init segment, or null. */
    val initSegmentUri: String?,
    /** Raw BYTERANGE value of the #EXT-X-MAP tag, or null. */
    val initSegmentByteRange: String?,
  )

  /**
   * Parses a media playlist. Throws [IllegalStateException] with a dedicated
   * message when an #EXT-X-KEY tag requests encryption (anything other than
   * METHOD=NONE) — undecrypted bytes must never be saved as a finished file.
   * Discontinuity and byterange markers are preserved on the segments so the
   * download loop can honour them.
   */
  private fun parseMediaPlaylist(mediaText: String, baseUrl: String): ParsedMediaPlaylist {
    val base = URL(baseUrl)
    var initUri: String? = null
    var initByteRange: String? = null
    val segments = mutableListOf<HlsSegment>()
    var pendingByteRange: String? = null
    var pendingDiscontinuity = false

    for (rawLine in mediaText.lineSequence()) {
      val line = rawLine.trim()
      if (line.isEmpty()) continue
      when {
        line.startsWith("#EXT-X-KEY") -> {
          val method =
            Regex("""METHOD=([^,\s]+)""").find(line)?.groupValues?.getOrNull(1)?.uppercase()
          if (method != null && method != "NONE") {
            throw IllegalStateException(applicationContext.getString(R.string.download_err_hls_encrypted))
          }
        }
        line.startsWith("#EXT-X-MAP") -> {
          val uri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
          if (!uri.isNullOrBlank()) {
            initUri = URL(base, uri).toString()
            initByteRange =
              Regex("""BYTERANGE="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
          }
        }
        line.startsWith("#EXT-X-DISCONTINUITY") -> {
          pendingDiscontinuity = true
        }
        line.startsWith("#EXT-X-BYTERANGE") -> {
          pendingByteRange = line.substringAfter(":", "").trim().takeIf { it.isNotEmpty() }
        }
        line.startsWith("#") -> {
          // Other playlist tags are ignored.
        }
        else -> {
          segments.add(
            HlsSegment(
              url = URL(base, line).toString(),
              byteRange = pendingByteRange,
              discontinuityBefore = pendingDiscontinuity,
            )
          )
          pendingByteRange = null
          pendingDiscontinuity = false
        }
      }
    }
    return ParsedMediaPlaylist(segments, initUri, initByteRange)
  }

  private fun hasInitSegment(mediaText: String): Boolean =
    mediaText.lineSequence().any { it.trim().startsWith("#EXT-X-MAP") }

  /**
   * Resolves a (possibly master) playlist to its media playlist, picking the
   * variant that matches the requested quality: the highest-bandwidth variant
   * at or below the requested height (RESOLUTION), falling back to the lowest
   * available height when nothing fits, and to the highest BANDWIDTH when no
   * quality was requested ("auto"/"standard"). Returns the media playlist URL
   * together with its text. A playlist without #EXT-X-STREAM-INF is returned
   * as-is (it already is a media playlist).
   */
  private suspend fun resolveMediaPlaylist(
    playlistUrl: String,
    referer: String,
    userAgent: String,
    qualityLabel: String,
  ): Pair<String, String> {
    val masterText = fetchText(playlistUrl, referer, userAgent)
    val lines = masterText.lineSequence().map { it.trim() }.toList()
    val base = URL(playlistUrl)
    val variants = mutableListOf<VariantPlaylist>()
    for (i in lines.indices) {
      if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
      val attrs = lines[i]
      val bandwidth =
        Regex("""BANDWIDTH=(\d+)""").find(attrs)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
      val height =
        Regex("""RESOLUTION=\d+x(\d+)""").find(attrs)?.groupValues?.getOrNull(1)?.toIntOrNull()
      val next = lines.getOrNull(i + 1)
      if (!next.isNullOrBlank() && !next.startsWith("#")) {
        variants.add(
          VariantPlaylist(url = URL(base, next).toString(), height = height, bandwidth = bandwidth)
        )
      }
    }
    if (variants.isEmpty()) return playlistUrl to masterText
    val chosen = selectVariant(variants, requestedHeightFromLabel(qualityLabel))
    return chosen.url to fetchText(chosen.url, referer, userAgent)
  }

  private data class VariantPlaylist(val url: String, val height: Int?, val bandwidth: Long)

  private fun requestedHeightFromLabel(qualityLabel: String): Int? {
    if (qualityLabel.contains("2160") || qualityLabel.contains("4k", ignoreCase = true)) return 2160
    return Regex("""(\d{3,4})""").find(qualityLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
  }

  private fun selectVariant(
    variants: List<VariantPlaylist>,
    requestedHeight: Int?,
  ): VariantPlaylist {
    if (requestedHeight == null) {
      return variants.maxByOrNull { it.bandwidth } ?: variants.first()
    }
    val atOrBelow = variants.filter { it.height != null && it.height <= requestedHeight }
    if (atOrBelow.isNotEmpty()) {
      return atOrBelow
        .sortedWith(
          compareByDescending<VariantPlaylist> { it.height }.thenByDescending { it.bandwidth }
        )
        .first()
    }
    return variants.filter { it.height != null }.minByOrNull { it.height ?: Int.MAX_VALUE }
      ?: variants.maxByOrNull { it.bandwidth }
      ?: variants.first()
  }

  /**
   * Reads the resume index from the `.seg` meta file. The meta stores the
   * playlist identity together with the index:
   * `"<mediaPlaylistUrl>\n<mediaPlaylistSha256>\n<nextIndex>"`.
   * When the URL or the playlist hash differs (playlist changed, or a legacy
   * single-number meta file), resuming would append segments from a different
   * playlist onto the old bytes and corrupt the file — so the partial file
   * and the meta are deleted and the download restarts at segment 0.
   */
  private fun readResumeIndex(
    metaFile: File,
    outputFile: File,
    mediaPlaylistUrl: String,
    playlistSha: String,
    segmentCount: Int,
  ): Int {
    if (!metaFile.exists() || !outputFile.exists()) {
      if (outputFile.exists()) outputFile.delete()
      if (metaFile.exists()) metaFile.delete()
      return 0
    }
    val lines = metaFile.readText().lines()
    val savedUrl = lines.getOrNull(0)
    val savedSha = lines.getOrNull(1)
    val savedIndex = lines.getOrNull(2)?.trim()?.toIntOrNull()
    if (savedUrl != mediaPlaylistUrl || savedSha != playlistSha || savedIndex == null) {
      outputFile.delete()
      metaFile.delete()
      return 0
    }
    return savedIndex.coerceIn(0, segmentCount)
  }

  private fun writeResumeMeta(
    metaFile: File,
    mediaPlaylistUrl: String,
    playlistSha: String,
    nextIndex: Int,
  ) {
    metaFile.writeText("$mediaPlaylistUrl\n$playlistSha\n$nextIndex")
  }

  private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
  }

  /**
   * Builds a `Range` header value for an #EXT-X-BYTERANGE entry ("n" or
   * "n@offset"). An entry without an offset continues where the previous
   * range for the same URL ended; returns null for a malformed value (the
   * caller then fetches without Range).
   */
  private fun rangeHeaderFor(
    byteRange: String,
    url: String,
    offsets: MutableMap<String, Long>,
  ): String? {
    val parts = byteRange.split("@")
    val length = parts.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0L } ?: return null
    val start = parts.getOrNull(1)?.toLongOrNull() ?: offsets.getOrDefault(url, 0L)
    offsets[url] = start + length
    return "bytes=$start-${start + length - 1}"
  }

  /**
   * 1.0.6: cancellable fetch — the call is cancelled with the worker
   * (pause/delete) instead of blocking until the read/call timeout.
   * Non-2xx throws HttpStatusException from the shared helper (its
   * catch in doWork turns any failure into a FAILED download row).
   */
  private suspend fun fetchText(url: String, referer: String, userAgent: String): String {
    val req =
      Request.Builder()
        .url(url)
        .header("User-Agent", userAgent)
        .apply { if (referer.isNotBlank()) header("Referer", referer) }
        .build()
    // Blank body is rejected by fetchTextCancellable itself (its
    // "Empty response body" error carries the HTTP code).
    return okHttpClient.fetchTextCancellable(req)
  }

  /**
   * 1.0.6: cancellable fetch, same as [fetchText] — a stopped worker
   * cancels the in-flight segment/init-segment call at once.
   */
  private suspend fun fetchBytes(
    url: String,
    referer: String,
    userAgent: String,
    range: String? = null,
  ): ByteArray {
    val req =
      Request.Builder()
        .url(url)
        .header("User-Agent", userAgent)
        .apply {
          if (referer.isNotBlank()) header("Referer", referer)
          if (!range.isNullOrBlank()) header("Range", range)
        }
        .build()
    okHttpClient.executeCancellable(req).use { resp ->
      if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
      val bytes = resp.body?.bytes() ?: ByteArray(0)
      // fix257: completeness for segments/init — when the
      // expected length is known (the BYTERANGE we asked for,
      // else a declared Content-Length with no encoding in
      // flight), a short/long body is a transient failure,
      // never written into the output as a corrupt segment.
      // A 206 whose Content-Range starts elsewhere than the
      // requested range is rejected the same way. The resume
      // meta has not advanced yet, so the retry refetches
      // exactly this segment.
      val rangeStartEnd = parseRangeHeader(range)
      val contentRange = parseContentRange(resp.header("Content-Range"))
      if (resp.code == 206 && rangeStartEnd != null &&
        contentRange != null && contentRange.first != rangeStartEnd.first
      ) {
        throw IOException(
          "Segment Content-Range start ${contentRange.first} != ${rangeStartEnd.first}"
        )
      }
      val declared = resp.body?.contentLength()?.takeIf { it > 0L } ?: 0L
      val expected = when {
        rangeStartEnd != null -> rangeStartEnd.second - rangeStartEnd.first + 1
        declared > 0L && resp.header("Content-Encoding") == null -> declared
        else -> 0L
      }
      if (expected > 0L && bytes.size.toLong() != expected) {
        throw IOException(
          "Truncated segment: ${bytes.size} of $expected bytes"
        )
      }
      return bytes
    }
  }

  /**
   * Foreground progress notification. Best effort by design: if the platform
   * refuses foreground the download continues without the persistent
   * notification.
   *
   * 1.0.2 crash fix (see NOTES.md): the old code called setForeground()
   * unconditionally with the 2-arg ForegroundInfo (no service type). The app
   * targets SDK 36 and the manifest used to declare no
   * FOREGROUND_SERVICE_DATA_SYNC permission, so on Android 14+ starting
   * WorkManager's internal foreground service threw SecurityException /
   * ForegroundServiceStartNotAllowedException on the *service* (main)
   * thread — outside this worker's try/catch — and the app crashed a few
   * seconds after tapping download. The promotion is therefore attempted
   * ONLY when the dataSync foreground permission is actually granted
   * (API 34+), with the type passed explicitly; otherwise the worker runs
   * as a normal background worker. The permission is now declared in
   * AndroidManifest.xml, so on API 34+ the persistent notification comes back.
   */
  private suspend fun trySetForeground(
    downloadId: String,
    animeTitle: String,
    episodeTitle: String,
  ) {
    if (!canUseForegroundService()) return
    try {
      val notification = buildProgressNotification(animeTitle, episodeTitle, 0)
      val info =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          ForegroundInfo(
            downloadId.hashCode(),
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
          )
        } else {
          ForegroundInfo(downloadId.hashCode(), notification)
        }
      setForeground(info)
    } catch (e: Exception) {
      // Foreground unavailable: keep downloading without it.
    }
  }

  /**
   * On API 34+ a dataSync foreground service needs the matching permission;
   * checkSelfPermission returns DENIED when the permission is not even
   * declared in the manifest, which is exactly the 1.0.1 situation. Below
   * API 34 the old behaviour (attempt, catch on failure) is kept.
   */
  private fun canUseForegroundService(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
    return ContextCompat.checkSelfPermission(
      applicationContext,
      "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    ) == PackageManager.PERMISSION_GRANTED
  }

  private fun showProgressNotification(
    downloadId: String,
    animeTitle: String,
    episodeTitle: String,
    /** Null = unknown total -> indeterminate progress. */
    percent: Int?,
  ) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val granted =
          ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.POST_NOTIFICATIONS,
          ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
      }
      NotificationManagerCompat.from(applicationContext).notify(
        downloadId.hashCode(),
        buildProgressNotification(animeTitle, episodeTitle, percent),
      )
    } catch (e: Exception) {
      // Progress notification is best effort only.
    }
  }

  private fun cancelProgressNotification(downloadId: String) {
    try {
      NotificationManagerCompat.from(applicationContext).cancel(downloadId.hashCode())
    } catch (e: Exception) {
      // Best effort only.
    }
  }

  private fun buildProgressNotification(
    animeTitle: String,
    episodeTitle: String,
    percent: Int?,
  ): Notification {
    val manager =
      applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel =
        NotificationChannel(
          CHANNEL_ID,
          applicationContext.getString(R.string.downloads_title),
          NotificationManager.IMPORTANCE_LOW,
        )
      manager.createNotificationChannel(channel)
    }
    // fix228: blank episode title = adult generic notification;
    // show only the percent, never the real title.
    val text =
      when {
        episodeTitle.isBlank() && percent != null ->
          applicationContext.getString(
            R.string.percent_format,
            percent.toString(),
          )
        episodeTitle.isBlank() -> animeTitle
        percent != null ->
          "$episodeTitle • ${applicationContext.getString(R.string.percent_format, percent.toString())}"
        else -> episodeTitle
      }
    return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(animeTitle)
      .setContentText(text)
      .setProgress(100, percent ?: 0, percent == null)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .build()
  }

  /**
   * 1.0.70: downloads a separate subtitle file (Filmjoo / AniVault)
   * to "<stem>.<ext>" next to the finished video, where <ext> comes
   * from the URL (srt / vtt / ass / ssa, else srt). The adult worker
   * is used only for adult downloads: the subtitle host is registered
   * like the stream host, and the streaming client already carries the
   * adult worker selector. Never throws; null on any failure (and when
   * a sidecar is already there).
   */
  private suspend fun downloadSeparateSubtitle(
    subtitleUrl: String,
    videoFile: File,
    isAdult: Boolean,
    referer: String,
    userAgent: String,
  ): File? {
    return runCatching {
      if (isAdult) AdultHosts.rememberStreamHost(subtitleUrl)
      val rawName =
        subtitleUrl.substringAfterLast('/').substringBefore('?').substringBefore('#')
      val ext =
        rawName.substringAfterLast('.', "").lowercase()
          .takeIf { it in setOf("srt", "vtt", "ass", "ssa") } ?: "srt"
      val target = sidecarFileFor(videoFile, ext)
      if (target.exists() && target.length() > 0) return target
      val request =
        Request.Builder()
          .url(subtitleUrl)
          .header(
            "User-Agent",
            userAgent.ifBlank { JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT },
          )
          .apply { if (referer.isNotBlank()) header("Referer", referer) }
          .build()
      okHttpClient.executeCancellable(request).use { response ->
        if (!response.isSuccessful) return null
        val body = response.body ?: return null
        target.outputStream().use { out ->
          body.byteStream().copyTo(out, 64 * 1024)
        }
      }
      target.takeIf { it.exists() && it.length() > 0 }
    }.getOrNull()
  }

  /**
   * 1.0.18: copies the finished file to the user's chosen download
   * location (public Downloads / custom SAF folder). Best effort by
   * design: any failure keeps the private file and the COMPLETED row —
   * a finished download never fails because publishing did, and the
   * user can still export it by hand from the Downloads screen.
   */
  private suspend fun publishFinishedDownloadIfNeeded(
    finishedFile: File,
    displayName: String,
  ) {
    runCatching {
      val settings = SettingsDataStoreRepository(applicationContext).settingsFlow.first()
      if (settings.downloadLocation == DownloadLocation.PRIVATE) return
      when (
        val result =
          publishFinishedDownload(
            context = applicationContext,
            finishedFile = finishedFile,
            location = settings.downloadLocation,
            customFolderUri = settings.customDownloadFolderUri,
            displayName = displayName,
          )
      ) {
        null -> Unit // Private: nothing to publish.
        is DownloadExportResult.Saved -> Unit // Published; the private copy stays as the playback source.
        is DownloadExportResult.Failed ->
          Log.w(
            "EpisodeDownloadWorker",
            "Publishing finished download failed (${result.reason}); keeping private file",
          )
      }
    }.onFailure { e ->
      Log.w(
        "EpisodeDownloadWorker",
        "Publishing finished download failed; keeping private file",
        e,
      )
    }
  }

  private fun showCompletedNotification(
    animeTitle: String,
    episodeTitle: String,
    notificationId: Int,
  ) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(
          applicationContext,
          Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
      if (!granted) return
    }

    val manager =
      applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel =
        NotificationChannel(
          CHANNEL_ID,
          applicationContext.getString(R.string.downloads_title),
          NotificationManager.IMPORTANCE_DEFAULT,
        )
      manager.createNotificationChannel(channel)
    }

    val notification =
      NotificationCompat.Builder(applicationContext, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(animeTitle)
        .setContentText(
          if (episodeTitle.isBlank()) {
            applicationContext.getString(R.string.downloads_section_completed)
          } else {
            "$episodeTitle • ${applicationContext.getString(R.string.downloads_section_completed)}"
          }
        )
        .setAutoCancel(true)
        .build()

    NotificationManagerCompat.from(applicationContext).notify(notificationId, notification)
  }

  /**
   * fix257: parses `Content-Range: bytes <start>-<end>/<total>`
   * (total may be `*`). Returns (start, total?) or null when the
   * header is absent/malformed — an unparseable header never
   * blocks a download by itself.
   */
  private fun parseContentRange(header: String?): Pair<Long, Long?>? {
    if (header.isNullOrBlank()) return null
    val match = CONTENT_RANGE_REGEX.find(header.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val total = match.groupValues[3].toLongOrNull()?.takeIf { it > 0L }
    return start to total
  }

  /** Parses a `Range: bytes=<start>-<end>` value we built ourselves. */
  private fun parseRangeHeader(range: String?): Pair<Long, Long>? {
    if (range.isNullOrBlank()) return null
    val match = RANGE_REGEX.find(range.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    return if (end >= start) start to end else null
  }

  /**
   * fix257: transient = worth a WorkManager retry. Network
   * drops/timeouts ([IOException], incl. the truncated-body
   * and Content-Range checks above) and HTTP 408/429/5xx
   * (however they were thrown: [HttpStatusException] from the
   * playlist fetch, or the "HTTP <code>" IllegalState from the
   * direct/segment paths). Everything else — 403/404 and other
   * 4xx, encrypted HLS, DASH, no segments, empty body — is
   * permanent and fails the row at once.
   */
  /** fix267: failure kind -> honest Persian row message. */
  private fun categorizedDownloadError(e: Exception): String {
    val httpCode = when (e) {
      is HttpStatusException -> e.code
      else -> HTTP_CODE_REGEX.find(e.message.orEmpty())
        ?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
    val ctx = applicationContext
    return when {
      httpCode == 403 || httpCode == 410 ->
        ctx.getString(R.string.download_err_expired)
      httpCode == 404 -> ctx.getString(R.string.download_err_not_found)
      httpCode == 408 -> ctx.getString(R.string.download_err_timeout)
      httpCode != null && httpCode in 500..599 ->
        ctx.getString(R.string.download_err_server, httpCode)
      e is java.net.SocketTimeoutException ->
        ctx.getString(R.string.download_err_timeout)
      e is IOException -> ctx.getString(R.string.download_err_network)
      e is java.io.FileNotFoundException ->
        ctx.getString(R.string.download_err_storage)
      else -> e.message?.takeIf { it.isNotBlank() }
        ?: ctx.getString(R.string.download_err_generic)
    }
  }

  private fun isTransientFailure(e: Exception): Boolean {
    val httpCode = when (e) {
      is HttpStatusException -> e.code
      else -> HTTP_CODE_REGEX.find(e.message.orEmpty())
        ?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
    if (httpCode != null) {
      return httpCode == 408 || httpCode == 429 || httpCode in 500..599
    }
    return e is IOException
  }

  companion object {
    const val KEY_DOWNLOAD_ID = "key_download_id"
    const val KEY_PROGRESS = "key_progress"
    private const val CHANNEL_ID = "mehr_anime_downloads"

    // fix257: total attempts (first try + retries) for a
    // transient failure before the row is marked FAILED.
    private const val MAX_TRANSIENT_ATTEMPTS = 5
    private val CONTENT_RANGE_REGEX =
      Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
    private val RANGE_REGEX =
      Regex("""bytes=(\d+)-(\d+)""", RegexOption.IGNORE_CASE)
    private val HTTP_CODE_REGEX = Regex("""HTTP (\d{3})""")

    // Fail-fast error for encrypted HLS playlists (see
    // R.string.download_err_hls_encrypted): real AES-128/CBC decryption is
    // NOT implemented — key/IV handling cannot be verified correct without a
    // live encrypted stream and a device test, and writing undecrypted bytes
    // as a finished file would be worse than failing.
  }
}
