package com.example.data.remote.adult

import android.text.Html
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Hanime.tv guest catalog + WASM-signed handshake client (1.0.17, adults section).
 *
 * Catalog: one unauthenticated full-index dump, cached on disk for 30 min.
 * Streams: AES-256-GCM handshake envelope + web2 signature headers, exactly
 * as the reference implementation describes. Only free (guest) streams are
 * ever requested or returned; anything above 720p is filtered out by the
 * resolver, never offered. No login, no premium, no subtitles on this source.
 *
 * Every suspend function returns a [NetworkResult] (or null) and never
 * throws, except for coroutine cancellation, which is rethrown.
 */
internal const val CHROME_USER_AGENT =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

private const val HANIME_ORIGIN = "https://hanime.tv"
private const val CATALOG_URL = "https://guest.freeanimehentai.net/api/v11/search_hvs"
private const val CSRF_URL = "https://ct.hanime.tv/csrf-token"
private const val HANDSHAKE_URL = "https://auth.hanime.tv/api/v11/handshake"
private const val CATALOG_CACHE_FILE = "hanime_catalog.json"
private const val CATALOG_TTL_MS = 30L * 60L * 1000L
private const val PROBE_TIMEOUT_MS = 8_000L
private const val REFRESH_THROTTLE_MS = 60_000L
// 1.0.22: per-attempt cap for one stream-URL probe (HEAD, then a 1-byte
// Range GET). Links are probed concurrently, so the whole round costs
// ~two attempts worst case, never one timeout per link in series.
private const val PROBE_STREAM_TIMEOUT_MS = 6_000L

// Handshake envelope constants from the reference implementation.
private const val HANDSHAKE_KEY_MATERIAL = "htv-insecure-handshake-v1"
private const val HANDSHAKE_AAD = "htv-insecure-v1"
private const val HANDSHAKE_DIRECTIVE = "htv_player_handshake"

data class HanimeItem(
  val id: Int,
  val slug: String,
  val name: String,
  val searchTitles: String,
  val description: String,
  val brand: String,
  val coverUrl: String,
  val posterUrl: String,
  val createdAtUnix: Long,
  val releasedAtUnix: Long,
  val tags: List<String>,
  val views: Long,
  val likes: Long,
)

data class HanimeStream(
  val height: Int,
  val src: String,
  val label: String,
  val isGuestAllowed: Boolean,
)

