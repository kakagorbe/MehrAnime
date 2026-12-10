package com.example.data.remote.common

import android.content.Context
import android.os.Build
import com.example.BuildConfig
import com.example.CrashLogger
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sends in-app reports (broken link, crash log, diagnostics log) to the
 * subscription Worker, which forwards them to Amin on Telegram.
 *
 * Security shape: there is NO Telegram bot token and NO chat id in the
 * app or in this (public) repo. The app only POSTs the report JSON to
 * the Worker's /api/report endpoint; the token + chat id live solely as
 * Worker secrets. Anyone can extract these endpoint URLs from the APK,
 * so the Worker treats every report as untrusted input (kind allowlist,
 * length caps, per-install / per-IP rate limits, de-duplication) — see
 * the Worker source.
 *
 * Reliability shape: a report is first persisted to a small on-device
 * queue (filesDir/report-queue.json) and only then sent. If sending
 * fails (offline, Worker down, Telegram down, bot not configured yet),
 * the report stays queued with exponential backoff and is retried on
 * the next app start and whenever a new report is enqueued. A report
 * is removed from the queue only after the Worker confirms delivery
 * (HTTP 200) or definitively rejects it as invalid (400/413).
 */
object ReportSender {

  // Dedicated report Worker first (Robin bot secrets live there);
  // subscription domain kept as fallback. Neither address is a secret.
  private val ENDPOINTS = listOf(
    "https://report-relay-1.netrelay-9m.workers.dev/api/report",
    "https://p.mehrplusanimehub.ccwu.cc/api/report",
  )

  private const val QUEUE_FILE = "report-queue.json"
  private const val PREFS_NAME = "report_sender_prefs"
  private const val KEY_INSTALL_ID = "install_id"
  private const val KEY_LAST_CRASH_HASH = "last_sent_crash_hash"
  private const val MAX_QUEUED = 50
  private const val MAX_DETAIL_CHARS = 12_000
  private const val MAX_FIELD_CHARS = 500

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val queueLock = Any()
  private val flushMutex = Mutex()

  @Volatile
  private var appContext: Context? = null

