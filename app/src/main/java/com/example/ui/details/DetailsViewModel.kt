package com.example.ui.details

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.pickNearestQualityIndex
import com.example.domain.model.Anime
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.DownloadItem
import com.example.domain.model.Episode
import com.example.domain.model.RelatedAnime
import com.example.domain.model.TitleMapping
import com.example.domain.model.WatchlistStatus
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.DetailsRefreshSource
import com.example.domain.repository.DownloadRepository
import com.example.domain.repository.EpisodeProgress
import com.example.domain.repository.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.example.domain.model.repairStoredPosterUrl

class DetailsViewModel(
  private val initialAnimeId: Int,
  private val animeRepository: AnimeRepository,
  private val libraryRepository: LibraryRepository,
  private val downloadRepository: DownloadRepository? = null,
  // fix229: the clicked card's known title/poster, shown at
  // once so a slow/dead source never means a blank title.
  private val seedTitle: String? = null,
  private val seedPosterUrl: String? = null,
  // fix252: the card's alternate posters/titles, carried
  // through the tap instead of dropped: alternates join the
  // poster fallback chain, and alternate titles join the
  // identity proof (synonyms / seed titles) everywhere the
  // details page re-asks a source who this title is.
  private val seedPosterAlternates: List<String> = emptyList(),
  private val seedTitleAlternates: List<String> = emptyList(),
) : ViewModel() {

  private fun seedState(): DetailsUiState {
    val title =
      seedTitle?.takeIf { it.isNotBlank() }
        ?: seedTitleAlternates.firstOrNull { it.isNotBlank() }
        ?: return DetailsUiState.Loading
    return DetailsUiState.Success(
      anime =
        Anime(
          id = initialAnimeId,
          romajiTitle = title,
          displayTitle = title,
          synonyms =
            seedTitleAlternates
              .map { it.trim() }
              .filter { it.isNotEmpty() && it != title }
              .distinct(),
          coverImageUrl = repairStoredPosterUrl(seedPosterUrl),
          bannerImageUrl = repairStoredPosterUrl(seedPosterUrl),
          posterAlternates =
            seedPosterAlternates
              .mapNotNull { repairStoredPosterUrl(it) }
              .filter { it != repairStoredPosterUrl(seedPosterUrl) }
              .distinct(),
        ),
      selectedSeasonAnimeId = initialAnimeId,
      // fix254: the seed card is a loading page, not real
      // details — say so until the first load settles.
      isAutoRescuing = true,
    )
  }

  private val _uiState = MutableStateFlow<DetailsUiState>(seedState())
  val uiState: StateFlow<DetailsUiState> = _uiState.asStateFlow()

  private val _streamResolutionState =
    MutableStateFlow<StreamResolutionState>(StreamResolutionState.Idle)
  val streamResolutionState: StateFlow<StreamResolutionState> =
    _streamResolutionState.asStateFlow()

  private val _downloadFeedback = MutableSharedFlow<DownloadFeedbackEvent>()
  val downloadFeedback: SharedFlow<DownloadFeedbackEvent> = _downloadFeedback.asSharedFlow()

  // 1.0.2: true = the broken-link report was stored, false = storing failed.
  private val _reportFeedback = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
  val reportFeedback: SharedFlow<Boolean> = _reportFeedback.asSharedFlow()

  // M-P10: emits the authoritative result of a watchlist toggle (true = now in
  // the watchlist) so the UI toasts only what really happened.
  private val _watchlistToggled = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
  val watchlistToggled: SharedFlow<Boolean> = _watchlistToggled.asSharedFlow()

  // 1.0.5: emits the status a watchlist row was just set to, so the UI
  // toasts only what the repository really stored.
  private val _watchlistStatusChanged = MutableSharedFlow<WatchlistStatus>(extraBufferCapacity = 1)
  val watchlistStatusChanged: SharedFlow<WatchlistStatus> = _watchlistStatusChanged.asSharedFlow()

  private var activeAnimeId: Int = initialAnimeId
  private var cachedSeasonTabs: List<SeasonTabOption> = emptyList()
  private var detailsJob: Job? = null
  private var borrowPosterJob: Job? = null
  private var enrichDetailsJob: Job? = null
  private var enrichEpisodesJob: Job? = null

  // fix232: manual «آپدیت» state — spinner + the source
  // leg being checked, and one result event per run.
  private val _refreshState =
    MutableStateFlow(DetailsRefreshUiState())
  val refreshState: StateFlow<DetailsRefreshUiState> =
    _refreshState.asStateFlow()
  private val _refreshResult =
    MutableSharedFlow<DetailsRefreshResult>(extraBufferCapacity = 1)
  val refreshResult: SharedFlow<DetailsRefreshResult> =
    _refreshResult.asSharedFlow()
  private var refreshJob: Job? = null
  // fix253: automatic first-entry rescue (see
  // maybeAutoRescueDetails) — one run per opened title,
  // cancelled by a fresh load or the manual «آپدیت».
  private var autoRescueJob: Job? = null
  private var autoRescuedForId: Int? = null
  // fix213: related/similar load in the background now.
  private var relatedSimilarJob: Job? = null
  private var libraryObserverJob: Job? = null
  private var resolveStreamJob: Job? = null

  // Last resolved episode's source/stream, kept only so a broken-link report
  // can carry them internally (never shown in the UI). Null when unknown.
  private var lastResolvedSourceName: String? = null
  private var lastResolvedStreamUrl: String? = null
  private var lastResolvedEpisodeNumber: Int? = null
  private var lastResolvedAnimeId: Int? = null
  private var lastResolvedSeasonNumber: Int? = null

  init {
    loadAnimeDetails(animeId = initialAnimeId, forceRefresh = false)
  }

  fun loadAnimeDetails(animeId: Int = activeAnimeId, forceRefresh: Boolean = false) {
    activeAnimeId = animeId
    detailsJob?.cancel()
    borrowPosterJob?.cancel()
    enrichEpisodesJob?.cancel()
    refreshJob?.cancel()
    autoRescueJob?.cancel()
    autoRescuedForId = null
    _refreshState.value = DetailsRefreshUiState()
    relatedSimilarJob?.cancel()
    detailsJob =
      viewModelScope.launch {
        if (_uiState.value !is DetailsUiState.Success) {
          _uiState.value = seedState()
        }

        // 1.0.30: a throw from the details load used to kill this
        // coroutine and crash the app — normal and adult titles alike,
        // both go through this same load (the related load below was
        // guarded the same way). A throw now shows the generic error
        // state instead; the crash itself is still recorded by
        // CrashLogger, so the exact cause is no longer lost.
        val result =
          try {
            animeRepository.getAnimeDetails(
              animeId,
              forceRefresh = forceRefresh,
              // fix230: seed title rescues a fresh card whose
              // source died (before any saved DB title). Only
              // for the initially opened id — a season switch
              // is a different title.
              seedTitle =
                seedTitle.takeIf { animeId == initialAnimeId },
              // fix252: alternate card titles prove identity
              // in the rescue/legacy search too, not only the
              // one display title.
              seedTitles =
                if (animeId == initialAnimeId) {
                  seedTitleAlternates
                } else {
                  emptyList()
                },
            )
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val seed =
              (_uiState.value as? DetailsUiState.Success)?.anime
            if (seed == null) {
              _uiState.value =
                DetailsUiState.Error(
                  NetworkFailure.Unknown(t).persianMessage
                )
            } else {
              // fix253: a thrown first load with only the seed
              // card on screen heals itself exactly like the
              // manual «آپدیت» — no tap needed.
              maybeAutoRescueDetails(animeId, seed)
            }
            return@launch
          }

        when (result) {
          is NetworkResult.Error -> {
            // fix229: with a seed card on screen a source error
            // keeps the known title/poster instead of a blank
            // error page.
            val seed =
              (_uiState.value as? DetailsUiState.Success)?.anime
            if (seed == null) {
              _uiState.value =
                DetailsUiState.Error(result.failure.persianMessage)
            } else {
              // fix253: seed-only first entry runs the same
              // forced rescue the «آپدیت» button runs, on its
              // own — Amin's animation title only healed
              // after he tapped update; now entry heals it.
              maybeAutoRescueDetails(animeId, seed)
            }
          }
          is NetworkResult.Success -> {
            // 1.0.29: unaired ("به‌زودی") episodes STAY in the list —
            // airing titles list upcoming episodes as disabled rows
            // (DetailsEpisodeCard renders them non-tappable, with the
            // "به‌زودی" label). The 1.0.3 filter that dropped them here
            // is gone; auto-play safety moved to the player intent
            // (DetailsScreen builds episodeNumbers/episodeTitles from
            // AIRED episodes only), so auto-play-next can still never
            // land on an unaired one.
            // fix213: emit the details NOW. Related/similar used
            // to be awaited before this emission, so a slow
            // franchise search delayed both the page itself and
            // the background episode union (maybeEnrichEpisodes)
            // — the newest-episode row arrived late or, if the
            // user left meanwhile, never. They load in the
            // background below and update the page in place.
            // fix230: the seed poster stays candidate #2
            // (right after the details cover): if the details
            // poster host is dead, the card poster the user
            // just saw is tried before any other alternate.
            // fix252: the card's alternate posters follow it,
            // and its alternate titles merge into synonyms so
            // enrich/borrow/refresh identity checks see every
            // title the card already proved.
            val anime =
              result.data.copy(
                synonyms =
                  (
                    result.data.synonyms +
                      if (animeId == initialAnimeId) {
                        seedTitleAlternates
                      } else {
                        emptyList()
                      }
                    )
                    .map { it.trim() }
                    .filter {
                      it.isNotEmpty() &&
                        it != result.data.displayTitle
                    }
                    .distinct(),
                posterAlternates =
                  (
                    listOfNotNull(
                      repairStoredPosterUrl(seedPosterUrl)
                        .takeIf { animeId == initialAnimeId }
                    ) +
                      (
                        if (animeId == initialAnimeId) {
                          seedPosterAlternates.mapNotNull {
                            repairStoredPosterUrl(it)
                          }
                        } else {
                          emptyList()
                        }
                        ) +
                      result.data.posterAlternates
                    )
                    .filter { it != result.data.coverImageUrl }
                    .distinct(),
              )
            cachedSeasonTabs = buildSeasonTabs(anime)
            val availableSeasons =
              anime.episodes.mapNotNull { it.seasonNumber }.distinct().sorted()
            _uiState.value =
              DetailsUiState.Success(
                anime = anime,
                seasonTabs = cachedSeasonTabs,
                selectedSeasonAnimeId = anime.id,
                currentSeasonNumber = currentSeasonNumber(),
                selectedSeasonNumber = availableSeasons.firstOrNull(),
                availableSeasons = availableSeasons,
                similarAnime = emptyList(),
                isAutoRescuing = anime.isHollowDetails(),
              )
            observeLibraryForAnime(anime.id)
            maybeBorrowPoster(anime)
            maybeEnrichDetails(anime)
            maybeEnrichEpisodes(anime)
            maybeLoadRelatedSimilar(anime)
            // fix253: a hollow success (no episodes, or fewer
            // than the card promised in an adult section)
            // gets the update-button rescue automatically;
            // a healthy page pays nothing extra. A missing
            // synopsis alone never triggers it — that is the
            // source's data, not a broken page.
            if (anime.isHollowDetails()) {
              maybeAutoRescueDetails(animeId, anime)
            }
          }
        }
      }
  }

  // 1.0.48/fix230: details-page-only poster borrow, now for
  // every kind. The details already emitted above — this never
  // delays them. On a real poster failure (missing cover, or
  // the hero reporting every candidate dead) ask the next
  // source for the same title (identity-proven, see the
  // repository) and update this screen's anime in place — the
  // hero and the episode row pick the new URL up on the next
  // recomposition. A stale result (another anime opened
  // meanwhile) is dropped by the id guard, and leaving the
  // screen cancels the job via viewModelScope.
  // fix230: one borrow attempt per (anime, dead-cover) pair,
  // so a borrowed poster that also fails cannot loop.
  private var borrowAttemptedFor: Pair<Int, String?>? = null

  /**
   * fix230: the hero reported every poster candidate dead —
   * borrow from the next source even though a (dead) cover
   * URL exists. Wired from DetailsHeroHeader via the screen.
   */
  fun onHeroPosterFailed() {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    maybeBorrowPoster(current.anime, force = true)
  }

  private fun maybeBorrowPoster(anime: Anime, force: Boolean = false) {
    // fix230: every kind borrows now (the repository dispatches
    // by kind), and only on a real failure: a missing cover,
    // or the hero's all-candidates-dead signal ([force]).
    if (!force && !anime.coverImageUrl.isNullOrBlank()) return
    val attemptKey = anime.id to anime.coverImageUrl
    if (borrowAttemptedFor == attemptKey) return
    borrowAttemptedFor = attemptKey
    borrowPosterJob?.cancel()
    borrowPosterJob =
      viewModelScope.launch {
        val borrowed =
          try {
            animeRepository.borrowSexVideoPoster(
              anime.id,
              seedTitle = anime.displayTitle
                .takeIf { it.isNotBlank() } ?: seedTitle,
              seedYear = anime.seasonYear,
              // fix252: every known title (details candidates
              // + card alternates) may prove the borrow hit.
              seedTitles =
                anime.titleCandidates + seedTitleAlternates,
            )
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
          } ?: return@launch
        val repaired = repairStoredPosterUrl(borrowed) ?: return@launch
        _uiState.update { current ->
          if (current is DetailsUiState.Success && current.anime.id == anime.id) {
            current.copy(
              anime =
                current.anime.copy(
                  coverImageUrl = repaired,
                  // The dead candidates stay as later fallbacks.
                  posterAlternates =
                    (
                      listOfNotNull(current.anime.coverImageUrl) +
                        current.anime.posterAlternates
                      )
                      .filter { it != repaired }
                      .distinct(),
                  episodes =
                    current.anime.episodes.map { episode ->
                      episode.copy(thumbnailUrl = episode.thumbnailUrl ?: repaired)
                    },
                ),
            )
          } else {
            current
          }
        }
      }
  }

  // fix209 workB: details enrich (description/tags/uploader/
  // date/trailer/premium) for an incomplete sex-video card.
  // Details already emitted above — this never delays them,
  // exactly like maybeBorrowPoster. A stale result (another
  // anime opened meanwhile) is dropped by the id guard.
  private fun maybeEnrichDetails(anime: Anime) {
    enrichDetailsJob?.cancel()
    if (SourceIds.kindOf(anime.id) != SourceIds.SourceKind.SEXVIDEO) return
    val incomplete =
      anime.description.isNullOrBlank() ||
        anime.genres.isEmpty() ||
        anime.uploaderName.isNullOrBlank() ||
        anime.publishedAtUnix == null
    if (!incomplete) return
    enrichDetailsJob =
      viewModelScope.launch {
        val enriched =
          try {
            animeRepository.enrichSexVideoDetails(anime.id)
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
          } ?: return@launch
        _uiState.update { current ->
          if (current is DetailsUiState.Success && current.anime.id == anime.id) {
            current.copy(
              anime =
                current.anime.copy(
                  displayTitle = enriched.displayTitle,
                  romajiTitle = enriched.romajiTitle,
                  description = enriched.description
                    ?: current.anime.description,
                  genres = enriched.genres.ifEmpty {
                    current.anime.genres
                  },
                  uploaderName = enriched.uploaderName
                    ?: current.anime.uploaderName,
                  publishedAtUnix = enriched.publishedAtUnix
                    ?: current.anime.publishedAtUnix,
                  isTrailer = enriched.isTrailer,
                  isPremium = enriched.isPremium,
                ),
            )
          } else {
            current
          }
        }
      }
  }

  // fix213: related + similar, loaded after the details page is
  // already on screen (see loadAnimeDetails). Best-effort exactly
  // as before: a failure or throw yields an empty section, never
  // an error page; a stale result is dropped by the id guard.
  private fun maybeLoadRelatedSimilar(anime: Anime) {
    relatedSimilarJob?.cancel()
    relatedSimilarJob =
      viewModelScope.launch {
        val relations: List<RelatedAnime> =
          try {
            val loaded =
              when (val relatedResult =
                animeRepository.getRelatedAnime(anime.id)) {
                is NetworkResult.Success -> relatedResult.data
                is NetworkResult.Error -> emptyList()
              }
            loaded.map { relatedAnime ->
              RelatedAnime(
                id = relatedAnime.id,
                relationType = "RELATED",
                relationLabelRes = R.string.related_titles,
                title = relatedAnime.cleanTitle,
                coverImageUrl = relatedAnime.coverImageUrl,
                format = relatedAnime.format,
                episodesCount = relatedAnime.episodesCount,
                seasonYear = relatedAnime.seasonYear,
              )
            }
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            emptyList()
          }
        val similar: List<RelatedAnime> =
          try {
            val loaded =
              when (val similarResult =
                animeRepository.getSimilarAnime(anime.id)) {
                is NetworkResult.Success -> similarResult.data
                is NetworkResult.Error -> emptyList()
              }
            loaded.map { similarAnime ->
              RelatedAnime(
                id = similarAnime.id,
                relationType = "SIMILAR",
                relationLabelRes = R.string.details_similar_title,
                title = similarAnime.cleanTitle,
                coverImageUrl = similarAnime.coverImageUrl,
                format = similarAnime.format,
                episodesCount = similarAnime.episodesCount,
                seasonYear = similarAnime.seasonYear,
              )
            }
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            emptyList()
          }
        if (relations.isEmpty() && similar.isEmpty()) return@launch
        _uiState.update { current ->
          if (current is DetailsUiState.Success &&
            current.anime.id == anime.id
          ) {
            val withRelations =
              current.anime.copy(relations = relations)
            cachedSeasonTabs = buildSeasonTabs(withRelations)
            current.copy(
              anime = withRelations,
              seasonTabs = cachedSeasonTabs,
              similarAnime = similar,
            )
          } else {
            current
          }
        }
      }
  }

  // fix213: merge one progressive union snapshot into the page.
  // Union with the CURRENT list (never remove): rows another
  // partial already added stay, current metadata wins, order is
  // (season, episode) as everywhere else. fix234: the one
  // exception is a bare existence placeholder row (an ahead
  // episode AniVault proved early, carrying no metadata at
  // all) — a richer entry for the SAME season and episode
  // (e.g. the Filmjoo Persian-sub entry) upgrades it in
  // place. A row with any real metadata is never replaced,
  // and keys never cross seasons.
  private fun applyEnrichedEpisodes(animeId: Int, enriched: Anime) {
    fun Episode.isBareExistenceEntry(): Boolean =
      title.isBlank() && thumbnailUrl == null &&
        airingAtEpochSec == null && externalSiteUrl == null &&
        fileSizeBytes == null
    _uiState.update { current ->
      if (current is DetailsUiState.Success &&
        current.anime.id == animeId
      ) {
        val merged =
          LinkedHashMap<Pair<Int, Int>, Episode>()
        current.anime.episodes.forEach { episode ->
          merged.putIfAbsent(
            (episode.seasonNumber ?: 1) to episode.episodeNumber,
            episode,
          )
        }
        enriched.episodes.forEach { episode ->
          if (episode.episodeNumber > 0) {
            val key =
              (episode.seasonNumber ?: 1) to
                episode.episodeNumber
            val existing = merged[key]
            if (existing == null) {
              merged[key] = episode
            } else if (existing.isBareExistenceEntry() &&
              !episode.isBareExistenceEntry()
            ) {
              merged[key] = episode.copy(
                animeId = existing.animeId,
                seasonNumber = episode.seasonNumber
                  ?: existing.seasonNumber,
              )
            }
          }
        }
        val episodes =
          merged.values.sortedWith(
            compareBy<Episode> { it.seasonNumber ?: 1 }
              .thenBy { it.episodeNumber },
          )
        val seasons =
          episodes.mapNotNull { it.seasonNumber }
            .distinct().sorted()
        current.copy(
          anime =
            current.anime.copy(
              episodes = episodes,
              episodesCount =
                maxOf(
                  current.anime.episodesCount ?: 0,
                  enriched.episodesCount ?: 0,
                  episodes.size,
                ).takeIf { it > 0 },
            ),
          availableSeasons = seasons,
          selectedSeasonNumber =
            current.selectedSeasonNumber
              ?.takeIf { it in seasons }
              ?: seasons.firstOrNull(),
        )
      } else {
        current
      }
    }
  }

  // fix212: background episode union for normal anime — the
  // details above already emitted from their own source; this
  // asks the other normal sources for the same title and, when
  // one is ahead (newest episode only it has), the list grows
  // in place. Same pattern/guards as maybeBorrowPoster: a stale
  // result (another anime opened meanwhile) is dropped by the
  // id guard, a fresh load cancels the job.
  private fun maybeEnrichEpisodes(anime: Anime) {
    enrichEpisodesJob?.cancel()
    val kind = SourceIds.kindOf(anime.id)
    if (kind != SourceIds.SourceKind.FILMJOO &&
      kind != SourceIds.SourceKind.ANIMEX &&
      kind != SourceIds.SourceKind.BOLBOL_JAN
    ) {
      return
    }
    enrichEpisodesJob =
      viewModelScope.launch {
        // fix213: progressive snapshots — each source's rows
        // appear as soon as that source answers; AniVault's
        // slow proven-episode probe never delays the others.
        val enriched =
          try {
            animeRepository.enrichNormalEpisodes(anime) { partial ->
              applyEnrichedEpisodes(anime.id, partial)
            }
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
          } ?: return@launch
        applyEnrichedEpisodes(anime.id, enriched)
      }
  }

  /**
   * fix232: the manual «آپدیت» button — every section.
   * Normal anime: own source re-fetched fresh first, then
   * the forced sequential union (Filmjoo, AniVault, Animex,
   * Bolbol — fix234 checks AniVault early so a proven ahead
   * episode lands sooner; playback priority is unchanged).
   * Adult sections: the repository refresh
   * re-asks their sources forced (catalog manual / guards
   * bypassed / episode union). The current list stays on
   * screen the whole time; fresh rows land progressively
   * through [applyRefreshedAnime], nothing is removed.
   * One result event: added count + whether the check
   * failed outright (no leg answered at all, fix233).
   */
  fun refreshEpisodes() {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    if (_refreshState.value.isRefreshing) return
    val animeId = current.anime.id
    val beforeKeys =
      current.anime.episodes
        .map { (it.seasonNumber ?: 1) to it.episodeNumber }
        .toSet()
    // The background enrich/enrich-details would only
    // duplicate the forced walk.
    enrichEpisodesJob?.cancel()
    enrichDetailsJob?.cancel()
    // fix253: the manual button supersedes a still-running
    // automatic rescue instead of racing it.
    autoRescueJob?.cancel()
    _uiState.update { current ->
      if (current is DetailsUiState.Success &&
        current.anime.id == animeId
      ) {
        current.copy(
          isAutoRescuing = false,
          autoRescueFailed = false,
        )
      } else {
        current
      }
    }
    refreshJob =
      viewModelScope.launch {
        _refreshState.value =
          DetailsRefreshUiState(isRefreshing = true)
        var anyAnswered = false
        try {
          val kind = SourceIds.kindOf(animeId)
          val isNormal =
            kind == SourceIds.SourceKind.FILMJOO ||
              kind == SourceIds.SourceKind.ANIMEX ||
              kind == SourceIds.SourceKind.BOLBOL_JAN
          if (isNormal) {
            _refreshState.value =
              DetailsRefreshUiState(
                isRefreshing = true,
                progressSource = when (kind) {
                  SourceIds.SourceKind.FILMJOO ->
                    DetailsRefreshSource.FILMJOO
                  SourceIds.SourceKind.ANIMEX ->
                    DetailsRefreshSource.ANIMEX
                  else -> DetailsRefreshSource.BOLBOL
                },
              )
            val own =
              try {
                animeRepository.getAnimeDetails(
                  animeId,
                  forceRefresh = true,
                  seedTitle =
                    seedTitle.takeIf { animeId == initialAnimeId },
                  seedTitles =
                    if (animeId == initialAnimeId) {
                      seedTitleAlternates
                    } else {
                      emptyList()
                    },
                )
              } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
              }
            when (own) {
              is NetworkResult.Success -> {
                anyAnswered = true
                applyRefreshedAnime(animeId, own.data)
              }
              else -> Unit
            }
          }
          val currentAnime =
            (_uiState.value as? DetailsUiState.Success)
              ?.takeIf { it.anime.id == animeId }
              ?.anime ?: current.anime
          val outcome =
            animeRepository.refreshDetails(
              currentAnime,
              onProgress = { source ->
                _refreshState.value =
                  DetailsRefreshUiState(
                    isRefreshing = true,
                    progressSource = source,
                  )
              },
              onPartial = { partial ->
                applyRefreshedAnime(animeId, partial)
              },
            )
          outcome.anime?.let { applyRefreshedAnime(animeId, it) }
          if (outcome.anyAnswered) anyAnswered = true
        } catch (t: Throwable) {
          if (t is CancellationException) throw t
          // fix233: a throw after some leg answered is not
          // an error when nothing new landed.
        }
        val afterKeys =
          (_uiState.value as? DetailsUiState.Success)
            ?.takeIf { it.anime.id == animeId }
            ?.anime?.episodes
            ?.map { (it.seasonNumber ?: 1) to it.episodeNumber }
            ?.toSet()
            ?: beforeKeys
        _refreshState.value = DetailsRefreshUiState()
        _uiState.update { current ->
          if (current is DetailsUiState.Success &&
            current.anime.id == animeId
          ) {
            current.copy(
              isAutoRescuing = false,
              autoRescueFailed = afterKeys.isEmpty(),
            )
          } else {
            current
          }
        }
        _refreshResult.emit(
          DetailsRefreshResult(
            addedCount = (afterKeys - beforeKeys).size,
            // fix252: an answered check that still leaves the
            // episode list EMPTY is not «no update needed» —
            // nothing is proven current, so the honest state
            // is the error one. Only a non-empty list with
            // nothing added may say everything is up to date.
            failed = !anyAnswered || afterKeys.isEmpty(),
          )
        )
      }
  }

  /**
   * fix232: merge one refresh snapshot into the page —
   * episodes union (never replace, order kept by
   * [applyEnrichedEpisodes]) plus fresh metadata when the
   * snapshot actually carries it (poster/description/
   * genres/uploader/date/trailer/premium). Blank fields
   * never erase what is shown.
   */
  private fun applyRefreshedAnime(animeId: Int, fresh: Anime) {
    applyEnrichedEpisodes(animeId, fresh)
    _uiState.update { current ->
      if (current is DetailsUiState.Success &&
        current.anime.id == animeId
      ) {
        current.copy(
          anime =
            current.anime.copy(
              displayTitle =
                fresh.displayTitle.takeIf { it.isNotBlank() }
                  ?: current.anime.displayTitle,
              coverImageUrl =
                fresh.coverImageUrl?.takeIf { it.isNotBlank() }
                  ?: current.anime.coverImageUrl,
              description =
                fresh.description?.takeIf { it.isNotBlank() }
                  ?: current.anime.description,
              genres =
                fresh.genres.ifEmpty { current.anime.genres },
              // fix252: a refresh snapshot's alternate
              // posters/titles union in too — the fallback
              // chain and identity proof only ever grow.
              posterAlternates =
                (
                  current.anime.posterAlternates +
                    fresh.posterAlternates +
                    listOfNotNull(fresh.coverImageUrl)
                  )
                  .mapNotNull { repairStoredPosterUrl(it) }
                  .filter {
                    it !=
                      (fresh.coverImageUrl
                        ?.takeIf { url -> url.isNotBlank() }
                        ?: current.anime.coverImageUrl)
                  }
                  .distinct(),
              synonyms =
                (current.anime.synonyms + fresh.synonyms +
                  fresh.titleCandidates)
                  .map { it.trim() }
                  .filter { it.isNotEmpty() }
                  .distinct(),
              uploaderName =
                fresh.uploaderName?.takeIf { it.isNotBlank() }
                  ?: current.anime.uploaderName,
              publishedAtUnix =
                fresh.publishedAtUnix
                  ?: current.anime.publishedAtUnix,
              isTrailer = fresh.isTrailer,
              isPremium = fresh.isPremium,
            ),
        )
      } else {
        current
      }
    }
  }

  // fix253: is this first-entry page hollow — seed-only in
  // effect, even when the source answered "success"? Adult
  // sections always carry at least one episode row when
  // healthy, so an empty list there is broken, and fewer
  // rows than the promised count is incomplete. Normal
  // anime may legitimately list no episodes yet (unaired),
  // so there only a fully bare page (no episodes, no
  // synopsis, no genres) counts. A missing synopsis alone
  // is normal source data and never triggers a rescue.
  private fun Anime.isHollowDetails(): Boolean {
    val kind = SourceIds.kindOf(id)
    val adult =
      kind == SourceIds.SourceKind.HANIME ||
        kind == SourceIds.SourceKind.HENTAI_FALLBACK ||
        kind == SourceIds.SourceKind.ANIMATION ||
        kind == SourceIds.SourceKind.SEXVIDEO
    if (episodes.isEmpty()) {
      return adult ||
        (description.isNullOrBlank() && genres.isEmpty())
    }
    val promised = episodesCount ?: 0
    return adult && promised > episodes.size
  }

  /**
   * fix253: automatic first-entry rescue for every section.
   * When the first load errors onto the seed card or returns
   * hollow, this runs the exact forced walk the manual
   * «آپدیت» button runs — normal anime: own source forced,
   * then the forced episode union; hentai/animation: forced
   * re-fetch with title rescue; sex video: forced enrich
   * with title rescue; legacy: one forced re-search — and
   * merges the result into the page in place. No spinner
   * state, no result toast: the three-state update message
   * stays manual-only. Healthy pages never reach here, so
   * they pay no extra request. Once per opened title; a
   * fresh load or the manual button cancels it. Section
   * boundaries and the blacklist live inside the repository
   * paths and are untouched.
   */
  private fun maybeAutoRescueDetails(animeId: Int, base: Anime) {
    if (autoRescuedForId == animeId) return
    autoRescuedForId = animeId
    val kind = SourceIds.kindOf(animeId) ?: return
    // The background enrich would only duplicate the forced
    // walk, exactly as in the manual refresh.
    enrichEpisodesJob?.cancel()
    enrichDetailsJob?.cancel()
    autoRescueJob?.cancel()
    // fix254: visible from the first moment — the seed page
    // must never again look like settled real details while
    // the rescue is still running behind it.
    _uiState.update { current ->
      if (current is DetailsUiState.Success &&
        current.anime.id == animeId
      ) {
        current.copy(
          isAutoRescuing = true,
          autoRescueFailed = false,
        )
      } else {
        current
      }
    }
    autoRescueJob =
      viewModelScope.launch {
        try {
          val isNormal =
            kind == SourceIds.SourceKind.FILMJOO ||
              kind == SourceIds.SourceKind.ANIMEX ||
              kind == SourceIds.SourceKind.BOLBOL_JAN
          // fix254: two walks, not one. Amin's earlier title
          // only healed on the manual «آپدیت» tap — a second
          // forced walk after the first hollow answer. The
          // automatic rescue now does that second walk itself
          // before giving up; a healed page stops at once.
          for (attempt in 1..2) {
            val before =
              (_uiState.value as? DetailsUiState.Success)
                ?.takeIf { it.anime.id == animeId }
                ?.anime ?: base
            if (!before.isHollowDetails()) break
            if (isNormal ||
              kind == SourceIds.SourceKind.LEGACY_ANILIST
            ) {
              val own =
                try {
                  animeRepository.getAnimeDetails(
                    animeId,
                    forceRefresh = true,
                    seedTitle =
                      seedTitle.takeIf { animeId == initialAnimeId },
                    seedTitles =
                      if (animeId == initialAnimeId) {
                        seedTitleAlternates
                      } else {
                        emptyList()
                      },
                  )
                } catch (t: Throwable) {
                  if (t is CancellationException) throw t
                  null
                }
              if (own is NetworkResult.Success) {
                applyRefreshedAnime(animeId, own.data)
              }
            }
            val current =
              (_uiState.value as? DetailsUiState.Success)
                ?.takeIf { it.anime.id == animeId }
                ?.anime ?: base
            if (current.isHollowDetails() &&
              kind != SourceIds.SourceKind.LEGACY_ANILIST
            ) {
              val outcome =
                animeRepository.refreshDetails(
                  current,
                  onProgress = null,
                  onPartial = { partial ->
                    applyRefreshedAnime(animeId, partial)
                  },
                )
              outcome.anime?.let { applyRefreshedAnime(animeId, it) }
            }
          }
          val healed =
            (_uiState.value as? DetailsUiState.Success)
              ?.takeIf { it.anime.id == animeId }
              ?.anime
          if (healed != null && healed.episodes.isNotEmpty()) {
            observeLibraryForAnime(animeId)
            maybeBorrowPoster(healed)
            maybeEnrichDetails(healed)
          }
          // fix254: settle the visible state honestly — still
          // hollow after both walks means the load failed
          // (dead source, no proven copy, or a blacklist
          // refusal on open), never «nothing published».
          _uiState.update { current ->
            if (current is DetailsUiState.Success &&
              current.anime.id == animeId
            ) {
              current.copy(
                isAutoRescuing = false,
                autoRescueFailed =
                  current.anime.isHollowDetails(),
              )
            } else {
              current
            }
          }
        } catch (t: Throwable) {
          if (t is CancellationException) throw t
          _uiState.update { current ->
            if (current is DetailsUiState.Success &&
              current.anime.id == animeId
            ) {
              current.copy(
                isAutoRescuing = false,
                autoRescueFailed =
                  current.anime.isHollowDetails(),
              )
            } else {
              current
            }
          }
        }
      }
  }

  private fun observeLibraryForAnime(animeId: Int) {
    libraryObserverJob?.cancel()
    libraryObserverJob =
      viewModelScope.launch {
        val downloadsFlow = downloadRepository?.observeAllDownloads() ?: flowOf(emptyList())
        combine(
            libraryRepository.observeIsInWatchlist(animeId),
            // 1.0.5: library status of this anime's watchlist row.
            libraryRepository.observeWatchlistStatus(animeId),
            libraryRepository.observeAnimeProgress(animeId),
            downloadsFlow,
            libraryRepository.observeEpisodeProgress(animeId),
          ) { inWatchlist, watchlistStatus, progress, allDownloads, episodeProgressList ->
            val animeDownloads =
              allDownloads
                .filter { it.animeId == animeId }
                .groupBy { it.episodeNumber }
                // m-P1: no `!!` — an empty group simply contributes no entry.
                .mapNotNull { (episodeNumber, items) ->
                  items.maxByOrNull { it.updatedAtEpochMs }?.let { episodeNumber to it }
                }
                .toMap()
            val progressByKey =
              episodeProgressList.associateBy { it.seasonNumber to it.episodeNumber }
            // Highest (season, episode) with a saved position > 0 — i.e. up
            // to which episode the user last watched.
            val highestWatched =
              episodeProgressList
                .filter { it.positionMs > 0L }
                .maxWithOrNull(
                  compareBy<EpisodeProgress> { it.seasonNumber }
                    .thenBy { it.episodeNumber }
                )
            LibrarySnapshot(
              inWatchlist = inWatchlist,
              watchlistStatus = watchlistStatus,
              progress = progress,
              animeDownloads = animeDownloads,
              progressByKey = progressByKey,
              highestWatched = highestWatched,
            )
          }
          .collect { snapshot ->
            _uiState.update { current ->
              if (current is DetailsUiState.Success && current.anime.id == animeId) {
                current.copy(
                  isInWatchlist = snapshot.inWatchlist,
                  watchlistStatus = snapshot.watchlistStatus,
                  continueProgress = snapshot.progress,
                  episodeDownloads = snapshot.animeDownloads,
                  episodeProgressByKey = snapshot.progressByKey,
                  highestWatchedEpisode = snapshot.highestWatched,
                )
              } else {
                current
              }
            }
          }
      }
  }

  fun toggleWatchlist() {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    viewModelScope.launch {
      val nowInWatchlist = libraryRepository.toggleWatchlist(current.anime)
      _watchlistToggled.emit(nowInWatchlist)
    }
  }

  /**
   * 1.0.5: changes the library status of this anime's watchlist row.
   * No-op when the anime is not in the watchlist (the UI only offers
   * the dialog then). The toast comes from [watchlistStatusChanged],
   * never optimistically.
   */
  fun setWatchlistStatus(status: WatchlistStatus) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    if (!current.isInWatchlist) return
    viewModelScope.launch {
      // 1.0.6 (U5): a DAO write failure must not crash the scope — same
      // try/catch pattern as reportBrokenLink below. On failure nothing
      // is emitted, so no toast claims a status that was never stored.
      try {
        libraryRepository.setWatchlistStatus(current.anime.id, status)
        _watchlistStatusChanged.emit(status)
      } catch (_: Exception) {
        // No toast: the status was not stored, so nothing is claimed.
      }
    }
  }

  fun selectSeason(seasonAnimeId: Int) {
    if (seasonAnimeId == activeAnimeId) return
    // 1.0.19: the download menu is anchored to an episode row that
    // disappears with the season — close it instead of leaving a
    // stale choice behind.
    dismissDownloadMenu()
    loadAnimeDetails(animeId = seasonAnimeId, forceRefresh = false)
  }

  /**
   * 1.0.29: in-page season selection — switches which season's episodes
   * the details page shows WITHOUT reloading details (no
   * [loadAnimeDetails] call: same anime, same episode list, only the
   * filter changes). Unknown seasons are ignored; passing null shows
   * all episodes (only meaningful when [availableSeasons] is empty —
   * the selector hides then, so null normally never arrives here).
   * The anchored download menu is closed for the same reason as in
   * [selectSeason]: its episode row may disappear with the season.
   * The cross-page PREQUEL/SEQUEL path above stays intact — seasons
   * that ARE different Anime ids still go through [selectSeason] and
   * reload. Resolve/download/report call sites already use
   * [effectiveSeasonNumber], which now prefers this selection, so they
   * follow it automatically.
   */
  fun selectSeasonNumber(seasonNumber: Int?) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    if (seasonNumber == current.selectedSeasonNumber) return
    if (seasonNumber != null && seasonNumber !in current.availableSeasons) return
    dismissDownloadMenu()
    _uiState.update { state ->
      if (state is DetailsUiState.Success) {
        state.copy(selectedSeasonNumber = seasonNumber)
      } else {
        state
      }
    }
  }

  fun retry() {
    loadAnimeDetails(animeId = activeAnimeId, forceRefresh = true)
  }

  /**
   * 1-based position of the currently open anime among its season chain
   * (prequels + self + sequels). Sources with per-season catalogues filter
   * on it, so e.g. the Mugen Train Arc resolves to its own season instead of
   * season 1 of the series. Null when the tabs do not contain this anime.
   */
  private fun currentSeasonNumber(): Int? {
    val index = cachedSeasonTabs.indexOfFirst { it.animeId == activeAnimeId }
    return if (index >= 0) index + 1 else null
  }

  /**
   * Effective season for one episode: the season the episode itself carries
   * ([Episode.seasonNumber]), otherwise this screen's in-page selection
   * (1.0.29 — the user picked a season, so a season-blind episode
   * resolves/downloads/reports as that season), otherwise this screen's
   * season-tab position. Null means "unknown" — it is passed through to
   * resolve/report as null, never coerced to season 1.
   */
  private fun effectiveSeasonNumber(episode: Episode): Int? {
    episode.seasonNumber?.let { return it }
    val selected = (_uiState.value as? DetailsUiState.Success)?.selectedSeasonNumber
    selected?.let { return it }
    return currentSeasonNumber()
  }

  /**
   * Episode tap: Persian subtitle only, one probe. The data layer always
   * returns subtitle links now, so there is no second (dub) probe and no
   * audio-choice dialog — a resolved episode plays straight away.
   */
  fun playEpisode(episode: Episode) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    val anime = current.anime
    resolveStreamJob?.cancel()
    resolveStreamJob =
      viewModelScope.launch {
        _streamResolutionState.value =
          StreamResolutionState.Resolving(episodeNumber = episode.episodeNumber)
        // 1.0.3: a resolve that never returns looks like an infinite
        // spinner. Past 45s the user gets the timeout error instead.
        when (
          val result =
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
              animeRepository.resolveEpisodeStreams(
                anime = anime,
                episodeNumber = episode.episodeNumber,
                audioType = StreamAudioType.PERSIAN_SUB,
                seasonNumber = effectiveSeasonNumber(episode),
              )
            } ?: NetworkResult.Error(NetworkFailure.Timeout())
        ) {
          is NetworkResult.Success -> {
            playResolved(episode = episode, result = result.data)
          }
          is NetworkResult.Error -> {
            _streamResolutionState.value =
              StreamResolutionState.Failed(
                message = result.failure.persianMessage,
                anime = anime,
                episode = episode,
              )
          }
        }
      }
  }

  /** Emits an already-resolved result straight to the player (no re-resolve). */
  fun playResolved(
    episode: Episode,
    result: ResolvedStreamsResult,
  ) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    // Internal only (never shown): the enum name, e.g. "FILMJOO", so the
    // report row can record which source was active without using the
    // user-facing Persian source name anywhere in the UI.
    lastResolvedSourceName = result.activeSource.name
    lastResolvedStreamUrl = result.links.firstOrNull()?.url
    lastResolvedEpisodeNumber = episode.episodeNumber
    lastResolvedAnimeId = current.anime.id
    lastResolvedSeasonNumber = effectiveSeasonNumber(episode)
    _streamResolutionState.value =
      StreamResolutionState.Resolved(
        anime = current.anime,
        episode = episode,
        result = result,
      )
  }

  /** Resolves one episode (subtitle only) and emits it to the player. */
  fun resolveAndPlay(episode: Episode) {
    playEpisode(episode)
  }

  fun saveCustomTitleMapping(
    anime: Anime,
    persianTitle: String,
    sourceQuery: String,
    retryEpisode: Episode?,
  ) {
    val cleanQuery = sourceQuery.trim()
    val cleanPersian = persianTitle.trim().ifBlank { anime.displayTitle }
    if (cleanQuery.isBlank() && cleanPersian.isBlank()) return

    viewModelScope.launch {
      libraryRepository.saveTitleMapping(
        TitleMapping(
          animeId = anime.id,
          persianTitle = cleanPersian,
          englishTitle = anime.englishTitle,
          romajiTitle = anime.romajiTitle,
          preferredSourceQuery = cleanQuery.ifBlank { null },
        )
      )
      if (retryEpisode != null) {
        resolveAndPlay(episode = retryEpisode)
      }
    }
  }

  /**
   * Download, step 1: resolves the episode's subtitle links once and shows
   * the anchored download menu with only the qualities that actually exist
   * for this episode. The pre-selected quality is the saved playback default
   * ([preferredQualityLabel], "720p" when nothing was saved) when it is
   * available, otherwise the first available quality. The resolving
   * indicator is the small inline spinner on the episode row — no modal
   * dialog while resolving.
   */
  fun requestDownload(
    episode: Episode,
    preferredQualityLabel: String = "720p",
  ) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    val anime = current.anime
    resolveStreamJob?.cancel()
    resolveStreamJob =
      viewModelScope.launch {
        _streamResolutionState.value =
          StreamResolutionState.Resolving(episodeNumber = episode.episodeNumber)
        val result =
          withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            animeRepository.resolveEpisodeStreams(
              anime = anime,
              episodeNumber = episode.episodeNumber,
              audioType = StreamAudioType.PERSIAN_SUB,
              seasonNumber = effectiveSeasonNumber(episode),
            )
          }
        val qualities =
          (result as? NetworkResult.Success)?.data?.links
            // 1.0.25: DASH links (HStream) are playback-only — they
            // must never appear in the download menu (see
            // [isDownloadable]).
            ?.filter { it.isDirectHlsOrVideo && isDownloadable(it) }
            ?.map { it.qualityLabel }
            ?.distinct()
            .orEmpty()
        _streamResolutionState.value = StreamResolutionState.Idle
        if (qualities.isEmpty()) {
          _downloadFeedback.emit(DownloadFeedbackEvent.NoDirectLink)
        } else {
          // fix267: exact, nearest lower, nearest higher.
          val selected = qualities[
            pickNearestQualityIndex(qualities, preferredQualityLabel)
              .coerceAtLeast(0)
          ]
          _uiState.update { state ->
            if (state is DetailsUiState.Success) {
              state.copy(
                downloadMenuChoice =
                  DownloadQualityChoice(
                    episode = episode,
                    qualities = qualities,
                    selectedQuality = selected,
                  )
              )
            } else {
              state
            }
          }
        }
      }
  }

  /** Closes the anchored download menu without starting a download. */
  fun dismissDownloadMenu() {
    _uiState.update { current ->
      if (current is DetailsUiState.Success) current.copy(downloadMenuChoice = null)
      else current
    }
  }

  /** Download, step 2: starts the download with the quality picked in the menu. */
  fun confirmDownloadQuality(qualityLabel: String) {
    val menu = (_uiState.value as? DetailsUiState.Success)?.downloadMenuChoice ?: return
    dismissDownloadMenu()
    resolveAndDownload(episode = menu.episode, preferredQualityLabel = qualityLabel)
  }

  /**
   * 1.0.15: download via ADM, step 2 — same fresh resolve as
   * [confirmDownloadQuality], but the resolved direct URL goes to ADM
   * (emitted as [DownloadFeedbackEvent.SendToAdm]; the screen fires the
   * intent) instead of the in-app downloader. The URL is resolved at tap
   * time, never reused — Filmjoo tokens expire after ~6 h.
   */
  fun confirmDownloadWithAdm(qualityLabel: String) {
    val menu = (_uiState.value as? DetailsUiState.Success)?.downloadMenuChoice ?: return
    dismissDownloadMenu()
    sendToAdm(episode = menu.episode, preferredQualityLabel = qualityLabel)
  }

  /**
   * 1.0.15: resolves the episode's direct link (subtitle only, same as
   * [resolveAndDownload]) and hands the URL to ADM through the feedback
   * flow. No in-app download is enqueued here.
   */
  fun sendToAdm(
    episode: Episode,
    preferredQualityLabel: String = "720p",
  ) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    val anime = current.anime
    resolveStreamJob?.cancel()
    resolveStreamJob =
      viewModelScope.launch {
        _streamResolutionState.value =
          StreamResolutionState.Resolving(episodeNumber = episode.episodeNumber)
        val chosen = resolveDownloadable(anime, episode, preferredQualityLabel)

        _streamResolutionState.value = StreamResolutionState.Idle
        if (chosen != null) {
          _downloadFeedback.emit(
            DownloadFeedbackEvent.SendToAdm(
              url = chosen.url,
              episode = episode,
              qualityLabel = preferredQualityLabel,
              needsHeaders = chosen.headers["Referer"]
                ?.isNotBlank() == true,
            )
          )
        } else {
          _downloadFeedback.emit(DownloadFeedbackEvent.NoDirectLink)
        }
      }
  }

  /**
   * Download: subtitle only — no dub fallback any more. Picks the direct
   * link whose [StreamLink.qualityLabel] matches [preferredQualityLabel]
   * ("720p" by default: the saved playback quality passed in from the
   * screen), otherwise the first direct link. Uses the source's preferred
   * download URL when one is provided.
   *
   * Contract with the player (1.0.2): the signature stays
   * `resolveAndDownload(episode, preferredQualityLabel = "720p")`; the
   * chosen quality is passed through [pickDownloadable] into
   * [DownloadRepository.enqueueDownload], which stores the link's
   * `qualityLabel` on the row and downloads that variant.
   */
  fun resolveAndDownload(
    episode: Episode,
    preferredQualityLabel: String = "720p",
  ) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    val anime = current.anime
    val repo = downloadRepository ?: return
    resolveStreamJob?.cancel()
    resolveStreamJob =
      viewModelScope.launch {
        _streamResolutionState.value =
          StreamResolutionState.Resolving(episodeNumber = episode.episodeNumber)
        val chosen = resolveDownloadable(anime, episode, preferredQualityLabel)

        if (chosen != null) {
          repo.enqueueDownload(anime = anime, episode = episode, streamLink = chosen)
          _streamResolutionState.value = StreamResolutionState.Idle
          _downloadFeedback.emit(DownloadFeedbackEvent.Started(episode.episodeNumber))
        } else {
          _streamResolutionState.value = StreamResolutionState.Idle
          _downloadFeedback.emit(DownloadFeedbackEvent.NoDirectLink)
        }
      }
  }

  /**
   * 1.0.25: a link is downloadable only when the download worker can
   * actually save it. HStream serves DASH (.mpd) manifests only — the
   * worker handles direct files and HLS, so an HStream link must never
   * reach it (or ADM): the download menu, the in-app download and the
   * ADM handoff all share this gate ([pickDownloadable] + the
   * [requestDownload] qualities filter). The `.mpd` check is defence in
   * depth for any future DASH source, applied to the effective download
   * URL too (the source's preferred download URL, when one is
   * provided). When nothing downloadable remains, the caller emits
   * [DownloadFeedbackEvent.NoDirectLink] and the screen shows the
   * existing "no direct link" message — playback stays available.
   */
  private fun isDownloadable(link: StreamLink): Boolean {
    if (link.source == StreamingSource.HSTREAM) return false
    // 1.0.58 (Amin): Oppai.stream is streaming-only — a ~1.1 GB
    // file per episode, downloads removed. The gate lives HERE,
    // not in tryOppaiStream's downloadUrl: pickDownloadable falls
    // back to link.url when downloadUrl is null, so a null there
    // alone would still download the WebM.
    if (link.source == StreamingSource.OPPAISTREAM) return false
    val effectiveUrl = link.downloadUrl?.takeIf { it.isNotBlank() } ?: link.url
    if (
      effectiveUrl.substringBefore('?').substringBefore('#')
        .endsWith(".mpd", ignoreCase = true)
    ) {
      return false
    }
    return true
  }

  /**
   * Picks the best direct link from a resolve result, swapping in the
   * source's preferred download URL when one is provided.
   */
  /**
   * fix267: resolve for download, walking to the NEXT
   * downloadable source when the winning source only serves
   * playback-only links (DASH / streaming-only). Bounded;
   * each tried source is excluded once.
   */
  private suspend fun resolveDownloadable(
    anime: Anime,
    episode: Episode,
    preferredQualityLabel: String,
  ): StreamLink? {
    val excluded = mutableSetOf<StreamingSource>()
    repeat(4) {
      val result = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
        animeRepository.resolveEpisodeStreams(
          anime = anime,
          episodeNumber = episode.episodeNumber,
          audioType = StreamAudioType.PERSIAN_SUB,
          seasonNumber = effectiveSeasonNumber(episode),
          excludedSources = excluded,
        )
      } ?: return null
      pickDownloadable(result, preferredQualityLabel)?.let { return it }
      val active = (result as? NetworkResult.Success)?.data?.activeSource
        ?: return null
      if (!excluded.add(active)) return null
    }
    return null
  }

  private fun pickDownloadable(
    result: NetworkResult<ResolvedStreamsResult>,
    preferredQualityLabel: String,
  ): com.example.data.remote.streaming.StreamLink? {
    val data = (result as? NetworkResult.Success)?.data ?: return null
    val directLinks = data.links.filter { it.isDirectHlsOrVideo && isDownloadable(it) }
    // fix267: exact, nearest lower, nearest higher.
    val chosen = directLinks.getOrNull(
      pickNearestQualityIndex(
        directLinks.map { it.qualityLabel },
        preferredQualityLabel,
      ),
    )
    return chosen?.let { link ->
      link.downloadUrl?.takeIf { it.isNotBlank() }?.let { link.copy(url = it) } ?: link
    }
  }

  /**
   * Reports a broken link for one episode. [sourceName] / [streamUrl] are
   * internal only (never shown in the UI): they come from the last resolved
   * episode when this is the same episode, otherwise null — the contract
   * allows both to be null. On success the episode's report button stays
   * disabled for this screen.
   */
  fun reportBrokenLink(episode: Episode) {
    val current = _uiState.value as? DetailsUiState.Success ?: return
    val anime = current.anime
    val seasonNumber = effectiveSeasonNumber(episode)
    val key = (seasonNumber ?: 0) to episode.episodeNumber
    if (key in current.reportedBrokenLinks) return
    val isSameEpisode =
      lastResolvedAnimeId == anime.id &&
        lastResolvedSeasonNumber == seasonNumber &&
        lastResolvedEpisodeNumber == episode.episodeNumber
    val sourceName = if (isSameEpisode) lastResolvedSourceName else null
    val streamUrl = if (isSameEpisode) lastResolvedStreamUrl else null
    viewModelScope.launch {
      try {
        animeRepository.reportBrokenLink(
          animeId = anime.id,
          animeTitle = anime.displayTitle,
          seasonNumber = seasonNumber,
          episodeNumber = episode.episodeNumber,
          sourceName = sourceName,
          streamUrl = streamUrl,
        )
        _uiState.update { state ->
          if (state is DetailsUiState.Success) {
            state.copy(reportedBrokenLinks = state.reportedBrokenLinks + key)
          } else {
            state
          }
        }
        _reportFeedback.emit(true)
      } catch (_: Exception) {
        _reportFeedback.emit(false)
      }
    }
  }

  fun clearResolutionState() {
    resolveStreamJob?.cancel()
    _streamResolutionState.value = StreamResolutionState.Idle
  }

  /**
   * C8: a resolved episode with zero links must surface as a failure (so the
   * StreamFailedDialog shows) instead of silently clearing the state.
   */
  fun failResolution(resolved: StreamResolutionState.Resolved, message: String) {
    _streamResolutionState.value =
      StreamResolutionState.Failed(
        message = message,
        anime = resolved.anime,
        episode = resolved.episode,
      )
  }

  private fun buildSeasonTabs(anime: Anime): List<SeasonTabOption> {
    val prequels =
      anime.relations.filter { it.relationType.equals("PREQUEL", ignoreCase = true) }
    val sequels =
      anime.relations.filter { it.relationType.equals("SEQUEL", ignoreCase = true) }

    val orderedIds = buildList {
      prequels.forEach { add(it.id to it.title) }
      add(anime.id to anime.displayTitle)
      sequels.forEach { add(it.id to it.title) }
    }.distinctBy { it.first }

    return orderedIds.mapIndexed { index, (id, title) ->
      SeasonTabOption(animeId = id, seasonIndex = index, subtitle = title)
    }
  }

  private companion object {
    // 1.0.3: resolve cap. 1.0.25: raised 45 s → 90 s for the two-phase
    // resolver — phase 1 worst case is 20 s (slowest primary probe),
    // phase 2 (AniVault) is 60 s, + 10 s slack. The AniVault budget
    // itself is never shortened: its watch call alone takes ~28 s cold,
    // which would not fit under the old 45 s cap once phase 1 had spent
    // its time. Past 90 s the UI shows an error, never an endless
    // spinner. The common case is unchanged — a primary that answers
    // wins phase 1 in seconds, and phase 2 never runs for it. The
    // player's re-resolve has no cap of its own (only the 30 s buffering
    // watchdog, which re-arms while a re-resolve is in flight), so a
    // phase-2 re-resolve is not cut off there either.
    const val RESOLVE_TIMEOUT_MS = 90_000L
  }

  class Factory(
    private val animeId: Int,
    private val animeRepository: AnimeRepository,
    private val libraryRepository: LibraryRepository,
    private val downloadRepository: DownloadRepository? = null,
    private val seedTitle: String? = null,
    private val seedPosterUrl: String? = null,
    private val seedPosterAlternates: List<String> = emptyList(),
    private val seedTitleAlternates: List<String> = emptyList(),
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(DetailsViewModel::class.java)) {
        return DetailsViewModel(
          animeId,
          animeRepository,
          libraryRepository,
          downloadRepository,
          seedTitle,
          seedPosterUrl,
          seedPosterAlternates,
          seedTitleAlternates,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}

/**
 * 1.0.5: one emission of the library observer combine (five flows —
 * stdlib has no Quintuple, and the old Quadruple carried a nested
 * Pair that hid what the second half was).
 */
private data class LibrarySnapshot(
  val inWatchlist: Boolean,
  val watchlistStatus: WatchlistStatus?,
  val progress: ContinueWatchingProgress?,
  val animeDownloads: Map<Int, DownloadItem>,
  val progressByKey: Map<Pair<Int, Int>, EpisodeProgress>,
  val highestWatched: EpisodeProgress?,
)

/** fix232: manual-refresh button state. */
data class DetailsRefreshUiState(
  val isRefreshing: Boolean = false,
  val progressSource: DetailsRefreshSource? = null,
)

/** fix232/fix233: one finished manual refresh. */
data class DetailsRefreshResult(
  val addedCount: Int,
  val failed: Boolean,
)
