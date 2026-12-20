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
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicSummary
import com.example.domain.model.ComicType
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

/**
 * 1.0.73: shared base for the four nhentai-catalogue mirrors
 * (imhentai.to, nhentai.to, nhentai.xxx, hentaiera.com). They run
 * the same gallery software family — `/tag/<slug>/`,
 * `/category/<cat>/`, `/language/<lang>/` browse routes with
 * `?page=N` pagination and one gallery per details page — but
 * each skins its cards and info blocks differently, so parsing
 * stays in the subclasses and routing/filtering lives here.
 *
 * Filter honesty, same as the other comic clients: one route
 * expresses one dimension (genre, western category, language,
 * popular, free-text search); whatever the chosen route cannot
 * express is filtered client-side on the fetched page, and a
 * combination no route can serve at all (popular sort on a
 * mirror whose sort parameter is ignored — live-verified) makes
 * [supports] return false instead of faking the order.
 *
 * Default browse is the English language route, like the other
 * doujin sources. Images ride the adult-proxy route via the
 * shared streaming client; Coil private cache only.
 */
abstract class NhentaiCloneClient(
  protected val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  protected abstract val base: String

  /** Search query parameter name ("q" or "key", per mirror). */
  protected abstract val searchParam: String

  /** Language-route slug that means English on this mirror. */
  protected abstract val englishSlug: String

  /** True only where a popular order really exists (probed). */
  protected abstract val popularSupported: Boolean

  /** True where popular can combine with free-text search. */
  protected abstract val popularWithQuery: Boolean

  /** Popular-tags route, or null where the mirror has none. */
  protected abstract val genreVocabUrl: String?

  protected abstract fun genreSlugOf(filters: ComicFilters): String?

  protected abstract fun genreOption(slug: String, label: String): ComicGenreOption

  /** One list card plus its language slug when the card carries it. */
  protected class Card(
    val summary: ComicSummary,
    val language: String?,
    /** False when the card has no category marker (nhentai.to). */
    val categoryKnown: Boolean = true,
  )

  protected abstract fun parseCards(html: String): List<Card>

  /** Parsed details: payload + page-image URL derivation data. */
  protected class ParsedDetails(
    val details: ComicDetails,
    /** URL prefix before "<page>.<ext>", e.g. ".../galleries/123/". */
    val pageBaseUrl: String,
    val pageCount: Int,
    val thumbExt: String,
    val fullExt: String,
  )

  protected abstract fun parseDetails(html: String, sourceKey: String): ParsedDetails

  protected abstract fun detailsUrl(sourceKey: String): String

  private data class Cached<T>(val value: T, val atMs: Long)

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ParsedDetails>>()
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
    if (filters.genres.isNotEmpty() && genreSlugOf(filters).isNullOrBlank()) {
      return false
    }
    if (filters.sort == ComicSort.POPULAR) {
      // Popular exists only as its own route/search order; it
      // cannot combine with a genre browse on these mirrors.
      if (!popularSupported || filters.genres.isNotEmpty()) return false
      if (!popularWithQuery && filters.query.isNotBlank()) return false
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
      val cards = parseCards(html)
      val items = applyLeftovers(cards, filters)
      val listPage =
        ComicListPage(
          items = items,
          hasMore = cards.isNotEmpty() && hasNextPage(html, page, cards.size),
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
      // A slugified genre that does not exist on this mirror
      // answers 404; that is an empty contribution, not an error
      // for the whole merged page.
      if (filters.genres.isNotEmpty() &&
        comicMapFailure(e) is NetworkFailure.NotFound
      ) {
        NetworkResult.Success(ComicListPage(items = emptyList(), hasMore = false))
      } else {
        NetworkResult.Error(comicMapFailure(e))
      }
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    val vocabUrl = genreVocabUrl
      // No popular-tags page on this mirror: return no vocabulary
      // of our own. The repository merge slugifies labels from
      // the other sources into this mirror's tag slugs.
      ?: return NetworkResult.Success(emptyList())
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < GENRE_CACHE_TTL_MS }
      ?.let { return NetworkResult.Success(it.value, fromCache = true) }
    return try {
      val html = okHttpClient.fetchComicHtml(vocabUrl)
      val options = parseGenreVocab(html)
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

  /** Default vocab parse: /tag/<slug>/ links with a name span. */
  protected open fun parseGenreVocab(html: String): List<ComicGenreOption> {
    val options = ArrayList<ComicGenreOption>()
    val seen = HashSet<String>()
    for (match in VOCAB_REGEX.findAll(html)) {
      val slug = match.groupValues[1].trim()
      val label = comicDecodeEntities(match.groupValues[2]).trim()
      if (slug.isBlank() || label.isBlank() || !seen.add(slug)) continue
      options.add(genreOption(slug, label))
      if (options.size >= MAX_GENRE_OPTIONS) break
    }
    return options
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
      if (parsed.pageCount <= 0 || parsed.pageBaseUrl.isBlank()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val pages =
        (1..parsed.pageCount).map { number ->
          ComicPageImage(
            index = number - 1,
            imageUrl = "${parsed.pageBaseUrl}$number.${parsed.fullExt}",
            thumbnailUrl = "${parsed.pageBaseUrl}${number}t.${parsed.thumbExt}",
          )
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
    val html = okHttpClient.fetchComicHtml(detailsUrl(sourceKey))
    val parsed = parseDetails(html, sourceKey)
    // fix266: shell details (no real title/pages) stay
    // uncached so a retry can reach the network.
    if (parsed.details.summary.title.isNotBlank() && parsed.pageCount > 0) {
      putCache(detailsCache, sourceKey, parsed)
    }
    return parsed
  }

  /**
   * Route choice, most specific dimension first. Popular and
   * free-text search are subclass hooks because their URL shapes
   * differ; browse routes are shared.
   */
  protected open fun searchUrl(filters: ComicFilters, page: Int): String {
    val genreSlug = genreSlugOf(filters)?.takeIf { it.isNotBlank() }
    val western =
      filters.type == ComicType.COMIC || filters.country == ComicCountry.WESTERN
    val genreSegment =
      filters.genres.firstOrNull()
        ?.let { ComicVocabulary.namespaceOf(it.group) } ?: "tag"
    return when {
      genreSlug != null ->
        paged("$base/$genreSegment/${comicEncode(genreSlug)}/", page)
      filters.sort == ComicSort.POPULAR -> popularUrl(filters, page)
      filters.query.isNotBlank() ->
        "$base/search/?$searchParam=${comicEncode(filters.query.trim())}" +
          if (page > 1) "&page=$page" else ""
      western -> paged("$base/category/western/", page)
      else -> paged("$base/language/${languageSlug(filters.language)}/", page)
    }
  }

  /** Popular-order URL; only called when [popularSupported]. */
  protected open fun popularUrl(filters: ComicFilters, page: Int): String =
    paged("$base/language/${languageSlug(filters.language)}/", page)

  protected fun languageSlug(language: ComicLanguage?): String =
    when (language) {
      ComicLanguage.JAPANESE -> "japanese"
      ComicLanguage.ENGLISH, null -> englishSlug
    }

  protected fun paged(route: String, page: Int): String =
    if (page <= 1) route else "$route?page=$page"

  /**
   * Client-side leftovers the chosen route cannot express: text
   * on a browse route, and type/country/language whenever the
   * route was not already that dimension. Language is only
   * filtered when the card itself carries it — cards without a
   * language marker are kept rather than guessed away, except
   * on the default language route which needs no filtering.
   */
  private fun applyLeftovers(
    cards: List<Card>,
    filters: ComicFilters,
  ): List<ComicSummary> {
    var result = cards
    val genreRoute = genreSlugOf(filters)?.isNotBlank() == true
    if (genreRoute && filters.query.isNotBlank()) {
      val query = filters.query.trim()
      result = result.filter { it.summary.title.contains(query, ignoreCase = true) }
    }
    if (filters.type != null) {
      result = result.filter {
        !it.categoryKnown || it.summary.type == filters.type
      }
    }
    if (filters.country != null) {
      result = result.filter {
        !it.categoryKnown || it.summary.country == filters.country
      }
    }
    val languageRoute =
      !genreRoute && filters.query.isBlank() &&
        filters.sort != ComicSort.POPULAR &&
        filters.type != ComicType.COMIC &&
        filters.country != ComicCountry.WESTERN
    if (!languageRoute) {
      val wanted =
        when (filters.language) {
          ComicLanguage.JAPANESE -> setOf("japanese")
          ComicLanguage.ENGLISH -> setOf("english", "translated")
          null -> null
        }
      if (wanted != null) {
        result = result.filter { card ->
          val lang = card.language?.lowercase()
          lang == null || lang in wanted
        }
      }
    }
    return result.map { it.summary }
  }

  /** Pagination links name the last page; more exist below it. */
  protected fun hasNextPage(html: String, page: Int, cardCount: Int): Boolean {
    var last = page
    for (match in PAGE_LINK_REGEX.findAll(html)) {
      val number = match.groupValues[1].toIntOrNull() ?: continue
      if (number > last) last = number
    }
    if (last > page) return true
    // No pagination block (some search pages): a full page of
    // cards implies another page may exist; an empty or short
    // page ends the scroll. The next fetch returning no cards
    // also ends it (see search()).
    return cardCount >= FULL_PAGE_CARDS
  }

  /** Category slug -> (type, country); western is the comic side. */
  protected fun typeCountryOf(category: String): Pair<ComicType, ComicCountry> =
    if (category.equals("western", ignoreCase = true)) {
      ComicType.COMIC to ComicCountry.WESTERN
    } else {
      ComicType.MANGA to ComicCountry.JAPAN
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
    private const val MAX_GENRE_OPTIONS = 160
    private const val FULL_PAGE_CARDS = 20
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val PAGE_LINK_REGEX = Regex("[?&]page=(\\d+)")
    private val VOCAB_REGEX =
      Regex(
        "href=\"/tag/([^\"/]+)/\"[^>]*>\\s*" +
          "<span class=\"tag_name\">([^<]+)</span>"
      )
  }
}
