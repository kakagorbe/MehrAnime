package com.example.ui.details

import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.domain.model.Anime
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.DownloadItem
import com.example.domain.model.RelatedAnime
import com.example.domain.model.Episode
import com.example.domain.model.WatchlistStatus
import com.example.domain.repository.EpisodeProgress

data class SeasonTabOption(
  val animeId: Int,
  val seasonIndex: Int,
  val subtitle: String? = null,
)

sealed interface DownloadFeedbackEvent {
  data class Started(val episodeNumber: Int) : DownloadFeedbackEvent

  data object NoDirectLink : DownloadFeedbackEvent

  /**
   * 1.0.15: the episode's resolved direct URL, handed to ADM by the
   * screen (see [AdmSender]). Carries the episode + quality so the
   * screen can fall back to the in-app download when ADM is missing.
   */
  data class SendToAdm(
    val url: String,
    val episode: Episode,
    val qualityLabel: String,
    // fix267: the link needs a Referer header ADM cannot
    // send — the screen warns before the handoff.
    val needsHeaders: Boolean = false,
  ) : DownloadFeedbackEvent
}

sealed interface StreamResolutionState {
  data object Idle : StreamResolutionState

  data class Resolving(
    val episodeNumber: Int,
  ) : StreamResolutionState

  data class Resolved(
    val anime: Anime,
    val episode: Episode,
    val result: ResolvedStreamsResult,
  ) : StreamResolutionState

  data class Failed(
    val message: String,
    val anime: Anime,
    val episode: Episode,
  ) : StreamResolutionState
}

/**
 * Quality picker shown before a download starts (1.0.2).
 *
 * 1.0.19: the picker is a small popup menu anchored to the episode's
 * download button — not a centered dialog any more. The model is
 * unchanged: only the qualities that actually exist for this episode,
 * with the saved playback default pre-selected when available.
 *
 * 1.0.2: dub removed — there is no audio choice any more. An episode tap
 * resolves Persian-subtitled links only and plays them directly.
 * [StreamResolutionState] no longer carries an audio type: every resolved
 * result is PERSIAN_SUB, and the player intent is always built with
 * [com.example.data.remote.streaming.StreamAudioType.PERSIAN_SUB].
 *
 * Per-quality file sizes are NOT carried here: no source reports a size
 * per quality ([com.example.data.remote.streaming.StreamLink] has no size
 * field), so the menu shows quality labels only — never invented sizes.
 */
data class DownloadQualityChoice(
  val episode: Episode,
  /** Distinct quality labels actually available for this episode, in source order. */
  val qualities: List<String>,
  /** Pre-selected label: the saved playback default when available, else the first quality. */
  val selectedQuality: String,
)

/**
 * Effective season of an episode for this screen: the season the source
 * reports on the episode itself ([Episode.seasonNumber]), otherwise the
 * position of the currently open anime among its season chain
 * (the season-tab position), otherwise unknown (null — never "season 1").
 */
fun Episode.effectiveSeasonNumber(tabSeasonNumber: Int?): Int? =
  seasonNumber ?: tabSeasonNumber

/**
 * Identity of one episode's progress row: (effective season, episode).
 * Season 0 stands for "unknown season" so rows saved without a season
 * still have a stable key.
 */
fun episodeProgressKey(episode: Episode, tabSeasonNumber: Int?): Pair<Int, Int> =
  (episode.effectiveSeasonNumber(tabSeasonNumber) ?: 0) to episode.episodeNumber

/**
 * Looks up one episode's progress: exact (season, episode) match first;
 * falls back to any row for the same episode number (latest update wins).
 * The fallback exists because the player may save a row before it knows
 * the season — see NOTES.md. Episode numbers alone are never the identity
 * when a season-aware row exists.
 */
fun Map<Pair<Int, Int>, EpisodeProgress>.progressFor(
  episode: Episode,
  tabSeasonNumber: Int?,
): EpisodeProgress? {
  this[episodeProgressKey(episode, tabSeasonNumber)]?.let { return it }
  return values
    .filter { it.episodeNumber == episode.episodeNumber }
    .maxByOrNull { it.updatedAtEpochMs }
}

