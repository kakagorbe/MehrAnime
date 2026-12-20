package com.example.data.remote.comic

import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.domain.model.ComicChapter
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicCountry
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicLanguage
import com.example.domain.model.ComicListPage
import com.example.domain.model.ComicPageImage
import com.example.domain.model.ComicSort
import com.example.domain.model.ComicSourceKind
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicTagRef
import com.example.domain.model.ComicType
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import okhttp3.OkHttpClient

/**
 * 1.0.72: mangadistrict.com — WordPress/Madara manhwa archive,
 * HTML only, live-verified through the adult proxy in this
 * round's probe. Pages are heavy (inline CSS), so parsing anchors
 * on the theme's stable classes and nothing else.
 *
 * Routes used:
 * - browse + filtered: the advanced search
 *   `/?s=<text>&post_type=wp-manga&genre[]=<slug>&op=1
 *    &status[]=<on-going|end|on-hold>&m_orderby=<latest|views>
 *    &adult=1`
 *   combines text, genre, status and sort server-side;
 *   paginated `/page/<N>/?s=…`. The `adult=1` parameter is the
 *   site's own "Only adult content" filter (1.0.77): the
 *   catalogue is mixed and the old `/series/` browse ignored
 *   it, leaking ordinary manhwa into the adults row.
 * - details: `/series/<slug>/` — every chapter is in the HTML
 *   (the Madara ajax action is disabled on this site and is not
 *   needed), newest first; details re-sort oldest first.
 * - chapter: `/series/<slug>/<chapter>/` — page images in the
 *   HTML on cdn.mangadistrict.com; the site banner image and the
 *   lazy/noscript duplicates are filtered out.
 * - genre vocabulary: the site's 104 publication genres (no
 *   index page exists, so the live-probed list is baked in, the
 *   static-vocabulary pattern).
 *
 * Covers: list covers prefer `data-default-src` (adult items
 * hide behind a placeholder `src`); details covers sit on the
 * main host. Both hosts registered in AdultProxyHosts (the CDN
 * is a subdomain of the site suffix). Coil private cache only.
 *
 * 1.0.77: the catalogue is mixed — ordinary manhwa sits beside
 * adult titles in browse, search and genre feeds (a normal
 * action manhwa reached the adults home row). Adult cards carry
 * the site's own `manga-title-badges custom adult` 18+ badge and
 * ordinary cards do not (live-verified), so list parsing keeps
 * only badged cards; this source never serves non-adult items
 * into the adults section.
 */
class MangaDistrictComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.MANGADISTRICT

  private data class Cached<T>(val value: T, val atMs: Long)

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ComicDetails>>()

  override fun supports(filters: ComicFilters): Boolean {
    if (filters.type != null && filters.type != ComicType.MANHWA) return false
    if (filters.country != null && filters.country != ComicCountry.KOREA) {
      return false
    }
    if (filters.language != null && filters.language != ComicLanguage.ENGLISH) {
      return false
    }
    // 1.0.79: multi-genre AND — every picked genre must carry
    // a slug here; the advanced search ANDs genre[] params
    // (live-verified: aliens+demons returns the intersection).
    if (filters.genres.any { it.mangaDistrictSlug.isNullOrBlank() }) {
      return false
    }
    return true
  }

  // fix215: this source has one genre dimension only, so the
  // expectation is that dimension + the raw slug the advanced
  // search itself sends; details chips carry the same slug.
  override fun expectedTagRefs(
    genres: Collection<ComicGenreOption>,
  ): List<ComicTagRef>? {
    val refs = ArrayList<ComicTagRef>(genres.size)
    for (genre in genres) {
      val slug =
        genre.mangaDistrictSlug?.takeIf { it.isNotBlank() } ?: return null
      refs.add(ComicTagRef("tag", slug.trim().lowercase()))
    }
    return refs
  }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    return try {
      val url = searchUrl(filters, page)
      cached(searchCache, url)?.let {
        return NetworkResult.Success(it, fromCache = true)
      }
      val html = okHttpClient.fetchComicHtml(url)
      val items = parseList(html, filters.status)
      val listPage =
        ComicListPage(items = items, hasMore = hasNextPage(html, page))
      // fix266: an empty page (blocked shell) is never
      // cached, so the next attempt reaches the network.
      if (listPage.items.isNotEmpty()) {
        putCache(searchCache, url, listPage)
      }
      NetworkResult.Success(listPage)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  private fun searchUrl(filters: ComicFilters, page: Int): String {
    val genreSlugs =
      filters.genres.mapNotNull { it.mangaDistrictSlug?.takeIf { s -> s.isNotBlank() } }
    val params = ArrayList<String>()
    params.add("s=" + comicEncode(filters.query.trim()))
    params.add("post_type=wp-manga")
    for (genreSlug in genreSlugs) {
      params.add("genre%5B%5D=" + comicEncode(genreSlug))
    }
    if (genreSlugs.isNotEmpty()) {
      params.add("op=1")
    }
    statusParam(filters.status)?.let { params.add("status%5B%5D=$it") }
    params.add(
      "m_orderby=" + if (filters.sort == ComicSort.POPULAR) "views" else "latest"
    )
    // Adults section only: the site's own adult filter, always.
    params.add("adult=1")
    val query = params.joinToString("&")
    return if (page <= 1) "$BASE/?$query" else "$BASE/page/$page/?$query"
  }

  private fun statusParam(status: ComicStatus?): String? =
    when (status) {
      ComicStatus.ONGOING -> "on-going"
      ComicStatus.COMPLETED -> "end"
      ComicStatus.HIATUS -> "on-hold"
      ComicStatus.UNKNOWN, null -> null
    }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> =
    NetworkResult.Success(GENRE_VOCABULARY)

  override suspend fun details(sourceKey: String): NetworkResult<ComicDetails> {
    cached(detailsCache, sourceKey)?.let {
      return NetworkResult.Success(it, fromCache = true)
    }
    return try {
      val html =
        okHttpClient.fetchComicHtml("$BASE/series/${comicEncode(sourceKey)}/")
      val details = parseDetails(html, sourceKey)
      // fix266: shell details (no real title/pages) stay
      // uncached so a retry can reach the network.
      if (details.summary.title.isNotBlank() && details.chapters.isNotEmpty()) {
        putCache(detailsCache, sourceKey, details)
      }
      NetworkResult.Success(details)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  override suspend fun chapter(
    sourceKey: String,
    chapterId: String,
  ): NetworkResult<ComicChapterContent> {
    return try {
      val html =
        okHttpClient.fetchComicHtml(
          "$BASE/series/${comicEncode(sourceKey)}/${comicEncode(chapterId)}/"
        )
      val urls = ArrayList<String>()
      for (tag in CHAPTER_IMG_REGEX.findAll(html)) {
        val url =
          DATA_SRC_REGEX.find(tag.value)?.groupValues?.getOrNull(1)
            ?: SRC_REGEX.find(tag.value)?.groupValues?.getOrNull(1)
            ?: continue
        val clean = comicDecodeEntities(url).trim()
        if (clean.isBlank() || clean.startsWith("data:")) continue
        if ("/assets/" in clean) continue // site banner, not a page
        if (clean !in urls) urls.add(clean)
      }
      if (urls.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      // Neighbours from the cached details chapter list when the
      // reader came through details (the normal path).
      val chapters = cached(detailsCache, sourceKey)?.chapters.orEmpty()
      val index = chapters.indexOfFirst { it.id == chapterId }
      val chapterMeta = chapters.getOrNull(index)
      NetworkResult.Success(
        ComicChapterContent(
          comicId = comicIdOf(kind, sourceKey),
          chapter =
            ComicChapter(
              id = chapterId,
              number = chapterMeta?.number ?: chapterNumberOf(chapterId),
              title = chapterMeta?.title ?: chapterTitleOf(chapterId),
              pageCount = urls.size,
            ),
          pages =
            urls.mapIndexed { pageIndex, url ->
              ComicPageImage(index = pageIndex, imageUrl = url)
            },
          previousChapterId = chapters.getOrNull(index - 1)?.id,
          nextChapterId = chapters.getOrNull(index + 1)?.id,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  private fun parseList(
    html: String,
    statusFilter: ComicStatus?,
  ): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    for (block in html.split("page-item-detail manga").drop(1)) {
      // Adults section only: keep cards with the site's own 18+
      // adult badge; ordinary catalogue items have no badge. The
      // badge sits on the cover, before the title — requiring it
      // there keeps page furniture after the last card from
      // marking a non-adult card as adult.
      val badgeAt = block.indexOf(ADULT_BADGE)
      val titleAt = block.indexOf("class=\"post-title")
      if (badgeAt < 0 || (titleAt >= 0 && badgeAt > titleAt)) continue
      val slug =
        SLUG_REGEX.find(block)?.groupValues?.getOrNull(1) ?: continue
      if (!seen.add(slug)) continue
      val title = comicFirstGroup(block, TITLE_REGEX).orEmpty()
      if (title.isBlank()) continue
      val cover =
        (comicFirstGroup(block, COVER_DEFAULT_REGEX)
          ?: comicFirstGroup(block, COVER_SRC_REGEX))
          ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
      val latestChapter =
        CHAPTER_LINK_REGEX.find(block)?.groupValues?.getOrNull(1)
      items.add(
        ComicSummary(
          id = comicIdOf(kind, slug),
          source = kind,
          sourceKey = slug,
          title = title,
          coverUrl = cover,
          type = ComicType.MANHWA,
          country = ComicCountry.KOREA,
          // The list does not name a status; when the user
          // filtered by one, the server already applied it.
          status = statusFilter ?: ComicStatus.UNKNOWN,
          chapterCount =
            latestChapter?.let { chapterNumberOf("chapter-$it").toInt() }
              ?.takeIf { it > 0 },
          rating =
            SCORE_REGEX.find(block)?.groupValues?.getOrNull(1)?.toDoubleOrNull(),
          // fix234: the latest chapter's stated age on the
          // card itself ("3 hours ago" in the timediff of the
          // first chapter row); no stated age, no date.
          updatedAtEpochSec = parseCardAge(block),
        )
      )
    }
    return items
  }

  /** Pagination links name the last page; more exist below it. */
  private fun hasNextPage(html: String, page: Int): Boolean {
    var last = page
    for (match in PAGE_LINK_REGEX.findAll(html)) {
      val number = match.groupValues[1].toIntOrNull() ?: continue
      if (number > last) last = number
    }
    return page < last
  }

  private fun parseDetails(html: String, sourceKey: String): ComicDetails {
    val title = comicFirstGroup(html, DETAILS_TITLE_REGEX).orEmpty()
    val cover =
      comicFirstGroup(html, DETAILS_COVER_REGEX)?.takeIf { it.isNotBlank() }
    val status =
      when (comicFirstGroup(html, STATUS_REGEX)) {
        "on-going" -> ComicStatus.ONGOING
        "end" -> ComicStatus.COMPLETED
        "on-hold" -> ComicStatus.HIATUS
        else -> ComicStatus.UNKNOWN
      }
    // fix215: keep each chip's slug as evidence (it used to be
    // thrown away, leaving only the shown label).
    val genreChips =
      GENRE_CHIP_REGEX.findAll(html)
        .map {
          it.groupValues[1].trim().lowercase() to
            comicDecodeEntities(it.groupValues[2]).trim()
        }
        .toList()
    val genres =
      genreChips
        .map { it.second }
        .filter { it.isNotBlank() }
        .distinct()
    val tagRefs =
      genreChips
        .map { it.first }
        .filter { it.isNotBlank() }
        .distinct()
        .map { ComicTagRef("tag", it) }
    val authors = creditNames(html, "Authors")
    val artists = creditNames(html, "Artist")
    val alternateTitle =
      comicFirstGroup(html, ALT_REGEX)
        ?.let { comicStripHtml(it) }
        ?.takeIf { it.isNotBlank() }
    val synopsis = synopsisOf(html)
    val rating =
      RATING_REGEX.find(html)?.groupValues?.getOrNull(1)?.toDoubleOrNull()

    val chapters = ArrayList<ComicChapter>()
    for (match in CHAPTER_ROW_REGEX.findAll(html)) {
      val chapterId = match.groupValues[1]
      val name = comicDecodeEntities(match.groupValues[2]).trim()
      chapters.add(
        ComicChapter(
          id = chapterId,
          number = chapterNumberOf(chapterId),
          title = name.ifBlank { chapterTitleOf(chapterId) },
          publishedAtEpochSec =
            match.groupValues.getOrNull(3)?.let { parseDate(it) },
        )
      )
    }
    // Server sends newest first; details are oldest first, always.
    chapters.sortBy { it.number }

    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = cover,
        type = ComicType.MANHWA,
        country = ComicCountry.KOREA,
        status = status,
        genres = genres,
        tagRefs = tagRefs,
        tagRefsComplete = true,
        chapterCount = chapters.size.takeIf { it > 0 },
        rating = rating,
        updatedAtEpochSec = chapters.lastOrNull()?.publishedAtEpochSec,
      )
    return ComicDetails(
      summary = summary,
      alternateTitle = alternateTitle,
      synopsis = synopsis,
      authors = authors,
      artists = artists,
      language = "english",
      chapters = chapters,
    )
  }

  private fun creditNames(html: String, label: String): List<String> {
    val block =
      Regex(
        "<dt>(?:<i[^>]*></i>)?" + label + "</dt><dd>(.*?)</dd>",
        RegexOption.DOT_MATCHES_ALL,
      ).find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
    return CREDIT_LINK_REGEX.findAll(block)
      .map { comicDecodeEntities(it.groupValues[1]).trim() }
      .filter { it.isNotBlank() }
      .distinct()
      .toList()
  }

  /**
   * The synopsis is one of the clamp bodies; the alternate-names
   * clamp (inside mtp-alt) and the hashtag clamp are not it.
   * Longest remaining plain text wins.
   */
  private fun synopsisOf(html: String): String? {
    val altBlock =
      ALT_BLOCK_REGEX.find(html)?.value.orEmpty()
    var best: String? = null
    for (match in CLAMP_REGEX.findAll(html)) {
      if (altBlock.isNotEmpty() && match.value in altBlock) continue
      val text = comicStripHtml(match.groupValues[1])
      if (text.isBlank() || text.startsWith("#")) continue
      if (best == null || text.length > best.length) best = text
    }
    return best
  }

  /** "chapter-46-5" -> 46.5, "chapter-8" -> 8.0, "chapter-0" -> 0.0. */
  private fun chapterNumberOf(chapterId: String): Double {
    val raw = chapterId.removePrefix("chapter-")
    val parts = raw.split('-')
    val whole = parts.getOrNull(0)?.toDoubleOrNull() ?: return 0.0
    val fraction = parts.getOrNull(1)?.toIntOrNull() ?: return whole
    return whole + fraction / 10.0
  }

  private fun chapterTitleOf(chapterId: String): String {
    val number = chapterNumberOf(chapterId)
    val label =
      if (number % 1.0 == 0.0) number.toInt().toString() else number.toString()
    return "Chapter $label"
  }

  /**
   * fix234: latest-chapter age stated on a list card, as epoch
   * seconds. Anchored inside the card's own chapter list so a
   * neighbouring card's or a widget's age can never be read
   * as this card's. Relative ages are coarse by nature (the
   * site states whole hours/days), which is still a real
   * freshness signal for the merged newest order.
   */
  private fun parseCardAge(block: String): Long? {
    val match = CARD_AGE_REGEX.find(block) ?: return null
    val amount = match.groupValues[1].toLongOrNull() ?: return null
    if (amount < 0L) return null
    val unitSec =
      when (match.groupValues[2].lowercase()) {
        "second", "seconds", "sec", "secs" -> 1L
        "minute", "minutes", "min", "mins" -> 60L
        "hour", "hours", "hr", "hrs" -> 3_600L
        "day", "days" -> 86_400L
        "week", "weeks" -> 604_800L
        "month", "months" -> 2_592_000L
        "year", "years" -> 31_536_000L
        else -> return null
      }
    val nowSec = System.currentTimeMillis() / 1000L
    return (nowSec - amount * unitSec).takeIf { it > 0L }
  }

  /** "2026-12-07" -> epoch seconds (UTC). */
  private fun parseDate(value: String): Long? {
    val clean = value.trim()
    if (clean.length < 10) return null
    return try {
      val format =
        SimpleDateFormat("yyyy-MM-dd", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(clean.substring(0, 10))?.time?.div(1000L)
    } catch (_: Exception) {
      null
    }
  }

  private fun <T> cached(cache: LinkedHashMap<String, Cached<T>>, key: String): T? {
    val hit = cache[key] ?: return null
    if (System.currentTimeMillis() - hit.atMs >= CACHE_TTL_MS) {
      cache.remove(key)
      return null
    }
    return hit.value
  }

  private fun <T> putCache(cache: LinkedHashMap<String, Cached<T>>, key: String, value: T) {
    cache[key] = Cached(value, System.currentTimeMillis())
    while (cache.size > CACHE_MAX_ENTRIES) {
      cache.remove(cache.keys.first())
    }
  }

  companion object {
    private const val BASE = "https://mangadistrict.com"
    private const val ADULT_BADGE = "manga-title-badges custom adult"
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val SLUG_REGEX =
      Regex("href=\"https://mangadistrict\\.com/series/([^/\"]+)/\"")
    private val TITLE_REGEX =
      Regex(
        "class=\"post-title[^\"]*\">\\s*<h3[^>]*>\\s*<a[^>]*>([^<]+)</a>"
      )
    private val COVER_DEFAULT_REGEX =
      Regex("data-default-src=\"([^\"]+)\"")
    private val COVER_SRC_REGEX =
      Regex("<img[^>]*src=\"(https://[^\"]+)\"")
    private val SCORE_REGEX =
      Regex("class=\"score[^\"]*\">([0-9.]+)<")
    private val CHAPTER_LINK_REGEX =
      Regex("/chapter-(\\d+(?:-\\d+)?)/\"")
    // fix234: first chapter row's stated age, anchored
    // inside this card's chapter list.
    private val CARD_AGE_REGEX =
      Regex(
        "list-chapter.{0,600}?class=\"timediff\"><a[^>]*title=\"(\\d+)\\s+" +
          "(seconds?|secs?|minutes?|mins?|hours?|hrs?|" +
          "days?|weeks?|months?|years?)\\s+ago\"",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val PAGE_LINK_REGEX =
      Regex("/page/(\\d+)/")
    private val DETAILS_TITLE_REGEX =
      Regex("class=\"mtp-title\">([^<]+)<")
    private val DETAILS_COVER_REGEX =
      Regex("class=\"mtp-cover\">\\s*<img[^>]*src=\"([^\"]+)\"")
    private val STATUS_REGEX =
      Regex("mtp-status st-([a-z-]+)\"")
    private val GENRE_CHIP_REGEX =
      Regex(
        "class=\"mtp-chip\" href=\"[^\"]*/publication-genre/([^/\"]+)/\"[^>]*>([^<]+)<"
      )
    private val ALT_REGEX =
      Regex(
        "mtp-alt[^>]*>\\s*<p class=\"mtp-clamp-body\">(.*?)</p>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val ALT_BLOCK_REGEX =
      Regex(
        "<div class=\"mtp-alt[^>]*>.*?</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val CLAMP_REGEX =
      Regex(
        "<p class=\"mtp-clamp-body\">(.*?)</p>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val RATING_REGEX =
      Regex("property=\"ratingValue\">([0-9.]+)<")
    private val CHAPTER_ROW_REGEX =
      Regex(
        "class=\"mtp-ch-a\" href=\"[^\"]*/series/[^/\"]+/([^/\"]+)/\">" +
          ".*?<span class=\"mtp-ch-nm\">([^<]+)</span>" +
          "(?:.*?<time datetime=\"([^\"]+)\")?",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val CREDIT_LINK_REGEX =
      Regex("<a href=\"[^\"]+\"[^>]*>([^<]+)</a>")
    private val CHAPTER_IMG_REGEX =
      Regex("<img[^>]*class=\"[^\"]*wp-manga-chapter-img\"[^>]*>")
    private val DATA_SRC_REGEX = Regex("data-src=\"([^\"]+)\"")
    private val SRC_REGEX = Regex("src=\"([^\"]+)\"")

    /** The site's 104 publication genres, live-probed 1.0.72. */
    private val GENRE_VOCABULARY: List<ComicGenreOption> =
      listOf(
        "3d",
        "3d-anime",
        "action",
        "adapted-to-anime",
        "adventure",
        "ai-art",
        "aliens",
        "animal-characteristics",
        "animation",
        "based-on-another-work",
        "bl",
        "bl-uncensored",
        "borderline-h",
        "cohabitation",
        "collection-of-stories",
        "comedy",
        "comics",
        "cooking",
        "coworkers",
        "crime",
        "crossdressing",
        "delinquents",
        "demons",
        "detectives",
        "doujinshi",
        "drama",
        "ecchi",
        "explicit-sex",
        "fantasy",
        "fetish",
        "full-color",
        "gender-bender",
        "ghosts",
        "gl",
        "gyaru",
        "harem",
        "hentai-anime",
        "historical",
        "horror",
        "incest",
        "isekai",
        "japanese-webtoons",
        "josei",
        "light-novels",
        "mafia",
        "magic",
        "magical-girl",
        "manhua",
        "manhwa",
        "martial-arts",
        "mature-romance",
        "mecha",
        "medical",
        "military",
        "monster-girls",
        "monsters",
        "motion",
        "music",
        "mystery",
        "ninja",
        "nudity",
        "oel",
        "one-shot",
        "parody-anime",
        "person-in-a-strange-world",
        "police",
        "psychological",
        "reincarnation",
        "reverse-harem",
        "romance",
        "salaryman",
        "samurai",
        "school-life",
        "sci-fi",
        "seinen",
        "sexual-abuse",
        "sexual-content",
        "shoujo",
        "shoujo-ai",
        "shounen",
        "shounen-ai",
        "siblings",
        "slice-of-life",
        "smut",
        "sports",
        "summoned-into-another-world",
        "superheroes",
        "supernatural",
        "survival",
        "thriller",
        "time-travel",
        "transfer-students",
        "uncensored",
        "uncensored-anime",
        "vampires",
        "violence",
        "virtual-reality",
        "web-novels",
        "webtoons",
        "western",
        "work-life",
        "yaoi",
        "yuri",
        "zombies"
      ).map { slug ->
        ComicGenreOption(
          key = "mangadistrict:$slug",
          label = slug.replace('-', ' '),
          mangaDistrictSlug = slug,
        )
      }
  }
}
