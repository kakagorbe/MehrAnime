package com.example.ui.search

import com.example.data.remote.adult.AdultChannelOption
import com.example.data.remote.adult.AdultGenreCount
import com.example.data.remote.adult.AnimationVocabularyOption
import com.example.data.remote.adult.SexVideoGenres
import com.example.data.remote.adult.SexVideoSource
import com.example.domain.model.Anime

/** 1.0.35: which side of the adults search is showing. */
enum class AdultSearchTab {
  HENTAI,
  SEX_VIDEO,
  // 1.0.71: «کمیک هنتای» — its own ViewModel/filters/results
  // (ComicBrowseViewModel); the Anime-shaped state below is never
  // used for comics.
  COMIC,
  // Animation is its own tab with its own sources/vocabulary;
  // it never mixes into hentai search.
  ANIMATION,
}

/**
 * 1.0.23: adults search state. The screen is a separate, locked
 * entry in the Search screen — adult titles NEVER mix into main
 * search results, home, library, continue-watching or history.
 *
 * [genreCounts] covers the WHOLE Hanime catalog (not just the
 * filtered results), sorted by frequency — the filter popup always
 * shows every real genre with its true count. [results] are real
 * catalog titles only. Blank query + no genres shows the whole
 * catalog by views, 20 titles at a time ([hasMoreResults] tells
 * the screen there is another page to append).
 *
 * 1.0.59: the hentai tab is now multi-source — after the Hanime
 * rows, the six fallback sources search in parallel and append
 * their episode rows (one row per episode, minted fallback ids
 * with a registry entry behind them, so details and playback
 * open). A blank query or a genre filter stays Hanime-only.
 *
 * 1.0.35: the [SEX_VIDEO] tab searches the eight sex-video sources
 * instead. Its genre list is the fixed proven vocabulary
 * ([SexVideoGenres.GENRES] — no counts, so the sheet shows no
 * counts there), and its country list is the 18 proven nationality
 * terms ([SexVideoGenres.COUNTRIES]). Hentai has NO country
 * dimension (the live Hanime catalog carries zero nationality
 * tags), so the country group only ever appears on the sex-video
 * tab — never faked for hentai. Each tab keeps its own query,
 * genres and countries; switching tabs re-runs the search for the
 * newly shown side.
 */
/**
 * fix209 workA: why a search ended with nothing to show, so the
 * screen never calls a dead source / banned channel "no results".
 * UNREACHABLE = the old VPN hint; ALL_SOURCES_FAILED = every
 * picked sex-video source errored or timed out;
 * CHANNEL_UNAVAILABLE = every picked channel listing failed
 * (banned / removed / unreachable — indistinguishable, said so).
 */
enum class AdultSearchErrorKind {
  NONE,
  UNREACHABLE,
  ALL_SOURCES_FAILED,
  CHANNEL_UNAVAILABLE,
}

