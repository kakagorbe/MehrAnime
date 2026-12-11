package com.example.data.remote.adult

import com.example.data.remote.common.AdultContentBlacklist
import com.example.data.remote.common.DiagLogger
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
// answers excluded). fix215 also reuses it, short-capped
// and budgeted, for multi-genre proof (bottom of file).
// ------------------------------------------------------------------
private val detailsCacheLock = Any()
private val detailsCache = LinkedHashMap<String, SexVideoItem?>()

suspend fun SexVideoApiClient.fetchVideoDetails(
  item: SexVideoItem,
  // fix215: the multi-genre verification passes a short
  // per-fetch cap; the details screen keeps the default.
  timeoutMs: Long = SexVideoApiClient.DETAILS_FETCH_TIMEOUT_MS,
): SexVideoItem? {
  if (item.isDetailsComplete()) return item
  val key = titleCacheKey(item) ?: return null
  synchronized(detailsCacheLock) {
    if (key in detailsCache) {
      val cached = detailsCache[key]
      // fix215: a cached null / tagless card is "unknown"
      // for verification — a short-cap call refetches
      // instead of dropping the card on a stale failure.
      if (timeoutMs >= SexVideoApiClient.DETAILS_FETCH_TIMEOUT_MS ||
        (cached != null && cached.tags.isNotEmpty())
      ) {
        return cached
      }
    }
  }
  var botResponse = false
  val enriched =
    try {
      withTimeoutOrNull(timeoutMs) {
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
  // fix215: a short-cap verification call that timed out /
  // came back tagless is "unknown", never a negative verdict
  // — do not session-cache it, or every later page would
  // drop the card without a fresh chance. The default
  // details call keeps its positive+negative caching.
  val unknownFromShortCap =
    timeoutMs < SexVideoApiClient.DETAILS_FETCH_TIMEOUT_MS &&
      (enriched == null || enriched.tags.isEmpty())
  if (!botResponse && !unknownFromShortCap) {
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
  when (item.source) {
    SexVideoSource.FREEPORNVIDEOS -> fetchFpvText(item.pageUrl)
    // fix215: PornTrex pages are session-bound like its
    // search (see fetchPornTrexText) — the plain referer
    // fetch reads a gate page without the session cookies.
    SexVideoSource.PORNTREX -> fetchPornTrexText(item.pageUrl)
    else ->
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
    Regex("uploaderLink[\\s\\S]{0,300}?title=\"([^\"]+)\"")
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


// ------------------------------------------------------------------
// fix215: multi-genre AND verification for the ten tagless
// scrape sources. With 2+ genres picked, keyword search alone
// does not prove a card carries every genre (the three API
// sources prove it from card tags in filterSearchResults).
// Order of proof, cheapest first:
// 1. title / URL-slug whole words (SexVideoGenres) — free;
// 2. a session-cached definitive verdict for this exact
//    genre set (proven enriched card, or proven missing);
// 3. a budgeted details-page fetch: tags carrying every
//    genre keep the card (replaced by the tagged enriched
//    card, so the AND re-check stays in one place), a
//    non-empty tag list missing a genre drops it for good,
//    and null / timeout / empty tags drop it from THIS page
//    only — unknown is never cached as a negative.
// Budgets: round-robin across sources so no source starves
// the others, at most 20 fetches per source and 60 overall,
// 6 at a time on their own semaphore, 4 s per fetch inside
// an 8 s overall budget. Candidates left over, or any
// unknown, mark the page incomplete (complete=false), so
// the page cache keeps it only briefly and a re-open can
// finish the proof. Staged snapshots never run this — they
// show the cheap proof only; this runs once, on the final
// raw per-source lists, before the final merge. hasMore is
// still judged by the caller on the untouched raw pages.
// ------------------------------------------------------------------
internal val SEX_VIDEO_SOURCES_WITHOUT_CARD_TAGS: Set<SexVideoSource> =
  setOf(
    SexVideoSource.HQPORNER,
    SexVideoSource.FREEPORNVIDEOS,
    SexVideoSource.XVIDEOS,
    SexVideoSource.XNXX,
    SexVideoSource.XHAMSTER,
    SexVideoSource.PORNTREX,
    SexVideoSource.YOUJIZZ,
    SexVideoSource.TUBE8,
    SexVideoSource.THUMBZILLA,
    SexVideoSource.TNAFLIX,
  )

private const val GENRE_VERIFY_PER_SOURCE_CAP = 20
private const val GENRE_VERIFY_TOTAL_CAP = 60
private const val GENRE_VERIFY_CONCURRENCY = 6
private const val GENRE_VERIFY_BUDGET_MS = 8_000L
private const val GENRE_VERIFY_FETCH_TIMEOUT_MS = 4_000L

// Definitive verdicts only: proven enriched card, or null
// for proven-missing. Unknown never lands here.
private val genreVerdictLock = Any()
private val genreVerdictCache = LinkedHashMap<String, SexVideoItem?>()

internal suspend fun SexVideoApiClient.verifyMultiGenreRaw(
  rawPerSource: List<List<SexVideoItem>>,
  activeSources: List<SexVideoSource>,
  genres: List<SexVideoGenre>,
): Pair<List<List<SexVideoItem>>, Boolean> {
  val startedAtMs = System.currentTimeMillis()
  val genreSetKey = genres.map { it.key }.sorted().joinToString(",")
  var complete = true
  var cheapKept = 0
  var cacheKept = 0
  var cacheDropped = 0
  // Kept card per raw slot (null = dropped), order preserved.
  val kept: List<Array<SexVideoItem?>> =
    rawPerSource.map { arrayOfNulls(it.size) }
  // Unknown candidates per source: (source index, raw index, item).
  val candidatesPerSource: List<MutableList<Triple<Int, Int, SexVideoItem>>> =
    rawPerSource.map { mutableListOf() }
  rawPerSource.forEachIndexed { sourceIndex, raw ->
    val source = activeSources[sourceIndex]
    if (source !in SEX_VIDEO_SOURCES_WITHOUT_CARD_TAGS) {
      raw.forEachIndexed { index, item -> kept[sourceIndex][index] = item }
      return@forEachIndexed
    }
    raw.forEachIndexed { index, item ->
      when {
        SexVideoGenres.titleOrSlugCarriesAllGenres(
          item.title,
          item.pageUrl,
          genres,
        ) || SexVideoGenres.tagsCarryAllGenres(item.tags, genres) -> {
          kept[sourceIndex][index] = item
          cheapKept++
        }
        item.pageUrl.isBlank() -> complete = false
        else -> {
          val key = source.name + "|" + item.pageUrl + "|" + genreSetKey
          val cached =
            synchronized(genreVerdictLock) {
              if (key in genreVerdictCache) {
                true to genreVerdictCache[key]
              } else {
                false to null
              }
            }
          if (cached.first) {
            kept[sourceIndex][index] = cached.second
            if (cached.second != null) cacheKept++ else cacheDropped++
          } else {
            candidatesPerSource[sourceIndex]
              .add(Triple(sourceIndex, index, item))
          }
        }
      }
    }
  }
  // Round-robin selection under the per-source / total caps.
  val selected = mutableListOf<Triple<Int, Int, SexVideoItem>>()
  var round = 0
  while (selected.size < GENRE_VERIFY_TOTAL_CAP &&
    round < GENRE_VERIFY_PER_SOURCE_CAP
  ) {
    var progressed = false
    for (queue in candidatesPerSource) {
      if (selected.size >= GENRE_VERIFY_TOTAL_CAP) break
      queue.getOrNull(round)?.let {
        selected.add(it)
        progressed = true
      }
    }
    if (!progressed) break
    round++
  }
  val totalCandidates = candidatesPerSource.sumOf { it.size }
  if (selected.size < totalCandidates) complete = false
  var proven = 0
  var missing = 0
  var unknown = totalCandidates - selected.size
  if (selected.isNotEmpty()) {
    val resultsLock = Any()
    val results = HashMap<String, SexVideoItem?>()
    val semaphore = Semaphore(GENRE_VERIFY_CONCURRENCY)
    val finished =
      withTimeoutOrNull(GENRE_VERIFY_BUDGET_MS) {
        coroutineScope {
          selected.map { (sourceIndex, index, item) ->
            async {
              semaphore.withPermit {
                val enriched =
                  try {
                    fetchVideoDetails(
                      item,
                      GENRE_VERIFY_FETCH_TIMEOUT_MS,
                    )
                  } catch (e: CancellationException) {
                    throw e
                  } catch (_: Exception) {
                    null
                  }
                synchronized(resultsLock) {
                  results["$sourceIndex:$index"] = enriched
                }
              }
            }
          }.awaitAll()
        }
        true
      }
    if (finished == null) complete = false
    for ((sourceIndex, index, item) in selected) {
      val id = "$sourceIndex:$index"
      val landed =
        synchronized(resultsLock) {
          if (id in results) true to results[id] else false to null
        }
      val enrichedItem = landed.second
      val definitive =
        landed.first &&
          enrichedItem != null &&
          enrichedItem.tags.isNotEmpty()
      val verdict: SexVideoItem? =
        if (enrichedItem != null &&
          enrichedItem.tags.isNotEmpty() &&
          SexVideoGenres.tagsCarryAllGenres(
            enrichedItem.tags,
            genres,
          )
        ) {
          enrichedItem
        } else {
          null
        }
      if (definitive) {
        kept[sourceIndex][index] = verdict
        if (verdict != null) proven++ else missing++
        val key =
          item.source.name + "|" + item.pageUrl + "|" + genreSetKey
        synchronized(genreVerdictLock) {
          genreVerdictCache[key] = verdict
          while (genreVerdictCache.size >
            SexVideoApiClient.MAX_CACHED_TITLES
          ) {
            genreVerdictCache.remove(genreVerdictCache.keys.first())
          }
        }
      } else {
        unknown++
        complete = false
      }
    }
  }
  DiagLogger.log(
    "SEARCH",
    "genreVerify genres=${genres.size} cheap=$cheapKept " +
      "cacheKeep=$cacheKept cacheDrop=$cacheDropped " +
      "candidates=$totalCandidates fetched=${selected.size} " +
      "proven=$proven missing=$missing unknown=$unknown " +
      "complete=$complete " +
      "ms=${System.currentTimeMillis() - startedAtMs}",
  )
  return kept.map { slots -> slots.filterNotNull() } to complete
}
