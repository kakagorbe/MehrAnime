package com.example.data.remote.streaming

import android.text.Html
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.SourceHostRegistry
import com.example.data.remote.common.fetchTextCancellable
import com.example.data.remote.common.replacePrefix
import com.example.data.remote.common.safeNetworkCall
import com.example.domain.model.Anime
import com.example.domain.model.AnimeCharacter
import com.example.domain.model.AnimeFormat
import com.example.domain.model.AnimeStatus
import com.example.domain.model.Episode
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * animex.pro (https://animex.pro) app API client — verified live 2026-12-01.
 *
 * The site's own app plugin (`animex-app-api`) exposes an open REST API:
 * no auth, no API key, no client-side signing, no nonce. Search -> item
 * (download groups) -> episode file URLs. Amin verified on his phone
 * (mobile data, no VPN, 2026-12-01) that a sample .mkv file URL downloads
 * — the file hosts are reachable from Iranian IPs.
 *
 * Caveats (from the live investigation):
 * - Download-only, no streaming endpoint: files are direct .mkv (x265)
 *   links, played progressively by ExoPlayer (it handles mkv + embedded
 *   subtitles) or downloaded first. Prefer 720p for playback.
 * - Episode `season` is always null: season grouping is derived from the
 *   download group title (e.g. «دانلود فصل اول»); groups without a season
 *   word (e.g. «قسمت 1 تا 250») fall back to their 1-based group order.
 * - Episode numbers are global across groups for long series (Shippuuden
 *   group 2 holds episodes 251-500), but per-season for multi-season
 *   titles (Ben 10 has episodes 1-13 in every season), so a requested
 *   season must narrow the groups first.
 * - Quality sources can miss episodes (Shippuuden 720p group 1 has 249 of
 *   250): the preferred quality is 720p, with per-episode fallback to
 *   another quality.
 * - Sub/dub flags: trust per-episode `sub_type` ("soft" = Persian soft-sub,
 *   "dub" = Persian dub) and the file name. Do NOT trust `is_dubbed`
 *   (false even for dubbed titles) and do NOT trust group notes saying
 *   «زیرنویس چسبیده» (the files are [SS] soft-sub mkv).
 * - Links carry no token/expiry (unlike Filmjoo's 6 h signed URLs), so
 *   they are cacheable; the in-memory cache below uses a 30-minute TTL.
 * - Only free, unlocked sources are used (`access == "free"`,
 *   `locked == false`).
 *
 * 1.0.2: dub removed — entries whose `sub_type` is "dub" (or whose file
 * name / group note evidences dub) are dropped while parsing, so only
 * Persian-subtitled entries ever reach the caller. The `is_dubbed` field
 * is no longer kept on the model.
 *
 * 1.0.4: cancellable network — [fetchText] now uses enqueue + call.cancel(),
 * so a stuck request is actually interrupted when the caller times out
 * (the old blocking execute() had no suspension point, so the 45 s resolve
 * cap could never fire mid-request).
 *
 * 1.0.9: home feed — the site's `/wp-json/app/v1/home` endpoint
 * (verified live 2026-12-02) returns curated sections (featured,
 * latest_episodes, popular_week, by_type) with the same item shape as
 * search results. [fetchHome] is the Home fallback when AniList is
 * unreachable from the user's network: its items map to domain [Anime]
 * with negative ids (see [AnimexHomeItem.toDomainAnime]) so they can
 * never collide with AniList ids, and [fetchItemDetails] rebuilds the
 * details page for one such id. Only the three sections above are used;
 * the other home keys (spotlight, schedule) are not read.
 */
data class AnimexSearchResult(
  val id: Int,
  val title: String,
  val titleFa: String,
  val poster: String?,
  val year: Int?,
  val subStatus: String?,
  val episodesAired: Int?,
  val seasons: Int?,
)

/**
 * 1.0.9: one item of the `/wp-json/app/v1/home` feed (or of
 * `/wp-json/app/v1/items/{id}`). Same fields as a search result, plus
 * the home-only ones ([malRate], [episodesTotal], [airingStatus],
 * [backdrop], [synopsis], [latestEpisode]). `airing_status` is either
 * the Persian "در حال پخش" or empty (verified live 2026-12-02);
 * `episodes_total` is absent from list responses and only sometimes
 * present on the single-item response.
 */
data class AnimexHomeItem(
  val id: Int,
  val type: String,
  val slug: String?,
  val title: String,
  val titleFa: String,
  val poster: String?,
  val year: Int?,
  val genres: List<String>,
  val malRate: Double?,
  val episodesAired: Int?,
  val episodesTotal: Int?,
  val seasons: Int?,
  val airingStatus: String,
  val subStatus: String?,
  val backdrop: String?,
  val synopsis: String?,
  val latestEpisode: Int?,
  /** 1.0.15: producing country (Persian name) from the WP `country` term — null on app-API items, which never carry one. */
  val country: String? = null,
)

/** 1.0.9: the three home sections the fallback uses (see [AnimexApiClient.fetchHome]). */
data class AnimexHome(
  val featured: List<AnimexHomeItem>,
  val latestEpisodes: List<AnimexHomeItem>,
  val popularWeek: List<AnimexHomeItem>,
)

/**
 * 1.0.10: server sorts for `/wp-json/app/v1/items`. ONLY these two exist
 * server-side (verified live 2026-12-02) — `popular` / `trending` answer
 * with an error response, so they are deliberately not offered here.
 */
enum class AnimexItemsSort(val param: String) {
  LATEST("latest"),
  RATING("rating"),
}

/** 1.0.10: server airing filter for `/wp-json/app/v1/items`. */
enum class AnimexAiring(val param: String) {
  AIRING("airing"),
  ENDED("ended"),
}

/** 1.0.10: one page of `/wp-json/app/v1/items`. */
data class AnimexItemsPage(
  val items: List<AnimexHomeItem>,
  val hasNextPage: Boolean,
  val totalPages: Int,
)

/**
 * 1.0.10: characters for one item (`/items/{id}/extras`). Parsed
 * defensively — the endpoint is best-effort and any of its fields may
 * be absent, so a missing/odd characters list is empty. 1.0.12: the
 * trailer is gone entirely (Amin asked to remove it) — the extras
 * fetch only carries characters now.
 */
data class AnimexExtras(
  val characters: List<AnimeCharacter>,
)

data class AnimexEpisodeEntry(
  val id: Long,
  val seasonNumber: Int,
  val episodeNumber: Int,
  val fileName: String,
  val fileSize: Long?,
  val quality: String,
  val subType: String?,
  val url: String,
)

/** Episode entries for one episode, together with the matched media title. */
data class AnimexEpisodeMatch(
  val entries: List<AnimexEpisodeEntry>,
  val matchedTitle: String,
)

class AnimexApiClient(
  private val okHttpClient: OkHttpClient,
) {

  private data class CachedEpisodeEntries(
    val match: AnimexEpisodeMatch,
    val fetchedAtMs: Long,
  )

  private val episodeCache = LinkedHashMap<String, CachedEpisodeEntries>()

  // 1.0.81: WP taxonomy term maps (name -> id) for the filtered
  // country scan, fetched once and kept for the process.
  private var taxonomyMaps: WpTaxonomyMaps? = null
  // fix212: taxonomy maps + scan results expire (5 min, like
  // the other page caches) instead of living for the process —
  // a new title/term used to stay invisible in the country
  // filter until restart.
  private var taxonomyMapsAtMs: Long = 0L

  // 1.0.81: filtered country-scan results (post id + country name)
  // per criteria, so paging does not rescan the taxonomy union.
  // Value: expiry timestamp to the filtered id list.
  private val countryScanCache =
    LinkedHashMap<String, Pair<Long, List<Pair<Int, String?>>>>()

  private data class WpTaxonomyMaps(
    val genreIdByName: Map<String, Int>,
    val yearIdByName: Map<String, Int>,
    val countryNameById: Map<Int, String>,
    val airingTermId: Int?,
  )

  /**
   * Finds the stream entries for one episode. Tries search results in match
   * order: a title can match several media (e.g. the Mugen Train movie vs
   * the Mugen Train Arc series), so a media that does not contain the
   * requested episode is skipped in favour of the next match. Returns
   * subtitled entries for the episode across all qualities.
   */
  suspend fun findEpisodeEntries(
    titleCandidates: List<String>,
    episodeNumber: Int,
    seasonNumber: Int? = null,
  ): NetworkResult<AnimexEpisodeMatch> =
    withContext(Dispatchers.IO) {
      val candidates =
        titleCandidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
      if (candidates.isEmpty()) {
        return@withContext NetworkResult.Error(
          com.example.data.remote.common.NetworkFailure.SourceUnavailable(
            "عنوان معتبری برای جستجو وجود ندارد."
          )
        )
      }

      val cacheKey =
        candidates.sorted().joinToString("|") + "#ep$episodeNumber#s${seasonNumber ?: 0}"
      synchronized(episodeCache) {
        val cached = episodeCache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < EPISODE_CACHE_TTL_MS) {
          return@withContext NetworkResult.Success(cached.match)
        }
      }

      safeNetworkCall {
        val rankedResults = rankSearchResults(candidates)
        var lastError: String? = null
        for (result in rankedResults) {
          val entries = fetchItemEpisodes(result.id, episodeNumber, seasonNumber)
          val matching = entries.filter { it.episodeNumber == episodeNumber }
          if (matching.isNotEmpty()) {
            val match =
              AnimexEpisodeMatch(
                entries = matching,
                matchedTitle = result.titleFa.ifBlank { result.title },
              )
            synchronized(episodeCache) {
              if (episodeCache.size >= MAX_CACHE_ENTRIES) {
                episodeCache.remove(episodeCache.keys.firstOrNull())
              }
              episodeCache[cacheKey] =
                CachedEpisodeEntries(match, System.currentTimeMillis())
            }
            return@safeNetworkCall match
          }
          lastError = "قسمت $episodeNumber در «${result.titleFa.ifBlank { result.title }}» پیدا نشد."
        }
        throw NoSuchElementException(
          lastError ?: "عنوانی یافت نشد."
        )
      }.let { result ->
        when (result) {
          is NetworkResult.Success -> result
          is NetworkResult.Error -> {
            val cause = result.failure.cause
            if (cause is NoSuchElementException) {
              NetworkResult.Error(
                com.example.data.remote.common.NetworkFailure.SourceUnavailable(
                  cause.message
                )
              )
            } else {
              result
            }
          }
        }
      }
    }

  /**
   * Ranks animex search results by title similarity against the AniList
   * candidates, using the same strict rules as [TitleMatcher] (season
   * agreement, similarity threshold, shared-token gate). Returns at most the
   * top [MAX_RESULTS_TO_TRY] results, best first.
   */
  private suspend fun rankSearchResults(
    candidates: List<String>,
  ): List<AnimexSearchResult> {
    // Search with every candidate and merge: the first candidate is often a
    // custom Persian title, but the English/Romaji title may match a
    // different (correct) media, so no candidate is skipped.
    val seen = LinkedHashSet<AnimexSearchResult>()
    for (candidate in candidates) {
      val results = search(candidate)
      for (result in results) {
        seen.add(result)
      }
    }
    if (seen.isEmpty()) return emptyList()

    val scored =
      seen.mapNotNull { result ->
        val score = scoreResult(candidates, result) ?: return@mapNotNull null
        result to score
      }
    return scored.sortedByDescending { it.second }.take(MAX_RESULTS_TO_TRY).map { it.first }
  }

  private fun scoreResult(
    candidates: List<String>,
    result: AnimexSearchResult,
  ): Double? {
    var best: Double? = null
    val scrapedTitles = listOf(result.title, result.titleFa).filter { it.isNotBlank() }
    for (scraped in scrapedTitles) {
      for (candidate in candidates) {
        val seasonA = TitleMatcher.extractSeasonKey(candidate)
        val seasonB = TitleMatcher.extractSeasonKey(scraped)
        if (seasonA != null && seasonB != null && seasonA != seasonB) continue
        val score = TitleMatcher.similarity(candidate, scraped)
        if (score < MIN_MATCH_SCORE) continue
        val normA = TitleMatcher.normalize(candidate)
        val normB = TitleMatcher.normalize(scraped)
        if (TitleMatcher.tokenSimilarity(normA, normB) < MIN_TOKEN_SIMILARITY) continue
        if (best == null || score > best) best = score
      }
    }
    return best
  }

  suspend fun search(query: String): List<AnimexSearchResult> =
    withContext(Dispatchers.IO) {
      val encoded = URLEncoder.encode(query.trim(), "UTF-8")
      val body = fetchText("$ANIMEX_BASE/wp-json/app/v1/search?q=$encoded")
      val root = JSONObject(body)
      val results = root.optJSONArray("data") ?: JSONArray()
      buildList {
        for (i in 0 until results.length()) {
          val obj = results.optJSONObject(i) ?: continue
          val id = obj.optInt("id", 0)
          if (id == 0) continue
          add(
            AnimexSearchResult(
              id = id,
              title = obj.optString("title"),
              titleFa = obj.optString("title_fa"),
              // fix218: normalize (relative/protocol-relative ->
              // absolute; placeholder/data: rejected).
              poster = normalizePosterUrl(obj.optString("poster"), ANIMEX_BASE),
              year = obj.optInt("year").takeIf { it != 0 },
              subStatus = obj.optString("sub_status").takeIf { it.isNotBlank() },
              episodesAired = obj.optInt("episodes_aired").takeIf { it != 0 },
              seasons = obj.optInt("seasons").takeIf { it != 0 },
            )
          )
        }
      }
    }

  /**
   * 1.0.9: the curated home feed (`GET $ANIMEX_BASE/wp-json/app/v1/home`,
   * verified live 2026-12-02). One small JSON with the same item shape as
   * search results: `featured` (8), `latest_episodes` (20),
   * `popular_week` (20), plus `by_type` (not read). Never throws:
   * any failure is a [NetworkResult.Error] and the caller (Home
   * fallback) treats it as "sources unreachable too".
   */
  suspend fun fetchHome(): NetworkResult<AnimexHome> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val root = JSONObject(fetchText("$ANIMEX_BASE/wp-json/app/v1/home"))
        val data = root.optJSONObject("data") ?: JSONObject()
        AnimexHome(
          featured = parseHomeItems(data.optJSONArray("featured")),
          latestEpisodes = parseHomeItems(data.optJSONArray("latest_episodes")),
          popularWeek = parseHomeItems(data.optJSONArray("popular_week")),
        )
      }
    }

  /**
   * 1.0.10: the weekly schedule (`GET $ANIMEX_BASE/wp-json/app/v1/schedule`,
   * verified live 2026-12-02). `data` holds 7 days (day 0 = شنبه) of
   * items in the same shape as home items, plus `latest_episode` as an
   * object `{season, number, at}`. Returns the items flattened in day
   * order as returned, deduped by id (an item airing twice in a week
   * appears once, at its first day). Never throws: any failure is a
   * [NetworkResult.Error].
   */
  suspend fun fetchSchedule(): NetworkResult<List<AnimexHomeItem>> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val root = JSONObject(fetchText("$ANIMEX_BASE/wp-json/app/v1/schedule"))
        val data = root.optJSONArray("data") ?: JSONArray()
        val seenIds = HashSet<Int>()
        buildList {
          for (d in 0 until data.length()) {
            val day = data.opt(d) ?: continue
            // Each day is either an array of items directly, or an object
            // carrying the array under `items` / `data` / `list` — or, in
            // the degenerate case, a single item object itself.
            val itemsArray: JSONArray? =
              when (day) {
                is JSONArray -> day
                is JSONObject ->
                  day.optJSONArray("items")
                    ?: day.optJSONArray("data")
                    ?: day.optJSONArray("list")
                    ?: if (day.has("id")) JSONArray().put(day) else null
                else -> null
              }
            for (item in parseHomeItems(itemsArray)) {
              if (seenIds.add(item.id)) add(item)
            }
          }
        }
      }
    }

  /**
   * 1.0.10: one catalogue page (`GET $ANIMEX_BASE/wp-json/app/v1/items`,
   * verified live 2026-12-02). Always `type=anime`; [sort] is one of the
   * two server sorts (there is no popularity/trending sort); [airing],
   * [genre] (Persian, server-side) and [year] are optional filters.
   * Pagination comes from `meta.total_pages`. Never throws: any failure
   * is a [NetworkResult.Error].
   */
  suspend fun fetchItemsPage(
    sort: AnimexItemsSort = AnimexItemsSort.LATEST,
    airing: AnimexAiring? = null,
    genre: String? = null,
    year: Int? = null,
    page: Int = 1,
    perPage: Int = ITEMS_PER_PAGE,
  ): NetworkResult<AnimexItemsPage> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val params =
          buildList {
            add("type=anime")
            add("sort=${sort.param}")
            add("per_page=${perPage.coerceIn(1, 50)}")
            add("page=${page.coerceAtLeast(1)}")
            airing?.let { add("airing=${it.param}") }
            genre?.takeIf { it.isNotBlank() }?.let {
              add("genre=${URLEncoder.encode(it.trim(), "UTF-8")}")
            }
            year?.takeIf { it > 0 }?.let { add("year=$it") }
          }
        val root =
          JSONObject(fetchText("$ANIMEX_BASE/wp-json/app/v1/items?${params.joinToString("&")}"))
        val items = parseHomeItems(root.optJSONArray("data"))
        val meta = root.optJSONObject("meta")
        val totalPages = meta?.optInt("total_pages")?.takeIf { it > 0 }
        val currentPage = meta?.optInt("page")?.takeIf { it > 0 } ?: page.coerceAtLeast(1)
        AnimexItemsPage(
          items = items,
          // With meta, hasNext follows total_pages; without meta (older
          // shape), a full page hints there may be more.
          hasNextPage =
            if (totalPages != null) currentPage < totalPages
            else items.size >= perPage,
          totalPages = totalPages ?: 1,
        )
      }
    }

  /**
   * 1.0.10: the genre list (`GET $ANIMEX_BASE/wp-json/app/v1/genres`,
   * verified live 2026-12-02). `data.all` maps Persian genre name to
   * title count; the names come back most-populated first. Never throws:
   * any failure is a [NetworkResult.Error]; an unexpected shape is an
   * empty success, not an error.
   */
  suspend fun fetchGenres(): NetworkResult<List<String>> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val root = JSONObject(fetchText("$ANIMEX_BASE/wp-json/app/v1/genres"))
        val data = root.optJSONObject("data") ?: JSONObject()
        val all = data.optJSONObject("all")
        if (all != null) {
          val counted = ArrayList<Pair<String, Int>>()
          val keys = all.keys()
          while (keys.hasNext()) {
            val name = keys.next()
            if (name.isNotBlank()) counted.add(name to all.optInt(name, 0))
          }
          counted.sortedByDescending { it.second }.map { it.first }
        } else {
          // Fallback shape: a plain array of genre names.
          val array = data.optJSONArray("genres") ?: data.optJSONArray("data")
          if (array == null) emptyList()
          else buildList {
            for (i in 0 until array.length()) {
              array.optString(i).takeIf { it.isNotBlank() }?.let(::add)
            }
          }
        }
      }
    }

  /**
   * 1.0.15: one term of the animex WordPress `country` taxonomy
   * (Persian name, e.g. 68 = ژاپن).
   */
  data class AnimeCountry(
    val id: Int,
    val name: String,
    val count: Int,
  )

  /**
   * 1.0.15: the country list (`GET $ANIMEX_BASE/wp-json/wp/v2/country`,
   * verified live 2026-12-03). The WordPress `country` taxonomy on
   * animex.pro itself — 62 terms, most-used first. The app API
   * (`/app/v1/items`, `/app/v1/search`) has NO country parameter
   * (verified: `country=` is ignored / returns nothing) and no list
   * response carries a country field — this taxonomy is the only real
   * country source. Never throws: any failure is a [NetworkResult.Error].
   */
  suspend fun fetchCountries(): NetworkResult<List<AnimeCountry>> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val array = JSONArray(fetchText("$ANIMEX_BASE/wp-json/wp/v2/country?per_page=100"))
        buildList {
          for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optInt("id", 0)
            val name = obj.optString("name").trim()
            if (id != 0 && name.isNotBlank()) {
              add(AnimeCountry(id = id, name = name, count = obj.optInt("count", 0)))
            }
          }
        }.sortedByDescending { it.count }
      }
    }

  /**
   * 1.0.15: anime posts of one country
   * (`GET $ANIMEX_BASE/wp-json/wp/v2/anime?country={id}&orderby=date`,
   * verified live 2026-12-03). Same WordPress site/database as the app
   * API — and the post id IS the app-API item id (verified: 3848 =
   * Naruto Shippuuden on both), so details/play/download work unchanged
   * for these items. Items carry what WP has: title, poster (featured
   * media), year + genres + status from the embedded terms; score and
   * episode counts are unknown here and fill in on the details page.
   * Sort is newest-first (WP has no score sort); `hasNextPage` is a full
   * page, like the existing no-meta fallback.
   */
  suspend fun fetchAnimeByCountry(
    countryId: Int,
    page: Int = 1,
    perPage: Int = ITEMS_PER_PAGE,
  ): NetworkResult<AnimexItemsPage> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        fetchWpAnimePage(wpAnimePageUrl("?country=$countryId", page, perPage), page, perPage)
      }
    }

  /**
   * 1.0.32: one page of the WP `anime` endpoint for SEVERAL countries
   * at once. The WP API takes a single `country=` id per call (verified
   * live 2026-12-03: `?country=68,64` returns Japan items only), so
   * each country is fetched in parallel and the pages are unioned
   * client-side (dedupe by post id, selection order preserved — the
   * posts carry no date field to merge-sort on). `hasNextPage` is true
   * when any country still has a next page. A country whose call fails
   * contributes nothing instead of failing the whole page.
   */
  suspend fun fetchAnimeByCountries(
    countryIds: List<Int>,
    page: Int = 1,
    perPage: Int = ITEMS_PER_PAGE,
  ): NetworkResult<AnimexItemsPage> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val ids = countryIds.distinct().sorted()
        if (ids.isEmpty()) {
          return@safeNetworkCall AnimexItemsPage(emptyList(), false, page)
        }
        val pages =
          coroutineScope {
            ids.map { id ->
              async {
                runCatching {
                  fetchWpAnimePage(wpAnimePageUrl("?country=$id", page, perPage), page, perPage)
                }.getOrNull()
              }
            }.awaitAll()
          }.filterNotNull()
        AnimexItemsPage(
          items = pages.flatMap { it.items }.distinctBy { it.id },
          hasNextPage = pages.any { it.hasNextPage },
          totalPages = pages.maxOfOrNull { it.totalPages } ?: page,
        )
      }
    }

  /**
   * 1.0.32: "except these countries" — one server call. The WP API
   * honours `country_exclude=` with comma-separated ids (verified
   * live 2026-12-03: `?country_exclude=68,64,4743` returned 6 items,
   * none from Japan, Korea or China — including items with no country
   * at all, which pass through like the client-side pass-through rule).
   */
  suspend fun fetchAnimeExcludingCountries(
    countryIds: List<Int>,
    page: Int = 1,
    perPage: Int = ITEMS_PER_PAGE,
  ): NetworkResult<AnimexItemsPage> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val ids = countryIds.distinct().sorted()
        if (ids.isEmpty()) {
          return@safeNetworkCall AnimexItemsPage(emptyList(), false, page)
        }
        fetchWpAnimePage(
          wpAnimePageUrl("?country_exclude=${ids.joinToString(",")}", page, perPage),
          page,
          perPage,
        )
      }
    }

  /**
   * 1.0.81: country + genre/status/year combinations. The old
   * branch fetched ONE 20-item country page and filtered it
   * client-side, so a valid pair (two genres, genre+year,
   * genre+status) emptied whenever its intersection lived past
   * page 1 — and status/year were not sent to the server at all.
   *
   * Verified live 2026-12-07 against the WP API: comma ids inside
   * one taxonomy are OR (`country=68,64` totals Japan+Korea,
   * `genrea=198,222` is the genre union), different taxonomies
   * AND together, and `genrea_exclude=` / `Anime_status_exclude=`
   * work. So the server narrows to the union, then this scans
   * the light `_fields` form (id + taxonomy id arrays, ~10 KB a
   * page instead of the ~400 KB `_embed` form) and keeps the
   * posts carrying EVERY included genre, none of the excluded,
   * and the picked status/year. Only the requested page of 20
   * is then hydrated through the app API for posters/titles.
   * The filtered id list is cached per criteria.
   */
  suspend fun fetchAnimeByCountriesFiltered(
    countryIds: List<Int>,
    countryExclude: Boolean,
    includedGenres: List<String>,
    excludedGenres: List<String>,
    status: String?,
    year: Int?,
    page: Int = 1,
    perPage: Int = ITEMS_PER_PAGE,
  ): NetworkResult<AnimexItemsPage> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val ids = countryIds.distinct().sorted()
        if (ids.isEmpty()) {
          return@safeNetworkCall AnimexItemsPage(emptyList(), false, page)
        }
        val cacheKey =
          listOf(
            ids.joinToString(","),
            countryExclude.toString(),
            includedGenres.sorted().joinToString(","),
            excludedGenres.sorted().joinToString(","),
            status.orEmpty(),
            year?.toString().orEmpty(),
          )
            .joinToString("|")
        val cached =
          synchronized(countryScanCache) {
            countryScanCache[cacheKey]
              ?.takeIf { System.currentTimeMillis() < it.first }
              ?.second
          }
        val matches: List<Pair<Int, String?>>
        if (cached != null) {
          matches = cached
        } else {
          val maps = fetchTaxonomyMaps()
          val includedGenreIds =
            includedGenres.mapNotNull { maps.genreIdByName[it] }
          val excludedGenreIds =
            excludedGenres.mapNotNull { maps.genreIdByName[it] }.toSet()
          // A selected genre with no WP term can match no post's
          // taxonomy, so the honest intersection is empty.
          if (includedGenreIds.size != includedGenres.distinct().size) {
            return@safeNetworkCall AnimexItemsPage(emptyList(), false, page)
          }
          val query = buildString {
            append(
              if (countryExclude) "?country_exclude=${ids.joinToString(",")}"
              else "?country=${ids.joinToString(",")}"
            )
            if (includedGenreIds.isNotEmpty()) {
              append("&genrea=${includedGenreIds.joinToString(",")}")
            }
            if (excludedGenreIds.isNotEmpty()) {
              append("&genrea_exclude=${excludedGenreIds.joinToString(",")}")
            }
            if (year != null) {
              maps.yearIdByName[year.toString()]?.let { append("&releasea=$it") }
            }
            val airingId = maps.airingTermId
            if (airingId != null) {
              when (status) {
                "RELEASING" -> append("&Anime_status=$airingId")
                "FINISHED" -> append("&Anime_status_exclude=$airingId")
              }
            }
          }
          val scanned = ArrayList<Pair<Int, String?>>()
          var complete = true
          var nextPage = 1
          var exhausted = false
          while (!exhausted && nextPage <= COUNTRY_SCAN_MAX_PAGES) {
            val batchEnd =
              minOf(nextPage + COUNTRY_SCAN_BATCH_PAGES - 1, COUNTRY_SCAN_MAX_PAGES)
            val batch =
              coroutineScope {
                (nextPage..batchEnd)
                  .map { pageNumber ->
                    async {
                      try {
                        Result.success(fetchWpAnimeIdPage(query, pageNumber))
                      } catch (e: CancellationException) {
                        throw e
                      } catch (e: Exception) {
                        Result.failure(e)
                      }
                    }
                  }
                  .awaitAll()
              }
            for (result in batch) {
              val posts = result.getOrNull()
              if (posts == null) {
                // A failed page past the end of the union is how
                // WP answers out-of-range pages; only count it
                // against completeness when no short page has
                // already marked the end.
                if (!exhausted) complete = false
                continue
              }
              if (posts.size < COUNTRY_SCAN_PER_PAGE) exhausted = true
              for (post in posts) {
                val genreIds = post.genreIds.toSet()
                if (!includedGenreIds.all { it in genreIds }) continue
                if (excludedGenreIds.any { it in genreIds }) continue
                if (year != null && post.year != year) continue
                val isAiring =
                  maps.airingTermId != null &&
                    maps.airingTermId in post.statusIds
                if (status == "RELEASING" && !isAiring) continue
                if (status == "FINISHED" && isAiring) continue
                val countryName =
                  post.countryIds.firstNotNullOfOrNull { maps.countryNameById[it] }
                scanned.add(post.id to countryName)
              }
            }
            nextPage = batchEnd + 1
          }
          matches = scanned.distinctBy { it.first }
          if (complete) {
            synchronized(countryScanCache) {
              if (countryScanCache.size >= MAX_COUNTRY_SCAN_CACHE) {
                countryScanCache.clear()
              }
              countryScanCache[cacheKey] =
                System.currentTimeMillis() +
                  COUNTRY_SCAN_CACHE_TTL_MS to matches
            }
          }
        }
        val fromIndex = (page.coerceAtLeast(1) - 1) * perPage
        val pageMatches =
          if (fromIndex >= matches.size) emptyList()
          else matches.subList(fromIndex, minOf(fromIndex + perPage, matches.size))
        val items =
          coroutineScope {
            pageMatches
              .map { (postId, countryName) ->
                async {
                  val detail =
                    (fetchItemDetails(postId) as? NetworkResult.Success)?.data
                  detail?.copy(country = detail.country ?: countryName)
                }
              }
              .awaitAll()
          }
            .filterNotNull()
        AnimexItemsPage(
          items = items,
          hasNextPage = fromIndex + perPage < matches.size,
          totalPages =
            if (matches.isEmpty()) page.coerceAtLeast(1)
            else (matches.size + perPage - 1) / perPage,
        )
      }
    }

  /** One light WP post row for the filtered country scan. */
  private data class WpAnimeIdRow(
    val id: Int,
    val countryIds: List<Int>,
    val genreIds: List<Int>,
    val statusIds: List<Int>,
    val year: Int?,
  )

  private suspend fun fetchWpAnimeIdPage(
    query: String,
    page: Int,
  ): List<WpAnimeIdRow> {
    val url =
      "$ANIMEX_BASE/wp-json/wp/v2/anime" +
        query +
        "&per_page=$COUNTRY_SCAN_PER_PAGE" +
        "&page=${page.coerceAtLeast(1)}" +
        "&orderby=date&order=desc" +
        "&_fields=id,country,genrea,releasea,Anime_status"
    val array = JSONArray(fetchText(url))
    val yearNameById =
      taxonomyMaps?.yearIdByName?.entries?.associate { (name, id) -> id to name }
        .orEmpty()
    return buildList {
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val id = obj.optInt("id", 0)
        if (id == 0) continue
        fun idList(field: String): List<Int> {
          val values = obj.optJSONArray(field) ?: return emptyList()
          return buildList {
            for (j in 0 until values.length()) {
              val value = values.optInt(j, 0)
              if (value != 0) add(value)
            }
          }
        }
        add(
          WpAnimeIdRow(
            id = id,
            countryIds = idList("country"),
            genreIds = idList("genrea"),
            statusIds = idList("Anime_status"),
            year =
              idList("releasea")
                .firstNotNullOfOrNull { yearNameById[it]?.toIntOrNull() },
          )
        )
      }
    }
  }

  /** Fetches the WP taxonomy term maps the scan needs (5-min cache). */
  private suspend fun fetchTaxonomyMaps(): WpTaxonomyMaps {
    taxonomyMaps?.let { maps ->
      if (System.currentTimeMillis() - taxonomyMapsAtMs <
        COUNTRY_SCAN_CACHE_TTL_MS
      ) {
        return maps
      }
    }
    suspend fun termList(taxonomy: String): List<Pair<Int, String>> {
      val array =
        JSONArray(
          fetchText(
            "$ANIMEX_BASE/wp-json/wp/v2/$taxonomy?per_page=100&_fields=id,name"
          )
        )
      return buildList {
        for (i in 0 until array.length()) {
          val obj = array.optJSONObject(i) ?: continue
          val id = obj.optInt("id", 0)
          val name = obj.optString("name").trim()
          if (id != 0 && name.isNotBlank()) add(id to name)
        }
      }
    }
    val (genres, years, countries, statuses) =
      coroutineScope {
        val genres = async { termList("genrea") }
        val years = async { termList("releasea") }
        val countries = async { termList("country") }
        val statuses = async { termList("Anime_status") }
        listOf(genres.await(), years.await(), countries.await(), statuses.await())
      }
    val maps =
      WpTaxonomyMaps(
        genreIdByName = genres.associate { (id, name) -> name to id },
        yearIdByName = years.associate { (id, name) -> name to id },
        countryNameById = countries.associate { (id, name) -> id to name },
        airingTermId =
          statuses.firstOrNull { (_, name) -> name.contains("در حال پخش") }?.first,
      )
    taxonomyMaps = maps
    taxonomyMapsAtMs = System.currentTimeMillis()
    return maps
  }

  /** 1.0.32: one WP `anime` page — shared by the three country calls above. */
  private suspend fun fetchWpAnimePage(
    url: String,
    page: Int,
    perPage: Int,
  ): AnimexItemsPage {
    val array = JSONArray(fetchText(url))
    val parsed = buildList {
      for (i in 0 until array.length()) {
        parseWpAnimePost(array.optJSONObject(i) ?: continue)?.let(::add)
      }
    }
    // fix218: hydrate only the posterless posts (see below).
    val items = hydratePosterlessWpItems(parsed)
    val hasNext = items.size >= perPage
    return AnimexItemsPage(
      items = items,
      hasNextPage = hasNext,
      // No total-pages header is read (fetchText returns the body
      // only) — a lower bound, like the no-meta fallback.
      totalPages = if (hasNext) page + 1 else page,
    )
  }

  /**
   * fix218: country-only WP pages — a post without featured media
   * rendered black and carried no Persian title, while the app API
   * has both. Hydrate ONLY posterless items through
   * [fetchItemDetails] (the same hydration the country+filter path
   * uses), in parallel with a per-item timeout and a capped count,
   * merging the detail poster/titleFa over the WP row and keeping
   * WP country/genres/year/status when the detail lacks them.
   * Poster-ful items and failures keep the WP row unchanged, so
   * load time only grows when a page actually has posterless posts.
   */
  private suspend fun hydratePosterlessWpItems(
    items: List<AnimexHomeItem>,
  ): List<AnimexHomeItem> {
    val posterlessIds =
      items
        .filter { it.poster.isNullOrBlank() && it.backdrop.isNullOrBlank() }
        .take(MAX_WP_POSTER_HYDRATIONS)
        .map { it.id }
        .toSet()
    if (posterlessIds.isEmpty()) return items
    return coroutineScope {
      items.map { item ->
        async {
          if (item.id !in posterlessIds) {
            item
          } else {
            val detail =
              withTimeoutOrNull(WP_POSTER_HYDRATION_TIMEOUT_MS) {
                (fetchItemDetails(item.id) as? NetworkResult.Success)?.data
              }
            if (detail == null) {
              item
            } else {
              detail.copy(
                poster = detail.poster ?: detail.backdrop ?: item.poster,
                backdrop = detail.backdrop ?: detail.poster ?: item.backdrop,
                titleFa = detail.titleFa.ifBlank { item.titleFa },
                title = detail.title.ifBlank { item.title },
                genres = detail.genres.ifEmpty { item.genres },
                year = detail.year ?: item.year,
                airingStatus =
                  detail.airingStatus.ifBlank { item.airingStatus },
                country = item.country ?: detail.country,
              )
            }
          }
        }
      }.awaitAll()
    }
  }

  /** 1.0.32: WP `anime` page URL — the `query` is `?country=…` or `?country_exclude=…`. */
  private fun wpAnimePageUrl(query: String, page: Int, perPage: Int): String =
    "$ANIMEX_BASE/wp-json/wp/v2/anime" +
      query +
      "&per_page=${perPage.coerceIn(1, 50)}" +
      "&page=${page.coerceAtLeast(1)}" +
      "&orderby=date&order=desc&_embed"

  /**
   * 1.0.15: maps one WordPress `anime` post (with `_embed`) to an
   * [AnimexHomeItem]. The embedded terms carry the country (Persian
   * name), genres, release year and airing status — the same vocabulary
   * the app API uses ("در حال پخش" = airing). Format stays UNKNOWN:
   * the `Typea` term exists but browse never filters on format (the
   * format filter was removed in 1.0.10 for having no source
   * equivalent in the app API).
   */
  private fun parseWpAnimePost(obj: JSONObject): AnimexHomeItem? {
    val id = obj.optInt("id", 0)
    if (id == 0) return null
    val rawTitle = obj.optJSONObject("title")?.optString("rendered").orEmpty()
    // WP titles carry HTML entities (e.g. &#8211;) — unescape them.
    val title = Html.fromHtml(rawTitle, Html.FROM_HTML_MODE_LEGACY).toString().trim()
    if (title.isBlank()) return null
    val embedded = obj.optJSONObject("_embedded")
    // fix218: featured-media source_url is not the only poster the
    // post carries — fall back through media sizes, Jetpack, Yoast
    // og:image and the first content image before giving up (the
    // caller then hydrates still-posterless posts via the app API).
    val poster = wpPosterUrl(obj, embedded)
    val genres = ArrayList<String>()
    var year: Int? = null
    var airingStatus = ""
    var country: String? = null
    val termGroups = embedded?.optJSONArray("wp:term")
    if (termGroups != null) {
      for (g in 0 until termGroups.length()) {
        val group = termGroups.optJSONArray(g) ?: continue
        for (t in 0 until group.length()) {
          val term = group.optJSONObject(t) ?: continue
          val name = term.optString("name").trim()
          if (name.isBlank()) continue
          when (term.optString("taxonomy")) {
            "country" -> if (country == null) country = name
            "genrea" -> genres.add(name)
            "releasea" -> if (year == null) year = name.toIntOrNull()
            "Anime_status" -> if (airingStatus.isBlank()) airingStatus = name
          }
        }
      }
    }
    return AnimexHomeItem(
      id = id,
      type = "anime",
      slug = obj.optString("slug").takeIf { it.isNotBlank() },
      title = title,
      titleFa = "",
      poster = poster,
      year = year,
      genres = genres,
      malRate = null,
      episodesAired = null,
      episodesTotal = null,
      seasons = null,
      airingStatus = airingStatus,
      subStatus = null,
      backdrop = poster,
      synopsis = null,
      latestEpisode = null,
      country = country,
    )
  }

  /**
   * fix218: best poster URL a WP `anime` post carries, normalized:
   * featured-media `source_url`, then its `media_details.sizes`,
   * Jetpack's featured-media URL, Yoast `og:image`, and finally the
   * first content/excerpt image. Null when the post truly has none.
   */
  private fun wpPosterUrl(obj: JSONObject, embedded: JSONObject?): String? {
    val media =
      embedded?.optJSONArray("wp:featuredmedia")?.optJSONObject(0)
    normalizePosterUrl(media?.optString("source_url"), ANIMEX_BASE)
      ?.let { return it }
    val sizes =
      media?.optJSONObject("media_details")?.optJSONObject("sizes")
    if (sizes != null) {
      for (name in listOf("large", "medium_large", "full", "medium", "thumbnail")) {
        normalizePosterUrl(
          sizes.optJSONObject(name)?.optString("source_url"),
          ANIMEX_BASE,
        )?.let { return it }
      }
      val keys = sizes.keys()
      while (keys.hasNext()) {
        normalizePosterUrl(
          sizes.optJSONObject(keys.next())?.optString("source_url"),
          ANIMEX_BASE,
        )?.let { return it }
      }
    }
    normalizePosterUrl(obj.optString("jetpack_featured_media_url"), ANIMEX_BASE)
      ?.let { return it }
    val ogImages = obj.optJSONObject("yoast_head_json")?.optJSONArray("og_image")
    if (ogImages != null) {
      for (i in 0 until ogImages.length()) {
        normalizePosterUrl(
          ogImages.optJSONObject(i)?.optString("url"),
          ANIMEX_BASE,
        )?.let { return it }
        normalizePosterUrl(ogImages.optString(i), ANIMEX_BASE)
          ?.let { return it }
      }
    }
    for (field in listOf("content", "excerpt")) {
      val html = obj.optJSONObject(field)?.optString("rendered").orEmpty()
      if (html.isBlank()) continue
      val match = WP_IMG_SRC_REGEX.find(html) ?: continue
      normalizePosterUrl(match.groupValues[1], ANIMEX_BASE)
        ?.let { return it }
    }
    return null
  }

  /**
   * 1.0.9: full item for the details page of a fallback (negative-id)
   * home item (`GET $ANIMEX_BASE/wp-json/app/v1/items/{id}`, verified
   * live 2026-12-02). Same fields as a home item, plus `episodes_total`
   * when the server sends it. Never throws: see [fetchHome].
   */
  suspend fun fetchItemDetails(itemId: Int): NetworkResult<AnimexHomeItem> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val root = JSONObject(fetchText("$ANIMEX_BASE/wp-json/app/v1/items/$itemId"))
        val data = root.optJSONObject("data") ?: JSONObject()
        parseHomeItem(data)
          ?: throw NoSuchElementException("Animex item $itemId not found.")
      }
    }

  /**
   * 1.0.10: ALL episode entries of one item, across all download groups,
   * sub-only (same [parseGroupSources] + season derivation as episode
   * resolve). Sorted by season, then episode number, then preferred
   * quality first (720p, 1080p, 480p — see [animexQualityRank]), so the
   * repository can group them into domain episodes directly. An item
   * with no download groups is an empty success (the repository falls
   * back to 1..aired). Never throws: any failure is a
   * [NetworkResult.Error].
   */
  suspend fun fetchItemAllEpisodes(
    itemId: Int,
    // fix213: existence mode for episode LISTS (details page +
    // cross-source union): locked / paid / dubbed / link-less
    // entries are kept because they prove the episode exists;
    // playback resolve never uses this mode.
    includeUnplayable: Boolean = false,
  ): NetworkResult<List<AnimexEpisodeEntry>> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        fetchItemGroups(itemId, includeUnplayable)
          .flatMap { it.second }
          .sortedWith(
            compareBy<AnimexEpisodeEntry> { it.seasonNumber }
              .thenBy { it.episodeNumber }
              .thenByDescending { animexQualityRank(it.quality) }
          )
      }
    }

  /**
   * 1.0.10: trailer + characters for one item
   * (`GET $ANIMEX_BASE/wp-json/app/v1/items/{id}/extras`, verified to
   * exist 2026-12-01). Parsed defensively: the endpoint's exact field
   * shapes were not pinned down live, so the trailer is read from
   * `trailer` as an object (`video_id` / `youtube_id` / `id` / `key`) or
   * a bare string, and characters from a `characters` array with
   * best-effort key fallbacks (`name`, `image` / `image_url`,
   * `voice_actor` …). Anything missing yields null / an empty list —
   * never an error, never a throw. The repository maps the domain
   * [AnimeCharacter]s / trailer from here.
   */
  suspend fun fetchItemExtras(itemId: Int): NetworkResult<AnimexExtras> =
    withContext(Dispatchers.IO) {
      safeNetworkCall {
        val root = JSONObject(fetchText("$ANIMEX_BASE/wp-json/app/v1/items/$itemId/extras"))
        val data = root.optJSONObject("data") ?: root.optJSONObject("extras") ?: JSONObject()
        AnimexExtras(
          characters = parseExtrasCharacters(data),
        )
      }
    }

  private fun parseExtrasCharacters(data: JSONObject): List<AnimeCharacter> {
    val array =
      data.optJSONArray("characters")
        ?: data.optJSONArray("cast")
        ?: return emptyList()
    return buildList {
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
        add(
          AnimeCharacter(
            // 1.0.31: the live `/extras` payload names the character id
            // `cid`, not `id` (verified 2026-12-03 on items 3672 + 3848:
            // every character carries `cid`, none carries `id`). Reading
            // `id` gave EVERY character id 0, so the characters LazyRow
            // (key = id) threw Key "0" was already used on scroll-down
            // and crashed the details page on every Animex title.
            id = obj.optInt("cid", obj.optInt("id", 0)),
            name = name,
            nativeName =
              obj.optString("native_name").takeIf { it.isNotBlank() }
                ?: obj.optString("name_native").takeIf { it.isNotBlank() },
            role = obj.optString("role").takeIf { it.isNotBlank() } ?: "SUPPORTING",
            imageUrl =
              obj.optString("image").takeIf { it.isNotBlank() }
                ?: obj.optString("image_url").takeIf { it.isNotBlank() }
                ?: obj.optString("poster").takeIf { it.isNotBlank() },
            voiceActorName =
              obj.optString("voice_actor").takeIf { it.isNotBlank() }
                ?: obj.optString("voice_actor_name").takeIf { it.isNotBlank() }
                ?: obj.optString("voiceActor").takeIf { it.isNotBlank() },
          )
        )
      }
    }
  }

  private fun parseHomeItems(array: JSONArray?): List<AnimexHomeItem> {
    if (array == null) return emptyList()
    return buildList {
      for (i in 0 until array.length()) {
        val item = array.optJSONObject(i)?.let(::parseHomeItem) ?: continue
        add(item)
      }
    }
  }

  private fun parseHomeItem(obj: JSONObject): AnimexHomeItem? {
    val id = obj.optInt("id", 0)
    if (id == 0) return null
    val genres = ArrayList<String>()
    val genresArray = obj.optJSONArray("genres")
    if (genresArray != null) {
      for (i in 0 until genresArray.length()) {
        genresArray.optString(i).takeIf { it.isNotBlank() }?.let(genres::add)
      }
    }
    return AnimexHomeItem(
      id = id,
      type = obj.optString("type"),
      slug = obj.optString("slug").takeIf { it.isNotBlank() },
      title = obj.optString("title"),
      titleFa = obj.optString("title_fa"),
      // fix218: normalize poster/backdrop URLs (see search).
      poster = normalizePosterUrl(obj.optString("poster"), ANIMEX_BASE),
      year = obj.optInt("year").takeIf { it != 0 },
      genres = genres,
      // 1.0.10: optDouble returns 0.0 when the key is absent — the same
      // "no rating becomes 0" bug Filmjoo had (fixed in 1.0.6). Check
      // presence first so a missing mal_rate stays null (unknown).
      malRate =
        if (obj.has("mal_rate") && !obj.isNull("mal_rate")) {
          obj.optDouble("mal_rate").takeIf { !it.isNaN() }
        } else {
          null
        },
      episodesAired = obj.optInt("episodes_aired").takeIf { it != 0 },
      episodesTotal = obj.optInt("episodes_total").takeIf { it != 0 },
      seasons = obj.optInt("seasons").takeIf { it != 0 },
      airingStatus = obj.optString("airing_status"),
      subStatus = obj.optString("sub_status").takeIf { it.isNotBlank() },
      backdrop = normalizePosterUrl(obj.optString("backdrop"), ANIMEX_BASE),
      synopsis = obj.optString("synopsis").takeIf { it.isNotBlank() },
      // 1.0.10: latest_episode is an int in list responses but an object
      // {season, number, at} in the schedule — read the number either way.
      latestEpisode =
        when {
          obj.isNull("latest_episode") -> null
          obj.opt("latest_episode") is JSONObject ->
            obj.optJSONObject("latest_episode")?.optInt("number")?.takeIf { it != 0 }
          obj.opt("latest_episode") is Number ->
            (obj.opt("latest_episode") as Number).toInt().takeIf { it != 0 }
          else -> obj.optInt("latest_episode").takeIf { it != 0 }
        },
    )
  }

  /**
   * Fetches all episode entries of one item. When [preferredSeason] is
   * given and at least one group derives to that season, only those groups
   * are considered (episode numbers repeat across seasons for multi-season
   * titles); otherwise every group is searched.
   */
  private suspend fun fetchItemEpisodes(
    itemId: Int,
    episodeNumber: Int,
    preferredSeason: Int?,
  ): List<AnimexEpisodeEntry> {
    // Parse every group first: season derivation needs the group index.
    val groupedEntries = fetchItemGroups(itemId)
    if (groupedEntries.isEmpty()) return emptyList()

    val matchingSeason =
      if (preferredSeason != null && preferredSeason > 0) {
        groupedEntries.filter { it.first == preferredSeason }.flatMap { it.second }
      } else {
        null
      }
    val pool = matchingSeason ?: groupedEntries.flatMap { it.second }
    return pool.filter { it.episodeNumber == episodeNumber }
  }

  /**
   * Fetches one item's download groups and parses each group's quality
   * sources into episode entries. Returns (derived season, entries) per
   * group that yielded at least one subtitled entry, in group order.
   * Shared by episode resolve ([fetchItemEpisodes]) and the details page
   * ([fetchItemAllEpisodes]).
   */
  private suspend fun fetchItemGroups(
    itemId: Int,
    includeUnplayable: Boolean = false,
  ): List<Pair<Int, List<AnimexEpisodeEntry>>> {
    val body = fetchText("$ANIMEX_BASE/wp-json/app/v1/items/$itemId")
    val root = JSONObject(body)
    val data = root.optJSONObject("data") ?: return emptyList()
    val groups = data.optJSONArray("download_groups") ?: JSONArray()

    return buildList {
      for (g in 0 until groups.length()) {
        val group = groups.optJSONObject(g) ?: continue
        val groupTitle = group.optString("title")
        val season = seasonNumberFromGroupTitle(groupTitle, g + 1)
        val groupNote = group.optString("note")
        val entries =
          parseGroupSources(group, season, groupNote, includeUnplayable)
        if (entries.isNotEmpty()) add(season to entries)
      }
    }
  }

  /** Parses the quality sources of one download group into episode entries. */
  private fun parseGroupSources(
    group: JSONObject,
    season: Int,
    groupNote: String,
    includeUnplayable: Boolean = false,
  ): List<AnimexEpisodeEntry> {
    val sources = group.optJSONArray("sources") ?: JSONArray()
    return buildList {
      for (i in 0 until sources.length()) {
        val source = sources.optJSONObject(i) ?: continue
        // Only free, unlocked sources: paid/locked entries are unusable.
        // 1.0.10: the access check only applies when the field is present
        // — a source without an `access` field used to be dropped here
        // even though it was perfectly usable.
        if (!includeUnplayable &&
          source.has("access") && source.optString("access") != "free"
        ) {
          continue
        }
        if (!includeUnplayable && source.optBoolean("locked", false)) {
          continue
        }
        // 1.0.16: the resolution (or label) as reported, canonicalised;
        // "" when the source says nothing usable — never a guessed label.
        val quality =
          normalizeQualityLabel(source.optString("resolution"))
            .ifBlank { normalizeQualityLabel(source.optString("label")) }
        val episodes = source.optJSONArray("episodes") ?: JSONArray()
        for (j in 0 until episodes.length()) {
          val ep = episodes.optJSONObject(j) ?: continue
          val url = ep.optString("url").trim()
          if (!includeUnplayable && url.isBlank()) continue
          val fileName = ep.optString("file_name")
          val subType = ep.optString("sub_type").takeIf { it.isNotBlank() }
          // 1.0.2: dub removed — a dubbed file is dropped here, at parse
          // time, so it can never be returned as (or mistaken for) sub.
          // sub_type is authoritative; the file name ([Dub]/[SS]) and the
          // group note («دوبله فارسی») are fallbacks. Never use is_dubbed:
          // the API returns false even for dubbed titles.
          val isDubbed =
            subType.equals("dub", ignoreCase = true) ||
              fileName.contains("[Dub]", ignoreCase = true) ||
              groupNote.contains("دوبله")
          if (!includeUnplayable && isDubbed) continue
          add(
            AnimexEpisodeEntry(
              id = ep.optLong("id"),
              seasonNumber = season,
              episodeNumber = ep.optInt("number", -1),
              fileName = fileName,
              fileSize = ep.optLong("size").takeIf { it > 0 },
              quality = quality,
              subType = subType,
              url = url,
            )
          )
        }
      }
    }
  }

  /**
   * Derives a season number from a download group title. Titles look like
   * «دانلود فصل اول» / «دانلود فصل دوم» / «فصل 3», or carry no season word
   * at all («قسمت 1 تا 250») — those fall back to the 1-based group order.
   */
  private fun seasonNumberFromGroupTitle(title: String, groupIndex: Int): Int {
    val text = title.trim()
    // Latin digits: «فصل 3».
    Regex("""فصل\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
      return it
    }
    // Persian digits: «فصل ۳».
    Regex("""فصل\s*([۰-۹]+)""").find(text)?.groupValues?.getOrNull(1)?.let { digits ->
      val latin = digits.map { c -> PERSIAN_DIGITS.indexOf(c).takeIf { it >= 0 } ?: -1 }
      if (latin.all { it >= 0 }) {
        return latin.joinToString("").toIntOrNull() ?: groupIndex
      }
    }
    // Persian ordinals: «فصل اول»، «فصل دوم»…
    for ((word, number) in PERSIAN_ORDINALS) {
      if (text.contains("فصل $word") || text.contains("فصل‌$word")) return number
    }
    return groupIndex
  }

  /**
   * 1.0.14: every request goes through host rotation — the URL's host is
   * swapped for the next candidate when the current one fails with a
   * retryable error (network / HTTP 5xx). Call sites keep passing full
   * URLs built on [ANIMEX_BASE]; the prefix is rewritten per attempt
   * and the Referer follows the host that actually answers. A
   * non-primary host must answer real JSON (see the rotator's jsonOnly
   * gate) before it can become the active host.
   */
  private suspend fun fetchText(url: String): String =
    SourceHostRegistry.animex.fetchText { base ->
      val request =
        Request.Builder()
          .url(url.replacePrefix(ANIMEX_BASE, base))
          .header("User-Agent", JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT)
          .header("Accept", "application/json, text/html, */*;q=0.8")
          .header("Accept-Language", "fa-IR,fa;q=0.9,en-US;q=0.8,en;q=0.7")
          .header("Referer", "$base/")
          .build()
      okHttpClient.fetchTextCancellable(request)
    }

  companion object {
    // 1.0.81: filtered country scan — 50 is the WP per-page
    // maximum; the page cap (80 x 50 = 4000 posts) sits above the
    // largest country union (Japan 2641, verified live).
    private const val COUNTRY_SCAN_PER_PAGE = 50
    private const val COUNTRY_SCAN_BATCH_PAGES = 6
    private const val COUNTRY_SCAN_MAX_PAGES = 80
    private const val MAX_COUNTRY_SCAN_CACHE = 8
    private const val COUNTRY_SCAN_CACHE_TTL_MS = 5 * 60 * 1000L
    // fix265: site moved to animex.ing; request hosts still rotate
    // per attempt, this prefix only anchors relative poster URLs.
    const val ANIMEX_BASE = "https://animex.ing"
    private const val MAX_RESULTS_TO_TRY = 3
    private const val MIN_MATCH_SCORE = 0.80
    private const val MIN_TOKEN_SIMILARITY = 0.5
    // animex links carry no token/expiry, so a longer cache is safe.
    private const val EPISODE_CACHE_TTL_MS = 30 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 32
    // 1.0.10: catalogue page size for fetchItemsPage.
    private const val ITEMS_PER_PAGE = 20
    // fix218: country-page poster hydration budget (posterless only).
    private const val MAX_WP_POSTER_HYDRATIONS = 20
    private const val WP_POSTER_HYDRATION_TIMEOUT_MS = 4_000L
    private val WP_IMG_SRC_REGEX =
      Regex("<img[^>]*?(?:data-src|src)\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)

    private const val PERSIAN_DIGITS = "۰۱۲۳۴۵۶۷۸۹"

    private val PERSIAN_ORDINALS =
      mapOf(
        "اول" to 1,
        "دوم" to 2,
        "سوم" to 3,
        "چهارم" to 4,
        "پنجم" to 5,
        "ششم" to 6,
        "هفتم" to 7,
        "هشتم" to 8,
        "نهم" to 9,
        "دهم" to 10,
        "یازدهم" to 11,
        "دوازدهم" to 12,
      )
  }
}

/**
 * Maps animex episode entries to [StreamLink]s. 1.0.2: dub was removed, so
 * every link is Persian-subtitled — dubbed entries were already dropped
 * while parsing ([AnimexApiClient.parseGroupSources]) and there is nothing
 * left to filter by audio type here.
 */
fun List<AnimexEpisodeEntry>.toStreamLinks(
  source: StreamingSource,
  matchedTitle: String,
): List<StreamLink> {
  val headers =
    mapOf(
      // 1.0.14: file URLs come from the API response of the host that
      // answered — the rotator's active host.
      "Referer" to "${SourceHostRegistry.animex.activeHost()}/",
      "User-Agent" to JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT,
    )
  // Deduplicate by URL: the same file can appear under several labels.
  val seenUrls = HashSet<String>()
  return this
    .filter { entry -> seenUrls.add(entry.url) }
    .map { entry ->
      StreamLink(
        url = entry.url,
        qualityLabel = entry.quality,
        // Direct .mkv file: ExoPlayer plays it progressively (mkv + embedded
        // subtitles). The same URL is also the download URL.
        isDirectHlsOrVideo = true,
        audioType = StreamAudioType.PERSIAN_SUB,
        source = source,
        headers = headers,
        matchedTitle = matchedTitle,
        downloadUrl = entry.url,
        displayName = entry.fileName.takeIf { it.isNotBlank() },
        seasonNumber = entry.seasonNumber,
        // 1.0.10: animex subtitles are embedded in the .mkv — there is no
        // separate subtitle file, so subtitleUrl stays null.
      )
    }
    // Prefer 720p for playback (smallest good-quality file), then 1080p,
    // then 480p; a quality that missed the episode simply has no entry here.
    .sortedByDescending { animexQualityRank(it.qualityLabel) }
}

private fun animexQualityRank(qualityLabel: String): Int =
  when {
    qualityLabel.contains("720") -> 3
    qualityLabel.contains("1080") -> 2
    qualityLabel.contains("480") -> 1
    qualityLabel.contains("2160") || qualityLabel.contains("4k", ignoreCase = true) -> 0
    else -> 0
  }

/**
 * fix218: light poster-URL normalization shared by the normal-anime
 * parsers: trim, unescape `&amp;`, reject blank / `data:` / `blob:` /
 * placeholder URLs, and absolutize protocol-relative and relative
 * URLs against [base]. Absolute http(s) URLs pass through unchanged.
 */
internal fun normalizePosterUrl(raw: String?, base: String): String? {
  val url =
    raw?.trim()?.replace("&amp;", "&")?.replace(" ", "%20")
      ?.takeIf { it.isNotEmpty() }
      ?: return null
  if (isRejectedPosterUrl(url)) return null
  val lower = url.lowercase()
  return when {
    lower.startsWith("http://") || lower.startsWith("https://") -> url
    url.startsWith("//") -> "https:$url"
    url.startsWith("/") -> base.trimEnd('/') + url
    else -> base.trimEnd('/') + "/" + url
  }
}

/** fix218: [raw] if it is already a usable absolute poster URL, else null. */
internal fun usablePosterUrl(raw: String?): String? {
  val url = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val lower = url.lowercase()
  if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
    return null
  }
  return if (isRejectedPosterUrl(url)) null else url
}

private fun isRejectedPosterUrl(url: String): Boolean {
  val lower = url.lowercase()
  return lower.startsWith("data:") ||
    lower.startsWith("blob:") ||
    lower == "null" ||
    lower == "undefined" ||
    lower.contains("placeholder") ||
    lower.contains("no-image") ||
    lower.contains("no_image") ||
    lower.contains("noimage") ||
    lower.contains("default-poster") ||
    lower.contains("missing-poster")
}

/**
 * 1.0.9: maps a home-feed item to a domain [Anime] for the Home fallback.
 *
 * The id is NEGATED: Animex ids are positive WordPress ids that could
 * collide with AniList ids, and a negative id can never be a real AniList
 * id — the repository recognises it and rebuilds details from Animex
 * instead of asking AniList. Nothing is guessed: [Anime.format] stays
 * UNKNOWN (the feed does not say TV vs movie), [Anime.episodesCount] is
 * the aired count when no total is known, and the episode list is exactly
 * the aired episodes (all [Episode.isAired] — the feed only lists aired
 * ones). The Persian title joins [Anime.synonyms] so episode resolve can
 * match it against the Persian-titled sources. No dub: the feed's
 * `is_dubbed` flag is ignored, like everywhere else (dub was removed
 * in 1.0.2); only soft-sub entries are ever resolved at tap time.
 */
fun AnimexHomeItem.toDomainAnime(): Anime {
  val aired = episodesAired ?: 0
  val domainId = -id
  val display = titleFa.takeIf { it.isNotBlank() } ?: title
  return Anime(
    id = domainId,
    romajiTitle = title,
    englishTitle = title.takeIf { it.isNotBlank() },
    nativeTitle = null,
    displayTitle = display,
    synonyms =
      listOf(titleFa).filter { it.isNotBlank() && it != title },
    description = synopsis,
    format = AnimeFormat.UNKNOWN,
    // airing_status is either «در حال پخش» or empty (verified
    // live); empty means the title is not airing any more, i.e.
    // finished. Mapping it to UNKNOWN emptied every COMPLETED
    // filter, whose client-side check requires FINISHED.
    status =
      if (airingStatus.contains("در حال پخش")) AnimeStatus.RELEASING
      else AnimeStatus.FINISHED,
    episodesCount = episodesTotal ?: episodesAired,
    seasonYear = year,
    averageScore = malRate?.let { (it * 10).toInt().coerceIn(0, 100) },
    genres = genres,
    countryOfOrigin = country,
    // fix218: an empty poster with a backdrop present rendered
    // black on every browse/genre filter — fall back both ways,
    // normalized.
    coverImageUrl =
      normalizePosterUrl(poster, AnimexApiClient.ANIMEX_BASE)
        ?: normalizePosterUrl(backdrop, AnimexApiClient.ANIMEX_BASE),
    bannerImageUrl =
      normalizePosterUrl(backdrop, AnimexApiClient.ANIMEX_BASE)
        ?: normalizePosterUrl(poster, AnimexApiClient.ANIMEX_BASE),
    episodes =
      (1..aired).map { number ->
        Episode(
          animeId = domainId,
          episodeNumber = number,
          // Same as the AniList mapper: no per-episode title is known,
          // so the title stays blank and the UI shows "قسمت N".
          title = "",
          isAired = true,
        )
      },
  )
}