data class AdultSearchUiState(
  val query: String = "",
  val selectedGenres: Set<String> = emptySet(),
  val draftGenres: Set<String> = emptySet(),
  val genreSearchQuery: String = "",
  val isFilterPopupOpen: Boolean = false,
  val isLoading: Boolean = false,
  val isCatalogLoading: Boolean = true,
  val results: List<Anime> = emptyList(),
  val hasMoreResults: Boolean = false,
  val genreCounts: List<AdultGenreCount> = emptyList(),
  val isUnreachable: Boolean = false,
  val errorKind: AdultSearchErrorKind = AdultSearchErrorKind.NONE,
  // 1.0.35: sex-video tab state.
  val tab: AdultSearchTab = AdultSearchTab.HENTAI,
  val selectedCountries: Set<String> = emptySet(),
  val draftCountries: Set<String> = emptySet(),
  val countrySearchQuery: String = "",
  // 1.0.35: per-tab saved selections — switching tabs saves the
  // current tab's filters here and restores the other tab's, so the
  // two vocabularies never leak into each other.
  val savedHentaiGenres: Set<String> = emptySet(),
  val savedSexVideoGenres: Set<String> = emptySet(),
  val savedSexVideoCountries: Set<String> = emptySet(),
  // 1.0.40: sex-video source picker — the picked sources (empty =
  // all eight, the default). Draft until Apply, like genres and
  // countries; saved per tab like the other filters. The hentai tab
  // has NO source picker: all seven hentai sources are always
  // searched together (1.0.59), so there is nothing to pick there.
  val selectedSources: Set<SexVideoSource> = emptySet(),
  val draftSources: Set<SexVideoSource> = emptySet(),
  val savedSexVideoSources: Set<SexVideoSource> = emptySet(),
  // Animation vocabulary state. Keys stay in the shared
  // selected/draft genre sets for badges and chips; the maps
  // retain each option's serving metadata.
  val selectedAnimationOptions: Map<String, AnimationVocabularyOption> =
    emptyMap(),
  val draftAnimationOptions: Map<String, AnimationVocabularyOption> =
    emptyMap(),
  val savedAnimationGenres: Set<String> = emptySet(),
  val savedAnimationOptions: Map<String, AnimationVocabularyOption> =
    emptyMap(),
  val animationPopularOptions: List<AnimationVocabularyOption> =
    emptyList(),
  val animationVocabularySuggestions: List<AnimationVocabularyOption> =
    emptyList(),
  val animationVocabularyQuery: String = "",
  val isAnimationVocabularyLoading: Boolean = false,
  // fix199 work8: channel/creator filter, one «چنل» group per
  // tab (Hanime brands / sex-video channels / animation
  // creators). Draft until Apply, saved per tab like genres;
  // several picked channels union. Vocabularies are fetched
  // once when the sheet opens and searched locally inside the
  // trigger group; hentai brands ride the catalog outcome
  // ([brandCounts]) and need no fetch.
  val selectedChannels: Set<AdultChannelOption> = emptySet(),
  val draftChannels: Set<AdultChannelOption> = emptySet(),
  val savedHentaiChannels: Set<AdultChannelOption> = emptySet(),
  val savedSexVideoChannels: Set<AdultChannelOption> = emptySet(),
  val savedAnimationChannels: Set<AdultChannelOption> = emptySet(),
  val brandCounts: List<AdultGenreCount> = emptyList(),
  val sexChannelVocabulary: List<AdultChannelOption> = emptyList(),
  val animationChannelVocabulary: List<AdultChannelOption> =
    emptyList(),
  val isChannelVocabularyLoading: Boolean = false,
  // fix203: live channel/model search inside the filter —
  // typed query, merged cache+live suggestions (cache sample
  // preferred on dedupe), and its loading flag. The base
  // vocabularies above are never polluted by suggestions.
  val channelQuery: String = "",
  val channelSuggestions: List<AdultChannelOption> = emptyList(),
  val isChannelSuggestLoading: Boolean = false,
  // fix203: Oppai studios merged into the hentai channel group.
  val oppaiStudioVocabulary: List<AdultChannelOption> = emptyList(),
) {
  /** How many genres are active — the badge on the filter icon. */
  val activeGenreCount: Int
    get() = selectedGenres.size

  /**
   * 1.0.40: true when the sex-video source filter restricts the
   * search — a non-empty subset of the eight sources. Empty means
   * all sources (the default, no restriction); picking all eight
   * explicitly is normalised back to empty on Apply.
   */
  val isSourceFilterActive: Boolean
    get() = selectedSources.isNotEmpty() && selectedSources.size < SexVideoSource.entries.size

  /** 1.0.35: genres + countries active — the badge on the filter icon. */
  val activeFilterCount: Int
    get() =
      selectedGenres.size + selectedCountries.size +
        selectedChannels.size +
        if (isSourceFilterActive) 1 else 0

  /** 1.0.35: the fixed proven sex-video genre keys for the sheet. */
  val sexVideoGenreKeys: List<String>
    get() = SexVideoGenres.GENRES.map { it.key }
}
