package com.example.data.remote.streaming

import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.common.fetchTextCancellable
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.URL
import java.net.UnknownHostException
import com.example.data.remote.common.DiagLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * AniVault fallback client (1.0.25, normal anime, LAST resort).
 *
 * Public scraper API, no auth, no key:
 * https://anivault-scraper-production-f3b0.up.railway.app
 *
 * Flow: search by title -> pick the AniList id -> watch
 * (`/api/watch/anikoto/{anilistId}/{ep}/sub`) -> fetch the proxied
 * master playlist -> one [StreamLink] per real `#EXT-X-STREAM-INF`
 * variant. It runs only after Filmjoo, Bolbol Jan and animex all fail
 * for a title, and only with the injected client's long call timeout.
 *
 * SUBTITLES — READ THIS FIRST: AniVault is ENGLISH-sub only. There are
 * no Persian subtitles anywhere on this source (verified live
 * 2026-12-03: the watch response carries English, Portuguese and
 * Spanish .vtt tracks, nothing else). Nothing in this file presents
 * it as Persian-sub: [StreamLink.subtitleUrl] is the English track's
 * URL or null, and [StreamLink.audioLanguage] is "ja" (Japanese audio,
 * English subtitles). [StreamAudioType.PERSIAN_SUB] is used only in
 * the app-wide "subtitled, not dubbed" sense the data layer uses for
 * every subbed link — it is NOT a claim that the subtitles are Persian.
 *
 * TIMEOUT: the watch call is a live scraper — ~28 s cold in the
 * 2026-12-03 research, ~3 s warm on re-verification the same day.
 * The injected [okHttpClient] must already carry a call timeout of
 * ~60 s; this client sets NO timeout of its own and must never be
 * wrapped in a shorter one. (Open issue for the integration worker:
 * the 45 s ViewModel resolve cap must not kill an AniVault resolve —
 * see the 1.0.25 coordinator notes.)
 *
 * HEADERS: none are needed. The search, watch and proxied-m3u8 calls
 * were all verified live with plain curl (no Referer, no User-Agent),
 * so the links carry empty headers.
 *
 * 1.0.24 identity rule, applied here too: a title is either PROVEN to
 * be the requested one or it is not played. Every search result is
 * scored with [TitleNormalizer.isDuplicate] against the title
 * candidates (either direction, 0.80 threshold, season guard
 * included) and only the best passing result is used — the first
 * result is NEVER blind-picked (live search for "demon slayer"
 * returns "Onigiri" first). A failed proof returns
 * [NetworkFailure.NotFound].
 *
 * Every suspend function returns a [NetworkResult] and never throws,
 * except for coroutine cancellation, which is rethrown.
 */
private const val ANIVAULT_BASE =
  "https://anivault-scraper-production-f3b0.up.railway.app"

/** One search result: the AniList id the watch call needs, plus its own title. */
private data class AniVaultSearchResult(
  val anilistId: Int,
  val title: String,
  // fix213: release year when the search payload carries one
  // (null = unknown, never a mismatch on its own).
  val year: Int? = null,
  // fix213: every title form the payload carries (romaji /
  // English / native / synonyms when present), for identity
  // matching; [title] stays the display/matched title.
  val titles: List<String> = listOf(title),
)

/** What the watch call resolved to: the playlist URL and the English subtitle URL (if any). */
private data class AniVaultWatch(
  val playlistUrl: String,
  val englishSubtitleUrl: String?,
)

/** A passing search result with the score that ranked it best. */
private data class AniVaultPick(
  val result: AniVaultSearchResult,
  val score: Double,
)

