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
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

/**
 * 1.0.72: hentaifox.com — doujin/manga archive with a small
 * Western category, HTML only, live-verified through the adult
 * proxy in this round's probe. (Its image CDN refuses direct
 * datacenter IPs but serves the proxy fine — one more reason
 * comic traffic rides the adult-proxy route.)
 *
 * Routes used (all paginate as `pag/<N>/` under the route):
 * - browse: `/language/english/` (the catalogue is English;
 *   Japanese is honestly not served)
 * - search: `/search/?q=<text>&page=<N>` (+ `&sort=popular`)
 * - genre: `/tag/<slug>/`, category: `/category/<slug>/`,
 *   popular variants append `popular/`
 * - details: `/gallery/<id>/`; reading pattern from one reader
 *   page `/g/<id>/1/` (the full-page extension — webp on new
 *   galleries — is read from that page, never guessed; the CDN
 *   host i/i2/i3 likewise comes from the gallery's own URLs).
 * - genre vocabulary: `/tags/popular/`.
 *
 * Combinations a single route cannot express (genre + text,
 * genre + type) fetch the genre route and filter the page
 * client-side, the manhwa18 pattern. Images on
 * *.hentaifoxcd.com; both hosts registered in AdultProxyHosts.
 * Coil private cache only.
 */
class HentaiFoxComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.HENTAIFOX

  private data class Cached<T>(val value: T, val atMs: Long)

  private data class ParsedDetails(
    val details: ComicDetails,
    val coverUrl: String?,
  )

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()
  private val chapterCache = LinkedHashMap<String, Cached<ComicChapterContent>>()
  private var genreCache: Cached<List<ComicGenreOption>>? = null

  override fun supports(filters: ComicFilters): Boolean {
    // 1.0.79: this source serves one genre archive at a time, so
    // a multi-genre (AND) pick is honestly not served here — the
    // sources that can AND genres answer instead.
    if (filters.genres.size > 1) return false
    if (filters.type != null &&
      filters.type != ComicType.MANGA &&
      filters.type != ComicType.COMIC
    ) {
      return false
    }
    if (filters.country != null &&
      filters.country != ComicCountry.JAPAN &&
      filters.country != ComicCountry.WESTERN
    ) {
      return false
    }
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
    if (filters.status != null && filters.status != ComicStatus.COMPLETED) {
      return false
    }
    if (filters.language == ComicLanguage.JAPANESE) return false
    if (filters.genres.any { it.hentaiFoxSlug.isNullOrBlank() }) {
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
      var items = parseList(html)
      // Client-side leftovers the chosen route cannot express.
      if (filters.genres.isNotEmpty() && filters.query.isNotBlank()) {
        val query = filters.query.trim()
        items = items.filter { it.title.contains(query, ignoreCase = true) }
      }
      if (filters.genres.isNotEmpty() || filters.query.isNotBlank()) {
        if (filters.type != null) {
          items = items.filter { it.type == filters.type }
        }
        if (filters.country != null) {
          items = items.filter { it.country == filters.country }
        }
      }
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
    val popular = filters.sort == ComicSort.POPULAR
    val genreOption = filters.genres.firstOrNull()
    val genreSlug = genreOption?.hentaiFoxSlug?.takeIf { it.isNotBlank() }
    val genreSegment =
      genreOption?.let { ComicVocabulary.namespaceOf(it.group) } ?: "tag"
    val western =
      filters.type == ComicType.COMIC || filters.country == ComicCountry.WESTERN
    return when {
      genreSlug != null ->
        paged("$BASE/$genreSegment/${comicEncode(genreSlug)}/", popular, page)
      filters.query.isNotBlank() ->
        buildString {
          append("$BASE/search/?q=")
          append(comicEncode(filters.query.trim()))
          append("&page=")
          append(page)
          if (popular) append("&sort=popular")
        }
      western -> paged("$BASE/category/western/", popular, page)
      filters.type == ComicType.MANGA || filters.country == ComicCountry.JAPAN ->
        paged("$BASE/category/doujinshi/", popular, page)
      else -> paged("$BASE/language/english/", popular, page)
    }
  }

  /** Route + optional popular/ + pag/<N>/ (page 1 is the route). */
  private fun paged(route: String, popular: Boolean, page: Int): String {
    val base = if (popular) route + "popular/" else route
    return if (page <= 1) base else base + "pag/$page/"
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      val html = okHttpClient.fetchComicHtml("$BASE/tags/popular/")
      val options = ArrayList<ComicGenreOption>()
      val seen = HashSet<String>()
      for (match in TAG_OPTION_REGEX.findAll(html)) {
        val slug = match.groupValues[1].trim()
        val label =
          comicDecodeEntities(match.groupValues[2]).trim()
            .replace('-', ' ')
        if (slug.isBlank() || label.isBlank() || !seen.add(slug)) continue
        options.add(
          ComicGenreOption(
            key = "hentaifox:$slug",
            label = label,
            hentaiFoxSlug = slug,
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
    cached(chapterCache, sourceKey)?.let {
      return NetworkResult.Success(it, fromCache = true)
    }
    return try {
      val parsed = fetchParsed(sourceKey)
      val pageCount = parsed.details.summary.pageCount ?: 0
      if (pageCount <= 0) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      // One reader page names the real first-page URL (host, dir,
      // load id, extension); the rest follow its pattern.
      val readerHtml =
        okHttpClient.fetchComicHtml("$BASE/g/${comicEncode(sourceKey)}/1/")
      val firstPage =
        comicFirstGroup(readerHtml, READER_IMG_REGEX)
          ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val pattern = PAGE_URL_REGEX.find(firstPage)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val prefix = pattern.groupValues[1]
      val extension = pattern.groupValues[2]
      val thumbBase = prefix // .../<load_id>/ — thumbs are <N>t.jpg
      val pages =
        (1..pageCount).map { number ->
          ComicPageImage(
            index = number - 1,
            imageUrl = "$prefix$number.$extension",
            thumbnailUrl = "${thumbBase}${number}t.jpg",
          )
        }
      val content =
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
      if (content.pages.isNotEmpty()) {
        putCache(chapterCache, sourceKey, content)
      }
      NetworkResult.Success(content)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  private suspend fun fetchParsed(sourceKey: String): ParsedDetails {
    cached(detailsCache, sourceKey)?.let { return it }
    val html =
      okHttpClient.fetchComicHtml("$BASE/gallery/${comicEncode(sourceKey)}/")
    val parsed = parseDetails(html, sourceKey)
    // fix266: shell details (no real title/pages) stay
    // uncached so a retry can reach the network.
    if (parsed.details.summary.title.isNotBlank() &&
        (parsed.details.summary.pageCount ?: 0) > 0) {
      putCache(detailsCache, sourceKey, parsed)
    }
    return parsed
  }

  private fun parseList(html: String): List<ComicSummary> {
    // The main grid only: home also carries a Popular Parodies
    // rail and details a Related rail, both after the pagination.
    val paginationAt =
      listOf(
          html.indexOf("<ul class='pagination'>"),
          html.indexOf("<ul class=\"pagination\">"),
        )
        .filter { it >= 0 }
        .minOrNull()
    val grid = if (paginationAt != null) html.substring(0, paginationAt) else html
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    for (match in LIST_ITEM_REGEX.findAll(grid)) {
      val categoryId = match.groupValues[1]
      val id = match.groupValues[2]
      if (!seen.add(id)) continue
      val title = comicDecodeEntities(match.groupValues[4]).trim()
      if (title.isBlank()) continue
      // data-categories: 1 doujinshi, 2 manga, 3 western (the
      // western cards label themselves "N/A", so the id decides).
      val western = categoryId == "3"
      items.add(
        ComicSummary(
          id = comicIdOf(kind, id),
          source = kind,
          sourceKey = id,
          title = title,
          coverUrl =
            comicDecodeEntities(match.groupValues[3]).trim()
              .takeIf { it.isNotBlank() },
          type = if (western) ComicType.COMIC else ComicType.MANGA,
          country = if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
          status = ComicStatus.COMPLETED,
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

  private fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val title = comicFirstGroup(html, H1_REGEX).orEmpty()
    val cover =
      comicFirstGroup(html, COVER_REGEX)?.takeIf { it.isNotBlank() }
    val pageCount =
      PAGES_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
    val favorites =
      FAVORITE_REGEX.find(html)?.groupValues?.getOrNull(1)?.toLongOrNull()

    val genres = ArrayList<String>()
    val authors = ArrayList<String>()
    val parodies = ArrayList<String>()
    var category = ""
    var language: String? = null
    for (row in META_ROW_REGEX.findAll(html)) {
      val name = row.groupValues[1]
      val labels =
        TAG_BTN_REGEX.findAll(row.groupValues[2])
          .map { comicDecodeEntities(it.groupValues[1]).trim() }
          .filter { it.isNotBlank() }
          .toList()
      when (name) {
        "tags" -> genres.addAll(labels)
        "artists", "groups" -> authors.addAll(labels)
        "parodies" -> parodies.addAll(labels)
        "categories" -> category = labels.firstOrNull().orEmpty()
        "languages" ->
          if (language == null) {
            language = labels.firstOrNull { it != "translated" }
          }
      }
    }
    val western = category.equals("western", ignoreCase = true)
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = cover,
        type = if (western) ComicType.COMIC else ComicType.MANGA,
        country = if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
        status = ComicStatus.COMPLETED,
        genres = genres.distinct(),
        chapterCount = 1,
        pageCount = pageCount,
        favorites = favorites,
      )
    val details =
      ComicDetails(
        summary = summary,
        synopsis = parodies.takeIf { it.isNotEmpty() }?.joinToString(", "),
        authors = authors.distinct(),
        language = language,
        chapters =
          listOf(
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              pageCount = pageCount,
            )
          ),
      )
    return ParsedDetails(details = details, coverUrl = cover)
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
    private const val BASE = "https://hentaifox.com"
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val LIST_ITEM_REGEX =
      Regex(
        "data-categories=\"(\\d+)\".*?" +
          "<a href=\"/gallery/(\\d+)/\"><img[^>]*data-src=\"([^\"]+)\".*?" +
          "class=\"g_title\"><a href=\"/gallery/\\d+/\">([^<]+)</a>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val PAGE_LINK_REGEX =
      Regex("(?:pag/|page/|page=)(\\d+)")
    private val TAG_OPTION_REGEX =
      Regex(
        "href=\"/tag/([^/\"]+)/\"><h3 class=\"list_tag\">([^<]+)</h3>"
      )
    private val H1_REGEX =
      Regex("class=\"info\">\\s*<h1>([^<]+)</h1>")
    private val COVER_REGEX =
      Regex("class=\"cover\">\\s*<img[^>]*src=\"([^\"]+)\"")
    private val PAGES_REGEX = Regex("Pages: (\\d+)")
    private val FAVORITE_REGEX = Regex("Favorite \\((\\d+)\\)")
    private val META_ROW_REGEX =
      Regex(
        "<ul class=\"(tags|artists|groups|languages|categories|parodies|characters)\">" +
          "(.*?)</ul>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val TAG_BTN_REGEX =
      Regex("class='tag_btn ?' href='[^']+'>([^<]+?)\\s*<span")
    private val READER_IMG_REGEX =
      Regex("id=\"gimg\"[^>]*data-src=\"([^\"]+)\"")
    private val PAGE_URL_REGEX =
      Regex("^(.*/)(?:\\d+)\\.(jpg|png|webp)$")
  }
}
