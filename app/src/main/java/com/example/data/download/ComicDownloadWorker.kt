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
import com.example.R
import com.example.data.local.SettingsDataStoreRepository
import com.example.data.local.db.MehrAnimeDatabase
import com.example.data.local.db.entity.ComicDownloadEntity
import com.example.data.remote.comic.ComicClients
import com.example.data.remote.comic.parseComicId
import com.example.data.remote.common.AdultProxyBackup
import com.example.data.remote.common.NetworkModule
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.streaming.JsoupStreamingScraper
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicListPage
import com.example.domain.model.DownloadStatus
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * fix220: downloads one comic chapter — every page image into
 * its private folder (see [ComicDownloadStore]), one chapter at
 * a time through [ComicDownloadQueuePump].
 *
 * The page list is resolved fresh from the chapter's own source
 * client (all fifteen sources, via [ComicClients]) on the shared
 * streaming client, so adult routing (worker / proxy backup / VPN
 * bypass) is exactly the reader's routing. Page bytes ride the
 * image client, the same lane Coil uses for reader pages. If the
 * source cannot be reached but a manifest from an earlier run
 * exists, the manifest's page list is used instead.
 *
 * Resume is lossless: a page file that already exists is never
 * fetched again, so pause/resume and process death continue from
 * the first missing page. Pages download a few at a time inside
 * the chapter; the queue still runs one chapter at a time.
 */
