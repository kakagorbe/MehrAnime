package com.example.ui.assistant

import com.example.data.remote.adult.AdultChannelOption
import com.example.data.remote.adult.AnimationVocabularyOption
import com.example.data.remote.adult.SexVideoGenres
import com.example.data.remote.common.NetworkResult
import com.example.domain.model.Anime
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicSort
import com.example.domain.model.ComicStatus
import com.example.domain.model.ComicTagGroup
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.ComicRepository
import com.example.ui.home.AnimeGenreOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * fix220: executes an [AssistantPlan] against the EXISTING search
 * and filter machinery of all five sections — the same repository
 * calls the search screens make, with the same vocabularies:
 *
 * - ANIME: [AnimeRepository.searchAnime] / browseAnime with the
 *   Persian genre names, year and status filters.
 * - HENTAI: [AnimeRepository.searchAdultCatalog] (Hanime catalog,
 *   genre + brand + studio) plus [AnimeRepository.searchHentaiFallbacks]
 *   for name queries, exactly like the adults search tab.
 * - SEX_VIDEO: [AnimeRepository.searchSexVideoCatalog] with
 *   [SexVideoGenres] keys, country terms and live channel suggest.
 * - ANIMATION: [AnimeRepository.searchAnimationCatalog] with
 *   vocabulary options resolved through the live vocabulary APIs.
 * - COMIC: [ComicRepository.search] with [ComicFilters] whose
 *   genre options come from the merged comic vocabulary;
 *   fix252: plan channels resolve onto the vocabulary's
 *   ARTIST / GROUP / PARODY dimensions and ride the same
 *   filters.genres set the comic search screen uses.
 *
 * Exact first, nearest after: results are re-ranked by title
 * similarity to the query (exact title on top). When a filtered
 * search comes back empty the filters relax step by step
 * (channels, then countries, then genres, then the query itself
 * shortens) and the outcome is flagged [Outcome.nearestOnly] so
 * the chat can say honestly that these are the closest matches.
 * Nothing is invented: every card is a real search hit.
 */
