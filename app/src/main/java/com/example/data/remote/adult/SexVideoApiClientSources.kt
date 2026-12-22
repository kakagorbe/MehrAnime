package com.example.data.remote.adult

import com.example.data.remote.common.executeCancellable
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.streaming.normalizeQualityLabel
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Tube sources of [SexVideoApiClient], split out mechanically in
 * fix184b so each file stays under the single-file push size cap:
 * XVideos/XNXX, xHamster, PornTrex, YouJizz, Tube8, Thumbzilla and
 * TNAFlix as internal extension functions on [SexVideoApiClient].
 * Bodies are unchanged from the class; the shared helpers and the
 * PornTrex session client stay in SexVideoApiClient.kt (internal
 * there for this file). Behavior is identical.
 */

// ------------------------------------------------------------------
// XVideos / XNXX (HTML scraping — same card family)
// ------------------------------------------------------------------

internal suspend fun SexVideoApiClient.xVideosSearch(
  keyword: String,
  genres: List<SexVideoGenre>,
  page: Int = 1,
): List<SexVideoItem> {
  val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
  // 1.0.36: 0-based `p` — verified live 2026-12-04 (p=0 vs p=1:
  // 28 vs 28 cards, 1 shared sticky card, deduped by pageUrl).
  val url = "https://www.xvideos.com/?k=" + encode(q) + "&p=${(page - 1).coerceAtLeast(0)}"
  return parseXVideosCards(fetchText(url), SexVideoSource.XVIDEOS)
}

internal suspend fun SexVideoApiClient.xVideosNew(page: Int = 1): List<SexVideoItem> {
  // 1.0.36: /new/<1-based>/ — verified live 2026-12-04 (/new/1/
  // vs /new/2/: 28 vs 28 cards, 1 shared sticky card).
  return parseXVideosCards(fetchText("https://www.xvideos.com/new/${page.coerceAtLeast(1)}/"), SexVideoSource.XVIDEOS)
}

internal suspend fun SexVideoApiClient.xNxxSearch(
  keyword: String,
  genres: List<SexVideoGenre>,
  page: Int = 1,
): List<SexVideoItem> {
  val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
  // 1.0.36: 0-based page segment — verified live 2026-12-04
  // (/0/ vs /1/: 36 vs 36 cards, zero overlap).
  val url = "https://www.xnxx.com/search/" + encode(q) + "/${(page - 1).coerceAtLeast(0)}/"
  return parseXVideosCards(fetchText(url), SexVideoSource.XNXX)
}

/**
 * `div.thumb-block` cards: `a[href^=/video.]` (XVideos) or
 * `a[href^=/video-]` (XNXX), title from `p.title a` (or the link's
 * title attr), thumb from `img[data-src]`, duration from `.duration`,
 * views from the metadata line when present.
 * 1.0.47: `link.absUrl("href")` is always "" — Jsoup.parse here
 * has NO base URI — so every card was dropped (feed n=0, verified
 * live 2026-12-04: /new/1/ returns 200 with 27 thumb-blocks and
 * relative `/video.<hash>/...` hrefs). Relative hrefs are now
 * resolved explicitly, same pattern as the FPV parser. XNXX cards
 * have no `p.title` — their title link is `div.thumb-under p a`
 * (title attr) — that fallback is what makes XNXX parse at all
 * (absUrl fix alone still yields 0 XNXX cards). Durations now
 * read "17 min" / "8min" (not "17:32"), and views read "149.6k
 * - Views" (capital V, dash separator) or bare "174.8k" (XNXX,
 * eye icon, no word) — [parseDuration]/[parseCompactCount]
 * tolerate both (verified live 2026-12-04).
 */
