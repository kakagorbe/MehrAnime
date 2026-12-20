package com.example.data.remote.common

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.BuildConfig
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLException
import okhttp3.Request
import okhttp3.Interceptor
import okhttp3.Response

/** Attempts slower than this are flagged SLOW in the log. */
private const val SLOW_MS = 10_000L

/**
 * 1.0.46: on-device diagnostics logger — the answer to "it works from
 * the VM but not on the phone". Amin's vc-46 phone report (2026-12-04):
 * VPN ON (Sweden), bypass active, feeds load, but ALL adult posters
 * stay black and the app gets very laggy while images try to load.
 * The VM proves every thumb URL and CDN is fine, so the failure is on
 * the phone leg — invisible from here. This logger records, on the
 * phone, what the next diagnosis needs: per-image attempts (route,
 * duration, result), VPN-detection outcomes, worker decisions, and
 * per-source feed outcomes (why a row vanished).
 *
 * Privacy, plainly: the log NEVER contains passwords, tokens, worker
 * addresses, or full URL query strings (search text and titles can
 * hide in queries) — only host + path. The adults-section password
 * and every key stay out of it. Error lines use [errLabel]: a fixed
 * label plus a sanitized message (URLs, hosts, IPs and long tokens
 * stripped), never the raw exception text — OkHttp messages embed
 * the full request URL, worker address included.
 *
 * OFF by default (same agreement as CrashLogger): the user turns it
 * on in Settings only while debugging. When OFF, [log] is a no-op —
 * zero overhead, nothing recorded. The buffer is an in-memory ring
 * of the last [MAX_EVENTS] lines; the Settings toggle OFF auto-saves
 * it to Downloads first, and the "save" row writes it on demand.
 * Format (one line per event, grep-able):
 * `08:41:02.123 IMG host=img.freepornvideos.xxx path=/93677000/.../1.jpg route=DIRECT ms=1204 result=200`
 * `08:41:02.123 IMG host=... path=... route=WORKER ms=60000 result=FAIL err=SocketTimeout:timeout SLOW`
 * `08:41:02.123 FEED source=FPV-BRAZZERS result=TIMEOUT ms=20000`
 * `08:41:02.123 VPN check country=SE bypass=true ms=420`
 */
object DiagLogger {
  const val FILE_NAME = "diag-log.txt"
  private const val PREFS_NAME = "diag_logger_prefs"
  private const val KEY_ENABLED = "diag_log_enabled"
  private const val MAX_EVENTS = 500
  private const val PUBLIC_FILE_PREFIX = "mehr-anime-diag-"
  private const val MAX_KEPT_LOGS = 3

  @Volatile
  var enabled = false
    private set

  private val lock = Any()
  private val events = ArrayDeque<String>()

  /** Reads the persisted flag once at app start (MehrAnimeApp). */
  fun init(context: Context) {
    enabled = isEnabled(context)
  }

  /** Synchronous read — safe from Application.onCreate. Default OFF. */
  fun isEnabled(context: Context): Boolean =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .getBoolean(KEY_ENABLED, false)

