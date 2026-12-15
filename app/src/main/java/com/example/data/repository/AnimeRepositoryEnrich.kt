package com.example.data.repository

import com.example.data.remote.adult.rescueAdultDetailsByTitle
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.FilmjooSearchResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.TitleMatcher
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import com.example.domain.repository.DetailsRefreshOutcome
import com.example.domain.repository.DetailsRefreshSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

// fix232: details episode union + manual details refresh,
// split from AnimeRepositoryImpl (push payload cap, same
// pattern as AnimeRepositoryHomeFallback/Posters).
//
// Episode-behind fixes (Kashita: Animex stuck at 9 while
// AniVault proved 10-12):
// - enrichFrom no longer stops at the first non-empty hit:
//   matched hits UNION, queries keep going until the union
//   is ahead of the base list (or caps/deadline), and each
//   query/hit gets its own timeout slice so a slow first
//   query cannot starve the Latin one behind it.
// - Identity also tries cleaned title forms (colon prefix,
//   Persian season suffix stripped) behind a season guard,
//   and the year gate tolerates +-1 (exact title match
//   bypasses it) instead of demanding equality.
// - Bolbol is asked even when its index is not warm yet:
//   searchIndex loads the index itself under the leg
//   timeout, instead of the leg being skipped silently.
// - Every leg logs one diagnostic line (source, answered,
//   found, ahead) so a phone test is never blind again.
// - Manual refresh (forceRefresh) bypasses the positive
//   AND negative enrich caches, runs the legs in section
//   order (Filmjoo, Animex, Bolbol, AniVault) with
//   progress callbacks, and writes the fresh result back
//   to the cache.
//
// fix234: AniVault is checked right after Filmjoo in the
// episode union (Filmjoo, AniVault, Animex, Bolbol) so an
// ahead episode it proves lands without waiting for the
// Animex/Bolbol legs. Nothing else moves: section order,
// home/search ordering (popular/latest), titles, details
// metadata and playback resolution are unchanged — AniVault
// stays the last-resort playback source and dub still never
// plays. Merge ranks (main > Filmjoo > Animex > Bolbol >
// AniVault placeholder) decide which entry owns a
// (season, episode) key, so the Filmjoo Persian-sub entry
// wins its key even when the AniVault placeholder arrived
// first; keys never cross seasons and nothing is removed.

private const val FILMJOO_ENRICH_TIMEOUT_MS = 45_000L
private const val ENRICH_SOURCE_TIMEOUT_MS = 30_000L
private const val ANIVAULT_ENRICH_TIMEOUT_MS = 180_000L
private const val ANIVAULT_MAX_PROBE = 6
private const val MAX_ENRICH_QUERIES = 6
private const val MAX_ENRICH_HITS_PER_QUERY = 3
private const val MAX_ENRICH_HITS_TOTAL = 6
private const val ENRICH_NEGATIVE_CACHE_TTL_MS = 60_000L
private const val ENRICH_POSITIVE_CACHE_TTL_MS = 5 * 60 * 1000L
private const val MAX_CACHED_PAGES = 24
private const val MAX_SEARCH_HITS_PER_SOURCE = 10
private const val MAX_FILMJO0_SEASONS = 10
private const val FILMJO0_MEDIA_ID_TIMEOUT_MS = 5_000L
private const val MAX_FILMJO0_CACHED_HITS = 64
private const val MAX_AIRED_GAP_FILL = 12

// fix234: episode-union merge ranks. Higher wins the same
// (season, episode) key; main metadata is never replaced and
// an AniVault existence placeholder loses to every real
// source entry, Filmjoo (Persian sub) above all.
private const val MERGE_RANK_MAIN = 4
private const val MERGE_RANK_FILMJOO = 3
private const val MERGE_RANK_ANIMEX = 2
private const val MERGE_RANK_BOLBOL = 1
private const val MERGE_RANK_ANIVAULT = 0

// fix239: Filmjoo cooldown. Its API host answers 404 from
// the app route (live 2026-12-13; the v2 backend Amin's
// phone app uses is not in this code), so every background
// union burned a full leg of failed queries before the
// snapshot could settle. After two consecutive failed
// legs the background union skips Filmjoo for 30 minutes;
// the manual refresh (forceRefresh) always tries it, a
// success clears the cooldown at once, and expiry retries
// on its own — never declared dead, reconnects by itself
// if it returns. Other legs, order and ranks unchanged.
private const val FILMJOO_COOLDOWN_MS = 30 * 60 * 1000L
private const val FILMJOO_FAILURES_BEFORE_COOLDOWN = 2
private val filmjooCooldownLock = Any()
private var filmjooConsecutiveFailures = 0
private var filmjooCooldownUntilMs = 0L

