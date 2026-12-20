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
import com.example.domain.model.ComicType
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

/**
 * 1.0.73: doujins.com — English-translated doujin archive,
 * HTML only, live-verified through the adult proxy in this
 * round's probe.
 *
 * Routes: newest `/searches?words=&page=<N>` (the home page
 * renders most of its feed client-side; the static HTML carries
 * the newest cards, four to a page — probed), text search
 * `/searches?words=<text>` (single page of results — page 2
 * answers empty, probed), genre `/searches?tag_id=<id>&page=<N>`,
 * popular `/top` (one long page, no pagination, cannot combine
 * with query/genre), details `/<series>/<slug>-<id>` — the
 * whole path is the source key.
 *
 * Page images are signed URLs with an expiry (`st=`/`e=`
 * parameters, hours ahead when probed), so they are always read
 * fresh from the details page and the details cache is short.
 * Card covers use the unsigned `f-` variant where offered.
 * The catalogue is translated doujinshi/manga only: type
 * MANGA, country JAPAN, language ENGLISH — anything else is
 * honestly not served. Genre vocabulary is the site's own
 * top-tags page (36 tags).
 */
class DoujinsComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.DOUJINS

  private data class Cached<T>(val value: T, val atMs: Long)

  private data class ParsedDetails(
    val details: ComicDetails,
    val pageUrls: List<String>,
  )

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()
  private var genreCache: Cached<List<ComicGenreOption>>? = null

  override fun supports(filters: ComicFilters): Boolean {
    // 1.0.79: this source serves one genre archive at a time, so
    // a multi-genre (AND) pick is honestly not served here — the
    // sources that can AND genres answer instead.
    if (filters.genres.size > 1) return false
    if (filters.type != null && filters.type != ComicType.MANGA) return false
    if (filters.country != null && filters.country != ComicCountry.JAPAN) {
      return false
    }
    if (filters.status != null && filters.status != ComicStatus.COMPLETED) {
      return false
    }
    if (filters.language == ComicLanguage.JAPANESE) return false
    if (filters.genres.any { it.doujinsTagId == null }) {
      return false
    }
    if (filters.sort == ComicSort.POPULAR &&
      (filters.genres.isNotEmpty() || filters.query.isNotBlank())
    ) {
      return false
    }
    return true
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
      var items = parseCards(html)
      if (filters.genres.isNotEmpty() && filters.query.isNotBlank()) {
        val query = filters.query.trim()
        items = items.filter { it.title.contains(query, ignoreCase = true) }
      }
      val listPage =
        ComicListPage(
          items = items,
          hasMore = items.isNotEmpty() && hasNextPage(html, page, filters),
        )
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

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      val html = okHttpClient.fetchComicHtml("$BASE/tags")
      val options = ArrayList<ComicGenreOption>()
      val seen = HashSet<Int>()
      for (match in TAG_OPTION_REGEX.findAll(html)) {
        val tagId = match.groupValues[2].toIntOrNull() ?: continue
        if (!seen.add(tagId)) continue
        val label = match.groupValues[1].replace('-', ' ').trim()
        if (label.isBlank()) continue
        options.add(
          ComicGenreOption(
            key = "doujins:$tagId",
            label = label,
            doujinsTagId = tagId,
          )
        )
      }
      if (options.isNotEmpty()) {
        genreCache = Cached(options, System.currentTimeMillis())
      }
      NetworkResult.Success(options)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  override suspend fun details(sourceKey: String): NetworkResult<ComicDetails> {
    return try {
      NetworkResult.Success(fetchParsed(sourceKey).details)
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
      // Signed page URLs expire: never serve a chapter from a
      // stale details parse. The short details cache bounds the
      // age, and a cache miss re-reads fresh URLs.
      val parsed = fetchParsed(sourceKey)
      if (parsed.pageUrls.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val pages =
        parsed.pageUrls.mapIndexed { index, url ->
          ComicPageImage(index = index, imageUrl = url)
        }
      NetworkResult.Success(
        ComicChapterContent(
          comicId = comicIdOf(kind, sourceKey),
          chapter =
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              pageCount = pages.size,
            ),
          pages = pages,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  private suspend fun fetchParsed(sourceKey: String): ParsedDetails {
    cached(detailsCache, sourceKey)?.let { return it }
    val html = okHttpClient.fetchComicHtml("$BASE/$sourceKey")
    val parsed = parseDetails(html, sourceKey)
    // fix266: shell details (no real title/pages) stay
    // uncached so a retry can reach the network.
    if (parsed.details.summary.title.isNotBlank() && parsed.pageUrls.isNotEmpty()) {
      putCache(detailsCache, sourceKey, parsed)
    }
    return parsed
  }

  private fun searchUrl(filters: ComicFilters, page: Int): String {
    val tagId = filters.genres.firstOrNull()?.doujinsTagId
    return when {
      filters.sort == ComicSort.POPULAR -> "$BASE/top"
      tagId != null ->
        "$BASE/searches?tag_id=$tagId" + if (page > 1) "&page=$page" else ""
      else ->
        "$BASE/searches?words=${comicEncode(filters.query.trim())}" +
          if (page > 1) "&page=$page" else ""
    }
  }

  private fun hasNextPage(html: String, page: Int, filters: ComicFilters): Boolean {
    if (filters.sort == ComicSort.POPULAR) return false
    var last = page
    for (match in PAGE_LINK_REGEX.findAll(html)) {
      val number = match.groupValues[1].toIntOrNull() ?: continue
      if (number > last) last = number
    }
    if (last > page) return true
    // Newest browse has no pagination block but pages by
    // parameter (probed); text search answers empty past its
    // single page, which ends the scroll via items.isEmpty().
    return filters.query.isBlank()
  }

  private fun parseCards(html: String): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    for (match in CARD_REGEX.findAll(html)) {
      val path = match.groupValues[1].removePrefix("/")
      if (!seen.add(path)) continue
      val title = comicDecodeEntities(match.groupValues[3]).trim()
      if (title.isBlank()) continue
      items.add(
        ComicSummary(
          id = comicIdOf(kind, path),
          source = kind,
          sourceKey = path,
          title = title,
          coverUrl =
            comicDecodeEntities(match.groupValues[2]).trim()
              .takeIf { it.isNotBlank() },
          type = ComicType.MANGA,
          country = ComicCountry.JAPAN,
          status = ComicStatus.COMPLETED,
        )
      )
    }
    return items
  }

  private fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val title =
      comicFirstGroup(html, TITLE_REGEX)
        ?: comicFirstGroup(html, TITLE_TAG_REGEX)
          ?.substringAfter(" - ")?.substringBeforeLast(" by ")?.trim()
        ?: ""
    val artist = comicFirstGroup(html, ARTIST_REGEX)
    val meta = comicFirstGroup(html, META_REGEX)
    val pageCount = meta?.let {
      IMAGE_COUNT_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
    val published = meta?.let { parseDate(it.substringBefore("•").trim()) }
    val genres =
      TAG_LINK_REGEX.findAll(html)
        .map { comicDecodeEntities(it.groupValues[2]).trim() }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()
    val pageUrls =
      PAGE_REGEX.findAll(html)
        .map { comicDecodeEntities(it.groupValues[1]).trim() }
        .filter { it.isNotBlank() }
        .toList()
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        // First signed page doubles as the cover; it is read
        // fresh with the details, like every page URL here.
        coverUrl = pageUrls.firstOrNull(),
        type = ComicType.MANGA,
        country = ComicCountry.JAPAN,
        status = ComicStatus.COMPLETED,
        genres = genres,
        chapterCount = 1,
        pageCount = pageCount ?: pageUrls.size.takeIf { it > 0 },
        updatedAtEpochSec = published,
      )
    val details =
      ComicDetails(
        summary = summary,
        artists = listOfNotNull(artist),
        language = "english",
        chapters =
          listOf(
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              publishedAtEpochSec = published,
              pageCount = summary.pageCount,
            )
          ),
      )
    return ParsedDetails(details = details, pageUrls = pageUrls)
  }

  /** "June 26th, 2024" -> epoch seconds. */
  private fun parseDate(value: String): Long? {
    val clean = value.replace(Regex("(\\d+)(st|nd|rd|th)"), "$1").trim()
    if (clean.isBlank()) return null
    return try {
      val format = SimpleDateFormat("MMMM d, yyyy", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(clean)?.time?.div(1000L)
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
    const val GALLERY_CHAPTER_ID = "gallery"
    private const val BASE = "https://doujins.com"
    // Short: signed page/cover URLs expire.
    private const val CACHE_TTL_MS = 2L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val CARD_REGEX =
      Regex(
        "<div class=\"thumbnail-doujin\">.{0,300}?" +
          "<a href=\"(/[^\"#]+-\\d+)\"[^>]*>\\s*" +
          "<img src=\"(https://static\\.doujins\\.com/[^\"]+)\"[^>]*/>\\s*" +
          "<div class=\"title\"[^>]*>\\s*<div class=\"text\">([^<]+)</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val PAGE_LINK_REGEX = Regex("[?&]page=(\\d+)")
    private val TAG_OPTION_REGEX =
      Regex("href=\"/tags/([^\"]+)-(\\d+)\\?x=18\"")
    private val TITLE_REGEX =
      Regex("folder-title\"[^>]*>.{0,300}?&raquo;\\s*<a[^>]*>([^<]+)</a>",
        RegexOption.DOT_MATCHES_ALL)
    private val TITLE_TAG_REGEX = Regex("<title>([^<]+)</title>")
    private val ARTIST_REGEX =
      Regex("gallery-artist\"[^>]*>\\s*Artist:\\s*<a[^>]*>([^<]+)</a>")
    private val META_REGEX =
      Regex("folder-message\"[^>]*>([^<]*images)</div>")
    private val IMAGE_COUNT_REGEX = Regex("(\\d+)\\s*images")
    private val TAG_LINK_REGEX =
      Regex("href=\"/searches\\?tag_id=(\\d+)\"[^>]*>([^<]+)</a>")
    private val PAGE_REGEX =
      Regex("id=\"swiper-\\d+\" data-src=\"([^\"]+)\"")
  }
}
