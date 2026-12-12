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
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.jsoup.Jsoup

/**
 * Oppai.stream fallback client (1.0.56, adults section).
 *
 * Search API -> per-episode watch page -> one direct WebM
 * (`ep.webm` on `*.myspacecat.pictures`, Range-capable, no cookies
 * or Referer required) + a real separate English subtitle file
 * (`sub_en.vtt`) when one actually exists. No auth, no token, no
 * CSRF. Search is a plain form POST (the old `POST /` search is
 * dead since the site became a JS app — see the research report
 * `oppai-stream-research-2.md`).
 *
 * Shape of the data, verified live 2026-12-04:
 * - `POST https://oppai.stream/api/search.php` with form fields
 *   `text, tags, blacklist, studios, order, limit, page, classes,
 *   character_filters` returns an HTML fragment: cards are
 *   `a.episode[href*="/watch/"]` with an `epid` attribute (the
 *   episode number) and a `.episode-title` element; total in a
 *   hidden `.results-num` div. Page 1 only (15 results) — the
 *   resolver picks the best match, same as the other fallbacks.
 * - Watch page `https://oppai.stream/watch/<Title>-<N>/from/search`:
 *   the WebM URL lives ONLY in the JSON-LD `contentUrl`
 *   (`"contentUrl":"https://s1.myspacecat.pictures/<slug>/ep.webm"`)
 *   — the `<video id="episode">` element itself carries no
 *   `<source>`. The subtitle is `<track id="sub-en"
 *   src="…/sub_en.vtt">`. The media slug is copied from the page,
 *   never re-derived from the title (`~` and other characters in
 *   slugs break a guessed URL).
 * - The subtitle track element is emitted even when the file does
 *   not exist (Overflow-1: track present, GET 404s), so the `.vtt`
 *   is Range-checked (bytes 0-0) before it is attached — a 404
 *   means "no subtitles for this title", never an error.
 *
 * Single quality only: exactly one file per episode, no resolution
 * label anywhere — the resolver offers it with an empty label (the
 * UI shows "unknown"), never an invented one. The file is large
 * (~1.1 GB per episode, 4K-sized); streaming via Range is fine.
 *
 * Watch items: the site now loads a Cloudflare Turnstile script —
 * no challenge was triggered in any probe, but if Turnstile ever
 * gates search, this flow breaks (the API needs no token today).
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val OPPAI_BASE = "https://oppai.stream"
private const val OPPAI_SEARCH_API = "$OPPAI_BASE/api/search.php"

/** One per-episode watch page from search. */
data class OppaiEpisode(
  val title: String,
  val url: String,
  val episodeNumber: Int,
  val thumbUrl: String? = null,
)

/** One direct WebM (+ its verified English subtitle file, when it exists). */
data class OppaiEpisodeLinks(
  val url: String,
  val subtitleUrl: String?,
)

class OppaiStreamApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /**
   * Search episodes by title (first API page only). Results deduped
   * by URL, in page order. Only `/watch/<Title>-<N>/from/search`
   * cards are kept, so every result carries a real episode number.
   */
  suspend fun searchEpisodes(query: String): NetworkResult<List<OppaiEpisode>> {
    return try {
      val formBody =
        FormBody.Builder()
          .add("text", query)
          .add("tags", "")
          .add("blacklist", "")
          .add("studios", "")
          .add("order", "recent")
          .add("limit", "16")
          .add("page", "1")
          .add("classes", "smaller-episode-gap")
          .add("character_filters", "{}")
          .build()
      val request =
        Request.Builder()
          .url(OPPAI_SEARCH_API)
          .header(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
          )
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", "$OPPAI_BASE/search")
          .post(formBody)
          .build()
      val body = okHttpClient.fetchTextCancellable(request)
      NetworkResult.Success(parseEpisodes(body))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * fix203: the whole studio vocabulary — /studios is one page
   * with every studio (125 live-probed 2026-12-10), linked as
   * /studio/<name>. Best-effort plain list for the filter
   * sheet; a failure reads as no studios, never an error.
   */
  suspend fun fetchStudios(): List<String> {
    return try {
      val doc = Jsoup.parse(fetchHtml("$OPPAI_BASE/studios"), OPPAI_BASE)
      val names = LinkedHashMap<String, String>()
      for (link in doc.select("a[href]")) {
        val href = link.attr("href").trim()
        val markerAt = href.indexOf("/studio/")
        if (markerAt < 0) continue
        val raw =
          href.substring(markerAt + "/studio/".length)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .trim()
        if (raw.isBlank()) continue
        val decoded =
          try {
            URLDecoder.decode(raw, "UTF-8")
          } catch (_: Exception) {
            raw
          }
        // The URL segment is the studio identity the listing
        // route needs; link text may carry count noise.
        names.getOrPut(decoded.lowercase()) { decoded }
      }
      names.values.toList()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  /**
   * fix203: one studio's episode list (/studio/<name>, proven
   * 200 with episode cards). Same card shape as search.
   */
  suspend fun fetchStudioEpisodes(
    studio: String,
  ): List<OppaiEpisode> {
    return try {
      val encoded =
        URLEncoder.encode(studio, "UTF-8").replace("+", "%20")
      parseEpisodes(fetchHtml("$OPPAI_BASE/studio/$encoded"))
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun parseEpisodes(body: String): List<OppaiEpisode> {
      val doc = Jsoup.parse(body, OPPAI_BASE)
      val byUrl = LinkedHashMap<String, OppaiEpisode>()
      for (element in doc.select("a.episode[href*=\\\"/watch/\\\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/watch/")) continue
        val number =
          element.attr("epid").toIntOrNull()
            ?: Regex("-(\\d+)(?:/|$)").find(link)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: continue
        val title =
          element.selectFirst(".episode-title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: titleFromWatchUrl(link)
            ?: continue
        byUrl.getOrPut(link) {
          OppaiEpisode(
              title = title,
              url = link,
              episodeNumber = number,
              thumbUrl = adultCardThumbUrl(element),
            )
        }
      }
      return byUrl.values.toList()
  }

  /**
   * Direct WebM + verified subtitle for one watch page. The WebM
   * comes from the JSON-LD `contentUrl` (the `<video>` element has
   * no `<source>`); the subtitle comes from the `<track id="sub-en">`
   * element and is attached ONLY when a Range probe answers 200/206
   * — the site emits the track element even for titles whose `.vtt`
   * is a 404. Empty when the page has no WebM URL — never a guessed
   * URL (the media slug may contain `~` and other characters a
   * title-derived slug would get wrong).
   */
  suspend fun fetchEpisodeLinks(
    watchUrl: String,
  ): NetworkResult<OppaiEpisodeLinks> {
    return try {
      val pageHtml = fetchHtml(watchUrl)
      val webmUrl = parseWebmUrl(pageHtml)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val subtitleUrl =
        parseSubtitleUrl(pageHtml, watchUrl)?.takeIf { subtitleExists(it) }
      NetworkResult.Success(
        OppaiEpisodeLinks(url = webmUrl, subtitleUrl = subtitleUrl),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * The WebM URL. Primary: the JSON-LD `contentUrl` (the only place
   * the page states the file); fallback: any `myspacecat.pictures`
   * `.webm` URL in the raw HTML. Both unescape the `\/` JSON
   * escaping. Null when the page shape changed — the caller then
   * fails instead of guessing a URL.
   */
  private fun parseWebmUrl(pageHtml: String): String? {
    Regex("""contentUrl"\s*:\s*"([^"]+\.webm[^"]*)""")
      .find(pageHtml)?.groupValues?.getOrNull(1)
      ?.replace("\\/", "/")?.trim()?.takeIf { it.isNotBlank() }
      ?.let { return it }
    return Regex("""https?://[a-z0-9.-]*myspacecat\.pictures/[^"'\s]+\.webm""")
      .find(pageHtml)?.value?.replace("\\/", "/")?.trim()
      ?.takeIf { it.isNotBlank() }
  }

  /**
   * The `<track id="sub-en">` URL, resolved against the watch page.
   * Null when the page has no such track or the URL is not a `.vtt`
   * — presence alone proves nothing (see [subtitleExists]).
   */
  private fun parseSubtitleUrl(pageHtml: String, watchUrl: String): String? {
    val doc = Jsoup.parse(pageHtml, watchUrl)
    return doc.selectFirst("track#sub-en")?.absUrl("src")
      ?.trim()?.takeIf { it.isNotBlank() && it.endsWith(".vtt", ignoreCase = true) }
  }

  /**
   * Range probe (bytes 0-0) for one `.vtt` URL: 200/206 means the
   * file really exists. Anything else — 404, any error — means "no
   * subtitles for this title", never an error, so the resolve keeps
   * going without subtitles.
   */
  private suspend fun subtitleExists(url: String): Boolean {
    return try {
      val request =
        Request.Builder()
          .url(url)
          .header("Range", "bytes=0-0")
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", "$OPPAI_BASE/")
          .build()
      okHttpClient.executeCancellable(request).use { it.isSuccessful }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Title fallback from a watch URL:
   * `https://oppai.stream/watch/Bible%20Black%20Only-2/from/search`
   * -> "Bible Black Only" (trailing `-N` stripped, URL-decoded).
   * Null when nothing usable can be derived.
   */
  private fun titleFromWatchUrl(watchUrl: String): String? {
    val slug =
      watchUrl.substringAfter("/watch/", "").substringBefore("/from/")
        .takeIf { it.isNotBlank() } ?: return null
    val withoutNumber = Regex("-(\\d+)$").replace(slug, "")
    val decoded =
      try {
        URLDecoder.decode(withoutNumber, "UTF-8")
      } catch (_: Exception) {
        withoutNumber
      }
    return decoded.trim().takeIf { it.isNotBlank() }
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
        .header("Referer", "$OPPAI_BASE/")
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