class AssistantSearchEngine(
  private val animeRepository: AnimeRepository,
  private val comicRepository: ComicRepository,
) {

  data class Outcome(
    val cards: List<AssistantCard>,
    val nearestOnly: Boolean,
    val failed: Boolean = false,
  )

  suspend fun execute(plan: AssistantPlan): Outcome =
    try {
      when (plan.section) {
        AssistantSection.ANIME -> searchAnimeSection(plan)
        AssistantSection.HENTAI -> searchHentaiSection(plan)
        AssistantSection.SEX_VIDEO -> searchSexVideoSection(plan)
        AssistantSection.ANIMATION -> searchAnimationSection(plan)
        AssistantSection.COMIC -> searchComicSection(plan)
        AssistantSection.NONE -> Outcome(emptyList(), nearestOnly = false)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      Outcome(emptyList(), nearestOnly = false, failed = true)
    }

  // ---------- ANIME ----------

  private suspend fun searchAnimeSection(plan: AssistantPlan): Outcome {
    val genres = mapAnimeGenres(plan.genres)
    val status = plan.status?.uppercase()?.takeIf {
      it == "RELEASING" || it == "FINISHED"
    }
    val attempts =
      listOf(
        Attempt(plan.query, genres, plan.year, status),
        Attempt(plan.query, genres, null, status),
        Attempt(plan.query, emptyList(), null, null),
        Attempt(shortenQuery(plan.query), emptyList(), null, null),
        Attempt("", genres, plan.year, status),
      ).distinct()
    var relaxed = false
    // fix227: if EVERY attempt errored, that is a network failure
    // ("search could not reach the sources"), not "nothing found".
    var attempted = 0
    var errored = 0
    for ((index, attempt) in attempts.withIndex()) {
      // The first blank attempt still runs: an empty query means
      // browse (newest / most popular), in source order.
      if (index > 0 && attempt.query.isBlank() &&
        attempt.genres.isEmpty() && attempt.year == null &&
        attempt.status == null
      ) {
        continue
      }
      attempted++
      val items = fetchAnime(attempt, plan)
      if (items == null) {
        errored++
        relaxed = true
        continue
      }
      val cards = rankAnime(items, plan, AssistantSection.ANIME)
      if (cards.isNotEmpty()) {
        return Outcome(cards, nearestOnly = relaxed || !isExact(plan, cards))
      }
      relaxed = true
    }
    return Outcome(
      emptyList(),
      nearestOnly = true,
      failed = attempted > 0 && errored == attempted,
    )
  }

  private data class Attempt(
    val query: String,
    val genres: List<String>,
    val year: Int?,
    val status: String?,
  )

  /** Null on a source error (distinct from a successful empty page). */
  private suspend fun fetchAnime(attempt: Attempt, plan: AssistantPlan): List<Anime>? {
    val sort =
      when (plan.sort?.uppercase()) {
        "RATING", "POPULAR" -> listOf("SCORE_DESC")
        "LATEST", "NEWEST" -> listOf("START_DATE_DESC")
        else -> null
      }
    val result =
      if (attempt.query.isNotBlank()) {
        animeRepository.searchAnime(
          query = attempt.query,
          genres = attempt.genres.ifEmpty { null },
          status = attempt.status,
          seasonYear = attempt.year,
          sort = sort,
          page = 1,
        )
      } else {
        animeRepository.browseAnime(
          sort = sort ?: listOf("POPULARITY_DESC"),
          status = attempt.status,
          seasonYear = attempt.year,
          genres = attempt.genres.ifEmpty { null },
          page = 1,
        )
      }
    return when (result) {
      is NetworkResult.Success -> result.data.items
      is NetworkResult.Error -> null
    }
  }

  /** Model genre words (any language) -> Persian source names. */
  private fun mapAnimeGenres(raw: List<String>): List<String> {
    if (raw.isEmpty()) return emptyList()
    val known =
      AnimeGenreOption.defaultGenres.mapNotNull { it.genreName }
    val englishToPersian =
      mapOf(
        "action" to "اکشن", "romance" to "عاشقانه",
        "fantasy" to "فانتزی", "adventure" to "ماجراجویی",
        "drama" to "درام", "comedy" to "کمدی",
        "sci-fi" to "علمی‌تخیلی", "science fiction" to "علمی‌تخیلی",
        "horror" to "ترسناک", "mystery" to "معمایی",
        "sports" to "ورزشی", "thriller" to "هیجان‌انگیز",
        "ecchi" to "اچی", "mecha" to "مکا",
        "music" to "موسیقی", "psychological" to "روانشناختی",
        "slice of life" to "برش زندگی",
        "supernatural" to "فراطبیعی",
        "magical girl" to "دختر جادویی", "mahou shoujo" to "دختر جادویی",
      )
    return raw.mapNotNull { term ->
      val t = term.trim()
      known.firstOrNull { it.equals(t, ignoreCase = true) }
        ?: englishToPersian[t.lowercase()]
        ?: known.firstOrNull { normalize(it).contains(normalize(t)) }
    }.distinct()
  }

  // ---------- HENTAI ----------

  private suspend fun searchHentaiSection(plan: AssistantPlan): Outcome {
    // First call learns the live Hanime vocabulary (genre + brand
    // counts cover the whole catalog), then the model's terms are
    // mapped onto real tags/brands and the real filtered search
    // runs. The catalog is cached, so the second call is cheap.
    val probe =
      animeRepository.searchAdultCatalog(
        query = plan.query,
        genres = emptySet(),
      )
    val probeData = (probe as? NetworkResult.Success)?.data
    if (probeData == null) {
      // fix252: Hanime catalog asleep must not kill the
      // search — the six hentai fallback sources still run
      // on the name query, exactly like the adults search
      // tab's second phase. Genre/brand terms cannot be
      // mapped without the live vocabulary, so these are
      // honestly nearest matches; a blank query has no
      // fallback search to run and stays a failure.
      if (plan.query.isBlank()) {
        return Outcome(emptyList(), nearestOnly = true, failed = true)
      }
      val fallbacks =
        try {
          animeRepository.searchHentaiFallbacks(
            plan.query,
            emptyList(),
          )
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          return Outcome(
            emptyList(),
            nearestOnly = true,
            failed = true,
          )
        }
      val cards = rankAnime(fallbacks, plan, AssistantSection.HENTAI)
      return Outcome(
        cards,
        nearestOnly = true,
        failed = cards.isEmpty(),
      )
    }
    val genreTags =
      mapTerms(
        expandGenreTerms(plan.genres, AssistantSection.HENTAI),
        probeData.genreCounts.map { it.tag },
      ).toSet()
    val brandNames =
      mapTerms(plan.channels, probeData.brandCounts.map { it.tag }).toSet()
    val studioNames =
      if (plan.channels.isEmpty()) {
        emptySet()
      } else {
        val studios =
          runCatching { animeRepository.hentaiStudioVocabulary() }
            .getOrDefault(emptyList())
        mapTerms(plan.channels, studios.map { it.label }).toSet()
      }
    var relaxed = false
    var results: List<Anime> = emptyList()
    if (genreTags.isNotEmpty() || brandNames.isNotEmpty() ||
      studioNames.isNotEmpty()
    ) {
      val filtered =
        animeRepository.searchAdultCatalog(
          query = plan.query,
          genres = genreTags,
          brands = brandNames,
          studios = studioNames,
        )
      results =
        (filtered as? NetworkResult.Success)?.data?.results.orEmpty()
      if (results.isEmpty() && plan.query.isNotBlank() &&
        genreTags.isNotEmpty()
      ) {
        // fix255: title + genre proved nothing; the genre the
        // user asked for runs alone before plain title results.
        val genreOnly =
          animeRepository.searchAdultCatalog(
            query = "",
            genres = genreTags,
            brands = brandNames,
            studios = studioNames,
          )
        results =
          (genreOnly as? NetworkResult.Success)?.data?.results.orEmpty()
      }
      if (results.isEmpty()) relaxed = true
    }
    if (results.isEmpty()) {
      results = probeData.results
    }
    var fallbackFailed = false
    if (plan.query.isNotBlank() && genreTags.isEmpty() &&
      brandNames.isEmpty() && studioNames.isEmpty()
    ) {
      // Same second phase as the adults search tab: the six
      // fallback sources append their episode rows.
      val fallbacks =
        try {
          animeRepository.searchHentaiFallbacks(plan.query, results)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          fallbackFailed = true
          emptyList()
        }
      results = results + fallbacks
    }
    val cards = rankAnime(results, plan, AssistantSection.HENTAI)
    return Outcome(
      cards,
      nearestOnly = relaxed || (cards.isNotEmpty() && !isExact(plan, cards)),
      // fix227: catalog gave nothing and the fallback sources
      // could not be reached either — a failure, not no-results.
      failed = cards.isEmpty() && fallbackFailed,
    )
  }

  // ---------- SEX VIDEO ----------

  private suspend fun searchSexVideoSection(plan: AssistantPlan): Outcome {
    val genreKeys =
      mapTerms(
        expandGenreTerms(plan.genres, AssistantSection.SEX_VIDEO),
        SexVideoGenres.GENRES.map { it.key },
      ).toSet()
    val countryTerms =
      plan.countries.mapNotNull { term ->
        SexVideoGenres.COUNTRIES.firstOrNull {
          it.term.equals(term.trim(), ignoreCase = true) ||
            it.persianName == term.trim()
        }?.term
      }.toSet()
    val channels = resolveChannels(plan.channels) { name ->
      animeRepository.suggestSexVideoChannels(name)
    }
    val attempts =
      listOf(
        Triple(plan.query, genreKeys, countryTerms) to channels,
        Triple(plan.query, genreKeys, countryTerms) to
          emptySet<AdultChannelOption>(),
        Triple(plan.query, genreKeys, emptySet<String>()) to
          emptySet<AdultChannelOption>(),
        // fix255: genre-only before the genre is dropped.
        Triple("", genreKeys, countryTerms) to
          emptySet<AdultChannelOption>(),
        Triple(plan.query, emptySet<String>(), emptySet<String>()) to
          emptySet<AdultChannelOption>(),
        Triple(shortenQuery(plan.query), emptySet<String>(),
          emptySet<String>()) to emptySet<AdultChannelOption>(),
      ).distinct()
    var relaxed = false
    var attempted = 0
    var errored = 0
    for ((index, attempt) in attempts.withIndex()) {
      val (triple, attemptChannels) = attempt
      val (query, genres, countries) = triple
      if (index > 0 && query.isBlank() && genres.isEmpty() &&
        countries.isEmpty() && attemptChannels.isEmpty()
      ) {
        continue
      }
      attempted++
      val result =
        animeRepository.searchSexVideoCatalog(
          query = query,
          genres = genres,
          countries = countries,
          channels = attemptChannels,
        )
      val success = result as? NetworkResult.Success
      if (success == null) {
        errored++
        relaxed = true
        continue
      }
      val items = success.data.results
      val cards = rankAnime(items, plan, AssistantSection.SEX_VIDEO)
      if (cards.isNotEmpty()) {
        return Outcome(cards, nearestOnly = relaxed || !isExact(plan, cards))
      }
      relaxed = true
    }
    return Outcome(
      emptyList(),
      nearestOnly = true,
      failed = attempted > 0 && errored == attempted,
    )
  }

  // ---------- ANIMATION ----------

  private suspend fun searchAnimationSection(plan: AssistantPlan): Outcome {
    // fix258: vocabulary and channel resolution are independent
    // network work; run them together, not one after the other.
    val (options, channels) =
      coroutineScope {
        val optionsJob =
          async {
            resolveAnimationOptions(
              expandGenreTerms(plan.genres, AssistantSection.ANIMATION),
            )
          }
        val channelsJob =
          async {
            resolveChannels(plan.channels) { name ->
              animeRepository.suggestAnimationChannels(name)
            }
          }
        optionsJob.await() to channelsJob.await()
      }
    val attempts =
      listOf(
        Triple(plan.query, options, channels),
        Triple(plan.query, options, emptySet<AdultChannelOption>()),
        // fix255: the genre the user asked for outranks the
        // franchise/title words — genre-only runs before the
        // genre is dropped, so «teen titans + futanari» with no
        // proven intersection still answers with futanari.
        Triple(
          "",
          options,
          emptySet<AdultChannelOption>(),
        ),
        Triple(
          plan.query,
          emptyList<AnimationVocabularyOption>(),
          emptySet<AdultChannelOption>(),
        ),
        Triple(
          shortenQuery(plan.query),
          emptyList<AnimationVocabularyOption>(),
          emptySet<AdultChannelOption>(),
        ),
      ).distinct()
    var relaxed = false
    var attempted = 0
    var errored = 0
    for ((index, attempt) in attempts.withIndex()) {
      val (query, selected, attemptChannels) = attempt
      if (index > 0 && query.isBlank() && selected.isEmpty() &&
        attemptChannels.isEmpty()
      ) {
        continue
      }
      attempted++
      val result =
        animeRepository.searchAnimationCatalog(
          query = query,
          selected = selected,
          page = 1,
          channels = attemptChannels,
        )
      val success = result as? NetworkResult.Success
      if (success == null) {
        errored++
        relaxed = true
        continue
      }
      val items = success.data.results
      val cards = rankAnime(items, plan, AssistantSection.ANIMATION)
      if (cards.isNotEmpty()) {
        return Outcome(cards, nearestOnly = relaxed || !isExact(plan, cards))
      }
      relaxed = true
    }
    return Outcome(
      emptyList(),
      nearestOnly = true,
      failed = attempted > 0 && errored == attempted,
    )
  }

  private suspend fun resolveAnimationOptions(
    terms: List<String>,
  ): List<AnimationVocabularyOption> {
    if (terms.isEmpty()) return emptyList()
    val popular =
      runCatching { animeRepository.popularAnimationVocabulary() }
        .getOrDefault(emptyList())
    // fix258: each term resolves independently (vocabulary
    // search, then live suggest); terms used to wait for each
    // other one by one. Parallel now, term order preserved.
    val resolved =
      coroutineScope {
        terms.map { term ->
          async {
            val fromPopular =
              popular.firstOrNull {
                it.key.equals(term.trim(), ignoreCase = true) ||
                  it.label.equals(term.trim(), ignoreCase = true) ||
                  it.aliases.any { alias ->
                    alias.equals(term.trim(), ignoreCase = true)
                  }
              }
            if (fromPopular != null) {
              fromPopular
            } else {
              val found =
                runCatching {
                  animeRepository.searchAnimationVocabulary(term)
                }
                  .getOrDefault(emptyList())
                  .ifEmpty {
                    runCatching {
                      animeRepository.suggestAnimationVocabulary(term)
                    }.getOrDefault(emptyList())
                  }
              bestOption(term, found)
            }
          }
        }.awaitAll()
      }
    val out = resolved.filterNotNull()
    return out.distinctBy { it.key }
  }

  private fun bestOption(
    term: String,
    options: List<AnimationVocabularyOption>,
  ): AnimationVocabularyOption? {
    val t = normalize(term)
    return options.firstOrNull { normalize(it.key) == t }
      ?: options.firstOrNull { normalize(it.label) == t }
      ?: options.firstOrNull { option ->
        option.aliases.any { normalize(it) == t }
      }
      ?: options.maxByOrNull { similarity(term, it.label) }
        ?.takeIf { similarity(term, it.label) >= 0.45 }
  }

  // ---------- COMIC ----------

  private suspend fun searchComicSection(plan: AssistantPlan): Outcome {
    // fix258: genre and channel (artist/group/parody) resolution
    // are independent; they run together below.
    val genreTerms = expandGenreTerms(plan.genres, AssistantSection.COMIC)
    // fix252: channels used to be ignored for comics, so an
    // artist / group / parody ask silently became a plain
    // search. They resolve onto the vocabulary dimensions of
    // the same names and ride filters.genres exactly like the
    // comic search screen's dimension picks.
    val (genreOptions, channelOptions) =
      coroutineScope {
        val genreJob = async { resolveComicOptions(genreTerms) }
        val channelJob =
          async {
            resolveComicOptions(
              plan.channels,
              setOf(
                ComicTagGroup.ARTIST,
                ComicTagGroup.GROUP,
                ComicTagGroup.PARODY,
              ),
            )
          }
        genreJob.await() to channelJob.await()
      }
    val status =
      when (plan.status?.uppercase()) {
        "ONGOING", "RELEASING" -> ComicStatus.ONGOING
        "COMPLETED", "FINISHED" -> ComicStatus.COMPLETED
        else -> null
      }
    val sort =
      if (plan.sort?.uppercase() in setOf("POPULAR", "RATING")) {
        ComicSort.POPULAR
      } else {
        ComicSort.NEWEST
      }
    // fix252: honesty flags. A plan with no query and no
    // resolved genre / channel / status / popular sort has no
    // signal at all — its first attempt is just «newest
    // comics» and must carry the nearest label instead of
    // posing as an exact answer. Terms the model asked for
    // that resolved to nothing (or only partly) were dropped
    // from the search, so those results are nearest too.
    val noSignal =
      plan.query.isBlank() && genreOptions.isEmpty() &&
        channelOptions.isEmpty() && status == null &&
        sort != ComicSort.POPULAR
    val lostTerms =
      genreOptions.size <
        plan.genres.map { normalize(it) }.distinct().size ||
        channelOptions.size <
          plan.channels.map { normalize(it) }.distinct().size ||
        (plan.status != null && status == null)
    val allOptions = genreOptions + channelOptions
    // Relaxation ladder, same order as sex-video / animation:
    // channels drop first, then status, then genres, then the
    // query shortens, then the query drops for the filters.
    val attempts =
      listOf(
        ComicFilters(
          query = plan.query, genres = allOptions,
          status = status, sort = sort,
        ),
        ComicFilters(
          query = plan.query, genres = allOptions, sort = sort,
        ),
        ComicFilters(
          query = plan.query, genres = genreOptions, sort = sort,
        ),
        // fix255: genre-only before the genre is dropped.
        ComicFilters(genres = genreOptions, sort = sort),
        ComicFilters(query = plan.query, sort = sort),
        ComicFilters(query = shortenQuery(plan.query), sort = sort),
        ComicFilters(genres = allOptions, sort = sort),
        ComicFilters(genres = genreOptions, sort = sort),
      ).distinct()
    var relaxed = false
    var attempted = 0
    var errored = 0
    for ((index, filters) in attempts.withIndex()) {
      if (index > 0 && filters.query.isBlank() &&
        filters.genres.isEmpty() && filters.status == null
      ) {
        continue
      }
      attempted++
      val result = comicRepository.search(filters, page = 1)
      val success = result as? NetworkResult.Success
      if (success == null) {
        errored++
        relaxed = true
        continue
      }
      val items = success.data.items
      val excluded =
        plan.excludeTitles.map { normalize(it) }.toSet()
      // fix227: an empty query keeps the source order (newest /
      // most popular); only a real query re-ranks by similarity.
      // fix258: similarity (normalize + edit distance) was
      // recomputed inside the sort comparator — O(n log n)
      // times, on the main thread. Score once per card, off
      // main; the stable sort keeps the same order.
      val ordered =
        if (plan.query.isBlank()) {
          items.filter { normalize(it.title) !in excluded }
        } else {
          withContext(Dispatchers.Default) {
            items
              .filter { normalize(it.title) !in excluded }
              .map { it to similarity(plan.query, it.title) }
              .sortedByDescending { it.second }
              .map { it.first }
          }
        }
      val cards =
        ordered
          .take(plan.limit)
          .map { AssistantCard.ComicCard(it) }
      if (cards.isNotEmpty()) {
        val exact =
          plan.query.isBlank() ||
            cards.any { similarity(plan.query, it.title) >= EXACT_SCORE }
        return Outcome(
          cards,
          nearestOnly =
            relaxed || !exact || noSignal || lostTerms,
        )
      }
      relaxed = true
    }
    return Outcome(
      emptyList(),
      nearestOnly = true,
      failed = attempted > 0 && errored == attempted,
    )
  }

  /**
   * Model terms onto merged-vocabulary options. With
   * [allowedGroups] set (plan channels: ARTIST / GROUP /
   * PARODY) only options of those dimensions may win, on the
   * same group-filtered search-then-suggest pattern the
   * comic search screen's dimension groups use; a same-named
   * tag never stands in for an artist.
   */
  private suspend fun resolveComicOptions(
    terms: List<String>,
    allowedGroups: Set<ComicTagGroup>? = null,
  ): Set<ComicGenreOption> {
    if (terms.isEmpty()) return emptySet()
    fun allowed(option: ComicGenreOption): Boolean =
      allowedGroups == null || option.group in allowedGroups
    val popular =
      runCatching { comicRepository.popularVocabulary() }
        .getOrDefault(emptyList())
    // fix258: per-term resolution in parallel (see
    // resolveAnimationOptions); term order preserved, so the
    // resulting set is identical.
    val resolved =
      coroutineScope {
        terms.map { term ->
          async {
            val t = normalize(term)
            val fromPopular =
              popular.firstOrNull {
                allowed(it) &&
                  (normalize(it.key) == t || normalize(it.label) == t ||
                    it.aliases.any { alias -> normalize(alias) == t })
              }
            if (fromPopular != null) {
              fromPopular
            } else {
              var found =
                runCatching { comicRepository.searchVocabulary(term) }
                  .getOrDefault(emptyList())
                  .filter { allowed(it) }
              if (found.isEmpty()) {
                found =
                  runCatching { comicRepository.suggestVocabulary(term) }
                    .getOrDefault(emptyList())
                    .filter { allowed(it) }
              }
              found.firstOrNull { normalize(it.key) == t }
                ?: found.firstOrNull { normalize(it.label) == t }
                ?: found.firstOrNull { option ->
                  option.aliases.any { alias -> normalize(alias) == t }
                }
                ?: found.maxByOrNull { similarity(term, it.label) }
                  ?.takeIf { similarity(term, it.label) >= 0.45 }
            }
          }
        }.awaitAll()
      }
    val out = resolved.filterNotNull().toSet()
    return out
  }

  /**
   * fix255: common genre synonyms the model (or the user)
   * may say, folded onto the canonical tag each section's
   * vocabulary actually uses — «futa» is futanari, «ntr» is
   * netorare in animation/comic, «big breasts» is the comic
   * label but «big tits» is the animation/sex-video key.
   * Only true synonyms; related genres stay separate.
   */
  private fun expandGenreTerms(
    terms: List<String>,
    section: AssistantSection,
  ): List<String> {
    if (terms.isEmpty()) return terms
    val base =
      mapOf(
        "futa" to "futanari",
        "فوتا" to "futanari",
        "فوتاناری" to "futanari",
        "source filmmaker" to "sfm",
        "mikumikudance" to "mmd",
        "porn music video" to "pmv",
        "virtual reality" to "vr",
        "vam" to "virt-a-mate",
        "daz3d" to "daz studio",
        "daz" to "daz studio",
        "3d porn" to "3d",
        "3d animation" to "3d",
        "2d animation" to "2d",
        "ai porn" to "ai generated",
        "deep throat" to "deepthroat",
        "doggystyle" to "doggy style",
        "sex from behind" to "doggy style",
        "from behind" to "doggy style",
        "cum inside" to "creampie",
        "thick thighs" to "big thighs",
        "tentacle" to "tentacles",
        "anthro" to "furry",
        "cum in mouth" to "facial",
        "riding" to "cowgirl",
        "cowgirl position" to "cowgirl",
        "missionary position" to "missionary",
        "outdoors" to "outdoor",
        "outdoor sex" to "outdoor",
        "english subbed" to "english subtitles",
        "in english" to "english subtitles",
        "hentai game" to "game parody",
        "porn games" to "game parody",
        "game animation" to "game parody",
        "cartoon sex" to "cartoon",
        "adult cartoon" to "cartoon",
        "cartoon movie" to "cartoon",
        "voice acting" to "voice acted",
        "voiced" to "voice acted",
        "male pov" to "pov",
        "lesbians" to "lesbian",
        "titty fuck" to "titfuck",
      )
    val bySection =
      when (section) {
        AssistantSection.ANIMATION ->
          mapOf(
            "big breasts" to "big tits",
            "busty" to "big tits",
            "titjob" to "titfuck",
            "paizuri" to "titfuck",
            "ntr" to "netorare",
            "oral" to "blowjob",
            "fellatio" to "blowjob",
            "solo" to "masturbation",
            "group" to "group sex",
            "ai" to "ai generated",
            "sex toys" to "toys",
            "dildo" to "toys",
            "big dick" to "big penis",
            "big cock" to "big penis",
            "large penis" to "big penis",
          )
        AssistantSection.COMIC ->
          mapOf(
            "big tits" to "big breasts",
            "busty" to "big breasts",
            "titfuck" to "paizuri",
            "titjob" to "paizuri",
            "ntr" to "netorare",
            "oral" to "blowjob",
            "fellatio" to "blowjob",
            "big dick" to "big penis",
            "big cock" to "big penis",
            "large penis" to "big penis",
          )
        AssistantSection.HENTAI ->
          mapOf(
            "titfuck" to "paizuri",
            "titjob" to "paizuri",
            "big dick" to "big penis",
            "big cock" to "big penis",
            "large penis" to "big penis",
          )
        AssistantSection.SEX_VIDEO ->
          mapOf(
            "big breasts" to "big tits",
            "busty" to "big tits",
            "facial" to "facials",
            "big penis" to "big dick",
            "big cock" to "big dick",
            "large penis" to "big dick",
            "group sex" to "group",
          )
        else -> emptyMap()
      }
    return terms
      .map { term ->
        val t = normalize(term)
        bySection[t] ?: base[t] ?: term.trim()
      }
      .distinct()
  }

  // ---------- shared helpers ----------

  private suspend fun resolveChannels(
    names: List<String>,
    suggest: suspend (String) -> List<AdultChannelOption>,
  ): Set<AdultChannelOption> {
    if (names.isEmpty()) return emptySet()
    // fix258: one live suggest per name, in parallel instead of
    // one after another; name order preserved.
    return coroutineScope {
      names.map { name ->
        async {
          val found =
            runCatching { suggest(name) }.getOrDefault(emptyList())
          found.firstOrNull {
            it.label.equals(name.trim(), ignoreCase = true)
          } ?: found.maxByOrNull { similarity(name, it.label) }
            ?.takeIf { similarity(name, it.label) >= 0.5 }
        }
      }.awaitAll().filterNotNull().toSet()
    }
  }

  /** Map free model terms onto a real vocabulary, nearest wins. */
  private fun mapTerms(terms: List<String>, vocabulary: List<String>): List<String> {
    if (terms.isEmpty() || vocabulary.isEmpty()) return emptyList()
    return terms.mapNotNull { term ->
      val t = normalize(term)
      vocabulary.firstOrNull { normalize(it) == t }
        ?: vocabulary.firstOrNull {
          normalize(it).contains(t) || t.contains(normalize(it))
        }
        ?: vocabulary.maxByOrNull { similarity(term, it) }
          ?.takeIf { similarity(term, it) >= 0.55 }
    }.distinct()
  }

  // fix258: ranking scores every title + synonym with edit
  // distance; that CPU work now runs off the main thread.
  // Same pool, same scores, same order.
  private suspend fun rankAnime(
    items: List<Anime>,
    plan: AssistantPlan,
    section: AssistantSection,
  ): List<AssistantCard> = withContext(Dispatchers.Default) {
    val excluded = plan.excludeTitles.map { normalize(it) }.toSet()
    var pool =
      items.distinctBy { it.id }
        .filter { normalize(it.displayTitle) !in excluded }
    // «کوتاه‌ترش کن» about the item: hard-filter when the data
    // exists, keep unknown-duration rows only if nothing survives.
    plan.maxDurationMinutes?.let { max ->
      val filtered =
        pool.filter {
          (it.durationMinutes ?: Int.MAX_VALUE) <= max
        }
      if (filtered.isNotEmpty()) pool = filtered
    }
    plan.maxEpisodes?.let { max ->
      val filtered =
        pool.filter { (it.episodesCount ?: Int.MAX_VALUE) <= max }
      if (filtered.isNotEmpty()) pool = filtered
    }
    // fix227: an empty query (newest / most popular) keeps the
    // source order exactly; score-sorting it scrambled the
    // newest-first / popular-first list the source returned.
    if (plan.query.isBlank()) {
      pool
        .take(plan.limit)
        .map { AssistantCard.AnimeCard(it, section) }
    } else {
    val scored =
      pool.map { anime ->
        val titles =
          listOfNotNull(
            anime.displayTitle, anime.romajiTitle, anime.englishTitle,
            anime.nativeTitle,
          ) + anime.synonyms
        val score =
          if (plan.query.isBlank()) {
            (anime.averageScore ?: 0) / 100.0
          } else {
            titles.maxOf { similarity(plan.query, it) }
          }
        anime to score
      }
    scored
      .sortedWith(
        compareByDescending<Pair<Anime, Double>> { it.second }
          .thenByDescending { it.first.averageScore ?: 0 }
          .thenByDescending { it.first.popularity }
      )
      .take(plan.limit)
      .map { AssistantCard.AnimeCard(it.first, section) }
    }
  }

  private fun isExact(plan: AssistantPlan, cards: List<AssistantCard>): Boolean {
    if (plan.query.isBlank()) return true
    return cards.any { similarity(plan.query, it.title) >= EXACT_SCORE }
  }

  private fun shortenQuery(query: String): String {
    val words = query.trim().split(' ').filter { it.isNotBlank() }
    return if (words.size <= 2) query.trim()
    else words.take(2).joinToString(" ")
  }

  companion object {
    private const val EXACT_SCORE = 0.72

    /** Lowercase, punctuation-free, single-spaced. No regex. */
    fun normalize(text: String): String {
      val builder = StringBuilder()
      var lastWasSpace = true
      for (ch in text.lowercase()) {
        when {
          ch.isLetterOrDigit() -> {
            builder.append(ch)
            lastWasSpace = false
          }
          !lastWasSpace -> {
            builder.append(' ')
            lastWasSpace = true
          }
        }
      }
      return builder.toString().trim()
    }

    /**
     * 0..1 title similarity: exact / containment / token overlap /
     * edit distance, whichever is strongest. This is what puts
     * the exact title first and the nearest titles after it.
     */
    fun similarity(a: String, b: String): Double {
      val x = normalize(a)
      val y = normalize(b)
      if (x.isEmpty() || y.isEmpty()) return 0.0
      if (x == y) return 1.0
      if (y.contains(x) || x.contains(y)) {
        val shorter = minOf(x.length, y.length).toDouble()
        val longer = maxOf(x.length, y.length).toDouble()
        return 0.75 + 0.25 * (shorter / longer)
      }
      val xTokens = x.split(' ').toSet()
      val yTokens = y.split(' ').toSet()
      val overlap =
        xTokens.intersect(yTokens).size.toDouble() /
          maxOf(xTokens.size, yTokens.size)
      val edit = 1.0 - levenshtein(x, y).toDouble() /
        maxOf(x.length, y.length)
      return maxOf(overlap * 0.9, edit)
    }

    private fun levenshtein(a: String, b: String): Int {
      if (a.isEmpty()) return b.length
      if (b.isEmpty()) return a.length
      var previous = IntArray(b.length + 1) { it }
      var current = IntArray(b.length + 1)
      for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
          val cost = if (a[i - 1] == b[j - 1]) 0 else 1
          current[j] =
            minOf(
              previous[j] + 1,
              current[j - 1] + 1,
              previous[j - 1] + cost,
            )
        }
        val swap = previous
        previous = current
        current = swap
      }
      return previous[b.length]
    }
  }
}
