package com.example.data.remote.adult

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.fetchTextCancellable
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.jsoup.Jsoup

/**
 * Hentaigasm fallback client (1.0.57, adults section).
 *
 * WordPress hentai tube: full DVD episodes, subbed + uncensored, a
 * DOWNLOAD button on every video, no account. The simplest
 * extraction of any hentai source in the app: one JWPlayer `file:`
 * regex on the video page yields a direct MP4 (hgasm2/hgasm3) that
 * Range-answers 206 with no session, no IP binding, no login and
 * no challenge. Subtitles are burned in — no separate subtitle
 * file exists anywhere on the page (same as HentaiMama).
 *
 * Shape of the data, verified live 2026-12-04 (via the private
 * proxy — the domain does not resolve from the VM's network
 * directly; see the research report `hentaigasm-research.md`):
 * - Search `GET https://hentaigasm.com/?s=<q>` returns ONE page
 *   (page 2 404s, both as `/page/2/?s=` and `?s=&paged=2`):
 *   cards are `.item-post` divs with `h2.title a` (href + title
 *   text) — 16 real results for the `bible black` probe, all
 *   matching (the raw `item-post` string count is higher because
 *   sidebar widgets reuse the class). The resolver picks the best
 *   title match anyway, same as the other fallbacks.
 * - Video page `https://hentaigasm.com/<slug>-<N>-subbed/`:
 *   `jwplayer("player_01").setup({ file:
 *   "https://hgasm3.com/<Title> <N> Subbed.mp4", ... })`. The
 *   file URL carries literal spaces — it is %20-encoded before
 *   use. The download anchor carries the same file.
 * - Slugs carry the episode number: `<title>-<N>-subbed` or
 *   `<title>-<N>-raw` (also `-uncensored-` in the middle).
 *
 * Single quality only: exactly one file per episode, no resolution
 * label anywhere — the resolver offers it with an empty label (the
 * UI shows "unknown"), never an invented one. The file is light
 * (~118 MB for the Bible Black probe) — that is why this source
 * sits before Oppai (~1.1 GB WebM) in the chain.
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val HENTAIGASM_BASE = "https://hentaigasm.com"

/** One per-episode video page from search. */
data class HentaigasmEpisode(
  val title: String,
  val url: String,
  val episodeNumber: Int,
  val thumbUrl: String? = null,
)

/** One direct MP4 (subtitles are burned in — no subtitle file). */
data class HentaigasmEpisodeLinks(
  val url: String,
)

class HentaigasmApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /**
   * Search episodes by title (the site's search is ONE page — page
   * 2 404s). Results deduped by URL, in page order. Only cards
   * whose slug carries an episode number are kept, so every result
   * carries a real episode number.
   */
  suspend fun searchEpisodes(query: String): NetworkResult<List<HentaigasmEpisode>> {
    return try {
      val encoded = URLEncoder.encode(query, "UTF-8")
      val request =
        Request.Builder()
          .url("$HENTAIGASM_BASE/?s=$encoded")
          .header(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
          )
          .header("User-Agent", CHROME_USER_AGENT)
          .header("Referer", "$HENTAIGASM_BASE/")
          .build()
      val body = okHttpClient.fetchTextCancellable(request)
      val doc = Jsoup.parse(body, HENTAIGASM_BASE)
      val byUrl = LinkedHashMap<String, HentaigasmEpisode>()
      for (element in doc.select(".item-post h2.title a[href]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.startsWith(HENTAIGASM_BASE)) continue
        val number = episodeNumberFromSlug(link) ?: continue
        val title =
          element.text().trim().takeIf { it.isNotBlank() }
            ?.let(::cleanEpisodeTitle)
            ?.takeIf { it.isNotBlank() }
            ?: titleFromSlug(link)
            ?: continue
        byUrl.getOrPut(link) {
          HentaigasmEpisode(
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
   * Direct MP4 for one video page. Primary: the JWPlayer `file:`
   * URL; fallback: the download anchor's `.mp4` href (the same
   * file on another mirror). The URL carries literal spaces — it
   * is %20-encoded before it is returned. NotFound when the page
   * has no MP4 URL — the caller then fails instead of guessing
   * a URL.
   */
  suspend fun fetchEpisodeLinks(
    pageUrl: String,
  ): NetworkResult<HentaigasmEpisodeLinks> {
    return try {
      val pageHtml = fetchHtml(pageUrl)
      val mp4Url = parseMp4Url(pageHtml)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      NetworkResult.Success(HentaigasmEpisodeLinks(url = mp4Url))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * The MP4 URL. Primary: `file: "...mp4"` in the JWPlayer setup;
   * fallback: any `.mp4` href in the raw HTML (the download
   * anchor). Spaces are %20-encoded (the site emits them raw).
   */
  private fun parseMp4Url(pageHtml: String): String? {
    Regex("file:\\s*\"([^\"]+\\.mp4[^\"]*)\"")
      .find(pageHtml)?.groupValues?.getOrNull(1)
      ?.trim()?.takeIf { it.isNotBlank() }
      ?.let { return encodeSpaces(it) }
    return Regex("href=\"([^\"]+\\.mp4[^\"]*)\"")
      .find(pageHtml)?.groupValues?.getOrNull(1)
      ?.trim()?.takeIf { it.isNotBlank() }
      ?.let { encodeSpaces(it) }
  }

  /** %20-encode the literal spaces the site emits in file URLs. */
  private fun encodeSpaces(url: String): String = url.replace(" ", "%20")

  /**
   * Episode number from a video slug: `<title>-<N>-subbed` or
   * `<title>-<N>-raw`. Only `subbed`/`raw` count as the final
   * marker — a trailing `-uncensored` alone is part of the title,
   * not an episode number. Null when the slug carries no number —
   * the card is skipped, never guessed as episode 1.
   */
  private fun episodeNumberFromSlug(pageUrl: String): Int? {
    val slug = pageUrl.trimEnd('/').substringAfterLast('/')
    return Regex("-(\\d+)-(?:subbed|raw)$")
      .find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()
  }

  /**
   * Strip the trailing episode marker from a card title:
   * "Bible Black New Testament 6 Subbed" -> "Bible Black New
   * Testament" (the resolver compares clean series titles). The
   * raw text is kept when nothing strips.
   */
  private fun cleanEpisodeTitle(rawTitle: String): String {
    return Regex(
      "\\s+\\d+\\s+(?:subbed|raw|uncensored|dubbed|censored)\\s*$",
      RegexOption.IGNORE_CASE,
    ).replace(rawTitle.trim(), "").trim()
  }

  /**
   * Title fallback from a video slug:
   * `https://hentaigasm.com/bible-black-only-2-subbed/` ->
   * "bible black only" (trailing `-N-subbed`/`-N-raw` stripped,
   * dashes to spaces, URL-decoded). Null when nothing usable can
   * be derived.
   */
  private fun titleFromSlug(pageUrl: String): String? {
    val slug =
      pageUrl.trimEnd('/').substringAfterLast('/')
        .takeIf { it.isNotBlank() } ?: return null
    val withoutMarker =
      Regex("-(\\d+)-(?:subbed|raw|uncensored|dubbed|censored)$")
        .replace(slug, "")
    val decoded =
      try {
        URLDecoder.decode(withoutMarker.replace('-', ' '), "UTF-8")
      } catch (_: Exception) {
        withoutMarker.replace('-', ' ')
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
        .header("Referer", "$HENTAIGASM_BASE/")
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
