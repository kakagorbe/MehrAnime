package com.example.ui.home

import androidx.annotation.StringRes
import com.example.R
import com.example.data.remote.streaming.SourceIds
import com.example.domain.model.Anime
import com.example.domain.model.ComicSummary
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.repository.EpisodeProgress

/**
 * One genre chip.
 *
 * 1.0.10: [genreName] is the genre name as the source catalogue spells it
 * (Persian, e.g. "اکشن") — it is what goes into the server-side `genre=`
 * filter, so it must match the source, not an AniList enum. [labelRes] is
 * the built-in label for the static list; server-fetched genres carry no
 * string resource and use [customLabel] instead (see
 * BrowseViewModel.loadGenres).
 */
data class AnimeGenreOption(
  val genreName: String?,
  @StringRes val labelRes: Int? = null,
  val customLabel: String? = null,
) {
  companion object {
    // 1.0.2: the 7 genre strings below (genre_ecchi / genre_mecha /
    // genre_music / genre_psychological / genre_slice_of_life /
    // genre_supernatural / genre_mahou_shoujo) now exist in strings.xml,
    // so the labels below are real, not placeholders.
    // 1.0.10: the server names are the Persian labels themselves
    // (strings.xml genre_*); the source catalogue is keyed by the same
    // Persian words (e.g. genre=اکشن). The fetched genre list (Browse)
    // is authoritative where it is loaded; this static list stays as
    // the home row and as the fallback until the fetch lands.
    val defaultGenres: List<AnimeGenreOption> =
      listOf(
        AnimeGenreOption(genreName = null, labelRes = R.string.genre_all),
        AnimeGenreOption(genreName = "اکشن", labelRes = R.string.genre_action),
        AnimeGenreOption(genreName = "عاشقانه", labelRes = R.string.genre_romance),
        AnimeGenreOption(genreName = "فانتزی", labelRes = R.string.genre_fantasy),
        AnimeGenreOption(genreName = "ماجراجویی", labelRes = R.string.genre_adventure),
        AnimeGenreOption(genreName = "درام", labelRes = R.string.genre_drama),
        AnimeGenreOption(genreName = "کمدی", labelRes = R.string.genre_comedy),
        AnimeGenreOption(genreName = "علمی‌تخیلی", labelRes = R.string.genre_scifi),
        AnimeGenreOption(genreName = "ترسناک", labelRes = R.string.genre_horror),
        AnimeGenreOption(genreName = "معمایی", labelRes = R.string.genre_mystery),
        AnimeGenreOption(genreName = "ورزشی", labelRes = R.string.genre_sports),
        AnimeGenreOption(genreName = "هیجان‌انگیز", labelRes = R.string.genre_thriller),
        AnimeGenreOption(genreName = "اچی", labelRes = R.string.genre_ecchi),
        AnimeGenreOption(genreName = "مکا", labelRes = R.string.genre_mecha),
        AnimeGenreOption(genreName = "موسیقی", labelRes = R.string.genre_music),
        AnimeGenreOption(genreName = "روان‌شناختی", labelRes = R.string.genre_psychological),
        AnimeGenreOption(genreName = "برشی از زندگی", labelRes = R.string.genre_slice_of_life),
        AnimeGenreOption(genreName = "ماوراءالطبیعه", labelRes = R.string.genre_supernatural),
        AnimeGenreOption(genreName = "دختر جادویی", labelRes = R.string.genre_mahou_shoujo),
      )
  }
}

/**
 * One country chip (1.0.15).
 *
 * [id] is the animex WordPress `country` term id (e.g. 68 = ژاپن) — it is
 * what goes into the server-side `?country=` filter; [name] is the
 * Persian name exactly as the source taxonomy spells it. The list comes
 * from the source itself (`AnimexApiClient.fetchCountries`), never from
 * a hardcoded guess list; until it lands there is no country row at all.
 */
data class AnimeCountryOption(
  val id: Int,
  val name: String,
)