private fun filmjooInCooldown(): Boolean =
  synchronized(filmjooCooldownLock) {
    System.currentTimeMillis() < filmjooCooldownUntilMs
  }

private fun noteFilmjooLegResult(answered: Boolean) {
  synchronized(filmjooCooldownLock) {
    if (answered) {
      filmjooConsecutiveFailures = 0
      filmjooCooldownUntilMs = 0L
    } else {
      filmjooConsecutiveFailures++
      if (filmjooConsecutiveFailures >=
        FILMJOO_FAILURES_BEFORE_COOLDOWN
      ) {
        filmjooCooldownUntilMs =
          System.currentTimeMillis() + FILMJOO_COOLDOWN_MS
        DiagLogger.log(
          "ENRICH232",
          "leg=filmjoo cooldown " +
            FILMJOO_COOLDOWN_MS / 60000 + "m after " +
            filmjooConsecutiveFailures + " failed legs",
        )
      }
    }
  }
}

/**
 * fix232: manual «آپدیت» dispatch for every section.
 * Normal anime re-runs the episode union forced and
 * sequential; hentai/animation re-fetch details forced
 * (catalog manual / guards bypassed / episode union in
 * AdultResolver); a sex video re-enriches forced. Adult
 * gate and blacklist live inside those paths and are not
 * touched here.
 */
internal suspend fun AnimeRepositoryImpl.refreshDetailsInternal(
  anime: Anime,
  onProgress: ((DetailsRefreshSource) -> Unit)?,
  onPartial: ((Anime) -> Unit)?,
): DetailsRefreshOutcome {
  val kind = SourceIds.kindOf(anime.id)
  return when (kind) {
    SourceIds.SourceKind.FILMJOO,
    SourceIds.SourceKind.ANIMEX,
    SourceIds.SourceKind.BOLBOL_JAN ->
      enrichNormalEpisodesInternal(
        anime = anime,
        onPartial = onPartial,
        forceRefresh = true,
        sequential = true,
        onProgress = onProgress,
      )
    SourceIds.SourceKind.HANIME,
    SourceIds.SourceKind.HENTAI_FALLBACK,
    SourceIds.SourceKind.ANIMATION -> {
      val resolver = adultResolver
        ?: return DetailsRefreshOutcome(null, false)
      when (
        val result = resolver.fetchDetails(
          anime.id,
          forceRefresh = true,
          onProgress = onProgress,
        )
      ) {
        is NetworkResult.Success -> {
          // fix253: a forced re-fetch that answers hollow
          // (success with no episode rows) is not healed —
          // the same title rescue the error branch runs gets
          // its chance, and only a rescued copy that actually
          // carries episodes replaces the hollow answer. This
          // is what the automatic first-entry rescue and the
          // manual «آپدیت» both land on.
          val data =
            if (result.data.episodes.isNotEmpty()) {
              result.data
            } else {
              val rescued =
                resolver.rescueAdultDetailsByTitle(
                  anime.id,
                  anime.displayTitle,
                  anime.coverImageUrl,
                )
              (rescued as? NetworkResult.Success)?.data
                ?.takeIf { it.episodes.isNotEmpty() }
                ?: result.data
            }
          onPartial?.invoke(data)
          DetailsRefreshOutcome(data, true)
        }
        is NetworkResult.Error -> {
          // fix252: the forced re-fetch failed (catalog
          // asleep, registry entry lost/crossed) — rescue by
          // the known card title inside the same section
          // instead of repeating the dead path. The seed-only
          // page carries that title, so «آپدیت» can heal it.
          val rescued =
            resolver.rescueAdultDetailsByTitle(
              anime.id,
              anime.displayTitle,
              anime.coverImageUrl,
            )
          val data =
            (rescued as? NetworkResult.Success)?.data
          if (data != null) onPartial?.invoke(data)
          DetailsRefreshOutcome(data, data != null)
        }
      }
    }
    SourceIds.SourceKind.SEXVIDEO -> {
      onProgress?.invoke(DetailsRefreshSource.SEXVIDEO_SOURCES)
      val enriched = adultResolver?.enrichSexVideoDetails(
        anime.id,
        forceRefresh = true,
      )
      // fix252: registry + last-seen both gone leaves the
      // enrich nothing to ask — rescue by the known card
      // title on the sex-video sources. fix253: an enrich
      // that answers hollow (metadata but no episode row)
      // gets the same rescue; only a rescued copy carrying
      // episodes replaces it.
      val rescued =
        if (enriched != null && enriched.episodes.isNotEmpty()) {
          null
        } else {
          val result =
            adultResolver?.rescueAdultDetailsByTitle(
              anime.id,
              anime.displayTitle,
              anime.coverImageUrl,
            )
          (result as? NetworkResult.Success)?.data
        }
      val fresh =
        rescued?.takeIf { it.episodes.isNotEmpty() }
          ?: enriched ?: rescued
      if (fresh != null) onPartial?.invoke(fresh)
      DetailsRefreshOutcome(fresh, fresh != null)
    }
    else -> DetailsRefreshOutcome(null, false)
  }
}

