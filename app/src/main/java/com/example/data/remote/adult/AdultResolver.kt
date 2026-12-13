package com.example.data.remote.adult

import com.example.data.remote.common.AdultHosts
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.TitleCleaner
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.remote.streaming.normalizeQualityLabel
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Adults-section resolver (1.0.17).
 *
 * Feeds come from the Hanime guest catalog only (no WatchHentai feed in
 * this round). Stream resolution tries Hanime first (WASM-signed
 * handshake, guest streams only, capped at 720p) and falls back to
 * WatchHentai (single direct MP4 per episode) when Hanime is unavailable.
 *
 * Subtitles: none on Hanime, burned-in only on WatchHentai — subtitleUrl
 * stays null for both, never faked. 1080p is never offered.
 *
 * 1.0.22: the resolver honours [excludedSources] (the player's
 * source-level fallback) and probes Hanime m3u8 links before returning
 * them, so a dead handshake falls through to WatchHentai here instead
 * of opening the player with a link already known dead.
 *
 * Every suspend function returns a [NetworkResult] (or a boolean) and
 * never throws, except for coroutine cancellation, which is rethrown.
 *
 * Depends on the parallel round's additions, which do not exist yet in
 * this stage: [SourceIds.hanimeDomainId]/[SourceIds.hanimeId] and
 * [StreamingSource.HANIME]/[StreamingSource.WATCHHENTAI]. They are
 * imported and used as specified, not redefined here.
 *
 * 1.0.24: identity proof — a title/episode is either PROVEN to be the
 * requested one or it is not played. The Hanime path is proven by the
 * catalog id round-trip ([findItem] by raw id, handshake by that item's
 * slug) and records the served title ([HanimeItem.name]). The
 * WatchHentai fallback must prove the picked series is the same title
 * ([TitleNormalizer.isDuplicate], either direction at the 0.80
 * streaming threshold) AND must actually have the requested episode
 * number — no fuzzy guess, no first-episode substitution. A failed
 * proof returns null (no fallback) and the player shows the honest
 * error card instead of a different video.
 *
 * 1.0.25: two more fallbacks append after WatchHentai, in order:
 * HentaiMama (direct MP4s, real 720p/480p ladder, 1080p capped out)
 * then HStream (DASH 720p only, playback-only, real English .ass
 * subtitle). Both follow the 1.0.24 identity rule exactly, honour
 * [excludedSources], and degrade gracefully when their client was
 * not provided (nullable constructor parameters). HStream links carry
 * no download URL — the download worker cannot download DASH.
 *
 * 1.0.56: one more fallback appends LAST, after HStream: Oppai.stream
 * (one direct WebM per episode, no quality ladder, real English
 * .vtt subtitle when one exists — the site emits the track element
 * even for titles whose .vtt 404s, so the client Range-checks it
 * first). Last because the single file is ~1.1 GB: a title present
 * on an earlier source should prefer the lighter stream.
 *
 * 1.0.57: one more fallback appends before Oppai: Hentaigasm (one
 * direct MP4 per episode, no quality ladder, ~118 MB — far lighter
 * than Oppai's ~1.1 GB WebM, so it sits before it; subtitles are
 * burned in, downloads work). The chain is now Hanime ->
 * WatchHentai -> HentaiMama -> HStream -> Hentaigasm -> Oppai.
 *
 * 1.0.58: one more fallback appends between Hentaigasm and Oppai:
 * HentaiPlay (one direct MP4 per episode on hentaiplanet.info, no
 * quality ladder, ~75 MB — lighter than Oppai, so it sits before
 * it; the file looks ~480p, so it sits after Hentaigasm; subtitles
 * are burned in, downloads work). The chain is now Hanime ->
 * WatchHentai -> HentaiMama -> HStream -> Hentaigasm -> HentaiPlay
 * -> Oppai. Oppai downloads are removed in the same round (Amin:
 * ~1.1 GB per episode) — Oppai is streaming-only, like HStream:
 * [tryOppaiStream] sets downloadUrl to null AND
 * DetailsViewModel.isDownloadable refuses OPPAISTREAM (the null
 * alone would not stop the download — pickDownloadable falls back
 * to link.url).
 *
 * 1.0.59: hentai search goes multi-source. [searchCatalog] still
 * returns the Hanime catalog rows first (unchanged, instant from
 * the 30-min cache); [searchFallbackRows] then searches the six
 * fallback sources in parallel (each capped at
 * [ADULT_SEARCH_SOURCE_TIMEOUT_MS], a slow or failing source
 * contributes nothing) and appends the episodes Hanime does not
 * have, one row per episode. A fallback-only episode has no Hanime
 * catalog id, so it mints a [SourceIds.hentaiFallbackDomainId] and
 * is registered in the fallback registry (memory + disk, same shape
 * as the sex-video registry) — [fetchDetails] and [resolveStreams]
 * open it from the registry, and the playback chain re-proves title
 * + episode number before playing, exactly like any fallback play.
 * Genre filtering stays Hanime-only: fallback rows carry no genre
 * data, so they are searched only when no genres are selected and
 * only for a non-blank name query (a blank query is the whole
 * Hanime catalog by views, as before).
 *
 * 1.0.28: two compounding bugs fixed. (A) The Hanime primary path
 * was dead for every title — its WASM signer loaded a hardcoded
 * `vendor.js` that now 404s, burning a 15 s poll per failed play;
 * the signer now resolves the live hashed script from the hanime.tv
 * homepage. (B) The trailing number on 94.5% of catalog titles
 * ("… 1", "… Season 1") poisoned every fallback search (zero
 * candidates before the matcher runs), so the fallbacks now search
 * by the stripped title — the 0.80 identity proof and the
 * episode-number checks are unchanged, and a title that exhausts
 * all sources now reports [NetworkFailure.NotAvailableInAnySource]
 * instead of the generic unknown error.
 *
 * 1.0.29: episodes with slightly different catalog names are grouped
 * under ONE title in [fetchDetails] (see [groupedAnimeFor]): catalog
 * items sharing a cleaned base title AND a series slug stem become
 * one [Anime] with one episode per item, shown as a flat
 * "همهٔ قسمت‌ها" list (Hanime carries no season data, so there is
 * never a season split). [resolveStreams] plays the episode's own
 * catalog item for grouped titles. The 1.0.24 identity proofs
 * (isDuplicate ≥ 0.80, episode-must-exist, HStream double proof)
 * and the fallback search behaviour from 1.0.28 are unchanged.
 */
data class AdultFeeds(
  val trending: List<Anime>,
  val newest: List<Anime>,
)

/** 1.0.23: one genre of the Hanime catalog with its title count. */
data class AdultGenreCount(
  val tag: String,
  val count: Int,
)

/**
 * 1.0.23: adults-search outcome. [results] are real catalog titles
 * only (Hanime primary). [genreCounts] covers the WHOLE catalog (not
 * just the filtered results), so the filter sheet always shows every
 * genre with its true count. Both lists are real catalog data —
 * nothing is invented.
 *
 * 1.0.59: [results] may ALSO carry fallback-only episodes, appended
 * after the Hanime rows by [searchFallbackRows] — one row per episode
 * from the six fallback sources, each with a minted
 * [SourceIds.hentaiFallbackDomainId] and a registry entry, so details
 * and stream resolve can open it. [genreCounts] stays Hanime-only
 * (the fallback sources carry no genre data).
 */
data class AdultSearchOutcome(
  val results: List<Anime>,
  val genreCounts: List<AdultGenreCount>,
  // fix199 work8: whole-catalog brand counts (the hentai
  // «چنل» group), same shape as genreCounts. Default keeps
  // every other construction site compiling.
  val brandCounts: List<AdultGenreCount> = emptyList(),
)

/**
 * 1.0.59: one hentai fallback episode found by [AdultResolver.searchFallbackRows]
 * and kept in the fallback registry so details + playback can find it
 * again from its minted domain id alone (it has no Hanime catalog id).
 * [pageUrl] is the episode's own page URL on its source — the stable
 * identity (the domain id is a hash of `source|pageUrl`). [posterUrl]
 * is null for the episode-level sources (they publish no poster);
 * series sources (WatchHentai / HentaiMama) carry the series poster.
 */
data class HentaiFallbackEntry(
  val domainId: Int,
  val source: StreamingSource,
  val displayTitle: String,
  val episodeNumber: Int,
  val pageUrl: String,
  val posterUrl: String?,
  // 1.0.83: animation entries share this registry/model so their
  // history, details and player behaviour match hentai exactly.
  // Defaults keep old registry files and fallback rows compatible.
  val isAnimation: Boolean = false,
  val rawId: String = "",
  val durationSeconds: Int? = null,
  val views: Long = 0L,
  val tags: List<String> = emptyList(),
  val publishedAtUnix: Long? = null,
  val description: String? = null,
  val episodePageUrls: List<String> = emptyList(),
  val episodeTitles: List<String> = emptyList(),
  // True once a details load enriched this entry (full
  // title/profile). A later feed/search re-register of the same
  // video must not clobber the enriched fields with the list
  // copy — same protection as the sex-video borrowed thumb.
  val detailsEnriched: Boolean = false,
)

