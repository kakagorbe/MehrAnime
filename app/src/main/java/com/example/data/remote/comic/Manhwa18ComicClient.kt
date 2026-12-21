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
import com.example.domain.model.ComicType
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * 1.0.71: manhwa18.net — Laravel + Inertia. Every page embeds its
 * structured data as JSON in the `data-page` attribute, so list,
 * search, details, chapters and page images all parse without
 * HTML scraping (verified live in the source research).
 *
 * Routes used:
 * - browse: `/genre/adult?page=…` — the catalogue is mixed
 *   (ordinary manhwa beside adult titles, 1.0.77 leak), so the
 *   default feed is the site's own adult genre, newest first
 * - genre browse: `/genre/<slug>?page=…`, client-filtered to
 *   items whose genre slugs carry an adult marker (the genre
 *   route items embed their genre slugs; live-verified)
 * - text search (fix267): `/tim-kiem?q=` — its items may
 *   carry no genres, so every candidate is adult-proven from
 *   its embedded genres or, when absent, its details genres
 *   before it can show; unproven items never serve
 * - details: `/manga/<slug>` (manga + chapters, newest first)
 * - chapter: `/manga/<slug>/<chapter-slug>` (chapterImages +
 *   prev/next chapter URLs)
 *
 * Genre + text query + status cannot combine server-side, so when
 * a genre is picked the genre route is fetched and the query /
 * status are applied to the returned page client-side — honest
 * filtering, at worst a sparser page. Popular sort is likewise a
 * client-side views sort of the fetched page (the server has no
 * sort parameter). Page images live on min.manhwa18.net and
 * cdn.pornwa.us; both hosts are registered in AdultProxyHosts.
 */
