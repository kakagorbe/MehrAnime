package com.example.ui.assistant

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.remote.adult.AdultPasswordStore
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.ComicRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * fix220: assistant conversation state. Created only when the
 * assistant page opens and idle otherwise — no background work,
 * no polling, nothing runs while the page is closed, so app size
 * and speed elsewhere are untouched. The conversation, the taste
 * note and the last plan live in memory for the session, which is
 * what lets «کوتاه‌ترش کن» / «یکی دیگه» continue the same thread.
 *
 * Adult rule: an adult-section plan runs only when the adults
 * section is already unlocked in this session (the same password
 * / subscription gate as everywhere else). Locked turns get a
 * message with a button into the existing gate; the assistant
 * never asks for or stores the password itself.
 */
class AssistantViewModel(
  private val animeRepository: AnimeRepository,
  private val comicRepository: ComicRepository,
  private val adultPasswordStore: AdultPasswordStore,
  private val client: AssistantClient = AssistantClient(),
) : ViewModel() {

  private val engine = AssistantSearchEngine(animeRepository, comicRepository)

  private val _uiState =
    MutableStateFlow(AssistantUiState(adultUnlocked = adultUnlocked))
  val uiState: StateFlow<AssistantUiState> = _uiState.asStateFlow()

  private var nextId = 1L
  private var tasteNote: String = ""
  private var lastPlan: AssistantPlan? = null
  private var turnJob: Job? = null

  /**
   * fix241: titles already shown in this assistant session, per
   * section, so «یکی دیگه» / «بازم پیدا کن» never repeats the
   * same cards. Session-only by construction: it lives in this
   * ViewModel's memory and is never persisted. Closing the app
   * kills the process, leaving the assistant pops its nav
   * destination and clears this ViewModel, and the chat reset
   * button clears it in [clearConversation] — all three wipe it.
   * Per-section keys keep sections isolated: anime titles never
   * exclude adult results or the other way round.
   */
  private val shownTitles =
    mutableMapOf<AssistantSection, LinkedHashSet<String>>()

  /** True while the adults gate is open in this session. */
  val adultUnlocked: Boolean
    get() = adultPasswordStore.isUnlockedThisSession

  fun onInputChange(value: String) {
    _uiState.update { it.copy(input = value) }
  }

  fun send() {
    val text = _uiState.value.input.trim()
    if (text.isEmpty() || _uiState.value.isThinking) return
    refreshAdultGate()
    _uiState.update {
      it.copy(
        input = "",
        isThinking = true,
        workerUnavailable = false,
        messages =
          it.messages +
            AssistantMessage(
              id = nextId++,
              role = AssistantRole.USER,
              text = text,
            ),
      )
    }
    turnJob?.cancel()
    turnJob =
      viewModelScope.launch {
        // fix257: this turn's own job, so the catch/finally
        // below can tell "still my turn" from "a newer turn
        // replaced me" (turnJob alone cannot: it is this job,
        // still active, while an exception unwinds).
        val selfJob = coroutineContext[Job]
        val history = _uiState.value.messages
        try {
          // fix242: right after a fixed-password (admin key)
          // unlock the assistant token may still be fetching in
          // the background; wait briefly so this first turn is
          // already authorized instead of answering locked.
          if (adultUnlocked && adultPasswordStore.assistantToken == null) {
            adultPasswordStore.awaitAssistantToken()
          }
        when (
          val outcome =
            client.chat(
              history = history,
              tasteNote = tasteNote,
              lastPlan = lastPlan,
              adultUnlocked = adultUnlocked,
              assistantToken = adultPasswordStore.assistantToken,
            )
        ) {
          is AssistantClient.Outcome.Plan -> handlePlan(outcome.plan)
          AssistantClient.Outcome.NotActivated,
          AssistantClient.Outcome.Unreachable ->
            _uiState.update {
              it.copy(isThinking = false, workerUnavailable = true)
            }
        }
        } catch (cancelled: CancellationException) {
          // fix228: user pressed cancel — keep their message,
          // drop the spinner, deliver nothing late.
          if (isActive) throw cancelled
          // Only clear the spinner if no newer turn replaced us.
          if (turnJob?.isActive != true) {
            _uiState.update {
              it.copy(isThinking = false, isSearching = false)
            }
          }
        } catch (_: Exception) {
          // fix257: a non-cancellation failure anywhere in the
          // turn (client, plan handling, search) must never crash
          // the app or leave the spinner stuck — show the same
          // honest unavailable state an unreachable Worker gets.
          if (turnJob === selfJob || turnJob?.isActive != true) {
            _uiState.update {
              it.copy(
                isThinking = false,
                isSearching = false,
                workerUnavailable = true,
              )
            }
          }
        } finally {
          // fix257: whatever happened, a finished turn never
          // leaves the thinking/searching flags on. A newer turn
          // (turnJob replaced and active) owns the flags instead.
          if (turnJob === selfJob || turnJob?.isActive != true) {
            _uiState.update {
              if (it.isThinking || it.isSearching) {
                it.copy(isThinking = false, isSearching = false)
              } else {
                it
              }
            }
          }
        }
      }
  }

  /** fix228: stop the current turn without clearing the chat. */
  fun cancelTurn() {
    turnJob?.cancel()
    _uiState.update { it.copy(isThinking = false, isSearching = false) }
  }

  private suspend fun handlePlan(plan: AssistantPlan) {
    if (plan.tasteNote.isNotBlank()) tasteNote = plan.tasteNote
    val wantsSearch =
      (plan.action == AssistantAction.SEARCH ||
        plan.action == AssistantAction.REFINE) &&
        plan.section != AssistantSection.NONE
    if (!wantsSearch) {
      // fix225: the model output is never trusted with the adult
      // gate. A guide plan pointing at the comic list (an adult
      // section with no gate of its own) while locked becomes the
      // same locked message a locked search gets.
      if (plan.navigateTo == AssistantDestination.COMIC_LIST &&
        !adultUnlocked
      ) {
        appendAssistant(
          text = plan.reply,
          navigateTo = AssistantDestination.ADULT_SEARCH,
          adultLocked = true,
        )
      } else {
        appendAssistant(
          text = plan.reply,
          navigateTo = plan.navigateTo,
        )
      }
      _uiState.update { it.copy(isThinking = false) }
      return
    }
    if (plan.section.isAdult && !adultUnlocked) {
      appendAssistant(
        text = plan.reply,
        navigateTo = AssistantDestination.ADULT_SEARCH,
        adultLocked = true,
      )
      _uiState.update { it.copy(isThinking = false) }
      return
    }
    // fix241: a refine («یکی دیگه») or a repeat of the same
    // search («بازم پیدا کن», which the model may return as a
    // fresh SEARCH with the same terms) excludes every title
    // already shown in this section during this session. A
    // genuinely new search is not filtered by old results.
    val previous = lastPlan
    val sameSearch =
      previous != null &&
        previous.section == plan.section &&
        previous.query.equals(plan.query, ignoreCase = true) &&
        previous.genres.map { it.lowercase() }.toSet() ==
          plan.genres.map { it.lowercase() }.toSet() &&
        previous.countries.map { it.lowercase() }.toSet() ==
          plan.countries.map { it.lowercase() }.toSet() &&
        previous.channels.map { it.lowercase() }.toSet() ==
          plan.channels.map { it.lowercase() }.toSet()
    val sessionExclusions =
      if (plan.action == AssistantAction.REFINE || sameSearch) {
        shownTitles[plan.section].orEmpty()
      } else {
        emptySet()
      }
    val effectivePlan =
      if (sessionExclusions.isEmpty()) {
        plan
      } else {
        plan.copy(
          excludeTitles =
            (plan.excludeTitles + sessionExclusions).distinct(),
        )
      }
    lastPlan = plan
    _uiState.update { it.copy(isSearching = true) }
    val outcome = engine.execute(effectivePlan)
    // fix225: the subscription can expire during a long search;
    // adult cards are only delivered while the gate is still open.
    val gateStillOpen = !plan.section.isAdult || adultUnlocked
    refreshAdultGate()
    _uiState.update { it.copy(isThinking = false, isSearching = false) }
    // fix241: only cards the user actually saw are remembered.
    if (gateStillOpen && outcome.cards.isNotEmpty()) {
      rememberShown(plan.section, outcome.cards)
    }
    appendAssistant(
      text = plan.reply,
      cards = if (gateStillOpen) outcome.cards else emptyList(),
      adultLocked = !gateStillOpen,
      nearestOnly = outcome.nearestOnly,
      navigateTo = plan.navigateTo,
      searchFailed = outcome.failed,
      noResults = outcome.cards.isEmpty() && !outcome.failed &&
        sessionExclusions.isEmpty(),
      // fix241: fresh results ran out — say so honestly instead
      // of repeating old cards or pretending nothing exists.
      noMoreResults = outcome.cards.isEmpty() && !outcome.failed &&
        sessionExclusions.isNotEmpty(),
    )
  }

  /**
   * fix241: remember every title variant of the shown cards
   * (display / romaji / english / native / synonyms) so the
   * same item cannot slip back under another title. Capped so
   * a long session cannot grow without bound; oldest go first.
   */
  private fun rememberShown(
    section: AssistantSection,
    cards: List<AssistantCard>,
  ) {
    val shown = shownTitles.getOrPut(section) { LinkedHashSet() }
    for (card in cards) {
      when (card) {
        is AssistantCard.AnimeCard -> {
          val anime = card.anime
          shown.addAll(
            listOfNotNull(
              anime.displayTitle, anime.romajiTitle,
              anime.englishTitle, anime.nativeTitle,
            ) + anime.synonyms,
          )
        }
        is AssistantCard.ComicCard -> shown.add(card.title)
      }
    }
    while (shown.size > MAX_SHOWN_TITLES_PER_SECTION) {
      shown.remove(shown.first())
    }
  }

  private fun appendAssistant(
    text: String,
    cards: List<AssistantCard> = emptyList(),
    nearestOnly: Boolean = false,
    navigateTo: AssistantDestination = AssistantDestination.NONE,
    adultLocked: Boolean = false,
    searchFailed: Boolean = false,
    noResults: Boolean = false,
    noMoreResults: Boolean = false,
  ) {
    _uiState.update {
      it.copy(
        messages =
          it.messages +
            AssistantMessage(
              id = nextId++,
              role = AssistantRole.ASSISTANT,
              text = text,
              cards = cards,
              nearestOnly = nearestOnly,
              navigateTo = navigateTo,
              adultLocked = adultLocked,
              searchFailed = searchFailed,
              noResults = noResults,
              noMoreResults = noMoreResults,
            ),
      )
    }
  }

  fun clearConversation() {
    turnJob?.cancel()
    tasteNote = ""
    lastPlan = null
    // fix241: chat reset also wipes the shown-title memory.
    shownTitles.clear()
    _uiState.value = AssistantUiState(adultUnlocked = adultUnlocked)
  }

  /**
   * fix225 + fix227: syncs the rendered gate state with the live
   * session. Locked: adult cards stay in history but never render
   * (the screen filters them while [AssistantUiState.adultUnlocked]
   * is false and re-checks the gate live at tap time), and their
   * messages are flagged locked. Unlocked again: the locked flag
   * is cleared, so the cards and the go-button come back instead
   * of staying hidden forever. Called on send, after a search,
   * on ON_RESUME and periodically while the page is open
   * (subscription expiry mid-page).
   */
  fun refreshAdultGate() {
    val unlocked = adultUnlocked
    _uiState.update { state ->
      if (unlocked) {
        state.copy(
          adultUnlocked = true,
          messages = state.messages.map { message ->
            if (message.adultLocked) {
              message.copy(adultLocked = false)
            } else {
              message
            }
          },
        )
      } else {
        state.copy(
          adultUnlocked = false,
          messages = state.messages.map { message ->
            if (message.cards.any { it.section.isAdult } &&
              !message.adultLocked
            ) {
              message.copy(adultLocked = true)
            } else {
              message
            }
          },
        )
      }
    }
  }

  companion object {
    /** fix241: bound on remembered titles per section. */
    private const val MAX_SHOWN_TITLES_PER_SECTION = 600
  }

  class Factory(
    private val animeRepository: AnimeRepository,
    private val comicRepository: ComicRepository,
    private val adultPasswordStore: AdultPasswordStore,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(AssistantViewModel::class.java)) {
        return AssistantViewModel(
          animeRepository,
          comicRepository,
          adultPasswordStore,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
