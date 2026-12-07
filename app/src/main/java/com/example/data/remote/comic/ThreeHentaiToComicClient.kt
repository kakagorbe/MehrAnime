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
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

/**
 * 1.0.74: 3hentai.to — a 3hentai-family doujin archive (NOT the
 * classic nhentai markup, so the NhentaiCloneClient base does
 * not fit), HTML only, no API, live-verified through the adult
 * proxy in this round's probe.
 *
 * Routes: newest `/kai?page=N` (24/page; page 1 also carries a
 * five-card popular strip, deduplicated by id), popular
 * `/popular?page=N` (real most-liked order), genre
 * `/tag/<slug>?page=N` and language `/language/english|japanese`
 * (both take a real `sort=popular`), text search
 * `/search/?q=` with `&page=N` / `&sort=popular` (search has no
 * total count, only a Next link; an empty result is a 200 with
 * zero cards), details `/d/<id>/` with labelled tag/artist/
 * language/category fields and every page thumbnail in the same
 * HTML, genre vocabulary `/tags/?sort=popular` (300 entries).
 * Page images live on 3-hentai.xyz under a media id that is NOT
 * the gallery id, so URLs are read from the HTML, never built
 * from the gallery id: thumbnail `<media>/<n>t.webp`, full page
 * `<media>/<n>.webp`.
 *
 * Honest mapping: cards carry only numeric tag ids, so a card
 * cannot be blacklist-checked by name — the vocabulary and the
 * genre filter refuse blacklisted tags, and a details page
 * carrying one answers NotFound (see ComicHtml). Type/country
 * read MANGA/JAPAN from the catalogue; a western category on
 * the details page maps to COMIC/WESTERN there. No status
 * exists, so summaries stay UNKNOWN and a chosen status filter
 * excludes this source. Query+language and genre+language are
 * not served (no probed route honours both) rather than faked.
 */
class ThreeHentaiToComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.THREEHENTAI_TO

  private data class Cached<T>(val value: T, val atMs: Long)

  private data class ParsedDetails(
    val details: ComicDetails,
    val pages: List<ComicPageImage>,
  )

  /** Blacklisted details answer NotFound, never a payload. */
  private class BlacklistedException : Exception()

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()
  private var genreCache: Cached<List<ComicGenreOption>>? = null

  override fun supports(filters: ComicFilters): Boolean {
    // 1.0.81: multi-genre AND is native via the search route's
    // tag:"..." terms (verified live: 25/25 cards carry both
    // tag ids, a nonsense tag empties the result).
    if (filters.type != null && filters.type != ComicType.MANGA) {
      return false
    }
    if (filters.country != null && filters.country != ComicCountry.JAPAN) {
      return false
    }
    if (filters.status != null) return false
    if (filters.genres.any { it.threeHentaiToSlug.isNullOrBlank() }) {
      return false
    }
    if (filters.genres.any { comicTagBlacklisted(it.threeHentaiToSlug.orEmpty()) }) {
      return false
    }
    // No probed route honours a language together with a text
    // query or a genre; the language route stands alone.
    if (filters.language != null &&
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
          hasMore = items.isNotEmpty() && hasNextPage(html, page),
        )
      putCache(searchCache, url, listPage)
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
    val genreSlugs =
      filters.genres.mapNotNull {
        it.threeHentaiToSlug?.takeIf { slug -> slug.isNotBlank() }
      }
    // 1.0.81: several genres go through the tag:"..." AND search;
    // a single genre keeps its tag archive (slugify 404 = empty).
    if (genreSlugs.size > 1) {
      val terms =
        genreSlugs.map { slug -> "tag:\"${slug.replace('-', ' ')}\"" }
          .toMutableList()
      if (filters.query.isNotBlank()) terms.add(filters.query.trim())
      val params = ArrayList<String>()
      params.add("q=${comicEncode(terms.joinToString(" "))}")
      if (filters.sort == ComicSort.POPULAR) params.add("sort=popular")
      if (page > 1) params.add("page=$page")
      return "$BASE/search/?" + params.joinToString("&")
    }
    val genreSlug = genreSlugs.firstOrNull()
    val popular = filters.sort == ComicSort.POPULAR
    val params = ArrayList<String>()
    if (popular && genreSlug != null) params.add("sort=popular")
    if (popular && genreSlug == null && filters.query.isBlank() &&
      filters.language != null
    ) {
      params.add("sort=popular")
    }
    if (page > 1) params.add("page=$page")
    val queryString =
      if (params.isEmpty()) "" else "?" + params.joinToString("&")
    return when {
      genreSlug != null ->
        "$BASE/tag/${comicEncode(genreSlug)}$queryString"
      filters.query.isNotBlank() -> {
        val searchParams = ArrayList<String>()
        searchParams.add("q=${comicEncode(filters.query.trim())}")
        if (popular) searchParams.add("sort=popular")
        if (page > 1) searchParams.add("page=$page")
        "$BASE/search/?" + searchParams.joinToString("&")
      }
      filters.language != null -> {
        val language =
          when (filters.language) {
            ComicLanguage.JAPANESE -> "japanese"
            ComicLanguage.ENGLISH -> "english"
          }
        "$BASE/language/$language$queryString"
      }
      popular -> "$BASE/popular$queryString"
      else -> "$BASE/kai$queryString"
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      // /tags/?sort=popular: the 300 most-used tags with labels.
      // Blacklisted tags never become filter chips.
      val html = okHttpClient.fetchComicHtml("$BASE/tags/?sort=popular")
      val options =
        FILTER_ELEM_REGEX.findAll(html)
          .filter { it.groupValues[1] == "tag" }
          .map { it.groupValues[2] to comicDecodeEntities(it.groupValues[4]).trim() }
          .distinctBy { it.first }
          .filter { (slug, label) ->
            slug.isNotBlank() && label.isNotBlank() &&
              !comicTagBlacklisted(slug) && !comicTagBlacklisted(label)
          }
          .map { (slug, label) ->
            ComicGenreOption(
              key = "3hentai-to:$slug",
              label = label,
              threeHentaiToSlug = slug,
            )
          }
          .toList()
      genreCache = Cached(options, System.currentTimeMillis())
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
      if (parsed.pages.isEmpty()) {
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
              pageCount = parsed.pages.size,
            ),
          pages = parsed.pages,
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
    val html = okHttpClient.fetchComicHtml("$BASE/d/$sourceKey/")
    val parsed = parseDetails(html, sourceKey)
    putCache(detailsCache, sourceKey, parsed)
    return parsed
  }

  /**
   * Cards are `doujin` blocks with numeric data-tags (no names,
   * so no card-level blacklist test exists here), a cover thumb
   * on the image host and a language flag on the title. The
   * /kai page-1 popular strip repeats in the newest list, so
   * ids are deduplicated within the page.
   */
  private fun parseCards(html: String): List<ComicSummary> {
    val items = ArrayList<ComicSummary>()
    val seen = HashSet<String>()
    for (match in CARD_REGEX.findAll(html)) {
      val sourceKey = match.groupValues[2]
      if (!seen.add(sourceKey)) continue
      val title = comicDecodeEntities(match.groupValues[6]).trim()
      if (title.isBlank()) continue
      items.add(
        ComicSummary(
          id = comicIdOf(kind, sourceKey),
          source = kind,
          sourceKey = sourceKey,
          title = title,
          coverUrl =
            comicDecodeEntities(match.groupValues[3]).trim()
              .takeIf { it.isNotBlank() },
          type = ComicType.MANGA,
          country = ComicCountry.JAPAN,
          status = ComicStatus.UNKNOWN,
        )
      )
    }
    return items
  }

  private fun parseDetails(html: String, sourceKey: String): ParsedDetails {
    // The labelled fields are the only filter-elem blocks on the
    // page (related cards use the doujin card markup).
    val fields =
      FILTER_ELEM_REGEX.findAll(html)
        .map {
          Triple(
            it.groupValues[1],
            it.groupValues[2],
            comicDecodeEntities(it.groupValues[4]).trim(),
          )
        }
        .toList()
    val tagSlugs =
      fields.filter { it.first == "tag" }.map { it.second }.distinct()
    val tagLabels =
      fields.filter { it.first == "tag" }.map { it.third }.distinct()
    if (tagSlugs.any { comicTagBlacklisted(it) } ||
      tagLabels.any { comicTagBlacklisted(it) }) {
      throw BlacklistedException()
    }
    val title =
      comicFirstGroup(html, H1_REGEX)?.let { comicStripHtml(it) }.orEmpty()
    val cover = comicFirstGroup(html, OG_IMAGE_REGEX)
    val artists =
      fields.filter { it.first == "artist" || it.first == "group" }
        .map { it.third }.filter { it.isNotBlank() }.distinct()
    val languages =
      fields.filter { it.first == "language" }.map { it.second }.distinct()
    val category =
      fields.firstOrNull { it.first == "category" }?.second
    val western = category.equals("western", ignoreCase = true)
    val pageCount = comicFirstGroup(html, PAGES_REGEX)?.toIntOrNull()
    val uploaded =
      comicFirstGroup(html, UPLOADED_REGEX)?.let { parseDate(it) }
    val favorites =
      comicFirstGroup(html, FAVORITES_REGEX)?.toLongOrNull()
    val pages = parsePages(html, cover, pageCount)
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = title,
        coverUrl = cover ?: pages.firstOrNull()?.thumbnailUrl,
        type = if (western) ComicType.COMIC else ComicType.MANGA,
        country =
          if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
        status = ComicStatus.UNKNOWN,
        genres = tagLabels,
        chapterCount = 1,
        pageCount = pageCount ?: pages.size.takeIf { it > 0 },
        favorites = favorites,
        updatedAtEpochSec = uploaded,
      )
    val details =
      ComicDetails(
        summary = summary,
        artists = artists,
        language = languages.firstOrNull { it != "translated" }
          ?: languages.firstOrNull(),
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
    return ParsedDetails(details = details, pages = pages)
  }

  /**
   * Every page thumbnail is in the details HTML:
   * `<media>/<n>t.webp`; the full page drops the `t`. When the
   * thumbnails are absent, the media id from the og:image cover
   * plus the page count rebuilds the same URLs.
   */
  private fun parsePages(
    html: String,
    cover: String?,
    pageCount: Int?,
  ): List<ComicPageImage> {
    val thumbs =
      THUMB_REGEX.findAll(html)
        .map {
          it.groupValues[2].toIntOrNull() to
            comicDecodeEntities(it.groupValues[1]).trim()
        }
        .filter { (number, url) -> number != null && url.isNotBlank() }
        .distinctBy { it.second }
        .sortedBy { it.first }
        .toList()
    if (thumbs.isNotEmpty()) {
      return thumbs.mapIndexed { index, (_, thumbUrl) ->
        ComicPageImage(
          index = index,
          imageUrl = thumbUrl.replace(THUMB_SUFFIX_REGEX, ".webp"),
          thumbnailUrl = thumbUrl,
        )
      }
    }
    val mediaId =
      cover?.let { COVER_MEDIA_REGEX.find(it)?.groupValues?.getOrNull(1) }
    if (mediaId.isNullOrBlank() || pageCount == null || pageCount <= 0) {
      return emptyList()
    }
    return (1..pageCount).map { number ->
      ComicPageImage(
        index = number - 1,
        imageUrl = "https://3-hentai.xyz/$mediaId/$number.webp",
        thumbnailUrl = "https://3-hentai.xyz/$mediaId/${number}t.webp",
      )
    }
  }

  /** Pager/Next links name later pages; more exist below the max. */
  private fun hasNextPage(html: String, page: Int): Boolean {
    var last = page
    for (match in PAGE_LINK_REGEX.findAll(html)) {
      val number = match.groupValues[1].toIntOrNull() ?: continue
      if (number > last) last = number
    }
    return page < last
  }

  /** "2026-12-06T07:47:37+00:00" -> epoch seconds. */
  private fun parseDate(value: String): Long? {
    return try {
      val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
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
    private const val BASE = "https://3hentai.to"
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val CARD_REGEX =
      Regex(
        "<div class=\"doujin\" data-tags=\"([\\d ]*)\">\\s*" +
          "<a href=\"/d/(\\d+)/\" class=\"cover\"[^>]*>\\s*" +
          "<img[^>]*data-src=\"([^\"]+)\"[^>]*alt=\"([^\"]*)\"" +
          "[^>]*/>\\s*<div class=\"title flag flag-(\\w+)\">" +
          "([^<]+)</div>"
      )
    private val FILTER_ELEM_REGEX =
      Regex(
        "<span class=\"filter-elem\"><a class=\"name\" " +
          "href=\"/(tag|artist|character|parody|group|language|" +
          "category)/([^\"/]+)/\" data-qty=\"([^\"]*)\">" +
          "([^<]+)</a>"
      )
    private val H1_REGEX =
      Regex("<h1[^>]*>([\\s\\S]{0,600}?)</h1>")
    private val OG_IMAGE_REGEX =
      Regex("property=\"og:image\" content=\"([^\"]+)\"")
    private val PAGES_REGEX =
      Regex("Pages: <span class=\"field-light-text\">(\\d+)</span>")
    private val UPLOADED_REGEX =
      Regex(
        "Uploaded: <span class=\"field-light-text\">" +
          "<time datetime=\"([^\"]+)\""
      )
    private val FAVORITES_REGEX =
      Regex("Add to favorites <span class=\"nobold\">\\((\\d+)\\)")
    private val THUMB_REGEX =
      Regex(
        "data-src=\"(https://3-hentai\\.xyz/\\d+/(\\d+)t\\.webp)\""
      )
    private val THUMB_SUFFIX_REGEX = Regex("t\\.webp$")
    private val COVER_MEDIA_REGEX =
      Regex("https://3-hentai\\.xyz/(\\d+)/cover\\.webp")
    private val PAGE_LINK_REGEX = Regex("[?&](?:amp;)?page=(\\d+)")
  }
}
