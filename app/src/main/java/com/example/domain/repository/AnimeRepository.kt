package com.example.domain.repository

import com.example.data.remote.adult.SexVideoFeedKind
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamingSource
import com.example.domain.model.Anime
import com.example.domain.model.PagedAnimeResult

interface AnimeRepository {

  /**
   * 1.0.10: the six home sections — the PRIMARY home call, built entirely
   * from the streaming sources (Animex; see DESIGN.md §2). Mapping, all
   * Animex:
   * - trending = home.popular_week; latest = home.latest_episodes;
   * - topRated = items?sort=rating, page 1;
   * - weekly = schedule flattened (day order as returned, deduped by id);
   * - airing = items?airing=airing, page 1;
   * - completed = items?airing=ended, page 1.
   *
   * [featured] is not a section: it carries the home `featured` list so
   * the Home hero can use its first item (the six lists above do not
   * include it). A section that fails comes back as an empty list — the
   * whole call fails only when ALL sections fail.
   */
  data class SourceHomeFeeds(
    val trending: List<Anime>,
    val latest: List<Anime>,
    val topRated: List<Anime>,
    val weekly: List<Anime>,
    val airing: List<Anime>,
    val completed: List<Anime>,
    val featured: List<Anime> = emptyList(),
  )

  /**
   * 1.0.17: the adults home feeds — manual-only, loaded only after the
   * password gate (see HomeViewModel). Two lists from the adult
   * resolver; never merged into [SourceHomeFeeds] and never
   * auto-loaded by [getSourceHomeFeeds].
   */
  data class AdultHomeFeeds(
    val trending: List<Anime> = emptyList(),
    val newest: List<Anime> = emptyList(),
    // 1.0.35: sex-video rows (Pornhub -> RedTube -> Eporner ->
    // HQPorner -> FreePornVideos -> XVideos -> XNXX -> xHamster,
    // merged). Empty when the sex-video sources are all down — the
    // section simply hides those rows.
    val sexVideoTrending: List<Anime> = emptyList(),
    val sexVideoNewest: List<Anime> = emptyList(),
    // fix235: top-rated sex-video row — same sources merged by
    // rating. Empty when that feed returns nothing — the row
    // hides like the others.
    val sexVideoTopRated: List<Anime> = emptyList(),
    // 1.0.40: "full video 18+" row — FreePornVideos ONLY, its latest
    // feed filtered to the site's own "Full Video" cards. Empty when
    // that feed returns nothing — the row hides like the others.
    val sexVideoFullVideo: List<Anime> = emptyList(),
    // 1.0.42: "Brazzers" studio row — FreePornVideos ONLY, its
    // /networks/brazzers-com/ feed. Empty when that feed returns
    // nothing — the row hides like the others.
    val sexVideoBrazzers: List<Anime> = emptyList(),
    // 1.0.43: which side failed (a slow proxy times one side out
    // while the other loads). The UI shows an honest retry state
    // for the failed side instead of silently hiding its rows.
    // Both true never reaches the UI (both failing is an Error).
    val hanimeFailed: Boolean = false,
    val sexVideoFailed: Boolean = false,
    // 1.0.83: animation row (all animation sources merged,
    // newest first) + its own partial-failure flag.
    val animation: List<Anime> = emptyList(),
    val animationFailed: Boolean = false,
    // fix234: separate newest-animation row (dated
    // proven-fresh sources only, globally date-sorted);
    // [animation] stays the all-source diversity row.
    val animationNewest: List<Anime> = emptyList(),
  )

