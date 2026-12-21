package com.example.data.remote.adult

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.streaming.normalizeQualityLabel
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.jsoup.Jsoup

/**
 * HentaiMama fallback client (1.0.25, adults section).
 *
 * Plain HTML scraping of a WordPress/DooPlay site, same family as
 * WatchHentai: search -> series page -> episode page -> admin-ajax
 * player contents -> embed page -> JWPlayer `sources[]` (direct MP4s
 * on gdvid.info). No auth, no nonce, no cookies. Three player mirrors
 * (options 5, 3, 1), tried in that order.
 *
 * Quality ladder is real (1080p / 720p / 480p in the JWPlayer data),
 * but 1080p is NEVER returned: the app-wide 720p cap applies here
 * exactly as on Hanime — a 1080p entry is dropped at parse time.
 * Subtitles are burned in only, so there is no separate subtitle file
 * and no subtitle URL is ever produced.
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val HENTAIMAMA_BASE = "https://hentaimama.io"
private const val HENTAIMAMA_AJAX_URL = "$HENTAIMAMA_BASE/wp-admin/admin-ajax.php"

data class HentaiMamaSeries(
  val slug: String,
  val title: String,
  val url: String,
  val posterUrl: String?,
)

data class HentaiMamaEpisode(
  val number: Int,
  val title: String,
  val url: String,
  val thumbUrl: String?,
)

/** One real quality of one episode: a direct MP4 URL + its real label. */
data class HentaiMamaLink(
  val url: String,
  val qualityLabel: String,
)

class HentaiMamaApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /** Search series by title; results deduped by URL, in page order. */
  suspend fun searchSeries(query: String): NetworkResult<List<HentaiMamaSeries>> {
    return try {
      val url = "$HENTAIMAMA_BASE/?s=" + URLEncoder.encode(query, "UTF-8")
      val doc = Jsoup.parse(fetchHtml(url), url)
      val byUrl = LinkedHashMap<String, HentaiMamaSeries>()
      for (element in doc.select("a[href*=\"/tvshows/\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/tvshows/")) continue
        val title = element.attr("title").ifBlank { element.text() }.trim()
        if (title.isBlank()) continue
        val poster = adultCardThumbUrl(element)
        val existingSeries = byUrl[link]
        if (existingSeries == null) {
          byUrl[link] =
            HentaiMamaSeries(
              slug = link.substringAfter("/tvshows/").trim('/'),
              title = title,
              url = link,
              posterUrl = poster,
            )
        } else if (existingSeries.posterUrl == null && poster != null) {
          byUrl[link] = existingSeries.copy(posterUrl = poster)
        }
      }
      NetworkResult.Success(byUrl.values.toList())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /** Episode cards of one series page, sorted by episode number. */
  suspend fun fetchSeriesEpisodes(
    seriesUrl: String,
  ): NetworkResult<List<HentaiMamaEpisode>> {
    return try {
      val doc = Jsoup.parse(fetchHtml(seriesUrl), seriesUrl)
      val numberRegex = Regex("-episode-(\\d+)")
      val byUrl = LinkedHashMap<String, HentaiMamaEpisode>()
      for (element in doc.select("a[href*=\"/episodes/\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/episodes/")) continue
        val number =
          numberRegex.find(link)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: continue
        val title = element.attr("title").ifBlank { element.text() }.trim()
        val thumb = adultCardThumbUrl(element)
        val existingEpisode = byUrl[link]
        if (existingEpisode == null) {
          byUrl[link] =
            HentaiMamaEpisode(
              number = number,
              title = title,
              url = link,
              thumbUrl = thumb,
            )
        } else if (existingEpisode.thumbUrl == null && thumb != null) {
          byUrl[link] = existingEpisode.copy(thumbUrl = thumb)
        }
      }
      NetworkResult.Success(byUrl.values.sortedBy { it.number })
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * Direct MP4 links for one episode page, with real quality labels,
   * best quality first. Mirror fallback: player option 5, then 3,
   * then 1 — the first option that yields a playable ladder wins.
   * 1080p entries are dropped here (720p cap); an empty ladder after
   * the cap is an error, never an empty list.
   */
  suspend fun fetchEpisodeLinks(
    episodeUrl: String,
  ): NetworkResult<List<HentaiMamaLink>> {
    return try {
      val episodeHtml = fetchHtml(episodeUrl)
      val postId = parsePostId(episodeHtml)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val options = parsePlayerOptions(episodeHtml)
      val orderedOptions =
        listOf(5, 3, 1).filter { it in options }
          .ifEmpty { listOf(5, 3, 1) }
      var lastError: NetworkFailure? = null
      for (option in orderedOptions) {
        when (val result = fetchOptionLinks(episodeUrl, postId, option)) {
          is NetworkResult.Success -> {
            // 1.0.83: a mirror can parse a ladder whose media file
            // is already gone (proven live on genre-3D items: the
            // first mirror's HLS 404s while later mirrors answer).
            // Validate the best link with a one-byte Range request
            // and only accept a mirror that really serves bytes.
            if (mirrorServesBytes(result.data, episodeUrl)) return result
            lastError = NetworkFailure.NotFound()
          }
          is NetworkResult.Error -> lastError = result.failure
        }
      }
      NetworkResult.Error(lastError ?: NetworkFailure.NotFound())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * 1.0.83: true when the mirror's best link answers a Range
   * request with success (200/206). HLS playlists and MP4s both
   * answer this; a dead mirror 404s. Network trouble reads as
   * false so the next mirror gets its chance.
   */
  private suspend fun mirrorServesBytes(
    links: List<HentaiMamaLink>,
    episodeUrl: String,
  ): Boolean {
    val best = links.firstOrNull() ?: return false
    return try {
      val request =
        Request.Builder()
          .url(best.url)
          .header("Accept", "*/*")
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", episodeUrl)
          .header("Range", "bytes=0-0")
          .build()
      okHttpClient.executeCancellable(request).use { response ->
        response.isSuccessful
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      false
    }
  }

  /**
   * One mirror attempt: admin-ajax player contents -> embed iframe ->
   * JWPlayer sources. Success only when at least one capped (<= 720p)
   * link survives; anything else is an error so the caller tries the
   * next mirror.
   */
  private suspend fun fetchOptionLinks(
    episodeUrl: String,
    postId: String,
    option: Int,
  ): NetworkResult<List<HentaiMamaLink>> {
    return try {
      val formBody =
        FormBody.Builder()
          .add("action", "get_player_contents")
          .add("a", postId)
          .add("i", option.toString())
          .build()
      val request =
        Request.Builder()
          .url(HENTAIMAMA_AJAX_URL)
          .header(
            "Accept",
            "application/json, text/javascript, */*; q=0.01",
          )
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", episodeUrl)
          .post(formBody)
          .build()
      val body = okHttpClient.fetchTextCancellable(request)
      val embedUrl = parseEmbedUrl(body)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val embedHtml = fetchHtml(embedUrl, referer = episodeUrl)
      val links = parseJwplayerSources(embedHtml)
      if (links.isEmpty()) {
        NetworkResult.Error(NetworkFailure.NotFound())
      } else {
        NetworkResult.Success(links)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * Episode post id. Primary: a `data-post` attribute on the player
   * option tabs; fallback: the same attribute anywhere in the raw
   * HTML; last resort: a `post_id` field. Null when the page shape
   * changed — the caller then fails instead of guessing an id.
   */
  private fun parsePostId(episodeHtml: String): String? {
    val doc = Jsoup.parse(episodeHtml)
    doc.selectFirst("[data-post]")?.attr("data-post")
      ?.takeIf { it.isNotBlank() }?.let { return it }
    Regex("data-post\\s*=\\s*\"(\\d+)\"")
      .find(episodeHtml)?.groupValues?.getOrNull(1)
      ?.takeIf { it.isNotBlank() }?.let { return it }
    return Regex("post_id[\"'\\s:=]+(\\d+)")
      .find(episodeHtml)?.groupValues?.getOrNull(1)
      ?.takeIf { it.isNotBlank() }
  }

  /**
   * Player option numbers from the `#option-N` tab ids. Empty when
   * the tabs are not in the HTML — the caller then tries 5, 3, 1
   * blind, which is the verified mirror order.
   */
  private fun parsePlayerOptions(episodeHtml: String): Set<Int> {
    return Regex("option-(\\d+)")
      .findAll(episodeHtml)
      .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
      .toSet()
  }

  /**
   * Embed iframe URL from the admin-ajax JSON array: each element is
   * an HTML fragment, and one of them holds the `?dt_embed=` iframe.
   * The dt_embed iframe wins when present; any other iframe is a
   * fallback, so a theme change in the array order still works.
   */
  private fun parseEmbedUrl(ajaxBody: String): String? {
    val fragments = ArrayList<String>()
    try {
      val array = JSONArray(ajaxBody)
      for (i in 0 until array.length()) {
        array.optString(i).takeIf { it.isNotBlank() }?.let { fragments.add(it) }
      }
    } catch (_: JSONException) {
      // Not a JSON array — fall through to the raw-body scan below.
      fragments.add(ajaxBody)
    }
    var fallback: String? = null
    for (fragment in fragments) {
      val src =
        Jsoup.parse(fragment, HENTAIMAMA_BASE)
          .selectFirst("iframe")?.absUrl("src")?.takeIf { it.isNotBlank() }
          ?: Regex("src\\s*=\\s*\"([^\"]+)\"")
            .find(fragment)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
          ?: continue
      if ("dt_embed" in src) return src
      if (fallback == null) fallback = src
    }
    return fallback
  }

  /**
   * JWPlayer `sources[]` from the embed page: each `{file, label}`
   * object becomes one link. The 720p cap is enforced here — any
   * entry whose label is 1080p (or mentions 1080 at all) is dropped
   * and can never reach the player. Only labels the response really
   * contains are returned, best quality first, deduped by URL.
   */
  private fun parseJwplayerSources(embedHtml: String): List<HentaiMamaLink> {
    val byUrl = LinkedHashMap<String, HentaiMamaLink>()
    val objectBodies: List<String>
    val fileMatches: List<MatchResult>
    val arrayBody =
      Regex("sources\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL)
        .find(embedHtml)?.groupValues?.getOrNull(1)
    if (arrayBody != null) {
      objectBodies =
        Regex("\\{([^{}]*)\\}").findAll(arrayBody)
          .map { it.groupValues.getOrNull(1).orEmpty() }.toList()
      fileMatches = emptyList()
    } else {
      // No `sources:` array found — pair each `file` in the page with
      // the `label` that follows it (within a short window) instead
      // of failing outright.
      objectBodies = emptyList()
      fileMatches =
        Regex("\"file\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
          .findAll(embedHtml).toList()
    }
    for (match in fileMatches) {
      val window =
        embedHtml.substring(
          match.range.first,
          minOf(embedHtml.length, match.range.first + 300),
        )
      addLink(byUrl, match.groupValues.getOrNull(1).orEmpty(), window)
    }
    for (body in objectBodies) {
      val file =
        Regex("\"file\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
          .find(body)?.groupValues?.getOrNull(1).orEmpty()
      addLink(byUrl, file, body)
    }
    return byUrl.values.sortedByDescending { link ->
      Regex("(\\d+)").find(link.qualityLabel)
        ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }
  }

  /**
   * One `{file, label}` pair -> one capped link. Shared by the
   * `sources[]` path and the whole-page fallback scan. The 720p cap
   * lives here and nowhere else: any entry whose label is 1080p (or
   * mentions 1080 at all) is dropped and can never reach the player.
   */
  private fun addLink(
    byUrl: LinkedHashMap<String, HentaiMamaLink>,
    rawFile: String,
    labelScope: String,
  ) {
    val file =
      rawFile.replace("\\/", "/").replace("\\\"", "\"")
        .takeIf { it.isNotBlank() } ?: return
    val label =
      Regex("\"label\"\\s*:\\s*\"([^\"]+)\"")
        .find(labelScope)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    // 720p cap: 1080p is dropped, never relabelled, never offered.
    if ("1080" in label || "1080" in file) return
    // fix267: a mirror entry with NO label is still a real
    // stream — infer the height from the file URL when it
    // carries one, else keep the honest unknown label ("")
    // instead of dropping the whole mirror.
    val inferred =
      Regex("(2160|1080|720|480|360|240)p?", RegexOption.IGNORE_CASE)
        .find(file)?.groupValues?.getOrNull(1)
    if (inferred == "2160" || inferred == "1080") return
    val normalized =
      normalizeQualityLabel(label).ifBlank {
        inferred?.let { normalizeQualityLabel(it + "p") }.orEmpty()
      }
    if (normalized == "1080p") return
    byUrl.getOrPut(file) {
      HentaiMamaLink(url = file, qualityLabel = normalized)
    }
  }

  private suspend fun fetchHtml(url: String, referer: String = "$HENTAIMAMA_BASE/"): String {
    val request =
      Request.Builder()
        .url(url)
        .header(
          "Accept",
          "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        .header("User-Agent", CHROME_USER_AGENT)
        .header("Referer", referer)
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
          429 -> NetworkFailure.RateLimited(null, e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is JSONException -> NetworkFailure.ParsingError(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }
}
