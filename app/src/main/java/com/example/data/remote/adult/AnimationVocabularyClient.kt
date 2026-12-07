package com.example.data.remote.adult

import com.example.data.remote.common.fetchTextCancellable
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Full Animation vocabulary: cached merged tags/categories from
 * the dedicated sources plus the three hentai genre lists, and
 * live suggestions for the free-form source that has no fixed
 * list. The cache refreshes weekly in the background of a
 * filter search — never on every filter opening — and the
 * blacklist is applied before anything is cached or shown.
 * All traffic rides the shared streaming client, whose proxy
 * selector routes these adult hosts through the adult proxy.
 */
class AnimationVocabularyClient(
  private val okHttpClient: OkHttpClient,
  private val cacheDir: File? = null,
) {
  private val mutex = Mutex()
  private var memoryCache: List<AnimationVocabularyOption>? = null
  private var memoryCacheAtMs: Long = 0L

  // 1.0.88: the full-vocabulary refresh (about 55 + 48 + 4
  // requests) runs in this scope, never on the caller's job.
  // Before, a filter search blocked on ensureVocabulary() and
  // every keystroke cancelled the caller's job, killing the
  // refresh mid-flight and restarting it from zero on the next
  // keystroke. Now searches answer from cache immediately and
  // the refresh lands behind them, single-flight.
  private val refreshScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var refreshJob: Job? = null

  /** Fixed popular chips, available instantly with no network. */
  fun popularOptions(): List<AnimationVocabularyOption> =
    AnimationVocabulary.popularOptions

  /**
   * Search the merged vocabulary. 1.0.88: answers immediately
   * from memory/disk cache (popular chips when neither exists
   * yet) and kicks the full refresh in the background when the
   * cache is stale — the caller never waits on the ~100-request
   * refresh, and typing cannot cancel it. Live suggestions are
   * merged in by the caller.
   */
  suspend fun searchVocabulary(
    query: String,
    limit: Int = 80,
  ): List<AnimationVocabularyOption> {
    val vocabulary = cachedVocabulary()
    kickVocabularyRefreshIfStale()
    return AnimationVocabulary.search(vocabulary, query, limit)
  }

  /** Memory cache, else the disk cache loaded once, else popular. */
  private suspend fun cachedVocabulary(): List<AnimationVocabularyOption> {
    memoryCache?.let { return it }
    val disk = withContext(Dispatchers.IO) { loadDiskCache() }
    if (disk != null) {
      memoryCache = disk.first
      memoryCacheAtMs = disk.second
      return disk.first
    }
    return AnimationVocabulary.popularOptions
  }

  @Synchronized
  private fun kickVocabularyRefreshIfStale() {
    val fresh =
      memoryCache != null &&
        System.currentTimeMillis() - memoryCacheAtMs < CACHE_TTL_MS
    if (fresh || refreshJob?.isActive == true) return
    refreshJob =
      refreshScope.launch {
        try {
          ensureVocabulary()
        } catch (_: Exception) {
          // Stale cache stays usable; next search retries.
        }
      }
  }

  suspend fun ensureVocabulary(): List<AnimationVocabularyOption> {
    memoryCache?.let { cached ->
      if (System.currentTimeMillis() - memoryCacheAtMs < CACHE_TTL_MS) {
        return cached
      }
    }
    return mutex.withLock {
      memoryCache?.let { cached ->
        if (System.currentTimeMillis() - memoryCacheAtMs < CACHE_TTL_MS) {
          return@withLock cached
        }
      }
      val disk = loadDiskCache()
      if (disk != null &&
        System.currentTimeMillis() - disk.second < CACHE_TTL_MS
      ) {
        memoryCache = disk.first
        memoryCacheAtMs = disk.second
        return@withLock disk.first
      }
      val refreshed =
        try {
          withTimeoutOrNull(REFRESH_TIMEOUT_MS) { refreshVocabulary() }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
      val best =
        when {
          refreshed != null && refreshed.size >= MIN_USEFUL_VOCABULARY ->
            refreshed
          disk != null -> disk.first
          refreshed != null && refreshed.isNotEmpty() -> refreshed
          else -> AnimationVocabulary.popularOptions
        }
      if (best === refreshed) {
        saveDiskCache(best)
      }
      memoryCache = best
      memoryCacheAtMs =
        if (best === refreshed) System.currentTimeMillis()
        else disk?.second ?: System.currentTimeMillis()
      best
    }
  }

  /**
   * Live free-form tag suggestions (at most six from the
   * source), blacklist-filtered and sorted by real post count.
   */
  suspend fun suggest(query: String): List<AnimationVocabularyOption> {
    val trimmed = query.trim()
    if (trimmed.isBlank()) return emptyList()
    return try {
      val body =
        fetchText(
          "$PORN3DX_BASE/api/search/suggest?q=" + encodeQuery(trimmed),
          "$PORN3DX_BASE/",
        )
      parsePorn3dxSuggest(body)
        .filter { !AnimationVocabulary.isBlocked(it) }
        .sortedByDescending { it.count }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      emptyList()
    }
  }

  /** Resolve one option to its exact free-form tag id, if any. */
  suspend fun resolvePorn3dxTagId(
    option: AnimationVocabularyOption,
  ): Long? {
    option.porn3dxTagId?.let { return it }
    val wanted =
      (listOf(option.key, option.label) + option.aliases +
        listOfNotNull(option.porn3dxSlug))
        .map { AnimationVocabulary.canonicalKey(it) }
        .toSet()
    val suggestions = suggest(option.label)
    return suggestions.firstOrNull { suggestion ->
      AnimationVocabulary.canonicalKey(suggestion.key) in wanted ||
        AnimationVocabulary.canonicalKey(suggestion.label) in wanted
    }?.porn3dxTagId
  }

  private suspend fun refreshVocabulary(): List<AnimationVocabularyOption> {
    val parts =
      coroutineScope {
        listOf(
          async { runCatching { fetchRule34VideoVocabulary() }.getOrDefault(emptyList()) },
          async { runCatching { fetchRule34TubeVocabulary() }.getOrDefault(emptyList()) },
          async { runCatching { fetchEpornerCategories() }.getOrDefault(emptyList()) },
          async {
            runCatching {
              fetchHentaiGenres(HENTAIGASM_BASE) { slug, label ->
                AnimationVocabularyOption(
                  key = AnimationVocabulary.canonicalKey(slug),
                  label = label,
                  hentaigasmGenreSlug = slug,
                )
              }
            }.getOrDefault(emptyList())
          },
          async {
            runCatching {
              fetchHentaiGenres(WATCHHENTAI_BASE) { slug, label ->
                AnimationVocabularyOption(
                  key = AnimationVocabulary.canonicalKey(slug),
                  label = label,
                  watchHentaiGenreSlug = slug,
                )
              }
            }.getOrDefault(emptyList())
          },
          async {
            runCatching {
              fetchHentaiGenres(HENTAIMAMA_BASE) { slug, label ->
                AnimationVocabularyOption(
                  key = AnimationVocabulary.canonicalKey(slug),
                  label = label,
                  hentaiMamaGenreSlug = slug,
                )
              }
            }.getOrDefault(emptyList())
          },
        ).awaitAll()
      }
    var merged = AnimationVocabulary.popularOptions
    for (part in parts) {
      merged = AnimationVocabulary.merge(merged, part)
    }
    return merged.sortedWith(
      compareBy<AnimationVocabularyOption> {
        it.popularRank ?: Int.MAX_VALUE
      }.thenByDescending { it.count },
    )
  }

  /**
   * The full tag-wiki vocabulary, 200 items per request
   * (about 55 requests), in small parallel chunks. A failed
   * chunk keeps the rest — partial vocabulary beats none, and
   * the caller keeps the old cache when a refresh collapses.
   */
  private suspend fun fetchRule34VideoVocabulary(): List<AnimationVocabularyOption> {
    val offsets = (0..10_800 step 200).toList()
    val out = ArrayList<AnimationVocabularyOption>()
    for (chunk in offsets.chunked(5)) {
      val pages =
        coroutineScope {
          chunk.map { offset ->
            async {
              runCatching {
                val body =
                  fetchText(
                    "$RULE34VIDEO_BASE/tag_wiki.php?action=tags" +
                      "&view=popular&limit=200&offset=$offset",
                    "$RULE34VIDEO_BASE/",
                  )
                parseRule34VideoVocabulary(body)
              }.getOrDefault(emptyList())
            }
          }.awaitAll()
        }
      pages.forEach { out.addAll(it) }
    }
    return out
  }

  private fun parseRule34VideoVocabulary(
    body: String,
  ): List<AnimationVocabularyOption> {
    val root = JSONObject(body)
    val objects = ArrayList<JSONObject>()
    collectObjects(root, objects)
    return objects.mapNotNull { obj ->
      val slug = obj.optString("dir").trim()
      val name = obj.optString("n").trim()
      if (slug.isBlank() || name.isBlank()) return@mapNotNull null
      val type = obj.optString("t").trim().lowercase()
      val groupName = obj.optString("gn").trim().lowercase()
      AnimationVocabularyOption(
        key = AnimationVocabulary.canonicalKey(slug),
        label = name,
        group =
          when {
            "character" in groupName -> AnimationVocabularyGroup.CHARACTER
            type == "cat" -> AnimationVocabularyGroup.FRANCHISE
            "style" in groupName -> AnimationVocabularyGroup.STYLE
            "position" in groupName || "moment" in groupName ||
              "motion" in groupName -> AnimationVocabularyGroup.CONTENT
            else -> AnimationVocabularyGroup.OTHER
          },
        count = obj.optLong("v", 0L),
        rule34VideoSlug = slug,
        rule34VideoIsCategory = type == "cat",
      )
    }
  }

  /**
   * One tags page (the whole tag vocabulary) plus every
   * category page, in small parallel chunks with partial
   * success kept.
   */
  private suspend fun fetchRule34TubeVocabulary(): List<AnimationVocabularyOption> {
    val out = ArrayList<AnimationVocabularyOption>()
    runCatching {
      val html = fetchText("$RULE34TUBE_BASE/tags/", "$RULE34TUBE_BASE/")
      out.addAll(parseRule34TubeList(html, isCategory = false))
    }
    val pages = (1..47).toList()
    for (chunk in pages.chunked(5)) {
      val results =
        coroutineScope {
          chunk.map { page ->
            async {
              runCatching {
                val url =
                  if (page <= 1) "$RULE34TUBE_BASE/categories/"
                  else "$RULE34TUBE_BASE/categories/$page/"
                parseRule34TubeList(
                  fetchText(url, "$RULE34TUBE_BASE/"),
                  isCategory = true,
                )
              }.getOrDefault(emptyList())
            }
          }.awaitAll()
        }
      results.forEach { out.addAll(it) }
    }
    return out
  }

  private fun parseRule34TubeList(
    html: String,
    isCategory: Boolean,
  ): List<AnimationVocabularyOption> {
    val doc = Jsoup.parse(html, RULE34TUBE_BASE)
    val selector =
      if (isCategory) "a[href*=/categories/]" else "a[href*=/tags/]"
    val marker = if (isCategory) "/categories/" else "/tags/"
    val bySlug = LinkedHashMap<String, AnimationVocabularyOption>()
    for (link in doc.select(selector)) {
      val href = link.attr("href")
      val slug =
        href.substringAfter(marker, "")
          .substringBefore("/")
          .substringBefore("?")
          .trim()
          .lowercase()
      if (slug.isBlank() || slug.all { it.isDigit() }) continue
      val label =
        link.selectFirst("span")?.text()?.trim()?.takeIf { it.isNotBlank() }
          ?: link.attr("title").trim().takeIf { it.isNotBlank() }
          ?: link.text().trim()
      if (label.isBlank() || label.length > 80) continue
      val countText =
        link.selectFirst("em")?.text()?.trim().orEmpty()
      val count = parseCompactCount(countText)
      bySlug.getOrPut(slug) {
        AnimationVocabularyOption(
          key = AnimationVocabulary.canonicalKey(slug),
          label = label,
          group =
            if (isCategory) AnimationVocabularyGroup.FRANCHISE
            else AnimationVocabularyGroup.OTHER,
          count = count,
          rule34TubeSlug = slug,
          rule34TubeIsCategory = isCategory,
        )
      }
    }
    return bySlug.values.toList()
  }

  private suspend fun fetchEpornerCategories(): List<AnimationVocabularyOption> {
    val body =
      fetchText(
        "https://www.eporner.com/api/v2/categories/",
        "https://www.eporner.com/",
      )
    val root = JSONObject(body)
    val objects = ArrayList<JSONObject>()
    collectObjects(root, objects)
    return objects.mapNotNull { obj ->
      val slug =
        obj.optString("slug").trim().ifBlank {
          obj.optString("url").substringAfter("/cat/", "")
            .substringBefore("/").trim()
        }
      val name =
        obj.optString("name").trim()
          .ifBlank { obj.optString("title").trim() }
          .ifBlank { slug.replace('-', ' ') }
      if (slug.isBlank() || name.isBlank()) return@mapNotNull null
      AnimationVocabularyOption(
        key = AnimationVocabulary.canonicalKey(slug),
        label = name,
        group = AnimationVocabularyGroup.CONTENT,
        epornerCategorySlug = slug,
      )
    }
  }

  private suspend fun fetchHentaiGenres(
    base: String,
    build: (String, String) -> AnimationVocabularyOption,
  ): List<AnimationVocabularyOption> {
    val html = fetchText("$base/", "$base/")
    val doc = Jsoup.parse(html, base)
    val bySlug = LinkedHashMap<String, AnimationVocabularyOption>()
    for (link in doc.select("a[href*=/genre/]")) {
      val slug =
        link.attr("href").substringAfter("/genre/", "")
          .substringBefore("/")
          .substringBefore("?")
          .trim()
          .lowercase()
      val label = link.text().trim()
      if (slug.isBlank() || label.isBlank() || label.length > 60) continue
      bySlug.getOrPut(slug) { build(slug, label) }
    }
    return bySlug.values.toList()
  }

  private fun parsePorn3dxSuggest(
    body: String,
  ): List<AnimationVocabularyOption> {
    val root = JSONObject(body)
    val objects = ArrayList<JSONObject>()
    collectObjects(root, objects)
    return objects.mapNotNull { obj ->
      val slug = obj.optString("slug").trim()
      val name = obj.optString("name").trim()
      val id = obj.optLong("id", 0L)
      if (slug.isBlank() || name.isBlank() || id <= 0L) {
        return@mapNotNull null
      }
      if (!obj.has("postCount") && !obj.has("category")) {
        return@mapNotNull null
      }
      val aliases = ArrayList<String>()
      val aliasArray = obj.optJSONArray("aliases")
      if (aliasArray != null) {
        for (i in 0 until aliasArray.length()) {
          aliasArray.optString(i).trim()
            .takeIf { it.isNotBlank() }
            ?.let { aliases.add(it) }
        }
      }
      val category = obj.optString("category").trim().lowercase()
      AnimationVocabularyOption(
        key = AnimationVocabulary.canonicalKey(slug),
        label = name,
        group =
          when (category) {
            "character" -> AnimationVocabularyGroup.CHARACTER
            "copyright" -> AnimationVocabularyGroup.FRANCHISE
            "meta" -> AnimationVocabularyGroup.STYLE
            "general" -> AnimationVocabularyGroup.CONTENT
            else -> AnimationVocabularyGroup.OTHER
          },
        count = obj.optLong("postCount", 0L),
        aliases = aliases,
        porn3dxTagId = id,
        porn3dxSlug = slug,
      )
    }
  }

  private fun collectObjects(value: Any?, out: MutableList<JSONObject>) {
    when (value) {
      is JSONObject -> {
        out.add(value)
        val keys = value.keys()
        while (keys.hasNext()) {
          collectObjects(value.opt(keys.next()), out)
        }
      }
      is JSONArray -> {
        for (i in 0 until value.length()) {
          collectObjects(value.opt(i), out)
        }
      }
    }
  }

  private fun parseCompactCount(raw: String): Long {
    val text = raw.trim().lowercase().replace(",", "")
    if (text.isBlank()) return 0L
    val multiplier =
      when {
        text.endsWith("k") -> 1_000L
        text.endsWith("m") -> 1_000_000L
        else -> 1L
      }
    val number =
      text.trimEnd('k', 'm', '+').trim().toDoubleOrNull() ?: return 0L
    return (number * multiplier).toLong()
  }

  private fun loadDiskCache(): Pair<List<AnimationVocabularyOption>, Long>? {
    val dir = cacheDir ?: return null
    return try {
      val file = File(dir, CACHE_FILE)
      if (!file.isFile) return null
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val savedAt = root.optLong("savedAtMs", 0L)
      val array = root.optJSONArray("options") ?: return null
      val options = ArrayList<AnimationVocabularyOption>(array.length())
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val option = optionFromJson(obj) ?: continue
        if (!AnimationVocabulary.isBlocked(option)) options.add(option)
      }
      if (options.isEmpty()) null else options to savedAt
    } catch (_: Exception) {
      null
    }
  }

  private fun saveDiskCache(options: List<AnimationVocabularyOption>) {
    val dir = cacheDir ?: return
    try {
      dir.mkdirs()
      val array = JSONArray()
      options.forEach { array.put(optionToJson(it)) }
      val root =
        JSONObject()
          .put("savedAtMs", System.currentTimeMillis())
          .put("options", array)
      File(dir, CACHE_FILE).writeText(root.toString(), Charsets.UTF_8)
    } catch (_: Exception) {
      // A failed cache write only means the next filter search
      // refreshes again; vocabulary still answers from memory.
    }
  }

  private fun optionToJson(option: AnimationVocabularyOption): JSONObject =
    JSONObject()
      .put("key", option.key)
      .put("label", option.label)
      .put("group", option.group.name)
      .put("count", option.count)
      .put("aliases", JSONArray(option.aliases))
      .put("popularRank", option.popularRank ?: JSONObject.NULL)
      .put("r34v", option.rule34VideoSlug ?: JSONObject.NULL)
      .put("r34vCat", option.rule34VideoIsCategory)
      .put("r34t", option.rule34TubeSlug ?: JSONObject.NULL)
      .put("r34tCat", option.rule34TubeIsCategory)
      .put("eporner", option.epornerCategorySlug ?: JSONObject.NULL)
      .put("p3id", option.porn3dxTagId ?: JSONObject.NULL)
      .put("p3slug", option.porn3dxSlug ?: JSONObject.NULL)
      .put("hg", option.hentaigasmGenreSlug ?: JSONObject.NULL)
      .put("wh", option.watchHentaiGenreSlug ?: JSONObject.NULL)
      .put("hm", option.hentaiMamaGenreSlug ?: JSONObject.NULL)

  private fun optionFromJson(obj: JSONObject): AnimationVocabularyOption? {
    val key = obj.optString("key").trim()
    val label = obj.optString("label").trim()
    if (key.isBlank() || label.isBlank()) return null
    val aliases = ArrayList<String>()
    val aliasArray = obj.optJSONArray("aliases")
    if (aliasArray != null) {
      for (i in 0 until aliasArray.length()) {
        aliasArray.optString(i).trim()
          .takeIf { it.isNotBlank() }
          ?.let { aliases.add(it) }
      }
    }
    fun nullableString(name: String): String? =
      obj.optString(name).trim().takeIf { it.isNotBlank() && it != "null" }
    return AnimationVocabularyOption(
      key = key,
      label = label,
      group =
        runCatching {
          AnimationVocabularyGroup.valueOf(obj.optString("group"))
        }.getOrDefault(AnimationVocabularyGroup.OTHER),
      count = obj.optLong("count", 0L),
      aliases = aliases,
      popularRank =
        obj.optInt("popularRank", -1).takeIf { it >= 0 },
      rule34VideoSlug = nullableString("r34v"),
      rule34VideoIsCategory = obj.optBoolean("r34vCat", false),
      rule34TubeSlug = nullableString("r34t"),
      rule34TubeIsCategory = obj.optBoolean("r34tCat", false),
      epornerCategorySlug = nullableString("eporner"),
      porn3dxTagId = obj.optLong("p3id", 0L).takeIf { it > 0L },
      porn3dxSlug = nullableString("p3slug"),
      hentaigasmGenreSlug = nullableString("hg"),
      watchHentaiGenreSlug = nullableString("wh"),
      hentaiMamaGenreSlug = nullableString("hm"),
    )
  }

  private suspend fun fetchText(url: String, referer: String): String {
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
        .header("User-Agent", CHROME_USER_AGENT)
        .header("Referer", referer)
        .build()
    // 1.0.88: one hung vocabulary request used to stall its
    // whole chunk (measured 25 s+ through the proxy); cap each
    // request so partial vocabulary lands fast.
    return withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
      okHttpClient.fetchTextCancellable(request)
    } ?: throw IOException("vocabulary request timed out")
  }

  private fun encodeQuery(value: String): String =
    URLEncoder.encode(value.trim(), "UTF-8")

  private companion object {
    const val RULE34VIDEO_BASE = "https://rule34video.com"
    const val RULE34TUBE_BASE = "https://rule34.tube"
    const val PORN3DX_BASE = "https://porn3dx.com"
    const val HENTAIGASM_BASE = "https://hentaigasm.com"
    const val WATCHHENTAI_BASE = "https://watchhentai.net"
    const val HENTAIMAMA_BASE = "https://hentaimama.io"
    const val CACHE_FILE = "animation_vocabulary.json"
    const val CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val REFRESH_TIMEOUT_MS = 180_000L
    const val REQUEST_TIMEOUT_MS = 12_000L
    const val MIN_USEFUL_VOCABULARY = 1_000
  }
}
