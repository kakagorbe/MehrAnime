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
import com.example.domain.model.ComicTagGroup
import com.example.domain.model.ComicTagRef
import com.example.domain.model.ComicType
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import okhttp3.OkHttpClient

/**
 * 1.0.72: 3hentai.net — a light doujin/manga archive, HTML only,
 * live-verified through the adult proxy in this round's probe.
 *
 * Routes used:
 * - search: `/search?q=<terms>&page=<N>` with the site's own
 *   query syntax (`language:english`, free text) and
 *   `&sort=popular` for the popular order.
 * - genre browse: `/tags/<slug>` with path pagination
 *   (`/tags/<slug>/2`); that route takes no query/sort, so text
 *   and language are applied to the fetched page client-side and
 *   popular+genre is honestly not served by this source.
 * - details: `/d/<id>` — categories, tags (languages ride inside
 *   the Tags block), page count, upload time, and every page
 *   thumbnail. Full pages are the thumbnail URL without the `t`
 *   (`<N>t.jpg` -> `<N>.jpg`, verified against the reader), so
 *   reading costs one details fetch plus the images.
 * - genre vocabulary: `/tags-popular` (250 tags with counts).
 *
 * The image path id (`d2537173`) is internal and differs from the
 * public gallery id — always read from the HTML, never derived.
 * Images live on s1.3hentai.net (registered as the 3hentai.net
 * suffix in AdultProxyHosts). Default language English, like the
 * other doujin sources. Coil private cache only.
 */
class ThreeHentaiComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.THREEHENTAI

  private data class Cached<T>(val value: T, val atMs: Long)

  /** Parsed details page: the details payload + page thumbnails. */
  private data class ParsedDetails(
    val details: ComicDetails,
    val thumbnailUrls: List<String>,
  )

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()
  private var genreCache: Cached<List<ComicGenreOption>>? = null

  override fun supports(filters: ComicFilters): Boolean {
    // 1.0.81: multi-genre AND is native via the search route's
    // tag:"..." terms (verified live: two tags AND, a nonsense
    // tag empties the result, sort=popular rides the same route).
    if (filters.type != null && filters.type != ComicType.MANGA) return false
    if (filters.country != null && filters.country != ComicCountry.JAPAN) {
      return false
    }
    if (filters.status != null && filters.status != ComicStatus.COMPLETED) {
      return false
    }
    if (filters.genres.any { it.threeHentaiSlug.isNullOrBlank() }) {
      return false
    }
    return true
  }

  // fix215: expectation = the picked option's group namespace +
  // its raw slug. Details evidence records the href slug raw AND
  // without a trailing -female/-male archive variant, so both
  // the real variant slug and the plain completed slug prove.
  override fun expectedTagRefs(
    genres: Collection<ComicGenreOption>,
  ): List<ComicTagRef>? {
    val refs = ArrayList<ComicTagRef>(genres.size)
    for (genre in genres) {
      val slug =
        genre.threeHentaiSlug?.takeIf { it.isNotBlank() } ?: return null
      refs.add(
        ComicTagRef(
          ComicVocabulary.namespaceOf(genre.group),
          slug.trim().lowercase(),
        )
      )
    }
    return refs
  }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    return try {
      val genreOptions =
        filters.genres.filter {
          !it.threeHentaiSlug.isNullOrBlank()
        }
      val url =
        if (genreOptions.isNotEmpty()) {
          // 1.0.81: every option as a namespace:"..." search
          // term (the slug words are the name; -female/-male
          // slug suffixes are archive variants, not part of the
          // tag). Parody/character/artist/group namespaces ride
          // the same route and AND server-side (live-verified:
          // parody + tag intersects, a nonsense parody empties).
          // Language rides the same route instead of filtering
          // one fetched page down (the old 25 -> 10 shrink).
          val terms = ArrayList<String>()
          for (option in genreOptions) {
            val slug = option.threeHentaiSlug.orEmpty()
            val tagName =
              slug.removeSuffix("-female").removeSuffix("-male")
                .replace('-', ' ')
            val namespace = ComicVocabulary.namespaceOf(option.group)
            terms.add("$namespace:\"$tagName\"")
          }
          terms.add(
            if (filters.language == ComicLanguage.JAPANESE) {
              "language:japanese"
            } else {
              "language:english"
            }
          )
          if (filters.query.isNotBlank()) terms.add(filters.query.trim())
          buildString {
            append("$BASE/search?q=")
            append(comicEncode(terms.joinToString(" ")))
            append("&page=")
            append(page)
            if (filters.sort == ComicSort.POPULAR) append("&sort=popular")
          }
        } else {
          buildString {
            append("$BASE/search?q=")
            append(comicEncode(searchTerms(filters)))
            append("&page=")
            append(page)
            if (filters.sort == ComicSort.POPULAR) append("&sort=popular")
          }
        }
      cached(searchCache, url)?.let {
        return NetworkResult.Success(it, fromCache = true)
      }
      val html = okHttpClient.fetchComicHtml(url)
      val items = parseList(html)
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

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      val html = okHttpClient.fetchComicHtml("$BASE/tags-popular")
      val options = ArrayList<ComicGenreOption>()
      for (match in TAG_OPTION_REGEX.findAll(html)) {
        val slug = match.groupValues[1].trim()
        val label = comicDecodeEntities(match.groupValues[2]).trim()
        if (slug.isBlank() || label.isBlank()) continue
        options.add(
          ComicGenreOption(
            key = "3hentai:$slug",
            label = label,
            threeHentaiSlug = slug,
          )
        )
        if (options.size >= MAX_GENRE_OPTIONS) break
      }
      // The popular-characters index carries the character
      // dimension in the same filter-elem shape; parody/artist
      // indexes here are alphabetical, so those dimensions come
      // from the merged vocabulary + autocomplete instead.
      try {
        val charactersHtml =
          okHttpClient.fetchComicHtml("$BASE/characters-popular")
        var added = 0
        for (match in CHARACTER_OPTION_REGEX.findAll(charactersHtml)) {
          val slug = match.groupValues[1].trim()
          val label = comicDecodeEntities(match.groupValues[2]).trim()
          if (slug.isBlank() || label.isBlank()) continue
          options.add(
            ComicGenreOption(
              key = "3hentai:character:$slug",
              label = label,
              threeHentaiSlug = slug,
              group = ComicTagGroup.CHARACTER,
            )
          )
          added += 1
          if (added >= MAX_GENRE_OPTIONS) break
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        // Tags alone still serve the filter sheet.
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
      val parsed = fetchParsed(sourceKey)
      val pages =
        parsed.thumbnailUrls.mapIndexed { index, thumb ->
          ComicPageImage(
            index = index,
            imageUrl = fullPageUrl(thumb),
            thumbnailUrl = thumb,
          )
        }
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
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(comicMapFailure(e))
    }
  }

  private suspend fun fetchParsed(sourceKey: String): ParsedDetails {
    cached(detailsCache, sourceKey)?.let { return it }
    val html = okHttpClient.fetchComicHtml("$BASE/d/${comicEncode(sourceKey)}")
    val parsed = parseDetails(html, sourceKey)
    // fix266: shell details (no real title/pages) stay
    // uncached so a retry can reach the network.
    if (parsed.details.summary.title.isNotBlank() &&
        parsed.thumbnailUrls.isNotEmpty()) {
      putCache(detailsCache, sourceKey, parsed)
    }
    return parsed
  }

  private fun searchTerms(filters: ComicFilters): String {
    val parts = ArrayList<String>()
    filters.query.trim().takeIf { it.isNotBlank() }?.let { parts.add(it) }
    val language =
      when (filters.language) {
        ComicLanguage.JAPANESE -> "japanese"
        ComicLanguage.ENGLISH, null -> "english"
      }
    parts.add("language:$language")
    return parts.joinToString(" ")
  }

  private fun parseList(html: String): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    for (match in LIST_ITEM_REGEX.findAll(html)) {
      val id = match.groupValues[3]
      if (!seen.add(id)) continue
      val title = comicDecodeEntities(match.groupValues[5]).trim()
      if (title.isBlank()) continue
      items.add(
        ComicSummary(
          id = comicIdOf(kind, id),
          source = kind,
          sourceKey = id,
          title = title,
          coverUrl =
            comicDecodeEntities(match.groupValues[4]).trim()
              .takeIf { it.isNotBlank() },
          type = ComicType.MANGA,
          country = ComicCountry.JAPAN,
          status = ComicStatus.COMPLETED,
          pageCount = match.groupValues[2].toIntOrNull(),
        )
      )
    }
    return items
  }

  /**
   * Genre-route language filter: cards carry a flag class
   * (`flag-eng`); English keeps those, Japanese keeps the rest.
   * No filter (or the English default the merge already implies
   * elsewhere) keeps the page as fetched only when the user did
   * not pick a language — the default here is also English, so
   * null behaves as English for consistency with search.
   */
  private fun filterByLanguage(
    html: String,
    items: List<ComicSummary>,
    language: ComicLanguage?,
  ): List<ComicSummary> {
    val englishIds = HashSet<String>()
    for (match in LIST_ITEM_REGEX.findAll(html)) {
      if (match.groupValues[1] == "eng") englishIds.add(match.groupValues[3])
    }
    return when (language) {
      ComicLanguage.JAPANESE -> items.filter { it.sourceKey !in englishIds }
      ComicLanguage.ENGLISH, null -> items.filter { it.sourceKey in englishIds }
    }
  }

  /** Pagination links name the last page; more exist below it. */
  private fun hasNextPage(html: String, page: Int): Boolean {
    var last = page
    for (match in PAGE_LINK_REGEX.findAll(html)) {
      val number =
        match.groupValues[1].toIntOrNull()
          ?: match.groupValues[2].toIntOrNull()
          ?: continue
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
    val uploaded =
      comicFirstGroup(html, TIME_REGEX)?.let { parseIso(it) }

    var category = ""
    val genres = ArrayList<String>()
    // fix215: every labelled block becomes evidence, dimension
    // read from each link's href (tags/characters/parodies/…)
    // — before, only the Tags block was read, so a picked
    // character/parody/artist could never be proven here.
    val tagRefs = ArrayList<ComicTagRef>()
    var language: String? = null
    for (block in TAG_BLOCK_REGEX.findAll(html)) {
      val label = block.groupValues[1].trim().removeSuffix(":")
      val links =
        TAG_LINK_REGEX.findAll(block.groupValues[2])
          .map {
            comicDecodeEntities(it.groupValues[1]).trim() to
              comicDecodeEntities(it.groupValues[2]).trim()
          }
          .toList()
      for ((href, _) in links) {
        tagRefs.addAll(tagRefsOfHref(href))
      }
      when {
        label.equals("Categories", ignoreCase = true) ->
          category = links.firstOrNull()?.second.orEmpty()
        label.equals("Tags", ignoreCase = true) ->
          for ((href, name) in links) {
            when {
              "/language/" in href -> {
                if (language == null && name != "translated") language = name
              }
              "/tags/" in href -> genres.add(name)
            }
          }
      }
    }

    val thumbnails =
      THUMB_REGEX.findAll(html)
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
        coverUrl = cover,
        type = ComicType.MANGA,
        country = ComicCountry.JAPAN,
        status = ComicStatus.COMPLETED,
        genres = genres.distinct(),
        tagRefs = tagRefs.distinct(),
        tagRefsComplete = true,
        chapterCount = 1,
        pageCount = pageCount ?: thumbnails.size.takeIf { it > 0 },
        updatedAtEpochSec = uploaded,
      )
    val details =
      ComicDetails(
        summary = summary,
        // No synopsis/authors on this source (the artist rides in
        // the title); nothing is invented to fill the area.
        language = language,
        chapters =
          listOf(
            ComicChapter(
              id = GALLERY_CHAPTER_ID,
              number = 1.0,
              title = "",
              publishedAtEpochSec = uploaded,
              pageCount = summary.pageCount,
            )
          ),
      )
    return ParsedDetails(details = details, thumbnailUrls = thumbnails)
  }

  /**
   * fix215: evidence refs from one details link href
   * ("/tags/big-breasts-female", "/characters/…"): dimension
   * from the path segment, key = the slug raw plus the same
   * slug without a trailing -female/-male archive variant.
   * Unknown segments yield no ref rather than a guessed one.
   */
  private fun tagRefsOfHref(href: String): List<ComicTagRef> {
    val segments =
      href.substringBefore('?').split('/').filter { it.isNotBlank() }
    val dimensionIndex =
      segments.indexOfFirst { hrefDimensionOf(it) != null }
    if (dimensionIndex < 0 || dimensionIndex + 1 >= segments.size) {
      return emptyList()
    }
    val dimension = hrefDimensionOf(segments[dimensionIndex]) ?: return emptyList()
    val slug = segments[dimensionIndex + 1].trim().lowercase()
    if (slug.isBlank()) return emptyList()
    val refs = ArrayList<ComicTagRef>()
    refs.add(ComicTagRef(dimension, slug))
    val plain =
      slug.removeSuffix("-female").removeSuffix("-male")
    if (plain.isNotBlank() && plain != slug) {
      refs.add(ComicTagRef(dimension, plain))
    }
    return refs
  }

  private fun hrefDimensionOf(segment: String): String? =
    when (segment.trim().lowercase()) {
      "tag", "tags" -> "tag"
      "parody", "parodies" -> "parody"
      "character", "characters" -> "character"
      "artist", "artists" -> "artist"
      "group", "groups" -> "group"
      "category", "categories" -> "category"
      "language", "languages" -> "language"
      else -> null
    }

  /** "<N>t.jpg" thumbnail -> "<N>.jpg" full page (reader-verified). */
  private fun fullPageUrl(thumbnailUrl: String): String =
    FULL_PAGE_REGEX.replace(thumbnailUrl) { match ->
      "${match.groupValues[1]}.${match.groupValues[2]}"
    }

  /** "2026-12-07T06:01:50+00:00" -> epoch seconds. */
  private fun parseIso(value: String): Long? {
    val clean = value.trim()
    if (clean.length < 19) return null
    return try {
      val format =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(clean.substring(0, 19))?.time?.div(1000L)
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
    private const val BASE = "https://3hentai.net"
    private const val MAX_GENRE_OPTIONS = 160
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val LIST_ITEM_REGEX =
      Regex(
        "<div class=\"doujin\\s+flag flag-(\\w+)\">.*?" +
          "data-nb-imgs=\"(\\d+)\">.*?" +
          "<a href=\"https://3hentai\\.net/d/(\\d+)\" class=\"cover\">.*?" +
          "data-src=\"([^\"]+)\".*?" +
          "<div class=\"title\">([^<]+)</div>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val PAGE_LINK_REGEX =
      Regex(
        "class=\"page-link\" href=\"[^\"]*(?:page=(\\d+)|/(\\d+))\""
      )
    private val TAG_OPTION_REGEX =
      Regex(
        "<a class=\"name\" href=\"https://3hentai\\.net/tags/([^\"]+)\" " +
          "data-qty=\"[^\"]+\">\\s*([^<]+?)\\s*</a>"
      )
    private val CHARACTER_OPTION_REGEX =
      Regex(
        "<a class=\"name\" href=\"https://3hentai\\.net/characters/([^\"]+)\" " +
          "data-qty=\"[^\"]+\">\\s*([^<]+?)\\s*</a>"
      )
    private val H1_REGEX = Regex("<h1[^>]*>([^<]+)</h1>")
    private val COVER_REGEX =
      Regex("class=\"main-cover\"[^>]*>\\s*<img[^>]*data-src=\"([^\"]+)\"")
    private val PAGES_REGEX =
      Regex("Pages:\\s*<span class=\"field-light-text\">\\s*(\\d+)")
    private val TIME_REGEX =
      Regex("<time datetime=\"([^\"]+)\"")
    private val TAG_BLOCK_REGEX =
      Regex(
        "<span class=\"font-weight-bold\">([^<]+)</span>(.*?)" +
          "(?=<div class=\"tag-container|</div>\\s*</div>)",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val TAG_LINK_REGEX =
      Regex("<a class=\"name\" href=\"([^\"]+)\"[^>]*>\\s*([^<]+?)\\s*</a>")
    private val THUMB_REGEX =
      Regex("data-src=\"(https://s\\d+\\.3hentai\\.(?:net|xyz)/[^\"]+/\\d+t\\.(?:jpg|png|webp))\"")
    private val FULL_PAGE_REGEX =
      Regex("(\\d+)t\\.(jpg|png|webp)$")
  }
}