/**
 * fix212/fix213/fix232: episode union across the normal
 * sources. Identity must pass [TitleMatcher] (0.80 +
 * token/season, cleaned forms behind the season guard)
 * and the year gate (+-1, exact match bypasses). Union by
 * (season, episode), main metadata wins, nothing removed,
 * order always (season, episode); existence entries count
 * even when the episode itself is a dub row elsewhere —
 * playback still resolves subtitle-only as before.
 */
internal suspend fun AnimeRepositoryImpl.enrichNormalEpisodesInternal(
  anime: Anime,
  onPartial: ((Anime) -> Unit)?,
  forceRefresh: Boolean = false,
  sequential: Boolean = false,
  onProgress: ((DetailsRefreshSource) -> Unit)? = null,
): DetailsRefreshOutcome {
  val kind = SourceIds.kindOf(anime.id)
  if (kind != SourceIds.SourceKind.FILMJOO &&
    kind != SourceIds.SourceKind.ANIMEX &&
    kind != SourceIds.SourceKind.BOLBOL_JAN
  ) {
    return DetailsRefreshOutcome(null, false)
  }
  val maxKey =
    anime.episodes.maxWithOrNull(
      compareBy<Episode> { it.seasonNumber ?: 1 }
        .thenBy { it.episodeNumber },
    )?.let { (it.seasonNumber ?: 1).toString() + ":" + it.episodeNumber }
      ?: "none"
  val cacheKey = anime.id.toString() + "|" + maxKey + "|" +
    anime.episodes.size
  if (!forceRefresh) {
    synchronized(enrichEpisodesCache) {
      enrichEpisodesCache[cacheKey]
        ?.takeIf { System.currentTimeMillis() < it.first }
        ?.let { return DetailsRefreshOutcome(it.second, true) }
    }
  }
  val candidates =
    (titleCandidatesFor(anime) + anime.displayTitle)
      .filter { it.isNotBlank() }
      .distinct()
  if (candidates.isEmpty()) {
    return DetailsRefreshOutcome(null, false)
  }
  val cleanedCandidates = cleanedTitleForms(candidates)
  val baseSeason = seasonNumberOf(candidates)
  val mainSeasons =
    anime.episodes.map { it.seasonNumber ?: 1 }
      .distinct().sorted()
  val filmjooSeasons =
    (mainSeasons.ifEmpty { listOf(1) } +
      listOf((mainSeasons.maxOrNull() ?: 1) + 1))
      .distinct().filter { it in 1..MAX_FILMJO0_SEASONS }
  val merged = LinkedHashMap<Pair<Int, Int>, Episode>()
  // fix234: which source owns each (season, episode) key.
  // Main metadata is never replaced; a leg entry only ever
  // replaces a strictly lower-ranked entry for the SAME key.
  val mergedRank = HashMap<Pair<Int, Int>, Int>()
  anime.episodes.forEach { episode ->
    val key =
      (episode.seasonNumber ?: 1) to episode.episodeNumber
    if (merged.putIfAbsent(key, episode) == null) {
      mergedRank[key] = MERGE_RANK_MAIN
    }
  }
  val mainCount = merged.size
  val baseMax: Pair<Int, Int>? =
    merged.keys.maxWithOrNull(
      compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second },
    )
  val mergedLock = Any()

  fun snapshotLocked(): Anime {
    val episodes =
      merged.values.sortedWith(
        compareBy<Episode> { it.seasonNumber ?: 1 }
          .thenBy { it.episodeNumber },
      )
    return anime.copy(
      episodes = episodes,
      episodesCount =
        maxOf(anime.episodesCount ?: 0, episodes.size)
          .takeIf { it > 0 },
    )
  }

  // Merge one hit's episodes; emit on growth or on a rank
  // upgrade of an existing key (fix234: the Filmjoo entry
  // replacing an AniVault placeholder for the same season
  // and episode), so rows land progressively while later
  // queries still run. A lower/equal rank never replaces,
  // and no key is ever removed or moved across seasons.
  fun mergeAndEmit(episodes: List<Episode>, rank: Int) {
    if (episodes.isEmpty()) return
    val snapshot =
      synchronized(mergedLock) {
        var changed = false
        episodes.forEach { episode ->
          if (episode.episodeNumber > 0) {
            val key =
              (episode.seasonNumber ?: 1) to
                episode.episodeNumber
            val existingRank = mergedRank[key]
            if (existingRank == null) {
              merged[key] = episode
              mergedRank[key] = rank
              changed = true
            } else if (rank > existingRank) {
              val existing = merged.getValue(key)
              merged[key] = episode.copy(
                animeId = existing.animeId,
                seasonNumber = episode.seasonNumber
                  ?: existing.seasonNumber,
              )
              mergedRank[key] = rank
              changed = true
            }
          }
        }
        if (changed) snapshotLocked() else null
      }
    if (snapshot != null) onPartial?.invoke(snapshot)
  }

  fun contiguousAfter(season: Int, start: Int): Int =
    synchronized(mergedLock) {
      var current = start
      while (merged.containsKey(season to (current + 1))) {
        current++
      }
      current
    }

  // fix234: an ahead episode a real later leg (Animex/Bolbol)
  // brought in — the AniVault recheck condition below.
  fun hasLaterLegEpisodeAfter(season: Int, episode: Int): Boolean =
    synchronized(mergedLock) {
      mergedRank.any { (key, rank) ->
        key.first == season && key.second > episode &&
          (rank == MERGE_RANK_ANIMEX ||
            rank == MERGE_RANK_BOLBOL)
      }
    }

  // One leg per other source: Filmjoo, then AniVault
  // (fix234: early, so a proven ahead episode is not stuck
  // behind Animex/Bolbol), then Animex, then Bolbol. Each leg
  // answers true when its source responded at all (even
  // with nothing new); false = timeout/failure, which the
  // manual refresh reports as an incomplete check.
  val legs =
    mutableListOf<Pair<DetailsRefreshSource, suspend () -> Boolean>>()
  val filmjoo = filmjooApiClient
  // fix239: background union skips a cooling-down Filmjoo
  // (the leg is simply absent, so completeness is judged
  // by the legs that ran); manual refresh always tries.
  if (kind != SourceIds.SourceKind.FILMJOO && filmjoo != null &&
    !forceRefresh && filmjooInCooldown()
  ) {
    DiagLogger.log("ENRICH232", "leg=filmjoo cooldown-skip")
  }
  if (kind != SourceIds.SourceKind.FILMJOO && filmjoo != null &&
    (forceRefresh || !filmjooInCooldown())
  ) {
    legs += DetailsRefreshSource.FILMJOO to suspend {
      val answered = enrichFrom(
        sourceName = "filmjoo",
        queries = enrichQueries(candidates, persianFirst = true),
        candidates = candidates,
        cleanedCandidates = cleanedCandidates,
        baseSeason = baseSeason,
        anime = anime,
        timeoutMs = FILMJOO_ENRICH_TIMEOUT_MS,
        baseMax = baseMax,
        search = { query ->
          filmjoo.search(query).take(MAX_SEARCH_HITS_PER_SOURCE)
        },
        titles = { hit -> listOf(hit.titleEn, hit.titleFa) },
        year = { null },
        episodes = { hit ->
          filmjooUnionEpisodes(hit, anime.id, filmjooSeasons)
        },
        onFound = { found ->
          mergeAndEmit(found, MERGE_RANK_FILMJOO)
        },
      )
      noteFilmjooLegResult(answered)
      answered
    }
  }
  val aniVault = aniVaultApiClient
  val singleSeason = mainSeasons.singleOrNull()
  val lastEpisode =
    anime.episodes
      .filter { (it.seasonNumber ?: 1) == singleSeason }
      .maxOfOrNull { it.episodeNumber }
  // fix234: conditional AniVault recheck, appended after the
  // Bolbol leg below. Checking AniVault early must not lose
  // an episode the old last-place order could prove: when
  // its probe hit the cap, or stopped at a missing episode
  // that Animex/Bolbol then filled, the recheck probes again
  // from the new contiguous end. Sequential refresh only;
  // parallel loads keep the single early probe as before.
  var aniVaultRecheckLeg:
    Pair<DetailsRefreshSource, suspend () -> Boolean>? = null
  if (aniVault != null && singleSeason != null &&
    lastEpisode != null && lastEpisode > 0
  ) {
    var firstAnswered = false
    var firstProven = 0
    var firstContiguousEnd = lastEpisode
    suspend fun runAniVaultProbe(): Pair<Boolean, Int> {
      val startMs = System.currentTimeMillis()
      var provenCount = 0
      val answered =
        withTimeoutOrNull(ANIVAULT_ENRICH_TIMEOUT_MS) {
          try {
            aniVault.probeEpisodesAfter(
              titleCandidates = candidates,
              cleanedCandidates = cleanedCandidates,
              seasonYear = anime.seasonYear,
              searchQueries =
                enrichQueries(candidates, persianFirst = false),
              afterEpisode = {
                contiguousAfter(singleSeason, lastEpisode)
              },
              maxProbe = ANIVAULT_MAX_PROBE,
              onProven = { episodeNumber ->
                provenCount++
                mergeAndEmit(
                  listOf(
                    Episode(
                      animeId = anime.id,
                      episodeNumber = episodeNumber,
                      title = "",
                      seasonNumber = singleSeason,
                    )
                  ),
                  MERGE_RANK_ANIVAULT,
                )
              },
            )
            true
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            false
          }
        } ?: false
      DiagLogger.log(
        "ENRICH232",
        "leg=anivault answered=$answered proven=$provenCount " +
          "ms=${System.currentTimeMillis() - startMs}",
      )
      return answered to provenCount
    }
    legs += DetailsRefreshSource.ANIVAULT to suspend {
      val (answered, proven) = runAniVaultProbe()
      firstAnswered = answered
      firstProven = proven
      firstContiguousEnd =
        contiguousAfter(singleSeason, lastEpisode)
      answered
    }
    aniVaultRecheckLeg =
      DetailsRefreshSource.ANIVAULT to suspend {
        if (!sequential || !firstAnswered) {
          true
        } else {
          val contiguous =
            contiguousAfter(singleSeason, lastEpisode)
          val laterExtended = contiguous > firstContiguousEnd
          val capShifted =
            firstProven >= ANIVAULT_MAX_PROBE &&
              hasLaterLegEpisodeAfter(singleSeason, lastEpisode)
          if (!laterExtended && !capShifted) {
            true
          } else {
            DiagLogger.log(
              "ENRICH232",
              "leg=anivault recheck contiguous=$contiguous " +
                "firstProven=$firstProven",
            )
            runAniVaultProbe().first
          }
        }
      }
  } else {
    DiagLogger.log(
      "ENRICH232",
      "leg=anivault skipped client=${aniVault != null} " +
        "seasons=${mainSeasons.size} last=$lastEpisode",
    )
  }
  if (kind != SourceIds.SourceKind.ANIMEX &&
    animexApiClient != null
  ) {
    legs += DetailsRefreshSource.ANIMEX to suspend {
      enrichFrom(
        sourceName = "animex",
        queries = enrichQueries(candidates, persianFirst = false),
        candidates = candidates,
        cleanedCandidates = cleanedCandidates,
        baseSeason = baseSeason,
        anime = anime,
        timeoutMs = ENRICH_SOURCE_TIMEOUT_MS,
        baseMax = baseMax,
        search = { query -> searchAnimex(query).orEmpty() },
        titles = { hit -> hit.titleCandidates + hit.displayTitle },
        year = { hit -> hit.seasonYear },
        episodes = { hit -> animexUnionEpisodes(hit, anime.id) },
        onFound = { found -> mergeAndEmit(found, MERGE_RANK_ANIMEX) },
      )
    }
  }
  // fix232: no isIndexReady gate — searchBolbol loads the
  // index itself; a cold index used to skip this leg in
  // silence. The per-query timeout bounds the load.
  if (kind != SourceIds.SourceKind.BOLBOL_JAN &&
    bolbolJanClient != null
  ) {
    legs += DetailsRefreshSource.BOLBOL to suspend {
      enrichFrom(
        sourceName = "bolbol",
        queries = enrichQueries(candidates, persianFirst = true),
        candidates = candidates,
        cleanedCandidates = cleanedCandidates,
        baseSeason = baseSeason,
        anime = anime,
        timeoutMs = ENRICH_SOURCE_TIMEOUT_MS,
        baseMax = baseMax,
        search = { query -> searchBolbol(query).orEmpty() },
        titles = { hit -> hit.titleCandidates + hit.displayTitle },
        year = { hit -> hit.seasonYear },
        episodes = { hit -> bolbolUnionEpisodes(hit, anime.id) },
        onFound = { found -> mergeAndEmit(found, MERGE_RANK_BOLBOL) },
      )
    }
  }

  aniVaultRecheckLeg?.let { legs += it }

  val answeredLegs: List<Boolean> =
    if (sequential) {
      legs.map { (source, leg) ->
        onProgress?.invoke(source)
        try {
          leg()
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          false
        }
      }
    } else {
      coroutineScope {
        legs.map { (_, leg) ->
          async {
            try {
              leg()
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              false
            }
          }
        }.awaitAll()
      }
    }
  val complete = answeredLegs.all { it }
  val snapshot =
    synchronized(mergedLock) { snapshotLocked() }
  val grew = synchronized(mergedLock) { merged.size > mainCount }
  synchronized(enrichEpisodesCache) {
    if (enrichEpisodesCache.size >= MAX_CACHED_PAGES) {
      enrichEpisodesCache.clear()
    }
    // fix213/fix232: positive union cached 5 min;
    // nothing-added only briefly. A forced refresh writes
    // its fresh result over whatever was cached.
    val ttl =
      if (grew) {
        ENRICH_POSITIVE_CACHE_TTL_MS
      } else {
        ENRICH_NEGATIVE_CACHE_TTL_MS
      }
    enrichEpisodesCache[cacheKey] =
      System.currentTimeMillis() + ttl to
        snapshot.takeIf { grew }
  }
  DiagLogger.log(
    "ENRICH232",
    "done id=${anime.id} grew=$grew complete=$complete " +
      "answered=${answeredLegs.count { it }} " +
      "force=$forceRefresh legs=${answeredLegs.size}",
  )
  return DetailsRefreshOutcome(
    snapshot,
    complete,
    answeredLegs.any { it },
  )
}

