package com.example.ui.assistant

import com.example.domain.model.Anime
import com.example.domain.model.ComicSummary

/**
 * fix220: the in-app assistant («دستیار مهر»). It creates nothing:
 * it only guides the user around the app and finds real items by
 * calling the EXISTING search/filter of the five sections (anime,
 * hentai, sex-video, animation, comic). The language model lives
 * behind Amin's own Cloudflare Worker (the same subscription
 * Worker); no model key ever ships in the app. The model returns
 * one [AssistantPlan] JSON per turn and the app executes it
 * locally, so every result card is a real catalog item that opens
 * the real details/playback page.
 */
enum class AssistantSection {
  NONE,
  ANIME,
  HENTAI,
  SEX_VIDEO,
  ANIMATION,
  COMIC,
  ;

  val isAdult: Boolean
    get() = this != NONE && this != ANIME

  companion object {
    fun fromRaw(raw: String?): AssistantSection =
      entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
        ?: NONE
  }
}

enum class AssistantAction {
  /** Answer / guide only, no search. */
  GUIDE,

  /** Run a fresh search in [AssistantPlan.section]. */
  SEARCH,

  /**
   * Continue the previous search with a change («کوتاه‌ترش کن»,
   * «یکی دیگه», «غمگین‌تر»). The worker receives the previous plan
   * and returns the full updated plan, so execution is identical
   * to [SEARCH]; the difference is only conversational.
   */
  REFINE,

  /** Ask one short clarifying question, no search yet. */
  CLARIFY,
  ;

  companion object {
    fun fromRaw(raw: String?): AssistantAction =
      entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
        ?: GUIDE
  }
}

/** Where a guide answer can take the user with one tap. */
enum class AssistantDestination {
  NONE,
  HOME,
  ANIME,
  SEARCH,
  ADULT_SEARCH,
  DOWNLOADS,
  LIBRARY,
  SETTINGS,
  COMIC_LIST,
  ;

  companion object {
    fun fromRaw(raw: String?): AssistantDestination =
      entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
        ?: NONE
  }
}

/**
 * One model turn, already parsed. Free natural language in,
 * structured plan out — there are no fixed keywords anywhere:
 * the model maps any wording (Persian, English, Finglish, typos)
 * onto the same filters the search screens use.
 */
data class AssistantPlan(
  val action: AssistantAction = AssistantAction.GUIDE,
  val section: AssistantSection = AssistantSection.NONE,
  /** Title / keyword query in the catalog's own language. */
  val query: String = "",
  /**
   * Genre/tag terms. ANIME: the Persian genre names the sources
   * are keyed by. Adult sections: English tag terms, mapped onto
   * each section's real vocabulary before searching.
   */
  val genres: List<String> = emptyList(),
  /** Sex-video only: English country terms. */
  val countries: List<String> = emptyList(),
  /** Channel / studio / brand names, resolved via the live suggest APIs. */
  val channels: List<String> = emptyList(),
  val year: Int? = null,
  /** RELEASING / FINISHED (anime), ONGOING / COMPLETED (comic). */
  val status: String? = null,
  /** POPULAR / NEWEST / RATING / LATEST, when the user asked. */
  val sort: String? = null,
  /** «کوتاه‌ترش کن» about the item itself, not the reply. */
  val maxDurationMinutes: Int? = null,
  val maxEpisodes: Int? = null,
  val limit: Int = DEFAULT_LIMIT,
  /** Titles already shown that must not come back («یکی دیگه»). */
  val excludeTitles: List<String> = emptyList(),
  /** The assistant's words, in the user's language. */
  val reply: String = "",
  /**
   * The model's running note of the user's taste, updated every
   * turn and sent back on the next one. Session-only: it is never
   * persisted, so adult taste never lands on disk.
   */
  val tasteNote: String = "",
  val navigateTo: AssistantDestination = AssistantDestination.NONE,
) {
  companion object {
    const val DEFAULT_LIMIT = 12
  }
}

/** One result card: a real item from a real section search. */
sealed interface AssistantCard {
  val cardKey: String
  val title: String
  val posterUrl: String?
  val section: AssistantSection

  data class AnimeCard(
    val anime: Anime,
    override val section: AssistantSection,
  ) : AssistantCard {
    override val cardKey: String
      get() = "anime:${section.name}:${anime.id}"
    override val title: String
      get() = anime.displayTitle
    override val posterUrl: String?
      get() = anime.coverImageUrl
  }

  data class ComicCard(
    val comic: ComicSummary,
  ) : AssistantCard {
    override val cardKey: String
      get() = "comic:${comic.id}"
    override val title: String
      get() = comic.title
    override val posterUrl: String?
      get() = comic.coverUrl
    override val section: AssistantSection
      get() = AssistantSection.COMIC
  }
}

enum class AssistantRole { USER, ASSISTANT }

/** One chat bubble; result cards ride on the assistant bubble. */
data class AssistantMessage(
  val id: Long,
  val role: AssistantRole,
  val text: String,
  val cards: List<AssistantCard> = emptyList(),
  /** True when the exact ask was not found and these are nearest. */
  val nearestOnly: Boolean = false,
  val navigateTo: AssistantDestination = AssistantDestination.NONE,
  /** True when the adult gate must open before this can run. */
  val adultLocked: Boolean = false,
  val searchFailed: Boolean = false,
  val noResults: Boolean = false,
  /**
   * fix241: «یکی دیگه» ran out of fresh results in this
   * session — everything matching was already shown.
   */
  val noMoreResults: Boolean = false,
)

data class AssistantUiState(
  val messages: List<AssistantMessage> = emptyList(),
  val input: String = "",
  val isThinking: Boolean = false,
  val isSearching: Boolean = false,
  /** Worker not activated yet / unreachable: honest banner. */
  val workerUnavailable: Boolean = false,
  /**
   * fix225: live adult gate state for rendering. Adult cards and
   * the comic-list go button hide the moment this is false, so a
   * subscription expiring mid-session never leaves adult posters
   * or a working adult entry in the chat.
   */
  val adultUnlocked: Boolean = false,
)