  /**
   * Called from the Settings toggle. ON clears the buffer for a fresh
   * capture; OFF auto-saves what was captured to Downloads first, so
   * turning it off preserves the evidence instead of dropping it.
   * The flag is persisted first, so an init() in a fresh process sees
   * the new value.
   */
  fun setEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit().putBoolean(KEY_ENABLED, enabled).apply()
    this.enabled = enabled
    if (enabled) {
      clear()
    } else {
      runCatching { saveToDownloads(context) }
    }
  }

  /** Thread-safe append; a no-op when the logger is OFF. */
  fun log(tag: String, message: String) {
    if (!enabled) return
    // A fresh formatter per call: SimpleDateFormat is not thread-safe
    // and this runs on many threads (Coil, OkHttp, coroutines).
    val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    val line = "$time $tag $message"
    synchronized(lock) {
      if (events.size >= MAX_EVENTS) events.removeFirst()
      events.addLast(line)
    }
  }

  fun clear() {
    synchronized(lock) { events.clear() }
  }

  fun snapshot(): List<String> = synchronized(lock) { events.toList() }

  /**
   * Host + path of a URL — never the query string (search text and
   * titles can hide in queries), never credentials, never the
   * fragment. "?" when the URL does not parse.
   */
  fun hostPath(url: String?): Pair<String, String> {
    val uri = runCatching { URI(url.orEmpty()) }.getOrNull()
    val host = uri?.host?.lowercase().orEmpty().ifBlank { "?" }
    val path = uri?.rawPath.orEmpty().ifBlank { "/" }
    return host to path
  }

  /**
   * fix264: readable error name for `err=` log fields. The old
   * `e::class.simpleName` is useless in release builds — R8 obfuscates
   * app classes AND the OkHttp/JDK subclasses it renames, so vc149's
   * phone log showed `err=ua4` for the xnxx/tube8 detail failures and
   * a bare `err=IOException` elsewhere: no way to tell a timeout from
   * an SSL or connect failure. instanceof checks are not affected by
   * obfuscation, so known IOException types map to fixed labels.
   * Order matters: SocketTimeoutException is an InterruptedIOException,
   * so it is checked first. Anything else is OtherIO (e.g.
   * SocketException "Connection reset", UnknownServiceException
   * cleartext) — the sanitized message after the colon says which.
   * Public so AdultWorker/AdultProxyBackup use it for their
   * `err=` fields too (fix264).
   */
  fun errLabel(e: IOException): String {
    val label =
      when (e) {
        is UnknownHostException -> "UnknownHost"
        is SocketTimeoutException -> "SocketTimeout"
        is ConnectException -> "Connect"
        is SSLException -> "SSL"
        is EOFException -> "EOF"
        is InterruptedIOException -> "InterruptedIO"
        is ProtocolException -> "Protocol"
        else -> "OtherIO"
      }
    val message = safeErrMessage(e.message)
    return if (message.isEmpty()) label else "$label:$message"
  }

  // Sanitizer patterns for safeErrMessage, applied in declaration
  // order there. Compiled once; only ever run on a failure.
  private val ERR_URL_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
  private val ERR_BRACE_REGEX = Regex("\\{[^}]*\\}")
  // Authorization/Cookie consume to end of message: their value is
  // multi-word ("Bearer <token>", "a=1; b=2") and a single-token
  // redaction would leave the actual secret behind.
  private val ERR_HEADER_REGEX =
    Regex("\\b(authorization|cookie)\\b\\s*[:=][\\s\\S]*", RegexOption.IGNORE_CASE)
  private val ERR_BEARER_REGEX = Regex("\\bbearer\\s+\\S+", RegexOption.IGNORE_CASE)
  private val ERR_SECRET_REGEX =
    Regex(
      "\\b(password|passwd|token|secret|api[-_]?key)\\b\\s*[:=]\\s*\\S+",
      RegexOption.IGNORE_CASE,
    )
  private val ERR_USERINFO_REGEX = Regex("[^\\s/@]+(?::[^\\s/@]*)?@")
  private val ERR_HOST_KV_REGEX =
    Regex("\\b(hostAddress|proxy|host|address)\\s*=\\s*[^\\s,]+", RegexOption.IGNORE_CASE)
  private val ERR_HOST_AFTER_REGEX =
    Regex(
      "\\b(communication to|resolve host|connect to|connected to)\\s+\"?[A-Za-z0-9_.-]+\"?",
      RegexOption.IGNORE_CASE,
    )
  private val ERR_IPV4_REGEX = Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?\\b")
  private val ERR_IPV6_REGEX = Regex("\\[[0-9a-fA-F:]+\\](:\\d+)?")
  private val ERR_HOSTNAME_REGEX = Regex("\\b[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+\\b")
  private val ERR_PATH_REGEX = Regex("/\\S*")
  private val ERR_QUERY_REGEX = Regex("\\?\\S*")
  private val ERR_HEX_REGEX = Regex("0x[0-9a-fA-F]+")
  private val ERR_LONG_TOKEN_REGEX = Regex("[A-Za-z0-9_-]{24,}")
  private val ERR_LONG_NUMBER_REGEX = Regex("\\b\\d{6,}\\b")
  private val ERR_PORT_REGEX = Regex(":\\d+")
  private val ERR_UNSAFE_CHAR_REGEX = Regex("[^A-Za-z0-9 ._-]")
  private val ERR_SPACE_REGEX = Regex("\\s+")

  /**
   * Short, log-safe form of an exception message: one token (spaces
   * become "_", max 60 chars) with anything identifying stripped —
   * URLs and paths/queries (titles and tokens hide there), hostnames
   * (a wrapped request's host IS the worker address), IPs, userinfo,
   * secret key=value pairs, bearer tokens, long tokens/numbers and
   * ports. What survives is the diagnostic part: "Connection_reset",
   * "Read_timed_out", "SSL_handshake_aborted_...". A message that is
   * only a host/IP/URL sanitizes to "" and the label stands alone.
   */
  private fun safeErrMessage(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    var s = raw.trim()
    s = ERR_URL_REGEX.replace(s, "url")
    s = ERR_BRACE_REGEX.replace(s, " ")
    s = ERR_HEADER_REGEX.replace(s) { "${it.groupValues[1]}=redacted" }
    s = ERR_BEARER_REGEX.replace(s, "bearer redacted")
    s = ERR_SECRET_REGEX.replace(s) { "${it.groupValues[1]}=redacted" }
    s = ERR_USERINFO_REGEX.replace(s, "redacted@")
    s = ERR_HOST_KV_REGEX.replace(s) { "${it.groupValues[1]}=redacted" }
    s = ERR_HOST_AFTER_REGEX.replace(s) { "${it.groupValues[1]} host" }
    s = ERR_IPV4_REGEX.replace(s, "ip")
    s = ERR_IPV6_REGEX.replace(s, "ip")
    s = ERR_HOSTNAME_REGEX.replace(s, "host")
    s = ERR_PATH_REGEX.replace(s, " ")
    s = ERR_QUERY_REGEX.replace(s, " ")
    s = ERR_HEX_REGEX.replace(s, "hex")
    s = ERR_LONG_TOKEN_REGEX.replace(s, "redacted")
    s = ERR_LONG_NUMBER_REGEX.replace(s, "num")
    s = ERR_PORT_REGEX.replace(s, "")
    s = ERR_UNSAFE_CHAR_REGEX.replace(s, " ")
    s = ERR_SPACE_REGEX.replace(s, " ").trim().replace(' ', '_').trim('_', '.')
    s = s.take(60).trimEnd('_', '.')
    return if (s in setOf("host", "ip", "url", "redacted", "num", "hex")) "" else s
  }

  /** Route a URL would take: PROXY for the four Cloudflare-blocked
   * sources, WORKER for other adult hosts, DIRECT otherwise
   * (VPN bypass / normal anime). */
  fun routeDescription(url: String?): String {
    val host = runCatching { URI(url.orEmpty()).host }.getOrNull()
    return when {
      AdultWorkerManager.bypassActive -> "DIRECT"
      AdultHosts.isProxyHost(host) -> "PROXY"
      AdultHosts.isWorkerHost(host) -> "WORKER"
      else -> "DIRECT"
    }
  }

  /** Route a live request took (tag set by the worker interceptor). */
  fun routeOf(request: Request): String =
    when {
      request.tag(AdultOriginalRequest::class.java) != null -> "WORKER"
      AdultHosts.isProxyHost(request.url.host) &&
        !AdultWorkerManager.bypassActive -> "PROXY"
      else -> "DIRECT"
    }

  /** Original adult URL of a wrapped request, else the request URL. */
  fun originalUrl(request: Request): String =
    request.tag(AdultOriginalRequest::class.java)?.url ?: request.url.toString()

  fun logFile(context: Context): File = File(context.filesDir, FILE_NAME)

  /**
   * The newest public diagnostics file in Downloads, if any — the
   * file the Settings share row sends. Never throws.
   */
  fun latestPublicLogUri(context: Context): Uri? =
    runCatching {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@runCatching null
      val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
      context.contentResolver.query(
        collection,
        arrayOf(MediaStore.Downloads._ID),
        "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
        arrayOf("$PUBLIC_FILE_PREFIX%"),
        "${MediaStore.Downloads.DATE_ADDED} DESC",
      )?.use { cursor ->
        if (cursor.moveToFirst()) {
          Uri.withAppendedPath(collection, cursor.getLong(0).toString())
        } else {
          null
        }
      }
    }.getOrNull()

  /**
   * Writes the buffered events to a timestamped file in the public
   * Downloads folder (MediaStore, API 29+ — no permission needed for
   * the app's own files), plus a latest-only internal copy the share
   * row falls back to. Keeps the latest [MAX_KEPT_LOGS] public files.
   * Returns the public file name, or null when there is nothing to
   * save or the write failed. Never throws.
   */
  fun saveToDownloads(context: Context): String? {
    return runCatching {
      val lines = snapshot()
      if (lines.isEmpty()) return@runCatching null
      val now = Date()
      val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
      val text = buildString {
        append(header(context))
        appendLine("events: ${lines.size} (max $MAX_EVENTS, oldest dropped first)")
        appendLine("---")
        lines.forEach { appendLine(it) }
      }
      runCatching { logFile(context).writeText(text) }
      val fileName = "$PUBLIC_FILE_PREFIX$stamp.txt"
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, fileName)
          put(MediaStore.Downloads.MIME_TYPE, "text/plain")
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = resolver.insert(collection, values) ?: return@runCatching null
        resolver.openOutputStream(uri)?.use { out ->
          out.write(text.toByteArray(Charsets.UTF_8))
        } ?: return@runCatching null
        prunePublicLogs(context)
      } else {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
          ?: return@runCatching null
        File(dir, fileName).writeText(text)
      }
      fileName
    }.getOrNull()
  }

  private fun header(context: Context): String {
    val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    val workerStatus = AdultWorkerManager.statusFlow.value
    return buildString {
      appendLine("Mehr Anime diagnostics log")
      appendLine("time: $time")
      appendLine("app: ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})")
      appendLine("android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
      appendLine("device: ${Build.BRAND} ${Build.MODEL}")
      appendLine(
        "worker: hasWorker=${workerStatus.hasWorker} count=${workerStatus.workerCount} " +
          "bypass=${AdultWorkerManager.bypassActive} proxyBackup=four-sources",
      )
    }
  }

  private fun prunePublicLogs(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    context.contentResolver.query(
      collection,
      arrayOf(MediaStore.Downloads._ID),
      "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
      arrayOf("$PUBLIC_FILE_PREFIX%"),
      "${MediaStore.Downloads.DATE_ADDED} DESC",
    )?.use { cursor ->
      var index = 0
      while (cursor.moveToNext()) {
        if (index >= MAX_KEPT_LOGS) {
          context.contentResolver.delete(
            Uri.withAppendedPath(collection, cursor.getLong(0).toString()),
            null,
            null,
          )
        }
        index++
      }
    }
  }
}