class HanimeApiClient(
  private val okHttpClient: OkHttpClient,
  private val cacheDir: File,
) {
  private var inMemoryCatalog: List<HanimeItem>? = null
  private var inMemoryCatalogAtMs: Long = 0L

  // 1.0.88: stale-while-revalidate. Past the 30-min TTL the
  // first unlock/search used to block on the 4.5 MB catalog
  // download (the most timeout-prone adult request, with a
  // retry). A stale catalog is now served immediately and
  // refreshed in the background, single-flight and throttled,
  // so the next load is fresh. No cache at all still blocks —
  // there is nothing honest to show before the first download.
  private val refreshScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var refreshJob: Job? = null
  private var lastRefreshAttemptMs: Long = 0L

  @Synchronized
  private fun kickCatalogRefresh() {
    val now = System.currentTimeMillis()
    if (refreshJob?.isActive == true) return
    if (now - lastRefreshAttemptMs < REFRESH_THROTTLE_MS) return
    lastRefreshAttemptMs = now
    refreshJob =
      refreshScope.launch {
        try {
          fetchCatalog(forceRefresh = true)
        } catch (_: Exception) {
          // Stale cache stays; a later load retries.
        }
      }
  }

  /** In-memory catalog from the last successful [fetchCatalog], if any. */
  fun cachedCatalog(): List<HanimeItem>? = inMemoryCatalog

  /**
   * fix212: manual-refresh catalog fetch. Forces a fresh
   * download, but shares the SWR throttle: a refresh attempt
   * (background or manual) inside [REFRESH_THROTTLE_MS] makes
   * this answer from cache/SWR instead, so hammering refresh
   * cannot re-download the 4.5 MB catalog repeatedly.
   */
  suspend fun fetchCatalogManual(): NetworkResult<List<HanimeItem>> {
    val claimed =
      synchronized(this) {
        val now = System.currentTimeMillis()
        if (refreshJob?.isActive == true ||
          now - lastRefreshAttemptMs < REFRESH_THROTTLE_MS
        ) {
          false
        } else {
          lastRefreshAttemptMs = now
          true
        }
      }
    return fetchCatalog(forceRefresh = claimed)
  }

  /**
   * Full catalog dump. Serves the in-memory or on-disk cache while it is
   * fresh (30 min); on a network failure with a fresh disk cache the cache
   * is returned instead of an error.
   */
  suspend fun fetchCatalog(forceRefresh: Boolean = false): NetworkResult<List<HanimeItem>> {
    // 1.0.46: time the catalog fetch for the diagnostics log — it is
    // the biggest adult request (4.5 MB) and the most timeout-prone.
    val startMs = System.currentTimeMillis()
    if (!forceRefresh) {
      val now = System.currentTimeMillis()
      // fix266: an empty catalog is a blocked shell, never a
      // cache hit — treat it as no cache at all.
      val memory = inMemoryCatalog?.takeIf { it.isNotEmpty() }
      if (memory != null && now - inMemoryCatalogAtMs < CATALOG_TTL_MS) {
        DiagLogger.log("FEED", "source=HANIME result=CACHE n=${memory.size} ms=${System.currentTimeMillis() - startMs}")
        return NetworkResult.Success(memory, fromCache = true)
      }
      // fix212: a stale memory copy answers + SWR at once —
      // re-reading/parsing the same stale 4.5 MB disk file on
      // every details/search call until the refresh lands was
      // pure waste (the disk copy is never newer than memory
      // in this process: both are written together).
      if (memory != null) {
        DiagLogger.log("FEED", "source=HANIME result=STALE-SWR n=${memory.size} ms=${System.currentTimeMillis() - startMs}")
        kickCatalogRefresh()
        return NetworkResult.Success(memory, fromCache = true)
      }
      val disk = readDiskCache()
      if (disk != null && now - disk.second < CATALOG_TTL_MS) {
        inMemoryCatalog = disk.first
        inMemoryCatalogAtMs = disk.second
        DiagLogger.log("FEED", "source=HANIME result=CACHE n=${disk.first.size} ms=${System.currentTimeMillis() - startMs}")
        return NetworkResult.Success(disk.first, fromCache = true)
      }
      // 1.0.88: stale cache (memory or disk, any age) answers
      // now; the refresh runs behind it.
      val stale = memory ?: disk?.first
      if (stale != null) {
        inMemoryCatalog = stale
        inMemoryCatalogAtMs =
          if (memory != null) inMemoryCatalogAtMs else disk!!.second
        DiagLogger.log("FEED", "source=HANIME result=STALE-SWR n=${stale.size} ms=${System.currentTimeMillis() - startMs}")
        kickCatalogRefresh()
        return NetworkResult.Success(stale, fromCache = true)
      }
    }
    return try {
      val request =
        Request.Builder()
          .url(CATALOG_URL)
          .header("Accept", "application/json")
          .header("Origin", HANIME_ORIGIN)
          .header("Referer", "$HANIME_ORIGIN/")
          .header("User-Agent", CHROME_USER_AGENT)
          .build()
      val body = fetchCatalogBody(request)
      val items = parseCatalogJson(body)
      if (items.isEmpty()) {
        // fix266: a 200 with no data is a blocked shell. It is
        // never cached (memory or disk, so a healthy disk cache
        // is not overwritten) and answers Error so the WP
        // fallback and the next attempt can run.
        DiagLogger.log("FEED", "source=HANIME result=EMPTY ms=${System.currentTimeMillis() - startMs}")
        return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
      DiagLogger.log("FEED", "source=HANIME result=OK n=${items.size} ms=${System.currentTimeMillis() - startMs}")
      inMemoryCatalog = items
      inMemoryCatalogAtMs = System.currentTimeMillis()
      try {
        cacheDir.mkdirs()
        File(cacheDir, CATALOG_CACHE_FILE).writeText(body)
      } catch (_: Exception) {
        // Disk cache is best effort; the parsed items are already in memory.
      }
      NetworkResult.Success(items)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val fallback = readDiskCache()
      if (fallback != null) {
        // 1.0.43: serve a STALE disk cache (any age) instead of an
        // empty section when the network fails on a slow proxy — the
        // 4.5 MB dump is the most timeout-prone adult request, and
        // yesterday's titles beat no titles. fromCache marks it.
        inMemoryCatalog = fallback.first
        inMemoryCatalogAtMs = fallback.second
        DiagLogger.log("FEED", "source=HANIME result=STALE n=${fallback.first.size} err=${e::class.simpleName} ms=${System.currentTimeMillis() - startMs}")
        NetworkResult.Success(fallback.first, fromCache = true)
      } else {
        DiagLogger.log("FEED", "source=HANIME result=FAIL err=${e::class.simpleName} ms=${System.currentTimeMillis() - startMs}")
        NetworkResult.Error(mapFailure(e))
      }
    }
  }

  /**
   * 1.0.43: one retry on timeout ONLY — the 4.5 MB catalog is the
   * most timeout-prone adult request on a slow proxy. Other failures
   * (no internet, HTTP errors) are not retried; they fall through
   * to the stale-cache fallback above.
   */
  private suspend fun fetchCatalogBody(request: Request): String {
    return try {
      okHttpClient.fetchTextCancellable(request)
    } catch (e: SocketTimeoutException) {
      okHttpClient.fetchTextCancellable(request)
    }
  }

  /** Optional CSRF token; null on any failure. Never blocks the handshake. */
  suspend fun fetchCsrfToken(): String? {
    return try {
      val request =
        Request.Builder()
          .url(CSRF_URL)
          .header("Accept", "application/json")
          .header("Origin", HANIME_ORIGIN)
          .header("Referer", "$HANIME_ORIGIN/")
          .header("User-Agent", CHROME_USER_AGENT)
          .build()
      val body = okHttpClient.fetchTextCancellable(request)
      JSONObject(body).optString("csrf_token").takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Signed handshake for one title slug. Returns only `kind == "normal"`
   * sources; relative `src` values are resolved against hanime.tv.
   * A null [csrfToken] is fine — the header is simply omitted.
   */
  suspend fun handshakeStreams(
    slug: String,
    signature: String,
    time: String,
    csrfToken: String?,
  ): NetworkResult<List<HanimeStream>> {
    return try {
      val token = buildHandshakeToken(slug)
      val bodyJson = JSONObject().put("token", token).toString()
      val requestBuilder =
        Request.Builder()
          .url(HANDSHAKE_URL)
          .header("Content-Type", "application/json")
          .header("Accept", "application/json")
          .header("Origin", HANIME_ORIGIN)
          .header("Referer", "$HANIME_ORIGIN/")
          .header("User-Agent", CHROME_USER_AGENT)
          .header("x-signature-version", "web2")
          .header("x-signature", signature)
          .header("x-time", time)
      if (csrfToken != null) {
        requestBuilder.header("x-csrf-token", csrfToken)
      }
      val request =
        requestBuilder
          .post(bodyJson.toRequestBody("application/json".toMediaType()))
          .build()
      val response = okHttpClient.executeCancellable(request)
      val envelopeToken =
        response.use {
          if (!it.isSuccessful) throw HttpStatusException(it.code)
          it.header("x-token")
        }
      NetworkResult.Success(decryptHandshakeResponse(envelopeToken))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * Reachability probe for the VPN gate: a 1-byte Range request against the
   * guest dump. True only on HTTP 200/206 within 8 s.
   */
  suspend fun probeReachability(): Boolean {
    return try {
      val request =
        Request.Builder()
          .url(CATALOG_URL)
          .header("Range", "bytes=0-0")
          .header("User-Agent", CHROME_USER_AGENT)
          .build()
      val response =
        withTimeoutOrNull(PROBE_TIMEOUT_MS) {
          okHttpClient.executeCancellable(request)
        } ?: return false
      response.use { it.code == 200 || it.code == 206 }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      false
    }
  }

  /**
   * 1.0.22: liveness probe for one handshake stream URL. HEAD first
   * (cheap, no body); when the host rejects HEAD, a 1-byte Range GET —
   * the same request ExoPlayer will make — decides. True only on HTTP
   * 2xx (HEAD) or 200/206 (Range GET) within [PROBE_STREAM_TIMEOUT_MS]
   * per attempt. Same Referer + Chrome UA the player sends, so a
   * Cloudflare challenge that would kill playback also fails the probe.
   * Never throws (except coroutine cancellation): any failure means
   * "dead".
   */
  suspend fun probeStreamUrl(url: String): Boolean {
    return try {
      val headRequest =
        Request.Builder()
          .url(url)
          .head()
          .header("Referer", "$HANIME_ORIGIN/")
          .header("User-Agent", CHROME_USER_AGENT)
          .build()
      val headOk =
        withTimeoutOrNull(PROBE_STREAM_TIMEOUT_MS) {
          okHttpClient.executeCancellable(headRequest)
        }?.use { it.isSuccessful } ?: false
      if (headOk) return true
      val rangeRequest =
        Request.Builder()
          .url(url)
          .header("Range", "bytes=0-0")
          .header("Referer", "$HANIME_ORIGIN/")
          .header("User-Agent", CHROME_USER_AGENT)
          .build()
      withTimeoutOrNull(PROBE_STREAM_TIMEOUT_MS) {
        okHttpClient.executeCancellable(rangeRequest)
      }?.use { it.code == 200 || it.code == 206 } ?: false
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      false
    }
  }

  private fun readDiskCache(): Pair<List<HanimeItem>, Long>? {
    return try {
      val file = File(cacheDir, CATALOG_CACHE_FILE)
      if (!file.exists()) return null
      // fix266: an empty disk catalog (written before this fix)
      // is no cache at all.
      parseCatalogJson(file.readText())
        .takeIf { it.isNotEmpty() }
        ?.let { it to file.lastModified() }
    } catch (_: Exception) {
      null
    }
  }

  private fun parseCatalogJson(text: String): List<HanimeItem> {
    val root = JSONObject(text)
    val data = root.optJSONArray("data") ?: JSONArray()
    val out = ArrayList<HanimeItem>(data.length())
    for (i in 0 until data.length()) {
      val obj = data.optJSONObject(i) ?: continue
      val tagsJson = obj.optJSONArray("tags")
      val tags = ArrayList<String>()
      if (tagsJson != null) {
        for (j in 0 until tagsJson.length()) {
          val tag = tagsJson.optString(j)
          if (tag.isNotBlank()) tags.add(tag)
        }
      }
      out.add(
        HanimeItem(
          id = obj.optInt("id", 0),
          slug = obj.optString("slug"),
          name = obj.optString("name"),
          searchTitles = obj.optString("search_titles"),
          description = stripHtml(obj.optString("description")),
          brand = obj.optString("brand"),
          coverUrl = obj.optString("cover_url"),
          posterUrl = obj.optString("poster_url"),
          createdAtUnix = obj.optLong("created_at_unix"),
          releasedAtUnix = obj.optLong("released_at_unix"),
          tags = tags,
          views = obj.optLong("views"),
          likes = obj.optLong("likes"),
        ),
      )
    }
    return out
  }

  private fun stripHtml(raw: String): String {
    if (raw.isBlank()) return ""
    return try {
      Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString().trim()
    } catch (_: Exception) {
      raw.replace(Regex("<[^>]*>"), "").trim()
    }
  }

  /**
   * AES-256-GCM envelope: key = SHA-256 of the literal handshake string,
   * AAD = the literal AAD string, random 12-byte IV, 128-bit tag appended
   * by the cipher. The envelope JSON is base64url-encoded as the token.
   */
  private fun buildHandshakeToken(slug: String): String {
    val keyBytes =
      MessageDigest.getInstance("SHA-256")
        .digest(HANDSHAKE_KEY_MATERIAL.toByteArray(Charsets.UTF_8))
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val plaintext =
      JSONObject()
        .put("timestamp_unix", System.currentTimeMillis() / 1000L)
        .put("directive", HANDSHAKE_DIRECTIVE)
        .put("slug", slug)
        .toString()
        .toByteArray(Charsets.UTF_8)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
      Cipher.ENCRYPT_MODE,
      SecretKeySpec(keyBytes, "AES"),
      GCMParameterSpec(128, iv),
    )
    cipher.updateAAD(HANDSHAKE_AAD.toByteArray(Charsets.UTF_8))
    val cipherWithTag = cipher.doFinal(plaintext)
    val ciphertext = cipherWithTag.copyOfRange(0, cipherWithTag.size - 16)
    val tag = cipherWithTag.copyOfRange(cipherWithTag.size - 16, cipherWithTag.size)
    val envelope =
      JSONObject()
        .put("v", 1)
        .put("alg", "AES-256-GCM")
        .put("iv", base64Url(iv))
        .put("tag", base64Url(tag))
        .put("data", base64Url(ciphertext))
        .toString()
    return base64Url(envelope.toByteArray(Charsets.UTF_8))
  }

  private fun decryptHandshakeResponse(envelopeToken: String?): List<HanimeStream> {
    val token = envelopeToken?.takeIf { it.isNotBlank() }
      ?: throw IllegalStateException("Missing x-token header")
    val envelopeJson =
      JSONObject(String(base64UrlDecode(token), Charsets.UTF_8))
    val iv = base64UrlDecode(envelopeJson.getString("iv"))
    val tag = base64UrlDecode(envelopeJson.getString("tag"))
    val data = base64UrlDecode(envelopeJson.getString("data"))
    val keyBytes =
      MessageDigest.getInstance("SHA-256")
        .digest(HANDSHAKE_KEY_MATERIAL.toByteArray(Charsets.UTF_8))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
      Cipher.DECRYPT_MODE,
      SecretKeySpec(keyBytes, "AES"),
      GCMParameterSpec(128, iv),
    )
    cipher.updateAAD(HANDSHAKE_AAD.toByteArray(Charsets.UTF_8))
    val plaintext = cipher.doFinal(data + tag)
    val root = JSONObject(String(plaintext, Charsets.UTF_8))
    val sources = root.optJSONArray("sources") ?: JSONArray()
    val out = ArrayList<HanimeStream>()
    for (i in 0 until sources.length()) {
      val source = sources.optJSONObject(i) ?: continue
      if (source.optString("kind") != "normal") continue
      val rawSrc = source.optString("src")
      if (rawSrc.isBlank()) continue
      val src =
        if (rawSrc.startsWith("http://") || rawSrc.startsWith("https://")) {
          rawSrc
        } else {
          URL(URL(HANIME_ORIGIN), rawSrc).toString()
        }
      out.add(
        HanimeStream(
          height = source.optInt("height", 0),
          src = src,
          label = source.optString("label"),
          // Absent flag means the guest handshake served it, so it is playable.
          isGuestAllowed = source.optBoolean("is_guest_allowed", true),
        ),
      )
    }
    return out
  }

  // android.util.Base64 (not java.util.Base64): minSdk is 24, and
  // java.util.Base64 needs API 26+ without desugaring.
  private fun base64Url(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

  private fun base64UrlDecode(text: String): ByteArray =
    Base64.decode(text, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

  private fun mapFailure(e: Exception): NetworkFailure =
    when (e) {
      is UnknownHostException -> NetworkFailure.NoInternet(e)
      is SocketTimeoutException -> NetworkFailure.Timeout(e)
      is HttpStatusException ->
        when (e.code) {
          404 -> NetworkFailure.NotFound(e)
          429 -> NetworkFailure.RateLimited(null, e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is JSONException -> NetworkFailure.ParsingError(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }
}
