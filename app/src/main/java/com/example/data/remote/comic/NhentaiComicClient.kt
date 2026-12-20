package com.example.data.remote.comic

import com.example.data.remote.adult.CHROME_USER_AGENT
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.fetchTextCancellable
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
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 1.0.71: nhentai via API v2 — keyless through the adult proxy
 * (the site itself is Cloudflare-challenged from datacenter
 * routes, the API is not; verified live in the source research).
 *
 * Everything goes through `/api/v2/search`, because that is the
 * endpoint whose sort really works (`/galleries?sort=` is ignored
 * server-side) and whose query language carries the filters:
 * `tag:"…"`, `language:…`, free text. The default language is
 * English — the raw newest feed is mostly Japanese/Chinese
 * galleries nobody here can read; the language filter overrides.
 *
 * Anonymous rate limits are low (roughly 8–15 req/min), so search
 * pages and details are cached in memory for a few minutes and a
 * 429 maps to the honest rate-limited failure, never a retry storm.
 * Images: covers/thumbs on t.nhentai.net, pages on i.nhentai.net,
 * both registered in AdultProxyHosts; Coil private cache only.
 */
class NhentaiComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.NHENTAI

  private data class Cached<T>(val value: T, val atMs: Long)

  private val searchCache = LinkedHashMap<String, Cached<ComicListPage>>()
  private val detailsCache = LinkedHashMap<String, Cached<ComicDetails>>()
  private var genreCache: Cached<List<ComicGenreOption>>? = null

  // fix203: background vocabulary completion (see genreOptions).
  private val vocabularyScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var vocabularyGrowthStarted = false

  override fun supports(filters: ComicFilters): Boolean {
    if (filters.type != null && filters.type != ComicType.MANGA) return false
    if (filters.country != null && filters.country != ComicCountry.JAPAN) return false
    // A gallery is a finished one-shot: ongoing/hiatus can never match.
    if (filters.status != null && filters.status != ComicStatus.COMPLETED) return false
    // 1.0.79: multi-genre AND — every picked option must carry
    // its nhentai name; buildQuery ANDs them all, each under
    // its own namespace (tag/parody/character/artist/group).
    if (filters.genres.any { it.nhentaiTagName.isNullOrBlank() }) return false
    return true
  }

  // fix215: expectation = the picked option's group namespace +
  // slugified nhentai name, exactly how parseDetails records the
  // gallery's own typed tags (tag/parody/character/artist/group/
  // category stay separate dimensions).
  override fun expectedTagRefs(
    genres: Collection<ComicGenreOption>,
  ): List<ComicTagRef>? {
    val refs = ArrayList<ComicTagRef>(genres.size)
    for (genre in genres) {
      val name =
        genre.nhentaiTagName?.takeIf { it.isNotBlank() } ?: return null
      val key = ComicVocabulary.slugify(name)
      if (key.isBlank()) return null
      refs.add(
        ComicTagRef(ComicVocabulary.namespaceOf(genre.group), key)
      )
    }
    return refs
  }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    val query = buildQuery(filters)
    val sort = if (filters.sort == ComicSort.POPULAR) "popular" else "date"
    val url =
      "$API_BASE/search?query=${encode(query)}&page=$page&sort=$sort"
    cached(searchCache, url)?.let { return NetworkResult.Success(it, fromCache = true) }
    return try {
      val root = JSONObject(fetch(url))
      val result = root.optJSONArray("result") ?: JSONArray()
      val items = ArrayList<ComicSummary>(result.length())
      for (i in 0 until result.length()) {
        result.optJSONObject(i)?.let { items.add(parseListItem(it)) }
      }
      val numPages = root.optInt("num_pages", page)
      val listPage = ComicListPage(items = items, hasMore = page < numPages)
      // fix266: an empty page (blocked shell) is never
      // cached, so the next attempt reaches the network.
      if (listPage.items.isNotEmpty()) {
        putCache(searchCache, url, listPage)
      }
      NetworkResult.Success(listPage)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.atMs < CACHE_TTL_MS }?.let {
      return NetworkResult.Success(it.value, fromCache = true)
    }
    return try {
      // The vocabulary of every dimension, most-used first (the
      // endpoint sorts by count, 120 a page): tags, parodies,
      // characters, artists and groups. The top pages answer
      // instantly; fix203 then completes every dimension in the
      // background at a rate-limit-safe pace (no artificial
      // top-120 cap), while live autocomplete stays the main
      // long-tail path. A failed dimension keeps the rest.
      val options = ArrayList<ComicGenreOption>()
      val dimensions =
        listOf(
          "tag" to ComicTagGroup.TAG,
          "parody" to ComicTagGroup.PARODY,
          "character" to ComicTagGroup.CHARACTER,
          "artist" to ComicTagGroup.ARTIST,
          "group" to ComicTagGroup.GROUP,
        )
      for ((type, group) in dimensions) {
        val pages = if (group == ComicTagGroup.TAG) 2 else 1
        for (page in 1..pages) {
          val result =
            try {
              JSONObject(fetch("$API_BASE/tags/$type?page=$page"))
                .optJSONArray("result") ?: JSONArray()
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              JSONArray()
            }
          for (i in 0 until result.length()) {
            val tag = result.optJSONObject(i) ?: continue
            val name = tag.optString("name").trim()
            if (name.isBlank()) continue
            options.add(
              ComicGenreOption(
                key = "nhentai:$type:$name",
                label = name,
                nhentaiTagId = tag.optInt("id").takeIf { it > 0 },
                nhentaiTagName = name,
                group = group,
                count = tag.optLong("count"),
              )
            )
          }
        }
      }
      if (options.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
      genreCache = Cached(options, System.currentTimeMillis())
      completeVocabularyInBackground(dimensions)
      NetworkResult.Success(options)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * fix203: page every dimension to its real end in the
   * background (artist 280 pages, group 213, ...), one
   * request every few seconds so the anonymous 15/min tag
   * rate limit is never approached. Grown options append to
   * the genre cache; a short/empty page ends a dimension.
   * Best-effort: failures just stop the growth, autocomplete
   * remains the main long-tail path either way.
   */
  private fun completeVocabularyInBackground(
    dimensions: List<Pair<String, ComicTagGroup>>,
  ) {
    if (vocabularyGrowthStarted) return
    vocabularyGrowthStarted = true
    vocabularyScope.launch {
      for ((type, group) in dimensions) {
        var page = if (group == ComicTagGroup.TAG) 3 else 2
        var fails = 0
        while (page < 1000) {
          delay(4_500L)
          val result =
            try {
              JSONObject(fetch("$API_BASE/tags/$type?page=$page"))
                .optJSONArray("result") ?: JSONArray()
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              if (++fails >= 3) break else continue
            }
          if (result.length() == 0) break
          val grown = ArrayList<ComicGenreOption>()
          for (i in 0 until result.length()) {
            val tag = result.optJSONObject(i) ?: continue
            val name = tag.optString("name").trim()
            if (name.isBlank()) continue
            grown.add(
              ComicGenreOption(
                key = "nhentai:$type:$name",
                label = name,
                nhentaiTagId = tag.optInt("id").takeIf { it > 0 },
                nhentaiTagName = name,
                group = group,
                count = tag.optLong("count"),
              )
            )
          }
          val cache = genreCache
          if (cache != null && grown.isNotEmpty()) {
            genreCache =
              Cached(cache.value + grown, cache.atMs)
          }
          if (result.length() < 120) break
          page++
        }
      }
    }
  }

  /**
   * Live autocomplete over every dimension (POST /tags/search,
   * public, prefix match). This is how a parody with a hundred
   * galleries — on no popular page — is found by typing its
   * name in the filter search.
   */
  override suspend fun suggestVocabulary(
    query: String,
  ): NetworkResult<List<ComicGenreOption>> {
    val trimmed = query.trim()
    if (trimmed.isBlank()) return NetworkResult.Success(emptyList())
    return try {
      val payload =
        JSONObject()
          .put("query", trimmed)
          .put("limit", 50)
          .toString()
      val request =
        Request.Builder()
          .url("$API_BASE/tags/search")
          .header("Accept", "application/json")
          .header("User-Agent", CHROME_USER_AGENT)
          .post(payload.toRequestBody("application/json".toMediaType()))
          .build()
      val body = okHttpClient.fetchTextCancellable(request)
      val array = JSONArray(body)
      val options = ArrayList<ComicGenreOption>(array.length())
      for (i in 0 until array.length()) {
        val tag = array.optJSONObject(i) ?: continue
        val name = tag.optString("name").trim()
        if (name.isBlank()) continue
        val group =
          when (tag.optString("type")) {
            "parody" -> ComicTagGroup.PARODY
            "character" -> ComicTagGroup.CHARACTER
            "artist" -> ComicTagGroup.ARTIST
            "group" -> ComicTagGroup.GROUP
            "category" -> ComicTagGroup.CATEGORY
            else -> ComicTagGroup.TAG
          }
        options.add(
          ComicGenreOption(
            key = "nhentai:${tag.optString("type")}:$name",
            label = name,
            nhentaiTagId = tag.optInt("id").takeIf { it > 0 },
            nhentaiTagName = name,
            group = group,
            count = tag.optLong("count"),
          )
        )
      }
      NetworkResult.Success(options)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  override suspend fun details(sourceKey: String): NetworkResult<ComicDetails> {
    cached(detailsCache, sourceKey)?.let {
      return NetworkResult.Success(it, fromCache = true)
    }
    return try {
      val details = parseDetails(JSONObject(fetch("$API_BASE/galleries/$sourceKey")), sourceKey)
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
      NetworkResult.Error(mapFailure(e))
    }
  }

  override suspend fun chapter(
    sourceKey: String,
    chapterId: String,
  ): NetworkResult<ComicChapterContent> {
    // A gallery is one chapter: the details payload carries the pages.
    return try {
      val root = JSONObject(fetch("$API_BASE/galleries/$sourceKey"))
      val pagesJson = root.optJSONArray("pages") ?: JSONArray()
      val pages = ArrayList<ComicPageImage>(pagesJson.length())
      for (i in 0 until pagesJson.length()) {
        val page = pagesJson.optJSONObject(i) ?: continue
        val path = page.optString("path").trim()
        if (path.isBlank()) continue
        pages.add(
          ComicPageImage(
            index = page.optInt("number", i + 1) - 1,
            imageUrl = imageUrl(PAGE_HOST, path),
            thumbnailUrl =
              page.optString("thumbnail").trim().takeIf { it.isNotBlank() }
                ?.let { imageUrl(THUMB_HOST, it) },
            width = page.optInt("width").takeIf { it > 0 },
            height = page.optInt("height").takeIf { it > 0 },
          )
        )
      }
      pages.sortBy { it.index }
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
      NetworkResult.Error(mapFailure(e))
    }
  }

  private fun buildQuery(filters: ComicFilters): String {
    val parts = ArrayList<String>()
    filters.query.trim().takeIf { it.isNotBlank() }?.let { parts.add(it) }
    for (genre in filters.genres) {
      genre.nhentaiTagName?.takeIf { it.isNotBlank() }?.let {
        val namespace = ComicVocabulary.namespaceOf(genre.group)
        parts.add("$namespace:\"$it\"")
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

  private fun parseListItem(obj: JSONObject): ComicSummary {
    val galleryId = obj.optLong("id").toString()
    val thumbnail = obj.optString("thumbnail").trim()
    return ComicSummary(
      id = comicIdOf(kind, galleryId),
      source = kind,
      sourceKey = galleryId,
      title =
        obj.optString("english_title").trim()
          .ifBlank { obj.optString("japanese_title").trim() },
      coverUrl = thumbnail.takeIf { it.isNotBlank() }?.let { imageUrl(THUMB_HOST, it) },
      type = ComicType.MANGA,
      country = ComicCountry.JAPAN,
      status = ComicStatus.COMPLETED,
      pageCount = obj.optInt("num_pages").takeIf { it > 0 },
      favorites = obj.optLong("num_favorites").takeIf { it > 0 },
      // fix234: the real upload date when the search payload
      // carries it (the details payload does); absent reads
      // as no date, never a guessed one.
      updatedAtEpochSec =
        obj.optLong("upload_date").takeIf { it > 0 },
    )
  }

  private fun parseDetails(root: JSONObject, sourceKey: String): ComicDetails {
    val title = root.optJSONObject("title")
    val pretty = title?.optString("pretty")?.trim().orEmpty()
    val english = title?.optString("english")?.trim().orEmpty()
    val japanese = title?.optString("japanese")?.trim().orEmpty()
    val coverPath = root.optJSONObject("cover")?.optString("path")?.trim().orEmpty()
    val thumbPath = root.optJSONObject("thumbnail")?.optString("path")?.trim().orEmpty()
    val tagsJson = root.optJSONArray("tags") ?: JSONArray()
    val genres = ArrayList<String>()
    val authors = ArrayList<String>()
    val parodies = ArrayList<String>()
    // fix215: every typed tag becomes evidence — character and
    // category included (they used to be dropped, so a picked
    // character/category could never be proven on this source).
    val tagRefs = ArrayList<ComicTagRef>()
    var language: String? = null
    for (i in 0 until tagsJson.length()) {
      val tag = tagsJson.optJSONObject(i) ?: continue
      val name = tag.optString("name").trim()
      if (name.isBlank()) continue
      val type = tag.optString("type").trim().lowercase()
      val refKey = ComicVocabulary.slugify(name)
      if (type.isNotBlank() && refKey.isNotBlank()) {
        tagRefs.add(ComicTagRef(type, refKey))
      }
      when (tag.optString("type")) {
        "tag" -> genres.add(name)
        "artist", "group" -> authors.add(name)
        "parody" -> parodies.add(name)
        "language" -> if (language == null && name != "translated") language = name
      }
    }
    val pageCount = root.optInt("num_pages").takeIf { it > 0 }
    val summary =
      ComicSummary(
        id = comicIdOf(kind, sourceKey),
        source = kind,
        sourceKey = sourceKey,
        title = pretty.ifBlank { english }.ifBlank { japanese },
        coverUrl =
          coverPath.takeIf { it.isNotBlank() }?.let { imageUrl(THUMB_HOST, it) }
            ?: thumbPath.takeIf { it.isNotBlank() }?.let { imageUrl(THUMB_HOST, it) },
        type = ComicType.MANGA,
        country = ComicCountry.JAPAN,
        status = ComicStatus.COMPLETED,
        genres = genres,
        chapterCount = 1,
        pageCount = pageCount,
        favorites = root.optLong("num_favorites").takeIf { it > 0 },
        updatedAtEpochSec = root.optLong("upload_date").takeIf { it > 0 },
        tagRefs = tagRefs.distinct(),
        tagRefsComplete = true,
      )
    return ComicDetails(
      summary = summary,
      alternateTitle = japanese.takeIf { it.isNotBlank() && it != summary.title },
      // No synopsis on this source; the parody line is the honest
      // closest thing and is labelled by the UI as the synopsis area
      // only when present.
      synopsis = parodies.takeIf { it.isNotEmpty() }?.joinToString(", "),
      authors = authors.distinct(),
      language = language,
      chapters =
        listOf(
          ComicChapter(
            id = GALLERY_CHAPTER_ID,
            number = 1.0,
            title = "",
            publishedAtEpochSec = summary.updatedAtEpochSec,
            pageCount = pageCount,
          )
        ),
    )
  }

  private suspend fun fetch(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    return okHttpClient.fetchTextCancellable(request)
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

  private fun mapFailure(e: Exception): NetworkFailure =
    when (e) {
      is HttpStatusException ->
        when (e.code) {
          404 -> NetworkFailure.NotFound(e)
          429 -> NetworkFailure.RateLimited(cause = e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is UnknownHostException -> NetworkFailure.NoInternet(e)
      is SocketTimeoutException -> NetworkFailure.Timeout(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }

  private fun encode(value: String): String =
    URLEncoder.encode(value, Charsets.UTF_8.name())

  private fun imageUrl(host: String, path: String): String =
    if (path.startsWith("http")) path else "https://$host/${path.trimStart('/')}"

  companion object {
    const val GALLERY_CHAPTER_ID = "gallery"
    private const val API_BASE = "https://nhentai.net/api/v2"
    private const val THUMB_HOST = "t.nhentai.net"
    private const val PAGE_HOST = "i.nhentai.net"
    private const val CACHE_TTL_MS = 5L * 60L * 1000L
    private const val CACHE_MAX_ENTRIES = 24
  }
}