/**
 * 1.0.34: the Related section's two tabs — franchise Related (sequels,
 * movies, spin-offs) and genre-based Similar suggestions.
 */
enum class DetailsRelatedTab {
  RELATED,
  SIMILAR,
}

sealed interface DetailsUiState {
  data object Loading : DetailsUiState

  data class Error(val message: String) : DetailsUiState

  data class Success(
    val anime: Anime,
    val isInWatchlist: Boolean = false,
    // 1.0.5: library status of this anime's watchlist row (null when
    // the row does not exist / has not loaded yet — the UI falls back
    // to PLANNING for display). Local only, never synced.
    val watchlistStatus: WatchlistStatus? = null,
    val continueProgress: ContinueWatchingProgress? = null,
    val seasonTabs: List<SeasonTabOption> = emptyList(),
    val selectedSeasonAnimeId: Int = anime.id,
    /** 1-based position of this anime among its season chain, null when unknown. */
    val currentSeasonNumber: Int? = null,
    /**
     * 1.0.29: the season the in-page selector is showing, from the
     * episodes' own [Episode.seasonNumber] groups. Default = the first
     * (smallest) season present, set when details load; null = all
     * episodes, when no episode carries season info (season-blind
     * titles: the animex `1..aired` fallback, AniVault-only titles,
     * adults). The cross-page PREQUEL/SEQUEL path ([seasonTabs] /
     * [selectedSeasonAnimeId]) is untouched — this only filters the
     * episodes of the anime already open.
     */
    val selectedSeasonNumber: Int? = null,
    /** Distinct seasons present on [anime]'s episodes, sorted ascending. Empty when season-blind. */
    val availableSeasons: List<Int> = emptyList(),
    val episodeDownloads: Map<Int, DownloadItem> = emptyMap(),
    /** Per-episode progress, keyed by (effective season, episode number). */
    val episodeProgressByKey: Map<Pair<Int, Int>, EpisodeProgress> = emptyMap(),
    /** Highest (season, episode) with a saved position > 0, or null when nothing watched. */
    val highestWatchedEpisode: EpisodeProgress? = null,
    /** 1.0.19: the anchored download menu's choice (null = menu closed). */
    val downloadMenuChoice: DownloadQualityChoice? = null,
    /** (effective season, episode) pairs whose broken link was already reported. */
    val reportedBrokenLinks: Set<Pair<Int, Int>> = emptySet(),
    /**
     * 1.0.34: genre-based Similar suggestions for the second tab
     * ("پیشنهادی شبیه") — same [RelatedAnime] cards as Related, loaded
     * best-effort next to it. Empty when the title has no genre data
     * or nothing similar was found; the tab then shows an honest
     * empty state instead of a fake list.
     */
    val similarAnime: List<RelatedAnime> = emptyList(),
    // fix254: first-entry load / automatic rescue is still
    // running behind the seed card, or it finished hollow.
    // The seed page used to look like real details («no
    // episode published») with no sign anything was loading
    // or had failed — Amin's vc142 animation sample.
    val isAutoRescuing: Boolean = false,
    val autoRescueFailed: Boolean = false,
  ) : DetailsUiState {
    /**
     * 1.0.29: the episodes the UI shows for [selectedSeasonNumber] —
     * that season's episodes, plus episodes with unknown season (their
     * effective season IS the selected one, same rule the ViewModel's
     * resolve path uses). Null selection = the whole list, unchanged.
     *
     * A computed body property, NOT a constructor parameter: Kotlin
     * forbids custom accessors on primary-constructor properties of a
     * data class (1.0.29c build failure). It is derived from [anime]
     * and [selectedSeasonNumber], so it must not be passed at
     * construction or copy sites.
     */
    val visibleEpisodes: List<Episode>
      get() {
        val selected = selectedSeasonNumber ?: return anime.episodes
        return anime.episodes.filter { episode ->
          (episode.seasonNumber ?: selected) == selected
        }
      }
  }
}