class AniVaultApiClient(
  private val okHttpClient: OkHttpClient,
) {
  /**
   * Streams for one episode, or an error.
   *
   * Tries the title candidates in order (at most [MAX_SEARCH_ATTEMPTS]
   * search attempts), scores every returned result against ALL
   * candidates, and uses the best passing one. Then resolves the watch
   * call for that AniList id + [episodeNumber] and returns one
   * [StreamLink] per real master-playlist variant (1080p first when
   * present). [StreamLink.matchedTitle] is the search result's own
   * title, never the requested title restated.
   */
  suspend fun findEpisodeStreams(
    titleCandidates: List<String>,
    episodeNumber: Int,
  ): NetworkResult<List<StreamLink>> {
    return try {
      val candidates =
        titleCandidates.map { it.trim() }.filter { it.isNotBlank() }
          .distinct().take(MAX_SEARCH_ATTEMPTS)
      if (candidates.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      var lastSearchFailure: NetworkFailure? = null
      var anySearchSucceeded = false
      var bestPick: AniVaultPick? = null
      for (query in candidates) {
        when (val result = searchByTitle(query)) {
          is NetworkResult.Error -> lastSearchFailure = result.failure
          is NetworkResult.Success -> {
            anySearchSucceeded = true
            val pick = bestPassingResult(candidates, result.data)
            if (pick != null) {
              bestPick = pick
              break
            }
          }
        }
      }
      val pick = bestPick
        ?: return NetworkResult.Error(
          if (anySearchSucceeded) NetworkFailure.NotFound()
          else lastSearchFailure ?: NetworkFailure.NotFound(),
        )
      val watch =
        when (val result = fetchWatch(pick.result.anilistId, episodeNumber)) {
          is NetworkResult.Error -> return NetworkResult.Error(result.failure)
          is NetworkResult.Success -> result.data
        }
      val playlist = fetchText(watch.playlistUrl)
      val links = parseVariants(playlist, watch.playlistUrl, pick, watch)
      if (links.isEmpty()) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      NetworkResult.Success(links)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * fix213: prove which episodes AFTER the caller's current list
   * really exist here, for the details-page episode union. The
   * identity gate is stricter than playback's: the search result
   * must pass [TitleNormalizer.isDuplicate] AND [TitleMatcher]
   * (0.80 + shared-token + season agreement) against the title
   * candidates, and the release year must agree when both sides
   * know it — an uncertain match proves nothing. Episodes are
   * then probed one by one from `afterEpisode() + 1` upward; a
   * watch success (id + episode verified by [fetchWatch], real
   * playlist URL) is the only proof, the first failure stops the
   * probe, and at most [maxProbe] watch calls are made.
   * [afterEpisode] is re-read before every probe so episodes a
   * faster source just added are skipped instead of re-proven.
   * [onProven] fires per proven episode, in order, so the caller
   * can show each row as soon as it is proven (the cold watch
   * call can take ~44 s). Returns the proven episode numbers.
   * Never throws except cancellation.
   */
  suspend fun probeEpisodesAfter(
    titleCandidates: List<String>,
    seasonYear: Int?,
    // fix213: search strings may be shortened forms of the
    // candidates; identity is always proven against the FULL
    // titleCandidates, never against a shortened query.
    searchQueries: List<String> = titleCandidates,
    // fix232: cleaned identity forms (colon prefix, Persian
    // season suffix stripped), proven only behind the
    // season guard in bestPassingResult.
    cleanedCandidates: List<String> = emptyList(),
    afterEpisode: () -> Int,
    maxProbe: Int,
    onProven: (Int) -> Unit,
  ): List<Int> {
    return try {
      val candidates =
        titleCandidates.map { it.trim() }.filter { it.isNotBlank() }
          .distinct()
      val cleaned =
        cleanedCandidates.map { it.trim() }
          .filter { it.isNotBlank() && it !in candidates }
          .distinct()
      val queries =
        searchQueries.map { it.trim() }.filter { it.isNotBlank() }
          .distinct().take(MAX_SEARCH_ATTEMPTS)
      if (candidates.isEmpty() || queries.isEmpty() || maxProbe <= 0) {
        return emptyList()
      }
      var pick: AniVaultPick? = null
      for (query in queries) {
        // fix232: one retry on a transient search failure —
        // a single dropped request used to end the probe
        // before identity was even tried.
        var result = searchByTitle(query)
        if (result is NetworkResult.Error &&
          isTransient(result.failure)
        ) {
          delay(TRANSIENT_RETRY_DELAY_MS)
          result = searchByTitle(query)
        }
        if (result is NetworkResult.Success) {
          pick =
            bestPassingResult(
              candidates, result.data, seasonYear,
              strictIdentity = true,
              cleanedCandidates = cleaned,
            )
          if (pick != null) break
        }
      }
      val chosen = pick ?: run {
        DiagLogger.log(
          "ENRICH232",
          "anivault identity-unproven queries=${queries.size}",
        )
        return emptyList()
      }
      val proven = mutableListOf<Int>()
      var attempts = 0
      var next = afterEpisode() + 1
      while (attempts < maxProbe && next > 0) {
        // fix232: episodes already proven this process are
        // re-emitted from cache — leaving and reopening the
        // page no longer re-burns slow watch calls (and a
        // transient failure cannot un-prove them).
        val cachedMax = cachedProvenMax(chosen.result.anilistId)
        if (cachedMax != null && next <= cachedMax) {
          proven.add(next)
          onProven(next)
          next = maxOf(next + 1, afterEpisode() + 1)
          continue
        }
        attempts++
        var watch = fetchWatch(chosen.result.anilistId, next)
        if (watch is NetworkResult.Error &&
          isTransient(watch.failure)
        ) {
          // fix232: retry a transient failure once instead
          // of stopping the probe at the first dropped
          // request. NotFound still stops at once: that
          // episode really is not there.
          delay(TRANSIENT_RETRY_DELAY_MS)
          watch = fetchWatch(chosen.result.anilistId, next)
        }
        when (watch) {
          is NetworkResult.Success -> {
            proven.add(next)
            rememberProven(chosen.result.anilistId, next)
            onProven(next)
          }
          is NetworkResult.Error -> break
        }
        next = maxOf(next + 1, afterEpisode() + 1)
      }
      DiagLogger.log(
        "ENRICH232",
        "anivault proven=${proven.size} attempts=$attempts",
      )
      proven
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  /** Transient = worth one retry; NotFound/parsing never. */
  private fun isTransient(failure: NetworkFailure): Boolean =
    when (failure) {
      is NetworkFailure.Timeout,
      is NetworkFailure.NoInternet,
      is NetworkFailure.RateLimited,
      is NetworkFailure.SourceUnavailable,
      is NetworkFailure.Unknown -> true
      is NetworkFailure.HttpError -> failure.code >= 500
      else -> false
    }

  private fun cachedProvenMax(anilistId: Int): Int? =
    synchronized(provenCache) {
      val entry = provenCache[anilistId] ?: return@synchronized null
      if (System.currentTimeMillis() - entry.first >
        PROVEN_CACHE_TTL_MS
      ) {
        provenCache.remove(anilistId)
        null
      } else {
        entry.second
      }
    }

  private fun rememberProven(anilistId: Int, episode: Int) {
    synchronized(provenCache) {
      val current = provenCache[anilistId]?.second ?: 0
      provenCache[anilistId] =
        System.currentTimeMillis() to maxOf(current, episode)
      while (provenCache.size > PROVEN_CACHE_MAX_ENTRIES) {
        provenCache.remove(provenCache.keys.first())
      }
    }
  }

  /** `GET /api/search?q=<query>` — 10 results, `{id, malId, title, ...}`. */
  private suspend fun searchByTitle(
    query: String,
  ): NetworkResult<List<AniVaultSearchResult>> {
    return try {
      val url = "$ANIVAULT_BASE/api/search?q=" + URLEncoder.encode(query, "UTF-8")
      val json = JSONObject(fetchText(url))
      val results = json.optJSONArray("results") ?: JSONArray()
      val parsed = ArrayList<AniVaultSearchResult>()
      for (i in 0 until results.length()) {
        val item = results.optJSONObject(i) ?: continue
        val id = item.optInt("id", -1)
        val title = item.optString("title").trim()
        if (id <= 0 || title.isBlank()) continue
        val year =
          item.optInt("year", 0).takeIf { it > 0 }
            ?: item.optInt("seasonYear", 0).takeIf { it > 0 }
        // fix213: collect every title form present, so identity
        // can match romaji-vs-romaji or English-vs-English even
        // when the headline title is the other form. Absent
        // fields simply contribute nothing.
        val titles = mutableListOf(title)
        listOf(
          "romaji", "english", "native",
          "titleRomaji", "titleEnglish", "titleNative",
        ).forEach { key ->
          item.optString(key).trim().takeIf { it.isNotBlank() }
            ?.let { titles.add(it) }
        }
        item.optJSONObject("title")?.let { nested ->
          listOf("romaji", "english", "native", "userPreferred")
            .forEach { key ->
              nested.optString(key).trim()
                .takeIf { it.isNotBlank() }
                ?.let { titles.add(it) }
            }
        }
        item.optJSONArray("synonyms")?.let { synonyms ->
          for (k in 0 until synonyms.length()) {
            synonyms.optString(k).trim()
              .takeIf { it.isNotBlank() }
              ?.let { titles.add(it) }
          }
        }
        parsed.add(
          AniVaultSearchResult(
            anilistId = id,
            title = title,
            year = year,
            titles = titles.distinct(),
          )
        )
      }
      NetworkResult.Success(parsed)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * `GET /api/watch/anikoto/{anilistId}/{ep}/sub` — `{..., hlsProxyUrl,
   * subtitles: [{url, lang, ...}], ...}`. Prefers the proxied playlist
   * URL and falls back to the raw `m3u8` field when it is absent.
   * Verifies the response really is for the requested id + episode
   * when the server states them (a mismatch is [NetworkFailure.NotFound],
   * never a silently substituted episode).
   */
  private suspend fun fetchWatch(
    anilistId: Int,
    episodeNumber: Int,
  ): NetworkResult<AniVaultWatch> {
    return try {
      val url = "$ANIVAULT_BASE/api/watch/anikoto/$anilistId/$episodeNumber/sub"
      val watch = JSONObject(fetchText(url))
      val servedId = watch.optInt("anilistId", anilistId)
      val servedEpisode = watch.optInt("episode", episodeNumber)
      if (servedId != anilistId || servedEpisode != episodeNumber) {
        return NetworkResult.Error(NetworkFailure.NotFound())
      }
      val playlistUrl =
        watch.optString("hlsProxyUrl").trim()
          .ifBlank { watch.optString("m3u8").trim() }
      if (playlistUrl.isBlank()) {
        return NetworkResult.Error(
          NetworkFailure.ParsingError(
            IllegalStateException("AniVault watch has no playlist URL"),
          ),
        )
      }
      val englishSubtitleUrl =
        firstEnglishSubtitleUrl(watch.optJSONArray("subtitles"))
      NetworkResult.Success(
        AniVaultWatch(
          playlistUrl = playlistUrl,
          englishSubtitleUrl = englishSubtitleUrl,
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(mapFailure(e))
    }
  }

  /**
   * First ENGLISH subtitle track's URL, or null. The live response
   * carries English, Portuguese, Spanish and one "Unknown" track
   * (thumbnail .vtt) — only a track whose `lang` is English counts.
   * No English track means null, never a faked or non-English URL.
   */
  private fun firstEnglishSubtitleUrl(subtitles: JSONArray?): String? {
    if (subtitles == null) return null
    for (i in 0 until subtitles.length()) {
      val track = subtitles.optJSONObject(i) ?: continue
      val lang = track.optString("lang").trim().lowercase()
      val isEnglish = lang == "english" || lang.startsWith("eng")
      if (!isEnglish) continue
      val url = track.optString("url").trim()
      if (url.isNotBlank()) return url
    }
    return null
  }

  /**
   * Master-playlist variants: one [StreamLink] per real
   * `#EXT-X-STREAM-INF` line. `#EXT-X-I-FRAME-STREAM-INF` lines are
   * NOT variants (they carry their URI inline) and are skipped — the
   * exact `#EXT-X-STREAM-INF:` prefix is what keeps them out.
   * `RESOLUTION=WxH` becomes the quality label through
   * [normalizeQualityLabel] (e.g. `1920x1080` -> "1080p"); a variant
   * without a usable resolution keeps "" (unknown, never guessed).
   * Relative variant URLs resolve against the playlist URL.
   */
  private fun parseVariants(
    playlist: String,
    playlistUrl: String,
    pick: AniVaultPick,
    watch: AniVaultWatch,
  ): List<StreamLink> {
    val lines = playlist.lines().map { it.trim() }
    val byUrl = LinkedHashMap<String, StreamLink>()
    val heights = HashMap<String, Int>()
    var index = 0
    while (index < lines.size) {
      val line = lines[index]
      if (!line.startsWith("#EXT-X-STREAM-INF:")) {
        index++
        continue
      }
      val match = RESOLUTION_REGEX.find(line)
      val resolution =
        if (match != null) "${match.groupValues[1]}x${match.groupValues[2]}" else ""
      val height = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
      // The variant URL is the line right after the #EXT-X-STREAM-INF
      // line — nothing else. If it is blank or another tag, this
      // variant has no URL and is skipped (never borrow the next
      // variant's URL).
      val next = index + 1
      val rawUrl =
        lines.getOrNull(next)?.takeIf { it.isNotBlank() && !it.startsWith("#") }
      index = next + 1
      if (rawUrl == null) continue
      val variantUrl = resolveUrl(playlistUrl, rawUrl)
      if (variantUrl.isBlank()) continue
      byUrl.getOrPut(variantUrl) {
        StreamLink(
          url = variantUrl,
          qualityLabel = normalizeQualityLabel(resolution),
          isDirectHlsOrVideo = true,
          // "Subtitled, not dubbed" — see the file header: the
          // subtitles are ENGLISH (subtitleUrl), never Persian.
          audioType = StreamAudioType.PERSIAN_SUB,
          source = StreamingSource.ANIVAULT,
          headers = emptyMap(),
          matchedTitle = pick.result.title,
          downloadUrl = variantUrl,
          subtitleUrl = watch.englishSubtitleUrl,
          audioLanguage = "ja",
        )
      }
      heights[variantUrl] = height
    }
    return byUrl.values.sortedByDescending { heights[it.url] ?: 0 }
  }

  /**
   * Best passing search result across [candidates], or null when no
   * result proves the identity. Ranked by the best score in either
   * direction; the gate is [TitleNormalizer.isDuplicate] (0.80, season
   * guard included) against the candidate that scored best.
   */
  private fun bestPassingResult(
    candidates: List<String>,
    results: List<AniVaultSearchResult>,
    // fix213/fix232: when non-null (episode-union probe), a
    // result whose own year is known and differs by more
    // than one year is rejected, unless the title match is
    // exact — sources disagree on a season's year often.
    seasonYear: Int? = null,
    // fix213: episode-union probe also requires TitleMatcher's
    // token/season gate, even when the year is unknown.
    strictIdentity: Boolean = false,
    // fix232: cleaned identity forms, season-guarded below.
    cleanedCandidates: List<String> = emptyList(),
  ): AniVaultPick? {
    var best: AniVaultPick? = null
    for (result in results) {
      // fix232: identity over EVERY title form the result
      // carries (romaji/English/native/synonyms), not only
      // the headline title — a romaji headline used to fail
      // the proof against an English candidate even when
      // the payload itself carried that English form.
      fun bestScoreOver(forms: List<String>): Double {
        var score = 0.0
        for (candidate in forms) {
          for (title in result.titles) {
            score = maxOf(
              score,
              TitleNormalizer.score(candidate, title),
              TitleNormalizer.score(title, candidate),
            )
          }
        }
        return score
      }
      fun duplicateOver(forms: List<String>): Boolean =
        forms.any { candidate ->
          result.titles.any { title ->
            TitleNormalizer.isDuplicate(candidate, title)
          }
        }
      var bestScore = bestScoreOver(candidates)
      var proven = duplicateOver(candidates)
      var matcherProven =
        !strictIdentity ||
          TitleMatcher.findBestMatch(candidates, result.titles) != null
      if ((!proven || !matcherProven) &&
        cleanedCandidates.isNotEmpty() &&
        cleanedSeasonGuardPasses(candidates, result.titles)
      ) {
        // Cleaned forms may only ADD a proof the full forms
        // missed, and only behind the season guard.
        if (!proven) proven = duplicateOver(cleanedCandidates)
        if (!matcherProven) {
          matcherProven =
            TitleMatcher.findBestMatch(
              cleanedCandidates, result.titles,
            ) != null
        }
        bestScore = maxOf(bestScore, bestScoreOver(cleanedCandidates))
      }
      if (!proven || !matcherProven) continue
      if (seasonYear != null && result.year != null &&
        abs(seasonYear - result.year) > 1 && bestScore < 0.99
      ) {
        continue
      }
      if (best == null || bestScore > best.score) {
        best = AniVaultPick(result = result, score = bestScore)
      }
    }
    return best
  }

  /**
   * fix232 season guard for cleaned forms: when the full
   * candidates state season N > 1, a cleaned form (which
   * dropped that marker) may only match a result that
   * itself states season N — never the season-1 entry
   * carrying the bare title.
   */
  private fun cleanedSeasonGuardPasses(
    candidates: List<String>,
    resultTitles: List<String>,
  ): Boolean {
    val baseSeason = seasonNumberOf(candidates) ?: return true
    if (baseSeason <= 1) return true
    return resultTitles.any {
      TitleMatcher.extractSeasonKey(it) == "s" + baseSeason
    }
  }

  /** Season number stated by any candidate, or null. */
  private fun seasonNumberOf(candidates: List<String>): Int? {
    val persianOrdinals =
      mapOf(
        "اول" to 1, "دوم" to 2, "سوم" to 3, "چهارم" to 4,
        "پنجم" to 5, "ششم" to 6, "هفتم" to 7, "هشتم" to 8,
        "نهم" to 9, "دهم" to 10,
      )
    for (title in candidates) {
      TitleMatcher.extractSeasonKey(title)
        ?.takeIf { it.startsWith("s") }
        ?.drop(1)?.toIntOrNull()
        ?.let { return it }
      val words = title.trim().split(' ').filter { it.isNotBlank() }
      val seasonIndex = words.indexOf("فصل")
      if (seasonIndex >= 0 && seasonIndex + 1 < words.size) {
        val next = words[seasonIndex + 1]
        persianOrdinals[next]?.let { return it }
        next.map { ch ->
          when (ch) {
            in '۰'..'۹' -> '0' + (ch - '۰')
            in '٠'..'٩' -> '0' + (ch - '٠')
            else -> ch
          }
        }.joinToString("").toIntOrNull()?.let { return it }
      }
    }
    return null
  }

  private suspend fun fetchText(url: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        .build()
    return okHttpClient.fetchTextCancellable(request)
  }

  private fun resolveUrl(baseUrl: String, ref: String): String {
    if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
    return try {
      URL(URL(baseUrl), ref).toString()
    } catch (_: Exception) {
      ref
    }
  }

  private fun mapFailure(e: Exception): NetworkFailure =
    when (e) {
      is UnknownHostException -> NetworkFailure.NoInternet(e)
      is SocketTimeoutException -> NetworkFailure.Timeout(e)
      is HttpStatusException ->
        when (e.code) {
          404 -> NetworkFailure.NotFound(e)
          429 -> NetworkFailure.RateLimited(null, e)
          else -> NetworkFailure.HttpError(e.code, e.message, e)
        }
      is JSONException -> NetworkFailure.ParsingError(e)
      is IOException -> NetworkFailure.NoInternet(e)
      else -> NetworkFailure.Unknown(e)
    }

  private companion object {
    /** At most 3 search attempts (title candidates, in order). */
    const val MAX_SEARCH_ATTEMPTS = 3

    // fix232: proven-episode cache (anilistId -> proven
    // max episode), process-wide so reopening details
    // re-emits proven rows without new watch calls.
    val provenCache =
      LinkedHashMap<Int, Pair<Long, Int>>()
    const val PROVEN_CACHE_TTL_MS = 30 * 60 * 1000L
    const val PROVEN_CACHE_MAX_ENTRIES = 64
    const val TRANSIENT_RETRY_DELAY_MS = 1_500L

    val RESOLUTION_REGEX = Regex("RESOLUTION=(\\d+)x(\\d+)")
  }
}
