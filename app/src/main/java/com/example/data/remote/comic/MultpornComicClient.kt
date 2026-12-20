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
 * 1.0.74: multporn.net — Drupal western-comic + hentai-manga
 * archive, HTML only, live-verified through the adult proxy in
 * this round's probe.
 *
 * Routes: newest `/new?type=1|3&language=1&page=<0-based>`
 * (type 1 = Comics, type 3 = Hentai manga, language 1 =
 * English; 15 cards/page), popular `/best?type=1|3&
 * sort_by=totalcount_1&sort_order=DESC` (real view order, no
 * language filter exists there), genre taxonomy
 * `/category/<slug>` (comics) and `/category_hentai/<slug>`
 * (hentai) with `?page=0%2C<0-based>` paging (10/page), text
 * search `/search?search_api_views_fulltext=` (mixed node types
 * — only /comics/ and /hentai_manga/ cards are readable, the
 * rest are authors/franchises/characters and are dropped),
 * details `/comics/<slug>` or `/hentai_manga/<slug>` carrying
 * every page image in the same HTML (juicebox_medium style;
 * the multi-MB original is not used for reading).
 *
 * Honest mapping: there is no western category (404) and no
 * country — type COMIC / country WESTERN is the type=1 side,
 * type MANGA / country JAPAN the type=3 side. Language exists
 * only as the /new list filter, so genre/search/popular with a
 * chosen language is not served rather than faked; Japanese is
 * not offered at all. Status is an occasional "Ongoing"
 * section label; completed does not exist here, so summaries
 * stay UNKNOWN unless ongoing is labelled. User uploads
 * (/mp<digits>) never enter the list. Blacklisted tags drop
 * the card / refuse the details (see ComicHtml).
 */
class MultpornComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.MULTPORN

  private data class Cached<T>(val value: T, val atMs: Long)

  private data class ParsedDetails(
    val details: ComicDetails,
    val pageUrls: List<String>,
  )

  /** Blacklisted details answer NotFound, never a payload. */
  private class BlacklistedException : Exception()

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()
  private var genreCache: Cached<List<ComicGenreOption>>? = null

  override fun supports(filters: ComicFilters): Boolean {
    // 1.0.79: this source serves one genre archive at a time, so
    // a multi-genre (AND) pick is honestly not served here — the
    // sources that can AND genres answer instead.
    if (filters.genres.size > 1) return false
    if (filters.type == ComicType.MANHWA) return false
    if (filters.country == ComicCountry.KOREA) return false
    if (filters.type == ComicType.MANGA &&
      filters.country == ComicCountry.WESTERN
    ) {
      return false
    }
    if (filters.type == ComicType.COMIC &&
      filters.country == ComicCountry.JAPAN
    ) {
      return false
    }
    // No Japanese catalogue side; English only via /new.
    if (filters.language == ComicLanguage.JAPANESE) return false
    if (filters.status != null && filters.status != ComicStatus.ONGOING) {
      return false
    }
    if (filters.genres.any { it.multpornSlug.isNullOrBlank() }) {
      return false
    }
    if (filters.genres.any { comicTagBlacklisted(it.multpornSlug.orEmpty()) }) {
      return false
    }
    // Language is only expressible on the plain newest list;
    // genre/search/popular/ongoing routes cannot honour it.
    if (filters.language != null &&
      (filters.genres.isNotEmpty() || filters.query.isNotBlank() ||
        filters.sort == ComicSort.POPULAR ||
        filters.status == ComicStatus.ONGOING)
    ) {
      return false
    }
    if (filters.sort == ComicSort.POPULAR &&
      (filters.genres.isNotEmpty() || filters.query.isNotBlank() ||
        filters.status == ComicStatus.ONGOING)
    ) {
      return false
    }
    if (filters.status == ComicStatus.ONGOING &&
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
      val sides = sidesOf(filters)
      val pages = ArrayList<ComicListPage>()
      var firstFailure: Exception? = null
      for (side in sides) {
        try {
          pages.add(fetchList(filters, page, side))
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          // 1.0.81: most genre slugs exist on only ONE side
          // (109 of 158; verified live) and the other side 404s.
          // That used to fail the whole source; now the missing
          // side simply contributes nothing.
          if (firstFailure == null) firstFailure = e
        }
      }
      if (pages.isEmpty() && firstFailure != null) throw firstFailure
      val items = interleave(pages.map { it.items })
        .distinctBy { it.id }
      NetworkResult.Success(
        ComicListPage(
          items = items,
          hasMore = pages.any { it.hasMore },
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  /** Which catalogue sides a filter set asks for. */
  private fun sidesOf(filters: ComicFilters): List<Side> =
    when {
      filters.type == ComicType.COMIC ||
        filters.country == ComicCountry.WESTERN -> listOf(Side.COMICS)
      filters.type == ComicType.MANGA ||
        filters.country == ComicCountry.JAPAN -> listOf(Side.HENTAI)
      // Text search is one mixed route; one pass is enough.
      filters.query.isNotBlank() && filters.genres.isEmpty() ->
        listOf(Side.COMICS)
      else -> listOf(Side.COMICS, Side.HENTAI)
    }

  private enum class Side(val typeParam: Int, val prefix: String) {
    COMICS(1, "comics"),
    HENTAI(3, "hentai_manga"),
  }

  private suspend fun fetchList(
    filters: ComicFilters,
    page: Int,
    side: Side,
  ): ComicListPage {
    val url = listUrl(filters, page, side)
    cached(searchCache, url)?.let { return it }
    val html = okHttpClient.fetchComicHtml(url)
    var items = parseCards(html)
    // The mixed search route and the two-sided routes need the
    // side/type and leftover text applied on the fetched page.
    if (filters.query.isNotBlank() && filters.genres.isEmpty()) {
      items = items.filter {
        (filters.type == null || it.type == filters.type) &&
          (filters.country == null || it.country == filters.country)
      }
    }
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
    return listPage
  }

  private fun listUrl(filters: ComicFilters, page: Int, side: Side): String {
    val zeroPage = (page - 1).coerceAtLeast(0)
    val genreSlug = filters.genres.firstOrNull()?.multpornSlug?.takeIf { it.isNotBlank() }
    return when {
      genreSlug != null -> {
        val route =
          if (side == Side.COMICS) "category" else "category_hentai"
        "$BASE/$route/${comicEncode(genreSlug)}" +
          if (zeroPage > 0) "?page=0%2C$zeroPage" else ""
      }
      filters.status == ComicStatus.ONGOING ->
        // The ongoing section exists on the comics side; the
        // hentai side answers the same taxonomy shape.
        "$BASE/${side.prefix}/ongoing" +
          if (zeroPage > 0) "?page=0%2C$zeroPage" else ""
      filters.sort == ComicSort.POPULAR ->
        "$BASE/best?type=${side.typeParam}" +
          "&sort_by=totalcount_1&sort_order=DESC" +
          if (zeroPage > 0) "&page=$zeroPage" else ""
      filters.query.isNotBlank() ->
        "$BASE/search?search=" +
          comicEncode(filters.query.trim()) +
          if (zeroPage > 0) "&page=$zeroPage" else ""
      else ->
        "$BASE/new?type=${side.typeParam}&language=1" +
          if (zeroPage > 0) "&page=$zeroPage" else ""
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      // Two live indexes: /category_comic (112 slugs, 7 pages)
      // and /manga_tags (83 slugs, 3 pages). Union by slug;
      // blacklisted slugs never become filter chips.
      val slugs = LinkedHashSet<String>()
      for (indexPage in 0..6) {
        val html = okHttpClient.fetchComicHtml(
          "$BASE/category_comic" +
            if (indexPage > 0) "?page=$indexPage" else ""
        )
        for (match in CATEGORY_LINK_REGEX.findAll(html)) {
          slugs.add(match.groupValues[1])
        }
      }
      for (indexPage in 0..2) {
        val html = okHttpClient.fetchComicHtml(
          "$BASE/manga_tags" +
            if (indexPage > 0) "?page=$indexPage" else ""
        )
        for (match in CATEGORY_HENTAI_LINK_REGEX.findAll(html)) {
          slugs.add(match.groupValues[1])
        }
      }
      val options =
        slugs
          .filter { !comicTagBlacklisted(it) }
          .map { slug ->
            ComicGenreOption(
              key = "multporn:$slug",
              label = slug.replace('_', ' '),
              multpornSlug = slug,
            )
          }
          .sortedBy { it.label }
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
      if (parsed.pageUrls.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val pages =
        parsed.pageUrls.mapIndexed { index, url ->
          ComicPageImage(index = index, imageUrl = url, thumbnailUrl = url)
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

  /**
   * Cards are Views rows: split on the title field and parse
   * each chunk. Only /comics/ and /hentai_manga/ links are
   * readable items; author/franchise/character search cards
   * and user uploads are dropped, as is any card whose
   * category links carry a blacklisted tag.
   */
  private fun parseCards(html: String): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    val chunks = html.split(CARD_MARKER_REGEX)
    for (chunk in chunks.drop(1)) {
      val link = ITEM_LINK_REGEX.find(chunk) ?: continue
      val prefix = link.groupValues[1]
      val slug = link.groupValues[2]
      val sourceKey = "$prefix/$slug"
      if (!seen.add(sourceKey)) continue
      val title = comicStripHtml(link.groupValues[3])
      if (title.isBlank()) continue
      val categories =
        CATEGORY_LINK_REGEX.findAll(chunk).map { it.groupValues[1] } +
          CATEGORY_HENTAI_LINK_REGEX.findAll(chunk).map { it.groupValues[1] } +
          // 1.0.77: taxonomy/ongoing cards name their categories
          // as plain text ("Creampie, Animals, Aliens"), not
          // links, so the link-only parse let blacklisted cards
          // into genre browsing whose details then refused
          // (Amin's "A day at the beach": card shown, details
          // NotFound). Read the text form too.
          textCategories(chunk)
      val categoryList =
        categories
          .map { it.trim().lowercase().replace(' ', '_') }
          .filter { it.isNotBlank() }
          .distinct()
          .toList()
      if (categoryList.any { comicTagBlacklisted(it) }) continue
      val cover =
        comicFirstGroup(chunk, PREVIEW_IMG_REGEX)
          ?.takeIf { it.isNotBlank() }
      val views =
        VIEWS_REGEX.find(chunk)?.groupValues?.getOrNull(1)
          ?.replace(",", "")?.toLongOrNull()
      val rating =
        RATING_REGEX.find(chunk)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
      val updated =
        DATE_REGEX.find(chunk)?.groupValues?.getOrNull(1)?.let { parseDate(it) }
      val ongoing = ONGOING_REGEX.containsMatchIn(chunk)
      items.add(
        ComicSummary(
          id = comicIdOf(kind, sourceKey),
          source = kind,
          sourceKey = sourceKey,
          title = title,
          coverUrl = cover,
          type =
            if (prefix == "comics") ComicType.COMIC else ComicType.MANGA,
          country =
            if (prefix == "comics") ComicCountry.WESTERN
            else ComicCountry.JAPAN,
          status =
            if (ongoing) ComicStatus.ONGOING else ComicStatus.UNKNOWN,
          genres = categoryList.map { it.replace('_', ' ') },
          rating = rating,
          views = views,
          updatedAtEpochSec = updated,
        )
      )
    }
    return items
  }

  /**
   * Plain-text category names from a card's category field
   * (taxonomy/ongoing markup): the h5/span field-content with
   * tags stripped, comma-split. Link-form cards yield their
   * labels here too; the caller dedupes by slug form.
   */
  private fun textCategories(chunk: String): List<String> {
    val names = ArrayList<String>()
    for (field in CATEGORY_TEXT_REGEX.findAll(chunk)) {
      val text = comicStripHtml(field.groupValues[1])
      for (part in text.split(',')) {
        val name = part.trim().removeSuffix("...").trim()
        if (name.isNotBlank()) names.add(name)
      }
    }
    return names
  }

  private fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val prefix = sourceKey.substringBefore('/')
    val title = comicFirstGroup(html, H1_REGEX).orEmpty()
    val cover = comicFirstGroup(html, OG_IMAGE_REGEX)
    val author = comicFirstGroup(html, AUTHOR_REGEX)
    val sectionBlock = comicFirstGroup(html, SECTION_REGEX).orEmpty()
    val ongoing = ONGOING_REGEX.containsMatchIn(sectionBlock)
    // Scope to the Tags field only: the whole page also carries
    // related-item cards with their own category links.
    val tagSegment =
      segment(html, "field-name-field-category", "field-name-field-vote") +
        segment(html, "field-name-field-h-category", "field-name-field-vote")
    val tagSlugs =
      (CATEGORY_LINK_REGEX.findAll(tagSegment).map { it.groupValues[1] } +
        CATEGORY_HENTAI_LINK_REGEX.findAll(tagSegment)
          .map { it.groupValues[1] })
        .distinct()
        .toList()
    if (tagSlugs.any { comicTagBlacklisted(it) }) {
      throw BlacklistedException()
    }
    val views =
      STATISTICS_REGEX.find(html)?.groupValues?.getOrNull(1)
        ?.replace(",", "")?.toLongOrNull()
    val pageUrls =
      PAGE_IMG_REGEX.findAll(html)
        .map { comicDecodeEntities(it.groupValues[1]).trim() }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = cover ?: pageUrls.firstOrNull(),
        type =
          if (prefix == "comics") ComicType.COMIC else ComicType.MANGA,
        country =
          if (prefix == "comics") ComicCountry.WESTERN
          else ComicCountry.JAPAN,
        status =
          if (ongoing) ComicStatus.ONGOING else ComicStatus.UNKNOWN,
        genres = tagSlugs.map { it.replace('_', ' ') },
        chapterCount = 1,
        pageCount = pageUrls.size.takeIf { it > 0 },
        views = views,
      )
    val details =
      ComicDetails(
        summary = summary,
        authors = listOfNotNull(author),
        chapters =
          listOf(
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              pageCount = summary.pageCount,
            )
          ),
      )
    return ParsedDetails(details = details, pageUrls = pageUrls)
  }

  /** HTML between two anchors, or empty when absent. */
  private fun segment(html: String, from: String, to: String): String {
    val start = html.indexOf(from)
    if (start < 0) return ""
    val end = html.indexOf(to, start + from.length)
    return if (end < 0) html.substring(start) else html.substring(start, end)
  }

  /** Pager links name the last 0-based page; more exist below it. */
  private fun hasNextPage(html: String, page: Int, filters: ComicFilters): Boolean {
    val zeroPage = (page - 1).coerceAtLeast(0)
    var last = zeroPage
    val regex =
      if (filters.genres.isNotEmpty() || filters.status == ComicStatus.ONGOING) {
        TAXONOMY_PAGE_REGEX
      } else {
        PAGE_LINK_REGEX
      }
    for (match in regex.findAll(html)) {
      val number = match.groupValues[1].toIntOrNull() ?: continue
      if (number > last) last = number
    }
    return zeroPage < last
  }

  /** "05/12/2026 - 17:50" (dd/MM/yyyy) -> epoch seconds. */
  private fun parseDate(value: String): Long? {
    return try {
      val format = SimpleDateFormat("dd/MM/yyyy - HH:mm", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(value.trim())?.time?.div(1000L)
    } catch (_: Exception) {
      null
    }
  }

  private fun interleave(lists: List<List<ComicSummary>>): List<ComicSummary> {
    val out = ArrayList<ComicSummary>(lists.sumOf { it.size })
    var index = 0
    while (lists.any { index < it.size }) {
      for (list in lists) {
        if (index < list.size) out.add(list[index])
      }
      index++
    }
    return out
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
    private const val BASE = "https://multporn.net"
    // fix218: text-search cards carry views-field-item-label,
    // genre/taxonomy cards views-field-title — split on both
    // (the search route returned zero cards on the old marker).
    private val CARD_MARKER_REGEX =
      Regex("views-field-(?:title|item-label)")
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val ITEM_LINK_REGEX =
      Regex(
        "<a href=\"/(comics|hentai_manga)/([a-z0-9_-]+)(?:\\?[^\"]*)?\">" +
          "(.+?)</a>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val PREVIEW_IMG_REGEX =
      Regex(
        "views-field-field-preview[^\"]*\"[\\s\\S]{0,400}?" +
          "<img[^>]+src=\"([^\"]+)\""
      )
    private val CATEGORY_LINK_REGEX =
      Regex("href=\"/category/([a-z0-9_]+)(?:\\?[^\"]*)?\"")
    private val CATEGORY_HENTAI_LINK_REGEX =
      Regex("href=\"/category_hentai/([a-z0-9_]+)(?:\\?[^\"]*)?\"")
    private val CATEGORY_TEXT_REGEX =
      Regex(
        "field-(?:h-)?category\">\\s*<(?:h5|span) class=\"field-content\">([\\s\\S]*?)</(?:h5|span)>",
      )
    private val VIEWS_REGEX = Regex("Views:\\s*([\\d,]+)")
    private val RATING_REGEX = Regex("Average:\\s*(?:<span[^>]*>)?\\s*([\\d.]+)")
    private val DATE_REGEX =
      Regex("Date:[\\s\\S]{0,60}?(\\d{2}/\\d{2}/\\d{4} - \\d{2}:\\d{2})")
    private val ONGOING_REGEX =
      Regex("href=\"/(?:comics|hentai_manga|manga)/ongoing")
    private val H1_REGEX =
      Regex("<h1 class=\"title\"[^>]*>([^<]+)</h1>")
    private val OG_IMAGE_REGEX =
      Regex("property=\"og:image\" content=\"([^\"]+)\"")
    private val AUTHOR_REGEX =
      Regex(
        "field-name-field-author(?:-hentai)?[\\s\\S]{0,400}?" +
          "<a href=\"/authors[^\"]*\">([^<]+)</a>"
      )
    private val SECTION_REGEX =
      Regex(
        "field-name-field-(?:com-group|hentai-com-group)" +
          "([\\s\\S]{0,800}?)</ul>"
      )
    private val STATISTICS_REGEX =
      Regex("statistics_counter[\\s\\S]{0,120}?([\\d,]+)\\s*views")
    private val PAGE_IMG_REGEX =
      Regex(
        "<img src=\"(https://multporn\\.net/sites/default/files/" +
          "styles/juicebox_medium/public/[^\"]+)\""
      )
    private val PAGE_LINK_REGEX = Regex("[?&]page=(\\d+)")
    private val TAXONOMY_PAGE_REGEX = Regex("\\?page=0%2C(\\d+)")
  }
}
