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
import okhttp3.OkHttpClient

/**
 * 1.0.76: hdporncomics.com — WordPress western/parody comic
 * archive (~92k posts), HTML only, live-verified through the
 * adult proxy in this round's probe. The fifteenth source.
 *
 * Routes: newest `/?sort=update` + `/page/<n>/?sort=update`
 * (25 cards/page), popular `/tag/most-popular/` (the /trending/
 * slider carries no tag classes, so its cards cannot be
 * blacklist-checked; the tag archive has the full card markup
 * and real pagination), genre `/tag/<slug>/`, ongoing
 * `/tag/ongoing/`, details `/<slug>/` carrying every page image
 * in the same HTML (`itemprop="thumbnail"` imgs; related-post
 * covers are width=200 without itemprop). Images live on
 * l./im./e./image.hdporncomics.com and open without a Referer.
 *
 * Honest mapping: the catalogue is western/English, so only
 * type COMIC / country WESTERN / language ENGLISH are served;
 * status exists only as the ongoing tag (completed archives
 * 404). fix267: a typed query now runs the site search and
 * title-filters its cards (falling back to the archive page
 * with the same title filter), instead of declining the
 * source outright. Genre vocabulary comes from the live tag
 * index
 * ordered by count (`/comics/tags/?orderby=count`, 24/page,
 * first ten pages); the taxonomy is messy — elongated slugs
 * (big-breastss, full-colorrr) and misspellings (beastiality) —
 * so the shared blacklist also collapses elongated letters
 * before matching (see ComicHtml). Cards carry tag classes and
 * are dropped when blacklisted; a few cards carry no tag
 * classes at all, and those are still refused at details level.
 */
class HdPornComicsComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.HDPORNCOMICS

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
    // 1.0.81: multi-genre AND is native here — WordPress tag
    // archives join slugs with '+' (/tag/a+b/; verified live:
    // every card carries both tags, a nonsense tag empties it).
    // fix267: query is served by site search + title filter
    // in search(); it combines with one archive route.
    if (filters.type != null && filters.type != ComicType.COMIC) {
      return false
    }
    if (filters.country != null &&
      filters.country != ComicCountry.WESTERN
    ) {
      return false
    }
    if (filters.language != null &&
      filters.language != ComicLanguage.ENGLISH
    ) {
      return false
    }
    if (filters.status != null && filters.status != ComicStatus.ONGOING) {
      return false
    }
    if (filters.genres.any { it.hdPornComicsSlug.isNullOrBlank() }) {
      return false
    }
    if (filters.genres.any { comicTagBlacklisted(it.hdPornComicsSlug.orEmpty()) }) {
      return false
    }
    // One archive route at a time: genre, popular and ongoing
    // cannot be combined on the site.
    val routes = listOf(
      filters.genres.isNotEmpty(),
      filters.sort == ComicSort.POPULAR,
      filters.status == ComicStatus.ONGOING,
    ).count { it }
    if (routes > 1) return false
    return true
  }

  // fix215: one tag dimension only — expectation is that
  // dimension + the raw slug the tag archive itself joins.
  override fun expectedTagRefs(
    genres: Collection<ComicGenreOption>,
  ): List<ComicTagRef>? {
    val refs = ArrayList<ComicTagRef>(genres.size)
    for (genre in genres) {
      val slug =
        genre.hdPornComicsSlug?.takeIf { it.isNotBlank() } ?: return null
      refs.add(ComicTagRef("tag", slug.trim().lowercase()))
    }
    return refs
  }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    return try {
      val query = filters.query.trim()
      val url = listUrl(filters, page)
      val cacheKey = if (query.isBlank()) url else "$url|q=$query"
      cached(searchCache, cacheKey)?.let { return NetworkResult.Success(it) }
      var html = ""
      var items: List<ComicSummary> = emptyList()
      if (query.isNotBlank()) {
        // fix267: site search first, title-filtered; when it
        // answers no matching card, the archive route with the
        // same title filter is the honest fallback.
        val searchUrl =
          if (page > 1) {
            "$BASE/page/$page/?s=" + comicEncode(query)
          } else {
            "$BASE/?s=" + comicEncode(query)
          }
        html = runCatching { okHttpClient.fetchComicHtml(searchUrl) }
          .getOrDefault("")
        items = titleFiltered(parseCards(html), query)
        if (items.isEmpty()) {
          html = okHttpClient.fetchComicHtml(url)
          items = titleFiltered(parseCards(html), query)
        }
      } else {
        html = okHttpClient.fetchComicHtml(url)
        items = parseCards(html)
      }
      val listPage =
        ComicListPage(
          items = items,
          hasMore = items.isNotEmpty() &&
            html.contains("/page/${page + 1}/"),
        )
      // fix266: an empty page (blocked shell) is never
      // cached, so the next attempt reaches the network.
      if (listPage.items.isNotEmpty()) {
        putCache(searchCache, cacheKey, listPage)
      }
      NetworkResult.Success(listPage)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  /** fix267: every query token must appear in the title. */
  private fun titleFiltered(
    items: List<ComicSummary>,
    query: String,
  ): List<ComicSummary> {
    val tokens = query.lowercase().split(Regex("\\s+"))
      .filter { it.isNotBlank() }
    if (tokens.isEmpty()) return items
    return items.filter { item ->
      val title = item.title.lowercase()
      tokens.all { it in title }
    }
  }

  private fun listUrl(filters: ComicFilters, page: Int): String {
    val genrePath =
      filters.genres
        .mapNotNull { it.hdPornComicsSlug?.takeIf { slug -> slug.isNotBlank() } }
        .joinToString("+") { comicEncode(it) }
        .takeIf { it.isNotBlank() }
    val archive =
      when {
        genrePath != null -> "$BASE/tag/$genrePath/"
        filters.status == ComicStatus.ONGOING -> "$BASE/tag/ongoing/"
        filters.sort == ComicSort.POPULAR -> "$BASE/tag/most-popular/"
        else -> null
      }
    return if (archive != null) {
      if (page > 1) "${archive}page/$page/" else archive
    } else if (page > 1) {
      "$BASE/page/$page/?sort=update"
    } else {
      "$BASE/?sort=update"
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      // Live tag index ordered by post count, 24 tags a page;
      // the first ten pages are the ~240 biggest tags. Meta
      // tags (the popular/ongoing/western routes) and blacklisted
      // slugs never become filter chips.
      val options = ArrayList<ComicGenreOption>()
      val seen = HashSet<String>()
      for (indexPage in 1..GENRE_INDEX_PAGES) {
        val url =
          if (indexPage == 1) {
            "$BASE/comics/tags/?orderby=count"
          } else {
            "$BASE/comics/tags/page/$indexPage/?orderby=count"
          }
        val html = okHttpClient.fetchComicHtml(url)
        for (match in TAG_INDEX_REGEX.findAll(html)) {
          val slug = match.groupValues[1]
          if (!seen.add(slug)) continue
          if (slug in META_TAG_SLUGS) continue
          if (comicTagBlacklisted(slug)) continue
          val label = cleanGenreLabel(match.groupValues[2])
          if (label.isBlank()) continue
          options.add(
            ComicGenreOption(
              key = "hdporncomics:$slug",
              label = label,
              hdPornComicsSlug = slug,
            )
          )
        }
      }
      val sorted = options.sortedBy { it.label.lowercase() }
      if (sorted.isNotEmpty()) {
        genreCache = Cached(sorted, System.currentTimeMillis())
      }
      NetworkResult.Success(sorted)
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
    val html = okHttpClient.fetchComicHtml("$BASE/$sourceKey/")
    val parsed = parseDetails(html, sourceKey)
    // fix266: shell details (no real title/pages) stay
    // uncached so a retry can reach the network.
    if (parsed.details.summary.title.isNotBlank() && parsed.pageUrls.isNotEmpty()) {
      putCache(detailsCache, sourceKey, parsed)
    }
    return parsed
  }

  /**
   * Cards are WordPress post divs: split on the post id anchor
   * and parse each chunk. Tag classes on the card div drive the
   * blacklist; the scrollTaxonomy row carries clean genre
   * labels. Titles end with a site-wide " comic porn" suffix.
   */
  private fun parseCards(html: String): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    val chunks = html.split(CARD_MARKER)
    for (chunk in chunks.drop(1)) {
      val classes =
        CARD_CLASS_REGEX.find(chunk)?.groupValues?.getOrNull(1).orEmpty()
      // Only real post cards carry the hentry class; widget
      // chunks that share the anchor shape are skipped.
      if ("hentry" !in classes) continue
      val slug =
        CARD_LINK_REGEX.find(chunk)?.groupValues?.getOrNull(1) ?: continue
      if (!seen.add(slug)) continue
      val tagSlugs = tagSlugsOf(classes)
      if (tagSlugs.any { comicTagBlacklisted(it) }) continue
      val title =
        cleanTitle(comicFirstGroup(chunk, CARD_TITLE_REGEX).orEmpty())
      if (title.isBlank()) continue
      val cover =
        comicFirstGroup(chunk, CARD_COVER_REGEX)
          ?.takeIf { it.isNotBlank() }
      val views = parseViews(chunk)
      val pageCount =
        IMAGES_REGEX.find(chunk)?.groupValues?.getOrNull(1)?.toIntOrNull()
      items.add(
        ComicSummary(
          id = comicIdOf(kind, slug),
          source = kind,
          sourceKey = slug,
          title = title,
          coverUrl = cover,
          type = ComicType.COMIC,
          country = ComicCountry.WESTERN,
          status =
            if ("ongoing" in tagSlugs) ComicStatus.ONGOING
            else ComicStatus.UNKNOWN,
          genres = genreLabels(chunk),
          // fix215: the card's tag classes are its complete tag
          // set, so multi-genre proof is free on the card. A
          // card with no tag classes at all stays partial —
          // absence there proves nothing, details decides.
          tagRefs =
            tagSlugs.map { ComicTagRef("tag", it.lowercase()) },
          tagRefsComplete = tagSlugs.isNotEmpty(),
          pageCount = pageCount,
          views = views,
        )
      )
    }
    return items
  }

  private fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    val classes =
      POST_CLASS_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()
    val classTagSlugs = tagSlugsOf(classes)
    // Scope tag links to the info box: the page tail carries a
    // taxonomy cloud and related cards with their own tags.
    val infoSegment = segment(html, "id=\"infoBox\"", "postImages")
    val tagLinks =
      TAG_LINK_REGEX.findAll(infoSegment)
        .map { it.groupValues[1] to it.groupValues[2] }
        .distinctBy { it.first }
        .toList()
    val allTagSlugs = (classTagSlugs + tagLinks.map { it.first }).distinct()
    if (allTagSlugs.any { comicTagBlacklisted(it) }) {
      throw BlacklistedException()
    }
    val title = cleanTitle(comicFirstGroup(html, H1_REGEX).orEmpty())
    val pageUrls =
      PAGE_IMG_REGEX.findAll(html)
        .map { comicDecodeEntities(it.groupValues[1]).trim() }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()
    val declaredImages =
      POST_IMAGES_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
    val artists =
      ARTIST_CLASS_REGEX.findAll(classes)
        .map { it.groupValues[1].replace('-', ' ') }
        .distinct()
        .toList()
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = pageUrls.firstOrNull(),
        type = ComicType.COMIC,
        country = ComicCountry.WESTERN,
        status =
          if ("ongoing" in allTagSlugs) ComicStatus.ONGOING
          else ComicStatus.UNKNOWN,
        genres =
          tagLinks.map { cleanGenreLabel(it.second) }
            .filter { it.isNotBlank() }
            .distinct(),
        tagRefs =
          allTagSlugs.map { ComicTagRef("tag", it.lowercase()) },
        tagRefsComplete = allTagSlugs.isNotEmpty(),
        chapterCount = 1,
        pageCount = pageUrls.size.takeIf { it > 0 } ?: declaredImages,
      )
    val details =
      ComicDetails(
        summary = summary,
        artists = artists,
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

  /** Tag slugs from a WordPress post class attribute. */
  private fun tagSlugsOf(classes: String): List<String> =
    classes.split(' ')
      .filter { it.startsWith("tag-") }
      .map { it.removePrefix("tag-") }
      .filter { it.isNotBlank() }
      .distinct()

  /** Clean genre labels from a card's scrollTaxonomy row. */
  private fun genreLabels(chunk: String): List<String> {
    val segment = segment(chunk, "scrollTaxonomy", "</span></div>")
    val scope = if (segment.isBlank()) chunk else segment
    return TAG_LINK_REGEX.findAll(scope)
      .map { cleanGenreLabel(it.groupValues[2]) }
      .filter { it.isNotBlank() }
      .distinct()
      .toList()
  }

  /** "192.4k Views" / "751.5k Views" / "1.2M Views" -> count. */
  private fun parseViews(chunk: String): Long? {
    val match = VIEWS_REGEX.find(chunk) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    val multiplier =
      when (match.groupValues[2].lowercase()) {
        "k" -> 1_000.0
        "m" -> 1_000_000.0
        else -> 1.0
      }
    return (value * multiplier).toLong()
  }

  /** Drops the site-wide " comic porn" title suffix. */
  private fun cleanTitle(raw: String): String {
    var title = comicDecodeEntities(raw).trim()
    if (title.endsWith(" comic porn", ignoreCase = true)) {
      title = title.dropLast(" comic porn".length).trim()
    }
    return title
  }

  /**
   * Genre label cleanup: labels are sometimes double-encoded
   * ("Gay &amp;amp; Yaoi") and carry site suffixes ("Furry Porn
   * Comics and Furries Comics", "Big Dick | Big Penis",
   * "Parody: X-Men"). Decode twice, keep the first alternative.
   */
  private fun cleanGenreLabel(raw: String): String {
    var label = comicDecodeEntities(comicDecodeEntities(raw)).trim()
    if (label.startsWith("Parody:", ignoreCase = true)) {
      label = label.substringAfter(':').trim()
    }
    label = label.substringBefore(" | ").trim()
    for (suffix in listOf(" Porn Comics", " Hentai Comics")) {
      val at = label.indexOf(suffix, ignoreCase = true)
      if (at > 0) label = label.substring(0, at).trim()
    }
    return label
  }

  /** HTML between two anchors, or empty when absent. */
  private fun segment(html: String, from: String, to: String): String {
    val start = html.indexOf(from)
    if (start < 0) return ""
    val end = html.indexOf(to, start + from.length)
    return if (end < 0) html.substring(start) else html.substring(start, end)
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
    private const val BASE = "https://hdporncomics.com"
    private const val CARD_MARKER = "id=\"post-"
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24
    private const val GENRE_INDEX_PAGES = 10

    /** Route tags, never genre chips. */
    private val META_TAG_SLUGS = setOf("most-popular", "ongoing", "western")

    private val CARD_CLASS_REGEX = Regex("^\\d+\" class=\"([^\"]*)\"")
    private val POST_CLASS_REGEX =
      Regex("id=\"post-\\d+\" class=\"([^\"]*)\"")
    private val CARD_LINK_REGEX =
      Regex("<a href=\"https://hdporncomics\\.com/([a-z0-9][a-z0-9-]*)/\">")
    private val CARD_COVER_REGEX =
      Regex("<img src=\"(https://[a-z]+\\.hdporncomics\\.com/thumbs/[^\"]+)\"")
    private val CARD_TITLE_REGEX =
      Regex("<h2[^>]*>\\s*([^<]+)</h2>")
    private val VIEWS_REGEX = Regex("([\\d.]+)([kKmM]?) Views")
    private val IMAGES_REGEX = Regex("(\\d+) Images")
    private val TAG_LINK_REGEX =
      Regex(
        "href=\"https://hdporncomics\\.com/tag/([a-z0-9-]+)/\" " +
          "rel=\"tag\">([^<]+)</a>"
      )
    private val TAG_INDEX_REGEX =
      Regex(
        "href=\"https://hdporncomics\\.com/tag/([a-z0-9-]+)/\" " +
          "class=\"hover:no-underline\"><h2[^>]*>\\s*([^<]+?)\\s*" +
          "<span[^>]*>\\([\\d,]+\\)</span>"
      )
    private val H1_REGEX =
      Regex("<h1 class=\"capitalize[^\"]*\">([^<]+)</h1>")
    private val POST_IMAGES_REGEX =
      Regex("postImages\"[^>]*>\\s*(\\d+)")
    private val PAGE_IMG_REGEX =
      Regex("<img src=\"([^\"]+)\" itemprop=\"thumbnail\"")
    private val ARTIST_CLASS_REGEX = Regex("artist-([a-z0-9-]+)")
  }
}
