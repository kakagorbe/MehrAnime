package com.example.domain.model

import androidx.annotation.StringRes
import com.example.R
import com.example.data.remote.streaming.TitleCleaner

enum class AnimeFormat(val raw: String, @StringRes val labelRes: Int) {
  TV("TV", R.string.format_tv),
  TV_SHORT("TV_SHORT", R.string.format_tv_short),
  MOVIE("MOVIE", R.string.format_movie),
  SPECIAL("SPECIAL", R.string.format_special),
  OVA("OVA", R.string.format_ova),
  ONA("ONA", R.string.format_ona),
  MUSIC("MUSIC", R.string.format_music),
  UNKNOWN("UNKNOWN", R.string.format_unknown);

  companion object {
    fun fromRaw(value: String?): AnimeFormat =
      entries.firstOrNull { it.raw.equals(value, ignoreCase = true) } ?: UNKNOWN
  }
}

enum class AnimeStatus(val raw: String, @StringRes val labelRes: Int) {
  RELEASING("RELEASING", R.string.status_releasing),
  FINISHED("FINISHED", R.string.status_finished),
  NOT_YET_RELEASED("NOT_YET_RELEASED", R.string.status_not_yet_released),
  CANCELLED("CANCELLED", R.string.status_cancelled),
  HIATUS("HIATUS", R.string.status_hiatus),
  UNKNOWN("UNKNOWN", R.string.status_unknown);

  companion object {
    fun fromRaw(value: String?): AnimeStatus =
      entries.firstOrNull { it.raw.equals(value, ignoreCase = true) } ?: UNKNOWN
  }
}

enum class AnimeSeason(val raw: String, @StringRes val labelRes: Int) {
  WINTER("WINTER", R.string.season_winter),
  SPRING("SPRING", R.string.season_spring),
  SUMMER("SUMMER", R.string.season_summer),
  FALL("FALL", R.string.season_fall);

  companion object {
    fun fromRaw(value: String?): AnimeSeason? =
      entries.firstOrNull { it.raw.equals(value, ignoreCase = true) }
  }
}

data class NextAiringInfo(
  val episode: Int,
  val airingAtEpochSec: Long,
  // m-D6: null means "unknown", never "airing now" (the old ?: 0L default lied).
  val timeUntilAiringSec: Long?,
)

data class Episode(
  val animeId: Int,
  val episodeNumber: Int,
  val title: String,
  val thumbnailUrl: String? = null,
  val airingAtEpochSec: Long? = null,
  val isAired: Boolean = true,
  val externalSiteUrl: String? = null,
  /**
   * 1.0.2: season this episode belongs to (1-based), when the caller knows
   * it. 1.0.10: the streaming sources carry a real per-episode season
   * ([com.example.data.remote.streaming.StreamLink.seasonNumber] at
   * resolve time, or the download-group derivation in the Animex client
   * at details time) — when neither knows it, this stays null. Null
   * means "unknown", never "season 1". Episode display names stay
   * "قسمت N" — no source provides real Persian episode titles.
   */
  val seasonNumber: Int? = null,
  /**
   * 1.0.12: file size in bytes when the source reports one (Animex
   * download groups carry it; Filmjoo episode entries carry it as a
   * string, parsed by the repository). Null when unknown (Bolbol Jan
   * reports none) — the UI hides the size line then instead of
   * guessing.
   */
  val fileSizeBytes: Long? = null,
)

data class RelatedAnime(
  val id: Int,
  val relationType: String,
  @StringRes val relationLabelRes: Int,
  val title: String,
  val coverImageUrl: String?,
  val format: AnimeFormat,
  val episodesCount: Int?,
  val seasonYear: Int?,
)

/**
 * 1.0.5: one character of an anime, from the Animex `/extras` endpoint
 * (1.0.10; it used to come from AniList `Media.characters`). [role] is
 * the source's role label when it sends one ("MAIN", "SUPPORTING",
 * "BACKGROUND"); [voiceActorName] is the voice actor when the source
 * sends one, otherwise null.
 */
