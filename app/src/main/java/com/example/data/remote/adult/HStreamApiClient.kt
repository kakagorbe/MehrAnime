package com.example.data.remote.adult

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * HStream fallback client (1.0.25, adults section).
 *
 * Laravel + Livewire site, session-aware: search (GET form only —
 * POST to /search 419s on CSRF) -> per-episode video page
 * (`/hentai/<slug>-N`) -> hidden `e_id` + `XSRF-TOKEN` cookie ->
 * POST `/player/api` (JSON + the four headers below) -> DASH
 * manifests at `<domain>/<stream_url>/720/manifest.mpd`, one per
 * stream domain, in the API's own order (Asia domains after them).
 * The matching English subtitle file is
 * `<domain>/<stream_url>/eng.ass` — a real separate subtitle, the
 * only adult source that has one.
 *
 * PLAYBACK-ONLY: the links are DASH manifests. The download worker
 * handles direct files and HLS only, so these links must never be
 * handed to it — the resolver marks them with source HSTREAM and
 * leaves `downloadUrl` null, and the integration worker disables
 * downloads/ADM for that source.
 * 720p only: the 1080p manifest exists but is never built or offered.
 *
 * The XSRF token MUST be URL-decoded before sending: the raw
 * (still URL-encoded) cookie value 419s with "CSRF token mismatch".
 * The video-page cookies are carried on the API call as a `Cookie`
 * header, so this client needs no CookieJar on the shared client.
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val HSTREAM_BASE = "https://hstream.moe"
private const val HSTREAM_PLAYER_API = "$HSTREAM_BASE/player/api"

/**
 * One per-episode video page from search. The episode number comes
 * from the `-N` suffix of the page slug — search results are
 * per-episode pages, there is no separate series page.
 */
data class HStreamVideo(
  val title: String,
  val url: String,
  val episodeNumber: Int,
  val thumbUrl: String? = null,
)

/** One 720p DASH manifest (+ its English subtitle file). */
data class HStreamLink(
  val url: String,
  val qualityLabel: String,
  val subtitleUrl: String?,
)

/**
 * Player-API answer for one episode: the API's own title (used by
 * the resolver to prove the episode) and one link per CDN domain,
 * in failover order.
 */
data class HStreamEpisodeLinks(
  val title: String,
  val links: List<HStreamLink>,
)

class HStreamApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /**
   * Search video pages by title (GET form — the POST form 419s).
   * Results deduped by URL, in page order. Only `/hentai/<slug>-N`
   * pages are kept, so every result carries a real episode number.
   */
  suspend fun searchVideos(query: String): NetworkResult<List<HStreamVideo>> {
    return try {
      val url =
        "$HSTREAM_BASE/search?search=" + URLEncoder.encode(query, "UTF-8")
      val doc = Jsoup.parse(fetchHtml(url), url)
      val numberRegex = Regex("/hentai/.+-(\\d+)/?$")
      val byUrl = LinkedHashMap<String, HStreamVideo>()
      for (element in doc.select("a[href*=\"/hentai/\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/hentai/")) continue
        val number =
          numberRegex.find(link)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: continue
        val title = element.attr("title").ifBlank { element.text() }.trim()
        if (title.isBlank()) continue
        byUrl.getOrPut(link) {
          HStreamVideo(
              title = title,
              url = link,
              episodeNumber = number,
              thumbUrl = adultCardThumbUrl(element),
            )
        }
      }
      NetworkResult.Success(byUrl.values.toList())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * DASH links for one video page: video page (captures `e_id` and
   * the session cookies) -> player API -> one 720p manifest per CDN
   * domain, in the API's order, each with its `eng.ass` subtitle.
   * No 1080p manifest is ever built. Empty when the API answers
   * without a stream or a domain — never a guessed URL.
   */
  suspend fun fetchEpisodeLinks(
    videoUrl: String,
  ): NetworkResult<HStreamEpisodeLinks> {
    return try {
      val page = fetchVideoPage(videoUrl)
      val episodeId = parseEpisodeId(page.html)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val xsrfToken = page.xsrfToken
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val apiBody = callPlayerApi(videoUrl, episodeId, xsrfToken, page.cookieHeader)
      val root = JSONObject(apiBody)
      val apiTitle = root.optString("title").trim()
      val streamUrl = root.optString("stream_url").trim().trimStart('/')
      if (apiTitle.isBlank() || streamUrl.isBlank()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val domains = ArrayList<String>()
      root.optJSONArray("stream_domains")?.let { domains.addAll(it.stringValues()) }
      // Asia domains are extra failover after the main ones, same order.
      root.optJSONArray("asia_stream_domains")?.let { domains.addAll(it.stringValues()) }
      val links =
        domains
          .map { it.trim().trimEnd('/') }
          .filter { it.isNotBlank() }
          .distinct()
          .map { domain ->
            HStreamLink(
              url = "$domain/$streamUrl/720/manifest.mpd",
              qualityLabel = "720p",
              subtitleUrl = "$domain/$streamUrl/eng.ass",
            )
          }
      if (links.isEmpty()) {
        NetworkResult.Error(NetworkFailure.NotFound())
      } else {
        NetworkResult.Success(HStreamEpisodeLinks(title = apiTitle, links = links))
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * Video page fetch that keeps the session: the response body plus
   * the `XSRF-TOKEN` cookie (URL-decoded — the raw encoded value
   * 419s) and a `Cookie` header built from every `Set-Cookie` the
   * page set, for the player-API call.
   */
  private suspend fun fetchVideoPage(videoUrl: String): HStreamVideoPage {
    val request =
      Request.Builder()
        .url(videoUrl)
        .header(
          "Accept",
          "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        .header("User-Agent", CHROME_USER_AGENT)
        .header("Referer", "$HSTREAM_BASE/")
        .build()
    val response = okHttpClient.executeCancellable(request)
    return response.use {
      if (!it.isSuccessful) throw HttpStatusException(it.code)
      val html = it.body?.string().orEmpty()
      val cookiePairs = ArrayList<String>()
      var xsrfToken: String? = null
      for (header in it.headers("Set-Cookie")) {
        val pair = header.substringBefore(";").trim()
        if (pair.isBlank() || "=" !in pair) continue
        cookiePairs.add(pair)
        val name = pair.substringBefore("=").trim()
        val value = pair.substringAfter("=", "")
        if (name == "XSRF-TOKEN" && xsrfToken == null) {
          xsrfToken =
            try {
              URLDecoder.decode(value, "UTF-8").takeIf { decoded -> decoded.isNotBlank() }
            } catch (_: Exception) {
              null
            }
        }
      }
      HStreamVideoPage(
        html = html,
        xsrfToken = xsrfToken,
        cookieHeader =
          cookiePairs.distinct().joinToString("; ").takeIf { joined -> joined.isNotBlank() },
      )
    }
  }

  private suspend fun callPlayerApi(
    videoUrl: String,
    episodeId: String,
    xsrfToken: String,
    cookieHeader: String?,
  ): String {
    val bodyJson = JSONObject().put("episode_id", episodeId).toString()
    val requestBuilder =
      Request.Builder()
        .url(HSTREAM_PLAYER_API)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Referer", videoUrl)
        .header("X-Requested-With", "XMLHttpRequest")
        .header("X-Xsrf-Token", xsrfToken)
        .header("User-Agent", CHROME_USER_AGENT)
    if (cookieHeader != null) {
      requestBuilder.header("Cookie", cookieHeader)
    }
    val request =
      requestBuilder
        .post(bodyJson.toRequestBody("application/json".toMediaType()))
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  /**
   * Hidden episode id from the video page. Primary: the `e_id`
   * input; fallbacks: the same field by id, then the raw HTML.
   * Null when the page shape changed — the caller then fails
   * instead of guessing an id.
   */
  private fun parseEpisodeId(videoHtml: String): String? {
    val doc = Jsoup.parse(videoHtml)
    doc.selectFirst("input[name=e_id]")?.attr("value")
      ?.takeIf { it.isNotBlank() }?.let { return it }
    doc.selectFirst("#e_id")?.attr("value")
      ?.takeIf { it.isNotBlank() }?.let { return it }
    Regex("name=[\"']e_id[\"'][^>]*value=[\"'](\\d+)[\"']")
      .find(videoHtml)?.groupValues?.getOrNull(1)
      ?.takeIf { it.isNotBlank() }?.let { return it }
    return Regex("e_id[\"'\\s:=]+\"?(\\d+)\"?")
      .find(videoHtml)?.groupValues?.getOrNull(1)
      ?.takeIf { it.isNotBlank() }
  }

  private fun JSONArray.stringValues(): List<String> {
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
      optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
    }
    return out
  }

  private suspend fun fetchHtml(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header(
          "Accept",
          "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        .header("User-Agent", CHROME_USER_AGENT)
        .header("Referer", "$HSTREAM_BASE/")
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  private fun mapFailure(e: Exception): NetworkFailure =
    when (e) {
      is UnknownHostException -> NetworkFailure.NoInternet(e)
      is SocketTimeoutException -> NetworkFailure.Timeout(e)
      is HttpStatusException ->
        when (e.code) {
          404 -> NetworkFailure.NotFound(e)
          419 -> NetworkFailure.HttpError(e.code, e.message, e)
          429 -> NetworkFailure.RateLimited(null, e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is JSONException -> NetworkFailure.ParsingError(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }
}

private data class HStreamVideoPage(
  val html: String,
  val xsrfToken: String?,
  val cookieHeader: String?,
)
