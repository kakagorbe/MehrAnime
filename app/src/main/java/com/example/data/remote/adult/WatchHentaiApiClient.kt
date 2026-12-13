package com.example.data.remote.adult

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.fetchTextCancellable
import java.io.IOException
import java.net.URI
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * WatchHentai fallback client (1.0.17, adults section).
 *
 * Plain HTML scraping of a WordPress/DooPlay site: search -> series page ->
 * episode page -> player page -> JSON-LD VideoObject `contentUrl` (direct
 * MP4). No auth, no handshake. One MP4 per episode, no quality ladder, no
 * separate subtitle files (subtitles are burned into the video when the
 * title is a subbed one) — the resolver therefore exposes it as a single
 * "Auto" quality and never invents a resolution label.
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val WATCHHENTAI_BASE = "https://watchhentai.net"

data class WatchHentaiSeries(
  val slug: String,
  val title: String,
  val url: String,
  val posterUrl: String?,
)

data class WatchHentaiEpisode(
  val number: Int,
  val title: String,
  val url: String,
  val thumbUrl: String?,
)

/** 1.0.28 (Fix 3): one loose episode video from the search page's Videos tab. */
data class WatchHentaiVideo(
  val slug: String,
  val title: String,
  val url: String,
  val episodeNumber: Int,
  val thumbUrl: String? = null,
)

class WatchHentaiApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /** Search series by title; results deduped by URL, in page order. */
  suspend fun searchSeries(query: String): NetworkResult<List<WatchHentaiSeries>> {
    return try {
      val url = "$WATCHHENTAI_BASE/?s=" + URLEncoder.encode(query, "UTF-8")
      val doc = Jsoup.parse(fetchHtml(url), url)
      val byUrl = LinkedHashMap<String, WatchHentaiSeries>()
      for (element in doc.select("a[href*=\"/series/\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/series/")) continue
        val title = element.attr("title").ifBlank { element.text() }.trim()
        if (title.isBlank()) continue
        val poster = adultCardThumbUrl(element)
        val existingSeries = byUrl[link]
        if (existingSeries == null) {
          byUrl[link] =
            WatchHentaiSeries(
              slug = link.substringAfter("/series/").trim('/'),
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

  /**
   * 1.0.28 (Fix 3): loose episode videos from a search page (the
   * Videos tab). The series path misses titles that have no series
   * page; their videos still carry the `-episode-N` slug, so the
   * episode number parses the same way as [fetchSeriesEpisodes].
   * The bare `/videos/` index link (no slug) is skipped, and so is
   * any video whose slug carries no episode number.
   */
  suspend fun searchVideos(query: String): NetworkResult<List<WatchHentaiVideo>> {
    return try {
      val url = "$WATCHHENTAI_BASE/?s=" + URLEncoder.encode(query, "UTF-8")
      val doc = Jsoup.parse(fetchHtml(url), url)
      val byUrl = LinkedHashMap<String, WatchHentaiVideo>()
      for (element in doc.select("a[href*=\"/videos/\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/videos/")) continue
        val slug = link.substringAfter("/videos/").trim('/')
        if (slug.isBlank()) continue
        val number =
          Regex("-episode-(\\d+)").find(link)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: continue
        val title = element.attr("title").ifBlank { element.text() }.trim()
        if (title.isBlank()) continue
        val thumb = adultCardThumbUrl(element)
        val existingVideo = byUrl[link]
        if (existingVideo == null) {
          byUrl[link] =
            WatchHentaiVideo(
              slug = slug,
              title = title,
              url = link,
              episodeNumber = number,
              thumbUrl = thumb,
            )
        } else if (existingVideo.thumbUrl == null && thumb != null) {
          byUrl[link] = existingVideo.copy(thumbUrl = thumb)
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
  ): NetworkResult<List<WatchHentaiEpisode>> {
    return try {
      val doc = Jsoup.parse(fetchHtml(seriesUrl), seriesUrl)
      val numberRegex = Regex("-episode-(\\d+)")
      val byUrl = LinkedHashMap<String, WatchHentaiEpisode>()
      for (element in doc.select("a[href*=\"/videos/\"]")) {
        val link = element.absUrl("href").substringBefore("#").trim()
        if (link.isBlank() || !link.contains("/videos/")) continue
        val number =
          numberRegex.find(link)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: continue
        val title = element.attr("title").ifBlank { element.text() }.trim()
        val thumb = adultCardThumbUrl(element)
        val existingEpisode = byUrl[link]
        if (existingEpisode == null) {
          byUrl[link] =
            WatchHentaiEpisode(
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
   * Direct MP4 for one episode page: primary player URL (fallback:
   * alternate player URL) -> player page -> JSON-LD VideoObject
   * `contentUrl`. Empty/missing is an error, never an empty string.
   */
  suspend fun fetchEpisodeMp4(episodeUrl: String): NetworkResult<String> {
    return try {
      val doc = Jsoup.parse(fetchHtml(episodeUrl), episodeUrl)
      val playerUrl =
        doc.selectFirst("[data-primary-player-url]")
          ?.attr("data-primary-player-url")?.takeIf { it.isNotBlank() }
          ?: doc.selectFirst("[data-alternate-player-url]")
            ?.attr("data-alternate-player-url")?.takeIf { it.isNotBlank() }
          ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val playerHtml = fetchHtml(playerUrl)
      val contentUrl = parseJsonLdContentUrl(playerHtml)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      NetworkResult.Success(contentUrl)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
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
        .header("Referer", "$WATCHHENTAI_BASE/")
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  private fun parseJsonLdContentUrl(html: String): String? {
    val doc = Jsoup.parse(html)
    for (script in doc.select("script[type=\"application/ld+json\"]")) {
      val url =
        try {
          JSONObject(script.data()).optString("contentUrl")
            .takeIf { it.isNotBlank() }
        } catch (_: Exception) {
          null
        }
      if (url != null) return url
    }
    return Regex("\"contentUrl\"\\s*:\\s*\"([^\"]+)\"")
      .find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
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

/**
 * fix218: card thumbnail for one hentai fallback link, shared by
 * the fallback clients in this package. Live-probed 2026-12-12:
 * WatchHentai cards keep the real poster in `data-src` (the `src`
 * is a data: SVG placeholder) on an img that is a SIBLING of the
 * poster link / inside the title link's article; HentaiMama's
 * title link reaches its poster only through the series-card
 * article; Oppai cards carry a placeholder `img.aspect` BEFORE
 * the real `img.cover` (plus icon imgs); HStream/HentaiPlay keep
 * a plain img inside the link (HStream's src is site-relative).
 * So: imgs inside the link first (cover class first, aspect /
 * icon / avatar / logo classes skipped), then walk up to 5
 * ancestors while the ancestor holds at most one img — a wider
 * container (the results grid) holds many and would hand back
 * another card's poster. Per img, lazy attrs win over src:
 * data-src / data-lazy-src / data-original / data-thumb, then
 * the widest data-srcset / srcset entry, then src; data: URIs
 * and placeholder-looking URLs never count. Relative and
 * protocol-relative URLs resolve against the page base
 * (absUrl / URI.resolve). Null when the card truly has no
 * usable img — never a guessed URL.
 */
internal fun adultCardThumbUrl(link: Element): String? {
  adultThumbFromImgs(link.select("img"))?.let { return it }
  var ancestor = link.parent()
  var depth = 0
  while (ancestor != null && depth < 5) {
    val imgs = ancestor.select("img")
    if (imgs.size > 1) {
      // A multi-img card (e.g. Hentaigasm's .item-post, not
      // live-probed — its domain does not resolve from the VM):
      // the thumb anchor points at the same page as this link,
      // so its img is this card's, never a neighbour's.
      val ownHref = link.absUrl("href")
      for (anchor in ancestor.select("a[href]")) {
        if (anchor.absUrl("href") == ownHref) {
          adultThumbFromImgs(anchor.select("img"))?.let { return it }
        }
      }
      break
    }
    if (imgs.size == 1) adultThumbFromImgs(imgs)?.let { return it }
    ancestor = ancestor.parent()
    depth++
  }
  return null
}

private fun adultThumbFromImgs(imgs: List<Element>): String? {
  val ordered = imgs.sortedByDescending { it.hasClass("cover") }
  for (img in ordered) {
    // Exact class tokens only: HStream thumbs carry the Tailwind
    // "aspect-video" class, which must not read as Oppai's
    // placeholder "aspect" img.
    val cls = img.classNames()
    if ("aspect" in cls || "icon" in cls || "avatar" in cls || "logo" in cls) {
      continue
    }
    for (attr in listOf("data-src", "data-lazy-src", "data-original", "data-thumb")) {
      adultUsableThumb(img.absUrl(attr))?.let { return it }
    }
    for (attr in listOf("data-srcset", "srcset")) {
      val raw = img.attr(attr)
      if (raw.isNotBlank()) {
        adultSrcsetBest(raw, img.baseUri())?.let { return it }
      }
    }
    adultUsableThumb(img.absUrl("src"))?.let { return it }
  }
  return null
}

private fun adultUsableThumb(url: String): String? {
  val clean = url.trim().replace(" ", "%20")
  if (clean.isBlank() || clean.startsWith("data:", ignoreCase = true)) return null
  val lower = clean.lowercase().substringBefore('?')
  if (
    lower.endsWith(".svg") || "placeholder" in lower || "spacer" in lower ||
      "blank." in lower || "no-image" in lower || "noimage" in lower ||
      "/aspect." in lower
  ) {
    return null
  }
  return clean
}

private fun adultSrcsetBest(srcset: String, baseUri: String): String? {
  var bestUrl: String? = null
  var bestWidth = -1.0
  for (entry in srcset.split(',')) {
    val parts = entry.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (parts.isEmpty()) continue
    val width =
      parts.getOrNull(1)?.trim()?.removeSuffix("w")?.removeSuffix("x")
        ?.toDoubleOrNull() ?: 0.0
    if (width >= bestWidth) {
      bestWidth = width
      bestUrl = parts[0]
    }
  }
  val raw = bestUrl ?: return null
  val resolved =
    try {
      URI(baseUri).resolve(raw).toString()
    } catch (_: Exception) {
      when {
        raw.startsWith("//") -> "https:$raw"
        else -> raw
      }
    }
  return adultUsableThumb(resolved)
}

/**
 * fix234: publish date + view count read from ONE card's own
 * markup, shared by the hentai newest listings. The container
 * walk stops before any ancestor holding a neighbouring card
 * (another series/episode link, a second article / item-post /
 * clip-link), so a date or view count can never be borrowed
 * from the next card. Missing or implausible values stay
 * null / 0 — never invented; the caller sorts unknown dates
 * after every dated row instead of guessing an age.
 */
internal data class AdultCardMeta(
  val publishedAtUnix: Long?,
  val views: Long,
)

internal fun adultCardMeta(element: Element): AdultCardMeta {
  val container = adultOwnCardContainer(element)
  return AdultCardMeta(
    publishedAtUnix = adultCardPublishedAt(container),
    views = adultCardViews(container),
  )
}

private fun adultOwnCardContainer(element: Element): Element {
  val ownHref = element.absUrl("href")
  var best = element
  var current: Element? = element
  var depth = 0
  while (current != null && depth < 6) {
    val parent = current.parent() ?: break
    if (parent.select("article").size > 1 ||
      parent.select(".item-post").size > 1 ||
      parent.select("a.clip-link").size > 1
    ) {
      break
    }
    val foreignCard =
      parent.select("a[href]").any { anchor ->
        val href = anchor.absUrl("href")
        href.isNotBlank() && href != ownHref &&
          ("/series/" in href || "/tvshows/" in href ||
            "/videos/" in href || "-episode-" in href)
      }
    if (foreignCard) break
    best = parent
    current = parent
    depth++
  }
  return best
}

private fun adultValidUnix(raw: Long): Long? {
  val now = System.currentTimeMillis() / 1000L
  val seconds = if (raw > 10_000_000_000L) raw / 1000L else raw
  return seconds.takeIf { it in 946_684_800L..(now + 86_400L) }
}

private fun adultCardPublishedAt(container: Element): Long? {
  val stamped =
    listOf(container) + container.select("[data-timestamp]")
  for (node in stamped) {
    node.attr("data-timestamp").trim().toLongOrNull()
      ?.let { adultValidUnix(it) }
      ?.let { return it }
  }
  for (node in container.select("[datetime]")) {
    adultParseDateText(node.attr("datetime"))?.let { return it }
  }
  for (node in container.select(
    "meta[itemprop='datePublished'], meta[property='article:published_time']",
  )) {
    adultParseDateText(node.attr("content"))?.let { return it }
  }
  for (node in container.select(
    ".date, .posted-on, .entry-date, .post-date, .published, .time",
  )) {
    adultParseDateText(node.attr("title"))?.let { return it }
    adultParseDateText(node.text())?.let { return it }
  }
  return adultParseDateText(container.text())
}

private fun adultParseDateText(raw: String?): Long? {
  val text = raw?.trim().orEmpty()
  if (text.isBlank()) return null
  // Relative label the source itself printed ("5 hours ago").
  Regex(
    "(a|an|[0-9]+)\\s*(second|minute|hour|day|week|month|year)s?\\s+ago",
    RegexOption.IGNORE_CASE,
  ).find(text)?.let { match ->
    val amount =
      match.groupValues[1].toLongOrNull() ?: 1L
    val unitSeconds =
      when (match.groupValues[2].lowercase()) {
        "second" -> 1L
        "minute" -> 60L
        "hour" -> 3_600L
        "day" -> 86_400L
        "week" -> 604_800L
        "month" -> 2_592_000L
        else -> 31_536_000L
      }
    return adultValidUnix(
      System.currentTimeMillis() / 1000L - amount * unitSeconds,
    )
  }
  val month =
    "(January|February|March|April|May|June|July|August|" +
      "September|October|November|December)"
  val shapes =
    listOf(
      Regex(month + "\\s+[0-9]{1,2},?\\s+[0-9]{4}",
        RegexOption.IGNORE_CASE) to "MMMM d yyyy",
      Regex("[0-9]{1,2}\\s+" + month + "\\s+[0-9]{4}",
        RegexOption.IGNORE_CASE) to "d MMMM yyyy",
      Regex("(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\s+[0-9]{1,2},?\\s+[0-9]{4}",
        RegexOption.IGNORE_CASE) to "MMM d yyyy",
      Regex("[0-9]{1,2}\\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\s+[0-9]{4}",
        RegexOption.IGNORE_CASE) to "d MMM yyyy",
      Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:]+(?:\\.[0-9]+)?(?:Z|[+-][0-9:]+)?")
        to "yyyy-MM-dd'T'HH:mm:ssXXX",
      Regex("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
        to "yyyy-MM-dd HH:mm:ss",
      Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}") to "yyyy-MM-dd",
      Regex("[0-9]{1,2}/[0-9]{1,2}/[0-9]{4}") to "MM/dd/yyyy",
    )
  for ((regex, pattern) in shapes) {
    val found = regex.find(text)?.value ?: continue
    val cleaned = found.replace(",", " ").replace(Regex("\\s+"), " ")
    for (candidate in listOf(found, cleaned)) {
      try {
        val format = SimpleDateFormat(pattern, Locale.US)
        format.isLenient = false
        format.timeZone = TimeZone.getTimeZone("UTC")
        val parsed = format.parse(candidate.trim()) ?: continue
        adultValidUnix(parsed.time / 1000L)?.let { return it }
      } catch (_: Exception) {
        // Try the next known shape; unknown stays unknown.
      }
    }
  }
  return null
}

private fun adultParseCount(raw: String): Long {
  val match =
    Regex("([0-9][0-9,.]*)\\s*([KMBkmb])?")
      .find(raw) ?: return 0L
  val base =
    match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0L
  val multiplier =
    when (match.groupValues[2].uppercase()) {
      "K" -> 1_000.0
      "M" -> 1_000_000.0
      "B" -> 1_000_000_000.0
      else -> 1.0
    }
  return (base * multiplier).toLong().coerceAtLeast(0L)
}

private fun adultCardViews(container: Element): Long {
  for (node in container.select(
    ".views, .view-count, .post-views, [class*=view-count]",
  )) {
    val parsed = adultParseCount(node.text())
    if (parsed > 0L) return parsed
  }
  val match =
    Regex(
      "([0-9][0-9,.]*\\s*[KMBkmb]?)\\s*(?:views?|viewed)\\b",
      RegexOption.IGNORE_CASE,
    ).find(container.text()) ?: return 0L
  return adultParseCount(match.groupValues[1])
}