internal fun SexVideoApiClient.parseXVideosCards(
  html: String,
  source: SexVideoSource,
): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val hrefPrefix = if (source == SexVideoSource.XVIDEOS) "/video." else "/video-"
  val baseUrl = if (source == SexVideoSource.XVIDEOS) "https://www.xvideos.com" else "https://www.xnxx.com"
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  for (block in doc.select("div.thumb-block")) {
    val link = block.selectFirst("a[href^=\"$hrefPrefix\"]") ?: continue
    // 1.0.47: resolve the relative href explicitly — absUrl is
    // always "" here (no base URI); see the KDoc above.
    val rawHref = link.attr("href").trim()
    val pageUrl =
      when {
        rawHref.startsWith("http") -> rawHref
        rawHref.startsWith("/") -> baseUrl + rawHref
        else -> ""
      }.substringBefore("#").trim()
    if (pageUrl.isBlank()) continue
    val title =
      listOfNotNull(
        block.selectFirst("p.title a"),
        block.selectFirst("div.thumb-under p a"),
      ).firstNotNullOfOrNull { el ->
        el.attr("title").trim().ifBlank { el.text().trim() }.takeIf { it.isNotBlank() }
      } ?: link.attr("title").trim()
    if (title.isBlank()) continue
    val rawId =
      pageUrl.substringAfter(hrefPrefix).substringBefore("/").trim()
    if (rawId.isBlank()) continue
    // fix218: 16/26 cards ship the un-substituted THUMBNUM
    // template in data-src (404); frame 1 (xv_1_t.jpg) is
    // healthy but its _p upgrade 404s, so THUMBNUM cards
    // keep _t. First VALID attr wins: a lightbox-blank
    // data-src no longer hides a real src (or vice versa).
    val img = link.selectFirst("img") ?: block.selectFirst("img")
    val thumbUrl =
      listOf(img?.attr("data-src"), img?.attr("src"))
        .firstNotNullOfOrNull { raw ->
          val cleaned = raw?.trim()?.takeIf { it.isNotBlank() }
            ?: return@firstNotNullOfOrNull null
          val fixed = cleaned.replace("THUMBNUM", "1")
          validThumbUrl(
            if ("THUMBNUM" in cleaned) fixed
            else upgradeXVideosThumb(fixed),
          )
        }
    val metadataText = block.selectFirst(".metadata, p.metadata")?.text().orEmpty()
    val durationText =
      block.selectFirst(".duration")?.text()?.trim().orEmpty()
        .ifBlank {
          Regex("(\\d+)\\s*min").find(metadataText)?.groupValues?.getOrNull(0).orEmpty()
        }
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = source,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumbUrl,
        durationSeconds = parseDuration(durationText),
        views = parseCompactCount(metadataText),
        ratingPercent = null,
        publishedAtUnix = null,
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

/**
 * 1.0.38: XVideos/XNXX card thumbs are `_t.jpg` (600x337); the
 * same frame exists as `_p.jpg` (1280x720). Only rewrite URLs
 * that actually end in `_t.jpg`; anything else is left alone.
 * `_p` 404s for ~1 in 8 XVideos and ~1 in 2 XNXX thumbs, so the
 * Coil interceptor in CoilImageConfig retries a failed `_p.jpg`
 * with the `_t.jpg` URL — never ship `_p` without that fallback.
 */
internal fun SexVideoApiClient.upgradeXVideosThumb(url: String): String =
  if (url.endsWith("_t.jpg")) url.removeSuffix("_t.jpg") + "_p.jpg" else url

internal suspend fun SexVideoApiClient.xVideosVideoLinks(pageUrl: String): List<SexVideoLink> {
  // fix268: MP4s first (downloadable), then the page HLS
  // manifest as Auto — it carries up to 720p inside the cap
  // while the MP4 pair tops out lower; the healthy HLS path
  // was parsed nowhere. Shared by XVideos and XNXX.
  val html = fetchText(pageUrl)
  val out = ArrayList<SexVideoLink>()
  val high = Regex("setVideoUrlHigh\\('([^']+\\.mp4[^']*)'\\)").find(html)?.groupValues?.getOrNull(1)
  val low = Regex("setVideoUrlLow\\('([^']+\\.mp4[^']*)'\\)").find(html)?.groupValues?.getOrNull(1)
  if (!high.isNullOrBlank()) {
    out.add(SexVideoLink(url = high, qualityLabel = normalizeQualityLabel("360p"), height = 360, isDirectMp4 = true))
  }
  if (!low.isNullOrBlank() && low != high) {
    out.add(SexVideoLink(url = low, qualityLabel = normalizeQualityLabel("240p"), height = 240, isDirectMp4 = true))
  }
  val hls = Regex("setVideoHLS\\('([^']+\\.m3u8[^']*)'\\)").find(html)?.groupValues?.getOrNull(1)
  if (!hls.isNullOrBlank() && out.none { it.url == hls }) {
    out.add(SexVideoLink(url = hls, qualityLabel = "Auto", height = null, isDirectMp4 = false))
  }
  return out
}

// ------------------------------------------------------------------
// xHamster (HTML + embedded video JSON)
// ------------------------------------------------------------------

internal suspend fun SexVideoApiClient.xHamsterSearch(
  keyword: String,
  genres: List<SexVideoGenre>,
  page: Int = 1,
): List<SexVideoItem> {
  val q = (listOf(keyword) + genres.map { it.key }).filter { it.isNotBlank() }.joinToString(" ").trim()
  // 1.0.36: `?page=` (1-based) — verified live 2026-12-04
  // (pageLinkTemplate `?page={#}`; page 1 vs 2: 46 vs 46 videos,
  // zero overlap).
  val url = "https://xhamster.com/search/" + encode(q) + "?page=${page.coerceAtLeast(1)}"
  return parseXHamsterObjects(fetchText(url))
}

internal suspend fun SexVideoApiClient.xHamsterNewest(page: Int = 1): List<SexVideoItem> {
  // 1.0.36: /newest/<1-based>/ — verified live 2026-12-04
  // (pageLinkTemplate `/newest/{#}`; page 1 vs /2: 46 vs 46
  // videos, zero overlap; `?page=` is IGNORED here, so the
  // segment form is the only one that pages).
  val url =
    if (page <= 1) "https://xhamster.com/newest"
    else "https://xhamster.com/newest/${page.coerceAtLeast(1)}"
  return parseXHamsterObjects(fetchText(url))
}

internal suspend fun SexVideoApiClient.xHamsterMostViewed(page: Int = 1): List<SexVideoItem> {
  // fix235: /most-viewed + /most-viewed/<1-based> — verified
  // live 2026-12-13 (pageLinkTemplate `/most-viewed/{#}`, same
  // videoThumbProps objects as /newest).
  val url =
    if (page <= 1) "https://xhamster.com/most-viewed"
    else "https://xhamster.com/most-viewed/${page.coerceAtLeast(1)}"
  return parseXHamsterObjects(fetchText(url))
}

/**
 * The pages embed video objects (`videoThumbProps` array on search;
 * the same object shape on /newest). Preferred path: extract the
 * array and parse it as JSON (escaping handled natively). Fallback:
 * scan for the objects with a field-order regex.
 */
internal fun SexVideoApiClient.parseXHamsterObjects(html: String): List<SexVideoItem> {
  val arrayJson = extractJsonArray(html, "\"videoThumbProps\"")
  if (arrayJson != null) {
    try {
      val arr = JSONArray(arrayJson)
      val out = ArrayList<SexVideoItem>(arr.length())
      for (i in 0 until arr.length()) {
        xHamsterItem(arr.optJSONObject(i))?.let { out.add(it) }
      }
      if (out.isNotEmpty()) return out
    } catch (_: Exception) {
      // Fall through to the regex scan below.
    }
  }
  val out = LinkedHashMap<String, SexVideoItem>()
  val objRegex =
    Regex(
      "\"id\":(\\d+),\"duration\":(\\d+),\"created\":(\\d+),\"title\":\"((?:[^\"\\\\]|\\\\.)*)\",\"thumbId\":\\d+,\"videoType\":\"video\",\"pageURL\":\"(https://xhamster\\.com/videos/[^\"]+)\",\"thumbURL\":\"([^\"]+)\"(?:,\"imageURL\":\"([^\"]+)\")?",
    )
  for (match in objRegex.findAll(html)) {
    val pageUrl = match.groupValues[5]
    out.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.XHAMSTER,
        rawId = match.groupValues[1],
        title = jsonUnescape(match.groupValues[4]),
        pageUrl = pageUrl,
        thumbUrl =
          xHamsterThumbUrl(
            thumbUrl = match.groupValues[6].takeIf { it.isNotBlank() },
            imageUrl = match.groupValues[7].takeIf { it.isNotBlank() },
            createdUnix = match.groupValues[3].toLongOrNull(),
          ),
        durationSeconds = match.groupValues[2].toIntOrNull(),
        views = 0L,
        ratingPercent = null,
        publishedAtUnix = match.groupValues[3].toLongOrNull(),
        tags = emptyList(),
      )
    }
  }
  return out.values.toList()
}

