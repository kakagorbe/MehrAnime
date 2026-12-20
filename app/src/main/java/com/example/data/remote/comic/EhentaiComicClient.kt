package com.example.data.remote.comic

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
import com.example.data.remote.common.NetworkResult
import com.example.domain.model.ComicType
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient

/**
 * 1.0.72: e-hentai.org — the second-biggest doujin/manga archive,
 * plus the Western category that makes the COMIC type and WESTERN
 * country filters real. HTML only (no public API for anonymous
 * readers); every pattern below was live-verified through the
 * adult proxy in this round's probe.
 *
 * Routes used:
 * - list/search: `/?f_cats=<mask>&f_search=<terms>` — f_cats is a
 *   DISABLE mask (bit set = category hidden): Doujinshi 2, Manga
 *   4, Western 512, so comics-only is 1023-518=505. Only comic
 *   categories are ever requested; the non-comic categories
 *   never enter the section.
 * - pagination is a cursor (`?next=<last gid>`), not page
 *   numbers, so cursors are cached per query as the repository
 *   walks pages 1, 2, 3… in order.
 * - popular: `/popular` (one page, no search) — offered only for
 *   plain browsing; a query/genre popular search is honestly not
 *   served by this source instead of faking the sort.
 * - details: `/g/<gid>/<token>/`; the source key is "gid-token".
 * - reading: the details page carries every page's showpage hash;
 *   each showpage `/s/<hash>/<gid>-<page>` resolves one signed
 *   hath.network image URL. Resolving is parallel-capped and the
 *   chapter is cached briefly because the URLs are signed.
 *
 * Default language is English, like nhentai: the raw feed is
 * mostly Japanese/Chinese. Covers live on ehgt.org, pages on
 * random *.hath.network subdomains — both registered in
 * AdultProxyHosts. Coil private cache only, as everywhere adult.
 */
class EhentaiComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.EHENTAI

  private data class Cached<T>(val value: T, val atMs: Long)

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ComicDetails>>()
  private val chapterCache = LinkedHashMap<String, Cached<ComicChapterContent>>()

  /** query signature -> (page number -> next-cursor gid). */
  private val cursors = HashMap<String, MutableMap<Int, String>>()

  override fun supports(filters: ComicFilters): Boolean {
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
    // Western galleries are the COMIC type; doujinshi/manga are
    // Japanese. The crossed combinations can never match here.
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
    if (filters.type == ComicType.COMIC &&
      filters.language == ComicLanguage.JAPANESE
    ) {
      return false
    }
    if (filters.status != null && filters.status != ComicStatus.COMPLETED) {
      return false
    }
    // 1.0.79: multi-genre AND — every picked genre must carry
    // an e-hentai tag; searchTerms ANDs them all.
    if (filters.genres.any { it.ehentaiTag.isNullOrBlank() }) {
      return false
    }
    // /popular takes no query: popular + text/genre is not served.
    if (filters.sort == ComicSort.POPULAR &&
      (filters.query.isNotBlank() || filters.genres.isNotEmpty())
    ) {
      return false
    }
    return true
  }

  // fix215: expectation = the ehentaiTag namespace + exact name
  // (slugified on both sides), so female:X and male:X stay
  // different refs and a parody never matches a same-named tag.
  override fun expectedTagRefs(
    genres: Collection<ComicGenreOption>,
  ): List<ComicTagRef>? {
    val refs = ArrayList<ComicTagRef>(genres.size)
    for (genre in genres) {
      val tag =
        genre.ehentaiTag?.takeIf { it.isNotBlank() } ?: return null
      val namespace = tag.substringBefore(':', "female").trim().lowercase()
      val key = ComicVocabulary.slugify(tag.substringAfter(':', tag))
      if (namespace.isBlank() || key.isBlank()) return null
      refs.add(ComicTagRef(namespace, key))
    }
    return refs
  }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    return try {
      if (filters.sort == ComicSort.POPULAR) {
        return popular(filters, page)
      }
      val signature = searchSignature(filters)
      val cursor =
        if (page <= 1) {
          null
        } else {
          cursors[signature]?.get(page)
            ?: return NetworkResult.Success(
              ComicListPage(items = emptyList(), hasMore = false)
            )
        }
      val url = buildString {
        append(BASE)
        append("/?f_cats=")
        append(categoryMask(filters))
        append("&f_search=")
        append(comicEncode(searchTerms(filters)))
        if (cursor != null) {
          append("&next=")
          append(cursor)
        }
      }
      cached(searchCache, url)?.let {
        return NetworkResult.Success(it, fromCache = true)
      }
      val html = okHttpClient.fetchComicHtml(url)
      val items = parseList(html)
      val next = NEXT_REGEX.find(html)?.groupValues?.getOrNull(1)
      if (next != null) {
        cursors.getOrPut(signature) { HashMap() }[page + 1] = next
      }
      val listPage = ComicListPage(items = items, hasMore = next != null)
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

  /** /popular: one unpaginated page, filtered client-side. */
  private suspend fun popular(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    if (page > 1) {
      return NetworkResult.Success(ComicListPage(items = emptyList(), hasMore = false))
    }
    val url = "$BASE/popular"
    cached(searchCache, url)?.let { cachedPage ->
      return NetworkResult.Success(
        ComicListPage(
          items = filterPopular(cachedPage.items, filters),
          hasMore = false,
        ),
        fromCache = true,
      )
    }
    val html = okHttpClient.fetchComicHtml(url)
    val all = parseList(html)
    if (all.isNotEmpty()) {
      putCache(searchCache, url, ComicListPage(items = all, hasMore = false))
    }
    return NetworkResult.Success(
      ComicListPage(items = filterPopular(all, filters), hasMore = false)
    )
  }

  private fun filterPopular(
    items: List<ComicSummary>,
    filters: ComicFilters,
  ): List<ComicSummary> =
    items.filter { item ->
      (filters.type == null || item.type == filters.type) &&
        (filters.country == null || item.country == filters.country)
    }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    // No anonymous tag index exists on this source, so the
    // vocabulary is the curated set of its most-used namespaced
    // tags (the same static-vocabulary pattern the sex-video
    // genres use). Picking one searches `namespace:"tag"` live.
    return NetworkResult.Success(GENRE_VOCABULARY)
  }

  override suspend fun details(sourceKey: String): NetworkResult<ComicDetails> {
    cached(detailsCache, sourceKey)?.let {
      return NetworkResult.Success(it, fromCache = true)
    }
    val (gid, token) = splitKey(sourceKey)
      ?: return NetworkResult.Error(
        com.example.data.remote.common.NetworkFailure.NotFound()
      )
    return try {
      val html = okHttpClient.fetchComicHtml("$BASE/g/$gid/$token/")
      val details = parseDetails(html, sourceKey)
      // fix266: shell details (no real title/pages) stay
      // uncached so a retry can reach the network.
      if (details.summary.title.isNotBlank() &&
        (details.summary.pageCount ?: 0) > 0) {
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
    cached(chapterCache, sourceKey)?.let {
      return NetworkResult.Success(it, fromCache = true)
    }
    val (gid, token) = splitKey(sourceKey)
      ?: return NetworkResult.Error(
        com.example.data.remote.common.NetworkFailure.NotFound()
      )
    return try {
      // Collect every showpage hash: the details page carries the
      // first thumbnail page; big galleries paginate with ?p=N.
      val hashes = LinkedHashMap<Int, String>()
      var thumbPage = 0
      while (thumbPage < MAX_THUMB_PAGES) {
        val url =
          if (thumbPage == 0) "$BASE/g/$gid/$token/"
          else "$BASE/g/$gid/$token/?p=$thumbPage"
        val html = okHttpClient.fetchComicHtml(url)
        var added = 0
        for (match in SHOWPAGE_REGEX.findAll(html)) {
          val pageNumber = match.groupValues[2].toIntOrNull() ?: continue
          if (hashes.put(pageNumber, match.groupValues[1]) == null) added++
        }
        val length =
          LENGTH_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (added == 0 || (length != null && hashes.size >= length)) break
        thumbPage++
      }
      if (hashes.isEmpty()) {
        return NetworkResult.Error(
          com.example.data.remote.common.NetworkFailure.NotFound()
        )
      }
      // Resolve signed image URLs, a few showpages at a time; one
      // retry each, then the page is skipped (index keeps its
      // real page number, so progress stays honest).
      val ordered = hashes.entries.sortedBy { it.key }
      val pages = ArrayList<ComicPageImage>(ordered.size)
      for (chunk in ordered.chunked(SHOWPAGE_PARALLELISM)) {
        val resolved =
          coroutineScope {
            chunk.map { (pageNumber, hash) ->
              async { pageNumber to resolveShowpage(gid, pageNumber, hash) }
            }.map { it.await() }
          }
        for ((pageNumber, image) in resolved) {
          if (image != null) pages.add(image.copy(index = pageNumber - 1))
        }
      }
      if (pages.isEmpty()) {
        return NetworkResult.Error(
          com.example.data.remote.common.NetworkFailure.Unknown()
        )
      }
      pages.sortBy { it.index }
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

  /** One showpage -> its signed image; null after one retry. */
  private suspend fun resolveShowpage(
    gid: String,
    pageNumber: Int,
    hash: String,
  ): ComicPageImage? {
    repeat(2) {
      try {
        val html = okHttpClient.fetchComicHtml("$BASE/s/$hash/$gid-$pageNumber")
        val img = IMG_REGEX.find(html) ?: return null
        val src = comicDecodeEntities(img.groupValues[1]).trim()
        if (src.isBlank()) return null
        val style = img.groupValues.getOrNull(2).orEmpty()
        return ComicPageImage(
          index = pageNumber - 1,
          imageUrl = src,
          width =
            WIDTH_REGEX.find(style)?.groupValues?.getOrNull(1)?.toIntOrNull(),
          height =
            HEIGHT_REGEX.find(style)?.groupValues?.getOrNull(1)?.toIntOrNull(),
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        // fall through to the single retry
      }
    }
    return null
  }

  private fun searchSignature(filters: ComicFilters): String =
    listOf(
      categoryMask(filters).toString(),
      searchTerms(filters),
    ).joinToString("|")

  /** f_cats disable-mask for the categories the filters allow. */
  private fun categoryMask(filters: ComicFilters): Int {
    val allowed =
      when {
        filters.type == ComicType.COMIC ||
          filters.country == ComicCountry.WESTERN -> CAT_WESTERN
        filters.type == ComicType.MANGA ||
          filters.country == ComicCountry.JAPAN -> CAT_DOUJINSHI or CAT_MANGA
        else -> CAT_DOUJINSHI or CAT_MANGA or CAT_WESTERN
      }
    return ALL_CATEGORIES xor allowed
  }

  private fun searchTerms(filters: ComicFilters): String {
    val parts = ArrayList<String>()
    filters.query.trim().takeIf { it.isNotBlank() }?.let { parts.add(it) }
    for (genre in filters.genres) {
      genre.ehentaiTag?.takeIf { it.isNotBlank() }?.let { tag ->
        val namespace = tag.substringBefore(':', "female")
        val name = tag.substringAfter(':', tag)
        parts.add(
          if (' ' in name) "$namespace:\"$name\"" else "$namespace:$name"
        )
      }
    }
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
    for (row in html.split("<tr>")) {
      if ("gl3c" !in row) continue
      val link = GALLERY_LINK_REGEX.find(row) ?: continue
      val gid = link.groupValues[1]
      val token = link.groupValues[2]
      if (!seen.add(gid)) continue
      val category =
        comicFirstGroup(row, CATEGORY_REGEX)?.trim().orEmpty()
      // Comic categories only (1.0.77): /popular is unfiltered
      // server-side and mixes Misc/Cosplay/Image Set/Artist CG
      // (and potentially Non-H) rows into the adults comic row.
      if (COMIC_CATEGORIES.none { it.equals(category, ignoreCase = true) }) {
        continue
      }
      val western = category.equals("Western", ignoreCase = true)
      val title = comicFirstGroup(row, TITLE_REGEX).orEmpty()
      if (title.isBlank()) continue
      val cover =
        COVER_REGEX.find(row)?.let { match ->
          comicDecodeEntities(
            match.groupValues[1].ifBlank { match.groupValues[2] }
          ).trim()
        }?.takeIf { it.isNotBlank() }
      // fix215: card chips carry the full namespaced tag in
      // their title ("female:big breasts"); the shown genres
      // keep dropping the namespace as before, but the evidence
      // refs keep it. Chips are partial evidence (complete =
      // false): presence of every expected ref proves the AND,
      // absence is unknown and the details page decides.
      val chipTags =
        TAG_CHIP_REGEX.findAll(row)
          .map { comicDecodeEntities(it.groupValues[1]).trim() }
          .filter { it.isNotBlank() }
          .distinct()
          .toList()
      val genres =
        chipTags
          .map { it.substringAfter(':') }
          .filter { it.isNotBlank() }
          .distinct()
      val tagRefs =
        chipTags.mapNotNull { chip ->
          if (':' !in chip) {
            null
          } else {
            val namespace =
              chip.substringBefore(':').trim().lowercase()
            val key =
              ComicVocabulary.slugify(chip.substringAfter(':'))
            if (namespace.isBlank() || key.isBlank()) {
              null
            } else {
              ComicTagRef(namespace, key)
            }
          }
        }
      items.add(
        ComicSummary(
          id = comicIdOf(kind, "$gid-$token"),
          source = kind,
          sourceKey = "$gid-$token",
          title = title,
          coverUrl = cover,
          type = if (western) ComicType.COMIC else ComicType.MANGA,
          country = if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
          status = ComicStatus.COMPLETED,
          genres = genres,
          tagRefs = tagRefs,
          tagRefsComplete = false,
          pageCount =
            PAGES_REGEX.find(row)?.groupValues?.getOrNull(1)?.toIntOrNull(),
          updatedAtEpochSec =
            comicFirstGroup(row, POSTED_REGEX)?.let { parsePosted(it) },
        )
      )
    }
    return items
  }

  private fun parseDetails(html: String, sourceKey: String): ComicDetails {
    val englishTitle = comicFirstGroup(html, GN_REGEX).orEmpty()
    val japaneseTitle = comicFirstGroup(html, GJ_REGEX).orEmpty()
    val category = comicFirstGroup(html, DETAILS_CATEGORY_REGEX).orEmpty()
    val western = category.equals("Western", ignoreCase = true)
    val cover =
      comicFirstGroup(html, DETAILS_COVER_REGEX)?.takeIf { it.isNotBlank() }
    val pageCount =
      LENGTH_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
    val favorites =
      FAVORITED_REGEX.find(html)?.groupValues?.getOrNull(1)
        ?.replace(",", "")?.toLongOrNull()
    val rating =
      RATING_REGEX.find(html)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    val posted =
      comicFirstGroup(html, DETAILS_POSTED_REGEX)?.let { parsePosted(it) }

    val genres = ArrayList<String>()
    val authors = ArrayList<String>()
    val parodies = ArrayList<String>()
    // fix215: every namespace row becomes evidence with its
    // namespace intact — character included (it used to be
    // dropped, so a picked character could never be proven).
    val tagRefs = ArrayList<ComicTagRef>()
    var language: String? = null
    for (row in TAG_ROW_REGEX.findAll(html)) {
      val namespace = row.groupValues[1].trim().removeSuffix(":")
      val names =
        TAG_LINK_REGEX.findAll(row.groupValues[2])
          .map { comicDecodeEntities(it.groupValues[1]).trim() }
          .filter { it.isNotBlank() }
          .toList()
      val dimension = namespace.trim().lowercase()
      if (dimension.isNotBlank()) {
        for (name in names) {
          val key = ComicVocabulary.slugify(name)
          if (key.isNotBlank()) {
            tagRefs.add(ComicTagRef(dimension, key))
          }
        }
      }
      when (namespace) {
        "artist", "group" -> authors.addAll(names)
        "parody" -> parodies.addAll(names)
        "language" ->
          if (language == null) {
            language = names.firstOrNull { it != "translated" }
          }
        "character" -> Unit // cast, not a genre
        else -> genres.addAll(names)
      }
    }

    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = englishTitle.ifBlank { japaneseTitle },
        coverUrl = cover,
        type = if (western) ComicType.COMIC else ComicType.MANGA,
        country = if (western) ComicCountry.WESTERN else ComicCountry.JAPAN,
        status = ComicStatus.COMPLETED,
        genres = genres.distinct(),
        tagRefs = tagRefs.distinct(),
        tagRefsComplete = true,
        chapterCount = 1,
        pageCount = pageCount,
        rating = rating,
        favorites = favorites,
        updatedAtEpochSec = posted,
      )
    return ComicDetails(
      summary = summary,
      alternateTitle =
        japaneseTitle.takeIf { it.isNotBlank() && it != summary.title },
      // No synopsis on this source; the parody line is the honest
      // closest thing, as on nhentai.
      synopsis = parodies.takeIf { it.isNotEmpty() }?.joinToString(", "),
      authors = authors.distinct(),
      language = language,
      chapters =
        listOf(
          ComicChapter(
            id = GALLERY_CHAPTER_ID,
            number = 1.0,
            title = "",
            publishedAtEpochSec = posted,
            pageCount = pageCount,
          )
        ),
    )
  }

  private fun splitKey(sourceKey: String): Pair<String, String>? {
    val gid = sourceKey.substringBefore('-')
    val token = sourceKey.substringAfter('-', "")
    if (gid.isBlank() || token.isBlank() || !gid.all { it.isDigit() }) {
      return null
    }
    return gid to token
  }

  /** "2026-12-07 04:11" (UTC on the site) -> epoch seconds. */
  private fun parsePosted(value: String): Long? {
    val clean = value.trim()
    if (clean.length < 16) return null
    return try {
      val format =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(clean.substring(0, 16))?.time?.div(1000L)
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
    private const val BASE = "https://e-hentai.org"
    private val COMIC_CATEGORIES = setOf("Doujinshi", "Manga", "Western")
    private const val CAT_DOUJINSHI = 2
    private const val CAT_MANGA = 4
    private const val CAT_WESTERN = 512
    private const val ALL_CATEGORIES = 1023
    private const val MAX_THUMB_PAGES = 25
    private const val SHOWPAGE_PARALLELISM = 6
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24

    private val GALLERY_LINK_REGEX =
      Regex("href=\"https://e-hentai\\.org/g/(\\d+)/(\\w+)/\"")
    private val TITLE_REGEX =
      Regex("<div class=\"glink\">([^<]+)</div>")
    private val CATEGORY_REGEX =
      Regex("<div class=\"cn ct\\w+\"[^>]*>([^<]+)</div>")
    private val COVER_REGEX =
      Regex(
        "<img[^>]*(?:data-src=\"([^\"]+)\"|src=\"(https://ehgt\\.org/[^\"]+)\")"
      )
    private val PAGES_REGEX = Regex("(\\d+) pages")
    private val POSTED_REGEX =
      Regex("id=\"posted_\\d+\">([^<]+)</div>")
    private val TAG_CHIP_REGEX =
      Regex("<div class=\"gt\" title=\"([^\"]+)\"")
    private val NEXT_REGEX =
      Regex("id=\"unext\" href=\"[^\"]*next=(\\d+)\"")
    private val GN_REGEX = Regex("<h1 id=\"gn\">([^<]+)</h1>")
    private val GJ_REGEX = Regex("<h1 id=\"gj\">([^<]+)</h1>")
    private val DETAILS_CATEGORY_REGEX =
      Regex("id=\"gdc\"><div class=\"cs[^\"]*\"[^>]*>([^<]+)</div>")
    private val DETAILS_COVER_REGEX =
      Regex("id=\"gd1\"><div[^>]*url\\(([^)]+)\\)")
    private val LENGTH_REGEX =
      Regex("Length:</td><td class=\"gdt2\">(\\d+) pages")
    private val FAVORITED_REGEX =
      Regex("Favorited:</td><td class=\"gdt2\"[^>]*>([\\d,]+) times")
    private val DETAILS_POSTED_REGEX =
      Regex("Posted:</td><td class=\"gdt2\">([^<]+)</td>")
    private val RATING_REGEX = Regex("Average: ([0-9.]+)")
    private val TAG_ROW_REGEX =
      Regex(
        "<td class=\"tc\">([^<]+)</td><td>(.*?)</td>",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val TAG_LINK_REGEX =
      Regex("<a id=\"ta_[^\"]+\"[^>]*>([^<]+)</a>")
    private val SHOWPAGE_REGEX =
      Regex("/s/([0-9a-f]+)/\\d+-(\\d+)")
    private val IMG_REGEX =
      Regex("<img id=\"img\" src=\"([^\"]+)\" style=\"([^\"]*)\"")
    private val WIDTH_REGEX = Regex("width:(\\d+)px")
    private val HEIGHT_REGEX = Regex("height:(\\d+)px")

    /**
     * Curated most-used namespaced tags. Labels are the plain tag
     * name so the repository merge can line them up with the other
     * sources' vocabularies.
     */
    private val GENRE_VOCABULARY: List<ComicGenreOption> =
      listOf(
        "female:big breasts",
        "female:sole female",
        "female:group",
        "female:stockings",
        "female:schoolgirl uniform",
        "female:maid",
        "female:swimsuit",
        "female:lingerie",
        "female:glasses",
        "female:twintails",
        "female:kemonomimi",
        "female:milf",
        "female:incest",
        "female:anal",
        "female:creampie",
        "female:fellatio",
        "female:paizuri",
        "female:ahegao",
        "female:dark skin",
        "female:tanlines",
        "female:pregnant",
        "female:impregnation",
        "female:mind break",
        "female:mind control",
        "female:rape",
        "female:tentacles",
        "female:monster girl",
        "female:demon girl",
        "female:elf",
        "female:angel",
        "female:witch",
        "female:nurse",
        "female:teacher",
        "female:childhood friend",
        "female:big ass",
        "female:small breasts",
        "female:flat chest",
        "female:lolicon",
        "female:shotacon",
        "female:yuri",
        "female:futanari",
        // 1.0.81: full color / uncensored exist only under
        // other: — the female: forms return No hits (verified
        // live), and the merge kept the dead first key.
        "male:sole male",
        "male:big penis",
        "male:dark skin",
        "male:glasses",
        "male:shota",
        "male:yaoi",
        "other:full color",
        "other:uncensored",
        "other:webtoon",
        "other:variant set",
      ).map { tag ->
        ComicGenreOption(
          key = "ehentai:$tag",
          label = tag.substringAfter(':'),
          ehentaiTag = tag,
        )
      }
  }
}