class Manhwa18ComicClient(
  private val okHttpClient: OkHttpClient,
) : ComicSourceClient {

  override val kind: ComicSourceKind = ComicSourceKind.MANHWA18

  private var genreCache: Pair<List<ComicGenreOption>, Long>? = null

  override fun supports(filters: ComicFilters): Boolean {
    // fix267: typed search runs /tim-kiem with adult proof.
    if (filters.type != null && filters.type != ComicType.MANHWA) return false
    if (filters.country != null && filters.country != ComicCountry.KOREA) return false
    if (filters.language != null && filters.language != ComicLanguage.ENGLISH) return false
    // 1.0.79: multi-genre AND — every picked genre must carry
    // a slug; search() fetches the first genre route and keeps
    // only items whose embedded genre slugs carry them all.
    if (filters.genres.any { it.manhwaSlug.isNullOrBlank() }) return false
    return true
  }

  override suspend fun search(
    filters: ComicFilters,
    page: Int,
  ): NetworkResult<ComicListPage> {
    return try {
      // Always the genre route: the picked genre, or the site's
      // adult genre for plain browse. Items embed genre slugs
      // here, so non-adult catalogue items are filtered out.
      val pickedSlugs =
        filters.genres.mapNotNull { it.manhwaSlug?.takeIf { s -> s.isNotBlank() } }
      val query = filters.query.trim()
      // fix267: a typed query goes to the site's own search
      // route; plain browse/genre keeps the genre route.
      val url = if (query.isNotBlank()) {
        "$BASE/tim-kiem?q=${encode(query)}&page=$page"
      } else {
        val genreSlug = pickedSlugs.firstOrNull() ?: "adult"
        "$BASE/genre/${encode(genreSlug)}?page=$page"
      }
      val props = fetchProps(url)
      val paginate = props.optJSONObject("paginate") ?: props.optJSONObject("mangas")
      val data = paginate?.optJSONArray("data") ?: JSONArray()
      var items = ArrayList<ComicSummary>(data.length())
      for (i in 0 until data.length()) {
        val obj = data.optJSONObject(i) ?: continue
        val slugs = genreSlugsOf(obj)
        if (slugs.isNotEmpty()) {
          if (!isAdultItem(obj)) continue
          if (!slugs.containsAll(pickedSlugs)) continue
          items.add(parseListItem(obj))
        } else if (query.isNotBlank()) {
          // No embedded genres on the search route: prove
          // adult + picked genres from the details payload.
          val slug = obj.optString("slug").trim()
          if (slug.isBlank()) continue
          val proven = runCatching {
            val manga = fetchProps("$BASE/manga/${encode(slug)}")
              .optJSONObject("manga")
            val detailSlugs = manga?.let { genreSlugsOf(it) }.orEmpty()
            detailSlugs.any { it in ADULT_GENRE_SLUGS } &&
              detailSlugs.containsAll(pickedSlugs)
          }.getOrDefault(false)
          if (proven) items.add(parseListItem(obj))
        }
      }
      if (filters.status != null) {
        items = ArrayList(items.filter { it.status == filters.status })
      }
      if (filters.sort == ComicSort.POPULAR) {
        items = ArrayList(items.sortedByDescending { it.views ?: 0L })
      }
      val lastPage = paginate?.optInt("last_page", page) ?: page
      NetworkResult.Success(ComicListPage(items = items, hasMore = page < lastPage))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  override suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>> {
    genreCache?.takeIf { System.currentTimeMillis() - it.second < GENRE_CACHE_TTL_MS }?.let {
      return NetworkResult.Success(it.first, fromCache = true)
    }
    return try {
      // The search page props carry the full genre vocabulary.
      val props = fetchProps("$BASE/tim-kiem?q=")
      val genres = props.optJSONArray("genres") ?: JSONArray()
      val options = ArrayList<ComicGenreOption>(genres.length())
      for (i in 0 until genres.length()) {
        val genre = genres.optJSONObject(i) ?: continue
        val name = genre.optString("name").trim()
        val slug = genre.optString("slug").trim()
        if (name.isBlank() || slug.isBlank()) continue
        options.add(
          ComicGenreOption(
            key = "manhwa18:$slug",
            label = name,
            manhwaSlug = slug,
          )
        )
      }
      // fix266: empty vocabulary is never cached.
      if (options.isNotEmpty()) {
        genreCache = options to System.currentTimeMillis()
      }
      NetworkResult.Success(options)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  override suspend fun details(sourceKey: String): NetworkResult<ComicDetails> {
    return try {
      val props = fetchProps("$BASE/manga/${encode(sourceKey)}")
      val manga = props.optJSONObject("manga")
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val chaptersJson = props.optJSONArray("chapters") ?: JSONArray()
      val chapters = ArrayList<ComicChapter>(chaptersJson.length())
      for (i in 0 until chaptersJson.length()) {
        val chapter = chaptersJson.optJSONObject(i) ?: continue
        val slug = chapter.optString("slug").trim()
        if (slug.isBlank()) continue
        val name = chapter.optString("name").trim()
        chapters.add(
          ComicChapter(
            id = slug,
            number = parseChapterNumber(name, chapter.optInt("order")),
            title = name,
            publishedAtEpochSec = parseIsoDate(chapter.optString("created_at")),
          )
        )
      }
      // Server sends newest first; details are oldest first, always.
      chapters.sortBy { it.number }
      val summary = parseListItem(manga).copy(chapterCount = chapters.size)
      NetworkResult.Success(
        ComicDetails(
          summary = summary,
          alternateTitle =
            manga.optString("other_name").trim()
              .takeIf { it.isNotBlank() && it != summary.title },
          synopsis = stripHtml(manga.optString("pilot")).takeIf { it.isNotBlank() },
          artists = namesOf(manga.optJSONArray("artists")),
          language = "english",
          chapters = chapters,
        )
      )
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
    return try {
      val props = fetchProps("$BASE/manga/${encode(sourceKey)}/${encode(chapterId)}")
      val images = props.optJSONArray("chapterImages") ?: JSONArray()
      val pages = ArrayList<ComicPageImage>(images.length())
      for (i in 0 until images.length()) {
        val image = images.optJSONObject(i) ?: continue
        val src = image.optString("src").trim()
        if (src.isBlank()) continue
        pages.add(
          ComicPageImage(
            index = pages.size,
            imageUrl = src,
            width = image.optInt("source_width").takeIf { it > 0 },
            height = image.optInt("source_height").takeIf { it > 0 },
          )
        )
      }
      if (pages.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val chapterName = props.optString("chapterName").trim()
      NetworkResult.Success(
        ComicChapterContent(
          comicId = comicIdOf(kind, sourceKey),
          chapter =
            ComicChapter(
              id = chapterId,
              number = parseChapterNumber(chapterName, 0),
              title = chapterName,
              pageCount = pages.size,
            ),
          pages = pages,
          previousChapterId = chapterSlugOf(props.optString("prevChapterUrl")),
          nextChapterId = chapterSlugOf(props.optString("nextChapterUrl")),
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * Adult check on the genre route's embedded genre slugs. The
   * marker set separates adult from ordinary catalogue items
   * cleanly in live samples (ordinary action manhwa carries
   * none of these slugs).
   */
  private fun isAdultItem(obj: JSONObject): Boolean =
    genreSlugsOf(obj).any { it in ADULT_GENRE_SLUGS }

  /** The genre slugs embedded in one genre-route item. */
  private fun genreSlugsOf(obj: JSONObject): Set<String> {
    val genres = obj.optJSONArray("genres") ?: return emptySet()
    val slugs = HashSet<String>()
    for (i in 0 until genres.length()) {
      val slug = genres.optJSONObject(i)?.optString("slug")?.trim().orEmpty()
      if (slug.isNotBlank()) slugs.add(slug)
    }
    return slugs
  }

  private fun parseListItem(obj: JSONObject): ComicSummary {
    val slug = obj.optString("slug").trim()
    val genres = namesOf(obj.optJSONArray("genres"))
    val tags = namesOf(obj.optJSONArray("tags"))
    return ComicSummary(
      id = comicIdOf(kind, slug),
      source = kind,
      sourceKey = slug,
      title = obj.optString("name").trim(),
      coverUrl =
        obj.optString("cover_url").trim().takeIf { it.isNotBlank() }
          ?: obj.optString("thumb_url").trim().takeIf { it.isNotBlank() },
      type = ComicType.MANHWA,
      country = ComicCountry.KOREA,
      status = statusOf(obj.optInt("status_id", -1)),
      genres = (genres + tags).distinct(),
      rating = obj.optDouble("rating_average").takeIf { it > 0.0 },
      views = obj.optLong("view").takeIf { it > 0 },
      favorites = obj.optLong("favorite_count").takeIf { it > 0 },
      updatedAtEpochSec = parseIsoDate(obj.optString("updated_at")),
    )
  }

  /** status_id: 0 ongoing, 1 hiatus, 2 completed (live-verified). */
  private fun statusOf(statusId: Int): ComicStatus =
    when (statusId) {
      0 -> ComicStatus.ONGOING
      1 -> ComicStatus.HIATUS
      2 -> ComicStatus.COMPLETED
      else -> ComicStatus.UNKNOWN
    }

  private fun namesOf(array: JSONArray?): List<String> {
    if (array == null) return emptyList()
    val names = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
      val name = array.optJSONObject(i)?.optString("name")?.trim().orEmpty()
      if (name.isNotBlank()) names.add(name)
    }
    return names
  }

  private fun parseChapterNumber(name: String, order: Int): Double {
    val digits = StringBuilder()
    var seenDot = false
    for (ch in name) {
      when {
        ch.isDigit() -> digits.append(ch)
        ch == '.' && digits.isNotEmpty() && !seenDot -> {
          digits.append(ch)
          seenDot = true
        }
        digits.isNotEmpty() -> break
      }
    }
    return digits.toString().toDoubleOrNull() ?: order.toDouble()
  }

  private fun chapterSlugOf(url: String?): String? {
    val clean = url?.trim().orEmpty()
    if (clean.isBlank() || clean == "null") return null
    return clean.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
  }

  private fun parseIsoDate(value: String?): Long? {
    val clean = value?.trim().orEmpty()
    if (clean.length < 19) return null
    return try {
      val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
      format.timeZone = TimeZone.getTimeZone("UTC")
      format.parse(clean.substring(0, 19))?.time?.div(1000L)
    } catch (_: Exception) {
      null
    }
  }

  private fun stripHtml(html: String?): String {
    val raw = html?.trim().orEmpty()
    if (raw.isBlank()) return ""
    val out = StringBuilder()
    var inTag = false
    for (ch in raw) {
      when {
        ch == '<' -> inTag = true
        ch == '>' -> inTag = false
        !inTag -> out.append(ch)
      }
    }
    return decodeEntities(out.toString()).trim()
  }

  /** Fetches an Inertia page and returns its props object. */
  private suspend fun fetchProps(url: String): JSONObject {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html")
        .header("User-Agent", CHROME_USER_AGENT)
        .build()
    val html = okHttpClient.fetchTextCancellable(request)
    val marker = "data-page=\""
    val start = html.indexOf(marker)
    if (start < 0) throw IllegalStateException("Inertia payload missing")
    val valueStart = start + marker.length
    val valueEnd = html.indexOf('"', valueStart)
    if (valueEnd < 0) throw IllegalStateException("Inertia payload truncated")
    val json = decodeEntities(html.substring(valueStart, valueEnd))
    return JSONObject(json).optJSONObject("props") ?: JSONObject()
  }

  private fun decodeEntities(value: String): String =
    value
      .replace("&quot;", "\"")
      .replace("&#039;", "'")
      .replace("&apos;", "'")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&amp;", "&")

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
    URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

  companion object {
    private const val BASE = "https://manhwa18.net"

    private val ADULT_GENRE_SLUGS =
      setOf(
        "adult",
        "explicit-sex",
        "sexual-content",
        "nudity",
        "uncensored",
        "uncensored-anime",
        "ecchi",
        "smut",
        "hentai",
        "borderline-h",
        "mature",
        "fetish",
        "yaoi",
        "yuri",
        "bl-uncensored",
        "m18scan",
      )
    private const val GENRE_CACHE_TTL_MS = 30L * 60L * 1000L
  }
}
