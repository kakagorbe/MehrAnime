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
 * HentaiPlay fallback client (1.0.58, adults section).
 *
 * WordPress hentai tube: full episodes, English-subbed, a DOWNLOAD
 * button on every video, no account. One direct MP4 per episode on
 * `hentaiplanet.info` that Range-answers 206 with no session, no IP
 * binding, no login and no challenge. Subtitles are burned in — no
 * separate subtitle file exists anywhere on the page (same as
 * HentaiMama / Hentaigasm).
 *
 * Shape of the data, verified live 2026-12-04 (see the research
 * report `hentai-tubes-research.md`):
 * - Search `GET https://hentaiplay.net/?s=<q>` returns ONE page:
 *   cards are `a.clip-link` anchors with a `title` attribute
 *   ("Bible Black: New Testament Episode 6 English") and an href
 *   `/<slug>-episode-<N>-english/` — 17 real results for the
 *   `bible black` probe, deduped by URL. The resolver picks the
 *   best title match anyway, same as the other fallbacks.
 * - Video page `https://hentaiplay.net/<slug>-episode-<N>-english/`:
 *   `<video id="my-video" class="fluidplayer"><source
 *   src="https://hentaiplanet.info/<Title>-Episode-<N>-English-Subbed.mp4"
 *   type="video/mp4"></video>`. The page also carries a Streamtape
 *   second source — ignored, the direct MP4 is the file.
 * - The catalog has 325 pages; search is page-1-only like the
 *   other hentai fallbacks (the resolver never pages hentai search).
 *
 * Single quality only: exactly one file per episode, no resolution
 * label anywhere — the resolver offers it with an empty label (the
 * UI shows "unknown"), never an invented one. The file is light
 * (~75 MB for the 3Piece probe) but looks ~480p — that is why this
 * source sits after Hentaigasm (~118 MB, DVD quality) and before
 * Oppai (~1.1 GB WebM) in the chain. Downloads work.
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val HENTAIPLAY_BASE = "https://hentaiplay.net"

/** One per-episode video page from search. */
data class HentaiPlayEpisode(
  val title: String,
  val url: String,
  val episodeNumber: Int,
  val thumbUrl: String? = null,
  // fix234: own-card publish date / views when the listing
  // prints them; null / 0 when it does not — never invented.
  val publishedAtUnix: Long? = null,
  val views: Long = 0L,
)

/** One direct MP4 (subtitles are burned in — no subtitle file). */
data class HentaiPlayEpisodeLinks(
  val url: String,
)

class HentaiPlayApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /**
   * Search episodes by title (the site's search is ONE page).
   * Results deduped by URL, in page order. Only cards whose href
   * carries an episode number are kept, so every result carries
   * a real episode number.
   */
  suspend fun searchEpisodes(query: String): NetworkResult<List<HentaiPlayEpisode>> {
    return try {
      val encoded = URLEncoder.encode(query, "UTF-8")
      NetworkResult.Success(
        parseEpisodeCards(fetchHtml("$HENTAIPLAY_BASE/?s=$encoded")),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * fix234: the newest listing (home page, then /page/N/) —
   * same cards as search, in the site's own newest-first
   * order, each with its own episode number, poster, date
   * and views. Cards without a real episode number in the
   * slug are skipped, never guessed as episode 1.
   */
  suspend fun fetchLatestEpisodes(
    page: Int = 1,
  ): NetworkResult<List<HentaiPlayEpisode>> {
    return try {
      val url =
        if (page <= 1) "$HENTAIPLAY_BASE/"
        else "$HENTAIPLAY_BASE/page/$page/"
      NetworkResult.Success(parseEpisodeCards(fetchHtml(url)))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /** Cards of one listing/search page, deduped by URL. */
  private fun parseEpisodeCards(body: String): List<HentaiPlayEpisode> {
    val doc = Jsoup.parse(body, HENTAIPLAY_BASE)
    val byUrl = LinkedHashMap<String, HentaiPlayEpisode>()
    for (element in doc.select("a.clip-link[href]")) {
      val link = element.absUrl("href").substringBefore("#").trim()
      if (link.isBlank() || !link.startsWith(HENTAIPLAY_BASE)) continue
      val number = episodeNumberFromSlug(link) ?: continue
      val title =
        element.attr("title").trim().takeIf { it.isNotBlank() }
          ?.let(::cleanEpisodeTitle)
          ?.takeIf { it.isNotBlank() }
          ?: titleFromSlug(link)
          ?: continue
      val meta = adultCardMeta(element)
      byUrl.getOrPut(link) {
        HentaiPlayEpisode(
            title = title,
            url = link,
            episodeNumber = number,
            thumbUrl = adultCardThumbUrl(element),
            publishedAtUnix = meta.publishedAtUnix,
            views = meta.views,
          )
      }
    }
    return byUrl.values.toList()
  }

  /**
   * Direct MP4 for one video page. Primary: the `<source>` inside
   * the `#my-video` Fluid Player tag; fallback: the first `<source>`
   * with an `.mp4` src anywhere on the page (the Streamtape second
   * source is an iframe, never a `<source>` tag, so it cannot leak
   * in here). NotFound when the page has no MP4 URL — the caller
   * then fails instead of guessing a URL.
   */
  suspend fun fetchEpisodeLinks(
    pageUrl: String,
  ): NetworkResult<HentaiPlayEpisodeLinks> {
    return try {
      val pageHtml = fetchHtml(pageUrl)
      val mp4Url = parseMp4Url(pageHtml)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      NetworkResult.Success(HentaiPlayEpisodeLinks(url = mp4Url))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /** The MP4 URL, from the Fluid Player `<video>` tag first. */
  private fun parseMp4Url(pageHtml: String): String? {
    Regex(
      "<video[^>]*id=\"my-video\"[^>]*>.*?<source[^>]*src=\"([^\"]+\\.mp4[^\"]*)\"",
      RegexOption.DOT_MATCHES_ALL,
    ).find(pageHtml)?.groupValues?.getOrNull(1)
      ?.trim()?.takeIf { it.isNotBlank() }
      ?.let { return it }
    return Regex("<source[^>]*src=\"([^\"]+\\.mp4[^\"]*)\"")
      .find(pageHtml)?.groupValues?.getOrNull(1)
      ?.trim()?.takeIf { it.isNotBlank() }
  }

  /**
   * Episode number from a video slug:
   * `<title>-episode-<N>-english`. Null when the slug carries no
   * number — the card is skipped, never guessed as episode 1.
   */
  private fun episodeNumberFromSlug(pageUrl: String): Int? {
    val slug = pageUrl.trimEnd('/').substringAfterLast('/')
    return Regex("episode-(\\d+)(?:-english)?/?$")
      .find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()
  }

  /**
   * Strip the trailing episode marker from a card title:
   * "Bible Black: New Testament Episode 6 English" -> "Bible
   * Black: New Testament" (the resolver compares clean series
   * titles). The raw text is kept when nothing strips.
   */
  private fun cleanEpisodeTitle(rawTitle: String): String {
    return Regex(
      "\\s+episode\\s+\\d+\\s+english\\s*$",
      RegexOption.IGNORE_CASE,
    ).replace(rawTitle.trim(), "").trim()
  }

  /**
   * Title fallback from a video slug:
   * `https://hentaiplay.net/bible-black-new-testament-episode-6-english/`
   * -> "bible black new testament" (trailing
   * `-episode-<N>-english` stripped, dashes to spaces,
   * URL-decoded). Null when nothing usable can be derived.
   */
  private fun titleFromSlug(pageUrl: String): String? {
    val slug =
      pageUrl.trimEnd('/').substringAfterLast('/')
        .takeIf { it.isNotBlank() } ?: return null
    val withoutMarker =
      Regex("-episode-(\\d+)(?:-english)?/?$")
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
        .header("Referer", "$HENTAIPLAY_BASE/")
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