data class AnimeCharacter(
  val id: Int,
  val name: String,
  val nativeName: String? = null,
  val role: String = "SUPPORTING",
  val imageUrl: String? = null,
  val voiceActorName: String? = null,
)

data class Anime(
  val id: Int,
  val idMal: Int? = null,
  val romajiTitle: String,
  val englishTitle: String? = null,
  val nativeTitle: String? = null,
  val displayTitle: String,
  val synonyms: List<String> = emptyList(),
  val description: String? = null,
  val format: AnimeFormat = AnimeFormat.UNKNOWN,
  val status: AnimeStatus = AnimeStatus.UNKNOWN,
  val episodesCount: Int? = null,
  val durationMinutes: Int? = null,
  val season: AnimeSeason? = null,
  val seasonYear: Int? = null,
  val averageScore: Int? = null,
  val popularity: Int = 0,
  val genres: List<String> = emptyList(),
  /**
   * 1.0.15: producing country (Persian name exactly as the source spells
   * it, e.g. "ژاپن") — null when the source never reported one. Only the
   * animex WP country path fills this in; every other mapper leaves it
   * null, and null means "unknown", never a guessed country.
   */
  val countryOfOrigin: String? = null,
  val coverImageUrl: String? = null,
  val bannerImageUrl: String? = null,
  /**
   * fix230: poster URLs for the SAME item from other sources
   * (duplicate search hits, seed card), in fallback order.
   * The card tries [coverImageUrl] first and these only after
   * a real load error, so a dead poster host no longer means
   * a black card while another source's poster was known.
   */
  val posterAlternates: List<String> = emptyList(),
  val accentColorHex: String? = null,
  val nextAiringEpisode: NextAiringInfo? = null,
  val studioName: String? = null,
  val episodes: List<Episode> = emptyList(),
  val relations: List<RelatedAnime> = emptyList(),
  // 1.0.5: characters — empty until the extras fetch fills them in
  // (see AnimeCharacter). 1.0.12: the trailer is gone entirely (Amin
  // asked to remove it) — no trailer field any more.
  val characters: List<AnimeCharacter> = emptyList(),
  /** Exact duration/views when a video source reports them. */
  val durationSeconds: Int? = null,
  val views: Long = 0L,
  /** fix209 workB: sex-video uploader/channel name (enrich). */
  val uploaderName: String? = null,
  /** fix209 workB: sex-video upload date, Unix seconds. */
  val publishedAtUnix: Long? = null,
  /** fix209 workB: trailer/teaser — labelled, never dropped. */
  val isTrailer: Boolean = false,
  /** fix209 workB: premium/paid sex video. */
  val isPremium: Boolean = false,
) {
  /** fix230: poster candidates in try-order (cover, alternates, banner). */
  val posterCandidates: List<String?>
    get() =
      (listOf(coverImageUrl) + posterAlternates + listOf(bannerImageUrl))
        .map { repairStoredPosterUrl(it) }
        .filterNotNull()
        .distinct()

  val titleCandidates: List<String>
    get() =
      buildList {
        englishTitle?.takeIf { it.isNotBlank() }?.let(::add)
        romajiTitle.takeIf { it.isNotBlank() }?.let(::add)
        // m-D11: the native title is a valid search/streaming candidate too.
        nativeTitle?.takeIf { it.isNotBlank() }?.let(::add)
        addAll(synonyms.filter { it.isNotBlank() })
      }.distinct()

  /**
   * 1.0.29: display-only cleaned title — [displayTitle] with its season
   * suffix stripped ([TitleCleaner.cleanTitleForDisplay]: "X Season 2" /
   * "X فصل ۲" / "X 2" all read as "X"). The raw [displayTitle] stays
   * untouched everywhere else: search/matching and the resolve identity
   * proof (`verifyResolvedIdentity`) still use the raw title, where a
   * season marker is load-bearing. The UI renders this; nothing else
   * reads it.
   */
  val cleanTitle: String
    get() = TitleCleaner.cleanTitleForDisplay(displayTitle)
}

data class PagedAnimeResult(
  val items: List<Anime>,
  val currentPage: Int,
  val lastPage: Int,
  val hasNextPage: Boolean,
)
