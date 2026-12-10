package com.example.data.remote.adult

import com.example.data.remote.common.AdultContentBlacklist
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup

// fix209: split out of SexVideoApiClient.kt (payload cap);
// behaviour unchanged from the staged enrich block.

// ------------------------------------------------------------------
// fix209 workB: details enrich (description / tags / uploader /
// date / trailer / premium) from the video's own page.
//
// Live evidence 2026-12-10 through the app's worker route:
// - FreePornVideos page: real og:description, meta keywords =
//   tags + model, JSON-LD VideoObject uploadDate. A trailer
//   page answers og:description "Default site description."
//   (rejected below, never shown).
// - Pornhub page: og:description is SEO boilerplate ("Watch X
//   on Pornhub.com, the best hardcore porn site...") and is
//   rejected; the real fields are categories_in_video,
//   uploaderLink (model/channel name) and
//   video_date_published / JSON-LD uploadDate. Premium markers
//   on a normal and on a trailer page read "isPremium":0,
//   'premium_video' : 'No', "saleVideo":false,
//   "isPaidDownload":false — the 1/Yes/true forms are the
//   premium signal (no positive premium page was reachable
//   live; the Webmasters API carries no premium/trailer field
//   at all, and trailer videos are titled "(OFFICIAL
//   TRAILER)" / "(Trailer)").
// - RedTube page: og:description is boilerplate too, but it
//   carries "Uploaded by <name>"; tags/date already come from
//   its API. JSON-LD uploadDate is present.
// - XVideos / Eporner / HQPorner refuse the worker egress
//   (403 / JS challenge / Cloudflare challenge live), exactly
//   why the app routes them via proxy/direct; the parser is
//   generic (JSON-LD, og/meta, keywords, tag links) so it
//   works on whatever page the app's own route returns, and
//   a gate/challenge answer is never negative-cached.
//
// Details-page only: one bounded fetch when the card is
// incomplete, session-cached (positive and negative, gate
// answers excluded). Lists never wait on this.
// ------------------------------------------------------------------
private val detailsCacheLock = Any()
private val detailsCache = LinkedHashMap<String, SexVideoItem?>()