internal fun SexVideoApiClient.xHamsterItem(obj: JSONObject?): SexVideoItem? {
  if (obj == null) return null
  val pageUrl = obj.optString("pageURL").trim()
  val title = obj.optString("title").trim()
  val id = obj.optString("id").trim()
  if (pageUrl.isBlank() || title.isBlank() || id.isBlank()) return null
  val created = obj.optLong("created", 0L).takeIf { it > 0 }
  return SexVideoItem(
    source = SexVideoSource.XHAMSTER,
    rawId = id,
    title = title,
    pageUrl = pageUrl,
    thumbUrl =
      xHamsterThumbUrl(
        thumbUrl = obj.optString("thumbURL").takeIf { it.isNotBlank() },
        imageUrl = obj.optString("imageURL").takeIf { it.isNotBlank() },
        createdUnix = created,
      ),
    durationSeconds = obj.optInt("duration", 0).takeIf { it > 0 },
    views = obj.optLong("views", 0L),
    ratingPercent = null,
    publishedAtUnix = created,
    tags = emptyList(),
  )
}

/**
 * 1.0.38: `imageURL` is the site's own og:image at 1280x720, vs
 * `thumbURL` at 526x298 — but for old/low-res videos `imageURL`
 * can be SMALLER than `thumbURL` (2013-2015 uploads measured
 * smaller). Trust it only for recent videos (created >= 2019-01-01);
 * older or undated videos keep `thumbURL`.
 */
internal fun SexVideoApiClient.xHamsterThumbUrl(
  thumbUrl: String?,
  imageUrl: String?,
  createdUnix: Long?,
): String? {
  // 1.0.47: validated — one place covers both call sites.
  // fix218: first VALID wins — an invalid imageURL falls
  // back to thumbURL (and vice versa) instead of shipping
  // a black poster.
  return if (imageUrl != null && createdUnix != null &&
    createdUnix >= SexVideoApiClient.XHAMSTER_IMAGE_URL_MIN_CREATED_UNIX
  ) {
    firstValidThumb(imageUrl, thumbUrl)
  } else {
    firstValidThumb(thumbUrl, imageUrl)
  }
}

internal suspend fun SexVideoApiClient.xHamsterVideoLinks(pageUrl: String): List<SexVideoLink> {
  // fix268: the page MP4 scrape usually finds only one low
  // rendition (144p) and the early return shadowed the HLS
  // manifest with the full ladder. MP4s stay first
  // (downloadable), HLS Auto always appended after.
  val html = fetchText(pageUrl).replace("\\/", "/")
  val out = ArrayList<SexVideoLink>()
  val mp4Regex = Regex("https://video\\d*\\.xhcdn\\.com/[^\"'\\s]*?/(\\d+)p\\.h264\\.mp4(?:\\?[^\"'\\s<>]*)?")
  for (match in mp4Regex.findAll(html)) {
    val height = match.groupValues[1].toIntOrNull() ?: continue
    if (height > SexVideoApiClient.MAX_ADULT_HEIGHT) continue
    val url = match.value.replace("&amp;", "&")
    if (out.none { it.url == url }) {
      out.add(
        SexVideoLink(
          url = url,
          qualityLabel = normalizeQualityLabel("${height}p"),
          height = height,
          isDirectMp4 = true,
        ),
      )
    }
  }
  out.sortByDescending { it.height ?: 0 }
  val hls = Regex("https://video-nss\\.xhcdn\\.com/[^\"'\\s]*?\\.m3u8(?:\\?[^\"'\\s<>]*)?")
    .find(html)?.value?.replace("&amp;", "&")
  if (!hls.isNullOrBlank() && out.none { it.url == hls }) {
    out.add(
      SexVideoLink(
        url = hls,
        qualityLabel = "Auto",
        height = null,
        isDirectMp4 = false,
      ),
    )
  }
  return out
}

// ------------------------------------------------------------------
// PornTrex (HTML scraping — KVS tube, 1.0.58)
// ------------------------------------------------------------------

internal suspend fun SexVideoApiClient.pornTrexSearch(
  keyword: String,
  page: Int = 1,
): List<SexVideoItem> {
  // 1.0.58: page 1 is `?q=`; page 2+ is the PATH form
  // `/search/<term>/<page>/` (verified live 2026-12-04: 85 vs 85
  // cards, 0 overlap; multi-word terms work with `+` AND `%20`
  // in the path — URLEncoder's `+` is used).
  val url =
    if (page <= 1) {
      "https://www.porntrex.com/search/?q=" + encode(keyword)
    } else {
      "https://www.porntrex.com/search/" + encode(keyword) + "/${page.coerceAtLeast(1)}/"
    }
  return parsePornTrexCards(fetchText(url))
}

