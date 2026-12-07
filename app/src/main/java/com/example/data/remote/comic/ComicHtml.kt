package com.example.data.remote.comic

import com.example.data.remote.adult.CHROME_USER_AGENT
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.fetchTextCancellable
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 1.0.72: shared plumbing for the HTML-scraping comic clients
 * (e-hentai, 3hentai, hentaifox, mangadistrict). The 1.0.71
 * clients keep their own copies; new clients share these so the
 * four parsers stay about their own markup only.
 *
 * Every fetch rides the shared streaming OkHttp client, so the
 * adult-proxy selector routes it like all adult traffic. Parsing
 * is regex/string work on purpose: the app has no HTML parser
 * dependency and each source's markup anchors are stable ids and
 * classes (live-verified in the source research and re-probed
 * this round).
 */

/** GETs [url] as HTML text with the browser user agent. */
internal suspend fun OkHttpClient.fetchComicHtml(url: String): String {
  val request =
    Request.Builder()
      .url(url)
      .header("Accept", "text/html,application/xhtml+xml")
      .header("User-Agent", CHROME_USER_AGENT)
      .build()
  return fetchTextCancellable(request)
}

/** The one failure mapping every comic client reports. */
internal fun comicMapFailure(e: Exception): NetworkFailure =
  when (e) {
    is HttpStatusException ->
      when (e.code) {
        404 -> NetworkFailure.NotFound(e)
        429 -> NetworkFailure.RateLimited(cause = e)
        else -> NetworkFailure.HttpError(e.code, e.message, e)
      }
    is UnknownHostException -> NetworkFailure.NoInternet(e)
    is SocketTimeoutException -> NetworkFailure.Timeout(e)
    is IOException -> NetworkFailure.NoInternet(e)
    else -> NetworkFailure.Unknown(e)
  }

/** URL-encodes a query value (spaces as %20, never +). */
internal fun comicEncode(value: String): String =
  URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

/**
 * Decodes the HTML entities the comic sources actually emit:
 * named basics plus decimal/hex numeric references. Unknown
 * entities are left as-is rather than guessed.
 */
internal fun comicDecodeEntities(value: String): String {
  if ('&' !in value) return value
  val out = StringBuilder(value.length)
  var i = 0
  while (i < value.length) {
    val ch = value[i]
    if (ch != '&') {
      out.append(ch)
      i++
      continue
    }
    val semi = value.indexOf(';', i)
    if (semi < 0 || semi - i > 10) {
      out.append(ch)
      i++
      continue
    }
    val entity = value.substring(i + 1, semi)
    val decoded =
      when {
        entity == "amp" -> "&"
        entity == "lt" -> "<"
        entity == "gt" -> ">"
        entity == "quot" -> "\""
        entity == "apos" || entity == "#039" || entity == "#39" -> "'"
        entity == "nbsp" -> " "
        entity.startsWith("#x") || entity.startsWith("#X") ->
          entity.drop(2).toIntOrNull(16)?.let { codePointString(it) }
        entity.startsWith("#") ->
          entity.drop(1).toIntOrNull()?.let { codePointString(it) }
        else -> null
      }
    if (decoded == null) {
      out.append(ch)
      i++
    } else {
      out.append(decoded)
      i = semi + 1
    }
  }
  return out.toString()
}

private fun codePointString(codePoint: Int): String? =
  if (codePoint in 1..0x10FFFF) String(Character.toChars(codePoint)) else null

/** Strips tags and decodes entities — synopsis/plain-text fields. */
internal fun comicStripHtml(html: String?): String {
  val raw = html?.trim().orEmpty()
  if (raw.isBlank()) return ""
  val out = StringBuilder()
  var inTag = false
  for (ch in raw) {
    when {
      ch == '<' -> inTag = true
      ch == '>' -> {
        inTag = false
        out.append(' ')
      }
      !inTag -> out.append(ch)
    }
  }
  return comicDecodeEntities(out.toString())
    .replace(Regex("\\s+"), " ")
    .trim()
}

/** First capture group of [regex] in [html], entity-decoded. */
internal fun comicFirstGroup(html: String, regex: Regex): String? =
  regex.find(html)?.groupValues?.getOrNull(1)
    ?.let { comicDecodeEntities(it).trim() }
    ?.takeIf { it.isNotBlank() }