class ComicDownloadWorker(
  appContext: Context,
  workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

  private val downloadDao =
    MehrAnimeDatabase.getInstance(appContext).comicDownloadDao()

  // Page bytes: the image lane (own dispatcher, 120 s call cap),
  // the same client Coil reads reader pages through.
  private val imageClient: OkHttpClient =
    NetworkModule.provideImageOkHttpClient()

  // fix257: progress throttle state (reportProgress is called
  // from parallel page coroutines, hence the lock).
  private val progressLock = Any()
  private var lastProgressMs = 0L
  private var lastProgressPercent = -1

  override suspend fun doWork(): Result =
    withContext(Dispatchers.IO) {
      val downloadId = inputData.getString(KEY_DOWNLOAD_ID)
        ?: return@withContext Result.failure()
      val entity = downloadDao.getById(downloadId)
        ?: return@withContext Result.failure()

      // Same stale-run guard as the video worker: never download
      // a row that is PAUSED, COMPLETED or still QUEUED (only the
      // pump starts a row, by flipping it to DOWNLOADING first).
      if (
        entity.status == DownloadStatus.PAUSED.raw ||
          entity.status == DownloadStatus.COMPLETED.raw ||
          entity.status == DownloadStatus.QUEUED.raw
      ) {
        return@withContext Result.success()
      }

      // Cold process (no MainShell): adult routing state must be
      // loaded before any byte is fetched, exactly like the adult
      // branch of EpisodeDownloadWorker.
      runCatching { AdultProxyBackup.init(applicationContext) }
      runCatching {
        val saved =
          SettingsDataStoreRepository(applicationContext).settingsFlow.first()
        AdultProxyBackup.updateAddress(saved.adultProxyAddress)
      }

      val chapterDir = ComicDownloadStore.chapterDir(
        applicationContext.filesDir,
        entity.comicId,
        entity.chapterId,
      )

        // fix225: heartbeat so a slow resolve or page fetch is
        // never mistaken for a dead worker by stale-row checks.
        val heartbeat = launch {
          while (isActive) {
            delay(20_000L)
            runCatching { downloadDao.touchIfDownloading(entity.id) }
          }
        }
        try {
        trySetForeground(entity)
        val manifest = resolveManifest(entity, chapterDir)
        ComicDownloadStore.writeManifest(chapterDir, manifest)
        downloadCoverIfNeeded(entity)

        val totalPages = manifest.pages.size
        val (alreadyStored, alreadyBytes) =
          ComicDownloadStore.storedPages(chapterDir, totalPages)
        val donePages = AtomicInteger(alreadyStored)
        val doneBytes = AtomicLong(alreadyBytes)
        reportProgress(entity, chapterDir, donePages.get(), totalPages, doneBytes.get())

        val missing = manifest.pages.filter { page ->
          ComicDownloadStore.existingPageFile(chapterDir, page.index) == null
        }
        if (missing.isNotEmpty()) {
          val gate = Semaphore(MAX_PARALLEL_PAGES)
          coroutineScope {
            missing.map { page ->
              async {
                gate.withPermit {
                  if (isStopped) throw CancellationException("stopped")
                  val bytes = downloadPageWithRetry(page, chapterDir)
                  val pages = donePages.incrementAndGet()
                  val total = doneBytes.addAndGet(bytes)
                  reportProgress(entity, chapterDir, pages, totalPages, total)
                }
              }
            }.awaitAll()
          }
        }

        val (storedPages, storedBytes) =
          ComicDownloadStore.storedPages(chapterDir, totalPages)
        if (storedPages < totalPages) {
          throw IOException(
            applicationContext.getString(R.string.comic_download_failed_pages)
          )
        }
        downloadDao.updateProgressIfDownloading(
          id = entity.id,
          downloadedPages = storedPages,
          totalPages = totalPages,
          downloadedBytes = storedBytes,
          progressPercent = 100,
          status = DownloadStatus.COMPLETED.raw,
          localDirPath = chapterDir.absolutePath,
        )
        showCompletedNotification(entity)
        runCatching {
          ComicDownloadQueuePump.pump(
            downloadDao,
            WorkManager.getInstance(applicationContext),
          )
        }
        Result.success()
      } catch (cancelled: CancellationException) {
        cancelProgressNotification(entity.id)
        // Paused/deleted/system-stopped: leave the row as the
        // repository set it; only a row still DOWNLOADING (the
        // system stopped us) flips to PAUSED and hands the turn on.
        // fix225: the whole handler runs NonCancellable — Room
        // suspend calls in a cancelled scope throw immediately,
        // which used to leave the row DOWNLOADING forever.
        withContext(NonCancellable) {
          val latest = downloadDao.getById(entity.id)
          if (latest != null &&
            latest.status == DownloadStatus.DOWNLOADING.raw
          ) {
            downloadDao.updateStatus(
              id = entity.id,
              status = DownloadStatus.PAUSED.raw,
              localDirPath = chapterDir.absolutePath,
              errorMessage = null,
            )
            runCatching {
              ComicDownloadQueuePump.pump(
                downloadDao,
                WorkManager.getInstance(applicationContext),
              )
            }
          }
        }
        throw cancelled
      } catch (e: Exception) {
        cancelProgressNotification(entity.id)
        Log.w(TAG, "Comic chapter download failed: ${entity.id}", e)
        if (isStopped) {
          val latest = downloadDao.getById(entity.id)
          if (latest != null && latest.status == DownloadStatus.DOWNLOADING.raw) {
            downloadDao.updateStatus(
              id = entity.id,
              status = DownloadStatus.PAUSED.raw,
              localDirPath = chapterDir.absolutePath,
              errorMessage = null,
            )
            runCatching {
              withContext(NonCancellable) {
                ComicDownloadQueuePump.pump(
                  downloadDao,
                  WorkManager.getInstance(applicationContext),
                )
              }
            }
          }
          return@withContext Result.retry()
        }
        // fix257: transient failure (network drop, timeout,
        // 408/429/5xx, truncated page, source not answering) —
        // the row stays DOWNLOADING (queue head, stored pages
        // kept) and WorkManager retries with its exponential
        // backoff, up to MAX_TRANSIENT_ATTEMPTS attempts in
        // total. No queue pump: the head keeps its turn, so
        // the one-chapter-at-a-time queue is preserved.
        // Permanent failures (403/404 and other 4xx) fall
        // through to FAILED below.
        if (isTransientFailure(e) &&
          runAttemptCount < MAX_TRANSIENT_ATTEMPTS - 1
        ) {
          val latest = downloadDao.getById(entity.id)
          if (latest != null &&
            latest.status == DownloadStatus.DOWNLOADING.raw
          ) {
            runCatching { downloadDao.touchIfDownloading(entity.id) }
            return@withContext Result.retry()
          }
          return@withContext Result.success()
        }
        // Stored pages stay on disk: resume retries only the
        // missing ones, never the whole chapter.
        downloadDao.updateStatus(
          id = entity.id,
          status = DownloadStatus.FAILED.raw,
          localDirPath = chapterDir.absolutePath,
          errorMessage = e.localizedMessage
            ?: applicationContext.getString(R.string.comic_download_failed),
        )
        runCatching {
          ComicDownloadQueuePump.pump(
            downloadDao,
            WorkManager.getInstance(applicationContext),
          )
        }
        Result.failure()
      } finally {
        heartbeat.cancel()
      }
    }

  /**
   * The chapter's page list: fresh from its source client, or
   * the stored manifest when the source cannot answer. A fresh
   * list always wins (page URLs can expire between runs); stored
   * page files are reused by index either way.
   */
  private suspend fun resolveManifest(
    entity: ComicDownloadEntity,
    chapterDir: File,
  ): ComicDownloadStore.Manifest {
    val stored = ComicDownloadStore.readManifest(chapterDir)
    val parsed = parseComicId(entity.comicId)
    if (parsed != null) {
      val (kind, sourceKey) = parsed
      val client = ComicClients
        .create(NetworkModule.provideStreamingOkHttpClient())
        .firstOrNull { it.kind == kind }
      if (client != null) {
        when (val result = client.chapter(sourceKey, entity.chapterId)) {
          is NetworkResult.Success -> {
            val content = result.data
            if (content.comicId == entity.comicId && content.pages.isNotEmpty()) {
              return ComicDownloadStore.Manifest(
                comicId = entity.comicId,
                chapterId = entity.chapterId,
                pages = content.pages.map { page ->
                  ComicDownloadStore.ManifestPage(
                    index = page.index,
                    fileName = ComicDownloadStore.pageFileName(
                      page.index,
                      extensionOf(page.imageUrl),
                    ),
                    imageUrl = page.imageUrl,
                    width = page.width,
                    height = page.height,
                    thumbnailUrl = page.thumbnailUrl,
                  )
                },
              )
            }
          }
          is NetworkResult.Error -> Unit
        }
      }
    }
    // fix230: own source could not answer — the same title
    // on the next sources, sequentially, chapter matched by
    // exact unique number (or the single gallery). Only
    // after that does the stored manifest win, so a fresh
    // page list from a proven substitute beats expired URLs.
    crossSourceManifest(entity)?.let { return it }
    if (stored != null &&
      stored.comicId == entity.comicId &&
      stored.chapterId == entity.chapterId
    ) {
      return stored
    }
    throw IOException(
      applicationContext.getString(R.string.comic_download_failed_resolve)
    )
  }

  /**
   * Best effort: the cover makes offline details/library
   * honest. fix230: candidates sequentially — the row cover
   * first, then the same item's covers on the next sources
   * remembered at enqueue — each only after the previous
   * one failed, so a healthy cover is still one fetch.
   */
  private suspend fun downloadCoverIfNeeded(entity: ComicDownloadEntity) {
    val comicDir = ComicDownloadStore.comicDir(
      applicationContext.filesDir,
      entity.comicId,
    )
    if (ComicDownloadStore.existingCoverFile(comicDir) != null) return
    val candidates =
      (
        listOfNotNull(entity.coverUrl?.takeIf { it.isNotBlank() }) +
          ComicDownloadStore.readCoverCandidates(
            applicationContext.filesDir,
            entity.comicId,
          )
        ).distinct()
    for (coverUrl in candidates) {
      if (isStopped) throw CancellationException("stopped")
      val done =
        try {
          comicDir.mkdirs()
          val target =
            File(comicDir, "cover." + extensionOf(coverUrl))
          fetchImageToFile(coverUrl, target)
          true
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          false
        }
      if (done) return
    }
  }

  /**
   * fix230: chapter page list from a proven same-title copy
   * on another source. Candidates come only from the
   * clients' own filtered search/details (blacklist inside
   * the clients, exactly like an ordinary card), must land
   * on the same title key and the same type, and the
   * chapter must match by id or by exact UNIQUE number —
   * a duplicate or missing number rejects the candidate
   * and the next source is tried, sequentially, inside one
   * total deadline. The manifest stays under the original
   * comic/chapter ids: the files belong to this download
   * row whichever source served the pages.
   */
  private suspend fun crossSourceManifest(
    entity: ComicDownloadEntity,
  ): ComicDownloadStore.Manifest? {
    val key = titleKey(entity.comicTitle)
    if (key.isBlank()) return null
    val ownKind = parseComicId(entity.comicId)?.first
    val clients =
      ComicClients.create(NetworkModule.provideStreamingOkHttpClient())
    val deadlineMs = System.currentTimeMillis() + FALLBACK_TOTAL_MS
    fun remainingMs(): Long =
      (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
    // Deduped-key query first; the full title only when the
    // key found no candidate at all.
    val queries =
      listOf(key, entity.comicTitle.trim())
        .filter { it.isNotBlank() }
        .distinct()
    for (query in queries) {
      if (remainingMs() <= 0L) return null
      val filters = ComicFilters(query = query)
      val pages =
        coroutineScope {
          clients
            .filter { it.kind != ownKind && it.supports(filters) }
            .map { client ->
              async {
                try {
                  withTimeoutOrNull(
                    minOf(FALLBACK_SEARCH_MS, remainingMs()),
                  ) {
                    client.search(filters, page = 1)
                  }
                } catch (e: CancellationException) {
                  throw e
                } catch (_: Exception) {
                  null
                }
              }
            }
            .map { it.await() }
        }
      val candidates =
        pages
          .filterIsInstance<NetworkResult.Success<ComicListPage>>()
          .flatMap { it.data.items }
          .filter { item ->
            item.id != entity.comicId &&
              item.title.isNotBlank() &&
              titleKey(item.title) == key &&
              item.type.name == entity.comicType
          }
          .distinctBy { it.id }
      if (candidates.isEmpty()) continue
      for (candidate in candidates) {
        if (remainingMs() <= 0L) return null
        val client =
          clients.firstOrNull { it.kind == candidate.source }
            ?: continue
        val details =
          try {
            withTimeoutOrNull(
              minOf(FALLBACK_CANDIDATE_MS, remainingMs()),
            ) {
              client.details(candidate.sourceKey)
            }
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            null
          }
        val data =
          (details as? NetworkResult.Success<ComicDetails>)?.data
            ?: continue
        if (data.summary.id != candidate.id ||
          data.summary.title.isBlank() ||
          titleKey(data.summary.title) != key ||
          data.summary.type.name != entity.comicType ||
          data.chapters.isEmpty()
        ) {
          continue
        }
        val sameNumber =
          data.chapters.filter {
            kotlin.math.abs(it.number - entity.chapterNumber) < 0.0001
          }
        val chapter =
          data.chapters.firstOrNull { it.id == entity.chapterId }
            ?: sameNumber.singleOrNull()
            ?: data.chapters.singleOrNull()?.takeIf {
              candidate.chapterCount == null ||
                candidate.chapterCount == 1
            }
            ?: continue
        if (remainingMs() <= 0L) return null
        val contentResult =
          try {
            withTimeoutOrNull(
              minOf(FALLBACK_CANDIDATE_MS, remainingMs()),
            ) {
              client.chapter(candidate.sourceKey, chapter.id)
            }
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            null
          }
        val content =
          (contentResult as? NetworkResult.Success<ComicChapterContent>)
            ?.data
            ?: continue
        if (content.comicId != candidate.id ||
          content.pages.isEmpty()
        ) {
          continue
        }
        return ComicDownloadStore.Manifest(
          comicId = entity.comicId,
          chapterId = entity.chapterId,
          pages = content.pages.map { page ->
            ComicDownloadStore.ManifestPage(
              index = page.index,
              fileName = ComicDownloadStore.pageFileName(
                page.index,
                extensionOf(page.imageUrl),
              ),
              imageUrl = page.imageUrl,
              width = page.width,
              height = page.height,
              thumbnailUrl = page.thumbnailUrl,
            )
          },
        )
      }
      // Candidates existed but none proved the chapter:
      // the full-title query would only repeat them.
      return null
    }
    return null
  }

  /**
   * Same title key as the repository merge: bracketed
   * segments and punctuation dropped, remaining words
   * exact. Written without regex so the worker carries no
   * second copy of the pattern.
   */
  private fun titleKey(title: String): String {
    val kept = StringBuilder()
    var depth = 0
    for (ch in title) {
      when {
        ch == '[' || ch == '(' -> depth++
        ch == ']' || ch == ')' -> if (depth > 0) depth--
        depth > 0 -> Unit
        ch.isLetterOrDigit() -> kept.append(ch.lowercaseChar())
        else -> kept.append(' ')
      }
    }
    return kept.toString()
      .split(' ')
      .filter { it.isNotBlank() }
      .joinToString(" ")
  }

  private suspend fun downloadPageWithRetry(
    page: ComicDownloadStore.ManifestPage,
    chapterDir: File,
  ): Long {
    var lastError: Exception? = null
    // fix230: full image first (with its retries), the same
    // page's thumbnail only after the image is exhausted.
    val urls =
      listOfNotNull(
        page.imageUrl.takeIf { it.isNotBlank() },
        page.thumbnailUrl?.takeIf { it.isNotBlank() },
      ).distinct()
    for (url in urls) {
      repeat(MAX_PAGE_ATTEMPTS) { attempt ->
        if (isStopped) throw CancellationException("stopped")
        try {
          val target = File(chapterDir, page.fileName)
          return fetchImageToFile(url, target)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (e: Exception) {
          lastError = e
          if (attempt < MAX_PAGE_ATTEMPTS - 1) {
            delay(PAGE_RETRY_DELAY_MS * (attempt + 1))
          }
        }
      }
    }
    throw lastError ?: IOException(
      applicationContext.getString(R.string.comic_download_failed_pages)
    )
  }

  /**
   * Fetches one image to [target] through a .part file, verifying
   * the bytes really are an image (an HTML error page saved as a
   * page would poison the offline chapter). Returns byte count.
   */
  private suspend fun fetchImageToFile(url: String, target: File): Long {
    target.parentFile?.mkdirs()
    val request = Request.Builder()
      .url(url)
      .header("User-Agent", JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT)
      .build()
    imageClient.executeCancellable(request).use { response ->
      if (!response.isSuccessful) {
        throw IOException("HTTP " + response.code)
      }
      val body = response.body ?: throw IOException("empty body")
      // fix257: a declared Content-Length (with no encoding
      // rewriting the bytes in flight) is the page's true
      // size; checked after the copy below.
      val expectedBytes =
        if (response.header("Content-Encoding") == null) {
          body.contentLength().takeIf { it > 0L } ?: 0L
        } else {
          0L
        }
      val part = File(target.parentFile, target.name + ".part")
      var written = 0L
      val head = ByteArray(16)
      var headLength = 0
      body.byteStream().use { input ->
        FileOutputStream(part).use { output ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            if (isStopped) throw CancellationException("stopped")
            val read = input.read(buffer)
            if (read < 0) break
            if (headLength < head.size) {
              val copy = minOf(read, head.size - headLength)
              System.arraycopy(buffer, 0, head, headLength, copy)
              headLength += copy
            }
            output.write(buffer, 0, read)
            written += read
          }
        }
      }
      // fix257: completeness — a page that ends short of (or
      // overruns) its declared length is a transient
      // failure: the .part is dropped, never renamed into
      // the chapter as a half page, and the page/worker
      // retry refetches it.
      if (expectedBytes > 0L && written != expectedBytes) {
        part.delete()
        throw IOException(
          "Truncated page: $written of $expectedBytes bytes"
        )
      }
      if (written == 0L || !looksLikeImage(head, headLength)) {
        part.delete()
        throw IOException("not an image")
      }
      if (target.exists()) target.delete()
      if (!part.renameTo(target)) {
        part.copyTo(target, overwrite = true)
        part.delete()
      }
      return written
    }
  }

  private fun looksLikeImage(head: ByteArray, length: Int): Boolean {
    if (length < 3) return false
    fun byteAt(i: Int): Int = head[i].toInt() and 0xff
    // JPEG
    if (byteAt(0) == 0xff && byteAt(1) == 0xd8) return true
    // PNG
    if (length >= 4 && byteAt(0) == 0x89 && byteAt(1) == 0x50 &&
      byteAt(2) == 0x4e && byteAt(3) == 0x47
    ) {
      return true
    }
    val ascii = String(head, 0, length, Charsets.US_ASCII)
    // GIF / WebP (RIFF....WEBP) / AVIF (....ftyp...avif)
    if (ascii.startsWith("GIF8")) return true
    if (length >= 12 && ascii.startsWith("RIFF") &&
      ascii.substring(8, 12) == "WEBP"
    ) {
      return true
    }
    if (length >= 12 && ascii.substring(4, 8) == "ftyp") return true
    return false
  }

  private fun extensionOf(url: String): String {
    val path = url.substringBefore('?').substringBefore('#')
    val ext = path.substringAfterLast('.', "").lowercase()
    return when (ext) {
      "jpg", "jpeg" -> "jpg"
      "png", "webp", "gif", "avif" -> ext
      else -> "jpg"
    }
  }

  private suspend fun reportProgress(
    entity: ComicDownloadEntity,
    chapterDir: File,
    donePages: Int,
    totalPages: Int,
    doneBytes: Long,
  ) {
    val percent =
      if (totalPages <= 0) 0 else (donePages * 100 / totalPages).coerceIn(0, 100)
    // fix257: progress row + notification at most once a
    // second, unless the percent moved. The heartbeat keeps
    // the row fresh for stale checks either way, and the
    // final COMPLETED update in doWork always lands.
    val nowMs = System.currentTimeMillis()
    synchronized(progressLock) {
      if (nowMs - lastProgressMs < 1_000L &&
        percent == lastProgressPercent
      ) {
        return
      }
      lastProgressMs = nowMs
      lastProgressPercent = percent
    }
    downloadDao.updateProgressIfDownloading(
      id = entity.id,
      downloadedPages = donePages,
      totalPages = totalPages,
      downloadedBytes = doneBytes,
      progressPercent = percent,
      status = DownloadStatus.DOWNLOADING.raw,
      localDirPath = chapterDir.absolutePath,
    )
    showProgressNotification(entity, percent)
  }

  // Foreground + notifications mirror EpisodeDownloadWorker:
  // promotion only when the dataSync permission is really granted
  // on API 34+, best effort everywhere else.
  private suspend fun trySetForeground(entity: ComicDownloadEntity) {
    if (!canUseForegroundService()) return
    try {
      val notification = buildProgressNotification(entity, entity.progressPercent)
      val info =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          ForegroundInfo(
            notificationId(entity.id),
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
          )
        } else {
          ForegroundInfo(notificationId(entity.id), notification)
        }
      setForeground(info)
    } catch (e: Exception) {
      // Foreground unavailable: keep downloading without it.
    }
  }

  private fun canUseForegroundService(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
    return ContextCompat.checkSelfPermission(
      applicationContext,
      "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    ) == PackageManager.PERMISSION_GRANTED
  }

  private fun notificationId(downloadId: String): Int =
    ("comic_" + downloadId).hashCode()

  private fun showProgressNotification(entity: ComicDownloadEntity, percent: Int) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val granted = ContextCompat.checkSelfPermission(
          applicationContext,
          Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
      }
      NotificationManagerCompat.from(applicationContext).notify(
        notificationId(entity.id),
        buildProgressNotification(entity, percent),
      )
    } catch (e: Exception) {
      // Progress notification is best effort only.
    }
  }

  private fun cancelProgressNotification(downloadId: String) {
    try {
      NotificationManagerCompat.from(applicationContext)
        .cancel(notificationId(downloadId))
    } catch (e: Exception) {
      // Best effort only.
    }
  }

  private fun ensureChannel() {
    val manager = applicationContext
      .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      manager.createNotificationChannel(
        NotificationChannel(
          CHANNEL_ID,
          applicationContext.getString(R.string.downloads_title),
          NotificationManager.IMPORTANCE_LOW,
        )
      )
    }
  }

  private fun buildProgressNotification(
    entity: ComicDownloadEntity,
    percent: Int,
  ): Notification {
    ensureChannel()
    // fix227: adult content — the notification never carries the
    // comic or chapter title (lock screen included); only the
    // generic title and the percent.
    val text = applicationContext.getString(
      R.string.percent_format,
      percent.toString(),
    )
    return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(
        applicationContext.getString(
          R.string.comic_download_notification_title
        )
      )
      .setContentText(text)
      .setProgress(100, percent, false)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .build()
  }

  private fun showCompletedNotification(entity: ComicDownloadEntity) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val granted = ContextCompat.checkSelfPermission(
          applicationContext,
          Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
      }
      ensureChannel()
      val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(
          applicationContext.getString(
            R.string.comic_download_notification_title
          )
        )
        .setContentText(
          applicationContext.getString(R.string.comic_download_completed_msg)
        )
        .setAutoCancel(true)
        .build()
      NotificationManagerCompat.from(applicationContext)
        .notify(notificationId(entity.id), notification)
    } catch (e: Exception) {
      // Best effort only.
    }
  }

  /**
   * fix257: transient = worth a WorkManager retry. HTTP
   * 408/429/5xx (thrown as IOException("HTTP <code>") by the
   * page fetch — the code wins over the IOException type, so
   * a 403/404 page is permanent) and every other
   * [IOException]: network drop, timeout, truncated page,
   * source not answering, stored-pages shortfall. Anything
   * else is permanent and fails the row at once.
   */
  private fun isTransientFailure(e: Exception): Boolean {
    val httpCode = HTTP_CODE_REGEX.find(e.message.orEmpty())
      ?.groupValues?.getOrNull(1)?.toIntOrNull()
    if (httpCode != null) {
      return httpCode == 408 || httpCode == 429 || httpCode in 500..599
    }
    return e is IOException
  }

  companion object {
    const val KEY_DOWNLOAD_ID = "key_comic_download_id"
    private const val TAG = "ComicDownloadWorker"
    private const val CHANNEL_ID = "mehr_anime_downloads"
    private const val MAX_PARALLEL_PAGES = 3
    private const val MAX_PAGE_ATTEMPTS = 3
    // fix230: cross-source chapter resolve budget (worker
    // background lane, so longer than the reader's).
    private const val FALLBACK_TOTAL_MS = 60_000L
    private const val FALLBACK_SEARCH_MS = 15_000L
    private const val FALLBACK_CANDIDATE_MS = 10_000L
    private const val PAGE_RETRY_DELAY_MS = 1_500L
    // fix257: total attempts (first try + retries) for a
    // transient failure before the row is marked FAILED.
    private const val MAX_TRANSIENT_ATTEMPTS = 5
    private val HTTP_CODE_REGEX = Regex("""HTTP (\d{3})""")
  }
}