internal suspend fun SexVideoApiClient.pornTrexFeed(page: Int = 1): List<SexVideoItem> =
  // 1.0.58: `/latest-updates/` (85/page, verified 2026-12-04;
  // p1 vs p2 share 2 sticky cards, deduped by pageUrl in the
  // merge). fix235: newest only — trending / top-rated have
  // their own real listings below.
  pornTrexListing("latest-updates", page)

internal suspend fun SexVideoApiClient.pornTrexMostPopular(page: Int = 1): List<SexVideoItem> =
  // fix235: `/most-popular/` — verified live 2026-12-13 (200,
  // same cards, views order).
  pornTrexListing("most-popular", page)

internal suspend fun SexVideoApiClient.pornTrexTopRated(page: Int = 1): List<SexVideoItem> =
  // fix235: `/top-rated/` — verified live 2026-12-13 (200,
  // same cards, rating order).
  pornTrexListing("top-rated", page)

private suspend fun SexVideoApiClient.pornTrexListing(
  segment: String,
  page: Int,
): List<SexVideoItem> {
  val url =
    if (page <= 1) {
      "https://www.porntrex.com/$segment/"
    } else {
      "https://www.porntrex.com/$segment/${page.coerceAtLeast(1)}/"
    }
  return parsePornTrexCards(fetchText(url))
}

/**
 * fix235: card age ("32 seconds ago" .. "5 years ago", verified
 * live 2026-12-13 on latest-updates) -> publish time. The LAST
 * match in the card text wins: the age sits after the title in
 * the card, so a title that itself says "3 days ago" cannot
 * shadow the real age. Month = 30 days, year = 365 days (the
 * site's own rounding is coarser than that anyway).
 */
private fun pornTrexPublishedAtUnix(cardText: String, nowUnix: Long): Long? {
  val match = Regex("(\\d+)\\s+(second|minute|hour|day|week|month|year)s?\\s+ago", RegexOption.IGNORE_CASE).findAll(cardText).lastOrNull() ?: return null
  val amount = match.groupValues[1].toLongOrNull() ?: return null
  val unitSeconds =
    when (match.groupValues[2].lowercase()) {
      "second" -> 1L
      "minute" -> 60L
      "hour" -> 3_600L
      "day" -> 86_400L
      "week" -> 604_800L
      "month" -> 2_592_000L
      "year" -> 31_536_000L
      else -> return null
    }
  return nowUnix - amount * unitSeconds
}

/**
 * One `div.video-preview-screen.video-item` card holds everything:
 * `a.thumb > img.cover[data-src]` (thumb), `div.viewsthumb`
 * ("11 130 views" — the space is the thousands separator),
 * `div.durations` ("8:10"), `p.inf > a` (title attr) and the
 * rating % in the `ul.list-unstyled` ("100%") and the relative
 * age ("32 seconds ago"), parsed into publishedAtUnix (fix235).
 */