  private val client: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(20, TimeUnit.SECONDS)
      .writeTimeout(15, TimeUnit.SECONDS)
      .build()
  }

  /** Called once from MehrAnimeApp.onCreate. Also flushes leftovers. */
  fun init(context: Context) {
    appContext = context.applicationContext
    flushAsync()
  }

  // ------------------------------------------------------------------
  // Enqueue entry points (one per report mechanism in the app)
  // ------------------------------------------------------------------

  /**
   * Broken-link report from AnimeRepositoryImpl.reportBrokenLink
   * (details screen + player error overlay both end up there).
   * [sourceName] is internal-only in the UI, but this message goes to
   * Amin himself, so naming the source here is the point. The stream
   * URL is reduced to host + path: signed query strings (tokens) are
   * never sent.
   */
  fun enqueueBrokenLink(
    animeId: Int,
    animeTitle: String,
    seasonNumber: Int?,
    episodeNumber: Int,
    sourceName: String?,
    streamUrl: String?,
  ): Boolean {
    val fields = mutableListOf<Pair<String, String>>()
    fields += "عنوان" to animeTitle
    fields += "شناسه انیمه" to animeId.toString()
    if (seasonNumber != null) fields += "فصل" to seasonNumber.toString()
    fields += "قسمت" to episodeNumber.toString()
    if (!sourceName.isNullOrBlank()) fields += "منبع پخش" to sourceName
    hostPathOf(streamUrl)?.let { fields += "لینک پخش (بدون کوئری)" to it }
    return enqueue(
      kind = "broken_link",
      section = "انیمه — گزارش لینک خراب",
      title = "قسمت پخش نشده و کاربر گزارش داده",
      fields = fields,
      detail = "",
    )
  }

  /** Crash / diagnostics log text (Settings rows, auto crash send). */
  fun enqueueLog(kind: String, section: String, detail: String): Boolean {
    val text = detail.trim()
    if (text.isEmpty()) return false
    return enqueue(
      kind = kind,
      section = section,
      title = "",
      fields = emptyList(),
      detail = text,
    )
  }

  /**
   * If the crash logger is ON (the user opted in) and a crash log file
   * exists that has not been queued yet, queue it now. Called on app
   * start, i.e. the first launch after a crash sends the report by
   * itself. The content hash is remembered only after the report is
   * safely persisted in the queue, so a crash is never marked sent
   * before it is stored. When the logger is OFF nothing is sent.
   */
  fun maybeEnqueuePendingCrashLog() {
    val context = appContext ?: return
    if (!CrashLogger.isEnabled(context)) return
    val text = runCatching {
      val file = CrashLogger.logFile(context)
      if (file.exists()) file.readText() else ""
    }.getOrDefault("")
    if (text.isBlank()) return
    val hash = sha256Hex(text)
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.getString(KEY_LAST_CRASH_HASH, null) == hash) return
    val queued = enqueueLog(
      kind = "crash",
      section = "گزارش کرش — ارسال خودکار بعد از باز شدن برنامه",
      detail = text,
    )
    if (queued) prefs.edit().putString(KEY_LAST_CRASH_HASH, hash).apply()
  }

  // ------------------------------------------------------------------
  // Queue
  // ------------------------------------------------------------------

  private fun enqueue(
    kind: String,
    section: String,
    title: String,
    fields: List<Pair<String, String>>,
    detail: String,
  ): Boolean {
    val context = appContext ?: return false
    val item = JSONObject()
      .put("id", UUID.randomUUID().toString())
      .put("kind", kind)
      .put("section", section.take(MAX_FIELD_CHARS))
      .put("title", title.take(MAX_FIELD_CHARS))
      .put(
        "fields",
        JSONArray().apply {
          fields.take(20).forEach { (label, value) ->
            put(
              JSONObject()
                .put("label", label.take(80))
                .put("value", value.take(MAX_FIELD_CHARS)),
            )
          }
        },
      )
      .put("detail", detail.take(MAX_DETAIL_CHARS))
      .put("createdAt", System.currentTimeMillis())
      .put("attempts", 0)
      .put("nextRetryAt", 0L)
    val stored = synchronized(queueLock) {
      val queue = readQueueLocked(context)
      queue.put(item)
      // Cap: drop the oldest reports beyond the cap so a long offline
      // stretch can never grow the file without bound.
      val trimmed = JSONArray()
      val from = maxOf(0, queue.length() - MAX_QUEUED)
      for (i in from until queue.length()) trimmed.put(queue.getJSONObject(i))
      writeQueueLocked(context, trimmed)
    }
    if (stored) flushAsync()
    return stored
  }

  fun flushAsync() {
    if (appContext == null) return
    scope.launch { flush() }
  }

  private suspend fun flush() {
    val context = appContext ?: return
    // One flush at a time; a second trigger while flushing is a no-op
    // (the running flush re-reads the queue after every item).
    if (!flushMutex.tryLock()) return
    try {
      while (true) {
        val item = synchronized(queueLock) {
          val queue = readQueueLocked(context)
          val now = System.currentTimeMillis()
          var due: JSONObject? = null
          for (i in 0 until queue.length()) {
            val candidate = queue.getJSONObject(i)
            if (candidate.optLong("nextRetryAt", 0L) <= now) {
              due = candidate
              break
            }
          }
          due
        } ?: break

        val outcome = sendOne(context, item)
        synchronized(queueLock) {
          val queue = readQueueLocked(context)
          val kept = JSONArray()
          for (i in 0 until queue.length()) {
            val current = queue.getJSONObject(i)
            if (current.optString("id") != item.optString("id")) {
              kept.put(current)
            } else if (outcome is Outcome.Retry) {
              val attempts = current.optInt("attempts", 0) + 1
              current.put("attempts", attempts)
              current.put(
                "nextRetryAt",
                System.currentTimeMillis() + outcome.delayMs(attempts),
              )
              kept.put(current)
            }
            // Outcome.Done / Outcome.Drop: simply not kept.
          }
          writeQueueLocked(context, kept)
        }
        // On a retryable failure stop this flush: the network or the
        // Worker is presumably down, hammering the rest helps nobody.
        if (outcome is Outcome.Retry) break
      }
    } finally {
      flushMutex.unlock()
    }
  }

  private sealed interface Outcome {
    data object Done : Outcome
    data object Drop : Outcome
    data class Retry(val retryAfterMs: Long? = null) : Outcome {
      fun delayMs(attempts: Int): Long {
        retryAfterMs?.let { return it.coerceIn(30_000L, 6 * 60 * 60_000L) }
        // 1, 2, 4, 8 ... minutes, capped at 6 hours.
        val minutes = 1L shl minOf(attempts, 9)
        return minOf(minutes * 60_000L, 6 * 60 * 60_000L)
      }
    }
  }

  private fun sendOne(context: Context, item: JSONObject): Outcome {
    val payload = JSONObject()
      .put("id", item.optString("id"))
      .put("kind", item.optString("kind"))
      .put("section", item.optString("section"))
      .put("title", item.optString("title"))
      .put("fields", item.optJSONArray("fields") ?: JSONArray())
      .put("detail", item.optString("detail"))
      .put("createdAt", item.optLong("createdAt"))
      .put("installId", installId(context))
      .put("appVersion", BuildConfig.VERSION_NAME)
      .put("versionCode", BuildConfig.VERSION_CODE)
      .put("android", Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")")
      .put("device", Build.BRAND + " " + Build.MODEL)
      .toString()

    var retryAfterMs: Long? = null
    for (endpoint in ENDPOINTS) {
      val request = Request.Builder()
        .url(endpoint)
        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()
      try {
        client.newCall(request).execute().use { response ->
          when {
            response.isSuccessful -> return Outcome.Done
            // Definitively invalid: keeping it would block the queue.
            response.code == 400 || response.code == 413 -> return Outcome.Drop
            response.code == 429 -> {
              retryAfterMs = response.header("Retry-After")
                ?.toLongOrNull()?.times(1000L)
              return Outcome.Retry(retryAfterMs)
            }
            // 5xx (incl. 503 bot-not-configured, 502 Telegram down):
            // try the fallback endpoint, then keep for a later retry.
          }
        }
      } catch (_: Exception) {
        // Network failure on this endpoint: try the fallback.
      }
    }
    return Outcome.Retry(retryAfterMs)
  }

  // ------------------------------------------------------------------
  // Storage helpers
  // ------------------------------------------------------------------

  private fun queueFile(context: Context): File = File(context.filesDir, QUEUE_FILE)

  private fun readQueueLocked(context: Context): JSONArray =
    runCatching {
      val file = queueFile(context)
      if (!file.exists()) JSONArray() else JSONArray(file.readText())
    }.getOrDefault(JSONArray())

  private fun writeQueueLocked(context: Context, queue: JSONArray): Boolean =
    runCatching {
      val file = queueFile(context)
      val tmp = File(context.filesDir, QUEUE_FILE + ".tmp")
      tmp.writeText(queue.toString())
      if (!tmp.renameTo(file)) {
        file.writeText(queue.toString())
        tmp.delete()
      }
      true
    }.getOrDefault(false)

  /**
   * Anonymous per-install id (random UUID, no account, no device
   * identifiers). It exists only so the Worker can rate-limit and
   * de-duplicate reports from one install.
   */
  private fun installId(context: Context): String {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.getString(KEY_INSTALL_ID, null)?.let { return it }
    val fresh = UUID.randomUUID().toString()
    prefs.edit().putString(KEY_INSTALL_ID, fresh).apply()
    return fresh
  }

  private fun hostPathOf(url: String?): String? {
    val uri = runCatching { URI(url.orEmpty()) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    val path = uri.rawPath.orEmpty().ifBlank { "/" }
    return host + path
  }

  private fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256")
      .digest(text.toByteArray(Charsets.UTF_8))
      .joinToString("") { byte -> "%02x".format(byte) }
}