/**
 * 1.0.5: one "next up" entry — the episode after the last watched one
 * of a started anime. Derived from continue-watching + episode count
 * (see [buildNextUpItems]); it carries no progress of its own, only
 * the next episode number. Tapping it opens the anime's details
 * screen, where that episode is one tap away.
 */
data class NextUpItem(
  val animeId: Int,
  val animeTitle: String,
  val coverImageUrl: String?,
  val nextEpisodeNumber: Int,
  /** Total episode count when known (watchlist / feeds), null when unknown. */
  val totalEpisodes: Int?,
)

/**
 * 1.0.5: builds the "next up" row from continue-watching + episode
 * count — pure, so the rule is testable without a ViewModel.
 *
 * An anime appears here only when its current continue-watching
 * episode counts as watched (>= [EpisodeProgress.WATCHED_THRESHOLD_PERCENT]%,
 * read-time only): then the next episode is `episodeNumber + 1`. An
 * anime whose current episode is only part-watched stays in
 * "continue watching" only — the two rows never duplicate each other.
 * When the total count is known and the next episode would be past
 * it, the anime is done and is left out (fully-watched series do not
 * get a phantom next episode). When the total is unknown the entry
 * is kept — the details screen shows the truth.
 */
fun buildNextUpItems(
  continueWatching: List<ContinueWatchingProgress>,
  episodesCountByAnimeId: Map<Int, Int?>,
): List<NextUpItem> =
  continueWatching
    // 1.0.17: adult ids never appear in the normal home rows.
    // 1.0.59: same for hentai fallback rows (minted ids).
    .filter { SourceIds.kindOf(it.animeId) != SourceIds.SourceKind.HANIME }
    .filter { SourceIds.kindOf(it.animeId) != SourceIds.SourceKind.HENTAI_FALLBACK }
    .filter { SourceIds.kindOf(it.animeId) != SourceIds.SourceKind.ANIMATION }
    .filter { SourceIds.kindOf(it.animeId) != SourceIds.SourceKind.SEXVIDEO }
    .filter { it.progressFraction * 100f >= EpisodeProgress.WATCHED_THRESHOLD_PERCENT }
    .mapNotNull { progress ->
      val nextEpisode = progress.episodeNumber + 1
      val total = episodesCountByAnimeId[progress.animeId]
      if (total != null && nextEpisode > total) return@mapNotNull null
      NextUpItem(
        animeId = progress.animeId,
        animeTitle = progress.animeTitle,
        coverImageUrl = progress.coverImageUrl,
        nextEpisodeNumber = nextEpisode,
        totalEpisodes = total,
      )
    }
    .sortedByDescending { item ->
      continueWatching.firstOrNull { it.animeId == item.animeId }?.updatedAtEpochMs ?: 0L
    }