/**
 * fix232: cleaned identity forms — colon prefix and the
 * title minus a trailing Persian season suffix
 * («فصل دوم» / «فصل ۲»). Only forms that differ from every
 * full candidate are returned; the season guard in
 * [identityScore] decides when they may prove identity.
 */
private fun cleanedTitleForms(candidates: List<String>): List<String> {
  val forms = LinkedHashSet<String>()
  for (title in candidates) {
    val prefix = title.substringBefore(':')
      .substringBefore('：').trim()
    if (prefix.length >= 3 && prefix != title) forms += prefix
    val words = title.trim().split(' ').filter { it.isNotBlank() }
    if (words.size >= 3 && words[words.size - 2] == "فصل") {
      forms += words.dropLast(2).joinToString(" ")
    } else if (words.size >= 2 &&
      words.last().startsWith("فصل") && words.last().length > 3
    ) {
      forms += words.dropLast(1).joinToString(" ")
    }
  }
  return forms.filter { it.length >= 3 && it !in candidates }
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

/**
 * Identity score of one hit, or null when unproven. Full
 * candidates first; cleaned forms only behind the season
 * guard: when the base title states season N > 1, a
 * cleaned form (which dropped that marker) may only match
 * a hit that itself states season N — never the season-1
 * entry that happens to carry the bare title.
 */
private fun identityScore(
  candidates: List<String>,
  cleanedCandidates: List<String>,
  baseSeason: Int?,
  hitTitles: List<String>,
): Double? {
  TitleMatcher.findBestMatch(candidates, hitTitles)
    ?.let { return it.score }
  if (cleanedCandidates.isEmpty()) return null
  if (baseSeason != null && baseSeason > 1 &&
    hitTitles.none {
      TitleMatcher.extractSeasonKey(it) == "s" + baseSeason
    }
  ) {
    return null
  }
  return TitleMatcher.findBestMatch(cleanedCandidates, hitTitles)
    ?.score
}

/**
 * fix213: search strings for one union source, best
 * first: its filing script first (Persian Filmjoo/Bolbol,
 * Latin Animex/AniVault), plus short colon-prefix
 * variants. Identity is proven against the candidates,
 * never against a shortened query alone.
 */
private fun enrichQueries(
  candidates: List<String>,
  persianFirst: Boolean,
): List<String> {
  fun isPersianScript(title: String): Boolean =
    title.any { it.code in 0x0600..0x06FF }
  val ordered =
    candidates.sortedByDescending {
      isPersianScript(it) == persianFirst
    }
  return buildList {
    ordered.forEach { title ->
      add(title)
      val prefix = title.substringBefore(':').trim()
      if (prefix.length >= 3 && prefix != title) add(prefix)
    }
  }.distinct().take(MAX_ENRICH_QUERIES)
}

/**
 * fix232: one other source's leg. Matched hits UNION
 * (best-first, capped per query and overall); queries
 * continue until the union is ahead of the base list, so
 * a behind entry answering first can no longer hide the
 * ahead entry behind a later query. Each search and each
 * episode fetch gets its own [timeoutMs] slice inside a
 * 3x leg deadline. Returns true when at least one search
 * answered. [onFound] fires per hit for progressive rows.
 */
private suspend fun <T> AnimeRepositoryImpl.enrichFrom(
  sourceName: String,
  queries: List<String>,
  candidates: List<String>,
  cleanedCandidates: List<String>,
  baseSeason: Int?,
  anime: Anime,
  timeoutMs: Long,
  baseMax: Pair<Int, Int>?,
  search: suspend (String) -> List<T>,
  titles: (T) -> List<String>,
  year: (T) -> Int?,
  episodes: suspend (T) -> List<Episode>,
  onFound: (List<Episode>) -> Unit,
): Boolean {
  val startMs = System.currentTimeMillis()
  val deadlineMs = startMs + timeoutMs * 3
  var answered = false
  var hitsTried = 0
  var foundCount = 0
  var ahead = false
  for (query in queries) {
    if (ahead || hitsTried >= MAX_ENRICH_HITS_TOTAL) break
    if (System.currentTimeMillis() >= deadlineMs) break
    val hits =
      withTimeoutOrNull(timeoutMs) {
        try {
          search(query)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
      }
    if (hits == null) {
      DiagLogger.log(
        "ENRICH232",
        "leg=$sourceName query-failed hitsTried=$hitsTried",
      )
      continue
    }
    answered = true
    val matched =
      hits.mapNotNull { hit ->
        val score =
          identityScore(
            candidates, cleanedCandidates, baseSeason,
            titles(hit),
          ) ?: return@mapNotNull null
        // fix232: year tolerance +-1; an exact title match
        // bypasses the year gate (sources disagree on the
        // year of the same season often enough).
        val hitYear = year(hit)
        if (anime.seasonYear != null && hitYear != null &&
          abs(anime.seasonYear - hitYear) > 1 && score < 0.99
        ) {
          return@mapNotNull null
        }
        hit to score
      }
        .sortedByDescending { it.second }
        .take(MAX_ENRICH_HITS_PER_QUERY)
    for ((hit, _) in matched) {
      if (hitsTried >= MAX_ENRICH_HITS_TOTAL) break
      if (System.currentTimeMillis() >= deadlineMs) break
      hitsTried++
      val found =
        withTimeoutOrNull(timeoutMs) {
          try {
            episodes(hit)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            emptyList()
          }
        } ?: emptyList()
      if (found.isNotEmpty()) {
        foundCount += found.size
        onFound(found)
        if (baseMax != null && found.any { episode ->
            val key =
              (episode.seasonNumber ?: 1) to episode.episodeNumber
            key.first > baseMax.first ||
              (key.first == baseMax.first &&
                key.second > baseMax.second)
          }
        ) {
          ahead = true
        }
      }
    }
  }
  DiagLogger.log(
    "ENRICH232",
    "leg=$sourceName answered=$answered hitsTried=$hitsTried " +
      "found=$foundCount ahead=$ahead " +
      "ms=${System.currentTimeMillis() - startMs}",
  )
  return answered
}

/**
 * fix212/fix213: Filmjoo episodes for the seasons asked;
 * only the matched hit's mediaId is fetched (one retry,
 * longer cap); existence entries count.
 */
private suspend fun AnimeRepositoryImpl.filmjooUnionEpisodes(
  hit: FilmjooSearchResult,
  domainId: Int,
  seasons: List<Int>,
): List<Episode> {
  val client = filmjooApiClient ?: return emptyList()
  var mediaId: Int? = null
  repeat(2) {
    if (mediaId == null) {
      mediaId =
        withTimeoutOrNull(FILMJO0_MEDIA_ID_TIMEOUT_MS * 3) {
          try {
            client.fetchMediaId(hit.slug)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            null
          }
        }
    }
  }
  val resolvedMediaId = mediaId ?: return emptyList()
  synchronized(filmjooHitCache) {
    if (filmjooHitCache.size >= MAX_FILMJO0_CACHED_HITS) {
      filmjooHitCache.clear()
    }
    filmjooHitCache[resolvedMediaId] = hit
  }
  saveFilmjooSlug(hit, resolvedMediaId)
  return coroutineScope {
    seasons.map { season ->
      async {
        when (val result = bestEffort {
          client.fetchEpisodes(
            resolvedMediaId, season, includeUnplayable = true,
          )
        }) {
          is NetworkResult.Success ->
            result.data
              .filter {
                it.seasonNumber == season && it.episodeNumber > 0
              }
              .map { entry ->
                Episode(
                  animeId = domainId,
                  episodeNumber = entry.episodeNumber,
                  title = "",
                  seasonNumber = entry.seasonNumber,
                  fileSizeBytes = parseFileSizeBytes(entry.fileSize),
                )
              }
          else -> emptyList()
        }
      }
    }.awaitAll().flatten()
  }
}

/**
 * fix212/fix213: Animex group episodes (existence entries
 * included) plus a small aired-count gap fill.
 */
private suspend fun AnimeRepositoryImpl.animexUnionEpisodes(
  hit: Anime,
  domainId: Int,
): List<Episode> {
  val client = animexApiClient ?: return emptyList()
  val animexId = SourceIds.animexId(hit.id) ?: return emptyList()
  val entries =
    when (val result = bestEffort {
      client.fetchItemAllEpisodes(animexId, includeUnplayable = true)
    }) {
      is NetworkResult.Success -> result.data
      else -> return emptyList()
    }
  val episodes =
    entries
      .filter { it.episodeNumber > 0 }
      .map { entry ->
        Episode(
          animeId = domainId,
          episodeNumber = entry.episodeNumber,
          title = "",
          seasonNumber = entry.seasonNumber,
          fileSizeBytes = entry.fileSize,
        )
      }
      .toMutableList()
  val aired = hit.episodesCount
  val seasons = episodes.map { it.seasonNumber ?: 1 }.distinct()
  if (aired != null && seasons.size <= 1) {
    val season = seasons.singleOrNull() ?: 1
    val maxEpisode = episodes.maxOfOrNull { it.episodeNumber } ?: 0
    if (aired > maxEpisode && aired - maxEpisode <= MAX_AIRED_GAP_FILL) {
      for (number in (maxEpisode + 1)..aired) {
        episodes.add(
          Episode(
            animeId = domainId,
            episodeNumber = number,
            title = "",
            seasonNumber = season,
          )
        )
      }
    }
  }
  return episodes
}

/** fix212: Bolbol episodes from the post page links. */
private suspend fun AnimeRepositoryImpl.bolbolUnionEpisodes(
  hit: Anime,
  domainId: Int,
): List<Episode> {
  val client = bolbolJanClient ?: return emptyList()
  val postId = SourceIds.bolbolPostId(hit.id) ?: return emptyList()
  return when (val result = bestEffort {
    client.fetchPostDetails(postId)
  }) {
    is NetworkResult.Success ->
      result.data.episodes
        .filter { it.number > 0 }
        .map { ref ->
          Episode(
            animeId = domainId,
            episodeNumber = ref.number,
            title = "",
            seasonNumber = ref.season,
          )
        }
    else -> emptyList()
  }
}