internal fun SexVideoApiClient.parsePornTrexCards(html: String): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val nowUnix = System.currentTimeMillis() / 1000L
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  for (block in doc.select("div.video-preview-screen")) {
    val link = block.selectFirst("a[href^=\"https://www.porntrex.com/video/\"]") ?: continue
    val pageUrl = link.attr("href").trim().substringBefore("#").trim()
    if (pageUrl.isBlank()) continue
    val rawId =
      Regex("/video/(\\d+)/").find(pageUrl)?.groupValues?.getOrNull(1)
        ?.takeIf { it.isNotBlank() } ?: continue
    // fix218: the first /video/ link is a.thumb — no title
    // attr, empty text — so EVERY card was dropped (zero
    // cards everywhere, live 2026-12-12). The real title
    // sits in p.inf a[title], then the img alt.
    val titleLink = block.selectFirst("p.inf a")
    val title =
      titleLink?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
        ?: titleLink?.text()?.trim()?.takeIf { it.isNotBlank() }
        ?: block.selectFirst("img.cover")?.attr("alt")?.trim()
          ?.takeIf { it.isNotBlank() }
        ?: link.attr("title").trim().ifBlank { link.text().trim() }
          .takeIf { it.isNotBlank() }
        ?: continue
    val img = block.selectFirst("img.cover")
    val thumb =
      firstValidThumb(img?.attr("data-src"), img?.attr("src"))
    val durationText = block.selectFirst("div.durations")?.text()?.trim().orEmpty()
    // Collapse digit-space-digit ("11 130" -> "11130") before the
    // compact-count parse, or the space reads as a separator and
    // "11 130 views" parses as 130.
    val viewsText =
      block.selectFirst("div.viewsthumb")?.text()?.trim().orEmpty()
        .replace(Regex("(\\d)\\s+(\\d)"), "$1$2")
    val rating =
      Regex("(\\d+)%").find(block.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.PORNTREX,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumb,
        durationSeconds = parseDuration(durationText),
        views = parseCompactCount(viewsText),
        ratingPercent = rating,
        publishedAtUnix = pornTrexPublishedAtUnix(block.text(), nowUnix),
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

/**
 * Per-quality `get_file` MP4s from the video page (`video_url`
 * + `video_alt_url`, with their `*_text` labels), each resolved
 * in-session to its signed CDN URL — the same pattern as
 * [freePornVideosVideoLinks]. Empty when the page carries no
 * resolvable MP4.
 */
internal suspend fun SexVideoApiClient.pornTrexVideoLinks(pageUrl: String): List<SexVideoLink> {
  val html = fetchPornTrexText(pageUrl)
  val out = ArrayList<SexVideoLink>()
  val found = LinkedHashMap<Int, String>()
  val pairs =
    listOf(
      Regex("video_url: '([^']+)'").find(html)?.groupValues?.getOrNull(1) to
        Regex("video_url_text: '([^']+)'").find(html)?.groupValues?.getOrNull(1),
      Regex("video_alt_url: '([^']+)'").find(html)?.groupValues?.getOrNull(1) to
        Regex("video_alt_url_text: '([^']+)'").find(html)?.groupValues?.getOrNull(1),
    )
  for ((getFileUrl, label) in pairs) {
    if (getFileUrl.isNullOrBlank() || label.isNullOrBlank()) continue
    val height = Regex("(\\d+)").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
    if (height > SexVideoApiClient.MAX_ADULT_HEIGHT) continue
    found.getOrPut(height) { getFileUrl }
  }
  for ((height, getFileUrl) in found.entries.sortedByDescending { it.key }) {
    val cdnUrl = resolvePornTrexMp4(getFileUrl, pageUrl) ?: continue
    if (out.none { it.url == cdnUrl }) {
      out.add(
        SexVideoLink(
          url = cdnUrl,
          qualityLabel = normalizeQualityLabel("${height}p"),
          height = height,
          isDirectMp4 = true,
        ),
      )
    }
  }
  return out
}

/**
 * Follows one `get_file` URL in-session to its signed CDN URL.
 * Returns null when the resolve fails (410 without the session,
 * timeout) — the caller tries the next quality or reports the
 * source unavailable. The Range header keeps the probe to 1 KB:
 * only the final URL matters, never the bytes.
 *
 * 1.0.58 NOTE: from this VM the resolve 410s even WITH the
 * session cookies (the kt_ips cookie lists the IPs the session
 * has seen, and the VM's egress IPv6 rotates per connection, so
 * the next request comes from an IP the session does not know).
 * The phone keeps one IP per session (and adult traffic goes
 * through one route — proxy or VPN), so the phone test is the
 * real proof for PornTrex playback.
 */
internal suspend fun SexVideoApiClient.resolvePornTrexMp4(getFileUrl: String, referer: String): String? {
  return try {
    val request =
      Request.Builder()
        .url(getFileUrl)
        .header("Accept", "video/mp4,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .header("Referer", referer)
        .header("Range", "bytes=0-1023")
        .build()
    pornTrexSessionClient.executeCancellable(request).use { response ->
      if (!response.isSuccessful) return null
      val finalUrl = response.request.url.toString()
      finalUrl.takeIf { it.contains(".mp4") }
    }
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}

internal suspend fun SexVideoApiClient.fetchPornTrexText(url: String): String {
  val request =
    Request.Builder()
      .url(url)
      .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
      .header("User-Agent", CHROME_USER_AGENT)
      .build()
  return pornTrexSessionClient.fetchTextCancellable(request)
}

// ------------------------------------------------------------------
// YouJizz (HTML scraping + dataEncodings JSON, 1.0.58)
// ------------------------------------------------------------------

internal suspend fun SexVideoApiClient.youJizzSearch(
  keyword: String,
  page: Int = 1,
): List<SexVideoItem> {
  // 1.0.58: page 1 is `/search?q=` (302s to
  // `/search/<q>-1.html` — OkHttp follows); page 2+ is
  // `/search/<slug>-<N>.html`, the slug being the query words
  // joined with `-` (verified live 2026-12-04: 24 vs 24 cards,
  // 0 overlap).
  val url =
    if (page <= 1) {
      "https://www.youjizz.com/search?q=" + encode(keyword)
    } else {
      val slug = encode(keyword.trim().replace(Regex("\\s+"), "-"))
      "https://www.youjizz.com/search/$slug-${page.coerceAtLeast(1)}.html"
    }
  return parseYouJizzCards(fetchText(url))
}

internal suspend fun SexVideoApiClient.youJizzFeed(page: Int = 1): List<SexVideoItem> {
  // 1.0.58: the homepage IS the most-popular listing; page 2+
  // is `/most-popular/<N>.html` (verified live 2026-12-04: 24
  // cards). fix235: it is NOT a newest listing (no newest URL
  // found live 2026-12-13), so it serves trending only and is
  // out of the newest merge; search keeps using search.
  val url =
    if (page <= 1) {
      "https://www.youjizz.com/"
    } else {
      "https://www.youjizz.com/most-popular/${page.coerceAtLeast(1)}.html"
    }
  return parseYouJizzCards(fetchText(url))
}

internal suspend fun SexVideoApiClient.youJizzTopRated(page: Int = 1): List<SexVideoItem> {
  // fix235: `/top-rated/<1-based>.html` — verified live
  // 2026-12-13 (200, same cards, rating order).
  val url = "https://www.youjizz.com/top-rated/${page.coerceAtLeast(1)}.html"
  return parseYouJizzCards(fetchText(url))
}

/**
 * `div.video-thumb[data-videoId]` cards: `a.frame.video[href]`
 * (`/videos/<slug>-<id>.html`), `img[data-original]` (thumb),
 * `div.video-title a` (title — UPPERCASE as the site emits it,
 * kept as-is), `span.time` ("1:07:12"), `span.format-views`
 * (plain digits). The `data-clip` attribute is a PREVIEW clip,
 * never a stream — it is ignored here.
 */
internal fun SexVideoApiClient.parseYouJizzCards(html: String): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  for (block in doc.select("div.video-thumb[data-videoId]")) {
    val link = block.selectFirst("a.frame.video[href]") ?: continue
    val rawHref = link.attr("href").trim()
    val pageUrl =
      when {
        rawHref.startsWith("http") -> rawHref
        rawHref.startsWith("/") -> "https://www.youjizz.com" + rawHref
        else -> ""
      }.substringBefore("#").trim()
    if (pageUrl.isBlank()) continue
    val rawId =
      Regex("-(\\d+)\\.html").find(pageUrl)?.groupValues?.getOrNull(1)
        ?.takeIf { it.isNotBlank() } ?: continue
    val title =
      block.selectFirst("div.video-title a")?.text()?.trim()
        ?.takeIf { it.isNotBlank() } ?: continue
    val img = link.selectFirst("img") ?: block.selectFirst("img")
    val thumb =
      firstValidThumb(img?.attr("data-original"), img?.attr("src"))
    val durationText = block.selectFirst("span.time")?.text()?.trim().orEmpty()
    val viewsText = block.selectFirst("span.format-views")?.text()?.trim().orEmpty()
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.YOUJIZZ,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumb,
        durationSeconds = parseDuration(durationText),
        views = viewsText.replace(",", "").toLongOrNull() ?: 0L,
        ratingPercent = null,
        publishedAtUnix = null,
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

/**
 * `dataEncodings` JSON on the video page: one entry per quality
 * for the direct MP4 (cdne-mobile.youjizz.com) AND one for the
 * HLS master (abre-videos.youjizz.com `...-h264.mp4/master.m3u8`),
 * plus an "Auto" urlset master (skipped — the per-quality
 * masters cover it). MP4s first (downloadable), HLS after
 * (playback-only), each tallest first.
 *
 * 1.0.58 NOTE: the research report called this source HLS-only,
 * but the in-round live probe Range-GETs the cdne-mobile MP4s
 * 206 (video/mp4) — so MP4s are offered. If they fail on the
 * phone, drop the MP4 entries and keep HLS only.
 */
internal suspend fun SexVideoApiClient.youJizzVideoLinks(pageUrl: String): List<SexVideoLink> {
  val html = fetchText(pageUrl)
  val jsonArray = extractJsonArray(html, "dataEncodings") ?: return emptyList()
  val entries = runCatching { JSONArray(jsonArray) }.getOrNull() ?: return emptyList()
  val mp4s = ArrayList<SexVideoLink>()
  val hls = ArrayList<SexVideoLink>()
  for (i in 0 until entries.length()) {
    val entry = entries.optJSONObject(i) ?: continue
    val name = entry.optString("name").trim()
    if (name.equals("Auto", ignoreCase = true)) continue
    val filename = entry.optString("filename").trim().replace("&amp;", "&")
    if (filename.isBlank() || !filename.startsWith("//")) continue
    val height = entry.optString("quality").toIntOrNull() ?: continue
    if (height > SexVideoApiClient.MAX_ADULT_HEIGHT) continue
    val url = "https:$filename"
    val link =
      SexVideoLink(
        url = url,
        qualityLabel = normalizeQualityLabel(name),
        height = height,
        isDirectMp4 = !filename.contains("abre-videos"),
      )
    if (link.isDirectMp4) {
      if (mp4s.none { it.url == url }) mp4s.add(link)
    } else {
      if (hls.none { it.url == url }) hls.add(link)
    }
  }
  return (mp4s.sortedByDescending { it.height ?: 0 } + hls.sortedByDescending { it.height ?: 0 })
}

// ------------------------------------------------------------------
// Tube8 / Thumbzilla (Aylo engine — mediaDefinitions token, 1.0.58)
// ------------------------------------------------------------------

internal suspend fun SexVideoApiClient.tube8Search(
  keyword: String,
  page: Int = 1,
): List<SexVideoItem> {
  // 1.0.58: `/searches.html?q=` (32/page) + `&page=` (verified
  // live 2026-12-04: 32 vs 32 cards, 4 shared sticky cards,
  // deduped by pageUrl). Page 1 carries no `page` param.
  val url =
    "https://www.tube8.com/searches.html?q=" + encode(keyword) +
      if (page > 1) "&page=${page.coerceAtLeast(1)}" else ""
  return parseTube8Cards(fetchText(url))
}

internal suspend fun SexVideoApiClient.tube8Feed(page: Int = 1): List<SexVideoItem> {
  // 1.0.58: homepage is the newest listing; page 2+ is
  // `/newest/page/<N>/` (verified live 2026-12-04: 36 cards).
  val url =
    if (page <= 1) {
      "https://www.tube8.com/"
    } else {
      "https://www.tube8.com/newest/page/${page.coerceAtLeast(1)}/"
    }
  return parseTube8Cards(fetchText(url))
}

/**
 * `article.video-box[data-video-id]` cards: title from the
 * `aria-label` attribute, link `/porn-video/<id>/`, duration
 * from `div.video-duration span`, thumb from `img[data-src]`.
 * NO views on the cards (views 0, page order kept).
 * fix218: thumbUrl was hardcoded null because the signed
 * pix-cdn77.t8cdn `data-src` 403s without a Referer — Coil
 * now sends the tube8 Referer for t8cdn hosts (live-probed
 * 2026-12-12: 403 without, 200/206 with), so the real
 * poster ships. First valid attr wins.
 */
internal fun SexVideoApiClient.parseTube8Cards(html: String): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  // fix267: card tag/class drift — any video-box container,
    // id from the attribute or the href, title from aria-label,
    // link title or poster alt.
  for (block in doc.select("article.video-box, div.video-box, li.video-box")) {
    val link = block.selectFirst("a[href*=\"/porn-video/\"]") ?: continue
    val href = link.attr("href").trim()
    val rawId = block.attr("data-video-id").trim().takeIf { it.isNotBlank() }
      ?: Regex("/porn-video/(\\d+)").find(href)?.groupValues?.getOrNull(1)
      ?: continue
    val pageUrl = (
      if (href.startsWith("http")) href else "https://www.tube8.com" + href
      ).substringBefore("#").trim()
    if (pageUrl.isBlank()) continue
    val title = block.attr("aria-label").trim().takeIf { it.isNotBlank() }
      ?: link.attr("title").trim().takeIf { it.isNotBlank() }
      ?: block.selectFirst("img")?.attr("alt")?.trim()
        ?.takeIf { it.isNotBlank() }
      ?: continue
    val img = link.selectFirst("img") ?: block.selectFirst("img")
    val thumb =
      firstValidThumb(img?.attr("data-src"), img?.attr("src"))
    val durationText = block.selectFirst("div.video-duration span")?.text()?.trim().orEmpty()
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.TUBE8,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumb,
        durationSeconds = parseDuration(durationText),
        views = 0L,
        ratingPercent = null,
        publishedAtUnix = null,
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

internal suspend fun SexVideoApiClient.tube8VideoLinks(item: SexVideoItem): List<SexVideoLink> {
  // fix268: MP4 first (downloadable), HLS fallback when the
  // mp4 token/endpoint yields nothing — same shape as RedTube.
  val html = fetchText(item.pageUrl)
  val mp4 = ayloMediaLinks(html, item, kind = "mp4", isDirectMp4 = true, siteBase = "https://www.tube8.com")
  if (mp4.isNotEmpty()) return mp4
  return ayloMediaLinks(html, item, kind = "hls", isDirectMp4 = false, siteBase = "https://www.tube8.com")
}

internal suspend fun SexVideoApiClient.thumbzillaSearch(
  keyword: String,
  page: Int = 1,
): List<SexVideoItem> {
  // 1.0.58: `/search/?query=` (32/page) + `&page=` (verified
  // live 2026-12-04: 32 vs 32 cards, 0 overlap). Page 1
  // carries no `page` param.
  val url =
    "https://www.thumbzilla.com/search/?query=" + encode(keyword) +
      if (page > 1) "&page=${page.coerceAtLeast(1)}" else ""
  return parseThumbzillaCards(fetchText(url))
}

internal suspend fun SexVideoApiClient.thumbzillaFeed(page: Int = 1): List<SexVideoItem> {
  // 1.0.58: the homepage listing; page 2+ is `/?page=<N>`
  // (verified live 2026-12-04: 44 cards).
  val url =
    if (page <= 1) {
      "https://www.thumbzilla.com/"
    } else {
      "https://www.thumbzilla.com/?page=${page.coerceAtLeast(1)}"
    }
  return parseThumbzillaCards(fetchText(url))
}

/**
 * Same `article.video-box[data-video-id]` family as Tube8, but
 * the link is `/watch/<id>/` and the thumb IS a real `.jpg`
 * (`img[data-src]`, fi1-ph.ypncdn.com — validThumbUrl accepts
 * it). Duration from `div.video-duration span`; no views on the
 * cards (views 0, page order kept).
 */
internal fun SexVideoApiClient.parseThumbzillaCards(html: String): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  // fix267: same card drift as Tube8 (shared Aylo markup).
  for (block in doc.select("article.video-box, div.video-box, li.video-box")) {
    val link = block.selectFirst("a[href*=\"/watch/\"]") ?: continue
    val href = link.attr("href").trim()
    val rawId = block.attr("data-video-id").trim().takeIf { it.isNotBlank() }
      ?: Regex("/watch/(\\d+)").find(href)?.groupValues?.getOrNull(1)
      ?: continue
    val pageUrl = (
      if (href.startsWith("http")) href
      else "https://www.thumbzilla.com" + href
      ).substringBefore("#").trim()
    if (pageUrl.isBlank()) continue
    val title = block.attr("aria-label").trim().takeIf { it.isNotBlank() }
      ?: link.attr("title").trim().takeIf { it.isNotBlank() }
      ?: block.selectFirst("img")?.attr("alt")?.trim()
        ?.takeIf { it.isNotBlank() }
      ?: continue
    val img = link.selectFirst("img") ?: block.selectFirst("img")
    val thumb =
      firstValidThumb(img?.attr("data-src"), img?.attr("src"))
    val durationText = block.selectFirst("div.video-duration span")?.text()?.trim().orEmpty()
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.THUMBZILLA,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumb,
        durationSeconds = parseDuration(durationText),
        views = 0L,
        ratingPercent = null,
        publishedAtUnix = null,
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

internal suspend fun SexVideoApiClient.thumbzillaVideoLinks(item: SexVideoItem): List<SexVideoLink> {
  // fix268: direct MP4s are live again (verified 2026-12-22,
  // 720/480/240 all 206 video/mp4 on 3 samples); the old
  // "MP4s 410" note is stale. MP4 first so download works,
  // HLS fallback — same shape as RedTube.
  val html = fetchText(item.pageUrl)
  val mp4 = ayloMediaLinks(html, item, kind = "mp4", isDirectMp4 = true, siteBase = "https://www.thumbzilla.com")
  if (mp4.isNotEmpty()) return mp4
  return ayloMediaLinks(html, item, kind = "hls", isDirectMp4 = false, siteBase = "https://www.thumbzilla.com")
}

/**
 * The Aylo `mediaDefinitions` token flow, shared by Tube8 and
 * Thumbzilla (and the same shape as RedTube's [redTubeMediaLinks],
 * whose token regex and vkey check are reused): the video page
 * carries `/media/<kind>/?s=<base64url token>` links (JSON-escaped
 * as `\/media\/<kind>\/?s=`); the token's `vkey` must equal the
 * video's own id (a token for another video — related videos'
 * embeds on the same page — is skipped); the endpoint returns a
 * JSON array of {format, quality, videoUrl}. Only the first token
 * that yields links is used. Tube8 asks for `mp4` (direct MP4s),
 * Both ask `mp4` first and fall back to `hls` (fix268).
 */
internal suspend fun SexVideoApiClient.ayloMediaLinks(
  html: String,
  item: SexVideoItem,
  kind: String,
  isDirectMp4: Boolean,
  siteBase: String,
): List<SexVideoLink> {
  val tokenRegex = Regex("""\\?/media\\?/$kind\\?/?\?s=([A-Za-z0-9+/=_-]+)""")
  val out = ArrayList<SexVideoLink>()
  for (match in tokenRegex.findAll(html)) {
    val token = match.groupValues[1]
    if (redTubeTokenVkey(token) != item.rawId) continue
    val endpoint =
      "$siteBase/media/$kind?s=" + URLEncoder.encode(token, "UTF-8")
    val json =
      runCatching { fetchTextWithReferer(endpoint, item.pageUrl) }.getOrNull() ?: continue
    val entries = runCatching { JSONArray(json) }.getOrNull() ?: continue
    for (i in 0 until entries.length()) {
      val entry = entries.optJSONObject(i) ?: continue
      if (entry.optString("format") != kind) continue
      val height = entry.optString("quality").toIntOrNull() ?: continue
      if (height > SexVideoApiClient.MAX_ADULT_HEIGHT) continue
      val url = entry.optString("videoUrl").replace("&amp;", "&")
      if (url.isBlank() || out.any { it.url == url }) continue
      out.add(
        SexVideoLink(
          url = url,
          qualityLabel = normalizeQualityLabel("${height}p"),
          height = height,
          isDirectMp4 = isDirectMp4,
        ),
      )
    }
    if (out.isNotEmpty()) return out.sortedByDescending { it.height ?: 0 }
  }
  return out
}

// ------------------------------------------------------------------
// TNAFlix (HTML scraping, 1.0.58)
// ------------------------------------------------------------------

internal suspend fun SexVideoApiClient.tnaFlixSearch(
  keyword: String,
  page: Int = 1,
): List<SexVideoItem> {
  // 1.0.58: the search param is `what`, NOT `query` (`?query=`
  // returns an empty 200 — verified live 2026-12-04). 52/page
  // + `&page=` (0 overlap p1 vs p2). Page 1 carries no `page`
  // param.
  val url =
    "https://www.tnaflix.com/search?what=" + encode(keyword) +
      if (page > 1) "&page=${page.coerceAtLeast(1)}" else ""
  return parseTnaFlixCards(fetchText(url))
}

internal suspend fun SexVideoApiClient.tnaFlixFeed(page: Int = 1): List<SexVideoItem> {
  // 1.0.58: the homepage IS the featured listing; page 2+ is
  // `/featured/<N>` (verified live 2026-12-04: 56 cards).
  val url =
    if (page <= 1) {
      "https://www.tnaflix.com/"
    } else {
      "https://www.tnaflix.com/featured/${page.coerceAtLeast(1)}"
    }
  return parseTnaFlixCards(fetchText(url))
}

/**
 * `div[data-vid]` cards: `a.video-thumb[href]` (the video page),
 * `img[data-src]` (thumb), `div.thumb-icon.video-duration`
 * ("14:31"), `div.thumb-icon.max-quality` ("720p" — the site's
 * claim, never trusted for the stream label), `a.video-title`
 * (title), views from the eye-icon div ("27.3K"), rating % from
 * the thumb-up div ("92%").
 */
internal fun SexVideoApiClient.parseTnaFlixCards(html: String): List<SexVideoItem> {
  val doc = Jsoup.parse(html)
  val byUrl = LinkedHashMap<String, SexVideoItem>()
  for (block in doc.select("div[data-vid]")) {
    val rawId = block.attr("data-vid").trim().takeIf { it.isNotBlank() } ?: continue
    val link = block.selectFirst("a.video-thumb[href]") ?: continue
    val pageUrl = link.attr("href").trim().substringBefore("#").trim()
    if (pageUrl.isBlank()) continue
    val title =
      block.selectFirst("a.video-title")?.text()?.trim()
        ?.takeIf { it.isNotBlank() } ?: continue
    // fix218: src fallback — 1/60 cards carry only a valid
    // src and lost their poster (live 2026-12-12).
    val img = link.selectFirst("img") ?: block.selectFirst("img")
    val thumb =
      firstValidThumb(img?.attr("data-src"), img?.attr("src"))
    val durationText = block.selectFirst("div.thumb-icon.video-duration")?.text()?.trim().orEmpty()
    val viewsText = block.selectFirst("i.icon-eye")?.parent()?.text()?.trim().orEmpty()
    val rating =
      block.selectFirst("i.icon-thumb-up")?.parent()?.text()?.let { text ->
        Regex("(\\d+)%").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
      }
    byUrl.getOrPut(pageUrl) {
      SexVideoItem(
        source = SexVideoSource.TNAFLIX,
        rawId = rawId,
        title = title,
        pageUrl = pageUrl,
        thumbUrl = thumb,
        durationSeconds = parseDuration(durationText),
        views = parseCompactCount(viewsText),
        ratingPercent = rating,
        publishedAtUnix = null,
        tags = emptyList(),
      )
    }
  }
  return byUrl.values.toList()
}

/**
 * Direct MP4s in the video page HTML:
 * `cdnl.tnaflix.com/<3 path parts>/<id>/<slug>-<N>p.mp4?secure=...`.
 * The match requires the video's own id in the path AND a
 * `-<N>p.mp4` filename — related videos' `trailer.mp4` links
 * (same host, other ids) can never match. Qualities seen live:
 * 144/240/360/480 — the 480p cap is the site's, not ours.
 */
internal suspend fun SexVideoApiClient.tnaFlixVideoLinks(item: SexVideoItem): List<SexVideoLink> {
  val html = fetchText(item.pageUrl)
  val out = ArrayList<SexVideoLink>()
  // fix267: the CDN path carries two OR three numeric
  // segments before the video's own id; own-id only, so a
  // related video's file can never match.
  val mp4Regex =
    Regex("https://[a-z0-9]+\\.tnaflix\\.com/(?:\\d+/){2,3}${item.rawId}/[^\"'\\s<>]*?-(\\d+)p\\.mp4[^\"'\\s<>]*")
  for (match in mp4Regex.findAll(html)) {
    val height = match.groupValues[1].toIntOrNull() ?: continue
    if (height > SexVideoApiClient.MAX_ADULT_HEIGHT) continue
    val url = match.value.replace("&amp;", "&")
    if (out.none { it.url == url }) {
      out.add(
        SexVideoLink(
          url = url,
          qualityLabel = normalizeQualityLabel("${height}p"),
          height = height,
          isDirectMp4 = true,
        ),
      )
    }
  }
  return out.sortedByDescending { it.height ?: 0 }
}