data class HomeUiState(
  val isInitialLoading: Boolean = true,
  val isGenreLoading: Boolean = false,
  val heroItems: List<Anime> = emptyList(),
  val activeHeroIndex: Int = 0,
  val trendingItems: List<Anime> = emptyList(),
  val latestItems: List<Anime> = emptyList(),
  val topRatedItems: List<Anime> = emptyList(),
  val weeklyReleaseItems: List<Anime> = emptyList(),
  val airingItems: List<Anime> = emptyList(),
  val completedItems: List<Anime> = emptyList(),
  val genreFilteredItems: List<Anime> = emptyList(),
  val selectedGenre: AnimeGenreOption = AnimeGenreOption.defaultGenres.first(),
  val continueWatching: List<ContinueWatchingProgress> = emptyList(),
  // 1.0.5: "next up" row — episodes after the last watched one of
  // started anime (see buildNextUpItems). Separate from continue
  // watching: an anime is in exactly one of the two rows.
  val nextUpItems: List<NextUpItem> = emptyList(),
  val watchlistIds: Set<Int> = emptySet(),
  // Feed-level error (shown only when there is nothing to show at all).
  val feedErrorMessage: String? = null,
  // Genre-filter error, kept separate so it never leaks into the feed error UI.
  val genreErrorMessage: String? = null,
  // Section keys ("trending", "latest", "top_rated", "weekly_release",
  // "airing", "completed") whose feed failed while other sections loaded.
  val failedSections: Set<String> = emptySet(),
  // 1.0.17: adults section — manual-only, password-gated. Adult ids
  // never appear in the normal home rows (see HomeViewModel).
  val adultsTrending: List<Anime> = emptyList(),
  val adultsNewest: List<Anime> = emptyList(),
  // 1.0.35: sex-video rows (18+ movies, eight sources merged) — same
  // gate, same manual-only loading as the hentai rows.
  val sexVideoTrending: List<Anime> = emptyList(),
  val sexVideoNewest: List<Anime> = emptyList(),
  // fix235: top-rated sex-video row — same gate, same
  // manual-only loading as the other sex-video rows.
  val sexVideoTopRated: List<Anime> = emptyList(),
  // 1.0.40: "full video 18+" row — FreePornVideos ONLY, its latest
  // feed filtered to the site's own "Full Video" cards.
  val sexVideoFullVideo: List<Anime> = emptyList(),
  // 1.0.42: "Brazzers" studio row — FreePornVideos ONLY, its
  // /networks/brazzers-com/ feed.
  val sexVideoBrazzers: List<Anime> = emptyList(),
  // 1.0.43: which adult side failed to load (a slow proxy times
  // one side out while the other loads) — the section shows a
  // retry state for the failed side instead of hiding its rows.
  val adultsHanimeFailed: Boolean = false,
  val adultsSexVideoFailed: Boolean = false,
  // 1.0.71: the single «کمیک هنتای» row (all comic sources merged,
  // newest first) + its own failure flag for the partial-failed
  // banner. Comic items are not Anime rows and never enter the
  // normal home rows or Continue Watching.
  val adultsComics: List<ComicSummary> = emptyList(),
  val adultsComicsFailed: Boolean = false,
  // 1.0.83: the single animation row (all animation sources
  // merged, newest first) + its partial-failure flag.
  val adultsAnimation: List<Anime> = emptyList(),
  val adultsAnimationFailed: Boolean = false,
  // fix234: separate newest-animation row above the
  // diversity row; empty hides it (no dated fresh cards).
  val adultsAnimationNewest: List<Anime> = emptyList(),
  val adultsStatus: AdultsStatus = AdultsStatus.IDLE,
  val showAdultsPasswordDialog: Boolean = false,
  val adultsPasswordError: AdultsPasswordError? = null,
  // 1.0.6: the dead `playability` map (1.0.2 probe results) was removed
  // here — the probe was deleted in 1.0.4 and nothing read or wrote it.
) {
  val activeHeroAnime: Anime?
    get() = heroItems.getOrNull(activeHeroIndex) ?: heroItems.firstOrNull()

  val activeAmbientColorHex: String?
    get() = activeHeroAnime?.accentColorHex
}

/** 1.0.17: adults-section load state. */
enum class AdultsStatus {
  IDLE,
  CHECKING,
  UNREACHABLE,
  UNLOCKED,
}

/**
 * 1.0.21: adults password field error (the dialog maps it to a string).
 * Only WRONG remains — the password is one fixed password for everyone
 * (AdultPasswordStore), so there is no create/repeat flow and no
 * too-short/mismatch error any more.
 *
 * 1.0.53: subscription keys ([AdultPasswordStore.verifyPasswordOrSubscription])
 * add two outcomes — SUBSCRIPTION_INVALID (the Worker says the key
 * does not exist or is expired; the dialog shows the Worker's exact
 * error text) and UNREACHABLE (no internet / the Worker did not
 * answer; never an invalid key).
 */
enum class AdultsPasswordError {
  WRONG,
  SUBSCRIPTION_INVALID,
  UNREACHABLE,

  /** fix257: too many failed attempts; wait out the cooldown. */
  TOO_MANY_ATTEMPTS,
}