/**
 * 1.0.46: logs EVERY image attempt on the dedicated image client
 * (NetworkModule): host + path (never the query), the route
 * actually used, duration, HTTP code or exception class.
 * A SLOW flag marks attempts over 10 s — a hung phone leg shows up
 * as SLOW/FAIL lines, not silence. Coil's disk-cache hits never
 * reach the network, so they log nothing (a cached poster is fast
 * by definition, not the mystery).
 */
class DiagImageNetworkInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val (host, path) = DiagLogger.hostPath(DiagLogger.originalUrl(request))
    val startMs = System.currentTimeMillis()
    return try {
      val response = chain.proceed(request)
      val ms = System.currentTimeMillis() - startMs
      DiagLogger.log(
        "IMG",
        "host=$host path=$path route=${DiagLogger.routeOf(request)} " +
          "ms=$ms result=${response.code}${if (ms > SLOW_MS) " SLOW" else ""}",
      )
      response
    } catch (e: IOException) {
      val ms = System.currentTimeMillis() - startMs
      DiagLogger.log(
        "IMG",
        "host=$host path=$path route=${DiagLogger.routeOf(request)} " +
          "ms=$ms result=FAIL err=${DiagLogger.errLabel(e)}${if (ms > SLOW_MS) " SLOW" else ""}",
      )
      throw e
    }
  }
}

