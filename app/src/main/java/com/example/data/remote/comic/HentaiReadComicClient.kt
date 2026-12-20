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
 * 1.0.74: hentairead.moe — large doujin/manga archive
 * (Laravel + Tailwind), HTML only, live-verified through the
 * adult proxy in this round's probe.
 *
 * Routes: newest/popular on the language list
 * `/language/english|japanese[/page/N]` (the default catalogue
 * is mostly Japanese, so the English route is the honest
 * default; `?sortby=all_top` is the real popular order and
 * works on language and tag lists — re-verified this round),
 * genre `/tag/<slug>[/page/N]`, text search `/search?q=` with
 * `/search/page/N?q=` paging (no language field exists in the
 * search form, so query+language is not served), details
 * `/hentai/<slug>-<id>` with JSON-LD Book metadata, reader
 * `/hentai/<slug>-<id>/<lang>/p/1` carrying every page image
 * in one HTML (each URL twice — deduplicated, sorted by page
 * number; the extension is read from the page, never guessed,
 * a wrong extension 404s).
 *
 * Honest mapping: doujinshi/manga categories are type MANGA /
 * country JAPAN; the western category holds five items and is
 * not served as a filter. No status/chapters — one gallery,
 * UNKNOWN status, a chosen status filter excludes this source.
 * The tag index is alphabetical (500/page, ~8000 tags), not a
 * popular vocabulary, so genreOptions returns empty and the
 * repository merge slugifies labels into this source's
 * standard tag slugs. Blacklisted tags drop the card / refuse
 * the details (see ComicHtml). One ad card per list page has
 * no item slug and is dropped by the parser.
 */
class HentaiReadComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.HENTAIREAD

  private data class Cached<T>(val value: T, val atMs: Long)

  private data class ParsedDetails(
    val details: ComicDetails,
    val readerUrl: String?,
  )

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()

  override fun supports(filters: ComicFilters): Boolean {
    // 1.0.79: this source serves one genre archive at a time, so
    // a multi-genre (AND) pick is honestly not served here — the
    // sources that can AND genres answer instead.
    if (filters.genres.size > 1) return false
    if (filters.type != null && filters.type != ComicType.MANGA) {
      return false
    }
    if (filters.country != null && filters.country != ComicCountry.JAPAN) {
      return false
    }
    if (filters.status != null) return false
    if (filters.genres.any { it.hentaiReadSlug.isNullOrBlank() }) {
      return false
    }
    if (filters.genres.any { comicTagBlacklisted(it.hentaiReadSlug.orEmpty()) }) {
      return false
    }
    // The search form has no language field and no sort.
    if (filters.query.isNotBlank() && filters.genres.isEmpty() &&
      (filters.language != null || filters.sort == ComicSort.POPULAR)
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
          hasMore = items.isNotEmpty() && hasNextPage(html, page),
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
      // A slugified genre that does not exist here answers 404;
      // that is an empty contribution, not a merged-page error.
      if (filters.genres.isNotEmpty() &&
        comicMapFailure(e) is NetworkFailure.NotFound
      ) {
        NetworkResult.Success(ComicListPage(items = emptyList(), hasMore = false))
      } else {
        NetworkResult.Error(comicMapFailure(e))
      }
    }
  }

  private fun searchUrl(filters: ComicFilters, page: Int): String {
    val genreOption = filters.genres.firstOrNull()
    val genreSlug = genreOption?.hentaiReadSlug?.takeIf { it.isNotBlank() }
    val genreSegment =
      genreOption?.let { ComicVocabulary.namespaceOf(it.group) } ?: "tag"
    val popular =
      if (filters.sort == ComicSort.POPULAR) "?sortby=all_top" else ""
    return when {
      genreSlug != null ->
        "$BASE/$genreSegment/${comicEncode(genreSlug)}" +
          if (page > 1) "/page/$page$popular" else popular
      filters.query.isNotBlank() ->
        if (page > 1) {
          "$BASE/search/page/$page?q=${comicEncode(filters.query.trim())}"
        } else {
          "$BASE/search?q=${comicEncode(filters.query.trim())}"
        }
      else -> {
        val language =
          when (filters.language) {
            ComicLanguage.JAPANESE -> "japanese"
            ComicLanguage.ENGLISH, null -> "english"
          }
        "$BASE/language/$language" +
          if (page > 1) "/page/$page$popular" else popular
      }
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> =
    // Alphabetical tag index only — no popular vocabulary. The
    // repository merge slugifies merged labels into tag slugs.
    NetworkResult.Success(emptyList())

  override suspend fun details(sourceKey: String): NetworkResult<ComicDetails> {
    return try {
      NetworkResult.Success(fetchParsed(sourceKey).details)
    } catch (e: BlacklistedException) {
      NetworkResult.Error(NetworkFailure.NotFound())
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
      val parsed = fetchParsed(sourceKey)
      val readerUrl = parsed.readerUrl
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val html = okHttpClient.fetchComicHtml(readerUrl)
      val pages =
        PAGE_IMG_REGEX.findAll(html)
          .map {
            it.groupValues[2].toIntOrNull() to
              comicDecodeEntities(it.groupValues[1]).trim()
          }
          .filter { (number, url) -> number != null && url.isNotBlank() }
          .distinctBy { it.second }
          .sortedBy { it.first }
          .mapIndexed { index, (_, url) ->
            ComicPageImage(index = index, imageUrl = url, thumbnailUrl = url)
          }
          .toList()
      if (pages.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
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
    } catch (e: BlacklistedException) {
      NetworkResult.Error(NetworkFailure.NotFound())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  /** Blacklisted details answer NotFound, never a payload. */
  private class BlacklistedException : Exception()

  private suspend fun fetchParsed(sourceKey: String): ParsedDetails {
    cached(detailsCache, sourceKey)?.let { return it }
    val html = okHttpClient.fetchComicHtml("$BASE/hentai/$sourceKey")
    val parsed = parseDetails(html, sourceKey)
    // fix266: shell details (no real title/pages) stay
    // uncached so a retry can reach the network.
    if (parsed.details.summary.title.isNotBlank() &&
        ((parsed.details.summary.pageCount ?: 0) > 0 ||
          !parsed.readerUrl.isNullOrBlank())) {
      putCache(detailsCache, sourceKey, parsed)
    }
    return parsed
  }

  private fun parseCards(html: String): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    for (chunk in html.split(CARD_MARKER).drop(1)) {
      val slug = SLUG_REGEX.find(chunk)?.groupValues?.getOrNull(1)
        ?: continue
      if (!seen.add(slug)) continue
      val title = comicFirstGroup(chunk, TITLE_REGEX)
        ?.let { comicStripHtml(it) }
        .orEmpty()
      if (title.isBlank()) continue
      val tagSlugs =
        TAG_LINK_REGEX.findAll(chunk).map { it.groupValues[1] }
          .distinct().toList()
      if (tagSlugs.any { comicTagBlacklisted(it) }) continue
      val category = CATEGORY_REGEX.find(chunk)?.groupValues?.getOrNull(1)
      val western = category.equals("western", ignoreCase = true)
      items.add(
        ComicSummary(
          id = comicIdOf(kind, slug),
          source = kind,
          sourceKey = slug,
          title = title,
          coverUrl = comicFirstGroup(chunk, COVER_REGEX),
          type = if (western) ComicType.COMIC else ComicType.MANGA,
          country =
            if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
          status = ComicStatus.UNKNOWN,
          genres = tagSlugs.map { it.replace('-', ' ') },
          pageCount =
            PAGES_TITLE_REGEX.find(chunk)?.groupValues?.getOrNull(1)
              ?.toIntOrNull(),
          rating =
            RATING_TITLE_REGEX.find(chunk)?.groupValues?.getOrNull(1)
              ?.toDoubleOrNull(),
          views =
            VIEWS_TITLE_REGEX.find(chunk)?.groupValues?.getOrNull(1)
              ?.replace(",", "")?.toLongOrNull(),
        )
      )
    }
    return items
  }

  private fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val tagSegment = segment(html, "Tags:</div>", "Pages:</div>")
    val tagSlugs =
      TAG_LINK_REGEX.findAll(tagSegment).map { it.groupValues[1] }
        .distinct().toList()
    if (tagSlugs.any { comicTagBlacklisted(it) }) {
      throw BlacklistedException()
    }
    val title =
      comicFirstGroup(html, JSON_NAME_REGEX)
        ?: comicFirstGroup(html, OG_TITLE_REGEX)
        ?: ""
    val alternate = comicFirstGroup(html, JSON_ALT_REGEX)
    val cover =
      comicFirstGroup(html, JSON_IMAGE_REGEX)
        ?: comicFirstGroup(html, OG_IMAGE_REGEX)
    val pageCount =
      comicFirstGroup(html, JSON_PAGES_REGEX)?.toIntOrNull()
        ?: comicFirstGroup(html, PAGES_META_REGEX)?.toIntOrNull()
    val genre = comicFirstGroup(html, JSON_GENRE_REGEX)
    val western = genre.equals("western", ignoreCase = true)
    val languageSegment = segment(html, "Language:</div>", "Category:</div>")
    val languages =
      LANGUAGE_LINK_REGEX.findAll(languageSegment)
        .map { it.groupValues[1] }.distinct().toList()
    val artist =
      comicFirstGroup(segment(html, "Artist:</div>", "Parody:</div>"),
        META_LABEL_REGEX)
    val views = comicFirstGroup(html, VIEWS_META_REGEX)
      ?.replace(",", "")?.toLongOrNull()
    val uploaded =
      comicFirstGroup(html, UPLOADED_REGEX)?.let { parseDate(it) }
    val rating =
      comicFirstGroup(html, JSON_RATING_REGEX)?.toDoubleOrNull()
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = cover,
        type = if (western) ComicType.COMIC else ComicType.MANGA,
        country =
          if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
        status = ComicStatus.UNKNOWN,
        genres = tagSlugs.map { it.replace('-', ' ') },
        chapterCount = 1,
        pageCount = pageCount,
        rating = rating,
        views = views,
        updatedAtEpochSec = uploaded,
      )
    val details =
      ComicDetails(
        summary = summary,
        alternateTitle = alternate?.takeIf { it != title },
        artists = listOfNotNull(artist),
        language = languages.firstOrNull { it != "translated" }
          ?: languages.firstOrNull(),
        chapters =
          listOf(
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              publishedAtEpochSec = uploaded,
              pageCount = pageCount,
            )
          ),
      )
    return ParsedDetails(
      details = details,
      readerUrl = comicFirstGroup(html, READER_REGEX),
    )
  }

  /** HTML between two label anchors, or empty when absent. */
  private fun segment(html: String, from: String, to: String): String {
    val start = html.indexOf(from)
    if (start < 0) return ""
    val end = html.indexOf(to, start + from.length)
    return if (end < 0) html.substring(start) else html.substring(start, end)
  }

  /** Pager links name the last page; more exist below it. */
  private fun hasNextPage(html: String, page: Int): Boolean {
    var last = page
    for (match in PAGE_LINK_REGEX.findAll(html)) {
      val number = match.groupValues[1].toIntOrNull() ?: continue
      if (number > last) last = number
    }
    return page < last
  }

  /** "December 6, 2026 4:15 pm" -> epoch seconds. */
  private fun parseDate(value: String): Long? {
    return try {
      val format = SimpleDateFormat("MMMM d, yyyy h:mm a", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(value.trim())?.time?.div(1000L)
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
    private const val BASE = "https://hentairead.moe"
    private const val CARD_MARKER = "<article class=\"manga-item"
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val SLUG_REGEX =
      Regex("href=\"https://hentairead\\.moe/hentai/([a-z0-9-]+-\\d+)\"")
    private val COVER_REGEX =
      Regex(
        "<img src=\"(https://readimg\\.site/galleries/\\d+/cover\\." +
          "(?:webp|jpg|png))\""
      )
    private val CATEGORY_REGEX =
      Regex("href=\"https://hentairead\\.moe/genre/([a-z-]+)\"")
    private val TITLE_REGEX =
      Regex("<h3[^>]*>([\\s\\S]{0,400}?)</h3>")
    private val TAG_LINK_REGEX =
      Regex("href=\"https://hentairead\\.moe/tag/([a-z0-9-]+)\"")
    private val LANGUAGE_LINK_REGEX =
      Regex("href=\"https://hentairead\\.moe/language/([a-z-]+)\"")
    private val META_LABEL_REGEX =
      Regex("pl-2 pr-3 text-ink border-r[^\"]*\">([^<]+)</span>")
    private val PAGES_TITLE_REGEX = Regex("title=\"(\\d+) pages\"")
    private val RATING_TITLE_REGEX = Regex("title=\"Rated ([\\d.]+) / 5\"")
    private val VIEWS_TITLE_REGEX = Regex("title=\"([\\d,]+) views\"")
    private val JSON_NAME_REGEX = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
    private val JSON_ALT_REGEX =
      Regex("\"alternateName\"\\s*:\\s*\"([^\"]+)\"")
    private val JSON_IMAGE_REGEX = Regex("\"image\"\\s*:\\s*\"([^\"]+)\"")
    private val JSON_PAGES_REGEX =
      Regex("\"numberOfPages\"\\s*:\\s*(\\d+)")
    private val JSON_GENRE_REGEX = Regex("\"genre\"\\s*:\\s*\"([^\"]+)\"")
    private val JSON_RATING_REGEX =
      Regex("\"ratingValue\"\\s*:\\s*\"?([\\d.]+)")
    private val OG_TITLE_REGEX =
      Regex("property=\"og:title\" content=\"([^\"]+)\"")
    private val OG_IMAGE_REGEX =
      Regex("property=\"og:image\" content=\"([^\"]+)\"")
    private val PAGES_META_REGEX =
      Regex("Pages:</div>[\\s\\S]{0,300}?pl-2 pr-3 text-ink\">(\\d+)</span>")
    private val VIEWS_META_REGEX =
      Regex("Views:</div>[\\s\\S]{0,300}?pl-2 pr-3 text-ink\">([\\d,]+)</span>")
    private val UPLOADED_REGEX =
      Regex(
        "Uploaded:</div>[\\s\\S]{0,200}?text-ink-muted\">" +
          "([A-Za-z]+ \\d+, \\d{4} [^<]+)</div>"
      )
    private val READER_REGEX =
      Regex(
        "href=\"(https://hentairead\\.moe/hentai/[a-z0-9-]+/" +
          "[a-z-]+/p/1)\""
      )
    private val PAGE_IMG_REGEX =
      Regex(
        "(https://readimg\\.site/galleries/\\d+/(\\d+)\\." +
          "(?:webp|jpg|png))"
      )
    private val PAGE_LINK_REGEX = Regex("/page/(\\d+)")
  }
}