class AdultResolver(
  private val hanime: HanimeApiClient,
  private val watchHentai: WatchHentaiApiClient,
  private val signer: HanimeWebSigner?,
  // 1.0.25: nullable so a missing client degrades gracefully — the
  // chain simply skips that source instead of failing the resolve.
  private val hentaiMama: HentaiMamaApiClient? = null,
  private val hStream: HStreamApiClient? = null,
  // 1.0.56: Oppai.stream, last hentai fallback (see the chain note
  // above). Same nullable-optional pattern: without it the chain
  // simply skips that source.
  private val oppaiStream: OppaiStreamApiClient? = null,
  // 1.0.57: Hentaigasm, before Oppai in the chain (see the chain
  // note above). Same nullable-optional pattern: without it the
  // chain simply skips that source.
  private val hentaigasm: HentaigasmApiClient? = null,
  // 1.0.58: HentaiPlay, after Hentaigasm and before Oppai in the
  // chain (see the chain note above). Same nullable-optional
  // pattern: without it the chain simply skips that source.
  private val hentaiPlay: HentaiPlayApiClient? = null,
  // 1.0.35: sex-video resolver (Pornhub -> RedTube -> Eporner ->
  // XVideos -> XNXX -> xHamster). Nullable like the others: without
  // it the sex-video functions return SourceUnavailable/NotFound.
  private val sexVideo: SexVideoResolver? = null,
  // 1.0.59: where the hentai fallback registry persists
  // (hentai_fallback_registry.json). Null keeps the registry
  // memory-only (callers without a cache dir).
  private val registryDir: File? = null,
  // 1.0.83: animation sources. Nullable like the other optional
  // clients; without it animation functions degrade honestly.
  private val animation: AnimationApiClient? = null,
) {
  /** VPN-gate probe: true only when the Hanime guest dump answers. */
  suspend fun probeReachability(): Boolean {
    return try {
      hanime.probeReachability()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      false
    }
  }

  // ------------------------------------------------------------------
  // Hentai fallback registry (1.0.59): minted-id episodes from the
  // multi-source search. Same shape as the sex-video registry
  // (memory + disk JSON, insertion-ordered, capped) — a search row
  // must still open after a restart, when only its id survives in
  // navigation / history / continue-watching.
  // ------------------------------------------------------------------

  private val fallbackRegistry = LinkedHashMap<Int, HentaiFallbackEntry>()
  private var fallbackRegistryLoadedFromDisk = false

  // One lock for EVERY fallback-registry access (register, lookup,
  // disk load/save, title sinks): the map is shared by hentai
  // fallback + animation and mutated from background title scopes
  // while searches/details read it. Declared here, before first
  // use in class-init order.
  private val animationRegistryLock = Any()

  private fun registerFallback(entry: HentaiFallbackEntry): HentaiFallbackEntry =
    synchronized(animationRegistryLock) { registerFallbackLocked(entry) }

  private fun registerFallbackLocked(entry: HentaiFallbackEntry): HentaiFallbackEntry {
    // Disk first: a fresh process must see the persisted entries
    // before minting, or a new item can take a persisted item's id
    // and that item's card/history then opens THIS item's
    // title/details (bare-id lookup cannot tell them apart).
    loadFallbackRegistryFromDisk()
    // Stable identity: the same pageUrl keeps the id it was first
    // handed, even if the collision partner that forced a nudge
    // has since been evicted. Re-minting the base id here is what
    // left already-shown cards pointing at a different entry
    // (wrong title/details, dead playback).
    val stableId =
      fallbackRegistry.values.firstOrNull {
        it.pageUrl == entry.pageUrl && it.isAnimation == entry.isAnimation
      }?.domainId
    var domainId = stableId ?: entry.domainId
    // Hash collision with a DIFFERENT episode: nudge inside the
    // entry's OWN section range until the id is free (or already
    // this episode). Bounded: the range holds ~6M ids and a
    // search holds tens of rows.
    val base =
      if (entry.isAnimation) SourceIds.ANIMATION_BASE
      else SourceIds.HENTAI_FALLBACK_BASE
    val range =
      if (entry.isAnimation) SourceIds.ANIMATION_RANGE
      else SourceIds.HENTAI_FALLBACK_RANGE
    var guard = 0
    while (
      fallbackRegistry[domainId]?.pageUrl != null &&
        fallbackRegistry[domainId]?.pageUrl != entry.pageUrl &&
        guard < 10_000
    ) {
      domainId = SourceIds.nudgedId(domainId, base, range)
      guard++
    }
    val existing = fallbackRegistry[domainId]
    val merged =
      if (
        existing != null &&
          existing.pageUrl == entry.pageUrl &&
          existing.detailsEnriched &&
          !entry.detailsEnriched
      ) {
        entry.copy(
          displayTitle = existing.displayTitle,
          posterUrl = entry.posterUrl ?: existing.posterUrl,
          rawId = entry.rawId.ifBlank { existing.rawId },
          durationSeconds = entry.durationSeconds ?: existing.durationSeconds,
          views = maxOf(entry.views, existing.views),
          tags = existing.tags.ifEmpty { entry.tags },
          publishedAtUnix = entry.publishedAtUnix ?: existing.publishedAtUnix,
          description = existing.description ?: entry.description,
          episodePageUrls =
            existing.episodePageUrls.ifEmpty { entry.episodePageUrls },
          episodeTitles =
            existing.episodeTitles.ifEmpty { entry.episodeTitles },
          detailsEnriched = true,
        )
      } else {
        entry
      }
    val titleKept =
      if (
        existing != null &&
          existing.pageUrl == entry.pageUrl &&
          AdultTitles.better(merged.displayTitle, existing.displayTitle) ==
            existing.displayTitle
      ) {
        merged.copy(displayTitle = existing.displayTitle)
      } else {
        merged
      }
    // fix218: same keep-the-old-poster rule on the plain branch —
    // a poster-less re-registration must not black out the card.
    val posterKept =
      if (
        titleKept.posterUrl.isNullOrBlank() &&
          existing != null &&
          existing.pageUrl == entry.pageUrl &&
          !existing.posterUrl.isNullOrBlank()
      ) {
        titleKept.copy(posterUrl = existing.posterUrl)
      } else {
        titleKept
      }
    val effective = posterKept.copy(domainId = domainId)
    fallbackRegistry[domainId] = effective
    while (fallbackRegistry.size > FALLBACK_REGISTRY_MAX_ITEMS) {
      fallbackRegistry.remove(fallbackRegistry.keys.first())
    }
    return effective
  }

  private fun lookupFallback(domainId: Int): HentaiFallbackEntry? =
    synchronized(animationRegistryLock) {
      fallbackRegistry[domainId]?.let { return@synchronized it }
      loadFallbackRegistryFromDisk()
      fallbackRegistry[domainId]
    }

  private fun loadFallbackRegistryFromDisk() {
    if (fallbackRegistryLoadedFromDisk) return
    fallbackRegistryLoadedFromDisk = true
    val dir = registryDir ?: return
    try {
      val file = File(dir, FALLBACK_REGISTRY_FILE)
      if (!file.exists()) return
      val arr = JSONArray(file.readText())
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val source =
          runCatching { StreamingSource.valueOf(obj.optString("source")) }.getOrNull()
            ?: continue
        val pageUrl = obj.optString("pageUrl")
        if (pageUrl.isBlank()) continue
        val domainId = obj.optInt("domainId", 0)
        val entry =
          HentaiFallbackEntry(
            domainId = domainId,
            source = source,
            displayTitle = obj.optString("displayTitle"),
            episodeNumber = obj.optInt("episodeNumber", 1).coerceAtLeast(1),
            pageUrl = pageUrl,
            posterUrl = obj.optString("posterUrl").takeIf { it.isNotBlank() },
            isAnimation = obj.optBoolean("isAnimation", false),
            rawId = obj.optString("rawId"),
            durationSeconds =
              obj.optInt("durationSeconds", 0).takeIf { it > 0 },
            views = obj.optLong("views", 0L),
            tags = jsonStringList(obj.optJSONArray("tags")),
            publishedAtUnix =
              obj.optLong("publishedAtUnix", 0L).takeIf { it > 0L },
            description =
              obj.optString("description").takeIf { it.isNotBlank() },
            episodePageUrls = jsonStringList(obj.optJSONArray("episodePageUrls")),
            episodeTitles = jsonStringList(obj.optJSONArray("episodeTitles")),
            detailsEnriched = obj.optBoolean("detailsEnriched", false),
          )
        if (entry.displayTitle.isBlank() || domainId == 0) continue
        if (fallbackRegistry[domainId] == null) {
          fallbackRegistry[domainId] = entry
        }
      }
    } catch (_: Exception) {
      // A corrupt cache is simply ignored — fresh searches rebuild it.
    }
  }

  private fun saveFallbackRegistryToDisk() =
    synchronized(animationRegistryLock) { saveFallbackRegistryToDiskLocked() }

  private fun saveFallbackRegistryToDiskLocked() {
    val dir = registryDir ?: return
    try {
      dir.mkdirs()
      val arr = JSONArray()
      for ((_, entry) in fallbackRegistry) {
        val obj = JSONObject()
        obj.put("domainId", entry.domainId)
        obj.put("source", entry.source.name)
        obj.put("displayTitle", entry.displayTitle)
        obj.put("episodeNumber", entry.episodeNumber)
        obj.put("pageUrl", entry.pageUrl)
        obj.put("posterUrl", entry.posterUrl ?: "")
        obj.put("isAnimation", entry.isAnimation)
        obj.put("rawId", entry.rawId)
        obj.put("durationSeconds", entry.durationSeconds ?: 0)
        obj.put("views", entry.views)
        obj.put("tags", JSONArray(entry.tags))
        obj.put("publishedAtUnix", entry.publishedAtUnix ?: 0L)
        obj.put("description", entry.description ?: "")
        obj.put("episodePageUrls", JSONArray(entry.episodePageUrls))
        obj.put("episodeTitles", JSONArray(entry.episodeTitles))
        obj.put("detailsEnriched", entry.detailsEnriched)
        arr.put(obj)
      }
      File(dir, FALLBACK_REGISTRY_FILE).writeText(arr.toString())
    } catch (_: Exception) {
      // Disk cache is best effort; memory still works.
    }
  }

  private fun jsonStringList(array: JSONArray?): List<String> {
    if (array == null) return emptyList()
    val out = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
      array.optString(i).trim().takeIf { it.isNotBlank() }?.let { out.add(it) }
    }
    return out
  }

  private fun HentaiFallbackEntry.toAnime(): Anime {
    val episodeList =
      if (episodePageUrls.isNotEmpty()) {
        episodePageUrls.mapIndexed { index, _ ->
          Episode(
            animeId = domainId,
            episodeNumber = index + 1,
            title = episodeTitles.getOrNull(index).orEmpty(),
            thumbnailUrl = posterUrl,
            // Identity carrier: card patches verify this URL
            // before borrowing a registry title/cover by bare id.
            externalSiteUrl = pageUrl,
          )
        }
      } else {
        listOf(
          Episode(
            animeId = domainId,
            episodeNumber = episodeNumber,
            title = "",
            thumbnailUrl = posterUrl,
            externalSiteUrl = pageUrl,
          ),
        )
      }
    return Anime(
      id = domainId,
      romajiTitle = displayTitle,
      displayTitle = displayTitle,
      synonyms = listOf(displayTitle),
      description = description,
      episodesCount = episodeList.size,
      durationMinutes =
        durationSeconds?.let { ((it + 59) / 60).coerceAtLeast(1) },
      popularity = views.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
      genres = AnimationBlacklist.cleanTags(tags),
      countryOfOrigin = null,
      coverImageUrl = posterUrl,
      episodes = episodeList,
      durationSeconds = durationSeconds,
      views = views,
    )
  }

  private fun AnimationItem.toFallbackEntry(): HentaiFallbackEntry =
    HentaiFallbackEntry(
      domainId =
        SourceIds.animationDomainId(
          source,
          "animation|" + pageUrl,
        ),
      source = source,
      displayTitle = title,
      episodeNumber = episodeNumber,
      pageUrl = pageUrl,
      posterUrl = posterUrl,
      isAnimation = true,
      rawId = rawId,
      durationSeconds = durationSeconds,
      views = views,
      tags = tags,
      publishedAtUnix = publishedAtUnix,
      description = description,
    )

  private fun HentaiFallbackEntry.toAnimationItem(): AnimationItem =
    AnimationItem(
      source = source,
      rawId = rawId,
      title = displayTitle,
      pageUrl = pageUrl,
      posterUrl = posterUrl,
      durationSeconds = durationSeconds,
      views = views,
      publishedAtUnix = publishedAtUnix,
      tags = tags,
      episodeNumber = episodeNumber,
      description = description,
    )

  // Title patches register from the client's background
  // scope while pages register from caller scopes; all of it
  // runs under animationRegistryLock (declared with the registry).

  /**
   * Sink for the animation client's background title
   * batches: strengthened cards register first (registry
   * holds the strong title from then on), then the
   * caller's patch callback runs. Disk is not rewritten
   * per batch.
   */
  private fun animationTitleSink(
    onTitlesUpdated: ((List<Anime>) -> Unit)?,
  ): (List<AnimationItem>) -> Unit =
    { updated ->
      val animes =
        registerAnimationItems(updated, saveDisk = false)
      if (animes.isNotEmpty()) onTitlesUpdated?.invoke(animes)
    }

  private fun registerAnimationItems(
    items: List<AnimationItem>,
    // Staged snapshots skip the disk write; the final page
    // writes the registry once.
    saveDisk: Boolean = true,
  ): List<Anime> =
    synchronized(animationRegistryLock) {
      registerAnimationItemsLocked(items, saveDisk)
    }

  private fun registerAnimationItemsLocked(
    items: List<AnimationItem>,
    saveDisk: Boolean,
  ): List<Anime> {
    val out =
      items.map { item ->
        // Last free title fix on every list path: the URL
        // slug, blacklist-checked like every derived title.
        val titled =
          if (AdultTitles.isWeak(item.title)) {
            val slug =
              AdultTitles.slugTitle(item.pageUrl)
                ?.takeIf { !AdultTitles.isBlockedCandidate(it) }
            item.copy(title = AdultTitles.better(item.title, slug))
          } else {
            item
          }
        registerFallback(titled.toFallbackEntry()).toAnime()
      }
    if (saveDisk && out.isNotEmpty()) saveFallbackRegistryToDisk()
    return out
  }

  /** 1.0.83: one animation feed page for the Adults home row/section. */
  suspend fun fetchAnimationFeedPage(
    page: Int,
    forceRefresh: Boolean = false,
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
  ): NetworkResult<SexVideoFeedPage> {
    return try {
      val client = animation
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      when (
        val result =
          client.fetchFeed(
            page,
            forceRefresh,
            onPartial =
              if (onPartial == null) {
                null
              } else {
                { partial ->
                  onPartial(
                    registerAnimationItems(
                      partial.items,
                      saveDisk = false,
                    ),
                  )
                }
              },
            onTitlesUpdated = animationTitleSink(onTitlesUpdated),
          )
      ) {
        is NetworkResult.Success ->
          NetworkResult.Success(
            SexVideoFeedPage(
              items = registerAnimationItems(result.data.items),
              hasMore = result.data.hasMore,
            ),
          )
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /** 1.0.83: animation search behind the hentai genre filter. */
  suspend fun searchAnimation(
    query: String,
    selected: List<AnimationVocabularyOption>,
    page: Int,
    channels: Set<AdultChannelOption> = emptySet(),
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoSearchOutcome> {
    return try {
      val client = animation
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      when (
        val result =
          client.search(
            query,
            selected,
            page,
            channels = channels,
            forceRefresh = forceRefresh,
            onPartial =
              if (onPartial == null) {
                null
              } else {
                { partial ->
                  onPartial(
                    registerAnimationItems(
                      partial.items,
                      saveDisk = false,
                    ),
                  )
                }
              },
            onTitlesUpdated = animationTitleSink(onTitlesUpdated),
          )
      ) {
        is NetworkResult.Success ->
          NetworkResult.Success(
            SexVideoSearchOutcome(
              results = registerAnimationItems(result.data.items),
              hasMore = result.data.hasMore,
            ),
          )
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  fun popularAnimationVocabulary(): List<AnimationVocabularyOption> =
    animation?.popularVocabulary() ?: AnimationVocabulary.popularOptions

  suspend fun searchAnimationVocabulary(
    query: String,
  ): List<AnimationVocabularyOption> =
    animation?.searchVocabulary(query)
      ?: AnimationVocabulary.search(
        AnimationVocabulary.popularOptions,
        query,
      )

  suspend fun suggestAnimationVocabulary(
    query: String,
  ): List<AnimationVocabularyOption> =
    animation?.suggestVocabulary(query) ?: emptyList()

  /** fix199 work8: animation channel/creator vocabulary. */
  suspend fun animationChannelVocabulary():
    List<AdultChannelOption> =
    animation?.channelVocabulary() ?: emptyList()

  /** fix199 work8: sex-video channel vocabulary. */
  suspend fun sexVideoChannelVocabulary():
    List<AdultChannelOption> =
    sexVideo?.channelVocabulary() ?: emptyList()

  /** fix203: live sex-video channel/model suggestions. */
  suspend fun suggestSexVideoChannels(
    query: String,
    onPart: ((List<AdultChannelOption>) -> Unit)? = null,
  ): List<AdultChannelOption> =
    sexVideo?.channelSuggestions(query, onPart) ?: emptyList()

  /** fix203: live animation model/channel suggestions. */
  suspend fun suggestAnimationChannels(
    query: String,
    onPart: ((List<AdultChannelOption>) -> Unit)? = null,
  ): List<AdultChannelOption> =
    animation?.suggestChannels(query, onPart) ?: emptyList()

  /** fix203: Oppai studio vocabulary (hentai channel group). */
  suspend fun hentaiStudioVocabulary():
    List<AdultChannelOption> =
    oppaiStream?.fetchStudios()
      ?.map { AdultChannels.studioOption(it) }
      ?.let { AdultChannels.clean(it) }
      ?: emptyList()

  // fix203 bridges for ChannelSuggest.oppaiStudioRows.
  internal val oppaiStreamClient: OppaiStreamApiClient?
    get() = oppaiStream

  internal fun registerFallbackEntry(
    entry: HentaiFallbackEntry,
  ): HentaiFallbackEntry = registerFallback(entry)

  internal fun saveFallbackRegistry() = saveFallbackRegistryToDisk()

  internal fun fallbackEntryToAnime(
    entry: HentaiFallbackEntry,
  ): Anime = entry.toAnime()

  internal val animationClient: AnimationApiClient? get() = animation
  internal val watchHentaiClient: WatchHentaiApiClient get() = watchHentai
  internal val hentaiMamaClient: HentaiMamaApiClient? get() = hentaiMama

  internal fun registerHentaiWpItems(items: List<AnimationItem>): List<Anime> {
    val out = items.filter { it.title.isNotBlank() && it.pageUrl.isNotBlank() }
      .distinctBy { it.pageUrl }.map { item ->
        registerFallback(HentaiFallbackEntry(
          domainId = SourceIds.hentaiFallbackDomainId(item.source, item.pageUrl),
          source = item.source, displayTitle = item.title,
          episodeNumber = item.episodeNumber.coerceAtLeast(1),
          pageUrl = item.pageUrl, posterUrl = item.posterUrl, rawId = item.rawId,
          durationSeconds = item.durationSeconds, views = item.views,
          tags = item.tags, publishedAtUnix = item.publishedAtUnix,
          description = item.description)).toAnime() }
    if (out.isNotEmpty()) saveFallbackRegistryToDisk()
    return out
  }

  private suspend fun fetchAnimationDetails(
    entry: HentaiFallbackEntry,
  ): NetworkResult<Anime> {
    val client = animation
      ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
    return when (val result = client.fetchDetails(entry.toAnimationItem())) {
      is NetworkResult.Success -> {
        val item = result.data.item
        val enriched = entry.copy(
          displayTitle = item.title.ifBlank { entry.displayTitle },
          posterUrl = item.posterUrl ?: entry.posterUrl,
          rawId = item.rawId.ifBlank { entry.rawId },
          durationSeconds = item.durationSeconds ?: entry.durationSeconds,
          views = maxOf(entry.views, item.views),
          tags = item.tags.ifEmpty { entry.tags },
          publishedAtUnix = item.publishedAtUnix ?: entry.publishedAtUnix,
          description = item.description ?: entry.description,
          episodePageUrls = result.data.episodePageUrls.ifEmpty { entry.episodePageUrls },
          episodeTitles = result.data.episodeTitles.ifEmpty { entry.episodeTitles },
          detailsEnriched = true)
        val effective = registerFallback(enriched)
        saveFallbackRegistryToDisk()
        NetworkResult.Success(effective.toAnime())
      }
      is NetworkResult.Error ->
        // fix228: registry card; NotFound/blocked stays error.
        if (result.failure is NetworkFailure.NotFound ||
          AnimationBlacklist.isBlockedText(entry.displayTitle) ||
          AnimationBlacklist.isBlockedTags(entry.tags)
        ) {
          NetworkResult.Error(result.failure)
        } else {
          NetworkResult.Success(entry.toAnime())
        }
    }
  }

  suspend fun fetchFeeds(
    forceRefresh: Boolean = false,
  ): NetworkResult<AdultFeeds> {
    return try {
      when (
        val result =
          if (forceRefresh) hanime.fetchCatalogManual()
          else hanime.fetchCatalog()
      ) {
        is NetworkResult.Error ->
          wpFallbackFeeds(limit = 20)
            ?.let { NetworkResult.Success(it) }
            ?: NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          val items = result.data
          val trending =
            items.sortedByDescending { it.views }.take(20).map { it.toAnime() }
          val newest =
            items.sortedByDescending { it.releasedAtUnix }.take(20)
              .map { it.toAnime() }
          NetworkResult.Success(
            AdultFeeds(trending = trending, newest = newest),
            result.fromCache,
          )
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.26: the FULL feeds — same shape as [fetchFeeds] but with the
   * whole catalog in each list (trending by views desc, newest by
   * released_at desc), no cap. The home section pages over these
   * locally; [fetchFeeds] keeps its take(20) for the capped home
   * rows.
   */
  suspend fun fetchFullFeeds(
    forceRefresh: Boolean = false,
  ): NetworkResult<AdultFeeds> {
    return try {
      when (
        val result =
          if (forceRefresh) hanime.fetchCatalogManual()
          else hanime.fetchCatalog()
      ) {
        is NetworkResult.Error ->
          wpFallbackFeeds(limit = null)
            ?.let { NetworkResult.Success(it) }
            ?: NetworkResult.Error(result.failure)
        is NetworkResult.Success -> {
          val items = result.data
          val trending =
            items.sortedByDescending { it.views }.map { it.toAnime() }
          val newest =
            items.sortedByDescending { it.releasedAtUnix }
              .map { it.toAnime() }
          NetworkResult.Success(
            AdultFeeds(trending = trending, newest = newest),
            result.fromCache,
          )
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.29: episodes with slightly different catalog names are
   * grouped under ONE title: all catalog items sharing the grouped
   * item's group key become episodes of a single [Anime] (flat
   * "همهٔ قسمت‌ها" view — Hanime carries no season data, so there is
   * never a season split). Episodes keep their real numbers, parsed
   * from each item's slug; the shown title is the cleaned base
   * title. A single-item group returns the item unchanged
   * ([HanimeItem.toAnime]), so feeds/search and single-episode
   * titles behave exactly as before.
   */
  /**
   * 1.0.35: sex-video feeds (trending + newest, eight sources merged).
   * Independent of the Hanime feeds: a sex-video failure never fails
   * the hentai feeds (the repository merges them separately).
   */
  suspend fun fetchSexVideoFeeds(
    forceRefresh: Boolean = false,
    onPartial: ((SexVideoHomeFeeds) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
  ): NetworkResult<SexVideoHomeFeeds> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      resolver.fetchFeeds(forceRefresh, onPartial, onTitlesUpdated)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.35: sex-video search — name query + genre filter + country
   * filter (AND) over the eight sources. Genres are the fixed proven
   * vocabulary; countries are the 18 proven nationality terms.
   *
   * 1.0.40: [sources] restricts the search to the picked sources
   * (empty = all eight — the filter default).
   */
  suspend fun searchSexVideo(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    sources: Set<SexVideoSource> = emptySet(),
    channels: Set<AdultChannelOption> = emptySet(),
    onPartial: ((SexVideoSearchOutcome) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoSearchOutcome> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      when (
        val result =
          resolver.search(
            query, genres, countries, sources, channels,
            onPartial, onTitlesUpdated, forceRefresh,
          )
      ) {
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
        is NetworkResult.Success ->
          NetworkResult.Success(
            SexVideoSearchOutcome(results = result.data.results, hasMore = result.data.hasMore),
          )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.36: one further sex-video search page (page 2+). Same
   * query + filters as [searchSexVideo]; the caller pages on while
   * [SexVideoSearchOutcome.hasMore] is true.
   */
  suspend fun searchSexVideoPage(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    page: Int,
    sources: Set<SexVideoSource> = emptySet(),
    channels: Set<AdultChannelOption> = emptySet(),
    onPartial: ((SexVideoSearchOutcome) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoSearchOutcome> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      when (
        val result =
          resolver.searchPage(
            query,
            genres,
            countries,
            page,
            sources,
            channels,
            onPartial,
            onTitlesUpdated,
            forceRefresh,
          )
      ) {
        is NetworkResult.Error -> NetworkResult.Error(result.failure)
        is NetworkResult.Success ->
          NetworkResult.Success(
            SexVideoSearchOutcome(results = result.data.results, hasMore = result.data.hasMore),
          )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.36: one sex-video feed page for a «مشاهده همه» section
   * page — [trending] picks most-viewed, otherwise newest-first.
   */
  suspend fun fetchSexVideoFeedPage(
    trending: Boolean,
    page: Int,
    onPartial: ((SexVideoFeedPage) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      resolver.fetchFeedPage(
        trending, page, onPartial, onTitlesUpdated, forceRefresh,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.40: one "full video 18+" page — FreePornVideos ONLY, its
   * latest feed filtered to the site's own "Full Video" cards.
   * Pages endlessly like the other sex-video sections.
   */
  suspend fun fetchFullVideoFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      resolver.fetchFullVideoFeedPage(page, onTitlesUpdated, forceRefresh)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.42: one "Brazzers" studio page — FreePornVideos ONLY, its
   * /networks/brazzers-com/ feed. Pages endlessly like the other
   * sex-video sections.
   */
  suspend fun fetchBrazzersFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<SexVideoFeedPage> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      resolver.fetchBrazzersFeedPage(page, onTitlesUpdated, forceRefresh)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /** 1.0.35: sex-video details from the resolver registry. */
  suspend fun fetchSexVideoDetails(domainId: Int): NetworkResult<Anime> {
    return try {
      val resolver = sexVideo
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      resolver.fetchDetails(domainId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.49 (Fix 1): current thumbs for the given sex-video domain
   * ids, read straight from the registry (borrowed thumbs included)
   * — no network. The home/section re-map on return reads these.
   */
  suspend fun sexVideoThumbs(domainIds: Collection<Int>): Map<Int, String> {
    return try {
      sexVideo?.thumbsFor(domainIds) ?: emptyMap()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyMap()
    }
  }

  /**
   * Current registry cards for the given adult domain ids —
   * animation and hentai-fallback ids from the fallback registry
   * (details-enriched title/profile included), sex-video ids
   * from the sex-video registry (borrowed poster included). No
   * network. The home/section/search lists re-map their
   * already-loaded items from this on return from details.
   */
  suspend fun registryCards(domainIds: Collection<Int>): Map<Int, Anime> {
    return try {
      val out = LinkedHashMap<Int, Anime>()
      for (domainId in domainIds) {
        if (
          SourceIds.isAnimationId(domainId) ||
            SourceIds.isHentaiFallbackId(domainId)
        ) {
          lookupFallback(domainId)
            ?.takeIf { entry ->
              entry.isAnimation == SourceIds.isAnimationId(domainId)
            }
            ?.let { out[domainId] = it.toAnime() }
        }
      }
      val sexVideoIds =
        domainIds.filter { SourceIds.kindOf(it) == SourceIds.SourceKind.SEXVIDEO }
      if (sexVideoIds.isNotEmpty()) {
        out.putAll(sexVideo?.registryCardsFor(sexVideoIds) ?: emptyMap())
      }
      out
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyMap()
    }
  }

  /**
   * 1.0.52: the proven-dead ids among [domainIds], read straight from
   * the 1.0.51 dead set — no network. The home/section re-filter on
   * return reads these (same chain as [sexVideoThumbs]).
   */
  suspend fun deadSexVideoIds(domainIds: Collection<Int>): Set<Int> {
    return try {
      sexVideo?.deadIdsFor(domainIds) ?: emptySet()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptySet()
    }
  }

  /** fix209 workB: details enrich (see [SexVideoResolver.enrichDetails]). */
  suspend fun enrichSexVideoDetails(domainId: Int): Anime? {
    return try {
      sexVideo?.enrichDetails(domainId)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /** 1.0.48: details-page-only poster borrow (see [SexVideoResolver.borrowPoster]). */
  suspend fun borrowSexVideoPoster(domainId: Int): String? {
    return try {
      sexVideo?.borrowPoster(domainId)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  suspend fun fetchDetails(animeId: Int): NetworkResult<Anime> {
    return try {
      // 1.0.59: a fallback-only title has no Hanime catalog id — the
      // registry owns it (see searchFallbackRows). Unknown registry
      // ids (evicted, or from before this round) are NotFound, never
      // guessed.
      if (SourceIds.isHentaiFallbackId(animeId) ||
        SourceIds.isAnimationId(animeId)) {
        val entry =
          lookupFallback(animeId)
            ?: return NetworkResult.Error(NetworkFailure.NotFound())
        // An entry whose section disagrees with the id range is a
        // stale/crossed registration: never serve its title/details
        // under this id.
        if (entry.isAnimation != SourceIds.isAnimationId(animeId)) {
          return NetworkResult.Error(NetworkFailure.NotFound())
        }
        if (entry.isAnimation) return fetchAnimationDetails(entry)
        return NetworkResult.Success(
          enrichSeriesEpisodes(entry).toAnime(),
        )
      }
      val rawId =
        SourceIds.hanimeId(animeId)
          ?: return NetworkResult.Error(NetworkFailure.NotFound())
      val item = findItem(rawId)
        ?: return NetworkResult.Error(NetworkFailure.NotFound())
      NetworkResult.Success(groupedAnimeFor(item) ?: item.toAnime())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.29: the grouped [Anime] for [item], or null when the item is
   * alone in its group (or the catalog cannot be read — the caller
   * then falls back to the single-episode [HanimeItem.toAnime]).
   *
   * Group key = cleaned base title + series slug stem (see
   * [adultGroupKey]): two catalog items merge ONLY when both agree.
   * Known risks, documented not hidden:
   * - [parseEpisodeNumber] defaults to 1 for a slug with no trailing
   *   number, so two number-less items would collide at episode 1;
   *   the requested item wins the tie and the other is dropped, so
   *   the episode list never carries a duplicate number (and when
   *   the dedupe leaves a single episode, the group is abandoned
   *   entirely — the old single-episode page).
   * - two genuinely different series could share a stripped base
   *   name ("X" vs "X 2" is a sequel, but "X" the remake vs "X" the
   *   original is not) — the slug-stem half of the key is the guard:
   *   different series have different slugs, so they only merge when
   *   both the name AND the slug stem agree, which is the same
   *   series' episode numbering in practice. When in doubt the key
   *   does not match and the titles stay separate (a missed group is
   *   the old single-episode page; a wrong group would play the wrong
   *   video).
   *
   * The grouped title is the CLEANED base title (the display
   * cleaning of 1.0.29, [TitleCleaner.cleanTitleForDisplay]) — the
   * 1.0.24 identity proof still passes because the served title is
   * the episode item's raw name, which contains the cleaned base
   * (contains leg, 0.9, either direction).
   */
  private suspend fun groupedAnimeFor(item: HanimeItem): Anime? {
    val items = catalogItems() ?: return null
    val key = adultGroupKey(item)
    val group = items.filter { adultGroupKey(it) == key }
    if (group.size < 2) return null
    val domainId = SourceIds.hanimeDomainId(item.id)
    val episodes =
      group
        .sortedWith(
          compareBy<HanimeItem> { parseEpisodeNumber(it.slug) }
            // A number collision (number-less slugs default to 1):
            // the item the user opened wins, then the most-viewed.
            .thenByDescending { if (it.id == item.id) 1 else 0 }
            .thenByDescending { it.views },
        )
        .distinctBy { parseEpisodeNumber(it.slug) }
        .map { grouped ->
          Episode(
            animeId = domainId,
            episodeNumber = parseEpisodeNumber(grouped.slug),
            // Same as Animex: no per-episode title is known, so the
            // title stays blank and the UI shows the episode number.
            title = "",
          )
        }
    if (episodes.size < 2) return null
    val cleanTitle = TitleCleaner.cleanTitleForDisplay(item.name)
    val base = item.toAnime()
    return base.copy(
      displayTitle = cleanTitle.ifBlank { item.name },
      romajiTitle = cleanTitle.ifBlank { item.name },
      synonyms =
        group.map { it.name }.filter { it.isNotBlank() }.distinct(),
      episodes = episodes,
      episodesCount = episodes.size,
    )
  }

  /**
   * 1.0.29: grouping key for one catalog item — the cleaned base
   * title (normalized for comparison) plus the series slug stem.
   * The stem is the slug with its trailing episode number removed
   * ("ane-wa-yanmama-junyuu-chuu-1" -> "ane-wa-yanmama-junyuu-chuu");
   * a slug with no trailing number is its own stem. Both halves must
   * agree for two items to merge (see [groupedAnimeFor]).
   */
  private fun adultGroupKey(item: HanimeItem): String {
    val base =
      TitleNormalizer.normalizeSearchText(
        TitleCleaner.cleanTitleForDisplay(item.name),
      )
    return base + "|" + seriesSlugStem(item.slug)
  }

  /** Slug minus a trailing "-N" episode number; the slug itself when it has none. */
  private fun seriesSlugStem(slug: String): String {
    val trimmed = slug.trim()
    val withoutNumber = Regex("-(\\d+)$").replace(trimmed, "")
    return withoutNumber.ifBlank { trimmed }
  }

  /**
   * 1.0.29: the whole Hanime catalog from the in-memory cache when
   * present, else one cached-or-live fetch (same 30-min cache as
   * [searchCatalog]). Null when the catalog cannot be read — the
   * caller falls back to the single item it already has.
   */
  private suspend fun catalogItems(): List<HanimeItem>? {
    return try {
      // fix212: through fetchCatalog, never the raw memory copy
      // — a stale catalog answers at once AND triggers the SWR
      // background refresh, so opening details can no longer
      // freeze the episode group at an hours-old catalog.
      when (val result = hanime.fetchCatalog()) {
        is NetworkResult.Success -> result.data
        is NetworkResult.Error -> null
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * 1.0.29: the catalog item for one episode of a grouped title: same
   * group key as [baseItem] (see [adultGroupKey]) and the requested
   * episode number parsed from its slug. Null when the catalog cannot
   * be read or no such item exists — the caller falls back to the
   * base item (the old behaviour) rather than failing the resolve.
   * The 1.0.24 proofs are unchanged: the Hanime handshake still uses
   * the picked item's slug, and the fallbacks still prove the title
   * (0.80) AND the episode number.
   */
  private suspend fun itemForGroupedEpisode(
    baseItem: HanimeItem,
    episodeNumber: Int,
  ): HanimeItem? {
    val items = catalogItems() ?: return null
    val key = adultGroupKey(baseItem)
    return items
      .filter { adultGroupKey(it) == key && parseEpisodeNumber(it.slug) == episodeNumber }
      .maxByOrNull { it.views }
  }

  /**
   * 1.0.23: adults search — client-side search over the live Hanime
   * guest catalog (same 30-min cache as the feeds, so repeated
   * keystrokes cost no network). Name query + genre filter combine
   * (AND): an item matches when every query token is found in its
   * normalized titles (name / slug / search_titles, scored with
   * [TitleNormalizer]) AND it carries ALL selected genres.
   *
   * Sorting: with a query, best match first (score, then views); with
   * no query, most-viewed first. Results are the FULL sorted matched
   * list (no cap) — a blank query returns the whole catalog by views
   * desc, and the UI pages over it locally. Genre counts come
   * from the whole catalog, sorted by frequency — the sheet always
   * shows every real genre, never a hardcoded list.
   *
   * 1.0.59: this stays Hanime-only and instant (cached catalog). The
   * fallback half of the search is [searchFallbackRows], called
   * separately by the UI after these rows are shown — a slow fallback
   * source can only delay the extra rows, never this list.
   */
  suspend fun searchCatalog(
    query: String,
    genres: Set<String>,
    brands: Set<String> = emptySet(),
    // fix203: picked Oppai studios (hentai channel group);
    // their episode rows union with the Hanime brand rows.
    studios: Set<String> = emptySet(),
    forceRefresh: Boolean = false,
  ): NetworkResult<AdultSearchOutcome> {
    return try {
      val items =
        when (
          val result =
            if (forceRefresh) hanime.fetchCatalogManual()
            else hanime.fetchCatalog()
        ) {
          // fix228: WP fills blank/genre; typed query errors to UI search.
          is NetworkResult.Error ->
            return wpCatalogFallback(query, genres, brands, studios)
              ?.let { NetworkResult.Success(it) }
              ?: NetworkResult.Error(result.failure)
          is NetworkResult.Success -> result.data
        }
      val genreCounts =
        items
          .flatMap { it.tags }
          .filter { it.isNotBlank() }
          .groupingBy { it }
          .eachCount()
          .entries
          .sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }
              .thenBy { it.key },
          )
          .map { AdultGenreCount(tag = it.key, count = it.value) }
      // fix199 work8: brands are the hentai channel dimension.
      // Every catalog item carries its real brand (174 brands
      // over 3,484 titles, live 2026-12-10), so the vocabulary
      // and the exact filter both come from the catalog itself
      // — no extra fetch, nothing invented. Blocked brand
      // names never reach the filter sheet.
      val brandCounts =
        items
          .map { it.brand.trim() }
          .filter { it.isNotBlank() }
          .groupingBy { it }
          .eachCount()
          .entries
          .sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }
              .thenBy { it.key },
          )
          .map { AdultGenreCount(tag = it.key, count = it.value) }
          .filter {
            !AdultChannels.isBlocked(
              AdultChannels.brandOption(it.tag, it.count),
            )
          }
      val normalizedQuery = TitleNormalizer.normalizeSearchText(query.trim())
      val queryTokens =
        normalizedQuery.split(' ').filter { it.length >= 2 }
      val matched =
        items.filter { item ->
          if (brands.isNotEmpty() && item.brand.trim() !in brands) {
            return@filter false
          }
          if (genres.isNotEmpty() && !genres.all { it in item.tags }) {
            return@filter false
          }
          if (normalizedQuery.isBlank()) return@filter true
          val haystack =
            TitleNormalizer.normalizeSearchText(
              listOf(item.name, item.slug.replace('-', ' '), item.searchTitles)
                .filter { it.isNotBlank() }
                .joinToString(" "),
            )
          val haystackTokens = haystack.split(' ').toSet()
          val bestScore =
            listOf(item.name, item.searchTitles)
              .filter { it.isNotBlank() }
              .maxOfOrNull { title ->
                TitleNormalizer.scoreNormalized(
                  normalizedQuery = normalizedQuery,
                  normalizedTitle = TitleNormalizer.normalizeSearchText(title),
                  rawQuery = query,
                  rawTitle = title,
                )
              } ?: 0.0
          bestScore >= ADULT_SEARCH_MATCH_THRESHOLD ||
            (queryTokens.isNotEmpty() && queryTokens.all { it in haystackTokens })
        }
      val sorted =
        if (normalizedQuery.isBlank()) {
          matched.sortedByDescending { it.views }
        } else {
          matched.sortedWith(
            compareByDescending<HanimeItem> { item ->
              listOf(item.name, item.searchTitles)
                .filter { it.isNotBlank() }
                .maxOfOrNull { title ->
                  TitleNormalizer.scoreNormalized(
                    normalizedQuery = normalizedQuery,
                    normalizedTitle = TitleNormalizer.normalizeSearchText(title),
                    rawQuery = query,
                    rawTitle = title,
                  )
                } ?: 0.0
            }.thenByDescending { it.views },
          )
        }
      NetworkResult.Success(
        AdultSearchOutcome(
          results =
            sorted.map { it.toAnime() } +
              oppaiStudioRows(studios, query, genres),
          genreCounts = genreCounts,
          brandCounts = brandCounts,
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  // ------------------------------------------------------------------
  // Multi-source hentai search (1.0.59): the fallback half of the
  // hentai search tab. [searchCatalog] (Hanime, cached, instant)
  // shows first; this runs after it and appends the episodes Hanime
  // does not have. Best-effort by design: it returns a plain list,
  // never throws (except coroutine cancellation), and a failed or
  // timed-out source simply contributes nothing.
  // ------------------------------------------------------------------

  /**
   * Fallback-only episodes for [query], one row per episode, in chain
   * order (WatchHentai -> HentaiMama -> HStream -> Hentaigasm ->
   * HentaiPlay -> Oppai), best match first inside each source.
   *
   * Rules, all deliberate:
   * - Blank query -> empty: the fallback sites have no "whole
   *   catalog" listing, and a blank query already shows the whole
   *   Hanime catalog by views.
   * - One search per source, all six in parallel, each capped at
   *   [ADULT_SEARCH_SOURCE_TIMEOUT_MS] (same 20 s as the sex-video
   *   per-source cap): a slow source delays only its own rows.
   * - Dedupe against [hanimeResults] (the Hanime rows already shown):
   *   a fallback episode is dropped when a Hanime row carries the
   *   SAME episode number AND the same series (equal URL slug stems
   *   — see [urlSlugStem]). Stems, not [TitleNormalizer.isDuplicate]:
   *   the contains leg (0.9) would collapse a sequel ("X 2") into
   *   its original ("X"). A missed dedupe (different romanization)
   *   only costs one extra row, never a lost title.
   * - Dedupe across fallback sources the same way (same episode +
   *   same stem): the earlier chain source wins — it is also the one
   *   with a poster when one exists (WatchHentai / HentaiMama).
   * - Series sources (WatchHentai / HentaiMama) return series, so
   *   their episode lists are fetched (top [MAX_FALLBACK_SERIES] by
   *   score) — one row per episode, poster from the series (else the
   *   episode thumb). Episode sources return episodes directly.
   * - Every kept row is registered (minted id + disk save) before it
   *   is returned, so tapping it always finds its entry.
   */
  suspend fun searchFallbackRows(
    query: String,
    hanimeResults: List<Anime>,
  ): List<Anime> {
    return try {
      val searchTitle = TitleNormalizer.stripTrailingNumber(query.trim())
      if (searchTitle.isBlank()) return emptyList()
      val rows =
        coroutineScope {
          val jobs =
            listOf(
              async { cappedFallbackSearch(StreamingSource.WATCHHENTAI) { searchWatchHentaiRows(searchTitle) } },
              async { cappedFallbackSearch(StreamingSource.HENTAIMAMA) { searchHentaiMamaRows(searchTitle) } },
              async { cappedFallbackSearch(StreamingSource.HSTREAM) { searchHStreamRows(searchTitle) } },
              async { cappedFallbackSearch(StreamingSource.HENTAIGASM) { searchHentaigasmRows(searchTitle) } },
              async { cappedFallbackSearch(StreamingSource.HENTAIPLAY) { searchHentaiPlayRows(searchTitle) } },
              async { cappedFallbackSearch(StreamingSource.OPPAISTREAM) { searchOppaiRows(searchTitle) } },
            )
          jobs.awaitAll().flatten()
        }
      val kept = dedupeFallbackRows(rows, hanimeResults)
      val out = ArrayList<Anime>(kept.size)
      for (row in kept) {
        val entry =
          HentaiFallbackEntry(
            domainId =
              SourceIds.hentaiFallbackDomainId(row.source, row.pageUrl),
            source = row.source,
            displayTitle = row.displayTitle,
            episodeNumber = row.episodeNumber,
            pageUrl = row.pageUrl,
            posterUrl = row.posterUrl,
          )
        out.add(registerFallback(entry).toAnime())
      }
      if (out.isNotEmpty()) saveFallbackRegistryToDisk()
      out
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  /**
   * One fallback source's search, capped at
   * [ADULT_SEARCH_SOURCE_TIMEOUT_MS]: a timeout reads as an empty
   * list for that source only (never an error, never a stall). The
   * SEARCH log line names the source and the outcome — never the
   * query or any title.
   */
  private suspend fun cappedFallbackSearch(
    source: StreamingSource,
    search: suspend () -> List<FallbackPendingRow>,
  ): List<FallbackPendingRow> {
    val startedMs = System.currentTimeMillis()
    val rows = withTimeoutOrNull(ADULT_SEARCH_SOURCE_TIMEOUT_MS) { search() }
    val ms = System.currentTimeMillis() - startedMs
    if (rows == null) {
      DiagLogger.log("SEARCH", "hentai source=${source.name} result=TIMEOUT ms=$ms")
      return emptyList()
    }
    DiagLogger.log("SEARCH", "hentai source=${source.name} result=ok n=${rows.size} ms=$ms")
    return rows
  }

  /** One not-yet-registered fallback episode row. */
  private data class FallbackPendingRow(
    val source: StreamingSource,
    val displayTitle: String,
    val episodeNumber: Int,
    val pageUrl: String,
    val posterUrl: String?,
  )

  private suspend fun searchWatchHentaiRows(
    searchTitle: String,
  ): List<FallbackPendingRow> {
    return try {
      val out = ArrayList<FallbackPendingRow>()
      // Loose episode videos need no second fetch — they are rows
      // as-is, with the card thumb the search page carried.
      when (val result = watchHentai.searchVideos(searchTitle)) {
        is NetworkResult.Success -> {
          for (video in result.data) {
            out.add(
              FallbackPendingRow(
                source = StreamingSource.WATCHHENTAI,
                displayTitle = video.title,
                episodeNumber = video.episodeNumber,
                pageUrl = video.url,
                posterUrl = video.thumbUrl,
              ),
            )
          }
        }
        is NetworkResult.Error -> Unit
      }
      // Series: best first, top MAX_FALLBACK_SERIES, episode lists
      // fetched in parallel (one page per series).
      val series =
        when (val result = watchHentai.searchSeries(searchTitle)) {
          is NetworkResult.Error -> return out
          is NetworkResult.Success -> result.data
        }
      val best =
        series.sortedByDescending { TitleNormalizer.score(searchTitle, it.title) }
          .take(MAX_FALLBACK_SERIES)
      val expanded =
        coroutineScope {
          best.map { item ->
            async {
              when (val result = watchHentai.fetchSeriesEpisodes(item.url)) {
                is NetworkResult.Error -> item to emptyList()
                is NetworkResult.Success -> item to result.data
              }
            }
          }.awaitAll()
        }
      for ((item, episodes) in expanded) {
        for (episode in episodes) {
          out.add(
            FallbackPendingRow(
              source = StreamingSource.WATCHHENTAI,
              displayTitle = episodeDisplayTitle(item.title, episode.title, episode.number),
              episodeNumber = episode.number,
              pageUrl = episode.url,
              posterUrl = item.posterUrl ?: episode.thumbUrl,
            ),
          )
        }
      }
      out
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  private suspend fun searchHentaiMamaRows(
    searchTitle: String,
  ): List<FallbackPendingRow> {
    return try {
      val series =
        when (val result = hentaiMama?.searchSeries(searchTitle)) {
          null -> return emptyList()
          is NetworkResult.Error -> return emptyList()
          is NetworkResult.Success -> result.data
        }
      val best =
        series.sortedByDescending { TitleNormalizer.score(searchTitle, it.title) }
          .take(MAX_FALLBACK_SERIES)
      val expanded =
        coroutineScope {
          best.map { item ->
            async {
              when (val result = hentaiMama?.fetchSeriesEpisodes(item.url)) {
                null -> item to emptyList()
                is NetworkResult.Error -> item to emptyList()
                is NetworkResult.Success -> item to result.data
              }
            }
          }.awaitAll()
        }
      val out = ArrayList<FallbackPendingRow>()
      for ((item, episodes) in expanded) {
        for (episode in episodes) {
          out.add(
            FallbackPendingRow(
              source = StreamingSource.HENTAIMAMA,
              displayTitle = episodeDisplayTitle(item.title, episode.title, episode.number),
              episodeNumber = episode.number,
              pageUrl = episode.url,
              posterUrl = item.posterUrl ?: episode.thumbUrl,
            ),
          )
        }
      }
      out
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  private suspend fun searchHStreamRows(
    searchTitle: String,
  ): List<FallbackPendingRow> {
    return try {
      val videos =
        when (val result = hStream?.searchVideos(searchTitle)) {
          null -> return emptyList()
          is NetworkResult.Error -> return emptyList()
          is NetworkResult.Success -> result.data
        }
      videos.map { video ->
        FallbackPendingRow(
          source = StreamingSource.HSTREAM,
          displayTitle = video.title,
          episodeNumber = video.episodeNumber,
          pageUrl = video.url,
          posterUrl = video.thumbUrl,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  private suspend fun searchHentaigasmRows(
    searchTitle: String,
  ): List<FallbackPendingRow> {
    return try {
      val episodes =
        when (val result = hentaigasm?.searchEpisodes(searchTitle)) {
          null -> return emptyList()
          is NetworkResult.Error -> return emptyList()
          is NetworkResult.Success -> result.data
        }
      episodes.map { episode ->
        FallbackPendingRow(
          source = StreamingSource.HENTAIGASM,
          displayTitle = episode.title,
          episodeNumber = episode.episodeNumber,
          pageUrl = episode.url,
          posterUrl = episode.thumbUrl,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  private suspend fun searchHentaiPlayRows(
    searchTitle: String,
  ): List<FallbackPendingRow> {
    return try {
      val episodes =
        when (val result = hentaiPlay?.searchEpisodes(searchTitle)) {
          null -> return emptyList()
          is NetworkResult.Error -> return emptyList()
          is NetworkResult.Success -> result.data
        }
      episodes.map { episode ->
        FallbackPendingRow(
          source = StreamingSource.HENTAIPLAY,
          displayTitle = episode.title,
          episodeNumber = episode.episodeNumber,
          pageUrl = episode.url,
          posterUrl = episode.thumbUrl,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  private suspend fun searchOppaiRows(
    searchTitle: String,
  ): List<FallbackPendingRow> {
    return try {
      val episodes =
        when (val result = oppaiStream?.searchEpisodes(searchTitle)) {
          null -> return emptyList()
          is NetworkResult.Error -> return emptyList()
          is NetworkResult.Success -> result.data
        }
      episodes.map { episode ->
        FallbackPendingRow(
          source = StreamingSource.OPPAISTREAM,
          displayTitle = episode.title,
          episodeNumber = episode.episodeNumber,
          pageUrl = episode.url,
          posterUrl = episode.thumbUrl,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  /**
   * Row title for one episode of a series-source series: the
   * episode's own title when it actually names the series (it
   * usually does — "X Episode 6"), else the honest composition
   * "$seriesTitle Episode $N" (never a bare "Episode 6", which
   * would leave rows indistinguishable in the list).
   */
  private fun episodeDisplayTitle(
    seriesTitle: String,
    episodeTitle: String,
    episodeNumber: Int,
  ): String {
    val clean = episodeTitle.trim()
    if (clean.isNotBlank()) {
      val normalizedEpisode = TitleNormalizer.normalizeSearchText(clean)
      val normalizedSeries = TitleNormalizer.normalizeSearchText(seriesTitle)
      if (normalizedSeries.isNotBlank() && normalizedEpisode.contains(normalizedSeries)) {
        return clean
      }
    }
    return "$seriesTitle Episode $episodeNumber"
  }

  /**
   * Dedupe for fallback rows: drop a row when a Hanime row already
   * carries the SAME episode number AND the same series (equal URL
   * slug stems), and drop a later-chain duplicate of a row already
   * kept (same episode + same stem — the earlier source wins).
   * Stem equality, not title similarity: see [searchFallbackRows].
   */
  private fun dedupeFallbackRows(
    rows: List<FallbackPendingRow>,
    hanimeResults: List<Anime>,
  ): List<FallbackPendingRow> {
    val kept = ArrayList<FallbackPendingRow>()
    for (row in rows) {
      val stem = urlSlugStem(row.pageUrl)
      if (stem.isNotBlank()) {
        val dupHanime =
          hanimeResults.any { hanime ->
            val hanimeEpisode = hanime.episodes.firstOrNull()?.episodeNumber ?: 1
            hanimeEpisode == row.episodeNumber &&
              hanime.synonyms.firstOrNull()?.let { urlSlugStem(it) } == stem
          }
        if (dupHanime) continue
        val dupIndex =
          kept.indexOfFirst { other ->
            other.episodeNumber == row.episodeNumber &&
              urlSlugStem(other.pageUrl) == stem
          }
        if (dupIndex >= 0) {
          // fix218: the earlier source still wins the row, but a
          // poster-bearing duplicate donates its poster when the
          // kept row has none (black card otherwise).
          val other = kept[dupIndex]
          if (other.posterUrl.isNullOrBlank() && !row.posterUrl.isNullOrBlank()) {
            kept[dupIndex] = other.copy(posterUrl = row.posterUrl)
          }
          continue
        }
      }
      kept.add(row)
    }
    return kept
  }

  /**
   * Series slug stem of one episode page URL (or a bare Hanime slug):
   * the last path segment with its episode marker removed
   * ("bible-black-new-testament-episode-6-english" ->
   * "bible-black-new-testament", "overflow-1" -> "overflow").
   * String operations only (no regex) — the stem is what dedupe
   * compares, and a wrong stem only costs an extra row.
   *
   * A trailing number is stripped only when no episode marker was
   * consumed — "overflow-2-episode-1" stems to "overflow-2", so a
   * sequel never collapses into its original at the same episode
   * number (and "overflow-2-1" still stems to "overflow-2": the one
   * stripped number is the episode).
   */
  private fun urlSlugStem(pageUrl: String): String {
    var stem =
      pageUrl.trim().trimEnd('/').substringAfterLast('/').substringBefore('?')
        .trim().lowercase()
    if (stem.isBlank()) return ""
    for (suffix in listOf("-english", "-subbed", "-raw")) {
      if (stem.endsWith(suffix)) stem = stem.dropLast(suffix.length)
    }
    val episodeMarker = "-episode-"
    val episodeIdx = stem.lastIndexOf(episodeMarker)
    var markerConsumed = false
    if (episodeIdx >= 0) {
      val after = stem.substring(episodeIdx + episodeMarker.length)
      if (after.isNotEmpty() && after.all { it.isDigit() }) {
        stem = stem.substring(0, episodeIdx)
        markerConsumed = true
      }
    }
    // No episode marker: a trailing number is the episode number
    // itself ("overflow-1" -> "overflow"). With a marker, the number
    // left behind belongs to the SERIES name ("overflow-2-episode-1"
    // -> "overflow-2") — stripping it would collapse a sequel into
    // its original at the same episode number.
    if (!markerConsumed) {
      val lastDash = stem.lastIndexOf('-')
      if (lastDash > 0) {
        val tail = stem.substring(lastDash + 1)
        if (tail.isNotEmpty() && tail.all { it.isDigit() }) {
          stem = stem.substring(0, lastDash)
        }
      }
    }
    return stem
  }

  suspend fun resolveStreams(
    anime: Anime,
    episodeNumber: Int,
    seasonNumber: Int?,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult> {
    return try {
      // 1.0.35: sex-video ids never go through the Hanime path — the
      // sex-video resolver owns them (own source + cross-source
      // fallback). The Hanime exclusion check below must not run for
      // them: it only knows the four hentai sources.
      if (SourceIds.kindOf(anime.id) == SourceIds.SourceKind.SEXVIDEO) {
        val resolver = sexVideo
          ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
        return resolver.resolveStreams(anime, episodeNumber, excludedSources)
      }
      // 1.0.83: animation entries resolve directly from their own
      // registered page. No Hanime title search and no sex-video
      // cross-source fallback: animation and real film never mix.
      if (SourceIds.isHentaiFallbackId(anime.id) ||
        SourceIds.isAnimationId(anime.id)
      ) {
        val entry = lookupFallback(anime.id)
        if (entry?.isAnimation == true) {
          val client = animation
            ?: return NetworkResult.Error(NetworkFailure.SourceUnavailable())
          val episodePageUrl =
            entry.episodePageUrls.getOrNull(episodeNumber - 1)
          val ownResult =
            if (entry.source in excludedSources) {
              NetworkResult.Error(NetworkFailure.SourceUnavailable())
            } else {
              client.resolveStreams(
                item = entry.toAnimationItem(),
                episodeNumber = episodeNumber,
                episodePageUrl = episodePageUrl,
              )
            }
          if (ownResult is NetworkResult.Success) {
            return NetworkResult.Success(
              ResolvedStreamsResult(
                links = ownResult.data,
                activeSource = entry.source,
                attemptedSources = listOf(entry.source),
              ),
            )
          }
          // fix228: cross-source chain; NotFound never crosses.
          val ownFailure =
            (ownResult as NetworkResult.Error).failure
          if (ownFailure !is NetworkFailure.NotFound) {
            client.resolveCrossSource(
              item = entry.toAnimationItem(),
              episodeNumber = episodeNumber,
              excludedSources = excludedSources,
            )?.let { return it }
          }
          return NetworkResult.Error(ownFailure)
        }
      }
      // Adult entries carry no season data (grouped titles have
      // several episodes, still season-less), so seasonNumber is
      // accepted for signature compatibility and ignored.
      // 1.0.22: honour the player's source exclusion — without it the
      // source-level fallback re-resolve hands Hanime back again and the
      // player's defensive check gives up with the error card, even
      // though WatchHentai could have served the episode.
      if (StreamingSource.HANIME in excludedSources &&
        StreamingSource.WATCHHENTAI in excludedSources &&
        StreamingSource.HENTAIMAMA in excludedSources &&
        StreamingSource.HSTREAM in excludedSources &&
        StreamingSource.OPPAISTREAM in excludedSources &&
        StreamingSource.HENTAIGASM in excludedSources &&
        StreamingSource.HENTAIPLAY in excludedSources
      ) {
        return NetworkResult.Error(NetworkFailure.SourceUnavailable())
      }
      // 1.0.59: a fallback-only title has no Hanime catalog item —
      // skip the Hanime lookup and run the fallback chain on its own
      // title. The chain re-proves title + episode number, exactly
      // like any fallback play; the registry entry is only the
      // address, never the proof.
      if (SourceIds.isHentaiFallbackId(anime.id)) {
        return resolveViaFallbackChain(anime, episodeNumber, excludedSources)
          ?: NetworkResult.Error(NetworkFailure.NotAvailableInAnySource())
      }
      val rawId = SourceIds.hanimeId(anime.id)
      val baseItem = rawId?.let { findItem(it) }
      if (baseItem == null) {
        // fix228: known title enters fallback chain directly.
        if (anime.displayTitle.isBlank()) {
          return NetworkResult.Error(NetworkFailure.NotFound())
        }
        return resolveViaFallbackChain(
          anime,
          episodeNumber,
          excludedSources,
        )
          ?: NetworkResult.Error(
            NetworkFailure.NotAvailableInAnySource(),
          )
      }
      // 1.0.29: a grouped title plays the EPISODE's own catalog item,
      // not the item the details page was opened from — the Hanime
      // handshake is by slug, and each episode has its own slug. A
      // single-episode title is unchanged: its only item is itself.
      val item =
        if (anime.episodes.size > 1) {
          itemForGroupedEpisode(baseItem, episodeNumber) ?: baseItem
        } else {
          baseItem
        }
      val hanimeAttempt =
        if (StreamingSource.HANIME in excludedSources) null
        else tryHanime(anime, item)
      if (hanimeAttempt is NetworkResult.Success) return hanimeAttempt
      val chainResult = resolveViaFallbackChain(anime, episodeNumber, excludedSources)
      if (chainResult is NetworkResult.Success) return chainResult
      // 1.0.28 (Fix 4): every source exhausted and Hanime produced
      // no error of its own (signer null) — say so honestly instead
      // of the generic "unexpected error".
      hanimeAttempt
        ?: NetworkResult.Error(NetworkFailure.NotAvailableInAnySource())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * 1.0.59: the fallback chain, factored out of [resolveStreams] so
   * the registry path (a title with no Hanime item) can run it too.
   * Tries WatchHentai -> HentaiMama -> HStream -> Hentaigasm ->
   * HentaiPlay -> Oppai in order; a null client (not provided) skips
   * its source, exactly like an exclusion. Returns the first Success,
   * else null — the caller picks the honest error (the Hanime
   * attempt's error on the Hanime path, NotAvailableInAnySource on
   * the registry path). The moved code is the old inline block,
   * unchanged; the helper itself never throws except cancellation.
   */
  private suspend fun resolveViaFallbackChain(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource>,
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val fallback =
        if (StreamingSource.WATCHHENTAI in excludedSources) null
        else tryWatchHentai(anime, episodeNumber, excludedSources)
      if (fallback is NetworkResult.Success) return fallback
      // 1.0.25: HentaiMama then HStream, in that order. A null client
      // (not provided) skips its source, exactly like an exclusion.
      val mamaFallback =
        if (StreamingSource.HENTAIMAMA in excludedSources || hentaiMama == null) null
        else tryHentaiMama(anime, episodeNumber, excludedSources)
      if (mamaFallback is NetworkResult.Success) return mamaFallback
      val hstreamFallback =
        if (StreamingSource.HSTREAM in excludedSources || hStream == null) null
        else tryHStream(anime, episodeNumber, excludedSources)
      if (hstreamFallback is NetworkResult.Success) return hstreamFallback
      // 1.0.57: Hentaigasm, before Oppai. A null client (not
      // provided) skips its source, exactly like an exclusion.
      val hentaigasmFallback =
        if (StreamingSource.HENTAIGASM in excludedSources || hentaigasm == null) null
        else tryHentaigasm(anime, episodeNumber, excludedSources)
      if (hentaigasmFallback is NetworkResult.Success) return hentaigasmFallback
      // 1.0.58: HentaiPlay, after Hentaigasm and before Oppai. A
      // null client (not provided) skips its source, exactly like
      // an exclusion.
      val hentaiPlayFallback =
        if (StreamingSource.HENTAIPLAY in excludedSources || hentaiPlay == null) null
        else tryHentaiPlay(anime, episodeNumber, excludedSources)
      if (hentaiPlayFallback is NetworkResult.Success) return hentaiPlayFallback
      // 1.0.56: Oppai.stream, LAST in the chain. A null client (not
      // provided) skips its source, exactly like an exclusion.
      val oppaiFallback =
        if (StreamingSource.OPPAISTREAM in excludedSources || oppaiStream == null) null
        else tryOppaiStream(anime, episodeNumber, excludedSources)
      if (oppaiFallback is NetworkResult.Success) return oppaiFallback
      null
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Hanime path. Returns null when it must be skipped (no signer, or the
   * signer produced no signature); otherwise the handshake result — a
   * Success only when at least one playable guest link at or below 720p
   * came back.
   */
  private suspend fun tryHanime(
    anime: Anime,
    item: HanimeItem,
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val signature = signer?.sign() ?: return null
      // A CSRF failure must not block the handshake: null means "omit header".
      val csrfToken = hanime.fetchCsrfToken()
      when (
        val result =
          hanime.handshakeStreams(
            slug = item.slug,
            signature = signature.signature,
            time = signature.time,
            csrfToken = csrfToken,
          )
      ) {
        is NetworkResult.Error -> result
        is NetworkResult.Success -> {
          val links =
            result.data
              .filter { it.isGuestAllowed && it.height in 1..720 }
              .sortedByDescending { it.height }
              .map { stream ->
                StreamLink(
                  url = stream.src,
                  qualityLabel = normalizeQualityLabel("${stream.height}p"),
                  isDirectHlsOrVideo = true,
                  audioType = StreamAudioType.PERSIAN_SUB,
                  source = StreamingSource.HANIME,
                  headers =
                    mapOf(
                      "Referer" to "https://hanime.tv/",
                      "User-Agent" to CHROME_USER_AGENT,
                    ),
                  // 1.0.24: the served title is the catalog item's own
                  // name — proven by the id round-trip, never the
                  // requested title restated.
                  matchedTitle = item.name,
                  downloadUrl = stream.src,
                  subtitleUrl = null,
                  audioLanguage = "ja",
                )
              }
          if (links.isEmpty()) {
            NetworkResult.Error(NetworkFailure.SourceUnavailable())
          } else {
            // 1.0.22: probe the handshake links before the player opens.
            // All three qualities come from one handshake, so when one
            // m3u8 is dead (Cloudflare on this IP, expired handshake)
            // they are usually all dead — a dead list falls through to
            // WatchHentai here instead of opening the player with a
            // link already known dead.
            // 1.0.41: remember the handshake hosts BEFORE probing — a
            // handshake can return absolute CDN hosts the static worker
            // list does not know, and the probe itself must go through
            // the adult worker (direct is filtered).
            links.forEach { AdultHosts.rememberStreamHost(it.url) }
            val aliveLinks = probeLinksAlive(links)
            if (aliveLinks.isEmpty()) {
              NetworkResult.Error(NetworkFailure.SourceUnavailable())
            } else {
              NetworkResult.Success(
                ResolvedStreamsResult(
                  links = aliveLinks,
                  activeSource = StreamingSource.HANIME,
                  attemptedSources = listOf(StreamingSource.HANIME),
                ),
              )
            }
          }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Error(NetworkFailure.Unknown(e))
    }
  }

  /**
   * WatchHentai fallback. Returns null on any step failing; on success a
   * single "Auto" link (one MP4 per episode — no resolution is ever
   * invented for this source).
   *
   * 1.0.24: the picked series must PROVE it is the requested title
   * ([TitleNormalizer.isDuplicate]) and must actually have the requested
   * episode number — otherwise this returns null and the caller shows
   * the honest error instead of playing a different title.
   *
   * 1.0.28 (Fix 2): the fallbacks search by the stripped title
   * ([TitleNormalizer.stripTrailingNumber]) — the trailing " 1" /
   * " Season 1" on 94.5% of catalog titles yields zero candidates
   * otherwise. The 0.80 identity proof and the episode-number check
   * are unchanged; the scoring uses the stripped title too, because
   * scoring the suffixed title against the source's bare title scores
   * ~0.48 and could never pass. (Fix 3): when the series path finds
   * nothing, the search page's Videos tab is tried as a secondary
   * path — a title with no series page can still exist as loose
   * episode videos.
   */
  private suspend fun tryWatchHentai(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val searchTitle = TitleNormalizer.stripTrailingNumber(anime.displayTitle)
      tryWatchHentaiSeries(searchTitle, anime, episodeNumber, excludedSources)
        ?: tryWatchHentaiVideos(searchTitle, anime, episodeNumber, excludedSources)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /** Series-page path of [tryWatchHentai]: search -> best series -> episode list -> episode MP4. */
  private suspend fun tryWatchHentaiSeries(
    searchTitle: String,
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource>,
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val series =
        when (val result = watchHentai.searchSeries(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (series.isEmpty()) return null
      val best =
        series.maxByOrNull { TitleNormalizer.score(searchTitle, it.title) }
          ?: return null
      // 1.0.24: identity proof — the picked series must PROVE it is the
      // requested title: either direction scores at the streaming
      // threshold (0.80, see TitleNormalizer.isDuplicate). A sequel or
      // similar-named title must never be silently substituted; no
      // passing candidate means no fallback at all.
      if (!TitleNormalizer.isDuplicate(searchTitle, best.title)) return null
      val episodes =
        when (val result = watchHentai.fetchSeriesEpisodes(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      // 1.0.24: the requested episode number must actually exist in
      // the picked series — never fall back to the first episode of a
      // (possibly different) series.
      val episode =
        episodes.firstOrNull { it.number == episodeNumber }
          ?: return null
      val mp4 =
        when (val result = watchHentai.fetchEpisodeMp4(episode.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (mp4.isBlank()) return null
      val link =
        StreamLink(
          url = mp4,
          qualityLabel = "Auto",
          isDirectHlsOrVideo = true,
          audioType = StreamAudioType.PERSIAN_SUB,
          source = StreamingSource.WATCHHENTAI,
          headers =
            mapOf(
              "Referer" to "https://watchhentai.net/",
              "User-Agent" to CHROME_USER_AGENT,
            ),
          // 1.0.24: the served title is the picked series' real
          // title, so the player and the repository can verify what was
          // actually served instead of trusting the request.
          matchedTitle = best.title,
          downloadUrl = mp4,
          subtitleUrl = null,
          audioLanguage = null,
        )
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = listOf(link),
          activeSource = StreamingSource.WATCHHENTAI,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              add(StreamingSource.WATCHHENTAI)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * 1.0.28 (Fix 3): secondary WatchHentai path — the search page's
   * Videos tab. Used only when the series path finds nothing: a title
   * that exists only as loose episode videos has no series page, so
   * the series search is empty. Same identity rules: the video's
   * title part must prove the requested title and its slug episode
   * number must equal the requested episode.
   */
  private suspend fun tryWatchHentaiVideos(
    searchTitle: String,
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource>,
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val videos =
        when (val result = watchHentai.searchVideos(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (videos.isEmpty()) return null
      val best =
        videos.maxByOrNull {
          TitleNormalizer.score(searchTitle, videoTitlePart(it.title))
        }
          ?: return null
      val titlePart = videoTitlePart(best.title)
      if (!TitleNormalizer.isDuplicate(searchTitle, titlePart)) return null
      if (best.episodeNumber != episodeNumber) return null
      val mp4 =
        when (val result = watchHentai.fetchEpisodeMp4(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (mp4.isBlank()) return null
      val link =
        StreamLink(
          url = mp4,
          qualityLabel = "Auto",
          isDirectHlsOrVideo = true,
          audioType = StreamAudioType.PERSIAN_SUB,
          source = StreamingSource.WATCHHENTAI,
          headers =
            mapOf(
              "Referer" to "https://watchhentai.net/",
              "User-Agent" to CHROME_USER_AGENT,
            ),
          // 1.0.24: the served title is the video's own title part,
          // so the player and the repository can verify what was
          // actually served instead of trusting the request.
          matchedTitle = titlePart,
          downloadUrl = mp4,
          subtitleUrl = null,
          audioLanguage = null,
        )
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = listOf(link),
          activeSource = StreamingSource.WATCHHENTAI,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              add(StreamingSource.WATCHHENTAI)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /** "Ane wa Yanmama Junyuu-chuu – Episode 1" -> "Ane wa Yanmama Junyuu-chuu". */
  private fun videoTitlePart(videoTitle: String): String =
    videoTitle
      .replace(
        Regex("\\s*[\\u2013-]\\s*Episode\\s+\\d+\\s*$", RegexOption.IGNORE_CASE),
        "",
      )
      .trim()
      .ifBlank { videoTitle.trim() }

  /**
   * HentaiMama fallback (1.0.25). Same shape as [tryWatchHentai]:
   * search -> best series -> episode list -> episode links. The
   * 1080p cap is enforced in the client ([HentaiMamaApiClient]
   * drops 1080p at parse time), so only real 720p/480p MP4 links
   * can arrive here. Subtitles are burned in — subtitleUrl stays
   * null, never faked.
   *
   * 1.0.24 identity rule, unchanged: the picked series must PROVE
   * it is the requested title ([TitleNormalizer.isDuplicate]) AND
   * must actually have the requested episode number — otherwise
   * this returns null and the caller shows the honest error
   * instead of playing a different title.
   */
  private suspend fun tryHentaiMama(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val client = hentaiMama ?: return null
      // 1.0.28 (Fix 2): search by the stripped title (see
      // [TitleNormalizer.stripTrailingNumber]); the trailing " 1" /
      // " Season 1" yields zero candidates otherwise.
      val searchTitle = TitleNormalizer.stripTrailingNumber(anime.displayTitle)
      val series =
        when (val result = client.searchSeries(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (series.isEmpty()) return null
      val best =
        series.maxByOrNull { TitleNormalizer.score(searchTitle, it.title) }
          ?: return null
      // 1.0.24: identity proof — the picked series must PROVE it is
      // the requested title: either direction scores at the streaming
      // threshold (0.80, see TitleNormalizer.isDuplicate). A sequel
      // or similar-named title must never be silently substituted.
      if (!TitleNormalizer.isDuplicate(searchTitle, best.title)) return null
      val episodes =
        when (val result = client.fetchSeriesEpisodes(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      // 1.0.24: the requested episode number must actually exist in
      // the picked series — never fall back to the first episode of
      // a (possibly different) series.
      val episode =
        episodes.firstOrNull { it.number == episodeNumber }
          ?: return null
      val links =
        when (val result = client.fetchEpisodeLinks(episode.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (links.isEmpty()) return null
      val streamLinks =
        links.map { mamaLink ->
          StreamLink(
            url = mamaLink.url,
            qualityLabel = mamaLink.qualityLabel,
            isDirectHlsOrVideo = true,
            audioType = StreamAudioType.PERSIAN_SUB,
            source = StreamingSource.HENTAIMAMA,
            headers =
              mapOf(
                "Referer" to "https://hentaimama.io/",
                "User-Agent" to CHROME_USER_AGENT,
              ),
            // 1.0.24: the served title is the picked series' real
            // title, so the player and the repository can verify what
            // was actually served instead of trusting the request.
            matchedTitle = best.title,
            downloadUrl = mamaLink.url,
            subtitleUrl = null,
            audioLanguage = null,
          )
        }
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = streamLinks,
          activeSource = StreamingSource.HENTAIMAMA,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              if (StreamingSource.WATCHHENTAI !in excludedSources) {
                add(StreamingSource.WATCHHENTAI)
              }
              add(StreamingSource.HENTAIMAMA)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * HStream fallback (1.0.25). Same shape as [tryWatchHentai], but
   * search returns per-episode video pages directly (no series
   * page): search -> best video -> player API links. One 720p DASH
   * manifest per CDN domain, in the API's failover order, each with
   * its real English `eng.ass` subtitle.
   *
   * PLAYBACK-ONLY: the links are DASH manifests, which the download
   * worker cannot download — `downloadUrl` is left null and the
   * source tag ([StreamingSource.HSTREAM]) lets the integration
   * layer disable downloads/ADM for them.
   *
   * 1.0.24 identity rule, unchanged, with HStream's double proof:
   * the picked video's slug `-N` suffix must equal the requested
   * episode number AND the player API's own title (e.g.
   * "Bible Black - 1") must agree — its trailing episode number,
   * when present, must match too, and its title part must prove
   * the requested title ([TitleNormalizer.isDuplicate]). Any
   * disagreement returns null.
   */
  private suspend fun tryHStream(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val client = hStream ?: return null
      // 1.0.28 (Fix 2): search by the stripped title (see
      // [TitleNormalizer.stripTrailingNumber]); the trailing " 1" /
      // " Season 1" yields zero candidates otherwise.
      val searchTitle = TitleNormalizer.stripTrailingNumber(anime.displayTitle)
      val videos =
        when (val result = client.searchVideos(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (videos.isEmpty()) return null
      val best =
        videos.maxByOrNull { TitleNormalizer.score(searchTitle, it.title) }
          ?: return null
      // 1.0.24: identity proof — the picked video must PROVE it is
      // the requested title: either direction scores at the streaming
      // threshold (0.80, see TitleNormalizer.isDuplicate). A sequel
      // or similar-named title must never be silently substituted.
      if (!TitleNormalizer.isDuplicate(searchTitle, best.title)) return null
      // 1.0.24: the requested episode number must actually be the
      // picked video's own slug suffix — never fall back to another
      // episode of a (possibly different) series.
      if (best.episodeNumber != episodeNumber) return null
      val episodeLinks =
        when (val result = client.fetchEpisodeLinks(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (episodeLinks.links.isEmpty()) return null
      // 1.0.24: the player API's own title must agree with the slug
      // proof. "Bible Black - 1" proves both the title and episode
      // 1; a trailing "- N" that disagrees with the requested
      // episode, or a title part that is not the requested title,
      // means the API served a different video.
      val apiTitle = episodeLinks.title.trim()
      if (apiTitle.isBlank()) return null
      val apiEpisode =
        Regex("-\\s*(\\d+)\\s*$").find(apiTitle)
          ?.groupValues?.getOrNull(1)?.toIntOrNull()
      if (apiEpisode != null && apiEpisode != episodeNumber) return null
      val apiTitlePart =
        apiTitle.replace(Regex("\\s*-\\s*\\d+\\s*$"), "").trim()
      val titleToCheck = apiTitlePart.ifBlank { apiTitle }
      if (!TitleNormalizer.isDuplicate(searchTitle, titleToCheck)) return null
      val streamLinks =
        episodeLinks.links.map { hstreamLink ->
          StreamLink(
            url = hstreamLink.url,
            qualityLabel = hstreamLink.qualityLabel,
            isDirectHlsOrVideo = true,
            audioType = StreamAudioType.PERSIAN_SUB,
            source = StreamingSource.HSTREAM,
            headers =
              mapOf(
                "Referer" to best.url,
                "User-Agent" to CHROME_USER_AGENT,
              ),
            // 1.0.24: the served title is the player API's real
            // title, so the player and the repository can verify
            // what was actually served instead of trusting the
            // request.
            matchedTitle = apiTitle,
            // Playback-only (DASH): no download URL — the download
            // worker cannot download a manifest.
            downloadUrl = null,
            subtitleUrl = hstreamLink.subtitleUrl,
            audioLanguage = null,
          )
        }
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = streamLinks,
          activeSource = StreamingSource.HSTREAM,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              if (StreamingSource.WATCHHENTAI !in excludedSources) {
                add(StreamingSource.WATCHHENTAI)
              }
              if (StreamingSource.HENTAIMAMA !in excludedSources) {
                add(StreamingSource.HENTAIMAMA)
              }
              add(StreamingSource.HSTREAM)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Hentaigasm fallback (1.0.57), before Oppai in the chain. Same
   * shape as [tryHStream]: search returns per-episode video pages
   * directly (no series page): search -> best episode -> video
   * page -> one direct MP4.
   *
   * One file only, no quality ladder and no resolution label — the
   * link carries an empty quality label (the UI shows "unknown"),
   * never an invented one. The file is light (~118 MB for the
   * Bible Black probe) — that is why this source sits before Oppai
   * (~1.1 GB WebM). Subtitles are burned in, so there is no
   * separate subtitle to attach. Downloads ARE allowed: the MP4
   * is a direct file.
   *
   * 1.0.24 identity rule, unchanged: the picked episode must PROVE
   * it is the requested title ([TitleNormalizer.isDuplicate]) AND
   * its own episode number must equal the requested one — otherwise
   * this returns null and the caller shows the honest error instead
   * of playing a different title.
   */
  private suspend fun tryHentaigasm(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val client = hentaigasm ?: return null
      // 1.0.28 (Fix 2): search by the stripped title (see
      // [TitleNormalizer.stripTrailingNumber]); the trailing " 1" /
      // " Season 1" yields zero candidates otherwise.
      val searchTitle = TitleNormalizer.stripTrailingNumber(anime.displayTitle)
      val episodes =
        when (val result = client.searchEpisodes(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (episodes.isEmpty()) return null
      val best =
        episodes.maxByOrNull { TitleNormalizer.score(searchTitle, it.title) }
          ?: return null
      // 1.0.24: identity proof — the picked episode must PROVE it is
      // the requested title: either direction scores at the streaming
      // threshold (0.80, see TitleNormalizer.isDuplicate). A sequel
      // or similar-named title must never be silently substituted.
      if (!TitleNormalizer.isDuplicate(searchTitle, best.title)) return null
      // 1.0.24: the requested episode number must actually be the
      // picked episode's own number — never fall back to another
      // episode of a (possibly different) series.
      if (best.episodeNumber != episodeNumber) return null
      val episodeLinks =
        when (val result = client.fetchEpisodeLinks(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      val streamLinks =
        listOf(
          StreamLink(
            url = episodeLinks.url,
            // Single file, no label anywhere on the site — empty
            // (the UI shows "unknown"), never an invented label.
            qualityLabel = "",
            isDirectHlsOrVideo = true,
            audioType = StreamAudioType.PERSIAN_SUB,
            source = StreamingSource.HENTAIGASM,
            headers =
              mapOf(
                "Referer" to best.url,
                "User-Agent" to CHROME_USER_AGENT,
              ),
            // 1.0.24: the served title is the picked episode's real
            // title, so the player and the repository can verify
            // what was actually served instead of trusting the
            // request.
            matchedTitle = best.title,
            downloadUrl = episodeLinks.url,
            // Subtitles are burned in — no separate subtitle file.
            subtitleUrl = null,
            audioLanguage = null,
          ),
        )
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = streamLinks,
          activeSource = StreamingSource.HENTAIGASM,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              if (StreamingSource.WATCHHENTAI !in excludedSources) {
                add(StreamingSource.WATCHHENTAI)
              }
              if (StreamingSource.HENTAIMAMA !in excludedSources) {
                add(StreamingSource.HENTAIMAMA)
              }
              if (StreamingSource.HSTREAM !in excludedSources) {
                add(StreamingSource.HSTREAM)
              }
              add(StreamingSource.HENTAIGASM)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * HentaiPlay fallback (1.0.58), after Hentaigasm and before
   * Oppai. Same shape as [tryHentaigasm]: search returns
   * per-episode watch pages directly (no series page): search ->
   * best episode -> watch page -> one direct MP4 on
   * hentaiplanet.info (subtitles burned in).
   *
   * One file only, no quality ladder and no resolution label — the
   * link carries an empty quality label (the UI shows "unknown"),
   * never an invented one. The file is light (~75 MB) but looks
   * ~480p — that is why this source sits after Hentaigasm (DVD
   * quality) and before Oppai (~1.1 GB WebM) in the chain.
   * Downloads work.
   *
   * 1.0.24 identity rule, unchanged: the picked episode must PROVE
   * it is the requested title ([TitleNormalizer.isDuplicate]) AND
   * its own episode number must equal the requested one — otherwise
   * this returns null and the caller shows the honest error instead
   * of playing a different title.
   */
  private suspend fun tryHentaiPlay(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val client = hentaiPlay ?: return null
      // 1.0.28 (Fix 2): search by the stripped title (see
      // [TitleNormalizer.stripTrailingNumber]); the trailing " 1" /
      // " Season 1" yields zero candidates otherwise.
      val searchTitle = TitleNormalizer.stripTrailingNumber(anime.displayTitle)
      val episodes =
        when (val result = client.searchEpisodes(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (episodes.isEmpty()) return null
      val best =
        episodes.maxByOrNull { TitleNormalizer.score(searchTitle, it.title) }
          ?: return null
      // 1.0.24: identity proof — the picked episode must PROVE it is
      // the requested title: either direction scores at the streaming
      // threshold (0.80, see TitleNormalizer.isDuplicate). A sequel
      // or similar-named title must never be silently substituted.
      if (!TitleNormalizer.isDuplicate(searchTitle, best.title)) return null
      // 1.0.24: the requested episode number must actually be the
      // picked episode's own number — never fall back to another
      // episode of a (possibly different) series.
      if (best.episodeNumber != episodeNumber) return null
      val episodeLinks =
        when (val result = client.fetchEpisodeLinks(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      val streamLinks =
        listOf(
          StreamLink(
            url = episodeLinks.url,
            // Single file, no label anywhere on the site — empty
            // (the UI shows "unknown"), never an invented label.
            qualityLabel = "",
            isDirectHlsOrVideo = true,
            audioType = StreamAudioType.PERSIAN_SUB,
            source = StreamingSource.HENTAIPLAY,
            headers =
              mapOf(
                "Referer" to best.url,
                "User-Agent" to CHROME_USER_AGENT,
              ),
            // 1.0.24: the served title is the picked episode's real
            // title, so the player and the repository can verify
            // what was actually served instead of trusting the
            // request.
            matchedTitle = best.title,
            downloadUrl = episodeLinks.url,
            // Subtitles are burned in — no separate subtitle file.
            subtitleUrl = null,
            audioLanguage = null,
          ),
        )
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = streamLinks,
          activeSource = StreamingSource.HENTAIPLAY,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              if (StreamingSource.WATCHHENTAI !in excludedSources) {
                add(StreamingSource.WATCHHENTAI)
              }
              if (StreamingSource.HENTAIMAMA !in excludedSources) {
                add(StreamingSource.HENTAIMAMA)
              }
              if (StreamingSource.HSTREAM !in excludedSources) {
                add(StreamingSource.HSTREAM)
              }
              if (StreamingSource.HENTAIGASM !in excludedSources) {
                add(StreamingSource.HENTAIGASM)
              }
              add(StreamingSource.HENTAIPLAY)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Oppai.stream fallback (1.0.56), LAST in the chain. Same shape as
   * [tryHStream]: search returns per-episode watch pages directly
   * (no series page): search -> best episode -> watch page -> one
   * direct WebM + its verified English `.vtt` subtitle.
   *
   * One file only, no quality ladder and no resolution label — the
   * link carries an empty quality label (the UI shows "unknown"),
   * never an invented one. The file is large (~1.1 GB per episode,
   * 4K-sized) and streams via Range; that is why this source sits
   * last — a title present on an earlier source prefers the lighter
   * stream. 1.0.58 (Amin): downloads are NOT allowed anymore —
   * Oppai is streaming-only, like HStream (the file is too big to
   * download): downloadUrl is null here AND
   * DetailsViewModel.isDownloadable refuses OPPAISTREAM.
   *
   * 1.0.24 identity rule, unchanged: the picked episode must PROVE
   * it is the requested title ([TitleNormalizer.isDuplicate]) AND
   * its own episode number must equal the requested one — otherwise
   * this returns null and the caller shows the honest error instead
   * of playing a different title. The subtitle is attached only
   * when the client Range-verified the `.vtt` (the site emits the
   * track element even for titles whose file 404s).
   */
  private suspend fun tryOppaiStream(
    anime: Anime,
    episodeNumber: Int,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>? {
    return try {
      val client = oppaiStream ?: return null
      // 1.0.28 (Fix 2): search by the stripped title (see
      // [TitleNormalizer.stripTrailingNumber]); the trailing " 1" /
      // " Season 1" yields zero candidates otherwise.
      val searchTitle = TitleNormalizer.stripTrailingNumber(anime.displayTitle)
      val episodes =
        when (val result = client.searchEpisodes(searchTitle)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      if (episodes.isEmpty()) return null
      val best =
        episodes.maxByOrNull { TitleNormalizer.score(searchTitle, it.title) }
          ?: return null
      // 1.0.24: identity proof — the picked episode must PROVE it is
      // the requested title: either direction scores at the streaming
      // threshold (0.80, see TitleNormalizer.isDuplicate). A sequel
      // or similar-named title must never be silently substituted.
      if (!TitleNormalizer.isDuplicate(searchTitle, best.title)) return null
      // 1.0.24: the requested episode number must actually be the
      // picked episode's own number — never fall back to another
      // episode of a (possibly different) series.
      if (best.episodeNumber != episodeNumber) return null
      val episodeLinks =
        when (val result = client.fetchEpisodeLinks(best.url)) {
          is NetworkResult.Error -> return null
          is NetworkResult.Success -> result.data
        }
      val streamLinks =
        listOf(
          StreamLink(
            url = episodeLinks.url,
            // Single file, no label anywhere on the site — empty
            // (the UI shows "unknown"), never an invented label.
            qualityLabel = "",
            isDirectHlsOrVideo = true,
            audioType = StreamAudioType.PERSIAN_SUB,
            source = StreamingSource.OPPAISTREAM,
            headers =
              mapOf(
                "Referer" to best.url,
                "User-Agent" to CHROME_USER_AGENT,
              ),
            // 1.0.24: the served title is the picked episode's real
            // title, so the player and the repository can verify
            // what was actually served instead of trusting the
            // request.
            matchedTitle = best.title,
            // 1.0.58 (Amin): Oppai is streaming-only — no download
            // URL. (The download button is gated in
            // DetailsViewModel.isDownloadable, which refuses
            // OPPAISTREAM outright; the null here only keeps the
            // link itself from being handed to the downloader.)
            downloadUrl = null,
            subtitleUrl = episodeLinks.subtitleUrl,
            audioLanguage = null,
          ),
        )
      NetworkResult.Success(
        ResolvedStreamsResult(
          links = streamLinks,
          activeSource = StreamingSource.OPPAISTREAM,
          attemptedSources =
            buildList {
              if (StreamingSource.HANIME !in excludedSources) {
                add(StreamingSource.HANIME)
              }
              if (StreamingSource.WATCHHENTAI !in excludedSources) {
                add(StreamingSource.WATCHHENTAI)
              }
              if (StreamingSource.HENTAIMAMA !in excludedSources) {
                add(StreamingSource.HENTAIMAMA)
              }
              if (StreamingSource.HSTREAM !in excludedSources) {
                add(StreamingSource.HSTREAM)
              }
              if (StreamingSource.HENTAIGASM !in excludedSources) {
                add(StreamingSource.HENTAIGASM)
              }
              if (StreamingSource.HENTAIPLAY !in excludedSources) {
                add(StreamingSource.HENTAIPLAY)
              }
              add(StreamingSource.OPPAISTREAM)
            },
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  /**
   * 1.0.22: liveness-probes every handshake link concurrently (one probe
   * round, not one per link, so the added latency stays ~one probe).
   * Keeps only the links the host actually answers. A probe
   * infrastructure failure (not a per-link "dead" answer) keeps all
   * links — the player's own quality/source fallbacks then decide,
   * exactly as before this change.
   */
  private suspend fun probeLinksAlive(links: List<StreamLink>): List<StreamLink> {
    return try {
      coroutineScope {
        links.map { link -> async { link to hanime.probeStreamUrl(link.url) } }
          .awaitAll()
          .filter { it.second }
          .map { it.first }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      links
    }
  }

  private suspend fun findItem(rawId: Int): HanimeItem? {
    return try {
      // fix212: same SWR trigger as catalogItems — details must
      // not read an arbitrarily old memory catalog in silence.
      when (val result = hanime.fetchCatalog()) {
        is NetworkResult.Success -> result.data.firstOrNull { it.id == rawId }
        is NetworkResult.Error -> null
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      null
    }
  }

  private fun HanimeItem.toAnime(): Anime {
    val domainId = SourceIds.hanimeDomainId(id)
    return Anime(
      id = domainId,
      romajiTitle = name,
      displayTitle = name,
      synonyms = listOf(slug),
      description = description.takeIf { it.isNotBlank() },
      episodesCount = 1,
      // 1.0.71: all genres — the details «ژانرها» trigger
      // expands the full list; the old 6-tag cap is gone.
      genres = tags.distinct(),
      countryOfOrigin = null,
      // 1.0.38: `cover_url` is the dedicated 268x394 portrait key art;
      // `poster_url` is a 16:9 scene frame — cover first, poster fallback.
      coverImageUrl = coverUrl.ifBlank { posterUrl }.takeIf { it.isNotBlank() },
      episodes =
        listOf(
          Episode(
            animeId = domainId,
            episodeNumber = parseEpisodeNumber(slug),
            // Same as Animex: no per-episode title is known, so the title
            // stays blank and the UI shows the episode number instead.
            title = "",
          ),
        ),
    )
  }

  private fun parseEpisodeNumber(slug: String): Int =
    Regex("-(\\d+)$").find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()
      ?: 1

  private companion object {
    // 1.0.26: no search cap — the full matched list is returned and
    // the UI pages over it locally. The match threshold is the same
    // 0.80 the streaming matchers use (see TitleNormalizer).
    const val ADULT_SEARCH_MATCH_THRESHOLD = 0.80
    // 1.0.59: per-source cap for the fallback half of hentai search
    // (same 20 s as the sex-video SOURCE_TIMEOUT_MS) — a slow source
    // contributes nothing instead of stalling the search.
    const val ADULT_SEARCH_SOURCE_TIMEOUT_MS = 20_000L
    // 1.0.59: how many series per series-source get their episode
    // lists fetched during a fallback search (best by score first).
    const val MAX_FALLBACK_SERIES = 10
    // 1.0.59: fallback registry persistence (same shape as the
    // sex-video registry).
    const val FALLBACK_REGISTRY_FILE = "hentai_fallback_registry.json"
    const val FALLBACK_REGISTRY_MAX_ITEMS = 2000
  }
}