/**
 * 1.0.46: logs worker decisions on the shared streaming client — but
 * ONLY for adult hosts, ONLY failures (HTTP >= 400 or IOException)
 * and the FIRST success per host per session, so the log is not
 * flooded by normal anime traffic. Image URLs are skipped here:
 * their paths end in an image extension and the IMG lines already
 * cover them (the image client inherits this interceptor through
 * newBuilder, so without the skip one failed poster would be two
 * lines). Route is WORKER, PROXY (four blocked sources) or DIRECT (VPN bypass).
 */
class DiagAdultNetworkInterceptor : Interceptor {
  private val seenHosts = Collections.synchronizedSet(mutableSetOf<String>())

  private val imageExtensions =
    setOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".svg", ".ico")

  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val original = DiagLogger.originalUrl(request)
    val (h, path) = DiagLogger.hostPath(original)
    if (!AdultHosts.isAdultHost(h)) return chain.proceed(request)
    if (imageExtensions.any { path.lowercase().endsWith(it) }) {
      return chain.proceed(request)
    }
    val startMs = System.currentTimeMillis()
    return try {
      val response = chain.proceed(request)
      val ms = System.currentTimeMillis() - startMs
      val route = DiagLogger.routeOf(request)
      val slow = if (ms > SLOW_MS) " SLOW" else ""
      if (response.code >= 400) {
        DiagLogger.log(
          "NET",
          "host=$h path=$path route=$route ms=$ms result=${response.code}$slow",
        )
      } else if (seenHosts.add(h)) {
        DiagLogger.log(
          "NET",
          "host=$h path=$path route=$route ms=$ms result=${response.code} first-ok",
        )
      }
      response
    } catch (e: IOException) {
      val ms = System.currentTimeMillis() - startMs
      DiagLogger.log(
        "NET",
        "host=$h path=$path route=${DiagLogger.routeOf(request)} " +
          "ms=$ms result=FAIL err=${DiagLogger.errLabel(e)}${if (ms > SLOW_MS) " SLOW" else ""}",
      )
      throw e
    }
  }
}