  /**
   * 1.0.23: adults search — client-side search over the live Hanime
   * catalog (name query + genre filter, AND). See
   * [com.example.data.remote.adult.AdultResolver.searchCatalog]:
   * results are real catalog titles only, genre counts cover the
   * whole catalog, and nothing is invented. Manual-only: called only
   * after the password gate unlocks the section.
   *
   * 1.0.59: this stays Hanime-only. The fallback half of the search
   * is [searchHentaiFallbacks], called separately after these rows
   * are shown.
   */
  suspend fun searchAdultCatalog(
    query: String,
    genres: Set<String>,
    // fix199 work8: picked Hanime brands (the hentai channel
    // group); empty = no brand restriction.
    brands: Set<String> = emptySet(),
    // fix203: picked Oppai studios, unioned with brand rows.
    studios: Set<String> = emptySet(),
    // fix212: manual refresh bypasses the Hanime catalog cache
    // (throttled in the client, so repeats stay cheap).
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.AdultSearchOutcome>

  /**
   * 1.0.59: the fallback half of hentai search — episodes from the
   * six fallback sources (WatchHentai -> HentaiMama -> HStream ->
   * Hentaigasm -> HentaiPlay -> Oppai) that [searchAdultCatalog] did
   * not already return in [hanimeResults]. One row per episode, in
   * chain order, each with a minted fallback id and a registry entry
   * (see [com.example.data.remote.adult.AdultResolver.searchFallbackRows]).
   * Best-effort: a failed or timed-out source contributes nothing,
   * and a total failure is an empty list (never an error) — the
   * Hanime rows are already on screen. Call only with a non-blank
   * query and no genres (the caller enforces it; blank queries and
   * genre filters stay Hanime-only). Manual-only: called only after
   * the password gate unlocks the section.
   */
  suspend fun searchHentaiFallbacks(
    query: String,
    hanimeResults: List<com.example.domain.model.Anime>,
  ): List<com.example.domain.model.Anime>

  /**
   * 1.0.35: sex-video search — name query + genre filter + country
   * filter (AND) over the eight sex-video sources. Genres are the fixed
   * proven vocabulary ([SexVideoGenres.GENRES]); countries are the 18
   * proven nationality terms. Manual-only: called only after the
   * password gate unlocks the section.
   *
   * 1.0.40: [sources] restricts the search to the picked sources
   * (empty = all eight — the filter default).
   */
  suspend fun searchSexVideoCatalog(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    sources: Set<com.example.data.remote.adult.SexVideoSource> = emptySet(),
    // fix199 work8: picked channels restrict to their listings.
    channels: Set<com.example.data.remote.adult.AdultChannelOption> =
      emptySet(),
    // Staged loading: merged snapshot as each source lands.
    onPartial: ((List<Anime>) -> Unit)? = null,
    // Background title strengthening: batches of shown cards
    // whose weak title improved after the page returned.
    // Patch by id only — never append, never reorder.
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    // fix212: manual refresh/retry bypasses the page cache.
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoSearchOutcome>

  /**
   * 1.0.36: one further sex-video search page (page 2+). Same query
   * + genres + countries as [searchSexVideoCatalog]; the caller
   * pages on while [SexVideoSearchOutcome.hasMore] is true.
   *
   * 1.0.40: same [sources] restriction as [searchSexVideoCatalog].
   */
  suspend fun searchSexVideoCatalogPage(
    query: String,
    genres: Set<String>,
    countries: Set<String>,
    page: Int,
    sources: Set<com.example.data.remote.adult.SexVideoSource> = emptySet(),
    channels: Set<com.example.data.remote.adult.AdultChannelOption> =
      emptySet(),
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoSearchOutcome>

  /**
   * 1.0.36: one sex-video feed page for a «مشاهده همه» section
   * page — [kind] picks most-viewed, newest-first or (fix235)
   * top-rated. Page 1 is what the home rows show; later pages
   * keep coming while [SexVideoFeedPage.hasMore] is true.
   */
  suspend fun getSexVideoFeedPage(
    kind: SexVideoFeedKind,
    page: Int,
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>

  /**
   * 1.0.40: one "full video 18+" feed page for its «مشاهده همه»
   * section page — FreePornVideos ONLY, latest feed filtered to the
   * site's own "Full Video" cards. Pages endlessly like
   * [getSexVideoFeedPage].
   */
  suspend fun getSexVideoFullVideoFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>

  /**
   * 1.0.42: one "Brazzers" studio feed page for its «مشاهده همه»
   * section page — FreePornVideos ONLY, its /networks/brazzers-com/
   * feed. Pages endlessly like [getSexVideoFeedPage].
   */
  suspend fun getSexVideoBrazzersFeedPage(
    page: Int,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>

  /**
   * 1.0.83: one animation feed page for the Adults home row and
   * its «مشاهده همه» section page. Pages while hasMore is true.
   */
  suspend fun getAnimationFeedPage(
    page: Int,
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoFeedPage>

  /**
   * 1.0.83: animation search behind the hentai genre filter.
   * [selectedGenres] carries the synthetic animation/style keys
   * plus any ordinary genres, which stay required tags.
   */
  suspend fun searchAnimationCatalog(
    query: String,
    selected: List<com.example.data.remote.adult.AnimationVocabularyOption>,
    page: Int,
    channels: Set<com.example.data.remote.adult.AdultChannelOption> =
      emptySet(),
    onPartial: ((List<Anime>) -> Unit)? = null,
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
    forceRefresh: Boolean = false,
  ): NetworkResult<com.example.data.remote.adult.SexVideoSearchOutcome>

  /** Fixed popular Animation chips; no network. */
  fun popularAnimationVocabulary():
    List<com.example.data.remote.adult.AnimationVocabularyOption>

  /** Merged cached Animation vocabulary search. */
  suspend fun searchAnimationVocabulary(
    query: String,
  ): List<com.example.data.remote.adult.AnimationVocabularyOption>

  /** Live free-form Animation tag suggestions. */
  suspend fun suggestAnimationVocabulary(
    query: String,
  ): List<com.example.data.remote.adult.AnimationVocabularyOption>

  /** fix199 work8: sex-video channel vocabulary (cached). */
  suspend fun sexVideoChannelVocabulary():
    List<com.example.data.remote.adult.AdultChannelOption>

  /** fix199 work8: animation channel/creator vocabulary. */
  suspend fun animationChannelVocabulary():
    List<com.example.data.remote.adult.AdultChannelOption>

  /** fix203: live sex-video channel/model suggestions. */
  suspend fun suggestSexVideoChannels(
    query: String,
    onPart: ((
      List<com.example.data.remote.adult.AdultChannelOption>
    ) -> Unit)? = null,
  ): List<com.example.data.remote.adult.AdultChannelOption>

  /** fix203: live animation model/channel suggestions. */
  suspend fun suggestAnimationChannels(
    query: String,
    onPart: ((
      List<com.example.data.remote.adult.AdultChannelOption>
    ) -> Unit)? = null,
  ): List<com.example.data.remote.adult.AdultChannelOption>

  /** fix203: Oppai studio vocabulary (hentai channel group). */
  suspend fun hentaiStudioVocabulary():
    List<com.example.data.remote.adult.AdultChannelOption>

  /** 1.0.17: true when the adult sources answer from this network. */
  suspend fun probeAdultReachability(): Boolean

  /**
   * 1.0.17: the adults feeds (trending + newest). Manual-only: called
   * only after the password gate unlocks the section.
   */
  suspend fun getAdultFeeds(
    forceRefresh: Boolean = false,
    // 1.0.88: progressive home rows — called with a partial
    // snapshot each time one side (hentai / sex-video /
    // animation) lands, so the slowest side no longer holds
    // the whole section behind the spinner. Pending sides are
    // empty with their failed flag false.
    onPartial: ((AdultHomeFeeds) -> Unit)? = null,
    // Background title strengthening for the sex-video and
    // animation rows: patch shown cards by id only.
    onTitlesUpdated: ((List<Anime>) -> Unit)? = null,
  ): NetworkResult<AdultHomeFeeds>

  /**
   * 1.0.26: the FULL adults lists (trending + newest, whole catalog).
   * Manual-only: called only after the password gate unlocks the
   * section.
   */
  suspend fun getAdultSectionFeeds(
    forceRefresh: Boolean = false,
  ): NetworkResult<AdultHomeFeeds>

  /**
   * 1.0.10: browse on Animex `/items` (AniList is gone). [sort] mapping:
   * SCORE_DESC / POPULARITY_DESC -> `sort=rating` (Animex has no
   * popularity sort — rating is the closest server sort);
   * START_DATE_DESC / TRENDING_DESC -> `sort=latest` (Animex has no
   * trending sort — latest is the closest server sort). [status]
   * RELEASING -> `airing=airing`, FINISHED -> `airing=ended`. [genre]
   * (first of [genres]/[genre], Persian) -> `genre=`; [seasonYear] ->
   * `year=`. [format], [season] and [genreNotIn] have NO source
   * equivalent — they are ignored server-side (and the Browse UI hides
   * the format + season filter chips rather than faking them). Pagination
   * comes from the server's `meta.total_pages`.
   */
  suspend fun browseAnime(
    sort: List<String> = listOf("POPULARITY_DESC"),
    status: String? = null,
    format: String? = null,
    seasonYear: Int? = null,
    season: String? = null,
    genre: String? = null,
    genres: List<String>? = null,
    genreNotIn: List<String>? = null,
    page: Int = 1,
    forceRefresh: Boolean = false,
  ): NetworkResult<PagedAnimeResult>

  /**
   * fix228: country-filter page when the Animex WP country
   * endpoint already errored (the caller tries Animex first, so
   * the healthy path never reaches this). [countries] are the
   * selected Persian country names; ANY-of normally, NONE-of when
   * [countryExclude]. The default keeps the old behaviour for any
   * other implementation: a plain browse without the country rule.
   */
  suspend fun browseCountryFallback(
    countries: List<String>,
    countryExclude: Boolean,
    genres: List<String>,
    status: String?,
    seasonYear: Int?,
    page: Int,
  ): NetworkResult<PagedAnimeResult> =
    browseAnime(
      status = status,
      seasonYear = seasonYear,
      genres = genres,
      page = page,
    )

  /**
   * 1.0.10: parallel Filmjoo + Animex + Bolbol Jan search, merged into ONE
   * list (dedupe by normalized title, canonical entry priority Filmjoo >
   * Animex > Bolbol, losers' titles join synonyms). Every hit is a real
   * [Anime] with its source id (see
   * [com.example.data.remote.streaming.SourceIds]) — no AniList resolve.
   * Persian queries go straight to the sources (they carry Persian titles
   * natively). Page > 1 repeats the same merge (dedupe within the page
   * only). fix215: [genres] (merged with the single [genre]) is a hard
   * AND — genre-less hits are enriched from Animex details first and a
   * hit whose genres stay unknown is dropped. [seasonYear] applies to
   * Animex hits; [format]/[status]/[sort] have no source field and are
   * ignored.
   */
  suspend fun searchAnime(
    query: String,
    genre: String? = null,
    genres: List<String>? = null,
    format: String? = null,
    status: String? = null,
    seasonYear: Int? = null,
    sort: List<String>? = null,
    page: Int = 1,
    forceRefresh: Boolean = false,
  ): NetworkResult<PagedAnimeResult>

  /**
   * 1.0.10: details dispatched on the id's source (see
   * [com.example.data.remote.streaming.SourceIds.kindOf]):
   * - FILMJOO: metadata from a fresh Filmjoo search hit + real episodes
   *   from the episodes API (seasons probed 1..N, cap 10).
   * - ANIMEX: `fetchItemDetails` + real episodes from `download_groups`
   *   (1..aired when the groups are absent); trailer/characters from
   *   `/extras` when present (best-effort).
   * - BOLBOL_JAN: `fetchPostDetails` (title/thumb/year/imdb/genres +
   *   episode list parsed from post-page links).
   * - LEGACY_ANILIST (id > 0, e.g. an old watchlist row): the title is
   *   looked up from the watchlist row / title mappings and source-
   *   searched; the matched source Anime (its negative id) is returned.
   *   No title found -> Error NotFound. Nothing is invented.
   * - Unknown negative id -> Error NotFound.
   *
   * [forceRefresh] is accepted for signature compatibility; details are
   * fetched fresh on every call (no per-item cache in the repository).
   */
  suspend fun getAnimeDetails(
    animeId: Int,
    forceRefresh: Boolean = false,
    // fix230: the clicked card's title. On a normal-source
    // error the rescue tries it BEFORE the saved (DB) titles;
    // a fresh card has no saved row. Null = no seed known.
    seedTitle: String? = null,
    // fix252: the card's alternate titles. They join the
    // identity-proof title set (and the rescue/legacy queries
    // after the seed + saved titles), so a card whose display
    // title alone proves nothing can still be rescued by its
    // English/romaji/native/synonym titles.
    seedTitles: List<String> = emptyList(),
  ): NetworkResult<Anime>

  /**
   * 1.0.48: details-page-only poster borrow for sex videos. When a
   * sex-video details page opened with no poster (coverImageUrl
   * null), the details screen asks the other sources for the same
   * title and shows the first valid thumb found. Returns the
   * borrowed thumb URL, or null when nothing usable was found (or
   * the id is not a sex video). Never delays details: the screen
   * emits details first and calls this afterwards. Identity proof
   * (same title, duplicate score >= 0.80) and the bounds (one
   * lookup, first page only, other sources only) live in the
   * sex-video resolver's borrowPoster.
   */
  // fix230: despite the historical name this now dispatches
  // by kind for EVERY section: sex-video keeps its resolver
  // path, hentai/animation heal through the adult resolver,
  // and a normal title borrows sequentially from the next
  // normal source. [seedTitle]/[seedYear] are the details
  // card's known title/year (identity proof); both optional.
  // Called only after a real poster failure.
  suspend fun borrowSexVideoPoster(
    animeId: Int,
    seedTitle: String? = null,
    seedYear: Int? = null,
    // fix252: alternate known titles for the identity proof.
    seedTitles: List<String> = emptyList(),
  ): String?

  /**
   * fix209 workB: details enrich for a sex video whose card is
   * incomplete (description/tags/uploader/date/trailer/
   * premium from its own page). Called after details emitted,
   * never delays them; null when nothing new was learned.
   * Default keeps other implementations compiling.
   */
  suspend fun enrichSexVideoDetails(animeId: Int): Anime? = null

  /**
   * fix212: background episode union for a NORMAL anime
   * (Filmjoo/Animex/Bolbol id). The details page shows its own
   * source's episodes immediately; this then asks the OTHER
   * normal sources for the same title (strict identity match)
   * and returns the anime with the union of episodes, so a
   * newest episode only one source has still appears. Null
   * when nothing was added (or the id is not a normal anime) —
   * the caller then leaves the page untouched. Never delays
   * details; playback resolve already races every source.
   * Default keeps other implementations compiling.
   */
  suspend fun enrichNormalEpisodes(
    anime: Anime,
    // fix213: progressive union — invoked with a growing
    // snapshot as each source answers (AniVault can take far
    // longer than the others and must not hold their rows
    // hostage). The return value is the final snapshot, or
    // null when nothing was added at all.
    onPartial: ((Anime) -> Unit)? = null,
  ): Anime? = null

  /**
   * fix232: the manual «آپدیت» button on every details page.
   * Re-asks EVERY source of the title's section, in section
   * order, bypassing the enrich/catalog/once-per-session
   * guards and caches, and unions whatever episodes/info
   * they prove into the page — nothing already shown is
   * removed. [onProgress] fires before each source leg;
   * the UI must never name the source being checked
   * (fix233: source names stay hidden). [onPartial] fires
   * with a growing snapshot as each leg lands. The
   * outcome's anime is the merged snapshot (null when no
   * leg produced one). Default keeps other
   * implementations compiling (nothing merged, failed).
   */
  suspend fun refreshDetails(
    anime: Anime,
    onProgress: ((DetailsRefreshSource) -> Unit)? = null,
    onPartial: ((Anime) -> Unit)? = null,
  ): DetailsRefreshOutcome = DetailsRefreshOutcome(null, false)

  /**
   * 1.0.49 (Fix 1): current thumbs for the given sex-video domain
   * ids, read from the registry (borrowed thumbs included) — no
   * network, no refetch. The home/section lists re-map their
   * already-loaded items from this when the user returns from a
   * details page where a poster was borrowed.
   */
  suspend fun getSexVideoThumbs(domainIds: Collection<Int>): Map<Int, String>

  /**
   * Current registry cards for the given adult domain ids
   * (animation, sex-video and hentai-fallback ids), read straight
   * from the registries — no network, no refetch. A details load
   * enriches the registry entry (full title/profile for
   * animation, borrowed poster for sex-video); the home, section
   * and adult-search lists re-map their already-loaded items from
   * this when the user returns from details, so the card shows
   * the loaded title/poster instead of the stale list copy.
   * Unknown ids are simply absent from the map.
   */
  suspend fun getAdultRegistryCards(domainIds: Collection<Int>): Map<Int, Anime>

  /**
   * 1.0.52: the proven-dead sex-video ids among [domainIds], read from
   * the 1.0.51 dead set — no network, no refetch. The home/section
   * lists re-filter their already-loaded items against this when the
   * user returns from a details page where a video was proven dead,
   * so it vanishes without waiting for the next feed refresh.
   */
  suspend fun getDeadSexVideoIds(domainIds: Collection<Int>): Set<Int>

  /**
   * 1.0.29: "مرتبط‌ها" — sequels, movies and spin-offs of one title,
   * from the same multi-source search that backs [searchAnime]
   * (Filmjoo + Animex + Bolbol Jan) over the CLEANED base title, on a
   * dedicated non-deduping path (the search merge would collapse
   * season variants into one entry). Every item is a real [Anime]
   * with its source id — tapping one opens its own details page.
   * The title itself is excluded; at most 10 items come back,
   * sequel seasons first. An empty list means "no related titles
   * found" (the UI hides the section) — never an error, and nothing
   * is invented. Adult (Hanime) ids always return an empty list: the
   * adult catalog has no franchise search. A details error is
   * returned as-is (the base title is unknown); a search failure on
   * every query is SourceUnavailable.
   */
  suspend fun getRelatedAnime(animeId: Int): NetworkResult<List<Anime>>

  /**
   * 1.0.34: "similar" suggestions for the details page's second tab —
   * anime roughly the same genre/style as the given title (most shared
   * genres first), NOT franchise relatives (those are [getRelatedAnime]).
   * Candidates come from the Animex genre browse; the base genres come
   * from the details when the source reported them, otherwise they are
   * resolved through Animex (search + identity match + item details).
   * The title itself and anything already in Related are excluded; at
   * most 10 items come back. An empty list means "no similar titles
   * found" (the UI shows an honest empty state) — never an error, and
   * nothing is invented. Adult (Hanime) ids always return an empty
   * list, like Related. A details error is returned as-is (the base
   * title is unknown).
   */
  suspend fun getSimilarAnime(animeId: Int): NetworkResult<List<Anime>>

  /**
   * 1.0.10: the primary home call (see [SourceHomeFeeds]). The last
   * successful result is cached in memory for 5 minutes; [forceRefresh]
   * bypasses the cache. Any section failing comes back as an empty list
   * (per-section retry in the UI); the whole call fails only if ALL
   * sections fail. Never throws: any failure is a [NetworkResult.Error].
   */
  suspend fun getSourceHomeFeeds(
    forceRefresh: Boolean = false,
    // 1.0.88: progressive home rows — a partial snapshot each
    // time one of the five section fetches lands, so the
    // slowest section no longer gates the whole home screen.
    // Pending sections are empty lists.
    onPartial: ((SourceHomeFeeds) -> Unit)? = null,
  ): NetworkResult<SourceHomeFeeds>

  /**
   * Resolves playable (Persian-subtitled) links for one episode.
   *
   * 1.0.2: dub removed — [audioType] is accepted only so existing callers
   * keep compiling and is ignored: the resolver always returns
   * [StreamAudioType.PERSIAN_SUB] links. The UI round should drop the
   * parameter (and the dub/sub choice dialog) and call this with no audio
   * argument; until then callers may pass anything, including the
   * deprecated PERSIAN_DUB, and still get sub links back.
   *
   * 1.0.10: [excludedSources] skips those sources during the probe
   * (player source-level fallback: after the buffering watchdog exhausts
   * a source's quality fallbacks, the same episode is re-resolved with
   * that source excluded). `attemptedSources` in the result still lists
   * all enabled sources, not the excluded ones.
   */
  suspend fun resolveEpisodeStreams(
    anime: Anime,
    episodeNumber: Int,
    audioType: StreamAudioType,
    // 1-based position of this anime among its season chain (source
    // relations), when the caller knows it — sources with per-season
    // catalogues (Bolbol Jan) filter on it. Null means "unknown".
    seasonNumber: Int? = null,
    /**
     * 1.0.11: preferred audio language (BCP 47, "ja" / "en"). Links
     * whose audio language matches it are ordered first; unknown
     * language links keep their order and are never dropped.
     */
    preferredAudioLanguage: String? = null,
    excludedSources: Set<StreamingSource> = emptySet(),
  ): NetworkResult<ResolvedStreamsResult>

  /**
   * Stores a "broken link" report for an episode that would not play:
   * a row in the local `broken_link_reports` table, plus a queued
   * delivery to Amin on Telegram through the subscription Worker
   * (ReportSender; no bot token in the app). [sourceName] is internal
   * only and must never be shown in the UI (source names are not named
   * in the app) — it is sent only inside Amin's own report message.
   * Callers (player / details) pass the source that was active when
   * playback failed, or null when unknown.
   */
  suspend fun reportBrokenLink(
    animeId: Int,
    animeTitle: String,
    seasonNumber: Int?,
    episodeNumber: Int,
    sourceName: String?,
    streamUrl: String?,
  )
}

/** fix232: one leg of a manual details refresh, in section order. */
enum class DetailsRefreshSource {
  FILMJOO,
  ANIMEX,
  BOLBOL,
  ANIVAULT,
  HANIME,
  HENTAI_SOURCES,
  SEXVIDEO_SOURCES,
  ANIMATION_SOURCES,
}

/**
 * fix232/fix233: merged snapshot (if any), whether every
 * leg answered ([complete]), and whether at least one leg
 * answered at all ([anyAnswered]). The UI says «error»
 * only when nothing answered; some legs sleeping while
 * the shown list is already current is «no update
 * needed», never an error (Black Clover, 2026-12-13).
 */
data class DetailsRefreshOutcome(
  val anime: Anime?,
  val complete: Boolean,
  val anyAnswered: Boolean = complete,
)