/**
 * 1.0.74: hard tag blacklist for the user-upload archives
 * (multporn, hentairead, 3hentai.to; 1.0.76 hdporncomics).
 * Anything childlike,
 * non-consensual, voyeur/leaked, guro/snuff, bestiality or
 * scat/urine is refused: genre vocabularies drop these tags,
 * list cards carrying one are dropped, and a details page
 * carrying one answers NotFound. Matching is on the
 * normalised tag (lowercase, spaces/hyphens as underscores):
 * exact set plus whole-token stems, so "childhood_friend" and
 * "grape" never match "child"/"rape".
 */
internal val COMIC_TAG_BLACKLIST: Set<String> =
  setOf(
    // Childlike / minors.
    "loli", "lolicon", "shota", "shotacon", "child", "children",
    "kid", "kids", "toddler", "baby", "infant", "underage",
    "minor", "minors", "preteen", "teen", "teenager",
    "young_girl", "young_boy", "little_girl", "little_boy",
    "schoolgirl", "school_girl", "schoolboy", "school_boy",
    "school_uniform", "diaper", "pacifier", "age_regression",
    "ageplay",
    // Non-consensual.
    "rape", "raped", "rapist", "nonconsensual", "non_consensual",
    "nonconsent", "mindcontrol",
    "forced", "force", "coercion", "coerced", "blackmail",
    "kidnapping", "abduction", "mind_control", "mind_break",
    "mindbreak", "hypnosis", "hypnotic", "compulsion",
    "brainwashing", "drugged", "unconscious", "sleeping",
    "sleep", "somnophilia", "intoxicated", "drunk",
    // Voyeur / leaked.
    "voyeur", "voyeurism", "peeping", "hidden_camera", "spy_cam",
    "candid", "upskirt", "downblouse", "revenge_porn", "leaked",
    // Guro / sexual violence.
    "guro", "gore", "snuff", "necrophilia", "corpse", "torture",
    "mutilation", "dismemberment", "choking", "strangulation",
    "asphyxiation", "blood", "wound", "injury", "death",
    "killing", "murder",
    // Bestiality.
    "bestiality", "beastiality", "zoophilia", "animal", "animals",
    "dog",
    "horse", "pig", "cow", "sheep", "goat", "donkey",
    // Scat / urine.
    "scat", "feces", "faeces", "shit", "urine", "urination", "piss",
    "watersports", "omorashi",
  )

private val COMIC_TAG_BLACKLIST_STEMS: Set<String> =
  setOf(
    "loli", "shota", "rape", "child", "toddler", "bestiality",
    "beastiality", "guro", "scat",
  )

/**
 * Normalised blacklist test for one source tag/slug/label.
 * 1.0.76: some taxonomies elongate spellings (hdporncomics
 * writes big-breastss, full-colorrr), which would also hide a
 * blacklisted tag behind extra letters, so the collapsed forms
 * (letter runs of 3+ squeezed to one, and every run squeezed
 * to one) are tested too. Whole-token stems keep
 * "childhood_friend" and "grape" safe under every form.
 */
internal fun comicTagBlacklisted(tag: String): Boolean {
  val normalized =
    tag.trim().lowercase()
      .replace('-', '_')
      .replace(' ', '_')
  if (normalized.isBlank()) return false
  val candidates =
    setOf(
      normalized,
      collapseLetterRuns(normalized, minRun = 3),
      collapseLetterRuns(normalized, minRun = 2),
    )
  return candidates.any { candidate ->
    candidate in COMIC_TAG_BLACKLIST ||
      candidate.split('_').any { it in COMIC_TAG_BLACKLIST_STEMS }
  }
}

/** "big_breastss" with minRun 3 -> "big_breastss" (ss kept). */
private fun collapseLetterRuns(value: String, minRun: Int): String {
  val out = StringBuilder(value.length)
  var i = 0
  while (i < value.length) {
    var j = i + 1
    while (j < value.length && value[j] == value[i]) j++
    val run = j - i
    if (run >= minRun && value[i].isLetter()) {
      out.append(value[i])
    } else {
      out.append(value.substring(i, j))
    }
    i = j
  }
  return out.toString()
}