suspend fun SexVideoApiClient.fetchVideoDetails(item: SexVideoItem): SexVideoItem? {
  if (item.isDetailsComplete()) return item
  val key = titleCacheKey(item) ?: return null
  synchronized(detailsCacheLock) {
    if (key in detailsCache) return detailsCache[key]
  }
  var botResponse = false
  val enriched =
    try {
      withTimeoutOrNull(SexVideoApiClient.DETAILS_FETCH_TIMEOUT_MS) {
        var html = fetchDetailsPage(item)
        if (isBotPage(html)) {
          // Gate/lite answers are unstable (fix208): one
          // retry, like pornhubSearch, then give up without
          // caching so the next open can succeed.
          html = fetchDetailsPage(item)
        }
        botResponse = isBotPage(html)
        if (botResponse) null else parseVideoDetails(item, html)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  if (!botResponse) {
    synchronized(detailsCacheLock) {
      detailsCache[key] = enriched
      while (detailsCache.size > SexVideoApiClient.MAX_CACHED_TITLES) {
        detailsCache.remove(detailsCache.keys.first())
      }
    }
  }
  return enriched
}

private suspend fun SexVideoApiClient.fetchDetailsPage(item: SexVideoItem): String =
  if (item.source == SexVideoSource.FREEPORNVIDEOS) {
    fetchFpvText(item.pageUrl)
  } else {
    fetchTextWithReferer(item.pageUrl, item.source.baseUrl + "/")
  }

private fun isBotPage(html: String): Boolean =
  "<title>Pornhub</title>" in html ||
    "<title>Redtube</title>" in html ||
    "<title>Just a moment...</title>" in html ||
    (html.length < 20_000 && "ageDisclaimer" in html)

private fun SexVideoItem.isDetailsComplete(): Boolean =
  !description.isNullOrBlank() &&
    tags.isNotEmpty() &&
    !uploader.isNullOrBlank() &&
    publishedAtUnix != null

internal fun SexVideoApiClient.parseVideoDetails(
  item: SexVideoItem,
  html: String,
): SexVideoItem {
  val doc = Jsoup.parse(html, item.pageUrl)
  // JSON-LD VideoObject (FPV / Pornhub / RedTube live).
  var ldDescription: String? = null
  var ldUploadDate: String? = null
  var ldAuthor: String? = null
  for (script in doc.select("script[type=application/ld+json]")) {
    val obj =
      runCatching { JSONObject(script.data()) }.getOrNull()
        ?: continue
    if (obj.optString("@type") != "VideoObject") continue
    ldDescription = obj.optString("description").takeIf { it.isNotBlank() }
    ldUploadDate = obj.optString("uploadDate").takeIf { it.isNotBlank() }
    ldAuthor =
      obj.optJSONObject("author")?.optString("name")
        ?.takeIf { it.isNotBlank() }
        ?: obj.optString("author").takeIf { it.isNotBlank() }
  }
  val description =
    listOf(
      ldDescription,
      doc.selectFirst("meta[property=og:description]")
        ?.attr("content"),
      doc.selectFirst("meta[name=description]")?.attr("content"),
    ).firstNotNullOfOrNull { cleanDescription(it, item.title) }
  // Tags: card tags + keywords meta (FPV live) + Pornhub
  // categories_in_video + tag links. Blacklist-filtered.
  val tags = LinkedHashSet<String>()
  tags.addAll(item.tags)
  doc.selectFirst("meta[name=keywords]")?.attr("content")
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.length in 2..40 }
    ?.let { tags.addAll(it) }
  Regex("'categories_in_video'\\s*:\\s*'([^']*)'")
    .find(html)?.groupValues?.getOrNull(1)
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotBlank() }
    ?.let { tags.addAll(it) }
  for (link in doc.select("a[href*=/tags/], a[rel=tag]")) {
    val text = link.text().trim()
    if (text.length in 2..40) tags.add(text)
  }
  val cleanTags =
    tags.filter { !AdultContentBlacklist.isBlockedText(it) }
      .take(40)
  // Uploader: Pornhub uploaderLink title, RedTube
  // "Uploaded by X" inside its boilerplate og:description,
  // JSON-LD author, meta author.
  val ogDescription =
    doc.selectFirst("meta[property=og:description]")
      ?.attr("content").orEmpty()
  val uploader =
    Regex("uploaderLink[\\s\\S]{0,300}?title=\\"([^\\"]+)\\"")
      .find(html)?.groupValues?.getOrNull(1)?.trim()
      ?.takeIf { it.isNotBlank() }
      ?: Regex("Uploaded by ([A-Za-z0-9_.-]{2,40})")
        .find(ogDescription)?.groupValues?.getOrNull(1)
      ?: ldAuthor
      ?: doc.selectFirst("meta[name=author]")?.attr("content")
        ?.trim()?.takeIf { it.isNotBlank() }
  val publishedAt =
    item.publishedAtUnix
      ?: parseUploadDate(ldUploadDate)
      ?: parseUploadDate(
        doc.selectFirst("meta[property=video:release_date]")
          ?.attr("content"),
      )
      ?: parseUploadDate(
        doc.selectFirst("meta[property=article:published_time]")
          ?.attr("content"),
      )
      ?: Regex("'video_date_published'\\s*:\\s*'(\\d{8})'")
        .find(html)?.groupValues?.getOrNull(1)
        ?.let { parseUploadDate(it) }
  val premium =
    item.isPremium ||
      "\"isPremium\":1" in html ||
      "'premium_video' : 'Yes'" in html ||
      "\"saleVideo\":true" in html ||
      "\"isPaidDownload\":true" in html ||
      doc.select(
        ".video-premium, [class*=premiumBadge], " +
          "[class*=premium-badge], [class*=premium-label]",
      ).isNotEmpty()
  return item.copy(
    title = AdultTitles.better(
      item.title,
      AdultTitles.cleanPageTitle(
        doc.selectFirst("meta[property=og:title]")
          ?.attr("content"),
      ),
    ),
    description = item.description ?: description,
    uploader = item.uploader ?: uploader
      ?.takeIf { !AdultContentBlacklist.isBlockedText(it) },
    publishedAtUnix = publishedAt,
    tags = cleanTags.ifEmpty { item.tags },
    isTrailer = item.isTrailer || isTrailerTitle(item.title),
    isPremium = premium,
  )
}

/** Real description only — SEO boilerplate never shows. */
private fun cleanDescription(
  raw: String?,
  title: String,
): String? {
  val text = raw?.trim().orEmpty()
  if (text.length < 10) return null
  if (text.equals(title.trim(), ignoreCase = true)) return null
  val lower = text.lowercase()
  val boilerplate =
    listOf(
      "default site description",
      "the best hardcore porn site",
      "widest selection of free",
      "home of free",
      "watch free porn",
    )
  if (boilerplate.any { it in lower }) return null
  if (lower.startsWith("watch ") && " on " in lower) return null
  if (AdultContentBlacklist.isBlockedText(text)) return null
  return text.take(1000)
}

private fun parseUploadDate(raw: String?): Long? {
  val text = raw?.trim().orEmpty()
  if (text.isBlank()) return null
  val patterns =
    listOf(
      "yyyy-MM-dd'T'HH:mm:ssXXX",
      "yyyy-MM-dd'T'HH:mm:ss'Z'",
      "yyyy-MM-dd HH:mm:ss",
      "yyyy-MM-dd",
      "yyyyMMdd",
    )
  for (pattern in patterns) {
    val parsed =
      runCatching {
        SimpleDateFormat(pattern, Locale.US).apply {
          isLenient = false
          timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.parse(text)?.time?.div(1000L)
      }.getOrNull()
    if (parsed != null && parsed > 0L) return parsed
  }
  return null
}

